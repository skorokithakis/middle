package com.middle.app.ble

/**
 * Decides when the pendant loop may start its scan. Free of Android
 * dependencies so the rules can be unit tested directly.
 *
 * The rules exist because Android refuses scan starts beyond five in 30
 * seconds per app and does not report the refusal anywhere the app can see it:
 * `onScanFailed` is not called, so a refused start is indistinguishable from a
 * pending one. Never starting too soon is therefore the only way to keep the
 * scan alive.
 */
object PendantScanPolicy {

    enum class Action {
        START,
        STOP_AND_START,
        STOP,
        WAIT,
    }

    /**
     * [nowMillis] and [lastStartMillis] come from
     * `SystemClock.elapsedRealtime()`, so an age computed from them survives the
     * CPU being suspended. [lastStartMillis] is null until this process has
     * requested a scan.
     */
    fun decide(
        nowMillis: Long,
        lastStartMillis: Long?,
        scanRunning: Boolean,
        bluetoothOn: Boolean,
    ): Action {
        // Turning Bluetooth off kills the scan without any callback, and
        // nothing can be started until the radio is back, so this is the only
        // case that reports the scan as gone while it is believed to run.
        if (!bluetoothOn) return if (scanRunning) Action.STOP else Action.WAIT

        val sinceLastStart = lastStartMillis?.let { nowMillis - it }

        if (scanRunning) {
            // A running scan necessarily has a start time. Android 14+ quietly
            // drops a filtered scan to SCAN_MODE_LOW_POWER after 10 minutes, so
            // it is restarted at 8; an age beyond the limit also means the
            // 30 second minimum has long passed.
            val age = sinceLastStart ?: return Action.WAIT
            return if (age >= SCAN_MAX_AGE_MILLIS) Action.STOP_AND_START else Action.WAIT
        }

        // No start has been requested yet, so no quota can have been spent.
        if (sinceLastStart == null) return Action.START
        return if (sinceLastStart >= SCAN_MIN_START_INTERVAL_MILLIS) Action.START else Action.WAIT
    }
}
