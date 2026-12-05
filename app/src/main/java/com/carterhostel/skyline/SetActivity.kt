package com.carterhostel.skyline

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class SetActivity : Activity() {
    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Updater.promotePending(this)
        window.statusBarColor = Ink.bg
        window.navigationBarColor = Color.rgb(6, 12, 16)
        val d = dp
        val photo = BitmapFactory.decodeResource(
            resources, R.drawable.cliff_photo,
            BitmapFactory.Options().apply { inSampleSize = 2 }
        )
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding((20 * d).toInt(), (28 * d).toInt(), (20 * d).toInt(), (28 * d).toInt())
        }
        content.addView(label("SKYLINE 3D", 12f, Ink.accent, "sans-serif-medium").apply { letterSpacing = 0.28f })
        content.addView(label("Live wallpapers", 32f, Ink.text, "sans-serif-light"))
        content.addView(label("Tilt your phone or swipe between home screens to move the scene.", 14f, Ink.textDim, "sans-serif").apply {
            setPadding(0, (6 * d).toInt(), 0, (20 * d).toInt())
        })
        content.addView(updateBannerView())
        content.addView(card("Teal Skyline coupe", "Night skyline with the car in front", R.drawable.car_thumb, SkylineWallpaper::class.java))
        content.addView(card("Cliff house", "Real depth: near rock moves more than sky", R.drawable.cliff_thumb, CliffWallpaper::class.java))
        content.addView(card("Beach friends", "Sea and sky shift behind the people", R.drawable.beach_thumb, BeachWallpaper::class.java))
        myPhotoSection(content)
        content.addView(label("Skyline 3D build ${Updater.versionName(this)}", 12f, Ink.textDim, "sans-serif").apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        })
        content.addView(glassButton("Check for updates", false) { checkUpdate(true) }, lp(0))
        val scroll = ScrollView(this).apply {
            clipChildren = false
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Ink.bg)
            addView(BackdropView(this@SetActivity, photo), FrameLayout.LayoutParams(-1, -1))
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
        })
        checkUpdate(false)
    }

    private fun label(text: String, sp: Float, color: Int, family: String) = TextView(this).apply {
        this.text = text
        textSize = sp
        setTextColor(color)
        typeface = Typeface.create(family, Typeface.NORMAL)
    }

    private fun lp(topDp: Int, w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(w, h).apply { topMargin = (topDp * dp).toInt() }

    private fun glassButton(text: String, primary: Boolean, onClick: () -> Unit) = GlassButton(this, primary).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private fun rounded(view: View, radiusDp: Float) {
        val r = radiusDp * dp
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, r) }
        }
        view.clipToOutline = true
    }

    private fun roundedImage(res: Int, wDp: Float, hDp: Float) = ImageView(this).apply {
        setImageResource(res)
        scaleType = ImageView.ScaleType.CENTER_CROP
        layoutParams = LinearLayout.LayoutParams((wDp * dp).toInt(), (hDp * dp).toInt())
        rounded(this, 18f)
    }

    private fun card(title: String, caption: String, thumb: Int, service: Class<*>): View {
        val panel = GlassPanel(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        panel.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (16 * dp).toInt() }
        panel.addView(roundedImage(thumb, 104f, 188f))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding((14 * dp).toInt(), 0, 0, 0)
        }
        col.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        col.addView(label(title, 18f, Ink.text, "sans-serif-medium"))
        col.addView(label(caption, 12.5f, Ink.textDim, "sans-serif"))
        col.addView(glassButton("Live 3D", true) { applyWallpaper(service) }, lp(14))
        col.addView(glassButton("Static · glass cards", false) { applyStatic(service) }, lp(8))
        panel.addView(col)
        return panel
    }

    /**
     * Static mode: only the still is set (no live wallpaper), so Honor/MagicOS draws its normal rounded,
     * frosted glass cards, folders and dock over it.
     */
    private fun applyStatic(service: Class<*>) {
        Thread {
            var ok = true
            try {
                @Suppress("DEPRECATION")
                val dm = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
                val w = minOf(dm.widthPixels, dm.heightPixels)
                val h = maxOf(dm.widthPixels, dm.heightPixels)
                val bm = still(service, w, h)
                WallpaperManager.getInstance(this).setBitmap(
                    bm, null, true, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
                )
            } catch (e: Exception) {
                ok = false
            }
            runOnUiThread {
                Toast.makeText(this, if (ok) "Static wallpaper set" else "Could not set wallpaper", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /**
     * Honor/MagicOS draws its glass cards and icon trays from the system's static wallpaper image, not from the live
     * wallpaper. So the matching still is saved as the static wallpaper first, then the live wallpaper is applied on top.
     */
    private fun applyWallpaper(service: Class<*>) {
        Thread {
            try {
                @Suppress("DEPRECATION")
                val dm = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
                val w = minOf(dm.widthPixels, dm.heightPixels)
                val h = maxOf(dm.widthPixels, dm.heightPixels)
                val bm = still(service, w, h)
                WallpaperManager.getInstance(this).setBitmap(
                    bm, null, true, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
                )
            } catch (e: Exception) {
            }
            runOnUiThread {
                try {
                    startActivity(
                        Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).putExtra(
                            WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                            ComponentName(this, service)
                        )
                    )
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
                    } catch (e2: Exception) {
                        Toast.makeText(this, "Open Wallpaper settings and pick Skyline 3D", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }.start()
    }

    private fun still(service: Class<*>, w: Int, h: Int) = when (service) {
        CliffWallpaper::class.java -> StillRenderer.cliff(this, w, h)
        BeachWallpaper::class.java -> StillRenderer.beach(this, w, h)
        MyPhotoWallpaper::class.java -> StillRenderer.myPhoto(this, w, h)
        else -> StillRenderer.car(this, w, h)
    }

    // ---------- My photo: pick any photo, cut the subject out, rebuild the background, make a 3D wallpaper ----------

    private val pickCode = 4711
    private var fillMode = PhotoPipeline.FillMode.OFFLINE
    private lateinit var photoStatus: TextView
    private lateinit var photoThumb: ImageView
    private lateinit var photoSet: LinearLayout

    private fun screenSize(): Pair<Int, Int> {
        @Suppress("DEPRECATION")
        val dm = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
        return Pair(minOf(dm.widthPixels, dm.heightPixels), maxOf(dm.widthPixels, dm.heightPixels))
    }

    private fun myPhotoSection(root: LinearLayout) {
        val (sw, sh) = screenSize()
        val panel = GlassPanel(this)
        panel.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (16 * dp).toInt() }
        panel.addView(label("My photo", 22f, Ink.text, "sans-serif-medium"))
        photoStatus = label(
            "3D depth works with any photo: rooms, landscapes, objects, people. Nothing is cut out, so there are no tears. Everything runs free on your phone.",
            13f, Ink.textDim, "sans-serif"
        )
        panel.addView(photoStatus, lp(6))
        panel.addView(glassButton("Choose photo · 3D depth", true) { fillMode = PhotoPipeline.FillMode.DEPTH; pickPhoto() }, lp(16))
        panel.addView(label("Only for portraits with a clear person standing out:", 11.5f, Ink.textDim, "sans-serif"), lp(14))
        panel.addView(glassButton("People cut-out · offline fill", false) { fillMode = PhotoPipeline.FillMode.OFFLINE; pickPhoto() }, lp(6))
        panel.addView(glassButton("People cut-out · free AI fill (80 MB once)", false) { fillMode = PhotoPipeline.FillMode.MIGAN; pickPhoto() }, lp(8))
        photoThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            rounded(this, 18f)
        }
        panel.addView(photoThumb, LinearLayout.LayoutParams((150 * dp).toInt(), (150 * dp * sh / sw).toInt()).apply {
            topMargin = (18 * dp).toInt(); gravity = Gravity.CENTER_HORIZONTAL
        })
        photoSet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            visibility = View.GONE
            addView(glassButton("Set My photo · live 3D", true) { applyWallpaper(MyPhotoWallpaper::class.java) }, lp(14))
            addView(glassButton("Set My photo · static, glass cards", false) { applyStatic(MyPhotoWallpaper::class.java) }, lp(8))
        }
        panel.addView(photoSet)
        root.addView(panel)
        refreshPhotoThumb()
    }

    private fun refreshPhotoThumb() {
        if (!PhotoPipeline.exists(this)) return
        Thread {
            try {
                val (w, h) = screenSize()
                val bm = StillRenderer.myPhoto(this, 420, (420f * h / w).toInt())
                runOnUiThread {
                    photoThumb.setImageBitmap(bm)
                    photoThumb.visibility = View.VISIBLE
                    photoSet.visibility = View.VISIBLE
                }
            } catch (e: Throwable) {
            }
        }.start()
    }

    private fun pickPhoto() {
        startActivityForResult(
            Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*"; addCategory(Intent.CATEGORY_OPENABLE) },
            pickCode
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri? = data?.data
        if (requestCode == pickCode && resultCode == RESULT_OK && uri != null) makePhotoWallpaper(uri)
    }

    private fun makePhotoWallpaper(uri: Uri) {
        val (w, h) = screenSize()
        photoStatus.text = "Working…"
        Thread {
            val msg = try {
                val note = PhotoPipeline.make(this, uri, w, h, fillMode, null) { step ->
                    runOnUiThread { photoStatus.text = step }
                }
                "Done. $note Tap a Set button below."
            } catch (e: PhotoPipeline.Failure) {
                e.message ?: "Couldn't make the wallpaper."
            } catch (e: Throwable) {
                "Something went wrong: ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread { photoStatus.text = msg; refreshPhotoThumb() }
        }.start()
    }

    // ---------- In-app updates: the new APK installs over this app, no uninstall needed ----------

    private lateinit var updateBanner: GlassPanel
    private lateinit var updateText: TextView
    private var updateInfo: Updater.Info? = null

    private fun updateBannerView(): View {
        updateBanner = GlassPanel(this)
        updateBanner.visibility = View.GONE
        updateBanner.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (16 * dp).toInt() }
        updateBanner.addView(label("Update available", 18f, Ink.text, "sans-serif-medium"))
        updateText = label("", 13f, Ink.textDim, "sans-serif")
        updateBanner.addView(updateText, lp(4))
        updateBanner.addView(glassButton("Update now", true) { installUpdate() }, lp(12))
        return updateBanner
    }

    private fun checkUpdate(manual: Boolean) {
        Thread {
            try {
                val info = Updater.check()
                runOnUiThread {
                    if (info != null && info.stamp != Updater.installedStamp(this)) {
                        updateInfo = info
                        updateText.text = "A newer build is ready (${info.mb} MB). It installs over this app, so nothing is lost."
                        updateBanner.visibility = View.VISIBLE
                        if (manual) Toast.makeText(this, "Update available", Toast.LENGTH_SHORT).show()
                    } else if (manual) {
                        Toast.makeText(this, "You're up to date", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Throwable) {
                if (manual) runOnUiThread { Toast.makeText(this, "Couldn't check for updates: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun installUpdate() {
        val info = updateInfo ?: return
        Thread {
            try {
                val apk = Updater.download(this, info) { msg -> runOnUiThread { updateText.text = msg } }
                runOnUiThread {
                    if (!Updater.install(this, apk, info)) {
                        updateText.text = "Allow installs from Skyline 3D in the settings that just opened, come back and tap Update now again."
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { updateText.text = "Update failed: ${e.message}" }
            }
        }.start()
    }
}
