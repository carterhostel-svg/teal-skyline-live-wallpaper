package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Glass UI ported from the Skycobe web app (its "Lumen glass dock" and liquid glass buttons), in a fresh palette:
 * a dark translucent tint over a blurred, saturated copy of whatever is behind, a soft top highlight, inset edge shading,
 * a hairline rim light, a soft drop shadow, and a gentle edge refraction that bends the backdrop at the rim.
 */
object Ink {
    val bg = Color.rgb(8, 16, 22)
    val text = Color.rgb(244, 248, 250)
    val textDim = Color.argb(200, 178, 200, 210)
    val accent = Color.rgb(127, 231, 245)   // icy aqua
    val sand = Color.rgb(240, 216, 176)     // warm sand for small accents
}

/** The photo behind everything, plus a small blurred copy that the glass panes sample. */
object Backdrop {
    var view: View? = null
    var blurred: Bitmap? = null
    var scale = 1f

    fun drawPhoto(c: Canvas, photo: Bitmap, w: Float, h: Float) {
        val s = max(w / photo.width, h / photo.height)
        val iw = photo.width * s
        val ih = photo.height * s
        c.drawBitmap(photo, null, android.graphics.RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f), Paint(Paint.FILTER_BITMAP_FLAG))
    }

    fun scrim(c: Canvas, w: Float, h: Float) {
        val p = Paint()
        p.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(Color.argb(110, 8, 16, 22), Color.argb(150, 8, 16, 22), Color.argb(225, 6, 12, 16)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, p)
    }

    fun build(photo: Bitmap, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val sc = 1f / 8f
        val bw = max(8, (w * sc).roundToInt())
        val bh = max(8, (h * sc).roundToInt())
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawPhoto(c, photo, bw.toFloat(), bh.toFloat())
        scrim(c, bw.toFloat(), bh.toFloat())
        blurred = boxBlur(bmp, 2, 3)
        scale = bw.toFloat() / w
    }

    private fun boxBlur(src: Bitmap, r: Int, passes: Int): Bitmap {
        val w = src.width
        val h = src.height
        val a = IntArray(w * h)
        src.getPixels(a, 0, w, 0, 0, w, h)
        val b = IntArray(w * h)
        repeat(passes) {
            blurPass(a, b, w, h, r, true)
            blurPass(b, a, w, h, r, false)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }

    private fun blurPass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val div = 2 * r + 1
        for (l in 0 until lines) {
            var sr = 0
            var sg = 0
            var sb = 0
            for (i in -r..r) {
                val k = i.coerceIn(0, len - 1)
                val c = if (horizontal) src[l * w + k] else src[k * w + l]
                sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c)
            }
            for (i in 0 until len) {
                val o = Color.rgb(sr / div, sg / div, sb / div)
                if (horizontal) dst[l * w + i] = o else dst[i * w + l] = o
                val ka = (i + r + 1).coerceIn(0, len - 1)
                val ks = (i - r).coerceIn(0, len - 1)
                val ca = if (horizontal) src[l * w + ka] else src[ka * w + l]
                val cs = if (horizontal) src[l * w + ks] else src[ks * w + l]
                sr += Color.red(ca) - Color.red(cs)
                sg += Color.green(ca) - Color.green(cs)
                sb += Color.blue(ca) - Color.blue(cs)
            }
        }
    }
}

class BackdropView(ctx: Context, private val photo: Bitmap) : View(ctx) {
    override fun onAttachedToWindow() { super.onAttachedToWindow(); Backdrop.view = this }
    override fun onDetachedFromWindow() { if (Backdrop.view === this) Backdrop.view = null; super.onDetachedFromWindow() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { Backdrop.build(photo, w, h) }
    override fun onDraw(c: Canvas) {
        Backdrop.drawPhoto(c, photo, width.toFloat(), height.toFloat())
        Backdrop.scrim(c, width.toFloat(), height.toFloat())
    }
}

/** Draws the glass for one view. Call [draw] from onDraw and [attach]/[detach] from the view's window callbacks. */
class GlassSurface(private val v: View) {
    private val d = v.resources.displayMetrics.density
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { v.invalidate() }

    private var slice: Bitmap? = null
    private val slicePaint = Paint()
    private var shader: BitmapShader? = null
    private var shaderFor: Bitmap? = null
    private val matrix = Matrix()
    private val meshPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = d }
    private val clip = Path()
    private var verts = FloatArray(0)

    private var sw = 0
    private var sh = 0
    private var radial: Shader? = null
    private var linear: Shader? = null
    private var topInset: Shader? = null
    private var botInset: Shader? = null
    private var rimShader: Shader? = null

    fun attach() { v.viewTreeObserver.addOnScrollChangedListener(scrollListener) }
    fun detach() { v.viewTreeObserver.removeOnScrollChangedListener(scrollListener) }

    private fun shaders(w: Int, h: Int) {
        if (w == sw && h == sh) return
        sw = w; sh = h
        val wf = w.toFloat()
        val hf = h.toFloat()
        radial = RadialGradient(wf / 2f, 0f, max(wf * 0.7f, hf * 0.5f), Color.argb(42, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        linear = LinearGradient(0f, 0f, 0f, hf, Color.argb(15, 255, 255, 255), Color.argb(3, 255, 255, 255), Shader.TileMode.CLAMP)
        val inset = min(hf / 2f, 16f * d)
        topInset = LinearGradient(0f, 0f, 0f, inset, Color.argb(36, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        botInset = LinearGradient(0f, hf - inset, 0f, hf, Color.argb(0, 0, 0, 0), Color.argb(56, 0, 0, 0), Shader.TileMode.CLAMP)
        rimShader = LinearGradient(0f, 0f, 0f, hf, Color.argb(70, 255, 255, 255), Color.argb(14, 255, 255, 255), Shader.TileMode.CLAMP)
    }

    fun draw(c: Canvas, radius: Float, tint: Int, shift: Float = 14f * d, dome: Float = 0.14f) {
        val w = v.width
        val h = v.height
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        val r = min(radius, min(wf, hf) / 2f)
        shaders(w, h)
        c.save()
        clip.reset()
        clip.addRoundRect(0f, 0f, wf, hf, r, r, Path.Direction.CW)
        c.clipPath(clip)

        val bd = Backdrop.view
        val blur = Backdrop.blurred
        if (bd != null && blur != null) refract(c, w, h, r, bd, blur, shift, min(hf / 2f, 22f * d), dome)

        fill.shader = null
        fill.color = tint
        c.drawRect(0f, 0f, wf, hf, fill)
        fill.shader = radial; c.drawRect(0f, 0f, wf, hf, fill)
        fill.shader = linear; c.drawRect(0f, 0f, wf, hf, fill)
        fill.shader = topInset; c.drawRect(0f, 0f, wf, min(hf, 16f * d), fill)
        fill.shader = botInset; c.drawRect(0f, max(0f, hf - 16f * d), wf, hf, fill)
        fill.shader = null
        c.restore()

        rim.shader = rimShader
        c.drawRoundRect(0.5f * d, 0.5f * d, wf - 0.5f * d, hf - 0.5f * d, r, r, rim)
    }

    private fun refract(c: Canvas, w: Int, h: Int, radius: Float, bd: View, blur: Bitmap, shift: Float, bezel: Float, dome: Float) {
        val a = IntArray(2)
        val b = IntArray(2)
        v.getLocationOnScreen(a)
        bd.getLocationOnScreen(b)
        val ox = (a[0] - b[0]).toFloat()
        val oy = (a[1] - b[1]).toFloat()
        val sc = Backdrop.scale
        val bw = max(1, (w * sc).roundToInt())
        val bh = max(1, (h * sc).roundToInt())
        val existing = slice
        val s: Bitmap = if (existing != null && existing.width == bw && existing.height == bh) existing else {
            existing?.recycle()
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { slice = it }
        }
        if (shader == null || shaderFor !== blur) {
            shader = BitmapShader(blur, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            shaderFor = blur
            slicePaint.shader = shader
        }
        matrix.setTranslate(-ox * sc, -oy * sc)
        shader!!.setLocalMatrix(matrix)
        Canvas(s).drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), slicePaint)

        val cols = ceil(w / (6f * d)).toInt().coerceIn(4, 72)
        val rows = ceil(h / (6f * d)).toInt().coerceIn(4, 72)
        val need = (cols + 1) * (rows + 1) * 2
        if (verts.size != need) verts = FloatArray(need)
        val hw = w / 2f
        val hh = h / 2f
        val bz = max(1f, min(bezel, min(hw, hh)))
        var i = 0
        for (j in 0..rows) {
            val ty = j * h.toFloat() / rows
            for (k in 0..cols) {
                val tx = k * w.toFloat() / cols
                val dx = tx - hw
                val dy = ty - hh
                val qx = abs(dx) - (hw - radius)
                val qy = abs(dy) - (hh - radius)
                val ox2 = max(qx, 0f)
                val oy2 = max(qy, 0f)
                val ol = hypot(ox2, oy2)
                val depth = -(ol + min(max(qx, qy), 0f) - radius)
                var nx = 0f
                var ny = 0f
                if (ol > 0f) { nx = ox2 / ol * sign(dx); ny = oy2 / ol * sign(dy) }
                else if (qx > qy) nx = sign(dx) else ny = sign(dy)
                val t = (depth / bz).coerceIn(0f, 1f)
                val mag = if (depth < 0f) 0f else (1f - sqrt(t * (2f - t))).pow(0.55f) * (1f - t.pow(1.4f))
                verts[i++] = tx + (nx * mag + dx / hw * dome) * shift
                verts[i++] = ty + (ny * mag + dy / hh * dome) * shift
            }
        }
        c.drawBitmapMesh(s, cols, rows, verts, 0, null, 0, meshPaint)
    }
}

private fun pillOrRound(view: View, radiusPx: () -> Float, alpha: Float) {
    view.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(v: View, outline: Outline) {
            outline.setRoundRect(0, 0, v.width, v.height, min(radiusPx(), min(v.width, v.height) / 2f))
            outline.alpha = alpha
        }
    }
}

class GlassPanel(ctx: Context) : LinearLayout(ctx) {
    private val surf = GlassSurface(this)
    private val d = resources.displayMetrics.density
    private val radius = 26f * d

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        clipChildren = false
        elevation = 10f * d
        pillOrRound(this, { radius }, 0.5f)
        val p = (16 * d).toInt()
        setPadding(p, p, p, p)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); surf.attach() }
    override fun onDetachedFromWindow() { surf.detach(); super.onDetachedFromWindow() }
    override fun onDraw(c: Canvas) {
        surf.draw(c, radius, Color.argb(112, 14, 28, 36))
        super.onDraw(c)
    }
}

class GlassButton(ctx: Context, private val primary: Boolean) : TextView(ctx) {
    private val surf = GlassSurface(this)
    private val d = resources.displayMetrics.density
    private val ease = PathInterpolator(0.16f, 1f, 0.3f, 1f)

    init {
        gravity = android.view.Gravity.CENTER
        setTextColor(Ink.text)
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isAllCaps = false
        minHeight = (48 * d).toInt()
        val ph = (18 * d).toInt()
        setPadding(ph, 0, ph, 0)
        isClickable = true
        setWillNotDraw(false)
        elevation = 4f * d
        pillOrRound(this, { height / 2f }, 0.45f)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); surf.attach() }
    override fun onDetachedFromWindow() { surf.detach(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val tint = if (primary) Color.argb(118, 70, 190, 214) else Color.argb(54, 255, 255, 255)
        surf.draw(c, height / 2f, tint, 9f * d, 0.1f)
        super.onDraw(c)
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.965f).scaleY(0.965f).setDuration(120).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                animate().scaleX(1f).scaleY(1f).setInterpolator(ease).setDuration(240).start()
        }
        return super.onTouchEvent(e)
    }
}

class GlassField(ctx: Context) : EditText(ctx) {
    private val surf = GlassSurface(this)
    private val d = resources.displayMetrics.density

    init {
        background = null
        setWillNotDraw(false)
        setTextColor(Ink.text)
        setHintTextColor(Color.argb(130, 178, 200, 210))
        textSize = 14f
        val p = (14 * d).toInt()
        setPadding(p, (12 * d).toInt(), p, (12 * d).toInt())
        isSingleLine = true
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); surf.attach() }
    override fun onDetachedFromWindow() { surf.detach(); super.onDetachedFromWindow() }
    override fun onDraw(c: Canvas) {
        surf.draw(c, 16f * d, Color.argb(60, 255, 255, 255), 6f * d, 0.06f)
        super.onDraw(c)
    }
}
