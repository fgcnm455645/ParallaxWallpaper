package com.example.parallaxwallpaper.depth

import kotlin.math.max
import kotlin.math.min

/**
 * What counts as subject: everything nearer than [cutoff], plus corrections made by hand or by
 * rescanning an area. [px] and [depth] are w*h.
 */
class CutoutMask(
    val w: Int, val h: Int, private val px: IntArray, private val depth: FloatArray,
    var cutoff: Float, val edits: ByteArray
) {
    fun isSubject(i: Int) = when (edits[i]) { ADD -> true; REMOVE -> false; else -> depth[i] > cutoff }

    /** Paints a round dab. Past the middle it only takes colours found in the middle, so it stops at edges. */
    fun dab(cx: Float, cy: Float, r: Float, add: Boolean) {
        val value = if (add) ADD else REMOVE
        val refs = IntArray(9) {
            val x = (cx + (it % 3 - 1) * r * 0.15f).toInt().coerceIn(0, w - 1)
            val y = (cy + (it / 3 - 1) * r * 0.15f).toInt().coerceIn(0, h - 1)
            px[y * w + x]
        }
        val core = r * r * 0.05f
        for (y in max(0, (cy - r).toInt())..min(h - 1, (cy + r).toInt()))
            for (x in max(0, (cx - r).toInt())..min(w - 1, (cx + r).toInt())) {
                val d = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                if (d > r * r) continue
                val i = y * w + x
                if (d <= core || refs.any { alike(it, px[i]) }) edits[i] = value
            }
    }

    /** Replaces everything inside the rectangle with a fresh scan. */
    fun replace(left: Int, top: Int, rw: Int, rh: Int, subject: BooleanArray) {
        for (y in 0 until rh) for (x in 0 until rw)
            edits[(top + y) * w + left + x] = if (subject[y * rw + x]) ADD else REMOVE
    }

    private fun alike(a: Int, b: Int): Boolean {
        val r = ((a shr 16) and 255) - ((b shr 16) and 255)
        val g = ((a shr 8) and 255) - ((b shr 8) and 255)
        val c = (a and 255) - (b and 255)
        return r * r + g * g + c * c < 45 * 45
    }

    companion object {
        const val ADD: Byte = 1
        const val REMOVE: Byte = 2
    }
}
