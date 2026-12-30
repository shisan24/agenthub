// M11 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node 26 type stripping 执行。
// 覆盖：mutation-snapshot 解析/栅栏回退、5 个 session.mutate 操作 payload/参数/超时、
//       回执投影（branch 新会话 id / rewind 条数 / compress 摘要 / revision）、
//       错误映射（409/超时/拒绝/参数/未连接/HTTP）、/api/model/options 解析（多形态/容错）、
//       思考强度选项与文案、回退候选/二次确认、导出纯文本格式与文件名。
// 用法：node tools/m11-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'model/ChatModels.ets'),
  path.join(ets, 'state/M11Logic.ets')
];
const outDir = path.join(root, 'entry/build/m11-logic-test');
const outFile = path.join(outDir, 'm11-logic-test.ts');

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
function msgOf(fn: () => string): string {
  try {
    return fn();
  } catch (e) {
    return String((e as Error).message || e);
  }
}
function mkMsg(role: string, id: string): ChatMessage {
  return {
    id: id, role: role, text: '', reasoning: '', tools: [], attachments: [],
    streaming: false, status: '', outboxStatus: '', errorText: '', timestamp: 0,
    rowId: -1, submissionId: '', turnId: '', reasoningOpen: false, toolsOpen: false
  };
}

// 1. mutation-snapshot 解析：标准字段 / 别名 / 缺失 / exists=false / 畸形
{
  const snap = parseMutationSnapshot('{"session_id":"s_4f1c8a2b","exists":true,"runtime_revision":12,"runtime_generation":7,"project_id":null}');
  assert(snap.ok === true, 'snap ok');
  assert(snap.exists === true, 'snap exists');
  assert(snap.hasRevision === true && snap.revision === 12, 'snap revision 12');
  assert(snap.hasGeneration === true && snap.generation === 7, 'snap generation 7');

  const alias = parseMutationSnapshot('{"exists":true,"revision":3,"execution_generation":2}');
  assert(alias.ok && alias.revision === 3 && alias.generation === 2, 'snap alias fields');

  const missing = parseMutationSnapshot('{"exists":true}');
  assert(missing.ok && missing.exists === true, 'snap missing ok');
  assert(missing.hasRevision === false && missing.hasGeneration === false, 'snap missing flags');
  assert(missing.revision === 0 && missing.generation === 0, 'snap missing zeros');

  const strNum = parseMutationSnapshot('{"runtime_revision":"9","runtime_generation":"0"}');
  assert(strNum.hasRevision && strNum.revision === 9, 'snap string revision');
  assert(strNum.hasGeneration && strNum.generation === 0, 'snap string gen 0');

  const gone = parseMutationSnapshot('{"exists":false,"runtime_revision":1,"runtime_generation":1}');
  assert(gone.ok && gone.exists === false, 'snap exists false');

  const bad = parseMutationSnapshot('not-json');
  assert(bad.ok === false && bad.hasRevision === false, 'snap malformed');
  assert(parseMutationSnapshot('[]').ok === false, 'snap array rejected');

  assert(mutationSnapshotPath('s_4f1c8a2b') === '/api/sessions/s_4f1c8a2b/mutation-snapshot', 'snapshot path');
  assert(mutationSnapshotPath('a/b c') === '/api/sessions/a%2Fb%20c/mutation-snapshot', 'snapshot path encoded');
  assert(modelOptionsPath() === '/api/model/options', 'model options path');
  ok('mutation snapshot parse + paths');
}

// 2. 栅栏回退：快照优先；缺失/畸形回退 resume 的 revision/generation
{
  const snap = parseMutationSnapshot('{"exists":true,"runtime_revision":12,"runtime_generation":7}');
  const f = resolveFence(snap, 5, 3);
  assert(f.revision === 12 && f.generation === 7, 'fence from snapshot');

  const partial = parseMutationSnapshot('{"exists":true,"runtime_revision":12}');
  const fp = resolveFence(partial, 5, 3);
  assert(fp.revision === 12 && fp.generation === 3, 'fence partial fallback gen');

  const bad = parseMutationSnapshot('oops');
  const fb = resolveFence(bad, 5, 3);
  assert(fb.revision === 5 && fb.generation === 3, 'fence malformed fallback');

  const neg = resolveFence(bad, -1, Number.NaN);
  assert(neg.revision === 0 && neg.generation === 0, 'fence sanitize negatives');

  const zero = parseMutationSnapshot('{"exists":true,"runtime_revision":0,"runtime_generation":0}');
  const fz = resolveFence(zero, 9, 9);
  assert(fz.revision === 0 && fz.generation === 0, 'fence snapshot zero wins');
  ok('fence resolution + fallback');
}

// 3. session.mutate 参数与 5 个 operation 的 payload
{
  const fence: Fence = { revision: 12, generation: 7 };
  const cp = compressPayload('付款条款');
  assert(cp.focus === '付款条款', 'compress focus');
  assert(JSON.stringify(compressPayload('  ')) === '{}', 'compress empty payload {}');
  assert(compressPayload('a'.repeat(250)).focus!.length === MUTATE_MAX_FOCUS_LEN, 'compress focus cap');
  assert(compressPayload('多行\n 主题 ').focus === '多行 主题', 'compress focus one line');

  assert(JSON.stringify(branchPayload()) === '{}', 'branch payload {}');
  assert(JSON.stringify(rewindPayload(1842)) === '{"target_message_id":1842}', 'rewind payload row_id');
  assert(JSON.stringify(modelPayload('claude-sonnet-4.5', 'anthropic')) ===
    '{"model":"claude-sonnet-4.5","provider":"anthropic"}', 'model payload both');
  assert(JSON.stringify(modelPayload('gpt-5', '')) === '{"model":"gpt-5"}', 'model payload without provider');
  assert(JSON.stringify(reasoningPayload('HIGH')) === '{"effort":"high"}', 'reasoning payload lower');
  assert(JSON.stringify(reasoningPayload('')) === '{"effort":null}', 'reasoning payload null');

  const p: MutationParams = buildMutateParams('s_4f1c8a2b', 'r_7xk1', fence, OP_MODEL,
    modelPayload('claude-sonnet-4.5', 'anthropic'));
  const j: string = JSON.stringify(p);
  assert(j === '{"session_id":"s_4f1c8a2b","request_id":"r_7xk1","expected_revision":12,' +
    '"expected_generation":7,"operation":"model","payload":{"model":"claude-sonnet-4.5","provider":"anthropic"}}',
    'envelope matches fixture');
  const pj: any = JSON.parse(j);
  assert(pj.jsonrpc === undefined, 'params envelope not wrapped');
  assert(pj.expected_revision === 12 && pj.expected_generation === 7, 'fence in params');

  assert(timeoutForOperation(OP_COMPRESS) === 180000, 'compress 180s');
  assert(timeoutForOperation(OP_BRANCH) === 30000, 'branch 30s');
  assert(timeoutForOperation(OP_REWIND) === 30000, 'rewind 30s');
  assert(timeoutForOperation(OP_MODEL) === 20000, 'model 20s');
  assert(timeoutForOperation(OP_REASONING) === 20000, 'reasoning 20s');
  assert(timeoutForOperation('unknown') === 30000, 'unknown timeout fallback');

  const rid = newMutateRequestId();
  assert(rid.startsWith('r_') && rid.length > 4, 'request id prefix');
  ok('mutate params + payloads + timeouts');
}

// 4. 回执投影：branch / rewind / compress / revision
{
  const mv = parseMutateResult(OP_MODEL, { session_id: 's_1', operation: 'model', revision: 13 }, 's_1');
  assert(mv.hasRevision === true && mv.revision === 13, 'model result revision');

  const br = parseMutateResult(OP_BRANCH, { session_id: 's_1', branched_session_id: 's_child', revision: 14 }, 's_1');
  assert(br.branchChildId === 's_child', 'branch top child');
  const brNested = parseMutateResult(OP_BRANCH, { result: { branched_session_id: 's_child2' } }, 's_1');
  assert(brNested.branchChildId === 's_child2', 'branch nested child');
  const brSame = parseMutateResult(OP_BRANCH, { session_id: 's_1' }, 's_1');
  assert(brSame.branchChildId === '', 'branch same session rejected');
  const brFallback = parseMutateResult(OP_BRANCH, { session_id: 's_other' }, 's_1');
  assert(brFallback.branchChildId === 's_other', 'branch session_id fallback');

  const rw = parseMutateResult(OP_REWIND, { session_id: 's_1', operation: 'rewind', rewound_count: 3, revision: 15 }, 's_1');
  assert(rw.rewoundCount === 3, 'rewind count top');
  const rwNested = parseMutateResult(OP_REWIND, { result: { rewound_count: 2 } }, 's_1');
  assert(rwNested.rewoundCount === 2, 'rewind count nested');
  assert(mutateSuccessMessage(OP_REWIND, rw, '', '') === '已回退 3 条消息', 'rewind success text');
  assert(mutateSuccessMessage(OP_REWIND, br, '', '') === '已回退', 'rewind zero text');

  const c1 = parseMutateResult(OP_COMPRESS, { status: 'pending', revision: 16 }, 's_1');
  assert(c1.compressPending === true, 'compress pending flag');
  assert(compressSuccessMessage(c1) === '压缩还在后台运行，完成后刷新会话', 'compress pending text');
  const c2 = parseMutateResult(OP_COMPRESS, { summary: { headline: '已压缩 12 轮对话为 3 段摘要' }, revision: 17 }, 's_1');
  assert(c2.compressPending === false && c2.compressHeadline === '已压缩 12 轮对话为 3 段摘要', 'compress headline');
  assert(compressSuccessMessage(c2) === '已压缩 12 轮对话为 3 段摘要', 'compress headline text');
  const c3 = parseMutateResult(OP_COMPRESS, { summary: { token_line: 'token 1000 → 300' } }, 's_1');
  assert(compressSuccessMessage(c3) === 'token 1000 → 300', 'compress token_line');
  const c4 = parseMutateResult(OP_COMPRESS, {}, 's_1');
  assert(compressSuccessMessage(c4) === '已请求压缩上下文', 'compress default text');
  const c5 = parseMutateResult(OP_COMPRESS, { result: { summary: { headline: '嵌套摘要' } } }, 's_1');
  assert(c5.compressHeadline === '嵌套摘要', 'compress nested summary');

  assert(mutateSuccessMessage(OP_MODEL, mv, 'claude-sonnet-4.5', '') === '已切换模型 claude-sonnet-4.5', 'model success text');
  assert(mutateSuccessMessage(OP_REASONING, mv, '', 'high') === '思考强度：high（高）', 'reasoning success text');
  ok('mutate result projection + success text');
}

// 5. 错误映射：409 / 超时 / 拒绝 / 参数 / 未连接 / 会话不存在 / 通用截断
{
  const e409 = mutateErrorMessage(OP_MODEL, -32000, 'HTTP 409 conflict: expected_revision stale');
  assert(e409.includes('409') && e409.includes('会话状态已变化'), '409 mapped');
  const e409b = mutateErrorMessage(OP_REWIND, 0, 'revision mismatch');
  assert(e409b.includes('409'), 'revision mismatch -> 409');

  const eTimeout = mutateErrorMessage(OP_COMPRESS, 0, 'RPC 超时：session.mutate');
  assert(eTimeout.includes('超时') && eTimeout.includes('180'), 'compress timeout 180s text');
  const eTimeoutB = mutateErrorMessage(OP_BRANCH, 0, 'RPC timeout');
  assert(eTimeoutB.includes('分叉会话超时') && eTimeoutB.includes('30'), 'branch timeout 30s text');

  const eDeny = mutateErrorMessage(OP_COMPRESS, -32601, 'rpc_not_allowed');
  assert(eDeny.includes('被拒绝') && eDeny.includes('压缩上下文'), 'rpc_not_allowed mapped');
  const eDeny2 = mutateErrorMessage(OP_BRANCH, -32601, 'mutate_op_not_allowed');
  assert(eDeny2.includes('被拒绝'), 'mutate op not allowed mapped');
  const eInvalid = mutateErrorMessage(OP_REWIND, -32602, 'invalid params: target_message_id');
  assert(eInvalid.includes('参数无效'), 'invalid params mapped');
  const eOffline = mutateErrorMessage(OP_MODEL, 0, 'WebSocket 未连接');
  assert(eOffline.includes('尚未连接'), 'offline mapped');
  const eClosed = mutateErrorMessage(OP_REWIND, 0, 'WebSocket 已关闭（1006）');
  assert(eClosed.includes('尚未连接'), 'closed mapped');
  const eNotFound = mutateErrorMessage(OP_REWIND, -32000, 'session not found');
  assert(eNotFound.includes('不存在'), 'not found mapped');
  const eGeneric = mutateErrorMessage(OP_COMPRESS, -32000, 'x'.repeat(200));
  assert(eGeneric.startsWith('压缩上下文失败：') && eGeneric.length < 120, 'generic truncated');
  assert(mutateErrorMessage(OP_REASONING, -32000, '').includes('请稍后重试'), 'empty message fallback');

  assert(snapshotErrorMessage(401, '') === '登录已过期，请重新登录', 'snap 401');
  assert(snapshotErrorMessage(403, '') === '没有权限访问该会话', 'snap 403');
  assert(snapshotErrorMessage(404, '') === '会话不存在或已被删除', 'snap 404');
  assert(snapshotErrorMessage(429, '') .includes('429'), 'snap 429');
  assert(snapshotErrorMessage(503, '{bad').includes('服务暂时不可用'), 'snap 503');
  assert(snapshotErrorMessage(418, '{"detail":"teapot"}').includes('teapot'), 'snap detail');
  assert(modelOptionsErrorMessage(404, '').includes('模型列表接口'), 'options 404');
  assert(modelOptionsErrorMessage(500, '').includes('HTTP 500'), 'options 500');

  const rBusy = operationBlockedReason(true, true, true);
  assert(rBusy.includes('已有会话操作进行中'), 'blocked busy');
  assert(operationBlockedReason(false, false, true).includes('尚未连接'), 'blocked offline');
  assert(operationBlockedReason(false, true, false).includes('请先打开'), 'blocked no session');
  assert(operationBlockedReason(false, true, true) === '', 'not blocked');
  ok('error mapping + blocked reasons');
}

// 6. /api/model/options：providers 数组（string / object / slug / label）、扁平 models、思考强度
{
  const body = JSON.stringify({
    providers: [
      { slug: 'anthropic', name: 'Anthropic', models: [
        'claude-sonnet-4.5',
        { id: 'claude-opus-4.1', label: 'Claude Opus 4.1' },
        { model: 'claude-haiku-4', display_name: 'Haiku 4' },
        { id: 'claude-sonnet-4.5' }
      ] },
      { id: 'openai', name: 'OpenAI', models: [{ id: 'gpt-5', name: 'GPT-5' }] },
      { name: 'noid', models: ['m1'] }
    ]
  });
  const res = parseModelOptions(body);
  assert(res.ok === true && res.error === '', 'options ok');
  assert(res.options.length === 5, 'options dedupe count');
  assert(res.options[0].provider === 'anthropic' && res.options[0].providerLabel === 'Anthropic' &&
    res.options[0].model === 'claude-sonnet-4.5' && res.options[0].label === 'claude-sonnet-4.5', 'opt 0');
  assert(res.options[1].model === 'claude-opus-4.1' && res.options[1].label === 'Claude Opus 4.1', 'opt 1 label');
  assert(res.options[2].model === 'claude-haiku-4' && res.options[2].label === 'Haiku 4', 'opt 2 model alias');
  assert(res.options[3].provider === 'openai' && res.options[3].label === 'GPT-5', 'opt 3 id provider');
  assert(res.options[4].provider === 'noid' && res.options[4].providerLabel === 'noid', 'opt 4 name provider');
  assert(res.reasoningEfforts.join(',') === ',off,low,medium,high', 'default efforts');
  assert(modelOptionDescription(res.options[1]) === 'Anthropic · Claude Opus 4.1（claude-opus-4.1）', 'model desc');
  assert(modelOptionDescription(res.options[0]) === 'Anthropic · claude-sonnet-4.5', 'model desc same');

  const custom = parseModelOptions(JSON.stringify({
    providers: [],
    reasoning_efforts: ['low', { value: 'HIGH' }, { id: 'max' }, 'low']
  }));
  assert(custom.ok === true && custom.options.length === 0, 'options empty providers ok');
  assert(custom.reasoningEfforts.join(',') === ',low,high,max', 'custom efforts normalized');
  const objEffort = parseModelOptions('{"models":[],"reasoning":{"efforts":["low","medium"]}}');
  assert(objEffort.reasoningEfforts.join(',') === ',low,medium', 'nested reasoning efforts');
  const mapEffort = parseModelOptions('{"efforts":{"off":true,"high":true}}');
  assert(mapEffort.reasoningEfforts.join(',') === ',off,high', 'map efforts keys');

  const flat = parseModelOptions(JSON.stringify({
    models: [
      'm-flat',
      { id: 'm-p', provider: 'acme', label: 'Acme M' },
      { model: 'm-p2', provider_slug: 'acme2' }
    ]
  }));
  assert(flat.ok && flat.options.length === 3, 'flat models count');
  assert(flat.options[0].provider === '' && flat.options[0].model === 'm-flat', 'flat string');
  assert(flat.options[1].provider === 'acme' && flat.options[1].label === 'Acme M', 'flat provider');
  assert(flat.options[2].provider === 'acme2', 'flat provider_slug');

  const arr = parseModelOptions('["a","b"]');
  assert(arr.ok && arr.options.length === 2, 'raw array options');
  assert(parseModelOptions('{bad').ok === false, 'options malformed');
  assert(parseModelOptions('null').ok === false, 'options null');
  assert(parseModelOptions('42').ok === false, 'options non-object');
  assert(modelOptionsPath() === '/api/model/options', 'options path');
  ok('model options parse');
}

// 7. 思考强度文案
{
  assert(reasoningEffortLabel('') === '默认', 'label default');
  assert(reasoningEffortLabel('off') === 'off（关闭）', 'label off');
  assert(reasoningEffortLabel('low') === 'low（低）', 'label low');
  assert(reasoningEffortLabel('medium') === 'medium（中）', 'label medium');
  assert(reasoningEffortLabel('high') === 'high（高）', 'label high');
  assert(reasoningEffortLabel('max') === 'max', 'label unknown');
  ok('reasoning labels');
}

// 8. 回退候选 / 二次确认 / 前置检查
{
  const msgs: ChatMessage[] = [
    mkMsg('user', 'u1'),
    mkMsg('assistant', 'a1'),
    mkMsg('user', 'u2'),
    mkMsg('user', 'u3'),
    mkMsg('user', 'u4'),
    mkMsg('user', 'u5')
  ];
  msgs[0].text = '第一问'; msgs[0].rowId = 10; msgs[0].status = 'complete';
  msgs[1].text = '答'; msgs[1].rowId = 11;
  msgs[2].text = '第二问'; msgs[2].rowId = 20; msgs[2].status = 'complete';
  msgs[3].text = '本地乐观'; msgs[3].rowId = -1;
  msgs[4].text = '失败问'; msgs[4].rowId = 30; msgs[4].status = 'failed';
  msgs[5].text = '  很长的提问  内容   继续'; msgs[5].rowId = 40; msgs[5].status = 'complete';
  const c = rewindCandidates(msgs);
  assert(c.length === 3, 'rewind candidates count');
  assert(c[0].rowId === 10 && c[0].preview === '第一问', 'candidate 0');
  assert(c[1].rowId === 20 && c[1].preview === '第二问', 'candidate 1');
  assert(c[2].rowId === 40 && c[2].preview === '很长的提问 内容 继续', 'candidate 2 one-line');
  assert(rewindCandidates([]).length === 0, 'rewind empty');
  assert(rewindPreview('x'.repeat(100)).length === 41, 'rewind preview cap ellipsis');

  const txt = rewindConfirmText('第二问');
  assert(txt.includes('「第二问」') && txt.includes('不可恢复'), 'rewind confirm text');
  assert(rewindConfirmText('').includes('这条提问'), 'rewind confirm empty preview');
  assert(rewindBlockedReason(true, true).includes('先停止'), 'rewind blocked running');
  assert(rewindBlockedReason(false, false).includes('尚未连接'), 'rewind blocked offline');
  assert(rewindBlockedReason(false, true) === '', 'rewind allowed');
  ok('rewind candidates + confirm + guards');
}

// 9. 导出纯文本格式 / 文件名 / 字数
{
  const msgs: ChatMessage[] = [];
  const u1 = mkMsg('user', 'u1'); u1.text = '你好'; u1.rowId = 1; u1.status = 'complete';
  const a1 = mkMsg('assistant', 'a1'); a1.text = '你好，有什么可以帮你？'; a1.status = 'complete';
  const a2 = mkMsg('assistant', 'a2'); a2.text = '   '; a2.status = 'complete';
  const u2 = mkMsg('user', 'u2'); u2.text = '继续'; u2.status = 'failed';
  const u3 = mkMsg('user', 'u3'); u3.text = '第二轮'; u3.status = 'complete';
  const a3 = mkMsg('assistant', 'a3'); a3.text = '第二轮回复'; a3.status = 'streaming';
  msgs.push(u1, a1, a2, u2, u3, a3);
  const text: string = buildExportText('合同审查', msgs);
  assert(text.startsWith('标题：合同审查\n====================\n\n'), 'export header');
  assert(text.includes('我：\n\n你好\n'), 'export user block');
  assert(text.includes('Hermes：\n\n你好，有什么可以帮你？\n'), 'export assistant block');
  assert(text.includes('\n---\n\n我：\n\n第二轮\n'), 'export turn separator');
  assert(text.includes('第二轮回复'), 'export includes streaming assistant text');
  assert(!text.includes('继续'), 'export skips failed');
  assert(text.endsWith('\n') && !text.endsWith('\n\n'), 'export single trailing newline');
  assert(text.split('我：').length - 1 === 2, 'export two user turns');

  assert(buildExportText('', []).startsWith('标题：会话\n'), 'export fallback title');
  assert(buildExportText('  ', [a2]).indexOf('Hermes') < 0, 'export skips blank');
  assert(exportFileName('合同/审查:2026?').endsWith('.txt'), 'export filename ext');
  assert(exportFileName('合同/审查:2026?') === '合同_审查_2026_.txt', 'export filename sanitized');
  assert(exportFileName('   ') === '会话.txt', 'export filename fallback');
  assert(exportCharCount('abc') === 3 && exportCharCount('中文') === 2, 'export char count');
  ok('export plain text format + filename');
}
`;

const code = bundle + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m11-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
