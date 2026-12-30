/**
 * 设计 token：语义与 design/tokens.json 的 colors.light / colors.dark 对齐（AgentHub Tech）。
 * 8 位 CSS token（RRGGBBAA）转成 ArkUI 可识别的 rgba()，避免 #AARRGGBB 歧义。
 */

export interface ThemeTokens {
  bg: string;
  paper: string;
  soft: string;
  line: string;
  control: string;
  ink: string;
  muted: string;
  primary: string;
  onPrimary: string;
  on: string;
  signal: string;
  tint: string;
  signalSoft: string;
  warn: string;
  warm: string;
  danger: string;
  cut: string;
  scrim: string;
  shadow: string;
}

export const LIGHT_TOKENS: ThemeTokens = {
  bg: '#F2F6FA',
  paper: '#FFFFFF',
  soft: '#E7EEF5',
  line: '#D0DCE7',
  control: '#60798B',
  ink: '#0B1520',
  muted: '#4A5F70',
  primary: '#0B1520',
  onPrimary: '#FFFFFF',
  on: '#FFFFFF',
  signal: '#00647D',
  tint: '#D6EEF7',
  signalSoft: 'rgba(0,100,125,0.16)',
  warn: '#854507',
  warm: '#FFF1D9',
  danger: '#AE3035',
  cut: '#FFEBE9',
  scrim: 'rgba(7,26,42,0.38)',
  shadow: 'rgba(7,26,42,0.08)'
};

export const DARK_TOKENS: ThemeTokens = {
  bg: '#070C11',
  paper: '#0E151D',
  soft: '#16212B',
  line: '#263645',
  control: '#7E98AB',
  ink: '#EDF4FA',
  muted: '#A7B8C6',
  primary: '#EDF4FA',
  onPrimary: '#04161C',
  on: '#04161C',
  signal: '#5CD8F2',
  tint: '#0C3440',
  signalSoft: 'rgba(92,216,242,0.16)',
  warn: '#FFC477',
  warm: '#3D2C17',
  danger: '#FFAAA4',
  cut: '#472325',
  scrim: 'rgba(0,0,0,0.6)',
  shadow: 'rgba(0,0,0,0.4)'
};

export function tokensFor(dark: boolean): ThemeTokens {
  return dark ? DARK_TOKENS : LIGHT_TOKENS;
}

export interface RadiusTokens {
  xs: number;
  control: number;
  card: number;
  sheet: number;
  pill: number;
}

export const RADIUS: RadiusTokens = {
  xs: 7,
  control: 14,
  card: 20,
  sheet: 26,
  pill: 999
};

export interface SpacingTokens {
  unit: number;
  s1: number;
  s2: number;
  s3: number;
  s4: number;
  s5: number;
  s6: number;
  s8: number;
}

export const SPACING: SpacingTokens = {
  unit: 4,
  s1: 4,
  s2: 8,
  s3: 12,
  s4: 16,
  s5: 20,
  s6: 24,
  s8: 32
};

export interface SizeTokens {
  rowList: number;
  rowSetting: number;
  topbar: number;
  tabbar: number;
  touch: number;
  border: number;
  focusWidth: number;
  focusOffset: number;
}

export const SIZES: SizeTokens = {
  rowList: 76,
  rowSetting: 62,
  topbar: 56,
  tabbar: 68,
  touch: 44,
  border: 1,
  focusWidth: 2,
  focusOffset: 2
};

export interface TypeScale {
  size: number;
  lineHeight: number;
  weight: number;
}

export const TYPE_PAGE: TypeScale = { size: 26, lineHeight: 34, weight: 700 };
export const TYPE_SECTION: TypeScale = { size: 18, lineHeight: 26, weight: 600 };
export const TYPE_ROW: TypeScale = { size: 16, lineHeight: 24, weight: 600 };
export const TYPE_BODY: TypeScale = { size: 16, lineHeight: 26, weight: 400 };
export const TYPE_UI: TypeScale = { size: 14, lineHeight: 22, weight: 600 };
export const TYPE_CAPTION: TypeScale = { size: 13, lineHeight: 20, weight: 500 };
export const TYPE_TIME: TypeScale = { size: 12, lineHeight: 18, weight: 500 };

// 页面/组件侧统一使用的别名（与 design/tokens.json typography.* 对应）
export const THEME_PAGE: TypeScale = TYPE_PAGE;
export const THEME_SECTION: TypeScale = TYPE_SECTION;
export const THEME_ROW: TypeScale = TYPE_ROW;
export const THEME_BODY: TypeScale = TYPE_BODY;
export const THEME_UI: TypeScale = TYPE_UI;
export const THEME_CAPTION: TypeScale = TYPE_CAPTION;
export const THEME_TIME: TypeScale = TYPE_TIME;
