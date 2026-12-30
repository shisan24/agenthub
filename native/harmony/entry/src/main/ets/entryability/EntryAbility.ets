import { AbilityConstant, Configuration, ConfigurationConstant, UIAbility, Want } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { window } from '@kit.ArkUI';
import { resolveDarkMode, THEME_MODE_SYSTEM } from '../state/ThemeMode';
import {
  NotificationTarget,
  serializeNotificationTarget,
  targetFromWantParams
} from '../state/NotificationLogic';
import { PendingShare, extractSharedText, newShareId, serializePendingShare } from '../state/ShareStore';

const DOMAIN = 0x0000;
const TAG = 'AgentHubNative';

export default class EntryAbility extends UIAbility {
  /**
   * 主题三段：跟随系统 / 浅色 / 深色（Prefs.theme_mode_v1 持久化）。
   * systemDark 始终记录系统深浅色；isDark 按当前模式解析（跟随系统时才随系统变）。
   */
  private updateColorMode(colorMode: ConfigurationConstant.ColorMode | undefined): void {
    const systemDark: boolean = colorMode === ConfigurationConstant.ColorMode.COLOR_MODE_DARK;
    AppStorage.setOrCreate<boolean>('systemDark', systemDark);
    const storedMode: string | undefined = AppStorage.get<string>('themeMode');
    const mode: string = storedMode === undefined ? THEME_MODE_SYSTEM : storedMode;
    AppStorage.setOrCreate<boolean>('isDark', resolveDarkMode(mode, systemDark));
  }

  /**
   * 通知点击 / 分享入站统一入口：onCreate（冷启动）与 onNewWant（热启动）都读 Want。
   * - 通知目标 → AppStorage.pendingNotificationTarget（Index 就绪后校验 host/profile 再路由）
   * - 分享文本 → generate shareId → AppStorage.pendingShareJson（Index 就绪后持久化并弹目标面板）
   * 不打印目标/文本内容，只记来源与动作。
   */
  private handleIncomingWant(want: Want, source: string): void {
    const params: Record<string, Object> | undefined = want.parameters;
    if (params === undefined || params === null) {
      return;
    }
    const target: NotificationTarget | null = targetFromWantParams(params);
    if (target !== null) {
      AppStorage.setOrCreate<string>('pendingNotificationTarget', serializeNotificationTarget(target));
      const navSeq: number | undefined = AppStorage.get<number>('pendingNavSeq');
      AppStorage.setOrCreate<number>('pendingNavSeq', (navSeq === undefined ? 0 : navSeq) + 1);
      hilog.info(DOMAIN, TAG, 'notification target received source=%{public}s', source);
    }
    const action: string = typeof want.action === 'string' ? want.action : '';
    const type: string = typeof want.type === 'string' ? want.type : '';
    const shareLike: boolean = action === 'ohos.want.action.sendData' || type === 'text/plain';
    if (shareLike) {
      const text: string = extractSharedText(params);
      if (text.trim().length > 0) {
        const now: number = Date.now();
        const shareId: string = newShareId(now, Math.floor(Math.random() * 2147483647));
        const pending: PendingShare = {
          shareId: shareId,
          text: text,
          receivedAt: now
        };
        AppStorage.setOrCreate<string>('pendingShareJson', serializePendingShare(pending));
        const shareSeq: number | undefined = AppStorage.get<number>('pendingShareSeq');
        AppStorage.setOrCreate<number>('pendingShareSeq', (shareSeq === undefined ? 0 : shareSeq) + 1);
        hilog.info(DOMAIN, TAG, 'share received source=%{public}s', source);
      }
    }
  }

  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    // 初始写 system；持久化主题由 Index.bootstrap 在 Prefs.init 之后 Prefs.syncTheme 覆盖
    AppStorage.setOrCreate<string>('themeMode', THEME_MODE_SYSTEM);
    AppStorage.setOrCreate<boolean>('appForeground', true);
    this.updateColorMode(this.context.config.colorMode);
    this.handleIncomingWant(want, 'onCreate');
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onCreate');
  }

  onNewWant(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    this.handleIncomingWant(want, 'onNewWant');
    AppStorage.setOrCreate<boolean>('appForeground', true);
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onNewWant');
  }

  onConfigurationUpdate(newConfig: Configuration): void {
    // 系统切换深浅色时更新 systemDark；仅「跟随系统」模式会改变 isDark
    this.updateColorMode(newConfig.colorMode);
    hilog.info(DOMAIN, TAG, 'color mode updated: %{public}s', this.context.config.colorMode ===
    ConfigurationConstant.ColorMode.COLOR_MODE_DARK ? 'dark' : 'light');
  }

  onDestroy(): void {
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onDestroy');
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onWindowStageCreate');
    windowStage.loadContent('pages/Index', (err) => {
      if (err.code) {
        hilog.error(DOMAIN, TAG, 'Failed to load the content. Cause: %{public}s', JSON.stringify(err));
        return;
      }
      hilog.info(DOMAIN, TAG, 'Succeeded in loading the content.');
    });
  }

  onWindowStageDestroy(): void {
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onWindowStageDestroy');
  }

  onForeground(): void {
    AppStorage.setOrCreate<boolean>('appForeground', true);
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onForeground');
  }

  onBackground(): void {
    AppStorage.setOrCreate<boolean>('appForeground', false);
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onBackground');
  }
}
