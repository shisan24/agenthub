// M13 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node 26 type stripping 执行。
// 覆盖：approval/clarify 摘要、active_list 解析与 waiting 过滤、events.since open_requests 解析、
//       open_request→收件箱项（含 raw 保留 / 缺 id 丢弃）、与本地卡片合并去重（srq-* 失效清理）、
//       统一角标计数（会话 + 多 id 合并）、跨会话过滤、缓存持久化（≤100 / 无 raw / 按 host+profile 清理）、
//       通知筛选键与已通知去重、轮询节流与参数/超时/错误文案。
// 用法：node tools/m13-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const file = path.join(ets, 'state/M13Logic.ets');
const outDir = path.join(root, 'entry/build/m13-logic-test');
const outFile = path.join(outDir, 'm13-logic-test.ts');

let src = fs.readFileSync(file, 'utf8');
src = src.replace(/import\s*\{[\s\S]*?\}\s*from\s*'[^']+';/g, '');
src = src.replace(/^export\s+/gm, '');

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

// 1. 摘要：approval / clarify / other、空白折叠与截断
{
  const a = summarizePendingRequest('approval', { description: '运行  命令\n确认', command: 'ls -la', tool_name: 'bash' });
  assert(a.method === 'approval', 'approval method');
  assert(a.summary === '运行 命令 确认 · $ ls -la', 'approval desc + cmd: ' + a.summary);
  const t = summarizePendingRequest('approval.request', { tool_name: 'write_file' });
  assert(t.method === 'approval' && t.summary === '工具：write_file', 'approval tool fallback: ' + t.summary);
  const empty = summarizePendingRequest('approval', {});
  assert(empty.summary === '请求批准一个操作', 'approval empty fallback');
  const c = summarizePendingRequest('clarify', {
    questions: [{ question: '选哪个版本？' }, { text: '是否继续' }, { prompt: '第三问' }]
  });
  assert(c.method === 'clarify', 'clarify method');
  assert(c.summary === '选哪个版本？ / 是否继续 等 3 个问题', 'clarify questions join: ' + c.summary);
  const c1 = summarizePendingRequest('clarify.request', { question: '补充说明' });
  assert(c1.summary === '补充说明', 'clarify single fallback');
  const c0 = summarizePendingRequest('clarify', {});
  assert(c0.summary === '需要你回答一个问题', 'clarify empty fallback');
  const o = summarizePendingRequest('tool.confirm', { description: '未知类型' });
  assert(o.method === 'other' && o.summary === '未知类型', 'other summary');
  const long = summarizePendingRequest('approval', { description: 'x'.repeat(300) });
  assert(long.summary.length === 120, 'approval desc clipped 120');
  assert(clipInboxText('  a\n\t b  ', 10) === 'a b', 'clip whitespace');
  ok('summarize pending requests');
}

// 2. active_list 解析与 waiting/空状态过滤
{
  const rows = parseActiveSessions({
    sessions: [
      { id: 's1', title: ' 等待会话 ', status: 'waiting' },
      { session_key: 's2', title: '空状态', status: '' },
      { id: 's3', title: '运行中', status: 'running' },
      { title: '无 id' },
      null,
      'bad'
    ]
  });
  assert(rows !== null && rows.length === 3, 'active sessions parsed 3');
  assert(rows![0].sid === 's1' && rows![0].title === '等待会话' && rows![0].status === 'waiting', 'row s1');
  assert(rows![1].sid === 's2' && rows![1].title === '空状态', 'session_key fallback');
  const poll = pollableSessions(rows!);
  assert(poll.length === 2 && poll[0].sid === 's1' && poll[1].sid === 's2', 'pollable waiting/empty only');
  assert(parseActiveSessions({}) === null, 'missing sessions -> null');
  assert(parseActiveSessions({ sessions: {} as Object }) === null, 'non-array sessions -> null');
  assert(parseActiveSessions(null) === null, 'null res -> null');
  assert(parseActiveSessions({ sessions: [] })!.length === 0, 'empty sessions ok');
  ok('parse active sessions + filter');
}

// 3. events.since open_requests 解析与收件箱项（raw 保留）
{
  const req0: Record<string, Object> = {
    id: 'srq-1',
    method: 'approval',
    params: { description: '执行脚本', command: 'bash run.sh' },
    created_at: 1700000000
  };
  const req1: Record<string, Object> = {
    id: 2,
    method: 'clarify.request',
    params: { questions: [{ question: '继续吗？' }] },
    session_id: 'sX'
  };
  const res: Record<string, Object> = { open_requests: [req0, req1, { method: 'approval' }, 'bad'] };
  const reqs = parseOpenRequests(res);
  assert(reqs !== null && reqs.length === 2, 'open_requests valid 2');
  assert(parseOpenRequests({}) === null, 'missing open_requests -> null');
  assert(parseOpenRequests({ open_requests: {} as Object }) === null, 'non-array -> null');
  assert(parseOpenRequests(null) === null, 'null -> null');
  const item0 = inboxItemFromOpenRequest('s1', '会话标题', req0);
  assert(item0 !== null, 'item0 parsed');
  assert(item0!.id === 'srq-1' && item0!.sessionId === 's1' && item0!.sessionTitle === '会话标题', 'item0 identity');
  assert(item0!.method === 'approval' && item0!.summary === '执行脚本 · $ bash run.sh', 'item0 method/summary');
  assert(item0!.createdAt === 1700000000000, 'seconds -> ms timestamp');
  assert(item0!.raw === req0, 'raw payload kept in memory');
  const item1 = inboxItemFromOpenRequest('s1', '', req1);
  assert(item1!.id === '2' && item1!.sessionId === 'sX' && item1!.method === 'clarify', 'number id + real sid');
  assert(item1!.summary === '继续吗？', 'item1 summary');
  assert(inboxItemFromOpenRequest('s1', 't', { method: 'approval' } as Record<string, Object>) === null, 'missing id -> null');
  const other = inboxItemFromOpenRequest('s1', 't', { id: 'x', method: 'tool.confirm', params: { description: 'd' } } as Record<string, Object>);
  assert(other!.method === 'other', 'unknown method -> other');
  ok('parse open_requests + inbox item');
}

// 4. 合并去重：服务端优先、srq-* 失效清理、按时间倒序
{
  const mk = (id: string, sid: string, at: number): PendingInboxItem => ({
    id, sessionId: sid, sessionTitle: '', method: 'approval', summary: id, createdAt: at
  });
  const polled = [mk('dup', 's1', 500), mk('dup', 's1', 999), mk('a', 's1', 100)];
  const local = [mk('dup', 's1', 1), mk('srq-old', 's1', 300), mk('srq-gone', 's2', 200), mk('p-local', 'cur', 400)];
  const merged = mergeInboxItems(polled, local, ['s1']);
  const ids = merged.map((x: PendingInboxItem): string => x.id);
  assert(ids.length === 4, 'merged count 4: ' + ids.join(','));
  assert(ids[0] === 'dup' && merged[0].createdAt === 500, 'polled wins + first wins');
  assert(ids.indexOf('srq-old') === -1, 'stale srq dropped for fresh session');
  assert(ids.indexOf('srq-gone') >= 0 && ids.indexOf('p-local') >= 0, 'unfetched session srq + local prompt kept');
  assert(ids.join(',') === 'dup,p-local,srq-gone,a', 'sorted by createdAt desc: ' + ids.join(','));
  const kept = mergeInboxItems([], [mk('srq-keep', 's1', 1)], []);
  assert(kept.length === 1 && kept[0].id === 'srq-keep', 'srq kept when no fresh session');
  ok('merge inbox items');
}

// 5. 统一角标计数（多 id 合并）与跨会话过滤
{
  const inbox: PendingInboxItem[] = [
    { id: 'srq-1', sessionId: 's1', sessionTitle: '', method: 'approval', summary: '', createdAt: 1 },
    { id: 'p-2', sessionId: 'cur', sessionTitle: '', method: 'clarify', summary: '', createdAt: 2 },
    { id: 'srq-1', sessionId: 's1', sessionTitle: '', method: 'approval', summary: '', createdAt: 3 }
  ];
  const local: PendingRefSource[] = [
    { sessionId: 'cur', ids: ['p-2', 'req-2'] },
    { sessionId: 'cur', ids: ['rid-x'] },
    { sessionId: 's1', ids: ['srq-1'] },
    { sessionId: 'cur', ids: [] },
    { sessionId: 's1', ids: ['  '] }
  ];
  const entries = collectPendingRequests(inbox, local);
  assert(entries.length === 3, 'pending entries 3: ' + entries.length.toString());
  let curEntry: PendingRequestEntry | null = null;
  for (const e of entries) {
    if (e.sessionId === 'cur' && e.ids.indexOf('p-2') >= 0) {
      curEntry = e;
    }
  }
  assert(curEntry !== null && curEntry!.ids.length === 2, 'prompt/req ids merged into one entry');
  const curLocal: PendingRefSource[] = [{ sessionId: 'cur', ids: ['p-2'] }];
  const cross = filterCrossSessionInbox([
    { id: 'srq-1', sessionId: 's1', sessionTitle: '', method: 'approval', summary: '', createdAt: 1 },
    { id: 'p-2', sessionId: 'cur', sessionTitle: '', method: 'clarify', summary: '', createdAt: 2 },
    { id: 'srq-other', sessionId: 'cur', sessionTitle: '', method: 'approval', summary: '', createdAt: 3 }
  ], curLocal, 'cur');
  assert(cross.length === 2 && cross[0].id === 'srq-1' && cross[1].id === 'srq-other', 'cross filter drops current dup only');
  assert(filterCrossSessionInbox(inbox, local, '').length === 3, 'empty current keeps all');
  ok('collect pending refs + cross filter');
}

// 6. 持久化：≤100、剥离 raw、按 host+profile 读写与清理
{
  const many: PendingInboxItem[] = [];
  for (let i = 0; i < 105; i++) {
    many.push({ id: 'id' + i.toString(), sessionId: 's' + i.toString(), sessionTitle: '标题', method: 'approval',
      summary: 'x'.repeat(300), createdAt: 1000 + i, raw: { big: 'y'.repeat(5000) } });
  }
  const slim = slimInboxItems(many);
  assert(slim.length === 100, 'cache cap 100');
  assert(slim[0].raw === undefined, 'raw stripped');
  assert(slim[0].summary.length === 160, 'summary clipped 160');
  assert(slim[0].sessionTitle.length <= 120, 'title clipped');
  const store1 = upsertInboxCacheStore('', 'h1', 'default', [
    { id: 'a', sessionId: 's1', sessionTitle: '会话一', method: 'approval', summary: '摘要', createdAt: 5, raw: { k: 1 } },
    { id: 'b', sessionId: 's2', sessionTitle: '会话二', method: 'clarify', summary: '问题', createdAt: 6 }
  ], 123456);
  assert(store1.indexOf('"raw"') === -1, 'serialized store has no raw');
  const entry = readInboxCacheFromStore(store1, 'h1', 'default');
  assert(entry !== null && entry!.items.length === 2 && entry!.at === 123456, 'read host+profile cache');
  assert(readInboxCacheFromStore(store1, 'h1', 'other') === null, 'profile scoped');
  const store2 = upsertInboxCacheStore(store1, 'h2', 'default',
    [{ id: 'c', sessionId: 's3', sessionTitle: '', method: 'clarify', summary: 'q', createdAt: 7 }], 200);
  assert(parseInboxCacheEntries(store2).length === 2, 'two host scopes kept');
  const store3 = removeInboxHostFromStore(store2, 'h1');
  const entries3 = parseInboxCacheEntries(store3);
  assert(entries3.length === 1 && entries3[0].scope === 'h2:default', 'remove host clears its profiles');
  assert(parseInboxCacheEntries('{bad').length === 0, 'corrupt store -> []');
  assert(inboxScope('h1', '') === 'h1:default', 'scope default profile');
  ok('inbox cache persistence');
}

// 7. 通知筛选：新发现 + 非当前会话 + 已通知键去重 + 仅 approval/clarify
{
  const mk = (id: string, sid: string, method: string): PendingInboxItem => ({
    id, sessionId: sid, sessionTitle: '会话', method, summary: 's', createdAt: 1
  });
  const items = [mk('a1', 's1', 'approval'), mk('a2', 's2', 'clarify'), mk('a3', 'cur', 'approval'),
    mk('a4', 's1', 'approval'), mk('a5', 's1', 'other'), mk('a1', 's1', 'approval')];
  const scope = inboxScope('h1', 'default');
  const notified = [inboxNotifyKey(scope, 's1', 'a4')];
  const fresh = selectInboxNotifications(items, notified, scope, 'cur');
  assert(fresh.length === 2, 'notify candidates 2: ' + fresh.length.toString());
  assert(fresh[0].id === 'a1' && fresh[1].id === 'a2', 'active/notified/other/dup filtered');
  assert(inboxNotifyKey('h1:default', 's1', 'a1') === 'inbox:h1:default:s1:a1', 'notify key format');
  const newOnes = newInboxItems(items, ['a1', 'a2']);
  assert(newOnes.length === 3 && newOnes[0].id === 'a3', 'new items diff prior ids');
  const all = selectInboxNotifications(items, [], scope, '');
  assert(all.length === 4, 'no active session includes a3');
  ok('inbox notification selection');
}

// 8. 节流 / 参数 / 超时常量 / 错误与部分失败文案
{
  assert(shouldPollInboxOnTick(100000, 70000, false, true, true), 'tick at 30s');
  assert(!shouldPollInboxOnTick(99999, 70000, false, true, true), 'tick at 29999ms blocked');
  assert(!shouldPollInboxOnTick(200000, 70000, true, true, true), 'inFlight blocks');
  assert(!shouldPollInboxOnTick(200000, 70000, false, false, true), 'not ready blocks');
  assert(!shouldPollInboxOnTick(200000, 70000, false, true, false), 'background blocks');
  assert(shouldPollInboxOnTick(1, 0, false, true, true), 'first attempt allowed');
  const pEmpty = buildActiveListParams('  ');
  assert(Object.keys(pEmpty).length === 0, 'active_list params omit empty current sid');
  const pCur = buildActiveListParams(' s1 ');
  assert(pCur['current_session_id'] === 's1', 'active_list params include current sid');
  const pSince = buildEventsSinceParams('s1');
  assert(pSince['session_id'] === 's1' && pSince['last_seen'] === 2147483647, 'events.since params last_seen max');
  assert(INBOX_RPC_TIMEOUT_MS === 8000 && INBOX_POLL_INTERVAL_MS === 30000 && INBOX_MAX_CONCURRENCY === 4, 'constants');
  assert(activeListErrorMessage('') === '获取活跃会话失败：这台电脑可能还不支持', 'active list default err');
  assert(refreshInboxErrorMessage('').indexOf('刷新待处理请求失败') === 0, 'refresh err prefix');
  assert(partialInboxError(['a', 'b', 'c', 'd']) === '部分会话未刷新（a、b、c 等）', 'partial err 4 names');
  assert(partialInboxError(['a', 'b']) === '部分会话未刷新（a、b）', 'partial err 2 names');
  assert(partialInboxError([]) === '', 'partial err empty');
  ok('throttle + params + errors');
}
`;

const code = src + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m13-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
