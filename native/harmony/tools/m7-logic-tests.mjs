// M7 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：模型信息解析/展示、会话统计、空会话计数与清理（revision/generation/409）、
//       检查更新解析与摘要、通知偏好过滤与通知状态标签、消息复制文本。
// 用法：node tools/m7-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'model/ChatModels.ets'),
  path.join(ets, 'state/M7Logic.ets')
];
const outDir = path.join(root, 'entry/build/m7-logic-test');
const outFile = path.join(outDir, 'm7-logic-test.ts');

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
function assert(cond, msg) {
  if (!cond) {
    throw new Error('ASSERT FAILED: ' + msg);
  }
}
function ok(name) {
  passed++;
  console.log('ok ' + passed.toString() + ' - ' + name);
}

// 1. 模型信息解析（实际 fixture 字段 + 兼容字段）+ 格式化
{
  const fixture = JSON.stringify({
    model: 'deepseek-v4.1-flash',
    provider: 'commandcode',
    effective_context_length: 128000,
    config_context_length: 128000,
    capabilities: { vision: false, tools: true }
  });
  const m = parseModelInfo(fixture);
  assert(m !== null, 'fixture parses');
  assert(m.model === 'deepseek-v4.1-flash' && m.provider === 'commandcode', 'model/provider');
  assert(m.effectiveContextLength === 128000 && m.configContextLength === 128000, 'context lengths');
  assert(m.capabilities.tools === true && m.capabilities.vision === false && m.capabilities.reasoning === false,
    'capabilities tools/vision booleans');
  assert(formatTokenCount(128000) === '128K', '128K');
  assert(formatTokenCount(1000000) === '1.0M', '1.0M');
  assert(formatTokenCount(950) === '950', '950');
  assert(formatTokenCount(0) === '—' && formatTokenCount(-5) === '—', 'missing token is dash');
  assert(capabilitiesLabel(m.capabilities) === '工具', 'cap label tools');
  assert(modelInfoHasContent(m) === true, 'model has content');

  const alt = parseModelInfo(JSON.stringify({
    model: 'x', provider_name: 'p2', context_length: 64000,
    capabilities: { supports_tools: true, supports_vision: true, supports_reasoning: true,
      max_output_tokens: 8192, model_family: 'fam' }
  }));
  assert(alt !== null && alt.provider === 'p2' && alt.effectiveContextLength === 64000, 'alt fields');
  assert(capabilitiesLabel(alt.capabilities) === '工具 · 视觉 · 思考 · 输出 8K', 'cap label full');

  const arr = parseModelInfo(JSON.stringify({ model: 'y', capabilities: ['vision', 'thinking'] }));
  assert(arr !== null && arr.capabilities.vision && arr.capabilities.reasoning && !arr.capabilities.tools,
    'capabilities array');
  const nested = parseModelInfo(JSON.stringify({ data: { model: 'inner', provider: 'p' } }));
  assert(nested !== null && nested.model === 'inner', 'data envelope');
  const empty = parseModelInfo('{}');
  assert(empty !== null && modelInfoHasContent(empty) === false, 'empty object is empty state');
  assert(parseModelInfo('[]') === null && parseModelInfo('nope') === null, 'non-object rejected');
  assert(buildModelInfoPath('default') === '/api/model/info?profile=default', 'model path');
  assert(buildModelInfoPath('a b') === '/api/model/info?profile=a%20b', 'model path encode');
  ok('model info parse + format');
}

// 2. 会话统计解析
{
  const st = parseSessionStats(JSON.stringify({
    total: 5, active_store: 2, archived: 1, messages: 42,
    by_source: { cron: 3, tui: 1, custom: { count: 2 } }
  }));
  assert(st !== null, 'stats parses');
  assert(st.total === 5 && st.active === 2 && st.archived === 1 && st.messages === 42, 'stats numbers');
  assert(st.bySource.length === 3, 'by_source count');
  assert(st.bySource[0].label === '定时任务' && st.bySource[0].count === 3, 'cron label');
  assert(st.bySource[1].label === 'TUI / 终端' && st.bySource[1].count === 1, 'tui label');
  assert(st.bySource[2].label === 'custom' && st.bySource[2].count === 2, 'unknown label + count obj');
  assert(sessionStatsHasData(st) === true, 'stats has data');

  const alt = parseSessionStats(JSON.stringify({ sessions: 4, active: 2, message_count: 7 }));
  assert(alt !== null && alt.total === 4 && alt.active === 2 && alt.messages === 7, 'stats fallbacks');
  assert(alt.archived === STAT_NOT_SET && formatStatValue(alt.archived) === '—', 'missing archived');
  assert(formatStatValue(4) === '4', 'stat value');
  const none = parseSessionStats('{}');
  assert(none !== null && sessionStatsHasData(none) === false, 'empty stats');
  assert(parseSessionStats('[]') === null && parseSessionStats('oops') === null, 'bad stats rejected');
  assert(buildSessionStatsPath() === '/api/sessions/stats', 'stats path');
  ok('session stats parse');
}

// 3. 空会话计数 + 路径
{
  const info = parseEmptyCountInfo(JSON.stringify({ count: 3, revision: 12, generation: 7 }));
  assert(info !== null && info.count === 3 && info.revision === 12 && info.generation === 7, 'empty count');
  assert(parseEmptyCount(JSON.stringify({ count: 3 })) === 3, 'parseEmptyCount shim');
  const alt = parseEmptyCountInfo(JSON.stringify({ empty_count: '2', runtime_revision: 5 }));
  assert(alt !== null && alt.count === 2 && alt.revision === 5 && alt.generation === STAT_NOT_SET,
    'empty count alt fields');
  assert(parseEmptyCountInfo('{}') === null, 'count missing rejected');
  assert(parseEmptyCountInfo('[]') === null && parseEmptyCountInfo('bad') === null, 'bad count rejected');
  assert(buildEmptyCountPath('default') === '/api/sessions/empty/count?profile=default', 'count path');
  assert(buildEmptyCountPath('a b') === '/api/sessions/empty/count?profile=a%20b', 'count path encode');

  const p1 = buildEmptyDeletePath('default', info, 'empty-abc');
  assert(p1.indexOf('/api/sessions/empty?profile=default') === 0, 'delete base');
  assert(p1.indexOf('keep_pinned=false') > 0 && p1.indexOf('request_id=empty-abc') > 0, 'delete params');
  assert(p1.indexOf('expected_revision=12') > 0 && p1.indexOf('expected_generation=7') > 0, 'fence params');
  const bare = parseEmptyCountInfo('{"count":1}');
  const p2 = buildEmptyDeletePath('p q', bare, 'r1');
  assert(p2.indexOf('profile=p%20q') > 0 && p2.indexOf('keep_pinned=false') > 0, 'bare delete path');
  assert(p2.indexOf('expected_revision') < 0 && p2.indexOf('expected_generation') < 0, 'no fence when absent');
  const id = makeEmptyRequestId('empty', 1700000000000, 0.5);
  assert(id.indexOf('empty-') === 0 && id.indexOf(' ') < 0, 'request id shape');
  assert(id === makeEmptyRequestId('empty', 1700000000000, 0.5), 'request id deterministic');
  ok('empty count + paths');
}

// 4. 清理响应 + 409 分类
{
  const ok1 = parseEmptyDelete(200, '{"deleted":3}');
  assert(ok1.ok && ok1.deleted === 3 && ok1.message === '已清理 3 个空会话', 'delete ok deleted');
  const ok2 = parseEmptyDelete(200, '{"deleted_ids":["a","b"]}');
  assert(ok2.ok && ok2.deleted === 2 && ok2.message.indexOf('2') > 0, 'delete ok ids');
  const ok3 = parseEmptyDelete(204, '');
  assert(ok3.ok && ok3.deleted === STAT_NOT_SET && ok3.message === '已清理空会话', 'delete ok unknown count');
  const pinned = parseEmptyDelete(409, '{"detail":"session_pinned"}');
  assert(!pinned.ok && pinned.conflict && pinned.conflictReason === 'session_pinned', '409 pinned');
  assert(pinned.message.indexOf('置顶') >= 0 && pinned.message.indexOf('刷新') >= 0, '409 pinned hint');
  const rev = parseEmptyDelete(409, '{"detail":"expected_revision mismatch"}');
  assert(rev.conflict && rev.conflictReason === 'revision' && rev.message.indexOf('刷新') >= 0, '409 revision');
  const other = parseEmptyDelete(409, '');
  assert(other.conflict && other.conflictReason === 'other' && other.message.indexOf('409') >= 0, '409 other');
  const fail = parseEmptyDelete(500, '{"detail":"boom"}');
  assert(!fail.ok && !fail.conflict && fail.message.indexOf('500') >= 0 && fail.message.indexOf('boom') >= 0,
    '500 detail');
  const plain = parseEmptyDelete(403, 'forbidden');
  assert(!plain.ok && plain.message.indexOf('403') >= 0 && plain.message.indexOf('forbidden') >= 0, '403 plain');
  ok('empty delete outcome + 409');
}

// 5. 检查更新解析 + 摘要
{
  const u = parseUpdateCheck(JSON.stringify({
    update_available: true, current_version: '0.31.0', latest_version: '0.32.0',
    behind: 5, can_apply: true, message: 'You can update'
  }));
  assert(u !== null && u.available === true && u.currentVersion === '0.31.0' && u.latestVersion === '0.32.0',
    'update fields');
  assert(u.behind === 5 && u.canApply === true, 'update behind/canApply');
  assert(u.message === '', 'unknown english message hidden');
  assert(updateSummary(u) === '当前 0.31.0 · 有新版本可用 · 最新 0.32.0 · 落后 5 个提交 · 请在电脑端更新（手机端不会自动更新）',
    'update summary available');

  const u2 = parseUpdateCheck(JSON.stringify({
    update_available: false, current_version: '0.31.0', message: "You're on the latest version."
  }));
  assert(u2 !== null && u2.message === '已是最新版本', 'latest english summarized');
  assert(updateSummary(u2) === '当前 0.31.0 · 已是最新版本', 'update summary latest');

  const u3 = parseUpdateCheck(JSON.stringify({
    update_available: false, message: "Couldn't reach the update source — try again later."
  }));
  assert(u3 !== null && u3.message === '无法连接更新源，请稍后重试', 'unreachable summarized');

  const u4 = parseUpdateCheck(JSON.stringify({
    update_available: true, current_version: '1.0', behind: -1, message: '有新版本可用'
  }));
  assert(u4 !== null && u4.message === '有新版本可用', 'chinese message kept');
  assert(updateSummary(u4).indexOf('落后数量未知') >= 0 && updateSummary(u4).indexOf('有新版本可用') >= 0,
    'summary unknown behind');

  const u5 = parseUpdateCheck(JSON.stringify({ data: { update_available: true, current_version: '2.0' } }));
  assert(u5 !== null && u5.available && u5.currentVersion === '2.0', 'data envelope');
  assert(parseUpdateCheck('[]') === null && parseUpdateCheck('nope') === null && parseUpdateCheck('null') === null,
    'bad update rejected');
  assert(buildUpdateCheckPath(true) === '/api/hermes/update/check?force=true', 'update force path');
  assert(buildUpdateCheckPath(false) === '/api/hermes/update/check', 'update plain path');
  assert(updateCheckHasContent(emptyUpdateCheck()) === false, 'empty update');
  assert(updateCheckHasContent(u) === true, 'update has content');
  ok('update check parse + summary');
}

// 6. 通知偏好（默认开、过滤）
{
  assert(defaultNotifyPrefs().ask === true && defaultNotifyPrefs().done === true, 'default on');
  assert(parseNotifyPref('') === true && parseNotifyPref('1') === true && parseNotifyPref('true') === true,
    'pref truthy/default');
  assert(parseNotifyPref('0') === false && parseNotifyPref('false') === false &&
    parseNotifyPref('OFF') === false && parseNotifyPref('no') === false, 'pref off values');
  assert(encodeNotifyPref(true) === '1' && encodeNotifyPref(false) === '0', 'pref encode');
  const offAsk = { ask: false, done: true };
  assert(shouldPublishForKind('approval', offAsk) === false, 'approval blocked');
  assert(shouldPublishForKind('clarify', offAsk) === false, 'clarify blocked');
  assert(shouldPublishForKind('done', offAsk) === true, 'done allowed');
  const offDone = { ask: true, done: false };
  assert(shouldPublishForKind('approval', offDone) === true, 'approval allowed');
  assert(shouldPublishForKind('clarify', offDone) === true, 'clarify allowed');
  assert(shouldPublishForKind('done', offDone) === false, 'done blocked');
  assert(shouldPublishForKind('DONE', { ask: true, done: true }) === true, 'kind case-insensitive');
  assert(shouldPublishForKind('unknown', { ask: true, done: true }) === false, 'unknown kind blocked');
  ok('notify prefs + kind filter');
}

// 7. 设置页通知状态标签
{
  assert(notifyStateLabel('checking') === '检测中…', 'checking label');
  assert(notifyStateLabel('enabled') === '已开启', 'enabled label');
  assert(notifyStateLabel('disabled') === '未开启', 'disabled label');
  assert(notifyStateLabel('unknown') === '状态未知', 'unknown label');
  assert(notifyStateIsEnabled('enabled') === true, 'enabled flag');
  assert(notifyStateIsEnabled('disabled') === false && notifyStateIsEnabled('unknown') === false &&
    notifyStateIsEnabled('checking') === false, 'not enabled states');
  ok('notify state labels');
}

// 8. 消息复制文本（仅正文，不含推理/工具）
{
  const msg = {
    id: 'm1', role: 'assistant', text: '最终答复正文\n第二行', reasoning: '秘密思考内容',
    tools: [{ toolId: 't1', name: 'shell', argsText: 'rm -rf /tmp/x', summary: '工具摘要',
      status: 'done', durationS: 1 }],
    attachments: [], streaming: false, status: 'complete', errorText: '', timestamp: 1, rowId: 1,
    submissionId: 's1', turnId: 't1', reasoningOpen: false, toolsOpen: false
  };
  const out = copyableMessageText(msg);
  assert(out === '最终答复正文\n第二行', 'copy only text');
  assert(out.indexOf('秘密思考') < 0 && out.indexOf('rm -rf') < 0 && out.indexOf('工具摘要') < 0,
    'no reasoning/tool content');
  assert(hasCopyableText(msg) === true, 'has copyable');
  const empty = Object.assign({}, msg, { text: '' });
  assert(copyableMessageText(empty) === '' && hasCopyableText(empty) === false, 'empty text');
  assert(COPY_OK_TEXT === '已复制', 'copy ok toast');
  assert(COPY_FAIL_TEXT.indexOf('复制失败') >= 0 && COPY_EMPTY_TEXT.indexOf('没有可复制') >= 0, 'copy toasts');
  ok('copy message text');
}

console.log('ALL PASSED: ' + passed.toString() + ' groups');
`;

fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, bundle + '\n' + tests, 'utf8');
console.log('generated ' + outFile);
const r = spawnSync(process.execPath, [outFile], { encoding: 'utf8' });
process.stdout.write(r.stdout || '');
process.stderr.write(r.stderr || '');
console.log('node exit=' + (r.status === null ? 'null' : r.status.toString()));
process.exit(r.status === 0 ? 0 : 1);
