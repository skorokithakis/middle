package com.middle.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTypeTest {

    @Test
    fun bothRunsThePendantLoopAndTheRingLoop() {
        // The whole Both mode rests on these two predicates; a mistake here
        // silently runs only one of the loops while the UI claims both.
        assertTrue(Settings.usesPendant(Settings.DEVICE_TYPE_BOTH))
        assertTrue(Settings.usesRing(Settings.DEVICE_TYPE_BOTH))
    }

    @Test
    fun eachSingleDeviceRunsOnlyItsOwnLoop() {
        assertTrue(Settings.usesPendant(Settings.DEVICE_TYPE_PENDANT))
        assertFalse(Settings.usesRing(Settings.DEVICE_TYPE_PENDANT))
        assertTrue(Settings.usesRing(Settings.DEVICE_TYPE_RING))
        assertFalse(Settings.usesPendant(Settings.DEVICE_TYPE_RING))
    }
}
