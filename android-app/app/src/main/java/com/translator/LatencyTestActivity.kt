package com.translator

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Internal latency test screen (Plan V3 Section 9).
 *
 * Displays predictable English popups and logs `popup_shown` using
 * [SystemClock.elapsedRealtimeNanos] right when the popup is posted for draw,
 * so latency (`translation_rendered - popup_shown`) uses a single monotonic clock.
 */
class LatencyTestActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var seq = 0
    private var autoRunning = false

    private lateinit var infoText: TextView
    private lateinit var popupText: TextView
    private lateinit var autoBtn: Button

    private val samplePopups = listOf(
        "Welcome back to the game. Press Continue to resume.",
        "When winter comes, we move south before the storm.",
        "New mission unlocked: Speak to the captain at the gate.",
        "Are you sure you want to leave this battle?",
        "Your inventory is almost full. Sell items to continue."
    )

    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!autoRunning || seq >= AUTO_TARGET_COUNT) {
                autoRunning = false
                autoBtn.text = "Chạy tự động 20 lần"
                return
            }
            showNextPopup()
            handler.postDelayed(this, AUTO_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#1A1F2B"))
            setPadding(48, 64, 48, 48)
        }

        infoText = TextView(this).apply {
            text = "Màn hình test latency (tag: $TAG)\nBấm nút để bắn popup và ghi mốc popup_shown."
            setTextColor(Color.LTGRAY)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 32)
        }

        popupText = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2B3447"))
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(36, 48, 36, 48)
            visibility = View.INVISIBLE
        }

        val showBtn = Button(this).apply {
            text = "Hiện popup tiếp theo"
            setOnClickListener { showNextPopup() }
        }

        val clearBtn = Button(this).apply {
            text = "Ẩn popup"
            setOnClickListener {
                popupText.visibility = View.INVISIBLE
                popupText.text = ""
            }
        }

        autoBtn = Button(this).apply {
            text = "Chạy tự động 20 lần"
            setOnClickListener {
                if (autoRunning) {
                    autoRunning = false
                    handler.removeCallbacks(autoRunnable)
                    text = "Chạy tự động 20 lần"
                } else {
                    seq = 0
                    autoRunning = true
                    text = "Dừng chạy tự động"
                    handler.post(autoRunnable)
                }
            }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(1, 48)
        }

        root.addView(infoText)
        root.addView(
            popupText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 48 }
        )
        root.addView(showBtn)
        root.addView(clearBtn)
        root.addView(spacer)
        root.addView(autoBtn)
        setContentView(root)
    }

    private fun showNextPopup() {
        seq++
        val phrase = samplePopups[(seq - 1) % samplePopups.size]
        popupText.text = phrase
        popupText.visibility = View.VISIBLE
        popupText.postOnAnimation {
            val tsNanos = SystemClock.elapsedRealtimeNanos()
            Log.i(TAG, "popup_shown seq=$seq ts_ns=$tsNanos len=${phrase.length}")
            infoText.text = "Đã bắn popup #$seq\nts_ns=$tsNanos (logcat -s $TAG)"
        }
    }

    override fun onDestroy() {
        autoRunning = false
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val TAG = "LatencyProbe"
        private const val AUTO_TARGET_COUNT = 20
        private const val AUTO_INTERVAL_MS = 3000L
    }
}
