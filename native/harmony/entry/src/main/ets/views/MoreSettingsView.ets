import { http } from '@kit.NetworkKit';
import { HostEntry } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubErrorKind, HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import { apiErrorDetail } from '../state/M5Logic';
import {
  EmptyCountInfo,
  EmptyDeleteOutcome,
  ModelInfo,
  SessionStats,
  StatsSource,
  UpdateCheckInfo,
  buildEmptyCountPath,
  buildEmptyDeletePath,
  buildModelInfoPath,
  buildSessionStatsPath,
  buildUpdateCheckPath,
  capabilitiesLabel,
  emptyCountInfo,
  emptyModelInfo,
  emptySessionStats,
  emptyUpdateCheck,
  formatStatValue,
  formatTokenCount,
  makeEmptyRequestId,
  modelInfoHasContent,
  parseEmptyCountInfo,
  parseEmptyDelete,
  parseModelInfo,
  parseSessionStats,
  parseUpdateCheck,
  sessionStatsHasData,
  updateCheckHasContent,
  updateSummary
} from '../state/M7Logic';
import {
  RADIUS,
  SIZES,
  SPACING,
  THEME_BODY,
  THEME_CAPTION,
  THEME_SECTION,
  ThemeTokens,
  tokensFor
} from '../theme/Tokens';

/**
 * 更多设置页（M7，二级页）：
 * - 模型信息：GET /api/model/info?profile=（只读展示，不修改模型配置）
 * - 会话统计：GET /api/sessions/stats
 * - 空会话：GET /api/sessions/empty/count?profile= → 二次确认 → DELETE /api/sessions/empty
 *   （带 keep_pinned=false、request_id；计数带 revision/generation 时才带栅栏；409 提示刷新）
 * - 检查更新：GET /api/hermes/update/check?force=true（只读，不 POST 更新）
 * 均有加载 / 错误（可重试）/ 空态；运行期 UNVERIFIED。
 */
@Component
export struct MoreSettingsView {
  @Prop hostId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  /** 清空空会话后通知 Index 刷新会话列表。 */
  onSessionsChanged: () => void = () => {
  };

  @State hostName: string = '';
  @State hostProfile: string = 'default';
  @State missingHost: boolean = false;
  @State missingCookie: boolean = false;
  @State expired: boolean = false;

  @State model: ModelInfo = emptyModelInfo();
  @State modelLoaded: boolean = false;
  @State modelLoading: boolean = false;
  @State modelError: string = '';

  @State stats: SessionStats = emptySessionStats();
  @State statsLoaded: boolean = false;
  @State statsLoading: boolean = false;
  @State statsError: string = '';

  @State emptyInfo: EmptyCountInfo = emptyCountInfo();
  @State emptyLoaded: boolean = false;
  @State emptyLoading: boolean = false;
  @State emptyError: string = '';
  @State emptyBusy: boolean = false;
  @State emptyConfirm: boolean = false;
  @State emptyNotice: string = '';

  @State update: UpdateCheckInfo = emptyUpdateCheck();
  @State updateLoaded: boolean = false;
  @State updateLoading: boolean = false;
  @State updateError: string = '';

  private host: HostEntry | null = null;
  private cookie: string = '';
  private modelSeq: number = 0;
  private statsSeq: number = 0;
  private emptySeq: number = 0;
  private deleteSeq: number = 0;
  private updateSeq: number = 0;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    this.init();
  }

  private async init(): Promise<void> {
    const hosts: HostEntry[] = await Prefs.loadHosts();
    let found: HostEntry | undefined = undefined;
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.hostId) {
        found = hosts[i];
        break;
      }
    }
    if (found === undefined) {
      this.missingHost = true;
      return;
    }
    this.host = found;
    this.hostName = found.name;
    this.hostProfile = found.profile.length > 0 ? found.profile : 'default';
    const cookie: string = await Prefs.getCookieAsync(found.id);
    if (cookie.length === 0) {
      this.missingCookie = true;
      return;
    }
    this.cookie = cookie;
    this.refreshAll();
  }

  private refreshAll(): void {
    this.expired = false;
    this.loadModel();
    this.loadStats();
    this.loadEmpty();
    this.loadUpdate();
  }

  private async send(method: http.RequestMethod, path: string, readTimeoutMs: number): Promise<HubResponse | null> {
    const host: HostEntry | null = this.host;
    if (host === null) {
      return null;
    }
    const req: HubRequest = {
      origin: host.url,
      method: method,
      path: path,
      profile: host.profile,
      cookie: this.cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: readTimeoutMs,
      includeProfile: false
    };
    const res: HubResponse = await HubHttp.send(req);
    if (res.reached && res.cookies.length > 0) {
      const merged: string = mergeCookieHeader(this.cookie, res.cookies);
      if (merged !== this.cookie) {
        this.cookie = merged;
        try {
          await Prefs.setCookie(host.id, merged);
        } catch (err) {
          // 合并写回失败不影响本次请求
        }
      }
    }
    return res;
  }

  private failureText(prefix: string, res: HubResponse): string {
    if (!res.reached) {
      if (res.kind === HubErrorKind.TIMEOUT) {
        return prefix + '：请求超时，请稍后重试';
      }
      return prefix + '：' + describeNetworkError(res);
    }
    if (res.status === 401) {
      this.expired = true;
      return '登录已过期，请重新登录';
    }
    if (res.status === 403) {
      return prefix + '：Hub 拒绝了访问（HTTP 403）';
    }
    if (res.status === 502) {
      return prefix + '：电脑上的 Hermes 网关未运行（HTTP 502）';
    }
    const detail: string = apiErrorDetail(res.body);
    return prefix + '（HTTP ' + res.status.toString() + (detail.length > 0 ? '：' + detail : '') + '）';
  }

  private async loadModel(): Promise<void> {
    const seq: number = ++this.modelSeq;
    this.modelLoading = true;
    this.modelError = '';
    const res: HubResponse | null = await this.send(http.RequestMethod.GET,
      buildModelInfoPath(this.hostProfile), 15000);
    if (seq !== this.modelSeq) {
      return;
    }
    this.modelLoading = false;
    if (res === null) {
      return;
    }
    if (!res.reached || res.status !== 200) {
      this.modelLoaded = false;
      this.model = emptyModelInfo();
      this.modelError = this.failureText('读取模型信息失败', res);
      return;
    }
    const info: ModelInfo | null = parseModelInfo(res.body);
    if (info === null) {
      this.modelLoaded = false;
      this.model = emptyModelInfo();
      this.modelError = '模型信息返回格式异常，请稍后重试';
      return;
    }
    this.model = info;
    this.modelLoaded = true;
  }

  private async loadStats(): Promise<void> {
    const seq: number = ++this.statsSeq;
    this.statsLoading = true;
    this.statsError = '';
    const res: HubResponse | null = await this.send(http.RequestMethod.GET,
      buildSessionStatsPath(), 15000);
    if (seq !== this.statsSeq) {
      return;
    }
    this.statsLoading = false;
    if (res === null) {
      return;
    }
    if (!res.reached || res.status !== 200) {
      this.statsLoaded = false;
      this.stats = emptySessionStats();
      this.statsError = this.failureText('读取会话统计失败', res);
      return;
    }
    const parsed: SessionStats | null = parseSessionStats(res.body);
    if (parsed === null) {
      this.statsLoaded = false;
      this.stats = emptySessionStats();
      this.statsError = '会话统计返回格式异常，请稍后重试';
      return;
    }
    this.stats = parsed;
    this.statsLoaded = true;
  }

  private async loadEmpty(): Promise<void> {
    const seq: number = ++this.emptySeq;
    this.emptyLoading = true;
    this.emptyError = '';
    const res: HubResponse | null = await this.send(http.RequestMethod.GET,
      buildEmptyCountPath(this.hostProfile), 15000);
    if (seq !== this.emptySeq) {
      return;
    }
    this.emptyLoading = false;
    if (res === null) {
      return;
    }
    if (!res.reached || res.status !== 200) {
      this.emptyLoaded = false;
      this.emptyInfo = emptyCountInfo();
      this.emptyError = this.failureText('读取空会话失败', res);
      return;
    }
    const info: EmptyCountInfo | null = parseEmptyCountInfo(res.body);
    if (info === null) {
      this.emptyLoaded = false;
      this.emptyInfo = emptyCountInfo();
      this.emptyError = '空会话计数返回格式异常，请稍后重试';
      return;
    }
    this.emptyInfo = info;
    this.emptyLoaded = true;
  }

  private async doCleanEmpty(): Promise<void> {
    if (this.emptyBusy || this.host === null) {
      return;
    }
    if (!this.emptyLoaded || this.emptyInfo.count <= 0) {
      this.emptyConfirm = false;
      return;
    }
    const seq: number = ++this.deleteSeq;
    this.emptyBusy = true;
    this.emptyError = '';
    this.emptyNotice = '';
    const requestId: string = makeEmptyRequestId('empty', Date.now(), Math.random());
    const path: string = buildEmptyDeletePath(this.hostProfile, this.emptyInfo, requestId);
    const res: HubResponse | null = await this.send(http.RequestMethod.DELETE, path, 20000);
    if (seq !== this.deleteSeq) {
      return;
    }
    this.emptyBusy = false;
    this.emptyConfirm = false;
    if (res === null) {
      return;
    }
    if (!res.reached) {
      this.emptyError = this.failureText('清理空会话失败', res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.emptyError = '登录已过期，请重新登录';
      return;
    }
    const outcome: EmptyDeleteOutcome = parseEmptyDelete(res.status, res.body);
    if (outcome.ok) {
      this.emptyNotice = outcome.message;
      this.emptyInfo = { count: 0, revision: -1, generation: -1 };
      this.emptyLoaded = true;
      this.onSessionsChanged();
      this.loadEmpty();
      return;
    }
    // 失败（含 409 session_pinned / revision）：保留计数并提示刷新
    this.emptyError = outcome.message;
  }

  private async loadUpdate(): Promise<void> {
    const seq: number = ++this.updateSeq;
    this.updateLoading = true;
    this.updateError = '';
    const res: HubResponse | null = await this.send(http.RequestMethod.GET,
      buildUpdateCheckPath(true), 10000);
    if (seq !== this.updateSeq) {
      return;
    }
    this.updateLoading = false;
    if (res === null) {
      return;
    }
    if (!res.reached) {
      this.updateLoaded = false;
      this.update = emptyUpdateCheck();
      if (res.kind === HubErrorKind.TIMEOUT) {
        this.updateError = '检查更新超时，请稍后重试';
      } else {
        this.updateError = '检查更新失败：' + describeNetworkError(res);
      }
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.updateLoaded = false;
      this.update = emptyUpdateCheck();
      this.updateError = '登录已过期，请重新登录';
      return;
    }
    if (res.status !== 200) {
      this.updateLoaded = false;
      this.update = emptyUpdateCheck();
      this.updateError = this.failureText('检查更新失败', res);
      return;
    }
    const info: UpdateCheckInfo | null = parseUpdateCheck(res.body);
    if (info === null) {
      this.updateLoaded = false;
      this.update = emptyUpdateCheck();
      this.updateError = '更新检查返回格式异常，请稍后重试';
      return;
    }
    this.update = info;
    this.updateLoaded = true;
  }

  // ---------- UI ----------

  @Builder
  topBar() {
    Row({ space: SPACING.s2 }) {
      Button('‹ 返回')
        .height(36)
        .fontSize(13)
        .fontColor(this.t().signal)
        .backgroundColor(this.t().tint)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.onBack();
        })
      Column({ space: 2 }) {
        Text('更多设置')
          .fontSize(22)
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

      Button('全部刷新')
        .height(36)
        .fontSize(13)
        .fontColor(this.t().signal)
        .backgroundColor(this.t().tint)
        .borderRadius(RADIUS.control)
        .enabled(!this.modelLoading && !this.statsLoading && !this.emptyLoading && !this.updateLoading)
        .onClick(() => {
          this.refreshAll();
        })
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s4, bottom: SPACING.s3 })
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
      if (actionLabel.length > 0) {
        Button(actionLabel)
          .width('100%')
          .height(42)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            action();
          })
      }
    }
    .width('100%')
    .padding(SPACING.s6)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
    .margin({ top: SPACING.s6 })
  }

  @Builder
  kvRow(label: string, value: string) {
    Row({ space: SPACING.s2 }) {
      Text(label)
        .fontSize(12)
        .fontColor(this.t().muted)
        .width(96)
      Text(value)
        .fontSize(13)
        .fontColor(this.t().ink)
        .layoutWeight(1)
    }
    .width('100%')
    .padding({ top: 3, bottom: 3 })
  }

  @Builder
  errorBlock(message: string, onRetry: () => void) {
    Column({ space: SPACING.s2 }) {
      Text(message)
        .fontSize(12)
        .fontColor(this.t().danger)
        .lineHeight(18)
        .width('100%')
      Row({ space: SPACING.s2 }) {
        Button('重试')
          .height(34)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            onRetry();
          })
        if (this.expired) {
          Button('重新登录')
            .height(34)
            .fontSize(12)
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
  }

  @Builder
  modelSection() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text('模型信息')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
        Button(this.modelLoading ? '读取中…' : '刷新')
          .height(32)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.modelLoading)
          .onClick(() => {
            this.loadModel();
          })
      }
      .width('100%')

      if (this.modelLoading && !this.modelLoaded) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
          Text('正在读取模型信息…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
      } else if (this.modelError.length > 0) {
        this.errorBlock(this.modelError, () => {
          this.loadModel();
        })
      } else if (!this.modelLoaded || !modelInfoHasContent(this.model)) {
        Text('未返回模型信息（模型、提供方与上下文均为空）。')
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      } else {
        this.kvRow('模型', this.model.model.length > 0 ? this.model.model : '—')
        this.kvRow('提供方', this.model.provider.length > 0 ? this.model.provider : '—')
        this.kvRow('上下文窗口', formatTokenCount(this.model.effectiveContextLength))
        this.kvRow('配置覆盖窗口', this.model.configContextLength > 0 ?
          formatTokenCount(this.model.configContextLength) : '未设置')
        this.kvRow('自动识别窗口', formatTokenCount(this.model.autoContextLength))
        this.kvRow('最大输出', formatTokenCount(this.model.capabilities.maxOutputTokens))
        this.kvRow('模型族', this.model.capabilities.modelFamily.length > 0 ?
          this.model.capabilities.modelFamily : '—')
        this.kvRow('能力', capabilitiesLabel(this.model.capabilities))
      }

      Text('只读展示当前 Profile 的模型信息，不修改模型配置。')
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  statsSection() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text('会话与消息统计')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
        Button(this.statsLoading ? '读取中…' : '刷新')
          .height(32)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.statsLoading)
          .onClick(() => {
            this.loadStats();
          })
      }
      .width('100%')

      if (this.statsLoading && !this.statsLoaded) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
          Text('正在读取会话统计…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
      } else if (this.statsError.length > 0) {
        this.errorBlock(this.statsError, () => {
          this.loadStats();
        })
      } else if (!this.statsLoaded || !sessionStatsHasData(this.stats)) {
        Text('暂无会话统计（接口未返回任何计数）。')
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      } else {
        this.kvRow('会话总数', formatStatValue(this.stats.total))
        this.kvRow('活跃会话', formatStatValue(this.stats.active))
        this.kvRow('已归档', formatStatValue(this.stats.archived))
        this.kvRow('消息数', formatStatValue(this.stats.messages))
        if (this.stats.bySource.length > 0) {
          Divider().color(this.t().line)
          Text('来源分布')
            .fontSize(12)
            .fontColor(this.t().muted)
            .width('100%')
          ForEach(this.stats.bySource, (src: StatsSource) => {
            this.kvRow(src.label, src.count.toString())
          }, (src: StatsSource) => src.name + ':' + src.count.toString())
        }
      }
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  emptySection() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text('空会话')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
        Button(this.emptyLoading ? '读取中…' : '刷新')
          .height(32)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.emptyLoading && !this.emptyBusy)
          .onClick(() => {
            this.loadEmpty();
          })
      }
      .width('100%')

      if (this.emptyLoading && !this.emptyLoaded) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
          Text('正在读取空会话计数…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
      } else if (this.emptyError.length > 0) {
        this.errorBlock(this.emptyError, () => {
          this.loadEmpty();
        })
      } else if (!this.emptyLoaded) {
        Text('读取中…')
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      } else if (this.emptyInfo.count <= 0) {
        Text('没有空会话。')
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      } else {
        Text('有 ' + this.emptyInfo.count.toString() + ' 个空会话可清理。')
          .fontSize(13)
          .fontColor(this.t().ink)
          .width('100%')
        if (this.emptyInfo.revision >= 0 || this.emptyInfo.generation >= 0) {
          Text('计数附带版本栅栏：revision ' + formatStatValue(this.emptyInfo.revision) +
            ' · generation ' + formatStatValue(this.emptyInfo.generation) + '（清理时随请求携带）')
            .fontSize(11)
            .fontColor(this.t().muted)
            .width('100%')
        } else {
          Text('计数未返回 revision / generation，清理时不带版本栅栏。')
            .fontSize(11)
            .fontColor(this.t().muted)
            .width('100%')
        }
        if (!this.emptyConfirm) {
          Button(this.emptyBusy ? '清理中…' : '清理空会话')
            .width('100%')
            .height(38)
            .fontSize(13)
            .fontColor(this.t().danger)
            .backgroundColor(this.t().cut)
            .borderRadius(RADIUS.control)
            .enabled(!this.emptyBusy)
            .onClick(() => {
              this.emptyConfirm = true;
            })
        } else {
          Column({ space: SPACING.s2 }) {
            Text('确认清理这 ' + this.emptyInfo.count.toString() + ' 个空会话？删除后无法恢复。')
              .fontSize(13)
              .fontColor(this.t().ink)
              .lineHeight(19)
              .width('100%')
            Row({ space: SPACING.s2 }) {
              Button(this.emptyBusy ? '清理中…' : '确认清理')
                .layoutWeight(1)
                .height(36)
                .fontSize(13)
                .fontColor(this.t().onPrimary)
                .backgroundColor(this.t().danger)
                .borderRadius(RADIUS.control)
                .enabled(!this.emptyBusy)
                .onClick(() => {
                  this.doCleanEmpty();
                })
              Button('取消')
                .layoutWeight(1)
                .height(36)
                .fontSize(13)
                .fontColor(this.t().ink)
                .backgroundColor(this.t().soft)
                .borderRadius(RADIUS.control)
                .enabled(!this.emptyBusy)
                .onClick(() => {
                  this.emptyConfirm = false;
                })
            }
            .width('100%')
          }
          .width('100%')
          .padding(SPACING.s3)
          .backgroundColor(this.t().warm)
          .borderRadius(RADIUS.xs)
        }
      }

      if (this.emptyNotice.length > 0) {
        Text(this.emptyNotice)
          .fontSize(12)
          .fontColor(this.t().signal)
          .width('100%')
          .padding(SPACING.s2)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.xs)
      }

      Text('清理只删除空会话；命中置顶会话时服务端返回 409，按上方提示刷新后重试。')
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  updateSection() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text('检查更新')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
        Button(this.updateLoading ? '检查中…' : '检查更新')
          .height(32)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.updateLoading)
          .onClick(() => {
            this.loadUpdate();
          })
      }
      .width('100%')

      if (this.updateLoading && !this.updateLoaded) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
          Text('正在检查更新…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
      } else if (this.updateError.length > 0) {
        this.errorBlock(this.updateError, () => {
          this.loadUpdate();
        })
      } else if (!this.updateLoaded || !updateCheckHasContent(this.update)) {
        Text('未获取到更新信息。')
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      } else {
        Text(updateSummary(this.update))
          .fontSize(13)
          .fontColor(this.t().ink)
          .lineHeight(20)
          .width('100%')
        this.kvRow('当前版本', this.update.currentVersion.length > 0 ? this.update.currentVersion : '—')
        this.kvRow('最新版本', this.update.latestVersion.length > 0 ? this.update.latestVersion : '—')
        this.kvRow('状态', this.update.available ? '有新版本可用' : '未发现可用更新')
        if (this.update.behind > 0) {
          this.kvRow('落后提交', this.update.behind.toString())
        } else if (this.update.behind < 0) {
          this.kvRow('落后提交', '未知')
        }
        if (this.update.canApply) {
          this.kvRow('更新方式', '请在电脑端更新（手机端不会自动更新）')
        }
      }

      Text('只读检查：不调用 POST /api/hermes/update，也不会重启网关。')
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  build() {
    Column() {
      this.topBar()
      if (this.missingHost) {
        Column() {
          this.noticeCard('还没有当前电脑', '先添加一台电脑并登录，才能打开更多设置。', '返回', () => {
            this.onBack();
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.missingCookie) {
        Column() {
          this.noticeCard('尚未登录', '当前电脑还没有登录 Cookie。登录后才能读取模型信息、统计与检查更新。', '去登录', () => {
            this.onNeedLogin(this.hostId);
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else {
        Scroll() {
          Column({ space: SPACING.s4 }) {
            if (this.expired) {
              Row({ space: SPACING.s2 }) {
                Text('登录已过期，请重新登录后再试。')
                  .fontSize(12)
                  .fontColor(this.t().ink)
                  .layoutWeight(1)
                Button('重新登录')
                  .height(30)
                  .fontSize(12)
                  .fontColor(this.t().onPrimary)
                  .backgroundColor(this.t().primary)
                  .borderRadius(RADIUS.control)
                  .onClick(() => {
                    this.onNeedLogin(this.hostId);
                  })
              }
              .width('100%')
              .padding(SPACING.s3)
              .backgroundColor(this.t().warm)
              .borderRadius(RADIUS.xs)
            }
            this.modelSection()
            this.statsSection()
            this.emptySection()
            this.updateSection()
            Text('本页只读展示并可清理空会话；不修改模型配置，不触发服务端更新。')
              .fontSize(11)
              .fontColor(this.t().muted)
              .width('100%')
          }
          .width('100%')
          .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Off)
        .align(Alignment.Top)
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
