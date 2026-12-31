import { HostEntry, formatSessionTime } from '../model/Models';
import { HubHttp, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import {
  PEER_KIND_OK,
  PEER_KIND_UNAUTHORIZED,
  PEER_NOTE_EMPTY_MESSAGES,
  PeerMessage,
  PeerMessagesResult,
  normalizePeerMessagesResponse,
  peerMessagesErrorText,
  peerMessagesNetworkError
} from '../state/M16Logic';
import {
  RADIUS,
  SIZES,
  SPACING,
  THEME_SECTION,
  ThemeTokens,
  tokensFor
} from '../theme/Tokens';

/**
 * 其他电脑会话正文页（M16，只读）：
 * - GET /hub/peers/sessions/{peerKey}/messages?sid=…（经 HubHttp.peerMessages）
 * - 纯文本展示消息（role 标签 + 时间 + 正文），无输入框、无发送/改动入口
 * - 加载 / 错误+重试 / 旧 Hub 不支持 / 登录过期（去登录）/ 空消息 各态
 */
@Component
export struct PeerMessagesView {
  @Prop hostId: string = '';
  @Prop peerKey: string = '';
  @Prop peerName: string = '';
  @Prop sessionId: string = '';
  @Prop initialTitle: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };

  @State loading: boolean = false;
  @State kind: string = '';
  @State errorText: string = '';
  @State expired: boolean = false;
  @State missingHost: boolean = false;
  @State title: string = '';
  @State fromLabel: string = '';
  @State metaText: string = '';
  @State messages: PeerMessage[] = [];

  private reqSeq: number = 0;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    this.title = this.initialTitle;
    this.fromLabel = this.peerName;
    this.load();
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

  private clearResult(): void {
    this.errorText = '';
    this.expired = false;
    this.kind = '';
    this.metaText = '';
    this.messages = [];
  }

  private applyResult(result: PeerMessagesResult): void {
    this.kind = result.kind;
    this.errorText = peerMessagesErrorText(result);
    if (result.kind !== PEER_KIND_OK) {
      this.messages = [];
      if (result.kind === PEER_KIND_UNAUTHORIZED) {
        this.expired = true;
      }
      return;
    }
    this.messages = result.messages;
    if (result.session.title.length > 0) {
      this.title = result.session.title;
    }
    if (result.sourceLabel.length > 0) {
      this.fromLabel = result.sourceLabel;
    }
    const count: number = result.session.messageCount > 0 ? result.session.messageCount :
      result.messages.length;
    const peerText: string = this.fromLabel.length > 0 ? '「' + this.fromLabel + '」' : '对端';
    this.metaText = '只读预览：不会发送消息、不会改动' + peerText + '。' +
      (count > 0 ? ' 共 ' + count.toString() + ' 条消息。' : '');
  }

  private async load(): Promise<void> {
    const seq: number = ++this.reqSeq;
    this.clearResult();
    this.missingHost = false;
    this.loading = true;

    if (this.hostId.length === 0) {
      this.loading = false;
      this.missingHost = true;
      return;
    }
    const host: HostEntry | undefined = await this.findHost();
    if (seq !== this.reqSeq) {
      return;
    }
    if (host === undefined) {
      this.loading = false;
      this.missingHost = true;
      return;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (seq !== this.reqSeq) {
      return;
    }
    if (cookie.length === 0) {
      this.loading = false;
      this.kind = PEER_KIND_UNAUTHORIZED;
      this.expired = true;
      this.errorText = '尚未登录当前电脑，请先登录';
      return;
    }
    const res: HubResponse = await HubHttp.peerMessages(host.url, host.profile, cookie,
      this.peerKey, this.sessionId);
    if (seq !== this.reqSeq) {
      return;
    }
    this.loading = false;
    if (!res.reached) {
      this.applyResult(peerMessagesNetworkError(describeNetworkError(res)));
      return;
    }
    let body: Object | null = null;
    try {
      body = JSON.parse(res.body) as Object;
    } catch (err) {
      body = null;
    }
    this.applyResult(normalizePeerMessagesResponse(res.status, body));
  }

  @Builder
  headerBar() {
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
        Text(this.title.length > 0 ? this.title : '其他电脑会话')
          .fontSize(18)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text((this.fromLabel.length > 0 ? this.fromLabel : '其他电脑') + ' · 只读')
          .fontSize(11)
          .fontColor(this.t().muted)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s4, bottom: SPACING.s3 })
  }

  @Builder
  errorCard(cardTitle: string, message: string) {
    Column({ space: SPACING.s3 }) {
      Text(cardTitle)
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().danger)
      Text(message)
        .fontSize(14)
        .fontColor(this.t().ink)
        .lineHeight(22)
        .textAlign(TextAlign.Center)
      Row({ space: SPACING.s2 }) {
        Button('重试')
          .layoutWeight(1)
          .height(42)
          .fontSize(14)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.load();
          })
        if (this.expired) {
          Button('重新登录')
            .layoutWeight(1)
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
    }
    .width('100%')
    .padding(SPACING.s5)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  messageCard(m: PeerMessage) {
    Column({ space: SPACING.s1 }) {
      Row({ space: SPACING.s2 }) {
        Text(m.roleLabel)
          .fontSize(11)
          .fontWeight(FontWeight.Bold)
          .fontColor(m.isUser ? this.t().signal : this.t().muted)
        if (m.time > 0) {
          Text(formatSessionTime(m.time))
            .fontSize(11)
            .fontColor(this.t().muted)
        }
        Blank()
        Text('只读')
          .fontSize(10)
          .fontColor(this.t().control)
      }
      .width('100%')

      Text(m.content.length > 0 ? m.content : '（空消息）')
        .fontSize(14)
        .fontColor(this.t().ink)
        .lineHeight(22)
        .width('100%')
        .copyOption(CopyOptions.LocalDevice)
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(m.isUser ? this.t().soft : this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().line })
    .alignItems(HorizontalAlign.Start)
  }

  build() {
    Column() {
      this.headerBar()
      if (this.missingHost) {
        Column({ space: SPACING.s3 }) {
          Text('电脑不存在')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
          Text('当前电脑已被移除或切换，请返回会话列表重新选择。')
            .fontSize(14)
            .fontColor(this.t().muted)
            .textAlign(TextAlign.Center)
          Button('返回')
            .height(42)
            .width('100%')
            .fontSize(14)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.onBack();
            })
        }
        .width('100%')
        .padding(SPACING.s5)
        .margin({ left: SPACING.s4, right: SPACING.s4 })
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })
      } else if (this.loading) {
        Column({ space: SPACING.s3 }) {
          LoadingProgress()
            .width(32)
            .height(32)
            .color(this.t().signal)
          Text('正在读取其他电脑正文…')
            .fontSize(14)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .margin({ top: SPACING.s8 })
      } else if (this.kind !== PEER_KIND_OK && this.errorText.length > 0) {
        Column() {
          this.errorCard(this.expired ? '登录已过期' : (this.kind === 'unsupported' ? '旧版 Hub' : '读取失败'),
            this.errorText)
        }
        .padding({ left: SPACING.s4, right: SPACING.s4 })
      } else if (this.kind === PEER_KIND_OK) {
        Column({ space: SPACING.s2 }) {
          Text(this.metaText)
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
            .padding({ left: SPACING.s4, right: SPACING.s4 })
          if (this.messages.length === 0) {
            Text(PEER_NOTE_EMPTY_MESSAGES)
              .fontSize(13)
              .fontColor(this.t().muted)
              .width('100%')
              .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s3 })
          } else {
            List({ space: SPACING.s2 }) {
              ForEach(this.messages, (m: PeerMessage) => {
                ListItem() {
                  this.messageCard(m)
                }
              }, (m: PeerMessage) => m.id + '|' + m.time.toString() + '|' + m.role)
            }
            .layoutWeight(1)
            .width('100%')
            .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
            .scrollBar(BarState.Off)
          }
        }
        .layoutWeight(1)
        .width('100%')
      } else {
        Column() {
          Text('没有可显示的内容')
            .fontSize(13)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .margin({ top: SPACING.s8 })
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
