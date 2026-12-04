package com.aoying.monitor.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class StopVibrationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        VibrationHelper.cancel(context)
        AlertNotifier.cancelTraderRepeatReminders()
    }
}
