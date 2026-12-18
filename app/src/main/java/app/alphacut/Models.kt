package app.alphacut

import android.net.Uri
import java.io.File

enum class OutputMode(val label: String, val hint: String, val prefix: String, val ext: String) {
    MATTE("Matte", "Black & white alpha video (MP4, no sound). White is the subject.", "matte", "mp4"),
    GREEN("Green", "Subject over pure green, with sound. Ready for chroma keying.", "green", "mp4"),
    PACKED("Packed", "Original on the left, matte on the right, with sound.", "packed", "mp4"),
    WEBM("WebM", "Transparent VP8 WebM with sound. Plays in Chrome, OBS and ffmpeg tools. Slower to export.", "alpha", "webm")
}

enum class SizeOption(val label: String, val maxSide: Int) {
    ORIGINAL("Original", Int.MAX_VALUE),
    S1920("1920", 1920),
    S1280("1280", 1280),
    S720("720", 720)
}

enum class PreviewView(val label: String) { CUTOUT("Cutout"), MATTE("Matte"), ORIGINAL("Original") }

enum class PreviewBg(val label: String) { CHECKER("Checker"), GREEN("Green"), BLACK("Black"), WHITE("White") }

/** All values 0..1 except [shift] which is -1..1. */
data class RefineParams(
    val snap: Float = 0.7f,       // pull the edge onto real image edges (guided filter blend)
    val smooth: Float = 0.4f,     // blur the coarse mask first: removes staircase / zigzag
    val shift: Float = 0f,        // shrink (-) or grow (+) the cutout
    val feather: Float = 0.3f,    // softness of the final edge
    val stability: Float = 0.3f   // temporal smoothing across frames (export)
)

/** Dimensions are upright (rotation already applied). */
data class VideoInfo(
    val uri: Uri,
    val name: String,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val durationUs: Long,
    val fps: Int
)

sealed interface ExportState {
    data object Idle : ExportState
    data class Running(val frame: Int, val total: Int, val elapsedMs: Long, val phase: String = "") : ExportState
    data class Failed(val message: String) : ExportState
}

data class Viewing(val file: File, val seconds: Double?, val note: String? = null)

data class ExportResult(val file: File, val note: String?)
