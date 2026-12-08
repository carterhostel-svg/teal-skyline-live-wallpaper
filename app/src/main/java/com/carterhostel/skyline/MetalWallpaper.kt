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
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.WindowManager
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Metal: a polished chrome form made in Metal Forge, turned by phone tilt.
 *
 * Built for smoothness: an OpenGL renderer that runs at the screen's full refresh rate (60/90/120 Hz), blends the four
 * nearest pre-rendered views exactly on the GPU, reads tilt from the gyro-fused game rotation sensor, and moves through a
 * critically damped spring stepped in small fixed slices, so there is no overshoot, no judder and no sensor jitter.
 */
class MetalWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = MetalEngine()

    inner class MetalEngine : Engine(), SensorEventListener {
        private val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        private val fused: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        private val acc: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        @Suppress("DEPRECATION")
        private val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        private val renderer = MetalRenderer(applicationContext)
        private var glView: GLView? = null
        private val fLat = OneEuro(1.2f, 0.06f)
        private val fPit = OneEuro(1.2f, 0.06f)
        private val q = FloatArray(4)
        private var base = -1
        private var touchX0 = 0f
        private var touching = false

        /** GLSurfaceView that draws straight into the wallpaper's own surface. */
        inner class GLView(ctx: Context) : GLSurfaceView(ctx) {
            override fun getHolder(): SurfaceHolder = surfaceHolder
            fun destroy() { super.onDetachedFromWindow() }
        }

        @Suppress("DEPRECATION")
        private fun rotation(): Int = wm.defaultDisplay.rotation

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            setTouchEventsEnabled(true)
            glView = GLView(this@MetalWallpaper).also {
                it.setEGLContextClientVersion(2)
                it.preserveEGLContextOnPause = true
                it.setRenderer(renderer)
                it.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            if (visible) {
                renderer.reload = true
                glView?.onResume()
                val s = fused ?: acc
                s?.let { sm.registerListener(this, it, 10_000) }   // ~100 Hz; the spring turns it into smooth motion at any refresh rate
            } else {
                sm.unregisterListener(this)
                renderer.have = false
                glView?.onPause()
            }
        }

        override fun onDestroy() {
            sm.unregisterListener(this)
            glView?.destroy()
            glView = null
            super.onDestroy()
        }

        override fun onSensorChanged(e: SensorEvent) {
            val rot = rotation()
            // Gravity direction in device coordinates. From the fused sensor it is the third row of the rotation matrix;
            // from the accelerometer it is the reading itself.
            val vx: Float; val vy: Float; val vz: Float
            if (e.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
                val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
                val w = if (e.values.size > 3) e.values[3] else sqrt((1f - x * x - y * y - z * z).coerceAtLeast(0f))
                vx = 9.81f * 2f * (x * z - w * y)
                vy = 9.81f * 2f * (y * z + w * x)
                vz = 9.81f * (1f - 2f * (x * x + y * y))
            } else {
                vx = e.values[0]; vy = e.values[1]; vz = e.values[2]
            }
            val lat = when (rot) { 1 -> vy; 2 -> vx; 3 -> -vy; else -> -vx }
            val ang = Math.toDegrees(asin((lat / 9.81f).coerceIn(-1f, 1f)).toDouble()).toFloat()
            val pt = Math.toDegrees(atan2(vz.toDouble(), vy.toDouble())).toFloat()
            if (!renderer.have || rot != base) {
                fLat.reset(); fPit.reset()
                val a = fLat.filter(ang, e.timestamp)
                val b = fPit.filter(pt, e.timestamp)
                renderer.setTilt(a, b, rot == 0, true)
                base = rot
            } else {
                renderer.setTilt(fLat.filter(ang, e.timestamp), fPit.filter(pt, e.timestamp), rot == 0, false)
            }
        }

        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}

        override fun onOffsetsChanged(xOffset: Float, yOffset: Float, xStep: Float, yStep: Float, xPixels: Int, yPixels: Int) {
            renderer.pageX = xOffset
            renderer.pageStep = xStep
        }

        override fun onTouchEvent(e: MotionEvent) {
            val w = surfaceHolder.surfaceFrame.width().toFloat().coerceAtLeast(1f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { touching = true; touchX0 = e.x; renderer.touchD = 0f }
                MotionEvent.ACTION_MOVE -> if (touching) renderer.touchD = ((e.x - touchX0) / (w * 0.3f)).coerceIn(-1f, 1f)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { touching = false; renderer.touchD = 0f }
            }
        }
    }
}

private class MetalRenderer(private val ctx: Context) : GLSurfaceView.Renderer {
    // ---- inputs written by the main thread ----
    @Volatile var reload = true
    @Volatile var have = false
    @Volatile private var lrf = 0f
    @Volatile private var prf = 0f
    @Volatile private var portrait = true
    @Volatile var pageX = 0f
    @Volatile var pageStep = 0f
    @Volatile var touchD = 0f
    @Volatile private var resetBase = false

    fun setTilt(lat: Float, pitch: Float, isPortrait: Boolean, reset: Boolean) {
        lrf = lat; prf = pitch; portrait = isPortrait
        if (reset) resetBase = true
        have = true
    }

    // ---- GL state ----
    private var prog = 0
    private var texBg = 0
    private var texF = IntArray(0)
    private var cols = 0
    private var rows = 0
    private var stamp = 0L
    private val box = floatArrayOf(0f, 0f, 1f, 1f)
    private var bgW = 1
    private var bgH = 1
    private var w = 1
    private var h = 1
    private var broken = false
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }
    private var uRes = 0; private var uBgSz = 0; private var uBgT = 0; private var uBox = 0; private var uW = 0

    // ---- motion state (GL thread only) ----
    private class Spring(var p: Float = 0f, var v: Float = 0f)
    private val sx = Spring(); private val sy = Spring(); private val ss = Spring()
    private var base = 0f; private var pbase = 0f
    private var pageAnchor = -1f
    private var idleT = 0f
    private var last = 0L

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException(GLES20.glGetShaderInfoLog(s))
        return s
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        try {
            prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, compile(GLES20.GL_VERTEX_SHADER, VERT))
            GLES20.glAttachShader(prog, compile(GLES20.GL_FRAGMENT_SHADER, FRAG))
            GLES20.glLinkProgram(prog)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException(GLES20.glGetProgramInfoLog(prog))
            uRes = GLES20.glGetUniformLocation(prog, "u_res")
            uBgSz = GLES20.glGetUniformLocation(prog, "u_bgsz")
            uBgT = GLES20.glGetUniformLocation(prog, "u_bgt")
            uBox = GLES20.glGetUniformLocation(prog, "u_box")
            uW = GLES20.glGetUniformLocation(prog, "u_t")
            GLES20.glUseProgram(prog)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "u_bg"), 0)
            for (k in 0..3) GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "u_f$k"), k + 1)
            broken = false
        } catch (e: Throwable) {
            broken = true
        }
        // a new GL context has none of our textures
        texBg = 0; texF = IntArray(0); cols = 0; stamp = 0L; reload = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width; h = height
        GLES20.glViewport(0, 0, width, height)
    }

    private fun newTexture(bmp: Bitmap): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return t[0]
    }

    private fun freeTextures() {
        if (texBg != 0) GLES20.glDeleteTextures(1, intArrayOf(texBg), 0)
        if (texF.isNotEmpty()) GLES20.glDeleteTextures(texF.size, texF, 0)
        texBg = 0; texF = IntArray(0); cols = 0
    }

    private fun loadAssets() {
        val meta = MetalStore.metaFile(ctx)
        val bgFile = MetalStore.bgFile(ctx)
        if (!meta.exists() || !bgFile.exists()) { freeTextures(); stamp = 0L; return }
        val st = meta.lastModified() + bgFile.lastModified()
        if (st == stamp && cols > 0) return
        val info = MetalStore.readInfo(ctx) ?: return
        val opts = BitmapFactory.Options().apply { inScaled = false }
        val bgBmp = BitmapFactory.decodeFile(bgFile.path, opts) ?: return
        val frames = IntArray(info.cols * info.rows)
        var ok = true
        val newBg: Int
        freeTextures()
        newBg = newTexture(bgBmp)
        bgW = bgBmp.width; bgH = bgBmp.height
        bgBmp.recycle()
        for (i in frames.indices) {
            val f = BitmapFactory.decodeFile(MetalStore.frameFile(ctx, i).path, opts)
            if (f == null) { ok = false; break }
            frames[i] = newTexture(f)
            f.recycle()   // the GPU keeps the pixels; free the CPU copy
        }
        if (!ok) { GLES20.glDeleteTextures(1, intArrayOf(newBg), 0); GLES20.glDeleteTextures(frames.size, frames, 0); return }
        texBg = newBg; texF = frames; cols = info.cols; rows = info.rows
        for (k in 0..3) box[k] = info.box[k]
        stamp = st
    }

    private fun step(s: Spring, target: Float, k: Float, dt: Float) {
        val c = 2f * sqrt(k)                  // critically damped: reaches the target as fast as possible with no overshoot
        var rem = dt
        while (rem > 0f) {
            val hstep = min(rem, 0.004f)
            val a = k * (target - s.p) - c * s.v
            s.v += a * hstep
            s.p += s.v * hstep
            rem -= hstep
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        if (broken) { GLES20.glClearColor(0.03f, 0.06f, 0.09f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); return }
        if (reload) { reload = false; loadAssets() }
        if (cols == 0) { GLES20.glClearColor(0.03f, 0.06f, 0.09f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); return }

        val now = System.nanoTime()
        val dt = if (last == 0L) 0.008f else ((now - last) / 1e9f).coerceIn(0.001f, 0.05f)
        last = now
        idleT += dt

        // ---- tilt -> a smooth target ----
        var tx = 0f
        var ty = 0f
        if (have) {
            if (resetBase) { resetBase = false; base = lrf; pbase = prf }
            base += (lrf - base) * (dt * 0.48f).coerceAtMost(1f)       // a held tilt slowly eases back to centre
            tx = ((lrf - base) / 10f).coerceIn(-1f, 1f)
            if (portrait) {
                pbase += (prf - pbase) * (dt * 0.48f).coerceAtMost(1f)
                ty = ((prf - pbase) / 10f).coerceIn(-1f, 1f)
            }
        }
        tx += sin(idleT * 0.37f) * 0.10f + sin(idleT * 0.91f) * 0.035f   // slow floating drift
        ty += cos(idleT * 0.29f) * 0.09f + sin(idleT * 0.73f) * 0.03f

        var sT = touchD
        if (pageAnchor < 0f) pageAnchor = pageX
        if (pageStep > 0f) sT += -(pageX - pageAnchor) / pageStep
        pageAnchor += (pageX - pageAnchor) * (dt * 2f).coerceAtMost(1f)
        sT = sT.coerceIn(-1f, 1f)

        step(sx, tx, 46f, dt)
        step(sy, ty, 40f, dt)
        step(ss, sT, 44f, dt)
        val ux = ((-sx.p * 0.18f + ss.p * 0.08f).coerceIn(-0.19f, 0.19f)) / 0.19f
        val uy = ((-sy.p * 0.09f).coerceIn(-0.09f, 0.09f)) / 0.09f

        // ---- pick and weight the four surrounding views ----
        val fx = (ux.coerceIn(-1f, 1f) + 1f) / 2f * (cols - 1)
        val fy = (uy.coerceIn(-1f, 1f) + 1f) / 2f * (rows - 1)
        val c0 = floor(fx).toInt().coerceIn(0, cols - 1)
        val c1 = min(c0 + 1, cols - 1)
        val r0 = floor(fy).toInt().coerceIn(0, rows - 1)
        val r1 = min(r0 + 1, rows - 1)
        val tX = fx - c0
        val tY = fy - r0

        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texBg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texF[r0 * cols + c0])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texF[r0 * cols + c1])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texF[r1 * cols + c0])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE4); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texF[r1 * cols + c1])
        GLES20.glUniform2f(uRes, w.toFloat(), h.toFloat())
        GLES20.glUniform2f(uBgSz, bgW.toFloat(), bgH.toFloat())
        val sc = maxOf(w.toFloat() / bgW, h.toFloat() / bgH) * 1.06f
        GLES20.glUniform2f(uBgT, -0.04f * ux * bgW * sc, -0.03f * uy * bgH * sc)
        GLES20.glUniform4f(uBox, box[0], box[1], box[2], box[3])
        GLES20.glUniform2f(uW, tX, tY)
        val a = GLES20.glGetAttribLocation(prog, "a")
        GLES20.glEnableVertexAttribArray(a)
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    companion object {
        const val VERT = "attribute vec2 a;varying vec2 v_uv;void main(){v_uv=vec2((a.x+1.)*.5,(1.-a.y)*.5);gl_Position=vec4(a,0.,1.);}"

        const val FRAG = """
precision highp float;
varying vec2 v_uv;
uniform sampler2D u_bg, u_f0, u_f1, u_f2, u_f3;
uniform vec2 u_res, u_bgsz, u_bgt, u_t;
uniform vec4 u_box;

vec4 view(sampler2D s, vec2 p) {
  vec2 q = (p - u_box.xy) / (u_box.zw - u_box.xy);
  if (q.x < 0. || q.y < 0. || q.x > 1. || q.y > 1.) return vec4(0.);
  return texture2D(s, q);
}

void main() {
  // backdrop: cover-fit, slightly zoomed, drifting opposite the tilt
  vec2 px = v_uv * u_res;
  float sc = max(u_res.x / u_bgsz.x, u_res.y / u_bgsz.y) * 1.06;
  vec2 size = u_bgsz * sc;
  vec2 buv = (px - u_bgt - (u_res - size) * .5) / size;
  vec3 bg = texture2D(u_bg, buv).rgb;
  // the four surrounding views, blended exactly (premultiplied alpha)
  vec4 a = view(u_f0, v_uv), b = view(u_f1, v_uv), c = view(u_f2, v_uv), d = view(u_f3, v_uv);
  vec4 o = mix(mix(a, b, u_t.x), mix(c, d, u_t.x), u_t.y);
  vec3 col = o.rgb + bg * (1. - o.a);
  // a hair of noise hides banding in the dark gradients
  col += (fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - .5) / 255.;
  gl_FragColor = vec4(clamp(col, 0., 1.), 1.);
}"""
    }
}

/** Canvas version of the scene, used only for the static still (one view at rest). */
object MetalScene {
    fun draw(c: Canvas, w: Float, h: Float, bg: Bitmap, frame: Bitmap?, box: FloatArray, paint: Paint) {
        val s = maxOf(w / bg.width, h / bg.height) * 1.06f
        val iw = bg.width * s
        val ih = bg.height * s
        c.drawColor(Color.rgb(8, 16, 22))
        c.drawBitmap(bg, null, RectF((w - iw) / 2f, (h - ih) / 2f, (w + iw) / 2f, (h + ih) / 2f), paint)
        if (frame != null) c.drawBitmap(frame, null, RectF(box[0] * w, box[1] * h, box[2] * w, box[3] * h), paint)
    }
}
