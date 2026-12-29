import React from "react";
import ReactDOM from "react-dom/client";
import App from "./App";
import { initTheme } from "./next/theme";
import { MotionRoot, applyStoredMotionPrefs } from "./next/motion";
import "./styles.css";
import "./next.css";
import "./next/redesign.css";
/* 科技版 token 必须在旧布局之后引入，才能在同等/更高优先级上接管 --n-* 别名；
   motion.css 必须在 tokens.css 之后，复用 token 并接管动效变量。 */
import "./next/tokens.css";
import "./next/motion.css";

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

  private clearCacheStorage = async () => {
    try {
      // 只清本应用 service worker 的壳缓存（public/sw.js 使用 hermes- 前缀），不按整个 origin 清空
      if (typeof caches !== "undefined" && caches?.keys) {
        const keys = await caches.keys();
        const mine = keys.filter((k) => String(k).startsWith("hermes-"));
        await Promise.allSettled(mine.map((k) => caches.delete(k)));
      }
    } catch {}
  };

  private clearCaches = () => {
    try {
      // 只清可再拉取的离线缓存（会话列表/消息缓存等派生态）；草稿、发件箱等用户未决内容一律保留，
      // 避免异常恢复把还没发出的原文/附件删掉。退出登录的隐私清理仍走 store.clearUserCaches（归档未决内容后清账号数据）。
      const drop: string[] = [];
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i);
        if (!k) continue;
        if (k.startsWith("hermes.cache.")) {
          drop.push(k);
        }
      }
      for (const k of drop) localStorage.removeItem(k);
      try {
        sessionStorage.removeItem("hermes.next.subBack");
        sessionStorage.removeItem("hermes.next.tab");
      } catch {}
    } catch {}
    // 等待 CacheStorage 删除完成后再 reload（最多等 1.5s 兜底），避免立即刷新时删除还没跑完
    let done = false;
    const finish = () => {
      if (done) return;
      done = true;
      this.reload();
    };
    const timer = setTimeout(finish, 1500);
    void this.clearCacheStorage().finally(() => {
      clearTimeout(timer);
      finish();
    });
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
      background: "var(--ah-bg, #F2F6FA)",
      color: "var(--ah-ink, #0B1520)",
      fontFamily: "system-ui, -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif",
    };
    const card: React.CSSProperties = {
      width: "100%",
      maxWidth: "420px",
      background: "var(--ah-paper, #FFFFFF)",
      border: "1px solid var(--ah-line, #D0DCE7)",
      borderRadius: "20px",
      padding: "18px 16px",
    };
    const btn: React.CSSProperties = {
      display: "block",
      width: "100%",
      marginTop: "10px",
      padding: "11px 12px",
      borderRadius: "14px",
      border: "1px solid var(--ah-line, #D0DCE7)",
      background: "var(--ah-soft, #E7EEF5)",
      color: "var(--ah-ink, #0B1520)",
      fontSize: "0.95rem",
      textAlign: "center",
      cursor: "pointer",
    };
    return (
      <div style={wrap}>
        <div style={card} role="alert">
          <div style={{ fontSize: "1.05rem", fontWeight: 600, marginBottom: "6px" }}>页面出了点问题</div>
          <div style={{ fontSize: "0.85rem", color: "var(--ah-muted, #4A5F70)", lineHeight: 1.6 }}>
            界面遇到未预期的错误，已停止渲染以免数据被进一步写坏。可以先尝试重新加载；仍不行可清缓存重载（只清离线消息/会话等可再拉取的缓存，保留草稿、发件箱原文与电脑凭据）。
          </div>
          <div
            style={{
              marginTop: "10px",
              padding: "8px 10px",
              borderRadius: "8px",
              background: "var(--ah-soft, #E7EEF5)",
              border: "1px solid var(--ah-line, #D0DCE7)",
              color: "var(--ah-danger, #AE3035)",
              fontSize: "0.78rem",
              wordBreak: "break-word",
              maxHeight: "120px",
              overflow: "auto",
            }}
          >
            {msg.slice(0, 300)}
          </div>
          <button type="button" style={{ ...btn, background: "var(--ah-primary, #0B1520)", borderColor: "var(--ah-primary, #0B1520)", color: "var(--ah-on-primary, #FFFFFF)" }} onClick={this.reload}>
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

// 先应用主题与本地动效开关再首屏渲染，避免深色模式/减动先闪一帧
applyStoredMotionPrefs();
initTheme();

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <ErrorBoundary>
      <MotionRoot>
        <App />
      </MotionRoot>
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
