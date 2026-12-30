// M4 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node 26 type stripping 执行。
// 覆盖：通知文案（锁屏隐私）/渠道/去重/目标校验、分享 shareId/账本/pending/Want 文本多键兼容、草稿追加与作用域。
// 用法：node tools/m4-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'state/NotificationLogic.ets'),
  path.join(ets, 'state/ShareStore.ets'),
  path.join(ets, 'state/DraftStore.ets')
];
const outDir = path.join(root, 'entry/build/m4-logic-test');
const outFile = path.join(outDir, 'm4-logic-test.ts');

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

// 1. 通知文案：标签 + 会话标题，绝不包含命令/问题/正文
{
  const a: NotificationCopy = notificationCopyFor('approval', '合同审查会话');
  assert(a.title === '需要你审批', 'approval title');
  assert(a.text === '合同审查会话', 'approval text is session title only');
  const c: NotificationCopy = notificationCopyFor('clarify', '施工方案');
  assert(c.title === '请你回答' && c.text === '施工方案', 'clarify copy');
  const d: NotificationCopy = notificationCopyFor('done', '');
  assert(d.title === '回复已完成' && d.text === 'AgentHub 会话', 'done fallback title');
  const longTitle: string = '非'.repeat(200);
  const t: NotificationCopy = notificationCopyFor('done', longTitle);
  assert(t.text.length === 120, 'title truncated to 120');
  assert(Object.keys(a).length === 2 && typeof a.title === 'string' && typeof a.text === 'string',
    'copy only carries label + session title fields');
  ok('notification copy (lock-screen safe)');
}

// 2. 渠道映射：审批/澄清 → 社交沟通；完成 → 服务信息；未知 → OTHER
{
  assert(notificationSlotFor('approval') === 'SOCIAL_COMMUNICATION', 'approval slot');
  assert(notificationSlotFor('clarify') === 'SOCIAL_COMMUNICATION', 'clarify slot');
  assert(notificationSlotFor('done') === 'SERVICE_INFORMATION', 'done slot');
  assert(notificationSlotFor('bogus') === 'OTHER_TYPES', 'unknown slot');
  ok('notification slot mapping');
}

// 3. 去重键与通知决策（前/后台、当前/非当前会话、prompt_id/request_id 去重）
{
  assert(approvalDedupeKey('p_1', 'r_1') === 'p:p_1', 'prefer prompt_id');
  assert(approvalDedupeKey('', 'r_1') === 'r:r_1', 'fallback request_id');
  assert(approvalDedupeKey('  ', '') === '', 'no id -> empty key');
  assert(messageCompleteDedupeKey('s1', 't1', 0) === 'done:s1:t1', 'done key by turn');
  assert(messageCompleteDedupeKey('s1', '', 7) === 'done:s1:seq7', 'done key fallback seq');
  assert(messageCompleteDedupeKey('', 't1', 0) === '', 'done key needs session');

  const approvalInput: NotifyInput = {
    eventType: 'approval.request', kind: 'approval', sessionId: 's1', promptId: 'p_1', requestId: 'r_1', turnId: '', seq: 9
  };
  const fgSame: NotifyDecision = decideNotification(approvalInput, 's1', true, []);
  assert(!fgSame.notify, 'foreground same session suppressed');
  assert(fgSame.dedupeKey === 'p:p_1', 'decision carries dedupe key');
  const bgSame: NotifyDecision = decideNotification(approvalInput, 's1', false, []);
  assert(bgSame.notify && bgSame.kind === 'approval', 'background same session notified');
  const fgOther: NotifyDecision = decideNotification(approvalInput, 's2', true, []);
  assert(fgOther.notify, 'foreground other session notified');
  const dup: NotifyDecision = decideNotification(approvalInput, 's2', true, ['p:p_1']);
  assert(!dup.notify, 'same prompt_id deduped');
  const dupReq: NotifyInput = {
    eventType: 'server.request', kind: 'approval', sessionId: 's1', promptId: '', requestId: 'r_9', turnId: '', seq: 0
  };
  const r1: NotifyDecision = decideNotification(dupReq, 's1', false, []);
  assert(r1.notify && r1.dedupeKey === 'r:r_9' && r1.kind === 'approval', 'server request uses request_id');
  const r2: NotifyDecision = decideNotification(dupReq, 's1', false, ['r:r_9']);
  assert(!r2.notify, 'same request_id deduped');

  const clarifyInput: NotifyInput = {
    eventType: 'clarify.request', kind: 'clarify', sessionId: 's1', promptId: 'p_2', requestId: '', turnId: '', seq: 3
  };
  const c1: NotifyDecision = decideNotification(clarifyInput, 's1', false, []);
  assert(c1.notify && c1.kind === 'clarify' && c1.dedupeKey === 'p:p_2', 'clarify decision');

  const doneInput: NotifyInput = {
    eventType: 'message.complete', kind: 'done', sessionId: 's1', promptId: '', requestId: '', turnId: 't_9', seq: 12
  };
  const d1: NotifyDecision = decideNotification(doneInput, 's1', false, []);
  assert(d1.notify && d1.kind === 'done' && d1.dedupeKey === 'done:s1:t_9', 'done decision');
  const d2: NotifyDecision = decideNotification(doneInput, 's2', true, ['done:s1:t_9']);
  assert(!d2.notify, 'done deduped by session+turn');
  const noId: NotifyInput = {
    eventType: 'approval.request', kind: 'approval', sessionId: 's1', promptId: '', requestId: '', turnId: '', seq: 0
  };
  assert(!decideNotification(noId, 's2', true, []).notify, 'approval without id not notified');
  const unsupported: NotifyInput = {
    eventType: 'message.delta', kind: 'done', sessionId: 's1', promptId: '', requestId: '', turnId: 't1', seq: 1
  };
  assert(!decideNotification(unsupported, 's2', true, []).notify, 'unsupported event skipped');
  const noSid: NotifyInput = {
    eventType: 'approval.request', kind: 'approval', sessionId: '', promptId: 'p_3', requestId: '', turnId: '', seq: 0
  };
  assert(!decideNotification(noSid, '', false, []).notify, 'missing session id skipped');
  ok('notification dedupe + foreground/background policy');
}

// 4. 已通知账本：去重移动、上限淘汰、解析容错、序列化往返
{
  assert(notifiedKeysContain(['a', 'b'], 'b') && !notifiedKeysContain(['a'], 'c'), 'contains');
  let keys: string[] = [];
  for (let i = 0; i < 5; i++) {
    keys = notifiedKeysWith(keys, 'k' + i.toString(), 5);
  }
  assert(keys.length === 5 && keys[0] === 'k0' && keys[4] === 'k4', 'append keeps order');
  keys = notifiedKeysWith(keys, 'k0', 5);
  assert(keys.length === 5 && keys[4] === 'k0' && keys[0] === 'k1', 're-append moves to end');
  keys = notifiedKeysWith(keys, 'k9', 5);
  assert(keys.length === 5 && keys[0] === 'k2' && keys[4] === 'k9', 'overflow evicts oldest');
  const parsed: string[] = parseNotifiedKeys('["a",1,"a","", "b"]');
  assert(parsed.length === 2 && parsed[0] === 'a' && parsed[1] === 'b', 'parse filters invalid/dupes');
  assert(parseNotifiedKeys('not json').length === 0, 'parse tolerant');
  assert(serializeNotifiedKeys(['x', 'y']) === '["x","y"]', 'serialize');
  ok('notified ledger');
}

// 5. 通知目标：校验、序列化往返、Want 参数互转、事件 ID / 通知 ID
{
  const target: NotificationTarget = makeNotificationTarget('s_1', '', 'host_1', 'approval', 'ev_abc', 1800000123456);
  assert(target.v === 2 && target.profile === 'default', 'make defaults profile');
  assert(isValidNotificationTarget(target), 'valid target');
  const raw: string = serializeNotificationTarget(target);
  const back: NotificationTarget | null = parseNotificationTarget(raw);
  assert(back !== null && back.sessionId === 's_1' && back.serverId === 'host_1' && back.kind === 'approval', 'target roundtrip');
  assert(parseNotificationTarget('') === null && parseNotificationTarget('{}') === null, 'invalid target rejected');
  assert(parseNotificationTarget('{"v":2}') === null, 'missing fields rejected');
  const badKind: NotificationTarget = makeNotificationTarget('s', 'default', 'h', 'bogus', 'ev', 1);
  assert(!isValidNotificationTarget(badKind), 'bogus kind rejected');
  const withCtrl: NotificationTarget = makeNotificationTarget('s\u0001', 'default', 'h', 'done', 'ev', 1);
  assert(!isValidNotificationTarget(withCtrl), 'control char rejected');
  const sidAlias: NotificationTarget | null = parseNotificationTarget('{"sid":"s_2","serverId":"h1","profile":"work","kind":"clarify"}');
  assert(sidAlias !== null && sidAlias.sessionId === 's_2' && sidAlias.profile === 'work', 'sid alias accepted');

  const params: Record<string, Object> = targetToWantParams(target);
  const fromParams: NotificationTarget | null = targetFromWantParams(params);
  assert(fromParams !== null && fromParams.sessionId === 's_1' && fromParams.kind === 'approval' &&
    fromParams.serverId === 'host_1', 'want params roundtrip');
  assert(targetFromWantParams({ 'sessionId': 's' } as Record<string, Object>) === null, 'incomplete want params rejected');

  const id1: number = notificationIdFor('p:p_1:s1');
  const id2: number = notificationIdFor('p:p_1:s1');
  assert(id1 > 0 && id1 === id2 && Number.isInteger(id1), 'notification id stable positive');
  assert(notificationIdFor('a') !== notificationIdFor('b'), 'notification ids differ');
  const ev1: string = eventIdFor('p:p_1');
  assert(ev1 === eventIdFor('p:p_1') && ev1.startsWith('ev_') && ev1.length === 11, 'event id stable');
  ok('notification target + ids');
}

// 6. shareId 规则与账本存储键
{
  const id: string = newShareId(1800000123456, 123456789);
  assert(isValidShareId(id), 'generated share id valid');
  assert(isValidShareId('sh_8f3a2c1d'), 'fixture share id valid');
  assert(isValidShareId('A-b_1234'), 'underscore/dash allowed');
  assert(!isValidShareId('short'), 'too short rejected');
  assert(!isValidShareId('bad id with space'), 'space rejected');
  assert(!isValidShareId('a'.repeat(97)), 'too long rejected');
  assert(!isValidShareId('bad$id123'), 'illegal char rejected');
  assert(shareAppliedStorageKey('sh_8f3a2c1d') === 'share_applied_v1_sh_8f3a2c1d', 'applied key');
  assert(shareAppliedStorageKey('bad') === '', 'invalid share id has no key');
  assert(shareScope('h1', '') === 'h1:default' && shareScope('h1', 'work') === 'h1:work', 'scope');
  ok('share id + keys');
}

// 7. Want 分享文本多键兼容
{
  assert(extractSharedText({ 'ability.params.stream': ['stream text'], 'text': 't' } as Record<string, Object>) === 'stream text', 'stream array');
  assert(extractSharedText({ 'ability.params.stream': 'stream str' } as Record<string, Object>) === 'stream str', 'stream string');
  assert(extractSharedText({ 'ohos.extra.param.key.content': 'extra content' } as Record<string, Object>) === 'extra content', 'extra key content');
  assert(extractSharedText({ 'ability.params.content': 'params content' } as Record<string, Object>) === 'params content', 'params content');
  assert(extractSharedText({ 'text': 'plain text' } as Record<string, Object>) === 'plain text', 'text field');
  assert(extractSharedText({ 'content': 'content field' } as Record<string, Object>) === 'content field', 'content field');
  const priority: string = extractSharedText({
    'text': 'low',
    'ohos.extra.param.key.content': 'high',
    'ability.params.stream': ['top']
  } as Record<string, Object>);
  assert(priority === 'top', 'priority order');
  assert(extractSharedText({ 'text': '   ', 'content': 'fallback' } as Record<string, Object>) === 'fallback',
    'blank string falls through to next key');
  assert(extractSharedText({} as Record<string, Object>) === '', 'empty params -> empty');
  ok('want share text extraction');
}

// 8. pending share + 草稿追加/作用域
{
  const pending: PendingShare = { shareId: 'sh_8f3a2c1d', text: '分享正文', receivedAt: 123 };
  const raw: string = serializePendingShare(pending);
  const back: PendingShare | null = parsePendingShare(raw);
  assert(back !== null && back.shareId === 'sh_8f3a2c1d' && back.text === '分享正文' && back.receivedAt === 123, 'pending roundtrip');
  assert(parsePendingShare('') === null && parsePendingShare('{"shareId":"bad","text":"x"}') === null, 'invalid pending rejected');
  assert(parsePendingShare('{"shareId":"sh_8f3a2c1d","text":"   "}') === null, 'blank text rejected');

  assert(previewShareText('abcdef', 800) === 'abcdef', 'short preview');
  const longText: string = 'x'.repeat(900);
  const preview: string = previewShareText(longText, 800);
  assert(preview.length === 800 && preview.endsWith('…'), 'preview truncated to 800');

  assert(appendDraftText('', 'new') === 'new', 'append into empty draft');
  assert(appendDraftText('old', '') === 'old', 'empty addition keeps draft');
  assert(appendDraftText('old', 'new') === 'old\n\nnew', 'append separated by blank line');
  assert(appendDraftText('old\n', 'new') === 'old\n\nnew', 'existing trailing newline handled');
  assert(appendDraftText('old\n\n', 'new') === 'old\n\n\nnew', 'existing double newline adds one more');
  assert(draftScopeKey('h1', 'default', '__new__') !== draftScopeKey('h1', 'default', 's_1'), 'new-session draft scope isolated');
  assert(draftStorageKey('h1', '', '__new__') === 'ndraft_v1_h1:default:__new__', 'draft storage key');
  ok('pending share + draft append/scope');
}

// 9. 分享账本：幂等、60 条上限、淘汰、解析容错
{
  const e1: ShareLedgerEntry = { shareId: 'sh_8f3a2c1d', scope: 'h1:default', sid: 's1', at: 1 };
  const e2: ShareLedgerEntry = { shareId: 'sh_8f3a2c1e', scope: 'h1:default', sid: 's1', at: 2 };
  let ledger: ShareLedgerEntry[] = [];
  ledger = appendShareLedgerEntry(ledger, e1, 60);
  ledger = appendShareLedgerEntry(ledger, e2, 60);
  assert(ledger.length === 2 && ledger[0].shareId === 'sh_8f3a2c1e', 'newest first');
  const again: ShareLedgerEntry[] = appendShareLedgerEntry(ledger, e1, 60);
  assert(again.length === 2 && shareLedgerContains(again, e1.shareId), 'duplicate shareId not appended');
  assert(shareLedgerContains(ledger, 'sh_8f3a2c1d') && !shareLedgerContains(ledger, 'sh_00000000'), 'contains');

  let big: ShareLedgerEntry[] = [];
  for (let i = 0; i < 65; i++) {
    const sid: string = 's' + i.toString();
    const id: string = 'sh_' + (10000000 + i).toString();
    big = appendShareLedgerEntry(big, { shareId: id, scope: 'h1:default', sid: sid, at: i }, 60);
  }
  assert(big.length === 60, 'ledger capped at 60');
  assert(big[0].shareId === 'sh_10000064' && big[59].shareId === 'sh_10000005', 'oldest evicted');
  const evicted: string[] = evictedShareIds(ledger.concat([big[0]]), big);
  assert(evicted.length >= 1, 'evicted list non-empty');

  const raw: string = serializeShareLedger(ledger);
  const parsed: ShareLedgerEntry[] = parseShareLedger(raw);
  assert(parsed.length === 2 && parsed[0].shareId === ledger[0].shareId && parsed[1].sid === 's1', 'ledger roundtrip');
  const tolerant: ShareLedgerEntry[] = parseShareLedger('[{"shareId":"bad"},{"shareId":"sh_8f3a2c1d","scope":"h","sid":"s","at":9}]');
  assert(tolerant.length === 1 && tolerant[0].shareId === 'sh_8f3a2c1d', 'parse filters invalid entries');
  assert(parseShareLedger('oops').length === 0, 'parse tolerant');
  ok('share ledger');
}

// 10. 端到端纯逻辑：重投 shareId 不双写；通知去重后重放不重复通知
{
  // 分享：首次应用 → 账本命中；重投只补 ACK（不追加）
  const id: string = newShareId(Date.now(), 42);
  const draftBefore: string = '已有草稿';
  const appliedOnce: string = appendDraftText(draftBefore, '分享内容');
  let ledger: ShareLedgerEntry[] = appendShareLedgerEntry([], {
    shareId: id, scope: shareScope('h1', 'default'), sid: 's1', at: 1
  }, 60);
  const redeliver: boolean = shareLedgerContains(ledger, id);
  assert(redeliver, 'same shareId marked applied');
  const draftAfterRedeliver: string = redeliver ? draftBefore : appendDraftText(draftBefore, '分享内容');
  assert(draftAfterRedeliver === draftBefore, 'redelivery does not append draft again');
  assert(appliedOnce === '已有草稿\n\n分享内容', 'first apply appends once');
  assert(parsePendingShare(serializePendingShare({ shareId: id, text: '分享内容', receivedAt: 5 })) !== null, 'pending valid for ack flow');

  // 通知：首次后台通知 → 记键 → 重放不再通知
  const input: NotifyInput = {
    eventType: 'approval.request', kind: 'approval', sessionId: 's1', promptId: 'p_x', requestId: 'r_x', turnId: '', seq: 1
  };
  let notified: string[] = [];
  const first: NotifyDecision = decideNotification(input, '', false, notified);
  assert(first.notify, 'first delivery notifies');
  notified = notifiedKeysWith(notified, first.dedupeKey, 200);
  const replay: NotifyDecision = decideNotification(input, '', false, notified);
  assert(!replay.notify, 'replay deduped');
  ok('end-to-end dedupe');
}

// 11. P1-3 全局待办纯逻辑：key 稳定性、去重 upsert、按项/按会话移除
{
  assert(pendingKeyFor('approval', 's1', 'p1', 'r1') === 'approval|s1|p1', 'pending key prompt');
  assert(pendingKeyFor('clarify', 's1', '', 'r9') === 'clarify|s1|r9', 'pending key request fallback');
  const mk = (kind: string, sid: string, ref: string, detail: string): PendingNoticeItem => ({
    key: pendingKeyFor(kind, sid, ref, ''), kind: kind, sessionId: sid, sessionTitle: 'T ' + sid,
    promptId: ref, requestId: '', detail: detail, toolName: '', hostId: 'h1', profile: 'default', receivedAt: 1
  });
  let items: PendingNoticeItem[] = [];
  items = upsertPendingItem(items, mk('approval', 's1', 'p1', 'cmd1'));
  items = upsertPendingItem(items, mk('approval', 's2', 'p2', 'cmd2'));
  assert(items.length === 2, 'two pending');
  items = upsertPendingItem(items, mk('approval', 's1', 'p1', 'cmd1b'));
  assert(items.length === 2 && items[1].sessionId === 's1' && items[1].detail === 'cmd1b', 'upsert dedupe moves to end');
  const capped: PendingNoticeItem[] = upsertPendingItem(items, mk('clarify', 's3', 'q1', 'q'), 1);
  assert(capped.length === 1 && capped[0].key === 'clarify|s3|q1', 'pending cap keeps newest');
  assert(upsertPendingItem(items, { ...mk('approval', '', '', ''), key: '' }).length === 2, 'empty key ignored');
  const removed: PendingNoticeItem[] = removePendingItem(items, 'approval', 's1', 'p1', '');
  assert(removed.length === 1 && removed[0].sessionId === 's2', 'remove by key');
  const bySid: PendingNoticeItem[] = removePendingForSession(items, 's2');
  assert(bySid.length === 1 && bySid[0].sessionId === 's1', 'remove by session');
  ok('global pending list helpers');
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
