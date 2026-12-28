import { Suspense, lazy, useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { useStore, clearUserCaches } from "./store";
import { Markdown } from "./components/Markdown";
import { apiFetch, loadServers, normalizeBase, setApiProfile, uid } from "./lib/api";
import type { ServerEntry } from "./types";
import NextApp from "./next/NextApp";
import NextServersScreen from "./next/ServersScreen";
import NextMoreSettings from "./next/MoreSettings";
import NextTasksScreen from "./next/TasksScreen";
import NextSkillsScreen from "./next/SkillsScreen";
import NextFilesScreen from "./next/FilesScreen";
import NextGitScreen from "./next/GitScreen";
// 终端和 xterm 只在打开终端时才加载（Vite 自动分包），避免首屏主包被 xterm 撑大
const NextTerminalScreen = lazy(() => import("./next/TerminalScreen"));
import { initTheme } from "./next/theme";
import { draftScopeOf, readDraft, scopedDraftKey, writeDraft } from "./next/draftKey";

function Icon({ name, size = 20 }: { name: string; size?: number }) {
  const common = {
    width: size,
    height: size,
    viewBox: "0 0 24 24",
    fill: "none",
    stroke: "currentColor",
    strokeWidth: 1.8,
    strokeLinecap: "round" as const,
    strokeLinejoin: "round" as const,
  };
  switch (name) {
    case "menu":
      return (
        <svg {...common}>
          <path d="M4 7h16M4 12h16M4 17h16" />
        </svg>
      );
    case "plus":
      return (
        <svg {...common}>
          <path d="M12 5v14M5 12h14" />
        </svg>
      );
    case "up":
      return (
        <svg {...common}>
          <path d="M12 19V5M6 11l6-6 6 6" />
        </svg>
      );
    case "dots":
      return (
        <svg {...common}>
          <circle cx="5.5" cy="12" r="1.6" fill="currentColor" stroke="none" />
          <circle cx="12" cy="12" r="1.6" fill="currentColor" stroke="none" />
          <circle cx="18.5" cy="12" r="1.6" fill="currentColor" stroke="none" />
        </svg>
      );
    case "mic":
      return (
        <svg {...common}>
          <rect x="9" y="3.5" width="6" height="11" rx="3" />
          <path d="M5.5 11.5a6.5 6.5 0 0 0 13 0" />
          <path d="M12 18v2.5" />
        </svg>
      );
    case "stop":
      return (
        <svg {...common}>
          <rect x="7" y="7" width="10" height="10" rx="2" fill="currentColor" stroke="none" />
        </svg>
      );
    case "back":
      return (
        <svg {...common}>
          <path d="M15 5l-7 7 7 7" />
        </svg>
      );
    case "server":
      return (
        <svg {...common}>
          <rect x="3" y="4" width="18" height="7" rx="2" />
          <rect x="3" y="13" width="18" height="7" rx="2" />
          <path d="M7 7.5h.01M7 16.5h.01" />
        </svg>
      );
    case "gear":
      return (
        <svg {...common}>
          <circle cx="12" cy="12" r="3.2" />
          <path d="M19.4 15a1.7 1.7 0 0 0 .34 1.87l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06A1.7 1.7 0 0 0 15 19.4a1.7 1.7 0 0 0-1 1.55V21a2 2 0 1 1-4 0v-.09A1.7 1.7 0 0 0 9 19.4a1.7 1.7 0 0 0-1.87.34l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06A1.7 1.7 0 0 0 4.6 15a1.7 1.7 0 0 0-1.55-1H3a2 2 0 1 1 0-4h.09A1.7 1.7 0 0 0 4.6 9a1.7 1.7 0 0 0-.34-1.87l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06A1.7 1.7 0 0 0 9 4.6a1.7 1.7 0 0 0 1-1.55V3a2 2 0 1 1 4 0v.09a1.7 1.7 0 0 0 1 1.55 1.7 1.7 0 0 0 1.87-.34l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06A1.7 1.7 0 0 0 19.4 9c.14.6.66 1.03 1.28 1.03H21a2 2 0 1 1 0 4h-.09a1.7 1.7 0 0 0-1.51.97z" />
        </svg>
      );
    case "clock":
      return (
        <svg {...common}>
          <circle cx="12" cy="12" r="8.2" />
          <path d="M12 7.5V12l3.2 2" />
        </svg>
      );
    case "refresh":
      return (
        <svg {...common}>
          <path d="M20 11a8 8 0 1 0-2.3 6.3" />
          <path d="M20 5v6h-6" />
        </svg>
      );
    default:
      return null;
  }
}

function Dot({ status }: { status: string }) {
  return <span className={"dot " + status} />;
}

function TopBar() {
  const title = useStore((s) => s.title);
  const status = useStore((s) => s.status);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const setDrawer = useStore((s) => s.setDrawer);
  const newChat = useStore((s) => s.newChat);
  const sessionId = useStore((s) => s.sessionId);
  const branchSession = useStore((s) => s.branchSession);
  const rewindLastTurn = useStore((s) => s.rewindLastTurn);
  const setScreen = useStore((s) => s.setScreen);
  const toastMsg = useStore((s) => s.toastMsg);
  const [menuOpen, setMenuOpen] = useState(false);
  const srv = servers.find((s) => s.id === currentId);
  return (
    <>
      <header className="topbar">
        <button className="icon-btn" onClick={() => setDrawer(true)} aria-label="菜单">
          <Icon name="menu" />
        </button>
        <div className="top-title">
          <div className="t1">{title}</div>
          <div className="t2">
            <Dot status={status} />
            {srv?.name || "未连接"}
          </div>
        </div>
        <button className="icon-btn" onClick={() => setMenuOpen(true)} aria-label="会话操作" disabled={!sessionId}>
          <Icon name="dots" />
        </button>
        <button className="icon-btn" onClick={newChat} aria-label="新对话">
          <Icon name="plus" />
        </button>
      </header>
      {menuOpen && (
        <div className="sheet" onClick={() => setMenuOpen(false)}>
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>会话操作</h3>
            <div className="info-list">
              <button
                className="menu-row"
                onClick={() => {
                  setMenuOpen(false);
                  void branchSession().catch((e: any) => toastMsg(e?.message || "分叉失败"));
                }}
              >
                <span className="menu-title">分叉为新会话</span>
                <span className="menu-desc">从当前对话开一个分支，原会话不动</span>
              </button>
              <button
                className="menu-row"
                onClick={() => {
                  setMenuOpen(false);
                  if (!confirm("回退到最后一轮提问之前？\n最后一轮提问和它之后的回复都会被删除，不可恢复。")) return;
                  // rewindLastTurn 自己用 session.resume 快照定位 row_id；失败会 throw，必须 catch 避免未处理拒绝
                  void rewindLastTurn().catch((e: any) => toastMsg(e?.message || "回退失败"));
                }}
              >
                <span className="menu-title">回退上一轮</span>
                <span className="menu-desc">删除最后一轮提问及之后的回复</span>
              </button>
              <button
                className="menu-row"
                onClick={() => {
                  setMenuOpen(false);
                  setScreen("git");
                }}
              >
                <span className="menu-title">Git 改动</span>
                <span className="menu-desc">查看当前会话工作目录的未提交改动与 diff</span>
              </button>
            </div>
            <div className="sheet-actions">
              <button onClick={() => setMenuOpen(false)}>取消</button>
            </div>
          </div>
        </div>
      )}
    </>
  );
}

function UsageBar() {
  const usage = useStore((s) => s.usage);
  const u = usage?.usage || usage || {};
  const pct =
    u.context_percent != null
      ? u.context_percent
      : u.context_max && u.context_used != null
      ? Math.round((u.context_used / u.context_max) * 100)
      : null;
  const parts: string[] = [];
  if (pct != null) parts.push(`上下文 ${pct}%`);
  if (u.context_max && u.context_used != null)
    parts.push(`${Math.round(u.context_used / 1000)}k/${Math.round(u.context_max / 1000)}k`);
  if (u.avg_tps != null) parts.push(`${Math.round(u.avg_tps)} tok/s`);
  if (u.model) parts.push(String(u.model));
  if (u.cost_usd != null) parts.push(`$${Number(u.cost_usd).toFixed(3)}`);
  if (!parts.length) return null;
  return <div className="usagebar">{parts.join(" · ")}</div>;
}

function TodoBar() {
  const todos = useStore((s) => s.todos);
  const [open, setOpen] = useState(false);
  if (!todos || !todos.length) return null;
  const norm = todos.map((t: any) =>
    typeof t === "string"
      ? { content: t, status: "pending" }
      : { content: String(t.content || t.text || t.title || t.subject || JSON.stringify(t)), status: String(t.status || "pending") }
  );
  const done = norm.filter((t: any) => t.status === "completed" || t.status === "done").length;
  return (
    <div className={"todobar" + (open ? " open" : "")}>
      <button className="todo-head" onClick={() => setOpen(!open)}>
        <span>
          待办 {done}/{norm.length}
        </span>
        <span>{open ? "收起" : "展开"}</span>
      </button>
      {open && (
        <ul className="todo-list">
          {norm.map((t: any, i: number) => (
            <li key={i} className={t.status}>
              <span className="box">{t.status === "completed" || t.status === "done" ? "☑" : t.status === "in_progress" ? "◐" : "☐"}</span>
              {t.content}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}


function fmtAnyTime(v: any): string {
  if (!v) return "";
  let d: Date;
  if (typeof v === "number" || /^\d+(\.\d+)?$/.test(String(v))) {
    const n = Number(v);
    d = new Date(n < 1e12 ? n * 1000 : n);
  } else d = new Date(String(v));
  if (isNaN(d.getTime())) return "";
  return fmtTime(d.toISOString());
}

function snippetNodes(snip: string) {
  const parts = String(snip || "").replace(/\s+/g, " ").split(/(>>>|<<<)/);
  const out: any[] = [];
  let hi = false;
  parts.forEach((p, i) => {
    if (p === ">>>") {
      hi = true;
      return;
    }
    if (p === "<<<") {
      hi = false;
      return;
    }
    if (!p) return;
    out.push(hi ? <mark key={i}>{p}</mark> : p);
  });
  return out;
}

function ExportSheet({ data, onClose }: { data: { md: string; title: string }; onClose: () => void }) {
  const toastMsg = useStore((s) => s.toastMsg);
  const canShare = typeof navigator !== "undefined" && typeof (navigator as any).share === "function";
  const preview = data.md.length > 12000 ? data.md.slice(0, 12000) + "\n\n……（预览截断，复制/分享/下载是完整版）" : data.md;
  const doCopy = async () => {
    const ok = await copyText(data.md);
    toastMsg(ok ? "已复制 Markdown" : "复制失败");
  };
  const doShare = async () => {
    try {
      await (navigator as any).share({ title: data.title, text: data.md });
    } catch {
      /* 用户取消或无权限 */
    }
  };
  const doDownload = () => {
    try {
      const blob = new Blob([data.md], { type: "text/markdown;charset=utf-8" });
      const url = URL.createObjectURL(blob);
      const el = document.createElement("a");
      el.href = url;
      el.download = (data.title || "会话").replace(/[\\/:*?"<>|]/g, "_").slice(0, 60) + ".md";
      document.body.appendChild(el);
      el.click();
      el.remove();
      setTimeout(() => URL.revokeObjectURL(url), 5000);
      toastMsg("已开始下载");
    } catch {
      toastMsg("下载失败");
    }
  };
  return (
    <div className="sheet" onClick={onClose}>
      <div className="sheet-body exp-sheet" onClick={(e) => e.stopPropagation()}>
        <h3>导出对话</h3>
        <div className="muted" style={{ fontSize: 12 }}>
          {data.title} · Markdown · {data.md.length.toLocaleString()} 字符
        </div>
        <pre className="exp-pre">{preview}</pre>
        <div className="sheet-actions">
          <button onClick={onClose}>关闭</button>
          <button onClick={doCopy}>复制</button>
          {canShare ? (
            <button className="primary" onClick={doShare}>
              分享
            </button>
          ) : (
            <button className="primary" onClick={doDownload}>
              下载
            </button>
          )}
        </div>
        {canShare && (
          <button className="exp-dl" onClick={doDownload}>
            下载 .md 文件
          </button>
        )}
      </div>
    </div>
  );
}

function Drawer() {
  const open = useStore((s) => s.drawer);
  const sessions = useStore((s) => s.sessions);
  const sessionId = useStore((s) => s.sessionId);
  const setDrawer = useStore((s) => s.setDrawer);
  const openSession = useStore((s) => s.openSession);
  const newChat = useStore((s) => s.newChat);
  const setScreen = useStore((s) => s.setScreen);
  const renameSession = useStore((s) => s.renameSession);
  const deleteSession = useStore((s) => s.deleteSession);
  const pinSession = useStore((s) => s.pinSession);
  const exportSession = useStore((s) => s.exportSession);
  const toastMsg = useStore((s) => s.toastMsg);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const srv = servers.find((x) => x.id === currentId);
  const [q, setQ] = useState("");
  const [remote, setRemote] = useState<any[]>([]);
  const [remoteBusy, setRemoteBusy] = useState(false);
  const seqRef = useRef(0);
  const [exp, setExp] = useState<{ md: string; title: string } | null>(null);
  const [expBusy, setExpBusy] = useState(false);
  const [filter, setFilter] = useState<"all" | "computer" | "active" | "unread" | "pinned">("all");

  useEffect(() => {
    const k = q.trim();
    if (!k || !srv) {
      seqRef.current++;
      setRemote([]);
      setRemoteBusy(false);
      return;
    }
    const seq = ++seqRef.current;
    setRemoteBusy(true);
    const t = setTimeout(async () => {
      try {
        const r = await apiFetch(srv.url, `/api/sessions/search?q=${encodeURIComponent(k)}&limit=20`);
        if (seq !== seqRef.current) return;
        if (r.ok) {
          const j = await r.json();
          if (seq !== seqRef.current) return;
          setRemote(Array.isArray(j.results) ? j.results : []);
        } else setRemote([]);
      } catch {
        if (seq === seqRef.current) setRemote([]);
      } finally {
        if (seq === seqRef.current) setRemoteBusy(false);
      }
    }, 350);
    return () => clearTimeout(t);
  }, [q, srv?.url]);

  const counts = useMemo(
    () => ({
      all: sessions.length,
      computer: sessions.filter((s: any) => ["local", "desktop", "cli", "tui"].includes(String(s.source || ""))).length,
      active: sessions.filter((s: any) => s.is_active).length,
      unread: sessions.filter((s: any) => s.unread).length,
      pinned: sessions.filter((s: any) => s.pinned).length,
    }),
    [sessions]
  );
  const list = useMemo(() => {
    const k = q.trim().toLowerCase();
    let arr: any[] = sessions;
    if (filter === "computer")
      arr = arr.filter((s: any) => ["local", "desktop", "cli", "tui"].includes(String(s.source || "")));
    if (filter === "active") arr = arr.filter((s: any) => s.is_active);
    else if (filter === "unread") arr = arr.filter((s: any) => s.unread);
    else if (filter === "pinned") arr = arr.filter((s: any) => s.pinned);
    if (k)
      arr = arr.filter((s: any) =>
        String(s.title || s.summary || s.display_name || s.id).toLowerCase().includes(k)
      );
    return [...arr].sort((x: any, y: any) => Number(!!y.pinned) - Number(!!x.pinned));
  }, [sessions, q, filter]);

  const remoteList = useMemo(() => {
    const seen = new Set(list.map((s) => s.id));
    return remote.filter((r) => {
      const rid = String(r.id || r.session_id || "");
      return !!rid && !seen.has(rid);
    });
  }, [remote, list]);

  return (
    <>
      <div className={"mask" + (open ? " show" : "")} onClick={() => setDrawer(false)} />
      <aside className={"drawer" + (open ? " show" : "")}>
        <div className="drawer-top">
          <div className="brand">Hermes</div>
          <button className="new-btn" onClick={newChat}>
            <Icon name="plus" size={18} /> 新对话
          </button>
        </div>
        <input
          className="search"
          placeholder="搜索会话"
          value={q}
          onChange={(e) => setQ(e.target.value)}
        />
        <div className="fchips">
          {(
            [
              ["all", "全部", counts.all],
              ["computer", "电脑", counts.computer],
              ["active", "活跃", counts.active],
              ["unread", "未读", counts.unread],
              ["pinned", "置顶", counts.pinned],
            ] as [typeof filter, string, number][]
          ).map(([k, lab, n]) => (
            <button
              key={k}
              className={"fchip" + (filter === k ? " on" : "")}
              onClick={() => setFilter(k)}
            >
              {lab}
              {n ? ` ${n}` : ""}
            </button>
          ))}
        </div>
        <div className="sess-list">
          {list.length === 0 && remoteList.length === 0 && !remoteBusy && (
            <div className="empty-small">{q.trim() ? (remoteBusy ? "正在搜…" : "没搜到匹配的会话") : "还没有会话"}</div>
          )}
          {list.map((s) => (
            <button
              key={s.id}
              className={"sess" + (s.id === sessionId ? " on" : "")}
              onClick={() => {
                openSession(s.id);
                setDrawer(false);
              }}
            >
              <div className="st">
                <span className={"sdot" + (s.is_active ? " active" : "")} />
                <span className="st-text">{s.title || s.summary || s.display_name || String(s.id).slice(0, 18)}</span>
                {s.unread ? <span className="unread-badge">未读</span> : null}
              </div>
              <div className="sm">
                {fmtTime(s.last_active || s.last_activity_at || s.updated_at || s.started_at)}
                {s.pinned ? " · 置顶" : ""}
                {s.archived ? " · 已归档" : ""}
                {s.source === "cron" ? " · 定时" : s.source === "a2a" ? " · A2A" : ""}
                {s.message_count != null ? ` · ${s.message_count} 条` : ""}
              </div>
              <span className="sess-actions">
                <button
                  className="mini"
                  onClick={(e) => {
                    e.stopPropagation();
                    void pinSession(s.id, !s.pinned).catch((err: any) => toastMsg(err?.message || "置顶失败"));
                  }}
                >
                  {s.pinned ? "不顶" : "置顶"}
                </button>
                <button
                  className="mini"
                  onClick={(e) => {
                    e.stopPropagation();
                    const t = prompt("改个名字", s.title || s.summary || "");
                    if (t && t.trim()) void renameSession(s.id, t.trim()).catch((err: any) => toastMsg(err?.message || "改名失败"));
                  }}
                >
                  改
                </button>
                <button
                  className="mini"
                  disabled={expBusy}
                  onClick={async (e) => {
                    e.stopPropagation();
                    if (expBusy) return;
                    setExpBusy(true);
                    try {
                      const r = await exportSession(s.id);
                      if (r) setExp(r);
                    } catch (err: any) {
                      toastMsg(err?.message || "导出失败");
                    } finally {
                      setExpBusy(false);
                    }
                  }}
                >
                  导
                </button>
                <button
                  className="mini danger"
                  onClick={(e) => {
                    e.stopPropagation();
                    if (confirm("删除这个会话？")) void deleteSession(s.id).catch((err: any) => toastMsg(err?.message || "删除失败"));
                  }}
                >
                  删
                </button>
              </span>
            </button>
          ))}
          {q.trim() && (remoteBusy || remoteList.length > 0) && (
            <div className="sess-cap">{remoteBusy && remoteList.length === 0 ? "正在搜消息内容…" : "消息内容匹配"}</div>
          )}
          {remoteList.map((r) => {
            const rid = String(r.id || r.session_id || "");
            return (
              <button
                key={"r-" + rid}
                className="sess"
                onClick={() => {
                  openSession(rid);
                  setDrawer(false);
                }}
              >
                <div className="st">{r.title || r.display_name || rid.slice(0, 18)}</div>
                <div className="ssnip">{snippetNodes(r.snippet || "")}</div>
                <div className="sm">{fmtAnyTime(r.last_active || r.updated_at || r.started_at)} · 消息内容匹配</div>
              </button>
            );
          })}
        </div>
        <div className="drawer-bottom">
          <button onClick={() => setScreen("servers")}>
            <Icon name="server" size={18} /> 电脑与连接
          </button>
          <button onClick={() => setScreen("tasks")}>
            <Icon name="clock" size={18} /> 定时任务
          </button>
          <button onClick={() => setScreen("settings")}>
            <Icon name="gear" size={18} /> 设置
          </button>
        </div>
      </aside>
      {exp && createPortal(<ExportSheet data={exp} onClose={() => setExp(null)} />, document.body)}
    </>
  );
}

function fmtTime(iso?: string | number): string {
  if (!iso) return "";
  let v: any = iso;
  if (typeof iso === "number" || /^\d+(\.\d+)?$/.test(String(iso))) {
    const n = Number(iso);
    v = n < 1e12 ? n * 1000 : n;
  }
  const d = new Date(v);
  if (isNaN(d.getTime())) return String(iso).slice(0, 10);
  const now = new Date();
  const hh = String(d.getHours()).padStart(2, "0");
  const mm = String(d.getMinutes()).padStart(2, "0");
  if (d.toDateString() === now.toDateString()) return `${hh}:${mm}`;
  const y = new Date(now);
  y.setDate(now.getDate() - 1);
  if (d.toDateString() === y.toDateString()) return `昨天 ${hh}:${mm}`;
  return `${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}

function copyText(text: string): Promise<boolean> {
  return new Promise((resolve) => {
    const fallback = () => {
      try {
        const ta = document.createElement("textarea");
        ta.value = text;
        ta.style.position = "fixed";
        ta.style.opacity = "0";
        document.body.appendChild(ta);
        ta.focus();
        ta.select();
        const ok = document.execCommand("copy");
        document.body.removeChild(ta);
        resolve(ok);
      } catch {
        resolve(false);
      }
    };
    if (navigator.clipboard && window.isSecureContext) {
      navigator.clipboard.writeText(text).then(() => resolve(true)).catch(fallback);
    } else {
      fallback();
    }
  });
}

function toolBrief(t: any): string {
  const d = t.detail || "";
  if (typeof d !== "string" || !d.trim().startsWith("{")) return d;
  try {
    const o = JSON.parse(d);
    const v = o.command || o.path || o.file_path || o.pattern || o.query || o.url || o.description || o.prompt || "";
    return typeof v === "string" && v.trim() ? v.trim() : d;
  } catch {
    return d;
  }
}

let listenAudio: HTMLAudioElement | null = null;
let listenStop: (() => void) | null = null;

function MessageRow({ m, onRetry }: { m: any; onRetry?: (m: any) => void }) {
  const [copied, setCopied] = useState(false);
  const [showReason, setShowReason] = useState(false);
  const [speaking, setSpeaking] = useState(false);
  const toggleSpeak = async () => {
    const toastMsg = useStore.getState().toastMsg;
    if (speaking) {
      try {
        listenStop?.();
      } catch {}
      return;
    }
    try {
      listenStop?.();
    } catch {}
    let active = true;
    const myStop = () => {
      if (!active) return;
      active = false;
      try {
        listenAudio?.pause();
      } catch {}
      if (listenAudio) {
        try {
          listenAudio.src = "";
        } catch {}
      }
      listenAudio = null;
      try {
        const ms = (navigator as any).mediaSession;
        if (ms) ms.metadata = null;
      } catch {}
      if (listenStop === myStop) listenStop = null;
      setSpeaking(false);
    };
    listenStop = myStop;
    setSpeaking(true);
    const text = String(m.text || "").trim();
    try {
      const st = useStore.getState();
      const srv = st.servers.find((x: any) => x.id === st.currentId);
      if (!srv) throw new Error("未连接");
      const r = await apiFetch(srv.url, "/api/audio/speak", {
        method: "POST",
        body: JSON.stringify({ text: text.slice(0, 4000) }),
      });
      if (!active) return;
      if (!r.ok) {
        let d = "";
        try {
          d = (await r.json()).detail || "";
        } catch {}
        throw new Error(String(d || r.status));
      }
      const j = await r.json();
      if (!j?.data_url) throw new Error("没有音频");
      const au = new Audio(j.data_url);
      listenAudio = au;
      try {
        const ms = (navigator as any).mediaSession;
        if (ms) {
          const MM: any = (window as any).MediaMetadata;
          if (MM) ms.metadata = new MM({ title: "Hermes 朗读", artist: String(m.text || "").slice(0, 40), album: "Hermes" });
          ms.setActionHandler?.("stop", () => {
            try {
              listenStop?.();
            } catch {}
          });
          ms.setActionHandler?.("pause", () => {
            try {
              au.pause();
            } catch {}
          });
          ms.setActionHandler?.("play", () => {
            void au.play().catch(() => {});
          });
        }
      } catch {}
      au.onended = () => {
        if (listenStop === myStop) myStop();
      };
      au.onerror = () => {
        if (listenStop === myStop) {
          myStop();
          toastMsg("播放失败");
        }
      };
      await au.play();
    } catch (e: any) {
      if (!active) return;
      // 服务端 TTS 不可用时退回浏览器自带朗读
      const synth: any = typeof window !== "undefined" ? (window as any).speechSynthesis : null;
      if (synth && typeof SpeechSynthesisUtterance !== "undefined") {
        try {
          synth.cancel();
          const u = new SpeechSynthesisUtterance(text.slice(0, 2000));
          u.lang = "zh-CN";
          u.onend = () => {
            if (listenStop === myStop) myStop();
          };
          u.onerror = () => {
            if (listenStop === myStop) myStop();
          };
          synth.speak(u);
          return;
        } catch {}
      }
      myStop();
      toastMsg("朗读失败：" + String(e?.message || e).slice(0, 60));
    }
  };
  const copy = async () => {
    if (await copyText(m.text || "")) {
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    }
  };
  if (m.role === "user") {
    return (
      <div className="msg user">
        <div className="bubble">
          {m.text}
          {m.atts && m.atts.length > 0 && (
            <div className="atts">
              {m.atts.map((a: string, i: number) => (
                <span className="att" key={i}>
                  📎 {a}
                </span>
              ))}
            </div>
          )}
        </div>
        {m.failed && (
          <div className="msg-failed">
            发送失败
            {onRetry && (
              <button onClick={() => onRetry(m)}>重试</button>
            )}
          </div>
        )}
      </div>
    );
  }
  return (
    <div className="msg bot">
      {m.reasoning && (
        <div className={"reason" + (showReason ? " open" : "")}>
          <button className="reason-head" onClick={() => setShowReason(!showReason)}>
            {m.streaming && !m.text ? "思考中…" : "思考过程"}
            <span>{showReason ? "收起" : "展开"}</span>
          </button>
          {showReason && <div className="reason-body">{m.reasoning}</div>}
        </div>
      )}
      {m.tools && m.tools.length > 0 && (
        <div className="tools">
          {m.tools.map((t: any) => (
            <div key={t.id} className={"tool " + t.status}>
              <span className="tn">{t.name}</span>
              {t.dur && <span className="tdur">{t.dur}</span>}
              {toolBrief(t) && <span className="td">{toolBrief(t)}</span>}
            </div>
          ))}
        </div>
      )}
      {m.text ? (
        <Markdown text={m.text} />
      ) : !(m.tools && m.tools.length) && !m.reasoning ? (
        <span className="thinking">思考中…</span>
      ) : null}
      {m.error && (
        <div className="msg-error">
          {m.error}
          {!m.streaming && onRetry && (
            <button className="msg-retry" onClick={() => onRetry(m)}>重试</button>
          )}
        </div>
      )}
      {m.streaming && m.text && <span className="cursor" />}
      {!m.streaming && m.text && (
        <div className="msg-actions">
          <button onClick={toggleSpeak}>{speaking ? "停止" : "朗读"}</button>
          <button onClick={copy}>{copied ? "已复制" : "复制"}</button>
        </div>
      )}
    </div>
  );
}

function ClarifyPanel({ a }: { a: any }) {
  const respondClarify = useStore((s) => s.respondClarify);
  const qs: any[] = (a.questions?.length
    ? a.questions
    : a.question
    ? [{ qid: "q0", question: a.question, choices: a.choices || [], multi_select: !!a.multi_select }]
    : []
  ).map((q: any, i: number) => ({ ...q, qid: q.qid || `q${i}` }));
  const cid = a.srq_id || a.id || a.prompt_id;
  const [step, setStep] = useState(0);
  const [answers, setAnswers] = useState<Record<string, any>>({});
  const [multi, setMulti] = useState<Record<string, string[]>>({});
  const [other, setOther] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");

  useEffect(() => {
    setStep(0);
    setAnswers({});
    setMulti({});
    setOther("");
    setBusy(false);
    setErr("");
  }, [cid]);

  const q = qs[Math.min(step, qs.length - 1)];
  if (!q) return null;
  const qid = q.qid;
  const choices: string[] = q.choices || [];
  const isMulti = !!q.multi_select;
  const last = step >= qs.length - 1;

  const answer = async (val: any) => {
    if (busy) return;
    setErr("");
    const next = { ...answers, [qid]: val };
    if (!last) {
      setAnswers(next);
      setStep(step + 1);
      setOther("");
      return;
    }
    setBusy(true);
    setAnswers(next);
    try {
      // await 提交：失败时保留题卡、复位 busy 并提示，避免 lock 死和 unhandled rejection
      await respondClarify(cid, next);
    } catch (e: any) {
      setErr(e?.message || "提交失败，请重试");
      setBusy(false);
    }
  };
  const custom = () => {
    const t = other.trim();
    if (t) answer(t);
  };

  return (
    <div className="approval clarify">
      <div className="ap-head">
        <span className="ap-badge">要你回答</span>
        {qs.length > 1 && <span className="ap-step">{step + 1}/{qs.length}</span>}
        {q.question}
      </div>
      {err && (
        <div className="muted" style={{ padding: "6px 12px", color: "#e5484d" }}>
          {err}
        </div>
      )}
      {isMulti ? (
        <div className="ap-actions">
          {choices.map((c: string) => {
            const cur = multi[qid] || [];
            const on = cur.includes(c);
            return (
              <button
                key={c}
                className={on ? "ok sel" : "ok"}
                onClick={() =>
                  setMulti((prev) => {
                    const pc = prev[qid] || [];
                    return { ...prev, [qid]: pc.includes(c) ? pc.filter((x) => x !== c) : [...pc, c] };
                  })
                }
              >
                {on ? "✓ " : ""}{c}
              </button>
            );
          })}
          <button className="ok" disabled={!(multi[qid] || []).length || busy} onClick={() => answer(multi[qid] || [])}>
            确定
          </button>
        </div>
      ) : (
        choices.length > 0 && (
          <div className="ap-actions">
            {choices.map((c: string) => (
              <button key={c} className="ok" disabled={busy} onClick={() => answer(c)}>
                {c}
              </button>
            ))}
          </div>
        )
      )}
      <div className="clar-other">
        <input
          value={other}
          onChange={(e: any) => setOther(e.target.value)}
          placeholder={choices.length ? "也可以自己写答案…" : "输入你的回答…"}
          onKeyDown={(e: any) => {
            if (e.nativeEvent?.isComposing || e.keyCode === 229) return;
            if (e.key === "Enter") {
              e.preventDefault();
              custom();
            }
          }}
        />
        <button className="ok" disabled={!other.trim() || busy} onClick={custom}>回答</button>
        <button className="deny" disabled={busy} onClick={() => answer(null)}>跳过</button>
      </div>
      {qs.length > 1 && step > 0 && (
        <button className="clar-back" disabled={busy} onClick={() => { setStep(step - 1); setOther(""); }}>
          上一题
        </button>
      )}
    </div>
  );
}

function requestNotifyPermission() {
  try {
    if (typeof Notification !== "undefined" && Notification.permission === "default") {
      void Notification.requestPermission();
    }
  } catch {}
}

function ApprovalBar() {
  const approvals = useStore((s) => s.approvals);
  const respond = useStore((s) => s.respondApproval);
  const toastMsg = useStore((s) => s.toastMsg);
  const [busyId, setBusyId] = useState<string | null>(null);
  const firstId = approvals[0] ? approvals[0].request_id || approvals[0].prompt_id || approvals[0].id : "";
  useEffect(() => {
    setBusyId((cur) => (cur === firstId ? cur : null));
  }, [firstId]);
  if (!approvals.length) return null;
  const a = approvals[0];
  if (a.kind === "clarify") return <ClarifyPanel a={a} />;
  const rawChoices: string[] = a.allowed_choices?.length
    ? a.allowed_choices
    : a.choices?.length
    ? a.choices
    : ["once", "session", "deny"];
  const label: Record<string, string> = {
    once: "允许一次",
    session: "本会话允许",
    always: "总是允许",
    deny: "拒绝",
  };
  const id = a.request_id || a.prompt_id || a.id;
  const busy = busyId === id;
  const choose = async (c: string) => {
    if (busy) return;
    setBusyId(id);
    try {
      await respond(id, c);
    } catch (e: any) {
      // 失败时 approval 不会被移除，卡片保留并提示重试
      toastMsg(e?.message || "审批提交失败，请重试");
    } finally {
      setBusyId((cur) => (cur === id ? null : cur));
    }
  };
  const tool = a.tool_name || a.pattern_key || "工具调用";
  return (
    <div className="approval">
      <div className="ap-head">
        <span className="ap-badge">待批准</span>
        {tool}
        {a.pattern_key && a.tool_name && a.pattern_key !== a.tool_name && (
          <span className="ap-key">{a.pattern_key}</span>
        )}
        {approvals.length > 1 && <span className="ap-more">+{approvals.length - 1}</span>}
      </div>
      {a.description && <div className="ap-desc">{a.description}</div>}
      {a.command && <pre className="ap-cmd">{a.command}</pre>}
      <div className="ap-actions">
        {rawChoices.map((c) => (
          <button
            key={c}
            className={c === "deny" ? "deny" : "ok"}
            disabled={busy}
            title={
              c === "once"
                ? "只允许这一次"
                : c === "session"
                ? "本会话内同类请求不再询问"
                : c === "always"
                ? "永久允许（写入规则）"
                : c === "deny"
                ? "拒绝"
                : c
            }
            onClick={() => choose(c)}
          >
            {label[c] || c}
          </button>
        ))}
      </div>
    </div>
  );
}

// 草稿 key 作用域见 next/draftKey.ts：新 key = hermes.ndraft.<serverId>:<profile>.<sid|__new__>，
// 写新 key 时同步旧版面 hermes.draft.<sid|__new__> 镜像（旧 UI 兼容）。

function Chat() {
  const messages = useStore((s) => s.messages);
  const streaming = useStore((s) => s.streaming);
  const error = useStore((s) => s.error);
  const send = useStore((s) => s.send);
  const stop = useStore((s) => s.stop);
  const busy = useStore((s) => s.busy);
  const queued = useStore((s) => s.queued);
  const enqueueMessage = useStore((s) => s.enqueueMessage);
  const removeQueued = useStore((s) => s.removeQueued);
  const sessionId = useStore((s) => s.sessionId);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const status = useStore((s) => s.status);
  const cached = useStore((s) => s.cached);
  const attachments = useStore((s) => s.attachments);
  const uploading = useStore((s) => s.uploading);
  const attachFile = useStore((s) => s.attachFile);
  const removeAttachment = useStore((s) => s.removeAttachment);
  const [text, setText] = useState("");
  // 草稿作用域：与新版一致，按 serverId + profile 分开，切电脑/profile 不串草稿
  const draftSrv = servers.find((x) => x.id === currentId) || servers[0];
  const draftScope = draftScopeOf(draftSrv);
  const draftSid = sessionId || "";
  const draftKey = scopedDraftKey(draftSid, draftScope);
  const draftKeyRef = useRef({ key: draftKey, sid: draftSid, scope: draftScope });
  const textRef = useRef(text);
  textRef.current = text;
  const savedDraftRef = useRef("");
  const toastMsg = useStore((s) => s.toastMsg);
  const [recording, setRecording] = useState(false);
  const [transcribing, setTranscribing] = useState(false);
  const recRef = useRef<MediaRecorder | null>(null);
  const recTimerRef = useRef<number | null>(null);
  const audioPickRef = useRef<HTMLInputElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const taRef = useRef<HTMLTextAreaElement>(null);
  const fileRef = useRef<HTMLInputElement>(null);
  const draftIncoming = useStore((s) => s.draftIncoming);
  const setDraftIncoming = useStore((s) => s.setDraftIncoming);
  const loadingSession = useStore((s) => s.loadingSession);
  const slash = useStore((s) => s.slash);
  const stickRef = useRef(true);
  const [atBottom, setAtBottom] = useState(true);
  const slashQ = text.startsWith("/") && !/\s/.test(text) ? text.slice(1).toLowerCase() : null;
  const slashRows =
    slashQ === null
      ? []
      : slash
          .filter((c) => c.name.replace(/^\//, "").toLowerCase().startsWith(slashQ))
          .slice(0, 8);

  useEffect(() => {
    if (!draftIncoming) return;
    setDraftIncoming("");
    // 设置里开了"分享直发"：不再填进输入框，直接发出去
    if (localStorage.getItem("hermes.shareAutoSend") === "1") {
      void send(draftIncoming).catch((e: any) => toastMsg(e?.message || "发送失败"));
      return;
    }
    setText((t) => (t.trim() ? t.replace(/\s+$/, "") + "\n" : "") + draftIncoming);
    requestAnimationFrame(() => taRef.current?.focus());
  }, [draftIncoming, setDraftIncoming, send]);

  useEffect(() => {
    // 切会话 / 切电脑（profile）：上一份草稿落回它自己的作用域，再载入新作用域的草稿
    const prev = draftKeyRef.current;
    if (prev.key !== draftKey) {
      try {
        writeDraft(prev.sid, textRef.current, prev.scope);
      } catch {}
    }
    draftKeyRef.current = { key: draftKey, sid: draftSid, scope: draftScope };
    let v = "";
    try {
      v = readDraft(draftSid, draftScope);
    } catch {}
    savedDraftRef.current = v;
    setText(v);
  }, [draftKey, draftSid, draftScope]);

  useEffect(() => {
    if (text === savedDraftRef.current) return;
    savedDraftRef.current = text;
    try {
      const d = draftKeyRef.current;
      writeDraft(d.sid, text, d.scope);
    } catch {}
  }, [text]);

  const jumpBottom = () => {
    const el = listRef.current;
    if (el) el.scrollTop = el.scrollHeight;
    stickRef.current = true;
    setAtBottom(true);
  };

  useEffect(() => {
    const el = listRef.current;
    if (el && stickRef.current) el.scrollTop = el.scrollHeight;
  }, [messages, loadingSession]);

  useEffect(() => {
    // 切会话：回到最底
    stickRef.current = true;
    setAtBottom(true);
  }, [sessionId]);

  useEffect(() => {
    const ta = taRef.current;
    if (!ta) return;
    ta.style.height = "auto";
    ta.style.height = Math.min(ta.scrollHeight, 140) + "px";
  }, [text]);

  const doTranscribe = async (blob: Blob) => {
    setTranscribing(true);
    try {
      if (blob.size > 20 * 1024 * 1024) {
        toastMsg("录音太长了，分几次说");
        return;
      }
      const bytes = new Uint8Array(await blob.arrayBuffer());
      let bin = "";
      const CH = 0x8000;
      for (let i = 0; i < bytes.length; i += CH) {
        bin += String.fromCharCode.apply(null, bytes.subarray(i, i + CH) as any);
      }
      const mime = blob.type || "audio/webm";
      const res = await useStore.getState().transcribeAudio(`data:${mime};base64,${btoa(bin)}`, mime);
      if (!res.ok) {
        toastMsg("转写失败：" + (res.error || ""));
        return;
      }
      const t = (res.transcript || "").trim();
      if (!t) {
        toastMsg("没听清，再说一次");
        return;
      }
      setText((prev) => (prev.trim() ? prev.replace(/\s+$/, "") + "\n" + t : t));
      requestAnimationFrame(() => taRef.current?.focus());
    } catch {
      toastMsg("转写失败");
    } finally {
      setTranscribing(false);
    }
  };

  const startRec = async () => {
    if (recording || transcribing) return;
    try {
      if (!navigator.mediaDevices?.getUserMedia || typeof MediaRecorder === "undefined") {
        // 局域网 http 不是安全上下文：拿不到麦克风 API，改用系统录音/音频文件
        toastMsg("选一段录音或音频文件，自动转成文字");
        audioPickRef.current?.click();
        return;
      }
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true },
      });
      const mr = new MediaRecorder(stream);
      const chunks: Blob[] = [];
      mr.ondataavailable = (ev) => {
        if (ev.data && ev.data.size) chunks.push(ev.data);
      };
      mr.onstop = async () => {
        stream.getTracks().forEach((tr) => tr.stop());
        const blob = new Blob(chunks, { type: mr.mimeType || "audio/webm" });
        if (!blob.size) {
          toastMsg("没录到声音");
          return;
        }
        await doTranscribe(blob);
      };
      mr.start();
      recRef.current = mr;
      setRecording(true);
      recTimerRef.current = window.setTimeout(() => {
        if (recRef.current) {
          recRef.current = null;
          setRecording(false);
          try {
            if (mr.state !== "inactive") mr.stop();
          } catch {}
          toastMsg("已到 60 秒，自动结束录音");
        }
      }, 60000);
    } catch (e: any) {
      toastMsg("麦克风不可用：" + (e?.name || "被拒绝") + "，改用录音文件");
      audioPickRef.current?.click();
    }
  };

  const stopRec = () => {
    const mr = recRef.current;
    recRef.current = null;
    setRecording(false);
    if (recTimerRef.current) {
      clearTimeout(recTimerRef.current);
      recTimerRef.current = null;
    }
    try {
      if (mr && mr.state !== "inactive") mr.stop();
    } catch {}
  };

  useEffect(() => {
    return () => {
      if (recTimerRef.current) clearTimeout(recTimerRef.current);
      const mr = recRef.current;
      recRef.current = null;
      try {
        if (mr && mr.state !== "inactive") mr.stop();
      } catch {}
    };
  }, []);

  const submit = async () => {
    const t = text.trim();
    if (!t && !attachments.length) return;
    if (streaming || busy) {
      if (attachments.length) {
        toastMsg("本轮还在跑，附件等结束后再发");
        return;
      }
      enqueueMessage(t);
      setText("");
      toastMsg("已排队，本轮结束后自动发送");
      return;
    }
    setText("");
    try {
      await send(t);
    } catch (e: any) {
      toastMsg(e?.message || "发送失败");
    }
  };

  return (
    <div className="chat">
      <div
        className="msgs"
        ref={listRef}
        onScroll={(e) => {
          const el = e.currentTarget;
          const near = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
          stickRef.current = near;
          setAtBottom(near);
        }}
      >
        {status !== "online" && messages.length > 0 && (
          <div className="banner">
            {status === "connecting" ? "正在重连…" : "已断开，正在重连…"}
            {cached ? "（显示缓存）" : ""}
          </div>
        )}
        {loadingSession && messages.length === 0 && (
          <div className="skel">
            <div className="skel-line" />
            <div className="skel-line short" />
            <div className="skel-line" />
          </div>
        )}
        {messages.length === 0 && !loadingSession && (
          <div className="hero">
            <div className="logo">◆</div>
            <h1>有什么可以帮你的？</h1>
            <p>任务跑在电脑上，这里只管说</p>
            {status !== "online" && (
              <div className="hint">
                {status === "connecting" ? "正在连接…" : "没连上，去「电脑与连接」看看"}
              </div>
            )}
          </div>
        )}
        {messages.map((m) => (
          <MessageRow
            key={m.id}
            m={m}
            onRetry={(mm) => {
              const prev = messages;
              const idx = prev.findIndex((x) => x.id === mm.id);
              if (mm.role === "user") {
                useStore.setState({ messages: prev.filter((x) => x.id !== mm.id) });
                void send(mm.text).catch((e: any) => toastMsg(e?.message || "发送失败"));
                return;
              }
              // 助手消息失败/中断：去掉这条坏消息，用上一条用户消息重发（不重复用户气泡）
              let j = idx - 1;
              while (j >= 0 && prev[j].role !== "user") j--;
              if (j < 0) return;
              const u = prev[j];
              useStore.setState({ messages: prev.filter((x) => x.id !== mm.id) });
              void send(u.text, { noUserEcho: true }).catch((e: any) => toastMsg(e?.message || "发送失败"));
            }}
          />
        ))}
        {error && (
          <div className="errbar">
            {error}
            <button onClick={() => useStore.getState().setError("")} aria-label="关闭">
              ×
            </button>
          </div>
        )}
      </div>
      {!atBottom && messages.length > 0 && (
        <button className="to-bottom" onClick={jumpBottom} aria-label="回到底部">
          ↓
        </button>
      )}
      <TodoBar />
      <ApprovalBar />
      <div className="composer">
        {slashQ !== null && slashRows.length > 0 && (
          <div className="slash-list">
            {slashRows.map((c) => (
              <button
                key={c.name}
                className="slash-item"
                onClick={() => {
                  setText(c.name + " ");
                  requestAnimationFrame(() => taRef.current?.focus());
                }}
              >
                <span className="sn">{c.name}</span>
                <span className="sd">{c.desc}</span>
              </button>
            ))}
          </div>
        )}
        {queued.length > 0 && (
          <div className="queue-list">
            <div className="queue-head">排队中 · 本轮结束后自动发送（{queued.length}）</div>
            {queued.map((q: any, i: number) => (
              <div className="queue-row" key={q.id}>
                <span className="queue-text">
                  {i + 1}. {q.text}
                </span>
                <button onClick={() => removeQueued(q.id)} aria-label="移除排队">
                  ×
                </button>
              </div>
            ))}
          </div>
        )}
        {attachments.length > 0 && (
          <div className="chips">
            {attachments.map((a, i) => (
              <span className="chip" key={i}>
                <span className="chip-name">{a.name}</span>
                <button onClick={() => removeAttachment(i)} aria-label="移除">
                  ×
                </button>
              </span>
            ))}
          </div>
        )}
        <div className="input-wrap">
          <button
            className="attach"
            onClick={() => fileRef.current?.click()}
            disabled={uploading}
            aria-label="添加附件"
          >
            {uploading ? "…" : "+"}
          </button>
          <textarea
            ref={taRef}
            rows={1}
            value={text}
            placeholder={
              recording
                ? "正在录音…点右侧红点结束"
                : transcribing
                ? "识别中…"
                : status === "online"
                ? "发消息…"
                : "未连接"
            }
            enterKeyHint="send"
            onChange={(e) => setText(e.target.value)}
            onKeyDown={(e) => {
              // 中文输入法组字时的 Enter 是上屏，不是发送
              if (e.nativeEvent.isComposing || (e.nativeEvent as any).keyCode === 229) return;
              if (e.key === "Enter" && !e.shiftKey) {
                e.preventDefault();
                submit();
              }
            }}
          />
          <button
            className={"attach mic" + (recording ? " rec" : "")}
            onClick={() => (recording ? stopRec() : startRec())}
            disabled={transcribing || status !== "online"}
            aria-label={recording ? "停止录音" : "语音输入"}
          >
            {transcribing ? "…" : recording ? <span className="recdot" /> : <Icon name="mic" size={18} />}
          </button>
          <button
            className={"send" + (streaming && !text.trim() ? " stop" : "")}
            onClick={() => (streaming && !text.trim() ? stop() : submit())}
            disabled={!(streaming && !text.trim()) && !text.trim() && !attachments.length}
            aria-label={streaming && !text.trim() ? "停止" : streaming ? "排队发送" : "发送"}
          >
            <Icon name={streaming && !text.trim() ? "stop" : "up"} size={18} />
          </button>
        </div>
        <input
          ref={fileRef}
          type="file"
          hidden
          multiple
          onChange={async (e) => {
            const files = Array.from(e.target.files || []);
            e.target.value = "";
            for (const f of files) await attachFile(f);
          }}
        />
        <input
          ref={audioPickRef}
          type="file"
          hidden
          accept="audio/*"
          onChange={async (e) => {
            const f = e.target.files?.[0];
            e.target.value = "";
            if (f) await doTranscribe(f);
          }}
        />
        <div className="composer-foot">Enter 发送 · 忙时自动排队 · 话筒语音输入</div>
      </div>
    </div>
  );
}

function ServersScreen() {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const selectServer = useStore((s) => s.selectServer);
  const upsertServer = useStore((s) => s.upsertServer);
  const removeServer = useStore((s) => s.removeServer);
  const setScreen = useStore((s) => s.setScreen);
  const status = useStore((s) => s.status);
  const [editing, setEditing] = useState<ServerEntry | null>(null);
  const [probing, setProbing] = useState<string>("");

  const startNew = () =>
    setEditing({ id: uid(), name: "", url: "", username: "", profile: "default" });

  const probe = async (s: ServerEntry) => {
    setProbing(s.id);
    try {
      // 跨机探测：别的电脑 ≠ 当前 origin，普通 fetch 会被 CORS 挡；no-cors 只看网络是否可达
      const r = await fetch(normalizeBase(s.url) + "/api/status", { credentials: "omit", mode: "no-cors" });
      if (r.type === "opaque" || r.ok) {
        useStore.getState().toastMsg("这台电脑有响应");
        upsertServer({ ...s, lastUsed: Date.now() });
      } else {
        useStore.getState().toastMsg(`有响应但状态 ${r.status}`);
      }
    } catch {
      useStore.getState().toastMsg("连不上，检查地址或防火墙");
    } finally {
      setProbing("");
    }
  };

  return (
    <div className="page">
      <header className="page-head">
        <button className="icon-btn" onClick={() => setScreen("chat")}>
          <Icon name="back" />
        </button>
        <h2>电脑与连接</h2>
        <button className="icon-btn" onClick={startNew}>
          <Icon name="plus" />
        </button>
      </header>
      <div className="page-body">
        {servers.length === 0 && <div className="empty-small">还没有添加电脑</div>}
        {servers.map((s) => (
          <div key={s.id} className={"srv-row" + (s.id === currentId ? " on" : "")}>
            <button
              className="srv-main"
              onClick={() => {
                const target = normalizeBase(s.url);
                if (target === location.origin) {
                  void selectServer(s.id).catch((e: any) =>
                    useStore.getState().toastMsg(e?.message || "切换电脑失败")
                  );
                  setScreen("chat");
                } else {
                  // 换一台电脑＝整页跳到那台（同源铁律：cookie / WS 都认当前 origin）
                  upsertServer({ ...s, lastUsed: Date.now() });
                  location.href = target + "/";
                }
              }}
            >
              <div className="srv-name">
                <Dot status={s.id === currentId ? status : "idle"} />
                {s.name || s.url}
              </div>
              <div className="srv-url">{s.url}</div>
            </button>
            <button className="mini" onClick={() => probe(s)}>
              {probing === s.id ? "…" : "测"}
            </button>
            <button className="mini" onClick={() => setEditing(s)}>
              改
            </button>
            <button
              className="mini danger"
              onClick={() => {
                if (confirm("删除这台电脑的连接配置？")) removeServer(s.id);
              }}
            >
              删
            </button>
          </div>
        ))}

        <div className="tipcard">
          <h3>怎么填地址</h3>
          <p>
            同一 Wi-Fi：<code>192.168.x.x:9119</code>
            <br />
            外网：<code>https://你的域名</code>（需先做隧道）
            <br />
            组网：Tailscale 的 <code>100.x.x.x:9119</code>
          </p>
        </div>
      </div>

      {editing && (
        <div className="sheet">
          <div className="sheet-body">
            <h3>{servers.some((x) => x.id === editing.id) ? "编辑电脑" : "添加电脑"}</h3>
            <label>
              名称
              <input
                value={editing.name}
                onChange={(e) => setEditing({ ...editing, name: e.target.value })}
                placeholder="家里台式"
              />
            </label>
            <label>
              地址
              <input
                value={editing.url}
                onChange={(e) => setEditing({ ...editing, url: e.target.value })}
                placeholder="192.168.1.10:9119"
                autoCapitalize="none"
                autoCorrect="off"
              />
            </label>
            <label>
              用户名
              <input
                value={editing.username || ""}
                onChange={(e) => setEditing({ ...editing, username: e.target.value })}
                placeholder="txy"
                autoCapitalize="none"
              />
            </label>
            <label>
              Profile
              <input
                value={editing.profile}
                onChange={(e) => setEditing({ ...editing, profile: e.target.value })}
                placeholder="default"
              />
            </label>
            <div className="sheet-actions">
              <button onClick={() => setEditing(null)}>取消</button>
              <button
                className="primary"
                onClick={async () => {
                  if (!editing.url.trim()) return;
                  const id = editing.id;
                  const isCurrent = id === currentId;
                  upsertServer(editing);
                  setEditing(null);
                  if (isCurrent) {
                    // upsertServer 不再自动重连，当前电脑地址/Profile 改了由这里明确重连
                    try {
                      await selectServer(id);
                      useStore.getState().toastMsg("已保存");
                    } catch (e: any) {
                      useStore.getState().toastMsg(e?.message || "已保存，但重连失败");
                    }
                  }
                }}
              >
                保存
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

function cronStateLabel(j: any): string {
  const s = String(j?.state || "").toLowerCase();
  if (j?.enabled === false || s === "paused") return "已暂停";
  if (s === "running") return "运行中";
  if (s === "scheduled" || s === "active" || j?.enabled) return "已启用";
  return s || "—";
}

function cronScheduleExpr(j: any): string {
  const s = j?.schedule;
  const e = s?.expr ?? s?.expression ?? (typeof s === "string" ? s : "");
  return typeof e === "string" ? e.trim() : "";
}

function cronScheduleDisplay(j: any): string {
  const d = j?.schedule_display ?? j?.schedule?.display ?? "";
  return typeof d === "string" ? d.trim() : "";
}

// 旧界面 cron 校验：字段级校验，对齐新界面 TasksScreen 的规则
const CRON_MONTHS: Record<string, number> = {
  JAN: 1,
  FEB: 2,
  MAR: 3,
  APR: 4,
  MAY: 5,
  JUN: 6,
  JUL: 7,
  AUG: 8,
  SEP: 9,
  OCT: 10,
  NOV: 11,
  DEC: 12,
};

const CRON_WEEKDAYS: Record<string, number> = {
  SUN: 0,
  MON: 1,
  TUE: 2,
  WED: 3,
  THU: 4,
  FRI: 5,
  SAT: 6,
};

type CronFieldSpec = {
  min: number;
  max: number;
  names?: Record<string, number>;
  // 日字段：L / LW / L-n / nW；周字段：L / nL（NAMEL）
  allowLast?: boolean;
  // 日字段专属：LW / nW（周字段 nL 不受影响）
  allowWeekday?: boolean;
};

function cronFieldValue(tok: string, spec: CronFieldSpec): number | null {
  if (!tok) return null;
  if (spec.names) {
    const up = tok.toUpperCase();
    if (Object.prototype.hasOwnProperty.call(spec.names, up)) return spec.names[up];
  }
  if (!/^\d+$/.test(tok)) return null;
  const n = Number(tok);
  return n >= spec.min && n <= spec.max ? n : null;
}

// 普通项：*、单值、a-b 范围，可带 /step；月/周名大小写不敏感
function cronPlainItemOk(item: string, spec: CronFieldSpec, span: number): boolean {
  const slash = item.split("/");
  if (slash.length > 2) return false;
  const base = slash[0];
  if (!base) return false;
  if (slash.length === 2) {
    // */step 或 范围/step、单值/step：step 必须是正整数且不超过字段跨度
    if (!/^\d+$/.test(slash[1])) return false;
    const step = Number(slash[1]);
    if (step < 1 || step > span) return false;
  }
  if (base === "*") return true;
  const range = base.split("-");
  if (range.length === 2) {
    if (!range[0] || !range[1]) return false;
    const a = cronFieldValue(range[0], spec);
    const b = cronFieldValue(range[1], spec);
    return a !== null && b !== null && a <= b;
  }
  if (range.length > 2) return false;
  return cronFieldValue(base, spec) !== null;
}

function cronItemOk(item: string, spec: CronFieldSpec): boolean {
  const up = item.toUpperCase();
  const span = spec.max - spec.min + 1;
  // 先按普通项解析：完整月/周名（JUL、WED 等）在这里直接通过，不能因含 L/W 被当扩展误拒
  if (cronPlainItemOk(item, spec, span)) return true;
  if (spec.allowLast && up === "L") return true;
  if (spec.allowLast && spec.allowWeekday) {
    if (up === "LW") return true;
    const mMinus = /^L-(\d+)$/.exec(up);
    if (mMinus) {
      const n = Number(mMinus[1]);
      return n >= 1 && n <= spec.max;
    }
    const mW = /^(\d+)W$/.exec(up);
    if (mW) {
      const n = Number(mW[1]);
      return n >= spec.min && n <= spec.max;
    }
    // 日字段不接受 5L（croniter 的 nL 只属于周字段）
    return false;
  }
  if (spec.allowLast && !spec.allowWeekday) {
    // 周字段：nL / NAMEL（如 5L、FRIL）；L-3 之类的日字段偏移不属于周字段
    if (up.includes("-") || up.includes("/")) return false;
    if (up.endsWith("L")) {
      const left = up.slice(0, -1);
      return !!left && cronFieldValue(left, spec) !== null;
    }
  }
  return false;
}

function cronFieldOk(part: string, spec: CronFieldSpec): boolean {
  if (!part) return false;
  const items = part.split(",");
  if (items.some((x) => !x)) return false;
  return items.every((item) => cronItemOk(item, spec));
}

function isValidCronExpr(v: string): boolean {
  const parts = v.trim().split(/\s+/).filter(Boolean);
  if (parts.length !== 5 && parts.length !== 6) return false;
  // 后端预筛只接受这些字符：拒绝 #、? 以及其它扩展符号
  if (parts.some((p) => !/^[A-Za-z0-9*\-,/]+$/.test(p))) return false;
  const sec: CronFieldSpec = { min: 0, max: 59 };
  const min: CronFieldSpec = { min: 0, max: 59 };
  const hour: CronFieldSpec = { min: 0, max: 23 };
  const dom: CronFieldSpec = { min: 1, max: 31, allowLast: true, allowWeekday: true };
  const month: CronFieldSpec = { min: 1, max: 12, names: CRON_MONTHS };
  const dow: CronFieldSpec = { min: 0, max: 7, names: CRON_WEEKDAYS, allowLast: true };
  // croniter 语义：6 段一律按“秒 分 时 日 月 周”解释，秒在最前，末段不当年份
  if (parts.length === 6) {
    return (
      cronFieldOk(parts[0], sec) &&
      cronFieldOk(parts[1], min) &&
      cronFieldOk(parts[2], hour) &&
      cronFieldOk(parts[3], dom) &&
      cronFieldOk(parts[4], month) &&
      cronFieldOk(parts[5], dow)
    );
  }
  return (
    cronFieldOk(parts[0], min) &&
    cronFieldOk(parts[1], hour) &&
    cronFieldOk(parts[2], dom) &&
    cronFieldOk(parts[3], month) &&
    cronFieldOk(parts[4], dow)
  );
}

function TasksScreen() {
  const setScreen = useStore((s) => s.setScreen);
  const cronJobs = useStore((s) => s.cronJobs);
  const cronLoaded = useStore((s) => s.cronLoaded);
  const loadCronJobs = useStore((s) => s.loadCronJobs);
  const toastMsg = useStore((s) => s.toastMsg);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const srv = servers.find((x) => x.id === currentId);
  const [busy, setBusy] = useState("");
  const [runsOpen, setRunsOpen] = useState("");
  const [runs, setRuns] = useState<any[]>([]);
  const [runsBusy, setRunsBusy] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [formMode, setFormMode] = useState<"new" | "edit" | "">("");
  const [formId, setFormId] = useState("");
  const [fName, setFName] = useState("");
  const [fWhen, setFWhen] = useState("");
  const [fPrompt, setFPrompt] = useState("");
  const [fOrigName, setFOrigName] = useState("");
  const [fOrigWhen, setFOrigWhen] = useState("");
  const [fOrigPrompt, setFOrigPrompt] = useState("");
  const [fWhenIsExpr, setFWhenIsExpr] = useState(false);
  const [fBusy, setFBusy] = useState(false);
  const prof = (srv?.profile || "default").trim() || "default";

  useEffect(() => {
    void loadCronJobs();
  }, [srv?.url, loadCronJobs]);

  const openNew = () => {
    setFormMode("new");
    setFormId("");
    setFName("");
    setFWhen("");
    setFPrompt("");
    setFOrigName("");
    setFOrigWhen("");
    setFOrigPrompt("");
    setFWhenIsExpr(false);
  };

  const openEdit = (j: any) => {
    // 预填优先 cron 表达式；旧接口只有 schedule_display 时仅用于展示，不当作 cron 提交
    const expr = cronScheduleExpr(j);
    const when = expr || cronScheduleDisplay(j);
    const origName = String(j.name || "").trim();
    const origPrompt = String(j.prompt || "").trim();
    setFormMode("edit");
    setFormId(String(j.id || ""));
    setFName(String(j.name || ""));
    setFWhen(when);
    setFPrompt(String(j.prompt || ""));
    setFOrigName(origName);
    setFOrigWhen(when.trim());
    setFOrigPrompt(origPrompt);
    setFWhenIsExpr(!!expr);
  };

  const closeForm = () => {
    if (!fBusy) setFormMode("");
  };

  const saveJob = async () => {
    if (!srv || fBusy || !formMode) return;
    const name = fName.trim();
    const schedule = fWhen.trim();
    const prompt = fPrompt.trim();
    if (!prompt) {
      toastMsg("提示词不能为空");
      return;
    }
    let body: any;
    if (formMode === "edit") {
      const updates: Record<string, string> = {};
      if (name !== fOrigName) updates.name = name;
      if (prompt !== fOrigPrompt) updates.prompt = prompt;
      // 只提交用户真正改动的字段；未改日程时绝不回写 schedule（展示文本尤其不能当 cron 提交）
      if (schedule !== fOrigWhen) {
        if (!isValidCronExpr(schedule)) {
          toastMsg("日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *");
          return;
        }
        updates.schedule = schedule;
      }
      if (!Object.keys(updates).length) {
        toastMsg("没有改动");
        setFormMode("");
        return;
      }
      body = { updates };
    } else {
      if (!schedule || !prompt) {
        toastMsg("日程和提示词都要填");
        return;
      }
      if (!isValidCronExpr(schedule)) {
        toastMsg("日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *");
        return;
      }
      body = { name, schedule, prompt };
    }
    setFBusy(true);
    try {
      let r: Response;
      if (formMode === "edit") {
        r = await apiFetch(srv.url, `/api/cron/jobs/${encodeURIComponent(formId)}?profile=${encodeURIComponent(prof)}`, {
          method: "PUT",
          body: JSON.stringify(body),
        });
      } else {
        r = await apiFetch(srv.url, `/api/cron/jobs?profile=${encodeURIComponent(prof)}`, {
          method: "POST",
          body: JSON.stringify(body),
        });
      }
      if (!r.ok) {
        let d = "";
        try {
          d = JSON.stringify((await r.json()).detail || "");
        } catch {}
        toastMsg(`保存失败 ${r.status} ${d}`.trim().slice(0, 120));
        return;
      }
      toastMsg(formMode === "edit" ? "已保存修改" : "已创建定时任务");
      setFormMode("");
      await loadCronJobs();
    } catch {
      toastMsg("保存失败：连不上");
    } finally {
      setFBusy(false);
    }
  };

  const delJob = async (j: any) => {
    if (!srv || busy) return;
    if (!confirm(`删除定时任务「${j.name || j.id}」？`)) return;
    setBusy("del:" + j.id);
    try {
      const r = await apiFetch(
        srv.url,
        `/api/cron/jobs/${encodeURIComponent(j.id)}?profile=${encodeURIComponent(prof)}`,
        { method: "DELETE" }
      );
      if (!r.ok) {
        let d = "";
        try {
          d = JSON.stringify((await r.json()).detail || "");
        } catch {}
        toastMsg(`删除失败 ${r.status} ${d}`.trim().slice(0, 100));
        return;
      }
      toastMsg("已删除定时任务");
      if (runsOpen === j.id) setRunsOpen("");
      await loadCronJobs();
    } catch {
      toastMsg("删除失败：连不上");
    } finally {
      setBusy("");
    }
  };

  const refresh = async () => {
    if (refreshing) return;
    setRefreshing(true);
    await loadCronJobs();
    setRefreshing(false);
  };

  const showRuns = async (id: string) => {
    if (!srv) return;
    if (runsOpen === id) {
      setRunsOpen("");
      return;
    }
    setRunsOpen(id);
    setRuns([]);
    setRunsBusy(true);
    try {
      const r = await apiFetch(srv.url, `/api/cron/jobs/${encodeURIComponent(id)}/runs`);
      if (r.ok) {
        const j = await r.json();
        setRuns(Array.isArray(j) ? j : j?.runs || []);
      }
    } catch {
    } finally {
      setRunsBusy(false);
    }
  };

  const act = async (kind: "pause" | "resume" | "trigger", j: any) => {
    if (!srv || busy) return;
    if (kind === "trigger" && !confirm(`立即运行「${j.name || j.id}」一次？`)) return;
    setBusy(kind + ":" + j.id);
    try {
      const r = await apiFetch(srv.url, `/api/cron/jobs/${encodeURIComponent(j.id)}/${kind}`, { method: "POST" });
      if (!r.ok) {
        let d = "";
        try {
          d = JSON.stringify((await r.json()).detail || "");
        } catch {}
        toastMsg(`操作失败 ${r.status} ${d}`.trim().slice(0, 80));
        return;
      }
      toastMsg(kind === "pause" ? "已暂停" : kind === "resume" ? "已恢复" : "已触发");
      await loadCronJobs();
      if (runsOpen === j.id) void showRuns(j.id);
    } catch {
      toastMsg("操作失败：连不上");
    } finally {
      setBusy("");
    }
  };

  return (
    <div className="page">
      <header className="page-head">
        <button className="icon-btn" onClick={() => setScreen("chat")} aria-label="返回">
          <Icon name="back" />
        </button>
        <h2>定时任务</h2>
        <button className="icon-btn" onClick={openNew} aria-label="新建定时任务">
          <Icon name="plus" />
        </button>
        <button className="icon-btn" onClick={refresh} aria-label="刷新">
          <Icon name="refresh" />
        </button>
      </header>
      <div className="page-body">
        {!cronLoaded && <div className="empty-small">加载中…</div>}
        {cronLoaded && cronJobs.length === 0 && <div className="empty-small">这台电脑没有定时任务</div>}
        {cronJobs.map((j: any) => {
          const st = cronStateLabel(j);
          const paused = st === "已暂停";
          return (
            <div className="group" key={j.id}>
              <div className="row" style={{ alignItems: "flex-start" }}>
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div className="task-name">{j.name || j.id}</div>
                  <div className="task-meta">
                    {j.schedule_display || j.schedule?.display || j.schedule?.expr || ""} · {st}
                    {j.next_run_at && !paused ? " · 下次 " + fmtAnyTime(j.next_run_at) : ""}
                  </div>
                  <div className="task-meta">
                    上次 {fmtAnyTime(j.last_run_at) || "—"}
                    {j.last_status ? " · " + j.last_status : ""}
                  </div>
                  {j.last_error && <div className="task-err">错误：{String(j.last_error).slice(0, 140)}</div>}
                </div>
              </div>
              <div className="row task-actions">
                {paused ? (
                  <button className="mini" disabled={!!busy} onClick={() => act("resume", j)}>
                    {busy === "resume:" + j.id ? "…" : "恢复"}
                  </button>
                ) : (
                  <button className="mini" disabled={!!busy} onClick={() => act("pause", j)}>
                    {busy === "pause:" + j.id ? "…" : "暂停"}
                  </button>
                )}
                <button className="mini" disabled={!!busy} onClick={() => act("trigger", j)}>
                  {busy === "trigger:" + j.id ? "…" : "立即运行"}
                </button>
                <button className="mini" onClick={() => showRuns(j.id)}>
                  {runsOpen === j.id ? "收起" : "记录"}
                </button>
                <button className="mini" onClick={() => openEdit(j)}>
                  改
                </button>
              </div>
              {runsOpen === j.id && (
                <div className="task-runs">
                  {runsBusy && <div className="muted">加载记录…</div>}
                  {!runsBusy && runs.length === 0 && <div className="muted">没有运行记录</div>}
                  {!runsBusy &&
                    runs.slice(0, 5).map((r: any) => (
                      <div className="task-run" key={r.id || r.title}>
                        <div className="task-run-title">{(r.title || "").split("\n")[0].slice(0, 120)}</div>
                        {r.preview && <div className="task-run-prev">{String(r.preview).replace(/\s+/g, " ").slice(0, 240)}</div>}
                      </div>
                    ))}
                  <div className="task-del-row">
                    <button className="mini danger" disabled={!!busy} onClick={() => delJob(j)}>
                      {busy === "del:" + j.id ? "…" : "删除任务"}
                    </button>
                  </div>
                </div>
              )}
            </div>
          );
        })}
      </div>
      {formMode && (
        <div className="sheet" onClick={closeForm}>
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>{formMode === "edit" ? "编辑定时任务" : "新建定时任务"}</h3>
            <label>
              名称
              <input value={fName} onChange={(e) => setFName(e.target.value)} placeholder="比如：每日选题提醒" maxLength={60} />
            </label>
            <label>
              日程（cron 表达式：分 时 日 月 周）
              <input
                value={fWhen}
                onChange={(e) => setFWhen(e.target.value)}
                placeholder="0 9 * * *"
                autoCapitalize="none"
                autoCorrect="off"
              />
            </label>
            {formMode === "edit" && !fWhenIsExpr && fWhen.trim() !== "" && (
              <div className="muted" style={{ fontSize: 12, lineHeight: 1.5 }}>
                当前日程只是旧接口返回的展示文本（不是 cron 表达式）：不改这一栏不会改动原日程，要改请填写 5 段或 6 段 cron。
              </div>
            )}
            <div className="chips">
              {[
                ["每天 9:00", "0 9 * * *"],
                ["每天 20:00", "0 20 * * *"],
                ["每周一 9:00", "0 9 * * 1"],
                ["每月 1 日 9:00", "0 9 1 * *"],
                ["每小时", "0 * * * *"],
              ].map(([label, expr]) => (
                <button key={expr} className={"chip" + (fWhen === expr ? " on" : "")} onClick={() => setFWhen(expr)}>
                  {label}
                </button>
              ))}
            </div>
            <label>
              提示词（到点时让 Hermes 做什么）
              <textarea
                value={fPrompt}
                onChange={(e) => setFPrompt(e.target.value)}
                placeholder="例如：帮我整理今天值得写的 3 个选题，每条一句理由。"
                rows={4}
              />
            </label>
            <div className="sheet-actions">
              <button onClick={closeForm} disabled={fBusy}>
                取消
              </button>
              <button className="primary" disabled={fBusy} onClick={saveJob}>
                {fBusy ? (formMode === "edit" ? "保存中…" : "创建中…") : formMode === "edit" ? "保存" : "创建"}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

function useInstall() {
  const [evt, setEvt] = useState<any>(null);
  const [installed, setInstalled] = useState(() => {
    try {
      return window.matchMedia("(display-mode: standalone)").matches;
    } catch {
      return false;
    }
  });
  useEffect(() => {
    const onBip = (e: any) => {
      e.preventDefault();
      setEvt(e);
    };
    const onInstalled = () => setInstalled(true);
    window.addEventListener("beforeinstallprompt", onBip as any);
    window.addEventListener("appinstalled", onInstalled);
    return () => {
      window.removeEventListener("beforeinstallprompt", onBip as any);
      window.removeEventListener("appinstalled", onInstalled);
    };
  }, []);
  return { evt, installed, clear: () => setEvt(null) };
}

const PROVENANCE_LABEL: Record<string, string> = {
  hub: "Hub 安装",
  bundled: "内置",
  external: "外部",
  agent: "自建",
};

function SkillsScreen() {
  const setScreen = useStore((s) => s.setScreen);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId);
  const [skills, setSkills] = useState<any[] | null>(null);
  const [q, setQ] = useState("");
  const [openName, setOpenName] = useState("");
  const [content, setContent] = useState<string | null>(null);
  const [contentBusy, setContentBusy] = useState(false);
  const [editing, setEditing] = useState(false);
  const [editText, setEditText] = useState("");
  const [saving, setSaving] = useState(false);
  const [toggling, setToggling] = useState(false);

  useEffect(() => {
    if (!srv) return;
    let off = false;
    (async () => {
      try {
        const r = await apiFetch(srv.url, "/api/skills");
        if (r.ok && !off) {
          const j = await r.json();
          setSkills(Array.isArray(j) ? j : []);
        } else if (!off) setSkills([]);
      } catch {
        if (!off) setSkills([]);
      }
    })();
    return () => {
      off = true;
    };
  }, [srv?.url]);

  const rows = useMemo(() => {
    const k = q.trim().toLowerCase();
    const list = (skills || []).filter((x) => {
      if (!k) return true;
      return [x.name, x.description, x.category].some((v) =>
        String(v || "").toLowerCase().includes(k)
      );
    });
    return [...list].sort((x, y) => {
      if (!!x.enabled !== !!y.enabled) return x.enabled ? -1 : 1;
      return (y.usage || 0) - (x.usage || 0) || String(x.name).localeCompare(String(y.name));
    });
  }, [skills, q]);

  const openSkill = async (name: string) => {
    if (!srv) return;
    setOpenName(name);
    setContent(null);
    setEditing(false);
    setEditText("");
    setContentBusy(true);
    try {
      const r = await apiFetch(srv.url, `/api/skills/content?name=${encodeURIComponent(name)}`);
      if (r.ok) {
        const j = await r.json();
        setContent(String(j.content || ""));
      } else setContent("读取失败 " + r.status);
    } catch {
      setContent("读取失败：连不上");
    } finally {
      setContentBusy(false);
    }
  };

  const toggleSkill = async (name: string, enabled: boolean) => {
    if (!srv || toggling) return;
    if (!enabled && !confirm(`停用技能「${name}」？`)) return;
    setToggling(true);
    try {
      const r = await apiFetch(srv.url, "/api/skills/toggle", {
        method: "PUT",
        body: JSON.stringify({ name, enabled }),
      });
      const j: any = await r.json().catch(() => ({}));
      if (!r.ok) {
        toastMsg(`操作失败 ${r.status} ${typeof j?.detail === "string" ? j.detail : ""}`.slice(0, 90));
        return;
      }
      setSkills((list) => (list || []).map((x) => (x.name === name ? { ...x, enabled } : x)));
      toastMsg(enabled ? "已启用" : "已停用");
    } catch {
      toastMsg("操作失败：连不上");
    } finally {
      setToggling(false);
    }
  };

  const saveEdit = async () => {
    if (!srv || saving || !openName) return;
    if (!editText.trim()) {
      toastMsg("内容不能为空");
      return;
    }
    if (editText === content) {
      setEditing(false);
      return;
    }
    if (!confirm(`保存对「${openName}」的修改？`)) return;
    setSaving(true);
    try {
      const r = await apiFetch(srv.url, "/api/skills/content", {
        method: "PUT",
        body: JSON.stringify({ name: openName, content: editText }),
      });
      const j: any = await r.json().catch(() => ({}));
      if (!r.ok) {
        toastMsg(`保存失败 ${r.status} ${typeof j?.detail === "string" ? j.detail : ""}`.slice(0, 100));
        return;
      }
      setContent(editText);
      setEditing(false);
      toastMsg("已保存 SKILL.md");
    } catch {
      toastMsg("保存失败：连不上");
    } finally {
      setSaving(false);
    }
  };

  const enabledCount = (skills || []).filter((x) => x.enabled).length;
  const curSkill = (skills || []).find((x) => x.name === openName);

  return (
    <div className="page">
      <header className="page-head">
        <button className="icon-btn" onClick={() => setScreen("settings")} aria-label="返回">
          <Icon name="back" />
        </button>
        <h2>技能</h2>
        <span style={{ width: 36 }} />
      </header>
      <div className="page-body">
        <div className="muted" style={{ fontSize: 12, marginBottom: 8 }}>
          {skills === null ? "正在读取技能库…" : `共 ${skills.length} 个 · 启用 ${enabledCount} 个`}
        </div>
        <input
          className="search"
          style={{ margin: "0 0 10px", width: "100%" }}
          placeholder="搜索技能名、说明、分类"
          value={q}
          onChange={(e) => setQ(e.target.value)}
        />
        {skills !== null && rows.length === 0 && <div className="empty-small">没有匹配的技能</div>}
        <div className="group">
          {rows.slice(0, 120).map((sk: any) => (
            <button className="skill-row" key={sk.name} onClick={() => openSkill(sk.name)}>
              <div className="skill-name">
                {sk.name}
                {!sk.enabled && <span className="skill-off">已禁用</span>}
              </div>
              <div className="skill-desc">{sk.description || ""}</div>
              <div className="skill-meta">
                {[
                  sk.category ? String(sk.category) : "",
                  PROVENANCE_LABEL[sk.provenance] || sk.provenance || "",
                  sk.usage ? `用过 ${sk.usage} 次` : "",
                ]
                  .filter(Boolean)
                  .join(" · ")}
              </div>
            </button>
          ))}
        </div>
        {rows.length > 120 && (
          <div className="muted" style={{ fontSize: 12, textAlign: "center", paddingBottom: 10 }}>
            还有 {rows.length - 120} 个，输入关键词缩小范围
          </div>
        )}
      </div>
      {openName && (
        <div className="sheet" onClick={() => !editing && setOpenName("")}>
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>{openName}</h3>
            {contentBusy ? (
              <div className="muted">加载中…</div>
            ) : editing ? (
              <textarea
                className="skill-edit"
                value={editText}
                onChange={(e) => setEditText(e.target.value)}
                rows={14}
                spellCheck={false}
              />
            ) : (
              <pre className="exp-pre">
                {content && content.length > 15000
                  ? content.slice(0, 15000) + "\n\n……（仅预览前 15000 字符）"
                  : content || ""}
              </pre>
            )}
            <div className="sheet-actions">
              {editing ? (
                <>
                  <button
                    disabled={saving}
                    onClick={() => {
                      setEditing(false);
                      setEditText("");
                    }}
                  >
                    取消
                  </button>
                  <button className="primary" disabled={saving} onClick={saveEdit}>
                    {saving ? "保存中…" : "保存"}
                  </button>
                </>
              ) : (
                <>
                  <button onClick={() => setOpenName("")}>关闭</button>
                  {content && !contentBusy && (
                    <>
                      <button disabled={toggling} onClick={() => toggleSkill(openName, !(curSkill?.enabled ?? true))}>
                        {toggling ? "…" : curSkill?.enabled ? "停用" : "启用"}
                      </button>
                      <button
                        onClick={() => {
                          setEditText(content);
                          setEditing(true);
                        }}
                      >
                        编辑
                      </button>
                      <button
                        onClick={async () => {
                          const ok = await copyText(content);
                          toastMsg(ok ? "已复制 SKILL.md" : "复制失败");
                        }}
                      >
                        复制
                      </button>
                    </>
                  )}
                </>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

const TEXT_EXT = /\.(md|markdown|txt|json|jsonl|log|ya?ml|toml|ini|cfg|conf|csv|tsv|py|js|mjs|cjs|ts|tsx|jsx|css|html?|xml|sh|bat|ps1|sql)$/i;
const STATS_SRC_LABEL: Record<string, string> = {
  cron: "定时任务",
  tool: "工具",
  desktop: "桌面",
  a2a: "A2A",
  oneshot: "一次性",
  local: "本机",
  cli: "命令行",
  weixin: "微信",
  tui: "终端界面",
};

function humanSize(n?: number | null): string {
  if (n == null) return "";
  const v = Number(n);
  if (!isFinite(v)) return "";
  if (v < 1024) return `${v} B`;
  if (v < 1024 * 1024) return `${(v / 1024).toFixed(1)} KB`;
  if (v < 1024 * 1024 * 1024) return `${(v / 1024 / 1024).toFixed(1)} MB`;
  return `${(v / 1024 / 1024 / 1024).toFixed(2)} GB`;
}

function diffLines(text: string) {
  return String(text || "")
    .split("\n")
    .map((l, i) => {
      const cls =
        l.startsWith("+++") || l.startsWith("---")
          ? "dh"
          : l.startsWith("@@")
          ? "dhunk"
          : l.startsWith("+")
          ? "dadd"
          : l.startsWith("-")
          ? "ddel"
          : "";
      return (
        <span key={i} className={"dline " + cls}>
          {l || " "}
          {"\n"}
        </span>
      );
    });
}

function GitScreen() {
  const setScreen = useStore((s) => s.setScreen);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const sessionId = useStore((s) => s.sessionId);
  const sessions = useStore((s) => s.sessions);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId);
  const meta = sessions.find((x) => x.id === sessionId);
  const [path, setPath] = useState(String(meta?.cwd || ""));
  const [files, setFiles] = useState<any[]>([]);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");
  const [diff, setDiff] = useState<{ path: string; text: string } | null>(null);
  const [diffBusy, setDiffBusy] = useState(false);

  const load = async (p?: string) => {
    if (!srv) return;
    const target = String(p ?? path).trim();
    if (!target) {
      setErr("当前会话没有工作目录，请填一个仓库路径");
      return;
    }
    setBusy(true);
    setErr("");
    try {
      const r = await apiFetch(srv.url, `/api/git/review/list?path=${encodeURIComponent(target)}`);
      if (!r.ok) {
        setErr(`读取失败 ${r.status}`);
        setFiles([]);
        return;
      }
      const j = await r.json();
      setFiles(Array.isArray(j.files) ? j.files : []);
    } catch {
      setErr("读取失败：连不上");
    } finally {
      setBusy(false);
    }
  };

  useEffect(() => {
    setPath(String(meta?.cwd || ""));
    void load(String(meta?.cwd || ""));
  }, [srv?.url, sessionId, meta?.cwd]);

  const openDiff = async (f: any) => {
    if (!srv) return;
    setDiff({ path: f.path, text: "" });
    setDiffBusy(true);
    try {
      const r = await apiFetch(
        srv.url,
        `/api/git/review/diff?path=${encodeURIComponent(String(path).trim())}&file=${encodeURIComponent(f.path)}&scope=uncommitted${f.staged ? "&staged=1" : ""}`
      );
      if (r.ok) {
        const j = await r.json();
        setDiff({ path: f.path, text: String(j.diff || "") });
      } else {
        setDiff({ path: f.path, text: "读取失败 " + r.status });
      }
    } catch {
      setDiff({ path: f.path, text: "读取失败：连不上" });
    } finally {
      setDiffBusy(false);
    }
  };

  const stLabel: Record<string, string> = { M: "改", A: "增", D: "删", R: "改", "?": "新" };

  return (
    <div className="page">
      <header className="page-head">
        <button className="icon-btn" onClick={() => setScreen("chat")} aria-label="返回">
          <Icon name="back" />
        </button>
        <h2>Git 改动</h2>
        <button className="icon-btn" onClick={() => load()} aria-label="刷新">
          <Icon name="refresh" />
        </button>
      </header>
      <div className="page-body">
        <div className="git-pathrow">
          <input
            className="git-path"
            placeholder="仓库工作目录路径"
            value={path}
            onChange={(e) => setPath(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter") void load();
            }}
          />
          <button className="mini" onClick={() => load()}>
            查看
          </button>
        </div>
        {err && <div className="empty-small">{err}</div>}
        {!err && !busy && files.length === 0 && (
          <div className="empty-small">没有未提交的改动（或目录不是 git 仓库）</div>
        )}
        {busy && <div className="empty-small">加载中…</div>}
        <div className="group">
          {files.map((f: any) => (
            <button key={f.path} className="git-row" onClick={() => openDiff(f)}>
              <span className="git-status">{stLabel[f.status] || f.status || "改"}</span>
              <span className="git-file">{f.path}</span>
              <span className="git-stat">
                <span className="add">+{f.added ?? 0}</span> <span className="del">-{f.removed ?? 0}</span>
              </span>
            </button>
          ))}
        </div>
      </div>
      {diff && (
        <div className="sheet" onClick={() => setDiff(null)}>
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>{diff.path}</h3>
            {diffBusy ? (
              <div className="muted">加载中…</div>
            ) : (
              <pre className="exp-pre file-pre diff-pre">{diffLines(diff.text)}</pre>
            )}
            <div className="sheet-actions">
              <button onClick={() => setDiff(null)}>关闭</button>
              {diff && !diffBusy && (
                <button
                  className="primary"
                  onClick={async () => {
                    const ok = await copyText(diff.text);
                    toastMsg(ok ? "已复制 diff" : "复制失败");
                  }}
                >
                  复制
                </button>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

const PREVIEW_CSP = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:";

function escapePreviewHtml(s: string): string {
  return String(s || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}

// 网页预览安全化：用 DOMParser 在 head 第一位注入 CSP（禁脚本与外部请求，只允许内联样式/data: 图片字体），
// 无法解析时退回安全完整文档（纯文本转义）；iframe 端再用 sandbox="" 兜底。源 HTML 仍可切“看源码”查看。
function safePreviewDoc(html: string): string {
  const raw = String(html || "");
  const csp = `<meta http-equiv="Content-Security-Policy" content="${PREVIEW_CSP}">`;
  try {
    if (typeof DOMParser === "undefined") throw new Error("DOMParser unavailable");
    const doc = new DOMParser().parseFromString(raw, "text/html");
    if (!doc || !doc.documentElement || !doc.body) throw new Error("parse failed");
    let head: HTMLHeadElement | null = doc.head;
    if (!head) {
      head = doc.createElement("head");
      doc.documentElement.insertBefore(head, doc.documentElement.firstChild);
    }
    // 移除文档自带 CSP meta，避免叠加/阻断我们注入的策略
    head.querySelectorAll("meta[http-equiv]").forEach((m) => {
      if (String(m.getAttribute("http-equiv") || "").trim().toLowerCase() === "content-security-policy") m.remove();
    });
    const meta = doc.createElement("meta");
    meta.setAttribute("http-equiv", "Content-Security-Policy");
    meta.setAttribute("content", PREVIEW_CSP);
    head.insertBefore(meta, head.firstChild);
    return "<!DOCTYPE html>\n" + doc.documentElement.outerHTML;
  } catch {
    return `<!DOCTYPE html><html><head>${csp}</head><body><pre>${escapePreviewHtml(raw)}</pre></body></html>`;
  }
}

function FilesScreen() {
  const setScreen = useStore((s) => s.setScreen);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId);
  const [path, setPath] = useState("");
  const [homePath, setHomePath] = useState("");
  const [data, setData] = useState<any>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");
  const [openFile, setOpenFile] = useState("");
  const [fileText, setFileText] = useState<string | null>(null);
  const [fileImg, setFileImg] = useState<string | null>(null);
  const [fileHtml, setFileHtml] = useState(false);
  const [htmlPreview, setHtmlPreview] = useState(false);
  const [fileBusy, setFileBusy] = useState(false);
  const loadingRef = useRef(false);

  const load = async (p: string) => {
    if (!srv || loadingRef.current) return;
    loadingRef.current = true;
    setBusy(true);
    setErr("");
    try {
      const qs = p ? `?path=${encodeURIComponent(p)}` : "";
      const r = await apiFetch(srv.url, `/api/files${qs}`);
      if (!r.ok) {
        setErr(`读取失败 ${r.status}`);
        return;
      }
      const j = await r.json();
      const got = String(j.path || p || "");
      setData(j);
      setPath(got);
      if (!p && got) setHomePath(got);
    } catch {
      setErr("读取失败：连不上");
    } finally {
      loadingRef.current = false;
      setBusy(false);
    }
  };

  useEffect(() => {
    void load("");
  }, [srv?.url]);

  const entries = useMemo(() => {
    const list = Array.isArray(data?.entries) ? [...data.entries] : [];
    return list.sort(
      (a: any, b: any) =>
        Number(!!b.is_directory) - Number(!!a.is_directory) ||
        String(a.name || "").localeCompare(String(b.name || ""))
    );
  }, [data]);

  const viewFile = async (ent: any) => {
    if (!srv) return;
    const name = String(ent.name || "");
    const mime = String(ent.mime_type || "");
    const ext = name.toLowerCase().split(".").pop() || "";
    const isImg = /^(png|jpg|jpeg|gif|webp|bmp|svg)$/.test(ext);
    const isHtml = ext === "html" || ext === "htm";
    const isText = mime.startsWith("text/") || mime === "application/json" || TEXT_EXT.test(name);
    if (!isText && !isImg && !isHtml) {
      toastMsg("不是文本/图片文件，暂只显示名称和大小");
      return;
    }
    const size = Number(ent.size || 0);
    if (isImg && size > 6 * 1024 * 1024) {
      toastMsg("图片超过 6MB，暂不在手机上预览");
      return;
    }
    if (isHtml && size > 1.5 * 1024 * 1024) {
      toastMsg("网页文件超过 1.5MB，暂不在手机上预览");
      return;
    }
    if (!isImg && size > 500 * 1024) {
      toastMsg("文件超过 500KB，暂不在手机上预览");
      return;
    }
    setOpenFile(String(ent.path || ""));
    setFileText(null);
    setFileImg(null);
    setFileHtml(isHtml);
    setHtmlPreview(false);
    setFileBusy(true);
    try {
      const r = await apiFetch(srv.url, `/api/files/read?path=${encodeURIComponent(ent.path)}`);
      if (r.ok) {
        const j = await r.json();
        const du: string = String(j.data_url || "");
        if (isImg) {
          setFileImg(du);
        } else {
          let t = "";
          if (du.includes(";base64,")) {
            try {
              const bin = atob(du.split(";base64,")[1] || "");
              const u8 = new Uint8Array(bin.length);
              for (let i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
              t = new TextDecoder("utf-8", { fatal: false }).decode(u8);
            } catch {}
          }
          setFileText(t);
        }
      } else {
        if (isImg) {
          setFileImg("");
          setFileText("读取失败 " + r.status);
        } else setFileText("读取失败 " + r.status);
      }
    } catch {
      setFileText("读取失败：连不上");
    } finally {
      setFileBusy(false);
    }
  };

  const jump = () => {
    const t = prompt("跳到哪个目录？（输入完整路径）", path);
    if (t && t.trim()) void load(t.trim());
  };

  return (
    <div className="page">
      <header className="page-head">
        <button className="icon-btn" onClick={() => setScreen("settings")} aria-label="返回">
          <Icon name="back" />
        </button>
        <h2>文件</h2>
        <button className="icon-btn" onClick={() => load(path)} aria-label="刷新">
          <Icon name="refresh" />
        </button>
      </header>
      <div className="page-body">
        <div className="files-path" title={path}>
          {path || "读取中…"}
        </div>
        <div className="file-jumps">
          <button className="chip" onClick={() => homePath && load(homePath)}>
            主页
          </button>
          <button className="chip" onClick={() => load("D:\\Desktop\\临时工作区")}>
            临时工作区
          </button>
          <button className="chip" onClick={jump}>
            跳转…
          </button>
        </div>
        {err && <div className="empty-small">{err}</div>}
        {!data && !err && <div className="empty-small">加载中…</div>}
        {data?.parent && (
          <button className="file-row dir" onClick={() => load(String(data.parent))}>
            <span className="file-name">..（上级目录）</span>
          </button>
        )}
        <div className="group">
          {entries.map((ent: any) => (
            <button
              key={String(ent.path)}
              className={"file-row" + (ent.is_directory ? " dir" : "")}
              onClick={() => (ent.is_directory ? load(String(ent.path)) : viewFile(ent))}
            >
              <span className="file-name">
                {ent.is_directory ? "📁 " : "📄 "}
                {ent.name}
              </span>
              <span className="file-meta">{ent.is_directory ? "" : humanSize(ent.size)}</span>
            </button>
          ))}
          {data && entries.length === 0 && <div className="empty-small">空目录</div>}
        </div>
        {busy && (
          <div className="muted" style={{ fontSize: 12, textAlign: "center" }}>
            加载中…
          </div>
        )}
      </div>
      {openFile && (
        <div
          className="sheet"
          onClick={() => {
            setOpenFile("");
            setFileImg(null);
          }}
        >
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>{openFile.split(/[\\/]/).pop()}</h3>
            {fileBusy ? (
              <div className="muted">加载中…</div>
            ) : fileImg ? (
              <img className="file-img" src={fileImg} alt="预览" />
            ) : fileHtml && htmlPreview ? (
              <iframe className="file-iframe" title="网页预览" sandbox="" srcDoc={safePreviewDoc(fileText || "")} />
            ) : (
              <pre className="exp-pre file-pre">
                {fileText && fileText.length > 30000
                  ? fileText.slice(0, 30000) + "\n\n……（仅预览前 30000 字符）"
                  : fileText || ""}
              </pre>
            )}
            <div className="sheet-actions">
              <button
                onClick={() => {
                  setOpenFile("");
                  setFileImg(null);
                }}
              >
                关闭
              </button>
              {fileHtml && !fileBusy && !fileImg && (
                <button onClick={() => setHtmlPreview(!htmlPreview)}>{htmlPreview ? "看源码" : "渲染预览"}</button>
              )}
              {fileText && !fileBusy && !fileImg && !(fileHtml && htmlPreview) && (
                <button
                  className="primary"
                  onClick={async () => {
                    const ok = await copyText(fileText);
                    toastMsg(ok ? "已复制文件内容" : "复制失败");
                  }}
                >
                  复制
                </button>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

function fmtTokens(n: any): string {
  const v = Number(n);
  if (!isFinite(v) || v <= 0) return "—";
  if (v >= 1e6) return String(Math.round((v / 1e6) * 10) / 10).replace(/\.0$/, "") + "M tokens";
  if (v >= 1e3) return Math.round(v / 1e3) + "K tokens";
  return v + " tokens";
}

function capsLabel(c: any): string {
  if (!c) return "—";
  const a: string[] = [];
  if (c.supports_tools) a.push("工具");
  if (c.supports_vision) a.push("视觉");
  if (c.supports_reasoning) a.push("推理");
  return a.length ? a.join(" · ") : "—";
}

const AUX_NAMES: Record<string, string> = {
  vision: "视觉",
  compression: "压缩",
  approval: "审批",
  title: "标题",
  summarize: "摘要",
  summary: "摘要",
  memory: "记忆",
};

function SettingsScreen() {
  const setScreen = useStore((s) => s.setScreen);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const srv = servers.find((s) => s.id === currentId);
  const { evt: installEvt, installed, clear: clearInstall } = useInstall();
  const [dark, setDark] = useState(() => localStorage.getItem("hermes.theme") !== "light");
  const sessionId = useStore((s) => s.sessionId);
  const sessionMeta = useStore((s) => s.sessions.find((x) => x.id === sessionId));
  const modelOptions = useStore((s) => s.modelOptions);
  const loadModelOptions = useStore((s) => s.loadModelOptions);
  const setSessionModel = useStore((s) => s.setSessionModel);
  const setReasoning = useStore((s) => s.setReasoning);
  const compressSession = useStore((s) => s.compressSession);
  const pinSession = useStore((s) => s.pinSession);
  const usage = useStore((s) => s.usage);
  useEffect(() => {
    loadModelOptions();
  }, [loadModelOptions]);
  const curModel = (usage?.usage || usage || {}).model || "";
  const [autoSend, setAutoSend] = useState(() => localStorage.getItem("hermes.shareAutoSend") === "1");
  const [notifyDone, setNotifyDone] = useState(() => localStorage.getItem("hermes.notifyDone") !== "0");
  const [notifyAsk, setNotifyAsk] = useState(() => localStorage.getItem("hermes.notifyAsk") !== "0");
  useEffect(() => {
    document.documentElement.dataset.theme = dark ? "dark" : "light";
    localStorage.setItem("hermes.theme", dark ? "dark" : "light");
  }, [dark]);

  const [pair, setPair] = useState<any>(null);
  const [pairHub, setPairHub] = useState<boolean | null>(null);
  const [pairProbeErr, setPairProbeErr] = useState("");
  const [pairProbeNonce, setPairProbeNonce] = useState(0);
  const [devices, setDevices] = useState<any[]>([]);
  const [pairCode, setPairCode] = useState("");
  const [devName, setDevName] = useState(() => localStorage.getItem("hermes.deviceName") || "");
  const [pairBusy, setPairBusy] = useState(false);
  const [pairErr, setPairErr] = useState("");
  const [me, setMe] = useState<any>(null);
  const [emptyCount, setEmptyCount] = useState<number | null>(null);
  const [emptyBusy, setEmptyBusy] = useState(false);
  const [minfo, setMinfo] = useState<any>(null);
  const [maux, setMaux] = useState<any[]>([]);
  const [minfoOpen, setMinfoOpen] = useState(false);
  const [profiles, setProfiles] = useState<any[]>([]);
  const [profOpen, setProfOpen] = useState(false);
  const [stats, setStats] = useState<any>(null);
  const [statsOpen, setStatsOpen] = useState(false);
  const srvUrl = srv?.url || "";
  const prof = (srv?.profile || "default").trim() || "default";

  useEffect(() => {
    if (!srvUrl) return;
    let off = false;
    setPairProbeErr("");
    (async () => {
      // 1) Hub 配对探测：任何分支只更新配对状态（错误/未配对），不阻断后面的设置请求
      try {
        const r = await apiFetch(srvUrl, "/hub/me");
        const ct = r.headers.get("content-type") || "";
        if (off) return;
        // 登录过期不能当成“直连（没有 Hub）”，单独给错误态与重试入口
        if (r.status === 401 || r.status === 403) {
          setPairHub(null);
          setPair(null);
          setDevices([]);
          setPairProbeErr("登录已过期，请重新登录后重试");
        } else if (r.status === 404 || !ct.includes("json")) {
          // 只有 404 或非 JSON（旧版/纯静态页面）才视为没有配对服务
          setPairProbeErr("");
          setPairHub(false);
          setPair(null);
          setDevices([]);
        } else if (!r.ok) {
          setPairHub(null);
          setPair(null);
          setDevices([]);
          setPairProbeErr(`配对状态读取失败 ${r.status}，请重试`);
        } else {
          let j: any = null;
          let badJson = false;
          try {
            j = await r.json();
          } catch {
            badJson = true;
          }
          if (off) return;
          if (badJson) {
            setPairHub(null);
            setPair(null);
            setDevices([]);
            setPairProbeErr("配对服务返回异常，请重试");
          } else {
            setPairProbeErr("");
            setPairHub(true);
            setPair(j);
            if (j?.paired) {
              try {
                const rd = await apiFetch(srvUrl, "/hub/devices");
                if (rd.ok) {
                  const jd = await rd.json();
                  if (!off) setDevices(jd.devices || []);
                }
              } catch {}
            } else {
              setDevices([]);
            }
          }
        }
      } catch {
        if (!off) {
          setPairHub(null);
          setPair(null);
          setDevices([]);
          setPairProbeErr("连不上电脑，读取配对状态失败");
        }
      }
      if (off) return;
      // 2) 其余设置请求独立于 Hub 探测结果，始终执行（登录过期/无 Hub 时也能显示设置数据）
      try {
        const r3 = await apiFetch(srvUrl, "/api/auth/me");
        if (r3.ok && !off) setMe(await r3.json());
      } catch {}
      try {
        const r4 = await apiFetch(srvUrl, `/api/sessions/empty/count?profile=${encodeURIComponent(prof)}`);
        if (r4.ok && !off) {
          const j4 = await r4.json();
          if (typeof j4?.count === "number") setEmptyCount(j4.count);
        }
      } catch {}
      try {
        const r5 = await apiFetch(srvUrl, "/api/model/info");
        if (r5.ok && !off) setMinfo(await r5.json());
      } catch {}
      try {
        const r6 = await apiFetch(srvUrl, "/api/model/auxiliary");
        if (r6.ok && !off) {
          const j6 = await r6.json();
          if (Array.isArray(j6?.tasks)) setMaux(j6.tasks);
        }
      } catch {}
    })();
    return () => {
      off = true;
    };
  }, [srvUrl, prof, pairProbeNonce]);

  const loadDevices = async (base: string) => {
    try {
      const rd = await apiFetch(base, "/hub/devices");
      if (rd.ok) {
        const jd = await rd.json();
        setDevices(jd.devices || []);
      }
    } catch {}
  };

  const doPair = async () => {
    if (!srv || pairBusy) return;
    const c = pairCode.trim();
    if (!/^\d{6}$/.test(c)) {
      setPairErr("配对码是电脑上显示的 6 位数字");
      return;
    }
    setPairBusy(true);
    setPairErr("");
    try {
      const name = (devName.trim() || "我的手机").slice(0, 32);
      const r = await apiFetch(srv.url, "/hub/pair", {
        method: "POST",
        body: JSON.stringify({ code: c, name }),
      });
      const j = await r.json().catch(() => ({}));
      if (!r.ok) {
        setPairErr(r.status === 429 ? j.detail || "错太多次了，10 分钟后再试" : j.detail || "配对失败 " + r.status);
        return;
      }
      localStorage.setItem("hermes.deviceName", name);
      setPairCode("");
      setPair({ paired: true, device: j.device || null });
      await loadDevices(srv.url);
      useStore.getState().toastMsg("配对成功");
    } catch {
      setPairErr("连不上，检查电脑是否在线");
    } finally {
      setPairBusy(false);
    }
  };

  const removeDevice = async (id: string) => {
    if (!srv) return;
    try {
      const r = await apiFetch(srv.url, "/hub/devices/" + encodeURIComponent(id), { method: "DELETE" });
      if (!r.ok) {
        let detail = "";
        try {
          detail = (await r.json())?.detail || "";
        } catch {}
        useStore.getState().toastMsg(typeof detail === "string" && detail ? detail : `解除失败 ${r.status}`);
        return;
      }
      setDevices((ds) => ds.filter((d) => d.id !== id));
      if (pair?.device?.id === id) setPair({ paired: false, device: null });
      useStore.getState().toastMsg("已解除");
    } catch {}
  };

  const doLogout = async () => {
    if (!srv) return;
    if (!confirm("退出这台电脑的登录？下次打开要重新输入账号密码。")) return;
    // 安全优先：确认退出即清本机用户内容缓存；区分「本机已清」和「网关也退出了」
    clearUserCaches();
    let gatewayOut = false;
    try {
      const r = await apiFetch(srv.url, "/auth/logout", { method: "POST" });
      gatewayOut = r.ok;
    } catch {}
    clearUserCaches();
    if (!gatewayOut) {
      try {
        sessionStorage.setItem("hermes.logoutPending", "1");
      } catch {}
    }
    location.href = "/hub/login?next=/";
  };

  const openStats = async () => {
    if (!srv) return;
    setStatsOpen(true);
    setStats(null);
    try {
      const r = await apiFetch(srv.url, "/api/sessions/stats");
      if (r.ok) setStats(await r.json());
    } catch {}
  };

  const openProfiles = async () => {
    if (!srv) return;
    setProfOpen(true);
    try {
      const r = await apiFetch(srv.url, "/api/profiles");
      if (r.ok) {
        const j = await r.json();
        setProfiles(Array.isArray(j?.profiles) ? j.profiles : []);
      }
    } catch {}
  };

  const switchProfile = (p: string) => {
    if (!srv) return;
    if (p === prof) {
      setProfOpen(false);
      return;
    }
    if (!confirm(`切换到 profile「${p}」？会重新加载并重连这台电脑`)) return;
    useStore.getState().upsertServer({ ...srv, profile: p });
    setApiProfile(p);
    location.reload();
  };

  const doCleanEmpty = async () => {
    if (!srv || emptyBusy) return;
    const n = emptyCount ?? 0;
    if (!n) return;
    if (!confirm(`删除 ${n} 个空会话？`)) return;
    setEmptyBusy(true);
    try {
      const r = await apiFetch(srv.url, `/api/sessions/empty?profile=${encodeURIComponent(prof)}`, { method: "DELETE" });
      const j = await r.json().catch(() => ({}));
      if (!r.ok) {
        const d = typeof j?.detail === "string" ? j.detail : "";
        useStore.getState().toastMsg(`清理失败 ${r.status} ${d}`.slice(0, 90));
        return;
      }
      const del = typeof j?.deleted === "number" ? j.deleted : n;
      useStore.getState().toastMsg(`已清理 ${del} 个空会话`);
      setEmptyCount(0);
      useStore.getState().loadSessions();
    } catch {
      useStore.getState().toastMsg("清理失败：连不上");
    } finally {
      setEmptyBusy(false);
    }
  };

  return (
    <div className="page">
      <header className="page-head">
        <button className="icon-btn" onClick={() => setScreen("chat")}>
          <Icon name="back" />
        </button>
        <h2>设置</h2>
        <span style={{ width: 40 }} />
      </header>
      <div className="page-body">
        <div className="group">
          <div className="group-title">这台手机</div>
          {pairProbeErr && (
            <div className="row">
              <span style={{ color: "var(--danger)", whiteSpace: "normal", lineHeight: 1.6 }}>{pairProbeErr}</span>
              <button className="mini" onClick={() => setPairProbeNonce((n) => n + 1)}>
                重试
              </button>
            </div>
          )}
          {pairHub === false && (
            <div className="row">
              <span className="muted" style={{ whiteSpace: "normal", lineHeight: 1.6 }}>
                当前地址没走 Hub（或 Hub 版本旧），配对服务不可用。
              </span>
            </div>
          )}
          {pairHub && pair?.paired && (
            <>
              <div className="row">
                <span>本机已配对</span>
                <span className="muted">{pair.device?.name || "已配对"}</span>
              </div>
              <div className="row">
                <span className="muted">手机只能解除本机配对；其他已配设备请到电脑上处理</span>
              </div>
              <div className="row">
                <span>解除本机配对</span>
                <button className="mini danger" onClick={() => pair?.device?.id && removeDevice(pair.device.id)}>解除</button>
              </div>
            </>
          )}
          {pairHub && pair && !pair.paired && (
            <>
              <div className="row">
                <input
                  className="set-in"
                  inputMode="numeric"
                  autoComplete="one-time-code"
                  maxLength={6}
                  placeholder="电脑上显示的 6 位配对码"
                  value={pairCode}
                  onChange={(e) => setPairCode(e.target.value.replace(/\D/g, "").slice(0, 6))}
                />
              </div>
              <div className="row">
                <input
                  className="set-in"
                  maxLength={32}
                  placeholder="这台手机的名字（可空）"
                  value={devName}
                  onChange={(e) => setDevName(e.target.value)}
                />
                <button className="mini" disabled={pairBusy} onClick={doPair}>
                  {pairBusy ? "…" : "配对"}
                </button>
              </div>
              <div className="row">
                <span className="muted" style={{ whiteSpace: "normal", lineHeight: 1.6 }}>
                  配对码在电脑启动 Hub 时显示；电脑上执行 <code>python -m hermes_hub pair --new</code> 可换新码（10 分钟内有效、用一次作废）。
                </span>
              </div>
              {pairErr && (
                <div className="row">
                  <span style={{ color: "var(--danger)", whiteSpace: "normal" }}>{pairErr}</span>
                </div>
              )}
            </>
          )}
        </div>
        <div className="group">
          <div className="group-title">账号</div>
          <div className="row">
            <span>登录用户</span>
            <span className="muted">{me ? me.display_name || me.user_id || me.email || "已登录" : "—"}</span>
          </div>
          <div className="row">
            <span>退出登录</span>
            <button className="mini danger" onClick={doLogout}>退出</button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">本机模型</div>
          <div className="row">
            <span>当前模型</span>
            <span className="muted" style={{ maxWidth: "62%", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
              {minfo ? `${minfo.model || "—"} · ${minfo.provider || ""}` : "—"}
            </span>
          </div>
          <div className="row">
            <span>上下文窗口</span>
            <span className="muted">{minfo ? fmtTokens(minfo.effective_context_length) : "—"}</span>
          </div>
          <div className="row">
            <span>能力</span>
            <span className="muted">{minfo ? capsLabel(minfo.capabilities) : "—"}</span>
          </div>
          <div className="row">
            <span>详情 / 辅助模型</span>
            <button className="mini" disabled={!minfo && maux.length === 0} onClick={() => setMinfoOpen(true)}>
              查看
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">当前会话</div>
          <div className="row">
            <span>模型{curModel ? "（" + curModel + "）" : ""}</span>
            <select
              value=""
              onChange={(e) => {
                const v = e.target.value;
                if (!v) return;
                const i = v.indexOf("|");
                void setSessionModel(v.slice(i + 1), v.slice(0, i)).catch((err: any) =>
                  useStore.getState().toastMsg(err?.message || "切换模型失败")
                );
              }}
            >
              <option value="">切换模型…</option>
              {(modelOptions?.providers || []).map((p: any) => (
                <optgroup key={p.slug || p.name} label={p.name || p.slug}>
                  {(p.models || []).map((m: any) => {
                    const mm = typeof m === "string" ? m : m?.id || m?.model || JSON.stringify(m);
                    return (
                      <option key={(p.slug || "") + "|" + mm} value={(p.slug || "") + "|" + mm}>
                        {mm}
                      </option>
                    );
                  })}
                </optgroup>
              ))}
            </select>
          </div>
          <div className="row">
            <span>思考强度</span>
            <select
              value=""
              onChange={(e) => {
                if (e.target.value)
                  void setReasoning(e.target.value).catch((err: any) =>
                    useStore.getState().toastMsg(err?.message || "设置失败")
                  );
              }}
            >
              <option value="">选择…</option>
              <option value="off">off（关）</option>
              <option value="low">low</option>
              <option value="medium">medium</option>
              <option value="high">high</option>
            </select>
          </div>
          <div className="row">
            <span>上下文压缩</span>
            <button
              className="mini"
              onClick={() => {
                void compressSession().catch((err: any) =>
                  useStore.getState().toastMsg(err?.message || "压缩失败")
                );
              }}
            >
              压缩
            </button>
          </div>
          <div className="row">
            <span>置顶当前会话</span>
            <button
              className={"switch" + (sessionMeta?.pinned ? " on" : "")}
              onClick={() => {
                if (!sessionId) return;
                void pinSession(sessionId, !sessionMeta?.pinned).catch((err: any) =>
                  useStore.getState().toastMsg(err?.message || "置顶失败")
                );
              }}
            >
              <span />
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">技能</div>
          <div className="row">
            <span>技能库</span>
            <button className="mini" onClick={() => setScreen("skills")}>
              浏览
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">外观</div>
          <div className="row">
            <span>深色模式</span>
            <button className={"switch" + (dark ? " on" : "")} onClick={() => setDark(!dark)}>
              <span />
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">界面</div>
          <div className="row">
            <span>切回新界面</span>
            <button
              className="mini"
              onClick={() => {
                try {
                  localStorage.removeItem("hermes.ui");
                } catch {}
                location.reload();
              }}
            >
              切换
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">通知</div>
          <div className="row">
            <span>回复完成时提醒（切到后台）</span>
            <button
              className={"switch" + (notifyDone ? " on" : "")}
              onClick={() => {
                const v = !notifyDone;
                setNotifyDone(v);
                localStorage.setItem("hermes.notifyDone", v ? "1" : "0");
                if (v) requestNotifyPermission();
              }}
            >
              <span />
            </button>
          </div>
          <div className="row">
            <span>需要批准 / 提问时提醒</span>
            <button
              className={"switch" + (notifyAsk ? " on" : "")}
              onClick={() => {
                const v = !notifyAsk;
                setNotifyAsk(v);
                localStorage.setItem("hermes.notifyAsk", v ? "1" : "0");
                if (v) requestNotifyPermission();
              }}
            >
              <span />
            </button>
          </div>
        </div>
        {!installed && (
          <div className="group">
            <div className="group-title">安装到手机桌面</div>
            {installEvt && (
              <div className="row">
                <span>一键安装</span>
                <button
                  className="mini"
                  onClick={() => {
                    try {
                      installEvt.prompt();
                    } catch {}
                    clearInstall();
                  }}
                >
                  安装
                </button>
              </div>
            )}
            <div className="row">
              <span className="muted" style={{ whiteSpace: "normal", lineHeight: 1.6 }}>
                华为浏览器：底部「≡」菜单 → 添加到桌面；Chrome：右上角 ⋮ → 安装应用 / 添加到主屏幕
              </span>
            </div>
          </div>
        )}
        <div className="group">
          <div className="group-title">分享</div>
          <div className="row">
            <span>别的 App 分享进来时直接发送</span>
            <button
              className={"switch" + (autoSend ? " on" : "")}
              onClick={() => {
                const v = !autoSend;
                setAutoSend(v);
                localStorage.setItem("hermes.shareAutoSend", v ? "1" : "0");
              }}
            >
              <span />
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">当前电脑</div>
          <div className="row">
            <span>{srv?.name || "未选择"}</span>
            <span className="muted">{srv?.url}</span>
          </div>
          <div className="row">
            <span>Profile</span>
            <span className="muted">{prof}</span>
            <button className="mini" onClick={openProfiles}>
              切换
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">本机数据</div>
          <div className="row">
            <span>文件（只读浏览）</span>
            <button className="mini" onClick={() => setScreen("files")}>
              打开
            </button>
          </div>
          <div className="row">
            <span>会话与消息</span>
            <button className="mini" onClick={openStats}>
              查看
            </button>
          </div>
        </div>
        <div className="group">
          <div className="group-title">维护</div>
          <div className="row">
            <span>空会话{emptyCount !== null ? `（${emptyCount} 个）` : ""}</span>
            <button className="mini danger" disabled={emptyBusy || !emptyCount} onClick={doCleanEmpty}>
              {emptyBusy ? "…" : emptyCount ? "清理" : "无"}
            </button>
          </div>
          <div className="row">
            <span className="muted" style={{ whiteSpace: "normal", lineHeight: 1.6, fontSize: 12 }}>
              空会话＝没有任何消息的已结束会话；正在进行的会话不会动。
            </span>
          </div>
        </div>
        <div className="group">
          <div className="group-title">关于</div>
          <div className="row">
            <span>版本</span>
            <span className="muted">0.25.7</span>
          </div>
          <div className="row">
            <span>连接协议</span>
            <span className="muted">WebSocket JSON-RPC</span>
          </div>
        </div>
      </div>
      {minfoOpen && (
        <div className="sheet" onClick={() => setMinfoOpen(false)}>
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>模型信息</h3>
            <div className="info-list">
              <div className="info-row">
                <span>模型</span>
                <span>{minfo?.model || "—"}</span>
              </div>
              <div className="info-row">
                <span>提供方</span>
                <span>{minfo?.provider || "—"}</span>
              </div>
              <div className="info-row">
                <span>上下文窗口</span>
                <span>{fmtTokens(minfo?.effective_context_length)}</span>
              </div>
              <div className="info-row">
                <span>最大输出</span>
                <span>{fmtTokens(minfo?.capabilities?.max_output_tokens)}</span>
              </div>
              <div className="info-row">
                <span>模型族</span>
                <span>{minfo?.capabilities?.model_family || "—"}</span>
              </div>
              <div className="info-row">
                <span>能力</span>
                <span>{capsLabel(minfo?.capabilities)}</span>
              </div>
              <div className="info-row">
                <span>自动识别窗口</span>
                <span>{fmtTokens(minfo?.auto_context_length)}</span>
              </div>
              <div className="info-row">
                <span>配置覆盖窗口</span>
                <span>{minfo?.config_context_length ? fmtTokens(minfo.config_context_length) : "未设置"}</span>
              </div>
            </div>
            <h3 style={{ marginTop: 6 }}>辅助模型</h3>
            <div className="info-list">
              {maux.length === 0 && <div className="muted">没有辅助模型配置</div>}
              {maux.map((t: any) => (
                <div className="info-row" key={t.task}>
                  <span>{AUX_NAMES[t.task] || t.task}</span>
                  <span>
                    {t.provider === "auto" || !t.provider ? "自动" : t.provider}
                    {t.model ? " · " + t.model : ""}
                  </span>
                </div>
              ))}
            </div>
            <div className="sheet-actions">
              <button className="primary" onClick={() => setMinfoOpen(false)}>
                关闭
              </button>
            </div>
          </div>
        </div>
      )}
      {statsOpen && (
        <div className="sheet" onClick={() => setStatsOpen(false)}>
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>本机统计</h3>
            <div className="info-list">
              {!stats ? (
                <div className="muted">加载中…</div>
              ) : (
                <>
                  <div className="stat-kv">
                    <span>会话总数</span>
                    <b>{stats.total ?? "—"}</b>
                  </div>
                  <div className="stat-kv">
                    <span>活跃会话</span>
                    <b>{stats.active_store ?? "—"}</b>
                  </div>
                  <div className="stat-kv">
                    <span>已归档</span>
                    <b>{stats.archived ?? "—"}</b>
                  </div>
                  <div className="stat-kv">
                    <span>消息数</span>
                    <b>{stats.messages ?? "—"}</b>
                  </div>
                  {Object.entries(stats.by_source || {}).map(([k, v]) => (
                    <div className="stat-kv sub" key={k}>
                      <span>来源 · {STATS_SRC_LABEL[k] || k}</span>
                      <b>{String(v)}</b>
                    </div>
                  ))}
                </>
              )}
            </div>
            <div className="sheet-actions">
              <button onClick={() => setStatsOpen(false)}>关闭</button>
            </div>
          </div>
        </div>
      )}
      {profOpen && (
        <div className="sheet" onClick={() => setProfOpen(false)}>
          <div className="sheet-body" onClick={(e) => e.stopPropagation()}>
            <h3>切换 Profile</h3>
            <div className="info-list">
              {profiles.length === 0 && <div className="muted">没有读到 profile 列表</div>}
              {profiles.map((pf: any) => (
                <button className="menu-row" key={pf.name} onClick={() => switchProfile(pf.name)}>
                  <span className="menu-title">
                    {pf.display_name || pf.name}
                    {pf.name === prof ? "（当前）" : ""}
                  </span>
                  <span className="menu-desc">
                    {pf.name}
                    {pf.is_default ? " · 默认" : ""}
                    {pf.gateway_running ? " · 运行中" : ""}
                  </span>
                </button>
              ))}
            </div>
            <div className="sheet-actions">
              <button onClick={() => setProfOpen(false)}>关闭</button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

export default function App() {
  const boot = useStore((s) => s.boot);
  const screen = useStore((s) => s.screen);
  const toast = useStore((s) => s.toast);
  const legacyUi = (() => {
    try {
      return localStorage.getItem("hermes.ui") === "legacy";
    } catch {
      return false;
    }
  })();
  useEffect(() => {
    initTheme();

    // 系统分享入口（Android）：别的 App 分享文本进来 → 放进输入框
    const w = window as any;
    w.__hermesShare = (t: string) => {
      if (typeof t !== "string" || !t.trim()) return;
      // 先落 sessionStorage 兜底：冷启动时 draftIncoming 的 effect 可能还没接上，
      // 即使状态更新丢失，NextApp 挂载/更新时也能从 sessionStorage 取回（见 NextApp.tsx）。
      try {
        sessionStorage.setItem("hermes.pendingShare", t);
      } catch {}
      const st = useStore.getState();
      if (st.screen !== "chat") st.setScreen("chat");
      st.setDraftIncoming(t);
    };
    // 鸿蒙壳：收到新分享时通知页面来取（页面通过 HermesNative.getPendingShare 取走后由原生清空）
    w.__hermesPullPendingShare = () => {
      try {
        const n = w.HermesNative;
        const t = n && typeof n.getPendingShare === "function" ? n.getPendingShare() : "";
        if (t) w.__hermesShare(t);
      } catch {}
    };
    // Android 通知深链：MainActivity.onNewIntent 在页面已运行时调用，直接消费 pendingSession。
    w.__hermesCheckPendingSession = () => {
      try {
        const sid = w.HermesNative && w.HermesNative.getPendingOpenSession ? w.HermesNative.getPendingOpenSession() : "";
        if (!sid) return;
        const st = useStore.getState();
        if (st.screen !== "chat") st.setScreen("chat");
        void st.openSession(String(sid));
      } catch {}
    };
    // 冷启动待取分享：不能在这里同步取——此时 NextApp 的 draftIncoming effect 还没接上，
    // 取走就丢（native getPendingShare 会清空）。交给 NextApp 在 servers 就绪后再取（见 NextApp.tsx）。
    // 软键盘弹起时把正在输入的框滚到可视区（弹层/输入栏）
    const onFocusIn = (e: any) => {
      const t = e.target as HTMLElement;
      if (t && (t.closest?.(".sheet") || t.closest?.(".composer"))) {
        setTimeout(() => {
          try {
            t.scrollIntoView({ block: "center" });
          } catch {}
        }, 250);
      }
    };
    document.addEventListener("focusin", onFocusIn);
    // boot 放到最后：先装好 __hermesShare / 通知深链入口，再触发服务器加载，
    // 否则子组件 NextApp 的 effect 可能先跑而在 __hermesShare 尚未定义时消费掉 pending 分享。
    boot();
    return () => document.removeEventListener("focusin", onFocusIn);
  }, []);
  if (!legacyUi) {
    if (screen === "chat") return <NextApp />;
    if (screen === "servers") return <NextServersScreen />;
    if (screen === "settings") return <NextMoreSettings />;
    if (screen === "tasks") return <NextTasksScreen />;
    if (screen === "skills") return <NextSkillsScreen />;
    if (screen === "files") return <NextFilesScreen />;
    if (screen === "git") return <NextGitScreen />;
    if (screen === "terminal")
      return (
        <Suspense fallback={null}>
          <NextTerminalScreen />
        </Suspense>
      );
    return <NextApp />;
  }
  return (
    <div className="app">
      {screen === "chat" && (
        <>
          <TopBar />
          <UsageBar />
          <Chat />
          <Drawer />
        </>
      )}
      {screen === "servers" && <ServersScreen />}
      {screen === "tasks" && <TasksScreen />}
      {screen === "skills" && <SkillsScreen />}
      {screen === "files" && <FilesScreen />}
      {screen === "git" && <GitScreen />}
      {screen === "terminal" && (
        <Suspense fallback={null}>
          <NextTerminalScreen />
        </Suspense>
      )}
      {screen === "settings" && <SettingsScreen />}
      {toast && <div className="toast">{toast}</div>}
    </div>
  );
}
