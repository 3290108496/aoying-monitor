// 利用内联 Web Worker 驱动高精度秒级轮询，绕过后台定时器节流与 MV3 30s 休眠
let worker = null;

function startTicker(intervalMs) {
  stopTicker();
  const safeMs = Math.max(2000, Number(intervalMs) || 5000);
  // 加入 0~1200ms 随机抖动，避免固定整秒节拍触发币安风控限流
  const code = `
    const base = ${safeMs};
    function schedule() {
      const jitter = Math.floor(Math.random() * 1200);
      setTimeout(() => {
        postMessage("TICK");
        schedule();
      }, base + jitter);
    }
    schedule();
  `;
  const blob = new Blob([code], { type: "application/javascript" });
  const url = URL.createObjectURL(blob);
  worker = new Worker(url);
  worker.onmessage = () => {
    chrome.runtime.sendMessage({ type: "OFFSCREEN_TICK" }).catch(() => {});
  };
}

function stopTicker() {
  if (worker) {
    worker.terminate();
    worker = null;
  }
}

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg?.target !== "offscreen") return false;
  if (msg.type === "START_TICKER") {
    startTicker(msg.intervalMs);
    sendResponse({ ok: true });
  } else if (msg.type === "STOP_TICKER") {
    stopTicker();
    sendResponse({ ok: true });
  }
  return false;
});

// 离屏文档就绪后主动向 Service Worker 拉取一次当前周期配置
chrome.runtime.sendMessage({ type: "OFFSCREEN_READY" }).catch(() => {});
