import { useEffect, useState } from "react";
import { useStore, collectPendingRequests, type PendingInboxItem } from "../store";
import { Icon, IconButton, Btn, Sheet, fmtClock, normalizeTodos, isTodoDone } from "./ui";
import { clearSub, openSub } from "./nav";
import { getThemePref, setThemePref, type ThemePref } from "./theme";
import { checkForUpdate, assetLabel, assetKind, RELEASES_URL, type UpdateInfo } from "./update";

export const APP_VERSION = "0.28.0";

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

export function TodoScreen({ onGoChat }: { onGoChat: () => void }) {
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
  const srvName = (servers.find((x) => x.id === currentId) || servers[0])?.name || "这台电脑";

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
        <h1 className="n-h1">待办</h1>
        <span className="n-head-sub">{srvName}</span>
      </header>
      <div className="n-scroll n-scroll-pad">
        <div className="n-scope-note">
          <Icon name="info" size={15} />
          <span>汇总所有活跃会话里正在等你处理的请求，以及当前会话的代理待办。</span>
        </div>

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
            {inboxError && (
              <div className="n-inbox-error">
                {inboxError}；当前会话的请求仍会显示在下面。
              </div>
            )}
            {inboxLoading && inboxItems.length === 0 && (
              <div className="n-inbox-loading">正在汇总跨会话请求…</div>
            )}
            {inboxItems.map((it) => {
              const isClarify = it.method === "clarify";
              const isApproval = it.method === "approval";
              return (
                <button type="button" key={it.id} className="n-todo-card" onClick={() => openInboxItem(it)}>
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
              );
            })}
          </section>
        )}

        {pendingInbox.length === 0 && pending === 0 && queued.length === 0 && agentTodos.length === 0 && (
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

        {pending > 0 && (
          <section className="n-group">
            <div className="n-group-title">
              <span>等你处理</span>
              <span className="n-group-count">{pending}</span>
            </div>
            {approvals.map((a: any) => {
              const isClarify = a.kind === "clarify";
              const tool = a.tool_name || a.pattern_key || "";
              const q = a.questions?.[0]?.question || a.question || a.description || a.command || "";
              return (
                <button type="button" key={a.id || a.request_id || a.prompt_id} className="n-todo-card" onClick={onGoChat}>
                  <span className={"n-tag " + (isClarify ? "n-tag-tint" : "n-tag-warm")}>
                    {isClarify ? "要你回答" : "需要批准"}
                  </span>
                  <span className="n-todo-title">{isClarify ? q : tool || "工具调用"}</span>
                  {!isClarify && q && <span className="n-todo-desc">{String(q).replace(/\s+/g, " ").slice(0, 110)}</span>}
                  <span className="n-todo-foot">
                    <span>{title && title !== "Hermes" ? title : "当前会话"}</span>
                    <span className="n-todo-go">
                      去处理 <Icon name="right" size={15} />
                    </span>
                  </span>
                </button>
              );
            })}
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

        {queued.length > 0 && (
          <section className="n-group">
            <div className="n-group-title">
              <span>排队待发</span>
              <span className="n-group-count">{queued.length}</span>
            </div>
            {queued.map((q) => (
              <div className="n-queue-row" key={q.id}>
                <Icon name="clock" size={16} />
                <span>{q.text.slice(0, 80)}</span>
              </div>
            ))}
            {pending === 0 && (
              <div className="n-todo-more">
                <Btn variant="secondary" onClick={onGoChat}>
                  回到当前会话
                </Btn>
              </div>
            )}
          </section>
        )}
      </div>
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

export function WorkbenchScreen() {
  const setScreen = useStore((s) => s.setScreen);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const status = useStore((s) => s.status);
  const srv = servers.find((x) => x.id === currentId) || servers[0];

  return (
    <div className="n-page n-workbench">
      <header className="n-simple-head">
        <h1 className="n-h1">工作台</h1>
      </header>
      <div className="n-scroll n-scroll-pad">
        <div className="n-host-card">
          <span className="n-host-card-ic">
            <Icon name="computer" size={22} />
          </span>
          <span className="n-host-card-meta">
            <span className="n-host-card-name">{srv?.name || "还没连接电脑"}</span>
            <span className="n-host-card-url">{srv?.url || "添加一台电脑后，这里会显示它"}</span>
          </span>
          <span className={"n-pill " + (status === "online" ? "good" : status === "offline" ? "warn" : "")}>
            <span className={"n-dot " + status} />
            {statusLabel(status)}
          </span>
        </div>

        <div className="n-group-title">
          <span>主动查阅</span>
        </div>
        <div className="n-wb-card">
          {WB_ITEMS.map((it) => (
            <button
              type="button"
              className="n-wrow"
              key={it.key}
              onClick={() => openSub(it.key as any)}
            >
              <span className="n-wrow-ic">
                <Icon name={it.icon} size={21} />
              </span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">{it.title}</span>
                <span className="n-wrow-desc">{it.desc}</span>
              </span>
              <Icon name="right" size={17} />
            </button>
          ))}
        </div>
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

function notifPermission(): string {
  const n = nativeBridge();
  if (n && typeof n.isNotifyEnabled === "function") {
    try {
      return n.isNotifyEnabled() ? "granted" : "default";
    } catch {}
  }
  try {
    if (typeof Notification === "undefined") return "unsupported";
    return Notification.permission;
  } catch {
    return "unsupported";
  }
}

export function SettingsTab() {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const status = useStore((s) => s.status);
  const setScreen = useStore((s) => s.setScreen);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const [theme, setTheme] = useState<ThemePref>(() => getThemePref());
  const [notif, setNotif] = useState<string>(() => notifPermission());
  const [confirmLegacy, setConfirmLegacy] = useState(false);
  const [updChecking, setUpdChecking] = useState(false);
  const [updFound, setUpdFound] = useState<UpdateInfo | null>(null);
  const [updLatest, setUpdLatest] = useState<UpdateInfo | null>(null);
  const [updErr, setUpdErr] = useState("");
  const [updOpen, setUpdOpen] = useState(false);

  useEffect(() => {
    setNotif(notifPermission());
  }, []);

  const pickTheme = (p: ThemePref) => {
    setTheme(p);
    setThemePref(p);
  };

  const askNotif = async () => {
    const native = nativeBridge();
    if (native && typeof native.requestNotifyPermission === "function") {
      try {
        native.requestNotifyPermission();
      } catch {}
      let tries = 0;
      const iv = window.setInterval(() => {
        const p = notifPermission();
        if (p === "granted") {
          setNotif(p);
          toastMsg("通知已开启");
          window.clearInterval(iv);
        } else if (++tries > 12) {
          setNotif(p);
          window.clearInterval(iv);
        }
      }, 1000);
      return;
    }
    if (notif === "unsupported") {
      toastMsg("当前环境不支持系统通知");
      return;
    }
    if (notif === "denied") {
      toastMsg("通知已被关闭，请在系统设置里允许");
      return;
    }
    try {
      const r = await Notification.requestPermission();
      setNotif(r);
      toastMsg(r === "granted" ? "通知已开启" : "未获得通知权限");
    } catch {
      toastMsg("请求通知权限失败");
    }
  };

  const switchLegacy = () => {
    try {
      localStorage.setItem("hermes.ui", "legacy");
    } catch {}
    location.reload();
  };

  const runUpdateCheck = async (manual: boolean) => {
    if (updChecking) return;
    setUpdChecking(true);
    setUpdErr("");
    try {
      const r = await checkForUpdate(APP_VERSION);
      setUpdLatest(r.latest);
      if (r.hasUpdate) {
        setUpdFound(r.latest);
        setUpdOpen(true);
      } else {
        setUpdFound(null);
        if (manual) toastMsg(`已是最新版本 v${APP_VERSION}`);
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

  return (
    <div className="n-page n-settings">
      <header className="n-simple-head">
        <h1 className="n-h1">设置</h1>
      </header>
      <div className="n-scroll n-scroll-pad">
        <div className="n-group-title"><span>连接</span></div>
        <div className="n-card">
          <div className="n-conn-card">
            <span className="n-host-card-ic"><Icon name="computer" size={22} /></span>
            <span className="n-conn-meta">
              <span className="n-conn-name">
                {srv?.name || "还没连接电脑"}
                <span className={"n-pill " + (status === "online" ? "good" : status === "offline" ? "warn" : "")}>
                  <span className={"n-dot " + status} />
                  {statusLabel(status)}
                </span>
              </span>
              <span className="n-conn-url">{srv?.url || "添加一台电脑后开始"}</span>
            </span>
          </div>
          <div className="n-card-sep" />
          <button type="button" className="n-wrow" onClick={() => openSub("servers")}>
            <span className="n-wrow-ic"><Icon name="grid" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">管理电脑</span>
              <span className="n-wrow-desc">添加电脑、修改地址、切换默认连接</span>
            </span>
            <Icon name="right" size={17} />
          </button>
        </div>

        <div className="n-group-title"><span>外观</span></div>
        <div className="n-seg" role="radiogroup" aria-label="外观">
          {THEME_OPTIONS.map(([p, label, icon]) => (
            <button
              type="button"
              key={p}
              role="radio"
              aria-checked={theme === p}
              className={"n-seg-item" + (theme === p ? " on" : "")}
              onClick={() => pickTheme(p)}
            >
              <Icon name={icon} size={18} />
              <span>{label}</span>
            </button>
          ))}
        </div>

        <div className="n-group-title"><span>对话与提醒</span></div>
        <div className="n-card">
          <button type="button" className="n-wrow" onClick={askNotif}>
            <span className="n-wrow-ic"><Icon name="bell" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">系统通知</span>
              <span className="n-wrow-desc">
                {notif === "granted" ? "已开启，审批与提问可以弹出通知" : notif === "denied" ? "已被系统关闭，请到系统设置允许" : notif === "unsupported" ? "这个环境不支持系统通知" : "点一下授权；没有推送时回前台补拉"}
              </span>
            </span>
            <span className={"n-pill " + (notif === "granted" ? "good" : "")}>
              {notif === "granted" ? "已开启" : notif === "denied" ? "已关闭" : "去开启"}
            </span>
          </button>
          <div className="n-card-sep" />
          <button type="button" className="n-wrow" onClick={() => openSub("settings")}>
            <span className="n-wrow-ic"><Icon name="settings" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">更多设置</span>
              <span className="n-wrow-desc">Profile、模型与服务商、语音、存储与清理</span>
            </span>
            <Icon name="right" size={17} />
          </button>
        </div>

        <div className="n-group-title"><span>关于</span></div>
        <div className="n-card">
          <div className="n-wrow n-wrow-static">
            <span className="n-wrow-ic"><Icon name="info" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">Hermes 手机端</span>
              <span className="n-wrow-desc">新界面版本 v{APP_VERSION} · 电脑：{srv?.name || "未连接"}</span>
            </span>
          </div>
          <div className="n-card-sep" />
          <button type="button" className="n-wrow" onClick={() => void runUpdateCheck(true)} disabled={updChecking}>
            <span className="n-wrow-ic"><Icon name="refresh" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">检查更新</span>
              <span className="n-wrow-desc">
                当前 v{APP_VERSION}
                {updFound ? ` · 发现新版本 v${updFound.version}` : updErr ? ` · 检查失败：${updErr}` : updLatest ? ` · 已是最新（v${updLatest.version}）` : " · 从 GitHub Releases 获取最新版本"}
              </span>
            </span>
            <span className={"n-pill " + (updChecking ? "" : updFound ? "good" : updErr ? "warn" : updLatest ? "good" : "")}>
              {updChecking ? "检查中…" : updFound ? `有新版 v${updFound.version}` : updErr ? "重试" : updLatest ? "已是最新" : "检查"}
            </span>
          </button>
          <div className="n-card-sep" />
          <button type="button" className="n-wrow" onClick={() => setConfirmLegacy(true)}>
            <span className="n-wrow-ic"><Icon name="refresh" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">切回旧界面</span>
              <span className="n-wrow-desc">新界面遇到问题时可以临时回去，功能都在</span>
            </span>
            <Icon name="right" size={17} />
          </button>
        </div>
        <div className="n-foot-note">Hermes 手机端 · {srv?.profile || "default"} Profile</div>
      </div>

      <Sheet open={confirmLegacy} onClose={() => setConfirmLegacy(false)} title="切回旧界面？">
        <div className="n-confirm">
          <div className="n-confirm-text">新界面会关闭，回到上一版（抽屉式）界面。随时可在旧界面设置里切回新界面。</div>
          <div className="n-confirm-actions">
            <Btn variant="secondary" block onClick={() => setConfirmLegacy(false)}>
              取消
            </Btn>
            <Btn variant="danger" block onClick={switchLegacy}>
              切回旧界面
            </Btn>
          </div>
        </div>
      </Sheet>

      <Sheet open={updOpen} onClose={() => setUpdOpen(false)} title={updFound ? `发现新版本 v${updFound.version}` : "检查更新"}>
        {updFound ? (
          <div className="n-update-sheet">
            <div className="n-update-meta">当前版本 v{APP_VERSION} → 最新版本 v{updFound.version}</div>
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
        <h1 className="n-onboard-title">把 Hermes 装进口袋</h1>
        <p className="n-onboard-text">
          连接家里的电脑或办公室的电脑，继续长会话、审批它需要的动作，查看文件和定时任务。
        </p>
        <div className="n-onboard-steps">
          <div className="n-onboard-step">
            <span className="n-step-no">1</span>
            <span>在电脑上打开 Hermes Hub（默认 9119 端口，或你的隧道地址）</span>
          </div>
          <div className="n-onboard-step">
            <span className="n-step-no">2</span>
            <span>把这台手机的地址填进「添加电脑」，用电脑上的 Hermes 账号登录</span>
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
