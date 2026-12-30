import { http } from '@kit.NetworkKit';
import { HostEntry } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import {
  SkillItem,
  apiErrorDetail,
  applySkillToggle,
  buildSkillToggleBody,
  buildSkillsContentPath,
  enabledSkillCount,
  filterSkills,
  parseSkills,
  sortSkills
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

interface SkillsHostCtx {
  host: HostEntry;
  cookie: string;
}

const CONTENT_PREVIEW_MAX = 20000;

/**
 * 技能库页（M5，替换占位）：
 * - GET /api/skills（profile，裸数组）列表 + 本地搜索（name/description/category）
 * - 排序：启用优先 → usage 降序 → 名称升序
 * - 详情：GET /api/skills/content?name=（只读，最多 2 万字并提示截断）
 * - 启停：PUT /api/skills/toggle {name, enabled}；乐观更新，失败回退并提示
 */
@Component
export struct SkillsView {
  @Prop hostId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };

  @State loading: boolean = false;
  @State skills: SkillItem[] = [];
  @State errorText: string = '';
  @State expired: boolean = false;
  @State missingHost: boolean = false;
  @State missingCookie: boolean = false;
  @State hostName: string = '';
  @State hostProfile: string = 'default';
  @State query: string = '';
  @State notice: string = '';
  @State openName: string = '';
  @State content: string = '';
  @State contentLoading: boolean = false;
  @State contentError: string = '';
  @State busyToggle: string = '';
  @State confirmToggleName: string = '';

  private loadSeq: number = 0;
  private contentSeq: number = 0;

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

  private async hostCtx(): Promise<SkillsHostCtx | null> {
    const host: HostEntry | undefined = await this.findHost();
    if (host === undefined) {
      return null;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      return null;
    }
    const ctx: SkillsHostCtx = { host: host, cookie: cookie };
    return ctx;
  }

  private profileOf(host: HostEntry): string {
    return host.profile.length > 0 ? host.profile : 'default';
  }

  private rows(): SkillItem[] {
    return sortSkills(filterSkills(this.skills, this.query));
  }

  private currentSkill(): SkillItem | undefined {
    for (let i = 0; i < this.skills.length; i++) {
      if (this.skills[i].name === this.openName) {
        return this.skills[i];
      }
    }
    return undefined;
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
        this.skills = [];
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
      this.skills = [];
      this.missingHost = true;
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
      this.skills = [];
      this.missingCookie = true;
      return;
    }
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: '/api/skills',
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
      this.errorText = '加载技能库失败（HTTP ' + res.status.toString() + '）';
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
    this.skills = parseSkills(res.body);
  }

  private openSkill(name: string): void {
    this.openName = name;
    this.content = '';
    this.contentError = '';
    this.contentLoading = true;
    this.confirmToggleName = '';
    this.notice = '';
    this.loadContent(name);
  }

  private closeSkill(): void {
    this.contentSeq++;
    this.openName = '';
    this.content = '';
    this.contentError = '';
    this.contentLoading = false;
    this.confirmToggleName = '';
  }

  private async loadContent(name: string): Promise<void> {
    const seq: number = ++this.contentSeq;
    this.contentLoading = true;
    this.contentError = '';
    const ctx: SkillsHostCtx | null = await this.hostCtx();
    if (seq !== this.contentSeq || this.openName !== name) {
      return;
    }
    if (ctx === null) {
      this.contentLoading = false;
      this.contentError = '当前电脑不存在或尚未登录';
      return;
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.GET,
      path: buildSkillsContentPath(name),
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    if (seq !== this.contentSeq || this.openName !== name) {
      return;
    }
    this.contentLoading = false;
    if (!res.reached) {
      this.contentError = '读取失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return;
    }
    if (res.status !== 200) {
      const detail: string = apiErrorDetail(res.body);
      this.contentError = '读取失败（HTTP ' + res.status.toString() + '）' +
        (detail.length > 0 ? '：' + detail : '');
      return;
    }
    try {
      const raw: Object = JSON.parse(res.body) as Object;
      if (raw === undefined || raw === null || Array.isArray(raw)) {
        this.content = '';
      } else {
        const rec: Record<string, Object> = raw as Record<string, Object>;
        const c: Object | undefined = rec['content'];
        this.content = typeof c === 'string' ? c : '';
      }
    } catch (err) {
      this.contentError = '技能正文解析失败';
    }
  }

  private askToggle(name: string, enabled: boolean): void {
    if (this.busyToggle.length > 0) {
      return;
    }
    if (!enabled) {
      // 停用需二次确认
      this.confirmToggleName = name;
      this.notice = '';
      return;
    }
    this.doToggle(name, true);
  }

  private async doToggle(name: string, enabled: boolean): Promise<void> {
    if (this.busyToggle.length > 0) {
      return;
    }
    this.confirmToggleName = '';
    this.notice = '';
    const previous: SkillItem[] = this.skills;
    this.skills = applySkillToggle(this.skills, name, enabled);
    this.busyToggle = name;
    const ctx: SkillsHostCtx | null = await this.hostCtx();
    if (ctx === null) {
      this.skills = previous;
      this.busyToggle = '';
      this.notice = '切换失败，已恢复：当前电脑不存在或尚未登录';
      return;
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.PUT,
      path: '/api/skills/toggle',
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      jsonBody: buildSkillToggleBody(name, enabled),
      connectTimeoutMs: 6000,
      readTimeoutMs: 15000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    this.busyToggle = '';
    if (!res.reached) {
      this.skills = previous;
      this.notice = '切换失败，已恢复：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.skills = previous;
      this.expired = true;
      this.errorText = '登录已过期，请重新登录';
      return;
    }
    if (res.status !== 200) {
      this.skills = previous;
      const detail: string = apiErrorDetail(res.body);
      this.notice = '切换失败，已恢复（HTTP ' + res.status.toString() + '）' +
        (detail.length > 0 ? '：' + detail : '');
      return;
    }
    this.notice = enabled ? '已启用技能' : '已停用技能';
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
        Text('技能库')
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
  confirmBanner() {
    Column({ space: SPACING.s2 }) {
      Text('确认停用技能「' + this.confirmToggleName + '」？停用后对话中不会自动使用该技能。')
        .fontSize(13)
        .fontColor(this.t().ink)
        .width('100%')
      Row({ space: SPACING.s2 }) {
        Button(this.busyToggle.length > 0 ? '处理中…' : '确认停用')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().danger)
          .borderRadius(RADIUS.control)
          .enabled(this.busyToggle.length === 0)
          .onClick(() => {
            const target: string = this.confirmToggleName;
            this.confirmToggleName = '';
            this.doToggle(target, false);
          })
        Button('取消')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.confirmToggleName = '';
          })
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().warm)
    .borderRadius(RADIUS.xs)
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
  skillRow(skill: SkillItem) {
    Row({ space: SPACING.s2 }) {
      Column({ space: 3 }) {
        Row({ space: SPACING.s2 }) {
          Text(skill.name)
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(skill.enabled ? this.t().ink : this.t().muted)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          if (!skill.enabled) {
            Text('已停用')
              .fontSize(10)
              .fontColor(this.t().muted)
              .backgroundColor(this.t().soft)
              .padding({ left: 6, right: 6, top: 2, bottom: 2 })
              .borderRadius(RADIUS.pill)
          }
        }
        .width('100%')
        if (skill.description.length > 0) {
          Text(skill.description)
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .width('100%')
        }
        Row({ space: SPACING.s2 }) {
          if (skill.category.length > 0) {
            Text(skill.category)
              .fontSize(10)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .padding({ left: 5, right: 5, top: 1, bottom: 1 })
              .borderRadius(5)
          }
          if (skill.usage > 0) {
            Text('用过 ' + skill.usage.toString() + ' 次')
              .fontSize(11)
              .fontColor(this.t().muted)
          }
        }
        .width('100%')
      }
      .layoutWeight(1)
      .alignItems(HorizontalAlign.Start)
      .onClick(() => {
        this.openSkill(skill.name);
      })

      Button(skill.enabled ? '已启用' : '已停用')
        .height(32)
        .fontSize(11)
        .fontColor(skill.enabled ? this.t().signal : this.t().muted)
        .backgroundColor(skill.enabled ? this.t().tint : this.t().soft)
        .borderRadius(RADIUS.pill)
        .enabled(this.busyToggle.length === 0)
        .opacity(this.busyToggle.length > 0 ? 0.5 : 1)
        .onClick(() => {
          this.askToggle(skill.name, !skill.enabled);
        })
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  detailPanel() {
    Column({ space: SPACING.s3 }) {
      Row({ space: SPACING.s2 }) {
        Button('‹ 技能列表')
          .height(32)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.closeSkill();
          })
        Text(this.openName)
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        if (this.currentSkill() !== undefined) {
          Button((this.currentSkill() as SkillItem).enabled ? '停用' : '启用')
            .height(32)
            .fontSize(12)
            .fontColor((this.currentSkill() as SkillItem).enabled ? this.t().danger :
              this.t().signal)
            .backgroundColor((this.currentSkill() as SkillItem).enabled ? this.t().cut :
              this.t().tint)
            .borderRadius(RADIUS.control)
            .enabled(this.busyToggle.length === 0)
            .onClick(() => {
              const cur: SkillItem | undefined = this.currentSkill();
              if (cur !== undefined) {
                this.askToggle(cur.name, !cur.enabled);
              }
            })
        }
      }
      .width('100%')

      if (this.currentSkill() !== undefined) {
        Text(((this.currentSkill() as SkillItem).enabled ? '已启用' : '已停用') +
          ((this.currentSkill() as SkillItem).category.length > 0 ?
            ' · ' + (this.currentSkill() as SkillItem).category : '') +
          ((this.currentSkill() as SkillItem).provenance.length > 0 ?
            ' · ' + (this.currentSkill() as SkillItem).provenance : ''))
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
      }

      if (this.confirmToggleName.length > 0) {
        this.confirmBanner()
      }

      Column({ space: SPACING.s2 }) {
        Row() {
          Text('只读预览')
            .fontSize(11)
            .fontColor(this.t().muted)
          Blank()
          Text(this.content.length > CONTENT_PREVIEW_MAX ?
            CONTENT_PREVIEW_MAX.toString() + ' 字（已截断，共 ' + this.content.length.toString() + ' 字）' :
            this.content.length.toString() + ' 字')
            .fontSize(11)
            .fontColor(this.t().muted)
        }
        .width('100%')

        if (this.contentLoading) {
          Row({ space: SPACING.s2 }) {
            LoadingProgress()
              .width(16)
              .height(16)
              .color(this.t().signal)
            Text('正在读取 SKILL.md…')
              .fontSize(12)
              .fontColor(this.t().muted)
          }
          .width('100%')
        } else if (this.contentError.length > 0) {
          Column({ space: SPACING.s2 }) {
            Text(this.contentError)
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
                this.loadContent(this.openName);
              })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        } else {
          Scroll() {
            Text(this.content.length > CONTENT_PREVIEW_MAX ?
              this.content.substring(0, CONTENT_PREVIEW_MAX) : this.content)
              .fontSize(12)
              .fontFamily('monospace')
              .lineHeight(19)
              .fontColor(this.t().ink)
              .width('100%')
          }
          .width('100%')
          .constraintSize({ maxHeight: 420 })
          .padding(SPACING.s3)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.xs)
          .scrollBar(BarState.Off)
          .align(Alignment.TopStart)
          if (this.content.length > CONTENT_PREVIEW_MAX) {
            Text('内容较长，只预览前 20000 字。')
              .fontSize(11)
              .fontColor(this.t().muted)
              .width('100%')
          }
        }
      }
      .width('100%')
      .padding(SPACING.s4)
      .backgroundColor(this.t().paper)
      .borderRadius(RADIUS.control)
      .border({ width: SIZES.border, color: this.t().line })
    }
    .width('100%')
  }

  build() {
    Column() {
      this.topBar()
      if (this.notice.length > 0) {
        this.noticeBanner()
      }

      if (this.missingHost) {
        Column() {
          this.noticeCard('还没有当前电脑', '先添加一台电脑并登录，才能查看技能库。', '返回', () => {
            this.onBack();
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.missingCookie) {
        Column() {
          this.noticeCard('尚未登录', '当前电脑还没有登录 Cookie。登录后才能查看技能库。', '去登录', () => {
            this.onNeedLogin(this.hostId);
          })
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.openName.length > 0) {
        Scroll() {
          Column({ space: SPACING.s3 }) {
            this.detailPanel()
          }
          .width('100%')
          .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Off)
        .align(Alignment.Top)
      } else if (this.loading && this.skills.length === 0) {
        Column({ space: SPACING.s3 }) {
          LoadingProgress()
            .width(32)
            .height(32)
            .color(this.t().signal)
          Text('正在读取技能库…')
            .fontSize(14)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .margin({ top: SPACING.s8 })
      } else if (this.errorText.length > 0 && this.skills.length === 0) {
        Column({ space: SPACING.s3 }) {
          this.noticeCard(this.expired ? '登录已过期' : '读取技能库失败', this.errorText,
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
      } else {
        Column({ space: SPACING.s2 }) {
          Row({ space: SPACING.s2 }) {
            Text('共 ' + this.skills.length.toString() + ' 个')
              .fontSize(12)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .padding({ left: 8, right: 8, top: 3, bottom: 3 })
              .borderRadius(RADIUS.pill)
            Text('启用 ' + enabledSkillCount(this.skills).toString() + ' 个')
              .fontSize(12)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .padding({ left: 8, right: 8, top: 3, bottom: 3 })
              .borderRadius(RADIUS.pill)
            Blank()
          }
          .width('100%')
          .padding({ left: SPACING.s4, right: SPACING.s4 })

          Row({ space: SPACING.s2 }) {
            TextInput({ text: this.query, placeholder: '搜索技能名、说明、分类' })
              .layoutWeight(1)
              .height(40)
              .fontSize(14)
              .fontColor(this.t().ink)
              .placeholderColor(this.t().control)
              .backgroundColor(this.t().paper)
              .borderRadius(RADIUS.control)
              .border({ width: SIZES.border, color: this.t().line })
              .onChange((value: string) => {
                this.query = value;
              })
            if (this.query.length > 0) {
              Button('清除')
                .height(40)
                .fontSize(13)
                .fontColor(this.t().signal)
                .backgroundColor(this.t().tint)
                .borderRadius(RADIUS.control)
                .onClick(() => {
                  this.query = '';
                })
            }
          }
          .width('100%')
          .padding({ left: SPACING.s4, right: SPACING.s4 })

          if (this.confirmToggleName.length > 0) {
            Column() {
              this.confirmBanner()
            }
            .width('100%')
            .padding({ left: SPACING.s4, right: SPACING.s4 })
          }

          if (this.errorText.length > 0) {
            Text('刷新失败：' + this.errorText)
              .fontSize(12)
              .fontColor(this.t().warn)
              .width('100%')
              .padding(SPACING.s2)
              .backgroundColor(this.t().warm)
              .borderRadius(RADIUS.xs)
              .margin({ left: SPACING.s4, right: SPACING.s4 })
          }

          if (this.loading && this.skills.length === 0) {
            Text('正在读取技能库…')
              .fontSize(13)
              .fontColor(this.t().muted)
              .padding(SPACING.s4)
          } else if (this.rows().length === 0) {
            Column() {
              this.noticeCard(this.query.trim().length > 0 ? '没有匹配的技能' : '还没有技能',
                this.query.trim().length > 0 ? '换个关键词试试，支持名称、说明和分类。' :
                  '在电脑上安装技能后会出现在这里。',
                this.query.trim().length > 0 ? '清除搜索' : '刷新', () => {
                  if (this.query.trim().length > 0) {
                    this.query = '';
                  } else {
                    this.load(true);
                  }
                })
            }
            .padding({ left: SPACING.s4, right: SPACING.s4 })
          } else {
            Scroll() {
              Column({ space: SPACING.s2 }) {
                ForEach(this.rows().slice(0, 120), (skill: SkillItem) => {
                  this.skillRow(skill)
                }, (skill: SkillItem) => skill.name + '|' + (skill.enabled ? '1' : '0') + '|' +
                  skill.description + '|' + skill.category + '|' + skill.usage.toString())
                if (this.rows().length > 120) {
                  Text('只显示前 120 个，输入关键词收窄范围。')
                    .fontSize(11)
                    .fontColor(this.t().muted)
                    .width('100%')
                }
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
        .layoutWeight(1)
        .width('100%')
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
