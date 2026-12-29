/**
 * Hub 其他电脑（peer）只读接口的新字段解析器（Hub 0.1.2+）：
 * - 新字段：peerId / effectiveProfile / sourceLabel / status / errorCode / retryable
 * - 旧字段兼容：name / url / ok / error / sessions / detail
 * - 语义约束：
 *   404（无 errorCode）= 旧 Hub 不支持聚合，不算成功也不报错成"没会话"；
 *   409 peer_ambiguous = 重名需选择（带候选 peers），不算成功；
 *   200 + ok:false / errorCode = 失败，按 errorCode/retryable 透传，绝不报假成功；
 *   peerId/effectiveProfile 允许 null（Hub 0.1.2 对未知对端不回显入参）。
 */
import type { HubPeerGroup, HubPeerSession } from "../types";

export type PeerAmbiguousCandidate = { peerId: string; name?: string };

export type HubPeersResponse =
  | { kind: "ok"; peers: HubPeerGroup[] }
  | { kind: "unsupported"; error: string; httpStatus: number }
  | { kind: "unauthorized"; error: string; errorCode: string; httpStatus: number }
  | { kind: "ambiguous"; error: string; errorCode: string; peers: PeerAmbiguousCandidate[]; httpStatus: number }
  | {
      kind: "error";
      error: string;
      errorCode: string;
      status: string;
      retryable: boolean;
      httpStatus: number;
      candidates?: PeerAmbiguousCandidate[];
    };

export type HubPeerMessagesResponse =
  | {
      kind: "ok";
      messages: any[];
      session: any;
      peerId: string | null;
      effectiveProfile: string | null;
      sourceLabel: string;
      status: string;
    }
  | { kind: "unsupported"; error: string; httpStatus: number }
  | { kind: "unauthorized"; error: string; errorCode: string; httpStatus: number }
  | { kind: "ambiguous"; error: string; errorCode: string; peers: PeerAmbiguousCandidate[]; httpStatus: number }
  | {
      kind: "error";
      error: string;
      errorCode: string;
      status: string;
      retryable: boolean;
      httpStatus: number;
      candidates?: PeerAmbiguousCandidate[];
    };

function text(v: any, max = 240): string {
  return typeof v === "string" ? v.trim().slice(0, max) : "";
}

function nullableId(v: any): string | null {
  return typeof v === "string" && v.trim() ? v.trim() : null;
}

function nullableProfile(v: any): string | null {
  return typeof v === "string" && v.trim() ? v.trim() : null;
}

function normalizeRetryable(v: any, status: string): boolean {
  if (typeof v === "boolean") return v;
  // 旧对端没有 retryable：不可达/超时/限流可重试，其它未知不重试
  return status === "unreachable";
}

function normalizeStatus(v: any, ok: boolean): string {
  const s = text(v, 40);
  if (s) return s;
  return ok ? "ok" : "error";
}

export function normalizePeerCandidateList(v: any): PeerAmbiguousCandidate[] {
  if (!Array.isArray(v)) return [];
  const out: PeerAmbiguousCandidate[] = [];
  for (const x of v) {
    if (!x || typeof x !== "object") continue;
    const peerId = nullableId(x.peerId);
    if (!peerId) continue;
    const name = text(x.name, 120);
    out.push(name ? { peerId, name } : { peerId });
  }
  return out;
}

function normalizePeerGroup(p: any): HubPeerGroup {
  const src = p && typeof p === "object" ? p : {};
  const errorCode = text(src.errorCode, 80);
  const error = text(src.error, 240);
  const ok = src.ok === true || (src.ok === undefined && !errorCode && !error && Array.isArray(src.sessions));
  const sessions: HubPeerSession[] = Array.isArray(src.sessions)
    ? src.sessions.filter((s: any) => s && typeof s === "object")
    : [];
  const name = text(src.name, 120);
  const status = normalizeStatus(src.status, ok);
  return {
    ...src,
    name,
    url: text(src.url, 512) || undefined,
    ok,
    error: error || undefined,
    sessions,
    // 新字段（null 保留，表示未提供/不可核对）
    peerId: nullableId(src.peerId),
    effectiveProfile: nullableProfile(src.effectiveProfile),
    sourceLabel: text(src.sourceLabel, 120) || name,
    status,
    errorCode,
    retryable: normalizeRetryable(src.retryable, status),
    ...(Array.isArray(src.peers) ? { peers: normalizePeerCandidateList(src.peers) } : {}),
  };
}

function normalizeAmbiguousError(body: any, httpStatus: number): {
  kind: "ambiguous";
  error: string;
  errorCode: string;
  peers: PeerAmbiguousCandidate[];
  httpStatus: number;
} {
  return {
    kind: "ambiguous",
    error: text(body?.error, 240) || text(body?.detail, 240) || "有多台同名电脑，请选择要查看的电脑",
    errorCode: "peer_ambiguous",
    peers: normalizePeerCandidateList(body?.peers),
    httpStatus,
  };
}

/** 列表：GET /hub/peers/sessions */
export function normalizeHubPeersResponse(httpStatus: number, body: any): HubPeersResponse {
  if (httpStatus === 401 || httpStatus === 403) {
    return {
      kind: "unauthorized",
      error: text(body?.error, 240) || text(body?.detail, 240) || "登录已过期，请重新登录",
      errorCode: text(body?.errorCode, 80),
      httpStatus,
    };
  }
  const errCode = text(body?.errorCode, 80);
  const errText = text(body?.error, 240) || text(body?.detail, 240);
  // 409 重名：不带 errorCode 的旧 Hub 也按候选处理（detail 旧字段保留）
  if (
    httpStatus === 409 ||
    errCode === "peer_ambiguous" ||
    (Array.isArray(body?.peers) && body?.ok === false)
  ) {
    return normalizeAmbiguousError(body, httpStatus);
  }
  if (httpStatus === 404 && !errCode) {
    return { kind: "unsupported", error: "当前电脑的 Hub 版本较旧，不支持查看其他电脑会话", httpStatus };
  }
  if (httpStatus < 200 || httpStatus >= 300) {
    const status = normalizeStatus(body?.status, false);
    return {
      kind: "error",
      error: errText || `读取其他电脑会话失败（${httpStatus}）`,
      errorCode: errCode,
      status: status === "ok" ? "error" : status,
      retryable: normalizeRetryable(body?.retryable, status),
      httpStatus,
    };
  }
  if (!body || typeof body !== "object") {
    return {
      kind: "error",
      error: "返回格式异常",
      errorCode: "",
      status: "error",
      retryable: false,
      httpStatus,
    };
  }
  // 顶层失败（ok:false / errorCode 且没有 peers）不得当成空列表掩盖
  if (body.ok === false || (errCode && !Array.isArray(body.peers))) {
    const status = normalizeStatus(body.status, false);
    return {
      kind: "error",
      error: errText || "读取其他电脑会话失败",
      errorCode: errCode,
      status: status === "ok" ? "error" : status,
      retryable: normalizeRetryable(body.retryable, status),
      httpStatus,
      ...(Array.isArray(body.peers) ? { candidates: normalizePeerCandidateList(body.peers) } : {}),
    };
  }
  if (!Array.isArray(body.peers)) {
    return {
      kind: "error",
      error: "返回格式异常",
      errorCode: "",
      status: "error",
      retryable: false,
      httpStatus,
    };
  }
  return { kind: "ok", peers: body.peers.filter((x: any) => x && typeof x === "object").map(normalizePeerGroup) };
}

/** 正文：GET /hub/peers/sessions/<name>/messages?sid=... */
export function normalizePeerMessagesResponse(httpStatus: number, body: any): HubPeerMessagesResponse {
  if (httpStatus === 401 || httpStatus === 403) {
    return {
      kind: "unauthorized",
      error: text(body?.error, 240) || text(body?.detail, 240) || "登录已过期，请重新登录",
      errorCode: text(body?.errorCode, 80),
      httpStatus,
    };
  }
  const errCode = text(body?.errorCode, 80);
  const errText = text(body?.error, 240) || text(body?.detail, 240);
  if (
    httpStatus === 409 ||
    errCode === "peer_ambiguous" ||
    (Array.isArray(body?.peers) && body?.ok === false)
  ) {
    return normalizeAmbiguousError(body, httpStatus);
  }
  if (httpStatus === 404 && !errCode) {
    return { kind: "unsupported", error: "当前电脑的 Hub 版本较旧，不支持读取其他电脑正文，请升级 Hub", httpStatus };
  }
  if (httpStatus < 200 || httpStatus >= 300) {
    const status = normalizeStatus(body?.status, false);
    return {
      kind: "error",
      error: errText || `读取正文失败（${httpStatus}）`,
      errorCode: errCode,
      status: status === "ok" ? "error" : status,
      retryable: normalizeRetryable(body?.retryable, status),
      httpStatus,
    };
  }
  if (!body || typeof body !== "object" || body.ok !== true) {
    const status = normalizeStatus(body?.status, false);
    return {
      kind: "error",
      error: errText || "读取正文失败",
      errorCode: errCode,
      status: status === "ok" ? "error" : status,
      retryable: normalizeRetryable(body?.retryable, status),
      httpStatus,
      ...(Array.isArray(body?.peers) ? { candidates: normalizePeerCandidateList(body.peers) } : {}),
    };
  }
  if (!Array.isArray(body.messages)) {
    return {
      kind: "error",
      error: "返回格式异常",
      errorCode: errCode,
      status: normalizeStatus(body?.status, true),
      retryable: false,
      httpStatus,
    };
  }
  return {
    kind: "ok",
    messages: body.messages,
    session: body.session || null,
    peerId: nullableId(body.peerId),
    effectiveProfile: nullableProfile(body.effectiveProfile),
    sourceLabel: text(body.sourceLabel, 120),
    status: normalizeStatus(body.status, true),
  };
}
