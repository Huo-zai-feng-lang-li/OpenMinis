package com.openminis.app.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-vd-lockdown] Black-frame detection and the 16x16 settle signature.
 *
 * The default [VdFrameMath.isBlack] overload takes `contentWidth` because
 * ImageReader rows are stride-padded: sampling into the padding made a black
 * frame with white padding read as "has content", which defeated the
 * black-frame guard in `run`.
 */
class VdFrameMathTest {

    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    /** A width x height buffer whose rows are `rowWidth` long; padding is white. */
    private fun padded(rowWidth: Int, height: Int, contentWidth: Int): (Int, Int) -> Int =
        { x, y -> if (x < contentWidth) black else white }

    @Test
    fun `all black content is black`() {
        assertTrue(VdFrameMath.isBlack(100, 50, 100) { _, _ -> black })
    }

    @Test
    fun `black content with white stride padding is still black when padding is excluded`() {
        val pixel = padded(rowWidth = 100, height = 50, contentWidth = 80)
        assertTrue(VdFrameMath.isBlack(100, 50, 80, pixel))
    }

    @Test
    fun `sampling the padding makes the same frame look non-black`() {
        // This is the old bug: contentWidth defaults to the buffer width.
        val pixel = padded(rowWidth = 100, height = 50, contentWidth = 80)
        assertFalse(VdFrameMath.isBlack(100, 50, 100, pixel))
    }

    @Test
    fun `half black half white is not black`() {
        assertFalse(VdFrameMath.isBlack(100, 50) { _, _ -> white })
    }

    @Test
    fun `a few bright pixels under the threshold are still black`() {
        // 99.5% of 576 samples = 573; two lit samples stay under the bar.
        var lit = 0
        assertTrue(
            VdFrameMath.isBlack(24, 24) { _, _ -> if (lit++ < 2) white else black },
        )
    }

    @Test
    fun `signature ignores stride padding`() {
        val paddedSig = VdFrameMath.signature(100, 50, 80, padded(100, 50, 80))
        val tightSig = VdFrameMath.signature(80, 50) { _, _ -> black }
        assertEquals(tightSig.toList(), paddedSig.toList())
    }

    @Test
    fun `signature changes when content changes`() {
        val a = VdFrameMath.signature(64, 64) { x, _ -> if (x < 32) black else white }
        val b = VdFrameMath.signature(64, 64) { _, _ -> black }
        assertTrue(VdFrameMath.meanAbsDiff(a, b) > 4)
    }

    @Test
    fun `identical signatures have zero difference`() {
        val sig = VdFrameMath.signature(64, 64) { x, y -> if ((x + y) % 2 == 0) black else white }
        assertEquals(0, VdFrameMath.meanAbsDiff(sig, sig))
    }

    @Test
    fun `mismatched or empty signatures are treated as unstable`() {
        assertEquals(255, VdFrameMath.meanAbsDiff(IntArray(0), IntArray(0)))
        assertEquals(255, VdFrameMath.meanAbsDiff(IntArray(4), IntArray(9)))
    }
}
