package com.carterhostel.skyline

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * One shared downloader for the free AI models. Files go in the app's permanent storage and are reused forever.
 * An interrupted download keeps its partial file and resumes from where it stopped instead of starting again.
 */
object ModelDownload {
    fun fetch(url: String, dest: File, minBytes: Long, label: String, progress: (String) -> Unit) {
        val tmp = File(dest.parentFile, dest.name + ".part")
        var attempt = 0
        while (true) {
            try {
                once(url, tmp, label, progress)
                break
            } catch (e: IOException) {
                if (++attempt >= 4) throw Exception("download interrupted (${e.message ?: "network error"}) – it will resume next time")
                progress("Connection dropped – resuming the $label download…")
                Thread.sleep(1500)
            }
        }
        if (tmp.length() < minBytes) { tmp.delete(); throw Exception("download was incomplete") }
        dest.delete()
        if (!tmp.renameTo(dest)) throw Exception("couldn't save the model file")
    }

    private fun once(url: String, tmp: File, label: String, progress: (String) -> Unit) {
        val have = if (tmp.exists()) tmp.length() else 0L
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.instanceFollowRedirects = true
        if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
        val code = conn.responseCode
        if (code == 416) return                              // the partial file is already complete
        if (code != 200 && code != 206) throw Exception("download failed (HTTP $code)")
        val append = code == 206
        val start = if (append) have else 0L
        val len = conn.contentLengthLong
        val total = if (len > 0) start + len else -1L
        var done = start
        var lastMb = -1L
        conn.inputStream.use { ins ->
            FileOutputStream(tmp, append).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    done += r
                    val mb = done / 1_000_000
                    if (mb != lastMb) {
                        lastMb = mb
                        progress("Downloading the free $label (one time): $mb" + (if (total > 0) " / ${total / 1_000_000}" else "") + " MB")
                    }
                }
            }
        }
        if (total > 0 && done < total) throw IOException("connection closed early")
    }
}
