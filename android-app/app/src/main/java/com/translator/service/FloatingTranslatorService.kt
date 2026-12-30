package com.translator.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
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
import android.os.SystemClock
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
    private var lastRenderedSignature = ""
    private var lastBlockRects: List<RectF> = emptyList()
    private var dirtyBaseline: IntArray? = null
    private var dirtyThumbWidth = 0
    private var dirtyThumbHeight = 0
    private var lastSeenTimestamp = 0L
    private var lastCleanScanAtMs = 0L
    private var unchangedStreak = 0
    private var needsInitialScan = false
    private val translationCache = LinkedHashMap<String, String>(256, 0.75f, true)

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isTranslating) return
            val gen = scanGeneration
            if (!isProcessing) {
                checkScreenChangeAndScan(gen)
            }
            if (isTranslating && gen == scanGeneration) {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    private fun startAutoLoop() {
        handler.removeCallbacks(pollRunnable)
        if (isTranslating) {
            handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        }
    }

    private fun triggerCleanScan(gen: Long, clearFirst: Boolean) {
        if (gen != scanGeneration || !isTranslating) return
        isProcessing = true
        lastCleanScanAtMs = SystemClock.uptimeMillis()

        val overlay = overlayView
        val hasDrawnBlocks = overlay?.hasBlocks() == true
        if (clearFirst) {
            overlay?.clear()
        }

        // If nothing is drawn on the overlay, capture immediately without hiding or blinking
        if (overlay == null || !hasDrawnBlocks || clearFirst) {
            if (overlay != null && hasDrawnBlocks && clearFirst) {
                // Ensure the cleared frame is actually committed before reading
                val preHideTimestamp = lastSeenTimestamp
                overlay.visibility = View.INVISIBLE
                waitForCleanFrame(gen, overlay, preHideTimestamp, allowStaleOnTimeout = true, framesWaited = 0)
            } else {
                val reader = imageReader
                val img = try {
                    reader?.acquireLatestImage()
                } catch (_: Exception) {
                    null
                }
                if (img != null) {
                    needsInitialScan = false
                    lastSeenTimestamp = maxOf(lastSeenTimestamp, img.timestamp)
                    processCapturedImage(gen, img)
                } else {
                    if (gen == scanGeneration) isProcessing = false
                }
            }
            return
        }

        // Keep existing text drawn while briefly hiding for 2+ frames so capture stays clean and flicker is minimal
        val preHideTimestamp = lastSeenTimestamp
        overlay.visibility = View.INVISIBLE
        waitForCleanFrame(gen, overlay, preHideTimestamp, allowStaleOnTimeout = false, framesWaited = 0)
    }

    private fun waitForCleanFrame(
        gen: Long,
        overlay: TransparentOverlayView,
        preHideTimestamp: Long,
        allowStaleOnTimeout: Boolean,
        framesWaited: Int
    ) {
        overlay.postOnAnimation {
            if (gen != scanGeneration || !isTranslating) {
                overlay.visibility = View.VISIBLE
                return@postOnAnimation
            }
            val nextFrame = framesWaited + 1
            if (nextFrame < 2) {
                waitForCleanFrame(gen, overlay, preHideTimestamp, allowStaleOnTimeout, nextFrame)
                return@postOnAnimation
            }

            val reader = imageReader
            val image = try {
                reader?.acquireLatestImage()
            } catch (_: Exception) {
                null
            }

            val isFreshFrame = image != null && (preHideTimestamp == 0L || image.timestamp > preHideTimestamp)
            if (isFreshFrame && image != null) {
                needsInitialScan = false
                lastSeenTimestamp = maxOf(lastSeenTimestamp, image.timestamp)
                overlay.visibility = View.VISIBLE
                processCapturedImage(gen, image)
                return@postOnAnimation
            }

            if (nextFrame < MAX_HIDE_WAIT_FRAMES) {
                try {
                    image?.close()
                } catch (_: Exception) {
                }
                waitForCleanFrame(gen, overlay, preHideTimestamp, allowStaleOnTimeout, nextFrame)
                return@postOnAnimation
            }

            // Timed out waiting for a new compositor frame: always restore overlay first
            overlay.visibility = View.VISIBLE
            if (allowStaleOnTimeout && image != null) {
                needsInitialScan = false
                lastSeenTimestamp = maxOf(lastSeenTimestamp, image.timestamp)
                processCapturedImage(gen, image)
            } else {
                try {
                    image?.close()
                } catch (_: Exception) {
                }
                // Abort rather than running OCR on a stale frame containing our own overlay text
                if (gen == scanGeneration) {
                    isProcessing = false
                }
            }
        }
    }

    private fun checkScreenChangeAndScan(gen: Long) {
        val reader = imageReader ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        val currThumb: IntArray
        val imgW = image.width
        val imgH = image.height
        try {
            lastSeenTimestamp = maxOf(lastSeenTimestamp, image.timestamp)
            currThumb = computeThumbnailFromImage(image, getBubbleScreenRect(paddingPx = 8f))
        } catch (_: Exception) {
            return
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }

        if (gen != scanGeneration || !isTranslating) return

        val prevThumb = dirtyBaseline
        if (prevThumb == null || prevThumb.size != currThumb.size) {
            dirtyBaseline = currThumb
            dirtyThumbWidth = imgW
            dirtyThumbHeight = imgH
            if (needsInitialScan) {
                triggerCleanScan(gen, clearFirst = false)
            }
            return
        }

        if (needsInitialScan) {
            dirtyBaseline = currThumb
            triggerCleanScan(gen, clearFirst = false)
            return
        }

        if (imgW != dirtyThumbWidth || imgH != dirtyThumbHeight) {
            dirtyBaseline = currThumb
            dirtyThumbWidth = imgW
            dirtyThumbHeight = imgH
            lastRenderedSignature = ""
            lastBlockRects = emptyList()
            unchangedStreak = 0
            triggerCleanScan(gen, clearFirst = true)
            return
        }

        val diff = compareThumbnails(prevThumb, currThumb, lastBlockRects, imgW, imgH)
        val now = SystemClock.uptimeMillis()
        val minGap = if (diff.globalRatio >= 0.20f) {
            MIN_AUTO_SCAN_GAP_MS
        } else {
            (MIN_AUTO_SCAN_GAP_MS + unchangedStreak * 450L).coerceAtMost(2500L)
        }
        if (now - lastCleanScanAtMs < minGap) return

        val shouldScan = if (lastBlockRects.isEmpty()) {
            diff.totalChanged >= 4 || diff.globalRatio >= 0.015f
        } else {
            diff.blockRegionChanged || diff.globalRatio >= 0.12f || diff.maxStripRatio >= 0.22f
        }

        if (!shouldScan) return

        val isMajorSceneChange = diff.globalRatio >= 0.28f
        if (isMajorSceneChange) {
            unchangedStreak = 0
        }
        // Keep previous dirtyBaseline until the clean capture + OCR cycle completes and refreshes it
        triggerCleanScan(gen, clearFirst = isMajorSceneChange)
    }

    private fun scheduleDirtyBaselineRefresh(gen: Long) {
        val overlay = overlayView ?: return
        overlay.postOnAnimation {
            overlay.postOnAnimation {
                if (gen != scanGeneration || !isTranslating) return@postOnAnimation
                val reader = imageReader ?: return@postOnAnimation
                val image = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@postOnAnimation
                try {
                    lastSeenTimestamp = maxOf(lastSeenTimestamp, image.timestamp)
                    dirtyBaseline = computeThumbnailFromImage(image, getBubbleScreenRect(paddingPx = 8f))
                    dirtyThumbWidth = image.width
                    dirtyThumbHeight = image.height
                } catch (_: Exception) {
                } finally {
                    try {
                        image.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_START = "com.translator.ACTION_START"
        const val ACTION_STOP = "com.translator.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "realtime_translator_channel"
        private const val NOTIFICATION_ID = 1001
        private const val POLL_INTERVAL_MS = 550L
        private const val MIN_AUTO_SCAN_GAP_MS = 450L
        private const val MAX_HIDE_WAIT_FRAMES = 6
        private const val GRID_COLS = 32
        private const val GRID_ROWS = 48
        private const val CELL_DIFF_THRESHOLD = 54
        private const val BUBBLE_MASK_PIXEL = -1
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
            .addOnSuccessListener {
                translatorReady = true
                if (isTranslating) {
                    lastRenderedSignature = ""
                    dirtyBaseline = null
                    unchangedStreak = 0
                    if (!isProcessing) {
                        triggerCleanScan(scanGeneration, clearFirst = false)
                    }
                }
            }
            .addOnFailureListener { translatorReady = false }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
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

    private data class DiffResult(
        val totalChanged: Int,
        val globalRatio: Float,
        val blockRegionChanged: Boolean,
        val maxStripRatio: Float
    )

    private data class BlockInput(
        val rawText: String,
        val screenRect: RectF,
        val overlayRect: RectF,
        val luminance: Int
    )

    private fun getBubbleScreenRect(paddingPx: Float = 0f): RectF? {
        val bv = bubbleView ?: return null
        if (bv.width == 0 || bv.height == 0) return null
        val loc = IntArray(2)
        bv.getLocationOnScreen(loc)
        return RectF(
            loc[0].toFloat() - paddingPx,
            loc[1].toFloat() - paddingPx,
            (loc[0] + bv.width).toFloat() + paddingPx,
            (loc[1] + bv.height).toFloat() + paddingPx
        )
    }

    private fun processCapturedImage(gen: Long, image: android.media.Image) {
        val bitmap: Bitmap
        val imageWidth = image.width
        val imageHeight = image.height
        val rowPadding: Int

        try {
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
            if (gen == scanGeneration) isProcessing = false
            return
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }

        val cropped: Bitmap
        try {
            cropped = if (rowPadding > 0) {
                Bitmap.createBitmap(bitmap, 0, 0, imageWidth, imageHeight).also {
                    bitmap.recycle()
                }
            } else bitmap
        } catch (_: Exception) {
            try { bitmap.recycle() } catch (_: Exception) {}
            if (gen == scanGeneration) isProcessing = false
            return
        }

        val input = try {
            InputImage.fromBitmap(cropped, 0)
        } catch (_: Exception) {
            cropped.recycle()
            if (gen == scanGeneration) isProcessing = false
            return
        }

        recognizer.process(input)
            .addOnSuccessListener { visionText ->
                if (gen != scanGeneration || !isTranslating) {
                    cropped.recycle()
                    return@addOnSuccessListener
                }

                // Exclude floating bubble by screen coordinates instead of matching its label text
                val bubbleRect = getBubbleScreenRect(paddingPx = 8f)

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
                    cropped.recycle()
                    lastRenderedSignature = ""
                    lastBlockRects = emptyList()
                    unchangedStreak = 0
                    overlayView?.clear()
                    isProcessing = false
                    scheduleDirtyBaselineRefresh(gen)
                    return@addOnSuccessListener
                }

                // Build a compact signature of detected blocks; skip redraw if nothing changed
                val renderedSig = blocks.joinToString("|") {
                    val b = it.boundingBox!!
                    "${it.text.replace("\n", " ").trim().lowercase()}@${b.left / 24},${b.top / 24}"
                }
                if (renderedSig == lastRenderedSignature) {
                    cropped.recycle()
                    unchangedStreak = (unchangedStreak + 1).coerceAtMost(6)
                    isProcessing = false
                    scheduleDirtyBaselineRefresh(gen)
                    return@addOnSuccessListener
                }

                // Compute overlay origin offset so MediaProjection coords match overlay coords even with cutouts
                val overlayLoc = IntArray(2)
                val overlay = overlayView
                val offsetX = if (overlay != null) {
                    overlay.getLocationOnScreen(overlayLoc)
                    overlayLoc[0].toFloat()
                } else 0f
                val offsetY = if (overlay != null) overlayLoc[1].toFloat() else 0f

                // Sample luminance up front so we can safely recycle cropped before async translation
                val blockInputs = blocks.map { block ->
                    val screenRect = RectF(block.boundingBox!!)
                    val overlayRect = RectF(
                        screenRect.left - offsetX,
                        screenRect.top - offsetY,
                        screenRect.right - offsetX,
                        screenRect.bottom - offsetY
                    )
                    BlockInput(
                        rawText = block.text.replace("\n", " ").trim(),
                        screenRect = screenRect,
                        overlayRect = overlayRect,
                        luminance = sampleLuminance(cropped, screenRect)
                    )
                }
                cropped.recycle()

                val newBlockRects = blockInputs.map { it.screenRect }
                val results = mutableListOf<TranslatedBlock>()
                var remaining = blockInputs.size
                var usedPlaceholder = false
                val client = translator

                fun finishIfReady() {
                    if (remaining == 0 && gen == scanGeneration && isTranslating) {
                        lastBlockRects = newBlockRects
                        lastRenderedSignature = if (usedPlaceholder) "" else renderedSig
                        unchangedStreak = 0
                        overlayView?.updateBlocks(results)
                        isProcessing = false
                        scheduleDirtyBaselineRefresh(gen)
                    }
                }

                for (item in blockInputs) {
                    val cacheKey = "en|vi|mlkit|${item.rawText.lowercase()}"
                    val cached = translationCache[cacheKey]

                    if (cached != null) {
                        if (!cached.trim().equals(item.rawText, ignoreCase = true)) {
                            results.add(TranslatedBlock(cached, item.overlayRect, item.luminance))
                        }
                        remaining--
                        finishIfReady()
                    } else if (client != null && translatorReady) {
                        client.translate(item.rawText)
                            .addOnSuccessListener { translated ->
                                translationCache[cacheKey] = translated
                                if (translationCache.size > 300) {
                                    val first = translationCache.keys.firstOrNull()
                                    if (first != null) translationCache.remove(first)
                                }
                                if (!translated.trim().equals(item.rawText, ignoreCase = true)) {
                                    results.add(TranslatedBlock(translated, item.overlayRect, item.luminance))
                                }
                            }
                            .addOnFailureListener {
                                // Skip drawing identical fallback text when translation fails
                            }
                            .addOnCompleteListener {
                                remaining--
                                finishIfReady()
                            }
                    } else {
                        usedPlaceholder = true
                        results.add(
                            TranslatedBlock("Đang tải gói dịch... ${item.rawText}", item.overlayRect, item.luminance)
                        )
                        remaining--
                        finishIfReady()
                    }
                }
            }
            .addOnFailureListener {
                cropped.recycle()
                if (gen == scanGeneration) isProcessing = false
            }
    }

    /**
     * Extracts a compact 32x48 RGB grid directly from the Image ByteBuffer with zero Bitmap allocation.
     */
    private fun computeThumbnailFromImage(image: android.media.Image, bubbleRect: RectF?): IntArray {
        val out = IntArray(GRID_COLS * GRID_ROWS)
        val plane = image.planes[0]
        val buffer = plane.buffer
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val limit = buffer.limit()

        for (gy in 0 until GRID_ROWS) {
            val y = ((gy * height + height / 2) / GRID_ROWS).coerceIn(0, height - 1)
            val rowBase = y * rowStride
            val gridRowBase = gy * GRID_COLS
            for (gx in 0 until GRID_COLS) {
                val x = ((gx * width + width / 2) / GRID_COLS).coerceIn(0, width - 1)
                if (bubbleRect != null && bubbleRect.contains(x.toFloat(), y.toFloat())) {
                    out[gridRowBase + gx] = BUBBLE_MASK_PIXEL
                    continue
                }
                val offset = rowBase + x * pixelStride
                if (offset >= 0 && offset + 2 < limit) {
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    out[gridRowBase + gx] = (r shl 16) or (g shl 8) or b
                } else {
                    out[gridRowBase + gx] = BUBBLE_MASK_PIXEL
                }
            }
        }
        return out
    }

    private fun compareThumbnails(
        prev: IntArray,
        curr: IntArray,
        blockRects: List<RectF>,
        imgWidth: Int,
        imgHeight: Int
    ): DiffResult {
        var totalValid = 0
        var totalChanged = 0
        val rowChanged = IntArray(GRID_ROWS)
        val rowValid = IntArray(GRID_ROWS)

        val changedFlags = BooleanArray(GRID_COLS * GRID_ROWS)
        val validFlags = BooleanArray(GRID_COLS * GRID_ROWS)

        for (gy in 0 until GRID_ROWS) {
            val rowBase = gy * GRID_COLS
            for (gx in 0 until GRID_COLS) {
                val idx = rowBase + gx
                val p = prev[idx]
                val c = curr[idx]
                if (p == BUBBLE_MASK_PIXEL || c == BUBBLE_MASK_PIXEL) continue
                validFlags[idx] = true
                totalValid++
                rowValid[gy]++

                val dr = abs(((p shr 16) and 0xFF) - ((c shr 16) and 0xFF))
                val dg = abs(((p shr 8) and 0xFF) - ((c shr 8) and 0xFF))
                val db = abs((p and 0xFF) - (c and 0xFF))
                if (dr + dg + db > CELL_DIFF_THRESHOLD) {
                    changedFlags[idx] = true
                    totalChanged++
                    rowChanged[gy]++
                }
            }
        }

        // Check horizontal 4-row strips to catch new dialogue boxes appearing on a static background
        var maxStripRatio = 0f
        val stripHeight = 4
        for (startRow in 0..(GRID_ROWS - stripHeight)) {
            var sValid = 0
            var sChanged = 0
            for (r in startRow until startRow + stripHeight) {
                sValid += rowValid[r]
                sChanged += rowChanged[r]
            }
            if (sValid > 0) {
                val ratio = sChanged.toFloat() / sValid
                if (ratio > maxStripRatio) maxStripRatio = ratio
            }
        }

        // Check expanded bounding boxes of currently translated text blocks
        var blockRegionChanged = false
        if (blockRects.isNotEmpty() && imgWidth > 0 && imgHeight > 0) {
            val padX = 48f
            val padY = 64f
            for (rect in blockRects) {
                val minGx = (((rect.left - padX) / imgWidth) * GRID_COLS).toInt().coerceIn(0, GRID_COLS - 1)
                val maxGx = (((rect.right + padX) / imgWidth) * GRID_COLS).toInt().coerceIn(0, GRID_COLS - 1)
                val minGy = (((rect.top - padY) / imgHeight) * GRID_ROWS).toInt().coerceIn(0, GRID_ROWS - 1)
                val maxGy = (((rect.bottom + padY) / imgHeight) * GRID_ROWS).toInt().coerceIn(0, GRID_ROWS - 1)

                var rValid = 0
                var rChanged = 0
                for (gy in minGy..maxGy) {
                    val rowBase = gy * GRID_COLS
                    for (gx in minGx..maxGx) {
                        val idx = rowBase + gx
                        if (validFlags[idx]) {
                            rValid++
                            if (changedFlags[idx]) rChanged++
                        }
                    }
                }
                if (rChanged >= 2 && rValid > 0 && (rChanged.toFloat() / rValid >= 0.08f || rValid <= 6)) {
                    blockRegionChanged = true
                    break
                }
            }
        }

        val globalRatio = if (totalValid > 0) totalChanged.toFloat() / totalValid else 0f
        return DiffResult(totalChanged, globalRatio, blockRegionChanged, maxStripRatio)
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
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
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
            val gen = ++scanGeneration
            isProcessing = false
            lastRenderedSignature = ""
            lastBlockRects = emptyList()
            dirtyBaseline = null
            unchangedStreak = 0
            needsInitialScan = true
            bubble.text = "Đang"
            bubble.alpha = 0.55f
            bg?.setColor(Color.argb(145, 46, 125, 50))
            triggerCleanScan(gen, clearFirst = true)
            startAutoLoop()
        } else {
            // Invalidate any in-flight OCR/translation callback immediately
            scanGeneration++
            handler.removeCallbacks(pollRunnable)
            isProcessing = false
            needsInitialScan = false
            lastRenderedSignature = ""
            lastBlockRects = emptyList()
            dirtyBaseline = null
            unchangedStreak = 0
            bubble.text = "Dịch"
            bubble.alpha = 0.48f
            bg?.setColor(Color.argb(145, 25, 118, 210))
            overlayView?.visibility = View.VISIBLE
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

    override fun onDestroy() {
        isTranslating = false
        scanGeneration++
        handler.removeCallbacksAndMessages(null)
        lastBlockRects = emptyList()
        dirtyBaseline = null
        bubbleView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        overlayView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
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
