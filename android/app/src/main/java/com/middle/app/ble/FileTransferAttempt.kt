package com.middle.app.ble

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream

/**
 * Reassembly state for one attempt at downloading one file.
 *
 * Every attempt gets its own instance because the pendant can still deliver a
 * chunk of the stream the previous attempt gave up on. On the same live link
 * that chunk would land in the new file, shift all of its data and make a short
 * file look complete, so the app would save and ACK a corrupt recording. Chunks
 * are accepted only from [arm] onwards, so whatever the abandoned stream still
 * emits during the retry handshake is dropped instead.
 *
 * Free of Android dependencies so the transfer rules can be unit tested.
 */
class FileTransferAttempt(
    private val noDataTimeoutMillis: Long = TRANSFER_NO_DATA_TIMEOUT_MILLIS,
) {

    private val chunks = Channel<ByteArray>(Channel.UNLIMITED)

    /** Byte count announced by File Info, i.e. the size of the complete file. */
    var expectedSize: Int = 0
        private set

    /** Bytes reassembled so far, for the log of a failed attempt. */
    var receivedByteCount: Int = 0
        private set

    // Set by the sync coroutine and read by the BLE notification callback, which
    // the Nordic library may run on another thread.
    @Volatile
    private var acceptingChunks = false

    fun expect(size: Int) {
        expectedSize = size
    }

    /**
     * Starts accepting chunks. Called immediately before START_STREAM is
     * written, because the first chunk can reach the phone before that write is
     * acknowledged: the firmware's write callback only queues the command on the
     * BLE host task, while its loop() can start streaming from the Arduino task
     * first. Arming any earlier would still drop that chunk.
     */
    fun arm() {
        acceptingChunks = true
    }

    /**
     * Hands a notification payload to this attempt. Returns false when the chunk
     * was dropped, either because the attempt is not receiving yet or because it
     * has already been closed.
     */
    fun offer(chunk: ByteArray): Boolean {
        if (!acceptingChunks) return false
        return chunks.trySend(chunk).isSuccess
    }

    /**
     * Collects chunks until the whole file has arrived. The timeout restarts on
     * every chunk, so the total transfer time is unbounded and only silence
     * fails the attempt.
     */
    suspend fun receive(): ByteArray {
        val buffer = ByteArrayOutputStream()
        while (buffer.size() < expectedSize) {
            buffer.write(withTimeout(noDataTimeoutMillis) { chunks.receive() })
            receivedByteCount = buffer.size()
        }
        // The pendant streams exactly the announced size, but the last chunk
        // could overshoot it, so the result is cut to the promised length.
        return buffer.toByteArray().copyOfRange(0, expectedSize)
    }

    /**
     * Fails a pending [receive]. Used by the disconnect observer so a dead link
     * fails the attempt at once instead of after the no-data timeout.
     */
    fun close(cause: Throwable) {
        chunks.close(cause)
    }
}
