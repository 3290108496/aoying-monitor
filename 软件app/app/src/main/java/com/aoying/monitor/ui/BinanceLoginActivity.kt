package com.aoying.monitor.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.aoying.monitor.data.AppRepository
import com.aoying.monitor.databinding.ActivityBinanceLoginBinding
import com.aoying.monitor.service.MonitorForegroundService

class BinanceLoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBinanceLoginBinding
    private var popupWebView: WebView? = null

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
        configureWebView(webView, isPopup = false)
        webView.loadUrl(targetUrl)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val popup = popupWebView
                when {
                    popup != null && popup.canGoBack() -> popup.goBack()
                    popup != null -> closePopupWebView()
                    webView.canGoBack() -> webView.goBack()
                    else -> finish()
                }
            }
        })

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

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView, isPopup: Boolean) {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = MOBILE_CHROME_UA
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // Keep parent Binance page alive so Google/Apple OAuth window.opener.postMessage() succeeds!
                closePopupWebView()
                val child = WebView(this@BinanceLoginActivity).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                configureWebView(child, isPopup = true)
                popupWebView = child
                binding.webContainer.addView(child)

                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = child
                resultMsg?.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                if (isPopup || window === popupWebView) {
                    closePopupWebView()
                }
            }
        }
    }

    private fun closePopupWebView() {
        val popup = popupWebView ?: return
        popupWebView = null
        binding.webContainer.removeView(popup)
        runCatching {
            popup.stopLoading()
            popup.destroy()
        }
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        closePopupWebView()
        CookieManager.getInstance().flush()
        binding.binanceLoginWebView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PORTFOLIO_ID = "extra_portfolio_id"
        const val EXTRA_TRADER_NAME = "extra_trader_name"
        private const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }
}
