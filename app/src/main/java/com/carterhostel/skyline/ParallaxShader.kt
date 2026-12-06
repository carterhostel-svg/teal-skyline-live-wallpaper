package com.carterhostel.skyline

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader

object ParallaxFlags {
    /** Set if the GPU path ever fails, so everything falls back to the mesh warp for good. */
    @Volatile var broken = false
}

/**
 * Per-pixel parallax on the GPU (AGSL, Android 13+). Every screen pixel looks up the depth where its content comes from
 * and steps a few times to land on the right source pixel. Nothing is stretched across object edges, because there are
 * no triangles to stretch - so edges stay crisp instead of wobbling. Use only when SDK_INT >= 33.
 */
@SuppressLint("NewApi")
class ParallaxShader33 {
    private val shader = RuntimeShader(SRC)
    private val paint = Paint()
    private var lastPhoto: Bitmap? = null
    private var lastDepth: Bitmap? = null

    /** [shx]/[shy]: canvas pixels moved per unit of depth difference. Returns false if the GPU path can't be used. */
    fun draw(
        c: Canvas, w: Float, h: Float, photo: Bitmap, depth: Bitmap,
        left: Float, top: Float, scale: Float, shx: Float, shy: Float, focus: Float
    ): Boolean {
        return try {
            if (photo !== lastPhoto) {
                val s = BitmapShader(photo, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                shader.setInputShader("photo", s)
                lastPhoto = photo
            }
            if (depth !== lastDepth) {
                val s = BitmapShader(depth, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                shader.setInputShader("depthTex", s)
                lastDepth = depth
            }
            shader.setFloatUniform("uOrigin", left, top)
            shader.setFloatUniform("uScale", scale)
            shader.setFloatUniform("uSh", shx, shy)
            shader.setFloatUniform("uFocus", focus)
            shader.setFloatUniform("uDepthK", depth.width.toFloat() / photo.width)
            shader.setFloatUniform("uPhoto", photo.width.toFloat(), photo.height.toFloat())
            paint.shader = shader
            c.drawRect(0f, 0f, w, h, paint)
            true
        } catch (t: Throwable) {
            ParallaxFlags.broken = true
            false
        }
    }

    companion object {
        private const val SRC = """
uniform shader photo;
uniform shader depthTex;
uniform float2 uOrigin;
uniform float uScale;
uniform float2 uSh;
uniform float uFocus;
uniform float uDepthK;
uniform float2 uPhoto;

half4 main(float2 frag) {
    float2 p = (frag - uOrigin) / uScale;
    float2 s = p;
    for (int i = 0; i < 4; i++) {
        float d = depthTex.eval(s * uDepthK).r;
        d = clamp(d - uFocus, -0.8, 0.8);
        s = clamp(p - (uSh / uScale) * d, float2(0.0, 0.0), uPhoto - float2(1.0, 1.0));
    }
    return photo.eval(s);
}
"""
    }
}

