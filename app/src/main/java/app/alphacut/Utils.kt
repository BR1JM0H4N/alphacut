package app.alphacut

import android.content.Context
import android.content.Intent
import android.os.Environment
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

fun outputDir(): File =
    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "AlphaCut")

fun fmtTime(us: Long): String {
    val s = us / 1_000_000.0
    val m = (s / 60).toInt()
    return String.format(Locale.US, "%d:%04.1f", m, s - m * 60)
}

fun fmtSize(bytes: Long): String =
    if (bytes >= 1_000_000) String.format(Locale.US, "%.1f MB", bytes / 1e6)
    else String.format(Locale.US, "%d KB", bytes / 1000)

fun outputDims(info: VideoInfo, size: SizeOption, mode: OutputMode): Pair<Int, Int> {
    val s = min(1f, size.maxSide.toFloat() / max(info.width, info.height))
    val w = (info.width * s).toInt() and -2
    val h = (info.height * s).toInt() and -2
    return (if (mode == OutputMode.PACKED) w * 2 else w) to h
}

fun mimeFor(f: File) = if (f.extension.equals("webm", true)) "video/webm" else "video/mp4"

private fun uriFor(ctx: Context, f: File) =
    FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)

fun shareFile(ctx: Context, f: File) {
    val i = Intent(Intent.ACTION_SEND).apply {
        type = mimeFor(f)
        putExtra(Intent.EXTRA_STREAM, uriFor(ctx, f))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(i, "Share video"))
}

fun openFile(ctx: Context, f: File) {
    val i = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uriFor(ctx, f), mimeFor(f))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(i, "Open with"))
}
