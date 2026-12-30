import { pasteboard } from '@kit.BasicServicesKit';
import { ApprovalCard, ChatState } from '../model/ChatModels';
import { HostEntry, formatSessionTime } from '../model/Models';
import { chatStore, ChatStoreListener } from '../state/ChatStore';
import {
  classifySubmitFailure,
  OutboxItem,
  OUTBOX_FAILED,
  OUTBOX_SENDING,
  outboxStatusLabel
} from '../state/OutboxStore';
import { resendOutboxItem } from '../state/OutboxSender';
import { PendingNoticeItem, pendingKeyFor } from '../state/NotificationLogic';
import { PendingInboxItem } from '../state/M13Logic';
import { rpcErrorCodeOf } from '../net/GatewaySocket';
import { attachmentSummary } from '../state/M6Logic';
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
 * 待办 Tab（M3）：
 * - 等你处理：当前会话 ChatStore 中待处理的 approval / clarify 卡片摘要，点击回到所属会话
 * - 发件箱（不明/待发）：按 hostId+profile 作用域持久化的 OutboxItem 列表；
 *   重发（二次确认，沿用原 submission_id）/ 丢弃（仅本机，二次确认）/ 复制原文 / 点击进会话
 * - 空态
 */
@Component
export struct TodoView {
  @Prop @Watch('onHostChanged') hostId: string = '';
  @Prop @Watch('onRefreshKeyChanged') refreshKey: number = 0;
  @StorageProp('isDark') isDark: boolean = false;

  onOpenSession: (sessionId: string, title: string) => void = (sessionId: string, title: string) => {
    sessionId.length;
    title.length;
  };

  @State approvals: ApprovalCard[] = [];
  @State pendingItems: PendingNoticeItem[] = [];
  @State inboxItems: PendingInboxItem[] = [];
  @State inboxLoading: boolean = false;
  @State inboxError: string = '';
  @State inboxLastAt: number = 0;
  @State chatSessionId: string = '';
  @State chatTitle: string = '';
  @State hostName: string = '';
  @State profile: string = 'default';
  @State outbox: OutboxItem[] = [];
  @State notice: string = '';
  @State confirmResend: string = '';
  @State confirmDrop: string = '';
  @State busyId: string = '';

  private listener: ChatStoreListener | null = null;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    const listener: ChatStoreListener = {
      onState: (s: ChatState): void => {
        this.applyChatState(s);
      },
      onSessionsChanged: (): void => {
        // 待办页不依赖会话列表刷新
      },
      onPending: (): void => {
        this.refreshPending();
      },
      onInbox: (): void => {
        this.refreshInboxView();
      }
    };
    this.listener = listener;
    chatStore.addListener(listener);
    this.applyChatState(chatStore.state);
    this.refreshPending();
    this.refreshInboxView();
    this.loadScope();
  }

  aboutToDisappear(): void {
    if (this.listener !== null) {
      chatStore.removeListener(this.listener);
      this.listener = null;
    }
  }

  onHostChanged(): void {
    this.notice = '';
    this.confirmResend = '';
    this.confirmDrop = '';
    this.loadScope();
  }

  onRefreshKeyChanged(): void {
    // profile 切换后 refreshKey 变化：重新读取当前 host 的 profile + 发件箱作用域
    this.refreshInboxView();
    this.loadScope();
  }

  private applyChatState(s: ChatState): void {
    const cards: ApprovalCard[] = [];
    for (let i = 0; i < s.approvals.length; i++) {
      cards.push(s.approvals[i]);
    }
    this.approvals = cards;
    this.chatTitle = s.title;
    this.chatSessionId = s.sessionId.length > 0 ? s.sessionId : s.storedSessionId;
    this.refreshPending();
    this.refreshInboxView();
  }

  /** M13：跨会话待办（轮询结果 + 加载/错误态；与当前会话卡片去重）。 */
  private refreshInboxView(): void {
    this.inboxItems = chatStore.getCrossSessionInbox();
    this.inboxLoading = chatStore.isInboxLoading();
    this.inboxError = chatStore.getInboxError();
    this.inboxLastAt = chatStore.getInboxLastAt();
  }

  private refreshAll(): void {
    this.refreshOutbox();
    this.refreshInboxView();
    chatStore.refreshInbox(true).catch((): void => {
      // 错误已写入 ChatStore.inboxError
    });
  }

  /** 全局待办（P1-3）：非当前会话/离开对话页时的审批与澄清；与当前卡片按 key 去重。 */
  private refreshPending(): void {
    const keys: string[] = [];
    for (let i = 0; i < this.approvals.length; i++) {
      const card: ApprovalCard = this.approvals[i];
      const kind: string = card.kind === 'clarify' ? 'clarify' : 'approval';
      const sid: string = card.sessionId.length > 0 ? card.sessionId : this.chatSessionId;
      keys.push(pendingKeyFor(kind, sid, card.promptId, card.requestId));
    }
    const all: PendingNoticeItem[] = chatStore.getPending();
    const kept: PendingNoticeItem[] = [];
    for (let i = 0; i < all.length; i++) {
      let dup: boolean = false;
      for (let j = 0; j < keys.length; j++) {
        if (keys[j] === all[i].key) {
          dup = true;
          break;
        }
      }
      if (!dup) {
        kept.push(all[i]);
      }
    }
    this.pendingItems = kept;
  }

  private async loadScope(): Promise<void> {
    if (this.hostId.length === 0) {
      this.hostName = '';
      this.profile = 'default';
      this.outbox = [];
      return;
    }
    const hosts: HostEntry[] = await Prefs.loadHosts();
    let found: boolean = false;
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.hostId) {
        this.hostName = hosts[i].name;
        this.profile = hosts[i].profile.length > 0 ? hosts[i].profile : 'default';
        found = true;
        break;
      }
    }
    if (!found) {
      this.hostName = '';
      this.outbox = [];
      return;
    }
    this.refreshOutbox();
  }

  private refreshOutbox(): void {
    if (this.hostId.length === 0) {
      this.outbox = [];
      return;
    }
    this.outbox = Prefs.loadOutbox(this.hostId, this.profile);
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

  private statusLabel(status: string): string {
    return outboxStatusLabel(status);
  }

  private statusColor(status: string): string {
    if (status === 'unknown' || status === 'failed') {
      return this.t().warn;
    }
    if (status === OUTBOX_SENDING) {
      return this.t().signal;
    }
    return this.t().muted;
  }

  private statusBg(status: string): string {
    if (status === 'unknown' || status === 'failed') {
      return this.t().warm;
    }
    if (status === OUTBOX_SENDING) {
      return this.t().tint;
    }
    return this.t().soft;
  }

  private approvalKindLabel(card: ApprovalCard): string {
    return card.kind === 'clarify' ? '澄清' : '审批';
  }

  private inboxKindLabel(method: string): string {
    if (method === 'clarify') {
      return '澄清';
    }
    if (method === 'approval') {
      return '审批';
    }
    return '请求';
  }

  private inboxKindColor(method: string): string {
    if (method === 'clarify') {
      return this.t().signal;
    }
    if (method === 'approval') {
      return this.t().warn;
    }
    return this.t().muted;
  }

  private inboxKindBg(method: string): string {
    if (method === 'clarify') {
      return this.t().tint;
    }
    if (method === 'approval') {
      return this.t().warm;
    }
    return this.t().soft;
  }

  private openInboxItem(item: PendingInboxItem): void {
    if (item.sessionId.length === 0) {
      this.notice = '找不到该待办所属的会话';
      return;
    }
    const title: string = item.sessionTitle.length > 0 ? item.sessionTitle : ('会话 ' + item.sessionId);
    this.onOpenSession(item.sessionId, title);
  }

  private approvalDetail(card: ApprovalCard): string {
    if (card.kind === 'clarify') {
      if (card.questions.length > 0 && card.questions[0].question.length > 0) {
        return card.questions[0].question;
      }
      if (card.question.length > 0) {
        return card.question;
      }
      return '需要补充信息';
    }
    if (card.command.length > 0) {
      return card.command;
    }
    if (card.description.length > 0) {
      return card.description;
    }
    if (card.toolName.length > 0) {
      return card.toolName;
    }
    return '等待审批';
  }

  private openCard(card: ApprovalCard): void {
    const sid: string = card.sessionId.length > 0 ? card.sessionId : this.chatSessionId;
    if (sid.length === 0) {
      this.notice = '找不到该待办所属的会话';
      return;
    }
    const title: string = this.chatTitle.length > 0 ? this.chatTitle : '会话';
    this.onOpenSession(sid, title);
  }

  private openOutboxItem(item: OutboxItem): void {
    if (item.sessionId.length === 0) {
      this.notice = '该消息没有关联会话';
      return;
    }
    const title: string = item.text.trim().length > 0 ? item.text.trim() : '会话';
    this.onOpenSession(item.sessionId, title.length > 12 ? title.substring(0, 12) + '…' : title);
  }

  private async doResend(item: OutboxItem): Promise<void> {
    if (this.busyId.length > 0) {
      return;
    }
    this.busyId = item.submission_id;
    this.confirmResend = '';
    this.notice = '';
    const host: HostEntry | undefined = await this.findHost();
    if (host === undefined) {
      this.busyId = '';
      this.notice = '当前电脑不存在，无法重发';
      return;
    }
    await Prefs.updateOutboxStatus(this.hostId, this.profile, item.submission_id, OUTBOX_SENDING);
    this.refreshOutbox();
    resendOutboxItem(host, item).then((): void => {
      Prefs.removeOutbox(item.hostId, item.profile, item.submission_id).then((list: OutboxItem[]): void => {
        this.outbox = list;
        this.busyId = '';
        this.notice = '已重发并收到回执';
      }).catch((err: Error): void => {
        this.busyId = '';
        this.notice = '回执已收到，但清理本地发件箱失败：' + err.message;
        this.refreshOutbox();
      });
    }).catch((err: Error): void => {
      // P1-2：服务端明确拒绝（RpcError.code != 0）→ failed；传输/超时 → unknown
      const code: number = rpcErrorCodeOf(err);
      const status: string = classifySubmitFailure(code, err.message);
      const failed: boolean = status === OUTBOX_FAILED;
      const notice: string = failed ?
        ('重发被服务器拒绝（可修改后重试）：' + err.message) :
        ('重发失败（仍为回执不明，不自动重试）：' + err.message);
      Prefs.updateOutboxStatus(item.hostId, item.profile, item.submission_id, status, err.message)
        .then((list: OutboxItem[]): void => {
          this.outbox = list;
          this.busyId = '';
          this.notice = notice;
        }).catch((): void => {
          this.busyId = '';
          this.refreshOutbox();
          this.notice = notice;
        });
    });
  }

  private async doDiscard(item: OutboxItem): Promise<void> {
    if (this.busyId.length > 0) {
      return;
    }
    this.confirmDrop = '';
    try {
      const list: OutboxItem[] = await Prefs.removeOutbox(item.hostId, item.profile, item.submission_id);
      this.outbox = list;
      this.notice = '已从本机发件箱丢弃（不可撤回，服务端记录不受影响）';
    } catch (err) {
      this.notice = '丢弃失败：本地存储写入失败';
      this.refreshOutbox();
    }
  }

  private copyText(item: OutboxItem): void {
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, item.text);
      pasteboard.getSystemPasteboard().setData(data).then((): void => {
        this.notice = '已复制原文';
      }).catch((): void => {
        this.notice = '复制失败，请长按文本手动复制';
      });
    } catch (err) {
      this.notice = '复制失败，请长按文本手动复制';
    }
  }

  @Builder
  sectionTitle(title: string, count: number) {
    Row({ space: SPACING.s2 }) {
      Text(title)
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
      Text(count.toString())
        .fontSize(12)
        .fontColor(count > 0 ? this.t().signal : this.t().muted)
        .backgroundColor(count > 0 ? this.t().tint : this.t().soft)
        .padding({ left: 8, right: 8, top: 2, bottom: 2 })
        .borderRadius(RADIUS.pill)
      Blank()
    }
    .width('100%')
    .padding({ top: SPACING.s3, bottom: SPACING.s1 })
  }

  @Builder
  approvalRow(card: ApprovalCard) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(this.approvalKindLabel(card))
          .fontSize(11)
          .fontColor(this.t().warn)
          .backgroundColor(this.t().warm)
          .padding({ left: 6, right: 6, top: 2, bottom: 2 })
          .borderRadius(RADIUS.pill)
        Text(this.chatTitle.length > 0 ? this.chatTitle : '当前会话')
          .fontSize(13)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text('›')
          .fontSize(18)
          .fontColor(this.t().control)
      }
      .width('100%')

      Text(this.approvalDetail(card))
        .fontSize(14)
        .fontColor(this.t().ink)
        .width('100%')
        .maxLines(2)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
      Text('点击进入会话处理')
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().warn })
    .onClick(() => {
      this.openCard(card);
    })
  }

  @Builder
  pendingRow(item: PendingNoticeItem) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(item.kind === 'clarify' ? '澄清' : '审批')
          .fontSize(11)
          .fontColor(this.t().warn)
          .backgroundColor(this.t().warm)
          .padding({ left: 6, right: 6, top: 2, bottom: 2 })
          .borderRadius(RADIUS.pill)
        Text(item.sessionTitle.length > 0 ? item.sessionTitle : ('会话 ' + item.sessionId))
          .fontSize(13)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text('›')
          .fontSize(18)
          .fontColor(this.t().control)
      }
      .width('100%')
      if (item.detail.length > 0) {
        Text(item.detail)
          .fontSize(14)
          .fontColor(this.t().ink)
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      if (item.toolName.length > 0) {
        Text('工具：' + item.toolName)
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      Text('其他会话 · 点击进入会话处理')
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().warn })
    .onClick(() => {
      const title: string = item.sessionTitle.length > 0 ? item.sessionTitle : ('会话 ' + item.sessionId);
      this.onOpenSession(item.sessionId, title);
    })
  }

  @Builder
  inboxRow(item: PendingInboxItem) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(this.inboxKindLabel(item.method))
          .fontSize(11)
          .fontColor(this.inboxKindColor(item.method))
          .backgroundColor(this.inboxKindBg(item.method))
          .padding({ left: 6, right: 6, top: 2, bottom: 2 })
          .borderRadius(RADIUS.pill)
        Text(item.sessionTitle.length > 0 ? item.sessionTitle : ('会话 ' + item.sessionId))
          .fontSize(13)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text('›')
          .fontSize(18)
          .fontColor(this.t().control)
      }
      .width('100%')

      if (item.summary.length > 0) {
        Text(item.summary)
          .fontSize(14)
          .fontColor(this.t().ink)
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      Row({ space: SPACING.s2 }) {
        if (item.createdAt > 0) {
          Text(formatSessionTime(item.createdAt))
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        Blank()
        Text('点击进入会话处理')
          .fontSize(12)
          .fontColor(this.t().muted)
      }
      .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().warn })
    .onClick(() => {
      this.openInboxItem(item);
    })
  }

  @Builder
  outboxRow(item: OutboxItem) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(this.statusLabel(item.status))
          .fontSize(11)
          .fontColor(this.statusColor(item.status))
          .backgroundColor(this.statusBg(item.status))
          .padding({ left: 6, right: 6, top: 2, bottom: 2 })
          .borderRadius(RADIUS.pill)
        Text(formatSessionTime(item.createdAt))
          .fontSize(12)
          .fontColor(this.t().muted)
        Blank()
        Text('会话 ' + item.sessionId)
          .fontSize(11)
          .fontColor(this.t().control)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .constraintSize({ maxWidth: 140 })
      }
      .width('100%')

      Text(item.text)
        .fontSize(14)
        .fontColor(this.t().ink)
        .lineHeight(THEME_BODY.lineHeight)
        .width('100%')
        .maxLines(4)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
        .onClick(() => {
          this.openOutboxItem(item);
        })

      if (item.attachments !== undefined && item.attachments.length > 0) {
        Text('附件：' + attachmentSummary(item.attachments))
          .fontSize(12)
          .fontColor(this.t().signal)
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }

      if (item.errorText !== undefined && item.errorText.length > 0) {
        Text('原因：' + item.errorText)
          .fontSize(12)
          .fontColor(this.t().muted)
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }

      Row({ space: SPACING.s2 }) {
        Button(this.busyId === item.submission_id ? '重发中…' : '重发')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(this.busyId.length === 0)
          .onClick(() => {
            this.confirmResend = item.submission_id;
            this.confirmDrop = '';
          })
        Button('丢弃')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().danger)
          .backgroundColor(this.t().cut)
          .borderRadius(RADIUS.control)
          .enabled(this.busyId.length === 0)
          .onClick(() => {
            this.confirmDrop = item.submission_id;
            this.confirmResend = '';
          })
        Button('复制')
          .layoutWeight(1)
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.copyText(item);
          })
      }
      .width('100%')

      if (this.confirmResend === item.submission_id) {
        Column({ space: SPACING.s2 }) {
          Text('确认重发？将沿用原 submission_id 与会话，服务端按此去重；若仍无回执会继续留在「回执不明」。')
            .fontSize(12)
            .fontColor(this.t().ink)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button('确认重发')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().signal)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.doResend(item);
              })
            Button('取消')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.confirmResend = '';
              })
          }
          .width('100%')
        }
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().bg)
        .borderRadius(RADIUS.control)
      }

      if (this.confirmDrop === item.submission_id) {
        Column({ space: SPACING.s2 }) {
          Text('确认丢弃？只删除本机这条记录，不可撤回；不会通知服务端，也不会影响已发送的内容。')
            .fontSize(12)
            .fontColor(this.t().ink)
            .width('100%')
          Row({ space: SPACING.s2 }) {
            Button('确认丢弃')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().danger)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.doDiscard(item);
              })
            Button('取消')
              .layoutWeight(1)
              .height(36)
              .fontSize(13)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.confirmDrop = '';
              })
          }
          .width('100%')
        }
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().cut)
        .borderRadius(RADIUS.control)
      }
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.control)
    .border({ width: SIZES.border, color: this.t().line })
  }

  private outboxKey(item: OutboxItem): string {
    const attCount: number = item.attachments !== undefined ? item.attachments.length : 0;
    return item.submission_id + '|' + item.status + '|' + (item.errorText !== undefined ? item.errorText : '') +
      '|' + attCount.toString() + '|' + this.confirmResend + '|' + this.confirmDrop + '|' + this.busyId;
  }

  build() {
    Column() {
      Row({ space: SPACING.s2 }) {
        Column({ space: 2 }) {
          Text('待办')
            .fontSize(24)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
          if (this.hostName.length > 0) {
            Text(this.hostName + ' · ' + this.profile)
              .fontSize(THEME_CAPTION.size)
              .fontColor(this.t().muted)
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        Button(this.inboxLoading ? '刷新中…' : '刷新')
          .height(36)
          .fontSize(13)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(!this.inboxLoading)
          .onClick(() => {
            this.refreshAll();
          })
      }
      .width('100%')
      .padding({ left: SPACING.s5, right: SPACING.s5, top: SPACING.s4, bottom: SPACING.s2 })

      if (this.notice.length > 0) {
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
        .margin({ left: SPACING.s4, right: SPACING.s4 })
        .padding(SPACING.s3)
        .backgroundColor(this.t().warm)
        .borderRadius(RADIUS.xs)
      }

      Scroll() {
        Column({ space: SPACING.s3 }) {
          if (this.approvals.length === 0 && this.pendingItems.length === 0 && this.inboxItems.length === 0 &&
            !this.inboxLoading && this.inboxError.length === 0 && this.outbox.length === 0) {
            Column({ space: SPACING.s2 }) {
              Text('没有待处理事项')
                .fontSize(THEME_SECTION.size)
                .fontWeight(FontWeight.Bold)
                .fontColor(this.t().ink)
              Text('当前/其他会话的审批与澄清，以及发件箱里回执不明或待发送的消息会显示在这里。')
                .fontSize(THEME_BODY.size)
                .fontColor(this.t().muted)
                .lineHeight(THEME_BODY.lineHeight)
                .textAlign(TextAlign.Center)
            }
            .width('100%')
            .padding(SPACING.s5)
            .backgroundColor(this.t().paper)
            .borderRadius(RADIUS.card)
            .border({ width: SIZES.border, color: this.t().line })
          } else {
            this.sectionTitle('等你处理', this.approvals.length + this.pendingItems.length)
            if (this.approvals.length === 0 && this.pendingItems.length === 0) {
              Text('当前没有待处理的审批或澄清。')
                .fontSize(13)
                .fontColor(this.t().muted)
                .width('100%')
                .padding(SPACING.s3)
                .backgroundColor(this.t().paper)
                .borderRadius(RADIUS.control)
                .border({ width: SIZES.border, color: this.t().line })
            } else {
              ForEach(this.approvals, (card: ApprovalCard) => {
                this.approvalRow(card)
              }, (card: ApprovalCard) => card.key + '|' + this.chatSessionId)
              ForEach(this.pendingItems, (item: PendingNoticeItem) => {
                this.pendingRow(item)
              }, (item: PendingNoticeItem) => item.key + '|' + item.sessionTitle + '|' + item.detail)
            }

            this.sectionTitle('跨会话待办', this.inboxItems.length)
            if (this.inboxError.length > 0) {
              Text(this.inboxError + '；当前会话的请求仍会显示在上面。')
                .fontSize(12)
                .fontColor(this.t().ink)
                .width('100%')
                .padding(SPACING.s3)
                .backgroundColor(this.t().warm)
                .borderRadius(RADIUS.xs)
            }
            if (this.inboxLoading && this.inboxItems.length === 0) {
              Text('正在汇总其他会话的待办…')
                .fontSize(13)
                .fontColor(this.t().muted)
                .width('100%')
                .padding(SPACING.s3)
                .backgroundColor(this.t().paper)
                .borderRadius(RADIUS.control)
                .border({ width: SIZES.border, color: this.t().line })
            } else if (this.inboxItems.length === 0) {
              Text('其他会话暂无待处理事项。')
                .fontSize(13)
                .fontColor(this.t().muted)
                .width('100%')
                .padding(SPACING.s3)
                .backgroundColor(this.t().paper)
                .borderRadius(RADIUS.control)
                .border({ width: SIZES.border, color: this.t().line })
            } else {
              ForEach(this.inboxItems, (item: PendingInboxItem) => {
                this.inboxRow(item)
              }, (item: PendingInboxItem) =>
                item.sessionId + '|' + item.id + '|' + item.summary + '|' + item.sessionTitle)
            }
            if (this.inboxLastAt > 0) {
              Text('上次刷新：' + formatSessionTime(this.inboxLastAt))
                .fontSize(12)
                .fontColor(this.t().muted)
                .width('100%')
            }

            this.sectionTitle('发件箱（不明/待发）', this.outbox.length)
            if (this.outbox.length === 0) {
              Text('发件箱是空的。')
                .fontSize(13)
                .fontColor(this.t().muted)
                .width('100%')
                .padding(SPACING.s3)
                .backgroundColor(this.t().paper)
                .borderRadius(RADIUS.control)
                .border({ width: SIZES.border, color: this.t().line })
            } else {
              ForEach(this.outbox, (item: OutboxItem) => {
                this.outboxRow(item)
              }, (item: OutboxItem) => this.outboxKey(item))
            }
          }
        }
        .width('100%')
        .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s2, bottom: SPACING.s4 })
      }
      .layoutWeight(1)
      .width('100%')
      .scrollBar(BarState.Off)
      .align(Alignment.Top)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
