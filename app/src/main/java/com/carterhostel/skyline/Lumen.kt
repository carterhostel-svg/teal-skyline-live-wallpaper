package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min

/**
 * "Lumen" glass, ported from the Lumen web demo: one full-screen shader draws the backdrop image and, inside every
 * glass pane, bends it at the edges, splits red from blue like thick glass, and drifts a slow water ripple across it.
 * The shader source is the same GLSL as the web version; only the plumbing (GLSurfaceView + pane registry) is native.
 */
interface GlassPane { val glassRadius: Float }

object LumenHub {
    const val MAXP = 16
    class Snap(val n: Int, val rects: FloatArray, val rads: FloatArray)

    private val panes = ArrayList<WeakReference<View>>()
    @Volatile var snapshot = Snap(0, FloatArray(MAXP * 4), FloatArray(MAXP))

    fun register(v: View) { if (panes.none { it.get() === v }) panes.add(WeakReference(v)) }
    fun unregister(v: View) { panes.removeAll { it.get() === v || it.get() == null } }

    /** UI thread, once per frame: where every visible glass pane currently is, in dp relative to the Lumen view. */
    fun collect(host: View) {
        val d = host.resources.displayMetrics.density
        val hl = IntArray(2)
        host.getLocationOnScreen(hl)
        val rects = FloatArray(MAXP * 4)
        val rads = FloatArray(MAXP)
        var n = 0
        val loc = IntArray(2)
        val it = panes.iterator()
        while (it.hasNext() && n < MAXP) {
            val v = it.next().get()
            if (v == null) { it.remove(); continue }
            if (!v.isShown || v.width <= 0 || v.height <= 0) continue
            v.getLocationOnScreen(loc)
            val w = v.width * v.scaleX
            val h = v.height * v.scaleY
            val l = (loc[0] - hl[0]).toFloat()
            val t = (loc[1] - hl[1]).toFloat()
            if (t + h < -40f || t > host.height + 40f || l + w < -40f || l > host.width + 40f) continue
            val r = ((v as? GlassPane)?.glassRadius ?: 0f) * v.scaleX
            rects[n * 4] = l / d; rects[n * 4 + 1] = t / d; rects[n * 4 + 2] = w / d; rects[n * 4 + 3] = h / d
            rads[n] = min(r, min(w, h) / 2f) / d
            n++
        }
        snapshot = Snap(n, rects, rads)
    }
}

class LumenView(ctx: Context) : GLSurfaceView(ctx) {
    private val renderer = LumenRenderer(resources.displayMetrics.density)
    private var photo: Bitmap? = null
    private val frame = Choreographer.FrameCallback { tick() }
    private var running = false

    init {
        setEGLContextClientVersion(2)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
        preserveEGLContextOnPause = true
    }

    /** The picture behind everything. It is darkened and cropped to the screen shape so text stays readable. */
    fun setBackdropPhoto(p: Bitmap) {
        photo = p
        if (width > 0 && height > 0) compose()
    }

    private fun compose() {
        val p = photo ?: return
        val s = min(1f, 1080f / width)
        val w = max(8, (width * s).toInt())
        val h = max(8, (height * s).toInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        Backdrop.drawPhoto(c, p, w.toFloat(), h.toFloat())
        Backdrop.scrim(c, w.toFloat(), h.toFloat())
        renderer.pending = bmp
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w > 0 && h > 0) compose()
    }

    private fun tick() {
        if (!running) return
        LumenHub.collect(this)
        Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frame)
        super.onDetachedFromWindow()
    }
}

private class LumenRenderer(private val density: Float) : GLSurfaceView.Renderer {
    @Volatile var pending: Bitmap? = null
    private var current: Bitmap? = null
    private var prog = 0
    private var tex = 0
    private var broken = false
    private var w = 1
    private var h = 1
    private var imgW = 1
    private var imgH = 1
    private var last = 0L
    private var phase = 0f
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }
    private var uRes = 0; private var uT = 0; private var uDpr = 0; private var uN = 0
    private var uRect = 0; private var uRad = 0; private var uImgSz = 0
    private var uBlur = 0; private var uHasF = 0; private var uFRect = 0; private var uFRad = 0; private var uImg = 0
    private val zero4 = FloatArray(4)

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
            fun u(n: String) = GLES20.glGetUniformLocation(prog, n)
            uRes = u("u_res"); uT = u("u_t"); uDpr = u("u_dpr"); uN = u("u_n")
            uRect = u("u_rect[0]"); uRad = u("u_rad[0]"); uImgSz = u("u_imgsz")
            uBlur = u("u_blur"); uHasF = u("u_hasf"); uFRect = u("u_frect"); uFRad = u("u_frad"); uImg = u("u_img")
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            tex = t[0]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val px = ByteBuffer.allocateDirect(4).put(byteArrayOf(8, 16, 22, -1)); px.position(0)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
            broken = false
            current?.let { if (!it.isRecycled) upload(it) }   // the GL context was recreated: put the picture back
        } catch (e: Throwable) {
            broken = true
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width; h = height
        GLES20.glViewport(0, 0, width, height)
    }

    private fun upload(b: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        imgW = b.width; imgH = b.height
        current = b
    }

    override fun onDrawFrame(gl: GL10?) {
        if (broken) { GLES20.glClearColor(0.03f, 0.06f, 0.09f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); return }
        val p = pending
        if (p != null) { pending = null; upload(p) }
        val now = SystemClock.uptimeMillis()
        val dt = if (last == 0L) 16L else min(now - last, 50L)
        last = now
        phase = (phase + dt * 0.0005f) % 6.2831853f

        val s = LumenHub.snapshot
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(uImg, 0)
        GLES20.glUniform2f(uRes, w.toFloat(), h.toFloat())
        GLES20.glUniform2f(uImgSz, imgW.toFloat(), imgH.toFloat())
        GLES20.glUniform1f(uT, phase)
        GLES20.glUniform1f(uDpr, density)
        GLES20.glUniform1i(uN, s.n)
        GLES20.glUniform4fv(uRect, LumenHub.MAXP, s.rects, 0)
        GLES20.glUniform1fv(uRad, LumenHub.MAXP, s.rads, 0)
        GLES20.glUniform1f(uBlur, 0f)
        GLES20.glUniform1f(uHasF, 0f)
        GLES20.glUniform4fv(uFRect, 1, zero4, 0)
        GLES20.glUniform1f(uFRad, 0f)
        val a = GLES20.glGetAttribLocation(prog, "a")
        GLES20.glEnableVertexAttribArray(a)
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    companion object {
        const val VERT = "attribute vec2 a;void main(){gl_Position=vec4(a,0.,1.);}"

        // Same shader as the Lumen web demo (WebGL1 = GLSL ES 1.00 = what Android's GLES2 runs). Pane limit 8 -> 16.
        const val FRAG = """
precision highp float;
uniform vec2 u_res; uniform float u_t, u_dpr; uniform int u_n;
uniform vec4 u_rect[16]; uniform float u_rad[16];
uniform float u_blur, u_hasf, u_frad; uniform vec4 u_frect;
uniform sampler2D u_img; uniform vec2 u_imgsz;
const float TAU = 6.2831853;

vec3 bg(vec2 p) {
  vec2 vp = u_res / u_dpr;
  float sc = max(vp.x / u_imgsz.x, vp.y / u_imgsz.y);
  vec2 size = u_imgsz * sc;
  vec2 uv = (p - (vp - size) * .5) / size;
  return texture2D(u_img, uv).rgb;
}

vec2 water(vec2 p, out float caus) {
  vec2 d = vec2(0.); float tr = 0.;
  for (int i = 0; i < 4; i++) {
    float fi = float(i);
    float a = .55 + fi * 1.9;
    vec2 dir = vec2(cos(a), sin(a));
    float k = TAU / 110. * (1. + fi * .45);
    float s = (3. + 2. * fi - 5. * step(2.5, fi)) * (mod(fi, 2.) < .5 ? 1. : -1.);
    float w = 1. / (1. + fi * .7);
    float ph = dot(dir, p) * k + s * u_t + fi * 1.3;
    d += w * cos(ph) * dir;
    tr += -w * sin(ph) * k;
  }
  caus = clamp(1. / max(abs(1. + tr * 3.), .3) - 1., 0., 1.5);
  return d * 1.8;
}

float sdb(vec2 p, vec4 r, float rad) {
  vec2 h = r.zw * .5;
  vec2 q = abs(p - (r.xy + h)) - h + rad;
  return length(max(q, 0.)) + min(max(q.x, q.y), 0.) - rad;
}

float sdbs(vec2 p, vec4 r, float rad) {
  vec2 h = r.zw * .5;
  vec2 q = abs(p - (r.xy + h)) - h + rad;
  float mx = max(q.x, q.y), mn = min(q.x, q.y);
  float m = mx + log(1. + exp(.09 * (mn - mx))) / .09;
  return length(max(q, 0.)) + min(m, 0.) - rad;
}

vec3 bgb(vec2 p, float rad) {
  if (rad < .5) return bg(p);
  vec3 s = vec3(0.);
  for (int i = 0; i < 16; i++) {
    float fi = float(i);
    float a = fi * 2.39996;
    float r = sqrt((fi + .5) / 16.) * rad;
    s += bg(p + vec2(cos(a), sin(a)) * r);
  }
  return s / 16.;
}

vec3 pane(vec2 p, vec4 r, float rad, float br, float dim, vec3 col) {
  float d = sdb(p, r, rad);
  if (d > 1.) return col;
  vec2 n = normalize(vec2(sdbs(p + vec2(1., 0.), r, rad) - sdbs(p - vec2(1., 0.), r, rad),
                          sdbs(p + vec2(0., 1.), r, rad) - sdbs(p - vec2(0., 1.), r, rad)) + 1e-5);
  float dist = max(-d, 0.);
  float B = min(64., min(r.z, r.w) * .5);
  vec2 c = r.xy + r.zw * .5;
  vec2 q2 = p - c;
  vec2 inset = r.zw * .5 - abs(q2);
  vec2 tt = clamp(inset / B, 0., 1.);
  vec2 prof2 = pow(1. - sqrt(tt * (2. - tt)), vec2(.7));
  vec2 disp = -sign(q2) * prof2 * (1. - tt) * B * 3.2;
  float prof = max(prof2.x, prof2.y);
  float caus;
  vec2 wv = water(p, caus);
  vec2 vap = 5. * vec2(sin(p.y * .021 + 3. * u_t), cos(p.x * .017 - 3. * u_t));
  vec2 off = disp + wv + vap;
  float f = .26 * prof;
  vec3 g = vec3(bgb(p + off * (1. + f), br).r, bgb(p + off, br).g, bgb(p + off * (1. - f), br).b);
  g *= dim;
  g *= 1. - smoothstep(.25, 1., (p.y - r.y) / r.w) * .06;
  float facing = abs(n.y);
  g *= 1. - .22 * (1. - smoothstep(.5, 1.5, dist)) * (1. - facing);
  return mix(col, g, 1. - smoothstep(-1., 1., d));
}

void main() {
  vec2 p = vec2(gl_FragCoord.x, u_res.y - gl_FragCoord.y) / u_dpr;
  float br = u_blur * 18.;
  float dim = 1. - .2 * u_blur;
  vec3 col = bgb(p, br) * dim;
  for (int i = 0; i < 16; i++) {
    if (i >= u_n) break;
    col = pane(p, u_rect[i], u_rad[i], br, dim, col);
  }
  if (u_hasf > .5) col = pane(p, u_frect, u_frad, 0., 1., col);
  gl_FragColor = vec4(clamp(col, 0., 1.), 1.);
}"""
    }
}
