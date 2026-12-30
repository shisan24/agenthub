import {
  ApprovalCard,
  ChatMessage,
  ChatState,
  ChatToolItem,
  ClarifyQuestion,
  PromptAttachment,
  ROLE_USER,
  TOOL_DONE,
  TOOL_ERROR,
  TOOL_GENERATING,
  TOOL_RUNNING
} from '../model/ChatModels';
import { chatStore, ChatStoreListener } from '../state/ChatStore';
import { createEmptyChatState } from '../state/ChatReducer';
import { OutboxAttachment } from '../state/OutboxStore';
import { attachmentDisplayName, guessMime, uploadFileNameFromUri, validateUploadSize } from '../state/M6Logic';
import {
  COPY_EMPTY_TEXT,
  COPY_FAIL_TEXT,
  COPY_OK_TEXT,
  copyableMessageText,
  hasCopyableText
} from '../state/M7Logic';
import { messageStatusLabel, retryNeedsConfirm } from '../state/M8Logic';
import { PickedUpload, UploadOutcome, uploadPickedFile } from '../state/FileUpload';
import { Prefs } from '../storage/Prefs';
import { HostEntry } from '../model/Models';
import { common } from '@kit.AbilityKit';
import { picker, fileIo } from '@kit.CoreFileKit';
import { BusinessError, pasteboard } from '@kit.BasicServicesKit';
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
 * 对话页（M2）：
 * - 顶栏：返回 / 标题 / 连接状态 / usage
 * - 消息列表：用户/助手气泡、流式光标、思考与工具折叠、错误条
 * - 审批 / 澄清卡片：choices 按钮、clarify 单/多题逐题（qid）、失败保留
 * - 底部输入框 + 发送 / busy 时停止按钮；空态；错误条
 * 纯原生 ArkUI 页面（不使用网页容器）。
 */
@Component
export struct ChatView {
  @Prop hostId: string = '';
  @Prop sessionId: string = '';
  @Prop initialTitle: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onSessionsChanged: () => void = () => {
  };

  @State state: ChatState = createEmptyChatState('', '');
  @State inputText: string = '';
  @State hostProfile: string = 'default';
  @State attachments: OutboxAttachment[] = [];
  @State uploading: boolean = false;
  @State uploadName: string = '';
  @State uploadError: string = '';
  @State copyToast: string = '';
  @State confirmRetryId: string = '';
  @State confirmDropId: string = '';
  @State retryBusyId: string = '';

  private scroller: Scroller = new Scroller();
  private listener: ChatStoreListener | null = null;
  private lastItemCount: number = 0;
  private lastTailId: string = '';
  private draftTimer: number = -1;
  private uploadSeq: number = 0;
  private copyTimer: number = -1;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    const listener: ChatStoreListener = {
      onState: (s: ChatState): void => {
        this.applyState(s);
      },
      onSessionsChanged: (): void => {
        this.onSessionsChanged();
      }
    };
    this.listener = listener;
    chatStore.addListener(listener);
    chatStore.attachSession(this.hostId, this.sessionId, this.initialTitle);
    this.loadDraft();
  }

  aboutToDisappear(): void {
    this.flushDraft();
    this.uploadSeq++;
    this.uploading = false;
    if (this.copyTimer !== -1) {
      clearTimeout(this.copyTimer);
      this.copyTimer = -1;
    }
    if (this.listener !== null) {
      chatStore.removeListener(this.listener);
      this.listener = null;
    }
    // P1-3：只解绑会话，不关闭应用级 WS（离开会话页/切 Tab 仍可收通知）
    chatStore.detachSession();
  }

  // ---------- 草稿（hostId + profile + sessionId 作用域） ----------

  private async loadDraft(): Promise<void> {
    const hosts: HostEntry[] = await Prefs.loadHosts();
    let profile: string = 'default';
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.hostId) {
        profile = hosts[i].profile.length > 0 ? hosts[i].profile : 'default';
        break;
      }
    }
    this.hostProfile = profile;
    const saved: string = Prefs.getDraft(this.hostId, profile, this.sessionId);
    if (saved.length > 0 && this.inputText.length === 0) {
      this.inputText = saved;
    }
  }

  private cancelDraftTimer(): void {
    if (this.draftTimer !== -1) {
      clearTimeout(this.draftTimer);
      this.draftTimer = -1;
    }
  }

  private saveDraftNow(text: string): void {
    if (this.hostId.length === 0 || this.sessionId.length === 0) {
      return;
    }
    Prefs.saveDraft(this.hostId, this.hostProfile, this.sessionId, text).catch((): void => {
      // 草稿写失败保留输入框内容，可继续复制
    });
  }

  private scheduleDraftSave(text: string): void {
    this.cancelDraftTimer();
    this.draftTimer = setTimeout((): void => {
      this.draftTimer = -1;
      this.saveDraftNow(text);
    }, 350);
  }

  private flushDraft(): void {
    const pending: boolean = this.draftTimer !== -1;
    this.cancelDraftTimer();
    // 发送后 inputText 为空但草稿保留（成功后由 ChatStore 清）；只有用户清空输入（有待写定时器）才删除
    if (pending || this.inputText.length > 0) {
      this.saveDraftNow(this.inputText);
    }
  }

  private tailId(s: ChatState): string {
    if (s.approvals.length > 0) {
      return 'a:' + s.approvals[s.approvals.length - 1].key;
    }
    if (s.messages.length > 0) {
      return 'm:' + s.messages[s.messages.length - 1].id;
    }
    return '';
  }

  private applyState(s: ChatState): void {
    this.state = s;
    const count: number = s.messages.length + s.approvals.length;
    const tail: string = this.tailId(s);
    if (count !== this.lastItemCount) {
      // 前置合并更早历史时尾部不变：不自动滚到底，避免跳位（流式/新消息尾变才滚）
      const prepended: boolean = count > this.lastItemCount && tail.length > 0 && tail === this.lastTailId;
      this.lastItemCount = count;
      this.lastTailId = tail;
      const idx: number = count - 1;
      if (!prepended && idx >= 0) {
        setTimeout((): void => {
          try {
            this.scroller.scrollToIndex(idx, true, ScrollAlign.END);
          } catch (err) {
            // list 尚未挂载时忽略
          }
        }, 50);
      }
    } else {
      this.lastTailId = tail;
    }
  }

  private authFailed(): boolean {
    return this.state.connection === 'unauthorized' || this.state.connection === 'forbidden';
  }

  private connectionLabel(): string {
    const c: string = this.state.connection;
    if (c === 'connecting') {
      return '连接中';
    }
    if (c === 'waiting_ready') {
      return '等待网关就绪';
    }
    if (c === 'reconnecting') {
      return '重新连接中';
    }
    if (c === 'unauthorized') {
      return '登录已过期';
    }
    if (c === 'forbidden') {
      return '连接被拒绝';
    }
    if (c === 'closed') {
      return '连接已关闭';
    }
    return c;
  }

  private titleText(): string {
    if (this.state.title.length > 0) {
      return this.state.title;
    }
    return this.initialTitle.length > 0 ? this.initialTitle : '会话';
  }

  private subtitleText(): string {
    if (this.state.connection === 'ready') {
      if (this.state.model.length > 0) {
        return this.state.model + ' · ' + this.state.sessionId;
      }
      return this.state.sessionId;
    }
    return this.state.connectionDetail.length > 0 ? this.state.connectionDetail : this.state.sessionId;
  }

  private isBusy(): boolean {
    return this.state.running || this.state.sending;
  }

  private canType(): boolean {
    return this.state.connection === 'ready' && this.state.hasLoaded;
  }

  private canSend(): boolean {
    return this.inputText.trim().length > 0 && this.state.connection === 'ready' &&
      this.state.hasLoaded && !this.state.sending && !this.uploading;
  }

  private inputPlaceholder(): string {
    if (this.state.connection !== 'ready') {
      return '连接中…';
    }
    if (!this.state.hasLoaded) {
      return '正在同步会话…';
    }
    return '输入消息…';
  }

  private handleSend(): void {
    if (!this.canSend()) {
      return;
    }
    const text: string = this.inputText;
    const atts: OutboxAttachment[] = this.attachments.slice(0);
    this.cancelDraftTimer();
    // 先保存草稿：WS 回执成功后由 ChatStore 清除；失败/回执不明时保留可恢复
    this.saveDraftNow(text);
    const accepted: boolean = chatStore.sendPrompt(text, atts);
    if (!accepted) {
      return;
    }
    this.inputText = '';
    this.attachments = [];
    this.uploadError = '';
  }

  private removeAttachment(index: number): void {
    if (this.uploading) {
      return;
    }
    const kept: OutboxAttachment[] = [];
    for (let i = 0; i < this.attachments.length; i++) {
      if (i !== index) {
        kept.push(this.attachments[i]);
      }
    }
    this.attachments = kept;
  }

  /** 附件按钮：DocumentViewPicker 单选 → 读字节（≤16MB）→ 上传 → chips。 */
  private async pickAttachment(): Promise<void> {
    if (this.uploading || this.isBusy()) {
      return;
    }
    let uri: string = '';
    try {
      const hostCtx: common.Context | undefined = this.getUIContext().getHostContext();
      if (hostCtx === undefined) {
        this.uploadError = '无法获取应用上下文';
        return;
      }
      const ctx: common.UIAbilityContext = hostCtx as common.UIAbilityContext;
      const docPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
      const options: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
      options.maxSelectNumber = 1;
      const uris: string[] = await docPicker.select(options);
      if (uris.length === 0) {
        return;
      }
      uri = uris[0];
    } catch (err) {
      // 用户取消选择不视为错误
      return;
    }
    const name: string = uploadFileNameFromUri(uri);
    const mime: string = guessMime(name);
    let size: number = 0;
    let bytes: ArrayBuffer = new ArrayBuffer(0);
    try {
      const statFile: fileIo.File = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
      try {
        const st: fileIo.Stat = fileIo.statSync(statFile.fd);
        size = st.size;
      } finally {
        fileIo.closeSync(statFile);
      }
      const sizeError: string = validateUploadSize(size);
      if (sizeError.length > 0) {
        this.uploadError = sizeError;
        return;
      }
      bytes = new ArrayBuffer(size);
      const readFile: fileIo.File = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
      try {
        fileIo.readSync(readFile.fd, bytes);
      } finally {
        fileIo.closeSync(readFile);
      }
    } catch (err) {
      const e: BusinessError = err as BusinessError;
      this.uploadError = '读取文件失败：' + (e.message !== undefined ? e.message : '未知错误');
      return;
    }
    const hosts: HostEntry[] = await Prefs.loadHosts();
    let host: HostEntry | undefined = undefined;
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.hostId) {
        host = hosts[i];
        break;
      }
    }
    if (host === undefined) {
      this.uploadError = '当前电脑不存在或已被删除';
      return;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      this.uploadError = '尚未登录，请先登录';
      return;
    }
    const seq: number = ++this.uploadSeq;
    this.uploading = true;
    this.uploadName = name;
    this.uploadError = '';
    const picked: PickedUpload = { name: name, mime: mime, size: size, bytes: bytes };
    const outcome: UploadOutcome = await uploadPickedFile(host, cookie, picked);
    if (seq !== this.uploadSeq) {
      return;
    }
    this.uploading = false;
    this.uploadName = '';
    if (outcome.ok) {
      // P1-1：上传成功后 WS file.attach 拿 ref_text（失败回退 path），chip/Outbox 保存 stagedUpload + ref
      const sid: string = chatStore.currentSessionId().length > 0 ? chatStore.currentSessionId() : this.sessionId;
      const ref: string = await chatStore.attachFile(sid, outcome.path, name, outcome.stagedUpload);
      if (seq !== this.uploadSeq) {
        return;
      }
      const chip: OutboxAttachment = {
        name: name,
        path: outcome.path,
        mime: mime,
        stagedUpload: outcome.stagedUpload,
        ref: ref
      };
      this.attachments = this.attachments.concat([chip]);
      return;
    }
    if (outcome.expired) {
      this.onNeedLogin(this.hostId);
    }
    this.uploadError = outcome.error.length > 0 ? outcome.error : '附件上传失败';
  }

  private choiceLabel(choice: string): string {
    if (choice === 'once') {
      return '允许一次';
    }
    if (choice === 'session') {
      return '本会话内允许';
    }
    if (choice === 'always') {
      return '总是允许';
    }
    if (choice === 'deny') {
      return '拒绝';
    }
    return choice;
  }

  private isSelected(q: ClarifyQuestion, choice: string): boolean {
    for (let i = 0; i < q.selected.length; i++) {
      if (q.selected[i] === choice) {
        return true;
      }
    }
    return false;
  }

  private statusLabel(msg: ChatMessage): string {
    return messageStatusLabel(msg.status, msg.outboxStatus);
  }

  /** 失败/回执不明消息：重试（UNKNOWN 先二次确认；先 resume 再原 submission_id 重发）。 */
  private onRetryTap(msg: ChatMessage): void {
    if (msg.submissionId.length === 0 || this.retryBusyId.length > 0 || msg.status !== 'failed') {
      return;
    }
    if (retryNeedsConfirm(msg.outboxStatus)) {
      this.confirmRetryId = msg.submissionId;
      this.confirmDropId = '';
      return;
    }
    this.startRetry(msg.submissionId, false);
  }

  private confirmRetryNow(submissionId: string): void {
    this.confirmRetryId = '';
    this.startRetry(submissionId, true);
  }

  private startRetry(submissionId: string, confirmed: boolean): void {
    this.confirmRetryId = '';
    this.confirmDropId = '';
    this.retryBusyId = submissionId;
    chatStore.retryFailedMessage(submissionId, confirmed).then((): void => {
      if (this.retryBusyId === submissionId) {
        this.retryBusyId = '';
      }
    }).catch((): void => {
      if (this.retryBusyId === submissionId) {
        this.retryBusyId = '';
      }
    });
  }

  private onDropTap(msg: ChatMessage): void {
    if (msg.submissionId.length === 0 || this.retryBusyId.length > 0) {
      return;
    }
    this.confirmRetryId = '';
    this.confirmDropId = msg.submissionId;
  }

  private confirmDropNow(submissionId: string): void {
    this.confirmDropId = '';
    this.retryBusyId = submissionId;
    chatStore.discardFailedMessage(submissionId).then((): void => {
      if (this.retryBusyId === submissionId) {
        this.retryBusyId = '';
      }
    }).catch((): void => {
      if (this.retryBusyId === submissionId) {
        this.retryBusyId = '';
      }
    });
  }

  private toolIcon(tool: ChatToolItem): string {
    if (tool.status === TOOL_RUNNING || tool.status === TOOL_GENERATING) {
      return '●';
    }
    if (tool.status === TOOL_DONE) {
      return '✓';
    }
    if (tool.status === TOOL_ERROR) {
      return '✗';
    }
    return '·';
  }

  private toolColor(tool: ChatToolItem): string {
    if (tool.status === TOOL_ERROR) {
      return this.t().danger;
    }
    if (tool.status === TOOL_DONE) {
      return this.t().signal;
    }
    return this.t().warn;
  }

  private formatDuration(seconds: number): string {
    if (seconds >= 10) {
      return seconds.toFixed(0) + 's';
    }
    return seconds.toFixed(2) + 's';
  }

  private showCopyToast(text: string): void {
    this.copyToast = text;
    if (this.copyTimer !== -1) {
      clearTimeout(this.copyTimer);
    }
    this.copyTimer = setTimeout((): void => {
      this.copyTimer = -1;
      this.copyToast = '';
    }, 1800);
  }

  /** 复制单条消息正文到系统剪贴板（不含思考过程 / 工具调用；运行期 UNVERIFIED）。 */
  private copyMessage(msg: ChatMessage): void {
    const text: string = copyableMessageText(msg);
    if (text.length === 0) {
      this.showCopyToast(COPY_EMPTY_TEXT);
      return;
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
      pasteboard.getSystemPasteboard().setData(data).then((): void => {
        this.showCopyToast(COPY_OK_TEXT);
      }).catch((): void => {
        this.showCopyToast(COPY_FAIL_TEXT);
      });
    } catch (err) {
      this.showCopyToast(COPY_FAIL_TEXT);
    }
  }

  private messageKey(msg: ChatMessage): string {
    let toolsKey: string = '';
    for (let i = 0; i < msg.tools.length; i++) {
      const tool: ChatToolItem = msg.tools[i];
      toolsKey += tool.toolId + tool.name + tool.status + tool.summary + tool.argsText + tool.durationS.toString();
    }
    let attKey: string = '';
    if (msg.attachments !== undefined) {
      for (let i = 0; i < msg.attachments.length; i++) {
        attKey += msg.attachments[i].path + ':' + msg.attachments[i].mime + ';';
      }
    }
    return msg.id + '|' + msg.text + '|' + msg.reasoning + '|' + (msg.reasoningOpen ? '1' : '0') + '|' +
      (msg.toolsOpen ? '1' : '0') + '|' + toolsKey + '|' + msg.errorText + '|' + msg.status +
      '|' + msg.outboxStatus + '|' + (msg.streaming ? '1' : '0') + '|' + attKey + '|' +
      this.confirmRetryId + '|' + this.confirmDropId + '|' + this.retryBusyId;
  }

  private approvalKey(card: ApprovalCard): string {
    let k: string = card.key + '|' + card.form + '|' + card.submitting + '|' + card.errorText;
    for (let i = 0; i < card.questions.length; i++) {
      const q: ClarifyQuestion = card.questions[i];
      k += '|' + q.qid + ':' + q.selected.join(',') + ':' + q.freeText + ':' +
        (q.required ? '1' : '0') + ':' + (q.skipped ? '1' : '0') + ':' + (q.multiSelect ? '1' : '0');
    }
    return k;
  }

  @Builder
  topBar() {
    Row({ space: SPACING.s3 }) {
      Button('返回')
        .height(36)
        .fontSize(13)
        .fontColor(this.t().ink)
        .backgroundColor(this.t().soft)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.onBack();
        })
      Column({ space: 2 }) {
        Text(this.titleText())
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(this.subtitleText())
          .fontSize(11)
          .fontColor(this.t().muted)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)

      if (this.state.usageText.length > 0) {
        Text(this.state.usageText)
          .fontSize(10)
          .fontColor(this.t().muted)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
          .constraintSize({ maxWidth: '34%' })
      }
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s3, bottom: SPACING.s3 })
    .backgroundColor(this.t().bg)
  }

  @Builder
  statusBanner() {
    if (this.state.connection !== 'ready' && this.state.connection !== 'idle') {
      Row({ space: SPACING.s2 }) {
        if (this.state.connection === 'connecting' || this.state.connection === 'waiting_ready' ||
          this.state.connection === 'reconnecting') {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
        }
        Text(this.connectionLabel() + (this.state.connectionDetail.length > 0 ? ' · ' + this.state.connectionDetail : ''))
          .fontSize(12)
          .fontColor(this.authFailed() ? this.t().danger : this.t().warn)
          .layoutWeight(1)
          .maxLines(3)
        if (this.authFailed()) {
          Button('重新登录')
            .height(30)
            .fontSize(12)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.onNeedLogin(this.hostId);
            })
        }
      }
      .width('100%')
      .padding({ left: SPACING.s4, right: SPACING.s4, top: 6, bottom: 6 })
      .backgroundColor(this.authFailed() ? this.t().cut : this.t().warm)
    }
  }

  @Builder
  errorBanner() {
    Column({ space: 6 }) {
      Text(this.state.errorText)
        .fontSize(13)
        .fontColor(this.t().danger)
        .width('100%')
      Row({ space: SPACING.s2 }) {
        if (this.state.connection === 'ready') {
          Button('重试同步')
            .height(30)
            .fontSize(12)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              chatStore.retryResume();
            })
        }
        if (this.authFailed()) {
          Button('重新登录')
            .height(30)
            .fontSize(12)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.onNeedLogin(this.hostId);
            })
        }
        Button('关闭')
          .height(30)
          .fontSize(12)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            chatStore.dismissError();
          })
      }
      .width('100%')
      .justifyContent(FlexAlign.End)
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s2, bottom: SPACING.s2 })
    .backgroundColor(this.t().cut)
  }

  @Builder
  noticeBanner() {
    Row({ space: SPACING.s2 }) {
      Text(this.state.noticeText)
        .fontSize(12)
        .fontColor(this.t().muted)
        .layoutWeight(1)
      Button('知道了')
        .height(26)
        .fontSize(11)
        .fontColor(this.t().signal)
        .backgroundColor(this.t().tint)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          chatStore.dismissNotice();
        })
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: 4, bottom: 4 })
  }

  @Builder
  copyBanner() {
    Row({ space: 6 }) {
      Text(this.copyToast)
        .fontSize(12)
        .fontColor(this.t().signal)
        .layoutWeight(1)
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: 4, bottom: 4 })
    .backgroundColor(this.t().tint)
  }

  @Builder
  copyButton(msg: ChatMessage, light: boolean) {
    Text('复制')
      .fontSize(11)
      .fontColor(light ? this.t().onPrimary : this.t().signal)
      .backgroundColor(light ? 'rgba(255,255,255,0.18)' : this.t().tint)
      .padding({ left: 8, right: 8, top: 3, bottom: 3 })
      .borderRadius(RADIUS.pill)
      .onClick(() => {
        this.copyMessage(msg);
      })
  }

  @Builder
  syncBanner() {
    Row({ space: SPACING.s2 }) {
      LoadingProgress()
        .width(14)
        .height(14)
        .color(this.t().signal)
      Text(this.state.syncNotice)
        .fontSize(12)
        .fontColor(this.t().signal)
        .layoutWeight(1)
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: 4, bottom: 4 })
    .backgroundColor(this.t().tint)
  }

  @Builder
  loadingState() {
    Column({ space: SPACING.s3 }) {
      LoadingProgress()
        .width(32)
        .height(32)
        .color(this.t().signal)
      Text(this.state.connection === 'connecting' ? '正在连接…' : '正在同步会话…')
        .fontSize(14)
        .fontColor(this.t().muted)
    }
    .width('100%')
    .layoutWeight(1)
    .justifyContent(FlexAlign.Center)
  }

  @Builder
  emptyState() {
    Column({ space: SPACING.s3 }) {
      Text('开始对话')
        .fontSize(THEME_SECTION.size)
        .fontWeight(FontWeight.Bold)
        .fontColor(this.t().ink)
      Text('在下方输入消息，回复会通过电脑上的 Hermes 网关流式返回。')
        .fontSize(THEME_BODY.size)
        .fontColor(this.t().muted)
        .lineHeight(THEME_BODY.lineHeight)
        .textAlign(TextAlign.Center)
    }
    .width('100%')
    .layoutWeight(1)
    .justifyContent(FlexAlign.Center)
    .padding(SPACING.s6)
  }

  @Builder
  reasoningBlock(msg: ChatMessage) {
    Column({ space: 4 }) {
      Text(msg.reasoningOpen ? '思考过程 ▾' : '思考过程 ▸')
        .fontSize(11)
        .fontColor(this.t().muted)
        .onClick(() => {
          chatStore.toggleReasoning(msg.id);
        })
      if (msg.reasoningOpen) {
        Text(msg.reasoning)
          .fontSize(13)
          .lineHeight(20)
          .fontColor(this.t().muted)
          .padding(SPACING.s2)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.xs)
          .width('100%')
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  toolsBlock(msg: ChatMessage) {
    Column({ space: 4 }) {
      Text('工具调用（' + msg.tools.length.toString() + '）' + (msg.toolsOpen ? ' ▾' : ' ▸'))
        .fontSize(11)
        .fontColor(this.t().muted)
        .onClick(() => {
          chatStore.toggleTools(msg.id);
        })
      if (msg.toolsOpen) {
        Column({ space: 4 }) {
          ForEach(msg.tools, (tool: ChatToolItem) => {
            Column({ space: 2 }) {
              Row({ space: 6 }) {
                Text(this.toolIcon(tool))
                  .fontSize(11)
                  .fontColor(this.toolColor(tool))
                Text(tool.name)
                  .fontSize(12)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.t().ink)
                  .layoutWeight(1)
                  .maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                if (tool.durationS > 0) {
                  Text(this.formatDuration(tool.durationS))
                    .fontSize(10)
                    .fontColor(this.t().muted)
                }
              }
              .width('100%')

              if (tool.argsText.length > 0) {
                Text(tool.argsText)
                  .fontSize(11)
                  .fontColor(this.t().muted)
                  .maxLines(2)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                  .width('100%')
              }
              if (tool.summary.length > 0) {
                Text(tool.summary)
                  .fontSize(11)
                  .fontColor(tool.status === TOOL_ERROR ? this.t().danger : this.t().muted)
                  .width('100%')
              }
            }
            .width('100%')
            .padding(6)
            .backgroundColor(this.t().soft)
            .borderRadius(RADIUS.xs)
            .alignItems(HorizontalAlign.Start)
          }, (tool: ChatToolItem) => tool.toolId + tool.name + tool.status + tool.summary + tool.durationS.toString())
        }
        .width('100%')
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  messageItem(msg: ChatMessage) {
    Row() {
      if (msg.role === ROLE_USER) {
        Column({ space: 4 }) {
          Text(msg.text)
            .fontSize(THEME_BODY.size)
            .lineHeight(THEME_BODY.lineHeight)
            .fontColor(this.t().onPrimary)
          if (msg.attachments !== undefined && msg.attachments.length > 0) {
            Column({ space: 4 }) {
              ForEach(msg.attachments, (att: PromptAttachment) => {
                Text('附件：' + attachmentDisplayName(att.path))
                  .fontSize(11)
                  .fontColor(this.t().onPrimary)
                  .backgroundColor('rgba(255,255,255,0.18)')
                  .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                  .borderRadius(RADIUS.xs)
                  .maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
              }, (att: PromptAttachment) => att.path + '|' + att.mime)
            }
            .width('100%')
            .alignItems(HorizontalAlign.Start)
          }
          if (hasCopyableText(msg)) {
            Row() {
              this.copyButton(msg, true)
            }
            .width('100%')
            .justifyContent(FlexAlign.End)
          }
          if (msg.status === 'sending' || msg.status === 'queued') {
            Text(this.statusLabel(msg))
              .fontSize(10)
              .fontColor(this.t().onPrimary)
          }
          if (msg.status === 'failed') {
            Text(this.statusLabel(msg))
              .fontSize(11)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.t().onPrimary)
            if (msg.errorText.length > 0) {
              Text(msg.errorText)
                .fontSize(11)
                .fontColor(this.t().danger)
            }
            if (msg.submissionId.length > 0) {
              Row({ space: 8 }) {
                Button(this.retryBusyId === msg.submissionId ? '处理中…' : '重试')
                  .height(30)
                  .fontSize(12)
                  .fontColor(this.t().onPrimary)
                  .backgroundColor('rgba(255,255,255,0.24)')
                  .borderRadius(RADIUS.control)
                  .enabled(this.retryBusyId.length === 0)
                  .onClick(() => {
                    this.onRetryTap(msg);
                  })
                Button('丢弃')
                  .height(30)
                  .fontSize(12)
                  .fontColor(this.t().onPrimary)
                  .backgroundColor('rgba(0,0,0,0.18)')
                  .borderRadius(RADIUS.control)
                  .enabled(this.retryBusyId.length === 0)
                  .onClick(() => {
                    this.onDropTap(msg);
                  })
              }
              .width('100%')
              if (this.confirmRetryId === msg.submissionId) {
                Column({ space: 6 }) {
                  Text('回执不明：服务器可能已收到这条消息。确认后先同步会话，再用原提交编号与原附件补发？')
                    .fontSize(11)
                    .fontColor(this.t().onPrimary)
                    .width('100%')
                  Row({ space: 8 }) {
                    Button('确认重试')
                      .height(30)
                      .fontSize(12)
                      .fontColor(this.t().signal)
                      .backgroundColor(this.t().paper)
                      .borderRadius(RADIUS.control)
                      .onClick(() => {
                        this.confirmRetryNow(msg.submissionId);
                      })
                    Button('取消')
                      .height(30)
                      .fontSize(12)
                      .fontColor(this.t().onPrimary)
                      .backgroundColor('rgba(255,255,255,0.24)')
                      .borderRadius(RADIUS.control)
                      .onClick(() => {
                        this.confirmRetryId = '';
                      })
                  }
                }
                .width('100%')
                .padding(6)
                .backgroundColor('rgba(0,0,0,0.18)')
                .borderRadius(RADIUS.xs)
                .alignItems(HorizontalAlign.Start)
              }
              if (this.confirmDropId === msg.submissionId) {
                Column({ space: 6 }) {
                  Text('确认丢弃？只删除本机这条失败记录与气泡，不撤回服务器可能已收到的消息。')
                    .fontSize(11)
                    .fontColor(this.t().onPrimary)
                    .width('100%')
                  Row({ space: 8 }) {
                    Button('确认丢弃')
                      .height(30)
                      .fontSize(12)
                      .fontColor(this.t().onPrimary)
                      .backgroundColor(this.t().danger)
                      .borderRadius(RADIUS.control)
                      .onClick(() => {
                        this.confirmDropNow(msg.submissionId);
                      })
                    Button('取消')
                      .height(30)
                      .fontSize(12)
                      .fontColor(this.t().onPrimary)
                      .backgroundColor('rgba(255,255,255,0.24)')
                      .borderRadius(RADIUS.control)
                      .onClick(() => {
                        this.confirmDropId = '';
                      })
                  }
                }
                .width('100%')
                .padding(6)
                .backgroundColor('rgba(0,0,0,0.18)')
                .borderRadius(RADIUS.xs)
                .alignItems(HorizontalAlign.Start)
              }
            }
          }
        }
        .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s3, bottom: SPACING.s3 })
        .backgroundColor(this.t().primary)
        .borderRadius(RADIUS.card)
        .constraintSize({ maxWidth: '86%' })
        .alignItems(HorizontalAlign.Start)
        .gesture(LongPressGesture({ repeat: false, duration: 450 }).onAction(() => {
          this.copyMessage(msg);
        }))
      } else {
        Column({ space: SPACING.s2 }) {
          if (msg.reasoning.length > 0) {
            this.reasoningBlock(msg)
          }
          if (msg.tools.length > 0) {
            this.toolsBlock(msg)
          }
          if (msg.text.length > 0 || msg.streaming) {
            Text(msg.streaming ? msg.text + ' ▍' : msg.text)
              .fontSize(THEME_BODY.size)
              .lineHeight(THEME_BODY.lineHeight)
              .fontColor(this.t().ink)
          }
          if (hasCopyableText(msg)) {
            Row() {
              this.copyButton(msg, false)
            }
            .width('100%')
            .justifyContent(FlexAlign.End)
          }
          if (msg.errorText.length > 0) {
            Text(msg.errorText)
              .fontSize(12)
              .fontColor(this.t().danger)
          }
          if (msg.status === 'interrupted') {
            Text('已停止')
              .fontSize(10)
              .fontColor(this.t().muted)
          }
        }
        .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s3, bottom: SPACING.s3 })
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })
        .constraintSize({ maxWidth: '90%' })
        .alignItems(HorizontalAlign.Start)
        .gesture(LongPressGesture({ repeat: false, duration: 450 }).onAction(() => {
          this.copyMessage(msg);
        }))
      }
    }
    .width('100%')
    .justifyContent(msg.role === ROLE_USER ? FlexAlign.End : FlexAlign.Start)
  }

  @Builder
  approvalCard(card: ApprovalCard) {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text(card.kind === 'clarify' ? '需要澄清' : '需要审批')
          .fontSize(11)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().warn)
          .backgroundColor(this.t().warm)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .borderRadius(RADIUS.pill)
        if (card.toolName.length > 0) {
          Text(card.toolName)
            .fontSize(11)
            .fontColor(this.t().muted)
        }
        Blank()
        if (card.submitting) {
          LoadingProgress()
            .width(16)
            .height(16)
            .color(this.t().signal)
        }
      }
      .width('100%')

      if (card.command.length > 0) {
        Text(card.command)
          .fontSize(13)
          .fontFamily('monospace')
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.xs)
          .padding(SPACING.s2)
          .width('100%')
      }
      if (card.description.length > 0) {
        Text(card.description)
          .fontSize(13)
          .fontColor(this.t().ink)
          .width('100%')
      }

      if (card.kind !== 'clarify') {
        Column({ space: 6 }) {
          ForEach(card.choices, (choice: string) => {
            Button(this.choiceLabel(choice))
              .width('100%')
              .height(40)
              .fontSize(14)
              .fontColor(choice === 'deny' ? this.t().danger : this.t().signal)
              .backgroundColor(choice === 'deny' ? this.t().cut : this.t().tint)
              .borderRadius(RADIUS.control)
              .enabled(!card.submitting)
              .onClick(() => {
                chatStore.answerApproval(card.key, choice);
              })
          }, (choice: string) => card.key + '|' + choice)
        }
        .width('100%')
      } else {
        ForEach(card.questions, (q: ClarifyQuestion) => {
          Column({ space: 6 }) {
            Row({ space: 6 }) {
              Text((q.question.length > 0 ? q.question : '请补充信息') +
                (q.required ? ' *' : ''))
                .fontSize(14)
                .fontColor(this.t().ink)
                .layoutWeight(1)
              Text(q.required ? '必填' : '可选')
                .fontSize(10)
                .fontColor(q.required ? this.t().danger : this.t().muted)
                .backgroundColor(q.required ? this.t().cut : this.t().soft)
                .padding({ left: 6, right: 6, top: 2, bottom: 2 })
                .borderRadius(RADIUS.pill)
            }
            .width('100%')
            if (q.skipped) {
              Text('已跳过此题（提交时按跳过处理）')
                .fontSize(11)
                .fontColor(this.t().muted)
                .width('100%')
            }
            if (q.choices.length > 0) {
              Column({ space: 6 }) {
                ForEach(q.choices, (choice: string) => {
                  if (q.multiSelect) {
                    Row({ space: 8 }) {
                      Text(this.isSelected(q, choice) ? '☑' : '☐')
                        .fontSize(18)
                        .fontColor(this.isSelected(q, choice) ? this.t().signal : this.t().control)
                      Text(choice)
                        .fontSize(13)
                        .fontColor(this.t().ink)
                        .layoutWeight(1)
                    }
                    .width('100%')
                    .height(38)
                    .padding({ left: SPACING.s3, right: SPACING.s3 })
                    .backgroundColor(this.isSelected(q, choice) ? this.t().tint : this.t().soft)
                    .borderRadius(RADIUS.control)
                    .opacity(card.submitting ? 0.5 : 1)
                    .onClick(() => {
                      if (!card.submitting) {
                        chatStore.toggleClarifyChoice(card.key, q.qid, choice);
                      }
                    })
                  } else {
                    Button((this.isSelected(q, choice) ? '✓ ' : '') + choice)
                      .width('100%')
                      .height(38)
                      .fontSize(13)
                      .fontColor(this.isSelected(q, choice) ? this.t().onPrimary : this.t().signal)
                      .backgroundColor(this.isSelected(q, choice) ? this.t().signal : this.t().tint)
                      .borderRadius(RADIUS.control)
                      .enabled(!card.submitting)
                      .onClick(() => {
                        chatStore.toggleClarifyChoice(card.key, q.qid, choice);
                      })
                  }
                }, (choice: string) => card.key + '|' + q.qid + '|' + choice + '|' +
                  (this.isSelected(q, choice) ? '1' : '0') + '|' + (q.multiSelect ? 'm' : 's'))
              }
              .width('100%')
            } else {
              TextInput({
                text: q.freeText,
                placeholder: q.required ? '输入回答（必填）' : '输入回答（可跳过 / 留空表示跳过）'
              })
                .height(42)
                .fontSize(14)
                .fontColor(this.t().ink)
                .placeholderColor(this.t().control)
                .backgroundColor(this.t().soft)
                .borderRadius(RADIUS.control)
                .enabled(!card.submitting)
                .onChange((value: string) => {
                  chatStore.setClarifyFreeText(card.key, q.qid, value);
                })
            }
            if (!q.required) {
              Row() {
                Blank()
                Text(q.skipped ? '已跳过 · 点击恢复' : '跳过此题')
                  .fontSize(12)
                  .fontColor(q.skipped ? this.t().signal : this.t().muted)
                  .padding({ left: 6, right: 6, top: 4, bottom: 4 })
                  .onClick(() => {
                    if (!card.submitting) {
                      chatStore.skipClarifyQuestion(card.key, q.qid, !q.skipped);
                    }
                  })
              }
              .width('100%')
            }
          }
          .width('100%')
          .alignItems(HorizontalAlign.Start)
        }, (q: ClarifyQuestion) => card.key + '|' + q.qid + '|' + q.question + '|' +
          (q.required ? '1' : '0') + '|' + (q.skipped ? '1' : '0') + '|' + (q.multiSelect ? '1' : '0') + '|' +
          q.selected.join(',') + '|' + q.freeText)

        Button(card.submitting ? '提交中…' : '提交回答')
          .width('100%')
          .height(42)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().signal)
          .borderRadius(RADIUS.control)
          .enabled(!card.submitting)
          .onClick(() => {
            chatStore.answerClarify(card.key);
          })
      }

      if (card.errorText.length > 0) {
        Text(card.errorText)
          .fontSize(12)
          .fontColor(this.t().danger)
          .width('100%')
      }
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: card.kind === 'clarify' ? this.t().line : this.t().warn })
    .alignItems(HorizontalAlign.Start)
  }

  @Builder
  historyRow() {
    Column({ space: 4 }) {
      if (this.state.historyLoading) {
        Row({ space: 6 }) {
          LoadingProgress()
            .width(14)
            .height(14)
            .color(this.t().signal)
          Text('正在加载更早消息…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
      } else if (this.state.historyError.length > 0) {
        Text('历史消息加载失败：' + this.state.historyError)
          .fontSize(12)
          .fontColor(this.t().danger)
        Text('重试')
          .fontSize(13)
          .fontColor(this.t().signal)
          .padding({ left: SPACING.s2, right: SPACING.s2, top: 2, bottom: 2 })
          .onClick(() => {
            chatStore.retryRestHistory();
          })
      } else if (this.state.historyHasMore) {
        Text('加载更早消息')
          .fontSize(13)
          .fontColor(this.t().signal)
          .padding({ left: SPACING.s2, right: SPACING.s2, top: 2, bottom: 2 })
          .onClick(() => {
            chatStore.loadEarlierHistory();
          })
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Center)
  }

  @Builder
  messageList() {
    List({ space: SPACING.s3, scroller: this.scroller }) {
      if (this.state.historyHasMore || this.state.historyLoading || this.state.historyError.length > 0) {
        ListItem() {
          this.historyRow()
        }
      }
      ForEach(this.state.messages, (msg: ChatMessage) => {
        ListItem() {
          this.messageItem(msg)
        }
      }, (msg: ChatMessage) => this.messageKey(msg))

      ForEach(this.state.approvals, (card: ApprovalCard) => {
        ListItem() {
          this.approvalCard(card)
        }
      }, (card: ApprovalCard) => this.approvalKey(card))
    }
    .layoutWeight(1)
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s2, bottom: SPACING.s3 })
    .maintainVisibleContentPosition(true)
    .scrollBar(BarState.Off)
    .edgeEffect(EdgeEffect.Spring)
  }

  @Builder
  attachmentBar() {
    Column({ space: 4 }) {
      if (this.uploading) {
        Row({ space: 6 }) {
          LoadingProgress()
            .width(14)
            .height(14)
            .color(this.t().signal)
          Text('上传中：' + this.uploadName + '…')
            .fontSize(11)
            .fontColor(this.t().muted)
            .layoutWeight(1)
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        .width('100%')
      }
      if (this.attachments.length > 0) {
        Scroll() {
          Row({ space: 6 }) {
            ForEach(this.attachments, (att: OutboxAttachment, index: number) => {
              Row({ space: 4 }) {
                Text('📎 ' + att.name)
                  .fontSize(11)
                  .fontColor(this.t().ink)
                  .maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })
                  .constraintSize({ maxWidth: 180 })
                if (!this.uploading) {
                  Text('×')
                    .fontSize(14)
                    .fontColor(this.t().danger)
                    .onClick(() => {
                      this.removeAttachment(index);
                    })
                }
              }
              .padding({ left: 8, right: 8, top: 4, bottom: 4 })
              .backgroundColor(this.t().paper)
              .borderRadius(RADIUS.pill)
              .border({ width: 1, color: this.t().line })
            }, (att: OutboxAttachment, index: number) => att.path + '|' + index.toString())
          }
        }
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .width('100%')
      }
      if (this.uploadError.length > 0) {
        Row({ space: SPACING.s2 }) {
          Text(this.uploadError)
            .fontSize(11)
            .fontColor(this.t().danger)
            .layoutWeight(1)
            .maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
          Text('关闭')
            .fontSize(11)
            .fontColor(this.t().signal)
            .onClick(() => {
              this.uploadError = '';
            })
        }
        .width('100%')
      }
    }
    .width('100%')
    .margin({ bottom: 6 })
  }

  @Builder
  inputBar() {
    Column() {
      this.attachmentBar()
      Row({ space: SPACING.s2 }) {
        Button('📎')
          .height(44)
          .width(44)
          .fontSize(16)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(this.canType() && !this.uploading && !this.state.sending)
          .opacity(this.canType() && !this.uploading && !this.state.sending ? 1 : 0.45)
          .onClick(() => {
            this.pickAttachment();
          })

        TextInput({ text: this.inputText, placeholder: this.inputPlaceholder() })
          .layoutWeight(1)
          .height(44)
          .fontSize(15)
          .fontColor(this.t().ink)
          .placeholderColor(this.t().control)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.control)
          .border({ width: 1, color: this.t().line })
          .enabled(this.canType() || this.hostId.length > 0)
          .onChange((value: string) => {
            this.inputText = value;
            this.scheduleDraftSave(value);
          })
          .onSubmit((enterKey: EnterKeyType) => {
            this.handleSend();
          })

        if (this.isBusy()) {
          Button(this.state.stopping ? '停止中' : '停止')
            .height(44)
            .width(72)
            .fontSize(14)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().danger)
            .borderRadius(RADIUS.control)
            .enabled(!this.state.stopping)
            .onClick(() => {
              chatStore.interruptTurn();
            })
        } else {
          Button('发送')
            .height(44)
            .width(72)
            .fontSize(14)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .enabled(this.canSend())
            .opacity(this.canSend() ? 1 : 0.45)
            .onClick(() => {
              this.handleSend();
            })
        }
      }
      .width('100%')
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s2, bottom: SPACING.s3 })
    .backgroundColor(this.t().bg)
  }

  build() {
    Column() {
      this.topBar()
      this.statusBanner()
      if (this.state.errorText.length > 0) {
        this.errorBanner()
      }
      if (this.state.noticeText.length > 0) {
        this.noticeBanner()
      }
      if (this.state.syncNotice.length > 0) {
        this.syncBanner()
      }
      if (this.copyToast.length > 0) {
        this.copyBanner()
      }
      if (!this.state.hasLoaded && this.state.messages.length === 0 &&
        !this.state.historyHasMore && !this.state.historyLoading && this.state.historyError.length === 0) {
        this.loadingState()
      } else if (this.state.messages.length === 0 && this.state.approvals.length === 0 &&
        !this.state.historyHasMore && !this.state.historyLoading && this.state.historyError.length === 0) {
        this.emptyState()
      } else {
        this.messageList()
      }
      this.inputBar()
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
