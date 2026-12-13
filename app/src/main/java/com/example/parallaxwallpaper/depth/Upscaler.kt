package com.example.parallaxwallpaper.depth

import java.util.stream.IntStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Enlarges small photos with light sharpening and a Lanczos filter, which stays crisper than GPU stretching. */
object Upscaler {
    private const val SHARPEN = 0.8f
    private const val OVERSHOOT = 6f   // limits halos around strong edges

    fun enlarge(px: IntArray, w: Int, h: Int, nw: Int, nh: Int): IntArray {
        val src = Array(3) { c -> sharpen(FloatArray(w * h) { ((px[it] shr (16 - 8 * c)) and 255).toFloat() }, w, h) }
        val kx = Kernel(w, nw)
        val ky = Kernel(h, nh)
        val wide = Array(3) { FloatArray(nw * h) }
        rows(h) { y ->
            for (c in 0..2) for (x in 0 until nw) {
                var s = 0f
                for (k in 0 until TAPS) s += src[c][y * w + kx.index[x * TAPS + k]] * kx.weight[x * TAPS + k]
                wide[c][y * nw + x] = s
            }
        }
        val out = IntArray(nw * nh)
        rows(nh) { y ->
            for (x in 0 until nw) {
                var argb = 255
                for (c in 0..2) {
                    var s = 0f
                    for (k in 0 until TAPS) s += wide[c][ky.index[y * TAPS + k] * nw + x] * ky.weight[y * TAPS + k]
                    argb = (argb shl 8) or (s + 0.5f).toInt().coerceIn(0, 255)
                }
                out[y * nw + x] = argb
            }
        }
        return out
    }

    private fun rows(n: Int, body: (Int) -> Unit) = IntStream.range(0, n).parallel().forEach { body(it) }

    private fun sharpen(a: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(a.size)
        rows(h) { y ->
            for (x in 0 until w) {
                var sum = 0f; var lo = 255f; var hi = 0f
                for (dy in -1..1) for (dx in -1..1) {
                    val v = a[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
                    sum += v * BLUR[(dy + 1) * 3 + dx + 1]
                    lo = min(lo, v); hi = max(hi, v)
                }
                val v = a[y * w + x]
                out[y * w + x] = (v + SHARPEN * (v - sum)).coerceIn(lo - OVERSHOOT, hi + OVERSHOOT)
            }
        }
        return out
    }

    private val BLUR = floatArrayOf(.0751f, .1238f, .0751f, .1238f, .2044f, .1238f, .0751f, .1238f, .0751f)
    private const val TAPS = 6

    /** Lanczos-3 source indices and weights for each output position (enlarging only). */
    private class Kernel(from: Int, to: Int) {
        val index = IntArray(to * TAPS)
        val weight = FloatArray(to * TAPS)

        init {
            for (i in 0 until to) {
                val centre = (i + 0.5) * from / to - 0.5
                val first = floor(centre).toInt() - 2
                var sum = 0.0
                val t = DoubleArray(TAPS) { k -> lanczos(centre - (first + k)).also { sum += it } }
                for (k in 0 until TAPS) {
                    index[i * TAPS + k] = (first + k).coerceIn(0, from - 1)
                    weight[i * TAPS + k] = (t[k] / sum).toFloat()
                }
            }
        }

        private fun lanczos(x: Double): Double {
            if (abs(x) < 1e-6) return 1.0
            if (abs(x) >= 3) return 0.0
            val p = PI * x
            return 3 * sin(p) * sin(p / 3) / (p * p)
        }
    }
}
