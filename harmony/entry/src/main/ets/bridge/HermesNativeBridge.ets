import { common, Want } from '@kit.AbilityKit';
import { preferences } from '@kit.ArkData';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { util } from '@kit.ArkTS';
import { notificationManager } from '@kit.NotificationKit';
import { connection } from '@kit.NetworkKit';

const DOMAIN = 0x0000;
const TAG = 'HermesBridge';

export class HermesNativeBridge {
  private prefs: preferences.Preferences | null = null;
  private context: common.UIAbilityContext | null = null;
  private keepAliveOn: boolean = false;
  private backAvailable: boolean = false;

  init(context: common.UIAbilityContext): void {
    this.context = context;
    try {
      this.prefs = preferences.getPreferencesSync(context, { name: 'hermes_shared' });
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'prefs init failed: %{public}s', JSON.stringify(err));
    }
  }

  getShared(key: string): string {
    if (!this.prefs) {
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
    if (!this.prefs) {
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
    const v = AppStorage.get<string>('hermesPendingShare');
    return v ? v : '';
  }

  getPendingOpenSession(): string {
    const v = AppStorage.get<string>('hermesPendingSession');
    if (v) {
      AppStorage.setOrCreate('hermesPendingSession', '');
    }
    return v ? v : '';
  }

  saveFile(name: string, mime: string, base64: string): boolean {
    if (!this.context) {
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
    try {
      return notificationManager.isNotificationEnabledSync();
    } catch (err) {
      hilog.error(DOMAIN, TAG, 'isNotifyEnabled failed: %{public}s', JSON.stringify(err));
      return false;
    }
  }

  requestNotifyPermission(): void {
    if (!this.context) {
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
    this.publish(title, body);
  }

  notifyDeep(title: string, body: string, sessionId: string): void {
    if (sessionId) {
      AppStorage.setOrCreate('hermesPendingSession', sessionId);
    }
    this.publish(title, body);
  }

  openUrl(url: string): boolean {
    if (!url || !(url.startsWith('http://') || url.startsWith('https://'))) {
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
