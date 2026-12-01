package com.middle.app.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.data.Data
import no.nordicsemi.android.ble.ktx.suspend
import no.nordicsemi.android.ble.observer.ConnectionObserver
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the BLE connection to the Middle pendant and implements the
 * sync protocol.
 */
class PendantBleManager(context: Context) : BleManager(context) {

    private var fileCountCharacteristic: BluetoothGattCharacteristic? = null
    private var fileInfoCharacteristic: BluetoothGattCharacteristic? = null
    private var audioDataCharacteristic: BluetoothGattCharacteristic? = null
    private var commandCharacteristic: BluetoothGattCharacteristic? = null
    private var voltageCharacteristic: BluetoothGattCharacteristic? = null
    private var pairingCharacteristic: BluetoothGattCharacteristic? = null
    private var clickCountCharacteristic: BluetoothGattCharacteristic? = null

    // Holds the attempt in flight so the notification callback (set once per
    // session) can write to whichever file is currently being received.
    private val activeTransfer = AtomicReference<FileTransferAttempt?>(null)

    init {
        // Fail the attempt in flight immediately on disconnect rather than
        // waiting for the no-data timeout to expire. The library calls
        // onDeviceDisconnected on the main thread; closing the channel is
        // thread-safe.
        setConnectionObserver(object : ConnectionObserver {
            override fun onDeviceDisconnected(device: BluetoothDevice, reason: Int) {
                activeTransfer.get()?.close(IOException("Pendant disconnected during transfer"))
            }
            override fun onDeviceConnecting(device: BluetoothDevice) = Unit
            override fun onDeviceConnected(device: BluetoothDevice) = Unit
            override fun onDeviceFailedToConnect(device: BluetoothDevice, reason: Int) = Unit
            override fun onDeviceReady(device: BluetoothDevice) = Unit
            override fun onDeviceDisconnecting(device: BluetoothDevice) = Unit
        })
    }

    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        val service = gatt.getService(SERVICE_UUID) ?: return false
        fileCountCharacteristic = service.getCharacteristic(CHARACTERISTIC_FILE_COUNT_UUID)
        fileInfoCharacteristic = service.getCharacteristic(CHARACTERISTIC_FILE_INFO_UUID)
        audioDataCharacteristic = service.getCharacteristic(CHARACTERISTIC_AUDIO_DATA_UUID)
        commandCharacteristic = service.getCharacteristic(CHARACTERISTIC_COMMAND_UUID)
        // Voltage is optional — older firmware may not expose it.
        voltageCharacteristic = service.getCharacteristic(CHARACTERISTIC_VOLTAGE_UUID)
        pairingCharacteristic = service.getCharacteristic(CHARACTERISTIC_PAIRING_UUID)
        // Required rather than optional: a pendant clicks its button to run the
        // same slots as the ring, and firmware without this characteristic
        // predates that feature, so syncing it would silently drop clicks.
        clickCountCharacteristic = service.getCharacteristic(CHARACTERISTIC_CLICK_COUNT_UUID)
        return fileCountCharacteristic != null
            && fileInfoCharacteristic != null
            && audioDataCharacteristic != null
            && commandCharacteristic != null
            && pairingCharacteristic != null
            && clickCountCharacteristic != null
    }

    override fun onServicesInvalidated() {
        fileCountCharacteristic = null
        fileInfoCharacteristic = null
        audioDataCharacteristic = null
        commandCharacteristic = null
        voltageCharacteristic = null
        pairingCharacteristic = null
        clickCountCharacteristic = null
    }

    override fun initialize() {
        // MTU negotiation is done in connectTo() via suspend() so it completes
        // before any GATT reads/writes. Nothing to do here.
    }

    /**
     * Connect to a pendant device with a 10-second timeout.
     * MTU negotiation is performed immediately after connection so it completes
     * before readPairingStatus() or any other GATT operation is called.
     */
    suspend fun connectTo(device: BluetoothDevice) {
        connect(device)
            .retry(3, 200)
            .timeout(10_000)
            .useAutoConnect(false)
            .suspend()
        withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { requestMtu(REQUESTED_MTU).suspend() }
    }

    /**
     * Reads the pairing characteristic. Returns 0x00 if the pendant is
     * unclaimed, or 0x01 if it is already claimed by a token.
     */
    suspend fun readPairingStatus(): Int {
        val characteristic = pairingCharacteristic
            ?: throw IllegalStateException("Not connected or service not discovered.")
        val data = withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { readCharacteristic(characteristic).suspend() }
        return (data.value?.firstOrNull()?.toInt() ?: 0) and 0xFF
    }

    /**
     * Writes 16 token bytes to the pairing characteristic. If the pendant
     * rejects the token (wrong token on a claimed device), it will disconnect
     * us — the caller detects this via the connection state.
     */
    suspend fun writePairingToken(token: ByteArray) {
        val characteristic = pairingCharacteristic
            ?: throw IllegalStateException("Not connected or service not discovered.")
        withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) {
            writeCharacteristic(
                characteristic,
                token,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ).suspend()
        }
    }

    /**
     * Reads the click count of the last completed button gesture. The firmware
     * clears the count on an authenticated read, so each gesture is delivered
     * once; an unauthenticated read returns 0 and leaves it for the owner.
     */
    suspend fun readClickCount(): Int {
        val characteristic = clickCountCharacteristic
            ?: throw IllegalStateException("Not connected or service not discovered.")
        val data = withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { readCharacteristic(characteristic).suspend() }
        return (data.value?.firstOrNull()?.toInt() ?: 0) and 0xFF
    }

    suspend fun readFileCount(): Int {
        val characteristic = fileCountCharacteristic
            ?: throw IllegalStateException("Not connected or service not discovered.")
        val data = withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { readCharacteristic(characteristic).suspend() }
        return ByteBuffer.wrap(data.value!!)
            .order(ByteOrder.LITTLE_ENDIAN)
            .short
            .toInt() and 0xFFFF
    }

    suspend fun readFileInfo(): Int {
        val characteristic = fileInfoCharacteristic
            ?: throw IllegalStateException("Not connected or service not discovered.")
        val data = withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { readCharacteristic(characteristic).suspend() }
        return ByteBuffer.wrap(data.value!!)
            .order(ByteOrder.LITTLE_ENDIAN)
            .int
    }

    /**
     * Reads the battery voltage in millivolts from the optional voltage
     * characteristic. Returns null if the characteristic is absent (older
     * firmware), so callers must handle both cases.
     */
    suspend fun readVoltageMillivolts(): Int? {
        val characteristic = voltageCharacteristic ?: return null
        val data = withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { readCharacteristic(characteristic).suspend() }
        return ByteBuffer.wrap(data.value!!)
            .order(ByteOrder.LITTLE_ENDIAN)
            .short
            .toInt() and 0xFFFF
    }

    private suspend fun writeCommand(command: Byte) {
        val characteristic = commandCharacteristic
            ?: throw IllegalStateException("Not connected or service not discovered.")
        withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) {
            writeCharacteristic(
                characteristic,
                byteArrayOf(command),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ).suspend()
        }
    }

    /**
     * Enables audio data notifications for the session. Must be called once
     * before the file transfer loop. The notification callback hands each chunk
     * to whichever attempt is currently active, so it survives across multiple
     * files without re-toggling the CCCD.
     */
    suspend fun enableAudioNotifications() {
        val audioCharacteristic = audioDataCharacteristic
            ?: throw IllegalStateException("Not connected or service not discovered.")
        setNotificationCallback(audioCharacteristic).with { _: BluetoothDevice, data: Data ->
            val chunk = data.value ?: return@with
            val attempt = activeTransfer.get() ?: return@with
            if (!attempt.offer(chunk)) {
                // Only a stream a previous attempt abandoned can still deliver
                // here; counting those bytes would shift the next file's data.
                Log.w(TAG, "[SyncDebug] Dropped ${chunk.size} bytes that arrived outside this attempt's stream.")
            }
        }
        withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { enableNotifications(audioCharacteristic).suspend() }
    }

    /**
     * Disables audio data notifications. Called once after the file transfer
     * loop completes (or fails). Errors are swallowed by the caller so a dead
     * connection does not mask the original failure.
     */
    suspend fun disableAudioNotifications() {
        val audioCharacteristic = audioDataCharacteristic ?: return
        withTimeout(GATT_OPERATION_TIMEOUT_MILLIS) { disableNotifications(audioCharacteristic).suspend() }
    }

    /**
     * Request and download one file from the pendant. Each attempt reassembles
     * into its own [FileTransferAttempt] without toggling CCCD — the
     * notification subscription is managed at session level by
     * enableAudioNotifications() / disableAudioNotifications().
     *
     * Returns the raw IMA ADPCM file data (header + payload), or null if
     * the file is empty (corrupt or aborted recording).
     */
    suspend fun requestNextFile(): ByteArray? {
        for (attemptNumber in 1..MAX_FILE_TRANSFER_ATTEMPTS) {
            if (attemptNumber > 1) {
                Log.w(TAG, "Retrying file transfer (attempt $attemptNumber/$MAX_FILE_TRANSFER_ATTEMPTS).")
            }

            // A fresh attempt per retry: a chunk the abandoned stream still
            // delivers lands in the old instance's channel and is discarded, so
            // it cannot pad the byte count of this attempt.
            val attempt = FileTransferAttempt()
            // Publish the attempt before sending the command so no chunk can
            // arrive between the command write and the state swap. It is not
            // armed yet, so those chunks are dropped rather than reassembled.
            activeTransfer.set(attempt)

            try {
                writeCommand(COMMAND_REQUEST_NEXT)

                // Brief pause for the pendant to prepare the file info.
                kotlinx.coroutines.delay(100)

                val expectedSize = readFileInfo()
                Log.d(TAG, "Expecting $expectedSize bytes.")

                // Empty files are corrupt or aborted recordings; signal null
                // so the caller can skip without retrying.
                if (expectedSize == 0) {
                    Log.w(TAG, "File is empty, skipping.")
                    return null
                }

                attempt.expect(expectedSize)

                // Arm before the write: the firmware's write callback only
                // queues the command on the NimBLE host task while loop(), on
                // the Arduino task, can stream the first chunk before the host
                // task has sent the ATT response. Arming afterwards would drop
                // that chunk on every retry. Everything received up to here is
                // still dropped, which covers chunks of an abandoned stream.
                attempt.arm()

                // Tell the firmware to begin the notification stream now that
                // the GATT read of file_info is complete. Sending this before
                // the read would race notifications against the read response.
                writeCommand(COMMAND_START_STREAM)
                Log.d(TAG, "[SyncDebug] START_STREAM sent.")

                val data = attempt.receive()
                Log.d(TAG, "[SyncDebug] Received ${data.size} bytes.")
                return data
            } catch (exception: Exception) {
                if (exception is CancellationException && exception !is TimeoutCancellationException) throw exception
                Log.w(
                    TAG,
                    "[SyncDebug] Transfer failed: received ${attempt.receivedByteCount} of " +
                        "${attempt.expectedSize} bytes. $exception",
                )
            } finally {
                activeTransfer.set(null)
            }
        }

        throw RuntimeException(
            "Failed to transfer file after $MAX_FILE_TRANSFER_ATTEMPTS attempts."
        )
    }

    suspend fun acknowledgeFile() {
        Log.d(TAG, "[SyncDebug] Sending ACK_RECEIVED command.")
        writeCommand(COMMAND_ACK_RECEIVED)
        Log.d(TAG, "[SyncDebug] ACK_RECEIVED command written successfully.")
    }

    suspend fun syncDone() {
        try {
            writeCommand(COMMAND_SYNC_DONE)
        } catch (exception: Exception) {
            Log.w(TAG, "SYNC_DONE write failed: $exception")
        }
    }

    companion object {
        private const val TAG = "PendantBle"
    }
}
