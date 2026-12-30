import { http } from '@kit.NetworkKit';
import { HostEntry, formatSessionTime } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import {
  CronJob,
  CronRun,
  CronStateInfo,
  apiErrorDetail,
  buildCronCreateBody,
  buildCronJobsPath,
  cronActionPath,
  cronJobState,
  cronRunsPath,
  cronStatusFailed,
  isValidCron,
  parseCronJobs,
  parseCronRuns
} from '../state/M5Logic';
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

interface CronPreset {
  label: string;
  expr: string;
}

interface CronHostCtx {
  host: HostEntry;
  cookie: string;
}

const PRESETS: CronPreset[] = [
  { label: '每天 9:00', expr: '0 9 * * *' },
  { label: '每天 18:00', expr: '0 18 * * *' },
  { label: '每周一 9:00', expr: '0 9 * * 1' },
  { label: '每小时', expr: '0 * * * *' }
];

/**
 * 定时任务页（M5，替换占位）：
 * - GET /api/cron/jobs（profile）列表：name / schedule / 状态；空/错/加载态
 * - 详情：GET /api/cron/jobs/{id}/runs?limit=20（裸数组或 {runs}）
 * - 暂停/恢复/立即触发：POST :id/pause|resume|trigger（页内二次确认，失败提示）
 * - 新建：name/schedule（5/6 段校验）/prompt → POST /api/cron/jobs
 */
@Component
export struct CronView {
  @Prop hostId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };

  @State loading: boolean = false;
  @State jobs: CronJob[] = [];
  @State errorText: string = '';
  @State expired: boolean = false;
  @State missingHost: boolean = false;
  @State missingCookie: boolean = false;
  @State hostName: string = '';
  @State hostProfile: string = 'default';
  @State notice: string = '';
  @State detailId: string = '';
  @State confirmAction: string = '';
  @State busyAction: string = '';
  @State runsLoading: boolean = false;
  @State runsLoaded: boolean = false;
  @State runsError: string = '';
  @State runs: CronRun[] = [];
  @State formOpen: boolean = false;
  @State formName: string = '';
  @State formSchedule: string = '';
  @State formPrompt: string = '';
  @State formError: string = '';
  @State saving: boolean = false;
  @State confirmCreate: boolean = false;
  @State confirmDiscard: boolean = false;

  private loadSeq: number = 0;
  private runsSeq: number = 0;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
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

  private async hostCtx(): Promise<CronHostCtx | null> {
    const host: HostEntry | undefined = await this.findHost();
    if (host === undefined) {
      return null;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      return null;
    }
    const ctx: CronHostCtx = { host: host, cookie: cookie };
    return ctx;
  }

  private profileOf(host: HostEntry): string {
    return host.profile.length > 0 ? host.profile : 'default';
  }

  private detailJob(): CronJob | undefined {
    for (let i = 0; i < this.jobs.length; i++) {
      if (this.jobs[i].id === this.detailId) {
        return this.jobs[i];
      }
    }
    return undefined;
  }

  private timeLabel(ms: number): string {
    if (ms <= 0) {
      return '—';
    }
    const formatted: string = formatSessionTime(ms);
    return formatted.length > 0 ? formatted : '—';
  }

  private stateColor(tone: string): string {
    if (tone === 'signal') {
      return this.t().signal;
    }
    if (tone === 'warn') {
      return this.t().warn;
    }
    return this.t().muted;
  }

  private stateBg(tone: string): string {
    if (tone === 'signal') {
      return this.t().tint;
    }
    if (tone === 'warn') {
      return this.t().warm;
    }
    return this.t().soft;
  }

  private resetDetail(): void {
    this.detailId = '';
    this.confirmAction = '';
    this.runs = [];
    this.runsError = '';
    this.runsLoaded = false;
    this.runsLoading = false;
    this.runsSeq++;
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
        this.jobs = [];
        this.missingHost = true;
        this.resetDetail();
      }
      return;
    }
    const host: HostEntry | undefined = await this.findHost();
    if (seq !== this.loadSeq) {
      return;
    }
    if (host === undefined) {
      this.loading = false;
      this.jobs = [];
      this.missingHost = true;
      this.resetDetail();
      return;
    }
    this.hostName = host.name;
    this.hostProfile = this.profileOf(host);
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (seq !== this.loadSeq) {
      return;
    }
    if (cookie.length === 0) {
      this.loading = false;
      this.missingCookie = true;
      this.jobs = [];
      this.resetDetail();
      return;
    }
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: buildCronJobsPath(),
      profile: host.profile,
      cookie: cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    if (seq !== this.loadSeq) {
      return;
    }
    this.loading = false;
    if (!res.reached) {
      this.errorText = '加载失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return;
    }
    if (res.status === 403) {
      this.errorText = 'Hub 拒绝了访问（HTTP 403）';
      return;
    }
    if (res.status === 502) {
      this.errorText = '电脑上的 Hermes 网关未运行（HTTP 502）';
      return;
    }
    if (res.status !== 200) {
      this.errorText = '加载定时任务失败（HTTP ' + res.status.toString() + '）';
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
    this.jobs = parseCronJobs(res.body);
    if (this.detailId.length > 0 && this.detailJob() === undefined) {
      this.resetDetail();
    }
  }

  private openDetail(job: CronJob): void {
    this.formOpen = false;
    this.confirmAction = '';
    this.notice = '';
    this.detailId = job.id;
    this.runs = [];
    this.runsError = '';
    this.runsLoaded = false;
    this.runsLoading = false;
    this.loadRuns(job.id);
  }

  private async loadRuns(id: string): Promise<void> {
    const seq: number = ++this.runsSeq;
    this.runsLoading = true;
    this.runsError = '';
    const ctx: CronHostCtx | null = await this.hostCtx();
    if (seq !== this.runsSeq || this.detailId !== id) {
      return;
    }
    if (ctx === null) {
      this.runsLoading = false;
      this.runsError = '当前电脑不存在或尚未登录';
      return;
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.GET,
      path: cronRunsPath(id),
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    if (seq !== this.runsSeq || this.detailId !== id) {
      return;
    }
    this.runsLoading = false;
    if (!res.reached) {
      this.runsError = '读取运行记录失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return;
    }
    if (res.status !== 200) {
      this.runsError = '读取运行记录失败（HTTP ' + res.status.toString() + '）' +
        (apiErrorDetail(res.body).length > 0 ? '：' + apiErrorDetail(res.body) : '');
      return;
    }
    this.runs = parseCronRuns(res.body);
    this.runsLoaded = true;
  }

  private askAction(kind: string): void {
    if (this.busyAction.length > 0) {
      return;
    }
    this.notice = '';
    this.confirmAction = kind;
  }

  private async runAction(kind: string): Promise<void> {
    const job: CronJob | undefined = this.detailJob();
    if (job === undefined || this.busyAction.length > 0) {
      return;
    }
    this.confirmAction = '';
    this.busyAction = kind + ':' + job.id;
    this.notice = '';
    const ctx: CronHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.busyAction = '';
      this.notice = '操作失败：当前电脑不存在或尚未登录';
      return;
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.POST,
      path: cronActionPath(job.id, kind),
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 20000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    this.busyAction = '';
    if (!res.reached) {
      this.notice = '操作失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return;
    }
    if (res.status !== 200) {
      const detail: string = apiErrorDetail(res.body);
      this.notice = '操作失败（HTTP ' + res.status.toString() + '）' + (detail.length > 0 ? '：' + detail : '');
      return;
    }
    if (kind === 'pause') {
      this.notice = '已暂停任务';
    } else if (kind === 'resume') {
      this.notice = '已恢复任务';
    } else {
      this.notice = '已触发立即运行';
    }
    await this.load(true);
    if (this.detailId.length > 0 && kind === 'trigger') {
      this.loadRuns(job.id);
    }
  }

  private openForm(): void {
    this.resetDetail();
    this.formOpen = true;
    this.formName = '';
    this.formSchedule = '';
    this.formPrompt = '';
    this.formError = '';
    this.confirmDiscard = false;
    this.confirmCreate = false;
    this.notice = '';
  }

  private cronBodyError(raw: string): string {
    try {
      const parsed: Record<string, Object> = JSON.parse(raw) as Record<string, Object>;
      const okRaw: Object | undefined = parsed['ok'];
      if (okRaw === false) {
        const d: Object | undefined = parsed['detail'];
        const e: Object | undefined = parsed['error'];
        if (typeof d === 'string' && d.length > 0) {
          return d;
        }
        if (typeof e === 'string' && e.length > 0) {
          return e;
        }
        return '服务端返回 ok:false';
      }
    } catch (err) {
      // 非 JSON 响应按成功处理（兼容旧后端）
    }
    return '';
  }

  private formDirty(): boolean {
    return this.formName.trim().length > 0 || this.formSchedule.trim().length > 0 ||
      this.formPrompt.trim().length > 0;
  }

  private closeForm(): void {
    if (this.saving) {
      return;
    }
    if (this.formDirty()) {
      this.confirmDiscard = true;
      return;
    }
    this.formOpen = false;
    this.formError = '';
    this.confirmDiscard = false;
  }

  private discardForm(): void {
    this.confirmDiscard = false;
    this.formOpen = false;
    this.formError = '';
  }

  private async saveJob(confirmed: boolean = false): Promise<void> {
    if (this.saving) {
      return;
    }
    const name: string = this.formName.trim();
    const schedule: string = this.formSchedule.trim();
    const prompt: string = this.formPrompt.trim();
    if (schedule.length === 0 || prompt.length === 0) {
      this.formError = '日程和提示词都要填';
      return;
    }
    if (!isValidCron(schedule)) {
      this.formError = '日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *';
      return;
    }
    if (!confirmed) {
      // P2-9：创建前二次确认（任务会按日程自动在电脑上运行）
      this.formError = '';
      this.confirmCreate = true;
      return;
    }
    this.confirmCreate = false;
    this.saving = true;
    this.formError = '';
    const ctx: CronHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.saving = false;
      this.formError = '保存失败：当前电脑不存在或尚未登录';
      return;
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.POST,
      path: buildCronJobsPath(),
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      jsonBody: buildCronCreateBody(name, schedule, prompt),
      connectTimeoutMs: 6000,
      readTimeoutMs: 20000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    this.saving = false;
    if (!res.reached) {
      this.formError = '保存失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      this.formOpen = false;
      return;
    }
    if (res.status !== 200 && res.status !== 201) {
      const detail: string = apiErrorDetail(res.body);
      this.formError = '保存失败（HTTP ' + res.status.toString() + '）' +
        (detail.length > 0 ? '：' + detail : '');
      return;
    }
    const bodyIssue: string = this.cronBodyError(res.body);
    if (bodyIssue.length > 0) {
      this.formError = '保存失败：' + bodyIssue;
      return;
    }
    this.formOpen = false;
    this.formError = '';
    this.confirmDiscard = false;
    this.confirmCreate = false;
    this.notice = '已创建定时任务';
    await this.load(true);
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
        Text('定时任务')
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
      Button('新建')
        .height(36)
        .fontSize(13)
        .fontColor(this.t().onPrimary)
        .backgroundColor(this.t().primary)
        .borderRadius(RADIUS.control)
        .enabled(!this.saving)
        .onClick(() => {
          this.openForm();
        })
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s4, bottom: SPACING.s3 })
  }

  @Builder
  noticeBanner() {
    Row({ space: SPACING.s2 }) {
      Text(this.notice)
        .fontSize(12)
        .fontColor(this.t().ink)
        .layoutWeight(1)
      Text('关闭')
        .fontSize(12)
        .fontColor(this.t().signal)
        .onClick(() => {
          this.notice = '';
        })
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s2, bottom: SPACING.s2 })
    .backgroundColor(this.t().warm)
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
    .padding(SPACING.s5)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
    .alignItems(HorizontalAlign.Center)
  }

  @Builder
  stateBadge(job: CronJob) {
    Row({ space: 5 }) {
      Text('●')
        .fontSize(8)
        .fontColor(this.stateColor(cronJobState(job).tone))
      Text(cronJobState(job).label)
        .fontSize(11)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.stateColor(cronJobState(job).tone))
    }
    .padding({ left: 8, right: 8, top: 3, bottom: 3 })
    .backgroundColor(this.stateBg(cronJobState(job).tone))
    .borderRadius(RADIUS.pill)
  }

  @Builder
  jobCard(job: CronJob) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        this.stateBadge(job)
        Text(job.name)
          .fontSize(15)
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

      Text('日程 ' + (job.scheduleDisplay.length > 0 ? job.scheduleDisplay :
        (job.schedule.length > 0 ? job.schedule : '—')))
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')

      Row({ space: SPACING.s3 }) {
        if (job.nextRunAt > 0) {
          Text('下次 ' + this.timeLabel(job.nextRunAt))
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        if (job.lastStatus.length > 0) {
          Text('上次 ' + job.lastStatus)
            .fontSize(12)
            .fontColor(cronStatusFailed(job.lastStatus) ? this.t().danger : this.t().muted)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
      }
      .width('100%')

      if (job.prompt.length > 0) {
        Text(job.prompt)
          .fontSize(12)
          .fontColor(this.t().control)
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%')
      }
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().line })
    .onClick(() => {
      this.openDetail(job);
    })
  }

  @Builder
  runRow(run: CronRun) {
    Column({ space: 2 }) {
      Row({ space: SPACING.s2 }) {
        Text(run.status.length > 0 ? run.status : '未知')
          .fontSize(12)
          .fontWeight(FontWeight.Medium)
          .fontColor(cronStatusFailed(run.status) ? this.t().danger : this.t().signal)
        Blank()
        if (run.startedAt > 0) {
          Text(this.timeLabel(run.startedAt))
            .fontSize(11)
            .fontColor(this.t().muted)
        }
      }
      .width('100%')
      if (run.title.length > 0) {
        Text(run.title)
          .fontSize(13)
          .fontColor(this.t().ink)
          .width('100%')
      }
      if (run.preview.length > 0) {
        Text(run.preview)
          .fontSize(11)
          .fontColor(this.t().muted)
          .maxLines(3)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .width('100%')
      }
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().soft)
    .borderRadius(RADIUS.xs)
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  runsSection(id: string) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text('运行记录（最近 20 条）')
          .fontSize(14)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.t().ink)
          .layoutWeight(1)
        Button(this.runsLoading ? '读取中' : '刷新')
          .height(30)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(!this.runsLoading)
          .onClick(() => {
            this.loadRuns(id);
          })
      }
      .width('100%')

      if (this.runsLoading) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
          Text('正在读取运行记录…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
      } else if (this.runsError.length > 0) {
        Column({ space: SPACING.s2 }) {
          Text(this.runsError)
            .fontSize(12)
            .fontColor(this.t().warn)
            .width('100%')
          Button('重试')
            .height(32)
            .fontSize(12)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.loadRuns(id);
            })
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
      } else if (this.runs.length === 0) {
        Text('还没有运行记录：这个任务运行后记录会出现在这里。')
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      } else {
        Column({ space: SPACING.s2 }) {
          ForEach(this.runs, (run: CronRun) => {
            this.runRow(run)
          }, (run: CronRun) => run.id + '|' + run.status + '|' + run.startedAt.toString() + '|' + run.title + '|' + run.preview)
        }
        .width('100%')
      }
    }
    .width('100%')
    .padding({ top: SPACING.s2 })
  }

  @Builder
  detailPanel(job: CronJob) {
    Column({ space: SPACING.s3 }) {
      Row({ space: SPACING.s2 }) {
        Button('‹ 任务列表')
          .height(32)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.resetDetail();
          })
        Text(job.name)
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        this.stateBadge(job)
      }
      .width('100%')

      Column({ space: SPACING.s2 }) {
        Row({ space: SPACING.s2 }) {
          Text('日程').fontSize(13).fontColor(this.t().muted).width(76)
          Text(job.scheduleDisplay.length > 0 ? job.scheduleDisplay :
            (job.schedule.length > 0 ? job.schedule : '—'))
            .fontSize(13)
            .fontColor(this.t().ink)
            .layoutWeight(1)
        }
        .width('100%')

        Row({ space: SPACING.s2 }) {
          Text('下次运行').fontSize(13).fontColor(this.t().muted).width(76)
          Text(this.timeLabel(job.nextRunAt))
            .fontSize(13)
            .fontColor(this.t().ink)
            .layoutWeight(1)
        }
        .width('100%')

        Row({ space: SPACING.s2 }) {
          Text('上次运行').fontSize(13).fontColor(this.t().muted).width(76)
          Text(this.timeLabel(job.lastRunAt))
            .fontSize(13)
            .fontColor(this.t().ink)
            .layoutWeight(1)
        }
        .width('100%')

        if (job.lastStatus.length > 0) {
          Row({ space: SPACING.s2 }) {
            Text('上次结果').fontSize(13).fontColor(this.t().muted).width(76)
            Text(job.lastStatus)
              .fontSize(13)
              .fontColor(cronStatusFailed(job.lastStatus) ? this.t().danger : this.t().ink)
              .layoutWeight(1)
          }
          .width('100%')
        }
        if (job.lastError.length > 0) {
          Row({ space: SPACING.s2 }) {
            Text('上次错误').fontSize(13).fontColor(this.t().muted).width(76)
            Text(job.lastError)
              .fontSize(12)
              .fontColor(this.t().danger)
              .layoutWeight(1)
          }
          .width('100%')
        }
        if (job.prompt.length > 0) {
          Column({ space: 4 }) {
            Text('提示词').fontSize(13).fontColor(this.t().muted).width('100%')
            Text(job.prompt)
              .fontSize(13)
              .fontColor(this.t().ink)
              .lineHeight(20)
              .width('100%')
              .padding(SPACING.s3)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.xs)
          }
          .width('100%')
        }
      }
      .width('100%')
      .padding(SPACING.s4)
      .backgroundColor(this.t().paper)
      .borderRadius(RADIUS.control)
      .border({ width: SIZES.border, color: this.t().line })

      Row({ space: SPACING.s2 }) {
        Button(cronJobState(job).paused ? '恢复任务' : '暂停任务')
          .layoutWeight(1)
          .height(40)
          .fontSize(13)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(this.busyAction.length === 0)
          .onClick(() => {
            this.askAction(cronJobState(job).paused ? 'resume' : 'pause');
          })
        Button('立即运行一次')
          .layoutWeight(1)
          .height(40)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .enabled(this.busyAction.length === 0)
          .onClick(() => {
            this.askAction('trigger');
          })
      }
      .width('100%')

      if (this.confirmAction.length > 0) {
        Column({ space: SPACING.s2 }) {
          Text(this.confirmAction === 'trigger' ? '立即运行这个任务？会在电脑上马上执行一次。' :
            (this.confirmAction === 'pause' ? '确认暂停这个任务？暂停后到下次手动恢复前不会自动运行。' :
              '确认恢复这个任务？恢复后会按日程继续自动运行。'))
            .fontSize(13)
            .fontColor(this.t().ink)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button(this.busyAction.length > 0 ? '执行中…' : '确认')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(this.busyAction.length === 0)
              .onClick(() => {
                this.runAction(this.confirmAction);
              })
            Button('取消')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.confirmAction = '';
              })
          }
          .width('100%')
        }
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().warm)
        .borderRadius(RADIUS.control)
      }

      if (this.busyAction.length > 0) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
          Text('正在执行操作…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
      }

      Column() {
        this.runsSection(job.id)
      }
      .width('100%')
      .padding(SPACING.s4)
      .backgroundColor(this.t().paper)
      .borderRadius(RADIUS.control)
      .border({ width: SIZES.border, color: this.t().line })
    }
    .width('100%')
  }

  @Builder
  formPanel() {
    Column({ space: SPACING.s3 }) {
      Text('新建定时任务')
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
        .width('100%')

      Text('名称（选填）')
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')
      TextInput({ text: this.formName, placeholder: '例如：每天早上的待办摘要' })
        .height(42)
        .fontSize(14)
        .fontColor(this.t().ink)
        .placeholderColor(this.t().control)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.control)
        .border({ width: SIZES.border, color: this.t().line })
        .onChange((value: string) => {
          this.formName = value;
        })

      Text('日程（5 段或 6 段 cron 表达式）')
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')
      TextInput({ text: this.formSchedule, placeholder: '例如：0 9 * * *（每天 9 点）' })
        .height(42)
        .fontSize(14)
        .fontColor(this.t().ink)
        .placeholderColor(this.t().control)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.control)
        .border({ width: SIZES.border, color: this.t().line })
        .onChange((value: string) => {
          this.formSchedule = value;
        })

      Row({ space: SPACING.s2 }) {
        ForEach(PRESETS, (p: CronPreset) => {
          Button(p.label)
            .height(30)
            .fontSize(11)
            .fontColor(this.formSchedule.trim() === p.expr ? this.t().onPrimary : this.t().signal)
            .backgroundColor(this.formSchedule.trim() === p.expr ? this.t().signal : this.t().tint)
            .borderRadius(RADIUS.pill)
            .onClick(() => {
              this.formSchedule = p.expr;
            })
        }, (p: CronPreset) => p.expr)
      }
      .width('100%')

      Text('要电脑做什么（提示词）')
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')
      TextArea({ text: this.formPrompt, placeholder: '写清楚要它做的事和结果放到哪里' })
        .height(110)
        .fontSize(14)
        .fontColor(this.t().ink)
        .placeholderColor(this.t().control)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.control)
        .border({ width: SIZES.border, color: this.t().line })
        .onChange((value: string) => {
          this.formPrompt = value;
        })

      Text('按电脑上的时区执行；保存和立即运行是两回事。')
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')

      if (this.formError.length > 0) {
        Text(this.formError)
          .fontSize(12)
          .fontColor(this.t().danger)
          .width('100%')
          .padding(SPACING.s2)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.xs)
      }

      if (this.confirmCreate) {
        Column({ space: SPACING.s2 }) {
          Text('确认新建这个定时任务？保存后会在电脑上按日程自动运行；提示词内容会随任务保存。')
            .fontSize(13)
            .fontColor(this.t().ink)
            .lineHeight(18)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button(this.saving ? '保存中…' : '确认创建')
              .layoutWeight(1)
              .height(38)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(!this.saving)
              .onClick(() => {
                this.saveJob(true);
              })
            Button('返回修改')
              .layoutWeight(1)
              .height(38)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .enabled(!this.saving)
              .onClick(() => {
                this.confirmCreate = false;
              })
          }
          .width('100%')
        }
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().warm)
        .borderRadius(RADIUS.control)
      }

      if (this.confirmDiscard) {
        Column({ space: SPACING.s2 }) {
          Text('放弃未保存的修改？关闭后填写内容会丢失。')
            .fontSize(13)
            .fontColor(this.t().ink)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button('放弃修改')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().danger)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.discardForm();
              })
            Button('继续编辑')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.confirmDiscard = false;
              })
          }
          .width('100%')
        }
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().warm)
        .borderRadius(RADIUS.control)
      }

      Row({ space: SPACING.s2 }) {
        Button('取消')
          .layoutWeight(1)
          .height(42)
          .fontSize(14)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.saving)
          .onClick(() => {
            this.closeForm();
          })
        Button(this.saving ? '保存中…' : '保存')
          .layoutWeight(1)
          .height(42)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .enabled(!this.saving)
          .opacity(this.saving ? 0.45 : 1)
          .onClick(() => {
            this.saveJob();
          })
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
    .alignItems(HorizontalAlign.Start)
  }

  build() {
    Column() {
      this.topBar()
      if (this.notice.length > 0) {
        this.noticeBanner()
      }

      if (this.missingHost) {
        Column() {
          this.noticeCard('还没有当前电脑', '先添加一台电脑并登录，才能管理定时任务。', '返回', () => {
            this.onBack();
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.missingCookie) {
        Column() {
          this.noticeCard('尚未登录', '当前电脑还没有登录 Cookie。登录后才能查看定时任务。', '去登录', () => {
            this.onNeedLogin(this.hostId);
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.loading && this.jobs.length === 0 && !this.formOpen && this.detailId.length === 0) {
        Column({ space: SPACING.s3 }) {
          LoadingProgress()
            .width(32)
            .height(32)
            .color(this.t().signal)
          Text('正在加载定时任务…')
            .fontSize(14)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .margin({ top: SPACING.s8 })
      } else if (this.errorText.length > 0 && this.jobs.length === 0) {
        Column({ space: SPACING.s3 }) {
          this.noticeCard(this.expired ? '登录已过期' : '读取定时任务失败', this.errorText,
            '重试', () => {
              this.load(true);
            })
          if (this.expired) {
            Button('重新登录')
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
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.formOpen) {
        Scroll() {
          Column({ space: SPACING.s3 }) {
            this.formPanel()
          }
          .width('100%')
          .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Off)
        .align(Alignment.Top)
      } else if (this.detailId.length > 0 && this.detailJob() !== undefined) {
        Scroll() {
          Column({ space: SPACING.s3 }) {
            this.detailPanel(this.detailJob() as CronJob)
          }
          .width('100%')
          .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Off)
        .align(Alignment.Top)
      } else if (this.jobs.length === 0) {
        Column({ space: SPACING.s3 }) {
          this.noticeCard('还没有定时任务',
            '让电脑按日程自动做一件事，例如每天早上整理待办或提醒你复盘。',
            '创建第一个定时任务', () => {
              this.openForm();
            })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else {
        Scroll() {
          Column({ space: SPACING.s2 }) {
            if (this.errorText.length > 0) {
              Text('刷新失败：' + this.errorText)
                .fontSize(12)
                .fontColor(this.t().warn)
                .width('100%')
                .padding(SPACING.s2)
                .backgroundColor(this.t().warm)
                .borderRadius(RADIUS.xs)
            }
            Row() {
              Text('全部任务')
                .fontSize(12)
                .fontWeight(FontWeight.Bold)
                .fontColor(this.t().muted)
              Blank()
              Text(this.jobs.length.toString() + ' 个')
                .fontSize(12)
                .fontColor(this.t().muted)
            }
            .width('100%')
            .padding({ left: 4, right: 4 })

            ForEach(this.jobs, (job: CronJob) => {
              this.jobCard(job)
            }, (job: CronJob) => job.id + '|' + job.name + '|' + job.scheduleDisplay + '|' + job.state +
              '|' + (job.enabled ? '1' : '0') + '|' + job.lastStatus)

            Text('在电脑上执行：定时任务按电脑时间运行，手机关机也会照常执行，记录可在任务详情里查看。')
              .fontSize(THEME_CAPTION.size)
              .fontColor(this.t().muted)
              .lineHeight(THEME_CAPTION.lineHeight)
              .width('100%')
              .padding({ top: SPACING.s2 })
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
