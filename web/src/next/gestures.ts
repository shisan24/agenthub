import { useEffect } from "react";

/**
 * 手机端全局手势：
 * 1) 左边缘右滑 → 点当前可见的「返回」按钮（无需各页单独接线）；
 * 2) 底部 Sheet 下拉关闭（跟手拖动，松手超过阈值淡出并点遮罩关闭）。
 * 只监听 touch，不影响鼠标操作；页面有弹层时边缘手势让位给弹层。
 */
export function useMobileGestures() {
  useEffect(() => {
    /* ---------------- 左边缘右滑返回 ---------------- */
    let edgeActive = false;
    let edgeStartX = 0;
    let edgeStartY = 0;
    let edgeStartT = 0;
    let edgeDx = 0;

    const findBack = (): HTMLButtonElement | null => {
      const list = Array.from(document.querySelectorAll<HTMLButtonElement>('button[aria-label^="返回"]'));
      for (const b of list) {
        const r = b.getBoundingClientRect();
        if (r.width > 0 && r.height > 0 && !b.disabled) return b;
      }
      return null;
    };

    const onEdgeStart = (e: TouchEvent) => {
      if (e.touches.length !== 1) return;
      // 鸿蒙原生壳自己处理系统返回手势（onBackPress -> 原生桥），网页不再抢边缘手势
      if ((window as any).HermesNative) return;
      if (document.querySelector(".n-sheet, .n-sheet-mask")) return;
      const t = e.touches[0];
      if (t.clientX > 30) return;
      const target = e.target as Element | null;
      if (target?.closest?.("input, textarea, select, .n-tabbar")) return;
      if (!findBack()) return;
      edgeActive = true;
      edgeStartX = t.clientX;
      edgeStartY = t.clientY;
      edgeStartT = Date.now();
      edgeDx = 0;
    };

    const onEdgeMove = (e: TouchEvent) => {
      if (!edgeActive) return;
      if (e.touches.length !== 1) {
        edgeActive = false;
        return;
      }
      const t = e.touches[0];
      const dx = t.clientX - edgeStartX;
      const dy = t.clientY - edgeStartY;
      if (dx > 10 && dx > Math.abs(dy) * 1.15) {
        edgeDx = dx;
        if (e.cancelable) e.preventDefault();
      } else if (Math.abs(dy) > 14) {
        edgeActive = false;
        edgeDx = 0;
      }
    };

    const onEdgeEnd = (e: TouchEvent) => {
      if (!edgeActive) return;
      edgeActive = false;
      const dt = Date.now() - edgeStartT;
      const last = e.changedTouches?.[0]?.clientX ?? edgeStartX;
      const finalDx = last - edgeStartX;
      const moved = edgeDx;
      edgeDx = 0;
      // 以最后一次触点位置为准：中途退回起点不算返回
      if (moved > 0 && finalDx >= 68 && dt < 700) {
        findBack()?.click();
      }
    };
    const onEdgeCancel = () => {
      edgeActive = false;
      edgeDx = 0;
    };

    /* ---------------- Sheet 下拉关闭 ---------------- */
    let sh: HTMLElement | null = null;
    let mask: HTMLElement | null = null;
    let dragActive = false;
    let dragging = false;
    let startX = 0;
    let startY = 0;
    let startT = 0;
    let lastY = 0;
    let lastT = 0;

    const scrollableAtTop = (target: Element | null, stop: HTMLElement): boolean => {
      let a: Element | null = target;
      while (a && a !== stop) {
        if (a.scrollTop > 0) return false;
        a = a.parentElement;
      }
      return stop.scrollTop <= 0;
    };

    const resetSheetStyles = (el: HTMLElement | null, mk: HTMLElement | null) => {
      if (el) {
        el.style.transition = "";
        el.style.transform = "";
        el.style.animation = "";
        delete el.dataset.gestureDrag;
      }
      if (mk) {
        mk.style.transition = "";
        mk.style.opacity = "";
      }
    };

    const onDragStart = (e: TouchEvent) => {
      if (e.touches.length !== 1) return;
      const target = e.target as Element | null;
      const sheet = target?.closest?.(".n-sheet") as HTMLElement | null;
      if (!sheet) return;
      if (target?.closest?.("input, textarea, select")) return;
      if (!scrollableAtTop(target, sheet)) return;
      // 动画/过渡期间不抢手势
      if (sheet.dataset.gestureDrag === "1") return;
      sh = sheet;
      mask = sheet.closest(".n-sheet-mask") as HTMLElement | null;
      dragActive = true;
      dragging = false;
      const t = e.touches[0];
      startX = t.clientX;
      startY = t.clientY;
      startT = Date.now();
      lastY = startY;
      lastT = startT;
    };

    const onDragMove = (e: TouchEvent) => {
      if (!dragActive || !sh) return;
      if (e.touches.length !== 1) {
        dragActive = false;
        resetSheetStyles(sh, mask);
        sh = null; mask = null; dragging = false;
        return;
      }
      const t = e.touches[0];
      const dy = t.clientY - startY;
      const dx = t.clientX - startX;
      if (!dragging) {
        if (dy > 6 && dy > Math.abs(dx) * 0.7) {
          dragging = true;
          sh.dataset.gestureDrag = "1";
          sh.style.animation = "none";
          sh.style.transition = "none";
        } else if (Math.abs(dx) > 8 && Math.abs(dx) > Math.abs(dy)) {
          dragActive = false;
          sh = null; mask = null;
          return;
        } else if (dy < -10) {
          dragActive = false;
          sh = null; mask = null;
          return;
        }
      }
      if (!dragging) return;
      if (dy > 0) {
        if (e.cancelable) e.preventDefault();
        sh.style.transform = `translateY(${dy}px)`;
        if (mask) mask.style.opacity = String(Math.max(0.35, 1 - dy / 520));
        lastY = t.clientY;
        lastT = Date.now();
      }
    };

    const finishDrag = (cancel = false) => {
      if (!dragActive || !sh) return;
      dragActive = false;
      const sheet = sh;
      const mk = mask;
      sh = null; mask = null;
      if (!dragging) return;
      dragging = false;
      const dy = lastY - startY;
      const dt = Math.max(1, lastT - startT);
      const velocity = dy / dt;
      const shouldClose = !cancel && (dy > 90 || (dy > 38 && velocity > 0.55));
      if (shouldClose) {
        sheet.style.transition = "transform 0.22s cubic-bezier(0.22, 1, 0.36, 1)";
        sheet.style.transform = "translateY(105%)";
        if (mk) {
          mk.style.transition = "opacity 0.18s ease";
          mk.style.opacity = "0";
        }
        window.setTimeout(() => {
          if (mk && mk.isConnected) {
            // 面板已经滑出屏幕，关闭时不再播第二遍退场
            mk.dataset.skip = "1";
            mk.click();
            // 父级可能拒绝关闭（未保存修改/忙碌中）：两帧后仍在就先滑回原位
            window.requestAnimationFrame(() => {
              window.requestAnimationFrame(() => {
                if (!mk.isConnected) return;
                delete mk.dataset.skip;
                sheet.style.transition = "transform 0.24s cubic-bezier(0.34, 1.35, 0.64, 1)";
                sheet.style.transform = "translateY(0)";
                mk.style.transition = "opacity 0.2s ease";
                mk.style.opacity = "";
                window.setTimeout(() => {
                  if (sheet.isConnected) resetSheetStyles(sheet, mk);
                }, 260);
              });
            });
          } else {
            resetSheetStyles(sheet, mk);
          }
        }, 190);
      } else {
        sheet.style.transition = "transform 0.24s cubic-bezier(0.34, 1.35, 0.64, 1)";
        sheet.style.transform = "translateY(0)";
        if (mk) {
          mk.style.transition = "opacity 0.2s ease";
          mk.style.opacity = "";
        }
        window.setTimeout(() => {
          if (sheet.isConnected) resetSheetStyles(sheet, mk);
        }, 260);
      }
    };

    const onDragEnd = () => finishDrag(false);
    const onDragCancel = () => finishDrag(true);

    /* ---------------- 鸿蒙原生壳返回键/边缘返回 → 网页内返回 ---------------- */
    (window as any).__hermesNativeBack = () => {
      // 多层 Sheet 只关最上层（DOM 顺序即打开顺序）
      const masks = document.querySelectorAll<HTMLElement>(".n-sheet-mask");
      const mask = masks[masks.length - 1];
      if (mask) {
        mask.click();
        return true;
      }
      const btn = findBack();
      if (btn) {
        btn.click();
        return true;
      }
      return false;
    };

    let lastBack = false;
    let backTimer: number | null = null;
    const syncBack = () => {
      backTimer = null;
      const nat = (window as any).HermesNative;
      if (!nat || typeof nat.setBackAvailable !== "function") return;
      const can = !!document.querySelector(".n-sheet-mask") || !!findBack();
      if (can !== lastBack) {
        lastBack = can;
        try {
          nat.setBackAvailable(can);
        } catch {}
      }
    };
    const scheduleBack = () => {
      if (backTimer == null) backTimer = window.setTimeout(syncBack, 30);
    };
    const backObserver = new MutationObserver(scheduleBack);
    backObserver.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["class", "aria-label"],
    });
    window.addEventListener("resize", scheduleBack);
    scheduleBack();

    document.addEventListener("touchstart", onEdgeStart, { passive: true });
    document.addEventListener("touchmove", onEdgeMove, { passive: false });
    document.addEventListener("touchend", onEdgeEnd);
    document.addEventListener("touchcancel", onEdgeCancel);

    document.addEventListener("touchstart", onDragStart, { passive: true });
    document.addEventListener("touchmove", onDragMove, { passive: false });
    document.addEventListener("touchend", onDragEnd);
    document.addEventListener("touchcancel", onDragCancel);

    return () => {
      backObserver.disconnect();
      if (backTimer != null) window.clearTimeout(backTimer);
      window.removeEventListener("resize", scheduleBack);
      delete (window as any).__hermesNativeBack;
      try {
        const nat = (window as any).HermesNative;
        if (nat && typeof nat.setBackAvailable === "function") nat.setBackAvailable(false);
      } catch {}
      document.removeEventListener("touchstart", onEdgeStart);
      document.removeEventListener("touchmove", onEdgeMove);
      document.removeEventListener("touchend", onEdgeEnd);
      document.removeEventListener("touchcancel", onEdgeCancel);
      document.removeEventListener("touchstart", onDragStart);
      document.removeEventListener("touchmove", onDragMove);
      document.removeEventListener("touchend", onDragEnd);
      document.removeEventListener("touchcancel", onDragCancel);
    };
  }, []);
}
