import type { ServerEntry } from "../types";

const LS_SERVERS = "hermes.servers.v1";
const LS_CURRENT = "hermes.current.v1";

// localStorage 可能因隐私模式/配额/存储被关直接抛异常：全部走这里回退到内存，不让读取路径炸白屏
const memLs = new Map<string, string>();
function lsGet(key: string): string | null {
  try {
    const v = localStorage.getItem(key);
    if (v != null) return v;
  } catch {}
  return memLs.has(key) ? memLs.get(key)! : null;
}
function lsSet(key: string, val: string) {
  memLs.set(key, val);
  try {
    localStorage.setItem(key, val);
  } catch {}
}

export function uid(): string {
  return Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-4);
}

export function normalizeBase(raw: string): string {
  let s = (raw || "").trim();
  if (!s) return "";
  if (!/^https?:\/\//i.test(s)) s = "http://" + s;
  return s.replace(/\/+$/, "");
}

const SHARED_KEY = "servers_v1";

// 安卓壳：原生 SharedPreferences 里存一份跨 origin 共用的服务器列表
function nativeShared(): any {
  const n = (window as any).HermesNative;
  return n && typeof n.getShared === "function" && typeof n.setShared === "function" ? n : null;
}

function readSharedServers(): ServerEntry[] | null {
  const n = nativeShared();
  if (!n) return null;
  try {
    const raw = n.getShared(SHARED_KEY);
    if (!raw) return null;
    const list = JSON.parse(raw);
    if (Array.isArray(list)) return list.filter((x: any) => x && x.url);
  } catch {}
  return null;
}

function writeSharedServers(list: ServerEntry[]) {
  const n = nativeShared();
  if (!n) return;
  try {
    n.setShared(SHARED_KEY, JSON.stringify(list));
  } catch {}
}

function sortRecent(list: ServerEntry[]): ServerEntry[] {
  return [...list].sort((a, b) => (b.lastUsed || 0) - (a.lastUsed || 0));
}

function cleanServerEntry(x: any): ServerEntry | null {
  if (!x || typeof x !== "object") return null;
  const url = normalizeBase(String(x.url || ""));
  if (!url) return null;
  return {
    id: String(x.id || uid()),
    name: String(x.name || "").slice(0, 80) || url.replace(/^https?:\/\//, ""),
    url,
    username: x.username ? String(x.username) : undefined,
    profile: String(x.profile || "default").trim() || "default",
    lastUsed: Number(x.lastUsed) || 0,
  };
}

// 浏览器/PWA 没有原生共享列表：换电脑时把服务器清单放进 URL 片段带过去，目标 origin 读取后合并
function readHandoffServers(): ServerEntry[] | null {
  try {
    const h = String(location.hash || "").replace(/^#/, "");
    if (!h) return null;
    const raw = new URLSearchParams(h).get("servers");
    if (!raw) return null;
    const arr = JSON.parse(raw);
    if (!Array.isArray(arr)) return null;
    const list = arr.map(cleanServerEntry).filter(Boolean) as ServerEntry[];
    return list.length ? list : null;
  } catch {
    return null;
  }
}

function clearHandoffHash() {
  try {
    if (location.hash.includes("servers=")) {
      history.replaceState(null, "", location.pathname + location.search);
    }
  } catch {}
}

function mergeServerLists(local: ServerEntry[], incoming: ServerEntry[]): ServerEntry[] {
  const byUrl = new Map<string, ServerEntry>();
  for (const s of local) {
    const c = cleanServerEntry(s);
    if (c) byUrl.set(c.url, c);
  }
  for (const s of incoming) {
    const c = cleanServerEntry(s);
    if (!c) continue;
    const old = byUrl.get(c.url);
    if (old) {
      byUrl.set(c.url, {
        ...c,
        id: old.id || c.id,
        name: c.name || old.name,
        username: c.username || old.username,
        profile: c.profile || old.profile,
        lastUsed: Math.max(Number(c.lastUsed) || 0, Number(old.lastUsed) || 0),
      });
    } else {
      byUrl.set(c.url, c);
    }
  }
  return sortRecent([...byUrl.values()]);
}

export function buildServerHandoffUrl(base: string, list: ServerEntry[]): string {
  const u = new URL(base.endsWith("/") ? base : base + "/");
  try {
    const slim = list.map((s) => ({
      id: s.id,
      name: s.name,
      url: normalizeBase(s.url),
      username: s.username,
      profile: s.profile || "default",
      lastUsed: s.lastUsed || 0,
    }));
    u.hash = "servers=" + encodeURIComponent(JSON.stringify(slim));
  } catch {}
  return u.toString();
}

export function loadServers(): ServerEntry[] {
  const handoff = readHandoffServers();
  let list: ServerEntry[] | null = null;
  // 1) 原生共享列表优先（切换电脑后，另一台 origin 也看到同一份列表）
  const shared = readSharedServers();
  if (shared && shared.length) {
    list = sortRecent(shared);
    lsSet(LS_SERVERS, JSON.stringify(list));
  } else {
    try {
      const raw = lsGet(LS_SERVERS);
      if (raw) {
        const arr = JSON.parse(raw) as ServerEntry[];
        if (Array.isArray(arr) && arr.length) list = sortRecent(arr);
      }
    } catch {}
  }
  if (handoff && handoff.length) {
    const merged = mergeServerLists(list || [], handoff);
    const origin = normalizeBase(location.origin);
    let mine = merged.find((s) => normalizeBase(s.url) === origin);
    if (!mine) {
      mine = { id: uid(), name: location.hostname, url: location.origin, profile: "default", lastUsed: Date.now() };
      merged.push(mine);
    }
    const sorted = sortRecent(merged);
    saveServers(sorted);
    lsSet(LS_CURRENT, mine.id);
    clearHandoffHash();
    return sorted;
  }
  if (list && list.length) {
    writeSharedServers(list);
    return list;
  }
  // 首次运行：当前页面就是一台服务器的托管页
  if (location.protocol === "http:" || location.protocol === "https:") {
    const s: ServerEntry = {
      id: uid(),
      name: location.hostname,
      url: location.origin,
      profile: "default",
      lastUsed: Date.now(),
    };
    try {
      saveServers([s]);
      lsSet(LS_CURRENT, s.id);
    } catch {}
    return [s];
  }
  return [];
}

export function saveServers(list: ServerEntry[]) {
  lsSet(LS_SERVERS, JSON.stringify(list));
  writeSharedServers(list);
}

export function getCurrentId(): string {
  return lsGet(LS_CURRENT) || "";
}

export function setCurrentId(id: string) {
  lsSet(LS_CURRENT, id);
}

export function currentBase(): string {
  const list = loadServers();
  const id = getCurrentId();
  const s = list.find((x) => x.id === id) || list[0];
  return s ? normalizeBase(s.url) : "";
}

export function wsUrl(base: string, ticket: string, profile: string): string {
  const u = new URL(base);
  const proto = u.protocol === "https:" ? "wss:" : "ws:";
  return `${proto}//${u.host}/api/ws?ticket=${encodeURIComponent(ticket)}&profile=${encodeURIComponent(profile)}`;
}

let apiProfile = "default";

export function setApiProfile(p?: string | null) {
  apiProfile = String(p || "default").trim() || "default";
}

export async function apiFetch(
  base: string,
  path: string,
  init: RequestInit = {}
): Promise<Response> {
  // 多 profile 托管的电脑：REST 默认按 profile 作用域走，避免读写到 default 的数据
  let p = path;
  if (!/[?&]profile=/.test(p)) {
    p += (p.includes("?") ? "&" : "?") + "profile=" + encodeURIComponent(apiProfile);
  }
  const r = await fetch(base + p, {
    credentials: "include",
    ...init,
    headers: {
      Accept: "application/json",
      "X-Hub-Client": "1",
      // 只有字符串 body（JSON）才声明 Content-Type；FormData/Blob 交给运行时自己带 boundary
      ...(typeof init.body === "string" ? { "Content-Type": "application/json" } : {}),
      ...(init.headers || {}),
    },
  });
  return r;
}

export async function login(base: string, username: string, password: string): Promise<void> {
  const r = await fetch(base + "/auth/password-login", {
    method: "POST",
    credentials: "include",
    headers: { "Content-Type": "application/json", Accept: "application/json", "X-Hub-Client": "1" },
    body: JSON.stringify({ provider: "basic", username, password, next: "/" }),
  });
  if (r.status === 401) throw new Error("用户名或密码不对");
  if (!r.ok) {
    let detail = "";
    try {
      detail = (await r.text()).slice(0, 200);
    } catch {}
    throw new Error(`登录失败 ${r.status} ${detail}`);
  }
  // 某些实现会 302 到 next；fetch 会跟随，最终 200 即视为成功
}

export async function checkAlive(base: string, timeoutMs = 2500): Promise<boolean> {
  const ctl = new AbortController();
  const t = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const r = await fetch(base + "/api/status", { signal: ctl.signal, credentials: "omit" });
    return r.ok;
  } catch {
    return false;
  } finally {
    clearTimeout(t);
  }
}

export async function getWsTicket(base: string): Promise<string> {
  const r = await apiFetch(base, "/api/auth/ws-ticket", { method: "POST" });
  if (r.status === 401 || r.status === 403) {
    const e: any = new Error(r.status === 401 ? "登录已过期" : "这台电脑的登录入口没开放");
    e.code = r.status === 401 ? "unauthorized" : "forbidden";
    throw e;
  }
  if (!r.ok) throw new Error(`取连接票据失败 ${r.status}`);
  const j = await r.json();
  if (!j.ticket) throw new Error("连接票据为空");
  return j.ticket as string;
}

/** 登录过期：整页回这台电脑的中文登录页（Hub 的 /hub/login），登录后回到当前页 */
export function redirectLogin() {
  if (location.pathname.startsWith("/hub/login")) return;
  const next = encodeURIComponent(location.pathname + location.search);
  location.href = "/hub/login?next=" + next;
}

type Pending = {
  resolve: (v: any) => void;
  reject: (e: Error) => void;
  timer: number;
};

export type ConnStatus = "idle" | "connecting" | "online" | "offline" | "unauthorized";

// 客户端声明（client.capabilities）：每次 WS 建立（含自动重连）都要重发，网关按连接记录 server_requests
const CLIENT_NAME = "hermes-mobile";
const CLIENT_VERSION = "0.25.7";
const CLIENT_KIND = "mobile";
const CAPABILITIES_TIMEOUT_MS = 8000;

export class HermesRpc {
  base: string;
  profile: string;
  private ws: WebSocket | null = null;
  private pending = new Map<string, Pending>();
  private seq = 0;
  private listeners = new Set<(ev: any) => void>();
  private statusListeners = new Set<(s: ConnStatus) => void>();
  private requestListeners = new Set<(req: any) => void>();
  private capabilityListeners = new Set<(res: any) => void>();
  private status: ConnStatus = "idle";
  private openPromise: Promise<void> | null = null;
  private retry = 0;
  private closedByUser = false;
  private reconnectTimer = 0;
  private heartbeatTimer = 0;
  private lastPong = 0;

  constructor(base: string, profile = "default") {
    this.base = normalizeBase(base);
    this.profile = profile;
  }

  onEvent(cb: (ev: any) => void): () => void {
    this.listeners.add(cb);
    return () => this.listeners.delete(cb);
  }

  /** 4401/4403 后分清「设备被撤销」与「网关登录过期」：只问 Hub 设备态，不盲目跳登录页（避免循环登录） */
  private probeAuthFailure(): void {
    void (async () => {
      try {
        const r = await fetch("/hub/me", { credentials: "include", cache: "no-store" });
        if (!r.ok) return; // Hub 不可达/异常：保持当前提示，不跳转
        const j: any = await r.json().catch(() => null);
        if (!j || typeof j !== "object") return;
        if (j.paired === false) {
          // 设备已被撤销：需要重新在电脑端配对
          const next = encodeURIComponent(location.pathname + location.search);
          location.href = `/hub/login?need=pair&next=${next}`;
        }
        // paired 仍为 true：属于网关登录过期，留在页内显示「登录已过期」，用户点重新登录即可
      } catch {
        // 断网：不改状态、不跳转
      }
    })();
  }

  onStatus(cb: (s: ConnStatus) => void): () => void {
    this.statusListeners.add(cb);
    cb(this.status);
    return () => this.statusListeners.delete(cb);
  }

  /** 服务端→客户端请求（approval / clarify 等，帧带 method + id） */
  onRequest(cb: (req: any) => void): () => void {
    this.requestListeners.add(cb);
    return () => this.requestListeners.delete(cb);
  }

  /** 每次连接（含自动重连）client.capabilities 的应答（canonical_clarify_batch 等以本次连接为准） */
  onCapabilities(cb: (res: any) => void): () => void {
    this.capabilityListeners.add(cb);
    return () => this.capabilityListeners.delete(cb);
  }

  /**
   * 每个新 WS 建好后立刻声明能力：网关按「连接」记录 server_requests
   * （tui_gateway/server_requests.py::advertise / connection_capabilities.py）。
   * 不重发的话重连后的连接会被当成不能答 server→client 请求：batch clarify 直接 undelivered、审批无人可答。
   * 每个 socket 的 onopen 只调用一次；必须在任何 session.resume 之前发出。
   */
  private declareCapabilities(ws: WebSocket) {
    const id = "m" + ++this.seq;
    const timer = window.setTimeout(() => {
      this.pending.delete(id);
    }, CAPABILITIES_TIMEOUT_MS);
    this.pending.set(id, {
      resolve: (res: any) => {
        this.capabilityListeners.forEach((cb) => {
          try {
            cb(res);
          } catch {}
        });
      },
      reject: () => {},
      timer,
    });
    try {
      ws.send(
        JSON.stringify({
          jsonrpc: "2.0",
          id,
          method: "client.capabilities",
          params: {
            server_requests: true,
            client: { name: CLIENT_NAME, version: CLIENT_VERSION, kind: CLIENT_KIND },
          },
        })
      );
    } catch {
      clearTimeout(timer);
      this.pending.delete(id);
    }
  }

  /** 用请求帧里的同一个 id 回 result；连接不可用或发送失败直接抛错，让调用方保留卡片并显示错误 */
  respond(id: string, result: any) {
    const ws = this.ws;
    if (!ws || ws.readyState !== WebSocket.OPEN) throw new Error("未连接，答复未发送");
    ws.send(JSON.stringify({ jsonrpc: "2.0", id, result }));
  }

  /** 首次连接失败后立刻重试（而不是永远停住） */
  retryNow() {
    this.retry = 0;
    clearTimeout(this.reconnectTimer);
    this.open().catch(() => this.scheduleReconnect());
  }

  private setStatus(s: ConnStatus) {
    if (this.status === s) return;
    this.status = s;
    this.statusListeners.forEach((cb) => cb(s));
  }

  async open(): Promise<void> {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) return;
    if (this.openPromise) return this.openPromise;
    this.closedByUser = false;
    this.setStatus("connecting");
    this.openPromise = (async () => {
      let ticket: string;
      try {
        ticket = await getWsTicket(this.base);
      } catch (e: any) {
        if (e?.code === "unauthorized" || e?.code === "forbidden") this.setStatus("unauthorized");
        throw e;
      }
      const url = wsUrl(this.base, ticket, this.profile);
      await new Promise<void>((resolve, reject) => {
        let settled = false;
        const ws = new WebSocket(url);
        const to = window.setTimeout(() => {
          if (!settled) {
            settled = true;
            try { ws.close(); } catch {}
            reject(new Error("连接超时"));
          }
        }, 10000);

        ws.onopen = () => {
          if (settled) return;
          if (this.closedByUser) {
            settled = true;
            clearTimeout(to);
            try { ws.close(); } catch {}
            reject(new Error("已关闭"));
            return;
          }
          settled = true;
          clearTimeout(to);
          this.ws = ws;
          this.retry = 0;
          this.lastPong = Date.now();
          this.startHeartbeat();
          // 每次连接（含自动重连）都在 onopen 里重发一次能力声明，早于 store 的 session.resume
          this.declareCapabilities(ws);
          this.setStatus("online");
          resolve();
        };
        ws.onerror = () => {
          if (settled) return;
          settled = true;
          clearTimeout(to);
          reject(new Error("连接失败"));
        };
        ws.onclose = (e) => {
          const isCurrent = this.ws === ws;
          if (isCurrent) {
            this.ws = null;
            this.stopHeartbeat();
          } else {
            // 旧 socket 的回调：已经 settle 或已有更新的连接时，不允许动任何 ws/状态/心跳
            if (settled) return;
            if (this.ws) return;
            settled = true;
            clearTimeout(to);
            if (e.code === 4401 || e.code === 4403) {
              this.setStatus("unauthorized");
              this.probeAuthFailure();
            }
            reject(new Error(e.code === 4401 || e.code === 4403 ? "没有权限" : `连接关闭 ${e.code}`));
            return;
          }
          if (!settled) {
            settled = true;
            clearTimeout(to);
            if (e.code === 4401 || e.code === 4403) {
              this.setStatus("unauthorized");
              this.probeAuthFailure();
            }
            reject(new Error(e.code === 4401 || e.code === 4403 ? "没有权限" : `连接关闭 ${e.code}`));
            return;
          }
          if (e.code === 4401 || e.code === 4403) {
            this.setStatus("unauthorized");
            this.probeAuthFailure();
            this.failPending(new Error(e.code === 4401 ? "登录已过期" : "没有权限"));
            return;
          }
          this.setStatus("offline");
          this.failPending(new Error("连接已断开"));
          if (!this.closedByUser) this.scheduleReconnect();
        };
        ws.onmessage = (e) => this.onMessage(e.data, ws);
      });
    })().finally(() => {
      this.openPromise = null;
    });
    return this.openPromise;
  }

  /** 切回前台时调用：连接已死就立刻重连，还活着就立刻补一次心跳 */
  resume() {
    const ws = this.ws;
    if (!ws || ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
      this.retry = 0;
      this.open().catch(() => this.scheduleReconnect());
      return;
    }
    if (ws.readyState === WebSocket.OPEN) {
      // 后台 timer 被节流，lastPong 很可能已是旧值：长时间没包就直接重连
      if (Date.now() - this.lastPong > 30000) {
        try { ws.close(); } catch {}
        return;
      }
      ws.send(JSON.stringify({ jsonrpc: "2.0", id: "hb" + Date.now(), method: "gateway.ping", params: {} }));
    }
  }

  private startHeartbeat() {
    this.stopHeartbeat();
    this.heartbeatTimer = window.setInterval(() => {
      const ws = this.ws;
      if (ws && ws.readyState === WebSocket.OPEN) {
        // 15s 心跳：服务端在 read loop 里直接回 {ok:true}，不占 dispatcher
        ws.send(JSON.stringify({ jsonrpc: "2.0", id: "hb" + Date.now(), method: "gateway.ping", params: {} }));
        // 60s 没有任何回包视为假死，主动断开触发重连
        if (Date.now() - this.lastPong > 60000) {
          try { ws.close(); } catch {}
        }
      }
    }, 15000);
  }

  private stopHeartbeat() {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = 0;
    }
  }

  private scheduleReconnect() {
    clearTimeout(this.reconnectTimer);
    const delay = Math.min(30000, 1000 * Math.pow(2, this.retry++));
    this.reconnectTimer = window.setTimeout(() => {
      this.open().catch(() => this.scheduleReconnect());
    }, delay);
  }

  private failPending(err: Error) {
    this.pending.forEach((p) => {
      clearTimeout(p.timer);
      p.reject(err);
    });
    this.pending.clear();
  }

  private onMessage(data: string, from?: WebSocket) {
    if (from && this.ws && from !== this.ws) return;
    let m: any;
    try {
      m = JSON.parse(data);
    } catch {
      return;
    }
    if (m.id && this.pending.has(m.id)) {
      const p = this.pending.get(m.id)!;
      this.pending.delete(m.id);
      clearTimeout(p.timer);
      if (m.error) p.reject(new Error(m.error.message || "RPC 错误"));
      else p.resolve(m.result || {});
      return;
    }
    if (m.method === "event") {
      this.lastPong = Date.now();
      this.listeners.forEach((cb) => {
        try { cb(m.params); } catch {}
      });
      return;
    }
    // 服务端→客户端请求：{id, method:"approval"|"clarify", params}，要用同 id 回 result
    if (typeof m.method === "string" && m.id !== undefined && !("result" in m) && !("error" in m)) {
      this.lastPong = Date.now();
      this.requestListeners.forEach((cb) => {
        try { cb({ id: m.id, method: m.method, params: m.params || {} }); } catch {}
      });
      return;
    }
    // 心跳应答（id 以 hb 开头）只刷新存活时间
    if (typeof m.id === "string" && m.id.startsWith("hb")) {
      this.lastPong = Date.now();
    }
  }

  async call<T = any>(method: string, params: Record<string, any> = {}, timeoutMs = 120000): Promise<T> {
    await this.open();
    const ws = this.ws;
    if (!ws || ws.readyState !== WebSocket.OPEN) throw new Error("未连接");
    const id = "m" + ++this.seq;
    return new Promise<T>((resolve, reject) => {
      const timer = window.setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`${method} 超时`));
      }, timeoutMs);
      this.pending.set(id, { resolve, reject, timer });
      try {
        ws.send(JSON.stringify({ jsonrpc: "2.0", id, method, params }));
      } catch (err) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(err as Error);
      }
    });
  }

  close() {
    this.closedByUser = true;
    clearTimeout(this.reconnectTimer);
    this.failPending(new Error("已关闭"));
    try { this.ws?.close(); } catch {}
    this.ws = null;
    this.setStatus("idle");
  }
}
