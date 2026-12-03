package com.aoying.monitor.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aoying.monitor.data.AppRepository

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            val repo = AppRepository.getInstance(context)
            if (repo.settings.value.monitoringEnabled) {
                MonitorForegroundService.start(context)
            }
        }
    }
}
