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

    /** Set by [estimate]: did this call have to download a model, and which one ran. Shown in the finished message. */
    @Volatile var lastDownloaded = false
    @Volatile var lastModel = ""

    private fun order(ctx: Context): List<String> {
        val dir = ctx.filesDir
        fun count(n: String) = try { File(dir, "depth_$n.fails").readText().trim().toInt() } catch (e: Exception) { 0 }
        var names = MODELS.map { it.first }.filter { count(it) < 2 }
        if (names.isEmpty()) { MODELS.forEach { File(dir, "depth_${it.first}.fails").delete() }; names = MODELS.map { it.first } }
        val preferred = try { File(dir, "depth_good.txt").readText().trim() } catch (e: Exception) { "" }
        return names.sortedBy { n -> if (n == preferred) 0 else if (File(dir, "depth_$n").exists()) 1 else 2 }
    }

    /** Makes sure a depth model is saved on the phone (for the "Download models now" button). */
    fun ensure(ctx: Context, progress: (String) -> Unit) {
        val name = order(ctx).first()
        val minBytes = MODELS.first { it.first == name }.second
        val f = File(ctx.filesDir, "depth_$name")
        if (f.exists() && f.length() >= minBytes) { ModelLog.log(ctx, "depth model $name already saved (${f.length() / 1_000_000} MB)"); return }
        ModelLog.log(ctx, "manual download of depth model $name")
        ModelDownload.fetch(BASE + name, f, minBytes, "depth model", progress)
    }

    fun status(ctx: Context): String {
        val dir = ctx.filesDir
        val good = try { File(dir, "depth_good.txt").readText().trim() } catch (e: Exception) { "" }
        return MODELS.joinToString("\n") { (n, min) ->
            val f = File(dir, "depth_$n")
            val strikes = try { File(dir, "depth_$n.fails").readText().trim() } catch (e: Exception) { "0" }
            val label = if (n.contains("quant")) "Depth model (small, 28 MB)" else "Depth model (full, 99 MB)"
            val st = when {
                f.exists() && f.length() >= min -> "saved, ${f.length() / 1_000_000} MB" + (if (n == good) ", in use" else "")
                f.exists() -> "partly downloaded (${f.length() / 1_000_000} MB)"
                else -> "not downloaded"
            }
            "$label: $st" + (if (strikes != "0") " · failed to run $strikes×" else "")
        }
    }

    /**
     * Each model is downloaded at most once and kept. The model that worked last time is tried first, and a model that
     * keeps failing on this phone is remembered and never fetched again. (Before, a failed run deleted the file, so the
     * 28 MB model was downloaded again on every wallpaper.)
     */
    fun estimate(ctx: Context, photo: Bitmap, progress: (String) -> Unit): Depth {
        val dir = ctx.filesDir
        val good = File(dir, "depth_good.txt")
        fun fails(n: String) = File(dir, "depth_$n.fails")
        fun count(n: String) = try { fails(n).readText().trim().toInt() } catch (e: Exception) { 0 }

        lastDownloaded = false
        lastModel = ""
        val names = order(ctx)
        ModelLog.log(ctx, "depth: order ${names.joinToString { n -> val f = File(dir, "depth_$n"); "$n(" + (if (f.exists()) "${f.length() / 1_000_000}MB" else "missing") + ")" }}")
        var last: Throwable? = null
        for (name in names) {
            val minBytes = MODELS.first { it.first == name }.second
            val f = File(dir, "depth_$name")
            try {
                if (!f.exists() || f.length() < minBytes) {
                    ModelLog.log(ctx, "depth: downloading $name (" + (if (f.exists()) "saved copy too small: ${f.length()} bytes" else "no saved copy") + ")")
                    ModelDownload.fetch(BASE + name, f, minBytes, "depth model", progress)
                    lastDownloaded = true
                }
            } catch (e: Throwable) {
                last = e          // network trouble: keep whatever we already have and try the next model
                ModelLog.log(ctx, "depth: download of $name failed: ${e.message}")
                continue
            }
            try {
                progress("Reading the depth of your photo…")
                val d = run(f, photo)
                good.writeText(name)
                fails(name).delete()
                lastModel = name
                ModelLog.log(ctx, "depth: $name ran OK" + (if (lastDownloaded) " (downloaded this time)" else " (saved copy, no download)"))
                return d
            } catch (e: OutOfMemoryError) {
                ModelLog.log(ctx, "depth: $name ran out of memory")
                throw Exception("Not enough free memory for the depth model - close other apps and try again.")
            } catch (e: Throwable) {
                last = e
                fails(name).writeText((count(name) + 1).toString())   // two strikes and this model is skipped; the file is kept
                ModelLog.log(ctx, "depth: $name failed to run (strike ${count(name)}): ${e.message ?: e.javaClass.simpleName}")
            }
        }
        throw Exception("depth model failed: ${last?.message ?: last?.javaClass?.simpleName}")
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
