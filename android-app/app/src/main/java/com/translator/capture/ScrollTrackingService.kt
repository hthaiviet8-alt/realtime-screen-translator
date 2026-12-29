package com.translator.capture

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/**
 * Detects scroll events so OCR pauses while the user is scrolling ("lướt tới đâu dịch tới đó")
 * and triggers automatically 180 ms after scrolling stops.
 */
class ScrollTrackingService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val debounceMs = 180L

    var onScrollStart: (() -> Unit)? = null
    var onScrollSettled: (() -> Unit)? = null

    private val settledRunnable = Runnable {
        onScrollSettled?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            onScrollStart?.invoke()
            handler.removeCallbacks(settledRunnable)
            handler.postDelayed(settledRunnable, debounceMs)
        }
    }

    override fun onInterrupt() {
        handler.removeCallbacks(settledRunnable)
    }

    override fun onDestroy() {
        handler.removeCallbacks(settledRunnable)
        super.onDestroy()
    }
}
