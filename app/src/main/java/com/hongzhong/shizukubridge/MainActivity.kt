package com.hongzhong.shizukubridge

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

/**
 * 极简纯 View 界面：状态卡片、客户端服务控制、Token 展示与内存日志。
 * 关闭硬件加速（Manifest），不使用 Compose。
 */
class MainActivity : Activity() {

    private lateinit var moreButton: ImageButton
    private lateinit var capabilityContainer: LinearLayout
    private lateinit var statusProviderLabel: TextView
    private lateinit var statusProvider: TextView
    private lateinit var providerHint: TextView
    private lateinit var providerGroup: RadioGroup
    private lateinit var requestPermissionButton: Button
    private lateinit var dhizukuKeepAliveCheck: CheckBox
    private lateinit var dhizukuKeepAliveStatus: TextView
    private lateinit var statusService: TextView
    private lateinit var statusPort: TextView
    private lateinit var tokenText: TextView
    private lateinit var eyeButton: ImageButton
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var copyTokenButton: Button
    private lateinit var copyWakeButton: Button
    private lateinit var clearLogButton: Button
    private lateinit var logText: TextView

    private lateinit var token: String
    private var tokenVisible = false
    private var resumed = false
    private var provider: PrivilegeProvider = PrivilegeProvider.SHIZUKU
    private var syncingKeepAliveCheck = false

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
        setupListeners()
        renderToken()
        requestNotificationPermissionIfNeeded()
        requestBatteryOptimizationExemptionIfNeeded()
    }

    private fun bindViews() {
        moreButton = findViewById(R.id.moreButton)
        capabilityContainer = findViewById(R.id.capabilityContainer)
        statusProviderLabel = findViewById(R.id.statusProviderLabel)
        statusProvider = findViewById(R.id.statusProvider)
        providerHint = findViewById(R.id.providerHint)
        providerGroup = findViewById(R.id.providerGroup)
        requestPermissionButton = findViewById(R.id.requestPermissionButton)
        dhizukuKeepAliveCheck = findViewById(R.id.dhizukuKeepAliveCheck)
        dhizukuKeepAliveStatus = findViewById(R.id.dhizukuKeepAliveStatus)
        statusService = findViewById(R.id.statusService)
        statusPort = findViewById(R.id.statusPort)
        tokenText = findViewById(R.id.tokenText)
        eyeButton = findViewById(R.id.eyeButton)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        copyTokenButton = findViewById(R.id.copyTokenButton)
        copyWakeButton = findViewById(R.id.copyWakeButton)
        clearLogButton = findViewById(R.id.clearLogButton)
        logText = findViewById(R.id.logText)

        provider = PrivilegeManager.getSelectedProvider(this)
        providerGroup.check(if (provider == PrivilegeProvider.DHIZUKU) {
            R.id.radioDhizuku
        } else {
            R.id.radioShizuku
        })
        syncingKeepAliveCheck = true
        dhizukuKeepAliveCheck.isChecked = DhizukuKeepAliveManager.isEnabled(this)
        syncingKeepAliveCheck = false
        setupCapabilitySwitches()
    }

    /**
     * 展示本机能力开关：这些开关只决定本机是否响应服务端下发的对应任务，
     * 不是安全校验（Shell 白名单等安全策略 100% 在 Minecraft 服务端完成）。
     * 开关直接持久化在 SharedPreferences 的 cap_* 键中，无需连接服务端即可修改。
     */
    private fun setupCapabilitySwitches() {
        capabilityContainer.removeAllViews()
        for (capability in Capability.entries) {
            val checkBox = CheckBox(this).apply {
                text = "${capability.displayName}：${capability.description}"
                textSize = 13f
                setTextColor(getColor(R.color.bridge_text))
                minHeight = 40
                isChecked = Capability.isEnabled(this@MainActivity, capability)
                setOnCheckedChangeListener { _, checked ->
                    Capability.setEnabled(applicationContext, capability, checked)
                    Toast.makeText(
                        this@MainActivity,
                        "${capability.displayName}已${if (checked) "开启" else "关闭"}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            capabilityContainer.addView(checkBox)
        }
    }

    private fun setupListeners() {
        moreButton.setOnClickListener {
            showOverflowMenu()
        }

        providerGroup.setOnCheckedChangeListener { _, checkedId ->
            val selected = if (checkedId == R.id.radioDhizuku) {
                PrivilegeProvider.DHIZUKU
            } else {
                PrivilegeProvider.SHIZUKU
            }
            if (selected != provider) {
                provider = selected
                PrivilegeManager.setSelectedProvider(this, selected)
                refreshStatus()
                Toast.makeText(this, "已切换到 ${selected.displayName} 权限", Toast.LENGTH_SHORT).show()
            }
        }

        requestPermissionButton.setOnClickListener {
            requestProviderPermission()
        }

        dhizukuKeepAliveCheck.setOnCheckedChangeListener { _, isChecked ->
            if (syncingKeepAliveCheck) return@setOnCheckedChangeListener
            applyKeepAlivePreference(isChecked)
        }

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

        copyTokenButton.setOnClickListener {
            copyToClipboard("bridge_token", token, "Token 已复制，可填入 ShizukuBridgeLib 配置")
        }

        copyWakeButton.setOnClickListener {
            copyToClipboard("bridge_wake_command", WAKE_COMMAND, "已复制唤醒客户端命令")
        }

        clearLogButton.setOnClickListener {
            LogBuffer.clear()
            refreshLogs()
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
        val prefs = getSharedPreferences(PrivilegeManager.PREFS_NAME, MODE_PRIVATE)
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
                    "未授予通知权限：常驻守护通知和桥接通知将无法显示",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * 应用启动时检查是否已豁免电池优化；未豁免则先弹窗说明，用户同意后再跳转系统设置。
     * 用户拒绝或取消后记录标记，之后不再重复弹窗。
     */
    private fun requestBatteryOptimizationExemptionIfNeeded() {
        val ignoringBatteryOptimizations = try {
            val powerManager = getSystemService(PowerManager::class.java)
            powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (t: Throwable) {
            Log.w("ShizukuBridge", "检查电池优化豁免状态失败", t)
            false
        }
        if (ignoringBatteryOptimizations) return

        val prefs = getSharedPreferences(PrivilegeManager.PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_OPTIMIZATION_PROMPTED, false)) return
        val markPrompted = {
            prefs.edit().putBoolean(KEY_BATTERY_OPTIMIZATION_PROMPTED, true).apply()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.battery_optimization_title)
            .setMessage(R.string.battery_optimization_message)
            .setPositiveButton(R.string.battery_optimization_confirm) { _, _ ->
                markPrompted()
                openBatteryOptimizationSettings()
            }
            .setNegativeButton(R.string.battery_optimization_decline) { _, _ ->
                markPrompted()
            }
            .setOnCancelListener {
                markPrompted()
            }
            .show()
    }

    private fun openBatteryOptimizationSettings() {
        val packageUri = Uri.parse("package:$packageName")
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
            )
        } catch (t: Throwable) {
            Log.w("ShizukuBridge", "打开电池优化请求页失败，尝试应用详情页", t)
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
                )
            } catch (t2: Throwable) {
                Log.w("ShizukuBridge", "打开应用详情页失败", t2)
                Toast.makeText(
                    this,
                    R.string.battery_optimization_failed,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        providerGroup.check(if (provider == PrivilegeProvider.DHIZUKU) {
            R.id.radioDhizuku
        } else {
            R.id.radioShizuku
        })
        renderToken()
        refreshStatus()
        refreshLogs()
        refreshHandler.removeCallbacks(refreshRunnable)
        refreshHandler.postDelayed(refreshRunnable, REFRESH_INTERVAL_MILLIS)
        if (!BridgeService.isRunning) {
            startBridgeService()
        }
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
        val state = PrivilegeManager.detectState(applicationContext, provider)
        statusProviderLabel.text = if (provider == PrivilegeProvider.DHIZUKU) {
            "Dhizuku 状态"
        } else {
            "Shizuku 状态"
        }
        when (state) {
            PrivilegeState.READY -> {
                statusProvider.text = "就绪 (ready)"
                statusProvider.setTextColor(Color.parseColor("#2E7D32"))
            }
            PrivilegeState.NO_PERMISSION -> {
                statusProvider.text = "未授权 (no_permission)"
                statusProvider.setTextColor(Color.parseColor("#EF6C00"))
            }
            PrivilegeState.NOT_RUNNING -> {
                statusProvider.text = if (provider == PrivilegeProvider.DHIZUKU) {
                    "未激活 (not_running)"
                } else {
                    "未运行 (not_running)"
                }
                statusProvider.setTextColor(Color.parseColor("#C62828"))
            }
            PrivilegeState.NOT_INSTALLED -> {
                statusProvider.text = "未安装 (not_installed)"
                statusProvider.setTextColor(Color.parseColor("#757575"))
            }
        }
        providerHint.text = buildProviderHint(state)

        val canRequest = state == PrivilegeState.NO_PERMISSION
        requestPermissionButton.visibility = if (canRequest) View.VISIBLE else View.GONE
        if (canRequest) {
            requestPermissionButton.text = getString(
                if (provider == PrivilegeProvider.DHIZUKU) {
                    R.string.request_dhizuku_permission
                } else {
                    R.string.request_shizuku_permission
                }
            )
        }

        val running = BridgeService.isRunning
        if (running) {
            if (BridgeService.isConnected) {
                statusService.text = "已连接"
                statusService.setTextColor(Color.parseColor("#2E7D32"))
            } else {
                statusService.text = if (BridgeService.lastError.isBlank()) "连接中..." else "未连接"
                statusService.setTextColor(Color.parseColor("#EF6C00"))
            }
            statusPort.text = BridgeService.TARGET_URL
        } else {
            statusService.text = "已停止"
            statusService.setTextColor(Color.parseColor("#C62828"))
            statusPort.text = "未启动"
        }

        startButton.visibility = if (running) View.GONE else View.VISIBLE
        stopButton.visibility = if (running) View.VISIBLE else View.GONE
        refreshKeepAliveStatus(running)
    }

    private fun refreshKeepAliveStatus(running: Boolean) {
        val enabled = DhizukuKeepAliveManager.isEnabled(this)
        if (dhizukuKeepAliveCheck.isChecked != enabled) {
            syncingKeepAliveCheck = true
            dhizukuKeepAliveCheck.isChecked = enabled
            syncingKeepAliveCheck = false
        }
        val status = DhizukuKeepAliveManager.currentStatus(applicationContext)
        when {
            !enabled -> {
                dhizukuKeepAliveStatus.text = getString(R.string.dhizuku_keep_alive_idle)
                dhizukuKeepAliveStatus.setTextColor(getColor(R.color.bridge_secondary))
            }
            !running -> {
                dhizukuKeepAliveStatus.text = "服务未运行：启动服务后按 Dhizuku 状态自动应用后台保活"
                dhizukuKeepAliveStatus.setTextColor(getColor(R.color.bridge_secondary))
            }
            else -> {
                dhizukuKeepAliveStatus.text = status.text
                val colorRes = when (status.level) {
                    KeepAliveLevel.ACTIVE -> R.color.bridge_success
                    KeepAliveLevel.PENDING -> R.color.bridge_warning
                    KeepAliveLevel.ERROR -> R.color.bridge_danger
                    KeepAliveLevel.IDLE -> R.color.bridge_secondary
                }
                dhizukuKeepAliveStatus.setTextColor(getColor(colorRes))
            }
        }
    }

    private fun applyKeepAlivePreference(enabled: Boolean) {
        DhizukuKeepAliveManager.setEnabled(this, enabled)
        Toast.makeText(
            this,
            if (enabled) {
                "已启用 Dhizuku 后台保活，正在应用系统策略"
            } else {
                "已停用 Dhizuku 后台保活，正在恢复系统策略"
            },
            Toast.LENGTH_SHORT
        ).show()
        requestKeepAliveRefresh(startServiceIfStopped = enabled)
    }

    private fun requestKeepAliveRefresh(startServiceIfStopped: Boolean) {
        try {
            if (BridgeService.isRunning) {
                startService(
                    Intent(this, BridgeService::class.java)
                        .setAction(BridgeService.ACTION_REFRESH_KEEPALIVE)
                )
            } else if (startServiceIfStopped) {
                startBridgeService()
            }
        } catch (t: Throwable) {
            Log.w("ShizukuBridge", "刷新 Dhizuku 后台保活状态失败", t)
        }
        refreshHandler.postDelayed({ refreshStatus() }, 300L)
    }

    private fun buildProviderHint(state: PrivilegeState): String {
        return when (state) {
            PrivilegeState.READY -> if (provider == PrivilegeProvider.DHIZUKU) {
                "Dhizuku 权限已就绪（设备所有者模式）"
            } else {
                "Shizuku 权限已就绪（ADB/root 模式）"
            }
            PrivilegeState.NO_PERMISSION -> if (provider == PrivilegeProvider.DHIZUKU) {
                "已连接 Dhizuku，请点击下方按钮请求授权"
            } else {
                "Shizuku 正在运行，请点击下方按钮请求授权"
            }
            PrivilegeState.NOT_RUNNING -> if (provider == PrivilegeProvider.DHIZUKU) {
                "已安装 Dhizuku，但尚未激活为设备所有者或服务不可达，请在 Dhizuku 中完成激活"
            } else {
                "已安装 Shizuku，但服务未运行，请先启动 Shizuku"
            }
            PrivilegeState.NOT_INSTALLED -> if (provider == PrivilegeProvider.DHIZUKU) {
                "未安装 Dhizuku，请先安装并激活为设备所有者"
            } else {
                "未安装 Shizuku，请先安装 Shizuku"
            }
        }
    }

    private fun requestProviderPermission() {
        when (provider) {
            PrivilegeProvider.SHIZUKU -> {
                val started = ShizukuHelper.requestPermissionFromUi(applicationContext)
                if (started) {
                    Toast.makeText(
                        this,
                        "已请求 Shizuku 权限，请在弹窗中允许",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshHandler.postDelayed({ refreshStatus() }, 500L)
                } else {
                    Toast.makeText(
                        this,
                        "无法请求 Shizuku 权限，请确认 Shizuku 正在运行",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshStatus()
                }
            }
            PrivilegeProvider.DHIZUKU -> {
                DhizukuHelper.requestPermission(applicationContext) { granted ->
                    if (isFinishing || isDestroyed) return@requestPermission
                    Toast.makeText(
                        this,
                        if (granted) {
                            "Dhizuku 权限已授予"
                        } else {
                            "Dhizuku 权限请求未完成或未授予"
                        },
                        Toast.LENGTH_LONG
                    ).show()
                    if (granted) {
                        requestKeepAliveRefresh(startServiceIfStopped = false)
                    }
                    refreshStatus()
                }
            }
        }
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
            Toast.makeText(this, "启动客户端失败：${t.message}", Toast.LENGTH_LONG).show()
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

    private fun showOverflowMenu() {
        val popup = PopupMenu(this, moreButton)
        popup.menuInflater.inflate(R.menu.menu_main, popup.menu)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_about -> {
                    showAboutDialog()
                    true
                }
                R.id.action_github -> {
                    openGithubSource()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showAboutDialog() {
        val message = try {
            getString(R.string.intro_message, appVersionName())
        } catch (t: Throwable) {
            Log.w("ShizukuBridge", "格式化关于信息失败", t)
            getString(R.string.intro_message).replace("%1\$s", appVersionName())
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.about_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openGithubSource() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)))
        } catch (t: Throwable) {
            Log.w("ShizukuBridge", "打开 GitHub 源码页失败", t)
            Toast.makeText(
                this,
                "无法打开浏览器：$GITHUB_REPO_URL",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun appVersionName(): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            info.versionName ?: "1.4.2"
        } catch (_: Throwable) {
            "1.4.2"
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

    companion object {
        private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        private const val KEY_BATTERY_OPTIMIZATION_PROMPTED = "battery_optimization_prompted"
        private const val REQUEST_NOTIFICATION_PERMISSION = 4201
        private const val REFRESH_INTERVAL_MILLIS = 1_000L
        private const val WAKE_COMMAND =
            "adb shell am start-foreground-service -n com.hongzhong.shizukubridge/.BridgeService -a com.hongzhong.shizukubridge.action.WAKE"
        private const val GITHUB_REPO_URL = "https://github.com/redz-hong/ShizukuBridge"
    }
}
