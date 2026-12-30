// M14 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node 26 type stripping 执行。
// 覆盖：stage/unstage/commit/push 请求体与路径、成功判定（2xx + ok===true）、
//       detail/error 错误提取与中文兜底、staged 切换（不修改入参）、提交校验、成功文案。
// 用法：node tools/m14-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const file = path.join(ets, 'state/M14Logic.ets');
const outDir = path.join(root, 'entry/build/m14-logic-test');
const outFile = path.join(outDir, 'm14-logic-test.ts');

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

// 1. 路径与请求体
{
  assert(gitWritePath('stage') === '/api/git/review/stage', 'stage path');
  assert(gitWritePath('unstage') === '/api/git/review/unstage', 'unstage path');
  assert(gitWritePath('commit') === '/api/git/review/commit', 'commit path');
  assert(gitWritePath('push') === '/api/git/review/push', 'push path');
  assert(gitWritePath('revert') === '', 'unknown action -> empty path');

  assert(buildGitStageBody('  /repo/a ', 'src/x.ts') === '{"path":"/repo/a","file":"src/x.ts"}',
    'stage body: ' + buildGitStageBody('  /repo/a ', 'src/x.ts'));
  assert(buildGitStageBody('/repo', 'a b.ts') === '{"path":"/repo","file":"a b.ts"}', 'file kept verbatim');
  assert(buildGitCommitBody(' /repo ', '  fix: 中文说明\n第二行  ', true) ===
    '{"path":"/repo","message":"fix: 中文说明\\n第二行","push":true}', 'commit body push true');
  assert(buildGitCommitBody('/repo', 'msg', false) === '{"path":"/repo","message":"msg","push":false}',
    'commit body push false');
  assert(buildGitPushBody(' /repo ') === '{"path":"/repo"}', 'push body');
  ok('paths + request bodies');
}

// 2. 成功判定：HTTP 2xx 且 ok===true
{
  const s = gitWriteOutcome(true, 200, '{"ok":true}');
  assert(s.ok && s.error === '', '200 ok:true');
  assert(gitWriteOutcome(true, 201, '{"ok":true,"output":"done"}').ok, '201 ok:true');
  assert(!gitWriteOutcome(true, 200, '{"ok":false}').ok, 'ok:false fails');
  assert(gitWriteOutcome(true, 200, '{"ok":false}').error === '后端未返回 ok', 'ok:false fallback');
  assert(gitWriteOutcome(true, 200, '{"ok":false,"detail":"没有暂存内容"}').error ===
    '后端未返回 ok：没有暂存内容', 'ok:false with detail');
  assert(gitWriteOutcome(true, 200, '{"ok":"true"}').error === '后端未返回 ok', 'ok must be boolean true');
  assert(gitWriteOutcome(true, 200, '{}').error === '后端未返回 ok', 'missing ok');
  assert(gitWriteOutcome(true, 200, '').error === '后端未返回 ok', 'empty body');
  assert(gitWriteOutcome(true, 200, '<html>').error === '后端未返回 ok', 'non-json 200');
  assert(!gitWriteOutcome(true, 400, '{"ok":true}').ok, '400 with ok:true still fails');
  assert(gitWriteOutcome(true, 400, '{"ok":true}').error === 'HTTP 400', '400 no detail');
  assert(gitWriteOutcome(true, 502, '').error === 'HTTP 502', '502 empty');
  assert(gitWriteOutcome(false, 0, '').error === '连不上电脑', 'network unreachable');
  ok('write outcome success/failure');
}

// 3. 错误提取：detail / error / message 优先级与截断
{
  assert(extractGitWriteDetail('{"detail":"路径不存在"}') === '路径不存在', 'detail string');
  assert(extractGitWriteDetail('{"detail":{"message":"没有权限"}}') === '没有权限', 'detail.message');
  assert(extractGitWriteDetail('{"detail":{"code":"E_GIT","msg":"x"}}') === '{"code":"E_GIT","msg":"x"}',
    'detail other object json');
  assert(extractGitWriteDetail('{"detail":["a","b"]}') === '["a","b"]', 'detail array json');
  assert(extractGitWriteDetail('{"error":"git push failed"}') === 'git push failed', 'error string');
  assert(extractGitWriteDetail('{"error":{"message":"远端拒绝"}}') === '远端拒绝', 'error.message');
  assert(extractGitWriteDetail('{"message":"only message"}') === 'only message', 'message fallback');
  assert(extractGitWriteDetail('{"detail":"D","error":"E","message":"M"}') === 'D', 'detail first');
  assert(extractGitWriteDetail('{"error":"E","message":"M"}') === 'E', 'error before message');
  assert(extractGitWriteDetail('{"detail":"","error":"E"}') === 'E', 'empty detail falls to error');
  assert(extractGitWriteDetail('plain text') === '', 'non-json -> empty');
  assert(extractGitWriteDetail('') === '' && extractGitWriteDetail('{}') === '', 'empty/no fields -> empty');
  assert(extractGitWriteDetail('{"detail":"' + 'x'.repeat(300) + '"}').length === 200, 'detail clipped 200');
  assert(extractGitWriteDetail('{"detail":"  spaced  "}') === 'spaced', 'detail trimmed');
  assert(gitWriteOutcome(true, 409, '{"detail":{"message":"有未合并冲突"}}').error ===
    'HTTP 409：有未合并冲突', 'non-2xx detail.message');
  assert(gitWriteOutcome(true, 500, '{"error":"fatal: remote"}').error ===
    'HTTP 500：fatal: remote', 'non-2xx error');
  assert(clipGitText('  a'.repeat(500), 10).length === 10, 'clipGitText max');
  ok('error detail extraction');
}

// 4. staged 切换
{
  assert(nextStageAction(false) === 'stage', 'unstaged -> stage');
  assert(nextStageAction(true) === 'unstage', 'staged -> unstage');
  assert(stageVerb('stage') === '暂存' && stageVerb('unstage') === '取消暂存', 'stage verbs');

  const files: GitStageItem[] = [
    { path: 'a.ts', status: 'M', staged: false, added: 2, removed: 1 },
    { path: 'b.ts', status: 'A', staged: true, added: 5, removed: 0 },
    { path: 'c.ts', status: 'D', staged: false, added: 0, removed: 7 }
  ];
  const afterStage = applyStagedToggle(files, 'a.ts', true);
  assert(afterStage.length === 3, 'length kept');
  assert(afterStage[0].staged === true && afterStage[0].added === 2 && afterStage[0].removed === 1 &&
    afterStage[0].status === 'M', 'target toggled, fields kept');
  assert(afterStage[1] === files[1] && afterStage[2] === files[2], 'other entries kept');
  assert(files[0].staged === false, 'input not mutated');
  const afterUnstage = applyStagedToggle(afterStage, 'b.ts', false);
  assert(afterUnstage[1].staged === false, 'unstage target');
  assert(afterUnstage[0].staged === true, 'other staged kept');
  const noMatch = applyStagedToggle(files, 'missing.ts', true);
  assert(noMatch.length === 3 && noMatch[0].staged === false, 'missing path no-op');
  ok('staged toggle');
}

// 5. 提交校验
{
  assert(commitValidationError('', 2) === '请先填写提交说明', 'empty message');
  assert(commitValidationError('   \n\t ', 2) === '请先填写提交说明', 'whitespace message');
  assert(commitValidationError('', 0) === '请先填写提交说明', 'empty message checked before no changes');
  assert(commitValidationError('msg', 0) === '没有可提交的改动', 'no changes');
  assert(commitValidationError('msg', -1) === '没有可提交的改动', 'negative count');
  assert(commitValidationError('  fix  ', 1) === '', 'valid commit');
  ok('commit validation');
}

// 6. 成功文案与文件名
{
  assert(gitBaseName('src/a/b.ts') === 'b.ts', 'basename unix');
  assert(gitBaseName('C:\\repo\\dir\\x.ts') === 'x.ts', 'basename windows');
  assert(gitBaseName('file.ts') === 'file.ts', 'basename plain');
  assert(gitBaseName('a/b/') === 'b', 'basename trailing slash');
  assert(gitStageSuccessText('stage', 'src/foo.ts') === '已暂存：foo.ts', 'stage success text');
  assert(gitStageSuccessText('unstage', 'C:\\repo\\foo.ts') === '已取消暂存：foo.ts', 'unstage success text');
  assert(gitWriteSuccessText('commit', false) === '已提交', 'commit text');
  assert(gitWriteSuccessText('commit', true) === '已提交并推送', 'commit+push text');
  assert(gitWriteSuccessText('push', false) === '已推送当前分支', 'push text');
  assert(gitWriteSuccessText('stage', false) === '已暂存', 'stage generic');
  assert(gitWriteSuccessText('unstage', false) === '已取消暂存', 'unstage generic');
  ok('success texts + basename');
}
`;

const code = src + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m14-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
