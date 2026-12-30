/**
 * M8 纯逻辑（不依赖系统 Kit，可被 Node 26 type stripping 测试）：
 * - 历史消息 REST 兜底：路径、应答解析、何时需要兜底（快照空/省略/少于 message_count）
 * - 会话列表离线缓存：按 host+profile 作用域、≤200 条关键字段、读写/清理 JSON 存储
 * - 失败消息状态文案与「回执不明需二次确认」判定
 */
import { RestHistoryMessage, RestHistoryPage, ResumeSnapshot } from '../model/ChatModels';
import { SessionItem } from '../model/Models';

// ---------- 历史消息 REST 兜底 + 分页 ----------

/** 每页条数（与 Android HISTORY_PAGE_SIZE 一致；端点 limit 有效范围 1..500） */
export const REST_HISTORY_PAGE_SIZE = 100;
export const REST_HISTORY_MAX_LIMIT = 500;

/**
 * GET /api/sessions/{id}/messages?limit=&order=latest[&before_cursor=]
 * 真实网关（Hub 0.1.3 实测，见 Android M8）：不传 order 默认返回最早一页；
 * 必须显式 order=latest 才是最新页；更早一页用 before_cursor=pagination.next_cursor。
 * profile 由 HubHttp includeProfile 追加。
 */
export function restMessagesPath(sessionId: string, limit: number = REST_HISTORY_PAGE_SIZE,
  beforeCursor: string = ''): string {
  let n: number = Math.floor(limit);
  if (!Number.isFinite(n) || n < 1) {
    n = 1;
  } else if (n > REST_HISTORY_MAX_LIMIT) {
    n = REST_HISTORY_MAX_LIMIT;
  }
  let path: string = '/api/sessions/' + encodeURIComponent(sessionId) + '/messages' +
    '?limit=' + n.toString() + '&order=latest';
  const cursor: string = typeof beforeCursor === 'string' ? beforeCursor.trim() : '';
  if (cursor.length > 0) {
    path += '&before_cursor=' + encodeURIComponent(cursor);
  }
  return path;
}

interface RestMessageWire {
  role?: string | null;
  kind?: string | null;
  content?: string | Object | null;
  text?: string | null;
  timestamp?: number | string | null;
  created_at?: number | string | null;
  row_id?: number | null;
  rowId?: number | null;
  submission_id?: string | null;
  submissionId?: string | null;
  client_id?: string | null;
  clientId?: string | null;
}

interface RestPaginationWire {
  has_more?: boolean | number | string | null;
  hasMore?: boolean | number | string | null;
  next_cursor?: string | number | null;
  nextCursor?: string | number | null;
}

interface RestMessagesBodyWire {
  messages?: RestMessageWire[] | null;
  items?: RestMessageWire[] | null;
  pagination?: RestPaginationWire | null;
  has_more?: boolean | number | string | null;
  next_cursor?: string | number | null;
}

function wireString(v: Object | undefined | null): string {
  return typeof v === 'string' ? v : '';
}

function wireText(content: Object | undefined | null): string {
  if (content === undefined || content === null) {
    return '';
  }
  if (typeof content === 'string') {
    return content;
  }
  if (Array.isArray(content)) {
    const parts: Object[] = content as Object[];
    let out: string = '';
    for (let i = 0; i < parts.length; i++) {
      const part: Object = parts[i];
      if (typeof part === 'string') {
        out += part as string;
      } else if (part !== undefined && part !== null && typeof part === 'object') {
        const rec: Record<string, Object> = part as Record<string, Object>;
        const piece: string = wireString(rec['text']);
        if (piece.length > 0) {
          out += piece;
        }
      }
    }
    return out;
  }
  if (typeof content === 'object') {
    const rec: Record<string, Object> = content as Record<string, Object>;
    return wireString(rec['text']);
  }
  return '';
}

function parseTimestamp(v: Object | undefined | null): number {
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
    return v < 100000000000 ? v * 1000 : v;
  }
  if (typeof v === 'string' && v.trim().length > 0) {
    const t: number = Date.parse(v);
    if (!Number.isNaN(t) && t > 0) {
      return t;
    }
  }
  return 0;
}

function positiveInt(v: Object | undefined | null): number {
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
    return Math.floor(v);
  }
  return 0;
}

function restWireToMessage(w: RestMessageWire): RestHistoryMessage | null {
  if (w === undefined || w === null) {
    return null;
  }
  let role: string = wireString(w.role).toLowerCase();
  if (role.length === 0) {
    role = wireString(w.kind).toLowerCase();
  }
  if (role !== 'user' && role !== 'assistant') {
    return null;
  }
  let text: string = wireText(w.content);
  if (text.length === 0) {
    text = wireString(w.text);
  }
  if (text.length === 0) {
    return null;
  }
  let rowId: number = positiveInt(w.row_id);
  if (rowId === 0) {
    rowId = positiveInt(w.rowId);
  }
  let submissionId: string = wireString(w.submission_id);
  if (submissionId.length === 0) {
    submissionId = wireString(w.submissionId);
  }
  if (submissionId.length === 0) {
    submissionId = wireString(w.client_id);
  }
  if (submissionId.length === 0) {
    submissionId = wireString(w.clientId);
  }
  let ts: number = parseTimestamp(w.timestamp);
  if (ts === 0) {
    ts = parseTimestamp(w.created_at);
  }
  const msg: RestHistoryMessage = {
    role: role,
    text: text,
    timestamp: ts,
    rowId: rowId,
    submissionId: submissionId
  };
  return msg;
}

function flagValue(v: boolean | number | string | null | undefined): boolean {
  if (v === true || v === 1) {
    return true;
  }
  if (typeof v === 'string') {
    const s: string = v.trim().toLowerCase();
    return s === 'true' || s === '1';
  }
  return false;
}

function cursorValue(v: string | number | null | undefined): string {
  if (typeof v === 'string') {
    return v.trim();
  }
  if (typeof v === 'number' && Number.isFinite(v)) {
    return v.toString();
  }
  return '';
}

interface ParsedPageDraft {
  messages: RestHistoryMessage[];
  rawHasMore: boolean;
  nextCursor: string;
}

/**
 * 解析 GET /api/sessions/{id}/messages 一页：
 * - 消息兼容 {messages:[…]} / {items:[…]} / 裸数组；role 或 kind；content 或 text；
 *   时间戳 timestamp / created_at（秒级自动转毫秒）。
 * - 分页读取 pagination.has_more / pagination.next_cursor（缺失/类型异常宽容为 false/''；
 *   pagination 缺失时也接受顶层 has_more / next_cursor）。
 * - hasMore 取有效值：has_more 为真且 next_cursor 非空（与 Android historyHasMore 一致）。
 */
export function parseRestHistoryPage(raw: string): RestHistoryPage {
  const draft: ParsedPageDraft = parseRestPageDraft(raw);
  const page: RestHistoryPage = {
    messages: draft.messages,
    hasMore: draft.rawHasMore && draft.nextCursor.length > 0,
    nextCursor: draft.nextCursor
  };
  return page;
}

function parseRestPageDraft(raw: string): ParsedPageDraft {
  const out: RestHistoryMessage[] = [];
  const draft: ParsedPageDraft = { messages: out, rawHasMore: false, nextCursor: '' };
  let parsed: Object | null = null;
  try {
    parsed = JSON.parse(raw) as Object;
  } catch (err) {
    return draft;
  }
  if (parsed === null || parsed === undefined) {
    return draft;
  }
  let list: Object[] = [];
  if (Array.isArray(parsed)) {
    list = parsed as Object[];
  } else if (typeof parsed === 'object') {
    const body: RestMessagesBodyWire = parsed as RestMessagesBodyWire;
    if (body.messages !== undefined && body.messages !== null) {
      list = body.messages as Object[];
    } else if (body.items !== undefined && body.items !== null) {
      list = body.items as Object[];
    }
    // 分页信息：pagination 优先，缺失时回退顶层字段；任何字段缺失/畸形都不报错
    let rawHas: boolean | number | string | null | undefined = undefined;
    let rawCursor: string | number | null | undefined = undefined;
    if (body.pagination !== undefined && body.pagination !== null &&
      typeof body.pagination === 'object' && !Array.isArray(body.pagination)) {
      const pag: RestPaginationWire = body.pagination as RestPaginationWire;
      rawHas = pag.has_more !== undefined && pag.has_more !== null ? pag.has_more : pag.hasMore;
      rawCursor = pag.next_cursor !== undefined && pag.next_cursor !== null ? pag.next_cursor : pag.nextCursor;
    } else {
      rawHas = body.has_more;
      rawCursor = body.next_cursor;
    }
    draft.rawHasMore = flagValue(rawHas);
    draft.nextCursor = cursorValue(rawCursor);
  }
  for (let i = 0; i < list.length; i++) {
    const item: Object = list[i];
    if (item === undefined || item === null || typeof item !== 'object') {
      continue;
    }
    const msg: RestHistoryMessage | null = restWireToMessage(item as RestMessageWire);
    if (msg !== null) {
      out.push(msg);
    }
  }
  return draft;
}

/** 仅消息列表（兼容旧调用；分页信息用 parseRestHistoryPage）。 */
export function parseRestMessages(raw: string): RestHistoryMessage[] {
  return parseRestPageDraft(raw).messages;
}

/**
 * 进入会话 resume 后是否需要 REST 兜底：
 * - messages_omitted === true → 需要；
 * - messages 缺失（undefined/null）→ 需要；
 * - messages 为空且 message_count 未知或 > 0 → 需要（message_count===0 的空会话不需要）；
 * - messages 条数少于 message_count → 需要。
 */
export function snapshotNeedsRestHistory(snapshot: ResumeSnapshot): boolean {
  if (snapshot.messages_omitted === true) {
    return true;
  }
  const count: number = typeof snapshot.message_count === 'number' && snapshot.message_count >= 0 ?
    snapshot.message_count : -1;
  if (snapshot.messages === undefined || snapshot.messages === null) {
    return true;
  }
  const len: number = snapshot.messages.length;
  if (len === 0) {
    return count !== 0;
  }
  if (count >= 0 && len < count) {
    return true;
  }
  return false;
}

// ---------- 会话列表离线缓存（按 host+profile，≤200 条关键字段，无正文） ----------

export const SESSION_CACHE_MAX = 200;
export const SESSION_CACHE_VERSION = 1;

export interface SessionCacheEntry {
  scope: string;
  at: number;
  sessions: SessionItem[];
}

interface SessionCacheEntryWire {
  scope?: string | null;
  at?: number | null;
  sessions?: SessionItem[] | null;
}

interface SessionCacheStoreWire {
  version?: number | null;
  entries?: SessionCacheEntryWire[] | null;
}

function cleanScopePart(v: string): string {
  const s: string = v.trim();
  return s.length > 0 ? s : 'default';
}

export function sessionCacheScope(hostId: string, profile: string): string {
  return cleanScopePart(hostId) + ':' + cleanScopePart(profile);
}

function hostIdOfScope(scope: string): string {
  const idx: number = scope.indexOf(':');
  return idx > 0 ? scope.substring(0, idx) : scope;
}

function trimmedString(v: string | undefined, max: number): string | undefined {
  if (v === undefined || v === null) {
    return undefined;
  }
  const s: string = v.trim();
  if (s.length === 0) {
    return undefined;
  }
  return s.length > max ? s.substring(0, max) : s;
}

function finiteNumber(v: number | undefined): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) ? v : undefined;
}

/** 只保留列表关键字段（无正文），标题截断到 200 字符。 */
export function slimSessionForCache(s: SessionItem): SessionItem {
  const item: SessionItem = {
    id: s.id
  };
  const title: string | undefined = trimmedString(s.title, 200);
  if (title !== undefined) {
    item.title = title;
  }
  const messageCount: number | undefined = finiteNumber(s.message_count);
  if (messageCount !== undefined) {
    item.message_count = messageCount;
  }
  if (typeof s.running === 'boolean') {
    item.running = s.running;
  }
  const lastActive: number | undefined = finiteNumber(s.last_active_at);
  if (lastActive !== undefined) {
    item.last_active_at = lastActive;
  }
  const startedAt: number | undefined = finiteNumber(s.started_at);
  if (startedAt !== undefined) {
    item.started_at = startedAt;
  }
  const source: string | undefined = trimmedString(s.source, 40);
  if (source !== undefined) {
    item.source = source;
  }
  const model: string | undefined = trimmedString(s.model, 120);
  if (model !== undefined) {
    item.model = model;
  }
  const profile: string | undefined = trimmedString(s.profile, 80);
  if (profile !== undefined) {
    item.profile = profile;
  }
  if (typeof s.pinned === 'boolean') {
    item.pinned = s.pinned;
  }
  if (typeof s.archived === 'boolean') {
    item.archived = s.archived;
  }
  return item;
}

export function slimSessionsForCache(sessions: SessionItem[]): SessionItem[] {
  const out: SessionItem[] = [];
  const limit: number = sessions.length > SESSION_CACHE_MAX ? SESSION_CACHE_MAX : sessions.length;
  for (let i = 0; i < limit; i++) {
    const s: SessionItem = sessions[i];
    if (s === undefined || s === null || typeof s.id !== 'string' || s.id.length === 0) {
      continue;
    }
    out.push(slimSessionForCache(s));
  }
  return out;
}

function parseSessionItemWire(raw: SessionItem): SessionItem | null {
  if (raw === undefined || raw === null || typeof raw.id !== 'string' || raw.id.length === 0) {
    return null;
  }
  return slimSessionForCache(raw);
}

export function parseSessionCacheEntries(raw: string): SessionCacheEntry[] {
  const out: SessionCacheEntry[] = [];
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') {
      return out;
    }
    const store: SessionCacheStoreWire = parsed as SessionCacheStoreWire;
    if (store.entries === undefined || store.entries === null) {
      return out;
    }
    for (let i = 0; i < store.entries.length; i++) {
      const w: SessionCacheEntryWire = store.entries[i];
      if (w === undefined || w === null || typeof w.scope !== 'string' || w.scope.length === 0) {
        continue;
      }
      const list: SessionItem[] = [];
      const rawList: SessionItem[] = w.sessions !== undefined && w.sessions !== null ? w.sessions : [];
      for (let j = 0; j < rawList.length && list.length < SESSION_CACHE_MAX; j++) {
        const s: SessionItem | null = parseSessionItemWire(rawList[j]);
        if (s !== null) {
          list.push(s);
        }
      }
      const entry: SessionCacheEntry = {
        scope: w.scope,
        at: typeof w.at === 'number' && Number.isFinite(w.at) ? w.at : 0,
        sessions: list
      };
      out.push(entry);
    }
  } catch (err) {
    return [];
  }
  return out;
}

export function serializeSessionCacheEntries(entries: SessionCacheEntry[]): string {
  const store: Record<string, Object> = {};
  const wireEntries: SessionCacheEntry[] = [];
  for (let i = 0; i < entries.length; i++) {
    const e: SessionCacheEntry = entries[i];
    const entry: SessionCacheEntry = {
      scope: e.scope,
      at: e.at,
      sessions: slimSessionsForCache(e.sessions)
    };
    wireEntries.push(entry);
  }
  store['version'] = SESSION_CACHE_VERSION;
  store['entries'] = wireEntries;
  return JSON.stringify(store);
}

export function readSessionCacheEntryFromStore(raw: string, hostId: string, profile: string): SessionCacheEntry | null {
  const scope: string = sessionCacheScope(hostId, profile);
  const entries: SessionCacheEntry[] = parseSessionCacheEntries(raw);
  for (let i = 0; i < entries.length; i++) {
    if (entries[i].scope === scope) {
      return entries[i];
    }
  }
  return null;
}

/** 替换该 host+profile 的缓存桶（≤200 条），其他作用域保留。 */
export function upsertSessionCacheStore(raw: string, hostId: string, profile: string,
  sessions: SessionItem[], nowMs: number): string {
  const scope: string = sessionCacheScope(hostId, profile);
  const entries: SessionCacheEntry[] = parseSessionCacheEntries(raw);
  const kept: SessionCacheEntry[] = [];
  for (let i = 0; i < entries.length; i++) {
    if (entries[i].scope !== scope) {
      kept.push(entries[i]);
    }
  }
  kept.push({
    scope: scope,
    at: nowMs > 0 ? nowMs : 0,
    sessions: slimSessionsForCache(sessions)
  });
  return serializeSessionCacheEntries(kept);
}

/** 清除某台电脑的全部 profile 缓存；其他电脑保留。 */
export function removeSessionCacheHostFromStore(raw: string, hostId: string): string {
  const target: string = cleanScopePart(hostId);
  const entries: SessionCacheEntry[] = parseSessionCacheEntries(raw);
  const kept: SessionCacheEntry[] = [];
  for (let i = 0; i < entries.length; i++) {
    if (hostIdOfScope(entries[i].scope) !== target) {
      kept.push(entries[i]);
    }
  }
  return serializeSessionCacheEntries(kept);
}

// ---------- 失败消息状态 / queued 文案 / 重试确认 ----------

export function messageStatusLabel(status: string, outboxStatus: string): string {
  if (status === 'sending') {
    return '发送中…';
  }
  if (status === 'queued') {
    return '排队中';
  }
  if (status === 'failed') {
    return outboxStatus === 'unknown' ? '发送失败（回执不明）' : '发送失败（已被拒绝）';
  }
  return '';
}

/** 回执不明（unknown）重发前必须二次确认；明确拒绝（failed）可直接重试。 */
export function retryNeedsConfirm(outboxStatus: string): boolean {
  return outboxStatus === 'unknown';
}
