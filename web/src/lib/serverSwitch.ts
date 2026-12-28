import type { ServerEntry } from "../types";
import { buildServerHandoffUrl, canonicalOrigin, normalizeBase } from "./api";
import { useStore } from "../store";

export type ServerSwitchResult = "local" | "handoff" | "native";

/**
 * 统一跨源切机入口（会话页电脑 Sheet 与电脑管理页共用）：
 * - 与当前页面同源：原地 selectServer(id) 换 Profile/重连；
 * - 跨源：生成带服务器清单与本次选中目标的交接完整链接；安卓壳有 HermesNative.openServer 时交回原生
 *   处理壳内打开/确认（返回 false 才整页跳转）；浏览器/PWA 顶层进入目标站。
 * 不放宽 Hub 跨域限制：跨源不在当前页直接取票/建连。
 */
export async function switchServer(s: ServerEntry): Promise<ServerSwitchResult> {
  const target = normalizeBase(s.url);
  if (!target) throw new Error("电脑地址为空");
  const store = useStore.getState();
  const pageOrigin = canonicalOrigin(location.origin);
  const targetOrigin = canonicalOrigin(target);
  if (pageOrigin && targetOrigin && targetOrigin === pageOrigin) {
    await store.selectServer(s.id);
    return "local";
  }
  // 跨源：先记最近使用并落盘，再生成交接链接（目标页按实际来源与 Profile 恢复；
  // sel* 明确告诉目标页「这次要切到哪台/哪个 Profile」，合并时只更新该条目）
  const hit = { ...s, lastUsed: Date.now() };
  store.upsertServer(hit);
  const list = useStore.getState().servers;
  const selected = list.find((x) => x.id === s.id) || hit;
  const handoffUrl = buildServerHandoffUrl(target, list, selected);
  try {
    const n = (window as any).HermesNative;
    if (n && typeof n.openServer === "function") {
      const handled = n.openServer(handoffUrl);
      if (handled !== false) return "native";
    }
  } catch {
    // 原生桥异常：退回顶层跳转
  }
  location.href = handoffUrl;
  return "handoff";
}
