/**
 * M3 会话列表纯逻辑（不依赖系统 Kit，可被 Node 测试）：
 * 搜索路径、置顶/今天/昨天/更早分组、扁平行、mutation-snapshot 解析、
 * PATCH / DELETE 请求体与本地更新。
 */
import { SessionItem } from '../model/Models';

export interface SessionGroup {
  key: string;
  title: string;
  sessions: SessionItem[];
}

export interface SessionListRow {
  key: string;
  kind: string;
  title: string;
  session?: SessionItem;
}

export interface MutationSnapshot {
  exists: boolean;
  revision: number;
  generation: number;
}

interface MutationSnapshotWire {
  exists?: boolean;
  runtime_revision?: number;
  runtime_generation?: number;
  revision?: number;
  generation?: number;
}

export interface SessionPatchWire {
  title?: string;
  pinned?: boolean;
  request_id: string;
  expected_revision: number;
  expected_generation: number;
  profile: string;
}

export const GROUP_PINNED = 'pinned';
export const GROUP_TODAY = 'today';
export const GROUP_YESTERDAY = 'yesterday';
export const GROUP_EARLIER = 'earlier';

/** GET /api/sessions 路径（profile 由 HubHttp includeProfile 统一追加）。 */
export function buildSessionsPath(query: string): string {
  const base: string = '/api/sessions?limit=100&order=recent&exclude_sources=cron';
  const q: string = query.trim();
  if (q.length === 0) {
    return base;
  }
  return base + '&q=' + encodeURIComponent(q);
}

export function sessionTimestampMs(session: SessionItem): number {
  let value: number = 0;
  if (session.last_active_at !== undefined && session.last_active_at > 0) {
    value = session.last_active_at;
  } else if (session.started_at !== undefined && session.started_at > 0) {
    value = session.started_at;
  }
  if (value > 0 && value < 100000000000) {
    value = value * 1000;
  }
  return value;
}

function sessionGroupKey(session: SessionItem, todayStartMs: number): string {
  if (session.pinned === true) {
    return GROUP_PINNED;
  }
  const ts: number = sessionTimestampMs(session);
  if (ts >= todayStartMs) {
    return GROUP_TODAY;
  }
  if (ts >= todayStartMs - 86400000) {
    return GROUP_YESTERDAY;
  }
  return GROUP_EARLIER;
}

function sortByTimeDesc(list: SessionItem[]): void {
  list.sort((a: SessionItem, b: SessionItem): number => sessionTimestampMs(b) - sessionTimestampMs(a));
}

/** 置顶 / 今天 / 昨天 / 更早；组内按时间倒序，空组不输出。 */
export function groupSessions(sessions: SessionItem[], nowMs: number): SessionGroup[] {
  const now: Date = new Date(nowMs);
  const todayStart: number = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const pinned: SessionItem[] = [];
  const today: SessionItem[] = [];
  const yesterday: SessionItem[] = [];
  const earlier: SessionItem[] = [];
  for (let i = 0; i < sessions.length; i++) {
    const s: SessionItem = sessions[i];
    const key: string = sessionGroupKey(s, todayStart);
    if (key === GROUP_PINNED) {
      pinned.push(s);
    } else if (key === GROUP_TODAY) {
      today.push(s);
    } else if (key === GROUP_YESTERDAY) {
      yesterday.push(s);
    } else {
      earlier.push(s);
    }
  }
  sortByTimeDesc(pinned);
  sortByTimeDesc(today);
  sortByTimeDesc(yesterday);
  sortByTimeDesc(earlier);
  const groups: SessionGroup[] = [];
  if (pinned.length > 0) {
    groups.push({ key: GROUP_PINNED, title: '置顶', sessions: pinned });
  }
  if (today.length > 0) {
    groups.push({ key: GROUP_TODAY, title: '今天', sessions: today });
  }
  if (yesterday.length > 0) {
    groups.push({ key: GROUP_YESTERDAY, title: '昨天', sessions: yesterday });
  }
  if (earlier.length > 0) {
    groups.push({ key: GROUP_EARLIER, title: '更早', sessions: earlier });
  }
  return groups;
}

/** 分组 → List 行（header + session），便于 ArkUI 单层 ForEach 渲染。 */
export function flattenSessionGroups(groups: SessionGroup[]): SessionListRow[] {
  const rows: SessionListRow[] = [];
  for (let i = 0; i < groups.length; i++) {
    const g: SessionGroup = groups[i];
    rows.push({ key: 'h:' + g.key, kind: 'header', title: g.title });
    for (let j = 0; j < g.sessions.length; j++) {
      const s: SessionItem = g.sessions[j];
      rows.push({ key: 's:' + g.key + ':' + s.id, kind: 'session', title: '', session: s });
    }
  }
  return rows;
}

export function sessionDisplayTitle(session: SessionItem): string {
  if (session.title !== undefined && session.title.trim().length > 0) {
    return session.title.trim();
  }
  return '未命名会话';
}

export function parseMutationSnapshot(body: string): MutationSnapshot {
  try {
    const wire: MutationSnapshotWire = JSON.parse(body) as MutationSnapshotWire;
    if (wire === null || wire === undefined) {
      return { exists: false, revision: 0, generation: 0 };
    }
    let revision: number = 0;
    if (typeof wire.runtime_revision === 'number') {
      revision = wire.runtime_revision;
    } else if (typeof wire.revision === 'number') {
      revision = wire.revision;
    }
    let generation: number = 0;
    if (typeof wire.runtime_generation === 'number') {
      generation = wire.runtime_generation;
    } else if (typeof wire.generation === 'number') {
      generation = wire.generation;
    }
    return {
      exists: wire.exists === true,
      revision: revision,
      generation: generation
    };
  } catch (err) {
    return { exists: false, revision: 0, generation: 0 };
  }
}

export function snapshotPath(sessionId: string): string {
  return '/api/sessions/' + encodeURIComponent(sessionId) + '/mutation-snapshot';
}

export function sessionItemPath(sessionId: string): string {
  return '/api/sessions/' + encodeURIComponent(sessionId);
}

export function newRequestId(nowMs: number, randomPart: number): string {
  return 'req_' + nowMs.toString(36) + '_' + Math.floor(Math.abs(randomPart)).toString(36);
}

/** PATCH body：title/pinned（按需）+ request_id / expected_revision / expected_generation / profile。 */
export function buildPatchBody(title: string | undefined, pinned: boolean | undefined,
  requestId: string, revision: number, generation: number, profile: string): string {
  const wire: SessionPatchWire = {
    request_id: requestId,
    expected_revision: revision,
    expected_generation: generation,
    profile: profile
  };
  if (title !== undefined) {
    wire.title = title.trim();
  }
  if (pinned !== undefined) {
    wire.pinned = pinned;
  }
  return JSON.stringify(wire);
}

/** DELETE 路径（query 带 request_id / expected_revision / expected_generation / keep_pinned=false / profile）。 */
export function buildDeletePath(sessionId: string, requestId: string, revision: number,
  generation: number, profile: string, keepPinned: boolean = false): string {
  return '/api/sessions/' + encodeURIComponent(sessionId) +
    '?request_id=' + encodeURIComponent(requestId) +
    '&expected_revision=' + revision.toString() +
    '&expected_generation=' + generation.toString() +
    '&keep_pinned=' + (keepPinned ? 'true' : 'false') +
    '&profile=' + encodeURIComponent(profile);
}

function cloneSession(s: SessionItem): SessionItem {
  return {
    id: s.id,
    title: s.title,
    message_count: s.message_count,
    running: s.running,
    last_active_at: s.last_active_at,
    started_at: s.started_at,
    source: s.source,
    model: s.model,
    profile: s.profile,
    pinned: s.pinned,
    archived: s.archived
  };
}

/** 本地更新（成功后调用）：改 title / pinned。 */
export function applySessionPatch(sessions: SessionItem[], sessionId: string,
  title: string | undefined, pinned: boolean | undefined): SessionItem[] {
  const out: SessionItem[] = [];
  for (let i = 0; i < sessions.length; i++) {
    const copy: SessionItem = cloneSession(sessions[i]);
    if (copy.id === sessionId) {
      if (title !== undefined) {
        copy.title = title.trim();
      }
      if (pinned !== undefined) {
        copy.pinned = pinned;
      }
    }
    out.push(copy);
  }
  return out;
}

export function applySessionDelete(sessions: SessionItem[], sessionId: string): SessionItem[] {
  const out: SessionItem[] = [];
  for (let i = 0; i < sessions.length; i++) {
    if (sessions[i].id !== sessionId) {
      out.push(cloneSession(sessions[i]));
    }
  }
  return out;
}
