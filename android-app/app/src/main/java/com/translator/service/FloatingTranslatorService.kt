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

    // Auto-detected clock domain matching Image.getTimestamp() (elapsedRealtimeNanos vs nanoTime)
    @Volatile
    private var useNanoTimeClock: Boolean? = null
    private fun gateClockNowNanos(): Long =
        if (useNanoTimeClock == true) System.nanoTime() else SystemClock.elapsedRealtimeNanos()

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var translator: Translator? = null
    private var translatorReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val stateMachine = OverlayStateMachine()
    @Volatile
    private var activeGeneration = 0L
    private var lastSignature = 0L
    private var lastRenderedSignature = ""
    private var lastStatusMessage: String? = null
    private var autoModeActive = false
    private var isAutoScanInFlight = false
    private var lastBlockScreenBounds: List<BoxBounds> = emptyList()
    private var dirtyBaseline: IntArray? = null
    private var dirtyThumbWidth = 0
    private var dirtyThumbHeight = 0
    private var lastCleanScanAtMs = 0L
    private var unchangedStreak = 0
    private var needsInitialAutoScan = false
    private var autoWatchGeneration = 0L
    private val autoWatchRunnable = object : Runnable {
        override fun run() {
            if (!autoModeActive) return
            val watchGen = autoWatchGeneration
            if (stateMachine.state != OverlayState.SCANNING && rotationGuard.canStartScan()) {
                runAutoWatchTick(watchGen)
            } else if (autoModeActive && watchGen == autoWatchGeneration) {
                handler.postDelayed(this, AUTO_POLL_INTERVAL_MS)
            }
        }
    }
    private val resetBubbleLabelRunnable = Runnable {
        if (!autoModeActive && stateMachine.state == OverlayState.IDLE) {
            renderBubbleState(OverlayState.IDLE)
        }
    }
    private val translationCache = LinkedHashMap<String, String>(256, 0.75f, true)

    private data class ActiveOverlayBlock(
        val id: String,
        val translated: TranslatedBlock,
        val bounds: BoxBounds,
        val baseline: BorderSample
    )

    private data class ThumbnailDiff(
        val totalChanged: Int,
        val globalRatio: Float,
        val blockRegionChanged: Boolean,
        val maxStripRatio: Float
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
                stopAutoMode(clearOverlay = true)
                resetState(ResetReason.SCREEN_OFF)
            }
        }
    }

    private var pendingDirty = false
    private var pendingDirtyClearFirst = false
    private val pendingRetryRunnable = Runnable {
        if (!autoModeActive || !pendingDirty || isAutoScanInFlight) return@Runnable
        pendingDirty = false
        val clearFirst = pendingDirtyClearFirst
        pendingDirtyClearFirst = false
        if (clearFirst) {
            unchangedStreak = 0
        }
        startAutoRescan(clearFirst = clearFirst)
    }

    private fun startAutoWatch() {
        stopAutoWatch()
        if (!autoModeActive) return
        val watchGen = autoWatchGeneration
        handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
        Log.d(TAG_FRAME, "auto_watch_start gen=$watchGen")
    }

    private fun stopAutoWatch() {
        autoWatchGeneration++
        pendingDirty = false
        pendingDirtyClearFirst = false
        handler.removeCallbacks(autoWatchRunnable)
        handler.removeCallbacks(pendingRetryRunnable)
    }

    private fun stopAutoMode(clearOverlay: Boolean) {
        autoModeActive = false
        isAutoScanInFlight = false
        needsInitialAutoScan = false
        pendingDirty = false
        pendingDirtyClearFirst = false
        stopAutoWatch()
        stopBorderMonitor()
        lastSignature = 0L
        lastRenderedSignature = ""
        lastBlockScreenBounds = emptyList()
        dirtyBaseline = null
        unchangedStreak = 0
        overlayView?.visibility = View.VISIBLE
        if (clearOverlay) {
            overlayView?.clear()
        }
    }

    private fun finishScan(gen: Long, result: ScanResult, blockCount: Int = 0): Boolean {
        val outcome = stateMachine.onScanFinished(gen, result, blockCount)
        activeGeneration = stateMachine.generation
        if (outcome.applied) {
            isAutoScanInFlight = false
            // Keep green "Đang" while auto mode stays active so the bubble doesn't bounce back to "Dịch".
            if (autoModeActive) {
                renderBubbleState(OverlayState.SHOWING)
            } else {
                renderBubbleState(outcome.newState)
            }
        }
        return outcome.applied
    }

    private fun resetState(reason: ResetReason) {
        val outcome = stateMachine.cancelOrReset(reason)
        activeGeneration = stateMachine.generation
        isAutoScanInFlight = false
        activeScanTrace?.let { trace ->
            trace.finish(
                outcome = ScanResult.CANCELLED.name,
                reason = reason.name,
                isError = reason == ResetReason.SAMPLER_ERROR
            )
            activeScanTrace = null
        }
        if (outcome.applied || reason != ResetReason.USER_STOP) {
            renderBubbleState(if (autoModeActive) OverlayState.SHOWING else stateMachine.state)
        }
        if (outcome.shouldShowRescanHint && !autoModeActive) {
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

    private fun reportStatus(
        shortLabel: String,
        detail: String,
        isError: Boolean = false,
        showToast: Boolean = true
    ) {
        lastStatusMessage = detail
        if (isError) {
            observability.logError("scan_status", detail.replace(' ', '_'))
        } else {
            Log.i(TAG_FRAME, "status=$shortLabel | $detail")
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
        if (showToast) {
            try {
                android.widget.Toast.makeText(this, detail, android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
        if (!autoModeActive && stateMachine.state == OverlayState.IDLE) {
            val tv = bubbleView as? TextView ?: return
            handler.removeCallbacks(resetBubbleLabelRunnable)
            tv.text = shortLabel
            handler.postDelayed(resetBubbleLabelRunnable, 2200L)
        }
    }

    private fun renderBubbleState(state: OverlayState) {
        handler.removeCallbacks(resetBubbleLabelRunnable)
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

    private fun startAutoRescan(clearFirst: Boolean) {
        if (!autoModeActive || !rotationGuard.canStartScan()) return
        if (stateMachine.state == OverlayState.SHOWING) {
            stateMachine.onBubbleTap()
        }
        if (stateMachine.state != OverlayState.IDLE) return
        val (action, gen) = stateMachine.onBubbleTap()
        activeGeneration = stateMachine.generation
        if (action == BubbleUiAction.START_SCAN) {
            isAutoScanInFlight = true
            // Stay green "Đang" quietly during automatic background rescans
            renderBubbleState(OverlayState.SHOWING)
            triggerScan(gen, clearFirst = clearFirst, isAuto = true)
        }
    }

    private fun triggerScan(gen: Long, clearFirst: Boolean, isAuto: Boolean) {
        stopBorderMonitor()
        lastSignature = 0L
        lastCleanScanAtMs = SystemClock.uptimeMillis()
        if (clearFirst) {
            lastRenderedSignature = ""
        }
        val trace = observability.startScan(gen)
        activeScanTrace = trace
        val overlay = overlayView
        val hasDrawnBlocks = overlay?.hasBlocks() == true
        if (clearFirst) {
            overlay?.clear()
        }

        // Only allow stale fallback when overlay is already empty/cleared (prevents self-translation)
        val allowStale = !hasDrawnBlocks || clearFirst

        if (overlay != null && hasDrawnBlocks) {
            // Keep existing text drawn while briefly hiding for 2 compositor frames to avoid blanking
            overlay.visibility = View.INVISIBLE
            overlay.postOnAnimation {
                overlay.postOnAnimation {
                    if (gen == activeGeneration) {
                        captureAndTranslate(gen, gateClockNowNanos(), trace, allowStale, isAuto)
                    } else {
                        overlay.visibility = View.VISIBLE
                        trace.finish(ScanResult.CANCELLED.name, reason = "stale_before_capture")
                        if (!isAuto) {
                            reportStatus("Hủy", "Bị hủy trước khi chụp", isError = false)
                        }
                    }
                }
            }
        } else {
            captureAndTranslate(
                gen = gen,
                minTimestampNanos = Long.MIN_VALUE,
                trace = trace,
                allowStaleFallback = true,
                isAuto = isAuto
            )
        }
    }

    private fun scheduleDirtyBaselineRefresh(gen: Long) {
        if (!autoModeActive) return
        val overlay = overlayView ?: return
        overlay.postOnAnimation {
            overlay.postOnAnimation {
                if (!autoModeActive || gen != activeGeneration) return@postOnAnimation
                val coordinator = frameCoordinator ?: return@postOnAnimation
                val bubbleBounds = getBubbleScreenBounds(paddingPx = 8)
                val roiBounds = getActiveRoiBounds()
                captureExecutor.execute {
                    val result = coordinator.withLatestFrame(
                        isCancelled = { !autoModeActive || gen != activeGeneration }
                    ) { frame ->
                        Triple(
                            extractThumbnail(frame, bubbleBounds, roiBounds),
                            frame.width,
                            frame.height
                        )
                    }
                    handler.post {
                        if (!autoModeActive || gen != activeGeneration) return@post
                        if (result.outcome == FrameOutcome.ACQUIRED) {
                            val (thumb, fw, fh) = result.value ?: return@post
                            dirtyBaseline = thumb
                            dirtyThumbWidth = fw
                            dirtyThumbHeight = fh
                        }
                    }
                }
            }
        }
    }

    private fun runAutoWatchTick(watchGen: Long) {
        if (!autoModeActive || watchGen != autoWatchGeneration) return
        val coordinator = frameCoordinator ?: run {
            handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
            return
        }
        val bubbleBounds = getBubbleScreenBounds(paddingPx = 8)
        val roiBounds = getActiveRoiBounds()
        val blockBoundsSnapshot = lastBlockScreenBounds

        captureExecutor.execute {
            val result = coordinator.withLatestFrame(
                isCancelled = { !autoModeActive || watchGen != autoWatchGeneration }
            ) { frame ->
                Triple(
                    extractThumbnail(frame, bubbleBounds, roiBounds),
                    frame.width,
                    frame.height
                )
            }

            handler.post {
                if (!autoModeActive || watchGen != autoWatchGeneration) return@post
                if (stateMachine.state == OverlayState.SCANNING || !rotationGuard.canStartScan()) {
                    handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                    return@post
                }

                when (result.outcome) {
                    FrameOutcome.ACQUIRED -> {
                        val (currThumb, imgW, imgH) = result.value ?: run {
                            handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                            return@post
                        }
                        val prevThumb = dirtyBaseline
                        if (prevThumb == null || prevThumb.size != currThumb.size) {
                            dirtyBaseline = currThumb
                            dirtyThumbWidth = imgW
                            dirtyThumbHeight = imgH
                            if (needsInitialAutoScan) {
                                startAutoRescan(clearFirst = false)
                            }
                            handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                            return@post
                        }

                        if (needsInitialAutoScan) {
                            dirtyBaseline = currThumb
                            dirtyThumbWidth = imgW
                            dirtyThumbHeight = imgH
                            startAutoRescan(clearFirst = false)
                            handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                            return@post
                        }

                        if (imgW != dirtyThumbWidth || imgH != dirtyThumbHeight) {
                            dirtyBaseline = currThumb
                            dirtyThumbWidth = imgW
                            dirtyThumbHeight = imgH
                            lastBlockScreenBounds = emptyList()
                            unchangedStreak = 0
                            startAutoRescan(clearFirst = true)
                            handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                            return@post
                        }

                        val diff = compareThumbnails(prevThumb, currThumb, blockBoundsSnapshot, imgW, imgH)
                        val now = SystemClock.uptimeMillis()
                        // P3: Hard cap minGap at 1000ms so unchangedStreak never exceeds budget.
                        val minGap = if (diff.globalRatio >= 0.20f) {
                            MIN_AUTO_RESCAN_GAP_MS
                        } else {
                            (MIN_AUTO_RESCAN_GAP_MS + unchangedStreak * 200L)
                                .coerceIn(MIN_AUTO_RESCAN_GAP_MS, MAX_AUTO_RESCAN_GAP_MS)
                        }

                        val shouldRescan = if (blockBoundsSnapshot.isEmpty()) {
                            diff.totalChanged >= 4 || diff.globalRatio >= 0.015f
                        } else {
                            diff.blockRegionChanged || diff.globalRatio >= 0.12f || diff.maxStripRatio >= 0.22f
                        }
                        if (shouldRescan) {
                            val isMajorSceneChange = diff.globalRatio >= 0.28f
                            val elapsed = now - lastCleanScanAtMs
                            if (elapsed >= minGap) {
                                pendingDirty = false
                                handler.removeCallbacks(pendingRetryRunnable)
                                if (isMajorSceneChange) {
                                    unchangedStreak = 0
                                }
                                // Keep dirtyBaseline until clean capture + OCR succeeds so timeouts retry cleanly
                                startAutoRescan(clearFirst = isMajorSceneChange)
                            } else {
                                // P2: Schedule retry when minGap expires even if no new frame arrives.
                                pendingDirty = true
                                pendingDirtyClearFirst = pendingDirtyClearFirst || isMajorSceneChange
                                val waitMs = (minGap - elapsed).coerceAtLeast(16L)
                                handler.removeCallbacks(pendingRetryRunnable)
                                handler.postDelayed(pendingRetryRunnable, waitMs)
                            }
                        }
                        handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                    }
                    FrameOutcome.TIMEOUT,
                    FrameOutcome.CANCELLED -> {
                        handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                    }
                    FrameOutcome.ERROR -> {
                        Log.e(TAG_FRAME, "auto_watch_error: ${result.errorMessage}")
                        handler.postDelayed(autoWatchRunnable, AUTO_POLL_INTERVAL_MS)
                    }
                }
            }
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
        private const val AUTO_POLL_INTERVAL_MS = 550L
        private const val MIN_AUTO_RESCAN_GAP_MS = 450L
        private const val MAX_AUTO_RESCAN_GAP_MS = 1000L
        private const val GRID_COLS = 32
        private const val GRID_ROWS = 48
        private const val CELL_DIFF_THRESHOLD = 54
        private const val MASKED_PIXEL = -1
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
            .addOnSuccessListener {
                translatorReady = true
                if (autoModeActive) {
                    lastSignature = 0L
                    lastRenderedSignature = ""
                    dirtyBaseline = null
                    unchangedStreak = 0
                    if (stateMachine.state != OverlayState.SCANNING) {
                        startAutoRescan(clearFirst = false)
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
        if (intent?.action == SpikeG10Probe.ACTION_SPIKE_TEST_SECOND_VD) {
            SpikeG10Probe.testSecondVirtualDisplay(mediaProjection, windowManager, handler)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TOGGLE_ROI_DEBUG) {
            toggleRoiDebug("notification_action")
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TOGGLE_FALLBACK_DEBUG) {
            toggleFallbackDebug("notification_action")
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
            Log.e(TAG_FRAME, "startForeground failed: ${e.message}")
            android.widget.Toast.makeText(
                this,
                "Lỗi startForeground: ${e.message}",
                android.widget.Toast.LENGTH_LONG
            ).show()
            stopSelf()
            return START_NOT_STICKY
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
                Log.e(TAG_FRAME, "MediaProjection startup failed: ${e.message}")
                virtualDisplay?.release()
                virtualDisplay = null
                imageReader?.close()
                imageReader = null
                mediaProjection?.stop()
                mediaProjection = null
                android.widget.Toast.makeText(
                    this,
                    "Lỗi MediaProjection: ${e.message}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                stopSelf()
                return START_NOT_STICKY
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
        return START_NOT_STICKY
    }

    private fun setupVirtualDisplay(mp: MediaProjection) {
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG_BORDER, "monitor_stop reason=MediaProjection.onStop")
                stopAutoMode(clearOverlay = true)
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
                onImageAcquired = { img ->
                    if (useNanoTimeClock == null) {
                        val ts = img.timestamp
                        val dNano = abs(System.nanoTime() - ts)
                        val dElapsed = abs(SystemClock.elapsedRealtimeNanos() - ts)
                        useNanoTimeClock = dNano < dElapsed
                        Log.i(
                            SpikeG10Probe.TAG,
                            "CLOCK_SELECTED useNanoTime=$useNanoTimeClock dNanoMs=${dNano / 1_000_000} dElapsedMs=${dElapsed / 1_000_000}"
                        )
                    }
                    SpikeG10Probe.logFrame(img, windowManager)
                }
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

    private fun captureAndTranslate(
        gen: Long,
        minTimestampNanos: Long,
        trace: ScanTrace,
        allowStaleFallback: Boolean,
        isAuto: Boolean
    ) {
        val coordinator = frameCoordinator ?: run {
            overlayView?.visibility = View.VISIBLE
            trace.finish(ScanResult.FAILED.name, reason = "frame_coordinator_null", isError = true)
            stopAutoMode(clearOverlay = true)
            finishScan(gen, ScanResult.FAILED)
            reportStatus("NoMP", "Chưa có quyền chụp màn hình — mở lại app và cấp quyền", isError = true)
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
            val frameResult = coordinator.pollCleanFrame(
                minTimestampNanos = minTimestampNanos,
                timeoutMs = CLEAN_FRAME_TIMEOUT_MS,
                isCancelled = { gen != activeGeneration },
                allowStaleFallbackOnTimeout = allowStaleFallback,
                onDiscardFallback = { bmp ->
                    if (!bmp.isRecycled) bmp.recycle()
                },
                extractor = bitmapExtractor
            )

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
                    if (!isAuto) {
                        reportStatus("Hủy", "Bị hủy sau khi chụp (gen cũ)", isError = false)
                    }
                    return@post
                }

                when (frameResult.outcome) {
                    FrameOutcome.ACQUIRED -> {
                        if (cropped == null) {
                            trace.finish(ScanResult.FAILED.name, reason = "null_bitmap", isError = true)
                            finishScan(gen, ScanResult.FAILED)
                            reportStatus("Null", "Ảnh chụp bị rỗng (null bitmap)", isError = true, showToast = !isAuto)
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
                                stopAutoMode(clearOverlay = true)
                                reportStatus("Rst", RotationResizeGuard.RESTART_REQUIRED_MESSAGE, isError = true)
                            } else {
                                reportStatus(
                                    "Size",
                                    "Sai kích thước: ảnh=${cropped.width}x${cropped.height} cần=${rotationGuard.expectedWidth}x${rotationGuard.expectedHeight}",
                                    isError = true,
                                    showToast = !isAuto
                                )
                            }
                            return@post
                        }
                        needsInitialAutoScan = false
                        processCapturedBitmap(gen, cropped, trace, isAuto = isAuto)
                    }
                    FrameOutcome.CANCELLED -> {
                        cropped?.recycle()
                        trace.finish(ScanResult.CANCELLED.name, reason = "capture_cancelled")
                        finishScan(gen, ScanResult.CANCELLED)
                        if (!isAuto) {
                            reportStatus("Hủy", "Chụp màn hình bị hủy", isError = false)
                        }
                    }
                    FrameOutcome.TIMEOUT -> {
                        cropped?.recycle()
                        trace.finish(ScanResult.TIMEOUT.name, reason = "clean_frame_timeout")
                        finishScan(gen, ScanResult.TIMEOUT)
                        Log.w(TAG_FRAME, "clean_frame_timeout dropped=${frameResult.droppedCount} isAuto=$isAuto")
                        if (!isAuto) {
                            reportStatus("TO", "Không nhận được khung hình nào (d=${frameResult.droppedCount})", isError = true)
                        }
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
                        reportStatus("Lỗi", "Lỗi chụp màn hình: ${frameResult.errorMessage ?: "unknown"}", isError = true, showToast = !isAuto)
                    }
                }
            }
        }
    }

    private fun processCapturedBitmap(gen: Long, cropped: Bitmap, trace: ScanTrace, isAuto: Boolean) {
        try {
            // Lightweight signature check to avoid re-running OCR on identical static frames
            val sig = computeQuickSignature(cropped)
            if (sig == lastSignature && lastSignature != 0L) {
                cropped.recycle()
                unchangedStreak = (unchangedStreak + 1).coerceAtMost(6)
                trace.finish(ScanResult.EMPTY.name, reason = "identical_frame_signature")
                finishScan(gen, ScanResult.EMPTY)
                scheduleDirtyBaselineRefresh(gen)
                if (!isAuto) {
                    reportStatus("Same", "Khung hình không đổi", isError = false)
                }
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
                    val bubbleBounds = getBubbleScreenBounds(paddingPx = 8)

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
                        lastBlockScreenBounds = emptyList()
                        unchangedStreak = 0
                        overlayView?.clear()
                        cropped.recycle()
                        trace.finish(ScanResult.EMPTY.name, reason = "no_valid_ocr_blocks")
                        finishScan(gen, ScanResult.EMPTY)
                        scheduleDirtyBaselineRefresh(gen)
                        if (!isAuto) {
                            reportStatus(
                                "0ch",
                                "0 chữ hợp lệ (raw=$rawCount, lọc=${rawCount - filteredOcrBlocks.size}, roi=$roiFilteredCount)",
                                isError = false
                            )
                        }
                        return@addOnSuccessListener
                    }

                    // Build a compact signature of detected blocks; skip redraw if nothing changed
                    val renderedSig = blocks.joinToString("|") {
                        val b = it.bounds
                        "${it.text.lowercase()}@${b.left / 24},${b.top / 24}"
                    }
                    if (renderedSig == lastRenderedSignature) {
                        cropped.recycle()
                        unchangedStreak = (unchangedStreak + 1).coerceAtMost(6)
                        trace.finish(ScanResult.EMPTY.name, reason = "unchanged_ocr_signature")
                        finishScan(gen, ScanResult.EMPTY)
                        scheduleDirtyBaselineRefresh(gen)
                        if (!isAuto) {
                            reportStatus("Same", "Nội dung chữ không đổi", isError = false)
                        }
                        return@addOnSuccessListener
                    }

                    // Compute overlay origin offset so MediaProjection coords align pixel-for-pixel even with cutouts
                    val overlayLoc = IntArray(2)
                    val overlay = overlayView
                    val offsetX = if (overlay != null) {
                        overlay.getLocationOnScreen(overlayLoc)
                        overlayLoc[0].toFloat()
                    } else 0f
                    val offsetY = if (overlay != null) overlayLoc[1].toFloat() else 0f

                    val newScreenBounds = blocks.map { it.bounds }
                    trace.markTranslateStarted()
                    val results = mutableListOf<TranslatedBlock>()
                    val activeEntries = mutableListOf<ActiveOverlayBlock>()
                    var remaining = blocks.size
                    var fallbackCount = 0
                    var failedCount = 0
                    var timeoutCount = 0
                    var usedModelUnavailable = false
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
                                    lastBlockScreenBounds = newScreenBounds
                                    unchangedStreak = 0
                                    overlayView?.clear()
                                    if (failedCount > 0 || timeoutCount > 0) {
                                        trace.finish(ScanResult.FAILED.name, reason = "all_translations_omitted", isError = true)
                                        finishScan(gen, ScanResult.FAILED)
                                        reportStatus(
                                            "Omit",
                                            "Dịch thất bại hết (blocks=${blocks.size}, fail=$failedCount, to=$timeoutCount, fb=${translationFallbackPolicy.enabled})",
                                            isError = true,
                                            showToast = !isAuto
                                        )
                                    } else {
                                        // All detected blocks translated identically to source (e.g. proper names)
                                        lastRenderedSignature = renderedSig
                                        trace.finish(ScanResult.SUCCESS.name, reason = "all_identical_skipped")
                                        finishScan(gen, ScanResult.SUCCESS, 0)
                                    }
                                    scheduleDirtyBaselineRefresh(gen)
                                } else {
                                    lastStatusMessage = "Đã dịch ${results.size} block (fb=$fallbackCount)"
                                    trace.markRenderStarted()
                                    lastRenderedSignature = if (usedModelUnavailable) "" else renderedSig
                                    lastBlockScreenBounds = newScreenBounds
                                    unchangedStreak = 0
                                    overlayView?.updateBlocks(results)
                                    trace.markRenderFinished(results.size)
                                    val applied = finishScan(gen, ScanResult.SUCCESS, results.size)
                                    trace.finish(ScanResult.SUCCESS.name)
                                    try {
                                        val manager = getSystemService(NotificationManager::class.java)
                                        manager.notify(NOTIFICATION_ID, buildNotification())
                                    } catch (_: Throwable) {
                                    }
                                    // When autoModeActive is true, runAutoWatchTick is the single source of truth
                                    if (!autoModeActive && applied && stateMachine.state == OverlayState.SHOWING) {
                                        startBorderMonitor(activeEntries)
                                    }
                                    scheduleDirtyBaselineRefresh(gen)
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
                        val screenRect = RectF(
                            boxBounds.left.toFloat(),
                            boxBounds.top.toFloat(),
                            boxBounds.right.toFloat(),
                            boxBounds.bottom.toFloat()
                        )
                        val overlayRect = RectF(
                            screenRect.left - offsetX,
                            screenRect.top - offsetY,
                            screenRect.right - offsetX,
                            screenRect.bottom - offsetY
                        )
                        val baseline = if (!autoModeActive) {
                            try {
                                borderSampler.sample(cropped.width, cropped.height, boxBounds) { x, y ->
                                    val c = cropped.getPixel(x, y)
                                    BorderSampler.rgbToLuma(Color.red(c), Color.green(c), Color.blue(c))
                                }
                            } catch (t: Throwable) {
                                observability.logError("border_baseline_error", "msg=${t.message}")
                                null
                            }
                        } else {
                            null
                        }
                        val blockId = "b${gen}_$index"
                        val lum = sampleLuminance(cropped, screenRect)
                        val rawText = block.text
                        val cacheKey = "en|vi|mlkit|${rawText.lowercase()}"
                        val cached = translationCache[cacheKey]

                        fun recordBlock(translatedText: String, isFallback: Boolean = false) {
                            if (!isFallback && translatedText.trim().equals(rawText, ignoreCase = true)) {
                                return
                            }
                            val tb = TranslatedBlock(translatedText, overlayRect, lum, isFallback = isFallback)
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
                            usedModelUnavailable = true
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
                    reportStatus("OCR!", "Lỗi OCR: ${err.message ?: "unknown"}", isError = true, showToast = !isAuto)
                }
        } catch (t: Exception) {
            if (!cropped.isRecycled) cropped.recycle()
            trace.finish(
                ScanResult.FAILED.name,
                reason = t.message ?: t::class.java.simpleName,
                isError = true
            )
            finishScan(gen, ScanResult.FAILED)
            reportStatus("Err", "Lỗi xử lý ảnh: ${t.message ?: t::class.java.simpleName}", isError = true, showToast = !isAuto)
        }
    }

    private fun getBubbleScreenBounds(paddingPx: Int = 0): BoxBounds? {
        val bv = bubbleView ?: return null
        if (bv.width == 0 || bv.height == 0) return null
        val loc = IntArray(2)
        bv.getLocationOnScreen(loc)
        return BoxBounds(
            left = loc[0] - paddingPx,
            top = loc[1] - paddingPx,
            right = loc[0] + bv.width + paddingPx,
            bottom = loc[1] + bv.height + paddingPx
        )
    }

    private fun getActiveRoiBounds(): BoxBounds? {
        if (!debugRoiFilter.enabled) return null
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return debugRoiFilter.pixelBounds(metrics.widthPixels, metrics.heightPixels)
    }

    /**
     * Zero-allocation 32x48 RGB thumbnail directly from CapturedFrame.buffer.
     * Masks out the floating bubble and (when enabled) pixels outside the debug ROI.
     */
    private fun extractThumbnail(
        frame: com.translator.frame.CapturedFrame,
        bubbleBounds: BoxBounds?,
        roiBounds: BoxBounds?
    ): IntArray {
        val out = IntArray(GRID_COLS * GRID_ROWS)
        val buffer = frame.buffer
        val width = frame.width
        val height = frame.height
        val rowStride = frame.rowStride
        val pixelStride = frame.pixelStride
        val limit = buffer.limit()

        for (gy in 0 until GRID_ROWS) {
            val y = ((gy * height + height / 2) / GRID_ROWS).coerceIn(0, height - 1)
            val rowBase = y * rowStride
            val gridRowBase = gy * GRID_COLS
            for (gx in 0 until GRID_COLS) {
                val x = ((gx * width + width / 2) / GRID_COLS).coerceIn(0, width - 1)
                if (bubbleBounds != null &&
                    x >= bubbleBounds.left && x <= bubbleBounds.right &&
                    y >= bubbleBounds.top && y <= bubbleBounds.bottom
                ) {
                    out[gridRowBase + gx] = MASKED_PIXEL
                    continue
                }
                if (roiBounds != null &&
                    (x < roiBounds.left || x > roiBounds.right || y < roiBounds.top || y > roiBounds.bottom)
                ) {
                    out[gridRowBase + gx] = MASKED_PIXEL
                    continue
                }
                val offset = rowBase + x * pixelStride
                if (offset >= 0 && offset + 2 < limit) {
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    out[gridRowBase + gx] = (r shl 16) or (g shl 8) or b
                } else {
                    out[gridRowBase + gx] = MASKED_PIXEL
                }
            }
        }
        return out
    }

    private fun compareThumbnails(
        prev: IntArray,
        curr: IntArray,
        blockBounds: List<BoxBounds>,
        imgWidth: Int,
        imgHeight: Int
    ): ThumbnailDiff {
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
                if (p == MASKED_PIXEL || c == MASKED_PIXEL) continue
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

        // Catch new dialogue bubbles appearing on an otherwise static screen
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

        // Check block INTERIORS + expanded margin (catches dialogue changing inside white speech bubbles)
        var blockRegionChanged = false
        if (blockBounds.isNotEmpty() && imgWidth > 0 && imgHeight > 0) {
            val padX = 48
            val padY = 64
            for (b in blockBounds) {
                val minGx = (((b.left - padX).toFloat() / imgWidth) * GRID_COLS).toInt().coerceIn(0, GRID_COLS - 1)
                val maxGx = (((b.right + padX).toFloat() / imgWidth) * GRID_COLS).toInt().coerceIn(0, GRID_COLS - 1)
                val minGy = (((b.top - padY).toFloat() / imgHeight) * GRID_ROWS).toInt().coerceIn(0, GRID_ROWS - 1)
                val maxGy = (((b.bottom + padY).toFloat() / imgHeight) * GRID_ROWS).toInt().coerceIn(0, GRID_ROWS - 1)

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
        return ThumbnailDiff(totalChanged, globalRatio, blockRegionChanged, maxStripRatio)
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
        val maxX = (bmp.width - 1).coerceAtLeast(0)
        val maxY = (bmp.height - 1).coerceAtLeast(0)
        val insetX = (rect.width() * 0.2f).coerceAtLeast(1f)
        val insetY = (rect.height() * 0.2f).coerceAtLeast(1f)
        val points = arrayOf(
            rect.centerX() to rect.centerY(),
            (rect.left + insetX) to (rect.top + insetY),
            (rect.right - insetX) to (rect.top + insetY),
            (rect.left + insetX) to (rect.bottom - insetY),
            (rect.right - insetX) to (rect.bottom - insetY)
        )
        var sum = 0
        for ((px, py) in points) {
            val c = bmp.getPixel(px.toInt().coerceIn(0, maxX), py.toInt().coerceIn(0, maxY))
            sum += (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
        }
        return sum / points.size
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
        // Single tap while auto mode is active ALWAYS stops cleanly (even during background auto-rescan)
        if (autoModeActive) {
            stopAutoMode(clearOverlay = true)
            resetState(ResetReason.USER_STOP)
            renderBubbleState(OverlayState.IDLE)
            return
        }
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
                autoModeActive = true
                isAutoScanInFlight = false
                needsInitialAutoScan = true
                lastRenderedSignature = ""
                lastBlockScreenBounds = emptyList()
                dirtyBaseline = null
                unchangedStreak = 0
                renderBubbleState(OverlayState.SCANNING)
                triggerScan(gen, clearFirst = true, isAuto = false)
                startAutoWatch()
            }
            BubbleUiAction.CLEAR_OVERLAY -> {
                stopAutoMode(clearOverlay = true)
                renderBubbleState(OverlayState.IDLE)
            }
            BubbleUiAction.NONE -> {
                // Ignore duplicate taps while manual SCANNING.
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
        stopAutoMode(clearOverlay = true)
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
                                lastSignature = 0L
                                lastRenderedSignature = ""
                                lastBlockScreenBounds = emptyList()
                                overlayView?.clear()
                                if (autoModeActive) {
                                    renderBubbleState(OverlayState.SHOWING)
                                    startAutoRescan(clearFirst = true)
                                } else {
                                    // Order per G1.3: switch to IDLE / "Dịch" FIRST, then show hint.
                                    renderBubbleState(OverlayState.IDLE)
                                    if (outcome.shouldShowRescanHint) {
                                        showRescanHint()
                                    }
                                }
                                return@post
                            } else {
                                overlayView?.updateBlocks(activeBlocks.map { it.translated })
                                if (!autoModeActive && outcome.shouldShowRescanHint) {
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

        val modeHint = lastStatusMessage ?: if (debugRoiFilter.enabled) {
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
        dirtyBaseline = null
        lastBlockScreenBounds = emptyList()
        unchangedStreak = 0
        refreshDebugRoiOverlay()
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
        val label = if (enabled) {
            "ROI Debug: BẬT (vùng thoại dưới)"
        } else {
            "ROI Debug: TẮT (toàn màn hình)"
        }
        android.widget.Toast.makeText(this, label, android.widget.Toast.LENGTH_SHORT).show()
        if (autoModeActive && stateMachine.state != OverlayState.SCANNING) {
            startAutoRescan(clearFirst = true)
        }
    }

    private fun toggleFallbackDebug(source: String) {
        val enabled = translationFallbackPolicy.toggle(source)
        lastSignature = 0L
        lastRenderedSignature = ""
        dirtyBaseline = null
        unchangedStreak = 0
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
        val label = if (enabled) {
            "OCR dự phòng khi dịch lỗi: BẬT"
        } else {
            "OCR dự phòng khi dịch lỗi: TẮT"
        }
        android.widget.Toast.makeText(this, label, android.widget.Toast.LENGTH_SHORT).show()
        if (autoModeActive && stateMachine.state != OverlayState.SCANNING) {
            startAutoRescan(clearFirst = false)
        }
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
        val overlayLoc = IntArray(2)
        overlay.getLocationOnScreen(overlayLoc)
        val ox = overlayLoc[0].toFloat()
        val oy = overlayLoc[1].toFloat()
        overlay.setDebugRoiBounds(
            RectF(px.left.toFloat() - ox, px.top.toFloat() - oy, px.right.toFloat() - ox, px.bottom.toFloat() - oy)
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
        stopAutoMode(clearOverlay = true)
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
        stopAutoMode(clearOverlay = false)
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
