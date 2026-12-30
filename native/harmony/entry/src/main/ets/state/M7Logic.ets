/**
 * M7 纯逻辑（不依赖系统 Kit，可被 tools/m7-logic-tests.mjs 直接测试）：
 * - 模型信息解析（/api/model/info，兼容 supports_* 与 tools/vision 字段）
 * - 会话统计解析（/api/sessions/stats，by_source 等）
 * - 空会话计数/清理（/api/sessions/empty/count、DELETE /api/sessions/empty，
 *   带可选 revision/generation 与 request_id；409 冲突分类）
 * - 检查更新解析（/api/hermes/update/check?force=true，只看只读字段）
 * - 通知偏好（审批/澄清、完成两个开关，默认开）、设置页通知状态标签
 * - 消息复制文本（仅正文 text，不含 reasoning / tools）
 */
import { ChatMessage } from '../model/ChatModels';

export const STAT_NOT_SET = -1;

// ---------- 模型信息 ----------

export interface ModelCapabilities {
  tools: boolean;
  vision: boolean;
  reasoning: boolean;
  maxOutputTokens: number;
  modelFamily: string;
}

export interface ModelInfo {
  model: string;
  provider: string;
  effectiveContextLength: number;
  configContextLength: number;
  autoContextLength: number;
  capabilities: ModelCapabilities;
}

interface CapabilityWire {
  supports_tools?: boolean;
  supports_vision?: boolean;
  supports_reasoning?: boolean;
  tools?: boolean;
  vision?: boolean;
  reasoning?: boolean;
  thinking?: boolean;
  max_output_tokens?: number;
  max_tokens?: number;
  model_family?: string;
  family?: string;
}

interface ModelInfoWire {
  model?: string;
  provider?: string;
  provider_name?: string;
  effective_context_length?: number;
  context_length?: number;
  context_window?: number;
  config_context_length?: number;
  auto_context_length?: number;
  capabilities?: Object;
}

export function emptyModelCapabilities(): ModelCapabilities {
  const cap: ModelCapabilities = {
    tools: false,
    vision: false,
    reasoning: false,
    maxOutputTokens: 0,
    modelFamily: ''
  };
  return cap;
}

export function emptyModelInfo(): ModelInfo {
  const info: ModelInfo = {
    model: '',
    provider: '',
    effectiveContextLength: 0,
    configContextLength: 0,
    autoContextLength: 0,
    capabilities: emptyModelCapabilities()
  };
  return info;
}

function positiveNum(v: Object | undefined): number {
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
    return Math.floor(v);
  }
  if (typeof v === 'string') {
    const t: string = v.trim();
    if (t.length > 0) {
      const n: number = Number(t);
      if (!Number.isNaN(n) && Number.isFinite(n) && n > 0) {
        return Math.floor(n);
      }
    }
  }
  return 0;
}

function nonNegNum(v: Object | undefined): number {
  if (typeof v === 'number' && Number.isFinite(v) && v >= 0) {
    return Math.floor(v);
  }
  if (typeof v === 'string') {
    const t: string = v.trim();
    if (t.length > 0) {
      const n: number = Number(t);
      if (!Number.isNaN(n) && Number.isFinite(n) && n >= 0) {
        return Math.floor(n);
      }
    }
  }
  return STAT_NOT_SET;
}

function stringOf(v: Object | undefined): string {
  return typeof v === 'string' ? v.trim() : '';
}

function parseCapabilities(raw: Object | undefined): ModelCapabilities {
  const cap: ModelCapabilities = emptyModelCapabilities();
  if (raw === undefined || raw === null) {
    return cap;
  }
  if (Array.isArray(raw)) {
    const list: Object[] = raw as Object[];
    for (let i = 0; i < list.length; i++) {
      const item: string = stringOf(list[i]).toLowerCase();
      if (item === 'tools' || item === 'tool' || item === 'tool_use') {
        cap.tools = true;
      } else if (item === 'vision' || item === 'image' || item === 'image_input') {
        cap.vision = true;
      } else if (item === 'reasoning' || item === 'thinking') {
        cap.reasoning = true;
      }
    }
    return cap;
  }
  if (typeof raw !== 'object') {
    return cap;
  }
  const w: CapabilityWire = raw as CapabilityWire;
  cap.tools = w.supports_tools === true || w.tools === true;
  cap.vision = w.supports_vision === true || w.vision === true;
  cap.reasoning = w.supports_reasoning === true || w.reasoning === true || w.thinking === true;
  const out: number = positiveNum(w.max_output_tokens);
  cap.maxOutputTokens = out > 0 ? out : positiveNum(w.max_tokens);
  const family: string = stringOf(w.model_family);
  cap.modelFamily = family.length > 0 ? family : stringOf(w.family);
  return cap;
}

/** 解析 GET /api/model/info；非对象/非 JSON/数组 → null（调用方按格式异常处理）。 */
export function parseModelInfo(raw: string): ModelInfo | null {
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return null;
    }
    let rec: Object = parsed;
    if (typeof rec === 'object' && !Array.isArray(rec)) {
      const top: Record<string, Object> = rec as Record<string, Object>;
      const hasTop: boolean = top['model'] !== undefined || top['provider'] !== undefined ||
        top['effective_context_length'] !== undefined || top['capabilities'] !== undefined;
      const inner: Object | undefined = top['data'];
      if (!hasTop && inner !== undefined && inner !== null && !Array.isArray(inner) &&
        typeof inner === 'object') {
        rec = inner;
      }
    }
    const w: ModelInfoWire = rec as ModelInfoWire;
    const info: ModelInfo = emptyModelInfo();
    info.model = stringOf(w.model);
    const provider: string = stringOf(w.provider);
    info.provider = provider.length > 0 ? provider : stringOf(w.provider_name);
    let effective: number = positiveNum(w.effective_context_length);
    if (effective <= 0) {
      effective = positiveNum(w.context_length);
    }
    if (effective <= 0) {
      effective = positiveNum(w.context_window);
    }
    info.effectiveContextLength = effective;
    info.configContextLength = positiveNum(w.config_context_length);
    info.autoContextLength = positiveNum(w.auto_context_length);
    info.capabilities = parseCapabilities(w.capabilities);
    return info;
  } catch (err) {
    return null;
  }
}

export function modelInfoHasContent(info: ModelInfo): boolean {
  const c: ModelCapabilities = info.capabilities;
  return info.model.length > 0 || info.provider.length > 0 || info.effectiveContextLength > 0 ||
    info.configContextLength > 0 || info.autoContextLength > 0 || c.tools || c.vision ||
    c.reasoning || c.maxOutputTokens > 0 || c.modelFamily.length > 0;
}

/** 上下文窗口等 token 数展示：128000 → 128K；1000000 → 1.0M；缺失/0 → —。 */
export function formatTokenCount(n: number): string {
  if (!Number.isFinite(n) || n <= 0) {
    return '—';
  }
  if (n >= 1000000) {
    return (n / 1000000).toFixed(1) + 'M';
  }
  if (n >= 1000) {
    return Math.round(n / 1000).toString() + 'K';
  }
  return Math.floor(n).toString();
}

/** 能力摘要（工具 / 视觉 / 思考 / 输出 N；无则模型族或 —）。 */
export function capabilitiesLabel(cap: ModelCapabilities): string {
  const parts: string[] = [];
  if (cap.tools) {
    parts.push('工具');
  }
  if (cap.vision) {
    parts.push('视觉');
  }
  if (cap.reasoning) {
    parts.push('思考');
  }
  if (cap.maxOutputTokens > 0) {
    parts.push('输出 ' + formatTokenCount(cap.maxOutputTokens));
  }
  if (parts.length === 0) {
    return cap.modelFamily.length > 0 ? cap.modelFamily : '—';
  }
  return parts.join(' · ');
}

export function buildModelInfoPath(profile: string): string {
  const p: string = profile.trim().length > 0 ? profile.trim() : 'default';
  return '/api/model/info?profile=' + encodeURIComponent(p);
}

// ---------- 会话统计 ----------

export interface StatsSource {
  name: string;
  label: string;
  count: number;
}

export interface SessionStats {
  total: number;
  active: number;
  archived: number;
  messages: number;
  bySource: StatsSource[];
}

interface StatsWire {
  total?: number;
  sessions?: number;
  session_total?: number;
  active_store?: number;
  active?: number;
  active_sessions?: number;
  archived?: number;
  archived_count?: number;
  messages?: number;
  message_count?: number;
  messages_total?: number;
  by_source?: Object;
  sources?: Object;
  bySource?: Object;
}

export function emptySessionStats(): SessionStats {
  const s: SessionStats = {
    total: STAT_NOT_SET,
    active: STAT_NOT_SET,
    archived: STAT_NOT_SET,
    messages: STAT_NOT_SET,
    bySource: []
  };
  return s;
}

export function statsSourceLabel(name: string): string {
  const n: string = name.trim();
  if (n === 'cron') {
    return '定时任务';
  }
  if (n === 'tool') {
    return '手机 / 工具';
  }
  if (n === 'desktop') {
    return '桌面端';
  }
  if (n === 'a2a') {
    return 'A2A';
  }
  if (n === 'oneshot') {
    return '一次性';
  }
  if (n === 'local') {
    return '本地';
  }
  if (n === 'cli') {
    return 'CLI';
  }
  if (n === 'weixin') {
    return '微信';
  }
  if (n === 'tui') {
    return 'TUI / 终端';
  }
  return n.length > 0 ? n : '未知';
}

function countValue(v: Object | undefined): number {
  if (typeof v === 'number' && Number.isFinite(v) && v >= 0) {
    return Math.floor(v);
  }
  if (v !== undefined && v !== null && typeof v === 'object' && !Array.isArray(v)) {
    const rec: Record<string, Object> = v as Record<string, Object>;
    return nonNegNum(rec['count']);
  }
  return STAT_NOT_SET;
}

/** 解析 GET /api/sessions/stats；非对象/非 JSON/数组 → null。缺失数字为 -1（UI 显示 —）。 */
export function parseSessionStats(raw: string): SessionStats | null {
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return null;
    }
    let rec: Object = parsed;
    if (typeof rec === 'object') {
      const top: Record<string, Object> = rec as Record<string, Object>;
      const hasTop: boolean = top['total'] !== undefined || top['sessions'] !== undefined ||
        top['messages'] !== undefined || top['by_source'] !== undefined ||
        top['active'] !== undefined || top['active_store'] !== undefined;
      const inner: Object | undefined = top['data'];
      if (!hasTop && inner !== undefined && inner !== null && !Array.isArray(inner) &&
        typeof inner === 'object') {
        rec = inner;
      }
    }
    const w: StatsWire = rec as StatsWire;
    const s: SessionStats = emptySessionStats();
    let total: number = nonNegNum(w.total);
    if (total < 0) {
      total = nonNegNum(w.sessions);
    }
    if (total < 0) {
      total = nonNegNum(w.session_total);
    }
    s.total = total;
    let active: number = nonNegNum(w.active_store);
    if (active < 0) {
      active = nonNegNum(w.active);
    }
    if (active < 0) {
      active = nonNegNum(w.active_sessions);
    }
    s.active = active;
    let archived: number = nonNegNum(w.archived);
    if (archived < 0) {
      archived = nonNegNum(w.archived_count);
    }
    s.archived = archived;
    let messages: number = nonNegNum(w.messages);
    if (messages < 0) {
      messages = nonNegNum(w.message_count);
    }
    if (messages < 0) {
      messages = nonNegNum(w.messages_total);
    }
    s.messages = messages;
    let srcObj: Object | undefined = w.by_source;
    if (srcObj === undefined || srcObj === null) {
      srcObj = w.sources;
    }
    if (srcObj === undefined || srcObj === null) {
      srcObj = w.bySource;
    }
    if (srcObj !== undefined && srcObj !== null && typeof srcObj === 'object' && !Array.isArray(srcObj)) {
      const map: Record<string, Object> = srcObj as Record<string, Object>;
      const keys: string[] = Object.keys(map);
      const list: StatsSource[] = [];
      for (let i = 0; i < keys.length; i++) {
        const key: string = keys[i];
        const c: number = countValue(map[key]);
        if (c >= 0) {
          list.push({ name: key, label: statsSourceLabel(key), count: c });
        }
      }
      s.bySource = list;
    }
    return s;
  } catch (err) {
    return null;
  }
}

export function sessionStatsHasData(s: SessionStats): boolean {
  return s.total >= 0 || s.active >= 0 || s.archived >= 0 || s.messages >= 0 || s.bySource.length > 0;
}

export function formatStatValue(n: number): string {
  return n >= 0 ? n.toString() : '—';
}

export function buildSessionStatsPath(): string {
  return '/api/sessions/stats';
}

// ---------- 空会话计数 / 清理 ----------

export interface EmptyCountInfo {
  count: number;
  /** 缺失为 -1；仅 >=0 时随 DELETE 带上 */
  revision: number;
  generation: number;
}

export function emptyCountInfo(): EmptyCountInfo {
  const info: EmptyCountInfo = { count: 0, revision: STAT_NOT_SET, generation: STAT_NOT_SET };
  return info;
}

export function buildEmptyCountPath(profile: string): string {
  const p: string = profile.trim().length > 0 ? profile.trim() : 'default';
  return '/api/sessions/empty/count?profile=' + encodeURIComponent(p);
}

/** 解析空会话计数：兼容 count / empty_count / total，可选 revision/generation 栅栏。 */
export function parseEmptyCountInfo(raw: string): EmptyCountInfo | null {
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return null;
    }
    const rec: Record<string, Object> = parsed as Record<string, Object>;
    let count: number = nonNegNum(rec['count']);
    if (count < 0) {
      count = nonNegNum(rec['empty_count']);
    }
    if (count < 0) {
      count = nonNegNum(rec['total']);
    }
    if (count < 0) {
      return null;
    }
    const info: EmptyCountInfo = { count: count, revision: STAT_NOT_SET, generation: STAT_NOT_SET };
    let rev: number = nonNegNum(rec['revision']);
    if (rev < 0) {
      rev = nonNegNum(rec['runtime_revision']);
    }
    if (rev < 0) {
      rev = nonNegNum(rec['expected_revision']);
    }
    info.revision = rev;
    let gen: number = nonNegNum(rec['generation']);
    if (gen < 0) {
      gen = nonNegNum(rec['runtime_generation']);
    }
    if (gen < 0) {
      gen = nonNegNum(rec['expected_generation']);
    }
    info.generation = gen;
    return info;
  } catch (err) {
    return null;
  }
}

export function parseEmptyCount(raw: string): number | null {
  const info: EmptyCountInfo | null = parseEmptyCountInfo(raw);
  return info === null ? null : info.count;
}

/** 清理空会话请求 ID（非幂等键，仅用于服务端去重/审计）。 */
export function makeEmptyRequestId(prefix: string, now: number, rand: number): string {
  const p: string = prefix.trim().length > 0 ? prefix.trim() : 'empty';
  const r: number = Math.floor(Math.abs(rand) * 1000000);
  return p + '-' + Math.floor(now).toString(36) + '-' + r.toString(36);
}

/** DELETE /api/sessions/empty：带 keep_pinned=false、request_id；有 revision/generation 才带。 */
export function buildEmptyDeletePath(profile: string, info: EmptyCountInfo, requestId: string): string {
  const p: string = profile.trim().length > 0 ? profile.trim() : 'default';
  let url: string = '/api/sessions/empty?profile=' + encodeURIComponent(p) +
    '&keep_pinned=false' +
    '&request_id=' + encodeURIComponent(requestId);
  if (info.revision >= 0) {
    url += '&expected_revision=' + info.revision.toString();
  }
  if (info.generation >= 0) {
    url += '&expected_generation=' + info.generation.toString();
  }
  return url;
}

export interface EmptyDeleteOutcome {
  ok: boolean;
  status: number;
  deleted: number;
  conflict: boolean;
  /** session_pinned | revision | other | '' */
  conflictReason: string;
  message: string;
}

function detailOfBody(body: string): string {
  try {
    const parsed: Object = JSON.parse(body) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return '';
    }
    const rec: Record<string, Object> = parsed as Record<string, Object>;
    const d: Object | undefined = rec['detail'];
    if (typeof d === 'string') {
      return d;
    }
    if (d !== undefined && d !== null) {
      return JSON.stringify(d);
    }
    const e: Object | undefined = rec['error'];
    if (typeof e === 'string') {
      return e;
    }
    const m: Object | undefined = rec['message'];
    if (typeof m === 'string') {
      return m;
    }
    return '';
  } catch (err) {
    const t: string = body.trim();
    return t.length > 120 ? t.substring(0, 120) : t;
  }
}

/** 解析 DELETE /api/sessions/empty 响应：2xx 成功；409 区分置顶/版本冲突并提示刷新。 */
export function parseEmptyDelete(status: number, body: string): EmptyDeleteOutcome {
  const detail: string = detailOfBody(body);
  if (status >= 200 && status < 300) {
    let deleted: number = STAT_NOT_SET;
    try {
      const parsed: Object = JSON.parse(body) as Object;
      if (parsed !== undefined && parsed !== null && !Array.isArray(parsed)) {
        const rec: Record<string, Object> = parsed as Record<string, Object>;
        deleted = nonNegNum(rec['deleted']);
        if (deleted < 0) {
          deleted = nonNegNum(rec['count']);
        }
        if (deleted < 0) {
          const ids: Object | undefined = rec['deleted_ids'];
          if (ids !== undefined && ids !== null && Array.isArray(ids)) {
            deleted = (ids as Object[]).length;
          }
        }
      }
    } catch (err) {
      deleted = STAT_NOT_SET;
    }
    const outcome: EmptyDeleteOutcome = {
      ok: true,
      status: status,
      deleted: deleted,
      conflict: false,
      conflictReason: '',
      message: deleted >= 0 ? '已清理 ' + deleted.toString() + ' 个空会话' : '已清理空会话'
    };
    return outcome;
  }
  if (status === 409) {
    const low: string = detail.toLowerCase();
    let reason: string = 'other';
    let message: string = '会话数据已变化（HTTP 409），请刷新后重试';
    if (low.indexOf('session_pinned') >= 0 || low.indexOf('pinned') >= 0) {
      reason = 'session_pinned';
      message = '有置顶的空会话未清理（HTTP 409 session_pinned），请刷新后重试';
    } else if (low.indexOf('revision') >= 0 || low.indexOf('generation') >= 0) {
      reason = 'revision';
      message = '会话版本已变化（HTTP 409），请刷新后重试';
    }
    const outcome: EmptyDeleteOutcome = {
      ok: false,
      status: status,
      deleted: STAT_NOT_SET,
      conflict: true,
      conflictReason: reason,
      message: message
    };
    return outcome;
  }
  const outcome: EmptyDeleteOutcome = {
    ok: false,
    status: status,
    deleted: STAT_NOT_SET,
    conflict: false,
    conflictReason: '',
    message: '清理失败（HTTP ' + status.toString() + (detail.length > 0 ? '：' + detail : '') + '）'
  };
  return outcome;
}

// ---------- 检查更新 ----------

export interface UpdateCheckInfo {
  available: boolean;
  currentVersion: string;
  latestVersion: string;
  /** 缺失/未知为 -1；>0 展示「落后 N 个提交」 */
  behind: number;
  canApply: boolean;
  /** 已归类的可见说明（中文 / 英文摘要 / 空串）；原始 message 见 rawMessage */
  message: string;
  rawMessage: string;
}

interface UpdateWire {
  update_available?: boolean;
  has_update?: boolean;
  available?: boolean;
  current_version?: string;
  current?: string;
  latest_version?: string;
  latest?: string;
  available_version?: string;
  remote_version?: string;
  behind?: number;
  can_apply?: boolean;
  message?: string;
}

export function emptyUpdateCheck(): UpdateCheckInfo {
  const info: UpdateCheckInfo = {
    available: false,
    currentVersion: '',
    latestVersion: '',
    behind: STAT_NOT_SET,
    canApply: false,
    message: '',
    rawMessage: ''
  };
  return info;
}

/** 后端中文 message 原样保留；英文按关键内容归成中文；其余不展示。 */
export function updateMessageSummary(raw: string): string {
  const msg: string = raw.trim();
  if (msg.length === 0) {
    return '';
  }
  if (/[\u4e00-\u9fff]/.test(msg)) {
    return msg;
  }
  const low: string = msg.toLowerCase();
  if (low.indexOf('latest') >= 0) {
    return '已是最新版本';
  }
  if (low.indexOf('reach') >= 0 || low.indexOf('update source') >= 0 ||
    low.indexOf("couldn't") >= 0 || low.indexOf('could not') >= 0) {
    return '无法连接更新源，请稍后重试';
  }
  return '';
}

/** 解析 GET /api/hermes/update/check；非对象/数组/非 JSON → null（协议视为错误）。 */
export function parseUpdateCheck(raw: string): UpdateCheckInfo | null {
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return null;
    }
    let rec: Object = parsed;
    if (typeof rec === 'object') {
      const top: Record<string, Object> = rec as Record<string, Object>;
      const hasTop: boolean = top['update_available'] !== undefined || top['current_version'] !== undefined ||
        top['available'] !== undefined || top['message'] !== undefined || top['behind'] !== undefined;
      const inner: Object | undefined = top['data'];
      if (!hasTop && inner !== undefined && inner !== null && !Array.isArray(inner) &&
        typeof inner === 'object') {
        rec = inner;
      }
    }
    const w: UpdateWire = rec as UpdateWire;
    const info: UpdateCheckInfo = emptyUpdateCheck();
    info.available = w.update_available === true || w.has_update === true || w.available === true;
    info.currentVersion = stringOf(w.current_version);
    if (info.currentVersion.length === 0) {
      info.currentVersion = stringOf(w.current);
    }
    let latest: string = stringOf(w.latest_version);
    if (latest.length === 0) {
      latest = stringOf(w.latest);
    }
    if (latest.length === 0) {
      latest = stringOf(w.available_version);
    }
    if (latest.length === 0) {
      latest = stringOf(w.remote_version);
    }
    info.latestVersion = latest;
    info.behind = nonNegNum(w.behind);
    info.canApply = w.can_apply === true;
    const msg: string = typeof w.message === 'string' ? w.message : '';
    info.rawMessage = msg;
    info.message = updateMessageSummary(msg);
    return info;
  } catch (err) {
    return null;
  }
}

export function updateCheckHasContent(info: UpdateCheckInfo): boolean {
  return info.available || info.currentVersion.length > 0 || info.latestVersion.length > 0 ||
    info.behind >= 0 || info.message.length > 0 || info.canApply;
}

/** 更新检查展示摘要（只读，不触发更新）。 */
export function updateSummary(info: UpdateCheckInfo): string {
  const parts: string[] = [];
  if (info.currentVersion.length > 0) {
    parts.push('当前 ' + info.currentVersion);
  }
  if (info.available) {
    parts.push('有新版本可用');
    if (info.latestVersion.length > 0) {
      parts.push('最新 ' + info.latestVersion);
    }
    if (info.behind > 0) {
      parts.push('落后 ' + info.behind.toString() + ' 个提交');
    } else if (info.behind < 0) {
      parts.push('落后数量未知');
    }
    if (info.message.length > 0) {
      parts.push(info.message);
    }
    if (info.canApply) {
      parts.push('请在电脑端更新（手机端不会自动更新）');
    }
  } else {
    parts.push(info.message.length > 0 ? info.message : '未发现可用更新');
  }
  return parts.join(' · ');
}

export function buildUpdateCheckPath(force: boolean): string {
  return '/api/hermes/update/check' + (force ? '?force=true' : '');
}

// ---------- 通知偏好 / 通知状态 ----------

export interface NotifyPrefs {
  ask: boolean;
  done: boolean;
}

export function defaultNotifyPrefs(): NotifyPrefs {
  const p: NotifyPrefs = { ask: true, done: true };
  return p;
}

/** 偏好原值：缺省/空串视为开；仅 '0'/'false'/'off'/'no' 视为关（与 Web hermes.notify* !== "0" 一致）。 */
export function parseNotifyPref(raw: string): boolean {
  const t: string = raw.trim().toLowerCase();
  if (t === '0' || t === 'false' || t === 'off' || t === 'no') {
    return false;
  }
  return true;
}

export function encodeNotifyPref(enabled: boolean): string {
  return enabled ? '1' : '0';
}

/** 按事件类型过滤：审批/澄清看「审批/澄清通知」，完成看「完成通知」；未知类型不发布。 */
export function shouldPublishForKind(kind: string, prefs: NotifyPrefs): boolean {
  const k: string = kind.trim().toLowerCase();
  if (k === 'done') {
    return prefs.done;
  }
  if (k === 'approval' || k === 'clarify') {
    return prefs.ask;
  }
  return false;
}

export const NOTIFY_STATE_CHECKING = 'checking';
export const NOTIFY_STATE_ENABLED = 'enabled';
export const NOTIFY_STATE_DISABLED = 'disabled';
export const NOTIFY_STATE_UNKNOWN = 'unknown';

export function notifyStateLabel(state: string): string {
  if (state === NOTIFY_STATE_ENABLED) {
    return '已开启';
  }
  if (state === NOTIFY_STATE_DISABLED) {
    return '未开启';
  }
  if (state === NOTIFY_STATE_UNKNOWN) {
    return '状态未知';
  }
  return '检测中…';
}

export function notifyStateIsEnabled(state: string): boolean {
  return state === NOTIFY_STATE_ENABLED;
}

// ---------- 消息复制 ----------

export const COPY_OK_TEXT = '已复制';
export const COPY_FAIL_TEXT = '复制失败，请长按选择';
export const COPY_EMPTY_TEXT = '没有可复制的正文';

/** 复制单条消息正文：只有 text；reasoning / tools / 附件信息都不进入剪贴板。 */
export function copyableMessageText(msg: ChatMessage): string {
  return msg.text;
}

export function hasCopyableText(msg: ChatMessage): boolean {
  return msg.text.length > 0;
}
