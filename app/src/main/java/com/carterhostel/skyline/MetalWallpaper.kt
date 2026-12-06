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
 * Metal: a polished chrome form made in Metal Forge, turned by phone tilt,
 * driven by phone tilt (accelerometer, so it works without a gyro), home-screen swipes and a gentle drift.
 */
class MetalWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = MetalEngine()

    private class Spring(var p: Float = 0f, var v: Float = 0f) {
        fun step(target: Float, k: Float, c: Float, dt: Float) {
            val a = k * (target - p) - c * v
            v += a * dt
            p += v * dt
        }
    }

    inner class MetalEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
        private val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        private val acc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        @Suppress("DEPRECATION")
        private val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        private val opts = BitmapFactory.Options().apply { inScaled = false }
        private var bg: Bitmap? = null
        private var frames: Array<Bitmap?> = arrayOfNulls(0)
        private var cols = 0
        private var rows = 0
        private var stamp = 0L
        private val tiltK = 1.0f

        private fun reload() {
            val ctx = this@MetalWallpaper.applicationContext
            val meta = MetalStore.metaFile(ctx)
            if (!meta.exists() || !MetalStore.bgFile(ctx).exists()) { bg = null; frames = arrayOfNulls(0); cols = 0; rows = 0; stamp = 0L; return }
            val st = meta.lastModified() + MetalStore.bgFile(ctx).lastModified()
            if (st == stamp && bg != null) return
            try {
                val grid = MetalStore.readGrid(ctx) ?: return
                val nb = BitmapFactory.decodeFile(MetalStore.bgFile(ctx).path, opts) ?: return
                val arr = arrayOfNulls<Bitmap>(grid.first * grid.second)
                for (i in arr.indices) arr[i] = BitmapFactory.decodeFile(MetalStore.frameFile(ctx, i).path, opts)
                if (arr.any { it == null }) return
                bg = nb; frames = arr; cols = grid.first; rows = grid.second; stamp = st
            } catch (e: Throwable) {
            }
        }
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
            if (visible) reload()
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

            // calmer swing than the cliff/coupe wallpapers, so the repaired band behind the subject is never outrun
            val shx = (-sx.p * 0.18f + ss.p * 0.08f).coerceIn(-0.19f, 0.19f) * tiltK
            val shy = (-sy.p * 0.18f * 0.5f).coerceIn(-0.09f, 0.09f) * tiltK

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
            val b = bg
            if (b == null || cols == 0) { c.drawColor(Color.rgb(8, 16, 22)); return }
            MetalScene.draw(c, c.width.toFloat(), c.height.toFloat(), b, frames, cols, rows, shx / (0.19f * tiltK), shy / (0.09f * tiltK), paint)
        }
    }
}

/**
 * The chrome form is pre-rendered from a grid of angles (yaw across, pitch down). Tilting the phone picks the
 * surrounding four views and blends them, so the metal really turns and its reflections slide across it.
 */
object MetalScene {
    private val fp = Paint().apply { isFilterBitmap = true; isAntiAlias = true }

    private fun drawFrame(c: Canvas, f: Bitmap?, w: Float, h: Float, alpha: Float) {
        if (f == null || alpha <= 0.002f) return
        fp.alpha = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        c.drawBitmap(f, null, RectF(0f, 0f, w, h), fp)
    }

    fun draw(c: Canvas, w: Float, h: Float, bg: Bitmap, frames: Array<Bitmap?>, cols: Int, rows: Int, ux: Float, uy: Float, paint: Paint) {
        val s = maxOf(w / bg.width, h / bg.height) * 1.06f
        val iw = bg.width * s
        val ih = bg.height * s
        c.drawColor(Color.rgb(8, 16, 22))
        c.save()
        c.translate(-0.04f * ux.coerceIn(-1f, 1f) * iw, -0.03f * uy.coerceIn(-1f, 1f) * ih)
        c.drawBitmap(bg, null, RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f), paint)
        c.restore()

        val fx = (ux.coerceIn(-1f, 1f) + 1f) / 2f * (cols - 1)
        val fy = (uy.coerceIn(-1f, 1f) + 1f) / 2f * (rows - 1)
        val c0 = kotlin.math.floor(fx).toInt().coerceIn(0, cols - 1)
        val c1 = minOf(c0 + 1, cols - 1)
        val r0 = kotlin.math.floor(fy).toInt().coerceIn(0, rows - 1)
        val r1 = minOf(r0 + 1, rows - 1)
        val tx = fx - c0
        val ty = fy - r0
        // top row: blend two views left to right
        drawFrame(c, frames.getOrNull(r0 * cols + c0), w, h, 1f)
        if (c1 != c0) drawFrame(c, frames.getOrNull(r0 * cols + c1), w, h, tx)
        // bottom row on its own layer, then fade it in by the vertical position
        if (r1 != r0 && ty > 0.002f) {
            val save = c.saveLayerAlpha(0f, 0f, w, h, (ty.coerceIn(0f, 1f) * 255f).roundToInt())
            drawFrame(c, frames.getOrNull(r1 * cols + c0), w, h, 1f)
            if (c1 != c0) drawFrame(c, frames.getOrNull(r1 * cols + c1), w, h, tx)
            c.restoreToCount(save)
        }
    }
}
