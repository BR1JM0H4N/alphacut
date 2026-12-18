@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.alphacut.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.alphacut.AppViewModel
import app.alphacut.OutputMode
import app.alphacut.PreviewBg
import app.alphacut.PreviewView
import app.alphacut.RefineParams
import app.alphacut.SizeOption
import app.alphacut.VideoInfo
import app.alphacut.fmtTime
import app.alphacut.outputDims
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(vm: AppViewModel, snack: SnackbarHostState, onExport: () -> Unit) {
    val v = vm.video ?: return
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(v.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = { vm.closeVideo() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onExport,
                icon = { Icon(Icons.Default.PlayArrow, contentDescription = null) },
                text = { Text("Export") }
            )
        },
        snackbarHost = { SnackbarHost(snack) }
    ) { pad ->
        BoxWithConstraints(Modifier.padding(pad).fillMaxSize()) {
            val previewMax = maxHeight * 0.32f
            Column(Modifier.fillMaxSize()) {
                // Pinned: stays visible while the controls below scroll
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    PreviewPane(
                        bitmap = vm.previewBitmap,
                        loading = vm.previewLoading,
                        error = vm.previewError,
                        aspect = v.width.toFloat() / v.height,
                        maxH = previewMax
                    )
                    Timeline(v, vm.position) { vm.updatePosition(it) }
                    ViewSwitch(vm)
                    Spacer(Modifier.height(4.dp))
                }
                HorizontalDivider()
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    if (vm.previewView == PreviewView.CUTOUT) BgChips(vm)
                    RefineCard(vm.params) { vm.updateParams(it) }
                    OutputCard(vm, v)
                    Spacer(Modifier.height(88.dp))
                }
            }
        }
    }
}

@Composable
private fun PreviewPane(bitmap: Bitmap?, loading: Boolean, error: String?, aspect: Float, maxH: Dp) {
    val cs = MaterialTheme.colorScheme
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    val tState = rememberTransformableState { zoom, pan, _ ->
        val ns = (scale * zoom).coerceIn(1f, 8f)
        val mx = box.width * (ns - 1f) / 2f
        val my = box.height * (ns - 1f) / 2f
        offset = if (ns <= 1f) Offset.Zero
        else Offset((offset.x + pan.x).coerceIn(-mx, mx), (offset.y + pan.y).coerceIn(-my, my))
        scale = ns
    }

    Column {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val h = maxOf(160.dp, minOf(maxH, maxWidth / aspect.coerceIn(0.4f, 2.5f)))
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = cs.surfaceContainerHighest,
                modifier = Modifier.fillMaxWidth().height(h)
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .onSizeChanged { box = it }
                        .transformable(tState)
                        .pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = {
                                if (scale > 1f) { scale = 1f; offset = Offset.Zero } else { scale = 3f }
                            })
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (bitmap != null) {
                        val img = remember(bitmap) { bitmap.asImageBitmap() }
                        Image(
                            bitmap = img,
                            contentDescription = "Preview",
                            contentScale = ContentScale.Fit,
                            filterQuality = FilterQuality.Medium,
                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            }
                        )
                    }
                    if (error != null && bitmap == null) {
                        Text(error, color = cs.error, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp))
                    }
                    if (loading) {
                        CircularProgressIndicator(
                            strokeWidth = 3.dp,
                            modifier = Modifier.align(Alignment.TopEnd).padding(14.dp).size(26.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Timeline(v: VideoInfo, position: Float, onChange: (Float) -> Unit) {
    Column {
        Slider(value = position, onValueChange = onChange)
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(fmtTime((position * v.durationUs).toLong()), style = MaterialTheme.typography.labelMedium)
            Text(
                "${v.width}×${v.height} · ${v.fps} fps",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(fmtTime(v.durationUs), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun ViewSwitch(vm: AppViewModel) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        val items = PreviewView.entries
        items.forEachIndexed { i, o ->
            SegmentedButton(
                selected = vm.previewView == o,
                onClick = { vm.updatePreviewView(o) },
                shape = SegmentedButtonDefaults.itemShape(i, items.size)
            ) { Text(o.label, maxLines = 1) }
        }
    }
}

@Composable
private fun BgChips(vm: AppViewModel) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PreviewBg.entries.forEach { b ->
            FilterChip(
                selected = vm.previewBg == b,
                onClick = { vm.updatePreviewBg(b) },
                label = { Text("${b.label} background") }
            )
        }
    }
}

@Composable
private fun RefineCard(p: RefineParams, onChange: (RefineParams) -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Refine edges", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { onChange(RefineParams()) }) { Text("Reset") }
            }
            Text(
                "Tip: pinch the preview to zoom in on edges, double-tap to toggle zoom.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = { onChange(RefineParams(0.9f, 0.25f, 0f, 0.1f, 0.3f)) }, label = { Text("Sharp") })
                AssistChip(onClick = { onChange(RefineParams()) }, label = { Text("Balanced") })
                AssistChip(onClick = { onChange(RefineParams(0.6f, 0.65f, 0f, 0.55f, 0.4f)) }, label = { Text("Soft") })
            }
            RefineSlider("Edge snap", "Pulls the edge onto real edges in the video.",
                p.snap, 0f..1f, pct(p.snap)) { onChange(p.copy(snap = it)) }
            RefineSlider("Smoothness", "Removes zigzag and staircase edges.",
                p.smooth, 0f..1f, pct(p.smooth)) { onChange(p.copy(smooth = it)) }
            RefineSlider("Edge position", "Shrink (left) or grow (right) the cutout.",
                p.shift, -1f..1f, signed(p.shift)) { onChange(p.copy(shift = it)) }
            RefineSlider("Feather", "Softness of the edge transition.",
                p.feather, 0f..1f, pct(p.feather)) { onChange(p.copy(feather = it)) }
            RefineSlider("Stability", "Reduces flicker between frames. Applies when exporting.",
                p.stability, 0f..1f, pct(p.stability)) { onChange(p.copy(stability = it)) }
        }
    }
}

private fun pct(v: Float) = "${(v * 100).roundToInt()}%"
private fun signed(v: Float): String { val x = (v * 100).roundToInt(); return if (x > 0) "+$x" else "$x" }

@Composable
private fun RefineSlider(
    label: String, hint: String, value: Float,
    range: ClosedFloatingPointRange<Float>, display: String, onChange: (Float) -> Unit
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            Text(display, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun OutputCard(vm: AppViewModel, v: VideoInfo) {
    val (ow, oh) = outputDims(v, vm.sizeOption, vm.outputMode)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Output", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val items = OutputMode.entries
                items.forEachIndexed { i, o ->
                    SegmentedButton(
                        selected = vm.outputMode == o,
                        onClick = { vm.updateOutputMode(o) },
                        shape = SegmentedButtonDefaults.itemShape(i, items.size),
                        icon = {}
                    ) { Text(o.label, maxLines = 1) }
                }
            }
            Text(vm.outputMode.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (vm.outputMode != OutputMode.MATTE) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Include sound", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (vm.outputMode == OutputMode.WEBM) "Converted to Opus for WebM" else "Copied from the original, no quality loss",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = vm.includeAudio, onCheckedChange = { vm.updateIncludeAudio(it) })
                }
            }

            Text("Size (longest side, px)", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val items = SizeOption.entries
                items.forEachIndexed { i, o ->
                    SegmentedButton(
                        selected = vm.sizeOption == o,
                        onClick = { vm.updateSizeOption(o) },
                        shape = SegmentedButtonDefaults.itemShape(i, items.size),
                        icon = {}
                    ) { Text(o.label, maxLines = 1) }
                }
            }
            Text(
                "Output: $ow × $oh · ${if (vm.outputMode == OutputMode.WEBM) "VP8 WebM" else "H.264 MP4"}. Smaller sizes export faster.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
