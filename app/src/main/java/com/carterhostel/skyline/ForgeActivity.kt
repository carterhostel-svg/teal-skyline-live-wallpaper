package com.carterhostel.skyline

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Chrome Forge running inside the app (the same page and three.js code, bundled offline).
 * "Make 3D wallpaper" renders the chrome form from a grid of angles and hands each view to the app;
 * "Export PNG" saves a transparent PNG to Pictures.
 */
class ForgeActivity : Activity() {
    private lateinit var web: WebView
    private var chooser: ValueCallback<Array<Uri>>? = null
    private val chooserCode = 6001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(7, 9, 15)
        window.navigationBarColor = Color.rgb(7, 9, 15)
        web = WebView(this)
        web.setBackgroundColor(Color.rgb(7, 9, 15))
        setContentView(web)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
        }
        web.addJavascriptInterface(Bridge(), "AndroidForge")
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView?, cb: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                chooser?.onReceiveValue(null)
                chooser = cb
                return try {
                    startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE) }, chooserCode)
                    true
                } catch (e: Exception) {
                    chooser = null
                    false
                }
            }
        }
        web.loadUrl("file:///android_asset/forge/index.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == chooserCode) {
            chooser?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            chooser = null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    inner class Bridge {
        /** The wallpaper frame size: the phone's shape, small enough that 15 views fit comfortably in memory. */
        @JavascriptInterface
        fun config(): String {
            val dm = resources.displayMetrics
            val sw = minOf(dm.widthPixels, dm.heightPixels)
            val sh = maxOf(dm.widthPixels, dm.heightPixels)
            val w = 600
            val h = (w.toFloat() * sh / sw).roundToInt()
            return "{\"w\":$w,\"h\":$h}"
        }

        @JavascriptInterface
        fun begin(cols: Int, rows: Int) { MetalStore.clearFrames(this@ForgeActivity) }

        @JavascriptInterface
        fun frame(index: Int, b64: String) {
            MetalStore.frameFile(this@ForgeActivity, index).writeBytes(Base64.decode(b64, Base64.DEFAULT))
        }

        @JavascriptInterface
        fun done(cols: Int, rows: Int) {
            val ctx = this@ForgeActivity
            val box = MetalStore.cropFrames(ctx, cols, rows)
            MetalStore.writeInfo(ctx, cols, rows, box)
            val dm = resources.displayMetrics
            val sw = minOf(dm.widthPixels, dm.heightPixels)
            val sh = maxOf(dm.widthPixels, dm.heightPixels)
            MetalStore.makeBackdrop(ctx, 720, (720f * sh / sw).roundToInt(), MetalStore.style(ctx))
            runOnUiThread { setResult(RESULT_OK); finish() }
        }

        @JavascriptInterface
        fun savePng(b64: String, name: String) {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val v = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Skyline3D")
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
                    if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                } else {
                    runOnUiThread { Toast.makeText(this@ForgeActivity, "Saving PNGs needs Android 10 or newer", Toast.LENGTH_LONG).show() }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@ForgeActivity, "Couldn't save: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }
}
