// 草稿 key 作用域（双机 / 双 profile 同 sessionId 不再串草稿）：
//   新 key：hermes.ndraft.<serverId>:<profile>.<sid|__new__>
//   旧 key（无作用域，仅兼容）：hermes.draft.<sid|__new__>（旧版面 App）
//                               hermes.ndraft.<sid|__new__>（0.17.7 新版未加作用域时的 key）
// 读取顺序：新 key → 本作用域第一次访问该 session 时把无作用域旧草稿迁到新 key（认领归属，其它
//           server/profile 不读）→ 之后只读新 key，不再读旧 key。
// 写入：写新 key 并同步旧 hermes.draft. 镜像（旧版面 App 仍能看到当前草稿）。
// 标记 key 都在 hermes.ndraft. 前缀下：store.clearUserCaches / main.tsx 清理缓存会一并清掉。

export type DraftServerLike = { id?: string; profile?: string } | null | undefined;

const DEFAULT_SCOPE = "default:default";
const NEW_PREFIX = "hermes.ndraft.";
const LEGACY_PREFIX = "hermes.draft.";
// 每个 sid：哪台电脑/哪个 profile 认领了无作用域旧草稿（防止镜像旧 key 被其它作用域当旧草稿捡走）
const OWNER_PREFIX = NEW_PREFIX + "__draftOwner.v1.";
// 每个 scope+sid：本作用域已访问过，之后不再读旧 key
const SEEN_PREFIX = NEW_PREFIX + "__draftSeen.v1.";

// localStorage 配额满时草稿不能静默丢：先淘汰旧的离线消息缓存再写，仍失败则暂存内存（本页内仍能读回）
const memoryDraft = new Map<string, string>();
function pruneMsgCachesForDraft(): boolean {
  try {
    const list: [string, number][] = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (!k || !k.startsWith("hermes.cache.msgs.v1.")) continue;
      let at = 0;
      try {
        const v = JSON.parse(localStorage.getItem(k) || "null");
        at = Number(v && v.at) || 0;
      } catch {}
      list.push([k, at]);
    }
    if (!list.length) return false;
    list.sort((a, b) => a[1] - b[1]);
    for (const [k] of list.slice(0, 12)) {
      try {
        localStorage.removeItem(k);
      } catch {}
    }
    return true;
  } catch {
    return false;
  }
}
function setDraftItem(key: string, value: string): boolean {
  try {
    localStorage.setItem(key, value);
    return true;
  } catch {}
  for (let i = 0; i < 2; i++) {
    if (!pruneMsgCachesForDraft()) break;
    try {
      localStorage.setItem(key, value);
      return true;
    } catch {}
  }
  return false;
}

function normScope(scope?: string): string {
  const s = String(scope || "").trim();
  return s || DEFAULT_SCOPE;
}

function tagOf(sid: string | null | undefined): string {
  return sid || "__new__";
}

// 与 store.ts 的 scopeOf 保持一致：`<id>:<profile>`（profile 缺省 default）
export function draftScopeOf(srv: DraftServerLike): string {
  const id = String(srv?.id ?? "").trim() || "default";
  const profile = String(srv?.profile ?? "default").trim() || "default";
  return id + ":" + profile;
}

export function scopedDraftKey(sid: string | null | undefined, scope?: string): string {
  return NEW_PREFIX + normScope(scope) + "." + tagOf(sid);
}

export function legacyDraftKey(sid: string | null | undefined): string {
  return LEGACY_PREFIX + tagOf(sid);
}

function unscopedDraftKey(sid: string | null | undefined): string {
  return NEW_PREFIX + tagOf(sid);
}

// 只读预览：不迁移、不写标记（ShareSheet 判断"已有草稿"用）
export function peekDraft(sid: string | null | undefined, scope?: string): string {
  const sc = normScope(scope);
  const tag = tagOf(sid);
  const scopedKey = scopedDraftKey(sid, sc);
  if (memoryDraft.has(scopedKey)) return memoryDraft.get(scopedKey) || "";
  try {
    const cur = localStorage.getItem(scopedKey);
    if (cur != null) return cur;
    if (localStorage.getItem(SEEN_PREFIX + sc + "." + tag) === "1") return "";
    const owner = localStorage.getItem(OWNER_PREFIX + tag) || "";
    if (owner && owner !== sc) return "";
    return (
      localStorage.getItem(legacyDraftKey(sid)) ||
      localStorage.getItem(unscopedDraftKey(sid)) ||
      ""
    );
  } catch {
    return "";
  }
}

export function readDraft(sid: string | null | undefined, scope?: string): string {
  const sc = normScope(scope);
  const scopedKey = scopedDraftKey(sid, sc);
  if (memoryDraft.has(scopedKey)) return memoryDraft.get(scopedKey) || "";
  try {
    const cur = localStorage.getItem(scopedKey);
    if (cur != null) return cur;
  } catch {
    return "";
  }
  return claimLegacyDraft(sid, sc);
}

// 本作用域第一次访问该 sid 且没有新 key：把无作用域旧草稿迁到新 key（只能被一个 scope 认领）
function claimLegacyDraft(sid: string | null | undefined, sc: string): string {
  const tag = tagOf(sid);
  const seenKey = SEEN_PREFIX + sc + "." + tag;
  const ownerKey = OWNER_PREFIX + tag;
  try {
    if (localStorage.getItem(seenKey) === "1") return "";
    const owner = localStorage.getItem(ownerKey) || "";
    if (owner && owner !== sc) {
      // 旧草稿已被其它 server/profile 认领：不读，避免串
      localStorage.setItem(seenKey, "1");
      return "";
    }
    let val = localStorage.getItem(legacyDraftKey(sid)) || "";
    let fromUnscoped = false;
    if (!val) {
      const un = localStorage.getItem(unscopedDraftKey(sid));
      if (un) {
        val = un;
        fromUnscoped = true;
      }
    }
    if (val) {
      localStorage.setItem(scopedDraftKey(sid, sc), val);
      try {
        localStorage.setItem(legacyDraftKey(sid), val);
      } catch {}
      localStorage.setItem(ownerKey, sc);
      if (fromUnscoped) {
        // 无作用域的 ndraft 旧值已迁走：删掉，避免别的 scope 再捡到一份
        try {
          localStorage.removeItem(unscopedDraftKey(sid));
        } catch {}
      }
    } else if (!owner) {
      // 首次访问没有旧草稿也认领：防止本机写入的 legacy 镜像之后被其它 scope 当成"旧草稿"
      localStorage.setItem(ownerKey, sc);
    }
    localStorage.setItem(seenKey, "1");
    return val;
  } catch {
    return "";
  }
}

export function writeDraft(
  sid: string | null | undefined,
  value: string,
  scope?: string
): void {
  const sc = normScope(scope);
  const tag = tagOf(sid);
  const scopedKey = scopedDraftKey(sid, sc);
  const oldKey = legacyDraftKey(sid);
  try {
    if (value) {
      if (setDraftItem(scopedKey, value)) memoryDraft.delete(scopedKey);
      else memoryDraft.set(scopedKey, value);
      // 旧版面 App 兼容镜像（旧 UI 只认 hermes.draft.<sid>）
      setDraftItem(oldKey, value);
      try {
        if (!localStorage.getItem(OWNER_PREFIX + tag)) {
          localStorage.setItem(OWNER_PREFIX + tag, sc);
        }
      } catch {}
    } else {
      memoryDraft.delete(scopedKey);
      const prev = localStorage.getItem(scopedKey);
      localStorage.removeItem(scopedKey);
      const oldVal = localStorage.getItem(oldKey);
      const owner = localStorage.getItem(OWNER_PREFIX + tag) || "";
      // 旧 key 是本作用域的镜像（值一致 / 无归属 / 归属本作用域）才同步清掉，别人镜像的旧草稿不动
      if (oldVal != null && (oldVal === prev || !owner || owner === sc)) {
        localStorage.removeItem(oldKey);
      }
    }
  } catch {}
}
