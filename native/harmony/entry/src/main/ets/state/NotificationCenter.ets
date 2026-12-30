import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { ChatEventNotice, ChatEventSink, chatStore } from './ChatStore';
import {
  NOTIFY_EVENT_APPROVAL_REQUEST,
  NOTIFY_EVENT_CLARIFY_REQUEST,
  NOTIFY_EVENT_MESSAGE_COMPLETE,
  NOTIFY_EVENT_SERVER_REQUEST,
  NotifyDecision,
  NotifyInput,
  NotificationCopy,
  NotificationTarget,
  decideNotification,
  eventIdFor,
  makeNotificationTarget,
  notificationCopyFor
} from './NotificationLogic';
import { NotificationService } from './NotificationService';
import { NOTIFY_STATE_DISABLED, NotifyPrefs, shouldPublishForKind } from './M7Logic';
import {
  PendingInboxItem,
  inboxNotifyKey,
  inboxScope,
  selectInboxNotifications
} from './M13Logic';
import { Prefs } from '../storage/Prefs';

const DOMAIN = 0x0000;
const TAG = 'AgentHubNotifyCenter';

/**
 * 应用层通知中心（M4）：
 * - Index 启动后 attach(context)：注册 ChatStore 事件旁路；
 * - 收到 approval.request / clarify.request / message.complete / 服务端审批请求时，
 *   由纯逻辑 decideNotification 判断（去重 + 非当前会话或后台才通知）；
 * - 通过 NotificationService 发本地通知，目标带 sessionId/profile/serverId/kind；
 * - 去重键（prompt_id / request_id / 会话+turn）持久化到 preferences，不落正文/命令。
 */
export class NotificationCenter {
  private static attached: boolean = false;
  private static context: common.UIAbilityContext | null = null;
  private static sink: ChatEventSink | null = null;

  static attach(context: common.UIAbilityContext | null): void {
    NotificationCenter.context = context;
    if (NotificationCenter.attached) {
      return;
    }
    NotificationCenter.attached = true;
    const sink: ChatEventSink = {
      onChatEvent: (notice: ChatEventNotice): void => {
        NotificationCenter.handleNotice(notice);
      },
      onInboxDiscovered: (items: PendingInboxItem[], hostId: string, profile: string,
        activeSessionId: string): void => {
        NotificationCenter.handleInboxDiscovered(items, hostId, profile, activeSessionId);
      }
    };
    NotificationCenter.sink = sink;
    chatStore.addEventSink(sink);
  }

  /**
   * M13：轮询新发现的跨会话待办 → 本地通知。
   * 仅 approval/clarify、非当前会话、未通知过（inbox:<scope>:<sid>:<id> 持久化账本）才发；
   * 偏好关闭或系统通知未开启时不发也不记键。文案只含标签 + 会话标题。
   */
  private static handleInboxDiscovered(items: PendingInboxItem[], hostId: string, profile: string,
    activeSessionId: string): void {
    if (hostId.length === 0 || items.length === 0) {
      return;
    }
    const scope: string = inboxScope(hostId, profile);
    const notified: string[] = Prefs.loadNotifiedKeys();
    const fresh: PendingInboxItem[] = selectInboxNotifications(items, notified, scope, activeSessionId);
    if (fresh.length === 0) {
      return;
    }
    const prefs: NotifyPrefs = Prefs.loadNotifyPrefs();
    if (!shouldPublishForKind('approval', prefs)) {
      return;
    }
    if (NotificationService.checkEnabledStateSync() === NOTIFY_STATE_DISABLED) {
      return;
    }
    for (let i = 0; i < fresh.length; i++) {
      const item: PendingInboxItem = fresh[i];
      const key: string = inboxNotifyKey(scope, item.sessionId, item.id);
      const eventId: string = eventIdFor(key);
      const target: NotificationTarget = makeNotificationTarget(item.sessionId, profile, hostId,
        item.method, eventId, Date.now());
      const copy: NotificationCopy = notificationCopyFor(item.method, item.sessionTitle);
      Prefs.appendNotifiedKey(key).catch((): void => {
        // 去重账本写失败不阻塞通知
      });
      NotificationService.publishLocal(copy, target, NotificationCenter.context).then((ok: boolean): void => {
        hilog.info(DOMAIN, TAG, 'inbox notification id=%{public}s ok=%{public}s', eventId, ok ? 'true' : 'false');
      }).catch((): void => {
        // 发布失败不抛出
      });
    }
  }

  private static handleNotice(notice: ChatEventNotice): void {
    if (notice.hostId.length === 0) {
      return;
    }
    const fgRaw: boolean | undefined = AppStorage.get<boolean>('appForeground');
    const appForeground: boolean = fgRaw === undefined ? true : fgRaw;
    const input: NotifyInput = {
      eventType: notice.eventType,
      kind: notice.approvalKind,
      sessionId: notice.sessionId,
      promptId: notice.promptId,
      requestId: notice.requestId,
      turnId: notice.turnId,
      seq: notice.seq
    };
    const notified: string[] = Prefs.loadNotifiedKeys();
    const decision: NotifyDecision = decideNotification(input, notice.activeSessionId, appForeground, notified);
    if (!decision.notify) {
      return;
    }
    // M7：按用户偏好过滤（审批/澄清 / 完成两个开关，默认开）；关闭时不发也不记去重键
    const prefs: NotifyPrefs = Prefs.loadNotifyPrefs();
    if (!shouldPublishForKind(decision.kind, prefs)) {
      return;
    }
    if (NotificationService.checkEnabledStateSync() === NOTIFY_STATE_DISABLED) {
      // 用户明确未开启系统通知：不发、不记去重键（开启后由后续事件正常通知）
      return;
    }
    const profile: string = notice.profile.length > 0 ? notice.profile : 'default';
    const eventId: string = eventIdFor(decision.dedupeKey);
    const target: NotificationTarget = makeNotificationTarget(notice.sessionId, profile, notice.hostId,
      decision.kind, eventId, Date.now());
    const copy: NotificationCopy = notificationCopyFor(decision.kind, notice.sessionTitle);
    // 先写入去重键（putSync 同步生效），再发布，避免同一 prompt_id/request_id 连发
    Prefs.appendNotifiedKey(decision.dedupeKey).catch((): void => {
      // 去重账本写失败不阻塞通知
    });
    NotificationService.publishLocal(copy, target, NotificationCenter.context).then((ok: boolean): void => {
      hilog.info(DOMAIN, TAG, 'local notification kind=%{public}s ok=%{public}s',
        decision.kind, ok ? 'true' : 'false');
    }).catch((): void => {
      // 发布失败不抛出（错误已由 service 记录）
    });
  }
}
