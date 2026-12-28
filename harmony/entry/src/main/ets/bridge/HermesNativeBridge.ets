import { common, Want } from '@kit.AbilityKit';
import { preferences } from '@kit.ArkData';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { util } from '@kit.ArkTS';
import { notificationManager } from '@kit.NotificationKit';
import { connection } from '@kit.NetworkKit';
import { webview } from '@kit.ArkWeb';

const DOMAIN = 0x0000;
const TAG = 'HermesBridge';

export class HermesNativeBridge {
  private prefs: preferences.Preferences | null = null;
  private context: common.UIAbilityContext | null = null;
  private controller: webview.WebviewController | null = null;
  private keepAliveOn: boolean = false;
  private backAvailable: boolean = false;

  init(context: common.UIAbilityContext, controller?: webview.WebviewController): void {
    this.context = context;
    this.controller = controller || null;
    try {
      this.prefs = preferences.getPreferencesSync(context, { name: 'hermes_shared' });
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'prefs init failed: %{public}s', JSON.stringify(err));
    }
  }

  /** 原生桥只对受信页面开放：本地连接器页（resource://）或 https / 本机、私网地址 */
  private isTrustedPage(): boolean {
    try {
      const url = this.controller ? this.controller.getUrl() : '';
      if (!url) {
        return false;
      }
      if (url.indexOf('resource://') === 0) {
        return true;
      }
      const p = url.indexOf('://');
      if (p <= 0) {
        return false;
      }
      const scheme = url.substring(0, p).toLowerCase();
      if (scheme !== 'http' && scheme !== 'https') {
        return false;
      }
      if (scheme === 'https') {
        return true;
      }
      let rest = url.substring(p + 3);
      let cut = -1;
      const cands: number[] = [rest.indexOf('/'), rest.indexOf('?'), rest.indexOf('#')];
      for (let i = 0; i < cands.length; i++) {
        if (cands[i] >= 0 && (cut < 0 || cands[i] < cut)) {
          cut = cands[i];
        }
      }
      if (cut >= 0) {
        rest = rest.substring(0, cut);
      }
      const at = rest.lastIndexOf('@');
      if (at >= 0) {
        rest = rest.substring(at + 1);
      }
      let host = rest;
      if (host.indexOf('[') === 0) {
        const e = host.indexOf(']');
        host = e > 0 ? host.substring(1, e) : host;
      } else {
        const c = host.indexOf(':');
        if (c >= 0) {
          host = host.substring(0, c);
        }
      }
      return this.isPrivateHost(host.toLowerCase());
    } catch (err) {
      return false;
    }
  }

  private isPrivateHost(host: string): boolean {
    if (!host) {
      return false;
    }
    if (host === 'localhost' || host === '127.0.0.1' || host === '::1') {
      return true;
    }
    if (host.indexOf(':') >= 0) {
      return host.indexOf('fc') === 0 || host.indexOf('fd') === 0 || host.indexOf('fe80') === 0;
    }
    const parts = host.split('.');
    if (parts.length !== 4) {
      return false;
    }
    const a = Number(parts[0]);
    const b = Number(parts[1]);
    if (a === 10 || a === 127) {
      return true;
    }
    if (a === 192 && b === 168) {
      return true;
    }
    if (a === 172 && b >= 16 && b <= 31) {
      return true;
    }
    if (a === 169 && b === 254) {
      return true;
    }
    if (a === 100 && b >= 64 && b <= 127) {
      return true;
    }
    return false;
  }

  getShared(key: string): string {
    if (!this.prefs || !this.isTrustedPage()) {
      return '';
    }
    try {
      const v = this.prefs.getSync(key, '');
      return typeof v === 'string' ? v : '';
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'getShared failed: %{public}s', JSON.stringify(err));
      return '';
    }
  }

  getLocalIp(): string {
    if (!this.isTrustedPage()) {
      return '';
    }
    try {
      const net = connection.getDefaultNetSync();
      if (!net || !net.netId) {
        return '';
      }
      const props = connection.getConnectionPropertiesSync(net);
      const links = props.linkAddresses || [];
      for (let i = 0; i < links.length; i++) {
        const addr = links[i].address.address || '';
        if (addr && addr.indexOf(':') < 0 && addr.indexOf('127.') !== 0) {
          return addr;
        }
      }
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'getLocalIp failed: %{public}s', JSON.stringify(err));
    }
    return '';
  }

  setShared(key: string, value: string): boolean {
    if (!this.prefs || !this.isTrustedPage()) {
      return false;
    }
    try {
      this.prefs.putSync(key, value);
      this.prefs.flush().catch((err: Error) => {
        hilog.error(DOMAIN, TAG, 'flush failed: %{public}s', JSON.stringify(err));
      });
      return true;
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'setShared failed: %{public}s', JSON.stringify(err));
      return false;
    }
  }

  getPendingShare(): string {
    if (!this.isTrustedPage()) {
      return '';
    }
    const v = AppStorage.get<string>('hermesPendingShare') || '';
    if (v) {
      // 页面确认取走后再清空：冷启动/页面没就绪时分享不会丢
      AppStorage.setOrCreate('hermesPendingShare', '');
    }
    return v;
  }

  getPendingOpenSession(): string {
    if (!this.isTrustedPage()) {
      return '';
    }
    const v = AppStorage.get<string>('hermesPendingSession');
    if (v) {
      AppStorage.setOrCreate('hermesPendingSession', '');
    }
    return v ? v : '';
  }

  saveFile(name: string, mime: string, base64: string): boolean {
    if (!this.context || !this.isTrustedPage()) {
      return false;
    }
    try {
      const safe = this.sanitizeName(name);
      if (!safe) {
        return false;
      }
      const helper = new util.Base64Helper();
      const bytes: Uint8Array = helper.decodeSync(base64);
      const dir = this.context.filesDir + '/Hermes';
      try {
        fileIo.mkdirSync(dir);
      } catch (e) {
        // directory already exists
      }
      const path = dir + '/' + safe;
      const file = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(file.fd, bytes.buffer as ArrayBuffer);
      fileIo.closeSync(file);
      hilog.info(DOMAIN, TAG, 'saved file: %{public}s (%{public}s)', path, mime);
      return true;
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'saveFile failed: %{public}s', JSON.stringify(err));
      return false;
    }
  }

  isNotifyEnabled(): boolean {
    if (!this.isTrustedPage()) {
      return false;
    }
    try {
      return notificationManager.isNotificationEnabledSync();
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'isNotifyEnabled failed: %{public}s', JSON.stringify(err));
      return false;
    }
  }

  requestNotifyPermission(): void {
    if (!this.context || !this.isTrustedPage()) {
      return;
    }
    try {
      notificationManager.requestEnableNotification(this.context).catch((err: Error) => {
        hilog.error(DOMAIN, TAG, 'requestEnableNotification failed: %{public}s', JSON.stringify(err));
      });
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'requestEnableNotification exception: %{public}s', JSON.stringify(err));
    }
  }

  notify(title: string, body: string): void {
    if (!this.isTrustedPage()) {
      return;
    }
    this.publish(title, body);
  }

  notifyDeep(title: string, body: string, sessionId: string): void {
    if (!this.isTrustedPage()) {
      return;
    }
    if (sessionId) {
      AppStorage.setOrCreate('hermesPendingSession', sessionId);
    }
    this.publish(title, body);
  }

  openUrl(url: string): boolean {
    if (!url || !(url.startsWith('http://') || url.startsWith('https://'))) {
      return false;
    }
    if (!this.isTrustedPage()) {
      return false;
    }
    if (!this.context) {
      return false;
    }
    try {
      const want: Want = { action: 'ohos.want.action.viewData', uri: url };
      this.context.startAbility(want).catch((err: Error) => {
        hilog.error(DOMAIN, TAG, 'openUrl failed: %{public}s', JSON.stringify(err));
      });
      return true;
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'openUrl exception: %{public}s', JSON.stringify(err));
      return false;
    }
  }

  setBackAvailable(on: boolean): boolean {
    this.backAvailable = on;
    return true;
  }

  isBackAvailable(): boolean {
    return this.backAvailable;
  }

  setKeepAlive(on: boolean): boolean {
    this.keepAliveOn = on;
    hilog.info(DOMAIN, TAG, 'setKeepAlive %{public}s', on ? 'on' : 'off');
    return true;
  }

  private publish(title: string, body: string): void {
    try {
      const request: notificationManager.NotificationRequest = {
        id: 1001,
        content: {
          notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
          normal: {
            title: title,
            text: body,
            additionalText: ''
          }
        }
      };
      notificationManager.publish(request).catch((err: Error) => {
        hilog.error(DOMAIN, TAG, 'notify failed: %{public}s', JSON.stringify(err));
      });
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'notify exception: %{public}s', JSON.stringify(err));
    }
  }

  private sanitizeName(raw: string): string {
    let s = raw ? raw.trim() : '';
    const cut = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
    if (cut >= 0) {
      s = s.substring(cut + 1);
    }
    s = s.replace(/[\\/:*?"<>|\x00-\x1f]/g, '').trim();
    while (s.startsWith('.')) {
      s = s.substring(1);
    }
    return s;
  }
}
