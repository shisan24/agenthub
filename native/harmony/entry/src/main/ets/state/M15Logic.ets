/**
 * M15 纯逻辑（不依赖系统 Kit，可被 tools/m15-logic-tests.mjs 用 Node type stripping 测试）：
 * - 定时任务新建/编辑表单：5/6 段 cron 校验、脏检查、更新 payload（{updates:{...}} 仅改动字段）
 * - 写操作结果判定（HTTP 2xx 且 body 非 ok:false）、错误提取
 * - 动作文案（pause/resume/trigger/cancel）、删除确认/成功文案
 * - 运行历史解析（时间/状态/摘要/输出，兼容裸数组、{runs}、{history}）
 */

import {
  CronJob,
  apiErrorDetail,
  isValidCron,
  parseTimeValue
} from './M5Logic';

// ---------- 常量 ----------

export const CRON_MODE_NEW: string = 'new';
export const CRON_MODE_EDIT: string = 'edit';

export const CRON_ACTION_PAUSE: string = 'pause';
export const CRON_ACTION_RESUME: string = 'resume';
export const CRON_ACTION_TRIGGER: string = 'trigger';
export const CRON_ACTION_CANCEL: string = 'cancel';

export const CRON_ERR_EMPTY_BOTH: string = '日程和提示词都要填';
export const CRON_ERR_BAD_CRON: string = '日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *';
export const CRON_ERR_PROMPT: string = '提示词不能为空';
export const CRON_ERR_NOT_OK: string = '服务端返回 ok:false';
export const CRON_ERR_OFFLINE: string = '连不上电脑';

const CRON_RUN_SUMMARY_MAX: number = 140;
const CRON_RUN_OUTPUT_MAX: number = 300;

// ---------- 类型 ----------

export interface CronFormValues {
  mode: string;
  id: string;
  name: string;
  schedule: string;
  prompt: string;
  origName: string;
  origSchedule: string;
  origPrompt: string;
}

export interface CronCreatePayload {
  name: string;
  schedule: string;
  prompt: string;
}

export interface CronUpdatesPayload {
  updates: Record<string, string>;
}

export interface CronWriteOutcome {
  ok: boolean;
  error: string;
}

export interface CronRunEntry {
  id: string;
  status: string;
  startedAt: number;
  summary: string;
  output: string;
}

// ---------- 表单校验 ----------

/** 新建校验：日程与提示词都要填；日程必须是 5/6 段 cron。通过返回空串。 */
export function cronCreateError(schedule: string, prompt: string): string {
  const s: string = schedule.trim();
  const p: string = prompt.trim();
  if (s.length === 0 || p.length === 0) {
    return CRON_ERR_EMPTY_BOTH;
  }
  if (!isValidCron(s)) {
    return CRON_ERR_BAD_CRON;
  }
  return '';
}

/**
 * 编辑校验：提示词不能为空；仅当日程相对原值有改动时才要求合法 cron
 * （原值可能是电脑给出的显示文本，未改动时绝不提交 schedule）。
 */
export function cronEditError(schedule: string, prompt: string, origSchedule: string): string {
  const p: string = prompt.trim();
  if (p.length === 0) {
    return CRON_ERR_PROMPT;
  }
  const s: string = schedule.trim();
  if (s !== origSchedule.trim() && !isValidCron(s)) {
    return CRON_ERR_BAD_CRON;
  }
  return '';
}

export function cronFormValidate(form: CronFormValues): string {
  if (form.mode === CRON_MODE_EDIT) {
    return cronEditError(form.schedule, form.prompt, form.origSchedule);
  }
  return cronCreateError(form.schedule, form.prompt);
}

export function cronFormDirty(form: CronFormValues): boolean {
  return form.name.trim() !== form.origName.trim() ||
    form.schedule.trim() !== form.origSchedule.trim() ||
    form.prompt.trim() !== form.origPrompt.trim();
}

/** 编辑时日程是电脑显示文本（不是合法 cron）且用户还没改：提示只有改成 cron 才会改日程。 */
export function cronScheduleDisplayNote(form: CronFormValues): boolean {
  const s: string = form.schedule.trim();
  return form.mode === CRON_MODE_EDIT && s === form.origSchedule.trim() && !isValidCron(s);
}

// ---------- payload ----------

/** POST /api/cron/jobs body：{name, schedule, prompt}（均去首尾空白）。 */
export function buildCronCreatePayload(name: string, schedule: string, prompt: string): string {
  const body: CronCreatePayload = {
    name: name.trim(),
    schedule: schedule.trim(),
    prompt: prompt.trim()
  };
  return JSON.stringify(body);
}

/**
 * PUT /api/cron/jobs/{id} body：{updates:{...}}，只提交相对原值真正改动的字段；
 * 没有任何改动返回空串（调用方不发送请求，提示「没有改动」）。
 */
export function buildCronUpdateBody(form: CronFormValues): string {
  const updates: Record<string, string> = {};
  let changed: boolean = false;
  const name: string = form.name.trim();
  if (name !== form.origName.trim()) {
    updates['name'] = name;
    changed = true;
  }
  const schedule: string = form.schedule.trim();
  if (schedule !== form.origSchedule.trim()) {
    updates['schedule'] = schedule;
    changed = true;
  }
  const prompt: string = form.prompt.trim();
  if (prompt !== form.origPrompt.trim()) {
    updates['prompt'] = prompt;
    changed = true;
  }
  if (!changed) {
    return '';
  }
  const payload: CronUpdatesPayload = { updates: updates };
  return JSON.stringify(payload);
}

// ---------- 写操作结果 ----------

function cronBodyIssue(body: string): string {
  let parsed: Object;
  try {
    parsed = JSON.parse(body) as Object;
  } catch (err) {
    return '';
  }
  if (parsed === undefined || parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') {
    return '';
  }
  const rec: Record<string, Object> = parsed as Record<string, Object>;
  if (rec['ok'] !== false) {
    return '';
  }
  const detail: string = apiErrorDetail(body);
  if (detail.length > 0) {
    return detail;
  }
  const msg: Object | undefined = rec['message'];
  if (typeof msg === 'string' && msg.trim().length > 0) {
    const text: string = msg.trim();
    return text.length > 140 ? text.substring(0, 140) : text;
  }
  return CRON_ERR_NOT_OK;
}

/**
 * 定时任务写操作成功判定（与 Web 一致：HTTP 2xx 即成功，但 body 明确 ok:false 视为失败；
 * 非 JSON / 无 ok 字段的 2xx 兼容旧后端按成功处理）：
 * - 未收到响应：连不上电脑
 * - HTTP 非 2xx：HTTP <status>[：detail/error]
 * - HTTP 2xx 且 body ok:false：detail/error/message 或「服务端返回 ok:false」
 */
export function cronWriteOutcome(reached: boolean, status: number, body: string): CronWriteOutcome {
  if (!reached) {
    return { ok: false, error: CRON_ERR_OFFLINE };
  }
  if (status >= 200 && status < 300) {
    const issue: string = cronBodyIssue(body);
    if (issue.length > 0) {
      return { ok: false, error: issue };
    }
    return { ok: true, error: '' };
  }
  const detail: string = apiErrorDetail(body);
  const error: string = detail.length > 0 ? 'HTTP ' + status.toString() + '：' + detail :
    'HTTP ' + status.toString();
  return { ok: false, error: error };
}

// ---------- 动作 / 删除文案 ----------

export function cronActionLabel(kind: string): string {
  if (kind === CRON_ACTION_PAUSE) {
    return '暂停任务';
  }
  if (kind === CRON_ACTION_RESUME) {
    return '恢复任务';
  }
  if (kind === CRON_ACTION_TRIGGER) {
    return '立即运行一次';
  }
  if (kind === CRON_ACTION_CANCEL) {
    return '取消运行';
  }
  return '操作';
}

export function cronActionSuccessText(kind: string): string {
  if (kind === CRON_ACTION_PAUSE) {
    return '已暂停任务';
  }
  if (kind === CRON_ACTION_RESUME) {
    return '已恢复任务';
  }
  if (kind === CRON_ACTION_TRIGGER) {
    return '已触发立即运行';
  }
  if (kind === CRON_ACTION_CANCEL) {
    return '已取消运行';
  }
  return '操作成功';
}

function cronJobLabel(name: string): string {
  const n: string = name.trim();
  return n.length > 0 ? '「' + n + '」' : '这个任务';
}

export function cronActionConfirmText(kind: string, name: string): string {
  const label: string = cronJobLabel(name);
  if (kind === CRON_ACTION_TRIGGER) {
    return '立即运行' + label + '一次？会在电脑上马上执行一次。';
  }
  if (kind === CRON_ACTION_PAUSE) {
    return '确认暂停' + label + '？暂停后到下次手动恢复前不会自动运行。';
  }
  if (kind === CRON_ACTION_RESUME) {
    return '确认恢复' + label + '？恢复后会按日程继续自动运行。';
  }
  if (kind === CRON_ACTION_CANCEL) {
    return '确认取消' + label + '正在进行的运行？已经产生的输出可能保留。';
  }
  return '确认执行这个操作？';
}

export function cronActionFailText(kind: string, detail: string): string {
  let verb: string = '操作失败';
  if (kind === CRON_ACTION_PAUSE) {
    verb = '暂停失败';
  } else if (kind === CRON_ACTION_RESUME) {
    verb = '恢复失败';
  } else if (kind === CRON_ACTION_TRIGGER) {
    verb = '触发失败';
  } else if (kind === CRON_ACTION_CANCEL) {
    verb = '取消失败';
  }
  const d: string = detail.trim();
  const text: string = d.length > 0 ? verb + '：' + d : verb;
  return text.length > 220 ? text.substring(0, 220) : text;
}

export function cronDeleteConfirmText(name: string): string {
  return '删除定时任务' + cronJobLabel(name) + '？删除后它的运行记录也会一并移除，且无法恢复。';
}

export function cronDeleteSuccessText(): string {
  return '已删除定时任务';
}

export function cronSaveSuccessText(mode: string): string {
  return mode === CRON_MODE_EDIT ? '已保存修改' : '已创建定时任务';
}

/** 仅当任务状态为运行中（或正在取消）时展示/允许「取消运行」。 */
export function cronJobRunning(job: CronJob): boolean {
  const s: string = job.state.toLowerCase();
  return s === 'running' || s === 'executing' || s === 'in_progress' || s === 'cancelling' ||
    s === 'canceling';
}

// ---------- 运行历史解析 ----------

function collapseText(text: string, max: number): string {
  const s: string = text.replace(/\s+/g, ' ').trim();
  return s.length > max ? s.substring(0, max) : s;
}

function runText(rec: Record<string, Object>, keys: string[], max: number): string {
  for (let i = 0; i < keys.length; i++) {
    const v: Object | undefined = rec[keys[i]];
    if (typeof v === 'string' && v.trim().length > 0) {
      return collapseText(v, max);
    }
  }
  return '';
}

function runTime(rec: Record<string, Object>, keys: string[]): number {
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

function runArrayFromBody(body: string): Object[] | null {
  let raw: Object | undefined = undefined;
  try {
    raw = JSON.parse(body) as Object;
  } catch (err) {
    return null;
  }
  if (raw === undefined || raw === null) {
    return null;
  }
  if (Array.isArray(raw)) {
    return raw as Object[];
  }
  const rec: Record<string, Object> = raw as Record<string, Object>;
  const runs: Object | undefined = rec['runs'];
  if (Array.isArray(runs)) {
    return runs as Object[];
  }
  const history: Object | undefined = rec['history'];
  if (Array.isArray(history)) {
    return history as Object[];
  }
  return null;
}

/**
 * 解析 GET /api/cron/jobs/{id}/runs：裸数组 / {runs} / {history}。
 * 每条：id（id/run_id/run_i）、status（status/state）、startedAt（秒/毫秒/ISO）、
 * summary（title/summary，空白折叠，截 140）、output（output/preview/result/error/message/detail，截 300）。
 */
export function parseCronRunHistory(body: string): CronRunEntry[] {
  const arr: Object[] | null = runArrayFromBody(body);
  const out: CronRunEntry[] = [];
  if (arr === null) {
    return out;
  }
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    const rec: Record<string, Object> = item as Record<string, Object>;
    let id: string = runText(rec, ['id', 'run_id'], 120);
    if (id.length === 0) {
      id = 'run_' + i.toString();
    }
    const status: string = runText(rec, ['status', 'state'], 60);
    const startedAt: number = runTime(rec,
      ['started_at', 'startedAt', 'created_at', 'at', 'finished_at', 'finishedAt']);
    const summary: string = runText(rec, ['title', 'summary'], CRON_RUN_SUMMARY_MAX);
    const output: string = runText(rec, ['output', 'preview', 'result', 'error', 'message', 'detail'],
      CRON_RUN_OUTPUT_MAX);
    out.push({
      id: id,
      status: status,
      startedAt: startedAt,
      summary: summary,
      output: output
    });
  }
  return out;
}

export function cronRunStatusLabel(status: string): string {
  const raw: string = status.trim();
  const s: string = raw.toLowerCase();
  if (s.length === 0) {
    return '未知';
  }
  if (s === 'ok' || s === 'success' || s === 'succeeded' || s === 'completed' || s === 'done') {
    return '成功';
  }
  if (s === 'running' || s === 'in_progress' || s === 'started' || s === 'executing') {
    return '运行中';
  }
  if (s === 'pending' || s === 'queued' || s === 'waiting' || s === 'scheduled') {
    return '等待中';
  }
  if (s === 'cancel' || s === 'cancelled' || s === 'canceled' || s === 'abort' || s === 'aborted') {
    return '已取消';
  }
  if (/fail|error|timeout|timed out|exception/.test(s)) {
    return '失败';
  }
  return raw;
}

export function cronRunIsError(status: string): boolean {
  return /fail|error|timeout|timed out|exception/i.test(status);
}

export function cronRunTitle(run: CronRunEntry): string {
  return run.summary.length > 0 ? run.summary : '运行记录';
}
