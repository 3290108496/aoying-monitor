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
import com.aoying.monitor.model.CoinNotifyMode
import com.aoying.monitor.model.ErrorNotifyMode
import com.aoying.monitor.model.LocalMessage
import com.aoying.monitor.model.TraderNotifyMode
import com.aoying.monitor.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

object AlertNotifier {

    const val CHANNEL_FOREGROUND = "aoying_fg_monitor"
    const val CHANNEL_ALERT_SOUND = "aoying_alert_sound_v3"
    const val CHANNEL_ALERT_SILENT = "aoying_alert_silent_v3"

    const val EXTRA_OPEN_SYMBOL = "extra_open_symbol"
    const val EXTRA_CG_MODE = "extra_cg_mode"
    const val EXTRA_STOP_VIBRATION = "extra_stop_vibration"

    private val notifyIdCounter = AtomicInteger(2000)
    private val activeAlertNotifIds = CopyOnWriteArraySet<Int>()
    private val repeatScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val traderRepeatJobs = ConcurrentHashMap<Long, Job>()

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
            "干洗狗庄提醒（有提示音）",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "币子点位与博主跟单提醒（震动由软件按博主/币子节奏精准控制）"
            enableVibration(false)
            setSound(alarmSound, audioAttrs)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableLights(true)
            setBypassDnd(true)
        }

        val silentChannel = NotificationChannel(
            CHANNEL_ALERT_SILENT,
            "干洗狗庄提醒（无提示音横幅）",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "无提示音但强弹锁屏横幅（震动由软件独立开关控制）"
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableLights(true)
            setBypassDnd(true)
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
            .setContentTitle("干洗狗庄运行中")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .build()
    }

    fun cancelTraderRepeatReminders(msgId: Long? = null) {
        if (msgId != null) {
            traderRepeatJobs.remove(msgId)?.cancel()
        } else {
            traderRepeatJobs.values.forEach { it.cancel() }
            traderRepeatJobs.clear()
        }
    }

    fun clearAlertNotifications(context: Context) {
        val nm = NotificationManagerCompat.from(context)
        for (id in activeAlertNotifIds) {
            runCatching { nm.cancel(id) }
        }
        activeAlertNotifIds.clear()
        cancelTraderRepeatReminders()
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
        forceSilent: Boolean = false
    ) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        val repo = AppRepository.getInstance(appCtx)
        val settings = repo.settings.value

        var shouldVibrate = false
        var vibLabel = "仅通知消息（未震动）"
        var scheduleTrader5MinRepeat = false

        when (type) {
            "alt_surge" -> {
                // 山寨涨幅异动：独立 2 选 1（通知+震动1次 / 仅通知）
                shouldVibrate = repo.altSurgeConfig.value.vibrateEnabled
                vibLabel = if (shouldVibrate) "涨幅异动 · 通知+震动1次" else "涨幅异动 · 仅通知（未震动）"
            }
            "alt_ignition" -> {
                // 主升点火：独立 2 选 1（通知+震动2次 / 仅通知）
                shouldVibrate = repo.altRadarConfig.value.ignitionVibrateEnabled
                vibLabel = if (shouldVibrate) "主升点火 · 通知+震动2次" else "主升点火 · 仅通知（未震动）"
            }
            "alt_steady" -> {
                // 推土机慢牛：独立 2 选 1（通知+震动2次 / 仅通知）
                shouldVibrate = repo.altRadarConfig.value.steadyClimbVibrateEnabled
                vibLabel = if (shouldVibrate) "推土机慢牛 · 通知+震动2次" else "推土机慢牛 · 仅通知（未震动）"
            }
            "alt_green" -> {
                // 连续阳线：独立 2 选 1（通知+震动2次 / 仅通知）
                shouldVibrate = repo.altRadarConfig.value.consecutiveGreenVibrateEnabled
                vibLabel = if (shouldVibrate) "连续阳线 · 通知+震动2次" else "连续阳线 · 仅通知（未震动）"
            }
            "alt_accum" -> {
                // 横盘吸筹：独立 2 选 1（通知+震动2次 / 仅通知）
                shouldVibrate = repo.altRadarConfig.value.sidewaysAccumVibrateEnabled
                vibLabel = if (shouldVibrate) "横盘吸筹 · 通知+震动2次" else "横盘吸筹 · 仅通知（未震动）"
            }
            "alt_pullback" -> {
                // 回踩接多：独立 2 选 1（通知+震动2次 / 仅通知）
                shouldVibrate = repo.altRadarConfig.value.pullbackVibrateEnabled
                vibLabel = if (shouldVibrate) "回踩接多 · 通知+震动2次" else "回踩接多 · 仅通知（未震动）"
            }
            "alt_radar" -> {
                // 兼容旧类型
                shouldVibrate = repo.altRadarConfig.value.vibrateEnabled
                vibLabel = if (shouldVibrate) "山寨猎庄 · 通知+震动2次" else "山寨猎庄 · 仅通知（未震动）"
            }
            "error" -> {
                // 无法监视博主跟单报错：独立 2 选 1（通知+震动 / 仅通知），绝不连震 2 分钟
                shouldVibrate = settings.errorAlertMode == ErrorNotifyMode.NOTIFY_AND_VIBRATE
                vibLabel = if (shouldVibrate) "跟单报错 · 通知+单次震动" else "跟单报错 · 仅通知（未震动）"
            }
            "trader" -> {
                // 博主开单跟单：独立 4 选 1
                when (settings.traderAlertMode) {
                    TraderNotifyMode.NOTIFY_ONLY -> {
                        shouldVibrate = false
                        vibLabel = "博主跟单 · 仅通知（未震动）"
                    }
                    TraderNotifyMode.VIBRATE_ONCE -> {
                        shouldVibrate = true
                        vibLabel = "博主跟单 · 单次震动（连2×3）"
                    }
                    TraderNotifyMode.VIBRATE_2MIN -> {
                        shouldVibrate = true
                        vibLabel = "博主跟单 · 连续震动 2 分钟"
                    }
                    TraderNotifyMode.REPEAT_5MIN -> {
                        shouldVibrate = true
                        scheduleTrader5MinRepeat = true
                        vibLabel = "博主跟单 · 每5分未读复提醒"
                    }
                }
            }
            else -> {
                // 币子盯盘（price / spike）：独立 3 选 1
                when (settings.coinAlertMode) {
                    CoinNotifyMode.NOTIFY_ONLY -> {
                        shouldVibrate = false
                        vibLabel = "币子盯盘 · 仅通知（未震动）"
                    }
                    CoinNotifyMode.VIBRATE_ONCE -> {
                        shouldVibrate = true
                        vibLabel = "币子盯盘 · 单次均匀震动3次"
                    }
                    CoinNotifyMode.VIBRATE_2MIN -> {
                        shouldVibrate = true
                        vibLabel = "币子盯盘 · 连续震动 2 分钟"
                    }
                }
            }
        }

        if (forceSilent) {
            shouldVibrate = false
            vibLabel = "👀 A级观察 · 静默出卡（未震动）"
        }

        val msgId = System.currentTimeMillis() + notifyIdCounter.incrementAndGet()
        if (saveToMessageCenter) {
            repo.addLocalMessage(
                LocalMessage(
                    id = msgId,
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
            when (type) {
                "alt_surge" -> VibrationHelper.vibrateOnceSimple(appCtx, customLabel = title)
                "alt_ignition", "alt_steady", "alt_green", "alt_accum", "alt_pullback", "alt_radar" -> VibrationHelper.vibrateTwiceSimple(appCtx, customLabel = title)
                "error" -> VibrationHelper.vibrateErrorOnce(appCtx, customLabel = title)
                "trader" -> VibrationHelper.vibrateTraderDoubleX3(
                    appCtx,
                    loop2Min = settings.traderAlertMode == TraderNotifyMode.VIBRATE_2MIN,
                    customLabel = title
                )
                else -> VibrationHelper.vibrateCoinEvenX3(
                    appCtx,
                    loop2Min = settings.coinAlertMode == CoinNotifyMode.VIBRATE_2MIN,
                    customLabel = title
                )
            }
        }

        postSystemNotification(appCtx, type, symbol, title, body, cgMode, shouldVibrate, settings.soundEnabled && !forceSilent)

        // 博主跟单「每 5 分钟复提醒」：若该条消息一直未读，每隔 5 分钟按博主节奏复震提醒一次（最多 12 次防彻夜耗电）
        if (scheduleTrader5MinRepeat && saveToMessageCenter) {
            traderRepeatJobs[msgId]?.cancel()
            traderRepeatJobs[msgId] = repeatScope.launch {
                for (round in 2..12) {
                    delay(5 * 60_000L)
                    val stillUnread = repo.messages.value.any { it.id == msgId && it.unread }
                    val stillRepeatMode = repo.settings.value.traderAlertMode == TraderNotifyMode.REPEAT_5MIN
                    if (!stillUnread || !stillRepeatMode) break

                    VibrationHelper.vibrateTraderDoubleX3(appCtx, loop2Min = false)
                    postSystemNotification(
                        appCtx,
                        type = "trader",
                        symbol = symbol,
                        title = "🔔 未读复提醒(第${round}次) | $title",
                        body = "$body\n（点击已读或停止震动即可关闭每5分提醒）",
                        cgMode = cgMode,
                        shouldVibrate = true,
                        soundEnabled = repo.settings.value.soundEnabled
                    )
                }
                traderRepeatJobs.remove(msgId)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun postSystemNotification(
        context: Context,
        type: String,
        symbol: String,
        title: String,
        body: String,
        cgMode: String,
        shouldVibrate: Boolean,
        soundEnabled: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val notifId = notifyIdCounter.incrementAndGet()
        activeAlertNotifIds.add(notifId)
        val channelId = if (soundEnabled) CHANNEL_ALERT_SOUND else CHANNEL_ALERT_SILENT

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
            "直达 Legend 看盘"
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
