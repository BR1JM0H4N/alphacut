package app.alphacut

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.alphacut.engine.PreviewEngine
import app.alphacut.engine.VideoExporter
import app.alphacut.engine.VideoUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val app: Application get() = getApplication()
    private val engine = PreviewEngine(application)
    private var currentFrame: PreviewEngine.Frame? = null
    private var frameJob: Job? = null
    private var renderJob: Job? = null
    private var exportJob: Job? = null

    var video by mutableStateOf<VideoInfo?>(null)
        private set
    var position by mutableFloatStateOf(0.15f)
        private set
    var params by mutableStateOf(RefineParams())
        private set
    var outputMode by mutableStateOf(OutputMode.MATTE)
        private set
    var sizeOption by mutableStateOf(SizeOption.ORIGINAL)
        private set
    var includeAudio by mutableStateOf(true)
        private set
    var previewView by mutableStateOf(PreviewView.CUTOUT)
        private set
    var previewBg by mutableStateOf(PreviewBg.CHECKER)
        private set
    var previewBitmap by mutableStateOf<Bitmap?>(null)
        private set
    var previewLoading by mutableStateOf(false)
        private set
    var previewError by mutableStateOf<String?>(null)
        private set
    var export by mutableStateOf<ExportState>(ExportState.Idle)
        private set
    var recent by mutableStateOf<List<File>>(emptyList())
        private set
    var viewing by mutableStateOf<Viewing?>(null)
        private set
    var pendingDelete by mutableStateOf<File?>(null)
        private set
    var hasAccess by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    init {
        refreshAccess()
    }

    fun refreshAccess() {
        hasAccess = Environment.isExternalStorageManager()
        loadRecent()
    }

    fun clearMessage() { message = null }

    private fun loadRecent() {
        viewModelScope.launch(Dispatchers.IO) {
            val list = outputDir().listFiles { f -> f.isFile && (f.extension.equals("mp4", true) || f.extension.equals("webm", true)) }
                ?.sortedByDescending { it.lastModified() } ?: emptyList()
            withContext(Dispatchers.Main) { recent = list }
        }
    }

    // ---------------- video & preview ----------------

    fun pickVideo(uri: Uri) {
        viewModelScope.launch {
            try {
                val info = withContext(Dispatchers.IO) { VideoUtil.read(app, uri) }
                video = info
                position = 0.15f
                previewBitmap = null
                currentFrame = null
                previewError = null
                requestFrame(0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                message = "Can't open this video: ${e.message ?: "unsupported format"}"
            }
        }
    }

    fun closeVideo() {
        frameJob?.cancel()
        renderJob?.cancel()
        video = null
        previewBitmap = null
        currentFrame = null
    }

    fun updatePosition(f: Float) { position = f; requestFrame() }
    fun updateParams(p: RefineParams) { params = p; requestRender() }
    fun updatePreviewView(v: PreviewView) { previewView = v; requestRender(0) }
    fun updatePreviewBg(b: PreviewBg) { previewBg = b; requestRender(0) }
    fun updateOutputMode(m: OutputMode) { outputMode = m }
    fun updateSizeOption(s: SizeOption) { sizeOption = s }
    fun updateIncludeAudio(b: Boolean) { includeAudio = b }

    private fun requestFrame(delayMs: Long = 150) {
        val v = video ?: return
        frameJob?.cancel()
        frameJob = viewModelScope.launch {
            delay(delayMs)
            previewLoading = true
            try {
                val t = (position * v.durationUs).toLong().coerceIn(0L, maxOf(0L, v.durationUs - 1))
                val f = engine.loadFrame(v, t)
                currentFrame = f
                previewError = null
                requestRender(0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                previewError = e.message ?: "Could not read this frame"
            } finally {
                previewLoading = false
            }
        }
    }

    private fun requestRender(delayMs: Long = 20) {
        val f = currentFrame ?: return
        val p = params
        val vw = previewView
        val bg = previewBg
        renderJob?.cancel()
        renderJob = viewModelScope.launch {
            delay(delayMs)
            try {
                previewBitmap = engine.render(f, p, vw, bg)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                previewError = e.message ?: "Preview failed"
            }
        }
    }

    // ---------------- export ----------------

    fun startExport() {
        val v = video ?: return
        if (!Environment.isExternalStorageManager()) {
            message = "Allow file access first"
            return
        }
        val mode = outputMode
        val size = sizeOption
        val p = params
        val audio = includeAudio
        var phase = ""
        export = ExportState.Running(0, (v.durationUs / 1_000_000.0 * v.fps).toInt(), 0)
        exportJob = viewModelScope.launch(Dispatchers.Default) {
            val t0 = System.currentTimeMillis()
            try {
                val r = VideoExporter.export(
                    app, v, mode, size, p, audio,
                    onPhase = { ph ->
                        phase = ph
                        val cur = export
                        if (cur is ExportState.Running) export = cur.copy(phase = ph)
                    },
                    onProgress = { fr, total, el -> export = ExportState.Running(fr, total, el, phase) }
                )
                viewing = Viewing(r.file, (System.currentTimeMillis() - t0) / 1000.0, r.note)
                export = ExportState.Idle
                loadRecent()
            } catch (e: CancellationException) {
                export = ExportState.Idle
                throw e
            } catch (e: Throwable) {
                export = ExportState.Failed(e.message ?: e.toString())
            }
        }
    }

    fun cancelExport() { exportJob?.cancel() }
    fun dismissExportError() { export = ExportState.Idle }

    // ---------------- files ----------------

    fun view(f: File) { viewing = Viewing(f, null) }
    fun closeViewing() { viewing = null }
    fun askDelete(f: File?) { pendingDelete = f }

    fun confirmDelete() {
        val f = pendingDelete ?: return
        pendingDelete = null
        viewModelScope.launch(Dispatchers.IO) {
            f.delete()
            withContext(Dispatchers.Main) { loadRecent() }
        }
    }

    override fun onCleared() {
        engine.close()
        super.onCleared()
    }
}
