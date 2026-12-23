package com.hongzhong.shizukubridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * 负责创建通知通道、前台服务通知、普通通知以及剪贴板降级通知。
 * 只持有 Application Context，不持有 Activity 引用。
 */
class NotificationHelper(context: Context) {

    private val appContext = context.applicationContext
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val nextNotificationId = AtomicInteger(2000)

    init {
        ensureServiceChannel()
        ensureStatusChannel()
    }

    fun ensureServiceChannel() {
        val channel = NotificationChannel(
            CHANNEL_SERVICE,
            "桥接服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "ShizukuBridge 前台客户端服务运行状态（常驻通知守护后台进程）"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun ensureStatusChannel() {
        val channel = NotificationChannel(
            CHANNEL_STATUS,
            "桥接状态提示",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "ShizukuBridge 状态提示"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    fun buildForegroundNotification(port: Int, connected: Boolean? = null): Notification {
        ensureServiceChannel()
        val stateText = when (connected) {
            true -> "已连接 https://127.0.0.1:$port"
            false -> "等待连接 https://127.0.0.1:$port"
            else -> "连接 https://127.0.0.1:$port"
        }
        val builder = Notification.Builder(appContext, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle("ShizukuBridge 客户端正在运行")
            .setContentText(stateText)
            .setContentIntent(openAppPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    /** 更新正在运行的前台服务通知（连接状态变化时调用）。 */
    fun updateForegroundNotification(port: Int, connected: Boolean) {
        try {
            notificationManager.notify(
                FOREGROUND_NOTIFICATION_ID,
                buildForegroundNotification(port, connected)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "更新前台服务通知失败", t)
        }
    }

    private fun openAppPendingIntent(): PendingIntent {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * 发送 /api/notify 请求的通知。
     * 通道 importance 按 priority 映射：low / default / high。
     */
    fun showNotification(
        title: String,
        text: String,
        channel: String,
        priority: String
    ): Boolean {
        if (!hasNotificationPermission()) return false
        val channelId = sanitizeChannelId(channel)
        val importance = priorityToImportance(priority)
        ensureRequestChannel(channelId, importance, priority)

        return try {
            val notification = Notification.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
            notificationManager.notify(nextNotificationId.getAndIncrement(), notification)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "发送通知失败", t)
            false
        }
    }

    /**
     * Android 13+ 无法直接写剪贴板时，把内容放进通知的 BigTextStyle 让用户长按复制。
     */
    fun showClipboardFallback(text: String): Boolean {
        if (!hasNotificationPermission()) return false
        val importance = NotificationManager.IMPORTANCE_DEFAULT
        ensureRequestChannel(CHANNEL_CLIPBOARD, importance, "default")
        return try {
            val notification = Notification.Builder(appContext, CHANNEL_CLIPBOARD)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle("剪贴板内容（请长按复制）")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
            notificationManager.notify(nextNotificationId.getAndIncrement(), notification)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "发送剪贴板降级通知失败", t)
            false
        }
    }

    /** 用于服务状态提示等通知。 */
    fun showStatusNotification(title: String, text: String): Boolean {
        if (!hasNotificationPermission()) return false
        ensureStatusChannel()
        return try {
            val notification = Notification.Builder(appContext, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppPendingIntent())
                .setAutoCancel(true)
                .build()
            notificationManager.notify(nextNotificationId.getAndIncrement(), notification)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "发送状态通知失败", t)
            false
        }
    }

    private fun ensureRequestChannel(channelId: String, importance: Int, priority: String) {
        val existing = notificationManager.getNotificationChannel(channelId)
        if (existing != null && existing.importance != importance) {
            // Android 创建通道后不能直接修改 importance，删除后重建以匹配请求优先级
            notificationManager.deleteNotificationChannel(channelId)
        }
        if (notificationManager.getNotificationChannel(channelId) == null) {
            val name = when (channelId) {
                CHANNEL_CLIPBOARD -> "剪贴板降级通知"
                "bridge" -> "桥接通知"
                else -> "桥接通知 ($priority)"
            }
            val channel = NotificationChannel(channelId, name, importance).apply {
                description = "由外部请求创建的通知通道"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun priorityToImportance(priority: String): Int {
        return when (priority.lowercase()) {
            "low" -> NotificationManager.IMPORTANCE_LOW
            "high" -> NotificationManager.IMPORTANCE_HIGH
            else -> NotificationManager.IMPORTANCE_DEFAULT
        }
    }

    private fun sanitizeChannelId(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "bridge"
        val sanitized = trimmed.replace(Regex("[^a-zA-Z0-9_.-]"), "_").take(64)
        return sanitized.ifEmpty { "bridge" }
    }

    fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    companion object {
        private const val TAG = "ShizukuBridge"
        const val CHANNEL_SERVICE = "bridge_service"
        const val CHANNEL_STATUS = "bridge_status"
        const val CHANNEL_CLIPBOARD = "bridge_clipboard"
        const val FOREGROUND_NOTIFICATION_ID = 1001
    }
}
