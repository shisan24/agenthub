import { useEffect, useMemo, useRef, useState } from "react";
import { useStore } from "../store";
import { apiFetch } from "../lib/api";
import SubPage from "./SubPage";
import { Btn, ConfirmSheet, Icon, IconButton, Sheet, SheetAction, copyText } from "./ui";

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
      <div className="n-skill-stat">
        {skills === null
          ? "正在读取技能库…"
          : `共 ${skills.length} 个 · 启用 ${enabledCount} 个`}
      </div>
      <div className="n-searchbox">
        <input
          className="n-input"
          type="search"
          placeholder="搜索技能名、说明、分类"
          value={q}
          onChange={(e) => setQ(e.target.value)}
          aria-label="搜索技能"
        />
      </div>
      {loadErr && <div className="n-form-err n-pad-x">{loadErr}</div>}
      {skills === null && (
        <div className="n-sk-list">
          {[0, 1, 2, 3].map((i) => (
            <div className="n-skel-row" key={i}>
              <div className="n-skel-line w90" />
              <div className="n-skel-line w60" />
            </div>
          ))}
        </div>
      )}
      {skills !== null && rows.length === 0 && (
        <div className="n-empty">
          <span className="n-empty-ic"><Icon name="spark" size={30} /></span>
          <div className="n-empty-title">{q.trim() ? "没有匹配的技能" : "还没有技能"}</div>
          <div className="n-empty-text">{q.trim() ? "换个关键词试试，支持名称、说明和分类。" : "在电脑上安装技能后会出现在这里。"}</div>
        </div>
      )}
      {rows.length > 0 && (
        <>
          <div className="n-card n-skill-card">
            {rows.slice(0, 120).map((sk: any, i: number) => (
              <div key={sk.name}>
                {i > 0 && <div className="n-card-sep" />}
                <button type="button" className="n-wrow n-skill-row" onClick={() => openSkill(sk.name)}>
                  <span className="n-wrow-ic"><Icon name="spark" size={20} /></span>
                  <span className="n-wrow-meta">
                    <span className="n-wrow-title n-skill-name">
                      {sk.name}
                      {!sk.enabled && <span className="n-tag n-tag-plain">已停用</span>}
                    </span>
                    {sk.description ? <span className="n-wrow-desc">{sk.description}</span> : null}
                    <span className="n-skill-meta">
                      {[
                        sk.category ? String(sk.category) : "",
                        PROVENANCE_LABEL[sk.provenance] || sk.provenance || "",
                        sk.usage ? `用过 ${sk.usage} 次` : "",
                      ]
                        .filter(Boolean)
                        .join(" · ")}
                    </span>
                  </span>
                  <Icon name="right" size={17} />
                </button>
              </div>
            ))}
          </div>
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
            <div className="n-sheet-sess-title">{openName}</div>
            <div className="n-sheet-sub">
              {curSkill ? `${curSkill.enabled ? "已启用" : "已停用"} · ${curSkill.category || "未分类"}` : "技能详情"}
            </div>
          </div>
        }
      >
        {contentBusy && <div className="n-note">正在读取 SKILL.md…</div>}
        {!contentBusy && contentErr && <div className="n-form-err">{contentErr}</div>}
        {!contentBusy && !contentErr && content != null && !editing && (
          <>
            <pre className="n-export-preview n-skill-pre">{shownContent}</pre>
            {contentCut && <div className="n-note">内容较长，只预览前 20000 字。</div>}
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
            <textarea
              className="n-textarea n-skill-edit"
              value={editText}
              onChange={(e) => setEditText(e.target.value)}
              spellCheck={false}
              aria-label="编辑 SKILL.md"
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
