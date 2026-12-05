package com.aoying.monitor.data

import com.aoying.monitor.model.PnlCycleStatus
import com.aoying.monitor.model.TickerSnapshot
import com.aoying.monitor.model.TraderPnlCycle
import com.aoying.monitor.model.TraderPnlOrderRecord
import java.util.Locale
import kotlin.math.abs

object TraderPnlCalculator {

    data class TraderPnlSummary(
        val cycles: List<TraderPnlCycle>,
        val totalRealizedPnl: Double,
        val totalUnrealizedPnl: Double,
        val openCycleCount: Int,
        val closedCycleCount: Int
    ) {
        val totalPnl: Double get() = totalRealizedPnl + totalUnrealizedPnl
    }

    fun calculate(
        portfolioId: String,
        allOrders: List<TraderPnlOrderRecord>,
        deletedGroupKeys: Set<String>,
        tickers: Map<String, TickerSnapshot>
    ): TraderPnlSummary {
        val traderOrders = allOrders.filter { it.portfolioId == portfolioId }
        if (traderOrders.isEmpty()) {
            return TraderPnlSummary(emptyList(), 0.0, 0.0, 0, 0)
        }

        val resultCycles = mutableListOf<TraderPnlCycle>()
        val grouped = traderOrders.groupBy { "${it.symbol.uppercase(Locale.US)}|${it.direction}" }

        for ((_, list) in grouped) {
            val sorted = list.sortedBy { it.orderTime }
            val buckets = mutableListOf<MutableList<TraderPnlOrderRecord>>()
            var curBucket = mutableListOf<TraderPnlOrderRecord>()
            var curOpenQty = 0.0
            var curCloseQty = 0.0

            for (ord in sorted) {
                val curFullyClosed = curOpenQty > 0.0 && curCloseQty >= curOpenQty * 0.995
                if (curBucket.isNotEmpty() && !ord.isClose && curFullyClosed) {
                    // Previous cycle fully closed -> start a fresh cycle for the new open order
                    buckets.add(curBucket)
                    curBucket = mutableListOf()
                    curOpenQty = 0.0
                    curCloseQty = 0.0
                }
                curBucket.add(ord)
                if (ord.isClose) curCloseQty += ord.executedQty else curOpenQty += ord.executedQty
            }
            if (curBucket.isNotEmpty()) {
                buckets.add(curBucket)
            }

            for (bucket in buckets) {
                val first = bucket.first()
                val last = bucket.last()
                val groupKey = "${portfolioId}|${first.symbol.uppercase(Locale.US)}|${first.direction}|${first.orderTime}"
                if (deletedGroupKeys.contains(groupKey)) continue

                var openCount = 0
                var openQty = 0.0
                var openNotional = 0.0
                var closeCount = 0
                var closeQty = 0.0
                var closeNotional = 0.0
                var reportedPnl = 0.0

                for (o in bucket) {
                    if (o.isClose) {
                        closeCount++
                        closeQty += o.executedQty
                        closeNotional += if (o.notionalUsdt > 0.0) o.notionalUsdt else o.avgPrice * o.executedQty
                        reportedPnl += o.realizedPnl
                    } else {
                        openCount++
                        openQty += o.executedQty
                        openNotional += if (o.notionalUsdt > 0.0) o.notionalUsdt else o.avgPrice * o.executedQty
                    }
                }

                val avgOpen = if (openQty > 1e-12) openNotional / openQty else 0.0
                val avgClose = if (closeQty > 1e-12) closeNotional / closeQty else 0.0
                val dirSign = if (first.direction == "SHORT") -1.0 else 1.0

                val realizedPnl = if (closeCount > 0 && abs(reportedPnl) > 1e-9) {
                    reportedPnl
                } else if (closeCount > 0 && avgOpen > 0.0 && avgClose > 0.0) {
                    (avgClose - avgOpen) * closeQty * dirSign
                } else {
                    0.0
                }

                val remainingQty = if (openQty > 0.0) (openQty - closeQty).coerceAtLeast(0.0) else 0.0
                val isStillOpen = openQty > 0.0 && remainingQty > openQty * 0.005

                val status = when {
                    openCount == 0 && closeCount > 0 -> PnlCycleStatus.LEGACY_CLOSE
                    !isStillOpen -> PnlCycleStatus.FULLY_CLOSED
                    closeCount > 0 -> PnlCycleStatus.PARTIAL_CLOSED
                    else -> PnlCycleStatus.OPEN_ONLY
                }

                val livePrice = findLivePrice(tickers, first.symbol)
                val unrealizedPnl = if (isStillOpen && livePrice != null && avgOpen > 0.0) {
                    (livePrice - avgOpen) * remainingQty * dirSign
                } else {
                    0.0
                }

                resultCycles.add(
                    TraderPnlCycle(
                        groupKey = groupKey,
                        portfolioId = portfolioId,
                        symbol = first.symbol.uppercase(Locale.US),
                        baseAsset = first.baseAsset,
                        direction = first.direction,
                        status = status,
                        openCount = openCount,
                        openQty = openQty,
                        avgOpenPrice = avgOpen,
                        openNotional = openNotional,
                        closeCount = closeCount,
                        closeQty = closeQty,
                        avgClosePrice = avgClose,
                        remainingQty = if (isStillOpen) remainingQty else 0.0,
                        realizedPnl = realizedPnl,
                        unrealizedPnl = unrealizedPnl,
                        livePrice = livePrice,
                        firstOrderTime = first.orderTime,
                        lastOrderTime = last.orderTime,
                        orders = bucket.toList()
                    )
                )
            }
        }

        val ordered = resultCycles.sortedWith(
            compareByDescending<TraderPnlCycle> {
                it.status == PnlCycleStatus.OPEN_ONLY || it.status == PnlCycleStatus.PARTIAL_CLOSED
            }.thenByDescending { it.lastOrderTime }
        )

        val totalRealized = ordered.sumOf { it.realizedPnl }
        val totalUnrealized = ordered.sumOf { it.unrealizedPnl }
        val openCnt = ordered.count {
            it.status == PnlCycleStatus.OPEN_ONLY || it.status == PnlCycleStatus.PARTIAL_CLOSED
        }
        val closedCnt = ordered.size - openCnt

        return TraderPnlSummary(
            cycles = ordered,
            totalRealizedPnl = totalRealized,
            totalUnrealizedPnl = totalUnrealized,
            openCycleCount = openCnt,
            closedCycleCount = closedCnt
        )
    }

    private fun findLivePrice(tickers: Map<String, TickerSnapshot>, rawSym: String): Double? {
        val sym = rawSym.uppercase(Locale.US)
        tickers[sym]?.price?.let { return it }
        return if (sym.startsWith("1000")) {
            tickers[sym.removePrefix("1000")]?.price
        } else {
            tickers["1000$sym"]?.price
        }
    }
}
