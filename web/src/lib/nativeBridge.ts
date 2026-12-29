/**
 * Android / Harmony 原生桥（window.HermesNative）契约消费：
 * - 通知目标 V2：getPendingNotificationTarget() / ackNotificationTarget(eventId)
 * - 通知状态 V2：getNotificationStateV2() / openNotificationSettings() / requestNotifyPermission() / isNotifyEnabled()
 * - 壳版本：getShellVersion()
 * - 分享 V2：getPendingShareV2() / ackPendingShare(shareId) / 旧 getPendingShare()
 *
 * 所有函数在旧壳 / 浏览器无桥时静默降级，不抛异常、不伪造状态。
 */
import type { ServerEntry } from "../types";

export function nativeBridge(): any {
  try {
    const w = window as any;
    return w && w.HermesNative ? w.HermesNative : null;
  } catch {
    return null;
  }
}

function hasFn(n: any, name: string): boolean {
  return !!n && typeof n[name] === "function";
}

function canonicalOriginLocal(raw: string): string {
  const s = String(raw || "").trim();
  if (!s) return "";
  if (/^[a-z][a-z0-9+.-]*:\/\//i.test(s) && !/^https?:\/\//i.test(s)) return "";
  if (/^(file|javascript|data|agenthub|content):/i.test(s)) return "";
  try {
    const withProto = /^https?:\/\//i.test(s) ? s : "http://" + s;
    const u = new URL(withProto);
    if (u.protocol !== "http:" && u.protocol !== "https:") return "";
    return u.origin;
  } catch {
    return "";
  }
}

// ---------- 通知状态 V2 ----------

export const NOTIFY_STATUSES = [
  "allowed",
  "can_request",
  "denied",
  "needs_settings",
  "channel_disabled",
  "unsupported",
  "unknown",
] as const;
export type NotifyStatus = (typeof NOTIFY_STATUSES)[number];

export interface NotificationStateV2 {
  v?: number;
  supported: boolean;
  apiLevel?: number;
  runtimePermission?: string;
  permissionGranted?: boolean;
  appNotificationsEnabled?: boolean;
  channelId?: string;
  channelName?: string;
  channelExists?: boolean;
  channelEnabled?: boolean;
  channelImportance?: number;
  channelImportanceName?: string;
  requestCount?: number;
  autoPromptCount?: number;
  requestedBefore?: boolean;
  lastRequestedAt?: number;
  lastResult?: string;
  shouldShowRationale?: boolean;
  canRequest?: boolean;
  needsSettings?: boolean;
  openSettingsSupported?: boolean;
  status: NotifyStatus;
  checkedAt?: number;
  legacyChannelId?: string;
  legacyChannelExists?: boolean;
}

export type NotificationView = {
  source: "native" | "legacy" | "browser" | "none";
  status: NotifyStatus;
  canRequest: boolean;
  needsSettings: boolean;
  canOpenSettings: boolean;
  channelName?: string;
  detail: NotificationStateV2 | null;
};

export function parseNotificationStateV2(raw: any): NotificationStateV2 | null {
  let j: any = raw;
  if (typeof raw === "string") {
    if (!raw.trim()) return null;
    try {
      j = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (!j || typeof j !== "object") return null;
  const st = String(j.status || "");
  const status: NotifyStatus = (NOTIFY_STATUSES as readonly string[]).includes(st) ? (st as NotifyStatus) : "unknown";
  return {
    ...j,
    supported: !!j.supported,
    status,
  };
}

/** 把 Android V2 JSON / 浏览器 / 旧壳统一成界面可直接展示的视图。纯函数便于测试。 */
export function normalizeNotificationView(
  opts:
    | { source: "native"; raw: any; hasOpenSettings: boolean }
    | { source: "legacy"; enabled: boolean }
    | { source: "browser"; supported: boolean; permission: string | undefined }
    | { source: "none" }
): NotificationView {
  if (opts.source === "native") {
    const parsed = parseNotificationStateV2(opts.raw);
    if (!parsed) {
      return {
        source: "native",
        status: "unknown",
        canRequest: false,
        needsSettings: false,
        canOpenSettings: opts.hasOpenSettings,
        detail: null,
      };
    }
    return {
      source: "native",
      status: parsed.status,
      canRequest: !!parsed.canRequest,
      needsSettings: !!parsed.needsSettings,
      canOpenSettings: opts.hasOpenSettings && parsed.openSettingsSupported !== false,
      channelName: parsed.channelName || undefined,
      detail: parsed,
    };
  }
  if (opts.source === "legacy") {
    return {
      source: "legacy",
      status: opts.enabled ? "allowed" : "can_request",
      canRequest: !opts.enabled,
      needsSettings: false,
      canOpenSettings: false,
      detail: null,
    };
  }
  if (opts.source === "browser") {
    if (!opts.supported) {
      return { source: "browser", status: "unsupported", canRequest: false, needsSettings: false, canOpenSettings: false, detail: null };
    }
    const p = opts.permission;
    if (p === "granted") {
      return { source: "browser", status: "allowed", canRequest: false, needsSettings: false, canOpenSettings: false, detail: null };
    }
    if (p === "denied") {
      return { source: "browser", status: "denied", canRequest: false, needsSettings: false, canOpenSettings: false, detail: null };
    }
    if (p === "default") {
      return { source: "browser", status: "can_request", canRequest: true, needsSettings: false, canOpenSettings: false, detail: null };
    }
    return { source: "browser", status: "unknown", canRequest: false, needsSettings: false, canOpenSettings: false, detail: null };
  }
  return { source: "none", status: "unsupported", canRequest: false, needsSettings: false, canOpenSettings: false, detail: null };
}

/** 读取当前环境通知状态：新壳 V2 → 旧壳 isNotifyEnabled → 浏览器 Notification.permission。 */
export function readNotificationView(): NotificationView {
  const n = nativeBridge();
  if (hasFn(n, "getNotificationStateV2")) {
    let raw = "";
    try {
      raw = n.getNotificationStateV2();
    } catch {
      raw = "";
    }
    return normalizeNotificationView({
      source: "native",
      raw,
      hasOpenSettings: hasFn(n, "openNotificationSettings"),
    });
  }
  if (hasFn(n, "isNotifyEnabled")) {
    let on = false;
    try {
      on = n.isNotifyEnabled() === true;
    } catch {
      on = false;
    }
    return normalizeNotificationView({ source: "legacy", enabled: on });
  }
  try {
    if (typeof Notification === "undefined") {
      return normalizeNotificationView({ source: "browser", supported: false, permission: undefined });
    }
    return normalizeNotificationView({ source: "browser", supported: true, permission: Notification.permission });
  } catch {
    return normalizeNotificationView({ source: "browser", supported: false, permission: undefined });
  }
}

/** 旧兼容：只回答"当前是否已允许通知"。 */
export function isNotifyEnabled(): boolean {
  return readNotificationView().status === "allowed";
}

/** 请求通知权限：新/旧壳走 requestNotifyPermission，浏览器走 Notification.requestPermission。 */
export async function requestNotifyPermission(): Promise<"native" | "granted" | "denied" | "default" | "unsupported" | "failed"> {
  const n = nativeBridge();
  if (hasFn(n, "requestNotifyPermission")) {
    try {
      n.requestNotifyPermission();
      return "native";
    } catch {
      return "failed";
    }
  }
  try {
    if (typeof Notification === "undefined") return "unsupported";
    if (Notification.permission === "denied") return "denied";
    const r = await Notification.requestPermission();
    return r === "granted" ? "granted" : r === "denied" ? "denied" : "default";
  } catch {
    return "failed";
  }
}

/** 打开本应用系统通知设置页（仅新壳有该桥；无桥返回 false，不显示假按钮）。 */
export function openNotificationSettings(): boolean {
  const n = nativeBridge();
  if (!hasFn(n, "openNotificationSettings")) return false;
  try {
    return n.openNotificationSettings() === true;
  } catch {
    return false;
  }
}

// ---------- 壳版本 ----------

export interface ShellVersion {
  /** 壳是否提供 getShellVersion 桥 */
  supported: boolean;
  /** 是否能读到有效版本（旧壳/异常为 false） */
  readable: boolean;
  versionName: string;
  versionCode: number;
}

export function parseShellVersion(raw: any): { versionName: string; versionCode: number } | null {
  let j: any = raw;
  if (typeof raw === "string") {
    if (!raw.trim()) return null;
    try {
      j = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (!j || typeof j !== "object") return null;
  const versionName = typeof j.versionName === "string" ? j.versionName.trim() : "";
  const codeNum = Number(j.versionCode);
  const versionCode = Number.isFinite(codeNum) && codeNum > 0 ? Math.floor(codeNum) : 0;
  if (!versionName && !versionCode) return null;
  return { versionName, versionCode };
}

export function getShellVersion(): ShellVersion {
  const n = nativeBridge();
  if (!hasFn(n, "getShellVersion")) {
    return { supported: false, readable: false, versionName: "", versionCode: 0 };
  }
  let raw = "";
  try {
    raw = n.getShellVersion();
  } catch {
    raw = "";
  }
  const parsed = parseShellVersion(raw);
  if (!parsed) return { supported: true, readable: false, versionName: "", versionCode: 0 };
  return { supported: true, readable: true, versionName: parsed.versionName, versionCode: parsed.versionCode };
}

// ---------- 通知目标 V2 ----------

export interface PendingNotificationTarget {
  v: 2;
  eventId: string;
  serverId: string;
  origin: string;
  profile: string;
  sid: string;
  kind: string;
  requestId?: string;
  createdAt: number;
}

function cleanField(raw: any, maxLen: number, required: boolean): string | null {
  if (raw == null) return required ? null : "";
  if (typeof raw !== "string") return null;
  const s = raw.trim();
  if (s.length > maxLen) return null;
  if (required && !s) return null;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c < 0x20 || c === 0x7f) return null;
  }
  return s;
}

/** 按 Android normalizeNotificationTarget 的同一约束做前端二次校验。 */
export function parsePendingNotificationTarget(raw: any): PendingNotificationTarget | null {
  let j: any = raw;
  if (typeof raw === "string") {
    if (!raw.trim()) return null;
    try {
      j = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (!j || typeof j !== "object") return null;
  const v = Number(j.v);
  if (v !== 2) return null;
  const eventId = cleanField(j.eventId, 160, true);
  const serverId = cleanField(j.serverId, 160, true);
  const originRaw = cleanField(j.origin, 512, true);
  const profile = cleanField(j.profile, 160, true);
  const sid = cleanField(j.sid, 512, true);
  const kind = cleanField(j.kind, 64, true);
  if (!eventId || !serverId || !originRaw || !profile || !sid || !kind) return null;
  const origin = canonicalOriginLocal(originRaw);
  if (!origin) return null;
  const createdAt = Number(j.createdAt);
  if (!Number.isFinite(createdAt) || createdAt <= 0) return null;
  let requestId: string | undefined;
  if (j.requestId != null) {
    const r = cleanField(j.requestId, 512, false);
    if (r === null) return null;
    if (r) requestId = r;
  }
  return {
    v: 2,
    eventId,
    serverId,
    origin,
    profile,
    sid,
    kind,
    ...(requestId ? { requestId } : {}),
    createdAt: Math.floor(createdAt),
  };
}

/** 只读当前页 origin 对应的待处理目标（Android 侧按页面 origin 过滤；前端再校验一次）。 */
export function readPendingNotificationTarget(): PendingNotificationTarget | null {
  const n = nativeBridge();
  if (!hasFn(n, "getPendingNotificationTarget")) return null;
  let raw = "";
  try {
    raw = n.getPendingNotificationTarget();
  } catch {
    return null;
  }
  const t = parsePendingNotificationTarget(raw);
  if (!t) return null;
  const pageOrigin = canonicalOriginLocal(location.origin);
  if (!pageOrigin || t.origin !== pageOrigin) return null;
  return t;
}

export function ackNotificationTarget(eventId: string): boolean {
  const n = nativeBridge();
  if (!hasFn(n, "ackNotificationTarget")) return false;
  if (!eventId || !String(eventId).trim()) return false;
  try {
    return n.ackNotificationTarget(String(eventId).trim()) === true;
  } catch {
    return false;
  }
}

export type TargetResolution =
  | { ok: true; server: ServerEntry; match: "server_id" | "origin_unique" }
  | { ok: false; code: "origin_mismatch" | "no_server" | "ambiguous" | "invalid"; message: string };

/**
 * 安全解析目标对应的已保存 server：
 * 1) 先校验 target.origin 必须等于当前页面 origin（绝不把目标塞给当前任意电脑）；
 * 2) 只在该 origin 的已保存 server 里找；serverId 命中优先；
 * 3) serverId 未命中但同 origin 只有唯一一台时按来源唯一匹配（不跨来源猜测）；
 * 4) 同来源多台且 serverId 不匹配 → 不猜，留待办提示。
 */
export function resolveNotificationTarget(
  t: PendingNotificationTarget,
  pageOrigin: string,
  servers: ServerEntry[]
): TargetResolution {
  if (!t || t.v !== 2) return { ok: false, code: "invalid", message: "通知目标格式无效，未跳转" };
  const pOrigin = canonicalOriginLocal(pageOrigin);
  const tOrigin = canonicalOriginLocal(t.origin);
  if (!pOrigin || !tOrigin || pOrigin !== tOrigin) {
    return { ok: false, code: "origin_mismatch", message: "通知目标来源与当前页面不一致，未跳转" };
  }
  const candidates = (servers || []).filter((s) => canonicalOriginLocal(s.url) === tOrigin);
  if (!candidates.length) {
    return { ok: false, code: "no_server", message: "通知目标对应的电脑不在本机电脑列表，未跳转；请先添加/确认该电脑" };
  }
  const exact = candidates.find((s) => s.id === t.serverId);
  if (exact) return { ok: true, server: exact, match: "server_id" };
  if (candidates.length === 1) return { ok: true, server: candidates[0], match: "origin_unique" };
  return { ok: false, code: "ambiguous", message: "同一来源下有多台电脑，无法确认通知目标属于哪一台；已保留待办" };
}

// ---------- 分享 V2 ----------

export interface PendingShareV2 {
  shareId: string;
  text: string;
}

export function isValidShareId(id: any): boolean {
  if (typeof id !== "string") return false;
  const s = id.trim();
  if (!s || s.length > 160) return false;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c < 0x20 || c === 0x7f) return false;
  }
  return true;
}

export function parsePendingShareV2(raw: any): PendingShareV2 | null {
  let j: any = raw;
  if (typeof raw === "string") {
    if (!raw.trim()) return null;
    try {
      j = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (!j || typeof j !== "object") return null;
  const shareId = typeof j.shareId === "string" ? j.shareId.trim() : "";
  const text = typeof j.text === "string" ? j.text : "";
  if (!isValidShareId(shareId)) return null;
  if (!text.trim()) return null;
  return { shareId, text };
}

export function getPendingShareV2(): PendingShareV2 | null {
  const n = nativeBridge();
  if (!hasFn(n, "getPendingShareV2")) return null;
  let raw = "";
  try {
    raw = n.getPendingShareV2();
  } catch {
    return null;
  }
  return parsePendingShareV2(raw);
}

export function ackPendingShare(shareId: string): boolean {
  const n = nativeBridge();
  if (!hasFn(n, "ackPendingShare")) return false;
  if (!isValidShareId(shareId)) return false;
  try {
    return n.ackPendingShare(shareId.trim()) === true;
  } catch {
    return false;
  }
}

/** 旧文本桥（无 shareId）：取一次即清空。 */
export function getPendingShareLegacy(): string {
  const n = nativeBridge();
  if (!hasFn(n, "getPendingShare")) return "";
  try {
    const t = n.getPendingShare();
    return typeof t === "string" ? t : "";
  } catch {
    return "";
  }
}
