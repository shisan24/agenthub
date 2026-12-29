import { useEffect, useMemo, useState } from "react";
import { useStore, collectPendingRequests, listOutboxItems, type PendingInboxItem } from "../store";
import { Icon, Btn, Sheet, fmtClock, normalizeTodos, isTodoDone } from "./ui";
import {
  AnimatePresence,
  DURATION,
  EASE,
  motion,
  risePresence,
  StaggerItem,
  StaggerList,
  useMotionPrefs,
} from "./motion";
import { clearSub, openSub } from "./nav";
import { OutboxSheet } from "./OutboxSheet";
import { getThemePref, setThemePref, type ThemePref } from "./theme";
import {
  checkComponentVersions,
  componentLine,
  assetLabel,
  assetKind,
  RELEASES_URL,
  type UpdateInfo,
  type ComponentVersions,
} from "./update";
import { WEB_VERSION } from "../lib/version";
import {
  openNotificationSettings,
  readNotificationView,
  requestNotifyPermission as requestNotifyPermissionBridge,
  type NotificationView,
} from "../lib/nativeBridge";

export const APP_VERSION = WEB_VERSION;

/** 下载/外链优先交给原生打开系统浏览器：鸿蒙 ArkWeb / WebView 的 window.open 常被拦截无反应 */
function openExternalUrl(url: string) {
  if (!url) return;
  const nat = (window as any).HermesNative;
  if (nat && typeof nat.openUrl === "function") {
    try {
      if (nat.openUrl(url)) return;
    } catch {}
  }
  try {
    const a = document.createElement("a");
    a.href = url;
    a.target = "_blank";
    a.rel = "noopener noreferrer";
    document.body.appendChild(a);
    a.click();
    a.remove();
  } catch {}
}

function statusLabel(s: string) {
  return s === "online" ? "在线" : s === "offline" ? "离线" : s === "unauthorized" ? "登录已过期" : "连接中…";
}

/* ---------------- 待办（P0 边界：只显示当前会话确实可见的待处理） ---------------- */

let todoIntroPlayed = false;

export function TodoScreen({ onGoChat }: { onGoChat: () => void }) {
  const prefs = useMotionPrefs();
  // 首屏列表前 3 行错峰只播一次；返回/切 Tab 重挂载不重播
  const [animateIn] = useState(() => !todoIntroPlayed);
  useEffect(() => {
    todoIntroPlayed = true;
  }, []);
  const approvals = useStore((s) => s.approvals);
  const pendingInbox = useStore((s) => s.pendingInbox);
  const inboxLoading = useStore((s) => s.inboxLoading);
  const inboxError = useStore((s) => s.inboxError);
  const refreshInbox = useStore((s) => s.refreshInbox);
  const openSession = useStore((s) => s.openSession);
  const queued = useStore((s) => s.queued);
  const todos = useStore((s) => s.todos);
  const title = useStore((s) => s.title);
  const sessionId = useStore((s) => s.sessionId);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const outboxRev = useStore((s) => s.outboxRev);
  const sessions = useStore((s) => s.sessions);
  const targetPending = useStore((s) => s.notificationTargetPending);
  const [outboxOpen, setOutboxOpen] = useState(false);
  const srvName = (servers.find((x) => x.id === currentId) || servers[0])?.name || "这台电脑";
  // 发件箱所属电脑名称在 listOutboxItems 内按 servers 解析、会话标题按 sessions 解析；
  // outboxRev 变化（新增/删除/迁移/其它窗口 storage 事件）或会话列表/标题变化时重读
  const unknownOutbox = useMemo(
    () => listOutboxItems().filter((x) => x.status === "unknown"),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [outboxRev, servers, currentId, sessions]
  );
  const unknownCount = unknownOutbox.length;
  const firstUnknown = unknownOutbox.find((x) => x.active) || unknownOutbox[0];
  const otherOutboxCount = unknownOutbox.filter((x) => !x.active).length;

  // 进入待办页（挂载/切到待办 tab）刷新一次；停留期间每 30s 轮询（页面可见且有连接时）
  useEffect(() => {
    void refreshInbox();
    const timer = window.setInterval(() => {
      if (typeof document !== "undefined" && document.visibilityState !== "visible") return;
      const st = useStore.getState();
      if (st.status !== "online") return;
      void st.refreshInbox();
    }, 30000);
    const onVisible = () => {
      if (typeof document !== "undefined" && document.visibilityState === "visible" && useStore.getState().status === "online") {
        void useStore.getState().refreshInbox();
      }
    };
    document.addEventListener("visibilitychange", onVisible);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener("visibilitychange", onVisible);
    };
  }, [refreshInbox]);

  const openInboxItem = (it: PendingInboxItem) => {
    if (!it.sessionId) return;
    void openSession(it.sessionId).catch(() => {});
    onGoChat();
  };

  const pending = collectPendingRequests(approvals, pendingInbox).length;
  // 当前会话已经由下方「等你处理」卡片展示的请求不在收件箱重复出现
  const approvalKeys = new Set(
    (approvals || []).map((a: any) => String(a.srq_id || a.id || a.prompt_id || "")).filter(Boolean)
  );
  const inboxItems = (pendingInbox || []).filter(
    (it) => !(it.sessionId && it.sessionId === sessionId && approvalKeys.has(it.id))
  );
  const showInbox = inboxItems.length > 0 || inboxLoading || !!inboxError;
  const agentTodos = normalizeTodos(todos);
  const agentDone = agentTodos.filter((t) => isTodoDone(t.status)).length;
  return (
    <div className="n-page n-todo">
      <header className="n-simple-head">
        <div className="n-head-titles">
          <h1 className="n-h1">待办</h1>
          <span className="n-head-sub">{srvName}</span>
        </div>
        {pending > 0 && (
          <span className="n-head-pill">{pending} 项待处理</span>
        )}
      </header>
      <div className="n-scroll n-scroll-pad">
        <div className="n-scope-note">
          <Icon name="info" size={15} />
          <span>汇总所有活跃会话里正在等你处理的请求，以及当前会话的代理待办。</span>
        </div>

        {targetPending && (
          <section className="n-group">
            <div className="n-group-title">
              <span>通知待办</span>
              <span className="n-group-count">1</span>
            </div>
            <div className="n-todo-cards">
              <button
                type="button"
                className="n-todo-card"
                onClick={() => {
                  const p = useStore.getState().notificationTargetPending;
                  if (!p) return;
                  if (p.legacy) void useStore.getState().openLegacyPendingSession();
                  else void useStore.getState().consumeNotificationTarget();
                }}
              >
                <span className="n-tag n-tag-warm">{targetPending.legacy ? "旧版通知" : "通知目标"}</span>
                <span className="n-todo-title">
                  {targetPending.legacy ? "有一条旧版通知待确认" : "未能自动打开通知对应的会话"}
                </span>
                <span className="n-todo-desc">{targetPending.reason}</span>
                <span className="n-todo-foot">
                  <span>
                    {targetPending.legacy
                      ? `会话 ${targetPending.sid.slice(0, 18)} · 将在当前电脑打开`
                      : `来源 ${targetPending.origin} · Profile ${targetPending.profile}`}
                  </span>
                  <span className="n-todo-go">
                    {targetPending.legacy ? "在当前电脑打开" : "重试"} <Icon name="right" size={15} />
                  </span>
                </span>
              </button>
            </div>
          </section>
        )}

        {approvals.length > 0 && (
          <section className="n-group">
            <div className="n-group-title">
              <span>等你处理</span>
              <span className="n-group-count">{approvals.length}</span>
            </div>
            <StaggerList className="n-todo-cards" enabled={animateIn}>
              {approvals.map((a: any, i: number) => {
                const isClarify = a.kind === "clarify";
                const tool = a.tool_name || a.pattern_key || "";
                const q = a.questions?.[0]?.question || a.question || a.description || a.command || "";
                return (
                  <StaggerItem key={a.id || a.request_id || a.prompt_id} index={i}>
                    <button type="button" className="n-todo-card" onClick={onGoChat}>
                      <span className={"n-tag " + (isClarify ? "n-tag-tint" : "n-tag-warm")}>
                        {isClarify ? "要你回答" : "需要批准"}
                      </span>
                      <span className="n-todo-title">{isClarify ? q : tool || "工具调用"}</span>
                      {!isClarify && q && (
                        <span className="n-todo-desc">{String(q).replace(/\s+/g, " ").slice(0, 110)}</span>
                      )}
                      <span className="n-todo-foot">
                        <span>{title && title !== "Hermes" ? title : "当前会话"}</span>
                        <span className="n-todo-go">
                          去处理 <Icon name="right" size={15} />
                        </span>
                      </span>
                    </button>
                  </StaggerItem>
                );
              })}
            </StaggerList>
          </section>
        )}

        {showInbox && (
          <section className="n-group n-inbox-group">
            <div className="n-group-title">
              <span>待处理请求{inboxItems.length > 0 ? ` · ${inboxItems.length}` : ""}</span>
              <button
                type="button"
                className="n-inbox-refresh"
                onClick={() => void refreshInbox()}
                disabled={inboxLoading}
              >
                <Icon name="refresh" size={13} />
                {inboxLoading ? "刷新中…" : "刷新"}
              </button>
            </div>
            <AnimatePresence initial={false}>
              {inboxError && (
                <motion.div key="inbox-error" className="n-inbox-error" role="alert" {...risePresence(prefs)}>
                  <Icon name="alert" size={15} />
                  <span>{inboxError}；当前会话的请求仍会显示在下面。</span>
                </motion.div>
              )}
            </AnimatePresence>
            {inboxLoading && inboxItems.length === 0 && (
              <div className="n-todo-cards n-todo-skel" role="status" aria-label="正在汇总跨会话请求">
                <div className="n-skel-row" aria-hidden="true">
                  <span className="n-skel-pill ah-skeleton" />
                  <span className="n-skel-line ah-skeleton" />
                  <span className="n-skel-line short ah-skeleton" />
                </div>
                <div className="n-skel-row" aria-hidden="true">
                  <span className="n-skel-pill ah-skeleton" />
                  <span className="n-skel-line ah-skeleton" />
                  <span className="n-skel-line short ah-skeleton" />
                </div>
              </div>
            )}
            {inboxItems.length > 0 && (
              <StaggerList className="n-todo-cards" enabled={animateIn}>
                {inboxItems.map((it, i) => {
                  const isClarify = it.method === "clarify";
                  const isApproval = it.method === "approval";
                  return (
                    <StaggerItem key={it.id} index={i}>
                      <button type="button" className="n-todo-card" onClick={() => openInboxItem(it)}>
                        <span className={"n-tag " + (isClarify ? "n-tag-tint" : isApproval ? "n-tag-warm" : "n-tag-plain")}>
                          {isClarify ? "提问" : isApproval ? "审批" : "其他"}
                        </span>
                        <span className="n-todo-title">{it.summary || (isClarify ? "需要你回答" : "需要你处理")}</span>
                        <span className="n-todo-foot">
                          <span className="n-inbox-sess">{it.sessionTitle || it.sessionId || "未知会话"}</span>
                          <span className="n-todo-go">
                            去处理 <Icon name="right" size={15} />
                          </span>
                        </span>
                      </button>
                    </StaggerItem>
                  );
                })}
              </StaggerList>
            )}
          </section>
        )}

        {unknownCount > 0 && (
          <section className="n-group n-outbox-group">
            <div className="n-group-title">
              <span>发件箱待核对</span>
              <span className="n-group-count">{unknownCount}</span>
            </div>
            <div className="n-todo-cards">
              <button type="button" className="n-todo-card" onClick={() => setOutboxOpen(true)}>
                <span className="n-tag n-tag-warm">回执不明</span>
                <span className="n-todo-title">{unknownCount} 条消息上次没收到发送回执</span>
                <span className="n-todo-desc">
                  记录已保存在本机，重启后仍可核对。请先看原会话，再决定是否重发或丢弃；不会自动重发。
                </span>
                <span className="n-todo-foot">
                  <span>
                    {firstUnknown?.serverName || srvName} · {firstUnknown?.sessionTitle || "新会话·未确认"}
                    {otherOutboxCount > 0 ? ` · 另有 ${otherOutboxCount} 条属于其它电脑/身份` : ""}
                  </span>
                  <span className="n-todo-go">
                    去核对 <Icon name="right" size={15} />
                  </span>
                </span>
              </button>
            </div>
          </section>
        )}

        {queued.length > 0 && (
          <section className="n-group">
            <div className="n-group-title">
              <span>排队待发</span>
              <span className="n-group-count">{queued.length}</span>
            </div>
            <div className="n-todo-cards n-todo-queue">
              {queued.map((q) => (
                <div className="n-queue-row" key={q.id}>
                  <Icon name="clock" size={16} />
                  <span>{q.text.slice(0, 80)}</span>
                </div>
              ))}
            </div>
            {pending === 0 && (
              <div className="n-todo-more">
                <Btn variant="secondary" onClick={onGoChat}>
                  回到当前会话
                </Btn>
              </div>
            )}
          </section>
        )}

        {agentTodos.length > 0 && (
          <section className="n-group">
            <div className="n-group-title">
              <span>代理待办</span>
              <span className="n-group-count">
                {agentDone}/{agentTodos.length}
              </span>
            </div>
            <ul className="n-todo-list n-todo-page-list">
              {agentTodos.map((t, i) => (
                <li
                  key={i}
                  className={
                    "n-todo-item" +
                    (isTodoDone(t.status) ? " done" : t.status === "in_progress" ? " doing" : "")
                  }
                >
                  <span className="n-todo-box">
                    {isTodoDone(t.status) ? "☑" : t.status === "in_progress" ? "◐" : "☐"}
                  </span>
                  <span className="n-todo-text">{t.content}</span>
                  <span className="n-todo-state">
                    {isTodoDone(t.status) ? "已完成" : t.status === "in_progress" ? "进行中" : "待处理"}
                  </span>
                </li>
              ))}
            </ul>
          </section>
        )}

        {pendingInbox.length === 0 && pending === 0 && queued.length === 0 && unknownCount === 0 && agentTodos.length === 0 && (
          <div className="n-empty">
            <span className="n-empty-ic">
              <Icon name="inbox" size={30} />
            </span>
            <div className="n-empty-title">当前没有要你处理的事</div>
            <div className="n-empty-text">有审批或提问时，这里会第一时间出现，也可以在通知里点进来。</div>
            {sessionId ? (
              <Btn variant="secondary" onClick={onGoChat}>
                回到当前会话
              </Btn>
            ) : null}
          </div>
        )}
      </div>
      <OutboxSheet open={outboxOpen} onClose={() => setOutboxOpen(false)} onGoChat={onGoChat} />
    </div>
  );
}

/* ---------------- 工作台 ---------------- */

const WB_ITEMS: { key: "tasks" | "files" | "git" | "skills"; icon: string; title: string; desc: string }[] = [
  { key: "tasks", icon: "clock", title: "定时任务", desc: "按日程跑的工作，查看记录、暂停或新建" },
  { key: "files", icon: "folder", title: "文件", desc: "浏览这台电脑上的文件" },
  { key: "git", icon: "git", title: "Git 改动", desc: "查看仓库改动与差异" },
  { key: "skills", icon: "spark", title: "技能库", desc: "查看已装的技能与能力" },
];

let wbIntroPlayed = false;

export function WorkbenchScreen() {
  const setScreen = useStore((s) => s.setScreen);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const status = useStore((s) => s.status);
  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const [animateIn] = useState(() => !wbIntroPlayed);
  useEffect(() => {
    wbIntroPlayed = true;
  }, []);

  return (
    <div className="n-page n-workbench">
      <header className="n-simple-head">
        <div className="n-head-titles">
          <h1 className="n-h1">工作台</h1>
          <span className="n-head-sub">这台电脑上的资源</span>
        </div>
      </header>
      <div className="n-scroll n-scroll-pad">
        <div className="n-host-card n-host-card--wb">
          <span className="n-host-card-ic">
            <Icon name="computer" size={22} />
          </span>
          <span className="n-host-card-meta">
            <span className="n-host-card-name">{srv?.name || "还没连接电脑"}</span>
            <span className="n-host-card-url n-break">{srv?.url || "添加一台电脑后，这里会显示它"}</span>
            <span className="n-host-card-tags">
              <span className="n-tag n-tag-tint">Profile {srv?.profile || "default"}</span>
            </span>
          </span>
          <span className={"n-pill " + (status === "online" ? "good" : status === "offline" ? "warn" : "")}>
            <span className={"n-dot " + status} />
            {statusLabel(status)}
          </span>
        </div>

        <div className="n-group-title">
          <span>主动查阅</span>
          <span className="n-group-count">{WB_ITEMS.length}</span>
        </div>
        <StaggerList className="n-wb-grid" enabled={animateIn}>
          {WB_ITEMS.map((it, i) => (
            <StaggerItem key={it.key} index={i}>
              <button
                type="button"
                className="n-wb-tile"
                aria-label={`${it.title}：${it.desc}`}
                onClick={() => openSub(it.key as any)}
              >
                <span className="n-wb-tile-top">
                  <span className="n-wb-tile-ic">
                    <Icon name={it.icon} size={22} />
                  </span>
                  <Icon name="right" size={16} />
                </span>
                <span className="n-wb-tile-title">{it.title}</span>
                <span className="n-wb-tile-desc">{it.desc}</span>
              </button>
            </StaggerItem>
          ))}
        </StaggerList>
        <div className="n-scope-note">
          <Icon name="info" size={15} />
          <span>定时任务按电脑时区运行；文件与 Git 改动只读核对；技能可查看说明、启停和编辑。</span>
        </div>
      </div>
    </div>
  );
}

/* ---------------- 设置 ---------------- */

const THEME_OPTIONS: [ThemePref, string, string][] = [
  ["system", "跟随系统", "monitor"],
  ["light", "浅色", "sun"],
  ["dark", "深色", "moon"],
];

function nativeBridge(): any {
  try {
    return (window as any).HermesNative;
  } catch {
    return null;
  }
}

const NOTIF_COPY: Record<string, { title: string; desc: string; pill: string; pillClass: string }> = {
  allowed: {
    title: "已允许",
    desc: "系统通知已开启，审批与提问可以弹出通知",
    pill: "已允许",
    pillClass: "good",
  },
  can_request: {
    title: "尚未授权",
    desc: "点「开启通知」授权系统通知；没有推送时回前台补拉",
    pill: "去开启",
    pillClass: "",
  },
  denied: {
    title: "已被拒绝",
    desc: "系统拒绝了通知权限，请在系统设置里允许 AgentHub 通知",
    pill: "已拒绝",
    pillClass: "warn",
  },
  needs_settings: {
    title: "需在系统设置开启",
    desc: "系统通知总开关已关闭，请到系统设置里开启 AgentHub 通知",
    pill: "需设置",
    pillClass: "warn",
  },
  channel_disabled: {
    title: "通知渠道已关闭",
    desc: "消息通知渠道被关闭，请到系统设置里重新开启",
    pill: "渠道关闭",
    pillClass: "warn",
  },
  unsupported: {
    title: "不支持系统通知",
    desc: "当前环境不支持系统通知；没有推送时回前台补拉",
    pill: "不支持",
    pillClass: "",
  },
  unknown: {
    title: "通知状态未知",
    desc: "无法读取通知状态，可重试或到系统设置检查",
    pill: "未知",
    pillClass: "",
  },
};

export function SettingsTab() {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const status = useStore((s) => s.status);
  const setScreen = useStore((s) => s.setScreen);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const [theme, setTheme] = useState<ThemePref>(() => getThemePref());
  const [notifView, setNotifView] = useState<NotificationView>(() => readNotificationView());
  const [updChecking, setUpdChecking] = useState(false);
  const [updFound, setUpdFound] = useState<UpdateInfo | null>(null);
  const [updLatest, setUpdLatest] = useState<UpdateInfo | null>(null);
  const [updErr, setUpdErr] = useState("");
  const [updOpen, setUpdOpen] = useState(false);
  const [comps, setComps] = useState<ComponentVersions | null>(null);
  const [webReady, setWebReady] = useState(
    () => typeof document !== "undefined" && document.documentElement.dataset.webUpdate === "ready"
  );

  useEffect(() => {
    const refreshNotif = () => setNotifView(readNotificationView());
    refreshNotif();
    const onVisible = () => {
      if (typeof document !== "undefined" && document.visibilityState === "visible") refreshNotif();
    };
    document.addEventListener("visibilitychange", onVisible);
    window.addEventListener("focus", refreshNotif);
    const onWebUpdate = () => setWebReady(true);
    window.addEventListener("agenthub:web-update", onWebUpdate);
    return () => {
      document.removeEventListener("visibilitychange", onVisible);
      window.removeEventListener("focus", refreshNotif);
      window.removeEventListener("agenthub:web-update", onWebUpdate);
    };
  }, []);

  const reloadWeb = () => {
    const st = useStore.getState();
    if (st.streaming || st.busy || st.uploading) {
      toastMsg("当前正在生成或上传，结束后再重新载入");
      return;
    }
    location.reload();
  };

  const pickTheme = (p: ThemePref) => {
    setTheme(p);
    setThemePref(p);
  };

  const refreshNotif = () => setNotifView(readNotificationView());

  const openNotifSettings = () => {
    const ok = openNotificationSettings();
    if (!ok) {
      toastMsg("无法打开系统设置，请手动到系统设置里允许 AgentHub 通知");
      return;
    }
    // 系统设置返回后重读真实状态
    setTimeout(refreshNotif, 600);
    setTimeout(refreshNotif, 1800);
  };

  const askNotif = async () => {
    const view = readNotificationView();
    setNotifView(view);
    const native = nativeBridge();
    if (native && typeof native.requestNotifyPermission === "function") {
      try {
        native.requestNotifyPermission();
      } catch {}
      let tries = 0;
      const iv = window.setInterval(() => {
        const next = readNotificationView();
        setNotifView(next);
        if (next.status === "allowed") {
          toastMsg("通知已开启");
          window.clearInterval(iv);
        } else if (++tries > 12) {
          window.clearInterval(iv);
        }
      }, 1000);
      return;
    }
    if (view.status === "unsupported") {
      toastMsg("当前环境不支持系统通知");
      return;
    }
    if (view.status === "denied") {
      toastMsg("浏览器已阻止通知，请在浏览器网站设置里允许 AgentHub 通知");
      return;
    }
    const r = await requestNotifyPermissionBridge();
    if (r === "granted") toastMsg("通知已开启");
    else if (r === "denied") toastMsg("未获得通知权限，可在浏览器网站设置里允许");
    else if (r === "unsupported") toastMsg("当前环境不支持系统通知");
    else if (r === "failed") toastMsg("请求通知权限失败");
    else toastMsg("未获得通知权限");
    refreshNotif();
  };

  const runUpdateCheck = async (manual: boolean) => {
    if (updChecking) return;
    setUpdChecking(true);
    setUpdErr("");
    try {
      const r = await checkComponentVersions(srv?.url || "");
      setComps(r.components);
      setUpdLatest(r.latest);
      setUpdErr(r.releaseError || (r.latest ? "" : "无法连接更新源"));
      if (r.components.hasUpdate && r.latest) {
        setUpdFound(r.latest);
        if (manual) setUpdOpen(true);
      } else {
        setUpdFound(null);
        if (manual) {
          toastMsg(
            r.components.hasUpdate
              ? "有组件可更新，详见版本明细"
              : r.releaseError
                ? "检查更新失败：" + r.releaseError
                : `已是最新（网页 v${APP_VERSION}）`
          );
        }
      }
    } catch (e: any) {
      setUpdErr(String(e?.message || e || "检查失败"));
      if (manual) toastMsg("检查更新失败：" + String(e?.message || "网络错误"));
    } finally {
      setUpdChecking(false);
    }
  };

  useEffect(() => {
    void runUpdateCheck(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const notifCopy = NOTIF_COPY[notifView.status] || NOTIF_COPY.unknown;
  const notifSettingsStatus =
    notifView.status === "denied" || notifView.status === "needs_settings" || notifView.status === "channel_disabled";
  const showOpenSettings = notifView.canOpenSettings && (notifSettingsStatus || notifView.status === "unknown");
  const compText = comps ? [comps.web, comps.android, comps.hub].map(componentLine).join(" · ") : "";
  const updateDesc = updChecking
    ? `当前 v${APP_VERSION} · 检查中…`
    : comps
      ? `当前 v${APP_VERSION} · ${compText}`
      : updErr
        ? `当前 v${APP_VERSION} · 检查失败：${updErr}`
        : updLatest
          ? `当前 v${APP_VERSION} · 已是最新（v${updLatest.version}）`
          : `当前 v${APP_VERSION} · 检查网页 / 安卓壳 / Hub 组件版本`;
  const updatePill = updChecking
    ? "检查中…"
    : comps?.hasUpdate
      ? "有更新"
      : comps
        ? "已检查"
        : updErr
          ? "重试"
          : "检查";
  const updatePillClass = updChecking ? "" : comps?.hasUpdate ? "good" : comps ? "good" : updErr ? "warn" : "";
  const prefs = useMotionPrefs();

  return (
    <div className="n-page n-settings">
      <header className="n-simple-head">
        <div className="n-head-titles">
          <h1 className="n-h1">设置</h1>
          <span className="n-head-sub">{srv?.name || "这台手机"}</span>
        </div>
      </header>
      <div className="n-scroll n-scroll-pad">
        <div className="n-identity-card">
          <div className="n-identity-top">
            <span className="n-host-card-ic">
              <Icon name="computer" size={22} />
            </span>
            <span className="n-identity-meta">
              <span className="n-identity-name">{srv?.name || "还没连接电脑"}</span>
              <span className="n-identity-url n-break">{srv?.url || "添加一台电脑后开始"}</span>
              <span className="n-identity-tags">
                <span className="n-tag n-tag-tint">Profile {srv?.profile || "default"}</span>
                {srv?.username ? <span className="n-tag n-tag-plain">{srv.username}</span> : null}
              </span>
            </span>
            <span className={"n-pill " + (status === "online" ? "good" : status === "offline" ? "warn" : "")}>
              <span className={"n-dot " + status} />
              {statusLabel(status)}
            </span>
          </div>
        </div>

        <div className="n-group-title">
          <span>连接</span>
        </div>
        <div className="n-card">
          <button type="button" className="n-wrow" onClick={() => openSub("servers")}>
            <span className="n-wrow-ic">
              <Icon name="grid" size={20} />
            </span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">管理电脑</span>
              <span className="n-wrow-desc">添加电脑、修改地址、切换默认连接</span>
            </span>
            <Icon name="right" size={17} />
          </button>
          <div className="n-card-sep" />
          <div className="n-wrow n-wrow-static">
            <span className="n-wrow-ic">
              <Icon name="spark" size={20} />
            </span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">工作身份 Profile</span>
              <span className="n-wrow-desc">当前 {srv?.profile || "default"}，更多设置里可切换</span>
            </span>
            <span className="n-tag n-tag-plain">{srv?.profile || "default"}</span>
          </div>
        </div>

        <div className="n-group-title">
          <span>对话</span>
        </div>
        <div className="n-card">
          <div className="n-seg-row">
            <div className="n-seg-head">
              <span className="n-wrow-ic">
                <Icon name="sun" size={20} />
              </span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">外观</span>
                <span className="n-wrow-desc">跟随系统，或固定浅色 / 深色</span>
              </span>
            </div>
            <div className="n-seg" role="radiogroup" aria-label="外观">
              {THEME_OPTIONS.map(([p, label, icon]) => {
                const on = theme === p;
                return (
                  <button
                    type="button"
                    key={p}
                    role="radio"
                    aria-checked={on}
                    className={"n-seg-item" + (on ? " on" : "")}
                    onClick={() => pickTheme(p)}
                  >
                    {on && (
                      <motion.span
                        layoutId="n-seg-thumb"
                        className="n-seg-thumb"
                        aria-hidden="true"
                        transition={
                          prefs.reduced || prefs.lite
                            ? { duration: 0 }
                            : { duration: DURATION.local, ease: EASE.enter }
                        }
                      />
                    )}
                    <span className="n-seg-item-in">
                      <Icon name={icon} size={17} />
                      <span>{label}</span>
                    </span>
                  </button>
                );
              })}
            </div>
          </div>
          <div className="n-card-sep" />
          <div className="n-wrow n-wrow-static">
            <span className="n-wrow-ic">
              <Icon name="bell" size={20} />
            </span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">系统通知 · {notifCopy.title}</span>
              <span className="n-wrow-desc">
                {notifCopy.desc}
                {notifView.channelName ? ` · 渠道：${notifView.channelName}` : ""}
              </span>
            </span>
            {showOpenSettings && (
              <button type="button" className="n-mini" onClick={openNotifSettings}>
                去系统设置
              </button>
            )}
            {notifView.status === "can_request" && (
              <button type="button" className="n-mini" onClick={() => void askNotif()}>
                开启通知
              </button>
            )}
            {notifView.status === "unknown" && !showOpenSettings && (
              <button type="button" className="n-mini" onClick={refreshNotif}>
                重试
              </button>
            )}
            {!showOpenSettings && notifView.status !== "can_request" && notifView.status !== "unknown" && (
              <span className={"n-pill " + notifCopy.pillClass}>{notifCopy.pill}</span>
            )}
          </div>
          <div className="n-card-sep" />
          <button type="button" className="n-wrow" onClick={() => openSub("settings")}>
            <span className="n-wrow-ic">
              <Icon name="settings" size={20} />
            </span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">更多设置</span>
              <span className="n-wrow-desc">Profile、模型与服务商、语音、存储与清理</span>
            </span>
            <Icon name="right" size={17} />
          </button>
        </div>

        <div className="n-group-title">
          <span>关于</span>
        </div>
        <div className="n-card">
          <div className="n-wrow n-wrow-static">
            <span className="n-wrow-ic">
              <Icon name="info" size={20} />
            </span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">AgentHub</span>
              <span className="n-wrow-desc">版本 v{APP_VERSION} · 电脑：{srv?.name || "未连接"}</span>
            </span>
          </div>
          {webReady && (
            <>
              <div className="n-card-sep" />
              <button type="button" className="n-wrow" onClick={reloadWeb}>
                <span className="n-wrow-ic">
                  <Icon name="refresh" size={20} />
                </span>
                <span className="n-wrow-meta">
                  <span className="n-wrow-title">网页已更新</span>
                  <span className="n-wrow-desc">保存当前工作后点这里重新载入；生成或上传中不会打断</span>
                </span>
                <span className="n-pill good">重新载入</span>
              </button>
            </>
          )}
          <div className="n-card-sep" />
          <button type="button" className="n-wrow" onClick={() => void runUpdateCheck(true)} disabled={updChecking}>
            <span className="n-wrow-ic">
              <Icon name="refresh" size={20} />
            </span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">检查更新</span>
              <span className="n-wrow-desc n-break">{updateDesc}</span>
            </span>
            <span className={"n-pill " + updatePillClass}>{updatePill}</span>
          </button>
        </div>
        <div className="n-foot-note">AgentHub · {srv?.profile || "default"} Profile</div>
      </div>

      <Sheet open={updOpen} onClose={() => setUpdOpen(false)} title={updFound ? `发现新版本 v${updFound.version}` : "检查更新"}>
        {updFound ? (
          <div className="n-update-sheet">
            <div className="n-update-meta">当前版本 v{APP_VERSION} → 最新版本 v{updFound.version}</div>
            {comps && (
              <div className="n-update-meta n-break">
                {[comps.web, comps.android, comps.hub].map((c) => (
                  <div key={c.key}>{componentLine(c)}</div>
                ))}
              </div>
            )}
            {updFound.notes ? <div className="n-update-notes">{updFound.notes}</div> : null}
            <div className="n-update-actions">
              {updFound.assets.filter((a) => assetKind(a.name) !== "other").map((a) => (
                <button
                  key={a.name}
                  type="button"
                  className={"n-btn n-btn-block " + (assetKind(a.name) === "android" || assetKind(a.name) === "harmony" ? "n-btn-primary" : "n-btn-secondary")}
                  onClick={() => openExternalUrl(a.url)}
                >
                  {assetLabel(a.name)}
                </button>
              ))}
              <button
                type="button"
                className="n-btn n-btn-block n-btn-secondary"
                onClick={() => openExternalUrl(updFound.htmlUrl || RELEASES_URL)}
              >
                打开 GitHub Release
              </button>
            </div>
            <div className="n-update-foot">下载后在手机上安装覆盖即可，登录和已保存的电脑会保留。</div>
          </div>
        ) : (
          <div className="n-update-sheet">
            <div className="n-update-meta">当前版本 v{APP_VERSION}{updErr ? ` · ${updErr}` : ""}</div>
            {comps && (
              <div className="n-update-meta n-break">
                {[comps.web, comps.android, comps.hub].map((c) => (
                  <div key={c.key}>{componentLine(c)}</div>
                ))}
              </div>
            )}
            <div className="n-update-actions">
              <button type="button" className="n-btn n-btn-block n-btn-secondary" onClick={() => void runUpdateCheck(true)} disabled={updChecking}>
                {updChecking ? "检查中…" : "重新检查"}
              </button>
            </div>
          </div>
        )}
      </Sheet>
    </div>
  );
}

/* ---------------- 首次打开（还没配电脑） ---------------- */

export function Onboarding({ onAdd }: { onAdd: () => void }) {
  return (
    <div className="n-page n-onboard">
      <div className="n-onboard-inner">
        <span className="n-brand-mark" aria-hidden="true">
          <Icon name="spark" size={34} />
        </span>
        <h1 className="n-onboard-title">把 AgentHub 装进口袋</h1>
        <p className="n-onboard-text">
          连接家里的电脑或办公室的电脑，继续长会话、审批它需要的动作，查看文件和定时任务。
        </p>
        <div className="n-onboard-steps">
          <div className="n-onboard-step">
            <span className="n-step-no">1</span>
            <span>在电脑上打开 AgentHub Hub（默认 9119 端口，或你的隧道地址）</span>
          </div>
          <div className="n-onboard-step">
            <span className="n-step-no">2</span>
            <span>把当前连接地址（电脑上 AgentHub Hub 的访问地址）填进「添加电脑」，用电脑上的 Hermes 账号登录</span>
          </div>
          <div className="n-onboard-step">
            <span className="n-step-no">3</span>
            <span>以后每次打开，直接回到你的会话</span>
          </div>
        </div>
        <Btn
          variant="primary"
          block
          className="n-onboard-btn"
          onClick={() => {
            clearSub();
            onAdd();
          }}
        >
          添加电脑
        </Btn>
        <div className="n-onboard-foot">也可以连接同一网络里的另一台电脑，或已配置好的公网地址。</div>
      </div>
    </div>
  );
}

export { fmtClock };
