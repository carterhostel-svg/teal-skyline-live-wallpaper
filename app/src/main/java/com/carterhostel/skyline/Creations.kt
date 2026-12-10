package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.graphics.Matrix
import android.net.Uri
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Every photo wallpaper you make is kept here, permanently, until you delete it. The wallpaper engine itself reads one
 * "active" set of files, so choosing a creation copies it into that slot before it is applied.
 */
object Creations {
    /** [status]: "ready" (finished wallpaper), "working" (being made right now) or "failed" (the picture is kept, it just needs a retry). */
    class Item(val id: String, val dir: File, val created: Long, val title: String, val status: String = "ready", val message: String = "") {
        val thumb: File get() = File(dir, "thumb.jpg")
        val source: File get() = File(dir, "source.jpg")
        val ready: Boolean get() = status == "ready"
    }

    private fun root(ctx: Context) = File(ctx.filesDir, "creations").also { it.mkdirs() }

    // active-slot file  ->  name inside a creation folder
    private fun map(ctx: Context): List<Pair<File, String>> = listOf(
        PhotoPipeline.bgFile(ctx) to "bg.jpg",
        PhotoPipeline.fgFile(ctx) to "fg.png",
        PhotoPipeline.depthFile(ctx) to "depth.png",
        PhotoPipeline.metaFile(ctx) to "meta.txt",
        PhotoPipeline.backFile(ctx) to "back.jpg",
        PhotoPipeline.farFile(ctx) to "far.png"
    )

    fun list(ctx: Context): List<Item> {
        val dirs = root(ctx).listFiles { f -> f.isDirectory && (File(f, "bg.jpg").exists() || File(f, "source.jpg").exists()) } ?: return emptyList()
        return dirs.map { d ->
            val info = try { File(d, "info.txt").readLines() } catch (e: Exception) { emptyList() }
            val created = info.getOrNull(0)?.toLongOrNull() ?: d.lastModified()
            var status = info.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "ready"
            var msg = info.getOrNull(3) ?: ""
            if (status == "ready" && !File(d, "bg.jpg").exists()) status = "failed"
            // "working" for more than 20 minutes means the app was closed mid-way: offer a retry instead of waiting forever
            if (status == "working" && System.currentTimeMillis() - created > 20 * 60_000L) { status = "failed"; msg = "It was interrupted." }
            Item(d.name, d, created, info.getOrNull(1) ?: "Photo", status, msg)
        }.sortedByDescending { it.created }
    }

    /** Saves whatever is in the active slot as a new library item. Returns null if there is nothing to save. */
    fun archiveCurrent(ctx: Context, createdAt: Long = System.currentTimeMillis()): Item? {
        if (!PhotoPipeline.exists(ctx)) return null
        val id = createdAt.toString()
        val dir = File(root(ctx), id)
        dir.mkdirs()
        for ((src, name) in map(ctx)) if (src.exists()) src.copyTo(File(dir, name), overwrite = true)
        val title = "Photo · " + SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(createdAt))
        writeInfo(dir, createdAt, title, "ready")
        makeThumb(dir)
        return Item(id, dir, createdAt, title)
    }

    private fun writeInfo(dir: File, created: Long, title: String, status: String, msg: String = "") {
        File(dir, "info.txt").writeText("$created\n$title\n$status\n${msg.replace('\n', ' ')}\n")
    }

    /**
     * Called the moment a photo is picked: the picture itself is copied into the library first, so it can never be lost
     * if making the 3D version fails, the app is closed, or the phone runs out of memory.
     */
    fun begin(ctx: Context, uri: Uri): Item {
        val createdAt = System.currentTimeMillis()
        val dir = File(root(ctx), createdAt.toString()).also { it.mkdirs() }
        val title = "Photo · " + SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(createdAt))
        try { saveSource(ctx, uri, File(dir, "source.jpg")) } catch (e: Throwable) { }
        writeInfo(dir, createdAt, title, "working")
        makeThumb(dir)
        return Item(createdAt.toString(), dir, createdAt, title, "working")
    }

    /** Marks an existing library item as being made again. */
    fun retryStart(item: Item): Item {
        try { writeInfo(item.dir, System.currentTimeMillis(), item.title, "working") } catch (e: Throwable) { }
        return Item(item.id, item.dir, System.currentTimeMillis(), item.title, "working")
    }

    /** Copies the finished wallpaper out of the active slot into this library item. */
    fun finish(ctx: Context, item: Item): Item {
        for ((src, name) in map(ctx)) {
            val dst = File(item.dir, name)
            if (src.exists()) src.copyTo(dst, overwrite = true) else dst.delete()
        }
        writeInfo(item.dir, item.created, item.title, "ready")
        makeThumb(item.dir)
        return Item(item.id, item.dir, item.created, item.title, "ready")
    }

    fun fail(item: Item, msg: String): Item {
        try { writeInfo(item.dir, item.created, item.title, "failed", msg) } catch (e: Throwable) { }
        makeThumb(item.dir)
        return Item(item.id, item.dir, item.created, item.title, "failed", msg)
    }

    /** Upright, downscaled copy of the picked picture (no EXIF needed afterwards). */
    private fun saveSource(ctx: Context, uri: Uri, out: File) {
        val cr = ctx.contentResolver
        val orient = try {
            cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (e: Exception) { null } ?: ExifInterface.ORIENTATION_NORMAL
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, b) }
        var sample = 1
        while (maxOf(b.outWidth, b.outHeight) / (sample * 2) >= 2400) sample *= 2
        var bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return
        val m = Matrix()
        when (orient) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bmp.recycle()
    }

    /** Puts a library item back into the active slot so the live wallpaper and the still show it. */
    fun activate(ctx: Context, item: Item) {
        if (!item.ready) return
        for ((dst, name) in map(ctx)) {
            val src = File(item.dir, name)
            if (src.exists()) src.copyTo(dst, overwrite = true) else dst.delete()
        }
    }

    fun delete(item: Item) { item.dir.deleteRecursively() }

    private fun makeThumb(dir: File) {
        try {
            val bgF = File(dir, "bg.jpg").takeIf { it.exists() } ?: File(dir, "source.jpg")
            val bg = BitmapFactory.decodeFile(bgF.path) ?: return
            val w = 360
            val h = (w.toFloat() * bg.height / bg.width).toInt()
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val p = Paint().apply { isFilterBitmap = true }
            c.drawColor(Color.BLACK)
            val dst = RectF(0f, 0f, w.toFloat(), h.toFloat())
            c.drawBitmap(bg, null, dst, p)
            val fgFile = File(dir, "fg.png")
            if (fgFile.exists()) BitmapFactory.decodeFile(fgFile.path)?.let { c.drawBitmap(it, null, dst, p); it.recycle() }
            File(dir, "thumb.jpg").outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 86, it) }
            bg.recycle()
        } catch (e: Throwable) {
        }
    }
}
