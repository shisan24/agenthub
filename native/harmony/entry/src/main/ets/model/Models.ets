/**
 * AgentHub 原生数据模型（M1）。
 * 仅放跨层共享的纯数据结构，不依赖任何系统 Kit，方便编译期类型校验。
 */

/** 一台已保存的电脑（Hub origin）。 */
export interface HostEntry {
  id: string;
  name: string;
  /** 规范化后的 origin，例如 http://192.168.1.10:9119 */
  url: string;
  username: string;
  profile: string;
  /** 上次使用时间（毫秒时间戳；M1 仅保留字段） */
  lastUsed: number;
}

/** GET /hub/health 的应答（只声明客户端依赖的字段）。 */
export interface HubHealth {
  ok: boolean;
  hub?: boolean;
  name?: string;
  version?: string;
  machine?: string;
  upstream_ok?: boolean;
}

/** GET /hub/me 的设备信息。 */
export interface HubMeDevice {
  id?: string;
  name?: string;
  expires?: number;
}

/** GET /hub/me 应答：paired 是判断设备是否已配对的唯一廉价探针。 */
export interface HubMe {
  paired: boolean;
  device?: HubMeDevice | null;
}

/** POST /auth/password-login 请求体。 */
export interface LoginRequest {
  provider: string;
  username: string;
  password: string;
  next: string;
}

/** POST /auth/password-login 成功应答。 */
export interface LoginResponse {
  ok?: boolean;
  next?: string;
}

/** GET /api/sessions 的会话行（客户端依赖字段）。 */
export interface SessionItem {
  id: string;
  title?: string;
  message_count?: number;
  running?: boolean;
  last_active_at?: number;
  started_at?: number;
  source?: string;
  model?: string;
  profile?: string;
  pinned?: boolean;
  archived?: boolean;
}

/** GET /api/sessions 应答。 */
export interface SessionsResponse {
  sessions?: SessionItem[];
  total?: number;
  limit?: number;
  offset?: number;
}

/** 局域网扫描命中的 Hub 候选。 */
export interface ScanCandidate {
  ip: string;
  /** http://<ip>:<port> */
  url: string;
  machine: string;
  name: string;
  version: string;
  latencyMs: number;
}

/** 会话时间展示：今天 HH:mm / 昨天 HH:mm / M月D日 HH:mm / YYYY-MM-DD。 */
export function formatSessionTime(value: number | undefined): string {
  if (value === undefined || value <= 0) {
    return '';
  }
  let ms: number = value;
  // 兼容秒级时间戳（Hub 部分字段可能是秒）
  if (ms < 100000000000) {
    ms = ms * 1000;
  }
  const date = new Date(ms);
  const time = date.getTime();
  if (Number.isNaN(time)) {
    return '';
  }
  const now = new Date();
  const pad = (n: number): string => n < 10 ? '0' + n.toString() : n.toString();
  const hm = pad(date.getHours()) + ':' + pad(date.getMinutes());
  if (date.getFullYear() === now.getFullYear() && date.getMonth() === now.getMonth() &&
    date.getDate() === now.getDate()) {
    return '今天 ' + hm;
  }
  const yesterday = new Date(now.getTime() - 86400000);
  if (date.getFullYear() === yesterday.getFullYear() && date.getMonth() === yesterday.getMonth() &&
    date.getDate() === yesterday.getDate()) {
    return '昨天 ' + hm;
  }
  if (date.getFullYear() === now.getFullYear()) {
    return (date.getMonth() + 1).toString() + '月' + date.getDate().toString() + '日 ' + hm;
  }
  return date.getFullYear().toString() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate());
}
