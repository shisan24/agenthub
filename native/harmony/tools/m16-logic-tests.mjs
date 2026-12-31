// M16 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node 26 type stripping 执行。
// 覆盖：peers/messages 路径与 limit 规则、peers 响应归一化（ok/unsupported/unauthorized/
//       ambiguous/error 分支、不报假空）、messages 响应归一化（纯文本/角色/时间）、错误文案、
//       分组展示与分态（加载态由页面驱动；未配置/旧 Hub 不支持/无匹配/隐藏）。
// 用法：node tools/m16-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'state/M5Logic.ets'),
  path.join(ets, 'state/M16Logic.ets')
];
const outDir = path.join(root, 'entry/build/m16-logic-test');
const outFile = path.join(outDir, 'm16-logic-test.ts');

let src = '';
for (const file of files) {
  let part = fs.readFileSync(file, 'utf8');
  part = part.replace(/import\s*\{[\s\S]*?\}\s*from\s*'[^']+';/g, '');
  part = part.replace(/^export\s+/gm, '');
  src += part + '\n';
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

// 与 fixtures/hub/01-peers-sessions.http.json 对齐
const LIST_OK = {
  ok: true,
  peers: [
    {
      peerId: 'peer_3f9a', name: '办公室电脑', sourceLabel: '办公室电脑', url: 'http://192.168.1.20:9119',
      effectiveProfile: 'default', ok: true, status: 'ok', errorCode: '', retryable: false, error: '',
      sessions: [
        {
          id: 's_77aa', title: '劳动仲裁答辩', source: 'cli', message_count: 18,
          started_at: 1799900000.0, last_activity_at: 1799950000.0, pinned: false, ended_at: null,
          preview: '答辩要点：一是主体不适格……'
        }
      ]
    },
    {
      peerId: 'peer_91bc', name: '家里电脑', sourceLabel: '家里电脑', url: 'https://home.example.ts.net',
      effectiveProfile: 'work', ok: false, status: 'unreachable', errorCode: 'peer_unreachable',
      retryable: true, error: 'timed out', sessions: []
    }
  ]
};

// 1. limit 规则与路径
{
  assert(peerLimit('') === 4 && peerLimit('   ') === 4, 'limit idle 4');
  assert(peerLimit('仲裁') === 20 && peerLimit(' ab ') === 20, 'limit search 20');
  assert(peersSessionsPath('') === '/hub/peers/sessions?q=&limit=4', 'path idle: ' + peersSessionsPath(''));
  assert(peersSessionsPath('  仲裁  ') === '/hub/peers/sessions?q=' + encodeURIComponent('仲裁') + '&limit=20',
    'path search trimmed+encoded: ' + peersSessionsPath('  仲裁  '));
  assert(peersSessionsPath('a b', 8) === '/hub/peers/sessions?q=a%20b&limit=8', 'explicit limit');
  assert(peersSessionsPath('abc', 0) === '/hub/peers/sessions?q=abc&limit=20', 'limit<=0 falls back to rule');
  assert(peersSessionsPath('', -3) === '/hub/peers/sessions?q=&limit=4', 'negative limit falls back');
  assert(peerMessagesPath('peer_3f9a', 's_77aa') ===
    '/hub/peers/sessions/peer_3f9a/messages?sid=s_77aa', 'messages path');
  assert(peerMessagesPath(' office/1 ', ' s 1 ') ===
    '/hub/peers/sessions/office%2F1/messages?sid=s%201', 'messages path encoded: ' + peerMessagesPath(' office/1 ', ' s 1 '));
  ok('paths + limit rule');
}

// 2. peers 响应归一化：ok 分支
{
  const r = normalizePeersResponse(200, LIST_OK);
  assert(r.kind === 'ok' && r.peers.length === 2 && r.httpStatus === 200, 'list ok peers');
  assert(r.topStatus === 'ok' && r.topErrorCode === '' && r.topRetryable === false, 'top status');
  const g0 = r.peers[0];
  assert(g0.name === '办公室电脑' && g0.peerId === 'peer_3f9a' && g0.effectiveProfile === 'default', 'g0 ids');
  assert(g0.sourceLabel === '办公室电脑' && g0.ok === true && g0.status === 'ok', 'g0 state');
  assert(g0.errorCode === '' && g0.retryable === false && g0.error === '', 'g0 error fields');
  assert(g0.sessions.length === 1, 'g0 sessions');
  const s0 = g0.sessions[0];
  assert(s0.id === 's_77aa' && s0.title === '劳动仲裁答辩' && s0.messageCount === 18, 'session fields');
  assert(s0.preview === '答辩要点：一是主体不适格……', 'session preview');
  assert(s0.time === 1799950000000, 'session time ms from last_activity_at: ' + s0.time.toString());
  assert(s0.pinned === false, 'session pinned');
  const g1 = r.peers[1];
  assert(g1.ok === false && g1.status === 'unreachable' && g1.errorCode === 'peer_unreachable', 'g1 fail state');
  assert(g1.retryable === true && g1.error === 'timed out' && g1.sessions.length === 0, 'g1 fail fields');
  assert(peerKeyOf(g0) === 'peer_3f9a', 'peerKey prefers peerId');
  const onlyName = { name: 'n', url: '', ok: true, error: '', sessions: [], peerId: '', effectiveProfile: '',
    sourceLabel: 'n', status: 'ok', errorCode: '', retryable: false, candidates: [] };
  assert(peerKeyOf(onlyName) === 'n', 'peerKey falls back to name');
  assert(peerGroupErrorText(g0) === '', 'ok group empty label');
  assert(peerGroupErrorText(g1) === '连不上这台电脑', 'group error from errorCode: ' + peerGroupErrorText(g1));

  // 旧字段兼容：无 ok/errorCode/error 且 sessions 为数组 → 推断成功；无 peerId/effectiveProfile → 空串
  const legacy = normalizePeersResponse(200, { peers: [{ name: '旧组', sessions: [{ id: 'a' }] }] });
  assert(legacy.kind === 'ok' && legacy.peers.length === 1, 'legacy list ok');
  const lg = legacy.peers[0];
  assert(lg.ok === true && lg.status === 'ok' && lg.sourceLabel === '旧组', 'legacy group inferred ok');
  assert(lg.peerId === '' && lg.effectiveProfile === '' && lg.retryable === false, 'legacy null ids -> empty');
  assert(lg.sessions[0].title === 'a' && lg.sessions[0].preview === '还没有消息', 'session fallbacks');

  // 有 errorCode 即不算成功；status 映射文案
  const bad = normalizePeersResponse(200, {
    ok: true,
    peers: [
      { name: '坏组', errorCode: 'peer_auth_failed', error: '401', sessions: [{ id: 'a' }] },
      { name: '错组', error: 'timeout' },
      { name: '未配', status: 'unconfigured', ok: false }
    ]
  });
  assert(bad.kind === 'ok' && bad.peers.length === 3, 'error groups still parsed');
  assert(bad.peers[0].ok === false && peerGroupErrorText(bad.peers[0]) === '对端登录已失效，请在对端重新登录', 'group code text');
  assert(bad.peers[1].ok === false && peerGroupErrorText(bad.peers[1]) === 'timeout', 'group raw error text');
  assert(bad.peers[2].ok === false && peerGroupErrorText(bad.peers[2]) === '未配置', 'group status text');
  assert(bad.peers[1].status === 'error' && bad.peers[1].sessions.length === 0, 'group status inferred error');

  // 会话字段归一化：空 id 丢弃、summary/display_name/计数回退、时间秒→毫秒、pinned
  const sess = normalizePeersResponse(200, {
    ok: true,
    peers: [{
      name: 'P', ok: true, status: 'ok', sessions: [
        { id: '', title: 'skip' },
        { id: 's3', summary: '摘要', message_count: 3, started_at: 1700000000 },
        { id: 's4', display_name: '显示名', message_count: 0 },
        { id: 's5', message_count: '7', pinned: true, updated_at: '2026-01-01T00:00:00Z' },
        'not-an-object'
      ]
    }]
  });
  const ss = sess.peers[0].sessions;
  assert(ss.length === 3, 'invalid sessions skipped: ' + ss.length.toString());
  assert(ss[0].title === '摘要' && ss[0].preview === '摘要' && ss[0].time === 1700000000000, 'summary session');
  assert(ss[1].title === '显示名' && ss[1].preview === '还没有消息', 'display_name + empty preview');
  assert(ss[2].title === 's5' && ss[2].preview === '共 7 条消息' && ss[2].pinned === true, 'count preview + pinned');
  assert(ss[2].time === Date.parse('2026-01-01T00:00:00Z'), 'iso updated_at');
  ok('peers ok normalization');
}

// 3. peers 响应归一化：失败分支（不报假空）
{
  // 旧 Hub：404 且无 errorCode → unsupported
  const u1 = normalizePeersResponse(404, { detail: 'Not Found' });
  assert(u1.kind === 'unsupported' && u1.error === '当前电脑的 Hub 版本较旧，不支持查看其他电脑会话', '404 unsupported');
  assert(u1.httpStatus === 404 && u1.peers.length === 0 && u1.status === 'unsupported', '404 fields');
  const u2 = normalizePeersResponse(404, null);
  assert(u2.kind === 'unsupported', '404 null body unsupported');
  // 404 带 errorCode 不算「旧 Hub」→ error
  const u3 = normalizePeersResponse(404, { errorCode: 'peer_not_configured', detail: 'peer not found' });
  assert(u3.kind === 'error' && u3.error === 'peer not found' && u3.errorCode === 'peer_not_configured', '404 coded error');
  assert(u3.httpStatus === 404 && u3.status === 'error' && u3.retryable === false, '404 coded fields');

  // 401/403 → unauthorized
  const a1 = normalizePeersResponse(401, { detail: '登录已失效，请重新登录' });
  assert(a1.kind === 'unauthorized' && a1.error === '登录已失效，请重新登录' && a1.errorCode === '', '401 detail');
  const a2 = normalizePeersResponse(401, {});
  assert(a2.kind === 'unauthorized' && a2.error === '登录已过期，请重新登录', '401 default text');
  const a3 = normalizePeersResponse(403, { error: 'bad_origin', errorCode: 'bad_origin' });
  assert(a3.kind === 'unauthorized' && a3.error === 'bad_origin' && a3.errorCode === 'bad_origin', '403 unauthorized');
  assert(normalizePeersResponse(401, null).kind === 'unauthorized', '401 null body');

  // 409 / peer_ambiguous → ambiguous（带候选）
  const am = normalizePeersResponse(409, {
    detail: 'peer id required: duplicate peer name',
    peers: [{ peerId: 'peer_1', name: '重名' }, { peerId: 'peer_2', name: '重名' }, { name: '无 id' }]
  });
  assert(am.kind === 'ambiguous' && am.errorCode === 'peer_ambiguous', '409 ambiguous');
  assert(am.error === 'peer id required: duplicate peer name', '409 error text');
  assert(am.candidates.length === 2 && am.candidates[0].peerId === 'peer_1' && am.candidates[0].name === '重名', '409 candidates');
  const am2 = normalizePeersResponse(200, { ok: false, errorCode: 'peer_ambiguous', error: '多台同名', peers: [{ peerId: 'p1' }] });
  assert(am2.kind === 'ambiguous' && am2.candidates.length === 1 && am2.candidates[0].name === '', '200 ambiguous by code');
  assert(peerListErrorText(am2).indexOf('（候选：p1）') > 0, 'ambiguous text includes candidates: ' + peerListErrorText(am2));
  const am3 = normalizePeersResponse(200, { ok: false, peers: [{ peerId: 'p9', name: 'X' }] });
  assert(am3.kind === 'ambiguous' && am3.error === '有多台同名电脑，请选择要查看的电脑', 'ok:false+peers ambiguous default text');
  const am4 = normalizePeersResponse(409, null);
  assert(am4.kind === 'ambiguous' && am4.candidates.length === 0 && am4.error === '有多台同名电脑，请选择要查看的电脑', '409 null');

  // 200 + ok:false / errorCode → error，绝不报空成功
  const e1 = normalizePeersResponse(200, { ok: false, error: 'boom', errorCode: 'peer_db_unavailable', retryable: true, status: 'error' });
  assert(e1.kind === 'error' && e1.error === 'boom' && e1.errorCode === 'peer_db_unavailable', 'ok:false error');
  assert(e1.retryable === true && e1.status === 'error' && e1.peers.length === 0, 'ok:false fields');
  const e2 = normalizePeersResponse(200, { ok: false });
  assert(e2.kind === 'error' && e2.error === '读取其他电脑会话失败' && e2.errorCode === '', 'ok:false default text');
  const e3 = normalizePeersResponse(200, { errorCode: 'weird' });
  assert(e3.kind === 'error' && e3.errorCode === 'weird' && e3.error === '读取其他电脑会话失败', '200 errorCode no peers -> error');
  const e4 = normalizePeersResponse(200, { ok: true });
  assert(e4.kind === 'error' && e4.error === '返回格式异常', '200 missing peers -> format error');
  const e5 = normalizePeersResponse(200, null);
  assert(e5.kind === 'error' && e5.error === '返回格式异常' && e5.retryable === false, '200 null -> format error');
  const e6 = normalizePeersResponse(200, [1, 2]);
  assert(e6.kind === 'error' && e6.error === '返回格式异常', '200 array -> format error');

  // 非 2xx 其它
  const h1 = normalizePeersResponse(500, { detail: 'upstream down' });
  assert(h1.kind === 'error' && h1.error === 'upstream down' && h1.httpStatus === 500 && h1.status === 'error', '500 detail');
  const h2 = normalizePeersResponse(502, { errorCode: 'peer_unreachable', status: 'unreachable', retryable: true });
  assert(h2.kind === 'error' && h2.error === '读取其他电脑会话失败（502）', '502 fallback text: ' + h2.error);
  assert(h2.errorCode === 'peer_unreachable' && h2.status === 'unreachable' && h2.retryable === true, '502 fields');
  const h3 = normalizePeersResponse(503, { status: 'unreachable' });
  assert(h3.kind === 'error' && h3.retryable === true, 'legacy unreachable defaults retryable');
  const h4 = normalizePeersResponse(500, { status: 'ok', retryable: true });
  assert(h4.kind === 'error' && h4.status === 'error' && h4.retryable === true, 'status ok forced to error');
  const h5 = normalizePeersResponse(0, null);
  assert(h5.kind === 'error' && h5.error === '读取其他电脑会话失败（0）', 'status 0 non-2xx');
  const net = peerNetworkError('无法连接到电脑，请检查地址、端口与网络');
  assert(net.kind === 'error' && net.retryable === true && net.status === 'unreachable' && net.httpStatus === 0, 'network error fields');
  assert(net.error === '读取其他电脑会话失败：无法连接到电脑，请检查地址、端口与网络', 'network error text');
  assert(peerNetworkError('').error === '读取其他电脑会话失败：网络请求失败', 'network error empty detail');

  // 未配置：ok:true + peers:[] + status unconfigured
  const nc = normalizePeersResponse(200, { ok: true, peers: [], status: 'unconfigured', errorCode: 'peers_not_configured', retryable: false });
  assert(nc.kind === 'ok' && nc.peers.length === 0, 'unconfigured is ok-empty');
  assert(nc.topStatus === 'unconfigured' && nc.topErrorCode === 'peers_not_configured', 'unconfigured top fields');
  ok('peers failure semantics');
}

// 4. messages 响应归一化
{
  const body = {
    peerId: 'peer_3f9a', name: '办公室电脑', sourceLabel: '办公室电脑', url: 'http://192.168.1.20:9119',
    effectiveProfile: 'default', ok: true, status: 'ok', errorCode: '', retryable: false, error: '',
    session: { id: 's_77aa', title: '劳动仲裁答辩', message_count: 18 },
    messages: [
      { role: 'user', content: '你好', timestamp: 1799950000 },
      { role: 'assistant', content: [{ type: 'text', text: '第一段' }, { type: 'image', text: 'skip' }, { type: 'text', text: '第二段' }] },
      { role: 'assistant', content: '', text: '兜底正文' },
      { role: 'tool', content: { text: '工具输出' } },
      { content: '无角色消息' },
      'bad-item'
    ]
  };
  const r = normalizePeerMessagesResponse(200, body);
  assert(r.kind === 'ok' && r.httpStatus === 200 && r.status === 'ok', 'messages ok');
  assert(r.peerId === 'peer_3f9a' && r.effectiveProfile === 'default' && r.sourceLabel === '办公室电脑', 'messages meta ids');
  assert(r.session.id === 's_77aa' && r.session.title === '劳动仲裁答辩' && r.session.messageCount === 18, 'session meta');
  assert(r.messages.length === 5, 'invalid items skipped: ' + r.messages.length.toString());
  const m0 = r.messages[0];
  assert(m0.id === 'msg_0' && m0.role === 'user' && m0.roleLabel === '你' && m0.isUser === true, 'user msg');
  assert(m0.content === '你好' && m0.time === 1799950000000, 'user content/time');
  const m1 = r.messages[1];
  assert(m1.id === 'msg_1' && m1.roleLabel === 'Hermes' && m1.isUser === false, 'assistant msg');
  assert(m1.content === '第一段\n第二段', 'parts joined, non-text skipped: ' + JSON.stringify(m1.content));
  assert(r.messages[2].content === '兜底正文' && r.messages[2].time === 0, 'text fallback');
  assert(r.messages[3].roleLabel === '工具' && r.messages[3].content === '工具输出', 'tool object content');
  assert(r.messages[4].role === '' && r.messages[4].roleLabel === '消息' && r.messages[4].isUser === false, 'no-role msg');

  // 可选字段缺省 / null
  const minimal = normalizePeerMessagesResponse(200, {
    ok: true, session: null, peerId: null, effectiveProfile: null, sourceLabel: '', messages: []
  });
  assert(minimal.kind === 'ok' && minimal.messages.length === 0, 'empty messages ok');
  assert(minimal.peerId === '' && minimal.effectiveProfile === '' && minimal.sourceLabel === '', 'null ids -> empty');
  assert(minimal.session.title === '' && minimal.session.messageCount === 0 && minimal.status === 'ok', 'null session meta');
  assert(normalizePeerMessagesResponse(200, { ok: true, messages: [{ role: 'system', content: 'x', created_at: 1700000000000 }] })
    .messages[0].roleLabel === '系统', 'system label');

  // 角色标签
  assert(peerRoleLabel('USER') === '你' && peerRoleLabel('assistant') === 'Hermes', 'role labels 1');
  assert(peerRoleLabel('system') === '系统' && peerRoleLabel('TOOL') === '工具', 'role labels 2');
  assert(peerRoleLabel('') === '消息' && peerRoleLabel('weird') === 'weird', 'role label fallback');

  // 失败分支
  const f1 = normalizePeerMessagesResponse(200, { ok: true });
  assert(f1.kind === 'error' && f1.error === '返回格式异常', 'messages missing -> format error');
  const f2 = normalizePeerMessagesResponse(200, { ok: true, messages: {} });
  assert(f2.kind === 'error' && f2.error === '返回格式异常' && f2.status === 'ok', 'messages non-array -> format error');
  const f3 = normalizePeerMessagesResponse(200, { ok: false, errorCode: 'peer_session_not_found', detail: 'peer not found' });
  assert(f3.kind === 'error' && f3.error === 'peer not found' && f3.errorCode === 'peer_session_not_found', 'ok:false messages');
  const f4 = normalizePeerMessagesResponse(200, { detail: 'no ok field' });
  assert(f4.kind === 'error' && f4.error === 'no ok field', 'ok missing -> error');
  const f5 = normalizePeerMessagesResponse(200, null);
  assert(f5.kind === 'error' && f5.error === '读取正文失败', '200 null -> 读取正文失败');
  const f6 = normalizePeerMessagesResponse(200, { ok: false });
  assert(f6.kind === 'error' && f6.error === '读取正文失败', 'ok:false default text');

  const u1 = normalizePeerMessagesResponse(404, { detail: 'Not Found' });
  assert(u1.kind === 'unsupported' && u1.error === '当前电脑的 Hub 版本较旧，不支持读取其他电脑正文，请升级 Hub', 'messages 404 unsupported');
  const u2 = normalizePeerMessagesResponse(404, { errorCode: 'peer_not_configured', detail: 'peer not found' });
  assert(u2.kind === 'error' && u2.error === 'peer not found', 'messages 404 coded -> error');
  const a1 = normalizePeerMessagesResponse(401, {});
  assert(a1.kind === 'unauthorized' && a1.error === '登录已过期，请重新登录', 'messages 401');
  assert(normalizePeerMessagesResponse(403, { detail: 'bad_origin' }).kind === 'unauthorized', 'messages 403');
  const am = normalizePeerMessagesResponse(409, { detail: 'duplicate', peers: [{ peerId: 'p1', name: '重名' }] });
  assert(am.kind === 'ambiguous' && am.candidates.length === 1 && am.errorCode === 'peer_ambiguous', 'messages 409 ambiguous');
  const h1 = normalizePeerMessagesResponse(502, { errorCode: 'peer_unreachable' });
  assert(h1.kind === 'error' && h1.error === '读取正文失败（502）' && h1.errorCode === 'peer_unreachable', 'messages 502');
  const h2 = normalizePeerMessagesResponse(400, { detail: 'bad sid' });
  assert(h2.kind === 'error' && h2.error === 'bad sid' && h2.httpStatus === 400, 'messages 400');
  const net = peerMessagesNetworkError('连接超时');
  assert(net.kind === 'error' && net.error === '读取正文失败：连接超时' && net.retryable === true, 'messages network error');

  // 错误文案
  assert(peerMessagesErrorText(r) === '', 'ok error text empty');
  assert(peerMessagesErrorText(f3) === 'peer not found', 'error text passthrough');
  assert(peerMessagesErrorText(u1).indexOf('不支持读取其他电脑正文') > 0, 'unsupported text');
  assert(peerMessagesErrorText(am).indexOf('（候选：重名（p1））') > 0, 'ambiguous text: ' + peerMessagesErrorText(am));
  ok('messages normalization + error text');
}

// 5. 错误码/状态映射与列表文案
{
  assert(peerErrorCodeText('peer_unreachable') === '连不上这台电脑', 'code unreachable');
  assert(peerErrorCodeText('peer_timeout') === '连接超时', 'code timeout');
  assert(peerErrorCodeText('peer_rate_limited') === '对端限流，请稍后重试', 'code rate limited');
  assert(peerErrorCodeText('peer_auth_failed') === '对端登录已失效，请在对端重新登录', 'code auth');
  assert(peerErrorCodeText('peer_unsupported') === '对端 Hub 版本较旧，不支持查看会话', 'code unsupported');
  assert(peerErrorCodeText('peer_not_configured') === '未配置对端', 'code not configured');
  assert(peerErrorCodeText('peer_token_unconfigured') === '未配置对端令牌', 'code token');
  assert(peerErrorCodeText('peer_config_invalid') === '对端配置无效', 'code config');
  assert(peerErrorCodeText('peer_db_unavailable') === '对端会话库暂时不可用', 'code db');
  assert(peerErrorCodeText('peer_session_not_found') === '对端找不到该会话', 'code session');
  assert(peerErrorCodeText('peer_error') === '对端读取失败', 'code error');
  assert(peerErrorCodeText('peer_ambiguous') === '有多台同名电脑，请选择要查看的电脑', 'code ambiguous');
  assert(peerErrorCodeText('peers_not_configured') === '未配置其他电脑', 'code peers not configured');
  assert(peerErrorCodeText('peer_unknown_x') === '' && peerErrorCodeText('') === '', 'code unknown empty');
  assert(peerErrorStatusText('unconfigured') === '未配置' && peerErrorStatusText('UNREACHABLE') === '连不上这台电脑', 'status map 1');
  assert(peerErrorStatusText('auth_failed') === '对端登录已失效' && peerErrorStatusText('unsupported') === '对端 Hub 版本较旧，不支持', 'status map 2');
  assert(peerErrorStatusText('error') === '读取失败' && peerErrorStatusText('ok') === '' && peerErrorStatusText('x') === '', 'status map 3');
  const mk = (okv: boolean, errCode: string, err: string, status: string): PeerGroup => ({
    name: 'n', url: '', ok: okv, error: err, sessions: [], peerId: '', effectiveProfile: '', sourceLabel: 'n',
    status: status, errorCode: errCode, retryable: false, candidates: []
  });
  assert(peerGroupErrorText(mk(false, 'peer_unknown', 'raw boom', 'error')) === 'raw boom', 'group raw error before status');
  assert(peerGroupErrorText(mk(false, '', '', 'auth_failed')) === '对端登录已失效', 'group status fallback');
  assert(peerGroupErrorText(mk(false, '', '', 'error')) === '读取失败', 'group default 读取失败');
  assert(peerGroupErrorText(mk(false, '', '', '')) === '读取失败', 'group empty default');

  // 列表顶层文案
  assert(peerListErrorText(normalizePeersResponse(200, LIST_OK)) === '', 'ok list text empty');
  assert(peerListErrorText(normalizePeersResponse(404, {})) === '当前电脑的 Hub 版本较旧，不支持查看其他电脑会话', 'unsupported list text');
  assert(peerListErrorText(normalizePeersResponse(401, {})) === '登录已过期，请重新登录', 'unauthorized list text');
  const amb = normalizePeersResponse(409, { detail: 'duplicate', peers: [{ peerId: 'p1', name: '重名' }, { peerId: 'p2' }] });
  assert(peerListErrorText(amb) === 'duplicate（候选：重名（p1）、p2）', 'ambiguous list text: ' + peerListErrorText(amb));
  assert(peerCandidateText([]) === '' && peerCandidateText([{ peerId: 'p1', name: '' }]) === 'p1', 'candidate text');
  ok('error maps + list text');
}

// 6. 分组展示与分态
{
  const okRes = normalizePeersResponse(200, LIST_OK);
  const gs = buildPeerGroups(okRes, '', []);
  assert(gs.length === 2, 'groups both (ok + failed): ' + gs.length.toString());
  assert(gs[0].name === '办公室电脑' && gs[0].peerKey === 'peer_3f9a' && gs[0].ok === true && gs[0].stateLabel === '', 'group row ok');
  assert(gs[0].sessions.length === 1 && gs[0].sessions[0].title === '劳动仲裁答辩' && gs[0].sessions[0].messageCount === 18, 'group row sessions');
  assert(gs[1].ok === false && gs[1].stateLabel === '连不上这台电脑' && gs[1].sessions.length === 0, 'failed group kept with label');
  assert(gs[0].key === 'peer_3f9a|http://192.168.1.20:9119', 'group key');
  assert(peerSectionState(okRes, '', []) === 'ok', 'state ok');
  assert(peerSectionNote('ok', okRes) === '', 'ok note empty');

  // 本地重复过滤：本地已有 s_77aa → 正常分组被丢弃；失败分组保留
  const dedup = buildPeerGroups(okRes, '', ['s_77aa']);
  assert(dedup.length === 1 && dedup[0].ok === false, 'local duplicate filtered, failed group remains');
  // 失败分组在非搜索时也保留（错误可见），无任何可见且全失败仍给出分组
  assert(buildPeerGroups(okRes, '', []).length === 2, 'failed group visible without query');

  // limit：无搜索 4、有搜索 20（先过滤本地再截断）
  const many: Object[] = [];
  for (let i = 0; i < 25; i++) {
    many.push({ id: 's' + i.toString(), title: 'T' + i.toString() });
  }
  const manyRes = normalizePeersResponse(200, { ok: true, peers: [{ peerId: 'p', name: 'P', ok: true, sessions: many }] });
  const idle = buildPeerGroups(manyRes, '', []);
  assert(idle.length === 1 && idle[0].sessions.length === 4, 'idle limit 4: ' + idle[0].sessions.length.toString());
  const searched = buildPeerGroups(manyRes, 'T', []);
  assert(searched.length === 1 && searched[0].sessions.length === 20, 'search limit 20: ' + searched[0].sessions.length.toString());
  const withLocal = buildPeerGroups(manyRes, '', ['s0', 's1']);
  assert(withLocal[0].sessions.length === 4 && withLocal[0].sessions[0].id === 's2', 'filter before slice');
  const withLocalSearch = buildPeerGroups(manyRes, 'T', ['s0', 's1']);
  assert(withLocalSearch[0].sessions.length === 20 && withLocalSearch[0].sessions[19].id === 's21', 'filter then slice 20');

  // 状态分支
  const emptyConf = normalizePeersResponse(200, { ok: true, peers: [], status: 'unconfigured', errorCode: 'peers_not_configured' });
  assert(peerSectionState(emptyConf, '', []) === 'unconfigured', 'state unconfigured (no peers)');
  assert(peerSectionNote('unconfigured', emptyConf) === '未配置其他电脑：在电脑的 Hub 里添加对端后，这里会显示它们的只读会话。', 'unconfigured note');
  const zero = normalizePeersResponse(200, { ok: true, peers: [{ name: 'P', ok: true, sessions: [] }] });
  assert(peerSectionState(zero, '', []) === 'empty', 'state empty (peer ok, no sessions)');
  assert(peerSectionNote('empty', zero) === '', 'empty note');
  assert(peerSectionState(zero, 'zz', []) === 'nomatch', 'state nomatch on search');
  assert(peerSectionNote('nomatch', zero) === '其他电脑上没有匹配的会话。', 'nomatch note');

  const unsup = normalizePeersResponse(404, {});
  assert(peerSectionState(unsup, '', []) === 'unsupported', 'state unsupported');
  assert(peerSectionNote('unsupported', unsup) === '当前电脑的 Hub 版本较旧，不支持查看其他电脑会话', 'unsupported note');
  assert(peerSectionState(normalizePeersResponse(401, {}), '', []) === 'unauthorized', 'state unauthorized');
  const un = normalizePeersResponse(401, {});
  assert(peerSectionNote('unauthorized', un) === '登录已过期，请重新登录', 'unauthorized note');
  const amb = normalizePeersResponse(409, { detail: '重名了', peers: [{ peerId: 'p1', name: '重名' }] });
  assert(peerSectionState(amb, '', []) === 'ambiguous', 'state ambiguous');
  assert(peerSectionNote('ambiguous', amb) === '重名了（候选：重名（p1））', 'ambiguous note: ' + peerSectionNote('ambiguous', amb));
  const errRes = normalizePeersResponse(502, { detail: 'upstream down' });
  assert(peerSectionState(errRes, '', []) === 'error', 'state error');
  assert(peerSectionNote('error', errRes) === 'upstream down', 'error note');
  assert(peerSectionState(peerNetworkError('连接超时'), '', []) === 'error', 'network error state');
  const unsupRes: PeerResult = normalizePeersResponse(404, {});
  assert(buildPeerGroups(unsupRes, '', []).length === 0, 'non-ok has no groups');
  assert(buildPeerGroups(amb, '', []).length === 0, 'ambiguous has no groups');
  // 分组行：name 回落 url，peerKey 回落 name
  const fallbackRes = normalizePeersResponse(200, { ok: true, peers: [{ name: '', url: 'http://h:1', ok: true, sessions: [{ id: 'x', title: 'X' }] }] });
  const fg = buildPeerGroups(fallbackRes, '', []);
  assert(fg.length === 1 && fg[0].name === 'http://h:1' && fg[0].peerKey === '', 'group name falls back to url');
  const named = normalizePeersResponse(200, { ok: true, peers: [{ name: '家用', ok: true, sessions: [{ id: 'y' }] }] });
  assert(buildPeerGroups(named, '', [])[0].peerKey === '家用', 'peerKey falls back to name');
  ok('groups + section states');
}
`;

const code = src + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m16-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
