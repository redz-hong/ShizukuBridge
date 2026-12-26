package com.hongzhong.shizukubridge

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Android 侧“哑终端”Shell 执行器。
 *
 * <h2>安全边界</h2>
 * - 本类<b>不包含任何白名单/黑名单等安全策略判断</b>：是否允许执行、以普通模式还是
 *   作者模式执行，全部由 Minecraft 服务端（ShizukuBridgeLib）前置决定。
 * - 普通模式（payload.devMode=false）绝不经过 `sh -c` 或任何 Shell 解释器，
 *   只使用 [ProcessBuilder] 的字符串数组直接执行由服务端下发的结构化
 *   binary/fixedArgs/userArgs。
 * - 二进制名通过固定只读表强行映射为系统绝对路径（如 dumpsys -> /system/bin/dumpsys），
 *   避免被 PATH 中的同名文件、符号链接或重命名文件劫持。
 * - 若服务端同时给出固定选项与用户参数，在执行数组中间插入 `--` 作为选项结束分隔符，
 *   防止用户参数被目标程序解释为新选项（与服务端拒绝 `-` 开头参数形成双重防护）。
 * - 只有服务端明确标记 devMode=true（作者模式）时，才使用 `/system/bin/sh -c` 执行
 *   服务端下发的原始命令；作者模式的红色全服警告由 Minecraft 服务端在入队前广播。
 */
class ShellExecutor {

    /**
     * 执行服务端下发的 shell 任务；根据 payload 中服务端写入的 devMode 选择执行方式。
     */
    fun executeShell(payload: JSONObject): ExecResult {
        val devMode = payload.optBoolean("devMode", false)
        return if (devMode) {
            executeDevCommand(payload)
        } else {
            executeNormalCommand(payload)
        }
    }

    /**
     * 普通模式：严格按服务端结构化字段组装 argv，不经过任何 Shell。
     */
    private fun executeNormalCommand(payload: JSONObject): ExecResult {
        val binary = payload.optString("binary", "")
        val absolutePath = BINARY_ABSOLUTE_PATHS[binary]
            ?: return ExecResult(400, error = "unknown_binary")
        val fixedArgs = readStringArray(payload.optJSONArray("fixedArgs"), "fixedArgs")
            ?: return ExecResult(400, error = "invalid_fixed_args")
        val userArgs = readStringArray(payload.optJSONArray("userArgs"), "userArgs")
            ?: return ExecResult(400, error = "invalid_user_args")

        val argv = ArrayList<String>(2 + fixedArgs.size + userArgs.size)
        argv.add(absolutePath)
        argv.addAll(fixedArgs)
        // 固定选项与用户参数之间插入 "--" 结束选项解析，阻止参数注入成新选项。
        // 当服务端没有下发固定选项时（如 settings get ... / getprop ...），
        // 这些程序不接受开头的 "--"，因此不插入分隔符；所有令牌仍来自服务端校验结果。
        if (fixedArgs.isNotEmpty() && userArgs.isNotEmpty()) {
            argv.add("--")
        }
        argv.addAll(userArgs)
        return runProcess(argv, NORMAL_TIMEOUT_SECONDS)
    }

    /**
     * 作者模式：服务端已跳过白名单并在全服发出红色警告，这里使用绝对路径 sh -c 执行。
     */
    private fun executeDevCommand(payload: JSONObject): ExecResult {
        val command = payload.optString("command", "").trim()
        if (command.isEmpty()) {
            return ExecResult(400, error = "empty_command")
        }
        val argv = listOf(DEV_SHELL_ABSOLUTE_PATH, "-c", command)
        return runProcess(argv, DEV_TIMEOUT_SECONDS)
    }

    private fun readStringArray(array: JSONArray?, field: String): List<String>? {
        if (array == null) return emptyList()
        if (array.length() > MAX_ARGS) {
            Log.w(TAG, "参数数量超过限制 field=$field length=${array.length()}")
            return null
        }
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.opt(i)
            if (item !is String) {
                Log.w(TAG, "参数类型非法 field=$field index=$i")
                return null
            }
            out.add(item)
        }
        return out
    }

    private fun runProcess(argv: List<String>, timeoutSeconds: Long): ExecResult {
        return try {
            // 字符串数组直接启动进程，不经过 Shell 解析（普通模式禁止 sh -c）。
            val process = ProcessBuilder(argv)
                .redirectErrorStream(false)
                .start()
            try {
                // 关闭子进程 stdin，避免等待输入的命令挂起。
                process.outputStream.close()
            } catch (_: Throwable) {
            }

            val stdout = LimitedByteArrayOutputStream(MAX_OUTPUT_BYTES)
            val stderr = LimitedByteArrayOutputStream(MAX_OUTPUT_BYTES)
            val stdoutThread = Thread({
                copyStream(process.inputStream, stdout)
            }, "bridge-shell-stdout").apply {
                isDaemon = true
                start()
            }
            val stderrThread = Thread({
                copyStream(process.errorStream, stderr)
            }, "bridge-shell-stderr").apply {
                isDaemon = true
                start()
            }

            val completed = try {
                process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!completed) {
                try {
                    process.destroy()
                } catch (_: Throwable) {
                }
                try {
                    process.destroyForcibly()
                } catch (_: Throwable) {
                }
                closeQuietly(process.inputStream)
                closeQuietly(process.errorStream)
                return ExecResult(504, error = "command_timeout")
            }

            val exitCode = try {
                process.exitValue()
            } catch (_: Throwable) {
                -1
            }
            stdoutThread.join(500L)
            stderrThread.join(500L)
            ExecResult(
                200,
                JSONObject()
                    .put("stdout", stdout.toUtf8String())
                    .put("stderr", stderr.toUtf8String())
                    .put("exitCode", exitCode)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Shell 命令执行失败", t)
            ExecResult(500, error = "shell_execution_failed")
        }
    }

    private fun copyStream(input: InputStream, output: LimitedByteArrayOutputStream) {
        try {
            val buffer = ByteArray(4096)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                // 超出上限后继续读取丢弃，避免子进程因管道写满阻塞。
            }
        } catch (_: Throwable) {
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
        private const val NORMAL_TIMEOUT_SECONDS = 10L
        private const val DEV_TIMEOUT_SECONDS = 15L
        private const val MAX_OUTPUT_BYTES = 64 * 1024
        private const val MAX_ARGS = 64
        private const val DEV_SHELL_ABSOLUTE_PATH = "/system/bin/sh"

        /**
         * 服务端规范二进制名到 Android 系统绝对路径的固定映射表；
         * 客户端永远不会使用 PATH 查找，也不接受服务端传入任意绝对路径。
         */
        private val BINARY_ABSOLUTE_PATHS: Map<String, String> = mapOf(
            "dumpsys" to "/system/bin/dumpsys",
            "settings" to "/system/bin/settings",
            "getprop" to "/system/bin/getprop",
            "pm" to "/system/bin/pm",
            "screencap" to "/system/bin/screencap"
        )
    }
}
