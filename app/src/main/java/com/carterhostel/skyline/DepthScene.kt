package com.carterhostel.skyline

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.os.Build
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Depth-driven 3D for any photo: a grid mesh over the photo is pushed sideways by each point's depth, so near things
 * glide more than far things. Nothing is cut out, so there are no holes, no seams and no fill to get wrong.
 * On top: a slow iridescent sheen that sweeps with tilt, floating light motes at different depths, and a soft vignette.
 */
object DepthScene {
    const val COLS = 96
    private const val ZOOM = 1.12f
    private const val K = 0.6f
    private const val MOTES = 44

    /** [tex] is the refined depth as an image (for the GPU path); [d] is the same depth sampled on the mesh grid (fallback path). */
    class DepthMap(
        val cols: Int, val rows: Int, val d: FloatArray, val focus: Float, val tex: Bitmap,
        val strength: Float = 1f, val near: Bitmap? = null, val nearD: Float = 0f, val maxDd: Float = 0.5f
    )

    /**
     * Cleans the depth with an edge-aware guided filter (the photo is the guide) so it matches the real object edges,
     * then samples it onto the mesh grid with bilinear filtering. The focus plane (zero movement) is the median depth.
     */
    fun buildMap(depth: Bitmap, photo: Bitmap, strength: Float = 1f, near: Bitmap? = null, nearD: Float = 0f): DepthMap {
        val dw = depth.width
        val dh = depth.height
        val n = dw * dh
        val px = IntArray(n)
        depth.getPixels(px, 0, dw, 0, 0, dw, dh)
        var dv = FloatArray(n) { Color.red(px[it]) / 255f }

        val small = Bitmap.createScaledBitmap(photo, dw, dh, true)
        val sp = IntArray(n)
        small.getPixels(sp, 0, dw, 0, 0, dw, dh)
        if (small !== photo) small.recycle()
        val guide = FloatArray(n) {
            val c = sp[it]
            (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
        }
        dv = DepthRefine.guided(guide, dv, dw, dh, max(2, dw / 120), 0.0008f)

        val tex = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
        tex.setPixels(IntArray(n) { val g = (dv[it] * 255f).roundToInt().coerceIn(0, 255); Color.rgb(g, g, g) }, 0, dw, 0, 0, dw, dh)

        val cols = COLS
        val rows = (cols * photo.height / photo.width.toFloat()).roundToInt().coerceAtLeast(4)
        val d = FloatArray((cols + 1) * (rows + 1))
        for (r in 0..rows) for (c in 0..cols) {
            val fx = c.toFloat() / cols * (dw - 1)
            val fy = r.toFloat() / rows * (dh - 1)
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val x1 = min(dw - 1, x0 + 1)
            val y1 = min(dh - 1, y0 + 1)
            val tx = fx - x0
            val ty = fy - y0
            val top = dv[y0 * dw + x0] * (1 - tx) + dv[y0 * dw + x1] * tx
            val bot = dv[y1 * dw + x0] * (1 - tx) + dv[y1 * dw + x1] * tx
            d[r * (cols + 1) + c] = top * (1 - ty) + bot * ty
        }
        val sorted = dv.copyOf().also { it.sort() }
        val focus = sorted[sorted.size / 2]
        val lo = sorted[(sorted.size * 0.01f).toInt()]
        val hi = sorted[(sorted.size * 0.99f).toInt().coerceAtMost(sorted.size - 1)]
        return DepthMap(cols, rows, d, focus, tex, strength, near, nearD, max(focus - lo, hi - focus).coerceIn(0.05f, 0.8f))
    }

    fun drawPlain(c: Canvas, w: Float, h: Float, photo: Bitmap, paint: Paint, near: Bitmap? = null) {
        val s = max(w / photo.width, h / photo.height) * ZOOM
        val iw = photo.width * s
        val ih = photo.height * s
        val dst = RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f)
        c.drawColor(Color.BLACK)
        c.drawBitmap(photo, null, dst, paint)
        if (near != null) c.drawBitmap(near, null, dst, paint)   // the cut-out foreground sits back on top at rest
    }

    // ---- reusable drawing state ----
    private var verts = FloatArray(0)
    private var gpu: Any? = null

    /** Per-pixel GPU parallax (Android 13+). Returns false when unavailable, then the mesh warp is used instead. */
    private fun gpuDraw(
        c: Canvas, w: Float, h: Float, photo: Bitmap, m: DepthMap,
        l: Float, tp: Float, s: Float, shx: Float, shy: Float, iw: Float, ih: Float
    ): Boolean {
        if (Build.VERSION.SDK_INT < 33 || ParallaxFlags.broken || !c.isHardwareAccelerated) return false
        return try {
            val r = (gpu as? ParallaxShader33) ?: ParallaxShader33().also { gpu = it }
            r.draw(c, w, h, photo, m.tex, l, tp, s, shx * iw * K, shy * ih * K, m.focus)
        } catch (t: Throwable) {
            ParallaxFlags.broken = true
            false
        }
    }
    private val screen = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN) }
    private val vignette = Paint()
    private var shadeW = 0f
    private var shadeH = 0f
    private val motes = FloatArray(MOTES * 4).also {
        val r = java.util.Random(7)
        for (i in 0 until MOTES) {
            it[i * 4] = r.nextFloat(); it[i * 4 + 1] = r.nextFloat(); it[i * 4 + 2] = r.nextFloat(); it[i * 4 + 3] = r.nextFloat()
        }
    }
    private val dot: Bitmap by lazy {
        val b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = RadialGradient(32f, 32f, 32f, intArrayOf(Color.WHITE, Color.argb(90, 255, 255, 255), Color.argb(0, 255, 255, 255)), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        Canvas(b).drawCircle(32f, 32f, 32f, p)
        b
    }
    private val dotPaints = arrayOf(Int.MAX_VALUE, Color.rgb(140, 235, 250), Color.rgb(245, 222, 185)).map { col ->
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
            if (col != Int.MAX_VALUE) colorFilter = PorterDuffColorFilter(col, PorterDuff.Mode.SRC_IN)
        }
    }

    private fun shade(w: Float, h: Float) {
        if (w == shadeW && h == shadeH) return
        shadeW = w; shadeH = h
        vignette.shader = RadialGradient(
            w / 2f, h / 2f, hypot(w, h) / 2f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(80, 0, 0, 0)),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP
        )
        screen.shader = LinearGradient(
            0f, 0f, w * 0.75f, h * 0.35f,
            intArrayOf(
                Color.argb(0, 255, 255, 255), Color.argb(40, 120, 235, 250), Color.argb(34, 170, 140, 255),
                Color.argb(34, 250, 215, 170), Color.argb(0, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f), Shader.TileMode.CLAMP
        )
    }

    fun draw(c: Canvas, w: Float, h: Float, photo: Bitmap, m: DepthMap, shx0: Float, shy0: Float, t: Float, dpi: Float, paint: Paint) {
        val s = max(w / photo.width, h / photo.height) * ZOOM
        val iw = photo.width * s
        val ih = photo.height * s
        val l = (w - iw) / 2f
        val tp = (h - ih) / 2f
        // Hard photos get a gentler swing, and the swing is always capped so the photo's own border can never slide into view
        // (that's what used to smear streaks along an object that touches the frame).
        val maxD = max(m.maxDd, if (m.near != null) abs(m.nearD - m.focus).coerceAtMost(0.8f) else 0f)
        var f = m.strength
        val needX = abs(shx0) * iw * K * maxD
        val needY = abs(shy0) * ih * K * maxD
        if (needX > 1e-3f) f = min(f, ((iw - w) / 2f - 3f).coerceAtLeast(0f) / needX)
        if (needY > 1e-3f) f = min(f, ((ih - h) / 2f - 3f).coerceAtLeast(0f) / needY)
        val shx = shx0 * f
        val shy = shy0 * f
        c.drawColor(Color.BLACK)
        if (!gpuDraw(c, w, h, photo, m, l, tp, s, shx, shy, iw, ih)) {
            val need = (m.cols + 1) * (m.rows + 1) * 2
            if (verts.size != need) verts = FloatArray(need)
            var i = 0
            for (r in 0..m.rows) for (cc in 0..m.cols) {
                val dd = (m.d[r * (m.cols + 1) + cc] - m.focus).coerceIn(-0.8f, 0.8f)
                verts[i++] = l + iw * cc / m.cols + shx * iw * K * dd
                verts[i++] = tp + ih * r / m.rows + shy * ih * K * dd
            }
            c.drawBitmapMesh(photo, m.cols, m.rows, verts, 0, null, 0, paint)
        }

        // Cut-out foreground: one rigid piece on top, so the object itself is never stretched or bent.
        val nr = m.near
        if (nr != null) {
            val dd = (m.nearD - m.focus).coerceIn(-0.8f, 0.8f)
            c.save()
            c.translate(shx * iw * K * dd, shy * ih * K * dd)
            c.drawBitmap(nr, null, RectF(l, tp, l + iw, tp + ih), paint)
            c.restore()
        }
        shade(w, h)

        // iridescent sheen that sweeps across with tilt
        c.save()
        c.translate(shx * w * 3.2f + sin(t * 0.25f) * w * 0.08f, shy * h * 1.2f)
        c.drawRect(-w * 1.2f, -h * 0.5f, w * 2.4f, h * 1.5f, screen)
        c.restore()

        // floating light motes at different depths (out-of-focus planes are bigger and softer)
        for (k in 0 until MOTES) {
            val x0 = motes[k * 4]
            val y0 = motes[k * 4 + 1]
            val z = motes[k * 4 + 2]
            val ph = motes[k * 4 + 3]
            val dm = z - m.focus
            var x = x0 * w + shx * iw * K * dm * 1.6f + sin(t * 0.4f + ph * 6.283f) * w * 0.012f
            var y = y0 * h - t * h * (0.006f + 0.010f * z)
            x = ((x % w) + w) % w
            y = ((y % h) + h) % h
            val r = dpi * (2f + 6f * abs(dm))
            val a = (0.16f + 0.30f * (1f - abs(dm))) * (0.6f + 0.4f * sin(t * 1.3f + ph * 9f))
            val p = dotPaints[k % 3]
            p.alpha = (a.coerceIn(0f, 1f) * 255f).roundToInt()
            c.drawBitmap(dot, null, RectF(x - r, y - r, x + r, y + r), p)
        }

        c.drawRect(0f, 0f, w, h, vignette)
    }
}
