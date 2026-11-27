package org.schabi.newpipe.util.image

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.util.Log

/** A blurred-region decision captured at a specific point in a video. */
data class SensitiveFrame(
    val timeMs: Long,
    val regions: List<NormalizedRect>,
    val fullFrame: Boolean
)

/** Timeline returned by a pre-scan, including the source video dimensions. */
data class VideoScanResult(
    val width: Int,
    val height: Int,
    val frames: List<SensitiveFrame>
)

/**
 * Runs the slow on-device models over a video before playback starts.
 *
 * The result is a small timeline of face/body regions. During playback the
 * player only needs to blur those regions; no gender or NSFW inference runs on
 * the playback thread.
 */
object VideoSensitiveContentPreScanner {
    private const val TAG = "SensitiveContent"

    // MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT (API 28) as a literal for SDK compatibility.
    private const val METADATA_KEY_VIDEO_FRAME_COUNT = 32
    private const val DEFAULT_FRAME_INTERVAL_MS = 33L
    private const val LOG_EVERY_FRAMES = 50

    fun scan(
        context: Context,
        url: String,
        headers: Map<String, String>?,
        durationMs: Long,
        mode: String
    ): VideoScanResult {
        if (!SensitiveContent.requiresAiModels(mode)) return VideoScanResult(0, 0, emptyList())

        val retriever = MediaMetadataRetriever()
        return runCatching {
            retriever.setDataSource(url, headers.orEmpty())
            val duration = durationMs.takeIf { it > 0 }
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                ?: 0L
            if (duration <= 0L) return@runCatching VideoScanResult(0, 0, emptyList())

            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val frameCount = retriever
                .extractMetadata(METADATA_KEY_VIDEO_FRAME_COUNT)
                ?.toLongOrNull()
                ?.takeIf { it > 0 }
            val intervalMs = if (frameCount == null) {
                DEFAULT_FRAME_INTERVAL_MS
            } else {
                (duration / frameCount).coerceAtLeast(1L)
            }
            val frames = ArrayList<SensitiveFrame>()
            val startedAt = SystemClock.elapsedRealtime()
            var positionMs = 0L
            while (positionMs < duration) {
                val bitmap = retriever.getFrameAtTime(
                    positionMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST
                )
                if (bitmap != null) {
                    frames += detectFrame(context, bitmap, mode, positionMs)
                    bitmap.recycle()
                }
                if (frames.size % LOG_EVERY_FRAMES == 0) {
                    Log.i(TAG, "Pre-scan ${frames.size} frames at ${positionMs}ms")
                }
                positionMs += intervalMs
            }
            Log.i(
                TAG,
                "Pre-scanned ${frames.size} frames in ${SystemClock.elapsedRealtime() - startedAt}ms"
            )
            VideoScanResult(width, height, frames)
        }.onFailure { Log.w(TAG, "Video pre-scan failed", it) }
            .getOrDefault(VideoScanResult(0, 0, emptyList()))
            .also { runCatching { retriever.release() } }
    }

    private fun detectFrame(
        context: Context,
        bitmap: Bitmap,
        mode: String,
        timeMs: Long
    ): SensitiveFrame {
        val explicit = (OnDeviceContentClassifier.nsfwScore(context, bitmap) ?: 0f) >=
            SensitiveContent.NSFW_THRESHOLD
        if (explicit) return SensitiveFrame(timeMs, emptyList(), true)

        if (mode != SensitiveContent.NSFW_AND_WOMEN) {
            return SensitiveFrame(timeMs, emptyList(), false)
        }
        return SensitiveFrame(timeMs, OnDeviceContentClassifier.femaleFaceRegions(context, bitmap), false)
    }

    /** Returns the regions to blur at [positionMs], interpolating between samples. */
    fun frameAt(frames: List<SensitiveFrame>, positionMs: Long): SensitiveFrame? {
        if (frames.isEmpty()) return null
        if (positionMs <= frames.first().timeMs) return frames.first()

        for (index in 1 until frames.size) {
            val previous = frames[index - 1]
            val current = frames[index]
            if (positionMs > current.timeMs) continue
            if (previous.fullFrame || current.fullFrame) {
                return if (positionMs - previous.timeMs <= current.timeMs - positionMs) {
                    previous
                } else {
                    current
                }
            }
            if (previous.regions.size != current.regions.size || previous.regions.isEmpty()) {
                return previous
            }
            val progress = (positionMs - previous.timeMs).toFloat() /
                (current.timeMs - previous.timeMs).toFloat().coerceAtLeast(1f)
            val regions = previous.regions.zip(current.regions) { left, right ->
                NormalizedRect(
                    left.left + (right.left - left.left) * progress,
                    left.top + (right.top - left.top) * progress,
                    left.right + (right.right - left.right) * progress,
                    left.bottom + (right.bottom - left.bottom) * progress
                )
            }
            return SensitiveFrame(positionMs, regions, false)
        }
        return frames.last()
    }

    /** Maps a region from video coordinates to a centered, letterboxed SurfaceView. */
    fun mapToSurface(
        region: NormalizedRect,
        videoWidth: Int,
        videoHeight: Int,
        surfaceWidth: Int,
        surfaceHeight: Int
    ): NormalizedRect {
        if (videoWidth <= 0 || videoHeight <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
            return region
        }
        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val surfaceAspect = surfaceWidth.toFloat() / surfaceHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        val offsetX: Float
        val offsetY: Float
        if (videoAspect < surfaceAspect) {
            scaleX = videoAspect / surfaceAspect
            scaleY = 1f
            offsetX = (1f - scaleX) / 2f
            offsetY = 0f
        } else {
            scaleX = 1f
            scaleY = surfaceAspect / videoAspect
            offsetX = 0f
            offsetY = (1f - scaleY) / 2f
        }
        return NormalizedRect(
            left = offsetX + region.left * scaleX,
            top = offsetY + region.top * scaleY,
            right = offsetX + region.right * scaleX,
            bottom = offsetY + region.bottom * scaleY
        )
    }
}
