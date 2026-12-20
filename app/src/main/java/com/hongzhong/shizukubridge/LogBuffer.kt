package com.hongzhong.shizukubridge

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 仅在内存中保存最近 20 条请求日志的环形缓冲。
 * 每条日志只记录：时间戳、uri、来源 IP、状态码、耗时，不保存请求体。
 */
object LogBuffer {
    private const val TAG = "ShizukuBridge"
    private const val MAX_ENTRIES = 20

    data class Entry(
        val timestamp: Long,
        val uri: String,
        val ip: String,
        val status: Int,
        val durationMs: Long
    )

    private val deque = ArrayDeque<Entry>(MAX_ENTRIES)

    @Synchronized
    fun add(entry: Entry) {
        if (deque.size >= MAX_ENTRIES) {
            deque.pollFirst()
        }
        deque.addLast(entry)
        Log.d(TAG, "request uri=${entry.uri} ip=${entry.ip} status=${entry.status} duration=${entry.durationMs}ms")
    }

    @Synchronized
    fun record(uri: String, ip: String, status: Int, durationMs: Long) {
        add(Entry(System.currentTimeMillis(), uri, ip, status, durationMs))
    }

    @Synchronized
    fun snapshot(): List<Entry> = deque.toList()

    @Synchronized
    fun clear() {
        deque.clear()
    }

    @Synchronized
    fun format(): String {
        if (deque.isEmpty()) return "暂无请求日志"
        val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
        val builder = StringBuilder()
        for ((index, entry) in deque.withIndex()) {
            if (index > 0) builder.append('\n')
            builder.append(timeFormat.format(Date(entry.timestamp)))
                .append("  ")
                .append(entry.uri)
                .append("  ")
                .append(entry.ip)
                .append("  HTTP ")
                .append(entry.status)
                .append("  ")
                .append(entry.durationMs)
                .append("ms")
        }
        return builder.toString()
    }
}
