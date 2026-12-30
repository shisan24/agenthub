/**
 * M4 本地通知纯逻辑（不依赖任何系统 Kit，可被 Node 26 type stripping 测试）。
 * 覆盖：通知文案（锁屏不出现命令/正文）、渠道映射、prompt_id/request_id 去重、
 * 通知目标（sessionId/profile/serverId/kind）校验与 Want 参数互转、通知 ID 稳定哈希。
 */

export const NOTIFY_KIND_APPROVAL = 'approval';
export const NOTIFY_KIND_CLARIFY = 'clarify';
export const NOTIFY_KIND_DONE = 'done';

export const NOTIFY_EVENT_APPROVAL_REQUEST = 'approval.request';
export const NOTIFY_EVENT_CLARIFY_REQUEST = 'clarify.request';
export const NOTIFY_EVENT_MESSAGE_COMPLETE = 'message.complete';
export const NOTIFY_EVENT_SERVER_REQUEST = 'server.request';

export const NOTIFY_SLOT_SOCIAL = 'SOCIAL_COMMUNICATION';
export const NOTIFY_SLOT_SERVICE = 'SERVICE_INFORMATION';
export const NOTIFY_SLOT_OTHER = 'OTHER_TYPES';

export const NOTIFY_TITLE_APPROVAL = '需要你审批';
export const NOTIFY_TITLE_CLARIFY = '请你回答';
export const NOTIFY_TITLE_DONE = '回复已完成';

export const NOTIFIED_LEDGER_MAX = 200;

export interface NotificationCopy {
  title: string;
  text: string;
}

export interface NotificationTarget {
  /** 固定 2，对应协议 §5.2 V2 语义 */
  v: number;
  eventId: string;
  /** 本机 hostId（协议里的 serverId） */
  serverId: string;
  profile: string;
  sessionId: string;
  /** approval | clarify | done */
  kind: string;
  createdAt: number;
}

export interface NotifyInput {
  eventType: string;
  kind: string;
  sessionId: string;
  promptId: string;
  requestId: string;
  turnId: string;
  seq: number;
}

export interface NotifyDecision {
  notify: boolean;
  kind: string;
  dedupeKey: string;
}

export function normalizeNotifyKind(kind: string): string {
  if (kind === NOTIFY_KIND_APPROVAL || kind === NOTIFY_KIND_CLARIFY || kind === NOTIFY_KIND_DONE) {
    return kind;
  }
  return '';
}

/**
 * 通知文案：标题只给「需要你审批 / 请你回答 / 回复已完成」，正文只给会话标题。
 * 不接收、不拼接命令、问题、消息正文，保证锁屏通知不泄露敏感内容。
 */
export function notificationCopyFor(kind: string, sessionTitle: string): NotificationCopy {
  let label: string = NOTIFY_TITLE_DONE;
  if (kind === NOTIFY_KIND_APPROVAL) {
    label = NOTIFY_TITLE_APPROVAL;
  } else if (kind === NOTIFY_KIND_CLARIFY) {
    label = NOTIFY_TITLE_CLARIFY;
  }
  const title: string = sessionTitle.trim();
  const text: string = title.length > 0 ? title.substring(0, 120) : 'AgentHub 会话';
  const copy: NotificationCopy = { title: label, text: text };
  return copy;
}

/** 渠道：审批/澄清用社交沟通（高优先级，响铃/横幅），完成用服务信息。 */
export function notificationSlotFor(kind: string): string {
  if (kind === NOTIFY_KIND_APPROVAL || kind === NOTIFY_KIND_CLARIFY) {
    return NOTIFY_SLOT_SOCIAL;
  }
  if (kind === NOTIFY_KIND_DONE) {
    return NOTIFY_SLOT_SERVICE;
  }
  return NOTIFY_SLOT_OTHER;
}

/** 审批/澄清去重键：优先 prompt_id，其次 request_id；都没有则无法去重（返回空）。 */
export function approvalDedupeKey(promptId: string, requestId: string): string {
  const p: string = promptId.trim();
  if (p.length > 0) {
    return 'p:' + p;
  }
  const r: string = requestId.trim();
  if (r.length > 0) {
    return 'r:' + r;
  }
  return '';
}

/** 完成通知去重键：同会话同 turn 只通知一次；缺 turn_id 时退回事件 seq。 */
export function messageCompleteDedupeKey(sessionId: string, turnId: string, seq: number): string {
  const sid: string = sessionId.trim();
  if (sid.length === 0) {
    return '';
  }
  const turn: string = turnId.trim();
  if (turn.length > 0) {
    return 'done:' + sid + ':' + turn;
  }
  if (seq > 0) {
    return 'done:' + sid + ':seq' + seq.toString();
  }
  return 'done:' + sid + ':complete';
}

export function dedupeKeyForInput(input: NotifyInput): string {
  let kind: string = normalizeNotifyKind(input.kind);
  if (kind.length === 0) {
    if (input.eventType === NOTIFY_EVENT_APPROVAL_REQUEST) {
      kind = NOTIFY_KIND_APPROVAL;
    } else if (input.eventType === NOTIFY_EVENT_CLARIFY_REQUEST) {
      kind = NOTIFY_KIND_CLARIFY;
    } else if (input.eventType === NOTIFY_EVENT_MESSAGE_COMPLETE) {
      kind = NOTIFY_KIND_DONE;
    }
  }
  if (kind === NOTIFY_KIND_APPROVAL || kind === NOTIFY_KIND_CLARIFY) {
    return approvalDedupeKey(input.promptId, input.requestId);
  }
  if (kind === NOTIFY_KIND_DONE) {
    return messageCompleteDedupeKey(input.sessionId, input.turnId, input.seq);
  }
  return '';
}

export function notifiedKeysContain(keys: string[], key: string): boolean {
  for (let i = 0; i < keys.length; i++) {
    if (keys[i] === key) {
      return true;
    }
  }
  return false;
}

/** 追加已通知键：已存在则移到末尾；超过上限淘汰最旧。 */
export function notifiedKeysWith(keys: string[], key: string, max: number = NOTIFIED_LEDGER_MAX): string[] {
  const result: string[] = [];
  for (let i = 0; i < keys.length; i++) {
    if (keys[i].length > 0 && keys[i] !== key) {
      result.push(keys[i]);
    }
  }
  if (key.length > 0) {
    result.push(key);
  }
  const cap: number = max > 0 ? max : 1;
  if (result.length > cap) {
    return result.slice(result.length - cap);
  }
  return result;
}

export function parseNotifiedKeys(raw: string): string[] {
  if (raw.length === 0) {
    return [];
  }
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (!Array.isArray(parsed)) {
      return [];
    }
    const arr: Object[] = parsed as Object[];
    const result: string[] = [];
    for (let i = 0; i < arr.length; i++) {
      const v: Object = arr[i];
      if (typeof v === 'string' && v.length > 0 && v.length <= 512 && !notifiedKeysContain(result, v)) {
        result.push(v);
      }
    }
    if (result.length > NOTIFIED_LEDGER_MAX) {
      return result.slice(result.length - NOTIFIED_LEDGER_MAX);
    }
    return result;
  } catch (err) {
    return [];
  }
}

export function serializeNotifiedKeys(keys: string[]): string {
  return JSON.stringify(keys.slice(-NOTIFIED_LEDGER_MAX));
}

/**
 * 是否应发本地通知：
 * - 只处理 approval.request / clarify.request / message.complete / server.request；
 * - 同 prompt_id / request_id（完成按 session+turn）去重；
 * - 正在前台看这个会话时不通知；后台或非当前会话时通知。
 */
export function decideNotification(input: NotifyInput, viewingSessionId: string, appForeground: boolean,
  notifiedKeys: string[]): NotifyDecision {
  let kind: string = normalizeNotifyKind(input.kind);
  if (input.eventType === NOTIFY_EVENT_APPROVAL_REQUEST) {
    kind = NOTIFY_KIND_APPROVAL;
  } else if (input.eventType === NOTIFY_EVENT_CLARIFY_REQUEST) {
    kind = NOTIFY_KIND_CLARIFY;
  } else if (input.eventType === NOTIFY_EVENT_MESSAGE_COMPLETE) {
    kind = NOTIFY_KIND_DONE;
  }
  const supportedEvent: boolean = input.eventType === NOTIFY_EVENT_APPROVAL_REQUEST ||
    input.eventType === NOTIFY_EVENT_CLARIFY_REQUEST ||
    input.eventType === NOTIFY_EVENT_MESSAGE_COMPLETE ||
    input.eventType === NOTIFY_EVENT_SERVER_REQUEST;
  if (!supportedEvent || kind.length === 0) {
    const skip: NotifyDecision = { notify: false, kind: kind, dedupeKey: '' };
    return skip;
  }
  const sid: string = input.sessionId.trim();
  if (sid.length === 0) {
    const skipSid: NotifyDecision = { notify: false, kind: kind, dedupeKey: '' };
    return skipSid;
  }
  const key: string = dedupeKeyForInput(input);
  if (key.length === 0) {
    const skipKey: NotifyDecision = { notify: false, kind: kind, dedupeKey: '' };
    return skipKey;
  }
  if (notifiedKeysContain(notifiedKeys, key)) {
    const skipDup: NotifyDecision = { notify: false, kind: kind, dedupeKey: key };
    return skipDup;
  }
  const viewingSame: boolean = viewingSessionId.trim() === sid;
  if (appForeground && viewingSame) {
    const skipFg: NotifyDecision = { notify: false, kind: kind, dedupeKey: key };
    return skipFg;
  }
  const yes: NotifyDecision = { notify: true, kind: kind, dedupeKey: key };
  return yes;
}

/** 稳定正整数通知 ID（djb2 变体），避免不同会话/类型互相覆盖。 */
export function notificationIdFor(key: string): number {
  let hash: number = 5381;
  for (let i = 0; i < key.length; i++) {
    hash = ((hash * 33) ^ key.charCodeAt(i)) & 0x7fffffff;
  }
  const id: number = hash % 2000000000;
  return id <= 0 ? 1 : id;
}

/** 事件 ID：ev_<8 位十六进制>，用于协议 V2 目标与系统 appMessageId 去重。 */
export function eventIdFor(key: string): string {
  let hash: number = 5381;
  for (let i = 0; i < key.length; i++) {
    hash = ((hash * 33) ^ key.charCodeAt(i)) & 0x7fffffff;
  }
  let hex: string = hash.toString(16);
  while (hex.length < 8) {
    hex = '0' + hex;
  }
  return 'ev_' + hex;
}

function hasControlChar(s: string): boolean {
  for (let i = 0; i < s.length; i++) {
    const c: number = s.charCodeAt(i);
    if (c < 32 || c === 127) {
      return true;
    }
  }
  return false;
}

function validField(s: string, max: number, required: boolean): boolean {
  if (typeof s !== 'string') {
    return false;
  }
  if (required && s.trim().length === 0) {
    return false;
  }
  if (s.length > max || hasControlChar(s)) {
    return false;
  }
  return true;
}

export function isValidNotificationTarget(t: NotificationTarget): boolean {
  if (t.v !== 2) {
    return false;
  }
  if (!validField(t.eventId, 160, false) || !validField(t.serverId, 160, true) ||
    !validField(t.profile, 160, true) || !validField(t.sessionId, 512, true) ||
    !validField(t.kind, 64, true)) {
    return false;
  }
  if (normalizeNotifyKind(t.kind).length === 0) {
    return false;
  }
  if (typeof t.createdAt !== 'number' || t.createdAt < 0) {
    return false;
  }
  return true;
}

export function makeNotificationTarget(sessionId: string, profile: string, serverId: string, kind: string,
  eventId: string, createdAt: number): NotificationTarget {
  const p: string = profile.trim().length > 0 ? profile.trim() : 'default';
  const t: NotificationTarget = {
    v: 2,
    eventId: eventId,
    serverId: serverId.trim(),
    profile: p,
    sessionId: sessionId,
    kind: kind,
    createdAt: createdAt
  };
  return t;
}

export function serializeNotificationTarget(t: NotificationTarget): string {
  return JSON.stringify(t);
}

export function parseNotificationTarget(raw: string): NotificationTarget | null {
  if (raw.length === 0) {
    return null;
  }
  try {
    const wire: Record<string, Object> = JSON.parse(raw) as Record<string, Object>;
    return targetFromRecord(wire);
  } catch (err) {
    return null;
  }
}

function recordString(rec: Record<string, Object>, key: string): string {
  const v: Object | undefined = rec[key];
  return typeof v === 'string' ? v : '';
}

function recordNumber(rec: Record<string, Object>, key: string): number {
  const v: Object | undefined = rec[key];
  return typeof v === 'number' ? v : 0;
}

function targetFromRecord(rec: Record<string, Object>): NotificationTarget | null {
  if (rec === undefined || rec === null) {
    return null;
  }
  let sid: string = recordString(rec, 'sessionId');
  if (sid.length === 0) {
    sid = recordString(rec, 'sid');
  }
  const kind: string = normalizeNotifyKind(recordString(rec, 'kind'));
  const serverId: string = recordString(rec, 'serverId');
  let profile: string = recordString(rec, 'profile');
  if (profile.length === 0) {
    profile = 'default';
  }
  if (sid.length === 0 || kind.length === 0 || serverId.length === 0) {
    return null;
  }
  const eventId: string = recordString(rec, 'eventId');
  const createdAt: number = recordNumber(rec, 'createdAt');
  const t: NotificationTarget = {
    v: 2,
    eventId: eventId,
    serverId: serverId,
    profile: profile,
    sessionId: sid,
    kind: kind,
    createdAt: createdAt
  };
  if (!isValidNotificationTarget(t)) {
    return null;
  }
  return t;
}

/** EntryAbility 收到 Want 后：从 parameters 解析目标（sessionId/profile/serverId/kind）。 */
export function targetFromWantParams(params: Record<string, Object>): NotificationTarget | null {
  if (params === undefined || params === null) {
    return null;
  }
  return targetFromRecord(params);
}

/** 通知携带的 Want parameters（点击拉起 EntryAbility 时原样带回）。 */
export function targetToWantParams(t: NotificationTarget): Record<string, Object> {
  const params: Record<string, Object> = {
    'sessionId': t.sessionId,
    'profile': t.profile,
    'serverId': t.serverId,
    'kind': t.kind,
    'eventId': t.eventId,
    'createdAt': t.createdAt
  };
  return params;
}

// ---------- 全局待办（P1-3，纯逻辑）：非当前会话/离开对话页时的审批与澄清 ----------

export const PENDING_KIND_APPROVAL = 'approval';
export const PENDING_KIND_CLARIFY = 'clarify';

export interface PendingNoticeItem {
  key: string;
  /** approval | clarify */
  kind: string;
  sessionId: string;
  sessionTitle: string;
  promptId: string;
  requestId: string;
  /** 卡片摘要（命令/问题/工具名，仅应用内展示） */
  detail: string;
  toolName: string;
  hostId: string;
  profile: string;
  receivedAt: number;
}

export function pendingKeyFor(kind: string, sessionId: string, promptId: string, requestId: string): string {
  const k: string = kind === PENDING_KIND_CLARIFY ? PENDING_KIND_CLARIFY : PENDING_KIND_APPROVAL;
  const ref: string = promptId.trim().length > 0 ? promptId.trim() : requestId.trim();
  return k + '|' + sessionId.trim() + '|' + ref;
}

/** 追加/更新待办：同 key 覆盖并移到末尾；空 key 忽略；最多 max 条（淘汰最旧）。 */
export function upsertPendingItem(items: PendingNoticeItem[], item: PendingNoticeItem,
  max: number = 200): PendingNoticeItem[] {
  const out: PendingNoticeItem[] = [];
  if (item.key.length === 0) {
    return items.slice(0);
  }
  for (let i = 0; i < items.length; i++) {
    if (items[i].key !== item.key) {
      out.push(items[i]);
    }
  }
  out.push(item);
  const cap: number = max > 0 ? max : 200;
  if (out.length > cap) {
    return out.slice(out.length - cap);
  }
  return out;
}

export function removePendingItem(items: PendingNoticeItem[], kind: string, sessionId: string,
  promptId: string, requestId: string): PendingNoticeItem[] {
  const key: string = pendingKeyFor(kind, sessionId, promptId, requestId);
  const out: PendingNoticeItem[] = [];
  for (let i = 0; i < items.length; i++) {
    if (items[i].key !== key) {
      out.push(items[i]);
    }
  }
  return out;
}

export function removePendingForSession(items: PendingNoticeItem[], sessionId: string): PendingNoticeItem[] {
  const sid: string = sessionId.trim();
  const out: PendingNoticeItem[] = [];
  for (let i = 0; i < items.length; i++) {
    if (items[i].sessionId !== sid) {
      out.push(items[i]);
    }
  }
  return out;
}
