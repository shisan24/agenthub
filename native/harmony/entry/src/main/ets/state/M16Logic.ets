/**
 * M16 纯逻辑（不依赖系统 Kit，可被 tools/m16-logic-tests.mjs 用 Node type stripping 测试）：
 * - 其他电脑（Hub peers）只读会话：GET /hub/peers/sessions、GET /hub/peers/sessions/{peer}/messages
 * - 路径/limit 规则（无搜索 4、有搜索 20）
 * - 响应归一化语义与 Web src/lib/hubPeers.ts 一致：
 *   ok / unsupported（404 且无 errorCode）/ unauthorized（401/403）/
 *   ambiguous（409 或 errorCode=peer_ambiguous 或 ok:false + peers）/
 *   error（非 2xx、200 ok:false、格式异常）；绝不把失败/旧 Hub 报成空列表。
 * - 分组展示（按 peer 分组、去本地重复、截断 limit）、错误文案、消息归一化（纯文本）。
 */
import { parseTimeValue } from './M5Logic';

// ---------- 常量 ----------

export const PEER_KIND_OK: string = 'ok';
export const PEER_KIND_UNSUPPORTED: string = 'unsupported';
export const PEER_KIND_UNAUTHORIZED: string = 'unauthorized';
export const PEER_KIND_AMBIGUOUS: string = 'ambiguous';
export const PEER_KIND_ERROR: string = 'error';

export const PEER_ERR_UNSUPPORTED_LIST: string = '当前电脑的 Hub 版本较旧，不支持查看其他电脑会话';
export const PEER_ERR_UNSUPPORTED_MESSAGES: string = '当前电脑的 Hub 版本较旧，不支持读取其他电脑正文，请升级 Hub';
export const PEER_ERR_UNAUTHORIZED: string = '登录已过期，请重新登录';
export const PEER_ERR_AMBIGUOUS: string = '有多台同名电脑，请选择要查看的电脑';
export const PEER_ERR_FORMAT: string = '返回格式异常';
export const PEER_ERR_LIST: string = '读取其他电脑会话失败';
export const PEER_ERR_MESSAGES: string = '读取正文失败';
export const PEER_NOTE_UNCONFIGURED: string = '未配置其他电脑：在电脑的 Hub 里添加对端后，这里会显示它们的只读会话。';
export const PEER_NOTE_NOMATCH: string = '其他电脑上没有匹配的会话。';
export const PEER_NOTE_EMPTY_MESSAGES: string = '这段会话没有可显示的文字消息。';

export const PEER_LIMIT_IDLE: number = 4;
export const PEER_LIMIT_SEARCH: number = 20;

// ---------- 类型 ----------

export interface PeerCandidate {
  peerId: string;
  name: string;
}

export interface PeerSession {
  id: string;
  title: string;
  preview: string;
  messageCount: number;
  time: number;
  pinned: boolean;
}

export interface PeerGroup {
  name: string;
  url: string;
  ok: boolean;
  error: string;
  sessions: PeerSession[];
  peerId: string;
  effectiveProfile: string;
  sourceLabel: string;
  status: string;
  errorCode: string;
  retryable: boolean;
  candidates: PeerCandidate[];
}

/** 列表结果（扁平接口，便于页面 @State 使用；kind 区分分支）。 */
export interface PeerResult {
  kind: string;
  error: string;
  errorCode: string;
  status: string;
  retryable: boolean;
  httpStatus: number;
  candidates: PeerCandidate[];
  peers: PeerGroup[];
  /** 顶层 ok 响应的 status / errorCode / retryable（如 unconfigured / peers_not_configured）。 */
  topStatus: string;
  topErrorCode: string;
  topRetryable: boolean;
}

export interface PeerSessionMeta {
  id: string;
  title: string;
  messageCount: number;
}

export interface PeerMessage {
  id: string;
  role: string;
  roleLabel: string;
  isUser: boolean;
  content: string;
  time: number;
}

/** 正文结果。 */
export interface PeerMessagesResult {
  kind: string;
  error: string;
  errorCode: string;
  status: string;
  retryable: boolean;
  httpStatus: number;
  candidates: PeerCandidate[];
  messages: PeerMessage[];
  session: PeerSessionMeta;
  peerId: string;
  effectiveProfile: string;
  sourceLabel: string;
}

/** 列表页展示用：peer 分组行。 */
export interface PeerGroupRow {
  key: string;
  name: string;
  peerKey: string;
  ok: boolean;
  stateLabel: string;
  status: string;
  errorCode: string;
  retryable: boolean;
  sessions: PeerSessionRow[];
}

export interface PeerSessionRow {
  id: string;
  title: string;
  preview: string;
  time: number;
  messageCount: number;
  pinned: boolean;
}

// ---------- 路径 / limit 规则 ----------

/** limit 规则：搜索非空 20，否则 4。 */
export function peerLimit(q: string): number {
  return q.trim().length > 0 ? PEER_LIMIT_SEARCH : PEER_LIMIT_IDLE;
}

/** GET /hub/peers/sessions?q=<q>&limit=<limit>（q 去首尾空白并编码；limit 未给/<=0 时按 peerLimit）。 */
export function peersSessionsPath(q: string, limit?: number): string {
  const k: string = q.trim();
  const lim: number = limit !== undefined && limit > 0 ? Math.floor(limit) : peerLimit(k);
  return '/hub/peers/sessions?q=' + encodeURIComponent(k) + '&limit=' + lim.toString();
}

/** GET /hub/peers/sessions/{peerKey}/messages?sid=<sid>。 */
export function peerMessagesPath(peerKey: string, sid: string): string {
  return '/hub/peers/sessions/' + encodeURIComponent(peerKey.trim()) + '/messages?sid=' +
    encodeURIComponent(sid.trim());
}

/** 调用正文接口用的 peer 标识：优先持久 peerId，缺省回落 name。 */
export function peerKeyOf(g: PeerGroup): string {
  return g.peerId.length > 0 ? g.peerId : g.name;
}

// ---------- 基础读取 ----------

function asRecord(value: Object | null | undefined): Record<string, Object> | null {
  if (value === undefined || value === null) {
    return null;
  }
  if (typeof value !== 'object' || Array.isArray(value)) {
    return null;
  }
  return value as Record<string, Object>;
}

function recText(rec: Record<string, Object> | null, key: string, max: number): string {
  if (rec === null) {
    return '';
  }
  const v: Object | undefined = rec[key];
  if (typeof v !== 'string') {
    return '';
  }
  const s: string = v.trim();
  return s.length > max ? s.substring(0, max) : s;
}

function recBool(rec: Record<string, Object> | null, key: string): boolean | undefined {
  if (rec === null) {
    return undefined;
  }
  const v: Object | undefined = rec[key];
  if (v === true) {
    return true;
  }
  if (v === false) {
    return false;
  }
  return undefined;
}

function recNumber(rec: Record<string, Object>, key: string): number {
  const v: Object | undefined = rec[key];
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
    return Math.floor(v);
  }
  if (typeof v === 'string' && v.trim().length > 0) {
    const n: number = Number(v.trim());
    if (!Number.isNaN(n) && Number.isFinite(n) && n > 0) {
      return Math.floor(n);
    }
  }
  return 0;
}

function recTime(rec: Record<string, Object>, keys: string[]): number {
  for (let i = 0; i < keys.length; i++) {
    const v: Object | undefined = rec[keys[i]];
    if (v !== undefined && v !== null) {
      const ms: number = parseTimeValue(v);
      if (ms > 0) {
        return ms;
      }
    }
  }
  return 0;
}

function recErrorText(rec: Record<string, Object> | null): string {
  const e: string = recText(rec, 'error', 240);
  return e.length > 0 ? e : recText(rec, 'detail', 240);
}

function recStatus(rec: Record<string, Object> | null, ok: boolean): string {
  const s: string = recText(rec, 'status', 40);
  if (s.length > 0) {
    return s;
  }
  return ok ? 'ok' : 'error';
}

function recRetryable(rec: Record<string, Object> | null, status: string): boolean {
  const v: boolean | undefined = recBool(rec, 'retryable');
  if (v !== undefined) {
    return v;
  }
  return status === 'unreachable';
}

function recObjectList(rec: Record<string, Object>, key: string): Object[] {
  const v: Object | undefined = rec[key];
  if (v === undefined || v === null || !Array.isArray(v)) {
    return [];
  }
  const arr: Object[] = v as Object[];
  const out: Object[] = [];
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item !== undefined && item !== null && typeof item === 'object' && !Array.isArray(item)) {
      out.push(item);
    }
  }
  return out;
}

// ---------- 候选（409 重名） ----------

export function normalizePeerCandidates(value: Object | undefined): PeerCandidate[] {
  const out: PeerCandidate[] = [];
  if (value === undefined || value === null || !Array.isArray(value)) {
    return out;
  }
  const arr: Object[] = value as Object[];
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    const r: Record<string, Object> = item as Record<string, Object>;
    const peerId: string = recText(r, 'peerId', 200);
    if (peerId.length === 0) {
      continue;
    }
    out.push({ peerId: peerId, name: recText(r, 'name', 120) });
  }
  return out;
}

export function peerCandidateText(candidates: PeerCandidate[]): string {
  const parts: string[] = [];
  for (let i = 0; i < candidates.length; i++) {
    const c: PeerCandidate = candidates[i];
    parts.push(c.name.length > 0 ? c.name + '（' + c.peerId + '）' : c.peerId);
  }
  return parts.join('、');
}

// ---------- 列表响应归一化 ----------

function makePeersResult(kind: string, error: string, errorCode: string, status: string,
  retryable: boolean, httpStatus: number, candidates: PeerCandidate[], peers: PeerGroup[],
  topStatus: string, topErrorCode: string, topRetryable: boolean): PeerResult {
  return {
    kind: kind,
    error: error,
    errorCode: errorCode,
    status: status,
    retryable: retryable,
    httpStatus: httpStatus,
    candidates: candidates,
    peers: peers,
    topStatus: topStatus,
    topErrorCode: topErrorCode,
    topRetryable: topRetryable
  };
}

function peersErrorResult(error: string, errorCode: string, status: string, retryable: boolean,
  httpStatus: number, candidates: PeerCandidate[]): PeerResult {
  return makePeersResult(PEER_KIND_ERROR, error, errorCode, status, retryable, httpStatus, candidates,
    [], '', '', false);
}

/** 网络层失败（没收到 HTTP 响应）：可重试，不报假空。 */
export function peerNetworkError(detail: string): PeerResult {
  const d: string = detail.trim();
  return peersErrorResult(PEER_ERR_LIST + '：' + (d.length > 0 ? d : '网络请求失败'), '', 'unreachable',
    true, 0, []);
}

function normalizePeerSession(item: Object): PeerSession | null {
  const r: Record<string, Object> = item as Record<string, Object>;
  const id: string = recText(r, 'id', 200);
  if (id.length === 0) {
    return null;
  }
  const count: number = recNumber(r, 'message_count');
  const title: string = recText(r, 'title', 240) || recText(r, 'summary', 240) ||
    recText(r, 'display_name', 120) || id.substring(0, 18) || '未命名会话';
  const preview: string = recText(r, 'preview', 300) || recText(r, 'summary', 300) ||
    (count > 0 ? '共 ' + count.toString() + ' 条消息' : '还没有消息');
  const time: number = recTime(r,
    ['last_activity_at', 'last_active_at', 'last_active', 'updated_at', 'started_at']);
  return {
    id: id,
    title: title,
    preview: preview,
    messageCount: count,
    time: time,
    pinned: r['pinned'] === true
  };
}

function normalizePeerSessions(rec: Record<string, Object>): PeerSession[] {
  const items: Object[] = recObjectList(rec, 'sessions');
  const out: PeerSession[] = [];
  for (let i = 0; i < items.length; i++) {
    const s: PeerSession | null = normalizePeerSession(items[i]);
    if (s !== null) {
      out.push(s);
    }
  }
  return out;
}

function normalizePeerGroup(item: Object): PeerGroup {
  const r: Record<string, Object> = item as Record<string, Object>;
  const errorCode: string = recText(r, 'errorCode', 80);
  const error: string = recText(r, 'error', 240);
  const rawOk: boolean | undefined = recBool(r, 'ok');
  const sessionsArray: Object | undefined = r['sessions'];
  const sessionsField: boolean = sessionsArray !== undefined && sessionsArray !== null &&
    Array.isArray(sessionsArray);
  const ok: boolean = rawOk === true ||
    (rawOk === undefined && errorCode.length === 0 && error.length === 0 && sessionsField);
  const name: string = recText(r, 'name', 120);
  const status: string = recStatus(r, ok);
  const sourceLabel: string = recText(r, 'sourceLabel', 120);
  const candidates: PeerCandidate[] = normalizePeerCandidates(r['peers']);
  return {
    name: name,
    url: recText(r, 'url', 512),
    ok: ok,
    error: error,
    sessions: normalizePeerSessions(r),
    peerId: recText(r, 'peerId', 200),
    effectiveProfile: recText(r, 'effectiveProfile', 120),
    sourceLabel: sourceLabel.length > 0 ? sourceLabel : name,
    status: status,
    errorCode: errorCode,
    retryable: recRetryable(r, status),
    candidates: candidates
  };
}

function ambiguousPeersResult(rec: Record<string, Object> | null, httpStatus: number): PeerResult {
  const err: string = recErrorText(rec);
  const cands: PeerCandidate[] = normalizePeerCandidates(rec === null ? undefined : rec['peers']);
  return makePeersResult(PEER_KIND_AMBIGUOUS, err.length > 0 ? err : PEER_ERR_AMBIGUOUS, 'peer_ambiguous',
    'ambiguous', false, httpStatus, cands, [], '', '', false);
}

/**
 * GET /hub/peers/sessions 响应归一化。httpStatus 为 0 且调用方未用 peerNetworkError 时也按 error 处理。
 * body 为 JSON.parse 后的对象（解析失败传 null）。
 */
export function normalizePeersResponse(httpStatus: number, body: Object | null): PeerResult {
  const rec: Record<string, Object> | null = asRecord(body);
  const errCode: string = recText(rec, 'errorCode', 80);
  const errText: string = recErrorText(rec);
  const peersRaw: Object | undefined = rec === null ? undefined : rec['peers'];
  const peersIsArray: boolean = peersRaw !== undefined && peersRaw !== null && Array.isArray(peersRaw);

  if (httpStatus === 401 || httpStatus === 403) {
    return makePeersResult(PEER_KIND_UNAUTHORIZED, errText.length > 0 ? errText : PEER_ERR_UNAUTHORIZED,
      errCode, 'unauthorized', false, httpStatus, [], [], '', '', false);
  }
  const okFalseWithPeers: boolean = peersIsArray && rec !== null && rec['ok'] === false;
  if (httpStatus === 409 || errCode === 'peer_ambiguous' || okFalseWithPeers) {
    return ambiguousPeersResult(rec, httpStatus);
  }
  if (httpStatus === 404 && errCode.length === 0) {
    return makePeersResult(PEER_KIND_UNSUPPORTED, PEER_ERR_UNSUPPORTED_LIST, '', 'unsupported', false,
      httpStatus, [], [], '', '', false);
  }
  if (httpStatus < 200 || httpStatus >= 300) {
    const rawStatus: string = recStatus(rec, false);
    const status: string = rawStatus === 'ok' ? 'error' : rawStatus;
    const error: string = errText.length > 0 ? errText :
      PEER_ERR_LIST + '（' + httpStatus.toString() + '）';
    return peersErrorResult(error, errCode, status, recRetryable(rec, rawStatus), httpStatus, []);
  }
  if (rec === null) {
    return peersErrorResult(PEER_ERR_FORMAT, '', 'error', false, httpStatus, []);
  }
  if (rec['ok'] === false || (errCode.length > 0 && !peersIsArray)) {
    const rawStatus: string = recStatus(rec, false);
    const status: string = rawStatus === 'ok' ? 'error' : rawStatus;
    const error: string = errText.length > 0 ? errText : PEER_ERR_LIST;
    const cands: PeerCandidate[] = normalizePeerCandidates(rec['peers']);
    return peersErrorResult(error, errCode, status, recRetryable(rec, rawStatus), httpStatus, cands);
  }
  if (!peersIsArray) {
    return peersErrorResult(PEER_ERR_FORMAT, '', 'error', false, httpStatus, []);
  }
  const rawPeers: Object[] = recObjectList(rec, 'peers');
  const groups: PeerGroup[] = [];
  for (let i = 0; i < rawPeers.length; i++) {
    groups.push(normalizePeerGroup(rawPeers[i]));
  }
  const topStatus: string = recStatus(rec, true);
  const topErrorCode: string = errCode;
  const topRetryable: boolean = recRetryable(rec, topStatus);
  return makePeersResult(PEER_KIND_OK, '', '', '', false, httpStatus, [], groups,
    topStatus, topErrorCode, topRetryable);
}

// ---------- 正文响应归一化 ----------

function emptyMeta(): PeerSessionMeta {
  return { id: '', title: '', messageCount: 0 };
}

function makeMessagesResult(kind: string, error: string, errorCode: string, status: string,
  retryable: boolean, httpStatus: number, candidates: PeerCandidate[], messages: PeerMessage[],
  session: PeerSessionMeta, peerId: string, effectiveProfile: string, sourceLabel: string): PeerMessagesResult {
  return {
    kind: kind,
    error: error,
    errorCode: errorCode,
    status: status,
    retryable: retryable,
    httpStatus: httpStatus,
    candidates: candidates,
    messages: messages,
    session: session,
    peerId: peerId,
    effectiveProfile: effectiveProfile,
    sourceLabel: sourceLabel
  };
}

function messagesErrorResult(error: string, errorCode: string, status: string, retryable: boolean,
  httpStatus: number, candidates: PeerCandidate[]): PeerMessagesResult {
  return makeMessagesResult(PEER_KIND_ERROR, error, errorCode, status, retryable, httpStatus, candidates,
    [], emptyMeta(), '', '', '');
}

/** 正文网络层失败。 */
export function peerMessagesNetworkError(detail: string): PeerMessagesResult {
  const d: string = detail.trim();
  return messagesErrorResult(PEER_ERR_MESSAGES + '：' + (d.length > 0 ? d : '网络请求失败'), '',
    'unreachable', true, 0, []);
}

function contentFromParts(arr: Object[], max: number): string {
  const parts: string[] = [];
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (typeof item === 'string') {
      const s: string = item.trim();
      if (s.length > 0) {
        parts.push(s);
      }
      continue;
    }
    const r: Record<string, Object> | null = asRecord(item);
    if (r === null) {
      continue;
    }
    const type: string = recText(r, 'type', 40).toLowerCase();
    if (type.length > 0 && type !== 'text' && type !== 'input_text' && type !== 'output_text') {
      continue;
    }
    const t: string = recText(r, 'text', max) || recText(r, 'content', max);
    if (t.length > 0) {
      parts.push(t);
    }
  }
  const joined: string = parts.join('\n');
  return joined.length > max ? joined.substring(0, max) : joined;
}

/** 消息正文纯文本：字符串 / 文本块数组（跳过非文本块）/ {text}；缺省回落 text/message/preview。 */
export function peerMessageContent(rec: Record<string, Object>): string {
  const max: number = 20000;
  const raw: Object | undefined = rec['content'];
  if (typeof raw === 'string') {
    const s: string = raw.trim();
    if (s.length > 0) {
      return s.length > max ? s.substring(0, max) : s;
    }
  } else if (raw !== undefined && raw !== null && Array.isArray(raw)) {
    const joined: string = contentFromParts(raw as Object[], max);
    if (joined.length > 0) {
      return joined;
    }
  } else {
    const r: Record<string, Object> | null = asRecord(raw);
    if (r !== null) {
      const inner: string = recText(r, 'text', max) || recText(r, 'content', max);
      if (inner.length > 0) {
        return inner;
      }
    }
  }
  return recText(rec, 'text', max) || recText(rec, 'message', max) || recText(rec, 'preview', max);
}

/** 角色中文标签：user→你、assistant→Hermes、system→系统、tool→工具、缺省→消息。 */
export function peerRoleLabel(role: string): string {
  const s: string = role.trim().toLowerCase();
  if (s === 'user' || s === 'human') {
    return '你';
  }
  if (s === 'assistant' || s === 'ai' || s === 'model') {
    return 'Hermes';
  }
  if (s === 'system') {
    return '系统';
  }
  if (s === 'tool' || s === 'function') {
    return '工具';
  }
  if (s.length === 0) {
    return '消息';
  }
  return role.trim();
}

function normalizePeerMessage(item: Object, index: number): PeerMessage {
  const r: Record<string, Object> = item as Record<string, Object>;
  let id: string = recText(r, 'id', 120);
  if (id.length === 0) {
    id = 'msg_' + index.toString();
  }
  const rawRole: string = recText(r, 'role', 40);
  const role: string = rawRole.toLowerCase();
  const time: number = recTime(r, ['timestamp', 'created_at', 'createdAt', 'at', 'time', 'updated_at']);
  return {
    id: id,
    role: role,
    roleLabel: peerRoleLabel(rawRole),
    isUser: role === 'user' || role === 'human',
    content: peerMessageContent(r),
    time: time
  };
}

function normalizePeerMessages(raw: Object[]): PeerMessage[] {
  const out: PeerMessage[] = [];
  for (let i = 0; i < raw.length; i++) {
    const item: Object = raw[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    out.push(normalizePeerMessage(item, out.length));
  }
  return out;
}

function normalizeSessionMeta(value: Object | undefined): PeerSessionMeta {
  const r: Record<string, Object> | null = asRecord(value);
  if (r === null) {
    return emptyMeta();
  }
  const id: string = recText(r, 'id', 200);
  const title: string = recText(r, 'title', 240) || recText(r, 'summary', 240) ||
    recText(r, 'display_name', 120) || id.substring(0, 18);
  return { id: id, title: title, messageCount: recNumber(r, 'message_count') };
}

function ambiguousMessagesResult(rec: Record<string, Object> | null, httpStatus: number): PeerMessagesResult {
  const err: string = recErrorText(rec);
  const cands: PeerCandidate[] = normalizePeerCandidates(rec === null ? undefined : rec['peers']);
  return makeMessagesResult(PEER_KIND_AMBIGUOUS, err.length > 0 ? err : PEER_ERR_AMBIGUOUS,
    'peer_ambiguous', 'ambiguous', false, httpStatus, cands, [], emptyMeta(), '', '', '');
}

/**
 * GET /hub/peers/sessions/{peer}/messages?sid=... 响应归一化。
 * 成功必须 2xx 且 body.ok === true 且 messages 为数组；否则按错误透传（不报假空）。
 */
export function normalizePeerMessagesResponse(httpStatus: number, body: Object | null): PeerMessagesResult {
  const rec: Record<string, Object> | null = asRecord(body);
  const errCode: string = recText(rec, 'errorCode', 80);
  const errText: string = recErrorText(rec);
  const peersRaw: Object | undefined = rec === null ? undefined : rec['peers'];
  const peersIsArray: boolean = peersRaw !== undefined && peersRaw !== null && Array.isArray(peersRaw);

  if (httpStatus === 401 || httpStatus === 403) {
    return makeMessagesResult(PEER_KIND_UNAUTHORIZED, errText.length > 0 ? errText : PEER_ERR_UNAUTHORIZED,
      errCode, 'unauthorized', false, httpStatus, [], [], emptyMeta(), '', '', '');
  }
  const okFalseWithPeers: boolean = peersIsArray && rec !== null && rec['ok'] === false;
  if (httpStatus === 409 || errCode === 'peer_ambiguous' || okFalseWithPeers) {
    return ambiguousMessagesResult(rec, httpStatus);
  }
  if (httpStatus === 404 && errCode.length === 0) {
    return makeMessagesResult(PEER_KIND_UNSUPPORTED, PEER_ERR_UNSUPPORTED_MESSAGES, '', 'unsupported',
      false, httpStatus, [], [], emptyMeta(), '', '', '');
  }
  if (httpStatus < 200 || httpStatus >= 300) {
    const rawStatus: string = recStatus(rec, false);
    const status: string = rawStatus === 'ok' ? 'error' : rawStatus;
    const error: string = errText.length > 0 ? errText :
      PEER_ERR_MESSAGES + '（' + httpStatus.toString() + '）';
    return messagesErrorResult(error, errCode, status, recRetryable(rec, rawStatus), httpStatus, []);
  }
  if (rec === null || rec['ok'] !== true) {
    const rawStatus: string = recStatus(rec, false);
    const status: string = rawStatus === 'ok' ? 'error' : rawStatus;
    const error: string = errText.length > 0 ? errText : PEER_ERR_MESSAGES;
    const cands: PeerCandidate[] = normalizePeerCandidates(rec === null ? undefined : rec['peers']);
    return messagesErrorResult(error, errCode, status, recRetryable(rec, rawStatus), httpStatus, cands);
  }
  const messagesRaw: Object | undefined = rec['messages'];
  if (messagesRaw === undefined || messagesRaw === null || !Array.isArray(messagesRaw)) {
    return messagesErrorResult(PEER_ERR_FORMAT, errCode, recStatus(rec, true), false, httpStatus, []);
  }
  const messages: PeerMessage[] = normalizePeerMessages(messagesRaw as Object[]);
  const session: PeerSessionMeta = normalizeSessionMeta(rec['session']);
  return makeMessagesResult(PEER_KIND_OK, '', '', recStatus(rec, true), recRetryable(rec, recStatus(rec, true)),
    httpStatus, [], messages, session, recText(rec, 'peerId', 200), recText(rec, 'effectiveProfile', 120),
    recText(rec, 'sourceLabel', 120));
}

// ---------- 错误文案 ----------

/** 对端错误码 → 中文文案（空串表示未知）。 */
export function peerErrorCodeText(errorCode: string): string {
  const c: string = errorCode.trim();
  if (c === 'peer_unreachable') {
    return '连不上这台电脑';
  }
  if (c === 'peer_timeout') {
    return '连接超时';
  }
  if (c === 'peer_rate_limited') {
    return '对端限流，请稍后重试';
  }
  if (c === 'peer_auth_failed') {
    return '对端登录已失效，请在对端重新登录';
  }
  if (c === 'peer_unsupported') {
    return '对端 Hub 版本较旧，不支持查看会话';
  }
  if (c === 'peer_not_configured') {
    return '未配置对端';
  }
  if (c === 'peer_token_unconfigured') {
    return '未配置对端令牌';
  }
  if (c === 'peer_config_invalid') {
    return '对端配置无效';
  }
  if (c === 'peer_db_unavailable') {
    return '对端会话库暂时不可用';
  }
  if (c === 'peer_session_not_found') {
    return '对端找不到该会话';
  }
  if (c === 'peer_error') {
    return '对端读取失败';
  }
  if (c === 'peer_ambiguous') {
    return PEER_ERR_AMBIGUOUS;
  }
  if (c === 'peers_not_configured') {
    return '未配置其他电脑';
  }
  return '';
}

/** 对端 status → 中文文案（空串表示未知/正常）。 */
export function peerErrorStatusText(status: string): string {
  const s: string = status.trim().toLowerCase();
  if (s === 'unconfigured') {
    return '未配置';
  }
  if (s === 'unreachable') {
    return '连不上这台电脑';
  }
  if (s === 'auth_failed') {
    return '对端登录已失效';
  }
  if (s === 'unsupported') {
    return '对端 Hub 版本较旧，不支持';
  }
  if (s === 'error') {
    return '读取失败';
  }
  return '';
}

/** peer 分组错误文案：errorCode 映射优先，其次 error 原文，其次 status 映射，最后「读取失败」。 */
export function peerGroupErrorText(g: PeerGroup): string {
  if (g.ok) {
    return '';
  }
  const byCode: string = peerErrorCodeText(g.errorCode);
  if (byCode.length > 0) {
    return byCode;
  }
  if (g.error.length > 0) {
    return g.error;
  }
  const byStatus: string = peerErrorStatusText(g.status);
  if (byStatus.length > 0) {
    return byStatus;
  }
  return '读取失败';
}

/** 列表顶层错误/提示文案；ok 时返回空串。unsupported 直接返回其说明。 */
export function peerListErrorText(result: PeerResult): string {
  if (result.kind === PEER_KIND_OK) {
    return '';
  }
  const err: string = result.error.length > 0 ? result.error : PEER_ERR_LIST;
  if (result.kind === PEER_KIND_AMBIGUOUS) {
    const c: string = peerCandidateText(result.candidates);
    return err + (c.length > 0 ? '（候选：' + c + '）' : '');
  }
  return err;
}

/** 正文错误/提示文案；ok 时返回空串。 */
export function peerMessagesErrorText(result: PeerMessagesResult): string {
  if (result.kind === PEER_KIND_OK) {
    return '';
  }
  const err: string = result.error.length > 0 ? result.error : PEER_ERR_MESSAGES;
  if (result.kind === PEER_KIND_AMBIGUOUS) {
    const c: string = peerCandidateText(result.candidates);
    return err + (c.length > 0 ? '（候选：' + c + '）' : '');
  }
  return err;
}

// ---------- 列表页展示：分组 / 状态 ----------

/** 按 peer 分组生成展示行：过滤本地已有会话、按 limit 截断；失败的对端保留（显示错误），
 *  正常但对本地无新会话的分组丢弃（与 Web 一致）。 */
export function buildPeerGroups(result: PeerResult, query: string, localIds: string[]): PeerGroupRow[] {
  const out: PeerGroupRow[] = [];
  if (result.kind !== PEER_KIND_OK) {
    return out;
  }
  const limit: number = peerLimit(query);
  for (let i = 0; i < result.peers.length; i++) {
    const g: PeerGroup = result.peers[i];
    const rows: PeerSessionRow[] = [];
    for (let j = 0; j < g.sessions.length && rows.length < limit; j++) {
      const s: PeerSession = g.sessions[j];
      if (localIds.indexOf(s.id) >= 0) {
        continue;
      }
      rows.push({
        id: s.id,
        title: s.title,
        preview: s.preview,
        time: s.time,
        messageCount: s.messageCount,
        pinned: s.pinned
      });
    }
    if (g.ok && rows.length === 0) {
      continue;
    }
    const displayName: string = g.sourceLabel.length > 0 ? g.sourceLabel :
      (g.name.length > 0 ? g.name : (g.url.length > 0 ? g.url : '其他电脑'));
    out.push({
      key: (g.peerId.length > 0 ? g.peerId : g.name) + '|' + g.url,
      name: displayName,
      peerKey: peerKeyOf(g),
      ok: g.ok,
      stateLabel: peerGroupErrorText(g),
      status: g.status,
      errorCode: g.errorCode,
      retryable: g.retryable,
      sessions: rows
    });
  }
  return out;
}

/**
 * 区块状态：unsupported（旧 Hub 不支持）/ unauthorized（401/403）/ ambiguous（重名）/
 * error（其它失败）/ unconfigured（未配置对端或 peers 为空）/ nomatch（搜索无匹配）/
 * empty（有对端但本页无可见会话，UI 可隐藏）/ ok（有分组可展示）。
 */
export function peerSectionState(result: PeerResult, query: string, localIds: string[]): string {
  if (result.kind === PEER_KIND_UNSUPPORTED) {
    return 'unsupported';
  }
  if (result.kind === PEER_KIND_UNAUTHORIZED) {
    return 'unauthorized';
  }
  if (result.kind === PEER_KIND_AMBIGUOUS) {
    return 'ambiguous';
  }
  if (result.kind !== PEER_KIND_OK) {
    return 'error';
  }
  if (result.peers.length === 0) {
    return 'unconfigured';
  }
  const groups: PeerGroupRow[] = buildPeerGroups(result, query, localIds);
  if (groups.length === 0) {
    return query.trim().length > 0 ? 'nomatch' : 'empty';
  }
  return 'ok';
}

/** 非分组态（unsupported/unauthorized/ambiguous/error/unconfigured/nomatch）的展示文案。 */
export function peerSectionNote(state: string, result: PeerResult): string {
  if (state === 'ok') {
    return '';
  }
  if (state === 'unconfigured') {
    return PEER_NOTE_UNCONFIGURED;
  }
  if (state === 'nomatch') {
    return PEER_NOTE_NOMATCH;
  }
  if (state === 'empty') {
    return '';
  }
  const err: string = peerListErrorText(result);
  if (state === 'unsupported') {
    return err.length > 0 ? err : PEER_ERR_UNSUPPORTED_LIST;
  }
  if (state === 'unauthorized') {
    return err.length > 0 ? err : PEER_ERR_UNAUTHORIZED;
  }
  if (state === 'ambiguous') {
    return err.length > 0 ? err : PEER_ERR_AMBIGUOUS;
  }
  return err.length > 0 ? err : PEER_ERR_LIST;
}
