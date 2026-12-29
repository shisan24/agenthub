/**
 * 分享 V2 去重账本：按 shareId 持久记录"已应用到哪个草稿"。
 * - 先写草稿并确认落盘，再记账本，最后 ACK 原生（ackPendingShare）。
 * - 已应用但 ACK 丢失的重投只补 ACK，不二次追加、不改投。
 * - 旧桥无 shareId 不做持久去重（由 App 的短时同文去重兼容）。
 */
import { isValidShareId } from "./nativeBridge";

export const SHARE_APPLIED_PREFIX = "hermes.share.applied.v1.";
const SHARE_APPLIED_MAX = 60;

export interface AppliedShare {
  shareId: string;
  scope: string;
  sid: string;
  at: number;
}

function normScope(scope?: string): string {
  const s = String(scope || "").trim();
  return s || "default:default";
}

function tagOf(sid: string | null | undefined): string {
  return sid || "__new__";
}

/** 与 src/next/draftKey.ts 的 scopedDraftKey 保持一致：hermes.ndraft.<scope>.<sid|__new__> */
export function scopedDraftKeyFor(sid: string | null | undefined, scope?: string): string {
  return "hermes.ndraft." + normScope(scope) + "." + tagOf(sid);
}

export function getAppliedShare(shareId: string): AppliedShare | null {
  if (!isValidShareId(shareId)) return null;
  try {
    const raw = localStorage.getItem(SHARE_APPLIED_PREFIX + shareId.trim());
    if (!raw) return null;
    const j = JSON.parse(raw);
    if (!j || typeof j !== "object") return null;
    if (String(j.shareId || "") !== shareId.trim()) return null;
    return {
      shareId: shareId.trim(),
      scope: String(j.scope || ""),
      sid: String(j.sid || ""),
      at: Number(j.at) || 0,
    };
  } catch {
    return null;
  }
}

function pruneApplied(keepKey: string) {
  try {
    const keys: { key: string; at: number }[] = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (!k || !k.startsWith(SHARE_APPLIED_PREFIX)) continue;
      let at = 0;
      try {
        at = Number(JSON.parse(localStorage.getItem(k) || "null")?.at) || 0;
      } catch {}
      keys.push({ key: k, at });
    }
    if (keys.length <= SHARE_APPLIED_MAX) return;
    keys.sort((a, b) => a.at - b.at);
    for (const { key } of keys.slice(0, keys.length - SHARE_APPLIED_MAX)) {
      if (key === keepKey) continue;
      try {
        localStorage.removeItem(key);
      } catch {}
    }
  } catch {}
}

/** 持久记录已应用 shareId；读回校验，写入失败返回 false（调用方不得 ACK）。 */
export function markShareApplied(shareId: string, scope: string, sid: string): boolean {
  const id = String(shareId || "").trim();
  if (!isValidShareId(id)) return false;
  const key = SHARE_APPLIED_PREFIX + id;
  const val = JSON.stringify({
    shareId: id,
    scope: normScope(scope),
    sid: String(sid || ""),
    at: Date.now(),
  } satisfies AppliedShare);
  try {
    localStorage.setItem(key, val);
    if (localStorage.getItem(key) !== val) return false;
  } catch {
    return false;
  }
  pruneApplied(key);
  return true;
}

/** 校验草稿是否真的写进了 localStorage（writeDraft 失败时会退到内存，不能当成已保存）。 */
export function draftPersisted(sid: string | null | undefined, scope: string | undefined, expected: string): boolean {
  try {
    const cur = localStorage.getItem(scopedDraftKeyFor(sid, scope));
    if (expected === "") return cur == null || cur === "";
    return cur === expected;
  } catch {
    return false;
  }
}
