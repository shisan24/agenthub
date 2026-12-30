/**
 * M3 主题模式纯逻辑：跟随系统 / 浅色 / 深色。
 */

export const THEME_MODE_SYSTEM = 'system';
export const THEME_MODE_LIGHT = 'light';
export const THEME_MODE_DARK = 'dark';

export function normalizeThemeMode(mode: string): string {
  if (mode === THEME_MODE_LIGHT) {
    return THEME_MODE_LIGHT;
  }
  if (mode === THEME_MODE_DARK) {
    return THEME_MODE_DARK;
  }
  return THEME_MODE_SYSTEM;
}

/** 给定模式与系统深浅色，求最终是否深色。 */
export function resolveDarkMode(mode: string, systemDark: boolean): boolean {
  const m: string = normalizeThemeMode(mode);
  if (m === THEME_MODE_DARK) {
    return true;
  }
  if (m === THEME_MODE_LIGHT) {
    return false;
  }
  return systemDark;
}

export function themeModeLabel(mode: string): string {
  const m: string = normalizeThemeMode(mode);
  if (m === THEME_MODE_LIGHT) {
    return '浅色';
  }
  if (m === THEME_MODE_DARK) {
    return '深色';
  }
  return '跟随系统';
}
