package com.hongzhong.shizukubridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 开机、应用更新后自动启动客户端前台服务。
 * 服务启动后由常驻通知守护后台进程；若自动启动失败则发提示通知。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return
        val appContext = context.applicationContext
        val started = BridgeService.start(appContext)
        if (started) {
            Log.i("ShizukuBridge", "收到 $action，已自动启动客户端服务")
        } else {
            Log.w("ShizukuBridge", "收到 $action，自动启动客户端服务失败")
            try {
                NotificationHelper(appContext).showStatusNotification(
                    "ShizukuBridge 自动启动失败",
                    "请在系统设置中允许 ShizukuBridge 自启动和后台运行，然后打开应用重试"
                )
            } catch (t: Throwable) {
                Log.w("ShizukuBridge", "发送自动启动失败通知失败", t)
            }
        }
    }

    companion object {
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
