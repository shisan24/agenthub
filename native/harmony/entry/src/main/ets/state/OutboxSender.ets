/**
 * 发件箱重发（M3/M6）：独立短连接按原 host/profile/session 重新走 WS，
 * prompt.submit 沿用原 submission_id（服务端幂等去重），收到回执才 resolve。
 * - P1-1：带附件被拒（invalid_params / -32602）时，file.attach 取 ref_text 后一次性文本回退；
 * - P1-2：失败 reject 保留 RpcError（code != 0 为服务端明确拒绝，调用方据此记 failed/unknown）。
 * 不修改 ChatStore 当前会话状态（可在待办 Tab 直接重发）。
 */
import { HostEntry } from '../model/Models';
import { GatewayCallbacks, GatewaySocket, rpcErrorCodeOf } from '../net/GatewaySocket';
import { Prefs } from '../storage/Prefs';
import { buildAttachParams, planSubmitFallback, PromptSubmitFallbackParams, shouldFallbackAttachments } from './M6Logic';
import { buildResendPromptParams, OutboxAttachment, OutboxItem, OutboxPromptParams } from './OutboxStore';

async function attachRefs(socket: GatewaySocket, sessionId: string, attachments: OutboxAttachment[]): Promise<OutboxAttachment[]> {
  const out: OutboxAttachment[] = [];
  for (let i = 0; i < attachments.length; i++) {
    const a: OutboxAttachment = attachments[i];
    const copy: OutboxAttachment = { name: a.name, path: a.path, mime: a.mime };
    if (a.stagedUpload !== undefined) {
      copy.stagedUpload = a.stagedUpload;
    }
    const existing: string = a.ref !== undefined ? a.ref.trim() : '';
    if (existing.length > 0) {
      copy.ref = existing;
    } else {
      let ref: string = a.path;
      try {
        const res: Record<string, Object> = await socket.rpc('file.attach',
          buildAttachParams(sessionId, a.path, a.name, a.stagedUpload !== undefined ? a.stagedUpload : ''), 20000);
        const raw: Object | undefined = res['ref_text'];
        if (typeof raw === 'string' && raw.trim().length > 0) {
          ref = raw.trim();
        }
      } catch (err) {
        // file.attach 是 best-effort：失败回退 path
      }
      copy.ref = ref;
    }
    out.push(copy);
  }
  return out;
}

export function resendOutboxItem(host: HostEntry, item: OutboxItem): Promise<void> {
  return new Promise<void>((resolve: () => void, reject: (err: Error) => void) => {
    const socket: GatewaySocket = new GatewaySocket();
    let settled: boolean = false;
    let timer: number = -1;

    const finishOk = (): void => {
      if (settled) {
        return;
      }
      settled = true;
      if (timer !== -1) {
        clearTimeout(timer);
        timer = -1;
      }
      socket.stop();
      resolve();
    };

    const finishError = (err: Error): void => {
      if (settled) {
        return;
      }
      settled = true;
      if (timer !== -1) {
        clearTimeout(timer);
        timer = -1;
      }
      socket.stop();
      reject(err);
    };

    const submit = async (): Promise<void> => {
      const params: OutboxPromptParams = buildResendPromptParams(item, false);
      try {
        await socket.rpc('prompt.submit', params, 120000);
        finishOk();
        return;
      } catch (err) {
        const e: Error = err as Error;
        const code: number = rpcErrorCodeOf(e);
        if (item.attachments.length > 0 && shouldFallbackAttachments(code, e.message, item.attachments.length)) {
          try {
            const withRefs: OutboxAttachment[] = await attachRefs(socket, item.sessionId, item.attachments);
            const fb: PromptSubmitFallbackParams = planSubmitFallback(item.sessionId, item.submission_id,
              item.text, withRefs, false);
            const retryParams: OutboxPromptParams = {
              session_id: fb.session_id,
              text: fb.text,
              submission_id: fb.submission_id
            };
            if (fb.clarify_batch === true) {
              retryParams.clarify_batch = true;
            }
            await socket.rpc('prompt.submit', retryParams, 120000);
            finishOk();
            return;
          } catch (err2) {
            finishError(err2 as Error);
            return;
          }
        }
        finishError(e);
      }
    };

    const callbacks: GatewayCallbacks = {
      onStatus: (status: string, detail: string): void => {
        if (status === 'unauthorized' || status === 'forbidden') {
          finishError(new Error(detail.length > 0 ? detail : '登录状态无效'));
        }
      },
      onAuthFailed: (status: string, detail: string): void => {
        status.length;
        finishError(new Error(detail.length > 0 ? detail : '登录状态无效'));
      },
      onReady: (): void => {
        // P2-5：连接就绪后清除连接超时定时器，交由 RPC 自身 120s 超时控制
        if (timer !== -1) {
          clearTimeout(timer);
          timer = -1;
        }
        submit();
      }
    };
    socket.setCallbacks(callbacks);
    timer = setTimeout((): void => {
      finishError(new Error('等待连接超时（30 秒）'));
    }, 30000);

    Prefs.getCookieAsync(host.id).then((cookie: string): void => {
      if (settled) {
        return;
      }
      if (cookie.length === 0) {
        finishError(new Error('尚未登录，请先登录'));
        return;
      }
      socket.start(host.url, cookie, host.profile);
    }).catch((err: Error): void => {
      finishError(err);
    });
  });
}
