import { useEffect, useMemo, useState } from "react";
import { useStore } from "../store";
import { apiFetch } from "../lib/api";
import SubPage, { EmptyState, GroupTitle, InlineBanner, ScopeNote, SkelPanel } from "./SubPage";
import { Pressable, StaggerItem, StaggerList } from "./motion";
import { Btn, ConfirmSheet, Icon, IconButton, Sheet, Spinner, copyText } from "./ui";

const ST_LABEL: Record<string, string> = { M: "改", A: "增", D: "删", R: "改", "?": "新", U: "新" };

type GitTone = { bg: string; fg: string; bd: string };

function statusTone(s: string): GitTone {
  if (s === "D")
    return {
      bg: "var(--ah-cut)",
      fg: "var(--ah-danger)",
      bd: "color-mix(in srgb, var(--ah-danger) 28%, transparent)",
    };
  if (s === "A" || s === "?" || s === "U")
    return {
      bg: "var(--ah-tint)",
      fg: "var(--ah-signal)",
      bd: "color-mix(in srgb, var(--ah-signal) 28%, transparent)",
    };
  if (s === "R")
    return {
      bg: "var(--ah-warm)",
      fg: "var(--ah-warn)",
      bd: "color-mix(in srgb, var(--ah-warn) 28%, transparent)",
    };
  return { bg: "var(--ah-soft)", fg: "var(--ah-ink)", bd: "var(--ah-line)" };
}

function diffStats(text: string): { add: number; del: number } {
  let add = 0;
  let del = 0;
  const lines = String(text || "").split(/\r?\n/);
  for (const ln of lines) {
    if (ln.startsWith("+++") || ln.startsWith("---")) continue;
    if (ln.startsWith("+")) add++;
    else if (ln.startsWith("-")) del++;
  }
  return { add, del };
}

function DiffBody({ text }: { text: string }) {
  const all = String(text || "").split(/\r?\n/);
  const cut = all.length > 4000;
  const lines = cut ? all.slice(0, 4000) : all;
  const stats = diffStats(text);
  return (
    <>
      <div
        style={{
          display: "flex",
          alignItems: "center",
          justifyContent: "space-between",
          gap: 8,
          margin: "4px 0 6px",
          fontSize: 11.5,
          color: "var(--ah-muted)",
        }}
      >
        <span style={{ display: "inline-flex", alignItems: "center", gap: 4 }}>
          <Icon name="lock" size={12} />
          只读差异
        </span>
        <span style={{ display: "inline-flex", alignItems: "center", gap: 6, fontVariantNumeric: "tabular-nums" }}>
          <span
            style={{
              padding: "1px 6px",
              borderRadius: 6,
              background: "color-mix(in srgb, var(--ah-signal) 14%, transparent)",
              color: "var(--ah-signal)",
              fontWeight: 600,
            }}
          >
            +{stats.add}
          </span>
          <span
            style={{
              padding: "1px 6px",
              borderRadius: 6,
              background: "var(--ah-cut)",
              color: "var(--ah-danger)",
              fontWeight: 600,
            }}
          >
            -{stats.del}
          </span>
        </span>
      </div>
      <div
        className="n-diff-pre"
        role="region"
        aria-label="差异内容"
        style={{ background: "var(--ah-soft)", border: "1px solid var(--ah-line)", borderRadius: 14 }}
      >
        {lines.map((ln, i) => {
          let cls = "";
          if (ln.startsWith("+++") || ln.startsWith("---") || ln.startsWith("diff ") || ln.startsWith("index ")) cls = "meta";
          else if (ln.startsWith("@@")) cls = "hunk";
          else if (ln.startsWith("+")) cls = "add";
          else if (ln.startsWith("-")) cls = "del";
          return (
            <div className={"n-diff-line" + (cls ? " " + cls : "")} key={i}>
              {ln || " "}
            </div>
          );
        })}
      </div>
      {cut && <div className="n-note">差异较长，只显示前 4000 行；完整内容请复制或在电脑上查看。</div>}
    </>
  );
}

export default function GitScreen() {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const sessionId = useStore((s) => s.sessionId);
  const sessions = useStore((s) => s.sessions);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId) || servers[0];

  const meta = sessions.find((x: any) => x.id === sessionId);
  const [path, setPath] = useState(String(meta?.cwd || ""));
  const [files, setFiles] = useState<any[]>([]);
  const [base, setBase] = useState("");
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState("");
  const [loaded, setLoaded] = useState(false);
  // loadedPath = 最近一次「查看」成功加载的仓库；path 输入框只是草稿
  const [loadedPath, setLoadedPath] = useState("");
  const [tryPath, setTryPath] = useState("");
  const [diff, setDiff] = useState<{ path: string; text: string; busy: boolean; err?: string } | null>(null);
  // 暂存试点：只做单文件 stage/unstage（不改文件内容、不提交）
  const [stageAsk, setStageAsk] = useState<{ file: any; action: "stage" | "unstage" } | null>(null);
  const [stageBusy, setStageBusy] = useState(false);
  const [stageErr, setStageErr] = useState("");
  // 提交 / 推送：提交说明 + 是否同时 push；提交前用 ConfirmSheet 再确认
  const [commitMsg, setCommitMsg] = useState("");
  const [commitPush, setCommitPush] = useState(false);
  const [commitAsk, setCommitAsk] = useState<"commit" | "push" | null>(null);
  const [commitBusy, setCommitBusy] = useState(false);
  const [commitErr, setCommitErr] = useState("");

  const cwdChips = useMemo(() => {
    const seen = new Set<string>();
    const out: string[] = [];
    for (const s of sessions || []) {
      const c = String(s?.cwd || "").trim();
      if (c && !seen.has(c)) {
        seen.add(c);
        out.push(c);
      }
      if (out.length >= 4) break;
    }
    return out;
  }, [sessions]);

  const load = async (p?: string) => {
    if (!srv) return;
    const target = String(p ?? path).trim();
    setLoaded(true);
    setTryPath(target);
    setStageErr("");
    setStageAsk(null);
    setCommitErr("");
    if (!target) {
      setErr("当前会话没有工作目录，请选择或填入仓库路径");
      setFiles([]);
      setBase("");
      setLoadedPath("");
      return;
    }
    setBusy(true);
    setErr("");
    try {
      const r = await apiFetch(srv.url, `/api/git/review/list?path=${encodeURIComponent(target)}`);
      if (!r.ok) {
        let d = "";
        try {
          const j = await r.json();
          d = typeof j?.detail === "string" ? j.detail : "";
        } catch {}
        setErr(`读取失败 ${r.status} ${d}`.trim().slice(0, 140));
        setFiles([]);
        setBase("");
        setLoadedPath("");
        return;
      }
      const j = await r.json();
      setFiles(Array.isArray(j.files) ? j.files : []);
      setBase(String(j.base || ""));
      setLoadedPath(target);
    } catch {
      setErr("读取失败：连不上电脑");
      setFiles([]);
      setBase("");
      setLoadedPath("");
    } finally {
      setBusy(false);
    }
  };

  useEffect(() => {
    const cwd = String(meta?.cwd || "");
    setPath(cwd);
    setDiff(null);
    setFiles([]);
    setBase("");
    setLoaded(false);
    setErr("");
    setLoadedPath("");
    setTryPath("");
    setStageErr("");
    setStageAsk(null);
    setCommitErr("");
    setCommitAsk(null);
    setCommitMsg("");
    setCommitPush(false);
    void load(cwd);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [srv?.url, sessionId, meta?.cwd]);

  const openDiff = async (f: any) => {
    if (!srv) return;
    const target = String(loadedPath).trim();
    if (!target) return;
    setDiff({ path: f.path, text: "", busy: true });
    try {
      const r = await apiFetch(
        srv.url,
        `/api/git/review/diff?path=${encodeURIComponent(target)}&file=${encodeURIComponent(String(f.path))}&scope=uncommitted${f.staged ? "&staged=1" : ""}`
      );
      if (!r.ok) {
        setDiff({ path: f.path, text: "", busy: false, err: `读取失败 ${r.status}` });
        return;
      }
      const j = await r.json();
      setDiff({ path: f.path, text: String(j.diff || ""), busy: false });
    } catch {
      setDiff({ path: f.path, text: "", busy: false, err: "读取失败：连不上电脑" });
    }
  };

  const askStage = (f: any) => {
    if (busy || stageBusy) return;
    if (!String(loadedPath).trim()) return;
    setStageErr("");
    setStageAsk({ file: f, action: f?.staged ? "unstage" : "stage" });
  };

  const doStage = async () => {
    if (!stageAsk || stageBusy || !srv) return;
    const target = String(loadedPath).trim();
    if (!target) return;
    const { file, action } = stageAsk;
    const fp = String(file?.path || "");
    const verb = action === "stage" ? "暂存" : "取消暂存";
    setStageBusy(true);
    setStageErr("");
    try {
      // 后端 GitFileBody: {path, file}；成功返回 {"ok": true}
      const r = await apiFetch(srv.url, `/api/git/review/${action}`, {
        method: "POST",
        body: JSON.stringify({ path: target, file: fp }),
      });
      let j: any = null;
      try {
        j = await r.json();
      } catch {}
      if (!r.ok || j?.ok !== true) {
        let d = "";
        if (typeof j?.detail === "string") d = j.detail;
        else if (j?.detail && typeof j.detail === "object") d = String(j.detail.message || "");
        else if (typeof j?.error === "string") d = j.error;
        const why = r.ok ? "后端未返回 ok" : `${r.status}${d ? " " + d : ""}`;
        setStageErr(`${verb}「${fp}」失败：${why}`.trim().slice(0, 220));
        return;
      }
      toastMsg(action === "stage" ? `已暂存：${fp.split(/[\\/]/).pop() || fp}` : `已取消暂存：${fp.split(/[\\/]/).pop() || fp}`);
      await load(target);
    } catch {
      setStageErr(`${verb}「${fp}」失败：连不上电脑`);
    } finally {
      setStageAsk(null);
      setStageBusy(false);
    }
  };

  const totalAdd = files.reduce((n, f) => n + (Number(f.added) || 0), 0);
  const totalDel = files.reduce((n, f) => n + (Number(f.removed) || 0), 0);
  const stagedCount = files.filter((f: any) => !!f.staged).length;

  const askCommit = (kind: "commit" | "push") => {
    if (busy || stageBusy || commitBusy || !String(loadedPath).trim()) return;
    if (kind === "commit") {
      if (!commitMsg.trim()) {
        setCommitErr("请先填写提交说明");
        return;
      }
      if (files.length === 0) {
        setCommitErr("没有可提交的改动");
        return;
      }
    }
    setCommitErr("");
    setCommitAsk(kind);
  };

  const doCommit = async () => {
    if (!commitAsk || commitBusy || !srv) return;
    const target = String(loadedPath).trim();
    if (!target) return;
    const kind = commitAsk;
    const msg = commitMsg.trim();
    setCommitBusy(true);
    setCommitErr("");
    try {
      // 后端 GitCommitBody: {path, message, push}；GitPathBody: {path}
      const body = kind === "commit" ? { path: target, message: msg, push: commitPush } : { path: target };
      const r = await apiFetch(srv.url, `/api/git/review/${kind === "commit" ? "commit" : "push"}`, {
        method: "POST",
        body: JSON.stringify(body),
      });
      let j: any = null;
      try { j = await r.json(); } catch {}
      if (!r.ok || j?.ok !== true) {
        let d = "";
        if (typeof j?.detail === "string") d = j.detail;
        else if (j?.detail && typeof j.detail === "object") d = String(j.detail.message || JSON.stringify(j.detail));
        else if (typeof j?.error === "string") d = j.error;
        const why = r.ok ? "后端未返回 ok" : `${r.status}${d ? " " + d : ""}`;
        setCommitErr(`${kind === "commit" ? "提交" : "推送"}失败：${why}`.trim().slice(0, 260));
        return;
      }
      toastMsg(kind === "commit" ? (commitPush ? "已提交并推送" : "已提交") : "已推送当前分支");
      if (kind === "commit") setCommitMsg("");
      await load(target);
    } catch {
      setCommitErr(`${kind === "commit" ? "提交" : "推送"}失败：连不上电脑`);
    } finally {
      setCommitAsk(null);
      setCommitBusy(false);
    }
  };

  return (
    <SubPage
      title="Git 改动"
      sub={srv ? `${srv.name || srv.url} · 核对、暂存与提交` : "未连接"}
      action={<IconButton icon="refresh" label="刷新" onClick={() => loadedPath && void load(loadedPath)} disabled={busy || !loadedPath} />}
    >
      <div className="n-pathform">
        <input
          className="n-input n-mono"
          placeholder="仓库工作目录路径"
          value={path}
          onChange={(e) => setPath(e.target.value)}
          onKeyDown={(e) => {
            if (e.nativeEvent.isComposing || e.keyCode === 229) return;
            if (e.key === "Enter") {
              e.preventDefault();
              void load(path);
            }
          }}
          autoCapitalize="none"
          autoCorrect="off"
          aria-label="仓库工作目录路径"
        />
        <Btn variant="primary" onClick={() => void load(path)} disabled={busy || !path.trim()}>
          查看
        </Btn>
      </div>
      {loadedPath && path.trim() !== loadedPath && (
        <div className="n-note n-pad-x">
          正在显示「{loadedPath}」的改动；输入框里的路径点「查看」后才会生效。
        </div>
      )}

      {cwdChips.length > 0 && (
        <div className="n-chips n-quick-chips">
          {cwdChips.map((c) => (
            <button
              type="button"
              key={c}
              className={"n-chip" + (c === loadedPath ? " on" : "")}
              onClick={() => {
                setPath(c);
                void load(c);
              }}
              title={c}
            >
              {c.split(/[\\/]/).filter(Boolean).slice(-1)[0] || c}
            </button>
          ))}
        </div>
      )}

      {err && (
        <EmptyState
          icon="git"
          tone="danger"
          role="alert"
          title={tryPath ? "读不到改动" : "需要一个仓库目录"}
          text={err}
          action={
            tryPath ? (
              <Btn variant="secondary" onClick={() => void load(tryPath)}>
                重试
              </Btn>
            ) : null
          }
        />
      )}
      {stageErr && (
        <InlineBanner tone="danger" icon="alert" role="alert">
          {stageErr}
        </InlineBanner>
      )}
      {!err && busy && files.length === 0 && <SkelPanel rows={3} />}
      {!err && !busy && loaded && files.length === 0 && (
        <EmptyState icon="check" title="没有未提交的改动" text="这个仓库里没有未提交的改动，或者它不是 Git 仓库。" />
      )}
      {!err && files.length > 0 && (
        <>
          <GroupTitle
            title="未提交改动"
            extra={
              <span
                style={{
                  display: "inline-flex",
                  alignItems: "center",
                  gap: 6,
                  fontVariantNumeric: "tabular-nums",
                }}
              >
                <span>{files.length} 个文件</span>
                <span
                  style={{
                    padding: "1px 6px",
                    borderRadius: 6,
                    background: "color-mix(in srgb, var(--ah-signal) 14%, transparent)",
                    color: "var(--ah-signal)",
                    fontWeight: 650,
                  }}
                >
                  +{totalAdd}
                </span>
                <span
                  style={{
                    padding: "1px 6px",
                    borderRadius: 6,
                    background: "var(--ah-cut)",
                    color: "var(--ah-danger)",
                    fontWeight: 650,
                  }}
                >
                  -{totalDel}
                </span>
              </span>
            }
          />
          <StaggerList enabled className="n-card n-git-card">
            {files.map((f: any, i: number) => {
              const st = String(f.status || "");
              const tone = statusTone(st);
              const full = String(f.path || "");
              const name = full.split(/[\\/]/).pop() || full;
              return (
                <StaggerItem key={full + i} index={i}>
                  <div>
                    {i > 0 && <div className="n-card-sep" />}
                    <div
                      className="n-git-row"
                      style={{
                        gap: 8,
                        paddingRight: 10,
                        background: f.staged
                          ? "color-mix(in srgb, var(--ah-tint) 24%, transparent)"
                          : undefined,
                      }}
                    >
                      <button
                        type="button"
                        className="n-wrow n-git-open"
                        onClick={() => openDiff(f)}
                        aria-label={`查看 ${full} 的差异`}
                        style={{ gap: 10 }}
                      >
                        <span
                          className="n-tag n-git-st"
                          style={{
                            display: "inline-flex",
                            alignItems: "center",
                            justifyContent: "center",
                            minWidth: 30,
                            height: 26,
                            padding: "0 6px",
                            borderRadius: 8,
                            background: tone.bg,
                            color: tone.fg,
                            border: `1px solid ${tone.bd}`,
                            fontSize: 12,
                            fontWeight: 650,
                            flex: "0 0 auto",
                          }}
                        >
                          {ST_LABEL[st] || st || "改"}
                        </span>
                        <span className="n-wrow-meta" style={{ gap: 4, minWidth: 0 }}>
                          <span style={{ display: "flex", alignItems: "center", gap: 6, minWidth: 0 }}>
                            <span
                              className="n-wrow-title n-file-name"
                              title={name}
                              style={{
                                flex: "0 1 auto",
                                minWidth: 0,
                                fontSize: 14.5,
                                overflow: "hidden",
                                textOverflow: "ellipsis",
                                whiteSpace: "nowrap",
                              }}
                            >
                              {name}
                            </span>
                            {f.staged && (
                              <span
                                style={{
                                  flex: "0 0 auto",
                                  display: "inline-flex",
                                  alignItems: "center",
                                  height: 18,
                                  padding: "0 6px",
                                  borderRadius: 999,
                                  background: "var(--ah-tint)",
                                  color: "var(--ah-signal)",
                                  border: "1px solid color-mix(in srgb, var(--ah-signal) 26%, transparent)",
                                  fontSize: 10,
                                  fontWeight: 650,
                                  lineHeight: 1,
                                }}
                              >
                                已暂存
                              </span>
                            )}
                          </span>
                          <span style={{ display: "flex", alignItems: "center", gap: 6, minWidth: 0 }}>
                            <span
                              className="n-wrow-desc"
                              title={full}
                              style={{
                                flex: "1 1 auto",
                                minWidth: 0,
                                fontFamily: "var(--ah-font-mono)",
                                fontSize: 11.5,
                                color: "var(--ah-muted)",
                                overflow: "hidden",
                                textOverflow: "ellipsis",
                                whiteSpace: "nowrap",
                              }}
                            >
                              {full}
                            </span>
                            <span
                              className="n-git-stat"
                              style={{
                                flex: "0 0 auto",
                                display: "inline-flex",
                                alignItems: "center",
                                gap: 4,
                                fontFamily: "var(--ah-font-mono)",
                                fontSize: 11.5,
                              }}
                            >
                              {(Number(f.added) || 0) > 0 && (
                                <span
                                  style={{
                                    padding: "1px 5px",
                                    borderRadius: 6,
                                    background: "color-mix(in srgb, var(--ah-signal) 13%, transparent)",
                                    color: "var(--ah-signal)",
                                    fontWeight: 600,
                                  }}
                                >
                                  +{f.added}
                                </span>
                              )}
                              {(Number(f.removed) || 0) > 0 && (
                                <span
                                  style={{
                                    padding: "1px 5px",
                                    borderRadius: 6,
                                    background: "var(--ah-cut)",
                                    color: "var(--ah-danger)",
                                    fontWeight: 600,
                                  }}
                                >
                                  -{f.removed}
                                </span>
                              )}
                            </span>
                          </span>
                        </span>
                      </button>
                      <Pressable
                        type="button"
                        className="n-git-act"
                        aria-label={`${f.staged ? "取消暂存" : "暂存"} ${full}`}
                        disabled={busy || stageBusy}
                        onClick={() => askStage(f)}
                        style={{
                          flex: "0 0 auto",
                          height: 44,
                          minHeight: 44,
                          padding: "0 12px",
                          borderRadius: 12,
                          border: `1px solid ${
                            f.staged ? "var(--ah-line)" : "color-mix(in srgb, var(--ah-signal) 30%, transparent)"
                          }`,
                          background: f.staged
                            ? "var(--ah-soft)"
                            : "color-mix(in srgb, var(--ah-tint) 60%, var(--ah-paper))",
                          color: f.staged ? "var(--ah-ink)" : "var(--ah-signal)",
                          fontSize: 12.5,
                          fontWeight: 600,
                          whiteSpace: "nowrap",
                          opacity: busy || stageBusy ? 0.5 : 1,
                        }}
                      >
                        {f.staged ? "取消暂存" : "暂存"}
                      </Pressable>
                    </div>
                  </div>
                </StaggerItem>
              );
            })}
          </StaggerList>
        </>
      )}

      <ScopeNote icon="lock" tone="readonly">
        <b style={{ color: "var(--ah-ink)", fontWeight: 600 }}>手机开放范围：</b>
        单个文件的「暂存 / 取消暂存」、提交（可同时推送）与推送当前分支；回退、建 PR、worktree 等其它写入操作仍不在手机上开放。{base ? ` 基准：${base}` : ""}
      </ScopeNote>

      {!err && loaded && loadedPath && (files.length > 0 || !busy) && (
        <>
          <GroupTitle
            title="提交与推送"
            extra={
              <span
                style={{
                  display: "inline-flex",
                  alignItems: "center",
                  gap: 5,
                  padding: "2px 8px",
                  borderRadius: 999,
                  background: stagedCount > 0 ? "var(--ah-tint)" : "var(--ah-soft)",
                  color: stagedCount > 0 ? "var(--ah-signal)" : "var(--ah-muted)",
                  border: `1px solid ${
                    stagedCount > 0
                      ? "color-mix(in srgb, var(--ah-signal) 24%, transparent)"
                      : "var(--ah-line)"
                  }`,
                  fontSize: 11.5,
                  fontWeight: 600,
                }}
              >
                <span
                  aria-hidden="true"
                  style={{
                    width: 6,
                    height: 6,
                    borderRadius: 999,
                    background: stagedCount > 0 ? "var(--ah-signal)" : "var(--ah-muted)",
                  }}
                />
                {stagedCount > 0 ? `已暂存 ${stagedCount} 个文件` : "还没有暂存文件"}
              </span>
            }
          />
          <div
            className="n-card n-git-commit"
            style={{
              padding: "14px 16px 16px",
              borderRadius: 16,
              border: "1px solid var(--ah-line)",
              background: "var(--ah-paper)",
            }}
          >
            <label
              htmlFor="git-commit-msg"
              style={{
                display: "block",
                marginBottom: -4,
                fontSize: 11.5,
                fontWeight: 600,
                letterSpacing: "0.02em",
                color: "var(--ah-muted)",
              }}
            >
              提交说明（必填）
            </label>
            <textarea
              id="git-commit-msg"
              className="n-textarea n-git-commit-msg"
              placeholder="说明这次改动做了什么"
              value={commitMsg}
              onChange={(e) => {
                setCommitMsg(e.target.value);
                if (commitErr) setCommitErr("");
              }}
              rows={2}
              aria-label="提交说明"
              style={{ fontFamily: "inherit", fontSize: "0.92rem", lineHeight: 1.5, minHeight: 78, borderRadius: 12 }}
            />
            <div className="n-git-commit-row" style={{ padding: "2px 0" }}>
              <button
                type="button"
                role="switch"
                aria-checked={commitPush}
                aria-label="提交后推送到远端"
                className={"n-switch" + (commitPush ? " on" : "")}
                onClick={() => setCommitPush((v) => !v)}
              >
                <span />
              </button>
              <span className="n-wrow-desc" style={{ fontSize: "0.82rem", color: "var(--ah-ink)", fontWeight: 550 }}>
                提交后推送到远端
              </span>
              <span
                style={{
                  marginLeft: "auto",
                  fontSize: 11.5,
                  fontWeight: 600,
                  color: commitPush ? "var(--ah-signal)" : "var(--ah-muted)",
                }}
              >
                {commitPush ? "已开启" : "未开启"}
              </span>
            </div>
            {files.length > 0 && stagedCount === 0 && (
              <InlineBanner tone="warn" icon="alert" style={{ margin: 0 }}>
                当前没有已暂存文件；提交会自动把所有改动加入暂存区（git add -A）。
              </InlineBanner>
            )}
            {commitErr && (
              <InlineBanner tone="danger" icon="alert" role="alert" style={{ margin: 0 }}>
                {commitErr}
              </InlineBanner>
            )}
            <div className="n-git-commit-actions">
              <div style={{ display: "flex" }}>
                <Btn
                  variant="primary"
                  block
                  disabled={busy || stageBusy || commitBusy || !loadedPath || files.length === 0 || !commitMsg.trim()}
                  onClick={() => askCommit("commit")}
                >
                  {commitPush ? "提交并推送" : "提交"}
                </Btn>
              </div>
              <div style={{ display: "flex" }}>
                <Btn
                  variant="secondary"
                  block
                  disabled={busy || stageBusy || commitBusy || !loadedPath}
                  onClick={() => askCommit("push")}
                >
                  仅推送当前分支
                </Btn>
              </div>
            </div>
          </div>
        </>
      )}

      <ConfirmSheet
        open={!!commitAsk}
        title={commitAsk === "push" ? "推送当前分支？" : "提交当前改动？"}
        text={
          commitAsk === "push" ? (
            <span className="n-break">
              将在「{loadedPath}」执行 git push（没有上游分支时用 -u origin 当前分支）。网络或权限失败会直接报错。
            </span>
          ) : (
            <span className="n-break">
              提交说明：<strong>{commitMsg.trim()}</strong>
              <br />
              {commitPush ? "提交成功后立即推送到远端。" : "只提交到本地仓库，不推送。"}
              {stagedCount === 0 && files.length > 0
                ? " 当前没有已暂存文件，提交会先把全部改动加入暂存区（git add -A）。"
                : ""}
              <span
                style={{
                  display: "block",
                  marginTop: 8,
                  paddingTop: 8,
                  borderTop: "1px solid color-mix(in srgb, var(--ah-line) 70%, transparent)",
                  fontSize: 12,
                  color: "var(--ah-muted)",
                }}
              >
                {files.length} 个文件 · 已暂存 {stagedCount} 个 ·{" "}
                <span style={{ color: "var(--ah-signal)", fontWeight: 600 }}>+{totalAdd}</span>{" "}
                <span style={{ color: "var(--ah-danger)", fontWeight: 600 }}>-{totalDel}</span>
              </span>
            </span>
          )
        }
        confirmLabel={commitAsk === "push" ? "推送" : commitPush ? "提交并推送" : "提交"}
        busy={commitBusy}
        onCancel={() => {
          if (!commitBusy) setCommitAsk(null);
        }}
        onConfirm={() => void doCommit()}
      />

      <ConfirmSheet
        open={!!stageAsk}
        title={stageAsk?.action === "unstage" ? "取消暂存这个文件？" : "暂存这个文件？"}
        text={
          stageAsk ? (
            <span className="n-break">
              {stageAsk.action === "unstage"
                ? `将「${String(stageAsk.file?.path || "")}」移出暂存区（Index），文件改动仍保留在工作区。`
                : `将「${String(stageAsk.file?.path || "")}」的改动加入暂存区（Index）。`}
              只影响这个文件，不会提交或推送。
            </span>
          ) : undefined
        }
        confirmLabel={stageAsk?.action === "unstage" ? "取消暂存" : "暂存"}
        busy={stageBusy}
        onCancel={() => {
          if (!stageBusy) setStageAsk(null);
        }}
        onConfirm={() => void doStage()}
      />

      <Sheet
        open={!!diff}
        onClose={() => setDiff(null)}
        title={
          <div className="n-sheet-head2">
            <div className="n-sheet-sess-title n-break">{diff?.path || ""}</div>
            <div className="n-sheet-sub">只读差异</div>
          </div>
        }
      >
        {diff?.busy && (
          <div
            role="status"
            style={{
              display: "flex",
              alignItems: "center",
              gap: 8,
              margin: "2px 0 10px",
              padding: "12px",
              borderRadius: 14,
              border: "1px solid var(--ah-line)",
              background: "var(--ah-paper)",
              fontSize: "0.82rem",
              color: "var(--ah-muted)",
            }}
          >
            <Spinner size={15} /> 正在读取差异…
          </div>
        )}
        {diff?.err && (
          <InlineBanner tone="danger" icon="alert" role="alert" style={{ margin: "2px 0 10px" }}>
            {diff.err}
          </InlineBanner>
        )}
        {diff && !diff.busy && !diff.err && <DiffBody text={diff.text} />}
        <div className="n-form-actions">
          <Btn variant="secondary" block onClick={() => setDiff(null)}>关闭</Btn>
          {diff && !diff.busy && !diff.err && (
            <Btn
              variant="primary"
              block
              onClick={async () => {
                const ok = await copyText(diff.text);
                toastMsg(ok ? "已复制 diff" : "复制失败，请长按选择");
              }}
            >
              复制 diff
            </Btn>
          )}
        </div>
      </Sheet>
    </SubPage>
  );
}
