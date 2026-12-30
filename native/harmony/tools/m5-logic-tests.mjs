// M5 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：cron 5/6 段校验、任务/运行记录解析、profile 解析、skills 解析/搜索/排序/启停、
//       路径与请求体、session.create 参数、__new__ 草稿迁移决策。
// 用法：node tools/m5-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'state/M5Logic.ets'),
  path.join(ets, 'state/DraftStore.ets')
];
const outDir = path.join(root, 'entry/build/m5-logic-test');
const outFile = path.join(outDir, 'm5-logic-test.ts');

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

// 1. cron 校验：5/6 段、范围、步长、名称、L/W
{
  assert(isValidCron('0 9 * * *'), 'daily 5-field');
  assert(isValidCron('  0 9 * * *  '), 'trim ok');
  assert(isValidCron('*/15 * * * *'), 'step');
  assert(isValidCron('0 9 * * 1-5'), 'weekday range');
  assert(isValidCron('0 0 1 JAN *'), 'month name');
  assert(isValidCron('0 0 * * MON-FRI'), 'weekday names range');
  assert(isValidCron('0 9 * * 7'), 'sunday 7 allowed');
  assert(isValidCron('0 0 L * *'), 'dom L');
  assert(isValidCron('0 0 LW * *'), 'dom LW');
  assert(isValidCron('0 0 L-3 * *'), 'dom L-n');
  assert(isValidCron('0 0 15W * *'), 'dom nW');
  assert(isValidCron('0 0 * * 5L'), 'dow nL');
  assert(isValidCron('30 0 9 * * *'), '6-field with seconds');
  assert(isValidCron('0/10 0 9 1-15 JAN-MAR MON-FRI'), 'complex 6-field');
  ok('cron validator valid expressions');
}
{
  assert(!isValidCron(''), 'empty rejected');
  assert(!isValidCron('   '), 'blank rejected');
  assert(!isValidCron('0 9 * *'), '4 segments rejected');
  assert(!isValidCron('0 0 9 * * * 2027'), '7 segments rejected');
  assert(!isValidCron('60 9 * * *'), 'minute out of range');
  assert(!isValidCron('0 24 * * *'), 'hour out of range');
  assert(!isValidCron('0 9 0 * *'), 'dom out of range');
  assert(!isValidCron('0 9 * 13 *'), 'month out of range');
  assert(!isValidCron('0 9 * * 8'), 'dow out of range');
  assert(!isValidCron('0 9 * * ?'), 'question mark rejected');
  assert(!isValidCron('0 9 * * 1#2'), 'hash rejected');
  assert(!isValidCron('*/0 * * * *'), 'zero step rejected');
  assert(!isValidCron('*/61 * * * *'), 'step > span rejected');
  assert(!isValidCron('0 9 * * 5-1'), 'reversed range rejected');
  assert(!isValidCron('0 9 * * 2027'), 'year in 6th field rejected');
  assert(!isValidCron('a 9 * * *'), 'bad token rejected');
  assert(!isValidCron('0 0 0 9 * * *'), 'too many segments');
  ok('cron validator invalid expressions');
}

// 2. cron 任务解析：裸数组 / {jobs} / id 兼容 / schedule 对象 / 默认值
{
  const bare = parseCronJobs(JSON.stringify([
    { id: 'job_1', name: '每日巡检', schedule: '0 9 * * *', prompt: '检查合同', enabled: true },
    { job_id: 'job_2', name: '', schedule: { expr: '30 8 * * 1' }, prompt: '周报', enabled: false }
  ]));
  assert(bare.length === 2, 'bare array parsed');
  assert(bare[0].id === 'job_1' && bare[0].name === '每日巡检' && bare[0].schedule === '0 9 * * *', 'first job fields');
  assert(bare[0].enabled === true && bare[0].paused === false, 'enabled job state');
  assert(bare[1].id === 'job_2', 'job_id fallback');
  assert(bare[1].name === '未命名任务', 'default name');
  assert(bare[1].schedule === '30 8 * * 1', 'schedule object expr');
  assert(bare[1].enabled === false && bare[1].paused === true, 'disabled is paused');
  const wrapped = parseCronJobs(JSON.stringify({
    jobs: [{ id: 'j3', name: '包装', schedule: { expression: '0 0 * * *' }, state: 'paused' }]
  }));
  assert(wrapped.length === 1 && wrapped[0].id === 'j3' && wrapped[0].schedule === '0 0 * * *', 'wrapped jobs');
  assert(wrapped[0].paused === true, 'state paused -> paused');
  const withExtra = parseCronJobs(JSON.stringify([{
    id: 'j4', name: '跑', schedule: '0 9 * * *', enabled: true,
    next_run_at: 1800000000, last_status: 'ok', state: 'scheduled'
  }]));
  assert(withExtra[0].nextRunAt === 1800000000000, 'seconds next_run_at normalized to ms');
  assert(withExtra[0].lastStatus === 'ok', 'last_status');
  assert(parseCronJobs('not-json').length === 0, 'bad json empty');
  assert(parseCronJobs('{}').length === 0, 'no jobs key empty');
  assert(parseCronJobs('[{"name":"no id"},null,3]').length === 0, 'missing id skipped');
  ok('cron jobs parse');
}

// 3. cron 运行记录解析 + 状态 + 失败检测
{
  const a = parseCronRuns(JSON.stringify([
    { job_id: 'job_1', started_at: 1800000000, status: 'ok', summary: '完成' },
    { id: 'r2', status: 'error', error: 'timeout', started_at: '2026-12-29T09:00:00Z' }
  ]));
  assert(a.length === 2, 'bare runs parsed');
  assert(a[0].id === 'run_0' && a[0].status === 'ok' && a[0].title === '完成', 'run fields');
  assert(a[0].startedAt === 1800000000000, 'run seconds -> ms');
  assert(a[1].id === 'r2' && a[1].preview === 'timeout', 'run error preview');
  assert(a[1].startedAt > 0, 'iso time parsed');
  const b = parseCronRuns(JSON.stringify({ runs: [{ job_id: 'job_1', status: 'ok' }] }));
  assert(b.length === 1 && b[0].status === 'ok', 'wrapped runs');
  assert(parseCronRuns('[]').length === 0 && parseCronRuns('x').length === 0, 'empty/invalid runs');

  const enabledJob = parseCronJobs(JSON.stringify([{ id: 'j1', name: 'A', schedule: '0 9 * * *', enabled: true }]))[0];
  const pausedJob = parseCronJobs(JSON.stringify([{ id: 'j2', name: 'B', schedule: '0 9 * * *', enabled: false }]))[0];
  const runningJob = parseCronJobs(JSON.stringify([{ id: 'j3', name: 'C', schedule: '0 9 * * *', state: 'running' }]))[0];
  const st1 = cronJobState(enabledJob);
  const st2 = cronJobState(pausedJob);
  const st3 = cronJobState(runningJob);
  assert(st1.label === '已启用' && st1.paused === false, 'enabled label');
  assert(st2.label === '已暂停' && st2.paused === true, 'paused label');
  assert(st3.label === '运行中' && st3.paused === false, 'running label');
  assert(cronStatusFailed('error') && cronStatusFailed('timeout') && cronStatusFailed('FAILED'), 'failed statuses');
  assert(!cronStatusFailed('ok') && !cronStatusFailed(''), 'ok status');
  ok('cron runs + state labels');
}

// 4. cron 路径/请求体 + session.create 参数
{
  assert(buildCronJobsPath() === '/api/cron/jobs', 'cron jobs path');
  assert(cronJobPath('job a/b') === '/api/cron/jobs/job%20a%2Fb', 'cron job path encoded');
  assert(cronActionPath('job_1', 'pause') === '/api/cron/jobs/job_1/pause', 'pause path');
  assert(cronActionPath('job_1', 'resume') === '/api/cron/jobs/job_1/resume', 'resume path');
  assert(cronActionPath('job_1', 'trigger') === '/api/cron/jobs/job_1/trigger', 'trigger path');
  assert(cronRunsPath('job_1') === '/api/cron/jobs/job_1/runs?limit=20', 'runs path limit=20');
  const body = JSON.parse(buildCronCreateBody('  巡检  ', ' 0 9 * * * ', ' 检查 '));
  assert(body.name === '巡检' && body.schedule === '0 9 * * *' && body.prompt === '检查', 'create body trimmed');
  assert(Object.keys(body).length === 3, 'create body keys');
  assert(profileOrDefault('') === 'default' && profileOrDefault('  work ') === 'work', 'profile normalize');
  const sc = buildSessionCreateParams('  team ');
  assert(sc.source === 'tool' && sc.profile === 'team', 'session.create params');
  assert(Object.keys(sc).length === 2, 'session.create params shape');
  ok('cron paths/body + session.create params');
}

// 5. profiles 解析：{profiles} / 裸数组 / 默认值
{
  const p1 = parseProfiles(JSON.stringify({
    profiles: [
      { name: 'default', display_name: '默认', is_default: true, gateway_running: true },
      { name: 'work', display_name: '', is_default: false, gateway_running: false }
    ]
  }));
  assert(p1.length === 2, 'profiles wrapped parsed');
  assert(p1[0].name === 'default' && p1[0].displayName === '默认' && p1[0].isDefault === true &&
    p1[0].gatewayRunning === true, 'profile fields');
  assert(p1[1].displayName === 'work', 'display_name falls back to name');
  const p2 = parseProfiles(JSON.stringify([{ name: 'solo' }]));
  assert(p2.length === 1 && p2[0].name === 'solo' && p2[0].isDefault === false &&
    p2[0].gatewayRunning === false, 'bare profiles + defaults');
  assert(parseProfiles('[]').length === 0 && parseProfiles('bad').length === 0, 'empty profiles');
  assert(parseProfiles(JSON.stringify([{ name: '  ' }, { display_name: 'x' }])).length === 0, 'empty name skipped');
  ok('profiles parse');
}

// 6. skills 解析 + 搜索
{
  const list = parseSkills(JSON.stringify([
    { name: 'alpha', description: '合同 审查', category: 'legal', enabled: true, usage: 5, provenance: 'hub' },
    { name: 'beta', description: '写作助手', category: 'writing', enabled: false, usage: 10 },
    { name: 'gamma', description: 'Legal 检索', category: 'search', enabled: true }
  ]));
  assert(list.length === 3, 'skills bare array');
  assert(list[0].name === 'alpha' && list[0].enabled === true && list[0].usage === 5, 'skill fields');
  assert(list[1].enabled === false && list[1].usage === 10, 'disabled skill');
  assert(list[2].usage === 0 && list[2].provenance === '', 'defaults');
  assert(filterSkills(list, 'legal').length === 2, 'filter by category/desc case-insensitive');
  assert(filterSkills(list, '合同').length === 1 && filterSkills(list, '合同')[0].name === 'alpha', 'filter chinese');
  assert(filterSkills(list, '  ').length === 3, 'blank query all');
  assert(filterSkills(list, 'nope').length === 0, 'no match');
  assert(parseSkills('[]').length === 0 && parseSkills('bad').length === 0, 'empty skills');
  assert(parseSkills(JSON.stringify([{ name: 'x' }, 2])).length === 1 && parseSkills('[{"name":"x"}]')[0].enabled === false,
    'missing enabled false');
  ok('skills parse + filter');
}

// 7. skills 排序 / 启停本地更新 / 计数
{
  const list = parseSkills(JSON.stringify([
    { name: 'zeta', enabled: true, usage: 1 },
    { name: 'alpha', enabled: true, usage: 3 },
    { name: 'off', enabled: false, usage: 99 },
    { name: 'alpha2', enabled: true, usage: 3 }
  ]));
  const sorted = sortSkills(list);
  assert(sorted[0].name === 'alpha' && sorted[1].name === 'alpha2' && sorted[2].name === 'zeta', 'enabled first then usage desc then name');
  assert(sorted[3].name === 'off', 'disabled last');
  assert(list[0].name === 'zeta', 'sort does not mutate input order');
  const toggled = applySkillToggle(list, 'off', true);
  assert(toggled[2].enabled === true && toggled[0].enabled === true, 'toggle applies');
  const rolled = applySkillToggle(toggled, 'off', false);
  assert(rolled[2].enabled === false && rolled[0].enabled === true, 'toggle rollback');
  assert(enabledSkillCount(list) === 3 && enabledSkillCount([]) === 0, 'enabled count');
  ok('skills sort + toggle');
}

// 8. skills 路径/body + apiErrorDetail
{
  assert(buildSkillsContentPath('my skill/中') === '/api/skills/content?name=my%20skill%2F%E4%B8%AD', 'content path encoded');
  const tb = JSON.parse(buildSkillToggleBody('alpha', false));
  assert(tb.name === 'alpha' && tb.enabled === false && Object.keys(tb).length === 2, 'toggle body');
  assert(apiErrorDetail(JSON.stringify({ detail: '任务不存在' })) === '任务不存在', 'detail string');
  assert(apiErrorDetail(JSON.stringify({ error: 'bad_request', detail: { x: 1 } })) === '{"x":1}', 'detail object');
  assert(apiErrorDetail(JSON.stringify({ error: 'rpc_not_allowed' })) === 'rpc_not_allowed', 'error fallback');
  assert(apiErrorDetail('not-json') === '' && apiErrorDetail('') === '', 'bad body empty');
  const long = apiErrorDetail(JSON.stringify({ detail: 'x'.repeat(200) }));
  assert(long.length === 140, 'detail truncated 140');
  ok('skills paths/body + error detail');
}

// 9. 新会话草稿迁移决策 + 既有草稿工具
{
  const created = planNewSessionDraftMove('分享内容', '', true);
  assert(created.write === true && created.clearNew === true && created.text === '分享内容', 'migrate content');
  const notCreated = planNewSessionDraftMove('分享内容', '', false);
  assert(notCreated.write === false && notCreated.clearNew === false && notCreated.text === '', 'failed create keeps new');
  const hasTarget = planNewSessionDraftMove('分享内容', '已有草稿', true);
  assert(hasTarget.write === false && hasTarget.clearNew === false, 'existing target not overwritten');
  const blankTarget = planNewSessionDraftMove('分享内容', '   ', true);
  assert(blankTarget.write === true && blankTarget.clearNew === true, 'whitespace target treated empty');
  const noNew = planNewSessionDraftMove('', '已有', true);
  assert(noNew.write === false && noNew.clearNew === false, 'empty new no-op');
  assert(NEW_SESSION_DRAFT_SID === '__new__', 'new draft slot name');
  assert(draftStorageKey('h1', 'work', NEW_SESSION_DRAFT_SID) === 'ndraft_v1_h1:work:__new__', 'draft key scoped');
  assert(appendDraftText('旧', '新') === '旧\n\n新', 'appendDraftText preserved');
  assert(appendDraftText('旧\n', '新') === '旧\n\n新', 'appendDraftText trailing newline');
  assert(appendDraftText('旧', '') === '旧', 'appendDraftText empty addition');
  ok('draft migration plan + draft helpers');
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
