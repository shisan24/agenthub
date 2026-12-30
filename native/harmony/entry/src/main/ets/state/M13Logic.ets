/**
 * M13 纯逻辑（不依赖系统 Kit，可被 tools/m13-logic-tests.mjs 用 Node type stripping 测试）：
 * - 跨会话待办收件箱：session.active_list / session.events.since(open_requests) 解析与摘要
 * - 与当前会话 approvals 合并去重、跨会话过滤、统一角标计数
 * - 持久化（preferences：按 host+profile、≤100 条、无 raw 大正文）
 * - 轮询节流判定、RPC 参数/超时常量、错误/部分失败文案
 * - 新发现非当前会话项的通知筛选键
 */

// ---------- 常量 ----------

export const INBOX_POLL_INTERVAL_MS: number = 30000;
export const INBOX_RPC_TIMEOUT_MS: number = 8000;
export const INBOX_LAST_SEEN: number = 2147483647;
export const INBOX_MAX_CONCURRENCY: number = 4;
export const INBOX_CACHE_MAX: number = 100;
export const INBOX_CACHE_VERSION: number = 1;
export const INBOX_SUMMARY_MAX: number = 140;
export const INBOX_BODY_MAX: number = 120;

export const INBOX_METHOD_APPROVAL: string = 'approval';
export const INBOX_METHOD_CLARIFY: string = 'clarify';
export const INBOX_METHOD_OTHER: string = 'other';

export const INBOX_ERROR_ALL_FAILED: string = '跨会话请求查询不可用（网关可能较旧）';
export const INBOX_ERROR_ACTIVE_LIST_FAILED: string = '获取活跃会话失败';
export const INBOX_ERROR_ACTIVE_LIST_BAD: string = '活跃会话列表响应异常';
export const INBOX_ERROR_REFRESH_FAILED: string = '刷新待处理请求失败';
export const INBOX_ACTIVE_LIST_FALLBACK: string = '这台电脑可能还不支持';

// ---------- 类型 ----------

export interface PendingInboxItem {
  id: string;
  sessionId: string;
  sessionTitle: string;
  /** approval | clarify | other */
  method: string;
  summary: string;
  createdAt: number;
  /** 原始 open_requests 项（仅内存保留；持久化时剥离） */
  raw?: Record<string, Object>;
}

export interface InboxSummary {
  method: string;
  summary: string;
}

export interface ActiveSessionRow {
  sid: string;
  title: string;
  status: string;
}

export interface PendingRefSource {
  sessionId: string;
  ids: string[];
}

export interface PendingRequestEntry {
  sessionId: string;
  ids: string[];
}

export interface InboxCacheEntry {
  scope: string;
  at: number;
  items: PendingInboxItem[];
}

// ---------- 通用解析 ----------

function isRecord(v: Object | undefined | null): boolean {
  return v !== undefined && v !== null && typeof v === 'object' && !Array.isArray(v);
}

function asRecord(v: Object | undefined | null): Record<string, Object> | null {
  if (!isRecord(v)) {
    return null;
  }
  return v as Record<string, Object>;
}

function strField(rec: Record<string, Object> | null, key: string): string {
  if (rec === null) {
    return '';
  }
  const v: Object | undefined = rec[key];
  return typeof v === 'string' ? v as string : '';
}

function scalarString(v: Object | undefined | null): string {
  if (typeof v === 'string') {
    return v as string;
  }
  if (typeof v === 'number' && Number.isFinite(v as number)) {
    return (v as number).toString();
  }
  return '';
}

function firstStr(rec: Record<string, Object> | null, keys: string[]): string {
  if (rec === null) {
    return '';
  }
  for (let i = 0; i < keys.length; i++) {
    const s: string = strField(rec, keys[i]).trim();
    if (s.length > 0) {
      return s;
    }
  }
  return '';
}

function timestampOf(v: Object | undefined | null): number {
  if (typeof v === 'number' && Number.isFinite(v as number) && (v as number) > 0) {
    const n: number = v as number;
    return n < 100000000000 ? Math.floor(n * 1000) : Math.floor(n);
  }
  if (typeof v === 'string' && (v as string).trim().length > 0) {
    const s: string = (v as string).trim();
    const n: number = Number(s);
    if (Number.isFinite(n) && n > 0) {
      return n < 100000000000 ? Math.floor(n * 1000) : Math.floor(n);
    }
    const parsed: number = Date.parse(s);
    if (!Number.isNaN(parsed) && parsed > 0) {
      return parsed;
    }
  }
  return 0;
}

function storedMs(v: Object | undefined | null): number {
  if (typeof v === 'number' && Number.isFinite(v as number) && (v as number) > 0) {
    return Math.floor(v as number);
  }
  if (typeof v === 'string' && (v as string).trim().length > 0) {
    const n: number = Number((v as string).trim());
    if (Number.isFinite(n) && n > 0) {
      return Math.floor(n);
    }
  }
  return 0;
}

function oneLine(text: string): string {
  return text.replace(/\s+/g, ' ').trim();
}

/** 压成单行并截断到 max 字（先折叠空白再截断）。 */
export function clipInboxText(text: string, max: number = INBOX_SUMMARY_MAX): string {
  const s: string = oneLine(typeof text === 'string' ? text : '');
  if (max <= 0) {
    return s;
  }
  return s.length > max ? s.substring(0, max) : s;
}

// ---------- 摘要 / 待办项解析 ----------

export function inboxMethodOf(methodRaw: string): string {
  const m: string = typeof methodRaw === 'string' ? methodRaw.trim().toLowerCase() : '';
  if (m === 'clarify' || m.startsWith('clarify.')) {
    return INBOX_METHOD_CLARIFY;
  }
  if (m === 'approval' || m.startsWith('approval.')) {
    return INBOX_METHOD_APPROVAL;
  }
  return INBOX_METHOD_OTHER;
}

/** 从 (method, params) 生成列表摘要：approval 取 description/command，clarify 取前 1-2 个问题。 */
export function summarizePendingRequest(methodRaw: string, params: Record<string, Object> | null): InboxSummary {
  const p: Record<string, Object> = params !== null ? params : {};
  const method: string = inboxMethodOf(methodRaw);
  if (method === INBOX_METHOD_CLARIFY) {
    const texts: string[] = [];
    const qsVal: Object | undefined = p['questions'];
    if (Array.isArray(qsVal)) {
      const qs: Object[] = qsVal as Object[];
      for (let i = 0; i < qs.length; i++) {
        const q: Object = qs[i];
        let t: string = '';
        if (typeof q === 'string') {
          t = (q as string).trim();
        } else {
          const qr: Record<string, Object> | null = asRecord(q);
          t = firstStr(qr, ['question', 'text', 'prompt']);
        }
        if (t.length > 0) {
          texts.push(t);
        }
      }
    }
    const headSrc: string = texts.length > 0 ? texts.slice(0, 2).join(' / ') : '';
    const head: string = clipInboxText(headSrc, INBOX_SUMMARY_MAX);
    const more: string = texts.length > 2 ? (' 等 ' + texts.length.toString() + ' 个问题') : '';
    const single: string = clipInboxText(firstStr(p, ['question', 'prompt', 'description']), INBOX_SUMMARY_MAX);
    const body: string = head.length > 0 ? head : (single.length > 0 ? single : '需要你回答一个问题');
    return { method: method, summary: body + more };
  }
  if (method === INBOX_METHOD_APPROVAL) {
    const desc: string = clipInboxText(firstStr(p, ['description', 'reason', 'title']), INBOX_BODY_MAX);
    const cmd: string = clipInboxText(firstStr(p, ['command', 'cmd']), INBOX_BODY_MAX);
    const tool: string = desc.length === 0 && cmd.length === 0 ?
      clipInboxText(strField(p, 'tool_name'), 60) : '';
    const parts: string[] = [];
    if (desc.length > 0) {
      parts.push(desc);
    }
    if (cmd.length > 0) {
      parts.push('$ ' + cmd);
    }
    if (tool.length > 0) {
      parts.push('工具：' + tool);
    }
    const joined: string = parts.join(' · ');
    return { method: method, summary: joined.length > 0 ? joined : '请求批准一个操作' };
  }
  const desc: string = clipInboxText(
    firstStr(p, ['description', 'command', 'question', 'prompt', 'title', 'tool_name']), INBOX_SUMMARY_MAX);
  const fallbackName: string = typeof methodRaw === 'string' && methodRaw.trim().length > 0 ? methodRaw.trim() : '请求';
  return { method: method, summary: desc.length > 0 ? desc : (fallbackName + ' · 需要你处理') };
}

/** open_requests 单项 → 收件箱项；缺 id 返回 null。保留 raw payload（仅内存）。 */
export function inboxItemFromOpenRequest(sid: string, title: string, r: Record<string, Object> | null): PendingInboxItem | null {
  if (r === null) {
    return null;
  }
  const id: string = scalarString(r['id']).trim();
  if (id.length === 0) {
    return null;
  }
  const methodRaw: string = strField(r, 'method');
  const pRec: Record<string, Object> | null = asRecord(r['params']);
  const p: Record<string, Object> = pRec !== null ? pRec : {};
  const sum: InboxSummary = summarizePendingRequest(methodRaw, p);
  let realSid: string = strField(r, 'session_id').trim();
  if (realSid.length === 0) {
    realSid = strField(p, 'session_id').trim();
  }
  if (realSid.length === 0) {
    realSid = typeof sid === 'string' ? sid.trim() : '';
  }
  let created: number = timestampOf(r['created_at']);
  if (created === 0) {
    created = timestampOf(p['created_at']);
  }
  const item: PendingInboxItem = {
    id: id,
    sessionId: realSid,
    sessionTitle: typeof title === 'string' ? title.trim() : '',
    method: sum.method === INBOX_METHOD_CLARIFY ? INBOX_METHOD_CLARIFY : sum.method,
    summary: sum.summary,
    createdAt: created,
    raw: r
  };
  return item;
}

/** 解析 session.active_list 应答：{sessions:[...]}；非数组返回 null（响应异常）。 */
export function parseActiveSessions(res: Record<string, Object> | null): ActiveSessionRow[] | null {
  if (res === null) {
    return null;
  }
  const sv: Object | undefined = res['sessions'];
  if (sv === undefined || sv === null || !Array.isArray(sv)) {
    return null;
  }
  const arr: Object[] = sv as Object[];
  const out: ActiveSessionRow[] = [];
  for (let i = 0; i < arr.length; i++) {
    const rec: Record<string, Object> | null = asRecord(arr[i]);
    if (rec === null) {
      continue;
    }
    let sid: string = strField(rec, 'id').trim();
    if (sid.length === 0) {
      sid = strField(rec, 'session_key').trim();
    }
    if (sid.length === 0) {
      continue;
    }
    const row: ActiveSessionRow = {
      sid: sid,
      title: strField(rec, 'title').trim(),
      status: strField(rec, 'status').trim()
    };
    out.push(row);
  }
  return out;
}

/** 只轮询 waiting 或空状态的会话（与 Web 一致）。 */
export function pollableSessions(rows: ActiveSessionRow[]): ActiveSessionRow[] {
  const out: ActiveSessionRow[] = [];
  for (let i = 0; i < rows.length; i++) {
    const st: string = rows[i].status.trim().toLowerCase();
    if (st.length === 0 || st === 'waiting') {
      out.push(rows[i]);
    }
  }
  return out;
}

/** 解析 session.events.since 的 open_requests；缺失/非数组返回 null（该会话拉取失败）。 */
export function parseOpenRequests(res: Record<string, Object> | null): Record<string, Object>[] | null {
  if (res === null) {
    return null;
  }
  const ov: Object | undefined = res['open_requests'];
  if (ov === undefined || ov === null || !Array.isArray(ov)) {
    return null;
  }
  const arr: Object[] = ov as Object[];
  const out: Record<string, Object>[] = [];
  for (let i = 0; i < arr.length; i++) {
    const rec: Record<string, Object> | null = asRecord(arr[i]);
    if (rec === null) {
      continue;
    }
    const id: string = scalarString(rec['id']).trim();
    if (id.length === 0) {
      continue;
    }
    out.push(rec);
  }
  return out;
}

// ---------- 合并 / 去重 / 计数 ----------

function hasString(arr: string[], value: string): boolean {
  for (let i = 0; i < arr.length; i++) {
    if (arr[i] === value) {
      return true;
    }
  }
  return false;
}

function cleanIds(ids: string[]): string[] {
  const out: string[] = [];
  if (ids === undefined || ids === null) {
    return out;
  }
  for (let i = 0; i < ids.length; i++) {
    const s: string = typeof ids[i] === 'string' ? ids[i].trim() : '';
    if (s.length > 0 && !hasString(out, s)) {
      out.push(s);
    }
  }
  return out;
}

function idListContains(ids: string[], value: string): boolean {
  return value.length > 0 && hasString(ids, value);
}

function idsIntersect(a: string[], b: string[]): boolean {
  for (let i = 0; i < a.length; i++) {
    if (hasString(b, a[i])) {
      return true;
    }
  }
  return false;
}

/**
 * 服务端轮询结果 + 本地当前会话卡片合并：
 * - 按 id 去重（服务端优先，先到先得）；
 * - 已成功拉取 open_requests 的会话里，服务端已不存在的 srq-* 本地卡片视为已结束（Web 行为）；
 * - 按 createdAt 倒序（无时间的排后）。
 */
export function mergeInboxItems(polled: PendingInboxItem[], local: PendingInboxItem[],
  freshSessionIds: string[] = []): PendingInboxItem[] {
  const out: PendingInboxItem[] = [];
  for (let i = 0; i < polled.length; i++) {
    const it: PendingInboxItem = polled[i];
    const pid: string = it.id.trim();
    if (pid.length === 0) {
      continue;
    }
    let polledDup: boolean = false;
    for (let j = 0; j < out.length; j++) {
      if (out[j].id === it.id) {
        polledDup = true;
        break;
      }
    }
    if (polledDup) {
      continue;
    }
    out.push(it);
  }
  for (let i = 0; i < local.length; i++) {
    const it: PendingInboxItem = local[i];
    const id: string = it.id.trim();
    if (id.length === 0) {
      continue;
    }
    let dup: boolean = false;
    for (let j = 0; j < out.length; j++) {
      if (out[j].id === id) {
        dup = true;
        break;
      }
    }
    if (dup) {
      continue;
    }
    if (/^srq-/i.test(id) && hasString(freshSessionIds, it.sessionId)) {
      continue;
    }
    out.push(it);
  }
  out.sort((a: PendingInboxItem, b: PendingInboxItem): number => b.createdAt - a.createdAt);
  return out;
}

/**
 * 统一待办计数（角标）：收件箱 + 本地卡片/事件待办，按「会话 + 任一请求 id」合并去重。
 * 同一请求的 prompt_id / request_id / srq id 任一命中即视为同一条。
 */
export function collectPendingRequests(inbox: PendingInboxItem[],
  local: PendingRefSource[]): PendingRequestEntry[] {
  const entries: PendingRequestEntry[] = [];
  const add = (sessionId: string, rawIds: string[]): void => {
    const sid: string = typeof sessionId === 'string' ? sessionId.trim() : '';
    const ids: string[] = cleanIds(rawIds);
    if (ids.length === 0) {
      return;
    }
    for (let i = 0; i < entries.length; i++) {
      if (entries[i].sessionId === sid && idsIntersect(entries[i].ids, ids)) {
        for (let j = 0; j < ids.length; j++) {
          if (!hasString(entries[i].ids, ids[j])) {
            entries[i].ids.push(ids[j]);
          }
        }
        return;
      }
    }
    const entry: PendingRequestEntry = { sessionId: sid, ids: ids };
    entries.push(entry);
  };
  for (let i = 0; i < inbox.length; i++) {
    add(inbox[i].sessionId, [inbox[i].id]);
  }
  for (let i = 0; i < local.length; i++) {
    add(local[i].sessionId, local[i].ids);
  }
  return entries;
}

/** 待办页「跨会话」区：排除当前会话中已由 approvals 卡片展示的项（与 Web inboxItems 一致）。 */
export function filterCrossSessionInbox(items: PendingInboxItem[], local: PendingRefSource[],
  currentSessionId: string): PendingInboxItem[] {
  const cur: string = typeof currentSessionId === 'string' ? currentSessionId.trim() : '';
  if (cur.length === 0) {
    return items.slice(0);
  }
  const curIds: string[] = [];
  for (let i = 0; i < local.length; i++) {
    const sid: string = local[i].sessionId.trim();
    if (sid !== cur && sid.length > 0) {
      continue;
    }
    const ids: string[] = cleanIds(local[i].ids);
    for (let j = 0; j < ids.length; j++) {
      if (!hasString(curIds, ids[j])) {
        curIds.push(ids[j]);
      }
    }
  }
  const out: PendingInboxItem[] = [];
  for (let i = 0; i < items.length; i++) {
    const it: PendingInboxItem = items[i];
    if (it.sessionId.trim() === cur && idListContains(curIds, it.id.trim())) {
      continue;
    }
    out.push(it);
  }
  return out;
}

// ---------- 持久化（preferences：按 host+profile，≤100 条，无 raw） ----------

function cleanScopePart(v: string): string {
  const s: string = typeof v === 'string' ? v.trim() : '';
  return s.length > 0 ? s : 'default';
}

export function inboxScope(hostId: string, profile: string): string {
  return cleanScopePart(hostId) + ':' + cleanScopePart(profile);
}

function hostIdOfScope(scope: string): string {
  const idx: number = scope.indexOf(':');
  return idx > 0 ? scope.substring(0, idx) : scope;
}

/** 持久化瘦身：剥离 raw，字段裁剪；空 id 丢弃；去重；最多 100 条。 */
export function slimInboxItems(items: PendingInboxItem[]): PendingInboxItem[] {
  const out: PendingInboxItem[] = [];
  if (items === undefined || items === null) {
    return out;
  }
  for (let i = 0; i < items.length && out.length < INBOX_CACHE_MAX; i++) {
    const it: PendingInboxItem = items[i];
    if (it === undefined || it === null) {
      continue;
    }
    const id: string = clipInboxText(it.id, 160);
    if (id.length === 0) {
      continue;
    }
    let dup: boolean = false;
    for (let j = 0; j < out.length; j++) {
      if (out[j].id === id) {
        dup = true;
        break;
      }
    }
    if (dup) {
      continue;
    }
    const method: string = inboxMethodOf(it.method);
    const created: number = typeof it.createdAt === 'number' && Number.isFinite(it.createdAt) && it.createdAt > 0 ?
      Math.floor(it.createdAt) : 0;
    const slim: PendingInboxItem = {
      id: id,
      sessionId: clipInboxText(it.sessionId, 160),
      sessionTitle: clipInboxText(it.sessionTitle, 120),
      method: method,
      summary: clipInboxText(it.summary, 160),
      createdAt: created
    };
    out.push(slim);
  }
  return out;
}

export function parseInboxCacheEntries(raw: string): InboxCacheEntry[] {
  const out: InboxCacheEntry[] = [];
  if (typeof raw !== 'string' || raw.length === 0) {
    return out;
  }
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (!isRecord(parsed)) {
      return out;
    }
    const store: Record<string, Object> = parsed as Record<string, Object>;
    const ev: Object | undefined = store['entries'];
    if (ev === undefined || ev === null || !Array.isArray(ev)) {
      return out;
    }
    const arr: Object[] = ev as Object[];
    for (let i = 0; i < arr.length; i++) {
      const w: Record<string, Object> | null = asRecord(arr[i]);
      if (w === null) {
        continue;
      }
      const scope: string = strField(w, 'scope');
      if (scope.length === 0) {
        continue;
      }
      const itemsRaw: Object | undefined = w['items'];
      const items: PendingInboxItem[] = [];
      if (itemsRaw !== undefined && itemsRaw !== null && Array.isArray(itemsRaw)) {
        const list: Object[] = itemsRaw as Object[];
        for (let j = 0; j < list.length && items.length < INBOX_CACHE_MAX; j++) {
          const rec: Record<string, Object> | null = asRecord(list[j]);
          if (rec === null) {
            continue;
          }
          const item: PendingInboxItem = {
            id: strField(rec, 'id'),
            sessionId: strField(rec, 'sessionId'),
            sessionTitle: strField(rec, 'sessionTitle'),
            method: strField(rec, 'method'),
            summary: strField(rec, 'summary'),
            createdAt: storedMs(rec['createdAt'])
          };
          const slimmed: PendingInboxItem[] = slimInboxItems([item]);
          if (slimmed.length > 0) {
            items.push(slimmed[0]);
          }
        }
      }
      const entry: InboxCacheEntry = {
        scope: scope,
        at: storedMs(w['at']),
        items: items
      };
      out.push(entry);
    }
  } catch (err) {
    return [];
  }
  return out;
}

export function serializeInboxCacheEntries(entries: InboxCacheEntry[]): string {
  const wireEntries: InboxCacheEntry[] = [];
  for (let i = 0; i < entries.length; i++) {
    const e: InboxCacheEntry = entries[i];
    if (e.scope.length === 0) {
      continue;
    }
    const entry: InboxCacheEntry = {
      scope: e.scope,
      at: e.at > 0 ? Math.floor(e.at) : 0,
      items: slimInboxItems(e.items)
    };
    wireEntries.push(entry);
  }
  const store: Record<string, Object> = {};
  store['version'] = INBOX_CACHE_VERSION;
  store['entries'] = wireEntries;
  return JSON.stringify(store);
}

export function readInboxCacheFromStore(raw: string, hostId: string, profile: string): InboxCacheEntry | null {
  const scope: string = inboxScope(hostId, profile);
  const entries: InboxCacheEntry[] = parseInboxCacheEntries(raw);
  for (let i = 0; i < entries.length; i++) {
    if (entries[i].scope === scope) {
      return entries[i];
    }
  }
  return null;
}

/** 替换该 host+profile 的收件箱缓存（≤100 条），其他作用域保留。 */
export function upsertInboxCacheStore(raw: string, hostId: string, profile: string,
  items: PendingInboxItem[], nowMs: number): string {
  const scope: string = inboxScope(hostId, profile);
  const entries: InboxCacheEntry[] = parseInboxCacheEntries(raw);
  const kept: InboxCacheEntry[] = [];
  for (let i = 0; i < entries.length; i++) {
    if (entries[i].scope !== scope) {
      kept.push(entries[i]);
    }
  }
  const entry: InboxCacheEntry = {
    scope: scope,
    at: nowMs > 0 ? Math.floor(nowMs) : 0,
    items: slimInboxItems(items)
  };
  kept.push(entry);
  return serializeInboxCacheEntries(kept);
}

/** 清除某台电脑的全部 profile 收件箱缓存；其他电脑保留。 */
export function removeInboxHostFromStore(raw: string, hostId: string): string {
  const target: string = cleanScopePart(hostId);
  const entries: InboxCacheEntry[] = parseInboxCacheEntries(raw);
  const kept: InboxCacheEntry[] = [];
  for (let i = 0; i < entries.length; i++) {
    if (hostIdOfScope(entries[i].scope) !== target) {
      kept.push(entries[i]);
    }
  }
  return serializeInboxCacheEntries(kept);
}

// ---------- 轮询参数 / 节流 / 错误文案 ----------

export function buildActiveListParams(currentSessionId: string): Record<string, Object> {
  const params: Record<string, Object> = {};
  const sid: string = typeof currentSessionId === 'string' ? currentSessionId.trim() : '';
  if (sid.length > 0) {
    params['current_session_id'] = sid;
  }
  return params;
}

export function buildEventsSinceParams(sessionId: string): Record<string, Object> {
  const params: Record<string, Object> = {};
  params['session_id'] = typeof sessionId === 'string' ? sessionId.trim() : '';
  params['last_seen'] = INBOX_LAST_SEEN;
  return params;
}

/**
 * 30s 定时器节流：未在途、已连接、前台，且距上次发起 ≥ 30s 才允许再次轮询。
 * 重连 / 回前台由调用方直接触发（不走本判定）。
 */
export function shouldPollInboxOnTick(now: number, lastAttemptAt: number, inFlight: boolean,
  ready: boolean, foreground: boolean): boolean {
  if (!ready || !foreground || inFlight) {
    return false;
  }
  if (!Number.isFinite(now)) {
    return false;
  }
  if (!Number.isFinite(lastAttemptAt) || lastAttemptAt <= 0) {
    return true;
  }
  return now - lastAttemptAt >= INBOX_POLL_INTERVAL_MS;
}

export function inboxErrorText(rawMessage: string, fallback: string): string {
  const m: string = typeof rawMessage === 'string' ? clipInboxText(rawMessage, 120) : '';
  return m.length > 0 ? m : fallback;
}

export function activeListErrorMessage(rawMessage: string): string {
  return INBOX_ERROR_ACTIVE_LIST_FAILED + '：' +
    inboxErrorText(rawMessage, INBOX_ACTIVE_LIST_FALLBACK);
}

export function refreshInboxErrorMessage(rawMessage: string): string {
  return INBOX_ERROR_REFRESH_FAILED + '：' + inboxErrorText(rawMessage, '请稍后再试');
}

/** 部分会话拉取失败文案：最多列 3 个名字，多于 3 个加「 等」。 */
export function partialInboxError(failedNames: string[]): string {
  const names: string[] = [];
  for (let i = 0; i < failedNames.length && names.length < 3; i++) {
    const n: string = clipInboxText(failedNames[i], 40);
    if (n.length > 0) {
      names.push(n);
    }
  }
  if (names.length === 0) {
    return '';
  }
  return '部分会话未刷新（' + names.join('、') + (failedNames.length > 3 ? ' 等' : '') + '）';
}

// ---------- 通知筛选（新发现、非当前会话、已通知集合去重） ----------

export function inboxNotifyKey(scope: string, sessionId: string, id: string): string {
  return 'inbox:' + scope.trim() + ':' + sessionId.trim() + ':' + id.trim();
}

/** 仅保留不在 priorIds 中的项（上次内存/缓存已展示过的不算新发现）。 */
export function newInboxItems(items: PendingInboxItem[], priorIds: string[]): PendingInboxItem[] {
  const out: PendingInboxItem[] = [];
  for (let i = 0; i < items.length; i++) {
    const id: string = items[i].id.trim();
    if (id.length === 0 || hasString(priorIds, id)) {
      continue;
    }
    out.push(items[i]);
  }
  return out;
}

/**
 * 待通知项：approval/clarify 且 id 非空、不属于当前会话、已通知键集合未包含；
 * 同批次按 id 去重。
 */
export function selectInboxNotifications(items: PendingInboxItem[], notifiedKeys: string[],
  scope: string, activeSessionId: string): PendingInboxItem[] {
  const active: string = typeof activeSessionId === 'string' ? activeSessionId.trim() : '';
  const out: PendingInboxItem[] = [];
  for (let i = 0; i < items.length; i++) {
    const it: PendingInboxItem = items[i];
    const id: string = it.id.trim();
    if (id.length === 0) {
      continue;
    }
    if (it.method !== INBOX_METHOD_APPROVAL && it.method !== INBOX_METHOD_CLARIFY) {
      continue;
    }
    if (active.length > 0 && it.sessionId.trim() === active) {
      continue;
    }
    const key: string = inboxNotifyKey(scope, it.sessionId, id);
    if (hasString(notifiedKeys, key)) {
      continue;
    }
    let dup: boolean = false;
    for (let j = 0; j < out.length; j++) {
      if (out[j].id.trim() === id) {
        dup = true;
        break;
      }
    }
    if (dup) {
      continue;
    }
    out.push(it);
  }
  return out;
}
