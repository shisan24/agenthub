import { notificationManager } from '@kit.NotificationKit';
import { common, Want, WantAgent, wantAgent } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import {
  NOTIFY_SLOT_SERVICE,
  NOTIFY_SLOT_SOCIAL,
  NotificationCopy,
  NotificationTarget,
  eventIdFor,
  notificationIdFor,
  notificationSlotFor,
  targetToWantParams
} from './NotificationLogic';
import {
  NOTIFY_STATE_DISABLED,
  NOTIFY_STATE_ENABLED,
  NOTIFY_STATE_UNKNOWN
} from './M7Logic';

const DOMAIN = 0x0000;
const TAG = 'AgentHubNotify';

/**
 * 本地通知封装（@kit.NotificationKit）：
 * - 权限：requestEnableNotification(context) 弹系统授权；isNotificationEnabled / Sync 查询开关
 * - 发布：NotificationRequest（BASIC_TEXT + normal{title, text} + notificationSlotType + wantAgent）
 * - 点击：wantAgent START_ABILITY 拉起 EntryAbility，parameters 带 sessionId/profile/serverId/kind
 * 约束：通知内容只来自 NotificationLogic.notificationCopyFor（标签 + 会话标题），不传命令/正文；
 *       日志只记动作与错误码，不打印通知文案。
 * 运行期（真机授权/发布/点击）UNVERIFIED。
 */
export class NotificationService {
  /** 系统通知授权状态：enabled | disabled | unknown（查询异常不再误报为未开启）。 */
  static async checkEnabledState(): Promise<string> {
    try {
      const enabled: boolean = await notificationManager.isNotificationEnabled();
      return enabled ? NOTIFY_STATE_ENABLED : NOTIFY_STATE_DISABLED;
    } catch (err) {
      NotificationService.logError('isNotificationEnabled', err as Object);
      return NOTIFY_STATE_UNKNOWN;
    }
  }

  static checkEnabledStateSync(): string {
    try {
      const enabled: boolean = notificationManager.isNotificationEnabledSync();
      return enabled ? NOTIFY_STATE_ENABLED : NOTIFY_STATE_DISABLED;
    } catch (err) {
      NotificationService.logError('isNotificationEnabledSync', err as Object);
      return NOTIFY_STATE_UNKNOWN;
    }
  }

  static async isEnabled(): Promise<boolean> {
    return (await NotificationService.checkEnabledState()) === NOTIFY_STATE_ENABLED;
  }

  static isEnabledSync(): boolean {
    return NotificationService.checkEnabledStateSync() === NOTIFY_STATE_ENABLED;
  }

  static async requestPermissionState(context: common.UIAbilityContext): Promise<string> {
    try {
      await notificationManager.requestEnableNotification(context);
    } catch (err) {
      NotificationService.logError('requestEnableNotification', err as Object);
    }
    return NotificationService.checkEnabledState();
  }

  static async requestPermission(context: common.UIAbilityContext): Promise<boolean> {
    return (await NotificationService.requestPermissionState(context)) === NOTIFY_STATE_ENABLED;
  }

  private static slotTypeFor(kind: string): notificationManager.SlotType {
    const slot: string = notificationSlotFor(kind);
    if (slot === NOTIFY_SLOT_SOCIAL) {
      return notificationManager.SlotType.SOCIAL_COMMUNICATION;
    }
    if (slot === NOTIFY_SLOT_SERVICE) {
      return notificationManager.SlotType.SERVICE_INFORMATION;
    }
    return notificationManager.SlotType.OTHER_TYPES;
  }

  private static logError(action: string, err: Object): void {
    let code: number = -1;
    let msg: string = '';
    if (err !== undefined && err !== null) {
      const be: BusinessError = err as BusinessError;
      code = typeof be.code === 'number' ? be.code : -1;
      msg = typeof be.message === 'string' ? be.message : '';
    }
    hilog.warn(DOMAIN, TAG, 'notification %{public}s failed code=%{public}d msg=%{public}s', action, code, msg);
  }

  private static bundleNameFor(context: common.UIAbilityContext | null): string {
    if (context !== null) {
      try {
        const name: string = context.abilityInfo.bundleName;
        if (name.length > 0) {
          return name;
        }
      } catch (err) {
        // 回退常量
      }
    }
    return 'com.tangxy.agenthubnative';
  }

  static async publishLocal(copy: NotificationCopy, target: NotificationTarget,
    context: common.UIAbilityContext | null): Promise<boolean> {
    if (NotificationService.checkEnabledStateSync() === NOTIFY_STATE_DISABLED) {
      return false;
    }
    try {
      const bundleName: string = NotificationService.bundleNameFor(context);
      const want: Want = {
        bundleName: bundleName,
        abilityName: 'EntryAbility',
        parameters: targetToWantParams(target)
      };
      const info: wantAgent.WantAgentInfo = {
        wants: [want],
        actionType: wantAgent.OperationType.START_ABILITY,
        requestCode: notificationIdFor(target.sessionId + ':' + target.kind),
        wantAgentFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG]
      };
      const agent: WantAgent = await wantAgent.getWantAgent(info);
      const eventId: string = target.eventId.length > 0 ? target.eventId : eventIdFor(target.sessionId + ':' + target.kind);
      const request: notificationManager.NotificationRequest = {
        id: notificationIdFor(target.sessionId + ':' + target.kind + ':' + eventId),
        content: {
          notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
          normal: {
            title: copy.title,
            text: copy.text
          }
        },
        notificationSlotType: NotificationService.slotTypeFor(target.kind),
        wantAgent: agent,
        tapDismissed: true,
        label: 'agenthub_' + target.kind,
        appMessageId: eventId.substring(0, 180)
      };
      await notificationManager.publish(request);
      return true;
    } catch (err) {
      NotificationService.logError('publish', err as Object);
      return false;
    }
  }
}
