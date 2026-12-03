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
import com.aoying.monitor.model.NotifyMode
import com.aoying.monitor.ui.MainActivity
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

object AlertNotifier {

    const val CHANNEL_FOREGROUND = "aoying_fg_monitor"
    // v2 channels disable system default vibration so VibrationHelper controls exact distinct rhythms
    // and "仅通知消息" mode stays 100% vibration-free.
    const val CHANNEL_ALERT_SOUND = "aoying_alert_sound_v2"
    const val CHANNEL_ALERT_SILENT = "aoying_alert_silent_v2"

    const val EXTRA_OPEN_SYMBOL = "extra_open_symbol"
    const val EXTRA_CG_MODE = "extra_cg_mode"
    const val EXTRA_STOP_VIBRATION = "extra_stop_vibration"

    private val notifyIdCounter = AtomicInteger(2000)
    private val activeAlertNotifIds = CopyOnWriteArraySet<Int>()

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val fgChannel = NotificationChannel(
            CHANNEL_FOREGROUND,
            "后台盯盘保活服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持行情盯盘与熬鹰跟单监测在息屏下稳定运行"
            setShowBadge(false)
        }

        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val soundChannel = NotificationChannel(
            CHANNEL_ALERT_SOUND,
            "点位与跟单提醒（有提示音）",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "币子点位与博主跟单提醒（震动由软件按博主/币子节奏精准控制）"
            enableVibration(false)
            setSound(alarmSound, audioAttrs)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableLights(true)
        }

        val silentChannel = NotificationChannel(
            CHANNEL_ALERT_SILENT,
            "点位与跟单提醒（无提示音）",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "静音但保留锁屏横幅弹窗（震动由软件独立开关控制）"
            enableVibration(false)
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

    fun clearAlertNotifications(context: Context) {
        val nm = NotificationManagerCompat.from(context)
        for (id in activeAlertNotifIds) {
            runCatching { nm.cancel(id) }
        }
        activeAlertNotifIds.clear()
        VibrationHelper.cancel(context)
    }

    @SuppressLint("MissingPermission")
    fun dispatchAlert(
        context: Context,
        type: String,
        symbol: String,
        title: String,
        body: String,
        cgMode: String = "tv",
        saveToMessageCenter: Boolean = true,
        forceVibrate: Boolean? = null
    ) {
        ensureChannels(context)
        val repo = AppRepository.getInstance(context)
        val settings = repo.settings.value

        val isTraderCategory = (type == "trader" || type == "error")
        val mode = if (isTraderCategory) settings.traderNotifyMode else settings.coinNotifyMode
        val shouldVibrate = forceVibrate ?: (mode == NotifyMode.NOTIFY_AND_VIBRATE)

        val vibLabel = when {
            !shouldVibrate -> "仅通知消息（未震动）"
            isTraderCategory -> "博主震动（连震2次×3组）"
            else -> "币子震动（均匀震动3次）"
        }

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
                    cgMode = cgMode,
                    vibrated = shouldVibrate,
                    vibrateLabel = vibLabel
                )
            )
        }

        if (shouldVibrate) {
            if (isTraderCategory) {
                VibrationHelper.vibrateTraderDoubleX3(context)
            } else {
                VibrationHelper.vibrateCoinEvenX3(context)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val notifId = notifyIdCounter.incrementAndGet()
        activeAlertNotifIds.add(notifId)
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

        val builder = NotificationCompat.Builder(context, channelId)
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

        if (shouldVibrate) {
            builder.addAction(0, "停止震动", stopVibPending)
        }

        runCatching {
            NotificationManagerCompat.from(context).notify(notifId, builder.build())
        }
    }
}
