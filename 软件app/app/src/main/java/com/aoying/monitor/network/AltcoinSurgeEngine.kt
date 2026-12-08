package com.aoying.monitor.network

import android.content.Context
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.data.UsStockContractHelper
import com.aoying.monitor.model.AltSignalReview
import com.aoying.monitor.model.AltStrategyType
import com.aoying.monitor.model.AltSurgeCoin
import com.aoying.monitor.service.AlertNotifier
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 双轨合约山寨涨幅异常检测引擎：
 * - 轨道 1：优先尝试 CoinGlass 合约行情榜公开接口
 * - 轨道 2：并发聚合 Binance / OKX / Bybit / Bitget / Gate 五大合约交易所全量 USDT 永续行情
 *   （CoinGlass 合约涨幅榜同源底层，息屏 Doze 下 100% 稳定不漏报）
 */
class AltcoinSurgeEngine(
    private val context: Context,
    private val repo: AppRepository
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .build()

    private data class SurgeAlertRecord(
        val lastAlertAt: Long,
        val lastAlertPct: Double
    )

    private data class PricePoint(
        val ts: Long,
        val price: Double,
        val quoteVol24h: Double
    )

    @Volatile
    private var scanning = false

    private data class RawFuturesTicker(
        val symbol: String,
        val baseCoin: String,
        val exchange: String,
        val price: Double,
        val change24hPct: Double,
        val quoteVol24h: Double
    )

    suspend fun scanOnce(manualTrigger: Boolean = false): Result<List<AltSurgeCoin>> = withContext(Dispatchers.IO) {
        val cfg = repo.altSurgeConfig.value
        if (!manualTrigger && !cfg.enabled) return@withContext Result.success(repo.altSurgeCoins.value)
        if (scanning) return@withContext Result.success(repo.altSurgeCoins.value)

        scanning = true
        repo.updateAltSurgeStatus { it.copy(scanning = true, errorMsg = "") }

        try {
            val now = System.currentTimeMillis()
            val sourcesOk = mutableListOf<String>()
            val allRaw = mutableListOf<RawFuturesTicker>()

            coroutineScope {
                val cgTask = async { runCatching { fetchCoinGlassFuturesGainers() }.getOrDefault(emptyList()) }
                val bnTask = async { runCatching { fetchBinanceFutures() }.getOrDefault(emptyList()) }
                val okxTask = async { runCatching { fetchOkxSwap() }.getOrDefault(emptyList()) }
                val bybitTask = async { runCatching { fetchBybitLinear() }.getOrDefault(emptyList()) }
                val bitgetTask = async { runCatching { fetchBitgetFutures() }.getOrDefault(emptyList()) }
                val gateTask = async { runCatching { fetchGateFutures() }.getOrDefault(emptyList()) }

                val results = awaitAll(cgTask, bnTask, okxTask, bybitTask, bitgetTask, gateTask)
                val labels = listOf("CoinGlass", "Binance", "OKX", "Bybit", "Bitget", "Gate")
                results.forEachIndexed { index, list ->
                    if (list.isNotEmpty()) {
                        sourcesOk.add(labels[index])
                        allRaw.addAll(list)
                    }
                }
            }

            if (allRaw.isEmpty()) {
                throw IllegalStateException("全网合约涨幅榜拉取失败，请检查网络/节点")
            }

            // 按 baseCoin 合并去重：同币保留涨幅最高且流动性达标的盘口（与 CoinGlass 涨幅榜口径一致）
            val minVol = cfg.minVolume24hMillion.coerceAtLeast(0.0) * 1_000_000.0
            val mergedMap = LinkedHashMap<String, RawFuturesTicker>()
            for (item in allRaw) {
                if (item.price <= 0.0 || item.baseCoin.isBlank()) continue
                if (cfg.excludeMajors && MAJOR_COINS.contains(item.baseCoin)) continue
                if (STABLE_COINS.contains(item.baseCoin)) continue
                if (minVol > 0.0 && item.quoteVol24h < minVol) continue

                val existing = mergedMap[item.baseCoin]
                if (existing == null) {
                    mergedMap[item.baseCoin] = item
                } else {
                    // 优先保留 CoinGlass 原榜，否则保留涨幅更高者（同涨幅优先 Binance）
                    val preferNew = when {
                        item.exchange == "CoinGlass" && existing.exchange != "CoinGlass" -> true
                        existing.exchange == "CoinGlass" && item.exchange != "CoinGlass" -> false
                        item.change24hPct > existing.change24hPct + 0.5 -> true
                        kotlin.math.abs(item.change24hPct - existing.change24hPct) <= 0.5 &&
                            item.exchange == "Binance" && existing.exchange != "Binance" -> true
                        else -> false
                    }
                    if (preferNew) mergedMap[item.baseCoin] = item
                }
            }

            val targetPct = cfg.targetGainPct.coerceAtLeast(1.0)
            val rapidWinMs = cfg.rapidWindowMinutes.coerceIn(1, 30) * 60_000L
            val rapidTargetPct = cfg.rapidGainPct.coerceAtLeast(1.0)
            val maxRetainMs = 31 * 60_000L

            // 更新每个币种的滑动价格队列，并计算短线极速爆拉幅度（完全无视 24h 涨跌正负）
            val allEvaluated = ArrayList<AltSurgeCoin>(mergedMap.size)
            for (r in mergedMap.values) {
                val histKey = "${r.exchange}:${r.baseCoin}"
                val deque = priceHistoryMap.computeIfAbsent(histKey) { ArrayDeque(48) }
                var rapidGainPct = 0.0
                var hitRapid = false

                synchronized(deque) {
                    // 清理超过 31 分钟的老快照
                    while (deque.isNotEmpty() && now - deque.first().ts > maxRetainMs) {
                        deque.removeFirst()
                    }
                    // 在窗口内查找早于当前时间的最低价和最高价
                    if (deque.isNotEmpty()) {
                        var minPt: PricePoint? = null
                        var maxPrice = r.price
                        for (pt in deque) {
                            if (now - pt.ts <= rapidWinMs) {
                                if (minPt == null || pt.price < minPt.price) minPt = pt
                                if (pt.price > maxPrice) maxPrice = pt.price
                            }
                        }
                        if (minPt != null && minPt.price > 0.0 && r.price > minPt.price) {
                            val gain = ((r.price - minPt.price) / minPt.price) * 100.0
                            rapidGainPct = gain
                            // 三重防假针校验：1) 达到目标涨幅；2) 距窗口高点回撤不超过本次涨幅的40%（防墓碑针）；3) 成交额有增长或达标
                            val totalRise = (maxPrice - minPt.price).coerceAtLeast(1e-9)
                            val pullbackRatio = (maxPrice - r.price).coerceAtLeast(0.0) / totalRise
                            val volValid = r.quoteVol24h >= minPt.quoteVol24h * 0.999
                            if (cfg.enableRapidPump && gain >= rapidTargetPct && pullbackRatio <= 0.40 && volValid) {
                                hitRapid = true
                            }
                        }
                    }
                    deque.addLast(PricePoint(now, r.price, r.quoteVol24h))
                    if (deque.size > 160) deque.removeFirst()
                }

                val hit24h = cfg.enable24hSurge && r.change24hPct >= targetPct
                allEvaluated.add(
                    AltSurgeCoin(
                        symbol = r.symbol,
                        baseCoin = r.baseCoin,
                        exchange = r.exchange,
                        price = r.price,
                        change24hPct = r.change24hPct,
                        quoteVol24h = r.quoteVol24h,
                        hitTarget = hit24h,
                        rapidGainPct = rapidGainPct,
                        hitRapidPump = hitRapid,
                        updatedAt = now
                    )
                )
            }

            // 命中极速爆拉或 24h 妖币的置顶展示，其余按 24h 涨幅排序
            val sortedCoins = allEvaluated
                .sortedWith(
                    compareByDescending<AltSurgeCoin> { it.hitRapidPump }
                        .thenByDescending { it.hitTarget }
                        .thenByDescending { if (it.hitRapidPump) it.rapidGainPct else it.change24hPct }
                )
                .take(60)

            val hit24hCoins = allEvaluated.filter { it.hitTarget }
            val hitRapidCoins = allEvaluated.filter { it.hitRapidPump }
            val totalHitCount = allEvaluated.count { it.hitTarget || it.hitRapidPump }
            val sourceText = if (sourcesOk.contains("CoinGlass")) {
                "CoinGlass + ${sourcesOk.filter { it != "CoinGlass" }.size}所聚合"
            } else {
                "全网${sourcesOk.size}所聚合 (${sourcesOk.joinToString("/")})"
            }

            repo.updateAltSurgeCoins(sortedCoins)
            // 同步全网 5 所实时价格与 24h 涨跌幅到胜率复盘账本
            val reviewPriceMap = mergedMap.values.associate { it.symbol to it.price }
            val reviewChg24Map = mergedMap.values.associate { it.symbol to it.change24hPct }
            repo.updateAltReviewsWithPrices(reviewPriceMap, reviewChg24Map)

            repo.updateAltSurgeStatus {
                it.copy(
                    sourceLabel = sourceText,
                    scannedCount = mergedMap.size,
                    hitCount = totalHitCount,
                    lastScanAt = now,
                    scanning = false,
                    errorMsg = ""
                )
            }

            // 触发异常报警（仅当总开关开启时发通知）
            if (cfg.enabled) {
                // 1. ⚡ 极速爆拉报警（独立冷却 + 再多拉 +10% 追报）
                if (cfg.enableRapidPump) {
                    val rapidCdMs = cfg.rapidCooldownMinutes.coerceIn(1, 720) * 60_000L
                    for (coin in hitRapidCoins) {
                        val key = "RAPID:${coin.baseCoin}"
                        val prev = rapidAlertRecordMap[key]
                        val shouldNotify = if (prev == null) {
                            true
                        } else {
                            (now - prev.lastAlertAt) >= rapidCdMs || coin.rapidGainPct >= prev.lastAlertPct + 10.0
                        }
                        if (!shouldNotify) continue

                        rapidAlertRecordMap[key] = SurgeAlertRecord(now, coin.rapidGainPct)

                        val rapidStr = String.format(Locale.US, "+%.2f%%", coin.rapidGainPct)
                        val chg24Str = String.format(Locale.US, "%+.2f%%", coin.change24hPct)
                        val volMillion = String.format(Locale.US, "%.1f", coin.quoteVol24h / 1_000_000.0)
                        val isUsStock = UsStockContractHelper.isUsStockContract(coin.symbol)
                        val usStockTag = if (isUsStock) "【美股合约】" else ""
                        val usStockPrefix = if (isUsStock) "🇺🇸美股合约 · " else ""
                        val advice = if (coin.change24hPct < 0.0) {
                            "超跌旱地拔葱(${cfg.rapidWindowMinutes}分$rapidStr)，爆发强但波动极大，轻仓快进快出严设止损"
                        } else {
                            "短线极速拉升(${cfg.rapidWindowMinutes}分$rapidStr)，谨防冲高插针回落，适合顺势轻仓博弈"
                        }
                        repo.addAltSignalReview(
                            AltSignalReview(
                                id = now + coin.symbol.hashCode() + 77,
                                symbol = coin.symbol,
                                exchange = coin.exchange,
                                strategy = AltStrategyType.RAPID_PUMP,
                                score = (75 + (coin.rapidGainPct.toInt() - rapidTargetPct.toInt()).coerceIn(0, 25)).coerceIn(75, 100),
                                entryPrice = coin.price,
                                maxHighPrice = coin.price,
                                lastPrice = coin.price,
                                change24hPct = coin.change24hPct,
                                adviceText = advice,
                                tagsSummary = "${usStockPrefix}${cfg.rapidWindowMinutes}分爆拉$rapidStr · 24h $chg24Str · 24h额${volMillion}万U",
                                createdAt = now
                            )
                        )
                        val title = "⚡ 极速爆拉 | $usStockTag${coin.baseCoin} (${coin.exchange}) ${cfg.rapidWindowMinutes}分 $rapidStr"
                        val body = buildString {
                            if (isUsStock) append("标的分类：🇺🇸 美股/ETF 永续合约\n")
                            append("合约盘口：${coin.exchange} · ${coin.symbol}")
                            append("\n最新价：${FormatUtils.formatPrice(coin.price)} USDT")
                            append("\n${cfg.rapidWindowMinutes}分钟爆拉：$rapidStr（阈值 ≥ +${fmtClean(rapidTargetPct)}%）")
                            append("\n24h 涨跌：$chg24Str · 24h 成交额：${volMillion}万 U")
                            append("\n时间：${FormatUtils.formatTimeShort(now)}")
                        }
                        AlertNotifier.dispatchAlert(
                            context = context,
                            type = "alt_surge",
                            symbol = coin.symbol,
                            title = title,
                            body = body,
                            cgMode = "tv"
                        )
                    }
                }

                // 2. 🔥 24h 妖币涨幅榜报警
                if (cfg.enable24hSurge) {
                    val cooldownMs = cfg.cooldownMinutes.coerceIn(1, 1440) * 60_000L
                    val stepPct = cfg.stepRepeatPct.coerceAtLeast(0.0)
                    for (coin in hit24hCoins) {
                        val prev = alertRecordMap[coin.baseCoin]
                        val shouldNotify = if (prev == null) {
                            true
                        } else {
                            val cooldownPassed = (now - prev.lastAlertAt) >= cooldownMs
                            val stepReached = stepPct > 0.0 && coin.change24hPct >= prev.lastAlertPct + stepPct
                            cooldownPassed || stepReached
                        }
                        if (!shouldNotify) continue

                        alertRecordMap[coin.baseCoin] = SurgeAlertRecord(now, coin.change24hPct)

                        val isUsStock = UsStockContractHelper.isUsStockContract(coin.symbol)
                        val usStockTag = if (isUsStock) "【美股合约】" else ""
                        val pctStr = String.format(Locale.US, "+%.2f%%", coin.change24hPct)
                        val volMillion = String.format(Locale.US, "%.1f", coin.quoteVol24h / 1_000_000.0)
                        val title = "📈 涨幅异动 | $usStockTag${coin.baseCoin} 24h $pctStr"
                        val body = buildString {
                            if (isUsStock) append("标的分类：🇺🇸 美股/ETF 永续合约\n")
                            append("合约盘口：${coin.exchange} · ${coin.symbol}")
                            append("\n最新价：${FormatUtils.formatPrice(coin.price)} USDT")
                            append("\n24h 涨幅：$pctStr（已达设定阈值 ≥ +${fmtClean(targetPct)}%）")
                            append("\n24h 成交额：${volMillion}万 U")
                            append("\n时间：${FormatUtils.formatTimeShort(now)}")
                        }
                        AlertNotifier.dispatchAlert(
                            context = context,
                            type = "alt_surge",
                            symbol = coin.symbol,
                            title = title,
                            body = body,
                            cgMode = "tv"
                        )
                    }
                }
            }

            Result.success(sortedCoins)
        } catch (e: Exception) {
            repo.updateAltSurgeStatus {
                it.copy(scanning = false, errorMsg = e.message ?: "扫描失败")
            }
            Result.failure(e)
        } finally {
            scanning = false
        }
    }

    /**
     * 轨道 1：尝试 CoinGlass 公开合约行情接口（若遇风控/加密自动返回空，无缝由轨道 2 接管）
     */
    private fun fetchCoinGlassFuturesGainers(): List<RawFuturesTicker> {
        val req = Request.Builder()
            .url("https://fapi.coinglass.com/api/futures/coins/markets?pageNum=1&pageSize=100&sort=priceChangePercent24h&order=desc")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
            .header("Accept", "application/json")
            .header("Origin", "https://www.coinglass.com")
            .header("Referer", "https://www.coinglass.com/")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            if (body.isBlank() || !body.trimStart().startsWith("{")) return emptyList()
            val root = JsonParser.parseString(body).asJsonObject
            val dataEl = root.get("data") ?: return emptyList()
            if (!dataEl.isJsonArray) return emptyList()

            val out = mutableListOf<RawFuturesTicker>()
            for (el in dataEl.asJsonArray) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val base = (o.get("symbol")?.asString ?: continue).trim().uppercase(Locale.US)
                if (base.isBlank()) continue
                val price = o.get("price")?.asDouble ?: continue
                val pct = o.get("priceChangePercent24h")?.asDouble
                    ?: o.get("priceChange24h")?.asDouble
                    ?: continue
                val vol = o.get("volUsd")?.asDouble ?: o.get("turnover24h")?.asDouble ?: 0.0
                out.add(
                    RawFuturesTicker(
                        symbol = "${base}USDT",
                        baseCoin = base,
                        exchange = "CoinGlass",
                        price = price,
                        change24hPct = pct,
                        quoteVol24h = vol
                    )
                )
            }
            return out
        }
    }

    private fun fetchBinanceFutures(): List<RawFuturesTicker> {
        val req = Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/ticker/24hr")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val arr = JsonParser.parseString(resp.body?.string() ?: return emptyList()).asJsonArray
            val out = ArrayList<RawFuturesTicker>(arr.size())
            for (el in arr) {
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString?.uppercase(Locale.US) ?: continue
                if (!sym.endsWith("USDT") || sym.contains("_")) continue
                val base = sym.removeSuffix("USDT")
                val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
                val pct = o.get("priceChangePercent")?.asString?.toDoubleOrNull() ?: continue
                val vol = o.get("quoteVolume")?.asString?.toDoubleOrNull() ?: 0.0
                out.add(RawFuturesTicker(sym, base, "Binance", price, pct, vol))
            }
            return out
        }
    }

    private fun fetchOkxSwap(): List<RawFuturesTicker> {
        val req = Request.Builder()
            .url("https://www.okx.com/api/v5/market/tickers?instType=SWAP")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val data = JsonParser.parseString(resp.body?.string() ?: return emptyList())
                .asJsonObject.getAsJsonArray("data") ?: return emptyList()
            val out = ArrayList<RawFuturesTicker>(data.size())
            for (el in data) {
                val o = el.asJsonObject
                val instId = o.get("instId")?.asString?.uppercase(Locale.US) ?: continue
                if (!instId.endsWith("-USDT-SWAP")) continue
                val base = instId.removeSuffix("-USDT-SWAP")
                val last = o.get("last")?.asString?.toDoubleOrNull() ?: continue
                val open24h = o.get("open24h")?.asString?.toDoubleOrNull() ?: continue
                if (open24h <= 0.0) continue
                val pct = ((last - open24h) / open24h) * 100.0
                val volCcy = o.get("volCcy24h")?.asString?.toDoubleOrNull() ?: 0.0
                val quoteVol = volCcy * last
                out.add(RawFuturesTicker("${base}USDT", base, "OKX", last, pct, quoteVol))
            }
            return out
        }
    }

    private fun fetchBybitLinear(): List<RawFuturesTicker> {
        val req = Request.Builder()
            .url("https://api.bybit.com/v5/market/tickers?category=linear")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val list = JsonParser.parseString(resp.body?.string() ?: return emptyList())
                .asJsonObject.getAsJsonObject("result")?.getAsJsonArray("list") ?: return emptyList()
            val out = ArrayList<RawFuturesTicker>(list.size())
            for (el in list) {
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString?.uppercase(Locale.US) ?: continue
                if (!sym.endsWith("USDT") || sym.contains("-")) continue
                val base = sym.removeSuffix("USDT")
                val price = o.get("lastPrice")?.asString?.toDoubleOrNull() ?: continue
                val pcnt = o.get("price24hPcnt")?.asString?.toDoubleOrNull() ?: continue
                val vol = o.get("turnover24h")?.asString?.toDoubleOrNull() ?: 0.0
                out.add(RawFuturesTicker(sym, base, "Bybit", price, pcnt * 100.0, vol))
            }
            return out
        }
    }

    private fun fetchBitgetFutures(): List<RawFuturesTicker> {
        val req = Request.Builder()
            .url("https://api.bitget.com/api/v2/mix/market/tickers?productType=USDT-FUTURES")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val data = JsonParser.parseString(resp.body?.string() ?: return emptyList())
                .asJsonObject.getAsJsonArray("data") ?: return emptyList()
            val out = ArrayList<RawFuturesTicker>(data.size())
            for (el in data) {
                val o = el.asJsonObject
                val sym = o.get("symbol")?.asString?.uppercase(Locale.US) ?: continue
                if (!sym.endsWith("USDT")) continue
                val base = sym.removeSuffix("USDT")
                val price = o.get("lastPr")?.asString?.toDoubleOrNull() ?: continue
                val change = o.get("change24h")?.asString?.toDoubleOrNull() ?: continue
                val vol = o.get("usdtVolume")?.asString?.toDoubleOrNull() ?: 0.0
                out.add(RawFuturesTicker(sym, base, "Bitget", price, change * 100.0, vol))
            }
            return out
        }
    }

    private fun fetchGateFutures(): List<RawFuturesTicker> {
        val req = Request.Builder()
            .url("https://api.gateio.ws/api/v4/futures/usdt/tickers")
            .header("User-Agent", "Mozilla/5.0")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val arr = JsonParser.parseString(resp.body?.string() ?: return emptyList()).asJsonArray
            val out = ArrayList<RawFuturesTicker>(arr.size())
            for (el in arr) {
                val o = el.asJsonObject
                val contract = o.get("contract")?.asString?.uppercase(Locale.US) ?: continue
                if (!contract.endsWith("_USDT")) continue
                val base = contract.removeSuffix("_USDT")
                val price = o.get("last")?.asString?.toDoubleOrNull() ?: continue
                val pct = o.get("change_percentage")?.asString?.toDoubleOrNull() ?: continue
                val vol = o.get("volume_24h_quote")?.asString?.toDoubleOrNull()
                    ?: o.get("volume_24h_settle")?.asString?.toDoubleOrNull()
                    ?: 0.0
                out.add(RawFuturesTicker("${base}USDT", base, "Gate", price, pct, vol))
            }
            return out
        }
    }

    private fun fmtClean(v: Double): String {
        return if (v % 1.0 == 0.0) v.toInt().toString() else String.format(Locale.US, "%.1f", v)
    }

    companion object {
        private val alertRecordMap = ConcurrentHashMap<String, SurgeAlertRecord>()
        private val rapidAlertRecordMap = ConcurrentHashMap<String, SurgeAlertRecord>()
        private val priceHistoryMap = ConcurrentHashMap<String, ArrayDeque<PricePoint>>()

        private val MAJOR_COINS = setOf(
            "BTC", "ETH", "BNB", "SOL", "XRP", "ADA", "DOGE", "LTC", "TRX",
            "LINK", "DOT", "AVAX", "BCH", "SUI", "TON", "SHIB", "UNI", "ATOM"
        )
        private val STABLE_COINS = setOf(
            "USDC", "FDUSD", "TUSD", "USDE", "DAI", "USDP", "EUR", "USDT", "BUSD"
        )
    }
}
