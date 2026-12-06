package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.max

/** Palette and the backdrop helpers. The glass itself is drawn by Lumen (see Lumen.kt); these views just mark where it goes. */
object Ink {
    val bg = Color.rgb(8, 16, 22)
    val text = Color.rgb(246, 249, 251)
    val textDim = Color.argb(214, 214, 228, 236)
    val accent = Color.rgb(127, 231, 245)   // icy aqua
    val sand = Color.rgb(240, 216, 176)     // warm sand for small accents
}

object Backdrop {
    fun drawPhoto(c: Canvas, photo: Bitmap, w: Float, h: Float) {
        val s = max(w / photo.width, h / photo.height)
        val iw = photo.width * s
        val ih = photo.height * s
        c.drawBitmap(photo, null, RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f), Paint(Paint.FILTER_BITMAP_FLAG))
    }

    fun scrim(c: Canvas, w: Float, h: Float) {
        val p = Paint()
        p.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(Color.argb(95, 8, 16, 22), Color.argb(120, 8, 16, 22), Color.argb(200, 6, 12, 16)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, p)
    }
}

private val EASE = PathInterpolator(0.16f, 1f, 0.3f, 1f)

/** Lumen-style "pop": press to lift the pane slightly, release to settle with the same spring curve as the web demo. */
private fun pressFeel(v: View, e: MotionEvent, down: Float) {
    when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> v.animate().scaleX(down).scaleY(down).setDuration(120).start()
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setInterpolator(EASE).setDuration(260).start()
    }
}

class GlassPanel(ctx: Context) : LinearLayout(ctx), GlassPane {
    private val d = resources.displayMetrics.density
    override val glassRadius = 28f * d

    init {
        orientation = VERTICAL
        clipChildren = false
        val p = (18 * d).toInt()
        setPadding(p, p, p, p)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); LumenHub.register(this) }
    override fun onDetachedFromWindow() { LumenHub.unregister(this); super.onDetachedFromWindow() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (isClickable) pressFeel(this, e, 0.975f)
        return super.onTouchEvent(e)
    }
}

class GlassButton(ctx: Context, private val primary: Boolean) : TextView(ctx), GlassPane {
    private val d = resources.displayMetrics.density
    override val glassRadius get() = height / 2f

    init {
        gravity = Gravity.CENTER
        setTextColor(Ink.text)
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(5f * d, 0f, 1f * d, Color.argb(150, 0, 0, 0))
        isAllCaps = false
        minHeight = (48 * d).toInt()
        val ph = (20 * d).toInt()
        setPadding(ph, 0, ph, 0)
        isClickable = true
        // Lumen glass is clear, so the button only adds a faint tint and a hairline to say "tap me".
        background = GradientDrawable().apply {
            cornerRadius = 999f * d
            if (primary) {
                setColor(Color.argb(64, 127, 231, 245))
                setStroke((1.2f * d).toInt().coerceAtLeast(1), Color.argb(140, 170, 242, 252))
            } else {
                setColor(Color.argb(14, 255, 255, 255))
                setStroke((1f * d).toInt().coerceAtLeast(1), Color.argb(64, 255, 255, 255))
            }
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); LumenHub.register(this) }
    override fun onDetachedFromWindow() { LumenHub.unregister(this); super.onDetachedFromWindow() }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        pressFeel(this, e, 0.95f)
        return super.onTouchEvent(e)
    }
}
