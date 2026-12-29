import type { ServerEntry } from "../types";
import { WEB_VERSION } from "./version";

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

/**
 * 规范化来源：协议小写、主机小写、去掉默认端口（:80/:443）与路径/尾斜杠。
 * 用 new URL(normalizeBase(raw)).origin；非法地址返回 ""。
 */
export function canonicalOrigin(raw: string): string {
  const base = normalizeBase(raw);
  if (!base) return "";
  try {
    return new URL(base).origin;
  } catch {
    return "";
  }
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

/**
 * 安卓壳：吊销某台电脑（来源）的授权缓存。仅当原生提供 revokeServer 时调用，失败静默。
 * 传规范化后的服务器地址；原生侧按 origin 处理。
 */
export function revokeServer(url: string) {
  try {
    const n = (window as any).HermesNative;
    if (!n || typeof n.revokeServer !== "function") return;
    const u = normalizeBase(String(url || ""));
    if (!u) return;
    n.revokeServer(canonicalOrigin(u) || u);
  } catch {}
}

function sortRecent(list: ServerEntry[]): ServerEntry[] {
  return [...list].sort((a, b) => (b.lastUsed || 0) - (a.lastUsed || 0));
}

function cleanServerEntry(x: any): ServerEntry | null {
  if (!x || typeof x !== "object") return null;
  const url = canonicalOrigin(String(x.url || "")) || normalizeBase(String(x.url || ""));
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
    if (location.hash.includes("servers=") || location.hash.includes("sel=")) {
      history.replaceState(null, "", location.pathname + location.search);
    }
  } catch {}
}

/** 来源页选中的那一台（目标 origin）机器：仅用于合并后覆盖该条目的 profile/name/username。 */
function readHandoffSelected(): { url: string; profile?: string; name?: string; username?: string } | null {
  try {
    const h = String(location.hash || "").replace(/^#/, "");
    if (!h) return null;
    const params = new URLSearchParams(h);
    const sel = params.get("sel");
    if (!sel) return null;
    const url = normalizeBase(sel);
    if (!url) return null;
    const out: { url: string; profile?: string; name?: string; username?: string } = { url };
    const p = params.get("selprofile");
    if (p != null && p.trim()) out.profile = p.trim();
    const n = params.get("selname");
    if (n) out.name = n.slice(0, 80);
    const un = params.get("selusername");
    if (un) out.username = un;
    return out;
  } catch {
    return null;
  }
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
      // 本地优先：已存在的本地条目不被来源页快照覆盖（只有本地缺失字段才用 incoming 补齐）
      byUrl.set(c.url, {
        ...old,
        id: old.id || c.id,
        name: old.name || c.name,
        username: old.username || c.username,
        profile: old.profile || c.profile,
        lastUsed: Math.max(Number(c.lastUsed) || 0, Number(old.lastUsed) || 0),
      });
    } else {
      byUrl.set(c.url, c);
    }
  }
  return sortRecent([...byUrl.values()]);
}

export function buildServerHandoffUrl(base: string, list: ServerEntry[], selected?: ServerEntry | null): string {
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
    let hash = "servers=" + encodeURIComponent(JSON.stringify(slim));
    if (selected) {
      const selUrl = normalizeBase(String(selected.url || ""));
      if (selUrl) {
        hash += "&sel=" + encodeURIComponent(selUrl);
        hash += "&selprofile=" + encodeURIComponent(String(selected.profile || "default").trim() || "default");
        if (selected.name) hash += "&selname=" + encodeURIComponent(String(selected.name).slice(0, 80));
        if (selected.username) hash += "&selusername=" + encodeURIComponent(String(selected.username));
      }
    }
    u.hash = hash;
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
    // 仅来源页明确选中的那台（目标 origin）应用其 profile/name/username；其余条目保持本地值
    const sel = readHandoffSelected();
    if (sel) {
      const selOrigin = canonicalOrigin(sel.url);
      const target =
        merged.find((s) => normalizeBase(s.url) === sel.url) ||
        (selOrigin ? merged.find((s) => canonicalOrigin(s.url) === selOrigin) : undefined);
      if (target) {
        if (sel.profile) target.profile = sel.profile;
        if (sel.name) target.name = sel.name;
        if (sel.username) target.username = sel.username;
      }
    }
    const origin = canonicalOrigin(location.origin);
    let mine = merged.find((s) => canonicalOrigin(s.url) === origin);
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

const WS_TICKET_TIMEOUT_MS = 10000;

/**
 * 取 WebSocket 连接票据：带客户端可取消超时（默认 10 秒），避免弱网/切机后一直停在「连接中」。
 * 401 表示登录过期；403 表示来源或策略拒绝（不能当登录过期处理，否则会循环跳登录）。
 */
export async function getWsTicket(
  base: string,
  opts?: { signal?: AbortSignal; timeoutMs?: number }
): Promise<string> {
  const ctl = new AbortController();
  const timeoutMs = Math.max(1000, Number(opts?.timeoutMs) || WS_TICKET_TIMEOUT_MS);
  let timedOut = false;
  const ext = opts?.signal;
  const onExternalAbort = () => {
    try {
      ctl.abort();
    } catch {}
  };
  if (ext) {
    if (ext.aborted) onExternalAbort();
    else ext.addEventListener("abort", onExternalAbort, { once: true });
  }
  const timer = setTimeout(() => {
    timedOut = true;
    try {
      ctl.abort();
    } catch {}
  }, timeoutMs);
  try {
    const r = await apiFetch(base, "/api/auth/ws-ticket", { method: "POST", signal: ctl.signal });
    if (r.status === 401 || r.status === 403) {
      const e: any = new Error(r.status === 401 ? "登录已过期" : "这台电脑的登录入口没开放");
      e.code = r.status === 401 ? "unauthorized" : "forbidden";
      throw e;
    }
    if (!r.ok) throw new Error(`取连接票据失败 ${r.status}`);
    const j = await r.json();
    if (!j.ticket) throw new Error("连接票据为空");
    return j.ticket as string;
  } catch (e: any) {
    if (e?.code === "unauthorized" || e?.code === "forbidden") throw e;
    if (timedOut) {
      const err: any = new Error(`取连接票据超时（${Math.round(timeoutMs / 1000)} 秒），请检查当前电脑网络后重试`);
      err.code = "timeout";
      throw err;
    }
    if (ext?.aborted || e?.name === "AbortError") {
      const err: any = new Error("已取消取票");
      err.code = "aborted";
      throw err;
    }
    throw e;
  } finally {
    clearTimeout(timer);
    if (ext) ext.removeEventListener("abort", onExternalAbort);
  }
}

/** 登录过期：整页回这台电脑的中文登录页（Hub 的 /hub/login），登录后回到当前页。仅 401 调用；403（来源/策略拒绝）不能跳，否则会循环 */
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
const CLIENT_VERSION = WEB_VERSION;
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
  private ticketCtl: AbortController | null = null;
  private connectingWs: WebSocket | null = null;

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

  /** 首次连接失败后立刻重试（而不是永远停住）；401/403/主动取消不自动重连 */
  retryNow() {
    this.retry = 0;
    clearTimeout(this.reconnectTimer);
    this.open().catch((e: any) => {
      if (this.shouldReconnect(e)) this.scheduleReconnect();
    });
  }

  private closedError(): Error {
    const e: any = new Error("已关闭");
    e.code = "closed";
    return e;
  }

  private shouldReconnect(e: any): boolean {
    const code = e?.code;
    return (
      !this.closedByUser &&
      code !== "unauthorized" &&
      code !== "forbidden" &&
      code !== "aborted" &&
      code !== "closed"
    );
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
    let p: Promise<void>;
    p = (async () => {
      const ticketCtl = new AbortController();
      this.ticketCtl = ticketCtl;
      let ticket: string;
      try {
        ticket = await getWsTicket(this.base, { signal: ticketCtl.signal, timeoutMs: 10000 });
      } catch (e: any) {
        const wasCurrent = this.ticketCtl === ticketCtl;
        if (wasCurrent) this.ticketCtl = null;
        if (!wasCurrent || this.closedByUser) throw this.closedError();
        // 只有 401 才标 unauthorized 触发重新登录；403（来源/策略拒绝）与超时等只标离线，不循环跳登录
        if (e?.code === "unauthorized") this.setStatus("unauthorized");
        else this.setStatus("offline");
        throw e;
      }
      if (this.ticketCtl === ticketCtl) this.ticketCtl = null;
      if (this.closedByUser) throw this.closedError();
      const url = wsUrl(this.base, ticket, this.profile);
      await new Promise<void>((resolve, reject) => {
        let settled = false;
        const ws = new WebSocket(url);
        this.connectingWs = ws;
        const clearConnecting = () => {
          if (this.connectingWs === ws) this.connectingWs = null;
        };
        const to = window.setTimeout(() => {
          if (!settled) {
            settled = true;
            clearConnecting();
            try { ws.close(); } catch {}
            this.setStatus("offline");
            reject(new Error("连接超时"));
          }
        }, 10000);

        ws.onopen = () => {
          if (settled) return;
          if (this.closedByUser) {
            settled = true;
            clearTimeout(to);
            clearConnecting();
            try { ws.close(); } catch {}
            reject(this.closedError());
            return;
          }
          settled = true;
          clearTimeout(to);
          clearConnecting();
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
          clearConnecting();
          this.setStatus("offline");
          reject(new Error("连接失败"));
        };
        ws.onclose = (e) => {
          clearConnecting();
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
      if (this.openPromise === p) this.openPromise = null;
    });
    this.openPromise = p;
    return p;
  }

  /** 切回前台时调用：连接已死就立刻重连，还活着就立刻补一次心跳 */
  resume() {
    const ws = this.ws;
    if (!ws || ws.readyState === WebSocket.CLOSED || ws.readyState === WebSocket.CLOSING) {
      this.retry = 0;
      this.open().catch((e: any) => {
        if (this.shouldReconnect(e)) this.scheduleReconnect();
      });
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
      if (this.closedByUser) return;
      this.open().catch((e: any) => {
        if (this.shouldReconnect(e)) this.scheduleReconnect();
      });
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
    // 切机/卸载：中止仍在等待的取票请求与连接中的 socket，旧请求的迟到结果不得落到新连接
    try { this.ticketCtl?.abort(); } catch {}
    this.ticketCtl = null;
    try { this.connectingWs?.close(); } catch {}
    this.connectingWs = null;
    this.openPromise = null;
    this.failPending(new Error("已关闭"));
    try { this.ws?.close(); } catch {}
    this.ws = null;
    this.setStatus("idle");
  }
}
