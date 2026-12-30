// M3 纯逻辑测试：把 ArkTS 纯逻辑文件拼成单个 TS 模块（Node 26 type stripping）逐条断言。
// 覆盖：会话搜索/分组/写前快照与 PATCH/DELETE 体、本地更新、草稿作用域、发件箱状态机与上限、主题模式。
// 用法：node tools/m3-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'model/Models.ets'),
  path.join(ets, 'state/SessionList.ets'),
  path.join(ets, 'state/OutboxStore.ets'),
  path.join(ets, 'state/DraftStore.ets'),
  path.join(ets, 'state/ThemeMode.ets')
];
const outDir = path.join(root, 'entry/build/m3-logic-test');
const outFile = path.join(outDir, 'm3-logic-test.ts');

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
function session(id: string, title: string, ts: number, pinned: boolean = false): SessionItem {
  return { id: id, title: title, last_active_at: ts, pinned: pinned };
}

// 1. 搜索路径：带 q 编码、空 q 不带
{
  assert(buildSessionsPath('') === '/api/sessions?limit=100&order=recent&exclude_sources=cron', 'empty query path');
  assert(buildSessionsPath('   ') === '/api/sessions?limit=100&order=recent&exclude_sources=cron', 'blank query path');
  const p: string = buildSessionsPath('合同 第三条&x');
  assert(p === '/api/sessions?limit=100&order=recent&exclude_sources=cron&q=' + encodeURIComponent('合同 第三条&x'),
    'query encoded and appended');
  ok('sessions search path');
}

// 2. 分组：置顶 / 今天 / 昨天 / 更早；组内时间倒序；空组不输出
{
  const now: number = new Date(2026, 11, 29, 12, 0, 0).getTime();
  const todayMs: number = now - 3600000;
  const yestMs: number = now - 86400000 - 3600000;
  const oldMs: number = now - 86400000 * 10;
  const list: SessionItem[] = [
    session('s_old', '更早', oldMs),
    session('s_today1', '今天一', todayMs),
    session('s_pin_old', '旧置顶', oldMs, true),
    session('s_yest', '昨天', yestMs),
    session('s_pin_new', '新置顶', todayMs, true),
    session('s_today2', '今天二', now - 60000)
  ];
  const groups: SessionGroup[] = groupSessions(list, now);
  assert(groups.length === 4, 'four groups');
  assert(groups[0].key === 'pinned' && groups[0].title === '置顶', 'pinned first');
  assert(groups[1].key === 'today' && groups[2].key === 'yesterday' && groups[3].key === 'earlier', 'group order');
  assert(groups[0].sessions.length === 2 && groups[0].sessions[0].id === 's_pin_new' &&
    groups[0].sessions[1].id === 's_pin_old', 'pinned sorted desc');
  assert(groups[1].sessions.length === 2 && groups[1].sessions[0].id === 's_today2' &&
    groups[1].sessions[1].id === 's_today1', 'today excludes pinned and sorted desc');
  assert(groups[2].sessions.length === 1 && groups[2].sessions[0].id === 's_yest', 'yesterday group');
  assert(groups[3].sessions.length === 1 && groups[3].sessions[0].id === 's_old', 'earlier group');
  const rows: SessionListRow[] = flattenSessionGroups(groups);
  assert(rows[0].kind === 'header' && rows[0].title === '置顶', 'flat header first');
  assert(rows[1].kind === 'session' && rows[1].session !== undefined && rows[1].session!.id === 's_pin_new',
    'flat session row');
  assert(rows.length === 4 + 6, 'flat rows = headers + sessions');
  // 空列表
  assert(groupSessions([], now).length === 0, 'empty groups');
  // 仅给 started_at（秒级）也能分组
  const only: SessionItem[] = [{ id: 's_sec', title: '秒', started_at: Math.floor(todayMs / 1000) }];
  const g2: SessionGroup[] = groupSessions(only, now);
  assert(g2.length === 1 && g2[0].key === 'today', 'started_at seconds normalized');
  ok('session groups + flatten');
}

// 3. mutation-snapshot 解析 + PATCH/DELETE 参数
{
  const snap: MutationSnapshot = parseMutationSnapshot('{"session_id":"s1","exists":true,"runtime_revision":12,"runtime_generation":7,"project_id":null}');
  assert(snap.exists === true && snap.revision === 12 && snap.generation === 7, 'snapshot parsed');
  const snap2: MutationSnapshot = parseMutationSnapshot('{"revision":3,"generation":4}');
  assert(snap2.revision === 3 && snap2.generation === 4, 'fallback field names');
  const bad: MutationSnapshot = parseMutationSnapshot('not-json');
  assert(bad.exists === false && bad.revision === 0 && bad.generation === 0, 'bad snapshot defaults');
  assert(snapshotPath('a/b') === '/api/sessions/a%2Fb/mutation-snapshot', 'snapshot path encoded');

  const rid: string = newRequestId(1800000000000, 12345);
  assert(rid.startsWith('req_') && rid.length > 8, 'request id format');

  const patch: string = buildPatchBody('  新标题  ', true, rid, 12, 7, 'work');
  const pj = JSON.parse(patch);
  assert(pj.title === '新标题' && pj.pinned === true, 'patch title/pinned');
  assert(pj.request_id === rid && pj.expected_revision === 12 && pj.expected_generation === 7 &&
    pj.profile === 'work', 'patch mutation fields');
  const patch2 = JSON.parse(buildPatchBody(undefined, false, rid, 1, 2, 'default'));
  assert(patch2.title === undefined && patch2.pinned === false, 'patch omits undefined title keeps false pinned');

  const del: string = buildDeletePath('s/1', rid, 12, 7, 'work');
  assert(del.indexOf('/api/sessions/s%2F1?') === 0, 'delete path base');
  assert(del.indexOf('request_id=' + encodeURIComponent(rid)) > 0, 'delete request_id');
  assert(del.indexOf('expected_revision=12') > 0 && del.indexOf('expected_generation=7') > 0, 'delete expected');
  assert(del.indexOf('keep_pinned=false') > 0 && del.indexOf('profile=work') > 0, 'delete keep_pinned/profile');
  ok('mutation snapshot + patch/delete payloads');
}

// 4. 本地更新（成功后才调用）
{
  const list: SessionItem[] = [session('a', '旧', 1000, false), session('b', 'B', 2000, false)];
  const patched: SessionItem[] = applySessionPatch(list, 'a', ' 新标题 ', true);
  assert(patched[0].title === '新标题' && patched[0].pinned === true, 'local patch applied');
  assert(list[0].title === '旧' && list[0].pinned === false, 'original list not mutated');
  const del: SessionItem[] = applySessionDelete(patched, 'b');
  assert(del.length === 1 && del[0].id === 'a', 'local delete applied');
  assert(applySessionPatch(list, 'missing', 'x', false).length === 2, 'patch unknown id no-op');
  assert(sessionDisplayTitle({ id: 'x' }) === '未命名会话', 'untitled fallback');
  ok('local session patch/delete');
}

// 5. 草稿作用域：hostId + profile + sessionId
{
  const k1: string = draftStorageKey('h1', 'default', 's1');
  const k2: string = draftStorageKey('h2', 'default', 's1');
  const k3: string = draftStorageKey('h1', 'work', 's1');
  const k4: string = draftStorageKey('h1', 'default', 's2');
  assert(k1 !== k2 && k1 !== k3 && k1 !== k4, 'draft keys isolated');
  assert(k1 === 'ndraft_v1_h1:default:s1', 'draft key format');
  assert(draftScopeKey('h1', '', 's1') === 'h1:default:s1', 'empty profile defaults');
  assert(draftStorageKey(' h1 ', ' work ', ' s1 ') === 'ndraft_v1_h1:work:s1', 'draft key trimmed');
  ok('draft scoped keys');
}

// 6. 发件箱：先落盘 pending → sending → 回执删除；失败 unknown；同 id 幂等
{
  let box: OutboxItem[] = [];
  const it: OutboxItem = createOutboxItem('sub_1', 'h1', 'default', 's1', '你好', 1000);
  assert(it.status === 'pending' && it.submission_id === 'sub_1' && it.sessionId === 's1', 'create item pending');
  let r: OutboxAppendResult = appendOutboxItem(box, it);
  assert(r.added === true && r.full === false && r.items.length === 1, 'first append');
  box = r.items;
  r = appendOutboxItem(box, createOutboxItem('sub_1', 'h1', 'default', 's1', '你好', 1001));
  assert(r.added === false && r.items.length === 1, 'duplicate submission_id ignored');
  box = updateOutboxStatus(box, 'sub_1', 'sending');
  assert(box[0].status === 'sending', 'status sending');
  box = updateOutboxStatus(box, 'sub_1', 'unknown', 'RPC 超时');
  assert(box[0].status === 'unknown' && box[0].errorText === 'RPC 超时', 'status unknown with error');
  assert(outboxCounts(box).unknown === 1 && outboxCounts(box).total === 1, 'counts');
  // 重发沿用原 submission_id
  const params: OutboxPromptParams = buildResendPromptParams(box[0], true);
  assert(params.submission_id === 'sub_1' && params.session_id === 's1' && params.text === '你好' &&
    params.clarify_batch === true, 'resend keeps submission_id');
  // 回执后删除
  box = removeOutboxItem(box, 'sub_1');
  assert(box.length === 0, 'removed after receipt');
  // 非法项
  assert(appendOutboxItem([], createOutboxItem('', 'h1', 'default', 's1', 'x', 1)).added === false, 'empty id rejected');
  assert(appendOutboxItem([], createOutboxItem('sub_2', 'h1', 'default', 's1', '   ', 1)).added === false, 'empty text rejected');
  // 作用域 key
  assert(outboxStorageKey('h1', 'work') === 'outbox_v1_h1:work', 'outbox key format');
  ok('outbox transitions + resend params');
}

// 7. 发件箱 200 上限：不丢旧项（满了拒绝新项）
{
  let box: OutboxItem[] = [];
  for (let i = 0; i < 200; i++) {
    const r: OutboxAppendResult = appendOutboxItem(box, createOutboxItem('sub_' + i.toString(), 'h1', 'default', 's1', 'm' + i.toString(), i));
    assert(r.added === true, 'append under cap ' + i.toString());
    box = r.items;
  }
  const overflow: OutboxAppendResult = appendOutboxItem(box, createOutboxItem('sub_new', 'h1', 'default', 's1', '新消息', 9999));
  assert(overflow.added === false && overflow.full === true, 'cap rejects new item');
  assert(overflow.items.length === 200, 'cap keeps 200');
  assert(overflow.items[0].submission_id === 'sub_0' && overflow.items[199].submission_id === 'sub_199',
    'cap never drops old items');
  ok('outbox 200 cap keeps old items');
}

// 8. 重启加载：pending/sending → unknown；不自动重发；过滤非法项；序列化往返
{
  const raw: OutboxItem[] = [
    { submission_id: 'a', hostId: 'h1', profile: 'default', sessionId: 's1', text: '甲', createdAt: 1, status: 'pending' },
    { submission_id: 'b', hostId: 'h1', profile: 'default', sessionId: 's1', text: '乙', createdAt: 2, status: 'sending' },
    { submission_id: 'c', hostId: 'h1', profile: 'default', sessionId: 's1', text: '丙', createdAt: 3, status: 'unknown' },
    { submission_id: 'd', hostId: 'h1', profile: 'default', sessionId: 's1', text: '丁', createdAt: 4, status: 'failed' },
    { submission_id: '', hostId: 'h1', profile: 'default', sessionId: 's1', text: '坏', createdAt: 5, status: 'unknown' },
    { submission_id: 'e', hostId: 'h1', profile: 'default', sessionId: 's1', text: '', createdAt: 6, status: 'unknown' }
  ];
  const loaded: OutboxItem[] = normalizeOutboxOnLoad(raw);
  assert(loaded.length === 4, 'invalid filtered');
  assert(loaded[0].status === 'unknown' && loaded[1].status === 'unknown', 'pending/sending -> unknown');
  assert(loaded[2].status === 'unknown' && loaded[3].status === 'failed', 'unknown/failed preserved');
  const round: OutboxItem[] = parseOutbox(serializeOutbox(loaded));
  assert(round.length === 4 && round[0].submission_id === 'a' && round[0].text === '甲', 'roundtrip');
  assert(parseOutbox('bad').length === 0 && parseOutbox('').length === 0, 'bad json empty');
  const parsedStatus: OutboxItem[] = parseOutbox('[{"submission_id":"x","sessionId":"s","text":"t","status":"sending"}]');
  assert(parsedStatus.length === 1 && parsedStatus[0].status === 'unknown', 'parse normalizes on load');
  assert(outboxStatusLabel('unknown') === '回执不明' && outboxStatusLabel('pending') === '待发送', 'status labels');
  ok('outbox reload normalization + roundtrip');
}

// 9. 主题模式：跟随系统 / 浅 / 深
{
  assert(normalizeThemeMode('bogus') === 'system', 'unknown mode -> system');
  assert(resolveDarkMode('system', true) === true && resolveDarkMode('system', false) === false, 'system follows');
  assert(resolveDarkMode('light', true) === false, 'light overrides dark system');
  assert(resolveDarkMode('dark', false) === true, 'dark overrides light system');
  assert(themeModeLabel('dark') === '深色' && themeModeLabel('light') === '浅色' && themeModeLabel('system') === '跟随系统',
    'theme labels');
  ok('theme mode resolution');
}

// 10. P1-1/P1-2：附件 staged/ref 持久化、重发 wire 仅 path/mime、提交失败分类与 failed 写入
{
  const att: OutboxAttachment = {
    name: 'a.txt', path: 'C:\\up\\a.txt', mime: 'text/plain',
    stagedUpload: '{"upload_id":"u1"}', ref: '@file:a.txt'
  };
  const item: OutboxItem = createOutboxItem('sub_att', 'h1', 'default', 's1', '看下附件', 100, [att]);
  assert(item.attachments.length === 1 && item.attachments[0].stagedUpload === '{"upload_id":"u1"}' &&
    item.attachments[0].ref === '@file:a.txt', 'create keeps staged/ref');
  const round: OutboxItem[] = parseOutbox(serializeOutbox([item]));
  assert(round.length === 1 && round[0].attachments[0].stagedUpload === '{"upload_id":"u1"}' &&
    round[0].attachments[0].ref === '@file:a.txt', 'roundtrip keeps staged/ref');
  const fromObj: OutboxItem[] = parseOutbox('[{"submission_id":"x","sessionId":"s","text":"t","attachments":[' +
    '{"path":"/u/b.txt","staged_upload":{"upload_id":"u2","etag":"e"},"ref":"@file:b.txt"}]}]');
  assert(fromObj.length === 1 && fromObj[0].attachments[0].stagedUpload === '{"upload_id":"u2","etag":"e"}' &&
    fromObj[0].attachments[0].ref === '@file:b.txt', 'parse object staged_upload + ref');
  const resend: OutboxPromptParams = buildResendPromptParams(item, false);
  assert(resend.attachments !== undefined && resend.attachments!.length === 1 &&
    resend.attachments![0].path === 'C:\\up\\a.txt' && resend.attachments![0].mime === 'text/plain' &&
    (resend.attachments![0] as Object)['ref'] === undefined, 'resend wire only path/mime');
  // P1-2 分类
  assert(classifySubmitFailure(-32602, 'invalid_params') === 'failed', '-32602 -> failed');
  assert(classifySubmitFailure(-32000, 'session not found') === 'failed', 'server error -> failed');
  assert(classifySubmitFailure(0, 'invalid_params') === 'failed', 'message fallback -> failed');
  assert(classifySubmitFailure(0, 'RPC 超时：prompt.submit') === 'unknown', 'timeout -> unknown');
  assert(classifySubmitFailure(0, 'WebSocket 已关闭（1006）') === 'unknown', 'closed -> unknown');
  // failed 状态写入 + 计数 + 标签
  let box: OutboxItem[] = [item];
  box = updateOutboxStatus(box, 'sub_att', 'failed', 'invalid_params');
  assert(box[0].status === 'failed' && box[0].errorText === 'invalid_params', 'failed status written');
  assert(outboxCounts(box).failed === 1 && outboxStatusLabel(box[0].status) === '发送失败', 'failed counts/label');
  const reloaded: OutboxItem[] = normalizeOutboxOnLoad(box);
  assert(reloaded[0].status === 'failed' && reloaded[0].attachments[0].ref === '@file:a.txt',
    'failed survives reload');
  ok('attachment staged/ref + submit failure classification');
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
