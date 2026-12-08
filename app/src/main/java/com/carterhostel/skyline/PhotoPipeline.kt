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
        metaFile(ctx).readText().substringAfter("strength=").substringBefore("\n").trim().toFloat().coerceIn(0.3f, 1f)
    } catch (e: Exception) { 1f }
    fun readNearD(ctx: Context): Float = try {
        metaFile(ctx).readText().substringAfter("nearD=").substringBefore("\n").trim().toFloat()
    } catch (e: Exception) { 0f }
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
        // ---- photo doctor: try each approach, simulate the worst-case tilt, keep the least damaged ----
        progress("Analysing the photo…")
        val dw = dep.w
        val dh = dep.h
        val pw = photo.width
        val ph = photo.height
        val fillQ = 0.6f                                   // how risky an invented background is, relative to smearing
        var note = "3D depth ready" + (if (DepthNet.lastDownloaded) " (depth model downloaded now)." else " (used the saved depth model, no download).")
        var strength = 1f
        var nearD = 0f
        var nearBmp: Bitmap? = null
        var bgOut: Bitmap = photo
        var depthOut: FloatArray = a

        val plain = PhotoDoctor.plan(a, null, 0f, dw, dh, fillQ)
        strength = plain.strength
        if (plain.score > 0.012f) {
            // risky edges: look at the picture and compare the alternatives
            val labels = PhotoDoctor.labels(photo)
            val subjectLike = PhotoDoctor.looksLikeSubject(labels)
            class Cand(val label: String, val mask: BooleanArray?, val plan: PhotoDoctor.Plan, val rank: Float)
            val cands = ArrayList<Cand>()
            cands.add(Cand("smooth depth", null, plain, plain.score + 0.05f * (1f - plain.strength)))
            val nm = findNear(a, dw, dh)
            if (nm != null) {
                val pl = PhotoDoctor.plan(fillFarDepth(a, nm, dw, dh), nm, medianIn(a, nm), dw, dh, fillQ)
                cands.add(Cand("nearest object cut out", nm, pl, pl.score + 0.05f * (1f - pl.strength) + (if (subjectLike) 0.004f else 0f)))
            }
            val sm = subjectMask(photo, dw, dh)
            if (sm != null) {
                val pl = PhotoDoctor.plan(fillFarDepth(a, sm, dw, dh), sm, medianIn(a, sm), dw, dh, fillQ)
                cands.add(Cand("subject cut out", sm, pl, pl.score + 0.05f * (1f - pl.strength) - (if (subjectLike) 0.01f else 0f)))
            }
            val win = cands.minByOrNull { it.rank }!!
            strength = win.plan.strength
            val seen = if (labels.isEmpty()) "" else " (sees: ${labels.joinToString(", ")})"
            note += " Photo check$seen: used ${win.label}."
            if (win.mask != null) {
                try {
                    progress("Rebuilding the background behind the foreground…")
                    val lay = buildLayered(ctx, photo, win.mask, dw, dh, progress)
                    nearBmp = lay.near
                    bgOut = lay.bg
                    depthOut = win.plan.depthFar
                    nearD = win.plan.nearD
                    note += " Background rebuilt (${lay.how})."
                } catch (e: Throwable) {
                    nearBmp = null; bgOut = photo; depthOut = a; nearD = 0f
                    strength = plain.strength
                    note += " (Cut-out failed, kept plain depth.)"
                }
            }
        }
        if (strength < 0.95f) note += " Tilt set to ${(strength * 100).roundToInt()}% for a clean result."

        progress("Saving…")
        val px = IntArray(n) { val g = (depthOut[it] * 255f).roundToInt().coerceIn(0, 255); Color.rgb(g, g, g) }
        val bmp = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, dw, 0, 0, dw, dh)
        bgFile(ctx).outputStream().use { bgOut.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        depthFile(ctx).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        clearExtras(ctx)
        val nb = nearBmp
        if (nb != null) fgFile(ctx).outputStream().use { nb.compress(Bitmap.CompressFormat.PNG, 100, it) } else fgFile(ctx).delete()
        metaFile(ctx).writeText("strength=$strength\nnearD=$nearD")
        return note
    }

    private class Layered(val near: Bitmap, val bg: Bitmap, val how: String)

    /** Cuts the masked object out as an alpha layer (edges snapped to the photo) and repaints the background behind it. */
    private fun buildLayered(ctx: Context, photo: Bitmap, nm: BooleanArray, dw: Int, dh: Int, progress: (String) -> Unit): Layered {
        val pw = photo.width
        val ph = photo.height
        // half-resolution work area keeps memory low; edges are snapped to the photo with the guided filter
        val hw = pw / 2
        val hh = ph / 2
        val small = Bitmap.createScaledBitmap(photo, hw, hh, true)
        val sp = IntArray(hw * hh)
        small.getPixels(sp, 0, hw, 0, 0, hw, hh)
        if (small !== photo) small.recycle()
        val guideH = FloatArray(hw * hh) { val c = sp[it]; (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f }
        val maskH = FloatArray(hw * hh) { if (nm[min(dh - 1, (it / hw) * dh / hh) * dw + min(dw - 1, (it % hw) * dw / hw)]) 1f else 0f }
        var alphaH = DepthRefine.guided(guideH, DepthRefine.box(maskH, hw, hh, 2), hw, hh, 6, 0.002f)
        alphaH = FloatArray(hw * hh) { smooth(0.3f, 0.7f, alphaH[it]) }

        val src = IntArray(pw * ph)
        photo.getPixels(src, 0, pw, 0, 0, pw, ph)
        val fgPx = IntArray(pw * ph)
        for (y in 0 until ph) for (x in 0 until pw) {
            val i = y * pw + x
            val al = sampleBilinear(alphaH, hw, hh, x * (hw - 1f) / (pw - 1f), y * (hh - 1f) / (ph - 1f))
            val a8 = (al * 255f).roundToInt().coerceIn(0, 255)
            fgPx[i] = if (a8 == 0) 0 else Color.argb(a8, Color.red(src[i]), Color.green(src[i]), Color.blue(src[i]))
        }
        val near = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also { it.setPixels(fgPx, 0, pw, 0, 0, pw, ph) }

        val grown = DepthRefine.box(FloatArray(hw * hh) { if (alphaH[it] > 0.05f) 1f else 0f }, hw, hh, 3)
        val fill = BooleanArray(pw * ph) { grown[min(hh - 1, (it / pw) / 2) * hw + min(hw - 1, (it % pw) / 2)] > 0.01f }
        val bgPx = src.copyOf()
        var how = "offline fill"
        try {
            val gp = MiGan.inpaint(ctx, photo, fill, progress)
            for (i in bgPx.indices) if (fill[i]) bgPx[i] = gp[i]
            how = "free AI fill"
        } catch (e: Throwable) {
            val nearSrc = nearest(BooleanArray(pw * ph) { !fill[it] }, pw, ph).src
            for (i in bgPx.indices) {
                if (!fill[i]) continue
                val q = nearSrc[i]
                if (q < 0) continue
                val x = i % pw
                val y = i / pw
                val rx = 2 * (q % pw) - x
                val ry = 2 * (q / pw) - y
                bgPx[i] = if (rx in 0 until pw && ry in 0 until ph && !fill[ry * pw + rx]) src[ry * pw + rx] else src[q]
            }
        }
        val bg = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also { it.setPixels(bgPx, 0, pw, 0, 0, pw, ph) }
        return Layered(near, bg, how)
    }

    /** Depth for the background layer: the foreground area takes the depth of the nearest background pixel. */
    private fun fillFarDepth(a: FloatArray, nm: BooleanArray, w: Int, h: Int): FloatArray {
        val grow = DepthRefine.box(FloatArray(w * h) { if (nm[it]) 1f else 0f }, w, h, 3)
        val valid = BooleanArray(w * h) { grow[it] <= 0.01f }
        val nsrc = nearest(valid, w, h).src
        val fd = FloatArray(w * h) { if (valid[it] || nsrc[it] < 0) a[it] else a[nsrc[it]] }
        return DepthRefine.box(fd, w, h, 2)
    }

    private fun medianIn(a: FloatArray, nm: BooleanArray): Float {
        val v = ArrayList<Float>()
        for (i in a.indices) if (nm[i]) v.add(a[i])
        if (v.isEmpty()) return 0f
        v.sort()
        return v[v.size / 2]
    }

    /** The photo's main subject (ML Kit, on the phone) as a mask at depth resolution, or null if none is clear. */
    private fun subjectMask(photo: Bitmap, w: Int, h: Int): BooleanArray? {
        return try {
            val conf = segment(photo)
            val pw = photo.width
            val ph = photo.height
            val raw = BooleanArray(w * h) { conf[min(ph - 1, (it / w) * ph / h) * pw + min(pw - 1, (it % w) * pw / w)] > 0.5f }
            cleanMask(raw, w, h, 0.02f)
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Finds the nearest clear depth plane (3-class Otsu on depth, top class) and returns it as a cleaned mask at depth
     * resolution, or null when the photo has no single object clearly in front of everything else.
     */
    private fun findNear(a: FloatArray, w: Int, h: Int): BooleanArray? {
        val n = w * h
        val bins = 64
        val hist = IntArray(bins)
        for (v in a) hist[(v * (bins - 1)).toInt().coerceIn(0, bins - 1)]++
        val cn = DoubleArray(bins + 1)
        val cm = DoubleArray(bins + 1)
        for (i in 0 until bins) { cn[i + 1] = cn[i] + hist[i]; cm[i + 1] = cm[i] + hist[i] * i.toDouble() }
        val mu = cm[bins] / n
        var best = -1.0
        var bt2 = -1
        for (t1 in 1 until bins - 1) for (t2 in t1 + 1 until bins) {
            val n0 = cn[t1]; val n1 = cn[t2] - cn[t1]; val n2 = cn[bins] - cn[t2]
            if (n0 < n * 0.01 || n1 < n * 0.01 || n2 < n * 0.01) continue
            val m0 = cm[t1] / n0; val m1 = (cm[t2] - cm[t1]) / n1; val m2 = (cm[bins] - cm[t2]) / n2
            val v = n0 * (m0 - mu) * (m0 - mu) + n1 * (m1 - mu) * (m1 - mu) + n2 * (m2 - mu) * (m2 - mu)
            if (v > best) { best = v; bt2 = t2 }
        }
        if (bt2 < 0) return null
        val thr = bt2 / (bins - 1f)
        return cleanMask(BooleanArray(n) { a[it] >= thr }, w, h, 0.012f)
    }

    /** Smooths a mask, drops small islands, and rejects masks that are too small or cover most of the photo. */
    private fun cleanMask(rawIn: BooleanArray, w: Int, h: Int, minFrac: Float): BooleanArray? {
        val n = w * h
        val f0 = rawIn.count { it }.toFloat() / n
        if (f0 < minFrac || f0 > 0.7f) return null
        val sm = DepthRefine.box(FloatArray(n) { if (rawIn[it]) 1f else 0f }, w, h, 2)
        val raw = BooleanArray(n) { sm[it] > 0.5f }
        val label = IntArray(n)
        val keep = BooleanArray(n)
        val stack = IntArray(n)
        var comp = 0
        for (s0 in 0 until n) {
            if (!raw[s0] || label[s0] != 0) continue
            comp++
            var sp = 0
            var area = 0
            stack[sp++] = s0
            label[s0] = comp
            val members = ArrayList<Int>()
            while (sp > 0) {
                val i = stack[--sp]
                area++
                members.add(i)
                val x = i % w
                val y = i / w
                if (x > 0 && raw[i - 1] && label[i - 1] == 0) { label[i - 1] = comp; stack[sp++] = i - 1 }
                if (x < w - 1 && raw[i + 1] && label[i + 1] == 0) { label[i + 1] = comp; stack[sp++] = i + 1 }
                if (y > 0 && raw[i - w] && label[i - w] == 0) { label[i - w] = comp; stack[sp++] = i - w }
                if (y < h - 1 && raw[i + w] && label[i + w] == 0) { label[i + w] = comp; stack[sp++] = i + w }
            }
            if (area >= n * 0.004f) for (i in members) keep[i] = true
        }
        val f1 = keep.count { it }.toFloat() / n
        return if (f1 >= minFrac * 0.8f && f1 <= 0.7f) keep else null
    }

    private fun sampleBilinear(a: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x0 = fx.toInt().coerceIn(0, w - 1)
        val y0 = fy.toInt().coerceIn(0, h - 1)
        val x1 = min(w - 1, x0 + 1)
        val y1 = min(h - 1, y0 + 1)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)
        val top = a[y0 * w + x0] * (1 - tx) + a[y0 * w + x1] * tx
        val bot = a[y1 * w + x0] * (1 - tx) + a[y1 * w + x1] * tx
        return top * (1 - ty) + bot * ty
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
