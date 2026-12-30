/**
 * M9 纯逻辑（不依赖系统 Kit，可被 Node 26 type stripping 测试）：
 * - 配对码：规范化/6 位数字校验、设备名默认值、请求体构造、应答解析、/hub/me paired 判定
 * - 配对错误映射（输入为原始 status/body/retryAfter；网络层错误由 HubHttp.describeNetworkError 处理）
 * - 设备管理：GET /hub/devices 解析（id/name/created/last_seen/expires/self）、排序、self 提示
 * - 撤销流程：路径、确认文案、结果判定、成功/失败文案、设备列表错误映射
 */

export const PAIR_CODE_HINT: string = '配对码在电脑上运行 python -m hermes_hub pair 查看（6 位数字，10 分钟内有效）';
export const PAIR_CODE_LENGTH: number = 6;
export const DEFAULT_DEVICE_NAME: string = '鸿蒙设备';
export const PAIRED_LOGIN_NOTICE: string = '设备已配对，请输入账号密码完成登录';
export const PAIRED_UPSTREAM_EXPIRED_NOTICE: string = '设备已配对，已保存的上游会话已失效，请输入账号密码登录';
/** 仅持有设备 Cookie、没有上游登录 Cookie 时的登录态标签。 */
export const PAIRED_ONLY_LABEL: string = '已配对、待登录';
/** 配对成功后的下一步：已有上游 Cookie → 先验证并尝试直达会话；否则继续账号密码登录。 */
export const PAIR_SUCCESS_LOGIN: string = 'login';
export const PAIR_SUCCESS_DIRECT_SESSIONS: string = 'sessions';
export const OTHER_DEVICES_HINT: string = '其他设备请在电脑上管理';
export const DEVICE_NAME_MAX: number = 64;

export interface PairRequestBody {
  code: string;
  name: string;
}

export interface PairParseResult {
  ok: boolean;
  deviceId: string;
  deviceName: string;
  errorCode: string;
  detail: string;
}

export interface MeInfo {
  paired: boolean;
  deviceId: string;
  deviceName: string;
  expires: number;
}

export interface DeviceItem {
  id: string;
  name: string;
  /** 毫秒时间戳；0 表示缺失/无法解析 */
  created: number;
  lastSeen: number;
  expires: number;
  self: boolean;
}

// ---------- JSON 容错读取 ----------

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

function strField(rec: Record<string, Object> | null, key: string): string {
  if (rec === null) {
    return '';
  }
  const v: Object | undefined = rec[key];
  return typeof v === 'string' ? v as string : '';
}

export function parseHubErrorCode(body: string): string {
  return strField(parseJsonObject(body), 'error');
}

export function parseHubErrorDetail(body: string): string {
  return strField(parseJsonObject(body), 'detail');
}

// ---------- 配对码 / 设备名 ----------

/** 仅保留数字字符并去首尾空白（用户粘贴带空格/连字符也能识别）。 */
export function normalizePairCode(raw: string): string {
  if (raw === undefined || raw === null) {
    return '';
  }
  const s: string = raw.trim();
  let out: string = '';
  for (let i = 0; i < s.length; i++) {
    const ch: string = s.charAt(i);
    if (ch >= '0' && ch <= '9') {
      out += ch;
    }
  }
  return out;
}

/** 合法返回空串；否则返回可展示的中文错误。 */
export function pairCodeError(raw: string): string {
  const code: string = normalizePairCode(raw);
  if (code.length !== PAIR_CODE_LENGTH) {
    return '请输入 6 位数字配对码（在电脑上运行 python -m hermes_hub pair 查看）';
  }
  return '';
}

export function normalizeDeviceName(raw: string): string {
  if (raw === undefined || raw === null) {
    return DEFAULT_DEVICE_NAME;
  }
  const s: string = raw.trim();
  if (s.length === 0) {
    return DEFAULT_DEVICE_NAME;
  }
  return s.length > DEVICE_NAME_MAX ? s.substring(0, DEVICE_NAME_MAX) : s;
}

export function buildPairBody(code: string, name: string): string {
  const body: PairRequestBody = {
    code: normalizePairCode(code),
    name: normalizeDeviceName(name)
  };
  return JSON.stringify(body);
}

/** 配对成功（/hub/me paired=true）后的去向：有上游 Cookie 则尝试直达会话，否则停在登录页。 */
export function pairSuccessNext(hasUpstreamCookies: boolean): string {
  return hasUpstreamCookies ? PAIR_SUCCESS_DIRECT_SESSIONS : PAIR_SUCCESS_LOGIN;
}

// ---------- 应答解析 ----------

export function parsePairResult(body: string): PairParseResult {
  const rec: Record<string, Object> | null = parseJsonObject(body);
  const out: PairParseResult = {
    ok: false,
    deviceId: '',
    deviceName: '',
    errorCode: '',
    detail: ''
  };
  if (rec === null) {
    return out;
  }
  out.ok = rec['ok'] === true;
  out.errorCode = strField(rec, 'error');
  out.detail = strField(rec, 'detail');
  const devVal: Object | undefined = rec['device'];
  if (devVal !== undefined && devVal !== null && typeof devVal === 'object' && !Array.isArray(devVal)) {
    const dev: Record<string, Object> = devVal as Record<string, Object>;
    out.deviceId = strField(dev, 'id');
    out.deviceName = strField(dev, 'name');
  }
  return out;
}

export function parseMePaired(body: string): boolean {
  const rec: Record<string, Object> | null = parseJsonObject(body);
  if (rec === null) {
    return false;
  }
  return rec['paired'] === true;
}

export function parseTimeValue(v: Object | undefined | null): number {
  if (v === undefined || v === null) {
    return 0;
  }
  if (typeof v === 'number') {
    const n: number = v as number;
    if (!Number.isFinite(n) || n <= 0) {
      return 0;
    }
    return n < 100000000000 ? Math.floor(n * 1000) : Math.floor(n);
  }
  if (typeof v === 'string') {
    const s: string = (v as string).trim();
    if (s.length === 0) {
      return 0;
    }
    if (/^\d+$/.test(s)) {
      const n: number = Number(s);
      if (!Number.isFinite(n) || n <= 0) {
        return 0;
      }
      return n < 100000000000 ? n * 1000 : n;
    }
    const t: number = Date.parse(s);
    return Number.isNaN(t) || t <= 0 ? 0 : t;
  }
  return 0;
}

export function parseMeInfo(body: string): MeInfo {
  const rec: Record<string, Object> | null = parseJsonObject(body);
  const out: MeInfo = { paired: false, deviceId: '', deviceName: '', expires: 0 };
  if (rec === null) {
    return out;
  }
  out.paired = rec['paired'] === true;
  const devVal: Object | undefined = rec['device'];
  if (devVal !== undefined && devVal !== null && typeof devVal === 'object' && !Array.isArray(devVal)) {
    const dev: Record<string, Object> = devVal as Record<string, Object>;
    out.deviceId = strField(dev, 'id');
    out.deviceName = strField(dev, 'name');
    out.expires = parseTimeValue(dev['expires']);
  }
  return out;
}

// ---------- 错误映射 ----------

export function rateLimitMessage(retryAfter: string, status: number): string {
  const retry: string = retryAfter !== undefined && retryAfter !== null ? retryAfter.trim() : '';
  if (retry.length > 0 && /^\d+$/.test(retry)) {
    return '尝试次数过多，请 ' + retry + ' 秒后重试（HTTP ' + status.toString() + '）';
  }
  return '尝试次数过多，请稍后再试（HTTP ' + status.toString() + '）';
}

export function pairErrorMessage(status: number, body: string, retryAfter: string): string {
  const code: string = parseHubErrorCode(body);
  if (status === 200) {
    return '配对响应异常（未返回 ok:true），请确认 Hub 版本';
  }
  if (status === 403) {
    if (code === 'bad_pair_code') {
      return '配对码不正确或已过期，请在电脑上重新运行 python -m hermes_hub pair 查看新配对码（HTTP 403 bad_pair_code）';
    }
    if (code === 'rate_limited') {
      const retry: string = retryAfter !== undefined && retryAfter !== null ? retryAfter.trim() : '';
      if (retry.length > 0 && /^\d+$/.test(retry)) {
        return '尝试次数过多，请 ' + retry + ' 秒后重试（HTTP 403 rate_limited）';
      }
      return '尝试次数过多，请稍后再试（HTTP 403 rate_limited）';
    }
    if (code === 'bad_origin') {
      return '请求来源校验失败（HTTP 403 bad_origin）：缺少 X-Hub-Client 或 Origin 不一致';
    }
    return '配对请求被拒绝（HTTP 403' + (code.length > 0 ? ' ' + code : '') + '）';
  }
  if (status === 429) {
    return rateLimitMessage(retryAfter, 429);
  }
  if (status === 400 || status === 422) {
    return '配对码格式不正确（HTTP ' + status.toString() + '）';
  }
  if (status === 401) {
    return '设备未配对或登录已失效（HTTP 401），请重新登录';
  }
  if (status === 404) {
    return '该地址不是可用的 Hub（HTTP 404）';
  }
  if (status === 502) {
    return '电脑上的 Hermes 网关未运行（HTTP 502）';
  }
  if (status === 503) {
    return 'Hub 暂时不可用（HTTP 503）';
  }
  return '配对失败（HTTP ' + status.toString() + '）';
}

export function pairConfirmErrorMessage(status: number, body: string, retryAfter: string): string {
  if (status === 401) {
    return '配对成功，但未确认设备配对（/hub/me 返回 401），请重试';
  }
  if (status === 429) {
    return '配对成功，但确认配对状态被限速：' + rateLimitMessage(retryAfter, 429);
  }
  if (status === 503) {
    return '配对成功，但暂时无法确认设备配对状态（HTTP 503）';
  }
  return '无法确认设备配对状态（HTTP ' + status.toString() + '）';
}

export function devicesErrorMessage(status: number, body: string, retryAfter: string): string {
  const code: string = parseHubErrorCode(body);
  if (status === 401) {
    return '登录已过期或设备未配对，请重新登录（HTTP 401）';
  }
  if (status === 403) {
    return '无权读取配对设备（HTTP 403' + (code.length > 0 ? ' ' + code : '') + '）';
  }
  if (status === 429) {
    return rateLimitMessage(retryAfter, 429);
  }
  if (status === 404) {
    return '该地址不支持设备管理（HTTP 404）';
  }
  if (status === 502) {
    return '电脑上的 Hermes 网关未运行（HTTP 502）';
  }
  if (status === 503) {
    return 'Hub 暂时不可用（HTTP 503）';
  }
  return '读取配对设备失败（HTTP ' + status.toString() + '）';
}

// ---------- 设备解析 / self / 提示 ----------

export function parseDevices(body: string): DeviceItem[] {
  const rec: Record<string, Object> | null = parseJsonObject(body);
  const out: DeviceItem[] = [];
  if (rec === null) {
    return out;
  }
  const rawList: Object | undefined = rec['devices'];
  if (rawList === undefined || rawList === null || !Array.isArray(rawList)) {
    return out;
  }
  const arr: Object[] = rawList as Object[];
  for (let i = 0; i < arr.length; i++) {
    const item: Object = arr[i];
    if (item === undefined || item === null || typeof item !== 'object' || Array.isArray(item)) {
      continue;
    }
    const d: Record<string, Object> = item as Record<string, Object>;
    const id: string = strField(d, 'id').trim();
    if (id.length === 0) {
      continue;
    }
    const nameRaw: string = strField(d, 'name').trim();
    out.push({
      id: id,
      name: nameRaw.length > 0 ? nameRaw : '未命名设备',
      created: parseTimeValue(d['created']),
      lastSeen: parseTimeValue(d['last_seen']),
      expires: parseTimeValue(d['expires']),
      self: d['self'] === true
    });
  }
  return out;
}

function deviceBefore(a: DeviceItem, b: DeviceItem): boolean {
  if (a.self !== b.self) {
    return a.self;
  }
  if (a.lastSeen !== b.lastSeen) {
    return a.lastSeen > b.lastSeen;
  }
  return a.name < b.name;
}

/** self 优先，其次最近活动时间倒序，再按名称。 */
export function sortDevices(devices: DeviceItem[]): DeviceItem[] {
  const out: DeviceItem[] = devices.slice();
  for (let i = 1; i < out.length; i++) {
    const cur: DeviceItem = out[i];
    let j: number = i - 1;
    while (j >= 0 && deviceBefore(cur, out[j])) {
      out[j + 1] = out[j];
      j--;
    }
    out[j + 1] = cur;
  }
  return out;
}

export function selfDevice(devices: DeviceItem[]): DeviceItem | null {
  for (let i = 0; i < devices.length; i++) {
    if (devices[i].self) {
      return devices[i];
    }
  }
  return null;
}

export function hasOtherDevices(devices: DeviceItem[]): boolean {
  for (let i = 0; i < devices.length; i++) {
    if (!devices[i].self) {
      return true;
    }
  }
  return false;
}

/** 非本机管理时 Hub 只返回自己；此时提示到电脑上管理其他设备。 */
export function devicesHint(devices: DeviceItem[]): string {
  if (devices.length === 0) {
    return '';
  }
  if (!hasOtherDevices(devices)) {
    return '仅返回本机设备：' + OTHER_DEVICES_HINT;
  }
  return '';
}

export function formatDeviceTime(ms: number): string {
  if (ms === undefined || ms === null || !Number.isFinite(ms) || ms <= 0) {
    return '未知';
  }
  const date = new Date(ms);
  if (Number.isNaN(date.getTime())) {
    return '未知';
  }
  const pad = (n: number): string => n < 10 ? '0' + n.toString() : n.toString();
  return date.getFullYear().toString() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate()) + ' ' +
    pad(date.getHours()) + ':' + pad(date.getMinutes());
}

// ---------- 撤销流程 ----------

export function revokePath(id: string): string {
  return '/hub/devices/' + encodeURIComponent(id);
}

export function canRevokeDevice(d: DeviceItem): boolean {
  return d.id !== undefined && d.id !== null && d.id.trim().length > 0;
}

export function revokeConfirmText(d: DeviceItem): string {
  if (d.self) {
    return '确认撤销本机设备配对？撤销后本机将退出配对并断开连接（WS 1008 device revoked），' +
      '需要重新配对或登录后才能继续使用。';
  }
  return '确认撤销设备「' + d.name + '」？撤销后该设备会立即被断开（WS 1008 device revoked），需要重新配对才能继续使用。';
}

export function parseRevokeResult(body: string): boolean {
  const rec: Record<string, Object> | null = parseJsonObject(body);
  if (rec === null) {
    return false;
  }
  return rec['ok'] === true;
}

export function revokeErrorMessage(status: number, body: string, retryAfter: string): string {
  const code: string = parseHubErrorCode(body);
  if (status === 200) {
    return '撤销未成功（服务端未返回 ok:true）';
  }
  if (status === 401) {
    return '设备未配对或登录已失效，无法撤销（HTTP 401），请重新登录';
  }
  if (status === 403) {
    return '无权撤销该设备：非本机只能撤销自己（HTTP 403' + (code.length > 0 ? ' ' + code : '') + '）';
  }
  if (status === 404) {
    return '设备不存在或已被移除（HTTP 404）';
  }
  if (status === 429) {
    return rateLimitMessage(retryAfter, 429);
  }
  if (status === 502) {
    return '电脑上的 Hermes 网关未运行（HTTP 502）';
  }
  if (status === 503) {
    return 'Hub 暂时不可用（HTTP 503）';
  }
  return '撤销失败（HTTP ' + status.toString() + '）';
}

export function revokeSuccessMessage(d: DeviceItem): string {
  if (d.self) {
    return '已撤销本机设备配对：已清除本机 Cookie 并断开连接，返回电脑列表';
  }
  return '已撤销设备「' + d.name + '」';
}
