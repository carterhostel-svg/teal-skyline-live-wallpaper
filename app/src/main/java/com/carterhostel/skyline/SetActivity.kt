package com.carterhostel.skyline

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class SetActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.rgb(14, 22, 26))
        }
        root.addView(TextView(this).apply {
            text = "Skyline 3D"
            textSize = 28f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = "Pick a live wallpaper. Tilt your phone or swipe home screens to move the scene."
            textSize = 14f
            setTextColor(Color.rgb(170, 190, 196))
            setPadding(0, (6 * d).toInt(), 0, (16 * d).toInt())
        })
        root.addView(card("Teal Skyline coupe", R.drawable.car_thumb, SkylineWallpaper::class.java))
        root.addView(card("Cliff house", R.drawable.cliff_thumb, CliffWallpaper::class.java))
        root.addView(card("Beach friends", R.drawable.beach_thumb, BeachWallpaper::class.java))
        myPhotoSection(root)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun card(title: String, thumb: Int, service: Class<*>): View {
        val d = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, (22 * d).toInt())
            addView(ImageView(this@SetActivity).apply {
                setImageResource(thumb)
                adjustViewBounds = true
                maxHeight = (330 * d).toInt()
            })
            addView(Button(this@SetActivity).apply {
                text = "Set $title (live 3D)"
                setOnClickListener { applyWallpaper(service) }
            })
            addView(Button(this@SetActivity).apply {
                text = "Set $title (static, glass cards)"
                setOnClickListener { applyStatic(service) }
            })
        }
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
    private lateinit var keyBox: EditText

    private fun screenSize(): Pair<Int, Int> {
        @Suppress("DEPRECATION")
        val dm = android.util.DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
        return Pair(minOf(dm.widthPixels, dm.heightPixels), maxOf(dm.widthPixels, dm.heightPixels))
    }

    private fun myPhotoSection(root: LinearLayout) {
        val d = resources.displayMetrics.density
        val prefs = getSharedPreferences("myphoto", MODE_PRIVATE)
        root.addView(TextView(this).apply {
            text = "My photo"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, (10 * d).toInt(), 0, (4 * d).toInt())
        })
        photoStatus = TextView(this).apply {
            text = "Pick any photo with a person, pet or object standing out. The app cuts the subject out on your phone and rebuilds the background behind it."
            textSize = 13f
            setTextColor(Color.rgb(170, 190, 196))
            setPadding(0, 0, 0, (8 * d).toInt())
        }
        root.addView(photoStatus)
        root.addView(Button(this).apply {
            text = "Pick photo (offline fill, free)"
            setOnClickListener { fillMode = PhotoPipeline.FillMode.OFFLINE; pickPhoto() }
        })
        root.addView(Button(this).apply {
            text = "Pick photo (free AI fill, 80 MB download once)"
            setOnClickListener { fillMode = PhotoPipeline.FillMode.MIGAN; pickPhoto() }
        })
        keyBox = EditText(this).apply {
            hint = "Stability AI key (only for AI fill)"
            setHintTextColor(Color.rgb(110, 130, 136))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("stability_key", ""))
        }
        root.addView(keyBox)
        root.addView(Button(this).apply {
            text = "Pick photo (paid AI fill, needs your key)"
            setOnClickListener {
                if (keyBox.text.isNullOrBlank()) Toast.makeText(this@SetActivity, "Paste your Stability AI key above first", Toast.LENGTH_LONG).show()
                else { fillMode = PhotoPipeline.FillMode.STABILITY; pickPhoto() }
            }
        })
        root.addView(TextView(this).apply {
            text = "Free AI fill runs on your phone with the open MI-GAN model. The paid option sends the photo to Stability AI and uses credits on your own account."
            textSize = 11f
            setTextColor(Color.rgb(120, 140, 146))
            setPadding(0, 0, 0, (10 * d).toInt())
        })
        photoThumb = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = (330 * d).toInt()
            visibility = View.GONE
        }
        root.addView(photoThumb)
        photoSet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(Button(this@SetActivity).apply {
                text = "Set My photo (live 3D)"
                setOnClickListener { applyWallpaper(MyPhotoWallpaper::class.java) }
            })
            addView(Button(this@SetActivity).apply {
                text = "Set My photo (static, glass cards)"
                setOnClickListener { applyStatic(MyPhotoWallpaper::class.java) }
            })
        }
        root.addView(photoSet)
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
        val key = keyBox.text.toString().trim()
        getSharedPreferences("myphoto", MODE_PRIVATE).edit().putString("stability_key", key).apply()
        val (w, h) = screenSize()
        photoStatus.text = "Working…"
        Thread {
            val msg = try {
                val note = PhotoPipeline.make(this, uri, w, h, fillMode, key) { step ->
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
}
