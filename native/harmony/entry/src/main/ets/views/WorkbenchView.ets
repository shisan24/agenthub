import { HostEntry } from '../model/Models';
import { Prefs } from '../storage/Prefs';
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
 * 工作台 Tab（M3）：
 * - 当前电脑身份卡（名称 / URL / Profile / 登录态）
 * - 4 入口：定时任务 / 文件 / Git 改动 / 技能库 → 占位二级页（可返回）
 * - 范围说明
 */
@Component
export struct WorkbenchView {
  @Prop hosts: HostEntry[] = [];
  @Prop currentId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onOpenSub: (kind: string, title: string) => void = (kind: string, title: string) => {
    kind.length;
    title.length;
  };
  onManageHosts: () => void = () => {
  };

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
    return cur !== undefined && Prefs.hasUpstreamCookiesFor(cur.id);
  }

  @Builder
  tile(kind: string, title: string, desc: string, mark: string) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(mark)
          .fontSize(18)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .width(36)
          .height(36)
          .textAlign(TextAlign.Center)
          .borderRadius(RADIUS.xs)
        Blank()
        Text('›')
          .fontSize(18)
          .fontColor(this.t().control)
      }
      .width('100%')
      Text(title)
        .fontSize(15)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
        .width('100%')
      Text(desc)
        .fontSize(THEME_CAPTION.size)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .layoutWeight(1)
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
    .onClick(() => {
      this.onOpenSub(kind, title);
    })
  }

  @Builder
  identityCard() {
    Column({ space: SPACING.s3 }) {
      Row({ space: SPACING.s2 }) {
        Text('当前电脑')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
        Text(this.hasCookie() ? '已连接' : '还没连接电脑')
          .fontSize(12)
          .fontColor(this.hasCookie() ? this.t().signal : this.t().warn)
          .backgroundColor(this.hasCookie() ? this.t().tint : this.t().warm)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .borderRadius(RADIUS.pill)
      }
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
          if ((this.currentHost() as HostEntry).username.length > 0) {
            Text('用户：' + (this.currentHost() as HostEntry).username)
              .fontSize(12)
              .fontColor(this.t().muted)
          }
        }
        .width('100%')
      } else {
        Text('尚未添加电脑。添加电脑并登录后才能使用工作台里的工具。')
          .fontSize(THEME_BODY.size)
          .fontColor(this.t().muted)
          .lineHeight(THEME_BODY.lineHeight)
          .width('100%')
        Button('管理电脑')
          .height(42)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onManageHosts();
          })
      }
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  build() {
    Scroll() {
      Column({ space: SPACING.s3 }) {
        Text('工作台')
          .fontSize(24)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .width('100%')

        this.identityCard()

        Row({ space: SPACING.s3 }) {
          this.tile('cron', '定时任务', '按电脑时区运行', '⏱')
          this.tile('files', '文件', '浏览与只读核对', '▤')
        }
        .width('100%')

        Row({ space: SPACING.s3 }) {
          this.tile('git', 'Git 改动', '只读核对工作区', '⑂')
          this.tile('skills', '技能库', '查看说明 / 启停', '✦')
        }
        .width('100%')

        Text('定时任务/技能库（M5）与文件/Git 只读页（M6）均已接入。文件只读浏览与预览；Git 只支持查看改动与 diff（不含暂存/提交/推送）。')
          .fontSize(THEME_CAPTION.size)
          .fontColor(this.t().muted)
          .lineHeight(THEME_CAPTION.lineHeight)
          .width('100%')
          .padding({ top: SPACING.s2 })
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
