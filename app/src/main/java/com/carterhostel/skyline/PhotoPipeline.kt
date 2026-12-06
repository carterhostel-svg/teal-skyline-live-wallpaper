package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Turns any photo into two layers for the "My photo" wallpaper:
 *  - fg: the subject(s) cut out by ML Kit (on the phone, no internet)
 *  - bg: the photo with a thin band behind/around the subject rebuilt, so tilting never shows a hole.
 * The band is rebuilt by mirroring nearby real background across the subject's edge (keeps real texture, no blur),
 * or, optionally, the whole subject is removed by a generative inpainting API (Stability AI) using the user's own key.
 */
object PhotoPipeline {
    class Failure(msg: String) : Exception(msg)
    enum class FillMode { OFFLINE, MIGAN, STABILITY, DEPTH }

    fun bgFile(ctx: Context) = File(ctx.filesDir, "myphoto_bg.jpg")
    fun fgFile(ctx: Context) = File(ctx.filesDir, "myphoto_fg.png")
    fun depthFile(ctx: Context) = File(ctx.filesDir, "myphoto_depth.png")
    fun backFile(ctx: Context) = File(ctx.filesDir, "myphoto_back.jpg")      // background rebuilt behind hard edges
    fun farFile(ctx: Context) = File(ctx.filesDir, "myphoto_far.png")        // depth of that background layer
    fun metaFile(ctx: Context) = File(ctx.filesDir, "myphoto_meta.txt")
    private fun clearExtras(ctx: Context) { backFile(ctx).delete(); farFile(ctx).delete(); metaFile(ctx).delete() }
    fun readStrength(ctx: Context): Float = try {
        metaFile(ctx).readText().substringAfter("strength=").trim().toFloat().coerceIn(0.3f, 1f)
    } catch (e: Exception) { 1f }
    fun exists(ctx: Context) = bgFile(ctx).exists() && (fgFile(ctx).exists() || depthFile(ctx).exists())

    /** Returns a short note for the user ("Offline fill used." etc.). */
    fun make(ctx: Context, uri: Uri, screenW: Int, screenH: Int, mode: FillMode, aiKey: String?, progress: (String) -> Unit): String {
        val tw = min(screenW, 1080)
        val th = (tw.toFloat() * screenH / screenW).roundToInt()
        progress("Loading photo…")
        val photo = loadCropped(ctx, uri, tw, th)
        if (mode == FillMode.DEPTH) return makeDepth(ctx, photo, progress)
        val w = photo.width
        val h = photo.height
        val n = w * h
        val px = IntArray(n)
        photo.getPixels(px, 0, w, 0, 0, w, h)

        progress("Finding the people / subject…")
        val conf = segment(photo)
        val alpha = FloatArray(n)
        var covered = 0
        for (i in 0 until n) {
            alpha[i] = smooth(0.35f, 0.75f, conf[i])
            if (alpha[i] > 0.5f) covered++
        }
        val frac = covered.toFloat() / n
        if (frac < 0.01f) throw Failure("No clear subject found in this photo. Try one with a person, pet or object standing out.")
        if (frac > 0.92f) throw Failure("The subject fills almost the whole photo, so there is no background to separate.")
        val inS = BooleanArray(n) { alpha[it] > 0.5f }

        progress("Measuring edges…")
        val dIn = nearest(BooleanArray(n) { !inS[it] }, w, h).d2     // inside the subject: distance to the outside
        val dOut = nearest(inS, w, h).d2                              // outside: distance to the subject

        // --- foreground layer ---
        val fgPx = IntArray(n)
        for (i in 0 until n) {
            val a = (alpha[i] * 255f).roundToInt().coerceIn(0, 255)
            fgPx[i] = if (a == 0) 0 else Color.argb(a, Color.red(px[i]), Color.green(px[i]), Color.blue(px[i]))
        }
        val fg = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        fg.setPixels(fgPx, 0, w, 0, 0, w, h)

        // --- background layer: offline band fill ---
        progress("Rebuilding the background behind the subject…")
        val band = (0.05f * w).roundToInt()           // wider than the largest parallax shift
        val halo = 3
        val valid = BooleanArray(n) { !inS[it] && dOut[it] > halo * halo }
        val hole = BooleanArray(n) { (inS[it] && dIn[it] <= band * band) || (!inS[it] && dOut[it] <= halo * halo) }
        val near = nearest(valid, w, h).src
        val bgPx = px.copyOf()
        for (i in 0 until n) {
            if (!hole[i]) continue
            val q = near[i]
            if (q < 0) continue
            val x = i % w
            val y = i / w
            val rx = 2 * (q % w) - x
            val ry = 2 * (q / w) - y
            var pick = q
            if (rx in 0 until w && ry in 0 until h && valid[ry * w + rx]) pick = ry * w + rx   // mirror across the edge
            bgPx[i] = px[pick]
        }
        var note = "Offline fill used."

        // --- optional: AI fill removes the whole subject from the background ---
        if (mode != FillMode.OFFLINE) {
            try {
                val fillMask = BooleanArray(n) { inS[it] || dOut[it] <= 100 }
                val gp: IntArray
                if (mode == FillMode.MIGAN) {
                    gp = MiGan.inpaint(ctx, photo, fillMask, progress)
                } else {
                    if (aiKey.isNullOrBlank()) throw Failure("no Stability key")
                    progress("Asking the AI to repaint the background (can take up to a minute)…")
                    val maskPx = IntArray(n) { if (fillMask[it]) Color.WHITE else Color.BLACK }
                    val maskBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.setPixels(maskPx, 0, w, 0, 0, w, h) }
                    val imgBytes = ByteArrayOutputStream().also { photo.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
                    val maskBytes = ByteArrayOutputStream().also { maskBmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                    val out = stabilityInpaint(aiKey.trim(), imgBytes, maskBytes)
                    val gen = BitmapFactory.decodeByteArray(out, 0, out.size) ?: throw Failure("The AI returned something that is not an image.")
                    val genS = if (gen.width != w || gen.height != h) Bitmap.createScaledBitmap(gen, w, h, true) else gen
                    gp = IntArray(n)
                    genS.getPixels(gp, 0, w, 0, 0, w, h)
                }
                for (i in 0 until n) {
                    val wgt = if (inS[i]) 1f else (1f - (sqrt(dOut[i].toFloat()) - 6f) / 6f).coerceIn(0f, 1f)
                    if (wgt <= 0f) continue
                    bgPx[i] = mix(bgPx[i], gp[i], wgt)
                }
                note = if (mode == FillMode.MIGAN) "Free AI fill used." else "AI fill used."
            } catch (e: Throwable) {
                note = "AI fill didn't work (${e.message ?: e.javaClass.simpleName}), so the offline fill was used."
            }
        }

        progress("Saving…")
        val bg = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bg.setPixels(bgPx, 0, w, 0, 0, w, h)
        depthFile(ctx).delete()
        clearExtras(ctx)
        bgFile(ctx).outputStream().use { bg.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        fgFile(ctx).outputStream().use { fg.compress(Bitmap.CompressFormat.PNG, 100, it) }
        photo.recycle(); bg.recycle(); fg.recycle()
        return note
    }

    /** Depth mode: no cut-out at all. The photo plus a smoothed depth map drive the mesh warp. */
    private fun makeDepth(ctx: Context, photo: Bitmap, progress: (String) -> Unit): String {
        val dep = DepthNet.estimate(ctx, photo, progress)
        progress("Shaping the 3D…")
        val n = dep.w * dep.h
        val sorted = dep.v.copyOf().also { it.sort() }
        val lo = sorted[(n * 0.02f).toInt()]
        val hi = sorted[(n * 0.98f).toInt().coerceAtMost(n - 1)]
        val span = max(1e-6f, hi - lo)
        var a = FloatArray(n) { ((dep.v[it] - lo) / span).coerceIn(0f, 1f) }
        // Edge-aware clean-up (guided filter, the photo is the guide): wide pass flattens wobble inside surfaces,
        // narrow pass snaps depth edges to the real object edges, so nothing is dragged along an edge.
        val small = Bitmap.createScaledBitmap(photo, dep.w, dep.h, true)
        val sp = IntArray(n)
        small.getPixels(sp, 0, dep.w, 0, 0, dep.w, dep.h)
        if (small !== photo) small.recycle()
        val guide = FloatArray(n) { val c = sp[it]; (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f }
        a = DepthRefine.guided(guide, a, dep.w, dep.h, max(3, dep.w / 45), 0.01f)
        a = DepthRefine.guided(guide, a, dep.w, dep.h, max(2, dep.w / 120), 0.0008f)
        val px = IntArray(n) { val g = (a[it] * 255f).roundToInt().coerceIn(0, 255); Color.rgb(g, g, g) }
        val bmp = Bitmap.createBitmap(dep.w, dep.h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, dep.w, 0, 0, dep.w, dep.h)

        // ---- photo check: how much hidden background would open up at full tilt? ----
        progress("Checking the photo's edges…")
        val dw = dep.w
        val dh = dep.h
        val win = max(3, dw / 60)
        var jumpSum = 0f
        for (y in 0 until dh) {
            var rowSum = 0f
            for (x in 0 until dw - win) {
                val dj = abs(a[y * dw + x + win] - a[y * dw + x])
                if (dj > 0.08f) rowSum += dj
            }
            jumpSum += rowSum / win
        }
        val hidden = (jumpSum / dh) * 0.09f          // share of the photo width that opens up at full swing
        var layered = hidden > 0.025f
        var strength = 1f
        var note = "3D depth ready."
        var back: Bitmap? = null
        var far: Bitmap? = null
        val pw = photo.width
        val ph = photo.height
        if (layered) {
            progress("Rebuilding the background behind sharp edges…")
            val r = ceil(hidden * 1.3f * dw).toInt().coerceIn(4, max(4, dw / 8))
            var farD = erodeMin(a, dw, dh, r)
            farD = DepthRefine.box(farD, dw, dh, 2)
            // near-side band along depth jumps, at photo resolution
            val bandF = FloatArray(pw * ph)
            var cnt = 0
            for (y in 0 until ph) for (x in 0 until pw) {
                val di = min(dh - 1, y * dh / ph) * dw + min(dw - 1, x * dw / pw)
                if (a[di] - farD[di] > 0.06f) { bandF[y * pw + x] = 1f; cnt++ }
            }
            if (cnt < pw * ph * 0.003f) {
                layered = false
            } else {
                val grown = DepthRefine.box(bandF, pw, ph, 3)
                val band = BooleanArray(pw * ph) { grown[it] > 0.01f }
                val src = IntArray(pw * ph)
                photo.getPixels(src, 0, pw, 0, 0, pw, ph)
                val fill = IntArray(pw * ph)
                var how = "offline fill"
                try {
                    val gp = MiGan.inpaint(ctx, photo, band, progress)
                    for (i in fill.indices) fill[i] = if (band[i]) gp[i] else src[i]
                    how = "free AI fill"
                } catch (e: Throwable) {
                    val near = nearest(BooleanArray(pw * ph) { !band[it] }, pw, ph).src
                    for (i in fill.indices) {
                        fill[i] = src[i]
                        if (!band[i]) continue
                        val q = near[i]
                        if (q < 0) continue
                        val x = i % pw
                        val y = i / pw
                        val rx = 2 * (q % pw) - x
                        val ry = 2 * (q / pw) - y
                        fill[i] = if (rx in 0 until pw && ry in 0 until ph && !band[ry * pw + rx]) src[ry * pw + rx] else src[q]
                    }
                }
                back = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also { it.setPixels(fill, 0, pw, 0, 0, pw, ph) }
                val fpx = IntArray(n) { val g = (farD[it] * 255f).roundToInt().coerceIn(0, 255); Color.rgb(g, g, g) }
                far = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888).also { it.setPixels(fpx, 0, dw, 0, 0, dw, dh) }
                strength = (0.10f / hidden).coerceIn(0.5f, 1f)
                note += " Sharp edges found, so the hidden background behind them was rebuilt ($how)."
            }
        }
        if (!layered) strength = 1f
        if (strength < 0.95f) note += " Tilt was softened a little for this photo."

        bgFile(ctx).outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        depthFile(ctx).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        clearExtras(ctx)
        val bk = back
        val fr = far
        if (bk != null && fr != null) {
            backFile(ctx).outputStream().use { bk.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            farFile(ctx).outputStream().use { fr.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        metaFile(ctx).writeText("strength=$strength")
        fgFile(ctx).delete()
        return note
    }

    /** Minimum over a (2r+1) square: gives every point the depth of the farthest thing nearby. */
    private fun erodeMin(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 1f
            for (k in -r..r) { val v = src[y * w + (x + k).coerceIn(0, w - 1)]; if (v < m) m = v }
            tmp[y * w + x] = m
        }
        for (y in 0 until h) for (x in 0 until w) {
            var m = 1f
            for (k in -r..r) { val v = tmp[(y + k).coerceIn(0, h - 1) * w + x]; if (v < m) m = v }
            out[y * w + x] = m
        }
        return out
    }

    private fun blurFloat(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val div = (2 * r + 1).toFloat()
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -r..r) s += src[y * w + (x + k).coerceIn(0, w - 1)]
            tmp[y * w + x] = s / div
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -r..r) s += tmp[(y + k).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = s / div
        }
        return out
    }

    private fun smooth(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(x: Int, y: Int) = (x + (y - x) * t).roundToInt().coerceIn(0, 255)
        return Color.rgb(ch(Color.red(a), Color.red(b)), ch(Color.green(a), Color.green(b)), ch(Color.blue(a), Color.blue(b)))
    }

    private fun loadCropped(ctx: Context, uri: Uri, tw: Int, th: Int): Bitmap {
        val cr = ctx.contentResolver
        val orient = try {
            cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (e: Exception) { null } ?: ExifInterface.ORIENTATION_NORMAL
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) throw Failure("Couldn't open that photo.")
        var sample = 1
        while (min(bounds.outWidth, bounds.outHeight) / (sample * 2) >= tw && max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= th) sample *= 2
        var bmp = cr.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw Failure("Couldn't open that photo.")
        val m = Matrix()
        when (orient) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        // centre-crop to the screen's shape, then scale to the working size
        val target = tw.toFloat() / th
        var cw = bmp.width
        var ch = (cw / target).roundToInt()
        if (ch > bmp.height) { ch = bmp.height; cw = (ch * target).roundToInt() }
        val cx = (bmp.width - cw) / 2
        val cy = (bmp.height - ch) / 2
        val cropped = Bitmap.createBitmap(bmp, cx, cy, cw, ch)
        return Bitmap.createScaledBitmap(cropped, tw, th, true).copy(Bitmap.Config.ARGB_8888, true)
    }

    private fun segment(photo: Bitmap): FloatArray {
        val seg = SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
        try {
            val res = Tasks.await(seg.process(InputImage.fromBitmap(photo, 0)))
            val buf = res.foregroundConfidenceMask ?: throw Failure("No subject found in this photo.")
            buf.rewind()
            val out = FloatArray(photo.width * photo.height)
            if (buf.remaining() < out.size) throw Failure("Unexpected mask size from the subject finder.")
            buf.get(out)
            return out
        } catch (e: Failure) {
            throw e
        } catch (e: Exception) {
            throw Failure("The subject finder isn't ready. The first time, Google downloads its model, so connect to the internet, wait a minute and try again.")
        } finally {
            seg.close()
        }
    }

    private class Near(val d2: IntArray, val src: IntArray)

    /** For every pixel: squared distance to, and index of, the nearest "source" pixel (two-pass propagation). */
    private fun nearest(isSrc: BooleanArray, w: Int, h: Int): Near {
        val n = w * h
        val d2 = IntArray(n) { if (isSrc[it]) 0 else Int.MAX_VALUE }
        val src = IntArray(n) { if (isSrc[it]) it else -1 }
        fun relax(i: Int, x: Int, y: Int, nx: Int, ny: Int) {
            if (nx < 0 || ny < 0 || nx >= w || ny >= h) return
            val s = src[ny * w + nx]
            if (s < 0) return
            val dx = x - s % w
            val dy = y - s / w
            val d = dx * dx + dy * dy
            if (d < d2[i]) { d2[i] = d; src[i] = s }
        }
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            relax(i, x, y, x - 1, y - 1); relax(i, x, y, x, y - 1); relax(i, x, y, x + 1, y - 1); relax(i, x, y, x - 1, y)
        }
        for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = y * w + x
            relax(i, x, y, x + 1, y + 1); relax(i, x, y, x, y + 1); relax(i, x, y, x - 1, y + 1); relax(i, x, y, x + 1, y)
        }
        return Near(d2, src)
    }

    private fun stabilityInpaint(key: String, image: ByteArray, mask: ByteArray): ByteArray {
        val boundary = "----skyline" + System.currentTimeMillis()
        val conn = URL("https://api.stability.ai/v2beta/stable-image/edit/inpaint").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 30000
        conn.readTimeout = 180000
        conn.setRequestProperty("Authorization", "Bearer $key")
        conn.setRequestProperty("Accept", "image/*")
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        conn.outputStream.use { out ->
            fun text(name: String, value: String) {
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            fun file(name: String, fileName: String, type: String, bytes: ByteArray) {
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$fileName\"\r\nContent-Type: $type\r\n\r\n".toByteArray())
                out.write(bytes)
                out.write("\r\n".toByteArray())
            }
            file("image", "photo.jpg", "image/jpeg", image)
            file("mask", "mask.png", "image/png", mask)
            text("prompt", "The same empty background scene, continued naturally with matching light, colour and texture. No people, no objects, no text.")
            text("negative_prompt", "person, people, human, face, body, hands, clothing, animal, text, watermark, blur, distortion")
            text("output_format", "png")
            out.write("--$boundary--\r\n".toByteArray())
        }
        val code = conn.responseCode
        if (code == 200) return conn.inputStream.use { it.readBytes() }
        val msg = try { conn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }?.take(160) } catch (e: Exception) { null }
        throw Failure("server said $code${if (msg.isNullOrBlank()) "" else ": $msg"}")
    }
}
