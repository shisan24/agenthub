/**
 * M3 发件箱纯逻辑（不依赖系统 Kit，可被 Node 测试）：
 * - OutboxItem：submission_id / hostId / profile / sessionId / text / createdAt / status
 * - status：pending / sending / unknown / failed
 * - 发送前先落盘；WS 回执后删除；断网/超时/回执不明 → unknown，绝不自动重放
 * - 重发沿用原 submission_id；丢弃仅删本机；200 条上限不丢旧项（满了就拒绝新入箱）
 */

export const OUTBOX_MAX = 200;

export const OUTBOX_PENDING = 'pending';
export const OUTBOX_SENDING = 'sending';
export const OUTBOX_UNKNOWN = 'unknown';
export const OUTBOX_FAILED = 'failed';

/** 待发送附件（Outbox 持久化用；M6）。stagedUpload/ref 供 file.attach 与文本回退重发。 */
export interface OutboxAttachment {
  name: string;
  path: string;
  mime: string;
  /** 上传返回的 staged_upload（可能为对象 JSON 字符串） */
  stagedUpload?: string;
  /** WS file.attach 返回的 ref_text（缺失时回退 path） */
  ref?: string;
}

/** prompt.submit attachments 单条（只发 path/mime）。 */
export interface OutboxAttachmentWire {
  path: string;
  mime: string;
}

export interface OutboxItem {
  submission_id: string;
  hostId: string;
  profile: string;
  sessionId: string;
  text: string;
  attachments: OutboxAttachment[];
  createdAt: number;
  status: string;
  errorText?: string;
}

export interface OutboxAppendResult {
  items: OutboxItem[];
  added: boolean;
  full: boolean;
}

export interface OutboxPromptParams {
  session_id: string;
  text: string;
  submission_id: string;
  clarify_batch?: boolean;
  attachments?: OutboxAttachmentWire[];
}

export interface OutboxCounts {
  total: number;
  pending: number;
  sending: number;
  unknown: number;
  failed: number;
}

function cleanProfile(profile: string): string {
  const p: string = profile.trim();
  return p.length > 0 ? p : 'default';
}

function cleanId(value: string): string {
  const s: string = value.trim();
  return s.length > 0 ? s : 'default';
}

export function outboxScopeKey(hostId: string, profile: string): string {
  return cleanId(hostId) + ':' + cleanProfile(profile);
}

export function outboxStorageKey(hostId: string, profile: string): string {
  return 'outbox_v1_' + outboxScopeKey(hostId, profile);
}

export function normalizeOutboxStatus(status: string): string {
  if (status === OUTBOX_PENDING || status === OUTBOX_SENDING || status === OUTBOX_UNKNOWN ||
    status === OUTBOX_FAILED) {
    return status;
  }
  return OUTBOX_UNKNOWN;
}

export function cloneOutboxAttachments(items: OutboxAttachment[] | undefined): OutboxAttachment[] {
  const out: OutboxAttachment[] = [];
  if (items === undefined || items === null) {
    return out;
  }
  for (let i = 0; i < items.length; i++) {
    const a: OutboxAttachment = items[i];
    if (a === undefined || a === null) {
      continue;
    }
    const path: string = typeof a.path === 'string' ? a.path : '';
    if (path.trim().length === 0) {
      continue;
    }
    const att: OutboxAttachment = {
      name: typeof a.name === 'string' && a.name.length > 0 ? a.name : basenameOfPath(path),
      path: path,
      mime: typeof a.mime === 'string' && a.mime.length > 0 ? a.mime : 'application/octet-stream'
    };
    if (a.stagedUpload !== undefined && a.stagedUpload.trim().length > 0) {
      att.stagedUpload = a.stagedUpload.trim();
    }
    if (a.ref !== undefined && a.ref.trim().length > 0) {
      att.ref = a.ref.trim();
    }
    out.push(att);
  }
  return out;
}

export function basenameOfPath(path: string): string {
  const s: string = path.trim();
  if (s.length === 0) {
    return '';
  }
  let cut: number = -1;
  for (let i = 0; i < s.length; i++) {
    const c: string = s.charAt(i);
    if (c === '/' || c === '\\') {
      cut = i;
    }
  }
  const name: string = cut >= 0 ? s.substring(cut + 1) : s;
  return name.length > 0 ? name : s;
}

export function createOutboxItem(submissionId: string, hostId: string, profile: string,
  sessionId: string, text: string, createdAt: number, attachments?: OutboxAttachment[]): OutboxItem {
  return {
    submission_id: submissionId,
    hostId: cleanId(hostId),
    profile: cleanProfile(profile),
    sessionId: sessionId,
    text: text,
    attachments: cloneOutboxAttachments(attachments),
    createdAt: createdAt,
    status: OUTBOX_PENDING,
    errorText: ''
  };
}

export function cloneOutboxItem(item: OutboxItem): OutboxItem {
  return {
    submission_id: item.submission_id,
    hostId: item.hostId,
    profile: item.profile,
    sessionId: item.sessionId,
    text: item.text,
    attachments: cloneOutboxAttachments(item.attachments),
    createdAt: item.createdAt,
    status: item.status,
    errorText: item.errorText !== undefined ? item.errorText : ''
  };
}

export function cloneOutboxItems(items: OutboxItem[]): OutboxItem[] {
  const out: OutboxItem[] = [];
  for (let i = 0; i < items.length; i++) {
    out.push(cloneOutboxItem(items[i]));
  }
  return out;
}

/**
 * 追加到发件箱：
 * - 同 submission_id 视为幂等重入，不重复追加；
 * - 达到 200 上限时拒绝新项（旧项一律保留，不丢旧项）；
 * - 校验失败（空 submission_id / 空文本）不追加。
 */
export function appendOutboxItem(items: OutboxItem[], item: OutboxItem, max: number = OUTBOX_MAX): OutboxAppendResult {
  const copied: OutboxItem[] = cloneOutboxItems(items);
  if (item.submission_id.trim().length === 0 || item.text.trim().length === 0) {
    return { items: copied, added: false, full: false };
  }
  for (let i = 0; i < copied.length; i++) {
    if (copied[i].submission_id === item.submission_id) {
      return { items: copied, added: false, full: false };
    }
  }
  const limit: number = max > 0 ? max : OUTBOX_MAX;
  if (copied.length >= limit) {
    return { items: copied, added: false, full: true };
  }
  copied.push(cloneOutboxItem(item));
  return { items: copied, added: true, full: false };
}

export function updateOutboxStatus(items: OutboxItem[], submissionId: string, status: string,
  errorText: string = ''): OutboxItem[] {
  const out: OutboxItem[] = [];
  const nextStatus: string = normalizeOutboxStatus(status);
  for (let i = 0; i < items.length; i++) {
    const copy: OutboxItem = cloneOutboxItem(items[i]);
    if (copy.submission_id === submissionId) {
      copy.status = nextStatus;
      copy.errorText = errorText;
    }
    out.push(copy);
  }
  return out;
}

export function removeOutboxItem(items: OutboxItem[], submissionId: string): OutboxItem[] {
  const out: OutboxItem[] = [];
  for (let i = 0; i < items.length; i++) {
    if (items[i].submission_id !== submissionId) {
      out.push(cloneOutboxItem(items[i]));
    }
  }
  return out;
}

export function findOutboxItem(items: OutboxItem[], submissionId: string): OutboxItem | undefined {
  for (let i = 0; i < items.length; i++) {
    if (items[i].submission_id === submissionId) {
      return items[i];
    }
  }
  return undefined;
}

export function outboxCounts(items: OutboxItem[]): OutboxCounts {
  const counts: OutboxCounts = { total: items.length, pending: 0, sending: 0, unknown: 0, failed: 0 };
  for (let i = 0; i < items.length; i++) {
    const s: string = items[i].status;
    if (s === OUTBOX_PENDING) {
      counts.pending++;
    } else if (s === OUTBOX_SENDING) {
      counts.sending++;
    } else if (s === OUTBOX_FAILED) {
      counts.failed++;
    } else {
      counts.unknown++;
    }
  }
  return counts;
}

/**
 * 启动加载：pending/sending 一律视为 unknown（进程被杀/回执不明，绝不自动重发），
 * 过滤非法项，最多保留最早的 200 条（不丢旧项）。
 */
export function normalizeOutboxOnLoad(items: OutboxItem[]): OutboxItem[] {
  const out: OutboxItem[] = [];
  for (let i = 0; i < items.length; i++) {
    const raw: OutboxItem = items[i];
    if (raw.submission_id === undefined || raw.submission_id.trim().length === 0) {
      continue;
    }
    if (raw.sessionId === undefined || raw.sessionId.trim().length === 0) {
      continue;
    }
    if (raw.text === undefined || raw.text.trim().length === 0) {
      continue;
    }
    const item: OutboxItem = cloneOutboxItem(raw);
    if (item.status === OUTBOX_PENDING || item.status === OUTBOX_SENDING) {
      item.status = OUTBOX_UNKNOWN;
    } else {
      item.status = normalizeOutboxStatus(item.status);
    }
    out.push(item);
    if (out.length >= OUTBOX_MAX) {
      break;
    }
  }
  return out;
}

export interface OutboxAttachmentRaw {
  name?: string;
  path?: string;
  mime?: string;
  staged_upload?: Object;
  stagedUpload?: Object;
  ref?: string;
}

interface OutboxWire {
  submission_id?: string;
  hostId?: string;
  profile?: string;
  sessionId?: string;
  text?: string;
  attachments?: OutboxAttachmentRaw[];
  createdAt?: number;
  status?: string;
  errorText?: string;
}

export function parseOutboxAttachments(raw: OutboxAttachmentRaw[] | undefined): OutboxAttachment[] {
  const out: OutboxAttachment[] = [];
  if (raw === undefined || raw === null || !Array.isArray(raw)) {
    return out;
  }
  for (let i = 0; i < raw.length; i++) {
    const w: OutboxAttachmentRaw = raw[i];
    if (w === undefined || w === null) {
      continue;
    }
    const path: string = typeof w.path === 'string' ? w.path : '';
    if (path.trim().length === 0) {
      continue;
    }
    const name: string = typeof w.name === 'string' && w.name.length > 0 ? w.name : basenameOfPath(path);
    const mime: string = typeof w.mime === 'string' && w.mime.length > 0 ? w.mime : 'application/octet-stream';
    const att: OutboxAttachment = { name: name, path: path, mime: mime };
    const stagedRaw: Object | undefined = w.staged_upload !== undefined ? w.staged_upload : w.stagedUpload;
    const staged: string = stagedUploadToString(stagedRaw);
    if (staged.length > 0) {
      att.stagedUpload = staged;
    }
    if (typeof w.ref === 'string' && w.ref.trim().length > 0) {
      att.ref = w.ref.trim();
    }
    out.push(att);
  }
  return out;
}

/** staged_upload 兼容 string/number/object（对象保存为 JSON 字符串）。 */
export function stagedUploadToString(raw: Object | undefined | null): string {
  if (raw === undefined || raw === null) {
    return '';
  }
  if (typeof raw === 'string') {
    return raw.trim();
  }
  if (typeof raw === 'number' || typeof raw === 'boolean') {
    return raw.toString();
  }
  try {
    return JSON.stringify(raw);
  } catch (err) {
    return '';
  }
}

export function parseOutbox(raw: string, normalize: boolean = true): OutboxItem[] {
  const text: string = raw.trim();
  if (text.length === 0) {
    return [];
  }
  try {
    const parsed: OutboxWire[] = JSON.parse(text) as OutboxWire[];
    if (!Array.isArray(parsed)) {
      return [];
    }
    const items: OutboxItem[] = [];
    for (let i = 0; i < parsed.length; i++) {
      const w: OutboxWire = parsed[i];
      if (w === null || w === undefined) {
        continue;
      }
      const item: OutboxItem = {
        submission_id: typeof w.submission_id === 'string' ? w.submission_id : '',
        hostId: typeof w.hostId === 'string' ? w.hostId : '',
        profile: typeof w.profile === 'string' ? w.profile : 'default',
        sessionId: typeof w.sessionId === 'string' ? w.sessionId : '',
        text: typeof w.text === 'string' ? w.text : '',
        attachments: parseOutboxAttachments(w.attachments),
        createdAt: typeof w.createdAt === 'number' ? w.createdAt : 0,
        status: typeof w.status === 'string' ? w.status : OUTBOX_UNKNOWN,
        errorText: typeof w.errorText === 'string' ? w.errorText : ''
      };
      items.push(item);
    }
    return normalize ? normalizeOutboxOnLoad(items) : items;
  } catch (err) {
    return [];
  }
}

export function serializeOutbox(items: OutboxItem[]): string {
  return JSON.stringify(items);
}

/** 重发参数：沿用原 submission_id 与原会话，不生成新 id。 */
export function buildResendPromptParams(item: OutboxItem, clarifyBatch: boolean): OutboxPromptParams {
  const params: OutboxPromptParams = {
    session_id: item.sessionId,
    text: item.text,
    submission_id: item.submission_id
  };
  if (clarifyBatch) {
    params.clarify_batch = true;
  }
  const atts: OutboxAttachment[] = cloneOutboxAttachments(item.attachments);
  if (atts.length > 0) {
    const wire: OutboxAttachmentWire[] = [];
    for (let i = 0; i < atts.length; i++) {
      wire.push({ path: atts[i].path, mime: atts[i].mime });
    }
    params.attachments = wire;
  }
  return params;
}

export function outboxStatusLabel(status: string): string {
  if (status === OUTBOX_PENDING) {
    return '待发送';
  }
  if (status === OUTBOX_SENDING) {
    return '发送中';
  }
  if (status === OUTBOX_FAILED) {
    return '发送失败';
  }
  return '回执不明';
}

/**
 * 提交失败分类（P1-2，纯逻辑）：
 * - 服务端明确 JSON-RPC 拒绝（GatewaySocket.RpcError.code != 0，如 -32602 invalid_params）→ failed；
 * - 传输层/超时/断连（code === 0）→ unknown（可能已送达，绝不自动重发）。
 */
export function classifySubmitFailure(code: number, message: string): string {
  if (code !== 0) {
    return OUTBOX_FAILED;
  }
  const lower: string = message.toLowerCase();
  if (lower.indexOf('invalid_params') >= 0 || lower.indexOf('invalid params') >= 0 ||
    lower.indexOf('-32602') >= 0 || message.indexOf('参数错误') >= 0) {
    return OUTBOX_FAILED;
  }
  return OUTBOX_UNKNOWN;
}
