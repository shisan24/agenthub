export type ThemePref = "system" | "light" | "dark";

const KEY = "hermes.theme";

/** 科技版主题底色（meta theme-color 与首帧脚本共用）。 */
export const THEME_META_COLOR = {
  light: "#F2F6FA",
  dark: "#070C11",
} as const;

/**
 * 首帧主题预置：显式偏好与系统相反时，CSS 只能跟系统，JS 执行后会闪一帧。
 * index.html <head> 已内联等价脚本（早于样式/主脚本执行，同时写 reduce/lite 属性）；
 * 如迁移入口，按 index.html 中的脚本同步即可。
 */

let mediaBound = false;

export function getThemePref(): ThemePref {
  try {
    const v = localStorage.getItem(KEY);
    if (v === "light" || v === "dark" || v === "system") return v;
  } catch {}
  return "system";
}

export function resolveTheme(p: ThemePref): "light" | "dark" {
  if (p === "light" || p === "dark") return p;
  try {
    return window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
  } catch {
    return "light";
  }
}

export function applyTheme(p: ThemePref) {
  const t = resolveTheme(p);
  document.documentElement.dataset.theme = t;
  document.documentElement.dataset.themePref = p;
  try {
    document.documentElement.style.colorScheme = t;
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", THEME_META_COLOR[t]);
  } catch {}
}

export function setThemePref(p: ThemePref) {
  try {
    localStorage.setItem(KEY, p);
  } catch {}
  applyTheme(p);
}

export function initTheme() {
  applyTheme(getThemePref());
  if (mediaBound) return;
  mediaBound = true;
  try {
    const mq = window.matchMedia("(prefers-color-scheme: dark)");
    const onChange = () => {
      if (getThemePref() === "system") applyTheme("system");
    };
    mq.addEventListener?.("change", onChange);
  } catch {}
}
