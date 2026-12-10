package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Every photo wallpaper you make is kept here, permanently, until you delete it. The wallpaper engine itself reads one
 * "active" set of files, so choosing a creation copies it into that slot before it is applied.
 */
object Creations {
    class Item(val id: String, val dir: File, val created: Long, val title: String) {
        val thumb: File get() = File(dir, "thumb.jpg")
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
        val dirs = root(ctx).listFiles { f -> f.isDirectory && File(f, "bg.jpg").exists() } ?: return emptyList()
        return dirs.map { d ->
            val info = try { File(d, "info.txt").readLines() } catch (e: Exception) { emptyList() }
            val created = info.getOrNull(0)?.toLongOrNull() ?: d.lastModified()
            Item(d.name, d, created, info.getOrNull(1) ?: "Photo")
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
        File(dir, "info.txt").writeText("$createdAt\n$title\n")
        makeThumb(dir)
        return Item(id, dir, createdAt, title)
    }

    /** Puts a library item back into the active slot so the live wallpaper and the still show it. */
    fun activate(ctx: Context, item: Item) {
        for ((dst, name) in map(ctx)) {
            val src = File(item.dir, name)
            if (src.exists()) src.copyTo(dst, overwrite = true) else dst.delete()
        }
    }

    fun delete(item: Item) { item.dir.deleteRecursively() }

    private fun makeThumb(dir: File) {
        try {
            val bg = BitmapFactory.decodeFile(File(dir, "bg.jpg").path) ?: return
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
