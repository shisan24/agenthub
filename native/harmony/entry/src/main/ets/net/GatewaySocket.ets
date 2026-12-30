import { http, webSocket } from '@kit.NetworkKit';
import { BusinessError, deviceInfo } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import {
  ChatEventPayload,
  ClientCapabilitiesParams,
  ClientCapabilitiesResult,
  EventParams,
  RpcErrorReply,
  RpcFrame,
  RpcRequest,
  RpcResult,
  ServerRequestFrame,
  ServerRequestParams
} from '../model/ChatModels';
import { mergeCookieHeader } from './CookieJar';
import { describeNetworkError, HubHttp, HubRequest, HubResponse } from './HubHttp';

const DOMAIN = 0x0000;
const TAG = 'AgentHubWS';

const PING_INTERVAL_MS = 15000;
const DEAD_TIMEOUT_MS = 60000;
const RECONNECT_MAX_MS = 30000;
const READY_TIMEOUT_MS = 10000;

export enum GatewayStatus {
  IDLE = 'idle',
  CONNECTING = 'connecting',
  WAITING_READY = 'waiting_ready',
  READY = 'ready',
  RECONNECTING = 'reconnecting',
  UNAUTHORIZED = 'unauthorized',
  FORBIDDEN = 'forbidden',
  CLOSED = 'closed'
}

/**
 * JSON-RPC 错误（P1-2）：
 * - code !== 0：服务端明确返回的 JSON-RPC error（如 -32602 invalid_params），确定性拒绝；
 * - code === 0：传输层错误（未连接/发送失败/超时/连接关闭），回执不明。
 */
export class RpcError extends Error {
  code: number = 0;
  method: string = '';

  constructor(message: string, code: number, method: string) {
    super(message);
    this.name = 'RpcError';
    this.code = code;
    this.method = method;
  }
}

/** 提取错误码：非 RpcError / 传输错误返回 0。 */
export function rpcErrorCodeOf(err: Error): number {
  if (err instanceof RpcError) {
    return err.code;
  }
  return 0;
}

export interface GatewayCallbacks {
  onStatus?: (status: string, detail: string) => void;
  onEvent?: (type: string, sessionId: string, payload: ChatEventPayload, seq: number) => void;
  onServerRequest?: (frame: ServerRequestFrame) => void;
  onReady?: () => void;
  onAuthFailed?: (status: string, detail: string) => void;
  onCookieUpdated?: (cookie: string) => void;
  onCapabilities?: (result: ClientCapabilitiesResult) => void;
}

class PendingRpc {
  resolve: (value: Record<string, Object>) => void = (): void => {
  };
  reject: (err: RpcError) => void = (): void => {
  };
  timer: number = -1;
  method: string = '';
}

/**
 * 网关 WebSocket 客户端（M2）。
 *
 * 流程（对应 protocol-v2 §4.1）：
 *   POST /api/auth/ws-ticket（HubHttp：Cookie / X-Hub-Client / Accept）
 *   → ws(s)://host/api/ws?ticket=…&profile=…（WebSocketRequestOptions.header 带 Origin / Cookie）
 *   → open 后第一帧 client.capabilities {server_requests:true}
 *   → 等 gateway.ready
 *   → 15s gateway.ping / 60s 无回包判假死 / 指数退避重连
 *   → 4401 / 4403 / 1008 分类（不盲目重连）
 *
 * 注意：SDK 的 WebSocketRequestOptions.header 是普通 Header map，
 * 是否能真正覆盖 Origin / Cookie 取决于系统 WebSocket 栈（运行期 UNVERIFIED）。
 * API 21+ 的 pingInterval / pongTimeout 用 deviceInfo.sdkApiVersion + canIUse 守卫。
 */
export class GatewaySocket {
  private ws: webSocket.WebSocket | null = null;
  private callbacks: GatewayCallbacks = {};
  private running: boolean = false;
  private open: boolean = false;
  private ready: boolean = false;
  private gotReady: boolean = false;
  private status: string = GatewayStatus.IDLE;
  private origin: string = '';
  private cookie: string = '';
  private profile: string = 'default';
  private attempt: number = 0;
  private retry: number = 0;
  private rpcSeq: number = 0;
  private pending: Map<string, PendingRpc> = new Map<string, PendingRpc>();
  private pingTimer: number = -1;
  private reconnectTimer: number = -1;
  private readyTimer: number = -1;
  private lastPong: number = 0;

  setCallbacks(cb: GatewayCallbacks): void {
    this.callbacks = cb;
  }

  currentStatus(): string {
    return this.status;
  }

  isReady(): boolean {
    return this.ready && this.open && this.running;
  }

  isConnected(): boolean {
    return this.open && this.running;
  }

  /** 开始连接（会先清理旧连接与定时器）。 */
  start(origin: string, cookie: string, profile: string): void {
    this.running = false;
    if (this.reconnectTimer !== -1) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = -1;
    }
    this.cleanupSocket();
    this.origin = origin;
    this.cookie = cookie;
    this.profile = profile.length > 0 ? profile : 'default';
    this.retry = 0;
    this.rpcSeq = 0;
    this.running = true;
    this.attempt++;
    this.connectOnce();
  }

  /** 主动关闭（切机 / 离开会话页）。 */
  stop(): void {
    this.running = false;
    if (this.reconnectTimer !== -1) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = -1;
    }
    this.cleanupSocket();
    this.setStatus(GatewayStatus.IDLE, '已断开');
  }

  private nextRpcId(prefix: string): string {
    this.rpcSeq++;
    return prefix + this.rpcSeq.toString();
  }

  private idToString(id: string | number): string {
    if (typeof id === 'number') {
      return id.toString();
    }
    return typeof id === 'string' ? id : '';
  }

  private emptyParams(): Record<string, Object> {
    const p: Record<string, Object> = {};
    return p;
  }

  private setStatus(status: GatewayStatus, detail: string): void {
    this.status = status;
    hilog.debug(DOMAIN, TAG, 'status=%{public}s detail=%{public}s', status, detail);
    if (this.callbacks.onStatus !== undefined) {
      this.callbacks.onStatus(status, detail);
    }
  }

  private stopPing(): void {
    if (this.pingTimer !== -1) {
      clearInterval(this.pingTimer);
      this.pingTimer = -1;
    }
  }

  private stopReadyTimer(): void {
    if (this.readyTimer !== -1) {
      clearTimeout(this.readyTimer);
      this.readyTimer = -1;
    }
  }

  /** open 后 10s 内必须收到 gateway.ready；超时关闭连接并退避重连（对齐 Android 修复）。 */
  private startReadyTimer(myAttempt: number): void {
    this.stopReadyTimer();
    this.readyTimer = setTimeout((): void => {
      this.readyTimer = -1;
      if (myAttempt !== this.attempt || !this.running || this.gotReady) {
        return;
      }
      this.scheduleReconnect('等待 gateway.ready 超时（10 秒）');
    }, READY_TIMEOUT_MS);
  }

  private startPing(): void {
    this.stopPing();
    this.lastPong = Date.now();
    this.pingTimer = setInterval(() => {
      if (!this.running || !this.open || !this.ready) {
        return;
      }
      if (Date.now() - this.lastPong > DEAD_TIMEOUT_MS) {
        // 60s 无任何回包：判假死，关掉后走退避重连
        this.cleanupSocket();
        this.beginBackoff('心跳超时（60 秒无回包）');
        return;
      }
      this.rpc('gateway.ping', this.emptyParams(), 10000).catch((err: Error): void => {
        err;
      });
    }, PING_INTERVAL_MS);
  }

  private rejectAllPending(message: string): void {
    this.pending.forEach((p: PendingRpc): void => {
      if (p.timer !== -1) {
        clearTimeout(p.timer);
      }
      p.reject(new RpcError(message, 0, p.method));
    });
    this.pending.clear();
  }

  /** 停定时器、失效旧回调、关闭 socket、拒绝所有 pending。 */
  private cleanupSocket(): void {
    this.attempt++;
    this.stopPing();
    this.stopReadyTimer();
    this.rejectAllPending('WebSocket 连接已关闭');
    const ws: webSocket.WebSocket | null = this.ws;
    this.ws = null;
    this.open = false;
    this.ready = false;
    this.gotReady = false;
    if (ws !== null) {
      try {
        ws.close().then((ok: boolean): void => {
          if (!ok) {
            hilog.debug(DOMAIN, TAG, '%{public}s', 'ws.close returned false');
          }
        }).catch((err: Error): void => {
          hilog.debug(DOMAIN, TAG, 'ws.close rejected: %{public}s', err.message);
        });
      } catch (err) {
        // ignore close error
      }
    }
  }

  private buildWsUrl(ticket: string): string {
    let base: string = this.origin;
    if (base.startsWith('https://')) {
      base = 'wss://' + base.substring(8);
    } else if (base.startsWith('http://')) {
      base = 'ws://' + base.substring(7);
    } else if (!base.startsWith('ws://') && !base.startsWith('wss://')) {
      base = 'ws://' + base;
    }
    while (base.endsWith('/')) {
      base = base.substring(0, base.length - 1);
    }
    return base + '/api/ws?ticket=' + encodeURIComponent(ticket) +
      '&profile=' + encodeURIComponent(this.profile);
  }

  private async connectOnce(): Promise<void> {
    if (!this.running) {
      return;
    }
    const myAttempt: number = ++this.attempt;
    this.setStatus(GatewayStatus.CONNECTING, '正在获取 WebSocket 票据…');

    const req: HubRequest = {
      origin: this.origin,
      method: http.RequestMethod.POST,
      path: '/api/auth/ws-ticket',
      cookie: this.cookie,
      connectTimeoutMs: 8000,
      readTimeoutMs: 10000,
      includeProfile: false
    };
    const res: HubResponse = await HubHttp.send(req);
    if (!this.running || myAttempt !== this.attempt) {
      return;
    }
    if (!res.reached) {
      this.scheduleReconnect('取票失败：' + describeNetworkError(res));
      return;
    }
    if (res.status === 401) {
      this.failAuth(GatewayStatus.UNAUTHORIZED, '登录已过期（ws-ticket 返回 401），请重新登录');
      return;
    }
    if (res.status === 403) {
      this.failAuth(GatewayStatus.FORBIDDEN, 'Hub 拒绝了 WS 票据请求（403，来源/策略校验失败）');
      return;
    }
    if (res.status !== 200) {
      this.scheduleReconnect('获取 WS 票据失败（HTTP ' + res.status.toString() + '）');
      return;
    }
    if (res.cookies.length > 0) {
      const merged: string = mergeCookieHeader(this.cookie, res.cookies);
      if (merged !== this.cookie && merged.length > 0) {
        this.cookie = merged;
        if (this.callbacks.onCookieUpdated !== undefined) {
          this.callbacks.onCookieUpdated(merged);
        }
      }
    }
    let ticket: string = '';
    try {
      const parsed: Record<string, Object> = JSON.parse(res.body) as Record<string, Object>;
      const raw: Object | undefined = parsed['ticket'];
      if (typeof raw === 'string') {
        ticket = raw;
      }
    } catch (err) {
      ticket = '';
    }
    if (ticket.length === 0) {
      this.scheduleReconnect('WS 票据响应异常（缺少 ticket）');
      return;
    }
    this.openSocket(ticket, myAttempt);
  }

  private openSocket(ticket: string, myAttempt: number): void {
    const url: string = this.buildWsUrl(ticket);
    // 握手头说明：
    // - Origin 由 @ohos.net.webSocket 系统栈接管（端口可能被省略），自定义值不可依赖（运行期 UNVERIFIED）。
    // - 依赖 Hub 0.1.3：对带一次性 ticket 的 WS 请求放宽原生 Origin 校验（同 host 无端口 / 缺 Origin 也放行；
    //   ticket 本身即防伪令牌）。仍带 Origin 仅作旧版 Hub 兜底。
    // - X-Hub-Client: 1 标识原生客户端（若系统透传自定义头则生效；不透传不影响 ticket 校验）。
    // - Cookie 需包含上游会话 cookie 与 hermes_hub_device。
    const headers: Record<string, string> = {
      'Origin': this.origin,
      'Cookie': this.cookie,
      'X-Hub-Client': '1'
    };
    const options: webSocket.WebSocketRequestOptions = {
      header: headers
    };
    // pingInterval / pongTimeout 为 API 21+：compatibleSdk 12 下按设备 API 版本 + syscap 守卫
    if (deviceInfo.sdkApiVersion >= 21 && canIUse('SystemCapability.Communication.NetStack')) {
      options.pingInterval = 15000;
      options.pongTimeout = 10000;
    }

    const ws: webSocket.WebSocket = webSocket.createWebSocket();
    this.ws = ws;
    this.open = false;
    this.ready = false;
    this.gotReady = false;

    ws.on('open', (err: BusinessError, value: Object): void => {
      this.handleOpen(err, myAttempt);
    });
    ws.on('message', (err: BusinessError, data: string | ArrayBuffer): void => {
      this.handleMessage(err, data, myAttempt);
    });
    ws.on('close', (err: BusinessError, result: webSocket.CloseResult): void => {
      this.handleClose(err, result, myAttempt);
    });
    ws.on('error', (err: BusinessError): void => {
      this.handleSocketError(err, myAttempt);
    });

    this.setStatus(GatewayStatus.CONNECTING, '正在连接 WebSocket…');
    ws.connect(url, options).then((ok: boolean): void => {
      if (myAttempt !== this.attempt) {
        return;
      }
      if (!ok) {
        this.scheduleReconnect('WebSocket connect 返回失败');
      }
    }).catch((err: BusinessError): void => {
      if (myAttempt !== this.attempt) {
        return;
      }
      this.scheduleReconnect('WebSocket 连接失败：' + (err.message !== undefined ? err.message : ''));
    });
  }

  private handleOpen(err: BusinessError, myAttempt: number): void {
    if (myAttempt !== this.attempt) {
      return;
    }
    if (err !== undefined && err !== null && err.code !== undefined && err.code !== 0) {
      this.scheduleReconnect('WebSocket 打开失败：' + (err.message !== undefined ? err.message : ''));
      return;
    }
    this.open = true;
    this.lastPong = Date.now();
    this.setStatus(GatewayStatus.WAITING_READY, '正在声明客户端能力…');
    this.startReadyTimer(myAttempt);

    // open 后第一帧必须是 client.capabilities（早于任何 session.resume）
    const params: ClientCapabilitiesParams = {
      server_requests: true,
      client: {
        name: 'hermes-mobile',
        version: '1.0.0',
        kind: 'mobile'
      }
    };
    this.rpc('client.capabilities', params, 10000).then((result: Record<string, Object>): void => {
      if (myAttempt !== this.attempt) {
        return;
      }
      if (this.callbacks.onCapabilities !== undefined) {
        this.callbacks.onCapabilities(result as ClientCapabilitiesResult);
      }
    }).catch((err2: Error): void => {
      if (myAttempt !== this.attempt) {
        return;
      }
      this.setStatus(GatewayStatus.WAITING_READY, '能力声明失败：' + err2.message);
    });
  }

  private handleMessage(err: BusinessError, data: string | ArrayBuffer, myAttempt: number): void {
    if (myAttempt !== this.attempt) {
      return;
    }
    if (err !== undefined && err !== null && err.code !== undefined && err.code !== 0) {
      return;
    }
    this.lastPong = Date.now();
    if (typeof data !== 'string') {
      // /api/ws 只消费文本 JSON-RPC 帧；二进制帧不解析
      return;
    }
    let frame: RpcFrame;
    try {
      frame = JSON.parse(data) as RpcFrame;
    } catch (parseErr) {
      return;
    }
    if (frame === undefined || frame === null) {
      return;
    }

    if (frame.method === 'event' && frame.params !== undefined && frame.params !== null) {
      const ep: EventParams = frame.params as EventParams;
      const type: string = typeof ep.type === 'string' ? ep.type : '';
      if (type.length === 0) {
        return;
      }
      if (type === 'gateway.ready') {
        if (!this.gotReady) {
          this.gotReady = true;
          this.stopReadyTimer();
          this.ready = true;
          this.retry = 0;
          this.startPing();
          this.setStatus(GatewayStatus.READY, '已连接');
          if (this.callbacks.onReady !== undefined) {
            this.callbacks.onReady();
          }
        }
        return;
      }
      const sessionId: string = typeof ep.session_id === 'string' ? ep.session_id : '';
      const seq: number = typeof ep.seq === 'number' ? ep.seq : 0;
      const payload: ChatEventPayload = ep.payload !== undefined && ep.payload !== null ? ep.payload : {};
      if (this.callbacks.onEvent !== undefined) {
        this.callbacks.onEvent(type, sessionId, payload, seq);
      }
      return;
    }

    if ((frame.method === 'approval' || frame.method === 'clarify') && frame.id !== undefined) {
      const frameId: string = this.idToString(frame.id);
      const params: ServerRequestParams = (frame.params !== undefined && frame.params !== null)
        ? frame.params as ServerRequestParams : {};
      const serverReq: ServerRequestFrame = {
        id: frameId,
        method: frame.method,
        params: params
      };
      if (this.callbacks.onServerRequest !== undefined) {
        this.callbacks.onServerRequest(serverReq);
      }
      return;
    }

    if (frame.method !== undefined) {
      // 未知服务端请求：同一 id 回 -32601，避免网关一直等
      if (frame.id !== undefined) {
        this.replyServerError(this.idToString(frame.id), -32601, 'method not supported');
      }
      return;
    }

    if (frame.id !== undefined) {
      const id: string = this.idToString(frame.id);
      const p: PendingRpc | undefined = this.pending.get(id);
      if (p === undefined) {
        return;
      }
      this.pending.delete(id);
      if (p.timer !== -1) {
        clearTimeout(p.timer);
      }
      if (frame.error !== undefined && frame.error !== null) {
        const code: number = typeof frame.error.code === 'number' ? frame.error.code : -1;
        const msg: string = typeof frame.error.message === 'string' ? frame.error.message : 'rpc error';
        p.reject(new RpcError(msg, code !== 0 ? code : -1, p.method));
      } else {
        let result: Record<string, Object> = {};
        if (frame.result !== undefined && frame.result !== null) {
          result = frame.result as Record<string, Object>;
        }
        p.resolve(result);
      }
    }
  }

  private handleClose(err: BusinessError, result: webSocket.CloseResult, myAttempt: number): void {
    if (myAttempt !== this.attempt) {
      return;
    }
    const code: number = result !== undefined && result !== null && typeof result.code === 'number' ? result.code : 0;
    const reason: string = result !== undefined && result !== null && typeof result.reason === 'string' ?
      result.reason : '';
    this.stopPing();
    this.stopReadyTimer();
    this.rejectAllPending('WebSocket 已关闭（' + code.toString() + '）');
    this.ws = null;
    this.open = false;
    this.ready = false;
    this.gotReady = false;

    if (code === 4401) {
      this.running = false;
      this.setStatus(GatewayStatus.UNAUTHORIZED, '登录已过期（4401），请重新登录');
      if (this.callbacks.onAuthFailed !== undefined) {
        this.callbacks.onAuthFailed(GatewayStatus.UNAUTHORIZED, '登录已过期（4401），请重新登录');
      }
      return;
    }
    if (code === 4403) {
      this.running = false;
      this.setStatus(GatewayStatus.FORBIDDEN, '设备或来源被拒绝（4403），请检查设备配对状态');
      if (this.callbacks.onAuthFailed !== undefined) {
        this.callbacks.onAuthFailed(GatewayStatus.FORBIDDEN, '设备或来源被拒绝（4403），请检查设备配对状态');
      }
      return;
    }
    if (code === 1008) {
      this.running = false;
      const lower: string = reason.toLowerCase();
      let detail: string = '';
      let status: GatewayStatus = GatewayStatus.FORBIDDEN;
      if (lower.indexOf('bad origin') >= 0) {
        detail = 'Hub 拒绝了 Origin（1008 bad origin）：WS 握手未携带同源 Origin 或自定义头被系统改写';
      } else if (lower.indexOf('unpaired') >= 0 || lower.indexOf('revoked') >= 0) {
        status = GatewayStatus.UNAUTHORIZED;
        detail = '设备未配对或已被解除（1008 ' + reason + '），请重新登录';
      } else {
        detail = 'Hub 拒绝了 WebSocket（1008 ' + (reason.length > 0 ? reason : 'policy') + '）';
      }
      this.setStatus(status, detail);
      if (this.callbacks.onAuthFailed !== undefined) {
        this.callbacks.onAuthFailed(status, detail);
      }
      return;
    }
    if (!this.running) {
      return;
    }
    // 其它关闭码（含 1011 / 1006→1000）：离线 + 指数退避重连
    this.scheduleReconnect('连接已断开（' + code.toString() + (reason.length > 0 ? ' ' + reason : '') + '）');
  }

  private handleSocketError(err: BusinessError, myAttempt: number): void {
    if (myAttempt !== this.attempt) {
      return;
    }
    const msg: string = err !== undefined && err !== null && err.message !== undefined ? err.message : '未知错误';
    this.scheduleReconnect('WebSocket 错误：' + msg);
  }

  private scheduleReconnect(detail: string): void {
    if (!this.running) {
      return;
    }
    this.cleanupSocket();
    this.beginBackoff(detail);
  }

  private beginBackoff(detail: string): void {
    if (!this.running) {
      return;
    }
    if (this.reconnectTimer !== -1) {
      return;
    }
    const shift: number = Math.min(this.retry, 5);
    const delay: number = Math.min(RECONNECT_MAX_MS, 1000 * Math.pow(2, shift));
    this.retry = Math.min(this.retry + 1, 6);
    const prefix: string = detail.length > 0 ? detail + '，' : '';
    this.setStatus(GatewayStatus.RECONNECTING,
      prefix + (delay / 1000).toString() + ' 秒后重连…');
    const scheduledAttempt: number = this.attempt;
    this.reconnectTimer = setTimeout((): void => {
      this.reconnectTimer = -1;
      if (this.running && scheduledAttempt === this.attempt) {
        this.connectOnce();
      }
    }, delay);
  }

  private failAuth(status: GatewayStatus, detail: string): void {
    this.running = false;
    if (this.reconnectTimer !== -1) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = -1;
    }
    this.cleanupSocket();
    this.setStatus(status, detail);
    if (this.callbacks.onAuthFailed !== undefined) {
      this.callbacks.onAuthFailed(status, detail);
    }
  }

  /**
   * 发送 JSON-RPC 请求：id → pending 映射，超时 reject 并删除 pending。
   * 默认 120s；session.resume 用 15s；ping 用 10s。
   */
  rpc(method: string, params: Object, timeoutMs: number = 120000): Promise<Record<string, Object>> {
    return new Promise<Record<string, Object>>((resolve, reject) => {
      if (!this.open || this.ws === null) {
        reject(new RpcError('WebSocket 未连接', 0, method));
        return;
      }
      const prefix: string = method === 'gateway.ping' ? 'hb' : 'm';
      const id: string = this.nextRpcId(prefix);
      const pending: PendingRpc = new PendingRpc();
      pending.method = method;
      pending.resolve = (value: Record<string, Object>): void => {
        resolve(value);
      };
      pending.reject = (err: RpcError): void => {
        reject(err);
      };
      const wait: number = timeoutMs > 0 ? timeoutMs : 120000;
      pending.timer = setTimeout((): void => {
        const p: PendingRpc | undefined = this.pending.get(id);
        if (p !== undefined) {
          this.pending.delete(id);
          p.reject(new RpcError('RPC 超时：' + method, 0, method));
        }
      }, wait);
      this.pending.set(id, pending);
      const request: RpcRequest = {
        jsonrpc: '2.0',
        id: id,
        method: method,
        params: params
      };
      this.sendObject(request).then((ok: boolean): void => {
        if (!ok) {
          const p: PendingRpc | undefined = this.pending.get(id);
          if (p !== undefined) {
            this.pending.delete(id);
            if (p.timer !== -1) {
              clearTimeout(p.timer);
            }
            p.reject(new RpcError('WebSocket 发送失败：' + method, 0, method));
          }
        }
      });
    });
  }

  private async sendObject(frame: Object): Promise<boolean> {
    const ws: webSocket.WebSocket | null = this.ws;
    if (!this.open || ws === null) {
      return false;
    }
    try {
      return await ws.send(JSON.stringify(frame));
    } catch (err) {
      return false;
    }
  }

  /** 形态 B：用同一个帧 id 回 result。 */
  async replyServer(id: string, result: Object): Promise<boolean> {
    const reply: RpcResult = {
      jsonrpc: '2.0',
      id: id,
      result: result
    };
    return await this.sendObject(reply);
  }

  /** 形态 B：回 error（未知服务端请求 / 无法回答）。 */
  async replyServerError(id: string, code: number, message: string): Promise<boolean> {
    const reply: RpcErrorReply = {
      jsonrpc: '2.0',
      id: id,
      error: {
        code: code,
        message: message
      }
    };
    return await this.sendObject(reply);
  }
}
