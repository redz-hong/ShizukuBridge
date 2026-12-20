package com.hongzhong.shizukubridge

import android.system.Os
import android.util.Base64
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 负责生成、保存、读取和常量时间校验本地 token。
 * token 保存在 filesDir/token.txt，文件权限为 600。
 */
class TokenManager(private val filesDir: File) {

    private val tokenFile = File(filesDir, TOKEN_FILE_NAME)

    @Volatile
    private var cachedToken: String? = null

    fun getToken(): String {
        cachedToken?.let { return it }
        synchronized(LOCK) {
            cachedToken?.let { return it }

            val existing = try {
                if (tokenFile.isFile) tokenFile.readText(Charsets.UTF_8).trim() else ""
            } catch (_: Throwable) {
                ""
            }
            if (existing.isNotEmpty()) {
                chmod600(tokenFile)
                cachedToken = existing
                return existing
            }

            val randomBytes = ByteArray(32)
            SecureRandom().nextBytes(randomBytes)
            val token = Base64.encodeToString(
                randomBytes,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            try {
                filesDir.mkdirs()
                tokenFile.writeText(token, Charsets.UTF_8)
                chmod600(tokenFile)
            } catch (_: Throwable) {
                // 写入失败时仍然返回本次生成的 token，至少保证当前进程可用
            }
            cachedToken = token
            return token
        }
    }

    /** 使用 MessageDigest.isEqual 进行常量时间比较。 */
    fun verify(providedToken: String?): Boolean {
        if (providedToken == null) return false
        val expected = getToken()
        return try {
            MessageDigest.isEqual(
                providedToken.toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8)
            )
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private const val TOKEN_FILE_NAME = "token.txt"

        // 0600 八进制 = 384 十进制
        private const val MODE_600 = 0x180
        private val LOCK = Any()

        fun chmod600(file: File) {
            try {
                Os.chmod(file.absolutePath, MODE_600)
            } catch (_: Throwable) {
                try {
                    file.setReadable(false, false)
                    file.setWritable(false, false)
                    file.setExecutable(false, false)
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                } catch (_: Throwable) {
                    // 忽略权限设置失败
                }
            }
        }
    }
}
