import { HostEntry } from '../model/Models';
import { PAIRED_ONLY_LABEL } from '../state/M9Logic';
import { Prefs } from '../storage/Prefs';
import {
  RADIUS,
  SIZES,
  SPACING,
  THEME_BODY,
  THEME_CAPTION,
  THEME_PAGE,
  THEME_SECTION,
  ThemeTokens,
  tokensFor
} from '../theme/Tokens';

/**
 * 电脑列表页（M1）：
 * - 空态引导（还没有电脑 → 添加电脑）
 * - 当前电脑卡片（origin / Profile / 登录态 / 设为当前 / 编辑 / 删除 / 登录 / 打开会话）
 * - 其他电脑列表
 */
@Component
export struct HostsView {
  @Prop hosts: HostEntry[] = [];
  @Prop currentId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  @State pendingDeleteId: string = '';
  @State pendingDeleteName: string = '';

  onChanged: () => void = () => {
  };
  onAdd: () => void = () => {
  };
  onEdit: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  /** 选好电脑后直接用 6 位配对码连接（进入登录页并默认配对码模式）。 */
  onPairLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onOpenSessions: () => void = () => {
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

  private currentHosts(): HostEntry[] {
    const cur: HostEntry | undefined = this.currentHost();
    return cur !== undefined ? [cur] : [];
  }

  private otherHosts(): HostEntry[] {
    const cur: HostEntry | undefined = this.currentHost();
    const result: HostEntry[] = [];
    for (let i = 0; i < this.hosts.length; i++) {
      const h: HostEntry = this.hosts[i];
      if (cur === undefined || h.id !== cur.id) {
        result.push(h);
      }
    }
    return result;
  }

  private hasCookie(hostId: string): boolean {
    return Prefs.hasCookie(hostId);
  }

  /** 上游登录 Cookie 是否存在（除设备 Cookie 外）；仅配对未登录时为 false。 */
  private hasUpstream(hostId: string): boolean {
    return Prefs.hasUpstreamCookiesFor(hostId);
  }

  /** 只配对（有设备 Cookie）但未完成账号密码登录。 */
  private pairedOnly(hostId: string): boolean {
    return !this.hasUpstream(hostId) && this.hasCookie(hostId);
  }

  private statusLabel(hostId: string): string {
    if (this.hasUpstream(hostId)) {
      return '已登录';
    }
    return this.pairedOnly(hostId) ? PAIRED_ONLY_LABEL : '未登录';
  }

  private async setCurrent(host: HostEntry): Promise<void> {
    await Prefs.setCurrentId(host.id);
    this.onChanged();
  }

  private requestDelete(host: HostEntry): void {
    this.pendingDeleteId = host.id;
    this.pendingDeleteName = host.name;
  }

  private async confirmDelete(): Promise<void> {
    const id: string = this.pendingDeleteId;
    this.pendingDeleteId = '';
    this.pendingDeleteName = '';
    let host: HostEntry | undefined = undefined;
    for (let i = 0; i < this.hosts.length; i++) {
      if (this.hosts[i].id === id) {
        host = this.hosts[i];
        break;
      }
    }
    if (host !== undefined) {
      await this.doDelete(host);
    }
  }

  private async doDelete(host: HostEntry): Promise<void> {
    const next: HostEntry[] = [];
    for (let i = 0; i < this.hosts.length; i++) {
      if (this.hosts[i].id !== host.id) {
        next.push(this.hosts[i]);
      }
    }
    if (this.currentId === host.id) {
      const nextCurrent: string = next.length > 0 ? next[0].id : '';
      await Prefs.setCurrentId(nextCurrent);
    }
    await Prefs.saveHosts(next);
    await Prefs.removeHostData(host.id);
    this.onChanged();
  }

  @Builder
  statusPill(hostId: string) {
    Text(this.statusLabel(hostId))
      .fontSize(12)
      .fontWeight(FontWeight.Medium)
      .fontColor(this.hasUpstream(hostId) ? this.t().signal : this.t().warn)
      .backgroundColor(this.hasUpstream(hostId) ? this.t().tint : this.t().warm)
      .padding({ left: 8, right: 8, top: 3, bottom: 3 })
      .borderRadius(RADIUS.pill)
  }

  @Builder
  emptyView() {
    Column({ space: SPACING.s4 }) {
      Text('还没有添加电脑')
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
      Text('按下面的步骤把手机连接到电脑上的 AgentHub Hub：')
        .fontSize(THEME_BODY.size)
        .fontColor(this.t().muted)
        .lineHeight(THEME_BODY.lineHeight)
        .textAlign(TextAlign.Center)
      Column({ space: SPACING.s2 }) {
        Text('1. 手机与电脑连接同一个 Wi-Fi')
          .fontSize(14)
          .fontColor(this.t().ink)
          .width('100%')
        Text('2. 电脑运行 AgentHub Hub（默认端口 9119）')
          .fontSize(14)
          .fontColor(this.t().ink)
          .width('100%')
        Text('3. 添加电脑地址并登录（账号密码，或登录页切「用配对码连接」输入电脑上 python -m hermes_hub pair 的 6 位码）')
          .fontSize(14)
          .fontColor(this.t().ink)
          .width('100%')
      }
      .width('100%')
      .padding(SPACING.s4)
      .backgroundColor(this.t().soft)
      .borderRadius(RADIUS.control)

      Button('添加电脑')
        .width('100%')
        .height(48)
        .fontSize(16)
        .fontWeight(FontWeight.Medium)
        .fontColor(this.t().onPrimary)
        .backgroundColor(this.t().primary)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.onAdd();
        })
    }
    .width('100%')
    .padding(SPACING.s5)
    .margin({ top: SPACING.s8 })
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  currentCard(host: HostEntry) {
    Column({ space: SPACING.s3 }) {
      Row({ space: SPACING.s2 }) {
        Text('当前电脑')
          .fontSize(12)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .borderRadius(RADIUS.pill)
        Blank()
        this.statusPill(host.id)
      }
      .width('100%')

      Text(host.name)
        .fontSize(20)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
        .width('100%')
        .maxLines(2)
        .textOverflow({ overflow: TextOverflow.Ellipsis })

      Text(host.url)
        .fontSize(14)
        .fontColor(this.t().muted)
        .width('100%')
        .maxLines(2)

      Row({ space: SPACING.s3 }) {
        Text(`Profile: ${host.profile}`)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .padding({ left: 8, right: 8, top: 4, bottom: 4 })
          .borderRadius(RADIUS.xs)
        if (host.username.length > 0) {
          Text(`用户: ${host.username}`)
            .fontSize(13)
            .fontColor(this.t().muted)
        }
      }
      .width('100%')

      Row({ space: SPACING.s2 }) {
        Button('打开会话')
          .layoutWeight(1)
          .height(40)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            // 只有存在上游登录 Cookie 才直达会话；仅配对未登录 → 去登录页输入账号密码（无需重新配对）。
            if (this.hasUpstream(host.id)) {
              this.onOpenSessions();
            } else {
              this.onLogin(host.id);
            }
          })
        Button(this.hasUpstream(host.id) ? '重新登录' : '去登录')
          .layoutWeight(1)
          .height(40)
          .fontSize(14)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onLogin(host.id);
          })
      }
      .width('100%')

      Button('用配对码连接')
        .width('100%')
        .height(36)
        .fontSize(13)
        .fontColor(this.t().signal)
        .backgroundColor(this.t().tint)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.onPairLogin(host.id);
        })

      Row({ space: SPACING.s2 }) {
        Button('编辑')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onEdit(host.id);
          })
        Button('删除')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().danger)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.requestDelete(host);
          })
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  hostRow(host: HostEntry) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(host.name)
          .fontSize(16)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        this.statusPill(host.id)
      }
      .width('100%')

      Text(host.url)
        .fontSize(13)
        .fontColor(this.t().muted)
        .width('100%')
      Row({ space: SPACING.s3 }) {
        Text(`Profile: ${host.profile}`)
          .fontSize(12)
          .fontColor(this.t().muted)
        if (host.username.length > 0) {
          Text(`用户: ${host.username}`)
            .fontSize(12)
            .fontColor(this.t().muted)
        }
      }
      .width('100%')

      Row({ space: SPACING.s2 }) {
        Button('设为当前')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.setCurrent(host);
          })
        Button(this.hasUpstream(host.id) ? '登录' : '去登录')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onLogin(host.id);
          })
        Button('编辑')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onEdit(host.id);
          })
        Button('删除')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().danger)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.requestDelete(host);
          })
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  deleteOverlay() {
    Column() {
      Column({ space: SPACING.s3 }) {
        Text('删除电脑')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .width('100%')
        Text(`确定删除「${this.pendingDeleteName}」吗？该电脑在本机保存的登录 Cookie 也会一并清除。`)
          .fontSize(14)
          .fontColor(this.t().muted)
          .lineHeight(22)
          .width('100%')
        Row({ space: SPACING.s3 }) {
          Button('取消')
            .layoutWeight(1)
            .height(42)
            .fontSize(14)
            .fontColor(this.t().ink)
            .backgroundColor(this.t().soft)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.pendingDeleteId = '';
              this.pendingDeleteName = '';
            })
          Button('删除')
            .layoutWeight(1)
            .height(42)
            .fontSize(14)
            .fontColor(this.t().danger)
            .backgroundColor(this.t().cut)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.confirmDelete();
            })
        }
        .width('100%')
      }
      .width('100%')
      .padding(SPACING.s5)
      .backgroundColor(this.t().paper)
      .borderRadius(RADIUS.card)
      .border({ width: SIZES.border, color: this.t().line })
    }
    .width('100%')
    .height('100%')
    .padding(SPACING.s6)
    .justifyContent(FlexAlign.Center)
    .backgroundColor(this.t().scrim)
  }

  build() {
    Stack() {
      Column() {
        Row() {
        Column({ space: 2 }) {
          Text('电脑')
            .fontSize(THEME_PAGE.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
          Text('管理你的 AgentHub 电脑')
            .fontSize(THEME_CAPTION.size)
            .fontColor(this.t().muted)
        }
        .alignItems(HorizontalAlign.Start)

        Blank()

        Button('+ 添加')
          .height(38)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onAdd();
          })
      }
      .width('100%')
      .padding({ left: SPACING.s5, right: SPACING.s5, top: SPACING.s4, bottom: SPACING.s3 })

      if (this.hosts.length === 0) {
        Scroll() {
          this.emptyView()
        }
        .layoutWeight(1)
        .align(Alignment.Top)
        .width('100%')
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else {
        Scroll() {
          Column({ space: SPACING.s4 }) {
            ForEach(this.currentHosts(), (host: HostEntry) => {
              this.currentCard(host)
            }, (host: HostEntry) => 'cur_' + host.id)

            if (this.otherHosts().length > 0) {
              Text('其他电脑')
                .fontSize(THEME_SECTION.size)
                .fontWeight(FontWeight.Bold)
                .fontColor(this.t().ink)
                .width('100%')
                .margin({ top: SPACING.s2 })
              ForEach(this.otherHosts(), (host: HostEntry) => {
                this.hostRow(host)
              }, (host: HostEntry) => 'other_' + host.id)
            }
          }
          .width('100%')
          .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s8 })
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Off)
      }
      }
      .width('100%')
      .height('100%')
      .backgroundColor(this.t().bg)

      if (this.pendingDeleteId.length > 0) {
        this.deleteOverlay()
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
