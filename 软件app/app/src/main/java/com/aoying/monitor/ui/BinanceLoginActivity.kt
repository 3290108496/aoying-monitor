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
        val firstId = repo.traders.value.firstOrNull()?.id ?: AppRepository.DEFAULT_TRADER.id
        val targetUrl = "https://www.binance.com/zh-CN/copy-trading/lead-details/$firstId"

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
}
