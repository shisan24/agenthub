import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { asset } from '@kit.AssetStoreKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { util } from '@kit.ArkTS';
import { HostEntry, SessionItem } from '../model/Models';
import { hasUpstreamCookiesFor as cookieHeaderHasUpstream } from '../net/CookieJar';
import { draftStorageKey } from '../state/DraftStore';
import {
  NOTIFIED_LEDGER_MAX,
  notifiedKeysWith,
  parseNotifiedKeys,
  serializeNotifiedKeys
} from '../state/NotificationLogic';
import {
  PendingShare,
  SHARE_LEDGER_MAX,
  ShareLedgerEntry,
  appendShareLedgerEntry,
  evictedShareIds,
  parsePendingShare,
  parseShareLedger,
  serializePendingShare,
  serializeShareLedger,
  shareAppliedStorageKey,
  shareLedgerContains
} from '../state/ShareStore';
import {
  OutboxAppendResult,
  OutboxItem,
  appendOutboxItem,
  normalizeOutboxOnLoad,
  outboxStorageKey,
  parseOutbox,
  removeOutboxItem,
  serializeOutbox,
  updateOutboxStatus
} from '../state/OutboxStore';
import { normalizeThemeMode, resolveDarkMode, THEME_MODE_SYSTEM } from '../state/ThemeMode';
import {
  NotifyPrefs,
  defaultNotifyPrefs,
  encodeNotifyPref,
  parseNotifyPref
} from '../state/M7Logic';
import {
  SessionCacheEntry,
  parseSessionCacheEntries,
  readSessionCacheEntryFromStore,
  removeSessionCacheHostFromStore,
  upsertSessionCacheStore
} from '../state/M8Logic';
import {
  InboxCacheEntry,
  PendingInboxItem,
  parseInboxCacheEntries,
  readInboxCacheFromStore,
  removeInboxHostFromStore,
  upsertInboxCacheStore
} from '../state/M13Logic';

/**
 * 本地偏好存储：
 * - hosts_v1：电脑列表（JSON）
 * - current_host_v1：当前电脑 id
 * - Cookie（凭据）：存 @kit.AssetStoreKit（asset）加密存储，按 host 分 alias；
 *   preferences 里旧的 cookie_v1_<hostId> 在 init 时一次性迁移后删除。
 *
 * 约束：密码绝不落盘；Cookie 视为凭据，不打印到日志（只记录错误码/错误消息）。
 * 读/写/删异步化：setCookie / clearCookie / getCookieAsync 走 asset；
 * getCookie/hasCookie 读内存缓存（init 已从 asset 预热，供同步 UI 判断用）。
 */

const STORE_NAME = 'agenthub_native_prefs';
const KEY_HOSTS = 'hosts_v1';
const KEY_CURRENT = 'current_host_v1';
const KEY_THEME = 'theme_mode_v1';
const KEY_NOTIFY_ASK = 'notify_ask_v1';
const KEY_NOTIFY_DONE = 'notify_done_v1';
const KEY_NOTIF_LEDGER = 'notif_ledger_v1';
const KEY_SESSIONS_CACHE = 'sessions_cache_v1';
const KEY_INBOX_CACHE = 'inbox_cache_v1';
const KEY_SHARE_LEDGER = 'share_ledger_v1';
const KEY_SHARE_PENDING = 'share_pending_v1';
const COOKIE_PREFIX = 'cookie_v1_';
const ASSET_ALIAS_PREFIX = 'agenthub_cookie_v1_';

const DOMAIN = 0x0000;
const TAG = 'AgentHubPrefs';

const ASSET_ERR_NOT_FOUND = 24000002;

function encodeUtf8(text: string): Uint8Array {
  const encoder: util.TextEncoder = util.TextEncoder.create('utf-8');
  return encoder.encodeInto(text);
}

function decodeUtf8(bytes: Uint8Array): string {
  const decoder: util.TextDecoder = util.TextDecoder.create('utf-8', { fatal: false, ignoreBOM: true });
  return decoder.decodeToString(bytes);
}

function assetErrorCode(err: Object): number {
  if (err === undefined || err === null) {
    return -1;
  }
  const be: BusinessError = err as BusinessError;
  return typeof be.code === 'number' ? be.code : -1;
}

function logAssetError(action: string, err: Object): void {
  let code: number = -1;
  let msg: string = '';
  if (err !== undefined && err !== null) {
    const be: BusinessError = err as BusinessError;
    code = typeof be.code === 'number' ? be.code : -1;
    msg = typeof be.message === 'string' ? be.message : '';
  }
  // 绝不打印 Cookie 内容；只记录动作与错误码/消息
  hilog.warn(DOMAIN, TAG, 'cookie asset %{public}s failed code=%{public}d msg=%{public}s', action, code, msg);
}

export class Prefs {
  private static store: preferences.Preferences | null = null;
  private static cookieCache: Map<string, string> = new Map<string, string>();
  private static cookiesReady: boolean = false;
  private static cookieQueue: Promise<void> = Promise.resolve();

  static async init(context: common.Context): Promise<void> {
    if (Prefs.store === null) {
      Prefs.store = await preferences.getPreferences(context, STORE_NAME);
    }
    if (Prefs.cookiesReady) {
      return;
    }
    Prefs.cookiesReady = true;
    let hosts: HostEntry[] = [];
    try {
      hosts = await Prefs.loadHosts();
    } catch (err) {
      hosts = [];
    }
    await Prefs.migrateLegacyCookies(hosts);
    await Prefs.hydrateCookieCache(hosts);
    await Prefs.normalizeOutboxOnStart(hosts);
    Prefs.syncTheme();
  }

  /** 启动时把各电脑作用域里 pending/sending 的发件箱项归为 unknown（绝不自动重发）。 */
  private static async normalizeOutboxOnStart(hosts: HostEntry[]): Promise<void> {
    if (Prefs.store === null) {
      return;
    }
    for (let i = 0; i < hosts.length; i++) {
      const hostId: string = hosts[i].id;
      const profile: string = hosts[i].profile;
      if (hostId.length === 0) {
        continue;
      }
      const key: string = outboxStorageKey(hostId, profile);
      try {
        const raw: preferences.ValueType = Prefs.store.getSync(key, '');
        if (typeof raw !== 'string' || raw.length === 0) {
          continue;
        }
        const parsed: OutboxItem[] = parseOutbox(raw, false);
        const normalized: OutboxItem[] = normalizeOutboxOnLoad(parsed);
        if (serializeOutbox(normalized) !== raw) {
          Prefs.store.putSync(key, serializeOutbox(normalized));
        }
      } catch (err) {
        // 单个作用域损坏不影响启动
      }
    }
    try {
      await Prefs.store.flush();
    } catch (err) {
      // 忽略 flush 失败
    }
  }

  private static requireStore(): preferences.Preferences {
    if (Prefs.store === null) {
      throw new Error('Prefs 尚未初始化');
    }
    return Prefs.store;
  }

  static async loadHosts(): Promise<HostEntry[]> {
    let raw: preferences.ValueType = '[]';
    try {
      raw = Prefs.requireStore().getSync(KEY_HOSTS, '[]');
    } catch (err) {
      return [];
    }
    if (typeof raw !== 'string' || raw.length === 0) {
      return [];
    }
    try {
      const parsed: HostEntry[] = JSON.parse(raw) as HostEntry[];
      if (!Array.isArray(parsed)) {
        return [];
      }
      const result: HostEntry[] = [];
      for (let i = 0; i < parsed.length; i++) {
        const item: HostEntry = parsed[i];
        if (item === null || item === undefined) {
          continue;
        }
        const id: string = typeof item.id === 'string' ? item.id : '';
        const url: string = typeof item.url === 'string' ? item.url : '';
        if (id.length === 0 || url.length === 0) {
          continue;
        }
        const entry: HostEntry = {
          id: id,
          name: typeof item.name === 'string' && item.name.length > 0 ? item.name : url,
          url: url,
          username: typeof item.username === 'string' ? item.username : '',
          profile: typeof item.profile === 'string' && item.profile.length > 0 ? item.profile : 'default',
          lastUsed: typeof item.lastUsed === 'number' ? item.lastUsed : 0
        };
        result.push(entry);
      }
      return result;
    } catch (err) {
      return [];
    }
  }

  static async saveHosts(hosts: HostEntry[]): Promise<void> {
    const store: preferences.Preferences = Prefs.requireStore();
    store.putSync(KEY_HOSTS, JSON.stringify(hosts));
    await store.flush();
  }

  static getCurrentId(): string {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(KEY_CURRENT, '');
      return typeof raw === 'string' ? raw : '';
    } catch (err) {
      return '';
    }
  }

  static async setCurrentId(id: string): Promise<void> {
    const store: preferences.Preferences = Prefs.requireStore();
    store.putSync(KEY_CURRENT, id);
    await store.flush();
  }

  // ---------- Cookie（AssetStore 加密存储） ----------

  private static async readCookieAsset(hostId: string): Promise<string> {
    if (hostId.length === 0) {
      return '';
    }
    const query: asset.AssetMap = new Map<asset.Tag, asset.Value>();
    query.set(asset.Tag.ALIAS, encodeUtf8(ASSET_ALIAS_PREFIX + hostId));
    try {
      const res: Array<asset.AssetMap> = await asset.query(query);
      if (res.length === 0) {
        return '';
      }
      const secret: asset.Value | undefined = res[0].get(asset.Tag.SECRET);
      if (secret === undefined || secret === null || typeof secret === 'number' || typeof secret === 'boolean') {
        return '';
      }
      return decodeUtf8(secret as Uint8Array);
    } catch (err) {
      if (assetErrorCode(err) !== ASSET_ERR_NOT_FOUND) {
        logAssetError('read', err);
      }
      return '';
    }
  }

  private static async writeCookieAsset(hostId: string, cookieHeader: string): Promise<boolean> {
    if (hostId.length === 0) {
      return false;
    }
    const aliasValue: Uint8Array = encodeUtf8(ASSET_ALIAS_PREFIX + hostId);
    const removeQuery: asset.AssetMap = new Map<asset.Tag, asset.Value>();
    removeQuery.set(asset.Tag.ALIAS, aliasValue);
    try {
      await asset.remove(removeQuery);
    } catch (err) {
      // 条目不存在（24000002）属正常；其它删除错误不阻断后续 add
    }
    if (cookieHeader.length === 0) {
      return true;
    }
    const attrs: asset.AssetMap = new Map<asset.Tag, asset.Value>();
    attrs.set(asset.Tag.ALIAS, aliasValue);
    attrs.set(asset.Tag.SECRET, encodeUtf8(cookieHeader));
    attrs.set(asset.Tag.ACCESSIBILITY, asset.Accessibility.DEVICE_FIRST_UNLOCKED);
    try {
      await asset.add(attrs);
      return true;
    } catch (err) {
      logAssetError('write', err);
      return false;
    }
  }

  private static async deleteCookieAsset(hostId: string): Promise<void> {
    if (hostId.length === 0) {
      return;
    }
    const query: asset.AssetMap = new Map<asset.Tag, asset.Value>();
    query.set(asset.Tag.ALIAS, encodeUtf8(ASSET_ALIAS_PREFIX + hostId));
    try {
      await asset.remove(query);
    } catch (err) {
      if (assetErrorCode(err) !== ASSET_ERR_NOT_FOUND) {
        logAssetError('delete', err);
      }
    }
  }

  /** 一次性迁移：preferences 旧 cookie_v1_<hostId> → asset；成功后删除旧键。 */
  private static async migrateLegacyCookies(hosts: HostEntry[]): Promise<void> {
    if (Prefs.store === null) {
      return;
    }
    const store: preferences.Preferences = Prefs.store;
    for (let i = 0; i < hosts.length; i++) {
      const hostId: string = hosts[i].id;
      if (hostId.length === 0) {
        continue;
      }
      let legacy: string = '';
      try {
        const raw: preferences.ValueType = store.getSync(COOKIE_PREFIX + hostId, '');
        legacy = typeof raw === 'string' ? raw : '';
      } catch (err) {
        legacy = '';
      }
      if (legacy.length === 0) {
        continue;
      }
      let stored: string = await Prefs.readCookieAsset(hostId);
      if (stored.length === 0) {
        const ok: boolean = await Prefs.writeCookieAsset(hostId, legacy);
        if (!ok) {
          // asset 写入失败：保留旧键以便下次启动重试，并先用内存值保证本次登录可用
          Prefs.cookieCache.set(hostId, legacy);
          continue;
        }
        stored = legacy;
      }
      Prefs.cookieCache.set(hostId, stored);
      try {
        store.deleteSync(COOKIE_PREFIX + hostId);
      } catch (err) {
        // 删除旧键失败不影响使用；下次启动会重新迁移并再尝试删除
      }
    }
    try {
      await store.flush();
    } catch (err) {
      // 忽略 flush 失败（非敏感）
    }
  }

  /** 启动时从 asset 预热内存缓存，供同步 hasCookie/getCookie 使用。 */
  private static async hydrateCookieCache(hosts: HostEntry[]): Promise<void> {
    for (let i = 0; i < hosts.length; i++) {
      const hostId: string = hosts[i].id;
      if (hostId.length === 0) {
        continue;
      }
      const cached: string | undefined = Prefs.cookieCache.get(hostId);
      if (cached !== undefined && cached.length > 0) {
        continue;
      }
      const value: string = await Prefs.readCookieAsset(hostId);
      if (value.length > 0) {
        Prefs.cookieCache.set(hostId, value);
      }
    }
  }

  /**
   * 同步读取内存缓存的 Cookie 头（k=v; k2=v2）。
   * 属于凭据：不要打日志。异步场景优先用 getCookieAsync。
   */
  static getCookie(hostId: string): string {
    if (hostId.length === 0) {
      return '';
    }
    const cached: string | undefined = Prefs.cookieCache.get(hostId);
    return cached !== undefined ? cached : '';
  }

  /** 异步读取 Cookie：缓存未命中时查 AssetStore（并回填缓存）。 */
  static async getCookieAsync(hostId: string): Promise<string> {
    if (hostId.length === 0) {
      return '';
    }
    const cached: string | undefined = Prefs.cookieCache.get(hostId);
    if (cached !== undefined && cached.length > 0) {
      return cached;
    }
    const value: string = await Prefs.readCookieAsset(hostId);
    if (value.length > 0) {
      Prefs.cookieCache.set(hostId, value);
    }
    return value;
  }

  static hasCookie(hostId: string): boolean {
    return Prefs.getCookie(hostId).length > 0;
  }

  /**
   * 是否存在上游登录 Cookie（除 Hub 设备 Cookie `hermes_hub_device` 之外的非空 Cookie）。
   * 只配对未完成账号密码登录时返回 false（此时只有设备 Cookie）。
   */
  static hasUpstreamCookiesFor(hostId: string): boolean {
    return cookieHeaderHasUpstream(Prefs.getCookie(hostId));
  }

  private static enqueueCookieOp(op: () => Promise<void>): Promise<void> {
    const next: Promise<void> = Prefs.cookieQueue.then(op).catch((): void => {
      // 错误已在具体操作里记录非敏感日志；这里保证队列不中断
    });
    Prefs.cookieQueue = next;
    return next;
  }

  /**
   * 写 Cookie：先更新内存缓存（登录流程不阻塞），再异步写入 AssetStore。
   * 失败只记录非敏感错误（错误码/消息），不抛异常、不回退明文 preferences。
   */
  static setCookie(hostId: string, cookieHeader: string): Promise<void> {
    if (hostId.length === 0) {
      return Promise.resolve();
    }
    if (cookieHeader.length === 0) {
      return Prefs.clearCookie(hostId);
    }
    Prefs.cookieCache.set(hostId, cookieHeader);
    return Prefs.enqueueCookieOp(async (): Promise<void> => {
      const ok: boolean = await Prefs.writeCookieAsset(hostId, cookieHeader);
      if (ok) {
        // 清理旧 preferences 残留（迁移前写入或历史版本遗留）
        try {
          const store: preferences.Preferences | null = Prefs.store;
          if (store !== null) {
            store.deleteSync(COOKIE_PREFIX + hostId);
            await store.flush();
          }
        } catch (err) {
          // 忽略旧键清理失败
        }
      }
    });
  }

  static clearCookie(hostId: string): Promise<void> {
    if (hostId.length === 0) {
      return Promise.resolve();
    }
    Prefs.cookieCache.delete(hostId);
    return Prefs.enqueueCookieOp(async (): Promise<void> => {
      await Prefs.deleteCookieAsset(hostId);
      try {
        const store: preferences.Preferences | null = Prefs.store;
        if (store !== null) {
          store.deleteSync(COOKIE_PREFIX + hostId);
          await store.flush();
        }
      } catch (err) {
        // 忽略旧键清理失败
      }
    });
  }

  /** 删除电脑时清理其全部本地数据（Cookie、会话列表离线缓存等）。 */
  static async removeHostData(hostId: string): Promise<void> {
    await Prefs.clearCookie(hostId);
    await Prefs.clearSessionCacheForHost(hostId);
    await Prefs.clearInboxCacheForHost(hostId);
  }

  // ---------- 会话列表离线缓存（按 host+profile，≤200 条关键字段，无正文） ----------

  private static readSessionCacheRaw(): string {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(KEY_SESSIONS_CACHE, '');
      return typeof raw === 'string' ? raw : '';
    } catch (err) {
      return '';
    }
  }

  /** 读取该 host+profile 的缓存桶（含更新时间）；无缓存/损坏返回 null。 */
  static loadSessionCacheEntry(hostId: string, profile: string): SessionCacheEntry | null {
    const raw: string = Prefs.readSessionCacheRaw();
    if (raw.length === 0) {
      return null;
    }
    return readSessionCacheEntryFromStore(raw, hostId, profile);
  }

  /** 网络成功后整体替换该 host+profile 的缓存（最多 200 条）。 */
  static async saveSessionCache(hostId: string, profile: string, sessions: SessionItem[]): Promise<void> {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      const raw: string = Prefs.readSessionCacheRaw();
      const next: string = upsertSessionCacheStore(raw, hostId, profile, sessions, Date.now());
      store.putSync(KEY_SESSIONS_CACHE, next);
      await store.flush();
    } catch (err) {
      // 缓存写失败不影响在线列表
    }
  }

  /** 退出登录/删除电脑：清掉该电脑所有 profile 的会话列表缓存。 */
  static async clearSessionCacheForHost(hostId: string): Promise<void> {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      const raw: string = Prefs.readSessionCacheRaw();
      if (raw.length === 0) {
        return;
      }
      if (parseSessionCacheEntries(raw).length === 0) {
        store.deleteSync(KEY_SESSIONS_CACHE);
        await store.flush();
        return;
      }
      const next: string = removeSessionCacheHostFromStore(raw, hostId);
      store.putSync(KEY_SESSIONS_CACHE, next);
      await store.flush();
    } catch (err) {
      // 清理失败不阻塞退出/删除流程
    }
  }

  // ---------- 跨会话待办收件箱缓存（按 host+profile，≤100 条，无 raw 大正文） ----------

  private static readInboxCacheRaw(): string {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(KEY_INBOX_CACHE, '');
      return typeof raw === 'string' ? raw : '';
    } catch (err) {
      return '';
    }
  }

  /** 读取该 host+profile 的收件箱缓存（含更新时间）；无缓存/损坏返回 null。 */
  static loadInboxCache(hostId: string, profile: string): InboxCacheEntry | null {
    const raw: string = Prefs.readInboxCacheRaw();
    if (raw.length === 0) {
      return null;
    }
    return readInboxCacheFromStore(raw, hostId, profile);
  }

  /** 轮询成功后整体替换该 host+profile 的收件箱缓存（最多 100 条，剥离 raw）。 */
  static async saveInboxCache(hostId: string, profile: string, items: PendingInboxItem[]): Promise<void> {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      const raw: string = Prefs.readInboxCacheRaw();
      const next: string = upsertInboxCacheStore(raw, hostId, profile, items, Date.now());
      store.putSync(KEY_INBOX_CACHE, next);
      await store.flush();
    } catch (err) {
      // 缓存写失败不影响在线收件箱
    }
  }

  /** 退出登录/删除电脑：清掉该电脑所有 profile 的收件箱缓存。 */
  static async clearInboxCacheForHost(hostId: string): Promise<void> {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      const raw: string = Prefs.readInboxCacheRaw();
      if (raw.length === 0) {
        return;
      }
      if (parseInboxCacheEntries(raw).length === 0) {
        store.deleteSync(KEY_INBOX_CACHE);
        await store.flush();
        return;
      }
      const next: string = removeInboxHostFromStore(raw, hostId);
      store.putSync(KEY_INBOX_CACHE, next);
      await store.flush();
    } catch (err) {
      // 清理失败不阻塞退出/删除流程
    }
  }

  // ---------- 主题（跟随系统 / 浅 / 深；持久化） ----------

  static getThemeMode(): string {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(KEY_THEME, THEME_MODE_SYSTEM);
      return normalizeThemeMode(typeof raw === 'string' ? raw : THEME_MODE_SYSTEM);
    } catch (err) {
      return THEME_MODE_SYSTEM;
    }
  }

  static async setThemeMode(mode: string): Promise<void> {
    const store: preferences.Preferences = Prefs.requireStore();
    store.putSync(KEY_THEME, normalizeThemeMode(mode));
    await store.flush();
    Prefs.syncTheme();
  }

  /** 按已存模式 + AppStorage.systemDark 更新 AppStorage.themeMode / isDark。 */
  static syncTheme(): void {
    const mode: string = Prefs.getThemeMode();
    const sysDark: boolean | undefined = AppStorage.get<boolean>('systemDark');
    const dark: boolean = resolveDarkMode(mode, sysDark === true);
    AppStorage.setOrCreate<string>('themeMode', mode);
    AppStorage.setOrCreate<boolean>('isDark', dark);
  }

  // ---------- 通知偏好（审批/澄清、完成；默认开；持久化 '1'/'0'） ----------

  static loadNotifyPrefs(): NotifyPrefs {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      const rawAsk: preferences.ValueType = store.getSync(KEY_NOTIFY_ASK, '1');
      const rawDone: preferences.ValueType = store.getSync(KEY_NOTIFY_DONE, '1');
      const ask: boolean = parseNotifyPref(typeof rawAsk === 'string' ? rawAsk : '1');
      const done: boolean = parseNotifyPref(typeof rawDone === 'string' ? rawDone : '1');
      const prefs: NotifyPrefs = { ask: ask, done: done };
      return prefs;
    } catch (err) {
      return defaultNotifyPrefs();
    }
  }

  static async setNotifyAskEnabled(enabled: boolean): Promise<boolean> {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      store.putSync(KEY_NOTIFY_ASK, encodeNotifyPref(enabled));
      await store.flush();
      return Prefs.loadNotifyPrefs().ask === enabled;
    } catch (err) {
      return false;
    }
  }

  static async setNotifyDoneEnabled(enabled: boolean): Promise<boolean> {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      store.putSync(KEY_NOTIFY_DONE, encodeNotifyPref(enabled));
      await store.flush();
      return Prefs.loadNotifyPrefs().done === enabled;
    } catch (err) {
      return false;
    }
  }

  // ---------- 草稿（非凭据，按 hostId + profile + sessionId 作用域） ----------

  static getDraft(hostId: string, profile: string, sessionId: string): string {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(draftStorageKey(hostId, profile, sessionId), '');
      return typeof raw === 'string' ? raw : '';
    } catch (err) {
      return '';
    }
  }

  static async saveDraft(hostId: string, profile: string, sessionId: string, text: string): Promise<void> {
    const store: preferences.Preferences = Prefs.requireStore();
    const key: string = draftStorageKey(hostId, profile, sessionId);
    if (text.length === 0) {
      store.deleteSync(key);
    } else {
      store.putSync(key, text);
    }
    await store.flush();
  }

  static async clearDraft(hostId: string, profile: string, sessionId: string): Promise<void> {
    await Prefs.saveDraft(hostId, profile, sessionId, '');
  }

  // ---------- 发件箱（按 hostId + profile 作用域；非凭据） ----------

  static loadOutbox(hostId: string, profile: string): OutboxItem[] {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(outboxStorageKey(hostId, profile), '');
      if (typeof raw !== 'string' || raw.length === 0) {
        return [];
      }
      return parseOutbox(raw, false);
    } catch (err) {
      return [];
    }
  }

  static async saveOutbox(hostId: string, profile: string, items: OutboxItem[]): Promise<void> {
    const store: preferences.Preferences = Prefs.requireStore();
    store.putSync(outboxStorageKey(hostId, profile), serializeOutbox(items));
    await store.flush();
  }

  /**
   * 发送前先落盘：追加 pending 项。返回 { added, full }：
   * - 同 submission_id 幂等（added=false, full=false）
   * - 200 上限拒绝新项（added=false, full=true），旧项不动
   */
  static async appendOutbox(hostId: string, profile: string, item: OutboxItem): Promise<OutboxAppendResult> {
    const current: OutboxItem[] = Prefs.loadOutbox(hostId, profile);
    const result: OutboxAppendResult = appendOutboxItem(current, item);
    if (result.added) {
      await Prefs.saveOutbox(hostId, profile, result.items);
    }
    return result;
  }

  static async updateOutboxStatus(hostId: string, profile: string, submissionId: string,
    status: string, errorText: string = ''): Promise<OutboxItem[]> {
    const current: OutboxItem[] = Prefs.loadOutbox(hostId, profile);
    const next: OutboxItem[] = updateOutboxStatus(current, submissionId, status, errorText);
    await Prefs.saveOutbox(hostId, profile, next);
    return next;
  }

  static async removeOutbox(hostId: string, profile: string, submissionId: string): Promise<OutboxItem[]> {
    const current: OutboxItem[] = Prefs.loadOutbox(hostId, profile);
    const next: OutboxItem[] = removeOutboxItem(current, submissionId);
    await Prefs.saveOutbox(hostId, profile, next);
    return next;
  }

  // ---------- 本地通知去重账本（键列表，不含正文/命令） ----------

  static loadNotifiedKeys(): string[] {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(KEY_NOTIF_LEDGER, '');
      return typeof raw === 'string' ? parseNotifiedKeys(raw) : [];
    } catch (err) {
      return [];
    }
  }

  static async appendNotifiedKey(key: string): Promise<void> {
    if (key.length === 0) {
      return;
    }
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      const next: string[] = notifiedKeysWith(Prefs.loadNotifiedKeys(), key, NOTIFIED_LEDGER_MAX);
      store.putSync(KEY_NOTIF_LEDGER, serializeNotifiedKeys(next));
      await store.flush();
    } catch (err) {
      // 去重账本写失败不阻塞通知展示
    }
  }

  // ---------- 分享账本 / pending share（非凭据） ----------

  static loadShareLedger(): ShareLedgerEntry[] {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(KEY_SHARE_LEDGER, '');
      return typeof raw === 'string' ? parseShareLedger(raw) : [];
    } catch (err) {
      return [];
    }
  }

  /** 已应用过（单条标记或 60 条账本命中）→ 重投只补 ACK，不二次追加。 */
  static shareApplied(shareId: string): boolean {
    if (shareId.length === 0) {
      return false;
    }
    const markerKey: string = shareAppliedStorageKey(shareId);
    if (markerKey.length > 0) {
      try {
        const marker: preferences.ValueType = Prefs.requireStore().getSync(markerKey, '');
        if (marker === '1') {
          return true;
        }
      } catch (err) {
        // 回退查账本
      }
    }
    return shareLedgerContains(Prefs.loadShareLedger(), shareId);
  }

  /** 写单条标记 + 账本（最多 60 条，淘汰旧项同时删标记），读回校验；失败返回 false。 */
  static async markShareApplied(entry: ShareLedgerEntry): Promise<boolean> {
    const markerKey: string = shareAppliedStorageKey(entry.shareId);
    if (markerKey.length === 0) {
      return false;
    }
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      const before: ShareLedgerEntry[] = Prefs.loadShareLedger();
      const next: ShareLedgerEntry[] = appendShareLedgerEntry(before, entry, SHARE_LEDGER_MAX);
      const evicted: string[] = evictedShareIds(before, next);
      store.putSync(markerKey, '1');
      for (let i = 0; i < evicted.length; i++) {
        const oldKey: string = shareAppliedStorageKey(evicted[i]);
        if (oldKey.length > 0) {
          store.deleteSync(oldKey);
        }
      }
      store.putSync(KEY_SHARE_LEDGER, serializeShareLedger(next));
      await store.flush();
      const readBack: preferences.ValueType = store.getSync(markerKey, '');
      return readBack === '1' && shareLedgerContains(Prefs.loadShareLedger(), entry.shareId);
    } catch (err) {
      return false;
    }
  }

  static loadPendingShare(): PendingShare | null {
    try {
      const raw: preferences.ValueType = Prefs.requireStore().getSync(KEY_SHARE_PENDING, '');
      return typeof raw === 'string' ? parsePendingShare(raw) : null;
    } catch (err) {
      return null;
    }
  }

  static async savePendingShare(pending: PendingShare): Promise<void> {
    const store: preferences.Preferences = Prefs.requireStore();
    store.putSync(KEY_SHARE_PENDING, serializePendingShare(pending));
    await store.flush();
  }

  static async clearPendingShare(): Promise<void> {
    try {
      const store: preferences.Preferences = Prefs.requireStore();
      store.deleteSync(KEY_SHARE_PENDING);
      await store.flush();
    } catch (err) {
      // 忽略清理失败（下次相同 shareId 由账本兜底去重）
    }
  }
}
