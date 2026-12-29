import { create } from "zustand";
import type { ChatMessage, HubPeerGroup, NotificationTargetPending, ServerEntry } from "./types";
import { HermesRpc, apiFetch, canonicalOrigin, getCurrentId, loadServers, normalizeBase, redirectLogin, revokeServer, saveServers, setApiProfile, setCurrentId, uid } from "./lib/api";
import {
  ackNotificationTarget,
  nativeBridge,
  readPendingNotificationTarget,
  resolveNotificationTarget,
} from "./lib/nativeBridge";
import { normalizeHubPeersResponse, type HubPeersResponse } from "./lib/hubPeers";

export type Screen = "chat" | "servers" | "settings" | "tasks" | "skills" | "files" | "git" | "terminal";

export type PendingInboxItem = {
  id: string;
  sessionId: string;
  sessionTitle?: string;
  method: "approval" | "clarify" | "other";
  kind?: string;
  summary?: string;
  createdAt?: number;
  raw?: any;
};

export type OutboxAttachment = { name: string; ref: string; path?: string; mime?: string };
export type OutboxItem = {
  id: string; sid: string; text: string; at: number; attachments?: OutboxAttachment[];
  /** pending=待发送；sending=已发出但还没收到服务端确认（进程中断后视为 unknown）；unknown=回执不明，需人工核对，绝不自动重放 */
  status?: "pending" | "sending" | "unknown";
};
/** 发件箱只读视图：带所属电脑/身份/会话标题与当前作用域可操作标记。 */
export type OutboxView = OutboxItem & {
  scope: string;
  serverId: string;
  profile: string;
  serverName: string;
  serverUrl: string;
  serverFound: boolean;
  /** 会话标题；没有 SID 时为「新会话·未确认」 */
  sessionTitle: string;
  /** 是否属于当前连接的作用域（serverId + profile） */
  active: boolean;
  /** 当前页面能否安全操作：作用域匹配且原电脑与页面同源 */
  canAct: boolean;
  inFlight: boolean;
  /** 无法操作时给用户的原因/先切回原电脑的提示 */
  blockedReason: string;
};
export type OutboxActionResult = {
  ok: boolean;
  error?: string;
  /** 是否已收到电脑的提交回执（仅重发结果使用；未收到回执不得当成已发送） */
  delivered?: boolean;
  /** 未收到回执但已落入发件箱 pending 可重试（重发结果使用） */
  pendingRetry?: boolean;
};
export type SendOutcome = {
  /** 与旧 send() 布尔返回值兼容：已提交成功/斜杠已处理/或已落盘待发 */
  ok: boolean;
  /** 真正收到服务端 prompt.submit 成功回执（或斜杠命令已在本机处理） */
  delivered: boolean;
  /** 原文/附件仍在发件箱（未收到回执时已落盘待发；已收到回执但本机未能清除时保留待核对） */
  keptInOutbox: boolean;
  /** 落盘时保留为 unknown（原记录本来就是回执不明，失败后仍待核对） */
  keptUnknown?: boolean;
  /** 失败后本机发件箱中对应记录的 id（换键成功时为新 id，便于调用方核对） */
  outboxId?: string;
  /** 失败后本机发件箱中对应记录的状态（pending/unknown/sending） */
  outboxStatus?: OutboxItem["status"];
  error?: string;
};
export type OutboxRecheckResult = { ok: boolean; confirmed?: boolean; removed?: boolean; detail?: string; error?: string }; 

interface State {
  servers: ServerEntry[];
  currentId: string;
  screen: Screen;
  drawer: boolean;
  status: "idle" | "connecting" | "online" | "offline" | "unauthorized";
  sessions: any[];
  sessionsError: string;
  sessionsLoaded: boolean;
  sessionId: string;
  title: string;
  messages: ChatMessage[];
  streaming: boolean;
  busy: boolean;
  loadingSession: boolean;
  cached: boolean;
  error: string;
  toast: string;
  approvals: any[];
  pendingInbox: PendingInboxItem[];
  inboxLoading: boolean;
  inboxError: string;
  inboxLastAt: number;
  attachments: { name: string; ref: string; path?: string; mime?: string }[];
  uploading: boolean;
  draftIncoming: string;
  /** Android 分享 V2：带 shareId 的待分享内容（App 热注入/冷启动拉取共用） */
  pendingShare: { shareId: string; text: string; at: number } | null;
  prefill: string;
  queued: { id: string; text: string; sid?: string; attachments?: { name: string; ref: string; path?: string; mime?: string }[] }[];
  /** 发件箱（localStorage）版本号：任何新增/删除/状态迁移后递增，供界面刷新只读视图 */
  outboxRev: number;
  usage: any | null;
  todos: any[];
  slash: { name: string; desc: string }[];
  modelOptions: any | null;
  cronJobs: any[];
  cronLoaded: boolean;
  cronLoading: boolean;
  cronError: string | null;
  canonicalClarifyBatch: boolean;
  /** 通知目标待办：冷/热入口统一消费失败或旧壳裸 SID 时保留，供用户手动重试 */
  notificationTargetPending: NotificationTargetPending | null;
  /** Hub 其他电脑只读聚合（新字段 peerId/effectiveProfile/sourceLabel/status/errorCode/retryable） */
  peerGroups: HubPeerGroup[];
  peerState: "idle" | "loading" | "ok" | "unsupported" | "unauthorized" | "error";
  peerError: string;
  peerErrorCode: string;
  peerRetryable: boolean;
  peerCandidates: { peerId: string; name?: string }[];
  peerLoadedAt: number;

  boot: () => void;
  consumeNotificationTarget: () => Promise<boolean>;
  noteLegacyPendingSession: (sid: string) => void;
  openLegacyPendingSession: () => Promise<boolean>;
  loadPeerGroups: (q?: string, limit?: number) => Promise<HubPeersResponse>;
  selectServer: (id: string, prevScope?: string) => Promise<void>;
  upsertServer: (s: ServerEntry) => void;
  removeServer: (id: string) => void;
  setScreen: (s: Screen) => void;
  setDrawer: (v: boolean) => void;
  loadSessions: () => Promise<"ok" | "failed" | "ignored">;
  openSession: (id: string) => Promise<boolean>;
  openSessionForShare: (id: string) => Promise<{ ok: boolean; seq: number }>;
  newChat: () => void;
  branchSession: () => Promise<void>;
  rewindLastTurn: () => Promise<void>;
  send: (
    text: string,
    opts?: {
      noUserEcho?: boolean;
      submissionId?: string;
      attachments?: { name: string; ref: string; path?: string; mime?: string }[];
    }
  ) => Promise<boolean>;
  /** 与 send 同一实现，但返回详细结果：区分「收到提交回执」与「失败但已落盘待发」 */
  sendWithResult: (
    text: string,
    opts?: {
      noUserEcho?: boolean;
      submissionId?: string;
      attachments?: { name: string; ref: string; path?: string; mime?: string }[];
    }
  ) => Promise<SendOutcome>;
  retrySend: (id: string) => Promise<void>;
  enqueueMessage: (text: string) => boolean;
  removeQueued: (id: string) => void;
  stop: () => Promise<void>;
  respondApproval: (requestId: string, choice: string) => Promise<void>;
  respondClarify: (srqId: string, answers: Record<string, string | string[] | null>) => Promise<void>;
  renameSession: (id: string, title: string) => Promise<void>;
  deleteSession: (id: string) => Promise<void>;
  attachFile: (file: File) => Promise<void>;
  removeAttachment: (index: number) => void;
  setTitle: (t: string) => void;
  toastMsg: (t: string) => void;
  setDraftIncoming: (t: string) => void;
  setPendingShare: (p: { shareId: string; text: string } | null) => void;
  setPrefill: (t: string) => void;
  transcribeAudio: (dataUrl: string, mime: string) => Promise<{ ok: boolean; transcript?: string; error?: string }>;
  setError: (e: string) => void;
  loadSlashCatalog: () => Promise<void>;
  refreshInbox: () => Promise<void>;
  loadModelOptions: () => Promise<void>;
  loadCronJobs: () => Promise<void>;
  pinSession: (id: string, pinned: boolean) => Promise<void>;
  exportSession: (id?: string) => Promise<{ md: string; title: string } | null>;
  compressSession: (focus?: string) => Promise<void>;
  setSessionModel: (model: string, provider?: string) => Promise<void>;
  setReasoning: (effort: string) => Promise<void>;
  runSlash: (text: string) => Promise<boolean>;
}

let rpc: HermesRpc | null = null;
let offEvent: (() => void) | null = null;
let offStatus: (() => void) | null = null;
let offRequest: (() => void) | null = null;
let offCaps: (() => void) | null = null;

let sessionsRefreshTimer = 0;
let inboxInFlight = false; // 收件箱刷新防重
let inboxSeq = 0; // 切电脑/退出登录代际：丢弃过期的收件箱响应
let openSeq = 0; // 切会话/切服务器代际：丢弃过期响应
let loadSeq = 0; // 会话列表拉取代际
let uploadSeq = 0; // 附件上传代际：切会话/切电脑/新建后让旧上传结果作废
let implicitSid = ""; // 由新对话 send/attachFile/斜杠命令隐式创建会话的 id，仅用于草稿迁移判定
const pendingOldScopes = new Map<string, string>(); // upsert 当前电脑换 profile 时记下旧 scope，供下一次 selectServer 使用
function markImplicitSid(sid: string) {
  implicitSid = sid || "";
}
export function consumeImplicitSid(sid: string): boolean {
  if (!sid || implicitSid !== sid) return false;
  implicitSid = "";
  return true;
}
export function getOpenSeq(): number {
  return openSeq;
}
let curRevision: number | null = null;
let curGeneration: number | null = null;
let stopFallbackTimer: any = null;
let stopEpoch = 0; // 停止代次：send 开始新轮次时递增，旧 stop() 的异步等待与 6s 兜底定时器一律作废
const outboxInFlight = new Set<string>(); // 本页正在发送的 submission_id：flush 时不能把 sending 误判为回执不明
let targetConsumeInFlight = false; // 通知目标单消费器防重入
let peerSeq = 0; // Hub 其他电脑列表请求代际：切机/退出登录后丢弃旧响应
const notifiedUnknownOutbox = new Set<string>(); // 已提示过回执不明的 id，避免重复弹同一条提示
let deltaBuf = "";
let deltaTimer = 0;

// ---------- 一致性状态：代次门禁 / settled tombstone / turn 去重 / 缺口重同步 ----------
let curTodoRev: number | null = null; // 当前会话 todo 事件 revision 高水位（防旧事件覆盖快照）
let seenTurns: string[] = []; // 已见 turn_id（含已完成）：同 turn 重放的 message.start 不再开新气泡
let seenInterimSegments: string[] = [];
const SETTLED_TOMBSTONE_TTL_MS = 5 * 60 * 1000;
const settledTombstones = new Map<string, number>(); // 已 settled 的 prompt_id -> 结算时刻：防迟到重放复活卡片
let resyncInFlight = false; // delta 缺口重同步去重（避免死循环）
let lastResyncAt = 0;

function approvalKey(a: any): string {
  return String(a?.srq_id || a?.prompt_id || a?.request_id || a?.id || "");
}
function markTurnSeen(tid: string) {
  if (!tid) return;
  if (!seenTurns.includes(tid)) seenTurns.push(tid);
  if (seenTurns.length > 80) seenTurns = seenTurns.slice(-80);
}
function hasTurnBeenSeen(tid: string): boolean {
  return !!tid && seenTurns.includes(tid);
}
/** message.interim 按 turn_id + segment 去重：已封口的 segment 重放不算新气泡。返回 true 表示首次见到。 */
function markInterimSeen(tid: any, segment: any): boolean {
  if (tid == null || segment == null) return true;
  const key = String(tid) + ":" + String(segment);
  if (seenInterimSegments.includes(key)) return false;
  seenInterimSegments.push(key);
  if (seenInterimSegments.length > 80) seenInterimSegments = seenInterimSegments.slice(-80);
  return true;
}
function tombstoneSettle(id: string) {
  const key = String(id || "");
  if (!key) return;
  const now = Date.now();
  settledTombstones.set(key, now);
  settledTombstones.forEach((t, k) => {
    if (now - t > SETTLED_TOMBSTONE_TTL_MS) settledTombstones.delete(k);
  });
}
function isTombstoned(id: string): boolean {
  const key = String(id || "");
  if (!key) return false;
  const t = settledTombstones.get(key);
  if (t == null) return false;
  if (Date.now() - t > SETTLED_TOMBSTONE_TTL_MS) {
    settledTombstones.delete(key);
    return false;
  }
  return true;
}
function clearTombstones() {
  settledTombstones.clear();
}
function resetEventTracking() {
  seenTurns = [];
  seenInterimSegments = [];
  curTodoRev = null;
  resyncInFlight = false;
  lastResyncAt = 0;
}
/** 事件/响应携带的 execution_generation（payload 优先，其次事件信封）。 */
function eventGenOf(payload: any, env?: any): number | null {
  const cands = [payload?.execution_generation, env?.execution_generation];
  for (const v of cands) {
    if (v == null) continue;
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return null;
}
/** 记录执行代次高水位（只升不降）。 */
function noteGeneration(v: any) {
  if (v == null) return;
  const n = Number(v);
  if (!Number.isFinite(n)) return;
  if (curGeneration == null || n > curGeneration) curGeneration = n;
}
function isApprovalEventType(type: string): boolean {
  return (
    type === "approval.pending" ||
    type === "approval.request" ||
    type === "approval.requested" ||
    type === "clarify.request" ||
    type === "approval.settled" ||
    type === "clarify.settled" ||
    type === "approval.resolved" ||
    type === "approval.timeout" ||
    type === "approval.cancelled" ||
    type === "request.cancel"
  );
}

function clearStopFallback() {
  if (stopFallbackTimer) {
    clearTimeout(stopFallbackTimer);
    stopFallbackTimer = null;
  }
}

// 旧版面草稿 key（hermes.draft.*）与新版 hermes.ndraft.* 双写兼容：
// - legacy 模式启动时把新版草稿镜像到旧 key（旧 key 缺失才补），旧界面能看到切走前的新版草稿；
// - 新界面首次升级启动时做一次性迁移：旧 key 非空且与新版不同 → 用旧 key 覆盖新版再删旧，绝不静默丢弃；
//   之后 hermes.ndraftMigrated.v1 标记存在：绝不再用旧 key 覆盖新版（旧 key 可能是升级前的过期值），
//   双写同步时只清掉与新版相同的重复旧 key；不一致时保留旧 key 不做覆盖。
function migrateLegacyDrafts() {
  try {
    if (localStorage.getItem("hermes.ui") === "legacy") {
      try {
        const ndKeys: string[] = [];
        for (let i = 0; i < localStorage.length; i++) {
          const k = localStorage.key(i);
          if (k && k.startsWith("hermes.ndraft.")) ndKeys.push(k);
        }
        for (const nk of ndKeys) {
          const oldKey = "hermes.draft." + nk.slice("hermes.ndraft.".length);
          try {
            const nv = localStorage.getItem(nk) || "";
            if (!nv) continue;
            // 以新版唯一写入的 ndraft 为准：进入 legacy 时若旧 key 缺失或过期不同，镜像覆盖
            if (localStorage.getItem(oldKey) !== nv) localStorage.setItem(oldKey, nv);
          } catch {}
        }
      } catch {}
      return;
    }
    const migrated = localStorage.getItem("hermes.ndraftMigrated.v1") === "1";
    const legacyKeys: string[] = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k && k.startsWith("hermes.draft.")) legacyKeys.push(k);
    }
    for (const oldKey of legacyKeys) {
      const newKey = "hermes.ndraft." + oldKey.slice("hermes.draft.".length);
      try {
        const oldVal = localStorage.getItem(oldKey);
        const newVal = localStorage.getItem(newKey);
        if (!migrated) {
          // 首次升级迁移：旧界面写入走双写前的数据只在旧 key，旧值优先搬到新 key 后删旧
          if (oldVal && oldVal.trim() && oldVal !== newVal) localStorage.setItem(newKey, oldVal);
          localStorage.removeItem(oldKey);
        } else if (oldVal === newVal) {
          // 已迁移过：双写两边一致时只清重复旧 key；不一致时保留旧 key，不用过期旧值盖新值
          localStorage.removeItem(oldKey);
        }
      } catch {}
    }
    if (!migrated) localStorage.setItem("hermes.ndraftMigrated.v1", "1");
  } catch {}
}
migrateLegacyDrafts();

// 旧缓存/发件箱 key 只带 serverId，0.17.0 起改为 `<id>:<profile>` 作用域：
// 启动时给每台电脑安全搬一次（新 key 已存在则不覆盖），避免升级后离线缓存/待发消息失效
function migrateScopedStorage(servers: ServerEntry[]) {
  try {
    if (!servers.length) return;
    if (localStorage.getItem("hermes.scopeMigrated.v1") === "1") return;
    const keys: string[] = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k) keys.push(k);
    }
    const move = (oldKey: string, newKey: string) => {
      if (!oldKey || !newKey || oldKey === newKey) return;
      try {
        const oldVal = localStorage.getItem(oldKey);
        if (oldVal == null) return;
        const newVal = localStorage.getItem(newKey);
        if (newVal == null) {
          localStorage.setItem(newKey, oldVal);
        } else {
          // 新 key 已有数据：保留新数据，只清旧 key，避免覆盖新版本写下的内容
        }
        localStorage.removeItem(oldKey);
      } catch {}
    };
    for (const srv of servers) {
      const id = srv?.id || "";
      if (!id) continue;
      const scope = scopeOf(srv);
      move(`hermes.cache.sessions.v1.${id}`, `hermes.cache.sessions.v1.${scope}`);
      move(`hermes.outbox.v1.${id}`, `hermes.outbox.v1.${scope}`);
      const oldMsgPrefix = `hermes.cache.msgs.v1.${id}.`;
      const newMsgPrefix = `hermes.cache.msgs.v1.${scope}.`;
      for (const k of keys) {
        if (!k.startsWith(oldMsgPrefix)) continue;
        const sid = k.slice(oldMsgPrefix.length);
        if (!sid) continue;
        move(k, newMsgPrefix + sid);
      }
    }
    localStorage.setItem("hermes.scopeMigrated.v1", "1");
  } catch {}
}

// sessions.changed 之类的广播会成串到达：合并成一次拉取
function scheduleSessionsRefresh() {
  clearTimeout(sessionsRefreshTimer);
  sessionsRefreshTimer = window.setTimeout(() => {
    useStore.getState().loadSessions();
  }, 800);
}

function currentServer(st: { servers: ServerEntry[]; currentId: string }): ServerEntry | undefined {
  return st.servers.find((s) => s.id === st.currentId) || st.servers[0];
}

function clip(v: any, n = 120) {
  return String(v).replace(/\s+/g, " ").trim().slice(0, n);
}

// REST 历史（回退用）
function parseMessages(j: any): ChatMessage[] {
  const raw = j?.messages || j?.items || (Array.isArray(j) ? j : []);
  const out: ChatMessage[] = [];
  for (const m of raw) {
    const role = m.role || m.kind || "";
    const text = m.content ?? m.text ?? "";
    if (!text || (role !== "user" && role !== "assistant")) continue;
    out.push({ id: uid(), role, text: String(text), at: Date.parse(m.created_at || "") || undefined });
  }
  return out;
}

// session.resume 快照（TranscriptMessage: role/text/content/timestamp/reasoning/row_id）
function parseSnapshotMessages(raw: any[]): ChatMessage[] {
  const out: ChatMessage[] = [];
  for (const m of raw || []) {
    const role = m?.role || "";
    if (role !== "user" && role !== "assistant") continue;
    let text = m.text;
    if (text == null && m.content != null) text = typeof m.content === "string" ? m.content : JSON.stringify(m.content);
    if (!text && !m.reasoning) continue;
    out.push({
      id: String(m.row_id ?? uid()),
      role,
      text: String(text ?? ""),
      reasoning: m.reasoning || undefined,
      at: m.timestamp ? Number(m.timestamp) * 1000 : undefined,
    });
  }
  return out;
}

function clearDelta() {
  if (deltaTimer) {
    clearTimeout(deltaTimer);
    deltaTimer = 0;
  }
  deltaBuf = "";
}

function flushDelta() {
  if (deltaTimer) {
    clearTimeout(deltaTimer);
    deltaTimer = 0;
  }
  if (!deltaBuf) return;
  const chunk = deltaBuf;
  deltaBuf = "";
  const st = useStore.getState();
  const list = [...st.messages];
  for (let i = list.length - 1; i >= 0; i--) {
    if (list[i].role === "assistant" && list[i].streaming) {
      list[i] = { ...list[i], text: list[i].text + chunk };
      break;
    }
  }
  useStore.setState({ messages: list });
}

// 流式文本按 50ms 合帧，避免每个 delta 都复制整份 messages
function queueDelta(text: string) {
  deltaBuf += text;
  if (deltaTimer) return;
  deltaTimer = window.setTimeout(() => {
    deltaTimer = 0;
    flushDelta();
  }, 50);
}

// Android 原生桥：切后台收到回复/审批时弹本地通知（非 App 环境静默跳过）
function nativeNotify(title: string, body: string, sid?: string) {
  try {
    const n = (window as any).HermesNative;
    if (n && sid && typeof n.notifyDeep === "function") n.notifyDeep(title, body, sid);
    else if (n && typeof n.notify === "function") n.notify(title, body);
  } catch {}
  // PWA（浏览器）：有权限就发一条系统通知；点通知回对应会话
  try {
    if (typeof Notification !== "undefined" && Notification.permission === "granted") {
      const n = new Notification(title, { body, tag: sid ? "hermes-" + sid : undefined });
      n.onclick = () => {
        try { window.focus(); } catch {}
        if (sid) void useStore.getState().openSession(sid);
        try { n.close(); } catch {}
      };
      setTimeout(() => { try { n.close(); } catch {} }, 6000);
    }
  } catch {}
}

let queueFlushTimer = 0;
const approvalInFlight = new Set<string>();

// 断线/未连上时不能假装提交成功：发之前先校验在线与 rpc
function ensureOnline(what: string): HermesRpc {
  const cur = useStore.getState();
  if (!rpc || cur.status !== "online") {
    throw new Error(cur.status === "offline" ? `已离线，${what}未发送` : `未连接，${what}未发送`);
  }
  return rpc;
}
function maybeFlushQueued() {
  clearTimeout(queueFlushTimer);
  queueFlushTimer = window.setTimeout(() => {
    const st = useStore.getState();
    if (st.streaming || st.busy || st.status !== "online") return;
    const sid = st.sessionId || "";
    // 队列按会话隔离：只发当前会话的排队消息，其它会话的保留在队里
    const idx = st.queued.findIndex((q) => (q.sid || "") === sid);
    if (idx < 0) return;
    const next = st.queued[idx];
    // 先出队避免重入重复发送；发送失败/未真正发出时再无损放回队首并提示
    useStore.setState({ queued: st.queued.filter((_, i) => i !== idx) });
    const restore = (msg: string) => {
      const cur = useStore.getState();
      if (!cur.queued.some((q) => q.id === next.id)) {
        useStore.setState({ queued: [next, ...cur.queued] });
      }
      cur.toastMsg(msg);
    };
    void Promise.resolve()
      .then(() =>
        // 排队项 id 即该意图的稳定 submission_id：重发/失败重试复用它（幂等）
        useStore.getState().send(next.text, { submissionId: next.id, attachments: next.attachments || [] })
      )
      .then((ok) => {
        // 只有真正发出或已落入发件箱（send 返回 true）才允许移除；
        // 斜杠命令失败、忙碌/未连接直接 return 等未发送情况必须保住队列项
        if (!ok) restore("排队消息未发送成功，已放回队列");
      })
      .catch((e: any) => {
        restore(`排队消息发送失败，已放回队列${e?.message ? "：" + e.message : ""}`);
      });
  }, 250);
}


// ---------- 离线缓存 / 发件箱 / 通知偏好 ----------
type MsgCache = { title?: string; at?: number; messages: ChatMessage[] };

function lsGet<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key);
    return raw ? (JSON.parse(raw) as T) : fallback;
  } catch {
    return fallback;
  }
}

function pruneMsgCachesForStore(protectKey: string): boolean {
  try {
    const list: [string, number][] = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (!k || k === protectKey || !k.startsWith("hermes.cache.msgs.v1.")) continue;
      let at = 0;
      try {
        const v = JSON.parse(localStorage.getItem(k) || "null");
        at = Number(v && v.at) || 0;
      } catch {}
      list.push([k, at]);
    }
    if (!list.length) return false;
    list.sort((a, b) => a[1] - b[1]);
    for (const [k] of list.slice(0, 12)) {
      try {
        localStorage.removeItem(k);
      } catch {}
    }
    return true;
  } catch {
    return false;
  }
}

function lsSet(key: string, val: any): boolean {
  const raw = JSON.stringify(val);
  try {
    localStorage.setItem(key, raw);
    return true;
  } catch {}
  // 配额满：先丢最旧的离线消息缓存再重试，保住发件箱/会话缓存写入
  for (let i = 0; i < 2; i++) {
    if (!pruneMsgCachesForStore(key)) break;
    try {
      localStorage.setItem(key, raw);
      return true;
    } catch {}
  }
  return false;
}

// 缓存/发件箱 key 用 id + profile 双键：同 id 换 profile 不串数据
function scopeOf(srv?: { id: string; profile?: string } | null): string {
  if (!srv) return "default";
  return (srv.id || "default") + ":" + (String(srv.profile || "default").trim() || "default");
}
function cacheScope(scope?: string): string {
  if (scope) return scope;
  const st = useStore.getState();
  return scopeOf(currentServer(st));
}
function sessionsCacheKey(scope?: string): string {
  return "hermes.cache.sessions.v1." + cacheScope(scope);
}
function msgsCacheKey(sid: string, scope?: string): string {
  return "hermes.cache.msgs.v1." + cacheScope(scope) + "." + sid;
}
function outboxKey(scope?: string): string {
  return "hermes.outbox.v1." + cacheScope(scope);
}
function slimSession(s: any) {
  return {
    id: s.id,
    title: s.title,
    summary: s.summary,
    display_name: s.display_name,
    pinned: s.pinned,
    unread: s.unread,
    is_active: s.is_active,
    archived: s.archived,
    source: s.source,
    updated_at: s.updated_at,
    last_active: s.last_active,
    last_activity_at: s.last_activity_at,
    started_at: s.started_at,
    message_count: s.message_count,
    cwd: s.cwd,
    model: s.model,
  };
}
function readSessionsCache(scope?: string): any[] {
  const v = lsGet<any[]>(sessionsCacheKey(scope), []);
  return Array.isArray(v) ? v : [];
}
function writeSessionsCache(list: any[]) {
  lsSet(sessionsCacheKey(), list.slice(0, 80).map(slimSession));
}
function readMsgsCache(sid: string, scope?: string): MsgCache | null {
  if (!sid) return null;
  const v = lsGet<MsgCache | null>(msgsCacheKey(sid, scope), null);
  return v && Array.isArray(v.messages) ? v : null;
}
function writeMsgsCache(sid: string, title: string, msgs: ChatMessage[], scope?: string) {
  if (!sid) return;
  const cut = msgs.slice(-60).map((m: any) => ({
    id: m.id,
    role: m.role,
    text: String(m.text || "").slice(0, 8000),
    reasoning: m.reasoning ? String(m.reasoning).slice(0, 4000) : undefined,
    at: m.at,
    failed: m.failed || undefined,
    error: m.error || undefined,
    raw: (m as any).raw || undefined,
  }));
  lsSet(msgsCacheKey(sid, scope), { title, at: Date.now(), messages: cut });
}
function cacheCurrentMessages() {
  try {
    const st = useStore.getState();
    if (st.sessionId) writeMsgsCache(st.sessionId, st.title, st.messages);
  } catch {}
}
const OUTBOX_MAX = 200;

/** 发件箱内容发生变化（新增/删除/状态迁移/清理）：递增版本号，让待办与发件箱面板重新读取。 */
function touchOutbox() {
  try {
    useStore.setState({ outboxRev: (useStore.getState().outboxRev || 0) + 1 });
  } catch {}
}
// 多窗口同步：其它标签页改写发件箱时递增本页版本号，让待办入口/发件箱面板重读磁盘。
// 说明：outboxInFlight 仍是本页内存，跨标签并发重发无法完全判定，但 unknown 绝不自动重放，
// 重发/丢弃前都会重新读取 localStorage 的最新记录，并沿用同一 submission_id 由服务端幂等去重。
try {
  if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
    window.addEventListener("storage", (ev: StorageEvent) => {
      try {
        if (!ev.key || String(ev.key).startsWith("hermes.outbox.v1.")) touchOutbox();
      } catch {}
    });
  }
} catch {}
function readOutbox(scope?: string): OutboxItem[] {
  const v = lsGet<OutboxItem[]>(outboxKey(scope), []);
  return Array.isArray(v) ? v : [];
}

/**
 * 发件箱项：{id, sid, text, at, attachments?, status}。id 即 submission_id：
 * 发送前先落盘（status=sending），收到 prompt.submit 成功回执才删；失败改回 pending 复用同一 id。
 * 不按文本合并：同文两条是两条独立消息。
 * 200 项满额时拒绝新增并返回 ""（throwOnFail=true 时抛错），绝不 slice 挤掉旧项；
 * 更新已有 id 不增加条数，允许写入。写盘失败同样返回 "" / 抛错。
 * 调用方必须检查返回值/捕获异常，不能把未持久化当成功。
 */
export function pushOutbox(
  sid: string,
  text: string,
  scope?: string,
  meta?: { id?: string; attachments?: OutboxAttachment[]; status?: OutboxItem["status"]; throwOnFail?: boolean }
): string {
  const k = outboxKey(scope);
  const rawList = lsGet<OutboxItem[]>(k, []);
  const arr = Array.isArray(rawList) ? rawList : [];
  const atts = meta?.attachments && meta.attachments.length ? meta.attachments : undefined;
  const prev = meta?.id ? arr.find((x) => x.id === meta.id) : undefined;
  const id = String(meta?.id || prev?.id || uid());
  if (!text && !atts) return id;
  const item: OutboxItem = {
    ...(prev || {}),
    id,
    sid: sid || "",
    text: String(text ?? ""),
    at: prev?.at || Date.now(),
    status: meta?.status || "pending",
  };
  if (atts) item.attachments = atts;
  else if (prev?.attachments) item.attachments = prev.attachments;
  const rest = arr.filter((x) => x !== prev && x.id !== id);
  // 满 200 项：新增直接拒绝，不挤掉任何旧项（待核对原文优先保留）
  if (!prev && rest.length >= OUTBOX_MAX) {
    const msg = "发件箱已满（最多 200 条）：本机未能保存，请保留原文并先核对或清理旧条目";
    if (meta?.throwOnFail) throw new Error(msg);
    return "";
  }
  if (prev) {
    // 更新已有项：替换原位置，避免状态变化把它挪到队尾/打乱用户核对顺序
    const oldIdx = arr.findIndex((x) => x === prev || x.id === id);
    const pos = oldIdx > 0 ? arr.slice(0, oldIdx).filter((x) => x !== prev && x.id !== id).length : 0;
    rest.splice(Math.max(0, pos), 0, item);
  } else {
    rest.push(item);
  }
  const stored = lsSet(k, rest);
  if (!stored) {
    const msg = "待发箱写入失败（本机存储不可用）：本机未能保存，请保留原文，消息没有发出";
    if (meta?.throwOnFail) throw new Error(msg);
    return "";
  }
  touchOutbox();
  return id;
}
function dropOutbox(sid: string, text: string, scope?: string, id?: string): boolean {
  const key = String(id || "");
  const k = outboxKey(scope);
  const list = lsGet<OutboxItem[]>(k, []).filter((x) => {
    if (key) return x.id !== key; // 有 id 就只按 id 删，同文另一条不受影响
    return !(String(x.text ?? "") === String(text ?? "") && (x.sid || "") === (sid || ""));
  });
  const ok = lsSet(k, list);
  if (ok) touchOutbox();
  return ok;
}
/** 切机/换 Profile/删除电脑前：把当前排队项退回旧作用域发件箱。返回 false 表示有项未能保存。 */
function preserveQueuedToOutbox(
  queued: { id: string; text: string; sid?: string; attachments?: OutboxAttachment[] }[],
  fallbackSid: string,
  scope?: string
): boolean {
  let allSaved = true;
  for (const q of queued || []) {
    if (!q.text && !(q.attachments && q.attachments.length)) continue;
    const saved = pushOutbox(q.sid || fallbackSid || "", q.text, scope, { id: q.id, attachments: q.attachments });
    if (!saved) allSaved = false;
  }
  return allSaved;
}
// 新会话隐式创建成功：把空 sid 的排队消息改绑到新会话
function bindQueuedSid(sid: string) {
  if (!sid) return;
  const st = useStore.getState();
  if (!st.queued.some((q) => !q.sid)) return;
  useStore.setState({ queued: st.queued.map((q) => (q.sid ? q : { ...q, sid })) });
}
/**
 * 新会话创建成功：只把「本轮已证实关联」的 submission_id 从空 SID 改绑到新会话。
 * 同作用域其它空 SID 项（例如上个新会话被杀进程留下的 unknown）保持原样，留给用户核对，
 * 绝不因为又新建了一个会话就全部归到它名下。写入失败返回 false（不谎报成功）。
 */
export function migrateEmptyOutbox(sid: string, scope?: string, confirmedIds?: Iterable<string>): boolean {
  if (!sid) return false;
  const confirmed = new Set<string>();
  try {
    for (const v of confirmedIds || []) {
      const s = String(v || "");
      if (s) confirmed.add(s);
    }
  } catch {}
  if (!confirmed.size) return true; // 没有本轮证实关联的项：不读写磁盘
  const k = outboxKey(scope);
  const list = lsGet<OutboxItem[]>(k, []);
  if (!Array.isArray(list) || !list.length) return true;
  let changed = false;
  const seen = new Set<string>();
  const mapped: OutboxItem[] = [];
  for (const x of list) {
    const belongs = !x.sid && !!x.id && confirmed.has(String(x.id));
    const it = belongs ? { ...x, sid } : x;
    if (belongs) changed = true;
    if (it.id && seen.has(String(it.id))) continue; // 只按 id 去重，不再按文本合并（防误合并附件/同文消息）
    if (it.id) seen.add(String(it.id));
    mapped.push(it);
  }
  if (!changed) return true;
  const ok = lsSet(k, mapped);
  if (ok) touchOutbox();
  return ok;
}
/**
 * 从发件箱恢复当前作用域的排队消息：
 * - 队列项本身就是发件箱里的 pending 项（id 即 submission_id），只在内存里引用，不复制、不先删磁盘；
 * - 上次进程中断时仍在 sending 且不在本页 in-flight 的项 → unknown（回执不明，只供核对，绝不自动重放）；
 * - unknown 保持在发件箱中不进入排队；pending 逐条载入 queued，等 send 转 sending 并在回执后删除。
 */
export function restoreQueuedFromOutbox(scope?: string): void {
  try {
    const key = outboxKey(scope);
    const rawList = lsGet<OutboxItem[]>(key, []);
    if (!Array.isArray(rawList) || !rawList.length) return;
    let changed = false;
    let uncertain = 0;
    const freshUnknown: string[] = [];
    const checked = rawList.map((x) => {
      const id = String(x.id || "");
      if (x.status === "sending") {
        if (id && outboxInFlight.has(id)) return x; // 本页正在发送，不是回执不明
        uncertain++;
        changed = true;
        if (id && !notifiedUnknownOutbox.has(id)) freshUnknown.push(id);
        return { ...x, status: "unknown" as const };
      }
      if (x.status === "unknown") {
        uncertain++;
        if (id && !notifiedUnknownOutbox.has(id)) freshUnknown.push(id);
      }
      return x;
    });
    if (changed) {
      const ok = lsSet(key, checked);
      if (ok) touchOutbox();
    }
    if (freshUnknown.length) {
      for (const id of freshUnknown) notifiedUnknownOutbox.add(id);
      useStore.getState().toastMsg(`有 ${uncertain} 条消息上次没收到发送回执，请到「待办 → 发件箱」核对后再决定是否重发`);
    }
    const pending = checked.filter(
      (x) =>
        (x.status || "pending") === "pending" &&
        !outboxInFlight.has(String(x.id || "")) &&
        (!!String(x.text ?? "") || !!(x.attachments && x.attachments.length))
    );
    if (!pending.length) return;
    const pendingIds = new Set(pending.map((x) => String(x.id || "")).filter(Boolean));
    const cur = useStore.getState();
    const keptQueued = cur.queued.filter(
      (q) => !pendingIds.has(String(q.id || "")) && !outboxInFlight.has(String(q.id || ""))
    );
    const loaded = pending.map((it) => ({
      id: String(it.id || uid()),
      text: String(it.text ?? ""),
      sid: String(it.sid || ""),
      ...(it.attachments && it.attachments.length ? { attachments: it.attachments } : {}),
    }));
    const keptMsgs = cur.messages.filter(
      (m) => !(m.role === "user" && m.failed && pendingIds.has(String((m as any).submission_id || "")))
    );
    useStore.setState({ messages: keptMsgs, queued: [...keptQueued, ...loaded] });
  } catch {}
}
function flushOutbox() {
  try {
    // 先按磁盘恢复排队（生成中/离线也要能看到待发内容），再决定是否自动发送下一条
    restoreQueuedFromOutbox();
    const st = useStore.getState();
    if (st.status !== "online" || st.streaming || st.busy) return;
    maybeFlushQueued();
  } catch {}
}
function maybeFlushOutbox() {
  window.setTimeout(() => {
    flushOutbox();
  }, 900);
}

// ---------- 发件箱只读视图与人工核对/重发/丢弃动作（v0.30.1） ----------
// 发件箱是 localStorage 的用户未决内容：下面只做读写与人工动作，unknown 绝不自动重放。

/** 列出本机所有作用域的发件箱条目（含其他电脑/Profile），按发送时间从新到旧。只读，不写盘。 */
export function listOutboxItems(): OutboxView[] {
  const st = useStore.getState();
  const curScope = scopeOf(currentServer(st));
  let pageOrigin = "";
  try {
    if (typeof location !== "undefined") pageOrigin = canonicalOrigin(location.origin);
  } catch {}
  const keys: string[] = [];
  try {
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k && k.startsWith("hermes.outbox.v1.")) keys.push(k);
    }
  } catch {}
  const out: OutboxView[] = [];
  for (const k of keys) {
    const scope = k.slice("hermes.outbox.v1.".length);
    const list = lsGet<OutboxItem[]>(k, []);
    if (!Array.isArray(list) || !list.length) continue;
    const cut = scope.indexOf(":");
    const serverId = cut >= 0 ? scope.slice(0, cut) : scope;
    const profile = cut >= 0 ? scope.slice(cut + 1) || "default" : "default";
    const srv = st.servers.find((s) => s.id === serverId);
    const active = !!srv && scope === curScope;
    const sameOrigin = !!srv && (!pageOrigin || canonicalOrigin(srv.url) === pageOrigin);
    const canAct = active && sameOrigin;
    const srvName = srv?.name || `未知电脑（${serverId || "default"}）`;
    let blockedReason = "";
    if (!canAct) {
      if (!srv) {
        blockedReason = `无法关联到原服务器：本机电脑列表里找不到这台电脑。请先切回原电脑（原电脑 ID：${serverId || "未知"}，Profile：${profile}）后再核对。`;
      } else if (!active) {
        blockedReason = `这条记录属于「${srvName} · ${profile}」，请先切回原电脑后再核对、重发或丢弃。`;
      } else {
        blockedReason = `原电脑「${srvName}」(${srv.url}) 与当前页面不同源，请先切回原电脑或原地址后再核对。`;
      }
    }
    const sessionCache = active ? null : readSessionsCache(scope);
    for (const it of list) {
      if (!it || !it.id) continue;
      const id = String(it.id);
      const sid = String(it.sid || "");
      const meta = sid
        ? (active ? st.sessions : sessionCache || []).find((s: any) => s && s.id === sid)
        : null;
      const sessionTitle = !sid
        ? "新会话·未确认"
        : String(meta?.title || meta?.display_name || meta?.summary || `会话 ${sid.slice(0, 8)}…`);
      out.push({
        ...it,
        id,
        sid,
        text: String(it.text ?? ""),
        at: Number(it.at) || 0,
        status: it.status || "pending",
        scope,
        serverId,
        profile,
        serverName: srvName,
        serverUrl: srv?.url || "",
        serverFound: !!srv,
        sessionTitle,
        active,
        canAct,
        inFlight: outboxInFlight.has(id),
        blockedReason,
      });
    }
  }
  out.sort((a, b) => (b.at || 0) - (a.at || 0));
  return out;
}

function outboxItemOf(scope: string, id: string): OutboxItem | undefined {
  return readOutbox(scope).find((x) => x && String(x.id) === String(id));
}
/**
 * 把已存在的发件箱记录恢复为 unknown：只更新已有项，不新增、不占 200 配额。
 * 用于失败/回执后删除失败的路径，避免原 unknown 记录停在 sending 从待核对列表消失。
 * 返回记录当前是否确实处于 unknown。
 */
function restoreOutboxUnknown(scope: string, id: string): boolean {
  const cur = outboxItemOf(scope, id);
  if (!cur) return false;
  if ((cur.status || "pending") === "unknown") return true;
  const saved = pushOutbox(cur.sid || "", cur.text || "", scope, {
    id,
    ...(cur.attachments && cur.attachments.length ? { attachments: cur.attachments } : {}),
    status: "unknown",
  });
  if (!saved) return false;
  const after = outboxItemOf(scope, id);
  return !!after && (after.status || "pending") === "unknown";
}
function outboxScopeBlock(scope: string): string {
  const st = useStore.getState();
  const curScope = scopeOf(currentServer(st));
  if (scope === curScope) return "";
  const view = listOutboxItems().find((x) => x.scope === scope);
  return view?.blockedReason || "请先切回原电脑后再核对、重发或丢弃。";
}
export function isOutboxInFlight(id: string): boolean {
  return outboxInFlight.has(String(id || ""));
}

/** 丢弃：只删本机这一条记录，不撤回电脑上可能已收到的消息；失败不谎报成功。 */
export function discardOutboxItem(scope: string, id: string): OutboxActionResult {
  const st = useStore.getState();
  const curScope = scopeOf(currentServer(st));
  if (scope !== curScope) return { ok: false, error: outboxScopeBlock(scope) };
  const item = outboxItemOf(scope, id);
  if (!item) return { ok: true };
  if ((item.status || "pending") !== "unknown") {
    return { ok: false, error: "这条记录不是回执不明状态，请到会话的排队或重试入口处理" };
  }
  if (outboxInFlight.has(String(id))) return { ok: false, error: "这条消息正在发送中，请等回执后再处理" };
  const ok = dropOutbox("", "", scope, id);
  return ok ? { ok: true } : { ok: false, error: "本机未能保存，请保留原文后重试" };
}

/** 用户人工确认「原会话已收到」：仅移除本机核对记录，不影响电脑上的消息。 */
export function markOutboxConfirmed(scope: string, id: string): OutboxActionResult {
  const st = useStore.getState();
  const curScope = scopeOf(currentServer(st));
  if (scope !== curScope) return { ok: false, error: outboxScopeBlock(scope) };
  const item = outboxItemOf(scope, id);
  if (!item) return { ok: true };
  if ((item.status || "pending") !== "unknown") return { ok: false, error: "这条记录不是回执不明状态" };
  if (outboxInFlight.has(String(id))) return { ok: false, error: "这条消息正在发送中，请等回执后再处理" };
  const ok = dropOutbox("", "", scope, id);
  return ok ? { ok: true } : { ok: false, error: "本机未能保存，请保留原文后重试" };
}

/**
 * 核对回执：刷新原会话（session.resume）。只有服务器记录里明确带有同一 submission_id 才自动确认并移除；
 * 仅文本相似不算送达（禁止只按相同文本判断），无提交编号能力时只回报上下文，由用户打开原会话人工确认。
 */
export async function recheckOutboxItem(scope: string, id: string): Promise<OutboxRecheckResult> {
  const st = useStore.getState();
  const curScope = scopeOf(currentServer(st));
  if (scope !== curScope) return { ok: false, error: outboxScopeBlock(scope) };
  const item = outboxItemOf(scope, id);
  if (!item) return { ok: false, error: "本机已没有这条记录" };
  if ((item.status || "pending") !== "unknown") return { ok: false, error: "这条记录不是回执不明状态" };
  if (!item.sid) {
    return { ok: false, error: "这条消息还没绑定会话，无法打开原会话核对；可复制原文，或确认是否丢弃" };
  }
  if (st.status !== "online" || !rpc) {
    return { ok: false, error: st.status === "offline" ? "当前离线，无法刷新原会话；请联网后重试" : "尚未连上电脑，无法刷新原会话" };
  }
  const conn = rpc;
  try {
    const snap = await conn.call<any>("session.resume", { session_id: item.sid }, 20000);
    const st2 = useStore.getState();
    if (conn !== rpc || scopeOf(currentServer(st2)) !== scope) {
      return { ok: false, error: "核对期间已切换电脑或身份，请重新核对" };
    }
    if (!outboxItemOf(scope, id)) return { ok: true, confirmed: true, removed: true, detail: "这条记录已从本机移除" };
    const rows: any[] = Array.isArray(snap?.messages) ? snap.messages : [];
    const matchesId = rows.some((m: any) => {
      if (!m || (m.role || "") !== "user") return false;
      const vals = [m.submission_id, m.submissionId, m.client_id, m.clientId, m.metadata?.submission_id, m.meta?.submission_id];
      return vals.some((v) => v != null && String(v) === String(id));
    });
    if (matchesId) {
      const okDrop = dropOutbox("", "", scope, id);
      if (!okDrop) {
        return { ok: false, confirmed: true, error: "原会话已确认收到，但本机未能保存删除结果；请保留原文并稍后重试" };
      }
      return { ok: true, confirmed: true, removed: true, detail: "原会话已有这条提交，已从本机发件箱移除" };
    }
    if (snap?.messages_omitted === true) {
      return { ok: true, confirmed: false, detail: "原会话消息过多未全部载入，无法据此确认；请打开原会话人工核对。" };
    }
    const text = String(item.text || "").trim();
    const textHit =
      !!text &&
      rows.some((m: any) => m && (m.role || "") === "user" && String(m.text ?? m.content ?? "").includes(text.slice(0, 80)));
    return {
      ok: true,
      confirmed: false,
      detail: textHit
        ? "原会话里看到了相似内容，但服务器记录没有返回提交编号，不能据此认定已送达；请打开原会话人工确认。"
        : "已刷新原会话，服务器记录里没有带该提交编号的消息；旧网关可能不返回提交编号，请打开原会话人工确认。",
    };
  } catch (e: any) {
    const msg = String(e?.message || e || "网络错误");
    return { ok: false, error: "刷新原会话失败：" + msg + "；请检查连接或稍后重试" };
  }
}

/**
 * 重发未知项：必须由用户明确确认（confirmed=true），沿用原 submission_id 与原会话。
 * 在途、无会话绑定、附件引用缺失、离线/忙、作用域不符都会阻止；绝不改投到当前其他会话。
 */
export async function resendOutboxItem(
  scope: string,
  id: string,
  opts: { confirmed: boolean }
): Promise<OutboxActionResult> {
  if (!opts || opts.confirmed !== true) return { ok: false, error: "需要你明确确认后才会重发" };
  const st = useStore.getState();
  const curScope = scopeOf(currentServer(st));
  if (scope !== curScope) return { ok: false, error: outboxScopeBlock(scope) };
  const item = outboxItemOf(scope, id);
  if (!item) return { ok: false, error: "本机已没有这条记录" };
  if ((item.status || "pending") !== "unknown") return { ok: false, error: "这条记录不是回执不明状态" };
  if (outboxInFlight.has(String(id))) return { ok: false, error: "这条消息正在发送中，请等回执后再处理" };
  if (!item.sid) {
    return { ok: false, error: "这条消息没有绑定会话，不能改投到当前会话；请先核对原会话或丢弃" };
  }
  if (st.status !== "online") return { ok: false, error: "当前离线，无法重发；请联网后再试" };
  if (st.busy || st.streaming) return { ok: false, error: "当前正在生成或发送，请稍后再重试" };
  const atts = Array.isArray(item.attachments) ? item.attachments : [];
  const missing = atts.find((a) => !a || (!String(a.ref || "").trim() && !String(a.path || "").trim()));
  if (missing) {
    return { ok: false, error: `附件「${missing?.name || "未命名"}」的引用已缺失，无法原样重发；请到原会话重新选择附件后再发送` };
  }
  const targetSid = String(item.sid);
  if (useStore.getState().sessionId !== targetSid) {
    // 先打开原会话并确认确实落在它上面，避免 send 用错当前会话把消息改投到别处
    let opened = false;
    try {
      opened = await useStore.getState().openSession(targetSid);
    } catch {
      opened = false;
    }
    const after = useStore.getState();
    if (!opened || after.sessionId !== targetSid || scopeOf(currentServer(after)) !== scope) {
      return { ok: false, error: "无法打开原会话，未重发；不会改投到其他会话" };
    }
  }
  const again = outboxItemOf(scope, id);
  if (!again) return { ok: false, error: "这条记录已不在本机，可能已被处理" };
  if (outboxInFlight.has(String(id))) return { ok: false, error: "这条消息正在发送中，请等回执后再处理" };
  if (String(again.sid || "") !== targetSid) return { ok: false, error: "记录绑定的会话已变化，未重发" };
  const attsNow = Array.isArray(again.attachments) ? again.attachments : [];
  let res: SendOutcome;
  try {
    res = await useStore.getState().sendWithResult(again.text, { submissionId: String(id), attachments: attsNow });
  } catch (e: any) {
    const left = outboxItemOf(scope, id);
    return {
      ok: false,
      delivered: false,
      error:
        String(e?.message || "重发失败") +
        (left ? "；未收到电脑的提交回执，记录仍在发件箱等待核对或重试" : "；未收到电脑的提交回执，请打开原会话核对"),
    };
  }
  if (res.delivered) {
    const left = outboxItemOf(scope, id);
    if (!left) return { ok: true, delivered: true };
    // 已收到提交回执但本机删除失败：记录仍在，不能声称已清理；状态必须恢复为 unknown 才能在列表核对
    if ((left.status || "pending") === "unknown") {
      return {
        ok: false,
        delivered: true,
        error: "已收到电脑的提交回执，但本机未能清除待核对记录；记录已留在发件箱待核对，请稍后核对或标记已收到",
      };
    }
    return {
      ok: false,
      delivered: true,
      error: "已收到电脑的提交回执，但本机未能清除待核对记录，且记录状态未能恢复为待核对；请刷新后在发件箱核对或标记已收到",
    };
  }
  // 未收到提交回执：绝不返回 ok:true、绝不谎称已收到回执，也不删除 unknown 记录
  const left = outboxItemOf(scope, id);
  const baseErr = res.error || useStore.getState().error || "重发失败";
  const noReceipt = "未收到电脑的提交回执";
  const baseText = noReceipt + (baseErr.includes(noReceipt) ? "" : `（${baseErr}）`);
  const leftStatus = left ? left.status || "pending" : "";
  const newId = res.outboxId && String(res.outboxId) !== String(id) ? String(res.outboxId) : "";
  const swapped = newId ? outboxItemOf(scope, newId) : undefined;
  const swappedStatus = swapped ? swapped.status || "pending" : "";
  if (swappedStatus === "pending") {
    // 换键成功：旧 unknown 已删除（或残留），新 id 已作为 pending 保存并会自动重试，不能谎称“本机记录已不存在”
    return {
      ok: false,
      delivered: false,
      pendingRetry: true,
      error:
        baseText +
        "；已换成新的提交编号保存为待发送，稍后重试，不视为已送达" +
        (left ? "；原提交编号的记录仍在发件箱，请一并核对" : ""),
    };
  }
  if (leftStatus === "unknown" || (!left && swappedStatus === "unknown")) {
    return {
      ok: false,
      delivered: false,
      error: baseText + "；记录仍在发件箱，可稍后核对或重试",
    };
  }
  if (leftStatus === "pending") {
    return {
      ok: false,
      delivered: false,
      pendingRetry: true,
      error: baseText + "；记录已保存为待发送（不视为已送达），稍后会重试或到原会话核对",
    };
  }
  if (left || swapped) {
    // 记录仍在发件箱但状态既不是 unknown 也不是 pending（如遗留 sending）：不能声称会自动重试
    return {
      ok: false,
      delivered: false,
      error: baseText + "；本机记录仍在发件箱但尚未确认保存为待发送，请刷新后在发件箱核对",
    };
  }
  return {
    ok: false,
    delivered: false,
    error: baseText + "；本机记录已不存在，请打开原会话核对",
  };
}

// ---------- session.resume 快照：prompts + open_requests → approvals、todo_state、streaming ----------

/**
 * 快照里的未答请求 → approvals 卡片：
 * - snap.prompts（CanonicalPendingPrompt：kind approval|clarify + prompt_id + execution_generation）
 * - snap.open_requests（未答的 server→client 请求 {id, method, params}；id 即 srq id，应答用 conn.respond(id, result)）
 * 两者按 id 去重合并。
 */
function buildSnapshotApprovals(snap: any, sid: string): any[] {
  const out: any[] = [];
  const seen = new Set<string>();
  const prompts: any[] = Array.isArray(snap?.prompts) ? snap.prompts : [];
  for (const p of prompts) {
    if (!p || typeof p !== "object") continue;
    const id = String(p.prompt_id || p.id || "");
    if (!id || seen.has(id)) continue;
    seen.add(id);
    out.push({
      ...p,
      id,
      prompt_id: id,
      kind: p.kind || "approval",
      session_id: p.session_id || sid,
    });
  }
  const openReqs: any[] = Array.isArray(snap?.open_requests) ? snap.open_requests : [];
  for (const r of openReqs) {
    if (!r || typeof r !== "object" || r.id == null || !r.method) continue;
    const id = String(r.id);
    if (!id || seen.has(id)) continue;
    seen.add(id);
    const method = String(r.method);
    const p: any = r.params && typeof r.params === "object" ? r.params : {};
    const base: any = { session_id: p.session_id || sid };
    if (p.execution_generation != null) base.execution_generation = p.execution_generation;
    if (method === "clarify") {
      const questions: any[] = Array.isArray(p.questions) ? p.questions : [];
      const q0: any = questions[0] || {};
      out.push({
        ...base,
        id,
        srq_id: id,
        kind: "clarify",
        method,
        srq_method: method,
        questions,
        answers: p.answers ?? null,
        question: q0.question || p.question || "",
        choices: Array.isArray(q0.choices) ? q0.choices : Array.isArray(p.choices) ? p.choices : [],
        multi_select: !!(q0.multi_select ?? p.multi_select),
        params: p,
      });
    } else {
      out.push({
        ...p,
        ...base,
        // ApprovalRequestParams.kind 是卡片种类（command/access/...）；prompt 的 kind 固定为 approval
        approval_kind: p.kind && p.kind !== "approval" ? p.kind : p.approval_kind,
        id,
        srq_id: id,
        kind: "approval",
        method,
        srq_method: method,
        choices: Array.isArray(p.choices) && p.choices.length ? p.choices : ["once", "deny"],
        params: p,
      });
    }
  }
  return out;
}

function todoRevisionOf(todoState: any): number | null {
  const r = Number(todoState?.revision);
  return todoState && Number.isFinite(r) ? r : null;
}

/**
 * 统一应用 session.resume 快照（openSession / 重连 / delta 缺口重同步）：
 * - 消息：以快照为准（重同步时空快照不抹掉本地流式气泡）
 * - approvals：prompts + open_requests；但保留 await 期间实时到达、不在 baseline 里的条目（快照不无条件覆盖实时卡片）
 * - streaming：跟 snap.running 对齐（重连后正确结束/继续）
 * - todos：处理 snap.todo_state（空也清），并记下 revision 防旧事件回写
 */
function applyResumeSnapshot(sid: string, snap: any, opts: { source: "open" | "reconnect" | "resync"; baselineIds?: Set<string> }) {
  if (!snap || typeof snap !== "object") return;
  noteGeneration(snap.execution_generation);
  if (snap.revision != null) {
    const r = Number(snap.revision);
    if (Number.isFinite(r) && (curRevision == null || r > curRevision)) curRevision = r;
  }
  const st = useStore.getState();
  const next: any = { cached: false, loadingSession: false };
  const hasMessages = Array.isArray(snap.messages);
  const msgs = hasMessages ? parseSnapshotMessages(snap.messages) : [];
  const replaceMsgs =
    hasMessages &&
    (msgs.length > 0 || (opts.source !== "resync" && snap.messages_omitted !== true));
  if (replaceMsgs) next.messages = msgs;
  next.streaming = !!snap.running;
  // 快照显示仍在跑：旧 stop 的 6s 兜底定时器已过期，必须清掉，避免误清正在进行的流式回复
  if (snap.running) clearStopFallback();

  const snapApprovals = buildSnapshotApprovals(snap, sid);
  // 服务端仍列为未答：撤销本地 tombstone（避免误伤真正还开着的题）
  for (const a of snapApprovals) {
    const k = approvalKey(a);
    if (k) settledTombstones.delete(k);
  }
  const baseline = opts.baselineIds || new Set<string>();
  const merged = [...snapApprovals];
  const seen = new Set(merged.map((a) => approvalKey(a)));
  for (const a of st.approvals || []) {
    const k = approvalKey(a);
    if (!k || seen.has(k) || baseline.has(k)) continue;
    seen.add(k);
    merged.push(a);
  }
  next.approvals = merged;

  const ts = snap.todo_state;
  if (ts !== undefined) {
    const rev = todoRevisionOf(ts);
    if (rev != null && curTodoRev != null && rev < curTodoRev) {
      // 快照比已收到的 todo 事件更旧：保留本地，不被旧快照回退
    } else {
      if (rev != null) curTodoRev = curTodoRev == null ? rev : Math.max(curTodoRev, rev);
      next.todos = ts && Array.isArray(ts.todos) ? ts.todos : [];
    }
  }
  useStore.setState(next);
  if (replaceMsgs) {
    try {
      writeMsgsCache(sid, useStore.getState().title, msgs);
    } catch {}
  }
}

/** delta 缺口：触发一次 session.resume 快照重同步（in-flight + 3s 节流，绝不死循环）。 */
function scheduleResync(sid: string, reason: string) {
  const target = sid || useStore.getState().sessionId;
  if (!target) return;
  const now = Date.now();
  if (resyncInFlight || now - lastResyncAt < 3000) return;
  const conn = rpc;
  if (!conn) return;
  resyncInFlight = true;
  lastResyncAt = now;
  const seq = openSeq;
  const baselineIds = new Set((useStore.getState().approvals || []).map((a: any) => approvalKey(a)).filter(Boolean));
  (async () => {
    try {
      const snap = await conn.call<any>("session.resume", { session_id: target }, 15000);
      if (seq !== openSeq || useStore.getState().sessionId !== target) return;
      applyResumeSnapshot(target, snap, { source: "resync", baselineIds });
    } catch {
      // 重同步失败：保留消息上的 gap 标记，等待 message.complete 的完整文本或下一次重连
    } finally {
      resyncInFlight = false;
    }
  })();
}

/** 老后端不认 prompt.submit 的 attachments 字段（参数级拒绝）：只有这类错误才回退 @file: 文本引用。 */
function isAttachmentUnsupportedError(e: any): boolean {
  const msg = String(e?.message || e || "").toLowerCase();
  return /invalid[_ ]params|unexpected|unknown|unsupported|not[_ ]support|attachment/.test(msg);
}

/** 服务端明确非幂等拒绝（如 admission_conflict / submission_id 失效）：只有这时才允许换新的幂等键。 */
function isNonIdempotentRejection(e: any): boolean {
  const msg = String(e?.message || e || "").toLowerCase();
  return /admission_conflict|non[_\s-]?idempotent|submission[_\s-]?id[^\n]{0,24}(invalid|rejected|conflict|expired|unknown|used)|(invalid|unknown|expired|duplicate|rejected)[^\n]{0,24}submission[_\s-]?id/.test(
    msg
  );
}
function notifyPref(kind: "done" | "ask"): boolean {
  try {
    return localStorage.getItem(kind === "done" ? "hermes.notifyDone" : "hermes.notifyAsk") !== "0";
  } catch {
    return true;
  }
}
function waitForOnline(timeoutMs: number): Promise<boolean> {
  if (useStore.getState().status === "online") return Promise.resolve(true);
  return new Promise((resolve) => {
    let done = false;
    let timer = 0;
    let unsub: (() => void) | null = null;
    const finish = (v: boolean) => {
      if (done) return;
      done = true;
      if (timer) window.clearTimeout(timer);
      try {
        unsub?.();
      } catch {}
      resolve(v);
    };
    timer = window.setTimeout(() => finish(false), timeoutMs);
    unsub = useStore.subscribe((s) => {
      if (s.status === "online") finish(true);
      else if (s.status === "unauthorized") finish(false);
    });
  });
}

/** 旧壳裸 SID：不自动跳任意电脑，只记为待办让用户手动确认。 */
function checkPendingNativeSession() {
  try {
    const n = (window as any).HermesNative;
    if (n && typeof n.getPendingOpenSession === "function") {
      const sid = n.getPendingOpenSession();
      if (sid) useStore.getState().noteLegacyPendingSession(String(sid));
    }
  } catch {}
}

function consumePendingNotificationTarget() {
  try {
    void useStore.getState().consumeNotificationTarget();
  } catch {}
}

function mdContent(c: any): string {
  if (c == null) return "";
  if (typeof c === "string") return c;
  if (Array.isArray(c)) {
    return c
      .map((b: any) => (typeof b === "string" ? b : b && typeof b.text === "string" ? b.text : ""))
      .filter(Boolean)
      .join("\n");
  }
  if (typeof c === "object" && typeof c.text === "string") return c.text;
  return "";
}

function sessionToMarkdown(ex: any, fallbackTitle: string): string {
  const title = ex.title || ex.display_name || fallbackTitle || "会话";
  const rows: any[] = Array.isArray(ex.messages) ? ex.messages : [];
  const lines: string[] = ["# " + title, ""];
  const meta = [ex.model, ex.source].filter(Boolean).join(" · ");
  if (meta) lines.push("> " + meta, "");
  let n = 0;
  for (const m of rows) {
    const role = m && m.role;
    const text = mdContent(m && m.content).trim();
    if (role === "user") {
      if (!text) continue;
      if (n++) lines.push("---", "");
      lines.push("**我**", "", text, "");
    } else if (role === "assistant") {
      if (!text) continue;
      lines.push("**Hermes**", "", text, "");
    }
  }
  return lines.join("\n").trimEnd() + "\n";
}

function normRewindRaw(v: any): string {
  return String(v ?? "").replace(/\r\n?/g, "\n").trim();
}

// 仅识别自动注入的附件/引用前缀行：@file、refs/files/attachments/附件、单独成行的路径。
// 不识别用户手写的 @name: 提及/正文（如「@bob: 看日志」），避免把本地内容剥成别人的正文。
function isRewindInjectedRefLine(raw: string): boolean {
  const l = String(raw ?? "").trim();
  if (!l) return false;
  if (/^@file\b/i.test(l)) return true;
  if (/^(refs?|files?|attachments?|附件)\s*[:=：]/i.test(l)) return true;
  if (/^(?:~|\.{1,2})?[\\/][^\s]+$/.test(l)) return true;
  if (/^[A-Za-z]:[\\/][^\s]+$/.test(l)) return true;
  return false;
}

// 只对本地侧剥离已知自动注入的引用前缀行；不对快照调用，也不剥用户正文。
function normRewindText(localText: any): string {
  const s = normRewindRaw(localText);
  if (!s) return "";
  const lines = s.split("\n");
  let i = 0;
  while (i < lines.length) {
    const l = lines[i].trim();
    if (!l || isRewindInjectedRefLine(l)) {
      i++;
      continue;
    }
    break;
  }
  return lines.slice(i).join("\n").trim();
}

// 快照只做结构解析（提取附件引用 token 与剩余正文），不做正文归一化：
// 明确是附件引用/📎 的行归入 tokens，其余行原样保留为正文
function parseRewindSnapshot(raw: string): { tokens: string[]; body: string } {
  const tokens: string[] = [];
  const bodyLines: string[] = [];
  const lines = String(raw ?? "").replace(/\r\n?/g, "\n").split("\n");
  for (const rawLine of lines) {
    const l = rawLine.trim();
    if (!l) {
      bodyLines.push("");
      continue;
    }
    const clip = /^📎\s*(.+)$/.exec(l);
    if (clip) {
      const name = clip[1].trim();
      if (name) tokens.push(name);
      continue;
    }
    if (/^@file\b/i.test(l)) {
      const rest = l.replace(/^@file\s*[:=]?\s*/i, "").trim();
      if (rest) tokens.push(rest);
      continue;
    }
    const refM = /^(?:refs?|files?|attachments?|附件)\s*[:=：]\s*(.*)$/i.exec(l);
    if (refM) {
      const rest = refM[1].trim();
      if (rest) {
        for (const item of rest.split(/[;,，；]/).map((x) => x.trim()).filter(Boolean)) tokens.push(item);
      }
      continue;
    }
    if (isRewindInjectedRefLine(l)) {
      tokens.push(l);
      continue;
    }
    bodyLines.push(rawLine);
  }
  return { tokens, body: bodyLines.join("\n").trim() };
}

// 附件名按独立 token/完整行边界匹配（允许路径分隔符、上传时间戳的 -），
// 避免 a.txt 子串命中 data.txt，或名字出现在长文件名内部造成误匹配
function rewindNameInToken(name: string, token: string): boolean {
  const n = String(name || "").trim();
  const tk = String(token || "").trim();
  if (!n || !tk) return false;
  if (tk === n) return true;
  const esc = n.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const re = new RegExp(`(?:^|[^A-Za-z0-9_.])${esc}(?![A-Za-z0-9_.])`);
  return re.test(tk);
}

// 本地附件与快照附件引用做一一对应匹配（同时校验数量相同，支持同名重复附件）
function rewindAttachmentsMatch(names: string[], tokens: string[]): boolean {
  if (!names.length || names.length !== tokens.length) return false;
  const ordered = [...names].sort((a, b) => b.length - a.length);
  const used = new Array(tokens.length).fill(false);
  const dfs = (i: number): boolean => {
    if (i >= ordered.length) return true;
    for (let j = 0; j < tokens.length; j++) {
      if (used[j]) continue;
      if (!rewindNameInToken(ordered[i], tokens[j])) continue;
      used[j] = true;
      if (dfs(i + 1)) return true;
      used[j] = false;
    }
    return false;
  };
  return dfs(0);
}

function rewindTextMatches(localText: string, snapText: string, localAtts: string[]): boolean {
  const rawLocal = normRewindRaw(localText);
  const rawSnap = normRewindRaw(snapText);
  // 主判断：两侧原文精确相等（只统一换行与首尾空白），不再用后缀/末行兜底
  if (rawLocal && rawSnap && rawLocal === rawSnap) return true;
  // 次判断：仅剥本地侧自动注入的 @file / refs / 附件路径前缀后再与快照原文精确比较；
  // 快照侧不做任何归一化，手写的 @bob: 等正文不会被剥掉
  const localClean = normRewindText(rawLocal);
  if (localClean && rawSnap && localClean === rawSnap) return true;

  const atts = localAtts.map((x) => String(x || "").trim()).filter(Boolean);
  const shown: string[] = [];
  for (const line of rawLocal.split("\n")) {
    const m = /^📎\s*(.+)$/.exec(line.trim());
    if (m && m[1].trim()) shown.push(m[1].trim());
  }
  if (atts.length && shown.length && atts.length !== shown.length) return false;
  const names = atts.length ? atts : shown;
  // 纯文本消息归一化后不相等就是不一致，不能靠附件名/后缀放行
  if (!names.length) return false;
  // 附件消息：快照也必须解析出同数量的附件引用，并按 token 边界逐一匹配名字
  const snap = parseRewindSnapshot(rawSnap);
  if (snap.tokens.length !== names.length) return false;
  if (!rewindAttachmentsMatch(names, snap.tokens)) return false;
  // 本地正文（去掉 📎 展示行与本地注入前缀）必须与快照剩余正文精确相等；
  // 本地正文为空（纯附件）时要求快照正文也为空，即快照最后一条也是等价纯附件消息
  const localBodyWithAtts = normRewindText(
    rawLocal
      .split("\n")
      .filter((l) => !/^📎\s*/.test(l.trim()))
      .join("\n")
  );
  if (localBodyWithAtts !== snap.body) return false;
  return true;
}

// ---------- 跨会话待办收件箱（P1）：session.active_list + session.events.since 的 open_requests 聚合 ----------

const INBOX_POLL_TIMEOUT_MS = 8000;
// 只需要 open_requests，不需要重放事件：legacy 读 seq > last_seen（空），authority 见 sequence > latest 只回空 events + open_requests
const INBOX_LAST_SEEN = 2147483647;

/** 提交回答前的旧卡片核实：只拿 events.since 的 open_requests 快照，不重放事件。
 *  返回 "closed" 表示服务端已没有这个待处理请求（已处理/过期/被取消）；"unknown" 表示老网关不支持快照或网络失败。 */
async function verifyRequestOpen(sid: string, ids: string[]): Promise<"open" | "closed" | "unknown"> {
  try {
    if (!sid || !ids.length) return "unknown";
    const conn = ensureOnline("审批");
    const res: any = await conn.call<any>("session.events.since", { session_id: sid, last_seen: INBOX_LAST_SEEN }, INBOX_POLL_TIMEOUT_MS);
    if (!res || typeof res !== "object" || !Array.isArray(res.open_requests)) return "unknown";
    const want = new Set(ids.map(String));
    const hit = (res.open_requests as any[]).some(
      (x: any) => x && [x.id, x.request_id, x.srq_id, x.prompt_id].some((v: any) => v != null && want.has(String(v)))
    );
    return hit ? "open" : "closed";
  } catch {
    return "unknown";
  }
}

function clipInboxText(s: any, n = 160): string {
  return String(s || "").replace(/\s+/g, " ").trim().slice(0, n);
}

function inboxMethodOf(methodRaw: string): "approval" | "clarify" | "other" {
  const m = String(methodRaw || "").toLowerCase();
  if (m === "clarify" || m.startsWith("clarify.")) return "clarify";
  if (m === "approval" || m.startsWith("approval.") || m === "approval.pending") return "approval";
  return "other";
}

/** 从 (method, params) 生成列表摘要：approval 取 description/command，clarify 取前 1-2 个问题。 */
export function summarizePendingRequest(
  methodRaw: string,
  params: any
): { method: "approval" | "clarify" | "other"; summary: string } {
  const p = params && typeof params === "object" ? params : {};
  const method = inboxMethodOf(methodRaw);
  if (method === "clarify") {
    const qs: any[] = Array.isArray(p.questions) ? p.questions : [];
    const texts = qs
      .map((q: any) => (typeof q === "string" ? q : String(q?.question || q?.text || q?.prompt || "")))
      .filter((t: string) => !!t.trim());
    const head = clipInboxText(texts.slice(0, 2).join(" / "), 140);
    const more = texts.length > 2 ? ` 等 ${texts.length} 个问题` : "";
    const single = clipInboxText(p.question || p.prompt || p.description || "", 140);
    return { method, summary: (head || single || "需要你回答一个问题") + more };
  }
  if (method === "approval") {
    const desc = clipInboxText(p.description || p.reason || p.title || "", 120);
    const cmd = clipInboxText(p.command || p.cmd || "", 120);
    const tool = !desc && !cmd && p.tool_name ? `工具：${clipInboxText(p.tool_name, 60)}` : "";
    return {
      method,
      summary: [desc, cmd ? `$ ${cmd}` : "", tool].filter(Boolean).join(" · ") || "请求批准一个操作",
    };
  }
  const desc = clipInboxText(p.description || p.command || p.question || p.prompt || p.title || p.tool_name || "", 140);
  return { method, summary: desc || `${methodRaw || "请求"} · 需要你处理` };
}

function inboxItemFromOpenRequest(sid: string, title: string, r: any): PendingInboxItem | null {
  if (!r || typeof r !== "object" || r.id == null) return null;
  const id = String(r.id);
  if (!id) return null;
  const methodRaw = String(r.method || "");
  const p = r.params && typeof r.params === "object" ? r.params : {};
  const { method, summary } = summarizePendingRequest(methodRaw, p);
  const realSid = String(r.session_id || p.session_id || sid || "");
  const created = Number((r as any).created_at ?? p.created_at);
  return {
    id,
    sessionId: realSid || sid,
    sessionTitle: title || undefined,
    method,
    kind: methodRaw || method,
    summary,
    createdAt: Number.isFinite(created) && created > 0 ? created : undefined,
    raw: r,
  };
}

function inboxItemFromApproval(a: any, fallbackSid: string): PendingInboxItem | null {
  if (!a || typeof a !== "object") return null;
  const id = String(a.srq_id || a.id || a.prompt_id || "");
  if (!id) return null;
  const methodRaw = String(a.srq_method || a.method || (a.kind === "clarify" ? "clarify" : "approval"));
  const p = a.params && typeof a.params === "object" ? a.params : a;
  const { method, summary } = summarizePendingRequest(methodRaw, p);
  // 旧式本地卡片（字段平铺在顶层、没有 params）：用顶层字段兜底摘要
  const fbSummary =
    method === "clarify"
      ? clipInboxText(a.question || a.questions?.[0]?.question || "", 140)
      : clipInboxText([a.description, a.command ? `$ ${a.command}` : ""].filter(Boolean).join(" · "), 140);
  const sid = String(a.session_id || fallbackSid || "");
  const created = Number(a.created_at);
  return {
    id,
    sessionId: sid,
    method,
    kind: methodRaw || method,
    summary:
      fbSummary && (!summary || summary === "请求批准一个操作" || summary === "需要你回答一个问题")
        ? fbSummary
        : summary,
    createdAt: Number.isFinite(created) && created > 0 ? created : undefined,
    raw: a,
  };
}

function inboxErrText(e: any, fallback: string): string {
  const m = String(e?.message || e || "").trim();
  return (m || fallback).slice(0, 120);
}

// ---------- Hub 分块附件上传（仅同源 Hub 启用） ----------
// Hub 的 /hub/uploads 会话端点支持断点续传：POST 建会话 → 顺序 PUT chunk → POST complete 由 Hub 用调用者
// 自己的 Cookie 流式转发网关 /api/files/upload-stream。大文件（或 chat 上传 413）走这里；其余保持原逻辑。
const HUB_CHUNK_THRESHOLD = 8 * 1024 * 1024; // >8MB 且同源 Hub 时优先分块（低于 chat 16MB 上限也走，支持断点）
const HUB_CHUNK_FALLBACK = 2 * 1024 * 1024;
const HUB_CHUNK_MAX_ATTEMPTS = 3; // 每块最多 3 次（首次 + 2 次重试）
const HUB_PROBE_OK_TTL = 10 * 60 * 1000;
const HUB_PROBE_MISS_TTL = 15 * 1000;
const hubProbeCache = new Map<string, { hub: boolean; at: number }>();

function sleepMs(ms: number): Promise<void> {
  return new Promise((resolve) => window.setTimeout(resolve, ms));
}

/** 页面与 srv.url 同源（Hub 托管页）时返回页面 origin；否则返回 ""（不启用 Hub 分块）。 */
function hubSameOrigin(srvUrl: string): string {
  if (typeof location === "undefined") return "";
  const pageOrigin = canonicalOrigin(location.origin);
  if (!pageOrigin || pageOrigin === "null") return "";
  const raw = String(srvUrl || "").trim();
  if (!raw) return pageOrigin; // 无 origin/相对：按当前页面 origin
  if (raw.startsWith("/") && !raw.startsWith("//")) return pageOrigin;
  try {
    const abs = /^[a-z][a-z0-9+.-]*:\/\//i.test(raw) || raw.startsWith("//") ? raw : normalizeBase(raw);
    const u = new URL(abs, pageOrigin + "/");
    return canonicalOrigin(u.href) === pageOrigin ? pageOrigin : "";
  } catch {
    return "";
  }
}

async function readJsonSafe(r: Response): Promise<any> {
  try {
    const text = await r.text();
    if (!text) return null;
    try {
      return JSON.parse(text);
    } catch {
      return { detail: text.replace(/\s+/g, " ").trim().slice(0, 200) };
    }
  } catch {
    return null;
  }
}

/** 同源页面上是否存在 Hub（用 /hub/me 轻量探测；成功缓存 10 分钟，失败 15 秒）。 */
async function hubProbe(origin: string): Promise<boolean> {
  const hit = hubProbeCache.get(origin);
  if (hit && Date.now() - hit.at < (hit.hub ? HUB_PROBE_OK_TTL : HUB_PROBE_MISS_TTL)) return hit.hub;
  let hub = false;
  try {
    const r = await fetch(origin + "/hub/me", {
      method: "GET",
      credentials: "include",
      headers: { Accept: "application/json" },
    });
    if (r.ok) {
      const j = await readJsonSafe(r);
      hub = !!j && typeof j === "object" && typeof j.paired === "boolean";
    }
  } catch {
    hub = false;
  }
  hubProbeCache.set(origin, { hub, at: Date.now() });
  return hub;
}

function hubErrorText(body: any, r: Response): string {
  const raw = body && typeof body === "object" ? body.detail ?? body.error ?? body.message : "";
  let detail = "";
  if (typeof raw === "string") detail = raw;
  else if (raw != null) {
    try {
      detail = JSON.stringify(raw);
    } catch {
      detail = String(raw);
    }
  }
  detail = detail.replace(/\s+/g, " ").trim().slice(0, 120);
  return detail ? `${r.status} ${detail}` : `${r.status}`;
}

/** 上传文件名清洗：去路径分隔/Windows 保留字符/控制与双向字符，保证 Hub validate_name 通过。 */
function uploadFileName(raw: string): string {
  let s = String(raw || "")
    .normalize("NFC")
    .replace(/[\\/:*?"<>|\u0000-\u001f\u007f\u200e\u200f\u202a-\u202e\u2066-\u2069]/g, "_")
    .trim();
  if (!s || s === "." || s === "..") s = "attachment";
  while (s.endsWith(".")) s = s.slice(0, -1);
  if (s.length > 160) {
    const dot = s.lastIndexOf(".");
    const ext = dot > 0 && s.length - dot <= 20 ? s.slice(dot) : "";
    s = s.slice(0, 160 - ext.length) + ext;
  }
  return s || "attachment";
}

type HubChunkOutcome =
  | { kind: "done"; body: any }
  | { kind: "missing" }
  | { kind: "unauthorized" }
  | { kind: "stale" };

async function hubUploadChunked(
  origin: string,
  file: File,
  srv: ServerEntry,
  safeName: string,
  stale: () => boolean
): Promise<HubChunkOutcome> {
  // 1) 目标路径与现有 upload-stream 回退一致：<root>/hermes-uploads/<时间戳>-<name>
  const metaRes = await apiFetch(srv.url, "/api/files");
  if (metaRes.status === 401) return { kind: "unauthorized" };
  const meta = metaRes.ok ? await readJsonSafe(metaRes) : null;
  if (stale()) return { kind: "stale" };
  const rootDir = typeof meta?.path === "string" ? meta.path : "";
  if (!rootDir) throw new Error("拿不到服务器可写目录");
  const target = `${rootDir}/hermes-uploads/${Date.now()}-${safeName}`;

  // 2) 创建分块会话（JSON；同源 fetch 带 Hub 设备 cookie）
  const r = await fetch(origin + "/hub/uploads", {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json", Accept: "application/json", "X-Hub-Client": "1" },
    body: JSON.stringify({ name: safeName, mime: file.type || "application/octet-stream", size: file.size }),
  });
  if (r.status === 401) return { kind: "unauthorized" };
  const created = await readJsonSafe(r);
  if (!r.ok) {
    // 旧版 Hub 没有这组端点：交给调用方走原逻辑（chat 上传 / upload-stream 回退）
    if (r.status === 404 || r.status === 405 || r.status === 501) return { kind: "missing" };
    throw new Error(`分块上传创建失败（${hubErrorText(created, r)}）`);
  }
  const uploadId = typeof created?.upload_id === "string" ? created.upload_id : "";
  if (!uploadId) return { kind: "missing" };
  let chunkSize = HUB_CHUNK_FALLBACK;
  const cs = Number(created?.chunk_size);
  if (Number.isFinite(cs) && cs >= 64 * 1024) chunkSize = Math.min(Math.floor(cs), 8 * 1024 * 1024);

  let finished = false; // complete 成功（Hub 已 purge 会话）后才不再 DELETE
  try {
    let offset = Math.max(0, Math.min(file.size, Math.floor(Number(created?.received) || 0)));
    let rounds = 0;
    const maxRounds = Math.ceil(file.size / chunkSize) * 4 + 16;
    // 3) 顺序分块 PUT（不并行）；每块最多 3 次尝试，409 时 GET 会话对齐 received 后续传
    while (offset < file.size) {
      if (stale()) return { kind: "stale" };
      if (++rounds > maxRounds) throw new Error("分块上传失败：进度没有推进");
      const end = Math.min(offset + chunkSize, file.size);
      let progressed = false;
      let lastErr = "";
      for (let attempt = 0; attempt < HUB_CHUNK_MAX_ATTEMPTS && !progressed; attempt++) {
        if (stale()) return { kind: "stale" };
        let cr: Response;
        try {
          cr = await fetch(`${origin}/hub/uploads/${encodeURIComponent(uploadId)}/chunk?offset=${offset}`, {
            method: "PUT",
            credentials: "include",
            headers: { "Content-Type": "application/octet-stream", Accept: "application/json", "X-Hub-Client": "1" },
            body: file.slice(offset, end),
          });
        } catch (e: any) {
          lastErr = e?.message || "网络错误";
          if (attempt < HUB_CHUNK_MAX_ATTEMPTS - 1) await sleepMs(500 * (attempt + 1));
          continue;
        }
        if (cr.status === 401) return { kind: "unauthorized" };
        const body = await readJsonSafe(cr);
        if (cr.ok) {
          const received = Number(body?.received);
          if (Number.isFinite(received) && received > offset) {
            offset = Math.min(Math.max(0, Math.floor(received)), file.size);
            progressed = true;
          } else if (!Number.isFinite(received)) {
            offset = end;
            progressed = true;
          } else {
            lastErr = "服务器未确认分块进度";
          }
          continue;
        }
        if (cr.status === 409) {
          // offset_mismatch / already_complete：GET 会话拿真实 received 对齐（可前进或回退重传）
          const sr = await fetch(`${origin}/hub/uploads/${encodeURIComponent(uploadId)}`, {
            method: "GET",
            credentials: "include",
            headers: { Accept: "application/json" },
          });
          if (sr.status === 401) return { kind: "unauthorized" };
          const sb = sr.ok ? await readJsonSafe(sr) : null;
          const rec = Number(sb?.received);
          if (Number.isFinite(rec) && rec >= 0) {
            const aligned = Math.min(Math.floor(rec), file.size);
            if (aligned !== offset) {
              offset = aligned;
              progressed = true;
            } else if (sb?.complete && offset >= file.size) {
              progressed = true;
            } else {
              lastErr = `分块位置不一致（${hubErrorText(body, cr)}）`;
            }
          } else {
            lastErr = `分块冲突（${hubErrorText(body, cr)}）`;
          }
          continue;
        }
        lastErr = hubErrorText(body, cr);
        if (cr.status === 408 || cr.status === 429 || cr.status >= 500) {
          if (attempt < HUB_CHUNK_MAX_ATTEMPTS - 1) {
            await sleepMs(500 * (attempt + 1) + (Number(body?.retry_after) || 0) * 1000);
            continue;
          }
        } else {
          throw new Error(`分块上传失败（${lastErr}）`);
        }
      }
      if (!progressed) throw new Error(`分块上传失败：${lastErr || "服务器未接受分块"}`);
    }
    if (stale()) return { kind: "stale" };

    // 4) complete：Hub 用调用者 cookie 流式转发网关 /api/files/upload-stream（profile 走 body）
    const comp = await fetch(`${origin}/hub/uploads/${encodeURIComponent(uploadId)}/complete`, {
      method: "POST",
      credentials: "include",
      headers: { "Content-Type": "application/json", Accept: "application/json", "X-Hub-Client": "1" },
      body: JSON.stringify({ path: target, profile: srv.profile || "default", overwrite: true }),
    });
    if (comp.status === 401) return { kind: "unauthorized" };
    const done = await readJsonSafe(comp);
    if (!comp.ok) throw new Error(`上传失败（${hubErrorText(done, comp)}）`);
    const finalPath = typeof done?.path === "string" && done.path ? done.path : target;
    finished = true; // 成功：Hub 已删除会话目录
    return {
      kind: "done",
      body: {
        ...(done && typeof done === "object" ? done : {}),
        ok: true,
        path: finalPath,
        staged_upload: done?.staged_upload,
      },
    };
  } finally {
    if (!finished) {
      // 失败/中断/401/切走：尽量清理 Hub 上传会话，避免占用每设备会话配额
      try {
        await fetch(`${origin}/hub/uploads/${encodeURIComponent(uploadId)}`, {
          method: "DELETE",
          credentials: "include",
          headers: { Accept: "application/json", "X-Hub-Client": "1" },
        });
      } catch {}
    }
  }
}

let toastTimer: number | undefined;

export const useStore = create<State>((set, get) => ({
  servers: [],
  currentId: "",
  screen: "chat",
  drawer: false,
  status: "idle",
  sessions: [],
  sessionsError: "",
  sessionsLoaded: false,
  sessionId: "",
  title: "Hermes",
  messages: [],
  streaming: false,
  busy: false,
  loadingSession: false,
  cached: false,
  error: "",
  toast: "",
  approvals: [],
  pendingInbox: [],
  inboxLoading: false,
  inboxError: "",
  inboxLastAt: 0,
  attachments: [],
  uploading: false,
  draftIncoming: "",
  pendingShare: null,
  prefill: "",
  queued: [],
  outboxRev: 0,
  usage: null,
  todos: [],
  slash: [],
  modelOptions: null,
  cronJobs: [],
  cronLoaded: false,
  cronLoading: false,
  cronError: null,
  canonicalClarifyBatch: false,
  notificationTargetPending: null,
  peerGroups: [],
  peerState: "idle",
  peerError: "",
  peerErrorCode: "",
  peerRetryable: false,
  peerCandidates: [],
  peerLoadedAt: 0,

  boot: () => {
    try {
      const onWake = () => {
        consumePendingNotificationTarget();
        checkPendingNativeSession();
      };
      window.addEventListener("focus", onWake);
      document.addEventListener("visibilitychange", () => {
        if (document.visibilityState === "visible") onWake();
      });
    } catch {}
    try {
      const servers = loadServers();
      migrateScopedStorage(servers);
      const stored = getCurrentId();
      // 当前电脑可能已被删除/改了 id：回退到列表第一台并持久化，避免停在失效 currentId
      let currentId = stored && servers.some((x) => x.id === stored) ? stored : servers[0]?.id || "";
      // 启动时按当前页面实际来源（协议+主机+端口）恢复当前电脑：旧 currentId 若指向别的 origin，
      // 不能拿它向另一台取票；优先匹配同源条目，没有则补建当前来源条目
      let nextServers = servers;
      const pageOrigin = canonicalOrigin(location.origin);
      const pageIsWeb = location.protocol === "http:" || location.protocol === "https:";
      if (pageIsWeb) {
        const curSrv = nextServers.find((x) => x.id === currentId);
        if (!curSrv || canonicalOrigin(curSrv.url) !== pageOrigin) {
          let same = nextServers.find((x) => canonicalOrigin(x.url) === pageOrigin);
          if (!same) {
            same = { id: uid(), name: location.hostname, url: location.origin, profile: "default", lastUsed: Date.now() };
            nextServers = [same, ...nextServers];
            saveServers(nextServers);
          }
          currentId = same.id;
        }
      }
      if (currentId !== stored) {
        try {
          setCurrentId(currentId);
        } catch {}
      }
      set({ servers: nextServers, currentId });
      setApiProfile(nextServers.find((x) => x.id === currentId)?.profile);
      if (currentId) {
        Promise.resolve(get().selectServer(currentId)).catch((e: any) => {
          set({ status: "offline", error: e?.message || "连接失败，请重试" });
        });
      }
    } catch (e: any) {
      set({ status: "offline", error: "读取本机配置失败：" + String(e?.message || e).slice(0, 60) });
    }
  },

  consumeNotificationTarget: async () => {
    const t = readPendingNotificationTarget();
    if (!t) {
      if (get().notificationTargetPending) set({ notificationTargetPending: null });
      return false;
    }
    if (targetConsumeInFlight) return false;
    targetConsumeInFlight = true;
    const st = get();
    const pageOrigin = location.origin;
    let resp: { ok: true; server: ServerEntry; match: "server_id" | "origin_unique" } | { ok: false; code: string; message: string };
    try {
      resp = resolveNotificationTarget(t, pageOrigin, st.servers);
    } catch {
      resp = { ok: false, code: "invalid", message: "通知目标解析失败，未跳转" };
    }
    if (!resp.ok) {
      set({
        notificationTargetPending: {
          eventId: t.eventId,
          sid: t.sid,
          kind: t.kind,
          serverId: t.serverId,
          profile: t.profile,
          origin: t.origin,
          reason: resp.message,
          at: Date.now(),
        },
      });
      get().toastMsg(resp.message);
      targetConsumeInFlight = false;
      return false;
    }
    const srv = resp.server;
    const fail = (reason: string) => {
      set({
        notificationTargetPending: {
          eventId: t.eventId,
          sid: t.sid,
          kind: t.kind,
          serverId: t.serverId,
          profile: t.profile,
          origin: t.origin,
          reason,
          at: Date.now(),
        },
      });
      get().toastMsg(reason);
    };
    try {
      const curSrv = get().servers.find((x) => x.id === srv.id) || srv;
      const prevProfile = (curSrv.profile || "default").trim() || "default";
      if (prevProfile !== t.profile) {
        // 通知目标带 profile：按同一切机/profile 语义先更新条目再重连（保留旧作用域待发）
        get().upsertServer({ ...curSrv, profile: t.profile });
      }
      const needSwitch = get().currentId !== srv.id || prevProfile !== t.profile;
      if (needSwitch) {
        await get().selectServer(srv.id);
      }
      if (get().status !== "online") {
        const online = await waitForOnline(12000);
        if (!online) {
          fail("电脑未连接（离线或登录已过期），通知目标已保留在待办");
          return false;
        }
      }
      const ok = await get().openSession(t.sid);
      if (!ok) {
        fail("未能打开通知对应的会话（可能已删除或加载失败），目标已保留");
        return false;
      }
      // 成功打开会话后才 ACK；ACK 失败时保留待办，下次回到应用会重试（不重复切换/重复打开）
      const acked = ackNotificationTarget(t.eventId);
      if (!acked) {
        set({
          notificationTargetPending: {
            eventId: t.eventId,
            sid: t.sid,
            kind: t.kind,
            serverId: t.serverId,
            profile: t.profile,
            origin: t.origin,
            reason: "已打开会话，但系统确认未完成；回到应用后会再次确认",
            at: Date.now(),
          },
        });
        return true;
      }
      try {
        sessionStorage.setItem("hermes.next.fromChat", "1");
      } catch {}
      set({ notificationTargetPending: null, screen: "chat" });
      return true;
    } catch (e: any) {
      fail(`打开通知目标失败：${String(e?.message || e || "未知错误").slice(0, 80)}`);
      return false;
    } finally {
      targetConsumeInFlight = false;
    }
  },

  noteLegacyPendingSession: (sid: string) => {
    const id = String(sid || "").trim();
    if (!id) return;
    const st = get();
    const reason = "旧版通知只带了会话编号，无法确认原电脑；请切到对应电脑后点「在当前电脑打开」";
    set({
      notificationTargetPending: {
        eventId: "legacy:" + id,
        sid: id,
        kind: "legacy",
        serverId: st.currentId || "",
        profile: (currentServer(st)?.profile || "default").trim() || "default",
        origin: (() => {
          try {
            return canonicalOrigin(location.origin);
          } catch {
            return "";
          }
        })(),
        reason,
        legacy: true,
        at: Date.now(),
      },
    });
    try {
      get().toastMsg("有一条旧版通知待确认，未自动跳转");
    } catch {}
  },

  openLegacyPendingSession: async () => {
    const p = get().notificationTargetPending;
    if (!p || !p.legacy || !p.sid) return false;
    if (get().status !== "online") {
      get().toastMsg("电脑未连接，无法打开会话");
      return false;
    }
    const ok = await get().openSession(p.sid);
    if (!ok) {
      get().toastMsg("未能打开该会话，请先确认电脑和会话是否存在");
      return false;
    }
    try {
      sessionStorage.setItem("hermes.next.fromChat", "1");
    } catch {}
    set({ notificationTargetPending: null, screen: "chat" });
    return true;
  },

  loadPeerGroups: async (q = "", limit) => {
    const st = get();
    const srv = currentServer(st);
    if (!srv) {
      const res: HubPeersResponse = { kind: "unsupported", error: "还没有连接电脑", httpStatus: 0 };
      set({ peerGroups: [], peerState: "unsupported", peerError: res.error, peerErrorCode: "", peerRetryable: false });
      return res;
    }
    const seq = ++peerSeq;
    const k = String(q || "").trim();
    set({ peerState: "loading", peerError: "", peerErrorCode: "", peerRetryable: false, peerCandidates: [] });
    try {
      const r = await apiFetch(srv.url, `/hub/peers/sessions?q=${encodeURIComponent(k)}&limit=${limit ?? (k ? 20 : 4)}`);
      if (seq !== peerSeq) {
        return { kind: "error", error: "已切换电脑，忽略旧响应", errorCode: "", status: "error", retryable: false, httpStatus: r.status };
      }
      let body: any = null;
      try {
        body = await r.json();
      } catch {
        body = null;
      }
      if (seq !== peerSeq) {
        return { kind: "error", error: "已切换电脑，忽略旧响应", errorCode: "", status: "error", retryable: false, httpStatus: r.status };
      }
      const res = normalizeHubPeersResponse(r.status, body);
      if (res.kind === "ok") {
        set({
          peerGroups: res.peers,
          peerState: "ok",
          peerError: "",
          peerErrorCode: "",
          peerRetryable: false,
          peerCandidates: [],
          peerLoadedAt: Date.now(),
        });
      } else if (res.kind === "unsupported") {
        set({ peerGroups: [], peerState: "unsupported", peerError: res.error, peerErrorCode: "", peerRetryable: false, peerCandidates: [] });
      } else if (res.kind === "unauthorized") {
        set({
          peerGroups: [],
          peerState: "unauthorized",
          peerError: res.error || "登录已过期，请重新登录",
          peerErrorCode: res.errorCode || "",
          peerRetryable: false,
          peerCandidates: [],
        });
      } else if (res.kind === "ambiguous") {
        set({
          peerGroups: [],
          peerState: "error",
          peerError: res.error,
          peerErrorCode: res.errorCode,
          peerRetryable: false,
          peerCandidates: res.peers,
        });
      } else {
        set({
          peerGroups: [],
          peerState: "error",
          peerError: res.error,
          peerErrorCode: res.errorCode || "",
          peerRetryable: !!res.retryable,
          peerCandidates: res.candidates || [],
        });
      }
      return res;
    } catch {
      if (seq !== peerSeq) {
        return { kind: "error", error: "已切换电脑，忽略旧响应", errorCode: "", status: "error", retryable: false, httpStatus: 0 };
      }
      const res: HubPeersResponse = {
        kind: "error",
        error: "连不上电脑，未能读取其他电脑会话",
        errorCode: "",
        status: "unreachable",
        retryable: true,
        httpStatus: 0,
      };
      set({ peerGroups: [], peerState: "error", peerError: res.error, peerErrorCode: "", peerRetryable: true, peerCandidates: [] });
      return res;
    }
  },

  selectServer: async (id: string, prevScope?: string) => {
    const st = get();
    const srv = st.servers.find((s) => s.id === id);
    if (!srv) return;
    // 跨源守卫（函数开头判定）：当前页面是 http/https 且目标与页面不同来源时，
    // 绝不在本页取票/新建 HermesRpc；下面只做离线提示并交回统一跨源入口。
    const pageIsWeb = location.protocol === "http:" || location.protocol === "https:";
    const pageOrigin = canonicalOrigin(location.origin);
    const crossOrigin = pageIsWeb && !!pageOrigin && canonicalOrigin(srv.url) !== pageOrigin;
    // 切电脑前把当前会话队列里的待发消息退回旧作用域发件箱，避免切走后丢消息。
    // 调用方（removeServer/upsertServer）在改 servers/currentId 之前算好 oldScope 显式传入，
    // 否则这里会按新名单算出新电脑的 scope，把待发消息推到错误发件箱。
    try {
      if (st.queued && st.queued.length) {
        const pendingScope = pendingOldScopes.get(id);
        const oldScope = prevScope || pendingScope || scopeOf(currentServer(st));
        if (!preserveQueuedToOutbox(st.queued, st.sessionId || "", oldScope)) {
          get().toastMsg("本机未能保存，请保留原文");
        }
      }
    } catch {}
    pendingOldScopes.delete(id);
    setApiProfile(srv.profile);
    setCurrentId(id);
    openSeq++;
    loadSeq++;
    uploadSeq++;
    inboxSeq++;
    peerSeq++;
    inboxInFlight = false;
    implicitSid = "";
    clearDelta();
    clearStopFallback();
    clearTimeout(queueFlushTimer);
    curRevision = null;
    curGeneration = null;
    resetEventTracking();
    clearTombstones();
    let cachedSessions: any[] = [];
    try {
      cachedSessions = readSessionsCache(scopeOf(srv));
    } catch {
      cachedSessions = [];
    }
    set({
      currentId: id,
      status: "connecting",
      sessions: cachedSessions,
      sessionsError: "",
      sessionsLoaded: false,
      sessionId: "",
      messages: [],
      error: "",
      approvals: [],
      pendingInbox: [],
      inboxLoading: false,
      inboxError: "",
      inboxLastAt: 0,
      streaming: false,
      busy: false,
      uploading: false,
      attachments: [],
      queued: [],
      title: "Hermes",
      loadingSession: false,
      cached: false,
      usage: null,
      todos: [],
      slash: [],
      modelOptions: null,
      cronJobs: [],
      cronLoaded: false,
      cronLoading: false,
      cronError: null,
      canonicalClarifyBatch: false,
      peerGroups: [],
      peerState: "idle",
      peerError: "",
      peerErrorCode: "",
      peerRetryable: false,
      peerCandidates: [],
      peerLoadedAt: 0,
    });
    // 按新作用域把发件箱里的 pending 队列恢复到内存（切回原电脑能看到待发，切到新电脑不会串）
    restoreQueuedFromOutbox(scopeOf(srv));

    offEvent?.();
    offStatus?.();
    offRequest?.();
    offCaps?.();
    offEvent = null;
    offStatus = null;
    offRequest = null;
    offCaps = null;
    rpc?.close();
    rpc = null;
    if (crossOrigin) {
      // 跨源不能在本页建连（Hub 跨域限制）：不取票、不 new HermesRpc，按离线错误提示；
      // 尽量交给统一跨源入口（安卓原生 openServer / 整页交接）。
      const msg = "这台电脑与当前页面不是同一来源，请从电脑列表切换";
      set({ status: "offline", error: msg });
      try {
        get().toastMsg(msg);
      } catch {}
      try {
        const m = await import("./lib/serverSwitch");
        await m.switchServer(srv);
      } catch {}
      return;
    }
    const conn = new HermesRpc(srv.url, srv.profile || "default");
    rpc = conn;

    offStatus = conn.onStatus((s) => {
      if (conn !== rpc) return; // 旧连接实例的迟到状态不得改新页面
      const prev = get().status;
      set({ status: s });
      try {
        const n = (window as any).HermesNative;
        if (n && typeof n.setKeepAlive === "function") {
          if (s === "online") n.setKeepAlive(true);
          else if (s === "unauthorized" || s === "idle") n.setKeepAlive(false);
        }
      } catch {}
      if (s === "unauthorized") {
        // 登录过期：整页跳这台电脑的中文登录页，登录后回当前页
        set({ error: "", streaming: false, busy: false });
        redirectLogin();
        return;
      }
      // 断线重连成功：补齐断线期间落下的消息、审批/提问、待办与会话列表（验收项：断网恢复不丢消息）
      if (s === "online" && prev !== "online") {
        const st2 = get();
        maybeFlushOutbox();
        checkPendingNativeSession();
        scheduleSessionsRefresh();
        // 连上/重连后汇总所有活跃会话里等待回答的请求（旧网关不支持时静默记 inboxError）
        void st2.refreshInbox();
        // 新连接的能力声明由 HermesRpc 在 onopen 里发送；批次澄清能力以本次连接的应答为准（先重置再等应答）
        set({ canonicalClarifyBatch: false });
        const sid = st2.sessionId;
        if (sid) {
          const seq = openSeq;
          // 重连前已有的审批（断线期间可能已结束）：以快照为准；await 期间新到的实时卡片要保留
          const baselineIds = new Set((st2.approvals || []).map((a: any) => approvalKey(a)).filter(Boolean));
          (async () => {
            try {
              const snap = await conn.call<any>("session.resume", { session_id: sid }, 15000);
              if (seq !== openSeq || conn !== rpc || get().sessionId !== sid) return;
              applyResumeSnapshot(sid, snap, { source: "reconnect", baselineIds });
            } catch {
              try {
                // 重连 REST 兜底：同样校验连接实例/会话序号/当前会话，迟到结果不得写进新会话
                if (conn !== rpc) return;
                const srv2 = currentServer(get());
                if (!srv2 || srv2.id !== srv.id) return;
                const r = await apiFetch(srv2.url, `/api/sessions/${encodeURIComponent(sid)}/messages`);
                if (!r.ok) return;
                const j = await r.json();
                const cur = get();
                if (seq !== openSeq || conn !== rpc || cur.sessionId !== sid || cur.currentId !== srv.id) return;
                const msgs = parseMessages(j);
                if (msgs.length) set({ messages: msgs, streaming: false });
              } catch {}
            }
          })();
        }
      }
    });

    // 服务端→客户端请求（approval / clarify 等）：用同一个 id 回 result
    offRequest = conn.onRequest(({ id: srqId, method, params }) => {
      const cur = get();
      const psid = String(params?.session_id || "");
      // 别把别的会话的请求塞进当前会话视图（否则会用错误的 session 去应答）
      if (psid && cur.sessionId && psid !== cur.sessionId) return;
      if (isTombstoned(srqId)) return;
      const item: any = {
        id: srqId,
        srq_id: srqId,
        kind: method === "clarify" ? "clarify" : "approval",
        method,
        srq_method: method,
        session_id: psid || cur.sessionId || "",
        params: params || {},
      };
      if (method === "clarify") {
        item.questions = params.questions || [];
        item.answers = params.answers || null;
      } else {
        Object.assign(item, params, { request_id: params.request_id || srqId });
      }
      set({ approvals: [...cur.approvals.filter((a) => a.id !== srqId && a.srq_id !== srqId), item] });
      if (document.visibilityState === "hidden" && notifyPref("ask")) {
        nativeNotify(
          method === "clarify" ? "AgentHub 想问你" : "需要你批准",
          clip(method === "clarify" ? (params.questions || [])[0]?.question || "" : params.description || params.command || params.tool_name || "工具调用", 120),
          psid || cur.sessionId
        );
      }
    });

    // 每次连接（含自动重连）的能力应答：canonical_clarify_batch 以本次连接为准
    offCaps = conn.onCapabilities((cres) => {
      if (!cres || typeof cres !== "object") return;
      set({ canonicalClarifyBatch: !!cres.canonical_clarify_batch });
    });

    offEvent = conn.onEvent((ev) => {
      const st2 = get();
      if (!ev) return;
      const sid = ev.session_id;
      const type: string = ev.type || "";
      const payload = ev.payload || {};
      const sessionScoped =
        type.startsWith("message.") ||
        type.startsWith("tool.") ||
        type.startsWith("reasoning.") ||
        type === "thinking.delta" ||
        type === "approval.pending" ||
        type === "approval.request" ||
        type === "clarify.request" ||
        type === "approval.settled" ||
        type === "clarify.settled" ||
        type === "session.usage" ||
        type === "todo.updated" ||
        type === "session.title";
      // 别把别的会话的事件串进来；没选中会话时也不接会话级事件（除下面显式处理的外）
      if (sessionScoped && sid && st2.sessionId && sid !== st2.sessionId) return;
      if (sessionScoped && !st2.sessionId && type !== "approval.pending") return;

      // 执行代次：任何带 generation 的事件都推进高水位；approval/clarify 事件低于当前代次直接丢弃（旧轮次重放）
      const evGen = eventGenOf(payload, ev);
      if (evGen != null) {
        if (isApprovalEventType(type) && curGeneration != null && evGen < curGeneration) return;
        if (curGeneration == null || evGen > curGeneration) curGeneration = evGen;
      }

      if (type === "message.start") {
        const tid = String(payload.turn_id || "");
        const last = st2.messages[st2.messages.length - 1];
        // 同一 turn 的重放帧（含已完成后再重放）：不再开新气泡
        const dupTurn = hasTurnBeenSeen(tid);
        const dupStreaming = !!(last && last.role === "assistant" && last.streaming && (!tid || last.turn === tid));
        if (dupTurn || dupStreaming) {
          if (tid) markTurnSeen(tid);
        } else {
          if (tid) markTurnSeen(tid);
          clearDelta();
          // 新回复开始：上一轮 stop 的 6s 兜底定时器必须作废，否则会把新回复置成非流式（半截+完整气泡）
          clearStopFallback();
          set({
            streaming: true,
            messages: [
              ...st2.messages,
              {
                id: uid(),
                role: "assistant",
                text: payload.display_text || "",
                streaming: true,
                turn: tid || undefined,
                at: Date.now(),
              },
            ],
          });
        }
      } else if (type === "message.delta") {
        const chunk = payload.text;
        if (chunk == null || chunk === "") {
          // text=null 是分段边界，不做任何事
        } else {
          const list = [...st2.messages];
          let i = list.length - 1;
          while (i >= 0 && !(list[i].role === "assistant" && list[i].streaming)) i--;
          const off = typeof payload.offset === "number" ? payload.offset : null;
          if (i < 0) {
            // 新建流式气泡：作废旧 stop 的兜底定时器（新一轮回复开始）
            clearStopFallback();
            const missingPrefix = off != null && off > 0;
            set({
              streaming: true,
              messages: [
                ...list,
                {
                  id: uid(),
                  role: "assistant",
                  text: "",
                  streaming: true,
                  turn: payload.turn_id || undefined,
                  at: Date.now(),
                  off: off != null ? off + chunk.length : undefined,
                  ...(missingPrefix ? { gap: true } : {}),
                } as any,
              ],
            });
            queueDelta(chunk);
            if (missingPrefix) scheduleResync(sid || st2.sessionId, "delta-missing-prefix");
          } else {
            const m = list[i];
            const haveOff = typeof m.off === "number" ? m.off : null;
            if (off != null && haveOff != null && off < haveOff) {
              // 过期的重放块：丢掉
            } else if (off != null && haveOff != null && off > haveOff) {
              // 缺口（断序/丢帧）：不静默拼接，标记 gap 并触发一次快照重同步；等 message.complete 的完整文本兜底
              list[i] = { ...m, gap: true } as any;
              set({ messages: list, streaming: true });
              scheduleResync(sid || st2.sessionId, "delta-gap");
            } else {
              queueDelta(chunk);
              if (off != null) {
                // 首块就带非零 offset（漏了前缀，如断线后继续流）：先展示已收到的，再触发一次重同步
                const missingPrefix = haveOff == null && off > 0;
                list[i] = { ...m, off: off + chunk.length, ...(missingPrefix ? { gap: true } : {}) } as any;
                set({ messages: list, streaming: true });
                if (missingPrefix) scheduleResync(sid || st2.sessionId, "delta-missing-prefix");
              } else if (!st2.streaming) {
                clearStopFallback();
                set({ streaming: true });
              }
            }
          }
        }
      } else if (type === "message.interim") {
        flushDelta();
        const t = payload.text || "";
        // 同一 turn/segment 的封口帧重放：不算新气泡
        const freshSegment = markInterimSeen(payload.turn_id, payload.segment);
        if (t && !payload.already_streamed && freshSegment) {
          const cur = get();
          const list = [...cur.messages];
          let i = list.length - 1;
          while (i >= 0 && !(list[i].role === "assistant" && list[i].streaming)) i--;
          if (i >= 0) {
            list[i] = { ...list[i], text: list[i].text ? list[i].text + "\n\n" + t : t };
          } else {
            list.push({ id: uid(), role: "assistant", text: t, at: Date.now() });
          }
          set({ messages: list });
        }
      } else if (type === "reasoning.delta" || type === "thinking.delta" || type === "reasoning.available") {
        const t = payload.text || "";
        if (t) {
          const cur = get();
          const list = [...cur.messages];
          let i = list.length - 1;
          while (i >= 0 && !(list[i].role === "assistant" && list[i].streaming)) i--;
          if (i >= 0) {
            list[i] = { ...list[i], reasoning: (list[i].reasoning || "") + t };
          } else {
            list.push({ id: uid(), role: "assistant", text: "", reasoning: t, streaming: true, at: Date.now() });
            set({ streaming: true });
          }
          set({ messages: list });
        }
      } else if (type === "message.complete") {
        clearStopFallback();
        flushDelta();
        const cur = get();
        const list = [...cur.messages];
        let i = list.length - 1;
        while (i >= 0 && !(list[i].role === "assistant" && list[i].streaming)) i--;
        const status = payload.status || "complete";
        const errText =
          status === "complete"
            ? ""
            : String(payload.error || payload.failure_reason || (status === "interrupted" ? "已中断" : "本轮出错"));
        const finalText = payload.text || (i >= 0 ? list[i].text : "");
        // 已完成的 turn 也要记住：之后重放的 message.start（同 turn_id）不得再开气泡
        if (payload.turn_id) markTurnSeen(String(payload.turn_id));
        if (i >= 0 && list[i].turn) markTurnSeen(String(list[i].turn));
        if (i >= 0) {
          list[i] = {
            ...list[i],
            text: finalText || list[i].text,
            streaming: false,
            error: errText || undefined,
            gap: undefined,
          } as any;
          if (payload.reasoning && !list[i].reasoning) list[i] = { ...list[i], reasoning: payload.reasoning };
        } else if (finalText || errText) {
          list.push({ id: uid(), role: "assistant", text: finalText, streaming: false, error: errText || undefined, at: Date.now() });
        }
        set({ messages: list, streaming: false, cached: false, ...(errText ? { error: errText } : {}) });
        cacheCurrentMessages();
        maybeFlushQueued();
        scheduleSessionsRefresh();
        if (document.visibilityState === "hidden" && finalText && notifyPref("done")) {
          nativeNotify(
            "AgentHub",
            String(finalText).replace(/\s+/g, " ").trim().slice(0, 160),
            sid || get().sessionId
          );
        }
      } else if (type === "approval.pending" || type === "approval.request" || type === "approval.requested") {
        // 老后端：payload 可能是单个，也可能是 {approvals:[...]}；新权威线：approval.request 事件带 prompt_id/execution_generation
        const incoming: any[] = payload.approvals || (payload.request_id || payload.prompt_id ? [payload] : []);
        if (incoming.length) {
          const map = new Map<string, any>();
          for (const a of st2.approvals) {
            const k = approvalKey(a);
            if (k) map.set(k, a);
          }
          const accepted: any[] = [];
          for (const a of incoming) {
            const id = a.request_id || a.prompt_id || a.id;
            if (!id) continue;
            const idStr = String(id);
            // 已 settled 的 prompt_id 短时 tombstone：迟到重放不再复活卡片
            if (isTombstoned(idStr) || (a.prompt_id && isTombstoned(String(a.prompt_id)))) continue;
            // 内层代次门禁（外层已拦过一遍）：旧轮次的审批/澄清一律不进 UI
            const itemGen = eventGenOf(a, null);
            if (itemGen != null && curGeneration != null && itemGen < curGeneration) continue;
            if (itemGen != null && (curGeneration == null || itemGen > curGeneration)) curGeneration = itemGen;
            // 无当前会话：老式 approval.pending 按事件自带的 session_id 归属；连 session 都没有则不接纳
            const itemSid = String(a.session_id || sid || st2.sessionId || "");
            if (type === "approval.pending" && !itemSid) continue;
            if (st2.sessionId && itemSid && itemSid !== st2.sessionId) continue;
            map.set(idStr, {
              ...a,
              id: idStr,
              request_id: a.request_id || undefined,
              kind: a.kind || "approval",
              session_id: itemSid,
              execution_generation: itemGen ?? a.execution_generation,
            });
            accepted.push(a);
          }
          if (accepted.length) {
            set({ approvals: Array.from(map.values()) });
            if (document.visibilityState === "hidden" && notifyPref("ask")) {
              const first: any = accepted[0] || {};
              nativeNotify(
                "需要你批准",
                String(first.tool_name || first.pattern_key || first.description || first.command || "工具调用").slice(0, 120),
                sid || st2.sessionId || get().sessionId
              );
            }
            // 告诉后端卡片已上屏，开始它的超时计时（仅老式 request_id 审批）
            for (const a of accepted) {
              if (a.request_id && sid) {
                rpc?.call("approval.received", { session_id: sid, request_id: a.request_id }).catch(() => {});
              }
            }
          }
        }
      } else if (type === "clarify.request") {
        // 权威线（未声明 clarify_batch 时）：clarify 以事件发来，答 clarify.respond
        if (payload.prompt_id) {
          const pid = String(payload.prompt_id);
          if (isTombstoned(pid)) return;
          const itemGen = eventGenOf(payload, null);
          if (itemGen != null && curGeneration != null && itemGen < curGeneration) return;
          if (itemGen != null && (curGeneration == null || itemGen > curGeneration)) curGeneration = itemGen;
          const item: any = {
            id: pid,
            prompt_id: pid,
            execution_generation: itemGen ?? payload.execution_generation,
            kind: "clarify",
            question: payload.question || "",
            choices: payload.choices || [],
            multi_select: !!payload.multi_select,
            timeout_s: payload.timeout_s,
            deadline_at: payload.deadline_at,
            session_id: sid || st2.sessionId,
            questions: [
              {
                qid: "q0",
                question: payload.question || "",
                choices: payload.choices || [],
                multi_select: !!payload.multi_select,
              },
            ],
          };
          set({
            approvals: [
              ...st2.approvals.filter((a) => a.prompt_id !== pid && a.id !== pid),
              item,
            ],
          });
          if (document.visibilityState === "hidden" && notifyPref("ask")) {
            nativeNotify("AgentHub 想问你", String(payload.question || "").slice(0, 120), sid || st2.sessionId);
          }
        }
      } else if (type === "approval.settled" || type === "clarify.settled") {
        const pid = payload.prompt_id || payload.request_id;
        if (pid) {
          // 记 tombstone：之后迟到的同 prompt_id 重放（approval.request/clarify.request）不再复活
          tombstoneSettle(String(pid));
          set({
            approvals: st2.approvals.filter(
              (a) => a.prompt_id !== pid && a.id !== pid && a.srq_id !== pid && a.request_id !== pid
            ),
          });
        }
      } else if (type === "approval.resolved" || type === "approval.timeout") {
        const rid = payload.request_id || payload.id;
        if (rid) tombstoneSettle(String(rid));
        if (rid) set({ approvals: st2.approvals.filter((a) => (a.request_id || a.id) !== rid && a.prompt_id !== rid) });
      } else if (type === "approval.cancelled") {
        const ids: string[] = payload.request_ids || [];
        for (const rid of ids) tombstoneSettle(String(rid));
        set({
          approvals: st2.approvals.filter(
            (a) => !ids.includes(a.request_id || a.id) && !(a.prompt_id && ids.includes(a.prompt_id))
          ),
        });
      } else if (type === "request.cancel") {
        if (payload.id) tombstoneSettle(String(payload.id));
        set({ approvals: st2.approvals.filter((a) => a.srq_id !== payload.id && a.id !== payload.id) });
      } else if (type === "turn.error" || type === "error") {
        // 本轮出错：清掉流式与 busy，并继续派发排队消息，别让输入一直锁着
        clearStopFallback();
        flushDelta();
        const cur = get();
        const list = [...cur.messages];
        for (let i = list.length - 1; i >= 0; i--) {
          if (list[i].role === "assistant" && list[i].streaming) {
            list[i] = { ...list[i], streaming: false };
            break;
          }
        }
        set({
          messages: list,
          streaming: false,
          busy: false,
          error: payload.message || payload.error || "出错了",
        });
        maybeFlushQueued();
      } else if (type === "notice" || type === "status.update") {
        const msg = payload.text || payload.message || "";
        if (msg) set({ error: msg });
      } else if (type === "session.title") {
        if (payload.title) set({ title: payload.title });
      } else if (type === "sessions.changed") {
        scheduleSessionsRefresh();
      } else if (type === "session.usage") {
        // 合并而非整包替换：压缩/切模型/重置后网关可能发只含 prompt_cache_warm_until 等
        // 非指标字段的冷缓存帧，整包替换会把 UsageBar 清空；保留旧用量，只覆写 payload.usage 与有效字段
        const prev: any = st2.usage && typeof st2.usage === "object" ? st2.usage : null;
        const incomingUsage =
          payload.usage && typeof payload.usage === "object" && !Array.isArray(payload.usage)
            ? payload.usage
            : null;
        const metricKeys = [
          "context_percent",
          "context_max",
          "context_used",
          "context_window",
          "avg_tps",
          "model",
          "cost_usd",
          "total_tokens",
          "prompt_tokens",
          "completion_tokens",
        ];
        const hasMetrics =
          (!!incomingUsage && Object.keys(incomingUsage).length > 0) || metricKeys.some((k) => payload[k] != null);
        if (!hasMetrics) {
          // 冷缓存帧：仅更新暖机时间等非指标字段，保留原 usage，避免用量条闪没
          const next: any = prev ? { ...prev } : {};
          if (payload.prompt_cache_warm_until !== undefined)
            next.prompt_cache_warm_until = payload.prompt_cache_warm_until;
          set({ usage: Object.keys(next).length ? next : prev });
        } else {
          const next: any = { ...(prev || {}) };
          for (const [k, v] of Object.entries(payload)) {
            if (v === undefined || v === null) continue;
            if (k === "usage" && v && typeof v === "object" && !Array.isArray(v)) {
              next.usage = {
                ...(prev && prev.usage && typeof prev.usage === "object" ? prev.usage : {}),
                ...(v as any),
              };
            } else if (
              v &&
              typeof v === "object" &&
              !Array.isArray(v) &&
              prev &&
              prev[k] &&
              typeof prev[k] === "object" &&
              !Array.isArray(prev[k])
            ) {
              next[k] = { ...prev[k], ...(v as any) };
            } else {
              next[k] = v;
            }
          }
          // 旧帧是嵌套 { usage: {...} }、新帧是扁平指标时，把扁平指标并进嵌套，避免 App 端优先读旧嵌套值
          if (!incomingUsage && prev && prev.usage && typeof prev.usage === "object") {
            const flat: any = {};
            for (const k of metricKeys) if (payload[k] != null) flat[k] = payload[k];
            if (Object.keys(flat).length) next.usage = { ...prev.usage, ...flat };
          }
          set({ usage: next });
        }
      } else if (type === "todo.updated") {
        // revision 门禁：比当前高水位更旧的 todo 帧不再回写（重连快照刷新后不被旧事件覆盖）
        const revRaw = payload.revision != null ? payload.revision : payload.todo_state?.revision;
        const rev = Number(revRaw);
        const hasRev = revRaw != null && Number.isFinite(rev);
        if (hasRev && curTodoRev != null && rev < curTodoRev) {
          // 旧事件：丢弃
        } else {
          if (hasRev) curTodoRev = curTodoRev == null ? rev : Math.max(curTodoRev, rev);
          if (Array.isArray(payload.todos)) set({ todos: payload.todos });
          else if (payload.todo_state && Array.isArray(payload.todo_state.todos)) set({ todos: payload.todo_state.todos });
        }
      } else if (type === "session.reclaimed") {
        if (st2.sessionId) get().openSession(st2.sessionId).catch(() => {});
      } else if (
        type === "tool.start" ||
        type === "tool.progress" ||
        type === "tool.complete" ||
        type === "tool.failed"
      ) {
        // 工具卡片：按 tool_id 增/改，一条 assistant 消息可挂多个工具
        // 字段以 tui_gateway/contracts/events.py 为准：tool_id / name / args / args_text /
        // preview / summary / result_text / duration_s / percent / message
        const list = [...st2.messages];
        let idx = list.length - 1;
        while (idx >= 0 && list[idx].role !== "assistant") idx--;
        if (idx < 0) {
          list.push({ id: uid(), role: "assistant", text: "", tools: [], at: Date.now() });
          idx = list.length - 1;
        }
        const base = list[idx];
        const tools = [...(base.tools || [])];
        const tid = String(payload.tool_id || payload.id || payload.name || "tool");
        const name = String(payload.name || payload.tool || "工具");
        let ti = tools.findIndex((t) => t.id === tid);
        if (ti < 0) {
          tools.push({ id: tid, name, status: "running" });
          ti = tools.length - 1;
        }
        const cur = { ...tools[ti], name: name || tools[ti].name };
        if (type === "tool.start") {
          cur.status = "running";
          const a = payload.args_text || (payload.args ? JSON.stringify(payload.args) : "");
          if (a) cur.detail = clip(a);
          else if (payload.preview) cur.detail = clip(payload.preview);
        } else if (type === "tool.progress") {
          const pct =
            payload.percent != null
              ? ` ${payload.percent}%`
              : payload.progress != null && payload.total
              ? ` ${Math.round((payload.progress / payload.total) * 100)}%`
              : "";
          if (payload.message || pct) cur.detail = clip((payload.message || "") + pct);
        } else if (type === "tool.complete") {
          cur.status = "done";
          if (payload.summary || payload.result_text) cur.detail = clip(payload.summary || payload.result_text);
          if (payload.duration_s != null) cur.dur = Number(payload.duration_s).toFixed(1) + "s";
          if (Array.isArray(payload.todos) && payload.todos.length) set({ todos: payload.todos });
        } else if (type === "tool.failed") {
          cur.status = "error";
          if (payload.error || payload.message) cur.detail = clip(payload.error || payload.message);
        }
        tools[ti] = cur;
        list[idx] = { ...base, tools };
        set({ messages: list });
      }
    });

    try {
      await conn.open();
      if (conn !== rpc) return; // 等待取票/建连期间已切到别的电脑：旧连接不得继续改新页面
      // 能力声明（client.capabilities）已移到 HermesRpc 的每次 WS onopen 里：首连与自动重连都会各发一次，
      // 应答通过 onCapabilities 回到 canonicalClarifyBatch（见上面的 offCaps 注册）
      get().loadSlashCatalog();
      await get().loadSessions();
    } catch (e: any) {
      if (conn !== rpc) return;
      if (e?.code === "unauthorized") return; // onStatus 已接管（跳登录）
      if (e?.code === "forbidden") {
        // 403 来源/策略拒绝：显示错误但不跳登录、不自动重连，避免循环
        set({ error: e?.message || "这台电脑的登录入口没开放（来源或策略被拒绝）", status: "offline" });
        return;
      }
      set({ error: e?.message || "连不上这台电脑", status: "offline" });
      conn.retryNow();
    }
  },

  upsertServer: (s) => {
    const cur = get();
    const prev = cur.servers.find((x) => x.id === s.id);
    const list = [...cur.servers];
    const i = list.findIndex((x) => x.id === s.id);
    const clean = { ...s, url: normalizeBase(s.url) };
    if (i >= 0) list[i] = clean;
    else list.push(clean);
    const wasCurrent = !!cur.currentId && cur.currentId === s.id;
    const prevScope = wasCurrent && prev ? scopeOf(prev) : "";
    const nextScope = scopeOf(clean);
    // 当前电脑换 profile：在改动 servers 之前记下旧作用域，
    // 供调用方随后 selectServer 时把待发队列退回旧发件箱；reload 路径也先落盘避免丢消息
    if (wasCurrent && prevScope && prevScope !== nextScope) {
      pendingOldScopes.set(clean.id, prevScope);
      try {
        if (cur.queued && cur.queued.length) {
          if (!preserveQueuedToOutbox(cur.queued, cur.sessionId || "", prevScope)) {
            get().toastMsg("本机未能保存，请保留原文");
          }
        }
      } catch {}
    }
    saveServers(list);
    const curValid = !!cur.currentId && cur.servers.some((x) => x.id === cur.currentId);
    if (!curValid) {
      // currentId 为空或已失效（首次添加 / 删空后新增）：明确选中新 server
      const oldScope = cur.currentId ? (prevScope || scopeOf(currentServer(cur))) : "default";
      set({ servers: list });
      void get()
        .selectServer(clean.id, oldScope)
        .catch((e: any) => set({ status: "offline", error: e?.message || "连接失败，请重试" }));
      return;
    }
    set({ servers: list });
    if (wasCurrent) {
      // 只同步 RESTProfile；是否重连由调用方明确决定（ServersScreen.saveEdit 会 await selectServer）
      setApiProfile(clean.profile);
    }
  },

  removeServer: (id) => {
    const cur = get();
    const wasCurrent = cur.currentId === id;
    const oldSrv = cur.servers.find((s) => s.id === id) || (wasCurrent ? currentServer(cur) : undefined);
    const oldScope = oldSrv ? scopeOf(oldSrv) : "default";
    const list = cur.servers.filter((s) => s.id !== id);
    // 原生壳：删除电脑后吊销其来源授权（若仍有同来源的其他条目则保留，避免误伤其它 Profile）
    const oldOrigin = oldSrv ? canonicalOrigin(oldSrv.url) : "";
    const stillSameOrigin = !!oldOrigin && list.some((x) => canonicalOrigin(x.url) === oldOrigin);
    const revokeDeleted = () => {
      if (oldSrv && oldOrigin && !stillSameOrigin) revokeServer(oldSrv.url);
    };
    saveServers(list);
    if (!wasCurrent) {
      set({ servers: list });
      revokeDeleted();
      return;
    }
    const next = list[0]?.id || "";
    if (next) {
      set({ servers: list });
      // 显式传入改动前的 oldScope，避免 selectServer 按新名单算成新电脑的 scope；
      // 等切机/交接完成后再吊销旧来源（不能抢在原生 openServer 之前）
      void get()
        .selectServer(next, oldScope)
        .catch((e: any) => set({ status: "offline", error: e?.message || "连接失败，请重试" }))
        .finally(() => revokeDeleted());
      return;
    }
    // 删除当前且没有下一台：待发消息留到旧作用域发件箱，清空当前电脑并断开连接
    try {
      if (cur.queued && cur.queued.length) {
        if (!preserveQueuedToOutbox(cur.queued, cur.sessionId || "", oldScope)) {
          get().toastMsg("本机未能保存，请保留原文");
        }
      }
    } catch {}
    revokeDeleted();
    setCurrentId("");
    pendingOldScopes.clear();
    openSeq++;
    loadSeq++;
    uploadSeq++;
    inboxSeq++;
    inboxInFlight = false;
    implicitSid = "";
    clearDelta();
    clearStopFallback();
    clearTimeout(queueFlushTimer);
    curRevision = null;
    curGeneration = null;
    resetEventTracking();
    clearTombstones();
    offEvent?.();
    offStatus?.();
    offRequest?.();
    offCaps?.();
    offEvent = null;
    offStatus = null;
    offRequest = null;
    rpc?.close();
    rpc = null;
    set({
      servers: list,
      currentId: "",
      status: "idle",
      sessions: [],
      sessionId: "",
      messages: [],
      error: "",
      approvals: [],
      pendingInbox: [],
      inboxLoading: false,
      inboxError: "",
      inboxLastAt: 0,
      streaming: false,
      busy: false,
      uploading: false,
      attachments: [],
      queued: [],
      title: "Hermes",
      loadingSession: false,
      cached: false,
      usage: null,
      todos: [],
      slash: [],
      modelOptions: null,
      cronJobs: [],
      cronLoaded: false,
      cronLoading: false,
      cronError: null,
      canonicalClarifyBatch: false,
    });
  },

  setScreen: (screen) => set({ screen, drawer: false }),
  setDrawer: (drawer) => set({ drawer }),
  setDraftIncoming: (t) => set({ draftIncoming: t }),
  setPendingShare: (p) =>
    set({ pendingShare: p ? { shareId: String(p.shareId || ""), text: String(p.text || ""), at: Date.now() } : null }),
  setPrefill: (t) => set({ prefill: t }),

  transcribeAudio: async (dataUrl, mime) => {
    const srv = currentServer(get());
    if (!srv) return { ok: false, error: "没有当前电脑" };
    try {
      const r = await apiFetch(
        srv.url,
        `/api/audio/transcribe?profile=${encodeURIComponent((srv.profile || "default").trim() || "default")}`,
        {
          method: "POST",
          body: JSON.stringify({ data_url: dataUrl, mime_type: mime || "audio/webm" }),
        }
      );
      const j: any = await r.json().catch(() => ({}));
      if (!r.ok) {
        const d = typeof j?.detail === "string" ? j.detail : `HTTP ${r.status}`;
        return { ok: false, error: String(d).slice(0, 120) };
      }
      return { ok: true, transcript: String(j?.transcript || "").trim() };
    } catch {
      return { ok: false, error: "连不上" };
    }
  },

  loadSessions: async () => {
    const st = get();
    const srv = currentServer(st);
    if (!srv) return "ignored";
    const seq = ++loadSeq;
    const ctl = new AbortController();
    const timer = window.setTimeout(() => ctl.abort(), 12000);
    try {
      const r = await apiFetch(srv.url, "/api/sessions?limit=100&order=recent&exclude_sources=cron", { signal: ctl.signal });
      if (seq !== loadSeq) return "ignored";
      if (r.status === 401) {
        redirectLogin();
        return "ignored";
      }
      if (!r.ok) {
        if (seq === loadSeq) {
          set({ sessionsError: r.status >= 500 ? `会话列表加载失败（服务器 ${r.status}），请重试` : `会话列表加载失败（${r.status}），请重试` });
        }
        return "failed";
      }
      const j = await r.json();
      if (seq !== loadSeq) return "ignored";
      const list = (j.sessions || []).filter((s: any) => s.source !== "cron");
      set({ sessions: list, sessionsError: "", sessionsLoaded: true });
      writeSessionsCache(list);
      return "ok";
    } catch (e: any) {
      if (seq === loadSeq) {
        set({ sessionsError: e?.name === "AbortError" ? "会话列表加载超时，请检查网络后重试" : "会话列表加载失败，请检查网络后重试" });
      }
      return "failed";
    } finally {
      window.clearTimeout(timer);
    }
  },

  openSession: async (id) => {
    const st = get();
    const srv = currentServer(st);
    if (!srv) return false;
    const seq = ++openSeq;
    uploadSeq++;
    implicitSid = "";
    const meta = st.sessions.find((s) => s.id === id);
    // 切到别的会话必须清掉旧会话的 usage/todos；同一会话内刷新（压缩/回退/重连）保留，避免用量条/待办闪没
    const sameSession = st.sessionId === id;
    const cachedMsgs = readMsgsCache(id, scopeOf(srv));
    const seeded = !!(cachedMsgs && cachedMsgs.messages && cachedMsgs.messages.length);
    clearDelta();
    clearStopFallback();
    resetEventTracking();
    curRevision = null;
    curGeneration = null;
    if (!sameSession) clearTombstones();
    set({
      sessionId: id,
      title: meta?.title || meta?.summary || cachedMsgs?.title || "对话",
      messages: seeded ? cachedMsgs!.messages : [],
      error: "",
      approvals: [],
      streaming: false,
      busy: false,
      loadingSession: !seeded,
      cached: seeded,
      // 切会话清空未发送的附件，避免把会话 A 选的文件带到会话 B 误发
      attachments: [],
      uploading: false,
      // 切会话清空上一个会话的用量与待办（resume 快照不含 usage，旧订阅事件也已被 session_id 过滤）
      usage: sameSession ? st.usage : null,
      todos: sameSession ? st.todos : [],
    });
    try {
      // 首选 session.resume：拿快照 + prompts/open_requests + revision/execution_generation（冷会话也能续聊）
      if (rpc) {
        try {
          const snap = await rpc.call<any>("session.resume", { session_id: id }, 20000);
          if (seq !== openSeq) return false;
          // await 期间的实时审批/提问不属于 baseline（上面已清空 approvals）：快照合并时保留，不被无条件覆盖
          applyResumeSnapshot(id, snap, { source: "open", baselineIds: new Set<string>() });
          window.setTimeout(() => {
            flushOutbox();
            maybeFlushQueued();
          }, 600);
          return true;
        } catch (e: any) {
          if (seq !== openSeq) return false;
          // 旧后端没有 session.resume：走 REST
        }
      }
      const ctl = new AbortController();
      const timer = window.setTimeout(() => ctl.abort(), 10000);
      let r: Response;
      try {
        r = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(id)}/messages`, { signal: ctl.signal });
      } finally {
        window.clearTimeout(timer);
      }
      if (seq !== openSeq) return false;
      if (r.status === 401) {
        redirectLogin();
        return false;
      }
      if (r.ok) {
        const j = await r.json();
        const msgs = parseMessages(j);
        if (seq === openSeq) {
          set({ messages: msgs, cached: false });
          writeMsgsCache(id, get().title, msgs);
          window.setTimeout(() => {
            flushOutbox();
            maybeFlushQueued();
          }, 600);
          return true;
        }
        return false;
      }
      if (seq === openSeq) {
        set({ error: r.status >= 500 ? `会话载入失败（服务器 ${r.status}），请重试` : `会话载入失败（${r.status}），请重试` });
      }
      return false;
    } catch (e: any) {
      if (seq === openSeq) {
        const msg = e?.name === "AbortError" ? "会话加载超时，请检查网络后重试" : e?.message || "打开会话失败，请重试";
        set({ error: msg });
      }
      return false;
    } finally {
      if (seq === openSeq) set({ loadingSession: false });
    }
  },

  openSessionForShare: async (id) => {
    const p = get().openSession(id);
    // openSession 会在首个 await 之前同步执行 `++openSeq`，这里立刻取到的就是本次请求序号；
    // 分享面板据此判断等待期间是否被切机/换会话/第二次分享打断
    const seq = openSeq;
    const ok = await p;
    return { ok, seq };
  },

  newChat: () => {
    openSeq++;
    uploadSeq++;
    implicitSid = "";
    clearDelta();
    clearStopFallback();
    resetEventTracking();
    clearTombstones();
    curRevision = null;
    curGeneration = null;
    set({
      sessionId: "",
      title: "Hermes",
      messages: [],
      error: "",
      approvals: [],
      streaming: false,
      busy: false,
      loadingSession: false,
      cached: false,
      attachments: [],
      uploading: false,
      usage: null,
      todos: [],
    });
  },

  sendWithResult: async (
    text: string,
    opts?: {
      noUserEcho?: boolean;
      submissionId?: string;
      attachments?: { name: string; ref: string; path?: string; mime?: string }[];
    }
  ): Promise<SendOutcome> => {
    const st = get();
    const raw = text.trim();
    // 显式传入 attachments（重试/发件箱/队列重发）时以它为准；没传（"attachments" 不在 opts 里）才用输入框里的附件
    const explicitAtts = !!(opts && Object.prototype.hasOwnProperty.call(opts, "attachments"));
    const attSource = explicitAtts ? opts?.attachments || [] : st.attachments;
    if ((!raw && !attSource.length) || st.busy || st.streaming) {
      return { ok: false, delivered: false, keptInOutbox: false, error: "消息为空或正在处理中，未发送" };
    }
    // 稳定幂等键：首次发送前生成，随消息/发件箱持久化；send/retrySend/flushOutbox/失败重试都复用它
    const submissionId = String(opts?.submissionId || uid());
    // 同一 submission_id 已在本页发送中（queue flush 与手动重试并发）：不再重复发，提示后返回
    if (outboxInFlight.has(submissionId)) {
      get().toastMsg("这条消息正在发送中，请稍候");
      return { ok: false, delivered: false, keptInOutbox: false, error: "这条消息正在发送中，请稍候" };
    }
    // 新一轮发送开始：递增停止代次并清掉上一轮 stop 的 6s 兜底定时器
    stopEpoch++;
    clearStopFallback();
    // 斜杠命令：先走 command.dispatch（/new /stop 本地处理）
    if (raw.startsWith("/") && !raw.includes("\n") && !attSource.length) {
      // 斜杠命令（尤其 /compress）失败不能让异常逃出 send：队列自动重发/重试调用方常是 void send(...)
      try {
        const handled = await get().runSlash(raw);
        if (handled) {
          // 斜杠命令已处理：若它来自排队项，删掉对应的待发占位，避免刷新后重复执行
          if (opts?.submissionId) {
            if (!dropOutbox(get().sessionId || "", raw, scopeOf(currentServer(get())), opts.submissionId)) {
              get().toastMsg("本机未能保存，请保留原文");
            }
            if (get().queued.some((q) => q.id === opts.submissionId)) {
              set({ queued: get().queued.filter((q) => q.id !== opts.submissionId) });
            }
          }
          return { ok: true, delivered: true, keptInOutbox: false };
        }
      } catch (e: any) {
        const msg = e?.message || "命令执行失败";
        set({ error: msg });
        get().toastMsg(msg);
        return { ok: false, delivered: false, keptInOutbox: false, error: msg };
      }
    }
    const atts = attSource.map((a) => ({
      name: a.name,
      ref: a.ref,
      path: a.path || "",
      mime: a.mime || "application/octet-stream",
    }));
    const refs = attSource.map((a) => a.ref).join("\n");
    const payload = refs ? refs + "\n\n" + raw : raw;
    const shown = raw || attSource.map((a) => `📎 ${a.name}`).join("\n");
    const names = attSource.map((a) => a.name);
    const mid = uid();
    const seq = openSeq;
    const startSid = st.sessionId || "";
    const scope = scopeOf(currentServer(st));
    // 这条 submission_id 是否本来就是「回执不明」记录（发件箱重发）：失败后必须保持 unknown，不能自动升级成待发
    const wasUnknown = outboxItemOf(scope, submissionId)?.status === "unknown";
    set({
      busy: true,
      error: "",
      messages: opts?.noUserEcho
        ? st.messages
        : [
            ...st.messages,
            {
              id: mid,
              role: "user",
              text: shown,
              atts: names.length ? names : undefined,
              // 失败重试要原样重发附件：把附件元数据与幂等键挂在消息上（缓存只存 raw/atts，重载后走发件箱）
              attsMeta: atts.length ? atts : undefined,
              raw,
              submission_id: submissionId,
              at: Date.now(),
              fresh: true,
            } as any,
          ],
      streaming: true,
      attachments: explicitAtts ? st.attachments : [],
    });
    // 先落盘再发送：进程若在发送途中被杀，下次启动能从发件箱看到它（sending → 回执不明，不自动重放）
    if (raw || atts.length) {
      try {
        pushOutbox(startSid, raw, scope, {
          id: submissionId,
          attachments: atts.length ? atts : undefined,
          // 回执不明记录重发途中仍保持 unknown：即使回执后删除或换键写盘失败，也不会降级成 sending 从待核对列表消失
          status: wasUnknown ? "unknown" : "sending",
          throwOnFail: true,
        });
        outboxInFlight.add(submissionId);
      } catch (e: any) {
        const keepAtts = explicitAtts ? get().attachments : st.attachments;
        set({
          busy: false,
          streaming: false,
          error: e?.message || "待发箱写入失败，消息没有发出",
          messages: opts?.noUserEcho ? get().messages : get().messages.filter((m: any) => m.id !== mid),
          // 写入失败必须把已从输入框清掉的附件恢复，原文由调用方保留
          attachments: keepAtts,
        });
        get().toastMsg("本机未能保存，请保留原文（本机存储不可用或发件箱已满），消息未发出");
        return { ok: false, delivered: false, keptInOutbox: false, error: "本机未能保存，请保留原文（本机存储不可用或发件箱已满），消息未发出" };
      }
    }
    let sid = startSid;
    let createdSession = false;
    try {
      if (!rpc || get().status !== "online") {
        throw new Error(get().status === "connecting" ? "正在连接中，已存入待发" : "未连接，已存入待发");
      }
      const conn = rpc;
      if (!sid) {
        const r = await conn.call<{ session_id: string }>("session.create", {
          source: "tool",
          profile: currentServer(get())?.profile || "default",
        });
        sid = r.session_id;
        createdSession = true;
        // 新建会话成功：空 sid 的排队消息改绑到新会话；发件箱只迁移本轮已证实关联的 submission_id，
        // 其它空 SID 项（例如上一个新会话留下的回执不明消息）保持原样，留给用户核对，不能误归到新会话。
        bindQueuedSid(sid);
        if (!migrateEmptyOutbox(sid, scope, [submissionId])) {
          get().toastMsg("本机未能保存，请保留原文");
        }
        const stillHere = seq === openSeq && !get().sessionId;
        if (stillHere) {
          markImplicitSid(sid);
          set({ sessionId: sid });
          maybeFlushQueued();
        }
        // 否则：await 期间用户已切到别的会话/新对话/电脑，消息仍落到新建会话，但不劫持当前界面
      }
      const withPath = atts.filter((a) => a.path);
      let submitted = false;
      if (withPath.length) {
        // 新契约：附件随 prompt.submit 走 attachments（path + mime）
        try {
          const res = await conn.call<any>("prompt.submit", {
            session_id: sid,
            text: raw,
            submission_id: submissionId,
            ...(st.canonicalClarifyBatch ? { clarify_batch: true } : {}),
            attachments: withPath.map((a) => ({ path: a.path, mime: a.mime })),
          });
          noteGeneration(res?.execution_generation);
          submitted = true;
        } catch (e: any) {
          // 只有「老后端不认 attachments」这种参数级拒绝才回退 @file: 文本引用；
          // 断线/超时等真实失败必须原样抛出 → 携带附件与同一 submission_id 落发件箱
          if (!isAttachmentUnsupportedError(e)) throw e;
        }
      }
      if (!submitted) {
        const res = await conn.call<any>("prompt.submit", {
          session_id: sid,
          text: payload,
          submission_id: submissionId,
          ...(st.canonicalClarifyBatch ? { clarify_batch: true } : {}),
        });
        noteGeneration(res?.execution_generation);
      }
      let deliveredKept = false;
      let deliveredLeftStatus: OutboxItem["status"] | undefined;
      if (!dropOutbox(sid || "", raw, scope, submissionId)) {
        // 回执已收到但本机删除失败：把已有记录恢复为 unknown，留在待核对列表供用户处理，不能让它停在 sending 消失
        deliveredKept = !!outboxItemOf(scope, submissionId);
        const restored = restoreOutboxUnknown(scope, submissionId);
        deliveredLeftStatus = outboxItemOf(scope, submissionId)?.status;
        get().toastMsg(
          restored
            ? "消息已发出，但本机未能清除待核对记录；已留在「待办 → 发件箱」待核对，请稍后核对或标记已收到"
            : deliveredKept
              ? "消息已发出，但本机未能清除待核对记录且状态未能写回；请稍后刷新并在「待办 → 发件箱」核对回执"
              : "消息已发出，但本机未能确认清除待发记录；请稍后到「待办 → 发件箱」核对回执"
        );
      }
      // 成功即从内存队列按 submission_id 移除同一项，避免残留在 queued 里被再次重发
      if (get().queued.some((q) => q.id === submissionId)) {
        set({ queued: get().queued.filter((q) => q.id !== submissionId) });
      }
      const stillViewing = seq === openSeq && (get().sessionId || "") === (sid || "");
      if (!stillViewing) {
        get().toastMsg(
          createdSession ? "已在新会话发送，可在会话列表查看" : "消息已发送到原会话，可在会话列表查看"
        );
        scheduleSessionsRefresh();
      }
      return {
        ok: true,
        delivered: true,
        keptInOutbox: deliveredKept,
        ...(deliveredKept
          ? { outboxId: submissionId, ...(deliveredLeftStatus ? { outboxStatus: deliveredLeftStatus } : {}) }
          : {}),
      };
    } catch (e: any) {
      const msg = e?.message || "发送失败";
      const sameView = seq === openSeq;
      // 幂等键：只有服务端明确非幂等拒绝才换新 id；其余失败（断线/超时/未连接）重试一律复用同一个 submission_id
      let idToKeep = submissionId;
      if (isNonIdempotentRejection(e)) idToKeep = uid();
      if (sameView) {
        set({
          error: msg,
          streaming: false,
          messages: get().messages.map((m: any) =>
            m.id === mid ? { ...m, failed: true, submission_id: idToKeep } : m
          ) as any,
        });
        cacheCurrentMessages();
      }
      // 文本或附件任一存在都落发件箱（保留附件元数据 + 稳定幂等键），后续 flushOutbox/retrySend 复用同一 id。
      // 只有写盘成功才提示「已存入待发箱」，否则明确告知未保存，绝不把未持久化当成功。
      const hasContent = !!(raw || atts.length);
      let keptInOutbox = false;
      let keptUnknown = false;
      let keptId = "";
      let keptStatus: OutboxItem["status"] | undefined;
      let outcomeError = "本机未能保存，请保留原文（发件箱已满或存储不可用）";
      if (hasContent) {
        // 回执不明的记录（发件箱重发）失败后保持 unknown，不能变成会自动重试的 pending；
        // 只有换过新键（旧记录不属于这条新提交）或普通新发送才写成 pending。
        const failStatus: OutboxItem["status"] = wasUnknown && idToKeep === submissionId ? "unknown" : "pending";
        // 先持久化目标记录（换键时是新 id），确认成功后才删除旧 id 的 sending 占位；写失败时旧记录保持不动
        const savedId = pushOutbox(sid || "", raw, scope, { id: idToKeep, attachments: atts.length ? atts : undefined, status: failStatus });
        keptInOutbox = !!savedId;
        if (keptInOutbox) {
          keptUnknown = failStatus === "unknown";
          keptId = savedId;
          keptStatus = failStatus;
          outcomeError = keptUnknown ? "未收到电脑的提交回执，记录仍在发件箱待核对" : msg;
          if (keptUnknown && sameView) set({ error: outcomeError });
          if (idToKeep !== submissionId) {
            // 新记录已确认落盘，再清旧 id 的发送占位；删除失败必须提示，不能静默留下孤儿
            if (!dropOutbox("", "", scope, submissionId)) {
              const oldBack = restoreOutboxUnknown(scope, submissionId);
              get().toastMsg(
                oldBack
                  ? "新的待发记录已保存，旧的发送占位未能清除；已留在「待办 → 发件箱」待核对"
                  : "新的待发记录已保存，但旧的发送占位未能清除；请稍后刷新并在「待办 → 发件箱」核对"
              );
            }
          }
          if (!sameView) get().toastMsg(keptUnknown ? outcomeError : msg + "（已存入待发箱）");
        } else {
          // 换键写新失败（发件箱满/存储不可用）：若旧记录原本是 unknown，必须恢复为 unknown 留在待核对列表，
          // 不能停在 sending 从列表消失；旧记录与条数保持不动。
          const restoredOld = wasUnknown ? restoreOutboxUnknown(scope, submissionId) : false;
          if (restoredOld) {
            keptInOutbox = true;
            keptUnknown = true;
            keptId = submissionId;
            keptStatus = "unknown";
            outcomeError = "未收到电脑的提交回执，记录仍在发件箱待核对";
            if (sameView) set({ error: outcomeError });
            if (!sameView) get().toastMsg(outcomeError);
          } else {
            // 发件箱已满或本机存储不可用：失败气泡/当前输入仍需保留原文与附件；旧记录（若存在）保持不动
            if (sameView) {
              const curAtts = get().attachments;
              set({
                error: "本机未能保存，请保留原文",
                ...(curAtts.length ? {} : { attachments: atts as any }),
              });
            }
            get().toastMsg("本机未能保存，请保留原文（发件箱已满或存储不可用）");
          }
        }
      }
      return {
        ok: keptInOutbox,
        delivered: false,
        keptInOutbox,
        ...(keptUnknown ? { keptUnknown: true } : {}),
        ...(keptId ? { outboxId: keptId, ...(keptStatus ? { outboxStatus: keptStatus } : {}) } : {}),
        error: outcomeError,
      };
    } finally {
      outboxInFlight.delete(submissionId);
      // 界面代际变了说明当前忙碌状态属于新界面的新操作，不能在这里清掉
      if (seq === openSeq) {
        set({ busy: false });
        maybeFlushQueued();
      }
    }
  },

  send: async (text, opts) => (await get().sendWithResult(text, opts)).ok,

  retrySend: async (id: string) => {
    const st = get();
    if (st.busy || st.streaming) {
      st.toastMsg("本轮还在处理，稍后再重试");
      return;
    }
    const m = st.messages.find((x) => x.id === id);
    if (!m || m.role !== "user" || !m.failed) return;
    const raw = String((m as any).raw ?? m.text ?? "").trim();
    const meta = Array.isArray((m as any).attsMeta) ? ((m as any).attsMeta as any[]) : [];
    if (!raw && !meta.length) {
      st.toastMsg("这条消息无法原样重发，请重新输入");
      return;
    }
    // 重试复用原消息的稳定 submission_id（服务端按它幂等去重），附件元数据一并带上
    const submissionId = String((m as any).submission_id || uid());
    // 同一 id 已在发送中（queue flush 并发）：不重复发送，避免 queue 与 retry 同时发
    if (outboxInFlight.has(submissionId)) {
      st.toastMsg("这条消息正在发送中，请稍候");
      return;
    }
    // 发送前先从队列移除同一 submission_id，防止排队通道再把它当新消息重发
    const queuedBefore = get().queued.find((q) => q.id === submissionId);
    if (queuedBefore) {
      set({ queued: get().queued.filter((q) => q.id !== submissionId) });
    }
    // 不先删除旧失败气泡：只有 send 确认收到回执或已落盘待发后才替换；
    // 发件箱满/存储不可用时保留原文气泡，绝不丢正文。
    const beforeIds = new Set(get().messages.map((x: any) => x.id));
    set({ error: "" });
    let res: SendOutcome;
    try {
      res = await get().sendWithResult(raw, { submissionId, attachments: meta });
    } catch (e: any) {
      if (queuedBefore && !get().queued.some((q) => q.id === queuedBefore.id)) {
        set({ queued: [queuedBefore, ...get().queued] });
      }
      get().toastMsg(e?.message || "重试失败");
      return;
    }
    const cur = get();
    if (res.ok) {
      // send 本轮的新气泡已代表这条消息（成功 / 已落盘待发失败气泡）：移除旧失败气泡
      if (cur.messages.some((x: any) => x.id === id)) {
        set({ messages: cur.messages.filter((x: any) => x.id !== id) });
      }
      if (!res.delivered && res.keptInOutbox) {
        get().toastMsg(
          res.keptUnknown
            ? "未收到电脑的提交回执，记录仍在发件箱待核对"
            : "未收到电脑的提交回执，已保存到待发（稍后会自动重试或到发件箱核对）"
        );
      }
      return;
    }
    // 未发出且未落盘：保留原失败气泡，清理 send 本轮新生成的失败气泡避免重复
    const fresh = cur.messages.filter((x: any) => !beforeIds.has(x.id));
    let newSub = "";
    if (fresh.length) {
      const freshUser = fresh.find((x: any) => x.role === "user" && (x as any).submission_id);
      newSub = freshUser ? String((freshUser as any).submission_id) : "";
      set({
        messages: cur.messages
          .filter((x: any) => beforeIds.has(x.id))
          .map((x: any) => (x.id === id && newSub ? { ...x, submission_id: newSub } : x)),
      });
    }
    if (queuedBefore) {
      const restoreId = newSub || submissionId;
      if (!get().queued.some((q) => q.id === restoreId)) {
        set({ queued: [{ ...queuedBefore, id: restoreId }, ...get().queued] });
      }
    }
    get().toastMsg((res.error ? res.error + "；" : "") + "原文已保留，可稍后重试");
  },

  enqueueMessage: (text) => {
    const t = String(text || "").trim();
    if (!t) return false;
    const st = get();
    const sid = st.sessionId || "";
    const scope = scopeOf(currentServer(st));
    const id = uid();
    // 排队项先落盘为发件箱 pending（id 即 submission_id）：存储拒写时不入队、不清输入框
    try {
      pushOutbox(sid, t, scope, { id, status: "pending", throwOnFail: true });
    } catch (e: any) {
      st.toastMsg(e?.message || "本机存储不可用，未加入排队，原文已保留");
      return false;
    }
    set({ queued: [...get().queued, { id, text: t, sid }] });
    return true;
  },

  removeQueued: (id) => {
    const st = get();
    const item = st.queued.find((q) => q.id === id);
    if (!item) return;
    const scope = scopeOf(currentServer(st));
    set({ queued: st.queued.filter((q) => q.id !== id) });
    try {
      // 取消排队要同步删除发件箱里的 pending 占位，避免刷新后又出现
      const ok = dropOutbox(item.sid || "", item.text || "", scope, id);
      if (!ok) {
        set({ queued: st.queued });
        st.toastMsg("本机存储不可用，未能取消排队");
      }
    } catch {
      set({ queued: st.queued });
    }
  },

  runSlash: async (text: string) => {
    const m = /^\/(\S+)(?:\s+([\s\S]*))?$/.exec(text.trim());
    if (!m) return false;
    const name = m[1];
    const arg = (m[2] || "").trim();
    if (name === "new") {
      get().newChat();
      return true;
    }
    if (name === "stop") {
      await get().stop();
      return true;
    }
    if (name === "compress" || name === "compact") {
      // 官方桌面端同样把 /compress 当客户端命令：走 session.mutate operation=compress（本机无 session.compress RPC）
      try {
        await get().compressSession(arg || undefined);
      } catch (e: any) {
        const msg = e?.message || "压缩失败";
        set({ error: msg });
        get().toastMsg(msg);
        throw new Error(msg);
      }
      return true;
    }
    if (!rpc) return false;
    const conn = rpc;
    const seq = openSeq;
    const scope = scopeOf(currentServer(get()));
    try {
      // command.dispatch 必须有会话（没有会回 not_found）：先落一个会话
      let sid = get().sessionId;
      if (!sid) {
        try {
          const c = await conn.call<{ session_id: string }>("session.create", {
            source: "tool",
            profile: currentServer(get())?.profile || "default",
          });
          sid = c.session_id;
          bindQueuedSid(sid);
          // runSlash 不是某条发件箱消息的提交：没有本轮证实关联的 submission_id，不能把空 SID 项归到这个新会话
          if (seq === openSeq && !get().sessionId) {
            markImplicitSid(sid);
            set({ sessionId: sid });
            maybeFlushQueued();
          }
        } catch {}
      }
      let res = await conn.call<any>("command.dispatch", {
        name: "/" + name,
        arg: arg || undefined,
        session_id: sid || undefined,
        profile: currentServer(get())?.profile || "default",
      }, 20000);
      if (res?.type === "alias" && res?.target) {
        const tgt = String(res.target);
        res = await conn.call<any>("command.dispatch", {
          name: tgt.startsWith("/") ? tgt : "/" + tgt,
          arg: arg || undefined,
          session_id: sid || undefined,
        }, 20000);
      }
      if (!res) return false;
      if (res.type === "prefill" && res.message) {
        const msg = String(res.message);
        // 斜杠预填只进输入框，不当作系统分享弹 ShareSheet；旧版面只认 draftIncoming 才顺带写
        set({ prefill: msg });
        try {
          if (localStorage.getItem("hermes.ui") === "legacy") set({ draftIncoming: msg });
        } catch {}
        return true;
      }
      const msg = res.message ? String(res.message) : "";
      if ((res.type === "send" || res.type === "skill") && msg) {
        // 嵌套发送的成败必须回传，失败不能伪装成 true 被队列当作成功出队
        return await get().send(msg);
      }
      if (msg && !res.output && res.type !== "exec" && res.type !== "plugin") {
        return await get().send(msg);
      }
      const out = res.output ?? res.notice ?? msg;
      if (out) {
        const cur = get();
        set({
          messages: [...cur.messages, { id: uid(), role: "assistant", text: String(out), at: Date.now() }],
        });
        return true;
      }
      return true;
    } catch (e: any) {
      if (e?.message && /unknown|not[_ ]found|invalid.*method|-32601/i.test(e.message)) return false;
      // 通用异常不能吞成 true：抛给上层 send，由 send catch 统一 set error/toast 并返回失败，
      // 这样队列（maybeFlushQueued）会把消息放回队首而不是当成功出队
      const msg = e?.message || "命令执行失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  stop: async () => {
    const st0 = get();
    const sid = st0.sessionId;
    // 捕获连接实例、sid、会话序号、执行轮次与停止代次：等待快照/中断回执期间可能已切机或开始新轮次
    const conn = rpc;
    const seq = openSeq;
    const startGen = curGeneration;
    const startEpoch = stopEpoch;
    const alive = () =>
      conn === rpc && seq === openSeq && (get().sessionId || "") === (sid || "") && stopEpoch === startEpoch;
    const genUnchanged = () => curGeneration === startGen && stopEpoch === startEpoch;
    if (conn && sid) {
      try {
        let gen = startGen;
        if (gen == null) {
          const srv = currentServer(st0);
          if (srv) {
            // mutation-snapshot 加 10s 客户端超时：弱网/服务端卡住时不能永远挂在取快照上
            const ctl = new AbortController();
            const tm = window.setTimeout(() => ctl.abort(), 10000);
            let snap: any = null;
            try {
              const r = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(sid)}/mutation-snapshot`, {
                signal: ctl.signal,
              });
              snap = r.ok ? await r.json() : null;
            } catch {
              snap = null;
            } finally {
              clearTimeout(tm);
            }
            // 快照返回后复核：已切机/切会话或新轮次已开始 → 本次停止作废
            if (!alive() || !genUnchanged()) return;
            gen = snap?.runtime_generation ?? null;
          }
        }
        if (!alive() || !genUnchanged()) return;
        // 权威线 session.interrupt 必带 execution_generation（缺了 invalid_params）
        const ires: any = await conn.call<any>("session.interrupt", { session_id: sid, execution_generation: gen ?? 0 }, 15000);
        // 回执后复核：旧连接/旧会话/旧轮次的迟到回执不得改当前状态，也不推进当前代次
        if (!alive() || !genUnchanged()) return;
        noteGeneration(ires?.execution_generation);
      } catch (e: any) {
        if (!alive() || !genUnchanged()) return; // 过期请求的失败不改当前界面
        // 中断没送到就别假装停了（否则后端继续跑，下一句话会撞上旧轮次）
        set({ error: e?.message || "中断失败" });
        return;
      }
    }
    if (!alive()) return;
    flushDelta();
    // 先放开输入；消息上的 streaming 留给随后的 message.complete 收尾（error 写进同一条消息，不另起空气泡）
    set({ streaming: false, busy: false });
    maybeFlushQueued();
    // 旧定时器作废再挂新的：新一轮 start/send 也会清掉它
    clearStopFallback();
    const stopGen = curGeneration;
    stopFallbackTimer = setTimeout(() => {
      stopFallbackTimer = null;
      // 六秒后清理前复核：旧连接/旧会话/旧轮次（代次已推进）/新一轮已开始（stopEpoch 变了）
      if (!alive() || curGeneration !== stopGen) return;
      const st = get();
      // 已重新处于流式（重连/续写/新回复）：兜底不得关掉新的流式状态
      if (st.streaming) return;
      if (st.messages.some((m) => m.streaming)) {
        set({ messages: st.messages.map((m) => (m.streaming ? { ...m, streaming: false } : m)) });
      }
    }, 6000);
  },

  respondApproval: async (requestId, choice) => {
    if (approvalInFlight.has(requestId)) return;
    approvalInFlight.add(requestId);
    const st = get();
    const item = st.approvals.find(
      (a) => a.id === requestId || a.request_id === requestId || a.prompt_id === requestId || a.srq_id === requestId
    );
    try {
      const conn = ensureOnline("审批");
      if (!item) throw new Error("这条审批已失效（可能已处理或已过期）");
      // 归属与代次校验：session_id 用 item.session_id 兜底（无当前会话也别发出空 session_id）
      const itemSid = String(item.session_id || st.sessionId || "");
      if (st.sessionId && itemSid && itemSid !== st.sessionId) {
        throw new Error("这条审批属于其他会话，已拒绝提交");
      }
      const itemGen = item.execution_generation;
      if (itemGen != null && curGeneration != null && Number(itemGen) < curGeneration) {
        // 旧执行代次的卡片：移除提示，不发旧代次应答（服务端会 stale_generation 拒绝）
        set({ approvals: get().approvals.filter((a) => a !== item && a.id !== item.id) });
        throw new Error("这条审批已过期（执行代次已变化），请重新查看会话");
      }
      // 旧卡片核实：提交前确认该请求仍在服务端 open_requests 里；确认已关闭就移卡拒绝，老网关无快照时放行
      const _freshIds = [item.srq_id, item.id, item.request_id, item.prompt_id, requestId].filter(Boolean).map(String);
      if ((await verifyRequestOpen(itemSid, _freshIds)) === "closed") {
        set({ approvals: get().approvals.filter((a) => a !== item && a.id !== item.id) });
        throw new Error("这条审批已处理或已失效，已移除卡片");
      }
      if (item.srq_id) {
        // 服务端请求帧（server→client request）：用同 id 回 result
        conn.respond(item.srq_id, { choice, all: false });
      } else if (item.prompt_id) {
        // 权威线事件（approval.request）：approval.respond 需 execution_generation
        let gen = item.execution_generation ?? curGeneration;
        if (gen == null) {
          const srv = currentServer(st);
          if (srv) {
            const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(itemSid || st.sessionId)}/mutation-snapshot`)
              .then((r) => (r.ok ? r.json() : null))
              .catch(() => null);
            gen = snap?.runtime_generation ?? 0;
          }
        }
        await conn.call("approval.respond", {
          session_id: itemSid,
          execution_generation: gen ?? 0,
          prompt_id: item.prompt_id,
          choice,
        });
      } else {
        await conn.call("approval.respond", {
          session_id: itemSid,
          request_id: item.request_id || requestId,
          choice,
          all: false,
        });
      }
      // 只有确认提交成功才从列表移除
      set({
        approvals: get().approvals.filter(
          (a) =>
            a !== item &&
            a.id !== requestId &&
            (a.request_id || "") !== requestId &&
            (a.prompt_id || "") !== requestId &&
            (a.srq_id || "") !== requestId
        ),
      });
    } catch (e: any) {
      const msg = e?.message || "审批提交失败";
      set({ error: msg });
      throw new Error(msg);
    } finally {
      approvalInFlight.delete(requestId);
    }
  },

  respondClarify: async (id: string, answers: Record<string, string | string[] | null>) => {
    const st = get();
    const item = st.approvals.find(
      (a: any) => a.srq_id === id || a.id === id || a.prompt_id === id || "ev:" + a.prompt_id === id
    );
    try {
      const conn = ensureOnline("回答");
      if (!item) throw new Error("这条提问已失效（可能已超时）");
      // 归属与代次校验：session_id 用 item.session_id 兜底；不属于当前会话的题拒绝提交
      const itemSid = String(item.session_id || st.sessionId || "");
      if (st.sessionId && itemSid && itemSid !== st.sessionId) {
        throw new Error("这条提问属于其他会话，已拒绝提交");
      }
      const itemGen = item.execution_generation;
      if (itemGen != null && curGeneration != null && Number(itemGen) < curGeneration) {
        set({ approvals: get().approvals.filter((a: any) => a !== item && a.id !== item.id) });
        throw new Error("这条提问已过期（执行代次已变化），请重新查看会话");
      }
      // 旧卡片核实：同上，确认请求仍在服务端 open_requests 里
      const _freshIds = [item.srq_id, item.id, item.prompt_id, id].filter(Boolean).map(String);
      if ((await verifyRequestOpen(itemSid, _freshIds)) === "closed") {
        set({ approvals: get().approvals.filter((a: any) => a !== item && a.id !== item.id) });
        throw new Error("这条提问已处理或已失效，已移除卡片");
      }
      if (item.srq_id) {
        // 服务端请求帧（clarify_batch）：同 id 回 result
        conn.respond(item.srq_id, { answers, outcome: "submitted" });
        set({ approvals: get().approvals.filter((a) => a.srq_id !== item.srq_id) });
        return;
      }
      if (item.prompt_id) {
        // 权威线事件（clarify.request）：clarify.respond 单答案，空串 = 跳过
        let gen = item.execution_generation ?? curGeneration;
        if (gen == null) {
          const srv = currentServer(st);
          if (srv) {
            const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(itemSid || st.sessionId)}/mutation-snapshot`)
              .then((r) => (r.ok ? r.json() : null))
              .catch(() => null);
            gen = snap?.runtime_generation ?? 0;
          }
        }
        const fmt = (raw: any) => (Array.isArray(raw) ? raw.join(", ") : raw == null ? "" : String(raw));
        const qs: any[] = Array.isArray(item.questions) ? item.questions : [];
        const order: string[] = [];
        for (const q of qs) {
          const qid = q?.qid != null ? String(q.qid) : "";
          if (qid && qid in answers && !order.includes(qid)) order.push(qid);
        }
        for (const k of Object.keys(answers)) if (!order.includes(k)) order.push(k);
        if (order.length <= 1) {
          const v = order.length ? fmt(answers[order[0]]) : "";
          await conn.call("clarify.respond", {
            session_id: itemSid,
            execution_generation: gen ?? 0,
            prompt_id: item.prompt_id,
            answer: v,
          });
        } else {
          // 多题：clarify.respond 只收单个 answer，按题逐条提交，不能只发第一题
          for (const qid of order) {
            await conn.call("clarify.respond", {
              session_id: itemSid,
              execution_generation: gen ?? 0,
              prompt_id: item.prompt_id,
              qid,
              answer: fmt(answers[qid]),
            });
          }
        }
        set({ approvals: get().approvals.filter((a) => a !== item && a.prompt_id !== item.prompt_id) });
        return;
      }
      // 既不是服务端请求帧也没有 prompt_id：可能是旧式审批的 clarify，按同 id 回 result
      conn.respond(item.srq_id || item.id || id, { answers, outcome: "submitted" });
      set({ approvals: get().approvals.filter((a) => a !== item) });
    } catch (e: any) {
      const msg = e?.message || "回答提交失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  renameSession: async (id, title) => {
    const srv = currentServer(get());
    if (!srv) {
      const msg = "没有当前电脑";
      set({ error: msg });
      throw new Error(msg);
    }
    try {
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(id)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const r = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(id)}`, {
        method: "PATCH",
        body: JSON.stringify({
          title,
          request_id: uid(),
          expected_revision: snap?.runtime_revision ?? 0,
          expected_generation: snap?.runtime_generation ?? 0,
        }),
      });
      if (!r.ok) {
        let detail = "";
        try {
          detail = JSON.stringify((await r.json()).detail || "");
        } catch {}
        const msg = (`改名失败 ${r.status} ${detail}`).slice(0, 160);
        set({ error: msg });
        throw new Error(msg);
      }
      set({
        sessions: get().sessions.map((s) => (s.id === id ? { ...s, title } : s)),
        ...(get().sessionId === id ? { title } : {}),
      });
      get().toastMsg("已改名");
    } catch (e: any) {
      const msg = e?.message || "改名失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  deleteSession: async (id) => {
    const srv = currentServer(get());
    if (!srv) {
      const msg = "没有当前电脑";
      set({ error: msg });
      throw new Error(msg);
    }
    try {
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(id)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const qs = new URLSearchParams({
        expected_revision: String(snap?.runtime_revision ?? 0),
        expected_generation: String(snap?.runtime_generation ?? 0),
        request_id: uid(),
      });
      const r = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(id)}?${qs.toString()}`, {
        method: "DELETE",
      });
      if (!r.ok) {
        let detail = "";
        try {
          detail = JSON.stringify((await r.json()).detail || "");
        } catch {}
        const msg = (`删除失败 ${r.status} ${detail}`).slice(0, 160);
        set({ error: msg });
        throw new Error(msg);
      }
      set({ sessions: get().sessions.filter((s) => s.id !== id) });
      if (get().sessionId === id) get().newChat();
      get().toastMsg("已删除");
    } catch (e: any) {
      const msg = e?.message || "删除失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  exportSession: async (id) => {
    const st = get();
    const srv = currentServer(st);
    const sid = id || st.sessionId;
    if (!srv || !sid) return null;
    const r = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(sid)}/export`);
    if (!r.ok) throw new Error(`导出失败 ${r.status}`);
    const ex = await r.json();
    const fb = st.sessions.find((x) => x.id === sid);
    const title = ex.title || ex.display_name || fb?.title || "会话";
    return { md: sessionToMarkdown(ex, fb?.title || ""), title };
  },

  refreshInbox: async () => {
    const conn = rpc;
    const st = get();
    if (!conn || st.status !== "online") return; // 连接未就绪直接返回（不报错、不占位）
    if (inboxInFlight) return; // 防重：上一次还没回来
    const seq = ++inboxSeq;
    inboxInFlight = true;
    set({ inboxLoading: true });
    try {
      let al: any;
      try {
        al = await conn.call<any>(
          "session.active_list",
          st.sessionId ? { current_session_id: st.sessionId } : {},
          INBOX_POLL_TIMEOUT_MS
        );
      } catch (e: any) {
        if (seq === inboxSeq) set({ inboxError: `获取活跃会话失败：${inboxErrText(e, "这台电脑可能还不支持")}`, inboxLoading: false });
        return;
      }
      if (seq !== inboxSeq) return;
      if (!al || !Array.isArray(al.sessions)) {
        set({ inboxError: "活跃会话列表响应异常", inboxLoading: false });
        return;
      }
      const cur = get();
      const titleMap = new Map<string, string>();
      for (const s of cur.sessions || []) {
        if (s?.id) titleMap.set(String(s.id), String(s.title || s.summary || "").trim());
      }
      if (cur.sessionId && cur.title && cur.title !== "Hermes") titleMap.set(cur.sessionId, cur.title);
      const live = (al.sessions as any[])
        .map((row: any) => {
          const sid = String(row?.id || row?.session_key || "");
          return {
            sid,
            title: String(row?.title || "").trim() || titleMap.get(sid) || "",
            status: String(row?.status || ""),
          };
        })
        .filter((r) => !!r.sid);

      const byId = new Map<string, PendingInboxItem>();
      const polled = new Map<string, any[] | null>(); // sid -> open_requests；null = 该会话拉取失败
      let attempts = 0;
      let failures = 0;
      // 最多 4 路并发：会话多时不至于瞬间打满 RPC / 连接
      const failedNames: string[] = [];
      const work = live.filter((row) => !row.status || row.status === "waiting");
      const worker = async () => {
        while (work.length) {
          const row = work.shift();
          if (!row) break;
          attempts++;
          try {
            const res: any = await conn.call<any>(
              "session.events.since",
              { session_id: row.sid, last_seen: INBOX_LAST_SEEN },
              INBOX_POLL_TIMEOUT_MS
            );
            if (seq !== inboxSeq) return;
            if (!res || typeof res !== "object" || !Array.isArray(res.open_requests)) {
              failures++;
              failedNames.push(row.title || row.sid);
              polled.set(row.sid, null);
              continue;
            }
            const reqs: any[] = res.open_requests.filter((x: any) => x && typeof x === "object" && x.id != null);
            polled.set(row.sid, reqs);
            for (const r of reqs) {
              const item = inboxItemFromOpenRequest(row.sid, row.title, r);
              if (item && !byId.has(item.id)) byId.set(item.id, item);
            }
          } catch {
            if (seq === inboxSeq) {
              failures++;
              failedNames.push(row.title || row.sid);
              polled.set(row.sid, null);
            }
          }
        }
      };
      await Promise.all([worker(), worker(), worker(), worker()]);
      if (seq !== inboxSeq) return;
      if (attempts > 0 && failures === attempts) {
        // 所有会话都查不到（多半是旧网关没有 open_requests）：保留旧数据，徽默记错
        set({ inboxError: "跨会话请求查询不可用（网关可能较旧）", inboxLoading: false });
        return;
      }
      // 与本地已有 approvals 合并去重（id = srq id）：
      // 成功拉到 open_requests 的会话里，服务端已没有的 srq-* 本地卡片视为已结束；
      // 非 srq 的本地卡片（canonical prompt）与拉取失败的会话保留本地。
      for (const a of get().approvals || []) {
        const item = inboxItemFromApproval(a, get().sessionId);
        if (!item || byId.has(item.id)) continue;
        const pr = polled.get(item.sessionId);
        if (pr !== undefined && pr !== null && /^srq-/i.test(item.id)) continue;
        if (!item.sessionTitle) item.sessionTitle = titleMap.get(item.sessionId) || undefined;
        byId.set(item.id, item);
      }
      const items = Array.from(byId.values());
      for (const it of items) {
        if (!it.sessionTitle) it.sessionTitle = titleMap.get(it.sessionId) || undefined;
      }
      items.sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
      const partialErr =
        failures > 0
          ? `部分会话未刷新（${failedNames.slice(0, 3).join("、")}${failedNames.length > 3 ? " 等" : ""}）`
          : "";
      set({ pendingInbox: items, inboxLoading: false, inboxError: partialErr, inboxLastAt: Date.now() });
    } catch (e: any) {
      if (seq === inboxSeq) set({ inboxError: `刷新待处理请求失败：${inboxErrText(e, "请稍后再试")}`, inboxLoading: false });
    } finally {
      if (seq === inboxSeq) inboxInFlight = false;
    }
  },

  loadSlashCatalog: async () => {
    try {
      const res = await rpc?.call<any>("commands.catalog", { session_id: get().sessionId || undefined }, 12000);
      const pairs: any[] = [];
      for (const c of res?.categories || []) for (const p of c?.pairs || []) pairs.push(p);
      if (!pairs.length) for (const p of res?.pairs || []) pairs.push(p);
      const seen = new Set<string>();
      const list: { name: string; desc: string }[] = [];
      for (const p of pairs) {
        const nm = String(Array.isArray(p) ? p[0] : p?.name || "");
        const ds = String(Array.isArray(p) ? p[1] : p?.desc || p?.description || "");
        if (!nm || seen.has(nm)) continue;
        seen.add(nm);
        list.push({ name: nm, desc: ds.replace(/\s+/g, " ").slice(0, 60) });
      }
      if (list.length) set({ slash: list });
    } catch {}
  },

  loadCronJobs: async () => {
    const srv = currentServer(get());
    if (!srv) {
      set({ cronLoading: false, cronError: "没有当前电脑", cronJobs: [] });
      return;
    }
    set({ cronLoading: true, cronError: null });
    try {
      const r = await apiFetch(srv.url, "/api/cron/jobs");
      if (r.status === 401) {
        set({ cronLoading: false, cronError: "登录已过期，请重新登录后再试" });
        redirectLogin();
        return;
      }
      if (!r.ok) {
        let detail = "";
        try {
          const j: any = await r.json();
          const d = j?.detail;
          if (typeof d === "string") detail = d;
          else if (d != null) detail = JSON.stringify(d);
        } catch {}
        set({
          cronLoading: false,
          cronError: (`加载定时任务失败 ${r.status} ${detail}`).slice(0, 120),
        });
        return;
      }
      const j = await r.json();
      const list = Array.isArray(j) ? j : Array.isArray(j?.jobs) ? j.jobs : [];
      set({ cronJobs: list, cronLoaded: true, cronLoading: false, cronError: null });
    } catch (e: any) {
      set({ cronLoading: false, cronError: "连不上这台电脑：" + String(e?.message || e).slice(0, 80) });
    }
  },

  loadModelOptions: async () => {
    const srv = currentServer(get());
    if (!srv) return;
    try {
      const r = await apiFetch(srv.url, "/api/model/options");
      if (r.status === 401) {
        redirectLogin();
        return;
      }
      if (!r.ok) return;
      set({ modelOptions: await r.json() });
    } catch {}
  },

  pinSession: async (id, pinned) => {
    const srv = currentServer(get());
    if (!srv) {
      const msg = "没有当前电脑";
      set({ error: msg });
      throw new Error(msg);
    }
    try {
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(id)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const r = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(id)}`, {
        method: "PATCH",
        body: JSON.stringify({
          pinned,
          request_id: uid(),
          expected_revision: snap?.runtime_revision ?? 0,
          expected_generation: snap?.runtime_generation ?? 0,
        }),
      });
      if (!r.ok) {
        let detail = "";
        try {
          detail = JSON.stringify((await r.json()).detail || "");
        } catch {}
        const msg = (`置顶失败 ${r.status} ${detail}`).slice(0, 160);
        set({ error: msg });
        throw new Error(msg);
      }
      set({ sessions: get().sessions.map((s) => (s.id === id ? { ...s, pinned } : s)) });
      get().toastMsg(pinned ? "已置顶" : "已取消置顶");
    } catch (e: any) {
      const msg = e?.message || "置顶失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  compressSession: async (focus?: string) => {
    const st = get();
    const sid = st.sessionId;
    const srv = currentServer(st);
    if (!sid || !srv) {
      const msg = "先打开一个会话再压缩";
      set({ error: msg });
      throw new Error(msg);
    }
    st.toastMsg(focus ? `正在压缩上下文（聚焦：${focus}）…` : "正在压缩上下文…");
    try {
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(sid)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const rev = snap?.runtime_revision ?? curRevision ?? 0;
      const gen = snap?.runtime_generation ?? curGeneration ?? 0;
      const res: any = await rpc?.call("session.mutate", {
        session_id: sid,
        request_id: uid(),
        expected_revision: rev,
        expected_generation: gen,
        operation: "compress",
        payload: focus ? { focus } : {},
      }, 180000);
      const summary = res?.summary || {};
      const head = summary.headline || summary.token_line || "";
      get().toastMsg(
        res?.status === "pending"
          ? "压缩还在后台跑，完成后刷新会话"
          : head
          ? String(head).slice(0, 80)
          : "已请求压缩上下文"
      );
      if (res?.status !== "pending") await get().openSession(sid);
    } catch (e: any) {
      const msg = e?.message || "压缩失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  branchSession: async () => {
    const st = get();
    const sid = st.sessionId;
    const srv = currentServer(st);
    if (!sid || !srv) {
      const msg = "先打开一个会话";
      set({ error: msg });
      throw new Error(msg);
    }
    try {
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(sid)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const rev = snap?.runtime_revision ?? curRevision ?? 0;
      const gen = snap?.runtime_generation ?? curGeneration ?? 0;
      const res: any = await rpc?.call("session.mutate", {
        session_id: sid,
        request_id: uid(),
        expected_revision: rev,
        expected_generation: gen,
        operation: "branch",
        payload: {},
      }, 30000);
      const child = res?.branched_session_id || res?.result?.branched_session_id || res?.session_id;
      if (!child || child === sid) {
        const msg = "分叉失败：没有返回新会话";
        set({ error: msg });
        throw new Error(msg);
      }
      get().toastMsg("已分叉为新会话");
      await get().loadSessions();
      await get().openSession(child);
    } catch (e: any) {
      const raw = String(e?.message || e);
      const msg = raw.startsWith("分叉失败") ? raw : "分叉失败：" + raw.slice(0, 60);
      set({ error: msg });
      throw new Error(msg);
    }
  },

  rewindLastTurn: async () => {
    const st = get();
    const sid = st.sessionId;
    const srv = currentServer(st);
    if (!sid || !srv) {
      const msg = "先打开一个会话";
      set({ error: msg });
      throw new Error(msg);
    }
    if (st.streaming) {
      const msg = "正在生成中，先停止再回退";
      set({ error: msg });
      throw new Error(msg);
    }
    if (!rpc || st.status !== "online") {
      const msg = st.status === "offline" ? "已离线，无法回退" : "未连接，无法回退";
      set({ error: msg });
      throw new Error(msg);
    }
    // 本地消息 id 可能是 uid()（不是服务端 row_id）：以最新 session.resume 快照为准定位最后一条 user 消息
    let rows: any[] = [];
    let snapRevision: any = null;
    let snapGeneration: any = null;
    if (rpc) {
      try {
        const snap = await rpc.call<any>("session.resume", { session_id: sid }, 20000);
        rows = Array.isArray(snap?.messages) ? snap.messages : [];
        snapRevision = snap?.revision ?? null;
        snapGeneration = snap?.execution_generation ?? null;
      } catch {
        rows = [];
      }
    }
    if (!rows.length) {
      const msg = "拿不到服务端消息快照，暂不能回退（请连上电脑后再试）";
      set({ error: msg });
      throw new Error(msg);
    }
    // 本地最新一条 user 消息必须已经出现在快照里，否则回退会误删上一轮（一次删两轮）
    let localLast = "";
    let localAtts: string[] = [];
    let localId = "";
    for (let i = st.messages.length - 1; i >= 0; i--) {
      const m = st.messages[i];
      if (m.role === "user" && !m.failed) {
        const rawField = (m as any).raw;
        localLast = String(
          rawField != null && String(rawField).trim() ? rawField : m.text ?? ""
        ).trim();
        localAtts = Array.isArray((m as any).atts) ? (m as any).atts.map((x: any) => String(x || "")) : [];
        localId = String(m.id || "");
        break;
      }
    }
    let snapLast = "";
    let snapLastId = "";
    let target: number | null = null;
    for (let i = rows.length - 1; i >= 0; i--) {
      const m = rows[i];
      if (m?.role !== "user") continue;
      if (target == null && m?.row_id != null && Number.isFinite(Number(m.row_id))) target = Number(m.row_id);
      if (!snapLastId && m?.row_id != null) snapLastId = String(m.row_id);
      let t = m?.text;
      if (t == null && m?.content != null) t = typeof m.content === "string" ? m.content : "";
      snapLast = String(t ?? "").trim();
      break;
    }
    if (target == null) {
      const msg = "服务端快照里找不到可回退的提问";
      set({ error: msg });
      throw new Error(msg);
    }
    const sameRow = !!(localId && snapLastId && localId === snapLastId);
    // 本地最新 user 消息的 row_id 在快照里存在但不是最后一条：本地落后于服务端，不能按文本猜着删
    const localRowNotLast =
      !sameRow &&
      !!localId &&
      rows.some((r: any) => r?.role === "user" && r?.row_id != null && String(r.row_id) === localId);
    // 即使 snapLast 为空（纯附件/空文本），也必须确认本地最后一条与快照同构或 row_id 一致；
    // 无法确认（本地没有可比对的最后一条、row_id 落后、附件/正文不一致）一律拒绝回退
    const hasLocalLast = !!(localLast || localAtts.length || localId);
    const mismatch =
      !sameRow &&
      (localRowNotLast || !hasLocalLast || !rewindTextMatches(localLast, snapLast, localAtts));
    if (mismatch) {
      const msg = "本地最新一轮与服务端快照不一致，无法安全确定回退位置（请重新打开会话后再试）";
      set({ error: msg });
      throw new Error(msg);
    }
    try {
      if (snapRevision != null) curRevision = snapRevision;
      if (snapGeneration != null) curGeneration = snapGeneration;
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(sid)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const rev = snap?.runtime_revision ?? curRevision ?? 0;
      const gen = snap?.runtime_generation ?? curGeneration ?? 0;
      if (!rpc) throw new Error("未连接");
      const res: any = await rpc.call("session.mutate", {
        session_id: sid,
        request_id: uid(),
        expected_revision: rev,
        expected_generation: gen,
        operation: "rewind",
        payload: { target_message_id: target },
      }, 30000);
      const n = Number(res?.rewound_count ?? res?.result?.rewound_count ?? 0);
      get().toastMsg(n ? `已回退 ${n} 条消息` : "已回退");
      await get().openSession(sid);
    } catch (e: any) {
      const msg = "回退失败：" + String(e?.message || e).slice(0, 60);
      set({ error: msg });
      throw new Error(msg);
    }
  },

  setSessionModel: async (model, provider) => {
    const st = get();
    const sid = st.sessionId;
    const srv = currentServer(st);
    if (!sid || !srv) {
      const msg = "先打开一个会话";
      set({ error: msg });
      throw new Error(msg);
    }
    try {
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(sid)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const rev = snap?.runtime_revision ?? curRevision ?? 0;
      const gen = snap?.runtime_generation ?? curGeneration ?? 0;
      if (!rpc) throw new Error("未连接");
      await rpc.call("session.mutate", {
        session_id: sid,
        request_id: uid(),
        expected_revision: rev,
        expected_generation: gen,
        operation: "model",
        payload: { model, ...(provider ? { provider } : {}) },
      }, 20000);
      set({ toast: "已切换模型 " + model });
      setTimeout(() => set({ toast: "" }), 2200);
    } catch (e: any) {
      const msg = e?.message || "切换模型失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  setReasoning: async (effort) => {
    const st = get();
    const sid = st.sessionId;
    const srv = currentServer(st);
    if (!sid || !srv) {
      const msg = "先打开一个会话";
      set({ error: msg });
      throw new Error(msg);
    }
    try {
      const snap = await apiFetch(srv.url, `/api/sessions/${encodeURIComponent(sid)}/mutation-snapshot`)
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
      const rev = snap?.runtime_revision ?? curRevision ?? 0;
      const gen = snap?.runtime_generation ?? curGeneration ?? 0;
      if (!rpc) throw new Error("未连接");
      await rpc.call("session.mutate", {
        session_id: sid,
        request_id: uid(),
        expected_revision: rev,
        expected_generation: gen,
        operation: "reasoning",
        payload: { effort: effort || null },
      }, 20000);
      set({ toast: "思考强度：" + (effort || "默认") });
      setTimeout(() => set({ toast: "" }), 2200);
    } catch (e: any) {
      const msg = e?.message || "设置失败";
      set({ error: msg });
      throw new Error(msg);
    }
  },

  attachFile: async (file) => {
    const st0 = get();
    const srv = currentServer(st0);
    const conn = rpc;
    if (!srv || !conn) {
      set({ error: "未连接，无法上传附件" });
      return;
    }
    const seq = openSeq;
    const upSeq = ++uploadSeq;
    const startCurId = st0.currentId || "";
    const startSid = st0.sessionId || "";
    let expectSid = startSid;
    const scope = scopeOf(srv);
    const stale = () =>
      seq !== openSeq ||
      conn !== rpc ||
      (get().currentId || "") !== startCurId ||
      (currentServer(get())?.id || "") !== srv.id ||
      (get().sessionId || "") !== expectSid;
    set({ uploading: true, error: "" });
    try {
      let j: any = null;
      // 同源 Hub：大文件（>8MB）或 chat 上传 413 时走 /hub/uploads 分块（断点续传）；
      // 小文件/非同源/无 Hub 时保持原逻辑（chat/file-upload → /api/files/upload-stream 回退）。
      const hubOrigin = hubSameOrigin(srv.url);
      const safeName = uploadFileName(file.name);
      let chunkTried = false;
      let chunkStop = ""; // "" | "stale" | "unauthorized"（闭包内赋值，用 string 避免 TS 控制流误收窄）
      const tryHubChunk = async () => {
        if (!hubOrigin || chunkTried) return;
        chunkTried = true;
        if (!(await hubProbe(hubOrigin))) return;
        if (stale()) {
          chunkStop = "stale";
          return;
        }
        const out = await hubUploadChunked(hubOrigin, file, srv, safeName, stale);
        if (out.kind === "done") j = out.body;
        else if (out.kind === "unauthorized") chunkStop = "unauthorized";
        else if (out.kind === "stale") chunkStop = "stale";
        // out.kind === "missing"：旧版 Hub 没有分块端点 → 继续走原逻辑
      };
      if (hubOrigin && file.size > HUB_CHUNK_THRESHOLD) {
        await tryHubChunk();
        if (chunkStop === "unauthorized") {
          redirectLogin();
          return;
        }
        if (chunkStop || stale()) return;
      }
      // 首选 webapp 的 /api/chat/file-upload（返回 path+staged_upload）；老后端回退 /api/files/upload-stream
      if (!j?.path) {
        const fd1 = new FormData();
        fd1.append("file", file);
        // 走 apiFetch：自动带 profile=（多 profile 托管时上传必须落到当前身份的 home，否则 file.attach 源 profile 不匹配）
        const r1 = await apiFetch(srv.url, "/api/chat/file-upload", {
          method: "POST",
          body: fd1,
        });
        if (r1.status === 401) {
          redirectLogin();
          return;
        }
        if (r1.ok) {
          try {
            j = await r1.json();
          } catch {
            j = null;
          }
        } else if (r1.status === 413 && hubOrigin && !chunkTried) {
          // chat 上传 16MB 上限：同源 Hub 回退分块上传（而非直接失败）
          await tryHubChunk();
          if (chunkStop === "unauthorized") {
            redirectLogin();
            return;
          }
          if (chunkStop || stale()) return;
        }
      }
      if (stale()) return;
      if (!j?.path) {
        const metaRes = await apiFetch(srv.url, "/api/files");
        if (metaRes.status === 401) {
          redirectLogin();
          return;
        }
        const meta = metaRes.ok ? await readJsonSafe(metaRes) : null;
        if (stale()) return;
        const rootDir = typeof meta?.path === "string" ? meta.path : "";
        if (!rootDir) throw new Error("拿不到服务器可写目录");
        const target = `${rootDir}/hermes-uploads/${Date.now()}-${safeName}`;
        const fd = new FormData();
        fd.append("file", file);
        fd.append("path", target);
        fd.append("overwrite", "true");
        const r = await apiFetch(srv.url, "/api/files/upload-stream", {
          method: "POST",
          body: fd,
        });
        if (r.status === 401) {
          redirectLogin();
          return;
        }
        if (!stale() && !r.ok) {
          let detail = "";
          try {
            detail = (await r.json()).detail || "";
          } catch {}
          throw new Error(`上传失败 ${r.status} ${detail}`);
        }
        if (stale()) return;
        j = await r.json();
      }
      if (stale()) return;
      let sid = get().sessionId;
      if (!sid) {
        const c = await conn.call<{ session_id: string }>("session.create", {
          source: "tool",
          profile: srv.profile || "default",
        });
        if (stale()) return; // 建会话期间已切走：丢弃本次结果，不劫持界面
        sid = c.session_id;
        expectSid = sid;
        markImplicitSid(sid);
        set({ sessionId: sid });
        bindQueuedSid(sid);
        // 附件上传新建会话没有本轮发件箱 submission_id 关联：不迁移空 SID 发件箱项（避免把旧的 unknown 误归到新会话）
        maybeFlushQueued();
      }
      let ref = "";
      try {
        const a = await conn.call<{ ref_text: string }>("file.attach", {
          session_id: sid,
          path: j.path,
          name: file.name,
          staged_upload: j.staged_upload,
        });
        if (stale()) return;
        ref = a.ref_text || j.path;
      } catch {
        if (stale()) return;
        // 附加失败时退化为直接给路径，agent 同机可读
        ref = j.path;
      }
      if (stale()) return;
      set({
        attachments: [
          ...get().attachments,
          { name: file.name, ref, path: j.path || "", mime: file.type || "application/octet-stream" },
        ],
      });
    } catch (e: any) {
      if (!stale()) set({ error: e?.message || "附件上传失败" });
    } finally {
      // 只清自己这一代的上传状态，避免旧上传完成把新界面的 uploading 误关
      if (upSeq === uploadSeq) set({ uploading: false });
    }
  },

  removeAttachment: (index) =>
    set({ attachments: get().attachments.filter((_, k) => k !== index) }),

  setTitle: (title) => set({ title }),
  toastMsg: (toast) => {
    window.clearTimeout(toastTimer);
    set({ toast });
    if (toast) toastTimer = window.setTimeout(() => set({ toast: "" }), 2200);
  },
  setError: (error) => set({ error }),
}));

// 退出登录时清除本机所有用户内容缓存（离线会话/消息缓存、发件箱、新旧草稿），
// 保留设备与服务器配置（hermes.servers.v1 / hermes.current.v1 / theme / hermes.ui / 迁移 marker）。
// 安全优先：调用方确认退出后应立即调用，不依赖 /auth/logout 是否成功。
/** 统一的待办计数：当前会话 approvals + 跨会话 pendingInbox，按「会话ID + 请求ID」去重。
 *  徽标与待办页共用它，避免两处口径不一致（同一请求只算一次）。 */
export function collectPendingRequests(
  approvals: any[],
  pendingInbox: any[]
): Array<{ key: string; sessionId: string; id: string }> {
  const out = new Map<string, { key: string; sessionId: string; id: string }>();
  for (const it of pendingInbox || []) {
    const id = String((it as any)?.id ?? "");
    if (!id) continue;
    const sid = String((it as any)?.sessionId ?? "");
    const k = sid + ":" + id;
    if (!out.has(k)) out.set(k, { key: k, sessionId: sid, id });
  }
  const curSid = String(useStore.getState().sessionId || "");
  for (const a of approvals || []) {
    const id = String((a as any)?.srq_id || (a as any)?.id || (a as any)?.prompt_id || "");
    if (!id) continue;
    const sid = String((a as any)?.sessionId || (a as any)?.session_id || curSid);
    const k = sid + ":" + id;
    if (!out.has(k)) out.set(k, { key: k, sessionId: sid, id });
  }
  return Array.from(out.values());
}

// 退出登录时清除本机所有用户内容缓存（离线会话/消息缓存、发件箱、新旧草稿），
// 保留设备与服务器配置（hermes.servers.v1 / hermes.current.v1 / theme / hermes.ui / 迁移 marker）。
// 安全优先：调用方确认退出后应立即调用，不依赖 /auth/logout 是否成功。
export function clearUserCaches() {
  // 作废进行中的会话/列表/上传/发送代际，避免清完又被异步回调写回缓存
  openSeq++;
  loadSeq++;
  uploadSeq++;
  inboxSeq++;
  inboxInFlight = false;
  clearTimeout(sessionsRefreshTimer);
  sessionsRefreshTimer = 0;
  clearTimeout(queueFlushTimer);
  queueFlushTimer = 0;
  clearDelta();
  clearStopFallback();
  implicitSid = "";
  curRevision = null;
  curGeneration = null;
  resetEventTracking();
  clearTombstones();
  // 换账号/退出时：会话与消息缓存直接删除（可重新拉取）；
  // 发件箱与草稿是尚未发出的用户内容，不删除，改为归档到隔离区（新账号看不到），防止误清未发草稿。
  const ARCHIVE_PREFIX = "hermes.archive.v1.";
  try {
    const dropPrefixes = ["hermes.cache.sessions.v1.", "hermes.cache.msgs.v1."];
    const archivePrefixes = ["hermes.outbox.v1.", "hermes.ndraft.", "hermes.draft."];
    const stamp = Date.now().toString(36);
    const keys: string[] = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k) keys.push(k);
    }
    for (const k of keys) {
      try {
        if (dropPrefixes.some((p) => k.startsWith(p))) {
          localStorage.removeItem(k);
        } else if (archivePrefixes.some((p) => k.startsWith(p))) {
          const v = localStorage.getItem(k);
          if (v != null) {
            localStorage.setItem(ARCHIVE_PREFIX + stamp + ":" + k, v);
            localStorage.removeItem(k);
          }
        }
      } catch {}
    }
    touchOutbox();
  } catch {}
  try {
    useStore.setState({
      sessions: [],
      sessionId: "",
      title: "Hermes",
      messages: [],
      streaming: false,
      busy: false,
      loadingSession: false,
      cached: false,
      error: "",
      approvals: [],
      pendingInbox: [],
      inboxLoading: false,
      inboxError: "",
      inboxLastAt: 0,
      attachments: [],
      uploading: false,
      draftIncoming: "",
      prefill: "",
      queued: [],
      usage: null,
      todos: [],
      slash: [],
      modelOptions: null,
      cronJobs: [],
      cronLoaded: false,
      cronLoading: false,
      cronError: null,
      toast: "",
      canonicalClarifyBatch: false,
    });
  } catch {}
}

// 调试入口：便于在浏览器控制台检查状态（不含凭据）
if (typeof window !== "undefined") {
  (window as any).__hermes = useStore;
}

// 切后台回来：WebView 会暂停 timer，必须立刻探活/重连
if (typeof document !== "undefined") {
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible" && rpc) rpc.resume();
  });
  window.addEventListener("online", () => {
    if (rpc) rpc.resume();
  });
}
