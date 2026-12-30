// M12 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node 26 type stripping 执行。
// 覆盖：commands.catalog 解析（categories[].pairs[] / pairs[]、数组/对象、去重、描述压缩、畸形容错）、
//       斜杠补全过滤（仅 "/" 开头无空白、大小写、最多 8 条）、输入拆分与本地命令分类、
//       commands.catalog/command.dispatch 参数与超时常量、
//       command.dispatch 结果分派（alias/prefill/send/skill/output/notice/exec/plugin/noop）、
//       未知/不支持回退判定与错误文案、本地 assistant 消息追加。
// 用法：node tools/m12-logic-tests.mjs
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
  path.join(ets, 'state/M12Logic.ets')
];
const outDir = path.join(root, 'entry/build/m12-logic-test');
const outFile = path.join(outDir, 'm12-logic-test.ts');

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

// 1. 目录解析：categories[].pairs[]（数组对 + 对象对）、去重、描述空白折叠与 60 字截断
{
  const res: Record<string, Object> = {
    categories: [
      { name: '会话', pairs: [['/new', '新建   对话'], ['/compress', '压缩上下文']] },
      { name: '其它', pairs: [{ name: '/help', description: '查看帮助' }, { name: '/new', desc: '重复' }, { name: '/x' }] }
    ],
    pairs: [['/ignored', '顶层不应使用']]
  };
  const list = parseCommandCatalog(res);
  assert(list.length === 4, 'catalog dedupe / malformed -> 4');
  assert(list[0].name === '/new' && list[0].desc === '新建 对话', 'array pair + desc normalize');
  assert(list[1].name === '/compress' && list[1].desc === '压缩上下文', 'array pair second');
  assert(list[2].name === '/help' && list[2].desc === '查看帮助', 'object pair description');
  assert(list[3].name === '/x' && list[3].desc === '', 'object pair without desc');
  assert(!list.some((c: SlashCommand) => c.name === '/ignored'), 'categories preferred over top pairs');

  const longDesc: string = 'a'.repeat(70);
  const cut = parseCommandCatalog({ pairs: [{ name: '/long', desc: longDesc }] });
  assert(cut.length === 1 && cut[0].desc.length === 60, 'desc sliced to 60');

  assert(parseCommandCatalog({ categories: [{ pairs: [['/a', 'A', 'extra']] }] })[0].name === '/a', 'array pair extra ignored');
  assert(parseCommandCatalog({ categories: 'bad', pairs: [['/only', 'fallback']] }).length === 1, 'bad categories falls back');
  assert(parseCommandCatalog({ categories: [{ pairs: [null, 1, {}, ['/n']] }] }).length === 1, 'malformed pairs skipped');
  assert(parseCommandCatalog(null).length === 0, 'null response -> empty');
  assert(parseCommandCatalog({}).length === 0, 'empty response -> empty');
  ok('catalog parse: categories/pairs/dedupe/desc');
}

// 2. 补全过滤：仅 "/" 开头且无空白；前缀大小写不敏感；最多 8 条；含前导 "/" 的 name 也可匹配
{
  const catalog: SlashCommand[] = [
    { name: '/new', desc: '新建' },
    { name: 'help', desc: '帮助' },
    { name: '/compress', desc: '压缩' },
    { name: '/compact', desc: '紧凑' },
    { name: '/cron', desc: '定时' }
  ];
  assert(slashFilterQuery('/') === '', 'query root empty');
  assert(slashFilterQuery('/cO') === 'co', 'query lowercase');
  assert(slashFilterQuery('//') === '/', 'query slash slash');
  assert(slashFilterQuery('') === null, 'empty no query');
  assert(slashFilterQuery('hi') === null, 'no leading slash');
  assert(slashFilterQuery('/co ') === null, 'space closes');
  assert(slashFilterQuery('/co mp') === null, 'space inside closes');
  assert(slashFilterQuery('/co\n') === null, 'newline closes');

  const all = filterSlashCommands(catalog, '/');
  assert(all.length === 5, 'root lists all');
  const c = filterSlashCommands(catalog, '/C');
  assert(c.length === 3 && c[0].name === '/compress' && c[1].name === '/compact' && c[2].name === '/cron', 'prefix case insensitive, bare name matches help?');
  const h = filterSlashCommands(catalog, '/he');
  assert(h.length === 1 && h[0].name === 'help', 'bare name matched with query');
  assert(filterSlashCommands(catalog, '/zzz').length === 0, 'no match');
  assert(filterSlashCommands(catalog, 'new').length === 0, 'not slash');
  assert(filterSlashCommands(catalog, '/new ').length === 0, 'picked with trailing space hides');
  assert(filterSlashCommands(catalog, '/new x').length === 0, 'arg hides');

  const many: SlashCommand[] = [];
  for (let i = 0; i < 12; i++) many.push({ name: '/c' + i.toString(), desc: 'd' + i.toString() });
  const limited = filterSlashCommands(many, '/c');
  assert(limited.length === 8, 'max 8 rows');
  assert(limited[7].name === '/c7', 'keeps first 8 in order');
  ok('slash filter: prefix/case/limit/whitespace');
}

// 3. 输入拆分 / 斜杠文本判定 / 本地命令分类
{
  assert(parseSlashInput('/new').matched === true && parseSlashInput('/new').name === 'new', 'parse /new');
  assert(parseSlashInput('/new').arg === '', '/new empty arg');
  const c = parseSlashInput('  /compress  聚焦 付款条款  ');
  assert(c.matched && c.name === 'compress' && c.arg === '聚焦 付款条款', 'parse arg trimmed');
  const multi = parseSlashInput('/cmd line1\nline2');
  assert(multi.matched && multi.name === 'cmd' && multi.arg === 'line1\nline2', 'parse multiline arg');
  assert(parseSlashInput('hello').matched === false, 'plain text not slash input');
  assert(parseSlashInput('/').matched === false, 'lone slash not matched');
  assert(parseSlashInput('/ new').matched === false, 'slash space not matched');

  assert(isSlashCommandText('/new') === true, 'slash text');
  assert(isSlashCommandText('  /compress x ') === true, 'slash text trimmed');
  assert(isSlashCommandText('/') === true, 'lone slash treated as slash text (fallback)');
  assert(isSlashCommandText('hello') === false, 'plain not slash text');
  assert(isSlashCommandText('/a\nb') === false, 'multiline not slash text');

  assert(classifySlashCommand('new') === 'new' && classifySlashCommand('/new') === 'new', 'classify new');
  assert(classifySlashCommand('stop') === 'stop', 'classify stop');
  assert(classifySlashCommand('/compress') === 'compress', 'classify compress');
  assert(classifySlashCommand('compact') === 'compress', 'classify compact');
  assert(classifySlashCommand('/help') === 'dispatch', 'classify other dispatch');
  assert(normalizeSlashName('help') === '/help' && normalizeSlashName(' /x ') === '/x' &&
    normalizeSlashName('') === '', 'normalize slash name');
  ok('slash input parse/classify');
}

// 4. RPC 参数与超时常量
{
  assert(CATALOG_RPC_TIMEOUT_MS === 12000, 'catalog timeout 12s');
  assert(DISPATCH_RPC_TIMEOUT_MS === 20000, 'dispatch timeout 20s');

  assert(JSON.stringify(buildCatalogParams('s_4f1c8a2b')) === '{"session_id":"s_4f1c8a2b"}', 'catalog params sid');
  assert(JSON.stringify(buildCatalogParams('  ')) === '{}', 'catalog params empty');

  const p = buildDispatchParams('help', '主题 A', 's_4f1c8a2b', 'default');
  assert(JSON.stringify(p) === '{"name":"/help","arg":"主题 A","session_id":"s_4f1c8a2b","profile":"default"}',
    'dispatch params full');
  const p2 = buildDispatchParams('/status', '', '', '');
  assert(JSON.stringify(p2) === '{"name":"/status","profile":"default"}', 'dispatch params defaults/omit');
  const p3 = buildDispatchParams('x', '  ', 's1', ' work ');
  assert(JSON.stringify(p3) === '{"name":"/x","session_id":"s1","profile":"work"}', 'dispatch params trim/profile');
  ok('catalog/dispatch params + timeouts');
}

// 5. command.dispatch 结果分派
{
  const alias = planCommandDispatch({ type: 'alias', target: 'compress' });
  assert(alias.kind === 'alias' && alias.target === '/compress', 'alias normalized');

  const pre = planCommandDispatch({ type: 'prefill', message: '/model gpt-5 ' });
  assert(pre.kind === 'prefill' && pre.text === '/model gpt-5 ', 'prefill text');

  const send = planCommandDispatch({ type: 'send', message: '你好' });
  assert(send.kind === 'send' && send.text === '你好', 'send type');

  const skill = planCommandDispatch({ type: 'skill', message: '执行技能参数' });
  assert(skill.kind === 'send' && skill.text === '执行技能参数', 'skill type -> send');

  const msgOnly = planCommandDispatch({ type: 'result', message: '普通消息' });
  assert(msgOnly.kind === 'send' && msgOnly.text === '普通消息', 'other type with message -> send');

  const outRes = planCommandDispatch({ type: 'exec', output: '输出文本', message: 'ignored' });
  assert(outRes.kind === 'output' && outRes.text === '输出文本', 'output preferred over message');

  const notice = planCommandDispatch({ type: 'plugin', notice: '插件提示' });
  assert(notice.kind === 'output' && notice.text === '插件提示', 'notice shown as output');

  const execMsg = planCommandDispatch({ type: 'exec', message: '无 output 的 exec' });
  assert(execMsg.kind === 'output' && execMsg.text === '无 output 的 exec', 'exec message -> output not send');

  const noticeType = planCommandDispatch({ type: 'notice', message: '通知内容' });
  assert(noticeType.kind === 'output' && noticeType.text === '通知内容', 'notice type output');
  const noticeField = planCommandDispatch({ type: 'notice', notice: '提示字段' });
  assert(noticeField.kind === 'output' && noticeField.text === '提示字段', 'notice field output');

  const unsupported = planCommandDispatch({ type: 'exec' });
  assert(unsupported.kind === 'unsupported' && unsupported.text === DISPATCH_UNSUPPORTED_TEXT, 'exec empty unsupported');

  const unsupported2 = planCommandDispatch({ type: 'plugin' });
  assert(unsupported2.kind === 'unsupported', 'plugin empty unsupported');

  assert(planCommandDispatch({ type: 'alias' }).kind === 'noop', 'alias without target noop');
  assert(planCommandDispatch({ type: 'prefill' }).kind === 'noop', 'prefill without message noop');
  assert(planCommandDispatch({ type: 'send' }).kind === 'noop', 'send without message noop');
  assert(planCommandDispatch({}).kind === 'noop', 'empty result noop');
  assert(planCommandDispatch(null).kind === 'noop', 'null result noop');
  ok('dispatch result plan');
}

// 6. 回退判定与错误文案
{
  assert(isDispatchFallbackError(-32601, 'anything') === true, 'code -32601 fallback');
  assert(isDispatchFallbackError(0, 'method not found') === true, 'not found fallback');
  assert(isDispatchFallbackError(0, 'unknown command: /foo') === true, 'unknown fallback');
  assert(isDispatchFallbackError(0, 'invalid method') === true, 'invalid method fallback');
  assert(isDispatchFallbackError(0, 'rpc_not_allowed') === true, 'rpc_not_allowed fallback');
  assert(isDispatchFallbackError(-32602, 'invalid params') === false, 'invalid params not fallback');
  assert(isDispatchFallbackError(-32000, 'command failed') === false, 'generic error not fallback');

  assert(dispatchErrorMessage(0, '  timeout  ') === 'timeout', 'error message trimmed');
  assert(dispatchErrorMessage(0, '') === '命令执行失败', 'error default');
  assert(dispatchErrorMessage(-32000, '').includes('命令执行失败') &&
    dispatchErrorMessage(-32000, '').includes('-32000'), 'error default with code');
  ok('dispatch fallback + error text');
}

// 7. 本地 assistant 消息追加（ChatReducer）
{
  const empty = createEmptyChatState('s_1', '会话');
  const filled = applyOptimisticUserMessage(empty, 'sub_1', '你好');
  const next = appendLocalAssistantMessage(filled, '命令输出');
  assert(next.messages.length === 2, 'local assistant appended');
  const last = next.messages[1];
  assert(last.role === 'assistant' && last.text === '命令输出' && last.status === 'complete',
    'local assistant fields');
  assert(last.id.startsWith('local_'), 'local assistant id prefix');
  assert(filled.messages.length === 1, 'input state not mutated');
  assert(next.messages[0].text === '你好', 'existing messages preserved');
  ok('append local assistant message');
}
`;

const code = bundle + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m12-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
