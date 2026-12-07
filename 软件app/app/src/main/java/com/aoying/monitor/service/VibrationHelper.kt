package com.aoying.monitor.service

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class VibrationState(
    val active: Boolean = false,
    val label: String = "",
    val remainingSec: Int = 0
)

object VibrationHelper {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var timerJob: Job? = null

    private val _state = MutableStateFlow(VibrationState())
    val state: StateFlow<VibrationState> = _state.asStateFlow()

    private fun getVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    /**
     * 博主盯盘专属震动：以一定频率连续两次震动，连着三次（嗒嗒 - 停 - 嗒嗒 - 停 - 嗒嗒）
     * @param loop2Min true 时按该节奏连续循环震动 2 分钟（120秒）
     */
    fun vibrateTraderDoubleX3(context: Context, loop2Min: Boolean = false, customLabel: String? = null) {
        val timings = if (loop2Min) {
            longArrayOf(
                0,
                200, 110, 200, 480,
                200, 110, 200, 480,
                200, 110, 200, 950
            )
        } else {
            longArrayOf(
                0,
                200, 110, 200, 480,
                200, 110, 200, 480,
                200, 110, 200
            )
        }
        val amplitudes = if (loop2Min) {
            intArrayOf(
                0,
                255, 0, 255, 0,
                255, 0, 255, 0,
                255, 0, 255, 0
            )
        } else {
            intArrayOf(
                0,
                255, 0, 255, 0,
                255, 0, 255, 0,
                255, 0, 255
            )
        }
        val label = customLabel?.takeIf { it.isNotBlank() }
            ?: if (loop2Min) "博主跟单 · 连震2分钟" else "博主跟单 · 连震2次×3组"
        val durationSec = if (loop2Min) 120 else 3
        playWaveform(context, timings, amplitudes, if (loop2Min) 0 else -1, label, durationSec)
    }

    /**
     * 币子盯盘专属震动：以一定频率均匀震动 3 次（嗒 —— 停 —— 嗒 —— 停 —— 嗒）
     * @param loop2Min true 时按该节奏连续循环震动 2 分钟（120秒）
     */
    fun vibrateCoinEvenX3(context: Context, loop2Min: Boolean = false, customLabel: String? = null) {
        val timings = if (loop2Min) {
            longArrayOf(
                0,
                420, 340,
                420, 340,
                420, 900
            )
        } else {
            longArrayOf(
                0,
                420, 340,
                420, 340,
                420
            )
        }
        val amplitudes = if (loop2Min) {
            intArrayOf(
                0,
                255, 0,
                255, 0,
                255, 0
            )
        } else {
            intArrayOf(
                0,
                255, 0,
                255, 0,
                255
            )
        }
        val label = customLabel?.takeIf { it.isNotBlank() }
            ?: if (loop2Min) "币子盯盘 · 连震2分钟" else "币子盯盘 · 均匀震动3次"
        val durationSec = if (loop2Min) 120 else 3
        playWaveform(context, timings, amplitudes, if (loop2Min) 0 else -1, label, durationSec)
    }

    /**
     * 无法监视博主跟单报错专用单次短震（绝不连震 2 分钟）
     */
    fun vibrateErrorOnce(context: Context, customLabel: String? = null) {
        val timings = longArrayOf(0, 280, 140, 280)
        val amplitudes = intArrayOf(0, 230, 0, 230)
        playWaveform(context, timings, amplitudes, -1, customLabel?.takeIf { it.isNotBlank() } ?: "跟单报错单次提醒", 2)
    }

    /**
     * 山寨涨幅异动专用：清晰震动 1 次
     */
    fun vibrateOnceSimple(context: Context, customLabel: String? = null) {
        val timings = longArrayOf(0, 420)
        val amplitudes = intArrayOf(0, 255)
        playWaveform(context, timings, amplitudes, -1, customLabel?.takeIf { it.isNotBlank() } ?: "涨幅异动 · 震动1次", 1)
    }

    /**
     * 山寨猎庄专用：清晰震动 2 次
     */
    fun vibrateTwiceSimple(context: Context, customLabel: String? = null) {
        val timings = longArrayOf(0, 320, 220, 320)
        val amplitudes = intArrayOf(0, 255, 0, 255)
        playWaveform(context, timings, amplitudes, -1, customLabel?.takeIf { it.isNotBlank() } ?: "山寨猎庄 · 震动2次", 2)
    }

    private fun playWaveform(
        context: Context,
        timings: LongArray,
        amplitudes: IntArray,
        repeatIdx: Int,
        label: String,
        durationSec: Int
    ) {
        val appCtx = context.applicationContext
        val vibrator = getVibrator(appCtx) ?: return
        if (!vibrator.hasVibrator()) return

        cancel(appCtx)

        val effect = if (vibrator.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(timings, amplitudes, repeatIdx)
        } else {
            VibrationEffect.createWaveform(timings, repeatIdx)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build()
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                val audioAttrs = AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, audioAttrs)
            }
        } catch (_: Throwable) {
            runCatching { vibrator.vibrate(effect) }
        }

        _state.value = VibrationState(active = true, label = label, remainingSec = durationSec)
        timerJob = scope.launch {
            var left = durationSec
            while (left > 0) {
                delay(1000L)
                left -= 1
                if (left > 0) {
                    _state.value = VibrationState(active = true, label = label, remainingSec = left)
                }
            }
            cancel(appCtx)
        }
    }

    fun cancel(context: Context) {
        timerJob?.cancel()
        timerJob = null
        runCatching { getVibrator(context.applicationContext)?.cancel() }
        _state.value = VibrationState(active = false, label = "", remainingSec = 0)
    }
}
