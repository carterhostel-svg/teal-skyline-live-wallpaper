package com.carterhostel.skyline

import kotlin.math.PI
import kotlin.math.abs

/**
 * The 1€ filter (Casiez, Roussel, Vogel 2012): a low-pass filter whose cutoff rises with speed.
 * Slow, small movements (sensor shake) are smoothed hard; fast, deliberate tilts pass through with almost no lag.
 */
class OneEuro(private val minCutoff: Float, private val beta: Float, private val dCutoff: Float = 1f) {
    private var init = false
    private var xPrev = 0f
    private var dxPrev = 0f
    private var tPrev = 0L

    fun reset() { init = false }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }

    /** [tNanos] is the sensor event timestamp in nanoseconds. */
    fun filter(x: Float, tNanos: Long): Float {
        if (!init) { init = true; xPrev = x; dxPrev = 0f; tPrev = tNanos; return x }
        val dt = ((tNanos - tPrev) / 1e9f).coerceIn(0.001f, 0.1f)
        tPrev = tNanos
        val dx = (x - xPrev) / dt
        val dxHat = dxPrev + alpha(dCutoff, dt) * (dx - dxPrev)
        val cutoff = minCutoff + beta * abs(dxHat)
        val xHat = xPrev + alpha(cutoff, dt) * (x - xPrev)
        xPrev = xHat
        dxPrev = dxHat
        return xHat
    }
}
