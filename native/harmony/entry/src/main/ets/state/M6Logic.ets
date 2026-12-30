/**
 * M6 纯逻辑（不依赖系统 Kit，可被 tools/m6-logic-tests.mjs 直接测试）：
 * - 文件列表/读取解析、预览分类（≤512KB 文本 / ≤2MB 图片 / 二进制 / 超大）
 * - 路径面包屑/上级/数据 URL 解析
 * - 附件上传：文件名清洗、mime 猜测、16MB 上限、>8MB 分块阈值、
 *   上传应答解析、Hub 分块会话解析与路径/请求体
 * - Git 只读：list/diff 解析、路径构造、状态标签、diff 统计与截断、最近会话 cwd
 */
import { OutboxAttachment } from './OutboxStore';

export interface FileEntry {
  name: string;
  path: string;
  isDirectory: boolean;
  size: number;
  mimeType: string;
}

export interface FileListing {
  path: string;
  parent: string;
  entries: FileEntry[];
}

export interface FileReadResult {
  name: string;
  path: string;
  size: number;
  mimeType: string;
  dataUrl: string;
}

export interface Breadcrumb {
  name: string;
  path: string;
}

export interface ParsedDataUrl {
  mime: string;
  base64: boolean;
  body: string;
}

export interface UploadResult {
  path: string;
  stagedUpload: string;
}

export interface HubUploadSession {
  uploadId: string;
  chunkSize: number;
  received: number;
  size: number;
}

export interface AttachmentParam {
  path: string;
  mime: string;
}

/** WS file.attach 请求参数（staged_upload 为对象时按对象传入）。 */
export interface AttachParams {
  session_id: string;
  path: string;
  name: string;
  staged_upload?: Object;
}

/** prompt.submit 文本回退参数（去掉 attachments，附件 ref 行并入 text）。 */
export interface PromptSubmitFallbackParams {
  session_id: string;
  text: string;
  submission_id: string;
  clarify_batch?: boolean;
}

export interface GitFile {
  path: string;
  status: string;
  staged: boolean;
  added: number;
  removed: number;
}

export interface GitListing {
  base: string;
  files: GitFile[];
}

export interface DiffStats {
  added: number;
  removed: number;
}

export interface DiffLimit {
  lines: string[];
  truncated: boolean;
  total: number;
}

interface FileEntryWire {
  name?: string;
  path?: string;
  is_directory?: boolean;
  size?: number;
  mime_type?: string;
}

interface FileListWire {
  path?: string;
  parent?: string | null;
  entries?: FileEntryWire[] | null;
}

interface FileReadWire {
  name?: string;
  path?: string;
  size?: number;
  mime_type?: string;
  data_url?: string;
}

interface GitFileWire {
  path?: string;
  status?: string;
  staged?: boolean;
  added?: number;
  removed?: number;
}

interface GitListWire {
  base?: string;
  files?: GitFileWire[] | null;
}

interface GitDiffWire {
  diff?: string;
}

interface GitOkWire {
  ok?: boolean;
  error?: string;
  message?: string;
  detail?: string;
}

interface UploadWire {
  path?: string;
  staged_upload?: Object;
}

interface HubSessionWire {
  upload_id?: string;
  chunk_size?: number;
  max_chunk?: number;
  received?: number;
  size?: number;
}

interface SessionsWire {
  sessions?: CwdWire[] | null;
}

interface CwdWire {
  cwd?: string;
}

interface HubCreateWire {
  name: string;
  size: number;
  mime: string;
}

interface HubCompleteWire {
  path: string;
  profile: string;
  overwrite: boolean;
}

export const FILE_TEXT_PREVIEW_MAX: number = 512 * 1024;
export const FILE_IMAGE_PREVIEW_MAX: number = 2 * 1024 * 1024;
export const UPLOAD_MAX_BYTES: number = 16 * 1024 * 1024;
export const UPLOAD_CHUNK_THRESHOLD: number = 8 * 1024 * 1024;
export const HUB_CHUNK_FALLBACK: number = 2 * 1024 * 1024;
export const HUB_CHUNK_MIN: number = 64 * 1024;
export const HUB_CHUNK_MAX: number = 8 * 1024 * 1024;
export const DIFF_LINE_LIMIT: number = 4000;

export const PREVIEW_TEXT: string = 'text';
export const PREVIEW_IMAGE: string = 'image';
export const PREVIEW_TOO_LARGE: string = 'too_large';
export const PREVIEW_BINARY: string = 'binary';

function basePart(name: string): string {
  const s: string = name.trim();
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
  return cut >= 0 ? s.substring(cut + 1) : s;
}

export function extensionOf(name: string): string {
  const base: string = basePart(name).toLowerCase();
  const dot: number = base.lastIndexOf('.');
  if (dot <= 0 || dot >= base.length - 1) {
    return '';
  }
  return base.substring(dot + 1);
}

export function attachmentDisplayName(pathOrName: string): string {
  const base: string = basePart(pathOrName);
  return base.length > 0 ? base : pathOrName;
}

function mimeForExt(ext: string): string {
  if (ext === 'png') {
    return 'image/png';
  }
  if (ext === 'jpg' || ext === 'jpeg') {
    return 'image/jpeg';
  }
  if (ext === 'gif') {
    return 'image/gif';
  }
  if (ext === 'webp') {
    return 'image/webp';
  }
  if (ext === 'bmp') {
    return 'image/bmp';
  }
  if (ext === 'svg') {
    return 'image/svg+xml';
  }
  if (ext === 'ico') {
    return 'image/x-icon';
  }
  if (ext === 'heic') {
    return 'image/heic';
  }
  if (ext === 'pdf') {
    return 'application/pdf';
  }
  if (ext === 'doc') {
    return 'application/msword';
  }
  if (ext === 'docx') {
    return 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
  }
  if (ext === 'xls') {
    return 'application/vnd.ms-excel';
  }
  if (ext === 'xlsx') {
    return 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
  }
  if (ext === 'ppt') {
    return 'application/vnd.ms-powerpoint';
  }
  if (ext === 'pptx') {
    return 'application/vnd.openxmlformats-officedocument.presentationml.presentation';
  }
  if (ext === 'zip') {
    return 'application/zip';
  }
  if (ext === 'gz') {
    return 'application/gzip';
  }
  if (ext === 'tar') {
    return 'application/x-tar';
  }
  if (ext === '7z') {
    return 'application/x-7z-compressed';
  }
  if (ext === 'rar') {
    return 'application/vnd.rar';
  }
  if (ext === 'mp3') {
    return 'audio/mpeg';
  }
  if (ext === 'wav') {
    return 'audio/wav';
  }
  if (ext === 'm4a') {
    return 'audio/mp4';
  }
  if (ext === 'ogg') {
    return 'audio/ogg';
  }
  if (ext === 'mp4') {
    return 'video/mp4';
  }
  if (ext === 'mov') {
    return 'video/quicktime';
  }
  if (ext === 'webm') {
    return 'video/webm';
  }
  if (ext === 'txt' || ext === 'log') {
    return 'text/plain';
  }
  if (ext === 'md' || ext === 'markdown') {
    return 'text/markdown';
  }
  if (ext === 'csv') {
    return 'text/csv';
  }
  if (ext === 'tsv') {
    return 'text/tab-separated-values';
  }
  if (ext === 'json') {
    return 'application/json';
  }
  if (ext === 'jsonl') {
    return 'application/x-ndjson';
  }
  if (ext === 'xml') {
    return 'application/xml';
  }
  if (ext === 'html' || ext === 'htm') {
    return 'text/html';
  }
  if (ext === 'css') {
    return 'text/css';
  }
  if (ext === 'js' || ext === 'mjs' || ext === 'cjs') {
    return 'application/javascript';
  }
  if (ext === 'yml' || ext === 'yaml') {
    return 'text/yaml';
  }
  if (ext === 'ts' || ext === 'tsx' || ext === 'jsx' || ext === 'py' || ext === 'rb' || ext === 'go' ||
    ext === 'rs' || ext === 'java' || ext === 'kt' || ext === 'swift' || ext === 'c' || ext === 'h' ||
    ext === 'cc' || ext === 'cpp' || ext === 'hpp' || ext === 'cs' || ext === 'php' || ext === 'sh' ||
    ext === 'bash' || ext === 'zsh' || ext === 'ps1' || ext === 'bat' || ext === 'cmd' || ext === 'sql' ||
    ext === 'toml' || ext === 'ini' || ext === 'cfg' || ext === 'conf' || ext === 'env' || ext === 'vue' ||
    ext === 'svelte' || ext === 'lua' || ext === 'r' || ext === 'pl' || ext === 'dockerfile') {
    return 'text/plain';
  }
  return '';
}

export function guessMime(name: string): string {
  const ext: string = extensionOf(name);
  if (ext.length === 0) {
    return 'application/octet-stream';
  }
  const mime: string = mimeForExt(ext);
  return mime.length > 0 ? mime : 'application/octet-stream';
}

const TEXT_EXT_RE: RegExp =
  /\.(txt|md|markdown|json|jsonl|js|mjs|cjs|ts|tsx|jsx|css|scss|less|html?|xml|svg|py|rb|go|rs|java|kt|swift|c|h|cc|cpp|hpp|cs|php|sh|bash|zsh|ps1|bat|cmd|sql|yml|yaml|toml|ini|cfg|conf|env|log|csv|tsv|vue|svelte|lua|r|pl|dockerfile|gitignore|editorconfig)$/i;

export function isTextLike(name: string, mime: string): boolean {
  const m: string = mime.trim().toLowerCase();
  if (m.startsWith('text/')) {
    return true;
  }
  if (m === 'application/json' || m === 'application/xml' || m === 'application/javascript' ||
    m === 'application/x-ndjson' || m === 'application/x-sh' || m === 'application/x-yaml') {
    return true;
  }
  return TEXT_EXT_RE.test(name.trim());
}

/** 文件预览分类：text（≤512KB）/ image（≤2MB）/ too_large / binary。 */
export function classifyPreview(name: string, mime: string, size: number): string {
  const s: number = size > 0 ? size : 0;
  const m: string = mime.trim().length > 0 ? mime.trim().toLowerCase() : guessMime(name).toLowerCase();
  if (m.startsWith('image/')) {
    return s <= FILE_IMAGE_PREVIEW_MAX ? PREVIEW_IMAGE : PREVIEW_TOO_LARGE;
  }
  if (isTextLike(name, m)) {
    return s <= FILE_TEXT_PREVIEW_MAX ? PREVIEW_TEXT : PREVIEW_TOO_LARGE;
  }
  return PREVIEW_BINARY;
}

export function formatFileSize(bytes: number): string {
  const n: number = bytes > 0 ? Math.floor(bytes) : 0;
  if (n < 1024) {
    return n.toString() + ' B';
  }
  if (n < 1024 * 1024) {
    const kb: number = n / 1024;
    return (n < 10240 ? kb.toFixed(1) : kb.toFixed(0)) + ' KB';
  }
  if (n < 1024 * 1024 * 1024) {
    return (n / 1024 / 1024).toFixed(1) + ' MB';
  }
  return (n / 1024 / 1024 / 1024).toFixed(2) + ' GB';
}

export function sortFileEntries(entries: FileEntry[]): void {
  entries.sort((a: FileEntry, b: FileEntry): number => {
    if (a.isDirectory !== b.isDirectory) {
      return a.isDirectory ? -1 : 1;
    }
    const an: string = a.name.toLowerCase();
    const bn: string = b.name.toLowerCase();
    if (an < bn) {
      return -1;
    }
    if (an > bn) {
      return 1;
    }
    if (a.name < b.name) {
      return -1;
    }
    if (a.name > b.name) {
      return 1;
    }
    return 0;
  });
}

export function parseFileListing(raw: string): FileListing {
  const empty: FileListing = { path: '', parent: '', entries: [] };
  try {
    const w: FileListWire = JSON.parse(raw) as FileListWire;
    if (w === undefined || w === null) {
      return empty;
    }
    const entries: FileEntry[] = [];
    if (w.entries !== undefined && w.entries !== null && Array.isArray(w.entries)) {
      for (let i = 0; i < w.entries.length; i++) {
        const e: FileEntryWire = w.entries[i];
        if (e === undefined || e === null) {
          continue;
        }
        let name: string = typeof e.name === 'string' ? e.name : '';
        let path: string = typeof e.path === 'string' ? e.path : '';
        if (name.length === 0 && path.length === 0) {
          continue;
        }
        if (path.length === 0) {
          path = name;
        }
        if (name.length === 0) {
          name = attachmentDisplayName(path);
        }
        const size: number = typeof e.size === 'number' && e.size > 0 ? Math.floor(e.size) : 0;
        const mimeType: string = typeof e.mime_type === 'string' ? e.mime_type : '';
        entries.push({
          name: name,
          path: path,
          isDirectory: e.is_directory === true,
          size: size,
          mimeType: mimeType
        });
      }
    }
    sortFileEntries(entries);
    return {
      path: typeof w.path === 'string' ? w.path : '',
      parent: typeof w.parent === 'string' ? w.parent : '',
      entries: entries
    };
  } catch (err) {
    return empty;
  }
}

export function buildFilesListPath(path: string): string {
  const p: string = path.trim();
  if (p.length === 0) {
    return '/api/files';
  }
  return '/api/files?path=' + encodeURIComponent(p);
}

export function buildFileReadPath(path: string): string {
  return '/api/files/read?path=' + encodeURIComponent(path.trim());
}

export function parseFileRead(raw: string): FileReadResult | null {
  try {
    const w: FileReadWire = JSON.parse(raw) as FileReadWire;
    if (w === undefined || w === null) {
      return null;
    }
    const dataUrl: string = typeof w.data_url === 'string' ? w.data_url : '';
    if (dataUrl.length === 0) {
      return null;
    }
    return {
      name: typeof w.name === 'string' ? w.name : '',
      path: typeof w.path === 'string' ? w.path : '',
      size: typeof w.size === 'number' && w.size > 0 ? Math.floor(w.size) : 0,
      mimeType: typeof w.mime_type === 'string' ? w.mime_type : '',
      dataUrl: dataUrl
    };
  } catch (err) {
    return null;
  }
}

export function parseDataUrl(dataUrl: string): ParsedDataUrl {
  const s: string = dataUrl.trim();
  if (!s.startsWith('data:')) {
    return { mime: '', base64: false, body: '' };
  }
  const comma: number = s.indexOf(',');
  if (comma <= 5) {
    return { mime: '', base64: false, body: '' };
  }
  const head: string = s.substring(5, comma);
  const body: string = s.substring(comma + 1);
  const semi: number = head.indexOf(';');
  let mime: string = head;
  let base64: boolean = false;
  if (semi >= 0) {
    mime = head.substring(0, semi);
    base64 = head.substring(semi).toLowerCase().indexOf(';base64') >= 0;
  }
  return { mime: mime.trim().toLowerCase(), base64: base64, body: body };
}

/** 路径面包屑：保留原分隔符（/ 或 \），每段带累计路径。 */
export function pathBreadcrumbs(path: string): Breadcrumb[] {
  const p: string = path.trim();
  const out: Breadcrumb[] = [];
  if (p.length === 0) {
    return out;
  }
  const hasBack: boolean = p.indexOf('\\') >= 0;
  const hasSlash: boolean = p.indexOf('/') >= 0;
  const sep: string = hasBack && !hasSlash ? '\\' : '/';
  if (sep === '/') {
    const parts: string[] = p.split('/');
    let acc: string = '';
    for (let i = 0; i < parts.length; i++) {
      const part: string = parts[i];
      if (part.length === 0) {
        continue;
      }
      if (acc.length === 0) {
        acc = p.startsWith('/') ? '/' + part : part;
      } else {
        acc = acc + '/' + part;
      }
      out.push({ name: part, path: acc });
    }
    if (p.startsWith('/') && out.length > 0) {
      out.unshift({ name: '/', path: '/' });
    }
    return out;
  }
  const parts: string[] = p.split('\\');
  let acc: string = '';
  for (let i = 0; i < parts.length; i++) {
    const part: string = parts[i];
    if (part.length === 0) {
      continue;
    }
    if (i === 0 && part.endsWith(':')) {
      acc = part + '\\';
      out.push({ name: part, path: acc });
    } else if (acc.length === 0) {
      acc = part;
      out.push({ name: part, path: acc });
    } else {
      acc = acc.endsWith('\\') ? acc + part : acc + '\\' + part;
      out.push({ name: part, path: acc });
    }
  }
  return out;
}

const DRIVE_RE: RegExp = /^[A-Za-z]:$/;

export function parentPath(path: string): string {
  let s: string = path.trim();
  if (s.length === 0) {
    return '';
  }
  while (s.length > 1 && (s.endsWith('/') || s.endsWith('\\'))) {
    s = s.substring(0, s.length - 1);
  }
  const slash: number = s.lastIndexOf('/');
  const back: number = s.lastIndexOf('\\');
  const idx: number = slash > back ? slash : back;
  if (idx < 0) {
    return '';
  }
  if (idx === 0) {
    return '/';
  }
  const parent: string = s.substring(0, idx);
  if (DRIVE_RE.test(parent)) {
    return parent + (s.indexOf('\\') >= 0 && s.indexOf('/') < 0 ? '\\' : '/');
  }
  return parent;
}

// ---------- 附件上传 ----------

export function uploadFileName(raw: string): string {
  let s: string = raw.replace(/[\\/:*?"<>|\u0000-\u001f\u007f\u200e\u200f\u202a-\u202e\u2066-\u2069]/g, '_').trim();
  if (s.length === 0 || s === '.' || s === '..') {
    s = 'attachment';
  }
  while (s.endsWith('.')) {
    s = s.substring(0, s.length - 1);
  }
  if (s.length === 0) {
    s = 'attachment';
  }
  if (s.length > 160) {
    const dot: number = s.lastIndexOf('.');
    let ext: string = '';
    if (dot > 0 && s.length - dot <= 20) {
      ext = s.substring(dot);
    }
    s = s.substring(0, 160 - ext.length) + ext;
  }
  return s.length > 0 ? s : 'attachment';
}

export function uploadFileNameFromUri(uri: string): string {
  let s: string = uri.trim();
  const q: number = s.indexOf('?');
  if (q >= 0) {
    s = s.substring(0, q);
  }
  const h: number = s.indexOf('#');
  if (h >= 0) {
    s = s.substring(0, h);
  }
  const base: string = basePart(s);
  let decoded: string = base;
  try {
    decoded = decodeURIComponent(base);
  } catch (err) {
    decoded = base;
  }
  return uploadFileName(decoded);
}

export function validateUploadSize(size: number): string {
  if (!Number.isFinite(size) || size < 0) {
    return '无法读取文件大小';
  }
  if (size > UPLOAD_MAX_BYTES) {
    return '文件超过 16MB 上限（' + formatFileSize(size) + '），暂不支持上传';
  }
  return '';
}

export function shouldUseChunked(size: number): boolean {
  return size > UPLOAD_CHUNK_THRESHOLD;
}

export function parseUploadResponse(raw: string): UploadResult | null {
  try {
    const w: UploadWire = JSON.parse(raw) as UploadWire;
    if (w === undefined || w === null) {
      return null;
    }
    const path: string = typeof w.path === 'string' ? w.path : '';
    if (path.length === 0) {
      return null;
    }
    let staged: string = '';
    const sv: Object | undefined = w.staged_upload;
    if (sv !== undefined && sv !== null) {
      if (typeof sv === 'string') {
        staged = sv.trim();
      } else if (typeof sv === 'number' || typeof sv === 'boolean') {
        staged = sv.toString();
      } else {
        try {
          staged = JSON.stringify(sv);
        } catch (err) {
          staged = '';
        }
      }
    }
    return {
      path: path,
      stagedUpload: staged
    };
  } catch (err) {
    return null;
  }
}

/** 构造 WS file.attach 参数；staged_upload 是对象 JSON 时还原为对象（对齐安卓）。 */
export function buildAttachParams(sessionId: string, path: string, name: string,
  stagedUpload: string = ''): AttachParams {
  const params: AttachParams = {
    session_id: sessionId,
    path: path,
    name: name
  };
  const raw: string = stagedUpload.trim();
  if (raw.length > 0) {
    try {
      const parsed: Object = JSON.parse(raw) as Object;
      if (parsed !== undefined && parsed !== null && typeof parsed === 'object' && !Array.isArray(parsed)) {
        params.staged_upload = parsed;
      }
    } catch (err) {
      // 非 JSON 字符串：不传 staged_upload
    }
  }
  return params;
}

/** 附件引用行：file.attach 的 ref_text 优先，缺失用 path；去空后按换行拼接。 */
export function attachmentRefLines(attachments: OutboxAttachment[]): string[] {
  const refs: string[] = [];
  for (let i = 0; i < attachments.length; i++) {
    const a: OutboxAttachment = attachments[i];
    if (a === undefined || a === null) {
      continue;
    }
    const ref: string = a.ref !== undefined ? a.ref.trim() : '';
    const path: string = a.path !== undefined ? a.path.trim() : '';
    const line: string = ref.length > 0 ? ref : path;
    if (line.length > 0) {
      refs.push(line);
    }
  }
  return refs;
}

/** 回退文本：ref 行 + 空行 + 原文（与安卓 AttachmentSubmit.fallbackParams 一致）。 */
export function buildRefFallbackText(text: string, attachments: OutboxAttachment[]): string {
  const refs: string[] = attachmentRefLines(attachments);
  if (refs.length === 0) {
    return text;
  }
  return refs.join('\n') + '\n\n' + text;
}

const UNSUPPORTED_ATTACHMENTS_RE: RegExp =
  /invalid[_ ]?params|unexpected|unknown|unsupported|not[_ ]?support|attachment/i;

/** 服务端拒绝 attachments 的错误消息判定（对齐安卓 AttachmentSubmit.isUnsupportedMessage）。 */
export function isUnsupportedAttachmentsMessage(message: string): boolean {
  return UNSUPPORTED_ATTACHMENTS_RE.test(message);
}

/** 是否应走一次文本回退：有附件，且服务端明确返回 -32602 或“attachments 不支持”类错误。 */
export function shouldFallbackAttachments(code: number, message: string, attachmentCount: number): boolean {
  if (attachmentCount <= 0) {
    return false;
  }
  if (code === -32602) {
    return true;
  }
  return isUnsupportedAttachmentsMessage(message);
}

/** 构造回退 prompt.submit 参数：无 attachments，text = ref 行 + 原文。 */
export function planSubmitFallback(sessionId: string, submissionId: string, text: string,
  attachments: OutboxAttachment[], clarifyBatch: boolean = false): PromptSubmitFallbackParams {
  const out: PromptSubmitFallbackParams = {
    session_id: sessionId,
    text: buildRefFallbackText(text, attachments),
    submission_id: submissionId
  };
  if (clarifyBatch) {
    out.clarify_batch = true;
  }
  return out;
}

export function buildHubUploadBody(name: string, size: number, mime: string): string {
  const body: HubCreateWire = {
    name: uploadFileName(name),
    size: size > 0 ? Math.floor(size) : 0,
    mime: mime.trim().length > 0 ? mime.trim() : 'application/octet-stream'
  };
  return JSON.stringify(body);
}

export function parseHubUploadSession(raw: string): HubUploadSession | null {
  try {
    const w: HubSessionWire = JSON.parse(raw) as HubSessionWire;
    if (w === undefined || w === null) {
      return null;
    }
    const id: string = typeof w.upload_id === 'string' ? w.upload_id : '';
    if (id.length === 0) {
      return null;
    }
    const received: number = typeof w.received === 'number' && w.received > 0 ? Math.floor(w.received) : 0;
    return {
      uploadId: id,
      chunkSize: typeof w.chunk_size === 'number' ? Math.floor(w.chunk_size) : 0,
      received: received,
      size: typeof w.size === 'number' && w.size > 0 ? Math.floor(w.size) : 0
    };
  } catch (err) {
    return null;
  }
}

export function chunkSizeFor(session: HubUploadSession): number {
  const cs: number = session.chunkSize;
  if (cs >= HUB_CHUNK_MIN) {
    return cs > HUB_CHUNK_MAX ? HUB_CHUNK_MAX : cs;
  }
  return HUB_CHUNK_FALLBACK;
}

export function buildHubUploadPath(uploadId: string): string {
  return '/hub/uploads/' + encodeURIComponent(uploadId);
}

export function buildHubChunkPath(uploadId: string, offset: number): string {
  const off: number = offset > 0 ? Math.floor(offset) : 0;
  return '/hub/uploads/' + encodeURIComponent(uploadId) + '/chunk?offset=' + off.toString();
}

export function buildHubCompleteBody(path: string, profile: string): string {
  const p: string = profile.trim();
  const body: HubCompleteWire = {
    path: path,
    profile: p.length > 0 ? p : 'default',
    overwrite: true
  };
  return JSON.stringify(body);
}

export function buildStagedUploadPath(root: string, name: string, nowMs: number): string {
  let base: string = root.trim();
  while (base.length > 0 && (base.endsWith('/') || base.endsWith('\\'))) {
    base = base.substring(0, base.length - 1);
  }
  const ts: number = nowMs > 0 ? Math.floor(nowMs) : 0;
  const safe: string = uploadFileName(name);
  return base + '/hermes-uploads/' + ts.toString() + '-' + safe;
}

export function attachmentParamsFromChips(chips: OutboxAttachment[]): AttachmentParam[] {
  const out: AttachmentParam[] = [];
  for (let i = 0; i < chips.length; i++) {
    const chip: OutboxAttachment = chips[i];
    if (chip === undefined || chip === null) {
      continue;
    }
    const path: string = chip.path.trim();
    if (path.length === 0) {
      continue;
    }
    const fallbackName: string = chip.name.length > 0 ? chip.name : attachmentDisplayName(path);
    const mime: string = chip.mime.trim().length > 0 ? chip.mime.trim() : guessMime(fallbackName);
    out.push({ path: path, mime: mime });
  }
  return out;
}

export function attachmentSummary(chips: OutboxAttachment[]): string {
  const names: string[] = [];
  for (let i = 0; i < chips.length; i++) {
    const c: OutboxAttachment = chips[i];
    if (c === undefined || c === null) {
      continue;
    }
    const name: string = c.name.length > 0 ? c.name : attachmentDisplayName(c.path);
    if (name.length > 0) {
      names.push(name);
    }
  }
  return names.join('、');
}

// ---------- Git 只读 ----------

export function buildGitListPath(path: string): string {
  return '/api/git/review/list?path=' + encodeURIComponent(path.trim());
}

export function buildGitDiffPath(path: string, file: string, staged: boolean,
  scope: string = 'uncommitted'): string {
  let url: string = '/api/git/review/diff?path=' + encodeURIComponent(path.trim()) +
    '&file=' + encodeURIComponent(file) +
    '&scope=' + encodeURIComponent(scope);
  if (staged) {
    url += '&staged=1';
  }
  return url;
}

/**
 * Git 应答 ok:false 判定（P2-6，纯逻辑）：返回错误文案，空串表示未发现 ok:false。
 * 兼容 {ok:false, error|message|detail}。
 */
export function gitBodyError(raw: string): string {
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return '';
    }
    const w: GitOkWire = parsed as GitOkWire;
    if (w.ok !== false) {
      return '';
    }
    if (typeof w.error === 'string' && w.error.length > 0) {
      return w.error;
    }
    if (typeof w.message === 'string' && w.message.length > 0) {
      return w.message;
    }
    if (typeof w.detail === 'string' && w.detail.length > 0) {
      return w.detail;
    }
    return '服务端返回 ok:false';
  } catch (err) {
    return '';
  }
}

export function parseGitList(raw: string): GitListing {
  const empty: GitListing = { base: '', files: [] };
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null) {
      return empty;
    }
    let base: string = '';
    let wires: GitFileWire[] = [];
    if (Array.isArray(parsed)) {
      wires = parsed as GitFileWire[];
    } else {
      const w: GitListWire = parsed as GitListWire;
      base = typeof w.base === 'string' ? w.base : '';
      if (w.files !== undefined && w.files !== null && Array.isArray(w.files)) {
        wires = w.files;
      }
    }
    const files: GitFile[] = [];
    for (let i = 0; i < wires.length; i++) {
      const f: GitFileWire = wires[i];
      if (f === undefined || f === null) {
        continue;
      }
      const path: string = typeof f.path === 'string' ? f.path : '';
      if (path.length === 0) {
        continue;
      }
      files.push({
        path: path,
        status: typeof f.status === 'string' && f.status.length > 0 ? f.status : 'M',
        staged: f.staged === true,
        added: typeof f.added === 'number' && f.added > 0 ? Math.floor(f.added) : 0,
        removed: typeof f.removed === 'number' && f.removed > 0 ? Math.floor(f.removed) : 0
      });
    }
    return { base: base, files: files };
  } catch (err) {
    return empty;
  }
}

export function gitStatusLabel(status: string): string {
  const s: string = status.trim();
  if (s === 'M') {
    return '改';
  }
  if (s === 'A') {
    return '增';
  }
  if (s === 'D') {
    return '删';
  }
  if (s === 'R') {
    return '改';
  }
  if (s === '?' || s === 'U') {
    return '新';
  }
  if (s === 'C') {
    return '复';
  }
  return s.length > 0 ? s : '改';
}

export function parseGitDiff(raw: string): string | null {
  try {
    const w: GitDiffWire = JSON.parse(raw) as GitDiffWire;
    if (w === undefined || w === null) {
      return '';
    }
    return typeof w.diff === 'string' ? w.diff : '';
  } catch (err) {
    return null;
  }
}

export function gitDiffStats(text: string): DiffStats {
  let added: number = 0;
  let removed: number = 0;
  const lines: string[] = text.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const ln: string = lines[i];
    if (ln.startsWith('+++') || ln.startsWith('---')) {
      continue;
    }
    if (ln.startsWith('+')) {
      added++;
    } else if (ln.startsWith('-')) {
      removed++;
    }
  }
  return { added: added, removed: removed };
}

export function limitDiffLines(text: string, max: number = DIFF_LINE_LIMIT): DiffLimit {
  const all: string[] = text.split(/\r?\n/);
  const limit: number = max > 0 ? max : DIFF_LINE_LIMIT;
  if (all.length <= limit) {
    return { lines: all, truncated: false, total: all.length };
  }
  return { lines: all.slice(0, limit), truncated: true, total: all.length };
}

export function parseRecentCwds(raw: string, max: number = 4): string[] {
  const out: string[] = [];
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return out;
    }
    const w: SessionsWire = parsed as SessionsWire;
    if (w.sessions === undefined || w.sessions === null || !Array.isArray(w.sessions)) {
      return out;
    }
    const limit: number = max > 0 ? max : 4;
    for (let i = 0; i < w.sessions.length; i++) {
      const s: CwdWire = w.sessions[i];
      if (s === undefined || s === null) {
        continue;
      }
      const cwd: string = typeof s.cwd === 'string' ? s.cwd.trim() : '';
      if (cwd.length === 0) {
        continue;
      }
      let seen: boolean = false;
      for (let j = 0; j < out.length; j++) {
        if (out[j] === cwd) {
          seen = true;
          break;
        }
      }
      if (!seen) {
        out.push(cwd);
      }
      if (out.length >= limit) {
        break;
      }
    }
    return out;
  } catch (err) {
    return out;
  }
}
