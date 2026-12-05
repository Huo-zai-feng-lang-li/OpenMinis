package com.openminis.app.display

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-vd-lockdown] The old code fell back from TRUSTED to a plain PUBLIC
 * display, which also dropped OWN_DISPLAY_GROUP and left the display in
 * group 0 — the main screen's group, so locking the phone froze it.
 *
 * These cases pin that a downgrade keeps the own-group bits while losing
 * the trusted-only ones, and that pre-Tiramisu behavior is unchanged.
 */
class VdFlagsTest {

    private fun flags(sdk: Int, trusted: Boolean, own: Boolean = trusted): Int =
        VdFlags.displayFlags(sdk, trusted, own)

    private fun has(flags: Int, bit: Int) = (flags and bit) != 0

    @Test
    fun `trusted own-group display gets trusted plus own group`() {
        val f = flags(Build.VERSION_CODES.TIRAMISU, trusted = true)
        assertTrue(has(f, VdFlags.FLAG_TRUSTED))
        assertTrue(has(f, VdFlags.FLAG_OWN_DISPLAY_GROUP))
        assertTrue(has(f, VdFlags.FLAG_ALWAYS_UNLOCKED))
        // OWN_FOCUS is API 34+ only.
        assertEquals(false, has(f, VdFlags.FLAG_OWN_FOCUS))
    }

    @Test
    fun `api 34 trusted display disables focus stealing`() {
        val f = flags(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, trusted = true)
        assertTrue(has(f, VdFlags.FLAG_OWN_FOCUS))
        assertTrue(has(f, VdFlags.FLAG_STEAL_TOP_FOCUS_DISABLED))
    }

    @Test
    fun `downgrade keeps own group and always unlocked but drops trusted bits`() {
        val f = flags(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, trusted = false, own = true)
        assertEquals(false, has(f, VdFlags.FLAG_TRUSTED))
        assertEquals(false, has(f, VdFlags.FLAG_OWN_FOCUS))
        assertEquals(false, has(f, VdFlags.FLAG_STEAL_TOP_FOCUS_DISABLED))
        assertTrue(has(f, VdFlags.FLAG_OWN_DISPLAY_GROUP))
        assertTrue(has(f, VdFlags.FLAG_ALWAYS_UNLOCKED))
    }

    @Test
    fun `no own group means neither group bit nor always unlocked`() {
        val f = flags(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, trusted = false, own = false)
        assertEquals(false, has(f, VdFlags.FLAG_TRUSTED))
        assertEquals(false, has(f, VdFlags.FLAG_OWN_DISPLAY_GROUP))
        assertEquals(false, has(f, VdFlags.FLAG_ALWAYS_UNLOCKED))
    }

    @Test
    fun `own group survives when only always unlocked is unavailable`() {
        // A ROM may grant ADD_TRUSTED_DISPLAY but not
        // ADD_ALWAYS_UNLOCKED_DISPLAY. Dropping only the latter keeps the
        // private group (background frames) instead of failing the create.
        val f = VdFlags.displayFlags(
            Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            trusted = false,
            ownDisplayGroup = true,
            alwaysUnlocked = false,
        )
        assertTrue(has(f, VdFlags.FLAG_OWN_DISPLAY_GROUP))
        assertEquals(false, has(f, VdFlags.FLAG_ALWAYS_UNLOCKED))
    }

    @Test
    fun `pre tiramisu keeps the legacy public flags only`() {
        val f = flags(Build.VERSION_CODES.S, trusted = true)
        assertEquals(false, has(f, VdFlags.FLAG_TRUSTED))
        assertEquals(false, has(f, VdFlags.FLAG_OWN_DISPLAY_GROUP))
        assertEquals(false, has(f, VdFlags.FLAG_ALWAYS_UNLOCKED))
        assertTrue(has(f, VdFlags.FLAG_PUBLIC))
        assertTrue(has(f, VdFlags.FLAG_SUPPORTS_TOUCH))
    }

    @Test
    fun `own display group capability starts at tiramisu`() {
        assertEquals(false, VdFlags.supportsOwnDisplayGroup(Build.VERSION_CODES.S))
        assertEquals(true, VdFlags.supportsOwnDisplayGroup(Build.VERSION_CODES.TIRAMISU))
    }
}
