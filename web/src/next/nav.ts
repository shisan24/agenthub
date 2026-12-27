import { useStore, type Screen } from "../store";

const KEY = "hermes.next.subBack";
const SUB_SCREENS: Screen[] = ["servers", "settings", "tasks", "skills", "files", "git", "terminal"];

/** 清除二级页返回记录：直接 setScreen 跳转（非 backSub）或离开二级页前必须调用，避免残留的上一级导致返回跳错。 */
export function clearSub() {
  try {
    sessionStorage.removeItem(KEY);
  } catch {}
}

/** 打开二级页；from 记录返回目标（如从「更多设置」进「电脑」后返回仍回「更多设置」）。 */
export function openSub(screen: Screen, from?: Screen) {
  try {
    if (from && SUB_SCREENS.includes(from)) sessionStorage.setItem(KEY, from);
    else sessionStorage.removeItem(KEY);
  } catch {}
  useStore.getState().setScreen(screen);
}

/** 二级页返回：有记录的上一级就回上一级，否则回到带底栏的根界面（保留上次的 tab）。 */
export function backSub() {
  let prev = "";
  try {
    prev = sessionStorage.getItem(KEY) || "";
    sessionStorage.removeItem(KEY);
  } catch {}
  const target = SUB_SCREENS.includes(prev as Screen) ? (prev as Screen) : "chat";
  useStore.getState().setScreen(target);
}
