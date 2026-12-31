/**
 * M18 纯逻辑（不依赖系统 Kit，可被 tools/m18-logic-tests.mjs 用 Node type stripping 测试）：
 * - 会话全文搜索：GET /api/sessions/search?q=&limit=20（Hub 0.1.3+）
 * - 340ms 防抖、请求序号守卫（旧响应丢弃）、空搜索不显示
 * - 响应解析：results 数组或顶层数组；字段容错（session_id/id、title、snippet/text/preview/content）；
 *   按 session_id 去重（保留首次出现）；跳过无法定位会话的项；格式异常/失败不报成空列表
 * - 展示语义与 Web src/next/SessionsScreen.tsx:286-326, 765-808 一致：
 *   加载中「正在搜消息内容…」、错误「全文搜索失败，仅显示本地结果」+ 重试、空不显示、标签「来自消息」
 */

// ---------- 常量 ----------

export const SEARCH_DEBOUNCE_MS: number = 340;
export const SEARCH_LIMIT_DEFAULT: number = 20;
export const SEARCH_LIMIT_MAX: number = 50;

export const SEARCH_KIND_OK: string = 'ok';
export const SEARCH_KIND_UNAUTHORIZED: string = 'unauthorized';
export const SEARCH_KIND_ERROR: string = 'error';

export const SEARCH_STATE_HIDDEN: string = '';
export const SEARCH_STATE_LOADING: string = 'loading';
export const SEARCH_STATE_ERROR: string = 'error';
export const SEARCH_STATE_OK: string = 'ok';

export const SEARCH_SECTION_TITLE: string = '消息内容匹配';
export const SEARCH_TAG_SOURCE: string = '来自消息';
export const SEARCH_NOTE_LOADING: string = '正在搜消息内容…';
export const SEARCH_ERR_FALLBACK: string = '全文搜索失败，仅显示本地结果';
export const SEARCH_ERR_UNAUTHORIZED: string = '登录已过期，请重新登录';
export const SEARCH_ERR_UNSUPPORTED: string = '当前电脑的 Hub 版本较旧，不支持全文搜索';
export const SEARCH_ERR_FORMAT: string = '全文搜索返回格式异常';
export const SEARCH_ERR_PREFIX: string = '全文搜索失败';

export const SEARCH_ID_MAX: number = 200;
export const SEARCH_TITLE_MAX: number = 200;
export const SEARCH_SNIPPET_MAX: number = 400;
export const SEARCH_TITLE_FALLBACK_LEN: number = 18;

// ---------- 类型 ----------

export interface SearchHit {
  sessionId: string;
  title: string;
  snippet: string;
  tag: string;
}

export interface SearchParse {
  kind: string;
  error: string;
  httpStatus: number;
  hits: SearchHit[];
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

/** 会话 ID 容错：字符串或数字；其它类型忽略。 */
function recId(rec: Record<string, Object> | null, key: string): string {
  if (rec === null) {
    return '';
  }
  const v: Object | undefined = rec[key];
  if (typeof v === 'string') {
    const s: string = v.trim();
    return s.length > SEARCH_ID_MAX ? s.substring(0, SEARCH_ID_MAX) : s;
  }
  if (typeof v === 'number' && Number.isFinite(v)) {
    return Math.floor(v).toString();
  }
  return '';
}

/** 折叠空白（与 Web `.replace(/\s+/g, " ")` 一致），超长截断。 */
export function collapseSnippet(raw: string, max: number): string {
  const s: string = raw.replace(/\s+/g, ' ').trim();
  if (s.length <= max) {
    return s;
  }
  return s.substring(0, max) + '…';
}

// ---------- 路径与参数 ----------

/** 搜索 limit：缺省/非法/非正 → 20；超过 50 → 50；向下取整。 */
export function searchLimit(limit?: number): number {
  if (limit === undefined || !Number.isFinite(limit) || limit <= 0) {
    return SEARCH_LIMIT_DEFAULT;
  }
  const n: number = Math.floor(limit);
  if (n < 1) {
    return SEARCH_LIMIT_DEFAULT;
  }
  return n > SEARCH_LIMIT_MAX ? SEARCH_LIMIT_MAX : n;
}

/** GET /api/sessions/search?q=<q>&limit=<limit>（q 去首尾空白后编码；profile 由 HubHttp 追加）。 */
export function searchSessionsPath(q: string, limit?: number): string {
  return '/api/sessions/search?q=' + encodeURIComponent(q.trim()) + '&limit=' +
    searchLimit(limit).toString();
}

/** 搜索词是否应触发远端全文搜索（去空白后非空）。 */
export function shouldSearchRemote(raw: string): boolean {
  return raw.trim().length > 0;
}

/** 请求序号守卫：响应是否过期（过期应丢弃）。 */
export function isStaleSearchResponse(seq: number, currentSeq: number): boolean {
  return seq !== currentSeq;
}

// ---------- 单条命中解析 ----------

function firstNonEmpty(rec: Record<string, Object>, keys: string[]): string {
  for (let i = 0; i < keys.length; i++) {
    const s: string = recText(rec, keys[i], 4000);
    if (s.length > 0) {
      return s;
    }
  }
  return '';
}

/** 单条结果字段容错：无可用会话 ID 返回 null；title/snippet 缺失留空，由展示层兜底。 */
export function normalizeSearchHit(item: Object | null | undefined): SearchHit | null {
  const rec: Record<string, Object> | null = asRecord(item);
  if (rec === null) {
    return null;
  }
  let sessionId: string = recId(rec, 'session_id');
  if (sessionId.length === 0) {
    sessionId = recId(rec, 'id');
  }
  if (sessionId.length === 0) {
    return null;
  }
  const title: string = recText(rec, 'title', SEARCH_TITLE_MAX);
  const rawSnippet: string = firstNonEmpty(rec, ['snippet', 'text', 'preview', 'content']);
  const snippet: string = rawSnippet.length > 0 ? collapseSnippet(rawSnippet, SEARCH_SNIPPET_MAX) : '';
  const hit: SearchHit = {
    sessionId: sessionId,
    title: title,
    snippet: snippet,
    tag: SEARCH_TAG_SOURCE
  };
  return hit;
}

/** 命中列表：跳过非法项 + 按 sessionId 去重（保留首次出现）。 */
export function normalizeSearchHits(items: Object[]): SearchHit[] {
  const out: SearchHit[] = [];
  const seen: Record<string, boolean> = {};
  for (let i = 0; i < items.length; i++) {
    const hit: SearchHit | null = normalizeSearchHit(items[i]);
    if (hit === null) {
      continue;
    }
    if (seen[hit.sessionId] === true) {
      continue;
    }
    seen[hit.sessionId] = true;
    out.push(hit);
  }
  return out;
}

// ---------- 响应解析 ----------

function bodyErrorDetail(raw: string): string {
  try {
    const parsed = JSON.parse(raw) as Object;
    const rec: Record<string, Object> | null = asRecord(parsed);
    if (rec === null) {
      return '';
    }
    return firstNonEmpty(rec, ['detail', 'error', 'message']);
  } catch (err) {
    return '';
  }
}

function searchResult(kind: string, error: string, httpStatus: number, hits: SearchHit[]): SearchParse {
  const r: SearchParse = {
    kind: kind,
    error: error,
    httpStatus: httpStatus,
    hits: hits
  };
  return r;
}

/**
 * 解析 GET /api/sessions/search 响应：
 * - 401/403 → unauthorized；404 → 旧 Hub 不支持；其它非 2xx → error（HTTP 状态 + detail/error/message）
 * - 2xx：非 JSON / 非对象且非数组 / 对象缺 results 数组 / 200 ok:false → error（不报成空列表）
 * - 2xx：顶层数组或 {results:[...]} → ok + 去重后的 hits（可能为空数组，空则视图不显示）
 */
export function parseSearchResponse(httpStatus: number, raw: string): SearchParse {
  if (httpStatus === 401 || httpStatus === 403) {
    return searchResult(SEARCH_KIND_UNAUTHORIZED, SEARCH_ERR_UNAUTHORIZED, httpStatus, []);
  }
  if (httpStatus === 404) {
    return searchResult(SEARCH_KIND_ERROR, SEARCH_ERR_UNSUPPORTED, httpStatus, []);
  }
  if (httpStatus < 200 || httpStatus >= 300) {
    const detail: string = bodyErrorDetail(raw);
    const msg: string = SEARCH_ERR_PREFIX + '（HTTP ' + httpStatus.toString() + '）' +
      (detail.length > 0 ? '：' + detail : '');
    return searchResult(SEARCH_KIND_ERROR, msg, httpStatus, []);
  }
  const text: string = raw.trim();
  if (text.length === 0) {
    return searchResult(SEARCH_KIND_ERROR, SEARCH_ERR_FORMAT, httpStatus, []);
  }
  let parsed: Object | null = null;
  try {
    parsed = JSON.parse(text) as Object;
  } catch (err) {
    return searchResult(SEARCH_KIND_ERROR, SEARCH_ERR_FORMAT, httpStatus, []);
  }
  if (parsed === null || parsed === undefined) {
    return searchResult(SEARCH_KIND_ERROR, SEARCH_ERR_FORMAT, httpStatus, []);
  }
  if (Array.isArray(parsed)) {
    return searchResult(SEARCH_KIND_OK, '', httpStatus, normalizeSearchHits(parsed as Object[]));
  }
  const rec: Record<string, Object> | null = asRecord(parsed);
  if (rec === null) {
    return searchResult(SEARCH_KIND_ERROR, SEARCH_ERR_FORMAT, httpStatus, []);
  }
  if (rec['ok'] === false) {
    const detail: string = firstNonEmpty(rec, ['detail', 'error', 'message']);
    const msg: string = detail.length > 0 ? SEARCH_ERR_PREFIX + '：' + detail : SEARCH_ERR_FALLBACK;
    return searchResult(SEARCH_KIND_ERROR, msg, httpStatus, []);
  }
  const results: Object | undefined = rec['results'];
  if (results === undefined || results === null || !Array.isArray(results)) {
    return searchResult(SEARCH_KIND_ERROR, SEARCH_ERR_FORMAT, httpStatus, []);
  }
  return searchResult(SEARCH_KIND_OK, '', httpStatus, normalizeSearchHits(results as Object[]));
}

/** 网络层失败（未收到 HTTP 响应）的展示文案。 */
export function searchNetworkError(): string {
  return SEARCH_ERR_FALLBACK;
}

/** 错误展示文案：unauthorized 用登录过期文案；有具体错误用具体文案；否则回退固定文案。 */
export function searchFailureText(kind: string, error: string): string {
  if (kind === SEARCH_KIND_UNAUTHORIZED) {
    return SEARCH_ERR_UNAUTHORIZED;
  }
  const e: string = error.trim();
  return e.length > 0 ? e : SEARCH_ERR_FALLBACK;
}

// ---------- 展示 ----------

/** 标题兜底（与 Web 一致）：命中自带 title → 本地已知会话标题 → sessionId 前 18 字符。 */
export function searchHitTitle(hit: SearchHit, knownTitle: string): string {
  if (hit.title.length > 0) {
    return hit.title;
  }
  const known: string = knownTitle.trim();
  if (known.length > 0) {
    return known;
  }
  return hit.sessionId.length > SEARCH_TITLE_FALLBACK_LEN ?
    hit.sessionId.substring(0, SEARCH_TITLE_FALLBACK_LEN) : hit.sessionId;
}

/** ForEach key：会话 ID + 标题 + 摘要。 */
export function searchHitKey(hit: SearchHit): string {
  return hit.sessionId + '|' + hit.title + '|' + hit.snippet;
}

/**
 * 搜索区状态：
 * - 搜索词为空 → hidden（''）
 * - 有命中 → ok（即使仍在加载，保留已显示结果）
 * - 无命中且加载中 → loading
 * - 无命中、非加载、有错误 → error
 * - 其余（无命中、无错误）→ hidden（空不显示）
 */
export function searchSectionState(query: string, busy: boolean, errorText: string, hitCount: number): string {
  if (query.trim().length === 0) {
    return SEARCH_STATE_HIDDEN;
  }
  if (hitCount > 0) {
    return SEARCH_STATE_OK;
  }
  if (busy) {
    return SEARCH_STATE_LOADING;
  }
  if (errorText.trim().length > 0) {
    return SEARCH_STATE_ERROR;
  }
  return SEARCH_STATE_HIDDEN;
}
