package com.aoying.monitor.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.TraderPnlCalculator
import com.aoying.monitor.databinding.ActivityTraderPnlBinding
import com.aoying.monitor.model.TraderConfig
import com.aoying.monitor.network.BinanceCopyTradeEngine
import com.aoying.monitor.service.AlertNotifier
import kotlinx.coroutines.launch

class TraderPnlActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTraderPnlBinding
    private lateinit var repo: AppRepository
    private lateinit var adapter: TraderPnlCycleAdapter

    private var portfolioId: String = ""
    private var traderName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTraderPnlBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = AppRepository.getInstance(this)
        portfolioId = intent.getStringExtra(EXTRA_PORTFOLIO_ID)?.trim().orEmpty()
        traderName = intent.getStringExtra(EXTRA_TRADER_NAME)?.trim().orEmpty()
        if (portfolioId.isEmpty()) {
            finish()
            return
        }
        val displayName = traderName.ifEmpty { "博主 #${portfolioId.takeLast(4)}" }
        binding.tvPnlPageTitle.text = "$displayName · 盈亏记录"

        binding.btnPnlBack.setOnClickListener { finish() }

        adapter = TraderPnlCycleAdapter(
            onDeleteCycle = { cycle ->
                AlertDialog.Builder(this)
                    .setTitle("删除该单盈亏")
                    .setMessage("确认删除 ${cycle.symbol}（${if (cycle.direction == "SHORT") "做空" else "做多"}）的盈亏记录？\n（如误删可点右上角「🔄 重拉48h」恢复）")
                    .setPositiveButton("删除") { _, _ ->
                        repo.deletePnlGroup(cycle.groupKey)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            },
            onOpenChart = { sym ->
                val openIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(AlertNotifier.EXTRA_OPEN_SYMBOL, sym)
                    putExtra(AlertNotifier.EXTRA_CG_MODE, "tv")
                }
                startActivity(openIntent)
                finish()
            }
        )
        binding.rvPnlCycles.layoutManager = LinearLayoutManager(this)
        binding.rvPnlCycles.adapter = adapter

        binding.btnPnlRefetch48h.setOnClickListener {
            binding.btnPnlRefetch48h.isEnabled = false
            binding.btnPnlRefetch48h.text = "拉取中..."
            lifecycleScope.launch {
                val trader = TraderConfig(id = portfolioId, name = displayName, enabled = true)
                val engine = BinanceCopyTradeEngine(this@TraderPnlActivity, repo, lifecycleScope)
                val res = engine.refetchTrader48hForPnl(trader)
                binding.btnPnlRefetch48h.isEnabled = true
                binding.btnPnlRefetch48h.text = "🔄 重拉48h"
                res.onSuccess { count ->
                    renderCycles()
                    Toast.makeText(this@TraderPnlActivity, "✅ 已拉取近48h共 $count 条开平单", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this@TraderPnlActivity, "拉取失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnPnlClearAll.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("一键清除全部盈亏")
                .setMessage("确认清空 $displayName 当前的全部盈亏记录？\n后续新开的/新平的单子会重新累计（如误删可点右上角「🔄 重拉48h」恢复近48小时记录）。")
                .setPositiveButton("确认清空") { _, _ ->
                    repo.clearTraderPnl(portfolioId)
                    renderCycles()
                    Toast.makeText(this, "已清除 $displayName 全部盈亏记录", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        renderCycles()
        observeLiveUpdates()
    }

    private fun observeLiveUpdates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.pnlOrders.collect { renderCycles() } }
                launch { repo.deletedPnlGroups.collect { renderCycles() } }
                launch { repo.tickers.collect { renderCycles() } }
            }
        }
    }

    private fun renderCycles() {
        val summary = TraderPnlCalculator.calculate(
            portfolioId = portfolioId,
            allOrders = repo.pnlOrders.value,
            deletedGroupKeys = repo.deletedPnlGroups.value,
            tickers = repo.tickers.value
        )
        binding.tvPnlCounts.text = "持仓 ${summary.openCycleCount} · 完结 ${summary.closedCycleCount}"
        adapter.submit(summary.cycles)
        binding.tvPnlEmpty.visibility = if (summary.cycles.isEmpty()) View.VISIBLE else View.GONE
    }

    companion object {
        const val EXTRA_PORTFOLIO_ID = "extra_portfolio_id"
        const val EXTRA_TRADER_NAME = "extra_trader_name"
    }
}
