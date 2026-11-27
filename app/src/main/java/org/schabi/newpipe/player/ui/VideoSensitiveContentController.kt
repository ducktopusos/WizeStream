package org.schabi.newpipe.player.ui

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.core.view.isVisible
import java.util.concurrent.atomic.AtomicBoolean
import org.schabi.newpipe.databinding.PlayerBinding
import org.schabi.newpipe.player.Player
import org.schabi.newpipe.util.image.NormalizedRect
import org.schabi.newpipe.util.image.SensitiveContent
import org.schabi.newpipe.util.image.SensitiveContentModelManager
import org.schabi.newpipe.util.image.VideoScanResult
import org.schabi.newpipe.util.image.VideoSensitiveContentPreScanner
import org.schabi.newpipe.util.image.blurBitmap
import org.schabi.newpipe.util.image.blurRadiusFor

/** Applies a complete pre-computed blur timeline during playback. */
class VideoSensitiveContentController(
    private val binding: PlayerBinding,
    private val player: Player
) {
    private val handler = Handler(Looper.getMainLooper())
    private val capturing = AtomicBoolean(false)
    private var currentStreamUrl: String? = null
    private var destroyed = false
    private var lastMode: String? = null
    private var scanResult: VideoScanResult? = null
    private var scanning = false
    private var scanGeneration = 0
    private var scannedUrl: String? = null
    private var pausedForScan = false
    private var restorePlaybackAfterScan = false

    private val applyRunnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            maybeApply()
        }
    }

    fun onMetadataChanged(streamUrl: String?) {
        currentStreamUrl = streamUrl
        resetDetection()
        if (streamUrl == null || !startPreScanIfNeeded()) {
            if (SensitiveContent.mode(binding.root.context) == SensitiveContent.OFF) {
                hideOverlay()
            } else {
                armCoverageIfNeeded()
                scheduleApply(100)
            }
        }
    }

    fun onRenderedFirstFrame() {
        if (scanning) {
            showFullOverlay(null)
            return
        }
        armCoverageIfNeeded()
        scheduleApply(100)
    }

    fun onPlaying() {
        if (scanning) {
            if (!pausedForScan && player.isPlaying) pauseForScan()
            showFullOverlay(null)
            return
        }
        armCoverageIfNeeded()
        scheduleApply(100)
    }

    fun onPaused() {
        handler.removeCallbacks(applyRunnable)
        if (pausedForScan) {
            pausedForScan = false
        } else {
            restorePlaybackAfterScan = false
        }
    }

    fun onTransition() {
        resetDetection()
        hideOverlay()
    }

    fun destroy() {
        destroyed = true
        cancelPreScan()
        handler.removeCallbacksAndMessages(null)
        hideOverlay()
        binding.sensitiveContentVideoOverlay.setOnClickListener(null)
        resumePlaybackAfterScan(force = true)
    }

    private fun resetDetection() {
        scanResult = null
        clearPreScan()
    }

    private fun clearPreScan() {
        scanGeneration++
        scanning = false
        scanResult = null
        scannedUrl = null
    }

    private fun cancelPreScan() {
        scanGeneration++
        scanning = false
    }

    /** Scans every source frame before playback is allowed to continue. */
    private fun startPreScanIfNeeded(): Boolean {
        val context = binding.root.context
        val mode = SensitiveContent.mode(context)
        if (!SensitiveContent.requiresAiModels(mode)) return false
        val identity = currentStreamUrl ?: player.playQueue?.item?.url ?: return false
        val mediaUrl = player.videoUrl.takeIf { it.isNotBlank() } ?: identity

        if (!SensitiveContentModelManager.isInstalled(context)) {
            SensitiveContentModelManager.ensureDownloaded(context)
            showFullOverlay(null)
            return false
        }
        if (scanning) return true
        if (scanResult != null && scannedUrl == identity) return false

        clearPreScan()
        scannedUrl = identity
        scanning = true
        showFullOverlay(null)
        pauseForScan()

        // ExoPlayer must only be accessed on its application thread (main).
        val duration = durationMs()
        val generation = scanGeneration
        Thread {
            val result = VideoSensitiveContentPreScanner.scan(
                context,
                mediaUrl,
                null,
                duration,
                mode
            )
            handler.post {
                if (destroyed || generation != scanGeneration || scannedUrl != identity) return@post
                scanning = false
                scanResult = result
                resumePlaybackAfterScan()
                if (result.frames.isEmpty()) {
                    // Never reveal unscanned content.
                    showFullOverlay(null)
                }
                scheduleApply(100)
            }
        }.start()
        return true
    }

    private fun durationMs(): Long {
        val duration = player.getExoPlayer()?.duration ?: return 0L
        return if (duration > 0L && duration != Long.MAX_VALUE) duration else 0L
    }

    private fun pauseForScan() {
        if (player.isPlaying || player.playWhenReady) {
            restorePlaybackAfterScan = true
            pausedForScan = true
            player.pause()
        }
    }

    private fun resumePlaybackAfterScan(force: Boolean = false) {
        if ((!destroyed || force) && restorePlaybackAfterScan && !player.isPlaying) player.play()
        restorePlaybackAfterScan = false
        pausedForScan = false
    }

    private fun scheduleApply(delayMs: Long) {
        handler.removeCallbacks(applyRunnable)
        if (!destroyed) handler.postDelayed(applyRunnable, delayMs)
    }

    private fun maybeApply() {
        if (destroyed) return
        val mode = SensitiveContent.mode(binding.root.context)
        if (mode != lastMode) {
            lastMode = mode
            resetDetection()
            resumePlaybackAfterScan()
        }
        if (mode == SensitiveContent.OFF) {
            hideOverlay()
            resetDetection()
            resumePlaybackAfterScan()
            return
        }

        if (mode == SensitiveContent.BLUR_ALL) {
            if (player.isPlaying) {
                captureAndApply(null, fullFrame = true)
            } else {
                scheduleApply(OVERLAY_REFRESH_MS)
            }
            return
        }

        armCoverageIfNeeded()

        val url = currentStreamUrl ?: player.playQueue?.item?.url
        if (url != currentStreamUrl) {
            currentStreamUrl = url
            resetDetection()
            showFullOverlay(null)
        }

        if (url != null && startPreScanIfNeeded()) return
        if (scanning || scanResult?.frames?.isEmpty() != false) {
            showFullOverlay(null)
            scheduleApply(OVERLAY_REFRESH_MS)
            return
        }
        if (!player.isPlaying) return

        captureAndApply(scanResult)
    }

    private fun captureAndApply(scan: VideoScanResult?, fullFrame: Boolean = false) {
        val surface = activeSurfaceView() ?: run {
            scheduleApply(OVERLAY_REFRESH_MS)
            return
        }
        if (!capturing.compareAndSet(false, true)) return

        capture(surface) { bitmap ->
            capturing.set(false)
            if (bitmap == null || destroyed) {
                bitmap?.recycle()
                if (!destroyed) {
                    showFullOverlay(null)
                    scheduleApply(OVERLAY_REFRESH_MS)
                }
                return@capture
            }

            if (fullFrame || scan == null) {
                applyFullFrame(bitmap)
                return@capture
            }

            val positionMs = player.getExoPlayer()?.currentPosition ?: 0L
            val frame = VideoSensitiveContentPreScanner.frameAt(scan.frames, positionMs)
            if (frame == null) {
                bitmap.recycle()
                showFullOverlay(null)
                scheduleApply(OVERLAY_REFRESH_MS)
                return@capture
            }
            if (frame.fullFrame) {
                applyFullFrame(bitmap)
                return@capture
            }

            val regions = frame.regions.map { region ->
                VideoSensitiveContentPreScanner.mapToSurface(
                    region,
                    scan.width,
                    scan.height,
                    surface.width,
                    surface.height
                )
            }
            applyRegions(bitmap, regions)
            scheduleApply(OVERLAY_REFRESH_MS)
        }
    }

    private fun applyFullFrame(source: Bitmap) {
        val frame = blurBitmap(source, blurRadiusFor(source.width, source.height, intensity()))
        if (frame !== source) source.recycle()
        showFullOverlay(frame)
        scheduleApply(OVERLAY_REFRESH_MS)
    }

    private fun applyRegions(source: Bitmap, regions: List<NormalizedRect>) {
        val mapped = mapToOverlay(regions)
        if (mapped.isEmpty()) {
            source.recycle()
            hideOverlay()
            scheduleApply(OVERLAY_REFRESH_MS)
            return
        }
        val frame = blurBitmap(source, blurRadiusFor(source.width, source.height, intensity()))
        if (frame !== source) source.recycle()
        setOverlay(mapped, frame, coverAll = false)
        scheduleApply(OVERLAY_REFRESH_MS)
    }

    private fun intensity(): String = SensitiveContent.intensity(binding.root.context)

    private fun showFullOverlay(frame: Bitmap?) = setOverlay(emptyList(), frame, coverAll = true)

    private fun setOverlay(regions: List<NormalizedRect>, frame: Bitmap?, coverAll: Boolean) {
        val overlay = binding.sensitiveContentVideoOverlay
        overlay.setRegions(regions, frame, coverAll)
        overlay.isVisible = true
        overlay.isClickable = false
    }

    private fun armCoverageIfNeeded() {
        val mode = SensitiveContent.mode(binding.root.context)
        if (mode == SensitiveContent.OFF) return
        if (scanResult == null && !binding.sensitiveContentVideoOverlay.isVisible) {
            showFullOverlay(null)
        }
    }

    private fun hideOverlay() {
        val overlay = binding.sensitiveContentVideoOverlay
        overlay.setOnClickListener(null)
        overlay.isClickable = false
        overlay.clearRegions()
    }

    private fun mapToOverlay(regions: List<NormalizedRect>): List<NormalizedRect> {
        val overlay = binding.sensitiveContentVideoOverlay
        val surface = binding.surfaceView
        if (overlay.width <= 0 || overlay.height <= 0 || surface.width <= 0 || surface.height <= 0) {
            return regions
        }
        val overlayLoc = IntArray(2)
        val surfaceLoc = IntArray(2)
        overlay.getLocationOnScreen(overlayLoc)
        surface.getLocationOnScreen(surfaceLoc)
        val offsetLeft = (surfaceLoc[0] - overlayLoc[0]).toFloat() / overlay.width
        val offsetTop = (surfaceLoc[1] - overlayLoc[1]).toFloat() / overlay.height
        val scaleX = surface.width.toFloat() / overlay.width
        val scaleY = surface.height.toFloat() / overlay.height
        return regions.mapNotNull { region ->
            val left = (offsetLeft + region.left * scaleX).coerceIn(0f, 1f)
            val top = (offsetTop + region.top * scaleY).coerceIn(0f, 1f)
            val right = (offsetLeft + region.right * scaleX).coerceIn(0f, 1f)
            val bottom = (offsetTop + region.bottom * scaleY).coerceIn(0f, 1f)
            if (right - left < 0.01f || bottom - top < 0.01f) {
                null
            } else {
                NormalizedRect(left, top, right, bottom)
            }
        }
    }

    private fun activeSurfaceView(): SurfaceView? {
        val surface = binding.surfaceView
        return if (surface.isAttachedToWindow && surface.width > 0 && surface.height > 0) {
            surface
        } else {
            null
        }
    }

    private fun capture(surface: SurfaceView, callback: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            callback(null)
            return
        }
        val bitmap = try {
            Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            callback(null)
            return
        }
        try {
            PixelCopy.request(surface, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) {
                    callback(bitmap)
                } else {
                    bitmap.recycle()
                    callback(null)
                }
            }, handler)
        } catch (_: Throwable) {
            bitmap.recycle()
            callback(null)
        }
    }

    companion object {
        private const val OVERLAY_REFRESH_MS = 250L
    }
}
