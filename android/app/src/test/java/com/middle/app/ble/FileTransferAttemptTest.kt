package com.middle.app.ble

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.system.measureTimeMillis

class FileTransferAttemptTest {

    @Test
    fun chunksBeforeTheStreamStartsAreDropped() {
        val attempt = FileTransferAttempt(noDataTimeoutMillis = 60_000)
        attempt.expect(4)

        // A stream that an earlier attempt gave up on can still deliver a chunk
        // during the retry handshake. Counting it would shift the new file.
        assertFalse(attempt.offer(byteArrayOf(9, 9, 9, 9)))

        attempt.arm()
        assertTrue(attempt.offer(byteArrayOf(1, 2, 3, 4)))

        assertArrayEquals(byteArrayOf(1, 2, 3, 4), runBlocking { attempt.receive() })
    }

    @Test
    fun theNoDataTimeoutRestartsOnEveryChunk() {
        // Every gap is well under the timeout, but the whole transfer lasts
        // longer than it. Only silence may fail an attempt: the timeout has to
        // apply to each chunk rather than to the file as a whole, or a large
        // file fails on every attempt and blocks the ones behind it.
        val attempt = FileTransferAttempt(noDataTimeoutMillis = 500)
        attempt.expect(8)
        attempt.arm()

        val elapsed = measureTimeMillis {
            val data = runBlocking {
                launch {
                    repeat(8) {
                        attempt.offer(byteArrayOf(it.toByte()))
                        delay(100)
                    }
                }
                attempt.receive()
            }
            assertArrayEquals(ByteArray(8) { it.toByte() }, data)
        }

        assertTrue("transfer took $elapsed ms, not longer than the no-data timeout", elapsed > 500)
    }

    @Test
    fun aDisconnectFailsThePendingReceiveAtOnce() {
        val attempt = FileTransferAttempt(noDataTimeoutMillis = 60_000)
        attempt.expect(4)
        attempt.arm()

        val failure = runBlocking {
            val pending = async { runCatching { attempt.receive() }.exceptionOrNull() }
            delay(50)
            attempt.close(IOException("Pendant disconnected during transfer"))
            pending.await()
        }

        // The manager rethrows CancellationException to stop a cancelled sync, so
        // a disconnect has to surface as its IOException or the retry loop would
        // be skipped and the whole sync abandoned.
        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertFalse(attempt.offer(byteArrayOf(1, 2, 3, 4)))
    }
}
