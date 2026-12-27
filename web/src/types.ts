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
