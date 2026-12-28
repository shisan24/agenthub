import { useEffect, useId, useRef, useState, type ReactNode, type CSSProperties } from "react";
import { useStore } from "../store";

/* ---------------- icons: 24 grid, 1.8 stroke, round caps ---------------- */

const P: Record<string, ReactNode> = {
  plus: <path d="M12 5v14M5 12h14" />,
  search: <><circle cx="11" cy="11" r="7" /><path d="M20 20l-3.2-3.2" /></>,
  x: <path d="M6 6l12 12M18 6L6 18" />,
  send: <path d="M12 19V5M5.5 11.5L12 5l6.5 6.5" />,
  stop: <rect x="7" y="7" width="10" height="10" rx="2" />,
  back: <path d="M14.5 5.5L8 12l6.5 6.5" />,
  more: <><circle cx="5" cy="12" r="1.2" /><circle cx="12" cy="12" r="1.2" /><circle cx="19" cy="12" r="1.2" /></>,
  clip: <path d="M20.5 11.5l-8.2 8.2a5 5 0 01-7.1-7.1l8.6-8.6a3.4 3.4 0 014.8 4.8l-8.5 8.5a1.8 1.8 0 01-2.5-2.5l7.6-7.6" />,
  check: <path d="M5 12.5l4.5 4.5L19 6.5" />,
  down: <path d="M6 9.5l6 6 6-6" />,
  right: <path d="M9.5 6l6 6-6 6" />,
  chat: <path d="M4.5 6.5A2.5 2.5 0 017 4h10a2.5 2.5 0 012.5 2.5v7A2.5 2.5 0 0117 16H9l-4.5 3.5v-13z" />,
  inbox: <><path d="M4 13l2.5-7.5h11L20 13v5a2 2 0 01-2 2H6a2 2 0 01-2-2v-5z" /><path d="M4 13h4l1.5 2.5h5L16 13h4" /></>,
  grid: <><rect x="4" y="4" width="6.5" height="6.5" rx="1.6" /><rect x="13.5" y="4" width="6.5" height="6.5" rx="1.6" /><rect x="4" y="13.5" width="6.5" height="6.5" rx="1.6" /><rect x="13.5" y="13.5" width="6.5" height="6.5" rx="1.6" /></>,
  settings: <><path d="M4 7h10M18 7h2M4 17h2M10 17h10" /><circle cx="16" cy="7" r="2.2" /><circle cx="8" cy="17" r="2.2" /></>,
  copy: <><rect x="8" y="8" width="11" height="11" rx="2.2" /><path d="M16 8V6.2A2.2 2.2 0 0013.8 4H6.2A2.2 2.2 0 004 6.2v7.6A2.2 2.2 0 006.2 16H8" /></>,
  clock: <><circle cx="12" cy="12" r="8" /><path d="M12 8v4.5l3 1.8" /></>,
  refresh: <path d="M20 11a8 8 0 10-2.3 6.4M20 5v6h-6" />,
  trash: <><path d="M4 7h16M9 7V5h6v2M6.5 7l.8 12h9.4l.8-12M10 11v5M14 11v5" /></>,
  pin: <path d="M9 4h6l-.7 6.2 3.2 3.3H6.5l3.2-3.3L9 4zM12 13.5V20" />,
  edit: <path d="M4 20h4l11-11-4-4L4 16v4zM13.5 6.5l4 4" />,
  export: <path d="M12 15V4M8 8l4-4 4 4M5 13v5a2 2 0 002 2h10a2 2 0 002-2v-5" />,
  file: <path d="M7 3.5h7l4 4V20a1 1 0 01-1 1H7a1 1 0 01-1-1V4.5a1 1 0 011-1zM14 3.5V8h4" />,
  folder: <path d="M3.5 7.5A2 2 0 015.5 5.5H10l2 2h6.5a2 2 0 012 2V18a1.5 1.5 0 01-1.5 1.5h-14A1.5 1.5 0 013.5 18V7.5z" />,
  git: <><circle cx="6" cy="6" r="2.2" /><circle cx="6" cy="18" r="2.2" /><circle cx="18" cy="10" r="2.2" /><path d="M6 8.2v7.6M18 12.2c0 3-3 3.2-6 3.2H8.2" /></>,
  terminal: <><rect x="3.5" y="4.5" width="17" height="15" rx="2" /><path d="M7 9.5l3 2.5-3 2.5M12.5 14.5H17" /></>,
  sun: <><circle cx="12" cy="12" r="4" /><path d="M12 2.5v2M12 19.5v2M2.5 12h2M19.5 12h2M5 5l1.4 1.4M17.6 17.6L19 19M19 5l-1.4 1.4M6.4 17.6L5 19" /></>,
  moon: <path d="M20 14.5A8 8 0 019.5 4 8.2 8.2 0 1020 14.5z" />,
  monitor: <><rect x="3.5" y="4.5" width="17" height="11" rx="2" /><path d="M8.5 20h7M12 15.5V20" /></>,
  alert: <><path d="M12 4l9 15.5H3L12 4z" /><path d="M12 10v4.5M12 17.2v.1" /></>,
  lock: <><rect x="5.5" y="10.5" width="13" height="9" rx="2" /><path d="M8.5 10.5V8a3.5 3.5 0 017 0v2.5" /></>,
  computer: <><rect x="3.5" y="4.5" width="17" height="11" rx="2" /><path d="M8.5 20h7M12 15.5V20" /></>,
  chevron: <path d="M6 9.5l6 6 6-6" />,
  spark: <path d="M12 3l1.8 5.4L19 10l-5.2 1.6L12 17l-1.8-5.4L5 10l5.2-1.6L12 3z" />,
  bell: <path d="M6 16V11a6 6 0 1112 0v5l1.5 2h-15L6 16zM10 20.5a2 2 0 004 0" />,
  mic: <><rect x="9" y="3.5" width="6" height="11" rx="3" /><path d="M5.5 11.5a6.5 6.5 0 0013 0M12 18v2.5" /></>,
  volume: <><path d="M4 9.5v5h3.5L12 18.5v-13L7.5 9.5H4z" /><path d="M15.5 9a4.2 4.2 0 010 6M18 6.5a7.5 7.5 0 010 11" /></>,
  info: <><circle cx="12" cy="12" r="8.5" /><path d="M12 11v5M12 7.8v.2" /></>,
  branch: <><circle cx="7" cy="6" r="2" /><circle cx="7" cy="18" r="2" /><circle cx="17" cy="9" r="2" /><path d="M7 8v8M17 11c0 3-4 3-8 3.2" /></>,
};

export function Icon({ name, size = 22, style }: { name: string; size?: number; style?: CSSProperties }) {
  return (
    <svg
      className="n-ic"
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={1.8}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      style={style}
    >
      {P[name] || P.info}
    </svg>
  );
}

export function Spinner({ size = 16 }: { size?: number }) {
  return <span className="n-spin" style={{ width: size, height: size }} aria-hidden="true" />;
}

/* ---------------- buttons ---------------- */

export function IconButton({
  icon,
  label,
  onClick,
  disabled,
  busy,
  className = "",
  children,
}: {
  icon?: string;
  label: string;
  onClick?: (e: React.MouseEvent) => void;
  disabled?: boolean;
  busy?: boolean;
  className?: string;
  children?: ReactNode;
}) {
  return (
    <button
      type="button"
      className={"n-iconbtn " + className}
      aria-label={label}
      title={label}
      disabled={disabled}
      onClick={onClick}
    >
      {busy ? <Spinner size={16} /> : icon ? <Icon name={icon} size={22} /> : children}
    </button>
  );
}

export function Btn({
  children,
  variant = "secondary",
  onClick,
  disabled,
  busy,
  type = "button",
  block,
  className = "",
}: {
  children: ReactNode;
  variant?: "primary" | "secondary" | "ghost" | "danger" | "warm";
  onClick?: (e: React.MouseEvent) => void;
  disabled?: boolean;
  busy?: boolean;
  type?: "button" | "submit";
  block?: boolean;
  className?: string;
}) {
  return (
    <button
      type={type}
      className={`n-btn n-btn-${variant}${block ? " n-block" : ""} ${className}`}
      disabled={disabled || busy}
      onClick={onClick}
    >
      {busy && <Spinner size={15} />}
      {children}
    </button>
  );
}

/* ---------------- bottom sheet ---------------- */

export function Sheet({
  open,
  onClose,
  title,
  children,
}: {
  open: boolean;
  onClose: () => void;
  title?: ReactNode;
  children: ReactNode;
}) {
  const titleId = useId();
  const sheetRef = useRef<HTMLDivElement | null>(null);
  const maskRef = useRef<HTMLDivElement | null>(null);
  const prevFocus = useRef<HTMLElement | null>(null);
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;
  const [closing, setClosing] = useState(false);
  const [phase, setPhase] = useState<"enter" | "idle" | "closing">("idle");
  const wasOpenRef = useRef(open);
  const titleRef = useRef<ReactNode>(title);
  const childrenRef = useRef<ReactNode>(children);
  if (open) {
    titleRef.current = title;
    childrenRef.current = children;
  }

  // open=false 时保留最后快照播完退场动画；原生返回已完成时不拖延
  useEffect(() => {
    const was = wasOpenRef.current;
    wasOpenRef.current = open;
    if (open) {
      if (maskRef.current) delete maskRef.current.dataset.skip;
      setClosing(false);
      setPhase("enter");
      const t = window.setTimeout(() => setPhase("idle"), 260);
      return () => window.clearTimeout(t);
    }
    if (!was) return;
    if (maskRef.current?.dataset.skip === "1") {
      setClosing(false);
      setPhase("idle");
      return;
    }
    setClosing(true);
    setPhase("closing");
    const t = window.setTimeout(() => {
      setClosing(false);
      setPhase("idle");
    }, 190);
    return () => window.clearTimeout(t);
  }, [open]);

  useEffect(() => {
    if (!open) return;
    prevFocus.current = (document.activeElement as HTMLElement | null) || null;
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape" || e.defaultPrevented) return;
      // 多层 Sheet 时只关最上层
      const masks = document.querySelectorAll<HTMLElement>(".n-sheet-mask");
      if (!masks.length || masks[masks.length - 1] !== maskRef.current) return;
      e.preventDefault();
      onCloseRef.current();
    };
    // 软键盘弹起时把弹层内正在输入的控件滚进可视区
    const onFocusIn = (e: Event) => {
      const t = e.target as HTMLElement | null;
      if (!t || !sheetRef.current || !sheetRef.current.contains(t)) return;
      window.setTimeout(() => {
        try {
          const reduce =
            typeof window.matchMedia === "function" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
          t.scrollIntoView({ block: "center", behavior: reduce ? "auto" : "smooth" });
        } catch {
          try {
            t.scrollIntoView();
          } catch {}
        }
      }, 250);
    };
    window.addEventListener("keydown", onKey);
    document.addEventListener("focusin", onFocusIn);
    const focusTimer = window.setTimeout(() => {
      const el = sheetRef.current;
      if (!el) return;
      const target = el.querySelector<HTMLElement>(
        "input:not([disabled]), textarea:not([disabled]), select:not([disabled]), button:not([disabled])"
      );
      try {
        (target || el).focus({ preventScroll: true });
      } catch {}
    }, 30);
    return () => {
      window.clearTimeout(focusTimer);
      window.removeEventListener("keydown", onKey);
      document.removeEventListener("focusin", onFocusIn);
      const pf = prevFocus.current;
      prevFocus.current = null;
      if (pf && typeof pf.focus === "function" && document.contains(pf)) {
        window.setTimeout(() => {
          try {
            pf.focus({ preventScroll: true });
          } catch {}
        }, 0);
      }
    };
  }, [open]);

  const show = open || closing;
  if (!show) return null;
  return (
    <div
      ref={maskRef}
      className={"n-sheet-mask" + (closing ? " closing" : "")}
      data-phase={phase}
      onClick={() => {
        if (open) onClose();
      }}
      role="presentation"
    >
      <div
        ref={sheetRef}
        className="n-sheet"
        role="dialog"
        aria-modal="true"
        aria-labelledby={title ? titleId : undefined}
        tabIndex={-1}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="n-sheet-grip" aria-hidden="true" />
        {(open ? title : titleRef.current) && (
          <div className="n-sheet-title" id={titleId}>
            {open ? title : titleRef.current}
          </div>
        )}
        <div className="n-sheet-body">{open ? children : childrenRef.current}</div>
      </div>
    </div>
  );
}

/** 自绘底部确认层（替代 window.confirm，裸 WebView 也可用）。 */
export function ConfirmSheet({
  open,
  title,
  text,
  confirmLabel = "确定",
  cancelLabel = "取消",
  danger,
  busy,
  onCancel,
  onConfirm,
}: {
  open: boolean;
  title?: ReactNode;
  text?: ReactNode;
  confirmLabel?: string;
  cancelLabel?: string;
  danger?: boolean;
  busy?: boolean;
  onCancel: () => void;
  onConfirm: () => void | Promise<void>;
}) {
  return (
    <Sheet open={open} onClose={() => { if (!busy) onCancel(); }} title={title || "请确认"}>
      <div className="n-confirm">
        {text ? <div className="n-confirm-text">{text}</div> : null}
        <div className="n-confirm-actions">
          <Btn variant="secondary" block disabled={busy} onClick={onCancel}>
            {cancelLabel}
          </Btn>
          <Btn variant={danger ? "danger" : "primary"} block busy={busy} onClick={onConfirm}>
            {confirmLabel}
          </Btn>
        </div>
      </div>
    </Sheet>
  );
}

export function SheetAction({
  icon,
  danger,
  onClick,
  disabled,
  children,
}: {
  icon?: string;
  danger?: boolean;
  onClick?: () => void;
  disabled?: boolean;
  children: ReactNode;
}) {
  return (
    <button
      type="button"
      className={"n-sheet-action" + (danger ? " danger" : "")}
      onClick={onClick}
      disabled={disabled}
    >
      {icon && <Icon name={icon} size={20} />}
      <span>{children}</span>
    </button>
  );
}

/* ---------------- toast ---------------- */

export function ToastHost() {
  const toast = useStore((s) => s.toast);
  const [shown, setShown] = useState(toast);
  const [closing, setClosing] = useState(false);
  useEffect(() => {
    if (toast) {
      setShown(toast);
      setClosing(false);
      return;
    }
    if (!shown) return;
    setClosing(true);
    const t = window.setTimeout(() => {
      setShown("");
      setClosing(false);
    }, 160);
    return () => window.clearTimeout(t);
  }, [toast, shown]);
  if (!shown) return null;
  return (
    <div className={"n-toast" + (closing ? " closing" : "")} role="status" aria-live="polite">
      {shown}
    </div>
  );
}

/* ---------------- utils ---------------- */

export function toDate(v: any): Date | null {
  if (v == null || v === "") return null;
  if (typeof v === "number") return new Date(v < 1e12 ? v * 1000 : v);
  const n = Number(v);
  if (!Number.isNaN(n) && /^\d+(\.\d+)?$/.test(String(v).trim())) {
    return new Date(n < 1e12 ? n * 1000 : n);
  }
  const d = new Date(v);
  return Number.isNaN(d.getTime()) ? null : d;
}

export function fmtClock(v: any): string {
  const d = toDate(v);
  if (!d) return "";
  const now = new Date();
  const hh = String(d.getHours()).padStart(2, "0");
  const mm = String(d.getMinutes()).padStart(2, "0");
  if (d.toDateString() === now.toDateString()) return `${hh}:${mm}`;
  const y = new Date(now);
  y.setDate(now.getDate() - 1);
  if (d.toDateString() === y.toDateString()) return "昨天";
  if (d.getFullYear() === now.getFullYear()) return `${d.getMonth() + 1}月${d.getDate()}日`;
  return `${d.getFullYear()}/${d.getMonth() + 1}/${d.getDate()}`;
}

export function dayGroup(v: any): "today" | "yesterday" | "earlier" {
  const d = toDate(v);
  if (!d) return "earlier";
  const now = new Date();
  if (d.toDateString() === now.toDateString()) return "today";
  const y = new Date(now);
  y.setDate(now.getDate() - 1);
  if (d.toDateString() === y.toDateString()) return "yesterday";
  return "earlier";
}

export function normalizeTodos(raw: any): { content: string; status: string }[] {
  if (!Array.isArray(raw)) return [];
  return raw
    .map((t: any) =>
      typeof t === "string"
        ? { content: t, status: "pending" }
        : {
            content: String(
              t?.content || t?.text || t?.title || t?.subject || (t ? JSON.stringify(t) : "")
            ),
            status: String(t?.status || "pending"),
          }
    )
    .filter((t) => !!t.content);
}

export function isTodoDone(status: string): boolean {
  return status === "completed" || status === "done";
}

export async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {}
  try {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    ta.select();
    const ok = document.execCommand("copy");
    document.body.removeChild(ta);
    return ok;
  } catch {
    return false;
  }
}

/** UTF-8 文本 → base64：分块编码，避免 btoa 直接吃 Unicode 抛错、大文本一次展开爆栈。 */
export function textToBase64(text: string): string {
  const bytes = new TextEncoder().encode(String(text ?? ""));
  const CHUNK = 0x8000;
  let bin = "";
  for (let i = 0; i < bytes.length; i += CHUNK) {
    const end = Math.min(i + CHUNK, bytes.length);
    let part = "";
    for (let j = i; j < end; j++) part += String.fromCharCode(bytes[j]);
    bin += part;
  }
  return btoa(bin);
}

export type SaveTextOutcome = "native" | "blob" | "failed";

/**
 * 保存文本文件：安卓壳 `window.HermesNative.saveFile(name, mime, base64)` 存在时优先走原生保存
 * （UTF-8 文本分块 base64，避免 btoa 吃 Unicode 报错）；桥返回 false 或抛错时提示并回退到浏览器
 * Blob 下载；没有桥时保持原 Blob 下载逻辑不变。
 * 返回："native" 原生已保存（已 toast），"blob" 已触发 Blob 下载（由调用方提示），"failed" 保存失败。
 */
export function saveTextFile(filename: string, mime: string, text: string): SaveTextOutcome {
  const name = String(filename || "").trim() || "download.txt";
  const body = String(text ?? "");
  const toast = (msg: string) => {
    try {
      useStore.getState().toastMsg(msg);
    } catch {}
  };
  try {
    const nav: any = typeof window !== "undefined" ? (window as any).HermesNative : null;
    if (nav && typeof nav.saveFile === "function") {
      let saved = false;
      try {
        saved = nav.saveFile(name, mime, textToBase64(body)) === true;
      } catch {
        saved = false;
      }
      if (saved) {
        toast("已保存到手机");
        return "native";
      }
      toast("系统保存失败，改用浏览器下载");
    }
  } catch {}
  try {
    const blob = new Blob([body], { type: mime });
    const url = URL.createObjectURL(blob);
    const el = document.createElement("a");
    el.href = url;
    el.download = name;
    document.body.appendChild(el);
    el.click();
    el.remove();
    setTimeout(() => URL.revokeObjectURL(url), 5000);
    return "blob";
  } catch {
    return "failed";
  }
}

export function useAutoGrow(value: string, max = 132) {
  const ref = useRef<HTMLTextAreaElement | null>(null);
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = Math.min(el.scrollHeight, max) + "px";
  }, [value, max]);
  return ref;
}
