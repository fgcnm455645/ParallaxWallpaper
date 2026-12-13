package com.example.parallaxwallpaper.wallpaper

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import com.example.parallaxwallpaper.data.WallpaperPreferences
import com.example.parallaxwallpaper.depth.DepthEstimator
import com.example.parallaxwallpaper.depth.Scene
import com.example.parallaxwallpaper.sensor.GyroscopeSmoother
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ParallaxWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = DepthEngine()

    inner class DepthEngine : Engine() {
        // Every GL call and every field below up to `scope` is used on this thread only.
        private val renderThread = HandlerThread("ParallaxRender").apply { start() }
        private val render = Handler(renderThread.looper)
        private val gl = ParallaxEngine()
        private var ready = false
        private var shown = false
        private var fps = 60
        private var loadedKey: String? = null

        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val gyro by lazy { GyroscopeSmoother(this@ParallaxWallpaperService) }
        private val prefs by lazy { WallpaperPreferences(this@ParallaxWallpaperService) }
        private val frame = Runnable { drawFrame() }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
            super.onSurfaceChanged(holder, format, w, h)
            render.post {
                if (ready) gl.onSurfaceChanged(w, h)
                else { gl.init(holder.surface, w, h); ready = true; loadedKey = null; load() }
                drawFrame()
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            // The surface is gone once this returns, so wait for GL to let go of it.
            val done = CountDownLatch(1)
            render.post {
                render.removeCallbacks(frame)
                if (ready) { ready = false; gl.release() }
                done.countDown()
            }
            done.await(2, TimeUnit.SECONDS)
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            if (visible) gyro.start() else gyro.stop()
            render.post {
                shown = visible
                if (visible) load()   // picks up a new photo or changed settings
                drawFrame()
            }
        }

        /** Reads settings and, if the photo changed, loads it and its layers. */
        private fun load() {
            scope.launch {
                try {
                    val s = prefs.settingsFlow.first()
                    val path = s.imagePath ?: return@launch
                    val key = "$path:${File(path).lastModified()}:${SceneLoader.cutoutStamp(this@ParallaxWallpaperService)}"
                    render.post { gl.parallaxStrength = s.parallaxStrength; gl.framing = s.framing; fps = s.targetFps }
                    render.post { if (ready && loadedKey != key) { loadedKey = key; loadPhoto(path, key, s.useNnapi) } }
                } catch (e: Exception) { Log.e(TAG, "Loading settings failed", e) }
            }
        }

        private fun loadPhoto(path: String, key: String, nnapi: Boolean) {
            scope.launch {
                try {
                    val photo: Bitmap = SceneLoader.loadPhoto(this@ParallaxWallpaperService, path) ?: return@launch
                    render.post { if (ready && loadedKey == key) { gl.uploadImage(photo); drawFrame() } }
                    if (DepthEstimator.isModelPresent(this@ParallaxWallpaperService)) {
                        val scene: Scene = SceneLoader.loadScene(this@ParallaxWallpaperService, path, photo, nnapi)
                        render.post { if (ready && loadedKey == key) { gl.uploadScene(scene); drawFrame() } }
                    }
                    render.post { photo.recycle() }
                } catch (e: Throwable) { Log.e(TAG, "Loading photo failed", e) }
            }
        }

        private fun drawFrame() {
            render.removeCallbacks(frame)
            if (!ready) return
            val t = gyro.currentTilt
            gl.draw(t.x, t.y)
            if (shown) render.postDelayed(frame, 1000L / fps)
        }

        override fun onDestroy() {
            super.onDestroy()
            scope.cancel()
            gyro.stop()
            renderThread.quitSafely()
        }
    }

    private companion object { const val TAG = "ParallaxWallpaper" }
}
