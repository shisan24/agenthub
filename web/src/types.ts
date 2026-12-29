export type Role = "user" | "assistant" | "system" | "tool";

export interface ChatMessage {
  id: string;
  role: Role;
  text: string;
  at?: number;
  streaming?: boolean;
  error?: string;
  tools?: ToolRun[];
  reasoning?: string;
  atts?: string[];
  failed?: boolean;
  raw?: string;
  turn?: string;
  off?: number;
}

export interface ToolRun {
  id: string;
  name: string;
  status: "running" | "done" | "error";
  detail?: string;
  dur?: string;
  output?: string;
}

export interface SessionMeta {
  id: string;
  title?: string;
  summary?: string;
  created_at?: string;
  updated_at?: string;
  source?: string;
  message_count?: number;
}

export interface ServerEntry {
  id: string;
  name: string;
  url: string;
  username?: string;
  profile: string;
  lastUsed?: number;
}

export interface ApprovalRequest {
  id: string;
  title: string;
  detail?: string;
  tool?: string;
  params?: unknown;
}

/** 通知目标待办：打开失败/旧壳裸 SID 时保留，供用户手动重试，不误跳。 */
export interface NotificationTargetPending {
  eventId: string;
  sid: string;
  kind: string;
  serverId: string;
  profile: string;
  origin: string;
  reason: string;
  /** 旧壳裸 SID（没有 origin/server/profile 可核对），只能由用户手动在当前电脑打开 */
  legacy?: boolean;
  at: number;
}

/** Hub 0.1.2+ 其他电脑只读会话（保留旧字段 name/url/ok/error/sessions）。 */
export interface HubPeerSession {
  id: string;
  title?: string;
  summary?: string;
  updated_at?: string;
  last_active?: string;
  [k: string]: any;
}

export interface HubPeerGroup {
  name: string;
  url?: string;
  ok: boolean;
  error?: string;
  sessions: HubPeerSession[];
  /** 新字段：持久 peerId（未知对端可能为 null） */
  peerId?: string | null;
  /** 新字段：对端有效 Profile（未知对端可能为 null） */
  effectiveProfile?: string | null;
  /** 新字段：展示来源标签（缺省回落 name） */
  sourceLabel?: string;
  /** 新字段：unconfigured/unreachable/auth_failed/unsupported/error/ok */
  status?: string;
  /** 新字段：结构化错误码（peer_* 等） */
  errorCode?: string;
  /** 新字段：是否可重试 */
  retryable?: boolean;
  /** 409 peer_ambiguous 时的候选（真实 peerId/name） */
  peers?: { peerId: string; name?: string }[];
  [k: string]: any;
}
