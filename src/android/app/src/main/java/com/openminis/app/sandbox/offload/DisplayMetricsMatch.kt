package com.openminis.app.sandbox.offload

/**
 * R2: decides whether a `display set` actually took effect. Kept pure so the
 * size/density/rotation cases are unit-tested without a device.
 */
internal object DisplayMetricsMatch {

    fun matches(
        size: String?,
        density: Int,
        wantWidth: Int?,
        wantHeight: Int?,
        wantDensity: Int?,
    ): Boolean {
        if (wantWidth != null && wantHeight != null) {
            val m = Regex("""(\d+)x(\d+)""").find(size ?: "") ?: return false
            val actualWidth = m.groupValues[1].toIntOrNull() ?: return false
            val actualHeight = m.groupValues[2].toIntOrNull() ?: return false
            // A rotated display reports the requested size with axes swapped;
            // that is still the size the caller asked for.
            val same = (actualWidth == wantWidth && actualHeight == wantHeight) ||
                (actualWidth == wantHeight && actualHeight == wantWidth)
            if (!same) return false
        }
        if (wantDensity != null && density != wantDensity) return false
        return true
    }
}
