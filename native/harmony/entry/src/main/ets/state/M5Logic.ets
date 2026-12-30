/**
 * M5 纯逻辑（不依赖系统 Kit，可被 tools/m5-logic-tests.mjs 直接测试）：
 * - cron 5/6 段表达式校验（与 Web TasksScreen 对齐）
 * - cron 任务/运行记录解析（兼容裸数组与 {jobs}/{runs} 包装、id/job_id）
 * - profile 列表解析（{profiles:[...]} 或裸数组）
 * - skills 列表解析（裸数组）、搜索过滤、排序、启停本地更新
 * - WS session.create 参数、路径/请求体构造、错误 detail 提取
 */

export interface SessionCreateParams {
  source: string;
  profile: string;
}

export interface CronJob {
  id: string;
  name: string;
  schedule: string;
  scheduleDisplay: string;
  prompt: string;
  enabled: boolean;
  paused: boolean;
  state: string;
  nextRunAt: number;
  lastRunAt: number;
  lastStatus: string;
  lastError: string;
}

export interface CronRun {
  id: string;
  title: string;
  status: string;
  startedAt: number;
  preview: string;
}

export interface CronStateInfo {
  label: string;
  tone: string;
  paused: boolean;
}

export interface ProfileItem {
  name: string;
  displayName: string;
  isDefault: boolean;
  gatewayRunning: boolean;
}

export interface SkillItem {
  name: string;
  description: string;
  category: string;
  enabled: boolean;
  usage: number;
  provenance: string;
}

export interface CronFieldSpec {
  min: number;
  max: number;
  useNames?: boolean;
  allowLast?: boolean;
  allowWeekday?: boolean;
}

function buildCronNames(): Map<string, number> {
  const m: Map<string, number> = new Map<string, number>();
  m.set('JAN', 1);
  m.set('FEB', 2);
  m.set('MAR', 3);
  m.set('APR', 4);
  m.set('MAY', 5);
  m.set('JUN', 6);
  m.set('JUL', 7);
  m.set('AUG', 8);
  m.set('SEP', 9);
  m.set('OCT', 10);
  m.set('NOV', 11);
  m.set('DEC', 12);
  m.set('SUN', 0);
  m.set('MON', 1);
  m.set('TUE', 2);
  m.set('WED', 3);
  m.set('THU', 4);
  m.set('FRI', 5);
  m.set('SAT', 6);
  return m;
}

const CRON_NAMES: Map<string, number> = buildCronNames();

// 后端 parse_schedule 先做 ^[A-Za-z\d\*\-,\/]+$ 预筛，因此 #、? 等一律不接受
const CRON_FIELD_RE: RegExp = /^[A-Za-z\d*,\/-]+$/;

export function profileOrDefault(profile: string): string {
  const p: string = profile.trim();
  return p.length > 0 ? p : 'default';
}

export function buildSessionCreateParams(profile: string): SessionCreateParams {
  return { source: 'tool', profile: profileOrDefault(profile) };
}

function cronFieldValue(tok: string, spec: CronFieldSpec): number | null {
  if (tok.length === 0) {
    return null;
  }
  if (spec.useNames === true) {
    const up: string = tok.toUpperCase();
    const named: number | undefined = CRON_NAMES.get(up);
    if (named !== undefined) {
      return named;
    }
  }
  if (!/^\d+$/.test(tok)) {
    return null;
  }
  const n: number = Number(tok);
  return n >= spec.min && n <= spec.max ? n : null;
}

function cronPlainItemOk(item: string, spec: CronFieldSpec, span: number): boolean {
  if (item.length === 0) {
    return false;
  }
  const slash: string[] = item.split('/');
  if (slash.length > 2) {
    return false;
  }
  const base: string = slash[0];
  if (base.length === 0) {
    return false;
  }
  if (slash.length === 2) {
    const st: string = slash[1];
    if (!/^\d+$/.test(st)) {
      return false;
    }
    const step: number = Number(st);
    if (step < 1 || step > span) {
      return false;
    }
  }
  if (base === '*') {
    return true;
  }
  const range: string[] = base.split('-');
  if (range.length === 2) {
    if (range[0].length === 0 || range[1].length === 0) {
      return false;
    }
    const a: number | null = cronFieldValue(range[0], spec);
    const b: number | null = cronFieldValue(range[1], spec);
    return a !== null && b !== null && a <= b;
  }
  if (range.length > 2) {
    return false;
  }
  return cronFieldValue(base, spec) !== null;
}

function cronItemOk(item: string, spec: CronFieldSpec): boolean {
  if (item.length === 0) {
    return false;
  }
  const up: string = item.toUpperCase();
  const span: number = spec.max - spec.min + 1;
  if (cronPlainItemOk(item, spec, span)) {
    return true;
  }
  if (up.indexOf('/') >= 0) {
    return false;
  }
  if (spec.allowWeekday === true) {
    if (up === 'LW') {
      return true;
    }
    if (/^L-\d+$/.test(up)) {
      const n: number = Number(up.substring(2));
      return n >= spec.min && n <= spec.max;
    }
    if (/^\d+W$/.test(up)) {
      const n: number = Number(up.substring(0, up.length - 1));
      return n >= spec.min && n <= spec.max;
    }
    return up === 'L';
  }
  if (spec.allowLast === true) {
    if (up === 'L') {
      return true;
    }
    if (/^(\d+|[A-Z]{3})L$/.test(up)) {
      return cronFieldValue(up.substring(0, up.length - 1), spec) !== null;
    }
    return false;
  }
  return false;
}

function cronFieldOk(part: string, spec: CronFieldSpec): boolean {
  if (part.length === 0 || !CRON_FIELD_RE.test(part)) {
    return false;
  }
  const items: string[] = part.split(',');
  for (let i = 0; i < items.length; i++) {
    if (items[i].length === 0) {
      return false;
    }
    if (!cronItemOk(items[i], spec)) {
      return false;
    }
  }
  return true;
}

/** 5 段（分 时 日 月 周）或 6 段（秒 分 时 日 月 周）cron 校验。 */
export function isValidCron(value: string): boolean {
  const trimmed: string = value.trim();
  if (trimmed.length === 0) {
    return false;
  }
  const parts: string[] = trimmed.split(/\s+/);
  if (parts.length !== 5 && parts.length !== 6) {
    return false;
  }
  for (let i = 0; i < parts.length; i++) {
    if (!CRON_FIELD_RE.test(parts[i])) {
      return false;
    }
  }
  const sec: CronFieldSpec = { min: 0, max: 59 };
  const min: CronFieldSpec = { min: 0, max: 59 };
  const hour: CronFieldSpec = { min: 0, max: 23 };
  const dom: CronFieldSpec = { min: 1, max: 31, allowLast: true, allowWeekday: true };
  const month: CronFieldSpec = { min: 1, max: 12, useNames: true };
  const dow: CronFieldSpec = { min: 0, max: 7, useNames: true, allowLast: true };
  if (parts.length === 6) {
    return cronFieldOk(parts[0], sec) && cronFieldOk(parts[1], min) &&
      cronFieldOk(parts[2], hour) && cronFieldOk(parts[3], dom) &&
      cronFieldOk(parts[4], month) && cronFieldOk(parts[5], dow);
  }
  return cronFieldOk(parts[0], min) && cronFieldOk(parts[1], hour) &&
    cronFieldOk(parts[2], dom) && cronFieldOk(parts[3], month) &&
    cronFieldOk(parts[4], dow);
}

function strOf(rec: Record<string, Object>, key: string): string {
  const v: Object | undefined = rec[key];
  return typeof v === 'string' ? v : '';
}

function numOf(rec: Record<string, Object>, key: string): number {
  const v: Object | undefined = rec[key];
  return typeof v === 'number' && Number.isFinite(v) ? v : 0;
}

export function parseTimeValue(value: Object | undefined): number {
  if (typeof value === 'number' && Number.isFinite(value) && value > 0) {
    return value < 100000000000 ? value * 1000 : value;
  }
  if (typeof value === 'string' && value.trim().length > 0) {
    const text: string = value.trim();
    const asNum: number = Number(text);
    if (!Number.isNaN(asNum) && Number.isFinite(asNum) && asNum > 0) {
      return asNum < 100000000000 ? asNum * 1000 : asNum;
    }
    const parsed: number = Date.parse(text);
    if (!Number.isNaN(parsed) && parsed > 0) {
      return parsed;
    }
  }
  return 0;
}

function timeOf(rec: Record<string, Object>, keys: string[]): number {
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

function readScheduleObject(value: Object): string {
  if (typeof value === 'string') {
    return value;
  }
  if (value === undefined || value === null || Array.isArray(value)) {
    return '';
  }
  const rec: Record<string, Object> = value as Record<string, Object>;
  const expr: string = strOf(rec, 'expr');
  if (expr.length > 0) {
    return expr;
  }
  const expression: string = strOf(rec, 'expression');
  if (expression.length > 0) {
    return expression;
  }
  return strOf(rec, 'value');
}

function scheduleExprOf(rec: Record<string, Object>): string {
  const s: Object | undefined = rec['schedule'];
  if (s === undefined || s === null) {
    return '';
  }
  return readScheduleObject(s);
}

function scheduleDisplayOf(rec: Record<string, Object>): string {
  const direct: string = strOf(rec, 'schedule_display');
  if (direct.length > 0) {
    return direct;
  }
  const s: Object | undefined = rec['schedule'];
  if (s === undefined || s === null) {
    return '';
  }
  const expr: string = readScheduleObject(s);
  if (expr.length > 0) {
    return expr;
  }
  if (typeof s === 'string') {
    return s;
  }
  if (!Array.isArray(s)) {
    const obj: Record<string, Object> = s as Record<string, Object>;
    const display: string = strOf(obj, 'display');
    if (display.length > 0) {
      return display;
    }
  }
  return '';
}

function recordArrayFromBody(body: string, arrayKey: string): Object[] | null {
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
  const arr: Object | undefined = rec[arrayKey];
  if (Array.isArray(arr)) {
    return arr as Object[];
  }
  return null;
}

/** 解析 GET /api/cron/jobs：裸数组或 {jobs:[...]}；id 兼容 id/job_id。 */
export function parseCronJobs(body: string): CronJob[] {
  const arr: Object[] | null = recordArrayFromBody(body, 'jobs');
  const out: CronJob[] = [];
  if (arr === null) {
    return out;
  }
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    const rec: Record<string, Object> = item as Record<string, Object>;
    let id: string = strOf(rec, 'id');
    if (id.length === 0) {
      id = strOf(rec, 'job_id');
    }
    if (id.length === 0) {
      continue;
    }
    const state: string = strOf(rec, 'state');
    const stateLower: string = state.toLowerCase();
    let enabled: boolean = true;
    const enabledRaw: Object | undefined = rec['enabled'];
    if (typeof enabledRaw === 'boolean') {
      enabled = enabledRaw;
    } else if (stateLower === 'paused' || stateLower === 'disabled') {
      enabled = false;
    }
    const pausedRaw: Object | undefined = rec['paused'];
    const paused: boolean = enabled === false || stateLower === 'paused' || pausedRaw === true;
    let name: string = strOf(rec, 'name');
    if (name.trim().length === 0) {
      name = '未命名任务';
    }
    out.push({
      id: id,
      name: name,
      schedule: scheduleExprOf(rec),
      scheduleDisplay: scheduleDisplayOf(rec),
      prompt: strOf(rec, 'prompt'),
      enabled: enabled,
      paused: paused,
      state: state,
      nextRunAt: timeOf(rec, ['next_run_at', 'nextRunAt', 'next_run']),
      lastRunAt: timeOf(rec, ['last_run_at', 'lastRunAt', 'last_run']),
      lastStatus: strOf(rec, 'last_status'),
      lastError: strOf(rec, 'last_error')
    });
  }
  return out;
}

/** 解析 GET /api/cron/jobs/{id}/runs：裸数组或 {runs:[...]}。 */
export function parseCronRuns(body: string): CronRun[] {
  const arr: Object[] | null = recordArrayFromBody(body, 'runs');
  const out: CronRun[] = [];
  if (arr === null) {
    return out;
  }
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    const rec: Record<string, Object> = item as Record<string, Object>;
    let id: string = strOf(rec, 'id');
    if (id.length === 0) {
      id = strOf(rec, 'run_id');
    }
    if (id.length === 0) {
      id = 'run_' + i.toString();
    }
    let status: string = strOf(rec, 'status');
    if (status.length === 0) {
      status = strOf(rec, 'state');
    }
    let title: string = strOf(rec, 'title');
    if (title.length === 0) {
      title = strOf(rec, 'summary');
    }
    let preview: string = strOf(rec, 'preview');
    if (preview.length === 0) {
      preview = strOf(rec, 'error');
    }
    out.push({
      id: id,
      title: title,
      status: status,
      startedAt: timeOf(rec, ['started_at', 'startedAt', 'created_at', 'at']),
      preview: preview
    });
  }
  return out;
}

export function cronJobState(job: CronJob): CronStateInfo {
  const s: string = job.state.toLowerCase();
  if (job.enabled === false || s === 'paused' || job.paused) {
    return { label: '已暂停', tone: 'muted', paused: true };
  }
  if (s === 'running') {
    return { label: '运行中', tone: 'warn', paused: false };
  }
  if (s === 'scheduled' || s === 'active' || job.enabled) {
    return { label: '已启用', tone: 'signal', paused: false };
  }
  return { label: job.state.length > 0 ? job.state : '未知', tone: 'muted', paused: false };
}

export function cronStatusFailed(status: string): boolean {
  return /fail|error|timeout|cancel|abort|exception/i.test(status);
}

export function buildCronJobsPath(): string {
  return '/api/cron/jobs';
}

export function cronJobPath(id: string): string {
  return '/api/cron/jobs/' + encodeURIComponent(id);
}

export function cronActionPath(id: string, action: string): string {
  return cronJobPath(id) + '/' + encodeURIComponent(action);
}

export function cronRunsPath(id: string): string {
  return cronJobPath(id) + '/runs?limit=20';
}

export function buildCronCreateBody(name: string, schedule: string, prompt: string): string {
  return JSON.stringify({
    name: name.trim(),
    schedule: schedule.trim(),
    prompt: prompt.trim()
  });
}

/** 解析 GET /api/profiles：{profiles:[...]} 或裸数组；name 为空跳过。 */
export function parseProfiles(body: string): ProfileItem[] {
  let raw: Object | undefined = undefined;
  try {
    raw = JSON.parse(body) as Object;
  } catch (err) {
    return [];
  }
  if (raw === undefined || raw === null) {
    return [];
  }
  let arr: Object[] | null = null;
  if (Array.isArray(raw)) {
    arr = raw as Object[];
  } else {
    const rec: Record<string, Object> = raw as Record<string, Object>;
    const p: Object | undefined = rec['profiles'];
    if (Array.isArray(p)) {
      arr = p as Object[];
    }
  }
  const out: ProfileItem[] = [];
  if (arr === null) {
    return out;
  }
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    const rec: Record<string, Object> = item as Record<string, Object>;
    const name: string = strOf(rec, 'name').trim();
    if (name.length === 0) {
      continue;
    }
    let displayName: string = strOf(rec, 'display_name').trim();
    if (displayName.length === 0) {
      displayName = strOf(rec, 'displayName').trim();
    }
    if (displayName.length === 0) {
      displayName = name;
    }
    out.push({
      name: name,
      displayName: displayName,
      isDefault: rec['is_default'] === true || rec['isDefault'] === true,
      gatewayRunning: rec['gateway_running'] === true || rec['gatewayRunning'] === true
    });
  }
  return out;
}

/** 解析 GET /api/skills：裸数组（兼容 {skills:[...]}）；name 为空跳过。 */
export function parseSkills(body: string): SkillItem[] {
  const arr: Object[] | null = recordArrayFromBody(body, 'skills');
  const out: SkillItem[] = [];
  if (arr === null) {
    return out;
  }
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    const rec: Record<string, Object> = item as Record<string, Object>;
    const name: string = strOf(rec, 'name').trim();
    if (name.length === 0) {
      continue;
    }
    out.push({
      name: name,
      description: strOf(rec, 'description'),
      category: strOf(rec, 'category'),
      enabled: rec['enabled'] === true,
      usage: numOf(rec, 'usage'),
      provenance: strOf(rec, 'provenance')
    });
  }
  return out;
}

/** 搜索 name / description / category（大小写不敏感）。 */
export function filterSkills(skills: SkillItem[], query: string): SkillItem[] {
  const q: string = query.trim().toLowerCase();
  const out: SkillItem[] = [];
  for (let i = 0; i < skills.length; i++) {
    const s: SkillItem = skills[i];
    if (q.length === 0 || s.name.toLowerCase().indexOf(q) >= 0 ||
      s.description.toLowerCase().indexOf(q) >= 0 || s.category.toLowerCase().indexOf(q) >= 0) {
      out.push(s);
    }
  }
  return out;
}

/** 启用优先 → usage 降序 → 名称升序。 */
export function sortSkills(skills: SkillItem[]): SkillItem[] {
  const copy: SkillItem[] = [];
  for (let i = 0; i < skills.length; i++) {
    const s: SkillItem = skills[i];
    copy.push({
      name: s.name,
      description: s.description,
      category: s.category,
      enabled: s.enabled,
      usage: s.usage,
      provenance: s.provenance
    });
  }
  copy.sort((a: SkillItem, b: SkillItem): number => {
    if (a.enabled !== b.enabled) {
      return a.enabled ? -1 : 1;
    }
    if (a.usage !== b.usage) {
      return b.usage - a.usage;
    }
    return a.name < b.name ? -1 : (a.name > b.name ? 1 : 0);
  });
  return copy;
}

/** 本地启停更新（失败回退时用原列表恢复）。 */
export function applySkillToggle(skills: SkillItem[], name: string, enabled: boolean): SkillItem[] {
  const out: SkillItem[] = [];
  for (let i = 0; i < skills.length; i++) {
    const s: SkillItem = skills[i];
    out.push({
      name: s.name,
      description: s.description,
      category: s.category,
      enabled: s.name === name ? enabled : s.enabled,
      usage: s.usage,
      provenance: s.provenance
    });
  }
  return out;
}

export function enabledSkillCount(skills: SkillItem[]): number {
  let n: number = 0;
  for (let i = 0; i < skills.length; i++) {
    if (skills[i].enabled) {
      n++;
    }
  }
  return n;
}

export function buildSkillsContentPath(name: string): string {
  return '/api/skills/content?name=' + encodeURIComponent(name);
}

export function buildSkillToggleBody(name: string, enabled: boolean): string {
  return JSON.stringify({ name: name, enabled: enabled });
}

/** 上游 {detail} / Hub {error,detail} 错误文案提取（截断 140 字）。 */
export function apiErrorDetail(body: string): string {
  let text: string = '';
  try {
    const raw: Object = JSON.parse(body) as Object;
    if (raw !== undefined && raw !== null && !Array.isArray(raw)) {
      const rec: Record<string, Object> = raw as Record<string, Object>;
      const detail: Object | undefined = rec['detail'];
      if (typeof detail === 'string') {
        text = detail;
      } else if (detail !== undefined && detail !== null) {
        text = JSON.stringify(detail);
      }
      if (text.length === 0) {
        const err: Object | undefined = rec['error'];
        if (typeof err === 'string') {
          text = err;
        }
      }
    }
  } catch (err) {
    return '';
  }
  return text.length > 140 ? text.substring(0, 140) : text;
}
