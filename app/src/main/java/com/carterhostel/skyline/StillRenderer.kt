package com.carterhostel.skyline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF

/**
 * Renders the wallpaper at rest at the phone's exact screen size, using the same framing as the live engines.
 * It is saved as the system's static wallpaper, which is what Honor's glass cards, folders and dock blur - so the
 * glass lines up with the live scene instead of showing a differently cropped copy.
 */
object StillRenderer {
    private val paint = Paint().apply { isFilterBitmap = true; isAntiAlias = true }
    private fun load(ctx: Context, id: Int): Bitmap =
        BitmapFactory.decodeResource(ctx.resources, id, BitmapFactory.Options().apply { inScaled = false })

    fun cliff(ctx: Context, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val wf = w.toFloat()
        val hf = h.toFloat()
        c.drawColor(Color.rgb(159, 210, 218))
        val sky = load(ctx, R.drawable.cliff_sky)
        val photo = load(ctx, R.drawable.cliff_photo)
        val ks = maxOf(wf / sky.width, hf / sky.height) * 1.35f
        val sw = sky.width * ks
        val sh = sky.height * ks
        c.drawBitmap(sky, null, RectF((wf - sw) / 2f, (hf - sh) / 2f, (wf + sw) / 2f, (hf + sh) / 2f), paint)
        val ps = maxOf(wf / photo.width, hf / photo.height) * 1.25f
        val iw = photo.width * ps
        val ih = photo.height * ps
        c.drawBitmap(photo, null, RectF((wf - iw) / 2f, (hf - ih) / 2f, (wf + iw) / 2f, (hf + ih) / 2f), paint)
        sky.recycle(); photo.recycle()
        return out
    }

    fun beach(ctx: Context, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bg = load(ctx, R.drawable.beach_bg)
        val fg = load(ctx, R.drawable.beach_fg)
        BeachScene.draw(Canvas(out), w.toFloat(), h.toFloat(), bg, fg, 0f, 0f, paint)
        bg.recycle(); fg.recycle()
        return out
    }

    fun myPhoto(ctx: Context, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bg = BitmapFactory.decodeFile(PhotoPipeline.bgFile(ctx).path)
        if (bg != null && PhotoPipeline.depthFile(ctx).exists()) {
            val nf = PhotoPipeline.fgFile(ctx).let { if (it.exists()) BitmapFactory.decodeFile(it.path) else null }
            DepthScene.drawPlain(Canvas(out), w.toFloat(), h.toFloat(), bg, paint, nf)
            bg.recycle(); nf?.recycle()
            return out
        }
        val fg = BitmapFactory.decodeFile(PhotoPipeline.fgFile(ctx).path)
        if (bg == null || fg == null) { Canvas(out).drawColor(Color.rgb(20, 28, 32)); return out }
        PhotoScene.draw(Canvas(out), w.toFloat(), h.toFloat(), bg, fg, 0f, 0f, paint)
        bg.recycle(); fg.recycle()
        return out
    }

    fun metal(ctx: Context, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val grid = MetalStore.readGrid(ctx)
        val bg = BitmapFactory.decodeFile(MetalStore.bgFile(ctx).path)
        if (grid == null || bg == null) { Canvas(out).drawColor(Color.rgb(8, 16, 22)); return out }
        val mid = (grid.second / 2) * grid.first + grid.first / 2
        val fr = BitmapFactory.decodeFile(MetalStore.frameFile(ctx, mid).path)
        MetalScene.draw(Canvas(out), w.toFloat(), h.toFloat(), bg, arrayOf(fr), 1, 1, 0f, 0f, paint)
        bg.recycle(); fr?.recycle()
        return out
    }

    fun car(ctx: Context, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val wf = w.toFloat()
        val hf = h.toFloat()
        val bg = load(ctx, R.drawable.bg)
        val sil = load(ctx, R.drawable.sil)
        val face = load(ctx, R.drawable.face)
        c.drawColor(Color.rgb(252, 255, 255))
        val bs = maxOf(wf / bg.width, hf / bg.height)
        val bw = bg.width * bs
        val bh = bg.height * bs
        val bgDst = RectF((wf - bw) / 2f, (hf - bh) / 2f, (wf + bw) / 2f, (hf + bh) / 2f)
        layer(c, bg, bgDst, wf / 2f, hf / 2f, -0.07f, 1.10f)
        val cs = wf * 0.88f / face.width
        val cw = face.width * cs
        val ch = face.height * cs
        val cy = hf * 0.53f
        val carDst = RectF((wf - cw) / 2f, cy - ch / 2f, (wf + cw) / 2f, cy + ch / 2f)
        val px = wf / 2f
        val py = cy + ch * 0.25f
        for (i in 16 downTo 1) layer(c, sil, carDst, px, py, -0.01625f * i, 1f)
        layer(c, face, carDst, px, py, 0f, 1f)
        bg.recycle(); sil.recycle(); face.recycle()
        return out
    }

    private fun layer(c: Canvas, b: Bitmap, dst: RectF, px: Float, py: Float, zn: Float, extra: Float) {
        val k = 2.4f / (2.4f - zn) * extra
        c.save()
        c.translate(px, py)
        c.scale(k, k)
        c.translate(-px, -py)
        c.drawBitmap(b, null, dst, paint)
        c.restore()
    }
}
