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
 * My photo: the user's own photo, either as a depth-warped 3D scene (any photo) or as two layers (cut-out subject in front) made by PhotoPipeline,
 * driven by phone tilt (accelerometer, so it works without a gyro), home-screen swipes and a gentle drift.
 */
class MyPhotoWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = MyPhotoEngine()

    private class Spring(var p: Float = 0f, var v: Float = 0f) {
        fun step(target: Float, k: Float, c: Float, dt: Float) {
            val a = k * (target - p) - c * v
            v += a * dt
            p += v * dt
        }
    }

    inner class MyPhotoEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
        private val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        private val acc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        @Suppress("DEPRECATION")
        private val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        private val opts = BitmapFactory.Options().apply { inScaled = false }
        private var bg: Bitmap? = null
        private var fg: Bitmap? = null
        private var stamp = 0L

        private var depthMap: DepthScene.DepthMap? = null
        private val tiltK get() = if (depthMap != null) 0.8f else 0.6f

        private fun reload() {
            val ctx = this@MyPhotoWallpaper.applicationContext
            val b = PhotoPipeline.bgFile(ctx)
            val f = PhotoPipeline.fgFile(ctx)
            val df = PhotoPipeline.depthFile(ctx)
            if (!b.exists() || (!f.exists() && !df.exists())) { bg = null; fg = null; depthMap = null; stamp = 0L; return }
            val bkf = PhotoPipeline.backFile(ctx)
            val frf = PhotoPipeline.farFile(ctx)
            val st = b.lastModified() + f.lastModified() + df.lastModified() + bkf.lastModified() + PhotoPipeline.metaFile(ctx).lastModified()
            if (st == stamp && bg != null) return
            try {
                val nb = BitmapFactory.decodeFile(b.path, opts) ?: return
                if (df.exists()) {
                    val dm = BitmapFactory.decodeFile(df.path, opts) ?: return
                    val back = if (bkf.exists() && frf.exists()) BitmapFactory.decodeFile(bkf.path, opts) else null
                    val far = if (back != null) BitmapFactory.decodeFile(frf.path, opts) else null
                    depthMap = DepthScene.buildMap(dm, nb, if (far != null) back else null, far, PhotoPipeline.readStrength(ctx))
                    dm.recycle()
                    fg = null
                    bg = nb
                } else {
                    val nf = BitmapFactory.decodeFile(f.path, opts) ?: return
                    depthMap = null
                    bg = nb
                    fg = nf
                }
                stamp = st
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
            val m = depthMap
            if (b != null && m != null) {
                DepthScene.draw(c, c.width.toFloat(), c.height.toFloat(), b, m, shx, shy, idleT, resources.displayMetrics.density, paint)
                return
            }
            val f = fg
            if (b == null || f == null) { c.drawColor(Color.rgb(20, 28, 32)); return }
            PhotoScene.draw(c, c.width.toFloat(), c.height.toFloat(), b, f, shx, shy, paint)
        }
    }
}

/** Both layers share one frame; the subject and the background drift in opposite directions. */
object PhotoScene {
    private const val ZOOM = 1.08f

    fun draw(c: Canvas, w: Float, h: Float, bg: Bitmap, fg: Bitmap, shx: Float, shy: Float, paint: Paint) {
        val s = maxOf(w / bg.width, h / bg.height) * ZOOM
        val iw = bg.width * s
        val ih = bg.height * s
        val dst = RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f)
        c.drawColor(Color.rgb(20, 28, 32))
        c.save()
        c.translate(-0.15f * shx * iw, -0.15f * shy * ih)
        c.drawBitmap(bg, null, dst, paint)
        c.restore()
        c.save()
        c.translate(0.15f * shx * iw, 0.08f * shy * ih)
        c.drawBitmap(fg, null, dst, paint)
        c.restore()
    }
}
