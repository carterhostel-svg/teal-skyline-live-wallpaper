package com.carterhostel.skyline

/**
 * Edge-aware depth clean-up with the guided filter (He, Sun, Tang). The photo is the guide, so depth is smoothed
 * inside surfaces (no wobble) but stays sharp exactly where the photo has an edge (no halo dragged along edges).
 */
object DepthRefine {
    /** Moving average over a (2r+1) window, clamped at the borders. Runs in O(n) regardless of r. */
    fun box(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        val cs = DoubleArray(maxOf(w, h) + 1)
        for (y in 0 until h) {
            cs[0] = 0.0
            for (x in 0 until w) cs[x + 1] = cs[x] + src[y * w + x]
            for (x in 0 until w) {
                val x0 = maxOf(0, x - r)
                val x1 = minOf(w - 1, x + r)
                tmp[y * w + x] = ((cs[x1 + 1] - cs[x0]) / (x1 - x0 + 1)).toFloat()
            }
        }
        for (x in 0 until w) {
            cs[0] = 0.0
            for (y in 0 until h) cs[y + 1] = cs[y] + tmp[y * w + x]
            for (y in 0 until h) {
                val y0 = maxOf(0, y - r)
                val y1 = minOf(h - 1, y + r)
                out[y * w + x] = ((cs[y1 + 1] - cs[y0]) / (y1 - y0 + 1)).toFloat()
            }
        }
        return out
    }

    /** [guide] and [src] are w*h floats in 0..1. Larger [r] smooths over bigger areas; smaller [eps] keeps edges sharper. */
    fun guided(guide: FloatArray, src: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val meanI = box(guide, w, h, r)
        val meanP = box(src, w, h, r)
        val corrI = box(FloatArray(n) { guide[it] * guide[it] }, w, h, r)
        val corrIp = box(FloatArray(n) { guide[it] * src[it] }, w, h, r)
        val a = FloatArray(n)
        val b = FloatArray(n)
        for (i in 0 until n) {
            val varI = corrI[i] - meanI[i] * meanI[i]
            val cov = corrIp[i] - meanI[i] * meanP[i]
            a[i] = cov / (varI + eps)
            b[i] = meanP[i] - a[i] * meanI[i]
        }
        val ma = box(a, w, h, r)
        val mb = box(b, w, h, r)
        return FloatArray(n) { (ma[it] * guide[it] + mb[it]).coerceIn(0f, 1f) }
    }
}
