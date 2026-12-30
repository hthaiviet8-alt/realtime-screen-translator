package com.translator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.translator.service.FloatingTranslatorService

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, FloatingTranslatorService::class.java).apply {
                action = FloatingTranslatorService.ACTION_START
                putExtra(FloatingTranslatorService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(FloatingTranslatorService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            moveTaskToBack(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Realtime Screen Translator"
            textSize = 22f
            gravity = Gravity.CENTER
        }

        statusText = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 32)
        }

        val overlayBtn = Button(this).apply {
            text = "1. Cấp quyền hiển thị đè (Overlay)"
            setOnClickListener {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        val startBtn = Button(this).apply {
            text = "2. Bắt đầu (Nút nổi — không cần Accessibility)"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    statusText.text = "Hãy cấp quyền Overlay ở bước 1 trước!"
                    return@setOnClickListener
                }
                val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                captureLauncher.launch(mpManager.createScreenCaptureIntent())
            }
        }

        val stopBtn = Button(this).apply {
            text = "Dừng dịch"
            setOnClickListener {
                stopService(Intent(this@MainActivity, FloatingTranslatorService::class.java))
            }
        }

        val latencyTestBtn = Button(this).apply {
            text = "Test latency nội bộ (G-1)"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, LatencyTestActivity::class.java))
            }
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(overlayBtn)
        layout.addView(startBtn)
        layout.addView(stopBtn)
        layout.addView(latencyTestBtn)
        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        val hasOverlay = Settings.canDrawOverlays(this)
        statusText.text = if (hasOverlay) {
            "Trạng thái: Đã có quyền Overlay ✓\nBấm Bắt đầu để hiện nút nổi trên màn hình."
        } else {
            "Trạng thái: Chưa có quyền Overlay"
        }
    }
}
