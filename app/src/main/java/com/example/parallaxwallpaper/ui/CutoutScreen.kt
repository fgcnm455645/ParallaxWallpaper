package com.example.parallaxwallpaper.ui

import android.graphics.Bitmap
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.parallaxwallpaper.depth.CutoutMask
import com.example.parallaxwallpaper.wallpaper.SceneLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val Accent = Color(0xFF9E86FF)
private val Soft = Color(0xFFD0BCFF)
private const val RED = 0xA6D32F2F.toInt()

/** Red covers what the app treats as background; the rest is the subject. */
private class Editor(val photo: Bitmap, val mask: CutoutMask, val auto: Float) {
    val overlay: Bitmap = Bitmap.createBitmap(mask.w, mask.h, Bitmap.Config.ARGB_8888)
    private val undo = ArrayDeque<Pair<Float, ByteArray>>()
    var version by mutableIntStateOf(0)
    var steps by mutableIntStateOf(0)

    init { refresh() }

    fun remember() {
        undo.addLast(Pair(mask.cutoff, mask.edits.copyOf()))
        if (undo.size > 20) undo.removeFirst()
        steps = undo.size
    }

    fun undo() {
        val (cutoff, edits) = undo.removeLastOrNull() ?: return
        steps = undo.size
        mask.cutoff = cutoff
        edits.copyInto(mask.edits)
        refresh()
    }

    fun refresh(left: Int = 0, top: Int = 0, right: Int = mask.w, bottom: Int = mask.h) {
        val l = left.coerceIn(0, mask.w); val t = top.coerceIn(0, mask.h)
        val w = right.coerceIn(0, mask.w) - l; val h = bottom.coerceIn(0, mask.h) - t
        if (w > 0 && h > 0) {
            val px = IntArray(w * h) { if (mask.isSubject((t + it / w) * mask.w + l + it % w)) 0 else RED }
            overlay.setPixels(px, 0, w, l, t, w, h)
        }
        version++
    }
}

@Composable
fun CutoutScreen(path: String, useNnapi: Boolean, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var editor by remember { mutableStateOf<Editor?>(null) }
    var busy by remember { mutableStateOf<String?>("Scanning photo…") }
    var error by remember { mutableStateOf<String?>(null) }
    var add by remember { mutableStateOf(true) }
    var brush by remember { mutableFloatStateOf(22f) }          // radius in dp on screen
    var size by remember { mutableStateOf(IntSize.Zero) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var center by remember { mutableStateOf(Offset(0.5f, 0.5f)) } // photo point in the middle of the view
    var finger by remember { mutableStateOf<Offset?>(null) }
    var confirmLeave by remember { mutableStateOf(false) }

    val leave = { if ((editor?.steps ?: 0) > 0) confirmLeave = true else onClose() }
    BackHandler { if (busy != "Applying…") leave() }

    LaunchedEffect(path) {
        val opened = withContext(Dispatchers.Default) {
            runCatching {
                val photo = SceneLoader.loadPhoto(context, path) ?: error("no photo")
                val (mask, auto) = SceneLoader.openCutout(context, path, photo, useNnapi)
                Editor(photo, mask, auto)
            }.onFailure { Log.e("CutoutScreen", "Opening failed", it) }.getOrNull()
        }
        editor = opened
        busy = null
        if (opened == null) error = "Couldn't open this photo. Go back and pick another."
    }

    fun scale(e: Editor) = min(size.width.toFloat() / e.mask.w, size.height.toFloat() / e.mask.h) * zoom
    /** Screen position to layer pixel. */
    fun toLayer(e: Editor, p: Offset) = Offset(
        center.x * e.mask.w + (p.x - size.width / 2f) / scale(e),
        center.y * e.mask.h + (p.y - size.height / 2f) / scale(e)
    )

    fun rescan(e: Editor) {
        val a = toLayer(e, Offset.Zero); val b = toLayer(e, Offset(size.width.toFloat(), size.height.toFloat()))
        val l = max(0, a.x.toInt()); val t = max(0, a.y.toInt())
        val w = min(e.mask.w, b.x.toInt()) - l; val h = min(e.mask.h, b.y.toInt()) - t
        if (w < 32 || h < 32) return
        busy = "Scanning this area…"; error = null
        scope.launch {
            val found = withContext(Dispatchers.Default) {
                runCatching { SceneLoader.scanArea(context, e.photo, e.mask, l, t, w, h, useNnapi) }
                    .onFailure { Log.e("CutoutScreen", "Rescan failed", it) }.getOrNull()
            }
            if (found != null) { e.remember(); e.mask.replace(l, t, w, h, found); e.refresh() }
            else error = "The scan didn't work. Tap Rescan to try again."
            busy = null
        }
    }

    fun save(e: Editor) {
        busy = "Applying…"; error = null
        scope.launch {
            val ok = withContext(Dispatchers.Default) {
                runCatching {
                    SceneLoader.saveCutout(context, path, e.mask, e.auto)
                    SceneLoader.loadScene(context, path, e.photo, useNnapi)
                }.onFailure { Log.e("CutoutScreen", "Saving failed", it) }.isSuccess
            }
            busy = null
            if (ok) onClose() else error = "Couldn't save. Tap Save to try again."
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding()) {
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { size = it }) {
            val e = editor
            if (e != null && size.width > 0) {
                val image = remember(e) { e.photo.asImageBitmap() }
                val overlay = remember(e) { e.overlay.asImageBitmap() }
                Canvas(
                    Modifier.fillMaxSize().pointerInput(e, size, busy == null) {
                        if (busy != null) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            var moving = false
                            var last = down.position
                            val r = with(density) { brush.dp.toPx() }
                            fun paint(from: Offset, to: Offset) {
                                val a = toLayer(e, from); val b = toLayer(e, to); val lr = r / scale(e)
                                val n = (hypot(b.x - a.x, b.y - a.y) / (lr / 3)).toInt() + 1
                                for (i in 1..n) e.mask.dab(a.x + (b.x - a.x) * i / n, a.y + (b.y - a.y) * i / n, lr, add)
                                e.refresh(
                                    (min(a.x, b.x) - lr).toInt() - 1, (min(a.y, b.y) - lr).toInt() - 1,
                                    (max(a.x, b.x) + lr).toInt() + 2, (max(a.y, b.y) + lr).toInt() + 2
                                )
                            }
                            e.remember()
                            finger = last
                            paint(last, last)
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break
                                if (pressed.size >= 2) {
                                    if (!moving) { moving = true; finger = null; e.undo() } // it was a pinch, not a stroke
                                    val c = event.calculateCentroid(); val pan = event.calculatePan()
                                    val before = toLayer(e, c - pan)
                                    zoom = (zoom * event.calculateZoom()).coerceIn(1f, 10f)
                                    val after = toLayer(e, c)
                                    center = Offset(
                                        (center.x + (before.x - after.x) / e.mask.w).coerceIn(0f, 1f),
                                        (center.y + (before.y - after.y) / e.mask.h).coerceIn(0f, 1f)
                                    )
                                } else if (!moving) {
                                    val p = pressed[0].position
                                    if (p != last) { paint(last, p); last = p; finger = p }
                                }
                                event.changes.forEach { it.consume() }
                            }
                            finger = null
                        }
                    }
                ) {
                    e.version
                    val k = scale(e)
                    val at = IntOffset(
                        (this.size.width / 2 - center.x * e.mask.w * k).roundToInt(),
                        (this.size.height / 2 - center.y * e.mask.h * k).roundToInt()
                    )
                    val full = IntSize((e.mask.w * k).roundToInt(), (e.mask.h * k).roundToInt())
                    drawImage(image, dstOffset = at, dstSize = full, filterQuality = FilterQuality.Medium)
                    drawImage(overlay, dstOffset = at, dstSize = full)
                    finger?.let { drawCircle(Color.White, brush.dp.toPx(), it, style = Stroke(2.dp.toPx())) }
                }
            }
            busy?.let {
                Column(
                    Modifier.align(Alignment.Center).background(Color(0xCC1E1E3A), RoundedCornerShape(16.dp)).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = Accent)
                    Text(it, color = Color.White, fontSize = 14.sp)
                }
            }
        }

        val e = editor
        val ready = e != null && busy == null
        Column(
            Modifier.fillMaxWidth().background(Color(0xFF1E1E3A), RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .navigationBarsPadding().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                error ?: "Red is background. Paint what's missing, or zoom in with two fingers and tap Rescan.",
                color = if (error != null) Color(0xFFFFAB91) else Color(0xFFDDDDDD), fontSize = 13.sp, lineHeight = 18.sp
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice("Add subject", add, ready, Modifier.weight(1f)) { add = true }
                Choice("Erase", !add, ready, Modifier.weight(1f)) { add = false }
            }
            LabelledSlider("Brush size", brush, 8f..60f, ready) { brush = it }
            if (e != null) {
                e.version
                var dragging by remember(e) { mutableStateOf(false) }
                val lo = e.auto * 0.3f; val hi = min(0.95f, e.auto * 2.5f)
                LabelledSlider("Amount", hi + lo - e.mask.cutoff.coerceIn(lo, hi), lo..hi, ready, onDone = { dragging = false }) {
                    if (!dragging) { dragging = true; e.remember() }
                    e.mask.cutoff = hi + lo - it
                    e.refresh()
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ e?.let(::rescan) }, Modifier.weight(1f).height(48.dp), enabled = ready) { Text("Rescan", color = tint(ready)) }
                val canUndo = ready && e!!.steps > 0
                TextButton({ e?.undo() }, Modifier.weight(1f).height(48.dp), enabled = canUndo) { Text("Undo", color = tint(canUndo)) }
                TextButton({
                    e?.let { it.remember(); it.mask.cutoff = it.auto; it.mask.edits.fill(0); it.refresh() }
                }, Modifier.weight(1f).height(48.dp), enabled = ready) { Text("Reset", color = tint(ready)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ leave() }, Modifier.weight(1f).height(52.dp), enabled = busy != "Applying…") { Text("Cancel", color = Color.White) }
                Button(
                    { e?.let(::save) }, Modifier.weight(1.6f).height(52.dp), enabled = ready,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6650A4), contentColor = Color.White)
                ) { Text("Save", fontWeight = FontWeight.SemiBold) }
            }
        }
    }

    if (confirmLeave) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        title = { Text("Discard changes?") },
        text = { Text("Your cutout fixes haven't been saved.") },
        confirmButton = { TextButton({ confirmLeave = false; onClose() }) { Text("Discard") } },
        dismissButton = { TextButton({ confirmLeave = false }) { Text("Keep editing") } }
    )
}

private fun tint(enabled: Boolean) = if (enabled) Soft else Color(0xFF66667A)

@Composable
private fun Choice(text: String, selected: Boolean, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick, modifier.height(48.dp), enabled = enabled,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) Color(0xFF6650A4) else Color.Transparent,
            contentColor = if (selected) Color.White else Color(0xFFBBBBCC)
        )
    ) { Text(text) }
}

@Composable
private fun LabelledSlider(
    label: String, value: Float, range: ClosedFloatingPointRange<Float>, enabled: Boolean,
    onDone: () -> Unit = {}, onChange: (Float) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color(0xFFBBBBCC), fontSize = 12.sp, modifier = Modifier.width(76.dp))
        Slider(
            value, onChange, Modifier.weight(1f), enabled = enabled, valueRange = range, onValueChangeFinished = onDone,
            colors = SliderDefaults.colors(thumbColor = Soft, activeTrackColor = Color(0xFF6650A4))
        )
    }
}
