package com.aoying.monitor.model

enum class AlertCondition(val label: String, val shortLabel: String) {
    GTE("价格突破 ≥ 目标点位", "突破 ≥"),
    LTE("价格跌破 ≤ 目标点位", "跌破 ≤"),
    SPIKE("1分钟插针异动 ≥ (%)", "1m插针 ≥")
}

enum class RepeatMode(val label: String) {
    ONCE("单次触发"),
    COOLDOWN_5M("冷却5分钟重复")
}

enum class CoinNotifyMode(val label: String) {
    NOTIFY_ONLY("仅通知"),
    VIBRATE_ONCE("单次震动(均3)"),
    VIBRATE_2MIN("连震2分钟")
}

enum class TraderNotifyMode(val label: String) {
    NOTIFY_ONLY("仅通知"),
    VIBRATE_ONCE("单次震动"),
    VIBRATE_2MIN("连震2分钟"),
    REPEAT_5MIN("每5分复提醒")
}

enum class ErrorNotifyMode(val label: String) {
    NOTIFY_AND_VIBRATE("通知+震动"),
    NOTIFY_ONLY("仅通知")
}

enum class NotifyMode(val label: String, val shortLabel: String) {
    NOTIFY_AND_VIBRATE("通知消息并震动", "通知+震动"),
    NOTIFY_ONLY("仅通知消息", "仅通知")
}

enum class VibrationMode(val label: String) {
    SHORT_3("短促提醒 3 次"),
    PULSE_5("强脉冲连震 5 次"),
    ALARM_LONG("闹钟级持续震动")
}

enum class AlertExchange(
    val label: String,
    val shortLabel: String,
    val legendKey: String,
    val colorHex: String
) {
    BINANCE("币安 (Binance)", "币安", "Binance", "#F0B90B"),
    OKX("欧易 (OKX)", "欧易", "OKX", "#38BDF8"),
    GATE("Gate (芝麻)", "Gate", "Gate", "#34D399"),
    BYBIT("Bybit", "Bybit", "Bybit", "#FB923C"),
    BITGET("Bitget", "Bitget", "Bitget", "#2DD4BF")
}

data class PriceAlert(
    val id: Long = System.currentTimeMillis(),
    val symbol: String,
    val condition: AlertCondition,
    val targetValue: Double,
    val note: String = "",
    val enabled: Boolean = true,
    val triggered: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.ONCE,
    val lastTriggeredAt: Long = 0L,
    val exchange: AlertExchange = AlertExchange.BINANCE
)

data class TraderConfig(
    val id: String,
    val name: String,
    val enabled: Boolean = true
)

data class TraderSyncState(
    val initialized: Boolean = false,
    val highWaterMarkMs: Long = 0L,
    val seenKeys: List<String> = emptyList(),
    val lastPollAt: Long = 0L,
    val lastError: String = ""
)

data class TraderPosition(
    val portfolioId: String,
    val traderName: String,
    val symbol: String,
    val positionSide: String,
    val positionAmount: Double,
    val entryPrice: Double,
    val leverage: Int,
    val unrealizedProfit: Double
)

data class TraderOrderItem(
    val portfolioId: String,
    val traderName: String,
    val symbol: String,
    val baseAsset: String,
    val badge: String,
    val actionKey: String,
    val detail: String,
    val isClose: Boolean,
    val avgPrice: Double,
    val executedQty: Double,
    val notionalUsdt: Double,
    val totalPnl: Double,
    val orderTime: Long,
    val fillCount: Int = 1,
    val isMerged: Boolean = false
)

data class TraderPnlOrderRecord(
    val key: String,
    val portfolioId: String,
    val traderName: String,
    val symbol: String,
    val baseAsset: String,
    val direction: String, // "LONG" | "SHORT"
    val isClose: Boolean,
    val badge: String,
    val avgPrice: Double,
    val executedQty: Double,
    val notionalUsdt: Double,
    val realizedPnl: Double,
    val orderTime: Long
)

enum class PnlCycleStatus(val label: String) {
    OPEN_ONLY("持仓中"),
    PARTIAL_CLOSED("部分平仓"),
    FULLY_CLOSED("已完全平仓"),
    LEGACY_CLOSE("历史老仓平单")
}

data class TraderPnlCycle(
    val groupKey: String,
    val portfolioId: String,
    val symbol: String,
    val baseAsset: String,
    val direction: String, // "LONG" | "SHORT"
    val status: PnlCycleStatus,
    val openCount: Int,
    val openQty: Double,
    val avgOpenPrice: Double,
    val openNotional: Double,
    val closeCount: Int,
    val closeQty: Double,
    val avgClosePrice: Double,
    val remainingQty: Double,
    val realizedPnl: Double,
    val unrealizedPnl: Double,
    val livePrice: Double?,
    val firstOrderTime: Long,
    val lastOrderTime: Long,
    val orders: List<TraderPnlOrderRecord> = emptyList()
) {
    val totalPnl: Double get() = realizedPnl + unrealizedPnl
}

data class TickerSnapshot(
    val symbol: String,
    val price: Double,
    val openPrice24h: Double,
    val changePercent24h: Double,
    val updatedAt: Long
)

data class LocalMessage(
    val id: Long = System.currentTimeMillis(),
    val type: String, // "price" | "spike" | "trader" | "error"
    val symbol: String,
    val title: String,
    val body: String,
    val timestamp: Long = System.currentTimeMillis(),
    val unread: Boolean = true,
    val cgMode: String = "tv", // "tv" | "heatmap" | "traders"
    val vibrated: Boolean = true,
    val vibrateLabel: String = ""
)

data class AppSettings(
    val monitoringEnabled: Boolean = true,
    val traderMonitorEnabled: Boolean = true,
    val pollIntervalSec: Int = 15,
    val mergeWindowSec: Int = 0,
    val traderErrorAlertEnabled: Boolean = true,
    val traderErrorThreshold: Int = 3,
    val coinAlertMode: CoinNotifyMode = CoinNotifyMode.VIBRATE_ONCE,
    val traderAlertMode: TraderNotifyMode = TraderNotifyMode.VIBRATE_ONCE,
    val errorAlertMode: ErrorNotifyMode = ErrorNotifyMode.NOTIFY_AND_VIBRATE,
    val volumeKeyStopsVibration: Boolean = true,
    val coinNotifyMode: NotifyMode = NotifyMode.NOTIFY_AND_VIBRATE,
    val traderNotifyMode: NotifyMode = NotifyMode.NOTIFY_AND_VIBRATE,
    val vibrationMode: VibrationMode = VibrationMode.PULSE_5,
    val soundEnabled: Boolean = true
)

data class MonitorRuntimeStatus(
    val serviceRunning: Boolean = false,
    val wsConnected: Boolean = false,
    val priceFeedSource: String = "正在连接行情...",
    val lastWsTickAt: Long = 0L,
    val lastTraderPollAt: Long = 0L,
    val lastPolledTrader: String = "",
    val traderPollCount: Int = 0,
    val consecutiveTraderErrors: Int = 0,
    val traderError: String = "",
    val hasBinanceCookie: Boolean = false
)

enum class AltStrategyType(val label: String, val shortLabel: String) {
    IGNITION("🚀 主升点火", "点火"),
    STEADY_CLIMB("🚜 推土机慢牛", "推土机"),
    CONSECUTIVE_GREEN("🕯️ 连续阳线", "连阳"),
    SIDEWAYS_ACCUM("🤫 横盘吸筹", "吸筹"),
    RAPID_PUMP("⚡ 极速爆拉", "爆拉"),
    PULLBACK("🧲 回踩接多", "回踩")
}

enum class RadarDataSource(val label: String) {
    DUAL("双所融合 (Binance + Bybit)"),
    BINANCE_ONLY("仅 Binance"),
    BYBIT_ONLY("仅 Bybit")
}

data class AltRadarConfig(
    val enabled: Boolean = true,
    val dataSource: RadarDataSource = RadarDataSource.DUAL,
    val pollIntervalSec: Int = 30,
    val minVolume24hMillion: Double = 5.0,
    // 新一代 v2 分策略独立 24h 成交额门槛（M USDT，不影响旧 v1 对照引擎）
    val ignMinVol24hM: Double = 4.0,
    val steadyMinVol24hM: Double = 1.5,
    val greenMinVol24hM: Double = 1.5,
    val accumMinVol24hM: Double = 2.0,
    val alertScoreThreshold: Int = 75,
    val enableIgnition: Boolean = true,
    val enableSteadyClimb: Boolean = true,
    val enableConsecutiveGreen: Boolean = true,
    val enableSidewaysAccum: Boolean = true,
    val enablePullback: Boolean = false,
    val pushAlertEnabled: Boolean = true,
    val vibrateEnabled: Boolean = true,
    val ignitionVibrateEnabled: Boolean = true,
    val steadyClimbVibrateEnabled: Boolean = true,
    val consecutiveGreenVibrateEnabled: Boolean = true,
    val sidewaysAccumVibrateEnabled: Boolean = true,
    val pullbackVibrateEnabled: Boolean = true,
    val cooldownMinutes: Int = 30,
    val btcRedLightFilter: Boolean = true,
    val enableChopFilter: Boolean = true,
    val chopFilterLevel: Int = 1, // 0=宽松, 1=标准(推荐), 2=严格
    // 主升点火专属自定义参数
    val ignMin24hPct: Double = -20.0,
    val ignMax24hPct: Double = 25.0,
    val ignMin15mPct: Double = 0.8,
    val ignMinOi15mPct: Double = 2.0,
    val ignMinVolRatio: Double = 1.8,
    // 推土机慢牛专属自定义参数
    val steadyCandleCount: Int = 6,
    val steadyMinGreenCount: Int = 5,
    val steadyMinGainPct: Double = 2.5,
    val steadyMaxGainPct: Double = 18.0,
    val steadyMinR2: Double = 0.80,
    val steadyMaxSingleAmpPct: Double = 8.5,
    // 连续阳线专属自定义参数
    val greenMinCount: Int = 4,
    val greenMinGainPct: Double = 2.0,
    val greenMaxMinorReds: Int = 2,
    val greenMaxRedDropPct: Double = 0.6,
    val greenMaxPullbackRatioPct: Double = 25.0,
    // 横盘吸筹专属自定义参数
    val accumMax4hAmpPct: Double = 6.5,
    val accumMinOiPct: Double = 10.0
)

data class AltRadarSignal(
    val symbol: String,
    val exchange: String = "Binance",
    val strategy: AltStrategyType,
    val score: Int,
    val price: Double,
    val change24hPct: Double,
    val change15mPct: Double,
    val oiChangePct: Double,
    val volRatio: Double,
    val fundingRatePct: Double,
    val vsBtcPct: Double,
    val pullbackFromHighPct: Double = 0.0,
    val refStopLossPrice: Double = 0.0,
    val refTargetHighPrice: Double = 0.0,
    val supportPrice: Double = 0.0,
    val supportLabel: String = "",
    val resistancePrice: Double = 0.0,
    val resistanceLabel: String = "",
    val riskRewardRatio: Double = 0.0,
    val liquiditySummary: String = "",
    val liquidationSummary: String = "",
    val tags: List<String> = emptyList(),
    val tier: String = "A", // "S"=主力背书, "A"=观察
    val engineVersion: String = "v2_main",
    val updatedAt: Long = System.currentTimeMillis()
)

data class AltSignalReview(
    val id: Long = System.currentTimeMillis(),
    val symbol: String,
    val exchange: String = "Binance",
    val strategy: AltStrategyType,
    val score: Int,
    val entryPrice: Double,
    val maxHighPrice: Double,
    val lastPrice: Double,
    val change24hPct: Double = 0.0,
    val adviceText: String = "",
    val tagsSummary: String = "",
    val tier: String = "A",
    val engineVersion: String = "v2_main",
    val createdAt: Long = System.currentTimeMillis()
) {
    val maxGainPct: Double
        get() = if (entryPrice > 0.0) ((maxHighPrice - entryPrice) / entryPrice) * 100.0 else 0.0
    val lastGainPct: Double
        get() = if (entryPrice > 0.0) ((lastPrice - entryPrice) / entryPrice) * 100.0 else 0.0
}

data class AltRadarStatus(
    val sourceLabel: String = "",
    val btc15mPct: Double = 0.0,
    val btcRedLight: Boolean = false,
    val lastScanAt: Long = 0L,
    val scannedCount: Int = 0,
    val scanning: Boolean = false,
    val errorMsg: String = ""
)

data class AltSurgeConfig(
    val enabled: Boolean = true,
    val enable24hSurge: Boolean = true,
    val targetGainPct: Double = 100.0,
    val enableRapidPump: Boolean = true,
    val rapidWindowMinutes: Int = 5,
    val rapidGainPct: Double = 10.0,
    val rapidCooldownMinutes: Int = 15,
    val pollIntervalSec: Int = 15,
    val minVolume24hMillion: Double = 1.0,
    val cooldownMinutes: Int = 60,
    val stepRepeatPct: Double = 50.0,
    val excludeMajors: Boolean = true,
    val vibrateEnabled: Boolean = true
)

data class AltSurgeCoin(
    val symbol: String,
    val baseCoin: String,
    val exchange: String,
    val price: Double,
    val change24hPct: Double,
    val quoteVol24h: Double,
    val hitTarget: Boolean,
    val rapidGainPct: Double = 0.0,
    val hitRapidPump: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

data class AltSurgeStatus(
    val sourceLabel: String = "等待首次扫描...",
    val scannedCount: Int = 0,
    val hitCount: Int = 0,
    val lastScanAt: Long = 0L,
    val scanning: Boolean = false,
    val errorMsg: String = ""
)
