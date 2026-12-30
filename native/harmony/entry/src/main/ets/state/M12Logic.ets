/**
 * M12 纯逻辑（不依赖系统 Kit，可被 tools/m12-logic-tests.mjs 用 Node type stripping 测试）：
 * - 斜杠命令目录解析（categories[].pairs[] / pairs[]，数组或对象形态，去重，描述压缩 60 字）
 * - 输入过滤（仅 "/" 开头且无空白，名称前缀大小写不敏感，最多 8 条）
 * - 输入拆分（/name + arg）、本地命令分类（/new /stop /compress /compact）
 * - RPC 参数构造（commands.catalog 12s / command.dispatch 20s）
 * - command.dispatch 结果分派（alias / prefill / send+skill / output+notice / unsupported / noop）
 * - 未知/不支持回退判定与错误文案
 */

// ---------- 常量 ----------

export const CATALOG_RPC_TIMEOUT_MS: number = 12000;
export const DISPATCH_RPC_TIMEOUT_MS: number = 20000;
export const SLASH_MAX_ROWS: number = 8;
export const SLASH_DESC_MAX_LEN: number = 60;

export const SLASH_LOCAL_NEW: string = 'new';
export const SLASH_LOCAL_STOP: string = 'stop';
export const SLASH_LOCAL_COMPRESS: string = 'compress';
export const SLASH_LOCAL_DISPATCH: string = 'dispatch';

export const DISPATCH_KIND_ALIAS: string = 'alias';
export const DISPATCH_KIND_PREFILL: string = 'prefill';
export const DISPATCH_KIND_SEND: string = 'send';
export const DISPATCH_KIND_OUTPUT: string = 'output';
export const DISPATCH_KIND_UNSUPPORTED: string = 'unsupported';
export const DISPATCH_KIND_NOOP: string = 'noop';

/** exec/plugin 类命令在原生端不支持展示时给出的本地提示（作为 assistant 消息）。 */
export const DISPATCH_UNSUPPORTED_TEXT: string = '该命令暂不支持在移动端展示输出';
export const DISPATCH_ERROR_DEFAULT: string = '命令执行失败';

/** ChatStore.runSlash 结果给 ChatView 的处置类型。 */
export const SLASH_OUTCOME_HANDLED: string = 'handled';
export const SLASH_OUTCOME_SENT: string = 'sent';
export const SLASH_OUTCOME_PREFILL: string = 'prefill';
export const SLASH_OUTCOME_FALLBACK: string = 'fallback';
export const SLASH_OUTCOME_OPEN: string = 'open';
export const SLASH_OUTCOME_ERROR: string = 'error';
export const SLASH_OUTCOME_KEEP: string = 'keep';

// ---------- 类型 ----------

export interface SlashCommand {
  name: string;
  desc: string;
}

export interface SlashInput {
  matched: boolean;
  name: string;
  arg: string;
}

export interface CommandCatalogParams {
  session_id?: string;
}

export interface CommandDispatchParams {
  name: string;
  arg?: string;
  session_id?: string;
  profile?: string;
}

export interface CommandDispatchPlan {
  kind: string;
  target: string;
  text: string;
}

// ---------- 通用解析 ----------

function m12IsRecord(v: Object | undefined | null): boolean {
  return v !== undefined && v !== null && typeof v === 'object' && !Array.isArray(v);
}

function m12Record(v: Object | undefined | null): Record<string, Object> | null {
  if (!m12IsRecord(v)) {
    return null;
  }
  return v as Record<string, Object>;
}

function m12Str(rec: Record<string, Object> | null, key: string): string {
  if (rec === null) {
    return '';
  }
  const v: Object | undefined = rec[key];
  return typeof v === 'string' ? v as string : '';
}

function m12FirstStr(rec: Record<string, Object> | null, keys: string[]): string {
  if (rec === null) {
    return '';
  }
  for (let i = 0; i < keys.length; i++) {
    const s: string = m12Str(rec, keys[i]);
    if (s.trim().length > 0) {
      return s;
    }
  }
  return '';
}

// ---------- 目录解析 ----------

/**
 * commands.catalog 应答解析（与 Web store.ts:4313-4335 对齐）：
 * - 先收集 categories[].pairs[]；没有任何 raw pair 时才回退顶层 pairs[]
 * - pair 可是 [name, desc] 或 {name, desc|description}
 * - 按 name 去重（先到先得）；desc 折叠空白并截断 60 字
 * - 畸形/缺失/非数组一律静默忽略
 */
export function parseCommandCatalog(res: Record<string, Object> | null | undefined): SlashCommand[] {
  const rawPairs: Object[] = [];
  if (res !== undefined && res !== null) {
    const catsVal: Object | undefined = res['categories'];
    if (catsVal !== undefined && catsVal !== null && Array.isArray(catsVal)) {
      const cats: Object[] = catsVal as Object[];
      for (let i = 0; i < cats.length; i++) {
        const cat: Record<string, Object> | null = m12Record(cats[i]);
        if (cat === null) {
          continue;
        }
        const pairsVal: Object | undefined = cat['pairs'];
        if (pairsVal !== undefined && pairsVal !== null && Array.isArray(pairsVal)) {
          const ps: Object[] = pairsVal as Object[];
          for (let j = 0; j < ps.length; j++) {
            rawPairs.push(ps[j]);
          }
        }
      }
    }
    if (rawPairs.length === 0) {
      const flatVal: Object | undefined = res['pairs'];
      if (flatVal !== undefined && flatVal !== null && Array.isArray(flatVal)) {
        const ps: Object[] = flatVal as Object[];
        for (let j = 0; j < ps.length; j++) {
          rawPairs.push(ps[j]);
        }
      }
    }
  }
  const out: SlashCommand[] = [];
  for (let i = 0; i < rawPairs.length; i++) {
    const p: Object = rawPairs[i];
    let nm: string = '';
    let ds: string = '';
    if (Array.isArray(p)) {
      const arr: Object[] = p as Object[];
      if (arr.length > 0 && typeof arr[0] === 'string') {
        nm = arr[0] as string;
      }
      if (arr.length > 1 && typeof arr[1] === 'string') {
        ds = arr[1] as string;
      }
    } else {
      const rec: Record<string, Object> | null = m12Record(p);
      if (rec !== null) {
        nm = m12Str(rec, 'name');
        ds = m12FirstStr(rec, ['desc', 'description']);
      }
    }
    if (nm.length === 0) {
      continue;
    }
    let dup: boolean = false;
    for (let k = 0; k < out.length; k++) {
      if (out[k].name === nm) {
        dup = true;
        break;
      }
    }
    if (dup) {
      continue;
    }
    out.push({
      name: nm,
      desc: ds.replace(/\s+/g, ' ').slice(0, SLASH_DESC_MAX_LEN)
    });
  }
  return out;
}

// ---------- 输入过滤 / 拆分 ----------

/**
 * 补全查询串：仅当整段输入以 "/" 开头且不含任何空白时返回 "/" 之后的小写串；否则 null。
 * 例如 "/" → ""（列出全部），"/co" → "co"，"/co " → null。
 */
export function slashFilterQuery(text: string): string | null {
  if (text.length === 0 || text.charAt(0) !== '/') {
    return null;
  }
  if (/\s/.test(text)) {
    return null;
  }
  return text.slice(1).toLowerCase();
}

/** 过滤补全列表：name 去掉前导 "/" 后按前缀匹配（小写），最多 SLASH_MAX_ROWS 条。 */
export function filterSlashCommands(catalog: SlashCommand[], text: string): SlashCommand[] {
  const q: string | null = slashFilterQuery(text);
  const out: SlashCommand[] = [];
  if (q === null) {
    return out;
  }
  for (let i = 0; i < catalog.length && out.length < SLASH_MAX_ROWS; i++) {
    const rawName: string = catalog[i].name;
    const bare: string = rawName.charAt(0) === '/' ? rawName.slice(1) : rawName;
    if (bare.toLowerCase().startsWith(q)) {
      out.push(catalog[i]);
    }
  }
  return out;
}

const SLASH_INPUT_RE: RegExp = /^\/(\S+)(?:\s+([\s\S]*))?$/;

/** 拆分斜杠输入：/name [arg]（trim 后匹配；"/" 或非 "/" 开头 → matched=false）。 */
export function parseSlashInput(text: string): SlashInput {
  const m: RegExpExecArray | null = SLASH_INPUT_RE.exec(text.trim());
  if (m === null) {
    return { matched: false, name: '', arg: '' };
  }
  const g1: string | undefined = m[1];
  const g2: string | undefined = m[2];
  const name: string = typeof g1 === 'string' ? g1 : '';
  const rawArg: string = typeof g2 === 'string' ? g2 : '';
  return { matched: name.length > 0, name: name, arg: rawArg.trim() };
}

/** 是否按斜杠命令发送：trim 后以 "/" 开头且不含换行（与 Web sendWithResult 判定一致）。 */
export function isSlashCommandText(text: string): boolean {
  const s: string = text.trim();
  if (s.length === 0 || s.charAt(0) !== '/') {
    return false;
  }
  return s.indexOf('\n') < 0;
}

/** 本地命令分类：new | stop | compress（含 compact）| dispatch（其余全部走 command.dispatch）。 */
export function classifySlashCommand(name: string): string {
  let n: string = name.trim();
  if (n.charAt(0) === '/') {
    n = n.slice(1);
  }
  if (n === 'new') {
    return SLASH_LOCAL_NEW;
  }
  if (n === 'stop') {
    return SLASH_LOCAL_STOP;
  }
  if (n === 'compress' || n === 'compact') {
    return SLASH_LOCAL_COMPRESS;
  }
  return SLASH_LOCAL_DISPATCH;
}

/** 名称规范化：trim 并保证以单个 "/" 开头（空串原样返回）。 */
export function normalizeSlashName(name: string): string {
  const s: string = name.trim();
  if (s.length === 0) {
    return '';
  }
  return s.charAt(0) === '/' ? s : '/' + s;
}

// ---------- RPC 参数 ----------

/** commands.catalog 参数：{session_id?}（12s 超时由 ChatStore 传入）。 */
export function buildCatalogParams(sessionId: string): CommandCatalogParams {
  const p: CommandCatalogParams = {};
  const sid: string = sessionId.trim();
  if (sid.length > 0) {
    p.session_id = sid;
  }
  return p;
}

/**
 * command.dispatch 参数：{name, arg?, session_id?, profile}（20s 超时）。
 * name 统一带前导 "/"；arg/session_id 为空时省略；profile 为空回退 "default"。
 */
export function buildDispatchParams(name: string, arg: string, sessionId: string,
  profile: string): CommandDispatchParams {
  const p: CommandDispatchParams = { name: normalizeSlashName(name) };
  const a: string = arg.trim();
  if (a.length > 0) {
    p.arg = a;
  }
  const sid: string = sessionId.trim();
  if (sid.length > 0) {
    p.session_id = sid;
  }
  const pr: string = profile.trim();
  p.profile = pr.length > 0 ? pr : 'default';
  return p;
}

// ---------- 结果分派 ----------

/**
 * command.dispatch 应答分派（与 Web store.ts:3829-3860 对齐）：
 * - alias（带 target）→ 由调用方按 target 再派一次
 * - prefill（带 message）→ 回填输入框
 * - send / skill（带 message）→ 走现有发送
 * - 其余带 message 且非 exec/plugin 且无 output → 走现有发送
 * - 否则 output / notice / message 首个非空 → 本地 assistant 消息展示
 * - exec / plugin 且无任何输出 → 不支持提示；其余 → noop（调用方回退为普通发送）
 */
export function planCommandDispatch(res: Record<string, Object> | null | undefined): CommandDispatchPlan {
  if (!m12IsRecord(res)) {
    return { kind: DISPATCH_KIND_NOOP, target: '', text: '' };
  }
  const rec: Record<string, Object> = res as Record<string, Object>;
  const type: string = m12Str(rec, 'type').trim().toLowerCase();
  const target: string = m12Str(rec, 'target').trim();
  const message: string = m12Str(rec, 'message');
  const output: string = m12Str(rec, 'output');
  const notice: string = m12Str(rec, 'notice');
  if (type === 'alias') {
    if (target.length > 0) {
      return { kind: DISPATCH_KIND_ALIAS, target: normalizeSlashName(target), text: '' };
    }
    return { kind: DISPATCH_KIND_NOOP, target: '', text: '' };
  }
  if (type === 'prefill' && message.trim().length > 0) {
    return { kind: DISPATCH_KIND_PREFILL, target: '', text: message };
  }
  if ((type === 'send' || type === 'skill') && message.trim().length > 0) {
    return { kind: DISPATCH_KIND_SEND, target: '', text: message };
  }
  if (message.trim().length > 0 && output.trim().length === 0 &&
    type !== 'exec' && type !== 'plugin' && type !== 'notice') {
    return { kind: DISPATCH_KIND_SEND, target: '', text: message };
  }
  let out: string = '';
  if (output.trim().length > 0) {
    out = output;
  } else if (notice.trim().length > 0) {
    out = notice;
  } else if (message.trim().length > 0) {
    out = message;
  }
  if (out.trim().length > 0) {
    return { kind: DISPATCH_KIND_OUTPUT, target: '', text: out };
  }
  if (type === 'exec' || type === 'plugin') {
    return { kind: DISPATCH_KIND_UNSUPPORTED, target: '', text: DISPATCH_UNSUPPORTED_TEXT };
  }
  return { kind: DISPATCH_KIND_NOOP, target: '', text: '' };
}

// ---------- 错误回退 ----------

const DISPATCH_FALLBACK_RE: RegExp =
  /unknown|not[\s_\-]?found|invalid.*method|-32601|rpc_not_allowed/i;

/** 未知/不支持类错误：返回 true 时调用方回退为普通消息发送（与 Web runSlash 一致）。 */
export function isDispatchFallbackError(code: number, message: string): boolean {
  if (code === -32601) {
    return true;
  }
  return DISPATCH_FALLBACK_RE.test(message);
}

/** command.dispatch 失败文案：优先服务端 message，否则中文默认（带错误码）。 */
export function dispatchErrorMessage(code: number, message: string): string {
  const m: string = message.trim();
  if (m.length > 0) {
    return m;
  }
  if (code !== 0) {
    return DISPATCH_ERROR_DEFAULT + '（错误码 ' + code.toString() + '）';
  }
  return DISPATCH_ERROR_DEFAULT;
}
