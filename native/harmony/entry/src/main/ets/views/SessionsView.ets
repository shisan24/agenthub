import { http } from '@kit.NetworkKit';
import { HostEntry, SessionItem, SessionsResponse, formatSessionTime } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import { createSessionForHost, migrateNewSessionDraft, SessionCreateOutcome } from '../state/SessionCreator';
import { SessionCacheEntry } from '../state/M8Logic';
import {
  PeerGroupRow,
  PeerResult,
  PeerSessionRow,
  buildPeerGroups,
  normalizePeersResponse,
  peerLimit,
  peerNetworkError,
  peerSectionNote,
  peerSectionState
} from '../state/M16Logic';
import {
  SEARCH_DEBOUNCE_MS,
  SEARCH_ERR_FALLBACK,
  SEARCH_KIND_OK,
  SEARCH_LIMIT_DEFAULT,
  SEARCH_NOTE_LOADING,
  SEARCH_SECTION_TITLE,
  SEARCH_STATE_ERROR,
  SEARCH_STATE_LOADING,
  SEARCH_STATE_OK,
  SearchHit,
  SearchParse,
  parseSearchResponse,
  searchFailureText,
  searchHitKey,
  searchHitTitle,
  searchNetworkError,
  searchSectionState
} from '../state/M18Logic';
import {
  MutationSnapshot,
  SessionListRow,
  applySessionDelete,
  applySessionPatch,
  buildDeletePath,
  buildPatchBody,
  buildSessionsPath,
  flattenSessionGroups,
  groupSessions,
  newRequestId,
  parseMutationSnapshot,
  sessionDisplayTitle,
  sessionItemPath,
  snapshotPath
} from '../state/SessionList';
import {
  RADIUS,
  SIZES,
  SPACING,
  THEME_BODY,
  THEME_CAPTION,
  THEME_ROW,
  THEME_SECTION,
  ThemeTokens,
  tokensFor
} from '../theme/Tokens';

interface MutationPrep {
  host: HostEntry;
  cookie: string;
  snapshot: MutationSnapshot;
}

/**
 * 会话列表页（M3 增强）：
 * - 搜索框 300ms 防抖 → GET /api/sessions?limit=100&order=recent&exclude_sources=cron&q=<q>&profile=…
 *   请求序号守卫：旧响应不覆盖新结果
 * - 分组：置顶 / 今天 / 昨天 / 更早
 * - 行菜单：置顶/取消置顶、重命名、删除（二次确认）
 * - 写操作前 GET /api/sessions/{id}/mutation-snapshot 取 revision/generation，
 *   再 PATCH（title/pinned + request_id/expected_revision/expected_generation/profile）
 *   或 DELETE（query）；409 提示并刷新
 * - 成功后本地更新（不整表重拉）
 */
@Component
export struct SessionsView {
  @Prop @Watch('onHostChanged') hostId: string = '';
  @Prop @Watch('onRefreshKeyChanged') refreshKey: number = 0;
  @StorageProp('isDark') isDark: boolean = false;

  onNeedHost: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onOpenSession: (sessionId: string, title: string) => void = (sessionId: string, title: string) => {
    sessionId.length;
    title.length;
  };
  /** M16：打开其他电脑会话的只读正文页（peerKey=peerId 或 name）。 */
  onOpenPeer: (peerKey: string, peerName: string, sessionId: string, title: string) => void =
    (peerKey: string, peerName: string, sessionId: string, title: string) => {
      peerKey.length;
      peerName.length;
      sessionId.length;
      title.length;
    };

  @State loading: boolean = false;
  @State sessions: SessionItem[] = [];
  @State rows: SessionListRow[] = [];
  @State errorText: string = '';
  @State expired: boolean = false;
  @State cacheNotice: string = '';
  @State missingHost: boolean = false;
  @State missingCookie: boolean = false;
  @State hostName: string = '';
  @State hostOrigin: string = '';
  @State hostProfile: string = 'default';
  @State searchText: string = '';
  @State appliedQuery: string = '';
  @State actionNotice: string = '';
  @State menuFor: string = '';
  @State renameFor: string = '';
  @State renameText: string = '';
  @State deleteFor: string = '';
  @State mutatingId: string = '';
  @State creating: boolean = false;
  // M16：其他电脑（Hub peers）只读会话区
  @State peerLoading: boolean = false;
  @State peerKind: string = '';
  @State peerError: string = '';
  @State peerGroups: PeerGroupRow[] = [];
  // M18：会话全文搜索（消息内容匹配）
  @State searchBusy: boolean = false;
  @State searchErrorText: string = '';
  @State searchHits: SearchHit[] = [];

  private loadSeq: number = 0;
  private peerSeq: number = 0;
  private searchSeq: number = 0;
  private searchTimer: number = -1;
  private searchRemoteTimer: number = -1;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    this.load(true);
  }

  onHostChanged(): void {
    this.cancelSearchTimer();
    this.searchText = '';
    this.appliedQuery = '';
    this.sessions = [];
    this.rows = [];
    this.cacheNotice = '';
    this.menuFor = '';
    this.renameFor = '';
    this.deleteFor = '';
    this.actionNotice = '';
    this.resetPeers();
    this.resetRemoteSearch();
    this.load(true);
  }

  onRefreshKeyChanged(): void {
    this.load(true);
  }

  aboutToDisappear(): void {
    this.cancelSearchTimer();
  }

  private cancelSearchTimer(): void {
    if (this.searchTimer !== -1) {
      clearTimeout(this.searchTimer);
      this.searchTimer = -1;
    }
    if (this.searchRemoteTimer !== -1) {
      clearTimeout(this.searchRemoteTimer);
      this.searchRemoteTimer = -1;
    }
  }

  private onSearchChange(value: string): void {
    this.searchText = value;
    this.cancelSearchTimer();
    this.searchTimer = setTimeout((): void => {
      this.searchTimer = -1;
      this.appliedQuery = value.trim();
      this.load(true);
    }, 300);
    // M18：远端全文搜索（340ms 防抖；旧请求序号失效，旧响应丢弃；空词立即隐藏）
    const q: string = value.trim();
    if (q.length === 0) {
      this.resetRemoteSearch();
      return;
    }
    this.resetRemoteSearch();
    this.searchBusy = true;
    this.searchRemoteTimer = setTimeout((): void => {
      this.searchRemoteTimer = -1;
      this.startRemoteSearch(q);
    }, SEARCH_DEBOUNCE_MS);
  }

  private clearSearch(): void {
    this.cancelSearchTimer();
    this.searchText = '';
    this.appliedQuery = '';
    this.resetRemoteSearch();
    this.load(true);
  }

  private async findHost(): Promise<HostEntry | undefined> {
    const hosts: HostEntry[] = await Prefs.loadHosts();
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.hostId) {
        return hosts[i];
      }
    }
    return undefined;
  }

  /** http.RequestMethod.PATCH 在本 SDK 标注 API 26；旧设备无该枚举成员时退回字符串 'PATCH'（运行期 UNVERIFIED）。 */
  private patchMethod(): http.RequestMethod {
    if (http.RequestMethod.PATCH !== undefined) {
      return http.RequestMethod.PATCH;
    }
    return 'PATCH' as http.RequestMethod;
  }

  private rebuildRows(): void {
    this.rows = flattenSessionGroups(groupSessions(this.sessions, Date.now()));
  }

  private async load(force: boolean): Promise<void> {
    if (this.loading && !force) {
      return;
    }
    const seq: number = ++this.loadSeq;
    this.loading = true;
    this.errorText = '';
    this.expired = false;
    this.missingHost = false;
    this.missingCookie = false;

    if (this.hostId.length === 0) {
      if (seq === this.loadSeq) {
        this.loading = false;
        this.sessions = [];
        this.rows = [];
        this.missingHost = true;
      }
      return;
    }
    const host: HostEntry | undefined = await this.findHost();
    if (seq !== this.loadSeq) {
      return;
    }
    if (host === undefined) {
      this.loading = false;
      this.sessions = [];
      this.rows = [];
      this.missingHost = true;
      return;
    }
    this.hostName = host.name;
    this.hostOrigin = host.url;
    this.hostProfile = host.profile;
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (seq !== this.loadSeq) {
      return;
    }
    if (cookie.length === 0) {
      this.loading = false;
      this.missingCookie = true;
      return;
    }
    // M16：并行加载其他电脑只读会话（独立请求序号与状态，不影响本地列表）
    this.loadPeers(host, cookie);
    // M8：先显示该 host+profile 的离线缓存（仅未搜索时），再发网络请求替换
    if (this.appliedQuery.length === 0 && this.sessions.length === 0) {
      const cached: SessionCacheEntry | null = Prefs.loadSessionCacheEntry(host.id, host.profile);
      if (cached !== null && cached.sessions.length > 0) {
        this.sessions = cached.sessions;
        this.rebuildRows();
        const atText: string = formatSessionTime(cached.at);
        this.cacheNotice = '离线缓存 · 更新于 ' + (atText.length > 0 ? atText : '—');
      }
    }
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: buildSessionsPath(this.appliedQuery),
      profile: host.profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    // 旧响应不覆盖新结果（搜索防抖 / 快速切机 / 连续刷新）
    if (seq !== this.loadSeq) {
      return;
    }
    this.loading = false;
    if (!res.reached) {
      this.handleLoadFailure('加载失败：' + describeNetworkError(res));
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      if (this.sessions.length > 0 && this.appliedQuery.length === 0) {
        this.cacheNotice = '登录已过期 · 显示离线缓存，请重新登录';
      } else {
        this.errorText = '登录已过期，请重新登录';
      }
      return;
    }
    if (res.status === 403) {
      this.handleLoadFailure('Hub 拒绝了访问（HTTP 403，可能不支持该路径或来源校验失败）');
      return;
    }
    if (res.status === 502) {
      this.handleLoadFailure('电脑上的 Hermes 网关未运行（HTTP 502）');
      return;
    }
    if (res.status !== 200) {
      this.handleLoadFailure('加载会话失败（HTTP ' + res.status.toString() + '）');
      return;
    }
    if (res.cookies.length > 0) {
      const merged: string = mergeCookieHeader(cookie, res.cookies);
      if (merged !== cookie) {
        await Prefs.setCookie(host.id, merged);
      }
    }
    try {
      const data: SessionsResponse = JSON.parse(res.body) as SessionsResponse;
      const list: SessionItem[] = [];
      if (data.sessions !== undefined && data.sessions !== null) {
        for (let i = 0; i < data.sessions.length; i++) {
          const s: SessionItem = data.sessions[i];
          if (s !== undefined && s !== null && typeof s.id === 'string' && s.id.length > 0) {
            list.push(s);
          }
        }
      }
      this.sessions = list;
      this.rebuildRows();
      this.cacheNotice = '';
      this.errorText = '';
      // M8：网络成功替换写缓存（只缓存未筛选的完整列表；≤200 条关键字段）
      if (this.appliedQuery.length === 0) {
        await Prefs.saveSessionCache(host.id, host.profile, list);
      }
    } catch (err) {
      this.handleLoadFailure('会话数据解析失败');
    }
  }

  /** 网络失败：有缓存则保留列表并显示离线提示；无缓存才出错误页。 */
  private handleLoadFailure(message: string): void {
    if (this.sessions.length > 0 && this.appliedQuery.length === 0) {
      this.errorText = '';
      this.cacheNotice = '离线：' + message + ' · 显示上次缓存';
      return;
    }
    this.errorText = message;
  }

  // ---------- M16：其他电脑（Hub peers）只读会话 ----------

  private resetPeers(): void {
    this.peerSeq++;
    this.peerLoading = false;
    this.peerKind = '';
    this.peerError = '';
    this.peerGroups = [];
  }

  private async loadPeers(host: HostEntry, cookie: string): Promise<void> {
    const seq: number = ++this.peerSeq;
    const query: string = this.appliedQuery;
    this.peerLoading = true;
    this.peerError = '';
    const res: HubResponse = await HubHttp.peersSessions(host.url, host.profile, cookie, query,
      peerLimit(query));
    if (seq !== this.peerSeq) {
      return;
    }
    this.peerLoading = false;
    let result: PeerResult;
    if (!res.reached) {
      result = peerNetworkError(describeNetworkError(res));
    } else {
      let body: Object | null = null;
      try {
        body = JSON.parse(res.body) as Object;
      } catch (err) {
        body = null;
      }
      result = normalizePeersResponse(res.status, body);
    }
    this.applyPeerResult(result, query);
  }

  private applyPeerResult(result: PeerResult, query: string): void {
    const localIds: string[] = [];
    for (let i = 0; i < this.sessions.length; i++) {
      localIds.push(this.sessions[i].id);
    }
    const state: string = peerSectionState(result, query, localIds);
    this.peerKind = state;
    this.peerError = peerSectionNote(state, result);
    this.peerGroups = buildPeerGroups(result, query, localIds);
  }

  private peerSectionVisible(): boolean {
    return this.peerLoading || (this.peerKind.length > 0 && this.peerKind !== 'empty');
  }

  private peerGroupKey(g: PeerGroupRow): string {
    return g.key + '|' + (g.ok ? '1' : '0') + '|' + g.stateLabel + '|' + g.sessions.length.toString() +
      '|' + (g.sessions.length > 0 ? g.sessions[0].id : '');
  }

  // ---------- M18：会话全文搜索（消息内容匹配） ----------

  /** 清空远端搜索结果并使在途请求失效（序号递增 → 旧响应丢弃）。 */
  private resetRemoteSearch(): void {
    this.searchSeq++;
    this.searchBusy = false;
    this.searchErrorText = '';
    this.searchHits = [];
  }

  private async startRemoteSearch(query: string): Promise<void> {
    const q: string = query.trim();
    const seq: number = ++this.searchSeq;
    this.searchHits = [];
    this.searchErrorText = '';
    if (q.length === 0) {
      this.searchBusy = false;
      return;
    }
    this.searchBusy = true;
    const host: HostEntry | undefined = await this.findHost();
    if (seq !== this.searchSeq) {
      return;
    }
    if (host === undefined) {
      this.searchBusy = false;
      return;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (seq !== this.searchSeq) {
      return;
    }
    if (cookie.length === 0) {
      // 未登录：主列表已有登录引导，搜索区静默隐藏（不报全文搜索失败）
      this.searchBusy = false;
      return;
    }
    const res: HubResponse = await HubHttp.searchSessions(host.url, host.profile, cookie, q,
      SEARCH_LIMIT_DEFAULT);
    // 旧响应不覆盖新结果（继续输入 / 清除 / 重试 / 切机）
    if (seq !== this.searchSeq) {
      return;
    }
    this.searchBusy = false;
    if (!res.reached) {
      this.searchHits = [];
      this.searchErrorText = searchNetworkError();
      return;
    }
    const parsed: SearchParse = parseSearchResponse(res.status, res.body);
    if (parsed.kind === SEARCH_KIND_OK) {
      this.searchHits = parsed.hits;
      this.searchErrorText = '';
      return;
    }
    this.searchHits = [];
    this.searchErrorText = searchFailureText(parsed.kind, parsed.error);
  }

  private retryRemoteSearch(): void {
    const q: string = this.searchText.trim();
    if (q.length === 0) {
      return;
    }
    this.startRemoteSearch(q);
  }

  /** 搜索区状态：''（隐藏）/ loading / error / ok。空结果不显示。 */
  private remoteSearchState(): string {
    return searchSectionState(this.searchText.trim(), this.searchBusy, this.searchErrorText,
      this.searchHits.length);
  }

  private knownSessionTitle(sessionId: string): string {
    for (let i = 0; i < this.sessions.length; i++) {
      if (this.sessions[i].id === sessionId) {
        return sessionDisplayTitle(this.sessions[i]);
      }
    }
    return '';
  }

  private openSearchHit(hit: SearchHit): void {
    const title: string = searchHitTitle(hit, this.knownSessionTitle(hit.sessionId));
    this.onOpenSession(hit.sessionId, title);
  }

  private persistCache(): void {
    if (this.hostId.length === 0 || this.appliedQuery.length > 0) {
      return;
    }
    const hostId: string = this.hostId;
    const profile: string = this.hostProfile;
    Prefs.saveSessionCache(hostId, profile, this.sessions).catch((): void => {
      // 缓存写失败不影响在线操作
    });
  }

  private sessionTime(session: SessionItem): string {
    const active: number | undefined = session.last_active_at;
    if (active !== undefined && active > 0) {
      const formatted: string = formatSessionTime(active);
      if (formatted.length > 0) {
        return formatted;
      }
    }
    return formatSessionTime(session.started_at);
  }

  // ---------- 写操作：mutation-snapshot → PATCH / DELETE ----------

  private async prepareMutation(sessionId: string): Promise<MutationPrep | null> {
    const host: HostEntry | undefined = await this.findHost();
    if (host === undefined) {
      this.actionNotice = '操作失败：当前电脑不存在';
      return null;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return null;
    }
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: snapshotPath(sessionId),
      profile: host.profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    if (!res.reached) {
      this.actionNotice = '读取会话版本失败：' + describeNetworkError(res);
      return null;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return null;
    }
    if (res.status !== 200) {
      this.actionNotice = '读取会话版本失败（HTTP ' + res.status.toString() + '）';
      return null;
    }
    const snap: MutationSnapshot = parseMutationSnapshot(res.body);
    return { host: host, cookie: cookie, snapshot: snap };
  }

  /** 处理 PATCH/DELETE 回执：409 提示并刷新；成功才本地更新。返回是否成功。 */
  private async handleWriteResponse(res: HubResponse, label: string, applyLocal: () => void): Promise<boolean> {
    if (!res.reached) {
      this.actionNotice = label + '失败：' + describeNetworkError(res);
      return false;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return false;
    }
    if (res.status === 409) {
      this.actionNotice = '会话已在别处被修改（HTTP 409），已刷新列表，请重试';
      this.load(true);
      return false;
    }
    if (res.status === 404 && label === '删除') {
      // 已不存在视为幂等成功
      applyLocal();
      this.persistCache();
      this.actionNotice = '会话已不存在，已从列表移除';
      return true;
    }
    if (res.status < 200 || res.status >= 300) {
      this.actionNotice = label + '失败（HTTP ' + res.status.toString() + '）';
      return false;
    }
    applyLocal();
    this.persistCache();
    this.actionNotice = label + '成功';
    return true;
  }

  private async togglePin(session: SessionItem): Promise<void> {
    if (this.mutatingId.length > 0) {
      return;
    }
    this.mutatingId = session.id;
    this.menuFor = '';
    this.actionNotice = '';
    const prep: MutationPrep | null = await this.prepareMutation(session.id);
    if (prep === null) {
      this.mutatingId = '';
      return;
    }
    const nextPinned: boolean = session.pinned !== true;
    const requestId: string = newRequestId(Date.now(), Math.floor(Math.random() * 1679616));
    const body: string = buildPatchBody(undefined, nextPinned, requestId,
      prep.snapshot.revision, prep.snapshot.generation, prep.host.profile);
    const req: HubRequest = {
      origin: prep.host.url,
      method: this.patchMethod(),
      path: sessionItemPath(session.id),
      profile: prep.host.profile,
      cookie: prep.cookie,
      jsonBody: body,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    await this.handleWriteResponse(res, nextPinned ? '置顶' : '取消置顶', (): void => {
      this.sessions = applySessionPatch(this.sessions, session.id, undefined, nextPinned);
      this.rebuildRows();
    });
    this.mutatingId = '';
  }

  private async renameSession(session: SessionItem): Promise<void> {
    if (this.mutatingId.length > 0) {
      return;
    }
    const title: string = this.renameText.trim();
    if (title.length === 0) {
      this.actionNotice = '标题不能为空';
      return;
    }
    this.mutatingId = session.id;
    this.actionNotice = '';
    const prep: MutationPrep | null = await this.prepareMutation(session.id);
    if (prep === null) {
      this.mutatingId = '';
      return;
    }
    const requestId: string = newRequestId(Date.now(), Math.floor(Math.random() * 1679616));
    const body: string = buildPatchBody(title, undefined, requestId,
      prep.snapshot.revision, prep.snapshot.generation, prep.host.profile);
    const req: HubRequest = {
      origin: prep.host.url,
      method: this.patchMethod(),
      path: sessionItemPath(session.id),
      profile: prep.host.profile,
      cookie: prep.cookie,
      jsonBody: body,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    const ok: boolean = await this.handleWriteResponse(res, '重命名', (): void => {
      this.sessions = applySessionPatch(this.sessions, session.id, title, undefined);
      this.renameFor = '';
      this.renameText = '';
      this.rebuildRows();
    });
    if (!ok && res.status === 409) {
      this.renameFor = '';
    }
    this.mutatingId = '';
  }

  private async deleteSession(session: SessionItem): Promise<void> {
    if (this.mutatingId.length > 0) {
      return;
    }
    this.mutatingId = session.id;
    this.actionNotice = '';
    const prep: MutationPrep | null = await this.prepareMutation(session.id);
    if (prep === null) {
      this.mutatingId = '';
      return;
    }
    const requestId: string = newRequestId(Date.now(), Math.floor(Math.random() * 1679616));
    const path: string = buildDeletePath(session.id, requestId, prep.snapshot.revision,
      prep.snapshot.generation, prep.host.profile, false);
    const req: HubRequest = {
      origin: prep.host.url,
      method: http.RequestMethod.DELETE,
      path: path,
      cookie: prep.cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: false
    };
    const res: HubResponse = await HubHttp.send(req);
    await this.handleWriteResponse(res, '删除', (): void => {
      this.sessions = applySessionDelete(this.sessions, session.id);
      this.deleteFor = '';
      this.rebuildRows();
    });
    this.mutatingId = '';
  }

  // ---------- 新会话（WS session.create → 迁 __new__ 草稿 → 进 ChatView） ----------

  private async createNewSession(): Promise<void> {
    if (this.creating) {
      return;
    }
    this.actionNotice = '';
    if (this.hostId.length === 0) {
      this.actionNotice = '请先添加并登录电脑';
      return;
    }
    const host: HostEntry | undefined = await this.findHost();
    if (host === undefined) {
      this.actionNotice = '创建会话失败：当前电脑不存在，请重新选择';
      return;
    }
    this.creating = true;
    const outcome: SessionCreateOutcome = await createSessionForHost(host);
    if (!outcome.ok) {
      this.creating = false;
      if (outcome.unauthorized) {
        this.expired = true;
        this.errorText = outcome.errorText.length > 0 ? outcome.errorText : '登录已过期，请重新登录';
      } else {
        this.actionNotice = outcome.errorText.length > 0 ? outcome.errorText : '创建会话失败';
      }
      return;
    }
    const sid: string = outcome.sessionId;
    const profile: string = host.profile.length > 0 ? host.profile : 'default';
    // 分享新建目标：把 __new__ 草稿迁到新会话（不自动发送；迁移失败保留原草稿）
    const migrated: boolean = await migrateNewSessionDraft(host.id, profile, sid);
    this.creating = false;
    if (migrated) {
      this.actionNotice = '';
    }
    this.onOpenSession(sid, '新会话');
  }

  // ---------- UI ----------

  @Builder
  headerBar() {
    Column({ space: SPACING.s3 }) {
      Row({ space: SPACING.s2 }) {
        Column({ space: 2 }) {
          Text('会话')
            .fontSize(24)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
          if (this.hostName.length > 0) {
            Text(this.hostName + ' · ' + this.hostProfile)
              .fontSize(THEME_CAPTION.size)
              .fontColor(this.t().muted)
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        Button(this.creating ? '创建中…' : '新会话')
          .height(36)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .enabled(!this.creating && this.hostId.length > 0)
          .opacity(!this.creating && this.hostId.length > 0 ? 1 : 0.45)
          .onClick(() => {
            this.createNewSession();
          })

        Button(this.loading ? '刷新中' : '刷新')
          .height(36)
          .fontSize(13)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(!this.loading)
          .onClick(() => {
            this.load(true);
          })
      }
      .width('100%')

      Row({ space: SPACING.s2 }) {
        TextInput({ text: this.searchText, placeholder: '搜索会话标题或内容…' })
          .layoutWeight(1)
          .height(40)
          .fontSize(14)
          .fontColor(this.t().ink)
          .placeholderColor(this.t().control)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.control)
          .border({ width: SIZES.border, color: this.t().line })
          .onChange((value: string) => {
            this.onSearchChange(value);
          })
        if (this.searchText.length > 0) {
          Button('清除')
            .height(40)
            .fontSize(13)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.clearSearch();
            })
        }
      }
      .width('100%')

      if (this.actionNotice.length > 0) {
        Row({ space: SPACING.s2 }) {
          Text(this.actionNotice)
            .fontSize(12)
            .fontColor(this.t().ink)
            .layoutWeight(1)
          Text('关闭')
            .fontSize(12)
            .fontColor(this.t().signal)
            .onClick(() => {
              this.actionNotice = '';
            })
        }
        .width('100%')
        .padding({ left: SPACING.s3, right: SPACING.s3, top: SPACING.s2, bottom: SPACING.s2 })
        .backgroundColor(this.t().warm)
        .borderRadius(RADIUS.xs)
      }
    }
    .width('100%')
    .padding({ left: SPACING.s5, right: SPACING.s5, top: SPACING.s4, bottom: SPACING.s3 })
  }

  @Builder
  noticeCard(title: string, desc: string, actionLabel: string, action: () => void) {
    Column({ space: SPACING.s3 }) {
      Text(title)
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
      Text(desc)
        .fontSize(THEME_BODY.size)
        .fontColor(this.t().muted)
        .lineHeight(THEME_BODY.lineHeight)
        .textAlign(TextAlign.Center)
      Button(actionLabel)
        .height(44)
        .fontSize(15)
        .fontColor(this.t().onPrimary)
        .backgroundColor(this.t().primary)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          action();
        })
    }
    .width('100%')
    .padding(SPACING.s5)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  errorCard() {
    Column({ space: SPACING.s3 }) {
      Text(this.expired ? '登录已过期' : '加载失败')
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().danger)
      Text(this.errorText)
        .fontSize(14)
        .fontColor(this.t().ink)
        .lineHeight(22)
        .textAlign(TextAlign.Center)
      Row({ space: SPACING.s2 }) {
        Button('重试')
          .layoutWeight(1)
          .height(42)
          .fontSize(14)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.load(true);
          })
        if (this.expired) {
          Button('重新登录')
            .layoutWeight(1)
            .height(42)
            .fontSize(14)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.onNeedLogin(this.hostId);
            })
        }
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s5)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  groupHeader(title: string) {
    Row({ space: SPACING.s2 }) {
      Text(title)
        .fontSize(12)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().muted)
      Blank()
    }
    .width('100%')
    .padding({ left: 4, right: 4, top: SPACING.s2, bottom: 2 })
  }

  @Builder
  sessionMenu(session: SessionItem) {
    Row({ space: SPACING.s2 }) {
      Button(session.pinned === true ? '取消置顶' : '置顶')
        .layoutWeight(1)
        .height(36)
        .fontSize(13)
        .fontColor(this.t().signal)
        .backgroundColor(this.t().tint)
        .borderRadius(RADIUS.control)
        .enabled(this.mutatingId.length === 0)
        .onClick(() => {
          this.togglePin(session);
        })
      Button('重命名')
        .layoutWeight(1)
        .height(36)
        .fontSize(13)
        .fontColor(this.t().ink)
        .backgroundColor(this.t().soft)
        .borderRadius(RADIUS.control)
        .enabled(this.mutatingId.length === 0)
        .onClick(() => {
          this.renameFor = session.id;
          this.renameText = sessionDisplayTitle(session);
          this.menuFor = '';
          this.deleteFor = '';
        })
      Button('删除')
        .layoutWeight(1)
        .height(36)
        .fontSize(13)
        .fontColor(this.t().danger)
        .backgroundColor(this.t().cut)
        .borderRadius(RADIUS.control)
        .enabled(this.mutatingId.length === 0)
        .onClick(() => {
          this.deleteFor = session.id;
          this.menuFor = '';
          this.renameFor = '';
        })
      Button('关闭')
        .height(36)
        .fontSize(13)
        .fontColor(this.t().muted)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.menuFor = '';
        })
    }
    .width('100%')
  }

  @Builder
  renamePanel(session: SessionItem) {
    Column({ space: SPACING.s2 }) {
      TextInput({ text: this.renameText, placeholder: '输入新标题' })
        .height(40)
        .fontSize(14)
        .fontColor(this.t().ink)
        .placeholderColor(this.t().control)
        .backgroundColor(this.t().bg)
        .borderRadius(RADIUS.control)
        .border({ width: SIZES.border, color: this.t().line })
        .onChange((value: string) => {
          this.renameText = value;
        })
      Row({ space: SPACING.s2 }) {
        Button(this.mutatingId === session.id ? '保存中…' : '保存')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().signal)
          .borderRadius(RADIUS.control)
          .enabled(this.mutatingId.length === 0)
          .onClick(() => {
            this.renameSession(session);
          })
        Button('取消')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.renameFor = '';
            this.renameText = '';
          })
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().bg)
    .borderRadius(RADIUS.control)
  }

  @Builder
  deletePanel(session: SessionItem) {
    Column({ space: SPACING.s2 }) {
      Text('确认删除「' + sessionDisplayTitle(session) + '」？删除后不可恢复。')
        .fontSize(13)
        .fontColor(this.t().ink)
        .width('100%')
      Row({ space: SPACING.s2 }) {
        Button(this.mutatingId === session.id ? '删除中…' : '确认删除')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().danger)
          .borderRadius(RADIUS.control)
          .enabled(this.mutatingId.length === 0)
          .onClick(() => {
            this.deleteSession(session);
          })
        Button('取消')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.deleteFor = '';
          })
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().cut)
    .borderRadius(RADIUS.control)
  }

  @Builder
  sessionRow(session: SessionItem) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Column({ space: SPACING.s2 }) {
          Row({ space: SPACING.s2 }) {
            if (session.pinned === true) {
              Text('置顶')
                .fontSize(11)
                .fontColor(this.t().signal)
                .backgroundColor(this.t().tint)
                .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                .borderRadius(RADIUS.pill)
            }
            if (session.running === true) {
              Text('进行中')
                .fontSize(11)
                .fontColor(this.t().warn)
                .backgroundColor(this.t().warm)
                .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                .borderRadius(RADIUS.pill)
            }
            Text(sessionDisplayTitle(session))
              .fontSize(THEME_ROW.size)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.t().ink)
              .layoutWeight(1)
              .maxLines(2)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
          }
          .width('100%')
          .alignItems(VerticalAlign.Top)

          Row({ space: SPACING.s3 }) {
            Text(this.sessionTime(session))
              .fontSize(12)
              .fontColor(this.t().muted)
            if (session.message_count !== undefined && session.message_count > 0) {
              Text(session.message_count.toString() + ' 条消息')
                .fontSize(12)
                .fontColor(this.t().muted)
            }
            if (session.source !== undefined && session.source.length > 0) {
              Text(session.source)
                .fontSize(12)
                .fontColor(this.t().control)
            }
            Blank()
            Text('›')
              .fontSize(18)
              .fontColor(this.t().control)
          }
          .width('100%')
        }
        .layoutWeight(1)
        .alignItems(HorizontalAlign.Start)
        .onClick(() => {
          this.onOpenSession(session.id, sessionDisplayTitle(session));
        })

        Button('更多')
          .height(32)
          .fontSize(12)
          .fontColor(this.t().muted)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.pill)
          .onClick(() => {
            this.menuFor = this.menuFor === session.id ? '' : session.id;
            this.renameFor = '';
            this.deleteFor = '';
          })
      }
      .width('100%')
      .alignItems(VerticalAlign.Top)

      if (this.menuFor === session.id) {
        this.sessionMenu(session)
      }
      if (this.renameFor === session.id) {
        this.renamePanel(session)
      }
      if (this.deleteFor === session.id) {
        this.deletePanel(session)
      }
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().line })
  }

  // ---------- M16：其他电脑 · 只读区块 ----------

  @Builder
  peerSection() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text('其他电脑 · 只读')
          .fontSize(12)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().muted)
        if (this.peerLoading) {
          LoadingProgress()
            .width(14)
            .height(14)
            .color(this.t().signal)
        }
        Blank()
        if (this.peerLoading) {
          Text('读取中…')
            .fontSize(11)
            .fontColor(this.t().muted)
        }
      }
      .width('100%')
      .padding({ left: 4, right: 4, top: SPACING.s2, bottom: 2 })

      if (this.peerKind === 'unsupported' || this.peerKind === 'unconfigured' ||
        this.peerKind === 'nomatch') {
        Text(this.peerError)
          .fontSize(12)
          .fontColor(this.t().muted)
          .lineHeight(18)
          .width('100%')
          .padding({ left: 4, right: 4, top: 2, bottom: 2 })
      } else if (this.peerKind === 'unauthorized') {
        Row({ space: SPACING.s2 }) {
          Text(this.peerError.length > 0 ? this.peerError : '登录已过期，请重新登录')
            .fontSize(12)
            .fontColor(this.t().ink)
            .layoutWeight(1)
          Text('去登录')
            .fontSize(12)
            .fontColor(this.t().signal)
            .onClick(() => {
              this.onNeedLogin(this.hostId);
            })
        }
        .width('100%')
        .padding({ left: 4, right: 4, top: 2, bottom: 2 })
      } else if (this.peerKind === 'error' || this.peerKind === 'ambiguous') {
        Column({ space: SPACING.s2 }) {
          Text(this.peerError.length > 0 ? this.peerError : '读取其他电脑会话失败')
            .fontSize(12)
            .fontColor(this.t().danger)
            .lineHeight(18)
            .width('100%')
          Button('重试')
            .height(32)
            .fontSize(12)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.load(true);
            })
        }
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.control)
        .border({ width: SIZES.border, color: this.t().line })
        .alignItems(HorizontalAlign.Start)
      } else if (this.peerGroups.length > 0) {
        ForEach(this.peerGroups, (g: PeerGroupRow) => {
          this.peerGroupBlock(g)
        }, (g: PeerGroupRow) => this.peerGroupKey(g))
      }
    }
    .width('100%')
  }

  @Builder
  peerGroupBlock(g: PeerGroupRow) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(g.name)
          .fontSize(13)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        if (g.ok) {
          Text('只读')
            .fontSize(11)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .padding({ left: 6, right: 6, top: 2, bottom: 2 })
            .borderRadius(RADIUS.pill)
        } else {
          Text(g.stateLabel.length > 0 ? g.stateLabel : '读取失败')
            .fontSize(11)
            .fontColor(this.t().danger)
            .maxLines(2)
        }
      }
      .width('100%')

      if (g.ok) {
        ForEach(g.sessions, (s: PeerSessionRow) => {
          Column({ space: SPACING.s2 }) {
            Row({ space: SPACING.s2 }) {
              Text(s.title)
                .fontSize(THEME_ROW.size)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().ink)
                .layoutWeight(1)
                .maxLines(2)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
              Text('›')
                .fontSize(18)
                .fontColor(this.t().control)
            }
            .width('100%')
            .alignItems(VerticalAlign.Top)

            Text(s.preview)
              .fontSize(12)
              .fontColor(this.t().muted)
              .maxLines(2)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')

            Row({ space: SPACING.s3 }) {
              if (s.time > 0) {
                Text(formatSessionTime(s.time))
                  .fontSize(12)
                  .fontColor(this.t().muted)
              }
              Text('只读 · 共 ' + s.messageCount.toString() + ' 条')
                .fontSize(12)
                .fontColor(this.t().muted)
            }
            .width('100%')
          }
          .width('100%')
          .padding(SPACING.s4)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.control)
          .border({ width: SIZES.border, color: this.t().line })
          .alignItems(HorizontalAlign.Start)
          .onClick(() => {
            this.onOpenPeer(g.peerKey, g.name, s.id, s.title);
          })
        }, (s: PeerSessionRow) => s.id + '|' + g.key)
      }
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().soft)
    .borderRadius(RADIUS.control)
  }

  // ---------- M18：会话全文搜索 · 消息内容匹配区块 ----------

  @Builder
  searchSection() {
    Column({ space: SPACING.s2 }) {
      if (this.remoteSearchState() === SEARCH_STATE_LOADING) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(14)
            .height(14)
            .color(this.t().signal)
          Text(SEARCH_NOTE_LOADING)
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .padding({ left: 4, right: 4, top: SPACING.s2, bottom: 2 })
      } else if (this.remoteSearchState() === SEARCH_STATE_ERROR) {
        Row({ space: SPACING.s2 }) {
          Text(this.searchErrorText.length > 0 ? this.searchErrorText : SEARCH_ERR_FALLBACK)
            .fontSize(12)
            .fontColor(this.t().danger)
            .lineHeight(18)
            .layoutWeight(1)
          Text('重试')
            .fontSize(12)
            .fontColor(this.t().signal)
            .onClick(() => {
              this.retryRemoteSearch();
            })
        }
        .width('100%')
        .padding({ left: 4, right: 4, top: SPACING.s2, bottom: 2 })
      } else if (this.remoteSearchState() === SEARCH_STATE_OK) {
        Row({ space: SPACING.s2 }) {
          Text(SEARCH_SECTION_TITLE)
            .fontSize(12)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().muted)
          Blank()
        }
        .width('100%')
        .padding({ left: 4, right: 4, top: SPACING.s2, bottom: 2 })

        ForEach(this.searchHits, (hit: SearchHit) => {
          Column({ space: SPACING.s2 }) {
            Row({ space: SPACING.s2 }) {
              Text(searchHitTitle(hit, this.knownSessionTitle(hit.sessionId)))
                .fontSize(THEME_ROW.size)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().ink)
                .layoutWeight(1)
                .maxLines(2)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
              Text('›')
                .fontSize(18)
                .fontColor(this.t().control)
            }
            .width('100%')
            .alignItems(VerticalAlign.Top)

            if (hit.snippet.length > 0) {
              Text(hit.snippet)
                .fontSize(12)
                .fontColor(this.t().muted)
                .maxLines(2)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
                .width('100%')
            }

            Row({ space: SPACING.s3 }) {
              Text(hit.tag)
                .fontSize(11)
                .fontColor(this.t().signal)
                .backgroundColor(this.t().tint)
                .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                .borderRadius(RADIUS.pill)
            }
            .width('100%')
          }
          .width('100%')
          .padding(SPACING.s4)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.control)
          .border({ width: SIZES.border, color: this.t().line })
          .alignItems(HorizontalAlign.Start)
          .onClick(() => {
            this.openSearchHit(hit);
          })
        }, (hit: SearchHit) => searchHitKey(hit))
      }
    }
    .width('100%')
  }

  private rowKey(row: SessionListRow): string {
    let key: string = row.key + '|' + row.title + '|' + this.menuFor + '|' + this.renameFor + '|' +
      this.deleteFor + '|' + this.mutatingId;
    if (row.session !== undefined) {
      key += '|' + (row.session.title !== undefined ? row.session.title : '') + '|' +
        (row.session.pinned === true ? '1' : '0') + '|' + (row.session.running === true ? '1' : '0');
    }
    return key;
  }

  build() {
    Column() {
      this.headerBar()
      if (this.cacheNotice.length > 0) {
        Row({ space: SPACING.s2 }) {
          Text(this.cacheNotice)
            .fontSize(12)
            .fontColor(this.t().ink)
            .layoutWeight(1)
          if (this.expired) {
            Text('去登录')
              .fontSize(12)
              .fontColor(this.t().signal)
              .onClick(() => {
                this.onNeedLogin(this.hostId);
              })
          } else {
            Text('刷新')
              .fontSize(12)
              .fontColor(this.t().signal)
              .onClick(() => {
                this.load(true);
              })
          }
        }
        .width('100%')
        .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s2, bottom: SPACING.s2 })
        .backgroundColor(this.t().warm)
      }

      if (this.missingHost) {
        Column() {
          this.noticeCard('还没有当前电脑', '先添加一台电脑并登录，才能拉取会话列表。', '添加电脑', () => {
            this.onNeedHost();
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.missingCookie) {
        Column() {
          this.noticeCard('尚未登录', '当前电脑还没有登录 Cookie。登录后即可查看会话列表。', '去登录', () => {
            this.onNeedLogin(this.hostId);
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.loading && this.sessions.length === 0) {
        Column({ space: SPACING.s3 }) {
          LoadingProgress()
            .width(32)
            .height(32)
            .color(this.t().signal)
          Text('正在加载会话…')
            .fontSize(14)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .margin({ top: SPACING.s8 })
      } else if (this.errorText.length > 0) {
        Column() {
          this.errorCard()
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else {
        List({ space: SPACING.s2 }) {
          if (this.rows.length === 0) {
            ListItem() {
              if (this.appliedQuery.length > 0) {
                this.noticeCard('没有匹配的会话', '没有找到包含「' + this.appliedQuery + '」的会话。', '清除搜索', () => {
                  this.clearSearch();
                })
              } else {
                Column({ space: SPACING.s3 }) {
                  Button(this.creating ? '正在创建会话…' : '新会话')
                    .width('100%')
                    .height(44)
                    .fontSize(15)
                    .fontColor(this.t().onPrimary)
                    .backgroundColor(this.t().primary)
                    .borderRadius(RADIUS.control)
                    .enabled(!this.creating)
                    .opacity(this.creating ? 0.45 : 1)
                    .onClick(() => {
                      this.createNewSession();
                    })
                  this.noticeCard('还没有会话', '创建一个新会话开始对话，或在电脑的 Hermes 里开始一次对话后会话会出现在这里。', '刷新', () => {
                    this.load(true);
                  })
                }
                .width('100%')
              }
            }
          } else {
            ForEach(this.rows, (row: SessionListRow) => {
              ListItem() {
                if (row.kind === 'header') {
                  this.groupHeader(row.title)
                } else if (row.session !== undefined) {
                  this.sessionRow(row.session)
                }
              }
            }, (row: SessionListRow) => this.rowKey(row))
          }
          if (this.peerSectionVisible()) {
            ListItem() {
              this.peerSection()
            }
          }
          if (this.remoteSearchState().length > 0) {
            ListItem() {
              this.searchSection()
            }
          }
        }
        .layoutWeight(1)
        .width('100%')
        .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
        .scrollBar(BarState.Off)
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
