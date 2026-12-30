/**
 * M11 纯逻辑（不依赖系统 Kit，可被 tools/m11-logic-tests.mjs 用 Node type stripping 测试）：
 * - session.mutate 契约：mutation-snapshot 解析/栅栏回退、请求参数与 5 个 operation 的 payload、
 *   超时常量（compress 180s）、应答投影（branch 新会话 id / rewind 条数 / compress 摘要 / 新 revision）
 * - 错误映射：409 冲突 / 超时 / Hub 拒绝 / 参数无效 / 未连接 / 会话不存在 → 中文
 * - /api/model/options 解析（providers[]→models[]：string 或 {id,model,...}；容错多种字段名）
 * - 思考强度选项与文案、模型/思考成功文案
 * - 回退候选（用户消息 row_id）、导出纯文本格式与文件名
 */
import { ChatMessage, ROLE_USER } from '../model/ChatModels';

// ---------- 常量 ----------

export const OP_COMPRESS: string = 'compress';
export const OP_BRANCH: string = 'branch';
export const OP_REWIND: string = 'rewind';
export const OP_MODEL: string = 'model';
export const OP_REASONING: string = 'reasoning';

/** 与 Web store.ts:4435-4670 对齐：compress 180s；branch/rewind 30s；model/reasoning 20s。 */
export const MUTATE_TIMEOUT_COMPRESS_MS: number = 180000;
export const MUTATE_TIMEOUT_BRANCH_MS: number = 30000;
export const MUTATE_TIMEOUT_REWIND_MS: number = 30000;
export const MUTATE_TIMEOUT_MODEL_MS: number = 20000;
export const MUTATE_TIMEOUT_REASONING_MS: number = 20000;

export const MUTATE_SNAPSHOT_READ_TIMEOUT_MS: number = 10000;
export const MODEL_OPTIONS_READ_TIMEOUT_MS: number = 15000;
export const MUTATE_MAX_FOCUS_LEN: number = 200;

export const REASONING_EFFORT_DEFAULT: string = '';
export const DEFAULT_REASONING_EFFORTS: string[] = ['', 'off', 'low', 'medium', 'high'];

// ---------- 通用解析 ----------

function parseJsonRecord(raw: string): Record<string, Object> | null {
  if (raw === undefined || raw === null || raw.length === 0) {
    return null;
  }
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === null || parsed === undefined || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return null;
    }
    return parsed as Record<string, Object>;
  } catch (err) {
    return null;
  }
}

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

function numberOrNull(v: Object | undefined | null): number | null {
  if (typeof v === 'number' && Number.isFinite(v)) {
    return v;
  }
  if (typeof v === 'string') {
    const s: string = (v as string).trim();
    if (s.length > 0) {
      const n: number = Number(s);
      if (Number.isFinite(n)) {
        return n;
      }
    }
  }
  return null;
}

function intOr(v: Object | undefined | null, fallback: number): number {
  const n: number | null = numberOrNull(v);
  return n === null ? fallback : Math.floor(n);
}

function nonNegInt(v: number): number {
  if (!Number.isFinite(v) || v < 0) {
    return 0;
  }
  return Math.floor(v);
}

function truncateText(text: string, maxLen: number): string {
  const s: string = text.trim();
  if (maxLen <= 0 || s.length <= maxLen) {
    return s;
  }
  return s.substring(0, maxLen) + '…';
}

function oneLine(text: string): string {
  return text.replace(/\s+/g, ' ').trim();
}

// ---------- mutation-snapshot / 栅栏 ----------

export interface MutationSnapshot {
  ok: boolean;
  exists: boolean;
  revision: number;
  generation: number;
  hasRevision: boolean;
  hasGeneration: boolean;
}

export interface Fence {
  revision: number;
  generation: number;
}

export function mutationSnapshotPath(sessionId: string): string {
  return '/api/sessions/' + encodeURIComponent(sessionId) + '/mutation-snapshot';
}

export function modelOptionsPath(): string {
  return '/api/model/options';
}

/**
 * GET /api/sessions/{id}/mutation-snapshot →
 * {session_id, exists, runtime_revision, runtime_generation, project_id}
 * 兼容 revision / execution_generation 别名；字段缺失不伪造（hasXxx=false）。
 */
export function parseMutationSnapshot(raw: string): MutationSnapshot {
  const out: MutationSnapshot = {
    ok: false,
    exists: false,
    revision: 0,
    generation: 0,
    hasRevision: false,
    hasGeneration: false
  };
  const rec: Record<string, Object> | null = parseJsonRecord(raw);
  if (rec === null) {
    return out;
  }
  out.ok = true;
  out.exists = rec['exists'] !== false;
  const rev: number | null = numberOrNull(rec['runtime_revision']) !== null ? numberOrNull(rec['runtime_revision']) :
    numberOrNull(rec['revision']);
  const gen: number | null = numberOrNull(rec['runtime_generation']) !== null ?
    numberOrNull(rec['runtime_generation']) : numberOrNull(rec['execution_generation']);
  if (rev !== null) {
    out.revision = Math.floor(rev);
    out.hasRevision = true;
  }
  if (gen !== null) {
    out.generation = Math.floor(gen);
    out.hasGeneration = true;
  }
  return out;
}

/** 快照缺失/畸形 → 回退 session.resume 快照的 revision/execution_generation（Web 行为）。 */
export function resolveFence(snap: MutationSnapshot, fallbackRevision: number, fallbackGeneration: number): Fence {
  const fence: Fence = {
    revision: nonNegInt(fallbackRevision),
    generation: nonNegInt(fallbackGeneration)
  };
  if (!snap.ok) {
    return fence;
  }
  if (snap.hasRevision) {
    fence.revision = Math.max(0, Math.floor(snap.revision));
  }
  if (snap.hasGeneration) {
    fence.generation = Math.max(0, Math.floor(snap.generation));
  }
  return fence;
}

// ---------- session.mutate 参数 / payload ----------

export interface MutatePayload {
  focus?: string;
  target_message_id?: number;
  model?: string;
  provider?: string;
  effort?: string | null;
}

export interface MutationParams {
  session_id: string;
  request_id: string;
  expected_revision: number;
  expected_generation: number;
  operation: string;
  payload: MutatePayload;
}

export function newMutateRequestId(): string {
  return 'r_' + Date.now().toString(36) + '_' + Math.floor(Math.random() * 1679616).toString(36);
}

export function timeoutForOperation(operation: string): number {
  if (operation === OP_COMPRESS) {
    return MUTATE_TIMEOUT_COMPRESS_MS;
  }
  if (operation === OP_BRANCH) {
    return MUTATE_TIMEOUT_BRANCH_MS;
  }
  if (operation === OP_REWIND) {
    return MUTATE_TIMEOUT_REWIND_MS;
  }
  if (operation === OP_MODEL) {
    return MUTATE_TIMEOUT_MODEL_MS;
  }
  if (operation === OP_REASONING) {
    return MUTATE_TIMEOUT_REASONING_MS;
  }
  return 30000;
}

export function normalizeFocus(focus: string): string {
  if (focus === undefined || focus === null) {
    return '';
  }
  const s: string = oneLine(focus);
  return s.length > MUTATE_MAX_FOCUS_LEN ? s.substring(0, MUTATE_MAX_FOCUS_LEN) : s;
}

export function compressPayload(focus: string): MutatePayload {
  const f: string = normalizeFocus(focus);
  if (f.length === 0) {
    return {};
  }
  return { focus: f };
}

export function branchPayload(): MutatePayload {
  return {};
}

export function rewindPayload(rowId: number): MutatePayload {
  return { target_message_id: Math.floor(rowId) };
}

export function modelPayload(model: string, provider: string): MutatePayload {
  const m: string = typeof model === 'string' ? model.trim() : '';
  const p: string = typeof provider === 'string' ? provider.trim() : '';
  if (p.length === 0) {
    return { model: m };
  }
  return { model: m, provider: p };
}

/** effort 为空串 → null（清除会话级思考强度覆盖，与 Web `effort || null` 一致）。 */
export function reasoningPayload(effort: string): MutatePayload {
  const e: string = typeof effort === 'string' ? effort.trim().toLowerCase() : '';
  if (e.length === 0) {
    return { effort: null };
  }
  return { effort: e };
}

export function buildMutateParams(sessionId: string, requestId: string, fence: Fence, operation: string,
  payload: MutatePayload): MutationParams {
  return {
    session_id: sessionId,
    request_id: requestId,
    expected_revision: nonNegInt(fence.revision),
    expected_generation: nonNegInt(fence.generation),
    operation: operation,
    payload: payload
  };
}

// ---------- session.mutate 应答投影 ----------

export interface MutateResultView {
  revision: number;
  hasRevision: boolean;
  branchChildId: string;
  rewoundCount: number;
  compressPending: boolean;
  compressHeadline: string;
}

function nestedResult(res: Record<string, Object>): Record<string, Object> | null {
  return asRecord(res['result']);
}

function resultStr(res: Record<string, Object>, key: string): string {
  const top: string = strField(res, key).trim();
  if (top.length > 0) {
    return top;
  }
  const nested: Record<string, Object> | null = nestedResult(res);
  return firstStr(nested, [key]);
}

function resultNum(res: Record<string, Object>, key: string): number | null {
  const top: number | null = numberOrNull(res[key]);
  if (top !== null) {
    return top;
  }
  const nested: Record<string, Object> | null = nestedResult(res);
  if (nested === null) {
    return null;
  }
  return numberOrNull(nested[key]);
}

/**
 * 解析 session.mutate 回执：
 * - revision：后续栅栏（res.revision / res.result.revision）
 * - branch：branched_session_id（优先顶层，再 result）；与父会话相同视为无效
 * - rewind：rewound_count
 * - compress：status==='pending'；summary.headline / summary.token_line
 */
export function parseMutateResult(operation: string, res: Record<string, Object>,
  parentSessionId: string): MutateResultView {
  const out: MutateResultView = {
    revision: 0,
    hasRevision: false,
    branchChildId: '',
    rewoundCount: 0,
    compressPending: false,
    compressHeadline: ''
  };
  const rev: number | null = resultNum(res, 'revision');
  if (rev !== null) {
    out.revision = Math.max(0, Math.floor(rev));
    out.hasRevision = true;
  }
  if (operation === OP_BRANCH) {
    const topChild: string = strField(res, 'branched_session_id').trim();
    const nested: Record<string, Object> | null = nestedResult(res);
    const nestedChild: string = firstStr(nested, ['branched_session_id']);
    const fallback: string = resultStr(res, 'session_id');
    let child: string = topChild.length > 0 ? topChild : (nestedChild.length > 0 ? nestedChild : fallback);
    if (child === parentSessionId) {
      child = '';
    }
    out.branchChildId = child;
  } else if (operation === OP_REWIND) {
    const n: number | null = resultNum(res, 'rewound_count');
    out.rewoundCount = n !== null && n > 0 ? Math.floor(n) : 0;
  } else if (operation === OP_COMPRESS) {
    const status: string = resultStr(res, 'status');
    out.compressPending = status === 'pending';
    const summary: Record<string, Object> | null = asRecord(res['summary']);
    const nested: Record<string, Object> | null = nestedResult(res);
    const nestedSummary: Record<string, Object> | null = nested === null ? null : asRecord(nested['summary']);
    const headline: string = firstStr(summary, ['headline', 'token_line']) ||
      firstStr(nestedSummary, ['headline', 'token_line']);
    out.compressHeadline = truncateText(headline, 80);
  }
  return out;
}

export function compressSuccessMessage(view: MutateResultView): string {
  if (view.compressPending) {
    return '压缩还在后台运行，完成后刷新会话';
  }
  if (view.compressHeadline.length > 0) {
    return view.compressHeadline;
  }
  return '已请求压缩上下文';
}

// ---------- 操作文案 / 错误映射 ----------

export function operationLabel(operation: string): string {
  if (operation === OP_COMPRESS) {
    return '压缩上下文';
  }
  if (operation === OP_BRANCH) {
    return '分叉会话';
  }
  if (operation === OP_REWIND) {
    return '回退';
  }
  if (operation === OP_MODEL) {
    return '切换模型';
  }
  if (operation === OP_REASONING) {
    return '设置思考强度';
  }
  return '会话操作';
}

export function mutateSuccessMessage(operation: string, view: MutateResultView, model: string,
  effort: string): string {
  if (operation === OP_COMPRESS) {
    return compressSuccessMessage(view);
  }
  if (operation === OP_BRANCH) {
    return '已分叉为新会话';
  }
  if (operation === OP_REWIND) {
    return view.rewoundCount > 0 ? '已回退 ' + view.rewoundCount.toString() + ' 条消息' : '已回退';
  }
  if (operation === OP_MODEL) {
    return '已切换模型 ' + model;
  }
  if (operation === OP_REASONING) {
    return '思考强度：' + reasoningEffortLabel(effort);
  }
  return '操作已完成';
}

/**
 * JSON-RPC / 传输错误 → 中文：
 * - code 0 传输层（超时/未连接/关闭）；code !== 0 服务端 JSON-RPC 错误（-32601 拒绝 / -32602 参数）
 * - 409 冲突（消息文本含 409/conflict/revision/generation/stale）
 * - 超时按 operation 的调用点超时给出秒数；拒绝含 Hub strict_mutate 的 rpc_not_allowed
 */
export function mutateErrorMessage(operation: string, code: number, rawMessage: string): string {
  const label: string = operationLabel(operation);
  const msg: string = typeof rawMessage === 'string' ? rawMessage.trim() : '';
  const lower: string = msg.toLowerCase();
  if (lower.includes('409') || lower.includes('conflict') || lower.includes('stale') ||
    lower.includes('expected_revision') || lower.includes('expected_generation') ||
    lower.includes('revision') || lower.includes('generation')) {
    return '操作冲突（409）：会话状态已变化，正在刷新会话，请稍后重试';
  }
  if (code === -32601 || lower.includes('rpc_not_allowed') || lower.includes('not_allowed') ||
    lower.includes('not allowed') || lower.includes('mutate_op_not_allowed') || lower.includes('forbidden') ||
    lower.includes('denied') || lower.includes('rejected')) {
    return '操作被拒绝：当前连接不允许「' + label + '」（Hub/网关策略限制或当前状态不可操作）';
  }
  if (code === -32602 || lower.includes('invalid') || lower.includes('bad request') ||
    lower.includes('参数')) {
    return '操作参数无效，请检查后重试（' + label + '）';
  }
  if (code === 0 && (lower.includes('超时') || lower.includes('timeout') || lower.includes('timed out'))) {
    const seconds: number = Math.round(timeoutForOperation(operation) / 1000);
    return label + '超时（已等待 ' + seconds.toString() + ' 秒），请稍后刷新会话确认是否已完成';
  }
  if (lower.includes('未连接') || lower.includes('not connected') || lower.includes('websocket') ||
    lower.includes('已关闭') || lower.includes('closed')) {
    return '尚未连接，无法' + label + '，请检查连接后重试';
  }
  if (lower.includes('not found') || lower.includes('不存在')) {
    return '会话不存在或已被删除（' + label + '失败）';
  }
  if (msg.length > 0) {
    return label + '失败：' + truncateText(msg, 80);
  }
  return label + '失败，请稍后重试';
}

export function parseErrorDetail(body: string): string {
  const rec: Record<string, Object> | null = parseJsonRecord(body);
  if (rec === null) {
    return '';
  }
  const detail: string = firstStr(rec, ['detail', 'message', 'error']);
  return truncateText(detail, 120);
}

export function snapshotErrorMessage(status: number, body: string): string {
  if (status === 401) {
    return '登录已过期，请重新登录';
  }
  if (status === 403) {
    return '没有权限访问该会话';
  }
  if (status === 404) {
    return '会话不存在或已被删除';
  }
  if (status === 409) {
    return '会话状态冲突（409），请刷新后重试';
  }
  if (status === 429) {
    return '操作过于频繁（429），请稍后重试';
  }
  if (status >= 500) {
    return '服务暂时不可用（HTTP ' + status.toString() + '），请稍后重试';
  }
  const detail: string = parseErrorDetail(body);
  return '获取会话状态失败（HTTP ' + status.toString() + '）' + (detail.length > 0 ? '：' + detail : '');
}

export function modelOptionsErrorMessage(status: number, body: string): string {
  if (status === 401) {
    return '登录已过期，请重新登录';
  }
  if (status === 403) {
    return '没有权限读取模型列表';
  }
  if (status === 404) {
    return '当前网关不支持模型列表接口（可能版本过旧）';
  }
  if (status === 429) {
    return '读取模型列表过于频繁（429），请稍后重试';
  }
  if (status >= 500) {
    return '读取模型列表失败（HTTP ' + status.toString() + '），请稍后重试';
  }
  const detail: string = parseErrorDetail(body);
  return '读取模型列表失败（HTTP ' + status.toString() + '）' + (detail.length > 0 ? '：' + detail : '');
}

/** 会话操作前置检查：同一时刻只一个 mutate / 已连接 / 有会话。合法返回空串。 */
export function operationBlockedReason(busy: boolean, connected: boolean, hasSession: boolean): string {
  if (busy) {
    return '已有会话操作进行中，请稍候';
  }
  if (!hasSession) {
    return '请先打开一个会话';
  }
  if (!connected) {
    return '尚未连接，请稍后重试';
  }
  return '';
}

// ---------- /api/model/options ----------

export interface ModelOption {
  /** provider slug（用于 operation=model 的 payload.provider） */
  provider: string;
  providerLabel: string;
  /** 模型 id（用于 payload.model） */
  model: string;
  label: string;
}

export interface ModelOptionsResult {
  ok: boolean;
  options: ModelOption[];
  reasoningEfforts: string[];
  error: string;
}

function modelIdOf(item: Object): string {
  if (typeof item === 'string') {
    return (item as string).trim();
  }
  const rec: Record<string, Object> | null = asRecord(item);
  return firstStr(rec, ['id', 'model', 'value', 'name', 'label']);
}

function modelLabelOf(item: Object, id: string): string {
  if (typeof item === 'string') {
    return id;
  }
  const rec: Record<string, Object> | null = asRecord(item);
  const label: string = firstStr(rec, ['label', 'display_name', 'name', 'title']);
  return label.length > 0 ? label : id;
}

function addModelOption(out: ModelOption[], provider: string, providerLabel: string, item: Object): void {
  const id: string = modelIdOf(item);
  if (id.length === 0) {
    return;
  }
  for (let i = 0; i < out.length; i++) {
    if (out[i].provider === provider && out[i].model === id) {
      return;
    }
  }
  out.push({
    provider: provider,
    providerLabel: providerLabel.length > 0 ? providerLabel : provider,
    model: id,
    label: modelLabelOf(item, id)
  });
}

function parseProviderModels(out: ModelOption[], p: Record<string, Object>): void {
  const slug: string = firstStr(p, ['slug', 'id', 'provider', 'name']);
  const label: string = firstStr(p, ['name', 'label', 'display_name', 'title']);
  const modelsVal: Object | undefined = p['models'] !== undefined ? p['models'] : p['model_list'];
  if (modelsVal === undefined || modelsVal === null || !Array.isArray(modelsVal)) {
    return;
  }
  const arr: Object[] = modelsVal as Object[];
  for (let i = 0; i < arr.length; i++) {
    addModelOption(out, slug, label, arr[i]);
  }
}

function normalizeEffort(raw: string): string {
  return raw.trim().toLowerCase();
}

function addEffort(out: string[], raw: string): void {
  const e: string = normalizeEffort(raw);
  if (e.length === 0) {
    return;
  }
  for (let i = 0; i < out.length; i++) {
    if (out[i] === e) {
      return;
    }
  }
  out.push(e);
}

function parseEffortList(out: string[], val: Object | undefined | null): void {
  if (val === undefined || val === null) {
    return;
  }
  if (Array.isArray(val)) {
    const arr: Object[] = val as Object[];
    for (let i = 0; i < arr.length; i++) {
      const item: Object = arr[i];
      if (typeof item === 'string') {
        addEffort(out, item as string);
      } else {
        const rec: Record<string, Object> | null = asRecord(item);
        addEffort(out, firstStr(rec, ['value', 'id', 'effort', 'name']));
      }
    }
    return;
  }
  const rec: Record<string, Object> | null = asRecord(val);
  if (rec !== null) {
    const nested: Object | undefined = rec['efforts'] !== undefined ? rec['efforts'] : rec['options'];
    if (nested !== undefined && nested !== null) {
      parseEffortList(out, nested);
      return;
    }
    // {"off": {...}, "low": {...}} 形式：按键名取值
    const keys: string[] = Object.keys(rec);
    for (let i = 0; i < keys.length; i++) {
      addEffort(out, keys[i]);
    }
  }
}

function parseReasoningEfforts(rec: Record<string, Object>): string[] {
  const out: string[] = [];
  const keys: string[] = ['reasoning_efforts', 'reasoningEfforts', 'efforts', 'reasoning', 'reasoning_levels'];
  for (let i = 0; i < keys.length; i++) {
    parseEffortList(out, rec[keys[i]]);
  }
  if (out.length === 0) {
    return DEFAULT_REASONING_EFFORTS.slice();
  }
  if (out[0] !== REASONING_EFFORT_DEFAULT) {
    out.unshift(REASONING_EFFORT_DEFAULT);
  }
  return out;
}

/**
 * /api/model/options 解析（字段未逐一核对，容错优先）：
 * - {providers:[{slug|id|name, name|label, models:[string|{id|model,...}]}]}（Web 实际渲染形态）
 * - 顶层 {models:[...]} / {options:[...]} 扁平列表
 * - reasoning_efforts / efforts / reasoning:{efforts:[...]}；缺省 off/low/medium/high
 */
export function parseModelOptions(raw: string): ModelOptionsResult {
  const out: ModelOptionsResult = {
    ok: false,
    options: [],
    reasoningEfforts: DEFAULT_REASONING_EFFORTS.slice(),
    error: ''
  };
  let parsed: Object | null = null;
  try {
    parsed = JSON.parse(raw) as Object;
  } catch (err) {
    out.error = '模型列表响应格式异常';
    return out;
  }
  if (parsed === null || parsed === undefined) {
    out.error = '模型列表响应为空';
    return out;
  }
  if (Array.isArray(parsed)) {
    const arr: Object[] = parsed as Object[];
    for (let i = 0; i < arr.length; i++) {
      addModelOption(out.options, '', '', arr[i]);
    }
    out.ok = true;
    return out;
  }
  const rec: Record<string, Object> | null = asRecord(parsed);
  if (rec === null) {
    out.error = '模型列表响应格式异常';
    return out;
  }
  out.ok = true;
  out.reasoningEfforts = parseReasoningEfforts(rec);
  const providersVal: Object | undefined = rec['providers'];
  if (providersVal !== undefined && providersVal !== null && Array.isArray(providersVal)) {
    const providers: Object[] = providersVal as Object[];
    for (let i = 0; i < providers.length; i++) {
      const p: Record<string, Object> | null = asRecord(providers[i]);
      if (p !== null) {
        parseProviderModels(out.options, p);
      }
    }
  }
  if (out.options.length === 0) {
    const flatVal: Object | undefined = rec['models'] !== undefined ? rec['models'] : rec['options'];
    if (flatVal !== undefined && flatVal !== null && Array.isArray(flatVal)) {
      const flat: Object[] = flatVal as Object[];
      for (let i = 0; i < flat.length; i++) {
        const item: Object = flat[i];
        const itemRec: Record<string, Object> | null = asRecord(item);
        const provider: string = firstStr(itemRec, ['provider', 'provider_id', 'provider_slug', 'slug']);
        addModelOption(out.options, provider, provider, item);
      }
    }
  }
  return out;
}

export function reasoningEffortLabel(effort: string): string {
  const e: string = typeof effort === 'string' ? effort.trim().toLowerCase() : '';
  if (e.length === 0) {
    return '默认';
  }
  if (e === 'off') {
    return 'off（关闭）';
  }
  if (e === 'low') {
    return 'low（低）';
  }
  if (e === 'medium') {
    return 'medium（中）';
  }
  if (e === 'high') {
    return 'high（高）';
  }
  return e;
}

export function modelOptionDescription(option: ModelOption): string {
  const label: string = option.label.length > 0 ? option.label : option.model;
  const provider: string = option.providerLabel.length > 0 ? option.providerLabel : option.provider;
  if (label === option.model) {
    return (provider.length > 0 ? provider + ' · ' : '') + option.model;
  }
  return (provider.length > 0 ? provider + ' · ' : '') + label + '（' + option.model + '）';
}

// ---------- 回退候选 / 二次确认 ----------

export interface RewindCandidate {
  rowId: number;
  messageId: string;
  preview: string;
}

export function rewindPreview(text: string): string {
  return truncateText(oneLine(typeof text === 'string' ? text : ''), 40);
}

export function rewindCandidates(messages: ChatMessage[]): RewindCandidate[] {
  const out: RewindCandidate[] = [];
  if (messages === undefined || messages === null) {
    return out;
  }
  for (let i = 0; i < messages.length; i++) {
    const m: ChatMessage = messages[i];
    if (m === undefined || m === null || m.role !== ROLE_USER) {
      continue;
    }
    if (!(typeof m.rowId === 'number' && Number.isFinite(m.rowId) && m.rowId > 0)) {
      continue;
    }
    if (m.status === 'sending' || m.status === 'queued' || m.status === 'failed') {
      continue;
    }
    out.push({
      rowId: Math.floor(m.rowId),
      messageId: m.id,
      preview: rewindPreview(m.text)
    });
  }
  return out;
}

export function rewindConfirmText(preview: string): string {
  const p: string = rewindPreview(preview);
  const target: string = p.length > 0 ? '「' + p + '」' : '这条提问';
  return '回退到' + target + '之前？该提问和它之后的回复都会被删除，不可恢复。';
}

export function rewindBlockedReason(running: boolean, ready: boolean): string {
  if (running) {
    return '正在生成中，先停止再回退';
  }
  if (!ready) {
    return '尚未连接，无法回退';
  }
  return '';
}

// ---------- 导出纯文本 ----------

function isExportableMessage(msg: ChatMessage): boolean {
  if (msg === undefined || msg === null) {
    return false;
  }
  if (msg.role !== ROLE_USER && msg.role !== 'assistant') {
    return false;
  }
  if (msg.status === 'sending' || msg.status === 'queued' || msg.status === 'failed') {
    return false;
  }
  return typeof msg.text === 'string' && msg.text.trim().length > 0;
}

/**
 * 纯文本导出（无 Markdown 标记）：
 *   标题：<title>
 *   ====================
 *
 *   我：
 *   <text>
 *
 *   Hermes：
 *   <text>
 *
 *   ---
 *
 * 新的一轮用户提问前插入 --- 分隔；跳过空正文与未落库的发送中/失败消息。
 */
export function buildExportText(title: string, messages: ChatMessage[]): string {
  const safeTitle: string = typeof title === 'string' && title.trim().length > 0 ? title.trim() : '会话';
  const lines: string[] = ['标题：' + safeTitle, '====================', ''];
  let userTurns: number = 0;
  const list: ChatMessage[] = messages === undefined || messages === null ? [] : messages;
  for (let i = 0; i < list.length; i++) {
    const msg: ChatMessage = list[i];
    if (!isExportableMessage(msg)) {
      continue;
    }
    const text: string = msg.text.trim();
    if (msg.role === ROLE_USER) {
      if (userTurns > 0) {
        lines.push('', '---', '');
      }
      userTurns++;
      lines.push('我：', '', text, '');
    } else {
      lines.push('Hermes：', '', text, '');
    }
  }
  return lines.join('\n').trimEnd() + '\n';
}

export function exportFileName(title: string): string {
  let base: string = typeof title === 'string' ? title.trim() : '';
  if (base.length === 0) {
    base = '会话';
  }
  base = base.replace(/[\\/:*?"<>|\r\n\t]/g, '_');
  base = truncateText(base, 40);
  if (base.length === 0) {
    base = '会话';
  }
  return base + '.txt';
}

export function exportCharCount(text: string): number {
  return typeof text === 'string' ? text.length : 0;
}
