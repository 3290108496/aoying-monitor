package com.aoying.monitor.ui

import android.graphics.Color
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.databinding.ItemAlertBinding
import com.aoying.monitor.databinding.ItemAltReviewBinding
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
    private val onOpenHeatmap: (String) -> Unit,
    private val onQuickAlert: (AltRadarSignal) -> Unit
) : RecyclerView.Adapter<AltSignalAdapter.VH>() {

    private var items: List<AltRadarSignal> = emptyList()

    fun submit(list: List<AltRadarSignal>) {
        items = list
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
                    AltStrategyType.PULLBACK -> "#38BDF8"
                }
            )
        )
        b.tvAltSymbol.text = item.symbol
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
        b.tvAltFunding.text = "资费 $fs${String.format("%.3f", item.fundingRatePct)}% · 强弱 ${if (item.vsBtcPct >= 0) "+" else ""}${String.format("%.1f", item.vsBtcPct)}%"

        b.btnAltHeatmap.setOnClickListener { onOpenHeatmap(item.symbol) }
        b.btnAltChart.setOnClickListener { onOpenChart(item.symbol) }
        b.btnAltAddAlert.setOnClickListener { onQuickAlert(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemAltSignalBinding) : RecyclerView.ViewHolder(binding.root)
}

class AltReviewAdapter(
    private val onOpenChart: (String) -> Unit
) : RecyclerView.Adapter<AltReviewAdapter.VH>() {

    private var items: List<AltSignalReview> = emptyList()

    fun submit(list: List<AltSignalReview>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemAltReviewBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        b.tvRevStrategy.text = item.strategy.shortLabel
        b.tvRevSymbol.text = item.symbol
        b.tvRevScore.text = "${item.score}分"

        val maxPct = item.maxGainPct
        val curPct = item.lastGainPct
        b.tvRevMaxGain.text = "最高 ${if (maxPct >= 0) "+" else ""}${String.format("%.2f", maxPct)}%"
        b.tvRevMaxGain.setTextColor(Color.parseColor(if (maxPct >= 2.0) "#0ECB81" else "#F0B90B"))

        val curSign = if (curPct >= 0) "+" else ""
        b.tvRevPrices.text =
            "信号价 ${FormatUtils.formatPrice(item.entryPrice)} → 现价 ${FormatUtils.formatPrice(item.lastPrice)} ($curSign${String.format("%.2f", curPct)}%)"
        b.tvRevMeta.text = "${FormatUtils.formatTimeFull(item.createdAt)} · ${item.tagsSummary}"
        b.root.setOnClickListener { onOpenChart(item.symbol) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemAltReviewBinding) : RecyclerView.ViewHolder(binding.root)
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
        b.tvSurgeSymbol.text = item.baseCoin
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
