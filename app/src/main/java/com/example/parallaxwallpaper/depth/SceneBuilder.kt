package com.example.parallaxwallpaper.depth

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Splits a photo into two layers so the subject can slide over the background
 * without tearing or stretching. Plain arrays only, no Android classes.
 *
 * fg  RGBA: subject colour + soft cutout (alpha)
 * bg  RGBA: background with the area behind the subject filled in; alpha = 255 where it is the original photo
 * depth RGBA: subject depth (hi, lo) and background depth (hi, lo), 1 = near
 */
class Scene(val w: Int, val h: Int, val fg: ByteArray, val bg: ByteArray, val depth: ByteArray)

object SceneBuilder {

    /**
     * [argb] is the photo at w*h; [depthIn] is dw*dh, normalised, 1 = near. [t] is the depth that
     * splits subject from background; [edits] (w*h, see [CutoutMask]) overrides it per pixel.
     */
    fun build(
        argb: IntArray, w: Int, h: Int, depthIn: FloatArray, dw: Int, dh: Int,
        t: Float = cutoff(depthIn, dw, dh), edits: ByteArray? = null
    ): Scene {
        val n = w * h
        val longSide = max(w, h)
        val rgb = Array(3) { c -> FloatArray(n) { ((argb[it] shr (16 - 8 * c)) and 255) / 255f } }
        val depth = resize(depthIn, dw, dh, w, h)

        // Soft cutout: start from the depth split, then snap it to real edges in the photo.
        val mask = FloatArray(n) {
            when (edits?.get(it)) {
                CutoutMask.ADD -> 1f
                CutoutMask.REMOVE -> 0f
                else -> 1f / (1f + exp(-(depth[it] - t) / 0.02f))
            }
        }
        val alpha = guidedFilter(rgb, mask, w, h, max(4, longSide / 170), 2e-4f)
        val band = longSide / 64f
        val near = BooleanArray(n) { mask[it] > 0.5f }
        // Around hand-added parts the depth is known to be wrong, so it may not limit the cutout there.
        val toAdded = edits?.let { e -> nearest(BooleanArray(n) { e[it] == CutoutMask.ADD }, w, h) }
        val toNear = nearest(near, w, h)
        val toFar = nearest(BooleanArray(n) { !near[it] }, w, h)
        for (i in 0 until n) {
            var a = ((alpha[i] - 0.2f) / 0.65f).coerceIn(0f, 1f)
            if (toAdded == null || toAdded.dist(i) > band / 2) a = min(a, ((depth[i] - (t - 0.13f)) / 0.08f).coerceIn(0f, 1f))
            if (toFar.dist(i) > band) a = 1f
            if (toNear.dist(i) > band) a = 0f
            alpha[i] = a
        }

        // Per-layer depth, extended past the outline so each layer moves as one piece.
        val half = band / 2
        val fgDepth = pushPull(arrayOf(depth), layerWeight(n, near) { toFar.dist(it) > half && depth[it] > t }, w, h)[0]
        val bgDepth = pushPull(arrayOf(depth), layerWeight(n, near, inside = false) { toNear.dist(it) > half && depth[it] <= t }, w, h)[0]
        blur(fgDepth, w, h, longSide / 300f)
        blur(bgDepth, w, h, longSide / 70f)

        // Background: mirror real texture across the outline, fading to a smooth fill further in.
        val toSubject = nearest(BooleanArray(n) { alpha[it] > 0.03f }, w, h)
        val keep = BooleanArray(n) { toSubject.dist(it) > 4f }
        val keepF = FloatArray(n) { if (keep[it]) 1f else 0f }
        val bg = pushPull(rgb, keepF, w, h)
        val toBg = nearest(keep, w, h)
        if (toBg.valid) {
            val vx = FloatArray(n) { toBg.dx[it].toFloat() }
            val vy = FloatArray(n) { toBg.dy[it].toFloat() }
            blur(vx, w, h, longSide / 190f)
            blur(vy, w, h, longSide / 190f)
            val soft = keepF.copyOf()
            blur(soft, w, h, 2f)
            val weight = FloatArray(n)
            for (i in 0 until n) if (!keep[i]) {
                val x = i % w + 2 * vx[i]
                val y = i / w + 2 * vy[i]
                if (x >= 0 && y >= 0 && x <= w - 1 && y <= h - 1) {
                    val fade = (1f - (toBg.dist(i) - longSide * 0.04f) / (longSide * 0.04f)).coerceIn(0f, 1f)
                    weight[i] = (sample(soft, w, h, x, y) * 1.5f - 0.5f).coerceIn(0f, 1f) * fade
                }
            }
            blur(weight, w, h, 2f)
            for (i in 0 until n) if (!keep[i] && weight[i] > 0f) {
                val x = i % w + 2 * vx[i]
                val y = i / w + 2 * vy[i]
                for (c in 0..2) bg[c][i] = sample(rgb[c], w, h, x, y) * weight[i] + bg[c][i] * (1 - weight[i])
            }
        }

        // Subject colour: remove background tint from half-transparent hair and edges.
        val solid = pushPull(rgb, FloatArray(n) { if (alpha[it] > 0.97f) 1f else 0f }, w, h)
        val fgOut = ByteArray(n * 4)
        val bgOut = ByteArray(n * 4)
        for (i in 0 until n) {
            val a = alpha[i]
            val trust = ((a - 0.3f) / 0.6f).coerceIn(0f, 1f)
            for (c in 0..2) {
                val clean = ((rgb[c][i] - (1 - a) * bg[c][i]) / max(a, 0.05f)).coerceIn(0f, 1f)
                fgOut[i * 4 + c] = byte(clean * trust + solid[c][i] * (1 - trust))
                bgOut[i * 4 + c] = byte(if (keep[i]) rgb[c][i] else bg[c][i])
            }
            fgOut[i * 4 + 3] = byte(a)
            bgOut[i * 4 + 3] = if (keep[i]) -1 else 0
        }
        val dOut = ByteArray(n * 4)
        for (i in 0 until n) {
            val f = (fgDepth[i].coerceIn(0f, 1f) * 65535f).toInt()
            val b = (bgDepth[i].coerceIn(0f, 1f) * 65535f).toInt()
            dOut[i * 4] = (f shr 8).toByte(); dOut[i * 4 + 1] = f.toByte()
            dOut[i * 4 + 2] = (b shr 8).toByte(); dOut[i * 4 + 3] = b.toByte()
        }
        return Scene(w, h, fgOut, bgOut, dOut)
    }

    /** Pixels whose depth can be trusted for a layer; all of the layer if none can. */
    private fun layerWeight(n: Int, near: BooleanArray, inside: Boolean = true, trusted: (Int) -> Boolean): FloatArray {
        val w = FloatArray(n) { if (trusted(it)) 1f else 0f }
        return if (w.any { it > 0f }) w else FloatArray(n) { if (near[it] == inside) 1f else 0f }
    }

    private fun byte(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()

    fun resizeDepth(d: FloatArray, dw: Int, dh: Int, w: Int, h: Int) = resize(d, dw, dh, w, h)

    /**
     * The depth that splits subject from background: near the plain two-group split, but moved to
     * where cutting follows real jumps in depth instead of slicing through a subject or the ground.
     */
    fun cutoff(d: FloatArray, w: Int, h: Int): Float {
        val start = otsu(d)
        val s = max(1, max(w, h) / 160)
        val sw = w / s; val sh = h / s
        val small = FloatArray(sw * sh) { i ->
            var sum = 0f
            for (y in 0 until s) for (x in 0 until s) sum += d[(i / sw * s + y) * w + i % sw * s + x]
            sum / (s * s)
        }
        val jump = DoubleArray(256); val count = IntArray(256)
        fun pair(a: Float, b: Float) {
            val lo = (min(a, b) * 255).toInt(); val hi = (max(a, b) * 255).toInt()
            for (q in lo until hi) { jump[q] += (hi - lo) / 255.0; count[q]++ }
        }
        for (y in 0 until sh) for (x in 0 until sw) {
            if (x + 2 < sw) pair(small[y * sw + x], small[y * sw + x + 2])
            if (y + 2 < sh) pair(small[y * sw + x], small[(y + 2) * sw + x])
        }
        var best = -1.0; var bestQ = start
        for (q in (start * 0.35f * 255).toInt()..min(254, (start * 1.3f * 255).toInt())) {
            if (count[q] < 20) continue
            val p = small.count { it > q / 255f } / small.size.toDouble()
            val score = jump[q] / count[q] * sqrt(sqrt(p * (1 - p)))
            if (score > best) { best = score; bestQ = q / 255f }
        }
        return bestQ
    }

    /** Threshold that best separates near from far. */
    private fun otsu(d: FloatArray): Float {
        val hist = IntArray(256)
        for (v in d) hist[(v * 255).toInt().coerceIn(0, 255)]++
        var total = 0.0
        for (i in 0..255) total += i.toDouble() * hist[i]
        var count = 0.0; var sum = 0.0; var best = -1.0; var bestT = 127
        for (i in 0..255) {
            count += hist[i]; sum += i.toDouble() * hist[i]
            val rest = d.size - count
            if (count == 0.0 || rest == 0.0) continue
            val diff = sum / count - (total - sum) / rest
            val score = count * rest * diff * diff
            if (score > best) { best = score; bestT = i }
        }
        return bestT / 255f
    }

    private fun sample(a: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, w - 1f); val cy = y.coerceIn(0f, h - 1f)
        val x0 = cx.toInt(); val y0 = cy.toInt()
        val x1 = min(x0 + 1, w - 1); val y1 = min(y0 + 1, h - 1)
        val fx = cx - x0; val fy = cy - y0
        val top = a[y0 * w + x0] * (1 - fx) + a[y0 * w + x1] * fx
        val bottom = a[y1 * w + x0] * (1 - fx) + a[y1 * w + x1] * fx
        return top * (1 - fy) + bottom * fy
    }

    private fun resize(a: FloatArray, w: Int, h: Int, nw: Int, nh: Int) = FloatArray(nw * nh) {
        sample(a, w, h, (it % nw + 0.5f) * w / nw - 0.5f, (it / nw + 0.5f) * h / nh - 0.5f)
    }

    /** Box blur of radius r, in place, edges clamped. */
    private fun box(a: FloatArray, w: Int, h: Int, r: Int) {
        val norm = 1f / (2 * r + 1)
        val line = FloatArray(max(w, h))
        fun pass(start: Int, step: Int, len: Int) {
            for (i in 0 until len) line[i] = a[start + i * step]
            var s = 0.0
            for (k in -r..r) s += line[k.coerceIn(0, len - 1)]
            for (i in 0 until len) {
                a[start + i * step] = (s * norm).toFloat()
                s += line[min(i + r + 1, len - 1)] - line[max(i - r, 0)]
            }
        }
        for (y in 0 until h) pass(y * w, 1, w)
        for (x in 0 until w) pass(x, w, h)
    }

    /** Approximate Gaussian blur (three box blurs), in place. */
    private fun blur(a: FloatArray, w: Int, h: Int, sigma: Float) {
        val r = max(1, ((sqrt(4 * sigma * sigma + 1) - 1) / 2 + 0.5f).toInt())
        repeat(3) { box(a, w, h, r) }
    }

    /** Colour guided filter: makes mask p follow the edges in the photo. */
    private fun guidedFilter(g: Array<FloatArray>, p: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        fun mean(f: (Int) -> Float) = FloatArray(n) { f(it) }.also { box(it, w, h, r) }
        val m = Array(3) { c -> mean { g[c][it] } }
        val mp = mean { p[it] }
        val rr = mean { g[0][it] * g[0][it] }; val rg = mean { g[0][it] * g[1][it] }; val rb = mean { g[0][it] * g[2][it] }
        val gg = mean { g[1][it] * g[1][it] }; val gb = mean { g[1][it] * g[2][it] }; val bb = mean { g[2][it] * g[2][it] }
        val c0 = mean { g[0][it] * p[it] }; val c1 = mean { g[1][it] * p[it] }; val c2 = mean { g[2][it] * p[it] }
        for (i in 0 until n) {
            val a = m[0][i]; val b = m[1][i]; val c = m[2][i]; val q = mp[i]
            val s00 = (rr[i] - a * a + eps).toDouble(); val s01 = (rg[i] - a * b).toDouble(); val s02 = (rb[i] - a * c).toDouble()
            val s11 = (gg[i] - b * b + eps).toDouble(); val s12 = (gb[i] - b * c).toDouble(); val s22 = (bb[i] - c * c + eps).toDouble()
            val v0 = c0[i] - a * q; val v1 = c1[i] - b * q; val v2 = c2[i] - c * q
            val i00 = s11 * s22 - s12 * s12; val i01 = s02 * s12 - s01 * s22; val i02 = s01 * s12 - s02 * s11
            val i11 = s00 * s22 - s02 * s02; val i12 = s01 * s02 - s00 * s12; val i22 = s00 * s11 - s01 * s01
            val det = s00 * i00 + s01 * i01 + s02 * i02
            val k = if (abs(det) < 1e-18) 0.0 else 1 / det
            c0[i] = ((i00 * v0 + i01 * v1 + i02 * v2) * k).toFloat()
            c1[i] = ((i01 * v0 + i11 * v1 + i12 * v2) * k).toFloat()
            c2[i] = ((i02 * v0 + i12 * v1 + i22 * v2) * k).toFloat()
            mp[i] = q - c0[i] * a - c1[i] * b - c2[i] * c
        }
        box(c0, w, h, r); box(c1, w, h, r); box(c2, w, h, r); box(mp, w, h, r)
        return FloatArray(n) { c0[it] * g[0][it] + c1[it] * g[1][it] + c2[it] * g[2][it] + mp[it] }
    }

    /** Fills pixels where weight is 0 from surrounding pixels, coarse to fine. */
    private fun pushPull(v: Array<FloatArray>, wt: FloatArray, w: Int, h: Int): Array<FloatArray> {
        if (min(w, h) <= 2) {
            val s = max(wt.sum(), 1e-6f)
            return Array(v.size) { c ->
                var t = 0f
                for (i in wt.indices) t += v[c][i] * wt[i]
                FloatArray(wt.size) { t / s }
            }
        }
        val hw = (w + 1) / 2; val hh = (h + 1) / 2
        val sw = FloatArray(hw * hh)
        val sv = Array(v.size) { FloatArray(hw * hh) }
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x; val j = (y / 2) * hw + x / 2
            sw[j] += wt[i]
            for (c in v.indices) sv[c][j] += v[c][i] * wt[i]
        }
        for (j in sw.indices) if (sw[j] > 0f) {
            for (c in v.indices) sv[c][j] /= sw[j]
            sw[j] = min(sw[j], 1f)
        }
        val low = pushPull(sv, sw, hw, hh)
        return Array(v.size) { c ->
            FloatArray(w * h) { i ->
                val k = wt[i]
                if (k >= 1f) v[c][i]
                else v[c][i] * k + (1 - k) * sample(low[c], hw, hh, (i % w + 0.5f) / 2 - 0.5f, (i / w + 0.5f) / 2 - 0.5f)
            }
        }
    }

    /** Offset from every pixel to its nearest pixel in a set. */
    private class Nearest(val dx: ShortArray, val dy: ShortArray, val valid: Boolean) {
        fun dist(i: Int) = sqrt((dx[i] * dx[i] + dy[i] * dy[i]).toFloat())
    }

    private fun nearest(inside: BooleanArray, w: Int, h: Int): Nearest {
        val far: Short = 20000
        val dx = ShortArray(w * h) { if (inside[it]) 0 else far }
        val dy = ShortArray(w * h) { if (inside[it]) 0 else far }
        fun relax(x: Int, y: Int, ox: Int, oy: Int) {
            val nx = x + ox; val ny = y + oy
            if (nx < 0 || ny < 0 || nx >= w || ny >= h) return
            val i = y * w + x; val j = ny * w + nx
            if (dx[j] == far) return
            val cx = dx[j] + ox; val cy = dy[j] + oy
            if (dx[i] == far || cx * cx + cy * cy < dx[i] * dx[i] + dy[i] * dy[i]) { dx[i] = cx.toShort(); dy[i] = cy.toShort() }
        }
        for (y in 0 until h) {
            for (x in 0 until w) { relax(x, y, -1, 0); relax(x, y, 0, -1); relax(x, y, -1, -1); relax(x, y, 1, -1) }
            for (x in w - 1 downTo 0) relax(x, y, 1, 0)
        }
        for (y in h - 1 downTo 0) {
            for (x in w - 1 downTo 0) { relax(x, y, 1, 0); relax(x, y, 0, 1); relax(x, y, 1, 1); relax(x, y, -1, 1) }
            for (x in 0 until w) relax(x, y, -1, 0)
        }
        return Nearest(dx, dy, inside.any { it })
    }
}
