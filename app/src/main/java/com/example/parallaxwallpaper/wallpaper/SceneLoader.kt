package com.example.parallaxwallpaper.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.util.Log
import com.example.parallaxwallpaper.depth.CutoutMask
import com.example.parallaxwallpaper.depth.DepthEstimator
import com.example.parallaxwallpaper.depth.Scene
import com.example.parallaxwallpaper.depth.SceneBuilder
import com.example.parallaxwallpaper.depth.Upscaler
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Loads the photo and its layers. Layers are computed once per photo and then kept on disk. */
object SceneLoader {
    private const val PHOTO_SIDE = 4096
    private const val MAX_ENLARGE = 4f
    private const val LAYER_SIDE = 1536
    private const val VERSION = 3

    /** The photo at the best size for the screen. Small photos are enlarged once, then kept on disk. */
    @Synchronized
    fun loadPhoto(context: Context, path: String): Bitmap? {
        val source = File(path)
        val enlarged = File(context.filesDir, "enlarged_${keyOf(source)}.jpg")
        if (enlarged.exists()) decode(enlarged)?.let { return it }

        val photo = decode(source) ?: return null
        val scale = min(PHOTO_SIDE.toFloat() / max(photo.width, photo.height), MAX_ENLARGE)
        if (scale < 1.1f) return photo

        val w = photo.width; val h = photo.height
        val nw = (w * scale).roundToInt(); val nh = (h * scale).roundToInt()
        val px = IntArray(w * h)
        photo.getPixels(px, 0, w, 0, 0, w, h)
        photo.recycle()
        val big = Bitmap.createBitmap(Upscaler.enlarge(px, w, h, nw, nh), nw, nh, Bitmap.Config.ARGB_8888)

        context.filesDir.listFiles { f -> f.name.startsWith("enlarged_") }?.forEach { it.delete() }
        val tmp = File(context.filesDir, "enlarged.tmp")
        tmp.outputStream().use { big.compress(Bitmap.CompressFormat.JPEG, 98, it) }
        tmp.renameTo(enlarged)
        return big
    }

    /** Decodes upright (camera rotation applied), shrinking only photos larger than PHOTO_SIDE. */
    private fun decode(file: File): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val scale = PHOTO_SIDE.toFloat() / max(info.size.width, info.size.height)
            if (scale < 1f) decoder.setTargetSize(
                (info.size.width * scale).roundToInt(), (info.size.height * scale).roundToInt()
            )
        }
    } catch (e: java.io.IOException) { Log.e("SceneLoader", "Cannot read photo", e); null }

    private fun keyOf(source: File) = source.lastModified() * 31 + source.length()

    @Synchronized
    fun loadScene(context: Context, path: String, photo: Bitmap, useNnapi: Boolean): Scene {
        val cache = File(context.filesDir, "scene.bin")
        val key = keyOf(File(path)) * 31 + cutoutStamp(context)
        read(cache, key)?.let { return it }

        val start = System.currentTimeMillis()
        val depth = loadDepth(context, path, photo, useNnapi)
        val (w, h) = layerSize(photo)
        val px = pixels(photo, w, h)
        val fix = readCutout(context, path, w, h)
        val scene = if (fix != null) SceneBuilder.build(px, w, h, depth.values, depth.w, depth.h, fix.first, fix.second)
            else SceneBuilder.build(px, w, h, depth.values, depth.w, depth.h)
        Log.i("SceneLoader", "Layers built in ${System.currentTimeMillis() - start} ms")

        val tmp = File(context.filesDir, "scene.tmp")
        DataOutputStream(tmp.outputStream().buffered()).use {
            it.writeInt(VERSION); it.writeLong(key); it.writeInt(w); it.writeInt(h)
            it.write(scene.fg); it.write(scene.bg); it.write(scene.depth)
        }
        tmp.renameTo(cache)
        return scene
    }

    private fun layerSize(photo: Bitmap): Pair<Int, Int> {
        val scale = (LAYER_SIDE.toFloat() / max(photo.width, photo.height)).coerceAtMost(1f)
        return Pair((photo.width * scale).roundToInt(), (photo.height * scale).roundToInt())
    }

    private fun pixels(photo: Bitmap, w: Int, h: Int): IntArray {
        val small = Bitmap.createScaledBitmap(photo, w, h, true)
        return IntArray(w * h).also {
            small.getPixels(it, 0, w, 0, 0, w, h)
            if (small !== photo) small.recycle()
        }
    }

    /** The depth scan is kept on disk so fixing a cutout doesn't need a new one. */
    private fun loadDepth(context: Context, path: String, photo: Bitmap, useNnapi: Boolean): DepthEstimator.Depth {
        val file = File(context.filesDir, "depth.bin")
        val key = keyOf(File(path))
        try {
            if (file.exists()) DataInputStream(file.inputStream().buffered()).use {
                if (it.readInt() == VERSION && it.readLong() == key) {
                    val w = it.readInt(); val h = it.readInt()
                    return DepthEstimator.Depth(w, h, FloatArray(w * h) { _ -> it.readUnsignedShort() / 65535f })
                }
            }
        } catch (_: java.io.IOException) { /* scan again */ }
        val depth = DepthEstimator(context, useNnapi).use { it.estimate(photo) }
        val tmp = File(context.filesDir, "depth.tmp")
        DataOutputStream(tmp.outputStream().buffered()).use {
            it.writeInt(VERSION); it.writeLong(key); it.writeInt(depth.w); it.writeInt(depth.h)
            for (v in depth.values) it.writeShort((v * 65535f).toInt())
        }
        tmp.renameTo(file)
        return depth
    }

    // ── Cutout corrections ─────────────────────────────────────────────────

    private fun cutoutFile(context: Context) = File(context.filesDir, "cutout.bin")

    /** Changes whenever the cutout is corrected. */
    fun cutoutStamp(context: Context) = cutoutFile(context).lastModified()

    /** The current cutout for editing, and the cutoff the app would pick by itself. */
    @Synchronized
    fun openCutout(context: Context, path: String, photo: Bitmap, useNnapi: Boolean): Pair<CutoutMask, Float> {
        val depth = loadDepth(context, path, photo, useNnapi)
        val (w, h) = layerSize(photo)
        val auto = SceneBuilder.cutoff(depth.values, depth.w, depth.h)
        val fix = readCutout(context, path, w, h)
        val full = SceneBuilder.resizeDepth(depth.values, depth.w, depth.h, w, h)
        return Pair(CutoutMask(w, h, pixels(photo, w, h), full, fix?.first ?: auto, fix?.second ?: ByteArray(w * h)), auto)
    }

    /** Scans one part of the photo on its own, so things elsewhere don't affect it. Layer coordinates. */
    @Synchronized
    fun scanArea(context: Context, photo: Bitmap, mask: CutoutMask, left: Int, top: Int, w: Int, h: Int, useNnapi: Boolean): BooleanArray {
        val k = photo.width.toFloat() / mask.w
        val x = (left * k).toInt(); val y = (top * k).toInt()
        val crop = Bitmap.createBitmap(photo, x, y,
            (w * k).toInt().coerceIn(1, photo.width - x), (h * k).toInt().coerceIn(1, photo.height - y))
        val depth = DepthEstimator(context, useNnapi).use { it.estimate(crop) }
        if (crop !== photo) crop.recycle()
        val cutoff = SceneBuilder.cutoff(depth.values, depth.w, depth.h)
        val full = SceneBuilder.resizeDepth(depth.values, depth.w, depth.h, w, h)
        return BooleanArray(w * h) { full[it] > cutoff }
    }

    @Synchronized
    fun saveCutout(context: Context, path: String, mask: CutoutMask, auto: Float) {
        val file = cutoutFile(context)
        if (mask.cutoff == auto && mask.edits.all { it == 0.toByte() }) { file.delete(); return }
        val tmp = File(context.filesDir, "cutout.tmp")
        DataOutputStream(GZIPOutputStream(tmp.outputStream())).use {
            it.writeLong(keyOf(File(path))); it.writeInt(mask.w); it.writeInt(mask.h); it.writeFloat(mask.cutoff); it.write(mask.edits)
        }
        tmp.renameTo(file)
    }

    private fun readCutout(context: Context, path: String, w: Int, h: Int): Pair<Float, ByteArray>? = try {
        val file = cutoutFile(context)
        if (!file.exists()) null else DataInputStream(GZIPInputStream(file.inputStream()).buffered()).use {
            if (it.readLong() != keyOf(File(path)) || it.readInt() != w || it.readInt() != h) return null
            Pair(it.readFloat(), ByteArray(w * h).also { b -> it.readFully(b) })
        }
    } catch (_: java.io.IOException) { null }

    private fun read(file: File, key: Long): Scene? = try {
        if (!file.exists()) null else DataInputStream(file.inputStream().buffered()).use {
            if (it.readInt() != VERSION || it.readLong() != key) return null
            val w = it.readInt(); val h = it.readInt()
            fun plane() = ByteArray(w * h * 4).also { b -> it.readFully(b) }
            Scene(w, h, plane(), plane(), plane())
        }
    } catch (_: java.io.IOException) { null }
}
