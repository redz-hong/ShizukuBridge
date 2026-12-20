package com.hongzhong.shizukubridge

import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * 按 URI 做滑动窗口限流：同一接口 60 秒内最多 120 次。
 * 使用 ConcurrentHashMap<String, ArrayDeque<Long>> 保存最近请求时间戳。
 */
class RateLimiter(
    private val maxRequests: Int = MAX_REQUESTS,
    private val windowMillis: Long = WINDOW_MILLIS
) {
    data class Decision(
        val allowed: Boolean,
        val retryAfterSeconds: Long = 0L
    )

    private val records = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun check(uri: String, now: Long = System.currentTimeMillis()): Decision {
        val timestamps = records.computeIfAbsent(uri) { ArrayDeque() }
        synchronized(timestamps) {
            // 先移除窗口期之外的旧记录
            while (timestamps.isNotEmpty()) {
                val oldest = timestamps.peekFirst() ?: break
                if (now - oldest < windowMillis) break
                timestamps.pollFirst()
            }

            if (timestamps.size >= maxRequests) {
                val oldest = timestamps.peekFirst() ?: now
                val remainingMillis = (oldest + windowMillis - now).coerceAtLeast(1L)
                val retryAfter = ((remainingMillis + 999L) / 1000L).coerceAtLeast(1L)
                return Decision(allowed = false, retryAfterSeconds = retryAfter)
            }

            timestamps.addLast(now)
            return Decision(allowed = true)
        }
    }

    fun clear() {
        records.clear()
    }

    companion object {
        private const val MAX_REQUESTS = 120
        private const val WINDOW_MILLIS = 60_000L
    }
}
