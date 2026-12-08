package com.carterhostel.skyline

import android.content.Context
import java.io.File

/** A tiny on-phone log of what the model code decided (download or reuse, failures), shown in Settings. */
object ModelLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "models.log")

    @Synchronized
    fun log(ctx: Context, msg: String) {
        try {
            val f = file(ctx)
            val old = if (f.exists()) f.readLines().takeLast(40) else emptyList()
            f.writeText((old + "${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}  $msg").joinToString("\n") + "\n")
        } catch (e: Exception) {
        }
    }

    fun tail(ctx: Context, n: Int): String =
        try { file(ctx).readLines().takeLast(n).joinToString("\n") } catch (e: Exception) { "" }

    fun status(ctx: Context): String {
        val sb = StringBuilder()
        sb.append(DepthNet.status(ctx)).append('\n').append(MiGan.status(ctx))
        val t = tail(ctx, 6)
        if (t.isNotEmpty()) sb.append("\n\nRecent:\n").append(t)
        return sb.toString()
    }
}
