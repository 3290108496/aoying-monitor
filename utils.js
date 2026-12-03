// 动态计算币安 cr00 -> csrftoken 摘要及飞书卡片构建工具

const SHIFT_AMTS = [
  7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
  5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
  4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
  6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
];

const SINE_CONSTS = Array.from({ length: 64 }, (_, i) =>
  Math.floor(Math.abs(Math.sin(i + 1)) * 4294967296) >>> 0
);

function rotl32(val, bits) {
  return ((val << bits) | (val >>> (32 - bits))) >>> 0;
}

export function hashCsrfFromCr00(input) {
  if (!input) return "d41d8cd98f00b204e9800998ecf8427e";
  const bytes = Array.from(new TextEncoder().encode(input));
  const bitLen = bytes.length * 8;
  bytes.push(0x80);
  while (bytes.length % 64 !== 56) bytes.push(0);
  const lowLen = bitLen >>> 0;
  const highLen = Math.floor(bitLen / 4294967296) >>> 0;
  for (let i = 0; i < 4; i++) bytes.push((lowLen >>> (i * 8)) & 0xff);
  for (let i = 0; i < 4; i++) bytes.push((highLen >>> (i * 8)) & 0xff);

  let h0 = 0x67452301;
  let h1 = 0xefcdab89;
  let h2 = 0x98badcfe;
  let h3 = 0x10325476;

  for (let offset = 0; offset < bytes.length; offset += 64) {
    const words = new Uint32Array(16);
    for (let j = 0; j < 16; j++) {
      const idx = offset + j * 4;
      words[j] =
        bytes[idx] |
        (bytes[idx + 1] << 8) |
        (bytes[idx + 2] << 16) |
        (bytes[idx + 3] << 24);
    }

    let a = h0, b = h1, c = h2, d = h3;
    for (let k = 0; k < 64; k++) {
      let f = 0, g = 0;
      if (k < 16) {
        f = (b & c) | (~b & d);
        g = k;
      } else if (k < 32) {
        f = (d & b) | (~d & c);
        g = (5 * k + 1) % 16;
      } else if (k < 48) {
        f = b ^ c ^ d;
        g = (3 * k + 5) % 16;
      } else {
        f = c ^ (b | ~d);
        g = (7 * k) % 16;
      }
      const nextD = d;
      d = c;
      c = b;
      const sum = (a + f + SINE_CONSTS[k] + words[g]) >>> 0;
      b = (b + rotl32(sum, SHIFT_AMTS[k])) >>> 0;
      a = nextD;
    }

    h0 = (h0 + a) >>> 0;
    h1 = (h1 + b) >>> 0;
    h2 = (h2 + c) >>> 0;
    h3 = (h3 + d) >>> 0;
  }

  return [h0, h1, h2, h3]
    .map((word) =>
      [0, 8, 16, 24]
        .map((shift) => ((word >>> shift) & 0xff).toString(16).padStart(2, "0"))
        .join("")
    )
    .join("");
}

export function buildOrderFingerprint(item) {
  const ts = item.orderTime || item.orderUpdateTime || 0;
  const sym = item.symbol || "";
  const side = item.side || "";
  const posSide = item.positionSide || "";
  const qty = Number(item.executedQty || 0).toFixed(6);
  const price = Number(item.avgPrice || 0).toFixed(6);
  const pnl = Number(item.totalPnl || 0).toFixed(4);
  return `${ts}|${sym}|${side}|${posSide}|${qty}|${price}|${pnl}`;
}

export function parseOrderAction(item) {
  const side = String(item.side || "").toUpperCase();
  const posSide = String(item.positionSide || "BOTH").toUpperCase();
  const pnl = Number(item.totalPnl || 0);

  if (posSide === "LONG") {
    if (side === "BUY") {
      return { key: "OPEN_LONG", badge: "开多", detail: "买入开多", isClose: false, template: "green" };
    }
    return {
      key: "CLOSE_LONG",
      badge: "平多",
      detail: "卖出平多",
      isClose: true,
      template: pnl >= 0 ? "blue" : "red"
    };
  }

  if (posSide === "SHORT") {
    if (side === "SELL") {
      return { key: "OPEN_SHORT", badge: "开空", detail: "卖出开空", isClose: false, template: "orange" };
    }
    return {
      key: "CLOSE_SHORT",
      badge: "平空",
      detail: "买入平空",
      isClose: true,
      template: pnl >= 0 ? "blue" : "red"
    };
  }

  // 单向持仓模式 (BOTH)：依据已实现盈亏是否非零区分开仓与平仓
  if (Math.abs(pnl) > 1e-9) {
    return side === "SELL"
      ? { key: "CLOSE_LONG", badge: "平多", detail: "卖出平多", isClose: true, template: pnl >= 0 ? "blue" : "red" }
      : { key: "CLOSE_SHORT", badge: "平空", detail: "买入平空", isClose: true, template: pnl >= 0 ? "blue" : "red" };
  }
  return side === "BUY"
    ? { key: "OPEN_LONG", badge: "买入", detail: "买入(单向)", isClose: false, template: "green" }
    : { key: "OPEN_SHORT", badge: "卖出", detail: "卖出(单向)", isClose: false, template: "orange" };
}

export function formatTimeCN(ms) {
  if (!ms) return "-";
  const d = new Date(Number(ms));
  const pad = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

export function formatNum(val, maxDecimals = 5) {
  const num = Number(val || 0);
  if (!Number.isFinite(num)) return "0";
  return num.toLocaleString("en-US", {
    minimumFractionDigits: 0,
    maximumFractionDigits: maxDecimals
  });
}

async function computeFeishuSign(timestampSec, secret) {
  const stringToSign = `${timestampSec}\n${secret}`;
  const keyData = new TextEncoder().encode(stringToSign);
  const cryptoKey = await crypto.subtle.importKey(
    "raw",
    keyData,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  // 飞书自定义机器人签名规范：以 "timestamp\nsecret" 作为 HMAC Key，对空消息签名后转 Base64
  const sigBuf = await crypto.subtle.sign("HMAC", cryptoKey, new Uint8Array(0));
  const bytes = new Uint8Array(sigBuf);
  let binary = "";
  for (let i = 0; i < bytes.byteLength; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary);
}

export async function sendFeishuCard(webhookUrl, secret, cardPayload) {
  if (!webhookUrl) {
    throw new Error("未配置飞书 Webhook 地址");
  }
  const body = {
    msg_type: "interactive",
    card: cardPayload
  };
  if (secret && secret.trim()) {
    const ts = String(Math.floor(Date.now() / 1000));
    body.timestamp = ts;
    body.sign = await computeFeishuSign(ts, secret.trim());
  }

  const resp = await fetch(webhookUrl.trim(), {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  });
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok || (data.code !== undefined && data.code !== 0)) {
    throw new Error(`飞书推送失败: ${data.msg || resp.statusText || resp.status}`);
  }
  return data;
}

export function buildTradeFeishuCard({
  traderName,
  portfolioId,
  symbol,
  baseAsset,
  quoteAsset,
  action,
  avgPrice,
  executedQty,
  notionalUsdt,
  totalPnl,
  orderTime,
  fillCount = 1,
  isMerged = false,
  positionSnapshot = null
}) {
  const assetUnit = baseAsset || symbol.replace(/USDT$/i, "");
  const quoteUnit = quoteAsset || "USDT";
  const pageUrl = `https://www.binance.com/zh-CN/copy-trading/lead-details/${portfolioId}`;

  const titlePrefix = isMerged ? `📦 拆单汇总 (${fillCount}笔)` : `⚡ 实时异动`;
  const pnlSign = totalPnl > 0 ? "+" : "";
  const pnlText = action.isClose
    ? `\n**已实现盈亏**：${totalPnl >= 0 ? "🟢" : "🔴"} **${pnlSign}${formatNum(totalPnl, 4)} ${quoteUnit}**`
    : "";

  let posLine = "\n**操作后持仓**：暂无同向持仓（已清仓或未公开）";
  if (positionSnapshot) {
    const posAmt = Math.abs(Number(positionSnapshot.positionAmount || 0));
    if (posAmt > 0) {
      const entry = formatNum(positionSnapshot.entryPrice, 5);
      const lev = positionSnapshot.leverage ? `${positionSnapshot.leverage}x` : "-";
      const upnl = Number(positionSnapshot.unrealizedProfit || 0);
      posLine = `\n**当前剩余持仓**：${formatNum(posAmt, 4)} ${assetUnit} | 均价 ${entry} | 杠杆 ${lev} | 浮盈 ${upnl >= 0 ? "+" : ""}${formatNum(upnl, 2)} U`;
    }
  }

  const contentMd = [
    `**动作类型**：**【${action.badge}】** ${action.detail} \`${symbol}\` 永续合约`,
    `**成交均价**：**${formatNum(avgPrice, 6)} ${quoteUnit}**`,
    `**成交数量**：${formatNum(executedQty, 4)} ${assetUnit}`,
    `**成交总值**：**${formatNum(notionalUsdt, 2)} ${quoteUnit}**${pnlText}${posLine}`,
    `**成交时间**：${formatTimeCN(orderTime)}`
  ].join("\n");

  return {
    config: { wide_screen_mode: true },
    header: {
      template: action.template,
      title: {
        tag: "plain_text",
        content: `${titlePrefix} | ${traderName} · ${action.badge} ${symbol}`
      }
    },
    elements: [
      {
        tag: "markdown",
        content: contentMd
      },
      {
        tag: "action",
        actions: [
          {
            tag: "button",
            text: { tag: "plain_text", content: "直达币安带单主页" },
            type: "primary",
            url: pageUrl
          }
        ]
      }
    ]
  };
}
