package com.carterhostel.skyline

import ai.onnxruntime.OnnxJavaType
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

/**
 * Free, on-device inpainting with MI-GAN (Picsart AI Research, MIT licence), run through ONNX Runtime.
 * The ~80 MB model file is downloaded once from Hugging Face and then works offline.
 * The ONNX "pipeline" takes a uint8 RGB image and a uint8 mask (255 = keep, 0 = fill) and returns the repainted image.
 */
object MiGan {
    private const val MODEL_URL = "https://huggingface.co/andraniksargsyan/migan/resolve/main/migan_pipeline_v2.onnx"
    private const val MIN_BYTES = 40_000_000L

    fun modelFile(ctx: Context) = File(ctx.filesDir, "migan_pipeline_v2.onnx")
    fun ready(ctx: Context) = modelFile(ctx).let { it.exists() && it.length() > MIN_BYTES }

    private fun download(ctx: Context, progress: (String) -> Unit) {
        val tmp = File(ctx.filesDir, "migan.part")
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.instanceFollowRedirects = true
        if (conn.responseCode != 200) throw Exception("model download failed (HTTP ${conn.responseCode})")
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
                        progress("Downloading the free AI model (one time): $mb" + (if (total > 0) " / ${total / 1_000_000}" else "") + " MB")
                    }
                }
            }
        }
        if (tmp.length() < MIN_BYTES) { tmp.delete(); throw Exception("model download was incomplete") }
        modelFile(ctx).delete()
        if (!tmp.renameTo(modelFile(ctx))) throw Exception("couldn't save the model file")
    }

    /** Returns the repainted photo as ARGB pixels. [fill] is true where pixels must be repainted. */
    fun inpaint(ctx: Context, photo: Bitmap, fill: BooleanArray, progress: (String) -> Unit): IntArray {
        if (!ready(ctx)) download(ctx, progress)
        progress("Repainting the background with the free AI model…")
        val w = photo.width
        val h = photo.height
        val n = w * h
        val px = IntArray(n)
        photo.getPixels(px, 0, w, 0, 0, w, h)

        val img = ByteBuffer.allocateDirect(3 * n)
        val msk = ByteBuffer.allocateDirect(n)
        for (i in 0 until n) {
            val c = px[i]
            img.put(i, Color.red(c).toByte())
            img.put(n + i, Color.green(c).toByte())
            img.put(2 * n + i, Color.blue(c).toByte())
            msk.put(i, if (fill[i]) 0.toByte() else 255.toByte())
        }

        val env = OrtEnvironment.getEnvironment()
        val session = env.createSession(modelFile(ctx).path, OrtSession.SessionOptions())
        try {
            val names = session.inputNames.toList()
            val imgName = names.firstOrNull { it.contains("image", true) } ?: names[0]
            val mskName = names.firstOrNull { it.contains("mask", true) } ?: names[1]
            val imgT = OnnxTensor.createTensor(env, img, longArrayOf(1, 3, h.toLong(), w.toLong()), OnnxJavaType.UINT8)
            val mskT = OnnxTensor.createTensor(env, msk, longArrayOf(1, 1, h.toLong(), w.toLong()), OnnxJavaType.UINT8)
            val res = session.run(mapOf(imgName to imgT, mskName to mskT))
            try {
                val out = (res.get(0) as OnnxTensor).byteBuffer
                out.rewind()
                if (out.remaining() < 3 * n) throw Exception("unexpected output size from the model")
                val outPx = IntArray(n)
                for (i in 0 until n) {
                    outPx[i] = Color.rgb(out.get(i).toInt() and 0xFF, out.get(n + i).toInt() and 0xFF, out.get(2 * n + i).toInt() and 0xFF)
                }
                return outPx
            } finally {
                res.close(); imgT.close(); mskT.close()
            }
        } finally {
            session.close()
        }
    }
}
