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
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Depth-driven 3D for any photo: a grid mesh over the photo is pushed sideways by each point's depth, so near things
 * glide more than far things. Nothing is cut out, so there are no holes, no seams and no fill to get wrong.
 * On top: a slow iridescent sheen that sweeps with tilt, floating light motes at different depths, and a soft vignette.
 */
object DepthScene {
    const val COLS = 48
    private const val ZOOM = 1.12f
    private const val K = 0.6f
    private const val MOTES = 44

    class DepthMap(val cols: Int, val rows: Int, val d: FloatArray, val focus: Float)

    /** Samples a grey depth image onto the mesh grid. The focus plane (zero movement) is the median depth. */
    fun buildMap(depth: Bitmap, photoW: Int, photoH: Int): DepthMap {
        val cols = COLS
        val rows = (cols * photoH / photoW.toFloat()).roundToInt().coerceAtLeast(4)
        val dw = depth.width
        val dh = depth.height
        val px = IntArray(dw * dh)
        depth.getPixels(px, 0, dw, 0, 0, dw, dh)
        val d = FloatArray((cols + 1) * (rows + 1))
        for (r in 0..rows) for (c in 0..cols) {
            val x = (c.toFloat() / cols * (dw - 1)).roundToInt()
            val y = (r.toFloat() / rows * (dh - 1)).roundToInt()
            d[r * (cols + 1) + c] = Color.red(px[y * dw + x]) / 255f
        }
        val sorted = d.copyOf().also { it.sort() }
        return DepthMap(cols, rows, d, sorted[sorted.size / 2])
    }

    fun drawPlain(c: Canvas, w: Float, h: Float, photo: Bitmap, paint: Paint) {
        val s = max(w / photo.width, h / photo.height) * ZOOM
        val iw = photo.width * s
        val ih = photo.height * s
        c.drawColor(Color.BLACK)
        c.drawBitmap(photo, null, RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f), paint)
    }

    // ---- reusable drawing state ----
    private var verts = FloatArray(0)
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

    fun draw(c: Canvas, w: Float, h: Float, photo: Bitmap, m: DepthMap, shx: Float, shy: Float, t: Float, dpi: Float, paint: Paint) {
        val s = max(w / photo.width, h / photo.height) * ZOOM
        val iw = photo.width * s
        val ih = photo.height * s
        val l = (w - iw) / 2f
        val tp = (h - ih) / 2f
        val need = (m.cols + 1) * (m.rows + 1) * 2
        if (verts.size != need) verts = FloatArray(need)
        var i = 0
        for (r in 0..m.rows) for (cc in 0..m.cols) {
            val dd = (m.d[r * (m.cols + 1) + cc] - m.focus).coerceIn(-0.8f, 0.8f)
            verts[i++] = l + iw * cc / m.cols + shx * iw * K * dd
            verts[i++] = tp + ih * r / m.rows + shy * ih * K * dd
        }
        c.drawColor(Color.BLACK)
        c.drawBitmapMesh(photo, m.cols, m.rows, verts, 0, null, 0, paint)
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
