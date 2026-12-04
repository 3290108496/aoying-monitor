package com.aoying.monitor.network

import android.content.Context
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.model.AlertCondition
import com.aoying.monitor.model.RepeatMode
import com.aoying.monitor.model.TickerSnapshot
import com.aoying.monitor.service.AlertNotifier
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class BinancePriceWsClient(
    private val context: Context,
    private val repo: AppRepository,
    private val scope: CoroutineScope
) {
    private val wsClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var fallbackJob: Job? = null
    private var wsUrlIndex = 0

    @Volatile
    private var active = false
    @Volatile
    private var lastWsMessageAt = 0L
    @Volatile
    private var lastAnyTickAt = 0L
    private var retryCount = 0

    // Rolling 60s history for SPIKE detection: symbol -> deque of (timestampMs, price)
    private val priceWindows = ConcurrentHashMap<String, ArrayDeque<Pair<Long, Double>>>()

    fun start() {
        if (active) return
        active = true
        retryCount = 0
        lastWsMessageAt = 0L

        // 1. Immediately pull REST market snapshot so UI shows live prices within <1s
        scope.launch {
            fetchAndApplyRestFallback(fullMarketFirst = true)
        }

        // 2. Connect real-time WebSocket
        connectInternal()

        // 3. Watchdog & REST/OKX automatic fallback loop (every 3s when WS is quiet/stalled)
        fallbackJob?.cancel()
        fallbackJob = scope.launch {
            while (isActive && active) {
                delay(3_000L)
                val now = System.currentTimeMillis()
                val wsSilentMs = if (lastWsMessageAt == 0L) Long.MAX_VALUE else now - lastWsMessageAt
                if (wsSilentMs > 5_000L) {
                    fetchAndApplyRestFallback(fullMarketFirst = repo.tickers.value.isEmpty())
                    // If WS has been dead/silent > 15s, rotate WS endpoint and reconnect
                    if (wsSilentMs > 15_000L) {
                        wsUrlIndex = (wsUrlIndex + 1) % WS_URLS.size
                        connectInternal()
                    }
                }
            }
        }
    }

    fun stop() {
        active = false
        reconnectJob?.cancel()
        reconnectJob = null
        fallbackJob?.cancel()
        fallbackJob = null
        webSocket?.close(1000, "stopped")
        webSocket = null
        repo.updateRuntimeStatus {
            it.copy(wsConnected = false, priceFeedSource = "行情监听已暂停")
        }
    }

    private fun connectInternal() {
        if (!active) return
        val url = WS_URLS[wsUrlIndex % WS_URLS.size]
        val req = Request.Builder().url(url).build()

        webSocket?.cancel()
        webSocket = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                retryCount = 0
                // Do NOT falsely mark live tick time on open; wait for actual data frames
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleWsFrame(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (System.currentTimeMillis() - lastAnyTickAt > 8_000L) {
                    repo.updateRuntimeStatus { it.copy(wsConnected = false) }
                }
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (active) scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!active) return
        reconnectJob?.cancel()
        retryCount = (retryCount + 1).coerceAtMost(5)
        wsUrlIndex = (wsUrlIndex + 1) % WS_URLS.size
        val delayMs = (3_000L * retryCount).coerceAtMost(15_000L)
        reconnectJob = scope.launch {
            delay(delayMs)
            connectInternal()
        }
    }

    private fun handleWsFrame(rawJson: String) {
        val now = System.currentTimeMillis()
        val parsed = runCatching { JsonParser.parseString(rawJson) }.getOrNull() ?: return

        val jsonArr: JsonArray = when {
            parsed.isJsonArray -> parsed.asJsonArray
            parsed.isJsonObject -> {
                val data = parsed.asJsonObject.get("data")
                when {
                    data != null && data.isJsonArray -> data.asJsonArray
                    parsed.asJsonObject.has("s") && parsed.asJsonObject.has("c") -> {
                        JsonArray().apply { add(parsed.asJsonObject) }
                    }
                    else -> return
                }
            }
            else -> return
        }

        val batch = HashMap<String, TickerSnapshot>(64)
        for (el in jsonArr) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val sym = obj.get("s")?.asString ?: continue
            if (!sym.endsWith("USDT") && !sym.endsWith("USDC")) continue
            val price = obj.get("c")?.asString?.toDoubleOrNull()
                ?: obj.get("p")?.asString?.toDoubleOrNull()
                ?: continue
            val open24h = obj.get("o")?.asString?.toDoubleOrNull() ?: price
            val chgPct = if (open24h > 0.0) ((price - open24h) / open24h) * 100.0 else 0.0

            batch[sym] = TickerSnapshot(
                symbol = sym,
                price = price,
                openPrice24h = open24h,
                changePercent24h = chgPct,
                updatedAt = now
            )
        }

        if (batch.isNotEmpty()) {
            lastWsMessageAt = now
            applyBatch(batch, now, "币安 WS 实时")
        }
    }

    private suspend fun fetchAndApplyRestFallback(fullMarketFirst: Boolean) {
        val now = System.currentTimeMillis()

        // 1. Try Binance Futures REST
        val binanceBatch = runCatching {
            if (fullMarketFirst) {
                fetchBinanceAllTickersRest()
            } else {
                val watched = collectWatchedSymbols()
                fetchBinanceSymbolsRest(watched)
            }
        }.getOrNull()

        if (!binanceBatch.isNullOrEmpty()) {
            applyBatch(binanceBatch, now, "币安 REST 兜底 (3s)")
            return
        }

        // 2. Auto fallback to OKX Public Swap REST (works even if node hits Binance geo-block 451)
        val okxBatch = runCatching {
            fetchOkxAllSwapTickersRest()
        }.getOrNull()

        if (!okxBatch.isNullOrEmpty()) {
            applyBatch(okxBatch, now, "OKX 合约备用源")
            return
        }

        if (now - lastAnyTickAt > 12_000L) {
            repo.updateRuntimeStatus {
                it.copy(wsConnected = false, priceFeedSource = "行情拉取失败，请检查节点/网络")
            }
        }
    }

    private fun collectWatchedSymbols(): Set<String> {
        val set = LinkedHashSet<String>()
        set.addAll(DEFAULT_SYMBOLS)
        repo.alerts.value.forEach { set.add(it.symbol.uppercase(Locale.US)) }
        repo.positions.value.forEach { set.add(it.symbol.uppercase(Locale.US)) }
        return set
    }

    private fun applyBatch(batch: Map<String, TickerSnapshot>, now: Long, sourceLabel: String) {
        lastAnyTickAt = now

        val activeSpikeSymbols = repo.alerts.value
            .filter { it.enabled && it.condition == AlertCondition.SPIKE }
            .map { it.symbol }
            .toHashSet()

        for ((sym, snap) in batch) {
            if (activeSpikeSymbols.contains(sym)) {
                val deque = priceWindows.getOrPut(sym) { ArrayDeque() }
                synchronized(deque) {
                    deque.addLast(now to snap.price)
                    while (deque.isNotEmpty() && now - deque.first().first > SPIKE_WINDOW_MS) {
                        deque.removeFirst()
                    }
                }
            }
        }

        repo.updateTickers(batch)
        repo.updateRuntimeStatus {
            it.copy(
                wsConnected = true,
                priceFeedSource = sourceLabel,
                lastWsTickAt = now
            )
        }
        evaluateAlerts(batch, now)
    }

    private fun evaluateAlerts(batch: Map<String, TickerSnapshot>, now: Long) {
        if (!repo.settings.value.monitoringEnabled) return
        val alerts = repo.alerts.value
        if (alerts.isEmpty()) return

        for (alert in alerts) {
            if (!alert.enabled) continue
            val ticker = batch[alert.symbol] ?: continue

            if (alert.repeatMode == RepeatMode.COOLDOWN_5M &&
                now - alert.lastTriggeredAt < COOLDOWN_5M_MS
            ) {
                continue
            }
            if (alert.repeatMode == RepeatMode.ONCE && alert.triggered) {
                continue
            }

            when (alert.condition) {
                AlertCondition.GTE -> {
                    if (ticker.price >= alert.targetValue) {
                        firePriceAlert(alert.id, alert.symbol, "突破", alert.targetValue, ticker, alert.note, alert.repeatMode, now)
                    }
                }
                AlertCondition.LTE -> {
                    if (ticker.price <= alert.targetValue) {
                        firePriceAlert(alert.id, alert.symbol, "跌破", alert.targetValue, ticker, alert.note, alert.repeatMode, now)
                    }
                }
                AlertCondition.SPIKE -> {
                    val deque = priceWindows[alert.symbol] ?: continue
                    val refPrice = synchronized(deque) {
                        if (deque.size < 2) return@synchronized null
                        deque.first().second
                    } ?: continue
                    if (refPrice <= 0.0) continue
                    val movePct = ((ticker.price - refPrice) / refPrice) * 100.0
                    if (abs(movePct) >= alert.targetValue) {
                        fireSpikeAlert(alert.id, alert.symbol, movePct, ticker, alert.note, alert.repeatMode, now)
                    }
                }
            }
        }
    }

    private fun firePriceAlert(
        alertId: Long,
        symbol: String,
        verb: String,
        target: Double,
        ticker: TickerSnapshot,
        note: String,
        repeatMode: RepeatMode,
        now: Long
    ) {
        repo.updateAlert(alertId) {
            it.copy(
                triggered = true,
                enabled = repeatMode != RepeatMode.ONCE,
                lastTriggeredAt = now
            )
        }
        val chgSign = if (ticker.changePercent24h >= 0) "+" else ""
        val title = "🎯 $symbol 已$verb ${FormatUtils.formatPrice(target)}"
        val body = buildString {
            append("最新现价：${FormatUtils.formatPrice(ticker.price)} USDT ($chgSign${String.format(Locale.US, "%.2f", ticker.changePercent24h)}%)")
            append("\n目标点位：$verb ${FormatUtils.formatPrice(target)} USDT")
            if (note.isNotBlank()) append("\n备注：$note")
            append("\n触发时间：${FormatUtils.formatTimeShort(now)}")
        }
        AlertNotifier.dispatchAlert(
            context = context,
            type = "price",
            symbol = symbol,
            title = title,
            body = body,
            cgMode = "tv"
        )
    }

    private fun fireSpikeAlert(
        alertId: Long,
        symbol: String,
        movePct: Double,
        ticker: TickerSnapshot,
        note: String,
        repeatMode: RepeatMode,
        now: Long
    ) {
        repo.updateAlert(alertId) {
            it.copy(
                triggered = true,
                enabled = repeatMode != RepeatMode.ONCE,
                lastTriggeredAt = now
            )
        }
        val dir = if (movePct >= 0) "急拉" else "急跌"
        val sign = if (movePct >= 0) "+" else ""
        val title = "⚡ $symbol 1分钟$dir $sign${String.format(Locale.US, "%.2f", movePct)}%"
        val body = buildString {
            append("当前现价：${FormatUtils.formatPrice(ticker.price)} USDT")
            if (note.isNotBlank()) append("\n备注：$note")
            append("\n点击通知直达 CoinGlass 爆仓热力图")
        }
        AlertNotifier.dispatchAlert(
            context = context,
            type = "spike",
            symbol = symbol,
            title = title,
            body = body,
            cgMode = "heatmap"
        )
    }

    data class FundingRateInfo(
        val symbol: String,
        val rate: Double,
        val nextFundingTimeMs: Long
    )

    companion object {
        private val WS_URLS = listOf(
            "wss://fstream.binance.com/market/ws/!miniTicker@arr",
            "wss://fstream.binance.com/stream?streams=!miniTicker@arr",
            "wss://fstream.binance.com/ws/!miniTicker@arr"
        )
        private val DEFAULT_SYMBOLS = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "DOGEUSDT", "PEPEUSDT")
        private const val BINANCE_ALL_24HR_URL = "https://fapi.binance.com/fapi/v1/ticker/24hr"
        private const val OKX_ALL_SWAP_URL = "https://www.okx.com/api/v5/market/tickers?instType=SWAP"
        private const val SPIKE_WINDOW_MS = 60_000L
        private const val COOLDOWN_5M_MS = 5 * 60_000L

        private val restClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        private fun fetchBinanceAllTickersRest(): Map<String, TickerSnapshot> {
            val req = Request.Builder().url(BINANCE_ALL_24HR_URL).get().build()
            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyMap()
                val text = resp.body?.string().orEmpty()
                val arr = JsonParser.parseString(text).asJsonArray
                val now = System.currentTimeMillis()
                val out = HashMap<String, TickerSnapshot>(arr.size())
                for (el in arr) {
                    if (!el.isJsonObject) continue
                    val o = el.asJsonObject
                    val sym = o.get("symbol")?.asString ?: continue
                    if (!sym.endsWith("USDT") && !sym.endsWith("USDC")) continue
                    val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
                    val open = o.get("openPrice")?.asString?.toDoubleOrNull() ?: price
                    val pct = o.get("priceChangePercent")?.asString?.toDoubleOrNull()
                        ?: if (open > 0) ((price - open) / open) * 100.0 else 0.0
                    out[sym] = TickerSnapshot(sym, price, open, pct, now)
                }
                return out
            }
        }

        private fun fetchBinanceSymbolsRest(symbols: Set<String>): Map<String, TickerSnapshot> {
            val all = fetchBinanceAllTickersRest()
            if (all.isNotEmpty()) return all
            val out = HashMap<String, TickerSnapshot>()
            for (sym in symbols) {
                fetchSingleBinanceSync(sym)?.let { out[sym] = it }
            }
            return out
        }

        private fun fetchOkxAllSwapTickersRest(): Map<String, TickerSnapshot> {
            val req = Request.Builder().url(OKX_ALL_SWAP_URL).get().build()
            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyMap()
                val text = resp.body?.string().orEmpty()
                val root = JsonParser.parseString(text).asJsonObject
                val data = root.getAsJsonArray("data") ?: return emptyMap()
                val now = System.currentTimeMillis()
                val out = HashMap<String, TickerSnapshot>(data.size())
                for (el in data) {
                    if (!el.isJsonObject) continue
                    val o = el.asJsonObject
                    val instId = o.get("instId")?.asString ?: continue
                    if (!instId.endsWith("-USDT-SWAP")) continue
                    val base = instId.removeSuffix("-USDT-SWAP").replace("-", "")
                    val sym = "${base}USDT"
                    val price = o.get("last")?.asString?.toDoubleOrNull() ?: continue
                    val open = o.get("open24h")?.asString?.toDoubleOrNull() ?: price
                    val pct = if (open > 0.0) ((price - open) / open) * 100.0 else 0.0
                    out[sym] = TickerSnapshot(sym, price, open, pct, now)
                }
                return out
            }
        }

        private fun fetchSingleBinanceSync(symbol: String): TickerSnapshot? {
            val url = "$BINANCE_ALL_24HR_URL?symbol=$symbol"
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                restClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val o = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
                    val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: return null
                    val open = o.get("openPrice")?.asString?.toDoubleOrNull() ?: price
                    val pct = o.get("priceChangePercent")?.asString?.toDoubleOrNull()
                        ?: if (open > 0) ((price - open) / open) * 100.0 else 0.0
                    TickerSnapshot(symbol, price, open, pct, System.currentTimeMillis())
                }
            }.getOrNull()
        }

        private fun fetchSingleOkxSync(symbol: String): TickerSnapshot? {
            val base = FormatUtils.extractBaseAsset(symbol)
            val url = "https://www.okx.com/api/v5/market/ticker?instId=${base}-USDT-SWAP"
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                restClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val data = JsonParser.parseString(resp.body?.string().orEmpty())
                        .asJsonObject.getAsJsonArray("data") ?: return null
                    if (data.size() == 0) return null
                    val o = data[0].asJsonObject
                    val price = o.get("last")?.asString?.toDoubleOrNull() ?: return null
                    val open = o.get("open24h")?.asString?.toDoubleOrNull() ?: price
                    val pct = if (open > 0.0) ((price - open) / open) * 100.0 else 0.0
                    TickerSnapshot(symbol, price, open, pct, System.currentTimeMillis())
                }
            }.getOrNull()
        }

        private fun fetchSingleBinanceFundingSync(symbol: String): FundingRateInfo? {
            val url = "https://fapi.binance.com/fapi/v1/premiumIndex?symbol=$symbol"
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                restClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val o = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
                    val rate = o.get("lastFundingRate")?.asString?.toDoubleOrNull() ?: return null
                    val nextTime = o.get("nextFundingTime")?.takeIf { !it.isJsonNull }?.asLong ?: 0L
                    FundingRateInfo(symbol, rate, nextTime)
                }
            }.getOrNull()
        }

        private fun fetchSingleOkxFundingSync(symbol: String): FundingRateInfo? {
            val base = FormatUtils.extractBaseAsset(symbol)
            val url = "https://www.okx.com/api/v5/public/funding-rate?instId=${base}-USDT-SWAP"
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                restClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val data = JsonParser.parseString(resp.body?.string().orEmpty())
                        .asJsonObject.getAsJsonArray("data") ?: return null
                    if (data.size() == 0) return null
                    val o = data[0].asJsonObject
                    val rate = o.get("fundingRate")?.asString?.toDoubleOrNull() ?: return null
                    val nextTime = o.get("nextFundingTime")?.asString?.toLongOrNull() ?: 0L
                    FundingRateInfo(symbol, rate, nextTime)
                }
            }.getOrNull()
        }

        suspend fun fetchFundingRateRest(symbol: String): FundingRateInfo? = withContext(Dispatchers.IO) {
            val clean = FormatUtils.normalizeSymbol(symbol)
            fetchSingleBinanceFundingSync(clean) ?: fetchSingleOkxFundingSync(clean)
        }

        suspend fun fetchSingleSymbolRest(symbol: String): TickerSnapshot? = withContext(Dispatchers.IO) {
            val clean = FormatUtils.normalizeSymbol(symbol)
            fetchSingleBinanceSync(clean) ?: fetchSingleOkxSync(clean)
        }
    }
}
