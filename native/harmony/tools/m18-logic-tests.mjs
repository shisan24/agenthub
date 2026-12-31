// M18 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：搜索路径/limit/防抖常量、results 与顶层数组解析、字段容错（session_id/id、snippet/text/preview/content）、
//       去重（保留首次）、错误分支（401/403/404/5xx/非 JSON/缺 results/ok:false）、标题兜底、
//       搜索区状态（空隐藏/加载中/错误/命中/空不显示）、错误文案。
// 用法：node tools/m18-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'state/M18Logic.ets')
];
const outDir = path.join(root, 'entry/build/m18-logic-test');
const outFile = path.join(outDir, 'm18-logic-test.ts');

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

// 1. 路径 / limit / 常量 / 序号守卫
{
  assert(SEARCH_DEBOUNCE_MS === 340, 'debounce 340ms');
  assert(SEARCH_LIMIT_DEFAULT === 20, 'default limit 20');
  assert(searchLimit(undefined) === 20, 'limit undefined -> 20');
  assert(searchLimit(0) === 20 && searchLimit(-3) === 20, 'limit non-positive -> 20');
  assert(searchLimit(NaN) === 20, 'limit NaN -> 20');
  assert(searchLimit(7) === 7, 'limit 7 kept');
  assert(searchLimit(20.9) === 20, 'limit floored');
  assert(searchLimit(500) === 50, 'limit capped 50');

  assert(searchSessionsPath(' 合同 纠纷 ') === '/api/sessions/search?q=' + encodeURIComponent('合同 纠纷') + '&limit=20',
    'path trims + encodes q + default limit: ' + searchSessionsPath(' 合同 纠纷 '));
  assert(searchSessionsPath('a&b=c') === '/api/sessions/search?q=' + encodeURIComponent('a&b=c') + '&limit=20',
    'path encodes special chars');
  assert(searchSessionsPath('x', 5) === '/api/sessions/search?q=x&limit=5', 'path custom limit');
  assert(searchSessionsPath('x', 999) === '/api/sessions/search?q=x&limit=50', 'path limit capped');
  assert(searchSessionsPath('x', -1) === '/api/sessions/search?q=x&limit=20', 'path limit fallback');

  assert(shouldSearchRemote('  ') === false && shouldSearchRemote('') === false, 'empty query no search');
  assert(shouldSearchRemote(' 合同 ') === true, 'non-empty query searches');
  assert(isStaleSearchResponse(1, 2) === true, 'older seq stale');
  assert(isStaleSearchResponse(2, 2) === false, 'same seq current');
  assert(SEARCH_STATE_HIDDEN === '' && SEARCH_STATE_LOADING === 'loading' && SEARCH_STATE_ERROR === 'error' &&
    SEARCH_STATE_OK === 'ok', 'state constants');
  ok('path + limit + constants + seq guard');
}

// 2. results 对象 / 顶层数组 / 字段容错
{
  const body = JSON.stringify({
    results: [
      { session_id: 's1', title: '合同审查', snippet: '被告应于  十日内\n支付违约金', score: 0.9 },
      { id: 's2', text: '只有 text 字段' },
      { session_id: 's3', preview: '只有 preview' },
      { id: 's4', content: '只有 content' },
      { session_id: 's5' },
      { session_id: 12345, title: '数字 ID' }
    ]
  });
  const p = parseSearchResponse(200, body);
  assert(p.kind === SEARCH_KIND_OK && p.error === '' && p.httpStatus === 200, 'results ok');
  assert(p.hits.length === 6, 'all six hits: ' + p.hits.length.toString());
  assert(p.hits[0].sessionId === 's1' && p.hits[0].title === '合同审查', 'hit0 fields');
  assert(p.hits[0].snippet === '被告应于 十日内 支付违约金', 'snippet whitespace collapsed: [' + p.hits[0].snippet + ']');
  assert(p.hits[0].tag === SEARCH_TAG_SOURCE && p.hits[0].tag === '来自消息', 'tag is 来自消息');
  assert(p.hits[1].sessionId === 's2' && p.hits[1].title === '' && p.hits[1].snippet === '只有 text 字段', 'id + text fallback');
  assert(p.hits[2].snippet === '只有 preview', 'preview fallback');
  assert(p.hits[3].sessionId === 's4' && p.hits[3].snippet === '只有 content', 'id + content fallback');
  assert(p.hits[4].sessionId === 's5' && p.hits[4].title === '' && p.hits[4].snippet === '', 'missing title/snippet empty');
  assert(p.hits[5].sessionId === '12345' && p.hits[5].title === '数字 ID', 'numeric id tolerated');

  // 顶层数组
  const arr = parseSearchResponse(200, JSON.stringify([
    { session_id: 'a1', title: 'T', snippet: 'S' }
  ]));
  assert(arr.kind === SEARCH_KIND_OK && arr.hits.length === 1 && arr.hits[0].sessionId === 'a1', 'bare array ok');

  // 空 results 是 ok 但 0 条（视图空不显示）
  const empty = parseSearchResponse(200, JSON.stringify({ results: [] }));
  assert(empty.kind === SEARCH_KIND_OK && empty.hits.length === 0, 'empty results ok');

  // 非法项跳过
  const junk = parseSearchResponse(200, JSON.stringify({
    results: [null, 'str', 42, [], {}, { title: 'no id', snippet: 'x' }, { session_id: '  ', id: '' },
      { session_id: ' ok1 ', title: '  T  ' }]
  }));
  assert(junk.kind === SEARCH_KIND_OK && junk.hits.length === 1, 'junk skipped: ' + junk.hits.length.toString());
  assert(junk.hits[0].sessionId === 'ok1' && junk.hits[0].title === 'T', 'trimmed fields');

  // snippet 超长截断
  const longSnippet = 'x'.repeat(500);
  const longP = parseSearchResponse(200, JSON.stringify({ results: [{ session_id: 'l1', snippet: longSnippet }] }));
  assert(longP.hits[0].snippet.length === SEARCH_SNIPPET_MAX + 1 && longP.hits[0].snippet.endsWith('…'),
    'long snippet truncated with ellipsis: ' + longP.hits[0].snippet.length.toString());
  assert(collapseSnippet('  a\t\n b  ', 400) === 'a b', 'collapseSnippet helper');
  ok('results object / bare array / field fallbacks / junk skip');
}

// 3. 去重（保留首次出现）
{
  const p = parseSearchResponse(200, JSON.stringify({
    results: [
      { session_id: 'dup', title: '第一次', snippet: 'first' },
      { session_id: 'dup', title: '第二次', snippet: 'second' },
      { id: 'dup', title: '第三次', snippet: 'third' },
      { session_id: 'other', title: '其它', snippet: 'o' },
      { id: 'dup2', session_id: 'dup', title: '混用', snippet: 'mixed' },
      { id: 'x', session_id: '', title: '空 session_id 回落 id' }
    ]
  }));
  assert(p.kind === SEARCH_KIND_OK && p.hits.length === 3, 'dedupe to 3 hits: ' + p.hits.length.toString());
  assert(p.hits[0].title === '第一次' && p.hits[0].snippet === 'first', 'first occurrence kept');
  assert(p.hits[1].sessionId === 'other', 'other kept');
  assert(p.hits[2].sessionId === 'x', 'empty session_id falls back to id');

  const bare = parseSearchResponse(200, JSON.stringify([
    { id: 'b1', title: '1' }, { id: 'b1', title: '2' }
  ]));
  assert(bare.hits.length === 1 && bare.hits[0].title === '1', 'bare array deduped');
  ok('dedupe keeps first occurrence');
}

// 4. 错误分支
{
  const u1 = parseSearchResponse(401, '{"error":"unauthorized"}');
  assert(u1.kind === SEARCH_KIND_UNAUTHORIZED && u1.error === SEARCH_ERR_UNAUTHORIZED && u1.hits.length === 0, '401 unauthorized');
  const u2 = parseSearchResponse(403, '');
  assert(u2.kind === SEARCH_KIND_UNAUTHORIZED && u2.error === SEARCH_ERR_UNAUTHORIZED, '403 unauthorized');

  const nf = parseSearchResponse(404, '{"error":"not found"}');
  assert(nf.kind === SEARCH_KIND_ERROR && nf.error === SEARCH_ERR_UNSUPPORTED && nf.hits.length === 0, '404 old hub unsupported');

  const s500 = parseSearchResponse(500, '{"detail":"db locked"}');
  assert(s500.kind === SEARCH_KIND_ERROR && s500.error === '全文搜索失败（HTTP 500）：db locked', '500 with detail: ' + s500.error);
  const s400 = parseSearchResponse(400, '{"error":"q required"}');
  assert(s400.error === '全文搜索失败（HTTP 400）：q required', '400 with error: ' + s400.error);
  const s502 = parseSearchResponse(502, '<html>bad gateway</html>');
  assert(s502.kind === SEARCH_KIND_ERROR && s502.error === '全文搜索失败（HTTP 502）', '502 non-json: ' + s502.error);
  const s503 = parseSearchResponse(503, '{"message":"busy"}');
  assert(s503.error === '全文搜索失败（HTTP 503）：busy', '503 with message: ' + s503.error);

  const nonJson = parseSearchResponse(200, '<html>oops</html>');
  assert(nonJson.kind === SEARCH_KIND_ERROR && nonJson.error === SEARCH_ERR_FORMAT, '200 non-json format error');
  const emptyBody = parseSearchResponse(200, '   ');
  assert(emptyBody.kind === SEARCH_KIND_ERROR && emptyBody.error === SEARCH_ERR_FORMAT, '200 empty body format error');
  const noResults = parseSearchResponse(200, '{"ok":true}');
  assert(noResults.kind === SEARCH_KIND_ERROR && noResults.error === SEARCH_ERR_FORMAT, '200 without results format error');
  const resultsWrong = parseSearchResponse(200, '{"results":"nope"}');
  assert(resultsWrong.kind === SEARCH_KIND_ERROR && resultsWrong.error === SEARCH_ERR_FORMAT, '200 results non-array format error');
  const scalar = parseSearchResponse(200, '42');
  assert(scalar.kind === SEARCH_KIND_ERROR && scalar.error === SEARCH_ERR_FORMAT, '200 scalar format error');
  const okFalse = parseSearchResponse(200, '{"ok":false,"detail":"search disabled"}');
  assert(okFalse.kind === SEARCH_KIND_ERROR && okFalse.error === '全文搜索失败：search disabled', '200 ok:false detail: ' + okFalse.error);
  const okFalseBare = parseSearchResponse(200, '{"ok":false}');
  assert(okFalseBare.kind === SEARCH_KIND_ERROR && okFalseBare.error === SEARCH_ERR_FALLBACK, '200 ok:false fallback: ' + okFalseBare.error);
  ok('error branches');
}

// 5. 标题兜底 / key / 文案
{
  const hit: SearchHit = { sessionId: 'abcdefghijklmnopqrstuvwxyz', title: '', snippet: 's', tag: '来自消息' };
  assert(searchHitTitle(hit, '') === 'abcdefghijklmnopqr', 'fallback id slice 18: ' + searchHitTitle(hit, ''));
  assert(searchHitTitle(hit, '  本地标题 ') === '本地标题', 'known title fallback');
  const withTitle: SearchHit = { sessionId: 'x', title: '命中标题', snippet: 's', tag: '来自消息' };
  assert(searchHitTitle(withTitle, '本地标题') === '命中标题', 'hit title wins');
  const shortHit: SearchHit = { sessionId: 'short', title: '', snippet: '', tag: '来自消息' };
  assert(searchHitTitle(shortHit, '') === 'short', 'short id kept');
  assert(searchHitKey({ sessionId: 's1', title: 'T', snippet: 'S', tag: '来自消息' }) === 's1|T|S', 'hit key');

  assert(searchFailureText(SEARCH_KIND_UNAUTHORIZED, 'x') === SEARCH_ERR_UNAUTHORIZED, 'unauthorized text');
  assert(searchFailureText(SEARCH_KIND_ERROR, '全文搜索失败（HTTP 500）') === '全文搜索失败（HTTP 500）', 'detail text');
  assert(searchFailureText(SEARCH_KIND_ERROR, '  ') === SEARCH_ERR_FALLBACK, 'fallback text');
  assert(searchNetworkError() === SEARCH_ERR_FALLBACK, 'network error text');
  assert(SEARCH_SECTION_TITLE === '消息内容匹配' && SEARCH_NOTE_LOADING === '正在搜消息内容…', 'section texts');
  ok('title fallback + key + texts');
}

// 6. 搜索区状态（空不显示）
{
  assert(searchSectionState('', false, '', 0) === '', 'empty query hidden');
  assert(searchSectionState('   ', true, '', 0) === '', 'blank query hidden even busy');
  assert(searchSectionState('q', true, '', 0) === 'loading', 'busy no hits loading');
  assert(searchSectionState('q', false, '全文搜索失败', 0) === 'error', 'error no hits error');
  assert(searchSectionState('q', false, '', 2) === 'ok', 'hits ok');
  assert(searchSectionState('q', true, '', 2) === 'ok', 'busy with hits keeps ok');
  assert(searchSectionState('q', false, 'err', 1) === 'ok', 'error with hits shows hits');
  assert(searchSectionState('q', false, '', 0) === '', 'no hits no error hidden');
  assert(searchSectionState('q', true, 'err', 0) === 'loading', 'busy wins over stale error');
  ok('section state');
}
`;

const code = src + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m18-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
