# ParallaxWallpaper

An Android live wallpaper that uses **Depth Anything V2** (ONNX, quantized) to estimate per-pixel depth from any photo, cuts the subject out, fills in the background behind it, and slides the two layers as you tilt the phone (**OpenGL ES**). Everything runs on the device; the app has no internet permission.

## Architecture

```
Photo → DepthEstimator (ONNX Runtime) → depth map → SceneBuilder → subject + background layers
                                                                          ↓
Gyroscope → GyroscopeSmoother → tilt offset ───────────────→ ParallaxEngine (OpenGL ES)
                                                                          ↓
                                                       ParallaxWallpaperService (WallpaperService)
```

| Component | File | Description |
|---|---|---|
| Depth pipeline | `depth/DepthEstimator.kt` | ONNX Runtime, keeps the photo's aspect ratio (518 px short side), optional NNAPI |
| Layers | `depth/SceneBuilder.kt` | Picks the subject/background split, soft cutout that follows photo edges, background fill |
| Cutout corrections | `depth/CutoutMask.kt` | Edge-aware brush strokes and rescanned areas |
| Upscaler | `depth/Upscaler.kt` | Lanczos enlarging for small photos |
| Loading and cache | `wallpaper/SceneLoader.kt` | Builds the layers once per photo and keeps them on disk |
| Sensor smoother | `sensor/GyroscopeSmoother.kt` | Integration + low-pass filter + centering decay |
| GL renderer | `wallpaper/ParallaxEngine.kt` | EGL14 context, draws background then subject, each shifted by its own depth |
| Wallpaper service | `wallpaper/ParallaxWallpaperService.kt` | Dedicated render `HandlerThread`, coroutine-based loading |
| Setup UI | `ui/SetupScreen.kt` | Photo picker, strength slider, fps selector, NNAPI toggle |
| Position editor | `ui/PositionScreen.kt` | Drag and pinch to frame the photo |
| Cutout editor | `ui/CutoutScreen.kt` | Add/erase brush, amount slider, rescan, undo |

## Model

**depthanythingv2-vits-dynamic-quant.onnx** – Depth Anything V2 ViT-Small, INT8 quantized (~26 MB).  
Source: [combatwombat/tiefling](https://github.com/combatwombat/tiefling/tree/main/site/public/models)

## Quick start

### 1 — Clone and get the model

```powershell
# Windows
git clone <your-repo-url>
cd ParallaxWallpaper
powershell -ExecutionPolicy Bypass -File scripts/download_model.ps1
```

```bash
# Mac / Linux
git clone <your-repo-url> && cd ParallaxWallpaper
bash scripts/download_model.sh
```

The script downloads the model directly from the tiefling GitHub repo and places it in  
`app/src/main/assets/depthanythingv2-vits-dynamic-quant.onnx`.

### 2 — Build

Open in **Android Studio Ladybug** (or later) and click **Run**, or:

```bash
./gradlew installDebug
```

Requirements: Android SDK 35, JDK 17, device/emulator API 28+.

### 3 — Set the wallpaper

1. Launch the app.
2. Tap the image area to pick a photo.
3. Drag and pinch to position it, then tap **Save**.
4. If part of the subject is missing, tap **Fix cutout** to paint it in, or zoom in and tap **Rescan**.
5. Adjust parallax strength and frame rate.
6. Tap **Set as Live Wallpaper** — this opens the Android wallpaper picker.
7. Confirm. Tilt your phone to see the parallax effect.

> Layers are built once per photo and saved, so the wallpaper starts straight away afterwards.

## Dependencies

| Library | Version | Purpose |
|---|---|---|
| ONNX Runtime Android | 1.22.0 | Depth model inference |
| Jetpack Compose BOM | 2024.09.03 | Setup UI |
| DataStore Preferences | 1.1.1 | Persistent settings |
| Coil | 2.7.0 | Image preview |
| Kotlin Coroutines | 1.9.0 | Async depth estimation |

## How the parallax shader works

Depth is 1 = near, 0 = far. Each layer looks up its own smooth depth and slides by it:

```glsl
vec2 slide(vec2 uv, vec4 pick) {
    vec2 p = uv;
    for (int i = 0; i < 4; i++) p = uv + uOffset * (depthAt(p, pick) - 0.5);
    return mirrorUv(p);
}
```

The background is drawn first and the subject cutout is blended on top. Because the area behind the subject
has been filled in, the outline doesn't tear or stretch when the layers move apart.

## Gyroscope smoother

1. Integrate raw angular velocity (rad/s × Δt) → angle (degrees)  
2. Clamp to ±12°  
3. Apply centering decay (`rawAngle *= 0.97`) each sample to prevent long-term drift  
4. Exponential low-pass filter (α = 0.18) to remove jitter  
5. Normalize to [−1, 1] for the shader uniform
