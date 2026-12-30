/**
 * M4 文本分享入站纯逻辑（不依赖系统 Kit，可被 Node 测试）。
 * 语义对齐 protocol-v2.md §5.3 / fixtures/native/03：
 * - shareId 8..96 且仅 [A-Za-z0-9_-]；
 * - pending share 只读不消费；先写草稿 → 写账本（最多 60 条）→ 最后清 pending；
 * - 同 shareId 已有账本条目时只补 ACK，不二次追加；
 * - Want 文本参数名多键兼容（真机参数名未验证，取第一个非空字符串）。
 */

export const SHARE_NEW_SESSION_SID = '__new__';
export const SHARE_LEDGER_MAX = 60;
export const SHARE_PENDING_STORAGE_KEY = 'share_pending_v1';
export const SHARE_LEDGER_STORAGE_KEY = 'share_ledger_v1';
export const SHARE_APPLIED_PREFIX = 'share_applied_v1_';

export interface PendingShare {
  shareId: string;
  text: string;
  receivedAt: number;
}

export interface ShareLedgerEntry {
  shareId: string;
  /** hostId:profile */
  scope: string;
  sid: string;
  at: number;
}

/** 生成 shareId：sh_<时间 base36>_<随机数 base36>；满足 8..96、[A-Za-z0-9_-]。 */
export function newShareId(nowMs: number, randomInt: number): string {
  let r: number = Math.abs(Math.floor(randomInt));
  if (!Number.isFinite(r)) {
    r = 0;
  }
  const t: string = Math.abs(Math.floor(nowMs)).toString(36);
  const rand: string = (r % 2147483647).toString(36);
  const id: string = 'sh_' + t + '_' + rand;
  return id.length <= 96 ? id : id.substring(0, 96);
}

export function isValidShareId(shareId: string): boolean {
  if (shareId.length < 8 || shareId.length > 96) {
    return false;
  }
  return /^[A-Za-z0-9_-]+$/.test(shareId);
}

export function shareAppliedStorageKey(shareId: string): string {
  if (!isValidShareId(shareId)) {
    return '';
  }
  return SHARE_APPLIED_PREFIX + shareId;
}

export function shareScope(hostId: string, profile: string): string {
  const h: string = hostId.trim();
  const p: string = profile.trim().length > 0 ? profile.trim() : 'default';
  return h + ':' + p;
}

export function previewShareText(text: string, max: number = 800): string {
  const cap: number = max > 8 ? max : 8;
  if (text.length <= cap) {
    return text;
  }
  return text.substring(0, cap - 1) + '…';
}

function cleanTextValue(value: Object): string {
  if (typeof value === 'string') {
    return value.trim().length > 0 ? value : '';
  }
  return '';
}

function firstTextFromValue(value: Object): string {
  const direct: string = cleanTextValue(value);
  if (direct.length > 0) {
    return direct;
  }
  if (Array.isArray(value)) {
    const arr: Object[] = value as Object[];
    for (let i = 0; i < arr.length; i++) {
      const s: string = cleanTextValue(arr[i]);
      if (s.length > 0) {
        return s;
      }
    }
  }
  return '';
}

/**
 * 从 Want parameters 取分享文本：兼容多个已知/可能参数名。
 * 真机实际参数名未验证（标 UNVERIFIED），因此多键按优先级尝试。
 */
export function extractSharedText(params: Record<string, Object>): string {
  if (params === undefined || params === null) {
    return '';
  }
  const keys: string[] = [
    'ability.params.stream',
    'ohos.extra.param.key.content',
    'ability.params.content',
    'text',
    'content',
    'shareText'
  ];
  for (let i = 0; i < keys.length; i++) {
    const value: Object | undefined = params[keys[i]];
    if (value !== undefined && value !== null) {
      const text: string = firstTextFromValue(value);
      if (text.length > 0) {
        return text;
      }
    }
  }
  return '';
}

export function parsePendingShare(raw: string): PendingShare | null {
  if (raw.length === 0) {
    return null;
  }
  try {
    const rec: Record<string, Object> = JSON.parse(raw) as Record<string, Object>;
    if (rec === undefined || rec === null) {
      return null;
    }
    const idVal: Object | undefined = rec['shareId'];
    const textVal: Object | undefined = rec['text'];
    const atVal: Object | undefined = rec['receivedAt'];
    const shareId: string = typeof idVal === 'string' ? idVal : '';
    const text: string = typeof textVal === 'string' ? textVal : '';
    if (!isValidShareId(shareId) || text.trim().length === 0) {
      return null;
    }
    const at: number = typeof atVal === 'number' ? atVal : 0;
    const pending: PendingShare = { shareId: shareId, text: text, receivedAt: at };
    return pending;
  } catch (err) {
    return null;
  }
}

export function serializePendingShare(p: PendingShare): string {
  return JSON.stringify(p);
}

export function parseShareLedger(raw: string): ShareLedgerEntry[] {
  if (raw.length === 0) {
    return [];
  }
  try {
    const parsed: Object = JSON.parse(raw) as Object;
    if (!Array.isArray(parsed)) {
      return [];
    }
    const arr: Object[] = parsed as Object[];
    const result: ShareLedgerEntry[] = [];
    for (let i = 0; i < arr.length; i++) {
      const item: Object = arr[i];
      if (item === null || item === undefined) {
        continue;
      }
      const rec: Record<string, Object> = item as Record<string, Object>;
      const shareId: string = typeof rec['shareId'] === 'string' ? rec['shareId'] as string : '';
      if (!isValidShareId(shareId)) {
        continue;
      }
      if (shareLedgerContains(result, shareId)) {
        continue;
      }
      const scope: string = typeof rec['scope'] === 'string' ? rec['scope'] as string : '';
      const sid: string = typeof rec['sid'] === 'string' ? rec['sid'] as string : '';
      const at: number = typeof rec['at'] === 'number' ? rec['at'] as number : 0;
      const entry: ShareLedgerEntry = { shareId: shareId, scope: scope, sid: sid, at: at };
      result.push(entry);
    }
    if (result.length > SHARE_LEDGER_MAX) {
      return result.slice(0, SHARE_LEDGER_MAX);
    }
    return result;
  } catch (err) {
    return [];
  }
}

export function serializeShareLedger(entries: ShareLedgerEntry[]): string {
  return JSON.stringify(entries.slice(0, SHARE_LEDGER_MAX));
}

export function shareLedgerContains(entries: ShareLedgerEntry[], shareId: string): boolean {
  for (let i = 0; i < entries.length; i++) {
    if (entries[i].shareId === shareId) {
      return true;
    }
  }
  return false;
}

/** 追加账本：同 shareId 不重复（原样返回副本）；新条目放最前；最多 60 条。 */
export function appendShareLedgerEntry(entries: ShareLedgerEntry[], entry: ShareLedgerEntry,
  max: number = SHARE_LEDGER_MAX): ShareLedgerEntry[] {
  if (!isValidShareId(entry.shareId)) {
    return entries.slice();
  }
  if (shareLedgerContains(entries, entry.shareId)) {
    return entries.slice();
  }
  const cap: number = max > 0 ? max : 1;
  const next: ShareLedgerEntry[] = [entry];
  for (let i = 0; i < entries.length && next.length < cap; i++) {
    next.push(entries[i]);
  }
  return next;
}

/** 追加前后对比，返回被淘汰的 shareId（供 Prefs 删除单条标记）。 */
export function evictedShareIds(before: ShareLedgerEntry[], after: ShareLedgerEntry[]): string[] {
  const evicted: string[] = [];
  for (let i = 0; i < before.length; i++) {
    if (!shareLedgerContains(after, before[i].shareId)) {
      evicted.push(before[i].shareId);
    }
  }
  return evicted;
}
