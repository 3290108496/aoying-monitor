package com.aoying.monitor.network

import android.content.Context
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.model.AltRadarSignal
import com.aoying.monitor.model.AltSignalReview
import com.aoying.monitor.model.AltStrategyType
import com.aoying.monitor.service.AlertNotifier
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.ln

class AltcoinRadarEngine(
    private val context: Context,
    private val repo: AppRepository
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    // Cooldown map: "SYMBOL|STRATEGY" -> lastAlertEpochMs
    private val alertCooldownMap = ConcurrentHashMap<String, Long>()

    @Volatile
    private var scanning = false

    private data class RawTicker24h(
        val symbol: String,
        val price: Double,
        val chg24hPct: Double,
        val high24h: Double,
        val quoteVol24h: Double
    )

    private data class Candle15m(
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val quoteVol: Double
    )

    suspend fun scanOnce(manualTrigger: Boolean = false): Result<List<AltRadarSignal>> = withContext(Dispatchers.IO) {
        val cfg = repo.altRadarConfig.value
        if (!manualTrigger && !cfg.enabled) return@withContext Result.success(repo.altSignals.value)
        if (scanning) return@withContext Result.success(repo.altSignals.value)

        scanning = true
        repo.updateAltRadarStatus { it.copy(scanning = true, errorMsg = "") }

        try {
            // Stage 1: Fetch full-market 24hr tickers + funding rates (only 2 lightweight REST calls)
            val allTickers = fetchAll24hrTickers()
            if (allTickers.isEmpty()) {
                throw IllegalStateException("币安全市场行情拉取失败，请检查网络/节点")
            }
            val fundingMap = runCatching { fetchAllFundingRates() }.getOrDefault(emptyMap())

            // Update open signal reviews with latest market prices
            val priceMap = allTickers.associate { it.symbol to it.price }
            repo.updateAltReviewsWithPrices(priceMap)

            // Fetch BTC 15m candle to determine market red/green light
            val btcCandles = fetch15mCandles("BTCUSDT", limit = 4)
            val btc15mPct = if (btcCandles.isNotEmpty()) {
                val last = btcCandles.last()
                if (last.open > 0.0) ((last.close - last.open) / last.open) * 100.0 else 0.0
            } else 0.0
            val btcRedLight = btc15mPct <= -1.5

            val minQuoteVol = cfg.minVolume24hMillion.coerceAtLeast(1.0) * 1_000_000.0
            val eligible = allTickers.filter { t ->
                t.symbol.endsWith("USDT") &&
                    !EXCLUDED_SYMBOLS.contains(t.symbol) &&
                    t.quoteVol24h >= minQuoteVol &&
                    t.price > 0.0
            }

            // Pick Top candidates for Stage 2 deep K-line + OI check (max 12 coins -> zero 429 risk)
            val ignitionCandidates = if (cfg.enableIgnition) {
                eligible.filter { it.chg24hPct in -5.0..22.0 }
                    .sortedByDescending { t ->
                        val nearHighBonus = if (t.high24h > 0.0) (t.price / t.high24h) * 20.0 else 0.0
                        val negFundBonus = if ((fundingMap[t.symbol] ?: 0.0) <= -0.02) 8.0 else 0.0
                        val volScore = ln(t.quoteVol24h / 1_000_000.0 + 1.0) * 4.0
                        val momentum = t.chg24hPct.coerceIn(-2.0, 18.0) * 0.9
                        nearHighBonus + negFundBonus + volScore + momentum
                    }
                    .take(7)
            } else emptyList()

            val pullbackCandidates = if (cfg.enablePullback) {
                eligible.filter { t ->
                    val dd = if (t.high24h > 0.0) ((t.high24h - t.price) / t.high24h) * 100.0 else 0.0
                    t.chg24hPct in 5.0..35.0 && dd in 2.5..14.0
                }.sortedByDescending { t ->
                    val dd = ((t.high24h - t.price) / t.high24h) * 100.0
                    val ddFit = 12.0 - kotlin.math.abs(dd - 6.0) * 1.5
                    val volScore = ln(t.quoteVol24h / 1_000_000.0 + 1.0) * 4.0
                    ddFit + volScore
                }.take(7)
            } else emptyList()

            val uniqueCandidates = (ignitionCandidates + pullbackCandidates)
                .distinctBy { it.symbol }
                .take(12)

            val signals = mutableListOf<AltRadarSignal>()
            val now = System.currentTimeMillis()

            // Stage 2: Deep 15m K-line + 15m/1h OI evaluation on Top candidates
            for ((idx, item) in uniqueCandidates.withIndex()) {
                if (idx > 0) delay(100L)
                val candles = runCatching { fetch15mCandles(item.symbol, limit = 16) }.getOrDefault(emptyList())
                if (candles.size < 6) continue

                val oiSeries = runCatching { fetch15mOiSeries(item.symbol, limit = 5) }.getOrDefault(emptyList())
                val oi15mPct = if (oiSeries.size >= 2 && oiSeries[oiSeries.size - 2] > 0.0) {
                    ((oiSeries.last() - oiSeries[oiSeries.size - 2]) / oiSeries[oiSeries.size - 2]) * 100.0
                } else 0.0
                val oi1hPct = if (oiSeries.size >= 2 && oiSeries.first() > 0.0) {
                    ((oiSeries.last() - oiSeries.first()) / oiSeries.first()) * 100.0
                } else oi15mPct

                val fundingPct = fundingMap[item.symbol] ?: 0.0
                val curCandle = candles.last()
                val prevCandle = candles[candles.size - 2]
                val cur15mPct = if (curCandle.open > 0.0) ((curCandle.close - curCandle.open) / curCandle.open) * 100.0 else 0.0
                val avg15mVol = (item.quoteVol24h / 96.0).coerceAtLeast(1.0)
                val volRatio = curCandle.quoteVol / avg15mVol
                val vsBtcPct = cur15mPct - btc15mPct

                // Evaluate Strategy 1: 🚀 主升点火
                if (cfg.enableIgnition && item.chg24hPct in -5.0..22.0) {
                    evaluateIgnition(
                        item, curCandle, cur15mPct, oi15mPct, volRatio, fundingPct, vsBtcPct, now
                    )?.let { signals.add(it) }
                }

                // Evaluate Strategy 2: 🧲 强币回踩接多
                if (cfg.enablePullback && item.chg24hPct in 5.0..35.0) {
                    evaluatePullback(
                        item, candles, curCandle, prevCandle, cur15mPct, oi1hPct, volRatio, fundingPct, vsBtcPct, now
                    )?.let { signals.add(it) }
                }
            }

            val sortedSignals = signals.sortedWith(
                compareByDescending<AltRadarSignal> { it.score }
                    .thenByDescending { it.oiChangePct }
            )

            repo.updateAltSignals(sortedSignals)
            repo.updateAltRadarStatus {
                it.copy(
                    btc15mPct = btc15mPct,
                    btcRedLight = btcRedLight,
                    lastScanAt = now,
                    scannedCount = eligible.size,
                    scanning = false,
                    errorMsg = ""
                )
            }

            // Trigger alerts & review logging for high-score signals
            val threshold = cfg.alertScoreThreshold.coerceIn(55, 95)
            val cooldownMs = cfg.cooldownMinutes.coerceIn(1, 720) * 60_000L
            for (sig in sortedSignals) {
                if (sig.score < threshold) continue
                // Red light blocks ordinary ignition unless strongly outperforming BTC (>= +3%)
                if (cfg.btcRedLightFilter && btcRedLight && sig.strategy == AltStrategyType.IGNITION && sig.vsBtcPct < 3.0) {
                    continue
                }
                val cdKey = "${sig.symbol}|${sig.strategy.name}"
                val lastAt = alertCooldownMap[cdKey] ?: 0L
                if (now - lastAt < cooldownMs) continue

                alertCooldownMap[cdKey] = now
                repo.addAltSignalReview(
                    AltSignalReview(
                        id = now + sig.symbol.hashCode(),
                        symbol = sig.symbol,
                        strategy = sig.strategy,
                        score = sig.score,
                        entryPrice = sig.price,
                        maxHighPrice = sig.price,
                        lastPrice = sig.price,
                        tagsSummary = sig.tags.joinToString(" · "),
                        createdAt = now
                    )
                )

                if (cfg.enabled && cfg.pushAlertEnabled) {
                    val title = "${sig.strategy.label} | ${sig.symbol} (${sig.score}分)"
                    val body = buildString {
                        append("现价：${FormatUtils.formatPrice(sig.price)} USDT (24h ${fmtSigned(sig.change24hPct)}%)")
                        append("\n信号：${sig.tags.joinToString(" · ")}")
                        if (sig.strategy == AltStrategyType.PULLBACK && sig.refStopLossPrice > 0.0) {
                            append("\n参考止损：${FormatUtils.formatPrice(sig.refStopLossPrice)} | 前高：${FormatUtils.formatPrice(sig.refTargetHighPrice)}")
                        }
                        append("\n时间：${FormatUtils.formatTimeShort(now)}")
                    }
                    AlertNotifier.dispatchAlert(
                        context = context,
                        type = "alt_radar",
                        symbol = sig.symbol,
                        title = title,
                        body = body,
                        cgMode = "tv"
                    )
                }
            }

            Result.success(sortedSignals)
        } catch (e: Exception) {
            repo.updateAltRadarStatus {
                it.copy(scanning = false, errorMsg = e.message ?: "扫描失败")
            }
            Result.failure(e)
        } finally {
            scanning = false
        }
    }

    private fun evaluateIgnition(
        item: RawTicker24h,
        cur: Candle15m,
        cur15mPct: Double,
        oi15mPct: Double,
        volRatio: Double,
        fundingPct: Double,
        vsBtcPct: Double,
        now: Long
    ): AltRadarSignal? {
        var score = 0
        val tags = mutableListOf<String>()

        // 1. 15m OI surge (max 35)
        when {
            oi15mPct >= 15.0 -> { score += 35; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= 10.0 -> { score += 25; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= 5.0 -> { score += 15; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= 2.0 -> { score += 8; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
        }

        // 2. 15m volume expansion (max 25)
        when {
            volRatio >= 4.0 -> { score += 25; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
            volRatio >= 2.5 -> { score += 15; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
            volRatio >= 1.8 -> { score += 8; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
        }

        // 3. Relative strength vs BTC (max 20)
        when {
            vsBtcPct >= 4.0 -> { score += 20; tags.add("强于BTC+${String.format(Locale.US, "%.1f", vsBtcPct)}%") }
            vsBtcPct >= 2.0 -> { score += 12; tags.add("强于BTC+${String.format(Locale.US, "%.1f", vsBtcPct)}%") }
            vsBtcPct >= 1.0 -> { score += 6 }
        }

        // 4. Clean bullish breakout candle (max 10)
        val upperWickPct = if (cur.close > 0.0) ((cur.high - cur.close) / cur.close) * 100.0 else 99.0
        if (cur15mPct in 1.2..8.5 && upperWickPct < 1.2) {
            score += 10
            tags.add("实体突破")
        }

        // 5. Negative funding squeeze fuel (max 10)
        when {
            fundingPct <= -0.05 -> { score += 10; tags.add("资费${String.format(Locale.US, "%.3f", fundingPct)}%") }
            fundingPct <= -0.02 -> { score += 5; tags.add("负资费") }
        }

        if (score < 60) return null
        return AltRadarSignal(
            symbol = item.symbol,
            strategy = AltStrategyType.IGNITION,
            score = score.coerceAtMost(100),
            price = item.price,
            change24hPct = item.chg24hPct,
            change15mPct = cur15mPct,
            oiChangePct = oi15mPct,
            volRatio = volRatio,
            fundingRatePct = fundingPct,
            vsBtcPct = vsBtcPct,
            tags = tags.ifEmpty { listOf("资金异动") },
            updatedAt = now
        )
    }

    private fun evaluatePullback(
        item: RawTicker24h,
        candles: List<Candle15m>,
        cur: Candle15m,
        prev: Candle15m,
        cur15mPct: Double,
        oi1hPct: Double,
        volRatio: Double,
        fundingPct: Double,
        vsBtcPct: Double,
        now: Long
    ): AltRadarSignal? {
        val high4h = candles.maxOfOrNull { it.high } ?: return null
        if (high4h <= 0.0) return null
        val pullbackPct = ((high4h - item.price) / high4h) * 100.0
        if (pullbackPct !in 3.5..9.5) return null

        // Must show stabilization (not free-falling far below previous candle low)
        if (cur.close < prev.low * 0.992) return null

        var score = 0
        val tags = mutableListOf<String>()

        // 1. Golden pullback depth (max 30)
        if (pullbackPct in 4.0..8.0) {
            score += 30
        } else {
            score += 18
        }
        tags.add("回踩-${String.format(Locale.US, "%.1f", pullbackPct)}%")

        // 2. 1h OI held/increased (whales didn't exit) (max 30)
        when {
            oi1hPct >= 0.0 -> { score += 30; tags.add("OI锁仓+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
            oi1hPct >= -2.0 -> { score += 18; tags.add("OI稳${String.format(Locale.US, "%.1f", oi1hPct)}%") }
            oi1hPct >= -4.0 -> { score += 8 }
        }

        // 3. Volume contraction on pullback vs pump peak volume (max 20)
        val peakIdx = candles.indices.maxByOrNull { candles[it].high } ?: 0
        val pumpStart = (peakIdx - 2).coerceAtLeast(0)
        val pumpAvgVol = candles.subList(pumpStart, peakIdx + 1).map { it.quoteVol }.average().coerceAtLeast(1.0)
        val pullbackAvgVol = (cur.quoteVol + prev.quoteVol) / 2.0
        val shrinkRatio = pullbackAvgVol / pumpAvgVol
        when {
            shrinkRatio < 0.60 -> { score += 20; tags.add("缩量洗盘") }
            shrinkRatio < 0.80 -> { score += 10; tags.add("量能收敛") }
        }

        // 4. Stabilization green candle / bounce (max 10)
        val bounceFromLowPct = if (cur.low > 0.0) ((cur.close - cur.low) / cur.low) * 100.0 else 0.0
        if (cur.close >= cur.open || bounceFromLowPct >= 0.6) {
            score += 10
            tags.add("止跌企稳")
        }

        // 5. Healthy funding (max 10)
        when {
            fundingPct <= 0.0 -> { score += 10; tags.add("资费健康") }
            fundingPct <= 0.01 -> { score += 5 }
        }

        if (score < 60) return null

        val recentLow = candles.takeLast(4).minOfOrNull { it.low } ?: cur.low
        val refStopLoss = recentLow * 0.99
        return AltRadarSignal(
            symbol = item.symbol,
            strategy = AltStrategyType.PULLBACK,
            score = score.coerceAtMost(100),
            price = item.price,
            change24hPct = item.chg24hPct,
            change15mPct = cur15mPct,
            oiChangePct = oi1hPct,
            volRatio = volRatio,
            fundingRatePct = fundingPct,
            vsBtcPct = vsBtcPct,
            pullbackFromHighPct = pullbackPct,
            refStopLossPrice = refStopLoss,
            refTargetHighPrice = high4h,
            tags = tags,
            updatedAt = now
        )
    }

    private fun fetchAll24hrTickers(): List<RawTicker24h> {
        val req = Request.Builder().url("https://fapi.binance.com/fapi/v1/ticker/24hr").get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
            val out = ArrayList<RawTicker24h>(arr.size())
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString ?: continue
                val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
                val chg = o.get("priceChangePercent")?.asString?.toDoubleOrNull() ?: 0.0
                val high = o.get("highPrice")?.asString?.toDoubleOrNull() ?: price
                val qVol = o.get("quoteVolume")?.asString?.toDoubleOrNull() ?: 0.0
                out.add(RawTicker24h(sym, price, chg, high, qVol))
            }
            return out
        }
    }

    private fun fetchAllFundingRates(): Map<String, Double> {
        val req = Request.Builder().url("https://fapi.binance.com/fapi/v1/premiumIndex").get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyMap()
            val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
            val map = HashMap<String, Double>(arr.size())
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString ?: continue
                val rate = o.get("lastFundingRate")?.asString?.toDoubleOrNull() ?: continue
                map[sym] = rate * 100.0
            }
            return map
        }
    }

    private fun fetch15mCandles(symbol: String, limit: Int): List<Candle15m> {
        val url = "https://fapi.binance.com/fapi/v1/klines?symbol=$symbol&interval=15m&limit=$limit"
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
            val out = ArrayList<Candle15m>(arr.size())
            for (el in arr) {
                if (!el.isJsonArray) continue
                val k = el.asJsonArray
                if (k.size() < 8) continue
                val open = k[1].asString.toDoubleOrNull() ?: continue
                val high = k[2].asString.toDoubleOrNull() ?: continue
                val low = k[3].asString.toDoubleOrNull() ?: continue
                val close = k[4].asString.toDoubleOrNull() ?: continue
                val qVol = k[7].asString.toDoubleOrNull() ?: 0.0
                out.add(Candle15m(open, high, low, close, qVol))
            }
            return out
        }
    }

    private fun fetch15mOiSeries(symbol: String, limit: Int): List<Double> {
        val url = "https://fapi.binance.com/futures/data/openInterestHist?symbol=$symbol&period=15m&limit=$limit"
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
            val out = ArrayList<Double>(arr.size())
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val v = o.get("sumOpenInterestValue")?.asString?.toDoubleOrNull()
                    ?: o.get("sumOpenInterest")?.asString?.toDoubleOrNull()
                    ?: continue
                out.add(v)
            }
            return out
        }
    }

    private fun fmtSigned(v: Double): String {
        val s = if (v >= 0.0) "+" else ""
        return "$s${String.format(Locale.US, "%.2f", v)}"
    }

    companion object {
        private const val ALERT_COOLDOWN_MS = 30 * 60_000L
        private val EXCLUDED_SYMBOLS = setOf(
            "BTCUSDT", "ETHUSDT", "USDCUSDT", "FDUSDUSDT", "BUSDUSDT",
            "TUSDUSDT", "USDPUSDT", "BTCDOMUSDT", "DEFIUSDT"
        )
    }
}
