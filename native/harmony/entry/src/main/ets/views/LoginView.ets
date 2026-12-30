import { http } from '@kit.NetworkKit';
import { HostEntry, HubMe, LoginRequest, LoginResponse } from '../model/Models';
import { mergeCookieHeader } from '../net/CookieJar';
import { HubHttp, HubRequest, HubResponse, loginErrorMessage } from '../net/HubHttp';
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
 * 登录页（M1）：
 * POST /auth/password-login {provider:"basic",username,password,next:"/"}
 * → 合并 Set-Cookie（上游会话 cookie + hermes_hub_device）
 * → GET /hub/me 确认 paired:true
 * 密码只存在内存里，不写盘、不打印。
 */
@Component
export struct LoginView {
  @Prop hostId: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onSuccess: (hostId: string) => void = (hostId: string) => {
    hostId.length;
  };
  onBack: () => void = () => {
  };

  @State hostFound: boolean = false;
  @State hostName: string = '';
  @State origin: string = '';
  @State username: string = '';
  @State password: string = '';
  @State loading: boolean = false;
  @State errorText: string = '';

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  aboutToAppear(): void {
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
    this.loading = false;
    this.onSuccess(this.hostId);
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
              .enabled(!this.loading)
              .onClick(() => {
                this.submit();
              })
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
