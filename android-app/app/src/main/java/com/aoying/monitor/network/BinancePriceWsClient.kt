package com.aoying.monitor.network

import android.content.Context
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.model.AlertCondition
import com.aoying.monitor.model.RepeatMode
import com.aoying.monitor.model.TickerSnapshot
import com.aoying.monitor.service.AlertNotifier
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class BinancePriceWsClient(
    private val context: Context,
    private val repo: AppRepository,
    private val scope: CoroutineScope
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    @Volatile
    private var active = false
    private var retryCount = 0

    // Rolling 60s history for SPIKE detection: symbol -> deque of (timestampMs, price)
    private val priceWindows = ConcurrentHashMap<String, ArrayDeque<Pair<Long, Double>>>()

    fun start() {
        if (active) return
        active = true
        retryCount = 0
        connectInternal()
    }

    fun stop() {
        active = false
        reconnectJob?.cancel()
        reconnectJob = null
        webSocket?.close(1000, "stopped")
        webSocket = null
        repo.updateRuntimeStatus { it.copy(wsConnected = false) }
    }

    private fun connectInternal() {
        if (!active) return
        val req = Request.Builder()
            .url(WS_URL)
            .build()

        webSocket?.cancel()
        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                retryCount = 0
                repo.updateRuntimeStatus { it.copy(wsConnected = true, lastWsTickAt = System.currentTimeMillis()) }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleTickFrame(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                repo.updateRuntimeStatus { it.copy(wsConnected = false) }
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                repo.updateRuntimeStatus { it.copy(wsConnected = false) }
                if (active) scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!active) return
        reconnectJob?.cancel()
        retryCount = (retryCount + 1).coerceAtMost(6)
        val delayMs = (2000L * retryCount).coerceAtMost(15_000L)
        reconnectJob = scope.launch {
            delay(delayMs)
            connectInternal()
        }
    }

    private fun handleTickFrame(rawJson: String) {
        val now = System.currentTimeMillis()
        val parsed = runCatching { JsonParser.parseString(rawJson) }.getOrNull() ?: return
        if (!parsed.isJsonArray) return

        val batch = HashMap<String, TickerSnapshot>(64)
        val alerts = repo.alerts.value
        val activeSpikeSymbols = alerts
            .filter { it.enabled && it.condition == AlertCondition.SPIKE }
            .map { it.symbol }
            .toHashSet()

        for (el in parsed.asJsonArray) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val sym = obj.get("s")?.asString ?: continue
            if (!sym.endsWith("USDT") && !sym.endsWith("USDC")) continue
            val price = obj.get("c")?.asString?.toDoubleOrNull() ?: continue
            val open24h = obj.get("o")?.asString?.toDoubleOrNull() ?: price
            val chgPct = if (open24h > 0.0) ((price - open24h) / open24h) * 100.0 else 0.0

            batch[sym] = TickerSnapshot(
                symbol = sym,
                price = price,
                openPrice24h = open24h,
                changePercent24h = chgPct,
                updatedAt = now
            )

            if (activeSpikeSymbols.contains(sym)) {
                val deque = priceWindows.getOrPut(sym) { ArrayDeque() }
                synchronized(deque) {
                    deque.addLast(now to price)
                    while (deque.isNotEmpty() && now - deque.first().first > SPIKE_WINDOW_MS) {
                        deque.removeFirst()
                    }
                }
            }
        }

        if (batch.isNotEmpty()) {
            repo.updateTickers(batch)
            repo.updateRuntimeStatus { it.copy(wsConnected = true, lastWsTickAt = now) }
            evaluateAlerts(batch, now)
        }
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
            append("最新现价：${FormatUtils.formatPrice(ticker.price)} USDT ($chgSign${String.format("%.2f", ticker.changePercent24h)}%)")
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
        val title = "⚡ $symbol 1分钟$dir $sign${String.format("%.2f", movePct)}%"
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

    companion object {
        private const val WS_URL = "wss://fstream.binance.com/ws/!miniTicker@arr"
        private const val SPIKE_WINDOW_MS = 60_000L
        private const val COOLDOWN_5M_MS = 5 * 60_000L
    }
}
