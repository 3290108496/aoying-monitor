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
import kotlin.math.abs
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

    // Liquidity persistence memory: "SYMBOL|BID|bucket" -> consecutive rounds observed
    private val liquidityMemoryMap = ConcurrentHashMap<String, Int>()

    @Volatile
    private var scanning = false

    private data class RawTicker24h(
        val symbol: String,
        val price: Double,
        val chg24hPct: Double,
        val high24h: Double,
        val quoteVol24h: Double
    )

    private data class Candle(
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val quoteVol: Double,
        val takerBuyQuoteVol: Double
    ) {
        val takerBuyRatio: Double
            get() = if (quoteVol > 0.0) (takerBuyQuoteVol / quoteVol).coerceIn(0.0, 1.0) else 0.5
    }

    private data class LiquiditySnapshot(
        val nearBidUsd: Double,
        val nearAskUsd: Double,
        val bidAskRatio: Double,
        val topBidWallPrice: Double,
        val topBidWallUsd: Double,
        val topBidPersistent: Boolean,
        val topAskWallPrice: Double,
        val topAskWallUsd: Double,
        val topAskPersistent: Boolean
    )

    private data class LiquidationAnalysis(
        val sweptLongLiq: Boolean,
        val nearbyLongLiqDanger: Boolean,
        val nearbyLongLiqPrice: Double,
        val shortLiqMagnetLow: Double,
        val shortLiqMagnetHigh: Double,
        val shortFuelStrong: Boolean,
        val summary: String
    )

    private data class StructureAnalysis(
        val supportPrice: Double,
        val supportLabel: String,
        val resistancePrice: Double,
        val resistanceLabel: String,
        val ema20_1h: Double,
        val fib382: Double,
        val fib500: Double,
        val fib618: Double
    )

    suspend fun scanOnce(manualTrigger: Boolean = false): Result<List<AltRadarSignal>> = withContext(Dispatchers.IO) {
        val cfg = repo.altRadarConfig.value
        if (!manualTrigger && !cfg.enabled) return@withContext Result.success(repo.altSignals.value)
        if (scanning) return@withContext Result.success(repo.altSignals.value)

        scanning = true
        repo.updateAltRadarStatus { it.copy(scanning = true, errorMsg = "") }

        try {
            // Stage 1: Full-market 24hr tickers + funding rates
            val allTickers = fetchAll24hrTickers()
            if (allTickers.isEmpty()) {
                throw IllegalStateException("币安全市场行情拉取失败，请检查网络/节点")
            }
            val fundingMap = runCatching { fetchAllFundingRates() }.getOrDefault(emptyMap())

            // Update open signal reviews with latest prices
            val priceMap = allTickers.associate { it.symbol to it.price }
            repo.updateAltReviewsWithPrices(priceMap)

            // BTC 15m red/green light
            val btcCandles = fetchCandles("BTCUSDT", interval = "15m", limit = 4)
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

            // Pick Top candidates for Stage 2 deep analysis (max 10 coins -> zero 429 risk)
            val ignitionCandidates = if (cfg.enableIgnition) {
                eligible.filter { it.chg24hPct in -5.0..22.0 }
                    .sortedByDescending { t ->
                        val nearHighBonus = if (t.high24h > 0.0) (t.price / t.high24h) * 20.0 else 0.0
                        val negFundBonus = if ((fundingMap[t.symbol] ?: 0.0) <= -0.02) 8.0 else 0.0
                        val volScore = ln(t.quoteVol24h / 1_000_000.0 + 1.0) * 4.0
                        val momentum = t.chg24hPct.coerceIn(-2.0, 18.0) * 0.9
                        nearHighBonus + negFundBonus + volScore + momentum
                    }
                    .take(6)
            } else emptyList()

            val pullbackCandidates = if (cfg.enablePullback) {
                eligible.filter { t ->
                    val dd = if (t.high24h > 0.0) ((t.high24h - t.price) / t.high24h) * 100.0 else 0.0
                    t.chg24hPct in 5.0..40.0 && dd in 2.0..15.0
                }.sortedByDescending { t ->
                    val dd = ((t.high24h - t.price) / t.high24h) * 100.0
                    val ddFit = 12.0 - abs(dd - 6.0) * 1.4
                    val volScore = ln(t.quoteVol24h / 1_000_000.0 + 1.0) * 4.0
                    ddFit + volScore
                }.take(6)
            } else emptyList()

            val uniqueCandidates = (ignitionCandidates + pullbackCandidates)
                .distinctBy { it.symbol }
                .take(10)

            val signals = mutableListOf<AltRadarSignal>()
            val now = System.currentTimeMillis()

            // Stage 2: Deep 15m + 1h(72) K-line + 500-level Orderbook Liquidity + OI + Liquidation Cluster
            for ((idx, item) in uniqueCandidates.withIndex()) {
                if (idx > 0) delay(90L)
                val candles15m = runCatching { fetchCandles(item.symbol, "15m", 16) }.getOrDefault(emptyList())
                if (candles15m.size < 6) continue

                val candles1h = runCatching { fetchCandles(item.symbol, "1h", 72) }.getOrDefault(emptyList())
                val oiSeries = runCatching { fetch15mOiSeries(item.symbol, limit = 5) }.getOrDefault(emptyList())
                val depthSnap = runCatching { fetchLiquiditySnapshot(item.symbol, item.price) }.getOrNull()

                val oi15mPct = if (oiSeries.size >= 2 && oiSeries[oiSeries.size - 2] > 0.0) {
                    ((oiSeries.last() - oiSeries[oiSeries.size - 2]) / oiSeries[oiSeries.size - 2]) * 100.0
                } else 0.0
                val oi1hPct = if (oiSeries.size >= 2 && oiSeries.first() > 0.0) {
                    ((oiSeries.last() - oiSeries.first()) / oiSeries.first()) * 100.0
                } else oi15mPct

                val fundingPct = fundingMap[item.symbol] ?: 0.0
                val curCandle = candles15m.last()
                val prevCandle = candles15m[candles15m.size - 2]
                val cur15mPct = if (curCandle.open > 0.0) ((curCandle.close - curCandle.open) / curCandle.open) * 100.0 else 0.0
                val avg15mVol = (item.quoteVol24h / 96.0).coerceAtLeast(1.0)
                val volRatio = curCandle.quoteVol / avg15mVol
                val vsBtcPct = cur15mPct - btc15mPct
                val takerBuyPct = curCandle.takerBuyRatio * 100.0

                val structure = analyzeStructure(item.price, candles1h, candles15m)
                val liqAnalysis = analyzeLiquidationClusters(item.price, candles1h, candles15m, fundingPct)

                // Strategy 1: 🚀 主升点火
                if (cfg.enableIgnition && item.chg24hPct in -5.0..22.0) {
                    evaluateIgnition(
                        item, curCandle, cur15mPct, oi15mPct, volRatio, fundingPct, vsBtcPct,
                        takerBuyPct, depthSnap, liqAnalysis, structure, now
                    )?.let { signals.add(it) }
                }

                // Strategy 2: 🧲 强币回踩接多（支撑/压力 + 500档流动性池 + 爆仓热力 + 盈亏比≥1.8）
                if (cfg.enablePullback && item.chg24hPct in 5.0..40.0) {
                    evaluatePullback(
                        item, candles15m, curCandle, prevCandle, cur15mPct, oi1hPct, volRatio,
                        fundingPct, vsBtcPct, takerBuyPct, structure, depthSnap, liqAnalysis, now
                    )?.let { signals.add(it) }
                }
            }

            val sortedSignals = signals.sortedWith(
                compareByDescending<AltRadarSignal> { it.score }
                    .thenByDescending { it.riskRewardRatio }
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

            // Trigger per-strategy alerts & review logging
            val threshold = cfg.alertScoreThreshold.coerceIn(55, 95)
            val cooldownMs = cfg.cooldownMinutes.coerceIn(1, 720) * 60_000L
            for (sig in sortedSignals) {
                if (sig.score < threshold) continue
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
                    val alertType = if (sig.strategy == AltStrategyType.IGNITION) "alt_ignition" else "alt_pullback"
                    val title = "${sig.strategy.label} | ${sig.symbol} (${sig.score}分)"
                    val body = buildString {
                        append("现价：${FormatUtils.formatPrice(sig.price)} USDT (24h ${fmtSigned(sig.change24hPct)}%)")
                        append("\n信号：${sig.tags.joinToString(" · ")}")
                        if (sig.supportPrice > 0.0 && sig.resistancePrice > 0.0) {
                            append("\n支撑：${FormatUtils.formatPrice(sig.supportPrice)}(${sig.supportLabel}) | 压力：${FormatUtils.formatPrice(sig.resistancePrice)}(${sig.resistanceLabel})")
                        }
                        if (sig.refStopLossPrice > 0.0 && sig.riskRewardRatio > 0.0) {
                            append("\n止损：${FormatUtils.formatPrice(sig.refStopLossPrice)} | 盈亏比 1:${String.format(Locale.US, "%.1f", sig.riskRewardRatio)}")
                        }
                        if (sig.liquiditySummary.isNotBlank()) {
                            append("\n盘口：${sig.liquiditySummary}")
                        }
                        if (sig.liquidationSummary.isNotBlank()) {
                            append("\n爆仓：${sig.liquidationSummary}")
                        }
                        append("\n时间：${FormatUtils.formatTimeShort(now)}")
                    }
                    AlertNotifier.dispatchAlert(
                        context = context,
                        type = alertType,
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
        cur: Candle,
        cur15mPct: Double,
        oi15mPct: Double,
        volRatio: Double,
        fundingPct: Double,
        vsBtcPct: Double,
        takerBuyPct: Double,
        depth: LiquiditySnapshot?,
        liq: LiquidationAnalysis,
        structure: StructureAnalysis,
        now: Long
    ): AltRadarSignal? {
        var score = 0
        val tags = mutableListOf<String>()

        when {
            oi15mPct >= 15.0 -> { score += 30; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= 10.0 -> { score += 22; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= 5.0 -> { score += 14; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= 2.0 -> { score += 7; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
        }

        when {
            volRatio >= 4.0 -> { score += 22; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
            volRatio >= 2.5 -> { score += 14; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
            volRatio >= 1.8 -> { score += 7; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
        }

        if (vsBtcPct >= 3.0) {
            score += 14
            tags.add("强于BTC+${String.format(Locale.US, "%.1f", vsBtcPct)}%")
        } else if (vsBtcPct >= 1.5) {
            score += 8
            tags.add("抗跌+${String.format(Locale.US, "%.1f", vsBtcPct)}%")
        }

        val nearHighRatio = if (item.high24h > 0.0) item.price / item.high24h else 0.0
        if (nearHighRatio >= 0.985 && cur.close > cur.open) {
            score += 10
            tags.add("突破前高")
        }

        when {
            fundingPct <= -0.05 -> { score += 10; tags.add("负资费逼空") }
            fundingPct <= 0.01 -> { score += 5; tags.add("资费健康") }
        }

        if (takerBuyPct >= 56.0) {
            score += 8
            tags.add("主动买${takerBuyPct.toInt()}%")
        } else if (takerBuyPct < 45.0) {
            score -= 8
        }

        if (liq.shortFuelStrong) {
            score += 6
            tags.add("空头燃料足")
        }

        if (score < 60 || cur15mPct < 0.8) return null

        val liqText = buildLiquiditySummary(depth, takerBuyPct)
        return AltRadarSignal(
            symbol = item.symbol,
            strategy = AltStrategyType.IGNITION,
            score = score.coerceIn(0, 100),
            price = item.price,
            change24hPct = item.chg24hPct,
            change15mPct = cur15mPct,
            oiChangePct = oi15mPct,
            volRatio = volRatio,
            fundingRatePct = fundingPct,
            vsBtcPct = vsBtcPct,
            supportPrice = structure.supportPrice,
            supportLabel = structure.supportLabel,
            resistancePrice = structure.resistancePrice,
            resistanceLabel = structure.resistanceLabel,
            liquiditySummary = liqText,
            liquidationSummary = liq.summary,
            tags = tags,
            updatedAt = now
        )
    }

    private fun evaluatePullback(
        item: RawTicker24h,
        candles15m: List<Candle>,
        cur: Candle,
        prev: Candle,
        cur15mPct: Double,
        oi1hPct: Double,
        volRatio: Double,
        fundingPct: Double,
        vsBtcPct: Double,
        takerBuyPct: Double,
        structure: StructureAnalysis,
        depth: LiquiditySnapshot?,
        liq: LiquidationAnalysis,
        now: Long
    ): AltRadarSignal? {
        val high4h = candles15m.maxOfOrNull { it.high } ?: return null
        if (high4h <= 0.0) return null
        val pullbackPct = ((high4h - item.price) / high4h) * 100.0
        if (pullbackPct !in 2.0..13.5) return null

        // Anti-falling-knife filter
        if (cur.close < prev.low * 0.992) return null

        // Do not catch below Fib 0.65 (broken trend)
        if (structure.fib618 > 0.0 && item.price < structure.fib618 * 0.985) return null

        var score = 0
        val tags = mutableListOf<String>()

        // 1. Real Support Confluence (max 28): S/R Flip / 1h EMA20 / Fib 0.382-0.5
        val distToSupportPct = if (structure.supportPrice > 0.0) {
            abs(item.price - structure.supportPrice) / structure.supportPrice * 100.0
        } else 99.0
        val distToEmaPct = if (structure.ema20_1h > 0.0) {
            abs(item.price - structure.ema20_1h) / structure.ema20_1h * 100.0
        } else 99.0
        val inFibGolden = structure.fib382 > 0.0 && structure.fib500 > 0.0 &&
            item.price in (structure.fib500 * 0.99)..(structure.fib382 * 1.015)

        when {
            distToSupportPct <= 1.5 -> {
                score += 24
                tags.add("踩${structure.supportLabel}")
            }
            distToEmaPct <= 1.5 -> {
                score += 20
                tags.add("踩1h EMA20")
            }
            inFibGolden -> {
                score += 18
                tags.add("Fib黄金回撤")
            }
            pullbackPct in 3.5..8.5 -> {
                score += 12
                tags.add("回踩-${String.format(Locale.US, "%.1f", pullbackPct)}%")
            }
        }

        // 2. 1h OI lock-in (whales staying long) (max 22)
        when {
            oi1hPct >= 0.0 -> { score += 22; tags.add("OI锁仓+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
            oi1hPct >= -2.0 -> { score += 14; tags.add("OI稳${String.format(Locale.US, "%.1f", oi1hPct)}%") }
            oi1hPct >= -4.0 -> { score += 6 }
        }

        // 3. Volume contraction on pullback (max 14)
        val peakIdx = candles15m.indices.maxByOrNull { candles15m[it].high } ?: 0
        val pumpStart = (peakIdx - 2).coerceAtLeast(0)
        val pumpAvgVol = candles15m.subList(pumpStart, peakIdx + 1).map { it.quoteVol }.average().coerceAtLeast(1.0)
        val pullbackAvgVol = (cur.quoteVol + prev.quoteVol) / 2.0
        val shrinkRatio = pullbackAvgVol / pumpAvgVol
        when {
            shrinkRatio < 0.60 -> { score += 14; tags.add("缩量洗盘") }
            shrinkRatio < 0.80 -> { score += 8; tags.add("量能收敛") }
        }

        // 4. 500-Level Orderbook Liquidity Pool + Taker Buy Anti-Spoofing (max +16 / -12)
        var effectiveResPrice = structure.resistancePrice.coerceAtLeast(high4h)
        var effectiveResLabel = structure.resistanceLabel.ifBlank { "4h前高" }
        if (depth != null) {
            if (depth.bidAskRatio >= 1.5 && takerBuyPct >= 50.0) {
                score += if (depth.topBidPersistent) 16 else 11
                tags.add(if (depth.topBidPersistent) "🧱 持久买墙护盘" else "🧱 买盘厚${String.format(Locale.US, "%.1f", depth.bidAskRatio)}x")
            } else if (depth.bidAskRatio >= 1.4 && takerBuyPct < 44.0) {
                // Spoof bid wall while dumping
                score -= 10
                tags.add("⚠️ 疑似假托单出货")
            }
            // Check heavy nearby overhead ask wall (0% ~ 3.5% above price)
            if (depth.topAskWallPrice > item.price * 1.004 &&
                depth.topAskWallPrice < item.price * 1.035 &&
                depth.bidAskRatio <= 0.65
            ) {
                score -= 8
                tags.add("⚠️ 上方卖墙压制")
                if (depth.topAskWallPrice < effectiveResPrice) {
                    effectiveResPrice = depth.topAskWallPrice
                    effectiveResLabel = "上方卖墙"
                }
            }
        }

        // 5. Liquidation Heatmap Cluster Logic (max +12 / -10)
        if (liq.sweptLongLiq && liq.shortFuelStrong) {
            score += 12
            tags.add("🔥 扫完多头清算")
        } else if (liq.shortFuelStrong) {
            score += 6
            tags.add("🔥 空头燃料足")
        }
        if (liq.nearbyLongLiqDanger) {
            score -= 10
            tags.add("⚠️ 下方多头清算未扫")
        }

        // 6. Stabilization + Healthy Funding (max 12)
        val bounceFromLowPct = if (cur.low > 0.0) ((cur.close - cur.low) / cur.low) * 100.0 else 0.0
        if (cur.close >= cur.open || bounceFromLowPct >= 0.6) {
            score += 7
            tags.add("止跌企稳")
        }
        if (fundingPct <= 0.0) {
            score += 5
            tags.add("资费健康")
        }

        // 7. Risk / Reward hard filter (R:R >= 1.8)
        val recentLow = candles15m.takeLast(4).minOfOrNull { it.low } ?: cur.low
        val anchorSupport = if (structure.supportPrice in (item.price * 0.90)..(item.price * 1.005)) {
            structure.supportPrice
        } else recentLow
        val refStopLoss = minOf(anchorSupport * 0.99, recentLow * 0.992)
        val risk = (item.price - refStopLoss).coerceAtLeast(item.price * 0.005)
        val reward = (effectiveResPrice - item.price).coerceAtLeast(0.0)
        val rr = if (risk > 0.0) reward / risk else 0.0
        if (rr < 1.8) return null
        if (rr >= 2.5) {
            score += 6
            tags.add("盈亏比1:${String.format(Locale.US, "%.1f", rr)}")
        }

        if (score < 60) return null

        val liqText = buildLiquiditySummary(depth, takerBuyPct)
        return AltRadarSignal(
            symbol = item.symbol,
            strategy = AltStrategyType.PULLBACK,
            score = score.coerceIn(0, 100),
            price = item.price,
            change24hPct = item.chg24hPct,
            change15mPct = cur15mPct,
            oiChangePct = oi1hPct,
            volRatio = volRatio,
            fundingRatePct = fundingPct,
            vsBtcPct = vsBtcPct,
            pullbackFromHighPct = pullbackPct,
            refStopLossPrice = refStopLoss,
            refTargetHighPrice = effectiveResPrice,
            supportPrice = anchorSupport,
            supportLabel = structure.supportLabel.ifBlank { "近1h低点" },
            resistancePrice = effectiveResPrice,
            resistanceLabel = effectiveResLabel,
            riskRewardRatio = rr,
            liquiditySummary = liqText,
            liquidationSummary = liq.summary,
            tags = tags,
            updatedAt = now
        )
    }

    /**
     * 基于 72 根 1h K 线计算：1h EMA20、前突破顶底转换支撑、波段斐波那契、3日筹码峰/波段压力位
     */
    private fun analyzeStructure(price: Double, candles1h: List<Candle>, candles15m: List<Candle>): StructureAnalysis {
        val high4h = candles15m.maxOfOrNull { it.high } ?: price * 1.05
        if (candles1h.size < 20) {
            val low4h = candles15m.minOfOrNull { it.low } ?: price * 0.95
            return StructureAnalysis(low4h, "4h低点", high4h, "4h前高", price, 0.0, 0.0, 0.0)
        }

        // 1. 1h EMA20
        val ema20 = calcEma(candles1h.map { it.close }, 20)

        // 2. Recent 24h swing low -> swing high for Fibonacci
        val recent24 = candles1h.takeLast(24)
        val swingHigh = recent24.maxOf { it.high }
        val highIdx = recent24.indexOfLast { it.high == swingHigh }
        val preHighSlice = if (highIdx > 1) recent24.subList(0, highIdx) else recent24
        val swingLow = preHighSlice.minOf { it.low }
        val range = (swingHigh - swingLow).coerceAtLeast(0.0)
        val fib382 = if (range > 0.0) swingHigh - range * 0.382 else 0.0
        val fib500 = if (range > 0.0) swingHigh - range * 0.500 else 0.0
        val fib618 = if (range > 0.0) swingHigh - range * 0.618 else 0.0

        // 3. Prior breakout S/R flip level (max high before the latest 8h surge, below current price)
        val earlier = candles1h.dropLast(6)
        val priorFlipHigh = earlier.filter { it.high < price * 1.008 && it.high > price * 0.88 }
            .maxOfOrNull { it.high } ?: 0.0

        // Pick closest valid support below/near price
        val supportCandidates = mutableListOf<Pair<Double, String>>()
        if (priorFlipHigh > 0.0) supportCandidates.add(priorFlipHigh to "1h突破位")
        if (ema20 in (price * 0.90)..(price * 1.015)) supportCandidates.add(ema20 to "1h EMA20")
        if (fib382 in (price * 0.90)..(price * 1.015)) supportCandidates.add(fib382 to "Fib 0.382")
        if (fib500 in (price * 0.90)..(price * 1.015)) supportCandidates.add(fib500 to "Fib 0.5")

        val bestSupport = supportCandidates.minByOrNull { abs(it.first - price) }
            ?: (candles15m.takeLast(6).minOf { it.low } to "15m平台低点")

        // 4. Overhead resistance: Swing Highs + Volume Profile POC above current price
        val overheadSwing = candles1h.filter { it.high > price * 1.02 }
            .map { it.high }
            .minOrNull() ?: 0.0

        // Simple 3-day Volume Profile POC above price
        val minP = candles1h.minOf { it.low }
        val maxP = candles1h.maxOf { it.high }
        var pocAbove = 0.0
        if (maxP > minP) {
            val bins = 24
            val step = (maxP - minP) / bins
            val volByBin = DoubleArray(bins)
            for (c in candles1h) {
                val mid = (c.high + c.low + c.close) / 3.0
                val bi = ((mid - minP) / step).toInt().coerceIn(0, bins - 1)
                volByBin[bi] += c.quoteVol
            }
            var bestVol = 0.0
            for (i in 0 until bins) {
                val binMid = minP + (i + 0.5) * step
                if (binMid > price * 1.025 && volByBin[i] > bestVol) {
                    bestVol = volByBin[i]
                    pocAbove = binMid
                }
            }
        }

        val resCandidates = mutableListOf<Pair<Double, String>>()
        if (high4h > price * 1.018) resCandidates.add(high4h to "4h前高")
        if (overheadSwing > price * 1.02) resCandidates.add(overheadSwing to "3日波段高")
        if (pocAbove > price * 1.025) resCandidates.add(pocAbove to "3日筹码峰")

        val bestRes = resCandidates.minByOrNull { it.first } ?: (price * 1.08 to "波段前高")

        return StructureAnalysis(
            supportPrice = bestSupport.first,
            supportLabel = bestSupport.second,
            resistancePrice = bestRes.first,
            resistanceLabel = bestRes.second,
            ema20_1h = ema20,
            fib382 = fib382,
            fib500 = fib500,
            fib618 = fib618
        )
    }

    /**
     * 500档实时盘口深度：按 0.5% 价格桶聚合买单/卖单流动性池，并跨轮次追踪持久性过滤假单
     */
    private fun fetchLiquiditySnapshot(symbol: String, price: Double): LiquiditySnapshot? {
        if (price <= 0.0) return null
        val url = "https://fapi.binance.com/fapi/v1/depth?symbol=$symbol&limit=500"
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val root = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonObject
            val bids = root.getAsJsonArray("bids") ?: return null
            val asks = root.getAsJsonArray("asks") ?: return null

            val bucketSize = (price * 0.005).coerceAtLeast(1e-9)
            val bidBuckets = HashMap<Long, Double>()
            val askBuckets = HashMap<Long, Double>()
            var nearBidUsd = 0.0
            var nearAskUsd = 0.0

            for (el in bids) {
                val arr = el.asJsonArray
                val p = arr[0].asString.toDoubleOrNull() ?: continue
                val q = arr[1].asString.toDoubleOrNull() ?: continue
                val distPct = (price - p) / price * 100.0
                if (distPct < 0.0 || distPct > 5.0) continue
                val usd = p * q
                if (distPct <= 3.5) nearBidUsd += usd
                val bk = (p / bucketSize).toLong()
                bidBuckets[bk] = (bidBuckets[bk] ?: 0.0) + usd
            }

            for (el in asks) {
                val arr = el.asJsonArray
                val p = arr[0].asString.toDoubleOrNull() ?: continue
                val q = arr[1].asString.toDoubleOrNull() ?: continue
                val distPct = (p - price) / price * 100.0
                if (distPct < 0.0 || distPct > 5.0) continue
                val usd = p * q
                if (distPct <= 3.5) nearAskUsd += usd
                val bk = (p / bucketSize).toLong()
                askBuckets[bk] = (askBuckets[bk] ?: 0.0) + usd
            }

            val topBid = bidBuckets.maxByOrNull { it.value }
            val topAsk = askBuckets.maxByOrNull { it.value }

            val topBidPrice = if (topBid != null) (topBid.key + 0.5) * bucketSize else 0.0
            val topBidUsd = topBid?.value ?: 0.0
            val topAskPrice = if (topAsk != null) (topAsk.key + 0.5) * bucketSize else 0.0
            val topAskUsd = topAsk?.value ?: 0.0

            val bidPersistKey = "$symbol|BID|${topBid?.key ?: 0}"
            val askPersistKey = "$symbol|ASK|${topAsk?.key ?: 0}"
            val bidRounds = (liquidityMemoryMap[bidPersistKey] ?: 0) + 1
            val askRounds = (liquidityMemoryMap[askPersistKey] ?: 0) + 1
            liquidityMemoryMap[bidPersistKey] = bidRounds.coerceAtMost(20)
            liquidityMemoryMap[askPersistKey] = askRounds.coerceAtMost(20)

            val ratio = if (nearAskUsd > 0.0) nearBidUsd / nearAskUsd else 1.0
            return LiquiditySnapshot(
                nearBidUsd = nearBidUsd,
                nearAskUsd = nearAskUsd,
                bidAskRatio = ratio,
                topBidWallPrice = topBidPrice,
                topBidWallUsd = topBidUsd,
                topBidPersistent = bidRounds >= 2,
                topAskWallPrice = topAskPrice,
                topAskWallUsd = topAskUsd,
                topAskPersistent = askRounds >= 2
            )
        }
    }

    /**
     * 本地爆仓热力图（Liquidation Clusters）推算：
     * 基于近 48h 1h 放量建仓锚点 + 主流杠杆(50x/25x/10x) + 资金费率偏斜，推算多空清算磁铁区
     */
    private fun analyzeLiquidationClusters(
        price: Double,
        candles1h: List<Candle>,
        candles15m: List<Candle>,
        fundingPct: Double
    ): LiquidationAnalysis {
        if (candles1h.size < 12) {
            return LiquidationAnalysis(false, false, 0.0, 0.0, 0.0, false, "")
        }
        val recent48 = candles1h.takeLast(48)
        val avgVol = recent48.map { it.quoteVol }.average().coerceAtLeast(1.0)
        // High-volume position building anchors
        val anchors = recent48.filter { it.quoteVol >= avgVol * 1.35 }
            .ifEmpty { recent48.takeLast(12) }

        val shortLiqLevels = mutableListOf<Pair<Double, Double>>() // price -> weight
        val longLiqLevels = mutableListOf<Pair<Double, Double>>()

        val shortFundingBoost = if (fundingPct <= -0.01) 1.5 else 1.0
        val longFundingBoost = if (fundingPct >= 0.02) 1.4 else 1.0

        for (c in anchors) {
            val anchorPrice = (c.high + c.low + c.close * 2.0) / 4.0
            val w = c.quoteVol / avgVol
            // 50x (~2%), 25x (~4%), 10x (~10%)
            shortLiqLevels.add(anchorPrice * 1.02 to w * 0.9 * shortFundingBoost)
            shortLiqLevels.add(anchorPrice * 1.04 to w * 1.2 * shortFundingBoost)
            shortLiqLevels.add(anchorPrice * 1.10 to w * 0.7 * shortFundingBoost)

            longLiqLevels.add(anchorPrice * 0.98 to w * 0.9 * longFundingBoost)
            longLiqLevels.add(anchorPrice * 0.96 to w * 1.2 * longFundingBoost)
            longLiqLevels.add(anchorPrice * 0.90 to w * 0.7 * longFundingBoost)
        }

        // Overhead short liquidation fuel (2% ~ 11% above current price)
        val overheadShorts = shortLiqLevels.filter { it.first in (price * 1.02)..(price * 1.11) }
        val overheadShortWeight = overheadShorts.sumOf { it.second }
        val shortFuelStrong = overheadShortWeight >= 2.6

        // Nearby below long liquidation cluster (0.8% ~ 2.8% below current price -> danger of sweep!)
        val nearbyLongs = longLiqLevels.filter { it.first in (price * 0.972)..(price * 0.992) }
        val nearbyLongWeight = nearbyLongs.sumOf { it.second }
        val nearbyLongLiqDanger = nearbyLongWeight >= 2.2
        val nearbyLongPrice = nearbyLongs.maxByOrNull { it.second }?.first ?: 0.0

        // Check if recent 3 x 15m candles already swept a long liquidation cluster and recovered
        val recent3Low = candles15m.takeLast(3).minOfOrNull { it.low } ?: price
        val sweptLongLiq = longLiqLevels.any { (liqP, w) ->
            w >= 1.1 && recent3Low <= liqP && price > liqP * 1.004
        }

        val magnetLow = overheadShorts.minOfOrNull { it.first } ?: 0.0
        val magnetHigh = overheadShorts.maxOfOrNull { it.first } ?: 0.0

        val summary = buildString {
            if (sweptLongLiq) append("🔥 已扫多头清算")
            if (shortFuelStrong && magnetLow > 0.0) {
                if (isNotEmpty()) append(" · ")
                append("上方空头磁铁 ${FormatUtils.formatPrice(magnetLow)}~${FormatUtils.formatPrice(magnetHigh)}")
            }
            if (nearbyLongLiqDanger && nearbyLongPrice > 0.0) {
                if (isNotEmpty()) append(" · ")
                append("⚠️ 下方${FormatUtils.formatPrice(nearbyLongPrice)}有多头清算")
            }
        }

        return LiquidationAnalysis(
            sweptLongLiq = sweptLongLiq,
            nearbyLongLiqDanger = nearbyLongLiqDanger,
            nearbyLongLiqPrice = nearbyLongPrice,
            shortLiqMagnetLow = magnetLow,
            shortLiqMagnetHigh = magnetHigh,
            shortFuelStrong = shortFuelStrong,
            summary = summary
        )
    }

    private fun buildLiquiditySummary(depth: LiquiditySnapshot?, takerBuyPct: Double): String {
        if (depth == null) return "主动买盘 ${takerBuyPct.toInt()}%"
        val bidTag = if (depth.topBidWallPrice > 0.0) {
            "买墙 ${FormatUtils.formatNotional(depth.topBidWallUsd)}@${FormatUtils.formatPrice(depth.topBidWallPrice)}"
        } else "买盘 ${FormatUtils.formatNotional(depth.nearBidUsd)}"
        val ratioTxt = String.format(Locale.US, "%.1fx", depth.bidAskRatio)
        return "$bidTag · 买卖比$ratioTxt · 主动买${takerBuyPct.toInt()}%"
    }

    private fun calcEma(values: List<Double>, period: Int): Double {
        if (values.isEmpty()) return 0.0
        val k = 2.0 / (period + 1)
        var ema = values.first()
        for (i in 1 until values.size) {
            ema = values[i] * k + ema * (1.0 - k)
        }
        return ema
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

    private fun fetchCandles(symbol: String, interval: String, limit: Int): List<Candle> {
        val url = "https://fapi.binance.com/fapi/v1/klines?symbol=$symbol&interval=$interval&limit=$limit"
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
            val out = ArrayList<Candle>(arr.size())
            for (el in arr) {
                if (!el.isJsonArray) continue
                val k = el.asJsonArray
                if (k.size() < 11) continue
                val open = k[1].asString.toDoubleOrNull() ?: continue
                val high = k[2].asString.toDoubleOrNull() ?: continue
                val low = k[3].asString.toDoubleOrNull() ?: continue
                val close = k[4].asString.toDoubleOrNull() ?: continue
                val qVol = k[7].asString.toDoubleOrNull() ?: 0.0
                val takerBuyQVol = k[10].asString.toDoubleOrNull() ?: (qVol * 0.5)
                out.add(Candle(open, high, low, close, qVol, takerBuyQVol))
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
        private val EXCLUDED_SYMBOLS = setOf(
            "BTCUSDT", "ETHUSDT", "USDCUSDT", "FDUSDUSDT", "BUSDUSDT",
            "TUSDUSDT", "USDPUSDT", "BTCDOMUSDT", "DEFIUSDT"
        )
    }
}
