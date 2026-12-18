package app.alphacut.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import app.alphacut.AppViewModel
import app.alphacut.ExportState
import app.alphacut.Viewing
import app.alphacut.fmtSize
import app.alphacut.openFile
import app.alphacut.shareFile

@Composable
fun AlphaCutApp(vm: AppViewModel = viewModel()) {
    val ctx = LocalContext.current
    val snack = remember { SnackbarHostState() }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshAccess() }

    LaunchedEffect(vm.message) {
        val m = vm.message
        if (m != null) {
            snack.showSnackbar(m)
            vm.clearMessage()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.pickVideo(uri)
    }
    val pickVideo = {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }
    val openAccess = {
        ctx.startActivity(
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${ctx.packageName}")
            )
        )
    }

    val exportState = vm.export
    val exporting = exportState is ExportState.Running
    val view = LocalView.current
    DisposableEffect(exporting) {
        view.keepScreenOn = exporting
        onDispose { view.keepScreenOn = false }
    }

    BackHandler(enabled = vm.video != null && !exporting) { vm.closeVideo() }

    Crossfade(targetState = vm.video != null, label = "screen") { hasVideo ->
        if (hasVideo) {
            EditorScreen(
                vm = vm,
                snack = snack,
                onExport = { if (vm.hasAccess) vm.startExport() else openAccess() }
            )
        } else {
            HomeScreen(vm = vm, snack = snack, onPick = { pickVideo() }, onGrant = { openAccess() })
        }
    }

    when (exportState) {
        is ExportState.Running -> ExportDialog(exportState, onCancel = { vm.cancelExport() })
        is ExportState.Failed -> AlertDialog(
            onDismissRequest = { vm.dismissExportError() },
            title = { Text("Export failed") },
            text = { Text(exportState.message) },
            confirmButton = { TextButton(onClick = { vm.dismissExportError() }) { Text("OK") } }
        )
        ExportState.Idle -> {}
    }

    vm.viewing?.let { v ->
        ResultDialog(
            v = v,
            onClose = { vm.closeViewing() },
            onShare = { shareFile(ctx, v.file) },
            onOpen = { openFile(ctx, v.file) }
        )
    }

    vm.pendingDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { vm.askDelete(null) },
            title = { Text("Delete this export?") },
            text = { Text(f.name) },
            confirmButton = { TextButton(onClick = { vm.confirmDelete() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { vm.askDelete(null) }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun ExportDialog(state: ExportState.Running, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Exporting…") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.total > 0 && state.frame > 0) {
                    val frac = (state.frame.toFloat() / state.total).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(if (state.phase.isNotEmpty()) state.phase else "Frame ${state.frame} of ~${state.total}")
                Text(
                    "${state.elapsedMs / 1000} s elapsed. Keep the app open until it finishes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = { TextButton(onClick = onCancel) { Text("Cancel") } }
    )
}

@Composable
private fun ResultDialog(v: Viewing, onClose: () -> Unit, onShare: () -> Unit, onOpen: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 6.dp,
            modifier = Modifier.padding(16.dp).fillMaxWidth()
        ) {
            Column(
                Modifier.padding(20.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    if (v.seconds != null) "Export finished" else "Preview",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    v.file.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val sub = buildString {
                    append(fmtSize(v.file.length()))
                    if (v.seconds != null) append(" · took ${"%.1f".format(v.seconds)} s")
                    append(" · saved in Movies/AlphaCut")
                }
                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (v.note != null) {
                    Text(v.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (v.file.extension.equals("webm", true)) {
                    Text(
                        "This player shows the colour layer only. The transparency shows in Chrome, OBS and ffmpeg-based tools.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                AndroidView(
                    factory = { c ->
                        VideoView(c).apply {
                            setVideoPath(v.file.path)
                            setOnPreparedListener { mp -> mp.isLooping = true; start() }
                            setOnClickListener { if (isPlaying) pause() else start() }
                        }
                    },
                    onRelease = { it.stopPlayback() },
                    modifier = Modifier.fillMaxWidth().height(320.dp)
                )
                Text(
                    "Tap the video to pause or play.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    TextButton(onClick = onShare) { Text("Share") }
                    TextButton(onClick = onOpen) { Text("Open with…") }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = onClose) { Text("Done") }
                }
            }
        }
    }
}
