export type ThemePref = "system" | "light" | "dark";

const KEY = "hermes.theme";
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
    if (meta) meta.setAttribute("content", t === "dark" ? "#0d0d0d" : "#ffffff");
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
