import { webview } from '@kit.ArkWeb';
import { common } from '@kit.AbilityKit';
import { HermesNativeBridge } from '../bridge/HermesNativeBridge';

@Entry
@Component
struct Index {
  private controller: webview.WebviewController = new webview.WebviewController();
  private bridge: HermesNativeBridge = new HermesNativeBridge();
  @StorageLink('hermesPendingShare') @Watch('onPendingShareChange') pendingShare: string = '';
  @StorageLink('hermesPendingSession') @Watch('onPendingSessionChange') pendingSession: string = '';

  aboutToAppear(): void {
    const ctx = getContext(this) as common.UIAbilityContext;
    this.bridge.init(ctx, this.controller);
  }

  onBackPress(): boolean {
    // 优先让网页自己退（关弹层 / 点可见返回按钮），避免系统返回直接退到桌面
    if (this.bridge.isBackAvailable()) {
      try {
        this.controller.runJavaScript('window.__hermesNativeBack && window.__hermesNativeBack()');
        return true;
      } catch (err) {
        // 继续走 WebView 历史
      }
    }
    if (this.controller.accessBackward()) {
      this.controller.backward();
      return true;
    }
    return false;
  }

  onPendingShareChange(): void {
    this.injectPendingShare();
  }

  onPendingSessionChange(): void {
    if (!this.pendingSession) {
      return;
    }
    try {
      this.controller.runJavaScript('window.__hermesCheckPendingSession && window.__hermesCheckPendingSession()');
    } catch (err) {
      // web 尚未就绪时下次 onPageEnd 再取
    }
  }

  private injectPendingShare(): void {
    if (!this.pendingShare) {
      return;
    }
    // 不在这里清空待分享：让页面自己通过 HermesNative.getPendingShare() 取走并在消费后清除，
    // 避免页面还没加载好（冷启动 / 还停在连接器页）时把分享丢掉。
    try {
      this.controller.runJavaScript('window.__hermesPullPendingShare && window.__hermesPullPendingShare()');
    } catch (err) {
      // 页面未就绪：保留 pendingShare，下次 onPageEnd 再取
    }
  }

  build() {
    Stack() {
      Web({ src: $rawfile('index.html'), controller: this.controller })
        .javaScriptAccess(true)
        .domStorageAccess(true)
        .databaseAccess(true)
        .fileAccess(false)
        .mixedMode(MixedMode.None)
        .javaScriptProxy({
          object: this.bridge,
          name: 'HermesNative',
          methodList: ['getShared', 'setShared', 'openUrl', 'setBackAvailable', 'getPendingShare', 'getPendingOpenSession',
            'saveFile', 'notify', 'notifyDeep', 'setKeepAlive', 'getLocalIp', 'isNotifyEnabled', 'requestNotifyPermission'],
          controller: this.controller
        })
        .onPageEnd(() => {
          this.injectPendingShare();
        })
        .width('100%')
        .height('100%')
        .backgroundColor('#0f0f10')
    }
    .width('100%')
    .height('100%')
    .backgroundColor('#0f0f10')
  }
}
