/* 检查更新：读 GitHub Releases 最新版本，按组件判断（网页 / 安卓壳 / Hub）。
 *
 * 规则：
 * - Web 版本来自 package.json（WEB_VERSION）；安卓壳版本来自原生 getShellVersion()（旧壳标不可读）；
 *   Hub 版本来自同源 /hub/health；最新版本优先读发布清单（manifest JSON asset），
 *   缺清单时才按组件包文件名推断；只有 Web 在完全缺清单/包信息时才退化为 Release tag（tag 只用于 Web）。
 * - 不把整包 tag 当唯一依据：安卓壳/Hub 缺独立版本信息时显示"未知"，不误报有/无更新。
 */
import { WEB_VERSION } from "../lib/version";
import { getShellVersion } from "../lib/nativeBridge";

export const GITHUB_REPO = "shisan24/agenthub";
export const UPDATE_API = `https://api.github.com/repos/${GITHUB_REPO}/releases/latest`;
export const RELEASES_URL = `https://github.com/${GITHUB_REPO}/releases/latest`;
export const WEB_CURRENT_VERSION = WEB_VERSION;

export type UpdateAsset = { name: string; url: string; size?: number };
export type UpdateInfo = {
  version: string;
  tag: string;
  notes: string;
  htmlUrl: string;
  publishedAt?: string;
  assets: UpdateAsset[];
};

export type ComponentKey = "web" | "android" | "hub";
export type ComponentStatus = "update" | "latest" | "unknown" | "unreachable" | "unreadable" | "unsupported";
export type ComponentVersion = {
  key: ComponentKey;
  label: string;
  /** 展示用的当前版本，如 v0.30.0 / 3.11 (15) / v0.1.2；不可读时为 "—" */
  current: string;
  currentVersion: string;
  currentCode?: number;
  /** 最新版本（有独立来源时才给） */
  latest?: string;
  latestCode?: number;
  hasUpdate: boolean | null;
  status: ComponentStatus;
  /** 中文说明（不可读/不可达/未知原因或来源说明） */
  note: string;
  source?: string;
};
export type ComponentVersions = {
  web: ComponentVersion;
  android: ComponentVersion;
  hub: ComponentVersion;
  hasUpdate: boolean;
};
export type ReleaseManifestComponent = {
  version?: string;
  versionCode?: number;
  minVersion?: string;
  minVersionCode?: number;
  url?: string;
  sha256?: string;
  notes?: string;
};
export type ReleaseManifest = {
  components?: Partial<Record<ComponentKey, ReleaseManifestComponent>>;
  web?: ReleaseManifestComponent;
  android?: ReleaseManifestComponent;
  hub?: ReleaseManifestComponent;
  [k: string]: any;
};
export type ComponentCheckResult = {
  latest: UpdateInfo | null;
  releaseError: string;
  manifest: ReleaseManifest | null;
  components: ComponentVersions;
};

export function parseVersion(v: string): number[] {
  const m = String(v || "").trim().replace(/^v/i, "").match(/^\d+(?:\.\d+)*/);
  if (!m) return [0];
  return m[0].split(".").map((x) => parseInt(x, 10) || 0);
}

/** >0 表示 a 比 b 新，0 相同，<0 a 较旧。缺位按 0 补。 */
export function compareVersions(a: string, b: string): number {
  const x = parseVersion(a), y = parseVersion(b);
  const n = Math.max(x.length, y.length);
  for (let i = 0; i < n; i++) {
    const d = (x[i] || 0) - (y[i] || 0);
    if (d !== 0) return d > 0 ? 1 : -1;
  }
  return 0;
}

export async function fetchLatestRelease(): Promise<UpdateInfo> {
  let r: Response;
  try {
    r = await fetch(UPDATE_API, {
      headers: { Accept: "application/vnd.github+json" },
      cache: "no-store",
    });
  } catch {
    throw new Error("网络请求失败，请检查是否能访问 GitHub");
  }
  if (r.status === 404) throw new Error("仓库还没有发布版本");
  if (r.status === 403) throw new Error("GitHub API 限流，请稍后再试");
  if (!r.ok) throw new Error(`GitHub 请求失败（${r.status}）`);
  const j: any = await r.json();
  const tag = String(j.tag_name || "");
  return {
    version: tag.replace(/^v/i, ""),
    tag,
    notes: String(j.body || ""),
    htmlUrl: String(j.html_url || RELEASES_URL),
    publishedAt: j.published_at,
    assets: (Array.isArray(j.assets) ? j.assets : []).map((a: any) => ({
      name: String(a.name || ""),
      url: String(a.browser_download_url || ""),
      size: Number(a.size || 0),
    })),
  };
}

/** 兼容旧调用：仅按 tag 比较（Web 缺清单时的兜底；不要用它判断壳/Hub）。 */
export async function checkForUpdate(current: string): Promise<{ hasUpdate: boolean; latest: UpdateInfo }> {
  const latest = await fetchLatestRelease();
  return { hasUpdate: compareVersions(latest.version, current) > 0, latest };
}

export function assetLabel(name: string): string {
  const n = name.toLowerCase();
  if (n.endsWith(".apk")) return "下载安卓 APK";
  if (n.endsWith(".hap")) return "下载鸿蒙 HAP";
  if (n.includes("web") && n.endsWith(".zip")) return "下载 Web 前端包";
  if (n.endsWith(".zip")) return "下载 " + name;
  return name;
}

export function assetKind(name: string): "android" | "harmony" | "web" | "other" {
  const n = name.toLowerCase();
  if (n.endsWith(".apk")) return "android";
  if (n.endsWith(".hap")) return "harmony";
  if (n.includes("web") && n.endsWith(".zip")) return "web";
  return "other";
}

/** 从发布包文件名推断组件最新版本（缺发布清单时的次级依据）。 */
export function extractAssetVersions(assets: UpdateAsset[]): { web?: string; android?: string; hub?: string } {
  const out: { web?: string; android?: string; hub?: string } = {};
  const pick = (name: string, re: RegExp): string | undefined => {
    const m = name.match(re);
    if (!m) return undefined;
    return m[1].replace(/^v/i, "");
  };
  for (const a of assets || []) {
    const name = String(a?.name || "");
    const low = name.toLowerCase();
    if (low.endsWith(".apk")) {
      if (!out.android) out.android = pick(name, /(\d+(?:\.\d+)+)/);
    } else if (low.endsWith(".zip")) {
      if (/hermes-hub/i.test(name) || /hub/i.test(name)) {
        if (!out.hub) out.hub = pick(name, /hermes[-_]hub[-_]?v?(\d+(?:\.\d+)+)/i) || pick(name, /(\d+(?:\.\d+)+)/);
      } else if (/web|frontend/i.test(name) && !out.web) {
        out.web = pick(name, /(\d+(?:\.\d+)+)/);
      }
    }
  }
  return out;
}

export function parseReleaseManifest(raw: any): ReleaseManifest | null {
  let j: any = raw;
  if (typeof raw === "string") {
    if (!raw.trim()) return null;
    try {
      j = JSON.parse(raw);
    } catch {
      return null;
    }
  }
  if (!j || typeof j !== "object" || Array.isArray(j)) return null;
  return j as ReleaseManifest;
}

export function manifestComponent(manifest: ReleaseManifest | null, key: ComponentKey): ReleaseManifestComponent | null {
  if (!manifest) return null;
  const c = manifest.components && typeof manifest.components === "object" ? manifest.components[key] : undefined;
  const top = (manifest as any)[key];
  const merged = c && typeof c === "object" ? c : top && typeof top === "object" ? top : null;
  return merged ? (merged as ReleaseManifestComponent) : null;
}

/** 发布清单：优先找 manifest*.json 资产；没有或拉取失败返回 null（不阻断更新检查）。 */
export async function fetchReleaseManifest(latest: UpdateInfo | null): Promise<ReleaseManifest | null> {
  if (!latest) return null;
  const asset = latest.assets.find((a) => /manifest.*\.json$/i.test(a.name) || /^release.*\.json$/i.test(a.name));
  if (!asset || !asset.url) return null;
  try {
    const r = await fetch(asset.url, { headers: { Accept: "application/json" }, cache: "no-store" });
    if (!r.ok) return null;
    const j = await r.json();
    return parseReleaseManifest(j);
  } catch {
    return null;
  }
}

export type HubHealth =
  | { ok: true; version: string; upstreamOk: boolean; name: string }
  | { ok: false; unreachable: true; note: string };

/** 同源 /hub/health（Hub 0.1.x 已有 version/upstream_ok）。 */
export async function fetchHubHealth(base: string, timeoutMs = 4000): Promise<HubHealth> {
  const b = String(base || "").trim().replace(/\/+$/, "");
  if (!b) return { ok: false, unreachable: true, note: "未选择电脑" };
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const r = await fetch(b + "/hub/health", {
      credentials: "include",
      headers: { Accept: "application/json" },
      cache: "no-store",
      signal: ctl.signal,
    });
    if (!r.ok) {
      return {
        ok: false,
        unreachable: true,
        note: r.status === 401 || r.status === 403 ? `Hub 健康检查未授权（${r.status}）` : `Hub 不可达（${r.status}）`,
      };
    }
    const ct = r.headers.get("content-type") || "";
    if (!ct.includes("json")) return { ok: false, unreachable: true, note: "当前地址不是 AgentHub Hub（/hub/health 返回非 JSON）" };
    const j: any = await r.json();
    if (!j || typeof j !== "object" || j.ok === false) {
      return { ok: false, unreachable: true, note: "Hub 健康检查失败" };
    }
    const version = String(j.version || "").trim();
    const isHub = j.hub === true || j.name === "hermes-hub" || !!version;
    if (!isHub) return { ok: false, unreachable: true, note: "当前地址不是 AgentHub Hub" };
    return { ok: true, version, upstreamOk: !!j.upstream_ok, name: String(j.name || "") };
  } catch (e: any) {
    return { ok: false, unreachable: true, note: e?.name === "AbortError" ? "Hub 健康检查超时" : "Hub 不可达" };
  } finally {
    clearTimeout(timer);
  }
}

function mkComp(
  key: ComponentKey,
  label: string,
  current: string,
  currentVersion: string,
  status: ComponentStatus,
  note: string,
  extra?: Partial<ComponentVersion>
): ComponentVersion {
  return {
    key,
    label,
    current,
    currentVersion,
    hasUpdate: status === "update" ? true : status === "latest" ? false : null,
    status,
    note,
    ...extra,
  };
}

/** 综合当前组件版本 + 最新 release/manifest/hub health，产出组件级更新判断。 */
export function buildComponentVersions(opts: {
  latest: UpdateInfo | null;
  manifest: ReleaseManifest | null;
  hub: HubHealth;
  shell?: ReturnType<typeof getShellVersion>;
  webVersion?: string;
}): ComponentVersions {
  const webVersion = opts.webVersion || WEB_VERSION;
  const latest = opts.latest;
  const manifest = opts.manifest;
  const shell = opts.shell || getShellVersion();
  const assetVers = latest ? extractAssetVersions(latest.assets) : {};

  // ---- Web ----
  const mWeb = manifestComponent(manifest, "web");
  const webLatest = String(mWeb?.version || "").trim() || assetVers.web || (latest ? latest.version : "");
  const webSource = mWeb?.version ? "发布清单" : assetVers.web ? "网页包文件名" : latest ? "Release tag（仅网页回退）" : "";
  let web: ComponentVersion;
  if (!latest) {
    web = mkComp("web", "网页", "v" + webVersion, webVersion, "unreachable", "更新源不可达，无法判断网页更新", {
      source: "",
    });
  } else if (!webLatest) {
    web = mkComp("web", "网页", "v" + webVersion, webVersion, "unknown", "缺少网页版本信息", { source: webSource });
  } else if (compareVersions(webLatest, webVersion) > 0) {
    web = mkComp("web", "网页", "v" + webVersion, webVersion, "update", `可更新至 v${webLatest}（来源：${webSource}）`, {
      latest: webLatest,
      source: webSource,
    });
  } else {
    web = mkComp("web", "网页", "v" + webVersion, webVersion, "latest", `已是最新（来源：${webSource}）`, {
      latest: webLatest,
      source: webSource,
    });
  }

  // ---- Android 壳 ----
  const mAnd = manifestComponent(manifest, "android");
  const andLatest = String(mAnd?.version || "").trim() || assetVers.android || "";
  const andLatestCode =
    typeof mAnd?.versionCode === "number" && Number.isFinite(mAnd.versionCode) ? Math.floor(mAnd.versionCode) : undefined;
  const andSource = mAnd?.version ? "发布清单" : assetVers.android ? "APK 文件名" : "";
  let android: ComponentVersion;
  if (!shell.supported) {
    android = mkComp("android", "安卓壳", "—", "", "unsupported", "当前环境没有安卓壳版本桥", { source: "" });
  } else if (!shell.readable) {
    android = mkComp("android", "安卓壳", "—", "", "unreadable", "无法读取壳版本（旧壳）", { source: "" });
  } else {
    const curText = `${shell.versionName || "未知"}${shell.versionCode ? ` (${shell.versionCode})` : ""}`;
    const curVer = shell.versionName || String(shell.versionCode || "");
    if (!latest) {
      android = mkComp("android", "安卓壳", curText, curVer, "unreachable", "更新源不可达，无法判断壳更新", {
        currentCode: shell.versionCode,
        source: "",
      });
    } else if (!andLatest && !andLatestCode) {
      android = mkComp("android", "安卓壳", curText, curVer, "unknown", "缺少壳版本独立信息，无法判断是否有更新", {
        currentCode: shell.versionCode,
        source: "",
      });
    } else {
      const newerVer = andLatest ? compareVersions(andLatest, curVer) > 0 : false;
      const newerCode = andLatestCode != null && shell.versionCode > 0 ? andLatestCode > shell.versionCode : false;
      const isNewer = newerVer || newerCode;
      const latestText = andLatest ? andLatest : andLatestCode != null ? String(andLatestCode) : "";
      const note = `${
        isNewer ? `可更新至 v${andLatest || "?"}` : "已是最新"
      }${andLatestCode != null ? `（版本码 ${andLatestCode}）` : ""}（来源：${andSource}）`;
      android = mkComp("android", "安卓壳", curText, curVer, isNewer ? "update" : "latest", note, {
        currentCode: shell.versionCode,
        latest: andLatest || undefined,
        latestCode: andLatestCode,
        source: andSource,
      });
    }
  }

  // ---- Hub ----
  const mHub = manifestComponent(manifest, "hub");
  const hubLatest = String(mHub?.version || "").trim() || assetVers.hub || "";
  const hubSource = mHub?.version ? "发布清单" : assetVers.hub ? "Hub 包文件名" : "";
  let hubComp: ComponentVersion;
  const hubHealth = opts.hub;
  if (!hubHealth.ok) {
    hubComp = mkComp("hub", "Hub", "—", "", "unreachable", hubHealth.note || "Hub 不可达", { source: "" });
  } else {
    const curVer = hubHealth.version || "";
    if (!curVer) {
      hubComp = mkComp("hub", "Hub", "—", "", "unknown", "Hub 未返回版本号", { source: hubSource });
    } else if (!latest) {
      hubComp = mkComp("hub", "Hub", "v" + curVer, curVer, "unreachable", "更新源不可达，无法判断 Hub 更新", {
        source: "",
      });
    } else if (!hubLatest) {
      hubComp = mkComp("hub", "Hub", "v" + curVer, curVer, "unknown", "缺少 Hub 最新版本清单（/hub/health 只报告当前版本）", {
        source: "",
      });
    } else if (compareVersions(hubLatest, curVer) > 0) {
      hubComp = mkComp("hub", "Hub", "v" + curVer, curVer, "update", `可更新至 v${hubLatest}（来源：${hubSource}）`, {
        latest: hubLatest,
        source: hubSource,
      });
    } else {
      hubComp = mkComp("hub", "Hub", "v" + curVer, curVer, "latest", `已是最新（来源：${hubSource}）`, {
        latest: hubLatest,
        source: hubSource,
      });
    }
  }

  return {
    web,
    android,
    hub: hubComp,
    hasUpdate: web.status === "update" || android.status === "update" || hubComp.status === "update",
  };
}

/** 组件级检查更新入口（SettingsTab 使用）。 */
export async function checkComponentVersions(base: string): Promise<ComponentCheckResult> {
  const shell = getShellVersion();
  const [releaseRes, hub] = await Promise.all([
    fetchLatestRelease()
      .then((latest) => ({ latest, error: "" }))
      .catch((e: any) => ({ latest: null as UpdateInfo | null, error: String(e?.message || e || "检查更新失败") })),
    fetchHubHealth(base),
  ]);
  const latest = releaseRes.latest;
  const manifest = latest ? await fetchReleaseManifest(latest) : null;
  const components = buildComponentVersions({ latest, manifest, hub, shell, webVersion: WEB_VERSION });
  return { latest, releaseError: releaseRes.error, manifest, components };
}

/** 一行摘要（设置页用）：组件名 + 当前版本 + 状态。 */
export function componentLine(c: ComponentVersion): string {
  const state =
    c.status === "update"
      ? c.latest
        ? `可更新至 v${c.latest}`
        : "有更新"
      : c.status === "latest"
        ? "已是最新"
        : c.status === "unreadable"
          ? c.note || "无法读取"
          : c.status === "unsupported"
            ? c.note || "不支持"
            : c.status === "unreachable"
              ? c.note || "不可达"
              : c.note || "未知";
  return `${c.label} ${c.current} · ${state}`;
}
