package com.aoying.monitor.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.databinding.ItemAlertBinding
import com.aoying.monitor.databinding.ItemMessageBinding
import com.aoying.monitor.databinding.ItemOrderBinding
import com.aoying.monitor.model.AlertCondition
import com.aoying.monitor.model.LocalMessage
import com.aoying.monitor.model.PriceAlert
import com.aoying.monitor.model.TickerSnapshot
import com.aoying.monitor.model.TraderOrderItem

class PriceAlertAdapter(
    private val onToggle: (PriceAlert, Boolean) -> Unit,
    private val onOpenChart: (String) -> Unit,
    private val onDelete: (PriceAlert) -> Unit
) : RecyclerView.Adapter<PriceAlertAdapter.VH>() {

    private var items: List<PriceAlert> = emptyList()
    private var tickers: Map<String, TickerSnapshot> = emptyMap()

    fun submit(alerts: List<PriceAlert>, tickerMap: Map<String, TickerSnapshot>) {
        items = alerts
        tickers = tickerMap
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemAlertBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        val cur = tickers[item.symbol]?.price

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

        b.tvAlertCurrentPrice.text = if (cur != null) {
            "当前现价：${FormatUtils.formatPrice(cur)} USDT"
        } else {
            "当前现价：等待行情..."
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

        b.btnAlertChart.setOnClickListener { onOpenChart(item.symbol) }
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
    private val onOpenChart: (symbol: String, cgMode: String) -> Unit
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
            "spike" -> "#F6465D"
            else -> "#F0B90B"
        }
        b.viewMsgStrip.setBackgroundColor(Color.parseColor(stripColor))
        b.tvMsgTitle.text = if (item.unread) "● ${item.title}" else item.title
        b.tvMsgTime.text = FormatUtils.formatTimeFull(item.timestamp)
        b.tvMsgBody.text = item.body
        b.btnMsgOpenChart.setOnClickListener {
            onOpenChart(item.symbol, item.cgMode)
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemMessageBinding) : RecyclerView.ViewHolder(binding.root)
}
