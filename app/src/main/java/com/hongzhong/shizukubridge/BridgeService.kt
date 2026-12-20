package com.hongzhong.shizukubridge

import android.app.NotificationManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 按需唤醒 + 空闲自杀的桥接前台服务。
 * - 使用 specialUse 前台服务类型（不受 dataSync 6 小时限制）
 * - 空闲超过 45 秒自动关闭 NanoHTTPD、释放线程池、停止服务并移除通知
 */
class BridgeService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val shuttingDown = AtomicBoolean(false)

    @Volatile
    private var lastActiveTime: Long = 0L

    private lateinit var tokenManager: TokenManager
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var rateLimiter: RateLimiter
    private lateinit var shizukuHelper: ShizukuHelper
    private lateinit var capabilityExecutor: CapabilityExecutor

    private var httpServer: BridgeHttpServer? = null

    private val idleCheckRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val idleMillis = System.currentTimeMillis() - lastActiveTime
            if (idleMillis > IDLE_TIMEOUT_MILLIS) {
                Log.i(TAG, "服务空闲 ${idleMillis}ms，超过 ${IDLE_TIMEOUT_MILLIS}ms，自动停止")
                shutdownService("idle_timeout")
            } else {
                mainHandler.postDelayed(this, IDLE_CHECK_INTERVAL_MILLIS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext
        tokenManager = TokenManager(filesDir)
        tokenManager.getToken()
        notificationHelper = NotificationHelper(app)
        rateLimiter = RateLimiter()
        shizukuHelper = ShizukuHelper(app)
        capabilityExecutor = CapabilityExecutor(app, shizukuHelper, notificationHelper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            Log.i(TAG, "收到手动停止请求")
            shutdownService("manual_stop")
            return START_NOT_STICKY
        }

        if (shuttingDown.get()) {
            // 正在清理中，忽略重复唤醒
            return START_NOT_STICKY
        }

        if (isRunning) {
            lastActiveTime = System.currentTimeMillis()
            return START_NOT_STICKY
        }

        // 1. 先绑定 127.0.0.1:47110 起最多 20 个端口
        if (!startHttpServer()) {
            shutdownService("server_start_failed")
            return START_NOT_STICKY
        }

        // 2. specialUse 前台服务；失败时返回 false 并清理，不崩溃
        if (!startForegroundSafely(listeningPort)) {
            shutdownService("foreground_start_failed")
            return START_NOT_STICKY
        }

        isRunning = true
        lastActiveTime = System.currentTimeMillis()
        mainHandler.removeCallbacks(idleCheckRunnable)
        mainHandler.postDelayed(idleCheckRunnable, IDLE_CHECK_INTERVAL_MILLIS)

        // 3. 尝试刷新 Shizuku 状态，未授权时请求权限（异常均被 ShizukuHelper 吞掉并记日志）
        try {
            val state = shizukuHelper.refresh()
            if (state == ShizukuState.NO_PERMISSION) {
                shizukuHelper.requestPermission()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "刷新 Shizuku 状态失败", t)
        }

        return START_NOT_STICKY
    }

    private fun startHttpServer(): Boolean {
        for (offset in 0 until PORT_ATTEMPTS) {
            val port = PORT_START + offset
            val server = BridgeHttpServer(
                appContext = applicationContext,
                port = port,
                tokenManager = tokenManager,
                rateLimiter = rateLimiter,
                capabilityExecutor = capabilityExecutor,
                shizukuHelper = shizukuHelper,
                onRequestActivity = { lastActiveTime = System.currentTimeMillis() },
                onShutdownRequested = { requestShutdownFromHttp() }
            )
            try {
                server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                httpServer = server
                listeningPort = port
                writePortFile(port)
                Log.i(TAG, "桥接 HTTP 服务已启动：http://${BridgeHttpServer.HOST}:$port")
                return true
            } catch (t: Throwable) {
                try {
                    server.stop()
                } catch (_: Throwable) {
                }
                server.shutdownExecutor()

                if (t is java.io.IOException) {
                    Log.w(TAG, "端口 $port 不可用，尝试下一个端口", t)
                    continue
                }
                Log.e(TAG, "启动 HTTP 服务失败", t)
                return false
            }
        }
        Log.e(TAG, "端口 $PORT_START~${PORT_START + PORT_ATTEMPTS - 1} 全部被占用，无法启动")
        return false
    }

    private fun startForegroundSafely(port: Int): Boolean {
        return try {
            val notification = notificationHelper.buildForegroundNotification(port)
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

    private fun writePortFile(port: Int) {
        try {
            val portFile = File(filesDir, PORT_FILE_NAME)
            portFile.writeText(port.toString(), Charsets.UTF_8)
            TokenManager.chmod600(portFile)
        } catch (t: Throwable) {
            Log.w(TAG, "写入 port.txt 失败", t)
        }
    }

    private fun deletePortFile() {
        try {
            File(filesDir, PORT_FILE_NAME).delete()
        } catch (_: Throwable) {
        }
    }

    private fun requestShutdownFromHttp() {
        Log.i(TAG, "收到 /api/shutdown 请求，稍后停止服务")
        mainHandler.postDelayed({
            shutdownService("api_shutdown")
        }, API_SHUTDOWN_DELAY_MILLIS)
    }

    /**
     * 统一清理流程：关闭 NanoHTTPD -> 释放线程池 -> stopSelf -> 移除前台通知。
     * 使用 AtomicBoolean 保证只执行一次。
     */
    private fun shutdownService(reason: String) {
        if (!shuttingDown.compareAndSet(false, true)) return
        lastStopReason = reason
        isRunning = false
        mainHandler.removeCallbacks(idleCheckRunnable)
        Log.i(TAG, "停止桥接服务：$reason")

        val server = httpServer
        httpServer = null
        if (server != null) {
            // 1. 关闭 NanoHTTPD
            try {
                server.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "关闭 HTTP 服务失败", t)
            }
            // 2. 释放线程池
            server.shutdownExecutor()
        }

        try {
            capabilityExecutor.releaseTts()
        } catch (_: Throwable) {
        }
        listeningPort = 0
        deletePortFile()

        // 3. stopSelf()
        try {
            stopSelf()
        } catch (_: Throwable) {
        }
        // 4. 移除前台通知
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            Log.w(TAG, "移除前台通知失败", t)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // API 34+ 前台服务超时兜底：立即停止，避免 RemoteServiceException
        Log.w(TAG, "前台服务超时回调 startId=$startId fgsType=$fgsType，立即停止")
        shutdownService("fgs_timeout")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            LogBuffer.clear()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            LogBuffer.clear()
            // 释放可重建对象（TTS 会在下次调用时懒加载重建）
            try {
                capabilityExecutor.releaseTts()
            } catch (_: Throwable) {
            }
            System.gc()
        }
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)

        val server = httpServer
        httpServer = null
        if (server != null) {
            try {
                server.stop()
            } catch (_: Throwable) {
            }
            try {
                server.shutdownExecutor()
            } catch (_: Throwable) {
            }
        }

        try {
            capabilityExecutor.release()
        } catch (_: Throwable) {
        }
        try {
            shizukuHelper.release()
        } catch (_: Throwable) {
        }

        listeningPort = 0
        deletePortFile()

        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ShizukuBridge"
        const val ACTION_START = "com.hongzhong.shizukubridge.action.START"
        const val ACTION_WAKE = "com.hongzhong.shizukubridge.action.WAKE"
        const val ACTION_STOP = "com.hongzhong.shizukubridge.action.STOP"

        const val NOTIFICATION_ID = NotificationHelper.FOREGROUND_NOTIFICATION_ID

        private const val PORT_START = 47110
        private const val PORT_ATTEMPTS = 20
        private const val PORT_FILE_NAME = "port.txt"

        private const val IDLE_CHECK_INTERVAL_MILLIS = 10_000L
        private const val IDLE_TIMEOUT_MILLIS = 45_000L
        private const val API_SHUTDOWN_DELAY_MILLIS = 300L

        /** 供 MainActivity 轮询读取；service 不持有 Activity 引用。 */
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var listeningPort: Int = 0
            private set

        @Volatile
        var lastStopReason: String = ""
            private set
    }
}
