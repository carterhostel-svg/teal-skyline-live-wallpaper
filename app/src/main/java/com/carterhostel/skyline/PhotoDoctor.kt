package com.carterhostel.skyline

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlin.math.abs

/**
 * The "photo doctor". It doesn't strip features: it tries every approach for a photo (plain smooth depth, nearest-object
 * cut-out, subject cut-out), simulates the worst-case tilt for each, measures how much of the picture would smear or have to
 * be invented, and keeps the one with the least damage - plus the largest tilt that still looks clean.
 */
object PhotoDoctor {
    class Plan(val strength: Float, val score: Float, val depthFar: FloatArray, val nearD: Float, val focus: Float)

    /** What the on-device image labeller sees (free ML Kit, no internet). Empty if it can't run. */
    fun labels(photo: Bitmap): List<String> {
        return try {
            val labeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build())
            try {
                Tasks.await(labeler.process(InputImage.fromBitmap(photo, 0))).sortedByDescending { it.confidence }.take(4).map { it.text }
            } finally {
                labeler.close()
            }
        } catch (e: Throwable) {
            emptyList()
        }
    }

    private val SUBJECT_WORDS = listOf("person", "face", "selfie", "smile", "child", "baby", "dog", "cat", "pet", "bird", "horse", "girl", "boy", "man", "woman", "people", "toddler")
    fun looksLikeSubject(labels: List<String>) = labels.any { l -> SUBJECT_WORDS.any { l.lowercase().contains(it) } }

    /**
     * Damage score for one candidate at one tilt strength, as an average share of the picture width:
     *  - smear: where depth changes so fast that content would be stretched or squashed (counts double - it distorts what you see)
     *  - revealed: background that opens up beside a cut-out and must be invented (weighted by how good the fill is likely to be)
     * [depthFar] is the depth that is warped smoothly; [mask]/[nearD] describe the rigid cut-out layer, if any.
     */
    fun score(depthFar: FloatArray, mask: BooleanArray?, nearD: Float, focus: Float, w: Int, h: Int, strength: Float, fillQ: Float): Float {
        val s = 0.09f * w * strength          // full-swing shift in depth-map pixels for one unit of depth
        var smear = 0f
        var rev = 0f
        var rows = 0
        var y = 0
        while (y < h) {
            var rs = 0f
            var rr = 0f
            for (x in 0 until w - 1) {
                val i = y * w + x
                val ex = s * abs(depthFar[i + 1] - depthFar[i]) - 0.6f
                if (ex > 0f) rs += ex
                if (mask != null && mask[i] != mask[i + 1]) {
                    val far = if (mask[i]) depthFar[i + 1] else depthFar[i]
                    rr += s * abs(nearD - far)
                }
            }
            smear += rs / w
            rev += rr / w
            rows++
            y += 2
        }
        return (2f * smear + fillQ * rev) / rows
    }

    /** Largest tilt strength whose damage stays under the target; otherwise the gentlest one tried. */
    fun plan(depthFar: FloatArray, mask: BooleanArray?, nearD: Float, w: Int, h: Int, fillQ: Float): Plan {
        val sorted = depthFar.copyOf().also { it.sort() }
        val focus = sorted[sorted.size / 2]
        var best = 1f
        var bestScore = 0f
        for (st in floatArrayOf(1f, 0.85f, 0.7f, 0.55f, 0.45f)) {
            best = st
            bestScore = score(depthFar, mask, nearD, focus, w, h, st, fillQ)
            if (bestScore <= 0.02f) break
        }
        return Plan(best, bestScore, depthFar, nearD, focus)
    }
}
