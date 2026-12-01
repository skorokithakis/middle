package com.middle.app.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class RingAudioPreprocessorTest {

    @Test
    fun gainSaturatesAtTheClampInsteadOfWrapping() {
        // These unsigned samples have a mean of 16400, so they centre at
        // -16400 and +16400: inside the Short range before the gain, outside it
        // after. A sample rate below 2 Hz gives a zero fade length.
        val input = shortArrayOf(0, 32800.toShort(), 0, 32800.toShort())

        val output = RingAudioPreprocessor.process(input, sampleRate = 1)

        assertEquals(Short.MIN_VALUE, output[0])
        assertEquals(Short.MAX_VALUE, output[1])
        assertEquals(Short.MIN_VALUE, output[2])
        assertEquals(Short.MAX_VALUE, output[3])
    }
}
