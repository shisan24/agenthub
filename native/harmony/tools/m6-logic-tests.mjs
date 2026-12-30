// M6 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：文件预览分类/大小判定、mime 猜测、目录解析与面包屑、data_url 解析、
//       附件文件名清洗/上传应答/分块会话、Outbox 附件保留与重发参数、
//       乐观消息附件、Git list/diff 解析与路径、最近会话 cwd。
// 用法：node tools/m6-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'model/ChatModels.ets'),
  path.join(ets, 'state/ChatReducer.ets'),
  path.join(ets, 'state/OutboxStore.ets'),
  path.join(ets, 'state/M6Logic.ets')
];
const outDir = path.join(root, 'entry/build/m6-logic-test');
const outFile = path.join(outDir, 'm6-logic-test.ts');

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

// 1. 文件大小判定与预览分类
{
  assert(FILE_TEXT_PREVIEW_MAX === 524288, 'text limit 512KB');
  assert(FILE_IMAGE_PREVIEW_MAX === 2097152, 'image limit 2MB');
  assert(classifyPreview('a.txt', 'text/plain', 100) === PREVIEW_TEXT, 'small text');
  assert(classifyPreview('a.txt', 'text/plain', 524288) === PREVIEW_TEXT, 'text at limit');
  assert(classifyPreview('a.txt', 'text/plain', 524289) === PREVIEW_TOO_LARGE, 'text over limit');
  assert(classifyPreview('a.md', '', 1024) === PREVIEW_TEXT, 'md by ext fallback');
  assert(classifyPreview('a.json', 'application/json', 100) === PREVIEW_TEXT, 'json text');
  assert(classifyPreview('a.png', 'image/png', 2097152) === PREVIEW_IMAGE, 'image at limit');
  assert(classifyPreview('a.png', 'image/png', 2097153) === PREVIEW_TOO_LARGE, 'image over limit');
  assert(classifyPreview('a.bin', 'application/octet-stream', 10) === PREVIEW_BINARY, 'binary');
  assert(classifyPreview('a.pdf', 'application/pdf', 10) === PREVIEW_BINARY, 'pdf binary');
  assert(classifyPreview('empty.txt', 'text/plain', 0) === PREVIEW_TEXT, 'empty text');
  assert(formatFileSize(0) === '0 B' && formatFileSize(1023) === '1023 B', 'bytes format');
  assert(formatFileSize(1536) === '1.5 KB', 'kb format');
  assert(formatFileSize(12000) === '12 KB', 'kb no decimal above 10KB');
  assert(formatFileSize(2 * 1024 * 1024) === '2.0 MB', 'mb format');
  ok('preview thresholds + size format');
}

// 2. mime 猜测与文本类型判断
{
  assert(guessMime('合同.PDF') === 'application/pdf', 'uppercase pdf');
  assert(guessMime('a.png') === 'image/png', 'png');
  assert(guessMime('a.jpg') === 'image/jpeg' && guessMime('a.jpeg') === 'image/jpeg', 'jpeg');
  assert(guessMime('a.md') === 'text/markdown', 'markdown');
  assert(guessMime('a.json') === 'application/json', 'json');
  assert(guessMime('a.docx') === 'application/vnd.openxmlformats-officedocument.wordprocessingml.document', 'docx');
  assert(guessMime('a.zip') === 'application/zip', 'zip');
  assert(guessMime('noext') === 'application/octet-stream', 'no ext');
  assert(guessMime('a.unknown') === 'application/octet-stream', 'unknown ext');
  assert(guessMime('dir.v1/README') === 'application/octet-stream', 'dot in dir not ext');
  assert(isTextLike('a.py', '') && isTextLike('a.unknownext', 'text/plain'), 'text-like');
  assert(!isTextLike('a.png', 'image/png') && !isTextLike('a.bin', 'application/octet-stream'), 'not text-like');
  ok('mime guess + text-like');
}

// 3. 目录解析：排序（目录优先+名称）、包装字段、路径构造
{
  const body = JSON.stringify({
    path: 'D:/Hermes',
    parent: null,
    entries: [
      { name: '合同.pdf', path: 'D:/Hermes/合同.pdf', is_directory: false, size: 48213, mime_type: 'application/pdf' },
      { name: 'uploads', path: 'D:/Hermes/uploads', is_directory: true, size: 0, mime_type: '' },
      { name: 'alpha', path: 'D:/Hermes/alpha', is_directory: true, size: 0, mime_type: '' },
      { name: '', path: 'D:/Hermes/no-name.txt', is_directory: false, size: 3 }
    ]
  });
  const list = parseFileListing(body);
  assert(list.path === 'D:/Hermes' && list.parent === '', 'listing path/parent null');
  assert(list.entries.length === 4, 'entries parsed');
  assert(list.entries[0].name === 'alpha' && list.entries[1].name === 'uploads', 'dirs first sorted');
  assert(list.entries[0].isDirectory === true, 'dir flag');
  let contract = null;
  let noname = null;
  for (const e of list.entries) {
    if (e.name === '合同.pdf') contract = e;
    if (e.name === 'no-name.txt') noname = e;
  }
  assert(contract !== null && contract.size === 48213 && contract.isDirectory === false, 'file fields');
  assert(noname !== null && noname.name === 'no-name.txt', 'name fallback from path');
  const bare = parseFileListing(JSON.stringify({ entries: [{ path: 'x/y.txt' }] }));
  assert(bare.entries.length === 1 && bare.entries[0].name === 'y.txt' && bare.entries[0].path === 'x/y.txt', 'path-only entry');
  assert(parseFileListing('bad').entries.length === 0, 'bad json');
  assert(parseFileListing('[]').entries.length === 0, 'array body');
  assert(buildFilesListPath('') === '/api/files', 'files root path');
  assert(buildFilesListPath(' D:/Hermes/合同 ') === '/api/files?path=' + encodeURIComponent('D:/Hermes/合同'), 'files path encoded');
  assert(buildFileReadPath('D:/a b.txt') === '/api/files/read?path=' + encodeURIComponent('D:/a b.txt'), 'read path');
  ok('file listing parse + paths');
}

// 4. 文件读取/data_url/面包屑/上级
{
  const read = parseFileRead(JSON.stringify({
    name: 'a.txt', path: 'D:/a.txt', size: 5, mime_type: 'text/plain', data_url: 'data:text/plain;base64,aGVsbG8='
  }));
  assert(read !== null && read.name === 'a.txt' && read.dataUrl.startsWith('data:text/plain;base64,'), 'file read parse');
  assert(parseFileRead(JSON.stringify({ name: 'a' })) === null, 'missing data_url null');
  assert(parseFileRead('bad') === null, 'bad read json');
  const du = parseDataUrl('data:text/plain;charset=utf-8;base64,aGVsbG8=');
  assert(du.mime === 'text/plain' && du.base64 === true && du.body === 'aGVsbG8=', 'data url base64');
  const plain = parseDataUrl('data:text/plain,hello%20world');
  assert(plain.base64 === false && plain.body === 'hello%20world', 'data url plain');
  assert(parseDataUrl('not-data').body === '', 'invalid data url');
  const uni = pathBreadcrumbs('/home/u/文件');
  assert(uni.length === 4, 'unix crumbs count');
  assert(uni[0].name === '/' && uni[0].path === '/' && uni[1].path === '/home' && uni[2].path === '/home/u' &&
    uni[3].path === '/home/u/文件', 'unix crumbs paths');
  const win = pathBreadcrumbs('D:\\Hermes\\uploads');
  assert(win.length === 3 && win[0].name === 'D:' && win[0].path === 'D:\\' && win[1].path === 'D:\\Hermes' &&
    win[2].path === 'D:\\Hermes\\uploads', 'windows crumbs');
  const fwd = pathBreadcrumbs('D:/Hermes/uploads');
  assert(fwd.length === 3 && fwd[1].path === 'D:/Hermes' && fwd[2].path === 'D:/Hermes/uploads', 'drive slash crumbs');
  assert(parentPath('/a/b') === '/a' && parentPath('/a') === '/' && parentPath('/a/') === '/', 'unix parent');
  assert(parentPath('D:/Hermes/uploads') === 'D:/Hermes' && parentPath('D:\\Hermes\\uploads') === 'D:\\Hermes', 'win parent');
  assert(parentPath('D:\\') === '' && parentPath('D:/Hermes') === 'D:/', 'root and drive');
  ok('file read + data url + breadcrumbs');
}

// 5. 附件文件名清洗/URI 取名/大小上限/分块阈值
{
  assert(uploadFileName('合同.pdf') === '合同.pdf', 'safe name kept');
  assert(uploadFileName('a/b\\c:d*.txt') === 'a_b_c_d_.txt', 'unsafe chars replaced');
  assert(uploadFileName('   ') === 'attachment' && uploadFileName('..') === 'attachment', 'blank/dots fallback');
  assert(uploadFileName('x'.repeat(200) + '.pdf').length === 160 && uploadFileName('x'.repeat(200) + '.pdf').endsWith('.pdf'), 'name truncated keeps ext');
  assert(uploadFileNameFromUri('file://docs/storage/Users/currentUser/Download/%E5%90%88%E5%90%8C.pdf') === '合同.pdf', 'uri decoded name');
  assert(uploadFileNameFromUri('file://media/a.txt?x=1#y') === 'a.txt', 'uri ignores query/hash');
  assert(uploadFileNameFromUri('file://media/') === 'attachment', 'uri trailing slash');
  assert(UPLOAD_MAX_BYTES === 16777216 && UPLOAD_CHUNK_THRESHOLD === 8388608, 'upload constants');
  assert(validateUploadSize(16777216) === '', '16MB allowed');
  assert(validateUploadSize(16777217).indexOf('16MB') >= 0, 'over 16MB rejected');
  assert(validateUploadSize(-1).length > 0 && validateUploadSize(NaN).length > 0, 'invalid sizes');
  assert(shouldUseChunked(8388609) === true && shouldUseChunked(8388608) === false, 'chunk threshold >8MB');
  const up = parseUploadResponse(JSON.stringify({ path: 'D:/Hermes/uploads/a.pdf', staged_upload: 'st_1' }));
  assert(up !== null && up.path === 'D:/Hermes/uploads/a.pdf' && up.stagedUpload === 'st_1', 'upload response');
  assert(parseUploadResponse(JSON.stringify({ staged_upload: 'x' })) === null, 'missing path');
  assert(parseUploadResponse('bad') === null, 'bad upload json');
  ok('attachment filename + size limits + upload response');
}

// 6. Hub 分块：会话解析/块大小/路径/请求体/目标路径
{
  const hs = parseHubUploadSession(JSON.stringify({
    ok: true, upload_id: 'up_9c1e', chunk_size: 2097152, max_chunk: 8388608, received: 0, size: 52428800
  }));
  assert(hs !== null && hs.uploadId === 'up_9c1e' && hs.chunkSize === 2097152 && hs.received === 0, 'hub session parse');
  assert(chunkSizeFor(hs) === 2097152, 'chunk size from session');
  assert(chunkSizeFor({ uploadId: 'x', chunkSize: 1024, received: 0, size: 0 }) === HUB_CHUNK_FALLBACK, 'small chunk_size fallback');
  assert(chunkSizeFor({ uploadId: 'x', chunkSize: 99999999, received: 0, size: 0 }) === HUB_CHUNK_MAX, 'chunk size capped');
  assert(parseHubUploadSession(JSON.stringify({ ok: true })) === null, 'no upload id');
  assert(parseHubUploadSession('bad') === null, 'bad hub session');
  assert(buildHubUploadPath('up a/b') === '/hub/uploads/up%20a%2Fb', 'hub upload path');
  assert(buildHubChunkPath('up_1', 2097152) === '/hub/uploads/up_1/chunk?offset=2097152', 'hub chunk path');
  const hb = JSON.parse(buildHubUploadBody('合同 v2.pdf', 100, 'application/pdf'));
  assert(hb.name === '合同 v2.pdf' && hb.size === 100 && hb.mime === 'application/pdf', 'hub upload body');
  const hb2 = JSON.parse(buildHubUploadBody('a/b.txt', 1, ''));
  assert(hb2.name === 'a_b.txt' && hb2.mime === 'application/octet-stream', 'hub body sanitized/mime fallback');
  const cb = JSON.parse(buildHubCompleteBody('D:/Hermes/uploads/a.pdf', 'team'));
  assert(cb.path === 'D:/Hermes/uploads/a.pdf' && cb.profile === 'team' && cb.overwrite === true, 'complete body');
  assert(JSON.parse(buildHubCompleteBody('/tmp/a', '')).profile === 'default', 'complete profile default');
  assert(buildStagedUploadPath('D:/Hermes', '合同.pdf', 1800000000) === 'D:/Hermes/hermes-uploads/1800000000-合同.pdf', 'staged path');
  assert(buildStagedUploadPath('/home/u/', 'a.txt', 5) === '/home/u/hermes-uploads/5-a.txt', 'staged path trims slash');
  ok('hub chunk session + paths/bodies');
}

// 7. Outbox 附件保留 + 重发参数 + 序列化往返
{
  const atts = [
    { name: '合同.pdf', path: 'D:/Hermes/uploads/1735000000-合同.pdf', mime: 'application/pdf' },
    { name: 'notes.txt', path: 'D:/Hermes/uploads/notes.txt', mime: 'text/plain' }
  ];
  const item = createOutboxItem('sub_1', 'h1', 'work', 's1', '帮我看', 1000, atts);
  assert(item.attachments.length === 2 && item.attachments[0].name === '合同.pdf', 'create with attachments');
  const clone = cloneOutboxItem(item);
  assert(clone.attachments.length === 2 && clone.attachments[1].path === atts[1].path, 'clone keeps attachments');
  clone.attachments[0].name = 'changed';
  assert(item.attachments[0].name === '合同.pdf', 'clone deep copies attachments');
  const resend = buildResendPromptParams(item, false);
  assert(resend.attachments !== undefined && resend.attachments.length === 2, 'resend keeps attachments');
  assert(resend.attachments[0].path === atts[0].path && resend.attachments[0].mime === 'application/pdf', 'resend wire path/mime');
  assert(Object.keys(resend.attachments[0]).length === 2, 'resend wire only path/mime');
  assert(buildResendPromptParams(createOutboxItem('s2', 'h', '', 'si', 'x', 1), false).attachments === undefined, 'no attachments no field');
  const box = parseOutbox(serializeOutbox([item]), false);
  assert(box.length === 1 && box[0].attachments.length === 2 && box[0].attachments[1].name === 'notes.txt', 'outbox roundtrip');
  const old = parseOutbox(JSON.stringify([{ submission_id: 'x', sessionId: 's', text: 't', status: 'unknown' }]));
  assert(old.length === 1 && old[0].attachments.length === 0, 'old item attachments []');
  const rawAtt = parseOutbox(JSON.stringify([{
    submission_id: 'x', sessionId: 's', text: 't', status: 'unknown',
    attachments: [{ path: 'D:/u/a.txt' }, { path: '  ' }, { name: 'n', path: '/p/b.png', mime: 'image/png' }]
  }]));
  assert(rawAtt[0].attachments.length === 2 && rawAtt[0].attachments[0].name === 'a.txt' &&
    rawAtt[0].attachments[0].mime === 'application/octet-stream', 'parse attachments defaults');
  const kept = updateOutboxStatus(box, 'sub_1', 'unknown', 'timeout');
  assert(kept[0].attachments.length === 2 && kept[0].status === 'unknown', 'status update keeps attachments');
  const resumed = buildResendPromptParams(parseOutbox(serializeOutbox(kept))[0], true);
  assert(resumed.clarify_batch === true && resumed.attachments.length === 2, 'loaded resend keeps attachments');
  ok('outbox attachments roundtrip/resend');
}

// 8. 乐观消息附件 + reducer 克隆保留
{
  let st = createEmptyChatState('s1', 't');
  st = applyOptimisticUserMessage(st, 'sub_a', '看附件', [{ path: 'D:/u/a.pdf', mime: 'application/pdf' }]);
  assert(st.messages.length === 1 && st.messages[0].attachments.length === 1, 'optimistic attachments');
  assert(st.messages[0].attachments[0].path === 'D:/u/a.pdf', 'optimistic attachment path');
  const cloned = cloneChatState(st);
  assert(cloned.messages[0].attachments.length === 1, 'clone keeps attachments');
  cloned.messages[0].attachments[0].path = 'X';
  assert(st.messages[0].attachments[0].path === 'D:/u/a.pdf', 'clone deep copies attachments');
  const noAtt = applyOptimisticUserMessage(createEmptyChatState('s1', 't'), 'sub_b', '无附件');
  assert(noAtt.messages[0].attachments.length === 0, 'no attachments default empty');
  const done = applyPromptSubmitResult(st, 'sub_a', { status: 'streaming', user_row_id: 7, execution_generation: 2 });
  assert(done.messages[0].attachments.length === 1 && done.messages[0].status === 'streaming', 'submit result keeps attachments');
  ok('optimistic message attachments');
}

// 9. 附件参数构造/摘要
{
  const chips = [
    { name: '合同.pdf', path: 'D:/u/a.pdf', mime: 'application/pdf' },
    { name: '', path: 'D:/u/b.txt', mime: '' },
    { name: 'bad', path: '  ', mime: 'text/plain' }
  ];
  const params = attachmentParamsFromChips(chips);
  assert(params.length === 2, 'params skip empty path');
  assert(params[0].path === 'D:/u/a.pdf' && params[0].mime === 'application/pdf', 'params path/mime');
  assert(params[1].mime === 'text/plain', 'empty mime fallback guess from name');
  assert(Object.keys(params[0]).length === 2, 'params only path/mime');
  assert(attachmentParamsFromChips([]).length === 0, 'empty chips');
  assert(attachmentSummary(chips) === '合同.pdf、b.txt、bad', 'summary names');
  assert(attachmentSummary([]) === '', 'empty summary');
  assert(attachmentDisplayName('/a/b/c.txt') === 'c.txt' && attachmentDisplayName('D:\\a\\d.md') === 'd.md', 'display name');
  ok('attachment params + summary');
}

// 10. Git 只读：list/diff 解析、路径、统计/截断、最近 cwd
{
  const gl = parseGitList(JSON.stringify({
    base: 'main', files: [
      { path: 'src/a.ets', status: 'M', staged: false, added: 3, removed: 1 },
      { path: 'b.txt', status: '?', staged: true, added: 5 },
      { path: '' }, null
    ]
  }));
  assert(gl.base === 'main' && gl.files.length === 2, 'git list parse');
  assert(gl.files[0].path === 'src/a.ets' && gl.files[0].status === 'M' && gl.files[0].added === 3 &&
    gl.files[0].removed === 1 && gl.files[0].staged === false, 'git file fields');
  assert(gl.files[1].staged === true && gl.files[1].removed === 0, 'git staged/default removed');
  const glBare = parseGitList(JSON.stringify([{ path: 'x', status: 'A' }]));
  assert(glBare.files.length === 1 && glBare.files[0].status === 'A', 'git list bare array');
  assert(parseGitList('bad').files.length === 0 && parseGitList('{}').files.length === 0, 'git bad/empty');
  assert(buildGitListPath(' D:/repo ') === '/api/git/review/list?path=D%3A%2Frepo', 'git list path');
  const d1 = buildGitDiffPath('D:/repo', 'src/a b.ets', false);
  assert(d1 === '/api/git/review/diff?path=D%3A%2Frepo&file=src%2Fa%20b.ets&scope=uncommitted', 'git diff path');
  const d2 = buildGitDiffPath('D:/repo', 'a.ets', true);
  assert(d2.endsWith('&scope=uncommitted&staged=1'), 'git diff staged=1');
  const d3 = buildGitDiffPath('D:/repo', 'a.ets', false, 'unstaged');
  assert(d3.indexOf('scope=unstaged') >= 0 && d3.indexOf('staged=1') < 0, 'git diff scope override');
  assert(parseGitDiff(JSON.stringify({ diff: 'diff --git a b' })) === 'diff --git a b', 'git diff parse');
  assert(parseGitDiff('{}') === '' && parseGitDiff('bad') === null, 'git diff empty/bad');
  const diff = '+++ b/a\n--- a/a\n+added line\n-removed line\n@@ -1 +1 @@\n+again\n context';
  const stats = gitDiffStats(diff);
  assert(stats.added === 2 && stats.removed === 1, 'diff stats skip headers');
  const lim = limitDiffLines('a\nb\nc', 2);
  assert(lim.truncated === true && lim.total === 3 && lim.lines.length === 2 && lim.lines[1] === 'b', 'diff limit lines');
  const full = limitDiffLines('a\nb', 4000);
  assert(full.truncated === false && full.lines.length === 2, 'diff under limit');
  assert(gitStatusLabel('M') === '改' && gitStatusLabel('A') === '增' && gitStatusLabel('D') === '删' &&
    gitStatusLabel('R') === '改' && gitStatusLabel('?') === '新' && gitStatusLabel('U') === '新' &&
    gitStatusLabel('') === '改' && gitStatusLabel('X') === 'X', 'git status labels');
  const cwds = parseRecentCwds(JSON.stringify({ sessions: [
    { cwd: 'D:/repo' }, { cwd: ' D:/repo ' }, { cwd: '' }, { cwd: 'D:/repo2' }, { cwd: 'D:/repo3' },
    { cwd: 'D:/repo4' }, { cwd: 'D:/repo5' }
  ] }));
  assert(cwds.length === 4 && cwds[0] === 'D:/repo' && cwds[1] === 'D:/repo2', 'recent cwds unique/limit');
  assert(parseRecentCwds('bad').length === 0 && parseRecentCwds('[]').length === 0, 'bad cwds');
  ok('git list/diff + cwds');
}

// 11. P1-1/P2-6：对象 staged_upload、file.attach 参数、ref 回退文本/参数、Git ok:false
{
  const upObj = parseUploadResponse(JSON.stringify({
    path: '/up/a.txt', staged_upload: { upload_id: 'u1', etag: 'e' }
  }));
  assert(upObj !== null && upObj!.path === '/up/a.txt' &&
    upObj!.stagedUpload === '{"upload_id":"u1","etag":"e"}', 'object staged_upload stringified');
  const upStr = parseUploadResponse(JSON.stringify({ path: '/up/b.txt', staged_upload: ' raw ' }));
  assert(upStr !== null && upStr!.stagedUpload === 'raw', 'string staged_upload trimmed');
  const upNum = parseUploadResponse(JSON.stringify({ path: '/up/c.txt', staged_upload: 7 }));
  assert(upNum !== null && upNum!.stagedUpload === '7', 'number staged_upload');
  assert(parseUploadResponse(JSON.stringify({ path: '/up/d.txt' }))!.stagedUpload === '', 'missing staged');
  assert(parseUploadResponse(JSON.stringify({ staged_upload: { a: 1 } })) === null, 'no path rejected');

  const ap = buildAttachParams('s1', 'C:\\up\\a.txt', 'a.txt', '{"upload_id":"u1"}');
  assert(ap.session_id === 's1' && ap.path === 'C:\\up\\a.txt' && ap.name === 'a.txt', 'attach base fields');
  assert((ap.staged_upload as Record<string, Object>)['upload_id'] === 'u1', 'attach staged object parsed');
  const apText = buildAttachParams('s1', '/p', 'n', 'plain-text');
  assert(apText.staged_upload === undefined, 'non-json staged omitted');
  const apEmpty = buildAttachParams('s1', '/p', 'n', '');
  assert(apEmpty.staged_upload === undefined, 'empty staged omitted');

  const atts: OutboxAttachment[] = [
    { name: 'a.txt', path: 'C:\\up\\a.txt', mime: 'text/plain', ref: '@file:a.txt' },
    { name: 'b.txt', path: 'C:\\up\\b.txt', mime: 'text/plain' }
  ];
  assert(buildRefFallbackText('看下附件', atts) === '@file:a.txt\nC:\\up\\b.txt\n\n看下附件', 'ref fallback text');
  assert(buildRefFallbackText('仅文本', []) === '仅文本', 'no attachments text unchanged');
  const onlyPath: OutboxAttachment[] = [{ name: 'c.txt', path: '/up/c.txt', mime: 'text/plain', ref: '  ' }];
  assert(attachmentRefLines(onlyPath).length === 1 && attachmentRefLines(onlyPath)[0] === '/up/c.txt',
    'blank ref falls back to path');
  assert(isUnsupportedAttachmentsMessage('invalid_params'), 'unsupported invalid_params');
  assert(isUnsupportedAttachmentsMessage('rpc error: attachments unsupported'), 'unsupported message');
  assert(!isUnsupportedAttachmentsMessage('请求超时'), 'timeout not unsupported');
  assert(shouldFallbackAttachments(-32602, 'bad', 1), 'fallback on -32602');
  assert(shouldFallbackAttachments(0, 'invalid_params', 1), 'fallback on invalid_params msg');
  assert(!shouldFallbackAttachments(0, '请求超时', 1), 'no fallback on timeout');
  assert(!shouldFallbackAttachments(-32602, 'invalid_params', 0), 'no fallback without attachments');
  const fb = planSubmitFallback('s1', 'sub_1', '看下附件', atts, true);
  assert(fb.session_id === 's1' && fb.submission_id === 'sub_1' && fb.clarify_batch === true, 'fallback keeps ids');
  assert(fb.text === '@file:a.txt\nC:\\up\\b.txt\n\n看下附件', 'fallback text');
  assert((fb as Object)['attachments'] === undefined, 'fallback drops attachments');

  assert(gitBodyError(JSON.stringify({ ok: false, error: 'not a git repo' })) === 'not a git repo', 'git ok:false error');
  assert(gitBodyError(JSON.stringify({ ok: false })) === '服务端返回 ok:false', 'git ok:false default');
  assert(gitBodyError(JSON.stringify({ ok: false, detail: 'bad path' })) === 'bad path', 'git ok:false detail');
  assert(gitBodyError(JSON.stringify({ ok: true, files: [] })) === '', 'git ok:true passes');
  assert(gitBodyError('bad') === '' && gitBodyError('[]') === '', 'git bad/array empty');
  ok('staged_upload + file.attach fallback + git ok:false');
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
