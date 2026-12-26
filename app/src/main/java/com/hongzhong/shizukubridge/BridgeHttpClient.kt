package com.hongzhong.shizukubridge

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * 连接 ShizukuBridgeLib 本地 HTTPS 服务的客户端。
 *
 * - 固定目标地址：https://127.0.0.1:47110
 * - 使用随 APK 打包的证书精确信任 ShizukuBridgeLib 的自签名证书，
 *   并额外校验主机名与证书 SHA-256 指纹
 * - 强制仅启用 TLS 1.2 / TLS 1.3
 * - 所有请求都携带 ShizukuBridge 加密保存的 X-Bridge-Token
 */
class BridgeHttpClient(
    private val appContext: Context,
    private val tokenManager: TokenManager = TokenManager(appContext.filesDir),
    private val port: Int = BridgeService.DEFAULT_PORT
) {
    data class HttpResult(
        val ok: Boolean,
        val status: Int,
        val body: String,
        val error: String? = null
    )

    data class RemoteCommand(
        val id: String,
        val action: String,
        val payload: JSONObject
    )

    data class PollResult(
        val ok: Boolean,
        val commands: List<RemoteCommand>,
        val error: String? = null,
        val status: Int = 200,
        /** 服务端下发的作者模式状态位（仅作任务模式参考，全部安全校验在服务端完成）。 */
        val devMode: Boolean = false
    )

    private val sslContext: SSLContext by lazy { buildPinnedSslContext() }
    private val tlsSocketFactory: SSLSocketFactory by lazy {
        Tls12PlusSocketFactory(sslContext.socketFactory)
    }
    private val pinnedHostnameVerifier: HostnameVerifier by lazy {
        HostnameVerifier { hostname, session -> verifyPinnedHost(hostname, session) }
    }

    fun hello(): HttpResult = post("/api/hello", JSONObject())

    fun readFile(path: String): ByteArray? {
        val payload = JSONObject().put("path", path)
        val result = post("/api/readFile", payload)
        if (!isSuccessful(result)) return null
        val content = parseData(result.body)?.optString("content", "") ?: return null
        if (content.isEmpty()) return null
        return try {
            Base64.decode(content, Base64.DEFAULT)
        } catch (_: Throwable) {
            null
        }
    }

    fun writeFile(path: String, data: ByteArray): Boolean {
        val payload = JSONObject()
            .put("path", path)
            .put("data", Base64.encodeToString(data, Base64.NO_WRAP))
        val result = post("/api/writeFile", payload)
        if (!isSuccessful(result)) return false
        return parseData(result.body)?.optBoolean("written", false) == true
    }

    fun playSystemSound(soundId: String): Boolean {
        val payload = JSONObject().put("soundId", soundId)
        val result = post("/api/playSystemSound", payload)
        if (!isSuccessful(result)) return false
        return parseData(result.body)?.optBoolean("queued", false) == true
    }

    fun vibrate(milliseconds: Long): Boolean {
        val payload = JSONObject().put("milliseconds", milliseconds)
        val result = post("/api/vibrate", payload)
        if (!isSuccessful(result)) return false
        return parseData(result.body)?.optBoolean("queued", false) == true
    }

    fun pollCommands(maxCommands: Int = DEFAULT_POLL_MAX): PollResult {
        val payload = JSONObject().put("max", maxCommands)
        val result = post("/api/commands/poll", payload)
        if (!isSuccessful(result)) {
            val parsedError = try {
                JSONObject(result.body).optString("error", "").ifBlank { null }
            } catch (_: Throwable) {
                null
            }
            return PollResult(
                ok = false,
                commands = emptyList(),
                error = parsedError ?: result.error ?: "HTTP ${result.status}",
                status = result.status
            )
        }
        val data = parseData(result.body)
            ?: return PollResult(false, emptyList(), "invalid_response", result.status)
        val array = data.optJSONArray("commands")
            ?: return PollResult(true, emptyList(), null, result.status)
        val commands = ArrayList<RemoteCommand>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.optString("id", "")
            val action = item.optString("action", "")
                .ifBlank { item.optString("taskType", "") }
            if (id.isBlank() || action.isBlank()) continue
            commands.add(
                RemoteCommand(
                    id = id,
                    action = action,
                    payload = item.optJSONObject("payload") ?: JSONObject()
                )
            )
        }
        val devMode = data.optBoolean("devMode", false)
        return PollResult(true, commands, null, result.status, devMode)
    }

    fun reportCommandResult(
        id: String,
        ok: Boolean,
        status: Int,
        detail: String,
        durationMs: Long,
        stdout: String? = null,
        stderr: String? = null,
        exitCode: Int? = null
    ): HttpResult {
        val payload = JSONObject()
            .put("id", id)
            .put("ok", ok)
            .put("status", status)
            .put("detail", detail.take(MAX_DETAIL_CHARS))
            .put("durationMs", durationMs.coerceAtLeast(0L))
        if (stdout != null) {
            payload.put("stdout", stdout.take(MAX_OUTPUT_CHARS))
        }
        if (stderr != null) {
            payload.put("stderr", stderr.take(MAX_OUTPUT_CHARS))
        }
        if (exitCode != null) {
            payload.put("exitCode", exitCode)
        }
        val result = post("/api/commands/result", payload)
        if (!isSuccessful(result)) return result
        return if (parseData(result.body)?.optBoolean("recorded", false) == true) {
            result
        } else {
            result.copy(ok = false, error = "result_not_recorded")
        }
    }

    fun shutdown(): Boolean {
        val result = post("/api/shutdown", JSONObject())
        if (!isSuccessful(result)) return false
        return parseData(result.body)?.optBoolean("bye", false) == true
    }

    fun post(path: String, payload: JSONObject = JSONObject()): HttpResult {
        var connection: HttpsURLConnection? = null
        return try {
            val url = URL("https://${BridgeService.HOST}:$port$path")
            connection = (url.openConnection() as HttpsURLConnection).apply {
                sslSocketFactory = tlsSocketFactory
                hostnameVerifier = pinnedHostnameVerifier
                connectTimeout = CONNECT_TIMEOUT_MILLIS
                readTimeout = READ_TIMEOUT_MILLIS
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Cache-Control", "no-store")
                setRequestProperty("X-Bridge-Token", tokenManager.getToken())
            }

            val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bodyBytes.size)
            connection.outputStream.use { it.write(bodyBytes) }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            HttpResult(ok = true, status = status, body = responseText)
        } catch (t: Throwable) {
            Log.w(TAG, "HTTPS request failed path=$path", t)
            HttpResult(
                ok = false,
                status = 0,
                body = "",
                error = t.message ?: t.javaClass.simpleName
            )
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun verifyPinnedHost(hostname: String?, session: SSLSession?): Boolean {
        if (hostname != BridgeService.HOST || session == null) return false
        return try {
            val certificate = session.peerCertificates.firstOrNull() ?: return false
            val actualPin = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            MessageDigest.isEqual(actualPin, PINNED_CERT_SHA256)
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildPinnedSslContext(): SSLContext {
        val certBytes = appContext.assets.open(CERT_ASSET).use { it.readBytes() }
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes))
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry(CERT_ALIAS, certificate)
        }
        val trustManagerFactory = TrustManagerFactory.getInstance(
            TrustManagerFactory.getDefaultAlgorithm()
        ).apply {
            init(keyStore)
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, trustManagerFactory.trustManagers, null)
        }
    }

    private fun isSuccessful(result: HttpResult): Boolean {
        if (!result.ok || result.status != 200) return false
        return try {
            JSONObject(result.body).optBoolean("ok", false)
        } catch (_: Throwable) {
            false
        }
    }

    private fun parseData(body: String): JSONObject? {
        return try {
            val root = JSONObject(body)
            if (!root.optBoolean("ok", false)) return null
            root.optJSONObject("data")
        } catch (_: Throwable) {
            null
        }
    }

    private class Tls12PlusSocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {

        private fun enforceProtocols(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols.toSet()
                val enabled = STRONG_PROTOCOLS.filter { it in supported }
                if (enabled.isNotEmpty()) {
                    socket.enabledProtocols = enabled.toTypedArray()
                }
            }
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(
            s: Socket,
            host: String,
            port: Int,
            autoClose: Boolean
        ): Socket = enforceProtocols(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket =
            enforceProtocols(delegate.createSocket(host, port))

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int
        ): Socket = enforceProtocols(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            enforceProtocols(delegate.createSocket(host, port))

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int
        ): Socket = enforceProtocols(delegate.createSocket(address, port, localAddress, localPort))

        companion object {
            private val STRONG_PROTOCOLS = listOf("TLSv1.3", "TLSv1.2")
        }
    }

    companion object {
        private const val TAG = "ShizukuBridge"
        private const val CERT_ASSET = "shizukubridge_cert.der"
        private const val CERT_ALIAS = "shizukubridge"
        private const val CONNECT_TIMEOUT_MILLIS = 3_000
        private const val READ_TIMEOUT_MILLIS = 5_000
        private const val DEFAULT_POLL_MAX = 16
        private const val MAX_DETAIL_CHARS = 256
        private const val MAX_OUTPUT_CHARS = 8192

        // ShizukuBridgeLib 随包证书 SHA-256 指纹
        private val PINNED_CERT_SHA256 = "E846F84183605E595227E098C7384E35557C28208014E9DEBBEA812FCCBC630E"
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
    }
}
