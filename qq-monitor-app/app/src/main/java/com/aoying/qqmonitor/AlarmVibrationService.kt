package com.aoying.qqmonitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.VolumeProviderCompat
import java.util.concurrent.CopyOnWriteArrayList

data class AlarmSnapshot(
    val active: Boolean = false,
    val title: String = "",
    val message: String = "",
    val remainingSeconds: Int = 0
)

object AlarmStateBus {
    @Volatile
    var current: AlarmSnapshot = AlarmSnapshot()
        private set

    private val listeners = CopyOnWriteArrayList<(AlarmSnapshot) -> Unit>()

    fun update(snapshot: AlarmSnapshot) {
        current = snapshot
        listeners.forEach { it.invoke(snapshot) }
    }

    fun addListener(listener: (AlarmSnapshot) -> Unit) {
        listeners.add(listener)
        listener.invoke(current)
    }

    fun removeListener(listener: (AlarmSnapshot) -> Unit) {
        listeners.remove(listener)
    }
}

class AlarmVibrationService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var vibrator: Vibrator? = null
    private var mediaSession: MediaSessionCompat? = null
    private var silentTrack: AudioTrack? = null
    private var volumeReceiverRegistered = false

    private var alarmStartElapsedMs: Long = 0L
    private var remainingSeconds: Int = 0
    private var currentTitle: String = ""
    private var currentMessage: String = ""

    private val volumeKeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_VOLUME_CHANGED) {
                if (SystemClock.elapsedRealtime() - alarmStartElapsedMs > VOLUME_GUARD_MS) {
                    stopAlarm("按音量键取消")
                }
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            if (remainingSeconds <= 0) {
                stopAlarm("震动计时结束")
                return
            }

            AlarmStateBus.update(
                AlarmSnapshot(
                    active = true,
                    title = currentTitle,
                    message = currentMessage,
                    remainingSeconds = remainingSeconds
                )
            )

            // 每 15 秒续打一次震动波形，防止部分国产 ROM 自动截断长震动
            if (remainingSeconds % 15 == 0) {
                startVibrationWaveform()
            }

            remainingSeconds -= 1
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val reason = intent.getStringExtra(EXTRA_STOP_REASON) ?: "手动取消"
                stopAlarm(reason)
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "QQ 目标消息提醒" }
                val message = intent?.getStringExtra(EXTRA_MESSAGE).orEmpty().ifBlank { "检测到目标人发言" }
                val duration = intent?.getIntExtra(EXTRA_DURATION_SECONDS, 120) ?: 120
                val showLockUi = intent?.getBooleanExtra(EXTRA_SHOW_LOCK_UI, true) ?: true
                startAlarm(title, message, duration.coerceIn(5, 600), showLockUi)
            }
        }
        return START_NOT_STICKY
    }

    private fun startAlarm(title: String, message: String, durationSeconds: Int, showLockUi: Boolean) {
        handler.removeCallbacks(tickRunnable)
        isRunning = true
        alarmStartElapsedMs = SystemClock.elapsedRealtime()
        currentTitle = title
        currentMessage = message
        remainingSeconds = durationSeconds

        ensureNotificationChannel()
        val notification = buildAlarmNotification(title, message, showLockUi)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireWakeLock(durationSeconds)
        startVibrationWaveform()
        setupVolumeKeyInterception()

        if (showLockUi) {
            val activityIntent = Intent(this, AlarmActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            runCatching { startActivity(activityIntent) }
        }

        handler.post(tickRunnable)
    }

    private fun stopAlarm(reason: String) {
        if (!isRunning && wakeLock == null && vibrator == null) {
            stopSelf()
            return
        }
        isRunning = false
        handler.removeCallbacks(tickRunnable)

        runCatching { vibrator?.cancel() }
        vibrator = null

        teardownVolumeKeyInterception()
        releaseWakeLock()

        AlarmStateBus.update(AlarmSnapshot(active = false))
        NotificationLogStore.add("已停止", currentTitle.ifBlank { "强震提醒" }, reason)

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock(durationSeconds: Int) {
        releaseWakeLock()
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QQMonitor::AlarmWakeLock").apply {
            setReferenceCounted(false)
            acquire((durationSeconds + 10) * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        }
        wakeLock = null
    }

    @Suppress("DEPRECATION")
    private fun startVibrationWaveform() {
        val vib = vibrator ?: run {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } ?: return
        vibrator = vib

        if (!vib.hasVibrator()) return

        // 850ms 强震 + 150ms 停顿，循环执行，体感最醒脑
        val timings = longArrayOf(0L, 850L, 150L)
        val amplitudes = intArrayOf(0, 255, 0)
        val effect = if (vib.hasAmplitudeControl()) {
            VibrationEffect.createWaveform(timings, amplitudes, 0)
        } else {
            VibrationEffect.createWaveform(timings, 0)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
            vib.vibrate(effect, attrs)
        } else {
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            vib.vibrate(effect, audioAttrs)
        }
    }

    private fun setupVolumeKeyInterception() {
        // 1. 广播拦截（亮屏 / 锁屏 / 后台任意界面按音量键）
        if (!volumeReceiverRegistered) {
            val filter = IntentFilter(ACTION_VOLUME_CHANGED)
            ContextCompat.registerReceiver(
                this,
                volumeKeyReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            volumeReceiverRegistered = true
        }

        // 2. MediaSession + VolumeProvider + 静音 AudioTrack（彻底息屏黑屏盲按音量键也能捕获）
        teardownMediaSession()
        runCatching {
            val sampleRate = 8000
            val frameCount = sampleRate / 4 // 0.25 秒静音循环
            val silentPcm = ShortArray(frameCount)
            val bufferSize = silentPcm.size * 2

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.write(silentPcm, 0, silentPcm.size)
            track.setLoopPoints(0, frameCount, -1)
            track.play()
            silentTrack = track

            val session = MediaSessionCompat(this, "QQMonitorVolumeCatcher").apply {
                setPlaybackState(
                    PlaybackStateCompat.Builder()
                        .setState(PlaybackStateCompat.STATE_PLAYING, 0L, 1.0f)
                        .setActions(PlaybackStateCompat.ACTION_STOP or PlaybackStateCompat.ACTION_PAUSE)
                        .build()
                )
                setPlaybackToRemote(object : VolumeProviderCompat(VOLUME_CONTROL_RELATIVE, 100, 50) {
                    override fun onAdjustVolume(direction: Int) {
                        if (direction != 0 &&
                            SystemClock.elapsedRealtime() - alarmStartElapsedMs > VOLUME_GUARD_MS
                        ) {
                            handler.post { stopAlarm("息屏按音量键取消") }
                        }
                    }
                })
                isActive = true
            }
            mediaSession = session
        }
    }

    private fun teardownVolumeKeyInterception() {
        if (volumeReceiverRegistered) {
            runCatching { unregisterReceiver(volumeKeyReceiver) }
            volumeReceiverRegistered = false
        }
        teardownMediaSession()
    }

    private fun teardownMediaSession() {
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null

        runCatching {
            silentTrack?.stop()
            silentTrack?.release()
        }
        silentTrack = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "QQ 强震告警",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "监测到目标人发言时的强震提醒通道"
                enableVibration(false) // 震动由服务直接通过 USAGE_ALARM 控制
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildAlarmNotification(
        title: String,
        message: String,
        showLockUi: Boolean
    ): Notification {
        val stopIntent = Intent(this, AlarmVibrationService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_STOP_REASON, "点击通知停止")
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1001,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val fullScreenIntent = Intent(this, AlarmActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this,
            1002,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle("🔥 $title")
            .setContentText("$message（按任意音量键停止震动）")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenPendingIntent)
            .addAction(0, "立即停止震动", stopPendingIntent)

        if (showLockUi) {
            builder.setFullScreenIntent(fullScreenPendingIntent, true)
        }
        return builder.build()
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(tickRunnable)
        runCatching { vibrator?.cancel() }
        teardownVolumeKeyInterception()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.aoying.qqmonitor.ACTION_START_ALARM"
        const val ACTION_STOP = "com.aoying.qqmonitor.ACTION_STOP_ALARM"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MESSAGE = "extra_message"
        const val EXTRA_DURATION_SECONDS = "extra_duration_seconds"
        const val EXTRA_SHOW_LOCK_UI = "extra_show_lock_ui"
        const val EXTRA_STOP_REASON = "extra_stop_reason"

        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val CHANNEL_ID = "qq_monitor_alarm_channel"
        private const val NOTIFICATION_ID = 2026
        private const val VOLUME_GUARD_MS = 350L

        @Volatile
        var isRunning: Boolean = false

        fun stopFromAnywhere(context: Context, reason: String) {
            val intent = Intent(context, AlarmVibrationService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_STOP_REASON, reason)
            }
            context.startService(intent)
        }
    }
}
