// M15 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node 26 type stripping 执行。
// 覆盖：新建/编辑 payload（{updates} 仅改动字段）、cron 5/6 段校验与表单规则、
//       写操作结果判定、动作/删除文案、运行历史解析（时间/状态/摘要/输出）。
// 用法：node tools/m15-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'state/M5Logic.ets'),
  path.join(ets, 'state/M15Logic.ets')
];
const outDir = path.join(root, 'entry/build/m15-logic-test');
const outFile = path.join(outDir, 'm15-logic-test.ts');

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
function form(mode: string, name: string, schedule: string, prompt: string,
  origName: string, origSchedule: string, origPrompt: string): CronFormValues {
  return {
    mode: mode, id: 'job_1', name: name, schedule: schedule, prompt: prompt,
    origName: origName, origSchedule: origSchedule, origPrompt: origPrompt
  };
}

// 1. payload：新建 / 编辑（仅改动字段）
{
  const c = JSON.parse(buildCronCreatePayload('  巡检  ', ' 0 9 * * * ', ' 检查  '));
  assert(c.name === '巡检' && c.schedule === '0 9 * * *' && c.prompt === '检查', 'create trimmed');
  assert(Object.keys(c).length === 3, 'create keys');
  assert(buildCronCreatePayload('a', 'b', 'c') === '{"name":"a","schedule":"b","prompt":"c"}', 'create json');

  const onlyName = form('edit', ' 新名字 ', '0 9 * * *', '检查', '旧名字', '0 9 * * *', '检查');
  assert(buildCronUpdateBody(onlyName) === '{"updates":{"name":"新名字"}}', 'update name only: ' + buildCronUpdateBody(onlyName));

  const onlyPrompt = form('edit', '名字', '0 9 * * *', ' 新提示 ', '名字', '0 9 * * *', '旧提示');
  assert(buildCronUpdateBody(onlyPrompt) === '{"updates":{"prompt":"新提示"}}', 'update prompt only');

  const onlySchedule = form('edit', '名字', '30 8 * * 1', '旧', '名字', '0 9 * * *', '旧');
  assert(buildCronUpdateBody(onlySchedule) === '{"updates":{"schedule":"30 8 * * 1"}}', 'update schedule only');

  const allChanged = form('edit', 'n', '0 18 * * *', 'p', 'o', '0 9 * * *', 'q');
  const all = JSON.parse(buildCronUpdateBody(allChanged));
  assert(Object.keys(all.updates).length === 3, 'all three changed');
  assert(all.updates.name === 'n' && all.updates.schedule === '0 18 * * *' && all.updates.prompt === 'p', 'all values');

  const same = form('edit', ' 名字 ', '0 9 * * *', ' 旧 ', '名字', '0 9 * * *', '旧');
  assert(buildCronUpdateBody(same) === '', 'no changes -> empty body');

  const displayText = form('edit', '名字', '每天 9 点', '旧', '名字', '每天 9 点', '旧');
  assert(buildCronUpdateBody(displayText) === '', 'unchanged display schedule not submitted');

  const editPromptOnlyDisplay = form('edit', '名字', '每天 9 点', '新', '名字', '每天 9 点', '旧');
  assert(buildCronUpdateBody(editPromptOnlyDisplay) === '{"updates":{"prompt":"新"}}',
    'display schedule kept out when only prompt changes');
  ok('payload create/update');
}

// 2. cron 校验 + 表单规则
{
  assert(isValidCron('0 9 * * *') && isValidCron('30 0 9 * * *'), '5/6 field valid');
  assert(!isValidCron('0 9 * *') && !isValidCron('0 9 * * * * *'), '4/7 field invalid');
  assert(!isValidCron('61 9 * * *') && !isValidCron('0 9 * * ?'), 'range / bad char invalid');

  assert(cronCreateError('0 9 * * *', '检查') === '', 'create valid');
  assert(cronCreateError('', '检查') === '日程和提示词都要填', 'create empty schedule');
  assert(cronCreateError('0 9 * * *', '  ') === '日程和提示词都要填', 'create empty prompt');
  assert(cronCreateError('0 9 * *', '检查') === '日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *', 'create bad cron');
  assert(cronCreateError('每天 9 点', '检查') === '日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *', 'create display text rejected');

  assert(cronEditError('0 9 * * *', '检查', '0 9 * * *') === '', 'edit valid unchanged');
  assert(cronEditError('每天 9 点', '检查', '每天 9 点') === '', 'edit display text unchanged ok');
  assert(cronEditError('0 18 * * *', '检查', '每天 9 点') === '', 'edit display text -> valid cron');
  assert(cronEditError('0 18 * *', '检查', '0 9 * * *') === '日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *', 'edit bad cron');
  assert(cronEditError('0 9 * * *', '', '0 9 * * *') === '提示词不能为空', 'edit empty prompt');
  assert(cronEditError('0 9 * * *', '  ', '每天 9 点') === '提示词不能为空', 'edit whitespace prompt');

  assert(cronFormValidate(form('new', '', '0 9 * * *', '做')) === '', 'form new valid');
  assert(cronFormValidate(form('new', '', '', '做')) === '日程和提示词都要填', 'form new empty schedule');
  assert(cronFormValidate(form('edit', 'n', '0 9 * * *', '做', 'n', '0 9 * * *', '做')) === '', 'form edit valid');
  assert(cronFormValidate(form('edit', 'n', '0 9 * *', '做', 'n', '0 9 * * *', '做')).length > 0, 'form edit bad cron');

  assert(cronFormDirty(form('new', '', '', '', '', '', '')) === false, 'new empty not dirty');
  assert(cronFormDirty(form('new', ' a ', '', '', '', '', '')) === true, 'new name dirty');
  assert(cronFormDirty(form('edit', 'n', '0 9 * * *', '做', 'n', '0 9 * * *', '做')) === false, 'edit same not dirty');
  assert(cronFormDirty(form('edit', 'n ', '0 9 * * *', '做', 'n', '0 9 * * *', '做')) === false, 'edit trim same');
  assert(cronFormDirty(form('edit', 'n', '0 9 * * *', '做2', 'n', '0 9 * * *', '做')) === true, 'edit prompt dirty');

  assert(cronScheduleDisplayNote(form('edit', 'n', '每天 9 点', 'p', 'n', '每天 9 点', 'p')) === true,
    'display note shown for unchanged non-cron');
  assert(cronScheduleDisplayNote(form('edit', 'n', '0 9 * * *', 'p', 'n', '0 9 * * *', 'p')) === false,
    'no note for cron');
  assert(cronScheduleDisplayNote(form('new', '', '每天 9 点', 'p', '', '', '')) === false, 'no note for new');
  assert(cronScheduleDisplayNote(form('edit', 'n', '0 9 * * *', 'p', 'n', '每天 9 点', 'p')) === false,
    'no note after change');
  ok('cron validation + form rules');
}

// 3. 写操作结果判定
{
  assert(cronWriteOutcome(true, 200, '{"ok":true}').ok === true, '200 ok');
  assert(cronWriteOutcome(true, 201, '{"ok":true,"id":"job_1"}').ok === true, '201 ok');
  assert(cronWriteOutcome(true, 204, '').ok === true, '204 empty ok');
  assert(cronWriteOutcome(true, 200, 'not-json').ok === true, 'legacy non-json 2xx ok');
  const f1 = cronWriteOutcome(true, 200, '{"ok":false}');
  assert(!f1.ok && f1.error === '服务端返回 ok:false', '200 ok:false');
  const f2 = cronWriteOutcome(true, 200, '{"ok":false,"detail":"日程无效"}');
  assert(!f2.ok && f2.error === '日程无效', '200 ok:false detail');
  const f3 = cronWriteOutcome(true, 200, '{"ok":false,"error":"bad cron"}');
  assert(!f3.ok && f3.error === 'bad cron', '200 ok:false error');
  const f4 = cronWriteOutcome(true, 200, '{"ok":false,"message":"服务忙"}');
  assert(!f4.ok && f4.error === '服务忙', '200 ok:false message');
  const f5 = cronWriteOutcome(true, 200, '{"ok":"false"}');
  assert(f5.ok === true, 'ok must be boolean false to fail');
  const e1 = cronWriteOutcome(true, 400, '{"detail":"name too long"}');
  assert(!e1.ok && e1.error === 'HTTP 400：name too long', '400 detail');
  const e2 = cronWriteOutcome(true, 404, '');
  assert(!e2.ok && e2.error === 'HTTP 404', '404 no detail');
  const e3 = cronWriteOutcome(true, 502, '{"error":"gateway down"}');
  assert(!e3.ok && e3.error === 'HTTP 502：gateway down', '502 error');
  const e4 = cronWriteOutcome(true, 401, '{"detail":"expired"}');
  assert(!e4.ok && e4.error === 'HTTP 401：expired', '401');
  const off = cronWriteOutcome(false, 0, '');
  assert(!off.ok && off.error === '连不上电脑', 'offline');
  ok('write outcome');
}

// 4. 动作 / 删除 / 保存文案
{
  assert(cronActionLabel('pause') === '暂停任务', 'label pause');
  assert(cronActionLabel('resume') === '恢复任务', 'label resume');
  assert(cronActionLabel('trigger') === '立即运行一次', 'label trigger');
  assert(cronActionLabel('cancel') === '取消运行', 'label cancel');
  assert(cronActionLabel('other') === '操作', 'label fallback');

  assert(cronActionSuccessText('pause') === '已暂停任务', 'success pause');
  assert(cronActionSuccessText('resume') === '已恢复任务', 'success resume');
  assert(cronActionSuccessText('trigger') === '已触发立即运行', 'success trigger');
  assert(cronActionSuccessText('cancel') === '已取消运行', 'success cancel');

  assert(cronActionConfirmText('trigger', '巡检').indexOf('「巡检」') >= 0 &&
    cronActionConfirmText('trigger', '巡检').indexOf('马上') >= 0, 'confirm trigger');
  assert(cronActionConfirmText('pause', '巡检').indexOf('不会自动运行') >= 0, 'confirm pause');
  assert(cronActionConfirmText('resume', '巡检').indexOf('继续自动运行') >= 0, 'confirm resume');
  assert(cronActionConfirmText('cancel', '巡检').indexOf('取消') >= 0, 'confirm cancel');
  assert(cronActionConfirmText('trigger', '  ').indexOf('这个任务') >= 0, 'confirm empty name fallback');

  assert(cronActionFailText('pause', 'HTTP 500：x') === '暂停失败：HTTP 500：x', 'fail pause');
  assert(cronActionFailText('resume', '') === '恢复失败', 'fail resume empty');
  assert(cronActionFailText('trigger', ' 连不上电脑 ') === '触发失败：连不上电脑', 'fail trigger trim');
  assert(cronActionFailText('cancel', 'HTTP 409') === '取消失败：HTTP 409', 'fail cancel');
  assert(cronActionFailText('cancel', 'x'.repeat(400)).length === 220, 'fail clip 220');

  assert(cronDeleteConfirmText('巡检').indexOf('「巡检」') >= 0 &&
    cronDeleteConfirmText('巡检').indexOf('运行记录') >= 0, 'delete confirm');
  assert(cronDeleteConfirmText('').indexOf('这个任务') >= 0, 'delete confirm fallback');
  assert(cronDeleteSuccessText() === '已删除定时任务', 'delete success');
  assert(cronSaveSuccessText('edit') === '已保存修改', 'save edit text');
  assert(cronSaveSuccessText('new') === '已创建定时任务', 'save new text');

  const mk = (state: string): CronJob => ({
    id: 'j', name: 'n', schedule: '0 9 * * *', scheduleDisplay: '', prompt: '', enabled: true,
    paused: false, state: state, nextRunAt: 0, lastRunAt: 0, lastStatus: '', lastError: ''
  });
  assert(cronJobRunning(mk('running')) === true, 'running job');
  assert(cronJobRunning(mk('RUNNING')) === true, 'running case-insensitive');
  assert(cronJobRunning(mk('cancelling')) === true, 'cancelling job');
  assert(cronJobRunning(mk('scheduled')) === false && cronJobRunning(mk('paused')) === false,
    'non-running job');
  ok('action/delete/save texts');
}

// 5. 运行历史解析
{
  const bare = parseCronRunHistory(JSON.stringify([
    { id: 'r1', status: 'ok', started_at: 1800000000, title: '  巡检\n完成  ', preview: ' 输出 第一行\n第二行  ' },
    { run_id: 'r2', state: 'error', started_at: '2026-12-29T09:00:00Z', error: 'timeout' },
    { status: 'failed', finished_at: 1800000100, summary: '摘要', output: '完整输出' },
    { status: 'cancelled', started_at: 1800000200000, output: 'x'.repeat(400) },
    null, 3, 'bad'
  ]));
  assert(bare.length === 4, 'bare runs parsed: ' + bare.length.toString());
  assert(bare[0].id === 'r1' && bare[0].status === 'ok' && bare[0].startedAt === 1800000000000, 'run 0 fields');
  assert(bare[0].summary === '巡检 完成', 'summary whitespace collapsed: ' + bare[0].summary);
  assert(bare[0].output === '输出 第一行 第二行', 'output whitespace collapsed');
  assert(bare[1].id === 'r2' && bare[1].status === 'error' && bare[1].startedAt > 0, 'run 1 state + iso');
  assert(bare[1].output === 'timeout', 'error fallback output');
  assert(bare[2].id === 'run_2' && bare[2].startedAt === 1800000100000, 'run id fallback + finished_at time');
  assert(bare[2].summary === '摘要' && bare[2].output === '完整输出', 'summary + output fields');
  assert(bare[3].output.length === 300, 'output clipped 300');
  assert(cronRunTitle(bare[2]) === '摘要' && cronRunTitle(bare[1]) === '运行记录', 'run title fallback');

  const wrapped = parseCronRunHistory(JSON.stringify({ runs: [{ id: 'a', status: 'success', summary: 's' }] }));
  assert(wrapped.length === 1 && wrapped[0].id === 'a' && wrapped[0].summary === 's', 'wrapped runs');
  const hist = parseCronRunHistory(JSON.stringify({ history: [{ id: 'h', status: 'pending' }] }));
  assert(hist.length === 1 && hist[0].status === 'pending', 'history wrapper');
  assert(parseCronRunHistory('[]').length === 0 && parseCronRunHistory('bad').length === 0, 'empty/invalid');
  assert(parseCronRunHistory('{"runs":[]}').length === 0, 'empty runs wrapper');

  const longSummary = parseCronRunHistory(JSON.stringify([{ id: 'x', summary: 's'.repeat(200) }]));
  assert(longSummary[0].summary.length === 140, 'summary clipped 140');

  assert(cronRunStatusLabel('ok') === '成功' && cronRunStatusLabel('COMPLETED') === '成功', 'status success');
  assert(cronRunStatusLabel('running') === '运行中' && cronRunStatusLabel('pending') === '等待中', 'status active');
  assert(cronRunStatusLabel('failed') === '失败' && cronRunStatusLabel('timeout') === '失败', 'status fail');
  assert(cronRunStatusLabel('cancelled') === '已取消' && cronRunStatusLabel('canceled') === '已取消', 'status cancel');
  assert(cronRunStatusLabel('') === '未知' && cronRunStatusLabel('weird') === 'weird', 'status fallback');
  assert(cronRunIsError('failed') && cronRunIsError('TIMEOUT') && !cronRunIsError('cancelled') &&
    !cronRunIsError('ok'), 'run error detection');
  ok('run history parsing');
}
`;

const code = src + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m15-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
