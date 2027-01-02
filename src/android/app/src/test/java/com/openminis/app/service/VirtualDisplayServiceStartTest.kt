package com.openminis.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayServiceStartTest {
    @Test
    fun `only a resident display without a live service needs a start`() {
        assertTrue(SessionActivityTracker.shouldStartServiceForDisplay(hasDisplay = true, serviceAlive = false))
        assertFalse(SessionActivityTracker.shouldStartServiceForDisplay(hasDisplay = true, serviceAlive = true))
        assertFalse(SessionActivityTracker.shouldStartServiceForDisplay(hasDisplay = false, serviceAlive = false))
        assertFalse(SessionActivityTracker.shouldStartServiceForDisplay(hasDisplay = false, serviceAlive = true))
    }
}
