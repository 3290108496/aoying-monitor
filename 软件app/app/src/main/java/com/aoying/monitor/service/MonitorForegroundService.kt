package com.aoying.monitor.service

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.license.LicenseManager
import com.aoying.monitor.network.BinanceCopyTradeEngine
import com.aoying.monitor.network.BinancePriceWsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

class MonitorForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var repo: AppRepository
    private lateinit var priceWsClient: BinancePriceWsClient
    private lateinit var copyTradeEngine: BinanceCopyTradeEngine
    private var traderLoopJob: Job? = null
    private var notifRefreshJob: Job? = null
    private var licenseGuardJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var volumeReceiverRegistered = false

    private val volumeKeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
                if (repo.settings.value.volumeKeyStopsVibration && VibrationHelper.state.value.active) {
                    VibrationHelper.cancel(context)
                    AlertNotifier.cancelTraderRepeatReminders()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        repo = AppRepository.getInstance(this)
        priceWsClient = BinancePriceWsClient(this, repo, serviceScope)
        copyTradeEngine = BinanceCopyTradeEngine(this, repo, serviceScope)

        runCatching {
            val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            ContextCompat.registerReceiver(this, volumeKeyReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            volumeReceiverRegistered = true
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AoyingMonitor::KeepAliveWakeLock").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllAndFinish()
                return START_NOT_STICKY
            }
            ACTION_POLL_TRADERS_NOW -> {
                ensureForeground()
                serviceScope.launch {
                    val st = LicenseManager.verifyOnline(this@MonitorForegroundService, isBackgroundRecheck = true)
                    if (st is LicenseManager.LicenseState.Valid) {
                        copyTradeEngine.pollAllEnabledOnce()
                    } else {
                        handleUnauthorizedStop(st)
                    }
                }
                return START_STICKY
            }
            else -> {
                ensureForeground()
                serviceScope.launch {
                    val st = LicenseManager.verifyOnline(this@MonitorForegroundService, isBackgroundRecheck = false)
                    if (st is LicenseManager.LicenseState.Valid) {
                        startEngines()
                        startLicenseGuardLoop()
                    } else {
                        handleUnauthorizedStop(st)
                    }
                }
                return START_STICKY
            }
        }
    }

    private fun ensureForeground() {
        val notification = AlertNotifier.buildForegroundNotification(this, buildStatusSummary())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FG_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FG_NOTIF_ID, notification)
        }
        repo.updateRuntimeStatus { it.copy(serviceRunning = true) }
    }

    private fun startEngines() {
        priceWsClient.start()

        if (traderLoopJob == null || traderLoopJob?.isActive != true) {
            traderLoopJob = serviceScope.launch {
                var nextPollAtMs = 0L
                while (isActive) {
                    val settings = repo.settings.value
                    val baseMs = settings.pollIntervalSec.coerceIn(5, 300) * 1000L
                    val now = System.currentTimeMillis()
                    if (settings.monitoringEnabled && settings.traderMonitorEnabled) {
                        if (nextPollAtMs == 0L || now >= nextPollAtMs) {
                            copyTradeEngine.pollNextTrader()
                            // ±15% random jitter prevents robotic cadence detection
                            val jitterFactor = Random.nextDouble(0.85, 1.15)
                            nextPollAtMs = System.currentTimeMillis() + (baseMs * jitterFactor).toLong()
                        } else if (nextPollAtMs - now > (baseMs * 1.25).toLong()) {
                            // If user shortened pollIntervalSec, apply promptly
                            nextPollAtMs = now + baseMs
                        }
                    }
                    delay(1000L)
                }
            }
        }

        if (notifRefreshJob == null || notifRefreshJob?.isActive != true) {
            notifRefreshJob = serviceScope.launch {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                while (isActive) {
                    delay(8000L)
                    val notif = AlertNotifier.buildForegroundNotification(
                        this@MonitorForegroundService,
                        buildStatusSummary()
                    )
                    nm.notify(FG_NOTIF_ID, notif)
                }
            }
        }
    }

    private fun buildStatusSummary(): String {
        val st = repo.runtimeStatus.value
        val activeAlerts = repo.alerts.value.count { it.enabled }
        val activeTraders = repo.traders.value.count { it.enabled }
        val feed = st.priceFeedSource.ifBlank { if (st.wsConnected) "行情正常" else "连接中" }
        return "$feed · 监控 ${activeAlerts} 点位 / ${activeTraders} 博主"
    }

    private fun startLicenseGuardLoop() {
        if (licenseGuardJob != null && licenseGuardJob?.isActive == true) return
        licenseGuardJob = serviceScope.launch {
            while (isActive) {
                delay(15 * 60_000L)
                val st = LicenseManager.verifyOnline(this@MonitorForegroundService, isBackgroundRecheck = true)
                if (st !is LicenseManager.LicenseState.Valid) {
                    handleUnauthorizedStop(st)
                    break
                }
            }
        }
    }

    private fun handleUnauthorizedStop(st: LicenseManager.LicenseState) {
        if (st is LicenseManager.LicenseState.Expired) {
            AlertNotifier.dispatchAlert(
                context = this,
                type = "error",
                symbol = "BTCUSDT",
                title = "🔐 干洗狗庄使用期限已到",
                body = "授权已于 ${LicenseManager.formatDateTime(st.expireAtSec)} 到期，后台盯盘与跟单服务已自动暂停。续费后自动恢复。",
                cgMode = "traders",
                saveToMessageCenter = false
            )
        }
        stopAllAndFinish()
    }

    private fun stopAllAndFinish() {
        licenseGuardJob?.cancel()
        traderLoopJob?.cancel()
        notifRefreshJob?.cancel()
        priceWsClient.stop()
        copyTradeEngine.cancelPendingBursts()
        repo.updateRuntimeStatus { it.copy(serviceRunning = false, wsConnected = false) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (volumeReceiverRegistered) {
            runCatching { unregisterReceiver(volumeKeyReceiver) }
            volumeReceiverRegistered = false
        }
        traderLoopJob?.cancel()
        notifRefreshJob?.cancel()
        priceWsClient.stop()
        copyTradeEngine.cancelPendingBursts()
        serviceScope.cancel()
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        repo.updateRuntimeStatus { it.copy(serviceRunning = false, wsConnected = false) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val FG_NOTIF_ID = 1001
        const val ACTION_START = "com.aoying.monitor.ACTION_START"
        const val ACTION_STOP = "com.aoying.monitor.ACTION_STOP"
        const val ACTION_POLL_TRADERS_NOW = "com.aoying.monitor.ACTION_POLL_TRADERS_NOW"

        fun start(context: Context) {
            val intent = Intent(context, MonitorForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, MonitorForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun pollTradersNow(context: Context) {
            val intent = Intent(context, MonitorForegroundService::class.java).apply {
                action = ACTION_POLL_TRADERS_NOW
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
