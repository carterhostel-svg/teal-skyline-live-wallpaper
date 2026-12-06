package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.service.wallpaper.WallpaperService
import android.view.Choreographer
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.WindowManager
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Beach friends: the beach photo is warped by a simple depth ramp (sky far, sea middle, foam and sand near) and the cut-out people sit in front,
 * driven by phone tilt (accelerometer, so it works without a gyro), home-screen swipes and a gentle drift.
 */
class BeachWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = BeachEngine()

    private class Spring(var p: Float = 0f, var v: Float = 0f) {
        fun step(target: Float, k: Float, c: Float, dt: Float) {
            val a = k * (target - p) - c * v
            v += a * dt
            p += v * dt
        }
    }

    inner class BeachEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
        private val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        private val acc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        @Suppress("DEPRECATION")
        private val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        private val opts = BitmapFactory.Options().apply { inScaled = false }
        private val bg: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.beach_bg, opts)
        private val fg: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.beach_fg, opts)
        private val paint = Paint().apply { isFilterBitmap = true; isAntiAlias = true }

        private val sx = Spring()
        private val sy = Spring()
        private val ss = Spring()

        private var have = false
        private val fLat = OneEuro(0.8f, 0.08f)
        private val fPit = OneEuro(0.8f, 0.08f)
        private var lrf = 0f
        private var prf = 0f
        private var base = 0f
        private var pbase = 0f
        private var baseRot = -1
        private var pageX = 0f
        private var pageStep = 0f
        private var pageAnchor = -1f
        private var touchX0 = 0f
        private var touchD = 0f
        private var touching = false
        private var idleT = 0f
        private var last = 0L
        private var acc40 = 0f
        private var running = false

        @Suppress("DEPRECATION")
        private fun rotation(): Int = wm.defaultDisplay.rotation

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            setTouchEventsEnabled(true)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            if (visible) {
                acc?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
                last = 0L
                if (!running) { running = true; Choreographer.getInstance().postFrameCallback(this) }
            } else {
                sm.unregisterListener(this)
                have = false
                running = false
                Choreographer.getInstance().removeFrameCallback(this)
            }
        }

        override fun onDestroy() {
            sm.unregisterListener(this)
            running = false
            Choreographer.getInstance().removeFrameCallback(this)
            super.onDestroy()
        }

        override fun onSensorChanged(e: SensorEvent) {
            val rot = rotation()
            val lat = when (rot) { 1 -> e.values[1]; 2 -> e.values[0]; 3 -> -e.values[1]; else -> -e.values[0] }
            val ang = Math.toDegrees(asin((lat / 9.81f).coerceIn(-1f, 1f)).toDouble()).toFloat()
            val pt = Math.toDegrees(atan2(e.values[2].toDouble(), e.values[1].toDouble())).toFloat()
            if (!have || rot != baseRot) {
                fLat.reset(); fPit.reset()
                lrf = fLat.filter(ang, e.timestamp); prf = fPit.filter(pt, e.timestamp)
                base = lrf; pbase = prf; baseRot = rot; have = true
            } else {
                // 1€ filter: strong smoothing for sensor shake, almost no lag for deliberate tilts
                lrf = fLat.filter(ang, e.timestamp)
                prf = fPit.filter(pt, e.timestamp)
            }
        }

        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

        // Home-screen page swipes: the scene follows the swipe a little, then eases back.
        override fun onOffsetsChanged(xOffset: Float, yOffset: Float, xStep: Float, yStep: Float, xPixels: Int, yPixels: Int) {
            pageX = xOffset
            pageStep = xStep
            if (pageAnchor < 0f) pageAnchor = xOffset
        }

        override fun onTouchEvent(e: MotionEvent) {
            val w = surfaceHolder.surfaceFrame.width().toFloat().coerceAtLeast(1f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { touching = true; touchX0 = e.x; touchD = 0f }
                MotionEvent.ACTION_MOVE -> if (touching) touchD = ((e.x - touchX0) / (w * 0.3f)).coerceIn(-1f, 1f)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touching = false; touchD = 0f }
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!running || !isVisible) return
            Choreographer.getInstance().postFrameCallback(this)
            val dtRaw = if (last == 0L) 0.016f else ((frameTimeNanos - last) / 1e9f).coerceAtMost(0.05f)
            last = frameTimeNanos
            acc40 += dtRaw
            if (acc40 < 0.022f) return          // ~40 fps keeps battery use reasonable
            val dt = acc40
            acc40 = 0f

            idleT += dt
            var tx = 0f
            var ty = 0f
            if (have) {
                base += (lrf - base) * (dt * 0.48f).coerceAtMost(1f)   // a held tilt slowly eases back to centre
                tx = ((lrf - base) / 10f).coerceIn(-1f, 1f)
                if (rotation() == 0) {
                    pbase += (prf - pbase) * (dt * 0.48f).coerceAtMost(1f)
                    ty = ((prf - pbase) / 10f).coerceIn(-1f, 1f)
                }
            }
            // slow floating drift so the scene never looks locked to the sensor
            tx += sin(idleT * 0.37f) * 0.10f + sin(idleT * 0.91f) * 0.035f
            ty += cos(idleT * 0.29f) * 0.09f + sin(idleT * 0.73f) * 0.03f

            var sT = touchD
            if (pageAnchor >= 0f) {
                if (pageStep > 0f) sT += -(pageX - pageAnchor) / pageStep
                pageAnchor += (pageX - pageAnchor) * (dt * 2f).coerceAtMost(1f)
            }
            sT = sT.coerceIn(-1f, 1f)

            sx.step(tx, if (have) 40f else 26f, if (have) 8.5f else 7f, dt)
            sy.step(ty, 32f, 7.5f, dt)
            ss.step(sT, 36f, 7f, dt)

            // calmer swing than the other wallpapers (about half), so the beach doesn't travel much
            val shx = (-sx.p * 0.18f + ss.p * 0.08f).coerceIn(-0.19f, 0.19f) * 0.5f
            val shy = (-sy.p * 0.18f * 0.5f).coerceIn(-0.09f, 0.09f) * 0.5f

            var c: Canvas? = null
            try {
                c = try { surfaceHolder.lockHardwareCanvas() } catch (e: Exception) { surfaceHolder.lockCanvas() }
                if (c != null) render(c, shx, shy)
            } catch (e: Exception) {
            } finally {
                if (c != null) try { surfaceHolder.unlockCanvasAndPost(c) } catch (e: Exception) {}
            }
        }

        private fun render(c: Canvas, shx: Float, shy: Float) {
            BeachScene.draw(c, c.width.toFloat(), c.height.toFloat(), bg, fg, shx, shy, paint)
        }
    }
}

/** Shared by the live engine and the static still so both frame the scene identically. */
object BeachScene {
    private const val COLS = 16
    private const val ROWS = 32
    private const val BG_ZOOM = 1.2f
    private const val FG_ZOOM = 1.16f

    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    fun draw(c: Canvas, w: Float, h: Float, bg: Bitmap, fg: Bitmap, shx: Float, shy: Float, paint: Paint) {
        val s = maxOf(w / bg.width, h / bg.height)
        val iw = bg.width * s
        val ih = bg.height * s
        c.drawColor(Color.rgb(160, 205, 210))

        // beach: zoomed so the swing never shows edges; each row shifts by its depth (sky least, sand most)
        val bl = (w - iw * BG_ZOOM) / 2f
        val bt = (h - ih * BG_ZOOM) / 2f
        val verts = FloatArray((COLS + 1) * (ROWS + 1) * 2)
        var i = 0
        for (r in 0..ROWS) {
            val v = r.toFloat() / ROWS
            val d = -0.45f + 0.55f * smooth(0.55f, 1.0f, v)
            val y0 = bt + ih * BG_ZOOM * v
            for (cc in 0..COLS) {
                val x0 = bl + iw * BG_ZOOM * cc / COLS
                verts[i++] = x0 + shx * d * iw * 0.8f
                verts[i++] = y0 + shy * d * ih * 0.8f
            }
        }
        c.drawBitmapMesh(bg, COLS, ROWS, verts, 0, null, 0, paint)

        // people: nearest layer, a gentle opposite move, zoomed in from the feet so they fill more of the screen and edges stay covered
        val dst = RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f)
        c.save()
        c.translate(0.12f * shx * iw, 0.06f * shy * ih)
        c.scale(FG_ZOOM, FG_ZOOM, w / 2f, dst.bottom)
        c.drawBitmap(fg, null, dst, paint)
        c.restore()
    }
}
