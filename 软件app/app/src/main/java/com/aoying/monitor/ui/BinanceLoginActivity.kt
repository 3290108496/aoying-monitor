package com.aoying.monitor.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.databinding.ActivityBinanceLoginBinding
import com.aoying.monitor.service.MonitorForegroundService

class BinanceLoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBinanceLoginBinding

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBinanceLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val repo = AppRepository.getInstance(this)
        val extraPortfolioId = intent.getStringExtra(EXTRA_PORTFOLIO_ID)?.trim().orEmpty()
        val extraTraderName = intent.getStringExtra(EXTRA_TRADER_NAME)?.trim().orEmpty()
        val portfolioId = extraPortfolioId.ifEmpty {
            repo.traders.value.firstOrNull()?.id ?: AppRepository.DEFAULT_TRADER.id
        }
        val targetUrl = "https://www.binance.com/zh-CN/copy-trading/lead-details/$portfolioId"

        if (extraPortfolioId.isNotEmpty()) {
            val displayName = extraTraderName.ifEmpty { "博主 #${portfolioId.takeLast(4)}" }
            binding.tvBinanceLoginTitle.text = "🦅 $displayName · 币安主页"
            binding.btnDoneSync.text = "返回并同步"
        }

        val webView = binding.binanceLoginWebView
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        }
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.loadUrl(targetUrl)

        binding.btnDoneSync.setOnClickListener {
            CookieManager.getInstance().flush()
            val cookies = CookieManager.getInstance().getCookie("https://www.binance.com").orEmpty()
            val hasLogin = cookies.contains("cr00=")
            repo.updateRuntimeStatus { it.copy(hasBinanceCookie = hasLogin) }
            MonitorForegroundService.pollTradersNow(this)
            Toast.makeText(
                this,
                if (hasLogin) "已同步币安登录态，正在刷新数据" else "已同步页面 Cookie，正在刷新数据",
                Toast.LENGTH_SHORT
            ).show()
            finish()
        }
    }

    override fun onDestroy() {
        CookieManager.getInstance().flush()
        binding.binanceLoginWebView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PORTFOLIO_ID = "extra_portfolio_id"
        const val EXTRA_TRADER_NAME = "extra_trader_name"
    }
}
