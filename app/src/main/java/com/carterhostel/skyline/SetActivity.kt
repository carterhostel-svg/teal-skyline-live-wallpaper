package com.carterhostel.skyline

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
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
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * The app shell: a Lumen glass backdrop behind four pages (Home, Studio, Library, Settings) with a glass tab bar,
 * and a detail screen for each wallpaper. Same flow as typical wallpaper apps: Discover -> Preview -> Personalize -> Set.
 */
class SetActivity : Activity() {
    private class Wp(
        val id: String, val title: String, val caption: String, val tag: String, val thumb: Int, val service: Class<*>,
        val item: Creations.Item? = null
    )

    private val catalog = listOf(
        Wp("coupe", "Teal Skyline coupe", "Night skyline with the car in front", "Layered 3D", R.drawable.car_thumb, SkylineWallpaper::class.java),
        Wp("cliff", "Cliff house", "Real depth: near rock moves more than sky", "Depth 3D", R.drawable.cliff_thumb, CliffWallpaper::class.java),
        Wp("beach", "Beach friends", "Sea and sky shift behind the people", "Layered 3D", R.drawable.beach_thumb, BeachWallpaper::class.java)
    )
    private val myPhotoWp = Wp("myphoto", "My photo", "Made from your own picture", "Your photo", 0, MyPhotoWallpaper::class.java)
    private val metalWp = Wp("metal", "Metal 3D", "A chrome form that turns as you tilt", "Metal 3D", 0, MetalWallpaper::class.java)

    private val dp get() = resources.displayMetrics.density
    private lateinit var lumen: LumenView
    private lateinit var host: FrameLayout
    private lateinit var detailHost: FrameLayout
    private lateinit var nav: GlassPanel
    private lateinit var homePhoto: Bitmap
    private val tabViews = arrayOfNulls<LinearLayout>(4)
    private val pages = arrayOfNulls<View>(4)
    private var tab = 0
    private var detailOpen = false

    // ---- guards: nothing the app starts may fire twice, queue up, or pop up after the person has moved on ----
    private var resumedNow = false
    private var launchToken = 0                       // bumped when a newer request starts or the app leaves the screen
    private var lastTap = 0L
    private val busyAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Marks a job as running. A job that hangs or crashes can never block its buttons for more than 3 minutes. */
    private fun begin(key: String): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        val t = busyAt[key]
        if (t != null && now - t < 180_000L) return false
        busyAt[key] = now
        return true
    }
    private fun end(key: String) { busyAt.remove(key) }

    /** Ignores a second tap that lands within a moment of the first (double taps used to start everything twice). */
    private fun tapOk(): Boolean = true   // kept for older call sites; each button now has its own short guard (see guarded)

    /** Each button ignores only its own accidental double-tap (0.45 s), so tapping different buttons quickly always works. */
    private fun guarded(action: () -> Unit): View.OnClickListener {
        var last = 0L
        return View.OnClickListener {
            val n = android.os.SystemClock.uptimeMillis()
            if (n - last >= 450) { last = n; action() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Updater.promotePending(this)
        window.statusBarColor = Ink.bg
        window.navigationBarColor = Color.rgb(6, 12, 16)
        homePhoto = run {
            val cut = BitmapFactory.decodeResource(resources, R.drawable.cliff_photo, BitmapFactory.Options().apply { inSampleSize = 2 })
            val sky = BitmapFactory.decodeResource(resources, R.drawable.cliff_sky)
            val out = Bitmap.createBitmap(cut.width, cut.height, Bitmap.Config.ARGB_8888)
            val cv = android.graphics.Canvas(out)
            val k = maxOf(cut.width / sky.width.toFloat(), cut.height / sky.height.toFloat())
            val sw = sky.width * k
            val sh = sky.height * k
            cv.drawBitmap(sky, null, android.graphics.RectF((cut.width - sw) / 2f, (cut.height - sh) / 2f, (cut.width + sw) / 2f, (cut.height + sh) / 2f), null)
            cv.drawBitmap(cut, 0f, 0f, null)
            cut.recycle(); sky.recycle()
            out
        }
        lumen = LumenView(this).also { it.setBackdropPhoto(homePhoto) }
        host = FrameLayout(this)
        detailHost = FrameLayout(this).apply { visibility = View.GONE }
        nav = buildNav()
        val root = FrameLayout(this)
        root.setBackgroundColor(Ink.bg)
        root.addView(lumen, FrameLayout.LayoutParams(-1, -1))
        root.addView(host, FrameLayout.LayoutParams(-1, -1).apply { bottomMargin = (92 * dp).toInt() })
        root.addView(nav, FrameLayout.LayoutParams(-1, (66 * dp).toInt()).apply {
            gravity = Gravity.BOTTOM
            leftMargin = (18 * dp).toInt(); rightMargin = (18 * dp).toInt(); bottomMargin = (14 * dp).toInt()
        })
        root.addView(detailHost, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        select(0)
        checkUpdate(false)
    }

    override fun onResume() { super.onResume(); resumedNow = true; lumen.onResume() }
    override fun onPause() { resumedNow = false; lumen.onPause(); super.onPause() }
    override fun onStop() { launchToken++; super.onStop() }   // anything still waiting to open a screen is cancelled

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            detailOpen -> closeDetail()
            tab != 0 -> select(0)
            else -> super.onBackPressed()
        }
    }

    // ---------- small view helpers ----------

    private fun label(text: String, sp: Float, color: Int, family: String) = TextView(this).apply {
        this.text = text
        textSize = sp
        setTextColor(color)
        typeface = Typeface.create(family, Typeface.NORMAL)
        setShadowLayer(5f * dp, 0f, 1f * dp, Color.argb(150, 0, 0, 0))   // keeps text readable on clear glass, like the web demo
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }

    private fun lp(topDp: Int, w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(w, h).apply { topMargin = (topDp * dp).toInt() }

    private fun glassButton(text: String, primary: Boolean, onClick: () -> Unit) = GlassButton(this, primary).apply {
        this.text = text
        setOnClickListener(guarded { onClick() })
    }

    private fun rounded(view: View, radiusDp: Float) {
        val r = radiusDp * dp
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, r) }
        }
        view.clipToOutline = true
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    private fun screenSize(): Pair<Int, Int> {
        @Suppress("DEPRECATION")
        val dm = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
        return Pair(minOf(dm.widthPixels, dm.heightPixels), maxOf(dm.widthPixels, dm.heightPixels))
    }

    private fun thumbBitmap(wp: Wp): Bitmap {
        if (wp.thumb != 0) return BitmapFactory.decodeResource(resources, wp.thumb)
        wp.item?.let { it ->
            if (it.thumb.exists()) BitmapFactory.decodeFile(it.thumb.path)?.let { b -> return b }
        }
        val (w, h) = screenSize()
        return if (wp.id == "metal") StillRenderer.metal(this, 540, (540f * h / w).toInt()) else StillRenderer.myPhoto(this, 540, (540f * h / w).toInt())
    }

    private fun thumbView(wp: Wp, wDp: Float, hDp: Float, radius: Float = 20f) = ImageView(this).apply {
        setImageBitmap(thumbBitmap(wp))
        scaleType = ImageView.ScaleType.CENTER_CROP
        layoutParams = LinearLayout.LayoutParams((wDp * dp).toInt(), (hDp * dp).toInt())
        rounded(this, radius)
    }

    private fun titleBlock(kicker: String, title: String, sub: String): View = column().apply {
        addView(label(kicker, 12f, Ink.accent, "sans-serif-medium").apply { letterSpacing = 0.28f })
        addView(label(title, 36f, Ink.text, "sans-serif-black").apply { letterSpacing = -0.03f; setLineSpacing(0f, 0.95f) }, lp(4))
        addView(label(sub, 14.5f, Ink.textDim, "sans-serif"), lp(8))
    }

    private fun sectionLabel(text: String) = label(text.uppercase(), 12f, Ink.sand, "sans-serif-medium").apply {
        letterSpacing = 0.2f
        setPadding((2 * dp).toInt(), (26 * dp).toInt(), 0, (12 * dp).toInt())
    }

    private fun scrollPage(content: LinearLayout): View {
        content.setPadding((20 * dp).toInt(), (26 * dp).toInt(), (20 * dp).toInt(), (120 * dp).toInt())
        return ScrollView(this).apply {
            addView(content, ViewGroup.LayoutParams(-1, -2))
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
        }
    }

    // ---------- navigation ----------

    private fun buildNav(): GlassPanel = GlassPanel(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
        val items = listOf("Home" to R.drawable.ic_home, "Studio" to R.drawable.ic_studio, "Library" to R.drawable.ic_heart, "Settings" to R.drawable.ic_settings)
        for ((i, it) in items.withIndex()) {
            val item = LinearLayout(this@SetActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, -1, 1f)
                isClickable = true
                addView(ImageView(this@SetActivity).apply {
                    setImageResource(it.second)
                    layoutParams = LinearLayout.LayoutParams((24 * dp).toInt(), (24 * dp).toInt())
                })
                addView(label(it.first, 11f, Ink.textDim, "sans-serif-medium"), lp(2))
                setOnClickListener { select(i) }
            }
            tabViews[i] = item
            addView(item)
        }
    }

    private fun select(i: Int) {
        tab = i
        for (k in 0..3) {
            val p = pages[k] ?: if (k == i) buildPage(k).also { pg -> pages[k] = pg; host.addView(pg, FrameLayout.LayoutParams(-1, -1)) } else null
            if (p != null) {
                if (k == i) {
                    if (p.visibility != View.VISIBLE) { p.alpha = 0f; p.visibility = View.VISIBLE; p.animate().alpha(1f).setDuration(200).start() }
                } else p.visibility = View.GONE
            }
            val t = tabViews[k] ?: continue
            val on = k == i
            (t.getChildAt(0) as ImageView).setColorFilter(if (on) Ink.accent else Ink.textDim)
            (t.getChildAt(1) as TextView).setTextColor(if (on) Ink.accent else Ink.textDim)
        }
    }

    /** Throws away the built pages so they pick up new data (a new photo wallpaper, a favourite, an update). */
    private fun rebuildPages() {
        for (k in 0..3) { pages[k]?.let { host.removeView(it) }; pages[k] = null }
        select(tab)
    }

    private fun buildPage(i: Int): View = when (i) {
        0 -> homePage()
        1 -> studioPage()
        2 -> libraryPage()
        else -> settingsPage()
    }

    // ---------- Home ----------

    /** Every photo wallpaper ever made, newest first. A photo made before the library existed is adopted on first look. */
    private fun creationWps(): List<Wp> {
        var items = Creations.list(this)
        if (items.none { it.ready } && PhotoPipeline.exists(this)) {
            Creations.archiveCurrent(this, PhotoPipeline.bgFile(this).lastModified())
            items = Creations.list(this)
        }
        return items.map {
            val cap = when (it.status) {
                "working" -> "Still being made…"
                "failed" -> "Your picture is saved - tap to try again"
                else -> "Made from your own picture"
            }
            Wp("creation:${it.id}", it.title, cap, "Your photo", 0, MyPhotoWallpaper::class.java, it)
        }
    }

    private fun allWallpapers(): List<Wp> {
        val l = ArrayList(catalog)
        if (MetalStore.exists(this)) l.add(metalWp)
        l.addAll(creationWps())
        return l
    }

    private fun wpCard(wp: Wp, wDp: Int): View = GlassPanel(this).apply {
        layoutParams = LinearLayout.LayoutParams((wDp * dp).toInt(), -2).apply { rightMargin = (14 * dp).toInt() }
        isClickable = true
        setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt())
        addView(thumbView(wp, (wDp - 24).toFloat(), (wDp - 24) * 1.7f, 22f))
        addView(label(wp.tag.uppercase(), 10.5f, Ink.accent, "sans-serif-medium").apply { letterSpacing = 0.16f }, lp(12))
        addView(label(wp.title, 17f, Ink.text, "sans-serif-medium"), lp(2))
        addView(label(wp.caption, 12.5f, Ink.textDim, "sans-serif"), lp(2))
        setOnClickListener(guarded { openDetail(wp) })
    }

    private fun homePage(): View {
        val c = column()
        c.addView(titleBlock("SKYLINE 3D", "Wallpapers that move.", "Tilt your phone and the whole scene follows. Pick one, preview it, make it yours."))
        updateInfo?.let { info ->
            c.addView(GlassPanel(this).apply {
                addView(label("Update available", 17f, Ink.text, "sans-serif-medium"))
                val t = label("A newer build is ready (${info.mb} MB). It installs over this app, so nothing is lost.", 13f, Ink.textDim, "sans-serif")
                updateLabels.add(t)
                addView(t, lp(4))
                addView(glassButton("Update now", true) { installUpdate() }, lp(12))
            }, lp(22))
        }
        c.addView(sectionLabel("Featured"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
        for (wp in allWallpapers()) row.addView(wpCard(wp, 214))
        c.addView(HorizontalScrollView(this).apply {
            addView(row)
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
            clipToPadding = false
        })
        c.addView(sectionLabel("Make your own"))
        c.addView(GlassPanel(this).apply {
            addView(label("3D from your photo", 19f, Ink.text, "sans-serif-medium"))
            addView(label("Any picture becomes a moving 3D scene. It runs free, on your phone.", 13f, Ink.textDim, "sans-serif"), lp(4))
            addView(glassButton("Open Studio", true) { select(1) }, lp(14))
        })
        return scrollPage(c)
    }

    // ---------- Library ----------

    private fun favs(): MutableSet<String> = getSharedPreferences("lib", MODE_PRIVATE).getStringSet("fav", emptySet())!!.toMutableSet()

    private fun toggleFav(id: String): Boolean {
        val f = favs()
        val on = if (f.contains(id)) { f.remove(id); false } else { f.add(id); true }
        getSharedPreferences("lib", MODE_PRIVATE).edit().putStringSet("fav", f).apply()
        return on
    }

    private fun rowCard(wp: Wp): View = GlassPanel(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (12 * dp).toInt() }
        addView(thumbView(wp, 64f, 112f, 16f))
        addView(column().apply {
            setPadding((14 * dp).toInt(), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(label(wp.tag.uppercase(), 10.5f, Ink.accent, "sans-serif-medium").apply { letterSpacing = 0.16f })
            addView(label(wp.title, 17f, Ink.text, "sans-serif-medium"), lp(2))
            addView(label(wp.caption, 12.5f, Ink.textDim, "sans-serif"), lp(2))
        })
        setOnClickListener(guarded { openDetail(wp) })
    }

    private fun libraryPage(): View {
        val c = column()
        c.addView(titleBlock("LIBRARY", "Yours.", "Every wallpaper you save, and every photo you make, stays here until you delete it."))
        val saved = allWallpapers().filter { favs().contains(it.id) }
        c.addView(sectionLabel("Saved"))
        if (saved.isEmpty()) {
            c.addView(GlassPanel(this).apply {
                addView(label("Nothing saved yet", 17f, Ink.text, "sans-serif-medium"))
                addView(label("Open any wallpaper and tap Save to keep it here.", 13f, Ink.textDim, "sans-serif"), lp(4))
            })
        } else for (wp in saved) c.addView(rowCard(wp))
        c.addView(sectionLabel("Made by you"))
        val mine = creationWps()
        if (mine.isNotEmpty()) for (wp in mine) c.addView(rowCard(wp))
        else c.addView(GlassPanel(this).apply {
            addView(label("No creations yet", 17f, Ink.text, "sans-serif-medium"))
            addView(label("Make a 3D wallpaper from your own photo in Studio.", 13f, Ink.textDim, "sans-serif"), lp(4))
            addView(glassButton("Open Studio", false) { select(1) }, lp(12))
        })
        return scrollPage(c)
    }

    // ---------- Detail ----------

    private fun openDetail(wp: Wp) {
        detailOpen = true
        val c = column().apply { setPadding((20 * dp).toInt(), (18 * dp).toInt(), (20 * dp).toInt(), (28 * dp).toInt()) }
        val saved = favs().contains(wp.id)
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; gravity = Gravity.CENTER_VERTICAL }
        top.addView(glassButton("‹  Back", false) { closeDetail() }, LinearLayout.LayoutParams(-2, -2))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val saveBtn = GlassButton(this, false)
        saveBtn.text = if (saved) "♥  Saved" else "♡  Save"
        saveBtn.setOnClickListener { val on = toggleFav(wp.id); saveBtn.text = if (on) "♥  Saved" else "♡  Save" }
        top.addView(saveBtn, LinearLayout.LayoutParams(-2, -2))
        c.addView(top)
        val (sw, sh) = screenSize()
        val pw = 230f
        val preview = thumbView(wp, pw, pw * sh / sw, 28f)
        (preview.layoutParams as LinearLayout.LayoutParams).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = (20 * dp).toInt() }
        c.addView(preview)
        c.addView(label(wp.tag.uppercase(), 11f, Ink.accent, "sans-serif-medium").apply { letterSpacing = 0.2f; gravity = Gravity.CENTER }, lp(20))
        c.addView(label(wp.title, 28f, Ink.text, "sans-serif-black").apply { letterSpacing = -0.02f; gravity = Gravity.CENTER }, lp(4))
        c.addView(label(wp.caption, 14f, Ink.textDim, "sans-serif").apply { gravity = Gravity.CENTER }, lp(6))
        val unfinished = wp.item?.let { !it.ready } == true
        if (unfinished) {
            val u = wp.item!!
            c.addView(label(
                if (u.status == "working") "This photo is still being made. Your picture is already saved here."
                else "Making the 3D version didn't finish" + (if (u.message.isNotBlank()) " (${u.message})" else "") + ". Your picture is safe - try again, or delete it.",
                13f, Ink.textDim, "sans-serif"
            ).apply { gravity = Gravity.CENTER }, lp(20))
            if (u.status == "failed" && u.source.exists()) c.addView(glassButton("Try again · 3D depth", true) {
                closeDetail()
                fillMode = PhotoPipeline.FillMode.DEPTH
                makePhotoWallpaper(Uri.fromFile(u.source), u)
            }, lp(18))
        } else {
            c.addView(glassButton("Set live 3D", true) { applyWallpaper(wp) }, lp(24))
            c.addView(glassButton("Set static · glass cards", false) { applyStatic(wp) }, lp(10))
            c.addView(label("Live 3D follows your tilt. Static keeps your launcher's frosted cards.", 12f, Ink.textDim, "sans-serif").apply { gravity = Gravity.CENTER }, lp(12))
        }
        wp.item?.let { item ->
            var armed = false
            val del = GlassButton(this, false)
            del.text = "Delete from library"
            del.setOnClickListener {
                if (!armed) {
                    armed = true
                    del.text = "Tap again to delete for good"
                    del.postDelayed({ armed = false; del.text = "Delete from library" }, 3500)
                } else {
                    Creations.delete(item)
                    val f = favs(); f.remove(wp.id)
                    getSharedPreferences("lib", MODE_PRIVATE).edit().putStringSet("fav", f).apply()
                    closeDetail()
                    rebuildPages()
                }
            }
            c.addView(del, lp(22))
        }
        detailHost.removeAllViews()
        detailHost.addView(ScrollView(this).apply {
            addView(c, ViewGroup.LayoutParams(-1, -2))
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
        }, FrameLayout.LayoutParams(-1, -1))
        host.visibility = View.INVISIBLE
        nav.visibility = View.GONE
        detailHost.alpha = 0f
        detailHost.visibility = View.VISIBLE
        detailHost.animate().alpha(1f).setDuration(220).start()
        lumen.setBackdropPhoto(thumbBitmap(wp))
    }

    private fun closeDetail() {
        detailOpen = false
        detailHost.visibility = View.GONE
        detailHost.removeAllViews()
        host.visibility = View.VISIBLE
        nav.visibility = View.VISIBLE
        lumen.setBackdropPhoto(homePhoto)
        if (tab == 2) rebuildPages()
    }

    // ---------- Studio: pick any photo, turn it into a 3D wallpaper ----------

    private val pickCode = 4711
    private var fillMode = PhotoPipeline.FillMode.DEPTH
    private var photoStatus: TextView? = null

    private fun studioPage(): View {
        val c = column()
        c.addView(titleBlock("STUDIO", "Make it 3D.", "Turn any picture into a wallpaper with real depth. Everything runs free on your phone."))
        c.addView(sectionLabel("From your photo"))
        c.addView(GlassPanel(this).apply {
            addView(label("3D depth", 20f, Ink.text, "sans-serif-medium"))
            val st = label(
                "Works with any photo: rooms, landscapes, objects, people. Nothing is cut out, so there are no tears.",
                13f, Ink.textDim, "sans-serif"
            )
            photoStatus = st
            addView(st, lp(6))
            addView(glassButton("Choose photo · 3D depth", true) { fillMode = PhotoPipeline.FillMode.DEPTH; pickPhoto() }, lp(16))
            addView(label("Only for portraits with a clear person standing out:", 11.5f, Ink.textDim, "sans-serif"), lp(16))
            addView(glassButton("People cut-out · offline fill", false) { fillMode = PhotoPipeline.FillMode.OFFLINE; pickPhoto() }, lp(6))
            addView(glassButton("People cut-out · free AI fill (one-time download)", false) { fillMode = PhotoPipeline.FillMode.MIGAN; pickPhoto() }, lp(8))
            val latest = creationWps().firstOrNull()
            if (latest != null) {
                addView(glassButton("Open my latest photo wallpaper", false) { openDetail(latest) }, lp(14))
            }
        })
        c.addView(sectionLabel("Metal Forge"))
        c.addView(GlassPanel(this).apply {
            addView(label("Chrome 3D", 20f, Ink.text, "sans-serif-medium"))
            addView(label("Design a polished chrome form, then turn it into a wallpaper. The metal really rotates as you tilt, and its reflections slide across it.", 13f, Ink.textDim, "sans-serif"), lp(6))
            addView(glassButton("Open Metal Forge", true) { startActivityForResult(Intent(this@SetActivity, ForgeActivity::class.java), forgeCode) }, lp(16))
            if (MetalStore.exists(this@SetActivity)) {
                addView(label("BACKDROP", 11f, Ink.sand, "sans-serif-medium").apply { letterSpacing = 0.2f }, lp(18))
                val row = LinearLayout(this@SetActivity).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
                val cur = MetalStore.style(this@SetActivity)
                for ((i, st) in MetalStore.STYLES.withIndex()) {
                    row.addView(View(this@SetActivity).apply {
                        layoutParams = LinearLayout.LayoutParams((38 * dp).toInt(), (38 * dp).toInt()).apply { rightMargin = (10 * dp).toInt() }
                        background = android.graphics.drawable.GradientDrawable(
                            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(st.top, st.bottom)
                        ).apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setStroke((if (i == cur) 3 else 1) * dp.toInt().coerceAtLeast(1), if (i == cur) Ink.accent else Color.argb(90, 255, 255, 255))
                        }
                        setOnClickListener { setMetalBackdrop(i) }
                    })
                }
                addView(row, lp(10))
                addView(glassButton("Open my metal wallpaper", false) { openDetail(metalWp) }, lp(16))
            }
        })
        return scrollPage(c)
    }

    private val forgeCode = 5150

    private fun setMetalBackdrop(i: Int) {
        if (!begin("metal")) return
        val (sw, sh) = screenSize()
        Thread {
            try {
                MetalStore.setStyle(this, i)
                MetalStore.makeBackdrop(this, 720, (720f * sh / sw).toInt(), i)
            } finally {
                end("metal")
            }
            runOnUiThread { rebuildPages() }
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
        if (requestCode == forgeCode && resultCode == RESULT_OK && MetalStore.exists(this)) { rebuildPages(); openDetail(metalWp) }
    }

    private fun makePhotoWallpaper(uri: Uri, retry: Creations.Item? = null) {
        if (!begin("photo")) { toast("Still working on the last photo - one moment."); return }
        val (w, h) = screenSize()
        photoStatus?.text = "Saving your picture…"
        Thread {
            var ok = false
            var item: Creations.Item? = null
            val msg = try {
                // 1) the picture goes into the Library first, so it is never lost
                item = retry?.let { Creations.retryStart(it) } ?: Creations.begin(this, uri)
                runOnUiThread { rebuildPages(); photoStatus?.text = "Working…" }
                // 2) make the 3D version
                val note = PhotoPipeline.make(this, uri, w, h, fillMode, null) { step ->
                    runOnUiThread { photoStatus?.text = step }
                }
                // 3) keep the result next to it
                item = Creations.finish(this, item)
                ok = true
                "Done. $note It's kept in your Library."
            } catch (e: PhotoPipeline.Failure) {
                item?.let { Creations.fail(it, e.message ?: "failed") }
                (e.message ?: "Couldn't make the wallpaper.") + " Your picture is saved in the Library - open it to try again."
            } catch (e: Throwable) {
                item?.let { Creations.fail(it, e.message ?: e.javaClass.simpleName) }
                "Something went wrong: ${e.message ?: e.javaClass.simpleName}. Your picture is saved in the Library - open it to try again."
            }
            end("photo")
            runOnUiThread {
                rebuildPages()
                photoStatus?.text = msg
            }
        }.start()
    }

    // ---------- Settings ----------

    private val updateLabels = ArrayList<TextView>()
    private var updateInfo: Updater.Info? = null

    private fun settingsPage(): View {
        val c = column()
        c.addView(titleBlock("SETTINGS", "Tune it.", "Updates and about."))
        c.addView(sectionLabel("Updates"))
        c.addView(GlassPanel(this).apply {
            addView(label("Skyline 3D build ${Updater.versionName(this@SetActivity)}", 17f, Ink.text, "sans-serif-medium"))
            val t = label(
                if (updateInfo != null) "A newer build is ready (${updateInfo!!.mb} MB). It installs over this app, so nothing is lost." else "New builds install over this app, so nothing is lost.",
                13f, Ink.textDim, "sans-serif"
            )
            updateLabels.add(t)
            addView(t, lp(4))
            if (updateInfo != null) addView(glassButton("Update now", true) { installUpdate() }, lp(14))
            addView(glassButton("Check for updates", false) { checkUpdate(true) }, lp(if (updateInfo != null) 8 else 14))
        })
        c.addView(sectionLabel("Free AI models"))
        c.addView(GlassPanel(this).apply {
            addView(label("Saved on this phone", 17f, Ink.text, "sans-serif-medium"))
            val t = label(ModelLog.status(this@SetActivity), 12.5f, Ink.textDim, "sans-serif")
            addView(t, lp(6))
            addView(glassButton("Download models now (once)", false) { prefetchModels(t) }, lp(12))
        })
        c.addView(sectionLabel("About"))
        c.addView(GlassPanel(this).apply {
            addView(label("Skyline 3D", 17f, Ink.text, "sans-serif-medium"))
            addView(
                label(
                    "Glass: Lumen shader, bending light at every edge. Metal: Chrome Forge (three.js). Depth: Depth Anything V2 Small (Apache-2.0). " +
                        "Cut-outs: Google ML Kit. Fill: MI-GAN (MIT). Runtime: ONNX Runtime.",
                    12.5f, Ink.textDim, "sans-serif"
                ), lp(6)
            )
        })
        return scrollPage(c)
    }

    private fun prefetchModels(t: TextView) {
        if (!begin("models")) { toast("Already downloading - one moment."); return }
        t.text = "Starting…"
        Thread {
            val msg = try {
                DepthNet.ensure(this) { m -> runOnUiThread { t.text = m } }
                MiGan.ensure(this) { m -> runOnUiThread { t.text = m } }
                null
            } catch (e: Throwable) {
                "Download stopped: ${e.message ?: e.javaClass.simpleName}\n"
            }
            end("models")
            runOnUiThread { t.text = (msg ?: "") + ModelLog.status(this) }
        }.start()
    }

    private fun checkUpdate(manual: Boolean) {
        Thread {
            try {
                val info = Updater.check()
                runOnUiThread {
                    if (info != null && info.stamp != Updater.installedStamp(this)) {
                        updateInfo = info
                        rebuildPages()
                        if (manual) toast("Update available")
                    } else if (manual) toast("You're up to date")
                }
            } catch (e: Throwable) {
                if (manual) runOnUiThread { toast("Couldn't check for updates: ${e.message}") }
            }
        }.start()
    }

    private fun installUpdate() {
        val info = updateInfo ?: return
        if (!begin("update")) { toast("Already downloading the update."); return }
        Thread {
            try {
                val apk = Updater.download(this, info) { msg -> runOnUiThread { updateLabels.forEach { it.text = msg } } }
                runOnUiThread {
                    if (!resumedNow || isFinishing || isDestroyed) return@runOnUiThread   // person left: don't pop the installer up later
                    if (!Updater.install(this, apk, info)) {
                        updateLabels.forEach { it.text = "Allow installs from Skyline 3D in the settings that just opened, come back and tap Update now again." }
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { updateLabels.forEach { it.text = "Update failed: ${e.message}" } }
            } finally {
                end("update")
            }
        }.start()
    }

    /**
     * Static mode: only the still is set (no live wallpaper), so Honor/MagicOS draws its normal rounded,
     * frosted glass cards, folders and dock over it.
     */
    private fun applyStatic(wp: Wp) {
        val service = wp.service
        if (!begin("apply")) { toast("Still preparing the wallpaper - one moment."); return }
        Thread {
            var ok = true
            try {
                @Suppress("DEPRECATION")
                val dm = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
                val w = minOf(dm.widthPixels, dm.heightPixels)
                val h = maxOf(dm.widthPixels, dm.heightPixels)
                wp.item?.let { Creations.activate(this, it) }
                val bm = still(service, w, h)
                WallpaperManager.getInstance(this).setBitmap(
                    bm, null, true, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
                )
            } catch (e: Throwable) {
                ok = false
            } finally {
                end("apply")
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
    private fun applyWallpaper(wp: Wp) {
        val service = wp.service
        if (!begin("apply")) { toast("Still preparing the wallpaper - one moment."); return }
        val token = ++launchToken
        Toast.makeText(this, "Preparing the wallpaper…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                try {
                    @Suppress("DEPRECATION")
                    val dm = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
                    val w = minOf(dm.widthPixels, dm.heightPixels)
                    val h = maxOf(dm.widthPixels, dm.heightPixels)
                    wp.item?.let { Creations.activate(this, it) }
                    val bm = still(service, w, h)
                    WallpaperManager.getInstance(this).setBitmap(
                        bm, null, true, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
                    )
                } catch (e: Throwable) {
                }
                runOnUiThread {
                    // Open Android's preview only if this is still the latest request, the app is on screen, and it isn't closing.
                    // Otherwise a late launch used to pop the "Set wallpaper" page up again after it had been closed.
                    if (token == launchToken && resumedNow && !isFinishing && !isDestroyed) {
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
                }
            } finally {
                end("apply")
            }
        }.start()
    }

    private fun still(service: Class<*>, w: Int, h: Int) = when (service) {
        CliffWallpaper::class.java -> StillRenderer.cliff(this, w, h)
        BeachWallpaper::class.java -> StillRenderer.beach(this, w, h)
        MyPhotoWallpaper::class.java -> StillRenderer.myPhoto(this, w, h)
        MetalWallpaper::class.java -> StillRenderer.metal(this, w, h)
        else -> StillRenderer.car(this, w, h)
    }
}
