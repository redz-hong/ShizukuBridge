package com.hongzhong.shizukubridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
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
     * 通道 importance 按 priority 映射：low / default / high（high 使用 IMPORTANCE_HIGH）。
     * sound 支持 default/notification/alarm/ringtone/none 或 content:// / android.resource:// URI；
     * Android 8+ 的声音属性绑定在 NotificationChannel 上，声音变化时重建通道以生效。
     */
    fun showNotification(
        title: String,
        text: String,
        channel: String,
        priority: String,
        sound: String = ""
    ): Boolean {
        if (!hasNotificationPermission()) return false
        val channelId = sanitizeChannelId(channel)
        val importance = priorityToImportance(priority)
        val soundUri = resolveSoundUri(sound)
        ensureRequestChannel(channelId, importance, priority, soundUri)

        return try {
            val builder = Notification.Builder(appContext, channelId)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setPriority(priorityToNotificationPriority(priority))
                .setAutoCancel(true)
            if (soundUri != null) {
                builder.setSound(soundUri, AUDIO_ATTRIBUTES)
            }
            val notification = builder.build()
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
        ensureRequestChannel(
            CHANNEL_CLIPBOARD,
            importance,
            "default",
            resolveSoundUri("default")
        )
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

    private fun ensureRequestChannel(
        channelId: String,
        importance: Int,
        priority: String,
        soundUri: Uri?
    ) {
        val existing = notificationManager.getNotificationChannel(channelId)
        if (existing != null && (existing.importance != importance || existing.sound != soundUri)) {
            // Android 创建通道后不能直接修改 importance / 提示音，删除后重建以匹配请求。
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
                if (soundUri != null) {
                    setSound(soundUri, AUDIO_ATTRIBUTES)
                } else {
                    setSound(null, null)
                }
                enableVibration(importance >= NotificationManager.IMPORTANCE_DEFAULT)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * 解析通知声音：仅接受内置提示音名称、none 或 content:// / android.resource:// URI；
     * 其他未知值回退到默认通知音，避免访问任意 file:// 路径。
     */
    private fun resolveSoundUri(spec: String): Uri? {
        val trimmed = spec.trim()
        return when (trimmed.lowercase()) {
            "", "default", "notification" ->
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            "alarm" -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            "ringtone" -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            "none", "silent", "off" -> null
            else -> {
                val parsed = try {
                    Uri.parse(trimmed)
                } catch (_: Throwable) {
                    null
                }
                val scheme = parsed?.scheme?.lowercase()
                if (parsed != null && (scheme == "content" || scheme == "android.resource")) {
                    parsed
                } else {
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                }
            }
        }
    }

    private fun priorityToNotificationPriority(priority: String): Int {
        return when (priority.lowercase()) {
            "low" -> Notification.PRIORITY_LOW
            "high" -> Notification.PRIORITY_HIGH
            else -> Notification.PRIORITY_DEFAULT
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
        private val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        const val CHANNEL_SERVICE = "bridge_service"
        const val CHANNEL_STATUS = "bridge_status"
        const val CHANNEL_CLIPBOARD = "bridge_clipboard"
        const val FOREGROUND_NOTIFICATION_ID = 1001
    }
}
