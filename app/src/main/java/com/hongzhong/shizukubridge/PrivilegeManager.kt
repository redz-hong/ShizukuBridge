package com.hongzhong.shizukubridge

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/** 权限来源：Shizuku（ADB/root）与 Dhizuku（DeviceOwner）相互独立。 */
enum class PrivilegeProvider(
    val storageValue: String,
    val displayName: String,
    val packageName: String
) {
    SHIZUKU("shizuku", "Shizuku", "moe.shizuku.privileged.api"),
    DHIZUKU("dhizuku", "Dhizuku", "com.rosan.dhizuku");

    companion object {
        fun fromStorageValue(value: String?): PrivilegeProvider {
            return entries.firstOrNull { it.storageValue == value } ?: SHIZUKU
        }
    }
}

/** 两种权限来源共用的四态，保留原 apiValue 便于日志/文档对照。 */
enum class PrivilegeState(val apiValue: String) {
    NOT_INSTALLED("not_installed"),
    NOT_RUNNING("not_running"),
    NO_PERMISSION("no_permission"),
    READY("ready")
}

/** 兼容既有 ShizukuState 命名。 */
typealias ShizukuState = PrivilegeState

/** 界面选择与权限来源状态探测的统一入口。 */
object PrivilegeManager {

    private const val TAG = "ShizukuBridge"
    const val PREFS_NAME = "bridge_ui_prefs"
    private const val KEY_PROVIDER = "privilege_provider"

    fun getSelectedProvider(context: Context): PrivilegeProvider {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return PrivilegeProvider.fromStorageValue(prefs.getString(KEY_PROVIDER, null))
    }

    fun setSelectedProvider(context: Context, provider: PrivilegeProvider) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_PROVIDER, provider.storageValue).apply()
    }

    /** 只做状态探测，不弹出权限请求界面。 */
    fun detectState(context: Context, provider: PrivilegeProvider): PrivilegeState {
        return when (provider) {
            PrivilegeProvider.SHIZUKU -> ShizukuHelper.detectState(context)
            PrivilegeProvider.DHIZUKU -> DhizukuHelper.detectState(context)
        }
    }

    fun isPackageInstalled(context: Context, packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (t: Throwable) {
            Log.w(TAG, "检测应用安装状态失败：$packageName", t)
            false
        }
    }
}
