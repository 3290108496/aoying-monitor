package com.aoying.monitor.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.aoying.monitor.data.AppRepository

/**
 * Receives Doze-piercing exact alarms from AlarmManager to wake up CPU briefly
 * and trigger real-time copy-trade polling on screen-off devices (vivo/Xiaomi/OPPO/Huawei).
 */
class TraderPollAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val repo = AppRepository.getInstance(appCtx)
        val settings = repo.settings.value
        val hasEnabledAlerts = repo.alerts.value.any { it.enabled }
        if (!settings.monitoringEnabled || (!settings.traderMonitorEnabled && !hasEnabledAlerts)) return

        // Hold a brief 10s WakeLock so CPU stays awake until MonitorForegroundService finishes this poll
        runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GanxiMonitor::AlarmWakeLock")
            wl.setReferenceCounted(false)
            wl.acquire(10_000L)
        }

        MonitorForegroundService.triggerAlarmTick(appCtx)
    }
}
