package com.aoying.monitor.network

import android.content.Context
import android.webkit.CookieManager
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.model.TraderConfig
import com.aoying.monitor.model.TraderOrderItem
import com.aoying.monitor.model.TraderPosition
import com.aoying.monitor.model.TraderSyncState
import com.aoying.monitor.service.AlertNotifier
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class BinanceCopyTradeEngine(
    private val context: Context,
    private val repo: AppRepository,
    private val scope: CoroutineScope
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private var roundRobinCursor = 0
    private var backoffUntilMs = 0L
    private var consecutiveErrors = 0
    private var lastErrorAlertAtMs = 0L

    private data class BurstEntry(
        val trader: TraderConfig,
        val pending: MutableList<TraderOrderItem>,
        var timerJob: Job?
    )

    private val burstMap = ConcurrentHashMap<String, BurstEntry>()

    private data class ActionMeta(
        val key: String,
        val badge: String,
        val detail: String,
        val isClose: Boolean
    )

    fun cancelPendingBursts() {
        burstMap.values.forEach { it.timerJob?.cancel() }
        burstMap.clear()
    }

    suspend fun pollNextTrader() {
        val settings = repo.settings.value
        if (!settings.monitoringEnabled || !settings.traderMonitorEnabled) return
        if (System.currentTimeMillis() < backoffUntilMs) return

        val activeTraders = repo.traders.value.filter { it.enabled }
        if (activeTraders.isEmpty()) return

        val trader = activeTraders[roundRobinCursor % activeTraders.size]
        roundRobinCursor = (roundRobinCursor + 1) % activeTraders.size

        pollSingleTrader(trader, allowPush = true)
    }

    suspend fun pollAllEnabledOnce() {
        val activeTraders = repo.traders.value.filter { it.enabled }
        for ((idx, trader) in activeTraders.withIndex()) {
            if (idx > 0) delay(800L)
            pollSingleTrader(trader, allowPush = repo.settings.value.traderMonitorEnabled)
        }
    }

    private fun readBinanceCookies(): Pair<String, String> {
        val cookieStr = runCatching {
            CookieManager.getInstance().getCookie("https://www.binance.com")
        }.getOrNull().orEmpty()

        val cr00 = cookieStr
            .split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("cr00=") }
            ?.substringAfter("cr00=")
            .orEmpty()

        return cookieStr to cr00
    }

    private fun buildHeaders(portfolioId: String, cookieStr: String, cr00: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["Content-Type"] = "application/json"
        map["clienttype"] = "web"
        map["lang"] = "zh-CN"
        map["csrftoken"] = FormatUtils.md5Hex(cr00)
        map["Origin"] = "https://www.binance.com"
        map["Referer"] = "https://www.binance.com/zh-CN/copy-trading/lead-details/$portfolioId"
        map["User-Agent"] =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        if (cookieStr.isNotBlank()) {
            map["Cookie"] = cookieStr
        }
        return map
    }

    private suspend fun pollSingleTrader(trader: TraderConfig, allowPush: Boolean) {
        val (cookieStr, cr00) = readBinanceCookies()
        val hasCookie = cr00.isNotBlank()
        val headers = buildHeaders(trader.id, cookieStr, cr00)

        try {
            val rawOrders = fetchOrderHistory(trader.id, headers)
            val prevState = repo.getTraderSyncState(trader.id)
            val isFirstBaseline = !prevState.initialized

            val recentMapped = rawOrders.take(8).map { raw -> mapRawOrder(trader, raw) }
            val seenSet = LinkedHashSet<String>()
            if (!isFirstBaseline) seenSet.addAll(prevState.seenKeys)
            var highWater = if (isFirstBaseline) 0L else prevState.highWaterMarkMs

            val chronological = rawOrders.sortedBy { extractOrderTime(it) }
            val newOrders = mutableListOf<TraderOrderItem>()

            for (raw in chronological) {
                val fp = buildFingerprint(raw)
                val ts = extractOrderTime(raw)
                if (isFirstBaseline) {
                    seenSet.add(fp)
                    if (ts > highWater) highWater = ts
                } else if (!seenSet.contains(fp)) {
                    seenSet.add(fp)
                    if (highWater == 0L || ts >= highWater - 60_000L) {
                        newOrders.add(mapRawOrder(trader, raw))
                    }
                    if (ts > highWater) highWater = ts
                }
            }

            repo.saveTraderSyncState(
                trader.id,
                TraderSyncState(
                    initialized = true,
                    highWaterMarkMs = highWater,
                    seenKeys = seenSet.toList().takeLast(MAX_SEEN_KEYS),
                    lastPollAt = System.currentTimeMillis(),
                    lastError = ""
                )
            )
            repo.mergeRecentOrders(trader.id, recentMapped)

            // Refresh open positions snapshot for CoinGlass overlay bar
            val positions = fetchPositions(trader, headers)
            if (positions != null) {
                repo.updatePositionsForTrader(trader.id, positions)
            }

            consecutiveErrors = 0
            backoffUntilMs = 0L
            lastErrorAlertAtMs = 0L
            repo.updateRuntimeStatus {
                it.copy(
                    lastTraderPollAt = System.currentTimeMillis(),
                    lastPolledTrader = trader.name,
                    traderPollCount = it.traderPollCount + 1,
                    consecutiveTraderErrors = 0,
                    traderError = "",
                    hasBinanceCookie = hasCookie
                )
            }

            if (allowPush && !isFirstBaseline && newOrders.isNotEmpty()) {
                for (order in newOrders) {
                    handleNewOrder(trader, order)
                }
            }
        } catch (e: Exception) {
            consecutiveErrors += 1
            val rawMsg = e.message ?: e.toString()
            val isRateLimit = rawMsg.contains("429") ||
                rawMsg.contains("忙") ||
                rawMsg.contains("limit", ignoreCase = true) ||
                rawMsg.contains("busy", ignoreCase = true)
            if (isRateLimit) {
                val cooldownSec = (30 * consecutiveErrors).coerceAtMost(120)
                backoffUntilMs = System.currentTimeMillis() + cooldownSec * 1000L
            }
            val displayErr = if (isRateLimit) {
                "[${trader.name}] $rawMsg（已自动退避冷却，建议适当调大轮询间隔）"
            } else {
                "[${trader.name}] $rawMsg"
            }

            val now = System.currentTimeMillis()
            val settings = repo.settings.value
            val threshold = settings.traderErrorThreshold.coerceAtLeast(1)
            val canAlertAgain = lastErrorAlertAtMs == 0L || (now - lastErrorAlertAtMs >= ERROR_ALERT_COOLDOWN_MS)

            if (settings.traderErrorAlertEnabled && consecutiveErrors >= threshold && canAlertAgain) {
                lastErrorAlertAtMs = now
                AlertNotifier.dispatchAlert(
                    context = context,
                    type = "error",
                    symbol = "BTCUSDT",
                    title = "⚠️ 无法监视 ${trader.name} 跟单（连续失败 ${consecutiveErrors} 次）",
                    body = buildString {
                        append("最近报错：$rawMsg")
                        append("\n当前轮询间隔：${settings.pollIntervalSec} 秒")
                        append("\n排查建议：请适当调大跟单轮询间隔（推荐 15~30 秒），或点击「同步币安Cookie」刷新登录态，并确认代理节点稳定。")
                        append("\n时间：${FormatUtils.formatTimeShort(now)}")
                    },
                    cgMode = "traders"
                )
            }

            repo.updateRuntimeStatus {
                it.copy(
                    lastTraderPollAt = now,
                    lastPolledTrader = trader.name,
                    consecutiveTraderErrors = consecutiveErrors,
                    traderError = displayErr,
                    hasBinanceCookie = hasCookie
                )
            }
        }
    }

    private fun handleNewOrder(trader: TraderConfig, order: TraderOrderItem) {
        val mergeSec = repo.settings.value.mergeWindowSec.coerceAtLeast(0)
        if (mergeSec == 0) {
            dispatchTraderNotification(order)
            return
        }

        val burstKey = "${trader.id}|${order.symbol}|${order.actionKey}"
        val existing = burstMap[burstKey]
        if (existing == null) {
            val entry = BurstEntry(trader, mutableListOf(), null)
            entry.timerJob = scope.launch {
                delay(mergeSec * 1000L)
                flushBurst(burstKey)
            }
            burstMap[burstKey] = entry
            // Push first fill immediately for zero latency
            dispatchTraderNotification(order)
        } else {
            synchronized(existing) {
                existing.pending.add(order)
                existing.timerJob?.cancel()
                existing.timerJob = scope.launch {
                    delay(mergeSec * 1000L)
                    flushBurst(burstKey)
                }
            }
        }
    }

    private fun flushBurst(burstKey: String) {
        val entry = burstMap.remove(burstKey) ?: return
        entry.timerJob?.cancel()
        val list = synchronized(entry) { entry.pending.toList() }
        if (list.isEmpty()) return

        val totalQty = list.sumOf { it.executedQty }
        val totalNotional = list.sumOf { it.notionalUsdt }
        val totalPnl = list.sumOf { it.totalPnl }
        val vwap = if (totalQty > 0.0) totalNotional / totalQty else list.first().avgPrice
        val last = list.last()

        dispatchTraderNotification(
            last.copy(
                avgPrice = vwap,
                executedQty = totalQty,
                notionalUsdt = totalNotional,
                totalPnl = totalPnl,
                fillCount = list.size,
                isMerged = true
            )
        )
    }

    private fun dispatchTraderNotification(order: TraderOrderItem) {
        val prefix = if (order.isMerged) "📦 拆单汇总(${order.fillCount}笔)" else "🦅 实时异动"
        val title = "$prefix | ${order.traderName} · 【${order.badge}】${order.symbol}"
        val body = buildString {
            append("动作：${order.detail} ${order.symbol}")
            append("\n均价：${FormatUtils.formatPrice(order.avgPrice)} | 数量：${FormatUtils.formatNum(order.executedQty, 4)} ${order.baseAsset}")
            append("\n总额：${FormatUtils.formatNotional(order.notionalUsdt)}")
            if (order.isClose) {
                val sign = if (order.totalPnl >= 0) "+" else ""
                append("\n已实现盈亏：$sign${FormatUtils.formatNum(order.totalPnl, 2)} USDT")
            }
            append("\n时间：${FormatUtils.formatTimeShort(order.orderTime)}")
        }
        AlertNotifier.dispatchAlert(
            context = context,
            type = "trader",
            symbol = order.symbol,
            title = title,
            body = body,
            cgMode = "tv"
        )
    }

    private fun fetchOrderHistory(portfolioId: String, headers: Map<String, String>): List<JsonObject> {
        val now = System.currentTimeMillis()
        val sevenDaysMs = 7L * 24 * 60 * 60 * 1000
        val payload = """{"portfolioId":"$portfolioId","startTime":${now - sevenDaysMs},"endTime":${now + 60_000},"pageSize":10}"""
        val reqBuilder = Request.Builder()
            .url(ORDER_HISTORY_URL)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 202 || resp.code == 403) {
                throw IllegalStateException("触发币安 WAF/登录拦截 (HTTP ${resp.code})，请点「同步币安登录态」")
            }
            if (resp.code == 429) {
                throw IllegalStateException("币安接口限流 (HTTP 429)，已自动冷却")
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("接口 HTTP ${resp.code}")
            }
            val text = resp.body?.string().orEmpty()
            val root = JsonParser.parseString(text).asJsonObject
            val code = root.get("code")?.asString
            if (!code.isNullOrEmpty() && code != "000000") {
                val msg = root.get("message")?.asString ?: code
                throw IllegalStateException("币安业务返回: $msg")
            }
            val dataEl = root.get("data") ?: return emptyList()
            val arr = when {
                dataEl.isJsonArray -> dataEl.asJsonArray
                dataEl.isJsonObject && dataEl.asJsonObject.get("list")?.isJsonArray == true ->
                    dataEl.asJsonObject.getAsJsonArray("list")
                else -> return emptyList()
            }
            return arr.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
        }
    }

    private fun fetchPositions(trader: TraderConfig, headers: Map<String, String>): List<TraderPosition>? {
        return runCatching {
            val reqBuilder = Request.Builder()
                .url("$POSITIONS_URL?portfolioId=${trader.id}")
                .get()
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val text = resp.body?.string().orEmpty()
                val root = JsonParser.parseString(text).asJsonObject
                val dataEl = root.get("data") ?: return emptyList()
                val arr = when {
                    dataEl.isJsonArray -> dataEl.asJsonArray
                    dataEl.isJsonObject && dataEl.asJsonObject.get("list")?.isJsonArray == true ->
                        dataEl.asJsonObject.getAsJsonArray("list")
                    else -> return emptyList()
                }
                arr.mapNotNull { el ->
                    if (!el.isJsonObject) return@mapNotNull null
                    val o = el.asJsonObject
                    val amt = o.get("positionAmount")?.asString?.toDoubleOrNull() ?: 0.0
                    if (abs(amt) <= 1e-12) return@mapNotNull null
                    TraderPosition(
                        portfolioId = trader.id,
                        traderName = trader.name,
                        symbol = o.get("symbol")?.asString ?: return@mapNotNull null,
                        positionSide = o.get("positionSide")?.asString ?: if (amt >= 0) "LONG" else "SHORT",
                        positionAmount = abs(amt),
                        entryPrice = o.get("entryPrice")?.asString?.toDoubleOrNull() ?: 0.0,
                        leverage = o.get("leverage")?.asString?.toDoubleOrNull()?.toInt() ?: 0,
                        unrealizedProfit = o.get("unrealizedProfit")?.asString?.toDoubleOrNull() ?: 0.0
                    )
                }
            }
        }.getOrNull()
    }

    private fun mapRawOrder(trader: TraderConfig, raw: JsonObject): TraderOrderItem {
        val action = parseAction(raw)
        val symbol = raw.get("symbol")?.asString ?: "UNKNOWN"
        val baseAsset = raw.get("baseAsset")?.asString?.takeIf { it.isNotBlank() }
            ?: FormatUtils.extractBaseAsset(symbol)
        val avgPrice = raw.get("avgPrice")?.asString?.toDoubleOrNull() ?: 0.0
        val qty = raw.get("executedQty")?.asString?.toDoubleOrNull() ?: 0.0
        val pnl = raw.get("totalPnl")?.asString?.toDoubleOrNull() ?: 0.0
        val ts = extractOrderTime(raw)
        return TraderOrderItem(
            portfolioId = trader.id,
            traderName = trader.name,
            symbol = symbol,
            baseAsset = baseAsset,
            badge = action.badge,
            actionKey = action.key,
            detail = action.detail,
            isClose = action.isClose,
            avgPrice = avgPrice,
            executedQty = qty,
            notionalUsdt = avgPrice * qty,
            totalPnl = pnl,
            orderTime = ts
        )
    }

    private fun extractOrderTime(raw: JsonObject): Long {
        return raw.get("orderTime")?.asLong
            ?: raw.get("orderUpdateTime")?.asLong
            ?: System.currentTimeMillis()
    }

    private fun buildFingerprint(raw: JsonObject): String {
        val ts = extractOrderTime(raw)
        val sym = raw.get("symbol")?.asString.orEmpty()
        val side = raw.get("side")?.asString.orEmpty()
        val posSide = raw.get("positionSide")?.asString.orEmpty()
        val qty = String.format(Locale.US, "%.6f", raw.get("executedQty")?.asString?.toDoubleOrNull() ?: 0.0)
        val price = String.format(Locale.US, "%.6f", raw.get("avgPrice")?.asString?.toDoubleOrNull() ?: 0.0)
        val pnl = String.format(Locale.US, "%.4f", raw.get("totalPnl")?.asString?.toDoubleOrNull() ?: 0.0)
        return "$ts|$sym|$side|$posSide|$qty|$price|$pnl"
    }

    private fun parseAction(raw: JsonObject): ActionMeta {
        val side = raw.get("side")?.asString.orEmpty().uppercase(Locale.US)
        val posSide = raw.get("positionSide")?.asString.orEmpty().ifEmpty { "BOTH" }.uppercase(Locale.US)
        val pnl = raw.get("totalPnl")?.asString?.toDoubleOrNull() ?: 0.0

        if (posSide == "LONG") {
            return if (side == "BUY") {
                ActionMeta("OPEN_LONG", "开多", "买入开多", false)
            } else {
                ActionMeta("CLOSE_LONG", "平多", "卖出平多", true)
            }
        }
        if (posSide == "SHORT") {
            return if (side == "SELL") {
                ActionMeta("OPEN_SHORT", "开空", "卖出开空", false)
            } else {
                ActionMeta("CLOSE_SHORT", "平空", "买入平空", true)
            }
        }
        if (abs(pnl) > 1e-9) {
            return if (side == "SELL") {
                ActionMeta("CLOSE_LONG", "平多", "卖出平多", true)
            } else {
                ActionMeta("CLOSE_SHORT", "平空", "买入平空", true)
            }
        }
        return if (side == "BUY") {
            ActionMeta("OPEN_LONG", "买入", "买入(单向)", false)
        } else {
            ActionMeta("OPEN_SHORT", "卖出", "卖出(单向)", false)
        }
    }

    companion object {
        private const val ORDER_HISTORY_URL =
            "https://www.binance.com/bapi/futures/v1/friendly/future/copy-trade/lead-portfolio/order-history"
        private const val POSITIONS_URL =
            "https://www.binance.com/bapi/futures/v1/friendly/future/copy-trade/lead-portfolio/positions"
        private const val MAX_SEEN_KEYS = 300
        private const val ERROR_ALERT_COOLDOWN_MS = 10 * 60_000L
    }
}
