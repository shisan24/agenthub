import { useEffect, useRef, useState } from "react";
import { useStore, clearUserCaches } from "../store";
import { apiFetch, setApiProfile } from "../lib/api";
import { openSub } from "./nav";
import SubPage from "./SubPage";
import { Btn, ConfirmSheet, Icon, Sheet, saveTextFile } from "./ui";
import { AnimatePresence, motion, risePresence, useMotionPrefs } from "./motion";
import { APP_VERSION } from "./OtherScreens";
import { requestNotifyPermission as requestNotifyPermissionBridge } from "../lib/nativeBridge";
import {
  baseName,
  diagFileName,
  fetchHubDoctor,
  fetchHubDiagnostics,
  fetchOpsActionStatus,
  fetchUpdateCheck,
  startOpsBackup,
  uploadOpsImport,
} from "../lib/publishTools";

/** 保存文本：优先 ui 的 saveTextFile（原生桥 / 自动回退 Blob），缺失时自己走 Blob + a[download]。 */
function saveExportText(name: string, mime: string, text: string): "native" | "blob" | "failed" {
  if (typeof saveTextFile === "function") {
    try {
      const out = saveTextFile(name, mime, text);
      if (out === "native" || out === "blob" || out === "failed") return out;
    } catch {}
  }
  try {
    const blob = new Blob([text], { type: mime });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = name;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 5000);
    return "blob";
  } catch {
    return "failed";
  }
}

function statusLabel(s: string) {
  return s === "online" ? "在线" : s === "offline" ? "离线" : s === "unauthorized" ? "登录过期" : "连接中";
}

function fmtTokens(n: any): string {
  const x = Number(n);
  if (!Number.isFinite(x) || x <= 0) return "—";
  if (x >= 1_000_000) return (x / 1_000_000).toFixed(1) + "M";
  if (x >= 1000) return Math.round(x / 1000) + "K";
  return String(x);
}

function capsLabel(cap: any): string {
  if (!cap) return "—";
  const a: string[] = [];
  if (cap.supports_tools) a.push("工具");
  if (cap.supports_vision) a.push("视觉");
  if (cap.supports_reasoning) a.push("思考");
  if (cap.max_output_tokens) a.push("输出 " + fmtTokens(cap.max_output_tokens));
  return a.length ? a.join(" · ") : cap.model_family || "—";
}

/** 后端中文 message 原样保留；英文/空串不展示。 */
function zhBackendMessage(message: any): string {
  const msg = typeof message === "string" ? message.trim() : "";
  return msg && /[\u4e00-\u9fff]/.test(msg) ? msg : "";
}

/**
 * 更新检查的英文 message 不直接拼给用户，按关键内容归成中文摘要：
 * 「You're on the latest version.」→ 已是最新版本；
 * 「Couldn't reach the update source — try again later.」→ 无法连接更新源，请稍后重试；
 * 其余英文（held / rollback / 安装方式提示等）不展示，只保留 current / behind 等字段信息。
 */
function updateMessageSummary(message: any): string {
  const zh = zhBackendMessage(message);
  if (zh) return zh;
  const low = typeof message === "string" ? message.trim().toLowerCase() : "";
  if (!low) return "";
  if (low.includes("latest")) return "已是最新版本";
  if (low.includes("reach") || low.includes("update source") || low.includes("couldn't") || low.includes("could not")) {
    return "无法连接更新源，请稍后重试";
  }
  return "";
}

const AUX_NAMES: Record<string, string> = {
  vision: "看图 / 识图",
  compression: "上下文压缩",
  approval: "命令审批",
  mcp: "MCP",
  title_generation: "会话标题生成",
  review: "审查",
  voice_chat: "语音通话",
  triage_specifier: "分诊",
  kanban_decomposer: "看板拆解",
  profile_describer: "Profile 描述",
  curator: "技能整理",
};

const STATS_SRC_LABEL: Record<string, string> = {
  cron: "定时任务",
  tool: "手机 / 工具",
  desktop: "桌面端",
  a2a: "A2A",
  oneshot: "一次性",
  local: "本地",
  cli: "CLI",
  weixin: "微信",
  tui: "TUI / 终端",
};

function askNotifyPermission() {
  // 兼容既有调用：新/旧壳走 requestNotifyPermission 桥，浏览器走 Notification.requestPermission
  void requestNotifyPermissionBridge();
}

function Switch({ on, onClick, label }: { on: boolean; onClick: () => void; label: string }) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={on}
      aria-label={label}
      className={"n-switch" + (on ? " on" : "")}
      onClick={onClick}
    >
      <span />
    </button>
  );
}

export default function MoreSettings() {
  const prefs = useMotionPrefs();
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const status = useStore((s) => s.status);
  const toastMsg = useStore((s) => s.toastMsg);
  const loadSessions = useStore((s) => s.loadSessions);
  const storeError = useStore((s) => s.error);
  const setError = useStore((s) => s.setError);

  const sessionId = useStore((s) => s.sessionId);
  const usage = useStore((s) => s.usage);
  const sessions = useStore((s) => s.sessions);
  const modelOptions = useStore((s) => s.modelOptions);
  const loadModelOptions = useStore((s) => s.loadModelOptions);
  const setSessionModel = useStore((s) => s.setSessionModel);
  const setReasoning = useStore((s) => s.setReasoning);
  const compressSession = useStore((s) => s.compressSession);
  const pinSession = useStore((s) => s.pinSession);

  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const srvUrl = srv?.url || "";
  const prof = ((srv?.profile || "default").trim() || "default");

  type PairState = "loading" | "hub" | "nohub" | "error";
  const [pairState, setPairState] = useState<PairState>("loading");
  const [pairLoadErr, setPairLoadErr] = useState("");
  const [pair, setPair] = useState<any>(null);
  const [devices, setDevices] = useState<any[]>([]);
  const [code, setCode] = useState("");
  const [devName, setDevName] = useState(() => {
    try {
      return localStorage.getItem("hermes.deviceName") || "";
    } catch {
      return "";
    }
  });
  const [pairBusy, setPairBusy] = useState(false);
  const [pairErr, setPairErr] = useState("");

  const [me, setMe] = useState<any>(null);
  const [emptyCount, setEmptyCount] = useState<number | null>(null);
  const [emptyBusy, setEmptyBusy] = useState(false);
  const [emptyErr, setEmptyErr] = useState("");
  const [minfo, setMinfo] = useState<any>(null);
  const [minfoBusy, setMinfoBusy] = useState(false);
  const [minfoErr, setMinfoErr] = useState("");
  const [maux, setMaux] = useState<any[]>([]);
  const [mauxBusy, setMauxBusy] = useState(false);
  const [mauxErr, setMauxErr] = useState("");
  const [minfoOpen, setMinfoOpen] = useState(false);
  const [profiles, setProfiles] = useState<any[]>([]);
  const [profOpen, setProfOpen] = useState(false);
  const [profilesBusy, setProfilesBusy] = useState(false);
  const [profilesErr, setProfilesErr] = useState("");
  const [stats, setStats] = useState<any>(null);
  const [statsOpen, setStatsOpen] = useState(false);
  const [statsBusy, setStatsBusy] = useState(false);
  const [statsErr, setStatsErr] = useState("");
  const [busyKey, setBusyKey] = useState("");
  // ---------- 检查与维护 / 发布工具 ----------
  type DoctorState = "idle" | "loading" | "ok" | "unsupported" | "unauthorized" | "error";
  const [docState, setDocState] = useState<DoctorState>("idle");
  const [docErr, setDocErr] = useState("");
  const [docData, setDocData] = useState<any>(null);
  const [updState, setUpdState] = useState<"loading" | "ok" | "error">("loading");
  const [updData, setUpdData] = useState<any>(null);
  const [updBusy, setUpdBusy] = useState(false);
  const [updErr, setUpdErr] = useState("");
  const [diagBusy, setDiagBusy] = useState(false);
  const [backupState, setBackupState] = useState<
    "idle" | "starting" | "running" | "done" | "failed" | "error"
  >("idle");
  const [backupBusy, setBackupBusy] = useState(false);
  const [backupArchive, setBackupArchive] = useState("");
  const [backupExit, setBackupExit] = useState<number | null>(null);
  const [backupErr, setBackupErr] = useState("");
  const [restoreState, setRestoreState] = useState<
    "idle" | "uploading" | "running" | "done" | "failed" | "error"
  >("idle");
  const [restoreFile, setRestoreFile] = useState<File | null>(null);
  const [restoreName, setRestoreName] = useState("");
  const [restoreExit, setRestoreExit] = useState<number | null>(null);
  const [restoreErr, setRestoreErr] = useState("");
  const restoreInputRef = useRef<HTMLInputElement | null>(null);
  const [askConfirm, setAskConfirm] = useState<null | {
    kind: "device" | "logout" | "clean" | "profile" | "backup" | "restore";
    title: string;
    text: string;
    label: string;
    danger?: boolean;
    deviceId?: string;
    deviceName?: string;
    self?: boolean;
    profile?: string;
  }>(null);
  const pairSeq = useRef(0);
  const emptySeq = useRef(0);
  const minfoSeq = useRef(0);
  const auxSeq = useRef(0);
  const docSeq = useRef(0);
  const updSeq = useRef(0);
  const diagSeq = useRef(0);
  const backupSeq = useRef(0);
  const restoreSeq = useRef(0);

  const [notifyDone, setNotifyDone] = useState(() => {
    try {
      return localStorage.getItem("hermes.notifyDone") !== "0";
    } catch {
      return true;
    }
  });
  const [notifyAsk, setNotifyAsk] = useState(() => {
    try {
      return localStorage.getItem("hermes.notifyAsk") !== "0";
    } catch {
      return true;
    }
  });

  const loadPairing = async (base: string) => {
    const seq = ++pairSeq.current;
    setPairState("loading");
    setPairLoadErr("");
    try {
      const r = await apiFetch(base, "/hub/me");
      if (seq !== pairSeq.current) return;
      if (r.status === 401 || r.status === 403) {
        // 登录过期不能当成“直连（没有 Hub）”，否则会误导用户去重新配对
        setPairState("error");
        setPairLoadErr("登录已过期，请重新登录后重试");
        setPair(null);
        setDevices([]);
        return;
      }
      if (r.status >= 500) {
        setPairState("error");
        setPairLoadErr(`配对服务出错 ${r.status}`);
        return;
      }
      const ct = r.headers.get("content-type") || "";
      const isJson = ct.includes("json");
      // 只有 404 或非 JSON（例如旧版/纯静态页面返回 HTML）才视为没有配对服务
      if (r.status === 404 || !isJson) {
        setPairState("nohub");
        setPair(null);
        setDevices([]);
        return;
      }
      if (!r.ok) {
        setPairState("error");
        setPairLoadErr(`配对状态读取失败 ${r.status}，请重试`);
        return;
      }
      let j: any;
      try {
        j = await r.json();
      } catch {
        if (seq === pairSeq.current) {
          setPairState("error");
          setPairLoadErr("配对服务返回异常，请重试");
        }
        return;
      }
      if (seq !== pairSeq.current) return;
      if (j?.error) {
        setPairState("error");
        setPairLoadErr(String(j.error).slice(0, 120) || "配对状态读取失败，请重试");
        return;
      }
      setPairState("hub");
      setPair(j);
      if (j?.paired) {
        const rd = await apiFetch(base, "/hub/devices");
        if (seq !== pairSeq.current) return;
        if (rd.ok) {
          const jd = await rd.json();
          if (seq === pairSeq.current) setDevices(Array.isArray(jd?.devices) ? jd.devices : []);
        }
      } else {
        setDevices([]);
      }
    } catch {
      if (seq === pairSeq.current) {
        setPairState("error");
        setPairLoadErr("连不上电脑，配对状态未知");
      }
    }
  };

  const loadMe = async (base: string) => {
    try {
      const r = await apiFetch(base, "/api/auth/me");
      if (r.ok) setMe(await r.json());
    } catch {}
  };

  const loadEmpty = async (base: string, profile: string) => {
    const seq = ++emptySeq.current;
    setEmptyCount(null);
    setEmptyErr("");
    try {
      const r = await apiFetch(base, `/api/sessions/empty/count?profile=${encodeURIComponent(profile)}`);
      if (seq !== emptySeq.current) return;
      if (!r.ok) {
        setEmptyErr(`读取空会话失败 ${r.status}`);
        return;
      }
      const j = await r.json();
      if (seq !== emptySeq.current) return;
      if (typeof j?.count === "number") setEmptyCount(j.count);
      else setEmptyErr("空会话数量格式异常");
    } catch {
      if (seq === emptySeq.current) setEmptyErr("读取空会话失败：连不上");
    }
  };

  const loadModelInfo = async (base: string) => {
    const seq = ++minfoSeq.current;
    setMinfoBusy(true);
    setMinfoErr("");
    try {
      const r = await apiFetch(base, "/api/model/info");
      if (seq !== minfoSeq.current) return;
      if (!r.ok) {
        setMinfoErr(`读取模型信息失败 ${r.status}`);
        return;
      }
      const j = await r.json();
      if (seq !== minfoSeq.current) return;
      setMinfo(j);
    } catch {
      if (seq === minfoSeq.current) setMinfoErr("读取模型信息失败：连不上");
    } finally {
      if (seq === minfoSeq.current) setMinfoBusy(false);
    }
  };

  const loadModelAux = async (base: string) => {
    const seq = ++auxSeq.current;
    setMauxBusy(true);
    setMauxErr("");
    try {
      const r = await apiFetch(base, "/api/model/auxiliary");
      if (seq !== auxSeq.current) return;
      if (!r.ok) {
        setMauxErr(`读取辅助模型失败 ${r.status}`);
        return;
      }
      const j = await r.json();
      if (seq !== auxSeq.current) return;
      setMaux(Array.isArray(j?.tasks) ? j.tasks : []);
    } catch {
      if (seq === auxSeq.current) setMauxErr("读取辅助模型失败：连不上");
    } finally {
      if (seq === auxSeq.current) setMauxBusy(false);
    }
  };

  useEffect(() => {
    if (!srvUrl) return;
    setPairState("loading");
    setPairLoadErr("");
    setPair(null);
    setDevices([]);
    setMe(null);
    setEmptyCount(null);
    setEmptyErr("");
    setMinfo(null);
    setMinfoErr("");
    setMaux([]);
    setMauxErr("");
    setStats(null);
    setStatsErr("");
    setProfiles([]);
    setProfilesErr("");
    // 检查与维护：换电脑 / 换工作身份后重新开始
    docSeq.current++;
    updSeq.current++;
    diagSeq.current++;
    backupSeq.current++;
    restoreSeq.current++;
    setDocState("idle");
    setDocErr("");
    setDocData(null);
    setUpdData(null);
    setUpdState("loading");
    setUpdBusy(false);
    setUpdErr("");
    setDiagBusy(false);
    setBackupState("idle");
    setBackupBusy(false);
    setBackupArchive("");
    setBackupExit(null);
    setBackupErr("");
    setRestoreState("idle");
    setRestoreFile(null);
    setRestoreName("");
    setRestoreExit(null);
    setRestoreErr("");
    void loadModelOptions();
    void loadPairing(srvUrl);
    void loadMe(srvUrl);
    void loadEmpty(srvUrl, prof);
    void loadModelInfo(srvUrl);
    void loadModelAux(srvUrl);
    void loadUpdateCheck(srvUrl, false);
    return () => {
      pairSeq.current++;
      emptySeq.current++;
      minfoSeq.current++;
      auxSeq.current++;
      docSeq.current++;
      updSeq.current++;
      diagSeq.current++;
      backupSeq.current++;
      restoreSeq.current++;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [srvUrl, prof]);

  const doPair = async () => {
    if (!srv || pairBusy) return;
    const c = code.trim();
    if (!/^\d{6}$/.test(c)) {
      setPairErr("配对码是电脑上显示的 6 位数字");
      return;
    }
    setPairBusy(true);
    setPairErr("");
    try {
      const name = (devName.trim() || "我的手机").slice(0, 32);
      const r = await apiFetch(srv.url, "/hub/pair", {
        method: "POST",
        body: JSON.stringify({ code: c, name }),
      });
      const j = await r.json().catch(() => ({}));
      if (!r.ok) {
        setPairErr(
          r.status === 429 ? j.detail || "错太多次了，10 分钟后再试" : j.detail || "配对失败 " + r.status
        );
        return;
      }
      try {
        localStorage.setItem("hermes.deviceName", name);
      } catch {}
      setCode("");
      setPair({ paired: true, device: j.device || null });
      await loadPairing(srv.url);
      toastMsg("配对成功");
    } catch {
      setPairErr("连不上，检查电脑是否在线");
    } finally {
      setPairBusy(false);
    }
  };

  const removeDevice = async (id: string, name?: string, self = false) => {
    if (!srv || !id) return;
    try {
      const r = await apiFetch(srv.url, "/hub/devices/" + encodeURIComponent(id), { method: "DELETE" });
      if (!r.ok) {
        let detail = "";
        try {
          detail = (await r.json())?.detail || "";
        } catch {}
        toastMsg(typeof detail === "string" && detail ? detail : `解除失败 ${r.status}`);
        return;
      }
      setDevices((ds) => ds.filter((d) => (d.id || d) !== id));
      if (pair?.device?.id === id) setPair({ paired: false, device: null });
      toastMsg(self ? "已解除本机配对" : "已移除设备");
    } catch {
      toastMsg("解除失败：连不上");
    }
  };

  const askRemoveDevice = (id: string, name?: string, self = false) => {
    if (!id) return;
    setAskConfirm({
      kind: "device",
      title: self ? "解除本机配对？" : "移除设备？",
      text: self
        ? "解除后这台手机要重新配对才能连电脑。"
        : `移除设备「${name || id}」？它之后需要重新配对才能连这台电脑。`,
      label: self ? "解除配对" : "移除",
      danger: true,
      deviceId: id,
      deviceName: name,
      self,
    });
  };

  const doLogout = async () => {
    if (!srv) return;
    // 安全优先：确认退出即清本机用户内容缓存；区分「本机已清」和「网关也退出了」
    clearUserCaches();
    let gatewayOut = false;
    try {
      const r = await apiFetch(srv.url, "/auth/logout", { method: "POST" });
      gatewayOut = r.ok;
    } catch {}
    clearUserCaches();
    if (!gatewayOut) {
      try {
        sessionStorage.setItem("hermes.logoutPending", "1");
      } catch {}
    }
    location.href = "/hub/login?next=/";
  };

  const doCleanEmpty = async () => {
    if (!srv || emptyBusy) return;
    const n = emptyCount ?? 0;
    if (!n) return;
    setEmptyBusy(true);
    try {
      const r = await apiFetch(srv.url, `/api/sessions/empty?profile=${encodeURIComponent(prof)}`, {
        method: "DELETE",
      });
      const j = await r.json().catch(() => ({}));
      if (!r.ok) {
        const d = typeof j?.detail === "string" ? j.detail : "";
        toastMsg(`清理失败 ${r.status} ${d}`.slice(0, 90));
        return;
      }
      const del = typeof j?.deleted === "number" ? j.deleted : n;
      toastMsg(`已清理 ${del} 个空会话`);
      setEmptyCount(0);
      void loadSessions();
    } catch {
      toastMsg("清理失败：连不上");
    } finally {
      setEmptyBusy(false);
    }
  };

  const openStats = async () => {
    if (!srv) return;
    setStatsOpen(true);
    setStats(null);
    setStatsErr("");
    setStatsBusy(true);
    try {
      const r = await apiFetch(srv.url, "/api/sessions/stats");
      if (!r.ok) {
        setStatsErr(`读取统计失败 ${r.status}`);
        return;
      }
      setStats(await r.json());
    } catch {
      setStatsErr("读取统计失败：连不上");
    } finally {
      setStatsBusy(false);
    }
  };

  const loadProfiles = async () => {
    if (!srv) return;
    setProfilesBusy(true);
    setProfilesErr("");
    try {
      const r = await apiFetch(srv.url, "/api/profiles");
      if (!r.ok) {
        setProfiles([]);
        setProfilesErr(`读取 Profile 失败 ${r.status}`);
        return;
      }
      const j = await r.json();
      setProfiles(Array.isArray(j?.profiles) ? j.profiles : []);
    } catch {
      setProfiles([]);
      setProfilesErr("读取 Profile 失败：连不上");
    } finally {
      setProfilesBusy(false);
    }
  };

  const openProfiles = () => {
    if (!srv) return;
    setProfOpen(true);
    setProfiles([]);
    void loadProfiles();
  };

  const switchProfile = (p: string) => {
    if (!srv) return;
    if (p === prof) {
      setProfOpen(false);
      return;
    }
    setAskConfirm({
      kind: "profile",
      title: "切换工作身份？",
      text: `切换到「${p}」会重新加载并重连这台电脑。`,
      label: "切换",
      profile: p,
    });
  };

  const doSwitchProfile = (p: string) => {
    if (!srv) return;
    useStore.getState().upsertServer({ ...srv, profile: p });
    setApiProfile(p);
    location.reload();
  };

  const runBusy = async (key: string, fn: () => Promise<any>) => {
    if (busyKey) return;
    setBusyKey(key);
    try {
      await fn();
    } catch (e: any) {
      toastMsg(e?.message || "操作失败");
    } finally {
      setBusyKey("");
    }
  };

  // ---------- 检查与维护 / 发布工具 ----------

  const runDoctor = async (base: string) => {
    if (!base) return;
    const seq = ++docSeq.current;
    setDocState("loading");
    setDocErr("");
    try {
      const res = await fetchHubDoctor(base);
      if (seq !== docSeq.current) return;
      if (res.kind === "ok") {
        setDocData(res.data);
        setDocState("ok");
        return;
      }
      setDocData(null);
      if (res.kind === "unsupported") {
        setDocState("unsupported");
        return;
      }
      if (res.kind === "unauthorized") {
        setDocErr(res.detail || "需要已配对设备或重新登录后再试");
        setDocState("unauthorized");
        return;
      }
      setDocErr(
        res.status === 500 ? "体检服务出错 500" : res.status ? `体检失败 ${res.status}` : "体检失败：连不上电脑"
      );
      setDocState("error");
    } catch {
      if (seq === docSeq.current) {
        setDocErr("体检失败：连不上电脑");
        setDocState("error");
      }
    }
  };

  const loadUpdateCheck = async (base: string, force = false) => {
    if (!base) {
      setUpdData(null);
      setUpdErr("连不上电脑");
      setUpdState("error");
      setUpdBusy(false);
      return;
    }
    const seq = ++updSeq.current;
    setUpdBusy(true);
    setUpdState("loading");
    setUpdErr("");
    try {
      const res = await fetchUpdateCheck(base, force);
      if (seq !== updSeq.current) return;
      if (res.kind === "timeout") {
        setUpdData(null);
        setUpdErr("检查更新超时，请稍后重试");
        setUpdState("error");
        return;
      }
      if (res.kind !== "ok") {
        setUpdData(null);
        setUpdErr(res.status ? `检查更新失败 ${res.status}` : "检查更新失败：连不上电脑");
        setUpdState("error");
        return;
      }
      setUpdData(res.data);
      setUpdState("ok");
    } catch {
      if (seq === updSeq.current) {
        setUpdData(null);
        setUpdErr("检查更新失败，请稍后重试");
        setUpdState("error");
      }
    } finally {
      if (seq === updSeq.current) setUpdBusy(false);
    }
  };

  const exportDiagnostics = async () => {
    if (!srvUrl || diagBusy) return;
    const seq = ++diagSeq.current;
    setDiagBusy(true);
    try {
      const res = await fetchHubDiagnostics(srvUrl);
      if (seq !== diagSeq.current) return;
      if (res.kind === "unsupported") {
        toastMsg("当前服务不支持导出诊断");
        return;
      }
      if (res.kind === "unauthorized") {
        toastMsg("登录已过期，请重新登录后重试");
        return;
      }
      if (res.kind !== "ok") {
        toastMsg(res.status ? `导出失败 ${res.status}` : "导出失败：连不上电脑");
        return;
      }
      const outcome = saveExportText(diagFileName(), "application/json;charset=utf-8", res.text);
      if (outcome === "native") return; // saveTextFile 已提示「已保存到手机」
      if (outcome === "blob") {
        toastMsg("诊断文件已开始下载");
        return;
      }
      toastMsg("导出失败，请重试");
    } catch {
      if (seq === diagSeq.current) toastMsg("导出失败：连不上电脑");
    } finally {
      if (seq === diagSeq.current) setDiagBusy(false);
    }
  };

  const pollBackup = async (base: string, seq: number) => {
    for (let i = 0; i < 20; i++) {
      await new Promise((r) => setTimeout(r, 1500));
      if (seq !== backupSeq.current) return;
      const st = await fetchOpsActionStatus(base, "backup");
      if (seq !== backupSeq.current || !st) return;
      if (st.running) continue;
      if (st.exit_code === null) return; // 状态不明时不冒报成功 / 失败
      setBackupExit(st.exit_code);
      if (st.exit_code === 0) {
        setBackupState("done");
        toastMsg("备份完成");
      } else {
        setBackupState("failed");
        toastMsg("备份失败");
      }
      return;
    }
  };

  const doBackup = async () => {
    if (!srvUrl || backupBusy) return;
    const seq = ++backupSeq.current;
    setBackupBusy(true);
    setBackupState("starting");
    setBackupArchive("");
    setBackupExit(null);
    setBackupErr("");
    try {
      const res = await startOpsBackup(srvUrl);
      if (seq !== backupSeq.current) return;
      if (res.kind !== "ok") {
        const detail =
          res.detail ||
          (res.status === 401 || res.status === 403
            ? "登录已过期或没有权限"
            : res.status
              ? `服务返回 ${res.status}`
              : "连不上电脑");
        setBackupErr(detail);
        setBackupState("error");
        toastMsg("创建备份失败");
        return;
      }
      setBackupArchive(baseName(res.data?.archive));
      setBackupState("running");
      toastMsg("已开始创建备份");
      void pollBackup(srvUrl, seq);
    } catch {
      if (seq === backupSeq.current) {
        setBackupErr("连不上电脑");
        setBackupState("error");
        toastMsg("创建备份失败");
      }
    } finally {
      if (seq === backupSeq.current) setBackupBusy(false);
    }
  };

  const pollRestore = async (base: string, seq: number, actionId?: string) => {
    for (let i = 0; i < 150; i++) {
      await new Promise((r) => setTimeout(r, 2000));
      if (seq !== restoreSeq.current) return;
      const st = await fetchOpsActionStatus(base, "import", actionId);
      if (seq !== restoreSeq.current) return;
      if (!st) continue;
      if (st.running) continue;
      if (st.exit_code === null) continue; // 状态未落盘时继续等，不冒报
      setRestoreExit(st.exit_code);
      if (st.exit_code === 0) {
        setRestoreState("done");
        toastMsg("恢复完成，请刷新或重新连接电脑");
      } else {
        setRestoreState("failed");
        toastMsg("恢复失败");
      }
      return;
    }
    if (seq === restoreSeq.current) {
      setRestoreState("error");
      setRestoreErr("恢复长时间未完成，请到电脑端查看任务状态");
      toastMsg("恢复状态未知");
    }
  };

  const onRestoreFile = (f: File | null) => {
    if (!f) return;
    if (!/\.zip$/i.test(f.name)) {
      toastMsg("请选择 .zip 备份包");
      return;
    }
    setRestoreFile(f);
    setRestoreName(f.name.slice(0, 80));
    setRestoreExit(null);
    setRestoreErr("");
    setAskConfirm({
      kind: "restore",
      title: "恢复备份？",
      text: `将用「${f.name}」覆盖电脑上的 Hermes 数据（会话、配置、技能等），恢复期间电脑端可能短暂不可用，且无法撤销。`,
      label: "覆盖并恢复",
      danger: true,
    });
  };

  const doRestore = async () => {
    if (!srvUrl || !restoreFile || restoreState === "uploading" || restoreState === "running") return;
    const seq = ++restoreSeq.current;
    setRestoreState("uploading");
    setRestoreErr("");
    setRestoreExit(null);
    try {
      const res = await uploadOpsImport(srvUrl, restoreFile);
      if (seq !== restoreSeq.current) return;
      if (res.kind !== "ok") {
        const detail =
          res.detail ||
          (res.status === 401 || res.status === 403
            ? "登录已过期或没有权限"
            : res.status
              ? `服务返回 ${res.status}`
              : "连不上电脑");
        setRestoreErr(detail);
        setRestoreState("error");
        toastMsg("恢复失败");
        return;
      }
      setRestoreState("running");
      toastMsg("备份已上传，开始恢复");
      void pollRestore(srvUrl, seq, res.data?.action_id);
    } catch {
      if (seq === restoreSeq.current) {
        setRestoreErr("连不上电脑");
        setRestoreState("error");
        toastMsg("恢复失败");
      }
    }
  };

  const curModel = (usage?.usage || usage || {}).model || "";
  const sessionMeta = sessions.find((x: any) => x.id === sessionId);
  const providers: any[] = Array.isArray(modelOptions?.providers) ? modelOptions.providers : [];
  const meLabel = me ? me.display_name || me.user_id || me.email || me.name || "已登录" : "—";
  const paired = !!pair?.paired;
  const bySource: Record<string, number> = stats?.by_source || {};
  const pairCountLabel =
    pairState === "loading"
      ? "读取中…"
      : pairState === "error"
        ? "读取失败"
        : pairState === "nohub"
          ? "直连"
          : paired
            ? "已配对"
            : "未配对";

  // ---------- 检查与维护 / 发布工具：展示文案 ----------
  const docInfo = docData || {};
  const docPolicy = docInfo.policy || {};
  const docHealth = docInfo.data || {};
  const docDesc =
    docState === "loading"
      ? "正在检查 Hub…"
      : docState === "ok"
        ? `Hub ${docInfo.hub_version ? "v" + docInfo.hub_version : "版本未知"} · ${
            docInfo.upstream_ok ? "上游网关正常" : "上游网关未连通"
          }`
        : docState === "unsupported"
          ? "当前服务不支持体检"
          : docState === "unauthorized"
            ? docErr || "需要已配对设备或重新登录后再试"
            : docState === "error"
              ? docErr || "体检失败，请重试"
              : "检查 Hub 服务、策略模式与数据目录";

  const updLoading = updBusy || updState === "loading";
  let updDesc = "未获取到更新信息";
  if (updLoading) updDesc = "检查中…";
  else if (updState === "ok" && updData) {
    const u = updData;
    const cur = u.current_version ? `当前 ${u.current_version}` : "";
    if (u.update_available) {
      const behindTxt =
        typeof u.behind === "number"
          ? u.behind > 0
            ? `落后 ${u.behind} 个提交`
            : u.behind < 0
              ? "落后数量未知"
              : ""
          : "";
      updDesc = [
        cur,
        "有新版本可用",
        behindTxt,
        zhBackendMessage(u.message), // 英文 message 不直接展示，后端中文提示才保留
        u.can_apply ? "请在电脑端更新（手机端不会自动更新）" : "",
      ]
        .filter(Boolean)
        .join(" · ");
    } else {
      const msgZh = updateMessageSummary(u.message) || "未发现可用更新";
      updDesc = [cur, msgZh].filter(Boolean).join(" · ");
    }
  } else if (updState === "error") {
    updDesc = updErr || "检查更新失败，请稍后重试";
  }

  const backupDesc =
    backupState === "starting"
      ? "正在请求创建备份…"
      : backupState === "running"
        ? `备份进行中…${backupArchive ? ` · ${backupArchive}` : ""}`
        : backupState === "done"
          ? `备份已完成${backupArchive ? ` · ${backupArchive}` : ""}`
          : backupState === "failed"
            ? `备份失败${backupExit !== null ? `（退出码 ${backupExit}）` : ""}${
                backupArchive ? ` · ${backupArchive}` : ""
              }`
            : backupState === "error"
              ? `创建备份失败：${backupErr || "未知错误"}`
              : "在电脑上生成备份包，不会覆盖现有数据";
  const restoreDesc =
    restoreState === "uploading"
      ? `正在上传备份包…${restoreName ? ` · ${restoreName}` : ""}`
      : restoreState === "running"
        ? `恢复进行中…${restoreName ? ` · ${restoreName}` : ""}`
        : restoreState === "done"
          ? `恢复已完成${restoreName ? ` · ${restoreName}` : ""}`
          : restoreState === "failed"
            ? `恢复失败${restoreExit !== null ? `（退出码 ${restoreExit}）` : ""}${
                restoreName ? ` · ${restoreName}` : ""
              }`
            : restoreState === "error"
              ? `恢复失败：${restoreErr || "未知错误"}`
              : "从手机选择 Hermes 备份 zip 上传到电脑；会覆盖当前数据，恢复期间电脑端可能短暂不可用";

  return (
    <SubPage className="n-more-settings" title="更多设置" sub={srv ? `${srv.name || srv.url} · ${statusLabel(status)}` : "还没连接电脑"}>
      <AnimatePresence initial={false}>
        {storeError && (
          <motion.div key="more-store-err" className="n-banner n-banner-warn n-more-banner" role="alert" {...risePresence(prefs)}>
            <Icon name="alert" size={16} />
            <span style={{ flex: 1, minWidth: 0 }}>{storeError}</span>
            <button type="button" className="n-mini" onClick={() => setError("")}>
              知道了
            </button>
          </motion.div>
        )}
      </AnimatePresence>
      {/* ---------- 这台手机 ---------- */}
      <div className="n-group-title">
        <span>这台手机</span>
        <span className="n-group-count">{pairCountLabel}</span>
      </div>
      <div className="n-card">
        {pairState === "loading" && (
          <div className="n-wrow n-wrow-static">
            <span className="n-wrow-ic"><Icon name="lock" size={20} /></span>
            <span className="n-wrow-meta"><span className="n-wrow-desc">正在读取配对状态…</span></span>
          </div>
        )}
        {pairState === "error" && (
          <div className="n-wrow n-wrow-static">
            <span className="n-wrow-ic"><Icon name="alert" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">读取配对状态失败</span>
              <span className="n-wrow-desc">{pairLoadErr || "连不上电脑"}</span>
            </span>
            <button type="button" className="n-mini" onClick={() => void loadPairing(srvUrl)}>
              重试
            </button>
          </div>
        )}
        {pairState === "nohub" && (
          <div className="n-wrow n-wrow-static">
            <span className="n-wrow-ic"><Icon name="info" size={20} /></span>
            <span className="n-wrow-meta">
              <span className="n-wrow-title">配对服务不可用</span>
              <span className="n-wrow-desc">当前地址没走 AgentHub Hub（或 Hub 版本较旧），设备配对只能在 Hub 地址下管理。</span>
            </span>
          </div>
        )}
        {pairState === "hub" && paired && (
          <>
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="check" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">本机已配对</span>
                <span className="n-wrow-desc">{pair.device?.name || "已配对"}</span>
              </span>
              <span className="n-pill good">已配对</span>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="computer" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">管理其他设备</span>
                <span className="n-wrow-desc">手机只能解除本机配对；其他已配设备请到电脑上处理</span>
              </span>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="lock" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">解除本机配对</span>
                <span className="n-wrow-desc">解除后这台手机要重新输入配对码</span>
              </span>
              <button
                type="button"
                className="n-mini n-mini-danger"
                onClick={() => pair?.device?.id && askRemoveDevice(pair.device.id, pair.device?.name, true)}
              >
                解除
              </button>
            </div>
          </>
        )}
        {pairState === "hub" && pair && !paired && (
          <div className="n-pair-fields">
            <label className="n-field">
              <span className="n-field-label">6 位配对码</span>
              <input
                className="n-input"
                inputMode="numeric"
                autoComplete="one-time-code"
                maxLength={6}
                placeholder="电脑上显示的 6 位数字"
                value={code}
                onChange={(e) => setCode(e.target.value.replace(/\D/g, "").slice(0, 6))}
              />
            </label>
            <label className="n-field">
              <span className="n-field-label">这台手机的名字</span>
              <input
                className="n-input"
                maxLength={32}
                placeholder="例如：我的手机（可空）"
                value={devName}
                onChange={(e) => setDevName(e.target.value)}
              />
            </label>
            {pairErr && <div className="n-form-err" role="alert">{pairErr}</div>}
            <Btn variant="primary" block busy={pairBusy} disabled={!/^\d{6}$/.test(code)} onClick={doPair}>
              配对这台设备
            </Btn>
            <p className="n-note">
              配对码在电脑启动 Hub 时显示；在电脑上执行 <code>python -m hermes_hub pair --new</code> 可换新码（10 分钟内有效、用一次作废）。
            </p>
          </div>
        )}
      </div>

      {/* ---------- 账号 ---------- */}
      <div className="n-group-title"><span>账号</span></div>
      <div className="n-card">
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="lock" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">登录用户</span>
            <span className="n-wrow-desc">{meLabel}</span>
          </span>
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="alert" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">退出登录</span>
            <span className="n-wrow-desc">下次打开要重新输入账号密码；设备配对保留</span>
          </span>
          <button
            type="button"
            className="n-mini n-mini-danger"
            onClick={() =>
              setAskConfirm({
                kind: "logout",
                title: "退出登录？",
                text: "下次打开要重新输入账号密码；设备配对会保留。",
                label: "退出登录",
                danger: true,
              })
            }
          >
            退出
          </button>
        </div>
      </div>

      {/* ---------- 电脑与工作身份 ---------- */}
      <div className="n-group-title"><span>电脑与工作身份</span></div>
      <div className="n-card">
        <button type="button" className="n-wrow" onClick={() => openSub("servers", "settings")}>
          <span className="n-wrow-ic"><Icon name="computer" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">管理电脑</span>
            <span className="n-wrow-desc">{srv?.name || "未连接"} · {srv?.url || "添加一台电脑"}</span>
          </span>
          <Icon name="right" size={17} />
        </button>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="spark" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">工作身份 Profile</span>
            <span className="n-wrow-desc">当前 {prof} · 切换后重新连接</span>
          </span>
          <button type="button" className="n-mini" onClick={openProfiles}>
            切换
          </button>
        </div>
      </div>

      {/* ---------- 当前会话 ---------- */}
      {sessionId && (
        <>
          <div className="n-group-title">
            <span>当前会话</span>
            <span className="n-head-sub">{curModel || "—"}</span>
          </div>
          <div className="n-card">
            <div className="n-wrow n-wrow-static n-select-row">
              <span className="n-wrow-ic"><Icon name="spark" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">会话模型</span>
                <span className="n-wrow-desc">{curModel || "跟随电脑默认"}</span>
              </span>
              <select
                className="n-select"
                value=""
                aria-label="切换会话模型"
                disabled={busyKey === "model" || providers.length === 0}
                onChange={async (e) => {
                  const v = e.target.value;
                  if (!v) return;
                  const i = v.indexOf("|");
                  const model = v.slice(i + 1);
                  const provider = v.slice(0, i);
                  await runBusy("model", async () => {
                    await setSessionModel(model, provider);
                    toastMsg("已切换模型");
                  });
                }}
              >
                <option value="">切换模型…</option>
                {providers.map((p: any) => (
                  <optgroup key={p.slug || p.name} label={p.name || p.slug}>
                    {(p.models || []).map((m: any) => {
                      const mm = typeof m === "string" ? m : m?.id || m?.model || JSON.stringify(m);
                      return (
                        <option key={(p.slug || "") + "|" + mm} value={(p.slug || "") + "|" + mm}>
                          {mm}
                        </option>
                      );
                    })}
                  </optgroup>
                ))}
              </select>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static n-select-row">
              <span className="n-wrow-ic"><Icon name="spark" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">思考强度</span>
                <span className="n-wrow-desc">只影响当前会话</span>
              </span>
              <select
                className="n-select"
                value=""
                aria-label="思考强度"
                disabled={busyKey === "reason"}
                onChange={async (e) => {
                  const v = e.target.value;
                  if (!v) return;
                  await runBusy("reason", async () => {
                    await setReasoning(v);
                    toastMsg("已更新思考强度");
                  });
                }}
              >
                <option value="">选择…</option>
                <option value="off">off（关）</option>
                <option value="low">low</option>
                <option value="medium">medium</option>
                <option value="high">high</option>
              </select>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="clock" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">上下文压缩</span>
                <span className="n-wrow-desc">把较早的对话压缩成摘要，保留当前工作</span>
              </span>
              <button
                type="button"
                className="n-mini"
                disabled={busyKey === "compress"}
                onClick={() =>
                  runBusy("compress", async () => {
                    await compressSession();
                  })
                }
              >
                {busyKey === "compress" ? "压缩中…" : "压缩"}
              </button>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="pin" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">置顶当前会话</span>
                <span className="n-wrow-desc">{sessionMeta?.pinned ? "已置顶" : "置顶后排在会话列表前面"}</span>
              </span>
              <Switch
                on={!!sessionMeta?.pinned}
                label="置顶当前会话"
                onClick={() =>
                  runBusy("pin", async () => {
                    await pinSession(sessionId, !sessionMeta?.pinned);
                  })
                }
              />
            </div>
          </div>
        </>
      )}

      {/* ---------- 本机模型 ---------- */}
      <div className="n-group-title"><span>本机模型</span></div>
      <div className="n-card">
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name={minfoErr && !minfo ? "alert" : "spark"} size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">当前模型</span>
            <span className="n-wrow-desc n-break">
              {minfo
                ? `${minfo.model || "—"} · ${minfo.provider || "—"}`
                : minfoErr
                  ? minfoErr
                  : "读取中…"}
            </span>
          </span>
          {minfoErr && !minfo && (
            <button type="button" className="n-mini" onClick={() => void loadModelInfo(srvUrl)} disabled={minfoBusy}>
              {minfoBusy ? "重试中…" : "重试"}
            </button>
          )}
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="info" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">上下文窗口</span>
            <span className="n-wrow-desc">
              {minfo ? fmtTokens(minfo.effective_context_length) : minfoErr ? "读取失败" : "读取中…"}
            </span>
          </span>
          <span className="n-tag n-tag-plain">{minfo ? capsLabel(minfo.capabilities) : minfoErr ? "—" : "…"}</span>
        </div>
        <div className="n-card-sep" />
        <button type="button" className="n-wrow" onClick={() => setMinfoOpen(true)}>
          <span className="n-wrow-ic"><Icon name="file" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">模型详情与辅助模型</span>
            <span className="n-wrow-desc">能力、上下文、看图 / 审批等辅助模型</span>
          </span>
          <Icon name="right" size={17} />
        </button>
      </div>

      {/* ---------- 通知 ---------- */}
      <div className="n-group-title"><span>通知与提醒</span></div>
      <div className="n-card">
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="bell" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">回复完成时提醒</span>
            <span className="n-wrow-desc">切到后台时，AgentHub 回复完会通知</span>
          </span>
          <Switch
            on={notifyDone}
            label="回复完成时提醒"
            onClick={() => {
              const v = !notifyDone;
              setNotifyDone(v);
              try {
                localStorage.setItem("hermes.notifyDone", v ? "1" : "0");
              } catch {}
              if (v) askNotifyPermission();
            }}
          />
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="bell" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">需要批准 / 提问时提醒</span>
            <span className="n-wrow-desc">有审批或提问卡时提醒，点通知可回到会话</span>
          </span>
          <Switch
            on={notifyAsk}
            label="需要批准或提问时提醒"
            onClick={() => {
              const v = !notifyAsk;
              setNotifyAsk(v);
              try {
                localStorage.setItem("hermes.notifyAsk", v ? "1" : "0");
              } catch {}
              if (v) askNotifyPermission();
            }}
          />
        </div>
      </div>

      {/* ---------- 本机数据 ---------- */}
      <div className="n-group-title"><span>本机数据</span></div>
      <div className="n-card">
        <button type="button" className="n-wrow" onClick={() => openSub("files", "settings")}>
          <span className="n-wrow-ic"><Icon name="folder" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">文件</span>
            <span className="n-wrow-desc">只读浏览电脑上的文件</span>
          </span>
          <Icon name="right" size={17} />
        </button>
        <div className="n-card-sep" />
        <button type="button" className="n-wrow" onClick={() => openSub("skills", "settings")}>
          <span className="n-wrow-ic"><Icon name="spark" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">技能库</span>
            <span className="n-wrow-desc">查看已装技能与能力</span>
          </span>
          <Icon name="right" size={17} />
        </button>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="chat" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">会话与消息统计</span>
            <span className="n-wrow-desc">总量、归档、按来源</span>
          </span>
          <button type="button" className="n-mini" disabled={statsBusy} onClick={openStats}>
            {statsBusy ? "读取中…" : "查看"}
          </button>
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name={emptyErr ? "alert" : "trash"} size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">空会话</span>
            <span className="n-wrow-desc">
              {emptyErr
                ? emptyErr
                : emptyCount === null
                  ? "读取中…"
                  : emptyCount === 0
                    ? "没有空会话"
                    : `有 ${emptyCount} 个空会话可清理`}
            </span>
          </span>
          {emptyErr ? (
            <button type="button" className="n-mini" onClick={() => void loadEmpty(srvUrl, prof)}>
              重试
            </button>
          ) : (
            <button
              type="button"
              className="n-mini n-mini-danger"
              disabled={emptyBusy || !emptyCount}
              onClick={() =>
                setAskConfirm({
                  kind: "clean",
                  title: "清理空会话？",
                  text: `将删除 ${emptyCount} 个空会话，删除后无法恢复。`,
                  label: "清理",
                  danger: true,
                })
              }
            >
              {emptyBusy ? "清理中…" : emptyCount ? "清理" : "无"}
            </button>
          )}
        </div>
      </div>

      {/* ---------- 检查与维护 / 发布工具 ---------- */}
      <div className="n-group-title">
        <span>检查与维护</span>
        <span className="n-head-sub">发布工具</span>
      </div>
      <div className="n-card">
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic">
            <Icon
              name={docState === "error" || docState === "unauthorized" ? "alert" : docState === "ok" ? "check" : "info"}
              size={20}
            />
          </span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">一键检查</span>
            <span className="n-wrow-desc n-break">{docDesc}</span>
          </span>
          <button
            type="button"
            className="n-mini"
            disabled={docState === "loading" || !srvUrl}
            onClick={() => void runDoctor(srvUrl)}
          >
            {docState === "loading"
              ? "检查中…"
              : docState === "error" || docState === "unauthorized"
                ? "重试"
                : "检查"}
          </button>
        </div>
        {docState === "ok" && docData && (
          <>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="computer" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">Hub 与网关</span>
                <span className="n-wrow-desc n-break">
                  Hub {docInfo.hub_version ? "v" + docInfo.hub_version : "版本未知"} · 网关{" "}
                  {docInfo.gateway_version ? "v" + docInfo.gateway_version : "未获取到"}
                </span>
              </span>
              <span className={"n-pill " + (docInfo.upstream_ok ? "good" : "warn")}>
                {docInfo.upstream_ok ? "上游正常" : "上游异常"}
              </span>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="lock" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">策略模式</span>
                <span className="n-wrow-desc n-break">
                  RPC {docPolicy.rpc || "—"} · 路由 {docPolicy.route || "—"}
                </span>
              </span>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="grid" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">已配对设备</span>
                <span className="n-wrow-desc">
                  {typeof docInfo.devices_count === "number" ? `${docInfo.devices_count} 台` : "—"}
                </span>
              </span>
            </div>
            <div className="n-card-sep" />
            <div className="n-wrow n-wrow-static">
              <span className="n-wrow-ic"><Icon name="folder" size={20} /></span>
              <span className="n-wrow-meta">
                <span className="n-wrow-title">数据目录</span>
                <span className="n-wrow-desc n-break">
                  {docHealth.writable
                    ? `可写${
                        typeof docHealth.disk_free_mb === "number" ? ` · 剩余 ${docHealth.disk_free_mb} MB` : ""
                      }`
                    : "不可写，请检查电脑磁盘权限"}
                </span>
              </span>
              <span className={"n-pill " + (docHealth.writable ? "good" : "warn")}>
                {docHealth.writable ? "可写" : "不可写"}
              </span>
            </div>
          </>
        )}
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic">
            <Icon name={updState === "ok" && updData?.update_available ? "spark" : "refresh"} size={20} />
          </span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">更新检查</span>
            <span className="n-wrow-desc n-break">{updDesc}</span>
          </span>
          <button
            type="button"
            className="n-mini"
            disabled={updLoading || !srvUrl}
            onClick={() => void loadUpdateCheck(srvUrl, true)}
          >
            {updLoading ? "检查中…" : "检查更新"}
          </button>
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="export" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">导出诊断</span>
            <span className="n-wrow-desc n-break">生成脱敏诊断 JSON 并保存到手机（不含密钥 / 路径）</span>
          </span>
          <button
            type="button"
            className="n-mini"
            disabled={diagBusy || !srvUrl}
            onClick={() => void exportDiagnostics()}
          >
            {diagBusy ? "导出中…" : "导出"}
          </button>
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic">
            <Icon name={backupState === "error" || backupState === "failed" ? "alert" : "file"} size={20} />
          </span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">创建备份</span>
            <span className="n-wrow-desc n-break">{backupDesc}</span>
          </span>
          <button
            type="button"
            className="n-mini"
            disabled={
              backupBusy || backupState === "starting" || backupState === "running" || !srvUrl
            }
            onClick={() =>
              setAskConfirm({
                kind: "backup",
                title: "创建备份？",
                text: "会在电脑上生成一份 Hermes 备份包（只创建备份，不会恢复或覆盖现有数据）。",
                label: "创建备份",
              })
            }
          >
            {backupBusy || backupState === "starting" || backupState === "running" ? "备份中…" : "创建"}
          </button>
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic">
            <Icon name={restoreState === "error" || restoreState === "failed" ? "alert" : "file"} size={20} />
          </span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">恢复备份</span>
            <span className="n-wrow-desc n-break">{restoreDesc}</span>
          </span>
          <input
            ref={restoreInputRef}
            type="file"
            accept=".zip,application/zip"
            style={{ display: "none" }}
            onChange={(e) => {
              const f = e.target.files?.[0] || null;
              e.currentTarget.value = "";
              onRestoreFile(f);
            }}
          />
          <button
            type="button"
            className="n-mini"
            disabled={
              restoreState === "uploading" || restoreState === "running" || !srvUrl
            }
            onClick={() => restoreInputRef.current?.click()}
          >
            {restoreState === "uploading"
              ? "上传中…"
              : restoreState === "running"
                ? "恢复中…"
                : "选择备份"}
          </button>
        </div>
      </div>

      {/* ---------- 关于 ---------- */}
      <div className="n-group-title"><span>关于</span></div>
      <div className="n-card">
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="info" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">AgentHub</span>
            <span className="n-wrow-desc">版本 v{APP_VERSION} · 新界面</span>
          </span>
        </div>
        <div className="n-card-sep" />
        <div className="n-wrow n-wrow-static">
          <span className="n-wrow-ic"><Icon name="settings" size={20} /></span>
          <span className="n-wrow-meta">
            <span className="n-wrow-title">连接方式</span>
            <span className="n-wrow-desc">gateway Webapp · 同源托管 / WebSocket</span>
          </span>
        </div>
      </div>
      <div className="n-foot-note">
        AgentHub · {prof} Profile{srv?.name ? ` · ${srv.name}` : ""}
      </div>

      {/* ---------- 模型详情 ---------- */}
      <Sheet open={minfoOpen} onClose={() => setMinfoOpen(false)} title="模型信息">
        {minfoBusy && !minfo && <div className="n-note">读取中…</div>}
        {minfoErr && !minfo && (
          <>
            <div className="n-form-err">{minfoErr}</div>
            <div className="n-form-actions">
              <Btn variant="secondary" block onClick={() => void loadModelInfo(srvUrl)} disabled={minfoBusy}>
                {minfoBusy ? "重试中…" : "重试"}
              </Btn>
            </div>
          </>
        )}
        {minfo && (
          <div className="n-kv-list">
            <div className="n-kv"><span>模型</span><b>{minfo?.model || "—"}</b></div>
            <div className="n-kv"><span>提供方</span><b>{minfo?.provider || "—"}</b></div>
            <div className="n-kv"><span>上下文窗口</span><b>{fmtTokens(minfo?.effective_context_length)}</b></div>
            <div className="n-kv"><span>最大输出</span><b>{fmtTokens(minfo?.capabilities?.max_output_tokens)}</b></div>
            <div className="n-kv"><span>模型族</span><b>{minfo?.capabilities?.model_family || "—"}</b></div>
            <div className="n-kv"><span>能力</span><b>{capsLabel(minfo?.capabilities)}</b></div>
            <div className="n-kv"><span>自动识别窗口</span><b>{fmtTokens(minfo?.auto_context_length)}</b></div>
            <div className="n-kv"><span>配置覆盖窗口</span><b>{minfo?.config_context_length ? fmtTokens(minfo.config_context_length) : "未设置"}</b></div>
          </div>
        )}
        <div className="n-sheet-sub2">辅助模型</div>
        {mauxBusy && maux.length === 0 && <div className="n-note">读取中…</div>}
        {mauxErr && (
          <div className="n-note">
            {mauxErr}
            <button type="button" className="n-mini" onClick={() => void loadModelAux(srvUrl)} disabled={mauxBusy}>
              {mauxBusy ? "重试中…" : "重试"}
            </button>
          </div>
        )}
        {!mauxBusy && !mauxErr && maux.length === 0 && <div className="n-note">没有辅助模型配置</div>}
        {maux.map((t: any, i: number) => (
          <div className="n-kv" key={(t.task || i) + ""}>
            <span>{AUX_NAMES[t.task] || t.task}</span>
            <b>{[t.provider, t.model].filter(Boolean).join(" · ") || "自动"}</b>
          </div>
        ))}
        <div className="n-form-actions">
          <Btn variant="primary" block onClick={() => setMinfoOpen(false)}>关闭</Btn>
        </div>
      </Sheet>

      {/* ---------- 本机统计 ---------- */}
      <Sheet open={statsOpen} onClose={() => setStatsOpen(false)} title="本机统计">
        {statsBusy && !stats && <div className="n-note">读取中…</div>}
        {statsErr && (
          <>
            <div className="n-form-err">{statsErr}</div>
            <div className="n-form-actions">
              <Btn variant="secondary" block onClick={() => void openStats()} disabled={statsBusy}>
                {statsBusy ? "重试中…" : "重试"}
              </Btn>
            </div>
          </>
        )}
        {stats && (
          <>
            <div className="n-kv-list">
              <div className="n-kv"><span>会话总数</span><b>{stats.total ?? "—"}</b></div>
              <div className="n-kv"><span>活跃会话</span><b>{stats.active_store ?? stats.active ?? "—"}</b></div>
              <div className="n-kv"><span>已归档</span><b>{stats.archived ?? "—"}</b></div>
              <div className="n-kv"><span>消息数</span><b>{stats.messages ?? "—"}</b></div>
            </div>
            {Object.keys(bySource).length > 0 && <div className="n-sheet-sub2">来源分布</div>}
            {Object.entries(bySource).map(([k, v]) => (
              <div className="n-kv" key={k}>
                <span>{STATS_SRC_LABEL[k] || k}</span>
                <b>{String(v)}</b>
              </div>
            ))}
          </>
        )}
        <div className="n-form-actions">
          <Btn variant="primary" block onClick={() => setStatsOpen(false)}>关闭</Btn>
        </div>
      </Sheet>

      {/* ---------- 切换 Profile ---------- */}
      <Sheet open={profOpen} onClose={() => setProfOpen(false)} title="切换工作身份">
        {profilesBusy && profiles.length === 0 && <div className="n-note">正在读取 Profile…</div>}
        {profilesErr && (
          <>
            <div className="n-form-err">{profilesErr}</div>
            <div className="n-form-actions">
              <Btn variant="secondary" block onClick={() => void loadProfiles()} disabled={profilesBusy}>
                {profilesBusy ? "重试中…" : "重试"}
              </Btn>
            </div>
          </>
        )}
        {!profilesBusy && !profilesErr && profiles.length === 0 && (
          <div className="n-note">没有读到可用的 Profile</div>
        )}
        {profiles.length > 0 && <div className="n-card n-card-flat">
          {profiles.map((pf: any, i: number) => (
            <div key={pf.name}>
              {i > 0 && <div className="n-card-sep" />}
              <button type="button" className="n-wrow" onClick={() => switchProfile(pf.name)}>
                <span className="n-wrow-ic"><Icon name="computer" size={20} /></span>
                <span className="n-wrow-meta">
                  <span className="n-wrow-title">{pf.display_name || pf.name}</span>
                  <span className="n-wrow-desc">
                    {[pf.name, pf.is_default ? "默认" : "", pf.gateway_running ? "运行中" : ""].filter(Boolean).join(" · ")}
                  </span>
                </span>
                {pf.name === prof ? <span className="n-tag n-tag-tint">当前</span> : <Icon name="right" size={17} />}
              </button>
            </div>
          ))}
        </div>}
        <div className="n-form-actions">
          <Btn variant="secondary" block onClick={() => setProfOpen(false)}>关闭</Btn>
        </div>
      </Sheet>

      <ConfirmSheet
        open={!!askConfirm}
        title={askConfirm?.title || "请确认"}
        text={askConfirm?.text}
        confirmLabel={askConfirm?.label || "确定"}
        danger={askConfirm?.danger}
        busy={askConfirm?.kind === "clean" && emptyBusy}
        onCancel={() => setAskConfirm(null)}
        onConfirm={() => {
          const c = askConfirm;
          if (!c) return;
          setAskConfirm(null);
          if (c.kind === "device") {
            if (c.deviceId) void removeDevice(c.deviceId, c.deviceName, !!c.self);
          } else if (c.kind === "logout") {
            void doLogout();
          } else if (c.kind === "clean") {
            void doCleanEmpty();
          } else if (c.kind === "profile" && c.profile) {
            setProfOpen(false);
            doSwitchProfile(c.profile);
          } else if (c.kind === "backup") {
            void doBackup();
          } else if (c.kind === "restore") {
            void doRestore();
          }
        }}
      />
    </SubPage>
  );
}
