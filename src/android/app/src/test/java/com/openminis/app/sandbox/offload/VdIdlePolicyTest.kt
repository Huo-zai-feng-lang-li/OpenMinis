package com.openminis.app.sandbox.offload

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-vd-lockdown] Leak-guard idle policy.
 *
 * The old rule released any display whose `lastFrameAt()` was null, so a
 * display created seconds earlier — app still cold-starting — could be
 * killed by a concurrent `create`. A 60s creation grace separates "no frame
 * yet" from "used to produce frames, now dead".
 */
class VdIdlePolicyTest {

    private val created = 1_000_000L

    @Test
    fun `fresh display without frames is not idle`() {
        assertFalse(VdIdlePolicy.isIdle(created, null, created + 10_000, 0, 120_000))
    }

    @Test
    fun `frameless display older than the grace is idle`() {
        assertTrue(
            VdIdlePolicy.isIdle(
                created,
                null,
                created + VdIdlePolicy.CREATED_GRACE_MS + 1,
                0,
                120_000,
            ),
        )
    }

    @Test
    fun `frameless display exactly at the grace boundary is not idle`() {
        assertFalse(
            VdIdlePolicy.isIdle(created, null, created + VdIdlePolicy.CREATED_GRACE_MS, 0, 120_000),
        )
    }

    @Test
    fun `recent frame keeps the display alive`() {
        val last = 5_000_000_000L // 5s in realtime nanos
        assertFalse(VdIdlePolicy.isIdle(created, last, created + 300_000, last + 5_000_000_000L, 10_000))
    }

    @Test
    fun `frame older than the limit is idle`() {
        val last = 5_000_000_000L
        assertTrue(VdIdlePolicy.isIdle(created, last, created + 300_000, last + 11_000_000_000L, 10_000))
    }
}
