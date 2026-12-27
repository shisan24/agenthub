/**
 * 发布工具接口（更多设置 → 检查与维护 / 发布工具）：
 * - Hub 体检 / 诊断导出：GET /hub/doctor、GET /hub/diagnostics（同源 fetch + credentials: include）
 * - 更新检查：GET /api/hermes/update/check（只读，绝不触发更新 / 重启）
 * - 创建备份：POST /api/ops/backup（只创建，不做恢复 / 导入）
 *
 * 这里只做请求与结果归类（ok / unsupported / unauthorized / error / timeout），不碰 UI 状态。
 */
import { apiFetch } from "./api";

export type HubFetchResult =
  | { kind: "ok"; data: any }
  | { kind: "unsupported" }
  | { kind: "unauthorized"; detail?: string }
  | { kind: "error"; status?: number; detail?: string };

function hubFetch(base: string, path: string): Promise<Response> {
  // 同源托管：base 为空时走相对地址；带 credentials 才能通过 Hub 的配对设备 cookie 校验
  return fetch((base || "") + path, {
    method: "GET",
    credentials: "include",
    headers: { Accept: "application/json" },
  });
}

async function readErrorDetail(r: Response): Promise<string> {
  try {
    const j: any = await r.json();
    const d = j?.detail ?? j?.error;
    return typeof d === "string" ? d.slice(0, 120) : "";
  } catch {
    return "";
  }
}

/** Hub 体检（GET /hub/doctor）。旧 Hub 404 / 返回 HTML 视为不支持，不报错。 */
export async function fetchHubDoctor(base: string): Promise<HubFetchResult> {
  try {
    const r = await hubFetch(base, "/hub/doctor");
    if (r.status === 404) return { kind: "unsupported" };
    if (r.status === 401 || r.status === 403) {
      const detail = await readErrorDetail(r);
      return { kind: "unauthorized", detail: detail || undefined };
    }
    const ct = r.headers.get("content-type") || "";
    // 有些旧部署会把未知路径回退成 HTML 页面：同样视为没有体检服务
    if (!ct.includes("json")) return { kind: "unsupported" };
    if (!r.ok) {
      const detail = await readErrorDetail(r);
      return { kind: "error", status: r.status, detail: detail || undefined };
    }
    let j: any;
    try {
      j = await r.json();
    } catch {
      return { kind: "error", status: r.status };
    }
    if (!j || typeof j !== "object" || j.error) return { kind: "error", status: r.status };
    return { kind: "ok", data: j };
  } catch {
    return { kind: "error" };
  }
}

export type HubDiagnosticsResult =
  | { kind: "ok"; text: string }
  | { kind: "unsupported" }
  | { kind: "unauthorized" }
  | { kind: "error"; status?: number };

/** 诊断导出（GET /hub/diagnostics）。返回原始 JSON 文本，由调用方存成文件，不解析展示。 */
export async function fetchHubDiagnostics(base: string): Promise<HubDiagnosticsResult> {
  try {
    const r = await hubFetch(base, "/hub/diagnostics");
    if (r.status === 404) return { kind: "unsupported" };
    if (r.status === 401 || r.status === 403) return { kind: "unauthorized" };
    if (!r.ok) return { kind: "error", status: r.status };
    const ct = r.headers.get("content-type") || "";
    if (!ct.includes("json")) return { kind: "unsupported" };
    const text = await r.text();
    if (!text.trim()) return { kind: "error", status: r.status };
    return { kind: "ok", text };
  } catch {
    return { kind: "error" };
  }
}

export type UpdateCheckResult =
  | { kind: "ok"; data: any }
  | { kind: "timeout" }
  | { kind: "error"; status?: number };

/** 更新检查最长等待：force=true 时后端要现打更新源，不能让手机端一直干等。 */
export const UPDATE_CHECK_TIMEOUT_MS = 10000;

/**
 * 更新检查（GET /api/hermes/update/check）。只读提示，不 POST 更新、不重启网关。
 * 手动「检查更新」传 force=true 绕开服务端 24h 缓存。
 * 超时（含 force=true）用 AbortController 中断并返回 { kind: "timeout" }，与普通失败区分。
 */
export async function fetchUpdateCheck(base: string, force = false): Promise<UpdateCheckResult> {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), UPDATE_CHECK_TIMEOUT_MS);
  try {
    const r = await apiFetch(base, "/api/hermes/update/check" + (force ? "?force=true" : ""), {
      signal: ctl.signal,
    });
    if (!r.ok) return { kind: "error", status: r.status };
    const j = await r.json();
    if (!j || typeof j !== "object" || Array.isArray(j)) return { kind: "error", status: r.status };
    return { kind: "ok", data: j };
  } catch (e: any) {
    if (ctl.signal.aborted || e?.name === "AbortError") return { kind: "timeout" };
    return { kind: "error" };
  } finally {
    clearTimeout(timer);
  }
}

export type BackupStartResult =
  | { kind: "ok"; data: any }
  | { kind: "error"; status?: number; detail?: string };

/**
 * 创建备份（POST /api/ops/backup）。body 为空对象 → 网关在 profile 的 backups 目录下生成
 * 带时间戳的 zip；返回 {ok, pid, name, archive}（后台 action，用 fetchOpsActionStatus 看进度）。
 */
export async function startOpsBackup(base: string): Promise<BackupStartResult> {
  try {
    const r = await apiFetch(base, "/api/ops/backup", { method: "POST", body: JSON.stringify({}) });
    let j: any = null;
    try {
      j = await r.json();
    } catch {
      j = null;
    }
    if (!r.ok) {
      const d = typeof j?.detail === "string" ? j.detail.slice(0, 120) : "";
      return { kind: "error", status: r.status, detail: d || undefined };
    }
    if (!j || j.ok !== true) return { kind: "error", status: r.status };
    return { kind: "ok", data: j };
  } catch {
    return { kind: "error" };
  }
}

export type OpsActionStatus = {
  running: boolean;
  exit_code: number | null;
  action_id?: string;
  gateway_down?: string;
  undo_archive?: string | null;
};

/** 后台 action 状态（GET /api/actions/{name}/status），用于确认备份/恢复是否跑完。 */
export async function fetchOpsActionStatus(
  base: string,
  name: string,
  actionId?: string
): Promise<OpsActionStatus | null> {
  try {
    const q = `lines=1${actionId ? `&action_id=${encodeURIComponent(actionId)}` : ""}`;
    const r = await apiFetch(base, `/api/actions/${encodeURIComponent(name)}/status?${q}`);
    if (!r.ok) return null;
    const j = await r.json();
    if (!j || typeof j !== "object") return null;
    return {
      running: !!j.running,
      exit_code: typeof j.exit_code === "number" ? j.exit_code : null,
      action_id: typeof j.action_id === "string" ? j.action_id : undefined,
      gateway_down: typeof j.gateway_down === "string" ? j.gateway_down : undefined,
      undo_archive: typeof j.undo_archive === "string" ? j.undo_archive : null,
    };
  } catch {
    return null;
  }
}

export type ImportUploadResult =
  | { kind: "ok"; data: any }
  | { kind: "error"; status?: number; detail?: string; actionId?: string };

function mapImportMessage(message: string): string {
  if (/not a valid zip/i.test(message)) return "不是有效的 zip 备份包";
  if (/too large/i.test(message)) return "备份包太大，无法上传";
  if (/explicit profile/i.test(message)) return "需要指定 Profile";
  return message.slice(0, 160);
}

function importErrorText(detail: any): string {
  if (typeof detail === "string") return mapImportMessage(detail);
  if (detail && typeof detail === "object") {
    const code = typeof (detail as any).code === "string" ? (detail as any).code : "";
    if (code === "import_running") return "另一个恢复任务正在运行，请稍后再试";
    const message = typeof (detail as any).message === "string" ? (detail as any).message : "";
    return mapImportMessage(message || code);
  }
  return "";
}

/**
 * 上传备份 zip 并恢复（POST /api/ops/import-upload，multipart）。
 * 网关会先校验 zip，再在 profile 的 backups 目录暂存并启动 `hermes import --force`；
 * 返回 {ok, pid, name, action_id, archive}，用 fetchOpsActionStatus(base, "import", action_id) 看进度。
 */
export async function uploadOpsImport(base: string, file: File): Promise<ImportUploadResult> {
  try {
    const fd = new FormData();
    fd.append("file", file, file.name || "backup.zip");
    fd.append("force", "true");
    const r = await apiFetch(base, "/api/ops/import-upload", { method: "POST", body: fd });
    let j: any = null;
    try {
      j = await r.json();
    } catch {
      j = null;
    }
    if (!r.ok) {
      return {
        kind: "error",
        status: r.status,
        detail: importErrorText(j?.detail) || undefined,
        actionId: typeof j?.detail?.action_id === "string" ? j.detail.action_id : undefined,
      };
    }
    if (!j || j.ok !== true) return { kind: "error", status: r.status };
    return { kind: "ok", data: j };
  } catch {
    return { kind: "error" };
  }
}

function pad2(n: number): string {
  return String(n).padStart(2, "0");
}

/** 诊断文件名：hub-diagnostics-YYYYMMDD-HHMMSS.json（本地时间）。 */
export function diagFileName(d: Date = new Date()): string {
  return (
    "hub-diagnostics-" +
    d.getFullYear() +
    pad2(d.getMonth() + 1) +
    pad2(d.getDate()) +
    "-" +
    pad2(d.getHours()) +
    pad2(d.getMinutes()) +
    pad2(d.getSeconds()) +
    ".json"
  );
}

/** 只取文件名，绝不把电脑上的内部绝对路径展示 / 落到手机。 */
export function baseName(p: any): string {
  const s = String(p ?? "").trim();
  if (!s) return "";
  const parts = s.split(/[\\/]+/).filter(Boolean);
  return parts.length ? parts[parts.length - 1].slice(0, 80) : "";
}
