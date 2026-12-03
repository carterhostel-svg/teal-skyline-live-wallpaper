package com.carterhostel.skyline

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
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
        else -> StillRenderer.car(this, w, h)
    }
}
