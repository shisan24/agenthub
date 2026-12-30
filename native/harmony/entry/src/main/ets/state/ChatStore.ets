import {
  ApprovalCard,
  ApprovalReceivedParams,
  ApprovalReplyResult,
  ApprovalRespondParams,
  ChatEventPayload,
  ChatMessage,
  ChatState,
  ClarifyReplyResult,
  ClarifyRespondParams,
  ClientCapabilitiesResult,
  FORM_EVENT,
  FORM_SERVER,
  PromptAttachment,
  PromptSubmitParams,
  PromptSubmitResult,
  ResumeSnapshot,
  ServerRequestFrame,
  SessionInterruptParams,
  SessionResumeParams
} from '../model/ChatModels';
import { http } from '@kit.NetworkKit';
import { HostEntry } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { GatewayCallbacks, GatewaySocket, rpcErrorCodeOf } from '../net/GatewaySocket';
import {
  buildAttachParams,
  planSubmitFallback,
  PromptSubmitFallbackParams,
  shouldFallbackAttachments
} from './M6Logic';
import {
  PendingNoticeItem,
  PENDING_KIND_APPROVAL,
  PENDING_KIND_CLARIFY,
  pendingKeyFor,
  removePendingItem,
  removePendingForSession,
  upsertPendingItem
} from './NotificationLogic';
import {
  classifySubmitFailure,
  createOutboxItem,
  OUTBOX_FAILED,
  OUTBOX_SENDING,
  OUTBOX_UNKNOWN,
  OutboxAppendResult,
  OutboxAttachment,
  OutboxItem,
  basenameOfPath
} from './OutboxStore';
import {
  parseRestHistoryPage,
  REST_HISTORY_PAGE_SIZE,
  restMessagesPath,
  retryNeedsConfirm,
  snapshotNeedsRestHistory
} from './M8Logic';
import {
  branchPayload,
  buildMutateParams,
  compressPayload,
  compressSuccessMessage,
  DEFAULT_REASONING_EFFORTS,
  Fence,
  modelOptionsErrorMessage,
  modelOptionsPath,
  modelPayload,
  MODEL_OPTIONS_READ_TIMEOUT_MS,
  ModelOptionsResult,
  mutateErrorMessage,
  mutateSuccessMessage,
  MutationSnapshot,
  MUTATE_SNAPSHOT_READ_TIMEOUT_MS,
  mutationSnapshotPath,
  newMutateRequestId,
  OP_BRANCH,
  OP_COMPRESS,
  OP_MODEL,
  OP_REASONING,
  OP_REWIND,
  operationBlockedReason,
  parseModelOptions,
  parseMutationSnapshot,
  parseMutateResult,
  reasoningPayload,
  resolveFence,
  rewindBlockedReason,
  rewindPayload,
  snapshotErrorMessage,
  timeoutForOperation,
  MutatePayload,
  MutateResultView
} from './M11Logic';
import {
  CATALOG_RPC_TIMEOUT_MS,
  CommandCatalogParams,
  CommandDispatchParams,
  CommandDispatchPlan,
  DISPATCH_KIND_ALIAS,
  DISPATCH_KIND_NOOP,
  DISPATCH_KIND_OUTPUT,
  DISPATCH_KIND_PREFILL,
  DISPATCH_KIND_SEND,
  DISPATCH_KIND_UNSUPPORTED,
  DISPATCH_RPC_TIMEOUT_MS,
  SLASH_LOCAL_COMPRESS,
  SLASH_LOCAL_DISPATCH,
  SLASH_LOCAL_NEW,
  SLASH_LOCAL_STOP,
  SLASH_OUTCOME_ERROR,
  SLASH_OUTCOME_FALLBACK,
  SLASH_OUTCOME_HANDLED,
  SLASH_OUTCOME_KEEP,
  SLASH_OUTCOME_OPEN,
  SLASH_OUTCOME_PREFILL,
  SLASH_OUTCOME_SENT,
  SlashCommand,
  SlashInput,
  buildCatalogParams,
  buildDispatchParams,
  classifySlashCommand,
  dispatchErrorMessage,
  isDispatchFallbackError,
  parseCommandCatalog,
  parseSlashInput,
  planCommandDispatch
} from './M12Logic';
import {
  ActiveSessionRow,
  INBOX_ERROR_ACTIVE_LIST_BAD,
  INBOX_ERROR_ALL_FAILED,
  INBOX_POLL_INTERVAL_MS,
  INBOX_RPC_TIMEOUT_MS,
  InboxCacheEntry,
  PendingInboxItem,
  PendingRefSource,
  activeListErrorMessage,
  buildActiveListParams,
  buildEventsSinceParams,
  clipInboxText,
  collectPendingRequests,
  filterCrossSessionInbox,
  inboxItemFromOpenRequest,
  mergeInboxItems,
  newInboxItems,
  parseActiveSessions,
  parseOpenRequests,
  partialInboxError,
  pollableSessions,
  shouldPollInboxOnTick
} from './M13Logic';
import { createSessionForHost, migrateNewSessionDraft, SessionCreateOutcome } from './SessionCreator';
import { Prefs } from '../storage/Prefs';
import {
  AUTO_RESUME_COOLDOWN_MS,
  appendLocalAssistantMessage,
  applyInterruptResult,
  applyOptimisticUserMessage,
  applyPromptSubmitResult,
  applyResumeSnapshot,
  applyRestHistoryPage,
  ChatEventFrame,
  clarifyAnswerForQuestion,
  clarifyAnswersForServer,
  clarifyValidationError,
  clearChatError,
  clearChatNotice,
  cloneChatState,
  createEmptyChatState,
  failRestHistory,
  markMessageSending,
  markSendFailed,
  ReduceOutcome,
  reduceChatEvent,
  reduceServerRequest,
  removeFailedMessage,
  setChatConnection,
  startRestHistory,
  shouldThrottleAutoResume,
  setClarifyFreeText,
  settleApproval,
  skipClarifyQuestion,
  toggleClarifyChoice,
  toggleMessageReasoning,
  toggleMessageTools,
  updateCardState
} from './ChatReducer';

export interface ChatStoreListener {
  onState: (state: ChatState) => void;
  onSessionsChanged: () => void;
  /** 全局待办（P1-3）变化：非当前会话的审批/澄清 */
  onPending?: () => void;
  /** M12：斜杠命令目录更新（进入聊天拉取 commands.catalog 成功后通知） */
  onSlashCatalog?: () => void;
  /** M13：跨会话待办收件箱状态更新（轮询/加载/错误/缓存） */
  onInbox?: () => void;
}

/** M12 斜杠命令回执（供 ChatView 决定清空/回填/回退/跳转；错误已写入 state.errorText）。 */
export interface SlashOutcome {
  kind: string;
  text: string;
  sessionId: string;
  title: string;
}

/** M11 会话操作回执（供 ChatView 展示中文提示；不抛异常）。 */
export interface MutateOutcome {
  ok: boolean;
  operation: string;
  message: string;
  /** 仅 branch 成功：新会话 id；其它操作为当前会话 id */
  sessionId: string;
}

interface FenceFetch {
  ok: boolean;
  fence: Fence;
  error: string;
}

interface MutateCall {
  ok: boolean;
  view: MutateResultView;
  message: string;
  sessionId: string;
}

/**
 * 应用层事件旁路（M4 通知）：在 reducer 之前把原始事件交给通知中心，
 * 即使事件属于非当前会话（会被 reducer 丢弃）也能触发本地通知决策。
 */
export interface ChatEventNotice {
  eventType: string;
  /** approval | clarify | done */
  approvalKind: string;
  sessionId: string;
  sessionTitle: string;
  promptId: string;
  requestId: string;
  turnId: string;
  seq: number;
  hostId: string;
  profile: string;
  /** 当前正在查看的会话 id（未在会话页为空） */
  activeSessionId: string;
}

export interface ChatEventSink {
  onChatEvent: (notice: ChatEventNotice) => void;
  /** M13：轮询新发现的非当前会话待办（由通知中心发本地通知并写去重账本） */
  onInboxDiscovered?: (items: PendingInboxItem[], hostId: string, profile: string, activeSessionId: string) => void;
}

/**
 * 应用级对话连接 store（P1-3）：
 * - WS 连接由 Index 通过 syncApp(hostId) 维护：只要已登录当前电脑就在前台保持连接，
 *   离开 ChatView / 切 Tab 不断开；切换 host/profile 或退出登录时重建/停止。
 * - ChatView 通过 attachSession/detachSession 绑定当前会话（进入会话时 session.resume）；
 *   事件旁路（通知）与全局待办不依赖 ChatView 是否可见。
 * - 连接 ready → session.resume 快照；gap / 重连 → 再次 resume（快照整份替换，不重播）
 * - 发送：submission_id + 乐观气泡 + prompt.submit；附件被拒（invalid_params/-32602）→ file.attach ref 行一次性文本回退
 * - 审批/澄清：形态 A（事件 + prompt_id）/ 形态 B（同 id 回 result + approval.received）
 */
export class ChatStore {
  state: ChatState = createEmptyChatState('', '');
  private socket: GatewaySocket = new GatewaySocket();
  private listeners: ChatStoreListener[] = [];
  private eventSinks: ChatEventSink[] = [];
  private hostId: string = '';
  private active: boolean = false;
  private viewAttached: boolean = false;
  private socketStarted: boolean = false;
  private pendingItems: PendingNoticeItem[] = [];
  private resuming: boolean = false;
  private resumeQueued: boolean = false;
  private capabilities: ClientCapabilitiesResult = {};
  private startSeq: number = 0;
  private appSeq: number = 0;
  private lastAutoResumeTurn: string = '';
  private lastAutoResumeAt: number = 0;
  private autoResumeTimer: number = -1;
  private hostProfile: string = 'default';
  private sendBusy: boolean = false;
  private restFetching: boolean = false;
  private restFetchSessionId: string = '';
  /** M11：同一时刻只允许一个 session.mutate 在途 */
  private mutateBusy: boolean = false;
  /** M12：斜杠命令目录（commands.catalog，进入聊天时拉取；失败保持旧值/空） */
  private slashCatalog: SlashCommand[] = [];
  /** M13：跨会话待办收件箱（session.active_list + session.events.since） */
  private inboxItems: PendingInboxItem[] = [];
  private inboxLoading: boolean = false;
  private inboxError: string = '';
  private inboxLastAt: number = 0;
  private inboxLastAttemptAt: number = 0;
  private inboxInFlight: boolean = false;
  private inboxTimer: number = -1;
  private inboxSeq: number = 0;

  private clearAutoResumeTimer(): void {
    if (this.autoResumeTimer !== -1) {
      clearTimeout(this.autoResumeTimer);
      this.autoResumeTimer = -1;
    }
  }

  constructor() {
    const cbs: GatewayCallbacks = {
      onStatus: (status: string, detail: string): void => {
        this.handleStatus(status, detail);
      },
      onEvent: (type: string, sessionId: string, payload: ChatEventPayload, seq: number): void => {
        this.handleEvent(type, sessionId, payload, seq);
      },
      onServerRequest: (frame: ServerRequestFrame): void => {
        this.handleServerRequest(frame);
      },
      onReady: (): void => {
        this.handleReady();
      },
      onAuthFailed: (status: string, detail: string): void => {
        this.handleAuthFailed(status, detail);
      },
      onCookieUpdated: (cookie: string): void => {
        this.handleCookieUpdated(cookie);
      },
      onCapabilities: (result: ClientCapabilitiesResult): void => {
        this.capabilities = result;
      }
    };
    this.socket.setCallbacks(cbs);
  }

  addListener(listener: ChatStoreListener): void {
    this.listeners.push(listener);
  }

  removeListener(listener: ChatStoreListener): void {
    const kept: ChatStoreListener[] = [];
    for (let i = 0; i < this.listeners.length; i++) {
      if (this.listeners[i] !== listener) {
        kept.push(this.listeners[i]);
      }
    }
    this.listeners = kept;
  }

  addEventSink(sink: ChatEventSink): void {
    this.eventSinks.push(sink);
  }

  removeEventSink(sink: ChatEventSink): void {
    const kept: ChatEventSink[] = [];
    for (let i = 0; i < this.eventSinks.length; i++) {
      if (this.eventSinks[i] !== sink) {
        kept.push(this.eventSinks[i]);
      }
    }
    this.eventSinks = kept;
  }

  private emitChatNotice(notice: ChatEventNotice): void {
    for (let i = 0; i < this.eventSinks.length; i++) {
      this.eventSinks[i].onChatEvent(notice);
    }
  }

  private activeSessionKey(): string {
    return this.state.sessionId.length > 0 ? this.state.sessionId : this.state.storedSessionId;
  }

  private emit(): void {
    const snapshot: ChatState = this.state;
    for (let i = 0; i < this.listeners.length; i++) {
      this.listeners[i].onState(snapshot);
    }
  }

  private notifySessionsChanged(): void {
    for (let i = 0; i < this.listeners.length; i++) {
      this.listeners[i].onSessionsChanged();
    }
  }

  private notifyPending(): void {
    for (let i = 0; i < this.listeners.length; i++) {
      const cb: (() => void) | undefined = this.listeners[i].onPending;
      if (cb !== undefined) {
        cb();
      }
    }
  }

  /** 全局待办（非当前会话/未在对话页时的审批与澄清）。 */
  getPending(): PendingNoticeItem[] {
    return this.pendingItems.slice(0);
  }

  /** M13：收件箱快照（含当前会话服务端待办；内存保留 raw）。 */
  getInboxItems(): PendingInboxItem[] {
    return this.inboxItems.slice(0);
  }

  isInboxLoading(): boolean {
    return this.inboxLoading;
  }

  getInboxError(): string {
    return this.inboxError;
  }

  getInboxLastAt(): number {
    return this.inboxLastAt;
  }

  /** M13：待办页「跨会话」区（排除当前会话已由 approvals 卡片展示的项）。 */
  getCrossSessionInbox(): PendingInboxItem[] {
    return filterCrossSessionInbox(this.inboxItems, this.localPendingSources(), this.currentSessionId());
  }

  /** M13：统一待办数（当前会话 approvals + 事件待办 + 收件箱，按会话+请求 id 去重）。 */
  pendingBadgeCount(): number {
    return collectPendingRequests(this.inboxItems, this.localPendingSources()).length;
  }

  private localPendingSources(): PendingRefSource[] {
    const out: PendingRefSource[] = [];
    const curSid: string = this.currentSessionId();
    for (let i = 0; i < this.state.approvals.length; i++) {
      const card: ApprovalCard = this.state.approvals[i];
      const ids: string[] = [];
      if (card.promptId.trim().length > 0) {
        ids.push(card.promptId.trim());
      }
      if (card.requestId.trim().length > 0) {
        ids.push(card.requestId.trim());
      }
      const sid: string = card.sessionId.trim().length > 0 ? card.sessionId.trim() : curSid;
      out.push({ sessionId: sid, ids: ids });
    }
    for (let i = 0; i < this.pendingItems.length; i++) {
      const item: PendingNoticeItem = this.pendingItems[i];
      const ids: string[] = [];
      if (item.promptId.trim().length > 0) {
        ids.push(item.promptId.trim());
      }
      if (item.requestId.trim().length > 0) {
        ids.push(item.requestId.trim());
      }
      out.push({ sessionId: item.sessionId.trim(), ids: ids });
    }
    return out;
  }

  private localInboxItemsFromApprovals(): PendingInboxItem[] {
    const out: PendingInboxItem[] = [];
    const curSid: string = this.currentSessionId();
    for (let i = 0; i < this.state.approvals.length; i++) {
      const card: ApprovalCard = this.state.approvals[i];
      let id: string = card.promptId.trim();
      if (id.length === 0) {
        id = card.requestId.trim();
      }
      if (id.length === 0) {
        id = card.key.trim();
      }
      if (id.length === 0) {
        continue;
      }
      const sid: string = card.sessionId.trim().length > 0 ? card.sessionId.trim() : curSid;
      let summary: string = '';
      if (card.kind === 'clarify') {
        if (card.questions.length > 0 && card.questions[0].question.length > 0) {
          summary = card.questions[0].question;
        } else if (card.question.length > 0) {
          summary = card.question;
        } else {
          summary = '需要补充信息';
        }
      } else if (card.command.length > 0) {
        summary = card.command;
      } else if (card.description.length > 0) {
        summary = card.description;
      } else if (card.toolName.length > 0) {
        summary = card.toolName;
      } else {
        summary = '等待审批';
      }
      const item: PendingInboxItem = {
        id: id,
        sessionId: sid,
        sessionTitle: sid === curSid ? this.state.title : '',
        method: card.kind === 'clarify' ? 'clarify' : 'approval',
        summary: clipInboxText(summary, 160),
        createdAt: card.createdAt
      };
      out.push(item);
    }
    return out;
  }

  private notifyInbox(): void {
    for (let i = 0; i < this.listeners.length; i++) {
      const cb: (() => void) | undefined = this.listeners[i].onInbox;
      if (cb !== undefined) {
        cb();
      }
    }
  }

  private emitInboxDiscovered(items: PendingInboxItem[], activeSessionId: string): void {
    for (let i = 0; i < this.eventSinks.length; i++) {
      const cb: ((items: PendingInboxItem[], hostId: string, profile: string,
        activeSessionId: string) => void) | undefined = this.eventSinks[i].onInboxDiscovered;
      if (cb !== undefined) {
        cb(items, this.hostId, this.hostProfile, activeSessionId);
      }
    }
  }

  private stopInboxTimer(): void {
    if (this.inboxTimer !== -1) {
      clearInterval(this.inboxTimer);
      this.inboxTimer = -1;
    }
  }

  private startInboxTimer(): void {
    if (this.inboxTimer !== -1) {
      return;
    }
    this.inboxTimer = setInterval((): void => {
      this.inboxTick();
    }, INBOX_POLL_INTERVAL_MS);
  }

  private inboxTick(): void {
    const fgRaw: boolean | undefined = AppStorage.get<boolean>('appForeground');
    const fg: boolean = fgRaw === undefined ? true : fgRaw;
    if (!shouldPollInboxOnTick(Date.now(), this.inboxLastAttemptAt, this.inboxInFlight,
      this.socket.isReady(), fg)) {
      return;
    }
    this.refreshInbox(false);
  }

  /** M13：回前台触发（Index 监听 appForeground 变化时调用）。 */
  onAppForeground(): void {
    if (!this.active || !this.socket.isReady()) {
      return;
    }
    this.refreshInbox(false);
    this.startInboxTimer();
  }

  /**
   * M13：刷新跨会话待办收件箱。
   * session.active_list（8s）→ waiting/空状态会话 ≤4 并发 session.events.since
   * {session_id, last_seen: 2147483647}（8s）→ open_requests 解析 → 合并当前会话 approvals 去重。
   * 全失败保留旧数据并提示；单会话失败更新其余并标「部分会话未刷新」。
   */
  async refreshInbox(manual: boolean = false): Promise<void> {
    if (!this.active || !this.socket.isReady()) {
      if (manual) {
        this.inboxError = '连接尚未就绪，暂无法刷新待办';
        this.notifyInbox();
      }
      return;
    }
    if (this.inboxInFlight) {
      return;
    }
    const seq: number = ++this.inboxSeq;
    this.inboxInFlight = true;
    this.inboxLoading = true;
    this.inboxLastAttemptAt = Date.now();
    this.notifyInbox();
    const priorIds: string[] = [];
    for (let i = 0; i < this.inboxItems.length; i++) {
      priorIds.push(this.inboxItems[i].id);
    }
    const curSid: string = this.currentSessionId();
    let al: Record<string, Object>;
    try {
      al = await this.socket.rpc('session.active_list', buildActiveListParams(curSid), INBOX_RPC_TIMEOUT_MS);
    } catch (err) {
      if (seq === this.inboxSeq) {
        const e: Error = err as Error;
        const msg: string = e !== undefined && e !== null && typeof e.message === 'string' ? e.message : '';
        this.inboxError = activeListErrorMessage(msg);
        this.inboxLoading = false;
        this.inboxInFlight = false;
        this.notifyInbox();
      }
      return;
    }
    if (seq !== this.inboxSeq) {
      return;
    }
    const rows: ActiveSessionRow[] | null = parseActiveSessions(al);
    if (rows === null) {
      this.inboxError = INBOX_ERROR_ACTIVE_LIST_BAD;
      this.inboxLoading = false;
      this.inboxInFlight = false;
      this.notifyInbox();
      return;
    }
    const work: ActiveSessionRow[] = pollableSessions(rows);
    let nextIndex: number = 0;
    let attempts: number = 0;
    let failures: number = 0;
    const failedNames: string[] = [];
    const polledItems: PendingInboxItem[] = [];
    const freshSessionIds: string[] = [];
    const worker = async (): Promise<void> => {
      while (nextIndex < work.length) {
        const idx: number = nextIndex;
        nextIndex++;
        const row: ActiveSessionRow = work[idx];
        attempts++;
        try {
          const res: Record<string, Object> = await this.socket.rpc('session.events.since',
            buildEventsSinceParams(row.sid), INBOX_RPC_TIMEOUT_MS);
          if (seq !== this.inboxSeq) {
            return;
          }
          const reqs: Record<string, Object>[] | null = parseOpenRequests(res);
          if (reqs === null) {
            failures++;
            failedNames.push(row.title.length > 0 ? row.title : row.sid);
            continue;
          }
          freshSessionIds.push(row.sid);
          const title: string = row.title.length > 0 ? row.title :
            (row.sid === curSid ? this.state.title : '');
          for (let k = 0; k < reqs.length; k++) {
            const item: PendingInboxItem | null = inboxItemFromOpenRequest(row.sid, title, reqs[k]);
            if (item !== null) {
              polledItems.push(item);
            }
          }
        } catch (err) {
          if (seq === this.inboxSeq) {
            failures++;
            failedNames.push(row.title.length > 0 ? row.title : row.sid);
          }
        }
      }
    };
    await Promise.all([worker(), worker(), worker(), worker()]);
    if (seq !== this.inboxSeq) {
      return;
    }
    if (attempts > 0 && failures === attempts) {
      // 全部会话都查不到（多半旧网关不支持 open_requests）：保留旧数据，仅报错
      this.inboxError = INBOX_ERROR_ALL_FAILED;
      this.inboxLoading = false;
      this.inboxInFlight = false;
      this.notifyInbox();
      return;
    }
    const merged: PendingInboxItem[] = mergeInboxItems(polledItems, this.localInboxItemsFromApprovals(),
      freshSessionIds);
    this.inboxItems = merged;
    this.inboxLastAt = Date.now();
    this.inboxError = failures > 0 ? partialInboxError(failedNames) : '';
    this.inboxLoading = false;
    this.inboxInFlight = false;
    this.notifyInbox();
    Prefs.saveInboxCache(this.hostId, this.hostProfile, merged).catch((): void => {
      // 缓存写失败不影响在线结果
    });
    const candidates: PendingInboxItem[] = newInboxItems(merged, priorIds);
    if (candidates.length > 0) {
      this.emitInboxDiscovered(candidates, this.viewAttached ? curSid : '');
    }
  }

  /** M12：当前斜杠命令目录副本（ChatView 用于本地过滤补全）。 */
  getSlashCatalog(): SlashCommand[] {
    return this.slashCatalog.slice(0);
  }

  private notifySlashCatalog(): void {
    for (let i = 0; i < this.listeners.length; i++) {
      const cb: (() => void) | undefined = this.listeners[i].onSlashCatalog;
      if (cb !== undefined) {
        cb();
      }
    }
  }

  currentSessionId(): string {
    return this.state.sessionId.length > 0 ? this.state.sessionId : this.state.storedSessionId;
  }

  private upsertPending(item: PendingNoticeItem): void {
    if (item.key.length === 0 || item.sessionId.length === 0) {
      return;
    }
    const next: PendingNoticeItem[] = upsertPendingItem(this.pendingItems, item);
    if (next.length !== this.pendingItems.length || next.length === 0 ||
      next[next.length - 1].key !== this.pendingItems[this.pendingItems.length - 1].key) {
      this.pendingItems = next;
      this.notifyPending();
    }
  }

  private dropPending(kind: string, sessionId: string, promptId: string, requestId: string): void {
    const next: PendingNoticeItem[] = removePendingItem(this.pendingItems, kind, sessionId, promptId, requestId);
    if (next.length !== this.pendingItems.length) {
      this.pendingItems = next;
      this.notifyPending();
    }
  }

  private findCard(key: string): ApprovalCard | null {
    for (let i = 0; i < this.state.approvals.length; i++) {
      if (this.state.approvals[i].key === key) {
        return this.state.approvals[i];
      }
    }
    return null;
  }

  /**
   * 应用级连接（P1-3）：Index 在启动/登录/切机/切 Profile/退出后调用。
   * 同一 host+profile 且连接仍在 → 不重启；host/profile 变化 → 重建连接。
   */
  async syncApp(hostId: string): Promise<void> {
    if (hostId.length === 0) {
      this.disconnectApp();
      return;
    }
    const seq: number = ++this.appSeq;
    const hosts: HostEntry[] = await Prefs.loadHosts();
    if (seq !== this.appSeq) {
      return;
    }
    let host: HostEntry | undefined = undefined;
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === hostId) {
        host = hosts[i];
        break;
      }
    }
    if (host === undefined) {
      this.stopInboxTimer();
      this.inboxSeq++;
      this.inboxInFlight = false;
      this.inboxLoading = false;
      this.inboxError = '';
      this.inboxItems = [];
      this.inboxLastAt = 0;
      this.notifyInbox();
      this.disconnectApp();
      this.state = setChatConnection(this.state, 'forbidden', '电脑不存在或已被删除');
      this.emit();
      return;
    }
    const profile: string = host.profile.length > 0 ? host.profile : 'default';
    const status: string = this.socket.currentStatus();
    if (this.active && this.hostId === hostId && this.hostProfile === profile && this.socketStarted &&
      status !== 'unauthorized' && status !== 'forbidden' && status !== 'idle') {
      return;
    }
    // M13：重启/切机先显缓存（按 host+profile），随后连接就绪即轮询
    this.stopInboxTimer();
    this.inboxSeq++;
    this.inboxInFlight = false;
    this.inboxLoading = false;
    this.inboxError = '';
    this.inboxLastAttemptAt = 0;
    this.inboxLastAt = 0;
    this.inboxItems = [];
    const cachedInbox: InboxCacheEntry | null = Prefs.loadInboxCache(hostId, profile);
    if (cachedInbox !== null) {
      this.inboxItems = cachedInbox.items;
      this.inboxLastAt = cachedInbox.at;
    }
    this.notifyInbox();
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (seq !== this.appSeq) {
      return;
    }
    if (cookie.length === 0) {
      this.socket.stop();
      this.socketStarted = false;
      this.active = true;
      this.hostId = hostId;
      this.hostProfile = profile;
      this.state = setChatConnection(this.state, 'unauthorized', '尚未登录，请先登录');
      this.emit();
      return;
    }
    this.socket.stop();
    this.active = true;
    this.hostId = hostId;
    this.hostProfile = profile;
    this.capabilities = {};
    this.socketStarted = true;
    this.socket.start(host.url, cookie, host.profile);
  }

  /** 停止应用级连接（退出登录 / 不存在当前电脑）。 */
  disconnectApp(): void {
    this.appSeq++;
    this.active = false;
    this.viewAttached = false;
    this.socketStarted = false;
    this.startSeq++;
    this.sendBusy = false;
    this.resuming = false;
    this.resumeQueued = false;
    this.restFetching = false;
    this.restFetchSessionId = '';
    this.clearAutoResumeTimer();
    this.lastAutoResumeTurn = '';
    this.lastAutoResumeAt = 0;
    this.slashCatalog = [];
    this.stopInboxTimer();
    this.inboxSeq++;
    this.inboxInFlight = false;
    this.inboxLoading = false;
    this.inboxError = '';
    this.inboxLastAttemptAt = 0;
    this.inboxLastAt = 0;
    this.inboxItems = [];
    this.notifyInbox();
    this.socket.stop();
  }

  /** 退出登录：停连接、清内存状态与全局待办（保留监听器供 NotificationCenter 继续工作）。 */
  resetForLogout(): void {
    this.disconnectApp();
    this.hostId = '';
    this.hostProfile = 'default';
    this.capabilities = {};
    this.pendingItems = [];
    this.state = createEmptyChatState('', '');
    this.emit();
    this.notifyPending();
  }

  /**
   * 进入会话页：绑定当前会话（重置会话状态 → 确保应用级连接 → ready 时 resume）。
   * 不关闭已有 WS；同一 host/profile 直接复用。
   */
  async attachSession(hostId: string, sessionId: string, title: string): Promise<void> {
    const seq: number = ++this.startSeq;
    this.viewAttached = true;
    this.sendBusy = false;
    this.resuming = false;
    this.resumeQueued = false;
    this.restFetching = false;
    this.restFetchSessionId = '';
    this.clearAutoResumeTimer();
    this.lastAutoResumeTurn = '';
    this.lastAutoResumeAt = 0;
    this.state = createEmptyChatState(sessionId, title);
    this.state.connection = 'connecting';
    this.state.connectionDetail = '正在获取票据…';
    this.emit();
    await this.syncApp(hostId);
    if (seq !== this.startSeq || !this.viewAttached) {
      return;
    }
    if (this.socket.isReady()) {
      this.loadSlashCatalog();
      this.resumeSession();
    }
  }

  /** 离开会话页：只解绑视图，保持应用级 WS 与全局待办/通知（P1-3）。 */
  detachSession(): void {
    this.viewAttached = false;
    this.startSeq++;
    this.sendBusy = false;
    this.resuming = false;
    this.resumeQueued = false;
    this.restFetching = false;
    this.restFetchSessionId = '';
    this.clearAutoResumeTimer();
    this.lastAutoResumeTurn = '';
    this.lastAutoResumeAt = 0;
    this.slashCatalog = [];
  }

  /** 兼容旧调用：进入会话页。 */
  start(hostId: string, sessionId: string, title: string): void {
    this.attachSession(hostId, sessionId, title);
  }

  /** 兼容旧调用：离开会话页（仅解绑，不关闭 WS）。 */
  stop(): void {
    this.detachSession();
  }

  private handleStatus(status: string, detail: string): void {
    if (!this.active) {
      return;
    }
    if (status === 'ready') {
      this.startInboxTimer();
    } else {
      this.stopInboxTimer();
    }
    this.state = setChatConnection(this.state, status, detail);
    this.emit();
  }

  private handleReady(): void {
    if (!this.active) {
      return;
    }
    if (this.viewAttached) {
      this.loadSlashCatalog();
    }
    if (this.viewAttached && this.currentSessionId().length > 0) {
      this.resumeSession();
    }
    // M13：重连就绪立即刷新跨会话待办 + 启动 30s 定时器
    this.refreshInbox(false);
    this.startInboxTimer();
  }

  private handleAuthFailed(status: string, detail: string): void {
    if (!this.active) {
      return;
    }
    this.socketStarted = false;
    this.state = setChatConnection(this.state, status, detail);
    this.emit();
  }

  private handleCookieUpdated(cookie: string): void {
    if (this.hostId.length === 0) {
      return;
    }
    Prefs.setCookie(this.hostId, cookie).catch((): void => {
      // 不打印 Cookie；写盘失败仅忽略（下次取票仍会用内存里的 cookie）
    });
  }

  private emitEventNoticeIfNeeded(type: string, sessionId: string, payload: ChatEventPayload, seq: number,
    sameSession: boolean): void {
    let kind: string = '';
    if (type === 'approval.request') {
      kind = 'approval';
    } else if (type === 'clarify.request') {
      kind = 'clarify';
    } else if (type === 'message.complete') {
      kind = 'done';
    } else {
      return;
    }
    const promptId: string = typeof payload.prompt_id === 'string' ? payload.prompt_id : '';
    let requestId: string = '';
    if (typeof payload.request_id === 'string' && payload.request_id.length > 0) {
      requestId = payload.request_id;
    } else if (typeof payload.id === 'string') {
      requestId = payload.id;
    }
    const resolvedSid: string = sessionId.length > 0 ? sessionId : this.activeSessionKey();
    if (resolvedSid.length === 0) {
      return;
    }
    let turnId: string = typeof payload.turn_id === 'string' ? payload.turn_id : '';
    if (kind === 'done' && turnId.length === 0 && sameSession) {
      turnId = this.state.currentTurnId;
    }
    const notice: ChatEventNotice = {
      eventType: type,
      approvalKind: kind,
      sessionId: resolvedSid,
      sessionTitle: sameSession ? this.state.title : '',
      promptId: promptId,
      requestId: requestId,
      turnId: turnId,
      seq: seq,
      hostId: this.hostId,
      profile: this.hostProfile,
      activeSessionId: this.viewAttached ? (sameSession ? resolvedSid : this.activeSessionKey()) : ''
    };
    this.emitChatNotice(notice);
  }

  private pendingDetailFromPayload(payload: ChatEventPayload): string {
    if (typeof payload.command === 'string' && payload.command.length > 0) {
      return payload.command;
    }
    if (typeof payload.description === 'string' && payload.description.length > 0) {
      return payload.description;
    }
    if (typeof payload.question === 'string' && payload.question.length > 0) {
      return payload.question;
    }
    if (typeof payload.tool_name === 'string' && payload.tool_name.length > 0) {
      return payload.tool_name;
    }
    return '';
  }

  private handleEvent(type: string, sessionId: string, payload: ChatEventPayload, seq: number): void {
    if (!this.active) {
      return;
    }
    const sameSession: boolean = this.viewAttached && (sessionId.length === 0 ||
      sessionId === this.state.sessionId || sessionId === this.state.storedSessionId);
    const resolvedSid: string = sessionId.length > 0 ? sessionId : this.activeSessionKey();
    if (type === 'approval.request' || type === 'clarify.request') {
      const kind: string = type === 'clarify.request' ? PENDING_KIND_CLARIFY : PENDING_KIND_APPROVAL;
      const promptId: string = typeof payload.prompt_id === 'string' ? payload.prompt_id : '';
      let requestId: string = '';
      if (typeof payload.request_id === 'string' && payload.request_id.length > 0) {
        requestId = payload.request_id;
      } else if (typeof payload.id === 'string') {
        requestId = payload.id;
      }
      if (resolvedSid.length > 0) {
        const item: PendingNoticeItem = {
          key: pendingKeyFor(kind, resolvedSid, promptId, requestId),
          kind: kind,
          sessionId: resolvedSid,
          sessionTitle: sameSession ? this.state.title : '',
          promptId: promptId,
          requestId: requestId,
          detail: this.pendingDetailFromPayload(payload),
          toolName: typeof payload.tool_name === 'string' ? payload.tool_name : '',
          hostId: this.hostId,
          profile: this.hostProfile,
          receivedAt: Date.now()
        };
        this.upsertPending(item);
      }
    } else if (type === 'approval.settled' || type === 'clarify.settled') {
      const pid: string = typeof payload.prompt_id === 'string' ? payload.prompt_id : '';
      const rid: string = typeof payload.request_id === 'string' ? payload.request_id : '';
      const id: string = typeof payload.id === 'string' ? payload.id : '';
      const sid: string = resolvedSid.length > 0 ? resolvedSid : '';
      if (sid.length > 0) {
        this.dropPending(PENDING_KIND_APPROVAL, sid, pid.length > 0 ? pid : id, rid);
        this.dropPending(PENDING_KIND_CLARIFY, sid, pid.length > 0 ? pid : id, rid);
      }
    } else if (type === 'approval.resolved' || type === 'approval.timeout' || type === 'approval.cancelled' ||
      type === 'request.cancel') {
      const pid: string = typeof payload.prompt_id === 'string' ? payload.prompt_id : '';
      const rid: string = typeof payload.request_id === 'string' ? payload.request_id : '';
      const id: string = typeof payload.id === 'string' ? payload.id : '';
      const sid: string = resolvedSid.length > 0 ? resolvedSid : '';
      if (sid.length > 0) {
        this.dropPending(PENDING_KIND_APPROVAL, sid, pid.length > 0 ? pid : id, rid.length > 0 ? rid : id);
        this.dropPending(PENDING_KIND_CLARIFY, sid, pid.length > 0 ? pid : id, rid.length > 0 ? rid : id);
      }
    }
    this.emitEventNoticeIfNeeded(type, sessionId, payload, seq, sameSession);
    if (sessionId.length > 0 && !sameSession) {
      return;
    }
    if (!this.viewAttached) {
      return;
    }
    const frame: ChatEventFrame = {
      type: type,
      sessionId: sessionId,
      payload: payload,
      seq: seq
    };
    const outcome: ReduceOutcome = reduceChatEvent(this.state, frame);
    this.state = outcome.state;
    this.emit();
    if (outcome.sessionsChanged) {
      this.notifySessionsChanged();
    }
    if (outcome.needsResume) {
      this.autoResumeForGap();
    }
  }

  /** gap 触发的自动 resume：同一 turn 10 秒内最多一次；被限频时在冷却结束后自动补一次。 */
  private autoResumeForGap(): void {
    const turnId: string = this.state.currentTurnId;
    const now: number = Date.now();
    if (shouldThrottleAutoResume(turnId, this.lastAutoResumeTurn, this.lastAutoResumeAt, now)) {
      const st: ChatState = cloneChatState(this.state);
      st.syncNotice = '自动同步过于频繁（同一回合 10 秒内最多一次），稍后自动重试…';
      this.state = st;
      this.emit();
      if (this.autoResumeTimer === -1) {
        const remain: number = AUTO_RESUME_COOLDOWN_MS - (now - this.lastAutoResumeAt);
        const wait: number = remain > 0 ? remain : AUTO_RESUME_COOLDOWN_MS;
        this.autoResumeTimer = setTimeout((): void => {
          this.autoResumeTimer = -1;
          if (!this.active || !this.socket.isReady()) {
            return;
          }
          this.lastAutoResumeTurn = this.state.currentTurnId;
          this.lastAutoResumeAt = Date.now();
          this.resumeSession();
        }, wait);
      }
      return;
    }
    this.clearAutoResumeTimer();
    this.lastAutoResumeTurn = turnId;
    this.lastAutoResumeAt = now;
    this.resumeSession();
  }

  private handleServerRequest(frame: ServerRequestFrame): void {
    if (!this.active) {
      return;
    }
    const sid: string = typeof frame.params.session_id === 'string' ? frame.params.session_id : '';
    const sameSession: boolean = this.viewAttached && (sid.length === 0 ||
      sid === this.state.sessionId || sid === this.state.storedSessionId);
    if (frame.method === 'approval' || frame.method === 'clarify') {
      const resolvedSid: string = sid.length > 0 ? sid : this.activeSessionKey();
      if (resolvedSid.length > 0) {
        const promptId: string = typeof frame.params.prompt_id === 'string' ? frame.params.prompt_id : '';
        const requestId: string = typeof frame.params.request_id === 'string' && frame.params.request_id.length > 0 ?
          frame.params.request_id : frame.id;
        const notice: ChatEventNotice = {
          eventType: 'server.request',
          approvalKind: frame.method === 'clarify' ? 'clarify' : 'approval',
          sessionId: resolvedSid,
          sessionTitle: sameSession ? this.state.title : '',
          promptId: promptId,
          requestId: requestId,
          turnId: '',
          seq: 0,
          hostId: this.hostId,
          profile: this.hostProfile,
          activeSessionId: this.viewAttached ? (sameSession ? resolvedSid : this.activeSessionKey()) : ''
        };
        this.emitChatNotice(notice);
        const kind: string = frame.method === 'clarify' ? PENDING_KIND_CLARIFY : PENDING_KIND_APPROVAL;
        let detail: string = '';
        if (typeof frame.params.command === 'string' && frame.params.command.length > 0) {
          detail = frame.params.command;
        } else if (typeof frame.params.description === 'string' && frame.params.description.length > 0) {
          detail = frame.params.description;
        } else if (typeof frame.params.question === 'string' && frame.params.question.length > 0) {
          detail = frame.params.question;
        }
        const item: PendingNoticeItem = {
          key: pendingKeyFor(kind, resolvedSid, promptId, requestId),
          kind: kind,
          sessionId: resolvedSid,
          sessionTitle: sameSession ? this.state.title : '',
          promptId: promptId,
          requestId: requestId,
          detail: detail,
          toolName: typeof frame.params.tool_name === 'string' ? frame.params.tool_name : '',
          hostId: this.hostId,
          profile: this.hostProfile,
          receivedAt: Date.now()
        };
        this.upsertPending(item);
      }
    }
    if (!sameSession) {
      // 非当前会话的服务端请求：已入全局待办并通知；不打断当前会话（重连后由 resume 快照兜底）
      return;
    }
    if (frame.method !== 'approval' && frame.method !== 'clarify') {
      this.socket.replyServerError(frame.id, -32601, 'method not supported');
      return;
    }
    const outcome: ReduceOutcome = reduceServerRequest(this.state, frame);
    this.state = outcome.state;
    this.emit();
    // 收到后立即告知后端已收到（开始超时计时）；失败不影响卡片展示
    const requestId: string = typeof frame.params.request_id === 'string' && frame.params.request_id.length > 0 ?
      frame.params.request_id : frame.id;
    const received: ApprovalReceivedParams = {
      session_id: this.state.sessionId,
      request_id: requestId
    };
    this.socket.rpc('approval.received', received, 10000).catch((): void => {
      // approval.received 失败不阻塞卡片
    });
  }

  /** session.resume 快照对齐；并发调用合并为一次追加。 */
  resumeSession(): void {
    if (!this.active || !this.viewAttached || !this.socket.isReady()) {
      return;
    }
    if (this.resuming) {
      this.resumeQueued = true;
      return;
    }
    this.resuming = true;
    const currentSeq: number = this.startSeq;
    const params: SessionResumeParams = {
      session_id: this.state.sessionId.length > 0 ? this.state.sessionId : this.state.storedSessionId
    };
    this.socket.rpc('session.resume', params, 15000).then((res: Record<string, Object>): void => {
      if (!this.active || !this.viewAttached || currentSeq !== this.startSeq) {
        return;
      }
      this.resuming = false;
      const snap: ResumeSnapshot = res as ResumeSnapshot;
      this.state = applyResumeSnapshot(this.state, snap);
      this.reconcilePendingFromState();
      this.emit();
      if (this.resumeQueued) {
        this.resumeQueued = false;
        this.resumeSession();
      } else if (snapshotNeedsRestHistory(snap)) {
        // M8：快照空/省略/条数少于 message_count → REST 首屏兜底（最新一页，失败显示重试不阻塞）
        this.fetchRestHistory(currentSeq, this.currentSessionId());
      }
    }).catch((err: Error): void => {
      if (!this.active || !this.viewAttached || currentSeq !== this.startSeq) {
        return;
      }
      this.resuming = false;
      const st: ChatState = cloneChatState(this.state);
      st.errorText = '会话同步失败：' + err.message + '（可点击重试）';
      st.syncNotice = '';
      st.gapPending = false;
      this.state = st;
      this.emit();
      if (this.resumeQueued) {
        this.resumeQueued = false;
        this.resumeSession();
      } else {
        // 协议 §4.7：session.resume 失败回退 REST 历史首屏（失败显示重试，不阻塞）
        this.fetchRestHistory(currentSeq, this.currentSessionId());
      }
    });
  }

  /** 加载更早一页（before_cursor=state.historyCursor）；加载中/无可加载时忽略。 */
  loadEarlierHistory(): void {
    const st: ChatState = this.state;
    if (!this.active || !this.viewAttached || st.historyLoading || !st.historyHasMore ||
      st.historyCursor.length === 0) {
      return;
    }
    this.fetchRestHistory(this.startSeq, this.currentSessionId(), st.historyCursor);
  }

  /** 历史加载失败后的重试：有上一页游标则重试更早一页，否则重试首屏。 */
  retryRestHistory(): void {
    const st: ChatState = this.state;
    if (!this.active || !this.viewAttached || st.historyLoading) {
      return;
    }
    const sid: string = this.currentSessionId();
    if (sid.length === 0) {
      return;
    }
    const cursor: string = st.historyCursor.length > 0 && st.historyHasMore ? st.historyCursor : '';
    this.fetchRestHistory(this.startSeq, sid, cursor);
  }

  private finishRestHistoryFailure(seq: number, target: string, message: string): void {
    if (!this.active || !this.viewAttached || seq !== this.startSeq || target !== this.currentSessionId()) {
      return;
    }
    this.state = failRestHistory(this.state, message);
    this.emit();
  }

  /**
   * M8 历史消息 REST（与 Android sessionMessages / applyRestHistory 对齐）：
   * GET /api/sessions/{id}/messages?limit=100&order=latest[&before_cursor=next_cursor]
   * - 真实网关不传 order 默认返回最早一页，必须显式 order=latest；profile 由 includeProfile 追加。
   * - 首屏（beforeCursor=''）或更早一页都前置合并去重（row_id/submission_id/文本指纹），
   *   已有消息保序，不打断流式/乐观消息。
   * - 失败写入 historyError 并保留游标供重试；不阻塞输入与流式。
   */
  private async fetchRestHistory(seq: number, sessionId: string, beforeCursor: string = ''): Promise<void> {
    const target: string = sessionId.length > 0 ? sessionId : this.currentSessionId();
    if (!this.active || !this.viewAttached || seq !== this.startSeq || target.length === 0) {
      return;
    }
    if (this.restFetching && this.restFetchSessionId === target) {
      return;
    }
    const cursor: string = beforeCursor.trim();
    this.restFetching = true;
    this.restFetchSessionId = target;
    this.state = startRestHistory(this.state);
    this.emit();
    try {
      const hosts: HostEntry[] = await Prefs.loadHosts();
      if (!this.active || !this.viewAttached || seq !== this.startSeq) {
        return;
      }
      let host: HostEntry | undefined = undefined;
      for (let i = 0; i < hosts.length; i++) {
        if (hosts[i].id === this.hostId) {
          host = hosts[i];
          break;
        }
      }
      if (host === undefined) {
        this.finishRestHistoryFailure(seq, target, '未找到当前电脑');
        return;
      }
      const cookie: string = await Prefs.getCookieAsync(host.id);
      if (!this.active || !this.viewAttached || seq !== this.startSeq) {
        return;
      }
      if (cookie.length === 0) {
        this.finishRestHistoryFailure(seq, target, '尚未登录，请重新登录');
        return;
      }
      const req: HubRequest = {
        origin: host.url,
        method: http.RequestMethod.GET,
        path: restMessagesPath(target, REST_HISTORY_PAGE_SIZE, cursor),
        profile: host.profile,
        cookie: cookie,
        connectTimeoutMs: 6000,
        readTimeoutMs: 15000,
        includeProfile: true
      };
      const res: HubResponse = await HubHttp.send(req);
      if (!this.active || !this.viewAttached || seq !== this.startSeq) {
        return;
      }
      if (!res.reached || res.status !== 200) {
        const msg: string = !res.reached ? describeNetworkError(res) : 'HTTP ' + res.status.toString();
        this.finishRestHistoryFailure(seq, target, msg);
        return;
      }
      if (res.cookies.length > 0) {
        const merged: string = mergeCookieHeader(cookie, res.cookies);
        if (merged !== cookie) {
          Prefs.setCookie(host.id, merged).catch((): void => {
          });
        }
      }
      const page = parseRestHistoryPage(res.body);
      if (target !== this.currentSessionId()) {
        return;
      }
      this.state = applyRestHistoryPage(this.state, page);
      if (cursor.length === 0 && this.state.errorText.startsWith('会话同步失败')) {
        this.state = clearChatError(this.state);
      }
      this.emit();
    } catch (err) {
      // 网络/解析异常：显示历史错误 + 重试，不阻塞当前会话
      this.finishRestHistoryFailure(seq, target, '加载历史消息失败');
    } finally {
      if (this.restFetchSessionId === target) {
        this.restFetching = false;
        this.restFetchSessionId = '';
      }
    }
  }

  /** 快照权威：当前会话的全局待办对齐为快照里的 approvals。 */
  private reconcilePendingFromState(): void {
    const sid: string = this.currentSessionId();
    if (sid.length === 0) {
      return;
    }
    let next: PendingNoticeItem[] = removePendingForSession(this.pendingItems, sid);
    for (let i = 0; i < this.state.approvals.length; i++) {
      const card: ApprovalCard = this.state.approvals[i];
      const kind: string = card.kind === 'clarify' ? PENDING_KIND_CLARIFY : PENDING_KIND_APPROVAL;
      const sidCard: string = card.sessionId.length > 0 ? card.sessionId : sid;
      const detail: string = card.command.length > 0 ? card.command :
        (card.description.length > 0 ? card.description : card.question);
      const item: PendingNoticeItem = {
        key: pendingKeyFor(kind, sidCard, card.promptId, card.requestId),
        kind: kind,
        sessionId: sidCard,
        sessionTitle: this.state.title,
        promptId: card.promptId,
        requestId: card.requestId,
        detail: detail,
        toolName: card.toolName,
        hostId: this.hostId,
        profile: this.hostProfile,
        receivedAt: card.createdAt > 0 ? card.createdAt : Date.now()
      };
      next = upsertPendingItem(next, item);
    }
    this.pendingItems = next;
    this.notifyPending();
  }

  retryResume(): void {
    if (!this.active || !this.viewAttached || !this.socket.isReady()) {
      return;
    }
    const st: ChatState = clearChatError(this.state);
    st.noticeText = '';
    st.errorText = '';
    this.state = st;
    this.emit();
    this.resumeSession();
  }

  /**
   * 发送消息：submission_id + 先落盘发件箱（pending）→ 乐观气泡 → prompt.submit。
   * - WS 回执（rpc resolve）后才删发件箱并清草稿；
   * - 断网/超时/回执不明 → unknown，不自动重试、不自动消失；
   * - 发件箱满 200 条时不丢旧项，拒绝新发送并提示。
   */
  sendPrompt(text: string, attachments?: OutboxAttachment[]): boolean {
    const content: string = text.trim();
    if (content.length === 0 || !this.active || !this.viewAttached) {
      return false;
    }
    if (this.state.sending || this.sendBusy) {
      return false;
    }
    if (!this.socket.isReady()) {
      const st: ChatState = cloneChatState(this.state);
      st.errorText = '尚未连接，暂时无法发送';
      this.state = st;
      this.emit();
      return false;
    }
    if (!this.state.hasLoaded) {
      const st: ChatState = cloneChatState(this.state);
      st.errorText = '会话正在同步，请稍候…';
      this.state = st;
      this.emit();
      return false;
    }
    const submissionId: string = 'sub_' + Date.now().toString(36) + '_' +
      Math.floor(Math.random() * 1679616).toString(36);
    const hostId: string = this.hostId;
    const profile: string = this.hostProfile.length > 0 ? this.hostProfile : 'default';
    const sessionId: string = this.state.sessionId.length > 0 ? this.state.sessionId : this.state.storedSessionId;
    const draftSessionId: string = this.state.storedSessionId.length > 0 ? this.state.storedSessionId : sessionId;
    const seq: number = this.startSeq;
    const item: OutboxItem = createOutboxItem(submissionId, hostId, profile, sessionId, content, Date.now(),
      attachments);
    this.sendBusy = true;
    this.persistAndSubmit(item, seq, draftSessionId);
    return true;
  }

  /**
   * WS file.attach（P1-1）：把上传的文件挂到会话，返回 ref_text；
   * 空/失败回退 path（发送仍可用 path 作为引用行；不阻断聊天流程）。
   */
  async attachFile(sessionId: string, path: string, name: string, stagedUpload: string = ''): Promise<string> {
    if (path.trim().length === 0) {
      return '';
    }
    if (!this.active || !this.socket.isReady() || sessionId.trim().length === 0) {
      return path;
    }
    try {
      const params = buildAttachParams(sessionId, path, name, stagedUpload);
      const res: Record<string, Object> = await this.socket.rpc('file.attach', params, 20000);
      const raw: Object | undefined = res['ref_text'];
      if (typeof raw === 'string' && raw.trim().length > 0) {
        return raw.trim();
      }
    } catch (err) {
      // file.attach 是 best-effort：失败回退 path
    }
    return path;
  }

  private async buildAttachmentsWithRefs(sessionId: string, attachments: OutboxAttachment[]): Promise<OutboxAttachment[]> {
    const out: OutboxAttachment[] = [];
    for (let i = 0; i < attachments.length; i++) {
      const a: OutboxAttachment = attachments[i];
      const copy: OutboxAttachment = {
        name: a.name,
        path: a.path,
        mime: a.mime
      };
      if (a.stagedUpload !== undefined) {
        copy.stagedUpload = a.stagedUpload;
      }
      const existingRef: string = a.ref !== undefined ? a.ref.trim() : '';
      if (existingRef.length > 0) {
        copy.ref = existingRef;
      } else {
        const ref: string = await this.attachFile(sessionId, a.path, a.name,
          a.stagedUpload !== undefined ? a.stagedUpload : '');
        copy.ref = ref.length > 0 ? ref : a.path;
      }
      out.push(copy);
    }
    return out;
  }

  private async submitPromptWithFallback(item: OutboxItem, params: PromptSubmitParams,
    sessionId: string): Promise<Record<string, Object>> {
    try {
      return await this.socket.rpc('prompt.submit', params, 120000);
    } catch (err) {
      const e: Error = err as Error;
      const code: number = rpcErrorCodeOf(e);
      if (item.attachments.length > 0 && shouldFallbackAttachments(code, e.message, item.attachments.length)) {
        // 真实网关只接受 image/audio/video 的 attachments；一次性回退为 file.attach ref 行文本
        const withRefs: OutboxAttachment[] = await this.buildAttachmentsWithRefs(sessionId, item.attachments);
        const clarifyBatch: boolean = this.capabilities.canonical_clarify_batch === true;
        const fb: PromptSubmitFallbackParams = planSubmitFallback(sessionId, item.submission_id, item.text,
          withRefs, clarifyBatch);
        const retryParams: PromptSubmitParams = {
          session_id: fb.session_id,
          text: fb.text,
          submission_id: fb.submission_id
        };
        if (fb.clarify_batch === true) {
          retryParams.clarify_batch = true;
        }
        return await this.socket.rpc('prompt.submit', retryParams, 120000);
      }
      throw e;
    }
  }

  private async persistAndSubmit(item: OutboxItem, seq: number, draftSessionId: string): Promise<void> {
    let appended: OutboxAppendResult;
    try {
      appended = await Prefs.appendOutbox(item.hostId, item.profile, item);
    } catch (err) {
      appended = { items: [], added: false, full: false };
    }
    if (!appended.added) {
      this.sendBusy = false;
      if (this.active && this.startSeq === seq) {
        const st: ChatState = cloneChatState(this.state);
        st.errorText = appended.full ? '发件箱已满（200 条），请先在待办中处理旧项' :
          '发送失败：无法写入本地发件箱';
        this.state = st;
        this.emit();
      }
      return;
    }
    if (this.active && this.startSeq === seq) {
      const promptAttachments: PromptAttachment[] = [];
      for (let i = 0; i < item.attachments.length; i++) {
        promptAttachments.push({ path: item.attachments[i].path, mime: item.attachments[i].mime });
      }
      this.state = applyOptimisticUserMessage(this.state, item.submission_id, item.text, promptAttachments);
      this.emit();
    }
    try {
      await Prefs.updateOutboxStatus(item.hostId, item.profile, item.submission_id, OUTBOX_SENDING);
    } catch (err) {
      // 状态写失败不阻断发送（回执不明时仍按 unknown 处理）
    }
    const params: PromptSubmitParams = {
      session_id: item.sessionId,
      text: item.text,
      submission_id: item.submission_id
    };
    if (item.attachments.length > 0) {
      const wire: PromptAttachment[] = [];
      for (let i = 0; i < item.attachments.length; i++) {
        wire.push({ path: item.attachments[i].path, mime: item.attachments[i].mime });
      }
      params.attachments = wire;
    }
    if (this.capabilities.canonical_clarify_batch === true) {
      params.clarify_batch = true;
    }
    this.submitPromptWithFallback(item, params, item.sessionId).then((res: Record<string, Object>): void => {
      // WS 回执到达：删发件箱 + 清草稿
      Prefs.removeOutbox(item.hostId, item.profile, item.submission_id).catch((): void => {
      });
      Prefs.clearDraft(item.hostId, item.profile, draftSessionId).catch((): void => {
      });
      if (draftSessionId !== item.sessionId) {
        Prefs.clearDraft(item.hostId, item.profile, item.sessionId).catch((): void => {
        });
      }
      this.sendBusy = false;
      if (!this.active || this.startSeq !== seq) {
        return;
      }
      this.state = applyPromptSubmitResult(this.state, item.submission_id, res as PromptSubmitResult);
      this.emit();
    }).catch((err: Error): void => {
      // P1-2：确定性拒绝（服务端 JSON-RPC error，code != 0）→ failed；传输/超时/回执不明 → unknown
      const code: number = rpcErrorCodeOf(err);
      const status: string = classifySubmitFailure(code, err.message);
      const failed: boolean = status === OUTBOX_FAILED;
      Prefs.updateOutboxStatus(item.hostId, item.profile, item.submission_id, status,
        err.message).catch((): void => {
      });
      this.sendBusy = false;
      if (!this.active || this.startSeq !== seq) {
        return;
      }
      const message: string = failed ?
        ('发送被服务器拒绝（已存入发件箱）：' + err.message) :
        ('发送失败（回执不明，已存入发件箱）：' + err.message);
      this.state = markSendFailed(this.state, item.submission_id, message, status);
      this.emit();
    });
  }

  private findMessageBySubmissionId(submissionId: string): ChatMessage | null {
    for (let i = this.state.messages.length - 1; i >= 0; i--) {
      const m: ChatMessage = this.state.messages[i];
      if (m.role === 'user' && m.submissionId === submissionId) {
        return m;
      }
    }
    return null;
  }

  private findOutboxItem(submissionId: string): OutboxItem | null {
    const profile: string = this.hostProfile.length > 0 ? this.hostProfile : 'default';
    const items: OutboxItem[] = Prefs.loadOutbox(this.hostId, profile);
    for (let i = 0; i < items.length; i++) {
      if (items[i].submission_id === submissionId) {
        return items[i];
      }
    }
    return null;
  }

  private attachmentsFromMessage(msg: ChatMessage): OutboxAttachment[] {
    const out: OutboxAttachment[] = [];
    if (msg.attachments !== undefined && msg.attachments !== null) {
      for (let i = 0; i < msg.attachments.length; i++) {
        const a: PromptAttachment = msg.attachments[i];
        out.push({
          name: basenameOfPath(a.path),
          path: a.path,
          mime: a.mime
        });
      }
    }
    return out;
  }

  /**
   * M8：失败/回执不明消息重试。
   * - 先 session.resume 对齐（若快照已有同 submission_id 则视为已送达，不重发）；
   * - 用原 submission_id + 原附件重发；UNKNOWN 必须 confirmed=true；
   * - 失败不改投其他会话；resume 失败则不发并保留失败态。
   */
  async retryFailedMessage(submissionId: string, confirmed: boolean): Promise<void> {
    if (submissionId.length === 0 || !this.active || !this.viewAttached) {
      return;
    }
    const msg: ChatMessage | null = this.findMessageBySubmissionId(submissionId);
    if (msg === null || msg.status !== 'failed') {
      return;
    }
    const outbox: OutboxItem | null = this.findOutboxItem(submissionId);
    let outboxStatus: string = outbox !== null ? outbox.status : msg.outboxStatus;
    if (outboxStatus.length === 0) {
      outboxStatus = OUTBOX_FAILED;
    }
    if (retryNeedsConfirm(outboxStatus) && !confirmed) {
      return;
    }
    if (this.sendBusy || this.state.sending) {
      const busyState: ChatState = cloneChatState(this.state);
      busyState.errorText = '正在发送中，请稍后再重试';
      this.state = busyState;
      this.emit();
      return;
    }
    if (!this.socket.isReady()) {
      const offline: ChatState = cloneChatState(this.state);
      offline.errorText = '尚未连接，无法重试；请联网后再试';
      this.state = offline;
      this.emit();
      return;
    }
    const sessionId: string = this.currentSessionId();
    if (sessionId.length === 0) {
      return;
    }
    const hostId: string = this.hostId;
    const profile: string = this.hostProfile.length > 0 ? this.hostProfile : 'default';
    const msgText: string = msg.text;
    this.sendBusy = true;
    this.state = markMessageSending(this.state, submissionId);
    this.emit();

    let resumed: boolean = false;
    try {
      const resumeParams: SessionResumeParams = { session_id: sessionId };
      const res: Record<string, Object> = await this.socket.rpc('session.resume', resumeParams, 15000);
      if (!this.active || !this.viewAttached) {
        this.sendBusy = false;
        return;
      }
      resumed = true;
      this.state = applyResumeSnapshot(this.state, res as ResumeSnapshot);
      this.reconcilePendingFromState();
      this.emit();
      const after: ChatMessage | null = this.findMessageBySubmissionId(submissionId);
      if (after !== null && after.status !== 'failed' && after.status !== 'sending') {
        // 快照里已有同一 submission_id：服务器已收到，不重复发送
        Prefs.removeOutbox(hostId, profile, submissionId).catch((): void => {
        });
        this.sendBusy = false;
        const doneState: ChatState = cloneChatState(this.state);
        doneState.sending = false;
        doneState.noticeText = '服务器已有这条消息，未重复发送';
        this.state = doneState;
        this.emit();
        return;
      }
      let item: OutboxItem = outbox !== null ? outbox :
        createOutboxItem(submissionId, hostId, profile, sessionId, msgText, Date.now(),
          this.attachmentsFromMessage(msg));
      if (item.sessionId.length === 0) {
        item.sessionId = sessionId;
      }
      try {
        await Prefs.updateOutboxStatus(hostId, profile, submissionId, OUTBOX_SENDING);
      } catch (err) {
        // 状态写失败不阻塞重发
      }
      const params: PromptSubmitParams = {
        session_id: item.sessionId.length > 0 ? item.sessionId : sessionId,
        text: item.text,
        submission_id: submissionId
      };
      if (item.attachments.length > 0) {
        const wire: PromptAttachment[] = [];
        for (let i = 0; i < item.attachments.length; i++) {
          wire.push({ path: item.attachments[i].path, mime: item.attachments[i].mime });
        }
        params.attachments = wire;
      }
      if (this.capabilities.canonical_clarify_batch === true) {
        params.clarify_batch = true;
      }
      const submitRes: Record<string, Object> = await this.submitPromptWithFallback(item, params, params.session_id);
      Prefs.removeOutbox(hostId, profile, submissionId).catch((): void => {
      });
      this.sendBusy = false;
      if (!this.active || !this.viewAttached) {
        return;
      }
      this.state = applyPromptSubmitResult(this.state, submissionId, submitRes as PromptSubmitResult);
      this.emit();
    } catch (err) {
      this.sendBusy = false;
      if (!this.active || !this.viewAttached) {
        return;
      }
      const e: Error = err as Error;
      if (!resumed) {
        // resume 失败：未重发，恢复失败态
        this.state = markSendFailed(this.state, submissionId,
          '重试前同步失败：' + e.message + '（未重发）', outboxStatus);
        this.emit();
        return;
      }
      const code: number = rpcErrorCodeOf(e);
      const status: string = classifySubmitFailure(code, e.message);
      const failed: boolean = status === OUTBOX_FAILED;
      Prefs.updateOutboxStatus(hostId, profile, submissionId, status, e.message).catch((): void => {
      });
      const message: string = failed ?
        ('重试被服务器拒绝：' + e.message) :
        ('重试失败（回执不明）：' + e.message);
      this.state = markSendFailed(this.state, submissionId, message, status);
      this.emit();
    }
  }

  /** M8：丢弃失败/回执不明的本地记录与乐观气泡（只删本机，不撤回服务器可能已收到的消息）。 */
  async discardFailedMessage(submissionId: string): Promise<void> {
    if (submissionId.length === 0 || !this.active) {
      return;
    }
    const msg: ChatMessage | null = this.findMessageBySubmissionId(submissionId);
    const outbox: OutboxItem | null = this.findOutboxItem(submissionId);
    if (msg === null && outbox === null) {
      return;
    }
    if (msg !== null && msg.status === 'sending') {
      return;
    }
    if (msg !== null && msg.status !== 'failed' && (outbox === null ||
      (outbox.status !== OUTBOX_FAILED && outbox.status !== OUTBOX_UNKNOWN))) {
      return;
    }
    const hostId: string = this.hostId;
    const profile: string = this.hostProfile.length > 0 ? this.hostProfile : 'default';
    try {
      await Prefs.removeOutbox(hostId, profile, submissionId);
    } catch (err) {
      // 删除失败仍保留消息，不谎报成功
      return;
    }
    if (!this.active) {
      return;
    }
    this.state = removeFailedMessage(this.state, submissionId);
    const st: ChatState = cloneChatState(this.state);
    st.noticeText = '已丢弃本机失败记录（不影响服务器上可能已收到的消息）';
    this.state = st;
    this.emit();
  }

  // ---------- M11：会话操作（session.mutate） ----------

  isMutateBusy(): boolean {
    return this.mutateBusy;
  }

  private emptyMutateView(): MutateResultView {
    return {
      revision: 0,
      hasRevision: false,
      branchChildId: '',
      rewoundCount: 0,
      compressPending: false,
      compressHeadline: ''
    };
  }

  private mutateOutcome(ok: boolean, operation: string, message: string, sessionId: string): MutateOutcome {
    return { ok: ok, operation: operation, message: message, sessionId: sessionId };
  }

  private mutateFail(operation: string, message: string): MutateOutcome {
    return this.mutateOutcome(false, operation, message, '');
  }

  /**
   * 每次改动前取 GET /api/sessions/{id}/mutation-snapshot 的 runtime_revision/runtime_generation；
   * 401/403/404 明确失败；网络/畸形/5xx 回退 session.resume 的 revision/execution_generation（Web 行为）。
   */
  private async fetchMutationFence(sessionId: string): Promise<FenceFetch> {
    const emptySnap: MutationSnapshot = {
      ok: false,
      exists: false,
      revision: 0,
      generation: 0,
      hasRevision: false,
      hasGeneration: false
    };
    const fallbackFence: Fence = resolveFence(emptySnap, this.state.revision, this.state.executionGeneration);
    const fallback: FenceFetch = { ok: true, fence: fallbackFence, error: '' };
    try {
      const hosts: HostEntry[] = await Prefs.loadHosts();
      let host: HostEntry | undefined = undefined;
      for (let i = 0; i < hosts.length; i++) {
        if (hosts[i].id === this.hostId) {
          host = hosts[i];
          break;
        }
      }
      if (host === undefined) {
        return { ok: false, fence: fallbackFence, error: '未找到当前电脑' };
      }
      const cookie: string = await Prefs.getCookieAsync(host.id);
      if (cookie.length === 0) {
        return { ok: false, fence: fallbackFence, error: '尚未登录，请重新登录' };
      }
      const req: HubRequest = {
        origin: host.url,
        method: http.RequestMethod.GET,
        path: mutationSnapshotPath(sessionId),
        profile: host.profile,
        cookie: cookie,
        connectTimeoutMs: 6000,
        readTimeoutMs: MUTATE_SNAPSHOT_READ_TIMEOUT_MS,
        includeProfile: true
      };
      const res: HubResponse = await HubHttp.send(req);
      if (res.cookies.length > 0) {
        const merged: string = mergeCookieHeader(cookie, res.cookies);
        if (merged !== cookie) {
          Prefs.setCookie(host.id, merged).catch((): void => {
          });
        }
      }
      if (!res.reached) {
        return fallback;
      }
      if (res.status === 401 || res.status === 403 || res.status === 404) {
        return { ok: false, fence: fallbackFence, error: snapshotErrorMessage(res.status, res.body) };
      }
      if (res.status !== 200) {
        return fallback;
      }
      const snap: MutationSnapshot = parseMutationSnapshot(res.body);
      if (snap.ok && !snap.exists) {
        return { ok: false, fence: fallbackFence, error: '会话不存在或已被删除' };
      }
      return { ok: true, fence: resolveFence(snap, this.state.revision, this.state.executionGeneration), error: '' };
    } catch (err) {
      return fallback;
    }
  }

  /** 统一执行 session.mutate：单飞（mutateBusy）+ 栅栏 + 超时 + 错误中文化；不抛异常。 */
  private async executeMutate(operation: string, payload: MutatePayload): Promise<MutateCall> {
    const view: MutateResultView = this.emptyMutateView();
    const sid: string = this.activeSessionKey();
    const blocked: string = operationBlockedReason(this.mutateBusy, this.socket.isReady(), sid.length > 0);
    if (blocked.length > 0) {
      return { ok: false, view: view, message: blocked, sessionId: sid };
    }
    if (!this.active || !this.viewAttached) {
      return { ok: false, view: view, message: '会话页面未就绪，请稍后重试', sessionId: sid };
    }
    this.mutateBusy = true;
    try {
      const fenceRes: FenceFetch = await this.fetchMutationFence(sid);
      if (!fenceRes.ok) {
        return { ok: false, view: view, message: fenceRes.error, sessionId: sid };
      }
      const params = buildMutateParams(sid, newMutateRequestId(), fenceRes.fence, operation, payload);
      const res: Record<string, Object> = await this.socket.rpc('session.mutate', params,
        timeoutForOperation(operation));
      const parsed: MutateResultView = parseMutateResult(operation, res, sid);
      return { ok: true, view: parsed, message: '', sessionId: sid };
    } catch (err) {
      const e: Error = err as Error;
      const code: number = rpcErrorCodeOf(e);
      const message: string = mutateErrorMessage(operation, code, e.message !== undefined ? e.message : '');
      return { ok: false, view: view, message: message, sessionId: sid };
    } finally {
      this.mutateBusy = false;
    }
  }

  private applyMutateRevision(view: MutateResultView): void {
    if (!view.hasRevision) {
      return;
    }
    const st: ChatState = cloneChatState(this.state);
    st.revision = view.revision;
    this.state = st;
    this.emit();
  }

  /** 压缩上下文（payload {focus?}，180s 超时）；完成后 resume 刷新。 */
  async compressContext(focus: string = ''): Promise<MutateOutcome> {
    const r: MutateCall = await this.executeMutate(OP_COMPRESS, compressPayload(focus));
    if (!r.ok) {
      return this.mutateFail(OP_COMPRESS, r.message);
    }
    this.applyMutateRevision(r.view);
    const message: string = compressSuccessMessage(r.view);
    this.resumeSession();
    return this.mutateOutcome(true, OP_COMPRESS, message, r.sessionId);
  }

  /** 分叉会话（payload {}，30s 超时）；成功返回新会话 id（由调用方打开新会话）。 */
  async branchSession(): Promise<MutateOutcome> {
    const r: MutateCall = await this.executeMutate(OP_BRANCH, branchPayload());
    if (!r.ok) {
      return this.mutateFail(OP_BRANCH, r.message);
    }
    if (r.view.branchChildId.length === 0) {
      return this.mutateFail(OP_BRANCH, '分叉失败：没有返回新会话');
    }
    this.applyMutateRevision(r.view);
    this.notifySessionsChanged();
    return this.mutateOutcome(true, OP_BRANCH, '已分叉为新会话', r.view.branchChildId);
  }

  /** 回退到指定用户提问（payload {target_message_id: row_id}，30s 超时）；完成后 resume 刷新。 */
  async rewindTo(rowId: number): Promise<MutateOutcome> {
    if (!Number.isFinite(rowId) || rowId <= 0) {
      return this.mutateFail(OP_REWIND, '请选择要回退的提问');
    }
    const row: number = Math.floor(rowId);
    const blocked: string = rewindBlockedReason(this.state.running || this.state.sending, this.socket.isReady());
    if (blocked.length > 0) {
      return this.mutateFail(OP_REWIND, blocked);
    }
    let found: boolean = false;
    for (let i = 0; i < this.state.messages.length; i++) {
      const m: ChatMessage = this.state.messages[i];
      if (m.role === 'user' && m.rowId === row) {
        found = true;
        break;
      }
    }
    if (!found) {
      return this.mutateFail(OP_REWIND, '该提问不在当前会话中，请刷新会话后重试');
    }
    const r: MutateCall = await this.executeMutate(OP_REWIND, rewindPayload(row));
    if (!r.ok) {
      return this.mutateFail(OP_REWIND, r.message);
    }
    this.applyMutateRevision(r.view);
    const message: string = mutateSuccessMessage(OP_REWIND, r.view, '', '');
    this.resumeSession();
    return this.mutateOutcome(true, OP_REWIND, message, r.sessionId);
  }

  /** 切换当前会话模型（payload {model, provider?}，20s 超时）；成功后更新 state.model 并 resume 刷新。 */
  async setSessionModel(model: string, provider: string = ''): Promise<MutateOutcome> {
    const m: string = typeof model === 'string' ? model.trim() : '';
    if (m.length === 0) {
      return this.mutateFail(OP_MODEL, '请选择模型');
    }
    const r: MutateCall = await this.executeMutate(OP_MODEL, modelPayload(m, provider));
    if (!r.ok) {
      return this.mutateFail(OP_MODEL, r.message);
    }
    const st: ChatState = cloneChatState(this.state);
    st.model = m;
    if (r.view.hasRevision) {
      st.revision = r.view.revision;
    }
    this.state = st;
    this.emit();
    this.resumeSession();
    return this.mutateOutcome(true, OP_MODEL, mutateSuccessMessage(OP_MODEL, r.view, m, ''), r.sessionId);
  }

  /** 设置会话思考强度（payload {effort: string|null}，20s 超时）；成功后更新 state.reasoningEffort 并 resume 刷新。 */
  async setSessionReasoning(effort: string): Promise<MutateOutcome> {
    const e: string = typeof effort === 'string' ? effort.trim().toLowerCase() : '';
    const r: MutateCall = await this.executeMutate(OP_REASONING, reasoningPayload(e));
    if (!r.ok) {
      return this.mutateFail(OP_REASONING, r.message);
    }
    const st: ChatState = cloneChatState(this.state);
    st.reasoningEffort = e;
    if (r.view.hasRevision) {
      st.revision = r.view.revision;
    }
    this.state = st;
    this.emit();
    this.resumeSession();
    return this.mutateOutcome(true, OP_REASONING, mutateSuccessMessage(OP_REASONING, r.view, '', e), r.sessionId);
  }

  /** GET /api/model/options（REST，带 Cookie/profile）；失败返回中文 error，不抛异常。 */
  async fetchModelOptions(): Promise<ModelOptionsResult> {
    const out: ModelOptionsResult = {
      ok: false,
      options: [],
      reasoningEfforts: DEFAULT_REASONING_EFFORTS.slice(),
      error: ''
    };
    try {
      const hosts: HostEntry[] = await Prefs.loadHosts();
      let host: HostEntry | undefined = undefined;
      for (let i = 0; i < hosts.length; i++) {
        if (hosts[i].id === this.hostId) {
          host = hosts[i];
          break;
        }
      }
      if (host === undefined) {
        out.error = '未找到当前电脑';
        return out;
      }
      const cookie: string = await Prefs.getCookieAsync(host.id);
      if (cookie.length === 0) {
        out.error = '尚未登录，请重新登录';
        return out;
      }
      const req: HubRequest = {
        origin: host.url,
        method: http.RequestMethod.GET,
        path: modelOptionsPath(),
        profile: host.profile,
        cookie: cookie,
        connectTimeoutMs: 6000,
        readTimeoutMs: MODEL_OPTIONS_READ_TIMEOUT_MS,
        includeProfile: true
      };
      const res: HubResponse = await HubHttp.send(req);
      if (res.cookies.length > 0) {
        const merged: string = mergeCookieHeader(cookie, res.cookies);
        if (merged !== cookie) {
          Prefs.setCookie(host.id, merged).catch((): void => {
          });
        }
      }
      if (!res.reached) {
        out.error = '连不上这台电脑：' + describeNetworkError(res);
        return out;
      }
      if (res.status !== 200) {
        out.error = modelOptionsErrorMessage(res.status, res.body);
        return out;
      }
      const parsed: ModelOptionsResult = parseModelOptions(res.body);
      if (!parsed.ok) {
        out.error = parsed.error.length > 0 ? parsed.error : '模型列表解析失败';
        return out;
      }
      return parsed;
    } catch (err) {
      out.error = '读取模型列表失败，请稍后重试';
      return out;
    }
  }

  /** 停止当前回合：session.interrupt {session_id, execution_generation}。 */
  interruptTurn(): void {
    if (!this.active || !this.socket.isReady() || this.state.stopping) {
      return;
    }
    this.state = cloneChatState(this.state);
    this.state.stopping = true;
    this.emit();
    const params: SessionInterruptParams = {
      session_id: this.state.sessionId,
      execution_generation: this.state.executionGeneration
    };
    this.socket.rpc('session.interrupt', params, 15000).then((res: Record<string, Object>): void => {
      if (!this.active) {
        return;
      }
      const status: string = typeof res['status'] === 'string' ? res['status'] : '';
      this.state = applyInterruptResult(this.state, status);
      this.emit();
    }).catch((err: Error): void => {
      if (!this.active) {
        return;
      }
      const st: ChatState = cloneChatState(this.state);
      st.stopping = false;
      st.errorText = '停止失败：' + err.message;
      this.state = st;
      this.emit();
    });
  }

  // ---------- M12：斜杠命令（目录 + 执行） ----------

  /** 进入聊天拉取命令目录（commands.catalog，12s）；失败静默、不覆盖已有目录。 */
  private loadSlashCatalog(): void {
    if (!this.active || !this.socket.isReady()) {
      return;
    }
    const seq: number = this.startSeq;
    const sid: string = this.state.sessionId.length > 0 ? this.state.sessionId : this.state.storedSessionId;
    const params: CommandCatalogParams = buildCatalogParams(sid);
    this.socket.rpc('commands.catalog', params, CATALOG_RPC_TIMEOUT_MS).then((res: Record<string, Object>): void => {
      if (!this.active || seq !== this.startSeq) {
        return;
      }
      const list: SlashCommand[] = parseCommandCatalog(res);
      if (list.length > 0) {
        this.slashCatalog = list;
        this.notifySlashCatalog();
      }
    }).catch((): void => {
      // 拉取失败静默：补全不出现，不影响普通输入与发送
    });
  }

  private slashOutcome(kind: string, text: string = '', sessionId: string = '',
    title: string = ''): SlashOutcome {
    return { kind: kind, text: text, sessionId: sessionId, title: title };
  }

  private setSlashError(message: string): void {
    if (!this.active) {
      return;
    }
    const st: ChatState = cloneChatState(this.state);
    st.errorText = message;
    this.state = st;
    this.emit();
  }

  private setSlashNotice(message: string): void {
    if (!this.active) {
      return;
    }
    const st: ChatState = cloneChatState(this.state);
    st.errorText = '';
    st.noticeText = message;
    this.state = st;
    this.emit();
  }

  private pushLocalAssistant(text: string): void {
    this.state = appendLocalAssistantMessage(this.state, text);
    this.emit();
  }

  /**
   * 执行斜杠命令（来自 ChatView 发送 / 开头且无换行且无附件的输入）：
   * - /new → session.create + 迁移 __new__ 草稿 → 返回 open 由页面跳转
   * - /stop → 现有 session.interrupt
   * - /compress /compact → M11 compressContext（focus=arg）
   * - 其它 → command.dispatch（20s）：alias 再派一次 / prefill 回填 / send|skill 走现有 sendPrompt /
   *   output|notice 作为本地 assistant 消息 / exec|plugin 无输出提示 / noop 与未知错误回退普通发送。
   * 失败写入 state.errorText（与现有发送错误 banner 同一路径），不抛异常。
   */
  async runSlash(text: string): Promise<SlashOutcome> {
    const input: SlashInput = parseSlashInput(text);
    if (!input.matched) {
      return this.slashOutcome(SLASH_OUTCOME_FALLBACK);
    }
    const kind: string = classifySlashCommand(input.name);
    if (kind === SLASH_LOCAL_NEW) {
      return await this.slashNewSession();
    }
    if (kind === SLASH_LOCAL_STOP) {
      this.interruptTurn();
      return this.slashOutcome(SLASH_OUTCOME_HANDLED);
    }
    if (kind === SLASH_LOCAL_COMPRESS) {
      const r: MutateOutcome = await this.compressContext(input.arg);
      if (!r.ok) {
        this.setSlashError(r.message);
        return this.slashOutcome(SLASH_OUTCOME_ERROR, r.message);
      }
      this.setSlashNotice(r.message);
      return this.slashOutcome(SLASH_OUTCOME_HANDLED);
    }
    if (kind === SLASH_LOCAL_DISPATCH) {
      return await this.slashDispatch(input.name, input.arg);
    }
    return this.slashOutcome(SLASH_OUTCOME_FALLBACK);
  }

  private async slashNewSession(): Promise<SlashOutcome> {
    try {
      const hosts: HostEntry[] = await Prefs.loadHosts();
      let host: HostEntry | undefined = undefined;
      for (let i = 0; i < hosts.length; i++) {
        if (hosts[i].id === this.hostId) {
          host = hosts[i];
          break;
        }
      }
      if (host === undefined) {
        const msg: string = '未找到当前电脑，无法新建会话';
        this.setSlashError(msg);
        return this.slashOutcome(SLASH_OUTCOME_ERROR, msg);
      }
      const outcome: SessionCreateOutcome = await createSessionForHost(host);
      if (!outcome.ok) {
        const msg: string = outcome.errorText.length > 0 ? outcome.errorText : '创建会话失败';
        this.setSlashError(msg);
        return this.slashOutcome(SLASH_OUTCOME_ERROR, msg);
      }
      const profile: string = host.profile.length > 0 ? host.profile : 'default';
      await migrateNewSessionDraft(host.id, profile, outcome.sessionId);
      return this.slashOutcome(SLASH_OUTCOME_OPEN, '', outcome.sessionId, '新会话');
    } catch (err) {
      const e: Error = err as Error;
      const msg: string = '创建会话失败：' + (e.message !== undefined ? e.message : '未知错误');
      this.setSlashError(msg);
      return this.slashOutcome(SLASH_OUTCOME_ERROR, msg);
    }
  }

  private async slashDispatch(name: string, arg: string): Promise<SlashOutcome> {
    if (!this.active || !this.socket.isReady()) {
      return this.slashOutcome(SLASH_OUTCOME_FALLBACK);
    }
    const sid: string = this.activeSessionKey();
    const profile: string = this.hostProfile.length > 0 ? this.hostProfile : 'default';
    const seq: number = this.startSeq;
    try {
      const params: CommandDispatchParams = buildDispatchParams(name, arg, sid, profile);
      let res: Record<string, Object> = await this.socket.rpc('command.dispatch', params,
        DISPATCH_RPC_TIMEOUT_MS);
      let plan: CommandDispatchPlan = planCommandDispatch(res);
      if (plan.kind === DISPATCH_KIND_ALIAS) {
        // alias 只重派一次（与 Web 一致）；再遇 alias 按 noop 回退
        const aliasParams: CommandDispatchParams = buildDispatchParams(plan.target, arg, sid, profile);
        res = await this.socket.rpc('command.dispatch', aliasParams, DISPATCH_RPC_TIMEOUT_MS);
        plan = planCommandDispatch(res);
      }
      if (!this.active || seq !== this.startSeq) {
        return this.slashOutcome(SLASH_OUTCOME_KEEP);
      }
      if (plan.kind === DISPATCH_KIND_ALIAS || plan.kind === DISPATCH_KIND_NOOP) {
        return this.slashOutcome(SLASH_OUTCOME_FALLBACK);
      }
      if (plan.kind === DISPATCH_KIND_PREFILL) {
        return this.slashOutcome(SLASH_OUTCOME_PREFILL, plan.text);
      }
      if (plan.kind === DISPATCH_KIND_SEND) {
        const accepted: boolean = this.sendPrompt(plan.text);
        return this.slashOutcome(accepted ? SLASH_OUTCOME_SENT : SLASH_OUTCOME_KEEP);
      }
      if (plan.kind === DISPATCH_KIND_OUTPUT || plan.kind === DISPATCH_KIND_UNSUPPORTED) {
        this.pushLocalAssistant(plan.text);
        return this.slashOutcome(SLASH_OUTCOME_HANDLED);
      }
      return this.slashOutcome(SLASH_OUTCOME_FALLBACK);
    } catch (err) {
      const e: Error = err as Error;
      const raw: string = e.message !== undefined ? e.message : '';
      const code: number = rpcErrorCodeOf(e);
      if (isDispatchFallbackError(code, raw)) {
        return this.slashOutcome(SLASH_OUTCOME_FALLBACK);
      }
      const msg: string = dispatchErrorMessage(code, raw);
      this.setSlashError(msg);
      return this.slashOutcome(SLASH_OUTCOME_ERROR, msg);
    }
  }

  /** 收起卡片并同步移除全局待办中的对应项。 */
  private settleCardApproval(card: ApprovalCard, sessionId: string): void {
    this.state = settleApproval(this.state, card.promptId, card.requestId);
    const kind: string = card.kind === 'clarify' ? PENDING_KIND_CLARIFY : PENDING_KIND_APPROVAL;
    const sid: string = sessionId.length > 0 ? sessionId :
      (card.sessionId.length > 0 ? card.sessionId : this.currentSessionId());
    this.dropPending(kind, sid, card.promptId, card.requestId);
  }

  /** 审批：形态 A 事件 → approval.respond；形态 B → 同 id 回 result；成功才收起。 */
  answerApproval(cardKey: string, choice: string): void {
    const card: ApprovalCard | null = this.findCard(cardKey);
    if (card === null || card.submitting || !this.active) {
      return;
    }
    const sessionId: string = card.sessionId.length > 0 ? card.sessionId : this.state.sessionId;
    this.state = updateCardState(this.state, cardKey, true, '');
    this.emit();

    if (card.form === FORM_SERVER) {
      const reply: ApprovalReplyResult = { choice: choice };
      this.socket.replyServer(card.rpcId, reply).then((ok: boolean): void => {
        if (!this.active) {
          return;
        }
        if (ok) {
          this.settleCardApproval(card, sessionId);
        } else {
          this.state = updateCardState(this.state, cardKey, false, '应答发送失败，请重试');
        }
        this.emit();
      }).catch((err: Error): void => {
        if (!this.active) {
          return;
        }
        this.state = updateCardState(this.state, cardKey, false, '应答失败：' + err.message);
        this.emit();
      });
      return;
    }

    const params: ApprovalRespondParams = {
      session_id: sessionId,
      choice: choice
    };
    if (card.form === FORM_EVENT) {
      params.execution_generation = card.executionGeneration > 0 ? card.executionGeneration : this.state.executionGeneration;
      params.prompt_id = card.promptId;
    } else {
      params.request_id = card.requestId;
      params.all = false;
    }
    this.socket.rpc('approval.respond', params, 30000).then((res: Record<string, Object>): void => {
      if (!this.active) {
        return;
      }
      const resolvedRaw: Object | undefined = res['resolved'];
      const resolved: number = typeof resolvedRaw === 'number' ? resolvedRaw : 1;
      if (resolved <= 0) {
        this.state = updateCardState(this.state, cardKey, false, '未被接受（resolved=0），请稍后重试');
        this.emit();
        return;
      }
      this.settleCardApproval(card, sessionId);
      this.emit();
    }).catch((err: Error): void => {
      if (!this.active) {
        return;
      }
      this.state = updateCardState(this.state, cardKey, false, '提交失败：' + err.message + '（卡片保留，可重试）');
      this.emit();
    });
  }

  private clarifyResultOk(res: Record<string, Object>): boolean {
    const raw: Object | undefined = res['status'];
    if (raw === undefined || typeof raw !== 'string') {
      return true;
    }
    return raw === 'resolved' || raw === 'already_resolved';
  }

  /** 澄清：单题直接 answer；多题逐题带 qid 提交；失败保留卡片。 */
  answerClarify(cardKey: string): void {
    const card: ApprovalCard | null = this.findCard(cardKey);
    if (card === null || card.submitting || !this.active) {
      return;
    }
    if (card.questions.length === 0) {
      this.state = updateCardState(this.state, cardKey, false, '没有可回答的问题');
      this.emit();
      return;
    }
    const validation: string = clarifyValidationError(card);
    if (validation.length > 0) {
      this.state = updateCardState(this.state, cardKey, false, validation);
      this.emit();
      return;
    }
    this.state = updateCardState(this.state, cardKey, true, '');
    this.emit();

    if (card.form === FORM_SERVER) {
      const reply: ClarifyReplyResult = {
        answers: clarifyAnswersForServer(card),
        outcome: 'submitted'
      };
      this.socket.replyServer(card.rpcId, reply).then((ok: boolean): void => {
        if (!this.active) {
          return;
        }
        if (ok) {
          this.settleCardApproval(card, card.sessionId);
        } else {
          this.state = updateCardState(this.state, cardKey, false, '应答发送失败，请重试');
        }
        this.emit();
      }).catch((err: Error): void => {
        if (!this.active) {
          return;
        }
        this.state = updateCardState(this.state, cardKey, false, '应答失败：' + err.message);
        this.emit();
      });
      return;
    }

    if (card.form !== FORM_EVENT) {
      this.state = updateCardState(this.state, cardKey, false,
        '该澄清事件缺少 prompt_id，当前无法回答（保留卡片）');
      this.emit();
      return;
    }
    this.submitClarifyEvent(cardKey, card);
  }

  private async submitClarifyEvent(cardKey: string, card: ApprovalCard): Promise<void> {
    const sessionId: string = card.sessionId.length > 0 ? card.sessionId : this.state.sessionId;
    const generation: number = card.executionGeneration > 0 ? card.executionGeneration : this.state.executionGeneration;
    let ok: boolean = true;
    let errMsg: string = '';
    if (card.questions.length === 1) {
      const q = card.questions[0];
      const params: ClarifyRespondParams = {
        session_id: sessionId,
        execution_generation: generation,
        prompt_id: card.promptId,
        answer: clarifyAnswerForQuestion(q)
      };
      try {
        const res: Record<string, Object> = await this.socket.rpc('clarify.respond', params, 30000);
        if (!this.clarifyResultOk(res)) {
          ok = false;
          errMsg = '服务端未接受回答';
        }
      } catch (err) {
        ok = false;
        errMsg = (err as Error).message;
      }
    } else {
      for (let i = 0; i < card.questions.length; i++) {
        const q = card.questions[i];
        const params: ClarifyRespondParams = {
          session_id: sessionId,
          execution_generation: generation,
          prompt_id: card.promptId,
          qid: q.qid,
          answer: clarifyAnswerForQuestion(q)
        };
        try {
          const res: Record<string, Object> = await this.socket.rpc('clarify.respond', params, 30000);
          const rawStatus: Object | undefined = res['status'];
          const status: string = typeof rawStatus === 'string' ? rawStatus : '';
          if (status === 'already_resolved') {
            break;
          }
          if (!this.clarifyResultOk(res)) {
            ok = false;
            errMsg = '服务端未接受第 ' + (i + 1).toString() + ' 题的回答';
            break;
          }
        } catch (err) {
          ok = false;
          errMsg = (err as Error).message;
          break;
        }
      }
    }
    if (!this.active) {
      return;
    }
    if (ok) {
      this.settleCardApproval(card, sessionId);
    } else {
      this.state = updateCardState(this.state, cardKey, false,
        '提交失败：' + errMsg + '（卡片保留，可重试）');
    }
    this.emit();
  }

  toggleClarifyChoice(cardKey: string, qid: string, choice: string): void {
    this.state = toggleClarifyChoice(this.state, cardKey, qid, choice);
    this.emit();
  }

  skipClarifyQuestion(cardKey: string, qid: string, skipped: boolean): void {
    this.state = skipClarifyQuestion(this.state, cardKey, qid, skipped);
    this.emit();
  }

  setClarifyFreeText(cardKey: string, qid: string, text: string): void {
    this.state = setClarifyFreeText(this.state, cardKey, qid, text);
    this.emit();
  }

  toggleReasoning(messageId: string): void {
    this.state = toggleMessageReasoning(this.state, messageId);
    this.emit();
  }

  toggleTools(messageId: string): void {
    this.state = toggleMessageTools(this.state, messageId);
    this.emit();
  }

  dismissError(): void {
    this.state = clearChatError(this.state);
    this.emit();
  }

  dismissNotice(): void {
    this.state = clearChatNotice(this.state);
    this.emit();
  }
}

/** 模块级单例：页面不持有长连接对象。 */
export const chatStore: ChatStore = new ChatStore();
