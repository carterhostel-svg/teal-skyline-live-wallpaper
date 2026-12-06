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
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sin
import kotlin.math.sqrt

/** Teal Skyline coupe in full-screen 9:16 portrait: 18 depth layers shifted by phone tilt (left/right). */
class SkylineWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = SkyEngine()

    inner class SkyEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
        private val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        private val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        // Gyro-based rotation first; phones without a gyro fall back to the accelerometer (gravity tilt),
        // then to the compass-based rotation vector, then to a slow automatic drift.
        private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        private val isAcc = sensor?.type == Sensor.TYPE_ACCELEROMETER
        private var accAng = 0f
        private var accBase = 0f
        private var haveAcc = false
        private val fAcc = OneEuro(0.8f, 0.08f)
        private var driftT = 0f
        private val bg: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.bg)
        private val sil: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.sil)
        private val face: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.face)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val bgDst = RectF()
        private val carDst = RectF()
        private val cur = floatArrayOf(1f, 0f, 0f, 0f)
        private val base = floatArrayOf(1f, 0f, 0f, 0f)
        private var haveCur = false
        private var haveBase = false
        private var off = 0f      // -1..1, positive = phone tilted right
        private var drawn = 9f
        private var drawnS = 0f
        private var swp = 0f          // smoothed swipe offset, -1..1 (positive = finger/page moving right)
        private var pageX = 0f
        private var pageStep = 0f
        private var pageAnchor = -1f
        private var touchX0 = 0f
        private var touchD = 0f
        private var touching = false
        private var last = 0L
        private var visible = false

        override fun onSensorChanged(e: SensorEvent) {
            if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                val g = 9.81f
                // sideways lean as seen on screen: positive = phone tilted to the right
                val lat = when (rotation()) { 1 -> e.values[1]; 2 -> e.values[0]; 3 -> -e.values[1]; else -> -e.values[0] }
                val ang = Math.toDegrees(asin((lat / g).coerceIn(-1f, 1f)).toDouble()).toFloat()
                if (!haveAcc) fAcc.reset()
                accAng = fAcc.filter(ang, e.timestamp)
                if (!haveAcc) { accBase = accAng; haveAcc = true }
                return
            }
            SensorManager.getQuaternionFromVector(cur, e.values)
            haveCur = true
            if (!haveBase) { cur.copyInto(base); haveBase = true }
        }

        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            setTouchEventsEnabled(true)
        }

        // Home-screen page swipes: the car follows the swipe a little, then eases back.
        override fun onOffsetsChanged(xOffset: Float, yOffset: Float, xStep: Float, yStep: Float, xPixels: Int, yPixels: Int) {
            pageX = xOffset
            pageStep = xStep
            if (pageAnchor < 0f) pageAnchor = xOffset
        }

        // Direct drags on the wallpaper (launchers that forward touches).
        override fun onTouchEvent(e: MotionEvent) {
            val w = surfaceHolder.surfaceFrame.width().toFloat().coerceAtLeast(1f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { touching = true; touchX0 = e.x; touchD = 0f }
                MotionEvent.ACTION_MOVE -> if (touching) touchD = ((e.x - touchX0) / (w * 0.3f)).coerceIn(-1f, 1f)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touching = false; touchD = 0f }
            }
        }

        override fun onVisibilityChanged(v: Boolean) {
            visible = v
            val ch = Choreographer.getInstance()
            if (v) {
                haveCur = false; haveBase = false; haveAcc = false; last = 0L; drawn = 9f
                sensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
                ch.postFrameCallback(this)
            } else {
                sm.unregisterListener(this)
                ch.removeFrameCallback(this)
            }
        }

        override fun onDestroy() {
            onVisibilityChanged(false)
            bg.recycle(); sil.recycle(); face.recycle()
        }

        @Suppress("DEPRECATION")
        private fun rotation(): Int = wm.defaultDisplay.rotation

        override fun doFrame(frameTimeNanos: Long) {
            if (!visible) return
            Choreographer.getInstance().postFrameCallback(this)
            val dt = if (last == 0L) 0.016f else ((frameTimeNanos - last) / 1e9f).coerceIn(0.001f, 0.05f)
            last = frameTimeNanos
            var target = 0f
            if (isAcc) {
                if (haveAcc) {
                    // slowly re-centre so a held tilt eases back, like the gyro mode
                    accBase += (accAng - accBase) * (dt / 4f).coerceAtMost(1f)
                    target = ((accAng - accBase) / 12f).coerceIn(-1f, 1f)
                }
            } else if (haveCur) {
                // slowly re-centre the reference pose so a held tilt eases back
                val sg = if (base[0] * cur[0] + base[1] * cur[1] + base[2] * cur[2] + base[3] * cur[3] < 0f) -1f else 1f
                val a = (dt / 4f).coerceAtMost(1f)
                var n = 0f
                for (i in 0..3) { base[i] += (cur[i] * sg - base[i]) * a; n += base[i] * base[i] }
                n = sqrt(n)
                for (i in 0..3) base[i] /= n
                // relative rotation conj(base) * cur, in the device frame
                val bw = base[0]; val bx = -base[1]; val by = -base[2]; val bz = -base[3]
                val qw = cur[0]; val qx = cur[1]; val qy = cur[2]; val qz = cur[3]
                val w = bw * qw - bx * qx - by * qy - bz * qz
                val x = bw * qx + bx * qw + by * qz - bz * qy
                val y = bw * qy - bx * qz + by * qw + bz * qx
                val z = bw * qz + bx * qy - by * qx + bz * qw
                val s = if (w < 0f) -1f else 1f
                val nv = sqrt(x * x + y * y + z * z)
                val k = if (nv < 1e-6f) 2f else 2f * atan2(nv, abs(w)) / nv
                val vx = x * s * k
                val vy = y * s * k
                // rotation about the screen's vertical axis; positive = right edge moves away
                val turn = when (rotation()) { 1 -> -vx; 2 -> -vy; 3 -> vx; else -> vy }
                target = (Math.toDegrees(turn.toDouble()).toFloat() / 16f).coerceIn(-1f, 1f)
            } else if (sensor == null) {
                // no motion sensors at all: gentle automatic sway so the scene never looks frozen
                driftT += dt
                target = sin(driftT * 0.6f) * 0.45f
            }
            off += (target - off) * (dt * 14f).coerceAtMost(1f)
            var sTarget = touchD
            if (pageAnchor >= 0f) {
                if (pageStep > 0f) sTarget += (-(pageX - pageAnchor) / pageStep)
                pageAnchor += (pageX - pageAnchor) * (dt * 2f).coerceAtMost(1f)
            }
            swp += (sTarget.coerceIn(-1f, 1f) - swp) * (dt * 10f).coerceAtMost(1f)
            if (abs(off - drawn) < 0.0005f && abs(swp - drawnS) < 0.0005f) return
            var c: Canvas? = null
            try {
                c = surfaceHolder.lockHardwareCanvas()
                render(c)
                drawn = off
                drawnS = swp
            } catch (e: Exception) {
            } finally {
                if (c != null) try { surfaceHolder.unlockCanvasAndPost(c) } catch (e: Exception) {}
            }
        }

        private fun render(c: Canvas) {
            c.drawColor(Color.rgb(252, 255, 255))
            val w = c.width.toFloat()
            val h = c.height.toFloat()
            // Background: 9:16 portrait art, scaled uniformly to cover the whole screen (never stretched).
            val bs = maxOf(w / bg.width, h / bg.height)
            val bw = bg.width * bs
            val bh = bg.height * bs
            bgDst.set((w - bw) / 2f, (h - bh) / 2f, (w + bw) / 2f, (h + bh) / 2f)
            layer(c, bg, bgDst, w / 2f, h / 2f, w, -0.07f, 1.10f)
            // Car: native proportions, one uniform scale that fits the screen width (no expanding).
            val cs = w * 0.88f / face.width
            val cw = face.width * cs
            val ch = face.height * cs
            val cy = h * 0.53f
            carDst.set((w - cw) / 2f, cy - ch / 2f, (w + cw) / 2f, cy + ch / 2f)
            val px = w / 2f
            val py = cy + ch * 0.25f
            for (i in 16 downTo 1) layer(c, sil, carDst, px, py, w, -0.01625f * i, 1f)
            layer(c, face, carDst, px, py, w, 0f, 1f)
        }

        // zn: depth in page widths (0 = car face, negative = behind). Tilt right -> car slides left.
        private fun layer(c: Canvas, b: Bitmap, dst: RectF, px: Float, py: Float, w: Float, zn: Float, extra: Float) {
            val k = 2.4f / (2.4f - zn) * extra
            val depth = 0.07f + zn * 0.2419f
            val sh = (-off + swp) * w * 1.2f * depth * 0.5f
            c.save()
            c.translate(px + sh, py)
            c.scale(k, k)
            c.translate(-px, -py)
            c.drawBitmap(b, null, dst, paint)
            c.restore()
        }
    }
}
