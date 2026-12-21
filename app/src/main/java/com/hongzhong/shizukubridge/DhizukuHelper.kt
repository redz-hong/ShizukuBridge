package com.hongzhong.shizukubridge

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener

/**
 * Dhizuku（DeviceOwner 权限）状态检测与授权请求。
 * 与 Shizuku 集成完全独立：Shizuku 依赖 ADB/root 服务，Dhizuku 依赖设备所有者。
 * 所有 Dhizuku API 调用均包裹 try-catch，失败时返回可展示状态而不抛出异常。
 */
object DhizukuHelper {

    private const val TAG = "ShizukuBridge"
    private const val DHIZUKU_PACKAGE = "com.rosan.dhizuku"

    @Volatile
    private var pendingPermissionListener: DhizukuRequestPermissionListener? = null

    /**
     * 四态探测：
     * - not_installed：未安装 Dhizuku
     * - not_running：已安装但未激活为设备所有者，或 Dhizuku 服务不可达
     * - no_permission：已连接 Dhizuku 但本应用尚未获授权
     * - ready：已授权，可使用 Dhizuku 能力
     */
    @JvmStatic
    fun detectState(context: Context): PrivilegeState {
        val appContext = context.applicationContext
        if (!PrivilegeManager.isPackageInstalled(appContext, DHIZUKU_PACKAGE)) {
            return PrivilegeState.NOT_INSTALLED
        }

        val initialized = try {
            Dhizuku.init(appContext)
        } catch (t: Throwable) {
            Log.w(TAG, "检测 Dhizuku 服务失败", t)
            false
        }
        if (!initialized) return PrivilegeState.NOT_RUNNING

        return try {
            if (Dhizuku.isPermissionGranted()) PrivilegeState.READY else PrivilegeState.NO_PERMISSION
        } catch (t: Throwable) {
            Log.w(TAG, "检测 Dhizuku 权限失败", t)
            PrivilegeState.NOT_RUNNING
        }
    }

    /** 发起 Dhizuku 授权请求；结果在主线程回调，true 表示已授权。 */
    @JvmStatic
    fun requestPermission(context: Context, onResult: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        fun deliver(granted: Boolean) {
            mainHandler.post { onResult(granted) }
        }

        try {
            if (!Dhizuku.init(appContext)) {
                deliver(false)
                return
            }
            if (Dhizuku.isPermissionGranted()) {
                deliver(true)
                return
            }

            val listener = object : DhizukuRequestPermissionListener() {
                override fun onRequestPermission(grantResult: Int) {
                    if (pendingPermissionListener === this) {
                        pendingPermissionListener = null
                    }
                    deliver(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
            pendingPermissionListener = listener
            Dhizuku.requestPermission(listener)
        } catch (t: Throwable) {
            pendingPermissionListener = null
            Log.w(TAG, "请求 Dhizuku 权限失败", t)
            deliver(false)
        }
    }
}
