/**
 * M10 纯逻辑（不依赖系统 Kit，可被 tools/m10-logic-tests.mjs 直接测试）：
 * - 录音状态/计时：60s 上限、最短时长、mm:ss、状态文案、进度
 * - 音频 data URL：拼接/解析/校验（base64、mime、字节数、大小上限）
 * - 语音接口：请求体构造、/api/audio/transcribe 与 /api/audio/speak 应答解析与中文错误映射
 * - 朗读文本清洗：去围栏代码块（含未闭合）、去 Markdown 修饰、截断 ≤4000 字（不切坏 emoji）
 * - 转写结果回填输入框（追加、标点/空白衔接）
 * - 临时音频文件名/扩展名
 */

// ---------- 常量 ----------

export const RECORD_MAX_MS: number = 60000;
export const RECORD_MIN_MS: number = 1000;
export const RECORD_MAX_BYTES: number = 5 * 1024 * 1024;
export const RECORD_MIME: string = 'audio/mp4';
export const RECORD_EXT: string = 'm4a';
/** 转写请求 data URL 字符上限（约 6MB 原始音频）。 */
export const TRANSCRIBE_DATA_URL_MAX: number = 8 * 1024 * 1024;
/** TTS 应答 data URL 字符上限（约 6MB 音频）。 */
export const TTS_DATA_URL_MAX: number = 8 * 1024 * 1024;
export const TTS_MAX_CHARS: number = 4000;

export const REC_IDLE: string = 'idle';
export const REC_PHASE_IDLE: string = 'idle';
export const REC_PHASE_REQUESTING: string = 'requesting';
export const REC_PHASE_RECORDING: string = 'recording';
export const REC_PHASE_STOPPING: string = 'stopping';
export const REC_PHASE_TRANSCRIBING: string = 'transcribing';

export const MIC_PERMISSION_DENIED: string = '未获得麦克风权限，请在系统设置中允许本应用使用麦克风后重试';
export const MIC_PERMISSION_ERROR: string = '申请麦克风权限失败，请重试';
export const RECORD_START_FAILED: string = '开始录音失败，请检查麦克风是否被占用';
export const RECORD_STOP_FAILED: string = '结束录音失败，请重试';
export const RECORD_EMPTY_ERROR: string = '没有录到声音，请重试';
export const RECORD_TOO_SHORT: string = '录音时间太短，请至少说 1 秒';
export const TRANSCRIBE_EMPTY_ERROR: string = '没有识别到语音内容，请重试';
export const TTS_EMPTY_ERROR: string = '没有可朗读的正文';
export const TTS_NO_AUDIO_ERROR: string = '语音服务未返回音频数据';
export const TTS_PLAY_ERROR: string = '播放失败，请检查音频输出设备';
export const VOICE_CONFIG_ERROR: string = '无法获取应用上下文';
export const VOICE_NO_HOST_ERROR: string = '当前电脑不存在或已被删除';
export const VOICE_NOT_LOGGED_IN: string = '尚未登录，请先登录';

// ---------- 录音状态 / 计时 ----------

export function clampElapsed(elapsedMs: number, maxMs: number): number {
  if (!Number.isFinite(elapsedMs) || elapsedMs <= 0) {
    return 0;
  }
  if (!Number.isFinite(maxMs) || maxMs <= 0) {
    return 0;
  }
  if (elapsedMs >= maxMs) {
    return Math.floor(maxMs);
  }
  return Math.floor(elapsedMs);
}

export function formatClock(ms: number): string {
  const total: number = Math.floor(clampElapsed(ms, 359999000) / 1000);
  const minutes: number = Math.floor(total / 60);
  const seconds: number = total % 60;
  const mm: string = minutes < 10 ? '0' + minutes.toString() : minutes.toString();
  const ss: string = seconds < 10 ? '0' + seconds.toString() : seconds.toString();
  return mm + ':' + ss;
}

export function shouldAutoStop(elapsedMs: number, maxMs: number = RECORD_MAX_MS): boolean {
  return elapsedMs >= maxMs;
}

export function recordProgress(elapsedMs: number, maxMs: number = RECORD_MAX_MS): number {
  if (!Number.isFinite(maxMs) || maxMs <= 0) {
    return 0;
  }
  const ratio: number = clampElapsed(elapsedMs, maxMs) / maxMs;
  return ratio < 0 ? 0 : (ratio > 1 ? 1 : ratio);
}

export function recordingStatusLabel(phase: string, elapsedMs: number): string {
  if (phase === REC_PHASE_REQUESTING) {
    return '正在申请麦克风权限…';
  }
  if (phase === REC_PHASE_RECORDING) {
    const elapsed: number = clampElapsed(elapsedMs, RECORD_MAX_MS);
    return '录音中 ' + formatClock(elapsed) + ' / ' + formatClock(RECORD_MAX_MS);
  }
  if (phase === REC_PHASE_STOPPING) {
    return '正在结束录音…';
  }
  if (phase === REC_PHASE_TRANSCRIBING) {
    return '正在转写…';
  }
  return '';
}

export function micButtonLabel(phase: string): string {
  if (phase === REC_PHASE_RECORDING) {
    return '停止';
  }
  if (phase === REC_PHASE_REQUESTING) {
    return '…';
  }
  if (phase === REC_PHASE_STOPPING || phase === REC_PHASE_TRANSCRIBING) {
    return '转写中';
  }
  return '🎤';
}

export function micButtonEnabled(phase: string): boolean {
  return phase === REC_PHASE_IDLE || phase === REC_PHASE_RECORDING;
}

export function recordTooShortError(elapsedMs: number): string {
  return elapsedMs < RECORD_MIN_MS ? RECORD_TOO_SHORT : '';
}

// ---------- data URL / base64 ----------

export function normalizeMime(mime: string, fallback: string): string {
  const base: string = mime.trim().toLowerCase().split(';')[0].trim();
  return base.length > 0 ? base : fallback;
}

export function base64ByteLength(b64: string): number {
  let len: number = 0;
  for (let i = 0; i < b64.length; i++) {
    const c: string = b64.charAt(i);
    if (c !== ' ' && c !== '\n' && c !== '\r' && c !== '\t') {
      len++;
    }
  }
  if (len === 0) {
    return 0;
  }
  let padding: number = 0;
  if (b64.endsWith('==')) {
    padding = 2;
  } else if (b64.endsWith('=')) {
    padding = 1;
  }
  return Math.floor((len * 3) / 4) - padding;
}

export function stripBase64Whitespace(base64: string): string {
  return base64.replace(/\s+/g, '');
}

export function buildDataUrl(base64: string, mime: string): string {
  return 'data:' + normalizeMime(mime, 'application/octet-stream') + ';base64,' +
    stripBase64Whitespace(base64);
}

export interface ParsedAudioDataUrl {
  ok: boolean;
  mime: string;
  base64: string;
  byteLength: number;
  error: string;
}

function bytesLabel(bytes: number): string {
  if (bytes >= 1024 * 1024) {
    return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
  }
  if (bytes >= 1024) {
    return Math.round(bytes / 1024).toString() + ' KB';
  }
  return bytes.toString() + ' B';
}

export function parseAudioDataUrl(dataUrl: string, maxChars: number = TTS_DATA_URL_MAX): ParsedAudioDataUrl {
  const bad: ParsedAudioDataUrl = { ok: false, mime: '', base64: '', byteLength: 0, error: '' };
  if (typeof dataUrl !== 'string' || dataUrl.length === 0) {
    bad.error = '音频数据为空';
    return bad;
  }
  if (dataUrl.length > maxChars) {
    bad.error = '音频数据过大（超过 ' + bytesLabel(maxChars * 3 / 4) + ' 上限）';
    return bad;
  }
  if (!dataUrl.startsWith('data:')) {
    bad.error = '音频数据格式错误（不是 data URL）';
    return bad;
  }
  const comma: number = dataUrl.indexOf(',');
  if (comma < 0) {
    bad.error = '音频数据格式错误（缺少数据段）';
    return bad;
  }
  const header: string = dataUrl.substring(5, comma);
  const headerLower: string = header.toLowerCase();
  if (!headerLower.endsWith(';base64')) {
    bad.error = '音频数据格式错误（缺少 base64 标记）';
    return bad;
  }
  const mime: string = normalizeMime(header.substring(0, header.length - 7), 'application/octet-stream');
  const b64: string = stripBase64Whitespace(dataUrl.substring(comma + 1));
  if (b64.length === 0) {
    bad.error = '音频数据为空';
    return bad;
  }
  if (b64.length % 4 !== 0) {
    bad.error = '音频数据不是有效的 base64';
    return bad;
  }
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(b64)) {
    bad.error = '音频数据不是有效的 base64';
    return bad;
  }
  const out: ParsedAudioDataUrl = {
    ok: true,
    mime: mime,
    base64: b64,
    byteLength: base64ByteLength(b64),
    error: ''
  };
  return out;
}

export function validateAudioBytes(size: number, maxBytes: number = RECORD_MAX_BYTES): string {
  if (!Number.isFinite(size) || size <= 0) {
    return RECORD_EMPTY_ERROR;
  }
  if (size > maxBytes) {
    return '录音文件过大（' + bytesLabel(size) + '，上限 ' + bytesLabel(maxBytes) + '）';
  }
  return '';
}

export function audioFileExtension(mime: string): string {
  const m: string = normalizeMime(mime, '');
  if (m === 'audio/mpeg' || m === 'audio/mp3') {
    return 'mp3';
  }
  if (m === 'audio/wav' || m === 'audio/x-wav' || m === 'audio/wave') {
    return 'wav';
  }
  if (m === 'audio/mp4' || m === 'audio/m4a' || m === 'audio/x-m4a') {
    return 'm4a';
  }
  if (m === 'audio/ogg') {
    return 'ogg';
  }
  if (m === 'audio/aac') {
    return 'aac';
  }
  if (m === 'audio/webm') {
    return 'webm';
  }
  if (m === 'audio/flac') {
    return 'flac';
  }
  return 'bin';
}

export function audioCacheName(prefix: string, nowMs: number, mime: string): string {
  const stamp: number = Number.isFinite(nowMs) && nowMs > 0 ? Math.floor(nowMs) : 0;
  return 'm10_' + prefix + '_' + stamp.toString() + '.' + audioFileExtension(mime);
}

// ---------- 请求体 ----------

export function buildTranscribeBody(dataUrl: string, mime: string): string {
  return JSON.stringify({ data_url: dataUrl, mime_type: normalizeMime(mime, RECORD_MIME) });
}

export function buildSpeakBody(text: string): string {
  return JSON.stringify({ text: truncateChars(cleanTtsText(text), TTS_MAX_CHARS) });
}

// ---------- 朗读文本清洗 ----------

export function truncateChars(text: string, maxChars: number): string {
  if (maxChars <= 0) {
    return '';
  }
  if (text.length <= maxChars) {
    return text;
  }
  let end: number = maxChars;
  const code: number = text.charCodeAt(end - 1);
  if (code >= 0xD800 && code <= 0xDBFF) {
    end -= 1;
  }
  return text.substring(0, end);
}

/** 供 TTS 朗读的正文：去围栏代码块 / Markdown 修饰，压缩空白，去掉首尾空白。 */
export function cleanTtsText(raw: string): string {
  if (raw === undefined || raw === null || raw.length === 0) {
    return '';
  }
  let s: string = raw.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  // 围栏代码块（闭合）
  s = s.replace(/```[^\n]*\n?[\s\S]*?```/g, '\n');
  s = s.replace(/~~~[^\n]*\n?[\s\S]*?~~~/g, '\n');
  // 围栏代码块（未闭合到文末）
  s = s.replace(/```[\s\S]*$/g, '\n');
  s = s.replace(/~~~[\s\S]*$/g, '\n');
  // 行内代码保留文字，去反引号
  s = s.replace(/`([^`\n]+)`/g, '$1');
  // 图片 / 链接只留标签文字
  s = s.replace(/!\[([^\]]*)\]\([^)]*\)/g, '$1');
  s = s.replace(/\[([^\]]+)\]\([^)]*\)/g, '$1');
  // 标题 / 引用 / 强调
  s = s.replace(/^[ \t]{0,3}#{1,6}[ \t]*/gm, '');
  s = s.replace(/^[ \t]{0,3}>[ \t]?/gm, '');
  s = s.replace(/\*\*/g, '').replace(/__/g, '');
  // 空白压缩
  s = s.replace(/[ \t]+/g, ' ');
  s = s.replace(/ *\n */g, '\n');
  s = s.replace(/\n{3,}/g, '\n\n');
  return s.trim();
}

/** 实际发给 /api/audio/speak 的文本：清洗后 ≤4000 字。 */
export function ttsTextForRequest(raw: string): string {
  return truncateChars(cleanTtsText(raw), TTS_MAX_CHARS);
}

// ---------- 应答解析 ----------

export interface TranscribeResult {
  ok: boolean;
  transcript: string;
  error: string;
}

export interface SpeakResult {
  ok: boolean;
  dataUrl: string;
  mime: string;
  byteLength: number;
  error: string;
}

function parseJsonObject(body: string): Record<string, Object> | null {
  if (body === undefined || body === null || body.length === 0) {
    return null;
  }
  try {
    const parsed: Object = JSON.parse(body) as Object;
    if (parsed === null || parsed === undefined || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return null;
    }
    return parsed as Record<string, Object>;
  } catch (err) {
    return null;
  }
}

function detailOf(body: string): string {
  const rec: Record<string, Object> | null = parseJsonObject(body);
  if (rec !== null) {
    const keys: string[] = ['detail', 'error', 'message'];
    for (let i = 0; i < keys.length; i++) {
      const v: Object | undefined = rec[keys[i]];
      if (typeof v === 'string' && (v as string).trim().length > 0) {
        return truncateChars((v as string).trim(), 120);
      }
    }
    return '';
  }
  const t: string = body.trim();
  if (t.length === 0 || t.startsWith('<')) {
    return '';
  }
  return truncateChars(t, 120);
}

function httpErrorText(prefix: string, status: number, body: string): string {
  const detail: string = detailOf(body);
  return prefix + '（HTTP ' + status.toString() + (detail.length > 0 ? '：' + detail : '') + '）';
}

export function transcribeErrorMessage(status: number, body: string): string {
  if (status === 400 || status === 422) {
    return httpErrorText('转写请求无效', status, body);
  }
  if (status === 401) {
    return httpErrorText('登录已失效，请重新登录', status, body);
  }
  if (status === 403) {
    return httpErrorText('没有权限使用语音转写', status, body);
  }
  if (status === 404) {
    return httpErrorText('当前网关未启用语音转写', status, body);
  }
  if (status === 413) {
    return httpErrorText('录音文件过大', status, body);
  }
  if (status === 415) {
    return httpErrorText('网关不支持该音频格式', status, body);
  }
  if (status === 429) {
    return httpErrorText('语音转写请求过于频繁，请稍后再试', status, body);
  }
  if (status === 500) {
    return httpErrorText('语音转写服务出错', status, body);
  }
  if (status === 502) {
    return httpErrorText('电脑上的 Hermes 网关未运行', status, body);
  }
  if (status === 503) {
    return httpErrorText('语音转写服务暂时不可用', status, body);
  }
  return httpErrorText('语音转写失败', status, body);
}

export function parseTranscribeResponse(status: number, body: string): TranscribeResult {
  if (status !== 200) {
    const out: TranscribeResult = { ok: false, transcript: '', error: transcribeErrorMessage(status, body) };
    return out;
  }
  const rec: Record<string, Object> | null = parseJsonObject(body);
  if (rec === null) {
    const out: TranscribeResult = { ok: false, transcript: '', error: '转写服务返回异常（非 JSON 响应）' };
    return out;
  }
  const raw: Object | undefined = rec['transcript'];
  if (typeof raw !== 'string') {
    const out: TranscribeResult = { ok: false, transcript: '', error: '转写服务应答缺少 transcript 字段' };
    return out;
  }
  const out: TranscribeResult = { ok: true, transcript: (raw as string).trim(), error: '' };
  return out;
}

export function speakErrorMessage(status: number, body: string): string {
  if (status === 400 || status === 422) {
    return httpErrorText('朗读请求无效', status, body);
  }
  if (status === 401) {
    return httpErrorText('登录已失效，请重新登录', status, body);
  }
  if (status === 403) {
    return httpErrorText('没有权限使用语音朗读', status, body);
  }
  if (status === 404) {
    return httpErrorText('当前网关未启用语音朗读', status, body);
  }
  if (status === 413) {
    return httpErrorText('朗读文本过长', status, body);
  }
  if (status === 429) {
    return httpErrorText('语音朗读请求过于频繁，请稍后再试', status, body);
  }
  if (status === 500) {
    return httpErrorText('语音朗读服务出错', status, body);
  }
  if (status === 502) {
    return httpErrorText('电脑上的 Hermes 网关未运行', status, body);
  }
  if (status === 503) {
    return httpErrorText('语音朗读服务暂时不可用', status, body);
  }
  return httpErrorText('语音朗读失败', status, body);
}

export function parseSpeakResponse(status: number, body: string): SpeakResult {
  const bad: SpeakResult = { ok: false, dataUrl: '', mime: '', byteLength: 0, error: '' };
  if (status !== 200) {
    bad.error = speakErrorMessage(status, body);
    return bad;
  }
  const rec: Record<string, Object> | null = parseJsonObject(body);
  if (rec === null) {
    bad.error = '语音服务返回异常（非 JSON 响应）';
    return bad;
  }
  const raw: Object | undefined = rec['data_url'];
  if (typeof raw !== 'string' || (raw as string).trim().length === 0) {
    bad.error = TTS_NO_AUDIO_ERROR;
    return bad;
  }
  const parsed: ParsedAudioDataUrl = parseAudioDataUrl((raw as string).trim(), TTS_DATA_URL_MAX);
  if (!parsed.ok) {
    bad.error = '语音数据无效：' + parsed.error;
    return bad;
  }
  const out: SpeakResult = {
    ok: true,
    dataUrl: (raw as string).trim(),
    mime: parsed.mime,
    byteLength: parsed.byteLength,
    error: ''
  };
  return out;
}

// ---------- 转写回填 ----------

function endsWithOpenPunctuation(s: string): boolean {
  const last: string = s.charAt(s.length - 1);
  return last === ' ' || last === '\n' || last === '\t' || last === '，' || last === '。' ||
    last === '；' || last === '：' || last === '、' || last === ',' || last === ';' || last === ':';
}

function startsWithClosingPunctuation(s: string): boolean {
  const first: string = s.charAt(0);
  return first === '，' || first === '。' || first === '！' || first === '？' || first === ',' ||
    first === '.' || first === '!' || first === '?' || first === '；' || first === ';' ||
    first === '：' || first === ':' || first === '、';
}

/** 把转写结果追加到输入框现有内容后（可继续编辑，不自动发送）。 */
export function appendTranscript(input: string, transcript: string): string {
  const t: string = transcript.trim();
  if (t.length === 0) {
    return input;
  }
  if (input.length === 0) {
    return t;
  }
  if (endsWithOpenPunctuation(input) || startsWithClosingPunctuation(t)) {
    return input + t;
  }
  return input + ' ' + t;
}
