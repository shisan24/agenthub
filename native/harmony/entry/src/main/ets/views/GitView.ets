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
 * Git 只读页（M6，替换占位）：
 * - 路径输入，默认取最近会话 cwd（GET /api/sessions 的 cwd）
 * - GET /api/git/review/list?path= → 未提交改动列表（状态/增删/staged）
 * - GET /api/git/review/diff?path=&file=&scope=uncommitted[&staged=1] → 等宽只读 diff
 * - 不实现 stage / unstage / commit / push（页面明确注明）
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
          Text(this.hostName + ' · ' + this.hostProfile + ' · 只读')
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
    .width('100%')
    .padding({ left: SPACING.s3, right: SPACING.s3, top: 10, bottom: 10 })
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
    .onClick(() => {
      this.openDiff(file);
    })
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
      Text('只读差异：M6 不提供暂存/取消暂存/提交/推送。')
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
        Text('只读核对：暂存（stage）/ 取消暂存 / 提交（commit）/ 推送（push）未在 M6 实现，请在电脑端操作。')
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

  build() {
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
  }
}
