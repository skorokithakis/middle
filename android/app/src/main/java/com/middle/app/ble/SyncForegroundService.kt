package com.middle.app.ble

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.middle.app.MainActivity
import com.middle.app.MiddleApplication
import com.middle.app.R
import com.middle.app.data.ActionRunner
import com.middle.app.data.ClickActionRunner
import com.middle.app.data.PipelineQueue
import com.middle.app.data.RecordingsRepository
import com.middle.app.data.Settings
import com.middle.app.data.WebhookClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SyncForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // The pendant loop's per-device sync, launched in the service scope rather
    // than as a child of the loop job, so it has to be cancelled explicitly or
    // a pendant transfer would keep running after the device type changed.
    private var syncJob: Job? = null

    // Each device type owns its own loop job so a switch can leave the loop
    // that is still wanted running. Written on the main thread and read by the
    // scan callback, which the platform calls on a binder thread.
    @Volatile
    private var pendantLoopJob: Job? = null
    private var ringLoopJob: Job? = null

    // Completes once every ring loop started so far has stopped. A new ring
    // loop waits for this instead of only for the job it replaces, because a
    // middle loop can be cancelled while it is still waiting and would
    // otherwise let two vendor sessions run at once during a rapid switch.
    private var ringLoopsSettled: Job? = null

    // Written on the main thread and by the scan callback, which the platform
    // calls on a binder thread.
    @Volatile
    private var scanning = false

    // elapsedRealtime() of the last scan request this process made, null until
    // one is made. It outlives a single loop so a restart of the pendant loop
    // cannot spend quota that the previous one just used.
    private var lastScanStartMillis: Long? = null

    // Set when the selected ring changed while the ring loop was live. The old
    // session can commit an index for the old ring after the setter has reset
    // it, so the fresh session re-resets once the old one is torn down.
    private var pendingRingIndexReset = false

    // Whether the pending reset comes from a re-pair of the selected ring,
    // whose cleared store must be imported rather than skipped as a backlog.
    // An address change keeps the skip.
    private var pendingRingBacklogDecided = false

    private lateinit var repository: RecordingsRepository
    private lateinit var settings: Settings
    private lateinit var pipelineQueue: PipelineQueue
    private lateinit var clickActionRunner: ClickActionRunner

    // One tracker per device slot. A tracker only publishes a reading for the
    // key it has selected, so the pendant's reading and the ring's cannot
    // overwrite each other while both loops run.
    private val pendantBatteryTracker = BatteryVoltageTracker()
    private val ringBatteryTracker = BatteryVoltageTracker()

    private val sessionChangeListener: (Settings.SessionChange) -> Unit = { change ->
        when (change) {
            Settings.SessionChange.DEVICE_TYPE -> {
                val deviceType = settings.deviceType
                // Ignore writes that set the value that is already running; the
                // radio buttons call the setter even when the option is already
                // selected.
                if (deviceType != activeDeviceType.value) {
                    applyDeviceType(deviceType)
                }
            }
            Settings.SessionChange.RING_DEVICE_ADDRESS -> {
                // The running ring session caches the old ring's address and
                // index, so a new address invalidates it even though the loop
                // itself does not change.
                if (Settings.usesRing(settings.deviceType)) {
                    restartRingLoop()
                } else {
                    // Clear a pending re-pair's import decision: this is a
                    // different ring, whose existing backlog must keep being
                    // skipped if the ring loop starts later.
                    pendingRingIndexReset = true
                    pendingRingBacklogDecided = false
                }
            }
        }
    }

    // An SOS reset clears the ring's collection store and always needs a new
    // pairing, so the ring numbers its collections from 0 while the stored
    // index stays high. Resetting on the bond broadcast is what lets the next
    // session ask for those collections at all.
    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val state = intent.getIntExtra(
                BluetoothDevice.EXTRA_BOND_STATE,
                BluetoothDevice.BOND_NONE,
            )
            if (state != BluetoothDevice.BOND_BONDED) return
            // The same bonded state can be broadcast more than once; reacting
            // to a repeat would reset a session that may already be importing.
            val previousState = intent.getIntExtra(
                BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                BluetoothDevice.BOND_NONE,
            )
            if (previousState == BluetoothDevice.BOND_BONDED) return
            val device = bondedDevice(intent) ?: return
            val selectedAddress = settings.ringDeviceAddress
            if (selectedAddress.isEmpty() ||
                !device.address.equals(selectedAddress, ignoreCase = true)
            ) {
                return
            }
            // Clear the index immediately as well as in the fresh session, so
            // the reset is not lost if the service dies before the restarted
            // loop starts, and it also applies when the device type does not
            // use the ring.
            settings.resetRingIndexForRepair()
            if (Settings.usesRing(settings.deviceType)) {
                restartRingLoop(importBacklog = true)
            } else {
                pendingRingIndexReset = true
                pendingRingBacklogDecided = true
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun bondedDevice(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    override fun onCreate() {
        super.onCreate()
        repository = (application as MiddleApplication).repository
        settings = Settings(this)
        pipelineQueue = (application as MiddleApplication).pipelineQueue
        val actionRunner = ActionRunner(this)
        clickActionRunner = ClickActionRunner(
            clickActions = { settings.clickActions },
            runAction = { hit -> actionRunner.run(hit, transcript = "") },
            postWebhook = { url, template ->
                WebhookClient.post(url, transcript = "", rest = "", bodyTemplate = template)
            },
            hangUpClickCount = { settings.hangUpClickCount },
            endCall = { actionRunner.endCall() },
        )
        startForegroundNotification(getString(R.string.sync_notification_idle))
        settings.addSessionChangeListener(sessionChangeListener)
        // The broadcast comes from the Bluetooth process, so NOT_EXPORTED
        // suppresses it on API 33 and above; EXPORTED delivers it there and
        // works on older releases through ContextCompat. The action is a
        // protected system broadcast, so no other app can forge it.
        ContextCompat.registerReceiver(
            this,
            bondStateReceiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        applyDeviceType(settings.deviceType)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterReceiver(bondStateReceiver)
        settings.removeSessionChangeListener(sessionChangeListener)
        stopPendantLoop()
        stopRingLoop()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundNotification(text: String) {
        val notification = NotificationCompat.Builder(this, MiddleApplication.SYNC_CHANNEL_ID)
            .setContentTitle(getString(R.string.sync_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()
        startForeground(MiddleApplication.SYNC_NOTIFICATION_ID, notification)
    }

    private fun updateNotification(text: String) {
        _syncState.value = text
        startForegroundNotification(text)
    }

    /**
     * Switches to [deviceType]. Each loop starts or stops only when its own
     * wanted state changes, so a pendant sync in progress survives a change
     * from pendant to both and a running ring session survives the reverse.
     */
    private fun applyDeviceType(deviceType: String) {
        val ringWasRunning = ringLoopJob?.isActive == true
        _activeDeviceType.value = deviceType
        if (Settings.usesPendant(deviceType)) startPendantLoop() else stopPendantLoop()
        if (Settings.usesRing(deviceType)) startRingLoop() else stopRingLoop()
        // The ring loop writes this when it starts, but it keeps running while
        // the pendant loop is stopped, so nothing else would replace the
        // pendant's last status text when only the ring is left.
        if (ringWasRunning && deviceType == Settings.DEVICE_TYPE_RING) {
            updateNotification(getString(R.string.sync_notification_ring_waiting))
        }
    }

    private fun startPendantLoop() {
        val previousLoop = pendantLoopJob
        if (previousLoop?.isActive == true) return
        // The pendant restores the last reading saved for it, so the bar shows
        // its value again before it reconnects instead of resetting to N/A on
        // every restart.
        _pendantBatteryVoltage.value = pendantBatteryTracker.select(
            PENDANT_DEVICE_KEY,
            settings.lastBatteryVoltage(PENDANT_DEVICE_KEY),
        )
        // Waiting for the old loop keeps its teardown from stopping the new
        // loop's scan, which uses the same scanner and callback.
        pendantLoopJob = scope.launch {
            previousLoop?.join()
            runPendantSyncLoop()
        }
    }

    /**
     * Stops the pendant loop and everything it owns. The scan and the in-flight
     * sync belong to this loop, so the ring loop never touches either.
     */
    private fun stopPendantLoop() {
        pendantLoopJob?.cancel()
        syncJob?.cancel()
        syncJob = null
        // The loop's finally would stop this too, but doing it here means the
        // scan is gone before the ring loop starts scanning.
        stopScan()
    }

    private fun startRingLoop() {
        if (ringLoopJob?.isActive == true) return
        launchRingLoop()
    }

    /**
     * Replaces the running ring loop, which is what a ring address change or
     * re-pair needs: the session caches the old ring's address and index.
     */
    private fun restartRingLoop(importBacklog: Boolean = false) {
        // The address setter reset the index, but a completion from the old
        // session can commit over the reset before it stops. The fresh session
        // re-resets once the old one has been joined, so it cannot be
        // overwritten by it.
        pendingRingIndexReset = true
        pendingRingBacklogDecided = importBacklog
        ringLoopJob?.cancel()
        launchRingLoop()
    }

    private fun launchRingLoop() {
        val ringDeviceKey =
            batteryDeviceKey(Settings.DEVICE_TYPE_RING, settings.ringDeviceAddress)
        // Restoring the new ring's own stored reading stops the previous
        // ring's value from being shown while the new one reconnects.
        _ringBatteryVoltage.value = ringBatteryTracker.select(
            ringDeviceKey,
            settings.lastBatteryVoltage(ringDeviceKey),
        )
        val previousLoopsSettled = ringLoopsSettled
        val loopJob = scope.launch {
            previousLoopsSettled?.join()
            runRingSyncLoop(ringDeviceKey)
        }
        ringLoopJob = loopJob
        // Covers this loop's own teardown, including the bounded wait for the
        // vendor session, so a loop that replaces it never starts alongside it.
        ringLoopsSettled = scope.launch {
            previousLoopsSettled?.join()
            loopJob.join()
        }
    }

    /** Stops the ring loop. The pendant loop is left alone. */
    private fun stopRingLoop() {
        ringLoopJob?.cancel()
    }

    private suspend fun runPendantSyncLoop() {
        updateNotification(getString(R.string.sync_notification_scanning))
        try {
            // One scan stays up for the whole loop. Starting and stopping it
            // per window spent Android's five-starts-in-30-seconds quota within
            // 15 seconds and the refusals were silent, so the loop now only
            // ever reacts to the rules in PendantScanPolicy.
            while (true) {
                val now = SystemClock.elapsedRealtime()
                when (
                    PendantScanPolicy.decide(
                        nowMillis = now,
                        lastStartMillis = lastScanStartMillis,
                        scanRunning = scanning,
                        bluetoothOn = isBluetoothEnabled(),
                    )
                ) {
                    PendantScanPolicy.Action.START -> startScan(now)
                    PendantScanPolicy.Action.STOP_AND_START -> {
                        stopScan()
                        startScan(now)
                    }
                    PendantScanPolicy.Action.STOP -> stopScan()
                    PendantScanPolicy.Action.WAIT -> Unit
                }
                // Polling rather than sleeping until the next deadline keeps
                // the age check honest: delay() does not advance while the CPU
                // is suspended, but elapsedRealtime() does.
                delay(SCAN_LOOP_POLL_MILLIS)
            }
        } finally {
            // The loop owns the scan, so cancelling the loop takes it down even
            // when the caller did not stop it.
            stopScan()
        }
    }

    private suspend fun runRingSyncLoop(ringDeviceKey: String) {
        // Deliberately fixed: ring transfers are fast enough that surfacing the
        // vendor's per-collection progress is not worth the extra state.
        //
        // The ring owns the status text only when it is the only device running;
        // in both mode the pendant loop's text stays on screen.
        if (activeDeviceType.value == Settings.DEVICE_TYPE_RING) {
            updateNotification(getString(R.string.sync_notification_ring_waiting))
        }
        while (true) {
            // Each attempt gets a fresh session. The IndexSyncLoop seeds the
            // collection index from Settings when it is constructed, so after a
            // failed save the retry asks the ring for the collection whose save
            // failed instead of trusting the vendor's already-advanced index.
            // The session scope is a child of this loop, so everything the
            // vendor launches into it is torn down with the loop. Transcription
            // is queued and runs outside this session scope, so cancelling the
            // session cannot affect it.
            val sessionJob = SupervisorJob(coroutineContext[Job])
            val sessionScope = CoroutineScope(sessionJob + Dispatchers.Main)
            if (pendingRingIndexReset) {
                // The address setter reset the index, but a completion from the
                // previous ring can have committed over the reset in between.
                // The previous session has been joined by the time this loop
                // starts, so resetting now cannot be overwritten by it.
                pendingRingIndexReset = false
                val importBacklog = pendingRingBacklogDecided
                pendingRingBacklogDecided = false
                if (importBacklog) {
                    settings.resetRingIndexForRepair()
                } else {
                    settings.lastSuccessfulCollectionIndex = null
                }
            }
            try {
                val indexSyncLoop = IndexSyncLoop(
                    context = this,
                    settings = settings,
                    repository = repository,
                    scope = sessionScope,
                    onRecordingSaved = { _, filename ->
                        postNewRecordingNotification()
                        if (settings.transcriptionEnabled) {
                            pipelineQueue.enqueue(filename)
                        }
                    },
                    onBacklogSkipped = { count -> postBacklogSkippedNotification(count) },
                    onBatteryVoltage = { millivolts ->
                        // reportRing returns null for a null/zero reading or a
                        // device that is no longer selected, so only a real
                        // reading for this ring is published and persisted.
                        ringBatteryTracker.reportRing(ringDeviceKey, millivolts)?.let { text ->
                            _ringBatteryVoltage.value = text
                            settings.setLastBatteryVoltage(ringDeviceKey, text)
                        }
                    },
                    onClicks = { clicks ->
                        // Fire-and-forget on the service scope rather than the
                        // session scope, so a session restart cannot cancel an
                        // in-flight webhook POST. The runner catches its own
                        // failures and never crashes the service.
                        scope.launch(Dispatchers.IO) { clickActionRunner.run(clicks) }
                    },
                )
                indexSyncLoop.run()
                Log.d(TAG, "Ring scan flow ended, restarting.")
            } catch (exception: Exception) {
                // The pendant path likewise logs a failed sync and returns to
                // scanning, so a failed ring session must not stop syncing.
                Log.e(TAG, "Ring sync loop failed, restarting.", exception)
            } finally {
                // Cancel and join rather than cancel and hope: the vendor's own
                // cleanup cannot be confirmed from the stripped AAR, so the
                // session must not be considered done while anything it started
                // is still running. The join must still happen when this loop is
                // being cancelled, hence NonCancellable.
                //
                // The wait is bounded because the vendor session ships native
                // code and coroutine cancellation cannot interrupt a blocking
                // JNI call. Without a bound, a hang inside the vendor would trap
                // this NonCancellable join forever, so even stopping the loop could
                // not break it and ring sync would stay dead until the app was
                // force-stopped. The bound keeps a vendor hang from killing our
                // own loop, and the warning makes the choice explicit: if it
                // ever fires we find out, instead of guessing whether the vendor
                // stopped.
                withContext(NonCancellable) {
                    sessionJob.cancel()
                    val sessionStopped = withTimeoutOrNull(SESSION_TEARDOWN_TIMEOUT_MILLIS) {
                        sessionJob.join()
                    }
                    if (sessionStopped == null) {
                        Log.w(
                            TAG,
                            "Vendor ring session did not stop within " +
                                "${SESSION_TEARDOWN_TIMEOUT_MILLIS}ms, abandoning the wait.",
                        )
                    }
                }
            }
            // Without a pause a run() that returns immediately would spin, and a
            // deterministic failure is retried forever by design. The pause is
            // long enough that a persistent failure cannot spend the whole
            // five-starts-in-30-seconds quota, which the pendant loop shares,
            // and silence the pendant scan.
            delay(RING_LOOP_RESTART_DELAY_MILLIS)
        }
    }

    private fun startScan(nowMillis: Long) {
        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        val adapter = bluetoothManager?.adapter ?: return
        val scanner = adapter.bluetoothLeScanner ?: return

        // When paired, filter by MAC so we only wake up for our pendant.
        // When not paired, filter by service UUID to discover any pendant.
        val filter = if (settings.isPaired) {
            ScanFilter.Builder()
                .setDeviceAddress(settings.pairedDeviceAddress)
                .build()
        } else {
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()
        }

        // BALANCED listens 183 ms out of every 730 ms with the screen on or
        // off for a foreground service, which finds a pendant that advertises
        // for 10 s well within that window. LOW_LATENCY spends four times the
        // radio time for no benefit, and LOW_POWER with the screen off listens
        // only 512 ms in every 10.24 s, which can miss the whole window.
        val scanSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .build()

        // The start spends quota the moment it is requested, even when the
        // platform refuses it silently, so the timestamp is taken before the
        // call and not after it.
        lastScanStartMillis = nowMillis

        try {
            scanner.startScan(listOf(filter), scanSettings, scanCallback)
            scanning = true
            Log.d(TAG, "BLE scan started.")
        } catch (exception: SecurityException) {
            Log.e(TAG, "BLE scan permission denied: $exception")
        } catch (exception: IllegalStateException) {
            // The adapter can turn off between the null checks above and the
            // call, and the platform then throws instead of returning an error.
            // Leaving scanning false lets the policy's 30 s rule retry it once
            // the radio is back.
            scanning = false
            Log.e(TAG, "BLE scan unavailable: $exception")
        }
    }

    private fun isBluetoothEnabled(): Boolean =
        getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    private fun stopScan() {
        if (!scanning) return
        // Cleared before the platform call: with Bluetooth off the scanner is
        // null and the platform has already dropped the scan, so returning
        // early here would leave the loop believing a scan is still up and
        // never restart it when the radio comes back.
        scanning = false
        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner ?: return
        try {
            scanner.stopScan(scanCallback)
        } catch (exception: SecurityException) {
            Log.e(TAG, "Failed to stop scan: $exception")
        } catch (exception: IllegalStateException) {
            // Same race as in startScan: Bluetooth can be off by the time the
            // stop reaches the platform, which throws rather than returning.
            Log.e(TAG, "Failed to stop scan: $exception")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            // A result can still arrive after the scanner was stopped, so ignore
            // it unless the pendant loop is the one running the scan.
            if (pendantLoopJob?.isActive != true) return
            // The scan stays up while a sync runs, so a pendant that keeps
            // advertising during one is ignored rather than starting a second
            // sync. This also covers the results that keep coming for the few
            // seconds after the pendant connects.
            if (syncJob?.isActive == true) return

            Log.d(TAG, "Found pendant: ${result.device.address}")
            syncJob = scope.launch { syncWithDevice(result) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "BLE scan failed with error code: $errorCode")
            // The platform can fail a start that still registered this
            // callback (SCAN_FAILED_ALREADY_STARTED), and a registration left
            // behind makes every later start fail the same way. Unregister it
            // before marking the scan down.
            val scanner = getSystemService(BluetoothManager::class.java)
                ?.adapter?.bluetoothLeScanner
            if (scanner != null) {
                try {
                    scanner.stopScan(this)
                } catch (exception: SecurityException) {
                    Log.e(TAG, "Failed to unregister failed scan: $exception")
                } catch (exception: IllegalStateException) {
                    Log.e(TAG, "Failed to unregister failed scan: $exception")
                }
            }
            // A refused start never reaches this callback, so the only useful
            // recovery is to treat the scan as down and let the loop start it
            // again once the minimum start interval allows. This runs on a
            // binder thread, hence the volatile flag.
            scanning = false
        }
    }

    private suspend fun syncWithDevice(scanResult: ScanResult) {
        val manager = PendantBleManager(this)
        try {
            updatePendantStatus(getString(R.string.sync_notification_connecting))
            manager.connectTo(scanResult.device)
            Log.d(TAG, "Connected to pendant.")

            val pairingStatus = manager.readPairingStatus()
            if (settings.isPaired) {
                // We have a stored token — write it so the firmware can verify us.
                manager.writePairingToken(hexToBytes(settings.pairingToken))
                Log.d(TAG, "[sync] token sent to pendant.")
            } else {
                if (pairingStatus == 0x00) {
                    // Pendant is unclaimed — claim it with a fresh random token.
                    val token = generatePairingToken()
                    manager.writePairingToken(token)
                    settings.pairingToken = bytesToHex(token)
                    settings.pairedDeviceAddress = scanResult.device.address
                    Log.d(TAG, "[sync] pendant claimed, stored token and MAC.")
                } else {
                    // Pendant is already claimed by a different device.
                    Log.w(TAG, "[sync] pendant already claimed, skipping.")
                    return
                }
            }

            // The read consumes the firmware's pending count and its advertising
            // window, so it happens on every sync even when no slot is bound.
            // Running the gesture on the service's IO dispatcher, as the ring's
            // clicks are, keeps a webhook from delaying the file transfer.
            val clicks = manager.readClickCount()
            Log.d(TAG, "[sync] readClickCount() returned $clicks.")
            if (clicks > 0) {
                scope.launch(Dispatchers.IO) { clickActionRunner.run(clicks) }
            }

            val millivolts = manager.readVoltageMillivolts()
            if (millivolts != null) {
                val formatted = formatBatteryVoltage(millivolts)
                pendantBatteryTracker.reportPendant(PENDANT_DEVICE_KEY, millivolts)
                    ?.let { _pendantBatteryVoltage.value = it }
                settings.setLastBatteryVoltage(PENDANT_DEVICE_KEY, formatted)
                Log.d(TAG, "Battery voltage: $formatted ($millivolts mV)")
                maybePostBatteryLowNotification(millivolts)
            } else {
                pendantBatteryTracker.reportUnavailable(PENDANT_DEVICE_KEY)
                    ?.let { _pendantBatteryVoltage.value = it }
                settings.setLastBatteryVoltage(PENDANT_DEVICE_KEY, UNKNOWN_BATTERY_VOLTAGE)
                Log.d(TAG, "Voltage characteristic not available.")
            }

            updatePendantStatus(getString(R.string.sync_notification_syncing))
            val fileCount = manager.readFileCount()
            Log.d(TAG, "[SyncDebug] readFileCount() returned $fileCount.")

            if (fileCount == 0) {
                manager.syncDone()
                return
            }

            // Enable notifications once for the whole session to avoid rapid
            // CCCD churn that destabilises the GATT link between files.
            manager.enableAudioNotifications()
            try {
                for (i in 0 until fileCount) {
                    Log.d(TAG, "Requesting file ${i + 1}/$fileCount...")
                    updatePendantStatus("Syncing file ${i + 1}/$fileCount...")

                    val imaData = manager.requestNextFile()
                    Log.d(TAG, "[SyncDebug] requestNextFile() returned ${if (imaData == null) "null" else "${imaData.size} bytes"}.")

                    // Empty files are corrupt or aborted recordings. ACK to delete
                    // them from the pendant and continue to the next file.
                    if (imaData == null) {
                        Log.d(TAG, "[SyncDebug] Skipping empty file ${i + 1}/$fileCount, sending ACK.")
                        manager.acknowledgeFile()
                        Log.d(TAG, "[SyncDebug] ACK sent for empty file ${i + 1}/$fileCount.")
                        delay(300)
                        continue
                    }

                    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val filename = "recording_${timestamp}_$i.m4a"
                    // The pendant firmware records at 16000 Hz; state it here so
                    // the encoder does not assume a rate for other sources.
                    val audioFile = repository.saveEncodedRecording(imaData, filename, 16000)
                    Log.d(TAG, "[SyncDebug] saveEncodedRecording() returned path=${audioFile.absolutePath} size=${audioFile.length()} bytes.")
                    postNewRecordingNotification()

                    manager.acknowledgeFile()
                    Log.d(TAG, "[SyncDebug] ACK sent for file ${i + 1}/$fileCount.")
                    if (settings.transcriptionEnabled) {
                        pipelineQueue.enqueue(filename)
                    }
                    // Brief pause between files to let the pendant settle before
                    // the next COMMAND_REQUEST_NEXT, reducing GATT instability.
                    delay(300)
                }

                val remainingFileCount = manager.readFileCount()
                Log.d(TAG, "[SyncDebug] Post-loop readFileCount() returned $remainingFileCount (expected 0 if all ACKs were processed).")
            } finally {
                try {
                    manager.disableAudioNotifications()
                } catch (exception: Exception) {
                    Log.w(TAG, "disableAudioNotifications error (connection may be dead): $exception")
                }
            }
            // SYNC_DONE is the last thing sent: the pendant drops the link as
            // soon as it processes it, so anything written afterwards (the
            // notification disable above used to be) would fail on a dead link
            // and log a warning on every successful sync.
            manager.syncDone()
            Log.d(TAG, "[SyncDebug] Sync complete, $fileCount file(s) transferred.")
        } catch (exception: Exception) {
            Log.e(TAG, "[SyncDebug] Sync failed.", exception)
        } finally {
            try {
                manager.disconnect().enqueue()
            } catch (exception: Exception) {
                Log.w(TAG, "Disconnect error: $exception")
            }
            // A manager is built per sync, and its constructor registers a
            // pairing-request broadcast receiver that only close() unregisters;
            // the library's own cleanup after a disconnect does not. Without
            // this the app reached Android's limit of 1000 receivers and
            // crashed after about a thousand syncs. close() also closes the
            // GATT client, so it is safe when the disconnect above is still
            // queued behind a cancelled request.
            manager.close()
            updatePendantStatus(getString(R.string.sync_notification_scanning))
        }
    }

    /**
     * Writes the pendant loop's status text. The per-device sync runs as its
     * own job, so it can still be finishing when the loop that started it has
     * been replaced by the ring loop; writing then would overwrite the ring
     * loop's fixed text.
     */
    private fun updatePendantStatus(text: String) {
        if (pendantLoopJob?.isActive != true) return
        updateNotification(text)
    }

    private fun maybePostBatteryLowNotification(millivolts: Int) {
        if (millivolts >= BATTERY_LOW_THRESHOLD_MV) return
        val now = System.currentTimeMillis()
        if (now - settings.lastBatteryNotificationTime < BATTERY_LOW_DEBOUNCE_MS) return

        val notification = NotificationCompat.Builder(this, MiddleApplication.BATTERY_LOW_CHANNEL_ID)
            .setContentTitle(getString(R.string.battery_low_notification_title))
            .setContentText(getString(R.string.battery_low_notification_text))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setAutoCancel(true)
            .build()
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(MiddleApplication.BATTERY_LOW_NOTIFICATION_ID, notification)
        settings.lastBatteryNotificationTime = now
        Log.d(TAG, "Battery low notification posted ($millivolts mV).")
    }

    /**
     * Posts (or replaces) the "new recording added" notification. A fixed ID is
     * used so several recordings saved during one sync collapse into a single
     * notification instead of stacking up.
     *
     * Suppressing this while the app is in the foreground was considered and
     * rejected; the notification is wanted even when the app is on screen.
     */
    private fun postNewRecordingNotification() {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_RECORDINGS, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(this, MiddleApplication.NEW_RECORDING_CHANNEL_ID)
            .setContentTitle(getString(R.string.new_recording_notification_title))
            .setContentText(getString(R.string.new_recording_notification_text))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(MiddleApplication.NEW_RECORDING_NOTIFICATION_ID, notification)
        Log.d(TAG, "New recording notification posted.")
    }

    /**
     * Tells the user that a first ring sync left the recordings already on the
     * ring alone, so the empty import is expected rather than a failure.
     */
    private fun postBacklogSkippedNotification(count: Int) {
        val notification = NotificationCompat.Builder(this, MiddleApplication.NEW_RECORDING_CHANNEL_ID)
            .setContentTitle(getString(R.string.ring_backlog_skipped_notification_title))
            .setContentText(
                resources.getQuantityString(
                    R.plurals.ring_backlog_skipped_notification_text,
                    count,
                    count,
                ),
            )
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setAutoCancel(true)
            .build()
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(RING_BACKLOG_SKIPPED_NOTIFICATION_ID, notification)
        Log.d(TAG, "Ring backlog skip notification posted ($count skipped).")
    }

    private fun generatePairingToken(): ByteArray {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    companion object {
        private const val TAG = "SyncService"

        private const val BATTERY_LOW_THRESHOLD_MV = 3860
        private const val BATTERY_LOW_DEBOUNCE_MS = 6 * 60 * 60 * 1000L

        // A ring session restart is a scan start by the vendor library, and the
        // app's five-starts-in-30-seconds quota is shared with the pendant
        // loop. A failure that repeated every 500 ms would spend the whole
        // quota and silently stop the pendant scan, so the retry is slow enough
        // that a persistent failure cannot starve the other loop.
        private const val RING_LOOP_RESTART_DELAY_MILLIS = 30_000L

        // Long enough that a normal vendor teardown finishes, short enough that
        // a native hang does not keep ring sync stalled for long. Three seconds
        // is well above the instant that cooperative cancellation takes, so a
        // warning here means something is genuinely stuck in the vendor.
        private const val SESSION_TEARDOWN_TIMEOUT_MILLIS = 3000L

        private val _syncState = MutableStateFlow("Idle")
        val syncState: StateFlow<String> = _syncState

        // One reading per device slot: the pendant and the selected ring can
        // run together, so each keeps its own value instead of taking turns.
        private val _pendantBatteryVoltage = MutableStateFlow(UNKNOWN_BATTERY_VOLTAGE)
        val pendantBatteryVoltage: StateFlow<String> = _pendantBatteryVoltage

        private val _ringBatteryVoltage = MutableStateFlow(UNKNOWN_BATTERY_VOLTAGE)
        val ringBatteryVoltage: StateFlow<String> = _ringBatteryVoltage

        // The device type currently in effect, pendant, ring or both. The
        // recordings screen uses it to label the ring, to pick device-specific
        // copy, and to decide whether the card shows one line or two. Null
        // until the service has started its first loop.
        private val _activeDeviceType = MutableStateFlow<String?>(null)
        val activeDeviceType: StateFlow<String?> = _activeDeviceType

        // Never collides with the IDs MiddleApplication owns.
        private const val RING_BACKLOG_SKIPPED_NOTIFICATION_ID = 4
    }
}
