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
import { chatStore, ChatStoreListener, MutateOutcome, SlashOutcome } from '../state/ChatStore';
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
import {
  buildExportText,
  DEFAULT_REASONING_EFFORTS,
  exportCharCount,
  modelOptionDescription,
  ModelOption,
  ModelOptionsResult,
  reasoningEffortLabel,
  RewindCandidate,
  rewindCandidates,
  rewindConfirmText,
  rewindPreview
} from '../state/M11Logic';
import {
  filterSlashCommands,
  isSlashCommandText,
  normalizeSlashName,
  SLASH_OUTCOME_FALLBACK,
  SLASH_OUTCOME_HANDLED,
  SLASH_OUTCOME_OPEN,
  SLASH_OUTCOME_PREFILL,
  SLASH_OUTCOME_SENT,
  SlashCommand
} from '../state/M12Logic';
import { PickedUpload, UploadOutcome, uploadPickedFile } from '../state/FileUpload';
import { Prefs } from '../storage/Prefs';
import { HostEntry } from '../model/Models';
import {
  appendTranscript,
  audioCacheName,
  buildDataUrl,
  buildSpeakBody,
  buildTranscribeBody,
  cleanTtsText,
  clampElapsed,
  micButtonEnabled,
  micButtonLabel,
  MIC_PERMISSION_DENIED,
  MIC_PERMISSION_ERROR,
  parseAudioDataUrl,
  parseSpeakResponse,
  parseTranscribeResponse,
  REC_PHASE_IDLE,
  REC_PHASE_RECORDING,
  REC_PHASE_REQUESTING,
  REC_PHASE_STOPPING,
  REC_PHASE_TRANSCRIBING,
  RECORD_MAX_BYTES,
  RECORD_MAX_MS,
  RECORD_MIME,
  RECORD_START_FAILED,
  RECORD_STOP_FAILED,
  recordTooShortError,
  recordingStatusLabel,
  shouldAutoStop,
  TRANSCRIBE_DATA_URL_MAX,
  TRANSCRIBE_EMPTY_ERROR,
  TTS_DATA_URL_MAX,
  TTS_EMPTY_ERROR,
  TTS_PLAY_ERROR,
  validateAudioBytes,
  VOICE_CONFIG_ERROR,
  VOICE_NO_HOST_ERROR,
  VOICE_NOT_LOGGED_IN
} from '../state/M10Logic';
import { HubHttp, HubResponse, describeNetworkError } from '../net/HubHttp';
import { abilityAccessCtrl, common, Permissions } from '@kit.AbilityKit';
import { http } from '@kit.NetworkKit';
import { util } from '@kit.ArkTS';
import { media } from '@kit.MediaKit';
import { picker, fileIo } from '@kit.CoreFileKit';
import { BusinessError, pasteboard } from '@kit.BasicServicesKit';
import { systemShare } from '@kit.ShareKit';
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
 * - 顶栏「会话操作」面板（M11）：压缩/分叉/回退/模型/思考强度/导出（session.mutate）
 * 纯原生 ArkUI 页面（不使用网页容器）。
 */
const OPS_PANE_MAIN: string = 'main';
const OPS_PANE_MODEL: string = 'model';
const OPS_PANE_REASONING: string = 'reasoning';
const OPS_PANE_REWIND: string = 'rewind';
const OPS_PANE_EXPORT: string = 'export';

@Component
export struct ChatView {
  @Prop hostId: string = '';
  @Prop @Watch('onSessionPropChanged') sessionId: string = '';
  @Prop initialTitle: string = '';
  @StorageProp('isDark') isDark: boolean = false;
  @StorageProp('appForeground') @Watch('onAppForegroundChanged') appForeground: boolean = true;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onSessionsChanged: () => void = () => {
  };
  /** M11 分叉成功后打开新会话（由 Index 导航到新 ChatView）。 */
  onOpenSession: (sessionId: string, title: string) => void = (sessionId: string, title: string) => {
    sessionId.length;
    title.length;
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
  @State recordPhase: string = REC_PHASE_IDLE;
  @State recordElapsedMs: number = 0;
  @State voiceError: string = '';
  @State speakingMsgId: string = '';
  @State speakingLoading: boolean = false;
  // M11 会话操作面板
  @State opsOpen: boolean = false;
  @State opsPane: string = OPS_PANE_MAIN;
  @State opsBusy: boolean = false;
  @State opsMessage: string = '';
  @State opsError: boolean = false;
  @State opsFocus: string = '';
  @State opsModels: ModelOption[] = [];
  @State opsModelsLoading: boolean = false;
  @State opsModelsError: string = '';
  @State opsReasoningEfforts: string[] = DEFAULT_REASONING_EFFORTS.slice();
  @State opsRewindRowId: number = -1;
  @State opsRewindPreview: string = '';
  @State opsConfirmRewind: boolean = false;
  @State opsExportText: string = '';
  // M12 斜杠命令补全（目录来自 WS commands.catalog；过滤为本地纯函数）
  @State slashCatalog: SlashCommand[] = [];

  private scroller: Scroller = new Scroller();
  private listener: ChatStoreListener | null = null;
  private opsSeq: number = 0;
  private lastItemCount: number = 0;
  private lastTailId: string = '';
  private draftTimer: number = -1;
  private uploadSeq: number = 0;
  private copyTimer: number = -1;
  private avRecorder: media.AVRecorder | null = null;
  private recordFilePath: string = '';
  private recordFd: number = -1;
  private recordTimer: number = -1;
  private recordStartedAt: number = 0;
  private recordSeq: number = 0;
  private avPlayer: media.AVPlayer | null = null;
  private speakFd: number = -1;
  private speakPath: string = '';
  private speakSeq: number = 0;
  private slashBusy: boolean = false;
  private slashSeq: number = 0;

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
      },
      onSlashCatalog: (): void => {
        this.slashCatalog = chatStore.getSlashCatalog();
      }
    };
    this.listener = listener;
    chatStore.addListener(listener);
    this.slashCatalog = chatStore.getSlashCatalog();
    chatStore.attachSession(this.hostId, this.sessionId, this.initialTitle);
    this.loadDraft();
  }

  aboutToDisappear(): void {
    this.cancelVoiceForLeave();
    this.opsSeq++;
    this.slashSeq++;
    this.slashBusy = false;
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

  // ---------- 语音输入（M10：录音 → 转写 → 回填）----------

  onSessionPropChanged(): void {
    this.cancelVoiceForLeave();
    this.voiceError = '';
    this.slashSeq++;
    this.slashBusy = false;
    this.resetOpsForSessionChange();
  }

  onAppForegroundChanged(): void {
    if (!this.appForeground) {
      this.cancelVoiceForLeave();
    }
  }

  /** 离页 / 切后台 / 切会话：停止并释放录音与播放，丢弃未完成的转写结果。 */
  private cancelVoiceForLeave(): void {
    this.recordSeq++;
    this.speakSeq++;
    this.clearRecordTimer();
    const wasRecording: boolean = this.recordPhase === REC_PHASE_RECORDING;
    this.recordPhase = REC_PHASE_IDLE;
    this.recordElapsedMs = 0;
    const rec: media.AVRecorder | null = this.avRecorder;
    const recFd: number = this.recordFd;
    const recPath: string = this.recordFilePath;
    this.avRecorder = null;
    this.recordFd = -1;
    this.recordFilePath = '';
    if (rec !== null) {
      this.disposeRecorder(rec, wasRecording, recFd, recPath, true);
    } else {
      this.closeAndRemove(recFd, recPath);
    }
    this.stopSpeaking();
  }

  private closeAndRemove(fd: number, path: string): void {
    if (fd >= 0) {
      try {
        fileIo.closeSync(fd);
      } catch (err) {
        // 已关闭
      }
    }
    if (path.length > 0) {
      try {
        fileIo.unlinkSync(path);
      } catch (err) {
        // 已删除
      }
    }
  }

  private async disposeRecorder(rec: media.AVRecorder, wasStarted: boolean, fd: number, path: string,
    removeFile: boolean): Promise<void> {
    if (wasStarted) {
      try {
        await rec.stop();
      } catch (err) {
        // 录音器可能已停止/出错
      }
    }
    try {
      await rec.release();
    } catch (err) {
      // 已释放
    }
    if (fd >= 0) {
      try {
        fileIo.closeSync(fd);
      } catch (err) {
        // 已关闭
      }
    }
    if (removeFile && path.length > 0) {
      try {
        fileIo.unlinkSync(path);
      } catch (err) {
        // 已删除
      }
    }
  }

  private clearRecordTimer(): void {
    if (this.recordTimer !== -1) {
      clearInterval(this.recordTimer);
      this.recordTimer = -1;
    }
  }

  private startRecordTimer(): void {
    this.clearRecordTimer();
    this.recordTimer = setInterval((): void => {
      if (this.recordPhase !== REC_PHASE_RECORDING) {
        return;
      }
      const elapsed: number = Date.now() - this.recordStartedAt;
      this.recordElapsedMs = clampElapsed(elapsed, RECORD_MAX_MS);
      if (shouldAutoStop(elapsed, RECORD_MAX_MS)) {
        this.stopRecording(true);
      }
    }, 200);
  }

  private onRecorderError(err: BusinessError): void {
    if (this.recordPhase !== REC_PHASE_RECORDING) {
      return;
    }
    this.clearRecordTimer();
    this.recordSeq++;
    const rec: media.AVRecorder | null = this.avRecorder;
    const fd: number = this.recordFd;
    const path: string = this.recordFilePath;
    this.avRecorder = null;
    this.recordFd = -1;
    this.recordFilePath = '';
    this.recordPhase = REC_PHASE_IDLE;
    this.recordElapsedMs = 0;
    this.voiceError = '录音出错：' + (err.message !== undefined ? err.message : '未知错误');
    if (rec !== null) {
      this.disposeRecorder(rec, false, fd, path, true);
    } else {
      this.closeAndRemove(fd, path);
    }
  }

  private async toggleRecord(): Promise<void> {
    if (this.recordPhase === REC_PHASE_RECORDING) {
      await this.stopRecording(true);
      return;
    }
    if (this.recordPhase !== REC_PHASE_IDLE) {
      return;
    }
    await this.startRecording();
  }

  private async startRecording(): Promise<void> {
    if (this.recordPhase !== REC_PHASE_IDLE) {
      return;
    }
    this.voiceError = '';
    if (!this.canType()) {
      return;
    }
    const hostCtx: common.Context | undefined = this.getUIContext().getHostContext();
    if (hostCtx === undefined) {
      this.voiceError = VOICE_CONFIG_ERROR;
      return;
    }
    const ctx: common.UIAbilityContext = hostCtx as common.UIAbilityContext;
    const seq: number = ++this.recordSeq;
    this.recordPhase = REC_PHASE_REQUESTING;
    try {
      const atManager = abilityAccessCtrl.createAtManager();
      const perms: Array<Permissions> = ['ohos.permission.MICROPHONE'];
      const result = await atManager.requestPermissionsFromUser(ctx, perms);
      if (seq !== this.recordSeq || this.recordPhase !== REC_PHASE_REQUESTING) {
        return;
      }
      const granted: boolean = result.authResults.length > 0 && result.authResults[0] === 0;
      if (!granted) {
        this.recordPhase = REC_PHASE_IDLE;
        this.voiceError = MIC_PERMISSION_DENIED;
        return;
      }
    } catch (err) {
      if (seq !== this.recordSeq) {
        return;
      }
      this.recordPhase = REC_PHASE_IDLE;
      this.voiceError = MIC_PERMISSION_ERROR;
      return;
    }
    try {
      const path: string = ctx.cacheDir + '/' + audioCacheName('rec', Date.now(), RECORD_MIME);
      const file: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
      this.recordFd = file.fd;
      this.recordFilePath = path;
      const rec: media.AVRecorder = await media.createAVRecorder();
      this.avRecorder = rec;
      rec.on('error', (err: BusinessError): void => {
        this.onRecorderError(err);
      });
      const config: media.AVRecorderConfig = {
        audioSourceType: media.AudioSourceType.AUDIO_SOURCE_TYPE_MIC,
        profile: {
          audioBitrate: 64000,
          audioChannels: 1,
          audioCodec: media.CodecMimeType.AUDIO_AAC,
          audioSampleRate: 16000,
          fileFormat: media.ContainerFormatType.CFT_MPEG_4A
        },
        url: 'fd://' + file.fd.toString()
      };
      await rec.prepare(config);
      if (seq !== this.recordSeq) {
        // 离页/切后台已在 cancelVoiceForLeave 中接管释放
        return;
      }
      await rec.start();
      if (seq !== this.recordSeq) {
        return;
      }
      this.recordPhase = REC_PHASE_RECORDING;
      this.recordStartedAt = Date.now();
      this.recordElapsedMs = 0;
      this.startRecordTimer();
    } catch (err) {
      if (seq !== this.recordSeq) {
        return;
      }
      this.recordPhase = REC_PHASE_IDLE;
      this.recordElapsedMs = 0;
      this.voiceError = RECORD_START_FAILED;
      const rec2: media.AVRecorder | null = this.avRecorder;
      const fd2: number = this.recordFd;
      const path2: string = this.recordFilePath;
      this.avRecorder = null;
      this.recordFd = -1;
      this.recordFilePath = '';
      if (rec2 !== null) {
        this.disposeRecorder(rec2, false, fd2, path2, true);
      } else {
        this.closeAndRemove(fd2, path2);
      }
    }
  }

  private async stopRecording(transcribe: boolean): Promise<void> {
    if (this.recordPhase !== REC_PHASE_RECORDING) {
      return;
    }
    const seq: number = this.recordSeq;
    this.recordPhase = REC_PHASE_STOPPING;
    this.clearRecordTimer();
    const elapsed: number = clampElapsed(Date.now() - this.recordStartedAt, RECORD_MAX_MS);
    this.recordElapsedMs = elapsed;
    const rec: media.AVRecorder | null = this.avRecorder;
    const fd: number = this.recordFd;
    const path: string = this.recordFilePath;
    this.avRecorder = null;
    this.recordFd = -1;
    this.recordFilePath = '';
    let stopOk: boolean = true;
    if (rec !== null) {
      try {
        await rec.stop();
      } catch (err) {
        stopOk = false;
      }
      try {
        await rec.release();
      } catch (err) {
        // 已释放
      }
    }
    if (fd >= 0) {
      try {
        fileIo.closeSync(fd);
      } catch (err) {
        // 已关闭
      }
    }
    if (seq !== this.recordSeq) {
      this.removeFile(path);
      return;
    }
    if (!transcribe) {
      this.recordPhase = REC_PHASE_IDLE;
      this.removeFile(path);
      return;
    }
    if (!stopOk) {
      this.recordPhase = REC_PHASE_IDLE;
      this.voiceError = RECORD_STOP_FAILED;
      this.removeFile(path);
      return;
    }
    const shortError: string = recordTooShortError(elapsed);
    if (shortError.length > 0) {
      this.recordPhase = REC_PHASE_IDLE;
      this.voiceError = shortError;
      this.removeFile(path);
      return;
    }
    this.recordPhase = REC_PHASE_TRANSCRIBING;
    await this.transcribeRecording(path, seq);
  }

  private removeFile(path: string): void {
    if (path.length === 0) {
      return;
    }
    try {
      fileIo.unlinkSync(path);
    } catch (err) {
      // 已删除
    }
  }

  private async transcribeRecording(path: string, seq: number): Promise<void> {
    try {
      let size: number = 0;
      try {
        const st: fileIo.Stat = fileIo.statSync(path);
        size = st.size;
      } catch (err) {
        this.voiceError = RECORD_STOP_FAILED;
        return;
      }
      const sizeError: string = validateAudioBytes(size, RECORD_MAX_BYTES);
      if (sizeError.length > 0) {
        this.voiceError = sizeError;
        return;
      }
      const bytes: ArrayBuffer = new ArrayBuffer(size);
      const rf: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      try {
        fileIo.readSync(rf.fd, bytes);
      } finally {
        fileIo.closeSync(rf);
      }
      const helper: util.Base64Helper = new util.Base64Helper();
      const base64: string = helper.encodeToStringSync(new Uint8Array(bytes));
      const dataUrl: string = buildDataUrl(base64, RECORD_MIME);
      const checked = parseAudioDataUrl(dataUrl, TRANSCRIBE_DATA_URL_MAX);
      if (!checked.ok) {
        this.voiceError = '录音数据无效：' + checked.error;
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
        this.voiceError = VOICE_NO_HOST_ERROR;
        return;
      }
      const cookie: string = await Prefs.getCookieAsync(host.id);
      if (cookie.length === 0) {
        this.voiceError = VOICE_NOT_LOGGED_IN;
        return;
      }
      const profile: string = host.profile.trim().length > 0 ? host.profile.trim() : 'default';
      const res: HubResponse = await HubHttp.send({
        origin: host.url,
        method: http.RequestMethod.POST,
        path: '/api/audio/transcribe',
        profile: profile,
        includeProfile: true,
        cookie: cookie,
        jsonBody: buildTranscribeBody(dataUrl, RECORD_MIME),
        connectTimeoutMs: 10000,
        readTimeoutMs: 120000,
        maxLimit: 2 * 1024 * 1024
      });
      if (seq !== this.recordSeq) {
        return;
      }
      if (!res.reached) {
        this.voiceError = describeNetworkError(res);
        return;
      }
      const result = parseTranscribeResponse(res.status, res.body);
      if (!result.ok) {
        this.voiceError = result.error;
        return;
      }
      if (result.transcript.length === 0) {
        this.voiceError = TRANSCRIBE_EMPTY_ERROR;
        return;
      }
      const nextText: string = appendTranscript(this.inputText, result.transcript);
      this.inputText = nextText;
      this.scheduleDraftSave(nextText);
    } catch (err) {
      if (seq !== this.recordSeq) {
        return;
      }
      const e: BusinessError = err as BusinessError;
      this.voiceError = '读取录音失败：' + (e.message !== undefined ? e.message : '未知错误');
    } finally {
      this.removeFile(path);
      if (seq === this.recordSeq) {
        this.recordPhase = REC_PHASE_IDLE;
        this.recordElapsedMs = 0;
      }
    }
  }

  // ---------- 助手消息朗读（M10：TTS）----------

  private speakButtonText(msg: ChatMessage): string {
    if (this.speakingMsgId !== msg.id) {
      return '朗读';
    }
    return this.speakingLoading ? '合成中…' : '停止';
  }

  private async toggleSpeak(msg: ChatMessage): Promise<void> {
    if (this.speakingMsgId === msg.id) {
      this.stopSpeaking();
      return;
    }
    this.stopSpeaking();
    const text: string = cleanTtsText(msg.text);
    if (text.length === 0) {
      this.voiceError = TTS_EMPTY_ERROR;
      return;
    }
    this.voiceError = '';
    const seq: number = ++this.speakSeq;
    this.speakingMsgId = msg.id;
    this.speakingLoading = true;
    const hostCtx: common.Context | undefined = this.getUIContext().getHostContext();
    if (hostCtx === undefined) {
      this.failSpeaking(seq, VOICE_CONFIG_ERROR);
      return;
    }
    const ctx: common.UIAbilityContext = hostCtx as common.UIAbilityContext;
    try {
      const hosts: HostEntry[] = await Prefs.loadHosts();
      let host: HostEntry | undefined = undefined;
      for (let i = 0; i < hosts.length; i++) {
        if (hosts[i].id === this.hostId) {
          host = hosts[i];
          break;
        }
      }
      if (seq !== this.speakSeq) {
        return;
      }
      if (host === undefined) {
        this.failSpeaking(seq, VOICE_NO_HOST_ERROR);
        return;
      }
      const cookie: string = await Prefs.getCookieAsync(host.id);
      if (seq !== this.speakSeq) {
        return;
      }
      if (cookie.length === 0) {
        this.failSpeaking(seq, VOICE_NOT_LOGGED_IN);
        return;
      }
      const profile: string = host.profile.trim().length > 0 ? host.profile.trim() : 'default';
      const res: HubResponse = await HubHttp.send({
        origin: host.url,
        method: http.RequestMethod.POST,
        path: '/api/audio/speak',
        profile: profile,
        includeProfile: true,
        cookie: cookie,
        jsonBody: buildSpeakBody(msg.text),
        connectTimeoutMs: 10000,
        readTimeoutMs: 120000,
        maxLimit: 8 * 1024 * 1024
      });
      if (seq !== this.speakSeq) {
        return;
      }
      if (!res.reached) {
        this.failSpeaking(seq, describeNetworkError(res));
        return;
      }
      const parsed = parseSpeakResponse(res.status, res.body);
      if (!parsed.ok) {
        this.failSpeaking(seq, parsed.error);
        return;
      }
      const decoded = parseAudioDataUrl(parsed.dataUrl, TTS_DATA_URL_MAX);
      if (!decoded.ok) {
        this.failSpeaking(seq, '语音数据无效：' + decoded.error);
        return;
      }
      const helper: util.Base64Helper = new util.Base64Helper();
      const bytes: Uint8Array = helper.decodeSync(decoded.base64);
      if (seq !== this.speakSeq) {
        return;
      }
      const path: string = ctx.cacheDir + '/' + audioCacheName('tts', Date.now(), parsed.mime);
      const buf: ArrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
      const wf: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
      try {
        fileIo.writeSync(wf.fd, buf);
      } catch (err) {
        this.closeAndRemove(wf.fd, path);
        this.failSpeaking(seq, TTS_PLAY_ERROR);
        return;
      }
      this.speakFd = wf.fd;
      this.speakPath = path;
      const player: media.AVPlayer = await media.createAVPlayer();
      if (seq !== this.speakSeq) {
        this.disposePlayer(player, wf.fd, path);
        return;
      }
      this.avPlayer = player;
      player.on('error', (err: BusinessError): void => {
        this.onPlayerError(seq);
      });
      player.on('stateChange', (state: media.AVPlayerState): void => {
        this.onPlayerState(state, seq);
      });
      player.url = 'fd://' + wf.fd.toString();
    } catch (err) {
      if (seq !== this.speakSeq) {
        return;
      }
      const e: BusinessError = err as BusinessError;
      this.failSpeaking(seq, '朗读失败' + (e.message !== undefined ? '：' + e.message : ''));
    }
  }

  private onPlayerState(state: media.AVPlayerState, seq: number): void {
    if (seq !== this.speakSeq) {
      return;
    }
    const player: media.AVPlayer | null = this.avPlayer;
    if (player === null) {
      return;
    }
    if (state === 'initialized') {
      player.prepare().catch((err: BusinessError): void => {
        this.onPlayerError(seq);
      });
    } else if (state === 'prepared') {
      this.speakingLoading = false;
      player.play().catch((err: BusinessError): void => {
        this.onPlayerError(seq);
      });
    } else if (state === 'completed') {
      this.finishSpeaking(seq);
    }
  }

  private onPlayerError(seq: number): void {
    if (seq !== this.speakSeq) {
      return;
    }
    this.failSpeaking(seq, TTS_PLAY_ERROR);
  }

  private failSpeaking(seq: number, message: string): void {
    if (seq !== this.speakSeq) {
      return;
    }
    this.speakSeq++;
    const player: media.AVPlayer | null = this.avPlayer;
    const fd: number = this.speakFd;
    const path: string = this.speakPath;
    this.avPlayer = null;
    this.speakFd = -1;
    this.speakPath = '';
    this.speakingMsgId = '';
    this.speakingLoading = false;
    if (player !== null) {
      this.disposePlayer(player, fd, path);
    } else {
      this.closeAndRemove(fd, path);
    }
    this.voiceError = message;
  }

  private finishSpeaking(seq: number): void {
    if (seq !== this.speakSeq) {
      return;
    }
    this.speakSeq++;
    const player: media.AVPlayer | null = this.avPlayer;
    const fd: number = this.speakFd;
    const path: string = this.speakPath;
    this.avPlayer = null;
    this.speakFd = -1;
    this.speakPath = '';
    this.speakingMsgId = '';
    this.speakingLoading = false;
    if (player !== null) {
      this.disposePlayer(player, fd, path);
    } else {
      this.closeAndRemove(fd, path);
    }
  }

  private stopSpeaking(): void {
    this.speakSeq++;
    const player: media.AVPlayer | null = this.avPlayer;
    const fd: number = this.speakFd;
    const path: string = this.speakPath;
    this.avPlayer = null;
    this.speakFd = -1;
    this.speakPath = '';
    this.speakingMsgId = '';
    this.speakingLoading = false;
    if (player !== null) {
      this.disposePlayer(player, fd, path);
    } else {
      this.closeAndRemove(fd, path);
    }
  }

  private async disposePlayer(player: media.AVPlayer, fd: number, path: string): Promise<void> {
    try {
      await player.release();
    } catch (err) {
      // 已释放
    }
    this.closeAndRemove(fd, path);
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
    if (atts.length === 0 && isSlashCommandText(text)) {
      this.handleSlashSend(text.trim());
      return;
    }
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

  /** M12：斜杠命令发送（/new /stop /compress /compact 本地或 command.dispatch；失败保留输入）。 */
  private handleSlashSend(raw: string): void {
    if (this.slashBusy) {
      return;
    }
    this.slashBusy = true;
    this.cancelDraftTimer();
    this.saveDraftNow(raw);
    const seq: number = this.slashSeq;
    chatStore.runSlash(raw).then((outcome: SlashOutcome): void => {
      if (seq !== this.slashSeq) {
        return;
      }
      this.slashBusy = false;
      if (outcome.kind === SLASH_OUTCOME_OPEN) {
        this.clearSlashInput(raw, true);
        if (outcome.sessionId.length > 0) {
          this.onOpenSession(outcome.sessionId, outcome.title.length > 0 ? outcome.title : '新会话');
        }
        return;
      }
      if (outcome.kind === SLASH_OUTCOME_PREFILL) {
        if (this.inputText.trim() === raw) {
          this.inputText = outcome.text;
          this.saveDraftNow(outcome.text);
        }
        return;
      }
      if (outcome.kind === SLASH_OUTCOME_FALLBACK) {
        // 未知/不支持：回退普通发送；其失败走现有发件箱失败路径
        if (this.canSend() && chatStore.sendPrompt(raw, [])) {
          if (this.inputText.trim() === raw) {
            this.inputText = '';
          }
        }
        return;
      }
      if (outcome.kind === SLASH_OUTCOME_SENT) {
        // 嵌套 send/skill 已进入现有发送流程：草稿由 WS 回执清除
        if (this.inputText.trim() === raw) {
          this.inputText = '';
        }
        return;
      }
      if (outcome.kind === SLASH_OUTCOME_HANDLED) {
        this.clearSlashInput(raw, true);
        return;
      }
      // error / keep：输入与草稿保留；错误已由 ChatStore 写入 state.errorText
    }).catch((): void => {
      if (seq === this.slashSeq) {
        this.slashBusy = false;
      }
    });
  }

  private clearSlashInput(raw: string, clearDraft: boolean): void {
    if (this.inputText.trim() !== raw) {
      return;
    }
    this.inputText = '';
    if (clearDraft) {
      this.saveDraftNow('');
    }
  }

  private slashRows(): SlashCommand[] {
    return filterSlashCommands(this.slashCatalog, this.inputText);
  }

  private pickSlash(name: string): void {
    const next: string = normalizeSlashName(name) + ' ';
    this.inputText = next;
    this.cancelDraftTimer();
    this.saveDraftNow(next);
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

  // ---------- M11：会话操作面板（顶栏菜单） ----------

  private resetOpsForSessionChange(): void {
    this.opsSeq++;
    this.opsOpen = false;
    this.opsPane = OPS_PANE_MAIN;
    this.opsBusy = false;
    this.opsMessage = '';
    this.opsError = false;
    this.opsModelsLoading = false;
    this.opsModelsError = '';
    this.opsRewindRowId = -1;
    this.opsRewindPreview = '';
    this.opsConfirmRewind = false;
    this.opsExportText = '';
  }

  private opsPaneTitle(): string {
    if (this.opsPane === OPS_PANE_MODEL) {
      return '切换模型';
    }
    if (this.opsPane === OPS_PANE_REASONING) {
      return '思考强度';
    }
    if (this.opsPane === OPS_PANE_REWIND) {
      return '回退';
    }
    if (this.opsPane === OPS_PANE_EXPORT) {
      return '导出文本';
    }
    return '主菜单';
  }

  private sessionMetaLine(): string {
    const model: string = this.state.model.length > 0 ? this.state.model : '未知';
    return '当前模型：' + model + ' · 思考强度：' + reasoningEffortLabel(this.state.reasoningEffort);
  }

  private opsRewindCandidates(): RewindCandidate[] {
    return rewindCandidates(this.state.messages);
  }

  private openSessionOps(): void {
    this.opsOpen = !this.opsOpen;
    if (this.opsOpen) {
      this.opsPane = OPS_PANE_MAIN;
      this.opsConfirmRewind = false;
    }
  }

  private closeSessionOps(): void {
    if (this.opsBusy) {
      return;
    }
    this.opsOpen = false;
    this.opsPane = OPS_PANE_MAIN;
    this.opsConfirmRewind = false;
  }

  private openRewindPane(): void {
    this.opsPane = OPS_PANE_REWIND;
    this.opsMessage = '';
    this.opsError = false;
    this.opsConfirmRewind = false;
    this.opsRewindRowId = -1;
    this.opsRewindPreview = '';
  }

  private askRewindMessage(msg: ChatMessage): void {
    if (!(msg.rowId > 0)) {
      return;
    }
    this.opsOpen = true;
    this.opsPane = OPS_PANE_REWIND;
    this.opsMessage = '';
    this.opsError = false;
    if (this.isBusy()) {
      this.opsError = true;
      this.opsMessage = '正在生成中，先停止再回退';
      this.opsConfirmRewind = false;
      this.opsRewindRowId = -1;
      this.opsRewindPreview = '';
      return;
    }
    this.opsRewindRowId = msg.rowId;
    this.opsRewindPreview = rewindPreview(msg.text);
    this.opsConfirmRewind = true;
  }

  private openModelPane(): void {
    this.opsPane = OPS_PANE_MODEL;
    this.opsMessage = '';
    this.opsError = false;
    if (this.opsModels.length === 0 && !this.opsModelsLoading) {
      this.loadModelOptions();
    }
  }

  private openReasoningPane(): void {
    this.opsPane = OPS_PANE_REASONING;
    this.opsMessage = '';
    this.opsError = false;
  }

  private openExportPane(): void {
    this.opsExportText = buildExportText(this.titleText(), this.state.messages);
    this.opsPane = OPS_PANE_EXPORT;
    this.opsMessage = '';
    this.opsError = false;
  }

  private async loadModelOptions(): Promise<void> {
    const seq: number = this.opsSeq;
    this.opsModelsLoading = true;
    this.opsModelsError = '';
    const res: ModelOptionsResult = await chatStore.fetchModelOptions();
    if (seq !== this.opsSeq) {
      return;
    }
    this.opsModelsLoading = false;
    if (!res.ok) {
      this.opsModelsError = res.error.length > 0 ? res.error : '读取模型列表失败';
      return;
    }
    this.opsModels = res.options;
    if (res.reasoningEfforts.length > 0) {
      this.opsReasoningEfforts = res.reasoningEfforts;
    }
  }

  private async doCompress(): Promise<void> {
    if (this.opsBusy) {
      return;
    }
    const seq: number = this.opsSeq;
    this.opsBusy = true;
    this.opsMessage = '';
    this.opsError = false;
    const outcome: MutateOutcome = await chatStore.compressContext(this.opsFocus);
    if (seq !== this.opsSeq) {
      return;
    }
    this.opsBusy = false;
    this.opsError = !outcome.ok;
    this.opsMessage = outcome.message;
    if (outcome.ok) {
      this.opsFocus = '';
    }
  }

  private async doBranch(): Promise<void> {
    if (this.opsBusy) {
      return;
    }
    const seq: number = this.opsSeq;
    this.opsBusy = true;
    this.opsMessage = '';
    this.opsError = false;
    const outcome: MutateOutcome = await chatStore.branchSession();
    if (seq !== this.opsSeq) {
      return;
    }
    this.opsBusy = false;
    if (!outcome.ok) {
      this.opsError = true;
      this.opsMessage = outcome.message;
      return;
    }
    this.opsOpen = false;
    this.opsPane = OPS_PANE_MAIN;
    this.onOpenSession(outcome.sessionId, '新会话');
  }

  private async doRewind(): Promise<void> {
    if (this.opsBusy || this.opsRewindRowId <= 0) {
      return;
    }
    const seq: number = this.opsSeq;
    const rowId: number = this.opsRewindRowId;
    this.opsBusy = true;
    this.opsMessage = '';
    this.opsError = false;
    const outcome: MutateOutcome = await chatStore.rewindTo(rowId);
    if (seq !== this.opsSeq) {
      return;
    }
    this.opsBusy = false;
    this.opsError = !outcome.ok;
    this.opsMessage = outcome.message;
    if (outcome.ok) {
      this.opsConfirmRewind = false;
      this.opsRewindRowId = -1;
      this.opsRewindPreview = '';
      this.opsPane = OPS_PANE_MAIN;
    }
  }

  private async doSetModel(option: ModelOption): Promise<void> {
    if (this.opsBusy) {
      return;
    }
    const seq: number = this.opsSeq;
    this.opsBusy = true;
    this.opsMessage = '';
    this.opsError = false;
    const outcome: MutateOutcome = await chatStore.setSessionModel(option.model, option.provider);
    if (seq !== this.opsSeq) {
      return;
    }
    this.opsBusy = false;
    this.opsError = !outcome.ok;
    this.opsMessage = outcome.message;
  }

  private async doSetReasoning(effort: string): Promise<void> {
    if (this.opsBusy) {
      return;
    }
    const seq: number = this.opsSeq;
    this.opsBusy = true;
    this.opsMessage = '';
    this.opsError = false;
    const outcome: MutateOutcome = await chatStore.setSessionReasoning(effort);
    if (seq !== this.opsSeq) {
      return;
    }
    this.opsBusy = false;
    this.opsError = !outcome.ok;
    this.opsMessage = outcome.message;
  }

  private copyExportText(): void {
    const text: string = this.opsExportText;
    if (text.length === 0) {
      this.opsError = true;
      this.opsMessage = '没有可导出的文本';
      return;
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
      pasteboard.getSystemPasteboard().setData(data).then((): void => {
        this.opsError = false;
        this.opsMessage = '已复制导出文本（' + exportCharCount(text).toString() + ' 字）';
      }).catch((): void => {
        this.opsError = true;
        this.opsMessage = '复制失败，请检查系统剪贴板权限';
      });
    } catch (err) {
      this.opsError = true;
      this.opsMessage = '复制失败，请检查系统剪贴板权限';
    }
  }

  private async shareExportText(): Promise<void> {
    const text: string = this.opsExportText;
    if (text.length === 0) {
      this.opsError = true;
      this.opsMessage = '没有可导出的文本';
      return;
    }
    try {
      const hostCtx: common.Context | undefined = this.getUIContext().getHostContext();
      if (hostCtx === undefined) {
        this.opsError = true;
        this.opsMessage = '无法获取应用上下文，请改用「复制全文」';
        return;
      }
      const ctx: common.UIAbilityContext = hostCtx as common.UIAbilityContext;
      const data: systemShare.SharedData = new systemShare.SharedData({
        utd: 'general.plain-text',
        content: text
      });
      const controller: systemShare.ShareController = new systemShare.ShareController(data);
      const options: systemShare.ShareControllerOptions = {
        previewMode: systemShare.SharePreviewMode.DEFAULT,
        selectionMode: systemShare.SelectionMode.SINGLE
      };
      await controller.show(ctx, options);
      this.opsError = false;
      this.opsMessage = '已打开系统分享面板';
    } catch (err) {
      this.opsError = true;
      this.opsMessage = '打开分享面板失败，请改用「复制全文」';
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
      this.confirmRetryId + '|' + this.confirmDropId + '|' + this.retryBusyId + '|' +
      this.speakingMsgId + '|' + (this.speakingLoading ? '1' : '0');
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

      Button('会话操作')
        .height(32)
        .fontSize(11)
        .fontColor(this.opsOpen ? this.t().onPrimary : this.t().signal)
        .backgroundColor(this.opsOpen ? this.t().signal : this.t().tint)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.openSessionOps();
        })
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
      });
  }

  @Builder
  rewindButton(msg: ChatMessage, light: boolean) {
    Text('回退')
      .fontSize(11)
      .fontColor(light ? this.t().onPrimary : this.t().signal)
      .backgroundColor(light ? 'rgba(255,255,255,0.18)' : this.t().tint)
      .padding({ left: 8, right: 8, top: 3, bottom: 3 })
      .borderRadius(RADIUS.pill)
      .onClick(() => {
        this.askRewindMessage(msg);
      });
  }

  @Builder
  speakButton(msg: ChatMessage) {
    Text(this.speakButtonText(msg))
      .fontSize(11)
      .fontColor(this.speakingMsgId === msg.id ? this.t().onPrimary : this.t().signal)
      .backgroundColor(this.speakingMsgId === msg.id ? this.t().signal : this.t().tint)
      .padding({ left: 8, right: 8, top: 3, bottom: 3 })
      .borderRadius(RADIUS.pill)
      .onClick(() => {
        this.toggleSpeak(msg);
      });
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
          Row({ space: 6 }) {
            if (hasCopyableText(msg)) {
              this.copyButton(msg, true)
            }
            if (msg.rowId > 0 && !this.isBusy()) {
              this.rewindButton(msg, true)
            }
          }
          .width('100%')
          .justifyContent(FlexAlign.End)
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
            Row({ space: 6 }) {
              if (cleanTtsText(msg.text).length > 0) {
                this.speakButton(msg)
              }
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
  voiceBar() {
    if (recordingStatusLabel(this.recordPhase, this.recordElapsedMs).length > 0 || this.voiceError.length > 0) {
      Column({ space: 4 }) {
        if (recordingStatusLabel(this.recordPhase, this.recordElapsedMs).length > 0) {
          Row({ space: 6 }) {
            if (this.recordPhase !== REC_PHASE_STOPPING) {
              LoadingProgress()
                .width(14)
                .height(14)
                .color(this.recordPhase === REC_PHASE_RECORDING ? this.t().danger : this.t().signal)
            }
            Text(recordingStatusLabel(this.recordPhase, this.recordElapsedMs))
              .fontSize(11)
              .fontColor(this.recordPhase === REC_PHASE_RECORDING ? this.t().danger : this.t().muted)
              .layoutWeight(1)
            if (this.recordPhase === REC_PHASE_RECORDING) {
              Text('最长 1 分钟，点「停止」后转写')
                .fontSize(10)
                .fontColor(this.t().muted)
            }
          }
          .width('100%')
        }
        if (this.voiceError.length > 0) {
          Row({ space: SPACING.s2 }) {
            Text(this.voiceError)
              .fontSize(11)
              .fontColor(this.t().danger)
              .layoutWeight(1)
              .maxLines(3)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
            Text('关闭')
              .fontSize(11)
              .fontColor(this.t().signal)
              .onClick(() => {
                this.voiceError = '';
              })
          }
          .width('100%')
        }
      }
      .width('100%')
      .margin({ bottom: 6 })
    }
  }

  @Builder
  inputBar() {
    Column() {
      this.attachmentBar()
      this.voiceBar()
      if (this.slashRows().length > 0) {
        Scroll() {
          Column() {
            ForEach(this.slashRows(), (item: SlashCommand) => {
              Row({ space: SPACING.s2 }) {
                Text(item.name)
                  .fontSize(13)
                  .fontWeight(FontWeight.Bold)
                  .fontColor(this.t().ink)
                if (item.desc.length > 0) {
                  Text(item.desc)
                    .fontSize(11)
                    .fontColor(this.t().muted)
                    .layoutWeight(1)
                    .maxLines(1)
                    .textOverflow({ overflow: TextOverflow.Ellipsis })
                } else {
                  Blank()
                }
              }
              .width('100%')
              .padding({ left: SPACING.s2, right: SPACING.s2, top: 8, bottom: 8 })
              .onClick(() => {
                this.pickSlash(item.name);
              })
            }, (item: SlashCommand) => item.name)
          }
          .width('100%')
        }
        .width('100%')
        .constraintSize({ maxHeight: 200 })
        .scrollBar(BarState.Off)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.control)
        .border({ width: 1, color: this.t().line })
        .margin({ bottom: SPACING.s2 })
      }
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

        Button(micButtonLabel(this.recordPhase))
          .height(44)
          .width(48)
          .padding({ left: 2, right: 2 })
          .fontSize(this.recordPhase === REC_PHASE_IDLE ? 16 : 12)
          .fontColor(this.recordPhase === REC_PHASE_RECORDING ? this.t().onPrimary : this.t().signal)
          .backgroundColor(this.recordPhase === REC_PHASE_RECORDING ? this.t().danger : this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(this.canType() && micButtonEnabled(this.recordPhase))
          .opacity(this.canType() && micButtonEnabled(this.recordPhase) ? 1 : 0.45)
          .onClick(() => {
            this.toggleRecord();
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

  @Builder
  sessionOpsPanel() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Text('会话操作')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
        Text(this.opsPaneTitle())
          .fontSize(11)
          .fontColor(this.t().muted)
          .layoutWeight(1)
        if (this.opsPane !== OPS_PANE_MAIN) {
          Button('返回')
            .height(30)
            .fontSize(12)
            .fontColor(this.t().ink)
            .backgroundColor(this.t().soft)
            .borderRadius(RADIUS.control)
            .enabled(!this.opsBusy)
            .onClick(() => {
              this.opsPane = OPS_PANE_MAIN;
              this.opsConfirmRewind = false;
              this.opsMessage = '';
            })
        }
        Button('关闭')
          .height(30)
          .fontSize(12)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.opsBusy)
          .onClick(() => {
            this.closeSessionOps();
          })
      }
      .width('100%')

      Text(this.sessionMetaLine())
        .fontSize(11)
        .fontColor(this.t().muted)
        .maxLines(1)
        .textOverflow({ overflow: TextOverflow.Ellipsis })

      if (this.opsMessage.length > 0) {
        Row({ space: 6 }) {
          Text(this.opsMessage)
            .fontSize(12)
            .fontColor(this.opsError ? this.t().danger : this.t().signal)
            .layoutWeight(1)
          Text('知道了')
            .fontSize(11)
            .fontColor(this.t().muted)
            .onClick(() => {
              this.opsMessage = '';
            })
        }
        .width('100%')
        .padding(SPACING.s2)
        .backgroundColor(this.opsError ? this.t().cut : this.t().tint)
        .borderRadius(RADIUS.xs)
      }

      if (this.opsBusy) {
        Row({ space: 6 }) {
          LoadingProgress()
            .width(14)
            .height(14)
            .color(this.t().signal)
          Text('正在执行，请稍候…')
            .fontSize(12)
            .fontColor(this.t().muted)
        }
        .width('100%')
      }

      Scroll() {
        Column({ space: SPACING.s2 }) {
          if (this.opsPane === OPS_PANE_MAIN) {
            this.opsMainPane()
          } else if (this.opsPane === OPS_PANE_MODEL) {
            this.opsModelPane()
          } else if (this.opsPane === OPS_PANE_REASONING) {
            this.opsReasoningPane()
          } else if (this.opsPane === OPS_PANE_REWIND) {
            this.opsRewindPane()
          } else {
            this.opsExportPane()
          }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
      }
      .width('100%')
      .constraintSize({ maxHeight: 360 })
      .scrollBar(BarState.Off)
    }
    .width('100%')
    .padding({ left: SPACING.s4, right: SPACING.s4, top: SPACING.s2, bottom: SPACING.s3 })
    .backgroundColor(this.t().paper)
    .border({ width: 1, color: this.t().line })
  }

  @Builder
  opsMainPane() {
    Text('压缩上下文')
      .fontSize(13)
      .fontWeight(FontWeight.Medium)
      .fontColor(this.t().ink)
    Text('把较早的对话压缩成摘要，保留当前工作（最长等待 180 秒）。')
      .fontSize(11)
      .fontColor(this.t().muted)
    Row({ space: SPACING.s2 }) {
      TextInput({ text: this.opsFocus, placeholder: '可选：聚焦主题，例如 付款条款' })
        .layoutWeight(1)
        .height(36)
        .fontSize(12)
        .fontColor(this.t().ink)
        .placeholderColor(this.t().control)
        .backgroundColor(this.t().soft)
        .borderRadius(RADIUS.control)
        .onChange((value: string) => {
          this.opsFocus = value;
        })
      Button(this.opsBusy ? '处理中…' : '压缩')
        .height(36)
        .fontSize(12)
        .fontColor(this.t().onPrimary)
        .backgroundColor(this.t().signal)
        .borderRadius(RADIUS.control)
        .enabled(!this.opsBusy)
        .onClick(() => {
          this.doCompress();
        })
    }
    .width('100%')

    Button('分叉为新会话')
      .width('100%')
      .height(36)
      .fontSize(12)
      .fontColor(this.t().ink)
      .backgroundColor(this.t().soft)
      .borderRadius(RADIUS.control)
      .enabled(!this.opsBusy)
      .onClick(() => {
        this.doBranch();
      })
    Text('基于当前会话新建分支，原会话保持不变。')
      .fontSize(11)
      .fontColor(this.t().muted)

    Button('回退到提问…')
      .width('100%')
      .height(36)
      .fontSize(12)
      .fontColor(this.t().ink)
      .backgroundColor(this.t().soft)
      .borderRadius(RADIUS.control)
      .enabled(!this.opsBusy)
      .onClick(() => {
        this.openRewindPane();
      })
    Text('选择一条用户提问并二次确认；该提问及之后的对话会被删除。')
      .fontSize(11)
      .fontColor(this.t().muted)

    Button('切换模型…')
      .width('100%')
      .height(36)
      .fontSize(12)
      .fontColor(this.t().ink)
      .backgroundColor(this.t().soft)
      .borderRadius(RADIUS.control)
      .enabled(!this.opsBusy)
      .onClick(() => {
        this.openModelPane();
      })

    Button('思考强度…')
      .width('100%')
      .height(36)
      .fontSize(12)
      .fontColor(this.t().ink)
      .backgroundColor(this.t().soft)
      .borderRadius(RADIUS.control)
      .enabled(!this.opsBusy)
      .onClick(() => {
        this.openReasoningPane();
      })

    Button('导出文本…')
      .width('100%')
      .height(36)
      .fontSize(12)
      .fontColor(this.t().ink)
      .backgroundColor(this.t().soft)
      .borderRadius(RADIUS.control)
      .enabled(!this.opsBusy)
      .onClick(() => {
        this.openExportPane();
      })
  }

  @Builder
  opsModelPane() {
    if (this.opsModelsLoading) {
      Row({ space: 6 }) {
        LoadingProgress()
          .width(14)
          .height(14)
          .color(this.t().signal)
        Text('正在读取模型列表…')
          .fontSize(12)
          .fontColor(this.t().muted)
      }
      .width('100%')
    } else if (this.opsModelsError.length > 0) {
      Text(this.opsModelsError)
        .fontSize(12)
        .fontColor(this.t().danger)
      Button('重试')
        .height(34)
        .fontSize(12)
        .fontColor(this.t().signal)
        .backgroundColor(this.t().tint)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.loadModelOptions();
        })
    } else if (this.opsModels.length === 0) {
      Text('没有可用的模型选项')
        .fontSize(12)
        .fontColor(this.t().muted)
      Button('重新读取')
        .height(34)
        .fontSize(12)
        .fontColor(this.t().signal)
        .backgroundColor(this.t().tint)
        .borderRadius(RADIUS.control)
        .onClick(() => {
          this.loadModelOptions();
        })
    } else {
      ForEach(this.opsModels, (opt: ModelOption) => {
        Button(modelOptionDescription(opt) + (this.state.model === opt.model ? '  ✓' : ''))
          .width('100%')
          .height(34)
          .fontSize(12)
          .fontColor(this.state.model === opt.model ? this.t().onPrimary : this.t().ink)
          .backgroundColor(this.state.model === opt.model ? this.t().signal : this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.opsBusy)
          .onClick(() => {
            this.doSetModel(opt);
          })
      }, (opt: ModelOption) => opt.provider + '|' + opt.model)
    }
  }

  @Builder
  opsReasoningPane() {
    Text('只影响当前会话；选择「默认」会清除会话级设置。')
      .fontSize(11)
      .fontColor(this.t().muted)
    ForEach(this.opsReasoningEfforts, (effort: string) => {
      Button(reasoningEffortLabel(effort) + (this.state.reasoningEffort === effort ? '  ✓' : ''))
        .width('100%')
        .height(34)
        .fontSize(12)
        .fontColor(this.state.reasoningEffort === effort ? this.t().onPrimary : this.t().ink)
        .backgroundColor(this.state.reasoningEffort === effort ? this.t().signal : this.t().soft)
        .borderRadius(RADIUS.control)
        .enabled(!this.opsBusy)
        .onClick(() => {
          this.doSetReasoning(effort);
        })
    }, (effort: string) => 'effort-' + effort)
  }

  @Builder
  opsRewindPane() {
    if (this.opsConfirmRewind && this.opsRewindRowId > 0) {
      Text('确认回退')
        .fontSize(13)
        .fontWeight(FontWeight.Medium)
        .fontColor(this.t().danger)
      Text(rewindConfirmText(this.opsRewindPreview))
        .fontSize(12)
        .fontColor(this.t().danger)
        .lineHeight(18)
        .width('100%')
      Row({ space: SPACING.s2 }) {
        Button(this.opsBusy ? '回退中…' : '确认回退')
          .height(36)
          .fontSize(12)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().danger)
          .borderRadius(RADIUS.control)
          .enabled(!this.opsBusy)
          .onClick(() => {
            this.doRewind();
          })
        Button('取消')
          .height(36)
          .fontSize(12)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(!this.opsBusy)
          .onClick(() => {
            this.opsConfirmRewind = false;
            this.opsRewindRowId = -1;
            this.opsRewindPreview = '';
          })
      }
      .width('100%')
    } else {
      Text('选择要回退到的用户提问（服务端 row_id）：')
        .fontSize(11)
        .fontColor(this.t().muted)
      if (this.opsRewindCandidates().length === 0) {
        Text('没有可回退的用户提问（需要服务端 row_id，请先同步会话）')
          .fontSize(12)
          .fontColor(this.t().muted)
      } else {
        ForEach(this.opsRewindCandidates(), (c: RewindCandidate) => {
          Button('回退到：' + (c.preview.length > 0 ? c.preview : '（空文本）') + '  #' + c.rowId.toString())
            .width('100%')
            .height(34)
            .fontSize(12)
            .fontColor(this.t().ink)
            .backgroundColor(this.t().soft)
            .borderRadius(RADIUS.control)
            .enabled(!this.opsBusy)
            .onClick(() => {
              this.opsRewindRowId = c.rowId;
              this.opsRewindPreview = c.preview;
              this.opsConfirmRewind = true;
            })
        }, (c: RewindCandidate) => c.messageId + '|' + c.rowId.toString())
      }
    }
  }

  @Builder
  opsExportPane() {
    if (this.opsExportText.length === 0) {
      Text('暂无可导出的消息')
        .fontSize(12)
        .fontColor(this.t().muted)
    } else {
      Text('纯文本 · 共 ' + exportCharCount(this.opsExportText).toString() + ' 字')
        .fontSize(11)
        .fontColor(this.t().muted)
      Text(this.opsExportText)
        .fontSize(12)
        .fontColor(this.t().ink)
        .lineHeight(18)
        .padding(SPACING.s2)
        .backgroundColor(this.t().soft)
        .borderRadius(RADIUS.xs)
        .width('100%')
        .maxLines(18)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
      Row({ space: SPACING.s2 }) {
        Button('复制全文')
          .height(36)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.copyExportText();
          })
        Button('分享…')
          .height(36)
          .fontSize(12)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().signal)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.shareExportText();
          })
      }
      .width('100%')
    }
  }

  build() {
    Column() {
      this.topBar()
      if (this.opsOpen) {
        this.sessionOpsPanel()
      }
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
