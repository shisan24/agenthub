/**
 * M2 对话纯函数 reducer（无 IO、无系统 Kit、可在 Node 下跑本地测试）。
 *
 * 覆盖：
 *  - message.start / delta / interim / complete（(turn_id, segment, offset) 去重、text:null 边界、gap → needsResume）
 *  - reasoning.delta / thinking.delta / reasoning.available
 *  - tool.start / tool.progress / tool.generating / tool.complete / tool.failed
 *  - error / turn.error / notice / session.title / session.usage / sessions.changed
 *  - approval.request / clarify.request（形态 A）与 approval.pending（事件形态）
 *  - approval.settled / clarify.settled / approval.cancelled / approval.resolved / approval.timeout / request.cancel
 *  - session.resume 快照映射（消息 / prompts / open_requests / 代次 / last_sequence）
 *  - 乐观用户气泡、prompt.submit 结果、发送失败、interrupt 结果
 *
 * 约定：offset 与文本长度都按 JS string.length（UTF-16 code unit）计算，与协议一致。
 */

import {
  ApprovalCard,
  ApprovalPendingWire,
  ChatEventPayload,
  ChatMessage,
  ChatState,
  ChatToolItem,
  ClarifyQuestion,
  ClarifyQuestionWire,
  KIND_APPROVAL,
  KIND_CLARIFY,
  PromptAttachment,
  ROLE_ASSISTANT,
  ROLE_USER,
  RestHistoryMessage,
  RestHistoryPage,
  ResumeSnapshot,
  SegmentCursor,
  ServerRequestFrame,
  ServerRequestParams,
  SnapshotMessage,
  SnapshotMessagePart,
  SnapshotOpenRequest,
  SnapshotPromptWire,
  TOOL_DONE,
  TOOL_ERROR,
  TOOL_GENERATING,
  TOOL_RUNNING,
  PromptSubmitResult,
  FORM_EVENT,
  FORM_EVENT_REQUEST,
  FORM_SERVER
} from '../model/ChatModels';

export interface ChatEventFrame {
  type: string;
  sessionId: string;
  payload: ChatEventPayload;
  seq: number;
}

export interface ReduceOutcome {
  state: ChatState;
  needsResume: boolean;
  sessionsChanged: boolean;
  approvalChanged: boolean;
  titleChanged: boolean;
}

function str(v: string | null | undefined): string {
  return typeof v === 'string' ? v : '';
}

function num(v: number | null | undefined, fallback: number): number {
  if (typeof v === 'number' && !Number.isNaN(v)) {
    return v;
  }
  return fallback;
}

function strArray(v: string[] | null | undefined): string[] {
  const out: string[] = [];
  if (v === undefined || v === null) {
    return out;
  }
  for (let i = 0; i < v.length; i++) {
    if (typeof v[i] === 'string') {
      out.push(v[i]);
    }
  }
  return out;
}

function hasString(arr: string[], value: string): boolean {
  for (let i = 0; i < arr.length; i++) {
    if (arr[i] === value) {
      return true;
    }
  }
  return false;
}

function addUnique(arr: string[], value: string): void {
  if (value.length > 0 && !hasString(arr, value)) {
    arr.push(value);
  }
}

function cloneQuestion(q: ClarifyQuestion): ClarifyQuestion {
  return {
    qid: q.qid,
    question: q.question,
    choices: q.choices.slice(),
    multiSelect: q.multiSelect,
    required: q.required === true,
    skipped: q.skipped === true,
    selected: q.selected.slice(),
    freeText: q.freeText
  };
}

function cloneTool(t: ChatToolItem): ChatToolItem {
  return {
    toolId: t.toolId,
    name: t.name,
    argsText: t.argsText,
    summary: t.summary,
    status: t.status,
    durationS: t.durationS
  };
}

function cloneMessage(m: ChatMessage): ChatMessage {
  const tools: ChatToolItem[] = [];
  for (let i = 0; i < m.tools.length; i++) {
    tools.push(cloneTool(m.tools[i]));
  }
  const attachments: PromptAttachment[] = [];
  if (m.attachments !== undefined && m.attachments !== null) {
    for (let i = 0; i < m.attachments.length; i++) {
      attachments.push({ path: m.attachments[i].path, mime: m.attachments[i].mime });
    }
  }
  return {
    id: m.id,
    role: m.role,
    text: m.text,
    reasoning: m.reasoning,
    tools: tools,
    attachments: attachments,
    streaming: m.streaming,
    status: m.status,
    outboxStatus: m.outboxStatus,
    errorText: m.errorText,
    timestamp: m.timestamp,
    rowId: m.rowId,
    submissionId: m.submissionId,
    turnId: m.turnId,
    reasoningOpen: m.reasoningOpen,
    toolsOpen: m.toolsOpen
  };
}

function cloneCard(c: ApprovalCard): ApprovalCard {
  const questions: ClarifyQuestion[] = [];
  for (let i = 0; i < c.questions.length; i++) {
    questions.push(cloneQuestion(c.questions[i]));
  }
  return {
    key: c.key,
    form: c.form,
    kind: c.kind,
    promptId: c.promptId,
    requestId: c.requestId,
    rpcId: c.rpcId,
    sessionId: c.sessionId,
    executionGeneration: c.executionGeneration,
    choices: c.choices.slice(),
    command: c.command,
    description: c.description,
    approvalKind: c.approvalKind,
    toolName: c.toolName,
    question: c.question,
    questions: questions,
    multiSelect: c.multiSelect,
    deadlineAt: c.deadlineAt,
    submitting: c.submitting,
    errorText: c.errorText,
    createdAt: c.createdAt
  };
}

export function cloneChatState(s: ChatState): ChatState {
  const messages: ChatMessage[] = [];
  for (let i = 0; i < s.messages.length; i++) {
    messages.push(cloneMessage(s.messages[i]));
  }
  const approvals: ApprovalCard[] = [];
  for (let i = 0; i < s.approvals.length; i++) {
    approvals.push(cloneCard(s.approvals[i]));
  }
  const segments: SegmentCursor[] = [];
  for (let i = 0; i < s.segments.length; i++) {
    const seg = s.segments[i];
    segments.push({
      key: seg.key,
      turnId: seg.turnId,
      segment: seg.segment,
      offset: seg.offset,
      text: seg.text,
      order: seg.order
    });
  }
  return {
    sessionId: s.sessionId,
    storedSessionId: s.storedSessionId,
    title: s.title,
    messages: messages,
    approvals: approvals,
    running: s.running,
    sending: s.sending,
    stopping: s.stopping,
    executionGeneration: s.executionGeneration,
    revision: s.revision,
    lastSeq: s.lastSeq,
    model: s.model,
    reasoningEffort: s.reasoningEffort,
    usageText: s.usageText,
    errorText: s.errorText,
    noticeText: s.noticeText,
    syncNotice: s.syncNotice,
    gapPending: s.gapPending,
    tombstonePromptIds: s.tombstonePromptIds.slice(),
    tombstoneRequestIds: s.tombstoneRequestIds.slice(),
    currentTurnId: s.currentTurnId,
    currentAssistantId: s.currentAssistantId,
    segments: segments,
    connection: s.connection,
    connectionDetail: s.connectionDetail,
    hasLoaded: s.hasLoaded,
    historyHasMore: s.historyHasMore,
    historyCursor: s.historyCursor,
    historyLoading: s.historyLoading,
    historyError: s.historyError
  };
}

export function createEmptyChatState(sessionId: string, title: string): ChatState {
  return {
    sessionId: sessionId,
    storedSessionId: sessionId,
    title: title,
    messages: [],
    approvals: [],
    running: false,
    sending: false,
    stopping: false,
    executionGeneration: 0,
    revision: 0,
    lastSeq: 0,
    model: '',
    reasoningEffort: '',
    usageText: '',
    errorText: '',
    noticeText: '',
    syncNotice: '',
    gapPending: false,
    tombstonePromptIds: [],
    tombstoneRequestIds: [],
    currentTurnId: '',
    currentAssistantId: '',
    segments: [],
    connection: 'idle',
    connectionDetail: '',
    hasLoaded: false,
    historyHasMore: false,
    historyCursor: '',
    historyLoading: false,
    historyError: ''
  };
}

function emptyOutcome(state: ChatState): ReduceOutcome {
  return {
    state: state,
    needsResume: false,
    sessionsChanged: false,
    approvalChanged: false,
    titleChanged: false
  };
}

export function createMessage(role: string, id: string): ChatMessage {
  return {
    id: id,
    role: role,
    text: '',
    reasoning: '',
    tools: [],
    attachments: [],
    streaming: false,
    status: '',
    outboxStatus: '',
    errorText: '',
    timestamp: 0,
    rowId: -1,
    submissionId: '',
    turnId: '',
    reasoningOpen: false,
    toolsOpen: false
  };
}

function newCard(key: string, form: string, kind: string, sessionId: string): ApprovalCard {
  return {
    key: key,
    form: form,
    kind: kind,
    promptId: '',
    requestId: '',
    rpcId: '',
    sessionId: sessionId,
    executionGeneration: 0,
    choices: [],
    command: '',
    description: '',
    approvalKind: '',
    toolName: '',
    question: '',
    questions: [],
    multiSelect: false,
    deadlineAt: 0,
    submitting: false,
    errorText: '',
    createdAt: 0
  };
}

function findMessageIndexById(state: ChatState, id: string): number {
  if (id.length === 0) {
    return -1;
  }
  for (let i = 0; i < state.messages.length; i++) {
    if (state.messages[i].id === id) {
      return i;
    }
  }
  return -1;
}

function findMessageIndexByTurn(state: ChatState, turnId: string): number {
  if (turnId.length === 0) {
    return -1;
  }
  for (let i = state.messages.length - 1; i >= 0; i--) {
    if (state.messages[i].turnId === turnId) {
      return i;
    }
  }
  return -1;
}

function currentAssistantMessage(state: ChatState): ChatMessage | null {
  const idx: number = findMessageIndexById(state, state.currentAssistantId);
  if (idx >= 0) {
    return state.messages[idx];
  }
  return null;
}

function ensureAssistantMessage(state: ChatState, turnIdHint: string): ChatMessage {
  const cur: ChatMessage | null = currentAssistantMessage(state);
  if (cur !== null && cur.streaming) {
    return cur;
  }
  // 复用“思考先到、message.start 后到”的临时 assistant 占位
  if (state.messages.length > 0) {
    const last: ChatMessage = state.messages[state.messages.length - 1];
    if (last.role === ROLE_ASSISTANT && last.turnId.startsWith('t_local_') &&
      last.text.length === 0 && last.tools.length === 0) {
      if (turnIdHint.length > 0) {
        last.turnId = turnIdHint;
      }
      state.currentAssistantId = last.id;
      state.currentTurnId = last.turnId;
      last.streaming = true;
      last.status = 'streaming';
      return last;
    }
  }
  let turnId: string = turnIdHint.length > 0 ? turnIdHint : state.currentTurnId;
  if (turnId.length === 0) {
    turnId = 't_local_' + (state.messages.length + 1).toString();
  }
  const msg: ChatMessage = createMessage(ROLE_ASSISTANT, 'a_' + turnId + '_' + state.messages.length.toString());
  msg.turnId = turnId;
  msg.streaming = true;
  msg.status = 'streaming';
  state.messages.push(msg);
  state.currentAssistantId = msg.id;
  state.currentTurnId = turnId;
  return msg;
}

function segmentKey(turnId: string, segment: number): string {
  return turnId + '|' + segment.toString();
}

function findSegmentIndex(state: ChatState, turnId: string, segment: number): number {
  const key: string = segmentKey(turnId, segment);
  for (let i = 0; i < state.segments.length; i++) {
    if (state.segments[i].key === key) {
      return i;
    }
  }
  return -1;
}

function hasSegmentsForTurn(state: ChatState, turnId: string): boolean {
  for (let i = 0; i < state.segments.length; i++) {
    if (state.segments[i].turnId === turnId) {
      return true;
    }
  }
  return false;
}

function composeMessageText(state: ChatState, turnId: string): string {
  const parts: string[] = [];
  for (let i = 0; i < state.segments.length; i++) {
    const seg = state.segments[i];
    if (seg.turnId === turnId && seg.text.length > 0) {
      parts.push(seg.text);
    }
  }
  let out: string = '';
  for (let i = 0; i < parts.length; i++) {
    if (i > 0) {
      out += '\n\n';
    }
    out += parts[i];
  }
  return out;
}

function removeSegmentsForTurn(state: ChatState, turnId: string): void {
  const kept: SegmentCursor[] = [];
  for (let i = 0; i < state.segments.length; i++) {
    if (turnId.length === 0 || state.segments[i].turnId !== turnId) {
      kept.push(state.segments[i]);
    }
  }
  state.segments = kept;
}

function findTool(tools: ChatToolItem[], toolId: string): ChatToolItem | null {
  for (let i = 0; i < tools.length; i++) {
    if (tools[i].toolId === toolId && toolId.length > 0) {
      return tools[i];
    }
  }
  return null;
}

function findToolInMessages(state: ChatState, toolId: string): ChatToolItem | null {
  for (let i = state.messages.length - 1; i >= 0; i--) {
    const t = findTool(state.messages[i].tools, toolId);
    if (t !== null) {
      return t;
    }
  }
  return null;
}

function buildQuestionsFromWire(list: ClarifyQuestionWire[] | null | undefined): ClarifyQuestion[] {
  const out: ClarifyQuestion[] = [];
  if (list === undefined || list === null) {
    return out;
  }
  for (let i = 0; i < list.length; i++) {
    const w: ClarifyQuestionWire = list[i];
    if (w === undefined || w === null) {
      continue;
    }
    let qid: string = str(w.qid);
    if (qid.length === 0) {
      qid = 'q' + i.toString();
    }
    let required: boolean = false;
    if (typeof w.required === 'boolean') {
      required = w.required;
    } else if (typeof w.optional === 'boolean') {
      required = !w.optional;
    }
    const q: ClarifyQuestion = {
      qid: qid,
      question: str(w.question),
      choices: strArray(w.choices),
      multiSelect: w.multi_select === true,
      required: required,
      skipped: false,
      selected: [],
      freeText: ''
    };
    out.push(q);
  }
  return out;
}

function buildSingleQuestion(qid: string, question: string, choices: string[], multi: boolean,
  required?: boolean): ClarifyQuestion[] {
  const q: ClarifyQuestion = {
    qid: qid.length > 0 ? qid : 'q0',
    question: question,
    choices: choices.slice(),
    multiSelect: multi,
    required: required === true,
    skipped: false,
    selected: [],
    freeText: ''
  };
  return [q];
}

function cardFromEventPayload(sessionId: string, eventType: string, p: ChatEventPayload): ApprovalCard | null {
  const defaultKind: string = eventType === 'clarify.request' ? KIND_CLARIFY : KIND_APPROVAL;
  const promptId: string = str(p.prompt_id);
  const requestId: string = str(p.request_id) || str(p.id);
  if (promptId.length === 0 && requestId.length === 0) {
    // 无 prompt_id 且无 request_id：无法应答，按协议丢弃
    return null;
  }
  const kind: string = str(p.kind) || defaultKind;
  const form: string = promptId.length > 0 ? FORM_EVENT : FORM_EVENT_REQUEST;
  const key: string = promptId.length > 0 ? 'p:' + promptId : 'r:' + requestId;
  const card: ApprovalCard = newCard(key, form, kind, sessionId);
  card.promptId = promptId;
  card.requestId = requestId;
  card.executionGeneration = num(p.execution_generation, 0);
  card.choices = strArray(p.choices);
  card.command = str(p.command);
  card.description = str(p.description);
  card.approvalKind = str(p.approval_kind) || str(p.kind);
  card.toolName = str(p.tool_name);
  card.question = str(p.question);
  card.multiSelect = p.multi_select === true;
  card.deadlineAt = num(p.deadline_at, 0);
  card.createdAt = num(p.created_at, 0);
  if (p.questions !== undefined && p.questions !== null && p.questions.length > 0) {
    card.questions = buildQuestionsFromWire(p.questions);
  } else if (kind === KIND_CLARIFY) {
    card.questions = buildSingleQuestion(str(p.qid), card.question, card.choices, card.multiSelect);
    if (card.questions.length > 0) {
      card.question = card.questions[0].question;
    }
  }
  return card;
}

function cardFromServerRequest(id: string, method: string, params: ServerRequestParams): ApprovalCard {
  const kind: string = method === 'clarify' ? KIND_CLARIFY : KIND_APPROVAL;
  const sessionId: string = str(params.session_id);
  const card: ApprovalCard = newCard('r:' + id, FORM_SERVER, kind, sessionId);
  card.rpcId = id;
  card.requestId = str(params.request_id) || id;
  card.promptId = str(params.prompt_id);
  card.executionGeneration = num(params.execution_generation, 0);
  card.choices = strArray(params.choices);
  card.command = str(params.command);
  card.description = str(params.description);
  card.approvalKind = str(params.kind);
  card.toolName = str(params.tool_name);
  card.question = str(params.question);
  card.multiSelect = params.multi_select === true;
  card.deadlineAt = num(params.deadline_at, 0);
  if (params.questions !== undefined && params.questions !== null && params.questions.length > 0) {
    card.questions = buildQuestionsFromWire(params.questions);
  } else if (kind === KIND_CLARIFY) {
    card.questions = buildSingleQuestion('q0', card.question, card.choices, card.multiSelect);
  }
  return card;
}

function cardFromPendingItem(item: ApprovalPendingWire, sessionId: string, defaultKind: string): ApprovalCard | null {
  const promptId: string = str(item.prompt_id);
  const requestId: string = str(item.request_id) || str(item.id);
  if (promptId.length === 0 && requestId.length === 0) {
    return null;
  }
  const kind: string = str(item.kind) || defaultKind;
  const form: string = promptId.length > 0 ? FORM_EVENT : FORM_EVENT_REQUEST;
  const key: string = promptId.length > 0 ? 'p:' + promptId : 'r:' + requestId;
  const card: ApprovalCard = newCard(key, form, kind, sessionId);
  card.promptId = promptId;
  card.requestId = requestId;
  card.executionGeneration = num(item.execution_generation, 0);
  card.choices = strArray(item.choices);
  card.command = str(item.command);
  card.description = str(item.description);
  card.approvalKind = str(item.approval_kind) || str(item.kind);
  card.toolName = str(item.tool_name);
  card.question = str(item.question);
  card.multiSelect = item.multi_select === true;
  card.deadlineAt = num(item.deadline_at, 0);
  card.createdAt = num(item.created_at, 0);
  if (item.questions !== undefined && item.questions !== null && item.questions.length > 0) {
    card.questions = buildQuestionsFromWire(item.questions);
  } else if (kind === KIND_CLARIFY) {
    card.questions = buildSingleQuestion('q0', card.question, card.choices, card.multiSelect);
  }
  return card;
}

function isTombstoned(state: ChatState, card: ApprovalCard): boolean {
  if (card.promptId.length > 0 && hasString(state.tombstonePromptIds, card.promptId)) {
    return true;
  }
  if (card.requestId.length > 0 && hasString(state.tombstoneRequestIds, card.requestId)) {
    return true;
  }
  return false;
}

function upsertCard(state: ChatState, card: ApprovalCard): boolean {
  if (isTombstoned(state, card)) {
    return false;
  }
  for (let i = 0; i < state.approvals.length; i++) {
    const existing: ApprovalCard = state.approvals[i];
    if (existing.key === card.key) {
      return false;
    }
    if (card.promptId.length > 0 && existing.promptId === card.promptId) {
      return false;
    }
    if (card.requestId.length > 0 && existing.requestId === card.requestId &&
      (existing.form === card.form || card.form === FORM_SERVER)) {
      return false;
    }
  }
  state.approvals.push(card);
  return true;
}

function removeCardsByPrompt(state: ChatState, promptId: string): void {
  const kept: ApprovalCard[] = [];
  for (let i = 0; i < state.approvals.length; i++) {
    if (promptId.length === 0 || state.approvals[i].promptId !== promptId) {
      kept.push(state.approvals[i]);
    }
  }
  state.approvals = kept;
}

function removeCardsByRequest(state: ChatState, requestId: string): void {
  if (requestId.length === 0) {
    return;
  }
  const kept: ApprovalCard[] = [];
  for (let i = 0; i < state.approvals.length; i++) {
    const c: ApprovalCard = state.approvals[i];
    const match: boolean = c.requestId === requestId || c.rpcId === requestId || c.key === 'r:' + requestId;
    if (!match) {
      kept.push(c);
    }
  }
  state.approvals = kept;
}

/** 给 prompt_id / request_id 打 tombstone 并移除卡片（settled / cancelled / 应答成功后都走这里）。 */
export function settleApproval(input: ChatState, promptId: string, requestId: string): ChatState {
  const state: ChatState = cloneChatState(input);
  if (promptId.length > 0) {
    addUnique(state.tombstonePromptIds, promptId);
    removeCardsByPrompt(state, promptId);
  }
  if (requestId.length > 0) {
    addUnique(state.tombstoneRequestIds, requestId);
    removeCardsByRequest(state, requestId);
  }
  return state;
}

function markCurrentStreamingError(state: ChatState, errorText: string): void {
  for (let i = 0; i < state.messages.length; i++) {
    const m: ChatMessage = state.messages[i];
    if (m.streaming) {
      m.streaming = false;
      m.status = 'error';
      if (m.errorText.length === 0) {
        m.errorText = errorText;
      }
    }
  }
  state.running = false;
  state.stopping = false;
  state.gapPending = false;
  state.syncNotice = '';
}

function handleDelta(state: ChatState, p: ChatEventPayload, outcome: ReduceOutcome): void {
  const text = typeof p.text === 'string' ? p.text : null;
  if (text === null || text.length === 0) {
    // text:null 是分段边界，不是空串内容
    return;
  }
  let turnId: string = str(p.turn_id);
  let msg: ChatMessage | null = null;
  if (turnId.length === 0) {
    turnId = state.currentTurnId;
  }
  if (turnId.length === 0) {
    msg = ensureAssistantMessage(state, '');
    turnId = msg.turnId;
  } else {
    const idx: number = findMessageIndexByTurn(state, turnId);
    if (idx >= 0) {
      msg = state.messages[idx];
    } else if (turnId === state.currentTurnId || state.currentTurnId.length === 0) {
      msg = ensureAssistantMessage(state, turnId);
    } else {
      // 非当前 turn 的迟到增量：忽略
      return;
    }
  }
  if (msg === null) {
    return;
  }
  if (msg.turnId.length === 0 && turnId.length > 0) {
    // 恢复快照里的运行中消息没有 turn_id：首条 delta 到达时认领，并迁移按空 turn seed 的游标
    msg.turnId = turnId;
    for (let i = 0; i < state.segments.length; i++) {
      if (state.segments[i].turnId.length === 0) {
        state.segments[i].turnId = turnId;
        state.segments[i].key = segmentKey(turnId, state.segments[i].segment);
      }
    }
  }
  state.currentAssistantId = msg.id;
  state.currentTurnId = msg.turnId;
  const segmentNo: number = num(p.segment, 0);
  const offset: number = num(p.offset, -1);
  let segIdx: number = findSegmentIndex(state, turnId, segmentNo);
  if (segIdx < 0) {
    const seg: SegmentCursor = {
      key: segmentKey(turnId, segmentNo),
      turnId: turnId,
      segment: segmentNo,
      offset: 0,
      text: '',
      order: state.segments.length
    };
    state.segments.push(seg);
    segIdx = state.segments.length - 1;
  }
  const seg = state.segments[segIdx];
  const have: number = seg.text.length;
  if (offset >= 0 && offset < have) {
    // 重发帧：offset 小于已应用长度 → 丢弃
    return;
  }
  if (offset > have) {
    // 缺块：不拼接，标记 gap，触发一次 session.resume
    state.syncNotice = '检测到消息缺失，正在重新同步…';
    if (!state.gapPending) {
      state.gapPending = true;
      outcome.needsResume = true;
    }
    return;
  }
  if (state.gapPending) {
    // 等待快照期间不追加旧增量
    return;
  }
  seg.text = seg.text + text;
  seg.offset = seg.text.length;
  msg.streaming = true;
  msg.status = 'streaming';
  msg.errorText = '';
  msg.text = composeMessageText(state, turnId);
  state.running = true;
  state.errorText = '';
}

function handleComplete(state: ChatState, p: ChatEventPayload): void {
  const turnId: string = str(p.turn_id);
  let msg: ChatMessage | null = null;
  if (turnId.length > 0) {
    const idx: number = findMessageIndexByTurn(state, turnId);
    if (idx >= 0) {
      msg = state.messages[idx];
    }
  }
  if (msg === null) {
    msg = ensureAssistantMessage(state, turnId.length > 0 ? turnId : state.currentTurnId);
  }
  const fullText: string = typeof p.text === 'string' ? p.text : msg.text;
  const paused: boolean = p.paused === true;
  const status: string = str(p.status) || 'complete';
  msg.text = fullText;
  msg.status = status;
  removeSegmentsForTurn(state, msg.turnId);
  if (msg.turnId.length > 0) {
    const finalSeg: SegmentCursor = {
      key: segmentKey(msg.turnId, 0),
      turnId: msg.turnId,
      segment: 0,
      offset: fullText.length,
      text: fullText,
      order: 0
    };
    state.segments.push(finalSeg);
  }
  const errText: string = str(p.error) || str(p.failure_reason);
  if (errText.length > 0) {
    msg.errorText = errText;
  }
  if (p.persisted_turn !== undefined && p.persisted_turn !== null) {
    const pt = p.persisted_turn;
    const finalRow: number = num(pt.final_assistant_row_id, -1);
    if (finalRow > 0) {
      msg.rowId = finalRow;
    }
    const userRow: number = num(pt.user_row_id, -1);
    if (userRow > 0) {
      for (let i = state.messages.length - 1; i >= 0; i--) {
        const um: ChatMessage = state.messages[i];
        if (um.role === ROLE_USER && um.rowId <= 0) {
          um.rowId = userRow;
          break;
        }
      }
    }
  }
  if (paused) {
    // paused=true：打断后由同一方接着跑，不是终止
    msg.streaming = true;
    state.running = true;
    return;
  }
  msg.streaming = false;
  const isCurrent: boolean = state.currentAssistantId === msg.id ||
    (state.currentTurnId.length > 0 && state.currentTurnId === msg.turnId);
  if (isCurrent) {
    state.currentTurnId = '';
    state.currentAssistantId = '';
    state.segments = [];
  }
  state.running = false;
  state.stopping = false;
  state.gapPending = false;
  state.syncNotice = '';
  if (status === 'error' || errText.length > 0) {
    if (status === 'error' || msg.errorText.length > 0) {
      state.errorText = msg.errorText.length > 0 ? msg.errorText : '生成失败';
    }
  } else if (status === 'interrupted') {
    state.noticeText = '已停止生成';
  }
}

function handleEventNoSeq(state: ChatState, type: string, p: ChatEventPayload, outcome: ReduceOutcome): void {
  if (type === 'message.start') {
    let turnId: string = str(p.turn_id);
    if (turnId.length === 0) {
      turnId = 't_' + (state.messages.length + 1).toString();
    }
    let idx: number = findMessageIndexByTurn(state, turnId);
    if (idx < 0) {
      // 复用先到的 reasoning 占位
      const lastIdx: number = state.messages.length - 1;
      if (lastIdx >= 0) {
        const last: ChatMessage = state.messages[lastIdx];
        if (last.role === ROLE_ASSISTANT && last.turnId.startsWith('t_local_') && last.text.length === 0) {
          last.turnId = turnId;
          idx = lastIdx;
        }
      }
    }
    let msg: ChatMessage;
    if (idx >= 0) {
      msg = state.messages[idx];
      msg.streaming = true;
      msg.status = 'streaming';
      msg.errorText = '';
    } else {
      msg = createMessage(ROLE_ASSISTANT, 'a_' + turnId + '_' + state.messages.length.toString());
      msg.turnId = turnId;
      msg.streaming = true;
      msg.status = 'streaming';
      state.messages.push(msg);
    }
    // 同 turn 重发的 message.start 不能清掉已应用的 segment 游标（否则下一条 offset>0 必判 gap）
    const sameTurn: boolean = turnId === state.currentTurnId || hasSegmentsForTurn(state, turnId);
    state.currentTurnId = turnId;
    state.currentAssistantId = msg.id;
    if (!sameTurn) {
      state.segments = [];
      state.gapPending = false;
      state.syncNotice = '';
    }
    const initText: string = str(p.text) || str(p.display_text);
    if (initText.length > 0) {
      const segIdx: number = findSegmentIndex(state, turnId, 0);
      if (segIdx < 0) {
        const seg: SegmentCursor = {
          key: segmentKey(turnId, 0),
          turnId: turnId,
          segment: 0,
          offset: initText.length,
          text: initText,
          order: state.segments.length
        };
        state.segments.push(seg);
        msg.text = initText;
      } else if (state.segments[segIdx].text.length < initText.length) {
        state.segments[segIdx].text = initText;
        state.segments[segIdx].offset = initText.length;
        msg.text = composeMessageText(state, turnId);
      } else if (msg.text.length === 0) {
        msg.text = composeMessageText(state, turnId);
      }
    }
    state.running = true;
    return;
  }

  if (type === 'message.delta') {
    handleDelta(state, p, outcome);
    return;
  }

  if (type === 'message.interim') {
    const text: string = str(p.text);
    const turnId: string = str(p.turn_id) || state.currentTurnId;
    const msg: ChatMessage = ensureAssistantMessage(state, turnId);
    const segmentNo: number = num(p.segment, state.segments.length);
    let segIdx: number = findSegmentIndex(state, msg.turnId, segmentNo);
    if (segIdx < 0) {
      const seg: SegmentCursor = {
        key: segmentKey(msg.turnId, segmentNo),
        turnId: msg.turnId,
        segment: segmentNo,
        offset: 0,
        text: '',
        order: state.segments.length
      };
      state.segments.push(seg);
      segIdx = state.segments.length - 1;
    }
    state.segments[segIdx].text = text;
    state.segments[segIdx].offset = text.length;
    msg.text = composeMessageText(state, msg.turnId);
    msg.streaming = true;
    msg.status = 'streaming';
    state.currentAssistantId = msg.id;
    state.currentTurnId = msg.turnId;
    state.running = true;
    return;
  }

  if (type === 'reasoning.delta' || type === 'thinking.delta' || type === 'reasoning.available') {
    const text: string = str(p.text);
    if (text.length === 0) {
      return;
    }
    const msg: ChatMessage = ensureAssistantMessage(state, str(p.turn_id));
    msg.reasoning = msg.reasoning + text;
    return;
  }

  if (type === 'message.complete') {
    handleComplete(state, p);
    return;
  }

  if (type === 'tool.start') {
    const msg: ChatMessage = ensureAssistantMessage(state, '');
    const toolId: string = str(p.tool_id) || ('tool_' + msg.tools.length.toString());
    let tool = findTool(msg.tools, toolId);
    if (tool === null) {
      tool = {
        toolId: toolId,
        name: '',
        argsText: '',
        summary: '',
        status: TOOL_RUNNING,
        durationS: 0
      };
      msg.tools.push(tool);
    }
    tool.name = str(p.name) || tool.name || 'tool';
    let argsText: string = str(p.args_text);
    if (argsText.length === 0 && p.args !== undefined && p.args !== null) {
      try {
        argsText = JSON.stringify(p.args);
      } catch (err) {
        argsText = '';
      }
    }
    if (argsText.length === 0) {
      argsText = str(p.preview);
    }
    if (argsText.length > 0) {
      tool.argsText = argsText;
    }
    tool.status = TOOL_RUNNING;
    state.running = true;
    return;
  }

  if (type === 'tool.progress') {
    const toolId: string = str(p.tool_id);
    const tool = findToolInMessages(state, toolId);
    if (tool !== null) {
      tool.status = TOOL_RUNNING;
      const progress: number = num(p.progress, -1);
      if (progress >= 0) {
        tool.summary = progress.toString() + '%';
      }
    }
    return;
  }

  if (type === 'tool.generating') {
    const msg: ChatMessage = ensureAssistantMessage(state, '');
    const toolId: string = str(p.tool_id) || ('gen_' + msg.tools.length.toString());
    let tool = findTool(msg.tools, toolId);
    if (tool === null) {
      tool = {
        toolId: toolId,
        name: '',
        argsText: '',
        summary: '',
        status: TOOL_GENERATING,
        durationS: 0
      };
      msg.tools.push(tool);
    }
    tool.name = str(p.name) || tool.name;
    tool.status = TOOL_GENERATING;
    return;
  }

  if (type === 'tool.complete') {
    const msg: ChatMessage = ensureAssistantMessage(state, '');
    const toolId: string = str(p.tool_id) || ('tool_' + msg.tools.length.toString());
    let tool = findToolInMessages(state, toolId);
    if (tool === null) {
      tool = {
        toolId: toolId,
        name: '',
        argsText: '',
        summary: '',
        status: TOOL_DONE,
        durationS: 0
      };
      msg.tools.push(tool);
    }
    tool.name = str(p.name) || tool.name || 'tool';
    const summary: string = str(p.summary) || str(p.result_text);
    if (summary.length > 0) {
      tool.summary = summary;
    }
    const dur: number = num(p.duration_s, -1);
    if (dur >= 0) {
      tool.durationS = dur;
    }
    const errText: string = str(p.error);
    if (errText.length > 0) {
      tool.status = TOOL_ERROR;
      tool.summary = errText;
    } else {
      const statusText: string = str(p.status);
      tool.status = statusText === TOOL_ERROR ? TOOL_ERROR : TOOL_DONE;
    }
    return;
  }

  if (type === 'tool.failed') {
    const toolId: string = str(p.tool_id);
    const tool = findToolInMessages(state, toolId);
    if (tool !== null) {
      tool.status = TOOL_ERROR;
      const errText: string = str(p.error) || str(p.message);
      if (errText.length > 0) {
        tool.summary = errText;
      }
    }
    return;
  }

  if (type === 'tool.output_risk') {
    const toolId: string = str(p.tool_id);
    const tool = findToolInMessages(state, toolId);
    if (tool !== null) {
      const risk: string = str(p.risk);
      if (risk.length > 0) {
        tool.summary = '风险提示：' + risk;
      }
    }
    return;
  }

  if (type === 'error' || type === 'turn.error') {
    const message: string = str(p.message) || str(p.error) || '发生错误';
    state.errorText = message;
    markCurrentStreamingError(state, message);
    return;
  }

  if (type === 'notice') {
    state.noticeText = str(p.message);
    return;
  }

  if (type === 'session.title') {
    const title: string = str(p.title);
    if (title.length > 0) {
      state.title = title;
      outcome.titleChanged = true;
    }
    return;
  }

  if (type === 'session.usage') {
    const u = p.usage;
    if (u !== undefined && u !== null) {
      const parts: string[] = [];
      if (typeof u.context_percent === 'number') {
        parts.push('上下文 ' + u.context_percent.toFixed(1) + '%');
      }
      if (typeof u.total_tokens === 'number') {
        parts.push('tokens ' + u.total_tokens.toString());
      }
      if (typeof u.cost_usd === 'number') {
        parts.push('$' + u.cost_usd.toFixed(4));
      }
      state.usageText = parts.join(' · ');
      const um: string = str(u.model);
      if (um.length > 0) {
        state.model = um;
      }
    }
    const pm: string = str(p.model);
    if (pm.length > 0) {
      state.model = pm;
    }
    return;
  }

  if (type === 'sessions.changed') {
    outcome.sessionsChanged = true;
    return;
  }

  if (type === 'approval.request' || type === 'clarify.request') {
    const card: ApprovalCard | null = cardFromEventPayload(state.sessionId, type, p);
    if (card !== null && upsertCard(state, card)) {
      outcome.approvalChanged = true;
    }
    return;
  }

  if (type === 'approval.pending') {
    if (p.approvals !== undefined && p.approvals !== null) {
      for (let i = 0; i < p.approvals.length; i++) {
        const card: ApprovalCard | null = cardFromPendingItem(p.approvals[i], state.sessionId, KIND_APPROVAL);
        if (card !== null && upsertCard(state, card)) {
          outcome.approvalChanged = true;
        }
      }
    }
    return;
  }

  if (type === 'approval.settled' || type === 'clarify.settled') {
    const promptId: string = str(p.prompt_id) || str(p.request_id) || str(p.id);
    if (promptId.length > 0) {
      addUnique(state.tombstonePromptIds, promptId);
      removeCardsByPrompt(state, promptId);
      if (promptId.startsWith('r:')) {
        addUnique(state.tombstoneRequestIds, promptId.substring(2));
        removeCardsByRequest(state, promptId.substring(2));
      }
      // 某些后端 settled 只带 request_id：按 request_id 也清一遍
      addUnique(state.tombstoneRequestIds, promptId);
      removeCardsByRequest(state, promptId);
      outcome.approvalChanged = true;
    }
    return;
  }

  if (type === 'approval.cancelled') {
    const ids: string[] = strArray(p.request_ids);
    const single: string = str(p.request_id);
    if (single.length > 0) {
      ids.push(single);
    }
    const promptId: string = str(p.prompt_id);
    if (promptId.length > 0) {
      addUnique(state.tombstonePromptIds, promptId);
      removeCardsByPrompt(state, promptId);
      outcome.approvalChanged = true;
    }
    for (let i = 0; i < ids.length; i++) {
      addUnique(state.tombstoneRequestIds, ids[i]);
      addUnique(state.tombstonePromptIds, ids[i]);
      removeCardsByRequest(state, ids[i]);
      removeCardsByPrompt(state, ids[i]);
      outcome.approvalChanged = true;
    }
    return;
  }

  if (type === 'approval.resolved' || type === 'approval.timeout') {
    const single: string = str(p.request_id) || str(p.prompt_id) || str(p.id);
    const ids: string[] = strArray(p.request_ids);
    if (single.length > 0) {
      ids.push(single);
    }
    for (let i = 0; i < ids.length; i++) {
      addUnique(state.tombstoneRequestIds, ids[i]);
      addUnique(state.tombstonePromptIds, ids[i]);
      removeCardsByRequest(state, ids[i]);
      removeCardsByPrompt(state, ids[i]);
      outcome.approvalChanged = true;
    }
    return;
  }

  if (type === 'request.cancel') {
    const id: string = str(p.id) || str(p.request_id);
    if (id.length > 0) {
      addUnique(state.tombstoneRequestIds, id);
      removeCardsByRequest(state, id);
      outcome.approvalChanged = true;
    }
    return;
  }

  // 未知事件：静默忽略（不要抛）
}

/** 主 reducer：所有网关事件（已按 session 过滤）都走这里。 */
export function reduceChatEvent(input: ChatState, frame: ChatEventFrame): ReduceOutcome {
  const state: ChatState = cloneChatState(input);
  const outcome: ReduceOutcome = emptyOutcome(state);
  const type: string = frame.type;
  const payload: ChatEventPayload = frame.payload !== undefined && frame.payload !== null ? frame.payload : {};

  // 重连/重放防护：seq 只增；小于等于已处理水位的事件直接丢弃（重连后不重播）
  if (frame.seq > 0) {
    if (state.lastSeq > 0 && frame.seq <= state.lastSeq) {
      return outcome;
    }
    state.lastSeq = frame.seq;
  }

  handleEventNoSeq(state, type, payload, outcome);
  return outcome;
}

export const AUTO_RESUME_COOLDOWN_MS = 10000;

/**
 * 同一 turn 的自动 gap-resume 限频：10 秒内最多一次。
 * store 用它在远端快照与本地游标不一致时避免 gap→resume 紧密循环。
 */
export function shouldThrottleAutoResume(turnId: string, lastTurnId: string, lastAtMs: number, nowMs: number): boolean {
  if (turnId.length === 0 || turnId !== lastTurnId || lastAtMs <= 0) {
    return false;
  }
  const elapsed: number = nowMs - lastAtMs;
  return elapsed >= 0 && elapsed < AUTO_RESUME_COOLDOWN_MS;
}

/** 形态 B 服务端请求帧（method=approval|clarify）→ 卡片。 */
export function reduceServerRequest(input: ChatState, frame: ServerRequestFrame): ReduceOutcome {
  const state: ChatState = cloneChatState(input);
  const outcome: ReduceOutcome = emptyOutcome(state);
  if (frame.method !== 'approval' && frame.method !== 'clarify') {
    return outcome;
  }
  const params: ServerRequestParams = frame.params !== undefined && frame.params !== null ? frame.params : {};
  const card: ApprovalCard = cardFromServerRequest(frame.id, frame.method, params);
  if (upsertCard(state, card)) {
    outcome.approvalChanged = true;
  }
  return outcome;
}

function contentToText(content: string | Object | null | undefined): string {
  if (typeof content === 'string') {
    return content;
  }
  if (content === undefined || content === null) {
    return '';
  }
  if (Array.isArray(content)) {
    const arr: Object[] = content as Object[];
    let out: string = '';
    for (let i = 0; i < arr.length; i++) {
      const raw: Object = arr[i];
      if (typeof raw === 'string') {
        out += raw as string;
      } else {
        const part: SnapshotMessagePart = raw as SnapshotMessagePart;
        if (part !== undefined && part !== null) {
          const t: string = str(part.text);
          if (t.length > 0) {
            out += t;
          }
        }
      }
    }
    return out;
  }
  return '';
}

function snapshotMessageToChat(m: SnapshotMessage, index: number): ChatMessage {
  const role: string = str(m.role) || ROLE_ASSISTANT;
  let text: string = contentToText(m.content);
  if (text.length === 0) {
    text = str(m.text);
  }
  let rowId: number = num(m.row_id, -1);
  if (rowId <= 0) {
    rowId = num(m.rowId, -1);
  }
  let submissionId: string = str(m.submission_id);
  if (submissionId.length === 0) {
    submissionId = str(m.submissionId);
  }
  let id: string = str(m.id);
  if (id.length === 0) {
    id = rowId > 0 ? 'row_' + rowId.toString() : 'snap_' + index.toString();
  }
  const msg: ChatMessage = createMessage(role, id);
  msg.text = text;
  msg.reasoning = str(m.reasoning);
  msg.timestamp = num(m.timestamp, 0);
  msg.rowId = rowId;
  msg.submissionId = submissionId;
  msg.status = str(m.status) || 'complete';
  msg.errorText = str(m.error);
  msg.streaming = false;
  return msg;
}

function addSnapshotCards(state: ChatState, snapshot: ResumeSnapshot): void {
  if (snapshot.prompts !== undefined && snapshot.prompts !== null) {
    for (let i = 0; i < snapshot.prompts.length; i++) {
      const item: SnapshotPromptWire = snapshot.prompts[i];
      if (item === undefined || item === null) {
        continue;
      }
      const card: ApprovalCard | null = cardFromPendingItem(item, state.sessionId, KIND_APPROVAL);
      if (card !== null) {
        upsertCard(state, card);
      }
    }
  }
  if (snapshot.open_requests !== undefined && snapshot.open_requests !== null) {
    for (let i = 0; i < snapshot.open_requests.length; i++) {
      const or: SnapshotOpenRequest = snapshot.open_requests[i];
      if (or === undefined || or === null) {
        continue;
      }
      const method: string = str(or.method) || KIND_APPROVAL;
      if (method !== 'approval' && method !== 'clarify') {
        continue;
      }
      let params: ServerRequestParams;
      if (or.params !== undefined && or.params !== null) {
        params = or.params;
      } else {
        params = {
          session_id: str(or.session_id),
          request_id: str(or.request_id),
          prompt_id: str(or.prompt_id),
          command: str(or.command),
          description: str(or.description),
          choices: strArray(or.choices),
          tool_name: str(or.tool_name),
          questions: or.questions !== undefined && or.questions !== null ? or.questions : [],
          question: '',
          multi_select: false,
          deadline_at: 0,
          execution_generation: 0
        };
      }
      const id: string = str(or.id) || str(or.request_id);
      if (id.length === 0) {
        continue;
      }
      const card: ApprovalCard = cardFromServerRequest(id, method, params);
      upsertCard(state, card);
    }
  }
  if (snapshot.pending_approval !== undefined && snapshot.pending_approval !== null) {
    const card: ApprovalCard | null = cardFromPendingItem(snapshot.pending_approval, state.sessionId, KIND_APPROVAL);
    if (card !== null) {
      upsertCard(state, card);
    }
  }
  if (snapshot.pending !== undefined && snapshot.pending !== null) {
    for (let i = 0; i < snapshot.pending.length; i++) {
      const card: ApprovalCard | null = cardFromPendingItem(snapshot.pending[i], state.sessionId, KIND_APPROVAL);
      if (card !== null) {
        upsertCard(state, card);
      }
    }
  }
}

function snapshotIsRunning(snapshot: ResumeSnapshot): boolean {
  if (typeof snapshot.running === 'boolean') {
    return snapshot.running;
  }
  if (snapshot.info !== undefined && snapshot.info !== null && typeof snapshot.info.running === 'boolean') {
    return snapshot.info.running;
  }
  return false;
}

/** session.resume 快照 → 整份替换消息/审批/代次/水位（重连后不重播、不叠加）。 */
export function applyResumeSnapshot(input: ChatState, snapshot: ResumeSnapshot): ChatState {
  const state: ChatState = cloneChatState(input);
  const prevTurnId: string = input.currentTurnId;
  const prevAssistantId: string = input.currentAssistantId;
  const prevSegments: SegmentCursor[] = input.segments;
  const wasRunning: boolean = snapshotIsRunning(snapshot);
  const sid: string = str(snapshot.session_id);
  if (sid.length > 0) {
    state.sessionId = sid;
  }
  const stored: string = str(snapshot.stored_session_id);
  if (stored.length > 0) {
    state.storedSessionId = stored;
  }
  if (snapshot.info !== undefined && snapshot.info !== null) {
    const info = snapshot.info;
    const title: string = str(info.title);
    if (title.length > 0) {
      state.title = title;
    }
    const model: string = str(info.model);
    if (model.length > 0) {
      state.model = model;
    }
    if (info.reasoning_effort !== undefined && info.reasoning_effort !== null) {
      state.reasoningEffort = str(info.reasoning_effort).trim().toLowerCase();
    }
  }
  state.revision = num(snapshot.revision, state.revision);
  state.executionGeneration = num(snapshot.execution_generation, state.executionGeneration);
  state.running = wasRunning;

  const messages: ChatMessage[] = [];
  if (snapshot.messages !== undefined && snapshot.messages !== null) {
    for (let i = 0; i < snapshot.messages.length; i++) {
      const m: SnapshotMessage = snapshot.messages[i];
      if (m === undefined || m === null) {
        continue;
      }
      messages.push(snapshotMessageToChat(m, i));
    }
  }
  // 保留快照里还没有的本地乐观气泡（发送中/失败），避免重连后用户输入丢失
  let keepSending: boolean = false;
  for (let i = 0; i < input.messages.length; i++) {
    const old: ChatMessage = input.messages[i];
    if (old.role !== ROLE_USER || old.submissionId.length === 0) {
      continue;
    }
    if (old.status !== 'sending' && old.status !== 'failed') {
      continue;
    }
    let exists: boolean = false;
    for (let j = 0; j < messages.length; j++) {
      if (messages[j].submissionId === old.submissionId) {
        exists = true;
        break;
      }
    }
    if (!exists) {
      messages.push(cloneMessage(old));
      if (old.status === 'sending') {
        keepSending = true;
      }
    }
  }
  state.messages = messages;
  state.currentTurnId = '';
  state.currentAssistantId = '';
  state.segments = [];
  state.gapPending = false;
  state.syncNotice = '';
  state.errorText = '';
  state.stopping = false;
  state.sending = keepSending;
  state.hasLoaded = true;
  // 与 Android applyResume 一致：每次快照整份替换都重置分页状态，由随后的首屏 REST 重建
  state.historyHasMore = false;
  state.historyCursor = '';
  state.historyLoading = false;
  state.historyError = '';

  // 运行中回合：快照整份替换后必须重新 seed 流式游标，否则下一条 offset>0 的 delta 必判 gap 并循环 resume。
  // 1) 保留旧 segments map（本地领先/相等时）；2) 否则按快照最后一条 assistant 文本 seed UTF-16 offset。
  if (wasRunning && state.messages.length > 0) {
    let runIdx: number = -1;
    if (prevAssistantId.length > 0) {
      const oldIdx: number = findMessageIndexById(input, prevAssistantId);
      if (oldIdx >= 0) {
        const oldRow: number = input.messages[oldIdx].rowId;
        if (oldRow > 0) {
          for (let i = 0; i < state.messages.length; i++) {
            if (state.messages[i].role === ROLE_ASSISTANT && state.messages[i].rowId === oldRow) {
              runIdx = i;
              break;
            }
          }
        }
      }
    }
    if (runIdx < 0) {
      for (let i = state.messages.length - 1; i >= 0; i--) {
        if (state.messages[i].role === ROLE_ASSISTANT) {
          runIdx = i;
          break;
        }
      }
    }
    if (runIdx >= 0) {
      const runMsg: ChatMessage = state.messages[runIdx];
      runMsg.streaming = true;
      runMsg.status = 'streaming';
      runMsg.errorText = '';
      state.currentAssistantId = runMsg.id;
      const snapText: string = runMsg.text;
      if (prevTurnId.length > 0) {
        runMsg.turnId = prevTurnId;
        state.currentTurnId = prevTurnId;
        let kept: boolean = false;
        let oldComposed: string = '';
        for (let i = 0; i < prevSegments.length; i++) {
          if (prevSegments[i].turnId !== prevTurnId) {
            continue;
          }
          kept = true;
          if (oldComposed.length > 0 && prevSegments[i].text.length > 0) {
            oldComposed += '\n\n';
          }
          oldComposed += prevSegments[i].text;
        }
        if (kept && oldComposed.length >= snapText.length) {
          for (let i = 0; i < prevSegments.length; i++) {
            const seg: SegmentCursor = prevSegments[i];
            if (seg.turnId !== prevTurnId) {
              continue;
            }
            state.segments.push({
              key: seg.key,
              turnId: seg.turnId,
              segment: seg.segment,
              offset: seg.offset,
              text: seg.text,
              order: state.segments.length
            });
          }
        } else if (snapText.length > 0) {
          state.segments.push({
            key: segmentKey(prevTurnId, 0),
            turnId: prevTurnId,
            segment: 0,
            offset: snapText.length,
            text: snapText,
            order: 0
          });
        }
      } else {
        // 冷启动附着到运行中会话：turn_id 未知，等首条 delta 在 handleDelta 里认领并迁移 key
        runMsg.turnId = '';
        state.currentTurnId = '';
        if (snapText.length > 0) {
          state.segments.push({
            key: segmentKey('', 0),
            turnId: '',
            segment: 0,
            offset: snapText.length,
            text: snapText,
            order: 0
          });
        }
      }
    }
  }
  if (snapshot.messages_omitted === true) {
    state.noticeText = '历史消息较多，仅加载了最近部分';
  }

  const lastSeq: number = num(snapshot.last_sequence, -1);
  if (lastSeq >= 0) {
    state.lastSeq = lastSeq;
  }

  // 审批卡片以快照为准重建；tombstone 保留，迟到重放不复活
  state.approvals = [];
  addSnapshotCards(state, snapshot);

  return state;
}

// ---------- 发送 / 停止 / 卡片交互（均为纯函数，store 调用后替换状态） ----------

export function applyOptimisticUserMessage(input: ChatState, submissionId: string, text: string,
  attachments?: PromptAttachment[]): ChatState {
  const state: ChatState = cloneChatState(input);
  const msg: ChatMessage = createMessage(ROLE_USER, 'u_' + submissionId);
  msg.text = text;
  msg.status = 'sending';
  msg.submissionId = submissionId;
  msg.streaming = false;
  if (attachments !== undefined) {
    for (let i = 0; i < attachments.length; i++) {
      msg.attachments.push({ path: attachments[i].path, mime: attachments[i].mime });
    }
  }
  state.messages.push(msg);
  state.sending = true;
  state.errorText = '';
  state.noticeText = '';
  return state;
}

/** M12 斜杠命令 output/notice：作为本地 assistant 消息追加（不走服务端发送）。 */
export function appendLocalAssistantMessage(input: ChatState, text: string): ChatState {
  const state: ChatState = cloneChatState(input);
  const msg: ChatMessage = createMessage(ROLE_ASSISTANT,
    'local_' + Date.now().toString(36) + '_' + Math.floor(Math.random() * 1679616).toString(36));
  msg.text = text;
  msg.status = 'complete';
  msg.timestamp = Date.now();
  state.messages.push(msg);
  return state;
}

export function applyPromptSubmitResult(input: ChatState, submissionId: string, result: PromptSubmitResult): ChatState {
  const state: ChatState = cloneChatState(input);
  state.sending = false;
  const gen: number = num(result.execution_generation, -1);
  if (gen >= 0) {
    state.executionGeneration = gen;
  }
  const status: string = str(result.status) || 'streaming';
  let found: boolean = false;
  for (let i = 0; i < state.messages.length; i++) {
    const m: ChatMessage = state.messages[i];
    if (m.role === ROLE_USER && m.submissionId === submissionId) {
      found = true;
      m.status = status;
      m.outboxStatus = '';
      m.errorText = '';
      const rowId: number = num(result.user_row_id, -1);
      if (rowId > 0) {
        m.rowId = rowId;
      }
      if (status === 'cancelled') {
        m.status = 'failed';
        m.outboxStatus = 'failed';
        m.errorText = '发送已取消';
        state.errorText = '消息发送已取消';
        state.running = false;
      } else {
        state.running = true;
        if (status === 'queued') {
          state.noticeText = '已排队，等待当前回合结束';
        }
      }
      break;
    }
  }
  if (!found && status === 'cancelled') {
    state.running = false;
    state.errorText = '消息发送已取消';
  }
  return state;
}

export function markSendFailed(input: ChatState, submissionId: string, message: string,
  outboxStatus?: string): ChatState {
  const state: ChatState = cloneChatState(input);
  state.sending = false;
  state.running = false;
  state.errorText = message;
  const kind: string = outboxStatus !== undefined && outboxStatus.length > 0 ? outboxStatus : 'failed';
  for (let i = 0; i < state.messages.length; i++) {
    const m: ChatMessage = state.messages[i];
    if (m.role === ROLE_USER && m.submissionId === submissionId) {
      m.status = 'failed';
      m.outboxStatus = kind;
      m.errorText = message;
      break;
    }
  }
  return state;
}

/** 重试前：乐观气泡回到发送中（清错误与失败标记）。 */
export function markMessageSending(input: ChatState, submissionId: string): ChatState {
  const state: ChatState = cloneChatState(input);
  state.sending = true;
  state.errorText = '';
  for (let i = 0; i < state.messages.length; i++) {
    const m: ChatMessage = state.messages[i];
    if (m.role === ROLE_USER && m.submissionId === submissionId) {
      m.status = 'sending';
      m.outboxStatus = '';
      m.errorText = '';
      break;
    }
  }
  return state;
}

/** 丢弃失败/回执不明的本地乐观消息（不改服务端）。 */
export function removeFailedMessage(input: ChatState, submissionId: string): ChatState {
  const state: ChatState = cloneChatState(input);
  const kept: ChatMessage[] = [];
  for (let i = 0; i < state.messages.length; i++) {
    const m: ChatMessage = state.messages[i];
    if (m.role === ROLE_USER && m.submissionId === submissionId && m.status === 'failed') {
      continue;
    }
    kept.push(m);
  }
  state.messages = kept;
  state.sending = false;
  return state;
}

export function applyInterruptResult(input: ChatState, status: string): ChatState {
  const state: ChatState = cloneChatState(input);
  state.stopping = false;
  if (status === 'interrupted') {
    state.noticeText = '已请求停止…';
  } else if (status === 'not_interrupted') {
    state.noticeText = '当前没有正在运行的回合';
  }
  return state;
}

export function updateCardState(input: ChatState, key: string, submitting: boolean, errorText: string): ChatState {
  const state: ChatState = cloneChatState(input);
  for (let i = 0; i < state.approvals.length; i++) {
    if (state.approvals[i].key === key) {
      state.approvals[i].submitting = submitting;
      state.approvals[i].errorText = errorText;
      break;
    }
  }
  return state;
}

export function toggleMessageReasoning(input: ChatState, msgId: string): ChatState {
  const state: ChatState = cloneChatState(input);
  const idx: number = findMessageIndexById(state, msgId);
  if (idx >= 0) {
    state.messages[idx].reasoningOpen = !state.messages[idx].reasoningOpen;
  }
  return state;
}

export function toggleMessageTools(input: ChatState, msgId: string): ChatState {
  const state: ChatState = cloneChatState(input);
  const idx: number = findMessageIndexById(state, msgId);
  if (idx >= 0) {
    state.messages[idx].toolsOpen = !state.messages[idx].toolsOpen;
  }
  return state;
}

export function toggleClarifyChoice(input: ChatState, cardKey: string, qid: string, choice: string): ChatState {
  const state: ChatState = cloneChatState(input);
  for (let i = 0; i < state.approvals.length; i++) {
    const card: ApprovalCard = state.approvals[i];
    if (card.key !== cardKey) {
      continue;
    }
    card.errorText = '';
    for (let j = 0; j < card.questions.length; j++) {
      const q: ClarifyQuestion = card.questions[j];
      if (q.qid !== qid) {
        continue;
      }
      if (q.multiSelect) {
        if (hasString(q.selected, choice)) {
          const kept: string[] = [];
          for (let k = 0; k < q.selected.length; k++) {
            if (q.selected[k] !== choice) {
              kept.push(q.selected[k]);
            }
          }
          q.selected = kept;
        } else {
          q.selected.push(choice);
        }
      } else {
        q.selected = [choice];
      }
      q.skipped = false;
      break;
    }
    break;
  }
  return state;
}

export function setClarifyFreeText(input: ChatState, cardKey: string, qid: string, text: string): ChatState {
  const state: ChatState = cloneChatState(input);
  for (let i = 0; i < state.approvals.length; i++) {
    const card: ApprovalCard = state.approvals[i];
    if (card.key !== cardKey) {
      continue;
    }
    for (let j = 0; j < card.questions.length; j++) {
      if (card.questions[j].qid === qid) {
        card.questions[j].freeText = text;
        if (text.length > 0) {
          card.questions[j].skipped = false;
        }
        break;
      }
    }
    break;
  }
  return state;
}

/** 跳过/取消跳过某题（可选/可跳过题不强制回答；清空该题答案）。 */
export function skipClarifyQuestion(input: ChatState, cardKey: string, qid: string, skipped: boolean): ChatState {
  const state: ChatState = cloneChatState(input);
  for (let i = 0; i < state.approvals.length; i++) {
    const card: ApprovalCard = state.approvals[i];
    if (card.key !== cardKey) {
      continue;
    }
    card.errorText = '';
    for (let j = 0; j < card.questions.length; j++) {
      const q: ClarifyQuestion = card.questions[j];
      if (q.qid !== qid) {
        continue;
      }
      if (q.required === true && skipped) {
        break;
      }
      q.skipped = skipped;
      if (skipped) {
        q.selected = [];
        q.freeText = '';
      }
      break;
    }
    break;
  }
  return state;
}

function hasClarifyAnswer(q: ClarifyQuestion): boolean {
  if (q.skipped === true) {
    return false;
  }
  if (q.selected.length > 0) {
    return true;
  }
  return q.freeText.trim().length > 0;
}

/** 必填校验：仅显式 required=true 的题强制回答；可跳过题（默认）不强制。 */
export function clarifyValidationError(card: ApprovalCard): string {
  for (let i = 0; i < card.questions.length; i++) {
    const q: ClarifyQuestion = card.questions[i];
    if (q.required === true && !hasClarifyAnswer(q)) {
      const label: string = q.question.length > 0 ? q.question : ('第 ' + (i + 1).toString() + ' 题');
      return '必填题尚未回答：' + label;
    }
  }
  return '';
}

/** 形态 A（clarify.respond.answer 字符串）：多选按 ", " 拼接；跳过/留空 = ""。 */
export function clarifyAnswerForQuestion(q: ClarifyQuestion): string {
  if (q.skipped === true) {
    return '';
  }
  if (q.selected.length > 0) {
    let out: string = '';
    for (let i = 0; i < q.selected.length; i++) {
      if (i > 0) {
        out += ', ';
      }
      out += q.selected[i];
    }
    return out;
  }
  return q.freeText;
}

/** 形态 B（server request answers 字段）：多选提交数组，单选字符串，跳过/空 = null。 */
export function clarifyAnswerValueForQuestion(q: ClarifyQuestion): Object | null {
  if (q.skipped === true) {
    return null;
  }
  if (q.selected.length > 0) {
    if (q.multiSelect) {
      return q.selected.slice();
    }
    return q.selected[0];
  }
  const text: string = q.freeText.trim();
  return text.length > 0 ? text : null;
}

/** 形态 B answers 映射（qid → string | string[] | null）。 */
export function clarifyAnswersForServer(card: ApprovalCard): Record<string, Object | null> {
  const answers: Record<string, Object | null> = {};
  for (let i = 0; i < card.questions.length; i++) {
    const q: ClarifyQuestion = card.questions[i];
    answers[q.qid] = clarifyAnswerValueForQuestion(q);
  }
  return answers;
}

// ---------- M8：REST 历史兜底合并（不打断流式/乐观消息） ----------

function normalizeTimestampMs(ts: number): number {
  if (ts > 0 && ts < 100000000000) {
    return ts * 1000;
  }
  return ts;
}

function historyFingerprint(role: string, text: string, timestampMs: number): string {
  const normalized: string = text.replace(/\s+/g, ' ').trim();
  return role + '|' + timestampMs.toString() + '|' + normalized;
}

function messageHistoryFingerprint(m: ChatMessage): string {
  return historyFingerprint(m.role, m.text, normalizeTimestampMs(m.timestamp));
}

function historyKeysContain(keys: string[], key: string): boolean {
  for (let i = 0; i < keys.length; i++) {
    if (keys[i] === key) {
      return true;
    }
  }
  return false;
}

function historyHash(s: string): string {
  let h: number = 2166136261;
  for (let i = 0; i < s.length; i++) {
    h = (h ^ s.charCodeAt(i)) * 16777619;
    h = h >>> 0;
  }
  return h.toString(36);
}

/** 开始加载历史（首屏或更早一页）：loading=true、清错误，保留原游标以便失败重试。 */
export function startRestHistory(input: ChatState): ChatState {
  const state: ChatState = cloneChatState(input);
  state.historyLoading = true;
  state.historyError = '';
  return state;
}

/** 历史加载失败：保留 historyHasMore / historyCursor（重试用同一游标）。 */
export function failRestHistory(input: ChatState, message: string): ChatState {
  const state: ChatState = cloneChatState(input);
  state.historyLoading = false;
  const msg: string = message.trim();
  state.historyError = msg.length > 0 ? msg : '加载历史消息失败';
  return state;
}

/**
 * 套用一页 REST 历史（resume 后首屏，或 before_cursor 拉的更早一页）：
 * - 消息前置合并去重（row_id / submission_id / role+timestamp+文本指纹），已有消息保序；
 * - hasMore 仅在 has_more 为真且 next_cursor 非空时为真（无游标不显示「加载更早消息」）；
 * - 不修改 currentAssistantId/segments/streaming/running，不打断流式。
 */
export function applyRestHistoryPage(input: ChatState, page: RestHistoryPage): ChatState {
  const state: ChatState = mergeRestHistory(input, page.messages);
  const cursor: string = typeof page.nextCursor === 'string' ? page.nextCursor.trim() : '';
  state.historyLoading = false;
  state.historyError = '';
  state.historyHasMore = page.hasMore === true && cursor.length > 0;
  state.historyCursor = cursor;
  state.hasLoaded = true;
  return state;
}

/**
 * 合并 GET /api/sessions/{id}/messages 历史：
 * - 仅把本地还没有的 REST 消息前置，已有消息（含流式/乐观发送/失败）原样保留且保序；
 * - 去重键：row_id、submission_id、role+timestamp+文本；
 * - 不修改 currentTurnId/currentAssistantId/segments/streaming 标记。
 */
export function mergeRestHistory(input: ChatState, rest: RestHistoryMessage[]): ChatState {
  const state: ChatState = cloneChatState(input);
  const keys: string[] = [];
  const fps: string[] = [];
  for (let i = 0; i < state.messages.length; i++) {
    const m: ChatMessage = state.messages[i];
    if (m.rowId > 0) {
      keys.push('r:' + m.rowId.toString());
    }
    if (m.submissionId.length > 0) {
      keys.push('s:' + m.submissionId);
    }
    fps.push(messageHistoryFingerprint(m));
  }
  const prepend: ChatMessage[] = [];
  for (let i = 0; i < rest.length; i++) {
    const r: RestHistoryMessage = rest[i];
    const role: string = r.role;
    const text: string = r.text;
    if ((role !== ROLE_USER && role !== ROLE_ASSISTANT) || text.length === 0) {
      continue;
    }
    const tsMs: number = normalizeTimestampMs(r.timestamp);
    const fp: string = historyFingerprint(role, text, tsMs);
    let dup: boolean = false;
    if (r.rowId > 0 && historyKeysContain(keys, 'r:' + r.rowId.toString())) {
      dup = true;
    } else if (r.submissionId.length > 0 && historyKeysContain(keys, 's:' + r.submissionId)) {
      dup = true;
    } else if (historyKeysContain(fps, fp)) {
      dup = true;
    }
    if (dup) {
      continue;
    }
    if (r.rowId > 0) {
      keys.push('r:' + r.rowId.toString());
    }
    if (r.submissionId.length > 0) {
      keys.push('s:' + r.submissionId);
    }
    fps.push(fp);
    let id: string = '';
    if (r.rowId > 0) {
      id = 'row_' + r.rowId.toString();
    } else if (r.submissionId.length > 0) {
      id = 'u_' + r.submissionId;
    } else {
      id = 'rest_' + historyHash(fp);
    }
    const msg: ChatMessage = createMessage(role, id);
    msg.text = text;
    msg.timestamp = tsMs;
    msg.rowId = r.rowId;
    msg.submissionId = r.submissionId;
    msg.status = 'complete';
    msg.streaming = false;
    prepend.push(msg);
  }
  if (prepend.length > 0) {
    state.messages = prepend.concat(state.messages);
    state.hasLoaded = true;
  } else if (rest.length > 0) {
    state.hasLoaded = true;
  }
  return state;
}

export function clearChatError(input: ChatState): ChatState {
  const state: ChatState = cloneChatState(input);
  state.errorText = '';
  return state;
}

export function clearChatNotice(input: ChatState): ChatState {
  const state: ChatState = cloneChatState(input);
  state.noticeText = '';
  return state;
}

export function setChatConnection(input: ChatState, connection: string, detail: string): ChatState {
  const state: ChatState = cloneChatState(input);
  state.connection = connection;
  state.connectionDetail = detail;
  if (connection === 'unauthorized' || connection === 'forbidden') {
    state.errorText = detail;
    state.running = false;
    state.sending = false;
    state.stopping = false;
  }
  return state;
}
