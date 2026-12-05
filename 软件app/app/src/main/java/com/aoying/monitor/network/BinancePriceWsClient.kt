package com.aoying.monitor.network

import android.content.Context
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.model.AlertCondition
import com.aoying.monitor.model.AlertExchange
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
    private var multiExchangeJob: Job? = null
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

        // 4. On-demand multi-exchange polling loop (OKX / Gate / Bybit / Bitget) only when active alerts use them
        multiExchangeJob?.cancel()
        multiExchangeJob = scope.launch {
            while (isActive && active) {
                pollNonBinanceAlertExchanges()
                delay(3_000L)
            }
        }
    }

    /**
     * Called directly from Doze-piercing AlarmManager wakeup so price alerts (Binance + OKX/Gate/Bybit/Bitget)
     * never stall during deep screen-off sleep even if WebSocket or coroutine delay() was throttled.
     */
    suspend fun forceAlarmRefreshAndEvaluate() {
        if (!repo.settings.value.monitoringEnabled) return
        if (!active) start()
        val now = System.currentTimeMillis()
        val wsSilentMs = if (lastWsMessageAt == 0L) Long.MAX_VALUE else now - lastWsMessageAt
        if (wsSilentMs > 4_000L) {
            fetchAndApplyRestFallback(fullMarketFirst = repo.tickers.value.isEmpty())
            if (wsSilentMs > 10_000L) {
                wsUrlIndex = (wsUrlIndex + 1) % WS_URLS.size
                connectInternal()
            }
        }
        pollNonBinanceAlertExchanges()
    }

    fun stop() {
        active = false
        reconnectJob?.cancel()
        reconnectJob = null
        fallbackJob?.cancel()
        fallbackJob = null
        multiExchangeJob?.cancel()
        multiExchangeJob = null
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
            // Patch any Binance-only altcoins from active alerts that OKX does not list
            val merged = HashMap(okxBatch)
            val missingBinanceAlerts = repo.alerts.value
                .filter { it.enabled && it.exchange == AlertExchange.BINANCE }
                .map { it.symbol.uppercase(Locale.US) }
                .distinct()
                .filter { sym -> findInBatch(merged, sym) == null }
            for (sym in missingBinanceAlerts) {
                fetchSingleBinanceSync(sym)?.let { merged[sym] = it }
            }
            applyBatch(merged, now, "OKX 合约备用源")
            return
        }

        if (now - lastAnyTickAt > 12_000L) {
            repo.updateRuntimeStatus {
                it.copy(wsConnected = false, priceFeedSource = "行情拉取失败，请检查节点/网络")
            }
        }
    }

    private suspend fun pollNonBinanceAlertExchanges() {
        val alerts = repo.alerts.value.filter { it.exchange != AlertExchange.BINANCE }
        if (alerts.isEmpty()) return
        val grouped = alerts.groupBy { it.exchange }
        val now = System.currentTimeMillis()
        for ((exchange, exAlerts) in grouped) {
            val batch = runCatching {
                when (exchange) {
                    AlertExchange.OKX -> fetchOkxAllSwapTickersRest()
                    AlertExchange.GATE -> fetchGateAllSwapTickersRest()
                    AlertExchange.BYBIT -> fetchBybitAllLinearTickersRest()
                    AlertExchange.BITGET -> fetchBitgetAllFuturesTickersRest()
                    AlertExchange.BINANCE -> emptyMap()
                }
            }.getOrDefault(emptyMap())
            val mutable = HashMap(batch)
            for (a in exAlerts) {
                if (findInBatch(mutable, a.symbol) == null) {
                    fetchSingleExchangeSync(exchange, a.symbol)?.let { mutable[a.symbol.uppercase(Locale.US)] = it }
                }
            }
            if (mutable.isNotEmpty()) {
                repo.updateExchangeTickers(exchange, mutable)
                updateSpikeWindows(exchange, mutable, now)
                evaluateAlertsForExchange(exchange, mutable, now)
            }
        }
    }

    private fun collectWatchedSymbols(): Set<String> {
        val set = LinkedHashSet<String>()
        set.addAll(DEFAULT_SYMBOLS)
        repo.alerts.value.filter { it.exchange == AlertExchange.BINANCE }.forEach { set.add(it.symbol.uppercase(Locale.US)) }
        repo.positions.value.forEach { set.add(it.symbol.uppercase(Locale.US)) }
        return set
    }

    private fun applyBatch(batch: Map<String, TickerSnapshot>, now: Long, sourceLabel: String) {
        lastAnyTickAt = now
        repo.updateTickers(batch)
        repo.updateRuntimeStatus {
            it.copy(
                wsConnected = true,
                priceFeedSource = sourceLabel,
                lastWsTickAt = now
            )
        }
        updateSpikeWindows(AlertExchange.BINANCE, batch, now)
        evaluateAlertsForExchange(AlertExchange.BINANCE, batch, now)
    }

    private fun updateSpikeWindows(exchange: AlertExchange, batch: Map<String, TickerSnapshot>, now: Long) {
        val activeSpikeSymbols = repo.alerts.value
            .filter { it.enabled && it.exchange == exchange && it.condition == AlertCondition.SPIKE }
            .map { it.symbol.uppercase(Locale.US) }
            .toHashSet()
        for (sym in activeSpikeSymbols) {
            val snap = findInBatch(batch, sym) ?: continue
            val key = "${exchange.name}:$sym"
            val deque = priceWindows.getOrPut(key) { ArrayDeque() }
            synchronized(deque) {
                deque.addLast(now to snap.price)
                while (deque.isNotEmpty() && now - deque.first().first > SPIKE_WINDOW_MS) {
                    deque.removeFirst()
                }
            }
        }
    }

    private fun findInBatch(batch: Map<String, TickerSnapshot>, rawSymbol: String): TickerSnapshot? {
        val sym = rawSymbol.uppercase(Locale.US)
        batch[sym]?.let { return it }
        return if (sym.startsWith("1000")) {
            batch[sym.removePrefix("1000")]
        } else {
            batch["1000$sym"]
        }
    }

    private fun evaluateAlertsForExchange(exchange: AlertExchange, batch: Map<String, TickerSnapshot>, now: Long) {
        if (!repo.settings.value.monitoringEnabled) return
        val alerts = repo.alerts.value
        if (alerts.isEmpty()) return

        for (alert in alerts) {
            if (!alert.enabled || alert.exchange != exchange) continue
            val ticker = findInBatch(batch, alert.symbol) ?: continue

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
                        firePriceAlert(alert.id, exchange, alert.symbol, "突破", alert.targetValue, ticker, alert.note, alert.repeatMode, now)
                    }
                }
                AlertCondition.LTE -> {
                    if (ticker.price <= alert.targetValue) {
                        firePriceAlert(alert.id, exchange, alert.symbol, "跌破", alert.targetValue, ticker, alert.note, alert.repeatMode, now)
                    }
                }
                AlertCondition.SPIKE -> {
                    val key = "${exchange.name}:${alert.symbol.uppercase(Locale.US)}"
                    val deque = priceWindows[key] ?: continue
                    val refPrice = synchronized(deque) {
                        if (deque.size < 2) return@synchronized null
                        deque.first().second
                    } ?: continue
                    if (refPrice <= 0.0) continue
                    val movePct = ((ticker.price - refPrice) / refPrice) * 100.0
                    if (abs(movePct) >= alert.targetValue) {
                        fireSpikeAlert(alert.id, exchange, alert.symbol, movePct, ticker, alert.note, alert.repeatMode, now)
                    }
                }
            }
        }
    }

    private fun firePriceAlert(
        alertId: Long,
        exchange: AlertExchange,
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
        val title = "🎯 [${exchange.shortLabel}] $symbol 已$verb ${FormatUtils.formatPrice(target)}"
        val body = buildString {
            append("交易所：${exchange.label}")
            append("\n最新现价：${FormatUtils.formatPrice(ticker.price)} USDT ($chgSign${String.format(Locale.US, "%.2f", ticker.changePercent24h)}%)")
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
        exchange: AlertExchange,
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
        val title = "⚡ [${exchange.shortLabel}] $symbol 1分钟$dir $sign${String.format(Locale.US, "%.2f", movePct)}%"
        val body = buildString {
            append("交易所：${exchange.label}")
            append("\n当前现价：${FormatUtils.formatPrice(ticker.price)} USDT")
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

        private fun fetchGateAllSwapTickersRest(): Map<String, TickerSnapshot> {
            val req = Request.Builder().url("https://api.gateio.ws/api/v4/futures/usdt/tickers").get().build()
            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyMap()
                val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
                val now = System.currentTimeMillis()
                val out = HashMap<String, TickerSnapshot>(arr.size())
                for (el in arr) {
                    if (!el.isJsonObject) continue
                    val o = el.asJsonObject
                    val contract = o.get("contract")?.asString ?: continue
                    if (!contract.endsWith("_USDT")) continue
                    val sym = contract.replace("_", "").uppercase(Locale.US)
                    val price = o.get("last")?.asString?.toDoubleOrNull() ?: continue
                    val pct = o.get("change_percentage")?.asString?.toDoubleOrNull() ?: 0.0
                    val open = if (pct != -100.0) price / (1.0 + pct / 100.0) else price
                    out[sym] = TickerSnapshot(sym, price, open, pct, now)
                }
                return out
            }
        }

        private fun fetchSingleGateSync(symbol: String): TickerSnapshot? {
            val base = FormatUtils.extractBaseAsset(symbol)
            val url = "https://api.gateio.ws/api/v4/futures/usdt/tickers?contract=${base}_USDT"
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                restClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
                    if (arr.size() == 0) return null
                    val o = arr[0].asJsonObject
                    val price = o.get("last")?.asString?.toDoubleOrNull() ?: return null
                    val pct = o.get("change_percentage")?.asString?.toDoubleOrNull() ?: 0.0
                    val open = if (pct != -100.0) price / (1.0 + pct / 100.0) else price
                    TickerSnapshot(symbol, price, open, pct, System.currentTimeMillis())
                }
            }.getOrNull()
        }

        private fun fetchBybitAllLinearTickersRest(): Map<String, TickerSnapshot> {
            val req = Request.Builder().url("https://api.bybit.com/v5/market/tickers?category=linear").get().build()
            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyMap()
                val list = JsonParser.parseString(resp.body?.string().orEmpty())
                    .asJsonObject.getAsJsonObject("result")?.getAsJsonArray("list") ?: return emptyMap()
                val now = System.currentTimeMillis()
                val out = HashMap<String, TickerSnapshot>(list.size())
                for (el in list) {
                    if (!el.isJsonObject) continue
                    val o = el.asJsonObject
                    val sym = o.get("symbol")?.asString?.uppercase(Locale.US) ?: continue
                    if (!sym.endsWith("USDT")) continue
                    val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
                    val pct = (o.get("price24hPcnt")?.asString?.toDoubleOrNull() ?: 0.0) * 100.0
                    val open = o.get("prevPrice24h")?.asString?.toDoubleOrNull() ?: price
                    out[sym] = TickerSnapshot(sym, price, open, pct, now)
                }
                return out
            }
        }

        private fun fetchSingleBybitSync(symbol: String): TickerSnapshot? {
            val url = "https://api.bybit.com/v5/market/tickers?category=linear&symbol=$symbol"
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                restClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val list = JsonParser.parseString(resp.body?.string().orEmpty())
                        .asJsonObject.getAsJsonObject("result")?.getAsJsonArray("list") ?: return null
                    if (list.size() == 0) return null
                    val o = list[0].asJsonObject
                    val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: return null
                    val pct = (o.get("price24hPcnt")?.asString?.toDoubleOrNull() ?: 0.0) * 100.0
                    val open = o.get("prevPrice24h")?.asString?.toDoubleOrNull() ?: price
                    TickerSnapshot(symbol, price, open, pct, System.currentTimeMillis())
                }
            }.getOrNull()
        }

        private fun fetchBitgetAllFuturesTickersRest(): Map<String, TickerSnapshot> {
            val req = Request.Builder().url("https://api.bitget.com/api/v2/mix/market/tickers?productType=USDT-FUTURES").get().build()
            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyMap()
                val data = JsonParser.parseString(resp.body?.string().orEmpty())
                    .asJsonObject.getAsJsonArray("data") ?: return emptyMap()
                val now = System.currentTimeMillis()
                val out = HashMap<String, TickerSnapshot>(data.size())
                for (el in data) {
                    if (!el.isJsonObject) continue
                    val o = el.asJsonObject
                    val sym = o.get("symbol")?.asString?.uppercase(Locale.US) ?: continue
                    if (!sym.endsWith("USDT")) continue
                    val price = o.get("lastPr")?.asString?.toDoubleOrNull() ?: continue
                    val pct = (o.get("change24h")?.asString?.toDoubleOrNull() ?: 0.0) * 100.0
                    val open = o.get("open24h")?.asString?.toDoubleOrNull() ?: price
                    out[sym] = TickerSnapshot(sym, price, open, pct, now)
                }
                return out
            }
        }

        private fun fetchSingleBitgetSync(symbol: String): TickerSnapshot? {
            val url = "https://api.bitget.com/api/v2/mix/market/ticker?symbol=$symbol&productType=USDT-FUTURES"
            val req = Request.Builder().url(url).get().build()
            return runCatching {
                restClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val data = JsonParser.parseString(resp.body?.string().orEmpty())
                        .asJsonObject.getAsJsonArray("data") ?: return null
                    if (data.size() == 0) return null
                    val o = data[0].asJsonObject
                    val price = o.get("lastPr")?.asString?.toDoubleOrNull() ?: return null
                    val pct = (o.get("change24h")?.asString?.toDoubleOrNull() ?: 0.0) * 100.0
                    val open = o.get("open24h")?.asString?.toDoubleOrNull() ?: price
                    TickerSnapshot(symbol, price, open, pct, System.currentTimeMillis())
                }
            }.getOrNull()
        }

        private fun fetchSingleExchangeSync(exchange: AlertExchange, rawSymbol: String): TickerSnapshot? {
            val sym = FormatUtils.normalizeSymbol(rawSymbol)
            val alt = if (sym.startsWith("1000")) sym.removePrefix("1000") else "1000$sym"
            return when (exchange) {
                AlertExchange.BINANCE -> fetchSingleBinanceSync(sym) ?: fetchSingleBinanceSync(alt)
                AlertExchange.OKX -> fetchSingleOkxSync(sym) ?: fetchSingleOkxSync(alt)
                AlertExchange.GATE -> fetchSingleGateSync(sym) ?: fetchSingleGateSync(alt)
                AlertExchange.BYBIT -> fetchSingleBybitSync(sym) ?: fetchSingleBybitSync(alt)
                AlertExchange.BITGET -> fetchSingleBitgetSync(sym) ?: fetchSingleBitgetSync(alt)
            }
        }

        suspend fun fetchSingleExchangeSymbolRest(exchange: AlertExchange, symbol: String): TickerSnapshot? =
            withContext(Dispatchers.IO) {
                fetchSingleExchangeSync(exchange, symbol)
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
