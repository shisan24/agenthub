import { http } from '@kit.NetworkKit';
import { HostEntry } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import { apiErrorDetail } from '../state/M5Logic';
import {
  DiffLimit,
  DiffStats,
  GitFile,
  GitListing,
  attachmentDisplayName,
  buildGitDiffPath,
  buildGitListPath,
  gitDiffStats,
  gitBodyError,
  gitStatusLabel,
  limitDiffLines,
  parseGitDiff,
  parseGitList,
  parseRecentCwds
} from '../state/M6Logic';
import {
  GIT_ACTION_COMMIT,
  GIT_ACTION_PUSH,
  GIT_ACTION_STAGE,
  GIT_ACTION_UNSTAGE,
  GitStageItem,
  GitWriteOutcome,
  applyStagedToggle,
  clipGitText,
  commitValidationError,
  gitStageSuccessText,
  gitWriteOutcome,
  gitWriteSuccessText,
  nextStageAction,
  stageVerb
} from '../state/M14Logic';
import { buildSessionsPath } from '../state/SessionList';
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

interface GitHostCtx {
  host: HostEntry;
  cookie: string;
}

/**
 * Git 改动页（M6 只读 → M14 写操作）：
 * - 路径输入，默认取最近会话 cwd（GET /api/sessions 的 cwd）
 * - GET /api/git/review/list?path= → 未提交改动列表（状态/增删/staged）
 * - GET /api/git/review/diff?path=&file=&scope=uncommitted[&staged=1] → 等宽只读 diff
 * - POST /api/git/review/{stage,unstage} {path,file}、commit {path,message,push}、push {path}
 * - 单文件暂存/取消暂存、顶部「提交」弹窗（多行说明 + 同时推送 + 二次确认）、推送当前分支；
 *   写操作统一 Busy 防重复，成功后刷新 list/diff；回退/PR/worktree 不开放
 */
@Component
export struct GitView {
  @Prop hostId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };

  @State loading: boolean = false;
  @State loaded: boolean = false;
  @State files: GitFile[] = [];
  @State base: string = '';
  @State errorText: string = '';
  @State expired: boolean = false;
  @State missingHost: boolean = false;
  @State missingCookie: boolean = false;
  @State hostName: string = '';
  @State hostProfile: string = 'default';
  @State pathInput: string = '';
  @State loadedPath: string = '';
  @State cwds: string[] = [];

  @State diffOpen: boolean = false;
  @State diffFile: string = '';
  @State diffStaged: boolean = false;
  @State diffLoading: boolean = false;
  @State diffError: string = '';
  @State diffLines: string[] = [];
  @State diffTruncated: boolean = false;
  @State diffTotal: number = 0;
  @State diffAdded: number = 0;
  @State diffRemoved: number = 0;

  // M14 写操作
  @State busy: boolean = false;
  @State noticeText: string = '';
  @State actionError: string = '';
  @State commitOpen: boolean = false;
  @State commitMsg: string = '';
  @State commitPush: boolean = false;
  @State commitConfirm: boolean = false;
  @State commitError: string = '';
  @State pushAsk: boolean = false;
  @State pushError: string = '';

  private initSeq: number = 0;
  private loadSeq: number = 0;
  private diffSeq: number = 0;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    this.initPage();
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

  private async hostCtx(): Promise<GitHostCtx | null> {
    const host: HostEntry | undefined = await this.findHost();
    if (host === undefined) {
      return null;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      return null;
    }
    const ctx: GitHostCtx = { host: host, cookie: cookie };
    return ctx;
  }

  private profileOf(host: HostEntry): string {
    return host.profile.length > 0 ? host.profile : 'default';
  }

  private async initPage(): Promise<void> {
    const seq: number = ++this.initSeq;
    this.missingHost = false;
    this.missingCookie = false;
    this.errorText = '';
    this.expired = false;
    if (this.hostId.length === 0) {
      this.missingHost = true;
      this.loaded = true;
      return;
    }
    const host: HostEntry | undefined = await this.findHost();
    if (seq !== this.initSeq) {
      return;
    }
    if (host === undefined) {
      this.missingHost = true;
      this.loaded = true;
      return;
    }
    this.hostName = host.name;
    this.hostProfile = this.profileOf(host);
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (seq !== this.initSeq) {
      return;
    }
    if (cookie.length === 0) {
      this.missingCookie = true;
      this.loaded = true;
      return;
    }
    // 默认取最近会话 cwd（失败不阻塞手输路径）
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
    if (seq !== this.initSeq) {
      return;
    }
    if (res.reached && res.status === 200) {
      this.cwds = parseRecentCwds(res.body);
    }
    if (this.cwds.length > 0) {
      this.pathInput = this.cwds[0];
      await this.load(this.cwds[0]);
    } else {
      this.loaded = true;
    }
  }

  private resetDiff(): void {
    this.diffSeq++;
    this.diffOpen = false;
    this.diffFile = '';
    this.diffStaged = false;
    this.diffLoading = false;
    this.diffError = '';
    this.diffLines = [];
    this.diffTruncated = false;
    this.diffTotal = 0;
    this.diffAdded = 0;
    this.diffRemoved = 0;
  }

  private closeDiff(): void {
    this.resetDiff();
  }

  private async load(targetRaw: string): Promise<void> {
    const target: string = targetRaw.trim();
    const seq: number = ++this.loadSeq;
    this.resetDiff();
    this.loaded = true;
    this.errorText = '';
    this.expired = false;
    if (target.length === 0) {
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      this.errorText = '请填写仓库路径（默认取最近会话的工作目录）';
      return;
    }
    this.loading = true;
    const ctx: GitHostCtx | null = await this.hostCtx();
    if (seq !== this.loadSeq) {
      return;
    }
    if (ctx === null) {
      this.loading = false;
      this.errorText = '当前电脑不存在或尚未登录';
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      return;
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.GET,
      path: buildGitListPath(target),
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      connectTimeoutMs: 8000,
      readTimeoutMs: 20000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    if (seq !== this.loadSeq) {
      return;
    }
    this.loading = false;
    if (!res.reached) {
      this.errorText = '读取失败：' + describeNetworkError(res);
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      return;
    }
    if (res.status === 403) {
      this.errorText = 'Hub 拒绝了访问（HTTP 403）';
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      return;
    }
    if (res.status === 502) {
      this.errorText = '电脑上的 Hermes 网关未运行（HTTP 502）';
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      return;
    }
    if (res.status !== 200) {
      const detail: string = apiErrorDetail(res.body);
      this.errorText = '读取失败（HTTP ' + res.status.toString() +
        (detail.length > 0 ? '：' + detail : '') + '）';
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      return;
    }
    const bodyErr: string = gitBodyError(res.body);
    if (bodyErr.length > 0) {
      this.errorText = '读取失败：' + bodyErr;
      this.files = [];
      this.base = '';
      this.loadedPath = '';
      return;
    }
    if (res.cookies.length > 0) {
      const merged: string = mergeCookieHeader(ctx.cookie, res.cookies);
      if (merged !== ctx.cookie) {
        try {
          await Prefs.setCookie(ctx.host.id, merged);
        } catch (err) {
          // 合并写回失败不影响本次列表
        }
      }
    }
    const listing: GitListing = parseGitList(res.body);
    this.files = listing.files;
    this.base = listing.base;
    this.loadedPath = target;
  }

  private async openDiff(file: GitFile): Promise<void> {
    const target: string = this.loadedPath.trim();
    if (target.length === 0) {
      return;
    }
    const seq: number = ++this.diffSeq;
    this.diffOpen = true;
    this.diffFile = file.path;
    this.diffStaged = file.staged;
    this.diffLoading = true;
    this.diffError = '';
    this.diffLines = [];
    this.diffTruncated = false;
    this.diffTotal = 0;
    this.diffAdded = 0;
    this.diffRemoved = 0;
    const ctx: GitHostCtx | null = await this.hostCtx();
    if (seq !== this.diffSeq || !this.diffOpen) {
      return;
    }
    if (ctx === null) {
      this.diffLoading = false;
      this.diffError = '当前电脑不存在或尚未登录';
      return;
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.GET,
      path: buildGitDiffPath(target, file.path, file.staged),
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      connectTimeoutMs: 8000,
      readTimeoutMs: 25000,
      includeProfile: true
    };
    let res: HubResponse = await HubHttp.send(req);
    if (seq !== this.diffSeq || !this.diffOpen) {
      return;
    }
    // 协议文档写 scope=unstaged，Web 实际用 scope=uncommitted；首个失败（含 200+ok:false）时用另一口径重试一次
    const firstBad: boolean = res.status !== 200 || gitBodyError(res.body).length > 0;
    if (res.reached && firstBad && res.status !== 401 && res.status !== 403) {
      const retryReq: HubRequest = {
        origin: ctx.host.url,
        method: http.RequestMethod.GET,
        path: buildGitDiffPath(target, file.path, file.staged, 'unstaged'),
        profile: ctx.host.profile,
        cookie: ctx.cookie,
        connectTimeoutMs: 8000,
        readTimeoutMs: 25000,
        includeProfile: true
      };
      const alt: HubResponse = await HubHttp.send(retryReq);
      if (seq !== this.diffSeq || !this.diffOpen) {
        return;
      }
      if (alt.reached && alt.status === 200 && gitBodyError(alt.body).length === 0) {
        res = alt;
      }
    }
    this.diffLoading = false;
    if (!res.reached) {
      this.diffError = '读取失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.diffError = '登录已过期，请重新登录';
      return;
    }
    if (res.status !== 200) {
      const detail: string = apiErrorDetail(res.body);
      this.diffError = '读取差异失败（HTTP ' + res.status.toString() +
        (detail.length > 0 ? '：' + detail : '') + '）';
      return;
    }
    const diffBodyErr: string = gitBodyError(res.body);
    if (diffBodyErr.length > 0) {
      this.diffError = '读取差异失败：' + diffBodyErr;
      return;
    }
    const diffText: string | null = parseGitDiff(res.body);
    if (diffText === null) {
      this.diffError = '差异内容解析失败';
      return;
    }
    const stats: DiffStats = gitDiffStats(diffText);
    this.diffAdded = stats.added;
    this.diffRemoved = stats.removed;
    const limited: DiffLimit = limitDiffLines(diffText);
    this.diffLines = limited.lines;
    this.diffTruncated = limited.truncated;
    this.diffTotal = limited.total;
  }

  private retryDiff(): void {
    const file: GitFile = {
      path: this.diffFile,
      status: 'M',
      staged: this.diffStaged,
      added: 0,
      removed: 0
    };
    this.openDiff(file);
  }

  // ---------- M14 写操作 ----------

  private async mergeCookies(ctx: GitHostCtx, res: HubResponse): Promise<void> {
    if (res.cookies.length === 0) {
      return;
    }
    const merged: string = mergeCookieHeader(ctx.cookie, res.cookies);
    if (merged !== ctx.cookie) {
      try {
        await Prefs.setCookie(ctx.host.id, merged);
      } catch (err) {
        // 合并写回失败不影响本次写操作结果
      }
    }
  }

  private writeWhy(res: HubResponse): string {
    if (!res.reached) {
      return describeNetworkError(res);
    }
    if (res.status === 401) {
      this.expired = true;
      return '登录已过期，请重新登录';
    }
    return gitWriteOutcome(res.reached, res.status, res.body).error;
  }

  private toGitFiles(items: GitStageItem[]): GitFile[] {
    const out: GitFile[] = [];
    for (let i = 0; i < items.length; i++) {
      const it: GitStageItem = items[i];
      const file: GitFile = {
        path: it.path,
        status: it.status,
        staged: it.staged,
        added: it.added,
        removed: it.removed
      };
      out.push(file);
    }
    return out;
  }

  private async toggleStage(file: GitFile): Promise<void> {
    if (this.busy || this.loading) {
      return;
    }
    const target: string = this.loadedPath.trim();
    if (target.length === 0) {
      return;
    }
    const action: string = nextStageAction(file.staged);
    const verb: string = stageVerb(action);
    this.busy = true;
    this.actionError = '';
    this.noticeText = '';
    const ctx: GitHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.busy = false;
      this.actionError = verb + '「' + file.path + '」失败：当前电脑不存在或尚未登录';
      return;
    }
    const res: HubResponse = action === GIT_ACTION_STAGE ?
      await HubHttp.gitStage(ctx.host.url, ctx.host.profile, ctx.cookie, target, file.path) :
      await HubHttp.gitUnstage(ctx.host.url, ctx.host.profile, ctx.cookie, target, file.path);
    this.busy = false;
    await this.mergeCookies(ctx, res);
    const outcome: GitWriteOutcome = gitWriteOutcome(res.reached, res.status, res.body);
    if (!outcome.ok) {
      this.actionError = clipGitText(verb + '「' + file.path + '」失败：' + this.writeWhy(res), 220);
      return;
    }
    const toggled: GitStageItem[] = applyStagedToggle(this.files, file.path,
      action === GIT_ACTION_STAGE);
    this.files = this.toGitFiles(toggled);
    this.noticeText = gitStageSuccessText(action, file.path);
    await this.load(target);
  }

  private openCommit(): void {
    if (this.busy || this.loading || this.loadedPath.trim().length === 0) {
      return;
    }
    this.actionError = '';
    this.noticeText = '';
    this.commitMsg = '';
    this.commitPush = false;
    this.commitConfirm = false;
    this.commitError = '';
    this.commitOpen = true;
  }

  private closeCommit(): void {
    if (this.busy) {
      return;
    }
    this.commitOpen = false;
    this.commitConfirm = false;
    this.commitError = '';
  }

  private askCommit(): void {
    if (this.busy) {
      return;
    }
    const err: string = commitValidationError(this.commitMsg, this.files.length);
    if (err.length > 0) {
      this.commitError = err;
      return;
    }
    this.commitError = '';
    this.commitConfirm = true;
  }

  private backToCommitEdit(): void {
    if (this.busy) {
      return;
    }
    this.commitError = '';
    this.commitConfirm = false;
  }

  private async doCommit(): Promise<void> {
    if (this.busy || !this.commitOpen || !this.commitConfirm) {
      return;
    }
    const target: string = this.loadedPath.trim();
    if (target.length === 0) {
      return;
    }
    const msg: string = this.commitMsg.trim();
    const err: string = commitValidationError(msg, this.files.length);
    if (err.length > 0) {
      this.commitError = err;
      this.commitConfirm = false;
      return;
    }
    const pushNow: boolean = this.commitPush === true;
    this.busy = true;
    this.commitError = '';
    this.actionError = '';
    this.noticeText = '';
    const ctx: GitHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.busy = false;
      this.commitError = '提交失败：当前电脑不存在或尚未登录';
      return;
    }
    const res: HubResponse = await HubHttp.gitCommit(ctx.host.url, ctx.host.profile, ctx.cookie,
      target, msg, pushNow);
    this.busy = false;
    await this.mergeCookies(ctx, res);
    const outcome: GitWriteOutcome = gitWriteOutcome(res.reached, res.status, res.body);
    if (!outcome.ok) {
      this.commitError = clipGitText('提交失败：' + this.writeWhy(res), 260);
      return;
    }
    this.commitOpen = false;
    this.commitConfirm = false;
    this.commitError = '';
    this.commitMsg = '';
    this.commitPush = false;
    this.noticeText = gitWriteSuccessText(GIT_ACTION_COMMIT, pushNow);
    await this.load(target);
  }

  private openPush(): void {
    if (this.busy || this.loading || this.loadedPath.trim().length === 0) {
      return;
    }
    this.actionError = '';
    this.noticeText = '';
    this.pushError = '';
    this.pushAsk = true;
  }

  private closePush(): void {
    if (this.busy) {
      return;
    }
    this.pushAsk = false;
    this.pushError = '';
  }

  private async doPush(): Promise<void> {
    if (this.busy || !this.pushAsk) {
      return;
    }
    const target: string = this.loadedPath.trim();
    if (target.length === 0) {
      return;
    }
    this.busy = true;
    this.pushError = '';
    this.actionError = '';
    this.noticeText = '';
    const ctx: GitHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.busy = false;
      this.pushError = '推送失败：当前电脑不存在或尚未登录';
      return;
    }
    const res: HubResponse = await HubHttp.gitPush(ctx.host.url, ctx.host.profile, ctx.cookie, target);
    this.busy = false;
    await this.mergeCookies(ctx, res);
    const outcome: GitWriteOutcome = gitWriteOutcome(res.reached, res.status, res.body);
    if (!outcome.ok) {
      this.pushError = clipGitText('推送失败：' + this.writeWhy(res), 260);
      return;
    }
    this.pushAsk = false;
    this.pushError = '';
    this.noticeText = gitWriteSuccessText(GIT_ACTION_PUSH, false);
    await this.load(target);
  }

  private totalAdded(): number {
    let n: number = 0;
    for (let i = 0; i < this.files.length; i++) {
      n += this.files[i].added;
    }
    return n;
  }

  private totalRemoved(): number {
    let n: number = 0;
    for (let i = 0; i < this.files.length; i++) {
      n += this.files[i].removed;
    }
    return n;
  }

  private stagedCount(): number {
    let n: number = 0;
    for (let i = 0; i < this.files.length; i++) {
      if (this.files[i].staged) {
        n++;
      }
    }
    return n;
  }

  private statusColor(status: string): string {
    if (status === 'D') {
      return this.t().danger;
    }
    if (status === 'A' || status === '?' || status === 'U') {
      return this.t().signal;
    }
    if (status === 'R') {
      return this.t().warn;
    }
    return this.t().ink;
  }

  private statusBg(status: string): string {
    if (status === 'D') {
      return this.t().cut;
    }
    if (status === 'A' || status === '?' || status === 'U') {
      return this.t().tint;
    }
    if (status === 'R') {
      return this.t().warm;
    }
    return this.t().soft;
  }

  private diffLineColor(line: string): string {
    if (line.startsWith('+++') || line.startsWith('---') || line.startsWith('diff ') ||
      line.startsWith('index ')) {
      return this.t().muted;
    }
    if (line.startsWith('@@')) {
      return this.t().warn;
    }
    if (line.startsWith('+')) {
      return this.t().signal;
    }
    if (line.startsWith('-')) {
      return this.t().danger;
    }
    return this.t().ink;
  }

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
          if (this.diffOpen) {
            this.closeDiff();
          } else {
            this.onBack();
          }
        })
      Column({ space: 2 }) {
        Text('Git 改动')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
        if (this.hostName.length > 0) {
          Text(this.hostName + ' · ' + this.hostProfile + ' · 暂存 / 提交 / 推送')
            .fontSize(11)
            .fontColor(this.t().muted)
        }
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)

      if (!this.diffOpen && this.loadedPath.length > 0) {
        Button('刷新')
          .height(34)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(!this.loading)
          .onClick(() => {
            this.load(this.loadedPath);
          })
      }
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s3, bottom: SPACING.s3 })
    .backgroundColor(this.t().bg)
  }

  @Builder
  missingCard(title: string, detail: string, showLogin: boolean) {
    Column({ space: SPACING.s3 }) {
      Text(title)
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
        .width('100%')
      Text(detail)
        .fontSize(THEME_BODY.size)
        .fontColor(this.t().muted)
        .lineHeight(THEME_BODY.lineHeight)
        .width('100%')
      if (showLogin) {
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
    .padding(SPACING.s5)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  pathForm() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        TextInput({ text: this.pathInput, placeholder: '仓库工作目录路径' })
          .layoutWeight(1)
          .height(42)
          .fontSize(13)
          .fontFamily('monospace')
          .fontColor(this.t().ink)
          .placeholderColor(this.t().control)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.control)
          .border({ width: 1, color: this.t().line })
          .onChange((value: string) => {
            this.pathInput = value;
          })
          .onSubmit((enterKey: EnterKeyType) => {
            this.load(this.pathInput);
          })
        Button('查看')
          .height(42)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .enabled(!this.loading && this.pathInput.trim().length > 0)
          .onClick(() => {
            this.load(this.pathInput);
          })
      }
      .width('100%')

      if (this.cwds.length > 0) {
        Scroll() {
          Row({ space: 6 }) {
            ForEach(this.cwds, (cwd: string) => {
              Text(attachmentDisplayName(cwd))
                .fontSize(12)
                .fontColor(cwd === this.loadedPath ? this.t().onPrimary : this.t().signal)
                .backgroundColor(cwd === this.loadedPath ? this.t().signal : this.t().tint)
                .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                .borderRadius(RADIUS.pill)
                .maxLines(1)
                .onClick(() => {
                  this.pathInput = cwd;
                  this.load(cwd);
                })
            }, (cwd: string) => cwd)
          }
        }
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .width('100%')
      }
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  fileRow(file: GitFile) {
    Row({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(gitStatusLabel(file.status))
          .fontSize(12)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.statusColor(file.status))
          .backgroundColor(this.statusBg(file.status))
          .width(30)
          .height(26)
          .textAlign(TextAlign.Center)
          .borderRadius(RADIUS.xs)
        Column({ space: 2 }) {
          Text(attachmentDisplayName(file.path))
            .fontSize(14)
            .fontColor(this.t().ink)
            .width('100%')
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text(file.path)
            .fontSize(10)
            .fontColor(this.t().muted)
            .width('100%')
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .layoutWeight(1)
        .alignItems(HorizontalAlign.Start)

        if (file.staged) {
          Text('已暂存')
            .fontSize(10)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .padding({ left: 6, right: 6, top: 2, bottom: 2 })
            .borderRadius(RADIUS.pill)
        }
        Text('+' + file.added.toString())
          .fontSize(11)
          .fontColor(this.t().signal)
        Text('-' + file.removed.toString())
          .fontSize(11)
          .fontColor(this.t().danger)
        Text('›')
          .fontSize(16)
          .fontColor(this.t().control)
      }
      .layoutWeight(1)
      .onClick(() => {
        this.openDiff(file);
      })
      Button(nextStageAction(file.staged) === GIT_ACTION_STAGE ? '暂存' : '取消暂存')
        .height(32)
        .fontSize(11)
        .fontWeight(FontWeight.Medium)
        .fontColor(file.staged ? this.t().ink : this.t().signal)
        .backgroundColor(file.staged ? this.t().soft : this.t().tint)
        .borderRadius(RADIUS.control)
        .padding({ left: 8, right: 8 })
        .enabled(!this.busy && !this.loading)
        .opacity(this.busy || this.loading ? 0.5 : 1)
        .onClick(() => {
          this.toggleStage(file);
        })
    }
    .width('100%')
    .padding({ left: SPACING.s3, right: SPACING.s3, top: 10, bottom: 10 })
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  diffPage() {
    Column({ space: SPACING.s3 }) {
      Column({ space: 2 }) {
        Text(this.diffFile)
          .fontSize(13)
          .fontFamily('monospace')
          .fontColor(this.t().ink)
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text('只读差异 · ' + (this.diffStaged ? 'scope=uncommitted&staged=1' : 'scope=uncommitted') +
          ' · +' + this.diffAdded.toString() + ' -' + this.diffRemoved.toString())
          .fontSize(11)
          .fontColor(this.t().muted)
          .width('100%')
      }
      .width('100%')

      if (this.diffLoading) {
        Column({ space: SPACING.s3 }) {
          LoadingProgress()
            .width(28)
            .height(28)
            .color(this.t().signal)
          Text('正在读取差异…')
            .fontSize(13)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .layoutWeight(1)
        .justifyContent(FlexAlign.Center)
      } else if (this.diffError.length > 0) {
        Column({ space: SPACING.s3 }) {
          Text(this.diffError)
            .fontSize(13)
            .fontColor(this.t().danger)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button('重试')
              .height(36)
              .fontSize(13)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.retryDiff();
              })
            if (this.expired) {
              Button('重新登录')
                .height(36)
                .fontSize(13)
                .fontColor(this.t().onPrimary)
                .backgroundColor(this.t().primary)
                .borderRadius(RADIUS.control)
                .onClick(() => {
                  this.onNeedLogin(this.hostId);
                })
            }
          }
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })
      } else {
        Scroll() {
          Scroll() {
            Column() {
              ForEach(this.diffLines, (line: string) => {
                Text(line.length > 0 ? line : ' ')
                  .fontSize(12)
                  .lineHeight(18)
                  .fontFamily('monospace')
                  .fontColor(this.diffLineColor(line))
                  .maxLines(1)
              }, (line: string, index: number) => index.toString() + '|' + line)
            }
            .alignItems(HorizontalAlign.Start)
          }
          .scrollable(ScrollDirection.Horizontal)
          .scrollBar(BarState.Auto)
          .width('100%')
          .height('100%')
          .align(Alignment.TopStart)
        }
        .layoutWeight(1)
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })
        .scrollable(ScrollDirection.Vertical)
        .scrollBar(BarState.Auto)
        .align(Alignment.TopStart)

        if (this.diffTruncated) {
          Text('差异较长，仅显示前 4000 行（共 ' + this.diffTotal.toString() + ' 行）；完整内容请在电脑上查看。')
            .fontSize(11)
            .fontColor(this.t().warn)
            .width('100%')
        }
        if (this.diffLines.length === 0) {
          Text('该文件没有可显示的差异内容。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .width('100%')
        }
      }
      Text('只读差异：差异页不提供写操作，请在改动列表「暂存 / 取消暂存」、提交或推送。')
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .width('100%')
    .layoutWeight(1)
    .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
  }

  @Builder
  browsePage() {
    Column({ space: SPACING.s3 }) {
      if (this.missingHost) {
        this.missingCard('未选择电脑', '请先在电脑列表中添加并登录一台电脑，再查看 Git 改动。', false)
      } else if (this.missingCookie) {
        this.missingCard('尚未登录', '当前电脑还没有登录凭据，请重新登录后再查看 Git 改动。', true)
      } else {
        this.pathForm()
        if (this.loadedPath.length > 0) {
          Row({ space: SPACING.s2 }) {
            Button('提交…')
              .height(36)
              .fontSize(12)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(!this.busy && !this.loading)
              .opacity(this.busy || this.loading ? 0.5 : 1)
              .onClick(() => {
                this.openCommit();
              })
            Button('推送当前分支')
              .height(36)
              .fontSize(12)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .borderRadius(RADIUS.control)
              .enabled(!this.busy && !this.loading)
              .opacity(this.busy || this.loading ? 0.5 : 1)
              .onClick(() => {
                this.openPush();
              })
            Text(this.stagedCount() > 0 ? '已暂存 ' + this.stagedCount().toString() + ' 个文件' : '还没有暂存文件')
              .fontSize(11)
              .fontColor(this.stagedCount() > 0 ? this.t().signal : this.t().muted)
              .layoutWeight(1)
              .textAlign(TextAlign.End)
              .maxLines(1)
          }
          .width('100%')
        }
        if (this.noticeText.length > 0) {
          Text(this.noticeText)
            .fontSize(12)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .padding({ left: 10, right: 10, top: 6, bottom: 6 })
            .borderRadius(RADIUS.control)
            .width('100%')
        }
        if (this.actionError.length > 0) {
          Text(this.actionError)
            .fontSize(12)
            .fontColor(this.t().danger)
            .backgroundColor(this.t().cut)
            .padding({ left: 10, right: 10, top: 6, bottom: 6 })
            .borderRadius(RADIUS.control)
            .width('100%')
        }
        if (this.loadedPath.length > 0 && this.pathInput.trim() !== this.loadedPath) {
          Text('正在显示「' + this.loadedPath + '」的改动；输入框里的路径点「查看」后才会生效。')
            .fontSize(11)
            .fontColor(this.t().muted)
            .width('100%')
        }
        if (this.loading) {
          Column({ space: SPACING.s3 }) {
            LoadingProgress()
              .width(28)
              .height(28)
              .color(this.t().signal)
            Text('正在读取改动…')
              .fontSize(13)
              .fontColor(this.t().muted)
          }
          .width('100%')
          .layoutWeight(1)
          .justifyContent(FlexAlign.Center)
        } else if (this.errorText.length > 0) {
          Column({ space: SPACING.s3 }) {
            Text(this.errorText)
              .fontSize(13)
              .fontColor(this.t().danger)
              .width('100%')
            Row({ space: SPACING.s2 }) {
              Button('重试')
                .height(36)
                .fontSize(13)
                .fontColor(this.t().signal)
                .backgroundColor(this.t().tint)
                .borderRadius(RADIUS.control)
                .onClick(() => {
                  this.load(this.pathInput);
                })
              if (this.expired) {
                Button('重新登录')
                  .height(36)
                  .fontSize(13)
                  .fontColor(this.t().onPrimary)
                  .backgroundColor(this.t().primary)
                  .borderRadius(RADIUS.control)
                  .onClick(() => {
                    this.onNeedLogin(this.hostId);
                  })
              }
            }
          }
          .width('100%')
          .padding(SPACING.s4)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.card)
          .border({ width: SIZES.border, color: this.t().line })
        } else if (this.loaded && this.files.length === 0) {
          Column({ space: SPACING.s2 }) {
            Text('没有未提交的改动')
              .fontSize(THEME_SECTION.size)
              .fontWeight(FontWeight.Bold)
              .fontColor(this.t().ink)
            Text('这个仓库里没有未提交的改动，或者该路径不是 Git 仓库。')
              .fontSize(THEME_CAPTION.size)
              .fontColor(this.t().muted)
              .textAlign(TextAlign.Center)
          }
          .width('100%')
          .layoutWeight(1)
          .justifyContent(FlexAlign.Center)
          .padding(SPACING.s5)
        } else if (this.files.length > 0) {
          Text(this.files.length.toString() + ' 个文件 · +' + this.totalAdded().toString() +
            ' -' + this.totalRemoved().toString() +
            (this.stagedCount() > 0 ? ' · 已暂存 ' + this.stagedCount().toString() : '') +
            (this.base.length > 0 ? ' · base ' + this.base : ''))
            .fontSize(12)
            .fontColor(this.t().muted)
            .width('100%')
          List({ space: SPACING.s2 }) {
            ForEach(this.files, (file: GitFile) => {
              ListItem() {
                this.fileRow(file)
              }
            }, (file: GitFile) => file.path + '|' + file.status + '|' + file.staged + '|' +
              file.added.toString() + '|' + file.removed.toString())
          }
          .layoutWeight(1)
          .width('100%')
          .scrollBar(BarState.Off)
        }
        Text('手机开放范围：单文件「暂存 / 取消暂存」、提交（可同时推送）与推送当前分支；回退、建 PR、worktree 等其它写入操作仍不在手机上开放。')
          .fontSize(11)
          .fontColor(this.t().muted)
          .lineHeight(16)
          .width('100%')
      }
    }
    .width('100%')
    .layoutWeight(1)
    .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
  }

  @Builder
  commitModal() {
    Column() {
      Column({ space: SPACING.s3 }) {
        Text(this.commitConfirm ? '确认提交？' : '提交当前改动')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .width('100%')
        if (!this.commitConfirm) {
          Text('提交说明（必填）')
            .fontSize(11)
            .fontColor(this.t().muted)
            .width('100%')
          TextArea({ text: this.commitMsg, placeholder: '说明这次改动做了什么' })
            .width('100%')
            .height(96)
            .fontSize(13)
            .fontColor(this.t().ink)
            .placeholderColor(this.t().control)
            .backgroundColor(this.t().bg)
            .borderRadius(RADIUS.control)
            .border({ width: 1, color: this.t().line })
            .onChange((value: string) => {
              this.commitMsg = value;
              if (this.commitError.length > 0) {
                this.commitError = '';
              }
            })
          Row({ space: SPACING.s2 }) {
            Toggle({ type: ToggleType.Checkbox, isOn: this.commitPush })
              .width(22)
              .height(22)
              .selectedColor(this.t().signal)
              .onChange((isOn: boolean) => {
                this.commitPush = isOn;
              })
            Text('提交后推送到远端')
              .fontSize(13)
              .fontColor(this.t().ink)
              .layoutWeight(1)
            Text(this.commitPush ? '已开启' : '未开启')
              .fontSize(11)
              .fontColor(this.commitPush ? this.t().signal : this.t().muted)
          }
          .width('100%')
          Text(this.files.length.toString() + ' 个文件 · 已暂存 ' + this.stagedCount().toString() +
            ' 个 · +' + this.totalAdded().toString() + ' -' + this.totalRemoved().toString())
            .fontSize(11)
            .fontColor(this.t().muted)
            .width('100%')
          if (this.stagedCount() === 0 && this.files.length > 0) {
            Text('当前没有已暂存文件；提交会自动把所有改动加入暂存区（git add -A）。')
              .fontSize(11)
              .fontColor(this.t().warn)
              .width('100%')
          }
          if (this.commitError.length > 0) {
            Text(this.commitError)
              .fontSize(12)
              .fontColor(this.t().danger)
              .width('100%')
          }
          Row({ space: SPACING.s2 }) {
            Button('取消')
              .layoutWeight(1)
              .height(40)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .enabled(!this.busy)
              .onClick(() => {
                this.closeCommit();
              })
            Button(this.commitPush ? '提交并推送…' : '提交…')
              .layoutWeight(1)
              .height(40)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(!this.busy)
              .onClick(() => {
                this.askCommit();
              })
          }
          .width('100%')
        } else {
          Text('提交说明：' + this.commitMsg.trim())
            .fontSize(13)
            .fontColor(this.t().ink)
            .width('100%')
          Text(this.commitPush ? '提交成功后立即推送到远端。' : '只提交到本地仓库，不推送。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .width('100%')
          if (this.stagedCount() === 0 && this.files.length > 0) {
            Text('当前没有已暂存文件，提交会先把全部改动加入暂存区（git add -A）。')
              .fontSize(11)
              .fontColor(this.t().warn)
              .width('100%')
          }
          Text(this.files.length.toString() + ' 个文件 · 已暂存 ' + this.stagedCount().toString() +
            ' 个 · +' + this.totalAdded().toString() + ' -' + this.totalRemoved().toString())
            .fontSize(11)
            .fontColor(this.t().muted)
            .width('100%')
          if (this.commitError.length > 0) {
            Text(this.commitError)
              .fontSize(12)
              .fontColor(this.t().danger)
              .width('100%')
          }
          Row({ space: SPACING.s2 }) {
            Button('返回修改')
              .layoutWeight(1)
              .height(40)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .enabled(!this.busy)
              .onClick(() => {
                this.backToCommitEdit();
              })
            Button(this.busy ? '提交中…' : (this.commitPush ? '确认提交并推送' : '确认提交'))
              .layoutWeight(1)
              .height(40)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(!this.busy)
              .opacity(this.busy ? 0.6 : 1)
              .onClick(() => {
                this.doCommit();
              })
          }
          .width('100%')
        }
      }
      .width('92%')
      .padding(SPACING.s4)
      .backgroundColor(this.t().paper)
      .borderRadius(RADIUS.card)
      .border({ width: SIZES.border, color: this.t().line })
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .backgroundColor('#99000000')
    .onClick(() => {
      // 点遮罩不关闭，避免误触丢失已填写的提交说明
    })
  }

  @Builder
  pushConfirm() {
    Column() {
      Column({ space: SPACING.s3 }) {
        Text('推送当前分支？')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .width('100%')
        Text('将在「' + this.loadedPath + '」执行 git push（没有上游分支时用 -u origin 当前分支）。网络或权限失败会直接报错。')
          .fontSize(12)
          .fontColor(this.t().muted)
          .lineHeight(18)
          .width('100%')
        if (this.pushError.length > 0) {
          Text(this.pushError)
            .fontSize(12)
            .fontColor(this.t().danger)
            .width('100%')
        }
        Row({ space: SPACING.s2 }) {
          Button('取消')
            .layoutWeight(1)
            .height(40)
            .fontSize(13)
            .fontColor(this.t().ink)
            .backgroundColor(this.t().soft)
            .borderRadius(RADIUS.control)
            .enabled(!this.busy)
            .onClick(() => {
              this.closePush();
            })
          Button(this.busy ? '推送中…' : '推送')
            .layoutWeight(1)
            .height(40)
            .fontSize(13)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .enabled(!this.busy)
            .opacity(this.busy ? 0.6 : 1)
            .onClick(() => {
              this.doPush();
            })
        }
        .width('100%')
      }
      .width('92%')
      .padding(SPACING.s4)
      .backgroundColor(this.t().paper)
      .borderRadius(RADIUS.card)
      .border({ width: SIZES.border, color: this.t().line })
    }
    .width('100%')
    .height('100%')
    .justifyContent(FlexAlign.Center)
    .backgroundColor('#99000000')
    .onClick(() => {
      // 点遮罩不关闭
    })
  }

  build() {
    Stack() {
      Column() {
        this.topBar()
        if (this.diffOpen) {
          this.diffPage()
        } else {
          this.browsePage()
        }
      }
      .width('100%')
      .height('100%')
      .backgroundColor(this.t().bg)

      if (this.commitOpen) {
        this.commitModal()
      }
      if (this.pushAsk) {
        this.pushConfirm()
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
