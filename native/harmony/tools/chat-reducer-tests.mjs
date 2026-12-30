// 本地 reducer 纯函数测试：把 ArkTS 纯逻辑文件（ChatModels.ets + ChatReducer.ets）
// 拼成一个 Node 可直接运行的 TS 文件（Node 26 原生 type stripping），逐条断言。
// 用法：node tools/chat-reducer-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const modelsPath = path.join(root, 'entry/src/main/ets/model/ChatModels.ets');
const reducerPath = path.join(root, 'entry/src/main/ets/state/ChatReducer.ets');
const outDir = path.join(root, 'entry/build/reducer-test');
const outFile = path.join(outDir, 'chat-reducer-test.ts');

let models = fs.readFileSync(modelsPath, 'utf8');
let reducer = fs.readFileSync(reducerPath, 'utf8');
// 去掉跨文件 import（拼成单模块后类型与函数都在同一作用域）
reducer = reducer.replace(/import\s*\{[\s\S]*?\}\s*from\s*'\.\.\/model\/ChatModels';/, '');
// 去掉 export（避免重复导出冲突；单模块内直接可见）
models = models.replace(/^export\s+/gm, '');
reducer = reducer.replace(/^export\s+/gm, '');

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
function ev(state: ChatState, type: string, payload: ChatEventPayload, seq: number): ReduceOutcome {
  return reduceChatEvent(state, { type: type, sessionId: state.sessionId, payload: payload, seq: seq });
}

// 1. delta 去重 + text:null 边界 + 正常追加
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', 't');
  st = ev(st, 'message.start', { turn_id: 't_58ab' }, 101).state;
  let o: ReduceOutcome = ev(st, 'message.delta', { text: '第三条', turn_id: 't_58ab', segment: 0, offset: 0 }, 102);
  assert(o.state.messages[0].text === '第三条', 'first delta appended');
  o = ev(o.state, 'message.delta', { text: '第三条', turn_id: 't_58ab', segment: 0, offset: 0 }, 103);
  assert(o.state.messages[0].text === '第三条', 'duplicate offset dropped');
  o = ev(o.state, 'message.delta', { text: null, turn_id: 't_58ab', segment: 0, offset: 3 }, 104);
  assert(o.state.messages[0].text === '第三条', 'text:null boundary is no-op');
  assert(o.needsResume === false, 'text:null is not a gap');
  o = ev(o.state, 'message.delta', { text: '约定：', turn_id: 't_58ab', segment: 0, offset: 3 }, 105);
  assert(o.state.messages[0].text === '第三条约定：', 'delta at offset==have appends');
  ok('delta dedupe + text:null boundary');
}

// 2. gap：首块 offset>0 触发一次 resume；快照重同步清 gap
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', 't');
  st = ev(st, 'message.start', { turn_id: 't_gap' }, 1).state;
  let o: ReduceOutcome = ev(st, 'message.delta', { text: '应当先付款。', turn_id: 't_gap', segment: 0, offset: 140 }, 2);
  assert(o.needsResume === true, 'gap requests resume');
  assert(o.state.messages[0].text === '', 'gap does not stitch text');
  assert(o.state.gapPending === true, 'gapPending set');
  o = ev(o.state, 'message.delta', { text: '更多', turn_id: 't_gap', segment: 0, offset: 145 }, 3);
  assert(o.needsResume === false, 'gap triggers resume once');
  assert(o.state.messages[0].text === '', 'still no stitching while gap pending');
  const snap: ResumeSnapshot = {
    session_id: 's_4f1c8a2b',
    messages: [{ role: 'assistant', content: '第三条约定：甲方应在 2026-01-15 前付款。', timestamp: 1800000002, row_id: 1842 }],
    running: false, revision: 12, execution_generation: 7, prompts: [], open_requests: [], last_sequence: 125
  };
  let st2: ChatState = applyResumeSnapshot(o.state, snap);
  assert(st2.gapPending === false, 'snapshot clears gapPending');
  assert(st2.messages.length === 1 && st2.messages[0].text.indexOf('2026-01-15') >= 0, 'snapshot replaces messages');
  ok('delta gap -> needsResume once; resume clears gap');
}

// 3. message.complete 终局覆盖 + 绑定 row_id
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', 't');
  st = applyOptimisticUserMessage(st, 'sub_1', '帮我看下这份合同第三条');
  st = ev(st, 'message.start', { turn_id: 't_58ab' }, 101).state;
  let o: ReduceOutcome = ev(st, 'message.delta', { text: '第三条约定：', turn_id: 't_58ab', segment: 0, offset: 0 }, 102);
  o = ev(o.state, 'message.complete', {
    text: '第三条约定：甲方应在 2026-01-15 前付款。', status: 'complete',
    persisted_turn: { row_ids: [1842], complete: true, user_row_id: 1841, final_assistant_row_id: 1842 }
  }, 109);
  const asst: ChatMessage = o.state.messages[1];
  assert(asst.text === '第三条约定：甲方应在 2026-01-15 前付款。', 'complete overrides text');
  assert(asst.streaming === false, 'complete clears streaming');
  assert(o.state.running === false, 'complete clears busy');
  assert(asst.rowId === 1842, 'complete binds assistant row_id');
  assert(o.state.messages[0].rowId === 1841, 'complete binds user row_id');
  assert(o.state.messages[0].submissionId === 'sub_1', 'optimistic submission_id kept');
  ok('message.complete overrides text + row binding');
}

// 4. 审批形态 A + settled tombstone（迟到重放不复活）
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', 't');
  const req: ChatEventPayload = {
    kind: 'approval', prompt_id: 'p_2b91', execution_generation: 7,
    choices: ['once', 'session', 'always', 'deny'], command: 'rm -rf ./tmp/build',
    description: '删除构建目录', approval_kind: 'command', tool_name: 'terminal', deadline_at: 1800000300
  };
  let o: ReduceOutcome = ev(st, 'approval.request', req, 120);
  assert(o.state.approvals.length === 1, 'approval.request adds card');
  assert(o.state.approvals[0].form === 'event' && o.state.approvals[0].promptId === 'p_2b91', 'event form prompt_id');
  assert(o.state.approvals[0].executionGeneration === 7, 'execution_generation kept');
  o = ev(o.state, 'approval.settled', { prompt_id: 'p_2b91' }, 121);
  assert(o.state.approvals.length === 0, 'settled removes card');
  assert(o.state.tombstonePromptIds.indexOf('p_2b91') >= 0, 'settled adds tombstone');
  // 迟到重放（seq 更大，避免被 seq 去重直接拦下）
  o = ev(o.state, 'approval.request', req, 130);
  assert(o.state.approvals.length === 0, 'replayed approval.request does not revive card');
  ok('approval event + settled tombstone');
}

// 5. 审批形态 B server request + request.cancel + tombstone
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', 't');
  const frame: ServerRequestFrame = {
    id: 'req_88f1', method: 'approval',
    params: { session_id: 's_4f1c8a2b', request_id: 'req_88f1', command: 'rm -rf ./tmp/build',
      description: '删除构建目录', choices: ['once', 'session', 'always', 'deny'], tool_name: 'terminal', kind: 'command' }
  };
  let o: ReduceOutcome = reduceServerRequest(st, frame);
  assert(o.state.approvals.length === 1, 'server request adds card');
  assert(o.state.approvals[0].form === 'server' && o.state.approvals[0].rpcId === 'req_88f1', 'server form keeps frame id');
  o = ev(o.state, 'request.cancel', { id: 'req_88f1' }, 200);
  assert(o.state.approvals.length === 0, 'request.cancel removes server card');
  assert(o.state.tombstoneRequestIds.indexOf('req_88f1') >= 0, 'request.cancel tombstones request id');
  o = reduceServerRequest(o.state, frame);
  assert(o.state.approvals.length === 0, 'replayed server request does not revive card');
  ok('server request card + request.cancel tombstone');
}

// 6. clarify 事件（单题）+ settled；多题 open_requests 快照
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', 't');
  let o: ReduceOutcome = ev(st, 'clarify.request', {
    prompt_id: 'p_5d20', execution_generation: 7, kind: 'clarify',
    question: '付款日期用哪个？', choices: ['2026-01-15', '2026-02-01'], multi_select: false, timeout_s: 300
  }, 121);
  assert(o.state.approvals.length === 1, 'clarify card added');
  assert(o.state.approvals[0].questions.length === 1 && o.state.approvals[0].questions[0].qid === 'q0', 'single clarify question qid=q0');
  assert(o.state.approvals[0].questions[0].choices.length === 2, 'clarify choices mapped');
  o = ev(o.state, 'clarify.settled', { prompt_id: 'p_5d20' }, 122);
  assert(o.state.approvals.length === 0, 'clarify settled removes');
  o = ev(o.state, 'clarify.request', {
    prompt_id: 'p_5d20', execution_generation: 7, kind: 'clarify',
    question: '付款日期用哪个？', choices: ['2026-01-15', '2026-02-01']
  }, 140);
  assert(o.state.approvals.length === 0, 'clarify replay after settled ignored');

  const snap: ResumeSnapshot = {
    session_id: 's_4f1c8a2b', revision: 12, execution_generation: 7, last_sequence: 125,
    open_requests: [{
      id: 'req_9a02', request_id: 'req_9a02', method: 'clarify', session_id: 's_4f1c8a2b',
      params: {
        session_id: 's_4f1c8a2b',
        questions: [
          { qid: 'q0', question: '付款日期用哪个？', choices: ['2026-01-15', '2026-02-01'], multi_select: false },
          { qid: 'q1', question: '是否加违约金条款？', choices: ['是', '否'], multi_select: true }
        ]
      }
    }]
  };
  let s2: ChatState = applyResumeSnapshot(st, snap);
  assert(s2.approvals.length === 1, 'snapshot open_request clarify card rebuilt');
  assert(s2.approvals[0].form === 'server' && s2.approvals[0].rpcId === 'req_9a02', 'snapshot server card rpc id');
  assert(s2.approvals[0].questions.length === 2 && s2.approvals[0].questions[1].qid === 'q1', 'multi clarify qids preserved');
  s2 = toggleClarifyChoice(s2, s2.approvals[0].key, 'q1', '是');
  s2 = toggleClarifyChoice(s2, s2.approvals[0].key, 'q1', '否');
  assert(clarifyAnswerForQuestion(s2.approvals[0].questions[1]) === '是, 否', 'multi-select accumulates');
  s2 = toggleClarifyChoice(s2, s2.approvals[0].key, 'q0', '2026-02-01');
  s2 = toggleClarifyChoice(s2, s2.approvals[0].key, 'q0', '2026-01-15');
  assert(clarifyAnswerForQuestion(s2.approvals[0].questions[0]) === '2026-01-15', 'single-select replaces');
  ok('clarify event/settled + multi-question snapshot + selection');
}

// 7. session.resume 快照映射 + 重连后不重播（seq <= last_sequence 丢弃）
{
  let st: ChatState = createEmptyChatState('stored', '旧标题');
  const snap: ResumeSnapshot = {
    session_id: 's_4f1c8a2b', stored_session_id: 's_4f1c8a2b', message_count: 2,
    messages: [
      { role: 'user', content: '帮我看下这份合同第三条', timestamp: 1800000001, row_id: 1841, submission_id: 'k3n8x1q2z9ab' },
      { role: 'assistant', content: [{ type: 'text', text: '第三条约定：' }, { type: 'text', text: '甲方应在 2026-01-15 前付款。' }], timestamp: 1800000002, row_id: 1842 }
    ],
    info: { title: '合同第三条付款条款', model: 'deepseek-v4.1-flash', running: false },
    running: false, revision: 12, execution_generation: 7,
    prompts: [], open_requests: [], last_sequence: 125
  };
  let s2: ChatState = applyResumeSnapshot(st, snap);
  assert(s2.sessionId === 's_4f1c8a2b', 'runtime session_id adopted');
  assert(s2.title === '合同第三条付款条款', 'title from info');
  assert(s2.messages.length === 2 && s2.messages[1].text === '第三条约定：甲方应在 2026-01-15 前付款。', 'parts content joined');
  assert(s2.messages[0].submissionId === 'k3n8x1q2z9ab' && s2.messages[0].rowId === 1841, 'user submission/row mapped');
  assert(s2.executionGeneration === 7 && s2.revision === 12, 'generation/revision mapped');
  assert(s2.lastSeq === 125 && s2.hasLoaded === true, 'lastSeq/hasLoaded set');
  const replay: ReduceOutcome = ev(s2, 'message.delta', { text: '旧重放', turn_id: 't_old', segment: 0, offset: 0 }, 125);
  assert(replay.state.messages.length === 2, 'seq<=lastSeq ignored (no replay after resume)');
  assert(replay.state.messages[1].text.indexOf('旧重放') < 0, 'replayed delta not applied');
  ok('resume snapshot mapping + no replay by seq');
}

// 8. 思考 / 工具 / error / title / usage / sessions.changed
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', '');
  let o: ReduceOutcome = ev(st, 'reasoning.delta', { text: '需要核对第三条' }, 1);
  assert(o.state.messages.length === 1 && o.state.messages[0].reasoning === '需要核对第三条', 'reasoning before start creates placeholder');
  o = ev(o.state, 'message.start', { turn_id: 't_58ab' }, 2);
  assert(o.state.messages.length === 1, 'message.start reuses reasoning placeholder');
  o = ev(o.state, 'message.delta', { text: '正文', turn_id: 't_58ab', segment: 0, offset: 0 }, 3);
  o = ev(o.state, 'tool.start', { tool_id: 'call_1', name: 'read_file', args: { path: 'D:/Hermes/合同.pdf' } }, 4);
  assert(o.state.messages[0].tools.length === 1 && o.state.messages[0].tools[0].status === 'running', 'tool.start running');
  o = ev(o.state, 'tool.complete', { tool_id: 'call_1', name: 'read_file', duration_s: 0.42, summary: '已读取 12 页' }, 5);
  assert(o.state.messages[0].tools[0].status === 'done' && o.state.messages[0].tools[0].summary === '已读取 12 页', 'tool.complete done');
  o = ev(o.state, 'session.title', { session_id: 's_4f1c8a2b', title: '合同第三条付款条款' }, 6);
  assert(o.state.title === '合同第三条付款条款', 'session.title updates');
  o = ev(o.state, 'session.usage', { usage: { context_percent: 18.4, total_tokens: 1916, cost_usd: 0.0031, model: 'deepseek-v4.1-flash' } }, 7);
  assert(o.state.usageText.indexOf('18.4%') >= 0 && o.state.usageText.indexOf('1916') >= 0, 'usage merged');
  o = ev(o.state, 'sessions.changed', {}, 8);
  assert(o.sessionsChanged === true, 'sessions.changed signals refresh');
  o = ev(o.state, 'error', { message: '模型服务暂时不可用' }, 9);
  assert(o.state.errorText === '模型服务暂时不可用' && o.state.running === false, 'error stops busy');
  assert(o.state.messages[0].streaming === false && o.state.messages[0].status === 'error', 'error marks streaming message');
  o = ev(o.state, 'unknown.future.event', { text: 'x' }, 10);
  assert(o.state.errorText === '模型服务暂时不可用', 'unknown event ignored without throwing');
  ok('reasoning/tool/error/title/usage/sessions.changed/unknown');
}

// 9. paused complete 不终止；interim 分独立段
{
  let st: ChatState = createEmptyChatState('s_4f1c8a2b', 't');
  st = ev(st, 'message.start', { turn_id: 't_1' }, 1).state;
  let o: ReduceOutcome = ev(st, 'message.delta', { text: '先看', turn_id: 't_1', segment: 0, offset: 0 }, 2);
  o = ev(o.state, 'message.interim', { text: '我先读一下合同原文。', already_streamed: false, turn_id: 't_1', segment: 1 }, 3);
  assert(o.state.messages[0].text === '先看\n\n我先读一下合同原文。', 'interim becomes separate segment');
  o = ev(o.state, 'message.complete', { text: '先看', status: 'interrupted', paused: true }, 4);
  assert(o.state.running === true && o.state.messages[0].streaming === true, 'paused complete is not terminal');
  o = ev(o.state, 'message.complete', { text: '最终文本', status: 'interrupted', paused: false }, 5);
  assert(o.state.running === false && o.state.messages[0].text === '最终文本', 'final complete overrides segments');
  ok('interim segments + paused complete');
}

// 10. prompt.submit 结果 / 发送失败 / interrupt 结果
{
  let st: ChatState = createEmptyChatState('s', 't');
  st = applyOptimisticUserMessage(st, 'sub_x', '你好');
  assert(st.messages.length === 1 && st.messages[0].status === 'sending' && st.sending === true, 'optimistic bubble');
  st = applyPromptSubmitResult(st, 'sub_x', { status: 'streaming', user_row_id: 9, execution_generation: 7 });
  assert(st.sending === false && st.running === true && st.messages[0].rowId === 9, 'prompt.submit result binds');
  assert(st.executionGeneration === 7, 'execution_generation advanced');
  st = applyInterruptResult(st, 'not_interrupted');
  assert(st.stopping === false && st.noticeText.length > 0, 'interrupt result notice');
  st = markSendFailed(st, 'sub_x', '发送失败：超时');
  assert(st.messages[0].status === 'failed' && st.errorText.indexOf('超时') >= 0, 'send failure marks bubble');
  ok('optimistic send / prompt result / interrupt / send failure');
}

// 11. 流式中段快照：游标按快照文本 seed UTF-16 offset，后续 delta 续接不 gap
{
  let st: ChatState = createEmptyChatState('s_resume', 't');
  st = ev(st, 'message.start', { turn_id: 't_run' }, 1).state;
  let o: ReduceOutcome = ev(st, 'message.delta', { text: '甲方应', turn_id: 't_run', segment: 0, offset: 0 }, 2);
  assert(o.state.messages[0].text === '甲方应', 'pre-resume partial text applied');
  const seededText: string = '甲方应在 2026-01-15 前付款。';
  const snap: ResumeSnapshot = {
    session_id: 's_resume', running: true, revision: 13, execution_generation: 7, last_sequence: 130,
    messages: [{ role: 'assistant', content: seededText, timestamp: 1800000002 }],
    prompts: [], open_requests: []
  };
  let s2: ChatState = applyResumeSnapshot(o.state, snap);
  assert(s2.running === true && s2.currentTurnId === 't_run', 'running turn preserved across snapshot');
  assert(s2.messages.length === 1 && s2.messages[0].streaming === true, 'snapshot running msg marked streaming');
  assert(s2.segments.length === 1 && s2.segments[0].turnId === 't_run' &&
    s2.segments[0].offset === seededText.length, 'cursor seeded from snapshot text (UTF-16 length)');
  let after: ReduceOutcome = ev(s2, 'message.delta', {
    text: '逾期按日万分之五计息。', turn_id: 't_run', segment: 0, offset: seededText.length
  }, 131);
  assert(after.needsResume === false && after.state.gapPending === false, 'continuation delta is not a gap');
  assert(after.state.messages[0].text === seededText + '逾期按日万分之五计息。', 'delta continues snapshot text');
  ok('running resume snapshot seeds cursor; continuation does not gap');
}

// 12. 冷启动附着 running 快照：首条 delta 认领 turn_id；同 turn message.start 不清游标
{
  let st: ChatState = createEmptyChatState('s_cold', 't');
  const snap: ResumeSnapshot = {
    session_id: 's_cold', info: { running: true }, revision: 3, execution_generation: 2, last_sequence: 50,
    messages: [{ role: 'user', content: '你好' }, { role: 'assistant', content: '正在' }],
    prompts: [], open_requests: []
  };
  let s2: ChatState = applyResumeSnapshot(st, snap);
  assert(s2.running === true && s2.currentTurnId === '' && s2.messages[1].streaming === true,
    'cold attach marks running assistant');
  let o: ReduceOutcome = ev(s2, 'message.delta', { text: '起草答复', turn_id: 't_live', segment: 0, offset: 2 }, 51);
  assert(o.needsResume === false, 'first delta after cold attach adopts turn without gap');
  assert(o.state.messages[1].text === '正在起草答复' && o.state.currentTurnId === 't_live',
    'adopted turn appends to snapshot text');
  o = ev(o.state, 'message.start', { turn_id: 't_live', display_text: '正在起草答复' }, 52);
  assert(o.state.segments.length === 1 && o.state.segments[0].text === '正在起草答复',
    'message.start same turn keeps segments');
  o = ev(o.state, 'message.delta', { text: '。', turn_id: 't_live', segment: 0, offset: 6 }, 53);
  assert(o.needsResume === false && o.state.messages[1].text === '正在起草答复。',
    'delta after same-turn message.start continues without gap');
  o = ev(o.state, 'message.start', { turn_id: 't_next' }, 54);
  assert(o.state.segments.length === 0 && o.state.currentTurnId === 't_next', 'new turn start resets segments');
  ok('cold attach adopts turn; same-turn message.start keeps segments');
}

// 13. 自动 gap-resume 限频（同一 turn 10s 内最多一次）
{
  assert(shouldThrottleAutoResume('t1', 't1', 0, 100000) === false, 'first auto resume allowed');
  assert(shouldThrottleAutoResume('t1', 't1', 100000, 105000) === true, 'same turn within 10s throttled');
  assert(shouldThrottleAutoResume('t1', 't1', 100000, 110000) === false, 'same turn after 10s allowed');
  assert(shouldThrottleAutoResume('t2', 't1', 100000, 105000) === false, 'different turn allowed');
  assert(shouldThrottleAutoResume('', '', 100000, 105000) === false, 'empty turn not throttled');
  ok('auto resume cooldown (10s per turn)');
}

console.log('ALL PASSED: ' + passed.toString() + ' groups');
`;

fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, models + '\n' + reducer + '\n' + tests, 'utf8');
console.log('generated ' + outFile);
const r = spawnSync(process.execPath, [outFile], { encoding: 'utf8' });
process.stdout.write(r.stdout || '');
process.stderr.write(r.stderr || '');
console.log('node exit=' + (r.status === null ? 'null' : r.status.toString()));
process.exit(r.status === 0 ? 0 : 1);
