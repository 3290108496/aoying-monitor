package com.aoying.monitor.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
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
import com.aoying.monitor.license.LicenseManager
import com.aoying.monitor.model.AlertCondition
import com.aoying.monitor.model.AlertExchange
import com.aoying.monitor.model.AltStrategyType
import com.aoying.monitor.model.CoinNotifyMode
import com.aoying.monitor.model.ErrorNotifyMode
import com.aoying.monitor.model.PriceAlert
import com.aoying.monitor.model.RadarDataSource
import com.aoying.monitor.model.RepeatMode
import com.aoying.monitor.model.TraderConfig
import com.aoying.monitor.model.TraderNotifyMode
import com.aoying.monitor.network.AltcoinRadarEngine
import com.aoying.monitor.network.AltcoinSurgeEngine
import com.aoying.monitor.network.BinancePriceWsClient
import com.aoying.monitor.service.AlertNotifier
import com.aoying.monitor.service.MonitorForegroundService
import com.aoying.monitor.service.VibrationHelper
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: AppRepository

    private lateinit var alertAdapter: PriceAlertAdapter
    private lateinit var altSignalAdapter: AltSignalAdapter
    private lateinit var altReviewAdapter: AltReviewAdapter
    private lateinit var altSurgeAdapter: AltSurgeAdapter
    private lateinit var orderAdapter: TraderOrderAdapter
    private lateinit var messageAdapter: LocalMessageAdapter

    private val coinChipViews = LinkedHashMap<String, TextView>()
    private var currentSymbol = "BTCUSDT"
    private var currentCgMode = "tv" // "tv" (Legend) | "heatmap" | "overview"
    private var currentMsgFilter = "all"
    private var currentAlertsSubTab = "price" // "price" | "radar" | "surge"
    private var currentRadarFilter = "all" // "all" | "ignition" | "steady" | "review"
    private var activeTabId = R.id.nav_chart
    private var syncingRadarSwitch = false
    private var syncingSurgeSwitch = false
    private var radarControlExpanded = false
    private var strategyDrawerExpanded = false
    private var reviewHeaderExpanded = false
    private var reviewCardsAllExpanded = true
    private var reviewSearchQuery = ""
    private var reviewSubMode = "main" // "main"=主胜率复盘(新v2) | "shadow"=原胜率复盘(旧v1)
    private var reviewModeBarExpanded = true

    // Floating window state on 看盘 / 老大 tab
    private var immersiveNavHidden = false
    private var floatDismissedByExit = false
    private var sanheLoaded = false
    private var sanheTextZoom = 78

    // Live funding rate badge state on 看盘 Legend K线
    private var currentFundingInfo: BinancePriceWsClient.FundingRateInfo? = null
    private var fundingFetchJob: Job? = null

    // CoinGlass Legend direct-chart SPA switch state
    private var legendChartReady = false
    private var pendingLegendSymbol: String? = null

    // License gate state
    private var unlockedBootDone = false
    private var expiringToastShown = false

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
        currentSymbol = repo.quickCoins.value.firstOrNull() ?: "BTCUSDT"

        setupCoinGlassWebView()
        setupSanheWebView()
        setupFloatingWindow()
        setupBottomNavigation()
        setupChartControls()
        setupAlertsTab()
        setupTradersTab()
        setupMessagesTab()
        setupLicenseGate()
        setupBackNavigation()
        observeStateFlows()

        binding.vibStopBanner.setOnClickListener {
            VibrationHelper.cancel(this)
            AlertNotifier.cancelTraderRepeatReminders()
            Toast.makeText(this, "已停止手机震动", Toast.LENGTH_SHORT).show()
        }

        requestNotificationPermissionIfNeeded()
        syncFloatingAndNavVisibility()

        // Cold-start strict online license verification (zero offline grace period)
        lifecycleScope.launch {
            LicenseManager.verifyOnline(this@MainActivity, isBackgroundRecheck = false)
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching { binding.coinGlassWebView.onResume() }
        runCatching { binding.sanheWebView.onResume() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isVolKey = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (isVolKey &&
            repo.settings.value.volumeKeyStopsVibration &&
            VibrationHelper.state.value.active
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                VibrationHelper.cancel(this)
                AlertNotifier.cancelTraderRepeatReminders()
                Toast.makeText(this, "🔊 已通过音量键停止震动", Toast.LENGTH_SHORT).show()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(AlertNotifier.EXTRA_STOP_VIBRATION, false)) {
            VibrationHelper.cancel(this)
            AlertNotifier.cancelTraderRepeatReminders()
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
        wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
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
            userAgentString = MOBILE_CHROME_UA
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
                if (url != null && url.contains("legend.coinglass.com/zh/chart")) {
                    legendChartReady = true
                    injectWebGlAutoRecovery(view)
                    val target = pendingLegendSymbol
                    pendingLegendSymbol = null
                    if (currentCgMode == "tv" && !target.isNullOrBlank()) {
                        switchLegendSymbolInPage(target)
                    }
                } else {
                    legendChartReady = false
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                legendChartReady = false
                pendingLegendSymbol = currentSymbol
                binding.coinGlassWebView.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        loadCoinGlassPage(currentSymbol, currentCgMode)
                    }
                }, 400L)
                return true
            }
        }
    }

    private fun injectWebGlAutoRecovery(wv: WebView?) {
        val js = """
            (function() {
              if (window.__gxWebGlGuard) return;
              window.__gxWebGlGuard = true;
              var reloadTimer = null;
              function scheduleRecover() {
                if (reloadTimer) return;
                reloadTimer = setTimeout(function() {
                  reloadTimer = null;
                  var now = Date.now();
                  var last = parseInt(sessionStorage.getItem('__gx_gl_reload') || '0', 10);
                  if (now - last > 8000) {
                    sessionStorage.setItem('__gx_gl_reload', String(now));
                    window.location.reload();
                  }
                }, 2200);
              }
              window.addEventListener('webglcontextlost', function() { scheduleRecover(); }, true);
              window.addEventListener('webglcontextrestored', function() {
                if (reloadTimer) { clearTimeout(reloadTimer); reloadTimer = null; }
              }, true);
              setInterval(function() {
                if (document.visibilityState !== 'visible') return;
                var txt = document.body ? (document.body.innerText || '') : '';
                if (txt.indexOf('GPU 上下文丢失') >= 0 || txt.indexOf('GPU context lost') >= 0) {
                  scheduleRecover();
                }
              }, 3000);
            })();
        """.trimIndent()
        wv?.evaluateJavascript(js, null)
    }

    /**
     * 「老大」Tab：直接原样加载 https://www.sanhe6.com/，不做任何 CSS/JS 适配改动
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupSanheWebView() {
        val wv = binding.sanheWebView
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        val sanhePrefs = getSharedPreferences("aoying_ui_prefs", MODE_PRIVATE)
        sanheTextZoom = sanhePrefs.getInt("sanhe_text_zoom", 78).coerceIn(60, 110)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = sanheTextZoom
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = MOBILE_CHROME_UA
        }
        binding.btnSanheZoom.text = "${sanheTextZoom}%"

        binding.btnSanheZoom.setOnClickListener {
            val steps = listOf(78, 68, 90, 100)
            val idx = steps.indexOf(sanheTextZoom)
            sanheTextZoom = steps[(idx + 1) % steps.size]
            wv.settings.textZoom = sanheTextZoom
            binding.btnSanheZoom.text = "${sanheTextZoom}%"
            sanhePrefs.edit().putInt("sanhe_text_zoom", sanheTextZoom).apply()
            Toast.makeText(this, "网页缩放已调为 ${sanheTextZoom}%", Toast.LENGTH_SHORT).show()
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    binding.sanheProgress.visibility = View.VISIBLE
                    binding.sanheProgress.progress = newProgress
                } else {
                    binding.sanheProgress.visibility = View.GONE
                }
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (!url.isNullOrBlank()) {
                    binding.tvSanheUrl.text = url
                }
            }
        }

        binding.btnSanheBack.setOnClickListener {
            if (wv.canGoBack()) wv.goBack()
        }
        binding.btnSanheHome.setOnClickListener {
            wv.loadUrl(SANHE_URL)
        }
        binding.btnSanheRefresh.setOnClickListener {
            wv.reload()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingWindow() {
        var downRawX = 0f
        var downRawY = 0f
        var startTransX = 0f
        var startTransY = 0f
        var moved = false

        binding.floatBall.setOnTouchListener { _, event ->
            val container = binding.floatContainer
            val parent = binding.contentFrame
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTransX = container.translationX
                    startTransY = container.translationY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > 12f || abs(dy) > 12f) moved = true
                    if (moved) {
                        val minTx = -(parent.width - container.width - container.paddingEnd - 24f).coerceAtLeast(0f)
                        val maxTx = 0f
                        val minTy = -(parent.height - container.height - 48f).coerceAtLeast(0f)
                        val maxTy = 0f
                        container.translationX = (startTransX + dx).coerceIn(minTx, maxTx)
                        container.translationY = (startTransY + dy).coerceIn(minTy, maxTy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!moved) {
                        val isOpen = binding.floatMenu.visibility == View.VISIBLE
                        binding.floatMenu.visibility = if (isOpen) View.GONE else View.VISIBLE
                    } else {
                        // Snap smoothly to left or right edge
                        val minTx = -(parent.width - container.width - 24f).coerceAtLeast(0f)
                        val targetX = if (container.translationX < minTx / 2f) minTx else 0f
                        container.animate().translationX(targetX).setDuration(160).start()
                    }
                    true
                }
                else -> false
            }
        }

        binding.btnFloatWatch.setOnClickListener {
            immersiveNavHidden = true
            floatDismissedByExit = false
            binding.floatMenu.visibility = View.GONE
            syncFloatingAndNavVisibility()
            Toast.makeText(this, "已隐藏底部栏进入沉浸看盘", Toast.LENGTH_SHORT).show()
        }

        binding.btnFloatExit.setOnClickListener {
            immersiveNavHidden = false
            floatDismissedByExit = true
            binding.floatMenu.visibility = View.GONE
            syncFloatingAndNavVisibility()
            Toast.makeText(this, "已退出沉浸模式（点顶部 ⛶ 可再次呼出悬浮窗）", Toast.LENGTH_SHORT).show()
        }

        binding.btnRestoreFloat.setOnClickListener {
            floatDismissedByExit = false
            syncFloatingAndNavVisibility()
        }
    }

    private fun syncFloatingAndNavVisibility() {
        val isChart = activeTabId == R.id.nav_chart
        if (!isChart) {
            binding.bottomNav.visibility = View.VISIBLE
            binding.floatContainer.visibility = View.GONE
            binding.floatMenu.visibility = View.GONE
            binding.btnRestoreFloat.visibility = View.GONE
            return
        }

        binding.floatBall.text = "悬浮\n看盘"
        binding.btnFloatWatch.text = "📈 看盘"
        binding.btnRestoreFloat.visibility = if (floatDismissedByExit) View.VISIBLE else View.GONE
        binding.bottomNav.visibility = if (immersiveNavHidden) View.GONE else View.VISIBLE
        binding.floatContainer.visibility = if (floatDismissedByExit) View.GONE else View.VISIBLE
    }

    private fun syncSymbolFromWebUrl(url: String?) {
        if (url.isNullOrBlank()) return
        val detected = FormatUtils.extractSymbolFromCoinGlassUrl(url)
        if (detected != null && detected != currentSymbol) {
            currentSymbol = detected
            repo.addQuickCoin(detected)
            renderCoinChips()
            updateChartHeaderOverlay()
            refreshFundingRateForCurrentSymbol()
        }
    }

    private fun buildCoinGlassUrl(symbol: String, mode: String): String {
        val cleanSym = FormatUtils.normalizeSymbol(symbol)
        val base = FormatUtils.extractBaseAsset(cleanSym)
        return when (mode) {
            "heatmap" -> "https://www.coinglass.com/zh/pro/futures/LiquidationHeatMap?coin=$base&symbol=Binance_$cleanSym"
            "overview" -> "https://www.coinglass.com/zh/currencies/$base"
            "funding" -> "https://www.coinglass.com/zh/FundingRate"
            else -> LEGEND_CHART_URL
        }
    }

    private fun loadCoinGlassPage(symbol: String, mode: String, exchange: AlertExchange = AlertExchange.BINANCE) {
        currentSymbol = FormatUtils.normalizeSymbol(symbol)
        currentCgMode = mode
        repo.addQuickCoin(currentSymbol)

        if (currentCgMode == "tv") {
            val curUrl = binding.coinGlassWebView.url.orEmpty()
            val onLegendChart = legendChartReady && curUrl.contains("legend.coinglass.com/zh/chart")
            if (onLegendChart) {
                pendingLegendSymbol = null
                switchLegendSymbolInPage(currentSymbol, exchange)
            } else {
                legendChartReady = false
                pendingLegendSymbol = currentSymbol
                binding.coinGlassWebView.loadUrl(LEGEND_CHART_URL)
            }
        } else {
            legendChartReady = false
            pendingLegendSymbol = null
            val url = buildCoinGlassUrl(currentSymbol, currentCgMode)
            binding.coinGlassWebView.loadUrl(url)
        }

        renderCoinChips()
        updateModeButtons()
        updateChartHeaderOverlay()
        renderFundingRateBadge()
        if (currentCgMode == "tv") {
            refreshFundingRateForCurrentSymbol()
        }
    }

    private fun switchLegendSymbolInPage(symbol: String, exchange: AlertExchange = AlertExchange.BINANCE) {
        val cleanSym = FormatUtils.normalizeSymbol(symbol)
        val base = FormatUtils.extractBaseAsset(cleanSym)
        val safeBase = base.replace(Regex("[^A-Za-z0-9]"), "").uppercase(Locale.US)
        val safeFull = cleanSym.replace(Regex("[^A-Za-z0-9]"), "").uppercase(Locale.US)
        if (safeBase.isEmpty() || safeFull.isEmpty()) return
        binding.coinGlassWebView.evaluateJavascript(buildLegendSwitchJs(safeBase, safeFull, exchange.legendKey), null)
    }

    private fun buildLegendSwitchJs(safeBase: String, safeFull: String, exchangeKey: String = "Binance"): String {
        val safeEx = exchangeKey.replace(Regex("[^A-Za-z0-9]"), "").ifEmpty { "Binance" }
        return """
            (function() {
              var base = "$safeBase";
              var fullSym = "$safeFull";
              var prefEx = "$safeEx";
              var seq = (window.__aoyingSwitchSeq || 0) + 1;
              window.__aoyingSwitchSeq = seq;

              function alive() { return window.__aoyingSwitchSeq === seq; }
              function sleep(ms) { return new Promise(function(r) { setTimeout(r, ms); }); }

              function setHideStyle(on) {
                var id = '__aoying_hide_dlg';
                var el = document.getElementById(id);
                if (on) {
                  if (!el) {
                    el = document.createElement('style');
                    el.id = id;
                    el.textContent = '[role="dialog"][aria-label="选择品种"]{opacity:0 !important;pointer-events:none !important;}';
                    (document.head || document.documentElement).appendChild(el);
                  }
                } else {
                  if (el && el.parentNode) el.parentNode.removeChild(el);
                }
              }

              function findTargetRow(dlg) {
                var list = dlg.querySelector('[role="list"][aria-label="交易对"]') || dlg;
                var keys = [
                  base + ':' + prefEx + ':1:USDT',
                  '1000' + base + ':' + prefEx + ':1:USDT',
                  base + ':Binance:1:USDT',
                  '1000' + base + ':Binance:1:USDT'
                ];
                for (var k = 0; k < keys.length; k++) {
                  var exact = list.querySelector('[data-live-key="' + keys[k] + '"]');
                  if (exact) return exact;
                }
                var rows = list.querySelectorAll('[role="button"], [data-live-key]');
                var spotFallback = null;
                var anyPerpFallback = null;
                var exactRe = new RegExp('(^|[^A-Z0-9])(1000)?' + fullSym + '([^A-Z0-9]|${'$'})');
                for (var i = 0; i < rows.length; i++) {
                  var r = rows[i];
                  if (r.getAttribute('role') === 'option') continue;
                  var txt = (r.innerText || r.textContent || '').replace(/\s+/g, ' ');
                  var upper = txt.toUpperCase();
                  if (!exactRe.test(upper)) continue;
                  var isBinance = upper.indexOf('BINANCE') >= 0;
                  var isPerp = txt.indexOf('永续') >= 0 || upper.indexOf('PERP') >= 0;
                  if (isBinance && isPerp) return r;
                  if (isBinance && !spotFallback) spotFallback = r;
                  if (isPerp && !anyPerpFallback) anyPerpFallback = r;
                }
                var binanceSpot = list.querySelector('[data-live-key="' + base + ':Binance:10:USDT"]');
                return binanceSpot || spotFallback || anyPerpFallback;
              }

              function closeDialogIfOpen() {
                var dlg = document.querySelector('[role="dialog"][aria-label="选择品种"]');
                if (!dlg) return;
                var closeBtn = dlg.querySelector('button[aria-label*="关闭"], button[aria-label*="Close"]');
                if (closeBtn) closeBtn.click();
                else document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', keyCode: 27, bubbles: true }));
              }

              (async function run() {
                try {
                  var symBtn = null;
                  var t0 = Date.now();
                  while (alive() && Date.now() - t0 < 10000) {
                    symBtn = document.querySelector('button[aria-label="选择品种"]');
                    if (symBtn) break;
                    await sleep(120);
                  }
                  if (!alive() || !symBtn) return;

                  var curTxt = (symBtn.innerText || symBtn.textContent || '').toUpperCase();
                  var curRe = new RegExp('(^|[^A-Z0-9])(1000)?' + fullSym + '([^A-Z0-9]|${'$'})');
                  if (curRe.test(curTxt) && !document.querySelector('[role="dialog"][aria-label="选择品种"]')) {
                    return;
                  }

                  setHideStyle(true);

                  var dlg = document.querySelector('[role="dialog"][aria-label="选择品种"]');
                  if (!dlg) {
                    symBtn.click();
                    var t1 = Date.now();
                    while (alive() && Date.now() - t1 < 4000) {
                      dlg = document.querySelector('[role="dialog"][aria-label="选择品种"]');
                      if (dlg) break;
                      await sleep(60);
                    }
                  }
                  if (!alive() || !dlg) return;

                  var input = null;
                  var t2 = Date.now();
                  while (alive() && Date.now() - t2 < 3000) {
                    input = dlg.querySelector('input[aria-label="搜索品种"]') || dlg.querySelector('input[type="search"]') || dlg.querySelector('input');
                    if (input) break;
                    await sleep(60);
                  }
                  if (!alive() || !input) return;

                  var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                  input.focus();
                  setter.call(input, '');
                  input.dispatchEvent(new Event('input', { bubbles: true }));
                  await sleep(40);
                  if (!alive()) return;
                  setter.call(input, base);
                  input.dispatchEvent(new Event('input', { bubbles: true }));
                  input.dispatchEvent(new Event('change', { bubbles: true }));

                  var target = null;
                  var leftClicked = false;
                  var t3 = Date.now();
                  while (alive() && Date.now() - t3 < 6000) {
                    dlg = document.querySelector('[role="dialog"][aria-label="选择品种"]');
                    if (!dlg) return;
                    target = findTargetRow(dlg);
                    if (target) break;
                    if (!leftClicked && Date.now() - t3 > 700) {
                      var leftOpt = dlg.querySelector('[role="listbox"][aria-label="品种"] [data-live-key^="' + base + ':"]') ||
                                    dlg.querySelector('[role="listbox"][aria-label="品种"] [role="option"]');
                      if (leftOpt) {
                        leftClicked = true;
                        leftOpt.click();
                      }
                    }
                    await sleep(90);
                  }

                  if (!alive()) return;
                  if (target) {
                    target.click();
                    await sleep(160);
                  } else {
                    closeDialogIfOpen();
                  }
                } finally {
                  if (alive()) setHideStyle(false);
                }
              })();
            })();
        """.trimIndent()
    }

    private fun jumpToCoinGlass(symbol: String, mode: String = "tv", exchange: AlertExchange = AlertExchange.BINANCE) {
        binding.bottomNav.selectedItemId = R.id.nav_chart
        loadCoinGlassPage(symbol, mode, exchange)
    }

    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            val prevTab = activeTabId
            activeTabId = item.itemId

            binding.tabChart.visibility = if (activeTabId == R.id.nav_chart) View.VISIBLE else View.GONE
            binding.tabAlerts.visibility = if (activeTabId == R.id.nav_alerts) View.VISIBLE else View.GONE
            binding.tabTraders.visibility = if (activeTabId == R.id.nav_traders) View.VISIBLE else View.GONE
            binding.tabLaoda.visibility = if (activeTabId == R.id.nav_laoda) View.VISIBLE else View.GONE
            binding.tabMessages.visibility = if (activeTabId == R.id.nav_messages) View.VISIBLE else View.GONE

            // Entering 看盘 tab starts with both bottom nav and floating window visible
            if (prevTab != activeTabId && activeTabId == R.id.nav_chart) {
                floatDismissedByExit = false
                immersiveNavHidden = false
                binding.floatMenu.visibility = View.GONE
            }
            if (activeTabId == R.id.nav_laoda && !sanheLoaded) {
                sanheLoaded = true
                binding.sanheWebView.loadUrl(SANHE_URL)
            }
            syncFloatingAndNavVisibility()
            true
        }
    }

    private fun setupChartControls() {
        binding.btnModeTv.setOnClickListener { loadCoinGlassPage(currentSymbol, "tv") }
        binding.btnModeHeatmap.setOnClickListener { loadCoinGlassPage(currentSymbol, "heatmap") }
        binding.btnModeOverview.setOnClickListener { loadCoinGlassPage(currentSymbol, "overview") }
        setupFundingRateBadge()
        renderCoinChips()
        updateModeButtons()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFundingRateBadge() {
        val prefs = getSharedPreferences("aoying_ui_prefs", MODE_PRIVATE)
        val badge = binding.tvFundingRateBadge
        badge.translationX = prefs.getFloat("funding_badge_tx", 0f)
        badge.translationY = prefs.getFloat("funding_badge_ty", 0f)

        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var moved = false
        var downAt = 0L

        badge.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTx = v.translationX
                    startTy = v.translationY
                    moved = false
                    downAt = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > 10f || abs(dy) > 10f) moved = true
                    if (moved) {
                        v.translationX = (startTx + dx).coerceIn(-600f, 360f)
                        v.translationY = (startTy + dy).coerceIn(-260f, 800f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        prefs.edit()
                            .putFloat("funding_badge_tx", v.translationX)
                            .putFloat("funding_badge_ty", v.translationY)
                            .apply()
                    } else {
                        val heldMs = System.currentTimeMillis() - downAt
                        if (heldMs >= 500L) {
                            v.translationX = 0f
                            v.translationY = 0f
                            prefs.edit()
                                .putFloat("funding_badge_tx", 0f)
                                .putFloat("funding_badge_ty", 0f)
                                .apply()
                            refreshFundingRateForCurrentSymbol()
                            Toast.makeText(this, "已刷新资费并复位位置", Toast.LENGTH_SHORT).show()
                        } else {
                            loadCoinGlassPage(currentSymbol, "funding")
                            Toast.makeText(this, "已打开全网资金费率（点上方「Legend K线」返回）", Toast.LENGTH_SHORT).show()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun refreshFundingRateForCurrentSymbol() {
        val targetSym = currentSymbol
        fundingFetchJob?.cancel()
        if (currentFundingInfo?.symbol != targetSym) {
            currentFundingInfo = null
            renderFundingRateBadge()
        }
        fundingFetchJob = lifecycleScope.launch {
            val info = BinancePriceWsClient.fetchFundingRateRest(targetSym)
            if (currentSymbol == targetSym && info != null) {
                currentFundingInfo = info
                renderFundingRateBadge()
            }
        }
    }

    private fun renderFundingRateBadge() {
        val badge = binding.tvFundingRateBadge
        if (currentCgMode != "tv") {
            badge.visibility = View.GONE
            return
        }
        badge.visibility = View.VISIBLE
        val info = currentFundingInfo
        if (info == null || !info.symbol.equals(currentSymbol, ignoreCase = true)) {
            badge.text = "资费 --"
            badge.setTextColor(Color.parseColor("#8A9BB5"))
            return
        }
        val pct = info.rate * 100.0
        val sign = if (pct >= 0.0) "+" else ""
        val rateStr = String.format(Locale.US, "%s%.4f%%", sign, pct)
        val remainSec = ((info.nextFundingTimeMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        val countdown = if (info.nextFundingTimeMs > 0L) {
            val h = remainSec / 3600L
            val m = (remainSec % 3600L) / 60L
            val s = remainSec % 60L
            String.format(Locale.US, "\n%02d:%02d:%02d", h, m, s)
        } else ""
        badge.text = "资费 $rateStr$countdown"
        badge.setTextColor(Color.parseColor(if (pct >= 0.0) "#0ECB81" else "#F6465D"))
    }

    private fun renderCoinChips() {
        val container = binding.coinChipContainer
        container.removeAllViews()
        coinChipViews.clear()
        val tickers = repo.tickers.value
        val dp = resources.displayMetrics.density
        val coins = repo.quickCoins.value

        for (sym in coins) {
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
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
                setOnClickListener { loadCoinGlassPage(sym, currentCgMode) }
                setOnLongClickListener {
                    showDeleteQuickCoinDialog(sym)
                    true
                }
            }
            coinChipViews[sym] = tv
            container.addView(tv)
        }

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

    private fun showDeleteQuickCoinDialog(sym: String) {
        if (repo.quickCoins.value.size <= 1) {
            Toast.makeText(this, "至少保留 1 个自选币种", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除自选币种")
            .setMessage("确认从顶部自选栏删除 $sym？")
            .setPositiveButton("删除") { _, _ ->
                if (repo.removeQuickCoin(sym)) {
                    if (currentSymbol.equals(sym, ignoreCase = true)) {
                        val fallback = repo.quickCoins.value.firstOrNull() ?: "BTCUSDT"
                        loadCoinGlassPage(fallback, currentCgMode)
                    } else {
                        renderCoinChips()
                    }
                    Toast.makeText(this, "已删除 $sym", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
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
            .setTitle("添加并切换 CoinGlass 币种")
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
            binding.tvLiveChg.text = "$sign${String.format(Locale.US, "%.2f", ticker.changePercent24h)}%"
            val c = Color.parseColor(if (ticker.changePercent24h >= 0) "#0ECB81" else "#F6465D")
            binding.tvLivePrice.setTextColor(c)
            binding.tvLiveChg.setTextColor(c)
        } else {
            binding.tvLivePrice.text = "--"
            binding.tvLiveChg.text = ""
        }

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
            onOpenChart = { sym, exchange -> jumpToCoinGlass(sym, "tv", exchange) },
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
            if (isChecked) MonitorForegroundService.start(this) else MonitorForegroundService.stop(this)
        }

        binding.btnCoinModeOnly.setOnClickListener { setCoinAlertMode(CoinNotifyMode.NOTIFY_ONLY) }
        binding.btnCoinModeOnce.setOnClickListener { setCoinAlertMode(CoinNotifyMode.VIBRATE_ONCE) }
        binding.btnCoinMode2Min.setOnClickListener { setCoinAlertMode(CoinNotifyMode.VIBRATE_2MIN) }

        // Triple sub-tab: 点位 / 猎庄 / 涨幅异动
        binding.btnAlertsSubPrice.setOnClickListener { setAlertsSubTab("price") }
        binding.btnAlertsSubRadar.setOnClickListener { setAlertsSubTab("radar") }
        binding.btnAlertsSubSurge.setOnClickListener { setAlertsSubTab("surge") }

        altSignalAdapter = AltSignalAdapter(
            onOpenChart = { sym -> jumpToCoinGlass(sym, "tv") },
            onOpenHeatmap = { sym -> jumpToCoinGlass(sym, "heatmap") }
        )
        binding.rvAltSignals.layoutManager = LinearLayoutManager(this)
        binding.rvAltSignals.adapter = altSignalAdapter

        altReviewAdapter = AltReviewAdapter(
            onOpenChart = { sym -> jumpToCoinGlass(sym, "tv") },
            onOpenHeatmap = { sym -> jumpToCoinGlass(sym, "heatmap") },
            onDeleteCoinGroup = { sym, dayKey ->
                val isShadow = reviewSubMode == "shadow"
                val label = if (isShadow) "原胜率复盘(旧v1)" else "主胜率复盘(新v2)"
                AlertDialog.Builder(this)
                    .setTitle("删除该币复盘")
                    .setMessage("确认删除 $sym 在「$label」$dayKey 周期内的全部推送记录？")
                    .setPositiveButton("删除") { _, _ ->
                        repo.deleteAltReviewsBySymbolAndDay(sym, dayKey, isShadow = isShadow)
                        Toast.makeText(this, "已删除 $sym 复盘卡片", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            },
            onDeleteDay = { dayKey ->
                val isShadow = reviewSubMode == "shadow"
                val label = if (isShadow) "原胜率复盘(旧v1)" else "主胜率复盘(新v2)"
                AlertDialog.Builder(this)
                    .setTitle("删除整天复盘")
                    .setMessage("确认清空「$label」$dayKey 这一整天的全部复盘记录？")
                    .setPositiveButton("删除整天") { _, _ ->
                        repo.deleteAltReviewsByDay(dayKey, isShadow = isShadow)
                        Toast.makeText(this, "已删除 $dayKey 整天复盘记录", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        )
        binding.rvAltReviews.layoutManager = LinearLayoutManager(this)
        binding.rvAltReviews.adapter = altReviewAdapter

        altSurgeAdapter = AltSurgeAdapter(
            onOpenChart = { sym -> jumpToCoinGlass(sym, "tv") }
        )
        binding.rvAltSurge.layoutManager = LinearLayoutManager(this)
        binding.rvAltSurge.adapter = altSurgeAdapter

        // 山寨猎庄：一键总开关 + 可折叠策略管理抽屉（5 策略各自独立启停 + 通知模式）
        binding.switchAltRadarEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (syncingRadarSwitch) return@setOnCheckedChangeListener
            repo.updateAltRadarConfig { it.copy(enabled = isChecked) }
            if (isChecked) {
                MonitorForegroundService.scanAltRadarNow(this)
                Toast.makeText(this, "✅ 已开启山寨猎庄实时检测", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "⏸ 已关闭山寨猎庄检测", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnToggleRadarPanel.setOnClickListener {
            radarControlExpanded = !radarControlExpanded
            binding.radarControlBody.visibility = if (radarControlExpanded) View.VISIBLE else View.GONE
            binding.btnToggleRadarPanel.text = if (radarControlExpanded) "收起 ▴" else "展开 ▾"
        }
        binding.btnToggleStrategyDrawer.setOnClickListener {
            strategyDrawerExpanded = !strategyDrawerExpanded
            binding.radarStrategyDrawer.visibility = if (strategyDrawerExpanded) View.VISIBLE else View.GONE
            syncStrategyDrawerUi(repo.altRadarConfig.value, repo.altSurgeConfig.value)
        }
        binding.btnToggleIgn.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(enableIgnition = !it.enableIgnition) }
        }
        binding.btnIgnModeVibrate.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(ignitionVibrateEnabled = true) }
            Toast.makeText(this, "🚀 主升点火：通知 + 震动2次", Toast.LENGTH_SHORT).show()
        }
        binding.btnIgnModeOnly.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(ignitionVibrateEnabled = false) }
            Toast.makeText(this, "🚀 主升点火：仅通知（不震动）", Toast.LENGTH_SHORT).show()
        }
        binding.btnToggleSteady.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(enableSteadyClimb = !it.enableSteadyClimb) }
        }
        binding.btnSteadyModeVibrate.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(steadyClimbVibrateEnabled = true) }
            Toast.makeText(this, "🚜 推土机慢牛：通知 + 震动2次", Toast.LENGTH_SHORT).show()
        }
        binding.btnSteadyModeOnly.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(steadyClimbVibrateEnabled = false) }
            Toast.makeText(this, "🚜 推土机慢牛：仅通知（不震动）", Toast.LENGTH_SHORT).show()
        }
        binding.btnToggleGreen.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(enableConsecutiveGreen = !it.enableConsecutiveGreen) }
        }
        binding.btnGreenModeVibrate.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(consecutiveGreenVibrateEnabled = true) }
            Toast.makeText(this, "🕯️ 连续阳线：通知 + 震动2次", Toast.LENGTH_SHORT).show()
        }
        binding.btnGreenModeOnly.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(consecutiveGreenVibrateEnabled = false) }
            Toast.makeText(this, "🕯️ 连续阳线：仅通知（不震动）", Toast.LENGTH_SHORT).show()
        }
        binding.btnToggleAccum.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(enableSidewaysAccum = !it.enableSidewaysAccum) }
        }
        binding.btnAccumModeVibrate.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(sidewaysAccumVibrateEnabled = true) }
            Toast.makeText(this, "🤫 横盘吸筹：通知 + 震动2次", Toast.LENGTH_SHORT).show()
        }
        binding.btnAccumModeOnly.setOnClickListener {
            repo.updateAltRadarConfig { it.copy(sidewaysAccumVibrateEnabled = false) }
            Toast.makeText(this, "🤫 横盘吸筹：仅通知（不震动）", Toast.LENGTH_SHORT).show()
        }
        binding.btnToggleRapid.setOnClickListener {
            repo.updateAltSurgeConfig { it.copy(enableRapidPump = !it.enableRapidPump) }
        }
        binding.btnRapidModeVibrate.setOnClickListener {
            repo.updateAltSurgeConfig { it.copy(vibrateEnabled = true) }
            Toast.makeText(this, "⚡ 极速爆拉：通知 + 震动1次", Toast.LENGTH_SHORT).show()
        }
        binding.btnRapidModeOnly.setOnClickListener {
            repo.updateAltSurgeConfig { it.copy(vibrateEnabled = false) }
            Toast.makeText(this, "⚡ 极速爆拉：仅通知（不震动）", Toast.LENGTH_SHORT).show()
        }

        // 涨幅异动：一键开关 + 提醒方式 2选1（通知+震动1次 / 仅通知）
        binding.switchAltSurgeEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (syncingSurgeSwitch) return@setOnCheckedChangeListener
            repo.updateAltSurgeConfig { it.copy(enabled = isChecked) }
            if (isChecked) {
                MonitorForegroundService.scanAltSurgeNow(this)
                Toast.makeText(this, "✅ 已开启山寨涨幅异动实时检测", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "⏸ 已关闭山寨涨幅异动检测", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnSurgeModeVibrate.setOnClickListener {
            repo.updateAltSurgeConfig { it.copy(vibrateEnabled = true) }
            Toast.makeText(this, "涨幅异动：达标后通知 + 震动1次", Toast.LENGTH_SHORT).show()
        }
        binding.btnSurgeModeOnly.setOnClickListener {
            repo.updateAltSurgeConfig { it.copy(vibrateEnabled = false) }
            Toast.makeText(this, "涨幅异动：达标后仅通知（不震动）", Toast.LENGTH_SHORT).show()
        }

        binding.btnSurgeScanNow.setOnClickListener {
            binding.btnSurgeScanNow.isEnabled = false
            binding.btnSurgeScanNow.text = "扫描中..."
            lifecycleScope.launch {
                val res = AltcoinSurgeEngine(this@MainActivity, repo).scanOnce(manualTrigger = true)
                binding.btnSurgeScanNow.isEnabled = true
                binding.btnSurgeScanNow.text = "🔄 扫描"
                res.onSuccess { list ->
                    val hit = list.count { it.hitTarget }
                    Toast.makeText(this@MainActivity, "✅ 扫描完成，${list.size}币入榜，达标 $hit 个", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, "扫描失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnSurgeOpenCoinGlass.setOnClickListener {
            jumpToCoinGlass(currentSymbol, "overview")
            Toast.makeText(this, "已打开 CoinGlass 合约全览原榜", Toast.LENGTH_SHORT).show()
        }

        binding.btnRadarFilterAll.setOnClickListener { setRadarFilter("all") }
        binding.btnRadarFilterIgnition.setOnClickListener { setRadarFilter("ignition") }
        binding.btnRadarFilterSteady.setOnClickListener { setRadarFilter("steady") }
        binding.btnRadarFilterGreen.setOnClickListener { setRadarFilter("green") }
        binding.btnRadarFilterAccum.setOnClickListener { setRadarFilter("accum") }
        binding.btnRadarFilterReview.setOnClickListener {
            if (currentRadarFilter == "review") {
                reviewModeBarExpanded = !reviewModeBarExpanded
                renderAltRadarLists()
            } else {
                reviewSubMode = "main"
                reviewModeBarExpanded = true
                setRadarFilter("review")
            }
        }
        binding.btnReviewModeMain.setOnClickListener {
            reviewSubMode = "main"
            renderAltRadarLists()
        }
        binding.btnReviewModeShadow.setOnClickListener {
            reviewSubMode = "shadow"
            renderAltRadarLists()
        }
        binding.btnShadowManualSync.setOnClickListener {
            val queued = repo.queueAllShadowReviewsForTransfer()
            if (queued > 0) {
                Toast.makeText(this, "📡 已加入手动传输队列（${queued}条旧v1记录），电脑 5 秒内自动拉取", Toast.LENGTH_LONG).show()
                renderAltRadarLists()
            } else {
                Toast.makeText(this, "✅ 当前 48h 内旧v1记录已全部传完，无需重复传输", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnToggleReviewHeader.setOnClickListener {
            reviewHeaderExpanded = !reviewHeaderExpanded
            binding.radarReviewHeaderBody.visibility = if (reviewHeaderExpanded) View.VISIBLE else View.GONE
            binding.btnToggleReviewHeader.text = if (reviewHeaderExpanded) "收起 ▴" else "展开 ▾"
        }
        binding.btnReviewToggleAll.setOnClickListener {
            reviewCardsAllExpanded = !reviewCardsAllExpanded
            altReviewAdapter.setTodayCardsExpanded(reviewCardsAllExpanded)
            binding.btnReviewToggleAll.text = if (reviewCardsAllExpanded) "📁 收起全部卡片" else "📂 展开全部卡片"
        }

        binding.etReviewSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                reviewSearchQuery = s?.toString()?.trim()?.uppercase(Locale.US).orEmpty()
                binding.btnReviewSearchClear.visibility = if (reviewSearchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                if (currentRadarFilter == "review") renderAltRadarLists()
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        binding.btnReviewSearchClear.setOnClickListener {
            binding.etReviewSearch.setText("")
        }

        binding.btnRadarScanNow.setOnClickListener {
            binding.btnRadarScanNow.isEnabled = false
            binding.btnRadarScanNow.text = "扫描中..."
            lifecycleScope.launch {
                val res = AltcoinRadarEngine(this@MainActivity, repo).scanOnce(manualTrigger = true)
                binding.btnRadarScanNow.isEnabled = true
                binding.btnRadarScanNow.text = "🔄 扫描"
                res.onSuccess { list ->
                    Toast.makeText(this@MainActivity, "✅ 扫描完成，命中 ${list.size} 个潜力山寨", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(this@MainActivity, "扫描失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnRadarConfig.setOnClickListener {
            if (currentAlertsSubTab == "surge") {
                showAltSurgeConfigDialog()
            } else {
                showAltRadarConfigDialog()
            }
        }

        binding.btnClearRadarReviews.setOnClickListener {
            val isShadow = reviewSubMode == "shadow"
            val label = if (isShadow) "原胜率复盘(旧v1)" else "主胜率复盘(新v2)"
            AlertDialog.Builder(this)
                .setTitle("清空$label")
                .setMessage("确认清空「$label」全部历史复盘记录？")
                .setPositiveButton("清空") { _, _ ->
                    repo.clearAltReviews(isShadow = isShadow)
                    Toast.makeText(this, "已清空$label", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        setAlertsSubTab("price")
        setRadarFilter("all")
    }

    private fun setAlertsSubTab(sub: String) {
        currentAlertsSubTab = sub
        val isPrice = sub == "price"
        val isRadar = sub == "radar"
        val isSurge = sub == "surge"
        binding.alertsPricePanel.visibility = if (isPrice) View.VISIBLE else View.GONE
        binding.alertsRadarPanel.visibility = if (isRadar) View.VISIBLE else View.GONE
        binding.alertsSurgePanel.visibility = if (isSurge) View.VISIBLE else View.GONE
        binding.btnNewAlert.visibility = if (isPrice) View.VISIBLE else View.GONE
        binding.btnRadarConfig.visibility = if (isPrice) View.GONE else View.VISIBLE

        fun styleSub(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }
        styleSub(binding.btnAlertsSubPrice, isPrice)
        styleSub(binding.btnAlertsSubRadar, isRadar)
        styleSub(binding.btnAlertsSubSurge, isSurge)

        if (isRadar && repo.altRadarStatus.value.lastScanAt == 0L && !repo.altRadarStatus.value.scanning) {
            MonitorForegroundService.scanAltRadarNow(this)
        }
        if (isSurge && repo.altSurgeStatus.value.lastScanAt == 0L && !repo.altSurgeStatus.value.scanning) {
            MonitorForegroundService.scanAltSurgeNow(this)
        }
    }

    private fun setRadarFilter(filter: String) {
        currentRadarFilter = filter
        fun style(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }
        style(binding.btnRadarFilterAll, filter == "all")
        style(binding.btnRadarFilterIgnition, filter == "ignition")
        style(binding.btnRadarFilterSteady, filter == "steady")
        style(binding.btnRadarFilterGreen, filter == "green")
        style(binding.btnRadarFilterAccum, filter == "accum")
        style(binding.btnRadarFilterReview, filter == "review")
        renderAltRadarLists()
    }

    private fun renderAltRadarLists() {
        val isReview = currentRadarFilter == "review"
        val isShadow = reviewSubMode == "shadow"
        binding.radarReviewModeBar.visibility = if (isReview && reviewModeBarExpanded) View.VISIBLE else View.GONE
        binding.radarReviewHeader.visibility = if (isReview) View.VISIBLE else View.GONE
        binding.radarReviewSearchBar.visibility = if (isReview) View.VISIBLE else View.GONE
        binding.rvAltReviews.visibility = if (isReview) View.VISIBLE else View.GONE
        binding.rvAltSignals.visibility = if (isReview) View.GONE else View.VISIBLE

        binding.btnRadarFilterReview.text = when {
            !isReview -> "📊 胜率复盘 ▾"
            isShadow -> if (reviewModeBarExpanded) "📦 原复盘 ▴" else "📦 原复盘 ▾"
            else -> if (reviewModeBarExpanded) "🏆 主复盘 ▴" else "🏆 主复盘 ▾"
        }

        if (isReview) {
            fun styleModeBtn(btn: TextView, active: Boolean) {
                btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
                btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
            }
            styleModeBtn(binding.btnReviewModeMain, !isShadow)
            styleModeBtn(binding.btnReviewModeShadow, isShadow)

            val mainReviews = repo.altReviews.value
            val shadowReviews = repo.altShadowReviews.value
            val reviews = if (isShadow) shadowReviews else mainReviews
            val todayKey = AppRepository.reviewDayKey(System.currentTimeMillis())

            fun calcDayStats(list: List<com.aoying.monitor.model.AltSignalReview>): Triple<Int, String, String> {
                val today = list.filter { AppRepository.reviewDayKey(it.createdAt) == todayKey }
                val byCoin = today.groupBy { it.symbol }
                val cnt = byCoin.size
                if (cnt == 0) return Triple(0, "--", "--")
                val winCoins = byCoin.values.count { group ->
                    val first = group.minByOrNull { it.createdAt }?.entryPrice ?: 0.0
                    val maxH = group.maxOfOrNull { it.maxHighPrice } ?: 0.0
                    first > 0.0 && ((maxH - first) / first) * 100.0 >= 2.0
                }
                val wr = String.format(Locale.US, "%.1f%%", (winCoins * 100.0) / cnt)
                val avgMax = byCoin.values.map { group ->
                    val first = group.minByOrNull { it.createdAt }?.entryPrice ?: 0.0
                    val maxH = group.maxOfOrNull { it.maxHighPrice } ?: 0.0
                    if (first > 0.0) ((maxH - first) / first) * 100.0 else 0.0
                }.average()
                return Triple(cnt, wr, String.format(Locale.US, "+%.2f%%", avgMax))
            }

            val (mainCnt, mainWr, mainAvg) = calcDayStats(mainReviews)
            val (shadCnt, shadWr, shadAvg) = calcDayStats(shadowReviews)
            binding.tvRadarReviewAbCompare.text =
                "⚔️ 今日 A/B 对照：新v2 ${mainCnt}币/$mainWr(均$mainAvg)  vs  旧v1 ${shadCnt}币/$shadWr(均$shadAvg)"

            val todayItems = reviews.filter { AppRepository.reviewDayKey(it.createdAt) == todayKey }
            val (todayCoinCount, todayWinRate, todayAvgMax) = if (isShadow) {
                Triple(shadCnt, shadWr, shadAvg)
            } else {
                Triple(mainCnt, mainWr, mainAvg)
            }

            val syncedIds = repo.syncedReviewIds.value
            val queuedShadowIds = repo.shadowManualSyncIds.value
            val showShadowSyncBtn = isShadow && com.aoying.monitor.BuildConfig.IS_ADMIN_BUILD
            binding.btnShadowManualSync.visibility = if (showShadowSyncBtn) View.VISIBLE else View.GONE
            if (showShadowSyncBtn) {
                val cutoff = System.currentTimeMillis() - 48L * 3600L * 1000L
                val unsyncedShadow = shadowReviews.count { it.createdAt >= cutoff && !syncedIds.contains(it.id) }
                val pendingQ = queuedShadowIds.size
                binding.btnShadowManualSync.text = when {
                    pendingQ > 0 -> "⏳ 传输中($pendingQ)"
                    unsyncedShadow > 0 -> "📡 一键传输($unsyncedShadow)"
                    else -> "✅ 已全传"
                }
            }

            val modeLabel = if (isShadow) "📦原v1" else "🏆主v2"
            val adminSyncSuffix = if (com.aoying.monitor.BuildConfig.IS_ADMIN_BUILD) {
                val syncedToday = todayItems.count { syncedIds.contains(it.id) }
                if (isShadow) " · [手动传 $syncedToday/${todayItems.size}]"
                else " · [默认传 📡$syncedToday/${todayItems.size}]"
            } else ""
            binding.tvRadarReviewSummary.text =
                "$modeLabel 今日 ${todayCoinCount}币/${todayItems.size}推 · 胜率(≥2%) $todayWinRate · 均高 $todayAvgMax$adminSyncSuffix"
            val byType = AltReviewAdapter.formatByTypeWinRate(todayItems)
            binding.tvRadarReviewByType.text = if (byType.isNotBlank()) "今日分类型胜率：$byType" else "今日暂无推送（历史日期自动折叠在下方）"

            // 搜索仅限制于当天（08:00 周期内）已经推送的币种
            val displayReviews = if (reviewSearchQuery.isNotEmpty()) {
                todayItems.filter { it.symbol.uppercase(Locale.US).contains(reviewSearchQuery) }
            } else {
                reviews
            }
            altReviewAdapter.submit(
                displayReviews,
                forceShowToday = reviewSearchQuery.isNotEmpty(),
                syncedIds = syncedIds
            )
            binding.tvRadarEmpty.text = if (reviewSearchQuery.isNotEmpty()) {
                "今天（08:00起）暂未推送过包含「$reviewSearchQuery」的币种"
            } else if (isShadow) {
                "暂无上一代 v1 对照记录\n后台静默扫描命中旧策略时会自动沉淀在此，点右上「📡 一键传输」可手动发给电脑"
            } else {
                "暂无新一代 v2 高分复盘记录\n当雷达扫到 ≥${repo.altRadarConfig.value.alertScoreThreshold} 分信号时会自动入库并默认传给电脑"
            }
            binding.tvRadarEmpty.visibility = if (displayReviews.isEmpty()) View.VISIBLE else View.GONE
        } else {
            val all = repo.altSignals.value
            val filtered = when (currentRadarFilter) {
                "ignition" -> all.filter { it.strategy == AltStrategyType.IGNITION }
                "steady" -> all.filter { it.strategy == AltStrategyType.STEADY_CLIMB }
                "green" -> all.filter { it.strategy == AltStrategyType.CONSECUTIVE_GREEN }
                "accum" -> all.filter { it.strategy == AltStrategyType.SIDEWAYS_ACCUM }
                else -> all
            }
            val syncedIds = repo.syncedReviewIds.value
            val todayKey = AppRepository.reviewDayKey(System.currentTimeMillis())
            val syncedKeys = if (com.aoying.monitor.BuildConfig.IS_ADMIN_BUILD) {
                repo.altReviews.value
                    .filter { AppRepository.reviewDayKey(it.createdAt) == todayKey && syncedIds.contains(it.id) }
                    .map { "${it.symbol}|${it.strategy.name}" }
                    .toSet()
            } else emptySet()
            altSignalAdapter.submit(filtered, syncedKeys)
            binding.tvRadarEmpty.text = "暂未扫描到 ≥60 分的强潜力山寨币\n点「🔄 扫描」或在「⚙️ 参数」调整阈值"
            binding.tvRadarEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun syncStrategyDrawerUi(
        cfg: com.aoying.monitor.model.AltRadarConfig,
        surgeCfg: com.aoying.monitor.model.AltSurgeConfig
    ) {
        val enabledCnt = listOf(
            cfg.enableIgnition,
            cfg.enableSteadyClimb,
            cfg.enableConsecutiveGreen,
            cfg.enableSidewaysAccum,
            surgeCfg.enableRapidPump
        ).count { it }
        val arrow = if (strategyDrawerExpanded) "▴" else "▾"
        binding.btnToggleStrategyDrawer.text = "🎛️ 策略管理 (已启 $enabledCnt/5) $arrow"

        val st = repo.altRadarStatus.value
        val btcSign = if (st.btc15mPct >= 0.0) "+" else ""
        val dot = if (!cfg.enabled) "⏸" else if (st.btcRedLight) "🔴" else "🟢"
        val stateTxt = if (!cfg.enabled) "猎庄已关" else "猎庄开"
        binding.tvRadarCompactStatus.text = "$dot $stateTxt · BTC ${btcSign}${String.format(Locale.US, "%.2f", st.btc15mPct)}% · ${enabledCnt}/5"
        binding.tvRadarCompactStatus.setTextColor(
            Color.parseColor(
                when {
                    !cfg.enabled -> "#8A9BB5"
                    st.btcRedLight -> "#F6465D"
                    else -> "#0ECB81"
                }
            )
        )

        fun styleToggle(btn: TextView, label: String, on: Boolean, activeHex: String) {
            btn.text = if (on) "$label 开" else "$label 关"
            btn.setBackgroundResource(if (on) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (on) activeHex else "#64748B"))
        }
        fun styleMode(btnVib: TextView, btnOnly: TextView, vib: Boolean) {
            btnVib.setBackgroundResource(if (vib) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btnVib.setTextColor(Color.parseColor(if (vib) "#F0B90B" else "#8A9BB5"))
            btnOnly.setBackgroundResource(if (!vib) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btnOnly.setTextColor(Color.parseColor(if (!vib) "#F0B90B" else "#8A9BB5"))
        }

        styleToggle(binding.btnToggleIgn, "🚀 点火", cfg.enableIgnition, "#F0B90B")
        styleMode(binding.btnIgnModeVibrate, binding.btnIgnModeOnly, cfg.ignitionVibrateEnabled)

        styleToggle(binding.btnToggleSteady, "🚜 推土", cfg.enableSteadyClimb, "#34D399")
        styleMode(binding.btnSteadyModeVibrate, binding.btnSteadyModeOnly, cfg.steadyClimbVibrateEnabled)

        styleToggle(binding.btnToggleGreen, "🕯️ 连阳", cfg.enableConsecutiveGreen, "#4ADE80")
        styleMode(binding.btnGreenModeVibrate, binding.btnGreenModeOnly, cfg.consecutiveGreenVibrateEnabled)

        styleToggle(binding.btnToggleAccum, "🤫 吸筹", cfg.enableSidewaysAccum, "#C084FC")
        styleMode(binding.btnAccumModeVibrate, binding.btnAccumModeOnly, cfg.sidewaysAccumVibrateEnabled)

        styleToggle(binding.btnToggleRapid, "⚡ 爆拉", surgeCfg.enableRapidPump, "#FB7185")
        styleMode(binding.btnRapidModeVibrate, binding.btnRapidModeOnly, surgeCfg.vibrateEnabled)
    }

    /**
     * 全屏覆盖式参数/说明弹窗（完全铺满手机屏幕，顶部标题栏 + 中间滚动内容 + 底部固定操作栏）
     */
    private fun showFullscreenOverlayDialog(
        title: String,
        bodyScrollView: android.widget.ScrollView,
        positiveText: String?,
        onPositive: (() -> Unit)? = null
    ) {
        val dp = resources.displayMetrics.density
        val dialog = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B101B"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        }
        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = TextView(this).apply {
            text = "✕ 关闭"
            setBackgroundResource(R.drawable.bg_chip)
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(tvTitle)
        header.addView(btnClose)
        wrapper.addView(header)

        // Middle ScrollView
        bodyScrollView.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
        wrapper.addView(bodyScrollView)

        // Bottom Action Bar
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        }
        if (positiveText != null && onPositive != null) {
            val btnCancel = TextView(this).apply {
                text = "取消"
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 13.5f
                gravity = Gravity.CENTER
                setPadding(0, (11 * dp).toInt(), 0, (11 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { dialog.dismiss() }
            }
            val btnOk = TextView(this).apply {
                text = positiveText
                setBackgroundResource(R.drawable.bg_btn_amber)
                setTextColor(Color.parseColor("#111827"))
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, (11 * dp).toInt(), 0, (11 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.8f).apply {
                    marginStart = (10 * dp).toInt()
                }
                setOnClickListener {
                    onPositive()
                    dialog.dismiss()
                }
            }
            footer.addView(btnCancel)
            footer.addView(btnOk)
        } else {
            val btnDone = TextView(this).apply {
                text = "知道了"
                setBackgroundResource(R.drawable.bg_btn_amber)
                setTextColor(Color.parseColor("#111827"))
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, (11 * dp).toInt(), 0, (11 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                setOnClickListener { dialog.dismiss() }
            }
            footer.addView(btnDone)
        }
        wrapper.addView(footer)

        dialog.setContentView(wrapper)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.parseColor("#0B101B")))
            statusBarColor = Color.parseColor("#111827")
        }
        dialog.show()
    }

    private fun showAltRadarConfigDialog() {
        val cfg = repo.altRadarConfig.value
        val dp = resources.displayMetrics.density
        val scroll = android.widget.ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
        }
        scroll.addView(root)

        fun fmtNum(v: Double): String = if (v % 1.0 == 0.0) v.toInt().toString() else String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')

        fun addSectionHeader(title: String, colorHex: String) {
            val tv = TextView(this).apply {
                text = title
                setTextColor(Color.parseColor(colorHex))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (12 * dp).toInt(); bottomMargin = (4 * dp).toInt() }
            }
            root.addView(tv)
        }

        fun makeSwitchRow(title: String, checked: Boolean): Pair<LinearLayout, MaterialSwitch> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (4 * dp).toInt() }
            }
            val tv = TextView(this).apply {
                text = title
                setTextColor(Color.parseColor("#E6EDF7"))
                textSize = 12.5f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sw = MaterialSwitch(this).apply { isChecked = checked }
            row.addView(tv)
            row.addView(sw)
            return row to sw
        }

        fun makeField(label: String, hintDesc: String, initial: String, signedDecimal: Boolean = true): EditText {
            val tv = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
            }
            val tvHint = TextView(this).apply {
                text = hintDesc
                setTextColor(Color.parseColor("#7C8EA8"))
                textSize = 10.5f
            }
            val et = EditText(this).apply {
                setText(initial)
                inputType = if (signedDecimal) {
                    android.text.InputType.TYPE_CLASS_NUMBER or
                        android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or
                        android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
                } else {
                    android.text.InputType.TYPE_CLASS_NUMBER
                }
                setTextColor(Color.WHITE)
                textSize = 13f
            }
            root.addView(tv)
            root.addView(tvHint)
            root.addView(et)
            return et
        }

        // 顶部：参数详解说明书按钮
        val btnGuide = TextView(this).apply {
            text = "📖 点击查看：主升点火 & 推土机慢牛 参数详解与实战推荐"
            setBackgroundResource(R.drawable.bg_chip_active)
            setTextColor(Color.parseColor("#F0B90B"))
            textSize = 11.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * dp).toInt() }
            setOnClickListener { showAltRadarParamGuideDialog() }
        }
        root.addView(btnGuide)

        // 一键套用 3 套实战推荐配置
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * dp).toInt() }
        }
        fun makePresetChip(label: String, marginStartDp: Int = 0): TextView {
            return TextView(this).apply {
                text = label
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(Color.parseColor("#93C5FD"))
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding((6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (marginStartDp * dp).toInt()
                }
            }
        }
        val btnPresetEarly = makePresetChip("⚡ 极早潜伏", 0)
        val btnPresetDefault = makePresetChip("⚖️ 默认均衡", 6)
        val btnPresetStrict = makePresetChip("🛡️ 严选高胜率", 6)
        presetRow.addView(btnPresetEarly)
        presetRow.addView(btnPresetDefault)
        presetRow.addView(btnPresetStrict)
        root.addView(presetRow)

        // ==================== 分区 1：数据源与通用参数 ====================
        addSectionHeader("一、数据源与通用参数", "#F0B90B")

        val lblSrc = TextView(this).apply {
            text = "行情数据源（推荐双所融合：币安受限时自动切 Bybit）"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
        }
        val srcOptions = RadarDataSource.values()
        val spSource = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                srcOptions.map { it.label }
            )
            setSelection(srcOptions.indexOf(cfg.dataSource).coerceAtLeast(0))
        }
        root.addView(lblSrc)
        root.addView(spSource)

        val (r1, swEnabled) = makeSwitchRow("开启山寨猎庄后台实时扫描", cfg.enabled)
        val (rPush, swPush) = makeSwitchRow("达标信号触发手机通知（震动在面板选）", cfg.pushAlertEnabled)
        val (rRed, swRed) = makeSwitchRow("大盘红灯保护（BTC 15m≤-1.5% 静音普通主升）", cfg.btcRedLightFilter)
        val (rChop, swChop) = makeSwitchRow("🛡️ 开启箱体震荡过滤器（自动豁免真突破 & 横盘吸筹）", cfg.enableChopFilter)
        root.addView(r1)
        root.addView(rPush)
        root.addView(rRed)
        root.addView(rChop)

        val lblChopLvl = TextView(this).apply {
            text = "震荡过滤强度（拦截如 FIGHTUSDT 这种 24h 画门箱体）"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
        }
        val chopOptions = listOf(
            "宽松（只滤极端画门：ER<0.16 且均线穿越≥6次）",
            "标准（推荐：ER<0.22 或均线穿越≥5次且困箱体内）",
            "严格（强趋势：必须站出24h箱体上沿或强放量破局）"
        )
        val spChopLevel = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, chopOptions)
            setSelection(cfg.chopFilterLevel.coerceIn(0, 2))
        }
        root.addView(lblChopLvl)
        root.addView(spChopLevel)

        val etPoll = makeField("扫描间隔（秒，15~300）", "后台每隔多少秒扫一次全市场，默认 30 秒", cfg.pollIntervalSec.toString(), false)
        val etVol = makeField("最低 24h 成交额（百万 USDT）", "过滤死币和流动性差的土狗；默认 5（即 500 万 U）", fmtNum(cfg.minVolume24hMillion), true)
        val etScore = makeField("报警最低分数线（55~95 分）", "总分达到该线才发通知；越高越精但信号越少，默认 75", cfg.alertScoreThreshold.toString(), false)
        val etCd = makeField("同币种重复报警冷却（分钟）", "同一币同策略在冷却时间内不重复打扰，默认 30 分钟", cfg.cooldownMinutes.toString(), false)

        // ==================== 分区 2：🚀 主升点火 ====================
        addSectionHeader("二、🚀 主升点火 检测参数（爆发突破型）", "#F59E0B")
        val (rIgn, swIgn) = makeSwitchRow("启用 🚀 主升点火策略", cfg.enableIgnition)
        root.addView(rIgn)

        val etIgnMin24 = makeField("24h 涨幅下限（%）", "允许超跌反转启动，默认 -20%（太高会漏底部启动）", fmtNum(cfg.ignMin24hPct), true)
        val etIgnMax24 = makeField("24h 涨幅上限（%）", "防止追高已涨飞的山顶币，默认 +25%", fmtNum(cfg.ignMax24hPct), true)
        val etIgnMin15m = makeField("当前 15m 最小涨幅（%）", "本根 15m 至少涨多少才算点火，默认 0.8%", fmtNum(cfg.ignMin15mPct), true)
        val etIgnOi = makeField("15m 持仓量 OI 增幅起步线（%）", "15 分钟内合约资金流入门槛，默认 2%（严选可改 5%）", fmtNum(cfg.ignMinOi15mPct), true)
        val etIgnVol = makeField("15m 放量倍数起步线（倍）", "本根 15m 成交额 ÷ 24h 均量，默认 1.8x（严选改 2.5x）", fmtNum(cfg.ignMinVolRatio), true)

        // ==================== 分区 3：🚜 推土机慢牛 ====================
        addSectionHeader("三、🚜 推土机慢牛 检测参数（稳步控盘前期）", "#34D399")
        val (rSteady, swSteady) = makeSwitchRow("启用 🚜 推土机慢牛策略", cfg.enableSteadyClimb)
        root.addView(rSteady)

        val etSteadyN = makeField("连续检测 15m K线根数（4~12 根）", "6 根=1.5小时，改 4 根(1小时)可更早潜伏", cfg.steadyCandleCount.toString(), false)
        val etSteadyGreen = makeField("最少收阳根数（≤ 检测根数）", "如 6 根里至少 5 根收阳，确保碎步连阳不乱砸", cfg.steadyMinGreenCount.toString(), false)
        val etSteadyMinG = makeField("前期累计涨幅下限（%）", "这段时间内至少涨多少才算走出趋势，默认 4%", fmtNum(cfg.steadyMinGainPct), true)
        val etSteadyMaxG = makeField("前期累计涨幅上限（%）", "锁死前期！超过上限说明已进加速末端不追高，默认 18%", fmtNum(cfg.steadyMaxGainPct), true)
        val etSteadyR2 = makeField("趋势顺滑度 R² 最低门槛（0.50~0.98）", "越接近 1 越像尺子画的斜坡；默认 0.80，严选 0.88", fmtNum(cfg.steadyMinR2), true)
        val etSteadyAmp = makeField("最大单根振幅限制（%）", "超过该振幅视为暴力插针而非慢牛，默认 8.5%", fmtNum(cfg.steadyMaxSingleAmpPct), true)

        // ==================== 分区 4：🕯️ 连续阳线 ====================
        addSectionHeader("四、🕯️ 连续阳线 检测参数（宽容微阴换手 + 严控总回调）", "#4ADE80")
        val (rGreen, swGreen) = makeSwitchRow("启用 🕯️ 连续阳线策略（专抓 SOXSUSDT 形态）", cfg.enableConsecutiveGreen)
        root.addView(rGreen)

        val etGreenMinCnt = makeField("最少阳线根数（3~10 根 15m）", "整波连阳里至少有几根实打实的阳线，默认 4 根", cfg.greenMinCount.toString(), false)
        val etGreenMinGain = makeField("连阳最小累计涨幅（%）", "整波连阳累计至少涨多少，默认 2.0%（防死鱼微阳）", fmtNum(cfg.greenMinGainPct), true)
        val etGreenMaxReds = makeField("允许夹杂最多微阴根数（0~4 根）", "中途允许换手小阴线根数（不连跌），填 0=严格纯连阳，默认 2", cfg.greenMaxMinorReds.toString(), false)
        val etGreenMaxDrop = makeField("单根微阴最大跌幅上限（%）", "超过该跌幅的阴线直接打断连阳，默认 0.6%", fmtNum(cfg.greenMaxRedDropPct), true)
        val etGreenMaxPb = makeField("整波最大允许回调占比（%）", "中途回撤占本波总涨幅的上限，防深幅震荡，默认 25%", fmtNum(cfg.greenMaxPullbackRatioPct), true)

        // ==================== 分区 5：🤫 横盘吸筹 ====================
        addSectionHeader("五、🤫 横盘吸筹 检测参数（阶段1提前潜伏）", "#C084FC")
        val (rAccum, swAccum) = makeSwitchRow("启用 🤫 横盘吸筹偷跑策略", cfg.enableSidewaysAccum)
        root.addView(rAccum)

        val etAccumAmp = makeField("4小时最大横盘振幅（%）", "价格被压在多窄的箱体里才算死鱼横盘，默认 6.5%", fmtNum(cfg.accumMax4hAmpPct), true)
        val etAccumOi = makeField("1h/4h 持仓量 OI 偷涨最低增幅（%）", "价格没动但 OI 至少偷涨多少才算建仓，默认 10%", fmtNum(cfg.accumMinOiPct), true)

        // 绑定 3 套预设一键填入
        btnPresetEarly.setOnClickListener {
            etVol.setText("3"); etScore.setText("70"); etIgnOi.setText("1.5"); etIgnVol.setText("1.5")
            etSteadyN.setText("4"); etSteadyGreen.setText("4"); etSteadyMinG.setText("2"); etSteadyMaxG.setText("12")
            etSteadyR2.setText("0.78"); etSteadyAmp.setText("7")
            etGreenMinCnt.setText("4"); etGreenMinGain.setText("1.5"); etGreenMaxReds.setText("2"); etGreenMaxDrop.setText("0.7"); etGreenMaxPb.setText("30")
            etAccumAmp.setText("7.5"); etAccumOi.setText("8")
            Toast.makeText(this, "已填入「⚡ 极早潜伏」推荐参数，点底部保存生效", Toast.LENGTH_SHORT).show()
        }
        btnPresetDefault.setOnClickListener {
            spSource.setSelection(0)
            etPoll.setText("30"); etVol.setText("5"); etScore.setText("75"); etCd.setText("30")
            etIgnMin24.setText("-20"); etIgnMax24.setText("25"); etIgnMin15m.setText("0.8"); etIgnOi.setText("2"); etIgnVol.setText("1.8")
            etSteadyN.setText("6"); etSteadyGreen.setText("5"); etSteadyMinG.setText("2.5"); etSteadyMaxG.setText("18")
            etSteadyR2.setText("0.80"); etSteadyAmp.setText("8.5")
            etGreenMinCnt.setText("4"); etGreenMinGain.setText("2"); etGreenMaxReds.setText("2"); etGreenMaxDrop.setText("0.6"); etGreenMaxPb.setText("25")
            etAccumAmp.setText("6.5"); etAccumOi.setText("10")
            Toast.makeText(this, "已恢复「⚖️ 默认均衡」推荐参数，点底部保存生效", Toast.LENGTH_SHORT).show()
        }
        btnPresetStrict.setOnClickListener {
            etVol.setText("10"); etScore.setText("80"); etIgnMin15m.setText("1.2"); etIgnOi.setText("5"); etIgnVol.setText("2.5")
            etSteadyN.setText("6"); etSteadyGreen.setText("6"); etSteadyMinG.setText("3.5"); etSteadyMaxG.setText("16")
            etSteadyR2.setText("0.88"); etSteadyAmp.setText("6.5")
            etGreenMinCnt.setText("5"); etGreenMinGain.setText("3"); etGreenMaxReds.setText("1"); etGreenMaxDrop.setText("0.4"); etGreenMaxPb.setText("18")
            etAccumAmp.setText("5"); etAccumOi.setText("15")
            Toast.makeText(this, "已填入「🛡️ 严选高胜率」推荐参数，点底部保存生效", Toast.LENGTH_SHORT).show()
        }

        showFullscreenOverlayDialog(
            title = "⚙️ 山寨猎庄全策略参数",
            bodyScrollView = scroll,
            positiveText = "保存并立即扫描"
        ) {
            val selSrc = srcOptions.getOrElse(spSource.selectedItemPosition) { RadarDataSource.DUAL }
            val chopLvl = spChopLevel.selectedItemPosition.coerceIn(0, 2)
            val poll = (etPoll.text.toString().trim().toIntOrNull() ?: 30).coerceIn(15, 300)
            val vol = (etVol.text.toString().trim().toDoubleOrNull() ?: 5.0).coerceIn(0.5, 500.0)
            val score = (etScore.text.toString().trim().toIntOrNull() ?: 75).coerceIn(55, 95)
            val cd = (etCd.text.toString().trim().toIntOrNull() ?: 30).coerceIn(1, 720)

            val ignMin24 = (etIgnMin24.text.toString().trim().toDoubleOrNull() ?: -20.0).coerceIn(-80.0, 50.0)
            val ignMax24 = (etIgnMax24.text.toString().trim().toDoubleOrNull() ?: 25.0).coerceIn(1.0, 200.0)
            val ignMin15m = (etIgnMin15m.text.toString().trim().toDoubleOrNull() ?: 0.8).coerceIn(0.1, 30.0)
            val ignOi = (etIgnOi.text.toString().trim().toDoubleOrNull() ?: 2.0).coerceIn(0.5, 50.0)
            val ignVol = (etIgnVol.text.toString().trim().toDoubleOrNull() ?: 1.8).coerceIn(1.0, 20.0)

            val stN = (etSteadyN.text.toString().trim().toIntOrNull() ?: 6).coerceIn(4, 12)
            val stGreen = (etSteadyGreen.text.toString().trim().toIntOrNull() ?: 5).coerceIn(3, stN)
            val stMinG = (etSteadyMinG.text.toString().trim().toDoubleOrNull() ?: 2.5).coerceIn(1.0, 50.0)
            val stMaxG = (etSteadyMaxG.text.toString().trim().toDoubleOrNull() ?: 18.0).coerceIn(3.0, 100.0)
            val stR2 = (etSteadyR2.text.toString().trim().toDoubleOrNull() ?: 0.80).coerceIn(0.50, 0.98)
            val stAmp = (etSteadyAmp.text.toString().trim().toDoubleOrNull() ?: 8.5).coerceIn(2.0, 30.0)

            val gCnt = (etGreenMinCnt.text.toString().trim().toIntOrNull() ?: 4).coerceIn(3, 10)
            val gGain = (etGreenMinGain.text.toString().trim().toDoubleOrNull() ?: 2.0).coerceIn(0.5, 30.0)
            val gReds = (etGreenMaxReds.text.toString().trim().toIntOrNull() ?: 2).coerceIn(0, 4)
            val gDrop = (etGreenMaxDrop.text.toString().trim().toDoubleOrNull() ?: 0.6).coerceIn(0.1, 3.0)
            val gPb = (etGreenMaxPb.text.toString().trim().toDoubleOrNull() ?: 25.0).coerceIn(5.0, 60.0)
            val aAmp = (etAccumAmp.text.toString().trim().toDoubleOrNull() ?: 6.5).coerceIn(2.0, 20.0)
            val aOi = (etAccumOi.text.toString().trim().toDoubleOrNull() ?: 10.0).coerceIn(3.0, 100.0)

            repo.updateAltRadarConfig {
                it.copy(
                    enabled = swEnabled.isChecked,
                    dataSource = selSrc,
                    pollIntervalSec = poll,
                    minVolume24hMillion = vol,
                    alertScoreThreshold = score,
                    cooldownMinutes = cd,
                    enableIgnition = swIgn.isChecked,
                    enableSteadyClimb = swSteady.isChecked,
                    enableConsecutiveGreen = swGreen.isChecked,
                    enableSidewaysAccum = swAccum.isChecked,
                    enablePullback = false,
                    pushAlertEnabled = swPush.isChecked,
                    btcRedLightFilter = swRed.isChecked,
                    enableChopFilter = swChop.isChecked,
                    chopFilterLevel = chopLvl,
                    ignMin24hPct = ignMin24,
                    ignMax24hPct = ignMax24,
                    ignMin15mPct = ignMin15m,
                    ignMinOi15mPct = ignOi,
                    ignMinVolRatio = ignVol,
                    steadyCandleCount = stN,
                    steadyMinGreenCount = stGreen,
                    steadyMinGainPct = stMinG,
                    steadyMaxGainPct = stMaxG,
                    steadyMinR2 = stR2,
                    steadyMaxSingleAmpPct = stAmp,
                    greenMinCount = gCnt,
                    greenMinGainPct = gGain,
                    greenMaxMinorReds = gReds,
                    greenMaxRedDropPct = gDrop,
                    greenMaxPullbackRatioPct = gPb,
                    accumMax4hAmpPct = aAmp,
                    accumMinOiPct = aOi
                )
            }
            MonitorForegroundService.scanAltRadarNow(this)
            Toast.makeText(this, "参数已保存，正在按新配置双所扫描...", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAltRadarParamGuideDialog() {
        val guideText = """
            【一、数据源与通用参数详解】
            • 数据源模式：推荐「双所融合」。双所共有的币优先取 Binance（盘口最深 + 真实主动买盘），Bybit 独有的 150+ 新山寨走 Bybit；当梯子节点被币安 451 限制时会自动无缝切 Bybit，永不断线。
            • 最低 24h 成交额：过滤无人交易的死币和假盘口。默认 500 万 U；想抓更小盘妖币可改 200~300 万 U，想只做大流动性主流山寨改 1000~2000 万 U。
            • 报警最低分数线：满分 100 分。70 分出信号多、75 分最均衡、80+ 分只报极强控盘币。
            • 大盘红灯保护：当 BTC 15m 急跌 ≤ -1.5% 时自动静音普通主升信号（除非该币强于 BTC +3% 以上），防大盘带崩。

            【二、🚀 主升点火 参数详解（爆发突破型）】
            专抓「大资金突然进场、持仓量 OI 激增、放量突破」的第一波爆发：
            • 24h 涨幅下限 ~ 上限（默认 -20% ~ +25%）：下限设 -20% 是为了不错过「昨天超跌、今天底部放量反转」的币；上限设 +25% 防止追在暴涨山顶。
            • 15m 最小涨幅（默认 0.8%）：本根 15m 必须实打实涨起来才评估，滤掉横盘噪音。
            • 15m OI 增幅起步线（默认 2%）：OI 是合约真金白银开仓量。OI 暴增说明主力真建仓，而非散户现货对倒。
            • 15m 量比起步线（默认 1.8x）：本根 15m 成交额对比 24h 平均 15m 成交额的倍数；连续 2 根放量会额外加分，长上影墓碑针会重扣 15 分。

            【三、🚜 推土机慢牛 参数详解（稳步控盘前期）】
            专抓「前期横盘死鱼 → 每 15 分钟碎步连阳抬高 → 还没加速冲顶」的黄金上车期：
            • 检测 15m K线根数（默认 6 根 = 1.5 小时）：根数越少（如 4 根 = 1 小时）发现越早但易混入小反弹；根数越多（如 8 根 = 2 小时）形态越稳。
            • 最少收阳根数（默认 5 根）：允许 6 根里最多夹 1 根小十字/小回调，杜绝大起大落的震荡币。
            • 前期累计涨幅区间（默认 4% ~ 18%）：最核心防追高阀！刚涨 4%~18% 还在山脚/半坡，超过 18% 说明已进入加速派发尾声直接过滤。
            • 趋势顺滑度 R²（默认 0.80）：统计学线性拟合度（0~1）。乱震荡的币只有 0.3~0.5，庄家控盘推土机通常 ≥ 0.85~0.95；数值越高形态越像尺子画的直线斜坡。
            • 最大单根振幅（默认 8.5%）：踢掉单根暴力插针币（那种归「⚡ 极速爆拉」抓）。

            【四、🕯️ 连续阳线 参数详解（专抓 SOXSUSDT 形态）】
            完全无视 24h 涨跌正负！专门解决「24h 还是负的，但 15m 已经走出 4~6 根连续实阳」的漏报问题：
            • 最少连续收阳根数（默认 4 根 = 1 小时）：连续收阳越多确定性越强，建议 4~5 根。
            • 连阳最小累计涨幅（默认 2.0%）：过滤原地微幅波动的假阳线，确保实打实推高。

            【五、🤫 横盘吸筹 参数详解（阶段 1 提前 1~4 小时潜伏）】
            专抓「价格装死横盘，但合约持仓量 OI 悄悄暴涨」的狗庄建仓信号：
            • 4小时最大横盘振幅（默认 6.5%）：振幅越小说明盘面被压得越紧、吸筹越充分。
            • 1h/4h OI 偷涨最低增幅（默认 10%）：价格没动但 OI 增幅超 10%~20% 往往预示即将变盘拉升。

            【六、公共狗庄硬核加成（自动叠加到所有策略）】
            • 💎 期现价差：合约低于现货 ≥0.25%（现货领涨逼空）+10 分；合约高于现货 ≥0.5%（散户追高）-10 分。
            • 🐋 大户/散户多空比背离（币安）：大户偏多且散户偏空 +8 分。
            • 🧱 流动性买墙 & 💥 清算地图：买墙护盘 +6 / 上方卖墙 -6；上方空头燃料足 +6 / 下方未扫多头清算 -6。
            • ⚠️ 派发防接盘锁：价涨但 OI 反跌 ≤-3% 重扣 15 分，防止接庄家出货盘。

            【七、3 套实战推荐配置】
            1. ⚡ 极早潜伏：成交额 300万U | 报警线 70分 | 推土机 4根4阳/涨幅2~12% | 连阳 4根/1.5% | 吸筹 OI≥8%
            2. ⚖️ 默认均衡：成交额 500万U | 报警线 75分 | 推土机 6根5阳/涨幅2.5~18% | 连阳 4根/2% | 吸筹 OI≥10%
            3. 🛡️ 严选高胜率：成交额 1000万U | 报警线 80分 | 推土机 6根6阳/R²≥0.88 | 连阳 5根/3% | 吸筹 OI≥15%
        """.trimIndent()

        val dp = resources.displayMetrics.density
        val sv = android.widget.ScrollView(this)
        val tv = TextView(this).apply {
            text = guideText
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setLineSpacing(4f * dp, 1.0f)
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
        }
        sv.addView(tv)
        showFullscreenOverlayDialog(
            title = "📖 猎庄参数详解与实战推荐",
            bodyScrollView = sv,
            positiveText = null
        )
    }

    private fun showAltSurgeConfigDialog() {
        val cfg = repo.altSurgeConfig.value
        val dp = resources.displayMetrics.density
        val scroll = android.widget.ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (8 * dp).toInt())
        }
        scroll.addView(root)

        fun makeSwitchRow(title: String, checked: Boolean): Pair<LinearLayout, MaterialSwitch> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * dp).toInt() }
            }
            val tv = TextView(this).apply {
                text = title
                setTextColor(Color.parseColor("#E6EDF7"))
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sw = MaterialSwitch(this).apply { isChecked = checked }
            row.addView(tv)
            row.addView(sw)
            return row to sw
        }

        fun makeField(label: String, initial: String, decimal: Boolean = true): EditText {
            val tv = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#8A9BB5"))
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
            }
            val et = EditText(this).apply {
                setText(initial)
                inputType = if (decimal) {
                    android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                } else {
                    android.text.InputType.TYPE_CLASS_NUMBER
                }
                setTextColor(Color.WHITE)
            }
            root.addView(tv)
            root.addView(et)
            return et
        }

        val (r1, swEnabled) = makeSwitchRow("开启山寨涨幅异常实时检测", cfg.enabled)
        val (rRapid, swRapid) = makeSwitchRow("⚡ 开启短线极速爆拉检测（旱地拔葱）", cfg.enableRapidPump)
        val (r24h, sw24h) = makeSwitchRow("🔥 开启 24h 妖币涨幅榜检测", cfg.enable24hSurge)
        val (r2, swExcl) = makeSwitchRow("自动排除主流币（BTC/ETH/SOL等）", cfg.excludeMajors)
        root.addView(r1)
        root.addView(rRapid)
        root.addView(r24h)
        root.addView(r2)

        val fmtTarget = if (cfg.targetGainPct % 1.0 == 0.0) cfg.targetGainPct.toInt().toString() else String.format(Locale.US, "%.1f", cfg.targetGainPct)
        val fmtRapid = if (cfg.rapidGainPct % 1.0 == 0.0) cfg.rapidGainPct.toInt().toString() else String.format(Locale.US, "%.1f", cfg.rapidGainPct)
        val fmtVol = if (cfg.minVolume24hMillion % 1.0 == 0.0) cfg.minVolume24hMillion.toInt().toString() else String.format(Locale.US, "%.1f", cfg.minVolume24hMillion)
        val fmtStep = if (cfg.stepRepeatPct % 1.0 == 0.0) cfg.stepRepeatPct.toInt().toString() else String.format(Locale.US, "%.1f", cfg.stepRepeatPct)

        val etRapidWin = makeField("⚡ 极速爆拉时间窗口（分钟，1~30，默认 5）", cfg.rapidWindowMinutes.toString(), decimal = false)
        val etRapidPct = makeField("⚡ 极速爆拉涨幅阈值（%，无视24h涨跌，默认 10）", fmtRapid, decimal = true)
        val etRapidCd = makeField("⚡ 极速爆拉单币冷却（分钟，默认 15）", cfg.rapidCooldownMinutes.toString(), decimal = false)
        val etTarget = makeField("🔥 24h 妖币涨幅阈值（%，默认 100 即翻倍）", fmtTarget, decimal = true)
        val etPoll = makeField("🔄 实时扫描间隔（秒，5~300，默认 15）", cfg.pollIntervalSec.toString(), decimal = false)
        val etVol = makeField("💧 最低 24h 成交额（百万 U，0=不限，默认 1）", fmtVol, decimal = true)
        val etCd = makeField("⏳ 24h 榜同币冷却（分钟，默认 60）", cfg.cooldownMinutes.toString(), decimal = false)
        val etStep = makeField("📈 24h 阶梯追报幅度（%，如填 50 则 150%/200% 再报，0=关）", fmtStep, decimal = true)

        showFullscreenOverlayDialog(
            title = "⚙️ 涨幅异动 / 极速爆拉参数",
            bodyScrollView = scroll,
            positiveText = "保存并立即扫描"
        ) {
            val rapidWin = (etRapidWin.text.toString().trim().toIntOrNull() ?: 5).coerceIn(1, 30)
            val rapidPct = (etRapidPct.text.toString().trim().toDoubleOrNull() ?: 10.0).coerceIn(1.0, 500.0)
            val rapidCd = (etRapidCd.text.toString().trim().toIntOrNull() ?: 15).coerceIn(1, 720)
            val target = (etTarget.text.toString().trim().toDoubleOrNull() ?: 100.0).coerceIn(1.0, 10000.0)
            val poll = (etPoll.text.toString().trim().toIntOrNull() ?: 15).coerceIn(5, 300)
            val vol = (etVol.text.toString().trim().toDoubleOrNull() ?: 1.0).coerceIn(0.0, 1000.0)
            val cd = (etCd.text.toString().trim().toIntOrNull() ?: 60).coerceIn(1, 1440)
            val step = (etStep.text.toString().trim().toDoubleOrNull() ?: 50.0).coerceIn(0.0, 5000.0)
            repo.updateAltSurgeConfig {
                it.copy(
                    enabled = swEnabled.isChecked,
                    enableRapidPump = swRapid.isChecked,
                    enable24hSurge = sw24h.isChecked,
                    excludeMajors = swExcl.isChecked,
                    rapidWindowMinutes = rapidWin,
                    rapidGainPct = rapidPct,
                    rapidCooldownMinutes = rapidCd,
                    targetGainPct = target,
                    pollIntervalSec = poll,
                    minVolume24hMillion = vol,
                    cooldownMinutes = cd,
                    stepRepeatPct = step
                )
            }
            MonitorForegroundService.scanAltSurgeNow(this)
            Toast.makeText(this, "参数已保存，正在扫描全网合约榜...", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAlertEditorDialog(editAlert: PriceAlert? = null, defaultSymbol: String = currentSymbol) {
        val db = DialogAddAlertBinding.inflate(layoutInflater)
        val initialSym = FormatUtils.normalizeSymbol(editAlert?.symbol ?: defaultSymbol)
        db.etAlertSymbol.setText(initialSym)

        val exchangeList = AlertExchange.values()
        db.spinnerAlertExchange.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            exchangeList.map { it.label }
        )
        var selectedExchange = editAlert?.exchange ?: AlertExchange.BINANCE
        db.spinnerAlertExchange.setSelection(selectedExchange.ordinal)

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
            val snap = repo.getExchangeTicker(selectedExchange, sym)
            db.tvDialogFeedSource.text = "${selectedExchange.shortLabel} 永续实时"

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
                db.tvDialogLivePrice.text = "正在拉取 ${selectedExchange.shortLabel} $sym 现价..."
                db.tvDialogLivePrice.setTextColor(Color.parseColor("#8A9BB5"))
                db.tvDialogLiveChg.text = ""

                if (allowRemoteFetch) {
                    fetchJob?.cancel()
                    fetchJob = lifecycleScope.launch {
                        delay(300L)
                        val ex = selectedExchange
                        val fetched = BinancePriceWsClient.fetchSingleExchangeSymbolRest(ex, sym)
                        if (fetched != null) {
                            repo.updateExchangeTickers(ex, mapOf(sym to fetched))
                            refreshPriceBanner(allowRemoteFetch = false)
                        } else {
                            db.tvDialogLivePrice.text = "${ex.shortLabel} 暂未查到 $sym（请检查币种名或节点）"
                            db.tvDialogLivePrice.setTextColor(Color.parseColor("#FCA5A5"))
                        }
                    }
                }
            }
        }

        fun applyPercent(pct: Double) {
            val sym = FormatUtils.normalizeSymbol(db.etAlertSymbol.text.toString())
            val cur = repo.getExchangeTicker(selectedExchange, sym)?.price
            if (cur == null) {
                Toast.makeText(this, "正在拉取 ${selectedExchange.shortLabel} $sym 实时价，请稍候 1 秒再试", Toast.LENGTH_SHORT).show()
                refreshPriceBanner(allowRemoteFetch = true)
                return
            }
            db.spinnerAlertCond.setSelection(if (pct >= 0) 0 else 1)
            db.tvDialogTargetLabel.text = "目标点位 (USDT)"
            val target = cur * (1.0 + pct / 100.0)
            db.etAlertTarget.setText(FormatUtils.formatPrice(target).replace(",", ""))
        }

        db.spinnerAlertExchange.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val chosen = exchangeList[pos]
                if (chosen != selectedExchange) {
                    selectedExchange = chosen
                    refreshPriceBanner(allowRemoteFetch = true)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        refreshPriceBanner(allowRemoteFetch = true)
        db.etAlertSymbol.doAfterTextChanged { refreshPriceBanner(allowRemoteFetch = true) }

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
            repo.exchangeTickers.collect { refreshPriceBanner(allowRemoteFetch = false) }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (editAlert != null) "编辑价格点位预警" else "新建价格点位预警")
            .setView(db.root)
            .setPositiveButton(if (editAlert != null) "保存修改并继续监听" else "保存并启动监听") { _, _ ->
                val sym = FormatUtils.normalizeSymbol(db.etAlertSymbol.text.toString())
                val target = db.etAlertTarget.text.toString().trim().toDoubleOrNull()
                if (target == null || target <= 0.0) {
                    Toast.makeText(this, "请输入有效的目标点位数值", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val cond = condList[db.spinnerAlertCond.selectedItemPosition]
                val repeat = repeatList[db.spinnerRepeatMode.selectedItemPosition]
                val note = db.etAlertNote.text.toString().trim()
                val ex = exchangeList[db.spinnerAlertExchange.selectedItemPosition]

                if (editAlert != null) {
                    repo.updateAlert(editAlert.id) {
                        it.copy(
                            symbol = sym,
                            condition = cond,
                            targetValue = target,
                            note = note,
                            enabled = true,
                            triggered = false,
                            repeatMode = repeat,
                            exchange = ex
                        )
                    }
                    Toast.makeText(this, "已更新 [${ex.shortLabel}] $sym 盯盘预警", Toast.LENGTH_SHORT).show()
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
                            repeatMode = repeat,
                            exchange = ex
                        )
                    )
                    Toast.makeText(this, "已添加 [${ex.shortLabel}] $sym 盯盘预警", Toast.LENGTH_SHORT).show()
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

        binding.btnTraderModeOnly.setOnClickListener { setTraderAlertMode(TraderNotifyMode.NOTIFY_ONLY) }
        binding.btnTraderModeOnce.setOnClickListener { setTraderAlertMode(TraderNotifyMode.VIBRATE_ONCE) }
        binding.btnTraderMode2Min.setOnClickListener { setTraderAlertMode(TraderNotifyMode.VIBRATE_2MIN) }
        binding.btnTraderMode5Min.setOnClickListener { setTraderAlertMode(TraderNotifyMode.REPEAT_5MIN) }

        binding.btnErrModeVib.setOnClickListener { setErrorAlertMode(ErrorNotifyMode.NOTIFY_AND_VIBRATE) }
        binding.btnErrModeOnly.setOnClickListener { setErrorAlertMode(ErrorNotifyMode.NOTIFY_ONLY) }
    }

    private fun setCoinAlertMode(mode: CoinNotifyMode) {
        repo.updateSettings { it.copy(coinAlertMode = mode) }
        Toast.makeText(this, "币子盯盘已切为：${mode.label}", Toast.LENGTH_SHORT).show()
    }

    private fun setTraderAlertMode(mode: TraderNotifyMode) {
        repo.updateSettings { it.copy(traderAlertMode = mode) }
        if (mode != TraderNotifyMode.REPEAT_5MIN) {
            AlertNotifier.cancelTraderRepeatReminders()
        }
        Toast.makeText(this, "博主开单提醒已切为：${mode.label}", Toast.LENGTH_SHORT).show()
    }

    private fun setErrorAlertMode(mode: ErrorNotifyMode) {
        repo.updateSettings { it.copy(errorAlertMode = mode) }
        Toast.makeText(this, "跟单报错提醒已切为：${mode.label}", Toast.LENGTH_SHORT).show()
    }

    private fun renderAllAlertModeUi(
        coinMode: CoinNotifyMode,
        traderMode: TraderNotifyMode,
        errorMode: ErrorNotifyMode
    ) {
        fun style(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
            btn.setTextColor(Color.parseColor(if (active) "#F0B90B" else "#8A9BB5"))
        }

        style(binding.btnCoinModeOnly, coinMode == CoinNotifyMode.NOTIFY_ONLY)
        style(binding.btnCoinModeOnce, coinMode == CoinNotifyMode.VIBRATE_ONCE)
        style(binding.btnCoinMode2Min, coinMode == CoinNotifyMode.VIBRATE_2MIN)
        style(binding.btnMsgCoinOnly, coinMode == CoinNotifyMode.NOTIFY_ONLY)
        style(binding.btnMsgCoinOnce, coinMode == CoinNotifyMode.VIBRATE_ONCE)
        style(binding.btnMsgCoin2Min, coinMode == CoinNotifyMode.VIBRATE_2MIN)

        style(binding.btnTraderModeOnly, traderMode == TraderNotifyMode.NOTIFY_ONLY)
        style(binding.btnTraderModeOnce, traderMode == TraderNotifyMode.VIBRATE_ONCE)
        style(binding.btnTraderMode2Min, traderMode == TraderNotifyMode.VIBRATE_2MIN)
        style(binding.btnTraderMode5Min, traderMode == TraderNotifyMode.REPEAT_5MIN)
        style(binding.btnMsgTraderOnly, traderMode == TraderNotifyMode.NOTIFY_ONLY)
        style(binding.btnMsgTraderOnce, traderMode == TraderNotifyMode.VIBRATE_ONCE)
        style(binding.btnMsgTrader2Min, traderMode == TraderNotifyMode.VIBRATE_2MIN)
        style(binding.btnMsgTrader5Min, traderMode == TraderNotifyMode.REPEAT_5MIN)

        style(binding.btnErrModeVib, errorMode == ErrorNotifyMode.NOTIFY_AND_VIBRATE)
        style(binding.btnErrModeOnly, errorMode == ErrorNotifyMode.NOTIFY_ONLY)
        style(binding.btnMsgErrVib, errorMode == ErrorNotifyMode.NOTIFY_AND_VIBRATE)
        style(binding.btnMsgErrOnly, errorMode == ErrorNotifyMode.NOTIFY_ONLY)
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
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val nameTv = TextView(this).apply {
                text = "${trader.name}  #${trader.id.takeLast(4)}"
                setTextColor(Color.parseColor("#E6EDF7"))
                textSize = 13.5f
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
                setOnCheckedChangeListener { _, checked -> repo.toggleTrader(trader.id, checked) }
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

            topRow.addView(infoCol)
            topRow.addView(sw)
            topRow.addView(delBtn)

            val actionRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
            }

            val pnlBtn = TextView(this).apply {
                text = "📊 盈亏情况"
                textSize = 11.5f
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_chip_active)
                setTextColor(Color.parseColor("#F0B90B"))
                setPadding((11 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener { showTraderPnlDialog(trader) }
            }

            val homeBtn = TextView(this).apply {
                text = "🔗 币安主页↗"
                textSize = 11.5f
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(Color.parseColor("#93C5FD"))
                setPadding((11 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (8 * dp).toInt() }
                setOnClickListener { openTraderHomepage(trader) }
            }

            actionRow.addView(pnlBtn)
            actionRow.addView(homeBtn)

            card.addView(topRow)
            card.addView(actionRow)
            container.addView(card)
        }
    }

    private fun openTraderHomepage(trader: TraderConfig) {
        val intent = Intent(this, BinanceLoginActivity::class.java).apply {
            putExtra(BinanceLoginActivity.EXTRA_PORTFOLIO_ID, trader.id)
            putExtra(BinanceLoginActivity.EXTRA_TRADER_NAME, trader.name)
        }
        startActivity(intent)
    }

    private fun showTraderPnlDialog(trader: TraderConfig) {
        val intent = Intent(this, TraderPnlActivity::class.java).apply {
            putExtra(TraderPnlActivity.EXTRA_PORTFOLIO_ID, trader.id)
            putExtra(TraderPnlActivity.EXTRA_TRADER_NAME, trader.name)
        }
        startActivity(intent)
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
            onMarkRead = { msgId ->
                repo.markMessageRead(msgId)
                AlertNotifier.cancelTraderRepeatReminders(msgId)
            }
        )
        binding.rvMessages.layoutManager = LinearLayoutManager(this)
        binding.rvMessages.adapter = messageAdapter

        binding.btnMsgCoinOnly.setOnClickListener { setCoinAlertMode(CoinNotifyMode.NOTIFY_ONLY) }
        binding.btnMsgCoinOnce.setOnClickListener { setCoinAlertMode(CoinNotifyMode.VIBRATE_ONCE) }
        binding.btnMsgCoin2Min.setOnClickListener { setCoinAlertMode(CoinNotifyMode.VIBRATE_2MIN) }

        binding.btnMsgTraderOnly.setOnClickListener { setTraderAlertMode(TraderNotifyMode.NOTIFY_ONLY) }
        binding.btnMsgTraderOnce.setOnClickListener { setTraderAlertMode(TraderNotifyMode.VIBRATE_ONCE) }
        binding.btnMsgTrader2Min.setOnClickListener { setTraderAlertMode(TraderNotifyMode.VIBRATE_2MIN) }
        binding.btnMsgTrader5Min.setOnClickListener { setTraderAlertMode(TraderNotifyMode.REPEAT_5MIN) }

        binding.btnMsgErrVib.setOnClickListener { setErrorAlertMode(ErrorNotifyMode.NOTIFY_AND_VIBRATE) }
        binding.btnMsgErrOnly.setOnClickListener { setErrorAlertMode(ErrorNotifyMode.NOTIFY_ONLY) }

        binding.switchVolKeyStop.setOnCheckedChangeListener { _, checked ->
            repo.updateSettings { it.copy(volumeKeyStopsVibration = checked) }
        }
        binding.switchSound.setOnCheckedChangeListener { _, checked ->
            repo.updateSettings { it.copy(soundEnabled = checked) }
        }

        binding.btnTestCoinAlert.setOnClickListener {
            val cur = repo.getPrice(currentSymbol)
            val priceTxt = if (cur != null) "${FormatUtils.formatPrice(cur)} USDT" else "等待实时行情"
            val mode = repo.settings.value.coinAlertMode
            AlertNotifier.dispatchAlert(
                context = this,
                type = "price",
                symbol = currentSymbol,
                title = "🎯 币子盯盘测试 · $currentSymbol",
                body = "当前现价：$priceTxt\n当前模式：${mode.label}（均匀震动 3 次节奏，按任意音量键可停震）",
                cgMode = "tv",
                saveToMessageCenter = true
            )
        }

        binding.btnTestTraderAlert.setOnClickListener {
            val mode = repo.settings.value.traderAlertMode
            AlertNotifier.dispatchAlert(
                context = this,
                type = "trader",
                symbol = currentSymbol,
                title = "🦅 博主盯盘测试 · 熬鹰资本 【开多】$currentSymbol",
                body = "当前模式：${mode.label}（连震两次 × 3 组节奏，按任意音量键可停震）",
                cgMode = "tv",
                saveToMessageCenter = true
            )
        }

        binding.btnStopVib.setOnClickListener {
            VibrationHelper.cancel(this)
            AlertNotifier.cancelTraderRepeatReminders()
            Toast.makeText(this, "已停止震动与复提醒", Toast.LENGTH_SHORT).show()
        }

        binding.btnToggleMsgSettings.setOnClickListener {
            val openSettings = binding.msgSettingsPanel.visibility != View.VISIBLE
            binding.msgSettingsPanel.visibility = if (openSettings) View.VISIBLE else View.GONE
            binding.msgListPanel.visibility = if (openSettings) View.GONE else View.VISIBLE
            binding.btnToggleMsgSettings.text = if (openSettings) "← 消息" else "⚙️ 设置"
            binding.btnToggleMsgSettings.setBackgroundResource(
                if (openSettings) R.drawable.bg_chip_active else R.drawable.bg_chip
            )
        }

        binding.btnBatteryOpt.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }

        binding.btnMarkRead.setOnClickListener {
            repo.markAllMessagesRead()
            AlertNotifier.clearAlertNotifications(this)
            Toast.makeText(this, "已一键全部已读并停止震动", Toast.LENGTH_SHORT).show()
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
        val filtered = when (currentMsgFilter) {
            "all" -> all
            "price" -> all.filter {
                it.type == "price" || it.type == "alt_radar" ||
                    it.type == "alt_ignition" || it.type == "alt_steady" ||
                    it.type == "alt_green" || it.type == "alt_accum" ||
                    it.type == "alt_pullback" || it.type == "alt_surge"
            }
            else -> all.filter { it.type == currentMsgFilter }
        }
        messageAdapter.submit(filtered)
        binding.tvMessagesEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        val brand = "${Build.BRAND} ${Build.MANUFACTURER}".lowercase(Locale.US)
        val guide = when {
            brand.contains("vivo") || brand.contains("iqoo") ->
                "检测到 vivo / iQOO 手机，熄屏稳定盯盘请完成以下 3 步（干洗狗庄 + 梯子软件都要设）：\n\n" +
                    "1. 设置 → 电池 → 后台耗电管理 → 设为「允许后台高耗电」\n" +
                    "2. 设置 → 应用与权限 → 权限管理 → 自启动 → 开启\n" +
                    "3. 多任务后台将「干洗狗庄」与「梯子软件」卡片加锁"
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "检测到 小米 / Redmi 手机，熄屏稳定盯盘请完成以下 3 步（干洗狗庄 + 梯子软件都要设）：\n\n" +
                    "1. 应用信息 → 省电策略 → 改为「无限制」\n" +
                    "2. 应用信息 → 自启动 → 开启\n" +
                    "3. 多任务后台长按卡片 → 点击锁定"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") ->
                "检测到 OPPO / 一加 / 真我手机，熄屏稳定盯盘请完成以下 3 步（干洗狗庄 + 梯子软件都要设）：\n\n" +
                    "1. 应用信息 → 耗电管理 → 允许完全后台行为 + 允许后台运行\n" +
                    "2. 应用信息 → 自启动 → 开启\n" +
                    "3. 多任务后台锁定卡片"
            brand.contains("huawei") || brand.contains("honor") ->
                "检测到 华为 / 荣耀手机，熄屏稳定盯盘请完成以下 2 步（干洗狗庄 + 梯子软件都要设）：\n\n" +
                    "1. 设置 → 应用 → 应用启动管理 → 关闭自动管理，全开「自启动 / 关联启动 / 后台活动」\n" +
                    "2. 多任务后台下拉锁定卡片"
            else ->
                "熄屏稳定盯盘请将「干洗狗庄」和「梯子软件」均加入系统电池无限制白名单并开启自启动。"
        }

        AlertDialog.Builder(this)
            .setTitle("🛡️ 熄屏防杀后台设置指引")
            .setMessage(guide)
            .setPositiveButton("去开电池白名单") { _, _ ->
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                if (pm.isIgnoringBatteryOptimizations(packageName)) {
                    Toast.makeText(this, "已在系统电池白名单，请继续在应用详情里开启后台高耗电与自启动", Toast.LENGTH_LONG).show()
                } else {
                    runCatching {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    }.onFailure {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
            .setNeutralButton("打开应用详情页") { _, _ ->
                runCatching {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            }
            .setNegativeButton("知道了", null)
            .show()
    }

    private fun setupLicenseGate() {
        val deviceId = LicenseManager.getDeviceId(this)
        binding.tvGateDeviceId.text = deviceId
        binding.tvMsgLicenseDevice.text = "设备码：$deviceId"

        val copyDeviceAction = View.OnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("干洗狗庄设备码", deviceId))
            Toast.makeText(this, "已复制设备码：$deviceId", Toast.LENGTH_SHORT).show()
        }
        binding.btnGateCopyDevice.setOnClickListener(copyDeviceAction)
        binding.btnMsgCopyDevice.setOnClickListener(copyDeviceAction)

        binding.btnGateActivate.setOnClickListener {
            var codeText = binding.etGateLicenseCode.text.toString().trim()
            if (codeText.isEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().trim()
                if (clip.isEmpty()) {
                    binding.tvGateError.text = "请先复制管理员发给你的激活码，再点此按钮"
                    binding.tvGateError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                binding.etGateLicenseCode.setText(clip)
                codeText = clip
            }

            binding.tvGateError.visibility = View.GONE
            binding.btnGateActivate.isEnabled = false
            binding.btnGateActivate.text = "正在联网验签激活..."
            lifecycleScope.launch {
                val res = LicenseManager.activate(this@MainActivity, codeText)
                binding.btnGateActivate.isEnabled = true
                binding.btnGateActivate.text = "⚡ 粘贴并立即激活"
                if (res.ok) {
                    binding.etGateLicenseCode.setText("")
                    Toast.makeText(this@MainActivity, "✅ ${res.message}", Toast.LENGTH_LONG).show()
                } else {
                    binding.tvGateError.text = res.message
                    binding.tvGateError.visibility = View.VISIBLE
                }
            }
        }

        binding.btnGateRetryOnline.setOnClickListener {
            binding.tvGateError.visibility = View.GONE
            lifecycleScope.launch {
                LicenseManager.verifyOnline(this@MainActivity, isBackgroundRecheck = false)
            }
        }

        binding.btnMsgRenewLicense.setOnClickListener {
            showRenewLicenseDialog()
        }
    }

    private fun showRenewLicenseDialog() {
        val input = EditText(this).apply {
            hint = "粘贴管理员发的新激活码（GX1...）"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A9BB5"))
            setPadding(36, 28, 36, 28)
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (LicenseManager.extractLicenseCode(clip) != null) {
            input.setText(clip.trim())
        }
        AlertDialog.Builder(this)
            .setTitle("续费 / 更换激活码")
            .setView(input)
            .setPositiveButton("立即激活") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    Toast.makeText(this, "请输入激活码", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val res = LicenseManager.activate(this@MainActivity, raw)
                    Toast.makeText(
                        this@MainActivity,
                        if (res.ok) "✅ ${res.message}" else res.message,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderLicenseState(st: LicenseManager.LicenseState) {
        when (st) {
            is LicenseManager.LicenseState.Checking -> {
                binding.licenseGateOverlay.visibility = View.VISIBLE
                binding.pbLicenseChecking.visibility = View.VISIBLE
                binding.licenseInputPanel.visibility = View.GONE
                binding.tvLicenseGateTitle.text = "正在联网校验授权"
                binding.tvLicenseGateDesc.text = "正在同步权威时间并核验本机授权状态，请稍候..."
                binding.tvLicenseGateDesc.setTextColor(Color.parseColor("#8A9BB5"))
            }
            is LicenseManager.LicenseState.Unactivated -> {
                binding.licenseGateOverlay.visibility = View.VISIBLE
                binding.pbLicenseChecking.visibility = View.GONE
                binding.licenseInputPanel.visibility = View.VISIBLE
                binding.tvGateDeviceId.text = st.deviceId
                binding.tvLicenseGateTitle.text = "首次使用 · 请激活授权"
                binding.tvLicenseGateDesc.text = "请复制下方本机设备码发给管理员，拿到激活码后粘贴即可立即解锁"
                binding.tvLicenseGateDesc.setTextColor(Color.parseColor("#8A9BB5"))
                MonitorForegroundService.stop(this)
            }
            is LicenseManager.LicenseState.NetworkError -> {
                binding.licenseGateOverlay.visibility = View.VISIBLE
                binding.pbLicenseChecking.visibility = View.GONE
                binding.licenseInputPanel.visibility = View.VISIBLE
                binding.tvGateDeviceId.text = st.deviceId
                binding.tvLicenseGateTitle.text = "无法联网校时"
                binding.tvLicenseGateDesc.text = st.reason
                binding.tvLicenseGateDesc.setTextColor(Color.parseColor("#F59E0B"))
            }
            is LicenseManager.LicenseState.Expired -> {
                binding.licenseGateOverlay.visibility = View.VISIBLE
                binding.pbLicenseChecking.visibility = View.GONE
                binding.licenseInputPanel.visibility = View.VISIBLE
                binding.tvGateDeviceId.text = st.deviceId
                binding.tvLicenseGateTitle.text = "使用期限已到期"
                binding.tvLicenseGateDesc.text =
                    "本机授权已于 ${LicenseManager.formatDateTime(st.expireAtSec)} 到期，请联系管理员续费。\n您的自选币、点位与博主数据已完整保留，输入新激活码立即恢复。"
                binding.tvLicenseGateDesc.setTextColor(Color.parseColor("#F6465D"))
                MonitorForegroundService.stop(this)
            }
            is LicenseManager.LicenseState.Tampered -> {
                binding.licenseGateOverlay.visibility = View.VISIBLE
                binding.pbLicenseChecking.visibility = View.GONE
                binding.licenseInputPanel.visibility = View.GONE
                binding.tvLicenseGateTitle.text = "安全校验未通过"
                binding.tvLicenseGateDesc.text = st.reason
                binding.tvLicenseGateDesc.setTextColor(Color.parseColor("#F6465D"))
                MonitorForegroundService.stop(this)
            }
            is LicenseManager.LicenseState.Valid -> {
                binding.licenseGateOverlay.visibility = View.GONE
                binding.tvMsgLicenseDevice.text = "设备码：${st.deviceId}"
                if (st.isPermanent) {
                    binding.tvMsgLicenseStatus.text = "🛡️ 干洗狗庄 · 永久授权"
                    binding.tvMsgLicenseStatus.setTextColor(Color.parseColor("#F0B90B"))
                } else {
                    val days = st.remainingDays()
                    val hours = st.remainingHours()
                    val remTxt = if (hours < 24L) "剩余 ${hours.coerceAtLeast(1)} 小时" else "剩余 $days 天"
                    binding.tvMsgLicenseStatus.text = "🛡️ 授权有效 · $remTxt（至 ${LicenseManager.formatDateTime(st.expireAtSec)}）"
                    binding.tvMsgLicenseStatus.setTextColor(
                        Color.parseColor(if (days <= 3L) "#F59E0B" else "#0ECB81")
                    )
                    if (days <= 3L && !expiringToastShown) {
                        expiringToastShown = true
                        Toast.makeText(
                            this,
                            "⚠️ 授权仅剩 ${if (hours < 24L) "${hours.coerceAtLeast(1)}小时" else "${days}天"}，请及时续费",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                if (!unlockedBootDone) {
                    unlockedBootDone = true
                    if (repo.settings.value.monitoringEnabled) {
                        MonitorForegroundService.start(this)
                    }
                    handleIncomingIntent(intent)
                    loadCoinGlassPage(currentSymbol, currentCgMode)
                }
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.licenseGateOverlay.visibility == View.VISIBLE) {
                    moveTaskToBack(true)
                    return
                }
                when {
                    activeTabId == R.id.nav_chart && binding.coinGlassWebView.canGoBack() -> {
                        binding.coinGlassWebView.goBack()
                    }
                    activeTabId == R.id.nav_laoda && binding.sanheWebView.canGoBack() -> {
                        binding.sanheWebView.goBack()
                    }
                    else -> moveTaskToBack(true)
                }
            }
        })
    }

    private fun observeStateFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LicenseManager.state.collect { st ->
                        renderLicenseState(st)
                    }
                }

                launch {
                    while (true) {
                        delay(24L * 60L * 60_000L)
                        if (LicenseManager.isCurrentlyValid()) {
                            LicenseManager.verifyOnline(this@MainActivity, isBackgroundRecheck = true)
                        }
                    }
                }

                launch {
                    var tick = 0
                    while (true) {
                        if (activeTabId == R.id.nav_chart && currentCgMode == "tv") {
                            if (tick % 30 == 0 || currentFundingInfo?.symbol != currentSymbol) {
                                refreshFundingRateForCurrentSymbol()
                            } else {
                                renderFundingRateBadge()
                            }
                        }
                        tick++
                        delay(1000L)
                    }
                }

                launch {
                    VibrationHelper.state.collect { vs ->
                        if (vs.active) {
                            val secTxt = if (vs.remainingSec > 0) "（剩余 ${vs.remainingSec}s）" else ""
                            binding.tvVibStopBanner.text = "📳 ${vs.label}$secTxt · 点此或按音量键立即停止"
                            binding.vibStopBanner.visibility = View.VISIBLE
                        } else {
                            binding.vibStopBanner.visibility = View.GONE
                        }
                    }
                }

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

                        binding.switchVolKeyStop.setOnCheckedChangeListener(null)
                        binding.switchVolKeyStop.isChecked = s.volumeKeyStopsVibration
                        binding.switchVolKeyStop.setOnCheckedChangeListener { _, checked ->
                            repo.updateSettings { it.copy(volumeKeyStopsVibration = checked) }
                        }

                        binding.switchSound.setOnCheckedChangeListener(null)
                        binding.switchSound.isChecked = s.soundEnabled
                        binding.switchSound.setOnCheckedChangeListener { _, checked ->
                            repo.updateSettings { it.copy(soundEnabled = checked) }
                        }

                        renderPollIntervalUi(s.pollIntervalSec)
                        renderAllAlertModeUi(s.coinAlertMode, s.traderAlertMode, s.errorAlertMode)
                    }
                }

                launch {
                    repo.quickCoins.collect {
                        renderCoinChips()
                    }
                }

                launch {
                    repo.alerts.collect { list ->
                        alertAdapter.submit(list, repo.exchangeTickers.value)
                        binding.tvAlertsEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                        updateChartHeaderOverlay()
                    }
                }

                launch {
                    repo.tickers.collect {
                        refreshCoinChipPrices()
                        updateChartHeaderOverlay()
                    }
                }

                launch {
                    repo.exchangeTickers.collect { exMap ->
                        alertAdapter.submit(repo.alerts.value, exMap)
                    }
                }

                launch {
                    repo.altSignals.collect {
                        renderAltRadarLists()
                    }
                }

                launch {
                    repo.altReviews.collect {
                        if (currentRadarFilter == "review") renderAltRadarLists()
                    }
                }

                launch {
                    repo.altShadowReviews.collect {
                        if (currentRadarFilter == "review") renderAltRadarLists()
                    }
                }

                launch {
                    repo.shadowManualSyncIds.collect {
                        if (currentRadarFilter == "review" && com.aoying.monitor.BuildConfig.IS_ADMIN_BUILD) {
                            renderAltRadarLists()
                        }
                    }
                }

                launch {
                    repo.syncedReviewIds.collect {
                        if (com.aoying.monitor.BuildConfig.IS_ADMIN_BUILD) renderAltRadarLists()
                    }
                }

                launch {
                    repo.altRadarConfig.collect { cfg ->
                        syncingRadarSwitch = true
                        binding.switchAltRadarEnabled.isChecked = cfg.enabled
                        syncingRadarSwitch = false

                        syncStrategyDrawerUi(cfg, repo.altSurgeConfig.value)

                        if (!cfg.enabled) {
                            binding.tvRadarScanMeta.text = "已关闭自动检测 · 点右上开关一键恢复"
                        }
                    }
                }

                launch {
                    repo.altRadarStatus.collect { st ->
                        val btcSign = if (st.btc15mPct >= 0.0) "+" else ""
                        if (st.btcRedLight) {
                            binding.tvRadarBtcLight.text =
                                "🔴 BTC 急跌红灯 (${btcSign}${String.format(Locale.US, "%.2f", st.btc15mPct)}%) · 已暂停普通主升"
                            binding.tvRadarBtcLight.setTextColor(Color.parseColor("#F6465D"))
                        } else {
                            binding.tvRadarBtcLight.text =
                                "🟢 大盘正常 · BTC 15m ${btcSign}${String.format(Locale.US, "%.2f", st.btc15mPct)}%"
                            binding.tvRadarBtcLight.setTextColor(Color.parseColor("#0ECB81"))
                        }
                        val cfg = repo.altRadarConfig.value
                        syncStrategyDrawerUi(cfg, repo.altSurgeConfig.value)
                        val timeTxt = if (st.lastScanAt > 0L) "更新 ${FormatUtils.formatTimeShort(st.lastScanAt)}" else "等待首次扫描"
                        val srcPrefix = if (st.sourceLabel.isNotBlank()) "${st.sourceLabel} · " else ""
                        binding.tvRadarScanMeta.text = when {
                            !cfg.enabled -> "已关闭自动检测 · 点右上开关一键恢复"
                            st.scanning -> "正在双所深度扫描（K线 + 深度 + OI）..."
                            st.errorMsg.isNotBlank() -> "扫描异常：${st.errorMsg}"
                            else -> "${srcPrefix}筛${st.scannedCount}币 · ≥${cfg.alertScoreThreshold}分 · $timeTxt"
                        }
                    }
                }

                launch {
                    repo.altSurgeConfig.collect { cfg ->
                        syncingSurgeSwitch = true
                        binding.switchAltSurgeEnabled.isChecked = cfg.enabled
                        syncingSurgeSwitch = false

                        syncStrategyDrawerUi(repo.altRadarConfig.value, cfg)

                        binding.btnSurgeModeVibrate.setBackgroundResource(if (cfg.vibrateEnabled) R.drawable.bg_chip_active else R.drawable.bg_chip)
                        binding.btnSurgeModeVibrate.setTextColor(Color.parseColor(if (cfg.vibrateEnabled) "#F0B90B" else "#8A9BB5"))
                        binding.btnSurgeModeOnly.setBackgroundResource(if (!cfg.vibrateEnabled) R.drawable.bg_chip_active else R.drawable.bg_chip)
                        binding.btnSurgeModeOnly.setTextColor(Color.parseColor(if (!cfg.vibrateEnabled) "#F0B90B" else "#8A9BB5"))

                        val tStr = if (cfg.targetGainPct % 1.0 == 0.0) cfg.targetGainPct.toInt().toString() else String.format(Locale.US, "%.1f", cfg.targetGainPct)
                        val rStr = if (cfg.rapidGainPct % 1.0 == 0.0) cfg.rapidGainPct.toInt().toString() else String.format(Locale.US, "%.1f", cfg.rapidGainPct)
                        val ruleDesc = buildList {
                            if (cfg.enableRapidPump) add("⚡${cfg.rapidWindowMinutes}分≥+${rStr}%")
                            if (cfg.enable24hSurge) add("🔥24h≥+${tStr}%")
                        }.joinToString(" | ").ifBlank { "未启用子规则" }
                        if (cfg.enabled) {
                            binding.tvSurgeStatusTitle.text = "● 监控中 · $ruleDesc"
                            binding.tvSurgeStatusTitle.setTextColor(Color.parseColor("#0ECB81"))
                        } else {
                            binding.tvSurgeStatusTitle.text = "⏸ 已暂停 · $ruleDesc"
                            binding.tvSurgeStatusTitle.setTextColor(Color.parseColor("#8A9BB5"))
                        }
                    }
                }

                launch {
                    repo.altSurgeCoins.collect { list ->
                        altSurgeAdapter.submit(list)
                        binding.tvSurgeEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    }
                }

                launch {
                    repo.altSurgeStatus.collect { st ->
                        val cfg = repo.altSurgeConfig.value
                        val timeTxt = if (st.lastScanAt > 0L) "更新 ${FormatUtils.formatTimeShort(st.lastScanAt)}" else "等待首次扫描"
                        binding.tvSurgeScanMeta.text = when {
                            !cfg.enabled -> "已关闭自动检测 · 点右上开关一键恢复"
                            st.scanning -> "正在实时拉取 CoinGlass + 全网合约涨幅榜..."
                            st.errorMsg.isNotBlank() -> "扫描异常：${st.errorMsg}"
                            else -> "${st.sourceLabel} · 扫${st.scannedCount}币 / 达标${st.hitCount} · $timeTxt"
                        }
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
        binding.sanheWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val LEGEND_CHART_URL = "https://legend.coinglass.com/zh/chart"
        private const val SANHE_URL = "https://www.sanhe6.com/"
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }
}
