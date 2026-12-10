package com.aoying.monitor.data

import android.content.Context
import android.content.SharedPreferences
import com.aoying.monitor.model.AlertExchange
import com.aoying.monitor.model.AltRadarConfig
import com.aoying.monitor.model.AltRadarSignal
import com.aoying.monitor.model.AltRadarStatus
import com.aoying.monitor.model.AltSignalReview
import com.aoying.monitor.model.AltStrategyType
import com.aoying.monitor.model.AltSurgeCoin
import com.aoying.monitor.model.AltSurgeConfig
import com.aoying.monitor.model.AltSurgeStatus
import com.aoying.monitor.model.AppSettings
import com.aoying.monitor.model.CoinNotifyMode
import com.aoying.monitor.model.ErrorNotifyMode
import com.aoying.monitor.model.LocalMessage
import com.aoying.monitor.model.MonitorRuntimeStatus
import com.aoying.monitor.model.NotifyMode
import com.aoying.monitor.model.PriceAlert
import com.aoying.monitor.model.RadarDataSource
import com.aoying.monitor.model.TickerSnapshot
import com.aoying.monitor.model.TraderConfig
import com.aoying.monitor.model.TraderNotifyMode
import com.aoying.monitor.model.TraderOrderItem
import com.aoying.monitor.model.TraderPnlOrderRecord
import com.aoying.monitor.model.TraderPosition
import com.aoying.monitor.model.TraderSyncState
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class AppRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _alerts = MutableStateFlow(loadAlerts())
    val alerts: StateFlow<List<PriceAlert>> = _alerts.asStateFlow()

    private val _traders = MutableStateFlow(loadTraders())
    val traders: StateFlow<List<TraderConfig>> = _traders.asStateFlow()

    private val _recentOrders = MutableStateFlow(loadRecentOrders())
    val recentOrders: StateFlow<List<TraderOrderItem>> = _recentOrders.asStateFlow()

    // Persistent PnL order ledger (never expires after 48h unless user clears/deletes)
    private val _pnlOrders = MutableStateFlow(loadPnlOrders())
    val pnlOrders: StateFlow<List<TraderPnlOrderRecord>> = _pnlOrders.asStateFlow()

    private val _deletedPnlGroups = MutableStateFlow(loadDeletedPnlGroups())
    val deletedPnlGroups: StateFlow<Set<String>> = _deletedPnlGroups.asStateFlow()

    private val traderClearTsMap: MutableMap<String, Long> = loadTraderClearTs().toMutableMap()
    private val pnlLock = Any()

    private val _positions = MutableStateFlow<List<TraderPosition>>(emptyList())
    val positions: StateFlow<List<TraderPosition>> = _positions.asStateFlow()

    private val _messages = MutableStateFlow(loadMessages())
    val messages: StateFlow<List<LocalMessage>> = _messages.asStateFlow()

    private val _tickers = MutableStateFlow<Map<String, TickerSnapshot>>(emptyMap())
    val tickers: StateFlow<Map<String, TickerSnapshot>> = _tickers.asStateFlow()

    // Key = "${exchange.name}:${symbol.uppercase()}"
    private val _exchangeTickers = MutableStateFlow<Map<String, TickerSnapshot>>(emptyMap())
    val exchangeTickers: StateFlow<Map<String, TickerSnapshot>> = _exchangeTickers.asStateFlow()

    private val msgLock = Any()

    private val _quickCoins = MutableStateFlow(loadQuickCoins())
    val quickCoins: StateFlow<List<String>> = _quickCoins.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(MonitorRuntimeStatus())
    val runtimeStatus: StateFlow<MonitorRuntimeStatus> = _runtimeStatus.asStateFlow()

    // Altcoin Long Radar state
    private val _altRadarConfig = MutableStateFlow(loadAltRadarConfig())
    val altRadarConfig: StateFlow<AltRadarConfig> = _altRadarConfig.asStateFlow()

    private val _altSignals = MutableStateFlow<List<AltRadarSignal>>(emptyList())
    val altSignals: StateFlow<List<AltRadarSignal>> = _altSignals.asStateFlow()

    private val _altReviews = MutableStateFlow(loadAltReviews(KEY_ALT_REVIEWS, "v2_main"))
    val altReviews: StateFlow<List<AltSignalReview>> = _altReviews.asStateFlow()

    // 上一代 v1 影子对照引擎复盘记录（静默写入，不发通知/不出卡片，默认不自动传电脑）
    private val _altShadowReviews = MutableStateFlow(loadAltReviews(KEY_ALT_SHADOW_REVIEWS, "v1_shadow"))
    val altShadowReviews: StateFlow<List<AltSignalReview>> = _altShadowReviews.asStateFlow()

    // 原胜率复盘手动一键传输队列（用户点击「📡 一键传输」后入队，PC 拉取 ACK 后自动移出）
    private val _shadowManualSyncIds = MutableStateFlow(loadIdSet(KEY_SHADOW_MANUAL_SYNC_IDS))
    val shadowManualSyncIds: StateFlow<Set<Long>> = _shadowManualSyncIds.asStateFlow()

    // 管理员版：已由电脑 web-radar 确认接收(ACK)的复盘卡片 ID 集合
    private val _syncedReviewIds = MutableStateFlow(loadSyncedReviewIds())
    val syncedReviewIds: StateFlow<Set<Long>> = _syncedReviewIds.asStateFlow()

    private val _altRadarStatus = MutableStateFlow(AltRadarStatus())
    val altRadarStatus: StateFlow<AltRadarStatus> = _altRadarStatus.asStateFlow()

    // Altcoin Surge Anomaly state (CoinGlass / 5-Exchange Futures Gainers)
    private val _altSurgeConfig = MutableStateFlow(loadAltSurgeConfig())
    val altSurgeConfig: StateFlow<AltSurgeConfig> = _altSurgeConfig.asStateFlow()

    private val _altSurgeCoins = MutableStateFlow<List<AltSurgeCoin>>(emptyList())
    val altSurgeCoins: StateFlow<List<AltSurgeCoin>> = _altSurgeCoins.asStateFlow()

    private val _altSurgeStatus = MutableStateFlow(AltSurgeStatus())
    val altSurgeStatus: StateFlow<AltSurgeStatus> = _altSurgeStatus.asStateFlow()

    private val reviewLock = Any()

    private val syncStateMap: MutableMap<String, TraderSyncState> = loadSyncStates().toMutableMap()

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit().putString(KEY_SETTINGS, gson.toJson(next)).apply()
    }

    fun addAlert(alert: PriceAlert) {
        val next = listOf(alert) + _alerts.value
        _alerts.value = next
        saveAlerts(next)
    }

    fun updateAlert(alertId: Long, transform: (PriceAlert) -> PriceAlert) {
        val next = _alerts.value.map { if (it.id == alertId) transform(it) else it }
        _alerts.value = next
        saveAlerts(next)
    }

    fun deleteAlert(alertId: Long) {
        val next = _alerts.value.filterNot { it.id == alertId }
        _alerts.value = next
        saveAlerts(next)
    }

    fun addTrader(id: String, name: String): Boolean {
        val cleanId = FormatUtils.extractPortfolioId(id)
        if (cleanId.isEmpty()) return false
        if (_traders.value.any { it.id == cleanId }) return false
        val finalName = name.trim().ifEmpty { "博主_${cleanId.takeLast(4)}" }
        val next = _traders.value + TraderConfig(id = cleanId, name = finalName, enabled = true)
        _traders.value = next
        saveTraders(next)
        return true
    }

    fun toggleTrader(traderId: String, enabled: Boolean) {
        val next = _traders.value.map { if (it.id == traderId) it.copy(enabled = enabled) else it }
        _traders.value = next
        saveTraders(next)
    }

    fun deleteTrader(traderId: String): Boolean {
        if (_traders.value.size <= 1) return false
        val next = _traders.value.filterNot { it.id == traderId }
        _traders.value = next
        saveTraders(next)
        synchronized(syncStateMap) {
            syncStateMap.remove(traderId)
            saveSyncStates(syncStateMap)
        }
        _positions.update { list -> list.filterNot { it.portfolioId == traderId } }
        return true
    }

    fun getTraderSyncState(traderId: String): TraderSyncState {
        return synchronized(syncStateMap) { syncStateMap[traderId] ?: TraderSyncState() }
    }

    fun saveTraderSyncState(traderId: String, state: TraderSyncState) {
        synchronized(syncStateMap) {
            syncStateMap[traderId] = state
            saveSyncStates(syncStateMap)
        }
    }

    fun mergeRecentOrders(portfolioId: String, newItems: List<TraderOrderItem>) {
        val cutoff48h = System.currentTimeMillis() - 48L * 60 * 60 * 1000
        val others = _recentOrders.value.filter { it.portfolioId != portfolioId && it.orderTime >= cutoff48h }
        val fresh = newItems.filter { it.orderTime >= cutoff48h }
        val merged = (fresh + others)
            .sortedByDescending { it.orderTime }
            .take(MAX_RECENT_ORDERS)
        _recentOrders.value = merged
        prefs.edit().putString(KEY_ORDERS, gson.toJson(merged)).apply()
    }

    fun mergePnlOrders(portfolioId: String, incoming: List<TraderPnlOrderRecord>, ignoreClearThreshold: Boolean = false) {
        if (incoming.isEmpty()) return
        synchronized(pnlLock) {
            val clearedAt = if (ignoreClearThreshold) 0L else (traderClearTsMap[portfolioId] ?: 0L)
            val existing = _pnlOrders.value
            val byKey = LinkedHashMap<String, TraderPnlOrderRecord>(existing.size + incoming.size)
            for (rec in existing) {
                byKey[rec.key] = rec
            }
            for (rec in incoming) {
                if (clearedAt > 0L && rec.orderTime <= clearedAt) continue
                byKey[rec.key] = rec
            }
            val merged = byKey.values
                .sortedByDescending { it.orderTime }
                .take(MAX_PNL_ORDERS)
            _pnlOrders.value = merged
            prefs.edit().putString(KEY_PNL_ORDERS, gson.toJson(merged)).apply()
        }
    }

    fun deletePnlGroup(groupKey: String) {
        synchronized(pnlLock) {
            val next = _deletedPnlGroups.value + groupKey
            _deletedPnlGroups.value = next
            prefs.edit().putString(KEY_DELETED_PNL_GROUPS, gson.toJson(next.toList())).apply()
        }
    }

    fun clearTraderPnl(portfolioId: String) {
        synchronized(pnlLock) {
            val now = System.currentTimeMillis()
            traderClearTsMap[portfolioId] = now
            prefs.edit().putString(KEY_TRADER_CLEAR_TS, gson.toJson(traderClearTsMap)).apply()
            val remaining = _pnlOrders.value.filterNot { it.portfolioId == portfolioId }
            _pnlOrders.value = remaining
            prefs.edit().putString(KEY_PNL_ORDERS, gson.toJson(remaining)).apply()
        }
    }

    fun resetTraderPnlExclusionsForRefetch(portfolioId: String) {
        synchronized(pnlLock) {
            traderClearTsMap.remove(portfolioId)
            prefs.edit().putString(KEY_TRADER_CLEAR_TS, gson.toJson(traderClearTsMap)).apply()
            val prefix = "$portfolioId|"
            val nextDeleted = _deletedPnlGroups.value.filterNot { it.startsWith(prefix) }.toSet()
            _deletedPnlGroups.value = nextDeleted
            prefs.edit().putString(KEY_DELETED_PNL_GROUPS, gson.toJson(nextDeleted.toList())).apply()
        }
    }

    fun updatePositionsForTrader(portfolioId: String, list: List<TraderPosition>) {
        _positions.update { old ->
            old.filterNot { it.portfolioId == portfolioId } + list
        }
    }

    fun addLocalMessage(msg: LocalMessage) {
        synchronized(msgLock) {
            val next = (listOf(msg) + _messages.value).take(MAX_MESSAGES)
            _messages.value = next
            saveMessages(next)
        }
    }

    fun markMessageRead(msgId: Long) {
        synchronized(msgLock) {
            val next = _messages.value.map { if (it.id == msgId) it.copy(unread = false) else it }
            _messages.value = next
            saveMessages(next)
        }
    }

    fun markAllMessagesRead() {
        synchronized(msgLock) {
            val next = _messages.value.map { it.copy(unread = false) }
            _messages.value = next
            saveMessages(next)
        }
    }

    fun clearAllMessages() {
        synchronized(msgLock) {
            _messages.value = emptyList()
            saveMessages(emptyList())
        }
    }

    fun updateTickers(batch: Map<String, TickerSnapshot>) {
        if (batch.isEmpty()) return
        _tickers.update { old ->
            val mutable = old.toMutableMap()
            mutable.putAll(batch)
            mutable
        }
        updateExchangeTickers(AlertExchange.BINANCE, batch)
    }

    fun updateExchangeTickers(exchange: AlertExchange, batch: Map<String, TickerSnapshot>) {
        if (batch.isEmpty()) return
        val prefix = "${exchange.name}:"
        _exchangeTickers.update { old ->
            val mutable = old.toMutableMap()
            for ((sym, snap) in batch) {
                mutable[prefix + sym.uppercase()] = snap
            }
            mutable
        }
    }

    fun getExchangeTicker(exchange: AlertExchange, rawSymbol: String): TickerSnapshot? {
        val sym = rawSymbol.uppercase()
        val map = _exchangeTickers.value
        val prefix = "${exchange.name}:"
        map[prefix + sym]?.let { return it }
        if (sym.startsWith("1000")) {
            map[prefix + sym.removePrefix("1000")]?.let { return it }
        } else {
            map[prefix + "1000$sym"]?.let { return it }
        }
        if (exchange == AlertExchange.BINANCE) {
            _tickers.value[sym]?.let { return it }
            if (sym.startsWith("1000")) {
                _tickers.value[sym.removePrefix("1000")]?.let { return it }
            } else {
                _tickers.value["1000$sym"]?.let { return it }
            }
        }
        return null
    }

    fun addQuickCoin(rawSymbol: String) {
        val sym = FormatUtils.normalizeSymbol(rawSymbol)
        val current = _quickCoins.value
        if (current.contains(sym)) return
        val next = listOf(sym) + current
        _quickCoins.value = next
        saveQuickCoins(next)
    }

    fun removeQuickCoin(symbol: String): Boolean {
        val current = _quickCoins.value
        if (current.size <= 1) return false
        val next = current.filterNot { it.equals(symbol, ignoreCase = true) }
        if (next.isEmpty()) return false
        _quickCoins.value = next
        saveQuickCoins(next)
        return true
    }

    fun getPrice(symbol: String): Double? {
        return _tickers.value[symbol.uppercase()]?.price
    }

    fun updateRuntimeStatus(transform: (MonitorRuntimeStatus) -> MonitorRuntimeStatus) {
        _runtimeStatus.update(transform)
    }

    fun updateAltRadarConfig(transform: (AltRadarConfig) -> AltRadarConfig) {
        val next = transform(_altRadarConfig.value)
        _altRadarConfig.value = next
        prefs.edit().putString(KEY_ALT_RADAR_CFG, gson.toJson(next)).apply()
    }

    fun updateAltSignals(list: List<AltRadarSignal>) {
        _altSignals.value = list
    }

    fun updateAltRadarStatus(transform: (AltRadarStatus) -> AltRadarStatus) {
        _altRadarStatus.update(transform)
    }

    fun updateAltSurgeConfig(transform: (AltSurgeConfig) -> AltSurgeConfig) {
        val next = transform(_altSurgeConfig.value)
        _altSurgeConfig.value = next
        prefs.edit().putString(KEY_ALT_SURGE_CFG, gson.toJson(next)).apply()
    }

    fun updateAltSurgeCoins(list: List<AltSurgeCoin>) {
        _altSurgeCoins.value = list
    }

    fun updateAltSurgeStatus(transform: (AltSurgeStatus) -> AltSurgeStatus) {
        _altSurgeStatus.update(transform)
    }

    fun addAltSignalReview(review: AltSignalReview) {
        synchronized(reviewLock) {
            val next = (listOf(review) + _altReviews.value).take(MAX_ALT_REVIEWS)
            _altReviews.value = next
            prefs.edit().putString(KEY_ALT_REVIEWS, gson.toJson(next)).apply()
        }
    }

    fun addAltShadowReview(review: AltSignalReview) {
        synchronized(reviewLock) {
            val next = (listOf(review) + _altShadowReviews.value).take(MAX_ALT_REVIEWS)
            _altShadowReviews.value = next
            prefs.edit().putString(KEY_ALT_SHADOW_REVIEWS, gson.toJson(next)).apply()
        }
    }

    /**
     * 手动一键将「原胜率复盘（v1_shadow）」所有尚未同步的记录加入传输队列，返回本次新入队条数
     */
    fun queueAllShadowReviewsForTransfer(): Int {
        synchronized(reviewLock) {
            val cutoff = System.currentTimeMillis() - 48L * 3600L * 1000L
            val synced = _syncedReviewIds.value
            val unsyncedIds = _altShadowReviews.value
                .filter { it.createdAt >= cutoff && !synced.contains(it.id) }
                .map { it.id }
            if (unsyncedIds.isEmpty()) return 0
            val merged = LinkedHashSet<Long>(_shadowManualSyncIds.value)
            val before = merged.size
            merged.addAll(unsyncedIds)
            _shadowManualSyncIds.value = merged.toSet()
            prefs.edit().putString(KEY_SHADOW_MANUAL_SYNC_IDS, gson.toJson(merged.toList())).apply()
            return unsyncedIds.size.coerceAtLeast(merged.size - before)
        }
    }

    private fun refreshReviewListPrices(
        current: List<AltSignalReview>,
        priceMap: Map<String, Double>,
        change24hMap: Map<String, Double>,
        defaultEngine: String
    ): Pair<Boolean, List<AltSignalReview>> {
        if (current.isEmpty()) return false to current
        var changed = false
        val updated = current.map { r ->
            val p = priceMap[r.symbol] ?: return@map r
            val newHigh = maxOf(r.maxHighPrice, p)
            val newChg24 = change24hMap[r.symbol] ?: r.change24hPct
            if (newHigh != r.maxHighPrice || p != r.lastPrice || newChg24 != r.change24hPct) {
                changed = true
                AltSignalReview(
                    id = r.id,
                    symbol = r.symbol,
                    exchange = (r.exchange as String?).orEmpty().ifBlank { "Binance" },
                    strategy = (r.strategy as AltStrategyType?) ?: AltStrategyType.IGNITION,
                    score = r.score,
                    entryPrice = r.entryPrice,
                    maxHighPrice = newHigh,
                    lastPrice = p,
                    change24hPct = newChg24,
                    adviceText = (r.adviceText as String?).orEmpty(),
                    tagsSummary = (r.tagsSummary as String?).orEmpty(),
                    tier = (r.tier as String?).orEmpty().ifBlank { "A" },
                    engineVersion = (r.engineVersion as String?).orEmpty().ifBlank { defaultEngine },
                    createdAt = r.createdAt
                )
            } else r
        }
        return changed to updated
    }

    fun updateAltReviewsWithPrices(priceMap: Map<String, Double>, change24hMap: Map<String, Double> = emptyMap()) {
        if (priceMap.isEmpty()) return
        synchronized(reviewLock) {
            val (mainChanged, mainUpdated) = refreshReviewListPrices(_altReviews.value, priceMap, change24hMap, "v2_main")
            if (mainChanged) {
                _altReviews.value = mainUpdated
                prefs.edit().putString(KEY_ALT_REVIEWS, gson.toJson(mainUpdated)).apply()
            }
            val (shadowChanged, shadowUpdated) = refreshReviewListPrices(_altShadowReviews.value, priceMap, change24hMap, "v1_shadow")
            if (shadowChanged) {
                _altShadowReviews.value = shadowUpdated
                prefs.edit().putString(KEY_ALT_SHADOW_REVIEWS, gson.toJson(shadowUpdated)).apply()
            }
        }
    }

    fun deleteAltReviewsBySymbolAndDay(symbol: String, dayKey: String, isShadow: Boolean = false) {
        synchronized(reviewLock) {
            if (isShadow) {
                val next = _altShadowReviews.value.filterNot {
                    it.symbol.equals(symbol, ignoreCase = true) && reviewDayKey(it.createdAt) == dayKey
                }
                _altShadowReviews.value = next
                prefs.edit().putString(KEY_ALT_SHADOW_REVIEWS, gson.toJson(next)).apply()
            } else {
                val next = _altReviews.value.filterNot {
                    it.symbol.equals(symbol, ignoreCase = true) && reviewDayKey(it.createdAt) == dayKey
                }
                _altReviews.value = next
                prefs.edit().putString(KEY_ALT_REVIEWS, gson.toJson(next)).apply()
            }
        }
    }

    fun deleteAltReviewsByDay(dayKey: String, isShadow: Boolean = false) {
        synchronized(reviewLock) {
            if (isShadow) {
                val next = _altShadowReviews.value.filterNot { reviewDayKey(it.createdAt) == dayKey }
                _altShadowReviews.value = next
                prefs.edit().putString(KEY_ALT_SHADOW_REVIEWS, gson.toJson(next)).apply()
            } else {
                val next = _altReviews.value.filterNot { reviewDayKey(it.createdAt) == dayKey }
                _altReviews.value = next
                prefs.edit().putString(KEY_ALT_REVIEWS, gson.toJson(next)).apply()
            }
        }
    }

    fun clearAltReviews(isShadow: Boolean = false) {
        synchronized(reviewLock) {
            if (isShadow) {
                _altShadowReviews.value = emptyList()
                _shadowManualSyncIds.value = emptySet()
                prefs.edit()
                    .putString(KEY_ALT_SHADOW_REVIEWS, "[]")
                    .putString(KEY_SHADOW_MANUAL_SYNC_IDS, "[]")
                    .apply()
            } else {
                _altReviews.value = emptyList()
                prefs.edit().putString(KEY_ALT_REVIEWS, "[]").apply()
            }
        }
    }

    private fun loadSettings(): AppSettings {
        val raw = prefs.getString(KEY_SETTINGS, null) ?: return AppSettings()
        return runCatching {
            val parsed = gson.fromJson(raw, AppSettings::class.java) ?: AppSettings()
            val isLegacyV1 = !raw.contains("traderErrorAlertEnabled")
            val hasV13Modes = raw.contains("coinAlertMode") && raw.contains("traderAlertMode") && raw.contains("errorAlertMode")
            val hasVolKey = raw.contains("volumeKeyStopsVibration")

            val coinMode = if (hasV13Modes) {
                parsed.coinAlertMode
            } else if (raw.contains("coinNotifyMode") && parsed.coinNotifyMode == NotifyMode.NOTIFY_ONLY) {
                CoinNotifyMode.NOTIFY_ONLY
            } else {
                CoinNotifyMode.VIBRATE_ONCE
            }

            val traderMode = if (hasV13Modes) {
                parsed.traderAlertMode
            } else if (raw.contains("traderNotifyMode") && parsed.traderNotifyMode == NotifyMode.NOTIFY_ONLY) {
                TraderNotifyMode.NOTIFY_ONLY
            } else {
                TraderNotifyMode.VIBRATE_ONCE
            }

            val errMode = if (hasV13Modes) parsed.errorAlertMode else ErrorNotifyMode.NOTIFY_AND_VIBRATE

            parsed.copy(
                pollIntervalSec = if (isLegacyV1 && parsed.pollIntervalSec <= 5) 15 else parsed.pollIntervalSec.coerceIn(5, 300),
                mergeWindowSec = 0,
                traderErrorAlertEnabled = if (isLegacyV1) true else parsed.traderErrorAlertEnabled,
                traderErrorThreshold = if (parsed.traderErrorThreshold <= 0) 3 else parsed.traderErrorThreshold,
                coinAlertMode = coinMode,
                traderAlertMode = traderMode,
                errorAlertMode = errMode,
                volumeKeyStopsVibration = if (hasVolKey) parsed.volumeKeyStopsVibration else true
            )
        }.getOrDefault(AppSettings())
    }

    private fun loadQuickCoins(): List<String> {
        val raw = prefs.getString(KEY_QUICK_COINS, null)
        if (raw.isNullOrBlank()) return DEFAULT_QUICK_COINS
        val type = object : TypeToken<List<String>>() {}.type
        val parsed = runCatching { gson.fromJson<List<String>>(raw, type) }.getOrNull()
        return if (parsed.isNullOrEmpty()) DEFAULT_QUICK_COINS else parsed
    }

    private fun saveQuickCoins(list: List<String>) {
        prefs.edit().putString(KEY_QUICK_COINS, gson.toJson(list)).apply()
    }

    private fun loadAlerts(): List<PriceAlert> {
        val raw = prefs.getString(KEY_ALERTS, null) ?: return emptyList()
        val type = object : TypeToken<List<PriceAlert>>() {}.type
        return runCatching {
            val parsed = gson.fromJson<List<PriceAlert>>(raw, type) ?: emptyList()
            // Legacy JSON compatibility: Gson may populate null into non-null enum fields
            parsed.map { a ->
                @Suppress("SENSELESS_COMPARISON")
                if (a.exchange == null) a.copy(exchange = AlertExchange.BINANCE) else a
            }
        }.getOrDefault(emptyList())
    }

    private fun saveAlerts(list: List<PriceAlert>) {
        prefs.edit().putString(KEY_ALERTS, gson.toJson(list)).apply()
    }

    private fun loadTraders(): List<TraderConfig> {
        val raw = prefs.getString(KEY_TRADERS, null)
        if (raw.isNullOrBlank()) return listOf(DEFAULT_TRADER)
        val type = object : TypeToken<List<TraderConfig>>() {}.type
        val parsed = runCatching { gson.fromJson<List<TraderConfig>>(raw, type) }.getOrNull()
        return if (parsed.isNullOrEmpty()) listOf(DEFAULT_TRADER) else parsed
    }

    private fun saveTraders(list: List<TraderConfig>) {
        prefs.edit().putString(KEY_TRADERS, gson.toJson(list)).apply()
    }

    private fun loadSyncStates(): Map<String, TraderSyncState> {
        val raw = prefs.getString(KEY_SYNC_STATES, null) ?: return emptyMap()
        val type = object : TypeToken<Map<String, TraderSyncState>>() {}.type
        return runCatching { gson.fromJson<Map<String, TraderSyncState>>(raw, type) ?: emptyMap() }
            .getOrDefault(emptyMap())
    }

    private fun saveSyncStates(map: Map<String, TraderSyncState>) {
        prefs.edit().putString(KEY_SYNC_STATES, gson.toJson(map)).apply()
    }

    private fun loadRecentOrders(): List<TraderOrderItem> {
        val raw = prefs.getString(KEY_ORDERS, null) ?: return emptyList()
        val type = object : TypeToken<List<TraderOrderItem>>() {}.type
        val cutoff48h = System.currentTimeMillis() - 48L * 60 * 60 * 1000
        return runCatching {
            (gson.fromJson<List<TraderOrderItem>>(raw, type) ?: emptyList())
                .filter { it.orderTime >= cutoff48h }
        }.getOrDefault(emptyList())
    }

    private fun loadPnlOrders(): List<TraderPnlOrderRecord> {
        val raw = prefs.getString(KEY_PNL_ORDERS, null) ?: return emptyList()
        val type = object : TypeToken<List<TraderPnlOrderRecord>>() {}.type
        return runCatching { gson.fromJson<List<TraderPnlOrderRecord>>(raw, type) ?: emptyList() }
            .getOrDefault(emptyList())
    }

    private fun loadDeletedPnlGroups(): Set<String> {
        val raw = prefs.getString(KEY_DELETED_PNL_GROUPS, null) ?: return emptySet()
        val type = object : TypeToken<List<String>>() {}.type
        return runCatching { (gson.fromJson<List<String>>(raw, type) ?: emptyList()).toSet() }
            .getOrDefault(emptySet())
    }

    private fun loadTraderClearTs(): Map<String, Long> {
        val raw = prefs.getString(KEY_TRADER_CLEAR_TS, null) ?: return emptyMap()
        val type = object : TypeToken<Map<String, Long>>() {}.type
        return runCatching { gson.fromJson<Map<String, Long>>(raw, type) ?: emptyMap() }
            .getOrDefault(emptyMap())
    }

    private fun loadMessages(): List<LocalMessage> {
        val raw = prefs.getString(KEY_MESSAGES, null) ?: return emptyList()
        val type = object : TypeToken<List<LocalMessage>>() {}.type
        return runCatching { gson.fromJson<List<LocalMessage>>(raw, type) ?: emptyList() }
            .getOrDefault(emptyList())
    }

    private fun saveMessages(list: List<LocalMessage>) {
        prefs.edit().putString(KEY_MESSAGES, gson.toJson(list)).apply()
    }

    private fun loadAltRadarConfig(): AltRadarConfig {
        val raw = prefs.getString(KEY_ALT_RADAR_CFG, null) ?: return AltRadarConfig()
        return runCatching {
            val parsed = gson.fromJson(raw, AltRadarConfig::class.java) ?: AltRadarConfig()
            val legacyVib = if (raw.contains("vibrateEnabled")) parsed.vibrateEnabled else true
            val hasV155 = raw.contains("ignMin24hPct")
            val hasV156 = raw.contains("greenMinCount")
            val hasV157 = raw.contains("greenMaxMinorReds")
            val hasV161 = raw.contains("enableChopFilter")
            val hasV165 = raw.contains("ignMinVol24hM")
            parsed.copy(
                dataSource = if (raw.contains("dataSource") && parsed.dataSource != null) parsed.dataSource else RadarDataSource.DUAL,
                pollIntervalSec = if (raw.contains("pollIntervalSec")) parsed.pollIntervalSec.coerceIn(15, 300) else 30,
                minVolume24hMillion = if (hasV155) parsed.minVolume24hMillion.coerceIn(0.5, 500.0) else 5.0,
                ignMinVol24hM = if (hasV165) parsed.ignMinVol24hM.coerceIn(0.5, 500.0) else 4.0,
                steadyMinVol24hM = if (hasV165) parsed.steadyMinVol24hM.coerceIn(0.5, 500.0) else 1.5,
                greenMinVol24hM = if (hasV165) parsed.greenMinVol24hM.coerceIn(0.5, 500.0) else 1.5,
                accumMinVol24hM = if (hasV165) parsed.accumMinVol24hM.coerceIn(0.5, 500.0) else 2.0,
                enableSteadyClimb = if (raw.contains("enableSteadyClimb")) parsed.enableSteadyClimb else true,
                enableConsecutiveGreen = if (hasV156) parsed.enableConsecutiveGreen else true,
                enableSidewaysAccum = if (hasV156) parsed.enableSidewaysAccum else true,
                enablePullback = false,
                vibrateEnabled = legacyVib,
                ignitionVibrateEnabled = if (raw.contains("ignitionVibrateEnabled")) parsed.ignitionVibrateEnabled else legacyVib,
                steadyClimbVibrateEnabled = if (raw.contains("steadyClimbVibrateEnabled")) parsed.steadyClimbVibrateEnabled else legacyVib,
                consecutiveGreenVibrateEnabled = if (hasV156) parsed.consecutiveGreenVibrateEnabled else legacyVib,
                sidewaysAccumVibrateEnabled = if (hasV156) parsed.sidewaysAccumVibrateEnabled else legacyVib,
                pullbackVibrateEnabled = if (raw.contains("pullbackVibrateEnabled")) parsed.pullbackVibrateEnabled else legacyVib,
                cooldownMinutes = if (parsed.cooldownMinutes <= 0) 30 else parsed.cooldownMinutes,
                btcRedLightFilter = if (raw.contains("btcRedLightFilter")) parsed.btcRedLightFilter else true,
                enableChopFilter = if (hasV161) parsed.enableChopFilter else true,
                chopFilterLevel = if (hasV161) parsed.chopFilterLevel.coerceIn(0, 2) else 1,
                ignMin24hPct = if (hasV155) parsed.ignMin24hPct.coerceIn(-80.0, 50.0) else -20.0,
                ignMax24hPct = if (hasV155) parsed.ignMax24hPct.coerceIn(1.0, 200.0) else 25.0,
                ignMin15mPct = if (hasV155) parsed.ignMin15mPct.coerceIn(0.1, 30.0) else 0.8,
                ignMinOi15mPct = if (hasV155) parsed.ignMinOi15mPct.coerceIn(0.5, 50.0) else 2.0,
                ignMinVolRatio = if (hasV155) parsed.ignMinVolRatio.coerceIn(1.0, 20.0) else 1.8,
                steadyCandleCount = if (hasV155) parsed.steadyCandleCount.coerceIn(4, 12) else 6,
                steadyMinGreenCount = if (hasV155) parsed.steadyMinGreenCount.coerceIn(3, 12) else 5,
                steadyMinGainPct = if (hasV156) parsed.steadyMinGainPct.coerceIn(1.0, 50.0) else 2.5,
                steadyMaxGainPct = if (hasV155) parsed.steadyMaxGainPct.coerceIn(3.0, 100.0) else 18.0,
                steadyMinR2 = if (hasV155) parsed.steadyMinR2.coerceIn(0.50, 0.98) else 0.80,
                steadyMaxSingleAmpPct = if (hasV155) parsed.steadyMaxSingleAmpPct.coerceIn(2.0, 30.0) else 8.5,
                greenMinCount = if (hasV156) parsed.greenMinCount.coerceIn(3, 10) else 4,
                greenMinGainPct = if (hasV156) parsed.greenMinGainPct.coerceIn(0.5, 30.0) else 2.0,
                greenMaxMinorReds = if (hasV157) parsed.greenMaxMinorReds.coerceIn(0, 4) else 2,
                greenMaxRedDropPct = if (hasV157) parsed.greenMaxRedDropPct.coerceIn(0.1, 3.0) else 0.6,
                greenMaxPullbackRatioPct = if (hasV157) parsed.greenMaxPullbackRatioPct.coerceIn(5.0, 60.0) else 25.0,
                accumMax4hAmpPct = if (hasV156) parsed.accumMax4hAmpPct.coerceIn(2.0, 20.0) else 6.5,
                accumMinOiPct = if (hasV156) parsed.accumMinOiPct.coerceIn(3.0, 100.0) else 10.0
            )
        }.getOrDefault(AltRadarConfig())
    }

    private fun loadAltSurgeConfig(): AltSurgeConfig {
        val raw = prefs.getString(KEY_ALT_SURGE_CFG, null) ?: return AltSurgeConfig()
        return runCatching {
            val parsed = gson.fromJson(raw, AltSurgeConfig::class.java) ?: AltSurgeConfig()
            parsed.copy(
                enable24hSurge = if (raw.contains("enable24hSurge")) parsed.enable24hSurge else true,
                targetGainPct = if (parsed.targetGainPct <= 0.0) 100.0 else parsed.targetGainPct,
                enableRapidPump = if (raw.contains("enableRapidPump")) parsed.enableRapidPump else true,
                rapidWindowMinutes = if (raw.contains("rapidWindowMinutes")) parsed.rapidWindowMinutes.coerceIn(1, 30) else 5,
                rapidGainPct = if (raw.contains("rapidGainPct") && parsed.rapidGainPct > 0.0) parsed.rapidGainPct else 10.0,
                rapidCooldownMinutes = if (raw.contains("rapidCooldownMinutes")) parsed.rapidCooldownMinutes.coerceIn(1, 720) else 15,
                pollIntervalSec = parsed.pollIntervalSec.coerceIn(5, 300),
                minVolume24hMillion = parsed.minVolume24hMillion.coerceAtLeast(0.0),
                cooldownMinutes = parsed.cooldownMinutes.coerceIn(1, 1440),
                stepRepeatPct = parsed.stepRepeatPct.coerceAtLeast(0.0),
                vibrateEnabled = if (raw.contains("vibrateEnabled")) parsed.vibrateEnabled else true
            )
        }.getOrDefault(AltSurgeConfig())
    }

    fun markReviewsSynced(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        synchronized(reviewLock) {
            val merged = LinkedHashSet<Long>(_syncedReviewIds.value)
            merged.addAll(ids)
            // 只保留最近 1000 条已同步 ID，避免 SharedPreferences 膨胀
            val trimmed = if (merged.size > 1000) {
                merged.toList().takeLast(1000).toSet()
            } else {
                merged.toSet()
            }
            _syncedReviewIds.value = trimmed
            val nextQueue = _shadowManualSyncIds.value - ids.toSet()
            _shadowManualSyncIds.value = nextQueue
            prefs.edit()
                .putString(KEY_SYNCED_REVIEW_IDS, gson.toJson(trimmed.toList()))
                .putString(KEY_SHADOW_MANUAL_SYNC_IDS, gson.toJson(nextQueue.toList()))
                .apply()
        }
    }

    private fun loadSyncedReviewIds(): Set<Long> = loadIdSet(KEY_SYNCED_REVIEW_IDS)

    private fun loadIdSet(key: String): Set<Long> {
        val raw = prefs.getString(key, null) ?: return emptySet()
        val type = object : TypeToken<List<Long>>() {}.type
        return runCatching {
            (gson.fromJson<List<Long>>(raw, type) ?: emptyList()).toSet()
        }.getOrDefault(emptySet())
    }

    private fun loadAltReviews(key: String, defaultEngine: String): List<AltSignalReview> {
        val raw = prefs.getString(key, null) ?: return emptyList()
        val type = object : TypeToken<List<AltSignalReview>>() {}.type
        return runCatching {
            val list = gson.fromJson<List<AltSignalReview>>(raw, type) ?: emptyList()
            // Gson 绕过 Kotlin 默认值会把旧版本缺失的新字段反序列化成 null；用构造器重建清洗，绝不调 copy()
            list.mapNotNull { r ->
                val sym = (r.symbol as String?).orEmpty().trim()
                if (sym.isBlank()) return@mapNotNull null
                val ex = (r.exchange as String?).orEmpty().ifBlank { "Binance" }
                val strat = (r.strategy as AltStrategyType?) ?: AltStrategyType.IGNITION
                val adv = (r.adviceText as String?).orEmpty()
                val tags = (r.tagsSummary as String?).orEmpty()
                val tier = (r.tier as String?).orEmpty().ifBlank { if (defaultEngine == "v1_shadow") "V1" else "A" }
                val eng = (r.engineVersion as String?).orEmpty().ifBlank { defaultEngine }
                AltSignalReview(
                    id = r.id,
                    symbol = sym,
                    exchange = ex,
                    strategy = strat,
                    score = r.score,
                    entryPrice = r.entryPrice,
                    maxHighPrice = r.maxHighPrice,
                    lastPrice = r.lastPrice,
                    change24hPct = r.change24hPct,
                    adviceText = adv,
                    tagsSummary = tags,
                    tier = tier,
                    engineVersion = eng,
                    createdAt = r.createdAt
                )
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "aoying_monitor_prefs"
        private const val KEY_SETTINGS = "settings"
        private const val KEY_ALERTS = "alerts"
        private const val KEY_TRADERS = "traders"
        private const val KEY_SYNC_STATES = "sync_states"
        private const val KEY_ORDERS = "recent_orders"
        private const val KEY_PNL_ORDERS = "trader_pnl_orders_v1"
        private const val KEY_DELETED_PNL_GROUPS = "trader_deleted_pnl_groups_v1"
        private const val KEY_TRADER_CLEAR_TS = "trader_pnl_clear_ts_v1"
        private const val KEY_MESSAGES = "local_messages"
        private const val KEY_QUICK_COINS = "quick_coins"
        private const val KEY_ALT_RADAR_CFG = "alt_radar_config_v1"
        private const val KEY_ALT_REVIEWS = "alt_radar_reviews_v1"
        private const val KEY_ALT_SHADOW_REVIEWS = "alt_radar_shadow_reviews_v1"
        private const val KEY_SHADOW_MANUAL_SYNC_IDS = "alt_radar_shadow_manual_sync_ids_v1"
        private const val KEY_SYNCED_REVIEW_IDS = "alt_radar_synced_ids_v1"
        private const val KEY_ALT_SURGE_CFG = "alt_surge_config_v1"
        private const val MAX_MESSAGES = 200
        private const val MAX_RECENT_ORDERS = 80
        private const val MAX_PNL_ORDERS = 1000
        private const val MAX_ALT_REVIEWS = 300

        /**
         * 交易所 24h 日线周期键（UTC 00:00 = 北京时间 08:00 起算），例如 "2026-12-09"
         */
        fun reviewDayKey(epochMs: Long): String {
            val utcSdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            return utcSdf.format(java.util.Date(epochMs))
        }

        val DEFAULT_QUICK_COINS = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT", "DOGEUSDT", "PEPEUSDT")

        val DEFAULT_TRADER = TraderConfig(
            id = "5075281354358777856",
            name = "熬鹰资本",
            enabled = true
        )

        @Volatile
        private var instance: AppRepository? = null

        fun getInstance(context: Context): AppRepository {
            return instance ?: synchronized(this) {
                instance ?: AppRepository(context).also { instance = it }
            }
        }
    }
}
