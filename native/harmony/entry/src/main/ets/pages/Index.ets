import { hilog } from '@kit.PerformanceAnalysisKit';
import { common } from '@kit.AbilityKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { http } from '@kit.NetworkKit';
import { HostEntry, SessionItem, SessionsResponse } from '../model/Models';
import { Prefs } from '../storage/Prefs';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { buildSessionsPath } from '../state/SessionList';
import { appendDraftText } from '../state/DraftStore';
import { createSessionForHost, migrateNewSessionDraft, SessionCreateOutcome } from '../state/SessionCreator';
import { NotificationCenter } from '../state/NotificationCenter';
import { chatStore, ChatStoreListener } from '../state/ChatStore';
import { NotificationTarget, parseNotificationTarget } from '../state/NotificationLogic';
import {
  PendingShare,
  SHARE_NEW_SESSION_SID,
  ShareLedgerEntry,
  parsePendingShare,
  shareScope
} from '../state/ShareStore';
import {
  RADIUS,
  SPACING,
  THEME_SECTION,
  ThemeTokens,
  tokensFor
} from '../theme/Tokens';
import { apiSurfaceReport } from '../probe/ApiSurface';
import { HostsView } from '../views/HostsView';
import { HostEditView } from '../views/HostEditView';
import { LoginView } from '../views/LoginView';
import { SessionsView } from '../views/SessionsView';
import { PeerMessagesView } from '../views/PeerMessagesView';
import { ChatView } from '../views/ChatView';
import { TodoView } from '../views/TodoView';
import { WorkbenchView } from '../views/WorkbenchView';
import { SettingsView } from '../views/SettingsView';
import { PlaceholderView } from '../views/PlaceholderView';
import { CronView } from '../views/CronView';
import { SkillsView } from '../views/SkillsView';
import { FilesView } from '../views/FilesView';
import { GitView } from '../views/GitView';
import { MoreSettingsView } from '../views/MoreSettingsView';
import { SharePanel } from '../views/SharePanel';

const DOMAIN = 0x0000;
const TAG = 'AgentHubNative';

const ROUTE_HOSTS = 'hosts';
const ROUTE_HOST_EDIT = 'hostEdit';
const ROUTE_LOGIN = 'login';
const ROUTE_TABS = 'tabs';
const ROUTE_SESSION = 'session';
const ROUTE_SUB = 'sub';
/** M16：其他电脑会话只读正文页 */
const ROUTE_PEER = 'peer';

class NavState {
  route: string = ROUTE_HOSTS;
  hostId: string = '';
  sessionId: string = '';
  sessionTitle: string = '';
  subKind: string = '';
  subTitle: string = '';
  peerKey: string = '';
  peerName: string = '';
  peerSid: string = '';
  peerTitle: string = '';
}

/**
 * 导航根（M1）：状态切页 + 显式返回栈，系统返回键通过 @Entry onBackPress 接管。
 * 路由：
 *   hosts（电脑列表/空态引导） → hostEdit / login → tabs（4 Tab 壳）/ session（占位会话页）
 * 冷启动：无电脑 → hosts；已有电脑 → tabs（会话 Tab）。
 */
@Entry
@Component
struct Index {
  @StorageProp('isDark') isDark: boolean = false;

  @State ready: boolean = false;
  @State bootError: string = '';
  @State route: string = ROUTE_HOSTS;
  @State history: NavState[] = [];
  @State hosts: HostEntry[] = [];
  @State currentId: string = '';
  @State paramHostId: string = '';
  @State sessionId: string = '';
  @State sessionTitle: string = '';
  @State activeTab: number = 0;
  @State sessionsRefreshKey: number = 0;
  @State todoRefreshKey: number = 0;
  @State settingsRefreshKey: number = 0;
  @State subKind: string = '';
  @State subTitle: string = '';
  // M16：其他电脑只读正文页参数
  @State peerKey: string = '';
  @State peerName: string = '';
  @State peerSid: string = '';
  @State peerTitle: string = '';
  /** M9：进入登录页时是否默认展示配对码模式。 */
  @State loginPairMode: boolean = false;

  // M4：通知点击（EntryAbility 写入 AppStorage，就绪后消费）
  @StorageProp('pendingNavSeq') @Watch('onPendingNavSeqChanged') pendingNavSeq: number = 0;
  // M4：分享入站
  @StorageProp('pendingShareSeq') @Watch('onPendingShareSeqChanged') pendingShareSeq: number = 0;
  // M13：回前台触发待办刷新
  @StorageProp('appForeground') @Watch('onAppForegroundChanged') appForeground: boolean = true;
  @State pendingBadge: number = 0;
  private chatListener: ChatStoreListener | null = null;
  @State shareOpen: boolean = false;
  @State shareId: string = '';
  @State shareText: string = '';
  @State shareSessions: SessionItem[] = [];
  @State shareLoading: boolean = false;
  @State shareError: string = '';
  @State shareBusy: boolean = false;
  @State sharePanelError: string = '';
  @State toastText: string = '';
  private shareLoadSeq: number = 0;
  private toastTimer: number = -1;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    hilog.debug(DOMAIN, TAG, 'api surface: %{public}s', apiSurfaceReport());
    const listener: ChatStoreListener = {
      onState: (): void => {
        this.refreshPendingBadge();
      },
      onSessionsChanged: (): void => {
      },
      onPending: (): void => {
        this.refreshPendingBadge();
      },
      onInbox: (): void => {
        this.refreshPendingBadge();
      }
    };
    this.chatListener = listener;
    chatStore.addListener(listener);
    this.refreshPendingBadge();
    this.bootstrap();
  }

  aboutToDisappear(): void {
    if (this.chatListener !== null) {
      chatStore.removeListener(this.chatListener);
      this.chatListener = null;
    }
  }

  private refreshPendingBadge(): void {
    this.pendingBadge = chatStore.pendingBadgeCount();
  }

  onAppForegroundChanged(): void {
    if (this.appForeground) {
      chatStore.onAppForeground();
    }
  }

  onPageShow(): void {
    if (this.ready) {
      this.consumePendingNotification();
      this.consumePendingShare();
    }
  }

  onBackPress(): boolean {
    if (this.shareOpen) {
      this.dismissShare();
      return true;
    }
    return this.back();
  }

  onPendingNavSeqChanged(): void {
    if (this.ready) {
      this.consumePendingNotification();
    }
  }

  onPendingShareSeqChanged(): void {
    if (this.ready) {
      this.consumePendingShare();
    }
  }

  private asAbilityContext(ctx: common.Context | undefined): common.UIAbilityContext | null {
    if (ctx === undefined || ctx === null) {
      return null;
    }
    return ctx as common.UIAbilityContext;
  }

  private findHost(hostId: string): HostEntry | undefined {
    for (let i = 0; i < this.hosts.length; i++) {
      if (this.hosts[i].id === hostId) {
        return this.hosts[i];
      }
    }
    return undefined;
  }

  private showToast(text: string): void {
    this.toastText = text;
    if (this.toastTimer !== -1) {
      clearTimeout(this.toastTimer);
    }
    this.toastTimer = setTimeout((): void => {
      this.toastTimer = -1;
      this.toastText = '';
    }, 3000);
  }

  private copyText(text: string): void {
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
      pasteboard.getSystemPasteboard().setData(data).then((): void => {
        this.showToast('已复制原文');
      }).catch((): void => {
        this.showToast('复制失败，请手动长按复制');
      });
    } catch (err) {
      this.showToast('复制失败，请手动长按复制');
    }
  }

  // ---------- 通知点击深链 ----------

  private consumePendingNotification(): void {
    const raw: string | undefined = AppStorage.get<string>('pendingNotificationTarget');
    if (raw === undefined || raw.length === 0) {
      return;
    }
    // 先清 pending，避免重复消费；解析/校验失败即丢弃
    AppStorage.setOrCreate<string>('pendingNotificationTarget', '');
    const target: NotificationTarget | null = parseNotificationTarget(raw);
    if (target === null) {
      this.showToast('通知目标无效，已忽略');
      return;
    }
    const host: HostEntry | undefined = this.findHost(target.serverId);
    if (host === undefined) {
      this.showToast('通知对应的电脑不存在，已忽略');
      return;
    }
    const hostProfile: string = host.profile.length > 0 ? host.profile : 'default';
    const targetProfile: string = target.profile.length > 0 ? target.profile : 'default';
    if (hostProfile !== targetProfile) {
      this.showToast('通知对应的 Profile 不匹配，已忽略');
      return;
    }
    if (target.sessionId.length === 0) {
      return;
    }
    this.openNotificationSession(host, target.sessionId);
  }

  private async openNotificationSession(host: HostEntry, sessionId: string): Promise<void> {
    if (this.currentId !== host.id) {
      await Prefs.setCurrentId(host.id);
      await this.refreshHosts();
    }
    this.openTabs(0);
    this.push(ROUTE_SESSION, '', sessionId, '');
  }

  // ---------- 分享入站 ----------

  private async consumePendingShare(): Promise<void> {
    const raw: string | undefined = AppStorage.get<string>('pendingShareJson');
    if (raw !== undefined && raw.length > 0) {
      AppStorage.setOrCreate<string>('pendingShareJson', '');
      const parsed: PendingShare | null = parsePendingShare(raw);
      if (parsed !== null) {
        try {
          await Prefs.savePendingShare(parsed);
        } catch (err) {
          // 持久化失败仍用内存状态弹面板；原文可复制
        }
      }
    }
    const pending: PendingShare | null = Prefs.loadPendingShare();
    if (pending === null) {
      return;
    }
    if (this.shareOpen && this.shareId === pending.shareId) {
      return;
    }
    if (Prefs.shareApplied(pending.shareId)) {
      await Prefs.clearPendingShare();
      this.showToast('该分享已处理过，未重复写入');
      return;
    }
    this.openSharePanel(pending);
  }

  private openSharePanel(pending: PendingShare): void {
    this.shareId = pending.shareId;
    this.shareText = pending.text;
    this.shareOpen = true;
    this.shareBusy = false;
    this.sharePanelError = '';
    this.shareSessions = [];
    this.loadShareSessions();
  }

  private async loadShareSessions(): Promise<void> {
    const seq: number = ++this.shareLoadSeq;
    this.shareLoading = true;
    this.shareError = '';
    const host: HostEntry | undefined = this.findHost(this.currentId);
    if (host === undefined) {
      if (seq === this.shareLoadSeq) {
        this.shareLoading = false;
        this.shareError = '尚未添加电脑：请先添加并登录电脑后再选择分享目标';
      }
      return;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (seq !== this.shareLoadSeq) {
      return;
    }
    if (cookie.length === 0) {
      this.shareLoading = false;
      this.shareError = '尚未登录当前电脑：登录后才能选择会话（也可先复制原文）';
      return;
    }
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: buildSessionsPath(''),
      profile: host.profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    if (seq !== this.shareLoadSeq) {
      return;
    }
    this.shareLoading = false;
    if (!res.reached) {
      this.shareError = '加载会话失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.shareError = '登录已过期，请重新登录后再分享';
      return;
    }
    if (res.status !== 200) {
      this.shareError = '加载会话失败（HTTP ' + res.status.toString() + '）';
      return;
    }
    if (res.cookies.length > 0) {
      const merged: string = mergeCookieHeader(cookie, res.cookies);
      if (merged !== cookie) {
        try {
          await Prefs.setCookie(host.id, merged);
        } catch (err) {
          // 合并写回失败不影响本次会话列表
        }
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
      this.shareSessions = list;
    } catch (err) {
      this.shareError = '会话数据解析失败';
    }
  }

  private async confirmShare(sessionId: string, title: string): Promise<void> {
    if (this.shareBusy || !this.shareOpen) {
      return;
    }
    this.shareBusy = true;
    this.sharePanelError = '';
    const shareId: string = this.shareId;
    const text: string = this.shareText;
    let draftHost: HostEntry | undefined = undefined;
    let draftProfile: string = 'default';
    let previousDraft: string = '';
    let draftChanged: boolean = false;
    try {
      if (Prefs.shareApplied(shareId)) {
        await this.finishAppliedShare();
        return;
      }
      const host: HostEntry | undefined = this.findHost(this.currentId);
      if (host === undefined) {
        throw new Error('请先添加并登录电脑');
      }
      draftHost = host;
      const profile: string = host.profile.length > 0 ? host.profile : 'default';
      draftProfile = profile;
      const existing: string = Prefs.getDraft(host.id, profile, sessionId);
      previousDraft = existing;
      const next: string = appendDraftText(existing, text);
      await Prefs.saveDraft(host.id, profile, sessionId, next);
      draftChanged = true;
      const persisted: string = Prefs.getDraft(host.id, profile, sessionId);
      if (persisted !== next) {
        throw new Error('草稿未成功落盘');
      }
      const entry: ShareLedgerEntry = {
        shareId: shareId,
        scope: shareScope(host.id, profile),
        sid: sessionId,
        at: Date.now()
      };
      const marked: boolean = await Prefs.markShareApplied(entry);
      if (!marked) {
        throw new Error('分享去重账本写入失败');
      }
      await Prefs.clearPendingShare();
      AppStorage.setOrCreate<string>('pendingShareJson', '');
      this.shareOpen = false;
      this.shareBusy = false;
      if (sessionId === SHARE_NEW_SESSION_SID) {
        this.openTabs(0);
        this.showToast('正在创建新会话并恢复草稿（不会自动发送）…');
        this.createNewSessionFromDraft(host);
      } else {
        this.openTabs(0);
        this.push(ROUTE_SESSION, '', sessionId, title);
      }
    } catch (err) {
      // 失败：尽力回滚已写入的草稿，避免重试时同一 shareId 二次追加；pending 保留可重试/复制
      if (draftChanged && draftHost !== undefined) {
        try {
          await Prefs.saveDraft(draftHost.id, draftProfile, sessionId, previousDraft);
        } catch (rollbackErr) {
          // 回滚失败时仍保留原文可复制；账本写入失败见 report UNVERIFIED 说明
        }
      }
      this.shareBusy = false;
      this.sharePanelError = '写入失败：' + (err as Error).message + '（原文保留，可复制后重试）';
    }
  }

  /**
   * 分享新建目标：WS session.create → 迁移 __new__ 草稿 → 进 ChatView（不自动发送）。
   * 创建失败：草稿仍在 __new__ 槽，提示可点会话页「新会话」重试。
   */
  private async createNewSessionFromDraft(host: HostEntry): Promise<void> {
    const outcome: SessionCreateOutcome = await createSessionForHost(host);
    if (!outcome.ok) {
      this.showToast('新会话草稿已保存，但创建会话失败：' +
        (outcome.errorText.length > 0 ? outcome.errorText : '未知错误') + '（可点会话页「新会话」重试）');
      return;
    }
    const profile: string = host.profile.length > 0 ? host.profile : 'default';
    await migrateNewSessionDraft(host.id, profile, outcome.sessionId);
    this.openTabs(0);
    this.push(ROUTE_SESSION, '', outcome.sessionId, '新会话');
    this.showToast('已创建新会话并恢复草稿（不会自动发送）');
  }

  private async finishAppliedShare(): Promise<void> {
    await Prefs.clearPendingShare();
    AppStorage.setOrCreate<string>('pendingShareJson', '');
    this.shareOpen = false;
    this.shareBusy = false;
    this.showToast('该分享已处理过，未重复写入');
  }

  private async dismissShare(): Promise<void> {
    if (this.shareBusy) {
      return;
    }
    this.shareOpen = false;
    this.shareLoadSeq++;
    AppStorage.setOrCreate<string>('pendingShareJson', '');
    try {
      await Prefs.clearPendingShare();
    } catch (err) {
      // 清 pending 失败：下次启动仍可见，可再次处理
    }
    this.showToast('已取消分享');
  }

  private currentHostName(): string {
    const host: HostEntry | undefined = this.findHost(this.currentId);
    return host === undefined ? '' : host.name;
  }

  private currentHostProfile(): string {
    const host: HostEntry | undefined = this.findHost(this.currentId);
    return host === undefined ? 'default' : (host.profile.length > 0 ? host.profile : 'default');
  }

  private async bootstrap(): Promise<void> {
    const ctx = this.getUIContext().getHostContext();
    if (ctx === undefined) {
      this.bootError = '无法获取应用上下文';
      this.ready = true;
      return;
    }
    try {
      await Prefs.init(ctx);
      Prefs.syncTheme();
      const hosts: HostEntry[] = await Prefs.loadHosts();
      const savedCurrent: string = Prefs.getCurrentId();
      let current: string = '';
      let matched: boolean = false;
      for (let i = 0; i < hosts.length; i++) {
        if (hosts[i].id === savedCurrent) {
          matched = true;
          break;
        }
      }
      if (matched) {
        current = savedCurrent;
      } else if (hosts.length > 0) {
        current = hosts[0].id;
        await Prefs.setCurrentId(current);
      }
      this.hosts = hosts;
      this.currentId = current;
      this.history = [];
      this.route = hosts.length > 0 ? ROUTE_TABS : ROUTE_HOSTS;
      this.activeTab = 0;
      NotificationCenter.attach(this.asAbilityContext(ctx));
      this.ready = true;
      this.syncChatConnection();
      // 启动后消费 EntryAbility 带来的通知目标 / 分享
      this.consumePendingNotification();
      this.consumePendingShare();
    } catch (err) {
      this.bootError = '本地存储初始化失败，请重启应用';
      this.ready = true;
    }
  }

  private async refreshHosts(): Promise<void> {
    const hosts: HostEntry[] = await Prefs.loadHosts();
    const savedCurrent: string = Prefs.getCurrentId();
    let current: string = '';
    let matched: boolean = false;
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === savedCurrent) {
        matched = true;
        break;
      }
    }
    if (matched) {
      current = savedCurrent;
    } else if (hosts.length > 0) {
      current = hosts[0].id;
      await Prefs.setCurrentId(current);
    }
    this.hosts = hosts;
    this.currentId = current;
    this.sessionsRefreshKey++;
    this.syncChatConnection();
  }

  /** P1-3：应用级 WS 跟随当前电脑；host/profile 变化由 syncApp 检测并重建。 */
  private syncChatConnection(): void {
    if (this.currentId.length === 0) {
      chatStore.disconnectApp();
      return;
    }
    chatStore.syncApp(this.currentId).catch((): void => {
      // 连接失败由 ChatStore/GatewaySocket 状态与重连策略处理
    });
  }

  /** 退出登录：清当前电脑 Cookie（Token 仅存 Cookie）+ ChatStore 内存 + 停 WS，保留 hosts 列表。 */
  private async handleLogout(): Promise<void> {
    const hostId: string = this.currentId;
    if (hostId.length > 0) {
      try {
        await Prefs.clearCookie(hostId);
      } catch (err) {
        // 清除失败仍重置内存并离开页面
      }
      try {
        await Prefs.clearSessionCacheForHost(hostId);
      } catch (err) {
        // 缓存清理失败不阻塞退出
      }
      try {
        await Prefs.clearInboxCacheForHost(hostId);
      } catch (err) {
        // 收件箱缓存清理失败不阻塞退出
      }
    }
    chatStore.resetForLogout();
    await this.refreshHosts();
    this.history = [];
    this.route = ROUTE_HOSTS;
    this.activeTab = 0;
    this.todoRefreshKey++;
    this.showToast('已退出登录（电脑保留，可重新登录）');
  }

  private push(nextRoute: string, hostId: string, sessionId: string = '', title: string = ''): void {
    const snap: NavState = new NavState();
    snap.route = this.route;
    snap.hostId = this.paramHostId;
    snap.sessionId = this.sessionId;
    snap.sessionTitle = this.sessionTitle;
    snap.subKind = this.subKind;
    snap.subTitle = this.subTitle;
    this.history = this.history.concat(snap);
    this.route = nextRoute;
    this.paramHostId = hostId;
    if (nextRoute === ROUTE_SESSION) {
      this.sessionId = sessionId;
      this.sessionTitle = title;
    }
  }

  /** M16：打开其他电脑会话只读正文页（peerKey=peerId 或 name，peerName 用于显示）。 */
  private pushPeer(peerKey: string, peerName: string, sessionId: string, title: string): void {
    const snap: NavState = new NavState();
    snap.route = this.route;
    snap.hostId = this.paramHostId;
    snap.sessionId = this.sessionId;
    snap.sessionTitle = this.sessionTitle;
    snap.subKind = this.subKind;
    snap.subTitle = this.subTitle;
    snap.peerKey = this.peerKey;
    snap.peerName = this.peerName;
    snap.peerSid = this.peerSid;
    snap.peerTitle = this.peerTitle;
    this.history = this.history.concat(snap);
    this.route = ROUTE_PEER;
    this.peerKey = peerKey;
    this.peerName = peerName;
    this.peerSid = sessionId;
    this.peerTitle = title;
  }

  private pushSub(kind: string, title: string): void {
    const snap: NavState = new NavState();
    snap.route = this.route;
    snap.hostId = this.paramHostId;
    snap.sessionId = this.sessionId;
    snap.sessionTitle = this.sessionTitle;
    snap.subKind = this.subKind;
    snap.subTitle = this.subTitle;
    this.history = this.history.concat(snap);
    this.route = ROUTE_SUB;
    this.subKind = kind;
    this.subTitle = title;
  }

  private subDescription(kind: string): string {
    if (kind === 'cron') {
      return '定时任务（M5 已接入：新建、暂停/恢复/立即触发、运行记录）。';
    }
    if (kind === 'files') {
      return '文件：只读浏览当前电脑目录、预览文本（≤512KB）与图片缩略图（≤2MB）。';
    }
    if (kind === 'git') {
      return 'Git 改动：只读查看未提交改动与 diff（不含暂存/提交/推送）。';
    }
    if (kind === 'skills') {
      return '技能库（M5 已接入：列表/搜索、只读详情、启停）。';
    }
    if (kind === 'more') {
      return '更多设置（M7：模型信息、会话统计、清理空会话、检查更新）。';
    }
    return '该功能将在后续里程碑提供。';
  }

  private back(): boolean {
    if (this.history.length === 0) {
      return false;
    }
    const last: number = this.history.length - 1;
    const prev: NavState = this.history[last];
    this.history = this.history.slice(0, last);
    this.route = prev.route;
    this.paramHostId = prev.hostId;
    this.sessionId = prev.sessionId;
    this.sessionTitle = prev.sessionTitle;
    this.subKind = prev.subKind;
    this.subTitle = prev.subTitle;
    this.peerKey = prev.peerKey;
    this.peerName = prev.peerName;
    this.peerSid = prev.peerSid;
    this.peerTitle = prev.peerTitle;
    return true;
  }

  private openTabs(tab: number): void {
    this.history = [];
    this.route = ROUTE_TABS;
    this.activeTab = tab;
    this.sessionsRefreshKey++;
    this.todoRefreshKey++;
  }

  private switchTab(index: number): void {
    const changed: boolean = this.activeTab !== index;
    this.activeTab = index;
    if (index === 0 && changed) {
      this.sessionsRefreshKey++;
    }
    if (index === 1 && changed) {
      this.todoRefreshKey++;
    }
    if (index === 3 && changed) {
      this.settingsRefreshKey++;
    }
  }

  private async handleProfileChanged(): Promise<void> {
    // 重新加载 hosts（新 profile 已写回当前 host）→ sessionsRefreshKey++ 触发会话重拉
    await this.refreshHosts();
    this.todoRefreshKey++;
    this.showToast('已切换 Profile，正在按新身份重新加载');
  }

  private async handleHostSaved(id: string): Promise<void> {
    await this.refreshHosts();
    if (!Prefs.hasUpstreamCookiesFor(id)) {
      // 新电脑或地址变化后，或仅配对未登录（只有设备 Cookie）：原地替换为登录页（账号密码模式）
      this.loginPairMode = false;
      this.route = ROUTE_LOGIN;
      this.paramHostId = id;
      return;
    }
    if (!this.back()) {
      this.route = ROUTE_HOSTS;
    }
  }

  /** M9：「用配对码连接」保存电脑后直接进登录页的配对码模式。 */
  private async handleHostSavedPair(id: string): Promise<void> {
    await this.refreshHosts();
    this.loginPairMode = true;
    this.route = ROUTE_LOGIN;
    this.paramHostId = id;
  }

  /** M9：统一登录页入口（pair=true 默认配对码模式）。 */
  private openLogin(hostId: string, pair: boolean): void {
    this.loginPairMode = pair;
    this.push(ROUTE_LOGIN, hostId);
  }

  /** M9：撤销本机设备成功 → 清 Cookie/缓存 + 停 WS + 回电脑列表（保留电脑条目）。 */
  private async handleSelfRevoked(): Promise<void> {
    await this.handleLogout();
    this.showToast('本机设备已撤销配对：已清除登录并断开 WebSocket');
  }

  private async handleLoginSuccess(id: string): Promise<void> {
    await Prefs.setCurrentId(id);
    await this.refreshHosts();
    this.openTabs(0);
  }

  @Builder
  splash() {
    Column({ space: SPACING.s3 }) {
      Text('AgentHub')
        .fontSize(30)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
      Text(this.bootError.length > 0 ? this.bootError : '正在加载…')
        .fontSize(14)
        .fontColor(this.bootError.length > 0 ? this.t().danger : this.t().muted)
        .textAlign(TextAlign.Center)
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .padding(SPACING.s8)
    .backgroundColor(this.t().bg)
  }

  @Builder
  tabBuilder(index: number, label: string) {
    Column({ space: 4 }) {
      Text('●')
        .fontSize(8)
        .fontColor(this.activeTab === index ? this.t().signal : this.t().line)
      Row({ space: 4 }) {
        Text(label)
          .fontSize(12)
          .fontWeight(this.activeTab === index ? FontWeight.Bold : FontWeight.Normal)
          .fontColor(this.activeTab === index ? this.t().signal : this.t().muted)
        if (index === 1 && this.pendingBadge > 0) {
          Text(this.pendingBadge > 99 ? '99+' : this.pendingBadge.toString())
            .fontSize(10)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().danger)
            .padding({ left: 5, right: 5, top: 1, bottom: 1 })
            .borderRadius(RADIUS.pill)
        }
      }
      .height(16)
      .alignItems(VerticalAlign.Center)
    }
    .width('100%')
    .height(56)
    .justifyContent(FlexAlign.Center)
    .backgroundColor(this.t().paper)
  }

  @Builder
  tabsShell() {
    Column() {
      Tabs({ barPosition: BarPosition.End, index: this.activeTab }) {
        TabContent() {
          SessionsView({
            hostId: this.currentId,
            refreshKey: this.sessionsRefreshKey,
            onNeedHost: () => {
              this.push(ROUTE_HOSTS, '');
            },
            onNeedLogin: (hostId: string) => {
              this.openLogin(hostId, false);
            },
            onOpenSession: (sessionId: string, title: string) => {
              this.push(ROUTE_SESSION, '', sessionId, title);
            },
            onOpenPeer: (peerKey: string, peerName: string, sessionId: string, title: string) => {
              this.pushPeer(peerKey, peerName, sessionId, title);
            }
          })
        }
        .tabBar(this.tabBuilder(0, '会话'))

        TabContent() {
          TodoView({
            hostId: this.currentId,
            refreshKey: this.todoRefreshKey,
            onOpenSession: (sessionId: string, title: string) => {
              this.push(ROUTE_SESSION, '', sessionId, title);
            }
          })
        }
        .tabBar(this.tabBuilder(1, '待办'))

        TabContent() {
          WorkbenchView({
            hosts: this.hosts,
            currentId: this.currentId,
            onManageHosts: () => {
              this.push(ROUTE_HOSTS, '');
            },
            onOpenSub: (kind: string, title: string) => {
              this.pushSub(kind, title);
            }
          })
        }
        .tabBar(this.tabBuilder(2, '工作台'))

        TabContent() {
          SettingsView({
            hosts: this.hosts,
            currentId: this.currentId,
            refreshKey: this.settingsRefreshKey,
            onManageHosts: () => {
              this.push(ROUTE_HOSTS, '');
            },
            onLogin: (hostId: string) => {
              this.openLogin(hostId, false);
            },
            onProfileChanged: () => {
              this.handleProfileChanged();
            },
            onLogout: () => {
              this.handleLogout();
            },
            onSelfRevoked: () => {
              this.handleSelfRevoked();
            },
            onOpenMoreSettings: () => {
              this.pushSub('more', '更多设置');
            }
          })
        }
        .tabBar(this.tabBuilder(3, '设置'))
      }
      .barHeight(60)
      .barBackgroundColor(this.t().paper)
      .scrollable(false)
      .animationDuration(0)
      .layoutWeight(1)
      .width('100%')
      .onChange((index: number) => {
        this.switchTab(index);
      })
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }

  build() {
    Stack({ alignContent: Alignment.Center }) {
      Column() {
        if (!this.ready) {
        this.splash()
      } else if (this.bootError.length > 0) {
        this.splash()
      } else if (this.route === ROUTE_HOSTS) {
        HostsView({
          hosts: this.hosts,
          currentId: this.currentId,
          onChanged: () => {
            this.refreshHosts();
          },
          onAdd: () => {
            this.push(ROUTE_HOST_EDIT, '');
          },
          onEdit: (hostId: string) => {
            this.push(ROUTE_HOST_EDIT, hostId);
          },
          onLogin: (hostId: string) => {
            this.openLogin(hostId, false);
          },
          onPairLogin: (hostId: string) => {
            this.openLogin(hostId, true);
          },
          onOpenSessions: () => {
            this.openTabs(0);
          }
        })
      } else if (this.route === ROUTE_HOST_EDIT) {
        HostEditView({
          hostId: this.paramHostId,
          onSaved: (hostId: string) => {
            this.handleHostSaved(hostId);
          },
          onSavedPair: (hostId: string) => {
            this.handleHostSavedPair(hostId);
          },
          onCancel: () => {
            this.back();
          }
        })
      } else if (this.route === ROUTE_LOGIN) {
        LoginView({
          hostId: this.paramHostId,
          startPair: this.loginPairMode,
          onSuccess: (hostId: string) => {
            this.handleLoginSuccess(hostId);
          },
          onBack: () => {
            this.back();
          }
        })
      } else if (this.route === ROUTE_TABS) {
        this.tabsShell()
      } else if (this.route === ROUTE_SUB) {
        if (this.subKind === 'cron') {
          CronView({
            hostId: this.currentId,
            onBack: () => {
              this.back();
            },
            onNeedLogin: (hostId: string) => {
              this.openLogin(hostId, false);
            }
          })
        } else if (this.subKind === 'skills') {
          SkillsView({
            hostId: this.currentId,
            onBack: () => {
              this.back();
            },
            onNeedLogin: (hostId: string) => {
              this.openLogin(hostId, false);
            }
          })
        } else if (this.subKind === 'files') {
          FilesView({
            hostId: this.currentId,
            onBack: () => {
              this.back();
            },
            onNeedLogin: (hostId: string) => {
              this.openLogin(hostId, false);
            }
          })
        } else if (this.subKind === 'git') {
          GitView({
            hostId: this.currentId,
            onBack: () => {
              this.back();
            },
            onNeedLogin: (hostId: string) => {
              this.openLogin(hostId, false);
            }
          })
        } else if (this.subKind === 'more') {
          MoreSettingsView({
            hostId: this.currentId,
            onBack: () => {
              this.back();
            },
            onNeedLogin: (hostId: string) => {
              this.openLogin(hostId, false);
            },
            onSessionsChanged: () => {
              this.sessionsRefreshKey++;
            }
          })
        } else {
          PlaceholderView({
            title: this.subTitle,
            desc: this.subDescription(this.subKind),
            onBack: () => {
              this.back();
            }
          })
        }
      } else if (this.route === ROUTE_PEER) {
        PeerMessagesView({
          hostId: this.currentId,
          peerKey: this.peerKey,
          peerName: this.peerName,
          sessionId: this.peerSid,
          initialTitle: this.peerTitle,
          onBack: () => {
            this.back();
          },
          onNeedLogin: (hostId: string) => {
            this.openLogin(hostId, false);
          }
        })
      } else if (this.route === ROUTE_SESSION) {
        ChatView({
          hostId: this.currentId,
          sessionId: this.sessionId,
          initialTitle: this.sessionTitle,
          onBack: () => {
            this.back();
          },
          onNeedLogin: (hostId: string) => {
            this.openLogin(hostId, false);
          },
          onSessionsChanged: () => {
            this.sessionsRefreshKey++;
          },
          onOpenSession: (sessionId: string, title: string) => {
            this.push(ROUTE_SESSION, '', sessionId, title);
          }
        })
      } else {
        this.splash()
      }
      }
      .width('100%')
      .height('100%')
      .backgroundColor(this.t().bg)

      if (this.shareOpen) {
        SharePanel({
          shareId: this.shareId,
          shareText: this.shareText,
          hostName: this.currentHostName(),
          hostProfile: this.currentHostProfile(),
          sessions: this.shareSessions,
          loading: this.shareLoading,
          errorText: this.shareError,
          busy: this.shareBusy,
          panelError: this.sharePanelError,
          onChooseNew: () => {
            this.confirmShare(SHARE_NEW_SESSION_SID, '新会话');
          },
          onChooseSession: (sessionId: string, title: string) => {
            this.confirmShare(sessionId, title);
          },
          onDismiss: () => {
            this.dismissShare();
          },
          onCopy: () => {
            this.copyText(this.shareText);
          },
          onRetry: () => {
            this.loadShareSessions();
          }
        })
      }

      if (this.toastText.length > 0) {
        Text(this.toastText)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor('rgba(0,0,0,0.78)')
          .padding({ left: 14, right: 14, top: 8, bottom: 8 })
          .borderRadius(999)
          .margin({ bottom: 96 })
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
