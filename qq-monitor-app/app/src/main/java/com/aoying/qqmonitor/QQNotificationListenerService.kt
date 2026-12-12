package com.aoying.qqmonitor

import android.app.Notification
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat

class QQNotificationListenerService : NotificationListenerService() {

    private var lastTriggerTimeMs: Long = 0L
    private var lastTriggerFingerprint: String = ""

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        NotificationLogStore.add("系统", "监听服务已连接", "正在实时监听 QQ / TIM 通知")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isConnected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        val rule = MonitorConfig.load(this)
        if (pkg !in rule.watchPackages) return

        // 忽略常驻前台通知（如 QQ 后台保活/语音通话常驻条）
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val parsed = extractNotificationPayload(notification)
        if (parsed.title.isBlank() && parsed.latestMessage.isBlank()) return

        if (!rule.enabled) {
            NotificationLogStore.add("未开启", parsed.title, parsed.latestMessage)
            return
        }

        val senderKeywords = rule.parsedSenderKeywords()
        if (senderKeywords.isEmpty()) {
            NotificationLogStore.add("未设目标人", parsed.title, parsed.latestMessage)
            return
        }

        val groupKeywords = rule.parsedGroupKeywords()
        val groupMatched = if (groupKeywords.isEmpty()) {
            true
        } else {
            val groupSearchSpace = "${parsed.title}\n${parsed.subText}\n${parsed.latestMessage}"
            groupKeywords.any { kw -> groupSearchSpace.contains(kw, ignoreCase = true) }
        }

        if (!groupMatched) {
            NotificationLogStore.add("非目标群", parsed.title, parsed.latestMessage)
            return
        }

        // 匹配目标发信人：优先 MessagingStyle senderName，其次消息正文前缀/全文，无群限制时也检查 title（私聊）
        val senderMatched = senderKeywords.any { kw ->
            parsed.senderName.contains(kw, ignoreCase = true) ||
                parsed.latestMessage.contains(kw, ignoreCase = true) ||
                (groupKeywords.isEmpty() && parsed.title.contains(kw, ignoreCase = true))
        }

        if (!senderMatched) {
            if (groupKeywords.isNotEmpty() && rule.autoDismissOthers) {
                runCatching { cancelNotification(sbn.key) }
                NotificationLogStore.add("已静音清除", parsed.title, parsed.latestMessage)
            } else {
                NotificationLogStore.add("非目标人", parsed.title, parsed.latestMessage)
            }
            return
        }

        val contentKeywords = rule.parsedContentKeywords()
        if (contentKeywords.isNotEmpty()) {
            val contentMatched = contentKeywords.any { kw ->
                parsed.latestMessage.contains(kw, ignoreCase = true)
            }
            if (!contentMatched) {
                NotificationLogStore.add("关键词不符", parsed.title, parsed.latestMessage)
                return
            }
        }

        // 去重与冷却控制：避免震动期间或 QQ 刷新同一通知时重复触发
        val now = System.currentTimeMillis()
        val fingerprint = "${parsed.title}|${parsed.latestMessage}"
        if (AlarmVibrationService.isRunning) {
            NotificationLogStore.add("震动中跳过", parsed.title, parsed.latestMessage)
            return
        }
        val cooldownMs = rule.cooldownSeconds * 1000L
        if (now - lastTriggerTimeMs < cooldownMs && fingerprint == lastTriggerFingerprint) {
            NotificationLogStore.add("冷却跳过", parsed.title, parsed.latestMessage)
            return
        }

        lastTriggerTimeMs = now
        lastTriggerFingerprint = fingerprint

        NotificationLogStore.add("🔥命中触发", parsed.title, parsed.latestMessage)
        triggerAlarm(
            title = parsed.title.ifBlank { "QQ 目标消息" },
            message = parsed.latestMessage,
            durationSeconds = rule.durationSeconds,
            showLockScreenUi = rule.showLockScreenUi
        )
    }

    private fun triggerAlarm(
        title: String,
        message: String,
        durationSeconds: Int,
        showLockScreenUi: Boolean
    ) {
        val intent = Intent(this, AlarmVibrationService::class.java).apply {
            action = AlarmVibrationService.ACTION_START
            putExtra(AlarmVibrationService.EXTRA_TITLE, title)
            putExtra(AlarmVibrationService.EXTRA_MESSAGE, message)
            putExtra(AlarmVibrationService.EXTRA_DURATION_SECONDS, durationSeconds)
            putExtra(AlarmVibrationService.EXTRA_SHOW_LOCK_UI, showLockScreenUi)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private data class ParsedPayload(
        val title: String,
        val subText: String,
        val senderName: String,
        val latestMessage: String
    )

    private fun extractNotificationPayload(notification: Notification): ParsedPayload {
        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()

        // 1. 尝试解析 MessagingStyle（新版 QQ / Android 11+ 常用）
        val messagingStyle = runCatching {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        }.getOrNull()
        val lastMsg = messagingStyle?.messages?.lastOrNull()
        if (lastMsg != null) {
            val sender = lastMsg.person?.name?.toString()?.trim().orEmpty()
            val msgText = lastMsg.text?.toString()?.trim().orEmpty()
            val combined = if (sender.isNotBlank() && !msgText.startsWith(sender)) {
                "$sender: $msgText"
            } else {
                msgText
            }
            return ParsedPayload(
                title = title,
                subText = subText,
                senderName = sender,
                latestMessage = combined.ifBlank { bigText.ifBlank { text } }
            )
        }

        // 2. 尝试解析多条合并的 textLines（InboxStyle）
        val lines = extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        val latestLine = lines?.lastOrNull()?.toString()?.trim().orEmpty()
        val finalMsg = latestLine.ifBlank { bigText.ifBlank { text } }

        // 从 "昵称: 内容" 或 "[群名]昵称: 内容" 中提取发信人辅助匹配
        val colonIdx = finalMsg.indexOfFirst { it == ':' || it == '：' }
        val guessedSender = if (colonIdx in 1..40) {
            finalMsg.substring(0, colonIdx).trim()
        } else {
            ""
        }

        return ParsedPayload(
            title = title,
            subText = subText,
            senderName = guessedSender,
            latestMessage = finalMsg
        )
    }

    companion object {
        @Volatile
        var isConnected: Boolean = false
    }
}
