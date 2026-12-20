package com.hongzhong.shizukubridge

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.LinkedHashSet
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger

/**
 * NanoHTTPD 子类：只监听 127.0.0.1，负责路由分发、鉴权、限流与统一 JSON 响应。
 * 请求处理线程池固定 2 个 daemon 线程（bridge-http-1 / bridge-http-2）。
 */
class BridgeHttpServer(
    private val appContext: Context,
    port: Int,
    private val tokenManager: TokenManager,
    private val rateLimiter: RateLimiter,
    private val capabilityExecutor: CapabilityExecutor,
    private val shizukuHelper: ShizukuHelper,
    private val onRequestActivity: () -> Unit,
    private val onShutdownRequested: () -> Unit
) : NanoHTTPD(HOST, port) {

    @Volatile
    private var stopped = false

    private val httpExecutor: ThreadPoolExecutor = Executors.newFixedThreadPool(THREAD_POOL_SIZE) { runnable ->
        Thread(runnable, "bridge-http-${threadCounter.incrementAndGet()}").apply {
            isDaemon = true
        }
    } as ThreadPoolExecutor

    private val nanoAsyncRunner = object : NanoHTTPD.AsyncRunner {
        private val running =
            Collections.synchronizedSet(LinkedHashSet<NanoHTTPD.ClientHandler>())

        override fun exec(clientHandler: NanoHTTPD.ClientHandler) {
            if (stopped) {
                closeHandler(clientHandler)
                return
            }
            running.add(clientHandler)
            try {
                httpExecutor.execute {
                    try {
                        clientHandler.run()
                    } finally {
                        running.remove(clientHandler)
                    }
                }
            } catch (t: Throwable) {
                running.remove(clientHandler)
                closeHandler(clientHandler)
            }
        }

        override fun closed(clientHandler: NanoHTTPD.ClientHandler) {
            running.remove(clientHandler)
        }

        override fun closeAll() {
            val snapshot = synchronized(running) { running.toList() }
            for (handler in snapshot) {
                closeHandler(handler)
            }
            running.clear()
        }

        private fun closeHandler(clientHandler: NanoHTTPD.ClientHandler) {
            try {
                clientHandler.close()
            } catch (_: Throwable) {
            }
        }
    }

    init {
        setAsyncRunner(nanoAsyncRunner)
    }

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val startNanos = System.nanoTime()
        try {
            onRequestActivity()
        } catch (_: Throwable) {
        }

        val uri = try {
            session.uri ?: "/"
        } catch (_: Throwable) {
            "/"
        }
        val remoteIp = try {
            session.remoteIpAddress ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }

        var finalStatus = 500
        try {
            val response = handleRequest(session, uri)
            finalStatus = response.status.requestStatus
            return response
        } catch (t: Throwable) {
            Log.e(TAG, "处理请求异常 uri=$uri", t)
            finalStatus = 500
            return jsonResponse(500, errorJson("internal_error"))
        } finally {
            val durationMs = (System.nanoTime() - startNanos) / 1_000_000L
            try {
                LogBuffer.record(uri, remoteIp, finalStatus, durationMs)
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleRequest(session: NanoHTTPD.IHTTPSession, uri: String): NanoHTTPD.Response {
        if (session.method != NanoHTTPD.Method.POST) {
            return jsonResponse(405, errorJson("method_not_allowed"))
        }
        if (!uri.startsWith(API_PREFIX)) {
            return jsonResponse(404, errorJson("not_found"))
        }

        // 频率限制：同一接口每分钟最多 120 次
        val rateDecision = rateLimiter.check(uri)
        if (!rateDecision.allowed) {
            val body = errorJson("rate_limited")
                .put("retryAfter", rateDecision.retryAfterSeconds)
            return jsonResponse(429, body)
        }

        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (contentLength > MAX_BODY_BYTES) {
            return jsonResponse(413, errorJson("payload_too_large"))
        }
        val rawBody = readBody(session) ?: return jsonResponse(400, errorJson("bad_request"))

        if (uri == "/api/hello") {
            val state = shizukuHelper.refresh()
            val capabilities = JSONArray()
            for (key in Capability.enabledKeys(appContext)) {
                capabilities.put(key)
            }
            val data = JSONObject()
                .put("version", VERSION)
                .put("shizuku", state.apiValue)
                .put("capabilities", capabilities)
            return jsonResponse(200, successJson(data))
        }

        // 除 /api/hello 外，所有接口都必须校验 X-Bridge-Token
        val providedToken = headerIgnoreCase(session.headers, HEADER_TOKEN)
        if (!tokenManager.verify(providedToken)) {
            return jsonResponse(401, errorJson("unauthorized"))
        }

        return when (uri) {
            "/api/notify" -> handleCapability(rawBody, Capability.NOTIFY) {
                capabilityExecutor.executeNotify(it)
            }
            "/api/vibrate" -> handleCapability(rawBody, Capability.VIBRATE) {
                capabilityExecutor.executeVibrate(it)
            }
            "/api/tts" -> handleCapability(rawBody, Capability.TTS) {
                capabilityExecutor.executeTts(it)
            }
            "/api/clipboard" -> handleCapability(rawBody, Capability.CLIPBOARD) {
                capabilityExecutor.executeClipboard(it)
            }
            "/api/shizuku/exec" -> handleCapability(rawBody, Capability.SHIZUKU_EXEC) {
                capabilityExecutor.executeShizukuExec(it)
            }
            "/api/shutdown" -> {
                // 先返回成功响应，再由 Service 延迟关闭服务与通知
                onShutdownRequested()
                jsonResponse(200, successJson(JSONObject().put("bye", true)))
            }
            else -> jsonResponse(404, errorJson("not_found"))
        }
    }

    private fun handleCapability(
        rawBody: String,
        capability: Capability,
        action: (JSONObject) -> ExecResult
    ): NanoHTTPD.Response {
        if (!Capability.isEnabled(appContext, capability)) {
            val body = errorJson("capability_disabled").put("capability", capability.key)
            return jsonResponse(403, body)
        }

        val json = parseJson(rawBody)
        if (json == null) {
            return jsonResponse(400, errorJson("invalid_json"))
        }

        val result = try {
            action(json)
        } catch (t: Throwable) {
            Log.e(TAG, "执行能力 ${capability.key} 异常", t)
            ExecResult(500, error = "internal_error")
        }
        return resultToResponse(result)
    }

    private fun resultToResponse(result: ExecResult): NanoHTTPD.Response {
        val body = if (result.error == null) {
            successJson(result.data ?: JSONObject())
        } else {
            errorJson(result.error)
        }
        return jsonResponse(result.status, body)
    }

    private fun readBody(session: NanoHTTPD.IHTTPSession): String? {
        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            files["postData"] ?: ""
        } catch (t: Throwable) {
            Log.w(TAG, "读取请求体失败", t)
            null
        }
    }

    private fun parseJson(rawBody: String): JSONObject? {
        if (rawBody.isBlank()) return JSONObject()
        return try {
            JSONObject(rawBody)
        } catch (_: Throwable) {
            null
        }
    }

    private fun headerIgnoreCase(headers: Map<String, String>, name: String): String? {
        for ((key, value) in headers) {
            if (key.equals(name, ignoreCase = true)) {
                return value
            }
        }
        return null
    }

    private fun successJson(data: JSONObject): JSONObject {
        return JSONObject()
            .put("ok", true)
            .put("data", data)
    }

    private fun errorJson(error: String): JSONObject {
        return JSONObject()
            .put("ok", false)
            .put("error", error)
    }

    private fun jsonResponse(statusCode: Int, body: JSONObject): NanoHTTPD.Response {
        val status = statusFor(statusCode)
        val response = NanoHTTPD.newFixedLengthResponse(status, MIME_JSON, body.toString())
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun statusFor(statusCode: Int): NanoHTTPD.Response.IStatus {
        return NanoHTTPD.Response.Status.lookup(statusCode)
            ?: object : NanoHTTPD.Response.IStatus {
                // NanoHTTPD 2.3.1 的内置枚举没有 504，这里补充标准状态行
                override fun getDescription(): String {
                    return when (statusCode) {
                        504 -> "504 Gateway Timeout"
                        else -> "$statusCode Error"
                    }
                }

                override fun getRequestStatus(): Int = statusCode
            }
    }

    /** 关闭 NanoHTTPD 后调用，释放固定 2 线程的请求处理池。 */
    fun shutdownExecutor() {
        stopped = true
        try {
            httpExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val VERSION = "1.0.0"
        private const val TAG = "ShizukuBridge"
        private const val API_PREFIX = "/api/"
        private const val HEADER_TOKEN = "X-Bridge-Token"
        private const val MIME_JSON = "application/json; charset=utf-8"
        private const val THREAD_POOL_SIZE = 2
        private const val MAX_BODY_BYTES = 1024L * 1024L
        private val threadCounter = AtomicInteger(0)
    }
}
