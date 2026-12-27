/* 检查更新：读 GitHub Releases 最新版本，按标签里的版本号比较。 */
export const GITHUB_REPO = "shisan24/hermes-mobile";
export const UPDATE_API = `https://api.github.com/repos/${GITHUB_REPO}/releases/latest`;
export const RELEASES_URL = `https://github.com/${GITHUB_REPO}/releases/latest`;

export type UpdateAsset = { name: string; url: string; size?: number };
export type UpdateInfo = {
  version: string;
  tag: string;
  notes: string;
  htmlUrl: string;
  publishedAt?: string;
  assets: UpdateAsset[];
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
