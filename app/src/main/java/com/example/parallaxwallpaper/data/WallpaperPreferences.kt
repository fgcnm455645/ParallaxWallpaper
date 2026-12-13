package com.example.parallaxwallpaper.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("wallpaper_prefs")

/**
 * Which part of the photo fills the screen. [x],[y] is the photo point (0..1) at the
 * screen centre; [zoom] 1 = the photo just covers the screen.
 */
data class Framing(val x: Float = 0.5f, val y: Float = 0.5f, val zoom: Float = DEFAULT_ZOOM) {

    /** Share of the photo visible across the screen, as (width, height). */
    fun span(imageAspect: Float, screenAspect: Float) = Pair(
        (screenAspect / imageAspect).coerceAtMost(1f) / zoom,
        (imageAspect / screenAspect).coerceAtMost(1f) / zoom,
    )

    /** Keeps the photo covering the whole screen. */
    fun clamped(imageAspect: Float, screenAspect: Float): Framing {
        val safe = copy(zoom = zoom.coerceIn(1f, MAX_ZOOM))
        val (w, h) = safe.span(imageAspect, screenAspect)
        return safe.copy(x = x.coerceIn(w / 2, 1 - w / 2), y = y.coerceIn(h / 2, 1 - h / 2))
    }

    companion object {
        const val DEFAULT_ZOOM = 1 / 0.9f   // leaves a little room for tilt movement
        const val MAX_ZOOM = 5f
    }
}

data class WallpaperSettings(
    val imagePath: String?   = null,
    val parallaxStrength: Float = 0.04f,
    val targetFps: Int       = 60,
    val useNnapi: Boolean    = false,   // hardware-accelerated ONNX inference via NNAPI
    val framing: Framing     = Framing(),
)

class WallpaperPreferences(private val context: Context) {

    companion object {
        private val KEY_IMAGE_PATH        = stringPreferencesKey("image_path")
        private val KEY_PARALLAX_STRENGTH = floatPreferencesKey("parallax_strength")
        private val KEY_TARGET_FPS        = intPreferencesKey("target_fps")
        private val KEY_X                 = floatPreferencesKey("framing_x")
        private val KEY_Y                 = floatPreferencesKey("framing_y")
        private val KEY_ZOOM              = floatPreferencesKey("framing_zoom")
        private val KEY_USE_NNAPI         = intPreferencesKey("use_nnapi")
    }

    val settingsFlow: Flow<WallpaperSettings> = context.dataStore.data.map { prefs ->
        WallpaperSettings(
            imagePath        = prefs[KEY_IMAGE_PATH],
            parallaxStrength = prefs[KEY_PARALLAX_STRENGTH] ?: 0.04f,
            targetFps        = prefs[KEY_TARGET_FPS] ?: 60,
            useNnapi         = (prefs[KEY_USE_NNAPI] ?: 0) != 0,
            framing          = Framing(prefs[KEY_X] ?: 0.5f, prefs[KEY_Y] ?: 0.5f, prefs[KEY_ZOOM] ?: Framing.DEFAULT_ZOOM),
        )
    }

    /** A new photo starts centred. */
    suspend fun setImagePath(path: String) {
        context.dataStore.edit { it[KEY_IMAGE_PATH] = path; it.remove(KEY_X); it.remove(KEY_Y); it.remove(KEY_ZOOM) }
    }
    suspend fun setFraming(f: Framing)             { context.dataStore.edit { it[KEY_X] = f.x; it[KEY_Y] = f.y; it[KEY_ZOOM] = f.zoom } }
    suspend fun setParallaxStrength(value: Float)  { context.dataStore.edit { it[KEY_PARALLAX_STRENGTH] = value } }
    suspend fun setTargetFps(fps: Int)             { context.dataStore.edit { it[KEY_TARGET_FPS] = fps } }
    suspend fun setUseNnapi(enabled: Boolean)      { context.dataStore.edit { it[KEY_USE_NNAPI] = if (enabled) 1 else 0 } }
}
