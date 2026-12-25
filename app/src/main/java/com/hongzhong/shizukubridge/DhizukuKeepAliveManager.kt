package com.hongzhong.shizukubridge

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuUserServiceArgs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 界面展示用的 Dhizuku 后台保活级别。 */
enum class KeepAliveLevel {
    IDLE,
    PENDING,
    ACTIVE,
    ERROR
}

data class DhizukuKeepAliveStatus(
    val enabled: Boolean,
    val active: Boolean,
    val level: KeepAliveLevel,
    val text: String
)

/**
 * 在客户端服务中绑定 Dhizuku 用户服务并应用/解除后台保活策略。
 *
 * - 开关默认开启，持久化于既有 bridge_ui_prefs 的 dhizuku_keep_alive_enabled；
 * - 仅在 Dhizuku 状态为 ready 时绑定，未安装/未激活/未授权时安全降级；
 * - 所有 Dhizuku/Binder 调用均在单线程 daemon 调度器执行并捕获异常；
 * - 手动停止客户端服务时尝试解除应用管控与系统应用豁免。
 */
class DhizukuKeepAliveManager(context: Context) {

    private val appContext = context.applicationContext
    private val targetPackage = appContext.packageName
    private val serviceArgs = DhizukuUserServiceArgs(
        ComponentName(targetPackage, DhizukuKeepAliveUserService::class.java.name)
    )
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dhizuku-keepalive").apply { isDaemon = true }
    }
    private val refreshScheduled = AtomicBoolean(false)

    // 以下状态只在单线程 executor 上读写。
    private var started = false
    private var binding = false
    private var bindStartedAt = 0L
    private var binder: IBinder? = null
    private var applied = false
    private var appliedMessage = ""
    private var disabledCleanupDone = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            submit { handleConnected(service) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            submit { handleDisconnected() }
        }
    }

    private fun submit(task: () -> Unit) {
        try {
            executor.execute {
                try {
                    task()
                } catch (t: Throwable) {
                    Log.w(TAG, "Dhizuku 保活任务异常", t)
                }
            }
        } catch (_: RejectedExecutionException) {
        } catch (t: Throwable) {
            Log.w(TAG, "提交 Dhizuku 保活任务失败", t)
        }
    }

    /** 客户端服务启动后调用。 */
    fun start() {
        submit {
            if (started) {
                doRefresh()
                return@submit
            }
            started = true
            disabledCleanupDone = false
            publishCurrentState()
            doRefresh()
        }
    }

    /** 健康检查/界面开关变化后调用；合并重复刷新请求。 */
    fun refresh() {
        if (!refreshScheduled.compareAndSet(false, true)) return
        submit {
            refreshScheduled.set(false)
            if (started) doRefresh()
        }
    }

    /**
     * 客户端服务停止时调用。releasePolicies 为 true 时先尝试解除已应用的策略，
     * 最多等待 500ms 让事务完成，避免阻塞主线程过久。
     */
    fun stop(releasePolicies: Boolean) {
        val latch = CountDownLatch(1)
        val accepted = try {
            executor.execute {
                try {
                    if (started) {
                        if (releasePolicies) {
                            releaseBeforeStop()
                        }
                        cleanupBinding()
                        started = false
                        applied = false
                        publish(
                            isEnabled(appContext),
                            false,
                            KeepAliveLevel.IDLE,
                            "服务未运行：Dhizuku 后台保活已停止"
                        )
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "停止 Dhizuku 保活异常", t)
                } finally {
                    latch.countDown()
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        } catch (_: Throwable) {
            false
        }
        if (accepted) {
            try {
                latch.await(500L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        try {
            executor.shutdownNow()
        } catch (_: Throwable) {
        }
    }

    private fun doRefresh() {
        val enabled = isEnabled(appContext)
        if (!enabled) {
            refreshDisabled()
            return
        }

        val state = DhizukuHelper.detectState(appContext)
        if (state != PrivilegeState.READY) {
            if (binder != null || binding) cleanupBinding()
            applied = false
            val reason = when (state) {
                PrivilegeState.NOT_INSTALLED -> "未安装 Dhizuku"
                PrivilegeState.NOT_RUNNING -> "Dhizuku 未激活或服务不可达"
                PrivilegeState.NO_PERMISSION -> "尚未授予 Dhizuku 权限"
                PrivilegeState.READY -> ""
            }
            publish(
                true,
                false,
                KeepAliveLevel.PENDING,
                "等待 Dhizuku：$reason"
            )
            return
        }

        val currentBinder = binder
        if (currentBinder != null && currentBinder.isBinderAlive) {
            if (!applied) {
                applyOnBoundService(currentBinder)
            } else {
                publish(true, true, KeepAliveLevel.ACTIVE, appliedMessage)
            }
            return
        }
        if (currentBinder != null) {
            cleanupBinding()
        }

        if (binding) {
            val elapsed = SystemClock.elapsedRealtime() - bindStartedAt
            if (elapsed < BIND_TIMEOUT_MS) {
                publish(true, false, KeepAliveLevel.PENDING, "正在连接 Dhizuku 后台保活服务...")
                return
            }
            cleanupBinding()
        }
        startBinding()
    }

    private fun refreshDisabled() {
        val currentBinder = binder
        if (currentBinder != null && currentBinder.isBinderAlive) {
            val result = transact(currentBinder, DhizukuKeepAliveProtocol.TRANSACTION_RELEASE)
            if (result.ok) {
                disabledCleanupDone = true
                applied = false
                publish(
                    false,
                    false,
                    KeepAliveLevel.IDLE,
                    "已停用：已恢复应用管控与系统应用豁免"
                )
                cleanupBinding()
            } else {
                publish(
                    false,
                    false,
                    KeepAliveLevel.ERROR,
                    "已停用，但恢复系统策略失败：${result.message}"
                )
            }
            return
        }
        if (currentBinder != null) {
            cleanupBinding()
        }
        if (disabledCleanupDone) {
            publish(false, false, KeepAliveLevel.IDLE, "已停用：不使用 Dhizuku 修改系统保活策略")
            return
        }

        val state = DhizukuHelper.detectState(appContext)
        if (state != PrivilegeState.READY) {
            if (binder != null || binding) cleanupBinding()
            publish(false, false, KeepAliveLevel.IDLE, "已停用：不使用 Dhizuku 修改系统保活策略")
            return
        }

        if (binding) {
            val elapsed = SystemClock.elapsedRealtime() - bindStartedAt
            if (elapsed < BIND_TIMEOUT_MS) {
                publish(false, false, KeepAliveLevel.PENDING, "正在清理 Dhizuku 保活策略...")
                return
            }
            cleanupBinding()
        }
        // 即使开关关闭，也在 Dhizuku 可用时绑定一次以清理历史上可能残留的策略。
        startBinding()
    }

    private fun startBinding() {
        binding = true
        bindStartedAt = SystemClock.elapsedRealtime()
        val enabled = isEnabled(appContext)
        publish(
            enabled,
            false,
            KeepAliveLevel.PENDING,
            if (enabled) "正在连接 Dhizuku 后台保活服务..." else "正在清理 Dhizuku 保活策略..."
        )
        try {
            if (!Dhizuku.init(appContext)) {
                binding = false
                publish(
                    enabled,
                    false,
                    KeepAliveLevel.ERROR,
                    if (enabled) "Dhizuku 初始化失败" else "清理失败：Dhizuku 初始化失败"
                )
                return
            }
            if (!Dhizuku.bindUserService(serviceArgs, connection)) {
                binding = false
                publish(
                    enabled,
                    false,
                    KeepAliveLevel.ERROR,
                    if (enabled) "无法绑定 Dhizuku 后台保活服务" else "清理失败：无法绑定 Dhizuku"
                )
            }
        } catch (t: Throwable) {
            binding = false
            Log.w(TAG, "绑定 Dhizuku 后台保活服务异常", t)
            publish(
                enabled,
                false,
                KeepAliveLevel.ERROR,
                "Dhizuku 保活绑定异常：${brief(t)}"
            )
        }
    }

    private fun handleConnected(service: IBinder?) {
        if (!started) {
            cleanupBinding()
            return
        }
        binding = false
        if (service == null) {
            binder = null
            applied = false
            publish(
                isEnabled(appContext),
                false,
                KeepAliveLevel.ERROR,
                "Dhizuku 后台保活服务返回空 Binder"
            )
            return
        }
        binder = service
        val enabled = isEnabled(appContext)
        if (enabled) {
            applyOnBoundService(service)
        } else {
            val result = transact(service, DhizukuKeepAliveProtocol.TRANSACTION_RELEASE)
            applied = false
            if (result.ok) {
                disabledCleanupDone = true
                publish(
                    false,
                    false,
                    KeepAliveLevel.IDLE,
                    "已停用：已恢复应用管控与系统应用豁免"
                )
                cleanupBinding()
            } else {
                publish(
                    false,
                    false,
                    KeepAliveLevel.ERROR,
                    "已停用，但恢复系统策略失败：${result.message}"
                )
            }
        }
    }

    private fun applyOnBoundService(service: IBinder) {
        val result = transact(service, DhizukuKeepAliveProtocol.TRANSACTION_APPLY)
        if (result.ok) {
            applied = true
            appliedMessage = "已生效：${result.message}"
            publish(true, true, KeepAliveLevel.ACTIVE, appliedMessage)
        } else {
            applied = false
            appliedMessage = "应用失败：${result.message}"
            publish(true, false, KeepAliveLevel.ERROR, appliedMessage)
        }
    }

    private fun handleDisconnected() {
        cleanupBinding()
        applied = false
        if (started) {
            val enabled = isEnabled(appContext)
            publish(
                enabled,
                false,
                if (enabled) KeepAliveLevel.PENDING else KeepAliveLevel.IDLE,
                if (enabled) "Dhizuku 保活连接断开，等待重试" else "已停用"
            )
        }
    }

    private fun cleanupBinding() {
        val hadConnection = binding || binder != null
        binding = false
        binder = null
        if (hadConnection) {
            try {
                Dhizuku.unbindUserService(connection)
            } catch (t: Throwable) {
                Log.w(TAG, "解绑 Dhizuku 后台保活服务失败", t)
            }
        }
    }

    private fun releaseBeforeStop() {
        val currentBinder = binder
        if (currentBinder != null && currentBinder.isBinderAlive) {
            val result = transact(currentBinder, DhizukuKeepAliveProtocol.TRANSACTION_RELEASE)
            Log.i(TAG, "停止服务时解除 Dhizuku 后台保活：ok=${result.ok} ${result.message}")
        }
    }

    private fun transact(binder: IBinder, code: Int): KeepAliveResult {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DhizukuKeepAliveProtocol.DESCRIPTOR)
            data.writeString(targetPackage)
            if (!binder.transact(code, data, reply, 0)) {
                KeepAliveResult(false, "Binder 事务被拒绝")
            } else {
                reply.readException()
                val ok = reply.readInt() == 1
                val message = reply.readString().orEmpty()
                KeepAliveResult(ok, message)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "调用 Dhizuku 后台保活服务失败 code=$code", t)
            KeepAliveResult(false, brief(t))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun publishCurrentState() {
        val enabled = isEnabled(appContext)
        publish(
            enabled,
            false,
            KeepAliveLevel.IDLE,
            if (enabled) "正在准备 Dhizuku 后台保活..." else "已停用：不使用 Dhizuku 修改系统保活策略"
        )
    }

    private fun publish(enabled: Boolean, active: Boolean, level: KeepAliveLevel, text: String) {
        status = DhizukuKeepAliveStatus(enabled, active, level, text)
    }

    private fun brief(t: Throwable): String {
        val name = t.javaClass.simpleName.ifBlank { t.javaClass.name }
        val message = t.message?.replace('\n', ' ')?.take(80)
        return if (message.isNullOrBlank()) name else "$name($message)"
    }

    private data class KeepAliveResult(val ok: Boolean, val message: String)

    companion object {
        private const val TAG = "ShizukuBridge"
        private const val KEY_KEEP_ALIVE_ENABLED = "dhizuku_keep_alive_enabled"
        private const val BIND_TIMEOUT_MS = 8_000L

        @Volatile
        var status: DhizukuKeepAliveStatus = DhizukuKeepAliveStatus(
            true,
            false,
            KeepAliveLevel.IDLE,
            "尚未启动"
        )
            private set

        fun isEnabled(context: Context): Boolean {
            return try {
                context.getSharedPreferences(PrivilegeManager.PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_KEEP_ALIVE_ENABLED, true)
            } catch (_: Throwable) {
                true
            }
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            try {
                context.getSharedPreferences(PrivilegeManager.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_KEEP_ALIVE_ENABLED, enabled)
                    .apply()
            } catch (t: Throwable) {
                Log.w(TAG, "保存 Dhizuku 后台保活开关失败", t)
            }
        }

        fun currentStatus(context: Context): DhizukuKeepAliveStatus {
            return status.copy(enabled = isEnabled(context))
        }
    }
}
