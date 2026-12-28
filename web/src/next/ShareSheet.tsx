import { useEffect, useMemo, useRef, useState } from "react";
import { getOpenSeq, useStore } from "../store";
import { Icon, Btn, Sheet, Spinner, fmtClock, toDate } from "./ui";
import { draftScopeOf, peekDraft, readDraft, writeDraft } from "./draftKey";

function sTitle(s: any): string {
  return String(s?.title || s?.summary || s?.display_name || String(s?.id || "").slice(0, 18) || "未命名会话");
}
function sTime(s: any): number {
  const d = toDate(s?.last_active || s?.last_activity_at || s?.updated_at || s?.started_at || s?.created_at);
  return d ? d.getTime() : 0;
}

type Target = { kind: "new" } | { kind: "session"; id: string };

export default function ShareSheet({
  text,
  onClose,
  onReady,
}: {
  text: string;
  onClose: () => void;
  onReady: (target: Target) => void;
}) {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const sessions = useStore((s) => s.sessions);
  const sessionId = useStore((s) => s.sessionId);
  const openSessionForShare = useStore((s) => s.openSessionForShare);
  const newChat = useStore((s) => s.newChat);
  const toastMsg = useStore((s) => s.toastMsg);

  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const srvName = srv?.name || "这台电脑";

  const [step, setStep] = useState<"pick" | "confirm">("pick");
  const [target, setTarget] = useState<Target | null>(null);
  const [q, setQ] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");
  const shareSeq = useRef(0);
  const confirmingRef = useRef(false);

  useEffect(() => {
    setStep("pick");
    setTarget(null);
    setQ("");
    setBusy(false);
    setErr("");
    shareSeq.current++;
    confirmingRef.current = false;
  }, [text]);

  const list = useMemo(() => {
    const k = q.trim().toLowerCase();
    const arr = [...sessions].sort((a: any, b: any) => sTime(b) - sTime(a));
    if (!k) return arr.slice(0, 30);
    return arr
      .filter((s: any) => [sTitle(s), s.summary, s.preview].filter(Boolean).some((x: any) => String(x).toLowerCase().includes(k)))
      .slice(0, 40);
  }, [sessions, q]);

  const targetTitle =
    target?.kind === "session" ? sTitle(sessions.find((s: any) => s.id === target.id)) || "会话" : "新会话";
  // 草稿作用域：当前电脑 + profile；新会话的 __new__ 也按作用域分开
  const draftScope = draftScopeOf(srv);
  const targetSid = target?.kind === "session" ? target.id : "";
  const hasDraft = !!target && !!peekDraft(targetSid, draftScope);

  const pick = (t: Target) => {
    setTarget(t);
    setStep("confirm");
  };

  const confirm = async () => {
    if (!target || busy || confirmingRef.current) return;
    confirmingRef.current = true;
    setBusy(true);
    setErr("");
    const ticket = ++shareSeq.current;
    const sid = target.kind === "session" ? target.id : "";
    try {
      if (target.kind === "session") {
        // openSession 本身会递增序号：由 openSessionForShare 交回本次请求序号再比较
        const { ok, seq } = await openSessionForShare(target.id);
        if (ticket !== shareSeq.current) return;
        const s = useStore.getState();
        const active = s.servers.find((x) => x.id === s.currentId) || s.servers[0];
        if (!ok || seq !== getOpenSeq() || (s.sessionId || "") !== sid || draftScopeOf(active) !== draftScope) {
          throw new Error("未写入草稿，请重新确认目标");
        }
      } else {
        newChat();
      }
      // 目标确认成功后才写草稿：保留原草稿，分享内容追加到末尾（不覆盖）
      const old = readDraft(sid, draftScope);
      const next = old.trim() ? old.trimEnd() + "\n\n" + text : text;
      writeDraft(sid, next, draftScope);
      onReady(target);
    } catch (e: any) {
      if (ticket === shareSeq.current) {
        const msg = e?.message || "打开目标会话失败，请重试";
        setErr(msg);
        setBusy(false);
        toastMsg(msg);
      }
    } finally {
      confirmingRef.current = false;
    }
  };

  const targetRow = (t: Target, title: string, sub: string, time?: string) => {
    const on = t.kind === "session" ? target?.kind === "session" && target.id === t.id : target?.kind === "new";
    return (
      <button
        type="button"
        key={t.kind === "session" ? t.id : "new"}
        className={"n-share-row" + (on ? " on" : "")}
        onClick={() => pick(t)}
      >
        <span className="n-share-ic">
          <Icon name={t.kind === "new" ? "plus" : "chat"} size={19} />
        </span>
        <span className="n-share-row-meta">
          <span className="n-share-row-title">{title}</span>
          <span className="n-share-row-sub">{sub}</span>
        </span>
        {time && <span className="n-share-time">{time}</span>}
        <Icon name="right" size={16} />
      </button>
    );
  };

  return (
    <Sheet
      open
      onClose={() => (busy ? null : onClose())}
      title={
        <div className="n-sheet-head2">
          <div className="n-sheet-sess-title">分享到 Hermes</div>
          <div className="n-sheet-sub">
            目标电脑：{srvName}
            {servers.length > 1 ? "（只列出当前电脑的会话）" : ""}
          </div>
        </div>
      }
    >
      <div className="n-share-text" aria-label="要分享的文本">
        {text.slice(0, 800)}
      </div>

      {step === "pick" && (
        <>
          <div className="n-share-cap">先选当前电脑上的哪个会话（分享内容只写入当前电脑）</div>
          {servers.length > 1 && (
            <div className="n-share-hint">
              <Icon name="info" size={14} />
              <span>其他电脑：先在登录页或电脑管理里切换并登录，再回来分享。</span>
            </div>
          )}
          {sessions.length > 4 && (
            <div className="n-share-searchwrap">
              <Icon name="search" size={17} />
              <input
                className="n-share-search"
                placeholder="筛选会话"
                value={q}
                onChange={(e) => setQ(e.target.value)}
                aria-label="筛选会话"
              />
            </div>
          )}
          <div className="n-share-list">
            {targetRow({ kind: "new" }, "新会话", `在 ${srvName} 新建一个会话，分享内容放进草稿`)}
            {list.map((s: any) =>
              targetRow(
                { kind: "session", id: s.id },
                sTitle(s),
                (s.id === sessionId ? "当前会话 · " : "") + (s.preview || s.summary || "已有会话"),
                fmtClock(s.last_active || s.last_activity_at || s.updated_at || s.started_at)
              )
            )}
            {sessions.length > 0 && list.length === 0 && (
              <div className="n-share-empty">没有匹配「{q.trim()}」的会话</div>
            )}
            {sessions.length === 0 && (
              <div className="n-share-empty">这台电脑上还没有会话，可以先放进新会话草稿。</div>
            )}
          </div>
        </>
      )}

      {step === "confirm" && target && (
        <div className="n-share-confirm">
          <div className="n-share-target-card">
            <div className="n-share-target-kv">
              <span>电脑</span>
              <b>{srvName}</b>
            </div>
            <div className="n-share-target-kv">
              <span>会话</span>
              <b>{targetTitle}{target.kind === "session" && target.id === sessionId ? "（当前）" : ""}</b>
            </div>
            <div className="n-share-target-kv">
              <span>草稿</span>
              <b>{hasDraft ? "已有草稿 · 分享内容追加到末尾" : "分享内容写进草稿，检查后再发送"}</b>
            </div>
          </div>
          <div className="n-share-note">
            <Icon name="lock" size={14} />
            <span>不会直接发出；打开对话后检查内容，再点发送。原草稿会保留。</span>
          </div>
          {err && <div className="n-approval-err" role="alert">{err}</div>}
          <div className="n-share-actions">
            <Btn variant="secondary" block disabled={busy} onClick={() => setStep("pick")}>
              换一个
            </Btn>
            <Btn variant="primary" block busy={busy} onClick={confirm}>
              {busy ? "正在打开…" : "放进草稿"}
            </Btn>
          </div>
        </div>
      )}
    </Sheet>
  );
}
