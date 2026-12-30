/**
 * M14 纯逻辑（不依赖系统 Kit，可被 tools/m14-logic-tests.mjs 用 Node type stripping 测试）：
 * - Git 写操作请求体：stage/unstage {path,file}、commit {path,message,push}、push {path}
 * - 路径映射、成功判定（HTTP 2xx 且 body ok===true）、detail/error 错误提取与中文兜底
 * - staged 切换、提交校验、成功/失败提示文案
 */

// ---------- 常量 ----------

export const GIT_ACTION_STAGE: string = 'stage';
export const GIT_ACTION_UNSTAGE: string = 'unstage';
export const GIT_ACTION_COMMIT: string = 'commit';
export const GIT_ACTION_PUSH: string = 'push';

export const GIT_ERR_EMPTY_MESSAGE: string = '请先填写提交说明';
export const GIT_ERR_NO_CHANGES: string = '没有可提交的改动';
export const GIT_ERR_NOT_OK: string = '后端未返回 ok';
export const GIT_ERR_OFFLINE: string = '连不上电脑';

export const GIT_WRITE_DETAIL_MAX: number = 200;

// ---------- 类型 ----------

export interface GitStageItem {
  path: string;
  status: string;
  staged: boolean;
  added: number;
  removed: number;
}

export interface GitWriteOutcome {
  ok: boolean;
  error: string;
}

interface GitFileBody {
  path: string;
  file: string;
}

interface GitCommitBody {
  path: string;
  message: string;
  push: boolean;
}

interface GitPathBody {
  path: string;
}

// ---------- 请求构造 ----------

export function gitWritePath(action: string): string {
  if (action === GIT_ACTION_STAGE) {
    return '/api/git/review/stage';
  }
  if (action === GIT_ACTION_UNSTAGE) {
    return '/api/git/review/unstage';
  }
  if (action === GIT_ACTION_COMMIT) {
    return '/api/git/review/commit';
  }
  if (action === GIT_ACTION_PUSH) {
    return '/api/git/review/push';
  }
  return '';
}

/** POST /api/git/review/{stage,unstage} body：{path, file}（path 去首尾空白） */
export function buildGitStageBody(path: string, file: string): string {
  const body: GitFileBody = { path: path.trim(), file: file };
  return JSON.stringify(body);
}

/** POST /api/git/review/commit body：{path, message, push}（message 去首尾空白） */
export function buildGitCommitBody(path: string, message: string, push: boolean): string {
  const body: GitCommitBody = { path: path.trim(), message: message.trim(), push: push === true };
  return JSON.stringify(body);
}

/** POST /api/git/review/push body：{path}（path 去首尾空白） */
export function buildGitPushBody(path: string): string {
  const body: GitPathBody = { path: path.trim() };
  return JSON.stringify(body);
}

// ---------- 错误 / 成功判定 ----------

export function clipGitText(text: string, max: number = GIT_WRITE_DETAIL_MAX): string {
  const limit: number = max > 0 ? max : GIT_WRITE_DETAIL_MAX;
  const s: string = text.trim();
  return s.length > limit ? s.substring(0, limit) : s;
}

function objectMessage(value: Object, max: number): string {
  if (!Array.isArray(value) && typeof value === 'object') {
    const rec: Record<string, Object> = value as Record<string, Object>;
    const m: Object | undefined = rec['message'];
    if (typeof m === 'string' && m.trim().length > 0) {
      return clipGitText(m, max);
    }
  }
  try {
    const s: string = JSON.stringify(value);
    if (s.length > 0 && s !== '{}' && s !== 'null') {
      return clipGitText(s, max);
    }
  } catch (err) {
    // ignore
  }
  return '';
}

/**
 * 提取服务端错误文案：detail（string / {message} / 其它 JSON）优先，其次 error，
 * 再其次 message；兼容非 JSON 与空 body。无错误字段返回空串。
 */
export function extractGitWriteDetail(raw: string, max: number = GIT_WRITE_DETAIL_MAX): string {
  if (typeof raw !== 'string' || raw.trim().length === 0) {
    return '';
  }
  let parsed: Object;
  try {
    parsed = JSON.parse(raw) as Object;
  } catch (err) {
    return '';
  }
  if (parsed === undefined || parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') {
    return '';
  }
  const rec: Record<string, Object> = parsed as Record<string, Object>;
  const detail: Object | undefined = rec['detail'];
  if (detail !== undefined && detail !== null) {
    if (typeof detail === 'string') {
      if (detail.trim().length > 0) {
        return clipGitText(detail, max);
      }
    } else {
      const text: string = objectMessage(detail, max);
      if (text.length > 0) {
        return text;
      }
    }
  }
  const error: Object | undefined = rec['error'];
  if (error !== undefined && error !== null) {
    if (typeof error === 'string') {
      if (error.trim().length > 0) {
        return clipGitText(error, max);
      }
    } else {
      const text: string = objectMessage(error, max);
      if (text.length > 0) {
        return text;
      }
    }
  }
  const msg: Object | undefined = rec['message'];
  if (typeof msg === 'string' && msg.trim().length > 0) {
    return clipGitText(msg, max);
  }
  return '';
}

function bodyOkTrue(raw: string): boolean {
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') {
      return false;
    }
    const rec: Record<string, Object> = parsed as Record<string, Object>;
    return rec['ok'] === true;
  } catch (err) {
    return false;
  }
}

/**
 * 写操作成功判定（与 Web 一致：HTTP 2xx 且响应体 ok===true 才算成功）：
 * - 未收到响应：连不上电脑
 * - HTTP 非 2xx：HTTP 状态码 +（有 detail/error 时）「：文案」
 * - HTTP 2xx 但 ok 不为 true：后端未返回 ok（有 detail/error 时附「：文案」）
 */
export function gitWriteOutcome(reached: boolean, status: number, body: string): GitWriteOutcome {
  if (!reached) {
    return { ok: false, error: GIT_ERR_OFFLINE };
  }
  const detail: string = extractGitWriteDetail(body);
  if (status >= 200 && status < 300) {
    if (bodyOkTrue(body)) {
      return { ok: true, error: '' };
    }
    return {
      ok: false,
      error: detail.length > 0 ? GIT_ERR_NOT_OK + '：' + detail : GIT_ERR_NOT_OK
    };
  }
  return {
    ok: false,
    error: detail.length > 0 ? 'HTTP ' + status.toString() + '：' + detail :
      'HTTP ' + status.toString()
  };
}

// ---------- staged 切换 / 校验 / 文案 ----------

/** 下一动作：未暂存 → stage；已暂存 → unstage */
export function nextStageAction(staged: boolean): string {
  return staged === true ? GIT_ACTION_UNSTAGE : GIT_ACTION_STAGE;
}

export function stageVerb(action: string): string {
  return action === GIT_ACTION_STAGE ? '暂存' : '取消暂存';
}

/** 返回新数组：仅匹配 path 的条目更新 staged，其余原样保留；不修改入参 */
export function applyStagedToggle(files: GitStageItem[], targetPath: string, staged: boolean): GitStageItem[] {
  const out: GitStageItem[] = [];
  for (let i = 0; i < files.length; i++) {
    const f: GitStageItem = files[i];
    if (f.path === targetPath) {
      const next: GitStageItem = {
        path: f.path,
        status: f.status,
        staged: staged === true,
        added: f.added,
        removed: f.removed
      };
      out.push(next);
    } else {
      out.push(f);
    }
  }
  return out;
}

/** 提交前校验：空提交说明优先，其次无改动；通过返回空串 */
export function commitValidationError(message: string, fileCount: number): string {
  const msg: string = typeof message === 'string' ? message.trim() : '';
  if (msg.length === 0) {
    return GIT_ERR_EMPTY_MESSAGE;
  }
  if (fileCount <= 0) {
    return GIT_ERR_NO_CHANGES;
  }
  return '';
}

export function gitBaseName(path: string): string {
  const parts: string[] = path.split(/[\\/]/);
  for (let i = parts.length - 1; i >= 0; i--) {
    if (parts[i].length > 0) {
      return parts[i];
    }
  }
  return path;
}

export function gitStageSuccessText(action: string, file: string): string {
  const name: string = gitBaseName(file);
  return (action === GIT_ACTION_STAGE ? '已暂存：' : '已取消暂存：') + name;
}

export function gitWriteSuccessText(action: string, push: boolean): string {
  if (action === GIT_ACTION_COMMIT) {
    return push === true ? '已提交并推送' : '已提交';
  }
  if (action === GIT_ACTION_PUSH) {
    return '已推送当前分支';
  }
  if (action === GIT_ACTION_STAGE) {
    return '已暂存';
  }
  if (action === GIT_ACTION_UNSTAGE) {
    return '已取消暂存';
  }
  return '操作成功';
}
