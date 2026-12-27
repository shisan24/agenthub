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
    this.bridge.init(ctx);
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
    const text = this.pendingShare;
    this.pendingShare = '';
    const encoded = JSON.stringify(text);
    const js = '(function(){var t=' + encoded + ';var n=0;var iv=setInterval(function(){' +
      'if(window.__hermesShare){window.__hermesShare(t);clearInterval(iv);}' +
      'else if(++n>40){clearInterval(iv);}},250);})();';
    this.controller.runJavaScript(js);
  }

  build() {
    Stack() {
      Web({ src: $rawfile('index.html'), controller: this.controller })
        .javaScriptAccess(true)
        .domStorageAccess(true)
        .databaseAccess(true)
        .fileAccess(true)
        .mixedMode(MixedMode.All)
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
