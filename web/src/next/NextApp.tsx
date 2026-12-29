import { useEffect, useState, type CSSProperties } from "react";
import { useStore, collectPendingRequests } from "../store";
import { Icon, ToastHost } from "./ui";
import { initTheme } from "./theme";
import SessionsScreen from "./SessionsScreen";
import ChatScreen from "./ChatScreen";
import ShareSheet from "./ShareSheet";
import { Onboarding, SettingsTab, TodoScreen, WorkbenchScreen } from "./OtherScreens";
import { clearSub } from "./nav";

type Tab = "sessions" | "todo" | "workbench" | "settings";
const TABS: { key: Tab; label: string; icon: string }[] = [
  { key: "sessions", label: "会话", icon: "chat" },
  { key: "todo", label: "待办", icon: "inbox" },
  { key: "workbench", label: "工作台", icon: "grid" },
  { key: "settings", label: "设置", icon: "settings" },
];

function readTab(): Tab {
  try {
    const t = sessionStorage.getItem("hermes.next.tab");
    if (t === "sessions" || t === "todo" || t === "workbench" || t === "settings") return t;
  } catch {}
  return "sessions";
}

export default function NextApp() {
  const servers = useStore((s) => s.servers);
  const setScreen = useStore((s) => s.setScreen);
  const approvals = useStore((s) => s.approvals);
  const pendingInbox = useStore((s) => s.pendingInbox);
  const pendingCount = collectPendingRequests(approvals, pendingInbox).length;
  const sessionId = useStore((s) => s.sessionId);
  const status = useStore((s) => s.status);
  const refreshInbox = useStore((s) => s.refreshInbox);
  useEffect(() => {
    if (status !== "online") return;
    void refreshInbox();
    const timer = window.setInterval(() => {
      if (typeof document !== "undefined" && document.visibilityState !== "visible") return;
      void useStore.getState().refreshInbox();
    }, 30000);
    return () => window.clearInterval(timer);
  }, [status, refreshInbox]);
  const draftIncoming = useStore((s) => s.draftIncoming);
  const setDraftIncoming = useStore((s) => s.setDraftIncoming);
  const pendingShare = useStore((s) => s.pendingShare);
  const setPendingShare = useStore((s) => s.setPendingShare);

  const [tab, setTabState] = useState<Tab>(() => readTab());
  const [view, setView] = useState<"root" | "chat">(() => {
    // 从对话页进「Git 改动」等二级页再返回时，回到对话而不是会话列表。
    // 标记一次性（读后即删），不做 5 分钟过期：停留多久返回都回对话页
    try {
      const raw = sessionStorage.getItem("hermes.next.fromChat");
      if (raw !== null) {
        sessionStorage.removeItem("hermes.next.fromChat");
        return "chat";
      }
    } catch {}
    return "root";
  });
  const [share, setShare] = useState<{ shareId: string; text: string } | null>(() => {
    try {
      const rawV2 = sessionStorage.getItem("hermes.pendingShareV2");
      if (rawV2) {
        sessionStorage.removeItem("hermes.pendingShareV2");
        const p = JSON.parse(rawV2);
        if (p && typeof p.text === "string" && p.text.trim() && typeof p.shareId === "string" && p.shareId.trim()) {
          return { shareId: p.shareId.trim(), text: p.text };
        }
      }
      const t = sessionStorage.getItem("hermes.pendingShare") || "";
      if (t) {
        sessionStorage.removeItem("hermes.pendingShare");
        return { shareId: "", text: t };
      }
    } catch {}
    return null;
  });
  const [chatNonce, setChatNonce] = useState(0);

  const setTab = (t: Tab) => {
    setTabState(t);
    try {
      sessionStorage.setItem("hermes.next.tab", t);
    } catch {}
  };

  useEffect(() => {
    initTheme();
    document.documentElement.dataset.ui = "next";
    return () => {
      delete document.documentElement.dataset.ui;
    };
  }, []);

  // 系统分享 V2（__hermesShareV2 / 冷启动 sessionStorage）：带 shareId 进入分享面板
  useEffect(() => {
    if (pendingShare) {
      setShare({ shareId: pendingShare.shareId || "", text: pendingShare.text });
      setPendingShare(null);
      try {
        sessionStorage.removeItem("hermes.pendingShareV2");
      } catch {}
    }
  }, [pendingShare, setPendingShare]);

  // 系统分享（旧文本桥 / __hermesShare）：先收进分享面板，选好电脑和会话再进草稿
  useEffect(() => {
    if (draftIncoming) {
      setShare({ shareId: "", text: draftIncoming });
      setDraftIncoming("");
      try {
        sessionStorage.removeItem("hermes.pendingShare");
      } catch {}
    }
  }, [draftIncoming, setDraftIncoming]);

  // 冷启动分享：native 的 pendingShare 要等 App 的 __hermesShare/__hermesShareV2 和 servers 都就绪后再取，
  // 否则 getPendingShare() 清空后消费者还没接上，冷启动分享会丢。
  useEffect(() => {
    if (servers.length === 0) return;
    let cancelled = false;
    let tries = 0;
    const take = () => {
      if (cancelled) return;
      try {
        const w = window as any;
        // 必须等入口就绪再取：native 旧桥 getPendingShare 会清空，先取后判会丢分享。
        if (typeof w.__hermesShare !== "function" || typeof w.__hermesShareV2 !== "function") {
          if (++tries <= 20) setTimeout(take, 100);
          return;
        }
        const n = w.HermesNative;
        if (n && typeof n.getPendingShareV2 === "function") {
          const raw = n.getPendingShareV2();
          if (raw) {
            const p = typeof raw === "string" ? (() => { try { return JSON.parse(raw); } catch { return null; } })() : raw;
            if (p && typeof p.shareId === "string" && typeof p.text === "string") {
              w.__hermesShareV2(p);
              return;
            }
          }
        }
        const pending = n && typeof n.getPendingShare === "function" ? n.getPendingShare() : "";
        if (pending) w.__hermesShare(pending);
      } catch {}
    };
    take();
    return () => {
      cancelled = true;
    };
  }, [servers.length]);

  // 新会话被打开（列表、通知深链、分享确认后的 openSession）时自动进入对话页
  useEffect(() => {
    const unsub = useStore.subscribe((s, prev) => {
      if (s.sessionId && s.sessionId !== prev.sessionId) {
        setView("chat");
      }
    });
    return unsub;
  }, []);

  const openChat = () => setView("chat");
  const backToRoot = () => setView("root");

  const finishShare = () => {
    setShare(null);
    setTab("sessions");
    setView("chat");
    setChatNonce((n) => n + 1);
  };

  const closeShare = () => setShare(null);

  const shareSheet = share ? (
    <ShareSheet shareId={share.shareId} text={share.text} onClose={closeShare} onReady={finishShare} />
  ) : null;

  if (servers.length === 0 && status !== "connecting") {
    return (
      <div className="n-app">
        <Onboarding
          onAdd={() => {
            clearSub();
            setScreen("servers");
          }}
        />
        <ToastHost />
      </div>
    );
  }

  if (view === "chat") {
    return (
      <div className="n-app">
        <ChatScreen key={chatNonce} onBack={backToRoot} />
        {shareSheet}
        <ToastHost />
      </div>
    );
  }

  return (
    <div className="n-app">
      {tab === "sessions" && (
        <SessionsScreen
          onOpenChat={() => {
            setTab("sessions");
            openChat();
          }}
        />
      )}
      {tab === "todo" && <TodoScreen onGoChat={openChat} />}
      {tab === "workbench" && <WorkbenchScreen />}
      {tab === "settings" && <SettingsTab />}

      <nav className="n-tabbar" aria-label="主导航" style={{ "--n-tab-i": TABS.findIndex((x) => x.key === tab) } as CSSProperties}>
        {TABS.map((t) => {
          const on = tab === t.key;
          return (
            <button
              type="button"
              key={t.key}
              className={"n-tab" + (on ? " on" : "")}
              aria-current={on ? "page" : undefined}
              aria-label={t.key === "todo" && pendingCount > 0 ? `${t.label}，${pendingCount} 项待处理` : undefined}
              onClick={() => {
                if (t.key === "sessions" && tab === "sessions") {
                  // 再点一次回顶部
                  document.querySelector(".n-sess-scroll")?.scrollTo({ top: 0, behavior: "smooth" });
                }
                setTab(t.key);
              }}
            >
              <span className="n-tab-ic">
                <Icon name={t.icon} size={22} />
                {t.key === "todo" && pendingCount > 0 && (
                  <span className="n-tab-badge" aria-hidden="true">
                    {pendingCount > 99 ? "99+" : pendingCount}
                  </span>
                )}
              </span>
              <span className="n-tab-label">{t.label}</span>
            </button>
          );
        })}
      </nav>
      {shareSheet}
      <ToastHost />
      <span hidden>{sessionId}</span>
    </div>
  );
}
