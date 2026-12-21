package com.hongzhong.shizukubridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 仅用于在开机后提示用户“桥接未运行”，绝不在此启动 BridgeService。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (BridgeService.isRunning) return
        try {
            val helper = NotificationHelper(context.applicationContext)
            helper.showStatusNotification(
                "ShizukuBridge 客户端未运行",
                "请打开 ShizukuBridge 并启动客户端，以连接 ShizukuBridgeLib 的本地 HTTPS 服务"
            )
        } catch (t: Throwable) {
            Log.w("ShizukuBridge", "开机提示通知失败", t)
        }
    }
}
