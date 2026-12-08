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

    /** Downloads the APK, resuming if the connection drops, then checks it is complete, readable, newer and signed by the same key. */
    fun download(ctx: Context, info: Info, progress: (String) -> Unit): File {
        val dir = File(ctx.cacheDir, "updates").also { it.mkdirs() }
        val out = File(dir, "Skyline3D.apk")
        val tmp = File(dir, "Skyline3D.part")
        tmp.delete()
        var attempt = 0
        while (true) {
            try {
                var have = if (tmp.exists()) tmp.length() else 0L
                val c = URL(info.url).openConnection() as HttpURLConnection
                c.connectTimeout = 20000
                c.readTimeout = 60000
                c.instanceFollowRedirects = true
                if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
                val code = c.responseCode
                if (code == 200 && have > 0) { tmp.delete(); have = 0 }          // the server ignored the range: start over
                if (code != 200 && code != 206) throw java.io.IOException("HTTP $code")
                val total = have + c.contentLengthLong
                var done = have
                var lastMb = -1L
                c.inputStream.use { ins ->
                    java.io.FileOutputStream(tmp, have > 0).use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val r = ins.read(buf)
                            if (r < 0) break
                            o.write(buf, 0, r)
                            done += r
                            val mb = done / 1_000_000
                            if (mb != lastMb) {
                                lastMb = mb
                                progress("Downloading the update: $mb" + (if (total > have) " / ${total / 1_000_000}" else "") + " MB")
                            }
                        }
                    }
                }
                if (c.contentLengthLong > 0 && tmp.length() != total) throw java.io.IOException("the download stopped early")
                break
            } catch (e: java.io.IOException) {
                attempt++
                if (attempt >= 5) throw Exception("the download kept failing (${e.message}). Check your connection and try again.")
                progress("Connection dropped, resuming… ($attempt)")
                Thread.sleep(1500)
            }
        }
        if (tmp.length() < 1_000_000) { tmp.delete(); throw Exception("download was incomplete") }
        out.delete()
        if (!tmp.renameTo(out)) throw Exception("couldn't save the update")
        verify(ctx, out)
        return out
    }

    /** Catches a broken or mismatched APK here, with a clear reason, instead of leaving Android to say "problem with the package". */
    private fun verify(ctx: Context, apk: File) {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES else 0
        val pi = pm.getPackageArchiveInfo(apk.path, flags)
            ?: run { apk.delete(); throw Exception("the downloaded file can't be read, so it was incomplete. Tap Update now to download it again.") }
        @Suppress("DEPRECATION")
        val newVc = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        if (newVc <= versionCode(ctx)) { apk.delete(); throw Exception("this build (${pi.versionName}) is not newer than the one installed (${versionName(ctx)}).") }
        if (Build.VERSION.SDK_INT >= 28) {
            val mine = pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
            val theirs = pi.signingInfo?.apkContentsSigners
            if (mine != null && theirs != null && mine.isNotEmpty() && theirs.isNotEmpty() && mine[0] != theirs[0]) {
                apk.delete()
                throw Exception("this build is signed with a different key than the installed app, so Android refuses to update it. Uninstall Skyline 3D once, then install the new APK.")
            }
        }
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
