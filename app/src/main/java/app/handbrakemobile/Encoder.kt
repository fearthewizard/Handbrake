package app.handbrakemobile

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class VideoInfo(
    val uri: Uri, val name: String, val width: Int, val height: Int,
    val fps: Float, val bitrate: Long, val durationMs: Long, val sizeBytes: Long,
)

enum class Codec(val label: String, val mime: String, val efficiency: Double) {
    H264("H.264 (compatible)", MimeTypes.VIDEO_H264, 1.0),
    HEVC("H.265 (smaller)", MimeTypes.VIDEO_H265, 0.65),
}

/** HandBrake-style presets. RF values follow HandBrake's "Adjusting quality" docs
 *  (x264/x265: 480p 18-22, 720p 19-23, 1080p 20-24, 2160p 22-28). Lower RF = higher quality. */
data class Preset(val name: String, val maxHeight: Int?, val rf: Int, val codec: Codec)

object Presets {
    val all = listOf(
        Preset("Very Fast 480p", 480, 22, Codec.H264),
        Preset("Fast 720p", 720, 21, Codec.H264),
        Preset("Fast 1080p", 1080, 22, Codec.H264),
        Preset("HQ 1080p", 1080, 20, Codec.H264),
        Preset("Tiny HEVC 720p", 720, 24, Codec.HEVC),
        Preset("Super HQ (original size)", null, 18, Codec.HEVC),
    )
}

data class Plan(val outW: Int, val outH: Int, val videoBps: Int, val audioBps: Int, val codec: Codec, val scale: Boolean)

/** Hardware MediaCodec has no x264-style CRF, so RF is mapped to a bitrate:
 *  bits-per-pixel halves every +6 RF (the x264 rule of thumb), and the result is capped
 *  below the source bitrate so a "compression" never makes the file bigger. */
fun makePlan(info: VideoInfo, maxHeight: Int?, rf: Int, codec: Codec, audioKbps: Int): Plan {
    var w = info.width
    var h = info.height
    var scale = false
    if (maxHeight != null && h > maxHeight) {
        w = ((info.width.toDouble() * maxHeight / info.height) / 2).roundToInt() * 2
        h = maxHeight
        scale = true
    }
    val fps = min(info.fps, 30f).toDouble()
    val bpp = 0.075 * 2.0.pow((22 - rf) / 6.0) * codec.efficiency
    var bps = (w * h * fps * bpp).toLong()
    if (info.bitrate > 0) bps = min(bps, (info.bitrate * 0.85).toLong())
    bps = bps.coerceAtLeast(300_000)
    return Plan(w, h, bps.toInt(), audioKbps * 1000, codec, scale)
}

fun estimateBytes(plan: Plan, durationMs: Long): Long =
    (plan.videoBps + plan.audioBps) / 8 * (durationMs / 1000)

fun readInfo(ctx: Context, uri: Uri): VideoInfo {
    val r = MediaMetadataRetriever()
    r.setDataSource(ctx, uri)
    fun s(k: Int) = r.extractMetadata(k)
    var w = s(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
    var h = s(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
    val rot = s(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
    val fps = s(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 30f
    val br = s(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
    val dur = s(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
    r.release()
    var name = "video"
    var size = 0L
    ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
            c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
        }
    }
    return VideoInfo(uri, name, w, h, fps, br, dur, size)
}

/** Must be called on the main thread. Returns the running Transformer. */
fun startExport(
    ctx: Context, info: VideoInfo, plan: Plan, out: File,
    onDone: (ExportResult) -> Unit, onError: (ExportException) -> Unit,
): Transformer {
    val encoderFactory = DefaultEncoderFactory.Builder(ctx)
        .setRequestedVideoEncoderSettings(
            VideoEncoderSettings.Builder()
                .setBitrate(plan.videoBps)
                .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                .build()
        )
        .setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(plan.audioBps).build())
        .setEnableFallback(true)
        .build()

    val transformer = Transformer.Builder(ctx)
        .setVideoMimeType(plan.codec.mime)
        .setAudioMimeType(MimeTypes.AUDIO_AAC)
        .setEncoderFactory(encoderFactory)
        .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) = onDone(exportResult)
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) =
                onError(exportException)
        })
        .build()

    val videoEffects = if (plan.scale) listOf(Presentation.createForHeight(plan.outH)) else emptyList()
    val item = EditedMediaItem.Builder(MediaItem.fromUri(info.uri))
        .setEffects(Effects(emptyList(), videoEffects))
        .build()
    out.delete()
    transformer.start(item, out.absolutePath)
    return transformer
}

/** Copies the finished file to Movies/HandBrakeMobile (no storage permission needed on API 29+). */
fun saveToGallery(ctx: Context, file: File, displayName: String): Uri? {
    val values = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HandBrakeMobile")
        put(MediaStore.Video.Media.IS_PENDING, 1)
    }
    val resolver = ctx.contentResolver
    val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
    resolver.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } }
    values.clear()
    values.put(MediaStore.Video.Media.IS_PENDING, 0)
    resolver.update(uri, values, null, null)
    return uri
}
