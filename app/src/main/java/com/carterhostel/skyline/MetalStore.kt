package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import java.io.File
import kotlin.math.hypot

/** Files for the Metal wallpaper: a backdrop plus a grid of chrome renders from different angles (made by Chrome Forge). */
object MetalStore {
    class Style(val name: String, val top: Int, val bottom: Int, val glow: Int)

    val STYLES = listOf(
        Style("Midnight", Color.rgb(16, 22, 48), Color.rgb(4, 6, 14), Color.rgb(70, 96, 255)),
        Style("Aurora", Color.rgb(8, 44, 52), Color.rgb(2, 14, 18), Color.rgb(40, 215, 196)),
        Style("Ember", Color.rgb(54, 18, 12), Color.rgb(10, 4, 3), Color.rgb(255, 122, 61)),
        Style("Graphite", Color.rgb(36, 40, 48), Color.rgb(8, 9, 11), Color.rgb(154, 166, 184)),
        Style("Ice", Color.rgb(226, 236, 248), Color.rgb(150, 176, 210), Color.rgb(255, 255, 255)),
        Style("Violet", Color.rgb(44, 22, 88), Color.rgb(8, 4, 18), Color.rgb(155, 107, 255))
    )

    private fun dir(ctx: Context) = File(ctx.filesDir, "metal").also { it.mkdirs() }
    fun metaFile(ctx: Context) = File(dir(ctx), "grid.txt")
    fun bgFile(ctx: Context) = File(dir(ctx), "bg.jpg")
    fun frameFile(ctx: Context, i: Int) = File(dir(ctx), "f$i.png")
    fun exists(ctx: Context) = metaFile(ctx).exists() && bgFile(ctx).exists()

    fun clearFrames(ctx: Context) {
        dir(ctx).listFiles()?.filter { it.name.startsWith("f") && it.name.endsWith(".png") }?.forEach { it.delete() }
        metaFile(ctx).delete()
    }

    /** cols x rows views; box = where the (cropped) views sit inside the full screen frame, as 0..1 fractions. */
    class Info(val cols: Int, val rows: Int, val box: FloatArray)

    private val FULL = floatArrayOf(0f, 0f, 1f, 1f)

    fun writeInfo(ctx: Context, cols: Int, rows: Int, box: FloatArray) {
        metaFile(ctx).writeText("$cols $rows ${box[0]} ${box[1]} ${box[2]} ${box[3]}")
    }

    fun readInfo(ctx: Context): Info? = try {
        val p = metaFile(ctx).readText().trim().split(" ")
        val box = if (p.size >= 6) floatArrayOf(p[2].toFloat(), p[3].toFloat(), p[4].toFloat(), p[5].toFloat()) else FULL
        Info(p[0].toInt(), p[1].toInt(), box)
    } catch (e: Exception) { null }

    fun readGrid(ctx: Context): Pair<Int, Int>? = readInfo(ctx)?.let { Pair(it.cols, it.rows) }

    fun writeGrid(ctx: Context, cols: Int, rows: Int) { writeInfo(ctx, cols, rows, readInfo(ctx)?.box ?: FULL) }

    /**
     * The chrome only fills part of each screen-sized view, so every view is cropped to the box that contains the form in
     * ANY view. That keeps memory small enough to hold many views, which is what makes the turning smooth.
     */
    fun cropFrames(ctx: Context, cols: Int, rows: Int): FloatArray {
        val n = cols * rows
        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = -1; var maxY = -1
        var fw = 0; var fh = 0
        for (i in 0 until n) {
            val bmp = BitmapFactory.decodeFile(frameFile(ctx, i).path) ?: continue
            fw = bmp.width; fh = bmp.height
            val px = IntArray(fw * fh)
            bmp.getPixels(px, 0, fw, 0, 0, fw, fh)
            for (y in 0 until fh) {
                val row = y * fw
                for (x in 0 until fw) {
                    if ((px[row + x] ushr 24) > 6) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            bmp.recycle()
        }
        if (maxX < 0 || fw == 0) return FULL
        val m = 6
        val x0 = (minX - m).coerceAtLeast(0)
        val y0 = (minY - m).coerceAtLeast(0)
        val x1 = (maxX + 1 + m).coerceAtMost(fw)
        val y1 = (maxY + 1 + m).coerceAtMost(fh)
        for (i in 0 until n) {
            val bmp = BitmapFactory.decodeFile(frameFile(ctx, i).path) ?: continue
            val crop = Bitmap.createBitmap(bmp, x0, y0, x1 - x0, y1 - y0)
            frameFile(ctx, i).outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (crop !== bmp) crop.recycle()
            bmp.recycle()
        }
        return floatArrayOf(x0.toFloat() / fw, y0.toFloat() / fh, x1.toFloat() / fw, y1.toFloat() / fh)
    }

    fun style(ctx: Context): Int = ctx.getSharedPreferences("metal", Context.MODE_PRIVATE).getInt("style", 0).coerceIn(0, STYLES.size - 1)
    fun setStyle(ctx: Context, i: Int) { ctx.getSharedPreferences("metal", Context.MODE_PRIVATE).edit().putInt("style", i).apply() }

    private fun alpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    /** A soft studio backdrop: vertical gradient, a glow behind the form, and a gentle vignette. Touches the grid file so the live wallpaper reloads. */
    fun makeBackdrop(ctx: Context, w: Int, h: Int, styleIndex: Int) {
        val st = STYLES[styleIndex.coerceIn(0, STYLES.size - 1)]
        val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bm)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), st.top, st.bottom, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = RadialGradient(w * 0.5f, h * 0.5f, w * 0.95f, intArrayOf(alpha(st.glow, 120), alpha(st.glow, 0)), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = RadialGradient(
            w / 2f, h / 2f, hypot(w.toFloat(), h.toFloat()) / 2f,
            intArrayOf(Color.argb(0, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(if (styleIndex == 4) 60 else 120, 0, 0, 0)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        bgFile(ctx).outputStream().use { bm.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bm.recycle()
        readInfo(ctx)?.let { writeInfo(ctx, it.cols, it.rows, it.box) }   // rewrite so the live wallpaper reloads
    }
}
