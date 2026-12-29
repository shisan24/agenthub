import { useEffect, useMemo, useRef, useState } from "react";
import { useStore } from "../store";
import { apiFetch } from "../lib/api";
import SubPage, { EmptyState, InlineBanner, SkelPanel } from "./SubPage";
import { Pressable, StaggerItem, StaggerList } from "./motion";
import { Btn, ConfirmSheet, Icon, IconButton, Sheet, SheetAction, Spinner, copyText } from "./ui";

const PROVENANCE_LABEL: Record<string, string> = {
  hub: "Hub 安装",
  bundled: "内置",
  external: "外部",
  agent: "自建",
};

async function errText(r: Response): Promise<string> {
  try {
    const j = await r.json();
    if (typeof j?.detail === "string") return j.detail;
    if (j?.detail != null) return JSON.stringify(j.detail);
  } catch {}
  return "";
}

export default function SkillsScreen() {
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const toastMsg = useStore((s) => s.toastMsg);
  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const prof = ((srv?.profile || "default").trim() || "default");

  const [skills, setSkills] = useState<any[] | null>(null);
  const [loadErr, setLoadErr] = useState("");
  const [refreshing, setRefreshing] = useState(false);
  const [q, setQ] = useState("");
  const [openName, setOpenName] = useState("");
  const [content, setContent] = useState<string | null>(null);
  const [contentBusy, setContentBusy] = useState(false);
  const [contentErr, setContentErr] = useState("");
  const [editing, setEditing] = useState(false);
  const [editText, setEditText] = useState("");
  const [saving, setSaving] = useState(false);
  const [toggling, setToggling] = useState(false);
  const [confirm, setConfirm] = useState<null | { kind: "toggle" | "save"; name: string; enabled?: boolean }>(null);
  const [discardEdit, setDiscardEdit] = useState<"" | "edit" | "sheet">("");
  const seqRef = useRef(0);
  const openNameRef = useRef("");
  openNameRef.current = openName;
  const editDirty = editing && content != null && editText !== content;

  const load = async () => {
    if (!srv) return;
    setLoadErr("");
    try {
      const r = await apiFetch(srv.url, "/api/skills");
      if (!r.ok) {
        setSkills((old) => old || []);
        setLoadErr(`读取技能库失败 ${r.status}`);
        return;
      }
      const j = await r.json();
      setSkills(Array.isArray(j) ? j : []);
    } catch {
      setSkills((old) => old || []);
      setLoadErr("读取技能库失败：连不上");
    }
  };

  useEffect(() => {
    setSkills(null);
    void load();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [srv?.url]);

  const refresh = async () => {
    if (refreshing) return;
    setRefreshing(true);
    try {
      await load();
    } finally {
      setRefreshing(false);
    }
  };

  const rows = useMemo(() => {
    const k = q.trim().toLowerCase();
    const list = (skills || []).filter((x) => {
      if (!k) return true;
      return [x.name, x.description, x.category].some((v) => String(v || "").toLowerCase().includes(k));
    });
    return [...list].sort((x, y) => {
      if (!!x.enabled !== !!y.enabled) return x.enabled ? -1 : 1;
      return (y.usage || 0) - (x.usage || 0) || String(x.name).localeCompare(String(y.name));
    });
  }, [skills, q]);

  const openSkill = async (name: string) => {
    if (!srv) return;
    const seq = ++seqRef.current;
    setOpenName(name);
    setContent(null);
    setContentErr("");
    setEditing(false);
    setEditText("");
    setContentBusy(true);
    try {
      const r = await apiFetch(srv.url, `/api/skills/content?name=${encodeURIComponent(name)}`);
      if (seq !== seqRef.current) return;
      if (!r.ok) {
        setContentErr(`读取失败 ${r.status}`);
        return;
      }
      const j = await r.json();
      if (seq !== seqRef.current) return;
      setContent(String(j.content || ""));
    } catch {
      if (seq === seqRef.current) setContentErr("读取失败：连不上");
    } finally {
      if (seq === seqRef.current) setContentBusy(false);
    }
  };

  const doToggle = async (name: string, enabled: boolean) => {
    if (!srv || toggling) return;
    setToggling(true);
    try {
      const r = await apiFetch(srv.url, "/api/skills/toggle", {
        method: "PUT",
        body: JSON.stringify({ name, enabled }),
      });
      if (!r.ok) {
        toastMsg(`操作失败 ${r.status} ${await errText(r)}`.trim().slice(0, 100));
        return;
      }
      setSkills((list) => (list || []).map((x) => (x.name === name ? { ...x, enabled } : x)));
      toastMsg(enabled ? "已启用" : "已停用");
    } catch {
      toastMsg("操作失败：连不上");
    } finally {
      setToggling(false);
    }
  };

  const toggleSkill = (name: string, enabled: boolean) => {
    if (!srv || toggling) return;
    if (!enabled) {
      setConfirm({ kind: "toggle", name, enabled });
      return;
    }
    void doToggle(name, enabled);
  };

  const doSaveEdit = async (name: string) => {
    if (!srv || saving || !name) return;
    const seq = seqRef.current;
    const text = editText;
    setSaving(true);
    try {
      const r = await apiFetch(srv.url, "/api/skills/content", {
        method: "PUT",
        body: JSON.stringify({ name, content: text }),
      });
      if (!r.ok) {
        toastMsg(`保存失败 ${r.status} ${await errText(r)}`.trim().slice(0, 110));
        return;
      }
      toastMsg("已保存 SKILL.md");
      if (seq !== seqRef.current || openNameRef.current !== name) return;
      setContent(text);
      setEditing(false);
    } catch {
      toastMsg("保存失败：连不上");
    } finally {
      setSaving(false);
    }
  };

  const saveEdit = () => {
    if (!srv || saving || !openName) return;
    if (!editText.trim()) {
      toastMsg("内容不能为空");
      return;
    }
    if (editText === content) {
      setEditing(false);
      return;
    }
    setConfirm({ kind: "save", name: openName });
  };

  const doCloseSheet = () => {
    seqRef.current++;
    setOpenName("");
    setEditing(false);
    setEditText("");
    setConfirm(null);
    setDiscardEdit("");
    setContentBusy(false);
  };

  const closeSheet = () => {
    if (saving) return;
    if (editDirty) setDiscardEdit("sheet");
    else doCloseSheet();
  };

  const cancelEdit = () => {
    if (saving) return;
    if (editDirty) setDiscardEdit("edit");
    else {
      setEditing(false);
      setEditText("");
    }
  };

  const curSkill = (skills || []).find((x) => x.name === openName);
  const enabledCount = (skills || []).filter((x) => x.enabled).length;
  const shownContent = content != null ? content.slice(0, 20000) : "";
  const contentCut = (content || "").length > 20000;

  return (
    <SubPage
      title="技能库"
      sub={srv ? `${srv.name || srv.url} · ${prof}` : "未连接"}
      action={<IconButton icon="refresh" label="刷新" onClick={refresh} disabled={refreshing} />}
    >
      <div
        style={{
          display: "flex",
          alignItems: "center",
          justifyContent: "space-between",
          gap: 8,
          padding: "2px 20px 0",
          fontSize: 12.5,
          color: "var(--ah-muted)",
        }}
      >
        <span style={{ display: "inline-flex", alignItems: "center", gap: 6 }}>
          <span
            style={{
              display: "inline-flex",
              alignItems: "center",
              justifyContent: "center",
              height: 22,
              padding: "0 8px",
              borderRadius: 999,
              background: "var(--ah-soft)",
              border: "1px solid var(--ah-line)",
              color: "var(--ah-ink)",
              fontWeight: 600,
              fontVariantNumeric: "tabular-nums",
            }}
          >
            共 {skills === null ? "—" : skills.length} 个
          </span>
          <span
            style={{
              display: "inline-flex",
              alignItems: "center",
              justifyContent: "center",
              height: 22,
              padding: "0 8px",
              borderRadius: 999,
              background: "color-mix(in srgb, var(--ah-tint) 55%, var(--ah-paper))",
              border: "1px solid color-mix(in srgb, var(--ah-signal) 22%, transparent)",
              color: "var(--ah-signal)",
              fontWeight: 650,
              fontVariantNumeric: "tabular-nums",
            }}
          >
            启用 {skills === null ? "—" : enabledCount} 个
          </span>
        </span>
        {skills === null ? (
          <span role="status" style={{ fontSize: 12 }}>
            正在读取技能库…
          </span>
        ) : null}
      </div>
      <div className="n-searchbox" style={{ position: "relative", padding: "8px 16px 10px" }}>
        <span
          aria-hidden="true"
          style={{
            position: "absolute",
            left: 28,
            top: "50%",
            transform: "translateY(-50%)",
            color: "var(--ah-muted)",
            display: "grid",
            placeItems: "center",
            pointerEvents: "none",
          }}
        >
          <Icon name="search" size={17} />
        </span>
        <input
          className="n-input"
          type="text"
          role="searchbox"
          inputMode="search"
          enterKeyHint="search"
          placeholder="搜索技能名、说明、分类"
          value={q}
          onChange={(e) => setQ(e.target.value)}
          aria-label="搜索技能"
          style={{
            height: 44,
            paddingLeft: 40,
            paddingRight: q ? 48 : 14,
            borderRadius: 999,
            background: "var(--ah-paper)",
            borderColor: "var(--ah-line)",
            fontSize: "0.92rem",
          }}
        />
        {q ? (
          <Pressable
            type="button"
            aria-label="清空搜索"
            title="清空搜索"
            onClick={() => setQ("")}
            style={{
              position: "absolute",
              right: 18,
              top: "50%",
              transform: "translateY(-50%)",
              width: 44,
              height: 44,
              display: "grid",
              placeItems: "center",
              borderRadius: 999,
              border: 0,
              background: "transparent",
              color: "var(--ah-muted)",
            }}
          >
            <Icon name="x" size={16} />
          </Pressable>
        ) : null}
      </div>
      {loadErr && (
        <InlineBanner tone="danger" icon="alert" role="alert">
          {loadErr}
        </InlineBanner>
      )}
      {skills === null && <SkelPanel rows={4} />}
      {skills !== null && rows.length === 0 && (
        <EmptyState
          icon={q.trim() ? "search" : "spark"}
          title={q.trim() ? "没有匹配的技能" : "还没有技能"}
          text={q.trim() ? "换个关键词试试，支持名称、说明和分类。" : "在电脑上安装技能后会出现在这里。"}
        />
      )}
      {rows.length > 0 && (
        <>
          <StaggerList enabled className="n-card n-skill-card">
            {rows.slice(0, 120).map((sk: any, i: number) => (
              <StaggerItem key={sk.name} index={i}>
                <div>
                  {i > 0 && <div className="n-card-sep" />}
                  <div style={{ display: "flex", alignItems: "center", gap: 2, paddingRight: 10 }}>
                    <button
                      type="button"
                      className="n-wrow n-skill-row"
                      onClick={() => openSkill(sk.name)}
                      style={{ flex: "1 1 auto", minWidth: 0, width: "auto" }}
                      aria-label={`${sk.name}，${sk.enabled ? "已启用" : "已停用"}${
                        sk.description ? `，${sk.description}` : ""
                      }`}
                    >
                      <span
                        className="n-wrow-ic"
                        style={{
                          width: 36,
                          height: 36,
                          borderRadius: 11,
                          background: sk.enabled
                            ? "color-mix(in srgb, var(--ah-tint) 72%, var(--ah-paper))"
                            : "var(--ah-soft)",
                          color: sk.enabled ? "var(--ah-signal)" : "var(--ah-muted)",
                          boxShadow: sk.enabled
                            ? "inset 0 0 0 1px color-mix(in srgb, var(--ah-signal) 20%, transparent)"
                            : "inset 0 0 0 1px var(--ah-line)",
                        }}
                      >
                        <Icon name="spark" size={19} />
                      </span>
                      <span className="n-wrow-meta" style={{ gap: 3 }}>
                        <span className="n-wrow-title n-skill-name" style={{ fontSize: 14.5, color: sk.enabled ? "var(--ah-ink)" : "var(--ah-muted)" }}>
                          <span style={{ minWidth: 0, overflowWrap: "anywhere" }}>{sk.name}</span>
                          {!sk.enabled && (
                            <span
                              className="n-tag n-tag-plain"
                              style={{
                                display: "inline-flex",
                                alignItems: "center",
                                gap: 4,
                                height: 20,
                                padding: "0 7px",
                                borderRadius: 999,
                                background: "var(--ah-soft)",
                                color: "var(--ah-muted)",
                                border: "1px solid var(--ah-line)",
                                fontSize: 10.5,
                                fontWeight: 600,
                                flex: "0 0 auto",
                              }}
                            >
                              <span
                                aria-hidden="true"
                                style={{ width: 5, height: 5, borderRadius: 999, background: "var(--ah-muted)" }}
                              />
                              已停用
                            </span>
                          )}
                        </span>
                        {sk.description ? (
                          <span className="n-wrow-desc" style={{ fontSize: 12, lineHeight: 1.5 }}>
                            {sk.description}
                          </span>
                        ) : null}
                        <span
                          className="n-skill-meta"
                          style={{
                            display: "flex",
                            flexWrap: "wrap",
                            alignItems: "center",
                            gap: "3px 6px",
                            minWidth: 0,
                          }}
                        >
                          {sk.category ? (
                            <span
                              style={{
                                display: "inline-flex",
                                alignItems: "center",
                                height: 18,
                                padding: "0 6px",
                                borderRadius: 6,
                                background: "var(--ah-soft)",
                                color: "var(--ah-ink)",
                                fontSize: 10.5,
                                fontWeight: 600,
                              }}
                            >
                              {String(sk.category)}
                            </span>
                          ) : null}
                          {PROVENANCE_LABEL[sk.provenance] || sk.provenance ? (
                            <span>{PROVENANCE_LABEL[sk.provenance] || sk.provenance}</span>
                          ) : null}
                          {sk.usage ? (
                            <>
                              <span aria-hidden="true" style={{ opacity: 0.5 }}>
                                ·
                              </span>
                              <span>用过 {sk.usage} 次</span>
                            </>
                          ) : null}
                        </span>
                      </span>
                    </button>
                    <Pressable
                      type="button"
                      role="switch"
                      aria-checked={!!sk.enabled}
                      aria-label={`${sk.enabled ? "停用" : "启用"}技能 ${sk.name}`}
                      title={sk.enabled ? "点击停用" : "点击启用"}
                      className={"n-switch" + (sk.enabled ? " on" : "")}
                      disabled={toggling}
                      onClick={() => toggleSkill(sk.name, !sk.enabled)}
                      style={{ flex: "0 0 auto", opacity: toggling ? 0.5 : 1 }}
                    >
                      <span />
                    </Pressable>
                  </div>
                </div>
              </StaggerItem>
            ))}
          </StaggerList>
          {rows.length > 120 && (
            <div className="n-note n-center">只显示前 120 个，输入关键词收窄范围。</div>
          )}
        </>
      )}

      <Sheet
        open={!!openName}
        onClose={closeSheet}
        title={
          <div className="n-sheet-head2">
            <div className="n-sheet-sess-title n-break">{openName}</div>
            <div
              className="n-sheet-sub"
              style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}
            >
              {curSkill ? (
                <>
                  <span
                    style={{
                      display: "inline-flex",
                      alignItems: "center",
                      gap: 4,
                      color: curSkill.enabled ? "var(--ah-signal)" : "var(--ah-muted)",
                      fontWeight: 600,
                    }}
                  >
                    <span
                      aria-hidden="true"
                      style={{
                        width: 6,
                        height: 6,
                        borderRadius: 999,
                        background: curSkill.enabled ? "var(--ah-signal)" : "var(--ah-muted)",
                      }}
                    />
                    {curSkill.enabled ? "已启用" : "已停用"}
                  </span>
                  <span>{curSkill.category || "未分类"}</span>
                  {curSkill.provenance ? (
                    <span>{PROVENANCE_LABEL[curSkill.provenance] || curSkill.provenance}</span>
                  ) : null}
                </>
              ) : (
                "技能详情"
              )}
            </div>
          </div>
        }
      >
        {contentBusy && (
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
            <Spinner size={15} /> 正在读取 SKILL.md…
          </div>
        )}
        {!contentBusy && contentErr && (
          <InlineBanner
            tone="danger"
            icon="alert"
            role="alert"
            style={{ margin: "2px 0 10px" }}
            action={
              <Btn variant="secondary" onClick={() => void openSkill(openName)}>
                重试
              </Btn>
            }
          >
            {contentErr}
          </InlineBanner>
        )}
        {!contentBusy && !contentErr && content != null && !editing && (
          <>
            <div
              style={{
                display: "flex",
                alignItems: "center",
                justifyContent: "space-between",
                gap: 8,
                margin: "0 0 8px",
                fontSize: 11.5,
                color: "var(--ah-muted)",
              }}
            >
              <span style={{ display: "inline-flex", alignItems: "center", gap: 4 }}>
                <Icon name="lock" size={12} />
                只读预览
              </span>
              <span style={{ fontVariantNumeric: "tabular-nums" }}>
                {shownContent.length} 字{contentCut ? "（已截断）" : ""}
              </span>
            </div>
            <pre
              className="n-export-preview n-skill-pre"
              style={{
                margin: 0,
                padding: "12px 12px",
                borderRadius: 14,
                border: "1px solid var(--ah-line)",
                background: "var(--ah-soft)",
                fontFamily: "var(--ah-font-mono)",
                fontSize: 12,
                lineHeight: 1.6,
              }}
            >
              {shownContent}
            </pre>
            {contentCut && (
              <InlineBanner tone="info" icon="info" style={{ margin: "10px 0 0" }}>
                内容较长，只预览前 20000 字。
              </InlineBanner>
            )}
            <div className="n-action-list">
              <SheetAction
                icon={curSkill?.enabled ? "lock" : "check"}
                onClick={() => curSkill && toggleSkill(openName, !curSkill.enabled)}
                disabled={toggling}
              >
                {curSkill?.enabled ? "停用这个技能" : "启用这个技能"}
              </SheetAction>
              <SheetAction
                icon="edit"
                onClick={() => {
                  setEditText(content || "");
                  setEditing(true);
                }}
              >
                编辑 SKILL.md
              </SheetAction>
              <SheetAction
                icon="copy"
                onClick={async () => {
                  const ok = await copyText(content || "");
                  toastMsg(ok ? "已复制全文" : "复制失败，请长按选择");
                }}
              >
                复制全文
              </SheetAction>
            </div>
          </>
        )}
        {!contentBusy && !contentErr && content != null && editing && (
          <>
            <div
              style={{
                display: "flex",
                alignItems: "center",
                justifyContent: "space-between",
                gap: 8,
                margin: "0 0 8px",
                fontSize: 11.5,
                color: "var(--ah-muted)",
              }}
            >
              <span style={{ display: "inline-flex", alignItems: "center", gap: 6, color: "var(--ah-ink)", fontWeight: 600 }}>
                <Icon name="edit" size={13} />
                编辑 SKILL.md
                {editDirty && (
                  <span
                    style={{
                      display: "inline-flex",
                      alignItems: "center",
                      height: 18,
                      padding: "0 6px",
                      borderRadius: 999,
                      background: "var(--ah-warm)",
                      color: "var(--ah-warn)",
                      border: "1px solid color-mix(in srgb, var(--ah-warn) 26%, transparent)",
                      fontSize: 10.5,
                      fontWeight: 650,
                    }}
                  >
                    未保存
                  </span>
                )}
              </span>
              <span style={{ fontVariantNumeric: "tabular-nums" }}>{editText.length} 字</span>
            </div>
            <textarea
              className="n-textarea n-skill-edit"
              value={editText}
              onChange={(e) => setEditText(e.target.value)}
              spellCheck={false}
              aria-label="编辑 SKILL.md"
              style={{
                borderRadius: 14,
                border: "1px solid var(--ah-line)",
                background: "var(--ah-paper)",
                fontFamily: "var(--ah-font-mono)",
                fontSize: "0.8rem",
                lineHeight: 1.6,
                padding: "12px",
              }}
            />
            <div className="n-form-actions">
              <Btn variant="secondary" block disabled={saving} onClick={cancelEdit}>
                取消
              </Btn>
              <Btn variant="primary" block busy={saving} disabled={!editText.trim()} onClick={saveEdit}>
                保存
              </Btn>
            </div>
          </>
        )}
        <div className="n-form-actions">
          <Btn variant="secondary" block disabled={saving} onClick={closeSheet}>
            关闭
          </Btn>
        </div>
      </Sheet>

      <ConfirmSheet
        open={!!discardEdit}
        title="放弃未保存的修改？"
        text={
          discardEdit === "sheet"
            ? "SKILL.md 的改动还没有保存，关闭后会丢失。"
            : "对 SKILL.md 的编辑还没有保存，取消后会丢失。"
        }
        confirmLabel="放弃修改"
        cancelLabel="继续编辑"
        danger
        onCancel={() => setDiscardEdit("")}
        onConfirm={() => {
          if (discardEdit === "sheet") doCloseSheet();
          else {
            setDiscardEdit("");
            setEditing(false);
            setEditText("");
          }
        }}
      />

      <ConfirmSheet
        open={!!confirm}
        title={confirm?.kind === "toggle" ? "停用技能？" : "保存修改？"}
        text={
          confirm?.kind === "toggle"
            ? `停用技能「${confirm.name}」？停用后它不会再被自动调用，可以随时重新启用。`
            : `保存对「${confirm?.name}」的 SKILL.md 修改？`
        }
        confirmLabel={confirm?.kind === "toggle" ? "停用" : "保存"}
        danger={confirm?.kind === "toggle"}
        busy={saving || toggling}
        onCancel={() => setConfirm(null)}
        onConfirm={() => {
          const c = confirm;
          if (!c) return;
          setConfirm(null);
          if (c.kind === "toggle") void doToggle(c.name, false);
          else void doSaveEdit(c.name);
        }}
      />
    </SubPage>
  );
}
