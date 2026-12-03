package com.aoying.monitor.service

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.aoying.monitor.model.VibrationMode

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

    fun vibrate(context: Context, mode: VibrationMode) {
        val vibrator = getVibrator(context) ?: return
        if (!vibrator.hasVibrator()) return

        val (timings, amplitudes, repeatIdx) = when (mode) {
            VibrationMode.SHORT_3 -> Triple(
                longArrayOf(0, 260, 140, 260, 140, 260),
                intArrayOf(0, 220, 0, 220, 0, 220),
                -1
            )
            VibrationMode.PULSE_5 -> Triple(
                longArrayOf(0, 480, 180, 480, 180, 480, 180, 480, 180, 650),
                intArrayOf(0, 255, 0, 255, 0, 255, 0, 255, 0, 255),
                -1
            )
            VibrationMode.ALARM_LONG -> Triple(
                longArrayOf(0, 600, 220, 600, 220, 600, 300),
                intArrayOf(0, 255, 0, 255, 0, 255, 0),
                0 // loop until user taps "停止震动"
            )
        }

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
            // Fallback without attributes on OEM quirks
            runCatching { vibrator.vibrate(effect) }
        }
    }

    fun cancel(context: Context) {
        runCatching { getVibrator(context)?.cancel() }
    }
}
