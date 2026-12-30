// M10 纯逻辑测试：拼接纯 ArkTS 文件（无系统 Kit import），Node type stripping 执行。
// 覆盖：录音 60s 计时/状态/进度、data URL 拼接解析/base64 字节数/大小上限、
//       转写与朗读请求体、/api/audio/transcribe 与 /api/audio/speak 应答解析与中文错误映射、
//       朗读文本清洗（代码块/Markdown/≤4000 字/emoji 截断）、转写回填、临时文件命名。
// 用法：node tools/m10-logic-tests.mjs
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const ets = path.join(root, 'entry/src/main/ets');
const files = [
  path.join(ets, 'state/M10Logic.ets')
];
const outDir = path.join(root, 'entry/build/m10-logic-test');
const outFile = path.join(outDir, 'm10-logic-test.ts');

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
const BT: string = String.fromCharCode(96);
const FENCE: string = BT + BT + BT;
const TILDE: string = '~~~';

// 1. 录音计时 / 60s 上限 / 状态文案
{
  assert(formatClock(0) === '00:00', 'clock 0');
  assert(formatClock(999) === '00:00', 'clock <1s');
  assert(formatClock(1000) === '00:01', 'clock 1s');
  assert(formatClock(59000) === '00:59', 'clock 59s');
  assert(formatClock(60000) === '01:00', 'clock 60s');
  assert(formatClock(125000) === '02:05', 'clock 125s');
  assert(formatClock(-5) === '00:00', 'clock negative');
  assert(formatClock(Number.NaN) === '00:00', 'clock NaN');
  assert(clampElapsed(65000, RECORD_MAX_MS) === 60000, 'clamp max');
  assert(clampElapsed(1234.9, RECORD_MAX_MS) === 1234, 'clamp floor');
  assert(clampElapsed(-1, RECORD_MAX_MS) === 0, 'clamp negative');
  assert(shouldAutoStop(59999) === false, 'not auto stop before 60s');
  assert(shouldAutoStop(60000) === true, 'auto stop at 60s');
  assert(shouldAutoStop(90000, RECORD_MAX_MS) === true, 'auto stop beyond');
  assert(shouldAutoStop(1000, 1000) === true, 'custom max');
  assert(recordProgress(30000) === 0.5, 'progress half');
  assert(recordProgress(70000) === 1, 'progress clamp 1');
  assert(recordProgress(-1) === 0, 'progress clamp 0');
  const recLabel: string = recordingStatusLabel(REC_PHASE_RECORDING, 12000);
  assert(recLabel.indexOf('00:12') >= 0 && recLabel.indexOf('01:00') >= 0, 'recording label');
  assert(recordingStatusLabel(REC_PHASE_REQUESTING, 0).indexOf('麦克风权限') >= 0, 'requesting label');
  assert(recordingStatusLabel(REC_PHASE_TRANSCRIBING, 0).indexOf('转写') >= 0, 'transcribing label');
  assert(recordingStatusLabel(REC_PHASE_IDLE, 0) === '', 'idle label empty');
  assert(micButtonLabel(REC_PHASE_IDLE) === '🎤', 'mic idle label');
  assert(micButtonLabel(REC_PHASE_RECORDING) === '停止', 'mic recording label');
  assert(micButtonLabel(REC_PHASE_TRANSCRIBING) === '转写中', 'mic transcribing label');
  assert(micButtonEnabled(REC_PHASE_IDLE) === true && micButtonEnabled(REC_PHASE_RECORDING) === true, 'mic enabled');
  assert(micButtonEnabled(REC_PHASE_REQUESTING) === false && micButtonEnabled(REC_PHASE_TRANSCRIBING) === false, 'mic disabled');
  assert(recordTooShortError(999) === RECORD_TOO_SHORT, 'too short 999ms');
  assert(recordTooShortError(1000) === '', '1s ok');
  assert(RECORD_MAX_MS === 60000 && RECORD_MIN_MS === 1000, 'record constants');
  ok('recording timer + 60s limit + labels');
}

// 2. data URL 拼接 / 解析 / base64 字节数
{
  assert(buildDataUrl('YWJj', 'audio/mp4') === 'data:audio/mp4;base64,YWJj', 'build data url');
  assert(buildDataUrl(' YW Jj ', 'Audio/MP4; charset=x') === 'data:audio/mp4;base64,YWJj', 'build normalize');
  assert(buildDataUrl('', '') === 'data:application/octet-stream;base64,', 'build fallback mime');
  assert(base64ByteLength('') === 0, 'b64 bytes empty');
  assert(base64ByteLength('YQ==') === 1, 'b64 bytes 1');
  assert(base64ByteLength('YWI=') === 2, 'b64 bytes 2');
  assert(base64ByteLength('YWJj') === 3, 'b64 bytes 3');
  assert(base64ByteLength('YWJjZA==') === 4, 'b64 bytes 4');
  assert(base64ByteLength('YW Jj') === 3, 'b64 bytes with space');

  const p1: any = parseAudioDataUrl('data:audio/mp3;base64,YWJj');
  assert(p1.ok === true && p1.mime === 'audio/mp3' && p1.base64 === 'YWJj' && p1.byteLength === 3, 'parse ok');
  const p2: any = parseAudioDataUrl('data:audio/wav;base64,YW\nJj');
  assert(p2.ok === true && p2.mime === 'audio/wav' && p2.base64 === 'YWJj', 'parse whitespace');
  const p3: any = parseAudioDataUrl('data:audio/mpeg;BASE64,YWJj');
  assert(p3.ok === true && p3.mime === 'audio/mpeg', 'parse uppercase base64 marker');
  const p4: any = parseAudioDataUrl('data:;base64,YWJj');
  assert(p4.ok === true && p4.mime === 'application/octet-stream', 'parse empty mime fallback');
  assert(parseAudioDataUrl('').ok === false, 'parse empty');
  assert(parseAudioDataUrl('http://x/a.mp3').error.indexOf('不是 data URL') >= 0, 'parse not data url');
  assert(parseAudioDataUrl('data:audio/mp3').error.indexOf('缺少数据段') >= 0, 'parse no comma');
  assert(parseAudioDataUrl('data:audio/mp3,YWJj').error.indexOf('缺少 base64') >= 0, 'parse no base64 marker');
  assert(parseAudioDataUrl('data:audio/mp3;base64,').error.indexOf('为空') >= 0, 'parse empty payload');
  assert(parseAudioDataUrl('data:audio/mp3;base64,YWJ').error.indexOf('有效的 base64') >= 0, 'parse bad length');
  assert(parseAudioDataUrl('data:audio/mp3;base64,YWJ@').error.indexOf('有效的 base64') >= 0, 'parse bad chars');
  const small: any = parseAudioDataUrl('data:audio/mp3;base64,YWJj', 10);
  assert(small.ok === false && small.error.indexOf('过大') >= 0, 'parse maxChars limit');
  const under: any = parseAudioDataUrl('data:audio/mp3;base64,YWJj', 100);
  assert(under.ok === true, 'parse within maxChars');
  ok('audio data url build/parse/base64');
}

// 3. 大小限制（录音文件字节 / data URL 上限）
{
  assert(validateAudioBytes(0) === RECORD_EMPTY_ERROR, 'bytes 0 empty');
  assert(validateAudioBytes(-5) === RECORD_EMPTY_ERROR, 'bytes negative empty');
  assert(validateAudioBytes(1) === '', 'bytes 1 ok');
  assert(validateAudioBytes(RECORD_MAX_BYTES) === '', 'bytes at max ok');
  assert(validateAudioBytes(RECORD_MAX_BYTES + 1).indexOf('过大') >= 0, 'bytes over max');
  assert(validateAudioBytes(101, 100).indexOf('过大') >= 0, 'bytes custom max');
  assert(RECORD_MAX_BYTES === 5 * 1024 * 1024, 'record max bytes 5MB');
  assert(TRANSCRIBE_DATA_URL_MAX === 8 * 1024 * 1024 && TTS_DATA_URL_MAX === 8 * 1024 * 1024, 'data url max 8MB');
  const longPayload: string = 'A'.repeat(200);
  const longUrl: string = 'data:audio/mp4;base64,' + longPayload;
  assert(parseAudioDataUrl(longUrl, TRANSCRIBE_DATA_URL_MAX).ok === true, 'long transcribe url under limit');
  const overUrl: string = 'data:audio/mp4;base64,' + 'A'.repeat(120);
  assert(parseAudioDataUrl(overUrl, 100).ok === false, 'transcribe url over limit');
  assert(TTS_MAX_CHARS === 4000, 'tts max 4000');
  ok('size limits');
}

// 4. 请求体构造
{
  const bodyText: string = buildTranscribeBody('data:audio/mp4;base64,YWJj', '');
  const b1: any = JSON.parse(bodyText);
  assert(b1.data_url === 'data:audio/mp4;base64,YWJj' && b1.mime_type === 'audio/mp4', 'transcribe body defaults');
  const weird: string = 'data:audio/mp4;base64,YWJj?x="1"&y=2';
  const b2: any = JSON.parse(buildTranscribeBody(weird, 'audio/wav; charset=utf-8'));
  assert(b2.data_url === weird && b2.mime_type === 'audio/wav', 'transcribe body json escape + mime normalize');
  const b3: any = JSON.parse(buildSpeakBody('  请帮我总结  '));
  assert(b3.text === '请帮我总结', 'speak body trim');
  assert(buildSpeakBody('  ').indexOf('"text":""') >= 0, 'speak body empty');
  const fenced: string = '开头' + FENCE + 'js\nconst a = 1;\n' + FENCE + '结尾';
  const b4: any = JSON.parse(buildSpeakBody(fenced));
  assert(b4.text.indexOf('const a') < 0 && b4.text.indexOf('开头') >= 0 && b4.text.indexOf('结尾') >= 0, 'speak body strips code');
  const b5: any = JSON.parse(buildSpeakBody('字'.repeat(5000)));
  assert(b5.text.length === 4000, 'speak body capped 4000');
  ok('request bodies');
}

// 5. 应答解析与中文错误映射
{
  const t1: any = parseTranscribeResponse(200, '{"transcript":"  你好世界  "}');
  assert(t1.ok === true && t1.transcript === '你好世界' && t1.error === '', 'transcribe ok trim');
  const t2: any = parseTranscribeResponse(200, '{"transcript":""}');
  assert(t2.ok === true && t2.transcript === '', 'transcribe empty transcript ok');
  assert(parseTranscribeResponse(200, '{"transcript":123}').error.indexOf('transcript') >= 0, 'transcribe wrong type');
  assert(parseTranscribeResponse(200, 'not json').error.indexOf('非 JSON') >= 0, 'transcribe non json');
  assert(parseTranscribeResponse(200, '[]').error.indexOf('非 JSON') >= 0, 'transcribe array body');
  assert(parseTranscribeResponse(200, '').ok === false, 'transcribe empty body');
  assert(parseTranscribeResponse(401, '{}').error.indexOf('登录已失效') >= 0 &&
    parseTranscribeResponse(401, '{}').error.indexOf('HTTP 401') >= 0, 'transcribe 401');
  assert(parseTranscribeResponse(403, '{"error":"forbidden"}').error.indexOf('没有权限') >= 0, 'transcribe 403');
  assert(parseTranscribeResponse(404, '{}').error.indexOf('未启用语音转写') >= 0, 'transcribe 404');
  assert(parseTranscribeResponse(413, '{}').error.indexOf('录音文件过大') >= 0, 'transcribe 413');
  assert(parseTranscribeResponse(415, '{}').error.indexOf('不支持该音频格式') >= 0, 'transcribe 415');
  assert(parseTranscribeResponse(429, '{}').error.indexOf('过于频繁') >= 0, 'transcribe 429');
  assert(parseTranscribeResponse(500, '{}').error.indexOf('出错') >= 0, 'transcribe 500');
  assert(parseTranscribeResponse(502, '{}').error.indexOf('网关未运行') >= 0, 'transcribe 502');
  assert(parseTranscribeResponse(503, '{}').error.indexOf('暂时不可用') >= 0, 'transcribe 503');
  assert(parseTranscribeResponse(400, '{"detail":"bad audio"}').error.indexOf('转写请求无效') >= 0 &&
    parseTranscribeResponse(400, '{"detail":"bad audio"}').error.indexOf('bad audio') >= 0, 'transcribe 400 detail');
  assert(parseTranscribeResponse(422, '{"detail":"x"}').error.indexOf('转写请求无效') >= 0, 'transcribe 422');
  assert(parseTranscribeResponse(418, '{}').error.indexOf('语音转写失败') >= 0, 'transcribe unknown status');
  const longDetail: string = parseTranscribeResponse(400, JSON.stringify({ detail: 'x'.repeat(300) })).error;
  assert(longDetail.indexOf('x'.repeat(121)) < 0, 'transcribe detail truncated');
  assert(transcribeErrorMessage(400, '<html>oops</html>').indexOf('html') < 0, 'transcribe ignores html detail');

  const s1: any = parseSpeakResponse(200, JSON.stringify({ data_url: 'data:audio/mpeg;base64,YWJj' }));
  assert(s1.ok === true && s1.mime === 'audio/mpeg' && s1.byteLength === 3 &&
    s1.dataUrl === 'data:audio/mpeg;base64,YWJj', 'speak ok');
  assert(parseSpeakResponse(200, '{}').error === TTS_NO_AUDIO_ERROR, 'speak missing data_url');
  assert(parseSpeakResponse(200, '{"data_url":""}').error === TTS_NO_AUDIO_ERROR, 'speak empty data_url');
  assert(parseSpeakResponse(200, '{"data_url":123}').error === TTS_NO_AUDIO_ERROR, 'speak wrong type');
  assert(parseSpeakResponse(200, 'not json').error.indexOf('非 JSON') >= 0, 'speak non json');
  const sBad: any = parseSpeakResponse(200, JSON.stringify({ data_url: 'data:audio/mpeg,YWJj' }));
  assert(sBad.ok === false && sBad.error.indexOf('语音数据无效') >= 0, 'speak invalid data url');
  const sBig: any = parseSpeakResponse(200, JSON.stringify({ data_url: 'data:audio/mpeg;base64,' + 'A'.repeat(TTS_DATA_URL_MAX) }));
  assert(sBig.ok === false && sBig.error.indexOf('过大') >= 0, 'speak data url over limit');
  assert(parseSpeakResponse(401, '{}').error.indexOf('登录已失效') >= 0, 'speak 401');
  assert(parseSpeakResponse(404, '{}').error.indexOf('未启用语音朗读') >= 0, 'speak 404');
  assert(parseSpeakResponse(413, '{}').error.indexOf('文本过长') >= 0, 'speak 413');
  assert(parseSpeakResponse(429, '{}').error.indexOf('过于频繁') >= 0, 'speak 429');
  assert(parseSpeakResponse(502, '{}').error.indexOf('网关未运行') >= 0, 'speak 502');
  assert(parseSpeakResponse(503, '{}').error.indexOf('暂时不可用') >= 0, 'speak 503');
  assert(parseSpeakResponse(400, '{"error":"empty"}').error.indexOf('empty') >= 0, 'speak error field detail');
  ok('response parsing + error mapping');
}

// 6. 朗读文本清洗（代码块 / Markdown / 4000 字 / emoji）
{
  assert(cleanTtsText('') === '', 'clean empty');
  const fenced: string = '先看代码：\n' + FENCE + 'js\nconst a = 1;\nconsole.log(a);\n' + FENCE + '\n然后继续。';
  const c1: string = cleanTtsText(fenced);
  assert(c1.indexOf('const a') < 0 && c1.indexOf('console') < 0, 'clean removes fenced code');
  assert(c1.indexOf('先看代码') >= 0 && c1.indexOf('然后继续') >= 0, 'clean keeps surrounding');
  const tilde: string = '开头\n' + TILDE + '\nsecret\n' + TILDE + '\n公开';
  const c2: string = cleanTtsText(tilde);
  assert(c2.indexOf('secret') < 0 && c2.indexOf('公开') >= 0, 'clean removes tilde fence');
  const unclosed: string = '开头\n' + FENCE + 'python\nprint(1)';
  const c3: string = cleanTtsText(unclosed);
  assert(c3.indexOf('print') < 0 && c3.indexOf('开头') >= 0, 'clean removes unclosed fence');
  assert(cleanTtsText('运行 ' + BT + 'npm install' + BT + ' 即可') === '运行 npm install 即可', 'clean inline code keeps text');
  const links: string = cleanTtsText('见 [文档](https://x.cn/a) 和 ![图](http://x/y.png)');
  assert(links.indexOf('https') < 0 && links.indexOf('文档') >= 0 && links.indexOf('图') >= 0, 'clean links/images');
  const md: string = cleanTtsText('# 标题\n> 引用\n**重点** __加粗__');
  assert(md.indexOf('#') < 0 && md.indexOf('>') < 0 && md.indexOf('**') < 0 && md.indexOf('__') < 0, 'clean markdown marks');
  assert(md.indexOf('标题') >= 0 && md.indexOf('引用') >= 0 && md.indexOf('重点') >= 0 && md.indexOf('加粗') >= 0, 'clean markdown text kept');
  assert(cleanTtsText('a\t\tb   c\n\n\n\nd') === 'a b c\n\nd', 'clean whitespace collapse');
  assert(cleanTtsText(FENCE + 'only code' + FENCE) === '', 'clean only code -> empty');
  assert(ttsTextForRequest(FENCE + 'only code' + FENCE) === '', 'tts request only code -> empty');
  assert(cleanTtsText('\r\n甲\r\n乙\r\n') === '甲\n乙', 'clean CRLF');
  assert(truncateChars('abc', 2) === 'ab', 'truncate basic');
  assert(truncateChars('abc', 10) === 'abc', 'truncate under');
  assert(truncateChars('abc', 0) === '', 'truncate 0');
  const emoji: string = 'a' + String.fromCodePoint(0x1F600) + 'b';
  assert(emoji.length === 4, 'emoji length 4');
  const cut: string = truncateChars(emoji, 2);
  assert(cut === 'a', 'truncate avoids lone high surrogate');
  const c4: string = truncateChars('字'.repeat(10), 5);
  assert(c4.length === 5, 'truncate cjk');
  assert(ttsTextForRequest('字'.repeat(5000)).length === 4000, 'tts request capped 4000');
  ok('tts text clean + truncate');
}

// 7. 转写回填输入框
{
  assert(appendTranscript('', '你好') === '你好', 'append to empty');
  assert(appendTranscript('请帮我', '总结合同') === '请帮我 总结合同', 'append with space');
  assert(appendTranscript('请帮我 ', '总结') === '请帮我 总结', 'append after space');
  assert(appendTranscript('请帮我\n', '总结') === '请帮我\n总结', 'append after newline');
  assert(appendTranscript('请帮我', '，谢谢') === '请帮我，谢谢', 'append closing punctuation');
  assert(appendTranscript('请帮我，', '谢谢') === '请帮我，谢谢', 'append after comma');
  assert(appendTranscript('请帮我。', '谢谢') === '请帮我。谢谢', 'append after period');
  assert(appendTranscript('原文', '  ') === '原文', 'append blank keeps input');
  assert(appendTranscript('', '  ') === '', 'append blank to empty');
  assert(appendTranscript('原文', '  新内容  ') === '原文 新内容', 'append trims transcript');
  ok('transcript append');
}

// 8. 临时音频文件名 / 扩展名
{
  assert(audioFileExtension('audio/mpeg') === 'mp3', 'ext mp3');
  assert(audioFileExtension('audio/mp3') === 'mp3', 'ext mp3 alt');
  assert(audioFileExtension('audio/wav') === 'wav' && audioFileExtension('audio/x-wav') === 'wav', 'ext wav');
  assert(audioFileExtension('audio/mp4') === 'm4a' && audioFileExtension('AUDIO/MP4; charset=x') === 'm4a', 'ext m4a');
  assert(audioFileExtension('audio/ogg') === 'ogg' && audioFileExtension('audio/aac') === 'aac', 'ext ogg/aac');
  assert(audioFileExtension('audio/webm') === 'webm' && audioFileExtension('audio/flac') === 'flac', 'ext webm/flac');
  assert(audioFileExtension('') === 'bin' && audioFileExtension('audio/unknown') === 'bin', 'ext fallback');
  assert(audioCacheName('rec', 1700000000123, 'audio/mp4') === 'm10_rec_1700000000123.m4a', 'cache name rec');
  assert(audioCacheName('tts', -1, 'audio/mpeg') === 'm10_tts_0.mp3', 'cache name clamp stamp');
  assert(audioCacheName('tts', Number.NaN, 'audio/x-wav') === 'm10_tts_0.wav', 'cache name NaN stamp');
  ok('audio file naming');
}
`;

const code = bundle + tests + '\nconsole.log("ALL PASSED: " + passed.toString() + " groups");\n';
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(outFile, code, 'utf8');
const res = spawnSync(process.execPath, [outFile], { stdio: 'inherit' });
if (res.status !== 0) {
  console.error('m10-logic-test failed exit=' + res.status);
  process.exit(res.status || 1);
}
