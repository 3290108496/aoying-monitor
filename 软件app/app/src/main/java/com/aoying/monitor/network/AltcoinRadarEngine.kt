package com.aoying.monitor.network

import android.content.Context
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.data.UsStockContractHelper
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 山寨猎庄双所融合引擎 v1.5.6（Binance + Bybit）：
 * - 4 大核心策略：🚀 主升点火 / 🚜 推土机慢牛 / 🕯️ 连续阳线 / 🤫 横盘吸筹
 * - 公共狗庄硬核加成：💎 期现价差（现货领涨逼空/正溢价扣分）+ 🐋 大户/散户多空比背离 + 🧱 流动性买墙 + 💥 清算地图 + ⚠️ OI派发防接盘锁
 * - 15m 短线动量初筛 + 轮转池（每轮 16 币），彻底解决 24h 低涨幅连阳币（如 SOXSUSDT）漏报问题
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

    private data class SmartMoneyOverlay(
        val basisPct: Double?, // (futures - spot) / spot * 100; negative = spot leading (bullish)
        val topTraderLsRatio: Double?,
        val globalAccountLsRatio: Double?,
        val oiDistributing: Boolean,
        val bonusScore: Int,
        val tags: List<String>
    )

    private data class ChopFilterResult(
        val isChopRange: Boolean,
        val isExtremeWickChop: Boolean,
        val isTrueBreakout: Boolean,
        val isChopRangeV2: Boolean = isChopRange,
        val isExtremeWickChopV2: Boolean = isExtremeWickChop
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
            var bnSpotPrices: Map<String, Double> = emptyMap()
            var bybitSpotPrices: Map<String, Double> = emptyMap()

            coroutineScope {
                val bnJob = async {
                    if (!useBn) return@async emptyList<RawTicker24h>()
                    if (!tradFiSynced) {
                        runCatching { syncBinanceTradFiSymbols() }
                    }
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
                val bnSpotJob = async {
                    if (!useBn) return@async emptyMap<String, Double>()
                    runCatching { fetchBinanceSpotPrices() }.getOrDefault(emptyMap())
                }
                val bybitSpotJob = async {
                    if (!useBybit) return@async emptyMap<String, Double>()
                    runCatching { fetchBybitSpotPrices() }.getOrDefault(emptyMap())
                }

                bnTickers = bnJob.await()
                bybitTickers = bybitJob.await()
                bnSpotPrices = bnSpotJob.await()
                bybitSpotPrices = bybitSpotJob.await()
            }

            // 合并去重：双所共有优先走 Binance（深度最深 + 真实主动买盘），Bybit 独有或币安受限时走 Bybit
            val mergedMap = LinkedHashMap<String, RawTicker24h>()
            for (t in bnTickers) mergedMap[t.symbol] = t
            for (t in bybitTickers) {
                if (!mergedMap.containsKey(t.symbol)) mergedMap[t.symbol] = t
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

            val now = System.currentTimeMillis()

            // 更新历史复盘实时价格与 24h 涨跌幅
            val priceMap = mergedMap.values.associate { it.symbol to it.price }
            val chg24Map = mergedMap.values.associate { it.symbol to it.chg24hPct }
            repo.updateAltReviewsWithPrices(priceMap, chg24Map)

            // 更新 15m 内存短线动量表（解决 24h 低涨幅但 15m 正在连续走高币的初筛排序盲区）
            val shortMomMap = HashMap<String, Double>(mergedMap.size)
            for (t in mergedMap.values) {
                val dq = shortPriceMemMap.computeIfAbsent(t.symbol) { ArrayDeque(36) }
                synchronized(dq) {
                    while (dq.isNotEmpty() && now - dq.first().first > 20 * 60_000L) dq.removeFirst()
                    val ref = dq.firstOrNull()?.second
                    if (ref != null && ref > 0.0) {
                        shortMomMap[t.symbol] = ((t.price - ref) / ref) * 100.0
                    }
                    dq.addLast(now to t.price)
                    if (dq.size > 45) dq.removeFirst()
                }
            }

            // BTC 15m 大盘红绿灯
            val btcExchange = if (bnTickers.isNotEmpty()) "Binance" else "Bybit"
            val btcCandles = runCatching { fetchCandles(btcExchange, "BTCUSDT", "15m", 4) }.getOrDefault(emptyList())
            val btc15mPct = if (btcCandles.isNotEmpty()) {
                val last = btcCandles.last()
                if (last.open > 0.0) ((last.close - last.open) / last.open) * 100.0 else 0.0
            } else 0.0
            val btcRedLight = btc15mPct <= -1.5

            // 旧 v1 保持原公用门槛不动；新 v2 按四策略独立门槛取最小值入池（连阳/推土机 1.5M、吸筹 2.0M、点火 4.0M）
            val minQuoteVolV1 = cfg.minVolume24hMillion.coerceAtLeast(0.5) * 1_000_000.0
            val v2EnabledVols = buildList {
                if (cfg.enableIgnition) add(cfg.ignMinVol24hM)
                if (cfg.enableSteadyClimb) add(cfg.steadyMinVol24hM)
                if (cfg.enableConsecutiveGreen) add(cfg.greenMinVol24hM)
                if (cfg.enableSidewaysAccum) add(cfg.accumMinVol24hM)
            }
            val minQuoteVolV2 = (v2EnabledVols.minOrNull() ?: cfg.minVolume24hMillion).coerceAtLeast(0.5) * 1_000_000.0
            val stage1MinVol = minOf(minQuoteVolV1, minQuoteVolV2)
            val eligible = mergedMap.values.filter { t ->
                t.symbol.endsWith("USDT") &&
                    !EXCLUDED_SYMBOLS.contains(t.symbol) &&
                    t.quoteVol24h >= stage1MinVol &&
                    t.price > 0.0
            }

            val ignMin24 = minOf(cfg.ignMin24hPct, cfg.ignMax24hPct)
            val ignMax24 = maxOf(cfg.ignMin24hPct, cfg.ignMax24hPct)
            val steadyMaxG = maxOf(cfg.steadyMinGainPct, cfg.steadyMaxGainPct)

            // 高优先级候选（15m 短线动量 + 贴近前高 + 成交活跃）
            val highPriority = eligible.sortedByDescending { t ->
                val shortMom = (shortMomMap[t.symbol] ?: 0.0).coerceIn(-3.0, 10.0) * 6.0
                val nearHigh = if (t.high24h > 0.0) (t.price / t.high24h) * 20.0 else 0.0
                val negFund = if (t.fundingRatePct <= -0.02) 7.0 else 0.0
                val volScore = ln(t.quoteVol24h / 1_000_000.0 + 1.0) * 2.5
                val chgFit = if (t.chg24hPct in -15.0..28.0) 6.0 else 0.0
                shortMom + nearHigh + negFund + volScore + chgFit
            }

            // 每轮 20 币：前 8 名综合高优 + 6 个「贴近24h前高(≥1.5%)」早期小盘起势通道 + 6 个轮转池
            val top8 = highPriority.take(8)
            val top8Set = top8.map { it.symbol }.toSet()
            val nearHigh6 = eligible
                .filter { !top8Set.contains(it.symbol) && it.high24h > 0.0 && it.chg24hPct >= 1.5 }
                .sortedByDescending { it.price / it.high24h }
                .take(6)
            val pickedSet = top8Set + nearHigh6.map { it.symbol }
            val restPool = highPriority.filter { !pickedSet.contains(it.symbol) }.take(48)
            val roundIdx = scanRoundCounter.getAndIncrement()
            val rotated6 = if (restPool.isNotEmpty()) {
                val start = (roundIdx * 6) % restPool.size
                (0 until minOf(6, restPool.size)).map { i -> restPool[(start + i) % restPool.size] }
            } else emptyList()

            val uniqueCandidates = (top8 + nearHigh6 + rotated6).distinctBy { it.symbol }.take(20)

            val signals = mutableListOf<AltRadarSignal>()
            val shadowSignals = mutableListOf<AltRadarSignal>()
            val need15mCount = maxOf(16, cfg.steadyCandleCount.coerceIn(4, 12) + 8)

            // Stage 2: 深度多维度分析
            for ((idx, item) in uniqueCandidates.withIndex()) {
                if (idx > 0) delay(70L)
                val ex = item.exchange
                val candles15m = runCatching { fetchCandles(ex, item.symbol, "15m", need15mCount) }.getOrDefault(emptyList())
                if (candles15m.size < 6) continue

                val candles1h = runCatching { fetchCandles(ex, item.symbol, "1h", 72) }.getOrDefault(emptyList())
                // 拉 16 根 15m OI（覆盖 4 小时，同时支持 15m / 1h / 4h 三周期 OI 变化！）
                val oiSeries = runCatching { fetch15mOiSeries(ex, item.symbol, limit = 16) }.getOrDefault(emptyList())
                val depthSnap = runCatching { fetchLiquiditySnapshot(ex, item.symbol, item.price) }.getOrNull()

                val oi15mPct = if (oiSeries.size >= 2 && oiSeries[oiSeries.size - 2] > 0.0) {
                    ((oiSeries.last() - oiSeries[oiSeries.size - 2]) / oiSeries[oiSeries.size - 2]) * 100.0
                } else 0.0
                val oi1hIdx = (oiSeries.size - 5).coerceAtLeast(0)
                val oi1hPct = if (oiSeries.size >= 2 && oiSeries[oi1hIdx] > 0.0) {
                    ((oiSeries.last() - oiSeries[oi1hIdx]) / oiSeries[oi1hIdx]) * 100.0
                } else oi15mPct
                val oi4hPct = if (oiSeries.size >= 4 && oiSeries.first() > 0.0) {
                    ((oiSeries.last() - oiSeries.first()) / oiSeries.first()) * 100.0
                } else oi1hPct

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
                val chop = analyzeChopAndBreakout(
                    cfg = cfg,
                    price = item.price,
                    candles1h = candles1h,
                    candles15m = candles15m,
                    cur15m = curCandle,
                    volRatio = volRatio,
                    oi15mPct = oi15mPct
                )

                // 公共狗庄加成（期现价差 + 大户/散户多空比 + 流动性买卖墙 + 清算地图 + OI 派发防接盘锁）
                val spotPrice = if (ex == "Binance") {
                    bnSpotPrices[item.symbol] ?: bybitSpotPrices[item.symbol]
                } else {
                    bybitSpotPrices[item.symbol] ?: bnSpotPrices[item.symbol]
                }
                val lsRatios = if (ex == "Binance") {
                    runCatching { fetchBinanceLongShortRatios(item.symbol) }.getOrNull()
                } else null
                val baseOverlay = buildSmartMoneyOverlay(
                    futuresPrice = item.price,
                    spotPrice = spotPrice,
                    topLsRatio = lsRatios?.first,
                    globalLsRatio = lsRatios?.second,
                    depth = depthSnap,
                    liq = liqAnalysis,
                    priceRising = cur15mPct > 0.3 || item.chg24hPct > 2.0,
                    oi15mPct = oi15mPct,
                    oi1hPct = oi1hPct
                )
                val overlay = if (chop.isTrueBreakout) {
                    baseOverlay.copy(
                        bonusScore = baseOverlay.bonusScore + 8,
                        tags = baseOverlay.tags + "🚀破24h箱体"
                    )
                } else baseOverlay

                val isUsStock = UsStockContractHelper.isUsStockContract(item.symbol)
                val passV1Vol = item.quoteVol24h >= minQuoteVolV1
                val v2SteadyCfg = cfg.copy(steadyMinGainPct = minOf(cfg.steadyMinGainPct, 2.0))

                // 策略① 🚀 主升点火（旧v1原封不动走minQuoteVolV1；新v2走ignMinVol24hM=4.0M+去毒+S/A）
                if (cfg.enableIgnition && item.chg24hPct in ignMin24..ignMax24) {
                    val rawIgn = if ((passV1Vol && !chop.isChopRange) || !chop.isChopRangeV2) {
                        evaluateIgnition(
                            cfg, item, curCandle, cur15mPct, oi15mPct, volRatio, prevVolRatio,
                            fundingPct, vsBtcPct, takerBuyPct, depthSnap, liqAnalysis, structure, overlay, now
                        )
                    } else null
                    if (rawIgn != null) {
                        if (passV1Vol && !chop.isChopRange) {
                            shadowSignals.add(rawIgn.copy(tier = "V1", engineVersion = "v1_shadow"))
                        }
                        if (!chop.isChopRangeV2) {
                            applyV2ZeroLeakFilter(cfg, item.quoteVol24h, rawIgn, isUsStock, overlay, candles15m, candles1h, takerBuyPct)
                                ?.let { signals.add(it) }
                        }
                    }
                }

                // 策略② 🚜 推土机慢牛（旧v1原封不动；新v2走steadyMinVol24hM=1.5M + 2.0%起步 + R²≥0.88豁免）
                if (cfg.enableSteadyClimb && item.chg24hPct in -15.0..(steadyMaxG + 10.0) &&
                    candles15m.size >= cfg.steadyCandleCount.coerceIn(4, 12) + 4
                ) {
                    if (passV1Vol && !chop.isChopRange) {
                        evaluateSteadyClimb(
                            cfg, item, candles15m, cur15mPct, oi1hPct, volRatio, fundingPct,
                            vsBtcPct, takerBuyPct, structure, depthSnap, liqAnalysis, overlay, now
                        )?.let { shadowSignals.add(it.copy(tier = "V1", engineVersion = "v1_shadow")) }
                    }
                    if (!chop.isChopRangeV2) {
                        evaluateSteadyClimb(
                            v2SteadyCfg, item, candles15m, cur15mPct, oi1hPct, volRatio, fundingPct,
                            vsBtcPct, takerBuyPct, structure, depthSnap, liqAnalysis, overlay, now
                        )?.let { rawSteadyV2 ->
                            applyV2ZeroLeakFilter(cfg, item.quoteVol24h, rawSteadyV2, isUsStock, overlay, candles15m, candles1h, takerBuyPct)
                                ?.let { signals.add(it) }
                        }
                    }
                }

                // 策略③ 🕯️ 连续阳线（旧v1原封不动；新v2走greenMinVol24hM=1.5M + 修复ALLO误杀）
                if (cfg.enableConsecutiveGreen && candles15m.size >= cfg.greenMinCount.coerceIn(3, 10) + 4) {
                    val rawGreen = if ((passV1Vol && !chop.isExtremeWickChop) || !chop.isExtremeWickChopV2) {
                        evaluateConsecutiveGreen(
                            cfg, item, candles15m, cur15mPct, oi1hPct, volRatio, fundingPct,
                            vsBtcPct, takerBuyPct, structure, depthSnap, liqAnalysis, overlay, now
                        )
                    } else null
                    if (rawGreen != null) {
                        if (passV1Vol && !chop.isExtremeWickChop) {
                            shadowSignals.add(rawGreen.copy(tier = "V1", engineVersion = "v1_shadow"))
                        }
                        if (!chop.isExtremeWickChopV2) {
                            applyV2ZeroLeakFilter(cfg, item.quoteVol24h, rawGreen, isUsStock, overlay, candles15m, candles1h, takerBuyPct)
                                ?.let { signals.add(it) }
                        }
                    }
                }

                // 策略④ 🤫 横盘吸筹偷跑（旧v1原封不动；新v2走accumMinVol24hM=2.0M）
                if (cfg.enableSidewaysAccum && candles1h.size >= 4) {
                    val rawAccum = evaluateSidewaysAccum(
                        cfg, item, candles1h, cur15mPct, oi1hPct, oi4hPct, volRatio, fundingPct,
                        vsBtcPct, takerBuyPct, structure, depthSnap, liqAnalysis, overlay, now
                    )
                    if (rawAccum != null) {
                        if (passV1Vol) {
                            shadowSignals.add(rawAccum.copy(tier = "V1", engineVersion = "v1_shadow"))
                        }
                        applyV2ZeroLeakFilter(cfg, item.quoteVol24h, rawAccum, isUsStock, overlay, candles15m, candles1h, takerBuyPct)
                            ?.let { signals.add(it) }
                    }
                }
            }

            // S 级主力背书置顶排序，其次按分数与 OI 增幅降序
            val sortedSignals = signals.sortedWith(
                compareByDescending<AltRadarSignal> { it.tier == "S" }
                    .thenByDescending { it.score }
                    .thenByDescending { it.oiChangePct }
            )
            val sortedShadowSignals = shadowSignals.sortedWith(
                compareByDescending<AltRadarSignal> { it.score }
                    .thenByDescending { it.oiChangePct }
            )

            // 界面全部/点火/推土/连阳/吸筹卡片流只展示新一代 v2 主力引擎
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

            val threshold = cfg.alertScoreThreshold.coerceIn(55, 95)
            val cooldownMs = cfg.cooldownMinutes.coerceIn(1, 720) * 60_000L
            val todayKey = AppRepository.reviewDayKey(now)

            // 第一套：上一代 v1 影子对照引擎 —— 完全静默，只写入「原胜率复盘」，不震动/不发通知/不进消息Tab/不出卡片
            for (sig in sortedShadowSignals) {
                if (sig.score < threshold) continue
                if (cfg.btcRedLightFilter && btcRedLight && sig.strategy == AltStrategyType.IGNITION && sig.vsBtcPct < 3.0) {
                    continue
                }
                val cdKey = "${sig.symbol}|${sig.strategy.name}"
                val lastAt = shadowAlertCooldownMap[cdKey] ?: 0L
                if (now - lastAt < cooldownMs) continue
                shadowAlertCooldownMap[cdKey] = now

                val todaySameCoin = repo.altShadowReviews.value.filter {
                    it.symbol == sig.symbol && AppRepository.reviewDayKey(it.createdAt) == todayKey
                }
                val pushSeq = todaySameCoin.size + 1
                val firstEntryPrice = todaySameCoin.minByOrNull { it.createdAt }?.entryPrice ?: sig.price
                val advice = buildSignalAdvice(sig, pushSeq, firstEntryPrice)
                val isUsStock = UsStockContractHelper.isUsStockContract(sig.symbol)
                val finalTags = if (isUsStock && !sig.tags.contains("🇺🇸美股合约")) {
                    listOf("🇺🇸美股合约") + sig.tags
                } else sig.tags

                repo.addAltShadowReview(
                    AltSignalReview(
                        id = now + sig.symbol.hashCode() + sig.strategy.ordinal + 500_000_000L,
                        symbol = sig.symbol,
                        exchange = sig.exchange,
                        strategy = sig.strategy,
                        score = sig.score,
                        entryPrice = sig.price,
                        maxHighPrice = sig.price,
                        lastPrice = sig.price,
                        change24hPct = sig.change24hPct,
                        adviceText = "[旧v1对照] $advice",
                        tagsSummary = finalTags.joinToString(" · "),
                        tier = "V1",
                        engineVersion = "v1_shadow",
                        createdAt = now
                    )
                )
            }

            // 第二套：新一代 v2 主力引擎 —— 写入「主胜率复盘」（默认自动传电脑）；🏆S级震动弹窗，👀A级静默出卡不震动
            for (sig in sortedSignals) {
                if (sig.score < threshold) continue
                if (cfg.btcRedLightFilter && btcRedLight && sig.strategy == AltStrategyType.IGNITION && sig.vsBtcPct < 3.0) {
                    continue
                }
                val cdKey = "${sig.symbol}|${sig.strategy.name}"
                val lastAt = alertCooldownMap[cdKey] ?: 0L
                if (now - lastAt < cooldownMs) continue

                alertCooldownMap[cdKey] = now

                val todaySameCoin = repo.altReviews.value.filter {
                    it.symbol == sig.symbol && AppRepository.reviewDayKey(it.createdAt) == todayKey
                }
                val pushSeq = todaySameCoin.size + 1
                val firstEntryPrice = todaySameCoin.minByOrNull { it.createdAt }?.entryPrice ?: sig.price
                val advice = buildSignalAdvice(sig, pushSeq, firstEntryPrice)

                val isUsStock = UsStockContractHelper.isUsStockContract(sig.symbol)
                val finalTags = if (isUsStock && !sig.tags.contains("🇺🇸美股合约")) {
                    listOf("🇺🇸美股合约") + sig.tags
                } else sig.tags

                repo.addAltSignalReview(
                    AltSignalReview(
                        id = now + sig.symbol.hashCode() + sig.strategy.ordinal,
                        symbol = sig.symbol,
                        exchange = sig.exchange,
                        strategy = sig.strategy,
                        score = sig.score,
                        entryPrice = sig.price,
                        maxHighPrice = sig.price,
                        lastPrice = sig.price,
                        change24hPct = sig.change24hPct,
                        adviceText = advice,
                        tagsSummary = finalTags.joinToString(" · "),
                        tier = sig.tier,
                        engineVersion = "v2_main",
                        createdAt = now
                    )
                )

                if (cfg.enabled && cfg.pushAlertEnabled) {
                    val alertType = when (sig.strategy) {
                        AltStrategyType.IGNITION -> "alt_ignition"
                        AltStrategyType.STEADY_CLIMB -> "alt_steady"
                        AltStrategyType.CONSECUTIVE_GREEN -> "alt_green"
                        AltStrategyType.SIDEWAYS_ACCUM -> "alt_accum"
                        AltStrategyType.RAPID_PUMP -> "alt_surge"
                        AltStrategyType.PULLBACK -> "alt_pullback"
                    }
                    val isSTier = sig.tier == "S"
                    val tierPrefix = if (isSTier) "🏆S级 " else "👀观察 "
                    val usStockTag = if (isUsStock) "【美股合约】" else ""
                    val title = "$tierPrefix${sig.strategy.label} | $usStockTag${sig.symbol} [${sig.exchange}] (${sig.score}分)"
                    val body = buildString {
                        if (isUsStock) append("标的分类：🇺🇸 美股/ETF 永续合约\n")
                        append("评级：${if (isSTier) "🏆 S级主力筹码背书（盘中重点）" else "👀 A级形态观察（无主力背书·慎追）"}\n")
                        append("现价：${FormatUtils.formatPrice(sig.price)} USDT (24h ${fmtSigned(sig.change24hPct)}%)")
                        append("\n建议：$advice")
                        append("\n信号：${finalTags.joinToString(" · ")}")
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
                        cgMode = "tv",
                        forceSilent = !isSTier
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
     * 🛡️ 箱体震荡过滤器 + 真突破绿色通道：
     * 1) 效率比 ER（12h & 24h）
     * 2) 24h 内 1h EMA20 反复穿越计数
     * 3) 24h 箱体区间上沿突破判定
     * 4) 15m 乱针互杀影线比
     * 若满足真突破绿色通道（有效站出箱体上沿 ≥1.5% 且无长上影，或 放量≥2.5x + OI≥+5% 破箱体）直接放行！
     */
    private fun analyzeChopAndBreakout(
        cfg: AltRadarConfig,
        price: Double,
        candles1h: List<Candle>,
        candles15m: List<Candle>,
        cur15m: Candle,
        volRatio: Double,
        oi15mPct: Double
    ): ChopFilterResult {
        if (!cfg.enableChopFilter || candles1h.size < 20) {
            return ChopFilterResult(false, false, false)
        }

        // 1. 过去 24h（不含最近 2h）箱体上沿（90%分位防单根插针）
        val boxSlice = candles1h.dropLast(2).takeLast(22)
        val sortedHighs = boxSlice.map { it.high }.sorted()
        val boxHigh = if (sortedHighs.isNotEmpty()) {
            sortedHighs[((sortedHighs.size - 1) * 0.90).toInt().coerceIn(0, sortedHighs.lastIndex)]
        } else 0.0

        // 2. 真突破绿色通道检测
        val curRange = (cur15m.high - cur15m.low).coerceAtLeast(1e-9)
        val curUpperWickRatio = (cur15m.high - maxOf(cur15m.open, cur15m.close)).coerceAtLeast(0.0) / curRange
        val cleanBreakout = boxHigh > 0.0 && price >= boxHigh * 1.015 && curUpperWickRatio < 0.35
        val powerBreakout = boxHigh > 0.0 && price > boxHigh * 1.003 && volRatio >= 2.5 && oi15mPct >= 5.0
        if (cleanBreakout || powerBreakout) {
            return ChopFilterResult(isChopRange = false, isExtremeWickChop = false, isTrueBreakout = true)
        }

        // 3. Kaufman Efficiency Ratio (12h & 24h)
        fun calcEr(slice: List<Candle>): Double {
            if (slice.size < 4) return 0.5
            val net = abs(slice.last().close - slice.first().open)
            var sumMove = 0.0
            for (i in 1 until slice.size) {
                sumMove += abs(slice[i].close - slice[i - 1].close)
            }
            return if (sumMove > 0.0) (net / sumMove).coerceIn(0.0, 1.0) else 0.0
        }
        val er12 = calcEr(candles1h.takeLast(12))
        val er24 = calcEr(candles1h.takeLast(24))

        // 4. 24h 内收盘价反复穿越 1h EMA20 次数
        val last24 = candles1h.takeLast(24)
        val k = 2.0 / 21.0
        var ema = candles1h.take((candles1h.size - 24).coerceAtLeast(1)).last().close
        var crosses = 0
        var prevAbove: Boolean? = null
        for (c in last24) {
            ema = c.close * k + ema * (1.0 - k)
            val above = c.close >= ema
            if (prevAbove != null && prevAbove != above) crosses++
            prevAbove = above
        }

        // 5. 15m 乱针互杀影线比（旧v1原逻辑 + 新v2修复ALLO误杀：要求单根振幅≥1.2%且ER12<0.45）
        val recent12 = candles15m.takeLast(12)
        val chopWickCountV1 = recent12.count { c ->
            val body = abs(c.close - c.open).coerceAtLeast(c.open * 0.0004)
            val wicks = ((c.high - maxOf(c.open, c.close)) + (minOf(c.open, c.close) - c.low)).coerceAtLeast(0.0)
            wicks > body * 1.8
        }
        val extremeWickChopV1 = recent12.size >= 8 && chopWickCountV1 >= (recent12.size * 0.65).toInt()

        val chopWickCountV2 = recent12.count { c ->
            val barAmpPct = if (c.low > 0.0) ((c.high - c.low) / c.low) * 100.0 else 0.0
            val body = abs(c.close - c.open).coerceAtLeast(c.open * 0.0004)
            val wicks = ((c.high - maxOf(c.open, c.close)) + (minOf(c.open, c.close) - c.low)).coerceAtLeast(0.0)
            barAmpPct >= 1.2 && wicks > body * 1.8
        }
        val extremeWickChopV2 = er12 < 0.45 && recent12.size >= 8 && chopWickCountV2 >= (recent12.size * 0.65).toInt()
        val insideBox = boxHigh > 0.0 && price <= boxHigh * 1.01

        // 新 v2 专属：早期强推土机豁免通道（近6根≥5阳 + R²≥0.88 + 涨≥1.8% 且非剧烈乱针，不被滞后1h箱体误杀）
        var earlyBulldozerV2 = false
        if (!extremeWickChopV2 && candles15m.size >= 6) {
            val w6 = candles15m.takeLast(6)
            val g6 = w6.count { it.close > it.open }
            val gain6 = if (w6.first().open > 0.0) ((w6.last().close - w6.first().open) / w6.first().open) * 100.0 else 0.0
            val n = w6.size.toDouble()
            val meanX = (n - 1.0) / 2.0
            val meanY = w6.map { it.close }.average()
            var num = 0.0
            var denX = 0.0
            var denY = 0.0
            for (i in w6.indices) {
                val dx = i - meanX
                val dy = w6[i].close - meanY
                num += dx * dy
                denX += dx * dx
                denY += dy * dy
            }
            val r2 = if (denX > 0.0 && denY > 0.0) (num * num) / (denX * denY) else 0.0
            if (g6 >= 5 && r2 >= 0.88 && gain6 >= 1.8) {
                earlyBulldozerV2 = true
            }
        }

        val isChopV1 = when (cfg.chopFilterLevel.coerceIn(0, 2)) {
            0 -> (er12 < 0.16 && er24 < 0.16 && crosses >= 6 && insideBox) || extremeWickChopV1
            2 -> (insideBox && (er12 < 0.28 || crosses >= 4)) || extremeWickChopV1
            else -> ((er12 < 0.22 && er24 < 0.22) || crosses >= 5) && insideBox || extremeWickChopV1
        }
        val rawChopV2 = when (cfg.chopFilterLevel.coerceIn(0, 2)) {
            0 -> (er12 < 0.16 && er24 < 0.16 && crosses >= 6 && insideBox) || extremeWickChopV2
            2 -> (insideBox && (er12 < 0.28 || crosses >= 4)) || extremeWickChopV2
            else -> ((er12 < 0.22 && er24 < 0.22) || crosses >= 5) && insideBox || extremeWickChopV2
        }
        val isChopV2 = if (earlyBulldozerV2) false else rawChopV2
        return ChopFilterResult(
            isChopRange = isChopV1,
            isExtremeWickChop = extremeWickChopV1,
            isTrueBreakout = false,
            isChopRangeV2 = isChopV2,
            isExtremeWickChopV2 = extremeWickChopV2
        )
    }

    /**
     * V2 零未来函数核心规则：分策略独立成交额 + 硬去毒 + 🏆 S级精选 / 👀 A级观察分级
     */
    private fun applyV2ZeroLeakFilter(
        cfg: AltRadarConfig,
        quoteVol24h: Double,
        sig: AltRadarSignal,
        isUsStock: Boolean,
        overlay: SmartMoneyOverlay,
        candles15m: List<Candle>,
        candles1h: List<Candle>,
        takerBuyPct: Double
    ): AltRadarSignal? {
        // 1. 分策略独立 24h 成交额门槛（点火 4.0M / 推土机 1.5M / 连阳 1.5M / 吸筹 2.0M）
        val reqVolM = when (sig.strategy) {
            AltStrategyType.IGNITION -> cfg.ignMinVol24hM
            AltStrategyType.STEADY_CLIMB -> cfg.steadyMinVol24hM
            AltStrategyType.CONSECUTIVE_GREEN -> cfg.greenMinVol24hM
            AltStrategyType.SIDEWAYS_ACCUM -> cfg.accumMinVol24hM
            else -> cfg.minVolume24hMillion
        }.coerceAtLeast(0.5)
        if (quoteVol24h < reqVolM * 1_000_000.0) return null

        val hasAskWall = sig.tags.any { it.contains("卖墙") }
        val hasFutPrem = sig.tags.any { it.contains("合约虚高") }
        if (hasAskWall || hasFutPrem) return null

        val spotLead = (overlay.basisPct != null && overlay.basisPct <= -0.25) ||
            sig.tags.any { it.contains("现货领涨") }
        val gLs = overlay.globalAccountLsRatio
        val tLs = overlay.topTraderLsRatio

        // 散户扎堆追多去毒（美股/现货领涨豁免）
        if (!isUsStock && !spotLead && gLs != null && gLs > 2.0) return null

        // 点火专属去毒：前 12 根已收盘逆势下跌 或 触发瞬间跌破当前根开盘价
        if (sig.strategy == AltStrategyType.IGNITION) {
            val closed = if (candles15m.size >= 2) candles15m.dropLast(1) else emptyList()
            if (closed.size >= 12) {
                val baseOpen = closed[closed.size - 12].open
                if (baseOpen > 0.0 && ((sig.price - baseOpen) / baseOpen) * 100.0 < 0.0) {
                    return null
                }
            }
            val curOpen = candles15m.lastOrNull()?.open ?: 0.0
            if (curOpen > 0.0 && sig.price < curOpen) {
                return null
            }
        }

        // S 级精选收紧：现货领涨≤-0.25% OR 大户多≥1.25且高于散户 OR 散户偏空≤1.00
        val mainForceBacking = spotLead ||
            (tLs != null && tLs >= 1.25 && (gLs == null || tLs > gLs)) ||
            (gLs != null && gLs <= 1.00)

        val isSTier = if (sig.strategy == AltStrategyType.SIDEWAYS_ACCUM) {
            val last4h = candles1h.takeLast(4)
            val minL = last4h.minOfOrNull { it.low } ?: 0.0
            val maxH = last4h.maxOfOrNull { it.high } ?: 0.0
            val amp4h = if (minL > 0.0) ((maxH - minL) / minL) * 100.0 else 99.0
            (amp4h <= 4.0 && takerBuyPct >= 60.0) || (mainForceBacking && amp4h <= 5.0)
        } else {
            mainForceBacking
        }

        val tier = if (isSTier) "S" else "A"
        val badge = if (isSTier) "🏆S级主力" else "👀A级观察"
        return sig.copy(
            tier = tier,
            engineVersion = "v2_main",
            tags = listOf(badge) + sig.tags
        )
    }

    private fun buildSmartMoneyOverlay(
        futuresPrice: Double,
        spotPrice: Double?,
        topLsRatio: Double?,
        globalLsRatio: Double?,
        depth: LiquiditySnapshot?,
        liq: LiquidationAnalysis,
        priceRising: Boolean,
        oi15mPct: Double,
        oi1hPct: Double
    ): SmartMoneyOverlay {
        var bonus = 0
        val tags = mutableListOf<String>()

        // 1. 期现价差（Spot Premium 现货领涨逼空 vs 合约虚高诱多）
        val basisPct = if (spotPrice != null && spotPrice > 0.0) {
            ((futuresPrice - spotPrice) / spotPrice) * 100.0
        } else null
        if (basisPct != null) {
            when {
                basisPct <= -0.25 -> {
                    bonus += 10
                    tags.add("💎现货领涨(${String.format(Locale.US, "%.2f", basisPct)}%)")
                }
                basisPct >= 0.50 -> {
                    bonus -= 10
                    tags.add("⚠️合约虚高(+${String.format(Locale.US, "%.2f", basisPct)}%)")
                }
            }
        }

        // 2. 大户 vs 散户多空比背离（币安）
        if (topLsRatio != null && globalLsRatio != null) {
            if (topLsRatio >= 1.20 && globalLsRatio <= 0.90) {
                bonus += 8
                tags.add("🐋大户多/散户空")
            } else if (topLsRatio <= 0.85 && globalLsRatio >= 1.40) {
                bonus -= 6
                tags.add("⚠️散户扎堆追多")
            }
        }

        // 3. 流动性买卖墙
        if (depth != null) {
            if (depth.bidAskRatio >= 1.5) {
                bonus += 6
                tags.add(if (depth.topBidPersistent) "🧱持久买墙" else "🧱买墙护盘")
            } else if (depth.topAskWallPrice > futuresPrice * 1.004 &&
                depth.topAskWallPrice < futuresPrice * 1.03 &&
                depth.bidAskRatio <= 0.65
            ) {
                bonus -= 6
                tags.add("⚠️上方卖墙")
            }
        }

        // 4. 清算地图燃料与避雷
        if (liq.shortFuelStrong) {
            bonus += 6
            tags.add("💥空头燃料足")
        }
        if (liq.nearbyLongLiqDanger) {
            bonus -= 6
            tags.add("⚠️下方多头清算")
        }

        // 5. 阶段 4 派发防接盘锁：价格上涨但 OI 明显下跌
        val oiDistributing = priceRising && (oi15mPct <= -3.0 || oi1hPct <= -4.0)
        if (oiDistributing) {
            bonus -= 15
            tags.add("⚠️OI降疑似派发")
        }

        return SmartMoneyOverlay(basisPct, topLsRatio, globalLsRatio, oiDistributing, bonus, tags)
    }

    private fun buildSignalAdvice(sig: AltRadarSignal, pushSeq: Int, firstEntryPrice: Double): String {
        val tagStr = sig.tags.joinToString(" ")
        val hasDist = tagStr.contains("派发") || tagStr.contains("合约虚高")
        if (hasDist) {
            return "⚠️ 偏高风险：存在OI下降或合约虚高，警惕诱多派发，切忌追高"
        }
        val aboveFirstPct = if (firstEntryPrice > 0.0) ((sig.price - firstEntryPrice) / firstEntryPrice) * 100.0 else 0.0
        if (pushSeq >= 2 && aboveFirstPct >= 3.0) {
            return "今日第${pushSeq}次续推(高于首推+${String.format(Locale.US, "%.1f", aboveFirstPct)}%)，趋势延续但已脱离启动位，轻仓或等回踩"
        }
        val strongResonance = tagStr.contains("现货领涨") || tagStr.contains("大户多")
        return when (sig.strategy) {
            AltStrategyType.SIDEWAYS_ACCUM ->
                if (strongResonance) "潜伏首推：价平OI偷涨+现货/大户共振，加自选盯紧放量突破"
                else "潜伏埋伏：4h横盘OI悄悄增仓，可提前加自选等第一根阳线确认"
            AltStrategyType.CONSECUTIVE_GREEN ->
                if (strongResonance) "强连阳首推：15m连续收阳+主力共振，顺势轻仓试多，止损放前低"
                else "15m连阳起势：低点步步抬高，关注回踩15m EMA5承接机会"
            AltStrategyType.STEADY_CLIMB ->
                if (strongResonance) "强推土机首推：控盘斜坡极顺+主力共振，适合顺势分批跟进"
                else "推土机前期：碎步慢牛低抛压，切忌摸空，回踩均线轻仓试多"
            AltStrategyType.IGNITION ->
                if (strongResonance) "爆发共振首推：OI+放量+现货领涨，止损放支撑下方博弈主升"
                else "放量点火突破：资金刚进场，注意控制仓位防洗盘插针"
            else -> "顺势观察，做好止损风控"
        }
    }

    /**
     * 策略①：🚀 主升点火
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
        overlay: SmartMoneyOverlay,
        now: Long
    ): AltRadarSignal? {
        if (cur15mPct < cfg.ignMin15mPct.coerceAtLeast(0.1)) return null

        var score = 0
        val tags = mutableListOf<String>()

        val oiBase = cfg.ignMinOi15mPct.coerceAtLeast(0.5)
        when {
            oi15mPct >= maxOf(15.0, oiBase * 3.0) -> { score += 28; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= maxOf(10.0, oiBase * 2.0) -> { score += 20; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= maxOf(5.0, oiBase * 1.4) -> { score += 13; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
            oi15mPct >= oiBase -> { score += 7; tags.add("OI+${String.format(Locale.US, "%.1f", oi15mPct)}%") }
        }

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

        if (vsBtcPct >= 3.0) {
            score += 12
            tags.add("强于BTC+${String.format(Locale.US, "%.1f", vsBtcPct)}%")
        } else if (vsBtcPct >= 1.5) {
            score += 7
            tags.add("抗跌+${String.format(Locale.US, "%.1f", vsBtcPct)}%")
        }

        val nearHighRatio = if (item.high24h > 0.0) item.price / item.high24h else 0.0
        if (nearHighRatio >= 0.985 && cur.close > cur.open) {
            score += 10
            tags.add("突破前高")
        }

        when {
            fundingPct <= -0.05 -> { score += 8; tags.add("负资费逼空") }
            fundingPct <= 0.01 -> { score += 4; tags.add("资费健康") }
        }

        if (takerBuyPct >= 56.0) {
            score += 6
            tags.add("买盘${takerBuyPct.toInt()}%")
        } else if (takerBuyPct < 45.0) {
            score -= 6
        }

        // 防墓碑针长上影扣分
        val fullRange = (cur.high - cur.low).coerceAtLeast(1e-9)
        val upperWick = (cur.high - maxOf(cur.open, cur.close)).coerceAtLeast(0.0)
        if (upperWick / fullRange > 0.45) {
            score -= 15
            tags.add("⚠️长上影抛压")
        }

        score += overlay.bonusScore
        tags.addAll(overlay.tags)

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
            tags = tags.distinct(),
            updatedAt = now
        )
    }

    /**
     * 策略②：🚜 推土机慢牛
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
        overlay: SmartMoneyOverlay,
        now: Long
    ): AltRadarSignal? {
        val n = cfg.steadyCandleCount.coerceIn(4, 12)
        if (candles15m.size < n + 4) return null
        val recentN = candles15m.takeLast(n)
        val baseSlice = candles15m.dropLast(n).takeLast(minOf(6, candles15m.size - n))

        val startPrice = recentN.first().open
        if (startPrice <= 0.0) return null
        val gainNPct = ((item.price - startPrice) / startPrice) * 100.0
        val minGain = minOf(cfg.steadyMinGainPct, cfg.steadyMaxGainPct)
        val maxGain = maxOf(cfg.steadyMinGainPct, cfg.steadyMaxGainPct)
        if (gainNPct !in minGain..maxGain) return null

        val maxAmp = cfg.steadyMaxSingleAmpPct.coerceIn(2.0, 30.0)
        if (recentN.any { c -> c.open > 0.0 && ((c.high - c.low) / c.open) * 100.0 > maxAmp }) return null
        if (recentN.any { c -> c.open > 0.0 && ((c.close - c.open) / c.open) * 100.0 <= -1.6 }) return null

        var score = 0
        val tags = mutableListOf<String>()

        val greenCount = recentN.count { it.close >= it.open }
        val minGreen = cfg.steadyMinGreenCount.coerceIn(3, n)
        if (greenCount < minGreen) return null
        score += if (greenCount == n) {
            tags.add("15m${n}连阳")
            26
        } else {
            tags.add("近${n}根${greenCount}阳")
            20
        }

        val r2 = calcLinearRegressionR2(recentN.map { it.close })
        val minR2 = cfg.steadyMinR2.coerceIn(0.50, 0.98)
        if (r2 < minR2) return null

        var higherLowSteps = 0
        for (i in 1 until recentN.size) {
            if (recentN[i].low >= recentN[i - 1].low * 0.997) higherLowSteps++
        }
        val needSteps = (n - 2).coerceAtLeast(2)
        when {
            r2 >= maxOf(0.88, minR2 + 0.05) && higherLowSteps >= needSteps -> {
                score += 26
                tags.add("推土机R²=${String.format(Locale.US, "%.2f", r2)}")
            }
            higherLowSteps >= (needSteps - 1).coerceAtLeast(2) -> {
                score += 18
                tags.add("稳步抬高R²=${String.format(Locale.US, "%.2f", r2)}")
            }
            else -> return null
        }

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

        val baseAvgVol = baseSlice.map { it.quoteVol }.average().coerceAtLeast(1.0)
        val climbAvgVol = recentN.map { it.quoteVol }.average()
        val mildVolRatio = climbAvgVol / baseAvgVol
        if (mildVolRatio in 1.3..5.0) {
            score += 8
            tags.add("温和放量${String.format(Locale.US, "%.1f", mildVolRatio)}x")
        }
        when {
            oi1hPct >= 5.0 -> { score += 10; tags.add("OI+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
            oi1hPct >= 2.0 -> { score += 6; tags.add("OI稳增+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
        }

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

        val hoursStr = String.format(Locale.US, "%.1fh", n * 0.25)
        tags.add("${hoursStr}+${String.format(Locale.US, "%.1f", gainNPct)}%")

        score += overlay.bonusScore
        tags.addAll(overlay.tags)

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
            tags = tags.distinct(),
            updatedAt = now
        )
    }

    /**
     * 策略③：🕯️ 连续阳线（宽容微阴换手 + 严控总回调占比，完全无视 24h 涨跌正负）
     */
    private fun evaluateConsecutiveGreen(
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
        overlay: SmartMoneyOverlay,
        now: Long
    ): AltRadarSignal? {
        val minGreen = cfg.greenMinCount.coerceIn(3, 10)
        val maxMinorReds = cfg.greenMaxMinorReds.coerceIn(0, 4)
        val maxRedDropPct = cfg.greenMaxRedDropPct.coerceIn(0.1, 3.0)
        val maxPullbackRatioPct = cfg.greenMaxPullbackRatioPct.coerceIn(5.0, 60.0)

        // 从最新一根往前回溯最多 10 根，允许夹杂少量单根微阴（不连跌、不吞没前阳）
        val collected = mutableListOf<Candle>()
        var greenCount = 0
        var minorRedCount = 0
        var prevWasRed = false
        val maxLookback = minOf(10, candles15m.size)
        val startIdx = candles15m.size - 1
        val endIdx = (candles15m.size - maxLookback).coerceAtLeast(0)

        for (i in startIdx downTo endIdx) {
            val c = candles15m[i]
            if (c.open <= 0.0) break
            if (c.close >= c.open) {
                if (c.close > c.open) greenCount++
                collected.add(c)
                prevWasRed = false
            } else {
                val dropPct = ((c.open - c.close) / c.open) * 100.0
                val prevCandleBefore = if (i > 0) candles15m[i - 1] else null
                // 微阴线不得吞没前一根阳线的开盘价
                val breaksPrevOpen = prevCandleBefore != null && prevCandleBefore.close > prevCandleBefore.open &&
                    c.close < prevCandleBefore.open * 0.998
                // 不允许连续两根阴线，不允许超幅阴线，不允许超微阴数量上限
                if (prevWasRed || dropPct > maxRedDropPct || minorRedCount >= maxMinorReds || breaksPrevOpen) {
                    break
                }
                minorRedCount++
                collected.add(c)
                prevWasRed = true
            }
        }

        // 去掉头部（最早端）可能多收的微阴，确保整波从阳线启动
        val wave = collected.reversed().dropWhile { it.close <= it.open }
        val finalGreens = wave.count { it.close > it.open }
        val finalReds = wave.count { it.close < it.open }
        if (finalGreens < minGreen || wave.size < minGreen) return null

        val startOpen = wave.first().open
        if (startOpen <= 0.0) return null
        val gainPct = ((item.price - startOpen) / startOpen) * 100.0
        if (gainPct < cfg.greenMinGainPct.coerceAtLeast(0.5)) return null
        if (oi1hPct < -1.5) return null

        // 核心总回调硬限制：整波任意时刻从阶段高点的最大回撤 ≤ 本波总涨幅 × maxPullbackRatioPct%
        var runningHigh = wave.first().high
        var maxDrawdownPct = 0.0
        for (c in wave) {
            if (c.high > runningHigh) runningHigh = c.high
            if (runningHigh > 0.0) {
                val dd = ((runningHigh - c.close) / runningHigh) * 100.0
                if (dd > maxDrawdownPct) maxDrawdownPct = dd
            }
        }
        val pullbackRatioOfGain = if (gainPct > 0.0) (maxDrawdownPct / gainPct) * 100.0 else 100.0
        if (pullbackRatioOfGain > maxPullbackRatioPct) return null

        var score = 0
        val tags = mutableListOf<String>()

        // 1. 阳线根数（最高 35 分；纯连阳满分，含微阴每根仅微扣 2 分）
        val baseGreenScore = when {
            finalGreens >= 6 -> 35
            finalGreens == 5 -> 28
            else -> 20
        }
        score += (baseGreenScore - finalReds * 2).coerceAtLeast(14)
        val streakTag = if (finalReds == 0) {
            "🕯️15m${finalGreens}纯连阳"
        } else {
            "🕯️15m${finalGreens}阳${finalReds}微阴"
        }
        tags.add(streakTag)

        // 2. 推进与低回撤控制（最高 20 分）
        if (pullbackRatioOfGain <= 15.0) {
            score += 20
            tags.add("极低回调+${String.format(Locale.US, "%.1f", gainPct)}%")
        } else {
            score += 12
            tags.add("稳步推进+${String.format(Locale.US, "%.1f", gainPct)}%")
        }

        // 3. 量能递增 + 1h OI 配合（最高 25 分）
        val preSlice = candles15m.dropLast(wave.size).takeLast(4)
        val preAvgVol = preSlice.map { it.quoteVol }.average().coerceAtLeast(1.0)
        val curAvgVol = wave.map { it.quoteVol }.average()
        if (preSlice.isNotEmpty() && curAvgVol / preAvgVol >= 1.3) {
            score += 12
            tags.add("放量${String.format(Locale.US, "%.1f", curAvgVol / preAvgVol)}x")
        }
        when {
            oi1hPct >= 3.0 -> { score += 13; tags.add("OI+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
            oi1hPct >= 0.0 -> { score += 7; tags.add("OI稳+${String.format(Locale.US, "%.1f", oi1hPct)}%") }
        }

        // 4. 阳线实体饱满度（最高 10 分）
        val greenCandles = wave.filter { it.close > it.open }
        val avgBodyRatio = greenCandles.map { c ->
            val range = (c.high - c.low).coerceAtLeast(1e-9)
            (c.close - c.open) / range
        }.average()
        if (avgBodyRatio >= 0.55) {
            score += 10
            tags.add("实体饱满")
        } else if (avgBodyRatio >= 0.42) {
            score += 5
        }

        score += overlay.bonusScore
        tags.addAll(overlay.tags)

        if (score < 60) return null

        val liqText = buildLiquiditySummary(depth, takerBuyPct)
        return AltRadarSignal(
            symbol = item.symbol,
            exchange = item.exchange,
            strategy = AltStrategyType.CONSECUTIVE_GREEN,
            score = score.coerceIn(0, 100),
            price = item.price,
            change24hPct = item.chg24hPct,
            change15mPct = cur15mPct,
            oiChangePct = oi1hPct,
            volRatio = volRatio,
            fundingRatePct = fundingPct,
            vsBtcPct = vsBtcPct,
            refStopLossPrice = wave.takeLast(3).minOf { it.low } * 0.99,
            refTargetHighPrice = structure.resistancePrice,
            supportPrice = structure.supportPrice,
            supportLabel = structure.supportLabel,
            resistancePrice = structure.resistancePrice,
            resistanceLabel = structure.resistanceLabel,
            liquiditySummary = liqText,
            liquidationSummary = liq.summary,
            tags = tags.distinct(),
            updatedAt = now
        )
    }

    /**
     * 策略④：🤫 横盘吸筹偷跑（阶段 1 潜伏：4h 价格横盘 + 1h/4h OI 悄悄暴涨）
     */
    private fun evaluateSidewaysAccum(
        cfg: AltRadarConfig,
        item: RawTicker24h,
        candles1h: List<Candle>,
        cur15mPct: Double,
        oi1hPct: Double,
        oi4hPct: Double,
        volRatio: Double,
        fundingPct: Double,
        vsBtcPct: Double,
        takerBuyPct: Double,
        structure: StructureAnalysis,
        depth: LiquiditySnapshot?,
        liq: LiquidationAnalysis,
        overlay: SmartMoneyOverlay,
        now: Long
    ): AltRadarSignal? {
        if (candles1h.size < 4) return null
        val last4h = candles1h.takeLast(4)
        val open4h = last4h.first().open
        if (open4h <= 0.0) return null
        val chg4hPct = ((item.price - open4h) / open4h) * 100.0
        if (chg4hPct !in -2.5..4.5) return null

        val high4h = last4h.maxOf { it.high }
        val low4h = last4h.minOf { it.low }.coerceAtLeast(1e-9)
        val amp4hPct = ((high4h - low4h) / low4h) * 100.0
        val maxAmp = cfg.accumMax4hAmpPct.coerceIn(2.0, 20.0)
        if (amp4hPct > maxAmp) return null

        val bestOiGain = maxOf(oi1hPct, oi4hPct)
        val minOi = cfg.accumMinOiPct.coerceIn(3.0, 100.0)
        if (bestOiGain < minOi) return null

        var score = 0
        val tags = mutableListOf<String>()

        // 1. OI 偷跑增幅（最高 38 分）
        score += when {
            bestOiGain >= maxOf(25.0, minOi * 2.2) -> { tags.add("🤫OI暴增+${String.format(Locale.US, "%.1f", bestOiGain)}%"); 38 }
            bestOiGain >= maxOf(18.0, minOi * 1.6) -> { tags.add("🤫OI激增+${String.format(Locale.US, "%.1f", bestOiGain)}%"); 30 }
            bestOiGain >= maxOf(12.0, minOi * 1.2) -> { tags.add("🤫OI偷涨+${String.format(Locale.US, "%.1f", bestOiGain)}%"); 22 }
            else -> { tags.add("OI+${String.format(Locale.US, "%.1f", bestOiGain)}%"); 16 }
        }

        // 2. 盘面压盘紧致度（最高 18 分）
        score += if (amp4hPct <= 4.0) {
            tags.add("4h极窄横盘${String.format(Locale.US, "%.1f", amp4hPct)}%")
            18
        } else {
            tags.add("4h横盘${String.format(Locale.US, "%.1f", amp4hPct)}%")
            10
        }

        // 3. 费率健康 + 买盘承接（最高 16 分）
        if (fundingPct <= 0.01) {
            score += 8
            tags.add(if (fundingPct <= -0.02) "负资费潜伏" else "资费健康")
        }
        if (takerBuyPct >= 52.0) {
            score += 8
            tags.add("暗中吃货${takerBuyPct.toInt()}%")
        }

        score += overlay.bonusScore
        tags.addAll(overlay.tags)

        if (score < 60) return null

        val liqText = buildLiquiditySummary(depth, takerBuyPct)
        return AltRadarSignal(
            symbol = item.symbol,
            exchange = item.exchange,
            strategy = AltStrategyType.SIDEWAYS_ACCUM,
            score = score.coerceIn(0, 100),
            price = item.price,
            change24hPct = item.chg24hPct,
            change15mPct = cur15mPct,
            oiChangePct = bestOiGain,
            volRatio = volRatio,
            fundingRatePct = fundingPct,
            vsBtcPct = vsBtcPct,
            refStopLossPrice = low4h * 0.99,
            refTargetHighPrice = structure.resistancePrice,
            supportPrice = low4h,
            supportLabel = "4h箱体下沿",
            resistancePrice = high4h,
            resistanceLabel = "4h箱体突破位",
            liquiditySummary = liqText,
            liquidationSummary = liq.summary,
            tags = tags.distinct(),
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

    private fun syncBinanceTradFiSymbols() {
        val raw = fetchBinanceBody("/fapi/v1/exchangeInfo") ?: return
        val symbols = JsonParser.parseString(raw).asJsonObject.getAsJsonArray("symbols") ?: return
        for (el in symbols) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val sym = o.get("symbol")?.asString ?: continue
            val subTypes = o.getAsJsonArray("underlyingSubType") ?: continue
            val isTradFi = subTypes.any { st ->
                val v = st.asString.uppercase(Locale.US)
                v.contains("TRADFI") || v.contains("EQUITY") || v.contains("STOCK")
            }
            if (isTradFi) {
                UsStockContractHelper.registerTradFiSymbol(sym)
            }
        }
        tradFiSynced = true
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

    private fun fetchBinanceSpotPrices(): Map<String, Double> {
        val req = Request.Builder()
            .url("https://api.binance.com/api/v3/ticker/price")
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyMap()
            val arr = JsonParser.parseString(resp.body?.string().orEmpty()).asJsonArray
            val map = HashMap<String, Double>(arr.size())
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString ?: continue
                if (!sym.endsWith("USDT")) continue
                val p = o.get("price")?.asString?.toDoubleOrNull() ?: continue
                map[sym] = p
            }
            return map
        }
    }

    private fun fetchBinanceLongShortRatios(symbol: String): Pair<Double?, Double?>? {
        val topRaw = fetchBinanceBody("/futures/data/topLongShortPositionRatio?symbol=$symbol&period=15m&limit=1")
        val globalRaw = fetchBinanceBody("/futures/data/globalLongShortAccountRatio?symbol=$symbol&period=15m&limit=1")
        val topRatio = topRaw?.let {
            runCatching {
                JsonParser.parseString(it).asJsonArray.lastOrNull()?.asJsonObject?.get("longShortRatio")?.asString?.toDoubleOrNull()
            }.getOrNull()
        }
        val globalRatio = globalRaw?.let {
            runCatching {
                JsonParser.parseString(it).asJsonArray.lastOrNull()?.asJsonObject?.get("longShortRatio")?.asString?.toDoubleOrNull()
            }.getOrNull()
        }
        if (topRatio == null && globalRatio == null) return null
        return topRatio to globalRatio
    }

    // ==================== Bybit Linear Full Suite ====================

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

    private fun fetchBybitSpotPrices(): Map<String, Double> {
        val req = Request.Builder()
            .url("https://api.bybit.com/v5/market/tickers?category=spot")
            .header("User-Agent", "Mozilla/5.0")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyMap()
            val list = JsonParser.parseString(resp.body?.string().orEmpty())
                .asJsonObject.getAsJsonObject("result")?.getAsJsonArray("list") ?: return emptyMap()
            val map = HashMap<String, Double>(list.size())
            for (el in list) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString?.uppercase(Locale.US) ?: continue
                if (!sym.endsWith("USDT")) continue
                val p = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
                map[sym] = p
            }
            return map
        }
    }

    private fun fetchCandles(exchange: String, symbol: String, interval: String, limit: Int): List<Candle> {
        return if (exchange == "Bybit") fetchBybitCandles(symbol, interval, limit) else fetchBinanceCandles(symbol, interval, limit)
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

        @Volatile
        private var tradFiSynced = false

        private val scanRoundCounter = AtomicInteger(0)
        private val alertCooldownMap = ConcurrentHashMap<String, Long>()
        private val shadowAlertCooldownMap = ConcurrentHashMap<String, Long>()
        private val liquidityMemoryMap = ConcurrentHashMap<String, Int>()
        private val shortPriceMemMap = ConcurrentHashMap<String, ArrayDeque<Pair<Long, Double>>>()

        private val EXCLUDED_SYMBOLS = setOf(
            "BTCUSDT", "ETHUSDT", "USDCUSDT", "FDUSDUSDT", "BUSDUSDT",
            "TUSDUSDT", "USDPUSDT", "BTCDOMUSDT", "DEFIUSDT"
        )
    }
}
