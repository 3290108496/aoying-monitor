package com.aoying.monitor.network

import android.content.Context
import android.webkit.CookieManager
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.model.TraderConfig
import com.aoying.monitor.model.TraderOrderItem
import com.aoying.monitor.model.TraderPnlOrderRecord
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
import java.util.UUID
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

    private val bncUuid: String = loadOrCreateBncUuid(context)

    private var roundRobinCursor = 0
    private var backoffUntilMs = 0L
    private var orderHistorySoftCooldownUntilMs = 0L
    private var consecutiveErrors = 0
    private var lastErrorAlertAtMs = 0L

    // Previous positions snapshot per traderId for position-diff fallback when order-history is busy
    private val lastPositionSnapshots = ConcurrentHashMap<String, Map<String, TraderPosition>>()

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

        pollSingleTrader(trader, allowPush = true, forceRefreshPositions = false)
    }

    suspend fun pollAllEnabledFast() {
        val settings = repo.settings.value
        if (!settings.monitoringEnabled || !settings.traderMonitorEnabled) return
        if (System.currentTimeMillis() < backoffUntilMs) return

        val activeTraders = repo.traders.value.filter { it.enabled }
        if (activeTraders.isEmpty()) return

        for ((idx, trader) in activeTraders.withIndex()) {
            if (idx > 0) delay(350L)
            if (System.currentTimeMillis() < backoffUntilMs) break
            pollSingleTrader(trader, allowPush = true, forceRefreshPositions = false)
        }
    }

    suspend fun pollAllEnabledOnce() {
        val activeTraders = repo.traders.value.filter { it.enabled }
        orderHistorySoftCooldownUntilMs = 0L
        backoffUntilMs = 0L
        for ((idx, trader) in activeTraders.withIndex()) {
            if (idx > 0) delay(900L)
            pollSingleTrader(
                trader,
                allowPush = repo.settings.value.traderMonitorEnabled,
                forceRefreshPositions = true
            )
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
        map["Accept"] = "*/*"
        map["Accept-Language"] = "zh-CN,zh;q=0.9,en;q=0.8"
        map["clienttype"] = "web"
        map["lang"] = "zh-CN"
        map["bnc-uuid"] = bncUuid
        map["csrftoken"] = FormatUtils.md5Hex(cr00)
        map["Origin"] = "https://www.binance.com"
        map["Referer"] = "https://www.binance.com/zh-CN/copy-trading/lead-details/$portfolioId"
        map["Sec-Fetch-Dest"] = "empty"
        map["Sec-Fetch-Mode"] = "cors"
        map["Sec-Fetch-Site"] = "same-origin"
        map["User-Agent"] =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        if (cookieStr.isNotBlank()) {
            map["Cookie"] = cookieStr
        }
        return map
    }

    private fun isBusyOrRateLimitMessage(msg: String): Boolean {
        return msg.contains("429") ||
            msg.contains("忙") ||
            msg.contains("limit", ignoreCase = true) ||
            msg.contains("busy", ignoreCase = true)
    }

    private suspend fun pollSingleTrader(
        trader: TraderConfig,
        allowPush: Boolean,
        forceRefreshPositions: Boolean
    ) {
        val (cookieStr, cr00) = readBinanceCookies()
        val hasCookie = cr00.isNotBlank()
        val headers = buildHeaders(trader.id, cookieStr, cr00)
        val prevState = repo.getTraderSyncState(trader.id)
        val isFirstBaseline = !prevState.initialized
        val now = System.currentTimeMillis()

        // If order-history recently returned busy, monitor via positions-diff bucket directly during soft cooldown
        if (!forceRefreshPositions && !isFirstBaseline && now < orderHistorySoftCooldownUntilMs) {
            val fallbackOk = tryPositionDiffFallback(trader, headers, allowPush, hasCookie)
            if (fallbackOk) return
        }

        try {
            val rawOrders = fetchOrderHistoryWithRetry(trader.id, headers, isFirstBaseline)
            val recentMapped = rawOrders.map { raw -> mapRawOrder(trader, raw) }
            val pnlMapped = rawOrders.map { raw -> mapRawOrderToPnlRecord(trader, raw) }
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
            repo.mergePnlOrders(trader.id, pnlMapped)

            // Only fetch positions when needed (baseline / new trade / manual refresh) -> cuts API traffic by 50%!
            if (isFirstBaseline || forceRefreshPositions || newOrders.isNotEmpty() || !lastPositionSnapshots.containsKey(trader.id)) {
                val positions = fetchPositions(trader, headers)
                if (positions != null) {
                    repo.updatePositionsForTrader(trader.id, positions)
                    lastPositionSnapshots[trader.id] = positions.associateBy { "${it.symbol}|${it.positionSide}" }
                }
            }

            consecutiveErrors = 0
            backoffUntilMs = 0L
            orderHistorySoftCooldownUntilMs = 0L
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
            val rawMsg = e.message ?: e.toString()
            val isRateLimit = isBusyOrRateLimitMessage(rawMsg)

            // When order-history is busy, immediately fall back to positions-diff bucket so monitoring stays alive!
            if (isRateLimit) {
                orderHistorySoftCooldownUntilMs = System.currentTimeMillis() + 35_000L
                val fallbackOk = tryPositionDiffFallback(trader, headers, allowPush, hasCookie)
                if (fallbackOk) return
            }

            consecutiveErrors += 1
            if (isRateLimit) {
                val cooldownSec = (20 * consecutiveErrors).coerceAtMost(60)
                backoffUntilMs = System.currentTimeMillis() + cooldownSec * 1000L
            }
            val displayErr = if (isRateLimit) {
                "[${trader.name}] $rawMsg（建议点右上角「同步币安Cookie」登录切换独立额度）"
            } else {
                "[${trader.name}] $rawMsg"
            }

            val errNow = System.currentTimeMillis()
            val settings = repo.settings.value
            val baseThreshold = settings.traderErrorThreshold.coerceAtLeast(1)
            val effectiveThreshold = if (isRateLimit) maxOf(5, baseThreshold) else baseThreshold
            val canAlertAgain = lastErrorAlertAtMs == 0L || (errNow - lastErrorAlertAtMs >= ERROR_ALERT_COOLDOWN_MS)

            if (settings.traderErrorAlertEnabled && consecutiveErrors >= effectiveThreshold && canAlertAgain) {
                lastErrorAlertAtMs = errNow
                AlertNotifier.dispatchAlert(
                    context = context,
                    type = "error",
                    symbol = "BTCUSDT",
                    title = "⚠️ 无法监视 ${trader.name} 跟单（连续失败 ${consecutiveErrors} 次）",
                    body = buildString {
                        append("最近报错：$rawMsg")
                        append("\n当前轮询间隔：${settings.pollIntervalSec} 秒")
                        append("\n排查建议：请点「同步币安Cookie」登录切换个人独立限流额度，或更换冷门代理节点。")
                        append("\n时间：${FormatUtils.formatTimeShort(errNow)}")
                    },
                    cgMode = "traders"
                )
            }

            repo.updateRuntimeStatus {
                it.copy(
                    lastTraderPollAt = errNow,
                    lastPolledTrader = trader.name,
                    consecutiveTraderErrors = consecutiveErrors,
                    traderError = displayErr,
                    hasBinanceCookie = hasCookie
                )
            }
        }
    }

    private suspend fun fetchOrderHistoryWithRetry(
        portfolioId: String,
        headers: Map<String, String>,
        isFirstBaseline: Boolean
    ): List<JsonObject> {
        return try {
            fetchOrderHistory(portfolioId, headers, isFirstBaseline)
        } catch (firstErr: Exception) {
            val msg = firstErr.message ?: ""
            if (isBusyOrRateLimitMessage(msg)) {
                delay(2500L)
                fetchOrderHistory(portfolioId, headers, isFirstBaseline)
            } else {
                throw firstErr
            }
        }
    }

    private fun tryPositionDiffFallback(
        trader: TraderConfig,
        headers: Map<String, String>,
        allowPush: Boolean,
        hasCookie: Boolean
    ): Boolean {
        val currentList = fetchPositions(trader, headers) ?: return false
        val currentMap = currentList.associateBy { "${it.symbol}|${it.positionSide}" }
        val prevMap = lastPositionSnapshots[trader.id]

        repo.updatePositionsForTrader(trader.id, currentList)
        lastPositionSnapshots[trader.id] = currentMap

        if (allowPush && prevMap != null) {
            diffAndNotifyPositions(trader, prevMap, currentMap)
        }

        consecutiveErrors = 0
        backoffUntilMs = 0L
        repo.updateRuntimeStatus {
            it.copy(
                lastTraderPollAt = System.currentTimeMillis(),
                lastPolledTrader = "${trader.name}·持仓兜底",
                traderPollCount = it.traderPollCount + 1,
                consecutiveTraderErrors = 0,
                traderError = "",
                hasBinanceCookie = hasCookie
            )
        }
        return true
    }

    private fun diffAndNotifyPositions(
        trader: TraderConfig,
        prevMap: Map<String, TraderPosition>,
        currMap: Map<String, TraderPosition>
    ) {
        val allKeys = (prevMap.keys + currMap.keys).distinct()
        for (key in allKeys) {
            val oldPos = prevMap[key]
            val newPos = currMap[key]
            val oldAmt = oldPos?.positionAmount ?: 0.0
            val newAmt = newPos?.positionAmount ?: 0.0
            if (abs(newAmt - oldAmt) <= 1e-6) continue

            val ref = newPos ?: oldPos ?: continue
            val isShort = ref.positionSide.equals("SHORT", ignoreCase = true)
            val badge = when {
                oldAmt <= 1e-6 && newAmt > 0 -> if (isShort) "开空" else "开多"
                newAmt <= 1e-6 && oldAmt > 0 -> if (isShort) "平空" else "平多"
                newAmt > oldAmt -> if (isShort) "加空" else "加多"
                else -> if (isShort) "减空" else "减多"
            }

            val delta = abs(newAmt - oldAmt)
            val base = FormatUtils.extractBaseAsset(ref.symbol)
            val title = "🦅 持仓监测 | ${trader.name} · 【$badge】${ref.symbol}"
            val body = buildString {
                append("变动数量：${FormatUtils.formatNum(delta, 4)} $base")
                append("\n当前持仓：${FormatUtils.formatNum(newAmt, 4)} $base | 均价 ${FormatUtils.formatPrice(ref.entryPrice)} (${ref.leverage}x)")
                append("\n说明：订单历史接口限流期间，已通过持仓差分自动捕获")
                append("\n时间：${FormatUtils.formatTimeShort(System.currentTimeMillis())}")
            }
            AlertNotifier.dispatchAlert(
                context = context,
                type = "trader",
                symbol = ref.symbol,
                title = title,
                body = body,
                cgMode = "tv"
            )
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

    suspend fun refetchTrader48hForPnl(trader: TraderConfig): Result<Int> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val (cookieStr, cr00) = readBinanceCookies()
            val headers = buildHeaders(trader.id, cookieStr, cr00)
            repo.resetTraderPnlExclusionsForRefetch(trader.id)
            val rawOrders = fetchOrderHistoryWithRetry(trader.id, headers, isFirstBaseline = true)
            val recentMapped = rawOrders.map { mapRawOrder(trader, it) }
            val pnlMapped = rawOrders.map { mapRawOrderToPnlRecord(trader, it) }
            repo.mergeRecentOrders(trader.id, recentMapped)
            repo.mergePnlOrders(trader.id, pnlMapped, ignoreClearThreshold = true)
            pnlMapped.size
        }
    }

    private fun mapRawOrderToPnlRecord(trader: TraderConfig, raw: JsonObject): TraderPnlOrderRecord {
        val item = mapRawOrder(trader, raw)
        val direction = if (item.actionKey.endsWith("SHORT")) "SHORT" else "LONG"
        val key = "${trader.id}|${buildFingerprint(raw)}"
        return TraderPnlOrderRecord(
            key = key,
            portfolioId = trader.id,
            traderName = trader.name,
            symbol = item.symbol,
            baseAsset = item.baseAsset,
            direction = direction,
            isClose = item.isClose,
            badge = item.badge,
            avgPrice = item.avgPrice,
            executedQty = item.executedQty,
            notionalUsdt = item.notionalUsdt,
            realizedPnl = item.totalPnl,
            orderTime = item.orderTime
        )
    }

    private fun fetchOrderHistory(
        portfolioId: String,
        headers: Map<String, String>,
        isFirstBaseline: Boolean
    ): List<JsonObject> {
        val now = System.currentTimeMillis()
        val windowMs = 48L * 60 * 60 * 1000
        val pageSize = if (isFirstBaseline) 50 else 40
        val payload = """{"portfolioId":"$portfolioId","startTime":${now - windowMs},"endTime":${now + 60_000},"pageSize":$pageSize}"""
        val reqBuilder = Request.Builder()
            .url(ORDER_HISTORY_URL)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 202 || resp.code == 403) {
                throw IllegalStateException("触发币安 WAF/登录拦截 (HTTP ${resp.code})，请点「同步币安Cookie」")
            }
            if (resp.code == 429) {
                throw IllegalStateException("币安接口限流 (HTTP 429)")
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
                val code = root.get("code")?.asString
                if (!code.isNullOrEmpty() && code != "000000") return null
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

        private fun loadOrCreateBncUuid(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences("aoying_device_prefs", Context.MODE_PRIVATE)
            val existing = prefs.getString("bnc_uuid", null)
            if (!existing.isNullOrBlank()) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString("bnc_uuid", created).apply()
            return created
        }
    }
}
