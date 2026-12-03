package com.aoying.monitor.service

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

object VibrationHelper {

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
     */
    fun vibrateTraderDoubleX3(context: Context) {
        val timings = longArrayOf(
            0,
            200, 110, 200, // 第1组：连震两次
            480,
            200, 110, 200, // 第2组：连震两次
            480,
            200, 110, 200  // 第3组：连震两次
        )
        val amplitudes = intArrayOf(
            0,
            255, 0, 255,
            0,
            255, 0, 255,
            0,
            255, 0, 255
        )
        playWaveform(context, timings, amplitudes, -1)
    }

    /**
     * 币子盯盘专属震动：以一定频率均匀震动 3 次（嗒 —— 停 —— 嗒 —— 停 —— 嗒）
     */
    fun vibrateCoinEvenX3(context: Context) {
        val timings = longArrayOf(
            0,
            420, 340,
            420, 340,
            420
        )
        val amplitudes = intArrayOf(
            0,
            255, 0,
            255, 0,
            255
        )
        playWaveform(context, timings, amplitudes, -1)
    }

    private fun playWaveform(
        context: Context,
        timings: LongArray,
        amplitudes: IntArray,
        repeatIdx: Int
    ) {
        val vibrator = getVibrator(context) ?: return
        if (!vibrator.hasVibrator()) return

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
    }

    fun cancel(context: Context) {
        runCatching { getVibrator(context)?.cancel() }
    }
}
