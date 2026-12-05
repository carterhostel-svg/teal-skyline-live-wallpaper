package com.carterhostel.skyline

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Updates the app in place from the latest GitHub release, so there is no need to uninstall and reinstall. */
object Updater {
    private const val API = "https://api.github.com/repos/carterhostel-svg/teal-skyline-live-wallpaper/releases/tags/latest"

    class Info(val url: String, val stamp: String, val mb: Int)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("update", Context.MODE_PRIVATE)

    fun versionCode(ctx: Context): Long {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    }

    fun versionName(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    /** If an install we started has since taken effect (the version number went up), remember which build it was. */
    fun promotePending(ctx: Context) {
        val p = prefs(ctx)
        val pending = p.getString("pending_stamp", null) ?: return
        if (versionCode(ctx) > p.getLong("pending_vc", Long.MAX_VALUE)) {
            p.edit().putString("installed_stamp", pending).remove("pending_stamp").remove("pending_vc").apply()
        }
    }

    fun installedStamp(ctx: Context): String = prefs(ctx).getString("installed_stamp", "") ?: ""

    /** Network call: run on a background thread. Returns null when the release has no APK. */
    fun check(): Info? {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        if (c.responseCode != 200) throw Exception("GitHub answered ${c.responseCode}")
        val j = JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
        val assets = j.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name").endsWith(".apk")) {
                return Info(a.getString("browser_download_url"), a.getString("updated_at"), (a.optLong("size") / 1_000_000L).toInt())
            }
        }
        return null
    }

    fun download(ctx: Context, info: Info, progress: (String) -> Unit): File {
        val dir = File(ctx.cacheDir, "updates").also { it.mkdirs() }
        val out = File(dir, "Skyline3D.apk")
        val tmp = File(dir, "Skyline3D.part")
        val c = URL(info.url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000
        c.readTimeout = 60000
        c.instanceFollowRedirects = true
        if (c.responseCode != 200) throw Exception("download failed (HTTP ${c.responseCode})")
        val total = c.contentLengthLong
        var done = 0L
        var lastMb = -1L
        c.inputStream.use { ins ->
            tmp.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = ins.read(buf)
                    if (r < 0) break
                    o.write(buf, 0, r)
                    done += r
                    val mb = done / 1_000_000
                    if (mb != lastMb) {
                        lastMb = mb
                        progress("Downloading the update: $mb" + (if (total > 0) " / ${total / 1_000_000}" else "") + " MB")
                    }
                }
            }
        }
        if (tmp.length() < 1_000_000) { tmp.delete(); throw Exception("download was incomplete") }
        out.delete()
        if (!tmp.renameTo(out)) throw Exception("couldn't save the update")
        return out
    }

    /** Opens Android's installer on the downloaded APK. Returns false if the user first has to allow installs from this app. */
    fun install(activity: Activity, apk: File, info: Info): Boolean {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            )
            return false
        }
        prefs(activity).edit().putString("pending_stamp", info.stamp).putLong("pending_vc", versionCode(activity)).apply()
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        activity.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return true
    }
}
