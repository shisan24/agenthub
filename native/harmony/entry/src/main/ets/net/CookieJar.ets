/**
 * Cookie 头合并工具（纯函数，无平台依赖）。
 * 输入是 Set-Cookie / cookies 原始字符串与现有 Cookie 头，输出合并后的 Cookie 头。
 * Cookie 属于凭据：本文件不做任何日志输出。
 */

const COOKIE_ATTRIBUTES: string[] = [
  'path',
  'domain',
  'expires',
  'max-age',
  'samesite',
  'secure',
  'httponly',
  'priority',
  'partitioned',
  'version',
  'comment'
];

function isAttributeName(name: string): boolean {
  const lower: string = name.trim().toLowerCase();
  for (let i = 0; i < COOKIE_ATTRIBUTES.length; i++) {
    if (COOKIE_ATTRIBUTES[i] === lower) {
      return true;
    }
  }
  return false;
}

function parseExisting(header: string, map: Map<string, string>): void {
  const parts: string[] = header.split(';');
  for (let i = 0; i < parts.length; i++) {
    const seg: string = parts[i].trim();
    if (seg.length === 0) {
      continue;
    }
    const eq: number = seg.indexOf('=');
    if (eq <= 0) {
      continue;
    }
    const name: string = seg.substring(0, eq).trim();
    const value: string = seg.substring(eq + 1).trim();
    if (name.length > 0) {
      map.set(name, value);
    }
  }
}

/**
 * 拆分 Set-Cookie 原始串：多个 cookie 可能以 ", " 连接；
 * cookie 属性（Expires 等）里的逗号不能误拆。
 */
function splitCookieParts(raw: string): string[] {
  const parts: string[] = [];
  let start: number = 0;
  for (let i = 0; i < raw.length; i++) {
    const ch: string = raw.charAt(i);
    if (ch !== ',' && ch !== '\n' && ch !== '\r') {
      continue;
    }
    // 向前看：分隔符后应是 "<name>=" 才视为下一条 cookie 的起点
    let j: number = i + 1;
    while (j < raw.length && (raw.charAt(j) === ' ' || raw.charAt(j) === '\t' || raw.charAt(j) === '\r' ||
      raw.charAt(j) === '\n')) {
      j++;
    }
    let token: string = '';
    while (j < raw.length) {
      const c: string = raw.charAt(j);
      if (c === '=' || c === ';' || c === ',') {
        break;
      }
      token += c;
      j++;
    }
    if (j < raw.length && raw.charAt(j) === '=' && token.length > 0 && token.indexOf(' ') < 0 &&
      token.indexOf('\t') < 0 && token.indexOf('\n') < 0) {
      parts.push(raw.substring(start, i));
      start = i + 1;
    }
  }
  parts.push(raw.substring(start));
  return parts;
}

/**
 * 把 Set-Cookie / cookies 原始串合并进现有 Cookie 头。
 * - 同名 cookie 覆盖
 * - Max-Age=0 视为删除
 * - 保留现有 cookie 的插入顺序
 */
export function mergeCookieHeader(existingHeader: string, setCookieRaw: string): string {
  const map: Map<string, string> = new Map<string, string>();
  parseExisting(existingHeader, map);
  if (setCookieRaw !== undefined && setCookieRaw !== null && setCookieRaw.length > 0) {
    const parts: string[] = splitCookieParts(setCookieRaw);
    for (let p = 0; p < parts.length; p++) {
      const segments: string[] = parts[p].split(';');
      if (segments.length === 0) {
        continue;
      }
      let maxAgeDelete: boolean = false;
      for (let s = 0; s < segments.length; s++) {
        const seg: string = segments[s].trim();
        if (seg.length === 0) {
          continue;
        }
        const eq: number = seg.indexOf('=');
        if (eq <= 0) {
          continue;
        }
        const name: string = seg.substring(0, eq).trim();
        const value: string = seg.substring(eq + 1).trim();
        if (name.length === 0) {
          continue;
        }
        if (isAttributeName(name)) {
          if (name.toLowerCase() === 'max-age') {
            const n: number = Number(value);
            if (!Number.isNaN(n) && n <= 0) {
              maxAgeDelete = true;
            }
          }
          continue;
        }
        if (maxAgeDelete) {
          map.delete(name);
        } else {
          map.set(name, value);
        }
      }
    }
  }
  const out: string[] = [];
  map.forEach((value: string, name: string) => {
    if (value.length > 0) {
      out.push(name + '=' + value);
    }
  });
  return out.join('; ');
}

export function cookieHeaderHasValue(header: string): boolean {
  return header !== undefined && header !== null && header.trim().length > 0;
}

/** Hub 设备 Cookie 名（与 Hub/Android `DeviceAdmin.HUB_DEVICE_COOKIE` 一致）。 */
export const HUB_DEVICE_COOKIE: string = 'hermes_hub_device';

export interface CookieHeaderEntry {
  name: string;
  value: string;
}

/** 把 Cookie 头（k=v; k2=v2）拆为 name/value 列表；忽略空段、无 '=' 或空值项。 */
export function parseCookieHeaderEntries(header: string): CookieHeaderEntry[] {
  const out: CookieHeaderEntry[] = [];
  if (header === undefined || header === null || header.length === 0) {
    return out;
  }
  const parts: string[] = header.split(';');
  for (let i = 0; i < parts.length; i++) {
    const seg: string = parts[i].trim();
    if (seg.length === 0) {
      continue;
    }
    const eq: number = seg.indexOf('=');
    if (eq <= 0) {
      continue;
    }
    const name: string = seg.substring(0, eq).trim();
    const value: string = seg.substring(eq + 1).trim();
    if (name.length === 0 || value.length === 0) {
      continue;
    }
    out.push({ name: name, value: value });
  }
  return out;
}

/**
 * 是否存在上游登录 Cookie：除 Hub 设备 Cookie（hermes_hub_device）外，
 * 还保存有任何非空 Cookie。仅配对（只有设备 Cookie）时为 false。
 * 入参是该 origin 在本地保存的 Cookie 头（鸿蒙按 host 保存整段 Cookie 头）。
 */
export function hasUpstreamCookiesFor(cookieHeader: string): boolean {
  const entries: CookieHeaderEntry[] = parseCookieHeaderEntries(cookieHeader);
  for (let i = 0; i < entries.length; i++) {
    if (entries[i].name !== HUB_DEVICE_COOKIE) {
      return true;
    }
  }
  return false;
}
