package com.aoying.qqmonitor

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class MonitorRule(
    val enabled: Boolean = true,
    val groupKeywords: String = "",
    val senderKeywords: String = "",
    val contentKeywords: String = "",
    val durationSeconds: Int = 120,
    val cooldownSeconds: Int = 15,
    val autoDismissOthers: Boolean = true,
    val showLockScreenUi: Boolean = true,
    val watchPackages: Set<String> = DEFAULT_PACKAGES
) {
    fun parsedGroupKeywords(): List<String> = splitKeywords(groupKeywords)
    fun parsedSenderKeywords(): List<String> = splitKeywords(senderKeywords)
    fun parsedContentKeywords(): List<String> = splitKeywords(contentKeywords)

    companion object {
        val DEFAULT_PACKAGES = setOf(
            "com.tencent.mobileqq",
            "com.tencent.tim"
        )

        private fun splitKeywords(raw: String): List<String> {
            return raw.split(',', '，', '\n', ';', '；')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }
    }
}

object MonitorConfig {
    private const val PREFS_NAME = "qq_monitor_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_GROUP = "group_keywords"
    private const val KEY_SENDER = "sender_keywords"
    private const val KEY_CONTENT = "content_keywords"
    private const val KEY_DURATION = "duration_seconds"
    private const val KEY_COOLDOWN = "cooldown_seconds"
    private const val KEY_AUTO_DISMISS = "auto_dismiss_others"
    private const val KEY_LOCK_UI = "show_lock_screen_ui"

    fun load(context: Context): MonitorRule {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return MonitorRule(
            enabled = sp.getBoolean(KEY_ENABLED, true),
            groupKeywords = sp.getString(KEY_GROUP, "").orEmpty(),
            senderKeywords = sp.getString(KEY_SENDER, "").orEmpty(),
            contentKeywords = sp.getString(KEY_CONTENT, "").orEmpty(),
            durationSeconds = sp.getInt(KEY_DURATION, 120).coerceIn(5, 600),
            cooldownSeconds = sp.getInt(KEY_COOLDOWN, 15).coerceIn(0, 300),
            autoDismissOthers = sp.getBoolean(KEY_AUTO_DISMISS, true),
            showLockScreenUi = sp.getBoolean(KEY_LOCK_UI, true)
        )
    }

    fun save(context: Context, rule: MonitorRule) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, rule.enabled)
            .putString(KEY_GROUP, rule.groupKeywords.trim())
            .putString(KEY_SENDER, rule.senderKeywords.trim())
            .putString(KEY_CONTENT, rule.contentKeywords.trim())
            .putInt(KEY_DURATION, rule.durationSeconds.coerceIn(5, 600))
            .putInt(KEY_COOLDOWN, rule.cooldownSeconds.coerceIn(0, 300))
            .putBoolean(KEY_AUTO_DISMISS, rule.autoDismissOthers)
            .putBoolean(KEY_LOCK_UI, rule.showLockScreenUi)
            .apply()
    }
}

data class CapturedLog(
    val timestamp: String,
    val status: String,
    val title: String,
    val content: String
)

object NotificationLogStore {
    private const val MAX_LOGS = 30
    private val logs = CopyOnWriteArrayList<CapturedLog>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun add(status: String, title: String, content: String) {
        val entry = CapturedLog(
            timestamp = timeFmt.format(Date()),
            status = status,
            title = title.ifBlank { "(无标题)" },
            content = content.ifBlank { "(无正文)" }
        )
        logs.add(0, entry)
        while (logs.size > MAX_LOGS) {
            logs.removeAt(logs.size - 1)
        }
        listeners.forEach { it.invoke() }
    }

    fun snapshot(): List<CapturedLog> = logs.toList()

    fun clear() {
        logs.clear()
        listeners.forEach { it.invoke() }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }
}
