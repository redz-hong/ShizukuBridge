package com.hongzhong.shizukubridge

import android.app.NotificationManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ShizukuBridge 客户端前台服务。
 *
 * - 不监听本地端口，作为 HTTPS 客户端连接 ShizukuBridgeLib 在
 *   https://127.0.0.1:47110 启动的本地服务，并定期携带 Token 调用 /api/hello。
 * - 由应用启动、开机广播、应用更新广播自动拉起；START_STICKY 由系统拉起，
 *   通过常驻前台通知守护后台进程，并实时展示连接状态。
 */
class BridgeService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val shuttingDown = AtomicBoolean(false)

    private lateinit var tokenManager: TokenManager
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var httpClient: BridgeHttpClient
    private lateinit var shizukuHelper: ShizukuHelper
    private lateinit var capabilityExecutor: CapabilityExecutor
    private lateinit var keepAliveManager: DhizukuKeepAliveManager

    @Volatile
    private var healthExecutor: ScheduledExecutorService? = null
    private var pollWakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext
        tokenManager = TokenManager(filesDir)
        tokenManager.getToken()
        notificationHelper = NotificationHelper(app)
        httpClient = BridgeHttpClient(app, tokenManager, DEFAULT_PORT)
        shizukuHelper = ShizukuHelper(app)
        capabilityExecutor = CapabilityExecutor(app, shizukuHelper, notificationHelper)
        keepAliveManager = DhizukuKeepAliveManager(app)
        acquirePollWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            Log.i(TAG, "收到手动停止请求")
            shutdownService("manual_stop")
            return START_NOT_STICKY
        }
        return try {
            startOrRefresh(action)
        } catch (t: Throwable) {
            Log.e(TAG, "处理客户端服务启动请求异常 action=$action", t)
            shutdownService("start_failed")
            START_STICKY
        }
    }

    private fun startOrRefresh(action: String?): Int {
        if (shuttingDown.get()) {
            // 非手动停止期间始终返回 START_STICKY，让系统稍后重建服务。
            return START_STICKY
        }

        if (action == ACTION_REFRESH_KEEPALIVE && isRunning) {
            keepAliveManager.refresh()
            return START_STICKY
        }

        if (isRunning) {
            notificationHelper.updateForegroundNotification(DEFAULT_PORT, isConnected)
            keepAliveManager.refresh()
            return START_STICKY
        }

        if (!startForegroundSafely()) {
            shutdownService("foreground_start_failed")
            // 前台启动失败时也返回 START_STICKY，等待系统回收后重建恢复轮询与通知。
            return START_STICKY
        }

        isRunning = true
        isConnected = false
        lastError = ""
        lastCheckedAt = 0L
        try {
            keepAliveManager.start()
        } catch (t: Throwable) {
            Log.w(TAG, "启动 Dhizuku 后台保活失败", t)
        }

        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "bridge-client-health").apply { isDaemon = true }
        }
        healthExecutor = executor
        executor.scheduleWithFixedDelay(
            {
                try {
                    checkConnection()
                } catch (t: Throwable) {
                    Log.w(TAG, "健康检查执行异常", t)
                }
                try {
                    keepAliveManager.refresh()
                } catch (t: Throwable) {
                    Log.w(TAG, "刷新 Dhizuku 后台保活异常", t)
                }
            },
            0L,
            HEALTH_CHECK_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        )
        Log.i(TAG, "客户端服务已启动，目标 $TARGET_URL")
        return START_STICKY
    }

    private fun checkConnection() {
        if (!isRunning || shuttingDown.get()) return
        val startNanos = System.nanoTime()
        val result = httpClient.hello()
        val durationMs = (System.nanoTime() - startNanos) / 1_000_000L
        try {
            LogBuffer.record("/api/hello", HOST, result.status, durationMs)
        } catch (_: Throwable) {
        }

        val previousConnected = isConnected
        lastCheckedAt = System.currentTimeMillis()
        if (result.ok && result.status == 200) {
            val parsedOk = try {
                JSONObject(result.body).optBoolean("ok", false)
            } catch (_: Throwable) {
                false
            }
            if (parsedOk) {
                isConnected = true
                lastError = ""
                renewPollWakeLock()
                if (!previousConnected) {
                    Log.i(TAG, "已连接 ShizukuBridgeLib HTTPS 服务：$TARGET_URL")
                }
                pollClientCommands()
            } else {
                isConnected = false
                lastError = "服务响应异常 (HTTP ${result.status})"
                if (previousConnected) {
                    Log.w(TAG, lastError)
                }
            }
        } else {
            isConnected = false
            lastError = result.error ?: "HTTP ${result.status}"
            if (previousConnected) {
                Log.w(TAG, "与 ShizukuBridgeLib 服务断开：$lastError")
            }
        }

        if (previousConnected != isConnected) {
            notificationHelper.updateForegroundNotification(DEFAULT_PORT, isConnected)
        }
    }

    private fun pollClientCommands() {
        val pollStartNanos = System.nanoTime()
        val poll = try {
            httpClient.pollCommands()
        } catch (t: Throwable) {
            Log.w(TAG, "拉取服务端命令异常", t)
            return
        }
        val pollDurationMs = (System.nanoTime() - pollStartNanos) / 1_000_000L
        if (!poll.ok) {
            Log.w(TAG, "拉取服务端命令失败：${poll.error ?: "HTTP ${poll.status}"}")
            if (poll.status != 0) {
                LogBuffer.record("/api/commands/poll", HOST, poll.status, pollDurationMs)
            }
            return
        }
        renewPollWakeLock()
        if (poll.devMode) {
            Log.w(TAG, "服务端当前处于作者模式 devMode=true，将按服务端标记执行 shell 任务")
        }
        for (command in poll.commands) {
            // 服务端每次轮询都会下发 devMode；payload 正常已带该字段，这里仅作缺省补全，
            // 客户端不修改/不覆盖服务端给出的模式，也不做任何白名单判断。
            if (command.action == "shell" && !command.payload.has("devMode")) {
                command.payload.put("devMode", poll.devMode)
            }
            executeRemoteCommand(command)
        }
    }

    private fun executeRemoteCommand(command: BridgeHttpClient.RemoteCommand) {
        if (!isRunning || shuttingDown.get()) return
        val startNanos = System.nanoTime()
        val result = try {
            capabilityExecutor.executeRemoteCommand(command.action, command.payload)
        } catch (t: Throwable) {
            Log.w(TAG, "执行服务端命令异常 id=${command.id} action=${command.action}", t)
            ExecResult(500, error = "execution_failed")
        }
        val durationMs = (System.nanoTime() - startNanos) / 1_000_000L
        val ok = result.error == null && result.status in 200..299
        val detail = result.error ?: result.data?.toString().orEmpty()
        val data = result.data
        val stdout = if (data != null && data.has("stdout")) data.optString("stdout", "") else null
        val stderr = if (data != null && data.has("stderr")) data.optString("stderr", "") else null
        val exitCode = if (data != null && data.has("exitCode") && !data.isNull("exitCode")) {
            data.optInt("exitCode", -1)
        } else {
            null
        }
        val actionName = sanitizeAction(command.action)
        LogBuffer.record("/api/commands/$actionName", HOST, result.status, durationMs)
        if (ok) {
            Log.i(
                TAG,
                "服务端命令执行成功 id=${command.id} action=${command.action} " +
                    "status=${result.status} duration=${durationMs}ms"
            )
        } else {
            Log.w(
                TAG,
                "服务端命令执行失败 id=${command.id} action=${command.action} " +
                    "status=${result.status} detail=$detail"
            )
        }

        val reportStartNanos = System.nanoTime()
        val report = try {
            httpClient.reportCommandResult(
                command.id,
                ok,
                result.status,
                detail,
                durationMs,
                stdout = stdout,
                stderr = stderr,
                exitCode = exitCode
            )
        } catch (t: Throwable) {
            Log.w(TAG, "回传命令结果异常 id=${command.id}", t)
            null
        }
        val reportDurationMs = (System.nanoTime() - reportStartNanos) / 1_000_000L
        if (report == null || !report.ok) {
            val status = report?.status ?: 0
            LogBuffer.record("/api/commands/result", HOST, status, reportDurationMs)
            Log.w(
                TAG,
                "回传命令结果失败 id=${command.id} status=$status " +
                    "error=${report?.error ?: "exception"}"
            )
        }
    }

    private fun sanitizeAction(action: String): String {
        val filtered = action.take(32).map { ch ->
            if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_'
        }.joinToString("")
        return filtered.ifBlank { "unknown" }
    }

    /**
     * 获取/续期 PARTIAL_WAKE_LOCK：息屏后阻止 CPU 休眠，保证定时 HTTPS 轮询执行。
     * 超时自动释放，每次轮询成功后重新 acquire 续期。
     */
    private fun acquirePollWakeLock() {
        try {
            val powerManager = getSystemService(PowerManager::class.java) ?: run {
                Log.w(TAG, "无法获取 PowerManager，跳过轮询 WakeLock")
                return
            }
            val wakeLock = pollWakeLock ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                POLL_WAKE_LOCK_TAG
            ).apply {
                setReferenceCounted(false)
            }.also { pollWakeLock = it }
            wakeLock.acquire(POLL_WAKE_LOCK_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "获取轮询 WakeLock 失败", t)
        }
    }

    private fun renewPollWakeLock() {
        acquirePollWakeLock()
    }

    private fun releasePollWakeLock() {
        val wakeLock = pollWakeLock
        pollWakeLock = null
        if (wakeLock == null) return
        try {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "释放轮询 WakeLock 失败", t)
        }
    }

    private fun startForegroundSafely(): Boolean {
        return try {
            val notification = notificationHelper.buildForegroundNotification(
                DEFAULT_PORT,
                isConnected
            )
            val fgsType = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && fgsType != 0) {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "启动前台服务失败", t)
            false
        }
    }

    /**
     * 统一清理流程：停止健康检查线程 -> stopSelf -> 移除前台通知。
     */
    private fun shutdownService(reason: String) {
        if (!shuttingDown.compareAndSet(false, true)) return
        isRunning = false
        isConnected = false
        lastStopReason = reason
        Log.i(TAG, "停止客户端服务：$reason")

        val executor = healthExecutor
        healthExecutor = null
        try {
            executor?.shutdownNow()
        } catch (_: Throwable) {
        }
        releasePollWakeLock()

        try {
            keepAliveManager.stop(releasePolicies = reason == "manual_stop")
        } catch (t: Throwable) {
            Log.w(TAG, "停止 Dhizuku 后台保活失败", t)
        }

        try {
            stopSelf()
        } catch (_: Throwable) {
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            Log.w(TAG, "移除前台通知失败", t)
        }
        shuttingDown.set(false)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "前台服务超时回调 startId=$startId fgsType=$fgsType，立即停止")
        shutdownService("fgs_timeout")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "任务从最近任务移除，客户端前台服务继续运行")
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            LogBuffer.clear()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            LogBuffer.clear()
            System.gc()
        }
    }

    override fun onDestroy() {
        isRunning = false
        isConnected = false
        mainHandler.removeCallbacksAndMessages(null)

        val executor = healthExecutor
        healthExecutor = null
        try {
            executor?.shutdownNow()
        } catch (_: Throwable) {
        }

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        try {
            capabilityExecutor.release()
        } catch (_: Throwable) {
        }
        try {
            shizukuHelper.release()
        } catch (_: Throwable) {
        }
        try {
            keepAliveManager.stop(releasePolicies = false)
        } catch (_: Throwable) {
        }
        releasePollWakeLock()

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ShizukuBridge"
        const val ACTION_START = "com.hongzhong.shizukubridge.action.START"
        const val ACTION_WAKE = "com.hongzhong.shizukubridge.action.WAKE"
        const val ACTION_STOP = "com.hongzhong.shizukubridge.action.STOP"
        const val ACTION_REFRESH_KEEPALIVE =
            "com.hongzhong.shizukubridge.action.REFRESH_KEEPALIVE"

        const val NOTIFICATION_ID = NotificationHelper.FOREGROUND_NOTIFICATION_ID

        const val HOST = "127.0.0.1"
        const val DEFAULT_PORT = 47110
        const val TARGET_URL = "https://$HOST:$DEFAULT_PORT"

        private const val HEALTH_CHECK_INTERVAL_SECONDS = 5L
        private const val POLL_WAKE_LOCK_TAG = "ShizukuBridge::poll"
        private const val POLL_WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L

        /** 启动/唤醒客户端前台服务；应用启动、开机广播和应用更新广播都会调用。 */
        fun start(context: Context): Boolean {
            val appContext = context.applicationContext
            val intent = Intent(appContext, BridgeService::class.java)
                .setAction(ACTION_WAKE)
            return try {
                appContext.startForegroundService(intent)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "启动前台服务失败，尝试普通启动", t)
                try {
                    appContext.startService(intent)
                    true
                } catch (t2: Throwable) {
                    Log.e(TAG, "启动客户端服务失败", t2)
                    false
                }
            }
        }

        /** 供 MainActivity 轮询读取；service 不持有 Activity 引用。 */
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var lastError: String = ""
            private set

        @Volatile
        var lastCheckedAt: Long = 0L
            private set

        @Volatile
        var lastStopReason: String = ""
            private set
    }
}
