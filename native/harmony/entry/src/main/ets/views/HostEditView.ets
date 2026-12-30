import { HostEntry, ScanCandidate } from '../model/Models';
import { HubHttp, defaultHostName, normalizeOrigin } from '../net/HubHttp';
import { LanScanner, ScanResult, ScanStatus, ScanToken } from '../net/LanScanner';
import { Prefs } from '../storage/Prefs';
import {
  RADIUS,
  SIZES,
  SPACING,
  THEME_CAPTION,
  THEME_SECTION,
  ThemeTokens,
  tokensFor
} from '../theme/Tokens';

/**
 * 添加/编辑电脑页（M1）：
 * - 字段：url / name / profile / username
 * - 进入页面自动扫描局域网，可重新扫描 / 取消；点选结果回填 url（名称空时回填名称）
 * - 手填始终可用；无 Wi-Fi / 无结果 / 超时 / 已取消都有明确状态
 * - 密码不入此页、不落盘
 */
@Component
export struct HostEditView {
  @Prop hostId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onSaved: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  /** 保存后直接进入该电脑登录页的配对码模式（6 位配对码，设备名默认「鸿蒙设备」）。 */
  onSavedPair: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onCancel: () => void = () => {
  };

  @State url: string = '';
  @State name: string = '';
  @State profile: string = 'default';
  @State username: string = '';
  @State errorText: string = '';
  @State busy: boolean = false;
  @State scanning: boolean = false;
  @State scanStatus: string = 'idle';
  @State scanMessage: string = '';
  @State scanProgress: string = '';
  @State localIp: string = '';
  @State candidates: ScanCandidate[] = [];

  private token: ScanToken | null = null;
  private editingId: string = '';

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    this.init();
  }

  aboutToDisappear(): void {
    if (this.token !== null) {
      this.token.cancel();
      this.token = null;
    }
  }

  private async init(): Promise<void> {
    if (this.hostId.length > 0) {
      const hosts: HostEntry[] = await Prefs.loadHosts();
      for (let i = 0; i < hosts.length; i++) {
        if (hosts[i].id === this.hostId) {
          const h: HostEntry = hosts[i];
          this.editingId = h.id;
          this.url = h.url;
          this.name = h.name;
          this.profile = h.profile;
          this.username = h.username;
          break;
        }
      }
    }
    this.startScan();
  }

  private startScan(): void {
    if (this.token !== null) {
      this.token.cancel();
    }
    const token: ScanToken = new ScanToken();
    this.token = token;
    this.scanning = true;
    this.scanStatus = 'scanning';
    this.scanMessage = '正在扫描同一 Wi-Fi 下的电脑（约 6 秒）…';
    this.scanProgress = '';
    this.localIp = '';
    this.candidates = [];
    this.runScan(token);
  }

  private cancelScan(): void {
    if (this.token !== null) {
      this.token.cancel();
      this.token = null;
    }
    this.scanning = false;
    this.scanProgress = '';
    this.scanStatus = 'cancelled';
    this.scanMessage = '已取消扫描，可手动填写地址';
  }

  private async runScan(token: ScanToken): Promise<void> {
    const result: ScanResult = await LanScanner.scan({
      token: token,
      onProgress: (done: number, total: number, found: number) => {
        if (this.token !== token) {
          return;
        }
        this.scanProgress = done.toString() + '/' + total.toString() + ' · 已发现 ' + found.toString();
      },
      onFound: (candidate: ScanCandidate) => {
        if (this.token !== token) {
          return;
        }
        let exists: boolean = false;
        for (let i = 0; i < this.candidates.length; i++) {
          if (this.candidates[i].url === candidate.url) {
            exists = true;
            break;
          }
        }
        if (!exists) {
          const next: ScanCandidate[] = this.candidates.slice();
          next.push(candidate);
          this.candidates = next;
        }
      }
    });
    if (this.token !== token) {
      return;
    }
    this.token = null;
    this.scanning = false;
    this.localIp = result.localIp;
    this.scanProgress = '';
    this.candidates = result.candidates;
    if (result.status === ScanStatus.CANCELLED) {
      this.scanStatus = 'cancelled';
      this.scanMessage = '已取消扫描，可手动填写地址';
    } else if (result.status === ScanStatus.NO_NETWORK) {
      this.scanStatus = 'no_network';
      this.scanMessage = result.message.length > 0 ? result.message :
        '未检测到 Wi-Fi 局域网，无法自动扫描，请手动填写地址';
    } else if (result.status === ScanStatus.TIMEOUT) {
      this.scanStatus = 'timeout';
      this.scanMessage = result.candidates.length > 0 ? '扫描超时，已发现 ' + result.candidates.length.toString() + ' 台电脑' :
        '扫描超时，可重试或手动填写地址';
    } else if (result.candidates.length === 0) {
      this.scanStatus = 'empty';
      this.scanMessage = result.message.length > 0 ? result.message :
        '未发现局域网内的 Hub，可重试或手动填写地址';
    } else {
      this.scanStatus = 'done';
      this.scanMessage = '发现 ' + result.candidates.length.toString() + ' 台电脑，点选即可填入地址';
    }
  }

  private applyCandidate(candidate: ScanCandidate): void {
    this.url = candidate.url;
    if (this.name.trim().length === 0) {
      if (candidate.machine.length > 0) {
        this.name = candidate.machine;
      } else if (candidate.name.length > 0) {
        this.name = candidate.name;
      } else {
        this.name = defaultHostName(candidate.url);
      }
    }
    this.errorText = '';
  }

  private scanMessageColor(): string {
    if (this.scanStatus === 'no_network' || this.scanStatus === 'timeout') {
      return this.t().warn;
    }
    if (this.scanStatus === 'empty') {
      return this.t().muted;
    }
    return this.t().muted;
  }

  private async save(): Promise<void> {
    await this.persistHost(false);
  }

  private async saveAndPair(): Promise<void> {
    await this.persistHost(true);
  }

  private async persistHost(pairNext: boolean): Promise<void> {
    if (this.busy) {
      return;
    }
    const origin: string = normalizeOrigin(this.url);
    if (origin.length === 0) {
      this.errorText = '请输入有效的电脑地址，例如 http://192.168.1.10:9119';
      return;
    }
    this.busy = true;
    this.errorText = '';
    const hosts: HostEntry[] = await Prefs.loadHosts();
    let existing: HostEntry | undefined = undefined;
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.editingId) {
        existing = hosts[i];
        break;
      }
    }
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id !== this.editingId && hosts[i].url === origin) {
        this.errorText = '该电脑地址已在列表中，无需重复添加';
        this.busy = false;
        return;
      }
    }
    let id: string = '';
    if (existing !== undefined) {
      id = existing.id;
    } else {
      id = 'host_' + Date.now().toString(36) + Math.floor(Math.random() * 46656).toString(36);
      let unique: boolean = false;
      while (!unique) {
        unique = true;
        for (let i = 0; i < hosts.length; i++) {
          if (hosts[i].id === id) {
            unique = false;
            id = 'host_' + Date.now().toString(36) + Math.floor(Math.random() * 46656).toString(36);
            break;
          }
        }
      }
    }
    const trimmedProfile: string = this.profile.trim();
    const profile: string = trimmedProfile.length > 0 ? trimmedProfile : 'default';
    const trimmedName: string = this.name.trim();
    const name: string = trimmedName.length > 0 ? trimmedName.substring(0, 80) : defaultHostName(origin);
    const entry: HostEntry = {
      id: id,
      name: name,
      url: origin,
      username: this.username.trim(),
      profile: profile,
      lastUsed: existing !== undefined ? existing.lastUsed : 0
    };
    let replaced: boolean = false;
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === id) {
        hosts[i] = entry;
        replaced = true;
        break;
      }
    }
    if (!replaced) {
      hosts.push(entry);
    }
    // 地址变化后旧 Cookie 不再适用，清掉并让用户重新登录
    if (existing !== undefined && existing.url !== origin) {
      await Prefs.clearCookie(id);
      await Prefs.clearSessionCacheForHost(id);
    }
    await Prefs.saveHosts(hosts);
    if (!replaced || Prefs.getCurrentId().length === 0) {
      await Prefs.setCurrentId(id);
    }
    this.busy = false;
    if (pairNext) {
      this.onSavedPair(id);
    } else {
      this.onSaved(id);
    }
  }

  @Builder
  fieldLabel(label: string) {
    Text(label)
      .fontSize(13)
      .fontWeight(FontWeight.Medium)
      .fontColor(this.t().muted)
      .width('100%')
  }

  @Builder
  candidateRow(candidate: ScanCandidate) {
    Column({ space: 4 }) {
      Row({ space: SPACING.s2 }) {
        Text(candidate.machine.length > 0 ? candidate.machine : 'AgentHub 电脑')
          .fontSize(15)
          .fontWeight(FontWeight.Medium)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
        if (this.url.trim() === candidate.url) {
          Text('已填入')
            .fontSize(11)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .padding({ left: 6, right: 6, top: 2, bottom: 2 })
            .borderRadius(RADIUS.pill)
        }
      }
      .width('100%')

      Text(candidate.url)
        .fontSize(13)
        .fontColor(this.t().ink)
        .width('100%')
      Text((candidate.name.length > 0 ? candidate.name + ' · ' : '') +
        (candidate.version.length > 0 ? 'v' + candidate.version + ' · ' : '') +
        candidate.latencyMs.toString() + ' ms')
        .fontSize(12)
        .fontColor(this.t().muted)
        .width('100%')
    }
    .width('100%')
    .padding(SPACING.s3)
    .backgroundColor(this.url.trim() === candidate.url ? this.t().tint : this.t().soft)
    .borderRadius(RADIUS.control)
    .border({
      width: SIZES.border,
      color: this.url.trim() === candidate.url ? this.t().signal : this.t().line
    })
    .onClick(() => {
      this.applyCandidate(candidate);
    })
  }

  @Builder
  scanSection() {
    Column({ space: SPACING.s3 }) {
      Row() {
        Column({ space: 2 }) {
          Text('局域网扫描')
            .fontSize(THEME_SECTION.size)
            .fontWeight(FontWeight.Bold)
            .fontColor(this.t().ink)
          if (this.localIp.length > 0) {
            Text('本机 IP：' + this.localIp)
              .fontSize(12)
              .fontColor(this.t().muted)
          }
        }
        .alignItems(HorizontalAlign.Start)
        .layoutWeight(1)

        if (this.scanning) {
          Button('取消扫描')
            .height(34)
            .fontSize(13)
            .fontColor(this.t().danger)
            .backgroundColor(this.t().cut)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.cancelScan();
            })
        } else {
          Button('重新扫描')
            .height(34)
            .fontSize(13)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .onClick(() => {
              this.startScan();
            })
        }
      }
      .width('100%')

      if (this.scanning) {
        Row({ space: SPACING.s2 }) {
          LoadingProgress()
            .width(20)
            .height(20)
            .color(this.t().signal)
          Text(this.scanProgress.length > 0 ? '扫描中 ' + this.scanProgress : '扫描中…')
            .fontSize(13)
            .fontColor(this.t().muted)
            .layoutWeight(1)
        }
        .width('100%')
      }

      if (this.scanMessage.length > 0) {
        Text(this.scanMessage)
          .fontSize(13)
          .fontColor(this.scanMessageColor())
          .lineHeight(20)
          .width('100%')
      }

      ForEach(this.candidates, (candidate: ScanCandidate) => {
        this.candidateRow(candidate)
      }, (candidate: ScanCandidate) => candidate.url)

      Text('扫描仅访问各地址的公开 /hub/health，不会发送登录或业务请求；结果只填入表单，不会自动登录。')
        .fontSize(12)
        .fontColor(this.t().muted)
        .lineHeight(18)
        .width('100%')
    }
    .width('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().paper)
    .borderRadius(RADIUS.card)
    .border({ width: SIZES.border, color: this.t().line })
  }

  build() {
    Column() {
      Row({ space: SPACING.s3 }) {
        Button('返回')
          .height(36)
          .fontSize(13)
          .fontColor(this.t().ink)
          .backgroundColor(this.t().soft)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onCancel();
          })
        Text(this.editingId.length > 0 ? '编辑电脑' : '添加电脑')
          .fontSize(20)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
      }
      .width('100%')
      .padding({ left: SPACING.s5, right: SPACING.s5, top: SPACING.s4, bottom: SPACING.s3 })

      Scroll() {
        Column({ space: SPACING.s4 }) {
          Column({ space: SPACING.s3 }) {
            this.fieldLabel('电脑地址（必填）')
            TextInput({ text: this.url, placeholder: 'http://192.168.1.10:9119' })
              .width('100%')
              .height(46)
              .fontSize(15)
              .fontColor(this.t().ink)
              .placeholderColor(this.t().control)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onChange((value: string) => {
                this.url = value;
                this.errorText = '';
              })

            this.fieldLabel('名称（选填）')
            TextInput({ text: this.name, placeholder: '例如：书房电脑' })
              .width('100%')
              .height(46)
              .fontSize(15)
              .fontColor(this.t().ink)
              .placeholderColor(this.t().control)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onChange((value: string) => {
                this.name = value;
              })

            this.fieldLabel('Profile')
            TextInput({ text: this.profile, placeholder: 'default' })
              .width('100%')
              .height(46)
              .fontSize(15)
              .fontColor(this.t().ink)
              .placeholderColor(this.t().control)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onChange((value: string) => {
                this.profile = value;
              })

            this.fieldLabel('用户名（选填）')
            TextInput({ text: this.username, placeholder: '登录用户名' })
              .width('100%')
              .height(46)
              .fontSize(15)
              .fontColor(this.t().ink)
              .placeholderColor(this.t().control)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onChange((value: string) => {
                this.username = value;
              })

            Text('地址会规范化为 origin（补 http://、去路径与多余斜杠）。')
              .fontSize(THEME_CAPTION.size)
              .fontColor(this.t().muted)
              .width('100%')
          }
          .width('100%')
          .padding(SPACING.s4)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.card)
          .border({ width: SIZES.border, color: this.t().line })

          this.scanSection()

          if (this.errorText.length > 0) {
            Text(this.errorText)
              .fontSize(13)
              .fontColor(this.t().danger)
              .backgroundColor(this.t().cut)
              .padding(SPACING.s3)
              .borderRadius(RADIUS.control)
              .width('100%')
          }

          Row({ space: SPACING.s3 }) {
            Button('取消')
              .layoutWeight(1)
              .height(46)
              .fontSize(15)
              .fontColor(this.t().ink)
              .backgroundColor(this.t().soft)
              .borderRadius(RADIUS.control)
              .onClick(() => {
                this.onCancel();
              })
            Button(this.busy ? '保存中…' : '保存')
              .layoutWeight(1)
              .height(46)
              .fontSize(15)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(!this.busy)
              .onClick(() => {
                this.save();
              })
          }
          .width('100%')

          Button(this.busy ? '处理中…' : '用配对码连接')
            .width('100%')
            .height(46)
            .fontSize(15)
            .fontWeight(FontWeight.Medium)
            .fontColor(this.t().signal)
            .backgroundColor(this.t().tint)
            .borderRadius(RADIUS.control)
            .enabled(!this.busy)
            .onClick(() => {
              this.saveAndPair();
            })

          Text('「用配对码连接」会保存该电脑并进入登录页的配对码模式：输入电脑上 python -m hermes_hub pair 显示的 6 位数字（10 分钟有效），配对成功后仍需账号密码完成登录。')
            .fontSize(12)
            .fontColor(this.t().muted)
            .lineHeight(18)
            .width('100%')
        }
        .width('100%')
        .padding({ left: SPACING.s4, right: SPACING.s4, bottom: SPACING.s8 })
      }
      .layoutWeight(1)
      .width('100%')
      .scrollBar(BarState.Off)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(this.t().bg)
  }
}
