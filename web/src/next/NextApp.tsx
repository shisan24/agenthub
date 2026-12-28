import { useEffect, useState, type CSSProperties } from "react";
import { useStore, collectPendingRequests } from "../store";
import { Icon, ToastHost } from "./ui";
import { initTheme } from "./theme";
import SessionsScreen from "./SessionsScreen";
import ChatScreen from "./ChatScreen";
import ShareSheet from "./ShareSheet";
import { Onboarding, SettingsTab, TodoScreen, WorkbenchScreen } from "./OtherScreens";
import { clearSub } from "./nav";
import { useMobileGestures } from "./gestures";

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
  useMobileGestures();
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
  const [shareText, setShareTextState] = useState(() => {
    try {
      const t = sessionStorage.getItem("hermes.pendingShare") || "";
      if (t) sessionStorage.removeItem("hermes.pendingShare");
      return t;
    } catch {
      return "";
    }
  });
  const setShareText = (t: string) => setShareTextState(t);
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

  // 系统分享（Android 壳 / __hermesShare）：先收进分享面板，选好电脑和会话再进草稿
  useEffect(() => {
    if (draftIncoming) {
      setShareText(draftIncoming);
      setDraftIncoming("");
      try {
        sessionStorage.removeItem("hermes.pendingShare");
      } catch {}
    }
  }, [draftIncoming, setDraftIncoming]);

  // 冷启动分享：native 的 pendingShare 要等 App 的 __hermesShare 和 servers 都就绪后再取，
  // 否则 getPendingShare() 清空后 draftIncoming 还没被 NextApp 消费，冷启动分享会丢。
  useEffect(() => {
    if (servers.length === 0) return;
    let cancelled = false;
    let tries = 0;
    const take = () => {
      if (cancelled) return;
      try {
        const w = window as any;
        // 必须等 __hermesShare 就绪再取：native getPendingShare 会清空，先取后判会丢分享。
        if (typeof w.__hermesShare !== "function") {
          if (++tries <= 20) setTimeout(take, 100);
          return;
        }
        const n = w.HermesNative;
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
    setShareText("");
    setTab("sessions");
    setView("chat");
    setChatNonce((n) => n + 1);
  };

  const shareSheet = shareText ? (
    <ShareSheet text={shareText} onClose={() => setShareText("")} onReady={finishShare} />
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
                  <span className="n-tab-badge" aria-label={`${pendingCount} 项待办`}>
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
