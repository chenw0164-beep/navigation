/**
 * 通知订阅扩展（无高德 key 路线）
 *
 * 原理：HarmonyOS 的 notificationExtensionSubscription 是给"蓝牙配件"用的官方接口——
 * 用户授权后，系统把指定应用（这里是高德 com.amap.hmapp）的通知转发给本扩展。
 * 我们从中解析导航文字，再通过 BLE 推给 ESP32。全程不需要高德 key。
 *
 * 本扩展与主界面不同进程，因此用 preferences（应用沙箱内共享）交换数据：
 *   key = notify_last   ：最近一条通知的原文（调试用）
 *   key = notify_navi   ：解析出的导航字段（JSON）
 */
import { NotificationSubscriberExtensionAbility, notificationExtensionSubscription } from '@kit.NotificationKit';
import { preferences } from '@kit.ArkData';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { common } from '@kit.AbilityKit';

const DOMAIN: number = 0x0002;
const TAG: string = 'AMAP-EXT';

export default class NaviNotificationExtension extends NotificationSubscriberExtensionAbility {
  onReceiveMessage(notificationInfo: notificationExtensionSubscription.NotificationInfo): void {
    const bundle: string = notificationInfo.bundleName;
    const title: string = notificationInfo.content.title;
    const text: string = notificationInfo.content.text;

    hilog.info(DOMAIN, TAG, '通知 bundle=%{public}s title=%{public}s text=%{public}s',
      bundle, title, text);

    // 只关心高德
    if (bundle !== 'com.amap.hmapp') {
      return;
    }
    this.saveToStore(title, text);
  }

  onCancelMessages(hashCodes: Array<string>): void {
    hilog.info(DOMAIN, TAG, '取消通知 %{public}d 条', hashCodes.length);
  }

  private async saveToStore(title: string, text: string): Promise<void> {
    try {
      const ctx = this.context as common.ExtensionContext;
      const store: preferences.Preferences = await preferences.getPreferences(ctx, 'navi');
      await store.put('notify_last', title + ' | ' + text);
      await store.put('notify_title', title);
      await store.put('notify_text', text);
      await store.put('notify_ts', Date.now());
      await store.flush();
    } catch (e) {
      hilog.error(DOMAIN, TAG, '写 preferences 失败: %{public}s', JSON.stringify(e));
    }
  }
}
