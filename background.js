import {
  hashCsrfFromCr00,
  buildOrderFingerprint,
  parseOrderAction,
  formatTimeCN,
  sendFeishuCard,
  buildTradeFeishuCard
} from "./utils.js";

const DEFAULT_TRADER = {
  id: "5075281354358777856",
  name: "熬鹰资本",
  enabled: true
};

const DEFAULT_CONFIG = {
  enabled: false,
  traders: [DEFAULT_TRADER],
  feishuWebhook: "",
  feishuSecret: "",
  pollIntervalSec: 5,
  mergeWindowSec: 15,
  autoRenewWaf: true
};

const ORDER_HISTORY_URL =
  "https://www.binance.com/bapi/futures/v1/friendly/future/copy-trade/lead-portfolio/order-history";
const POSITIONS_URL =
  "https://www.binance.com/bapi/futures/v1/friendly/future/copy-trade/lead-portfolio/positions";

const DNR_RULE_ID = 9001;
const WATCHDOG_ALARM = "monitor_watchdog";
const WAF_COOLDOWN_MS = 10 * 60 * 1000;
const MAX_SEEN_KEYS = 300;
const MAX_RECENT_TOTAL = 20;

let isPolling = false;
let isRenewingWaf = false;
let lastWafRenewAt = 0;
let backoffUntil = 0;
let roundRobinCursor = 0;

// 拆单滑动窗口缓冲池: key = `${portfolioId}|${symbol}|${actionKey}`
const burstMap = new Map();

export function extractPortfolioId(raw) {
  const str = String(raw || "").trim();
  const urlMatch = str.match(/lead-details\/(\d{8,25})/i);
  if (urlMatch) return urlMatch[1];
  const digits = str.match(/\b(\d{8,25})\b/);
  return digits ? digits[1] : "";
}

function normalizeTraders(list, fallbackId, fallbackName) {
  const source = Array.isArray(list) ? list : [];
  const seen = new Set();
  const out = [];
  for (const item of source) {
    const id = extractPortfolioId(item?.id);
    if (!id || seen.has(id)) continue;
    seen.add(id);
    out.push({
      id,
      name: String(item?.name || "").trim() || `博主_${id.slice(-4)}`,
      enabled: item?.enabled !== false
    });
  }
  if (out.length === 0) {
    const id = extractPortfolioId(fallbackId) || DEFAULT_TRADER.id;
    out.push({
      id,
      name: String(fallbackName || "").trim() || DEFAULT_TRADER.name,
      enabled: true
    });
  }
  return out;
}

async function getConfig() {
  const res = await chrome.storage.local.get("config");
  const raw = res.config || {};
  // 兼容旧版单博主配置自动无缝迁移
  const traders = normalizeTraders(
    raw.traders,
    raw.portfolioId,
    raw.traderName
  );
  return {
    ...DEFAULT_CONFIG,
    ...raw,
    traders,
    pollIntervalSec: Math.max(2, Number(raw.pollIntervalSec) || 5),
    mergeWindowSec: Math.max(0, Number(raw.mergeWindowSec ?? 15))
  };
}

async function getState() {
  const res = await chrome.storage.local.get("state");
  const raw = res.state || {};
  const tradersState = raw.tradersState && typeof raw.tradersState === "object"
    ? { ...raw.tradersState }
    : {};

  // 兼容旧版单博主状态迁移，防止更新后重复推送历史旧单
  if (
    raw.initializedForPortfolio &&
    !tradersState[raw.initializedForPortfolio]
  ) {
    tradersState[raw.initializedForPortfolio] = {
      initialized: true,
      highWaterMarkMs: raw.highWaterMarkMs || 0,
      seenKeys: Array.isArray(raw.seenKeys) ? raw.seenKeys : [],
      lastPollAt: raw.lastPollAt || 0,
      lastError: raw.lastError || "",
      recentOrders: Array.isArray(raw.recentOrders) ? raw.recentOrders : []
    };
  }

  return {
    tradersState,
    recentOrders: Array.isArray(raw.recentOrders) ? raw.recentOrders : [],
    lastPollAt: raw.lastPollAt || 0,
    lastPolledTraderName: raw.lastPolledTraderName || "",
    pollCount: raw.pollCount || 0,
    consecutiveErrors: raw.consecutiveErrors || 0,
    lastError: raw.lastError || "",
    alertSentForError: Boolean(raw.alertSentForError),
    hasBinanceLogin: Boolean(raw.hasBinanceLogin)
  };
}

async function saveState(patch) {
  const current = await getState();
  const next = { ...current, ...patch };
  await chrome.storage.local.set({ state: next });
  return next;
}

function buildCombinedRecentOrders(tradersState, traders) {
  const activeIds = new Set(traders.map((t) => t.id));
  const nameMap = new Map(traders.map((t) => [t.id, t.name]));
  const merged = [];
  for (const [pid, st] of Object.entries(tradersState)) {
    if (!activeIds.has(pid)) continue;
    const list = Array.isArray(st?.recentOrders) ? st.recentOrders : [];
    for (const o of list) {
      merged.push({
        ...o,
        portfolioId: pid,
        traderName: nameMap.get(pid) || o.traderName || pid.slice(-4)
      });
    }
  }
  merged.sort((a, b) => (b.orderTime || 0) - (a.orderTime || 0));
  return merged.slice(0, MAX_RECENT_TOTAL);
}

async function updateBadge(status) {
  if (status === "ON") {
    await chrome.action.setBadgeText({ text: "ON" });
    await chrome.action.setBadgeBackgroundColor({ color: "#10B981" });
  } else if (status === "ERR") {
    await chrome.action.setBadgeText({ text: "ERR" });
    await chrome.action.setBadgeBackgroundColor({ color: "#EF4444" });
  } else {
    await chrome.action.setBadgeText({ text: "OFF" });
    await chrome.action.setBadgeBackgroundColor({ color: "#6B7280" });
  }
}

async function syncHeaderSpoofRule(portfolioId) {
  const pid = portfolioId || DEFAULT_TRADER.id;
  const referer = `https://www.binance.com/zh-CN/copy-trading/lead-details/${pid}`;
  await chrome.declarativeNetRequest.updateDynamicRules({
    removeRuleIds: [DNR_RULE_ID],
    addRules: [
      {
        id: DNR_RULE_ID,
        priority: 1,
        action: {
          type: "modifyHeaders",
          requestHeaders: [
            { header: "Origin", operation: "set", value: "https://www.binance.com" },
            { header: "Referer", operation: "set", value: referer }
          ]
        },
        condition: {
          urlFilter: "||binance.com/bapi/futures/",
          resourceTypes: ["xmlhttprequest", "other"]
        }
      }
    ]
  });
}

async function ensureOffscreenAndStart(intervalSec) {
  const intervalMs = Math.max(2000, (Number(intervalSec) || 5) * 1000);
  const exists = await chrome.offscreen.hasDocument();
  if (!exists) {
    try {
      await chrome.offscreen.createDocument({
        url: "offscreen.html",
        reasons: [chrome.offscreen.Reason.WORKERS, chrome.offscreen.Reason.BLOBS],
        justification: "Keep background staggered polling alive for Binance copy-trading alerts."
      });
    } catch (e) {
      if (!String(e?.message || e).includes("single offscreen document")) throw e;
    }
  }
  await chrome.runtime
    .sendMessage({ target: "offscreen", type: "START_TICKER", intervalMs })
    .catch(() => {});
}

async function stopOffscreen() {
  const exists = await chrome.offscreen.hasDocument();
  if (exists) {
    await chrome.runtime
      .sendMessage({ target: "offscreen", type: "STOP_TICKER" })
      .catch(() => {});
    await chrome.offscreen.closeDocument().catch(() => {});
  }
}

async function startMonitoring() {
  const cfg = await getConfig();
  const firstActive = cfg.traders.find((t) => t.enabled) || cfg.traders[0];
  await syncHeaderSpoofRule(firstActive?.id);
  await ensureOffscreenAndStart(cfg.pollIntervalSec);
  await chrome.alarms.create(WATCHDOG_ALARM, { periodInMinutes: 0.5 });
  await updateBadge("ON");
  await pollNextTrader({ manual: false });
}

async function stopMonitoring() {
  for (const entry of burstMap.values()) {
    if (entry.timer) clearTimeout(entry.timer);
  }
  burstMap.clear();
  backoffUntil = 0;
  await chrome.alarms.clear(WATCHDOG_ALARM);
  await stopOffscreen();
  await updateBadge("OFF");
}

async function getBinanceAuthHeaders() {
  let cr00Val = "";
  try {
    const cookie = await chrome.cookies.get({
      url: "https://www.binance.com",
      name: "cr00"
    });
    if (cookie?.value) cr00Val = cookie.value;
  } catch {
    // ignore
  }
  return {
    hasLogin: Boolean(cr00Val),
    headers: {
      "Content-Type": "application/json",
      clienttype: "web",
      lang: "zh-CN",
      csrftoken: hashCsrfFromCr00(cr00Val)
    }
  };
}

async function fetchOrderHistory(portfolioId, headers) {
  const now = Date.now();
  const sevenDaysMs = 7 * 24 * 60 * 60 * 1000;
  const resp = await fetch(ORDER_HISTORY_URL, {
    method: "POST",
    credentials: "include",
    headers,
    body: JSON.stringify({
      portfolioId: String(portfolioId),
      startTime: now - sevenDaysMs,
      endTime: now + 60_000,
      pageSize: 10
    })
  });

  if (resp.status === 202 || resp.status === 403) {
    const err = new Error(`触发币安 WAF/权限拦截 (HTTP ${resp.status})`);
    err.isWaf = true;
    throw err;
  }
  if (resp.status === 429) {
    const err = new Error("触发币安请求频率限制 (HTTP 429)");
    err.isRateLimit = true;
    throw err;
  }
  if (!resp.ok) {
    throw new Error(`接口 HTTP 异常: ${resp.status}`);
  }
  const json = await resp.json();
  if (!json || (json.code && json.code !== "000000")) {
    const bizMsg = String(json?.message || json?.code || "未知响应");
    const err = new Error(`币安返回业务错误: ${bizMsg}`);
    if (/忙|busy|limit|频繁|too many|rate/i.test(bizMsg)) {
      err.isRateLimit = true;
    }
    throw err;
  }
  const list = json?.data?.list || json?.data || [];
  return Array.isArray(list) ? list : [];
}

async function fetchPositionSnapshot(portfolioId, symbol, actionKey, headers) {
  try {
    const url = `${POSITIONS_URL}?portfolioId=${encodeURIComponent(portfolioId)}`;
    const resp = await fetch(url, {
      method: "GET",
      credentials: "include",
      headers
    });
    if (!resp.ok) return null;
    const json = await resp.json();
    const list = Array.isArray(json?.data) ? json.data : json?.data?.list || [];
    if (!Array.isArray(list)) return null;

    const wantSide = actionKey.includes("LONG")
      ? "LONG"
      : actionKey.includes("SHORT")
        ? "SHORT"
        : "";
    return (
      list.find(
        (p) =>
          p.symbol === symbol &&
          Math.abs(Number(p.positionAmount || 0)) > 0 &&
          (!wantSide || p.positionSide === wantSide || p.positionSide === "BOTH")
      ) || null
    );
  } catch {
    return null;
  }
}

async function tryAutoRenewWaf(portfolioId) {
  const now = Date.now();
  if (isRenewingWaf || now - lastWafRenewAt < WAF_COOLDOWN_MS) return false;
  isRenewingWaf = true;
  lastWafRenewAt = now;

  const targetUrl = `https://www.binance.com/zh-CN/copy-trading/lead-details/${portfolioId || DEFAULT_TRADER.id}`;
  let tempTabId = null;
  let tempWinId = null;
  try {
    const windows = await chrome.windows.getAll({ windowTypes: ["normal"] });
    if (windows.length > 0) {
      const tab = await chrome.tabs.create({ url: targetUrl, active: false });
      tempTabId = tab.id;
    } else {
      const win = await chrome.windows.create({
        url: targetUrl,
        focused: false,
        state: "minimized"
      });
      tempWinId = win.id;
    }
    await new Promise((r) => setTimeout(r, 6500));
    return true;
  } catch {
    return false;
  } finally {
    if (tempTabId !== null) {
      await chrome.tabs.remove(tempTabId).catch(() => {});
    }
    if (tempWinId !== null) {
      await chrome.windows.remove(tempWinId).catch(() => {});
    }
    isRenewingWaf = false;
  }
}

async function pushTradeEvent(cfg, trader, headers, eventObj) {
  if (!cfg.feishuWebhook) return;
  const posSnap = await fetchPositionSnapshot(
    trader.id,
    eventObj.symbol,
    eventObj.action.key,
    headers
  );
  const card = buildTradeFeishuCard({
    traderName: trader.name || `博主_${trader.id.slice(-4)}`,
    portfolioId: trader.id,
    symbol: eventObj.symbol,
    baseAsset: eventObj.baseAsset,
    quoteAsset: eventObj.quoteAsset,
    action: eventObj.action,
    avgPrice: eventObj.avgPrice,
    executedQty: eventObj.executedQty,
    notionalUsdt: eventObj.notionalUsdt,
    totalPnl: eventObj.totalPnl,
    orderTime: eventObj.orderTime,
    fillCount: eventObj.fillCount,
    isMerged: eventObj.isMerged,
    positionSnapshot: posSnap
  });
  await sendFeishuCard(cfg.feishuWebhook, cfg.feishuSecret, card);
}

async function flushBurst(burstKey) {
  const entry = burstMap.get(burstKey);
  if (!entry) return;
  burstMap.delete(burstKey);
  if (entry.timer) clearTimeout(entry.timer);
  if (entry.pending.length === 0) return;

  const cfg = await getConfig();
  if (!cfg.enabled) return;
  const trader = cfg.traders.find((t) => t.id === entry.trader.id && t.enabled);
  if (!trader) return;

  const { headers } = await getBinanceAuthHeaders();

  const totalQty = entry.pending.reduce((s, x) => s + x.executedQty, 0);
  const totalNotional = entry.pending.reduce((s, x) => s + x.notionalUsdt, 0);
  const totalPnl = entry.pending.reduce((s, x) => s + x.totalPnl, 0);
  const vwap = totalQty > 0 ? totalNotional / totalQty : entry.pending[0].avgPrice;
  const last = entry.pending[entry.pending.length - 1];

  await pushTradeEvent(cfg, trader, headers, {
    symbol: last.symbol,
    baseAsset: last.baseAsset,
    quoteAsset: last.quoteAsset,
    action: last.action,
    avgPrice: vwap,
    executedQty: totalQty,
    notionalUsdt: totalNotional,
    totalPnl,
    orderTime: last.orderTime,
    fillCount: entry.pending.length,
    isMerged: true
  }).catch(() => {});
}

async function handleNewOrder(cfg, trader, headers, raw) {
  const action = parseOrderAction(raw);
  const avgPrice = Number(raw.avgPrice || 0);
  const executedQty = Number(raw.executedQty || 0);
  const totalPnl = Number(raw.totalPnl || 0);
  const orderTime = Number(raw.orderTime || raw.orderUpdateTime || Date.now());
  const notionalUsdt = avgPrice * executedQty;

  const normalized = {
    symbol: raw.symbol || "UNKNOWN",
    baseAsset: raw.baseAsset || "",
    quoteAsset: raw.quoteAsset || "USDT",
    action,
    avgPrice,
    executedQty,
    notionalUsdt,
    totalPnl,
    orderTime,
    fillCount: 1,
    isMerged: false
  };

  const mergeSec = Math.max(0, Number(cfg.mergeWindowSec) || 0);
  if (mergeSec === 0) {
    await pushTradeEvent(cfg, trader, headers, normalized);
    return;
  }

  const burstKey = `${trader.id}|${normalized.symbol}|${action.key}`;
  const existing = burstMap.get(burstKey);

  if (!existing) {
    const timer = setTimeout(() => flushBurst(burstKey), mergeSec * 1000);
    burstMap.set(burstKey, { timer, trader, pending: [] });
    await pushTradeEvent(cfg, trader, headers, normalized);
  } else {
    existing.pending.push(normalized);
    if (existing.timer) clearTimeout(existing.timer);
    existing.timer = setTimeout(() => flushBurst(burstKey), mergeSec * 1000);
  }
}

async function pollSingleTrader(cfg, trader, { allowPush = true } = {}) {
  const { hasLogin, headers } = await getBinanceAuthHeaders();
  const list = await fetchOrderHistory(trader.id, headers);
  const state = await getState();
  const prevTraderState = state.tradersState[trader.id] || {};

  const traderRecent = list.slice(0, 6).map((item) => {
    const action = parseOrderAction(item);
    const qty = Number(item.executedQty || 0);
    const price = Number(item.avgPrice || 0);
    return {
      portfolioId: trader.id,
      traderName: trader.name,
      symbol: item.symbol || "",
      baseAsset: item.baseAsset || "",
      badge: action.badge,
      template: action.template,
      avgPrice: price,
      executedQty: qty,
      notionalUsdt: price * qty,
      totalPnl: Number(item.totalPnl || 0),
      isClose: action.isClose,
      orderTime: Number(item.orderTime || item.orderUpdateTime || 0)
    };
  });

  const isFirstBaseline = !prevTraderState.initialized;
  const seenSet = new Set(isFirstBaseline ? [] : prevTraderState.seenKeys || []);
  let highWaterMarkMs = isFirstBaseline ? 0 : prevTraderState.highWaterMarkMs || 0;

  const chronological = [...list].sort(
    (a, b) =>
      Number(a.orderTime || a.orderUpdateTime || 0) -
      Number(b.orderTime || b.orderUpdateTime || 0)
  );

  const newOrders = [];
  for (const item of chronological) {
    const fp = buildOrderFingerprint(item);
    const ts = Number(item.orderTime || item.orderUpdateTime || 0);
    if (isFirstBaseline) {
      seenSet.add(fp);
      if (ts > highWaterMarkMs) highWaterMarkMs = ts;
    } else if (!seenSet.has(fp)) {
      seenSet.add(fp);
      if (highWaterMarkMs === 0 || ts >= highWaterMarkMs - 60_000) {
        newOrders.push(item);
      }
      if (ts > highWaterMarkMs) highWaterMarkMs = ts;
    }
  }

  const nextTradersState = {
    ...state.tradersState,
    [trader.id]: {
      initialized: true,
      highWaterMarkMs,
      seenKeys: Array.from(seenSet).slice(-MAX_SEEN_KEYS),
      lastPollAt: Date.now(),
      lastError: "",
      recentOrders: traderRecent
    }
  };

  backoffUntil = 0;
  await saveState({
    tradersState: nextTradersState,
    recentOrders: buildCombinedRecentOrders(nextTradersState, cfg.traders),
    lastPollAt: Date.now(),
    lastPolledTraderName: trader.name,
    pollCount: state.pollCount + 1,
    consecutiveErrors: 0,
    lastError: "",
    alertSentForError: false,
    hasBinanceLogin: hasLogin
  });

  if (cfg.enabled) {
    await updateBadge("ON");
  }

  if (allowPush && cfg.enabled && !isFirstBaseline && newOrders.length > 0) {
    for (const order of newOrders) {
      await handleNewOrder(cfg, trader, headers, order).catch((err) => {
        console.error(`[${trader.name}] 推送单笔交易异常:`, err);
      });
    }
  }

  return { ok: true, count: list.length, newCount: newOrders.length };
}

async function handlePollError(cfg, trader, err) {
  const state = await getState();
  const errCount = state.consecutiveErrors + 1;
  let msg = err?.message || String(err);

  if (err?.isRateLimit) {
    const cooldownSec = Math.min(60, 15 * errCount);
    backoffUntil = Date.now() + cooldownSec * 1000;
    msg = `[${trader.name}] 币安接口限流（系统正忙），已自动冷却 ${cooldownSec} 秒后重试`;
  } else {
    msg = `[${trader.name}] ${msg}`;
  }

  if (err?.isWaf && cfg.autoRenewWaf && cfg.enabled) {
    await tryAutoRenewWaf(trader.id);
  }

  const alertThreshold = err?.isRateLimit ? 8 : 5;
  let alertSent = state.alertSentForError;
  if (cfg.enabled && errCount >= alertThreshold && !alertSent && cfg.feishuWebhook) {
    alertSent = true;
    await sendFeishuCard(cfg.feishuWebhook, cfg.feishuSecret, {
      config: { wide_screen_mode: true },
      header: {
        template: "red",
        title: { tag: "plain_text", content: `⚠️ 监控异常告警 | ${trader.name}` }
      },
      elements: [
        {
          tag: "markdown",
          content: `连续 **${errCount} 次** 拉取币安操作记录失败。\n**最近错误**：\`${msg}\`\n**排查建议**：请检查代理节点是否稳定，或在 Chrome 打开一次币安带单页刷新登录态。\n**时间**：${formatTimeCN(Date.now())}`
        }
      ]
    }).catch(() => {});
  }

  const prevT = state.tradersState[trader.id] || {};
  const nextTradersState = {
    ...state.tradersState,
    [trader.id]: {
      ...prevT,
      lastPollAt: Date.now(),
      lastError: msg
    }
  };

  await saveState({
    tradersState: nextTradersState,
    lastPollAt: Date.now(),
    lastPolledTraderName: trader.name,
    consecutiveErrors: errCount,
    lastError: msg,
    alertSentForError: alertSent
  });

  if (cfg.enabled && errCount >= 3) {
    await updateBadge("ERR");
  }
  return { ok: false, error: msg };
}

// 定时错峰轮询：每个周期只拉取队列中的下一个已启用博主
async function pollNextTrader({ manual = false } = {}) {
  if (isPolling) return { skipped: true };
  if (!manual && Date.now() < backoffUntil) {
    return { skipped: true, backoff: true };
  }
  isPolling = true;

  try {
    const cfg = await getConfig();
    if (!cfg.enabled && !manual) return { skipped: true };

    const activeTraders = cfg.traders.filter((t) => t.enabled);
    if (activeTraders.length === 0) {
      await saveState({ lastError: "当前没有已启用的博主，请至少勾选 1 个博主" });
      return { ok: false, error: "当前没有已启用的博主" };
    }

    const trader = activeTraders[roundRobinCursor % activeTraders.length];
    roundRobinCursor = (roundRobinCursor + 1) % activeTraders.length;

    try {
      return await pollSingleTrader(cfg, trader, { allowPush: true });
    } catch (err) {
      return await handlePollError(cfg, trader, err);
    }
  } finally {
    isPolling = false;
  }
}

// 手动刷新：按顺序温和拉取全部已启用博主（间隔 800ms 防并发限流）
async function pollAllEnabledOnce() {
  if (isPolling) return { ok: false, error: "正在同步中，请稍候" };
  isPolling = true;
  try {
    const cfg = await getConfig();
    const activeTraders = cfg.traders.filter((t) => t.enabled);
    if (activeTraders.length === 0) {
      return { ok: false, error: "没有已启用的博主" };
    }

    let okCount = 0;
    let totalOrders = 0;
    let lastErr = "";

    for (let i = 0; i < activeTraders.length; i++) {
      const trader = activeTraders[i];
      if (i > 0) await new Promise((r) => setTimeout(r, 800));
      try {
        const r = await pollSingleTrader(cfg, trader, { allowPush: cfg.enabled });
        okCount += 1;
        totalOrders += r.count || 0;
      } catch (err) {
        const er = await handlePollError(cfg, trader, err);
        lastErr = er.error;
        if (err?.isRateLimit) break;
      }
    }

    return okCount > 0
      ? { ok: true, okCount, totalTraders: activeTraders.length, count: totalOrders, warning: lastErr }
      : { ok: false, error: lastErr || "拉取失败" };
  } finally {
    isPolling = false;
  }
}

// 生命周期监听
chrome.runtime.onInstalled.addListener(async () => {
  const cfg = await getConfig();
  await chrome.storage.local.set({ config: cfg });
  await syncHeaderSpoofRule(cfg.traders[0]?.id);
  if (cfg.enabled) {
    await startMonitoring();
  } else {
    await updateBadge("OFF");
  }
});

chrome.runtime.onStartup.addListener(async () => {
  const cfg = await getConfig();
  await syncHeaderSpoofRule(cfg.traders[0]?.id);
  if (cfg.enabled) {
    await startMonitoring();
  } else {
    await updateBadge("OFF");
  }
});

chrome.alarms.onAlarm.addListener(async (alarm) => {
  if (alarm.name !== WATCHDOG_ALARM) return;
  const cfg = await getConfig();
  if (!cfg.enabled) {
    await stopMonitoring();
    return;
  }
  await ensureOffscreenAndStart(cfg.pollIntervalSec);
  await pollNextTrader({ manual: false });
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  (async () => {
    if (msg?.type === "OFFSCREEN_READY") {
      const cfg = await getConfig();
      if (cfg.enabled) {
        await chrome.runtime
          .sendMessage({
            target: "offscreen",
            type: "START_TICKER",
            intervalMs: Math.max(2000, (Number(cfg.pollIntervalSec) || 5) * 1000)
          })
          .catch(() => {});
      }
      sendResponse({ ok: true });
      return;
    }

    if (msg?.type === "OFFSCREEN_TICK") {
      await pollNextTrader({ manual: false });
      sendResponse({ ok: true });
      return;
    }

    if (msg?.type === "GET_DASHBOARD") {
      const [config, state] = await Promise.all([getConfig(), getState()]);
      sendResponse({ ok: true, config, state });
      return;
    }

    if (msg?.type === "SET_ENABLED") {
      const cfg = await getConfig();
      const nextEnabled = Boolean(msg.enabled);
      await chrome.storage.local.set({ config: { ...cfg, enabled: nextEnabled } });
      if (nextEnabled) {
        await startMonitoring();
      } else {
        await stopMonitoring();
      }
      const [config, state] = await Promise.all([getConfig(), getState()]);
      sendResponse({ ok: true, config, state });
      return;
    }

    if (msg?.type === "SAVE_CONFIG") {
      const prev = await getConfig();
      const traders = msg.config?.traders
        ? normalizeTraders(msg.config.traders)
        : prev.traders;
      const next = {
        ...prev,
        ...msg.config,
        traders,
        pollIntervalSec: Math.max(2, Number(msg.config?.pollIntervalSec) || 5),
        mergeWindowSec: Math.max(0, Number(msg.config?.mergeWindowSec ?? 15))
      };
      await chrome.storage.local.set({ config: next });
      await syncHeaderSpoofRule(next.traders[0]?.id);

      // 清理已删除博主的预览缓存
      const st = await getState();
      const validIds = new Set(next.traders.map((t) => t.id));
      const cleanedMap = {};
      for (const [k, v] of Object.entries(st.tradersState)) {
        if (validIds.has(k)) cleanedMap[k] = v;
      }
      await saveState({
        tradersState: cleanedMap,
        recentOrders: buildCombinedRecentOrders(cleanedMap, next.traders)
      });

      if (next.enabled) {
        await ensureOffscreenAndStart(next.pollIntervalSec);
      }
      const [config, state] = await Promise.all([getConfig(), getState()]);
      sendResponse({ ok: true, config, state });
      return;
    }

    if (msg?.type === "MANUAL_POLL") {
      const result = await pollAllEnabledOnce();
      const state = await getState();
      sendResponse({ ...result, state });
      return;
    }

    if (msg?.type === "TEST_FEISHU") {
      const cfg = await getConfig();
      const webhook = msg.webhook || cfg.feishuWebhook;
      const secret = msg.secret !== undefined ? msg.secret : cfg.feishuSecret;
      const activeNames = cfg.traders
        .filter((t) => t.enabled)
        .map((t) => `${t.name} (\`${t.id}\`)`)
        .join("\n- ");
      try {
        await sendFeishuCard(webhook, secret, {
          config: { wide_screen_mode: true },
          header: {
            template: "green",
            title: { tag: "plain_text", content: `✅ 飞书通知通道测试成功 (${cfg.traders.filter((t) => t.enabled).length} 个博主)` }
          },
          elements: [
            {
              tag: "markdown",
              content: `**当前监测博主**：\n- ${activeNames || "未启用任何博主"}\n**错峰请求间隔**：每 ${cfg.pollIntervalSec} 秒拉取 1 位博主\n**拆单合并窗口**：${cfg.mergeWindowSec} 秒\n**发送时间**：${formatTimeCN(Date.now())}`
            }
          ]
        });
        sendResponse({ ok: true });
      } catch (e) {
        sendResponse({ ok: false, error: e?.message || String(e) });
      }
      return;
    }
  })();
  return true;
});
