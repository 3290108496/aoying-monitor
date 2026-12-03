package com.aoying.monitor.data

import java.security.MessageDigest
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

object FormatUtils {

    private val timeFmtFull = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
    private val timeFmtShort = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun formatTimeFull(ms: Long): String {
        if (ms <= 0L) return "-"
        return synchronized(timeFmtFull) { timeFmtFull.format(Date(ms)) }
    }

    fun formatTimeShort(ms: Long): String {
        if (ms <= 0L) return "-"
        return synchronized(timeFmtShort) { timeFmtShort.format(Date(ms)) }
    }

    fun formatPrice(price: Double): String {
        val absVal = abs(price)
        val pattern = when {
            absVal == 0.0 -> "0.##"
            absVal >= 1000.0 -> "#,##0.0"
            absVal >= 10.0 -> "#,##0.00"
            absVal >= 1.0 -> "#,##0.000"
            absVal >= 0.01 -> "0.0000"
            absVal >= 0.0001 -> "0.000000"
            else -> "0.00000000"
        }
        return DecimalFormat(pattern).format(price)
    }

    fun formatNum(value: Double, maxDecimals: Int = 2): String {
        val pattern = if (maxDecimals <= 0) "#,##0" else "#,##0.${"#".repeat(maxDecimals)}"
        return DecimalFormat(pattern).format(value)
    }

    fun formatNotional(usdt: Double): String {
        val absVal = abs(usdt)
        return when {
            absVal >= 10_000 -> "${DecimalFormat("#,##0.00").format(usdt / 10_000.0)}万 U"
            else -> "${DecimalFormat("#,##0.0").format(usdt)} U"
        }
    }

    fun normalizeSymbol(raw: String): String {
        val cleaned = raw.trim().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        if (cleaned.isEmpty()) return "BTCUSDT"
        return if (cleaned.endsWith("USDT") || cleaned.endsWith("USDC")) cleaned else "${cleaned}USDT"
    }

    fun extractBaseAsset(symbol: String): String {
        return symbol.uppercase(Locale.US).removeSuffix("USDT").removeSuffix("USDC")
    }

    fun extractPortfolioId(raw: String): String {
        val str = raw.trim()
        val urlMatch = Regex("lead-details/(\\d{8,25})", RegexOption.IGNORE_CASE).find(str)
        if (urlMatch != null) return urlMatch.groupValues[1]
        val digits = Regex("\\b(\\d{8,25})\\b").find(str)
        return digits?.groupValues?.get(1) ?: ""
    }

    fun md5Hex(input: String): String {
        if (input.isEmpty()) return "d41d8cd98f00b204e9800998ecf8427e"
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun extractSymbolFromCoinGlassUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val legendMatch = Regex("symbol=(?:[A-Za-z]+(?:%3A|:))?([A-Za-z0-9]+)", RegexOption.IGNORE_CASE).find(url)
        if (legendMatch != null) return normalizeSymbol(legendMatch.groupValues[1])
        val tvMatch = Regex("Binance_([A-Za-z0-9]+)", RegexOption.IGNORE_CASE).find(url)
        if (tvMatch != null) return normalizeSymbol(tvMatch.groupValues[1])
        val curMatch = Regex("/currencies/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE).find(url)
        if (curMatch != null) return normalizeSymbol(curMatch.groupValues[1])
        return null
    }
}
