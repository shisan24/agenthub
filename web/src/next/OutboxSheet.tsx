import { useEffect, useMemo, useState } from "react";
import {
  useStore,
  listOutboxItems,
  recheckOutboxItem,
  resendOutboxItem,
  discardOutboxItem,
  markOutboxConfirmed,
  type OutboxView,
} from "../store";
import { Icon, Btn, Sheet, fmtClock } from "./ui";

type PanelKind = "discard" | "resend" | "manual";
type Panel = { id: string; kind: PanelKind } | null;
type Note = { id: string; tone: "info" | "error"; text: string } | null;
type Busy = { id: string; kind: "open" | "recheck" | "resend" | "discard" | "manual" } | null;

function missingAttachment(it: OutboxView): string {
  const atts = Array.isArray(it.attachments) ? it.attachments : [];
  const bad = atts.find((a) => !a || (!String(a.ref || "").trim() && !String(a.path || "").trim()));
  return bad ? bad.name || "未命名" : "";
}

/** 重发前的前置原因：返回非空字符串表示应阻止重发并把原因告诉用户。 */
function resendBlockReason(
  it: OutboxView,
  conn: { status: string; busy: boolean; streaming: boolean }
): string {
  if (!it.canAct) return it.blockedReason;
  if (it.inFlight) return "这条消息正在发送中，请等回执后再处理。";
  if (conn.status === "offline") return "当前离线，不能重发；请联网后再试（仍可复制原文或丢弃本机记录）。";
  if (conn.status === "unauthorized") return "登录已过期，不能重发；请重新登录后再试（仍可复制原文或丢弃本机记录）。";
  if (conn.status !== "online") return "尚未连上电脑，不能重发；请等连接恢复后再试（仍可复制原文或丢弃本机记录）。";
  if (conn.busy || conn.streaming) return "当前正在生成或发送，请稍后再重试重发（仍可复制原文或丢弃本机记录）。";
  if (!it.sid) return "没有绑定会话，不能改投到当前会话；请复制原文或丢弃（也可到原会话手动重新发送）。";
  if (missingAttachment(it)) {
    return `附件「${missingAttachment(it)}」的引用已缺失，无法原样重发；请到原会话重新选择附件后再发送。`;
  }
  return "";
}

/** 复制原文 + 附件名，尽量保留可恢复的语义。 */
async function copyOutboxText(it: OutboxView) {
  const parts: string[] = [];
  if (it.text) parts.push(it.text);
  for (const a of it.attachments || []) {
    if (a && a.name) parts.push(`📎 ${a.name}`);
  }
  const payload = parts.join("\n");
  if (!payload) throw new Error("没有可复制的原文");
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      await navigator.clipboard.writeText(payload);
      return;
    }
    throw new Error("clipboard unavailable");
  } catch {
    const ta = document.createElement("textarea");
    ta.value = payload;
    ta.setAttribute("readonly", "true");
    ta.style.position = "fixed";
    ta.style.top = "-1000px";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    try {
      ta.select();
      const ok = document.execCommand("copy");
      if (!ok) throw new Error("copy failed");
    } finally {
      ta.remove();
    }
  }
}

export function OutboxSheet({
  open,
  onClose,
  onGoChat,
}: {
  open: boolean;
  onClose: () => void;
  onGoChat: () => void;
}) {
  const outboxRev = useStore((s) => s.outboxRev);
  const status = useStore((s) => s.status);
  const storeBusy = useStore((s) => s.busy);
  const streaming = useStore((s) => s.streaming);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const sessions = useStore((s) => s.sessions);
  const sessionId = useStore((s) => s.sessionId);
  const [panel, setPanel] = useState<Panel>(null);
  const [note, setNote] = useState<Note>(null);
  const [busy, setBusy] = useState<Busy>(null);

  const all = useMemo(
    () => listOutboxItems(),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [open, outboxRev, status, servers, currentId, sessions, sessionId]
  );
  const unknown = useMemo(() => all.filter((x) => x.status === "unknown"), [all]);
  const otherPending = useMemo(
    () => all.filter((x) => x.status === "pending" || x.status === "sending").length,
    [all]
  );

  useEffect(() => {
    if (!open) {
      setPanel(null);
      setNote(null);
      setBusy(null);
    }
  }, [open]);

  const isBusyId = (id: string) => !!busy && busy.id === id;

  const copyText = async (it: OutboxView) => {
    try {
      await copyOutboxText(it);
      useStore.getState().toastMsg("已复制原文，可粘贴到输入框或备忘录保存");
    } catch (e: any) {
      setNote({ id: it.id, tone: "error", text: String(e?.message || "复制失败") + "；请长按原文手动复制。" });
    }
  };

  const openOriginal = async (it: OutboxView) => {
    if (busy) return;
    if (!it.canAct) {
      setNote({ id: it.id, tone: "error", text: it.blockedReason });
      return;
    }
    if (!it.sid) {
      setNote({ id: it.id, tone: "error", text: "这条消息还没绑定会话，没有可打开的原会话。" });
      return;
    }
    setBusy({ id: it.id, kind: "open" });
    setNote(null);
    try {
      const ok = await useStore.getState().openSession(it.sid);
      if (ok) {
        onClose();
        onGoChat();
        useStore.getState().toastMsg("已打开原会话，请核对其中是否有这条消息");
      } else {
        setNote({
          id: it.id,
          tone: "error",
          text: (useStore.getState().error || "打开原会话失败") + "；请检查连接后重试。",
        });
      }
    } catch (e: any) {
      setNote({ id: it.id, tone: "error", text: String(e?.message || "打开原会话失败") });
    } finally {
      setBusy(null);
    }
  };

  const doRecheck = async (it: OutboxView) => {
    if (busy) return;
    setPanel(null);
    setNote(null);
    setBusy({ id: it.id, kind: "recheck" });
    try {
      const r = await recheckOutboxItem(it.scope, it.id);
      if (r.ok && r.confirmed) {
        setNote(null);
        useStore.getState().toastMsg(r.detail || "原会话已确认收到，已从本机发件箱移除");
      } else if (r.ok) {
        setNote({
          id: it.id,
          tone: "info",
          text: (r.detail || "已刷新原会话。") + " 可打开原会话人工核对；确认已收到后点下方「标记已收到」只移除本机记录。",
        });
      } else {
        setNote({ id: it.id, tone: "error", text: r.error || "核对失败，请稍后重试" });
      }
    } finally {
      setBusy(null);
    }
  };

  const doDiscard = async (it: OutboxView) => {
    if (busy) return;
    setBusy({ id: it.id, kind: "discard" });
    setNote(null);
    try {
      const r = discardOutboxItem(it.scope, it.id);
      setPanel(null);
      if (r.ok) {
        useStore.getState().toastMsg("已丢弃本机记录（无法撤回电脑上可能已收到的消息）");
      } else {
        const text = r.error || "丢弃失败，请稍后重试";
        setNote({ id: it.id, tone: "error", text });
        useStore.getState().toastMsg(text);
      }
    } finally {
      setBusy(null);
    }
  };

  const doManual = (it: OutboxView) => {
    if (busy) return;
    const r = markOutboxConfirmed(it.scope, it.id);
    setPanel(null);
    if (r.ok) {
      setNote(null);
      useStore.getState().toastMsg("已移除本机核对记录；电脑上的消息不受影响");
    } else {
      const text = r.error || "移除失败，请稍后重试";
      setNote({ id: it.id, tone: "error", text });
      useStore.getState().toastMsg(text);
    }
  };

  const doResend = async (it: OutboxView) => {
    if (busy) return;
    setBusy({ id: it.id, kind: "resend" });
    setNote(null);
    try {
      const r = await resendOutboxItem(it.scope, it.id, { confirmed: true });
      setPanel(null);
      if (r.ok) {
        // 只有收到电脑提交回执且本机记录已移除时 store 才返回 ok:true
        useStore.getState().toastMsg("已重发并收到电脑的提交回执");
      } else {
        // 未收到提交回执时不得谎报成功：记录留在回执不明列表（或明确转为待发），用 toast + 面板说明原因
        const text = r.error || "重发失败，请稍后再核对";
        setNote({ id: it.id, tone: "error", text });
        useStore.getState().toastMsg(text);
      }
    } finally {
      setBusy(null);
    }
  };

  return (
    <Sheet open={open} onClose={onClose} title={`发件箱 · 回执不明${unknown.length ? ` · ${unknown.length}` : ""}`}>
      <div className="n-outbox">
        <div className="n-outbox-intro">
          <Icon name="alert" size={16} />
          <span>
            这些消息上次发出后没收到电脑的确认。它们不会自动重发；记录保存在本机，重启后仍可在这里核对。
          </span>
        </div>

        {unknown.length === 0 && (
          <div className="n-outbox-empty">
            <span className="n-outbox-empty-ic">
              <Icon name="inbox" size={26} />
            </span>
            <div className="n-outbox-empty-title">没有待核对的消息</div>
            <div className="n-outbox-empty-text">
              {otherPending > 0
                ? `另有 ${otherPending} 条待发送/发送中的消息，会按原有排队策略继续。`
                : "本机发件箱里没有回执不明的记录。"}
            </div>
          </div>
        )}

        {unknown.map((it) => {
          const busyItem = busy?.id === it.id;
          const kind = busyItem ? busy?.kind : "";
          const blockResend = resendBlockReason(it, { status, busy: storeBusy, streaming });
          const noteHere = note?.id === it.id ? note : null;
          const panelHere = panel?.id === it.id ? panel : null;
          return (
            <article className="n-outbox-item" key={it.scope + ":" + it.id}>
              <header className="n-outbox-head">
                <span className="n-outbox-status">{it.inFlight ? "发送中" : "回执不明"}</span>
                <span className="n-outbox-time">{it.at ? fmtClock(it.at) || new Date(it.at).toLocaleString() : "时间未知"}</span>
              </header>

              <div className="n-outbox-meta">
                <span className="n-outbox-meta-item">
                  <Icon name="computer" size={13} />
                  {it.serverName}
                </span>
                <span className="n-outbox-meta-item">Profile：{it.profile}</span>
                <span className="n-outbox-meta-item">
                  <Icon name="chat" size={13} />
                  {it.sessionTitle}
                </span>
              </div>

              <div className="n-outbox-text">{it.text || "（无文字，仅附件）"}</div>

              {it.attachments && it.attachments.length > 0 && (
                <div className="n-outbox-atts">
                  {it.attachments.map((a, i) => (
                    <span key={i} className={"n-outbox-att" + (a && (a.ref || a.path) ? "" : " missing")}>
                      <Icon name="clip" size={12} />
                      {a?.name || "未命名附件"}
                      {a && (a.ref || a.path) ? "" : "（引用缺失）"}
                    </span>
                  ))}
                </div>
              )}

              <div className="n-outbox-id">提交编号：{it.id}</div>

              {!it.canAct && (
                <div className="n-outbox-block">
                  <Icon name="alert" size={14} />
                  <span>{it.blockedReason}</span>
                </div>
              )}
              {it.canAct && blockResend && (
                <div className="n-outbox-block">
                  <Icon name="alert" size={14} />
                  <span>重发已阻止：{blockResend}</span>
                </div>
              )}

              {noteHere && (
                <div className={"n-outbox-note " + noteHere.tone} role={noteHere.tone === "error" ? "alert" : "status"}>
                  <span>{noteHere.text}</span>
                  {noteHere.tone === "info" && (
                    <button
                      type="button"
                      className="n-outbox-link"
                      onClick={() => setPanel({ id: it.id, kind: "manual" })}
                    >
                      标记已收到，移除本机记录
                    </button>
                  )}
                </div>
              )}

              <div className="n-outbox-actions">
                <button
                  type="button"
                  className="n-outbox-act"
                  onClick={() => void copyText(it)}
                  disabled={busyItem}
                >
                  <Icon name="copy" size={15} />
                  复制原文
                </button>
                {it.sid ? (
                  <button
                    type="button"
                    className="n-outbox-act"
                    onClick={() => void openOriginal(it)}
                    disabled={busyItem || !it.canAct}
                  >
                    <Icon name="chat" size={15} />
                    {kind === "open" ? "打开中…" : "打开原会话"}
                  </button>
                ) : null}
                <button
                  type="button"
                  className="n-outbox-act"
                  onClick={() => void doRecheck(it)}
                  disabled={busyItem || !it.canAct}
                >
                  <Icon name="refresh" size={15} />
                  {kind === "recheck" ? "核对中…" : "核对回执"}
                </button>
                <button
                  type="button"
                  className="n-outbox-act"
                  onClick={() => {
                    setNote(null);
                    setPanel({ id: it.id, kind: "resend" });
                  }}
                  disabled={busyItem || !!blockResend}
                >
                  <Icon name="send" size={15} />
                  重发…
                </button>
                <button
                  type="button"
                  className="n-outbox-act danger"
                  onClick={() => {
                    setNote(null);
                    setPanel({ id: it.id, kind: "discard" });
                  }}
                  disabled={busyItem || !it.canAct || it.inFlight}
                >
                  <Icon name="trash" size={15} />
                  丢弃…
                </button>
              </div>

              {panelHere?.kind === "resend" && (
                <div className="n-outbox-confirm" role="alertdialog" aria-label="确认重发">
                  <div className="n-outbox-confirm-title">确认重发到原会话？</div>
                  <div className="n-outbox-confirm-text">
                    将沿用原提交编号 <code>{it.id}</code> 重发到「{it.sessionTitle}」。如果电脑其实已收到，可能重复执行；
                    请先核对原会话。不会改投到其他会话。
                  </div>
                  <div className="n-outbox-confirm-actions">
                    <Btn variant="secondary" onClick={() => setPanel(null)} disabled={busyItem}>
                      取消
                    </Btn>
                    <Btn variant="danger" onClick={() => void doResend(it)} busy={kind === "resend"}>
                      确认重发
                    </Btn>
                  </div>
                </div>
              )}

              {panelHere?.kind === "discard" && (
                <div className="n-outbox-confirm" role="alertdialog" aria-label="确认丢弃">
                  <div className="n-outbox-confirm-title">丢弃这条本机记录？</div>
                  <div className="n-outbox-confirm-text">
                    只删除本机这条记录，无法撤回电脑上可能已收到的消息。若还没确认电脑是否收到，请先打开原会话核对；
                    不确定时也可以先「复制原文」。
                  </div>
                  <div className="n-outbox-confirm-actions">
                    <Btn variant="secondary" onClick={() => setPanel(null)} disabled={busyItem}>
                      取消
                    </Btn>
                    <Btn variant="danger" onClick={() => void doDiscard(it)} busy={kind === "discard"}>
                      确认丢弃
                    </Btn>
                  </div>
                </div>
              )}

              {panelHere?.kind === "manual" && (
                <div className="n-outbox-confirm" role="alertdialog" aria-label="确认已收到">
                  <div className="n-outbox-confirm-title">标记为已收到并移除本机记录？</div>
                  <div className="n-outbox-confirm-text">
                    只移除本机发件箱里的核对记录；电脑上的消息与执行结果不受影响。请确认已在原会话里看到这条消息。
                  </div>
                  <div className="n-outbox-confirm-actions">
                    <Btn variant="secondary" onClick={() => setPanel(null)} disabled={busyItem}>
                      取消
                    </Btn>
                    <Btn variant="primary" onClick={() => doManual(it)} busy={kind === "manual"}>
                      确认已收到
                    </Btn>
                  </div>
                </div>
              )}
            </article>
          );
        })}

        {unknown.length > 0 && (
          <div className="n-outbox-foot">
            <span>回执不明的消息不会自动重发；重发沿用原提交编号，丢弃只删本机记录。</span>
            {otherPending > 0 ? <span>另有 {otherPending} 条待发送/发送中消息在排队。</span> : null}
          </div>
        )}
      </div>
    </Sheet>
  );
}
