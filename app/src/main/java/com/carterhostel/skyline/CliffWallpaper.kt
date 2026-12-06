package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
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
 * Cliff house on a sky: one photo warped by a depth map (near parts move more than far parts),
 * driven by phone tilt (accelerometer, so it works without a gyro), home-screen swipes and a gentle drift.
 */
class CliffWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = CliffEngine()

    private class Spring(var p: Float = 0f, var v: Float = 0f) {
        fun step(target: Float, k: Float, c: Float, dt: Float) {
            val a = k * (target - p) - c * v
            v += a * dt
            p += v * dt
        }
    }

    inner class CliffEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
        private val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        private val acc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        @Suppress("DEPRECATION")
        private val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        private val opts = BitmapFactory.Options().apply { inScaled = false }
        private val photo: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.cliff_photo, opts)
        private val sky: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.cliff_sky, opts)
        private val paint = Paint().apply { isFilterBitmap = true; isAntiAlias = true }

        private val cols = 40
        private val rows = (cols * photo.height / photo.width.toFloat()).roundToInt()
        private val depthV = FloatArray((cols + 1) * (rows + 1))
        private val verts = FloatArray((cols + 1) * (rows + 1) * 2)
        private val skyDst = RectF()
        private var depthBmp: Bitmap? = null
        private var gpu: Any? = null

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

        init {
            val depth = BitmapFactory.decodeResource(resources, R.drawable.cliff_depth, opts)
            val dw = depth.width
            val dh = depth.height
            val px = IntArray(dw * dh)
            depth.getPixels(px, 0, dw, 0, 0, dw, dh)
            for (r in 0..rows) for (c in 0..cols) {
                val x = (c.toFloat() / cols * (dw - 1)).roundToInt()
                val y = (r.toFloat() / rows * (dh - 1)).roundToInt()
                depthV[r * (cols + 1) + c] = Color.red(px[y * dw + x]) / 255f
            }
            depthBmp = depth
        }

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

            val shx = (-sx.p * 0.18f + ss.p * 0.08f).coerceIn(-0.19f, 0.19f)   // ≈ ±20° camera swing
            val shy = (-sy.p * 0.18f * 0.5f).coerceIn(-0.09f, 0.09f)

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
            val w = c.width.toFloat()
            val h = c.height.toFloat()
            c.drawColor(Color.rgb(159, 210, 218))

            // photo placed to cover the screen with extra zoom so the big swing never shows empty edges
            val ps = maxOf(w / photo.width, h / photo.height) * 1.25f
            val iw = photo.width * ps
            val ih = photo.height * ps
            val l = (w - iw) / 2f
            val t = (h - ih) / 2f

            // sky: farthest layer, moves opposite and least
            val ks = maxOf(w / sky.width, h / sky.height) * 1.35f
            val sw = sky.width * ks
            val sh = sky.height * ks
            skyDst.set((w - sw) / 2f, (h - sh) / 2f, (w + sw) / 2f, (h + sh) / 2f)
            c.save()
            c.translate(-0.5f * shx * iw, -0.5f * shy * ih)
            c.drawBitmap(sky, null, skyDst, paint)
            c.restore()

            // photo mesh: every grid point shifts by (depth - 0.5), so near ground/house move more than far trees
            // Android 13+: per-pixel GPU parallax, no stretched triangles at the cliff edge
            val db = depthBmp
            if (db != null && Build.VERSION.SDK_INT >= 33 && !ParallaxFlags.broken && c.isHardwareAccelerated) {
                try {
                    val r = (gpu as? ParallaxShader33) ?: ParallaxShader33().also { gpu = it }
                    if (r.draw(c, w, h, photo, db, l, t, ps, shx * iw, shy * ih, 0.5f)) return
                } catch (e: Throwable) {
                    ParallaxFlags.broken = true
                }
            }
            var i = 0
            for (r in 0..rows) {
                val y0 = t + ih * r / rows
                for (cc in 0..cols) {
                    val x0 = l + iw * cc / cols
                    val d = depthV[r * (cols + 1) + cc] - 0.5f
                    verts[i++] = x0 + shx * d * iw
                    verts[i++] = y0 + shy * d * ih
                }
            }
            c.drawBitmapMesh(photo, cols, rows, verts, 0, null, 0, paint)
        }
    }
}
