/**
 * M17 纯逻辑（不依赖系统 Kit，可被 tools/m17-logic-tests.mjs 用 Node type stripping 测试）：
 * - 大文本分块预览：GET /hub/files/read-chunk?path=&offset=&limit=131072&profile=
 *   （>500KB 起用；128KB/块；累计上限 1MB；跨块 UTF-8 用字节拼接后一次解码）
 * - 404 / 非 JSON / 旧 Hub 回退整文件 /api/files/read（仅 ≤2MB）
 * - 保存/复制：文件名清洗（非法字符/路径段/保留名/尾点/长度）、复制载荷、提示文案
 */

// ---------- 常量 ----------

export const TEXT_CHUNK_THRESHOLD: number = 500 * 1024;
export const TEXT_CHUNK_SIZE: number = 131072;
export const TEXT_CHUNK_TOTAL_MAX: number = 1024 * 1024;
export const LEGACY_FULL_READ_MAX: number = 2 * 1024 * 1024;

export const CHUNK_KIND_OK: string = 'ok';
export const CHUNK_KIND_LEGACY: string = 'legacy';
export const CHUNK_KIND_UNAUTHORIZED: string = 'unauthorized';
export const CHUNK_KIND_ERROR: string = 'error';

export const COPY_KIND_TEXT: string = 'text';
export const COPY_KIND_IMAGE: string = 'image';

export const SAVE_NAME_MAX: number = 120;

// ---------- 类型 ----------

export interface ChunkParse {
  kind: string;
  offset: number;
  dataB64: string;
  nextOffset: number;
  eof: boolean;
  totalSize: number;
  contentType: string;
  error: string;
}

export interface ChunkState {
  offset: number;
  bytes: number;
  done: boolean;
  truncated: boolean;
  legacy: boolean;
  unauthorized: boolean;
  error: string;
  totalSize: number;
}

interface ChunkWire {
  ok?: boolean;
  offset?: number;
  data_b64?: string;
  next_offset?: number;
  eof?: boolean;
  total_size?: number;
  content_type?: string;
  error?: string;
  detail?: string;
  message?: string;
}

// ---------- 路径与阈值 ----------

/** 文本是否走分块预览（>500KB）。 */
export function shouldUseChunkedText(size: number): boolean {
  return Number.isFinite(size) && size > TEXT_CHUNK_THRESHOLD;
}

/** 分块路径（与 Web FilesScreen 一致：path/offset/limit/profile，profile 非空才带）。 */
export function buildReadChunkPath(path: string, offset: number, limit: number, profile: string): string {
  let p: string = '/hub/files/read-chunk?path=' + encodeURIComponent(path.trim());
  p += '&offset=' + Math.max(0, Math.floor(offset)).toString();
  p += '&limit=' + Math.max(1, Math.floor(limit)).toString();
  const prof: string = profile.trim();
  if (prof.length > 0) {
    p += '&profile=' + encodeURIComponent(prof);
  }
  return p;
}

/** 本次分块请求上限：128KB，且不超过 1MB 总预算的剩余量。 */
export function chunkRequestLimit(bytesSoFar: number): number {
  const remaining: number = TEXT_CHUNK_TOTAL_MAX - (bytesSoFar > 0 ? Math.floor(bytesSoFar) : 0);
  if (remaining <= 0) {
    return 0;
  }
  return remaining < TEXT_CHUNK_SIZE ? remaining : TEXT_CHUNK_SIZE;
}

/** 旧 Hub 回退整文件读取的错误文案（>2MB 才报错，空串表示可回退）。 */
export function legacyFallbackError(size: number): string {
  if (Number.isFinite(size) && size > LEGACY_FULL_READ_MAX) {
    return '文件超过 2MB，当前电脑的 Hub 版本较旧，不支持分块预览';
  }
  return '';
}

// ---------- 响应解析 ----------

function chunkErrorDetail(raw: string): string {
  try {
    const w = JSON.parse(raw) as ChunkWire;
    if (w === undefined || w === null) {
      return '';
    }
    if (typeof w.detail === 'string' && w.detail.trim().length > 0) {
      return w.detail.trim();
    }
    if (typeof w.error === 'string' && w.error.trim().length > 0) {
      return w.error.trim();
    }
    if (typeof w.message === 'string' && w.message.trim().length > 0) {
      return w.message.trim();
    }
    return '';
  } catch (err) {
    return '';
  }
}

function parseChunkFail(kind: string, error: string): ChunkParse {
  return {
    kind: kind,
    offset: 0,
    dataB64: '',
    nextOffset: 0,
    eof: false,
    totalSize: 0,
    contentType: '',
    error: error
  };
}

/**
 * 解析单块响应：
 * - 401 → unauthorized（登录过期）
 * - 404 → legacy（旧 Hub 不支持 read-chunk）
 * - 其它非 2xx → error
 * - 2xx 非 JSON / 非对象 / 缺 data_b64（且非明确 ok:false 报错）→ legacy
 * - 2xx JSON 带 data_b64 字符串 → ok
 */
export function parseReadChunkResponse(httpStatus: number, raw: string): ChunkParse {
  if (httpStatus === 401) {
    return parseChunkFail(CHUNK_KIND_UNAUTHORIZED, '登录已过期，请重新登录');
  }
  if (httpStatus === 404) {
    return parseChunkFail(CHUNK_KIND_LEGACY, '');
  }
  if (httpStatus < 200 || httpStatus >= 300) {
    const detail: string = chunkErrorDetail(raw);
    return parseChunkFail(CHUNK_KIND_ERROR,
      '读取失败（HTTP ' + httpStatus.toString() + (detail.length > 0 ? '：' + detail : '') + '）');
  }
  let w: ChunkWire | null = null;
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return parseChunkFail(CHUNK_KIND_LEGACY, '');
    }
    w = parsed as ChunkWire;
  } catch (err) {
    return parseChunkFail(CHUNK_KIND_LEGACY, '');
  }
  if (w === null) {
    return parseChunkFail(CHUNK_KIND_LEGACY, '');
  }
  if (typeof w.data_b64 !== 'string') {
    if (w.ok === false && (typeof w.error === 'string' || typeof w.detail === 'string')) {
      const detail: string = chunkErrorDetail(raw);
      return parseChunkFail(CHUNK_KIND_ERROR, detail.length > 0 ? detail : '分块读取失败');
    }
    return parseChunkFail(CHUNK_KIND_LEGACY, '');
  }
  return {
    kind: CHUNK_KIND_OK,
    offset: typeof w.offset === 'number' && w.offset >= 0 ? Math.floor(w.offset) : 0,
    dataB64: w.data_b64,
    nextOffset: typeof w.next_offset === 'number' && w.next_offset > 0 ? Math.floor(w.next_offset) : 0,
    eof: w.eof === true,
    totalSize: typeof w.total_size === 'number' && w.total_size > 0 ? Math.floor(w.total_size) : 0,
    contentType: typeof w.content_type === 'string' ? w.content_type : '',
    error: ''
  };
}

// ---------- 分块循环状态机 ----------

export function initialChunkState(): ChunkState {
  return {
    offset: 0,
    bytes: 0,
    done: false,
    truncated: false,
    legacy: false,
    unauthorized: false,
    error: '',
    totalSize: 0
  };
}

/**
 * 消费一次分块响应，返回下一状态（纯函数）。
 * decodedBytes 为本块 base64 解码后的真实字节数（由调用方解码得到）。
 * 结束条件：eof / 累计达 1MB（truncated）/ 错误 / 401 / 回退旧 Hub / 偏移不推进。
 */
export function applyChunkResponse(state: ChunkState, httpStatus: number, raw: string,
  decodedBytes: number): ChunkState {
  const next: ChunkState = {
    offset: state.offset,
    bytes: state.bytes,
    done: state.done,
    truncated: state.truncated,
    legacy: state.legacy,
    unauthorized: state.unauthorized,
    error: state.error,
    totalSize: state.totalSize
  };
  const p: ChunkParse = parseReadChunkResponse(httpStatus, raw);
  if (p.kind === CHUNK_KIND_LEGACY) {
    next.legacy = true;
    next.done = true;
    return next;
  }
  if (p.kind === CHUNK_KIND_UNAUTHORIZED) {
    next.unauthorized = true;
    next.error = p.error;
    next.done = true;
    return next;
  }
  if (p.kind === CHUNK_KIND_ERROR) {
    next.error = p.error;
    next.done = true;
    return next;
  }
  const remaining: number = TEXT_CHUNK_TOTAL_MAX - state.bytes;
  if (remaining <= 0) {
    next.done = true;
    next.truncated = true;
    return next;
  }
  let n: number = Number.isFinite(decodedBytes) && decodedBytes > 0 ? Math.floor(decodedBytes) : 0;
  if (n > remaining) {
    n = remaining;
  }
  next.bytes = state.bytes + n;
  if (p.totalSize > 0) {
    next.totalSize = p.totalSize;
  }
  if (p.eof) {
    next.done = true;
    if (next.totalSize > next.bytes) {
      next.truncated = true;
    }
    return next;
  }
  if (next.bytes >= TEXT_CHUNK_TOTAL_MAX) {
    next.done = true;
    next.truncated = true;
    return next;
  }
  let no: number = p.nextOffset > 0 ? p.nextOffset : state.offset + n;
  if (no <= state.offset) {
    no = state.offset + n;
  }
  if (no <= state.offset) {
    next.error = '分块读取异常（偏移未推进）';
    next.done = true;
    return next;
  }
  next.offset = no;
  return next;
}

/** 拼接多块字节（跨块 UTF-8 先拼字节再整体解码，避免多字节字符被切断）。 */
export function concatChunks(chunks: Uint8Array[]): Uint8Array {
  let total: number = 0;
  for (let i = 0; i < chunks.length; i++) {
    total += chunks[i].length;
  }
  const out: Uint8Array = new Uint8Array(total);
  let at: number = 0;
  for (let i = 0; i < chunks.length; i++) {
    out.set(chunks[i], at);
    at += chunks[i].length;
  }
  return out;
}

/** 截断说明（展示在预览顶部与保存提示中）。 */
export function truncationNote(bytes: number, totalSize: number): string {
  const readKb: number = Math.round(bytes / 1024);
  if (totalSize > 0 && totalSize > bytes) {
    const totalKb: number = Math.round(totalSize / 1024);
    return '已读取 ' + readKb.toString() + 'KB / ' + totalKb.toString() + 'KB（预览部分，已截断）';
  }
  return '已读取 ' + readKb.toString() + 'KB（预览部分，已截断）';
}

// ---------- 保存 / 复制 ----------

const RESERVED_NAMES: string[] = [
  'CON', 'PRN', 'AUX', 'NUL',
  'COM1', 'COM2', 'COM3', 'COM4', 'COM5', 'COM6', 'COM7', 'COM8', 'COM9',
  'LPT1', 'LPT2', 'LPT3', 'LPT4', 'LPT5', 'LPT6', 'LPT7', 'LPT8', 'LPT9'
];

/**
 * 保存文件名清洗：
 * 去掉路径段（/ 与 \），非法字符与不可见控制字符替换为 _，去首尾空白与尾部点，
 * 空/./.. 回落 fallback，Windows 保留名加 _ 前缀，超长（>120）保留扩展名截断。
 */
export function saveFileName(raw: string, fallback: string): string {
  let fb: string = fallback.trim();
  if (fb.length === 0) {
    fb = 'download';
  }
  let s: string = raw.trim();
  let cut: number = -1;
  for (let i = 0; i < s.length; i++) {
    const c: string = s.charAt(i);
    if (c === '/' || c === '\\') {
      cut = i;
    }
  }
  if (cut >= 0) {
    s = s.substring(cut + 1);
  }
  s = s.replace(/[\\/:*?"<>|\u0000-\u001f\u007f\u200e\u200f\u202a-\u202e\u2066-\u2069]/g, '_');
  s = s.trim();
  while (s.length > 0 && (s.endsWith('.') || s.endsWith(' '))) {
    s = s.substring(0, s.length - 1);
  }
  if (s.length === 0 || s === '.' || s === '..') {
    s = fb;
  }
  const dot: number = s.indexOf('.');
  const stem: string = (dot >= 0 ? s.substring(0, dot) : s).toUpperCase();
  if (RESERVED_NAMES.indexOf(stem) >= 0) {
    s = '_' + s;
  }
  if (s.length > SAVE_NAME_MAX) {
    const lastDot: number = s.lastIndexOf('.');
    let ext: string = '';
    if (lastDot > 0 && s.length - lastDot <= 20) {
      ext = s.substring(lastDot);
    }
    s = s.substring(0, SAVE_NAME_MAX - ext.length) + ext;
    while (s.endsWith('.') && s.length > 1) {
      s = s.substring(0, s.length - 1);
    }
  }
  return s.length > 0 ? s : fb;
}

/** 复制内容：文本复制正文，图片复制文件路径，其余为空。 */
export function copyPayload(kind: string, text: string, path: string): string {
  if (kind === COPY_KIND_TEXT) {
    return text;
  }
  if (kind === COPY_KIND_IMAGE) {
    return path;
  }
  return '';
}

export function copySuccessText(kind: string): string {
  if (kind === COPY_KIND_IMAGE) {
    return '已复制文件路径';
  }
  return '已复制文本内容';
}

export function copyFailText(): string {
  return '复制失败，请长按手动复制';
}

export function saveSuccessText(truncated: boolean): string {
  if (truncated) {
    return '已保存（仅预览部分：文件超过 1MB 已截断）';
  }
  return '已保存到所选位置';
}

export function saveFailText(detail: string): string {
  const d: string = detail.trim();
  return d.length > 0 ? '保存失败：' + d : '保存失败，请重试';
}
