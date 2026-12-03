package com.aoying.monitor.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.aoying.monitor.R
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.data.FormatUtils
import com.aoying.monitor.databinding.ActivityMainBinding
import com.aoying.monitor.databinding.DialogAddAlertBinding
import com.aoying.monitor.databinding.DialogAddTraderBinding
import com.aoying.monitor.model.AlertCondition
import com.aoying.monitor.model.NotifyMode
import com.aoying.monitor.model.PriceAlert
import com.aoying.monitor.model.RepeatMode
import com.aoying.monitor.network.BinancePriceWsClient
import com.aoying.monitor.service.AlertNotifier
import com.aoying.monitor.service.MonitorForegroundService
import com.aoying.monitor.service.VibrationHelper
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: AppRepository

    private lateinit var alertAdapter: PriceAlertAdapter
    private lateinit var orderAdapter: TraderOrderAdapter
    private lateinit var messageAdapter: LocalMessageAdapter

    private val quickCoins = mutableListOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "DOGEUSDT", "PEPEUSDT")
    private val coinChipViews = LinkedHashMap<String, TextView>()
    private var currentSymbol = "BTCUSDT"
    private var currentCgMode = "tv" // "tv" (Legend) | "heatmap" | "overview"
    private var currentMsgFilter = "all"

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "未授予通知权限，息屏弹窗提醒将无法显示", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = AppRepository.getInstance(this)

        setupCoinGlassWebView()
        setupBottomNavigation()
        setupChartControls()
        setupAlertsTab()
        setupTradersTab()
        setupMessagesTab()
        setupBackNavigation()
        observeStateFlows()

        requestNotificationPermissionIfNeeded()

        if (repo.settings.value.monitoringEnabled) {
            MonitorForegroundService.start(this)
        }

        handleIncomingIntent(intent)
        loadCoinGlassPage(currentSymbol, currentCgMode)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(AlertNotifier.EXTRA_STOP_VIBRATION, false)) {
            VibrationHelper.cancel(this)
        }
        val sym = intent.getStringExtra(AlertNotifier.EXTRA_OPEN_SYMBOL)
        val mode = intent.getStringExtra(AlertNotifier.EXTRA_CG_MODE)
        if (mode == "traders") {
            binding.bottomNav.selectedItemId = R.id.nav_traders
        } else if (!sym.isNullOrBlank()) {
            jumpToCoinGlass(sym, mode ?: "tv")
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupCoinGlassWebView() {
        val wv = binding.coinGlassWebView
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    binding.webProgress.visibility = View.VISIBLE
                    binding.webProgress.progress = newProgress
                } else {
                    binding.webProgress.visibility = View.GONE
                }
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                syncSymbolFromWebUrl(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                syncSymbolFromWebUrl(url)
            }
        }
    }

    private fun syncSymbolFromWebUrl(url: String?) {
        if (url.isNullOrBlank()) return
        binding.tvCgUrl.text = url.removePrefix("https://").removePrefix("www.")
        val detected = FormatUtils.extractSymbolFromCoinGlassUrl(url)
        if (detected != null && detected != currentSymbol) {
            currentSymbol = detected
            if (!quickCoins.contains(detected)) {
                quickCoins.add(0, detected)
            }
            renderCoinChips()
            updateChartHeaderOverlay()
        }
    }

    private fun buildCoinGlassUrl(symbol: String, mode: String): String {
        val cleanSym = FormatUtils.normalizeSymbol(symbol)
        val base = FormatUtils.extractBaseAsset(cleanSym)
        return when (mode) {
            "heatmap" -> "https://www.coinglass.com/zh/pro/futures/LiquidationHeatMap"
            "overview" -> "https://www.coinglass.com/zh/currencies/$base"
            else -> "https://legend.coinglass.com/zh?symbol=BINANCE:$cleanSym"
        }
    }

    private fun loadCoinGlassPage(symbol: String, mode: String) {
        currentSymbol = FormatUtils.normalizeSymbol(symbol)
        currentCgMode = mode
        if (!quickCoins.contains(currentSymbol)) {
            quickCoins.add(0, currentSymbol)
        }
        val url = buildCoinGlassUrl(currentSymbol, currentCgMode)
        binding.tvCgUrl.text = url.removePrefix("https://").removePrefix("www.")
        binding.coinGlassWebView.loadUrl(url)
        renderCoinChips()
        updateModeButtons()
        updateChartHeaderOverlay()
    }

    private fun jumpToCoinGlass(symbol: String, mode: String = "tv") {
        binding.bottomNav.selectedItemId = R.id.nav_chart
        loadCoinGlassPage(symbol, mode)
    }

    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabChart.visibility = if (item.itemId == R.id.nav_chart) View.VISIBLE else View.GONE
            binding.tabAlerts.visibility = if (item.itemId == R.id.nav_alerts) View.VISIBLE else View.GONE
            binding.tabTraders.visibility = if (item.itemId == R.id.nav_traders) View.VISIBLE else View.GONE
            binding.tabMessages.visibility = if (item.itemId == R.id.nav_messages) View.VISIBLE else View.GONE
            true
        }
    }

    private fun setupChartControls() {
        binding.btnQuickAlert.setOnClickListener {
            showAlertEditorDialog(editAlert = null, defaultSymbol = currentSymbol)
        }
        binding.btnCgRefresh.setOnClickListener {
            binding.coinGlassWebView.reload()
        }
        binding.btnModeTv.setOnClickListener { loadCoinGlassPage(currentSymbol, "tv") }
        binding.btnModeHeatmap.setOnClickListener { loadCoinGlassPage(currentSymbol, "heatmap") }
        binding.btnModeOverview.setOnClickListener { loadCoinGlassPage(currentSymbol, "overview") }
        renderCoinChips()
        updateModeButtons()
    }

    private fun renderCoinChips() {
        val container = binding.coinChipContainer
        container.removeAllViews()
        coinChipViews.clear()
        val tickers = repo.tickers.value
        val dp = resources.displayMetrics.density

        for (sym in quickCoins) {
            val tv = TextView(this).apply {
                val base = FormatUtils.extractBaseAsset(sym)
                val price = tickers[sym]?.price
                text = if (price != null) "$base ${FormatUtils.formatPrice(price)}" else base
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
                val active = sym == currentSymbol
                setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
                setTextColor(Color.parseColor(if (active) "#F0B90B" else "#CBD5E1"))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
                layoutParams = lp
                setOnClickListener { loadCoinGlassPage(sym, currentCgMode) }
            }
            coinChipViews[sym] = tv
            container.addView(tv)
        }

        // Custom symbol button
        val customBtn = TextView(this).apply {
            text = "+ 搜币"
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(Color.parseColor("#93C5FD"))
            setOnClickListener { showCustomCoinDialog() }
        }
        container.addView(customBtn)
    }

    private fun refreshCoinChipPrices() {
        val tickers = repo.tickers.value
        for ((sym, tv) in coinChipViews) {
            val base = FormatUtils.extractBaseAsset(sym)
            val price = tickers[sym]?.price
            tv.text = if (price != null) "$base ${FormatUtils.formatPrice(price)}" else base
        }
    }

    private fun showCustomCoinDialog() {
        val input = EditText(this).apply {
            hint = "输入币种如 SUI / XRP / WIFUSDT"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A9BB5"))
            setPadding(36, 28, 36, 28)
        }
        AlertDialog.Builder(this)
            .setTitle("切换 CoinGlass 币种")
            .setView(input)
            .setPositiveButton("切过去") { _, _ ->
                val sym = FormatUtils.normalizeSymbol(input.text.toString())
                loadCoinGlassPage(sym, currentCgMode)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun updateModeButtons() {
        fun style(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }
        style(binding.btnModeTv, currentCgMode == "tv")
        style(binding.btnModeHeatmap, currentCgMode == "heatmap")
        style(binding.btnModeOverview, currentCgMode == "overview")
    }

    private fun updateChartHeaderOverlay() {
        val ticker = repo.tickers.value[currentSymbol]
        if (ticker != null) {
            binding.tvLivePrice.text = FormatUtils.formatPrice(ticker.price)
            val sign = if (ticker.changePercent24h >= 0) "+" else ""
            binding.tvLiveChg.text = "$sign${String.format("%.2f", ticker.changePercent24h)}%"
            val c = Color.parseColor(if (ticker.changePercent24h >= 0) "#0ECB81" else "#F6465D")
            binding.tvLivePrice.setTextColor(c)
            binding.tvLiveChg.setTextColor(c)
        } else {
            binding.tvLivePrice.text = "--"
            binding.tvLiveChg.text = ""
        }

        // Trader position overlay for current symbol
        val matchingPositions = repo.positions.value.filter { it.symbol.equals(currentSymbol, ignoreCase = true) }
        if (matchingPositions.isNotEmpty()) {
            val p = matchingPositions.first()
            val dir = if (p.positionSide.equals("SHORT", true)) "持空" else "持多"
            val sign = if (p.unrealizedProfit >= 0) "+" else ""
            binding.tvTraderOverlay.text =
                "🦅 ${p.traderName} $dir ${FormatUtils.formatNum(p.positionAmount, 4)} @ ${FormatUtils.formatPrice(p.entryPrice)} (${p.leverage}x) | 浮盈 $sign${FormatUtils.formatNum(p.unrealizedProfit, 1)} U"
        } else {
            val activeTraders = repo.traders.value.count { it.enabled }
            binding.tvTraderOverlay.text = "🦅 监控中（${activeTraders}位博主）· 当前在 $currentSymbol 暂无公开持仓"
        }

        // Active price alerts strip for current symbol
        val symAlerts = repo.alerts.value.filter { it.symbol.equals(currentSymbol, true) && it.enabled }
        if (symAlerts.isNotEmpty()) {
            val summary = symAlerts.joinToString("  |  ") { a ->
                val valTxt = if (a.condition == AlertCondition.SPIKE) "${a.targetValue}%" else FormatUtils.formatPrice(a.targetValue)
                "🔔 ${a.condition.shortLabel}$valTxt"
            }
            binding.tvSymbolAlertsStrip.text = summary
            binding.tvSymbolAlertsStrip.visibility = View.VISIBLE
        } else {
            binding.tvSymbolAlertsStrip.visibility = View.GONE
        }
    }

    private fun setupAlertsTab() {
        alertAdapter = PriceAlertAdapter(
            onToggle = { alert, checked ->
                repo.updateAlert(alert.id) {
                    it.copy(enabled = checked, triggered = if (checked) false else it.triggered)
                }
            },
            onOpenChart = { sym -> jumpToCoinGlass(sym, "tv") },
            onEdit = { alert -> showAlertEditorDialog(editAlert = alert, defaultSymbol = alert.symbol) },
            onDelete = { alert -> repo.deleteAlert(alert.id) }
        )
        binding.rvAlerts.layoutManager = LinearLayoutManager(this)
        binding.rvAlerts.adapter = alertAdapter

        binding.btnNewAlert.setOnClickListener {
            showAlertEditorDialog(editAlert = null, defaultSymbol = currentSymbol)
        }

        binding.switchMasterMonitor.setOnCheckedChangeListener { _, isChecked ->
            repo.updateSettings { it.copy(monitoringEnabled = isChecked) }
            if (isChecked) {
                MonitorForegroundService.start(this)
            } else {
                MonitorForegroundService.stop(this)
            }
        }

        binding.btnCoinModeVib.setOnClickListener { setCoinNotifyMode(NotifyMode.NOTIFY_AND_VIBRATE) }
        binding.btnCoinModeOnly.setOnClickListener { setCoinNotifyMode(NotifyMode.NOTIFY_ONLY) }
    }

    private fun showAlertEditorDialog(editAlert: PriceAlert? = null, defaultSymbol: String = currentSymbol) {
        val db = DialogAddAlertBinding.inflate(layoutInflater)
        val initialSym = FormatUtils.normalizeSymbol(editAlert?.symbol ?: defaultSymbol)
        db.etAlertSymbol.setText(initialSym)

        val condList = AlertCondition.values()
        db.spinnerAlertCond.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            condList.map { it.label }
        )

        val repeatList = RepeatMode.values()
        db.spinnerRepeatMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            repeatList.map { it.label }
        )

        if (editAlert != null) {
            db.spinnerAlertCond.setSelection(editAlert.condition.ordinal)
            db.spinnerRepeatMode.setSelection(editAlert.repeatMode.ordinal)
            val targetStr = if (editAlert.condition == AlertCondition.SPIKE) {
                FormatUtils.formatNum(editAlert.targetValue, 2).replace(",", "")
            } else {
                FormatUtils.formatPrice(editAlert.targetValue).replace(",", "")
            }
            db.etAlertTarget.setText(targetStr)
            db.etAlertNote.setText(editAlert.note)
            db.tvDialogTargetLabel.text =
                if (editAlert.condition == AlertCondition.SPIKE) "1分钟涨跌幅阈值 (%)" else "目标点位 (USDT)"
        }

        var fetchJob: Job? = null
        var autoFilledNewTarget = editAlert != null

        fun refreshPriceBanner(allowRemoteFetch: Boolean) {
            val raw = db.etAlertSymbol.text.toString().trim()
            if (raw.isEmpty()) {
                db.tvDialogLivePrice.text = "请输入币种"
                db.tvDialogLiveChg.text = ""
                return
            }
            val sym = FormatUtils.normalizeSymbol(raw)
            val snap = repo.tickers.value[sym]
            db.tvDialogFeedSource.text = repo.runtimeStatus.value.priceFeedSource

            if (snap != null) {
                db.tvDialogLivePrice.text = "${FormatUtils.formatPrice(snap.price)} USDT"
                val sign = if (snap.changePercent24h >= 0) "+" else ""
                db.tvDialogLiveChg.text = "$sign${String.format(Locale.US, "%.2f", snap.changePercent24h)}%"
                val color = Color.parseColor(if (snap.changePercent24h >= 0) "#0ECB81" else "#F6465D")
                db.tvDialogLivePrice.setTextColor(color)
                db.tvDialogLiveChg.setTextColor(color)

                if (!autoFilledNewTarget && db.etAlertTarget.text.isNullOrBlank()) {
                    autoFilledNewTarget = true
                    db.etAlertTarget.setText(FormatUtils.formatPrice(snap.price * 1.005).replace(",", ""))
                }
            } else {
                db.tvDialogLivePrice.text = "正在拉取 $sym 现价..."
                db.tvDialogLivePrice.setTextColor(Color.parseColor("#8A9BB5"))
                db.tvDialogLiveChg.text = ""

                if (allowRemoteFetch) {
                    fetchJob?.cancel()
                    fetchJob = lifecycleScope.launch {
                        delay(350L)
                        val fetched = BinancePriceWsClient.fetchSingleSymbolRest(sym)
                        if (fetched != null) {
                            repo.updateTickers(mapOf(sym to fetched))
                            refreshPriceBanner(allowRemoteFetch = false)
                        } else {
                            db.tvDialogLivePrice.text = "暂未查到 $sym（请检查币种名或节点）"
                            db.tvDialogLivePrice.setTextColor(Color.parseColor("#FCA5A5"))
                        }
                    }
                }
            }
        }

        fun applyPercent(pct: Double) {
            val sym = FormatUtils.normalizeSymbol(db.etAlertSymbol.text.toString())
            val cur = repo.getPrice(sym)
            if (cur == null) {
                Toast.makeText(this, "正在拉取 $sym 实时价，请稍候 1 秒再试", Toast.LENGTH_SHORT).show()
                refreshPriceBanner(allowRemoteFetch = true)
                return
            }
            db.spinnerAlertCond.setSelection(if (pct >= 0) 0 else 1)
            db.tvDialogTargetLabel.text = "目标点位 (USDT)"
            val target = cur * (1.0 + pct / 100.0)
            db.etAlertTarget.setText(FormatUtils.formatPrice(target).replace(",", ""))
        }

        refreshPriceBanner(allowRemoteFetch = true)

        db.etAlertSymbol.doAfterTextChanged {
            refreshPriceBanner(allowRemoteFetch = true)
        }

        var skipInitialCondSelection = true
        db.spinnerAlertCond.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val cond = condList[pos]
                if (skipInitialCondSelection) {
                    skipInitialCondSelection = false
                    db.tvDialogTargetLabel.text =
                        if (cond == AlertCondition.SPIKE) "1分钟涨跌幅阈值 (%)" else "目标点位 (USDT)"
                    return
                }
                if (cond == AlertCondition.SPIKE) {
                    db.tvDialogTargetLabel.text = "1分钟涨跌幅阈值 (%)"
                    db.etAlertTarget.setText("2.0")
                } else {
                    db.tvDialogTargetLabel.text = "目标点位 (USDT)"
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        db.btnPctMinus2.setOnClickListener { applyPercent(-2.0) }
        db.btnPctMinus05.setOnClickListener { applyPercent(-0.5) }
        db.btnPctPlus05.setOnClickListener { applyPercent(0.5) }
        db.btnPctPlus2.setOnClickListener { applyPercent(2.0) }

        val dialogLiveJob = lifecycleScope.launch {
            repo.tickers.collect {
                refreshPriceBanner(allowRemoteFetch = false)
            }
        }

        val dialogTitle = if (editAlert != null) "编辑价格点位预警" else "新建价格点位预警"
        val positiveText = if (editAlert != null) "保存修改并继续监听" else "保存并启动监听"

        val dialog = AlertDialog.Builder(this)
            .setTitle(dialogTitle)
            .setView(db.root)
            .setPositiveButton(positiveText) { _, _ ->
                val sym = FormatUtils.normalizeSymbol(db.etAlertSymbol.text.toString())
                val target = db.etAlertTarget.text.toString().trim().toDoubleOrNull()
                if (target == null || target <= 0.0) {
                    Toast.makeText(this, "请输入有效的目标点位数值", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val cond = condList[db.spinnerAlertCond.selectedItemPosition]
                val repeat = repeatList[db.spinnerRepeatMode.selectedItemPosition]
                val note = db.etAlertNote.text.toString().trim()

                if (editAlert != null) {
                    repo.updateAlert(editAlert.id) {
                        it.copy(
                            symbol = sym,
                            condition = cond,
                            targetValue = target,
                            note = note,
                            enabled = true,
                            triggered = false,
                            repeatMode = repeat
                        )
                    }
                    Toast.makeText(this, "已更新 $sym 盯盘预警", Toast.LENGTH_SHORT).show()
                } else {
                    repo.addAlert(
                        PriceAlert(
                            id = System.currentTimeMillis(),
                            symbol = sym,
                            condition = cond,
                            targetValue = target,
                            note = note,
                            enabled = true,
                            triggered = false,
                            repeatMode = repeat
                        )
                    )
                    Toast.makeText(this, "已添加 $sym 盯盘预警", Toast.LENGTH_SHORT).show()
                }

                if (!repo.settings.value.monitoringEnabled) {
                    repo.updateSettings { it.copy(monitoringEnabled = true) }
                    MonitorForegroundService.start(this)
                }
            }
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnDismissListener {
            dialogLiveJob.cancel()
            fetchJob?.cancel()
        }
        dialog.show()
    }

    private fun setupTradersTab() {
        orderAdapter = TraderOrderAdapter { sym -> jumpToCoinGlass(sym, "tv") }
        binding.rvOrders.layoutManager = LinearLayoutManager(this)
        binding.rvOrders.adapter = orderAdapter

        binding.btnBinanceLogin.setOnClickListener {
            startActivity(Intent(this, BinanceLoginActivity::class.java))
        }
        binding.btnAddTrader.setOnClickListener { showAddTraderDialog() }
        binding.btnPollNow.setOnClickListener {
            MonitorForegroundService.pollTradersNow(this)
            Toast.makeText(this, "正在拉取全部已开启博主的最新操作...", Toast.LENGTH_SHORT).show()
        }
        binding.switchTraderMonitor.setOnCheckedChangeListener { _, checked ->
            repo.updateSettings { it.copy(traderMonitorEnabled = checked) }
        }
        binding.switchTraderErrorAlert.setOnCheckedChangeListener { _, checked ->
            repo.updateSettings { it.copy(traderErrorAlertEnabled = checked) }
        }

        binding.btnPoll10.setOnClickListener { applyPollInterval(10) }
        binding.btnPoll15.setOnClickListener { applyPollInterval(15) }
        binding.btnPoll30.setOnClickListener { applyPollInterval(30) }
        binding.btnPoll60.setOnClickListener { applyPollInterval(60) }
        binding.btnApplyPollSec.setOnClickListener {
            val sec = binding.etCustomPollSec.text.toString().trim().toIntOrNull()
            if (sec == null || sec < 5 || sec > 300) {
                Toast.makeText(this, "请输入 5 ~ 300 之间的秒数", Toast.LENGTH_SHORT).show()
            } else {
                applyPollInterval(sec)
            }
        }

        binding.btnTraderModeVib.setOnClickListener { setTraderNotifyMode(NotifyMode.NOTIFY_AND_VIBRATE) }
        binding.btnTraderModeOnly.setOnClickListener { setTraderNotifyMode(NotifyMode.NOTIFY_ONLY) }
    }

    private fun setCoinNotifyMode(mode: NotifyMode) {
        repo.updateSettings { it.copy(coinNotifyMode = mode) }
        renderNotifyModeUi(mode, repo.settings.value.traderNotifyMode)
        Toast.makeText(this, "币子盯盘已切为：${mode.label}", Toast.LENGTH_SHORT).show()
    }

    private fun setTraderNotifyMode(mode: NotifyMode) {
        repo.updateSettings { it.copy(traderNotifyMode = mode) }
        renderNotifyModeUi(repo.settings.value.coinNotifyMode, mode)
        Toast.makeText(this, "博主盯盘已切为：${mode.label}", Toast.LENGTH_SHORT).show()
    }

    private fun renderNotifyModeUi(coinMode: NotifyMode, traderMode: NotifyMode) {
        fun style(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }
        val coinVib = coinMode == NotifyMode.NOTIFY_AND_VIBRATE
        style(binding.btnCoinModeVib, coinVib)
        style(binding.btnCoinModeOnly, !coinVib)
        style(binding.btnMsgCoinVib, coinVib)
        style(binding.btnMsgCoinOnly, !coinVib)

        val traderVib = traderMode == NotifyMode.NOTIFY_AND_VIBRATE
        style(binding.btnTraderModeVib, traderVib)
        style(binding.btnTraderModeOnly, !traderVib)
        style(binding.btnMsgTraderVib, traderVib)
        style(binding.btnMsgTraderOnly, !traderVib)
    }

    private fun applyPollInterval(sec: Int) {
        val clamped = sec.coerceIn(5, 300)
        repo.updateSettings { it.copy(pollIntervalSec = clamped) }
        renderPollIntervalUi(clamped)
        Toast.makeText(this, "跟单轮询间隔已设为每 $clamped 秒查询 1 次", Toast.LENGTH_SHORT).show()
    }

    private fun renderPollIntervalUi(sec: Int) {
        binding.tvPollIntervalLabel.text = "当前 ${sec} 秒/次"
        if (!binding.etCustomPollSec.hasFocus()) {
            binding.etCustomPollSec.setText(sec.toString())
        }
        fun style(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }
        style(binding.btnPoll10, sec == 10)
        style(binding.btnPoll15, sec == 15)
        style(binding.btnPoll30, sec == 30)
        style(binding.btnPoll60, sec == 60)
    }

    private fun showAddTraderDialog() {
        val db = DialogAddTraderBinding.inflate(layoutInflater)
        AlertDialog.Builder(this)
            .setTitle("添加币安带单博主")
            .setView(db.root)
            .setPositiveButton("添加") { _, _ ->
                val ok = repo.addTrader(db.etTraderId.text.toString(), db.etTraderName.text.toString())
                if (ok) {
                    Toast.makeText(this, "博主已添加，首次轮询将自动建基线", Toast.LENGTH_SHORT).show()
                    MonitorForegroundService.pollTradersNow(this)
                } else {
                    Toast.makeText(this, "ID 无效或已在监控列表中", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderTradersList() {
        val container = binding.tradersListContainer
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val positions = repo.positions.value

        for (trader in repo.traders.value) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val nameTv = TextView(this).apply {
                text = "${trader.name}  #${trader.id.takeLast(4)}"
                setTextColor(Color.parseColor("#E6EDF7"))
                textSize = 13f
            }

            val tPos = positions.filter { it.portfolioId == trader.id }
            val subTv = TextView(this).apply {
                text = if (tPos.isNotEmpty()) {
                    tPos.take(2).joinToString(" | ") { p ->
                        val dir = if (p.positionSide.equals("SHORT", true)) "空" else "多"
                        "${FormatUtils.extractBaseAsset(p.symbol)} $dir@${FormatUtils.formatPrice(p.entryPrice)}"
                    }
                } else {
                    "ID: ${trader.id}"
                }
                setTextColor(Color.parseColor(if (tPos.isNotEmpty()) "#0ECB81" else "#8A9BB5"))
                textSize = 11f
            }
            infoCol.addView(nameTv)
            infoCol.addView(subTv)

            val sw = MaterialSwitch(this).apply {
                isChecked = trader.enabled
                setOnCheckedChangeListener { _, checked ->
                    repo.toggleTrader(trader.id, checked)
                }
            }

            val delBtn = TextView(this).apply {
                text = "×"
                textSize = 18f
                setTextColor(Color.parseColor("#FCA5A5"))
                setPadding((10 * dp).toInt(), 0, (4 * dp).toInt(), 0)
                setOnClickListener {
                    if (!repo.deleteTrader(trader.id)) {
                        Toast.makeText(this@MainActivity, "至少保留 1 位博主", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            row.addView(infoCol)
            row.addView(sw)
            row.addView(delBtn)
            container.addView(row)
        }
    }

    private fun setupMessagesTab() {
        messageAdapter = LocalMessageAdapter(
            onOpenChart = { sym, mode ->
                if (mode == "traders") {
                    binding.bottomNav.selectedItemId = R.id.nav_traders
                } else {
                    jumpToCoinGlass(sym, mode)
                }
            },
            onMarkRead = { msgId -> repo.markMessageRead(msgId) }
        )
        binding.rvMessages.layoutManager = LinearLayoutManager(this)
        binding.rvMessages.adapter = messageAdapter

        binding.btnMsgCoinVib.setOnClickListener { setCoinNotifyMode(NotifyMode.NOTIFY_AND_VIBRATE) }
        binding.btnMsgCoinOnly.setOnClickListener { setCoinNotifyMode(NotifyMode.NOTIFY_ONLY) }
        binding.btnMsgTraderVib.setOnClickListener { setTraderNotifyMode(NotifyMode.NOTIFY_AND_VIBRATE) }
        binding.btnMsgTraderOnly.setOnClickListener { setTraderNotifyMode(NotifyMode.NOTIFY_ONLY) }

        binding.switchSound.setOnCheckedChangeListener { _, checked ->
            repo.updateSettings { it.copy(soundEnabled = checked) }
        }

        binding.btnTestCoinAlert.setOnClickListener {
            val cur = repo.getPrice(currentSymbol)
            val priceTxt = if (cur != null) "${FormatUtils.formatPrice(cur)} USDT" else "等待实时行情"
            val mode = repo.settings.value.coinNotifyMode
            AlertNotifier.dispatchAlert(
                context = this,
                type = "price",
                symbol = currentSymbol,
                title = "🎯 币子盯盘测试 · $currentSymbol",
                body = "当前现价：$priceTxt\n当前模式：${mode.label}（开启震动时为均匀震动 3 次）",
                cgMode = "tv",
                saveToMessageCenter = true
            )
        }

        binding.btnTestTraderAlert.setOnClickListener {
            val mode = repo.settings.value.traderNotifyMode
            AlertNotifier.dispatchAlert(
                context = this,
                type = "trader",
                symbol = currentSymbol,
                title = "🦅 博主盯盘测试 · 熬鹰资本 【开多】$currentSymbol",
                body = "当前模式：${mode.label}（开启震动时为连续两次震动 × 3 组）",
                cgMode = "tv",
                saveToMessageCenter = true
            )
        }

        binding.btnStopVib.setOnClickListener {
            VibrationHelper.cancel(this)
            Toast.makeText(this, "已停止手机震动", Toast.LENGTH_SHORT).show()
        }

        binding.btnBatteryOpt.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }

        binding.btnMarkRead.setOnClickListener {
            repo.markAllMessagesRead()
            AlertNotifier.clearAlertNotifications(this)
            Toast.makeText(this, "已一键全部已读并清理通知栏", Toast.LENGTH_SHORT).show()
        }
        binding.btnClearMessages.setOnClickListener {
            repo.clearAllMessages()
            AlertNotifier.clearAlertNotifications(this)
        }

        binding.btnFilterAll.setOnClickListener { setMsgFilter("all") }
        binding.btnFilterPrice.setOnClickListener { setMsgFilter("price") }
        binding.btnFilterSpike.setOnClickListener { setMsgFilter("spike") }
        binding.btnFilterTrader.setOnClickListener { setMsgFilter("trader") }
        binding.btnFilterError.setOnClickListener { setMsgFilter("error") }
    }

    private fun setMsgFilter(filter: String) {
        currentMsgFilter = filter
        fun style(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }
        style(binding.btnFilterAll, filter == "all")
        style(binding.btnFilterPrice, filter == "price")
        style(binding.btnFilterSpike, filter == "spike")
        style(binding.btnFilterTrader, filter == "trader")
        style(binding.btnFilterError, filter == "error")
        renderFilteredMessages()
    }

    private fun renderFilteredMessages() {
        val all = repo.messages.value
        val filtered = if (currentMsgFilter == "all") all else all.filter { it.type == currentMsgFilter }
        messageAdapter.submit(filtered)
        binding.tvMessagesEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "已在电池优化白名单中，息屏可稳定保活", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }.onFailure {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.tabChart.visibility == View.VISIBLE && binding.coinGlassWebView.canGoBack()) {
                    binding.coinGlassWebView.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })
    }

    private fun observeStateFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repo.settings.collect { s ->
                        binding.switchMasterMonitor.setOnCheckedChangeListener(null)
                        binding.switchMasterMonitor.isChecked = s.monitoringEnabled
                        binding.switchMasterMonitor.setOnCheckedChangeListener { _, checked ->
                            repo.updateSettings { it.copy(monitoringEnabled = checked) }
                            if (checked) MonitorForegroundService.start(this@MainActivity)
                            else MonitorForegroundService.stop(this@MainActivity)
                        }

                        binding.switchTraderMonitor.setOnCheckedChangeListener(null)
                        binding.switchTraderMonitor.isChecked = s.traderMonitorEnabled
                        binding.switchTraderMonitor.setOnCheckedChangeListener { _, checked ->
                            repo.updateSettings { it.copy(traderMonitorEnabled = checked) }
                        }

                        binding.switchTraderErrorAlert.setOnCheckedChangeListener(null)
                        binding.switchTraderErrorAlert.isChecked = s.traderErrorAlertEnabled
                        binding.switchTraderErrorAlert.setOnCheckedChangeListener { _, checked ->
                            repo.updateSettings { it.copy(traderErrorAlertEnabled = checked) }
                        }

                        renderPollIntervalUi(s.pollIntervalSec)
                        renderNotifyModeUi(s.coinNotifyMode, s.traderNotifyMode)

                        binding.switchSound.setOnCheckedChangeListener(null)
                        binding.switchSound.isChecked = s.soundEnabled
                        binding.switchSound.setOnCheckedChangeListener { _, checked ->
                            repo.updateSettings { it.copy(soundEnabled = checked) }
                        }
                    }
                }

                launch {
                    repo.alerts.collect { list ->
                        alertAdapter.submit(list, repo.tickers.value)
                        binding.tvAlertsEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                        updateChartHeaderOverlay()
                    }
                }

                launch {
                    repo.tickers.collect { map ->
                        refreshCoinChipPrices()
                        updateChartHeaderOverlay()
                        alertAdapter.submit(repo.alerts.value, map)
                    }
                }

                launch {
                    repo.traders.collect {
                        renderTradersList()
                        updateChartHeaderOverlay()
                    }
                }

                launch {
                    repo.positions.collect {
                        renderTradersList()
                        updateChartHeaderOverlay()
                    }
                }

                launch {
                    repo.recentOrders.collect { list ->
                        orderAdapter.submit(list)
                        binding.tvOrdersEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    }
                }

                launch {
                    repo.messages.collect { list ->
                        renderFilteredMessages()
                        val unread = list.count { it.unread }
                        val badge = binding.bottomNav.getOrCreateBadge(R.id.nav_messages)
                        badge.isVisible = unread > 0
                        badge.number = unread
                        badge.backgroundColor = Color.parseColor("#F6465D")
                    }
                }

                launch {
                    repo.runtimeStatus.collect { st ->
                        binding.tvServiceStatus.text = if (st.serviceRunning) "● 后台实时盯盘已保活" else "○ 后台服务已暂停"
                        binding.tvServiceStatus.setTextColor(
                            Color.parseColor(if (st.serviceRunning) "#0ECB81" else "#8A9BB5")
                        )
                        val feedTxt = st.priceFeedSource.ifBlank {
                            if (st.wsConnected) "行情已连" else "正在连接行情..."
                        }
                        val tickSuffix = if (st.lastWsTickAt > 0L) {
                            " · 最近更新 ${FormatUtils.formatTimeShort(st.lastWsTickAt)}"
                        } else ""
                        binding.tvWsStatus.text = "$feedTxt$tickSuffix"

                        val lastTraderTxt = if (st.lastPolledTrader.isNotBlank()) {
                            " · 刚查 ${st.lastPolledTrader} (${FormatUtils.formatTimeShort(st.lastTraderPollAt)})"
                        } else ""
                        val pollSec = repo.settings.value.pollIntervalSec
                        binding.tvTraderSyncStatus.text = "错峰轮询 #${st.traderPollCount} (每${pollSec}s)$lastTraderTxt"

                        binding.tvCookieStatus.text = if (st.hasBinanceCookie) {
                            "已同步币安登录态 Cookie · 稳定监听中"
                        } else {
                            "公开免登模式 · 若遇拦截请点右上角「同步币安Cookie」"
                        }

                        if (st.traderError.isNotBlank()) {
                            binding.tvTraderError.text = st.traderError
                            binding.tvTraderError.visibility = View.VISIBLE
                        } else {
                            binding.tvTraderError.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        binding.coinGlassWebView.destroy()
        super.onDestroy()
    }
}
