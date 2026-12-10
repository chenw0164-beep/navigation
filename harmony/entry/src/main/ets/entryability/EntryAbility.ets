import { AbilityConstant, UIAbility, Want } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'Navigation';

export default class EntryAbility extends UIAbility {
  onCreate(want: Want, launchParam: AbilityConstant.LaunchParam): void {
    hilog.info(DOMAIN, TAG, 'EntryAbility onCreate');
  }

  onDestroy(): void {
    hilog.info(DOMAIN, TAG, 'EntryAbility onDestroy');
  }

  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.loadContent('pages/Index', (err) => {
      if (err.code) {
        hilog.error(DOMAIN, TAG, 'loadContent 失败: %{public}s', JSON.stringify(err));
        return;
      }
      hilog.info(DOMAIN, TAG, 'loadContent 成功');
    });
  }

  onWindowStageDestroy(): void {
    hilog.info(DOMAIN, TAG, 'onWindowStageDestroy');
  }

  onForeground(): void {
    const next: number = (AppStorage.get<number>('appLifecycleTick') ?? 0) + 1;
    AppStorage.setOrCreate('appInBackground', false);
    AppStorage.setOrCreate('appLifecycleTick', next);
    hilog.info(DOMAIN, TAG, 'EntryAbility onForeground tick=%{public}d', next);
  }

  onBackground(): void {
    const next: number = (AppStorage.get<number>('appLifecycleTick') ?? 0) + 1;
    AppStorage.setOrCreate('appInBackground', true);
    AppStorage.setOrCreate('appLifecycleTick', next);
    hilog.info(DOMAIN, TAG, 'EntryAbility onBackground tick=%{public}d', next);
  }
}
