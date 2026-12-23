package com.hongzhong.shizukubridge

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 负责生成、加密保存、读取和常量时间校验本地 token。
 *
 * - 新 Token 使用 SecureRandom 生成 32 字节（256 位）随机数，Base64 URL-safe 无填充编码；
 * - 使用 Android Keystore 中不可导出的 AES-256-GCM 密钥加密保存到 filesDir/token.enc，
 *   文件权限为 600；
 * - 兼容旧版 filesDir/token.txt：仅当旧 Token 满足强随机格式时迁移并加密保存，
 *   弱/非随机旧 Token 会被自动轮换为新随机 Token，随后删除明文旧文件。
 */
class TokenManager(private val filesDir: File) {

    private val encryptedTokenFile = File(filesDir, ENCRYPTED_TOKEN_FILE_NAME)
    private val legacyTokenFile = File(filesDir, LEGACY_TOKEN_FILE_NAME)

    @Volatile
    private var cachedToken: String? = null

    fun getToken(): String {
        cachedToken?.let { return it }
        synchronized(LOCK) {
            cachedToken?.let { return it }

            val decrypted = readEncryptedToken()
            if (decrypted != null && isStrongToken(decrypted)) {
                chmod600(encryptedTokenFile)
                cleanupLegacyToken()
                cachedToken = decrypted
                return decrypted
            }

            if (decrypted != null) {
                // 已加密文件中的 Token 不满足强随机格式（例如旧版遗留），删除后重新生成
                Log.w(TAG, "检测到弱 Token，重新生成随机 Token")
                try {
                    encryptedTokenFile.delete()
                } catch (_: Throwable) {
                }
            }

            val legacy = readLegacyToken()
            if (legacy != null && isStrongToken(legacy)) {
                val saved = writeEncryptedToken(legacy)
                if (saved) {
                    cleanupLegacyToken()
                }
                cachedToken = legacy
                return legacy
            }

            if (legacy != null) {
                Log.w(TAG, "检测到旧版弱/非随机 Token，轮换为新的随机 Token")
            }
            cleanupLegacyToken()

            val generated = generateStrongToken()
            if (!writeEncryptedToken(generated)) {
                Log.e(TAG, "Token 加密保存失败，本次进程内仍使用新生成的随机 Token")
            }
            cachedToken = generated
            return generated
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

    private fun generateStrongToken(): String {
        val randomBytes = ByteArray(TOKEN_BYTES)
        SECURE_RANDOM.nextBytes(randomBytes)
        return Base64.encodeToString(
            randomBytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    /**
     * 强 Token 格式：32 字节随机数的 Base64 URL-safe 无填充编码（43 字符），
     * 且解码后字节多样性达到阈值，避免固定字符串或低熵伪随机值被继续沿用。
     */
    private fun isStrongToken(token: String): Boolean {
        if (!STRONG_TOKEN_PATTERN.matches(token)) return false
        return try {
            val decoded = Base64.decode(
                token,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            if (decoded.size != TOKEN_BYTES) return false
            val seen = BooleanArray(256)
            var distinct = 0
            for (byte in decoded) {
                val value = byte.toInt() and 0xFF
                if (!seen[value]) {
                    seen[value] = true
                    distinct++
                }
            }
            distinct >= MIN_DISTINCT_BYTES
        } catch (_: Throwable) {
            false
        }
    }

    private fun readLegacyToken(): String? {
        val token = try {
            if (legacyTokenFile.isFile) legacyTokenFile.readText(Charsets.UTF_8).trim() else ""
        } catch (_: Throwable) {
            ""
        }
        return token.takeIf { it.isNotEmpty() }
    }

    private fun cleanupLegacyToken() {
        try {
            if (legacyTokenFile.exists()) {
                legacyTokenFile.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun readEncryptedToken(): String? {
        if (!encryptedTokenFile.isFile) return null
        return try {
            val bytes = encryptedTokenFile.readBytes()
            if (bytes.size <= HEADER_SIZE + GCM_TAG_BYTES) return null
            if (!hasMagic(bytes)) return null
            val ivLength = bytes[4].toInt() and 0xFF
            if (ivLength < GCM_IV_MIN_BYTES || ivLength > GCM_IV_MAX_BYTES) return null
            val cipherTextOffset = HEADER_SIZE + ivLength
            if (bytes.size <= cipherTextOffset + GCM_TAG_BYTES - 1) return null

            val iv = bytes.copyOfRange(HEADER_SIZE, cipherTextOffset)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD)
            val plain = cipher.doFinal(bytes, cipherTextOffset, bytes.size - cipherTextOffset)
            String(plain, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            Log.w(TAG, "读取加密 Token 失败，将重新生成", t)
            null
        }
    }

    private fun writeEncryptedToken(token: String): Boolean {
        val tempFile = File(filesDir, "$ENCRYPTED_TOKEN_FILE_NAME.tmp")
        return try {
            filesDir.mkdirs()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(AAD)
            val iv = cipher.iv
            val cipherText = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
            if (iv.size !in GCM_IV_MIN_BYTES..GCM_IV_MAX_BYTES) {
                throw IllegalStateException("Unexpected GCM IV length: ${iv.size}")
            }

            val output = ByteArrayOutputStream()
            output.write(MAGIC)
            output.write(iv.size)
            output.write(iv)
            output.write(cipherText)
            val bytes = output.toByteArray()

            tempFile.outputStream().use { stream ->
                stream.write(bytes)
                stream.flush()
                try {
                    stream.fd.sync()
                } catch (_: Throwable) {
                }
            }
            chmod600(tempFile)
            if (encryptedTokenFile.exists()) {
                try {
                    encryptedTokenFile.delete()
                } catch (_: Throwable) {
                }
            }
            if (!tempFile.renameTo(encryptedTokenFile)) {
                encryptedTokenFile.writeBytes(bytes)
                try {
                    tempFile.delete()
                } catch (_: Throwable) {
                }
            }
            chmod600(encryptedTokenFile)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "加密保存 Token 失败", t)
            try {
                tempFile.delete()
            } catch (_: Throwable) {
            }
            false
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = try {
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (t: Throwable) {
            Log.w(TAG, "读取 Keystore 密钥失败，将重新创建", t)
            try {
                keyStore.deleteEntry(KEY_ALIAS)
            } catch (_: Throwable) {
            }
            null
        }
        if (existing != null) return existing

        synchronized(KEY_LOCK) {
            val reloaded = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val reloadedKey = try {
                reloaded.getKey(KEY_ALIAS, null) as? SecretKey
            } catch (_: Throwable) {
                null
            }
            if (reloadedKey != null) return reloadedKey

            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE
            )
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).apply {
                setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                setKeySize(256)
                setRandomizedEncryptionRequired(true)
            }.build()
            generator.init(spec)
            return generator.generateKey()
        }
    }

    private fun hasMagic(bytes: ByteArray): Boolean {
        if (bytes.size < HEADER_SIZE) return false
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) return false
        }
        return true
    }

    companion object {
        private const val TAG = "ShizukuBridge"
        private const val LEGACY_TOKEN_FILE_NAME = "token.txt"
        private const val ENCRYPTED_TOKEN_FILE_NAME = "token.enc"

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "shizukubridge_token_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private val AAD = "shizukubridge-token-v1".toByteArray(Charsets.UTF_8)

        private const val TOKEN_BYTES = 32
        private const val MIN_DISTINCT_BYTES = 24
        private val STRONG_TOKEN_PATTERN = Regex("^[A-Za-z0-9_-]{43}$")
        private val SECURE_RANDOM = SecureRandom()

        // 文件格式：MAGIC(4) + IV长度(1) + IV(12) + GCM密文与16字节标签
        private val MAGIC = byteArrayOf(
            'S'.code.toByte(),
            'B'.code.toByte(),
            'T'.code.toByte(),
            '1'.code.toByte()
        )
        private const val HEADER_SIZE = 5
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val GCM_IV_MIN_BYTES = 12
        private const val GCM_IV_MAX_BYTES = 16

        // 0600 八进制 = 384 十进制
        private const val MODE_600 = 0x180
        private val LOCK = Any()
        private val KEY_LOCK = Any()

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
