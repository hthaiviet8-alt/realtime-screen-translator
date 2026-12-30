package com.translator.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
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
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
import com.translator.border.BorderEvidenceState
import com.translator.border.BorderSample
import com.translator.border.BorderSampler
import com.translator.border.BoxBounds
import com.translator.border.MonitorEvent
import com.translator.border.MonitorStopPolicy
import com.translator.frame.FrameCoordinator
import com.translator.frame.FrameOutcome
import com.translator.frame.ImageReaderFrameSource
import com.translator.frame.ResizeCheckResult
import com.translator.frame.RotationResizeGuard
import com.translator.observability.LogSeverity
import com.translator.observability.ScanObservability
import com.translator.observability.ScanTrace
import com.translator.ocr.BlockOverlapResolver
import com.translator.ocr.OcrBlock
import com.translator.ocr.OcrNoiseFilter
import com.translator.overlay.TranslatedBlock
import com.translator.overlay.TransparentOverlayView
import com.translator.roi.DebugRoiFilter
import com.translator.spike.SpikeG10Probe
import com.translator.state.BubbleUiAction
import com.translator.state.OverlayState
import com.translator.state.OverlayStateMachine
import com.translator.state.ResetReason
import com.translator.state.ScanResult
import com.translator.translator.TranslationFallbackPolicy
import android.graphics.drawable.Icon
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var frameCoordinator: FrameCoordinator? = null
    private val captureExecutor = Executors.newSingleThreadExecutor()

    // Single clock source for clean-frame gate (verify against vivo SpikeG10 logs in G1.0)
    private val gateClockNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() }

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var translator: Translator? = null
    private var translatorReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val stateMachine = OverlayStateMachine()
    @Volatile
    private var activeGeneration = 0L
    private var lastSignature = 0L
    private var lastRenderedSignature = ""
    private val translationCache = LinkedHashMap<String, String>(256, 0.75f, true)

    private data class ActiveOverlayBlock(
        val id: String,
        val translated: TranslatedBlock,
        val bounds: BoxBounds,
        val baseline: BorderSample
    )

    private val borderSampler = BorderSampler(
        logger = { event, details -> Log.d(TAG_BORDER, "$event $details") }
    )
    private val overlapResolver = BlockOverlapResolver(
        logger = { event, details -> Log.d(TAG_OVERLAP, "$event $details") }
    )
    private val ocrNoiseFilter = OcrNoiseFilter()
    private val debugRoiFilter = DebugRoiFilter(
        logger = { event, details -> Log.i(TAG_ROI, "$event $details") }
    )
    private val translationFallbackPolicy = TranslationFallbackPolicy(
        logger = { event, details -> Log.i(TAG_FALLBACK, "$event $details") }
    )
    private val rotationGuard = RotationResizeGuard()
    private lateinit var observability: ScanObservability
    private var activeScanTrace: ScanTrace? = null
    private var resizeVerifyGeneration = 0L
    private var activeBlocks: MutableList<ActiveOverlayBlock> = mutableListOf()
    private var borderMonitorRunning = false
    private var borderMonitorGeneration = 0L
    private val borderCheckRunnable = object : Runnable {
        override fun run() {
            runBorderCheckTick(borderMonitorGeneration)
        }
    }
    private val resizeVerifyRunnable = object : Runnable {
        override fun run() {
            verifyResizedFrameTick(resizeVerifyGeneration)
        }
    }
    private var screenOffReceiverRegistered = false
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF &&
                MonitorStopPolicy.shouldStop(MonitorEvent.ACTION_SCREEN_OFF)
            ) {
                Log.d(TAG_BORDER, "monitor_stop reason=ACTION_SCREEN_OFF")
                stopBorderMonitor()
                lastSignature = 0L
                lastRenderedSignature = ""
                overlayView?.clear()
                resetState(ResetReason.SCREEN_OFF)
            }
        }
    }

    private fun finishScan(gen: Long, result: ScanResult, blockCount: Int = 0): Boolean {
        val outcome = stateMachine.onScanFinished(gen, result, blockCount)
        activeGeneration = stateMachine.generation
        if (outcome.applied) {
            renderBubbleState(outcome.newState)
        }
        return outcome.applied
    }

    private fun resetState(reason: ResetReason) {
        val outcome = stateMachine.cancelOrReset(reason)
        activeGeneration = stateMachine.generation
        activeScanTrace?.let { trace ->
            trace.finish(
                outcome = ScanResult.CANCELLED.name,
                reason = reason.name,
                isError = reason == ResetReason.SAMPLER_ERROR
            )
            activeScanTrace = null
        }
        if (outcome.applied || reason != ResetReason.USER_STOP) {
            renderBubbleState(stateMachine.state)
        }
        if (outcome.shouldShowRescanHint) {
            showRescanHint()
        }
    }

    private fun showRescanHint() {
        android.widget.Toast.makeText(
            this,
            OverlayStateMachine.RESCAN_HINT_TEXT,
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    private fun renderBubbleState(state: OverlayState) {
        val tv = bubbleView as? TextView ?: return
        val bg = tv.background as? GradientDrawable
        when (state) {
            OverlayState.IDLE -> {
                tv.text = "Dịch"
                tv.alpha = 0.48f
                tv.isEnabled = true
                bg?.setColor(Color.argb(145, 25, 118, 210))
            }
            OverlayState.SCANNING -> {
                tv.text = "Quét"
                tv.alpha = 0.7f
                tv.isEnabled = false
                bg?.setColor(Color.argb(175, 245, 124, 0))
            }
            OverlayState.SHOWING -> {
                tv.text = "Đang"
                tv.alpha = 0.55f
                tv.isEnabled = true
                bg?.setColor(Color.argb(145, 46, 125, 50))
            }
        }
    }

    private fun triggerSingleScan(gen: Long) {
        stopBorderMonitor()
        lastSignature = 0L
        lastRenderedSignature = ""
        val trace = observability.startScan(gen)
        activeScanTrace = trace
        val overlay = overlayView
        overlay?.clear()
        if (overlay != null) {
            overlay.visibility = View.INVISIBLE
            // Wait 2 compositor frames, then record clean-frame gate timestamp
            overlay.postOnAnimation {
                overlay.postOnAnimation {
                    if (gen == activeGeneration) {
                        captureAndTranslate(gen, gateClockNanos(), trace)
                    } else {
                        trace.finish(ScanResult.CANCELLED.name, reason = "stale_before_capture")
                    }
                }
            }
        } else {
            captureAndTranslate(gen, gateClockNanos(), trace)
        }
    }

    companion object {
        const val ACTION_START = "com.translator.ACTION_START"
        const val ACTION_STOP = "com.translator.ACTION_STOP"
        const val ACTION_TOGGLE_ROI_DEBUG = "com.translator.ACTION_TOGGLE_ROI_DEBUG"
        const val ACTION_TOGGLE_FALLBACK_DEBUG = "com.translator.ACTION_TOGGLE_FALLBACK_DEBUG"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "realtime_translator_channel"
        private const val NOTIFICATION_ID = 1001
        private const val REQUEST_TOGGLE_ROI = 2001
        private const val REQUEST_TOGGLE_FALLBACK = 2002
        private const val TAG_FRAME = "FrameCoordinator"
        private const val TAG_BORDER = "BorderSampler"
        private const val TAG_OVERLAP = "BlockOverlap"
        private const val TAG_ROI = "DebugRoi"
        private const val TAG_FALLBACK = "TranslateFallback"
        private const val TAG_ROTATION = "RotationGuard"
        private const val CLEAN_FRAME_TIMEOUT_MS = 350L
        private const val TRANSLATE_TIMEOUT_MS = 3000L
        private const val BORDER_POLL_INTERVAL_MS = 500L
        private const val RESIZE_VERIFY_POLL_MS = 60L
    }

    override fun onCreate() {
        super.onCreate()
        val isDebugBuild = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        observability = ScanObservability(
            verboseEnabled = isDebugBuild,
            clockMs = { SystemClock.elapsedRealtime() },
            sink = { severity, tag, message ->
                when (severity) {
                    LogSeverity.INFO -> Log.i(tag, message)
                    LogSeverity.ERROR -> Log.e(tag, message)
                }
            }
        )
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        initTranslator()
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        screenOffReceiverRegistered = true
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
        if (intent?.action == ACTION_TOGGLE_ROI_DEBUG) {
            toggleRoiDebug("notification_action")
            return START_STICKY
        }
        if (intent?.action == ACTION_TOGGLE_FALLBACK_DEBUG) {
            toggleFallbackDebug("notification_action")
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
                val mpManager = applicationContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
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
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG_BORDER, "monitor_stop reason=MediaProjection.onStop")
                stopBorderMonitor()
                overlayView?.clear()
                resetState(ResetReason.PROJECTION_STOPPED)
                android.widget.Toast.makeText(
                    this@FloatingTranslatorService,
                    "Quyền chụp màn hình đã dừng — cần bắt đầu lại",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                stopSelf()
            }
        }
        mediaProjectionCallback = cb
        mp.registerCallback(cb, handler)

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        rotationGuard.onProjectionStarted(width, height)
        observability.startSession()
        frameCoordinator = FrameCoordinator(
            source = ImageReaderFrameSource(
                imageReader = reader,
                onImageAcquired = { img -> SpikeG10Probe.logFrame(img, windowManager) }
            ),
            logger = { event, details -> Log.d(TAG_FRAME, "$event $details") }
        )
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

    private fun captureAndTranslate(gen: Long, minTimestampNanos: Long, trace: ScanTrace) {
        val coordinator = frameCoordinator ?: run {
            overlayView?.visibility = View.VISIBLE
            trace.finish(ScanResult.FAILED.name, reason = "frame_coordinator_null", isError = true)
            finishScan(gen, ScanResult.FAILED)
            android.widget.Toast.makeText(
                this,
                "Chưa có quyền chụp màn hình — hãy mở lại app và cấp quyền",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }

        val bitmapExtractor: (com.translator.frame.CapturedFrame) -> Bitmap = { frame ->
            val rowPadding = frame.rowStride - frame.pixelStride * frame.width
            val bitmapWidth = frame.width + rowPadding / frame.pixelStride
            val rawBitmap = Bitmap.createBitmap(bitmapWidth, frame.height, Bitmap.Config.ARGB_8888)
            rawBitmap.copyPixelsFromBuffer(frame.buffer)
            if (rowPadding > 0) {
                Bitmap.createBitmap(rawBitmap, 0, 0, frame.width, frame.height).also {
                    rawBitmap.recycle()
                }
            } else {
                rawBitmap
            }
        }

        trace.markCaptureStarted()
        captureExecutor.execute {
            var frameResult = coordinator.pollCleanFrame(
                minTimestampNanos = minTimestampNanos,
                timeoutMs = CLEAN_FRAME_TIMEOUT_MS,
                isCancelled = { gen != activeGeneration },
                extractor = bitmapExtractor
            )
            // Fallback: on static screens or devices whose Image.timestamp clock differs from
            // elapsedRealtimeNanos(), read the latest available frame (overlay is already INVISIBLE).
            if (frameResult.outcome == FrameOutcome.TIMEOUT && gen == activeGeneration) {
                Log.w(TAG_FRAME, "clean_frame_timeout dropped=${frameResult.droppedCount}, falling back to latest frame")
                val fallbackResult = coordinator.withLatestFrame(
                    isCancelled = { gen != activeGeneration },
                    extractor = bitmapExtractor
                )
                if (fallbackResult.outcome == FrameOutcome.ACQUIRED) {
                    frameResult = fallbackResult.copy(droppedCount = frameResult.droppedCount)
                }
            }

            handler.post {
                // Immediately restore overlay visibility after clean-frame poll finishes
                overlayView?.visibility = View.VISIBLE
                trace.markCaptureFinished(
                    frameTimestampNanos = frameResult.timestampNanos,
                    droppedFrameCount = frameResult.droppedCount.toLong()
                )

                val cropped = frameResult.value
                if (gen != activeGeneration) {
                    cropped?.recycle()
                    trace.finish(ScanResult.CANCELLED.name, reason = "stale_after_capture")
                    return@post
                }

                when (frameResult.outcome) {
                    FrameOutcome.ACQUIRED -> {
                        if (cropped == null) {
                            trace.finish(ScanResult.FAILED.name, reason = "null_bitmap", isError = true)
                            finishScan(gen, ScanResult.FAILED)
                            return@post
                        }
                        val sizeCheck = rotationGuard.onFrameDimensions(cropped.width, cropped.height)
                        if (sizeCheck != ResizeCheckResult.READY) {
                            cropped.recycle()
                            trace.finish(
                                ScanResult.FAILED.name,
                                reason = "resize_$sizeCheck",
                                isError = sizeCheck == ResizeCheckResult.REQUIRES_RESTART
                            )
                            finishScan(gen, ScanResult.FAILED)
                            if (sizeCheck == ResizeCheckResult.REQUIRES_RESTART) {
                                notifyRestartRequired()
                            } else {
                                android.widget.Toast.makeText(
                                    this,
                                    "Khung hình chưa khớp kích thước sau xoay",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                            return@post
                        }
                        processCapturedBitmap(gen, cropped, trace)
                    }
                    FrameOutcome.CANCELLED -> {
                        cropped?.recycle()
                        trace.finish(ScanResult.CANCELLED.name, reason = "capture_cancelled")
                        finishScan(gen, ScanResult.CANCELLED)
                    }
                    FrameOutcome.TIMEOUT -> {
                        cropped?.recycle()
                        trace.finish(ScanResult.TIMEOUT.name, reason = "clean_frame_timeout")
                        finishScan(gen, ScanResult.TIMEOUT)
                        Log.w(TAG_FRAME, "clean_frame_timeout dropped=${frameResult.droppedCount}")
                        android.widget.Toast.makeText(
                            this,
                            "Không lấy được khung hình mới (timeout)",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    FrameOutcome.ERROR -> {
                        cropped?.recycle()
                        trace.finish(
                            ScanResult.FAILED.name,
                            reason = frameResult.errorMessage ?: "clean_frame_error",
                            isError = true
                        )
                        finishScan(gen, ScanResult.FAILED)
                        Log.e(TAG_FRAME, "clean_frame_error: ${frameResult.errorMessage}")
                        android.widget.Toast.makeText(
                            this,
                            "Lỗi chụp màn hình: ${frameResult.errorMessage ?: "unknown"}",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun processCapturedBitmap(gen: Long, cropped: Bitmap, trace: ScanTrace) {
        try {
            // Lightweight signature check to avoid re-running OCR on identical static frames
            val sig = computeQuickSignature(cropped)
            if (sig == lastSignature) {
                cropped.recycle()
                trace.finish(ScanResult.EMPTY.name, reason = "identical_frame_signature")
                finishScan(gen, ScanResult.EMPTY)
                return
            }
            lastSignature = sig

            trace.markOcrStarted()
            val input = InputImage.fromBitmap(cropped, 0)
            recognizer.process(input)
                .addOnSuccessListener { visionText ->
                    if (gen != activeGeneration) {
                        cropped.recycle()
                        trace.finish(ScanResult.CANCELLED.name, reason = "stale_after_ocr")
                        return@addOnSuccessListener
                    }

                    // Exclude floating bubble by screen coordinates instead of matching its label text
                    val bubbleBounds = bubbleView?.let { bv ->
                        val loc = IntArray(2)
                        bv.getLocationOnScreen(loc)
                        BoxBounds(
                            loc[0],
                            loc[1],
                            loc[0] + bv.width,
                            loc[1] + bv.height
                        )
                    }

                    // Filter out numbers, timers (00:18), ratios (50/100), stats, bubble region, and optional debug ROI
                    val rawCount = visionText.textBlocks.size
                    var roiFilteredCount = 0
                    val filteredOcrBlocks = visionText.textBlocks.mapNotNull { block ->
                        val box = block.boundingBox ?: return@mapNotNull null
                        val boxBounds = BoxBounds(box.left, box.top, box.right, box.bottom)
                        if (!ocrNoiseFilter.shouldKeep(block.text, boxBounds, bubbleBounds)) {
                            return@mapNotNull null
                        }
                        val t = ocrNoiseFilter.normalizeText(block.text)

                        if (!debugRoiFilter.allowsBlock(boxBounds, cropped.width, cropped.height)) {
                            roiFilteredCount++
                            return@mapNotNull null
                        }

                        val avgConfidence = if (block.lines.isNotEmpty()) {
                            block.lines.map { it.confidence }.average().toFloat()
                        } else {
                            0f
                        }
                        val isVertical = block.lines.size == 1 && box.height() > box.width() * 1.5f
                        OcrBlock(
                            text = t,
                            bounds = boxBounds,
                            confidence = avgConfidence,
                            isVertical = isVertical
                        )
                    }
                    Log.d(
                        TAG_ROI,
                        "scan_roi roi_debug=${debugRoiFilter.enabled} roi_filtered=$roiFilteredCount kept=${filteredOcrBlocks.size}"
                    )
                    val overlapResult = overlapResolver.resolve(
                        filteredOcrBlocks,
                        screenWidth = cropped.width,
                        screenHeight = cropped.height
                    )
                    val blocks = overlapResult.blocks
                    trace.markOcrFinished(
                        beforeFilter = rawCount,
                        filtered = (rawCount - blocks.size).coerceAtLeast(0),
                        remaining = blocks.size
                    )
                    if (blocks.isEmpty()) {
                        lastRenderedSignature = ""
                        overlayView?.clear()
                        cropped.recycle()
                        trace.finish(ScanResult.EMPTY.name, reason = "no_valid_ocr_blocks")
                        finishScan(gen, ScanResult.EMPTY)
                        android.widget.Toast.makeText(
                            this,
                            "Không tìm thấy chữ hợp lệ (raw=$rawCount, lọc=${rawCount - filteredOcrBlocks.size}, roi=$roiFilteredCount)",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        return@addOnSuccessListener
                    }

                    // Build a compact signature of detected blocks; skip redraw if nothing changed
                    val renderedSig = blocks.joinToString("|") {
                        val b = it.bounds
                        "${it.text.lowercase()}@${b.left / 24},${b.top / 24}"
                    }
                    if (renderedSig == lastRenderedSignature) {
                        cropped.recycle()
                        trace.finish(ScanResult.EMPTY.name, reason = "unchanged_ocr_signature")
                        finishScan(gen, ScanResult.EMPTY)
                        android.widget.Toast.makeText(
                            this,
                            "Nội dung chữ không đổi",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        return@addOnSuccessListener
                    }

                    trace.markTranslateStarted()
                    val results = mutableListOf<TranslatedBlock>()
                    val activeEntries = mutableListOf<ActiveOverlayBlock>()
                    var remaining = blocks.size
                    var fallbackCount = 0
                    var failedCount = 0
                    var timeoutCount = 0
                    val client = translator

                    fun finishIfReady() {
                        if (remaining == 0) {
                            trace.markTranslateFinished()
                            if (gen == activeGeneration) {
                                translationFallbackPolicy.logScanSummary(
                                    generation = gen,
                                    totalBlocks = blocks.size,
                                    fallbackBlocks = fallbackCount,
                                    failedCount = failedCount,
                                    timeoutCount = timeoutCount
                                )
                                if (results.isEmpty()) {
                                    lastRenderedSignature = ""
                                    overlayView?.clear()
                                    trace.finish(ScanResult.FAILED.name, reason = "all_translations_omitted", isError = true)
                                    finishScan(gen, ScanResult.FAILED)
                                } else {
                                    trace.markRenderStarted()
                                    lastRenderedSignature = renderedSig
                                    overlayView?.updateBlocks(results)
                                    trace.markRenderFinished(results.size)
                                    val applied = finishScan(gen, ScanResult.SUCCESS, results.size)
                                    trace.finish(ScanResult.SUCCESS.name)
                                    if (applied && stateMachine.state == OverlayState.SHOWING) {
                                        startBorderMonitor(activeEntries)
                                    }
                                }
                            } else {
                                trace.finish(ScanResult.CANCELLED.name, reason = "stale_after_translate")
                            }
                            if (!cropped.isRecycled) {
                                cropped.recycle()
                            }
                        }
                    }

                    for ((index, block) in blocks.withIndex()) {
                        val boxBounds = block.bounds
                        val rect = RectF(
                            boxBounds.left.toFloat(),
                            boxBounds.top.toFloat(),
                            boxBounds.right.toFloat(),
                            boxBounds.bottom.toFloat()
                        )
                        val baseline = try {
                            borderSampler.sample(cropped.width, cropped.height, boxBounds) { x, y ->
                                val c = cropped.getPixel(x, y)
                                BorderSampler.rgbToLuma(Color.red(c), Color.green(c), Color.blue(c))
                            }
                        } catch (t: Throwable) {
                            observability.logError("border_baseline_error", "msg=${t.message}")
                            null
                        }
                        val blockId = "b${gen}_$index"
                        val lum = sampleLuminance(cropped, rect)
                        val rawText = block.text
                        val cacheKey = "en|vi|mlkit|${rawText.lowercase()}"
                        val cached = translationCache[cacheKey]

                        fun recordBlock(translatedText: String, isFallback: Boolean = false) {
                            val tb = TranslatedBlock(translatedText, rect, lum, isFallback = isFallback)
                            results.add(tb)
                            if (isFallback) fallbackCount++
                            if (baseline != null) {
                                activeEntries.add(ActiveOverlayBlock(blockId, tb, boxBounds, baseline))
                            }
                        }

                        if (cached != null) {
                            recordBlock(cached, isFallback = false)
                            remaining--
                            finishIfReady()
                        } else if (client != null && translatorReady) {
                            val settled = AtomicBoolean(false)
                            val timeoutRunnable = Runnable {
                                if (settled.compareAndSet(false, true)) {
                                    timeoutCount++
                                    if (gen == activeGeneration) {
                                        val fallback = translationFallbackPolicy.resolveFailure(
                                            rawText,
                                            isTimeout = true
                                        )
                                        if (fallback != null) {
                                            recordBlock(fallback.text, isFallback = fallback.isFallback)
                                        }
                                    }
                                    remaining--
                                    finishIfReady()
                                }
                            }
                            handler.postDelayed(timeoutRunnable, TRANSLATE_TIMEOUT_MS)

                            client.translate(rawText)
                                .addOnSuccessListener { translated ->
                                    if (settled.compareAndSet(false, true)) {
                                        handler.removeCallbacks(timeoutRunnable)
                                        translationCache[cacheKey] = translated
                                        if (translationCache.size > 300) {
                                            val first = translationCache.keys.firstOrNull()
                                            if (first != null) translationCache.remove(first)
                                        }
                                        if (gen == activeGeneration) {
                                            recordBlock(translated, isFallback = false)
                                        }
                                        remaining--
                                        finishIfReady()
                                    }
                                }
                                .addOnFailureListener {
                                    if (settled.compareAndSet(false, true)) {
                                        handler.removeCallbacks(timeoutRunnable)
                                        failedCount++
                                        if (gen == activeGeneration) {
                                            val fallback = translationFallbackPolicy.resolveFailure(
                                                rawText,
                                                isTimeout = false
                                            )
                                            if (fallback != null) {
                                                recordBlock(fallback.text, isFallback = fallback.isFallback)
                                            }
                                        }
                                        remaining--
                                        finishIfReady()
                                    }
                                }
                        } else {
                            failedCount++
                            val fallback = translationFallbackPolicy.resolveModelUnavailable(rawText)
                            if (fallback != null) {
                                recordBlock(fallback.text, isFallback = fallback.isFallback)
                            }
                            remaining--
                            finishIfReady()
                        }
                    }
                }
                .addOnFailureListener { err ->
                    cropped.recycle()
                    trace.finish(
                        ScanResult.FAILED.name,
                        reason = err.message ?: "ocr_failed",
                        isError = true
                    )
                    finishScan(gen, ScanResult.FAILED)
                    android.widget.Toast.makeText(
                        this,
                        "Lỗi OCR: ${err.message ?: "unknown"}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
        } catch (t: Exception) {
            if (!cropped.isRecycled) cropped.recycle()
            trace.finish(
                ScanResult.FAILED.name,
                reason = t.message ?: t::class.java.simpleName,
                isError = true
            )
            finishScan(gen, ScanResult.FAILED)
            android.widget.Toast.makeText(
                this,
                "Lỗi xử lý ảnh: ${t.message ?: t::class.java.simpleName}",
                android.widget.Toast.LENGTH_SHORT
            ).show()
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
        var longPressTriggered = false
        val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong()
        val longPressRunnable = Runnable {
            if (!moved) {
                longPressTriggered = true
                bubble.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                toggleRoiDebug("bubble_long_press")
            }
        }

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    longPressTriggered = false
                    handler.removeCallbacks(longPressRunnable)
                    handler.postDelayed(longPressRunnable, longPressTimeoutMs)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    params.x = startX + dx
                    params.y = startY + dy
                    windowManager.updateViewLayout(bubble, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressTriggered) onBubbleTapped()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(bubble, params)
        bubbleView = bubble
        refreshDebugRoiOverlay()
        renderBubbleState(stateMachine.state)
    }

    private fun onBubbleTapped() {
        if (stateMachine.state == OverlayState.IDLE && !rotationGuard.canStartScan()) {
            if (rotationGuard.requiresRestart) {
                notifyRestartRequired()
            } else {
                android.widget.Toast.makeText(
                    this,
                    "Đang cập nhật kích thước sau xoay màn hình...",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        val (action, gen) = stateMachine.onBubbleTap()
        activeGeneration = stateMachine.generation
        when (action) {
            BubbleUiAction.START_SCAN -> {
                renderBubbleState(OverlayState.SCANNING)
                triggerSingleScan(gen)
            }
            BubbleUiAction.CLEAR_OVERLAY -> {
                stopBorderMonitor()
                lastRenderedSignature = ""
                overlayView?.clear()
                renderBubbleState(OverlayState.IDLE)
            }
            BubbleUiAction.NONE -> {
                // Ignore duplicate taps while SCANNING.
            }
        }
    }

    private fun startBorderMonitor(entries: List<ActiveOverlayBlock>) {
        stopBorderMonitor()
        if (entries.isEmpty()) return
        activeBlocks = entries.toMutableList()
        borderSampler.reset()
        borderMonitorRunning = true
        val monitorGen = borderMonitorGeneration
        Log.d(TAG_BORDER, "monitor_start gen=$monitorGen blocks=${activeBlocks.size}")
        handler.postDelayed(borderCheckRunnable, BORDER_POLL_INTERVAL_MS)
    }

    private fun stopBorderMonitor() {
        borderMonitorRunning = false
        borderMonitorGeneration++
        handler.removeCallbacks(borderCheckRunnable)
        activeBlocks.clear()
        borderSampler.reset()
    }

    private fun handleBorderSamplerError(reason: String) {
        Log.e(TAG_BORDER, "monitor_error clearing all blocks: $reason")
        observability.logError("border_sampler_error", "reason=${reason.replace(' ', '_')}")
        stopBorderMonitor()
        lastRenderedSignature = ""
        overlayView?.clear()
        resetState(ResetReason.SAMPLER_ERROR)
        android.widget.Toast.makeText(
            this,
            "Lỗi kiểm tra nền ($reason) — đã xóa overlay",
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    private fun runBorderCheckTick(monitorGen: Long) {
        if (!borderMonitorRunning || monitorGen != borderMonitorGeneration) return
        if (!MonitorStopPolicy.shouldKeepRunning(activeBlocks.size)) {
            Log.d(TAG_BORDER, "monitor_stop reason=no_active_blocks")
            stopBorderMonitor()
            return
        }
        val coordinator = frameCoordinator ?: run {
            handleBorderSamplerError("frameCoordinator=null")
            return
        }
        val snapshot = activeBlocks.map { it.id to it.bounds }

        captureExecutor.execute {
            val result = coordinator.withLatestFrame(
                isCancelled = { !borderMonitorRunning || monitorGen != borderMonitorGeneration }
            ) { frame ->
                snapshot.map { (id, bounds) ->
                    id to borderSampler.sampleFromFrame(frame, bounds)
                }
            }

            handler.post {
                if (!borderMonitorRunning || monitorGen != borderMonitorGeneration) return@post

                when (result.outcome) {
                    FrameOutcome.CANCELLED -> return@post
                    FrameOutcome.ERROR -> {
                        handleBorderSamplerError(result.errorMessage ?: "frame_error")
                        return@post
                    }
                    FrameOutcome.TIMEOUT -> {
                        // No new frame emitted (static screen) — keep blocks and poll again later.
                        handler.postDelayed(borderCheckRunnable, BORDER_POLL_INTERVAL_MS)
                        return@post
                    }
                    FrameOutcome.ACQUIRED -> {
                        val samplesById = result.value?.toMap() ?: run {
                            handleBorderSamplerError("empty_samples")
                            return@post
                        }
                        var removedCount = 0
                        val iterator = activeBlocks.iterator()
                        while (iterator.hasNext()) {
                            val block = iterator.next()
                            val currentSample = samplesById[block.id] ?: continue
                            val check = try {
                                borderSampler.evaluate(block.id, block.baseline, currentSample)
                            } catch (t: Throwable) {
                                handleBorderSamplerError(t.message ?: t::class.java.simpleName)
                                return@post
                            }
                            if (check.state == BorderEvidenceState.INVALID) {
                                iterator.remove()
                                removedCount++
                            }
                        }

                        if (removedCount > 0) {
                            val remainingCount = activeBlocks.size
                            val outcome = stateMachine.onBlocksInvalidated(removedCount, remainingCount)
                            activeGeneration = stateMachine.generation

                            if (remainingCount == 0) {
                                Log.d(TAG_BORDER, "monitor_stop reason=all_blocks_invalid")
                                stopBorderMonitor()
                                lastRenderedSignature = ""
                                overlayView?.clear()
                                // Order per G1.3: switch to IDLE / "Dịch" FIRST, then show hint.
                                renderBubbleState(OverlayState.IDLE)
                                if (outcome.shouldShowRescanHint) {
                                    showRescanHint()
                                }
                                return@post
                            } else {
                                overlayView?.updateBlocks(activeBlocks.map { it.translated })
                                if (outcome.shouldShowRescanHint) {
                                    showRescanHint()
                                }
                            }
                        }

                        if (borderMonitorRunning && monitorGen == borderMonitorGeneration) {
                            handler.postDelayed(borderCheckRunnable, BORDER_POLL_INTERVAL_MS)
                        }
                    }
                }
            }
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
        val toggleIntent = Intent(this, FloatingTranslatorService::class.java).apply {
            action = ACTION_TOGGLE_ROI_DEBUG
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val togglePendingIntent = PendingIntent.getService(
            this,
            REQUEST_TOGGLE_ROI,
            toggleIntent,
            pendingFlags
        )
        val roiActionLabel = if (debugRoiFilter.enabled) "ROI: BẬT" else "ROI: TẮT"
        val toggleAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_crop),
            roiActionLabel,
            togglePendingIntent
        ).build()

        val fallbackIntent = Intent(this, FloatingTranslatorService::class.java).apply {
            action = ACTION_TOGGLE_FALLBACK_DEBUG
        }
        val fallbackPendingIntent = PendingIntent.getService(
            this,
            REQUEST_TOGGLE_FALLBACK,
            fallbackIntent,
            pendingFlags
        )
        val fallbackLabel = if (translationFallbackPolicy.enabled) "OCR dự phòng: BẬT" else "OCR dự phòng: TẮT"
        val fallbackAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_edit),
            fallbackLabel,
            fallbackPendingIntent
        ).build()

        val modeHint = if (debugRoiFilter.enabled) {
            "Đang bật ROI debug (vùng thoại dưới)."
        } else {
            "Chạm nút nổi để dịch; giữ lâu để bật/tắt ROI debug."
        }
        return builder
            .setContentTitle("Realtime Translator đang chạy")
            .setContentText(modeHint)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .addAction(toggleAction)
            .addAction(fallbackAction)
            .build()
    }

    private fun toggleRoiDebug(source: String) {
        val enabled = debugRoiFilter.toggle(source)
        lastSignature = 0L
        lastRenderedSignature = ""
        refreshDebugRoiOverlay()
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
        val label = if (enabled) {
            "ROI Debug: BẬT (vùng thoại dưới)"
        } else {
            "ROI Debug: TẮT (toàn màn hình)"
        }
        android.widget.Toast.makeText(this, label, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun toggleFallbackDebug(source: String) {
        val enabled = translationFallbackPolicy.toggle(source)
        lastSignature = 0L
        lastRenderedSignature = ""
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
        val label = if (enabled) {
            "OCR dự phòng khi dịch lỗi: BẬT"
        } else {
            "OCR dự phòng khi dịch lỗi: TẮT"
        }
        android.widget.Toast.makeText(this, label, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun refreshDebugRoiOverlay() {
        val overlay = overlayView ?: return
        if (!debugRoiFilter.enabled) {
            overlay.setDebugRoiBounds(null)
            return
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val px = debugRoiFilter.pixelBounds(metrics.widthPixels, metrics.heightPixels)
        overlay.setDebugRoiBounds(
            RectF(px.left.toFloat(), px.top.toFloat(), px.right.toFloat(), px.bottom.toFloat())
        )
    }

    private fun notifyRestartRequired() {
        Log.e(TAG_ROTATION, "restart_required: ${RotationResizeGuard.RESTART_REQUIRED_MESSAGE}")
        observability.logError("rotation_restart_required", "expected=${rotationGuard.expectedWidth}x${rotationGuard.expectedHeight}")
        android.widget.Toast.makeText(
            this,
            RotationResizeGuard.RESTART_REQUIRED_MESSAGE,
            android.widget.Toast.LENGTH_LONG
        ).show()
    }

    private fun cancelResizeVerify() {
        resizeVerifyGeneration++
        handler.removeCallbacks(resizeVerifyRunnable)
    }

    private fun verifyResizedFrameTick(verifyGen: Long) {
        if (verifyGen != resizeVerifyGeneration || !rotationGuard.awaitingResizeMatch) return
        val coordinator = frameCoordinator ?: run {
            rotationGuard.onVerificationTimeout()
            notifyRestartRequired()
            return
        }

        captureExecutor.execute {
            val result = coordinator.withLatestFrame(
                isCancelled = { verifyGen != resizeVerifyGeneration }
            ) { frame ->
                frame.width to frame.height
            }

            handler.post {
                if (verifyGen != resizeVerifyGeneration) return@post
                when (result.outcome) {
                    FrameOutcome.CANCELLED -> return@post
                    FrameOutcome.ACQUIRED -> {
                        val (fw, fh) = result.value ?: return@post
                        val check = rotationGuard.onFrameDimensions(fw, fh)
                        Log.i(
                            TAG_ROTATION,
                            "verify_frame got=${fw}x${fh} expected=${rotationGuard.expectedWidth}x${rotationGuard.expectedHeight} result=$check"
                        )
                        when (check) {
                            ResizeCheckResult.READY -> Unit
                            ResizeCheckResult.AWAITING_SIZE_MATCH ->
                                handler.postDelayed(resizeVerifyRunnable, RESIZE_VERIFY_POLL_MS)
                            ResizeCheckResult.REQUIRES_RESTART -> notifyRestartRequired()
                        }
                    }
                    FrameOutcome.TIMEOUT -> {
                        val check = rotationGuard.onFrameDimensions(-1, -1)
                        if (check == ResizeCheckResult.REQUIRES_RESTART) {
                            Log.w(TAG_ROTATION, "verify_timeout waiting for resized frame")
                            notifyRestartRequired()
                        } else {
                            handler.postDelayed(resizeVerifyRunnable, RESIZE_VERIFY_POLL_MS)
                        }
                    }
                    FrameOutcome.ERROR -> {
                        Log.e(TAG_ROTATION, "verify_error: ${result.errorMessage}")
                        rotationGuard.onVerificationTimeout()
                        notifyRestartRequired()
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val newW = metrics.widthPixels
        val newH = metrics.heightPixels
        val newDpi = metrics.densityDpi

        if (!rotationGuard.hasDimensionChanged(newW, newH)) {
            return
        }

        // Section 1.6 step 1: increment generation, cancel active scans, clear blocks, state -> IDLE
        cancelResizeVerify()
        stopBorderMonitor()
        lastSignature = 0L
        lastRenderedSignature = ""
        overlayView?.clear()
        refreshDebugRoiOverlay()
        resetState(ResetReason.ROTATION)

        val vd = virtualDisplay
        if (vd == null) {
            rotationGuard.onResizeRequested(newW, newH, resizeSucceeded = false)
            notifyRestartRequired()
            return
        }

        // Section 1.6 step 2: resize existing VirtualDisplay (never create a second VirtualDisplay)
        val resizeSucceeded = try {
            vd.resize(newW, newH, newDpi)
            Log.i(TAG_ROTATION, "resize_ok requested=${newW}x${newH} dpi=$newDpi")
            Log.i(SpikeG10Probe.TAG, "RESIZE_OK requested=${newW}x${newH} dpi=$newDpi")
            true
        } catch (t: Throwable) {
            Log.e(TAG_ROTATION, "resize_fail: ${t::class.java.simpleName}: ${t.message}")
            Log.e(SpikeG10Probe.TAG, "RESIZE_FAIL: ${t::class.java.simpleName}: ${t.message}")
            false
        }

        val reqResult = rotationGuard.onResizeRequested(newW, newH, resizeSucceeded)
        if (reqResult == ResizeCheckResult.REQUIRES_RESTART) {
            notifyRestartRequired()
            return
        }

        // Section 1.6 step 3: confirm first frame matches new dimensions before allowing scans
        ++resizeVerifyGeneration
        handler.postDelayed(resizeVerifyRunnable, RESIZE_VERIFY_POLL_MS)
    }

    override fun onDestroy() {
        cancelResizeVerify()
        stopBorderMonitor()
        resetState(ResetReason.USER_STOP)
        if (screenOffReceiverRegistered) {
            try {
                unregisterReceiver(screenOffReceiver)
            } catch (_: IllegalArgumentException) {
            }
            screenOffReceiverRegistered = false
        }
        activeGeneration++
        handler.removeCallbacksAndMessages(null)
        captureExecutor.shutdownNow()
        frameCoordinator?.let { fc ->
            val c = fc.snapshotCounters()
            Log.d(TAG_FRAME, "onDestroy counters acquired=${c.acquired} closed=${c.closed} dropped=${c.dropped}")
        }
        frameCoordinator = null
        bubbleView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        bubbleView = null
        overlayView = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjectionCallback?.let { cb ->
            try {
                mediaProjection?.unregisterCallback(cb)
            } catch (_: Throwable) {
            }
        }
        mediaProjectionCallback = null
        mediaProjection?.stop()
        mediaProjection = null
        translator?.close()
        recognizer.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
