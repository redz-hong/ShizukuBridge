package com.hongzhong.shizukubridge

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import java.lang.reflect.InvocationTargetException

/**
 * 运行在 Dhizuku（DeviceOwner）进程中的保活策略执行器。
 *
 * Dhizuku 通过反射加载本类并使用 (Context) 构造器实例化，因此必须保留类名、
 * 构造器与 Binder.transact 入口。所有策略调用均包裹 try-catch，失败只回传
 * 状态而不抛出异常，避免影响 Dhizuku 服务进程。
 */
class DhizukuKeepAliveUserService(context: Context) : Binder() {

    private val serviceContext: Context = context

    override fun getInterfaceDescriptor(): String = DhizukuKeepAliveProtocol.DESCRIPTOR

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Dhizuku UserService 使用 FIRST_CALL_TRANSACTION + 1/+2 作为启动/退出信号。
        if (code == IBinder.FIRST_CALL_TRANSACTION + 1 ||
            code == IBinder.FIRST_CALL_TRANSACTION + 2
        ) {
            return true
        }
        if (code != DhizukuKeepAliveProtocol.TRANSACTION_APPLY &&
            code != DhizukuKeepAliveProtocol.TRANSACTION_RELEASE
        ) {
            return super.onTransact(code, data, reply, flags)
        }
        if (reply == null) return false
        return try {
            data.enforceInterface(DhizukuKeepAliveProtocol.DESCRIPTOR)
            val packageName = data.readString()
            val result = if (packageName.isNullOrBlank() ||
                packageName == serviceContext.packageName
            ) {
                KeepAliveResult(false, "目标包名无效")
            } else if (code == DhizukuKeepAliveProtocol.TRANSACTION_APPLY) {
                applyKeepAlive(packageName)
            } else {
                releaseKeepAlive(packageName)
            }
            reply.writeNoException()
            reply.writeInt(if (result.ok) 1 else 0)
            reply.writeString(result.message)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "处理 Dhizuku 保活事务失败 code=$code", t)
            try {
                reply.writeNoException()
                reply.writeInt(0)
                reply.writeString("保活事务异常: ${brief(t)}")
            } catch (_: Throwable) {
            }
            true
        }
    }

    private fun applyKeepAlive(packageName: String): KeepAliveResult {
        val dpm = serviceContext.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as? DevicePolicyManager
            ?: return KeepAliveResult(false, "无法获取 DevicePolicyManager")
        val admin = findDeviceOwnerComponent(dpm)
            ?: return KeepAliveResult(false, "Dhizuku 未处于设备所有者激活状态")

        val notes = ArrayList<String>()
        var userControlApplied = false
        var exemptionsApplied = false

        // Android 11+：禁止用户强行停止/清除数据，并自动豁免 App Standby Buckets。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val current = try {
                    dpm.getUserControlDisabledPackages(admin)?.toMutableList()
                        ?: mutableListOf()
                } catch (t: Throwable) {
                    Log.w(TAG, "读取应用管控列表失败，按空列表处理", t)
                    mutableListOf()
                }
                if (!current.contains(packageName)) current.add(packageName)
                dpm.setUserControlDisabledPackages(admin, current)
                userControlApplied = true
                val confirmed = try {
                    dpm.getUserControlDisabledPackages(admin)?.contains(packageName) == true
                } catch (_: Throwable) {
                    false
                }
                notes.add(
                    if (confirmed) {
                        "已禁止强行停止/清除数据并豁免 App Standby"
                    } else {
                        "应用管控已提交（未确认）"
                    }
                )
            } catch (t: Throwable) {
                Log.w(TAG, "setUserControlDisabledPackages 失败", t)
                notes.add("应用管控失败: ${brief(t)}")
            }
        } else {
            notes.add("Android 11 以下不支持应用管控锁定")
        }

        // Android 15+（@SystemApi）：豁免休眠、电源限制与后台启动限制。
        // 在 Dhizuku 进程内通过反射调用；方法不存在或权限不足时安全降级。
        val exemptionMethod = try {
            DevicePolicyManager::class.java.getMethod(
                "setApplicationExemptions",
                String::class.java,
                Set::class.java
            )
        } catch (_: NoSuchMethodException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "查找 setApplicationExemptions 失败", t)
            null
        }
        if (exemptionMethod != null) {
            try {
                exemptionMethod.invoke(
                    dpm,
                    packageName,
                    setOf(
                        EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION,
                        EXEMPT_FROM_HIBERNATION,
                        EXEMPT_FROM_POWER_RESTRICTIONS
                    )
                )
                exemptionsApplied = true
                notes.add("系统应用豁免已生效（休眠/电源/后台启动）")
            } catch (t: Throwable) {
                val cause = if (t is InvocationTargetException) t.targetException else t
                Log.w(TAG, "setApplicationExemptions 调用失败", cause)
                notes.add("系统应用豁免失败: ${brief(cause)}")
            }
        }

        // Android 13+：自动授予通知权限，保证常驻前台通知可显示。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val granted = dpm.setPermissionGrantState(
                    admin,
                    packageName,
                    Manifest.permission.POST_NOTIFICATIONS,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
                notes.add(if (granted) "已自动授予通知权限" else "通知权限自动授予未生效")
            } catch (t: Throwable) {
                Log.w(TAG, "setPermissionGrantState 失败", t)
                notes.add("通知权限自动授予失败: ${brief(t)}")
            }
        }

        val ok = userControlApplied || exemptionsApplied
        if (!ok && notes.isEmpty()) {
            notes.add("当前系统不支持可用的 Dhizuku 后台保活策略")
        }
        return KeepAliveResult(ok, notes.joinToString("；"))
    }

    private fun releaseKeepAlive(packageName: String): KeepAliveResult {
        val dpm = serviceContext.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as? DevicePolicyManager
            ?: return KeepAliveResult(false, "无法获取 DevicePolicyManager")
        val admin = findDeviceOwnerComponent(dpm)
            ?: return KeepAliveResult(false, "Dhizuku 未处于设备所有者激活状态")

        val notes = ArrayList<String>()
        var ok = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val current = try {
                    dpm.getUserControlDisabledPackages(admin)?.toList() ?: emptyList()
                } catch (t: Throwable) {
                    Log.w(TAG, "读取应用管控列表失败", t)
                    null
                }
                if (current == null) {
                    ok = false
                    notes.add("读取应用管控列表失败")
                } else if (current.contains(packageName)) {
                    val updated = current.filter { it != packageName }
                    dpm.setUserControlDisabledPackages(admin, updated)
                    notes.add("已恢复应用管控")
                } else {
                    notes.add("应用管控未启用")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "解除应用管控失败", t)
                ok = false
                notes.add("解除应用管控失败: ${brief(t)}")
            }
        }

        val exemptionMethod = try {
            DevicePolicyManager::class.java.getMethod(
                "setApplicationExemptions",
                String::class.java,
                Set::class.java
            )
        } catch (_: NoSuchMethodException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "查找 setApplicationExemptions 失败", t)
            null
        }
        if (exemptionMethod != null) {
            try {
                exemptionMethod.invoke(dpm, packageName, emptySet<Int>())
                notes.add("已清除系统应用豁免")
            } catch (t: Throwable) {
                val cause = if (t is InvocationTargetException) t.targetException else t
                Log.w(TAG, "清除系统应用豁免失败", cause)
                ok = false
                notes.add("清除系统应用豁免失败: ${brief(cause)}")
            }
        }

        return KeepAliveResult(ok, notes.joinToString("；"))
    }

    private fun findDeviceOwnerComponent(dpm: DevicePolicyManager): ComponentName? {
        return try {
            dpm.activeAdmins?.firstOrNull { admin ->
                try {
                    dpm.isDeviceOwnerApp(admin.packageName)
                } catch (_: Throwable) {
                    false
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "查询设备所有者组件失败", t)
            null
        }
    }

    private fun brief(t: Throwable): String {
        val name = t.javaClass.simpleName.ifBlank { t.javaClass.name }
        val message = t.message?.replace('\n', ' ')?.take(80)
        return if (message.isNullOrBlank()) name else "$name($message)"
    }

    private data class KeepAliveResult(val ok: Boolean, val message: String)

    companion object {
        private const val TAG = "ShizukuBridge"

        // DevicePolicyManager.EXEMPT_FROM_*（Android 15 @SystemApi 常量值）
        private const val EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION = 2
        private const val EXEMPT_FROM_HIBERNATION = 3
        private const val EXEMPT_FROM_POWER_RESTRICTIONS = 4
    }
}
