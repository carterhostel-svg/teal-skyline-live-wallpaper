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
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/** Teal Skyline coupe: 18 depth layers from the web page, shifted by phone tilt (left/right). */
class SkylineWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = SkyEngine()

    inner class SkyEngine : Engine(), SensorEventListener, Choreographer.FrameCallback {
        private val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        private val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        private val bg: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.bg)
        private val sil: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.sil)
        private val face: Bitmap = BitmapFactory.decodeResource(resources, R.drawable.face)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = RectF(0f, 0f, 1920f, 1080f)
        private val cur = floatArrayOf(1f, 0f, 0f, 0f)
        private val base = floatArrayOf(1f, 0f, 0f, 0f)
        private var haveCur = false
        private var haveBase = false
        private var off = 0f      // -1..1, positive = phone tilted right
        private var drawn = 9f
        private var last = 0L
        private var visible = false

        override fun onSensorChanged(e: SensorEvent) {
            SensorManager.getQuaternionFromVector(cur, e.values)
            haveCur = true
            if (!haveBase) { cur.copyInto(base); haveBase = true }
        }

        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

        override fun onVisibilityChanged(v: Boolean) {
            visible = v
            val ch = Choreographer.getInstance()
            if (v) {
                haveCur = false; haveBase = false; last = 0L; drawn = 9f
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
            if (haveCur) {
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
                target = (Math.toDegrees(turn.toDouble()).toFloat() / 12f).coerceIn(-1f, 1f)
            }
            off += (target - off) * (dt * 14f).coerceAtMost(1f)
            if (abs(off - drawn) < 0.0005f) return
            var c: Canvas? = null
            try {
                c = surfaceHolder.lockHardwareCanvas()
                render(c)
                drawn = off
            } catch (e: Exception) {
            } finally {
                if (c != null) try { surfaceHolder.unlockCanvasAndPost(c) } catch (e: Exception) {}
            }
        }

        private fun render(c: Canvas) {
            c.drawColor(Color.rgb(252, 255, 255))
            val s = c.width / 1760f
            c.save()
            c.translate(c.width / 2f, c.height / 2f)
            c.scale(s, s)
            c.translate(-955f, -540f)
            layer(c, bg, -0.07f, 1.15f)
            for (i in 16 downTo 1) layer(c, sil, -0.01625f * i, 1f)
            layer(c, face, 0f, 1f)
            c.restore()
        }

        // zn: depth in page widths (0 = car face, negative = behind). Tilt right -> car slides left.
        private fun layer(c: Canvas, b: Bitmap, zn: Float, extra: Float) {
            val k = 2.4f / (2.4f - zn) * extra
            val sh = off * 1920f * (-0.07f - zn * 0.2419f)
            c.save()
            c.translate(960f + sh, 648f)
            c.scale(k, k)
            c.translate(-960f, -648f)
            c.drawBitmap(b, null, dst, paint)
            c.restore()
        }
    }
}
