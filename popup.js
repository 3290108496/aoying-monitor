import { formatNum, formatTimeCN } from "./utils.js";

const el = (id) => document.getElementById(id);

let currentEnabled = false;
let currentTraders = [];
let currentTradersState = {};

function extractPortfolioId(raw) {
  const str = String(raw || "").trim();
  const urlMatch = str.match(/lead-details\/(\d{8,25})/i);
  if (urlMatch) return urlMatch[1];
  const digits = str.match(/\b(\d{8,25})\b/);
  return digits ? digits[1] : "";
}

function showToast(msg, isErr = false) {
  const node = el("toast");
  node.textContent = msg;
  node.className = isErr ? "toast err" : "toast";
  if (msg) {
    setTimeout(() => {
      if (node.textContent === msg) node.textContent = "";
    }, 3500);
  }
}

function renderTradersList() {
  const listEl = el("tradersList");
  listEl.innerHTML = "";

  const activeCount = currentTraders.filter((t) => t.enabled).length;
  el("activeCount").textContent = String(activeCount);
  el("totalCount").textContent = String(currentTraders.length);

  const stepSec = Math.max(2, Number(el("pollIntervalSec").value) || 5);
  const fullCycle = activeCount > 0 ? activeCount * stepSec : 0;
  el("cycleHint").textContent =
    activeCount > 0 ? `约每 ${fullCycle}s 轮巡一轮` : "未启用任何博主";

  for (const trader of currentTraders) {
    const li = document.createElement("li");
    li.className = trader.enabled ? "trader-row" : "trader-row disabled";

    const left = document.createElement("label");
    left.className = "trader-left";

    const cb = document.createElement("input");
    cb.type = "checkbox";
    cb.checked = Boolean(trader.enabled);
    cb.addEventListener("change", async () => {
      trader.enabled = cb.checked;
      await persistCurrentConfig(
        cb.checked ? `已启用监测：${trader.name}` : `已暂停监测：${trader.name}`
      );
    });

    const info = document.createElement("div");
    info.className = "trader-info";
    const nameEl = document.createElement("span");
    nameEl.className = "trader-name";
    nameEl.textContent = trader.name;

    const tState = currentTradersState[trader.id];
    const idEl = document.createElement("span");
    idEl.className = "trader-id";
    const syncedText = tState?.lastPollAt
      ? ` · ${formatTimeCN(tState.lastPollAt).slice(11)}`
      : "";
    idEl.textContent = `${trader.id}${syncedText}`;
    info.append(nameEl, idEl);

    left.append(cb, info);

    const ops = document.createElement("div");
    ops.className = "trader-ops";

    const link = document.createElement("a");
    link.className = "trader-link";
    link.href = `https://www.binance.com/zh-CN/copy-trading/lead-details/${trader.id}`;
    link.target = "_blank";
    link.rel = "noreferrer";
    link.textContent = "主页↗";

    const del = document.createElement("button");
    del.type = "button";
    del.className = "trader-del";
    del.title = "移除该博主";
    del.textContent = "×";
    del.addEventListener("click", async () => {
      if (currentTraders.length <= 1) {
        showToast("至少保留 1 位博主（可先取消勾选暂停）", true);
        return;
      }
      currentTraders = currentTraders.filter((x) => x.id !== trader.id);
      await persistCurrentConfig(`已移除：${trader.name}`);
    });

    ops.append(link, del);
    li.append(left, ops);
    listEl.appendChild(li);
  }
}

function renderStatus(config, state) {
  currentEnabled = Boolean(config.enabled);
  currentTraders = Array.isArray(config.traders) ? config.traders.map((t) => ({ ...t })) : [];
  currentTradersState = state.tradersState || {};

  const toggleBtn = el("toggleBtn");
  const toggleText = el("toggleText");
  const statusDot = el("statusDot");
  const subStatus = el("subStatus");
  const loginBadge = el("loginBadge");

  const activeCount = currentTraders.filter((t) => t.enabled).length;

  if (currentEnabled) {
    toggleBtn.className = "master-btn btn-on";
    toggleBtn.querySelector(".btn-icon").textContent = "■";
    toggleText.textContent = "运行中 · 点击一键关闭";
    if (state.consecutiveErrors >= 3) {
      statusDot.className = "dot dot-err";
      subStatus.textContent = "连接异常，请查看下方错误";
    } else {
      statusDot.className = "dot dot-on";
      subStatus.textContent = `后台轮巡 ${activeCount} 位博主（每 ${config.pollIntervalSec}s 拉 1 位）`;
    }
  } else {
    toggleBtn.className = "master-btn btn-off";
    toggleBtn.querySelector(".btn-icon").textContent = "▶";
    toggleText.textContent = "一键开启监测";
    statusDot.className = "dot dot-off";
    subStatus.textContent = "已停止（零后台网络请求）";
  }

  if (state.hasBinanceLogin) {
    loginBadge.className = "pill pill-ok";
    loginBadge.textContent = "已同步币安登录态";
  } else {
    loginBadge.className = "pill pill-muted";
    loginBadge.textContent = "公开免登模式";
  }

  el("lastPollTime").textContent = state.lastPollAt
    ? formatTimeCN(state.lastPollAt).slice(11)
    : "-";
  el("pollCount").textContent = String(state.pollCount || 0);
  el("errorCount").textContent = String(state.consecutiveErrors || 0);
  el("lastPolledTag").textContent = state.lastPolledTraderName
    ? `刚查: ${state.lastPolledTraderName}`
    : "-";

  const errBanner = el("errorBanner");
  if (state.lastError) {
    errBanner.textContent = `最近提示：${state.lastError}`;
    errBanner.classList.remove("hidden");
  } else {
    errBanner.classList.add("hidden");
  }

  renderTradersList();
  renderOrders(state.recentOrders || []);
}

function renderOrders(orders) {
  const listEl = el("ordersList");
  listEl.innerHTML = "";
  if (!orders.length) {
    const li = document.createElement("li");
    li.className = "empty";
    li.textContent = "暂无数据，点击「全部拉取」或一键开启监测";
    listEl.appendChild(li);
    return;
  }

  for (const o of orders) {
    const li = document.createElement("li");
    li.className = "order-item";

    const top = document.createElement("div");
    top.className = "order-top";

    const left = document.createElement("div");
    const who = document.createElement("span");
    who.className = "trader-badge";
    who.textContent = o.traderName || "博主";

    const tag = document.createElement("span");
    tag.className = `tag tag-${o.template || "blue"}`;
    tag.textContent = o.badge;

    const sym = document.createElement("strong");
    sym.textContent = o.symbol;
    left.append(who, tag, sym);

    const time = document.createElement("span");
    time.className = "order-meta";
    time.textContent = formatTimeCN(o.orderTime).slice(5);
    top.append(left, time);

    const meta = document.createElement("div");
    meta.className = "order-meta";
    meta.textContent = `均价 ${formatNum(o.avgPrice, 5)} | 数量 ${formatNum(o.executedQty, 4)} | 总额 ${formatNum(o.notionalUsdt, 1)} U`;

    li.append(top, meta);

    if (o.isClose) {
      const pnlEl = document.createElement("div");
      pnlEl.className = o.totalPnl >= 0 ? "pnl-pos" : "pnl-neg";
      pnlEl.textContent = `已实现盈亏：${o.totalPnl >= 0 ? "+" : ""}${formatNum(o.totalPnl, 2)} USDT`;
      li.appendChild(pnlEl);
    }

    listEl.appendChild(li);
  }
}

function fillForm(config) {
  el("feishuWebhook").value = config.feishuWebhook || "";
  el("feishuSecret").value = config.feishuSecret || "";
  el("pollIntervalSec").value = String(config.pollIntervalSec ?? 5);
  el("mergeWindowSec").value = String(config.mergeWindowSec ?? 15);
  el("autoRenewWaf").checked = Boolean(config.autoRenewWaf);
}

function readFormConfig() {
  return {
    traders: currentTraders,
    feishuWebhook: el("feishuWebhook").value.trim(),
    feishuSecret: el("feishuSecret").value.trim(),
    pollIntervalSec: Math.max(2, Number(el("pollIntervalSec").value) || 5),
    mergeWindowSec: Math.max(0, Number(el("mergeWindowSec").value) || 0),
    autoRenewWaf: el("autoRenewWaf").checked
  };
}

async function persistCurrentConfig(successMsg) {
  const cfg = readFormConfig();
  const res = await chrome.runtime.sendMessage({ type: "SAVE_CONFIG", config: cfg });
  if (res?.ok) {
    renderStatus(res.config, res.state);
    if (successMsg) showToast(successMsg);
  }
}

async function refreshDashboard(fillInputs = false) {
  const res = await chrome.runtime.sendMessage({ type: "GET_DASHBOARD" });
  if (res?.ok) {
    if (fillInputs) fillForm(res.config);
    renderStatus(res.config, res.state);
  }
}

el("addTraderBtn").addEventListener("click", async () => {
  const rawInput = el("newTraderId").value.trim();
  const id = extractPortfolioId(rawInput);
  if (!id) {
    showToast("请输入有效的带单链接或 10~25 位 Portfolio ID", true);
    el("newTraderId").focus();
    return;
  }
  if (currentTraders.some((t) => t.id === id)) {
    showToast("该博主已在列表中", true);
    return;
  }
  const name = el("newTraderName").value.trim() || `博主_${id.slice(-4)}`;
  currentTraders.push({ id, name, enabled: true });
  el("newTraderName").value = "";
  el("newTraderId").value = "";
  await persistCurrentConfig(`已添加博主：${name}（首次同步自动建基线）`);
});

el("pollIntervalSec").addEventListener("input", renderTradersList);

el("toggleBtn").addEventListener("click", async () => {
  const cfg = readFormConfig();
  if (!currentEnabled && !cfg.feishuWebhook) {
    showToast("请先填写飞书 Webhook 地址再开启", true);
    el("feishuWebhook").focus();
    return;
  }
  if (!currentEnabled && !cfg.traders.some((t) => t.enabled)) {
    showToast("请至少勾选开启 1 位博主", true);
    return;
  }
  await chrome.runtime.sendMessage({ type: "SAVE_CONFIG", config: cfg });
  const res = await chrome.runtime.sendMessage({
    type: "SET_ENABLED",
    enabled: !currentEnabled
  });
  if (res?.ok) {
    renderStatus(res.config, res.state);
    showToast(res.config.enabled ? "已开启多博主后台实时监测" : "已关闭监测");
  }
});

el("configForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  await persistCurrentConfig("配置已保存");
});

el("testFeishuBtn").addEventListener("click", async () => {
  const cfg = readFormConfig();
  if (!cfg.feishuWebhook) {
    showToast("请先填入飞书 Webhook 地址", true);
    return;
  }
  showToast("正在发送测试卡片...");
  await chrome.runtime.sendMessage({ type: "SAVE_CONFIG", config: cfg });
  const res = await chrome.runtime.sendMessage({
    type: "TEST_FEISHU",
    webhook: cfg.feishuWebhook,
    secret: cfg.feishuSecret
  });
  if (res?.ok) {
    showToast("测试卡片已送达飞书群！");
  } else {
    showToast(res?.error || "飞书推送失败", true);
  }
});

el("manualPollBtn").addEventListener("click", async () => {
  const cfg = readFormConfig();
  await chrome.runtime.sendMessage({ type: "SAVE_CONFIG", config: cfg });
  showToast("正在依次拉取所有开启博主的最新操作...");
  const res = await chrome.runtime.sendMessage({ type: "MANUAL_POLL" });
  if (res?.ok) {
    const warn = res.warning ? `（部分提示：${res.warning}）` : "";
    showToast(`拉取完成：${res.okCount}/${res.totalTraders} 位成功，共 ${res.count} 条${warn}`);
  } else {
    showToast(res?.error || "拉取失败", true);
  }
  await refreshDashboard(false);
});

refreshDashboard(true);
setInterval(() => refreshDashboard(false), 2000);
