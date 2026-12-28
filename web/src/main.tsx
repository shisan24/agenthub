import React from "react";
import ReactDOM from "react-dom/client";
import App from "./App";
import { initTheme } from "./next/theme";
import "./styles.css";
import "./next.css";
import "./next/redesign.css";

/* 白屏兜底：渲染/运行时未捕获异常时给出可操作的中文恢复界面，而不是一片空白 */
class ErrorBoundary extends React.Component<
  { children: React.ReactNode },
  { error: Error | null }
> {
  state: { error: Error | null } = { error: null };

  static getDerivedStateFromError(error: Error) {
    return { error };
  }

  componentDidCatch(error: Error, info: React.ErrorInfo) {
    try {
      console.error("[hermes] 界面异常：", error, info?.componentStack || "");
    } catch {}
  }

  private reload = () => {
    try {
      location.reload();
    } catch {}
  };

  private clearCaches = () => {
    try {
      // 只清草稿/离线缓存/发件箱等派生态，保留服务器配置与凭据
      const drop: string[] = [];
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i);
        if (!k) continue;
        if (
          k.startsWith("hermes.ndraft.") ||
          k.startsWith("hermes.draft.") ||
          k.startsWith("hermes.cache.") ||
          k.startsWith("hermes.outbox.")
        ) {
          drop.push(k);
        }
      }
      for (const k of drop) localStorage.removeItem(k);
      try {
        sessionStorage.removeItem("hermes.next.subBack");
        sessionStorage.removeItem("hermes.next.tab");
      } catch {}
    } catch {}
    try {
      if (typeof caches !== "undefined" && caches?.keys) {
        caches.keys().then((keys) => keys.forEach((k) => caches.delete(k).catch(() => {}))).catch(() => {});
      }
    } catch {}
    this.reload();
  };

  render() {
    if (!this.state.error) return this.props.children;
    const msg = String(this.state.error?.message || this.state.error || "未知错误");
    const wrap: React.CSSProperties = {
      minHeight: "100vh",
      display: "flex",
      alignItems: "center",
      justifyContent: "center",
      padding: "24px",
      background: "#111",
      color: "#eee",
      fontFamily: "system-ui, -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif",
    };
    const card: React.CSSProperties = {
      width: "100%",
      maxWidth: "420px",
      background: "#1b1b1b",
      border: "1px solid #333",
      borderRadius: "14px",
      padding: "18px 16px",
    };
    const btn: React.CSSProperties = {
      display: "block",
      width: "100%",
      marginTop: "10px",
      padding: "11px 12px",
      borderRadius: "10px",
      border: "1px solid #3a3a3a",
      background: "#262626",
      color: "#f2f2f2",
      fontSize: "0.95rem",
      textAlign: "center",
      cursor: "pointer",
    };
    return (
      <div style={wrap}>
        <div style={card} role="alert">
          <div style={{ fontSize: "1.05rem", fontWeight: 600, marginBottom: "6px" }}>页面出了点问题</div>
          <div style={{ fontSize: "0.85rem", color: "#aaa", lineHeight: 1.6 }}>
            界面遇到未预期的错误，已停止渲染以免数据被进一步写坏。可以先尝试重新加载；仍不行可清缓存重载。
          </div>
          <div
            style={{
              marginTop: "10px",
              padding: "8px 10px",
              borderRadius: "8px",
              background: "#141414",
              border: "1px solid #2e2e2e",
              color: "#e08a8a",
              fontSize: "0.78rem",
              wordBreak: "break-word",
              maxHeight: "120px",
              overflow: "auto",
            }}
          >
            {msg.slice(0, 300)}
          </div>
          <button type="button" style={{ ...btn, background: "#2f6fed", borderColor: "#2f6fed" }} onClick={this.reload}>
            重新加载
          </button>
          <button type="button" style={btn} onClick={this.clearCaches}>
            清缓存后重载
          </button>
        </div>
      </div>
    );
  }
}

// 先应用主题再首屏渲染，避免深色模式先闪一帧浅色
initTheme();

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <ErrorBoundary>
      <App />
    </ErrorBoundary>
  </React.StrictMode>
);

// PWA：注册 service worker（仅 https/localhost 生效；局域网 http 会被浏览器拒，静默跳过）
if ("serviceWorker" in navigator) {
  window.addEventListener("load", () => {
    navigator.serviceWorker.register("/sw.js").catch(() => {});
  });
}

// 键盘弹起时让 .app 跟着可视区高度缩（dvh 在部分浏览器不随键盘变化）
let appHeightRaf = 0;
let lastAppH = -1;
const setAppH = () => {
  if (appHeightRaf) return;
  appHeightRaf = requestAnimationFrame(() => {
    appHeightRaf = 0;
    const h = Math.round((window as any).visualViewport?.height || window.innerHeight);
    if (h <= 0 || h === lastAppH) return;
    lastAppH = h;
    document.documentElement.style.setProperty("--app-h", h + "px");
  });
};
window.addEventListener("resize", setAppH);
(window as any).visualViewport?.addEventListener("resize", setAppH);
setAppH();

// 新 service worker 接管后不自动刷新：只标记「网页已更新」，由用户在设置里保存工作后手动重载
let controlled = !!navigator.serviceWorker?.controller;
navigator.serviceWorker?.addEventListener("controllerchange", () => {
  const now = !!navigator.serviceWorker?.controller;
  if (controlled && now) {
    document.documentElement.dataset.webUpdate = "ready";
    window.dispatchEvent(new Event("agenthub:web-update"));
  }
  controlled = now;
});
