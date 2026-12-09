package com.aoying.monitor.ui

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.aoying.monitor.BuildConfig
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.data.UsStockContractHelper
import com.aoying.monitor.databinding.ItemAlertBinding
import com.aoying.monitor.databinding.ItemAltReviewDayBinding
import com.aoying.monitor.databinding.ItemAltReviewGroupBinding
import com.aoying.monitor.databinding.ItemAltSignalBinding
import com.aoying.monitor.databinding.ItemAltSurgeBinding
import com.aoying.monitor.databinding.ItemMessageBinding
import com.aoying.monitor.databinding.ItemOrderBinding
import com.aoying.monitor.databinding.ItemPnlCycleBinding
import com.aoying.monitor.model.AlertCondition
import com.aoying.monitor.model.AlertExchange
import com.aoying.monitor.model.AltRadarSignal
import com.aoying.monitor.model.AltSignalReview
import com.aoying.monitor.model.AltStrategyType
import com.aoying.monitor.model.AltSurgeCoin
import com.aoying.monitor.model.LocalMessage
import com.aoying.monitor.model.PnlCycleStatus
import com.aoying.monitor.model.PriceAlert
import com.aoying.monitor.model.TickerSnapshot
import com.aoying.monitor.model.TraderOrderItem
import com.aoying.monitor.model.TraderPnlCycle

class PriceAlertAdapter(
    private val onToggle: (PriceAlert, Boolean) -> Unit,
    private val onOpenChart: (String, AlertExchange) -> Unit,
    private val onEdit: (PriceAlert) -> Unit,
    private val onDelete: (PriceAlert) -> Unit
) : RecyclerView.Adapter<PriceAlertAdapter.VH>() {

    private var items: List<PriceAlert> = emptyList()
    private var exchangeTickers: Map<String, TickerSnapshot> = emptyMap()

    fun submit(alerts: List<PriceAlert>, tickerMap: Map<String, TickerSnapshot>) {
        items = alerts
        exchangeTickers = tickerMap
        notifyDataSetChanged()
    }

    private fun lookupTicker(exchange: AlertExchange, rawSym: String): TickerSnapshot? {
        val sym = rawSym.uppercase()
        val prefix = "${exchange.name}:"
        exchangeTickers[prefix + sym]?.let { return it }
        if (sym.startsWith("1000")) {
            exchangeTickers[prefix + sym.removePrefix("1000")]?.let { return it }
        } else {
            exchangeTickers[prefix + "1000$sym"]?.let { return it }
        }
        return null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemAlertBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        val exchange = item.exchange
        val ticker = lookupTicker(exchange, item.symbol)
        val cur = ticker?.price

        b.tvAlertExchangeBadge.text = "交易所：${exchange.label}"
        b.tvAlertExchangeBadge.setTextColor(Color.parseColor(exchange.colorHex))
        b.tvAlertSymbol.text = item.symbol
        val condStr = if (item.condition == AlertCondition.SPIKE) {
            "${item.condition.shortLabel} ${FormatUtils.formatNum(item.targetValue, 2)}%"
        } else {
            "${item.condition.shortLabel} ${FormatUtils.formatPrice(item.targetValue)}"
        }
        b.tvAlertCond.text = condStr
        b.tvAlertCond.setTextColor(
            when (item.condition) {
                AlertCondition.GTE -> Color.parseColor("#0ECB81")
                AlertCondition.LTE -> Color.parseColor("#F6465D")
                AlertCondition.SPIKE -> Color.parseColor("#F0B90B")
            }
        )

        if (cur != null) {
            b.tvAlertCurrentPrice.text = "当前现价：${FormatUtils.formatPrice(cur)} USDT"
            b.tvAlertCurrentPrice.setTextColor(
                Color.parseColor(if ((ticker.changePercent24h) >= 0.0) "#0ECB81" else "#F6465D")
            )
        } else {
            b.tvAlertCurrentPrice.text = "当前现价：拉取中..."
            b.tvAlertCurrentPrice.setTextColor(Color.parseColor("#CBD5E1"))
        }

        b.tvAlertDistance.text = when {
            item.condition == AlertCondition.SPIKE -> "1分钟波动雷达"
            cur != null && cur > 0.0 -> {
                val pct = ((item.targetValue - cur) / cur) * 100.0
                val sign = if (pct >= 0) "+" else ""
                "距目标 $sign${String.format("%.2f", pct)}%"
            }
            else -> "--"
        }

        b.tvAlertNote.visibility = if (item.note.isBlank()) View.GONE else View.VISIBLE
        b.tvAlertNote.text = "备注：${item.note}"

        val statusSuffix = if (item.triggered) " · ✅已触发" else if (item.enabled) " · 监听中" else " · 已暂停"
        b.tvAlertMeta.text = "强震动 · ${item.repeatMode.label}$statusSuffix"

        b.root.alpha = if (item.enabled) 1f else 0.58f

        b.switchAlertEnabled.setOnCheckedChangeListener(null)
        b.switchAlertEnabled.isChecked = item.enabled
        b.switchAlertEnabled.setOnCheckedChangeListener { _, checked ->
            onToggle(item, checked)
        }

        b.btnAlertChart.setOnClickListener { onOpenChart(item.symbol, exchange) }
        b.btnAlertEdit.setOnClickListener { onEdit(item) }
        b.btnAlertDelete.setOnClickListener { onDelete(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemAlertBinding) : RecyclerView.ViewHolder(binding.root)
}

class TraderOrderAdapter(
    private val onOpenChart: (String) -> Unit
) : RecyclerView.Adapter<TraderOrderAdapter.VH>() {

    private var items: List<TraderOrderItem> = emptyList()

    fun submit(list: List<TraderOrderItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemOrderBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding

        b.tvOrderBadge.text = item.badge
        val badgeColor = when {
            item.isClose && item.totalPnl >= 0 -> "#60A5FA"
            item.isClose && item.totalPnl < 0 -> "#F6465D"
            item.actionKey.contains("LONG") -> "#0ECB81"
            else -> "#F0B90B"
        }
        b.tvOrderBadge.setTextColor(Color.parseColor(badgeColor))

        b.tvOrderSymbol.text = item.symbol
        b.tvOrderTrader.text = item.traderName
        b.tvOrderDetail.text =
            "均价 ${FormatUtils.formatPrice(item.avgPrice)} | 数量 ${FormatUtils.formatNum(item.executedQty, 4)} ${item.baseAsset} | 总额 ${FormatUtils.formatNotional(item.notionalUsdt)}"

        if (item.isClose) {
            val sign = if (item.totalPnl >= 0) "+" else ""
            b.tvOrderPnl.text = "已实现盈亏：$sign${FormatUtils.formatNum(item.totalPnl, 2)} USDT"
            b.tvOrderPnl.setTextColor(
                Color.parseColor(if (item.totalPnl >= 0) "#0ECB81" else "#F6465D")
            )
            b.tvOrderPnl.visibility = View.VISIBLE
        } else {
            b.tvOrderPnl.text = ""
            b.tvOrderPnl.visibility = View.GONE
        }

        b.tvOrderTime.text = FormatUtils.formatTimeFull(item.orderTime)
        b.btnOrderChart.setOnClickListener { onOpenChart(item.symbol) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemOrderBinding) : RecyclerView.ViewHolder(binding.root)
}

class LocalMessageAdapter(
    private val onOpenChart: (symbol: String, cgMode: String) -> Unit,
    private val onMarkRead: (Long) -> Unit
) : RecyclerView.Adapter<LocalMessageAdapter.VH>() {

    private var items: List<LocalMessage> = emptyList()

    fun submit(list: List<LocalMessage>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding

        val stripColor = when (item.type) {
            "trader" -> "#0ECB81"
            "error" -> "#F6465D"
            "spike" -> "#F97316"
            else -> "#F0B90B"
        }
        b.viewMsgStrip.setBackgroundColor(Color.parseColor(stripColor))
        b.tvMsgTitle.text = if (item.unread) "● ${item.title}" else item.title
        b.tvMsgTime.text = FormatUtils.formatTimeFull(item.timestamp)
        b.tvMsgBody.text = item.body
        b.tvMsgVibLabel.text = item.vibrateLabel.ifBlank {
            if (item.vibrated) "本地通知 · 已触发震动" else "仅通知消息（未震动）"
        }
        b.root.alpha = if (item.unread) 1f else 0.78f
        b.root.setOnClickListener {
            if (item.unread) onMarkRead(item.id)
        }
        val isError = item.type == "error" || item.cgMode == "traders"
        b.btnMsgOpenChart.text = if (isError) "去熬鹰页排查↗" else "去 Legend 看盘↗"
        b.btnMsgOpenChart.setOnClickListener {
            if (item.unread) onMarkRead(item.id)
            onOpenChart(item.symbol, if (isError) "traders" else item.cgMode)
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemMessageBinding) : RecyclerView.ViewHolder(binding.root)
}

class TraderPnlCycleAdapter(
    private val onDeleteCycle: (TraderPnlCycle) -> Unit,
    private val onOpenChart: (String) -> Unit
) : RecyclerView.Adapter<TraderPnlCycleAdapter.VH>() {

    private var items: List<TraderPnlCycle> = emptyList()

    fun submit(list: List<TraderPnlCycle>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemPnlCycleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding

        val isShort = item.direction == "SHORT"
        b.tvCycleDir.text = if (isShort) "做空" else "做多"
        b.tvCycleDir.setTextColor(Color.parseColor(if (isShort) "#F6465D" else "#0ECB81"))
        b.tvCycleSymbol.text = item.symbol
        b.tvCycleSymbol.setOnClickListener { onOpenChart(item.symbol) }

        val (statusText, statusColor) = when (item.status) {
            PnlCycleStatus.OPEN_ONLY -> "🟡 持仓中" to "#F0B90B"
            PnlCycleStatus.PARTIAL_CLOSED -> "🟡 部分平仓" to "#F59E0B"
            PnlCycleStatus.FULLY_CLOSED -> "✅ 已完全平仓" to "#0ECB81"
            PnlCycleStatus.LEGACY_CLOSE -> "🔵 历史老仓平单" to "#60A5FA"
        }
        b.tvCycleStatus.text = statusText
        b.tvCycleStatus.setTextColor(Color.parseColor(statusColor))

        val totalSign = if (item.totalPnl >= 0.0) "+" else ""
        val stillOpen = item.status == PnlCycleStatus.OPEN_ONLY || item.status == PnlCycleStatus.PARTIAL_CLOSED
        val pnlPrefix = if (stillOpen) "实时盈亏：" else "本单盈亏："
        b.tvCyclePnlTotal.text = "$pnlPrefix$totalSign${FormatUtils.formatNum(item.totalPnl, 2)} USDT"
        b.tvCyclePnlTotal.setTextColor(Color.parseColor(if (item.totalPnl >= 0.0) "#0ECB81" else "#F6465D"))

        if (stillOpen && item.livePrice != null) {
            b.tvCycleLivePrice.text = "现价 ${FormatUtils.formatPrice(item.livePrice)}"
            b.tvCycleLivePrice.visibility = View.VISIBLE
        } else {
            b.tvCycleLivePrice.visibility = View.GONE
        }

        // Real-time aggregated holding price & position size
        val remainNotional = item.remainingQty * (item.livePrice ?: item.avgOpenPrice)
        b.tvCycleHoldingSummary.text = when (item.status) {
            PnlCycleStatus.OPEN_ONLY ->
                "当前总持仓：均价 ${FormatUtils.formatPrice(item.avgOpenPrice)} | 剩 ${FormatUtils.formatNum(item.remainingQty, 4)} ${item.baseAsset} (${FormatUtils.formatNotional(remainNotional)})"
            PnlCycleStatus.PARTIAL_CLOSED ->
                "当前总持仓：均价 ${FormatUtils.formatPrice(item.avgOpenPrice)} | 剩 ${FormatUtils.formatNum(item.remainingQty, 4)} ${item.baseAsset} (${FormatUtils.formatNotional(remainNotional)})"
            PnlCycleStatus.FULLY_CLOSED ->
                "累计开仓 ${item.openCount}次 @ ${FormatUtils.formatPrice(item.avgOpenPrice)} | 平仓 ${item.closeCount}次 @ ${FormatUtils.formatPrice(item.avgClosePrice)} · 已平完"
            PnlCycleStatus.LEGACY_CLOSE ->
                "历史老仓平单：平仓 ${item.closeCount}次 · 均价 ${FormatUtils.formatPrice(item.avgClosePrice)} · 总量 ${FormatUtils.formatNum(item.closeQty, 4)} ${item.baseAsset}"
        }

        val rSign = if (item.realizedPnl >= 0.0) "+" else ""
        val uSign = if (item.unrealizedPnl >= 0.0) "+" else ""
        if (stillOpen) {
            b.tvCyclePnlDetail.visibility = View.VISIBLE
            b.tvCyclePnlDetail.text =
                "开仓 ${item.openCount}次 / 平仓 ${item.closeCount}次 · 已实现 $rSign${FormatUtils.formatNum(item.realizedPnl, 2)} U | 浮盈 $uSign${FormatUtils.formatNum(item.unrealizedPnl, 2)} U"
        } else {
            b.tvCyclePnlDetail.visibility = View.GONE
        }

        // Populate every single open/close fill with exact time, action, price, size & per-fill PnL
        val container = b.cycleOrdersContainer
        container.removeAllViews()
        val ctx = container.context
        val dp = ctx.resources.displayMetrics.density
        for (ord in item.orders) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (3 * dp).toInt() }
            }

            val timeTv = TextView(ctx).apply {
                text = FormatUtils.formatTimeFull(ord.orderTime)
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#8A9BB5"))
            }

            val badgeTv = TextView(ctx).apply {
                text = " ${ord.badge} "
                textSize = 10f
                setTextColor(
                    Color.parseColor(
                        if (!ord.isClose) {
                            if (ord.direction == "SHORT") "#FCA5A5" else "#34D399"
                        } else {
                            "#F0B90B"
                        }
                    )
                )
            }

            val notional = if (ord.notionalUsdt > 0.0) ord.notionalUsdt else ord.avgPrice * ord.executedQty
            val pnlSuffix = if (ord.isClose && kotlin.math.abs(ord.realizedPnl) > 1e-6) {
                val ps = if (ord.realizedPnl >= 0.0) "+" else ""
                "  $ps${FormatUtils.formatNum(ord.realizedPnl, 1)}U"
            } else ""

            val detailTv = TextView(ctx).apply {
                text = "@${FormatUtils.formatPrice(ord.avgPrice)}  ${FormatUtils.formatNum(ord.executedQty, 4)} ${ord.baseAsset} (${FormatUtils.formatNotional(notional)})$pnlSuffix"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(
                    if (ord.isClose && kotlin.math.abs(ord.realizedPnl) > 1e-6) {
                        Color.parseColor(if (ord.realizedPnl >= 0.0) "#0ECB81" else "#F6465D")
                    } else {
                        Color.parseColor("#CBD5E1")
                    }
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            row.addView(timeTv)
            row.addView(badgeTv)
            row.addView(detailTv)
            container.addView(row)
        }

        b.btnCycleDelete.setOnClickListener { onDeleteCycle(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemPnlCycleBinding) : RecyclerView.ViewHolder(binding.root)
}

class AltSignalAdapter(
    private val onOpenChart: (String) -> Unit,
    private val onOpenHeatmap: (String) -> Unit
) : RecyclerView.Adapter<AltSignalAdapter.VH>() {

    private var items: List<AltRadarSignal> = emptyList()
    private var syncedKeys: Set<String> = emptySet()

    fun submit(list: List<AltRadarSignal>, syncedKeys: Set<String> = emptySet()) {
        items = list
        this.syncedKeys = syncedKeys
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemAltSignalBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        b.tvAltStrategy.text = item.strategy.label
        b.tvAltStrategy.setTextColor(
            Color.parseColor(
                when (item.strategy) {
                    AltStrategyType.IGNITION -> "#F0B90B"
                    AltStrategyType.STEADY_CLIMB -> "#34D399"
                    AltStrategyType.CONSECUTIVE_GREEN -> "#4ADE80"
                    AltStrategyType.SIDEWAYS_ACCUM -> "#C084FC"
                    AltStrategyType.RAPID_PUMP -> "#FB7185"
                    AltStrategyType.PULLBACK -> "#38BDF8"
                }
            )
        )
        val isUsStock = UsStockContractHelper.isUsStockContract(item.symbol)
        b.tvAltSymbol.text = if (isUsStock) "${item.symbol} [美股]" else item.symbol
        b.tvAltExchange.text = item.exchange.ifBlank { "Binance" }
        b.tvAltExchange.setTextColor(
            Color.parseColor(if (item.exchange == "Bybit") "#FDBA74" else "#93C5FD")
        )
        b.tvAltScore.text = "${item.score} 分"
        b.tvAltScore.setTextColor(
            Color.parseColor(if (item.score >= 75) "#0ECB81" else "#F0B90B")
        )

        b.tvAltPrice.text = "现价：${FormatUtils.formatPrice(item.price)} USDT"
        val s24 = if (item.change24hPct >= 0.0) "+" else ""
        val s15 = if (item.change15mPct >= 0.0) "+" else ""
        b.tvAltChange.text = "24h $s24${String.format("%.1f", item.change24hPct)}% · 15m $s15${String.format("%.1f", item.change15mPct)}%"
        b.tvAltChange.setTextColor(Color.parseColor(if (item.change24hPct >= 0.0) "#0ECB81" else "#F6465D"))

        b.tvAltTags.text = item.tags.joinToString("  ·  ")

        if (item.supportPrice > 0.0 && item.resistancePrice > 0.0) {
            val rrPart = if (item.riskRewardRatio > 0.0) {
                "  |  盈亏比 1:${String.format(java.util.Locale.US, "%.1f", item.riskRewardRatio)}"
            } else ""
            val slPart = if (item.refStopLossPrice > 0.0) {
                "\n止损：${FormatUtils.formatPrice(item.refStopLossPrice)}$rrPart"
            } else rrPart
            b.tvAltRefLevels.text =
                "支撑：${FormatUtils.formatPrice(item.supportPrice)}(${item.supportLabel})  |  压力：${FormatUtils.formatPrice(item.resistancePrice)}(${item.resistanceLabel})$slPart"
            b.tvAltRefLevels.visibility = View.VISIBLE
        } else if (item.strategy == AltStrategyType.PULLBACK && item.refStopLossPrice > 0.0 && item.refTargetHighPrice > 0.0) {
            val upsidePct = ((item.refTargetHighPrice - item.price) / item.price) * 100.0
            b.tvAltRefLevels.text =
                "参考止损：${FormatUtils.formatPrice(item.refStopLossPrice)}  |  前高目标：${FormatUtils.formatPrice(item.refTargetHighPrice)} (+${String.format("%.1f", upsidePct)}%)"
            b.tvAltRefLevels.visibility = View.VISIBLE
        } else {
            b.tvAltRefLevels.visibility = View.GONE
        }

        if (item.liquiditySummary.isNotBlank()) {
            b.tvAltLiquidity.text = "🧱 盘口：${item.liquiditySummary}"
            b.tvAltLiquidity.visibility = View.VISIBLE
        } else {
            b.tvAltLiquidity.visibility = View.GONE
        }

        if (item.liquidationSummary.isNotBlank()) {
            b.tvAltLiquidation.text = "💥 爆仓：${item.liquidationSummary}"
            b.tvAltLiquidation.visibility = View.VISIBLE
        } else {
            b.tvAltLiquidation.visibility = View.GONE
        }

        val fs = if (item.fundingRatePct >= 0.0) "+" else ""
        val syncSuffix = if (BuildConfig.IS_ADMIN_BUILD) {
            val isSynced = syncedKeys.contains("${item.symbol}|${item.strategy.name}")
            if (isSynced) " · 📡已传电脑" else " · ⏳未传"
        } else ""
        b.tvAltFunding.text = "资费 $fs${String.format("%.3f", item.fundingRatePct)}% · 强弱 ${if (item.vsBtcPct >= 0) "+" else ""}${String.format("%.1f", item.vsBtcPct)}%$syncSuffix"

        b.btnAltHeatmap.setOnClickListener { onOpenHeatmap(item.symbol) }
        b.btnAltChart.setOnClickListener { onOpenChart(item.symbol) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemAltSignalBinding) : RecyclerView.ViewHolder(binding.root)
}

class AltReviewAdapter(
    private val onOpenChart: (String) -> Unit,
    private val onOpenHeatmap: (String) -> Unit,
    private val onDeleteCoinGroup: (symbol: String, dayKey: String) -> Unit,
    private val onDeleteDay: (dayKey: String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class ReviewRow {
        data class DayHeader(
            val dayKey: String,
            val isToday: Boolean,
            val coinCount: Int,
            val pushCount: Int,
            val winRatePct: Double,
            val avgMaxPct: Double,
            val byTypeSummary: String,
            val expanded: Boolean
        ) : ReviewRow()

        data class CoinGroup(
            val dayKey: String,
            val symbol: String,
            val exchange: String,
            val pushes: List<AltSignalReview>, // chronological ascending
            val latestPrice: Double,
            val change24hPct: Double,
            val firstEntryPrice: Double,
            val maxHighPrice: Double
        ) : ReviewRow() {
            val groupKey: String get() = "$dayKey|$symbol"
            val maxGainPct: Double
                get() = if (firstEntryPrice > 0.0) ((maxHighPrice - firstEntryPrice) / firstEntryPrice) * 100.0 else 0.0
            val curGainPct: Double
                get() = if (firstEntryPrice > 0.0) ((latestPrice - firstEntryPrice) / firstEntryPrice) * 100.0 else 0.0
        }
    }

    private var rawReviews: List<AltSignalReview> = emptyList()
    private var rows: List<ReviewRow> = emptyList()

    // 历史日期默认折叠；记录用户手动展开过的历史 dayKey
    private val expandedHistoryDays = HashSet<String>()
    // 今日整组卡片默认展开；点「收起全部卡片」可整块隐藏今日币种卡片
    private var todayCardsExpanded = true
    private var forceShowToday = false
    private var syncedReviewIds: Set<Long> = emptySet()
    // 单币卡片默认折叠；记录用户手动展开的 "dayKey|symbol"
    private val expandedCoinGroups = HashSet<String>()

    fun submit(
        list: List<AltSignalReview>,
        forceShowToday: Boolean = false,
        syncedIds: Set<Long> = emptySet()
    ) {
        rawReviews = list
        this.forceShowToday = forceShowToday
        this.syncedReviewIds = syncedIds
        rebuildRows()
    }

    fun setTodayCardsExpanded(expanded: Boolean) {
        todayCardsExpanded = expanded
        rebuildRows()
    }

    private fun rebuildRows() {
        val todayKey = AppRepository.reviewDayKey(System.currentTimeMillis())
        val byDay = rawReviews.groupBy { AppRepository.reviewDayKey(it.createdAt) }
        val sortedDays = byDay.keys.sortedDescending()
        val out = mutableListOf<ReviewRow>()

        for (dayKey in sortedDays) {
            val dayItems = byDay[dayKey].orEmpty()
            val isToday = (dayKey == todayKey)
            val byCoin = dayItems.groupBy { it.symbol }
            val coinGroups = byCoin.map { (sym, list) ->
                val asc = list.sortedBy { it.createdAt }
                val latest = asc.last()
                val first = asc.first()
                ReviewRow.CoinGroup(
                    dayKey = dayKey,
                    symbol = sym,
                    exchange = latest.exchange.ifBlank { "Binance" },
                    pushes = asc,
                    latestPrice = latest.lastPrice,
                    change24hPct = latest.change24hPct,
                    firstEntryPrice = first.entryPrice,
                    maxHighPrice = asc.maxOf { it.maxHighPrice }
                )
            }.sortedByDescending { it.pushes.last().createdAt }

            if (!isToday) {
                val winCoins = coinGroups.count { it.maxGainPct >= 2.0 }
                val winRate = if (coinGroups.isNotEmpty()) (winCoins * 100.0) / coinGroups.size else 0.0
                val avgMax = if (coinGroups.isNotEmpty()) coinGroups.map { it.maxGainPct }.average() else 0.0
                val isDayExpanded = expandedHistoryDays.contains(dayKey)
                out.add(
                    ReviewRow.DayHeader(
                        dayKey = dayKey,
                        isToday = false,
                        coinCount = coinGroups.size,
                        pushCount = dayItems.size,
                        winRatePct = winRate,
                        avgMaxPct = avgMax,
                        byTypeSummary = formatByTypeWinRate(dayItems),
                        expanded = isDayExpanded
                    )
                )
                if (isDayExpanded) {
                    out.addAll(coinGroups)
                }
            } else if (todayCardsExpanded || forceShowToday) {
                out.addAll(coinGroups)
            }
        }
        rows = out
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int {
        return when (rows[position]) {
            is ReviewRow.DayHeader -> VIEW_DAY_HEADER
            is ReviewRow.CoinGroup -> VIEW_COIN_GROUP
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_DAY_HEADER) {
            DayVH(ItemAltReviewDayBinding.inflate(inflater, parent, false))
        } else {
            GroupVH(ItemAltReviewGroupBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is ReviewRow.DayHeader -> bindDayHeader((holder as DayVH).binding, row)
            is ReviewRow.CoinGroup -> bindCoinGroup((holder as GroupVH).binding, row)
        }
    }

    private fun bindDayHeader(b: ItemAltReviewDayBinding, row: ReviewRow.DayHeader) {
        val shortDay = if (row.dayKey.length >= 10) row.dayKey.substring(5) else row.dayKey
        b.tvDayFoldArrow.text = if (row.expanded) "▼" else "▶"
        b.tvDayTitle.text = "📅 $shortDay (历史) · ${row.coinCount}币/${row.pushCount}推 · 胜率${String.format(java.util.Locale.US, "%.1f", row.winRatePct)}% · 均+${String.format(java.util.Locale.US, "%.1f", row.avgMaxPct)}%"
        b.tvDayByType.text = row.byTypeSummary.ifBlank { "无分类型统计" }

        b.root.setOnClickListener {
            if (expandedHistoryDays.contains(row.dayKey)) {
                expandedHistoryDays.remove(row.dayKey)
            } else {
                expandedHistoryDays.add(row.dayKey)
            }
            rebuildRows()
        }
        b.btnDeleteDay.setOnClickListener { onDeleteDay(row.dayKey) }
    }

    private fun bindCoinGroup(b: ItemAltReviewGroupBinding, row: ReviewRow.CoinGroup) {
        val nowTimeStr = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
            .format(java.util.Date(System.currentTimeMillis()))
        b.tvGrpNowTime.text = "🕐$nowTimeStr"
        val isUsStock = UsStockContractHelper.isUsStockContract(row.symbol)
        b.tvGrpSymbol.text = if (isUsStock) "${row.symbol}[美股]" else row.symbol
        b.tvGrpExchange.text = if (row.exchange.equals("Binance", ignoreCase = true)) "BN" else row.exchange
        b.tvGrpExchange.setTextColor(
            Color.parseColor(if (row.exchange == "Bybit") "#FDBA74" else "#93C5FD")
        )
        b.tvGrpCount.text = "推${row.pushes.size}次"

        val chgSign = if (row.change24hPct >= 0.0) "+" else ""
        val chgPart = if (row.change24hPct != 0.0) " ($chgSign${String.format(java.util.Locale.US, "%.1f", row.change24hPct)}%)" else ""
        b.tvGrpLivePrice.text = "现 ${FormatUtils.formatPrice(row.latestPrice)}$chgPart"
        b.tvGrpLivePrice.setTextColor(
            Color.parseColor(if (row.change24hPct >= 0.0) "#0ECB81" else "#F6465D")
        )

        val maxPct = row.maxGainPct
        val curPct = row.curGainPct
        val maxSign = if (maxPct >= 0.0) "+" else ""
        val curSign = if (curPct >= 0.0) "+" else ""
        val ssb = SpannableStringBuilder()
        fun appendSpan(txt: String, colorHex: String, bold: Boolean = false) {
            val start = ssb.length
            ssb.append(txt)
            ssb.setSpan(ForegroundColorSpan(Color.parseColor(colorHex)), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) {
                ssb.setSpan(StyleSpan(Typeface.BOLD), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        appendSpan("首推 ${FormatUtils.formatPrice(row.firstEntryPrice)} → 最高 ${FormatUtils.formatPrice(row.maxHighPrice)} ", "#CBD5E1")
        val maxColor = when {
            maxPct >= 2.0 -> "#F0B90B"
            maxPct > 0.0 -> "#34D399"
            else -> "#94A3B8"
        }
        appendSpan("($maxSign${String.format(java.util.Locale.US, "%.2f", maxPct)}%)", maxColor, bold = maxPct >= 2.0)
        appendSpan("  |  当前 ", "#94A3B8")
        val curColor = when {
            curPct > 0.001 -> "#0ECB81"
            curPct < -0.001 -> "#F6465D"
            else -> "#94A3B8"
        }
        appendSpan("$curSign${String.format(java.util.Locale.US, "%.2f", curPct)}%", curColor, bold = true)
        if (BuildConfig.IS_ADMIN_BUILD) {
            val totalP = row.pushes.size
            val syncedP = row.pushes.count { syncedReviewIds.contains(it.id) }
            when {
                syncedP >= totalP && totalP > 0 -> appendSpan("  · 📡已传", "#0ECB81", bold = true)
                syncedP > 0 -> appendSpan("  · 📡已传$syncedP/$totalP", "#F0B90B", bold = true)
                else -> appendSpan("  · ⏳未传", "#94A3B8", bold = false)
            }
        }
        b.tvGrpSummaryLine.text = ssb

        val isExpanded = expandedCoinGroups.contains(row.groupKey)
        b.tvGrpExpandArrow.text = if (isExpanded) "▴" else "▾"
        b.reviewDetailsWrapper.visibility = if (isExpanded) View.VISIBLE else View.GONE

        if (isExpanded) {
            val container = b.reviewDetailsContainer
            container.removeAllViews()
            val ctx = container.context
            val dp = ctx.resources.displayMetrics.density
            val timeFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

            row.pushes.forEachIndexed { idx, p ->
                val block = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (7 * dp).toInt() }
                }

                val pTime = timeFmt.format(java.util.Date(p.createdAt))
                val pMax = p.maxGainPct
                val pCur = p.lastGainPct
                val stratColor = when (p.strategy) {
                    AltStrategyType.IGNITION -> "#F0B90B"
                    AltStrategyType.STEADY_CLIMB -> "#34D399"
                    AltStrategyType.CONSECUTIVE_GREEN -> "#4ADE80"
                    AltStrategyType.SIDEWAYS_ACCUM -> "#C084FC"
                    AltStrategyType.RAPID_PUMP -> "#FB7185"
                    AltStrategyType.PULLBACK -> "#38BDF8"
                }

                // Line 1: ① [策略 分数] 精确推送时间 @ 信号价 (+ 管理员版传输标记)
                val l1 = TextView(ctx).apply {
                    val syncTag = if (BuildConfig.IS_ADMIN_BUILD) {
                        if (syncedReviewIds.contains(p.id)) "  [📡已传]" else "  [⏳未传]"
                    } else ""
                    text = "${idx + 1}. [${p.strategy.label} ${p.score}分]  $pTime  @ ${FormatUtils.formatPrice(p.entryPrice)}$syncTag"
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(stratColor))
                }
                // Line 2: 独立最高盈利率 | 当前盈利率（分段绿/红/金高亮）
                val l2 = TextView(ctx).apply {
                    val ms = if (pMax >= 0) "+" else ""
                    val cs = if (pCur >= 0) "+" else ""
                    val sb = SpannableStringBuilder()
                    fun addSeg(t: String, hex: String, bold: Boolean = false) {
                        val s = sb.length
                        sb.append(t)
                        sb.setSpan(ForegroundColorSpan(Color.parseColor(hex)), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (bold) sb.setSpan(StyleSpan(Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    addSeg("   最高 ", "#94A3B8")
                    addSeg("$ms${String.format(java.util.Locale.US, "%.2f", pMax)}%", if (pMax >= 2.0) "#F0B90B" else if (pMax > 0.0) "#34D399" else "#94A3B8", pMax >= 2.0)
                    addSeg("  |  现盈亏 ", "#94A3B8")
                    val pCurHex = when {
                        pCur > 0.001 -> "#0ECB81"
                        pCur < -0.001 -> "#F6465D"
                        else -> "#94A3B8"
                    }
                    addSeg("$cs${String.format(java.util.Locale.US, "%.2f", pCur)}%", pCurHex, true)
                    text = sb
                    textSize = 10.5f
                }
                block.addView(l1)
                block.addView(l2)

                // Line 3: 💡 建议分析
                if (p.adviceText.isNotBlank()) {
                    val l3 = TextView(ctx).apply {
                        text = "   💡 建议：${p.adviceText}"
                        textSize = 10.5f
                        setTextColor(Color.parseColor("#FDE68A"))
                    }
                    block.addView(l3)
                }

                // Line 4: 指标摘要
                if (p.tagsSummary.isNotBlank()) {
                    val l4 = TextView(ctx).apply {
                        text = "   指标：${p.tagsSummary}"
                        textSize = 10f
                        setTextColor(Color.parseColor("#8A9BB5"))
                    }
                    block.addView(l4)
                }
                container.addView(block)
            }
        }

        b.reviewGroupHeader.setOnClickListener {
            if (expandedCoinGroups.contains(row.groupKey)) {
                expandedCoinGroups.remove(row.groupKey)
            } else {
                expandedCoinGroups.add(row.groupKey)
            }
            notifyItemChanged(b.root.let { rows.indexOf(row) }.coerceAtLeast(0))
        }
        b.btnGrpDelete.setOnClickListener { onDeleteCoinGroup(row.symbol, row.dayKey) }
        b.btnGrpOpenChart.setOnClickListener { onOpenChart(row.symbol) }
        b.btnGrpOpenHeatmap.setOnClickListener { onOpenHeatmap(row.symbol) }
    }

    override fun getItemCount(): Int = rows.size

    class DayVH(val binding: ItemAltReviewDayBinding) : RecyclerView.ViewHolder(binding.root)
    class GroupVH(val binding: ItemAltReviewGroupBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val VIEW_DAY_HEADER = 1
        private const val VIEW_COIN_GROUP = 2

        fun formatByTypeWinRate(items: List<AltSignalReview>): String {
            if (items.isEmpty()) return ""
            val order = listOf(
                AltStrategyType.IGNITION,
                AltStrategyType.STEADY_CLIMB,
                AltStrategyType.CONSECUTIVE_GREEN,
                AltStrategyType.SIDEWAYS_ACCUM,
                AltStrategyType.RAPID_PUMP
            )
            return order.mapNotNull { st ->
                val sub = items.filter { it.strategy == st }
                if (sub.isEmpty()) null else {
                    val wins = sub.count { it.maxGainPct >= 2.0 }
                    val rate = (wins * 100.0) / sub.size
                    "${st.shortLabel} ${String.format(java.util.Locale.US, "%.0f%%", rate)}($wins/${sub.size})"
                }
            }.joinToString(" · ")
        }
    }
}

class AltSurgeAdapter(
    private val onOpenChart: (String) -> Unit
) : RecyclerView.Adapter<AltSurgeAdapter.VH>() {

    private var items: List<AltSurgeCoin> = emptyList()

    fun submit(list: List<AltSurgeCoin>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemAltSurgeBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        val isHot = item.hitTarget || item.hitRapidPump
        b.tvSurgeRank.text = "#${position + 1}"
        b.tvSurgeRank.setTextColor(
            Color.parseColor(if (isHot) "#F0B90B" else "#8A9BB5")
        )
        val isUsStock = UsStockContractHelper.isUsStockContract(item.symbol)
        b.tvSurgeSymbol.text = if (isUsStock) "${item.baseCoin} [美股]" else item.baseCoin
        b.tvSurgeExchange.text = item.exchange
        b.tvSurgeHitBadge.visibility = if (item.hitTarget) View.VISIBLE else View.GONE

        if (item.hitRapidPump) {
            b.tvSurgeRapidBadge.text = "⚡ 短线+${String.format(java.util.Locale.US, "%.1f", item.rapidGainPct)}%"
            b.tvSurgeRapidBadge.visibility = View.VISIBLE
        } else if (item.rapidGainPct >= 3.0) {
            b.tvSurgeRapidBadge.text = "⚡+${String.format(java.util.Locale.US, "%.1f", item.rapidGainPct)}%"
            b.tvSurgeRapidBadge.visibility = View.VISIBLE
        } else {
            b.tvSurgeRapidBadge.visibility = View.GONE
        }

        val sign = if (item.change24hPct >= 0.0) "+" else ""
        b.tvSurgeChange.text = "$sign${String.format(java.util.Locale.US, "%.2f", item.change24hPct)}%"
        b.tvSurgeChange.setTextColor(
            Color.parseColor(
                when {
                    item.hitTarget -> "#F0B90B"
                    item.hitRapidPump -> "#34D399"
                    item.change24hPct >= 0.0 -> "#0ECB81"
                    else -> "#F6465D"
                }
            )
        )

        b.tvSurgePrice.text = "现价：${FormatUtils.formatPrice(item.price)} USDT"
        b.tvSurgeVol.text = "24h额：${FormatUtils.formatNotional(item.quoteVol24h)}"

        b.btnSurgeOpenChart.setOnClickListener { onOpenChart(item.symbol) }
        b.root.setOnClickListener { onOpenChart(item.symbol) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemAltSurgeBinding) : RecyclerView.ViewHolder(binding.root)
}
