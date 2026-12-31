// M17 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：分块阈值/路径/limit、read-chunk 响应解析（ok/401/404 legacy/非 JSON/错误）、
//       分块循环（128KB/块、1MB 上限、eof、偏移不推进、错误/401/legacy 中止）、
//       跨块 UTF-8 字节拼接解码、保存文件名清洗、复制载荷与提示文案。
// 用法：node tools/m17-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'state/M17Logic.ets')
];
const outDir = path.join(root, 'entry/build/m17-logic-test');
const outFile = path.join(outDir, 'm17-logic-test.ts');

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
const KB = 1024;
function b64(bytes: Uint8Array): string {
  return Buffer.from(bytes).toString('base64');
}
function chunkBody(offset: number, data: Uint8Array, eof: boolean, totalSize: number, nextOffset: number): string {
  return JSON.stringify({
    ok: true,
    offset: offset,
    data_b64: b64(data),
    next_offset: eof ? offset : nextOffset,
    eof: eof,
    total_size: totalSize,
    content_type: 'text/plain; charset=utf-8'
  });
}

// 1. 阈值 / 路径 / limit / 回退上限
{
  assert(shouldUseChunkedText(500 * KB) === false, '500KB exactly stays single read');
  assert(shouldUseChunkedText(500 * KB + 1) === true, '500KB+1 uses chunks');
  assert(shouldUseChunkedText(0) === false && shouldUseChunkedText(-5) === false, 'tiny/negative false');
  assert(shouldUseChunkedText(NaN) === false, 'NaN false');

  assert(buildReadChunkPath('D:/a/判决 书.txt', 0, 131072, 'default') ===
    '/hub/files/read-chunk?path=' + encodeURIComponent('D:/a/判决 书.txt') + '&offset=0&limit=131072&profile=default',
    'chunk path with profile: ' + buildReadChunkPath('D:/a/判决 书.txt', 0, 131072, 'default'));
  assert(buildReadChunkPath(' /a/b.txt ', 131072, 131072, '') ===
    '/hub/files/read-chunk?path=' + encodeURIComponent('/a/b.txt') + '&offset=131072&limit=131072',
    'chunk path without profile');
  assert(buildReadChunkPath('a', -3, 0, '  ') === '/hub/files/read-chunk?path=a&offset=0&limit=1',
    'offset/limit clamped: ' + buildReadChunkPath('a', -3, 0, '  '));
  assert(TEXT_CHUNK_SIZE === 131072 && TEXT_CHUNK_TOTAL_MAX === 1024 * KB, 'constants');
  assert(chunkRequestLimit(0) === 131072, 'limit first chunk');
  assert(chunkRequestLimit(7 * 131072) === 131072, 'limit 8th chunk full');
  assert(chunkRequestLimit(1024 * KB) === 0, 'limit zero at cap');
  assert(chunkRequestLimit(1024 * KB + 10) === 0, 'limit zero past cap');
  assert(chunkRequestLimit(1000000) === 48576, 'limit last partial: ' + chunkRequestLimit(1000000).toString());
  assert(legacyFallbackError(2 * KB * KB) === '', 'legacy fallback allowed at 2MB');
  assert(legacyFallbackError(2 * KB * KB + 1).length > 0, 'legacy fallback blocked >2MB');
  ok('thresholds + path + limits');
}

// 2. read-chunk 响应解析
{
  const okBody = JSON.stringify({
    ok: true, offset: 0, data_b64: 'aGVsbG8=', next_offset: 131072, eof: false,
    total_size: 52428800, content_type: 'application/pdf'
  });
  const p = parseReadChunkResponse(200, okBody);
  assert(p.kind === CHUNK_KIND_OK && p.dataB64 === 'aGVsbG8=' && p.offset === 0, 'parse ok fields');
  assert(p.nextOffset === 131072 && p.eof === false && p.totalSize === 52428800, 'parse ok offsets');
  assert(p.contentType === 'application/pdf' && p.error === '', 'parse ok type');

  const eofBody = JSON.stringify({ ok: true, offset: 0, data_b64: '', next_offset: 0, eof: true, total_size: 0 });
  const pe = parseReadChunkResponse(200, eofBody);
  assert(pe.kind === CHUNK_KIND_OK && pe.eof === true && pe.dataB64 === '' && pe.totalSize === 0, 'empty eof chunk ok');

  const unauth = parseReadChunkResponse(401, JSON.stringify({ error: 'device_unpaired', detail: '这台设备还没配对' }));
  assert(unauth.kind === CHUNK_KIND_UNAUTHORIZED && unauth.error === '登录已过期，请重新登录', '401 unauthorized');

  const legacy404 = parseReadChunkResponse(404, '{"detail":"Not Found"}');
  assert(legacy404.kind === CHUNK_KIND_LEGACY && legacy404.error === '', '404 legacy');

  const err502 = parseReadChunkResponse(502, JSON.stringify({ error: 'upstream_unreachable', detail: '网关未运行' }));
  assert(err502.kind === CHUNK_KIND_ERROR && err502.error.indexOf('502') >= 0 && err502.error.indexOf('网关未运行') >= 0,
    '502 error detail: ' + err502.error);

  const err400 = parseReadChunkResponse(400, JSON.stringify({ error: 'bad_limit' }));
  assert(err400.kind === CHUNK_KIND_ERROR && err400.error.indexOf('bad_limit') >= 0, '400 error code');

  assert(parseReadChunkResponse(200, '<html>login</html>').kind === CHUNK_KIND_LEGACY, 'non-JSON 200 -> legacy');
  assert(parseReadChunkResponse(200, '').kind === CHUNK_KIND_LEGACY, 'empty 200 -> legacy');
  assert(parseReadChunkResponse(200, '[1,2]').kind === CHUNK_KIND_LEGACY, 'array 200 -> legacy');
  assert(parseReadChunkResponse(200, '{"ok":true}').kind === CHUNK_KIND_LEGACY, 'missing data_b64 -> legacy');
  assert(parseReadChunkResponse(200, '{"data_url":"data:text/plain;base64,aGk="}').kind === CHUNK_KIND_LEGACY,
    'whole-file shape -> legacy');
  const explicitErr = parseReadChunkResponse(200, JSON.stringify({ ok: false, error: 'file_changed' }));
  assert(explicitErr.kind === CHUNK_KIND_ERROR && explicitErr.error === 'file_changed', '200 ok:false error');
  ok('parse read-chunk response');
}

// 3. 分块循环：128KB/块、1MB 上限、eof、截断、错误分支
{
  // 3MB 文件：应恰好 8 块（8*128KB=1MB）后截断停止
  let st = initialChunkState();
  let requests = 0;
  let offsetTrace: number[] = [];
  while (!st.done) {
    const limit = chunkRequestLimit(st.bytes);
    if (limit <= 0) {
      break;
    }
    offsetTrace.push(st.offset);
    const body = chunkBody(st.offset, new Uint8Array(limit), false, 3 * KB * KB, st.offset + limit);
    st = applyChunkResponse(st, 200, body, limit);
    requests++;
    if (requests > 50) {
      throw new Error('loop runaway');
    }
  }
  assert(requests === 8, '3MB stops after 8 chunks: ' + requests.toString());
  assert(st.bytes === 1024 * KB && st.truncated === true && st.done === true && st.error === '', '3MB truncated at 1MB');
  assert(st.totalSize === 3 * KB * KB, 'totalSize captured');
  assert(offsetTrace[0] === 0 && offsetTrace[1] === 131072 && offsetTrace[7] === 7 * 131072,
    'offset trace: ' + offsetTrace.join(','));
  assert(st.legacy === false && st.unauthorized === false, 'no fallback flags');

  // 600KB 文件：5 块内 eof，不截断
  st = initialChunkState();
  const total600 = 600 * KB;
  requests = 0;
  while (!st.done) {
    const limit = chunkRequestLimit(st.bytes);
    const off = st.offset;
    const n = Math.min(limit, total600 - off);
    const eof = off + n >= total600;
    const body = chunkBody(off, new Uint8Array(n), eof, total600, off + n);
    st = applyChunkResponse(st, 200, body, n);
    requests++;
    if (requests > 50) {
      throw new Error('loop runaway');
    }
  }
  assert(requests === 5, '600KB in 5 chunks: ' + requests.toString());
  assert(st.bytes === total600 && st.truncated === false && st.done === true && st.error === '', '600KB not truncated');

  // 恰好 1MB 且 eof：不截断
  st = initialChunkState();
  requests = 0;
  while (!st.done) {
    const limit = chunkRequestLimit(st.bytes);
    const off = st.offset;
    const n = Math.min(limit, 1024 * KB - off);
    const eof = off + n >= 1024 * KB;
    const body = chunkBody(off, new Uint8Array(n), eof, 1024 * KB, off + n);
    st = applyChunkResponse(st, 200, body, n);
    requests++;
    if (requests > 50) {
      throw new Error('loop runaway');
    }
  }
  assert(requests === 8 && st.bytes === 1024 * KB && st.truncated === false && st.done === true,
    'exact 1MB eof not truncated');

  // 中途错误：停止并保留错误文案
  st = initialChunkState();
  st = applyChunkResponse(st, 200, chunkBody(0, new Uint8Array(131072), false, 900 * KB, 131072), 131072);
  assert(st.done === false && st.bytes === 131072 && st.offset === 131072, 'first chunk advances');
  const errSt = applyChunkResponse(st, 502, JSON.stringify({ error: 'upstream_unreachable', detail: '网关未运行' }), 0);
  assert(errSt.done === true && errSt.error.indexOf('502') >= 0 && errSt.bytes === 131072, 'error stops loop');

  // 401：停止并标记 unauthorized
  const unauthSt = applyChunkResponse(st, 401, JSON.stringify({ error: 'device_unpaired' }), 0);
  assert(unauthSt.done === true && unauthSt.unauthorized === true && unauthSt.error === '登录已过期，请重新登录',
    '401 stops loop');

  // 404 / 非 JSON：legacy 回退
  const leg404 = applyChunkResponse(st, 404, '{"detail":"Not Found"}', 0);
  assert(leg404.done === true && leg404.legacy === true && leg404.error === '', '404 -> legacy');
  const legHtml = applyChunkResponse(st, 200, '<html>old hub</html>', 0);
  assert(legHtml.done === true && legHtml.legacy === true, 'non-JSON -> legacy');

  // 偏移不推进（next_offset 缺失且解码 0 字节）：报错避免死循环
  const stuckBody = JSON.stringify({ ok: true, offset: 0, data_b64: '', next_offset: 0, eof: false, total_size: 100 });
  const stuck = applyChunkResponse(initialChunkState(), 200, stuckBody, 0);
  assert(stuck.done === true && stuck.error.indexOf('偏移未推进') >= 0, 'stuck offset errors: ' + stuck.error);

  // next_offset 异常回退为 offset+decoded
  const noNext = JSON.stringify({ ok: true, offset: 0, data_b64: 'aGk=', eof: false, total_size: 1000 });
  const noNextSt = applyChunkResponse(initialChunkState(), 200, noNext, 2);
  assert(noNextSt.done === false && noNextSt.offset === 2 && noNextSt.bytes === 2, 'next_offset fallback');

  // eof 但 total_size 大于已读：标记截断
  const eofShort = JSON.stringify({ ok: true, offset: 0, data_b64: 'aGk=', eof: true, total_size: 5000000 });
  const eofShortSt = applyChunkResponse(initialChunkState(), 200, eofShort, 2);
  assert(eofShortSt.done === true && eofShortSt.truncated === true, 'eof with larger total -> truncated');

  // 单块超过剩余预算：截到 1MB
  const overSt = applyChunkResponse(initialChunkState(), 200,
    chunkBody(0, new Uint8Array(200000), false, 9000000, 200000), 200000);
  assert(overSt.bytes === 200000 && overSt.done === false && overSt.offset === 200000, 'big chunk under cap');
  let capSt = initialChunkState();
  capSt = { offset: 900000, bytes: 1000000, done: false, truncated: false, legacy: false, unauthorized: false, error: '', totalSize: 9000000 };
  const capped = applyChunkResponse(capSt, 200,
    chunkBody(900000, new Uint8Array(131072), false, 9000000, 1031072), 131072);
  assert(capped.bytes === 1024 * KB && capped.truncated === true && capped.done === true, 'chunk clamped to 1MB cap');
  ok('chunk loop: cap / eof / errors / fallback');
}

// 4. 跨块 UTF-8：多字节字符被块边界切断，拼接后整体解码
{
  const text = '判决书：甲方与乙方于2026年签订《服务合同》。\n' +
    'Emoji 😀🚀✅ 与生僻字 𠮷 混排；' + '第一行内容重复。'.repeat(40) + '\n尾行 END\n';
  const bytes = new TextEncoder().encode(text);
  // 在 3 字节中文字符中间切块：找第一个非 ASCII 字节后偏移 1 的位置
  let cut = -1;
  for (let i = 1; i < bytes.length - 1; i++) {
    if (bytes[i] >= 0xe0 && bytes[i] <= 0xef) {
      cut = i + 1;
      break;
    }
  }
  assert(cut > 0 && (bytes[cut] & 0xc0) === 0x80, 'cut lands inside multibyte char');
  // 构造 3 块：0..cut / cut..cut+5000 / rest，走 applyChunkResponse 状态机
  const cuts = [0, cut, Math.min(cut + 5000, bytes.length), bytes.length];
  let st = initialChunkState();
  const parts: Uint8Array[] = [];
  let received = 0;
  for (let i = 0; i < cuts.length - 1; i++) {
    const slice = bytes.subarray(cuts[i], cuts[i + 1]);
    const eof = i === cuts.length - 2;
    const limit = chunkRequestLimit(st.bytes);
    assert(limit > 0, 'budget available for chunk ' + i.toString());
    const body = chunkBody(st.offset, slice, eof, bytes.length, st.offset + slice.length);
    const next = applyChunkResponse(st, 200, body, slice.length);
    assert(next.error === '', 'chunk ' + i.toString() + ' no error: ' + next.error);
    // 视图侧用 Base64Helper 解码 data_b64 后收集字节
    parts.push(new Uint8Array(Buffer.from(JSON.parse(body).data_b64, 'base64')));
    received += slice.length;
    st = next;
  }
  assert(st.done === true && st.truncated === false && st.bytes === bytes.length, 'utf8 chunks complete');
  assert(received === bytes.length, 'bytes received');
  const merged = concatChunks(parts);
  assert(merged.length === bytes.length, 'concat length');
  // 单块解码会出替换符，整体解码必须完全一致
  const badSingle = new TextDecoder('utf-8', { fatal: false }).decode(parts[0]);
  assert(badSingle.indexOf('\ufffd') >= 0, 'first chunk alone would garble split char');
  const decoded = new TextDecoder('utf-8', { fatal: true }).decode(merged);
  assert(decoded === text, 'concat + decode matches original (fatal utf-8)');
  assert(concatChunks([]).length === 0, 'concat empty');
  const a = new Uint8Array([1, 2]);
  const b = new Uint8Array([3]);
  const m = concatChunks([a, b]);
  assert(m.length === 3 && m[0] === 1 && m[1] === 2 && m[2] === 3, 'concat order');
  ok('cross-chunk utf-8 byte concat');
}

// 5. 保存文件名清洗
{
  assert(saveFileName('report.txt', 'download.txt') === 'report.txt', 'plain name kept');
  assert(saveFileName('D:/docs/我的 判决书.txt', 'x.txt') === '我的 判决书.txt', 'strip forward path');
  assert(saveFileName('C:\\Users\\a\\b.md', 'x.md') === 'b.md', 'strip backslash path');
  assert(saveFileName('a:b*c?d"e<f>g|h.txt', 'x.txt') === 'a_b_c_d_e_f_g_h.txt',
    'invalid chars: ' + saveFileName('a:b*c?d"e<f>g|h.txt', 'x.txt'));
  assert(saveFileName('   ', 'fallback.txt') === 'fallback.txt', 'blank -> fallback');
  assert(saveFileName('..', 'fallback.txt') === 'fallback.txt', 'dotdot -> fallback');
  assert(saveFileName('.', 'fallback.txt') === 'fallback.txt', 'dot -> fallback');
  assert(saveFileName('/a/b/', 'fallback.txt') === 'fallback.txt', 'empty last segment -> fallback');
  assert(saveFileName('CON', 'x.txt') === '_CON', 'reserved CON');
  assert(saveFileName('con.txt', 'x.txt') === '_con.txt', 'reserved con.txt');
  assert(saveFileName('LPT1.log', 'x.txt') === '_LPT1.log', 'reserved LPT1');
  assert(saveFileName('console.txt', 'x.txt') === 'console.txt', 'non-reserved prefix kept');
  assert(saveFileName('name...', 'x.txt') === 'name', 'trailing dots trimmed');
  assert(saveFileName('name. . ', 'x.txt') === 'name', 'trailing dot+space trimmed');
  assert(saveFileName('a\u0000b\u001fc\nd.txt', 'x.txt') === 'a_b_c_d.txt', 'control chars replaced');
  assert(saveFileName(' .env ', 'x.txt') === '.env', 'leading dot kept');
  const longName = 'x'.repeat(300) + '.md';
  const cleaned = saveFileName(longName, 'x.txt');
  assert(cleaned.length <= 120 && cleaned.endsWith('.md'), 'long name trimmed keeping ext: ' + cleaned.length.toString());
  const longNoExt = saveFileName('y'.repeat(200), 'x.txt');
  assert(longNoExt.length === 120, 'long name no ext trimmed to 120');
  const longExt = saveFileName('z'.repeat(118) + '.verylongextensionname', 'x.txt');
  assert(longExt.length <= 120, 'long ext trimmed: ' + longExt.length.toString());
  assert(saveFileName('', '') === 'download', 'empty fallback default');
  ok('save file name cleaning');
}

// 6. 复制载荷 / 提示文案
{
  assert(copyPayload('text', 'hello', '/a/b.txt') === 'hello', 'copy text payload');
  assert(copyPayload('image', 'hello', '/a/b.png') === '/a/b.png', 'copy image path payload');
  assert(copyPayload('binary', 'hello', '/a/b.bin') === '', 'copy binary empty');
  assert(copySuccessText('text') === '已复制文本内容', 'copy text msg');
  assert(copySuccessText('image') === '已复制文件路径', 'copy image msg');
  assert(copyFailText().length > 0, 'copy fail msg');
  assert(saveSuccessText(false) === '已保存到所选位置', 'save ok msg');
  assert(saveSuccessText(true).indexOf('预览部分') >= 0 && saveSuccessText(true).indexOf('截断') >= 0,
    'save truncated msg: ' + saveSuccessText(true));
  assert(saveFailText('') === '保存失败，请重试', 'save fail default');
  assert(saveFailText('无权限') === '保存失败：无权限', 'save fail detail');
  assert(truncationNote(1024 * KB, 5 * KB * KB) === '已读取 1024KB / 5120KB（预览部分，已截断）',
    'truncation note: ' + truncationNote(1024 * KB, 5 * KB * KB));
  assert(truncationNote(1024 * KB, 0) === '已读取 1024KB（预览部分，已截断）', 'truncation note unknown total');
  ok('copy payload + notices');
}
`;

const code = src + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m17-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
