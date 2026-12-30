package com.translator.spike

import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager

/**
 * Temporary G1.0 spike probe (NOT production code).
 * Logs assumptions from Execution Plan v3.2 Section 1 under logcat tag "SpikeG10".
 */
object SpikeG10Probe {
    const val TAG = "SpikeG10"
    const val ACTION_SPIKE_TEST_SECOND_VD = "com.translator.ACTION_SPIKE_TEST_SECOND_VD"

    private var frameIndex = 0
    private var lastConfigLabel = "initial"

    fun logFrame(image: Image, windowManager: WindowManager) {
        val nano = System.nanoTime()
        val elapsed = SystemClock.elapsedRealtimeNanos()
        val ts = image.timestamp
        val deltaNanoMs = (nano - ts) / 1_000_000.0
        val deltaElapsedMs = (elapsed - ts) / 1_000_000.0

        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        @Suppress("DEPRECATION")
        val rotation = windowManager.defaultDisplay.rotation

        frameIndex++
        Log.i(
            TAG,
            "FRAME #$frameIndex [$lastConfigLabel] rot=$rotation " +
                "display=${metrics.widthPixels}x${metrics.heightPixels} dpi=${metrics.densityDpi} " +
                "image=${image.width}x${image.height} " +
                "pixelStride=$pixelStride rowStride=$rowStride rowPadding=$rowPadding " +
                "ts=$ts nano=$nano elapsed=$elapsed " +
                "deltaVsNanoMs=${"%.2f".format(deltaNanoMs)} " +
                "deltaVsElapsedMs=${"%.2f".format(deltaElapsedMs)}"
        )
    }

    fun onConfigChangedProbe(
        newConfig: Configuration,
        windowManager: WindowManager,
        virtualDisplay: VirtualDisplay?
    ) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        @Suppress("DEPRECATION")
        val rotation = windowManager.defaultDisplay.rotation
        val orient = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) "LAND" else "PORT"
        lastConfigLabel = "${orient}_rot${rotation}_${metrics.widthPixels}x${metrics.heightPixels}"

        if (virtualDisplay == null) {
            Log.w(TAG, "CONFIG [$lastConfigLabel] virtualDisplay=null (no active projection)")
            return
        }

        try {
            virtualDisplay.resize(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
            Log.i(
                TAG,
                "RESIZE_OK [$lastConfigLabel] requested=${metrics.widthPixels}x${metrics.heightPixels} " +
                    "dpi=${metrics.densityDpi}"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "RESIZE_FAIL [$lastConfigLabel]: ${t::class.java.simpleName}: ${t.message}")
        }
    }

    fun testSecondVirtualDisplay(
        mediaProjection: MediaProjection?,
        windowManager: WindowManager,
        handler: Handler
    ) {
        if (mediaProjection == null) {
            Log.w(TAG, "SECOND_VD skipped: mediaProjection=null")
            return
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        var testReader: ImageReader? = null
        var testVd: VirtualDisplay? = null
        try {
            testReader = ImageReader.newInstance(
                metrics.widthPixels.coerceAtLeast(1),
                metrics.heightPixels.coerceAtLeast(1),
                PixelFormat.RGBA_8888,
                1
            )
            testVd = mediaProjection.createVirtualDisplay(
                "SpikeSecondVD",
                metrics.widthPixels.coerceAtLeast(1),
                metrics.heightPixels.coerceAtLeast(1),
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                testReader.surface,
                null,
                handler
            )
            Log.i(TAG, "SECOND_VD_OK: created second VirtualDisplay on same token")
        } catch (t: Throwable) {
            Log.e(TAG, "SECOND_VD_FAIL: ${t::class.java.simpleName}: ${t.message}")
        } finally {
            try { testVd?.release() } catch (_: Throwable) {}
            try { testReader?.close() } catch (_: Throwable) {}
        }
    }
}
