package com.example.parallaxwallpaper.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.parallaxwallpaper.data.Framing
import com.example.parallaxwallpaper.wallpaper.SceneLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Full-screen editor: the photo is shown exactly as the wallpaper will frame it. */
@Composable
fun PositionScreen(path: String, initial: Framing, onSave: (Framing) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    var framing by remember { mutableStateOf(initial) }
    var size by remember { mutableStateOf(IntSize.Zero) }

    BackHandler(onBack = onCancel)
    LaunchedEffect(path) {
        photo = withContext(Dispatchers.IO) { runCatching { SceneLoader.loadPhoto(context, path) }.getOrNull() }
        failed = photo == null
    }

    Box(Modifier.fillMaxSize().background(Color.Black).onSizeChanged { size = it }) {
        val bitmap = photo
        if (bitmap == null) {
            if (failed) Text("Couldn't open this photo. Go back and pick another.", color = Color.White,
                modifier = Modifier.align(Alignment.Center).padding(32.dp))
            else CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color(0xFF9E86FF))
        } else if (size.width > 0 && size.height > 0) {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            val imageAspect = bitmap.width.toFloat() / bitmap.height
            val screenAspect = size.width.toFloat() / size.height

            Canvas(
                Modifier.fillMaxSize().pointerInput(bitmap, size) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val old = framing.clamped(imageAspect, screenAspect)
                        val next = old.copy(zoom = (old.zoom * zoom).coerceIn(1f, Framing.MAX_ZOOM))
                        val (ow, oh) = old.span(imageAspect, screenAspect)
                        val (nw, nh) = next.span(imageAspect, screenAspect)
                        // Keep the point between the fingers in place, then follow the drag.
                        val cx = centroid.x / size.width - 0.5f
                        val cy = centroid.y / size.height - 0.5f
                        framing = next.copy(
                            x = old.x + cx * (ow - nw) - pan.x / size.width * nw,
                            y = old.y + cy * (oh - nh) - pan.y / size.height * nh,
                        ).clamped(imageAspect, screenAspect)
                    }
                }
            ) {
                val view = framing.clamped(imageAspect, screenAspect)
                val (w, h) = view.span(imageAspect, screenAspect)
                val fullW = this.size.width / w
                val fullH = this.size.height / h
                drawImage(
                    image,
                    dstOffset = IntOffset(
                        (this.size.width / 2 - view.x * fullW).roundToInt(),
                        (this.size.height / 2 - view.y * fullH).roundToInt()
                    ),
                    dstSize = IntSize(fullW.roundToInt(), fullH.roundToInt()),
                    filterQuality = FilterQuality.Medium
                )
            }
        }

        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 48.dp, bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("Drag to move. Pinch to zoom.", color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onCancel, modifier = Modifier.weight(1f).height(52.dp)) {
                    Text("Cancel", color = Color.White)
                }
                TextButton(onClick = { framing = Framing() }, enabled = photo != null,
                    modifier = Modifier.weight(1f).height(52.dp)) {
                    Text("Reset", color = Color.White)
                }
                Button(
                    onClick = {
                        photo?.let {
                            onSave(framing.clamped(it.width.toFloat() / it.height, size.width.toFloat() / size.height))
                        }
                    },
                    enabled = photo != null,
                    modifier = Modifier.weight(1.3f).height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6650A4), contentColor = Color.White)
                ) { Text("Save", fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}
