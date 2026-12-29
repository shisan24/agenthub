import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { useStore, consumeImplicitSid, getOpenSeq } from "../store";
import { apiFetch } from "../lib/api";
import { Markdown } from "../components/Markdown";
import {
  Icon,
  IconButton,
  Sheet,
  SheetAction,
  Btn,
  ConfirmSheet,
  Spinner,
  copyText,
  saveTextFile,
  useAutoGrow,
  normalizeTodos,
  isTodoDone,
} from "./ui";
import { openSub } from "./nav";
import { draftScopeOf, readDraft, writeDraft } from "./draftKey";
import {
  AnimatePresence,
  DURATION,
  EASE,
  approvalPresence,
  motion,
  risePresence,
  useMotionPrefs,
} from "./motion";

const LABEL: Record<string, string> = {
  once: "允许一次",
  session: "本会话允许",
  always: "总是允许",
  deny: "拒绝",
};

function isDeny(c: string) {
  return /^(deny|reject|no|block)$/i.test(c);
}
function isOnce(c: string) {
  return /^(once|allow|allow_once|approve|yes)$/i.test(c);
}

/* ---------------- 工具调用卡 ---------------- */

function ToolCard({ t }: { t: any }) {
  const [open, setOpen] = useState(false);
  const st = t.status || "done";
  const summary = String(t.detail || "").replace(/\s+/g, " ").slice(0, 120);
  const hasMore = !!(t.output || t.detail);
  return (
    <div className={"n-tool" + (open ? " open" : "") + " st-" + st}>
      <button
        type="button"
        className="n-tool-head"
        onClick={() => hasMore && setOpen((v) => !v)}
        aria-expanded={open}
        disabled={!hasMore}
      >
        <span className="n-tool-ic">
          {st === "running" ? <Spinner size={14} /> : st === "error" ? <Icon name="alert" size={16} /> : <Icon name="check" size={16} />}
        </span>
        <span className="n-tool-name">{t.name || "工具"}</span>
        {summary && <span className="n-tool-sum">{summary}</span>}
        {t.dur && <span className="n-tool-dur">{String(t.dur).replace(/s$/, "")}s</span>}
        {hasMore && <Icon name={open ? "down" : "right"} size={15} />}
      </button>
      {open && (
        <div className="n-tool-body">
          {t.detail && <div className="n-tool-detail">{String(t.detail)}</div>}
          {t.output && <pre className="n-tool-out">{String(t.output).slice(0, 12000)}</pre>}
        </div>
      )}
    </div>
  );
}

/* ---------------- 朗读（单例：换一条会自动停上一条） ---------------- */

let listenAudio: HTMLAudioElement | null = null;
let listenStop: (() => void) | null = null;
let listenSynth: SpeechSynthesis | null = null;
let listenUtter: SpeechSynthesisUtterance | null = null;
let listenSynthTimer: number | null = null;

function clearSynthFallback() {
  if (listenSynthTimer) {
    clearTimeout(listenSynthTimer);
    listenSynthTimer = null;
  }
  if (listenUtter) {
    try {
      listenUtter.onend = null;
      listenUtter.onerror = null;
    } catch {}
    listenUtter = null;
  }
  const synth: any =
    listenSynth || (typeof window !== "undefined" ? (window as any).speechSynthesis : null);
  listenSynth = null;
  try {
    synth?.cancel();
  } catch {}
}

function mediaSession(): any {
  try {
    return typeof navigator !== "undefined" ? (navigator as any).mediaSession : null;
  } catch {
    return null;
  }
}

function setMediaMetadata(text: string) {
  try {
    const ms = mediaSession();
    if (!ms || !("metadata" in ms)) return;
    const MM: any = typeof window !== "undefined" ? (window as any).MediaMetadata : null;
    if (typeof MM !== "function") return;
    const artist = String(text || "").replace(/\s+/g, " ").trim().slice(0, 40) || "Hermes";
    ms.metadata = new MM({ title: "Hermes 朗读", artist, album: "Hermes" });
  } catch {}
}

function bindMediaActions(handlers: { stop?: () => void; pause?: () => void; play?: () => void }) {
  try {
    const ms = mediaSession();
    if (!ms || typeof ms.setActionHandler !== "function") return;
    for (const k of ["stop", "pause", "play"] as const) {
      try {
        ms.setActionHandler(k, handlers[k] || null);
      } catch {}
    }
    try {
      ms.playbackState = "playing";
    } catch {}
  } catch {}
}

function clearMediaSession() {
  try {
    const ms = mediaSession();
    if (!ms) return;
    if (typeof ms.setActionHandler === "function") {
      for (const k of ["stop", "pause", "play"]) {
        try {
          ms.setActionHandler(k, null);
        } catch {}
      }
    }
    try {
      ms.playbackState = "none";
    } catch {}
    try {
      if ("metadata" in ms) ms.metadata = null;
    } catch {}
  } catch {}
}

/* ---------------- 流式朗读（WS /api/audio/speak-stream；不可用则回退整段 speak） ---------------- */

type StreamSpeakOpts = {
  base: string;
  profile: string;
  text: string;
  isActive: () => boolean;
  registerCleanup: (fn: () => void) => void;
  onFirstAudio: () => void;
  onDone: () => void;
};

function audioContextCtor(): any {
  if (typeof window === "undefined") return null;
  return (window as any).AudioContext || (window as any).webkitAudioContext || null;
}

function pcm16ToFloat32(buf: ArrayBuffer): Float32Array {
  const n = Math.floor(buf.byteLength / 2);
  const out = new Float32Array(n);
  const dv = new DataView(buf);
  for (let i = 0; i < n; i++) out[i] = dv.getInt16(i * 2, true) / 32768;
  return out;
}

function resampleLinear(samples: Float32Array, from: number, to: number): Float32Array {
  if (!samples.length || !from || !to || from === to) return samples;
  const n = Math.max(1, Math.round((samples.length * to) / from));
  const out = new Float32Array(n);
  const ratio = from / to;
  for (let i = 0; i < n; i++) {
    const pos = i * ratio;
    const i0 = Math.floor(pos);
    const i1 = Math.min(samples.length - 1, i0 + 1);
    const f = pos - i0;
    out[i] = samples[i0] * (1 - f) + samples[i1] * f;
  }
  return out;
}

function speakStreamUrl(base: string, ticket: string, profile: string): string {
  const u = new URL(base);
  const proto = u.protocol === "https:" ? "wss:" : "ws:";
  return (
    proto +
    "//" +
    u.host +
    "/api/audio/speak-stream?ticket=" +
    encodeURIComponent(ticket) +
    "&profile=" +
    encodeURIComponent(profile)
  );
}

async function fetchSpeakTicket(base: string): Promise<string> {
  const ctl = typeof AbortController !== "undefined" ? new AbortController() : null;
  const timer = ctl ? window.setTimeout(() => { try { ctl.abort(); } catch {} }, 6000) : 0;
  try {
    const r = await apiFetch(base, "/api/webapp/socket-ticket?socket=speak-stream", {
      method: "POST",
      ...(ctl ? { signal: ctl.signal } : {}),
    });
    if (!r.ok) return "";
    const j: any = await r.json();
    const t =
      (typeof j?.ticket === "string" && j.ticket) ||
      (typeof j?.token === "string" && j.token) ||
      (typeof j?.ok === "string" && j.ok) ||
      j?.tickets?.[0]?.ticket ||
      "";
    return typeof t === "string" ? t : "";
  } catch {
    return "";
  } finally {
    if (timer) clearTimeout(timer);
  }
}

async function startStreamSpeak(o: StreamSpeakOpts): Promise<"played" | "fallback"> {
  const AC = audioContextCtor();
  if (!AC) return "fallback";
  const ticket = await fetchSpeakTicket(o.base);
  if (!ticket || !o.isActive()) return "fallback";
  let url = "";
  try {
    url = speakStreamUrl(o.base, ticket, o.profile);
  } catch {
    return "fallback";
  }

  let ws: WebSocket | null = null;
  let ctx: any = null;
  let gain: any = null;
  let srcSr = 24000;
  let bufSr = 24000;
  let nextTime = 0;
  let started = false;
  let ended = false;
  let closed = false;
  let settled = false;
  let endTimer: number | null = null;
  let openTimer: number | null = null;
  let startTimer: number | null = null;
  const pending = new Set<any>();

  let resolveResult: (v: "played" | "fallback") => void = () => {};
  const result = new Promise<"played" | "fallback">((res) => {
    resolveResult = res;
  });
  const settle = (v: "played" | "fallback") => {
    if (settled) return;
    settled = true;
    resolveResult(v);
  };

  const clearTimers = () => {
    if (endTimer) {
      clearTimeout(endTimer);
      endTimer = null;
    }
    if (openTimer) {
      clearTimeout(openTimer);
      openTimer = null;
    }
    if (startTimer) {
      clearTimeout(startTimer);
      startTimer = null;
    }
  };

  const teardown = () => {
    if (closed) return;
    closed = true;
    // 若在出声前被 myStop/异常打断，解除 startStreamSpeak 的等待，避免调用方悬空
    settle("fallback");
    clearTimers();
    const sock = ws;
    ws = null;
    if (sock) {
      try {
        if (sock.readyState === WebSocket.OPEN) sock.send(JSON.stringify({ stop: true }));
      } catch {}
      try {
        sock.onopen = null;
        sock.onmessage = null;
        sock.onerror = null;
        sock.onclose = null;
      } catch {}
      try {
        sock.close();
      } catch {}
    }
    for (const s of pending) {
      try {
        s.onended = null;
        s.stop();
      } catch {}
    }
    pending.clear();
    try {
      gain?.disconnect();
    } catch {}
    try {
      ctx?.close?.();
    } catch {}
    gain = null;
    ctx = null;
  };

  const finish = () => {
    if (closed) return;
    teardown();
    if (o.isActive()) o.onDone();
  };

  const failBeforePlay = () => {
    if (closed) return;
    teardown();
    settle("fallback");
  };

  const ensureContext = (sampleRate: number) => {
    if (ctx) return;
    const sr =
      Number.isFinite(sampleRate) && sampleRate >= 8000 && sampleRate <= 96000 ? sampleRate : 0;
    try {
      ctx = sr ? new AC({ sampleRate: sr }) : new AC();
    } catch {
      try {
        ctx = new AC();
      } catch {
        ctx = null;
      }
    }
    if (!ctx) return;
    srcSr = sr || Number(ctx.sampleRate) || 24000;
    bufSr = sr || Number(ctx.sampleRate) || 24000;
    try {
      gain = ctx.createGain();
      // 手机端音量上限锁 1，避免服务端增益放大器失真
      gain.gain.value = Math.min(1, Math.max(0, 1));
      gain.connect(ctx.destination);
    } catch {
      gain = null;
    }
    try {
      const p = ctx.resume?.();
      if (p && typeof p.catch === "function") p.catch(() => {});
    } catch {}
  };

  const armEndTimer = () => {
    if (endTimer) clearTimeout(endTimer);
    const wait = Math.max(0, (nextTime - (ctx?.currentTime || 0)) * 1000) + 800;
    endTimer = window.setTimeout(() => {
      endTimer = null;
      if (closed) return;
      try {
        if (ctx && ctx.state === "suspended") {
          armEndTimer();
          return;
        }
      } catch {}
      finish();
    }, wait);
  };

  const playChunk = (data: ArrayBuffer) => {
    if (closed) return;
    if (!ctx) ensureContext(0);
    if (!ctx) {
      failBeforePlay();
      return;
    }
    let samples = pcm16ToFloat32(data);
    if (!samples.length) return;
    let useSr = bufSr;
    if (srcSr && srcSr !== useSr) {
      samples = resampleLinear(samples, srcSr, useSr);
    }
    let ab: any = null;
    try {
      ab = ctx.createBuffer(1, samples.length, useSr);
    } catch {
      // 服务端采样率建不了 buffer：重采样到 context 采样率再试一次
      try {
        const fallbackSr = Number(ctx.sampleRate) || 48000;
        const conv = resampleLinear(samples, useSr, fallbackSr);
        ab = ctx.createBuffer(1, conv.length, fallbackSr);
        samples = conv;
        bufSr = fallbackSr;
      } catch {
        ab = null;
      }
    }
    if (!ab) {
      if (started) finish();
      else failBeforePlay();
      return;
    }
    try {
      if (typeof ab.copyToChannel === "function") ab.copyToChannel(samples, 0);
      else ab.getChannelData(0).set(samples);
    } catch {
      if (started) finish();
      else failBeforePlay();
      return;
    }
    const src = ctx.createBufferSource();
    src.buffer = ab;
    try {
      src.connect(gain || ctx.destination);
    } catch {}
    const now = Number(ctx.currentTime) || 0;
    if (nextTime < now + 0.02) nextTime = now + 0.02;
    try {
      src.start(nextTime);
    } catch {
      if (started) finish();
      else failBeforePlay();
      return;
    }
    nextTime += Number(ab.duration) || 0;
    if (!started) {
      started = true;
      if (startTimer) {
        clearTimeout(startTimer);
        startTimer = null;
      }
      try {
        o.onFirstAudio();
      } catch {}
      setMediaMetadata(o.text);
      bindMediaActions({
        stop: () => finish(),
        pause: () => {
          try {
            ctx?.suspend?.();
          } catch {}
        },
        play: () => {
          try {
            const p = ctx?.resume?.();
            if (p && typeof p.catch === "function") p.catch(() => {});
          } catch {}
        },
      });
      settle("played");
    }
    pending.add(src);
    src.onended = () => {
      pending.delete(src);
      if (ended && pending.size === 0) finish();
    };
  };

  const handleJson = (raw: string) => {
    let msg: any;
    try {
      msg = JSON.parse(raw);
    } catch {
      return;
    }
    if (!msg || typeof msg !== "object") return;
    if (msg.type === "start") {
      const sr = Number(msg.sample_rate) || 0;
      ensureContext(sr);
      if (!ctx) {
        if (started) finish();
        else failBeforePlay();
      }
      return;
    }
    if (msg.type === "end") {
      ended = true;
      if (!started) {
        failBeforePlay();
        return;
      }
      if (pending.size === 0) {
        finish();
        return;
      }
      armEndTimer();
      return;
    }
    if (msg.type === "fallback" || msg.type === "error") {
      if (started) finish();
      else failBeforePlay();
    }
  };

  try {
    ws = new WebSocket(url);
    ws.binaryType = "arraybuffer";
  } catch {
    return "fallback";
  }
  o.registerCleanup(teardown);

  ws.onopen = () => {
    if (closed) return;
    if (openTimer) {
      clearTimeout(openTimer);
      openTimer = null;
    }
    if (!o.isActive()) {
      failBeforePlay();
      return;
    }
    try {
      // 协议：{"text"} 增量 + {"done"} 结束；不使用 JSON-RPC
      ws!.send(JSON.stringify({ text: o.text }));
      ws!.send(JSON.stringify({ done: true }));
    } catch {
      if (started) finish();
      else failBeforePlay();
      return;
    }
    // 连接成功但迟迟不出声（合成卡住）时兜底回退整段 speak
    startTimer = window.setTimeout(() => {
      startTimer = null;
      if (closed) return;
      if (started) finish();
      else failBeforePlay();
    }, 25000);
  };

  ws.onmessage = (ev: MessageEvent) => {
    if (closed) return;
    const d: any = ev.data;
    if (typeof d === "string") {
      handleJson(d);
      return;
    }
    if (d instanceof ArrayBuffer) {
      playChunk(d);
      return;
    }
    // Blob / 其他非 PCM 类型不支持：回退整段 speak（已出声则只清理）
    if (started) finish();
    else failBeforePlay();
  };

  ws.onerror = () => {
    if (closed) return;
    if (started) finish();
    else failBeforePlay();
  };

  ws.onclose = () => {
    if (closed) return;
    if (started) finish();
    else failBeforePlay();
  };

  openTimer = window.setTimeout(() => {
    if (closed) return;
    if (started) finish();
    else failBeforePlay();
  }, 10000);

  return result;
}

function SpeakButton({ text }: { text: string }) {
  const [speaking, setSpeaking] = useState(false);
  const stopRef = useRef<(() => void) | null>(null);
  useEffect(() => {
    return () => {
      try {
        stopRef.current?.();
      } catch {}
    };
  }, [text]);
  const toggle = async () => {
    const toastMsg = useStore.getState().toastMsg;
    if (speaking) {
      try {
        listenStop?.();
      } catch {}
      return;
    }
    try {
      listenStop?.();
    } catch {}
    let active = true;
    let streamTeardown: (() => void) | null = null;
    const myStop = () => {
      if (!active) return;
      active = false;
      // 先停流式：关 WS（发 stop 或直接 close）、停 PCM 源、关 AudioContext
      try {
        streamTeardown?.();
      } catch {}
      streamTeardown = null;
      try {
        listenAudio?.pause();
      } catch {}
      if (listenAudio) {
        try {
          listenAudio.src = "";
        } catch {}
      }
      listenAudio = null;
      // 浏览器自带朗读也要 cancel：否则按钮已变回“朗读”，声音还在继续念
      clearSynthFallback();
      clearMediaSession();
      if (listenStop === myStop) listenStop = null;
      if (stopRef.current === myStop) stopRef.current = null;
      setSpeaking(false);
    };
    listenStop = myStop;
    stopRef.current = myStop;
    setSpeaking(true);
    const clean = String(text || "").trim();
    try {
      if (!clean) throw new Error("没有可朗读的文字");
      const st = useStore.getState();
      const srv = st.servers.find((x: any) => x.id === st.currentId) || st.servers[0];
      if (!srv) throw new Error("未连接");
      const profile = (String(srv.profile || "default").trim() || "default");
      // 优先流式朗读：socket-ticket + WS /api/audio/speak-stream（失败且未出声则回退下方整段 POST）
      const streamed = await startStreamSpeak({
        base: srv.url,
        profile,
        text: clean.slice(0, 4000),
        isActive: () => active,
        registerCleanup: (fn) => {
          streamTeardown = fn;
          if (!active) {
            try {
              fn();
            } catch {}
          }
        },
        onFirstAudio: () => {
          try {
            clearSynthFallback();
          } catch {}
        },
        onDone: () => {
          if (listenStop === myStop) myStop();
        },
      });
      if (!active) return;
      if (streamed === "played") return;
      const r = await apiFetch(srv.url, "/api/audio/speak", {
        method: "POST",
        body: JSON.stringify({ text: clean.slice(0, 4000) }),
      });
      if (!active) return;
      if (!r.ok) {
        let d = "";
        try {
          const j = await r.json();
          d = typeof j?.detail === "string" ? j.detail : "";
        } catch {}
        throw new Error(d || String(r.status));
      }
      const j = await r.json();
      if (!j?.data_url) throw new Error("没有音频");
      if (!active) return;
      // 播放服务端音频前先停掉浏览器朗读，避免双播
      clearSynthFallback();
      const au = new Audio(j.data_url);
      listenAudio = au;
      setMediaMetadata(clean);
      bindMediaActions({
        stop: () => myStop(),
        pause: () => {
          try {
            au.pause();
          } catch {}
        },
        play: () => {
          void au.play().catch(() => {});
        },
      });
      au.onended = () => {
        if (listenStop === myStop) myStop();
      };
      au.onerror = () => {
        if (listenStop === myStop) {
          myStop();
          toastMsg("播放失败");
        }
      };
      await au.play();
    } catch (e: any) {
      if (!active) return;
      // 服务端 TTS 不可用时退回浏览器自带朗读：先清掉可能的残留音频
      try {
        listenAudio?.pause();
      } catch {}
      if (listenAudio) {
        try {
          listenAudio.src = "";
        } catch {}
      }
      listenAudio = null;
      const synth: any = typeof window !== "undefined" ? (window as any).speechSynthesis : null;
      if (synth && typeof SpeechSynthesisUtterance !== "undefined") {
        try {
          synth.cancel();
          const u = new SpeechSynthesisUtterance(clean.slice(0, 2000));
          u.lang = "zh-CN";
          u.onend = () => {
            if (listenStop === myStop) myStop();
          };
          u.onerror = () => {
            if (listenStop === myStop) myStop();
          };
          listenSynth = synth;
          listenUtter = u;
          setMediaMetadata(clean);
          bindMediaActions({
            stop: () => myStop(),
            pause: () => {
              try {
                synth.pause();
              } catch {}
            },
            play: () => {
              try {
                synth.resume();
              } catch {}
            },
          });
          // 没有 voices 或 onend 不触发时不能永远卡在“停止朗读”：按字数估个上限兜底
          const ms = Math.min(60000, Math.max(4000, clean.length * 240));
          listenSynthTimer = window.setTimeout(() => {
            if (listenStop === myStop) myStop();
          }, ms);
          synth.speak(u);
          return;
        } catch {}
      }
      myStop();
      toastMsg("朗读失败：" + String(e?.message || e).slice(0, 60));
    }
  };
  return (
    <button
      type="button"
      className={"n-speak" + (speaking ? " on" : "")}
      aria-label={speaking ? "停止朗读" : "朗读这条回复"}
      onClick={toggle}
    >
      <Icon name="volume" size={15} />
      <span>{speaking ? "停止朗读" : "朗读"}</span>
    </button>
  );
}

/* ---------------- 消息 ---------------- */

function MessageView({ m, onRetry }: { m: any; onRetry?: (id: string) => void }) {
  const [showReason, setShowReason] = useState(false);
  const role = m.role || "assistant";
  const atts: string[] = Array.isArray(m.atts) ? m.atts : [];
  if (role === "system") {
    return <div className="n-sysnote">{String(m.text || "").slice(0, 500)}</div>;
  }
  if (role === "user") {
    return (
      <div className={"n-msg n-msg-user" + (m.failed ? " is-failed" : "")} data-fresh={m.fresh ? "1" : undefined}>
        <div className="n-bubble">
          {atts.length > 0 && (
            <div className="n-bubble-atts">
              {atts.map((a, i) => (
                <span className="n-att-chip static" key={i}>
                  <Icon name="file" size={15} />
                  <span>{String(a).split(/[\\/]/).pop()}</span>
                </span>
              ))}
            </div>
          )}
          {m.text ? <div className="n-bubble-text">{m.text}</div> : null}
        </div>
        {m.failed && (
          <div className="n-msg-error">
            <span>发送失败，未送达</span>
            <button
              type="button"
              className="n-speak"
              style={{ marginLeft: 8 }}
              aria-label="重发这条消息"
              onClick={() => onRetry?.(m.id)}
            >
              <Icon name="refresh" size={14} />
              <span>重试</span>
            </button>
          </div>
        )}
      </div>
    );
  }
  // assistant / tool
  return (
    <div className="n-msg n-msg-ai">
      <div className="n-who">
        <span className="n-who-mark" aria-hidden="true" />
        <span>Hermes</span>
      </div>
      {m.reasoning ? (
        <div className={"n-reason" + (showReason ? " open" : "")}>
          <button
            type="button"
            className="n-reason-head"
            aria-expanded={showReason}
            onClick={() => setShowReason((v) => !v)}
          >
            <span>{m.streaming && !m.text ? "思考中…" : "思考过程"}</span>
            <span className="n-reason-toggle">{showReason ? "收起" : "展开"}</span>
          </button>
          {showReason && (
            <div className="n-reason-body">
              {String(m.reasoning).length > 12000
                ? String(m.reasoning).slice(0, 12000) + "\n…（内容较长，已截断）"
                : String(m.reasoning)}
            </div>
          )}
        </div>
      ) : null}
      {m.tools && m.tools.length > 0 && (
        <div className="n-tools">
          {m.tools.map((t: any, i: number) => (
            <ToolCard key={t.id || i} t={t} />
          ))}
        </div>
      )}
      {m.text && (
        <div className="n-ai-body">
          <Markdown text={m.text} />
          {m.streaming && <span className="ah-caret n-stream-caret" aria-hidden="true" />}
        </div>
      )}
      {m.streaming && !m.text && !(m.tools && m.tools.length) && (
        <div className="n-typing" aria-label="正在生成">
          <span />
          <span />
          <span />
        </div>
      )}
      {m.error && <div className="n-msg-error">{m.error}</div>}
      {m.failed && !m.error && <div className="n-msg-error">发送未确认，稍后可在待发箱重试</div>}
      {m.text && !m.streaming && (
        <div className="n-msg-actions">
          <SpeakButton text={String(m.text)} />
          <button
            type="button"
            className="n-speak"
            aria-label="复制这条回复"
            onClick={async () => {
              const ok = await copyText(String(m.text || ""));
              useStore.getState().toastMsg(ok ? "已复制" : "复制失败，请长按选择");
            }}
          >
            <Icon name="copy" size={15} />
            <span>复制</span>
          </button>
        </div>
      )}
    </div>
  );
}

/* ---------------- 连续思考/工具步骤：合并成一条可展开的轨迹 ---------------- */

function TraceGroup({ msgs }: { msgs: any[] }) {
  const [open, setOpen] = useState(false);
  const active = msgs.some((m) => m.streaming);
  const tools = msgs.reduce((n, m) => n + (Array.isArray(m.tools) ? m.tools.length : 0), 0);
  const hasReason = msgs.some((m) => !!m.reasoning);
  return (
    <div className={"n-trace" + (open ? " open" : "")}>
      <button
        type="button"
        className="n-trace-head"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
      >
        {active ? <Spinner size={13} /> : <Icon name="spark" size={14} />}
        <span>{active ? "正在思考" : hasReason ? "思考过程" : "执行步骤"}</span>
        {tools > 0 && <span className="n-trace-count">{tools} 步</span>}
        <span className="n-trace-chev"><Icon name="down" size={14} /></span>
      </button>
      {open && (
        <div className="n-trace-body">
          {msgs.map((m, i) => (
            <div className="n-trace-step" key={m.id || i}>
              {m.reasoning ? (
                <div className="n-reason-body">
                  {String(m.reasoning).length > 8000
                    ? String(m.reasoning).slice(0, 8000) + "\n…（内容较长，已截断）"
                    : String(m.reasoning)}
                </div>
              ) : null}
              {Array.isArray(m.tools) && m.tools.length > 0 && (
                <div className="n-tools">
                  {m.tools.map((t: any, j: number) => (
                    <ToolCard key={t.id || j} t={t} />
                  ))}
                </div>
              )}
            </div>
          ))}
          {active && <div className="n-typing"><span /><span /><span /></div>}
        </div>
      )}
    </div>
  );
}

/* ---------------- 审批 ---------------- */

function ApprovalCard({ a, srvName, sessTitle }: { a: any; srvName: string; sessTitle: string }) {
  const respond = useStore((s) => s.respondApproval);
  const id = a.request_id || a.prompt_id || a.id;
  const rawChoices: string[] = a.allowed_choices?.length
    ? a.allowed_choices
    : a.choices?.length
    ? a.choices
    : ["once", "session", "deny"];
  const [pendingChoice, setPendingChoice] = useState<string | null>(null);
  const busy = pendingChoice !== null;
  const [more, setMore] = useState(false);
  const [err, setErr] = useState("");
  const allApprovals = useStore((s) => s.approvals);

  useEffect(() => {
    setPendingChoice(null);
    setMore(false);
    setErr("");
  }, [id]);

  if (a.kind === "clarify") return <ClarifyCard a={a} srvName={srvName} sessTitle={sessTitle} />;

  const tool = a.tool_name || a.pattern_key || "工具调用";
  const deny = rawChoices.filter(isDeny);
  const once = rawChoices.filter(isOnce);
  const others = rawChoices.filter((c) => !isDeny(c) && !isOnce(c));

  const choose = async (c: string) => {
    if (busy) return;
    setPendingChoice(c);
    setErr("");
    try {
      await respond(id, c);
    } catch (e: any) {
      setErr(e?.message || "提交失败，请重试");
    } finally {
      setPendingChoice(null);
    }
  };

  const cmd = String(a.command || "");
  const desc = String(a.description || "");

  return (
    <div className="n-approval" role="region" aria-label="需要你批准">
      <div className="n-approval-top">
        <span className="n-approval-badge">需要你批准</span>
        <span className="n-approval-tool">{tool}</span>
        {allApprovals.length > 1 && <span className="n-approval-count">1 / {allApprovals.length}</span>}
      </div>
      <div className="n-approval-scope">
        在 {srvName} · {sessTitle || "当前会话"}
      </div>
      {desc && <div className="n-approval-desc">{desc}</div>}
      {cmd && (
        <pre className="n-approval-cmd" tabIndex={0}>
          {cmd}
        </pre>
      )}
      {cmd.length > 500 && (
        <div className="n-approval-desc">命令较长，可在框内上下滚动查看完整内容。</div>
      )}
      {!cmd && !desc && <div className="n-approval-desc">需要运行 {tool}，请展开上下文核对后再决定。</div>}
      {err && <div className="n-approval-err">{err}</div>}
      <div className="n-approval-actions">
        {deny.map((c) => (
          <Btn
            key={c}
            variant="secondary"
            block
            busy={pendingChoice === c}
            onClick={() => choose(c)}
            disabled={busy}
          >
            {pendingChoice === c ? "正在核对…" : LABEL[c] || c}
          </Btn>
        ))}
        {once.map((c) => (
          <Btn key={c} variant="primary" block busy={pendingChoice === c} disabled={busy} onClick={() => choose(c)}>
            {pendingChoice === c ? "正在核对…" : LABEL[c] || c}
          </Btn>
        ))}
        {!deny.length && !once.length && otherDefault(others).map((c) => (
          <Btn key={c} variant="secondary" block busy={pendingChoice === c} onClick={() => choose(c)} disabled={busy}>
            {pendingChoice === c ? "正在核对…" : LABEL[c] || c}
          </Btn>
        ))}
      </div>
      {others.length > 0 && (once.length > 0 || deny.length > 0) && (
        <>
          {more ? (
            <div className="n-approval-actions more">
              {others.map((c) => (
                <Btn key={c} variant="secondary" block busy={pendingChoice === c} onClick={() => choose(c)} disabled={busy}>
                  {pendingChoice === c ? "正在核对…" : LABEL[c] || c}
                </Btn>
              ))}
            </div>
          ) : (
            <button type="button" className="n-approval-more" onClick={() => setMore(true)} disabled={busy}>
              更多范围（{others.map((c) => LABEL[c] || c).join(" / ")}）
              <Icon name="chevron" size={14} />
            </button>
          )}
        </>
      )}
    </div>
  );
}
function otherDefault(others: string[]): string[] {
  return others;
}

function ClarifyCard({ a, srvName, sessTitle }: { a: any; srvName: string; sessTitle: string }) {
  const respondClarify = useStore((s) => s.respondClarify);
  const qs: any[] = useMemo(
    () =>
      (a.questions?.length
        ? a.questions
        : a.question
        ? [{ qid: "q0", question: a.question, choices: a.choices || [], multi_select: !!a.multi_select }]
        : []
      ).map((q: any, i: number) => ({ ...q, qid: q.qid || `q${i}` })),
    [a]
  );
  const cid = a.srq_id || a.id || a.prompt_id || a.request_id;
  const [step, setStep] = useState(0);
  const [answers, setAnswers] = useState<Record<string, any>>({});
  const [multi, setMulti] = useState<Record<string, string[]>>({});
  const [other, setOther] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");

  useEffect(() => {
    setStep(0);
    setAnswers({});
    setMulti({});
    setOther("");
    setBusy(false);
    setErr("");
  }, [cid]);

  const q = qs[Math.min(step, qs.length - 1)];
  if (!q) return null;
  const qid = q.qid;
  const choices: string[] = q.choices || [];
  const isMulti = !!q.multi_select;
  const last = step >= qs.length - 1;

  const submit = async (val: any, nextAnswers?: Record<string, any>, toStep?: number) => {
    if (busy) return;
    setErr("");
    const merged = nextAnswers || { ...answers, [qid]: val };
    if (!last) {
      setAnswers(merged);
      setStep(toStep ?? step + 1);
      setOther("");
      return;
    }
    setBusy(true);
    setAnswers(merged);
    try {
      // await 提交：失败时保留题卡、复位 busy 并展示错误，不能把整张卡锁死
      await respondClarify(cid, merged);
    } catch (e: any) {
      setErr(e?.message || "提交失败，请重试");
      setBusy(false);
    }
  };
  const answer = (val: any) => {
    void submit(val);
  };
  const custom = () => {
    const t = other.trim();
    if (t) answer(t);
  };

  return (
    <div className="n-approval n-clarify" role="region" aria-label="需要你回答">
      <div className="n-approval-top">
        <span className="n-approval-badge n-warm">需要你回答</span>
        {qs.length > 1 && <span className="n-approval-count">{step + 1} / {qs.length}</span>}
      </div>
      <div className="n-approval-scope">
        在 {srvName} · {sessTitle || "当前会话"}
      </div>
      <div className="n-clar-q">{q.question || q.text || ""}</div>
      {err && <div className="n-approval-err">{err}</div>}
      {isMulti ? (
        <>
          <div className="n-clar-opts">
            {choices.map((c: string) => {
              const cur = multi[qid] || [];
              const on = cur.includes(c);
              return (
                <button
                  key={c}
                  type="button"
                  className={"n-clar-opt" + (on ? " on" : "")}
                  aria-pressed={on}
                  onClick={() =>
                    setMulti((prev) => {
                      const pc = prev[qid] || [];
                      return { ...prev, [qid]: on ? pc.filter((x) => x !== c) : [...pc, c] };
                    })
                  }
                >
                  <span className="n-clar-check">{on ? "✓" : ""}</span>
                  <span>{c}</span>
                </button>
              );
            })}
          </div>
          <div className="n-approval-actions">
            <Btn variant="primary" block busy={busy} disabled={!(multi[qid] || []).length} onClick={() => answer(multi[qid] || [])}>
              提交答案
            </Btn>
          </div>
        </>
      ) : (
        choices.length > 0 && (
          <div className="n-clar-opts">
            {choices.map((c: string) => (
              <button key={c} type="button" className="n-clar-opt" disabled={busy} onClick={() => answer(c)}>
                <span className="n-clar-check" />
                <span>{c}</span>
              </button>
            ))}
          </div>
        )
      )}
      <div className="n-clar-other">
        <input
          className="n-input"
          value={other}
          onChange={(e) => setOther(e.target.value)}
          placeholder={choices.length ? "也可以自己写答案…" : "输入你的回答…"}
          aria-label="自己写答案"
          onKeyDown={(e) => {
            if (e.nativeEvent.isComposing || e.keyCode === 229) return;
            if (e.key === "Enter") {
              e.preventDefault();
              custom();
            }
          }}
        />
        <Btn variant="secondary" onClick={custom} disabled={!other.trim() || busy || isMulti}>
          回答
        </Btn>
        <Btn variant="ghost" onClick={() => answer(null)} disabled={busy}>
          跳过
        </Btn>
      </div>
      {qs.length > 1 && step > 0 && (
        <button
          type="button"
          className="n-clar-back"
          disabled={busy}
          onClick={() => {
            setStep(step - 1);
            setOther("");
          }}
        >
          上一题
        </button>
      )}
    </div>
  );
}

/* ---------------- 用量条 / 代理待办 ---------------- */

function UsageBar() {
  const usage = useStore((s) => s.usage);
  const u: any = (usage as any)?.usage || usage || {};
  const pct =
    u.context_percent != null
      ? u.context_percent
      : u.context_max && u.context_used != null
      ? Math.round((u.context_used / u.context_max) * 100)
      : null;
  const parts: string[] = [];
  if (pct != null) parts.push(`上下文 ${pct}%`);
  if (u.context_max && u.context_used != null)
    parts.push(`${Math.round(u.context_used / 1000)}k/${Math.round(u.context_max / 1000)}k`);
  if (u.avg_tps != null) parts.push(`${Math.round(u.avg_tps)} tok/s`);
  if (u.model) parts.push(String(u.model));
  if (u.cost_usd != null) parts.push(`$${Number(u.cost_usd).toFixed(3)}`);
  if (!parts.length) return null;
  return (
    <div className="n-usagebar" role="status" aria-label="会话用量">
      <span className="n-usagebar-text">{parts.join(" · ")}</span>
    </div>
  );
}

function TodoBar() {
  const todos = useStore((s) => s.todos);
  const [open, setOpen] = useState(false);
  const norm = normalizeTodos(todos);
  if (!norm.length) return null;
  const done = norm.filter((t) => isTodoDone(t.status)).length;
  return (
    <div className={"n-todobar" + (open ? " open" : "")}>
      <button
        type="button"
        className="n-todo-head"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
      >
        <span className="n-todo-head-l">
          <Icon name="inbox" size={14} /> 代理待办 {done}/{norm.length}
        </span>
        <span className="n-todo-head-r">
          {open ? "收起" : "展开"} <Icon name={open ? "down" : "right"} size={13} />
        </span>
      </button>
      {open && (
        <ul className="n-todo-list">
          {norm.map((t, i) => (
            <li
              key={i}
              className={
                "n-todo-item" +
                (isTodoDone(t.status) ? " done" : t.status === "in_progress" ? " doing" : "")
              }
            >
              <span className="n-todo-box">
                {isTodoDone(t.status) ? "☑" : t.status === "in_progress" ? "◐" : "☐"}
              </span>
              <span className="n-todo-text">{t.content}</span>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

/* ---------------- 主屏 ---------------- */

export default function ChatScreen({ onBack }: { onBack: () => void }) {
  const title = useStore((s) => s.title);
  const messages = useStore((s) => s.messages);
  const streaming = useStore((s) => s.streaming);
  const busy = useStore((s) => s.busy);
  const error = useStore((s) => s.error);
  const status = useStore((s) => s.status);
  const cached = useStore((s) => s.cached);
  const sessionId = useStore((s) => s.sessionId);
  const sessions = useStore((s) => s.sessions);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const approvals = useStore((s) => s.approvals);
  const queued = useStore((s) => s.queued);
  const attachments = useStore((s) => s.attachments);
  const uploading = useStore((s) => s.uploading);
  const loadingSession = useStore((s) => s.loadingSession);
  const send = useStore((s) => s.send);
  const retrySend = useStore((s) => s.retrySend);
  const stop = useStore((s) => s.stop);
  const enqueueMessage = useStore((s) => s.enqueueMessage);
  const removeQueued = useStore((s) => s.removeQueued);
  const prefill = useStore((s) => s.prefill);
  const setPrefill = useStore((s) => s.setPrefill);
  const attachFile = useStore((s) => s.attachFile);
  const removeAttachment = useStore((s) => s.removeAttachment);
  const renameSession = useStore((s) => s.renameSession);
  const branchSession = useStore((s) => s.branchSession);
  const exportSession = useStore((s) => s.exportSession);
  const compressSession = useStore((s) => s.compressSession);
  const rewindLastTurn = useStore((s) => s.rewindLastTurn);
  const newChat = useStore((s) => s.newChat);
  const openSession = useStore((s) => s.openSession);
  const setError = useStore((s) => s.setError);
  const toastMsg = useStore((s) => s.toastMsg);
  const slash = useStore((s) => s.slash);

  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const srvName = srv?.name || "这台电脑";
  // 草稿作用域：serverId + profile，双机 / 双 profile 同 sessionId 不串草稿
  const draftScope = draftScopeOf(srv);
  const sessionMeta = sessions.find((x: any) => x.id === sessionId);
  const shownTitle = sessionId ? title && title !== "Hermes" ? title : sessionMeta?.title || "会话" : "新对话";
  // 连续「只有思考过程/工具调用、没有正文」的 assistant 消息合并成一条可展开轨迹，
  // 避免长任务里几十个「Hermes · 思考过程」把聊天区刷屏。
  // 首屏只渲染最近一页消息：千条消息的会话不一次性挂载全部气泡；上滑再加载更早的页（保持阅读位置）
  const MESSAGE_PAGE = 80;
  const [shownCount, setShownCount] = useState(MESSAGE_PAGE);
  useEffect(() => {
    setShownCount(MESSAGE_PAGE);
  }, [sessionId]);
  const visibleMessages = useMemo(
    () => (messages.length > shownCount ? messages.slice(messages.length - shownCount) : messages),
    [messages, shownCount]
  );
  const hiddenCount = Math.max(0, messages.length - visibleMessages.length);
  const renderItems = useMemo(() => {
    const isTrace = (m: any) => {
      const r = String(m?.role || "assistant");
      if (r === "user" || r === "system") return false;
      if (String(m?.text || "").trim()) return false;
      return !!(m?.reasoning || (Array.isArray(m?.tools) && m.tools.length) || m?.streaming);
    };
    const out: any[] = [];
    for (let i = 0; i < visibleMessages.length; i++) {
      const m: any = visibleMessages[i];
      if (isTrace(m)) {
        const grp: any[] = [m];
        let j = i + 1;
        while (j < visibleMessages.length && isTrace(visibleMessages[j])) {
          grp.push(visibleMessages[j]);
          j++;
        }
        out.push({ kind: "trace", id: "tr-" + (grp[0]?.id || i), msgs: grp });
        i = j - 1;
      } else {
        out.push({ kind: "msg", id: m?.id || String(i), m, i });
      }
    }
    return out;
  }, [visibleMessages]);

  const [text, setText] = useState("");
  const [menuOpen, setMenuOpen] = useState(false);
  const [askConfirm, setAskConfirm] = useState<null | "compress" | "rewind">(null);
  const [renaming, setRenaming] = useState(false);
  const [renameText, setRenameText] = useState("");
  const [expData, setExpData] = useState<{ md: string; title: string } | null>(null);
  const [expBusy, setExpBusy] = useState(false);
  const [busyAction, setBusyAction] = useState(false);
  const [recording, setRecording] = useState(false);
  const [transcribing, setTranscribing] = useState(false);
  const [atBottom, setAtBottom] = useState(true);
  const [showJump, setShowJump] = useState(false);
  const [hasNew, setHasNew] = useState(false);
  const [slashIdx, setSlashIdx] = useState(0);
  const [slashClosed, setSlashClosed] = useState(false);
  const [slashMoved, setSlashMoved] = useState(false);
  const listRef = useRef<HTMLDivElement | null>(null);
  const contentRef = useRef<HTMLDivElement | null>(null);
  const stickRef = useRef(true);
  const userScrollingRef = useRef(false);
  const userScrollTimer = useRef<number | null>(null);
  const followFrameRef = useRef<number | null>(null);
  const lastSigRef = useRef(0);
  const earlierAnchorRef = useRef<{ h: number; top: number } | null>(null);
  const fileRef = useRef<HTMLInputElement | null>(null);
  const audioPickRef = useRef<HTMLInputElement | null>(null);
  const recRef = useRef<MediaRecorder | null>(null);
  const recTimerRef = useRef<number | null>(null);
  const recStreamRef = useRef<MediaStream | null>(null);
  const recTokenRef = useRef(0);
  const aliveRef = useRef(true);
  const taRef = useAutoGrow(text, 132);
  const textRef = useRef(text);
  textRef.current = text;
  const draftRef = useRef<{ owner: string; scope: string; text: string; skip: string | null }>({
    owner: "INIT",
    scope: "",
    text: "",
    skip: null,
  });

  // 草稿：按「server/profile 作用域 + 会话」分开存。只有真正切会话/切作用域才载入目标草稿；
  // "" -> sid 是隐式建会话（附件上传/斜杠命令），保留当前输入并迁移到新会话草稿
  useEffect(() => {
    const cur = sessionId || "";
    const sc = draftScope;
    const d = draftRef.current;
    if (d.owner === cur && d.scope === sc) return;
    const live = textRef.current;
    if (d.owner !== "INIT") {
      // 上一份草稿落回它所属的 server/profile 作用域（切换电脑后不能写进新电脑）
      writeDraft(d.owner, live, d.scope);
    }
    // 首次挂载 owner 还是 INIT：会话可能已在未挂载时由 send/attachFile/斜杠命令隐式建好，
    // 此时也要消费 implicitSid，把新对话（__new__）草稿迁到该会话；
    // 目标会话已有非空草稿时不覆盖，并保留 __new__ 草稿不删。
    if (d.owner === "INIT" && cur && consumeImplicitSid(cur)) {
      let newDraft = "";
      let curDraft = "";
      try {
        newDraft = readDraft("", sc);
        curDraft = readDraft(cur, sc);
      } catch {}
      if (newDraft && !curDraft.trim()) {
        d.owner = cur;
        d.scope = sc;
        d.text = newDraft;
        d.skip = null;
        setText(newDraft);
        writeDraft(cur, newDraft, sc);
        writeDraft("", "", sc);
        return;
      }
    }
    // 只有 send/attachFile/斜杠命令在新对话里隐式建会话（store 标记 implicitSid）才把 __new__ 草稿迁到新会话；
    // 用户主动打开已有会话必须保留新对话草稿，切走再切回文字还在。
    if (d.owner === "" && cur && consumeImplicitSid(cur)) {
      d.owner = cur;
      d.scope = sc;
      d.text = live;
      d.skip = null;
      if (live) writeDraft(cur, live, sc);
      // 草稿归属迁到新会话：清掉 __new__ 旧 key，避免以后新对话又冒出来
      writeDraft("", "", sc);
      return;
    }
    let v = "";
    try {
      v = readDraft(cur, sc);
    } catch {}
    d.owner = cur;
    d.scope = sc;
    d.text = v;
    d.skip = live;
    setText(v);
  }, [sessionId, draftScope]);

  useEffect(() => {
    const d = draftRef.current;
    if (d.owner === "INIT") return;
    if (d.skip != null && text === d.skip) return;
    d.skip = null;
    if (d.text === text) return;
    d.text = text;
    writeDraft(d.owner, text, d.scope || draftScope);
  }, [text]);

  useEffect(() => {
    stickRef.current = true;
    setAtBottom(true);
    setShowJump(false);
    setHasNew(false);
    lastSigRef.current = 0;
  }, [sessionId]);

  // 斜杠命令预填：只进输入框，不当成系统分享弹 ShareSheet
  useEffect(() => {
    if (!prefill) return;
    const p = prefill;
    setPrefill("");
    setText((prev) => (prev.trim() ? prev.replace(/\s+$/, "") + "\n" : "") + p);
    requestAnimationFrame(() => taRef.current?.focus());
  }, [prefill, setPrefill]);

  // 自动跟随底部：rAF 合并 + 观察内容/视口尺寸；用户上翻或触摸滚动时让位
  // 只看消息条数与最后一条的文本/工具数：避免每条增量都对全量历史做 reduce
  const streamSig = useMemo(() => {
    const last: any = messages[messages.length - 1];
    return (
      messages.length * 1000003 +
      String(last?.text || "").length * 31 +
      (Array.isArray(last?.tools) ? last.tools.length : 0) * 7
    );
  }, [messages]);
  const follow = useCallback(() => {
    if (!stickRef.current || earlierAnchorRef.current || userScrollingRef.current) return;
    if (followFrameRef.current !== null) return;
    followFrameRef.current = requestAnimationFrame(() => {
      followFrameRef.current = null;
      const el = listRef.current;
      if (!el || !stickRef.current || earlierAnchorRef.current || userScrollingRef.current) return;
      el.scrollTop = el.scrollHeight;
    });
  }, []);
  useEffect(() => {
    const el = listRef.current;
    const c = contentRef.current;
    if (typeof ResizeObserver === "undefined") return;
    const ro = new ResizeObserver(() => follow());
    if (el) ro.observe(el);
    if (c) ro.observe(c);
    return () => {
      ro.disconnect();
      if (followFrameRef.current !== null) {
        cancelAnimationFrame(followFrameRef.current);
        followFrameRef.current = null;
      }
    };
  }, [follow, sessionId]);
  useEffect(() => {
    const sig = streamSig;
    if (!stickRef.current) {
      // 阅读历史时：只有真的新增/增长才标「新内容」，打开会话或加载更早页不算
      if (!loadingSession && !earlierAnchorRef.current && lastSigRef.current !== 0 && sig !== lastSigRef.current) {
        setHasNew(true);
      }
      lastSigRef.current = sig;
      return;
    }
    lastSigRef.current = sig;
    follow();
  }, [streamSig, sessionId, loadingSession, approvals.length, follow]);

  const onScroll = () => {
    const el = listRef.current;
    if (!el) return;
    const near = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
    stickRef.current = near;
    setAtBottom(near);
    if (near) setHasNew(false);
    setShowJump(!near && messages.length > 0);
  };
  const jumpBottom = () => {
    const el = listRef.current;
    if (!el) return;
    stickRef.current = true;
    setAtBottom(true);
    setShowJump(false);
    setHasNew(false);
    const reduce = typeof window.matchMedia === "function" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    el.scrollTo({ top: el.scrollHeight, behavior: reduce ? "auto" : "smooth" });
  };
  const onChatTouchStart = () => {
    userScrollingRef.current = true;
    if (userScrollTimer.current != null) window.clearTimeout(userScrollTimer.current);
  };
  const onChatTouchEnd = () => {
    if (userScrollTimer.current != null) window.clearTimeout(userScrollTimer.current);
    userScrollTimer.current = window.setTimeout(() => {
      userScrollingRef.current = false;
      follow();
    }, 140);
  };
  // 加载更早一页消息：先记下当前高度和位置，渲染后把 scrollTop 补回，避免阅读位置跳到底部
  const loadEarlier = () => {
    const el = listRef.current;
    if (!el || hiddenCount <= 0) return;
    earlierAnchorRef.current = { h: el.scrollHeight, top: el.scrollTop };
    setShownCount((c) => c + MESSAGE_PAGE);
  };
  useLayoutEffect(() => {
    const a = earlierAnchorRef.current;
    if (!a) return;
    earlierAnchorRef.current = null;
    const el = listRef.current;
    if (el) el.scrollTop = el.scrollHeight - a.h + a.top;
  }, [shownCount]);

  // ------- 语音输入：浏览器安全上下文直接录音；局域网 http 用音频文件兜底 -------
  const doTranscribe = async (blob: Blob) => {
    setTranscribing(true);
    try {
      if (blob.size > 20 * 1024 * 1024) {
        toastMsg("录音太长了，分几次说");
        return;
      }
      const bytes = new Uint8Array(await blob.arrayBuffer());
      let bin = "";
      const CH = 0x8000;
      for (let i = 0; i < bytes.length; i += CH) {
        bin += String.fromCharCode.apply(null, bytes.subarray(i, i + CH) as any);
      }
      const mime = blob.type || "audio/webm";
      const res = await useStore.getState().transcribeAudio(`data:${mime};base64,${btoa(bin)}`, mime);
      if (!res.ok) {
        toastMsg("转写失败：" + (res.error || ""));
        return;
      }
      const t = (res.transcript || "").trim();
      if (!t) {
        toastMsg("没听清，再说一次");
        return;
      }
      setText((prev) => (prev.trim() ? prev.replace(/\s+$/, "") + "\n" + t : t));
      requestAnimationFrame(() => taRef.current?.focus());
    } catch {
      toastMsg("转写失败");
    } finally {
      setTranscribing(false);
    }
  };

  const stopRecTracks = (stream: MediaStream | null) => {
    try {
      stream?.getTracks().forEach((tr) => tr.stop());
    } catch {}
    if (stream && recStreamRef.current === stream) recStreamRef.current = null;
  };

  const startRec = async () => {
    if (recording || transcribing) return;
    if (!navigator.mediaDevices?.getUserMedia || typeof MediaRecorder === "undefined") {
      // 局域网 http 不是安全上下文：拿不到麦克风 API，改为选录音/音频文件
      toastMsg("选一段录音或音频文件，自动转成文字");
      audioPickRef.current?.click();
      return;
    }
    const token = ++recTokenRef.current;
    let stream: MediaStream | null = null;
    let mr: MediaRecorder | null = null;
    try {
      stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true },
      });
      // 等授权期间已取消/卸载：释放麦克风轨道，不起录、不转写
      if (token !== recTokenRef.current || !aliveRef.current) {
        stopRecTracks(stream);
        return;
      }
      recStreamRef.current = stream;
      const chunks: Blob[] = [];
      mr = new MediaRecorder(stream);
      mr.ondataavailable = (ev) => {
        if (ev.data && ev.data.size) chunks.push(ev.data);
      };
      mr.onstop = async () => {
        stopRecTracks(stream);
        if (recTimerRef.current) {
          clearTimeout(recTimerRef.current);
          recTimerRef.current = null;
        }
        if (!aliveRef.current) return; // 卸载后不再上传转写
        const blob = new Blob(chunks, { type: mr!.mimeType || "audio/webm" });
        if (!blob.size) {
          toastMsg("没录到声音");
          return;
        }
        await doTranscribe(blob);
      };
      mr.start();
      recRef.current = mr;
      setRecording(true);
      recTimerRef.current = window.setTimeout(() => {
        if (recRef.current !== mr) return;
        recRef.current = null;
        setRecording(false);
        try {
          if (mr && mr.state !== "inactive") mr.stop();
          else stopRecTracks(stream);
        } catch {
          stopRecTracks(stream);
        }
        if (aliveRef.current) toastMsg("已到 60 秒，自动结束录音");
      }, 60000);
    } catch (e: any) {
      // getUserMedia / new MediaRecorder / start 任一抛错都要释放轨道，否则麦克风一直占着
      if (mr) {
        try {
          mr.onstop = null;
        } catch {}
      }
      stopRecTracks(stream);
      if (token === recTokenRef.current && aliveRef.current) {
        recRef.current = null;
        setRecording(false);
        toastMsg("麦克风不可用：" + (e?.name || "被拒绝") + "，改用录音文件");
        audioPickRef.current?.click();
      }
    }
  };

  const stopRec = () => {
    recTokenRef.current++; // 作废尚在等待的 getUserMedia
    const mr = recRef.current;
    recRef.current = null;
    setRecording(false);
    if (recTimerRef.current) {
      clearTimeout(recTimerRef.current);
      recTimerRef.current = null;
    }
    try {
      if (mr && mr.state !== "inactive") mr.stop();
      else stopRecTracks(recStreamRef.current);
    } catch {
      stopRecTracks(recStreamRef.current);
    }
  };

  useEffect(() => {
    aliveRef.current = true;
    return () => {
      aliveRef.current = false;
      recTokenRef.current++; // 卸载后 getUserMedia 才 resolve 也不能再起录
      if (recTimerRef.current) {
        clearTimeout(recTimerRef.current);
        recTimerRef.current = null;
      }
      const mr = recRef.current;
      recRef.current = null;
      try {
        if (mr && mr.state !== "inactive") mr.stop();
      } catch {}
      stopRecTracks(recStreamRef.current);
      try {
        listenStop?.();
      } catch {}
    };
  }, []);

  const canSendText = (!!text.trim() || attachments.length > 0) && !uploading && !recording && !transcribing;
  const isStreaming = streaming || busy;
  const prefs = useMotionPrefs();
  const myQueued = queued.filter((q) => (q.sid || "") === (sessionId || ""));
  const goBack = () => {
    // 返回会话列表时让列表标题做 8px 反向入场（SessionsScreen 读取后即删）
    try {
      sessionStorage.setItem("hermes.next.enter", "back");
    } catch {}
    onBack();
  };

  // 斜杠命令补全：只在整段输入是「/ 开头且没有空白」时出现，不影响普通输入/发送
  const slashQ = text.startsWith("/") && !/\s/.test(text) ? text.slice(1).toLowerCase() : null;
  const slashRows = useMemo(
    () =>
      slashQ === null
        ? []
        : slash
            .filter((c) => c.name.replace(/^\//, "").toLowerCase().startsWith(slashQ))
            .slice(0, 8),
    [slashQ, slash]
  );
  const slashOpen = slashQ !== null && slashRows.length > 0 && !slashClosed;
  const slashActive = slashRows.length ? Math.min(slashIdx, slashRows.length - 1) : 0;
  useEffect(() => {
    setSlashIdx(0);
    setSlashMoved(false);
    setSlashClosed(false);
  }, [text]);
  const pickSlash = (name: string) => {
    setText(name + " ");
    setSlashClosed(true);
    requestAnimationFrame(() => taRef.current?.focus());
  };
  const exportNameOf = (title: string) =>
    (String(title || "会话").replace(/[\\/:*?"<>|]/g, "_").trim() || "会话").slice(0, 60) + ".md";
  const canShare = typeof navigator !== "undefined" && typeof (navigator as any).share === "function";
  const doShareExport = async () => {
    if (!expData) return;
    const data = expData;
    const name = exportNameOf(data.title);
    try {
      const nav: any = navigator;
      if (typeof nav?.share !== "function") {
        const ok = await copyText(data.md);
        toastMsg(ok ? "已复制全文" : "分享不可用，复制失败");
        return;
      }
      let shared = false;
      try {
        const F: any = typeof window !== "undefined" ? (window as any).File : null;
        if (typeof F === "function" && typeof nav.canShare === "function") {
          const f = new F([data.md], name, { type: "text/markdown;charset=utf-8" });
          if (nav.canShare({ files: [f] })) {
            await nav.share({ title: data.title, files: [f] });
            shared = true;
          }
        }
      } catch (e: any) {
        if (e?.name === "AbortError") return;
      }
      if (!shared) await nav.share({ title: data.title, text: data.md });
    } catch (e: any) {
      if (e?.name === "AbortError") return;
      const ok = await copyText(data.md);
      toastMsg(ok ? "分享不可用，已复制全文" : "分享失败");
    }
  };
  const doDownloadExport = () => {
    if (!expData) return;
    // 安卓壳有 HermesNative.saveFile 时走原生保存；桥不可用/失败则自动回退 Blob 下载
    const res = saveTextFile(exportNameOf(expData.title), "text/markdown;charset=utf-8", expData.md);
    if (res === "native") return; // saveTextFile 已提示「已保存到手机」
    if (res === "blob") toastMsg("已开始下载");
    else toastMsg("下载失败");
  };

  const doCompress = async () => {
    if (busyAction || isStreaming) return;
    setAskConfirm(null);
    setMenuOpen(false);
    setBusyAction(true);
    try {
      await compressSession();
    } catch (e: any) {
      toastMsg(e?.message || "压缩失败");
    } finally {
      setBusyAction(false);
    }
  };

  const doRewind = async () => {
    if (busyAction || isStreaming) return;
    setAskConfirm(null);
    setMenuOpen(false);
    setBusyAction(true);
    try {
      await rewindLastTurn();
    } catch (e: any) {
      toastMsg(e?.message || "回退失败");
    } finally {
      setBusyAction(false);
    }
  };

  const doSend = async () => {
    // 先记下本次输入快照：发送等待期间用户可能又输入了新内容，不能把新输入覆盖掉
    const snapText = text;
    const t = snapText.trim();
    if (!t && !attachments.length) return;
    if (recording || transcribing) {
      toastMsg("语音处理中，稍等");
      return;
    }
    if (uploading) {
      toastMsg("附件还在上传，稍等一下");
      return;
    }
    if (isStreaming) {
      // 排队队列只带文本：纯附件消息不能排队，明确提示
      if (!t) {
        toastMsg("本轮还在跑，等结束后再发附件");
        return;
      }
      if (attachments.length) {
        toastMsg("本轮还在跑，附件结束后再发");
        return;
      }
      // 先确认排队项已落盘；写入失败保留原文与附件，不清输入框
      if (!enqueueMessage(t)) {
        toastMsg("本机存储不可用，未加入排队，原文已保留");
        return;
      }
      if (textRef.current === snapText) setText("");
      toastMsg("已排队，本轮结束后自动发送");
      return;
    }
    try {
      const ok = await send(t);
      // send 返回 false（存储不可用/未发出）时保留原文与附件；成功时也只在用户没有新输入时清空
      if (ok && textRef.current === snapText) setText("");
    } catch (e: any) {
      toastMsg(e?.message || "发送失败");
    }
  };

  const openMenu = () => setMenuOpen(true);

  const doExport = async () => {
    if (expBusy) return;
    setExpBusy(true);
    try {
      const r = await exportSession(sessionId || undefined);
      if (r) {
        setMenuOpen(false);
        setExpData(r);
      } else toastMsg("导出失败");
    } catch (e: any) {
      toastMsg(e?.message || "导出失败");
    } finally {
      setExpBusy(false);
    }
  };

  const saveRename = async () => {
    const t = renameText.trim();
    if (!t || !sessionId || busyAction) return;
    setBusyAction(true);
    try {
      await renameSession(sessionId, t);
      setRenaming(false);
      setMenuOpen(false);
      toastMsg("已重命名");
    } catch (e: any) {
      toastMsg(e?.message || "重命名失败");
    } finally {
      setBusyAction(false);
    }
  };

  const doBranch = async () => {
    if (busyAction) return;
    setBusyAction(true);
    try {
      await branchSession();
      setMenuOpen(false);
    } catch (e: any) {
      toastMsg(e?.message || "分叉失败");
    } finally {
      setBusyAction(false);
    }
  };

  const recent = sessions.find((s: any) => s.id !== sessionId);
  const isEmptyNew = !sessionId && messages.length === 0 && !loadingSession;

  return (
    <div className="n-page n-chat" data-enter="forward">
      <header className="n-chat-head">
        <IconButton icon="back" label="返回会话列表" onClick={goBack} />
        <div className="n-chat-title">
          <div className="n-chat-t1">{shownTitle}</div>
          <div className="n-chat-t2">
            {srvName}{srv?.profile && srv.profile !== "default" ? ` · ${srv.profile}` : ""}
          </div>
        </div>
        <IconButton icon="more" label="会话菜单" onClick={openMenu} />
      </header>

      <AnimatePresence initial={false}>
        {status !== "online" && (
          <motion.div
            key={status}
            className={"n-banner " + (status === "offline" ? "n-banner-offline" : status === "unauthorized" ? "n-banner-warn" : "n-banner-muted")}
            role="status"
            {...risePresence(prefs)}
          >
            {status === "offline" ? (
              <>
                <Icon name="alert" size={15} />
                <span>已离线{cached ? " · 显示缓存" : ""}</span>
              </>
            ) : status === "unauthorized" ? (
              <>
                <Icon name="lock" size={15} />
                <span>登录已过期，请重新登录</span>
              </>
            ) : (
              <>
                <Spinner size={13} />
                <span>正在重连…{cached ? "（显示缓存）" : ""}</span>
              </>
            )}
          </motion.div>
        )}
      </AnimatePresence>

      <div
        className="n-chat-body"
        ref={listRef}
        onScroll={onScroll}
        onTouchStart={onChatTouchStart}
        onTouchEnd={onChatTouchEnd}
        onTouchCancel={onChatTouchEnd}
      >
        <div className="n-chat-content" ref={contentRef}>
        {loadingSession && messages.length === 0 && (
          <div className="n-chat-loading">
            <Spinner size={16} /> 正在载入会话…
          </div>
        )}
        {isEmptyNew && (
          <div className="n-hero">
            <span className="n-hero-mark" aria-hidden="true">
              <Icon name="spark" size={26} />
            </span>
            <h1 className="n-hero-title">要让{srvName}做什么？</h1>
            <p className="n-hero-text">直接发消息，或在电脑上让它先开始一段工作。审批和提问会出现在下方。</p>
            <div className="n-hero-actions">
              <Btn variant="secondary" onClick={() => fileRef.current?.click()}>
                <Icon name="clip" size={17} /> 选文件
              </Btn>
              {recent && (
                <Btn variant="ghost" onClick={() => openSession(recent.id)}>
                  <Icon name="clock" size={17} /> 继续最近一次
                </Btn>
              )}
            </div>
          </div>
        )}
        {hiddenCount > 0 && (
          <div style={{ display: "flex", justifyContent: "center", padding: "4px 0 10px" }}>
            <Btn variant="ghost" onClick={loadEarlier}>
              加载更早的消息（还有 {hiddenCount} 条）
            </Btn>
          </div>
        )}
        {renderItems.map((it: any, idx: number) =>
          it.kind === "trace" ? (
            <TraceGroup key={it.id + "-" + idx} msgs={it.msgs} />
          ) : (
            <MessageView
              key={it.id || idx}
              m={it.m}
              onRetry={(id) => {
                void retrySend(id).catch((e: any) => toastMsg(e?.message || "重试失败"));
              }}
            />
          )
        )}
        {streaming && messages.length > 0 && !messages[messages.length - 1]?.text && !(messages[messages.length - 1]?.tools || []).length && (
          <div className="n-processing">{srvName} 正在处理…</div>
        )}
        {error && (
          <div className="n-error" role="alert">
            <span>{error}</span>
            {!loadingSession && sessionId && messages.length === 0 && (
              <button type="button" className="n-retry" onClick={() => void openSession(sessionId)}>
                重试
              </button>
            )}
            <button type="button" aria-label="关闭" onClick={() => setError("")}>
              <Icon name="x" size={16} />
            </button>
          </div>
        )}
        <div className="n-chat-end" />
        </div>
      </div>

      {showJump && (
        <div className="n-jump-row">
          <button type="button" className="n-jump" onClick={jumpBottom}>
            <Icon name="down" size={16} /> {hasNew ? "新内容" : "回到底部"}
          </button>
        </div>
      )}

      <TodoBar />

      <AnimatePresence initial={false}>
        {approvals.length > 0 && (
          <motion.div
            key={String(approvals[0]?.request_id || approvals[0]?.prompt_id || approvals[0]?.id || "approval")}
            className="n-dock"
            {...approvalPresence(prefs)}
          >
            <ApprovalCard a={approvals[0]} srvName={srvName} sessTitle={shownTitle} />
          </motion.div>
        )}
      </AnimatePresence>

      {myQueued.length > 0 && (
        <div className="n-queue" role="status">
          <span>排队中 {myQueued.length} 条</span>
          {myQueued.map((q) => (
            <span className="n-queue-item" key={q.id} title={q.text}>
              {q.text.slice(0, 24)}
              <button
                type="button"
                aria-label="取消排队"
                style={{ marginLeft: 4 }}
                onClick={() => removeQueued(q.id)}
              >
                <Icon name="x" size={15} />
              </button>
            </span>
          ))}
        </div>
      )}

      <AnimatePresence initial={false}>
        {attachments.length > 0 && (
          <motion.div
            className="n-atts"
            key="atts"
            initial={prefs.reduced || prefs.lite ? { opacity: 0 } : { opacity: 0, y: 4 }}
            animate={{ opacity: 1, y: 0, transition: { duration: prefs.reduced || prefs.lite ? DURATION.fast : DURATION.local, ease: prefs.reduced || prefs.lite ? "linear" : EASE.enter } }}
            exit={{ opacity: 0, transition: { duration: DURATION.fast, ease: "linear" } }}
          >
            <AnimatePresence initial={false}>
              {attachments.map((a, i) => (
                <motion.span
                  className="n-att-chip"
                  key={(a as any).ref || (a as any).id || i}
                  {...risePresence(prefs)}
                >
                  <Icon name="file" size={15} />
                  <span className="n-att-name">{a.name}</span>
                  <button type="button" aria-label={`移除 ${a.name}`} onClick={() => removeAttachment(i)}>
                    <Icon name="x" size={14} />
                  </button>
                </motion.span>
              ))}
            </AnimatePresence>
            {uploading && (
              <motion.span className="n-att-uploading" {...risePresence(prefs)}>
                <Spinner size={13} /> 上传中…
              </motion.span>
            )}
          </motion.div>
        )}
      </AnimatePresence>

      <UsageBar />

      {slashOpen && (
        <div className="n-slash" role="listbox" aria-label="斜杠命令">
          {slashRows.map((c, i) => (
            <button
              type="button"
              key={c.name}
              role="option"
              aria-selected={i === slashActive}
              className={"n-slash-item" + (i === slashActive ? " on" : "")}
              onClick={() => pickSlash(c.name)}
            >
              <span className="n-slash-name">{c.name}</span>
              {c.desc && <span className="n-slash-desc">{c.desc}</span>}
            </button>
          ))}
        </div>
      )}

      <div className="n-composer">
        <input
          ref={fileRef}
          type="file"
          className="n-file-hidden"
          onChange={async (e) => {
            const input = e.currentTarget;
            const files = Array.from(input.files || []);
            input.value = "";
            // 多选：逐个上传（串行，避免并发写 attachments 互相覆盖）；
            // 期间切会话/切电脑/新建则中止后续文件，不让旧上传把附件挂到新会话
            const seq = getOpenSeq();
            const srv0 = useStore.getState().currentId;
            for (const f of files) {
              const cur = useStore.getState();
              if (getOpenSeq() !== seq || cur.currentId !== srv0) break;
              try {
                await attachFile(f);
              } catch (err: any) {
                toastMsg(err?.message || "上传失败");
              }
            }
          }}
          multiple
        />
        <input
          ref={audioPickRef}
          type="file"
          accept="audio/*"
          className="n-file-hidden"
          onChange={async (e) => {
            const f = e.target.files?.[0];
            e.currentTarget.value = "";
            if (f) await doTranscribe(f);
          }}
        />
        <IconButton
          icon="clip"
          label="添加附件"
          disabled={uploading || status === "offline"}
          onClick={() => fileRef.current?.click()}
        />
        <div className="n-inputbox">
        <textarea
          ref={taRef as any}
          className="n-ta"
          rows={1}
          value={text}
          placeholder={
            recording
              ? "正在录音…再点一次结束"
              : transcribing
              ? "语音转文字中…"
              : status === "offline"
              ? "已离线，发送会先存入待发箱"
              : status === "unauthorized"
              ? "登录已过期，请重新登录后再发"
              : status === "connecting"
              ? "正在连接，发送会先存入待发箱"
              : "发消息给 Hermes"
          }
          aria-label="消息"
          onChange={(e) => setText(e.target.value)}
          onKeyDown={(e) => {
            if (e.nativeEvent.isComposing || e.keyCode === 229) return;
            if (slashOpen && slashRows.length) {
              if (e.key === "ArrowDown") {
                e.preventDefault();
                setSlashMoved(true);
                setSlashIdx((i) => (i + 1) % slashRows.length);
                return;
              }
              if (e.key === "ArrowUp") {
                e.preventDefault();
                setSlashMoved(true);
                setSlashIdx((i) => (i - 1 + slashRows.length) % slashRows.length);
                return;
              }
              if (e.key === "Tab") {
                e.preventDefault();
                pickSlash(slashRows[slashActive].name);
                return;
              }
              if (e.key === "Escape") {
                e.preventDefault();
                setSlashClosed(true);
                return;
              }
              if (e.key === "Enter" && !e.shiftKey && slashMoved) {
                e.preventDefault();
                pickSlash(slashRows[slashActive].name);
                return;
              }
            }
            const fine = typeof window !== "undefined" && window.matchMedia?.("(pointer: fine)").matches;
            if (e.key === "Enter" && !e.shiftKey && fine) {
              e.preventDefault();
              doSend();
            }
          }}
        />
        <button
          type="button"
          className={"n-iconbtn n-micbtn" + (recording ? " rec" : "")}
          aria-label={recording ? "停止录音" : "语音输入"}
          disabled={transcribing || status === "offline"}
          onClick={() => (recording ? stopRec() : void startRec())}
        >
          {transcribing ? <Spinner size={15} /> : <Icon name={recording ? "stop" : "mic"} size={20} />}
        </button>
        <div className="n-send-wrap">
          <AnimatePresence initial={false}>
            {isStreaming && !text.trim() ? (
              <motion.button
                key="stop"
                type="button"
                className="n-send n-stop"
                aria-label="停止生成"
                onClick={() => stop()}
                initial={{ opacity: 0, scale: prefs.reduced || prefs.lite ? 1 : 0.88 }}
                animate={{ opacity: 1, scale: 1 }}
                exit={{ opacity: 0, scale: prefs.reduced || prefs.lite ? 1 : 0.88 }}
                transition={
                  prefs.reduced || prefs.lite
                    ? { duration: DURATION.fast }
                    : { duration: DURATION.local, ease: EASE.enter }
                }
              >
                <Icon name="stop" size={20} />
              </motion.button>
            ) : (
              <motion.button
                key="send"
                type="button"
                className="n-send"
                aria-label={isStreaming ? "排队发送" : "发送"}
                disabled={!canSendText || uploading}
                onClick={doSend}
                initial={{ opacity: 0, scale: prefs.reduced || prefs.lite ? 1 : 0.88 }}
                animate={{ opacity: 1, scale: 1 }}
                exit={{ opacity: 0, scale: prefs.reduced || prefs.lite ? 1 : 0.88 }}
                transition={
                  prefs.reduced || prefs.lite
                    ? { duration: DURATION.fast }
                    : { duration: DURATION.local, ease: EASE.enter }
                }
              >
                <Icon name="send" size={20} />
              </motion.button>
            )}
          </AnimatePresence>
        </div>
        </div>
      </div>

      {/* 更多菜单 */}
      <Sheet open={menuOpen && !renaming && !expData} onClose={() => setMenuOpen(false)} title={shownTitle}>
        <div className="n-action-list">
          <SheetAction icon="plus" onClick={() => { setMenuOpen(false); newChat(); }}>
            新对话
          </SheetAction>
          {sessionId && (
            <>
              <SheetAction
                icon="edit"
                onClick={() => {
                  setRenameText(shownTitle);
                  setRenaming(true);
                }}
              >
                重命名
              </SheetAction>
              <SheetAction icon="branch" onClick={doBranch} disabled={busyAction || streaming}>
                分叉为新会话
              </SheetAction>
              <SheetAction icon="export" onClick={doExport} disabled={expBusy}>
                {expBusy ? "正在导出…" : "导出对话"}
              </SheetAction>
              <SheetAction
                icon="file"
                onClick={() => {
                  setMenuOpen(false);
                  setAskConfirm("compress");
                }}
                disabled={busyAction || streaming}
              >
                压缩上下文
              </SheetAction>
              <SheetAction
                icon="refresh"
                onClick={() => {
                  setMenuOpen(false);
                  setAskConfirm("rewind");
                }}
                disabled={busyAction || streaming}
              >
                回退上一轮
              </SheetAction>
            </>
          )}
          <SheetAction
            icon="git"
            onClick={() => {
              setMenuOpen(false);
              try {
                sessionStorage.setItem("hermes.next.fromChat", String(Date.now()));
              } catch {}
              openSub("git");
            }}
          >
            Git 改动
          </SheetAction>
          <SheetAction
            icon="terminal"
            onClick={() => {
              setMenuOpen(false);
              try {
                sessionStorage.setItem("hermes.next.fromChat", String(Date.now()));
              } catch {}
              openSub("terminal");
            }}
          >
            终端
          </SheetAction>
        </div>
      </Sheet>

      {/* 压缩上下文确认 */}
      <ConfirmSheet
        open={askConfirm === "compress"}
        title="压缩上下文"
        text={
          <>
            压缩当前会话上下文？<br />
            较早的对话会被摘要替代，后续回复将基于摘要继续。
          </>
        }
        confirmLabel="压缩"
        danger
        busy={busyAction}
        onCancel={() => {
          if (!busyAction) setAskConfirm(null);
        }}
        onConfirm={doCompress}
      />

      {/* 回退上一轮确认 */}
      <ConfirmSheet
        open={askConfirm === "rewind"}
        title="回退上一轮"
        text={
          <>
            回退到最后一轮提问之前？<br />
            最后一轮提问和它之后的回复都会被删除，不可恢复。
          </>
        }
        confirmLabel="回退"
        danger
        busy={busyAction}
        onCancel={() => {
          if (!busyAction) setAskConfirm(null);
        }}
        onConfirm={doRewind}
      />

      {/* 重命名 */}
      <Sheet open={renaming} onClose={() => (busyAction ? null : setRenaming(false))} title="重命名会话">
        <div className="n-form">
          <input
            className="n-input"
            autoFocus
            value={renameText}
            onChange={(e) => setRenameText(e.target.value)}
            onKeyDown={(e) => {
              if (e.nativeEvent.isComposing || e.keyCode === 229) return;
              if (e.key === "Enter") {
                e.preventDefault();
                saveRename();
              }
            }}
            aria-label="会话名称"
          />
          <div className="n-form-actions">
            <Btn variant="secondary" block onClick={() => setRenaming(false)} disabled={busyAction}>
              取消
            </Btn>
            <Btn variant="primary" block busy={busyAction} disabled={!renameText.trim()} onClick={saveRename}>
              保存
            </Btn>
          </div>
        </div>
      </Sheet>

      {/* 导出预览 */}
      <Sheet
        open={!!expData}
        onClose={() => setExpData(null)}
        title={
          <div className="n-sheet-head2">
            <div className="n-sheet-sess-title">导出对话</div>
            <div className="n-sheet-sub">全文 · {expData?.title}</div>
          </div>
        }
      >
        <pre className="n-export-preview">{expData?.md?.slice(0, 6000) || ""}</pre>
        {!!expData?.md && expData.md.length > 6000 && (
          <div className="n-share-hint">
            <Icon name="info" size={14} />
            <span>
              预览只显示前 6000 字，完整内容共 {expData.md.length} 字；「复制全文」「分享」「下载 .md」都会使用完整内容。
            </span>
          </div>
        )}
        <div className="n-form-actions">
          <Btn variant="secondary" block onClick={() => setExpData(null)}>
            关闭
          </Btn>
          <Btn
            variant="primary"
            block
            onClick={async () => {
              if (!expData) return;
              const ok = await copyText(expData.md);
              toastMsg(ok ? "已复制全文" : "复制失败，请长按选择");
            }}
          >
            复制全文
          </Btn>
        </div>
        <div className="n-form-actions">
          {canShare && (
            <Btn variant="secondary" block onClick={() => void doShareExport()}>
              分享
            </Btn>
          )}
          <Btn variant="secondary" block onClick={doDownloadExport}>
            下载 .md
          </Btn>
        </div>
      </Sheet>
    </div>
  );
}
