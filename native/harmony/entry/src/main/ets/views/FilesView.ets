import { http } from '@kit.NetworkKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { picker, fileIo } from '@kit.CoreFileKit';
import { HostEntry } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import { apiErrorDetail } from '../state/M5Logic';
import {
  Breadcrumb,
  FileEntry,
  FileListing,
  FileReadResult,
  PREVIEW_BINARY,
  PREVIEW_IMAGE,
  PREVIEW_TEXT,
  PREVIEW_TOO_LARGE,
  buildFileReadPath,
  buildFilesListPath,
  classifyPreview,
  formatFileSize,
  guessMime,
  isTextLike,
  parseDataUrl,
  parseFileListing,
  parseFileRead,
  pathBreadcrumbs,
  parentPath
} from '../state/M6Logic';
import {
  CHUNK_KIND_OK,
  ChunkParse,
  ChunkState,
  TEXT_CHUNK_TOTAL_MAX,
  applyChunkResponse,
  buildReadChunkPath,
  chunkRequestLimit,
  concatChunks,
  copyFailText,
  copyPayload,
  copySuccessText,
  initialChunkState,
  legacyFallbackError,
  parseReadChunkResponse,
  saveFailText,
  saveFileName,
  saveSuccessText,
  shouldUseChunkedText,
  truncationNote
} from '../state/M17Logic';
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

interface FilesHostCtx {
  host: HostEntry;
  cookie: string;
}

/**
 * 文件页（M6 起，M17 增强）：
 * - GET /api/files?path=（profile）目录浏览、面包屑、返回上级
 * - 文本 ≤512KB：GET /api/files/read?path= → data_url base64 解码预览
 * - 文本 >500KB：GET /hub/files/read-chunk?path=&offset=&limit=131072&profile= 循环分块（≤1MB，字节拼接后整体解码）；
 *   404/非 JSON/旧 Hub 回退整文件 ≤2MB
 * - 图片 ≤2MB：data_url 直接显示缩略图；二进制/超大仅提示
 * - 复制内容/路径（pasteboard）、保存文本/图片（DocumentViewPicker.save + fileIo）
 * - 只读远端：不上传/不删除/不改远端文件
 */
@Component
export struct FilesView {
  @Prop hostId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };
  onNeedLogin: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };

  @State loading: boolean = false;
  @State listing: FileListing = { path: '', parent: '', entries: [] };
  @State currentPath: string = '';
  @State errorText: string = '';
  @State expired: boolean = false;
  @State missingHost: boolean = false;
  @State missingCookie: boolean = false;
  @State hostName: string = '';
  @State hostProfile: string = 'default';

  @State previewOpen: boolean = false;
  @State previewLoading: boolean = false;
  @State previewError: string = '';
  @State previewPath: string = '';
  @State previewName: string = '';
  @State previewMime: string = '';
  @State previewKind: string = '';
  @State previewSize: number = 0;
  @State previewText: string = '';
  @State previewDataUrl: string = '';
  @State previewNote: string = '';
  @State previewTruncated: boolean = false;
  @State previewTruncation: string = '';
  @State previewNotice: string = '';
  @State previewChunked: boolean = false;
  @State saving: boolean = false;

  private loadSeq: number = 0;
  private previewSeq: number = 0;
  private noticeTimer: number = -1;

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    this.load('');
  }

  aboutToDisappear(): void {
    if (this.noticeTimer !== -1) {
      clearTimeout(this.noticeTimer);
      this.noticeTimer = -1;
    }
  }

  private showNotice(text: string): void {
    this.previewNotice = text;
    if (this.noticeTimer !== -1) {
      clearTimeout(this.noticeTimer);
    }
    this.noticeTimer = setTimeout((): void => {
      this.noticeTimer = -1;
      this.previewNotice = '';
    }, 4000);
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

  private async hostCtx(): Promise<FilesHostCtx | null> {
    const host: HostEntry | undefined = await this.findHost();
    if (host === undefined) {
      return null;
    }
    const cookie: string = await Prefs.getCookieAsync(host.id);
    if (cookie.length === 0) {
      return null;
    }
    const ctx: FilesHostCtx = { host: host, cookie: cookie };
    return ctx;
  }

  private profileOf(host: HostEntry): string {
    return host.profile.length > 0 ? host.profile : 'default';
  }

  private async load(path: string): Promise<void> {
    const seq: number = ++this.loadSeq;
    this.loading = true;
    this.errorText = '';
    this.expired = false;
    this.missingHost = false;
    this.missingCookie = false;
    this.closePreview();

    if (this.hostId.length === 0) {
      if (seq === this.loadSeq) {
        this.loading = false;
        this.missingHost = true;
        this.listing = { path: '', parent: '', entries: [] };
        this.currentPath = '';
      }
      return;
    }
    const host: HostEntry | undefined = await this.findHost();
    if (seq !== this.loadSeq) {
      return;
    }
    if (host === undefined) {
      this.loading = false;
      this.missingHost = true;
      this.listing = { path: '', parent: '', entries: [] };
      this.currentPath = '';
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
      this.missingCookie = true;
      this.listing = { path: '', parent: '', entries: [] };
      this.currentPath = '';
      return;
    }
    const req: HubRequest = {
      origin: host.url,
      method: http.RequestMethod.GET,
      path: buildFilesListPath(path),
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
      const detail: string = apiErrorDetail(res.body);
      this.errorText = '读取目录失败（HTTP ' + res.status.toString() + (detail.length > 0 ? '：' + detail : '') + '）';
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
    const parsed: FileListing = parseFileListing(res.body);
    if (parsed.path.length === 0 && parsed.entries.length === 0 && res.body.trim().length > 0) {
      this.errorText = '目录数据解析失败';
      return;
    }
    this.listing = parsed;
    this.currentPath = parsed.path.length > 0 ? parsed.path : path;
  }

  private upTarget(): string {
    if (this.listing.parent.length > 0) {
      return this.listing.parent;
    }
    return parentPath(this.currentPath);
  }

  private goUp(): void {
    const target: string = this.upTarget();
    if (target.length > 0) {
      this.load(target);
    }
  }

  private closePreview(): void {
    this.previewSeq++;
    this.previewOpen = false;
    this.previewLoading = false;
    this.previewError = '';
    this.previewPath = '';
    this.previewName = '';
    this.previewMime = '';
    this.previewKind = '';
    this.previewSize = 0;
    this.previewText = '';
    this.previewDataUrl = '';
    this.previewNote = '';
    this.previewTruncated = false;
    this.previewTruncation = '';
    this.previewNotice = '';
    this.previewChunked = false;
    this.saving = false;
  }

  private blockReason(name: string, mime: string, size: number, kind: string): string {
    if (kind === PREVIEW_BINARY) {
      return '二进制文件，不支持在手机上预览（' + formatFileSize(size) + '，' +
        (mime.length > 0 ? mime : guessMime(name)) + '）';
    }
    if (kind === PREVIEW_TOO_LARGE) {
      const m: string = mime.trim().length > 0 ? mime.trim().toLowerCase() : guessMime(name).toLowerCase();
      if (m.startsWith('image/')) {
        return '图片超过 2MB，不在手机上预览（' + formatFileSize(size) + '）';
      }
      return '文本超过 512KB，不在手机上预览（' + formatFileSize(size) + '）';
    }
    return '';
  }

  private openPreview(entry: FileEntry): void {
    let mime: string = entry.mimeType;
    if (mime.length === 0) {
      mime = guessMime(entry.name);
    }
    let kind: string = classifyPreview(entry.name, mime, entry.size);
    // M17：文本 >512KB 改走分块预览（≤1MB），不再一律拒绝
    if (kind === PREVIEW_TOO_LARGE && isTextLike(entry.name, mime)) {
      kind = PREVIEW_TEXT;
    }
    this.previewPath = entry.path;
    this.previewName = entry.name;
    this.previewMime = mime;
    this.previewSize = entry.size;
    this.previewKind = kind;
    this.previewError = '';
    this.previewText = '';
    this.previewDataUrl = '';
    this.previewNote = '';
    this.previewTruncated = false;
    this.previewTruncation = '';
    this.previewNotice = '';
    this.previewChunked = false;
    this.previewOpen = true;
    if (kind === PREVIEW_TEXT || kind === PREVIEW_IMAGE) {
      this.loadPreviewRead(entry.path, kind, entry.name, mime, entry.size);
    } else {
      this.previewSeq++;
      this.previewLoading = false;
      this.previewNote = this.blockReason(entry.name, mime, entry.size, kind);
    }
  }

  private retryPreview(): void {
    if (this.previewKind === PREVIEW_TEXT || this.previewKind === PREVIEW_IMAGE) {
      this.loadPreviewRead(this.previewPath, this.previewKind, this.previewName, this.previewMime, this.previewSize);
    }
  }

  private decodeText(dataUrl: string): string {
    const parsed = parseDataUrl(dataUrl);
    if (!parsed.base64) {
      try {
        return decodeURIComponent(parsed.body);
      } catch (err) {
        return parsed.body;
      }
    }
    if (parsed.body.trim().length === 0) {
      return '';
    }
    try {
      const helper: util.Base64Helper = new util.Base64Helper();
      const bytes: Uint8Array = helper.decodeSync(parsed.body);
      // ignoreBOM=false：UTF-8 BOM 不作为正文首字符保留
      const decoder: util.TextDecoder = util.TextDecoder.create('utf-8', { fatal: false, ignoreBOM: false });
      return decoder.decodeToString(bytes);
    } catch (err) {
      throw new Error('文本解码失败');
    }
  }

  private async loadPreviewRead(path: string, kind: string, name: string, mime: string, size: number): Promise<void> {
    const seq: number = ++this.previewSeq;
    this.previewLoading = true;
    this.previewError = '';
    this.previewText = '';
    this.previewDataUrl = '';
    this.previewTruncated = false;
    this.previewTruncation = '';
    this.previewNotice = '';
    this.previewChunked = false;
    const ctx: FilesHostCtx | null = await this.hostCtx();
    if (seq !== this.previewSeq || !this.previewOpen) {
      return;
    }
    if (ctx === null) {
      this.previewLoading = false;
      this.previewError = '当前电脑不存在或尚未登录';
      return;
    }
    if (kind === PREVIEW_TEXT && shouldUseChunkedText(size)) {
      const outcome: string = await this.readTextChunked(seq, ctx, path, size);
      if (outcome !== 'legacy') {
        return;
      }
      // 旧 Hub（404/非 JSON）：回退整文件读取，仅 ≤2MB
    }
    const req: HubRequest = {
      origin: ctx.host.url,
      method: http.RequestMethod.GET,
      path: buildFileReadPath(path),
      profile: ctx.host.profile,
      cookie: ctx.cookie,
      connectTimeoutMs: 8000,
      readTimeoutMs: 20000,
      includeProfile: true
    };
    const res: HubResponse = await HubHttp.send(req);
    if (seq !== this.previewSeq || !this.previewOpen) {
      return;
    }
    this.previewLoading = false;
    if (!res.reached) {
      this.previewError = '读取失败：' + describeNetworkError(res);
      return;
    }
    if (res.status === 401) {
      this.expired = true;
      this.previewError = '登录已过期，请重新登录';
      return;
    }
    if (res.status !== 200) {
      const detail: string = apiErrorDetail(res.body);
      this.previewError = '读取失败（HTTP ' + res.status.toString() +
        (detail.length > 0 ? '：' + detail : '') + '）';
      return;
    }
    const read: FileReadResult | null = parseFileRead(res.body);
    if (read === null) {
      this.previewError = '文件内容解析失败';
      return;
    }
    if (kind === PREVIEW_IMAGE) {
      this.previewDataUrl = read.dataUrl;
      return;
    }
    try {
      this.previewText = this.decodeText(read.dataUrl);
    } catch (err) {
      this.previewError = '文本解码失败';
      this.previewText = '';
    }
  }

  /**
   * M17 分块读取大文本（>500KB）：
   * 循环 GET /hub/files/read-chunk?path=&offset=&limit=131072&profile=，累计 ≤1MB。
   * 返回 'done'（已结束，含成功/错误/401/超限）、'legacy'（旧 Hub 404/非 JSON，交由调用方回退整文件 ≤2MB）、
   * 'stop'（被新请求取代/页面关闭）。
   */
  private async readTextChunked(seq: number, ctx: FilesHostCtx, path: string, size: number): Promise<string> {
    let state: ChunkState = initialChunkState();
    const parts: Uint8Array[] = [];
    const helper: util.Base64Helper = new util.Base64Helper();
    while (!state.done) {
      const limit: number = chunkRequestLimit(state.bytes);
      if (limit <= 0) {
        break;
      }
      const req: HubRequest = {
        origin: ctx.host.url,
        method: http.RequestMethod.GET,
        path: buildReadChunkPath(path, state.offset, limit, this.profileOf(ctx.host)),
        profile: ctx.host.profile,
        cookie: ctx.cookie,
        connectTimeoutMs: 8000,
        readTimeoutMs: 20000,
        includeProfile: false
      };
      const res: HubResponse = await HubHttp.send(req);
      if (seq !== this.previewSeq || !this.previewOpen) {
        return 'stop';
      }
      if (!res.reached) {
        this.previewLoading = false;
        this.previewError = '读取失败：' + describeNetworkError(res);
        return 'done';
      }
      const parsed: ChunkParse = parseReadChunkResponse(res.status, res.body);
      let decoded: Uint8Array | null = null;
      if (parsed.kind === CHUNK_KIND_OK && parsed.dataB64.length > 0) {
        try {
          decoded = helper.decodeSync(parsed.dataB64);
        } catch (err) {
          this.previewLoading = false;
          this.previewError = '分块解码失败';
          return 'done';
        }
        const remaining: number = TEXT_CHUNK_TOTAL_MAX - state.bytes;
        if (decoded.length > remaining) {
          decoded = decoded.subarray(0, remaining);
        }
      }
      const next: ChunkState = applyChunkResponse(state, res.status, res.body,
        decoded !== null ? decoded.length : 0);
      if (decoded !== null && decoded.length > 0) {
        parts.push(decoded);
      }
      state = next;
      if (state.unauthorized) {
        this.expired = true;
        this.previewLoading = false;
        this.previewError = state.error;
        return 'done';
      }
      if (state.error.length > 0) {
        this.previewLoading = false;
        this.previewError = state.error;
        return 'done';
      }
      if (state.legacy) {
        const legacyError: string = legacyFallbackError(size);
        if (legacyError.length > 0) {
          this.previewLoading = false;
          this.previewError = legacyError;
          return 'done';
        }
        return 'legacy';
      }
    }
    if (seq !== this.previewSeq || !this.previewOpen) {
      return 'stop';
    }
    const merged: Uint8Array = concatChunks(parts);
    try {
      // 字节拼接后整体解码：跨块多字节 UTF-8 不会被切断
      const decoder: util.TextDecoder = util.TextDecoder.create('utf-8', { fatal: false, ignoreBOM: false });
      this.previewText = decoder.decodeToString(merged);
    } catch (err) {
      this.previewLoading = false;
      this.previewError = '文本解码失败';
      this.previewText = '';
      return 'done';
    }
    this.previewLoading = false;
    this.previewChunked = true;
    this.previewTruncated = state.truncated;
    this.previewTruncation = state.truncated ? truncationNote(state.bytes, state.totalSize) : '';
    return 'done';
  }

  private copyPreview(kind: string): void {
    const payload: string = copyPayload(kind, this.previewText, this.previewPath);
    if (payload.length === 0) {
      this.showNotice(copyFailText());
      return;
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, payload);
      pasteboard.getSystemPasteboard().setData(data).then((): void => {
        this.showNotice(copySuccessText(kind));
      }).catch((): void => {
        this.showNotice(copyFailText());
      });
    } catch (err) {
      this.showNotice(copyFailText());
    }
  }

  private pickSaveUri(name: string): Promise<string> {
    const hostCtx: common.Context | undefined = this.getUIContext().getHostContext();
    if (hostCtx === undefined) {
      return Promise.reject(new Error('无法获取应用上下文'));
    }
    const ctx: common.UIAbilityContext = hostCtx as common.UIAbilityContext;
    const docPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
    const options: picker.DocumentSaveOptions = new picker.DocumentSaveOptions();
    options.newFileNames = [name];
    return docPicker.save(options).then((uris: string[]): string => {
      return uris.length > 0 ? uris[0] : '';
    });
  }

  private async saveTextFile(): Promise<void> {
    if (this.saving) {
      return;
    }
    this.saving = true;
    try {
      const name: string = saveFileName(this.previewName, 'preview.txt');
      const uri: string = await this.pickSaveUri(name);
      if (uri.length === 0) {
        return;
      }
      const wf: fileIo.File = fileIo.openSync(uri,
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
      try {
        fileIo.writeSync(wf.fd, this.previewText);
      } finally {
        fileIo.closeSync(wf.fd);
      }
      this.showNotice(saveSuccessText(this.previewTruncated));
    } catch (err) {
      this.showNotice(saveFailText(''));
    } finally {
      this.saving = false;
    }
  }

  private async saveImageFile(): Promise<void> {
    if (this.saving) {
      return;
    }
    this.saving = true;
    try {
      const parsed = parseDataUrl(this.previewDataUrl);
      if (!parsed.base64 || parsed.body.trim().length === 0) {
        this.showNotice(saveFailText('图片数据无效'));
        return;
      }
      const helper: util.Base64Helper = new util.Base64Helper();
      const bytes: Uint8Array = helper.decodeSync(parsed.body);
      const buf: ArrayBuffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
      const name: string = saveFileName(this.previewName, 'image.png');
      const uri: string = await this.pickSaveUri(name);
      if (uri.length === 0) {
        return;
      }
      const wf: fileIo.File = fileIo.openSync(uri,
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
      try {
        fileIo.writeSync(wf.fd, buf);
      } finally {
        fileIo.closeSync(wf.fd);
      }
      this.showNotice(saveSuccessText(false));
    } catch (err) {
      this.showNotice(saveFailText(''));
    } finally {
      this.saving = false;
    }
  }

  private kindLabel(): string {
    if (this.previewKind === PREVIEW_TEXT) {
      return this.previewChunked ? '文本预览（分块 ≤1MB）' : '文本预览（≤512KB）';
    }
    if (this.previewKind === PREVIEW_IMAGE) {
      return '图片缩略图（≤2MB）';
    }
    if (this.previewKind === PREVIEW_TOO_LARGE) {
      return '文件过大';
    }
    return '二进制文件';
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
          if (this.previewOpen) {
            this.closePreview();
          } else {
            this.onBack();
          }
        })
      Column({ space: 2 }) {
        Text('文件')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
        if (this.hostName.length > 0) {
          Text(this.hostName + ' · ' + this.hostProfile)
            .fontSize(11)
            .fontColor(this.t().muted)
        }
      }
      .alignItems(HorizontalAlign.Start)
      .layoutWeight(1)

      if (!this.previewOpen) {
        Button('刷新')
          .height(34)
          .fontSize(12)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .enabled(!this.loading)
          .onClick(() => {
            this.load(this.currentPath);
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
  pathBar() {
    Column({ space: SPACING.s2 }) {
      Row({ space: SPACING.s2 }) {
        Button('↑ 上一级')
          .height(32)
          .fontSize(12)
          .fontColor(this.upTarget().length > 0 ? this.t().signal : this.t().control)
          .backgroundColor(this.upTarget().length > 0 ? this.t().tint : this.t().soft)
          .borderRadius(RADIUS.control)
          .enabled(this.upTarget().length > 0)
          .onClick(() => {
            this.goUp();
          })
        Scroll() {
          Row({ space: 6 }) {
            ForEach(pathBreadcrumbs(this.currentPath), (crumb: Breadcrumb) => {
              Text(crumb.name)
                .fontSize(12)
                .fontColor(this.t().signal)
                .backgroundColor(this.t().tint)
                .padding({ left: 8, right: 8, top: 4, bottom: 4 })
                .borderRadius(RADIUS.xs)
                .maxLines(1)
                .onClick(() => {
                  this.load(crumb.path);
                })
            }, (crumb: Breadcrumb) => crumb.path)
          }
        }
        .scrollable(ScrollDirection.Horizontal)
        .scrollBar(BarState.Off)
        .layoutWeight(1)
      }
      .width('100%')

      Text(this.currentPath.length > 0 ? this.currentPath : '可写根目录')
        .fontSize(11)
        .fontColor(this.t().muted)
        .width('100%')
        .maxLines(2)
        .textOverflow({ overflow: TextOverflow.Ellipsis })
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  @Builder
  entryRow(entry: FileEntry) {
    Row({ space: SPACING.s3 }) {
      Text(entry.isDirectory ? '▸' : '▤')
        .fontSize(16)
        .fontColor(entry.isDirectory ? this.t().signal : this.t().muted)
        .width(26)
        .textAlign(TextAlign.Center)
      Column({ space: 2 }) {
        Text(entry.name)
          .fontSize(14)
          .fontWeight(entry.isDirectory ? FontWeight.Medium : FontWeight.Normal)
          .fontColor(this.t().ink)
          .width('100%')
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(entry.isDirectory ? '目录' :
          (formatFileSize(entry.size) + (entry.mimeType.length > 0 ? ' · ' + entry.mimeType : '')))
          .fontSize(11)
          .fontColor(this.t().muted)
          .width('100%')
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      .layoutWeight(1)
      .alignItems(HorizontalAlign.Start)

      if (!entry.isDirectory) {
        Text(classifyPreview(entry.name, entry.mimeType, entry.size) === PREVIEW_BINARY ? '不预览' : '查看')
          .fontSize(11)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .padding({ left: 8, right: 8, top: 3, bottom: 3 })
          .borderRadius(RADIUS.pill)
      }
    }
    .width('100%')
    .padding({ left: SPACING.s3, right: SPACING.s3, top: 10, bottom: 10 })
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
    .onClick(() => {
      if (entry.isDirectory) {
        this.load(entry.path);
      } else {
        this.openPreview(entry);
      }
    })
  }

  @Builder
  previewPage() {
    Column({ space: SPACING.s3 }) {
      Column({ space: 2 }) {
        Text(this.previewName.length > 0 ? this.previewName : '预览')
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .width('100%')
          .maxLines(2)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(formatFileSize(this.previewSize) + ' · ' + (this.previewMime.length > 0 ? this.previewMime : '未知类型') +
          ' · ' + this.kindLabel())
          .fontSize(11)
          .fontColor(this.t().muted)
          .width('100%')
      }
      .width('100%')

      if (this.previewLoading) {
        Column({ space: SPACING.s3 }) {
          LoadingProgress()
            .width(28)
            .height(28)
            .color(this.t().signal)
          Text('正在读取…')
            .fontSize(13)
            .fontColor(this.t().muted)
        }
        .width('100%')
        .layoutWeight(1)
        .justifyContent(FlexAlign.Center)
      } else if (this.previewError.length > 0) {
        Column({ space: SPACING.s3 }) {
          Text(this.previewError)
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
                this.retryPreview();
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
      } else if (this.previewNote.length > 0) {
        Column({ space: SPACING.s2 }) {
          Text(this.previewNote)
            .fontSize(THEME_BODY.size)
            .fontColor(this.t().ink)
            .lineHeight(THEME_BODY.lineHeight)
            .width('100%')
          Text('只读提示：文件页不提供上传、删除或编辑。')
            .fontSize(THEME_CAPTION.size)
            .fontColor(this.t().muted)
            .width('100%')
        }
        .width('100%')
        .padding(SPACING.s4)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })
      } else if (this.previewKind === PREVIEW_IMAGE) {
        Row({ space: SPACING.s2 }) {
          Button('复制路径')
            .height(34)
            .fontSize(12)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.copyPreview(PREVIEW_IMAGE);
            })
          Button(this.saving ? '保存中…' : '保存图片')
            .height(34)
            .fontSize(12)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .enabled(!this.saving)
            .onClick(() => {
              this.saveImageFile();
            })
        }
        .width('100%')
        if (this.previewNotice.length > 0) {
          Text(this.previewNotice)
            .fontSize(12)
            .fontColor(this.t().signal)
            .width('100%')
        }
        Scroll() {
          Column({ space: SPACING.s2 }) {
            Image(this.previewDataUrl)
              .objectFit(ImageFit.Contain)
              .width('100%')
              .height(260)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
            Text('缩略图（原图 ≤2MB，data_url base64）')
              .fontSize(11)
              .fontColor(this.t().muted)
              .width('100%')
          }
          .width('100%')
        }
        .layoutWeight(1)
        .width('100%')
        .align(Alignment.Top)
        .scrollBar(BarState.Auto)
      } else if (this.previewKind === PREVIEW_TEXT) {
        if (this.previewTruncation.length > 0) {
          Text(this.previewTruncation)
            .fontSize(11)
            .fontColor(this.t().danger)
            .width('100%')
        }
        Row({ space: SPACING.s2 }) {
          Button('复制内容')
            .height(34)
            .fontSize(12)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.copyPreview(PREVIEW_TEXT);
            })
          Button(this.saving ? '保存中…' : '保存文件')
            .height(34)
            .fontSize(12)
            .fontColor(this.t().onPrimary)
            .backgroundColor(this.t().primary)
            .borderRadius(RADIUS.control)
            .enabled(!this.saving)
            .onClick(() => {
              this.saveTextFile();
            })
        }
        .width('100%')
        if (this.previewNotice.length > 0) {
          Text(this.previewNotice)
            .fontSize(12)
            .fontColor(this.t().signal)
            .width('100%')
        }
        Scroll() {
          Text(this.previewText.length > 0 ? this.previewText : '（空文件）')
            .fontSize(12)
            .lineHeight(18)
            .fontFamily('monospace')
            .fontColor(this.t().ink)
            .width('100%')
            .copyOption(CopyOptions.LocalDevice)
        }
        .layoutWeight(1)
        .width('100%')
        .padding(SPACING.s3)
        .backgroundColor(this.t().paper)
        .borderRadius(RADIUS.card)
        .border({ width: SIZES.border, color: this.t().line })
        .scrollBar(BarState.Auto)
        .align(Alignment.Top)
      } else {
        Text('暂无可预览内容')
          .fontSize(13)
          .fontColor(this.t().muted)
      }
    }
    .width('100%')
    .layoutWeight(1)
    .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s4 })
  }

  @Builder
  browsePage() {
    Column({ space: SPACING.s3 }) {
      if (this.missingHost) {
        this.missingCard('未选择电脑', '请先在电脑列表中添加并登录一台电脑，再浏览文件。', false)
      } else if (this.missingCookie) {
        this.missingCard('尚未登录', '当前电脑还没有登录凭据，请重新登录后再浏览文件。', true)
      } else {
        this.pathBar()
        if (this.loading) {
          Column({ space: SPACING.s3 }) {
            LoadingProgress()
              .width(28)
              .height(28)
              .color(this.t().signal)
            Text('正在加载目录…')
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
                  this.load(this.currentPath);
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
        } else if (this.listing.entries.length === 0) {
          Column({ space: SPACING.s2 }) {
            Text('此目录为空')
              .fontSize(THEME_SECTION.size)
              .fontWeight(FontWeight.Bold)
              .fontColor(this.t().ink)
            Text('当前目录没有文件或子目录。')
              .fontSize(THEME_CAPTION.size)
              .fontColor(this.t().muted)
          }
          .width('100%')
          .layoutWeight(1)
          .justifyContent(FlexAlign.Center)
        } else {
          List({ space: SPACING.s2 }) {
            ForEach(this.listing.entries, (entry: FileEntry) => {
              ListItem() {
                this.entryRow(entry)
              }
            }, (entry: FileEntry) => entry.path + '|' + entry.isDirectory + '|' + entry.size.toString())
          }
          .layoutWeight(1)
          .width('100%')
          .scrollBar(BarState.Off)
        }
        Text('只读浏览：不会上传、删除或重命名文件；可将预览内容复制或保存到本机。')
          .fontSize(11)
          .fontColor(this.t().muted)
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
      if (this.previewOpen) {
        this.previewPage()
      } else {
        this.browsePage()
      }
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
