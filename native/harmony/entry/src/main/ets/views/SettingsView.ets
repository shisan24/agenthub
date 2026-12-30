import { HostEntry } from '../model/Models';
import { common } from '@kit.AbilityKit';
import { http } from '@kit.NetworkKit';
import { Prefs } from '../storage/Prefs';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { ProfileItem, parseProfiles } from '../state/M5Logic';
import { NotificationService } from '../state/NotificationService';
import {
  NOTIFY_STATE_CHECKING,
  NOTIFY_STATE_DISABLED,
  NOTIFY_STATE_ENABLED,
  NOTIFY_STATE_UNKNOWN,
  NotifyPrefs,
  notifyStateIsEnabled,
  notifyStateLabel
} from '../state/M7Logic';
import { themeModeLabel, THEME_MODE_DARK, THEME_MODE_LIGHT, THEME_MODE_SYSTEM } from '../state/ThemeMode';
import {
  DeviceItem,
  MeInfo,
  PAIRED_ONLY_LABEL,
  canRevokeDevice,
  devicesErrorMessage,
  devicesHint,
  formatDeviceTime,
  parseDevices,
  parseMeInfo,
  parseRevokeResult,
  revokeConfirmText,
  revokeErrorMessage,
  revokePath,
  revokeSuccessMessage,
  selfDevice,
  sortDevices
} from '../state/M9Logic';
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

const THEME_OPTIONS: string[] = [THEME_MODE_SYSTEM, THEME_MODE_LIGHT, THEME_MODE_DARK];

/**
 * 设置 Tab（M3）：
 * - 身份卡（当前电脑名 / URL / Profile / 用户名 / 登录态）
 * - 管理电脑
 * - 主题：跟随系统 / 浅色 / 深色（持久化 preferences，立即生效）
 * - 关于 / 版本
 * - 其余占位（通知、更多设置、检查更新）
 */
@Component
export struct SettingsView {
  @Prop hosts: HostEntry[] = [];
  @Prop currentId: string = '';
  @Prop @Watch('onRefreshKeyChanged') refreshKey: number = 0;
  @StorageProp('isDark') isDark: boolean = false;
  @StorageProp('themeMode') themeMode: string = THEME_MODE_SYSTEM;
  @State notifState: string = NOTIFY_STATE_CHECKING;
  @State notifBusy: boolean = false;
  @State notifHint: string = '';
  @State notifyAsk: boolean = true;
  @State notifyDone: boolean = true;
  @State notifyPrefBusy: boolean = false;
  @State notifyPrefNotice: string = '';
  @State profiles: ProfileItem[] = [];
  @State profilesLoading: boolean = false;
  @State profilesError: string = '';
  @State profileBusy: boolean = false;
  @State pendingProfile: string = '';
  @State profileNotice: string = '';
  @State confirmLogout: boolean = false;
  // M9：配对设备
  @State devices: DeviceItem[] = [];
  @State devicesLoading: boolean = false;
  @State devicesLoaded: boolean = false;
  @State devicesError: string = '';
  @State devicesNotice: string = '';
  @State mePaired: boolean = false;
  @State meDeviceId: string = '';
  @State meDeviceName: string = '';
  @State meExpires: number = 0;
  @State pendingRevokeId: string = '';
  @State revokeBusy: boolean = false;

  onManageHosts: () => void = () => {
  };
  /** 撤销本机设备成功：由 Index 清 Cookie + 停 WS + 回电脑列表。 */
  onSelfRevoked: () => void = () => {
  };
  onLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  /** 当前 host 的 activeProfile 已写回 hosts_v1；由 Index 重新加载 hosts 并重拉会话。 */
  onProfileChanged: () => void = () => {
  };
  /** 退出登录：由 Index 清 Cookie + ChatStore 内存 + 停 WS 并回 Hosts（保留 hosts 列表）。 */
  onLogout: () => void = () => {
  };
  /** 进入「更多设置」二级页（模型信息 / 统计 / 清理空会话 / 检查更新）。 */
  onOpenMoreSettings: () => void = () => {
  };

  aboutToAppear(): void {
    this.refreshNotification();
    this.loadProfiles();
    this.loadNotifyPrefs();
    this.loadDevices();
  }

  onRefreshKeyChanged(): void {
    this.refreshNotification();
    this.loadProfiles();
    this.loadNotifyPrefs();
    this.loadDevices();
  }

  private currentProfile(): string {
    const cur: HostEntry | undefined = this.currentHost();
    if (cur === undefined) {
      return 'default';
    }
    return cur.profile.length > 0 ? cur.profile : 'default';
  }

  private async loadProfiles(): Promise<void> {
    if (this.profilesLoading) {
      return;
    }
    const host: HostEntry | undefined = this.currentHost();
    if (host === undefined) {
      this.profiles = [];
      this.profilesError = '尚未添加电脑';
      return;
    }
    this.profilesLoading = true;
    this.profilesError = '';
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      this.profilesLoading = false;
      this.profiles = [];
      this.profilesError = '尚未登录当前电脑，登录后才能读取 Profile';
      return;
    }
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: '/api/profiles',
      profile: host.profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    this.profilesLoading = false;
    if (!res.reached) {
      this.profiles = [];
      this.profilesError = '读取 Profile 失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.profiles = [];
      this.profilesError = '登录已过期，请重新登录后读取 Profile';
      return;
    }
    if (res.status !== 200) {
      this.profiles = [];
      this.profilesError = '读取 Profile 失败（HTTP ' + res.status.toString() + '）';
      return;
    }
    if (res.cookies.length > 0) {
      const merged: string = mergeCookieHeader(cookie, res.cookies);
      if (merged !== cookie) {
        try {
          await Prefs.setCookie(host.id, merged);
        } catch (err) {
          // 合并写回失败不影响本次列表
        }
      }
    }
    this.profiles = parseProfiles(res.body);
  }

  private askProfileSwitch(p: string): void {
    if (this.profileBusy) {
      return;
    }
    if (p === this.currentProfile()) {
      this.pendingProfile = '';
      return;
    }
    this.profileNotice = '';
    this.pendingProfile = p;
  }

  private async confirmProfileSwitch(): Promise<void> {
    const target: string = this.pendingProfile;
    if (this.profileBusy || target.length === 0) {
      return;
    }
    const cur: HostEntry | undefined = this.currentHost();
    if (cur === undefined) {
      this.pendingProfile = '';
      this.profileNotice = '切换失败：当前电脑不存在';
      return;
    }
    this.profileBusy = true;
    this.profileNotice = '';
    try {
      const hosts: HostEntry[] = await Prefs.loadHosts();
      const updated: HostEntry[] = [];
      let found: boolean = false;
      for (let i = 0; i < hosts.length; i++) {
        const h: HostEntry = hosts[i];
        if (h.id === cur.id) {
          found = true;
          updated.push({
            id: h.id,
            name: h.name,
            url: h.url,
            username: h.username,
            profile: target,
            lastUsed: h.lastUsed
          });
        } else {
          updated.push(h);
        }
      }
      if (!found) {
        this.profileBusy = false;
        this.pendingProfile = '';
        this.profileNotice = '切换失败：当前电脑不存在或已被删除';
        return;
      }
      await Prefs.saveHosts(updated);
      // 读回校验：activeProfile 必须已落盘
      const check: HostEntry[] = await Prefs.loadHosts();
      let savedProfile: string = '';
      for (let i = 0; i < check.length; i++) {
        if (check[i].id === cur.id) {
          savedProfile = check[i].profile;
        }
      }
      if (savedProfile !== target) {
        throw new Error('Profile 未成功保存');
      }
      this.pendingProfile = '';
      this.profileBusy = false;
      this.profileNotice = '已切换到 Profile「' + target + '」，会话将按新身份重新加载';
      this.onProfileChanged();
    } catch (err) {
      this.profileBusy = false;
      this.profileNotice = '切换失败：' + (err as Error).message;
    }
  }

  private async refreshNotification(): Promise<void> {
    this.notifState = NOTIFY_STATE_CHECKING;
    const state: string = await NotificationService.checkEnabledState();
    this.notifState = state;
    if (state === NOTIFY_STATE_ENABLED) {
      this.notifHint = '';
    } else if (state === NOTIFY_STATE_UNKNOWN) {
      this.notifHint = '无法读取系统通知状态：请到 系统设置 → 应用与元服务 → AgentHub → 通知 确认是否允许。';
    } else {
      // 明确未开启：清掉旧的请求结果提示，由下方固定说明解释后果
      this.notifHint = '';
    }
  }

  private async requestNotification(): Promise<void> {
    if (this.notifBusy) {
      return;
    }
    this.notifBusy = true;
    this.notifHint = '';
    try {
      const ctx = this.getUIContext().getHostContext();
      if (ctx === undefined || ctx === null) {
        this.notifHint = '无法获取应用上下文，请到系统设置中开启通知';
        this.notifBusy = false;
        return;
      }
      const state: string = await NotificationService.requestPermissionState(ctx as common.UIAbilityContext);
      this.notifState = state;
      if (state === NOTIFY_STATE_DISABLED) {
        this.notifHint = '系统未允许通知：请前往 系统设置 → 应用与元服务 → AgentHub → 通知 手动开启（本页仅提示，不自动跳转）';
      } else if (state === NOTIFY_STATE_UNKNOWN) {
        this.notifHint = '请求后仍无法读取系统通知状态，请到系统设置中确认通知权限';
      } else {
        this.notifHint = '';
      }
    } catch (err) {
      this.notifState = NOTIFY_STATE_UNKNOWN;
      this.notifHint = '请求通知权限失败，请到系统设置中开启通知';
    }
    this.notifBusy = false;
  }

  private loadNotifyPrefs(): void {
    const prefs: NotifyPrefs = Prefs.loadNotifyPrefs();
    this.notifyAsk = prefs.ask;
    this.notifyDone = prefs.done;
  }

  private async changeNotifyAsk(isOn: boolean): Promise<void> {
    if (this.notifyPrefBusy) {
      return;
    }
    const cur: NotifyPrefs = Prefs.loadNotifyPrefs();
    if (cur.ask === isOn) {
      this.notifyAsk = isOn;
      return;
    }
    this.notifyPrefBusy = true;
    this.notifyPrefNotice = '';
    const saved: boolean = await Prefs.setNotifyAskEnabled(isOn);
    const check: NotifyPrefs = Prefs.loadNotifyPrefs();
    this.notifyAsk = check.ask;
    this.notifyPrefBusy = false;
    if (!saved || check.ask !== isOn) {
      this.notifyPrefNotice = '「审批/澄清通知」保存失败，请重试';
      return;
    }
    this.notifyPrefNotice = isOn ? '已开启「审批/澄清通知」' : '已关闭「审批/澄清通知」';
  }

  private async changeNotifyDone(isOn: boolean): Promise<void> {
    if (this.notifyPrefBusy) {
      return;
    }
    const cur: NotifyPrefs = Prefs.loadNotifyPrefs();
    if (cur.done === isOn) {
      this.notifyDone = isOn;
      return;
    }
    this.notifyPrefBusy = true;
    this.notifyPrefNotice = '';
    const saved: boolean = await Prefs.setNotifyDoneEnabled(isOn);
    const check: NotifyPrefs = Prefs.loadNotifyPrefs();
    this.notifyDone = check.done;
    this.notifyPrefBusy = false;
    if (!saved || check.done !== isOn) {
      this.notifyPrefNotice = '「完成通知」保存失败，请重试';
      return;
    }
    this.notifyPrefNotice = isOn ? '已开启「完成通知」' : '已关闭「完成通知」';
  }

  // ---------- M9：配对设备（/hub/me + /hub/devices + DELETE /hub/devices/{id}） ----------

  private async loadDevices(): Promise<void> {
    if (this.devicesLoading) {
      return;
    }
    const host: HostEntry | undefined = this.currentHost();
    if (host === undefined) {
      this.devices = [];
      this.mePaired = false;
      this.meDeviceId = '';
      this.meDeviceName = '';
      this.meExpires = 0;
      this.devicesError = '尚未添加电脑';
      return;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      this.devices = [];
      this.devicesLoaded = false;
      this.mePaired = false;
      this.meDeviceId = '';
      this.meDeviceName = '';
      this.meExpires = 0;
      this.devicesError = '尚未登录当前电脑，登录后才能查看配对设备';
      return;
    }
    this.devicesLoading = true;
    this.devicesError = '';
    this.devicesNotice = '';
    this.pendingRevokeId = '';

    const meReq: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: '/hub/me',
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: false
    };
    const meRes: HubResponse = await HubHttp.send(meReq);
    if (meRes.reached && meRes.status === 200) {
      const me: MeInfo = parseMeInfo(meRes.body);
      this.mePaired = me.paired;
      this.meDeviceId = me.deviceId;
      this.meDeviceName = me.deviceName;
      this.meExpires = me.expires;
    } else {
      this.mePaired = false;
      this.meDeviceId = '';
      this.meDeviceName = '';
      this.meExpires = 0;
    }

    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: '/hub/devices',
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: false
    };
    const res: HubResponse = await HubHttp.send(req);
    this.devicesLoading = false;
    if (!res.reached) {
      this.devices = [];
      this.devicesLoaded = false;
      this.devicesError = '读取配对设备失败：' + describeNetworkError(res);
      return;
    }
    if (res.status !== 200) {
      this.devices = [];
      this.devicesLoaded = false;
      this.devicesError = devicesErrorMessage(res.status, res.body, res.retryAfter);
      return;
    }
    if (res.cookies.length > 0) {
      const merged: string = mergeCookieHeader(cookie, res.cookies);
      if (merged !== cookie) {
        try {
          await Prefs.setCookie(host.id, merged);
        } catch (err) {
          // 合并写回失败不影响本次列表
        }
      }
    }
    this.devices = sortDevices(parseDevices(res.body));
    this.devicesLoaded = true;
    // /hub/me 没给设备信息时用 self 行回填当前设备卡片
    const self: DeviceItem | null = selfDevice(this.devices);
    if (self !== null) {
      if (this.meDeviceId.length === 0) {
        this.meDeviceId = self.id;
      }
      if (this.meDeviceName.length === 0) {
        this.meDeviceName = self.name;
      }
      if (this.meExpires === 0) {
        this.meExpires = self.expires;
      }
    }
  }

  private askRevoke(d: DeviceItem): void {
    if (this.revokeBusy || !canRevokeDevice(d)) {
      return;
    }
    this.pendingRevokeId = d.id;
    this.devicesError = '';
    this.devicesNotice = '';
  }

  private cancelRevoke(): void {
    if (this.revokeBusy) {
      return;
    }
    this.pendingRevokeId = '';
  }

  /** 二次确认后 DELETE /hub/devices/{id}；自己成功 → 通知 Index 清 Cookie/停 WS/回电脑列表。 */
  private async confirmRevoke(d: DeviceItem): Promise<void> {
    if (this.revokeBusy) {
      return;
    }
    const host: HostEntry | undefined = this.currentHost();
    if (host === undefined) {
      this.pendingRevokeId = '';
      this.devicesError = '撤销失败：尚未添加电脑';
      return;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      this.pendingRevokeId = '';
      this.devicesError = '撤销失败：尚未登录当前电脑';
      return;
    }
    this.revokeBusy = true;
    this.devicesError = '';
    this.devicesNotice = '';
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.DELETE,
      path: revokePath(d.id),
      cookie: cookie,
      connectTimeoutMs: 8000,
      readTimeoutMs: 10000,
      includeProfile: false
    };
    const res: HubResponse = await HubHttp.send(req);
    this.revokeBusy = false;
    if (!res.reached) {
      this.pendingRevokeId = '';
      this.devicesError = '撤销失败：' + describeNetworkError(res);
      return;
    }
    if (res.status !== 200 || !parseRevokeResult(res.body)) {
      this.pendingRevokeId = '';
      this.devicesError = revokeErrorMessage(res.status, res.body, res.retryAfter);
      return;
    }
    this.pendingRevokeId = '';
    if (d.self) {
      this.onSelfRevoked();
      return;
    }
    const msg: string = revokeSuccessMessage(d);
    await this.loadDevices();
    this.devicesNotice = msg;
  }

  private devicesHintText(): string {
    return devicesHint(this.devices);
  }

  private selfCreated(): number {
    const d: DeviceItem | null = selfDevice(this.devices);
    return d === null ? 0 : d.created;
  }

  private selfLastSeen(): number {
    const d: DeviceItem | null = selfDevice(this.devices);
    return d === null ? 0 : d.lastSeen;
  }

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  private currentHost(): HostEntry | undefined {
    for (let i = 0; i < this.hosts.length; i++) {
      if (this.hosts[i].id === this.currentId) {
        return this.hosts[i];
      }
    }
    return this.hosts.length > 0 ? this.hosts[0] : undefined;
  }

  private hasCookie(): boolean {
    const cur: HostEntry | undefined = this.currentHost();
    return cur !== undefined && Prefs.hasCookie(cur.id);
  }

  /** 上游登录 Cookie 是否存在（除设备 Cookie 外）；仅配对未登录时为 false。 */
  private hasUpstreamCookie(): boolean {
    const cur: HostEntry | undefined = this.currentHost();
    return cur !== undefined && Prefs.hasUpstreamCookiesFor(cur.id);
  }

  /** 只配对（有设备 Cookie）但未完成账号密码登录。 */
  private pairedOnly(): boolean {
    const cur: HostEntry | undefined = this.currentHost();
    return cur !== undefined && !Prefs.hasUpstreamCookiesFor(cur.id) && this.hasCookie();
  }

  private loginStatusLabel(): string {
    if (this.hasUpstreamCookie()) {
      return '已保存登录';
    }
    return this.pairedOnly() ? PAIRED_ONLY_LABEL : '未登录';
  }

  private async changeTheme(mode: string): Promise<void> {
    try {
      await Prefs.setThemeMode(mode);
    } catch (err) {
      // 存储失败仍尝试当次生效（同步内存值由后面兜底）
      Prefs.syncTheme();
    }
  }

  @Builder
  deviceRow(d: DeviceItem) {
    Column({ space: 4 }) {
      Row({ space: SPACING.s2 }) {
        Text(d.name)
          .fontSize(15)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        if (d.self) {
          Text('本机')
            .fontSize(11)
            .fontWeight(FontWeight.Medium)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .padding({ left: 7, right: 7, top: 2, bottom: 2 })
            .borderRadius(RADIUS.pill)
        }
      }
      .width('100%')

      Text('ID：' + d.id)
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
      Text('配对时间：' + formatDeviceTime(d.created))
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
      Text('最近活动：' + formatDeviceTime(d.lastSeen))
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
      Text('有效期至：' + formatDeviceTime(d.expires))
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')

      if (this.pendingRevokeId === d.id) {
        Column({ space: SPACING.s2 }) {
          Text(revokeConfirmText(d))
            .fontSize(12)
            .fontColor(this.t().ink)
            .lineHeight(18)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button(this.revokeBusy ? '撤销中…' : '确认撤销')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().danger)
              .borderRadius(RADIUS.control)
              .enabled(!this.revokeBusy)
              .onClick(() => {
                this.confirmRevoke(d);
              })
            Button('取消')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .enabled(!this.revokeBusy)
              .onClick(() => {
                this.cancelRevoke();
              })
          }
          .width('100%')
        }
        .width('100%')
        .padding(SPACING.s2)
        .backgroundColor(this.t().warm)
        .borderRadius(RADIUS.xs)
      } else {
        Button(d.self ? '撤销本机配对（退出配对）' : '撤销')
          .width('100%')
          .height(34)
          .fontSize(12)
          .fontColor(this.t().danger)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.control)
          .enabled(!this.revokeBusy && canRevokeDevice(d))
          .onClick(() => {
            this.askRevoke(d);
          })
      }
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().bg)
    .borderRadius(RADIUS.xs)
    .border({ width: SIZES.border, color: d.self ? this.t().signal : this.t().line })
  }

  build() {
    Scroll() {
      Column({ space: SPACING.s4 }) {
        Text('设置')
          .fontSize(24)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .width('100%')

        // 身份卡
        Column({ space: SPACING.s3 }) {
          Text('当前电脑')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
            .width('100%')
          if (this.currentHost() !== undefined) {
            Text((this.currentHost() as HostEntry).name)
              .fontSize(18)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.t().ink)
              .width('100%')
            Text((this.currentHost() as HostEntry).url)
              .fontSize(14)
              .fontColor(this.t().muted)
              .width('100%')
            Row({ space: SPACING.s2 }) {
              Text('Profile: ' + (this.currentHost() as HostEntry).profile)
                .fontSize(12)
                .fontColor(this.t().ink)
                .backgroundColor(this.t().soft)
                .padding({ left: 8, right: 8, top: 3, bottom: 3 })
                .borderRadius(RADIUS.xs)
              Text(this.loginStatusLabel())
                .fontSize(12)
                .fontColor(this.hasUpstreamCookie() ? this.t().signal : this.t().warn)
                .backgroundColor(this.hasUpstreamCookie() ? this.t().tint : this.t().warm)
                .padding({ left: 8, right: 8, top: 3, bottom: 3 })
                .borderRadius(RADIUS.pill)
            }
            .width('100%')
            if ((this.currentHost() as HostEntry).username.length > 0) {
              Text('用户名：' + (this.currentHost() as HostEntry).username)
                .fontSize(13)
                .fontColor(this.t().muted)
                .width('100%')
            }
          } else {
            Text('尚未添加电脑')
              .fontSize(15)
              .fontColor(this.t().muted)
              .width('100%')
          }

          Row({ space: SPACING.s2 }) {
            Button('管理电脑')
              .layoutWeight(1)
              .height(42)
              .fontSize(14)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.onManageHosts();
              })
            Button(this.hasUpstreamCookie() ? '重新登录' : '登录')
              .layoutWeight(1)
              .height(42)
              .fontSize(14)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(this.currentId.length > 0)
              .onClick(() => {
                this.onLogin(this.currentId);
              })
          }
          .width('100%')

          if (this.hasUpstreamCookie()) {
            if (!this.confirmLogout) {
              Button('退出登录')
                .width('100%')
                .height(42)
                .fontSize(14)
                .fontColor(this.t().danger)
                .backgroundColor(this.t().cut)
                .borderRadius(RADIUS.control)
                .onClick(() => {
                  this.confirmLogout = true;
                })
            } else {
              Column({ space: SPACING.s2 }) {
                Text('确认退出登录？将清除本机保存的登录 Cookie 与内存会话状态并断开 WebSocket；电脑条目保留，可重新登录。草稿与发件箱不会删除。')
                  .fontSize(12)
                  .fontColor(this.t().ink)
                  .lineHeight(18)
                  .width('100%')
                Row({ space: SPACING.s2 }) {
                  Button('确认退出')
                    .layoutWeight(1)
                    .height(38)
                    .fontSize(13)
                    .fontColor(this.t().onPrimary)
                    .backgroundColor(this.t().danger)
                    .borderRadius(RADIUS.control)
                    .onClick(() => {
                      this.confirmLogout = false;
                      this.onLogout();
                    })
                  Button('取消')
                    .layoutWeight(1)
                    .height(38)
                    .fontSize(13)
                    .fontColor(this.t().ink)
                    .backgroundColor(this.t().soft)
                    .borderRadius(RADIUS.control)
                    .onClick(() => {
                      this.confirmLogout = false;
                    })
                }
                .width('100%')
              }
              .width('100%')
              .padding(SPACING.s3)
              .backgroundColor(this.t().cut)
              .borderRadius(RADIUS.control)
            }
          }
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })

        // 配对设备（M9）：GET /hub/me 当前设备卡片 + GET /hub/devices 列表 + 撤销
        Column({ space: SPACING.s3 }) {
          Row({ space: SPACING.s2 }) {
            Text('配对设备')
              .fontSize(THEME_SECTION.size)
              .fontWeight(FontWeight.Bold)
              .fontColor(this.t().ink)
              .layoutWeight(1)
            Text(this.mePaired ? '本机已配对' : '本机未配对')
              .fontSize(12)
              .fontColor(this.mePaired ? this.t().signal : this.t().warn)
              .backgroundColor(this.mePaired ? this.t().tint : this.t().warm)
              .padding({ left: 8, right: 8, top: 3, bottom: 3 })
              .borderRadius(RADIUS.pill)
            Button(this.devicesLoading ? '读取中' : '刷新')
              .height(32)
              .fontSize(12)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .enabled(!this.devicesLoading && !this.revokeBusy)
              .onClick(() => {
                this.loadDevices();
              })
          }
          .width('100%')

          // 当前设备卡片（/hub/me paired + 设备信息）
          Column({ space: 4 }) {
            Row({ space: SPACING.s2 }) {
              Text('当前设备')
                .fontSize(12)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().onPrimary)
                .backgroundColor(this.t().primary)
                .padding({ left: 8, right: 8, top: 3, bottom: 3 })
                .borderRadius(RADIUS.pill)
              Text(this.meDeviceName.length > 0 ? this.meDeviceName : '本机')
                .fontSize(15)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().ink)
                .layoutWeight(1)
                .maxLines(1)
                .textOverflow({ overflow: TextOverflow.Ellipsis })
              Text(this.mePaired ? 'paired=true' : 'paired=false')
                .fontSize(11)
                .fontColor(this.mePaired ? this.t().signal : this.t().warn)
            }
            .width('100%')

            Text('设备 ID：' + (this.meDeviceId.length > 0 ? this.meDeviceId : '—'))
              .fontSize(11)
              .fontColor(this.t().muted)
              .width('100%')
            Text('配对时间：' + formatDeviceTime(this.selfCreated()) + ' · 最近活动：' + formatDeviceTime(this.selfLastSeen()))
              .fontSize(11)
              .fontColor(this.t().muted)
              .width('100%')
            Text('有效期至：' + formatDeviceTime(this.meExpires))
              .fontSize(11)
              .fontColor(this.t().muted)
              .width('100%')
            if (this.devicesLoaded && !this.mePaired) {
              Text('本机当前未配对（/hub/me paired=false）：设备可能已被撤销，请重新登录或重新配对。')
                .fontSize(12)
                .fontColor(this.t().warn)
                .lineHeight(18)
                .width('100%')
            }
          }
          .width('100%')
          .padding(SPACING.s3)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)

          if (this.devicesNotice.length > 0) {
            Text(this.devicesNotice)
              .fontSize(12)
              .fontColor(this.t().signal)
              .width('100%')
              .padding(SPACING.s2)
              .backgroundColor(this.t().tint)
              .borderRadius(RADIUS.xs)
          }
          if (this.devicesError.length > 0) {
            Text(this.devicesError)
              .fontSize(12)
              .fontColor(this.t().danger)
              .width('100%')
              .lineHeight(18)
              .padding(SPACING.s2)
              .backgroundColor(this.t().cut)
              .borderRadius(RADIUS.xs)
          }
          if (this.devicesLoading && this.devices.length === 0) {
            Text('正在读取配对设备…')
              .fontSize(12)
              .fontColor(this.t().muted)
              .width('100%')
          } else if (this.devicesLoaded && this.devices.length === 0) {
            Text('这台电脑没有返回配对设备记录')
              .fontSize(12)
              .fontColor(this.t().muted)
              .width('100%')
          }
          if (this.devicesHintText().length > 0) {
            Text(this.devicesHintText())
              .fontSize(12)
              .fontColor(this.t().muted)
              .lineHeight(18)
              .width('100%')
          }
          if (this.devices.length > 0) {
            Column({ space: SPACING.s2 }) {
              ForEach(this.devices, (d: DeviceItem) => {
                this.deviceRow(d)
              }, (d: DeviceItem) => d.id + '|' + (d.self ? '1' : '0') + '|' + d.lastSeen.toString() +
                '|' + (this.pendingRevokeId === d.id ? '1' : '0') + '|' + (this.revokeBusy ? '1' : '0'))
            }
            .width('100%')
          }

          Text('设备列表来自 GET /hub/devices（非电脑本机访问时只返回本机）；撤销调用 DELETE /hub/devices/{id}，成功后 Hub 会立即以 WS 1008 device revoked 断开该设备。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })

        // 工作身份 Profile 切换（M5）：GET /api/profiles → 写回 host.profile → 重连/重拉
        Column({ space: SPACING.s3 }) {
          Row({ space: SPACING.s2 }) {
            Text('工作身份 Profile')
              .fontSize(THEME_SECTION.size)
              .fontWeight(FontWeight.Bold)
              .fontColor(this.t().ink)
              .layoutWeight(1)
            Text('当前：' + this.currentProfile())
              .fontSize(12)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .padding({ left: 8, right: 8, top: 3, bottom: 3 })
              .borderRadius(RADIUS.pill)
            Button(this.profilesLoading ? '读取中' : '刷新')
              .height(32)
              .fontSize(12)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .enabled(!this.profilesLoading && !this.profileBusy)
              .onClick(() => {
                this.loadProfiles();
              })
          }
          .width('100%')

          if (this.profileNotice.length > 0) {
            Text(this.profileNotice)
              .fontSize(12)
              .fontColor(this.t().ink)
              .width('100%')
              .padding(SPACING.s2)
              .backgroundColor(this.t().warm)
              .borderRadius(RADIUS.xs)
          }

          if (this.pendingProfile.length > 0) {
            Column({ space: SPACING.s2 }) {
              Text('切换到「' + this.pendingProfile + '」会重新加载并重连这台电脑（按新 Profile 重拉会话）。')
                .fontSize(13)
                .fontColor(this.t().ink)
                .width('100%')
              Row({ space: SPACING.s2 }) {
                Button(this.profileBusy ? '切换中…' : '确认切换')
                  .layoutWeight(1)
                  .height(38)
                  .fontSize(13)
                  .fontColor(this.t().onPrimary)
                  .backgroundColor(this.t().primary)
                  .borderRadius(RADIUS.control)
                  .enabled(!this.profileBusy)
                  .onClick(() => {
                    this.confirmProfileSwitch();
                  })
                Button('取消')
                  .layoutWeight(1)
                  .height(38)
                  .fontSize(13)
                  .fontColor(this.t().ink)
                  .backgroundColor(this.t().soft)
                  .borderRadius(RADIUS.control)
                  .enabled(!this.profileBusy)
                  .onClick(() => {
                    this.pendingProfile = '';
                  })
              }
              .width('100%')
            }
            .width('100%')
            .padding(SPACING.s3)
            .backgroundColor(this.t().warm)
            .borderRadius(RADIUS.control)
          }

          if (this.profilesError.length > 0) {
            Text(this.profilesError)
              .fontSize(12)
              .fontColor(this.t().warn)
              .width('100%')
              .lineHeight(18)
          } else if (this.profilesLoading && this.profiles.length === 0) {
            Text('正在读取 Profile…')
              .fontSize(12)
              .fontColor(this.t().muted)
              .width('100%')
          } else if (this.profiles.length === 0) {
            Text('没有读到可用的 Profile')
              .fontSize(12)
              .fontColor(this.t().muted)
              .width('100%')
          } else {
            Column({ space: SPACING.s2 }) {
              ForEach(this.profiles, (pf: ProfileItem) => {
                Row({ space: SPACING.s2 }) {
                  Column({ space: 2 }) {
                    Text(pf.displayName)
                      .fontSize(14)
                      .fontWeight(FontWeight.Medium)
                      .fontColor(this.t().ink)
                      .width('100%')
                    Text(pf.name + (pf.isDefault ? ' · 默认' : '') +
                      (pf.gatewayRunning ? ' · 运行中' : ' · 未运行'))
                      .fontSize(11)
                      .fontColor(this.t().muted)
                      .width('100%')
                  }
                  .layoutWeight(1)
                  .alignItems(HorizontalAlign.Start)
                  Text(pf.name === this.currentProfile() ? '当前' : '切换')
                    .fontSize(12)
                    .fontColor(pf.name === this.currentProfile() ? this.t().signal : this.t().muted)
                    .backgroundColor(pf.name === this.currentProfile() ? this.t().tint : this.t().soft)
                    .padding({ left: 8, right: 8, top: 3, bottom: 3 })
                    .borderRadius(RADIUS.pill)
                }
                .width('100%')
                .padding({ left: SPACING.s3, right: SPACING.s3, top: SPACING.s2, bottom: SPACING.s2 })
                .backgroundColor(this.t().bg)
                .borderRadius(RADIUS.xs)
                .border({
                  width: SIZES.border,
                  color: pf.name === this.currentProfile() ? this.t().signal : this.t().line
                })
                .onClick(() => {
                  this.askProfileSwitch(pf.name);
                })
              }, (pf: ProfileItem) => pf.name + '|' + (pf.gatewayRunning ? '1' : '0') + '|' +
                (pf.isDefault ? '1' : '0') + '|' + pf.displayName)
            }
            .width('100%')
          }

          Text('切换只保存本机当前电脑的 activeProfile 并重新加载；不调用 POST /api/profiles/active。REST 与 WS 都会带 profile 参数。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })

        // 主题
        Column({ space: SPACING.s3 }) {
          Text('外观主题')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
            .width('100%')
          Text('当前：' + themeModeLabel(this.themeMode))
            .fontSize(THEME_CAPTION.size)
            .fontColor(this.t().muted)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            ForEach(THEME_OPTIONS, (mode: string) => {
              Button(themeModeLabel(mode))
                .layoutWeight(1)
                .height(40)
                .fontSize(13)
                .fontColor(this.themeMode === mode ? this.t().onPrimary : this.t().signal)
                .backgroundColor(this.themeMode === mode ? this.t().signal : this.t().tint)
                .borderRadius(RADIUS.control)
                .onClick(() => {
                  this.changeTheme(mode);
                })
            }, (mode: string) => mode)
          }
          .width('100%')
          Text('选择会立即生效并保存；「跟随系统」会随系统深浅色自动切换。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .width('100%')
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })

        // 通知与后台限制（M4）
        Column({ space: SPACING.s3 }) {
          Text('通知与后台')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
            .width('100%')

          Row({ space: SPACING.s2 }) {
            Column({ space: 2 }) {
              Text('审批/澄清通知')
                .fontSize(15)
                .fontColor(this.t().ink)
                .width('100%')
              Text('有审批或澄清请求时提醒（默认开启）')
                .fontSize(11)
                .fontColor(this.t().muted)
                .width('100%')
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)
            Toggle({ type: ToggleType.Switch, isOn: this.notifyAsk })
              .enabled(!this.notifyPrefBusy)
              .onChange((isOn: boolean) => {
                this.changeNotifyAsk(isOn);
              })
          }
          .width('100%')

          Row({ space: SPACING.s2 }) {
            Column({ space: 2 }) {
              Text('完成通知')
                .fontSize(15)
                .fontColor(this.t().ink)
                .width('100%')
              Text('回复完成时提醒（默认开启）')
                .fontSize(11)
                .fontColor(this.t().muted)
                .width('100%')
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)
            Toggle({ type: ToggleType.Switch, isOn: this.notifyDone })
              .enabled(!this.notifyPrefBusy)
              .onChange((isOn: boolean) => {
                this.changeNotifyDone(isOn);
              })
          }
          .width('100%')

          if (this.notifyPrefNotice.length > 0) {
            Text(this.notifyPrefNotice)
              .fontSize(12)
              .fontColor(this.t().muted)
              .width('100%')
          }

          Divider().color(this.t().line)

          Row({ space: SPACING.s2 }) {
            Text('系统通知开关')
              .fontSize(15)
              .fontColor(this.t().ink)
              .layoutWeight(1)
            Text(notifyStateLabel(this.notifState))
              .fontSize(12)
              .fontColor(notifyStateIsEnabled(this.notifState) ? this.t().signal : this.t().warn)
              .backgroundColor(notifyStateIsEnabled(this.notifState) ? this.t().tint : this.t().warm)
              .padding({ left: 8, right: 8, top: 3, bottom: 3 })
              .borderRadius(RADIUS.pill)
          }
          .width('100%')

          Row({ space: SPACING.s2 }) {
            if (this.notifState === NOTIFY_STATE_DISABLED || this.notifState === NOTIFY_STATE_UNKNOWN) {
              Button(this.notifBusy ? '请求中…' : '请求通知权限')
                .layoutWeight(1)
                .height(40)
                .fontSize(13)
                .fontColor(this.t().onPrimary)
                .backgroundColor(this.t().primary)
                .borderRadius(RADIUS.control)
                .enabled(!this.notifBusy)
                .onClick(() => {
                  this.requestNotification();
                })
            }
            Button('刷新状态')
              .layoutWeight(1)
              .height(40)
              .fontSize(13)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .borderRadius(RADIUS.control)
              .enabled(!this.notifBusy)
              .onClick(() => {
                this.refreshNotification();
              })
          }
          .width('100%')

          if (this.notifState === NOTIFY_STATE_DISABLED) {
            Text('系统通知未开启：即使「审批/澄清通知」「完成通知」开关开启，审批 / 澄清 / 完成也不会出现在系统通知栏，只能回到应用内查看。首次请求后若被拒绝，系统不会再次弹窗，需要到系统设置手动开启。')
              .fontSize(12)
              .fontColor(this.t().muted)
              .lineHeight(18)
              .width('100%')
          }
          if (this.notifState === NOTIFY_STATE_UNKNOWN) {
            Text('当前无法确认系统通知授权状态（查询接口异常）。请到系统设置 → 应用与元服务 → AgentHub → 通知 确认；即使状态未知，应用仍会按上方两个开关与权限检查尝试发布。')
              .fontSize(12)
              .fontColor(this.t().muted)
              .lineHeight(18)
              .width('100%')
          }
          if (this.notifHint.length > 0) {
            Text(this.notifHint)
              .fontSize(12)
              .fontColor(this.t().warn)
              .lineHeight(18)
              .width('100%')
              .padding(SPACING.s2)
              .backgroundColor(this.t().warm)
              .borderRadius(RADIUS.xs)
          }

          Divider().color(this.t().line)

          Text('后台限制说明')
            .fontSize(14)
            .fontWeight(FontWeight.Medium)
            .fontColor(this.t().ink)
            .width('100%')
          Text('· 鸿蒙系统没有适合 IM 长连接的连续任务类型，应用退到后台后 WebSocket 可能被冻结或断开。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
          Text('· 本应用不承诺后台保活，也不提供“随时推送”；后台期间可能收不到审批 / 澄清 / 完成通知。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
          Text('· 回到前台会自动重连并 session.resume 补拉；本地通知只在进程仍存活且系统通知已开启时发出。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
          Text('· 通知只显示「需要你审批 / 请你回答 / 回复已完成 + 会话标题」，锁屏不显示命令或消息正文。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })

        // 更多设置入口（M7）
        Column({ space: SPACING.s2 }) {
          Text('更多')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Column({ space: 2 }) {
              Text('更多设置')
                .fontSize(15)
                .fontColor(this.t().ink)
                .width('100%')
              Text('模型信息、会话统计、清理空会话、检查更新')
                .fontSize(12)
                .fontColor(this.t().muted)
                .width('100%')
            }
            .layoutWeight(1)
            .alignItems(HorizontalAlign.Start)
            Text('进入 ›')
              .fontSize(13)
              .fontColor(this.t().signal)
          }
          .width('100%')
          .padding({ top: SPACING.s2, bottom: SPACING.s2 })
          .onClick(() => {
            this.onOpenMoreSettings();
          })
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })

        // 关于 / 版本
        Column({ space: SPACING.s2 }) {
          Text('关于')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
            .width('100%')
          Text('AgentHub Native · M7')
            .fontSize(THEME_ROW.size)
            .fontColor(this.t().ink)
            .width('100%')
          Text('版本 1.0.0 (1000000)')
            .fontSize(14)
            .fontColor(this.t().muted)
            .width('100%')
          Text('ArkTS / ArkUI 原生实现 · 纯原生界面')
            .fontSize(THEME_CAPTION.size)
            .fontColor(this.t().muted)
            .width('100%')
          Text('M7：更多设置（模型信息/统计/清理空会话/检查更新）+ 消息复制 + 通知偏好。')
            .fontSize(THEME_CAPTION.size)
            .fontColor(this.t().muted)
            .width('100%')
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })
      }
      .width('100%')
      .padding(SPACING.s4)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
    .scrollBar(BarState.Off)
    .align(Alignment.Top)
  }
}
