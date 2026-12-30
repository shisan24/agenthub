import { SessionItem } from '../model/Models';
import { sessionDisplayTitle } from '../state/SessionList';
import { previewShareText } from '../state/ShareStore';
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
 * 分享目标面板（M4）：全屏遮罩 + 底部 Sheet。
 * - 预览区：前 800 字 + 字数（不自动发送）
 * - 新建会话（写入 __new__ 草稿）
 * - 当前电脑的会话列表（本地按标题/ID 过滤）
 * - 失败保留原文可复制、可重试；取消由父级 ACK 清 pending
 */
@Component
export struct SharePanel {
  @Prop shareId: string = '';
  @Prop shareText: string = '';
  @Prop hostName: string = '';
  @Prop hostProfile: string = 'default';
  @Prop sessions: SessionItem[] = [];
  @Prop loading: boolean = false;
  @Prop errorText: string = '';
  @Prop busy: boolean = false;
  @Prop panelError: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onChooseNew: () => void = () => {
  };
  onChooseSession: (sessionId: string, title: string) => void = (sessionId: string, title: string) => {
    sessionId.length;
    title.length;
  };
  onDismiss: () => void = () => {
  };
  onCopy: () => void = () => {
  };
  onRetry: () => void = () => {
  };

  @State query: string = '';

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  private filteredSessions(): SessionItem[] {
    const q: string = this.query.trim().toLowerCase();
    const result: SessionItem[] = [];
    for (let i = 0; i < this.sessions.length; i++) {
      const s: SessionItem = this.sessions[i];
      const title: string = sessionDisplayTitle(s).toLowerCase();
      if (q.length === 0 || title.indexOf(q) >= 0 || s.id.toLowerCase().indexOf(q) >= 0) {
        result.push(s);
      }
    }
    return result;
  }

  private sessionTitle(s: SessionItem): string {
    return sessionDisplayTitle(s);
  }

  private submitSession(s: SessionItem): void {
    if (this.busy) {
      return;
    }
    this.onChooseSession(s.id, sessionDisplayTitle(s));
  }

  build() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column()
        .width('100%')
        .height('100%')
        .backgroundColor(this.t().scrim)

      Column({ space: SPACING.s3 }) {
        Row({ space: SPACING.s2 }) {
          Text('分享到 AgentHub')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
            .layoutWeight(1)
          Button('取消')
            .height(34)
            .fontSize(13)
            .fontColor(this.t().muted)
            .backgroundColor(this.t().soft)
            .borderRadius(RADIUS.control)
            .enabled(!this.busy)
            .onClick(() => {
              this.onDismiss();
            })
        }
        .width('100%')

        Text('目标电脑：' + (this.hostName.length > 0 ? this.hostName : '未选择') +
          ' · Profile ' + (this.hostProfile.length > 0 ? this.hostProfile : 'default'))
          .fontSize(THEME_CAPTION.size)
          .fontColor(this.t().muted)
          .width('100%')

        // 原文预览（前 800 字；超出可滚动查看）
        Column({ space: SPACING.s1 }) {
          Scroll() {
            Text(previewShareText(this.shareText, 800))
              .fontSize(14)
              .fontColor(this.t().ink)
              .lineHeight(21)
              .width('100%')
          }
          .width('100%')
          .height(110)
          .scrollBar(BarState.Off)
          .align(Alignment.TopStart)
          Text('共 ' + this.shareText.length.toString() + ' 字 · 只写入草稿，不会自动发送')
            .fontSize(12)
            .fontColor(this.t().muted)
            .width('100%')
        }
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().soft)
        .borderRadius(RADIUS.xs)

        if (this.panelError.length > 0) {
          Column({ space: SPACING.s2 }) {
            Text(this.panelError)
              .fontSize(13)
              .fontColor(this.t().danger)
              .width('100%')
            Button('复制原文')
              .height(36)
              .fontSize(13)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.onCopy();
              })
          }
          .width('100%')
          .padding(SPACING.s3)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.xs)
        }

        // 新建会话
        Button(this.busy ? '处理中…' : '新建会话（创建并打开，不自动发送）')
          .width('100%')
          .height(44)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .enabled(!this.busy)
          .onClick(() => {
            this.onChooseNew();
          })

        Divider().color(this.t().line)

        Text('选择当前电脑的会话')
          .fontSize(THEME_CAPTION.size)
          .fontColor(this.t().muted)
          .width('100%')

        TextInput({ placeholder: '搜索会话标题或 ID', text: this.query })
          .height(40)
          .fontSize(14)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .placeholderColor(this.t().muted)
          .borderRadius(RADIUS.xs)
          .onChange((value: string) => {
            this.query = value;
          })

        if (this.loading) {
          Text('正在加载会话…')
            .fontSize(13)
            .fontColor(this.t().muted)
            .width('100%')
            .padding({ top: SPACING.s2, bottom: SPACING.s2 })
        } else if (this.errorText.length > 0) {
          Column({ space: SPACING.s2 }) {
            Text(this.errorText)
              .fontSize(13)
              .fontColor(this.t().warn)
              .width('100%')
            Button('重试加载')
              .height(34)
              .fontSize(13)
              .fontColor(this.t().signal)
              .backgroundColor(this.t().tint)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.onRetry();
              })
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        } else if (this.filteredSessions().length === 0) {
          Text(this.query.trim().length > 0 ? '没有匹配的会话' : '当前电脑还没有会话，可先写入新会话草稿')
            .fontSize(13)
            .fontColor(this.t().muted)
            .width('100%')
            .padding({ top: SPACING.s2, bottom: SPACING.s2 })
        } else {
          List({ space: 6 }) {
            ForEach(this.filteredSessions(), (s: SessionItem) => {
              ListItem() {
                Row({ space: SPACING.s2 }) {
                  Column({ space: 2 }) {
                    Text(this.sessionTitle(s))
                      .fontSize(15)
                      .fontColor(this.t().ink)
                      .maxLines(1)
                      .textOverflow({ overflow: TextOverflow.Ellipsis })
                      .width('100%')
                    Text(s.id)
                      .fontSize(11)
                      .fontColor(this.t().muted)
                      .maxLines(1)
                      .textOverflow({ overflow: TextOverflow.Ellipsis })
                      .width('100%')
                  }
                  .layoutWeight(1)
                  .alignItems(HorizontalAlign.Start)
                  Text('写入')
                    .fontSize(12)
                    .fontColor(this.t().signal)
                    .backgroundColor(this.t().tint)
                    .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                    .borderRadius(RADIUS.pill)
                }
                .width('100%')
                .padding(SPACING.s3)
                .backgroundColor(this.t().paper)
                .borderRadius(RADIUS.xs)
                .border({ width: SIZES.border, color: this.t().line })
                .onClick(() => {
                  this.submitSession(s);
                })
              }
            }, (s: SessionItem) => s.id)
          }
          .width('100%')
          .height(220)
          .scrollBar(BarState.Off)
        }
      }
      .width('100%')
      .constraintSize({ maxHeight: '86%' })
      .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s4, bottom: SPACING.s5 })
      .backgroundColor(this.t().paper)
      .borderRadius({ topLeft: RADIUS.sheet, topRight: RADIUS.sheet })
      .border({ width: SIZES.border, color: this.t().line })
    }
    .width('100%')
    .height('100%')
  }
}
