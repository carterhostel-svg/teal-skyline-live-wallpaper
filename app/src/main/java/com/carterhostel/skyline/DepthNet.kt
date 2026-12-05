package com.carterhostel.skyline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max

/**
 * Free on-device depth estimation with Depth Anything V2 Small (Apache-2.0) through ONNX Runtime.
 * The model (27 MB quantized, with the 99 MB full model as a fallback) is downloaded once from Hugging Face.
 * Output is relative inverse depth: larger = closer to the camera.
 */
object DepthNet {
    private const val BASE = "https://huggingface.co/onnx-community/depth-anything-v2-small/resolve/main/onnx/"
    private val MODELS = listOf("model_quantized.onnx" to 20_000_000L, "model.onnx" to 80_000_000L)

    class Depth(val w: Int, val h: Int, val v: FloatArray)

    fun estimate(ctx: Context, photo: Bitmap, progress: (String) -> Unit): Depth {
        var last: Throwable? = null
        for ((name, minBytes) in MODELS) {
            try {
                val f = File(ctx.filesDir, "depth_$name")
                if (!f.exists() || f.length() < minBytes) download(name, f, minBytes, progress)
                progress("Reading the depth of your photo…")
                return run(f, photo)
            } catch (e: Throwable) {
                last = e
                File(ctx.filesDir, "depth_$name").delete()
            }
        }
        throw Exception("depth model failed: ${last?.message ?: last?.javaClass?.simpleName}")
    }

    private fun download(name: String, dest: File, minBytes: Long, progress: (String) -> Unit) {
        val tmp = File(dest.parentFile, dest.name + ".part")
        val conn = URL(BASE + name).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.instanceFollowRedirects = true
        if (conn.responseCode != 200) throw Exception("download failed (HTTP ${conn.responseCode})")
        val total = conn.contentLengthLong
        var done = 0L
        var lastMb = -1L
        conn.inputStream.use { ins ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    done += r
                    val mb = done / 1_000_000
                    if (mb != lastMb) {
                        lastMb = mb
                        progress("Downloading the free depth model (one time): $mb" + (if (total > 0) " / ${total / 1_000_000}" else "") + " MB")
                    }
                }
            }
        }
        if (tmp.length() < minBytes) { tmp.delete(); throw Exception("download was incomplete") }
        dest.delete()
        if (!tmp.renameTo(dest)) throw Exception("couldn't save the model file")
    }

    private fun run(modelFile: File, photo: Bitmap): Depth {
        val longEdge = 518f
        val sc = longEdge / max(photo.width, photo.height)
        val w = max(14, ceil(photo.width * sc / 14f).toInt() * 14)
        val h = max(14, ceil(photo.height * sc / 14f).toInt() * 14)
        val small = Bitmap.createScaledBitmap(photo, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val n = w * h
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val fb = ByteBuffer.allocateDirect(3 * n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until n) {
            val c = px[i]
            fb.put(i, (Color.red(c) / 255f - mean[0]) / std[0])
            fb.put(n + i, (Color.green(c) / 255f - mean[1]) / std[1])
            fb.put(2 * n + i, (Color.blue(c) / 255f - mean[2]) / std[2])
        }
        val env = OrtEnvironment.getEnvironment()
        val session = env.createSession(modelFile.path, OrtSession.SessionOptions())
        try {
            val inName = session.inputNames.first()
            val t = OnnxTensor.createTensor(env, fb, longArrayOf(1, 3, h.toLong(), w.toLong()))
            val res = session.run(mapOf(inName to t))
            try {
                val out = (res.get(0) as OnnxTensor).floatBuffer
                out.rewind()
                if (out.remaining() < n) throw Exception("unexpected depth output size")
                val d = FloatArray(n)
                out.get(d)
                return Depth(w, h, d)
            } finally {
                res.close(); t.close()
            }
        } finally {
            session.close()
        }
    }
}
