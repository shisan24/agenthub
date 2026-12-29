import { Fragment, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useStore } from "../store";
import { apiFetch, canonicalOrigin, normalizeBase } from "../lib/api";
import { switchServer } from "../lib/serverSwitch";
import { Markdown } from "../components/Markdown";
import { Icon, IconButton, Sheet, SheetAction, Btn, Spinner, copyText, saveTextFile, fmtClock, dayGroup, toDate } from "./ui";
import {
  AnimatePresence,
  DURATION,
  EASE,
  StaggerItem,
  StaggerList,
  motion,
  risePresence,
  useMotionPrefs,
} from "./motion";
import { clearSub } from "./nav";

/** 首次会话列表错峰只播一次（返回列表/再进 Tab 不再播） */
let sessionsStaggerPlayed = false;

type Filter = "all" | "computer" | "unread" | "active";
const COMPUTER_SOURCES = ["local", "desktop", "cli", "tui"];
const FILTERS: [Filter, string][] = [
  ["all", "全部"],
  ["computer", "来自电脑"],
  ["unread", "未读"],
  ["active", "进行中"],
];

function sTitle(s: any): string {
  return String(s?.title || s?.summary || s?.display_name || String(s?.id || "").slice(0, 18) || "未命名会话");
}
function sPreview(s: any): string {
  return String(s?.preview || s?.summary || (s?.message_count ? `共 ${s.message_count} 条消息` : "还没有消息"));
}
function isComputer(s: any): boolean {
  return COMPUTER_SOURCES.includes(String(s?.source || ""));
}
function sTime(s: any): any {
  return s?.last_active || s?.last_activity_at || s?.updated_at || s?.started_at || s?.created_at;
}
function sTs(s: any): number {
  const d = toDate(sTime(s));
  return d ? d.getTime() : 0;
}
/** 导出文件名：清洗文件名非法字符并截断，保留 .md 后缀。 */
function exportMdName(title: any): string {
  return (String(title || "会话").replace(/[\\/:*?"<>|]/g, "_").trim() || "会话").slice(0, 60) + ".md";
}

function SkeletonList() {
  return (
    <div className="n-skel-list" aria-hidden="true">
      {[0, 1, 2, 3, 4].map((i) => (
        <div className="n-skel-row" key={i}>
          <div className="n-skel-line w60" />
          <div className="n-skel-line w90" />
          <div className="n-skel-line w30" />
        </div>
      ))}
    </div>
  );
}

function Empty({ icon, title, text, action }: { icon: string; title: string; text?: string; action?: React.ReactNode }) {
  return (
    <div className="n-empty">
      <span className="n-empty-ic">
        <Icon name={icon} size={30} />
      </span>
      <div className="n-empty-title">{title}</div>
      {text && <div className="n-empty-text">{text}</div>}
      {action}
    </div>
  );
}

export default function SessionsScreen({ onOpenChat }: { onOpenChat: () => void }) {
  const sessions = useStore((s) => s.sessions);
  const sessionsError = useStore((s) => s.sessionsError);
  const sessionsLoaded = useStore((s) => s.sessionsLoaded);
  const status = useStore((s) => s.status);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const sessionId = useStore((s) => s.sessionId);
  const toastMsg = useStore((s) => s.toastMsg);
  const loadSessions = useStore((s) => s.loadSessions);
  const openSession = useStore((s) => s.openSession);
  const newChat = useStore((s) => s.newChat);
  const pinSession = useStore((s) => s.pinSession);
  const renameSession = useStore((s) => s.renameSession);
  const deleteSession = useStore((s) => s.deleteSession);
  const exportSession = useStore((s) => s.exportSession);
  const setScreen = useStore((s) => s.setScreen);

  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const srvName = srv?.name || "未连接";

  const [q, setQ] = useState("");
  const [filter, setFilter] = useState<Filter>("all");
  const [hostOpen, setHostOpen] = useState(false);
  const [menuSess, setMenuSess] = useState<any | null>(null);
  const [renaming, setRenaming] = useState<any | null>(null);
  const [renameText, setRenameText] = useState("");
  const [busy, setBusy] = useState(false);
  const [confirmDel, setConfirmDel] = useState(false);
  const [expData, setExpData] = useState<{ md: string; title: string } | null>(null);
  const [expBusy, setExpBusy] = useState(false);
  const [remote, setRemote] = useState<any[]>([]);
  const [remoteBusy, setRemoteBusy] = useState(false);
  const [remoteErr, setRemoteErr] = useState(false);
  const [searchTick, setSearchTick] = useState(0);
  const [peerGroups, setPeerGroups] = useState<any[]>([]);
  const [peerBusy, setPeerBusy] = useState(false);
  const [peerView, setPeerView] = useState<{ peer: any; sess: any } | null>(null);
  const [peerMsgs, setPeerMsgs] = useState<any[]>([]);
  const [peerMsgMeta, setPeerMsgMeta] = useState<any>(null);
  const [peerMsgBusy, setPeerMsgBusy] = useState(false);
  const [peerMsgErr, setPeerMsgErr] = useState("");
  const seqRef = useRef(0);
  const peerSeq = useRef(0);
  const searchRef = useRef<HTMLInputElement | null>(null);
  const sessScrollRef = useRef<HTMLDivElement | null>(null);
  const pullRef = useRef(0);
  const [pull, setPull] = useState(0);
  const [refreshing, setRefreshing] = useState(false);
  const prefs = useMotionPrefs();

  // 从聊天返回时给标题一个 8px 反向入场（其他来源不播）
  const [enterDir] = useState<"back" | "">(() => {
    try {
      const v = sessionStorage.getItem("hermes.next.enter");
      sessionStorage.removeItem("hermes.next.enter");
      return v === "back" ? "back" : "";
    } catch {
      return "";
    }
  });

  // 筛选 chip 指示条：测量选中按钮位置并滑动（连点以最新目标为准，由 motion 中断）
  const chipWrapRef = useRef<HTMLDivElement | null>(null);
  const chipBtnRefs = useRef<Record<string, HTMLButtonElement | null>>({});
  const [chipInd, setChipInd] = useState({ x: 0, w: 0 });
  useLayoutEffect(() => {
    const measure = () => {
      const el = chipBtnRefs.current[filter];
      if (!el) return;
      setChipInd((prev) => {
        const x = el.offsetLeft;
        const w = el.offsetWidth;
        return prev.x === x && prev.w === w ? prev : { x, w };
      });
    };
    measure();
    let ro: ResizeObserver | null = null;
    try {
      if (typeof ResizeObserver !== "undefined" && chipWrapRef.current) {
        ro = new ResizeObserver(measure);
        ro.observe(chipWrapRef.current);
      }
    } catch {}
    window.addEventListener("resize", measure);
    return () => {
      try {
        ro?.disconnect();
      } catch {}
      window.removeEventListener("resize", measure);
    };
  }, [filter]);

  // 首屏前 3 行错峰；续页/搜索/筛选/返回零 stagger
  const [staggerOn, setStaggerOn] = useState(() => !sessionsStaggerPlayed);
  useEffect(() => {
    if (!staggerOn) return;
    if (sessions.length === 0) return;
    if (q.trim() || filter !== "all") {
      sessionsStaggerPlayed = true;
      setStaggerOn(false);
      return;
    }
    sessionsStaggerPlayed = true;
    const t = window.setTimeout(() => setStaggerOn(false), 900);
    return () => window.clearTimeout(t);
  }, [staggerOn, sessions.length, q, filter]);
  const staggerEnabled = staggerOn && !q.trim() && filter === "all";

  useEffect(() => {
    loadSessions().catch(() => {});
  }, []);

  // 下拉刷新：会话列表滚到顶部时向下拉，松手超过阈值刷新
  useEffect(() => {
    const el = sessScrollRef.current;
    if (!el) return;
    let active = false;
    let sx = 0;
    let sy = 0;
    let raf = 0;
    const cancelRaf = () => {
      if (raf) {
        window.cancelAnimationFrame(raf);
        raf = 0;
      }
    };
    const reset = () => {
      active = false;
      cancelRaf();
      pullRef.current = 0;
      setPull(0);
    };
    const onStart = (e: TouchEvent) => {
      if (refreshing || e.touches.length !== 1 || el.scrollTop > 0) return;
      const t = e.touches[0];
      sx = t.clientX;
      sy = t.clientY;
      active = true;
    };
    const onMove = (e: TouchEvent) => {
      if (!active) return;
      if (e.touches.length !== 1) {
        reset();
        return;
      }
      const t = e.touches[0];
      const dx = t.clientX - sx;
      const dy = t.clientY - sy;
      if (dy <= 0 || Math.abs(dx) > Math.abs(dy)) {
        if (dy < 0 || Math.abs(dx) > 8) reset();
        return;
      }
      if (el.scrollTop > 0) {
        reset();
        return;
      }
      const d = Math.min(88, Math.sqrt(dy) * 4.4);
      if (d > 6) {
        if (e.cancelable) e.preventDefault();
        pullRef.current = d;
        if (!raf) {
          raf = window.requestAnimationFrame(() => {
            raf = 0;
            if (active) setPull(pullRef.current);
          });
        }
      }
    };
    const onEnd = async () => {
      if (!active) return;
      active = false;
      cancelRaf();
      const d = pullRef.current;
      if (d >= 56) {
        pullRef.current = 44;
        setPull(44);
        setRefreshing(true);
        try {
          const res = await loadSessions();
          if (res === "ok") toastMsg("会话已刷新");
          else if (res === "failed") toastMsg(useStore.getState().sessionsError || "刷新失败");
        } catch (e: any) {
          toastMsg(e?.message || "刷新失败");
        } finally {
          setRefreshing(false);
          pullRef.current = 0;
          setPull(0);
        }
      } else {
        reset();
      }
    };
    const onCancel = () => reset();
    el.addEventListener("touchstart", onStart, { passive: true });
    el.addEventListener("touchmove", onMove, { passive: false });
    el.addEventListener("touchend", onEnd);
    el.addEventListener("touchcancel", onCancel);
    return () => {
      cancelRaf();
      el.removeEventListener("touchstart", onStart);
      el.removeEventListener("touchmove", onMove);
      el.removeEventListener("touchend", onEnd);
      el.removeEventListener("touchcancel", onCancel);
    };
  }, [refreshing, loadSessions, toastMsg]);

  // 远端正文搜索（本地标题过滤之外的 /api/sessions/search；旧请求丢弃）
  useEffect(() => {
    const k = q.trim();
    if (!k || !srv?.url) {
      seqRef.current++;
      setRemote([]);
      setRemoteBusy(false);
      setRemoteErr(false);
      return;
    }
    const seq = ++seqRef.current;
    setRemote([]);
    setRemoteBusy(true);
    setRemoteErr(false);
    const t = setTimeout(async () => {
      try {
        const r = await apiFetch(srv.url, `/api/sessions/search?q=${encodeURIComponent(k)}&limit=20`);
        if (seq !== seqRef.current) return;
        if (r.ok) {
          const j = await r.json();
          const arr = Array.isArray(j?.results) ? j.results : Array.isArray(j) ? j : [];
          if (seq === seqRef.current) {
            setRemote(arr);
            setRemoteErr(false);
          }
        } else if (seq === seqRef.current) {
          setRemote([]);
          setRemoteErr(true);
        }
      } catch {
        if (seq === seqRef.current) {
          setRemote([]);
          setRemoteErr(true);
        }
      } finally {
        if (seq === seqRef.current) setRemoteBusy(false);
      }
    }, 340);
    return () => clearTimeout(t);
  }, [q, srv?.url, searchTick]);

  // 双机只读聚合：当前 Hub 的 /hub/peers/sessions（旧 Hub 404 时静默不显示）
  useEffect(() => {
    const k = q.trim();
    if (!srv?.url || status !== "online") {
      peerSeq.current++;
      setPeerGroups([]);
      setPeerBusy(false);
      return;
    }
    const seq = ++peerSeq.current;
    setPeerBusy(true);
    const t = setTimeout(async () => {
      try {
        const r = await apiFetch(srv.url, `/hub/peers/sessions?q=${encodeURIComponent(k)}&limit=${k ? 20 : 4}`);
        if (seq !== peerSeq.current) return;
        if (r.ok) {
          const j = await r.json();
          if (seq === peerSeq.current) setPeerGroups(Array.isArray(j?.peers) ? j.peers : []);
        } else if (seq === peerSeq.current) setPeerGroups([]);
      } catch {
        if (seq === peerSeq.current) setPeerGroups([]);
      } finally {
        if (seq === peerSeq.current) setPeerBusy(false);
      }
    }, k ? 360 : 120);
    return () => clearTimeout(t);
  }, [q, srv?.url, status]);

  const peerServerName = (p: any) => {
    const u = normalizeBase(String(p?.url || ""));
    const uo = canonicalOrigin(u);
    const hit = servers.find((sv: any) => {
      const so = canonicalOrigin(sv.url);
      return uo ? so === uo : normalizeBase(sv.url) === u;
    });
    return hit?.name || p?.name || u || "其他电脑";
  };

  const peerVisible = useMemo(() => {
    const localIds = new Set(sessions.map((s: any) => String(s.id)));
    return peerGroups
      .map((pg: any) => ({ ...pg, visible: (pg.sessions || []).filter((x: any) => !localIds.has(String(x.id))) }))
      .filter((pg: any) => pg.ok ? pg.visible.length > 0 : !!q.trim());
  }, [peerGroups, sessions, q]);

  const openPeer = async (pg: any, sess: any) => {
    setPeerView({ peer: pg, sess });
    setPeerMsgs([]);
    setPeerMsgMeta(null);
    setPeerMsgErr("");
    setPeerMsgBusy(true);
    try {
      const r = await apiFetch(
        srv.url,
        `/hub/peers/sessions/${encodeURIComponent(String(pg.name))}/messages?sid=${encodeURIComponent(String(sess.id))}`
      );
      const j = await r.json().catch(() => ({}));
      if (!r.ok || !j?.ok) throw new Error(String(j?.detail || j?.error || "读取失败"));
      setPeerMsgs(Array.isArray(j.messages) ? j.messages : []);
      setPeerMsgMeta(j.session || null);
    } catch (e: any) {
      setPeerMsgErr(e?.message || "读取失败");
    } finally {
      setPeerMsgBusy(false);
    }
  };

  const counts = useMemo(
    () => ({
      all: sessions.length,
      computer: sessions.filter(isComputer).length,
      unread: sessions.filter((s: any) => s.unread).length,
      active: sessions.filter((s: any) => s.is_active).length,
    }),
    [sessions]
  );

  const list = useMemo(() => {
    const k = q.trim().toLowerCase();
    let arr = [...sessions];
    if (filter === "computer") arr = arr.filter(isComputer);
    else if (filter === "unread") arr = arr.filter((s: any) => s.unread);
    else if (filter === "active") arr = arr.filter((s: any) => s.is_active);
    if (k) {
      arr = arr.filter((s: any) =>
        [sTitle(s), sPreview(s), s.summary, s.display_name]
          .filter(Boolean)
          .some((x: any) => String(x).toLowerCase().includes(k))
      );
    }
    return arr.sort((a: any, b: any) => Number(!!b.pinned) - Number(!!a.pinned) || sTs(b) - sTs(a));
  }, [sessions, q, filter]);

  const groups = useMemo(() => {
    const pinned = list.filter((s: any) => s.pinned);
    const rest = list.filter((s: any) => !s.pinned);
    const g: { today: any[]; yesterday: any[]; earlier: any[] } = { today: [], yesterday: [], earlier: [] };
    for (const s of rest) g[dayGroup(sTime(s))].push(s);
    return { pinned, ...g };
  }, [list]);

  const remoteList = useMemo(() => {
    const seen = new Set(list.map((s: any) => String(s.id)));
    return remote.filter((r: any) => {
      const id = String(r?.session_id || r?.id || "");
      return id && !seen.has(id);
    });
  }, [remote, list]);

  const open = async (id: string) => {
    const st = useStore.getState();
    if (st.sessionId === id) {
      // 同一个会话再次点开不会触发 sessionId 变化，这里显式进入对话页
      onOpenChat();
      return;
    }
    try {
      const ok = await openSession(id);
      if (!ok) {
        toastMsg(useStore.getState().error || "打开会话失败，请重试");
      }
      // 成功进入聊天由 NextApp 的 sessionId 订阅完成；这里不再二次导航，避免返回后被拉回
    } catch (e: any) {
      toastMsg(e?.message || "打开会话失败");
    }
  };

  const startNew = () => {
    newChat();
    onOpenChat();
  };

  const togglePin = async (s: any) => {
    try {
      await pinSession(s.id, !s.pinned);
      toastMsg(s.pinned ? "已取消置顶" : "已置顶");
    } catch (e: any) {
      toastMsg(e?.message || "操作失败");
    }
  };

  const doExport = async (s: any) => {
    if (expBusy) return;
    setExpBusy(true);
    try {
      const r = await exportSession(s.id);
      if (r) {
        setMenuSess(null);
        setExpData(r);
      } else toastMsg("导出失败");
    } catch (e: any) {
      toastMsg(e?.message || "导出失败");
    } finally {
      setExpBusy(false);
    }
  };

  const doDelete = async (s: any) => {
    if (busy) return;
    setBusy(true);
    try {
      await deleteSession(s.id);
      setConfirmDel(false);
      setMenuSess(null);
      toastMsg("已删除会话");
    } catch (e: any) {
      toastMsg(e?.message || "删除失败");
    } finally {
      setBusy(false);
    }
  };

  const saveRename = async () => {
    const t = renameText.trim();
    if (!t || !renaming || busy) return;
    setBusy(true);
    try {
      await renameSession(renaming.id, t);
      setRenaming(null);
      setMenuSess(null);
      toastMsg("已重命名");
    } catch (e: any) {
      toastMsg(e?.message || "重命名失败");
    } finally {
      setBusy(false);
    }
  };

  const emptyFilter = list.length === 0 && remoteList.length === 0 && !remoteBusy;

  const renderRow = (s: any, idx: number) => {
    const row = (
      <SessionRow
        s={s}
        onOpen={open}
        onMenu={(x) => {
          setConfirmDel(false);
          setMenuSess(x);
        }}
        onPin={togglePin}
        onDeleteRequest={(x) => {
          setMenuSess(x);
          setConfirmDel(true);
        }}
      />
    );
    return idx < 3 ? (
      <StaggerItem key={s.id} index={idx}>
        {row}
      </StaggerItem>
    ) : (
      <Fragment key={s.id}>{row}</Fragment>
    );
  };

  return (
    <div className="n-page n-sessions" data-enter={enterDir || undefined}>
      <header className="n-sess-head">
        <div className="n-head-row">
          <h1 className="n-h1">会话</h1>
          <div className="n-head-actions">
            <button type="button" className="n-host-pill" onClick={() => setHostOpen(true)} aria-label="切换电脑">
              <span className={"n-dot " + status} />
              <span className="n-host-name">{srvName}</span>
              <Icon name="down" size={14} />
            </button>
            <button type="button" className="n-newbtn" onClick={startNew} aria-label="新会话">
              <Icon name="plus" size={21} />
            </button>
          </div>
        </div>
        <div className="n-searchwrap">
          <Icon name="search" size={19} />
          <input
            ref={searchRef}
            className="n-search"
            placeholder="搜索会话"
            value={q}
            onChange={(e) => setQ(e.target.value)}
            onKeyDown={(e) => {
              if (e.nativeEvent.isComposing || e.keyCode === 229) return;
              if (e.key === "Escape") {
                setQ("");
                searchRef.current?.blur();
              }
            }}
            aria-label="搜索会话"
          />
          {q.trim() && (
            <button className="n-search-clear" aria-label="清除搜索" onClick={() => setQ("")}>
              <Icon name="x" size={16} />
            </button>
          )}
        </div>
        {q.trim() && srv?.name && <div className="n-search-scope">在{srv.name}搜索{q.trim() ? ` · “${q.trim()}”` : ""}</div>}
        <div className="n-chips n-chips--slider" role="tablist" aria-label="筛选会话" ref={chipWrapRef}>
          {chipInd.w > 0 && (
            <motion.span
              className="n-chip-ind"
              aria-hidden="true"
              initial={false}
              animate={{ x: chipInd.x, width: chipInd.w }}
              transition={
                prefs.reduced || prefs.lite
                  ? { duration: 0 }
                  : { duration: DURATION.local, ease: EASE.enter }
              }
            />
          )}
          {FILTERS.map(([k, label]) => (
            <button
              key={k}
              role="tab"
              aria-selected={filter === k}
              className={"n-chip" + (filter === k ? " on" : "")}
              ref={(el) => {
                chipBtnRefs.current[k] = el;
              }}
              onClick={() => setFilter(k)}
            >
              {label}
            </button>
          ))}
        </div>
      </header>

      <AnimatePresence initial={false}>
        {status === "offline" && (
          <motion.div key="banner-offline" className="n-banner n-banner-offline" role="status" {...risePresence(prefs)}>
            <Icon name="alert" size={16} />
            <span>已离线 · 显示缓存内容</span>
          </motion.div>
        )}
        {(status === "connecting" || status === "idle") && sessions.length === 0 && (
          <motion.div key="banner-connecting" className="n-banner n-banner-muted" role="status" {...risePresence(prefs)}>
            <Spinner size={14} />
            <span>正在连接{srv?.name ? ` ${srv.name}` : ""}…</span>
          </motion.div>
        )}
        {status === "unauthorized" && (
          <motion.div key="banner-unauth" className="n-banner n-banner-warn" role="status" {...risePresence(prefs)}>
            <Icon name="lock" size={16} />
            <span>登录已过期，请重新登录</span>
          </motion.div>
        )}
        {sessionsError && status !== "offline" && status !== "unauthorized" && (
          <motion.div key="banner-error" className="n-banner n-banner-warn" role="alert" {...risePresence(prefs)}>
            <Icon name="alert" size={16} />
            <span>{sessionsError}</span>
            <button type="button" className="n-banner-act" onClick={() => void loadSessions()}>
              重试
            </button>
          </motion.div>
        )}
      </AnimatePresence>

      <div className="n-scroll n-sess-scroll" ref={sessScrollRef}>
        <div
          className={"n-pull" + (refreshing ? " refreshing" : "")}
          style={{ height: refreshing ? 44 : pull || 0 }}
          aria-hidden={!refreshing && pull < 4}
        >
          {refreshing ? <Spinner size={14} /> : <Icon name="down" size={14} />}
          <span>{refreshing ? "正在刷新会话…" : pull >= 56 ? "松开刷新" : "下拉刷新"}</span>
        </div>
        {sessions.length === 0 && status === "offline" && (
          <Empty
            icon="chat"
            title="当前离线"
            text="没有可显示的缓存会话，联网后再刷新。"
          />
        )}
        {sessions.length === 0 && status !== "offline" && !sessionsLoaded && !sessionsError && (
          <SkeletonList />
        )}
        {sessions.length === 0 && sessionsError && status !== "offline" && status !== "unauthorized" && (
          <Empty
            icon="alert"
            title="会话暂时读不到"
            text={sessionsError}
            action={<Btn variant="primary" onClick={() => void loadSessions()}>重试</Btn>}
          />
        )}
        {sessions.length === 0 && sessionsLoaded && !sessionsError && !q.trim() && (
          <Empty
            icon="chat"
            title="在这台电脑开始"
            text="发消息、选文件，或在电脑上让它先开始一段工作。"
            action={<Btn variant="primary" onClick={startNew}>新对话</Btn>}
          />
        )}
        {sessions.length > 0 && emptyFilter && (
          <Empty
            icon="search"
            title={q.trim() ? "没找到匹配的会话" : filter === "unread" ? "没有未读会话" : filter === "active" ? "现在没有进行中的会话" : "这个筛选下没有会话"}
            text={q.trim() ? "换个关键词，或检查拼写。" : undefined}
            action={
              <Btn
                variant="secondary"
                onClick={() => {
                  setQ("");
                  setFilter("all");
                }}
              >
                查看全部
              </Btn>
            }
          />
        )}

        <StaggerList enabled={staggerEnabled}>
        {groups.pinned.length > 0 && (
          <section className="n-group">
            <div className="n-group-title">
              <span>置顶</span>
            </div>
            {groups.pinned.map((s: any, i: number) => renderRow(s, i))}
          </section>
        )}
        {groups.today.length > 0 && (
          <section className="n-group">
            {groups.pinned.length > 0 || groups.today.length > 0 ? <div className="n-group-title"><span>今天</span></div> : null}
            {groups.today.map((s: any, i: number) => renderRow(s, groups.pinned.length + i))}
          </section>
        )}
        {groups.yesterday.length > 0 && (
          <section className="n-group">
            <div className="n-group-title"><span>昨天</span></div>
            {groups.yesterday.map((s: any, i: number) => renderRow(s, groups.pinned.length + groups.today.length + i))}
          </section>
        )}
        {groups.earlier.length > 0 && (
          <section className="n-group">
            <div className="n-group-title"><span>更早</span></div>
            {groups.earlier.map((s: any, i: number) => renderRow(s, groups.pinned.length + groups.today.length + groups.yesterday.length + i))}
          </section>
        )}
        </StaggerList>

        {(peerVisible.length > 0 || peerBusy) && (
          <section className="n-group n-peer-group">
            <div className="n-group-title">
              <span>其他电脑 · 只读</span>
              {peerBusy && <Spinner size={12} />}
            </div>
            {peerVisible.map((pg: any) => (
              <div key={"peer-" + pg.name + pg.url} className="n-peer-block">
                <div className="n-peer-head">
                  <span className="n-peer-name">{peerServerName(pg)}</span>
                  {pg.ok ? <span className="n-peer-ro">只读</span> : <span className="n-peer-err">{pg.error || "连不上"}</span>}
                </div>
                {pg.visible.slice(0, q.trim() ? 20 : 4).map((s: any) => (
                  <div
                    key={"p-" + pg.name + s.id}
                    className="n-row n-row-peer"
                    role="button"
                    tabIndex={0}
                    onClick={() => openPeer(pg, s)}
                    onKeyDown={(e) => {
                      if (e.key === "Enter") openPeer(pg, s);
                    }}
                  >
                    <div className="n-row-main">
                      <div className="n-row-top">
                        <span className="n-row-title">{sTitle(s)}</span>
                        <span className="n-row-time">{fmtClock(sTime(s))}</span>
                      </div>
                      <div className="n-row-preview">{s.preview || (s.message_count ? `共 ${s.message_count} 条消息` : "还没有消息")}</div>
                      <div className="n-row-meta">
                        <span className="n-row-meta-item">只读 · 共 {s.message_count ?? 0} 条</span>
                      </div>
                    </div>
                  </div>
                ))}
              </div>
            ))}
          </section>
        )}
        {q.trim() && remoteBusy && remoteList.length === 0 && (
          <div className="n-remote-cap"><Spinner size={13} /> 正在搜消息内容…</div>
        )}
        {q.trim() && remoteErr && !remoteBusy && (
          <div className="n-remote-cap n-remote-err" role="status">
            全文搜索失败，仅显示本地结果
            <button type="button" className="n-linkbtn" onClick={() => setSearchTick((x) => x + 1)}>
              重试
            </button>
          </div>
        )}
        {remoteList.length > 0 && (
          <section className="n-group">
            <div className="n-group-title"><span>消息内容匹配</span></div>
            {remoteList.map((r: any) => {
              const rid = String(r.session_id || r.id || "");
              const known = sessions.find((s: any) => String(s.id) === rid);
              const title = r.title || (known ? sTitle(known) : rid.slice(0, 18));
              const snippet = r.snippet || r.text || r.preview || r.content || "";
              return (
                <div
                  key={"r-" + rid}
                  className="n-row n-row-remote"
                  role="button"
                  tabIndex={0}
                  onClick={() => open(rid)}
                  onKeyDown={(e) => {
                    if (e.key === "Enter") open(rid);
                  }}
                >
                  <div className="n-row-main">
                    <div className="n-row-top">
                      <span className="n-row-title">{title}</span>
                    </div>
                    {snippet && <div className="n-row-preview">{String(snippet).replace(/\s+/g, " ")}</div>}
                    <div className="n-row-meta">
                      <span className="n-tag">来自消息</span>
                    </div>
                  </div>
                </div>
              );
            })}
          </section>
        )}
        <div className="n-fab-space" />
      </div>

      {/* 切换电脑 */}
      <Sheet open={hostOpen} onClose={() => setHostOpen(false)} title="电脑">
        <div className="n-host-list">
          {servers.map((sv) => (
            <button
              key={sv.id}
              type="button"
              className={"n-host-item" + (sv.id === currentId ? " on" : "")}
              onClick={async () => {
                if (sv.id !== currentId) {
                  try {
                    await switchServer(sv);
                  } catch (e: any) {
                    toastMsg(e?.message || "切换电脑失败");
                    return;
                  }
                }
                setHostOpen(false);
              }}
            >
              <span className={"n-dot " + (sv.id === currentId ? status : "idle")} />
              <span className="n-host-meta">
                <span className="n-host-item-name">{sv.name || sv.url}</span>
                <span className="n-host-item-url">{sv.url}</span>
              </span>
              {sv.id === currentId && <span className="n-tag n-tag-tint">当前</span>}
            </button>
          ))}
        </div>
        <div className="n-sheet-foot">
          <Btn
            variant="secondary"
            block
            onClick={() => {
              setHostOpen(false);
              clearSub();
              setScreen("servers");
            }}
          >
            添加或管理电脑
          </Btn>
        </div>
      </Sheet>

      {/* 会话操作 */}
      <Sheet
        open={!!menuSess && !renaming && !expData}
        onClose={() => {
          setMenuSess(null);
          setConfirmDel(false);
        }}
        title={
          menuSess ? (
            <div className="n-sheet-head2">
              <div className="n-sheet-sess-title">{sTitle(menuSess)}</div>
              <div className="n-sheet-sub">{srvName} · {isComputer(menuSess) ? "来自电脑" : "手机"}</div>
            </div>
          ) : undefined
        }
      >
        {menuSess && !confirmDel && (
          <div className="n-action-list">
            <SheetAction icon="right" onClick={() => { const x = menuSess; setMenuSess(null); open(x.id); }}>打开会话</SheetAction>
            <SheetAction icon="pin" onClick={() => { togglePin(menuSess); setMenuSess(null); }}>
              {menuSess.pinned ? "取消置顶" : "置顶"}
            </SheetAction>
            <SheetAction
              icon="edit"
              onClick={() => {
                setMenuSess(null);
                setRenameText(sTitle(menuSess));
                setRenaming(menuSess);
              }}
            >
              重命名
            </SheetAction>
            <SheetAction icon="export" onClick={() => doExport(menuSess)} disabled={expBusy}>
              {expBusy ? "正在导出…" : "导出对话"}
            </SheetAction>
            <SheetAction icon="trash" danger onClick={() => setConfirmDel(true)}>
              删除会话
            </SheetAction>
          </div>
        )}
        {menuSess && confirmDel && (
          <div className="n-confirm">
            <div className="n-confirm-title">删除这个会话？</div>
            <div className="n-confirm-text">
              将删除「{sTitle(menuSess)}」以及它在{menuSess.message_count != null ? ` ${menuSess.message_count} 条` : ""}消息。删除后无法恢复。
            </div>
            <div className="n-confirm-actions">
              <Btn variant="secondary" block onClick={() => setConfirmDel(false)} disabled={busy}>
                取消
              </Btn>
              <Btn variant="danger" block busy={busy} onClick={() => doDelete(menuSess)}>
                删除会话
              </Btn>
            </div>
          </div>
        )}
      </Sheet>

      {/* 重命名 */}
      <Sheet
        open={!!renaming}
        onClose={() => {
          if (busy) return;
          setMenuSess(null);
          setRenaming(null);
        }}
        title="重命名会话"
      >
        <div className="n-form">
          <input
            className="n-input"
            value={renameText}
            autoFocus
            onChange={(e) => setRenameText(e.target.value)}
            onKeyDown={(e) => {
              if (e.nativeEvent.isComposing || e.keyCode === 229) return;
              if (e.key === "Enter") {
                e.preventDefault();
                saveRename();
              }
            }}
            placeholder="会话名称"
            aria-label="会话名称"
          />
          <div className="n-form-actions">
            <Btn
              variant="secondary"
              block
              onClick={() => {
                setMenuSess(null);
                setRenaming(null);
              }}
              disabled={busy}
            >
              取消
            </Btn>
            <Btn variant="primary" block busy={busy} disabled={!renameText.trim()} onClick={saveRename}>
              保存
            </Btn>
          </div>
        </div>
      </Sheet>

      {/* 导出预览 */}
      <Sheet
        open={!!expData}
        onClose={() => setExpData(null)}
        title={
          expData ? (
            <div className="n-sheet-head2">
              <div className="n-sheet-sess-title">导出对话</div>
              <div className="n-sheet-sub">全文 · {expData.title}</div>
            </div>
          ) : undefined
        }
      >
        <pre className="n-export-preview">{expData?.md?.slice(0, 6000) || ""}</pre>
        {!!expData?.md && expData.md.length > 6000 && (
          <div className="n-share-hint">
            <Icon name="info" size={14} />
            <span>
              预览只显示前 6000 字，完整内容共 {expData.md.length} 字；「复制全文」「下载 .md」都会使用完整内容。
            </span>
          </div>
        )}
        <div className="n-form-actions">
          <Btn variant="secondary" block onClick={() => setExpData(null)}>
            关闭
          </Btn>
          <Btn
            variant="primary"
            block
            onClick={async () => {
              if (!expData) return;
              const ok = await copyText(expData.md);
              toastMsg(ok ? "已复制全文" : "复制失败，请长按选择");
            }}
          >
            复制全文
          </Btn>
        </div>
        <div className="n-form-actions">
          <Btn
            variant="secondary"
            block
            onClick={() => {
              if (!expData) return;
              // 安卓壳有 HermesNative.saveFile 时走原生保存；桥不可用/失败则自动回退 Blob 下载
              const res = saveTextFile(exportMdName(expData.title), "text/markdown;charset=utf-8", String(expData.md || ""));
              if (res === "native") return; // saveTextFile 已提示「已保存到手机」
              toastMsg(res === "blob" ? "已开始下载" : "下载失败");
            }}
          >
            下载 .md
          </Btn>
        </div>
      </Sheet>

      {/* 其他电脑会话 · 只读预览 */}
      <Sheet
        open={!!peerView}
        onClose={() => {
          setPeerView(null);
          setPeerMsgs([]);
          setPeerMsgErr("");
        }}
        title={
          peerView ? (
            <div className="n-sheet-head2">
              <div className="n-sheet-sess-title">{sTitle(peerView.sess)}</div>
              <div className="n-sheet-sub">{peerServerName(peerView.peer)} · 只读</div>
            </div>
          ) : undefined
        }
      >
        {peerView && (
          <div className="n-peer-view">
            {peerMsgBusy && (
              <div className="n-peer-note">
                <Spinner size={13} /> 正在读取…
              </div>
            )}
            {peerMsgErr && <div className="n-peer-err-box">读取失败：{peerMsgErr}</div>}
            {!peerMsgBusy && !peerMsgErr && (
              <>
                <div className="n-peer-note">
                  只读预览：不会发送消息、不会改动{peerServerName(peerView.peer)}。
                  {peerMsgMeta?.message_count ? ` 共 ${peerMsgMeta.message_count} 条消息。` : ""}
                </div>
                {peerMsgs.length === 0 && <div className="n-peer-note">这段会话没有可显示的文字消息。</div>}
                {peerMsgs.map((m: any, i: number) => (
                  <div key={m.id ?? i} className={"n-peer-msg " + (m.role === "user" ? "user" : "assistant")}>
                    <div className="n-peer-msg-role">
                      {m.role === "user" ? "你" : "Hermes"} · {fmtClock(m.timestamp)}
                    </div>
                    <div className="n-peer-msg-body">
                      {m.role === "user" ? <div className="n-peer-plain">{m.content}</div> : <Markdown text={String(m.content || "")} />}
                    </div>
                  </div>
                ))}
                <div className="n-form-actions">
                  <Btn variant="secondary" block onClick={() => { setPeerView(null); setPeerMsgs([]); setPeerMsgErr(""); }}>
                    关闭
                  </Btn>
                </div>
              </>
            )}
          </div>
        )}
      </Sheet>
    </div>
  );
}

const SWIPE_ACTIONS_W = 152;

function SessionRow({
  s,
  onOpen,
  onMenu,
  onPin,
  onDeleteRequest,
}: {
  s: any;
  onOpen: (id: string) => void;
  onMenu: (s: any) => void;
  onPin: (s: any) => void;
  onDeleteRequest: (s: any) => void;
}) {
  const timer = useRef<number | null>(null);
  const start = useRef<{ x: number; y: number } | null>(null);
  const suppress = useRef(false);
  const mode = useRef<"" | "swipe" | "scroll" | "longpress">("");
  const dxRef = useRef(0);
  const rowRef = useRef<HTMLDivElement | null>(null);
  const [dx, setDx] = useState(0);
  const [open, setOpen] = useState(false);
  const [dragging, setDragging] = useState(false);
  const clearTimer = () => {
    if (timer.current) {
      window.clearTimeout(timer.current);
      timer.current = null;
    }
  };
  const clear = () => {
    clearTimer();
    start.current = null;
    mode.current = "";
  };
  const closeSwipe = () => {
    setOpen(false);
    setDx(0);
    dxRef.current = 0;
  };
  useEffect(() => clear, []);
  useEffect(() => {
    if (!open) return;
    const onDoc = (e: PointerEvent) => {
      const t = e.target as Node | null;
      if (rowRef.current && t && !rowRef.current.contains(t)) closeSwipe();
    };
    document.addEventListener("pointerdown", onDoc, true);
    return () => document.removeEventListener("pointerdown", onDoc, true);
  }, [open]);
  const preview = sPreview(s);
  const when = fmtClock(sTime(s));
  return (
    <div
      ref={rowRef}
      className={"n-row n-row-swipe" + (open ? " swiped" : "") + (s.pinned ? " pinned" : "") + (s.is_active ? " active" : "")}
      onPointerDown={(e) => {
        const t = e.target as HTMLElement | null;
        if (t && t.closest?.(".n-row-more, .n-row-actions")) return;
        if (e.button && e.button !== 0) return;
        suppress.current = false;
        start.current = { x: e.clientX, y: e.clientY };
        mode.current = "";
        clearTimer();
        if (!open) {
          timer.current = window.setTimeout(() => {
            suppress.current = true;
            mode.current = "longpress";
            onMenu(s);
          }, 420);
        }
      }}
      onPointerMove={(e) => {
        if (!start.current || mode.current === "scroll" || mode.current === "longpress") return;
        const dxRaw = e.clientX - start.current.x;
        const dyRaw = e.clientY - start.current.y;
        if (mode.current === "") {
          if (Math.abs(dxRaw) > 10 && Math.abs(dxRaw) > Math.abs(dyRaw) * 1.2) {
            mode.current = "swipe";
            clearTimer();
            suppress.current = true;
            setDragging(true);
            try {
              e.currentTarget.setPointerCapture(e.pointerId);
            } catch {}
          } else if (Math.abs(dyRaw) > 8) {
            mode.current = "scroll";
            clearTimer();
            start.current = null;
            return;
          } else {
            return;
          }
        }
        if (mode.current === "swipe") {
          const base = open ? -SWIPE_ACTIONS_W : 0;
          const next = Math.max(-SWIPE_ACTIONS_W - 16, Math.min(0, base + dxRaw));
          dxRef.current = next;
          setDx(next);
        }
      }}
      onPointerUp={(e) => {
        if (mode.current === "longpress") {
          // 长按菜单已经打开：保留 suppress 让随后的 click 不再触发打开会话
          clear();
          return;
        }
        if (mode.current === "swipe") {
          const shouldOpen = dxRef.current < -SWIPE_ACTIONS_W * 0.42;
          const target = shouldOpen ? -SWIPE_ACTIONS_W : 0;
          setOpen(shouldOpen);
          setDx(target);
          dxRef.current = target;
          setDragging(false);
          try {
            e.currentTarget.releasePointerCapture(e.pointerId);
          } catch {}
          clear();
          window.setTimeout(() => {
            suppress.current = false;
          }, 80);
        } else {
          clear();
        }
      }}
      onPointerCancel={() => {
        if (mode.current === "swipe") {
          const target = open ? -SWIPE_ACTIONS_W : 0;
          setDx(target);
          dxRef.current = target;
          setDragging(false);
        }
        clear();
      }}
      onContextMenu={(e) => {
        e.preventDefault();
        clear();
        if (!open) onMenu(s);
      }}
    >
      <div className="n-row-actions" aria-hidden={!open}>
        <button
          type="button"
          className="n-row-act"
          tabIndex={open ? 0 : -1}
          onPointerDown={(e) => e.stopPropagation()}
          onClick={(e) => {
            e.stopPropagation();
            closeSwipe();
            onPin(s);
          }}
        >
          <Icon name="pin" size={18} />
          <span>{s.pinned ? "取消" : "置顶"}</span>
        </button>
        <button
          type="button"
          className="n-row-act del"
          tabIndex={open ? 0 : -1}
          onPointerDown={(e) => e.stopPropagation()}
          onClick={(e) => {
            e.stopPropagation();
            closeSwipe();
            onDeleteRequest(s);
          }}
        >
          <Icon name="trash" size={18} />
          <span>删除</span>
        </button>
      </div>
      <div
        className={"n-row-front" + (dragging ? " dragging" : "")}
        style={dx ? { transform: `translateX(${dx}px)` } : undefined}
      >
        <button
          type="button"
          className="n-row-main n-row-open"
          aria-label={`${sTitle(s)}，${s.is_active ? "进行中，" : ""}${s.unread ? "未读，" : ""}${when}`}
          onClick={() => {
            if (suppress.current) {
              suppress.current = false;
              return;
            }
            if (open) {
              closeSwipe();
              return;
            }
            onOpen(s.id);
          }}
        >
          <span className="n-row-top">
            <span className="n-row-title">
              {s.unread && <span className="n-unread-dot" aria-label="未读" />}
              {sTitle(s)}
            </span>
            <span className="n-row-time">{when}</span>
          </span>
          <span className="n-row-preview">{preview}</span>
          {(s.is_active || s.pinned) && (
            <span className="n-row-meta">
              {s.is_active && <span className="n-row-meta-item on">进行中</span>}
              {s.pinned && <span className="n-row-meta-item">置顶</span>}
            </span>
          )}
        </button>
        <button
          type="button"
          className="n-row-more"
          aria-label={`${sTitle(s)} 的更多操作`}
          onClick={(e) => {
            e.stopPropagation();
            closeSwipe();
            onMenu(s);
          }}
        >
          <Icon name="more" size={20} />
        </button>
      </div>
    </div>
  );
}
