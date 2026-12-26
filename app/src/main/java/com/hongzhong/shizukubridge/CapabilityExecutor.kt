package com.hongzhong.shizukubridge

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ExecResult(
    val status: Int,
    val data: JSONObject? = null,
    val error: String? = null
)

/**
 * 将 HTTP API 动作映射到具体的 Android 系统能力实现。
 */
class CapabilityExecutor(
    context: Context,
    private val shizukuHelper: ShizukuHelper,
    private val notificationHelper: NotificationHelper
) {
    private val appContext = context.applicationContext
    private val shellExecutor = ShellExecutor(shizukuHelper)

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    @Volatile
    private var ttsFailed = false

    private val ttsLock = Any()
    private var ttsLatch: CountDownLatch? = null

    @Volatile
    private var activeRingtone: Ringtone? = null

    @Volatile
    private var activeToneGenerator: ToneGenerator? = null

    /**
     * 执行 ShizukuBridgeLib 下发的设备命令。
     */
    fun executeRemoteCommand(action: String, payload: JSONObject): ExecResult {
        return when (action) {
            "vibrate" -> {
                if (!Capability.isEnabled(appContext, Capability.VIBRATE)) {
                    return ExecResult(403, error = "capability_disabled")
                }
                val milliseconds = payload.optLong("milliseconds", -1L)
                if (milliseconds < 0L || milliseconds > 60_000L) {
                    return ExecResult(400, error = "invalid_milliseconds")
                }
                if (milliseconds == 0L) {
                    return ExecResult(200, JSONObject().put("vibrated", false))
                }
                val body = JSONObject().put(
                    "pattern",
                    JSONArray().put(0L).put(milliseconds)
                )
                executeVibrate(body)
            }
            "playSystemSound" -> executePlaySystemSound(payload)
            "tts" -> {
                if (!Capability.isEnabled(appContext, Capability.TTS)) {
                    return ExecResult(403, error = "capability_disabled")
                }
                executeTts(payload)
            }
            "notify" -> {
                if (!Capability.isEnabled(appContext, Capability.NOTIFY)) {
                    return ExecResult(403, error = "capability_disabled")
                }
                executeNotify(payload)
            }
            "shell" -> {
                // 是否为白名单/作者模式由 Minecraft 服务端 100% 判定；
                // 这里仅检查本机用户是否启用了命令执行能力开关，然后交给哑终端执行器。
                if (!Capability.isEnabled(appContext, Capability.SHIZUKU_EXEC)) {
                    return ExecResult(403, error = "capability_disabled")
                }
                shellExecutor.executeShell(payload)
            }
            else -> ExecResult(400, error = "unsupported_action")
        }
    }

    fun executeNotify(body: JSONObject): ExecResult {
        val title = body.optString("title", "").ifBlank { "ShizukuBridge" }
        val text = body.optString("text", "")
        val channel = body.optString("channel", "bridge").ifBlank { "bridge" }
        val priority = body.optString("priority", "default").lowercase()
        if (priority != "low" && priority != "default" && priority != "high") {
            return ExecResult(400, error = "invalid_priority")
        }
        val sound = body.optString("sound", "").trim()
        if (sound.length > 512) {
            return ExecResult(400, error = "sound_too_long")
        }

        val sent = notificationHelper.showNotification(title, text, channel, priority, sound)
        if (!sent) {
            return ExecResult(403, error = "notification_not_allowed")
        }
        return ExecResult(
            200,
            JSONObject()
                .put("sent", true)
                .put("channel", channel)
                .put("priority", priority)
                .put("sound", sound)
        )
    }

    fun executeVibrate(body: JSONObject): ExecResult {
        val rawPattern = body.optJSONArray("pattern") ?: return ExecResult(400, error = "missing_pattern")
        if (rawPattern.length() == 0 || rawPattern.length() > 256) {
            return ExecResult(400, error = "invalid_pattern")
        }
        val pattern = LongArray(rawPattern.length())
        for (i in 0 until rawPattern.length()) {
            val value = rawPattern.optLong(i, -1L)
            if (value < 0L) {
                return ExecResult(400, error = "invalid_pattern")
            }
            pattern[i] = value.coerceAtMost(60_000L)
        }
        if (pattern.all { it == 0L }) {
            return ExecResult(400, error = "invalid_pattern")
        }

        return try {
            val vibrator = getVibrator() ?: return ExecResult(403, error = "cannot_vibrate")
            if (!canVibrate(vibrator)) {
                return ExecResult(403, error = "cannot_vibrate")
            }
            val effect = VibrationEffect.createWaveform(pattern, -1)
            vibrator.vibrate(effect)
            ExecResult(200, JSONObject().put("vibrated", true))
        } catch (t: Throwable) {
            Log.w(TAG, "设备震动失败", t)
            ExecResult(403, error = "cannot_vibrate")
        }
    }

    fun executePlaySystemSound(body: JSONObject): ExecResult {
        val soundId = body.optString("soundId", "").trim()
        if (soundId.isEmpty()) {
            return ExecResult(400, error = "missing_sound_id")
        }
        return try {
            if (playLocalSound(soundId)) {
                ExecResult(
                    200,
                    JSONObject()
                        .put("played", true)
                        .put("soundId", soundId)
                )
            } else {
                ExecResult(503, error = "sound_unavailable")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "播放提示音失败 soundId=$soundId", t)
            ExecResult(503, error = "sound_unavailable")
        }
    }

    private fun playLocalSound(soundId: String): Boolean {
        val ringtoneType = when {
            soundId.contains("alarm", ignoreCase = true) -> RingtoneManager.TYPE_ALARM
            soundId.contains("ringtone", ignoreCase = true) ||
                soundId.contains("ring", ignoreCase = true) -> RingtoneManager.TYPE_RINGTONE
            else -> RingtoneManager.TYPE_NOTIFICATION
        }
        val uri = RingtoneManager.getDefaultUri(ringtoneType)
        if (uri != null) {
            try {
                val ringtone = RingtoneManager.getRingtone(appContext, uri)
                if (ringtone != null) {
                    try {
                        activeRingtone?.stop()
                    } catch (_: Throwable) {
                    }
                    ringtone.audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    ringtone.play()
                    activeRingtone = ringtone
                    return true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Ringtone 播放失败，回退 ToneGenerator", t)
            }
        }

        return try {
            try {
                activeToneGenerator?.release()
            } catch (_: Throwable) {
            }
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            val started = tone.startTone(ToneGenerator.TONE_PROP_BEEP, 300)
            if (started) {
                activeToneGenerator = tone
                true
            } else {
                try {
                    tone.release()
                } catch (_: Throwable) {
                }
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ToneGenerator 播放失败", t)
            false
        }
    }

    /**
     * Android 12+ 检查当前设备是否允许振动。
     * 公开 SDK 只暴露 hasVibrator()，部分 ROM 额外提供 canVibrate()，
     * 这里优先通过反射检查 canVibrate()，不存在时回退到 hasVibrator()。
     */
    private fun canVibrate(vibrator: Vibrator): Boolean {
        if (!vibrator.hasVibrator()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val method = Vibrator::class.java.getMethod("canVibrate")
                val result = method.invoke(vibrator) as? Boolean
                if (result != null) return result
            } catch (_: Throwable) {
                // 公开 SDK 无 canVibrate()，以 hasVibrator() 的结果为准
            }
        }
        return true
    }

    private fun getVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    fun executeTts(body: JSONObject): ExecResult {
        val text = body.optString("text", "")
        if (text.isBlank()) {
            return ExecResult(400, error = "empty_text")
        }
        val rate = body.optDouble("rate", 1.0)
        if (rate.isNaN() || rate.isInfinite() || rate <= 0.0 || rate > 4.0) {
            return ExecResult(400, error = "invalid_rate")
        }
        val pitch = body.optDouble("pitch", 1.0)
        if (pitch.isNaN() || pitch.isInfinite() || pitch <= 0.0 || pitch > 4.0) {
            return ExecResult(400, error = "invalid_pitch")
        }
        val volume = body.optDouble("volume", 1.0)
        if (volume.isNaN() || volume.isInfinite() || volume < 0.0 || volume > 1.0) {
            return ExecResult(400, error = "invalid_volume")
        }

        val engine = ensureTts() ?: return ExecResult(503, error = "tts_unavailable")
        return try {
            engine.setSpeechRate(rate.toFloat())
            engine.setPitch(pitch.toFloat())
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.toFloat())
            }
            val result = engine.speak(
                text,
                TextToSpeech.QUEUE_FLUSH,
                params,
                "bridge-" + System.nanoTime()
            )
            if (result == TextToSpeech.SUCCESS) {
                ExecResult(200, JSONObject().put("spoken", true))
            } else {
                ExecResult(503, error = "tts_unavailable")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "TTS 朗读失败", t)
            ExecResult(503, error = "tts_unavailable")
        }
    }

    private fun ensureTts(): TextToSpeech? {
        if (ttsReady) {
            tts?.let { return it }
        }
        if (ttsFailed) return null

        val latch: CountDownLatch
        synchronized(ttsLock) {
            if (ttsReady) {
                tts?.let { return it }
            }
            if (ttsFailed) return null

            var currentLatch = ttsLatch
            if (currentLatch == null) {
                val newLatch = CountDownLatch(1)
                ttsLatch = newLatch
                try {
                    val engine = TextToSpeech(appContext) { status ->
                        if (status == TextToSpeech.SUCCESS) {
                            ttsReady = true
                        } else {
                            ttsFailed = true
                            try {
                                tts?.shutdown()
                            } catch (_: Throwable) {
                            }
                            tts = null
                        }
                        newLatch.countDown()
                    }
                    tts = engine
                } catch (t: Throwable) {
                    Log.w(TAG, "初始化 TTS 失败", t)
                    ttsFailed = true
                    newLatch.countDown()
                }
                currentLatch = newLatch
            }
            latch = currentLatch
        }

        val completed = try {
            latch.await(5L, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed || ttsFailed || !ttsReady) {
            Log.w(TAG, "TTS 不可用：completed=$completed failed=$ttsFailed ready=$ttsReady")
            return null
        }
        return tts
    }

    fun executeClipboard(body: JSONObject): ExecResult {
        val text = body.optString("text", "")
        if (text.isEmpty()) {
            return ExecResult(400, error = "empty_text")
        }

        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard != null && canWriteClipboardDirectly()) {
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("ShizukuBridge", text))
                return ExecResult(200, JSONObject().put("written", true))
            } catch (t: Throwable) {
                Log.w(TAG, "直接写入剪贴板失败，降级为通知", t)
            }
        }

        // Android 13+ 无前台焦点或写入失败时，降级为带 BigTextStyle 的通知
        val notified = notificationHelper.showClipboardFallback(text)
        return ExecResult(
            200,
            JSONObject()
                .put("degraded", "notification")
                .put("notified", notified)
        )
    }

    private fun canWriteClipboardDirectly(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true
        }
        // Android 13+ 只有 App 在前台（拥有焦点）时才能写剪贴板
        return isAppInForeground()
    }

    private fun isAppInForeground(): Boolean {
        return try {
            val activityManager =
                appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val processInfo = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(processInfo)
            processInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (t: Throwable) {
            Log.w(TAG, "检测前台状态失败", t)
            false
        }
    }

    fun executeShizukuExec(body: JSONObject): ExecResult {
        val command = body.optString("cmd", "")
        val validation = SecurityGuard.validateCommand(command)
        if (!validation.allowed) {
            return ExecResult(
                validation.httpStatus,
                error = validation.error ?: "invalid_command"
            )
        }

        return when (val result = shizukuHelper.runShell(command)) {
            is ShellResult.Success -> ExecResult(
                200,
                JSONObject()
                    .put("stdout", result.stdout)
                    .put("stderr", result.stderr)
                    .put("exitCode", result.exitCode)
            )
            is ShellResult.Failure -> ExecResult(result.httpStatus, error = result.error)
        }
    }

    /** 释放 TTS 实例，可按需在之后重新懒加载。 */
    fun releaseTts() {
        val engine: TextToSpeech?
        synchronized(ttsLock) {
            engine = tts
            tts = null
            ttsReady = false
            ttsFailed = false
            ttsLatch = null
        }
        if (engine != null) {
            try {
                engine.stop()
                engine.shutdown()
            } catch (t: Throwable) {
                Log.w(TAG, "释放 TTS 失败", t)
            }
        }
    }

    fun release() {
        releaseTts()
        try {
            activeRingtone?.stop()
        } catch (_: Throwable) {
        }
        activeRingtone = null
        try {
            activeToneGenerator?.release()
        } catch (_: Throwable) {
        }
        activeToneGenerator = null
    }

    companion object {
        private const val TAG = "ShizukuBridge"
    }
}
