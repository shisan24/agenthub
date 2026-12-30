/**
 * M5 新建会话（独立短连接 WS）+ 新会话草稿迁移。
 * 流程：取 Cookie → GatewaySocket（client.capabilities → gateway.ready）
 *       → session.create {source:"tool", profile}（protocol-v2 §4.3 / fixtures 4-5）
 *       → 拿 session_id 后关闭连接；失败保留 __new__ 草稿不动。
 */
import { HostEntry } from '../model/Models';
import { GatewayCallbacks, GatewaySocket } from '../net/GatewaySocket';
import { Prefs } from '../storage/Prefs';
import { NEW_SESSION_DRAFT_SID, planNewSessionDraftMove, NewDraftMovePlan } from './DraftStore';
import { buildSessionCreateParams, profileOrDefault, SessionCreateParams } from './M5Logic';

export interface SessionCreateOutcome {
  ok: boolean;
  sessionId: string;
  unauthorized: boolean;
  errorText: string;
}

export function createSessionForHost(host: HostEntry): Promise<SessionCreateOutcome> {
  return new Promise<SessionCreateOutcome>((resolve: (value: SessionCreateOutcome) => void) => {
    const socket: GatewaySocket = new GatewaySocket();
    let settled: boolean = false;
    let timer: number = -1;

    const finish = (outcome: SessionCreateOutcome): void => {
      if (settled) {
        return;
      }
      settled = true;
      if (timer !== -1) {
        clearTimeout(timer);
        timer = -1;
      }
      socket.stop();
      resolve(outcome);
    };

    const callbacks: GatewayCallbacks = {
      onStatus: (status: string, detail: string): void => {
        if (status === 'unauthorized') {
          finish({
            ok: false,
            sessionId: '',
            unauthorized: true,
            errorText: detail.length > 0 ? detail : '登录已过期，请重新登录'
          });
        } else if (status === 'forbidden') {
          finish({
            ok: false,
            sessionId: '',
            unauthorized: false,
            errorText: detail.length > 0 ? detail : '连接被拒绝'
          });
        }
      },
      onAuthFailed: (status: string, detail: string): void => {
        finish({
          ok: false,
          sessionId: '',
          unauthorized: status === 'unauthorized',
          errorText: detail.length > 0 ? detail : '登录状态无效，请重新登录'
        });
      },
      onReady: (): void => {
        const params: SessionCreateParams = buildSessionCreateParams(host.profile);
        socket.rpc('session.create', params, 15000).then((res: Record<string, Object>): void => {
          let sid: string = '';
          const raw: Object | undefined = res['session_id'];
          if (typeof raw === 'string') {
            sid = raw;
          }
          if (sid.length === 0) {
            const stored: Object | undefined = res['stored_session_id'];
            if (typeof stored === 'string') {
              sid = stored;
            }
          }
          if (sid.length === 0) {
            finish({ ok: false, sessionId: '', unauthorized: false, errorText: '网关未返回 session_id' });
            return;
          }
          finish({ ok: true, sessionId: sid, unauthorized: false, errorText: '' });
        }).catch((err: Error): void => {
          finish({
            ok: false,
            sessionId: '',
            unauthorized: false,
            errorText: '创建会话失败：' + err.message
          });
        });
      }
    };
    socket.setCallbacks(callbacks);
    timer = setTimeout((): void => {
      finish({
        ok: false,
        sessionId: '',
        unauthorized: false,
        errorText: '创建会话超时（25 秒），请检查网络后重试'
      });
    }, 25000);

    Prefs.getCookieAsync(host.id).then((cookie: string): void => {
      if (settled) {
        return;
      }
      if (cookie.length === 0) {
        finish({ ok: false, sessionId: '', unauthorized: true, errorText: '尚未登录，请先登录' });
        return;
      }
      socket.start(host.url, cookie, profileOrDefault(host.profile));
    }).catch((err: Error): void => {
      finish({ ok: false, sessionId: '', unauthorized: false, errorText: err.message });
    });
  });
}

/**
 * 把 __new__ 草稿迁到新会话：写入并读回校验成功后才清 __new__；
 * 目标已有非空草稿时不覆盖、不清 __new__；任何异常返回 false 且不丢 __new__ 草稿。
 */
export async function migrateNewSessionDraft(hostId: string, profile: string, sessionId: string): Promise<boolean> {
  const p: string = profileOrDefault(profile);
  if (hostId.length === 0 || p.length === 0 || sessionId.length === 0 || sessionId === NEW_SESSION_DRAFT_SID) {
    return false;
  }
  try {
    const newDraft: string = Prefs.getDraft(hostId, p, NEW_SESSION_DRAFT_SID);
    const existing: string = Prefs.getDraft(hostId, p, sessionId);
    const plan: NewDraftMovePlan = planNewSessionDraftMove(newDraft, existing, true);
    if (!plan.write) {
      return false;
    }
    await Prefs.saveDraft(hostId, p, sessionId, plan.text);
    if (Prefs.getDraft(hostId, p, sessionId) !== plan.text) {
      return false;
    }
    if (plan.clearNew) {
      await Prefs.clearDraft(hostId, p, NEW_SESSION_DRAFT_SID);
    }
    return true;
  } catch (err) {
    return false;
  }
}
