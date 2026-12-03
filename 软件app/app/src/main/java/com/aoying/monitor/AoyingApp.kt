package com.aoying.monitor

import android.app.Application
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.service.AlertNotifier

class AoyingApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppRepository.getInstance(this)
        AlertNotifier.ensureChannels(this)
    }
}
