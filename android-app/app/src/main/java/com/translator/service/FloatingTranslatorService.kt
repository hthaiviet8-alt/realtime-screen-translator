package com.translator.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.translator.overlay.TranslatedBlock
import com.translator.overlay.TransparentOverlayView
import com.translator.spike.SpikeG10Probe
import kotlin.math.abs

/**
 * Full real-time screen capture + on-device ML Kit OCR + offline EN->VI translation
 * rendered on a transparent no-background overlay (NO AccessibilityService required).
 */
class FloatingTranslatorService : Service() {

    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var overlayView: TransparentOverlayView? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var translator: Translator? = null
    private var translatorReady = false

    private val handler = Handler(Looper.getMainLooper())
    private var isTranslating = false
    private var isProcessing = false
    private var scanGeneration = 0L
    private var lastSignature = 0L
    private var lastRenderedSignature = ""
    private val translationCache = LinkedHashMap<String, String>(256, 0.75f, true)

    private fun triggerSingleScan() {
        val gen = ++scanGeneration
        isProcessing = true
        lastSignature = 0L
        lastRenderedSignature = ""
        val overlay = overlayView
        overlay?.clear()
        if (overlay != null) {
            overlay.visibility = View.INVISIBLE
            // Wait 2 compositor frames instead of a hardcoded 90ms delay
            overlay.postOnAnimation {
                overlay.postOnAnimation {
                    if (gen == scanGeneration) {
                        captureAndTranslate(gen)
                    }
                }
            }
        } else {
            captureAndTranslate(gen)
        }
    }

    companion object {
        const val ACTION_START = "com.translator.ACTION_START"
        const val ACTION_STOP = "com.translator.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "realtime_translator_channel"
        private const val NOTIFICATION_ID = 1001
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        initTranslator()
    }

    private fun initTranslator() {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
        val client = Translation.getClient(options)
        translator = client
        val conditions = DownloadConditions.Builder().build()
        client.downloadModelIfNeeded(conditions)
            .addOnSuccessListener { translatorReady = true }
            .addOnFailureListener { translatorReady = false }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == SpikeG10Probe.ACTION_SPIKE_TEST_SECOND_VD) {
            SpikeG10Probe.testSecondVirtualDisplay(mediaProjection, windowManager, handler)
            return START_STICKY
        }

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            android.widget.Toast.makeText(
                this,
                "Lỗi startForeground: ${e.message}",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == Activity.RESULT_OK && resultData != null && mediaProjection == null) {
            try {
                val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = mpManager.getMediaProjection(resultCode, resultData)
                mediaProjection = mp
                setupVirtualDisplay(mp)
            } catch (e: Exception) {
                android.widget.Toast.makeText(
                    this,
                    "Lỗi MediaProjection: ${e.message}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }

        try {
            ensureOverlayAdded()
            ensureBubbleAdded()
            android.widget.Toast.makeText(
                this,
                "Đã bật nút nổi Dịch (cạnh phải màn hình)",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            android.widget.Toast.makeText(
                this,
                "Lỗi Overlay: ${e.message}",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
        return START_STICKY
    }

    private fun setupVirtualDisplay(mp: MediaProjection) {
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, handler)

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenTranslatorDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun captureAndTranslate(gen: Long) {
        val reader = imageReader ?: run {
            overlayView?.visibility = View.VISIBLE
            if (gen == scanGeneration) isProcessing = false
            return
        }
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        }
        // Immediately restore overlay visibility after the clean frame is captured
        overlayView?.visibility = View.VISIBLE

        if (image == null) {
            isProcessing = false
            return
        }

        val bitmap: Bitmap
        val imageWidth = image.width
        val imageHeight = image.height
        val rowPadding: Int

        try {
            SpikeG10Probe.logFrame(image, windowManager)
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            rowPadding = rowStride - pixelStride * imageWidth
            bitmap = Bitmap.createBitmap(
                imageWidth + rowPadding / pixelStride,
                imageHeight,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)
        } catch (_: Exception) {
            isProcessing = false
            return
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }

        try {
            val cropped = if (rowPadding > 0) {
                Bitmap.createBitmap(bitmap, 0, 0, imageWidth, imageHeight).also {
                    bitmap.recycle()
                }
            } else bitmap

            // Lightweight signature check to avoid re-running OCR on identical static frames
            val sig = computeQuickSignature(cropped)
            if (sig == lastSignature) {
                cropped.recycle()
                isProcessing = false
                return
            }
            lastSignature = sig

            val input = InputImage.fromBitmap(cropped, 0)
            recognizer.process(input)
                .addOnSuccessListener { visionText ->
                    if (gen != scanGeneration) {
                        cropped.recycle()
                        return@addOnSuccessListener
                    }

                    // Exclude floating bubble by screen coordinates instead of matching its label text
                    val bubbleRect = bubbleView?.let { bv ->
                        val loc = IntArray(2)
                        bv.getLocationOnScreen(loc)
                        RectF(
                            loc[0].toFloat(),
                            loc[1].toFloat(),
                            (loc[0] + bv.width).toFloat(),
                            (loc[1] + bv.height).toFloat()
                        )
                    }

                    // Filter out numbers, timers (00:18), ratios (50/100), stats, and bubble region
                    val blocks = visionText.textBlocks.filter { block ->
                        val box = block.boundingBox ?: return@filter false
                        if (bubbleRect != null && RectF.intersects(bubbleRect, RectF(box))) {
                            return@filter false
                        }
                        val t = block.text.replace("\n", " ").trim()
                        val letters = t.count { it.isLetter() }
                        val digits = t.count { it.isDigit() }
                        val hasTimerOrRatio = t.contains(":") || t.contains("/")
                        letters >= 4 &&
                            digits <= letters / 2 &&
                            !(hasTimerOrRatio && digits >= 2)
                    }
                    if (blocks.isEmpty()) {
                        lastRenderedSignature = ""
                        overlayView?.clear()
                        cropped.recycle()
                        isProcessing = false
                        return@addOnSuccessListener
                    }

                    // Build a compact signature of detected blocks; skip redraw if nothing changed
                    val renderedSig = blocks.joinToString("|") {
                        val b = it.boundingBox!!
                        "${it.text.replace("\n", " ").trim().lowercase()}@${b.left / 24},${b.top / 24}"
                    }
                    if (renderedSig == lastRenderedSignature) {
                        cropped.recycle()
                        isProcessing = false
                        return@addOnSuccessListener
                    }

                    val results = mutableListOf<TranslatedBlock>()
                    var remaining = blocks.size
                    val client = translator

                    fun finishIfReady() {
                        if (remaining == 0) {
                            if (gen == scanGeneration) {
                                lastRenderedSignature = renderedSig
                                overlayView?.updateBlocks(results)
                                isProcessing = false
                            }
                            cropped.recycle()
                        }
                    }

                    for (block in blocks) {
                        val rect = RectF(block.boundingBox!!)
                        val lum = sampleLuminance(cropped, rect)
                        val rawText = block.text.replace("\n", " ").trim()
                        val cacheKey = "en|vi|mlkit|${rawText.lowercase()}"
                        val cached = translationCache[cacheKey]

                        if (cached != null) {
                            results.add(TranslatedBlock(cached, rect, lum))
                            remaining--
                            finishIfReady()
                        } else if (client != null && translatorReady) {
                            client.translate(rawText)
                                .addOnSuccessListener { translated ->
                                    translationCache[cacheKey] = translated
                                    if (translationCache.size > 300) {
                                        val first = translationCache.keys.firstOrNull()
                                        if (first != null) translationCache.remove(first)
                                    }
                                    results.add(TranslatedBlock(translated, rect, lum))
                                }
                                .addOnFailureListener {
                                    results.add(TranslatedBlock(rawText, rect, lum))
                                }
                                .addOnCompleteListener {
                                    remaining--
                                    finishIfReady()
                                }
                        } else {
                            results.add(TranslatedBlock("Đang tải gói dịch... $rawText", rect, lum))
                            remaining--
                            finishIfReady()
                        }
                    }
                }
                .addOnFailureListener {
                    cropped.recycle()
                    if (gen == scanGeneration) isProcessing = false
                }
        } catch (_: Exception) {
            try { image.close() } catch (_: Exception) {}
            isProcessing = false
        }
    }

    private fun computeQuickSignature(bmp: Bitmap): Long {
        var hash = 1125899906842597L
        val stepX = (bmp.width / 8).coerceAtLeast(1)
        val stepY = (bmp.height / 8).coerceAtLeast(1)
        var y = stepY / 2
        while (y < bmp.height) {
            var x = stepX / 2
            while (x < bmp.width) {
                hash = 31 * hash + bmp.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    private fun sampleLuminance(bmp: Bitmap, rect: RectF): Int {
        val x = rect.centerX().toInt().coerceIn(0, bmp.width - 1)
        val y = rect.centerY().toInt().coerceIn(0, bmp.height - 1)
        val c = bmp.getPixel(x, y)
        return ((Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000)
    }

    private fun ensureOverlayAdded() {
        if (overlayView != null) return
        val overlay = TransparentOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlay, params)
        overlayView = overlay
    }

    private fun ensureBubbleAdded() {
        if (bubbleView != null) return
        val density = resources.displayMetrics.density
        val sizePx = (48 * density).toInt()

        val bubble = TextView(this).apply {
            text = "Dịch"
            setTextColor(Color.argb(230, 255, 255, 255))
            textSize = 11f
            alpha = 0.55f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(150, 25, 118, 210))
                setStroke((1 * density).toInt(), Color.argb(140, 255, 255, 255))
            }
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (24 * density).toInt()
            y = (220 * density).toInt()
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    windowManager.updateViewLayout(bubble, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleTranslation(bubble)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(bubble, params)
        bubbleView = bubble
    }

    private fun toggleTranslation(bubble: TextView) {
        isTranslating = !isTranslating
        val bg = bubble.background as? GradientDrawable
        if (isTranslating) {
            bubble.text = "Đang"
            bubble.alpha = 0.55f
            bg?.setColor(Color.argb(145, 46, 125, 50))
            lastSignature = 0L
            lastRenderedSignature = ""
            triggerSingleScan()
        } else {
            // Invalidate any in-flight OCR/translation callback immediately
            scanGeneration++
            isProcessing = false
            lastRenderedSignature = ""
            bubble.text = "Dịch"
            bubble.alpha = 0.48f
            bg?.setColor(Color.argb(145, 25, 118, 210))
            overlayView?.clear()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Realtime Translator",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Realtime Translator đang chạy")
            .setContentText("Chạm nút nổi trên màn hình để bật/tắt dịch.")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        SpikeG10Probe.onConfigChangedProbe(newConfig, windowManager, virtualDisplay)
    }

    override fun onDestroy() {
        isTranslating = false
        handler.removeCallbacksAndMessages(null)
        bubbleView?.let { windowManager.removeView(it) }
        overlayView?.let { windowManager.removeView(it) }
        bubbleView = null
        overlayView = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        translator?.close()
        recognizer.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
