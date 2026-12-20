package com.hongzhong.shizukubridge

import android.content.Context

/**
 * 可调用的系统能力白名单。
 * 每个开关保存在 SharedPreferences 中，key 为 "cap_<能力名>"。
 */
enum class Capability(
    val key: String,
    val defaultEnabled: Boolean,
    val displayName: String,
    val description: String
) {
    NOTIFY(
        key = "notify",
        defaultEnabled = true,
        displayName = "通知",
        description = "发送系统通知（无需 Shizuku）"
    ),
    VIBRATE(
        key = "vibrate",
        defaultEnabled = true,
        displayName = "震动",
        description = "控制设备震动"
    ),
    TTS(
        key = "tts",
        defaultEnabled = false,
        displayName = "文字转语音",
        description = "调用系统 TTS 朗读文本"
    ),
    CLIPBOARD(
        key = "clipboard",
        defaultEnabled = false,
        displayName = "剪贴板",
        description = "写入系统剪贴板（不可用时降级为通知）"
    ),
    SHIZUKU_EXEC(
        key = "shizuku_exec",
        defaultEnabled = false,
        displayName = "Shizuku 命令执行",
        description = "通过 Shizuku 执行 shell 命令"
    );

    companion object {
        const val PREFS_NAME = "bridge_prefs"
        private const val KEY_PREFIX = "cap_"

        fun fromKey(key: String): Capability? = entries.firstOrNull { it.key == key }

        fun isEnabled(context: Context, capability: Capability): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_PREFIX + capability.key, capability.defaultEnabled)
        }

        fun setEnabled(context: Context, capability: Capability, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_PREFIX + capability.key, enabled).apply()
        }

        /** 返回当前已开启的能力名列表，供 /api/hello 使用。 */
        fun enabledKeys(context: Context): List<String> {
            return entries.filter { isEnabled(context, it) }.map { it.key }
        }
    }
}
