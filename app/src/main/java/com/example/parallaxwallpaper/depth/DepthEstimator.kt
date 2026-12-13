package com.example.parallaxwallpaper.depth

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/** Depth Anything V2 ViT-S (quantised ONNX). Output is normalised to 0..1, where 1 = nearest. */
class DepthEstimator(context: Context, useNnapi: Boolean = false) : AutoCloseable {

    class Depth(val w: Int, val h: Int, val values: FloatArray)

    companion object {
        const val MODEL_ASSET = "depthanythingv2-vits-dynamic-quant.onnx"

        fun isModelPresent(context: Context): Boolean =
            context.assets.list("")?.contains(MODEL_ASSET) == true
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use { opts ->
        opts.setIntraOpNumThreads(4)
        if (useNnapi) try { opts.addNnapi() } catch (_: Exception) { /* fall back to CPU */ }
        env.createSession(context.assets.open(MODEL_ASSET).use { it.readBytes() }, opts)
    }

    fun estimate(bitmap: Bitmap): Depth {
        // Keep the photo's shape; the model needs sides that are multiples of 14.
        val scale = 518f / min(bitmap.width, bitmap.height)
        val w = ((bitmap.width * scale / 14).roundToInt() * 14).coerceIn(518, 1036)
        val h = ((bitmap.height * scale / 14).roundToInt() * 14).coerceIn(518, 1036)
        val px = IntArray(w * h)
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()

        val n = w * h
        val input = FloatArray(3 * n)
        for (i in 0 until n) {
            input[i] = (((px[i] shr 16) and 255) / 255f - 0.485f) / 0.229f
            input[n + i] = (((px[i] shr 8) and 255) / 255f - 0.456f) / 0.224f
            input[2 * n + i] = ((px[i] and 255) / 255f - 0.406f) / 0.225f
        }
        val out = FloatArray(n)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, h.toLong(), w.toLong())).use { t ->
            session.run(mapOf("image" to t)).use { (it["depth"].get() as OnnxTensor).floatBuffer.get(out) }
        }
        val sorted = out.sortedArray()
        val lo = sorted[(n * 0.005f).toInt()]
        val range = (sorted[(n * 0.995f).toInt()] - lo).coerceAtLeast(1e-5f)
        for (i in out.indices) out[i] = ((out[i] - lo) / range).coerceIn(0f, 1f)
        return Depth(w, h, out)
    }

    override fun close() = session.close()
}
