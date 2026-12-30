/**
 * M6 附件上传（REST，仅走 HubHttp）：
 * - 首选 POST /api/chat/file-upload（multipart，16MB 上限，413 回退分块）
 * - >8MB 或 413 → /hub/uploads 分块（POST 建会话 → PUT 顺序分块 → POST complete；失败清理 DELETE）
 * - 运行期行为全部 UNVERIFIED（无真机）；纯逻辑见 state/M6Logic.ets 与 tools/m6-logic-tests.mjs
 */
import { http } from '@kit.NetworkKit';
import { HostEntry } from '../model/Models';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { apiErrorDetail } from './M5Logic';
import {
  buildFilesListPath,
  buildHubChunkPath,
  buildHubCompleteBody,
  buildHubUploadBody,
  buildHubUploadPath,
  buildStagedUploadPath,
  chunkSizeFor,
  parseFileListing,
  parseHubUploadSession,
  parseUploadResponse,
  shouldUseChunked,
  uploadFileName
} from './M6Logic';

export interface PickedUpload {
  name: string;
  mime: string;
  size: number;
  bytes: ArrayBuffer;
}

export interface UploadOutcome {
  ok: boolean;
  path: string;
  stagedUpload: string;
  error: string;
  expired: boolean;
}

interface UploadAttempt {
  /** ok | expired | chunk | missing | error */
  kind: string;
  path: string;
  stagedUpload: string;
  error: string;
}

const CHUNK_MAX_ATTEMPTS: number = 3;

function outcomeOk(path: string, stagedUpload: string): UploadOutcome {
  return { ok: true, path: path, stagedUpload: stagedUpload, error: '', expired: false };
}

function outcomeError(message: string): UploadOutcome {
  return { ok: false, path: '', stagedUpload: '', error: message, expired: false };
}

function outcomeExpired(): UploadOutcome {
  return { ok: false, path: '', stagedUpload: '', error: '登录已过期，请重新登录', expired: true };
}

function attemptOk(path: string, stagedUpload: string): UploadAttempt {
  return { kind: 'ok', path: path, stagedUpload: stagedUpload, error: '' };
}

function attemptError(message: string): UploadAttempt {
  return { kind: 'error', path: '', stagedUpload: '', error: message };
}

function attemptKind(kind: string, message: string): UploadAttempt {
  return { kind: kind, path: '', stagedUpload: '', error: message };
}

function statusError(prefix: string, res: HubResponse): string {
  const detail: string = apiErrorDetail(res.body);
  return prefix + '（HTTP ' + res.status.toString() + (detail.length > 0 ? '：' + detail : '') + '）';
}

function profileOf(host: HostEntry): string {
  return host.profile.length > 0 ? host.profile : 'default';
}

function receivedFromBody(raw: string): number {
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (parsed === undefined || parsed === null || Array.isArray(parsed)) {
      return -1;
    }
    const rec: Record<string, Object> = parsed as Record<string, Object>;
    const value: Object | undefined = rec['received'];
    if (typeof value === 'number' && value >= 0) {
      return Math.floor(value);
    }
  } catch (err) {
    return -1;
  }
  return -1;
}

async function attemptDirect(host: HostEntry, cookie: string, file: PickedUpload): Promise<UploadAttempt> {
  const form: http.MultiFormData[] = [{
    name: 'file',
    contentType: file.mime,
    remoteFileName: file.name,
    data: file.bytes
  }];
  const req: HubRequest = {
    origin: host.url,
    method: http.RequestMethod.POST,
    path: '/api/chat/file-upload',
    profile: profileOf(host),
    cookie: cookie,
    multipart: form,
    connectTimeoutMs: 15000,
    readTimeoutMs: 120000,
    includeProfile: true
  };
  const res: HubResponse = await HubHttp.send(req);
  if (!res.reached) {
    return attemptError('上传失败：' + describeNetworkError(res));
  }
  if (res.status === 401) {
    return attemptKind('expired', '登录已过期，请重新登录');
  }
  if (res.status === 413) {
    return attemptKind('chunk', '文件超过单请求上传上限（HTTP 413）');
  }
  if (res.status >= 200 && res.status < 300) {
    const parsed = parseUploadResponse(res.body);
    if (parsed !== null) {
      return attemptOk(parsed.path, parsed.stagedUpload);
    }
    return attemptError('上传失败：服务端应答缺少 path');
  }
  return attemptError(statusError('上传失败', res));
}

async function deleteHubUpload(host: HostEntry, cookie: string, uploadId: string): Promise<void> {
  const req: HubRequest = {
    origin: host.url,
    method: http.RequestMethod.DELETE,
    path: buildHubUploadPath(uploadId),
    cookie: cookie,
    connectTimeoutMs: 6000,
    readTimeoutMs: 10000,
    includeProfile: false
  };
  try {
    await HubHttp.send(req);
  } catch (err) {
    // 清理失败不覆盖主错误
  }
}

async function attemptChunked(host: HostEntry, cookie: string, file: PickedUpload,
  safeName: string): Promise<UploadAttempt> {
  const rootRes: HubResponse = await HubHttp.send({
    origin: host.url,
    method: http.RequestMethod.GET,
    path: buildFilesListPath(''),
    profile: profileOf(host),
    cookie: cookie,
    connectTimeoutMs: 8000,
    readTimeoutMs: 15000,
    includeProfile: true
  });
  if (!rootRes.reached) {
    return attemptError('上传失败：' + describeNetworkError(rootRes));
  }
  if (rootRes.status === 401) {
    return attemptKind('expired', '登录已过期，请重新登录');
  }
  if (rootRes.status !== 200) {
    return attemptError(statusError('上传失败：无法获取可写目录', rootRes));
  }
  const root: string = parseFileListing(rootRes.body).path;
  if (root.length === 0) {
    return attemptError('上传失败：无法获取可写目录');
  }
  const target: string = buildStagedUploadPath(root, safeName, Date.now());

  const createRes: HubResponse = await HubHttp.send({
    origin: host.url,
    method: http.RequestMethod.POST,
    path: '/hub/uploads',
    cookie: cookie,
    jsonBody: buildHubUploadBody(safeName, file.size, file.mime),
    connectTimeoutMs: 10000,
    readTimeoutMs: 20000,
    includeProfile: false
  });
  if (!createRes.reached) {
    return attemptError('分块上传失败：' + describeNetworkError(createRes));
  }
  if (createRes.status === 401) {
    return attemptKind('expired', '登录已过期，请重新登录');
  }
  if (createRes.status === 404 || createRes.status === 405 || createRes.status === 501) {
    return attemptKind('missing', '当前电脑不支持分块上传');
  }
  if (createRes.status !== 200) {
    return attemptError(statusError('分块上传创建失败', createRes));
  }
  const session = parseHubUploadSession(createRes.body);
  if (session === null) {
    return attemptKind('missing', '当前电脑不支持分块上传');
  }
  const uploadId: string = session.uploadId;
  const chunkSize: number = chunkSizeFor(session);
  let offset: number = session.received > file.size ? file.size : session.received;
  let rounds: number = 0;
  const maxRounds: number = Math.ceil(file.size / chunkSize) * 4 + 16;

  while (offset < file.size) {
    rounds++;
    if (rounds > maxRounds) {
      await deleteHubUpload(host, cookie, uploadId);
      return attemptError('分块上传失败：进度没有推进');
    }
    const end: number = offset + chunkSize < file.size ? offset + chunkSize : file.size;
    const chunk: ArrayBuffer = file.bytes.slice(offset, end);
    let progressed: boolean = false;
    let lastErr: string = '';
    for (let attempt = 0; attempt < CHUNK_MAX_ATTEMPTS && !progressed; attempt++) {
      const putRes: HubResponse = await HubHttp.send({
        origin: host.url,
        method: http.RequestMethod.PUT,
        path: buildHubChunkPath(uploadId, offset),
        cookie: cookie,
        rawBody: chunk,
        contentType: 'application/octet-stream',
        connectTimeoutMs: 15000,
        readTimeoutMs: 120000,
        includeProfile: false
      });
      if (putRes.status === 401) {
        await deleteHubUpload(host, cookie, uploadId);
        return attemptKind('expired', '登录已过期，请重新登录');
      }
      if (putRes.reached && putRes.status >= 200 && putRes.status < 300) {
        const received: number = receivedFromBody(putRes.body);
        if (received > offset) {
          offset = received < file.size ? received : file.size;
          progressed = true;
        } else if (received < 0) {
          offset = end;
          progressed = true;
        } else {
          lastErr = '服务器未确认分块进度';
        }
        continue;
      }
      if (putRes.reached && putRes.status === 409) {
        const stRes: HubResponse = await HubHttp.send({
          origin: host.url,
          method: http.RequestMethod.GET,
          path: buildHubUploadPath(uploadId),
          cookie: cookie,
          connectTimeoutMs: 8000,
          readTimeoutMs: 15000,
          includeProfile: false
        });
        if (stRes.status === 401) {
          await deleteHubUpload(host, cookie, uploadId);
          return attemptKind('expired', '登录已过期，请重新登录');
        }
        if (stRes.reached && stRes.status === 200) {
          const aligned: number = receivedFromBody(stRes.body);
          const clamped: number = aligned < 0 ? -1 : (aligned > file.size ? file.size : aligned);
          if (clamped >= 0 && clamped !== offset) {
            offset = clamped;
            progressed = true;
          } else {
            lastErr = '分块位置不一致（HTTP 409）';
          }
        } else {
          lastErr = '分块冲突（HTTP 409）';
        }
        continue;
      }
      if (!putRes.reached) {
        lastErr = describeNetworkError(putRes);
        continue;
      }
      lastErr = statusError('分块上传失败', putRes);
      const retryable: boolean = putRes.status === 408 || putRes.status === 429 || putRes.status >= 500;
      if (!retryable) {
        break;
      }
    }
    if (!progressed) {
      await deleteHubUpload(host, cookie, uploadId);
      return attemptError('分块上传失败：' + (lastErr.length > 0 ? lastErr : '服务器未接受分块'));
    }
  }

  const completeRes: HubResponse = await HubHttp.send({
    origin: host.url,
    method: http.RequestMethod.POST,
    path: buildHubUploadPath(uploadId) + '/complete',
    cookie: cookie,
    jsonBody: buildHubCompleteBody(target, profileOf(host)),
    connectTimeoutMs: 15000,
    readTimeoutMs: 120000,
    includeProfile: false
  });
  if (completeRes.status === 401) {
    await deleteHubUpload(host, cookie, uploadId);
    return attemptKind('expired', '登录已过期，请重新登录');
  }
  if (!completeRes.reached) {
    await deleteHubUpload(host, cookie, uploadId);
    return attemptError('上传失败：' + describeNetworkError(completeRes));
  }
  if (completeRes.status < 200 || completeRes.status >= 300) {
    await deleteHubUpload(host, cookie, uploadId);
    return attemptError(statusError('上传失败', completeRes));
  }
  const parsed = parseUploadResponse(completeRes.body);
  if (parsed === null) {
    return attemptError('上传失败：服务端应答缺少 path');
  }
  return attemptOk(parsed.path.length > 0 ? parsed.path : target, parsed.stagedUpload);
}

export async function uploadPickedFile(host: HostEntry, cookie: string, picked: PickedUpload): Promise<UploadOutcome> {
  const safeName: string = uploadFileName(picked.name);
  const file: PickedUpload = {
    name: safeName,
    mime: picked.mime.trim().length > 0 ? picked.mime.trim() : 'application/octet-stream',
    size: picked.size,
    bytes: picked.bytes
  };
  let chunkTried: boolean = false;
  let chunkMissing: boolean = false;
  if (shouldUseChunked(file.size)) {
    chunkTried = true;
    const chunkAttempt: UploadAttempt = await attemptChunked(host, cookie, file, safeName);
    if (chunkAttempt.kind === 'ok') {
      return outcomeOk(chunkAttempt.path, chunkAttempt.stagedUpload);
    }
    if (chunkAttempt.kind === 'expired') {
      return outcomeExpired();
    }
    if (chunkAttempt.kind === 'error') {
      return outcomeError(chunkAttempt.error);
    }
    chunkMissing = true;
  }

  const direct: UploadAttempt = await attemptDirect(host, cookie, file);
  if (direct.kind === 'ok') {
    return outcomeOk(direct.path, direct.stagedUpload);
  }
  if (direct.kind === 'expired') {
    return outcomeExpired();
  }
  if (direct.kind === 'chunk' && !chunkTried) {
    const chunkAttempt: UploadAttempt = await attemptChunked(host, cookie, file, safeName);
    if (chunkAttempt.kind === 'ok') {
      return outcomeOk(chunkAttempt.path, chunkAttempt.stagedUpload);
    }
    if (chunkAttempt.kind === 'expired') {
      return outcomeExpired();
    }
    if (chunkAttempt.kind === 'missing') {
      return outcomeError('上传失败：文件超过单请求上限（HTTP 413），且当前电脑不支持分块上传');
    }
    return outcomeError(chunkAttempt.error);
  }
  if (direct.kind === 'chunk' && chunkTried) {
    return outcomeError(chunkMissing ? '分块上传不可用，且单请求上传超过上限（HTTP 413）' : direct.error);
  }
  return outcomeError(direct.error);
}
