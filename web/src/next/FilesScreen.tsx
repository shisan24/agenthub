import { useEffect, useMemo, useRef, useState } from "react";
import { useStore } from "../store";
import { apiFetch } from "../lib/api";
import SubPage from "./SubPage";
import { Btn, Icon, IconButton, Sheet, Spinner, copyText } from "./ui";

const TEXT_EXT =
  /\.(txt|md|markdown|json|jsonl|js|mjs|cjs|ts|tsx|jsx|css|scss|less|html?|xml|svg|py|rb|go|rs|java|kt|swift|c|h|cc|cpp|hpp|cs|php|sh|bash|zsh|ps1|bat|cmd|sql|yml|yaml|toml|ini|cfg|conf|env|log|csv|tsv|vue|svelte|astro|lua|r|pl|dockerfile|gitignore|editorconfig)$/i;

function fmtSize(n: any): string {
  const x = Number(n) || 0;
  if (x < 1024) return `${x} B`;
  if (x < 1024 * 1024) return `${(x / 1024).toFixed(x < 10240 ? 1 : 0)} KB`;
  return `${(x / 1024 / 1024).toFixed(1)} MB`;
}

function decodeDataUrl(du: string): string {
  const i = du.indexOf(",");
  if (i < 0) return "";
  const head = du.slice(0, i);
  const body = du.slice(i + 1);
  if (head.includes(";base64")) {
    try {
      const bin = atob(body);
      const u8 = new Uint8Array(bin.length);
      for (let k = 0; k < bin.length; k++) u8[k] = bin.charCodeAt(k);
      return new TextDecoder("utf-8", { fatal: false }).decode(u8);
    } catch {
      return "";
    }
  }
  try {
    return decodeURIComponent(body);
  } catch {
    return body;
  }
}

// 大文本分块预览：超过 500KB 不再直接拒绝，改从 /hub/files/read-chunk 按 128KB 分块拉取
const TEXT_PREVIEW_LIMIT = 500 * 1024;
const CHUNK_SIZE = 131072;
const CHUNK_MAX = 1024 * 1024; // 前端最多累计预览 1MB
const LEGACY_FALLBACK_MAX = 2 * 1024 * 1024; // 旧 Hub 不支持分块时，回退整文件读取的上限

function base64ToBytes(b64: string): Uint8Array | null {
  try {
    const clean = String(b64 || "").replace(/\s+/g, "");
    if (!clean) return new Uint8Array(0);
    const bin = atob(clean);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  } catch {
    return null;
  }
}

type ChunkFetchResult =
  | {
      kind: "ok";
      bytes: Uint8Array;
      offset: number;
      nextOffset: number;
      eof: boolean;
      totalSize?: number;
      contentType?: string;
    }
  | { kind: "unsupported" }
  | { kind: "error"; status?: number; detail?: string };

async function fetchReadChunk(
  base: string,
  profile: string,
  filePath: string,
  offset: number,
  limit: number,
  signal?: AbortSignal
): Promise<ChunkFetchResult> {
  const qs =
    `path=${encodeURIComponent(filePath)}&offset=${offset}&limit=${limit}` +
    `&profile=${encodeURIComponent(profile)}`;
  let r: Response;
  try {
    // /hub 端点与 App 同源托管：base 为空时走相对地址；credentials include 才会带上配对设备 cookie
    r = await fetch((base || "") + `/hub/files/read-chunk?${qs}`, {
      method: "GET",
      credentials: "include",
      headers: { Accept: "application/json" },
      signal,
    });
  } catch (e: any) {
    if (signal?.aborted || e?.name === "AbortError") return { kind: "error", detail: "" };
    return { kind: "error", detail: "连不上电脑" };
  }
  if (r.status === 404) return { kind: "unsupported" };
  const ct = r.headers.get("content-type") || "";
  // 旧 Hub 可能把未知路径回退成 HTML 页面：非 JSON 一律按不支持处理
  if (!ct.includes("json")) return { kind: "unsupported" };
  let j: any = null;
  try {
    j = await r.json();
  } catch {
    return { kind: "error", status: r.status };
  }
  if (!r.ok) {
    const raw = typeof j?.detail === "string" ? j.detail : typeof j?.error === "string" ? j.error : "";
    return { kind: "error", status: r.status, detail: raw.slice(0, 120) };
  }
  if (!j || typeof j !== "object" || j.ok === false) {
    const raw = typeof j?.detail === "string" ? j.detail : typeof j?.error === "string" ? j.error : "";
    return raw ? { kind: "error", status: r.status, detail: raw.slice(0, 120) } : { kind: "unsupported" };
  }
  if (typeof j.data_b64 !== "string") return { kind: "unsupported" };
  const bytes = base64ToBytes(j.data_b64);
  if (!bytes) return { kind: "error", detail: "分块内容解码失败" };
  const offNum = Number(j.offset);
  const respOffset = Number.isFinite(offNum) && offNum >= 0 ? offNum : offset;
  const nextNum = Number(j.next_offset);
  const nextOffset = Number.isFinite(nextNum) && nextNum >= respOffset ? nextNum : respOffset + bytes.length;
  const totalNum = Number(j.total_size);
  const totalSize = Number.isFinite(totalNum) && totalNum >= 0 ? totalNum : undefined;
  return {
    kind: "ok",
    bytes,
    offset: respOffset,
    nextOffset,
    eof: !!j.eof,
    totalSize,
    contentType: typeof j.content_type === "string" ? j.content_type : undefined,
  };
}

function chunkErrorText(res: { status?: number; detail?: string }): string {
  if (res.status === 401 || res.status === 403) return "登录已过期，请重新登录后重试";
  const head = res.status ? `读取失败 ${res.status}` : "读取失败";
  const d = String(res.detail || "").trim();
  return (d ? `${head}：${d}` : head).slice(0, 140);
}

// iframe 的 csp 属性现代浏览器不执行；把 CSP 以 meta 注入到预览文档头部，保证脚本与外部资源被拦
// 用 DOMParser 解析而不是正则查找 <head>：注释里的 <head>、畸形属性都不会让 meta 插错位置
function previewDoc(html: string): string {
  const raw = String(html || "");
  const cspContent = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:";
  // 去掉注释后再判断是否已有文档骨架；片段或解析异常先包成完整文档
  const bare = raw.replace(/<!--[\s\S]*?-->/g, "");
  const hasShell = /<\s*(?:!doctype\b|html\b|head\b|body\b)/i.test(bare);
  const src = hasShell ? raw : `<!DOCTYPE html><html><head></head><body>${raw}</body></html>`;
  let doc: Document | null = null;
  try {
    if (typeof DOMParser !== "undefined") {
      const parsed = new DOMParser().parseFromString(src, "text/html");
      if (parsed && parsed.documentElement) doc = parsed;
    }
  } catch {
    doc = null;
  }
  if (!doc) {
    // 极端降级：没有 DOMParser 时把内容当纯文本，CSP meta 仍放在 head 首位
    const escaped = raw.replace(/[&<>]/g, (c) => (c === "&" ? "&amp;" : c === "<" ? "&lt;" : "&gt;"));
    return `<!DOCTYPE html><html><head><meta http-equiv="Content-Security-Policy" content="${cspContent}"></head><body><pre>${escaped}</pre></body></html>`;
  }
  let head = doc.head || doc.getElementsByTagName("head")[0] || null;
  if (!head) {
    head = doc.createElement("head");
    doc.documentElement.insertBefore(head, doc.documentElement.firstChild);
  }
  const meta = doc.createElement("meta");
  meta.setAttribute("http-equiv", "Content-Security-Policy");
  meta.setAttribute("content", cspContent);
  head.insertBefore(meta, head.firstChild);
  return `<!DOCTYPE html>${doc.documentElement.outerHTML}`;
}

type View = {
  name: string;
  path: string;
  kind: "text" | "image" | "html";
  size?: number;
  busy: boolean;
  err?: string;
  text?: string;
  dataUrl?: string;
  htmlPreview?: boolean;
  seq?: number;
  chunked?: boolean;
  loaded?: number;
  nextOffset?: number;
  totalSize?: number;
  eof?: boolean;
  loadingMore?: boolean;
  moreErr?: string;
  capped?: boolean;
};

export default function FilesScreen() {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId) || servers[0];

  const [path, setPath] = useState("");
  const [homePath, setHomePath] = useState("");
  const [data, setData] = useState<any>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");
  const [view, setView] = useState<View | null>(null);
  const [jumpOpen, setJumpOpen] = useState(false);
  const [jumpText, setJumpText] = useState("");
  const srvUrl = srv?.url || "";
  const srvUrlRef = useRef(srvUrl);
  srvUrlRef.current = srvUrl;
  const loadSeq = useRef(0);
  const viewSeq = useRef(0);
  const chunkCtlRef = useRef<AbortController | null>(null);
  const chunkDecRef = useRef<{ seq: number; dec: TextDecoder } | null>(null);

  const abortChunk = () => {
    const ctl = chunkCtlRef.current;
    chunkCtlRef.current = null;
    if (ctl) {
      try {
        ctl.abort();
      } catch {}
    }
  };

  const closeView = () => {
    viewSeq.current++;
    abortChunk();
    chunkDecRef.current = null;
    setView(null);
  };

  const load = async (p: string) => {
    if (!srv) return;
    const base = srv.url;
    const seq = ++loadSeq.current;
    setBusy(true);
    setErr("");
    try {
      const qs = p ? `?path=${encodeURIComponent(p)}` : "";
      const r = await apiFetch(base, `/api/files${qs}`);
      if (seq !== loadSeq.current || base !== srvUrlRef.current) return;
      if (!r.ok) {
        let d = "";
        try {
          const j = await r.json();
          d = typeof j?.detail === "string" ? j.detail : "";
        } catch {}
        if (seq !== loadSeq.current || base !== srvUrlRef.current) return;
        setErr(`读取失败 ${r.status} ${d}`.trim().slice(0, 140));
        return;
      }
      const j = await r.json();
      if (seq !== loadSeq.current || base !== srvUrlRef.current) return;
      const got = String(j.path || p || "");
      setData(j);
      setPath(got);
      if (!p && got) setHomePath(got);
      if (p && !homePath && got) setHomePath(got);
    } catch {
      if (seq === loadSeq.current && base === srvUrlRef.current) setErr("读取失败：连不上电脑");
    } finally {
      if (seq === loadSeq.current) setBusy(false);
    }
  };

  useEffect(() => {
    setData(null);
    setHomePath("");
    setView(null);
    setErr("");
    viewSeq.current++;
    abortChunk();
    chunkDecRef.current = null;
    if (!srv) {
      loadSeq.current++;
      setBusy(false);
      return;
    }
    // 切换服务器：新 load 分配新 seq，旧请求回来时因 seq/url 不匹配被丢弃
    void load("");
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [srv?.url]);

  useEffect(() => {
    return () => {
      loadSeq.current++;
      viewSeq.current++;
      abortChunk();
      chunkDecRef.current = null;
    };
  }, []);

  const entries = useMemo(() => {
    const list = Array.isArray(data?.entries) ? [...data.entries] : [];
    return list.sort(
      (a: any, b: any) =>
        Number(!!b.is_directory) - Number(!!a.is_directory) ||
        String(a.name || "").localeCompare(String(b.name || ""))
    );
  }, [data]);

  // 用同一个流式 TextDecoder 逐块解码，避免 UTF-8 多字节字符被 128KB 边界截断
  const decodeChunkText = (seq: number, bytes: Uint8Array, eof: boolean): string => {
    let cur = chunkDecRef.current;
    if (!cur || cur.seq !== seq) {
      cur = { seq, dec: new TextDecoder("utf-8", { fatal: false }) };
      chunkDecRef.current = cur;
    }
    return cur.dec.decode(bytes, { stream: !eof });
  };

  // 小文件 / 图片 / HTML 以及旧 Hub 回退：沿用整文件 /api/files/read
  const readLegacy = async (base: string, seq: number, p: string, kind: View["kind"]) => {
    try {
      const r = await apiFetch(base, `/api/files/read?path=${encodeURIComponent(p)}`);
      if (seq !== viewSeq.current || base !== srvUrlRef.current) return;
      if (!r.ok) {
        setView((v) => (v ? { ...v, busy: false, err: `读取失败 ${r.status}` } : v));
        return;
      }
      const j = await r.json();
      if (seq !== viewSeq.current || base !== srvUrlRef.current) return;
      const du = String(j.data_url || "");
      if (kind === "image") {
        setView((v) => (v ? { ...v, busy: false, dataUrl: du } : v));
      } else {
        const text = decodeDataUrl(du);
        setView((v) => (v ? { ...v, busy: false, text, htmlPreview: false } : v));
      }
    } catch {
      if (seq === viewSeq.current && base === srvUrlRef.current) {
        setView((v) => (v ? { ...v, busy: false, err: "读取失败：连不上电脑" } : v));
      }
    }
  };

  const startChunkPreview = async (
    seq: number,
    base: string,
    prof: string,
    filePath: string,
    size: number
  ) => {
    const ctl = new AbortController();
    chunkCtlRef.current = ctl;
    chunkDecRef.current = { seq, dec: new TextDecoder("utf-8", { fatal: false }) };
    setView((cur) =>
      cur && cur.seq === seq
        ? {
            ...cur,
            busy: true,
            chunked: true,
            loaded: 0,
            nextOffset: 0,
            eof: false,
            capped: false,
            loadingMore: false,
            moreErr: undefined,
          }
        : cur
    );
    const res = await fetchReadChunk(base, prof, filePath, 0, CHUNK_SIZE, ctl.signal);
    if (seq !== viewSeq.current || base !== srvUrlRef.current || chunkCtlRef.current !== ctl) return;

    if (res.kind === "unsupported") {
      chunkDecRef.current = null;
      if (size > 0 && size <= LEGACY_FALLBACK_MAX) {
        // 旧 Hub：回退原整文件读取逻辑
        setView((cur) => (cur && cur.seq === seq ? { ...cur, chunked: false } : cur));
        await readLegacy(base, seq, filePath, "text");
      } else {
        setView((cur) =>
          cur && cur.seq === seq
            ? {
                ...cur,
                busy: false,
                chunked: false,
                err: "当前电脑版本不支持大文件分块预览；文件超过 500KB，暂不在手机上预览",
              }
            : cur
        );
      }
      return;
    }
    if (res.kind === "error") {
      if (ctl.signal.aborted) return;
      setView((cur) =>
        cur && cur.seq === seq ? { ...cur, busy: false, err: chunkErrorText(res) } : cur
      );
      return;
    }
    if (!res.eof && res.nextOffset <= res.offset) {
      setView((cur) =>
        cur && cur.seq === seq ? { ...cur, busy: false, err: "分块读取没有返回新内容" } : cur
      );
      return;
    }
    const eof = res.eof;
    const text = decodeChunkText(seq, res.bytes, eof);
    const nextOffset = res.nextOffset;
    const totalSize = res.totalSize ?? (size > 0 ? size : undefined);
    setView((cur) =>
      cur && cur.seq === seq
        ? {
            ...cur,
            busy: false,
            text,
            chunked: true,
            loaded: nextOffset,
            nextOffset,
            totalSize,
            eof,
            capped: !eof && nextOffset >= CHUNK_MAX,
            loadingMore: false,
            moreErr: undefined,
          }
        : cur
    );
  };

  const loadMore = async () => {
    const v = view;
    if (!srv || !v || v.kind !== "text" || !v.chunked || v.busy || v.loadingMore || v.eof) return;
    const seq = v.seq ?? viewSeq.current;
    if (seq !== viewSeq.current) return;
    const base = srv.url;
    const prof = String(srv.profile || "default").trim() || "default";
    const off = Math.max(0, Number(v.nextOffset ?? v.loaded ?? 0));
    if (v.capped || off >= CHUNK_MAX) {
      setView((cur) => (cur && cur.seq === seq ? { ...cur, capped: true, moreErr: undefined } : cur));
      return;
    }
    const limit = Math.max(1, Math.min(CHUNK_SIZE, CHUNK_MAX - off));
    abortChunk();
    const ctl = new AbortController();
    chunkCtlRef.current = ctl;
    setView((cur) => (cur && cur.seq === seq ? { ...cur, loadingMore: true, moreErr: undefined } : cur));
    const res = await fetchReadChunk(base, prof, v.path, off, limit, ctl.signal);
    if (seq !== viewSeq.current || base !== srvUrlRef.current || chunkCtlRef.current !== ctl) return;
    if (res.kind !== "ok") {
      if (res.kind === "unsupported") {
        setView((cur) =>
          cur && cur.seq === seq
            ? {
                ...cur,
                loadingMore: false,
                eof: true,
                moreErr: "这台电脑不支持继续分块读取，已显示预览到的内容",
              }
            : cur
        );
      } else if (!ctl.signal.aborted) {
        setView((cur) =>
          cur && cur.seq === seq ? { ...cur, loadingMore: false, moreErr: chunkErrorText(res) } : cur
        );
      }
      return;
    }
    if (!res.eof && res.nextOffset <= res.offset) {
      setView((cur) =>
        cur && cur.seq === seq
          ? { ...cur, loadingMore: false, moreErr: "分块读取没有返回新内容" }
          : cur
      );
      return;
    }
    const eof = res.eof;
    const decoded = decodeChunkText(seq, res.bytes, eof);
    const nextOffset = res.nextOffset;
    setView((cur) => {
      if (!cur || cur.seq !== seq) return cur;
      return {
        ...cur,
        text: (cur.text || "") + decoded,
        loadingMore: false,
        loaded: nextOffset,
        nextOffset,
        totalSize: res.totalSize ?? cur.totalSize ?? cur.size,
        eof,
        capped: !eof && nextOffset >= CHUNK_MAX,
        moreErr: undefined,
      };
    });
  };

  const retryView = async () => {
    const v = view;
    if (!srv || !v) return;
    const base = srv.url;
    const prof = String(srv.profile || "default").trim() || "default";
    const seq = ++viewSeq.current;
    abortChunk();
    chunkDecRef.current = null;
    const size = Number(v.size || 0);
    const useChunk = v.kind === "text" && size > TEXT_PREVIEW_LIMIT;
    setView({ name: v.name, path: v.path, kind: v.kind, size: v.size, busy: true, seq, chunked: useChunk });
    if (useChunk) {
      await startChunkPreview(seq, base, prof, v.path, size);
      return;
    }
    await readLegacy(base, seq, v.path, v.kind);
  };

  const openEntry = async (ent: any) => {
    if (!srv) return;
    if (ent.is_directory) {
      void load(String(ent.path || ""));
      return;
    }
    const name = String(ent.name || "");
    const mime = String(ent.mime_type || "");
    const ext = (name.toLowerCase().split(".").pop() || "").toLowerCase();
    const isImg = /^(png|jpg|jpeg|gif|webp|bmp|svg)$/.test(ext) || mime.startsWith("image/");
    const isHtml = ext === "html" || ext === "htm" || mime === "text/html";
    const isText = mime.startsWith("text/") || mime === "application/json" || TEXT_EXT.test(name);
    if (!isText && !isImg && !isHtml) {
      toastMsg("不是文本/图片文件，暂只显示名称和大小");
      return;
    }
    const size = Number(ent.size || 0);
    if (isImg && size > 6 * 1024 * 1024) {
      toastMsg("图片超过 6MB，暂不在手机上预览");
      return;
    }
    if (isHtml && size > 1.5 * 1024 * 1024) {
      toastMsg("网页文件超过 1.5MB，暂不在手机上预览");
      return;
    }
    // 文本超过 500KB 不再直接拒绝：走 /hub/files/read-chunk 分块预览
    const kind: View["kind"] = isImg ? "image" : isHtml ? "html" : "text";
    const base = srv.url;
    const prof = String(srv.profile || "default").trim() || "default";
    const p = String(ent.path || "");
    const seq = ++viewSeq.current;
    abortChunk();
    chunkDecRef.current = null;
    const useChunk = kind === "text" && size > TEXT_PREVIEW_LIMIT;
    setView({ name, path: p, kind, size, busy: true, seq, chunked: useChunk });
    if (useChunk) {
      await startChunkPreview(seq, base, prof, p, size);
      return;
    }
    await readLegacy(base, seq, p, kind);
  };

  const jump = () => {
    setJumpText(path);
    setJumpOpen(true);
  };

  const doJump = () => {
    const t = jumpText.trim();
    if (!t) return;
    setJumpOpen(false);
    void load(t);
  };

  // 常用目录只信任服务端返回的字段，不在前端硬编码宿主路径
  const quickDirs = useMemo(() => {
    const raw =
      data?.quick_paths ||
      data?.common_paths ||
      data?.common_dirs ||
      data?.shortcuts ||
      data?.places ||
      [];
    if (!Array.isArray(raw)) return [] as { path: string; name: string }[];
    const out: { path: string; name: string }[] = [];
    const seen = new Set<string>([homePath]);
    for (const it of raw) {
      const p = typeof it === "string" ? it : String(it?.path || it?.dir || "");
      if (!p || seen.has(p)) continue;
      seen.add(p);
      const n = typeof it === "string" ? "" : String(it?.name || it?.label || "");
      out.push({ path: p, name: n || p.split(/[\\/]/).filter(Boolean).slice(-1)[0] || p });
    }
    return out.slice(0, 6);
  }, [data, homePath]);

  return (
    <SubPage
      title="文件"
      sub="只读浏览电脑上的文件"
      action={<IconButton icon="refresh" label="刷新" onClick={() => void load(path)} disabled={busy} />}
    >
      <div className="n-chips n-quick-chips">
        <button
          type="button"
          className={"n-chip" + (homePath && path === homePath ? " on" : "")}
          onClick={() => homePath && void load(homePath)}
          disabled={!homePath}
        >
          主页
        </button>
        {quickDirs.map((d) => (
          <button
            type="button"
            key={d.path}
            className={"n-chip" + (path === d.path ? " on" : "")}
            onClick={() => void load(d.path)}
            title={d.path}
          >
            {d.name}
          </button>
        ))}
        <button type="button" className="n-chip" onClick={jump}>
          跳转…
        </button>
      </div>

      <div className="n-pathbar">
        {data?.parent ? (
          <button type="button" className="n-mini" onClick={() => void load(String(data.parent))}>
            上一级
          </button>
        ) : null}
        <span className="n-pathbar-text">{path || "正在读取…"}</span>
      </div>

      {busy && !data && (
        <div className="n-sk-list">
          {[0, 1, 2, 3].map((i) => (
            <div className="n-skel-row" key={i}>
              <div className="n-skel-line w90" />
              <div className="n-skel-line w60" />
            </div>
          ))}
        </div>
      )}
      {err && (
        <div className="n-empty">
          <span className="n-empty-ic"><Icon name="alert" size={28} /></span>
          <div className="n-empty-title">读不到这个目录</div>
          <div className="n-empty-text">{err}</div>
          <Btn variant="secondary" onClick={() => void load(path)}>重试</Btn>
        </div>
      )}
      {!err && data && entries.length === 0 && !busy && (
        <div className="n-empty">
          <span className="n-empty-ic"><Icon name="folder" size={30} /></span>
          <div className="n-empty-title">空目录</div>
          <div className="n-empty-text">这个文件夹里没有东西。</div>
        </div>
      )}
      {!err && entries.length > 0 && (
        <div className="n-card n-file-card">
          {entries.map((ent: any, i: number) => (
            <div key={String(ent.path || ent.name)}>
              {i > 0 && <div className="n-card-sep" />}
              <button type="button" className="n-wrow n-file-row" onClick={() => openEntry(ent)}>
                <span className="n-wrow-ic">
                  <Icon name={ent.is_directory ? "folder" : "file"} size={20} />
                </span>
                <span className="n-wrow-meta">
                  <span className="n-wrow-title n-file-name">{ent.name || "未命名"}</span>
                  <span className="n-wrow-desc">
                    {ent.is_directory ? "文件夹" : fmtSize(ent.size)}
                  </span>
                </span>
                {ent.is_directory ? <Icon name="right" size={17} /> : null}
              </button>
            </div>
          ))}
        </div>
      )}

      <div className="n-scope-note">
        <Icon name="info" size={15} />
        <span>只读浏览；文本/图片/网页支持在手机上直接预览。不在手机上修改或删除文件。</span>
      </div>

      <Sheet
        open={!!view}
        onClose={closeView}
        title={
          <div className="n-sheet-head2">
            <div className="n-sheet-sess-title n-break">{view?.name || ""}</div>
            <div className="n-sheet-sub n-break">{view?.path || ""}</div>
          </div>
        }
      >
        {view?.busy && (
          <div className="n-note">
            <Spinner size={14} /> {view.chunked ? "正在读取文件分块…" : "正在读取文件…"}
          </div>
        )}
        {view?.err && <div className="n-form-err">{view.err}</div>}
        {view && !view.busy && !view.err && view.kind === "image" && view.dataUrl && (
          <div className="n-file-imgwrap">
            <img className="n-file-img" src={view.dataUrl} alt={view.name} />
          </div>
        )}
        {view && !view.busy && !view.err && view.kind === "text" && (
          <>
            {view.chunked && !view.eof && (
              <div className="n-note n-note-tight n-file-chunkinfo">
                仅预览前 {fmtSize(view.loaded ?? view.nextOffset ?? 0)} / 共{" "}
                {fmtSize(view.totalSize ?? view.size ?? 0)}
                {view.capped ? "（已达 1MB 预览上限）" : ""}
              </div>
            )}
            <pre className="n-export-preview n-file-pre">{view.text || ""}</pre>
            {view.chunked && (!view.eof || view.moreErr) && (
              <div className="n-file-chunkbar">
                {!view.eof && !view.capped && (
                  <Btn
                    variant="secondary"
                    block
                    busy={!!view.loadingMore}
                    disabled={!!view.loadingMore}
                    onClick={() => void loadMore()}
                  >
                    {view.loadingMore ? "正在加载更多…" : view.moreErr ? "重试加载更多" : "加载更多"}
                  </Btn>
                )}
                {!view.eof && view.capped && (
                  <div className="n-note n-note-tight">
                    已到 1MB 预览上限，不再继续加载；完整文件请到电脑上查看。
                  </div>
                )}
                {view.moreErr && !view.loadingMore && (
                  <div className="n-form-err">{view.moreErr}</div>
                )}
              </div>
            )}
          </>
        )}
        {view && !view.busy && !view.err && view.kind === "html" && (
          <>
            <div className="n-seg n-file-seg">
              <button
                type="button"
                className={"n-seg-item" + (!view.htmlPreview ? " on" : "")}
                onClick={() => setView({ ...view, htmlPreview: false })}
              >
                看源码
              </button>
              <button
                type="button"
                className={"n-seg-item" + (view.htmlPreview ? " on" : "")}
                onClick={() => setView({ ...view, htmlPreview: true })}
              >
                安全预览
              </button>
            </div>
            {view.htmlPreview ? (
              <iframe
                className="n-file-frame"
                title={view.name}
                sandbox=""
                referrerPolicy="no-referrer"
                srcDoc={previewDoc(view.text || "")}
              />
            ) : (
              <pre className="n-export-preview n-file-pre">{view.text || ""}</pre>
            )}
            <div className="n-note">
              安全预览通过页面内 CSP 禁止脚本执行和外部资源加载（只允许内联样式与 data: 图片/字体），页面内跳转和表单也不会生效；样式可能与电脑上不同，需要看原样请到电脑上打开。
            </div>
          </>
        )}
        {view && !view.busy && !view.err && (
          <div className="n-form-actions">
            <Btn variant="secondary" block onClick={closeView}>关闭</Btn>
            {view.kind !== "image" && (
              <Btn
                variant="primary"
                block
                onClick={async () => {
                  const ok = await copyText(view.text || "");
                  toastMsg(ok ? "已复制文件内容" : "复制失败，请长按选择");
                }}
              >
                复制内容
              </Btn>
            )}
            {view.kind === "image" && (
              <Btn
                variant="primary"
                block
                onClick={async () => {
                  const ok = await copyText(view.path);
                  toastMsg(ok ? "已复制路径" : "复制失败");
                }}
              >
                复制路径
              </Btn>
            )}
          </div>
        )}
        {view && (view.busy || view.err) && (
          <div className="n-form-actions">
            <Btn variant="secondary" block onClick={closeView}>关闭</Btn>
            {view.err && !view.busy && (
              <Btn variant="primary" block onClick={() => void retryView()}>
                重试
              </Btn>
            )}
          </div>
        )}
      </Sheet>

      <Sheet
        open={jumpOpen}
        onClose={() => setJumpOpen(false)}
        title="跳到目录"
      >
        <div className="n-form">
          <label className="n-field">
            <span className="n-field-label">目录完整路径</span>
            <input
              className="n-input n-mono"
              value={jumpText}
              onChange={(e) => setJumpText(e.target.value)}
              onKeyDown={(e) => {
                if (e.nativeEvent.isComposing || e.keyCode === 229) return;
                if (e.key === "Enter") {
                  e.preventDefault();
                  doJump();
                }
              }}
              placeholder="电脑上的目录完整路径"
              autoCapitalize="none"
              autoCorrect="off"
              aria-label="目录完整路径"
            />
          </label>
          <div className="n-form-actions">
            <Btn variant="secondary" block onClick={() => setJumpOpen(false)}>
              取消
            </Btn>
            <Btn variant="primary" block disabled={!jumpText.trim()} onClick={doJump}>
              前往
            </Btn>
          </div>
        </div>
      </Sheet>
    </SubPage>
  );
}
