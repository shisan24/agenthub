import { useEffect, useMemo, useState } from "react";
import { useStore } from "../store";
import { canonicalOrigin, normalizeBase, revokeServer, uid } from "../lib/api";
import { switchServer } from "../lib/serverSwitch";
import type { ServerEntry } from "../types";
import SubPage from "./SubPage";
import { clearSub } from "./nav";
import { Btn, ConfirmSheet, Icon, IconButton, Sheet, fmtClock } from "./ui";
import {
  AnimatePresence,
  motion,
  risePresence,
  StaggerItem,
  StaggerList,
  useMotionPrefs,
} from "./motion";

let srvIntroPlayed = false;

function statusLabel(s: string) {
  return s === "online" ? "在线" : s === "offline" ? "离线" : s === "unauthorized" ? "登录过期" : "连接中";
}

function editSig(s: ServerEntry): string {
  return JSON.stringify([
    String(s.name || ""),
    String(s.url || ""),
    String(s.username || ""),
    String(s.profile || "default"),
  ]);
}

export default function ServersScreen() {
  const prefs = useMotionPrefs();
  const [animateIn] = useState(() => !srvIntroPlayed);
  useEffect(() => {
    srvIntroPlayed = true;
  }, []);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const status = useStore((s) => s.status);
  const upsertServer = useStore((s) => s.upsertServer);
  const removeServer = useStore((s) => s.removeServer);
  const setScreen = useStore((s) => s.setScreen);
  const toastMsg = useStore((s) => s.toastMsg);

  const [editing, setEditing] = useState<ServerEntry | null>(null);
  const [editInit, setEditInit] = useState("");
  const [discardAsk, setDiscardAsk] = useState(false);
  const [deleting, setDeleting] = useState<ServerEntry | null>(null);
  const [saving, setSaving] = useState(false);
  const [probing, setProbing] = useState("");
  const [err, setErr] = useState("");

  const beginEdit = (s: ServerEntry) => {
    setErr("");
    setEditing(s);
    setEditInit(editSig(s));
  };

  const startNew = () => {
    const fresh: ServerEntry = { id: uid(), name: "", url: "", username: "", profile: "default" };
    beginEdit(fresh);
  };

  const dirty = !!editing && editSig(editing) !== editInit;

  const closeEdit = () => {
    setEditing(null);
    setEditInit("");
    setDiscardAsk(false);
    setErr("");
  };

  const requestCloseEdit = () => {
    if (saving) return;
    if (dirty) setDiscardAsk(true);
    else closeEdit();
  };

  const probe = async (s: ServerEntry) => {
    setProbing(s.id);
    try {
      // 跨机探测：别的电脑不是当前 origin，普通 fetch 会被 CORS 拦；no-cors 只看网络可达
      const r = await fetch(normalizeBase(s.url) + "/api/status", { credentials: "omit", mode: "no-cors" });
      if (r.type === "opaque" || r.ok) {
        toastMsg("这台电脑有响应");
        upsertServer({ ...s, lastUsed: Date.now() });
      } else {
        toastMsg(`有响应但状态 ${r.status}`);
      }
    } catch {
      toastMsg("连不上，检查地址或防火墙");
    } finally {
      setProbing("");
    }
  };

  const open = async (s: ServerEntry) => {
    const target = normalizeBase(s.url);
    if (!target) return;
    try {
      // 会话页与电脑管理共用统一入口：同源原地切换，跨源交接/原生壳内打开
      const res = await switchServer(s);
      if (res === "local") {
        clearSub();
        setScreen("chat");
      } else if (res === "handoff") {
        clearSub();
      }
    } catch (e: any) {
      toastMsg(e?.message || "切换电脑失败");
    }
  };

  const saveEdit = async () => {
    if (!editing || saving) return;
    const url = normalizeBase(editing.url);
    if (!url) {
      setErr("请填电脑地址（如 192.168.1.10:9119）");
      return;
    }
    const name = (editing.name || "").trim() || url.replace(/^https?:\/\//, "").replace(/\/$/, "");
    const profile = (editing.profile || "default").trim() || "default";
    const old = servers.find((x) => x.id === editing.id);
    const oldUrl = old ? normalizeBase(old.url) : "";
    const oldOrigin = old ? canonicalOrigin(oldUrl) : "";
    const nextOrigin = canonicalOrigin(url);
    let next: ServerEntry = { ...editing, name, url, profile, lastUsed: editing.lastUsed || Date.now() };
    const isCurrent = next.id === currentId;
    const originChanged = isCurrent && !!oldOrigin && nextOrigin !== oldOrigin;
    // 当前电脑改成另一台 origin 时新建 id：旧 id 下的草稿、缓存、待发留在原电脑，不能带到新电脑
    if (originChanged) {
      next = { ...next, id: uid() };
    }
    setSaving(true);
    setErr("");
    try {
      upsertServer(next);
      closeEdit();
      if (isCurrent) {
        // 当前电脑的地址/Profile 改了：同源重连；改成另一台 origin 则走统一跨源交接（不在当前页跨源建连）
        try {
          const res = await switchServer(next);
          toastMsg(res === "local" ? "已保存，正在按新配置重连…" : "已保存，正在打开新地址…");
          // 旧 origin 的授权在新地址交接/打开之后再吊销（不能抢在原生 openServer 之前）
          if (originChanged && oldOrigin) revokeServer(oldOrigin);
        } catch {
          toastMsg("已保存，但重连失败，请检查地址后重试");
        }
      } else {
        toastMsg("已保存");
      }
    } catch (e: any) {
      setErr(e?.message || "保存失败");
    } finally {
      setSaving(false);
    }
  };

  const current = servers.find((x) => x.id === currentId);
  const others = useMemo(() => servers.filter((x) => x.id !== currentId), [servers, currentId]);
  const originOf = (s: ServerEntry) => canonicalOrigin(s.url) || normalizeBase(s.url) || s.url;

  return (
    <SubPage
      className="n-servers-page"
      title="电脑"
      sub="这台手机可以连接多台电脑，一次只连一台"
      action={<IconButton icon="plus" label="添加电脑" onClick={startNew} />}
    >
      {servers.length === 0 && (
        <div className="n-empty">
          <span className="n-empty-ic">
            <Icon name="computer" size={30} />
          </span>
          <div className="n-empty-title">还没有添加电脑</div>
          <div className="n-empty-text">把电脑上 Hub 的地址填进来，最先用同一 Wi-Fi 下的局域网地址。</div>
          <Btn variant="primary" onClick={startNew}>
            添加电脑
          </Btn>
        </div>
      )}

      {current && (
        <>
          <div className="n-group-title">
            <span>当前连接</span>
            <span className={"n-pill " + (status === "online" ? "good" : status === "offline" ? "warn" : "")}>
              <span className={"n-dot " + status} />
              {statusLabel(status)}
            </span>
          </div>
          <div className="n-card n-srv-card n-srv-card--current">
            <button type="button" className="n-wrow n-srv-main" onClick={() => open(current)}>
              <span className="n-wrow-ic">
                <Icon name="computer" size={21} />
              </span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">{current.name || current.url}</span>
                <span className="n-srv-origin n-break">{originOf(current)}</span>
                <span className="n-srv-tags">
                  <span className="n-tag n-tag-tint">Profile {current.profile || "default"}</span>
                  {current.username ? <span className="n-tag n-tag-plain">{current.username}</span> : null}
                  {current.lastUsed ? <span className="n-srv-last">上次使用 {fmtClock(current.lastUsed)}</span> : null}
                </span>
              </span>
              <Icon name="right" size={17} />
            </button>
            <div className="n-card-sep" />
            <div className="n-inline-actions n-srv-actions">
              <button type="button" className="n-mini" onClick={() => probe(current)} disabled={probing === current.id}>
                {probing === current.id ? "测…" : "测一下"}
              </button>
              <button type="button" className="n-mini" onClick={() => beginEdit(current)}>
                修改
              </button>
              <button type="button" className="n-mini n-mini-danger n-srv-del" onClick={() => setDeleting(current)}>
                删除
              </button>
            </div>
          </div>
        </>
      )}

      {others.length > 0 && (
        <>
          <div className="n-group-title">
            <span>其他电脑</span>
            <span className="n-group-count">{others.length}</span>
          </div>
          <StaggerList className="n-srv-list" enabled={animateIn}>
            {others.map((s, i) => (
              <StaggerItem key={s.id} index={i}>
                <div className="n-card n-srv-card">
                  <button type="button" className="n-wrow n-srv-main" onClick={() => open(s)}>
                    <span className="n-wrow-ic">
                      <Icon name="computer" size={21} />
                    </span>
                    <span className="n-wrow-meta">
                      <span className="n-wrow-title">{s.name || s.url}</span>
                      <span className="n-srv-origin n-break">{originOf(s)}</span>
                      <span className="n-srv-tags">
                        <span className="n-tag n-tag-tint">Profile {s.profile || "default"}</span>
                        {s.username ? <span className="n-tag n-tag-plain">{s.username}</span> : null}
                        {s.lastUsed ? <span className="n-srv-last">上次使用 {fmtClock(s.lastUsed)}</span> : null}
                      </span>
                    </span>
                    <Icon name="right" size={17} />
                  </button>
                  <div className="n-card-sep" />
                  <div className="n-inline-actions n-srv-actions">
                    <button type="button" className="n-mini" onClick={() => probe(s)} disabled={probing === s.id}>
                      {probing === s.id ? "测…" : "测一下"}
                    </button>
                    <button type="button" className="n-mini" onClick={() => beginEdit(s)}>
                      修改
                    </button>
                    <button type="button" className="n-mini n-mini-danger n-srv-del" onClick={() => setDeleting(s)}>
                      删除
                    </button>
                  </div>
                </div>
              </StaggerItem>
            ))}
          </StaggerList>
        </>
      )}

      <div className="n-scope-note">
        <Icon name="info" size={15} />
        <span>同一 Wi-Fi 用 192.168.x.x:9119；组网用 Tailscale 的 100.x 地址；公网需先配置隧道与登录保护。</span>
      </div>

      <Sheet
        open={!!editing}
        onClose={requestCloseEdit}
        title={editing && servers.some((x) => x.id === editing.id) ? "修改电脑" : "添加电脑"}
      >
        {editing && (
          <div className="n-form">
            <label className="n-field">
              <span className="n-field-label">名称</span>
              <input
                className="n-input"
                value={editing.name}
                onChange={(e) => setEditing({ ...editing, name: e.target.value })}
                placeholder="例如：律所电脑"
                autoCapitalize="off"
              />
            </label>
            <label className="n-field">
              <span className="n-field-label">地址</span>
              <input
                className="n-input"
                value={editing.url}
                onChange={(e) => setEditing({ ...editing, url: e.target.value })}
                placeholder="192.168.1.10:9119"
                autoCapitalize="none"
                autoCorrect="off"
                inputMode="url"
              />
            </label>
            <label className="n-field">
              <span className="n-field-label">登录用户名（选填）</span>
              <input
                className="n-input"
                value={editing.username || ""}
                onChange={(e) => setEditing({ ...editing, username: e.target.value })}
                placeholder="txy"
                autoCapitalize="none"
                autoCorrect="off"
              />
            </label>
            <label className="n-field">
              <span className="n-field-label">工作身份 Profile</span>
              <input
                className="n-input"
                value={editing.profile || "default"}
                onChange={(e) => setEditing({ ...editing, profile: e.target.value })}
                placeholder="default"
                autoCapitalize="none"
                autoCorrect="off"
              />
            </label>
            <AnimatePresence initial={false}>
              {err && (
                <motion.div key="srv-form-err" className="n-form-err" role="alert" {...risePresence(prefs)}>
                  {err}
                </motion.div>
              )}
            </AnimatePresence>
            <div className="n-form-actions">
              <Btn variant="secondary" block onClick={requestCloseEdit} disabled={saving}>
                取消
              </Btn>
              <Btn variant="primary" block busy={saving} onClick={saveEdit} disabled={!editing.url.trim()}>
                保存
              </Btn>
            </div>
          </div>
        )}
      </Sheet>

      <ConfirmSheet
        open={discardAsk}
        title="放弃未保存的修改？"
        text="你改动了这台电脑的配置但没有保存，关闭后会丢失。"
        confirmLabel="放弃修改"
        cancelLabel="继续编辑"
        danger
        onCancel={() => setDiscardAsk(false)}
        onConfirm={closeEdit}
      />

      <ConfirmSheet
        open={!!deleting}
        title="删除这台电脑？"
        text={
          deleting && deleting.id === currentId
            ? `将删除当前电脑「${deleting.name || deleting.url}」的连接配置。删除后会切到下一台电脑；如果没有其他电脑，会回到首次引导。`
            : `将删除电脑「${deleting?.name || deleting?.url || ""}」的连接配置。`
        }
        confirmLabel="删除"
        danger
        onCancel={() => setDeleting(null)}
        onConfirm={() => {
          if (deleting) removeServer(deleting.id);
          setDeleting(null);
        }}
      />
    </SubPage>
  );
}
