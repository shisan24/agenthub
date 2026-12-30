import { http } from '@kit.NetworkKit';
import { HostEntry, HubMe, LoginRequest, LoginResponse } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, describeNetworkError, loginErrorMessage } from '../net/HubHttp';
import { Prefs } from '../storage/Prefs';
import { buildSessionsPath } from '../state/SessionList';
import {
  DEFAULT_DEVICE_NAME,
  PAIRED_LOGIN_NOTICE,
  PAIRED_UPSTREAM_EXPIRED_NOTICE,
  PAIR_CODE_HINT,
  PAIR_SUCCESS_DIRECT_SESSIONS,
  PairParseResult,
  buildPairBody,
  normalizeDeviceName,
  normalizePairCode,
  pairCodeError,
  pairConfirmErrorMessage,
  pairErrorMessage,
  pairSuccessNext,
  parseMePaired,
  parsePairResult
} from '../state/M9Logic';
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
 * 登录页（M1）：
 * POST /auth/password-login {provider:"basic",username,password,next:"/"}
 * → 合并 Set-Cookie（上游会话 cookie + hermes_hub_device）
 * → GET /hub/me 确认 paired:true
 * 密码只存在内存里，不写盘、不打印。
 */
@Component
export struct LoginView {
  @Prop hostId: string = '';
  /** 从「用配对码连接」入口进入时默认展示配对码模式。 */
  @Prop startPair: boolean = false;
  @StorageProp('isDark') isDark: boolean = false;

  onSuccess: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onBack: () => void = () => {
  };

  @State hostFound: boolean = false;
  @State hostName: string = '';
  @State origin: string = '';
  @State hostProfile: string = 'default';
  @State username: string = '';
  @State password: string = '';
  @State loading: boolean = false;
  @State errorText: string = '';
  /** M9：'password' 账号密码 | 'pair' 配对码 */
  @State mode: string = 'password';
  @State pairCode: string = '';
  @State deviceName: string = DEFAULT_DEVICE_NAME;
  @State pairing: boolean = false;
  @State pairNotice: string = '';

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
    if (this.startPair) {
      this.mode = 'pair';
    }
    this.loadHost();
  }

  private async loadHost(): Promise<void> {
    const hosts: HostEntry[] = await Prefs.loadHosts();
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.hostId) {
        const h: HostEntry = hosts[i];
        this.hostFound = true;
        this.hostName = h.name;
        this.origin = h.url;
        this.hostProfile = h.profile.length > 0 ? h.profile : 'default';
        this.username = h.username;
        return;
      }
    }
    this.hostFound = false;
    this.errorText = '电脑不存在或已被删除';
  }

  private async submit(): Promise<void> {
    if (this.loading) {
      return;
    }
    if (!this.hostFound || this.origin.length === 0) {
      this.errorText = '电脑不存在或已被删除';
      return;
    }
    const user: string = this.username.trim();
    if (user.length === 0) {
      this.errorText = '请输入用户名';
      return;
    }
    if (this.password.length === 0) {
      this.errorText = '请输入密码';
      return;
    }
    this.loading = true;
    this.errorText = '';

    const body: LoginRequest = {
      provider: 'basic',
      username: user,
      password: this.password,
      next: '/'
    };
    const loginReq: HubRequest = {
      origin: this.origin,
      method: http.RequestMethod.POST,
      path: '/auth/password-login',
      cookie: await Prefs.getCookieAsync(this.hostId),
      jsonBody: JSON.stringify(body),
      connectTimeoutMs: 8000,
      readTimeoutMs: 10000,
      includeProfile: false
    };
    const res: HubResponse = await HubHttp.send(loginReq);
    if (!res.reached) {
      this.errorText = loginErrorMessage(res, false);
      this.loading = false;
      return;
    }
    if (res.status !== 200) {
      this.errorText = loginErrorMessage(res, false);
      this.loading = false;
      return;
    }
    let payloadOk: boolean = false;
    try {
      const parsed: LoginResponse = JSON.parse(res.body) as LoginResponse;
      payloadOk = parsed.ok === true;
    } catch (err) {
      payloadOk = false;
    }
    if (!payloadOk) {
      this.errorText = '登录响应异常（未返回 ok:true），请确认 Hub 与网关版本';
      this.loading = false;
      return;
    }

    let cookie: string = await Prefs.getCookieAsync(this.hostId);
    if (res.cookies.length > 0) {
      cookie = mergeCookieHeader(cookie, res.cookies);
    }
    if (cookie.length === 0) {
      this.errorText = '登录响应未下发 Cookie，无法保持登录';
      this.loading = false;
      return;
    }
    await Prefs.setCookie(this.hostId, cookie);

    // 必须确认设备已配对（Hub 密码登录成功后自动配对下发 hermes_hub_device）
    const meReq: HubRequest = {
      origin: this.origin,
      method: http.RequestMethod.GET,
      path: '/hub/me',
      cookie: cookie,
      connectTimeoutMs: 8000,
      readTimeoutMs: 10000,
      includeProfile: false
    };
    const meRes: HubResponse = await HubHttp.send(meReq);
    if (!meRes.reached) {
      this.errorText = '登录成功，但确认配对状态失败：' + loginErrorMessage(meRes, true);
      this.loading = false;
      return;
    }
    if (meRes.cookies.length > 0) {
      const merged: string = mergeCookieHeader(cookie, meRes.cookies);
      if (merged !== cookie) {
        cookie = merged;
        await Prefs.setCookie(this.hostId, cookie);
      }
    }
    if (meRes.status !== 200) {
      this.errorText = loginErrorMessage(meRes, true);
      this.loading = false;
      return;
    }
    let paired: boolean = false;
    try {
      const me: HubMe = JSON.parse(meRes.body) as HubMe;
      paired = me.paired === true;
    } catch (err) {
      paired = false;
    }
    if (!paired) {
      this.errorText = '登录成功，但设备尚未完成配对（paired=false）。请重试或检查 Hub 自动配对。';
      this.loading = false;
      return;
    }

    // 记录用户名（不保存密码），并设为当前电脑
    const hosts: HostEntry[] = await Prefs.loadHosts();
    for (let i = 0; i < hosts.length; i++) {
      if (hosts[i].id === this.hostId) {
        hosts[i].username = user;
        break;
      }
    }
    await Prefs.saveHosts(hosts);
    await Prefs.setCurrentId(this.hostId);
    this.password = '';
    this.pairNotice = '';
    this.loading = false;
    this.onSuccess(this.hostId);
  }

  /**
   * M9：用配对码连接。
   * POST /hub/pair {code,name}（X-Hub-Client 由 HubHttp 统一携带）→ 合并设备 Cookie
   * → GET /hub/me 确认 paired:true → 切回账号密码并提示「设备已配对，请输入账号密码完成登录」。
   */
  private async submitPair(): Promise<void> {
    if (this.pairing || this.loading) {
      return;
    }
    if (!this.hostFound || this.origin.length === 0) {
      this.errorText = '电脑不存在或已被删除';
      return;
    }
    const code: string = normalizePairCode(this.pairCode);
    const codeErr: string = pairCodeError(code);
    if (codeErr.length > 0) {
      this.errorText = codeErr;
      return;
    }
    const deviceName: string = normalizeDeviceName(this.deviceName);
    this.pairing = true;
    this.errorText = '';
    this.pairNotice = '';

    let cookie: string = await Prefs.getCookieAsync(this.hostId);
    const pairReq: HubRequest = {
      origin: this.origin,
      method: http.RequestMethod.POST,
      path: '/hub/pair',
      cookie: cookie,
      jsonBody: buildPairBody(code, deviceName),
      connectTimeoutMs: 8000,
      readTimeoutMs: 10000,
      includeProfile: false
    };
    const res: HubResponse = await HubHttp.send(pairReq);
    if (!res.reached) {
      this.errorText = describeNetworkError(res);
      this.pairing = false;
      return;
    }
    const parsed: PairParseResult = parsePairResult(res.body);
    if (res.status !== 200 || !parsed.ok) {
      this.errorText = pairErrorMessage(res.status, res.body, res.retryAfter);
      this.pairing = false;
      return;
    }
    if (res.cookies.length > 0) {
      cookie = mergeCookieHeader(cookie, res.cookies);
    }
    if (cookie.length === 0) {
      this.errorText = '配对响应未下发 Cookie，无法保持设备配对';
      this.pairing = false;
      return;
    }
    await Prefs.setCookie(this.hostId, cookie);

    // 必须用 /hub/me 确认 paired:true（协议 §2.3/§2.4）
    const meReq: HubRequest = {
      origin: this.origin,
      method: http.RequestMethod.GET,
      path: '/hub/me',
      cookie: cookie,
      connectTimeoutMs: 8000,
      readTimeoutMs: 10000,
      includeProfile: false
    };
    const meRes: HubResponse = await HubHttp.send(meReq);
    if (!meRes.reached) {
      this.errorText = '配对成功，但确认配对状态失败：' + describeNetworkError(meRes);
      this.pairing = false;
      return;
    }
    if (meRes.cookies.length > 0) {
      const merged: string = mergeCookieHeader(cookie, meRes.cookies);
      if (merged !== cookie) {
        cookie = merged;
        await Prefs.setCookie(this.hostId, cookie);
      }
    }
    if (meRes.status !== 200) {
      this.errorText = pairConfirmErrorMessage(meRes.status, meRes.body, meRes.retryAfter);
      this.pairing = false;
      return;
    }
    if (!parseMePaired(meRes.body)) {
      this.errorText = '配对成功，但 /hub/me 未确认 paired=true（设备可能已被撤销），请重试';
      this.pairing = false;
      return;
    }

    this.pairing = false;
    this.pairCode = '';
    this.mode = 'password';
    this.password = '';
    // M9 修复：配对只下发设备 Cookie（hermes_hub_device），不等于上游已登录。
    // 若本地之前已保存上游会话 Cookie，先验证 GET /api/sessions：200 → 直达会话；失效 → 提示输入账号密码。
    const hasUpstream: boolean = Prefs.hasUpstreamCookiesFor(this.hostId);
    if (pairSuccessNext(hasUpstream) === PAIR_SUCCESS_DIRECT_SESSIONS) {
      const sessionsReq: HubRequest = {
        origin: this.origin,
        method: http.RequestMethod.GET,
        path: buildSessionsPath(''),
        profile: this.hostProfile,
        cookie: await Prefs.getCookieAsync(this.hostId),
        connectTimeoutMs: 6000,
        readTimeoutMs: 15000,
        includeProfile: true
      };
      const sessionsRes: HubResponse = await HubHttp.send(sessionsReq);
      if (sessionsRes.reached && sessionsRes.status === 200) {
        if (sessionsRes.cookies.length > 0) {
          const current: string = await Prefs.getCookieAsync(this.hostId);
          const mergedSessions: string = mergeCookieHeader(current, sessionsRes.cookies);
          if (mergedSessions.length > 0 && mergedSessions !== current) {
            await Prefs.setCookie(this.hostId, mergedSessions);
          }
        }
        this.pairNotice = '';
        this.onSuccess(this.hostId);
        return;
      }
      this.pairNotice = PAIRED_UPSTREAM_EXPIRED_NOTICE;
      return;
    }
    this.pairNotice = PAIRED_LOGIN_NOTICE;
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
            this.onBack();
          })
        Text('登录电脑')
          .fontSize(20)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
      }
      .width('100%')
      .padding({ left: SPACING.s5, right: SPACING.s5, top: SPACING.s4, bottom: SPACING.s3 })

      Scroll() {
        Column({ space: SPACING.s4 }) {
          Column({ space: SPACING.s2 }) {
            Text(this.hostName.length > 0 ? this.hostName : '电脑')
              .fontSize(THEME_SECTION.size)
              .fontWeight(FontWeight.Bold)
              .fontColor(this.t().ink)
              .width('100%')
            Text(this.origin.length > 0 ? this.origin : '—')
              .fontSize(14)
              .fontColor(this.t().muted)
              .width('100%')
          }
          .width('100%')
          .padding(SPACING.s4)
          .backgroundColor(this.t().paper)
          .borderRadius(RADIUS.card)
          .border({ width: SIZES.border, color: this.t().line })

          if (!this.hostFound) {
            Text(this.errorText.length > 0 ? this.errorText : '电脑不存在或已被删除')
              .fontSize(14)
              .fontColor(this.t().danger)
              .backgroundColor(this.t().cut)
              .padding(SPACING.s3)
              .borderRadius(RADIUS.control)
              .width('100%')
          } else {
            Row({ space: SPACING.s2 }) {
              Button('账号密码登录')
                .layoutWeight(1)
                .height(40)
                .fontSize(14)
                .fontColor(this.mode === 'password' ? this.t().onPrimary : this.t().signal)
                .backgroundColor(this.mode === 'password' ? this.t().primary : this.t().tint)
                .borderRadius(RADIUS.control)
                .onClick(() => {
                  this.mode = 'password';
                  this.errorText = '';
                })
              Button('用配对码连接')
                .layoutWeight(1)
                .height(40)
                .fontSize(14)
                .fontColor(this.mode === 'pair' ? this.t().onPrimary : this.t().signal)
                .backgroundColor(this.mode === 'pair' ? this.t().primary : this.t().tint)
                .borderRadius(RADIUS.control)
                .onClick(() => {
                  this.mode = 'pair';
                  this.errorText = '';
                })
            }
            .width('100%')

            if (this.pairNotice.length > 0 && this.mode === 'password') {
              Text(this.pairNotice)
                .fontSize(14)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().signal)
                .backgroundColor(this.t().tint)
                .padding(SPACING.s3)
                .borderRadius(RADIUS.control)
                .width('100%')
                .lineHeight(20)
            }

            if (this.mode === 'password') {
            Column({ space: SPACING.s3 }) {
              Text('用户名')
                .fontSize(13)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().muted)
                .width('100%')
              TextInput({ text: this.username, placeholder: 'Hermes 登录用户名' })
                .width('100%')
                .height(46)
                .fontSize(15)
                .fontColor(this.t().ink)
                .placeholderColor(this.t().control)
                .backgroundColor(this.t().soft)
                .borderRadius(RADIUS.control)
                .onChange((value: string) => {
                  this.username = value;
                  this.errorText = '';
                })

              Text('密码')
                .fontSize(13)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().muted)
                .width('100%')
              TextInput({ text: this.password, placeholder: '密码只在本次登录使用，不会保存' })
                .type(InputType.Password)
                .width('100%')
                .height(46)
                .fontSize(15)
                .fontColor(this.t().ink)
                .placeholderColor(this.t().control)
                .backgroundColor(this.t().soft)
                .borderRadius(RADIUS.control)
                .onChange((value: string) => {
                  this.password = value;
                  this.errorText = '';
                })

              Text('登录会同时建立上游会话 Cookie 与 Hub 设备 Cookie（自动配对），随后用 /hub/me 确认配对状态。密码不会写入本地存储。')
                .fontSize(THEME_CAPTION.size)
                .fontColor(this.t().muted)
                .lineHeight(20)
                .width('100%')
            }
            .width('100%')
            .padding(SPACING.s4)
            .backgroundColor(this.t().paper)
            .borderRadius(RADIUS.card)
            .border({ width: SIZES.border, color: this.t().line })

            if (this.errorText.length > 0) {
              Text(this.errorText)
                .fontSize(13)
                .fontColor(this.t().danger)
                .backgroundColor(this.t().cut)
                .padding(SPACING.s3)
                .borderRadius(RADIUS.control)
                .width('100%')
                .lineHeight(20)
            }

            Button(this.loading ? '登录中…' : '登录')
              .width('100%')
              .height(48)
              .fontSize(16)
              .fontWeight(FontWeight.Medium)
              .fontColor(this.t().onPrimary)
              .backgroundColor(this.t().primary)
              .borderRadius(RADIUS.control)
              .enabled(!this.loading && !this.pairing)
              .onClick(() => {
                this.submit();
              })
            } else {
              Column({ space: SPACING.s3 }) {
                Text('6 位配对码')
                  .fontSize(13)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.t().muted)
                  .width('100%')
                TextInput({ text: this.pairCode, placeholder: '6 位数字，例如 418302' })
                  .type(InputType.Number)
                  .maxLength(6)
                  .width('100%')
                  .height(46)
                  .fontSize(18)
                  .fontColor(this.t().ink)
                  .placeholderColor(this.t().control)
                  .backgroundColor(this.t().soft)
                  .borderRadius(RADIUS.control)
                  .onChange((value: string) => {
                    this.pairCode = value;
                    this.errorText = '';
                  })

                Text(PAIR_CODE_HINT)
                  .fontSize(THEME_CAPTION.size)
                  .fontColor(this.t().muted)
                  .lineHeight(20)
                  .width('100%')

                Text('设备名')
                  .fontSize(13)
                  .fontWeight(FontWeight.Medium)
                  .fontColor(this.t().muted)
                  .width('100%')
                TextInput({ text: this.deviceName, placeholder: DEFAULT_DEVICE_NAME })
                  .width('100%')
                  .height(46)
                  .fontSize(15)
                  .fontColor(this.t().ink)
                  .placeholderColor(this.t().control)
                  .backgroundColor(this.t().soft)
                  .borderRadius(RADIUS.control)
                  .onChange((value: string) => {
                    this.deviceName = value;
                    this.errorText = '';
                  })

                Text('配对码只用于向这台电脑登记本机设备（6 位数字、10 分钟有效）；配对成功后仍需输入账号密码完成上游登录。')
                  .fontSize(THEME_CAPTION.size)
                  .fontColor(this.t().muted)
                  .lineHeight(20)
                  .width('100%')
              }
              .width('100%')
              .padding(SPACING.s4)
              .backgroundColor(this.t().paper)
              .borderRadius(RADIUS.card)
              .border({ width: SIZES.border, color: this.t().line })

              if (this.errorText.length > 0) {
                Text(this.errorText)
                  .fontSize(13)
                  .fontColor(this.t().danger)
                  .backgroundColor(this.t().cut)
                  .padding(SPACING.s3)
                  .borderRadius(RADIUS.control)
                  .width('100%')
                  .lineHeight(20)
              }

              Button(this.pairing ? '配对中…' : '用配对码连接')
                .width('100%')
                .height(48)
                .fontSize(16)
                .fontWeight(FontWeight.Medium)
                .fontColor(this.t().onPrimary)
                .backgroundColor(this.t().primary)
                .borderRadius(RADIUS.control)
                .enabled(!this.pairing && !this.loading)
                .onClick(() => {
                  this.submitPair();
                })
            }
          }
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
