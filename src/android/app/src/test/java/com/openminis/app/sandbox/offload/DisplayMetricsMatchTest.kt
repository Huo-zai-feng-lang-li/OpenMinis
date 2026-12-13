package com.openminis.app.sandbox.offload

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayMetricsMatchTest {

    @Test
    fun exactSizeAndDensityMatch() {
        assertTrue(DisplayMetricsMatch.matches("900x2000", 320, 900, 2000, 320))
    }

    @Test
    fun rotatedSizeIsStillTheRequestedSize() {
        assertTrue(DisplayMetricsMatch.matches("2000x900", 320, 900, 2000, null))
    }

    @Test
    fun oldSizeIsRejected() {
        assertFalse(DisplayMetricsMatch.matches("1080x2520", 420, 900, 2000, null))
    }

    @Test
    fun wrongDensityIsRejected() {
        assertFalse(DisplayMetricsMatch.matches("900x2000", 420, 900, 2000, 320))
    }

    @Test
    fun densityOnlyRequestIgnoresSize() {
        assertTrue(DisplayMetricsMatch.matches("1080x2520", 320, null, null, 320))
    }

    @Test
    fun missingOrMalformedSizeIsRejected() {
        assertFalse(DisplayMetricsMatch.matches(null, 320, 900, 2000, null))
        assertFalse(DisplayMetricsMatch.matches("not-a-size", 320, 900, 2000, null))
    }
}
