package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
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

    fun writeGrid(ctx: Context, cols: Int, rows: Int) { metaFile(ctx).writeText("$cols $rows") }

    fun readGrid(ctx: Context): Pair<Int, Int>? = try {
        val p = metaFile(ctx).readText().trim().split(" ")
        Pair(p[0].toInt(), p[1].toInt())
    } catch (e: Exception) { null }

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
        readGrid(ctx)?.let { writeGrid(ctx, it.first, it.second) }
    }
}
