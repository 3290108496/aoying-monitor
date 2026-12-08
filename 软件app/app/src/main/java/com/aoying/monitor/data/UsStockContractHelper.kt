package com.aoying.monitor.data

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 美股 / 美股 ETF 永续合约识别器（双保险）：
 * 1. 内置全网常见美股 & 杠杆 ETF 永续合约白名单（覆盖 Binance / Bybit / Gate / Bitget / OKX，含 X 后缀代币化股票）
 * 2. 支持动态注册 Binance exchangeInfo 返回的 TradFi / Equity / Stock 标的，自动覆盖后续新上线美股合约
 */
object UsStockContractHelper {

    private val dynamicTradFiSymbols = ConcurrentHashMap.newKeySet<String>()

    fun registerTradFiSymbol(symbol: String) {
        val clean = symbol.trim().uppercase(Locale.US)
        if (clean.isNotBlank()) dynamicTradFiSymbols.add(clean)
    }

    fun isUsStockContract(symbolOrBase: String): Boolean {
        val raw = symbolOrBase.trim().uppercase(Locale.US)
        if (raw.isBlank()) return false
        if (dynamicTradFiSymbols.contains(raw)) return true

        val base = raw
            .removeSuffix("-USDT-SWAP")
            .removeSuffix("_USDT")
            .removeSuffix("USDT")
            .removeSuffix("USD")
            .removeSuffix("PERP")
            .trim()
        if (base.isBlank()) return false
        if (dynamicTradFiSymbols.contains("${base}USDT")) return true
        if (US_STOCK_BASES.contains(base)) return true

        // 兼容代币化美股后缀（如 NVDAX / TSLAX / AAPLX / COINX / MSTRX / SPYX / QQQX）
        if (base.length >= 3 && base.endsWith("X")) {
            val stripped = base.dropLast(1)
            if (US_STOCK_BASES.contains(stripped)) return true
        }
        return false
    }

    private val US_STOCK_BASES = setOf(
        // 科技七巨头 & 热门科技股
        "AAPL", "MSFT", "NVDA", "AMZN", "GOOG", "GOOGL", "META", "TSLA",
        "AMD", "INTC", "AVGO", "QCOM", "MU", "TSM", "ASML", "ARM", "SMCI", "TXN",
        "NFLX", "ORCL", "CRM", "ADBE", "IBM", "CSCO", "NOW", "PLTR", "SNOW", "PANW",
        "UBER", "ABNB", "SHOP", "SPOT", "SNAP", "RDDT", "RBLX", "DKNG", "PYPL", "SQ", "XYZ",
        // 加密概念美股
        "COIN", "MSTR", "HOOD", "CRCL", "MARA", "RIOT", "CLSK", "HUT", "BITF", "IREN", "BMNR", "SBET",
        // 美股大盘 & 行业 / 杠杆 ETF（含 SOXS / SOXL / TQQQ / SQQQ 等）
        "SPY", "QQQ", "IWM", "DIA", "VOO", "VTI",
        "TQQQ", "SQQQ", "SOXL", "SOXS", "UVXY", "VXX", "SPXL", "SPXS", "NVDL", "NVDX", "TSLL", "TSLQ", "CONL", "MSTU", "MSTX",
        // 中概美股
        "BABA", "PDD", "JD", "BIDU", "NIO", "XPEV", "LI", "BILI", "FUTU", "TIGR", "KWEB",
        // 金融 / 消费 / 医药 / 能源 / 工业 / Meme 美股
        "GME", "AMC", "JPM", "GS", "MS", "BAC", "WFC", "C", "V", "MA", "BRK",
        "WMT", "COST", "NKE", "SBUX", "MCD", "KO", "PEP", "DIS", "BA", "LMT", "CAT",
        "LLY", "UNH", "JNJ", "PFE", "MRNA", "NVO", "XOM", "CVX", "OXY"
    )
}
