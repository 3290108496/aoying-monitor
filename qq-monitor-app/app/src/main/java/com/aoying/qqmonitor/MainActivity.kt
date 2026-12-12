package com.aoying.qqmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.aoying.qqmonitor.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val postNotifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissionStatus() }

    private val logListener: () -> Unit = {
        runOnUiThread { renderLogs() }
    }

    private val alarmStateListener: (AlarmSnapshot) -> Unit = { snapshot ->
        runOnUiThread {
            binding.btnStopNow.isEnabled = snapshot.active
            binding.btnStopNow.text = if (snapshot.active) {
                "停止震动 (${snapshot.remainingSeconds}s)"
            } else {
                "当前未在震动"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadRuleToUi()
        bindActions()
        renderLogs()
    }

    override fun onStart() {
        super.onStart()
        NotificationLogStore.addListener(logListener)
        AlarmStateBus.addListener(alarmStateListener)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
        renderLogs()
    }

    override fun onStop() {
        NotificationLogStore.removeListener(logListener)
        AlarmStateBus.removeListener(alarmStateListener)
        super.onStop()
    }

    private fun loadRuleToUi() {
        val rule = MonitorConfig.load(this)
        binding.switchEnabled.isChecked = rule.enabled
        binding.etGroupKeywords.setText(rule.groupKeywords)
        binding.etSenderKeywords.setText(rule.senderKeywords)
        binding.etContentKeywords.setText(rule.contentKeywords)
        binding.etDurationSeconds.setText(rule.durationSeconds.toString())
        binding.etCooldownSeconds.setText(rule.cooldownSeconds.toString())
        binding.switchAutoDismiss.isChecked = rule.autoDismissOthers
        binding.switchLockUi.isChecked = rule.showLockScreenUi
    }

    private fun saveRuleFromUi(showToast: Boolean = true): MonitorRule {
        val duration = binding.etDurationSeconds.text?.toString()?.trim()?.toIntOrNull() ?: 120
        val cooldown = binding.etCooldownSeconds.text?.toString()?.trim()?.toIntOrNull() ?: 15
        val rule = MonitorRule(
            enabled = binding.switchEnabled.isChecked,
            groupKeywords = binding.etGroupKeywords.text?.toString().orEmpty(),
            senderKeywords = binding.etSenderKeywords.text?.toString().orEmpty(),
            contentKeywords = binding.etContentKeywords.text?.toString().orEmpty(),
            durationSeconds = duration.coerceIn(5, 600),
            cooldownSeconds = cooldown.coerceIn(0, 300),
            autoDismissOthers = binding.switchAutoDismiss.isChecked,
            showLockScreenUi = binding.switchLockUi.isChecked
        )
        MonitorConfig.save(this, rule)
        binding.etDurationSeconds.setText(rule.durationSeconds.toString())
        binding.etCooldownSeconds.setText(rule.cooldownSeconds.toString())
        if (showToast) {
            Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
        }
        return rule
    }

    @SuppressLint("BatteryLife")
    private fun bindActions() {
        binding.btnGrantListener.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnGrantNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                postNotifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                Toast.makeText(this, "当前系统无需单独申请通知权限", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnIgnoreBattery.setOnClickListener {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivity(intent) }.onFailure {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        binding.btnSave.setOnClickListener {
            saveRuleFromUi(showToast = true)
        }

        binding.btnTestVibrate.setOnClickListener {
            val rule = saveRuleFromUi(showToast = false)
            val intent = Intent(this, AlarmVibrationService::class.java).apply {
                action = AlarmVibrationService.ACTION_START
                putExtra(AlarmVibrationService.EXTRA_TITLE, "测试强震提醒")
                putExtra(
                    AlarmVibrationService.EXTRA_MESSAGE,
                    "模拟目标人发消息：现在按任意音量键试试能不能立刻取消"
                )
                putExtra(AlarmVibrationService.EXTRA_DURATION_SECONDS, rule.durationSeconds)
                putExtra(AlarmVibrationService.EXTRA_SHOW_LOCK_UI, rule.showLockScreenUi)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        binding.btnStopNow.setOnClickListener {
            AlarmVibrationService.stopFromAnywhere(this, "首页手动取消")
        }

        binding.btnClearLogs.setOnClickListener {
            NotificationLogStore.clear()
        }
    }

    private fun refreshPermissionStatus() {
        val listenerGranted = isNotificationListenerEnabled()
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryIgnored = pm?.isIgnoringBatteryOptimizations(packageName) == true

        val statusLines = buildString {
            append(if (listenerGranted) "✅ 通知读取权限：已开启" else "❌ 通知读取权限：未开启（必开）")
            append(if (QQNotificationListenerService.isConnected) " · 服务在线\n" else " · 待系统绑定\n")
            append(if (notifGranted) "✅ 通知发布权限：已开启\n" else "❌ 通知发布权限：未开启\n")
            append(if (batteryIgnored) "✅ 后台电池白名单：已加白" else "⚠️ 后台电池白名单：未加白（防杀进程必开）")
        }
        binding.tvPermissionStatus.text = statusLines
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val enabledListeners = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        val expected = ComponentName(this, QQNotificationListenerService::class.java).flattenToString()
        return enabledListeners.split(':').any { it.equals(expected, ignoreCase = true) || it.contains(packageName) }
    }

    private fun renderLogs() {
        val logs = NotificationLogStore.snapshot()
        if (logs.isEmpty()) {
            binding.tvLogs.text = "暂无 QQ 通知记录。\n提示：请确保 QQ 设置 -> 消息通知 -> 已开启「通知显示消息内容」，且目标群开启了消息提醒。"
            return
        }
        val text = logs.joinToString("\n\n") { log ->
            "[${log.timestamp}] [${log.status}]\n标题: ${log.title}\n正文: ${log.content}"
        }
        binding.tvLogs.text = text
    }
}
