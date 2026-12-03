package com.aoying.monitor.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.aoying.monitor.R
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.model.LocalMessage
import com.aoying.monitor.ui.MainActivity
import java.util.concurrent.atomic.AtomicInteger

object AlertNotifier {

    const val CHANNEL_FOREGROUND = "aoying_fg_monitor"
    const val CHANNEL_ALERT_SOUND = "aoying_alert_sound_v1"
    const val CHANNEL_ALERT_SILENT = "aoying_alert_silent_v1"

    const val EXTRA_OPEN_SYMBOL = "extra_open_symbol"
    const val EXTRA_CG_MODE = "extra_cg_mode"
    const val EXTRA_STOP_VIBRATION = "extra_stop_vibration"

    private val notifyIdCounter = AtomicInteger(2000)

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val fgChannel = NotificationChannel(
            CHANNEL_FOREGROUND,
            "后台盯盘保活服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持币安行情 WebSocket 与熬鹰跟单监测在息屏下稳定运行"
            setShowBadge(false)
        }

        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val soundChannel = NotificationChannel(
            CHANNEL_ALERT_SOUND,
            "点位与异动强提醒（震动+声音）",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "币种触达点位、插针异动、熬鹰开平单时的最高优先级弹窗提醒"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 450, 180, 450, 180, 500)
            setSound(alarmSound, audioAttrs)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableLights(true)
        }

        val silentChannel = NotificationChannel(
            CHANNEL_ALERT_SILENT,
            "点位与异动强提醒（仅强震动）",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "静音但保留锁屏弹窗与强震动提醒"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 450, 180, 450, 180, 500)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableLights(true)
        }

        nm.createNotificationChannel(fgChannel)
        nm.createNotificationChannel(soundChannel)
        nm.createNotificationChannel(silentChannel)
    }

    fun buildForegroundNotification(context: Context, statusText: String): Notification {
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            context,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(context, CHANNEL_FOREGROUND)
            .setSmallIcon(R.drawable.ic_notify_radar)
            .setContentTitle("熬鹰盯盘运行中")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .build()
    }

    @SuppressLint("MissingPermission")
    fun dispatchAlert(
        context: Context,
        type: String,
        symbol: String,
        title: String,
        body: String,
        cgMode: String = "tv",
        saveToMessageCenter: Boolean = true
    ) {
        ensureChannels(context)
        val repo = AppRepository.getInstance(context)
        val settings = repo.settings.value

        if (saveToMessageCenter) {
            repo.addLocalMessage(
                LocalMessage(
                    id = System.currentTimeMillis() + notifyIdCounter.incrementAndGet(),
                    type = type,
                    symbol = symbol,
                    title = title,
                    body = body,
                    timestamp = System.currentTimeMillis(),
                    unread = true,
                    cgMode = cgMode
                )
            )
        }

        // Trigger strong custom waveform vibration directly
        VibrationHelper.vibrate(context, settings.vibrationMode)

        // Check Android 13+ notification permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val notifId = notifyIdCounter.incrementAndGet()
        val channelId = if (settings.soundEnabled) CHANNEL_ALERT_SOUND else CHANNEL_ALERT_SILENT

        val openChartIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_SYMBOL, symbol)
            putExtra(EXTRA_CG_MODE, cgMode)
            putExtra(EXTRA_STOP_VIBRATION, true)
        }
        val openChartPending = PendingIntent.getActivity(
            context,
            notifId,
            openChartIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopVibIntent = Intent(context, StopVibrationReceiver::class.java).apply {
            putExtra("notif_id", notifId)
        }
        val stopVibPending = PendingIntent.getBroadcast(
            context,
            notifId + 10000,
            stopVibIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val primaryActionLabel = if (type == "error" || cgMode == "traders") {
            "去熬鹰页排查"
        } else {
            "直达 CoinGlass 看盘"
        }

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notify_radar)
            .setContentTitle(title)
            .setContentText(body.replace("\n", " | "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(openChartPending)
            .addAction(0, primaryActionLabel, openChartPending)
            .addAction(0, "停止震动", stopVibPending)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, notification)
        }
    }
}
