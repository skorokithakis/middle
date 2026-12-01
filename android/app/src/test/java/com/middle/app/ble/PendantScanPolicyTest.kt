package com.middle.app.ble

import com.middle.app.ble.PendantScanPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class PendantScanPolicyTest {

    private val start = 1_000_000L

    @Test
    fun firstScanStartsImmediately() {
        assertEquals(
            Action.START,
            PendantScanPolicy.decide(
                nowMillis = start,
                lastStartMillis = null,
                scanRunning = false,
                bluetoothOn = true,
            ),
        )
    }

    @Test
    fun aStartIsNeverAllowedWithinTheQuotaWindow() {
        fun decideAfter(millis: Long) = PendantScanPolicy.decide(
            nowMillis = start + millis,
            lastStartMillis = start,
            scanRunning = false,
            bluetoothOn = true,
        )

        assertEquals(Action.WAIT, decideAfter(0))
        assertEquals(Action.WAIT, decideAfter(1))
        assertEquals(Action.WAIT, decideAfter(29_999))
        assertEquals(Action.START, decideAfter(SCAN_MIN_START_INTERVAL_MILLIS))
        assertEquals(Action.START, decideAfter(SCAN_MIN_START_INTERVAL_MILLIS + 1))
    }

    @Test
    fun aRunningScanIsLeftAloneUntilItAges() {
        fun decideAfter(millis: Long) = PendantScanPolicy.decide(
            nowMillis = start + millis,
            lastStartMillis = start,
            scanRunning = true,
            bluetoothOn = true,
        )

        assertEquals(Action.WAIT, decideAfter(0))
        assertEquals(Action.WAIT, decideAfter(SCAN_MIN_START_INTERVAL_MILLIS))
        assertEquals(Action.WAIT, decideAfter(SCAN_MAX_AGE_MILLIS - 1))
        assertEquals(Action.STOP_AND_START, decideAfter(SCAN_MAX_AGE_MILLIS))
    }

    @Test
    fun aSuspendedCpuDoesNotFreezeTheScanAge() {
        // elapsedRealtime keeps counting during a long suspension, so a jump of
        // hours still ages the scan instead of leaving it running for ever.
        assertEquals(
            Action.STOP_AND_START,
            PendantScanPolicy.decide(
                nowMillis = start + 6 * 60 * 60 * 1000L,
                lastStartMillis = start,
                scanRunning = true,
                bluetoothOn = true,
            ),
        )
    }

    @Test
    fun bluetoothOffStopsTheScanAndBlocksStarts() {
        assertEquals(
            Action.STOP,
            PendantScanPolicy.decide(
                nowMillis = start,
                lastStartMillis = start,
                scanRunning = true,
                bluetoothOn = false,
            ),
        )
        assertEquals(
            Action.WAIT,
            PendantScanPolicy.decide(
                nowMillis = start + SCAN_MAX_AGE_MILLIS,
                lastStartMillis = start,
                scanRunning = false,
                bluetoothOn = false,
            ),
        )
        assertEquals(
            Action.WAIT,
            PendantScanPolicy.decide(
                nowMillis = start,
                lastStartMillis = null,
                scanRunning = false,
                bluetoothOn = false,
            ),
        )
    }
}
