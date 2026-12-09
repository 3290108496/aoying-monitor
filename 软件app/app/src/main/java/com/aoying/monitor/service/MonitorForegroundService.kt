package com.aoying.monitor.service

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.aoying.monitor.BuildConfig
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.license.LicenseManager
import com.aoying.monitor.network.AltcoinRadarEngine
import com.aoying.monitor.network.AltcoinSurgeEngine
import com.aoying.monitor.network.BinanceCopyTradeEngine
import com.aoying.monitor.network.BinancePriceWsClient
import com.aoying.monitor.network.MobileBridgeServer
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
    private lateinit var altRadarEngine: AltcoinRadarEngine
    private lateinit var altSurgeEngine: AltcoinSurgeEngine
    private var mobileBridgeServer: MobileBridgeServer? = null
    private var traderLoopJob: Job? = null
    private var notifRefreshJob: Job? = null
    private var licenseGuardJob: Job? = null
    private var wakeLockRenewJob: Job? = null
    private var altRadarLoopJob: Job? = null
    private var altSurgeLoopJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var volumeReceiverRegistered = false

    @Volatile
    private var lastTraderTickWallMs = 0L
    @Volatile
    private var isTraderPollRunning = false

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
        altRadarEngine = AltcoinRadarEngine(this, repo)
        altSurgeEngine = AltcoinSurgeEngine(this, repo)
        if (BuildConfig.IS_ADMIN_BUILD) {
            mobileBridgeServer = MobileBridgeServer(repo, serviceScope).also { it.start() }
        }

        runCatching {
            val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            ContextCompat.registerReceiver(this, volumeKeyReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            volumeReceiverRegistered = true
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GanxiMonitor::KeepAliveWakeLock").apply {
            setReferenceCounted(false)
            runCatching { acquire(60_000L) }
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "GanxiMonitor::WifiLock")?.apply {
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
                    if (LicenseManager.isCurrentlyValid()) {
                        runSinglePollRound(forcePositions = true)
                    }
                }
                return START_STICKY
            }
            ACTION_SCAN_ALT_RADAR_NOW -> {
                ensureForeground()
                serviceScope.launch {
                    if (LicenseManager.isCurrentlyValid()) {
                        altRadarEngine.scanOnce(manualTrigger = true)
                    }
                }
                return START_STICKY
            }
            ACTION_SCAN_ALT_SURGE_NOW -> {
                ensureForeground()
                serviceScope.launch {
                    if (LicenseManager.isCurrentlyValid()) {
                        altSurgeEngine.scanOnce(manualTrigger = true)
                    }
                }
                return START_STICKY
            }
            ACTION_ALARM_TICK -> {
                ensureForeground()
                serviceScope.launch {
                    val settings = repo.settings.value
                    val licenseBlocked = LicenseManager.state.value is LicenseManager.LicenseState.Expired ||
                        LicenseManager.state.value is LicenseManager.LicenseState.Tampered
                    if (settings.monitoringEnabled && !licenseBlocked) {
                        val now = System.currentTimeMillis()
                        // 1. Force-refresh price alerts across Binance + OKX/Gate/Bybit/Bitget
                        launch { priceWsClient.forceAlarmRefreshAndEvaluate() }
                        // 2. Doze-piercing check for Altcoin Surge Anomaly
                        val surgeCfg = repo.altSurgeConfig.value
                        if (surgeCfg.enabled && now - repo.altSurgeStatus.value.lastScanAt >= surgeCfg.pollIntervalSec.coerceIn(5, 300) * 900L) {
                            launch { altSurgeEngine.scanOnce(manualTrigger = false) }
                        }
                        // 3. Doze-piercing check for Altcoin Long Radar
                        val radarCfg = repo.altRadarConfig.value
                        if (radarCfg.enabled && now - repo.altRadarStatus.value.lastScanAt >= radarCfg.pollIntervalSec.coerceIn(15, 300) * 900L) {
                            launch { altRadarEngine.scanOnce(manualTrigger = false) }
                        }
                        // 4. Poll all enabled copy-traders if enabled
                        if (settings.traderMonitorEnabled) {
                            runSinglePollRound(forcePositions = false)
                        }
                        scheduleNextTraderAlarm()
                    }
                }
                return START_STICKY
            }
            else -> {
                ensureForeground()
                serviceScope.launch {
                    val st = LicenseManager.verifyOnline(this@MonitorForegroundService, isBackgroundRecheck = true)
                    if (st is LicenseManager.LicenseState.Expired ||
                        st is LicenseManager.LicenseState.Tampered ||
                        st is LicenseManager.LicenseState.Unactivated
                    ) {
                        handleUnauthorizedStop(st)
                    } else {
                        // Valid OR transient NetworkError on screen-off service restart: keep engines alive and reconnect!
                        startEngines()
                        startLicenseGuardLoop()
                    }
                }
                return START_STICKY
            }
        }
    }

    private fun ensureForeground() {
        val notification = AlertNotifier.buildForegroundNotification(this, buildStatusSummary())
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                startForeground(FG_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                startForeground(FG_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
            else -> {
                startForeground(FG_NOTIF_ID, notification)
            }
        }
        repo.updateRuntimeStatus { it.copy(serviceRunning = true) }
    }

    private fun startEngines() {
        priceWsClient.start()

        if (traderLoopJob == null || traderLoopJob?.isActive != true) {
            scheduleNextTraderAlarm()
            traderLoopJob = serviceScope.launch {
                while (isActive) {
                    val settings = repo.settings.value
                    val baseMs = settings.pollIntervalSec.coerceIn(5, 300) * 1000L
                    val now = System.currentTimeMillis()
                    if (settings.monitoringEnabled && settings.traderMonitorEnabled) {
                        val elapsed = now - lastTraderTickWallMs
                        if (lastTraderTickWallMs == 0L || elapsed >= (baseMs * 0.92).toLong()) {
                            runSinglePollRound(forcePositions = false)
                            scheduleNextTraderAlarm()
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

        if (wakeLockRenewJob == null || wakeLockRenewJob?.isActive != true) {
            wakeLockRenewJob = serviceScope.launch {
                while (isActive) {
                    delay(50_000L)
                    runCatching { wakeLock?.acquire(60_000L) }
                }
            }
        }

        if (altRadarLoopJob == null || altRadarLoopJob?.isActive != true) {
            altRadarLoopJob = serviceScope.launch {
                delay(4_000L)
                while (isActive) {
                    val cfg = repo.altRadarConfig.value
                    if (repo.settings.value.monitoringEnabled && cfg.enabled) {
                        altRadarEngine.scanOnce(manualTrigger = false)
                        delay(cfg.pollIntervalSec.coerceIn(15, 300) * 1000L)
                    } else {
                        delay(5_000L)
                    }
                }
            }
        }

        if (altSurgeLoopJob == null || altSurgeLoopJob?.isActive != true) {
            altSurgeLoopJob = serviceScope.launch {
                delay(3_000L)
                while (isActive) {
                    val cfg = repo.altSurgeConfig.value
                    if (repo.settings.value.monitoringEnabled && cfg.enabled) {
                        altSurgeEngine.scanOnce(manualTrigger = false)
                        delay(cfg.pollIntervalSec.coerceIn(5, 300) * 1000L)
                    } else {
                        delay(5_000L)
                    }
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
                delay(24L * 60L * 60_000L)
                val st = LicenseManager.verifyOnline(this@MonitorForegroundService, isBackgroundRecheck = true)
                if (st is LicenseManager.LicenseState.Expired || st is LicenseManager.LicenseState.Tampered) {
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

    private suspend fun runSinglePollRound(forcePositions: Boolean) {
        if (isTraderPollRunning) return
        isTraderPollRunning = true
        lastTraderTickWallMs = System.currentTimeMillis()
        try {
            if (forcePositions) {
                copyTradeEngine.pollAllEnabledOnce()
            } else {
                copyTradeEngine.pollAllEnabledFast()
            }
        } finally {
            lastTraderTickWallMs = System.currentTimeMillis()
            isTraderPollRunning = false
        }
    }

    private fun buildAlarmPendingIntent(): PendingIntent {
        val intent = Intent(this, TraderPollAlarmReceiver::class.java)
        return PendingIntent.getBroadcast(
            this,
            ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleNextTraderAlarm() {
        val settings = repo.settings.value
        val hasEnabledAlerts = repo.alerts.value.any { it.enabled }
        val hasAltWatch = repo.altRadarConfig.value.enabled || repo.altSurgeConfig.value.enabled
        if (!settings.monitoringEnabled || (!settings.traderMonitorEnabled && !hasEnabledAlerts && !hasAltWatch)) {
            cancelTraderAlarm()
            return
        }
        val baseSec = if (settings.traderMonitorEnabled) {
            settings.pollIntervalSec.coerceIn(5, 300)
        } else if (repo.altSurgeConfig.value.enabled) {
            repo.altSurgeConfig.value.pollIntervalSec.coerceIn(5, 60)
        } else {
            15
        }
        val baseMs = baseSec * 1000L
        val jitterFactor = Random.nextDouble(0.92, 1.08)
        val delayMs = (baseMs * jitterFactor).toLong().coerceAtLeast(5_000L)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = buildAlarmPendingIntent()
        runCatching {
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.canScheduleExactAlarms()
            } else {
                true
            }
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }
    }

    private fun cancelTraderAlarm() {
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(buildAlarmPendingIntent())
        }
    }

    private fun stopAllAndFinish() {
        cancelTraderAlarm()
        licenseGuardJob?.cancel()
        wakeLockRenewJob?.cancel()
        altRadarLoopJob?.cancel()
        altSurgeLoopJob?.cancel()
        traderLoopJob?.cancel()
        notifRefreshJob?.cancel()
        priceWsClient.stop()
        copyTradeEngine.cancelPendingBursts()
        mobileBridgeServer?.stop()
        repo.updateRuntimeStatus { it.copy(serviceRunning = false, wsConnected = false) }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        cancelTraderAlarm()
        if (volumeReceiverRegistered) {
            runCatching { unregisterReceiver(volumeKeyReceiver) }
            volumeReceiverRegistered = false
        }
        traderLoopJob?.cancel()
        notifRefreshJob?.cancel()
        priceWsClient.stop()
        copyTradeEngine.cancelPendingBursts()
        mobileBridgeServer?.stop()
        serviceScope.cancel()
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        repo.updateRuntimeStatus { it.copy(serviceRunning = false, wsConnected = false) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val FG_NOTIF_ID = 1001
        private const val ALARM_REQ_CODE = 1002
        const val ACTION_START = "com.aoying.monitor.ACTION_START"
        const val ACTION_STOP = "com.aoying.monitor.ACTION_STOP"
        const val ACTION_POLL_TRADERS_NOW = "com.aoying.monitor.ACTION_POLL_TRADERS_NOW"
        const val ACTION_ALARM_TICK = "com.aoying.monitor.ACTION_ALARM_TICK"
        const val ACTION_SCAN_ALT_RADAR_NOW = "com.aoying.monitor.ACTION_SCAN_ALT_RADAR_NOW"
        const val ACTION_SCAN_ALT_SURGE_NOW = "com.aoying.monitor.ACTION_SCAN_ALT_SURGE_NOW"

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

        fun triggerAlarmTick(context: Context) {
            val intent = Intent(context, MonitorForegroundService::class.java).apply {
                action = ACTION_ALARM_TICK
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun scanAltRadarNow(context: Context) {
            val intent = Intent(context, MonitorForegroundService::class.java).apply {
                action = ACTION_SCAN_ALT_RADAR_NOW
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun scanAltSurgeNow(context: Context) {
            val intent = Intent(context, MonitorForegroundService::class.java).apply {
                action = ACTION_SCAN_ALT_SURGE_NOW
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }
    }
}
