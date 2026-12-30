/**
 * M3 草稿作用域纯逻辑（不依赖系统 Kit，可被 tools/m3-logic-tests.mjs 直接测试）。
 * 作用域 = hostId + profile + sessionId：切会话 / 切机 / 切 Profile 互不串。
 */

export function normalizeProfile(profile: string): string {
  const p: string = profile.trim();
  return p.length > 0 ? p : 'default';
}

export function normalizeScopeId(value: string): string {
  const s: string = value.trim();
  return s.length > 0 ? s : 'default';
}

/** 新会话（分享新建目标）草稿槽位；建会话成功后迁到真实 sessionId。 */
export const NEW_SESSION_DRAFT_SID = '__new__';

export interface NewDraftMovePlan {
  write: boolean;
  clearNew: boolean;
  text: string;
}

/**
 * 新会话草稿迁移决策（对齐 Web）：仅在建会话成功、__new__ 非空且目标会话没有非空草稿时迁移；
 * 否则不覆盖目标、不清 __new__（失败不丢草稿）。
 */
export function planNewSessionDraftMove(newDraft: string, existingDraft: string, created: boolean): NewDraftMovePlan {
  if (!created) {
    return { write: false, clearNew: false, text: '' };
  }
  if (newDraft.length === 0) {
    return { write: false, clearNew: false, text: '' };
  }
  if (existingDraft.trim().length > 0) {
    return { write: false, clearNew: false, text: '' };
  }
  return { write: true, clearNew: true, text: newDraft };
}

/** 草稿作用域键：hostId:profile:sessionId */
export function draftScopeKey(hostId: string, profile: string, sessionId: string): string {
  return normalizeScopeId(hostId) + ':' + normalizeProfile(profile) + ':' + normalizeScopeId(sessionId);
}

/** preferences 存储键（只存非凭据的输入文本）。 */
export function draftStorageKey(hostId: string, profile: string, sessionId: string): string {
  return 'ndraft_v1_' + draftScopeKey(hostId, profile, sessionId);
}

/**
 * 分享入站追加草稿：旧草稿保留，新内容追加末尾（空行分隔，不覆盖）。
 * 已有草稿以换行结尾时不重复补空行；空分享文本不改动原草稿。
 */
export function appendDraftText(existing: string, addition: string): string {
  if (addition.length === 0) {
    return existing;
  }
  if (existing.length === 0) {
    return addition;
  }
  const tail: string = existing.charAt(existing.length - 1);
  const separator: string = tail === '\n' ? '\n' : '\n\n';
  return existing + separator + addition;
}
