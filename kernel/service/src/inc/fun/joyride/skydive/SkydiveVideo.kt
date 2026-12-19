package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures scaled screen snapshots via MediaProjection + VirtualDisplay + ImageReader
 * and encodes them as JPEG frames for Gemini Live API realtimeInput.video streaming.
 */
internal object SkydiveVideo {
    const val FRAME_INTERVAL_MS = 1_000L
    const val JPEG_QUALITY = 75

    // Keep the same pixel budget in both orientations and even dimensions.
    fun captureSize(width: Int, height: Int): Pair<Int, Int> {
        val longEdge = 270 * maxOf(width, height) / minOf(width, height) * 2
        return if (width > height) longEdge to 540 else 540 to longEdge
    }
}

internal class ScreenStreamer(
    context: Context,
    private val projection: MediaProjection,
    initialSize: Pair<Int, Int>,
    private val onFrame: (jpeg: ByteArray, width: Int, height: Int, stampMs: Long) -> Unit,
    private val onResize: () -> Unit,
    private val onStop: () -> Unit
) : AutoCloseable {
    private val densityDpi = context.resources.displayMetrics.densityDpi
    private val thread = HandlerThread("Gemini-Screen").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private val forceNext = AtomicBoolean(true)

    private var width = initialSize.first
    private var height = initialSize.second
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var lastSentMs = 0L

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed.get()) this@ScreenStreamer.onStop()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (!closed.get()) onResize()
        }
    }

    fun start() {
        handler.post {
            if (closed.get()) return@post
            try {
                // Android 14+ requires registering a callback before createVirtualDisplay.
                projection.registerCallback(callback, handler)
                val imageReader = createReader(width, height)
                reader = imageReader
                display = projection.createVirtualDisplay(
                    "Joyride-Screen",
                    width,
                    height,
                    densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface,
                    null,
                    handler
                )
            } catch (e: Exception) {
                Log.w("Joyride", "Screen capture start failed", e)
                onStop()
            }
        }
    }

    fun requestFrame() {
        forceNext.set(true)
    }

    fun resize(next: Pair<Int, Int>) {
        handler.post {
            if (closed.get() || (next.first == width && next.second == height)) return@post
            width = next.first
            height = next.second
            forceNext.set(true)
            try {
                val previous = reader
                val updated = createReader(width, height)
                reader = updated
                display?.resize(width, height, densityDpi)
                display?.surface = updated.surface
                previous?.setOnImageAvailableListener(null, null)
                previous?.close()
            } catch (e: Exception) {
                Log.w("Joyride", "Screen capture resize failed", e)
                onStop()
            }
        }
    }

    private fun createReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ r -> handleImage(r) }, handler)
        }

    private fun handleImage(imageReader: ImageReader) {
        val image = try {
            imageReader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (closed.get()) return
            val now = SystemClock.elapsedRealtime()
            val forced = forceNext.getAndSet(false)
            if (!forced && now - lastSentMs < SkydiveVideo.FRAME_INTERVAL_MS) return

            val plane = image.planes.firstOrNull() ?: return
            val imgWidth = image.width
            val imgHeight = image.height
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || imgWidth <= 0 || imgHeight <= 0) return

            val rowPadding = rowStride - pixelStride * imgWidth
            val bitmapWidth = imgWidth + rowPadding / pixelStride
            val rawBitmap = Bitmap.createBitmap(bitmapWidth, imgHeight, Bitmap.Config.ARGB_8888)
            var outputBitmap: Bitmap? = null
            try {
                rawBitmap.copyPixelsFromBuffer(plane.buffer)
                outputBitmap = if (bitmapWidth == imgWidth) {
                    rawBitmap
                } else {
                    Bitmap.createBitmap(rawBitmap, 0, 0, imgWidth, imgHeight).also {
                        rawBitmap.recycle()
                    }
                }
                val stream = ByteArrayOutputStream(32 * 1024)
                if (!outputBitmap.compress(Bitmap.CompressFormat.JPEG, SkydiveVideo.JPEG_QUALITY, stream)) {
                    return
                }
                lastSentMs = now
                onFrame(stream.toByteArray(), imgWidth, imgHeight, now)
            } finally {
                if (outputBitmap != null && !outputBitmap.isRecycled) outputBitmap.recycle()
                if (!rawBitmap.isRecycled) rawBitmap.recycle()
            }
        } catch (e: Exception) {
            Log.w("Joyride", "Frame encoding error", e)
        } finally {
            image.close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post {
            runCatching { display?.release() }
            display = null
            runCatching {
                reader?.setOnImageAvailableListener(null, null)
                reader?.close()
            }
            reader = null
            runCatching { projection.unregisterCallback(callback) }
            runCatching { projection.stop() }
            thread.quitSafely()
        }
    }
}
