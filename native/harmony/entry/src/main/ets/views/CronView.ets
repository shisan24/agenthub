import { http } from '@kit.NetworkKit';
import { HostEntry, formatSessionTime } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import {
  CronJob,
  apiErrorDetail,
  buildCronJobsPath,
  cronJobState,
  cronStatusFailed,
  parseCronJobs
} from '../state/M5Logic';
import {
  CRON_ACTION_CANCEL,
  CRON_ACTION_TRIGGER,
  CRON_MODE_EDIT,
  CRON_MODE_NEW,
  CronFormValues,
  CronRunEntry,
  CronWriteOutcome,
  buildCronUpdateBody,
  cronActionConfirmText,
  cronActionFailText,
  cronActionLabel,
  cronActionSuccessText,
  cronDeleteConfirmText,
  cronDeleteSuccessText,
  cronFormDirty,
  cronFormValidate,
  cronJobRunning,
  cronRunIsError,
  cronRunStatusLabel,
  cronRunTitle,
  cronSaveSuccessText,
  cronScheduleDisplayNote,
  cronWriteOutcome,
  parseCronRunHistory
} from '../state/M15Logic';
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
  @State runs: CronRunEntry[] = [];
  @State formOpen: boolean = false;
  @State formMode: string = CRON_MODE_NEW;
  @State formId: string = '';
  @State formName: string = '';
  @State formSchedule: string = '';
  @State formPrompt: string = '';
  @State formOrigName: string = '';
  @State formOrigSchedule: string = '';
  @State formOrigPrompt: string = '';
  @State formError: string = '';
  @State saving: boolean = false;
  @State confirmCreate: boolean = false;
  @State confirmDelete: boolean = false;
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
    this.confirmDelete = false;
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
    this.confirmDelete = false;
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
    const res: HubResponse = await HubHttp.cronRuns(ctx.host.url, ctx.host.profile, ctx.cookie, id);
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
      const detail: string = apiErrorDetail(res.body);
      this.runsError = '读取运行记录失败（HTTP ' + res.status.toString() + '）' +
        (detail.length > 0 ? '：' + detail : '');
      return;
    }
    this.runs = parseCronRunHistory(res.body);
    this.runsLoaded = true;
  }

  private askAction(kind: string): void {
    if (this.busyAction.length > 0) {
      return;
    }
    this.notice = '';
    this.confirmDelete = false;
    this.confirmAction = kind;
  }

  private async runAction(kind: string): Promise<void> {
    const job: CronJob | undefined = this.detailJob();
    if (job === undefined || this.busyAction.length > 0) {
      return;
    }
    this.confirmAction = '';
    this.confirmDelete = false;
    this.busyAction = kind + ':' + job.id;
    this.notice = '';
    const ctx: CronHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.busyAction = '';
      this.notice = cronActionFailText(kind, '当前电脑不存在或尚未登录');
      return;
    }
    const res: HubResponse = await HubHttp.cronAction(ctx.host.url, ctx.host.profile, ctx.cookie,
      job.id, kind);
    this.busyAction = '';
    if (!res.reached) {
      this.notice = cronActionFailText(kind, describeNetworkError(res));
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return;
    }
    const outcome: CronWriteOutcome = cronWriteOutcome(res.reached, res.status, res.body);
    if (!outcome.ok) {
      this.notice = cronActionFailText(kind, outcome.error);
      return;
    }
    this.notice = cronActionSuccessText(kind);
    await this.load(true);
    if (this.detailId.length > 0 && (kind === CRON_ACTION_TRIGGER || kind === CRON_ACTION_CANCEL)) {
      this.loadRuns(job.id);
    }
  }

  private askDelete(): void {
    if (this.busyAction.length > 0) {
      return;
    }
    this.notice = '';
    this.confirmAction = '';
    this.confirmDelete = true;
  }

  private async runDelete(): Promise<void> {
    const job: CronJob | undefined = this.detailJob();
    if (job === undefined || this.busyAction.length > 0) {
      return;
    }
    this.confirmDelete = false;
    this.busyAction = 'delete:' + job.id;
    this.notice = '';
    const ctx: CronHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.busyAction = '';
      this.notice = '删除失败：当前电脑不存在或尚未登录';
      return;
    }
    const res: HubResponse = await HubHttp.cronDelete(ctx.host.url, ctx.host.profile, ctx.cookie,
      job.id);
    this.busyAction = '';
    if (!res.reached) {
      this.notice = '删除失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return;
    }
    const outcome: CronWriteOutcome = cronWriteOutcome(res.reached, res.status, res.body);
    if (!outcome.ok) {
      this.notice = '删除失败：' + outcome.error;
      return;
    }
    this.resetDetail();
    this.notice = cronDeleteSuccessText();
    await this.load(true);
  }

  private openForm(): void {
    this.resetDetail();
    this.formOpen = true;
    this.formMode = CRON_MODE_NEW;
    this.formId = '';
    this.formName = '';
    this.formSchedule = '';
    this.formPrompt = '';
    this.formOrigName = '';
    this.formOrigSchedule = '';
    this.formOrigPrompt = '';
    this.formError = '';
    this.confirmDiscard = false;
    this.confirmCreate = false;
    this.notice = '';
  }

  private openEdit(job: CronJob): void {
    this.resetDetail();
    const expr: string = job.schedule.length > 0 ? job.schedule : job.scheduleDisplay;
    const name: string = job.name.trim();
    const schedule: string = expr.trim();
    const prompt: string = job.prompt.trim();
    this.formOpen = true;
    this.formMode = CRON_MODE_EDIT;
    this.formId = job.id;
    this.formName = name;
    this.formSchedule = schedule;
    this.formPrompt = prompt;
    this.formOrigName = name;
    this.formOrigSchedule = schedule;
    this.formOrigPrompt = prompt;
    this.formError = '';
    this.confirmDiscard = false;
    this.confirmCreate = false;
    this.notice = '';
  }

  private formValues(): CronFormValues {
    const values: CronFormValues = {
      mode: this.formMode,
      id: this.formId,
      name: this.formName,
      schedule: this.formSchedule,
      prompt: this.formPrompt,
      origName: this.formOrigName,
      origSchedule: this.formOrigSchedule,
      origPrompt: this.formOrigPrompt
    };
    return values;
  }

  private closeForm(): void {
    if (this.saving) {
      return;
    }
    if (cronFormDirty(this.formValues())) {
      this.confirmDiscard = true;
      return;
    }
    this.formOpen = false;
    this.formError = '';
    this.confirmDiscard = false;
    this.confirmCreate = false;
  }

  private discardForm(): void {
    this.confirmDiscard = false;
    this.formOpen = false;
    this.formError = '';
    this.confirmCreate = false;
  }

  private async saveJob(confirmed: boolean = false): Promise<void> {
    if (this.saving) {
      return;
    }
    const values: CronFormValues = this.formValues();
    const validation: string = cronFormValidate(values);
    if (validation.length > 0) {
      this.formError = validation;
      return;
    }
    const isEdit: boolean = values.mode === CRON_MODE_EDIT;
    if (isEdit && buildCronUpdateBody(values).length === 0) {
      this.confirmCreate = false;
      this.confirmDiscard = false;
      this.formOpen = false;
      this.formError = '';
      this.notice = '没有改动';
      return;
    }
    if (!isEdit && !confirmed) {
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
    let res: HubResponse;
    if (isEdit) {
      res = await HubHttp.cronUpdate(ctx.host.url, ctx.host.profile, ctx.cookie, values.id,
        values.name, values.schedule, values.prompt, values.origName, values.origSchedule,
        values.origPrompt);
    } else {
      res = await HubHttp.cronCreate(ctx.host.url, ctx.host.profile, ctx.cookie, values.name,
        values.schedule, values.prompt);
    }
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
    const outcome: CronWriteOutcome = cronWriteOutcome(res.reached, res.status, res.body);
    if (!outcome.ok) {
      this.formError = '保存失败：' + outcome.error;
      return;
    }
    this.formOpen = false;
    this.formError = '';
    this.confirmDiscard = false;
    this.confirmCreate = false;
    this.notice = cronSaveSuccessText(values.mode);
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
        .enabled(!this.saving && this.busyAction.length === 0)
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
  runRow(run: CronRunEntry) {
    Column({ space: 2 }) {
      Row({ space: SPACING.s2 }) {
        Text(cronRunStatusLabel(run.status))
          .fontSize(12)
          .fontWeight(FontWeight.Medium)
          .fontColor(cronRunIsError(run.status) ? this.t().danger :
            (cronRunStatusLabel(run.status) === '已取消' || cronRunStatusLabel(run.status) === '等待中' ?
              this.t().muted : this.t().signal))
        Blank()
        if (run.startedAt > 0) {
          Text(this.timeLabel(run.startedAt))
            .fontSize(11)
            .fontColor(this.t().muted)
        }
      }
      .width('100%')
      Text(cronRunTitle(run))
        .fontSize(13)
        .fontColor(this.t().ink)
        .width('100%')
      if (run.output.length > 0) {
        Text(run.output)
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
          ForEach(this.runs, (run: CronRunEntry) => {
            this.runRow(run)
          }, (run: CronRunEntry) => run.id + '|' + run.status + '|' + run.startedAt.toString() + '|' + run.summary + '|' + run.output)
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
        Button(cronJobState(job).paused ? cronActionLabel('resume') : cronActionLabel('pause'))
          .layoutWeight(1)
          .height(40)
          .fontSize(13)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(this.busyAction.length === 0)
          .opacity(this.busyAction.length === 0 ? 1 : 0.5)
          .onClick(() => {
            this.askAction(cronJobState(job).paused ? 'resume' : 'pause');
          })
        Button(cronActionLabel('trigger'))
          .layoutWeight(1)
          .height(40)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .enabled(this.busyAction.length === 0)
          .opacity(this.busyAction.length === 0 ? 1 : 0.5)
          .onClick(() => {
            this.askAction('trigger');
          })
      }
      .width('100%')

      if (cronJobRunning(job)) {
        Button(cronActionLabel('cancel'))
          .width('100%')
          .height(40)
          .fontSize(13)
          .fontColor(this.t().danger)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.control)
          .enabled(this.busyAction.length === 0)
          .opacity(this.busyAction.length === 0 ? 1 : 0.5)
          .onClick(() => {
            this.askAction('cancel');
          })
      }

      Row({ space: SPACING.s2 }) {
        Button('编辑任务')
          .layoutWeight(1)
          .height(40)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(this.busyAction.length === 0)
          .opacity(this.busyAction.length === 0 ? 1 : 0.5)
          .onClick(() => {
            this.openEdit(job);
          })
        Button('删除任务')
          .layoutWeight(1)
          .height(40)
          .fontSize(13)
          .fontColor(this.t().danger)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.control)
          .enabled(this.busyAction.length === 0)
          .opacity(this.busyAction.length === 0 ? 1 : 0.5)
          .onClick(() => {
            this.askDelete();
          })
      }
      .width('100%')

      if (this.confirmAction.length > 0) {
        Column({ space: SPACING.s2 }) {
          Text(cronActionConfirmText(this.confirmAction, job.name))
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

      if (this.confirmDelete) {
        Column({ space: SPACING.s2 }) {
          Text(cronDeleteConfirmText(job.name))
            .fontSize(13)
            .fontColor(this.t().ink)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button(this.busyAction.length > 0 ? '删除中…' : '确认删除')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().danger)
              .borderRadius(RADIUS.control)
              .enabled(this.busyAction.length === 0)
              .onClick(() => {
                this.runDelete();
              })
            Button('取消')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.confirmDelete = false;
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
      Text(this.formMode === CRON_MODE_EDIT ? '编辑定时任务' : '新建定时任务')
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

      if (cronScheduleDisplayNote(this.formValues())) {
        Text('这项是电脑给出的日程显示文本；只有改成 5 段或 6 段 cron 表达式并保存，才会修改日程。')
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      }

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
