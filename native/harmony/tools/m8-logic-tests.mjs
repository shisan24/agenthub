// M8 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：REST 历史兜底解析/触发条件/合并去重不打断流式、
//       会话列表离线缓存（host+profile、≤200 条关键字段、无正文、清理）、
//       失败消息状态文案/queued/retry 确认/发送中/丢弃、
//       澄清多选（数组对齐）/必填可选/跳过。
// 用法：node tools/m8-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'model/Models.ets'),
  path.join(ets, 'model/ChatModels.ets'),
  path.join(ets, 'state/M8Logic.ets'),
  path.join(ets, 'state/ChatReducer.ets')
];
const outDir = path.join(root, 'entry/build/m8-logic-test');
const outFile = path.join(outDir, 'm8-logic-test.ts');

let bundle = '';
for (const file of files) {
  let src = fs.readFileSync(file, 'utf8');
  src = src.replace(/import\s*\{[\s\S]*?\}\s*from\s*'[^']+';/g, '');
  src = src.replace(/^export\s+/gm, '');
  bundle += src + '\n';
}

const tests = String.raw`
// ---------------- tests ----------------
let passed = 0;
function assert(cond: boolean, msg: string): void {
  if (!cond) {
    throw new Error('ASSERT FAILED: ' + msg);
  }
}
function ok(name: string): void {
  passed++;
  console.log('ok ' + passed.toString() + ' - ' + name);
}
function ev0(state: any, type: string, payload: any, seq: number): any {
  return reduceChatEvent(state, { type: type, sessionId: state.sessionId, payload: payload, seq: seq }).state;
}

// 1. REST 历史解析：{messages}/{items}/裸数组、role/kind、content/text、时间戳秒/ISO
{
  const body = JSON.stringify({
    messages: [
      { role: 'user', content: '帮我看下这份合同第三条', timestamp: 1800000001.0 },
      { kind: 'assistant', text: '第三条约定：甲方应在 2026-01-15 前付款。', created_at: '2026-01-02T03:04:05Z' },
      { role: 'assistant', content: [{ type: 'text', text: '多段' }, { type: 'text', text: '拼接' }], timestamp: 1800000003 },
      { role: 'system', content: '忽略的非对话角色' },
      { role: 'user', content: '' }
    ]
  });
  const msgs = parseRestMessages(body);
  assert(msgs.length === 3, 'messages parsed (skip system/empty)');
  assert(msgs[0].role === 'user' && msgs[0].text === '帮我看下这份合同第三条', 'role/content');
  assert(msgs[0].timestamp === 1800000001000, 'seconds timestamp -> ms');
  assert(msgs[1].role === 'assistant' && msgs[1].text.indexOf('2026-01-15') >= 0, 'kind + text fallback');
  assert(msgs[1].timestamp > 100000000000, 'created_at ISO parsed to ms');
  assert(msgs[2].text === '多段拼接', 'content parts joined');

  const items = parseRestMessages(JSON.stringify({ items: [{ role: 'user', text: 'items', timestamp: 2 }] }));
  assert(items.length === 1 && items[0].text === 'items' && items[0].timestamp === 2000, 'items envelope');
  const rawArr = parseRestMessages(JSON.stringify([{ role: 'assistant', content: '裸数组' }]));
  assert(rawArr.length === 1 && rawArr[0].text === '裸数组', 'bare array');
  const withIds = parseRestMessages(JSON.stringify([{ role: 'user', text: 'x', row_id: 77, submission_id: 'sub_1' }]));
  assert(withIds[0].rowId === 77 && withIds[0].submissionId === 'sub_1', 'row_id/submission_id');
  assert(parseRestMessages('not json').length === 0 && parseRestMessages('{}').length === 0, 'invalid -> []');
  assert(restMessagesPath('s_4f1c8a2b') === '/api/sessions/s_4f1c8a2b/messages?limit=100&order=latest', 'messages path');
  assert(restMessagesPath('a/b c') === '/api/sessions/a%2Fb%20c/messages?limit=100&order=latest', 'messages path encode');
  ok('rest messages parse + path');
}

// 2. 何时需要 REST 兜底：省略/缺失/空（count>0）/少于 message_count；满/新建空会话不需要
{
  assert(snapshotNeedsRestHistory({ messages_omitted: true, message_count: 4, messages: [] }) === true, 'omitted -> fetch');
  assert(snapshotNeedsRestHistory({ message_count: 4 }) === true, 'messages missing -> fetch');
  assert(snapshotNeedsRestHistory({ message_count: 4, messages: [] }) === true, 'empty with count>0 -> fetch');
  assert(snapshotNeedsRestHistory({ messages: [] }) === true, 'empty with unknown count -> fetch');
  assert(snapshotNeedsRestHistory({ message_count: 4, messages: [{ role: 'user', content: 'a' }, { role: 'assistant', content: 'b' }] }) === true,
    'fewer than message_count -> fetch');
  assert(snapshotNeedsRestHistory({ message_count: 2, messages: [{ role: 'user', content: 'a' }, { role: 'assistant', content: 'b' }] }) === false,
    'full snapshot -> no fetch');
  assert(snapshotNeedsRestHistory({ message_count: 0, messages: [] }) === false, 'new empty session -> no fetch');
  assert(snapshotNeedsRestHistory({ message_count: 4, messages_omitted: false, messages: [{ role: 'user', content: 'a' }] }) === true,
    'message_count mismatch -> fetch');
  ok('snapshotNeedsRestHistory');
}

// 3. mergeRestHistory：前置缺失历史 + 去重（row_id/submission_id/文本指纹），不打断流式与乐观消息
{
  let st: ChatState = createEmptyChatState('s_1', '合同');
  const snap: ResumeSnapshot = {
    session_id: 's_1', message_count: 2,
    messages: [
      { role: 'user', content: '第二条', timestamp: 1800000002, row_id: 1842, submission_id: 'sub_b' },
      { role: 'assistant', content: '好的', timestamp: 1800000003, row_id: 1843 }
    ],
    running: true, revision: 1, execution_generation: 2, last_sequence: 10
  };
  st = applyResumeSnapshot(st, snap);
  st = ev0(st, 'message.start', { turn_id: 't_run' }, 11);
  st = ev0(st, 'message.delta', { text: '正在回复', turn_id: 't_run', segment: 0, offset: 0 }, 12);
  st = applyOptimisticUserMessage(st, 'sub_new', '刚发的问题');
  const beforeAssistantId = st.currentAssistantId;
  const beforeSegments = st.segments.length;

  const rest: RestHistoryMessage[] = [
    { role: 'user', text: '第一条', timestamp: 1800000001000, rowId: 1841, submissionId: 'sub_a' },
    { role: 'assistant', text: '第一条回复', timestamp: 1800000001500, rowId: 1844, submissionId: '' },
    { role: 'user', text: '第二条', timestamp: 1800000002000, rowId: 1842, submissionId: 'sub_b' },
    { role: 'assistant', text: '好的', timestamp: 1800000003000, rowId: 0, submissionId: '' },
    { role: 'assistant', text: '第一条回复', timestamp: 1800000001500, rowId: 0, submissionId: '' }
  ];
  const merged = mergeRestHistory(st, rest);
  assert(merged.messages.length === st.messages.length + 2, 'only missing 2 prepended (dedupe row/meta/text)');
  assert(merged.messages[0].text === '第一条' && merged.messages[1].text === '第一条回复', 'older messages prepended in order');
  assert(merged.messages[merged.messages.length - 1].submissionId === 'sub_new', 'optimistic sent message kept at end');
  const streamingMsg = merged.messages[merged.messages.length - 2];
  assert(streamingMsg.streaming === true && streamingMsg.status === 'streaming', 'streaming message not interrupted');
  assert(merged.currentAssistantId === beforeAssistantId && merged.segments.length === beforeSegments,
    'current assistant/segments preserved');
  assert(merged.running === true && merged.sending === true, 'running/sending preserved');
  assert(merged.hasLoaded === true, 'hasLoaded');

  const bySub = mergeRestHistory(st, [
    { role: 'user', text: '内容不同但同提交编号', timestamp: 1800000009, rowId: 0, submissionId: 'sub_b' }
  ]);
  assert(bySub.messages.length === st.messages.length, 'dedupe by submission_id');

  const emptyState: ChatState = createEmptyChatState('s_2', '');
  const filled = mergeRestHistory(emptyState, [
    { role: 'user', text: 'REST 历史', timestamp: 1800000001000, rowId: 1, submissionId: '' }
  ]);
  assert(filled.messages.length === 1 && filled.messages[0].text === 'REST 历史' && filled.hasLoaded === true, 'fallback fills empty state');
  assert(filled.messages[0].status === 'complete' && filled.messages[0].rowId === 1, 'rest message complete/rowId');
  ok('mergeRestHistory dedupe + streaming safe');
}

// 4. 会话列表离线缓存：≤200 条关键字段、无正文、host+profile 隔离、清理某台电脑
{
  const big: SessionItem[] = [];
  for (let i = 0; i < 250; i++) {
    big.push({
      id: 's_' + i.toString(), title: 'T' + i.toString(), message_count: i, running: false,
      last_active_at: 1000 + i, started_at: 900 + i, source: 'tool', model: 'm', profile: 'default',
      pinned: i === 0, archived: false, secret: 'SECRET_BODY_DO_NOT_CACHE'
    } as any);
  }
  const slim = slimSessionsForCache(big);
  assert(slim.length === 200, 'cap 200');
  assert(slim[0].id === 's_0' && slim[199].id === 's_199', 'keeps first 200');
  assert(JSON.stringify(slim).indexOf('SECRET_BODY') < 0, 'no body/unknown fields cached');
  assert((slim[0].title || '').length <= 200, 'title capped');
  const longTitle = slimSessionForCache({ id: 'x', title: 'a'.repeat(500) });
  assert((longTitle.title || '').length === 200, 'title truncated 200');

  let storeRaw = '';
  storeRaw = upsertSessionCacheStore(storeRaw, 'hostA', 'default', [big[0], big[1]], 111);
  storeRaw = upsertSessionCacheStore(storeRaw, 'hostA', 'work', [big[2]], 222);
  storeRaw = upsertSessionCacheStore(storeRaw, 'hostB', 'default', [big[3]], 333);
  const aDefault = readSessionCacheEntryFromStore(storeRaw, 'hostA', 'default');
  const aWork = readSessionCacheEntryFromStore(storeRaw, 'hostA', 'work');
  const bDefault = readSessionCacheEntryFromStore(storeRaw, 'hostB', 'default');
  assert(aDefault !== null && aDefault.sessions.length === 2 && aDefault.at === 111, 'hostA/default cache');
  assert(aWork !== null && aWork.sessions.length === 1 && aWork.sessions[0].id === 's_2', 'hostA/work isolated');
  assert(bDefault !== null && bDefault.sessions[0].id === 's_3', 'hostB isolated');
  assert(readSessionCacheEntryFromStore(storeRaw, 'hostA', 'other') === null, 'missing scope -> null');
  assert(sessionCacheScope(' hostA ', '') === 'hostA:default', 'scope default profile');

  // 同作用域再次写入：整体替换（旧项清掉）
  storeRaw = upsertSessionCacheStore(storeRaw, 'hostA', 'default', [big[5]], 444);
  const replaced = readSessionCacheEntryFromStore(storeRaw, 'hostA', 'default');
  assert(replaced !== null && replaced.sessions.length === 1 && replaced.sessions[0].id === 's_5' && replaced.at === 444,
    'same scope replaced');
  // 清理 hostA：两个 profile 都清，hostB 保留
  const afterClear = removeSessionCacheHostFromStore(storeRaw, 'hostA');
  assert(readSessionCacheEntryFromStore(afterClear, 'hostA', 'default') === null &&
    readSessionCacheEntryFromStore(afterClear, 'hostA', 'work') === null, 'hostA cache cleared');
  assert(readSessionCacheEntryFromStore(afterClear, 'hostB', 'default') !== null, 'hostB kept');
  // 损坏/空数据
  assert(parseSessionCacheEntries('broken').length === 0 && parseSessionCacheEntries('').length === 0, 'corrupt -> empty');
  assert(parseSessionCacheEntries(JSON.stringify({ version: 1, entries: [{ scope: 'h:p', at: 1, sessions: [{ id: '' }, { id: 'ok', title: '>=200' }] }] }))[0].sessions.length === 1,
    'invalid session rows dropped');
  ok('session offline cache (200 cap, no body, host+profile, clear host)');
}

// 5. 失败消息 / queued 文案 / 重试确认 / 重试与丢弃状态转移
{
  assert(messageStatusLabel('sending', '') === '发送中…', 'sending label');
  assert(messageStatusLabel('queued', '') === '排队中', 'queued label');
  assert(messageStatusLabel('failed', 'failed') === '发送失败（已被拒绝）', 'failed label');
  assert(messageStatusLabel('failed', 'unknown') === '发送失败（回执不明）', 'unknown label');
  assert(messageStatusLabel('complete', '') === '', 'complete no label');
  assert(retryNeedsConfirm('unknown') === true && retryNeedsConfirm('failed') === false, 'only unknown needs confirm');

  let st: ChatState = createEmptyChatState('s', 't');
  st = applyOptimisticUserMessage(st, 'sub_x', '你好');
  st = markSendFailed(st, 'sub_x', '发送失败（回执不明，已存入发件箱）：超时', 'unknown');
  assert(st.messages[0].status === 'failed' && st.messages[0].outboxStatus === 'unknown', 'unknown failure recorded');
  st = markMessageSending(st, 'sub_x');
  assert(st.messages[0].status === 'sending' && st.messages[0].outboxStatus === '' && st.sending === true,
    'retry enters sending');
  st = markSendFailed(st, 'sub_x', '重试失败', 'failed');
  assert(st.messages[0].outboxStatus === 'failed', 'failure kind updated');
  const removed = removeFailedMessage(st, 'sub_x');
  assert(removed.messages.length === 0, 'discard removes failed bubble');

  let q: ChatState = createEmptyChatState('s', 't');
  q = applyOptimisticUserMessage(q, 'sub_q', '排队');
  q = applyPromptSubmitResult(q, 'sub_q', { status: 'queued', user_row_id: 5, execution_generation: 3 });
  assert(q.messages[0].status === 'queued' && q.noticeText.indexOf('排队') >= 0, 'queued status + notice');
  assert(messageStatusLabel(q.messages[0].status, q.messages[0].outboxStatus) === '排队中', 'queued label in message');
  ok('failed/queued labels + retry/discard transitions');
}

// 6. 澄清：多选 checkbox 状态 + 必填/可选/跳过 + 形态 B answers 数组对齐 + 形态 A 字符串
{
  let st: ChatState = createEmptyChatState('s_clar', 't');
  const snap: ResumeSnapshot = {
    session_id: 's_clar', revision: 1, execution_generation: 7, last_sequence: 3,
    open_requests: [{
      id: 'req_c1', request_id: 'req_c1', method: 'clarify', session_id: 's_clar',
      params: {
        session_id: 's_clar',
        questions: [
          { qid: 'q0', question: '要哪些条款？', choices: ['付款', '违约', '保密'], multi_select: true, required: true },
          { qid: 'q1', question: '备注？', choices: [], multi_select: false },
          { qid: 'q2', question: '是否加急？', choices: ['是', '否'], multi_select: false, optional: false },
          { qid: 'q3', question: '选填多选', choices: ['A', 'B'], multi_select: true, optional: true }
        ]
      }
    }]
  };
  st = applyResumeSnapshot(st, snap);
  const cardKey = st.approvals[0].key;
  const qs = st.approvals[0].questions;
  assert(qs.length === 4, '4 questions');
  assert(qs[0].required === true && qs[0].multiSelect === true, 'q0 required multi');
  assert(qs[1].required === false, 'default optional (skippable)');
  assert(qs[2].required === true, 'optional:false -> required');
  assert(qs[3].required === false && qs[3].multiSelect === true, 'optional:true -> not required');

  st = toggleClarifyChoice(st, cardKey, 'q0', '付款');
  st = toggleClarifyChoice(st, cardKey, 'q0', '违约');
  assert(st.approvals[0].questions[0].selected.join(',') === '付款,违约', 'multi-select accumulates');
  assert(clarifyAnswerForQuestion(st.approvals[0].questions[0]) === '付款, 违约', 'form A joins with comma');
  const serverAnswers = clarifyAnswersForServer(st.approvals[0]);
  assert(Array.isArray(serverAnswers['q0']) && (serverAnswers['q0'] as string[]).length === 2,
    'form B multi answer is array');
  assert(serverAnswers['q1'] === null, 'unanswered optional -> null');
  assert(clarifyValidationError(st.approvals[0]).indexOf('是否加急') >= 0, 'required q2 unanswered blocks');

  st = toggleClarifyChoice(st, cardKey, 'q2', '是');
  assert(clarifyValidationError(st.approvals[0]) === '', 'all required answered');
  const answers2 = clarifyAnswersForServer(st.approvals[0]);
  assert(answers2['q2'] === '是', 'form B single answer is string');

  // 可选题显式跳过：清空答案，answers=null；必填题不可跳过
  st = skipClarifyQuestion(st, cardKey, 'q3', true);
  assert(st.approvals[0].questions[3].skipped === true, 'optional skipped');
  st = skipClarifyQuestion(st, cardKey, 'q0', true);
  assert(st.approvals[0].questions[0].skipped === false && st.approvals[0].questions[0].selected.length === 2,
    'required cannot be skipped');

  // 跳过可选题 q3（空题）→ null；跳过 q0 之后（模拟可选 q0）→ form A ''
  const skippedOptional = skipClarifyQuestion(st, cardKey, 'q3', true);
  const ans3 = clarifyAnswersForServer(skippedOptional.approvals[0]);
  assert(ans3['q3'] === null, 'skipped multi -> null in form B');
  assert(clarifyAnswerForQuestion(skippedOptional.approvals[0].questions[3]) === '', 'skipped -> empty in form A');

  // 自由文本：必填/可选 + 清空跳过
  let st2: ChatState = createEmptyChatState('s2', 't');
  st2 = applyResumeSnapshot(st2, {
    session_id: 's2', open_requests: [{
      id: 'req_c2', request_id: 'req_c2', method: 'clarify', session_id: 's2',
      params: {
        session_id: 's2',
        questions: [
          { qid: 'q0', question: '补充说明', choices: [], multi_select: false, required: true },
          { qid: 'q1', question: '可选说明', choices: [], multi_select: false }
        ]
      }
    }]
  });
  const k2 = st2.approvals[0].key;
  assert(clarifyValidationError(st2.approvals[0]).indexOf('补充说明') >= 0, 'required free-text unanswered');
  st2 = setClarifyFreeText(st2, k2, 'q0', '加一条');
  assert(clarifyValidationError(st2.approvals[0]) === '', 'required free-text answered');
  st2 = skipClarifyQuestion(st2, k2, 'q1', true);
  const ans4 = clarifyAnswersForServer(st2.approvals[0]);
  assert(ans4['q0'] === '加一条' && ans4['q1'] === null, 'free-text + skip answers');
  st2 = toggleClarifyChoice(st2, k2, 'q1', 'x');
  assert(st2.approvals[0].questions[1].skipped === false, 'selecting clears skipped flag');
  ok('clarify multi-select + required/optional + skip + array answers');
}

// 7. 澄清事件形态 A（单题/多题）也可跳过：空串
{
  let st: ChatState = createEmptyChatState('s_ev', 't');
  st = ev0(st, 'clarify.request', {
    prompt_id: 'p_ev', execution_generation: 3, kind: 'clarify',
    question: '付款日期用哪个？', choices: ['2026-01-15', '2026-02-01'], multi_select: false
  }, 1);
  assert(st.approvals.length === 1 && st.approvals[0].form === 'event', 'event clarify card');
  const key = st.approvals[0].key;
  st = skipClarifyQuestion(st, key, 'q0', true);
  assert(st.approvals[0].questions[0].skipped === true, 'event optional question skipped');
  assert(clarifyAnswerForQuestion(st.approvals[0].questions[0]) === '', 'event skip -> empty answer');
  assert(clarifyValidationError(st.approvals[0]) === '', 'optional skip not blocked');
  ok('clarify event form skip');
}

// 8. REST 分页（order=latest / limit / before_cursor / pagination.next_cursor）：参数、解析、合并去重与 has_more
{
  // 8.1 路径参数：默认 limit=100 + order=latest；before_cursor 编码；limit 限制 1..500；空游标不带参数
  assert(REST_HISTORY_PAGE_SIZE === 100, 'page size 100');
  assert(restMessagesPath('s_1', 100) === '/api/sessions/s_1/messages?limit=100&order=latest', 'paged path default');
  assert(restMessagesPath('s_1', 100, '   ') === '/api/sessions/s_1/messages?limit=100&order=latest', 'blank cursor omitted');
  assert(restMessagesPath('s_1', 0) === '/api/sessions/s_1/messages?limit=1&order=latest', 'limit lower clamp 1');
  assert(restMessagesPath('s_1', 999) === '/api/sessions/s_1/messages?limit=500&order=latest', 'limit upper clamp 500');
  assert(restMessagesPath('s_1', 50, 'cur/1 a') === '/api/sessions/s_1/messages?limit=50&order=latest&before_cursor=cur%2F1%20a',
    'before_cursor appended + encoded');

  // 8.2 解析 pagination（字段缺失/畸形宽容；有效 hasMore 需 has_more 为真且 next_cursor 非空）
  const page1 = parseRestHistoryPage(JSON.stringify({
    messages: [
      { role: 'user', content: 'u101', timestamp: 1800000101, row_id: 101, submission_id: 'sub_101' },
      { role: 'assistant', content: 'a102', timestamp: 1800000102, row_id: 102 }
    ],
    pagination: { limit: 100, offset: 0, order: 'latest', returned: 2, has_more: true, next_cursor: 'cursor_1' }
  }));
  assert(page1.messages.length === 2 && page1.hasMore === true && page1.nextCursor === 'cursor_1', 'page has_more + next_cursor');
  const noCursor = parseRestHistoryPage(JSON.stringify({ messages: [], pagination: { has_more: true } }));
  assert(noCursor.hasMore === false && noCursor.nextCursor === '', 'has_more without cursor -> not loadable');
  const noMore = parseRestHistoryPage(JSON.stringify({ messages: [], pagination: { has_more: false, next_cursor: 'c' } }));
  assert(noMore.hasMore === false && noMore.nextCursor === 'c', 'has_more false + cursor -> no more');
  const noPag = parseRestHistoryPage(JSON.stringify({ messages: [{ role: 'user', text: 'x', timestamp: 1 }] }));
  assert(noPag.messages.length === 1 && noPag.hasMore === false && noPag.nextCursor === '', 'pagination missing tolerated');
  const badPag = parseRestHistoryPage(JSON.stringify({ messages: [], pagination: 'oops', has_more: 1, next_cursor: 42 }));
  assert(badPag.hasMore === true && badPag.nextCursor === '42', 'non-object pagination falls back to top-level; numeric cursor -> string');
  const strFlag = parseRestHistoryPage(JSON.stringify({ items: [{ role: 'user', text: 'y', timestamp: 2 }], pagination: { has_more: 'true', next_cursor: ' c2 ' } }));
  assert(strFlag.hasMore === true && strFlag.nextCursor === 'c2' && strFlag.messages.length === 1, 'string has_more + trimmed cursor + items');
  assert(parseRestHistoryPage('not json').hasMore === false && parseRestHistoryPage('not json').messages.length === 0, 'invalid json -> empty page');

  // 8.3 状态：resume 重置分页；start/fail 保留游标；apply 设置 hasMore/nextCursor
  let st: ChatState = createEmptyChatState('s_p', '分页');
  st.historyHasMore = true; st.historyCursor = 'old'; st.historyError = 'x';
  st = applyResumeSnapshot(st, { session_id: 's_p', message_count: 102, messages: [
    { role: 'user', content: 'u101', timestamp: 1800000101, row_id: 101, submission_id: 'sub_101' },
    { role: 'assistant', content: 'a102', timestamp: 1800000102, row_id: 102 }
  ] });
  assert(st.historyHasMore === false && st.historyCursor === '' && st.historyLoading === false && st.historyError === '',
    'resume resets pagination');
  st = startRestHistory(st);
  assert(st.historyLoading === true && st.historyError === '', 'historyStarted');
  st = failRestHistory(st, '');
  assert(st.historyLoading === false && st.historyError === '加载历史消息失败', 'historyFailed default message');
  st = startRestHistory(st);
  st = applyRestHistoryPage(st, { messages: [], hasMore: true, nextCursor: 'cursor_1' });
  assert(st.historyLoading === false && st.historyError === '' && st.historyHasMore === true && st.historyCursor === 'cursor_1',
    'initial page sets cursor/has_more');
  st = applyRestHistoryPage(st, { messages: [], hasMore: true, nextCursor: '' });
  assert(st.historyHasMore === false && st.historyCursor === '', 'empty cursor disables hasMore');

  // 8.4 更早一页前置合并去重：无重叠、顺序正确、已有流式/乐观消息不动
  let cst: ChatState = createEmptyChatState('s_c', '分页合并');
  cst = applyResumeSnapshot(cst, { session_id: 's_c', message_count: 4, messages: [
    { role: 'user', content: 'u103', timestamp: 1800000103, row_id: 103, submission_id: 'sub_103' },
    { role: 'assistant', content: 'a104', timestamp: 1800000104, row_id: 104 }
  ] });
  cst = ev0(cst, 'message.start', { turn_id: 't_pg' }, 5);
  cst = ev0(cst, 'message.delta', { text: '流式中', turn_id: 't_pg', segment: 0, offset: 0 }, 6);
  cst = applyOptimisticUserMessage(cst, 'sub_new', '新消息');
  const streamIdBefore = cst.currentAssistantId;
  const segCountBefore = cst.segments.length;

  // 首屏（最新一页）：101..104，含已存在的 103/104
  cst = startRestHistory(cst);
  cst = applyRestHistoryPage(cst, {
    messages: [
      { role: 'user', text: 'u101', timestamp: 1800000101000, rowId: 101, submissionId: 'sub_101' },
      { role: 'assistant', text: 'a102', timestamp: 1800000102000, rowId: 102, submissionId: '' },
      { role: 'user', text: 'u103', timestamp: 1800000103000, rowId: 103, submissionId: 'sub_103' },
      { role: 'assistant', text: 'a104', timestamp: 1800000104000, rowId: 104, submissionId: '' }
    ],
    hasMore: true, nextCursor: 'cursor_2'
  });
  assert(cst.messages.length === 6, 'initial page adds only missing rows (2) + existing 2 + stream + optimistic');
  assert(cst.messages[0].text === 'u101' && cst.messages[1].text === 'a102' && cst.messages[2].text === 'u103' && cst.messages[3].text === 'a104',
    'initial page prepended in order, existing kept');
  assert(cst.historyHasMore === true && cst.historyCursor === 'cursor_2' && cst.historyLoading === false && cst.hasLoaded === true,
    'pagination state after first page');

  // 更早一页（before_cursor=cursor_2）：99..102，与 101/102 重叠
  cst = startRestHistory(cst);
  cst = applyRestHistoryPage(cst, {
    messages: [
      { role: 'user', text: 'u99', timestamp: 1800000099000, rowId: 99, submissionId: 'sub_99' },
      { role: 'assistant', text: 'a100', timestamp: 1800000100000, rowId: 100, submissionId: '' },
      { role: 'user', text: 'u101', timestamp: 1800000101000, rowId: 101, submissionId: 'sub_101' },
      { role: 'assistant', text: 'a102', timestamp: 1800000102000, rowId: 102, submissionId: '' }
    ],
    hasMore: true, nextCursor: 'cursor_3'
  });
  assert(cst.messages.length === 8, 'older page dedupes overlap (2 new)');
  assert(cst.messages[0].text === 'u99' && cst.messages[1].text === 'a100' && cst.messages[2].text === 'u101' && cst.messages[3].text === 'a102',
    'older page prepended, no duplicates');
  const ids: string[] = cst.messages.map((m: ChatMessage) => m.id);
  assert(new Set(ids).size === ids.length, 'no duplicate message ids');
  assert(cst.currentAssistantId === streamIdBefore && cst.segments.length === segCountBefore && cst.running === true,
    'streaming cursor/segments untouched by pagination');
  const tailMsg: ChatMessage = cst.messages[cst.messages.length - 1];
  assert(tailMsg.submissionId === 'sub_new' && cst.messages[cst.messages.length - 2].text === '流式中',
    'optimistic + streaming kept at tail');
  assert(cst.historyCursor === 'cursor_3' && cst.historyHasMore === true, 'cursor advanced to next page');

  // 最后一页：has_more=false、无 next_cursor
  cst = startRestHistory(cst);
  cst = applyRestHistoryPage(cst, {
    messages: [{ role: 'user', text: 'u98', timestamp: 1800000098000, rowId: 98, submissionId: 'sub_98' }],
    hasMore: false, nextCursor: ''
  });
  assert(cst.messages.length === 9 && cst.messages[0].text === 'u98', 'last page prepended');
  assert(cst.historyHasMore === false && cst.historyCursor === '', 'last page clears has_more');

  // 失败重试：保留游标/has_more，重试从同一游标开始
  let retrySt: ChatState = applyRestHistoryPage(createEmptyChatState('s_r', ''), {
    messages: [{ role: 'user', text: 'u1', timestamp: 1800000001000, rowId: 1, submissionId: '' }],
    hasMore: true, nextCursor: 'cur_r'
  });
  retrySt = startRestHistory(retrySt);
  retrySt = failRestHistory(retrySt, '网络请求失败');
  assert(retrySt.historyError === '网络请求失败' && retrySt.historyLoading === false &&
    retrySt.historyHasMore === true && retrySt.historyCursor === 'cur_r' && retrySt.messages.length === 1,
    'failure keeps cursor + messages for retry');
  retrySt = startRestHistory(retrySt);
  assert(retrySt.historyError === '' && retrySt.historyHasMore === true && retrySt.historyCursor === 'cur_r',
    'retry starts with same cursor');
  ok('REST pagination params + next_cursor + prepend dedupe + has_more');
}
`;

const code = bundle + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m8-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
