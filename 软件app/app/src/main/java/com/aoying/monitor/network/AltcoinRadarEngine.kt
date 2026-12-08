package com.aoying.monitor.network

import android.content.Context
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.model.AltRadarConfig
import com.aoying.monitor.model.AltRadarSignal
import com.aoying.monitor.model.AltSignalReview
import com.aoying.monitor.model.AltStrategyType
import com.aoying.monitor.model.RadarDataSource
import com.aoying.monitor.service.AlertNotifier
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 山寨猎庄双所融合引擎（Binance + Bybit）：
 * - 支持双所融合 / 仅 Binance / 仅 Bybit
 * - Binance 内置 fapi / fapi1~fapi4 多域名容灾；若当前节点被币安 451 封禁，自动无缝切 Bybit 全量 500+ 山寨
 * - 策略① 🚀 主升点火（OI + 放量 + 抗跌突破 + 连续放量确认 + 防墓碑针 + 流动性/爆仓热力）
 * - 策略② 🚜 推土机慢牛（15m 稳步碎步爬升前期探测 + 线性拟合度 R² + 横盘基座 + 盘口买墙）
 */
class AltcoinRadarEngine(
    private val context: Context,
    private val repo: AppRepository
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var scanning = false

    private data class RawTicker24h(
        val symbol: String,
        val exchange: String, // "Binance" or "Bybit"
        val price: Double,
        val chg24hPct: Double,
        val high24h: Double,
        val quoteVol24h: Double,
        val fundingRatePct: Double = 0.0
    )

    private data class Candle(
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val quoteVol: Double,
        val takerBuyQuoteVol: Double,
        val hasRealTakerVol: Boolean = true
    ) {
        val takerBuyRatio: Double
            get() = if (hasRealTakerVol && quoteVol > 0.0) {
                (takerBuyQuoteVol / quoteVol).coerceIn(0.0, 1.0)
            } else {
                // Bybit K 线不自带主动买量，用 K 线收盘实体相对位置平滑估算
                val range = (high - low).coerceAtLeast(1e-9)
                ((close - low) / range).coerceIn(0.15, 0.85)
            }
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
            val useBn = cfg.dataSource == RadarDataSource.DUAL || cfg.dataSource == RadarDataSource.BINANCE_ONLY
            val useBybit = cfg.dataSource == RadarDataSource.DUAL || cfg.dataSource == RadarDataSource.BYBIT_ONLY

            var bnTickers: List<RawTicker24h> = emptyList()
            var bybitTickers: List<RawTicker24h> = emptyList()

            coroutineScope {
                val bnJob = async {
                    if (!useBn) return@async emptyList<RawTicker24h>()
                    val tickers = runCatching { fetchBinanceAll24hrTickers() }.getOrDefault(emptyList())
                    if (tickers.isNotEmpty()) {
                        val fMap = runCatching { fetchBinanceFundingRates() }.getOrDefault(emptyMap())
                        tickers.map { it.copy(fundingRatePct = fMap[it.symbol] ?: 0.0) }
                    } else emptyList()
                }

                val bybitJob = async {
                    if (!useBybit) return@async emptyList<RawTicker24h>()
                    runCatching { fetchBybitAllTickers() }.getOrDefault(emptyList())
                }

                bnTickers = bnJob.await()
                bybitTickers = bybitJob.await()
            }

            // 合并去重：双所共有优先走 Binance（深度最深 + 真实主动买盘），Bybit 独有或币安受限时走 Bybit
            val mergedMap = LinkedHashMap<String, RawTicker24h>()
            for (t in bnTickers) {
                mergedMap[t.symbol] = t
            }
            for (t in bybitTickers) {
                if (!mergedMap.containsKey(t.symbol)) {
                    mergedMap[t.symbol] = t
                }
            }

            if (mergedMap.isEmpty()) {
                val hint = when (cfg.dataSource) {
                    RadarDataSource.BINANCE_ONLY -> "币安合约接口不可达（节点可能受限），建议在「⚙️ 参数」切换为「双所融合」"
                    RadarDataSource.BYBIT_ONLY -> "Bybit 合约接口不可达，请检查网络/节点"
                    RadarDataSource.DUAL -> "Binance 与 Bybit 行情均拉取失败，请检查网络/节点"
                }
                throw IllegalStateException(hint)
            }

            val sourceLabel = when {
                bnTickers.isNotEmpty() && bybitTickers.isNotEmpty() -> "双所融合 (BN+Bybit)"
                bnTickers.isNotEmpty() -> "Binance"
                cfg.dataSource == RadarDataSource.DUAL -> "Bybit (币安受限兜底)"
                else -> "Bybit"
            }

            // 更新历史复盘实时价格
            val priceMap = mergedMap.values.associate { it.symbol to it.price }
            repo.updateAltReviewsWithPrices(priceMap)

            // BTC 15m 大盘红绿灯（优先用可用交易所）
            val btcExchange = if (bnTickers.isNotEmpty()) "Binance" else "Bybit"
            val btcCandles = runCatching { fetchCandles(btcExchange, "BTCUSDT", "15m", 4) }.getOrDefault(emptyList())
            val btc15mPct = if (btcCandles.isNotEmpty()) {
                val last = btcCandles.last()
                if (last.open > 0.0) ((last.close - last.open) / last.open) * 100.0 else 0.0
            } else 0.0
            val btcRedLight = btc15mPct <= -1.5

            val minQuoteVol = cfg.minVolume24hMillion.coerceAtLeast(0.5) * 1_000_000.0
            val eligible = mergedMap.values.filter { t ->
                t.symbol.endsWith("USDT") &&
                    !EXCLUDED_SYMBOLS.contains(t.symbol) &&
                    t.quoteVol24h >= minQuoteVol &&
                    t.price > 0.0
            }

            val ignMin24 = minOf(cfg.ignMin24hPct, cfg.ignMax24hPct)
            val ignMax24 = maxOf(cfg.ignMin24hPct, cfg.ignMax24hPct)
            val steadyMinG = minOf(cfg.steadyMinGainPct, cfg.steadyMaxGainPct)
            val steadyMaxG = maxOf(cfg.steadyMinGainPct, cfg.steadyMaxGainPct)

            // Pick Top candidates for Stage 2 deep analysis (max 10 -> zero 429 risk)
            val ignitionCandidates = if (cfg.enableIgnition) {
                eligible.filter { it.chg24hPct in ignMin24..ignMax24 }
                    .sortedByDescending { t ->
                        val nearHighBonus = if (t.high24h > 0.0) (t.price / t.high24h) * 20.0 else 0.0
                        val negFundBonus = if (t.fundingRatePct <= -0.02) 8.0 else 0.0
                        val volScore = ln(t.quoteVol24h / 1_000_000.0 + 1.0) * 4.0
                        val momentum = t.chg24hPct.coerceIn(-5.0, 20.0) * 0.85
                        nearHighBonus + negFundBonus + volScore + momentum
                    }
                    .take(6)
            } else emptyList()

            val steadyCandidates = if (cfg.enableSteadyClimb) {
                eligible.filter { it.chg24hPct in 2.0..(steadyMaxG + 8.0) }
                    .sortedByDescending { t ->
                        val nearHighBonus = if (t.high24h > 0.0) (t.price / t.high24h) * 24.0 else 0.0
                        val idealMid = (steadyMinG + steadyMaxG) / 2.0
                        val idealGainBonus = 12.0 - abs(t.chg24hPct - idealMid) * 0.75
                        val volScore = ln(t.quoteVol24h / 1_000_000.0 + 1.0) * 3.5
                        nearHighBonus + idealGainBonus + volScore
                    }
                    .take(6)
            } else emptyList()

            val uniqueCandidates = (ignitionCandidates + steadyCandidates)
                .distinctBy { it.symbol }
                .take(10)

            val signals = mutableListOf<AltRadarSignal>()
            val now = System.currentTimeMillis()
            val need15mCount = maxOf(16, cfg.steadyCandleCount.coerceIn(4, 12) + 8)

            // Stage 2: Deep 15m + 1h(72) K-line + Orderbook Liquidity + 15m OI + Liquidation Cluster
            for ((idx, item) in uniqueCandidates.withIndex()) {
                if (idx > 0) delay(80L)
                val ex = item.exchange
                val candles15m = runCatching { fetchCandles(ex, item.symbol, "15m", need15mCount) }.getOrDefault(emptyList())
                if (candles15m.size < 6) continue

                val candles1h = runCatching { fetchCandles(ex, item.symbol, "1h", 72) }.getOrDefault(emptyList())
                val oiSeries = runCatching { fetch15mOiSeries(ex, item.symbol, limit = 5) }.getOrDefault(emptyList())
                val depthSnap = runCatching { fetchLiquiditySnapshot(ex, item.symbol, item.price) }.getOrNull()

                val oi15mPct = if (oiSeries.size >= 2 && oiSeries[oiSeries.size - 2] > 0.0) {
                    ((oiSeries.last() - oiSeries[oiSeries.size - 2]) / oiSeries[oiSeries.size - 2]) * 100.0
                } else 0.0
                val oi1hPct = if (oiSeries.size >= 2 && oiSeries.first() > 0.0) {
                    ((oiSeries.last() - oiSeries.first()) / oiSeries.first()) * 100.0
                } else oi15mPct

                val fundingPct = item.fundingRatePct
                val curCandle = candles15m.last()
                val prevCandle = candles15m[candles15m.size - 2]
                val cur15mPct = if (curCandle.open > 0.0) ((curCandle.close - curCandle.open) / curCandle.open) * 100.0 else 0.0
                val avg15mVol = (item.quoteVol24h / 96.0).coerceAtLeast(1.0)
                val volRatio = curCandle.quoteVol / avg15mVol
                val prevVolRatio = prevCandle.quoteVol / avg15mVol
                val vsBtcPct = cur15mPct - btc15mPct
                val takerBuyPct = curCandle.takerBuyRatio * 100.0

                val structure = analyzeStructure(item.price, candles1h, candles15m)
                val liqAnalysis = analyzeLiquidationClusters(item.price, candles1h, candles15m, fundingPct)

                // Strategy 1: 🚀 主升点火
                if (cfg.enableIgnition && item.chg24hPct in ignMin24..ignMax24) {
                    evaluateIgnition(
                        cfg, item, curCandle, cur15mPct, oi15mPct, volRatio, prevVolRatio,
                        fundingPct, vsBtcPct, takerBuyPct, depthSnap, liqAnalysis, structure, now
                    )?.let { signals.add(it) }
                }

                // Strategy 2: 🚜 推土机慢牛
                if (cfg.enableSteadyClimb && candles15m.size >= cfg.steadyCandleCount.coerceIn(4, 12) + 4) {
                    evaluateSteadyClimb(
                        cfg, item, candles15m, cur15mPct, oi1hPct, volRatio, fundingPct,
                        vsBtcPct, takerBuyPct, structure, depthSnap, liqAnalysis, now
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
                    sourceLabel = sourceLabel,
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
                    val alertType = when (sig.strategy) {
                        AltStrategyType.IGNITION -> "alt_ignition"
                        AltStrategyType.STEADY_CLIMB -> "alt_steady"
                        AltStrategyType.PULLBACK -> "alt_pullback"
                    }
                    val title = "${sig.strategy.label} | ${sig.symbol} [${sig.exchange}] (${sig.score}分)"
                    val body = buildString {
                        append("现价：${FormatUtils.formatPrice(sig.price)} USDT (24h ${fmtSigned(sig.change24hPct)}%)")
                        append("\n信号：${sig.tags.joinToString(" · ")}")
                        if (sig.supportPrice > 0.0 && sig.resistancePrice > 0.0) {
                            append("\n支撑：${FormatUtils.formatPrice(sig.supportPrice)}(${sig.supportLabel}) | 压力：${FormatUtils.formatPrice(sig.resistancePrice)}(${sig.resistanceLabel})")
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

    /**
     * 策略①：🚀 主升点火（优化版：可调参数 + 连续放量确认 + 防墓碑针长上影扣分）
     */
    private fun evaluateIgnition(
        cfg: AltRadarConfig,
        item: RawTicker24h,
        cur: Candle,
        cur15mPct: Double,
        oi15mPct: Double,
        volRatio: Double,
        prevVolRatio: Double,
        fundingPct: Double,
        vsBtcPct: Double,
        takerBuyPct: Double,
        depth: LiquiditySnapshot?,
        liq: LiquidationAnalysis,
        structure: StructureAnalysis,
        now: Long
    ): AltRadarSignal? {
        if (cur15mPct < cfg.ignMin15mPct.coerceAtLeast(0.1)) return null

        var score = 0
        val tags = mutableListOf<String>()

        // 1. 15m OI 增幅（支持自定义起步线）
        val oiBase = cfg.ignMinOi15mPct.coerceAtLeast(0.5)
        when {
            oi15mPct >= maxOf(15.0, oiBase * 3.0) -> { score += 30; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= maxOf(10.0, oiBase * 2.0) -> { score += 22; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= maxOf(5.0, oiBase * 1.4) -> { score += 14; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= oiBase -> { score += 7; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
        }

        // 2. 15m 放量倍数（支持自定义起步线 + 连续两根放量加分）
        val volBase = cfg.ignMinVolRatio.coerceAtLeast(1.0)
        when {
            volRatio >= maxOf(4.0, volBase * 2.0) -> { score += 22; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
            volRatio >= maxOf(2.5, volBase * 1.35) -> { score += 14; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
            volRatio >= volBase -> { score += 7; tags.add("量比${String.format(Locale.US, "%.1f", volRatio)}x") }
        }
        if (volRatio >= volBase && prevVolRatio >= volBase * 0.8) {
            score += 6
            tags.add("连续放量")
        }

        // 3. 相对 BTC 强弱
        if (vsBtcPct >= 3.0) {
            score += 14
            tags.add("强于BTC+${String.format(Locale.US, "%.1f", vsBtcPct)}%")
        } else if (vsBtcPct >= 1.5) {
            score += 8
            tags.add("抗跌+${String.format(Locale.US, "%.1f", vsBtcPct)}%")
        }

        // 4. 突破 24h 前高
        val nearHighRatio = if (item.high24h > 0.0) item.price / item.high24h else 0.0
        if (nearHighRatio >= 0.985 && cur.close > cur.open) {
            score += 10
            tags.add("突破前高")
        }

        // 5. 资金费率
        when {
            fundingPct <= -0.05 -> { score += 10; tags.add("负资费逼空") }
            fundingPct <= 0.01 -> { score += 5; tags.add("资费健康") }
        }

        // 6. 主动买盘占比 / 盘口托单
        if (takerBuyPct >= 56.0) {
            score += 8
            tags.add("主动买${takerBuyPct.toInt()}%")
        } else if (takerBuyPct < 45.0) {
            score -= 8
        }

        // 7. 爆仓燃料
        if (liq.shortFuelStrong) {
            score += 6
            tags.add("空头燃料足")
        }

        // 8. 防墓碑针长上影扣分（上影占整根振幅 > 45%）
        val fullRange = (cur.high - cur.low).coerceAtLeast(1e-9)
        val upperWick = (cur.high - maxOf(cur.open, cur.close)).coerceAtLeast(0.0)
        if (upperWick / fullRange > 0.45) {
            score -= 15
            tags.add("⚠️ 长上影抛压")
        }

        if (score < 60) return null

        val liqText = buildLiquiditySummary(depth, takerBuyPct)
        return AltRadarSignal(
            symbol = item.symbol,
            exchange = item.exchange,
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

    /**
     * 策略②：🚜 推土机慢牛（优化版：可调根数/阳线数/涨幅/R² + 启动前横盘基座识别 + 盘口买墙护盘）
     */
    private fun evaluateSteadyClimb(
        cfg: AltRadarConfig,
        item: RawTicker24h,
        candles15m: List<Candle>,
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
        val n = cfg.steadyCandleCount.coerceIn(4, 12)
        if (candles15m.size < n + 4) return null
        val recentN = candles15m.takeLast(n)
        val baseSlice = candles15m.dropLast(n).takeLast(minOf(6, candles15m.size - n))

        // 1. 前期累计涨幅锁死在自定义区间内（防追山顶）
        val startPrice = recentN.first().open
        if (startPrice <= 0.0) return null
        val gainNPct = ((item.price - startPrice) / startPrice) * 100.0
        val minGain = minOf(cfg.steadyMinGainPct, cfg.steadyMaxGainPct)
        val maxGain = maxOf(cfg.steadyMinGainPct, cfg.steadyMaxGainPct)
        if (gainNPct !in minGain..maxGain) return null

        // 2. 排除单根暴力插针脉冲
        val maxAmp = cfg.steadyMaxSingleAmpPct.coerceIn(2.0, 30.0)
        val hasSpikeCandle = recentN.any { c ->
            c.open > 0.0 && ((c.high - c.low) / c.open) * 100.0 > maxAmp
        }
        if (hasSpikeCandle) return null

        // 不允许最近出现深度大阴线破坏趋势
        val hasHeavyDump = recentN.any { c ->
            c.open > 0.0 && ((c.close - c.open) / c.open) * 100.0 <= -1.6
        }
        if (hasHeavyDump) return null

        var score = 0
        val tags = mutableListOf<String>()

        // 维度 1：碎步连阳率（最高 28 分）
        val greenCount = recentN.count { it.close >= it.open }
        val minGreen = cfg.steadyMinGreenCount.coerceIn(3, n)
        if (greenCount < minGreen) return null
        score += if (greenCount == n) {
            tags.add("15m${n}连阳")
            28
        } else {
            tags.add("近${n}根${greenCount}阳")
            22
        }

        // 维度 2：线性回归拟合度 R² + 低点步步抬高（最高 28 分）
        val r2 = calcLinearRegressionR2(recentN.map { it.close })
        val minR2 = cfg.steadyMinR2.coerceIn(0.50, 0.98)
        if (r2 < minR2) return null

        var higherLowSteps = 0
        for (i in 1 until recentN.size) {
            if (recentN[i].low >= recentN[i - 1].low * 0.997) higherLowSteps++
        }
        val needSteps = (n - 2).coerceAtLeast(2)
        when {
            r2 >= maxOf(0.90, minR2 + 0.06) && higherLowSteps >= needSteps -> {
                score += 28
                tags.add("推土机R²=${String.format(Locale.US, "%.2f", r2)}")
            }
            higherLowSteps >= (needSteps - 1).coerceAtLeast(2) -> {
                score += 20
                tags.add("稳步抬高R²=${String.format(Locale.US, "%.2f", r2)}")
            }
            else -> return null
        }

        // 维度 3：启动前横盘基座识别（真·死鱼刚抬头，最高 +10 分）
        if (baseSlice.size >= 3) {
            val baseHigh = baseSlice.maxOf { it.high }
            val baseLow = baseSlice.minOf { it.low }.coerceAtLeast(1e-9)
            val baseAmpPct = ((baseHigh - baseLow) / baseLow) * 100.0
            if (baseAmpPct <= 5.0) {
                score += 10
                tags.add("横盘起爆")
            } else if (baseAmpPct <= 7.5) {
                score += 5
            }
        }

        // 维度 4：温和放量 + 1h OI 持续流入 + 主动买盘（最高 20 分）
        val baseAvgVol = baseSlice.map { it.quoteVol }.average().coerceAtLeast(1.0)
        val climbAvgVol = recentN.map { it.quoteVol }.average()
        val mildVolRatio = climbAvgVol / baseAvgVol
        if (mildVolRatio in 1.3..5.0) {
            score += 8
            tags.add("温和放量${String.format(Locale.US, "%.1f", mildVolRatio)}x")
        }
        when {
            oi1hPct >= 5.0 -> { score += 8; tags.add("OI+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
            oi1hPct >= 2.0 -> { score += 5; tags.add("OI稳增+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
        }
        if (takerBuyPct >= 53.0) {
            score += 4
            tags.add("买盘${takerBuyPct.toInt()}%")
        }

        // 维度 5：低抛压 + 贴均线 + 盘口买墙护盘（最高 14 分）
        val avgUpperWickRatio = recentN.map { c ->
            val range = (c.high - c.low).coerceAtLeast(1e-9)
            val upper = (c.high - maxOf(c.open, c.close)).coerceAtLeast(0.0)
            upper / range
        }.average()
        if (avgUpperWickRatio < 0.30) {
            score += 6
            tags.add("极低抛压")
        }
        val ema5 = calcEma(candles15m.map { it.close }, 5)
        if (item.price >= ema5 * 0.996) {
            score += 4
            tags.add("贴均线推升")
        }
        if (depth != null && depth.bidAskRatio >= 1.4) {
            score += 4
            tags.add("🧱 买墙护盘")
        }

        val hoursStr = String.format(Locale.US, "%.1fh", n * 0.25)
        tags.add("${hoursStr}+${String.format(Locale.US, "%.1f", gainNPct)}%")

        if (score < 60) return null

        val recentLow = recentN.takeLast(3).minOf { it.low }
        val refStopLoss = recentLow * 0.99
        val liqText = buildLiquiditySummary(depth, takerBuyPct)
        return AltRadarSignal(
            symbol = item.symbol,
            exchange = item.exchange,
            strategy = AltStrategyType.STEADY_CLIMB,
            score = score.coerceIn(0, 100),
            price = item.price,
            change24hPct = item.chg24hPct,
            change15mPct = cur15mPct,
            oiChangePct = oi1hPct,
            volRatio = volRatio,
            fundingRatePct = fundingPct,
            vsBtcPct = vsBtcPct,
            refStopLossPrice = refStopLoss,
            refTargetHighPrice = structure.resistancePrice,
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

    private fun calcLinearRegressionR2(values: List<Double>): Double {
        val n = values.size
        if (n < 3) return 0.0
        val meanX = (n - 1) / 2.0
        val meanY = values.average()
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        for (i in 0 until n) {
            val dx = i - meanX
            val dy = values[i] - meanY
            sxx += dx * dx
            sxy += dx * dy
            syy += dy * dy
        }
        if (sxx <= 0.0 || syy <= 0.0) return 0.0
        val slope = sxy / sxx
        if (slope <= 0.0) return 0.0
        val r = sxy / sqrt(sxx * syy)
        return (r * r).coerceIn(0.0, 1.0)
    }

    private fun analyzeStructure(price: Double, candles1h: List<Candle>, candles15m: List<Candle>): StructureAnalysis {
        val high4h = candles15m.maxOfOrNull { it.high } ?: price * 1.05
        if (candles1h.size < 20) {
            val low4h = candles15m.minOfOrNull { it.low } ?: price * 0.95
            return StructureAnalysis(low4h, "4h低点", high4h, "4h前高", price, 0.0, 0.0, 0.0)
        }

        val ema20 = calcEma(candles1h.map { it.close }, 20)

        val recent24 = candles1h.takeLast(24)
        val swingHigh = recent24.maxOf { it.high }
        val highIdx = recent24.indexOfLast { it.high == swingHigh }
        val preHighSlice = if (highIdx > 1) recent24.subList(0, highIdx) else recent24
        val swingLow = preHighSlice.minOf { it.low }
        val range = (swingHigh - swingLow).coerceAtLeast(0.0)
        val fib382 = if (range > 0.0) swingHigh - range * 0.382 else 0.0
        val fib500 = if (range > 0.0) swingHigh - range * 0.500 else 0.0
        val fib618 = if (range > 0.0) swingHigh - range * 0.618 else 0.0

        val earlier = candles1h.dropLast(6)
        val priorFlipHigh = earlier.filter { it.high < price * 1.008 && it.high > price * 0.88 }
            .maxOfOrNull { it.high } ?: 0.0

        val supportCandidates = mutableListOf<Pair<Double, String>>()
        if (priorFlipHigh > 0.0) supportCandidates.add(priorFlipHigh to "1h突破位")
        if (ema20 in (price * 0.90)..(price * 1.015)) supportCandidates.add(ema20 to "1h EMA20")
        if (fib382 in (price * 0.90)..(price * 1.015)) supportCandidates.add(fib382 to "Fib 0.382")
        if (fib500 in (price * 0.90)..(price * 1.015)) supportCandidates.add(fib500 to "Fib 0.5")

        val bestSupport = supportCandidates.minByOrNull { abs(it.first - price) }
            ?: (candles15m.takeLast(6).minOf { it.low } to "15m平台低点")

        val overheadSwing = candles1h.filter { it.high > price * 1.02 }
            .map { it.high }
            .minOrNull() ?: 0.0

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
        val anchors = recent48.filter { it.quoteVol >= avgVol * 1.35 }
            .ifEmpty { recent48.takeLast(12) }

        val shortLiqLevels = mutableListOf<Pair<Double, Double>>()
        val longLiqLevels = mutableListOf<Pair<Double, Double>>()

        val shortFundingBoost = if (fundingPct <= -0.01) 1.5 else 1.0
        val longFundingBoost = if (fundingPct >= 0.02) 1.4 else 1.0

        for (c in anchors) {
            val anchorPrice = (c.high + c.low + c.close * 2.0) / 4.0
            val w = c.quoteVol / avgVol
            shortLiqLevels.add(anchorPrice * 1.02 to w * 0.9 * shortFundingBoost)
            shortLiqLevels.add(anchorPrice * 1.04 to w * 1.2 * shortFundingBoost)
            shortLiqLevels.add(anchorPrice * 1.10 to w * 0.7 * shortFundingBoost)

            longLiqLevels.add(anchorPrice * 0.98 to w * 0.9 * longFundingBoost)
            longLiqLevels.add(anchorPrice * 0.96 to w * 1.2 * longFundingBoost)
            longLiqLevels.add(anchorPrice * 0.90 to w * 0.7 * longFundingBoost)
        }

        val overheadShorts = shortLiqLevels.filter { it.first in (price * 1.02)..(price * 1.11) }
        val overheadShortWeight = overheadShorts.sumOf { it.second }
        val shortFuelStrong = overheadShortWeight >= 2.6

        val nearbyLongs = longLiqLevels.filter { it.first in (price * 0.972)..(price * 0.992) }
        val nearbyLongWeight = nearbyLongs.sumOf { it.second }
        val nearbyLongLiqDanger = nearbyLongWeight >= 2.2
        val nearbyLongPrice = nearbyLongs.maxByOrNull { it.second }?.first ?: 0.0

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
        if (depth == null) return "买盘强度 ${takerBuyPct.toInt()}%"
        val bidTag = if (depth.topBidWallPrice > 0.0) {
            "买墙 ${FormatUtils.formatNotional(depth.topBidWallUsd)}@${FormatUtils.formatPrice(depth.topBidWallPrice)}"
        } else "买盘 ${FormatUtils.formatNotional(depth.nearBidUsd)}"
        val ratioTxt = String.format(Locale.US, "%.1fx", depth.bidAskRatio)
        return "$bidTag · 买卖比$ratioTxt · 买盘${takerBuyPct.toInt()}%"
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

    // ==================== Binance Multi-Host Failover ====================

    private fun fetchBinanceBody(pathAndQuery: String): String? {
        val hosts = buildList {
            add(activeBinanceHost)
            for (h in BINANCE_HOSTS) if (h != activeBinanceHost) add(h)
        }
        for (host in hosts) {
            val req = Request.Builder()
                .url("https://$host$pathAndQuery")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            val body = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            }.getOrNull()
            if (!body.isNullOrBlank()) {
                activeBinanceHost = host
                return body
            }
        }
        return null
    }

    private fun fetchBinanceAll24hrTickers(): List<RawTicker24h> {
        val raw = fetchBinanceBody("/fapi/v1/ticker/24hr") ?: return emptyList()
        val arr = JsonParser.parseString(raw).asJsonArray
        val out = ArrayList<RawTicker24h>(arr.size())
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val sym = o.get("symbol")?.asString ?: continue
            val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
            val chg = o.get("priceChangePercent")?.asString?.toDoubleOrNull() ?: 0.0
            val high = o.get("highPrice")?.asString?.toDoubleOrNull() ?: price
            val qVol = o.get("quoteVolume")?.asString?.toDoubleOrNull() ?: 0.0
            out.add(RawTicker24h(sym, "Binance", price, chg, high, qVol))
        }
        return out
    }

    private fun fetchBinanceFundingRates(): Map<String, Double> {
        val raw = fetchBinanceBody("/fapi/v1/premiumIndex") ?: return emptyMap()
        val arr = JsonParser.parseString(raw).asJsonArray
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

    // ==================== Bybit Linear Full 5-Piece Suite ====================

    private fun fetchBybitAllTickers(): List<RawTicker24h> {
        val req = Request.Builder()
            .url("https://api.bybit.com/v5/market/tickers?category=linear")
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val list = JsonParser.parseString(resp.body?.string().orEmpty())
                .asJsonObject.getAsJsonObject("result")?.getAsJsonArray("list") ?: return emptyList()
            val out = ArrayList<RawTicker24h>(list.size())
            for (el in list) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString?.uppercase(Locale.US) ?: continue
                if (!sym.endsWith("USDT") || sym.contains("-")) continue
                val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
                val chg = (o.get("price24hPcnt")?.asString?.toDoubleOrNull() ?: 0.0) * 100.0
                val high = o.get("highPrice24h")?.asString?.toDoubleOrNull() ?: price
                val qVol = o.get("turnover24h")?.asString?.toDoubleOrNull() ?: 0.0
                val fund = (o.get("fundingRate")?.asString?.toDoubleOrNull() ?: 0.0) * 100.0
                out.add(RawTicker24h(sym, "Bybit", price, chg, high, qVol, fund))
            }
            return out
        }
    }

    private fun fetchCandles(exchange: String, symbol: String, interval: String, limit: Int): List<Candle> {
        return if (exchange == "Bybit") {
            fetchBybitCandles(symbol, interval, limit)
        } else {
            fetchBinanceCandles(symbol, interval, limit)
        }
    }

    private fun fetchBinanceCandles(symbol: String, interval: String, limit: Int): List<Candle> {
        val raw = fetchBinanceBody("/fapi/v1/klines?symbol=$symbol&interval=$interval&limit=$limit") ?: return emptyList()
        val arr = JsonParser.parseString(raw).asJsonArray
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
            out.add(Candle(open, high, low, close, qVol, takerBuyQVol, hasRealTakerVol = true))
        }
        return out
    }

    private fun fetchBybitCandles(symbol: String, interval: String, limit: Int): List<Candle> {
        val bybitInterval = when (interval) {
            "15m" -> "15"
            "1h" -> "60"
            else -> "15"
        }
        val req = Request.Builder()
            .url("https://api.bybit.com/v5/market/kline?category=linear&symbol=$symbol&interval=$bybitInterval&limit=$limit")
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val list = JsonParser.parseString(resp.body?.string().orEmpty())
                .asJsonObject.getAsJsonObject("result")?.getAsJsonArray("list") ?: return emptyList()
            val out = ArrayList<Candle>(list.size())
            for (el in list) {
                if (!el.isJsonArray) continue
                val k = el.asJsonArray
                if (k.size() < 7) continue
                val open = k[1].asString.toDoubleOrNull() ?: continue
                val high = k[2].asString.toDoubleOrNull() ?: continue
                val low = k[3].asString.toDoubleOrNull() ?: continue
                val close = k[4].asString.toDoubleOrNull() ?: continue
                val turnover = k[6].asString.toDoubleOrNull() ?: 0.0
                out.add(Candle(open, high, low, close, turnover, turnover * 0.5, hasRealTakerVol = false))
            }
            // Bybit returns newest first -> reverse to chronological order
            return out.reversed()
        }
    }

    private fun fetch15mOiSeries(exchange: String, symbol: String, limit: Int): List<Double> {
        return if (exchange == "Bybit") {
            val req = Request.Builder()
                .url("https://api.bybit.com/v5/market/open-interest?category=linear&symbol=$symbol&intervalTime=15min&limit=$limit")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val list = JsonParser.parseString(resp.body?.string().orEmpty())
                    .asJsonObject.getAsJsonObject("result")?.getAsJsonArray("list") ?: return emptyList()
                val out = ArrayList<Double>(list.size())
                for (el in list) {
                    if (!el.isJsonObject) continue
                    val v = el.asJsonObject.get("openInterest")?.asString?.toDoubleOrNull() ?: continue
                    out.add(v)
                }
                out.reversed()
            }
        } else {
            val raw = fetchBinanceBody("/futures/data/openInterestHist?symbol=$symbol&period=15m&limit=$limit") ?: return emptyList()
            val arr = JsonParser.parseString(raw).asJsonArray
            val out = ArrayList<Double>(arr.size())
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val v = o.get("sumOpenInterestValue")?.asString?.toDoubleOrNull()
                    ?: o.get("sumOpenInterest")?.asString?.toDoubleOrNull()
                    ?: continue
                out.add(v)
            }
            out
        }
    }

    private fun fetchLiquiditySnapshot(exchange: String, symbol: String, price: Double): LiquiditySnapshot? {
        if (price <= 0.0) return null
        val (bidsArr, asksArr) = if (exchange == "Bybit") {
            val req = Request.Builder()
                .url("https://api.bybit.com/v5/market/orderbook?category=linear&symbol=$symbol&limit=200")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val res = JsonParser.parseString(resp.body?.string().orEmpty())
                    .asJsonObject.getAsJsonObject("result") ?: return null
                (res.getAsJsonArray("b") ?: return null) to (res.getAsJsonArray("a") ?: return null)
            }
        } else {
            val raw = fetchBinanceBody("/fapi/v1/depth?symbol=$symbol&limit=500") ?: return null
            val root = JsonParser.parseString(raw).asJsonObject
            (root.getAsJsonArray("bids") ?: return null) to (root.getAsJsonArray("asks") ?: return null)
        }

        val bucketSize = (price * 0.005).coerceAtLeast(1e-9)
        val bidBuckets = HashMap<Long, Double>()
        val askBuckets = HashMap<Long, Double>()
        var nearBidUsd = 0.0
        var nearAskUsd = 0.0

        for (el in bidsArr) {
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

        for (el in asksArr) {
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

    private fun fmtSigned(v: Double): String {
        val s = if (v >= 0.0) "+" else ""
        return "$s${String.format(Locale.US, "%.2f", v)}"
    }

    companion object {
        private val BINANCE_HOSTS = listOf(
            "fapi.binance.com",
            "fapi1.binance.com",
            "fapi2.binance.com",
            "fapi3.binance.com",
            "fapi4.binance.com"
        )

        @Volatile
        private var activeBinanceHost = "fapi.binance.com"

        private val alertCooldownMap = ConcurrentHashMap<String, Long>()
        private val liquidityMemoryMap = ConcurrentHashMap<String, Int>()

        private val EXCLUDED_SYMBOLS = setOf(
            "BTCUSDT", "ETHUSDT", "USDCUSDT", "FDUSDUSDT", "BUSDUSDT",
            "TUSDUSDT", "USDPUSDT", "BTCDOMUSDT", "DEFIUSDT"
        )
    }
}
