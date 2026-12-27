import { AbilityConstant, ConfigurationConstant, UIAbility, Want } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { window } from '@kit.ArkUI';

const DOMAIN = 0x0000;
const TAG = 'HermesAbility';

function pickShareText(want: Want): string {
  const params = want.parameters;
  if (!params) {
    return '';
  }
  const keys: string[] = ['text', 'content', 'ability.params.content', 'ohos.extra.param.key.content'];
  for (let i = 0; i < keys.length; i++) {
    const v = params[keys[i]];
    if (typeof v === 'string' && v.trim().length > 0) {
      return v;
    }
  }
  return '';
}

function pickSessionId(want: Want): string {
  const params = want.parameters;
  if (params) {
    const keys: string[] = ['sessionId', 'session_id', 'session'];
    for (let i = 0; i < keys.length; i++) {
      const v = params[keys[i]];
      if (typeof v === 'string' && v.trim().length > 0) {
        return v;
      }
    }
  }
  return '';
}

export default class EntryAbility extends UIAbility {
  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    this.context.getApplicationContext().setColorMode(ConfigurationConstant.ColorMode.COLOR_MODE_DARK);
    this.handleWant(want);
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onCreate');
  }

  onNewWant(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    this.handleWant(want);
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onNewWant');
  }

  private handleWant(want: Want): void {
    const share = pickShareText(want);
    if (share) {
      AppStorage.setOrCreate('hermesPendingShare', share);
      hilog.info(DOMAIN, TAG, 'pending share len=%{public}d', share.length);
    }
    const session = pickSessionId(want);
    if (session) {
      AppStorage.setOrCreate('hermesPendingSession', session);
    }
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
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onForeground');
  }

  onBackground(): void {
    hilog.info(DOMAIN, TAG, '%{public}s', 'Ability onBackground');
  }
}
