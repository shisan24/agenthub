// M9 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：6 位配对码校验/规范化、设备名默认值、请求体构造、配对应答解析、/hub/me paired、
//       403 bad_pair_code / rate_limited、429、其他 HTTP 与网络提示（网络提示由 HubHttp 负责）、
//       /hub/devices 解析（name/id/created/last_seen/expires/self）、排序、仅自己提示、
//       撤销流程（路径/确认文案/结果判定/成功与失败文案/设备列表错误）、
//       Cookie 头解析与上游登录 Cookie 判定（区分 hermes_hub_device 设备 Cookie）、配对成功后去向。
// 用法：node tools/m9-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'net/CookieJar.ets'),
  path.join(ets, 'state/M9Logic.ets')
];
const outDir = path.join(root, 'entry/build/m9-logic-test');
const outFile = path.join(outDir, 'm9-logic-test.ts');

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

// 1. 配对码校验：6 位数字、粘贴空格/连字符容错、长度/字母/空值拒绝
{
  assert(normalizePairCode('418302') === '418302', 'keep 6 digits');
  assert(normalizePairCode(' 418 302 ') === '418302', 'strip spaces');
  assert(normalizePairCode('418-302') === '418302', 'strip dash');
  assert(pairCodeError('418302') === '', '6 digits valid');
  assert(pairCodeError('418 302') === '', 'pasted with space valid');
  assert(pairCodeError('41830') !== '', '5 digits invalid');
  assert(pairCodeError('4183027') !== '', '7 digits invalid');
  assert(pairCodeError('41830a') !== '', 'letters invalid');
  assert(pairCodeError('') !== '', 'empty invalid');
  assert(pairCodeError('   ') !== '', 'blank invalid');
  assert(pairCodeError('41830a').indexOf('python -m hermes_hub pair') >= 0, 'error mentions pair command');
  assert(PAIR_CODE_HINT.indexOf('python -m hermes_hub pair') >= 0, 'hint mentions pair command');
  ok('pair code validation');
}

// 2. 设备名默认「鸿蒙设备」/ 去空白 / 截断
{
  assert(DEFAULT_DEVICE_NAME === '鸿蒙设备', 'default device name');
  assert(normalizeDeviceName('') === '鸿蒙设备', 'empty -> default');
  assert(normalizeDeviceName('   ') === '鸿蒙设备', 'blank -> default');
  assert(normalizeDeviceName(' 我的手机 ') === '我的手机', 'trim');
  assert(normalizeDeviceName('x'.repeat(100)).length === 64, 'cap 64');
  const body = JSON.parse(buildPairBody('418 302', '  '));
  assert(body.code === '418302', 'body code normalized');
  assert(body.name === '鸿蒙设备', 'body default name');
  const body2 = JSON.parse(buildPairBody('123456', 'tangxy-phone'));
  assert(body2.code === '123456' && body2.name === 'tangxy-phone', 'body custom name');
  ok('device name + pair body');
}

// 3. 配对成功应答解析（{ok:true,device:{id,name}}）与畸形应答
{
  const r = parsePairResult(JSON.stringify({ ok: true, device: { id: 'dev_1', name: '鸿蒙设备' } }));
  assert(r.ok === true && r.deviceId === 'dev_1' && r.deviceName === '鸿蒙设备', 'pair ok parsed');
  assert(r.errorCode === '' && r.detail === '', 'no error fields');
  const bad = parsePairResult(JSON.stringify({ error: 'bad_pair_code', detail: '配对码不正确' }));
  assert(bad.ok === false && bad.errorCode === 'bad_pair_code' && bad.detail === '配对码不正确', 'error parsed');
  assert(parsePairResult('not json').ok === false, 'malformed -> not ok');
  assert(parsePairResult('').ok === false, 'empty -> not ok');
  assert(parsePairResult(JSON.stringify({ ok: 'true' })).ok === false, 'string true not ok');
  ok('pair response parse');
}

// 4. /hub/me paired 判定与设备信息（expires 秒 -> 毫秒）
{
  assert(parseMePaired(JSON.stringify({ paired: true, device: { id: 'd1', name: '鸿蒙设备', expires: 1900000000 } })) === true, 'paired true');
  assert(parseMePaired(JSON.stringify({ paired: false, device: null })) === false, 'paired false');
  assert(parseMePaired(JSON.stringify({ paired: 'true' })) === false, 'string paired false');
  assert(parseMePaired('oops') === false, 'malformed false');
  const me = parseMeInfo(JSON.stringify({ paired: true, device: { id: 'd1', name: '手机', expires: 1900000000 } }));
  assert(me.paired === true && me.deviceId === 'd1' && me.deviceName === '手机', 'me info fields');
  assert(me.expires === 1900000000000, 'expires seconds -> ms');
  const meIso = parseMeInfo(JSON.stringify({ paired: true, device: { expires: '2027-01-02T03:04:05Z' } }));
  assert(meIso.expires === Date.parse('2027-01-02T03:04:05Z'), 'expires iso');
  assert(meIso.deviceId === '' && meIso.deviceName === '', 'missing device fields');
  ok('hub/me paired + me info');
}

// 5. 配对错误映射：403 bad_pair_code / rate_limited / bad_origin、429 Retry-After、404/502/503/未知
{
  const m1 = pairErrorMessage(403, JSON.stringify({ error: 'bad_pair_code', detail: 'x' }), '');
  assert(m1.indexOf('bad_pair_code') >= 0 && m1.indexOf('python -m hermes_hub pair') >= 0, '403 bad_pair_code');
  const m2 = pairErrorMessage(403, JSON.stringify({ error: 'rate_limited', detail: 'x' }), '60');
  assert(m2.indexOf('403 rate_limited') >= 0 && m2.indexOf('60 秒') >= 0, '403 rate_limited retry');
  const m3 = pairErrorMessage(403, JSON.stringify({ error: 'rate_limited' }), '');
  assert(m3.indexOf('403 rate_limited') >= 0 && m3.indexOf('稍后') >= 0, '403 rate_limited no retry');
  const m4 = pairErrorMessage(403, JSON.stringify({ error: 'bad_origin' }), '');
  assert(m4.indexOf('bad_origin') >= 0 && m4.indexOf('X-Hub-Client') >= 0, '403 bad_origin');
  const m5 = pairErrorMessage(403, '', '');
  assert(m5.indexOf('403') >= 0, '403 unknown');
  const m6 = pairErrorMessage(429, JSON.stringify({ error: 'rate_limited' }), '37');
  assert(m6.indexOf('37 秒') >= 0 && m6.indexOf('429') >= 0, '429 with retry-after');
  const m7 = pairErrorMessage(429, '', '');
  assert(m7.indexOf('稍后') >= 0 && m7.indexOf('429') >= 0, '429 without retry-after');
  assert(pairErrorMessage(400, '', '').indexOf('格式') >= 0, '400 format');
  assert(pairErrorMessage(404, '', '').indexOf('Hub') >= 0, '404 not hub');
  assert(pairErrorMessage(502, '', '').indexOf('网关') >= 0, '502 gateway');
  assert(pairErrorMessage(503, '', '').indexOf('503') >= 0, '503');
  assert(pairErrorMessage(200, '', '').indexOf('ok:true') >= 0, '200 but ok false');
  assert(pairErrorMessage(500, '', '').indexOf('500') >= 0, '500 generic');
  assert(pairConfirmErrorMessage(401, '', '').indexOf('401') >= 0, 'me 401');
  assert(pairConfirmErrorMessage(429, '', '9').indexOf('9 秒') >= 0, 'me 429');
  assert(pairConfirmErrorMessage(503, '', '').indexOf('503') >= 0, 'me 503');
  ok('pair error mapping');
}

// 6. /hub/devices 解析：字段齐全、秒/ISO 时间、缺失 id/name 容错、self 严格布尔、畸形输入
{
  const body = JSON.stringify({
    devices: [
      { id: 'dev_self', name: '鸿蒙设备', created: 1800000000, last_seen: 1800003600, expires: 1900000000, self: true },
      { id: 'dev_other', name: '办公室手机', created: '2026-01-02T03:04:05Z', last_seen: 1800000000000, expires: '2026-12-31T00:00:00Z', self: false },
      { id: 'dev_noself', name: '', created: null, last_seen: 'bad', expires: 0, self: 'true' },
      { id: '', name: 'skip no id', self: false },
      null,
      'junk'
    ]
  });
  const ds = parseDevices(body);
  assert(ds.length === 3, 'valid devices kept, invalid skipped');
  assert(ds[0].id === 'dev_self' && ds[0].name === '鸿蒙设备' && ds[0].self === true, 'self device fields');
  assert(ds[0].created === 1800000000000, 'created seconds -> ms');
  assert(ds[0].lastSeen === 1800003600000, 'last_seen seconds -> ms');
  assert(ds[0].expires === 1900000000000, 'expires seconds -> ms');
  assert(ds[1].id === 'dev_other' && ds[1].name === '办公室手机' && ds[1].self === false, 'other device');
  assert(ds[1].created === Date.parse('2026-01-02T03:04:05Z'), 'created iso');
  assert(ds[1].lastSeen === 1800000000000, 'last_seen ms kept');
  assert(ds[1].expires === Date.parse('2026-12-31T00:00:00Z'), 'expires iso');
  assert(ds[2].name === '未命名设备', 'empty name fallback');
  assert(ds[2].self === false, 'string self not true');
  assert(ds[2].created === 0 && ds[2].lastSeen === 0 && ds[2].expires === 0, 'bad times -> 0');
  assert(parseDevices('{}').length === 0, 'missing devices array');
  assert(parseDevices('{"devices":null}').length === 0, 'null devices');
  assert(parseDevices('xxx').length === 0, 'malformed');
  ok('devices parse');
}

// 7. 排序 / self / 仅自己时提示「其他设备请在电脑上管理」
{
  const a = { id: 'a', name: 'A', created: 0, lastSeen: 100, expires: 0, self: false };
  const s = { id: 's', name: 'S', created: 0, lastSeen: 50, expires: 0, self: true };
  const b = { id: 'b', name: 'B', created: 0, lastSeen: 200, expires: 0, self: false };
  const sorted = sortDevices([a, b, s]);
  assert(sorted.length === 3 && sorted[0].id === 's', 'self first');
  assert(sorted[1].id === 'b' && sorted[2].id === 'a', 'others by last_seen desc');
  assert(selfDevice([a, s, b]).id === 's', 'selfDevice finds self');
  assert(selfDevice([a, b]) === null, 'selfDevice none');
  assert(hasOtherDevices([a, s]) === true, 'has other');
  assert(hasOtherDevices([s]) === false, 'only self');
  assert(hasOtherDevices([]) === false, 'empty');
  const only = devicesHint([s]);
  assert(only.indexOf('其他设备请在电脑上管理') >= 0, 'only-self hint text');
  assert(devicesHint([s, a]) === '', 'multi no hint');
  assert(devicesHint([]) === '', 'empty no hint');
  assert(formatDeviceTime(0) === '未知', 'format 0');
  assert(formatDeviceTime(1800000000000).match(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/) !== null, 'format datetime');
  ok('sort + self + hint');
}

// 8. 撤销流程：路径、可撤销判定、确认文案（自己/其他）、结果判定、成功文案
{
  assert(revokePath('dev_1') === '/hub/devices/dev_1', 'revoke path');
  assert(revokePath('a/b c') === '/hub/devices/a%2Fb%20c', 'revoke path encodes id');
  const selfD = { id: 'dev_self', name: '鸿蒙设备', created: 0, lastSeen: 0, expires: 0, self: true };
  const otherD = { id: 'dev_other', name: '办公室手机', created: 0, lastSeen: 0, expires: 0, self: false };
  const noId = { id: '  ', name: 'x', created: 0, lastSeen: 0, expires: 0, self: false };
  assert(canRevokeDevice(selfD) === true && canRevokeDevice(otherD) === true, 'can revoke');
  assert(canRevokeDevice(noId) === false, 'no id cannot revoke');
  const ctSelf = revokeConfirmText(selfD);
  assert(ctSelf.indexOf('本机') >= 0 && ctSelf.indexOf('1008') >= 0, 'self confirm text');
  const ctOther = revokeConfirmText(otherD);
  assert(ctOther.indexOf('办公室手机') >= 0 && ctOther.indexOf('1008') >= 0, 'other confirm text');
  assert(parseRevokeResult('{"ok":true}') === true, 'revoke ok');
  assert(parseRevokeResult('{"ok":false}') === false, 'revoke ok false');
  assert(parseRevokeResult('bad') === false, 'revoke malformed false');
  assert(revokeSuccessMessage(selfD).indexOf('电脑列表') >= 0, 'self success text');
  assert(revokeSuccessMessage(otherD).indexOf('办公室手机') >= 0, 'other success text');
  ok('revoke flow pure logic');
}

// 9. 设备列表与撤销错误映射
{
  assert(devicesErrorMessage(401, '', '').indexOf('401') >= 0, 'devices 401');
  assert(devicesErrorMessage(403, JSON.stringify({ error: 'forbidden' }), '').indexOf('forbidden') >= 0, 'devices 403');
  assert(devicesErrorMessage(429, '', '15').indexOf('15 秒') >= 0, 'devices 429');
  assert(devicesErrorMessage(404, '', '').indexOf('404') >= 0, 'devices 404');
  assert(devicesErrorMessage(500, '', '').indexOf('500') >= 0, 'devices 500');
  assert(revokeErrorMessage(200, '{"ok":false}', '').indexOf('ok:true') >= 0, 'revoke 200 ok false');
  assert(revokeErrorMessage(401, '', '').indexOf('401') >= 0, 'revoke 401');
  assert(revokeErrorMessage(403, JSON.stringify({ error: 'forbidden' }), '').indexOf('403') >= 0, 'revoke 403');
  assert(revokeErrorMessage(404, '', '').indexOf('404') >= 0, 'revoke 404');
  assert(revokeErrorMessage(429, '', '8').indexOf('8 秒') >= 0, 'revoke 429');
  assert(revokeErrorMessage(500, '', '').indexOf('500') >= 0, 'revoke 500');
  ok('devices + revoke error mapping');
}

// 10. 上游 Cookie 判定：只有 hermes_hub_device 不算上游；任意其它非空 cookie 算上游
{
  assert(HUB_DEVICE_COOKIE === 'hermes_hub_device', 'device cookie name');
  assert(hasUpstreamCookiesFor('') === false, 'empty header no upstream');
  assert(hasUpstreamCookiesFor('   ') === false, 'blank header no upstream');
  assert(hasUpstreamCookiesFor('hermes_hub_device=abc') === false, 'only device cookie');
  assert(hasUpstreamCookiesFor('hermes_hub_device=abc;') === false, 'device cookie trailing semicolon');
  assert(hasUpstreamCookiesFor('  hermes_hub_device = abc  ') === false, 'device cookie spaces');
  assert(hasUpstreamCookiesFor('hermes_hub_device=abc; session=xyz') === true, 'device + upstream');
  assert(hasUpstreamCookiesFor('session=xyz; hermes_hub_device=abc') === true, 'upstream + device');
  assert(hasUpstreamCookiesFor('session=xyz') === true, 'upstream only');
  assert(hasUpstreamCookiesFor('a=b; c=d') === true, 'other cookies upstream');
  assert(hasUpstreamCookiesFor('hermes_hub_device=abc; broken; empty=') === false, 'malformed/empty ignored');
  assert(hasUpstreamCookiesFor('hermes_hub_device=') === false, 'empty device value ignored');
  assert(hasUpstreamCookiesFor('other_hermes_hub_device=abc') === true, 'similar name is not device cookie');
  assert(hasUpstreamCookiesFor('hermes_hub_device=abc; token=Zm9v=bar') === true, 'cookie value containing = is upstream');
  const entries = parseCookieHeaderEntries('a=1; b=2=3; ; c=');
  assert(entries.length === 2 && entries[0].name === 'a' && entries[0].value === '1', 'entries parse a');
  assert(entries[1].name === 'b' && entries[1].value === '2=3', 'entries keep value equals');
  assert(hasUpstreamCookiesFor('hermes_hub_device=abc; =value') === false, 'no-name token ignored');
  ok('upstream cookie detection');
}

// 11. 配对成功后去向 + 提示文案常量（M9 修复：仅设备 Cookie 不误判已登录）
{
  assert(pairSuccessNext(false) === PAIR_SUCCESS_LOGIN, 'no upstream -> login notice');
  assert(pairSuccessNext(true) === PAIR_SUCCESS_DIRECT_SESSIONS, 'has upstream -> direct sessions');
  assert(PAIRED_LOGIN_NOTICE.indexOf('账号密码') >= 0, 'paid notice asks password');
  assert(PAIRED_UPSTREAM_EXPIRED_NOTICE.indexOf('上游会话已失效') >= 0 &&
    PAIRED_UPSTREAM_EXPIRED_NOTICE.indexOf('账号密码') >= 0, 'expired upstream notice');
  assert(PAIRED_ONLY_LABEL === '已配对、待登录', 'paired-only label');
  ok('pair success next + notices');
}
`;

const code = bundle + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m9-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
