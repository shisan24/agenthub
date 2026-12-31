import { http } from '@kit.NetworkKit';
import { BusinessError } from '@kit.BasicServicesKit';
import {
  GIT_ACTION_COMMIT,
  GIT_ACTION_PUSH,
  GIT_ACTION_STAGE,
  GIT_ACTION_UNSTAGE,
  buildGitCommitBody,
  buildGitPushBody,
  buildGitStageBody,
  gitWritePath
} from '../state/M14Logic';
import {
  CRON_MODE_EDIT,
  CronFormValues,
  buildCronCreatePayload,
  buildCronUpdateBody
} from '../state/M15Logic';
import {
  buildCronJobsPath,
  cronActionPath,
  cronJobPath,
  cronRunsPath
} from '../state/M5Logic';
import { peerMessagesPath, peersSessionsPath } from '../state/M16Logic';
import { SEARCH_LIMIT_DEFAULT, searchSessionsPath } from '../state/M18Logic';

/**
 * Hub HTTP 客户端（M1）：@kit.NetworkKit http.createHttp 封装。
 * - 统一请求头：Accept: application/json、X-Hub-Client: 1、Cookie（有则带）、Content-Type（有 body）
 * - 统一超时（connect/read）与错误归一化（超时/DNS/连接/协议/未知）
 * - 统一 profile query 拼接（已有 profile= 不重复）
 * - 不回显 Cookie，不打印请求头
 *
 * 所有 REST 请求都走这里；页面不直接调用 http。
 */

export enum HubErrorKind {
  NONE = 'none',
  TIMEOUT = 'timeout',
  DNS = 'dns',
  CONNECT = 'connect',
  PROTOCOL = 'protocol',
  DOMAIN = 'domain',
  UNKNOWN = 'unknown'
}

export interface HubRequest {
  /** 规范化 origin，例如 http://192.168.1.10:9119 */
  origin: string;
  method: http.RequestMethod;
  /** 以 / 开头的路径（可带 query） */
  path: string;
  /** 当前 profile；includeProfile 为 true 时拼到 query */
  profile?: string;
  /** Cookie 头（凭据） */
  cookie?: string;
  /** JSON body 字符串 */
  jsonBody?: string;
  /** 原始二进制 body（分块上传 PUT） */
  rawBody?: ArrayBuffer;
  /** rawBody 的 Content-Type（默认 application/octet-stream） */
  contentType?: string;
  /** multipart/form-data 表单（文件上传；与 header Content-Type 配合） */
  multipart?: http.MultiFormData[];
  /** 响应体上限（字节）；默认 8MB，便于文件预览 data_url */
  maxLimit?: number;
  connectTimeoutMs?: number;
  readTimeoutMs?: number;
  /** 是否把 profile 拼进 query（/api/* 需要；/hub/*、/auth/* 不需要） */
  includeProfile?: boolean;
}

export interface HubResponse {
  /** 是否收到 HTTP 响应（false 表示网络层失败） */
  reached: boolean;
  status: number;
  body: string;
  /** 响应下发的 Set-Cookie / cookies（原始串，用于合并进 Cookie 头） */
  cookies: string;
  kind: HubErrorKind;
  message: string;
  retryAfter: string;
}

export function normalizeOrigin(raw: string): string {
  let s: string = raw.trim();
  if (s.length === 0) {
    return '';
  }
  const hasScheme: boolean = /^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(s);
  if (!hasScheme) {
    s = 'http://' + s;
  }
  const lower: string = s.toLowerCase();
  let scheme: string = '';
  let rest: string = '';
  if (lower.startsWith('http://')) {
    scheme = 'http';
    rest = s.substring(7);
  } else if (lower.startsWith('https://')) {
    scheme = 'https';
    rest = s.substring(8);
  } else {
    return '';
  }
  let end: number = rest.length;
  for (let i = 0; i < rest.length; i++) {
    const c: string = rest.charAt(i);
    if (c === '/' || c === '?' || c === '#') {
      end = i;
      break;
    }
  }
  let authority: string = rest.substring(0, end).trim();
  if (authority.length === 0) {
    return '';
  }
  // 不接受 URL 里带用户名/密码，避免凭据写进主机列表
  if (authority.indexOf('@') >= 0) {
    return '';
  }
  authority = authority.toLowerCase();
  let host: string = authority;
  let port: string = '';
  const colon: number = authority.lastIndexOf(':');
  if (colon > 0) {
    host = authority.substring(0, colon);
    port = authority.substring(colon + 1);
  }
  if (host.length === 0 || host.indexOf('[') >= 0 || host.indexOf(']') >= 0) {
    return '';
  }
  if (!/^[a-z0-9]([a-z0-9\-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9\-]*[a-z0-9])?)*$/.test(host)) {
    return '';
  }
  if (port.length > 0) {
    if (!/^\d+$/.test(port)) {
      return '';
    }
    const pnum: number = Number(port);
    if (Number.isNaN(pnum) || pnum <= 0 || pnum > 65535) {
      return '';
    }
    if ((scheme === 'http' && pnum === 80) || (scheme === 'https' && pnum === 443)) {
      port = '';
    } else {
      port = pnum.toString();
    }
  }
  return scheme + '://' + host + (port.length > 0 ? ':' + port : '');
}

export function defaultHostName(origin: string): string {
  let s: string = origin;
  if (s.startsWith('http://')) {
    s = s.substring(7);
  } else if (s.startsWith('https://')) {
    s = s.substring(8);
  }
  const slash: number = s.indexOf('/');
  if (slash >= 0) {
    s = s.substring(0, slash);
  }
  return s.length > 0 ? s : origin;
}

export function headerValue(headers: Object | undefined, name: string): string {
  if (headers === undefined || headers === null) {
    return '';
  }
  const rec: Record<string, Object> = headers as Record<string, Object>;
  let value: Object | undefined = rec[name.toLowerCase()];
  if (value === undefined) {
    value = rec[name];
  }
  if (value === undefined || value === null) {
    return '';
  }
  if (typeof value === 'string') {
    return value;
  }
  if (Array.isArray(value)) {
    const arr: string[] = value as string[];
    return arr.join(', ');
  }
  return JSON.stringify(value);
}

export function describeNetworkError(res: HubResponse): string {
  if (res.kind === HubErrorKind.TIMEOUT) {
    return '连接超时，请检查电脑是否开机且手机与电脑在同一 Wi-Fi';
  }
  if (res.kind === HubErrorKind.DNS) {
    return '无法解析地址，请检查电脑地址是否正确';
  }
  if (res.kind === HubErrorKind.CONNECT) {
    return '无法连接到电脑，请检查地址、端口与网络';
  }
  if (res.kind === HubErrorKind.PROTOCOL) {
    return '地址协议不受支持（仅支持 http/https）';
  }
  if (res.kind === HubErrorKind.DOMAIN) {
    return '系统不允许访问该地址，请检查地址是否正确';
  }
  return '网络请求失败' + (res.message.length > 0 ? '（' + res.message + '）' : '');
}

export function loginErrorMessage(res: HubResponse, verifying: boolean): string {
  if (!res.reached) {
    return describeNetworkError(res);
  }
  if (verifying) {
    if (res.status === 401) {
      return '登录成功，但上游会话未建立（/hub/me 返回 401），请重试';
    }
    if (res.status === 429) {
      return '确认配对状态被限速，请稍后重试（HTTP 429）';
    }
    if (res.status === 503) {
      return '服务暂时不可用，无法确认配对状态（HTTP 503）';
    }
    return '无法确认设备配对状态（HTTP ' + res.status.toString() + '）';
  }
  if (res.status === 401) {
    return '用户名或密码不正确（HTTP 401）';
  }
  if (res.status === 403) {
    return 'Hub 拒绝了请求（来源校验失败，HTTP 403）';
  }
  if (res.status === 404) {
    return '该地址不是可用的 Hub（HTTP 404）';
  }
  if (res.status === 429) {
    const retry: string = res.retryAfter.trim();
    if (retry.length > 0 && /^\d+$/.test(retry)) {
      return '尝试次数过多，请 ' + retry + ' 秒后重试（HTTP 429）';
    }
    return '尝试次数过多，请稍后再试（HTTP 429）';
  }
  if (res.status === 502) {
    return '电脑上的 Hermes 网关未运行（HTTP 502）';
  }
  if (res.status === 503) {
    return '服务暂时不可用（Provider unreachable，HTTP 503）';
  }
  return '登录失败（HTTP ' + res.status.toString() + '）';
}

function buildUrl(origin: string, path: string, profile: string, includeProfile: boolean): string {
  let base: string = origin;
  if (base.endsWith('/')) {
    base = base.substring(0, base.length - 1);
  }
  let url: string = base + (path.startsWith('/') ? path : '/' + path);
  if (includeProfile && profile.length > 0 && !/([?&])profile=/.test(url)) {
    url += (url.indexOf('?') >= 0 ? '&' : '?') + 'profile=' + encodeURIComponent(profile);
  }
  return url;
}

function bodyText(result: string | Object | ArrayBuffer): string {
  if (typeof result === 'string') {
    return result;
  }
  if (result === undefined || result === null) {
    return '';
  }
  try {
    return JSON.stringify(result);
  } catch (err) {
    return '';
  }
}

export class HubHttp {
  /**
   * M14 Git 写操作（POST /api/git/review/{stage,unstage,commit,push}）：
   * - stage/unstage body {path, file}；commit body {path, message, push}；push body {path}
   * - 成功判定与错误提取由调用方用 M14Logic.gitWriteOutcome 处理（HTTP 2xx 且 ok===true）
   */
  static gitStage(origin: string, profile: string, cookie: string, path: string,
    file: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.POST,
      path: gitWritePath(GIT_ACTION_STAGE),
      profile: profile,
      cookie: cookie,
      jsonBody: buildGitStageBody(path, file),
      connectTimeoutMs: 8000,
      readTimeoutMs: 30000,
      includeProfile: true
    });
  }

  static gitUnstage(origin: string, profile: string, cookie: string, path: string,
    file: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.POST,
      path: gitWritePath(GIT_ACTION_UNSTAGE),
      profile: profile,
      cookie: cookie,
      jsonBody: buildGitStageBody(path, file),
      connectTimeoutMs: 8000,
      readTimeoutMs: 30000,
      includeProfile: true
    });
  }

  static gitCommit(origin: string, profile: string, cookie: string, path: string,
    message: string, push: boolean): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.POST,
      path: gitWritePath(GIT_ACTION_COMMIT),
      profile: profile,
      cookie: cookie,
      jsonBody: buildGitCommitBody(path, message, push),
      connectTimeoutMs: 8000,
      readTimeoutMs: 30000,
      includeProfile: true
    });
  }

  static gitPush(origin: string, profile: string, cookie: string,
    path: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.POST,
      path: gitWritePath(GIT_ACTION_PUSH),
      profile: profile,
      cookie: cookie,
      jsonBody: buildGitPushBody(path),
      connectTimeoutMs: 8000,
      readTimeoutMs: 60000,
      includeProfile: true
    });
  }

  /**
   * M15 定时任务管理（均走 HubHttp.send，带 profile）：
   * - cronCreate POST /api/cron/jobs，body {name,schedule,prompt}
   * - cronUpdate PUT /api/cron/jobs/{id}，body {updates:{...}}（仅提交改动字段）
   * - cronDelete DELETE /api/cron/jobs/{id}
   * - cronAction POST /api/cron/jobs/{id}/{pause|resume|trigger|cancel}
   * - cronRuns GET /api/cron/jobs/{id}/runs?limit=20
   * 成功判定与错误文案由调用方用 M15Logic.cronWriteOutcome 处理。
   */
  static cronCreate(origin: string, profile: string, cookie: string, name: string,
    schedule: string, prompt: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.POST,
      path: buildCronJobsPath(),
      profile: profile,
      cookie: cookie,
      jsonBody: buildCronCreatePayload(name, schedule, prompt),
      connectTimeoutMs: 6000,
      readTimeoutMs: 20000,
      includeProfile: true
    });
  }

  static cronUpdate(origin: string, profile: string, cookie: string, id: string,
    name: string, schedule: string, prompt: string, origName: string, origSchedule: string,
    origPrompt: string): Promise<HubResponse> {
    const form: CronFormValues = {
      mode: CRON_MODE_EDIT,
      id: id,
      name: name,
      schedule: schedule,
      prompt: prompt,
      origName: origName,
      origSchedule: origSchedule,
      origPrompt: origPrompt
    };
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.PUT,
      path: cronJobPath(id),
      profile: profile,
      cookie: cookie,
      jsonBody: buildCronUpdateBody(form),
      connectTimeoutMs: 6000,
      readTimeoutMs: 20000,
      includeProfile: true
    });
  }

  static cronDelete(origin: string, profile: string, cookie: string,
    id: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.DELETE,
      path: cronJobPath(id),
      profile: profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 20000,
      includeProfile: true
    });
  }

  static cronAction(origin: string, profile: string, cookie: string, id: string,
    action: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.POST,
      path: cronActionPath(id, action),
      profile: profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 20000,
      includeProfile: true
    });
  }

  static cronRuns(origin: string, profile: string, cookie: string,
    id: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.GET,
      path: cronRunsPath(id),
      profile: profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    });
  }

  /**
   * M16 其他电脑（Hub peers）只读会话（均走 HubHttp.send；/hub/* 不拼 profile）：
   * - peersSessions GET /hub/peers/sessions?q=<q>&limit=<limit>（limit 缺省按 q：无搜索 4、有搜索 20）
   * - peerMessages GET /hub/peers/sessions/{peer}/messages?sid=<sid>
   * 响应语义由调用方用 M16Logic.normalizePeersResponse / normalizePeerMessagesResponse 处理。
   */
  static peersSessions(origin: string, profile: string, cookie: string, q: string,
    limit?: number): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.GET,
      path: peersSessionsPath(q, limit),
      profile: profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: false
    });
  }

  static peerMessages(origin: string, profile: string, cookie: string, peerId: string,
    sid: string): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.GET,
      path: peerMessagesPath(peerId, sid),
      profile: profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: false
    });
  }

  /**
   * M18 会话全文搜索（Hub 0.1.3+）：GET /api/sessions/search?q=<q>&limit=<limit>&profile=<profile>
   * - /api/* 需要 profile（includeProfile: true，已有 profile= 不重复）
   * - 响应由调用方用 M18Logic.parseSearchResponse 解析（results 数组 / 顶层数组 / 字段容错 / 去重）
   */
  static searchSessions(origin: string, profile: string, cookie: string, q: string,
    limit: number = SEARCH_LIMIT_DEFAULT): Promise<HubResponse> {
    return HubHttp.send({
      origin: origin,
      method: http.RequestMethod.GET,
      path: searchSessionsPath(q, limit),
      profile: profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    });
  }

  static async send(req: HubRequest): Promise<HubResponse> {
    const profile: string = req.profile !== undefined ? req.profile : '';
    const includeProfile: boolean = req.includeProfile === true;
    const url: string = buildUrl(req.origin, req.path, profile, includeProfile);

    const headers: Record<string, string> = {
      'Accept': 'application/json',
      'X-Hub-Client': '1',
      'User-Agent': 'AgentHubNative/1.0.0 (HarmonyOS)'
    };
    if (req.cookie !== undefined && req.cookie.length > 0) {
      headers['Cookie'] = req.cookie;
    }
    if (req.jsonBody !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    if (req.rawBody !== undefined) {
      headers['Content-Type'] = req.contentType !== undefined && req.contentType.length > 0 ?
        req.contentType : 'application/octet-stream';
    }
    if (req.multipart !== undefined) {
      headers['Content-Type'] = 'multipart/form-data';
    }

    const options: http.HttpRequestOptions = {
      method: req.method,
      header: headers,
      connectTimeout: req.connectTimeoutMs !== undefined ? req.connectTimeoutMs : 10000,
      readTimeout: req.readTimeoutMs !== undefined ? req.readTimeoutMs : 15000,
      maxLimit: req.maxLimit !== undefined ? req.maxLimit : 8 * 1024 * 1024,
      expectDataType: http.HttpDataType.STRING,
      usingCache: false
    };
    if (req.jsonBody !== undefined) {
      options.extraData = req.jsonBody;
    }
    if (req.rawBody !== undefined) {
      options.extraData = req.rawBody;
    }
    if (req.multipart !== undefined) {
      options.multiFormDataList = req.multipart;
    }

    const client: http.HttpRequest = http.createHttp();
    try {
      const response: http.HttpResponse = await client.request(url, options);
      let cookies: string = '';
      if (typeof response.cookies === 'string' && response.cookies.length > 0) {
        cookies = response.cookies;
      } else {
        cookies = headerValue(response.header, 'set-cookie');
      }
      const res: HubResponse = {
        reached: true,
        status: response.responseCode,
        body: bodyText(response.result),
        cookies: cookies,
        kind: HubErrorKind.NONE,
        message: '',
        retryAfter: headerValue(response.header, 'retry-after')
      };
      return res;
    } catch (err) {
      const e: BusinessError = err as BusinessError;
      const code: number = e.code !== undefined ? e.code : 0;
      let kind: HubErrorKind = HubErrorKind.UNKNOWN;
      if (code === 2300028) {
        kind = HubErrorKind.TIMEOUT;
      } else if (code === 2300006) {
        kind = HubErrorKind.DNS;
      } else if (code === 2300007) {
        kind = HubErrorKind.CONNECT;
      } else if (code === 2300001) {
        kind = HubErrorKind.PROTOCOL;
      } else if (code === 2300998) {
        kind = HubErrorKind.DOMAIN;
      } else if (e.message !== undefined && e.message.toLowerCase().indexOf('timeout') >= 0) {
        kind = HubErrorKind.TIMEOUT;
      }
      const res: HubResponse = {
        reached: false,
        status: 0,
        body: '',
        cookies: '',
        kind: kind,
        message: e.message !== undefined ? e.message : '',
        retryAfter: ''
      };
      return res;
    } finally {
      try {
        client.destroy();
      } catch (err) {
        // ignore
      }
    }
  }
}
