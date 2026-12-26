package com.hongzhong.shizukubridge

import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

sealed class ShellResult {
    data class Success(
        val stdout: String,
        val stderr: String,
        val exitCode: Int
    ) : ShellResult()

    data class Failure(
        val httpStatus: Int,
        val error: String
    ) : ShellResult()
}

/**
 * Shizuku 四态状态机、权限请求监听与 Binder 死亡监听。
 * 所有 Shizuku API 调用均包裹 try-catch，异常只记录日志并转换为可返回的错误。
 */
class ShizukuHelper(context: Context) {

    private val appContext = context.applicationContext
    private val notificationHelper = NotificationHelper(appContext)

    @Volatile
    var state: ShizukuState = ShizukuState.NOT_INSTALLED
        private set

    @Volatile
    private var released = false

    private var permissionListener: Shizuku.OnRequestPermissionResultListener? = null
    private var linkedBinder: IBinder? = null

    private val deathRecipient = IBinder.DeathRecipient { onBinderDied() }

    init {
        registerPermissionListener()
        refresh()
    }

    private fun registerPermissionListener() {
        try {
            val listener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
                if (requestCode == PERMISSION_REQUEST_CODE) {
                    refresh()
                }
            }
            permissionListener = listener
            Shizuku.addRequestPermissionResultListener(listener)
        } catch (t: Throwable) {
            Log.w(TAG, "注册 Shizuku 权限结果监听失败", t)
        }
    }

    @Synchronized
    fun refresh(): ShizukuState {
        if (released) return state
        val detected = detectState(appContext)
        state = detected
        if (detected == ShizukuState.READY || detected == ShizukuState.NO_PERMISSION) {
            linkBinderIfNeeded()
        }
        return state
    }

    private fun linkBinderIfNeeded() {
        val binder = try {
            Shizuku.getBinder()
        } catch (t: Throwable) {
            Log.w(TAG, "读取 Shizuku Binder 失败", t)
            null
        } ?: return

        if (linkedBinder === binder) return
        unlinkBinder()
        try {
            binder.linkToDeath(deathRecipient, 0)
            linkedBinder = binder
        } catch (t: Throwable) {
            Log.w(TAG, "注册 Shizuku Binder 死亡监听失败", t)
        }
    }

    private fun unlinkBinder() {
        val binder = linkedBinder
        linkedBinder = null
        if (binder != null) {
            try {
                binder.unlinkToDeath(deathRecipient, 0)
            } catch (_: Throwable) {
                // Binder 已死亡时 unlinkToDeath 会失败，忽略即可
            }
        }
    }

    private fun onBinderDied() {
        linkedBinder = null
        state = ShizukuState.NOT_RUNNING
        Log.w(TAG, "Shizuku Binder 已断开")
        try {
            notificationHelper.showStatusNotification(
                "Shizuku 已断开",
                "Shizuku 服务已断开，请重启 Shizuku 后再使用桥接服务"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "发送 Shizuku 断开通知失败", t)
        }
    }

    /**
     * 仅在当前处于 NO_PERMISSION 时请求权限。
     * 结果通过 OnRequestPermissionResultListener 回调更新状态。
     */
    fun requestPermission() {
        if (released) return
        if (refresh() != ShizukuState.NO_PERMISSION) return
        try {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (t: Throwable) {
            Log.w(TAG, "请求 Shizuku 权限失败", t)
        }
    }

    /**
     * 通过 Shizuku 远程进程直接执行结构化参数数组（等价于远程 ProcessBuilder(argv)），
     * 不经过本地 Shell，也不以应用自身 untrusted_app 身份执行。
     * 普通模式由 ShellExecutor 传入绝对路径与参数；作者模式传入 /system/bin/sh -c。
     */
    fun runProcess(argv: List<String>, timeoutSeconds: Long = 10L): ShellResult {
        if (argv.isEmpty()) {
            return ShellResult.Failure(400, "empty_command")
        }
        return try {
            if (refresh() != ShizukuState.READY) {
                return ShellResult.Failure(503, "shizuku_not_ready")
            }
            val process = createRemoteProcess(argv)
                ?: return ShellResult.Failure(503, "shizuku_error")
            executeProcess(process, timeoutSeconds)
        } catch (t: Throwable) {
            Log.w(TAG, "执行 Shizuku 命令异常", t)
            ShellResult.Failure(503, "shizuku_error")
        }
    }

    /**
     * 历史接口：通过 Shizuku 远程进程执行 /system/bin/sh -c <command>。
     * 新的客户端 Shell 任务应调用 [runProcess] 并自行传入结构化 argv。
     */
    fun runShell(command: String, timeoutSeconds: Long = 10L): ShellResult {
        return runProcess(listOf("/system/bin/sh", "-c", command), timeoutSeconds)
    }

    private fun createRemoteProcess(argv: List<String>): Process? {
        // 官方 Shizuku 13.1.5 的 newProcess(String[] cmd, String[] env, String dir)
        // 是私有静态方法，通过反射调用；直接传入参数数组，避免本地 Shell 解释。
        val stringArrayClass = arrayOf<String>().javaClass
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            stringArrayClass,
            stringArrayClass,
            String::class.java
        )
        method.isAccessible = true
        val result = method.invoke(null, argv.toTypedArray(), null, null)
        return result as? Process
    }

    private fun executeProcess(process: Process, timeoutSeconds: Long): ShellResult {
        val stdout = LimitedByteArrayOutputStream(MAX_OUTPUT_BYTES)
        val stderr = LimitedByteArrayOutputStream(MAX_OUTPUT_BYTES)

        val stdoutThread = Thread({
            copyStream(process.inputStream, stdout)
        }, "bridge-exec-stdout").apply {
            isDaemon = true
            start()
        }
        val stderrThread = Thread({
            copyStream(process.errorStream, stderr)
        }, "bridge-exec-stderr").apply {
            isDaemon = true
            start()
        }

        val exitCode = AtomicInteger(-1)
        val waiterThread = Thread({
            try {
                exitCode.set(process.waitFor())
            } catch (_: Throwable) {
                // 超时销毁或中断时会抛出异常
            }
        }, "bridge-exec-wait").apply {
            isDaemon = true
            start()
        }

        waiterThread.join(timeoutSeconds * 1000L)
        if (waiterThread.isAlive) {
            try {
                process.destroy()
            } catch (_: Throwable) {
            }
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {
            }
            waiterThread.interrupt()
            closeQuietly(process.inputStream)
            closeQuietly(process.errorStream)
            closeQuietly(process.outputStream)
            return ShellResult.Failure(504, "command_timeout")
        }

        stdoutThread.join(500L)
        stderrThread.join(500L)
        return ShellResult.Success(
            stdout = stdout.toUtf8String(),
            stderr = stderr.toUtf8String(),
            exitCode = exitCode.get()
        )
    }

    fun release() {
        synchronized(this) {
            if (released) return
            released = true
        }
        permissionListener?.let { listener ->
            try {
                Shizuku.removeRequestPermissionResultListener(listener)
            } catch (t: Throwable) {
                Log.w(TAG, "移除 Shizuku 权限结果监听失败", t)
            }
        }
        permissionListener = null
        unlinkBinder()
    }

    private class LimitedByteArrayOutputStream(private val limit: Int) : ByteArrayOutputStream() {
        @Synchronized
        override fun write(b: Int) {
            if (count < limit) {
                super.write(b)
            }
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (count >= limit) return
            val allowed = minOf(len, limit - count)
            if (allowed > 0) {
                super.write(b, off, allowed)
            }
        }

        @Synchronized
        fun toUtf8String(): String = toByteArray().toString(Charsets.UTF_8)
    }

    companion object {
        private const val TAG = "ShizukuBridge"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val PERMISSION_REQUEST_CODE = 4101
        private const val MAX_OUTPUT_BYTES = 64 * 1024

        /** 无副作用的状态探测，供 Activity 刷新界面使用。 */
        fun detectState(context: Context): PrivilegeState {
            val ping = try {
                Shizuku.pingBinder()
            } catch (t: Throwable) {
                Log.w(TAG, "检测 Shizuku Binder 失败", t)
                false
            }

            if (ping) {
                val granted = try {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                } catch (t: Throwable) {
                    Log.w(TAG, "检测 Shizuku 权限失败", t)
                    false
                }
                return if (granted) ShizukuState.READY else ShizukuState.NO_PERMISSION
            }

            val installed = try {
                context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                // 兼容极旧版本：用 Shizuku.isPreV11() 辅助判断
                try {
                    Shizuku.isPreV11()
                } catch (_: Throwable) {
                    false
                }
            } catch (t: Throwable) {
                Log.w(TAG, "检测 Shizuku 安装状态失败", t)
                false
            }
            return if (installed) PrivilegeState.NOT_RUNNING else PrivilegeState.NOT_INSTALLED
        }

        /** 供界面按钮直接发起 Shizuku 授权请求；返回是否成功拉起请求。 */
        fun requestPermissionFromUi(context: Context): Boolean {
            if (detectState(context) != PrivilegeState.NO_PERMISSION) return false
            return try {
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "请求 Shizuku 权限失败", t)
                false
            }
        }

        private fun copyStream(input: InputStream, output: LimitedByteArrayOutputStream) {
            try {
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
            } catch (_: Throwable) {
                // 流关闭或超时中断时忽略
            } finally {
                closeQuietly(input)
            }
        }

        private fun closeQuietly(closeable: AutoCloseable?) {
            if (closeable == null) return
            try {
                closeable.close()
            } catch (_: Throwable) {
            }
        }
    }
}
