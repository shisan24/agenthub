import { useEffect, useRef, useState } from "react";
import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { useStore } from "../store";
import { apiFetch } from "../lib/api";
import SubPage, { EmptyState, InlineBanner, ScopeNote } from "./SubPage";
import { AnimatePresence, Pressable, motion, risePresence, useMotionPrefs } from "./motion";
import { Icon, IconButton, Spinner } from "./ui";

const META_PREFIX = "\u0000HERMES_TERMINAL_META:";

const TERM_KEYS: [string, string][] = [
  ["清屏", "cls\r"],
  ["Tab", "\t"],
  ["Esc", "\u001b"],
  ["回车", "\r"],
];

type TermStatus = "connecting" | "open" | "closed" | "error";

type TermMeta = {
  shell?: string;
  terminalId?: string;
  cwd?: string;
  reconnected?: boolean;
  truncated?: boolean;
  closed?: boolean;
};

export default function TerminalScreen() {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const sessionId = useStore((s) => s.sessionId);
  const sessions = useStore((s) => s.sessions);
  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const profile = String(srv?.profile || "default").trim() || "default";
  const sessionMeta = sessions.find((x: any) => x.id === sessionId);
  const initialCwd = String(sessionMeta?.cwd || "").trim();

  const [nonce, setNonce] = useState(0);
  const [status, setStatus] = useState<TermStatus>("connecting");
  const [meta, setMeta] = useState<TermMeta>({});
  const [err, setErr] = useState("");
  const prefs = useMotionPrefs();

  const wrapRef = useRef<HTMLDivElement | null>(null);
  const wsRef = useRef<WebSocket | null>(null);

  useEffect(() => {
    if (!srv || !wrapRef.current) return;
    let disposed = false;
    let fitTimer: number | undefined;
    const term = new Terminal({
      cursorBlink: true,
      fontSize: 12,
      fontFamily: '"Cascadia Mono", "Consolas", "SFMono-Regular", "Microsoft YaHei Mono", "Microsoft YaHei", "Noto Sans Mono CJK SC", "Noto Sans CJK SC", "Noto Sans SC", monospace',
      scrollback: 3000,
      convertEol: false,
      theme: {
        background: "#0b0f14",
        foreground: "#e6edf3",
        cursor: "#7dd3fc",
        selectionBackground: "#334155",
        black: "#0b0f14",
        red: "#f87171",
        green: "#4ade80",
        yellow: "#facc15",
        blue: "#60a5fa",
        magenta: "#c084fc",
        cyan: "#22d3ee",
        white: "#e6edf3",
        brightBlack: "#64748b",
        brightRed: "#fca5a5",
        brightGreen: "#86efac",
        brightYellow: "#fde047",
        brightBlue: "#93c5fd",
        brightMagenta: "#d8b4fe",
        brightCyan: "#67e8f9",
        brightWhite: "#ffffff",
      },
    });
    const fit = new FitAddon();
    term.loadAddon(fit);
    term.open(wrapRef.current);

    const sendFrame = (data: string) => {
      const ws = wsRef.current;
      if (ws && ws.readyState === WebSocket.OPEN) ws.send(data);
    };
    const sendResize = () => {
      if (disposed) return;
      const ws = wsRef.current;
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(`\x1b[RESIZE:${term.cols};${term.rows}]`);
      }
    };
    const fitAndResize = () => {
      if (disposed) return;
      try {
        fit.fit();
      } catch {}
      sendResize();
    };
    const timer = window.setTimeout(() => {
      fitAndResize();
      if (disposed) return;
      setStatus("connecting");
      setErr("");
      void (async () => {
        try {
          // 一次性 ticket 走 REST（由 apiFetch 自动带 profile）；真正的登录凭据只在 HTTP cookie 里，
          // 进 WebSocket 时换成 hermes-gateway-ticket.<ticket> 子协议，不进 URL。
          const tr = await apiFetch(srv.url, "/api/webapp/socket-ticket?socket=host-terminal", {
            method: "POST",
          });
          if (disposed) return;
          let tj: any = {};
          try { tj = await tr.json(); } catch {}
          const ticket = typeof tj?.ticket === "string" ? tj.ticket : "";
          if (!tr.ok || !ticket) {
            const detail =
              typeof tj?.detail === "string"
                ? tj.detail
                : tr.status === 401 || tr.status === 403
                  ? "登录已过期或没有权限"
                  : tr.status
                    ? `服务返回 ${tr.status}`
                    : "没有拿到终端票据";
            setErr(detail);
            setStatus("error");
            return;
          }
          if (disposed) return;
          const u = new URL(srv.url);
          const wsProto = u.protocol === "https:" ? "wss:" : "ws:";
          const q = new URLSearchParams({
            profile,
            cols: String(term.cols),
            rows: String(term.rows),
          });
          if (initialCwd) q.set("cwd", initialCwd);
          const wsUrl = `${wsProto}//${u.host}/api/host-terminal?${q.toString()}`;
          const ws = new WebSocket(wsUrl, [
            "hermes-gateway-v1",
            `hermes-gateway-ticket.${ticket}`,
          ]);
          ws.binaryType = "arraybuffer";
          wsRef.current = ws;
          ws.onopen = () => {
            if (disposed) return;
            setStatus("open");
            fitAndResize();
          };
          ws.onmessage = (ev) => {
            if (disposed) return;
            const data = ev.data;
            if (typeof data === "string") {
              if (data.startsWith(META_PREFIX)) {
                try {
                  const m = JSON.parse(data.slice(META_PREFIX.length)) as TermMeta;
                  setMeta(m);
                  if (m.closed) {
                    setStatus("closed");
                    term.write("\r\n[终端已关闭]\r\n");
                  }
                } catch {}
              } else if (data) {
                term.write(data);
              }
              return;
            }
            const writeBuf = (buf: ArrayBuffer) => {
              if (!disposed) term.write(new Uint8Array(buf));
            };
            if (data instanceof ArrayBuffer) writeBuf(data);
            else if (typeof Blob !== "undefined" && data instanceof Blob) {
              data.arrayBuffer().then(writeBuf).catch(() => {});
            }
          };
          ws.onerror = () => {
            if (disposed) return;
            setStatus("error");
            setErr("终端连接失败，请检查网络后重试");
          };
          ws.onclose = (ev) => {
            if (disposed) return;
            setStatus((s) => (s === "error" ? s : "closed"));
            if (ev.code && ev.code !== 1000 && ev.code !== 1005) {
              setErr((e) => e || `终端已断开（${ev.code}）`);
            }
          };
        } catch {
          if (disposed) return;
          setStatus("error");
          setErr("连不上电脑");
        }
      })();
    }, 0);

    const dataSub = term.onData((d) => sendFrame(d));
    const resizeSub = term.onResize(() => sendResize());
    const ro = new ResizeObserver(() => {
      if (fitTimer) window.clearTimeout(fitTimer);
      fitTimer = window.setTimeout(fitAndResize, 100);
    });
    if (wrapRef.current) ro.observe(wrapRef.current);

    return () => {
      disposed = true;
      window.clearTimeout(timer);
      if (fitTimer) window.clearTimeout(fitTimer);
      dataSub.dispose();
      resizeSub.dispose();
      ro.disconnect();
      const ws = wsRef.current;
      wsRef.current = null;
      if (ws) {
        ws.onopen = null;
        ws.onmessage = null;
        ws.onerror = null;
        ws.onclose = null;
        try { ws.close(); } catch {}
      }
      try { term.dispose(); } catch {}
    };
  }, [srv?.url, profile, initialCwd, nonce]);

  const send = (data: string) => {
    const ws = wsRef.current;
    if (ws && ws.readyState === WebSocket.OPEN) ws.send(data);
  };
  const statusText =
    status === "connecting"
      ? "连接中…"
      : status === "open"
        ? "已连接"
        : status === "closed"
          ? "已断开"
          : "连接失败";
  const sub = srv
    ? `${srv.name || srv.url} · ${profile}${meta.shell ? ` · ${meta.shell}` : ""}`
    : "未连接";

  const dotColor =
    status === "open" ? "#5CD8F2" : status === "connecting" ? "#FFC477" : status === "error" ? "#FFAAA4" : "#8FA6B8";
  const cwd = meta.cwd || initialCwd || "~";

  return (
    <SubPage
      title="终端"
      sub={sub}
      action={<IconButton icon="refresh" label="重连" onClick={() => setNonce((n) => n + 1)} />}
    >
      {!srv && (
        <EmptyState
          icon="computer"
          title="未连接电脑"
          text="先在「电脑」里添加并登录一台 Hermes 服务器。"
        />
      )}
      {srv && (
        <>
          <div
            className="n-term-bar"
            style={{
              display: "flex",
              flexDirection: "column",
              alignItems: "stretch",
              gap: 6,
              margin: "0 12px",
              padding: "8px 10px 8px 12px",
              borderRadius: "14px 14px 0 0",
              background: "#0E151D",
              border: "1px solid #263645",
              borderBottom: "none",
              color: "#A7B8C6",
            }}
          >
            <div style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0 }}>
            <span
              className={`n-term-dot ${status}`}
              aria-hidden="true"
              style={{
                width: 9,
                height: 9,
                flex: "0 0 auto",
                background: dotColor,
                boxShadow: `0 0 0 3px color-mix(in srgb, ${dotColor} 22%, transparent)`,
              }}
            />
            <span
              className="n-term-status"
              role="status"
              aria-live="polite"
              style={{
                flex: "0 0 auto",
                color: "#EDF4FA",
                fontFamily: "var(--ah-font-mono)",
                fontSize: 12.5,
                fontWeight: 600,
                letterSpacing: "0.01em",
              }}
            >
              {statusText}
            </span>
            {meta.reconnected && status === "open" ? (
              <span
                style={{
                  flex: "0 0 auto",
                  display: "inline-flex",
                  alignItems: "center",
                  height: 20,
                  padding: "0 7px",
                  borderRadius: 999,
                  background: "transparent",
                  border: "1px solid #2F4558",
                  color: "#8FA6B8",
                  fontSize: 10.5,
                  fontWeight: 600,
                }}
              >
                重连成功
              </span>
            ) : null}
            {meta.truncated ? (
              <span style={{ flex: "0 0 auto", fontSize: 10.5, color: "#FFC477" }}>输出已截断</span>
            ) : null}
            {status !== "open" ? (
              <Pressable
                type="button"
                aria-label="重连终端"
                onClick={() => setNonce((n) => n + 1)}
                style={{
                  flex: "0 0 auto",
                  height: 44,
                  minHeight: 44,
                  padding: "0 10px",
                  display: "inline-flex",
                  alignItems: "center",
                  gap: 4,
                  borderRadius: 10,
                  border: "1px solid #2F4558",
                  background: "#16212B",
                  color: "#5CD8F2",
                  fontSize: 12,
                  fontWeight: 600,
                }}
              >
                <Icon name="refresh" size={14} />
                重连
              </Pressable>
            ) : (
              <span style={{ flex: "1 1 auto" }} />
            )}
            </div>
            <div
              style={{
                display: "flex",
                alignItems: "center",
                gap: 6,
                minWidth: 0,
                fontFamily: "var(--ah-font-mono)",
                fontSize: 11.5,
                lineHeight: 1.4,
                color: "#8FA6B8",
              }}
            >
              <span style={{ flex: "0 0 auto", opacity: 0.7 }}>cwd</span>
              <span
                className="n-term-cwd"
                title={cwd}
                style={{
                  flex: "1 1 auto",
                  minWidth: 0,
                  overflow: "hidden",
                  textOverflow: "ellipsis",
                  whiteSpace: "nowrap",
                  textAlign: "left",
                  opacity: 1,
                }}
              >
                {cwd}
              </span>
            </div>
          </div>
          <div
            className="n-term-wrap"
            ref={wrapRef}
            aria-label="终端"
            style={{
              margin: "0 12px",
              height: "clamp(220px, calc(100dvh - 375px), 620px)",
              borderRadius: "0 0 16px 16px",
              border: "1px solid #263645",
              background: "#0b0f14",
            }}
          />
          <AnimatePresence initial={false}>
            {status === "connecting" && (
              <motion.div key="term-connecting" {...risePresence(prefs)}>
                <div
                  role="status"
                  style={{
                    display: "flex",
                    alignItems: "center",
                    gap: 8,
                    margin: "10px 12px 0",
                    padding: "10px 12px",
                    borderRadius: 14,
                    border: "1px solid var(--ah-line)",
                    background: "var(--ah-paper)",
                    color: "var(--ah-muted)",
                    fontSize: "0.8rem",
                  }}
                >
                  <Spinner size={14} /> 正在建立终端连接…
                </div>
              </motion.div>
            )}
            {(status === "error" || status === "closed") && (
              <motion.div key={"term-" + status} {...risePresence(prefs)}>
                <InlineBanner
                  tone={status === "error" ? "danger" : "warn"}
                  icon="alert"
                  role={status === "error" ? "alert" : "status"}
                  style={{ margin: "10px 12px 0" }}
                  action={
                    <button
                      type="button"
                      className="n-mini"
                      onClick={() => setNonce((n) => n + 1)}
                      style={{ minHeight: 36, padding: "0 12px" }}
                    >
                      重连
                    </button>
                  }
                >
                  {err
                    ? err
                    : status === "error"
                      ? "终端连接失败，请检查网络后重试。"
                      : "终端已断开；点「重连」重新建立连接。"}
                </InlineBanner>
              </motion.div>
            )}
          </AnimatePresence>
          <div className="n-term-keys" style={{ gap: 8, padding: "10px 12px 2px" }}>
            {TERM_KEYS.map(([label, data]) => (
              <Pressable
                key={label}
                type="button"
                onClick={() => send(data)}
                style={{
                  flex: "1 1 0",
                  height: 44,
                  minHeight: 44,
                  padding: "0 6px",
                  display: "inline-flex",
                  alignItems: "center",
                  justifyContent: "center",
                  borderRadius: 12,
                  border: "1px solid var(--ah-line)",
                  background: "var(--ah-soft)",
                  color: "var(--ah-ink)",
                  fontFamily: label === "回车" ? "inherit" : "var(--ah-font-mono)",
                  fontSize: 12.5,
                  fontWeight: 600,
                }}
              >
                {label}
              </Pressable>
            ))}
          </div>
          <ScopeNote icon="terminal" tone="plain" style={{ marginTop: 10 }}>
            终端直接运行电脑上的 shell（{meta.shell || "PowerShell / cmd"}），输入的命令会立即执行；离开页面后会话保留约 15 分钟。
          </ScopeNote>
        </>
      )}
    </SubPage>
  );
}
