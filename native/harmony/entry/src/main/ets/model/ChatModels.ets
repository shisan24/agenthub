/**
 * M2 对话数据模型（纯 interface / 常量，不依赖任何系统 Kit）。
 * 这里同时定义：
 *  - UI / reducer 使用的 ChatState 与消息、工具、审批卡片
 *  - WS 信封 / JSON-RPC 请求参数类型（GatewaySocket 与 ChatStore 共用）
 *  - session.resume 快照字段（只声明客户端用到的字段，其余忽略）
 */

export const ROLE_USER = 'user';
export const ROLE_ASSISTANT = 'assistant';

export const FORM_EVENT = 'event';
export const FORM_EVENT_REQUEST = 'event_request';
export const FORM_SERVER = 'server';

export const KIND_APPROVAL = 'approval';
export const KIND_CLARIFY = 'clarify';

export const TOOL_RUNNING = 'running';
export const TOOL_DONE = 'done';
export const TOOL_ERROR = 'error';
export const TOOL_GENERATING = 'generating';

/** clarify 单题（UI 选择状态也放在这里，store 以新对象通知刷新）。 */
export interface ClarifyQuestion {
  qid: string;
  question: string;
  choices: string[];
  multiSelect: boolean;
  /** 必填（默认 false：按协议/Web 空答案=跳过，不强制可跳过题） */
  required: boolean;
  /** 用户显式跳过此题 */
  skipped: boolean;
  selected: string[];
  freeText: string;
}

/** prompt.submit attachments 单条（M6 附件）。 */
export interface PromptAttachment {
  path: string;
  mime: string;
}

/** 工具调用行（折叠区）。 */
export interface ChatToolItem {
  toolId: string;
  name: string;
  argsText: string;
  summary: string;
  status: string;
  durationS: number;
}

/** 消息气泡。 */
export interface ChatMessage {
  id: string;
  role: string;
  text: string;
  reasoning: string;
  tools: ChatToolItem[];
  attachments: PromptAttachment[];
  streaming: boolean;
  /** sending | queued | streaming | complete | error | interrupted | failed */
  status: string;
  /** 发送失败时的发件箱状态：failed（服务端明确拒绝）| unknown（回执不明） */
  outboxStatus: string;
  errorText: string;
  timestamp: number;
  rowId: number;
  submissionId: string;
  turnId: string;
  reasoningOpen: boolean;
  toolsOpen: boolean;
}

/** 审批 / 澄清待办卡片（形态 A 事件 / 形态 B 服务端请求 / 事件化 request_id）。 */
export interface ApprovalCard {
  key: string;
  /** event | event_request | server */
  form: string;
  /** approval | clarify */
  kind: string;
  promptId: string;
  requestId: string;
  /** 形态 B 应答时使用的 JSON-RPC 帧 id */
  rpcId: string;
  sessionId: string;
  executionGeneration: number;
  choices: string[];
  command: string;
  description: string;
  approvalKind: string;
  toolName: string;
  question: string;
  questions: ClarifyQuestion[];
  multiSelect: boolean;
  deadlineAt: number;
  submitting: boolean;
  errorText: string;
  createdAt: number;
}

/** message.delta 去重游标：键为 (turn_id, segment)。 */
export interface SegmentCursor {
  key: string;
  turnId: string;
  segment: number;
  offset: number;
  text: string;
  order: number;
}

/** 整个对话页状态（不可变替换；每次 reducer 返回新对象）。 */
export interface ChatState {
  sessionId: string;
  storedSessionId: string;
  title: string;
  messages: ChatMessage[];
  approvals: ApprovalCard[];
  running: boolean;
  sending: boolean;
  stopping: boolean;
  executionGeneration: number;
  revision: number;
  lastSeq: number;
  model: string;
  /** 会话级思考强度覆盖（'' 表示默认；来自 session.resume info.reasoning_effort 或 mutate operation=reasoning） */
  reasoningEffort: string;
  usageText: string;
  errorText: string;
  noticeText: string;
  syncNotice: string;
  gapPending: boolean;
  tombstonePromptIds: string[];
  tombstoneRequestIds: string[];
  currentTurnId: string;
  currentAssistantId: string;
  segments: SegmentCursor[];
  /** idle | connecting | waiting_ready | ready | reconnecting | unauthorized | forbidden | closed */
  connection: string;
  connectionDetail: string;
  hasLoaded: boolean;
  /** M8 分页：是否还有更早的消息（has_more 且 next_cursor 非空） */
  historyHasMore: boolean;
  /** 下一页更早消息的 before_cursor（来自 pagination.next_cursor） */
  historyCursor: string;
  /** 正在加载历史（首屏或更早一页） */
  historyLoading: boolean;
  /** 历史加载失败文案（重试保持原游标） */
  historyError: string;
}

// ---------- 事件 payload（宽松可选字段；缺失字段按默认处理） ----------

export interface UsagePayload {
  context_percent?: number | null;
  context_max?: number | null;
  context_used?: number | null;
  context_window?: number | null;
  avg_tps?: number | null;
  model?: string | null;
  cost_usd?: number | null;
  total_tokens?: number | null;
  prompt_tokens?: number | null;
  completion_tokens?: number | null;
}

export interface ClarifyQuestionWire {
  qid?: string | null;
  question?: string | null;
  choices?: string[] | null;
  multi_select?: boolean | null;
  /** 可选扩展：显式必填/可选（协议未定义时默认可跳过） */
  required?: boolean | null;
  optional?: boolean | null;
}

export interface ApprovalPendingWire {
  id?: string | null;
  request_id?: string | null;
  prompt_id?: string | null;
  kind?: string | null;
  command?: string | null;
  description?: string | null;
  choices?: string[] | null;
  tool_name?: string | null;
  approval_kind?: string | null;
  execution_generation?: number | null;
  question?: string | null;
  questions?: ClarifyQuestionWire[] | null;
  multi_select?: boolean | null;
  deadline_at?: number | null;
  created_at?: number | null;
}

export interface PersistedTurn {
  row_ids?: number[] | null;
  complete?: boolean | null;
  user_row_id?: number | null;
  final_assistant_row_id?: number | null;
}

export interface ChatEventPayload {
  text?: string | null;
  turn_id?: string | null;
  display_kind?: string | null;
  display_text?: string | null;
  segment?: number | null;
  offset?: number | null;
  already_streamed?: boolean | null;
  tool_id?: string | null;
  name?: string | null;
  args?: Object | null;
  args_text?: string | null;
  preview?: string | null;
  progress?: number | null;
  summary?: string | null;
  result_text?: string | null;
  duration_s?: number | null;
  status?: string | null;
  error?: string | null;
  failure_reason?: string | null;
  warning?: string | null;
  paused?: boolean | null;
  error_surface?: Object | null;
  message?: string | null;
  code?: string | null;
  prompt_id?: string | null;
  execution_generation?: number | null;
  choices?: string[] | null;
  command?: string | null;
  description?: string | null;
  approval_kind?: string | null;
  tool_name?: string | null;
  kind?: string | null;
  question?: string | null;
  qid?: string | null;
  questions?: ClarifyQuestionWire[] | null;
  multi_select?: boolean | null;
  deadline_at?: number | null;
  timeout_s?: number | null;
  created_at?: number | null;
  request_ids?: string[] | null;
  request_id?: string | null;
  id?: string | null;
  title?: string | null;
  session_id?: string | null;
  usage?: UsagePayload | null;
  model?: string | null;
  approvals?: ApprovalPendingWire[] | null;
  todos?: Object[] | null;
  risk?: string | null;
  findings?: Object[] | null;
  redacted?: boolean | null;
  revision?: number | null;
  persisted_turn?: PersistedTurn | null;
  user_row_id?: number | null;
  submission_id?: string | null;
}

export interface EventParams {
  type?: string;
  session_id?: string;
  payload?: ChatEventPayload;
  seq?: number;
}

export interface RpcErrorBody {
  code?: number;
  message?: string;
  data?: Object;
}

export interface RpcFrame {
  jsonrpc?: string;
  id?: string | number;
  method?: string;
  params?: Object;
  result?: Object;
  error?: RpcErrorBody;
}

// ---------- 服务端请求（形态 B） ----------

export interface ServerRequestParams {
  session_id?: string | null;
  request_id?: string | null;
  command?: string | null;
  description?: string | null;
  choices?: string[] | null;
  allow_permanent?: boolean | null;
  allow_session?: boolean | null;
  smart_denied?: Object | null;
  tool_name?: string | null;
  kind?: string | null;
  gateway_session_id?: string | null;
  questions?: ClarifyQuestionWire[] | null;
  question?: string | null;
  multi_select?: boolean | null;
  deadline_at?: number | null;
  prompt_id?: string | null;
  execution_generation?: number | null;
}

export interface ServerRequestFrame {
  id: string;
  method: string;
  params: ServerRequestParams;
}

// ---------- session.resume 快照 ----------

export interface SnapshotMessagePart {
  type?: string | null;
  text?: string | null;
}

export interface SnapshotMessage {
  id?: string | null;
  role?: string | null;
  content?: string | Object | null;
  text?: string | null;
  timestamp?: number | null;
  row_id?: number | null;
  rowId?: number | null;
  submission_id?: string | null;
  submissionId?: string | null;
  reasoning?: string | null;
  status?: string | null;
  error?: string | null;
}

/** GET /api/sessions/{id}/messages 兜底历史（字段兼容 role/kind、content/text）。 */
export interface RestHistoryMessage {
  role: string;
  text: string;
  timestamp: number;
  rowId: number;
  submissionId: string;
}

/** GET /api/sessions/{id}/messages 一页：消息 + 分页（字段缺失时 hasMore=false / nextCursor=''）。 */
export interface RestHistoryPage {
  messages: RestHistoryMessage[];
  /** 有效 has_more：pagination.has_more 为真且 next_cursor 非空（与 Android historyHasMore 一致） */
  hasMore: boolean;
  /** pagination.next_cursor 原文（去空白；缺失为空串） */
  nextCursor: string;
}

export interface SnapshotInfo {
  title?: string | null;
  model?: string | null;
  reasoning_effort?: string | null;
  profile_name?: string | null;
  running?: boolean | null;
  source?: string | null;
}

export interface SnapshotPromptWire extends ApprovalPendingWire {
}

export interface SnapshotOpenRequest {
  id?: string | null;
  request_id?: string | null;
  session_id?: string | null;
  method?: string | null;
  params?: ServerRequestParams | null;
  prompt_id?: string | null;
  choices?: string[] | null;
  command?: string | null;
  description?: string | null;
  tool_name?: string | null;
  questions?: ClarifyQuestionWire[] | null;
}

export interface ResumeSnapshot {
  session_id?: string | null;
  stored_session_id?: string | null;
  message_count?: number | null;
  messages?: SnapshotMessage[] | null;
  info?: SnapshotInfo | null;
  running?: boolean | null;
  status?: string | null;
  revision?: number | null;
  execution_generation?: number | null;
  prompts?: SnapshotPromptWire[] | null;
  open_requests?: SnapshotOpenRequest[] | null;
  pending_approval?: ApprovalPendingWire | null;
  pending?: ApprovalPendingWire[] | null;
  todo_state?: Object | null;
  authority_epoch?: number | null;
  replay_epoch?: string | null;
  last_sequence?: number | null;
  messages_omitted?: boolean | null;
}

// ---------- JSON-RPC 请求/响应类型（ArkTS 对象字面量必须有明确类型） ----------

export interface ClientInfo {
  name: string;
  version: string;
  kind: string;
}

export interface ClientCapabilitiesParams {
  server_requests: boolean;
  client: ClientInfo;
}

export interface SessionResumeParams {
  session_id: string;
}

export interface SessionInterruptParams {
  session_id: string;
  execution_generation: number;
}

export interface PromptSubmitParams {
  session_id: string;
  text: string;
  submission_id: string;
  clarify_batch?: boolean;
  attachments?: PromptAttachment[];
}

export interface PromptSubmitResult {
  status?: string;
  user_row_id?: number;
  execution_generation?: number;
  admission_id?: string;
}

export interface ApprovalRespondParams {
  session_id: string;
  execution_generation?: number;
  prompt_id?: string;
  request_id?: string;
  choice: string;
  all?: boolean;
}

export interface ClarifyRespondParams {
  session_id: string;
  execution_generation?: number;
  prompt_id?: string;
  qid?: string;
  answer: string;
}

export interface ApprovalReceivedParams {
  session_id: string;
  request_id: string;
}

export interface ApprovalReplyResult {
  choice: string;
}

export interface ClarifyReplyResult {
  answers: Record<string, Object | null>;
  outcome: string;
}

export interface RpcRequest {
  jsonrpc: string;
  id: string;
  method: string;
  params: Object;
}

export interface RpcResult {
  jsonrpc: string;
  id: string;
  result: Object;
}

export interface RpcErrorReply {
  jsonrpc: string;
  id: string;
  error: RpcErrorBody;
}

export interface ClientCapabilitiesResult {
  server_requests?: string[];
  canonical_clarify_batch?: boolean;
}
