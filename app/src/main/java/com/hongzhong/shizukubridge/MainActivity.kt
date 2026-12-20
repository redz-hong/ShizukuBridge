package com.hongzhong.shizukubridge

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 极简纯 View 界面：状态卡片、服务控制、能力开关与内存日志。
 * 关闭硬件加速（Manifest），不使用 Compose。
 */
class MainActivity : Activity() {

    private lateinit var statusShizuku: TextView
    private lateinit var statusService: TextView
    private lateinit var statusPort: TextView
    private lateinit var tokenText: TextView
    private lateinit var eyeButton: ImageButton
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var copyWakeButton: Button
    private lateinit var capabilityContainer: LinearLayout
    private lateinit var clearLogButton: Button
    private lateinit var logText: TextView

    private lateinit var token: String
    private var tokenVisible = false
    private var resumed = false

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!resumed) return
            refreshStatus()
            refreshLogs()
            refreshHandler.postDelayed(this, REFRESH_INTERVAL_MILLIS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        token = TokenManager(filesDir).getToken()
        buildCapabilityRows()
        setupListeners()
        renderToken()
        requestNotificationPermissionIfNeeded()
    }

    private fun bindViews() {
        statusShizuku = findViewById(R.id.statusShizuku)
        statusService = findViewById(R.id.statusService)
        statusPort = findViewById(R.id.statusPort)
        tokenText = findViewById(R.id.tokenText)
        eyeButton = findViewById(R.id.eyeButton)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        copyWakeButton = findViewById(R.id.copyWakeButton)
        capabilityContainer = findViewById(R.id.capabilityContainer)
        clearLogButton = findViewById(R.id.clearLogButton)
        logText = findViewById(R.id.logText)
    }

    private fun setupListeners() {
        eyeButton.setOnClickListener {
            tokenVisible = !tokenVisible
            renderToken()
        }

        tokenText.setOnLongClickListener {
            copyToClipboard("bridge_token", token, "Token 已复制")
            true
        }

        startButton.setOnClickListener {
            startBridgeService()
        }

        stopButton.setOnClickListener {
            stopBridgeService()
        }

        copyWakeButton.setOnClickListener {
            copyToClipboard("bridge_wake_command", WAKE_COMMAND, "已复制唤醒 Intent 命令")
        }

        clearLogButton.setOnClickListener {
            LogBuffer.clear()
            refreshLogs()
        }
    }

    private fun buildCapabilityRows() {
        capabilityContainer.removeAllViews()
        for ((index, capability) in Capability.entries.withIndex()) {
            if (index > 0) {
                val divider = View(this).apply {
                    setBackgroundColor(Color.parseColor("#E0E0E0"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(1)
                    )
                }
                capabilityContainer.addView(divider)
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), dp(6), dp(10))
            }

            val textColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }

            val nameView = TextView(this).apply {
                text = capability.displayName
                textSize = 15f
                setTextColor(Color.parseColor("#212121"))
            }
            textColumn.addView(nameView)

            val descView = TextView(this).apply {
                text = capability.description
                textSize = 12f
                setTextColor(Color.parseColor("#757575"))
                setPadding(0, dp(2), 0, 0)
            }
            textColumn.addView(descView)

            if (capability == Capability.SHIZUKU_EXEC) {
                val warningView = TextView(this).apply {
                    text = "高危：允许远程执行 shell 命令"
                    textSize = 12f
                    setTextColor(Color.parseColor("#C62828"))
                    setPadding(0, dp(2), 0, 0)
                }
                textColumn.addView(warningView)
            }

            val toggle = Switch(this).apply {
                isChecked = Capability.isEnabled(this@MainActivity, capability)
                setOnCheckedChangeListener { _, checked ->
                    Capability.setEnabled(this@MainActivity, capability, checked)
                }
            }

            row.addView(textColumn)
            row.addView(toggle)
            capabilityContainer.addView(row)
        }
    }

    private fun renderToken() {
        tokenText.text = if (tokenVisible) token else maskToken(token)
        eyeButton.setImageResource(
            if (tokenVisible) R.drawable.ic_eye_off else R.drawable.ic_eye
        )
    }

    private fun maskToken(raw: String): String {
        return if (raw.length <= 8) {
            "****"
        } else {
            raw.take(4) + "****" + raw.takeLast(4)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)) return
        prefs.edit().putBoolean(KEY_NOTIFICATION_ASKED, true).apply()
        requestPermissions(
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_NOTIFICATION_PERMISSION
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATION_PERMISSION) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Toast.makeText(
                    this,
                    "无法发送通知，桥接的 notify 能力将不可用",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        renderToken()
        refreshStatus()
        refreshLogs()
        refreshHandler.removeCallbacks(refreshRunnable)
        refreshHandler.postDelayed(refreshRunnable, REFRESH_INTERVAL_MILLIS)
    }

    override fun onPause() {
        resumed = false
        refreshHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        refreshHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun refreshStatus() {
        val state = ShizukuHelper.detectState(applicationContext)
        when (state) {
            ShizukuState.READY -> {
                statusShizuku.text = "就绪 (ready)"
                statusShizuku.setTextColor(Color.parseColor("#2E7D32"))
            }
            ShizukuState.NO_PERMISSION -> {
                statusShizuku.text = "未授权 (no_permission)"
                statusShizuku.setTextColor(Color.parseColor("#EF6C00"))
            }
            ShizukuState.NOT_RUNNING -> {
                statusShizuku.text = "未运行 (not_running)"
                statusShizuku.setTextColor(Color.parseColor("#C62828"))
            }
            ShizukuState.NOT_INSTALLED -> {
                statusShizuku.text = "未安装 (not_installed)"
                statusShizuku.setTextColor(Color.parseColor("#757575"))
            }
        }

        val running = BridgeService.isRunning
        if (running) {
            statusService.text = "运行中"
            statusService.setTextColor(Color.parseColor("#2E7D32"))
            val port = BridgeService.listeningPort
            statusPort.text = if (port > 0) "127.0.0.1:$port" else "启动中..."
        } else {
            statusService.text = "已停止"
            statusService.setTextColor(Color.parseColor("#C62828"))
            statusPort.text = "未监听"
        }

        startButton.visibility = if (running) View.GONE else View.VISIBLE
        stopButton.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun refreshLogs() {
        logText.text = LogBuffer.format()
    }

    private fun startBridgeService() {
        try {
            val intent = Intent(this, BridgeService::class.java)
                .setAction(BridgeService.ACTION_WAKE)
            startForegroundService(intent)
            refreshHandler.postDelayed({ refreshStatus() }, 300L)
        } catch (t: Throwable) {
            Toast.makeText(this, "启动服务失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopBridgeService() {
        try {
            val intent = Intent(this, BridgeService::class.java)
                .setAction(BridgeService.ACTION_STOP)
            startService(intent)
            refreshHandler.postDelayed({ refreshStatus() }, 300L)
        } catch (t: Throwable) {
            try {
                stopService(Intent(this, BridgeService::class.java))
            } catch (_: Throwable) {
            }
            refreshStatus()
        }
    }

    private fun copyToClipboard(label: String, text: String, toastMessage: String) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density + 0.5f).toInt()
    }

    companion object {
        private const val UI_PREFS = "bridge_ui_prefs"
        private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        private const val REQUEST_NOTIFICATION_PERMISSION = 4201
        private const val REFRESH_INTERVAL_MILLIS = 1_000L
        private const val WAKE_COMMAND =
            "adb shell am start-foreground-service -n com.hongzhong.shizukubridge/.BridgeService -a com.hongzhong.shizukubridge.action.WAKE"
    }
}
