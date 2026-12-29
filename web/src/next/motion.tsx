/* ============================================================
   AgentHub v0.31 · 动效基础 API（motion/react）
   ------------------------------------------------------------
   统一入口：页面与组件只从这里拿动效能力，不散落硬编码时长。
   依赖：motion ^15（import 路径为 motion/react）。

   主要导出：
     <MotionRoot>          根部 MotionConfig（reducedMotion 合并系统 + 应用开关）
     useMotionPrefs()      { reduced, lite, mode }
     setReducedMotion()    应用内「减少动态效果」开关（写 data-reduce + localStorage）
     setMotionLite()       低端降级开关（写 data-motion="lite" + localStorage）
     applyStoredMotionPrefs() 启动时把本地开关写回 html 属性（首帧即生效）

     <PageTransition>      页面转场：入 12px/240 E，退 8px/180 O；可被下一次操作打断
     pageVariants()        变体工厂（供自定义转场）
     SHARED_TRANSITION     共享元素（layoutId）过渡
     <SharedLayout>        LayoutGroup 包装（会话行 → 聊天标题/图标）

     <Sheet>               Bottom Sheet 进退场 + 拖拽基础（>90px 或 >38px 且 >0.55px/ms 关闭）
     <StaggerList>/<StaggerItem>  列表错峰：仅前 3 项 16ms
     <Pressable>           按钮按压 80 E / 松开 120 E，禁用无反馈
     risePresence / approvalPresence / toastPresence / scrimPresence
                           进退场变体（审批卡、Toast、遮罩）

   设计约束：
   - 减动（prefers-reduced-motion 或 data-reduce="true"）：停位移/错峰/循环/弹簧，
     保留 120ms 淡入、状态文本、焦点与关闭按钮；Sheet 手势直控保留、松手立即归位。
   - 低端（data-motion="lite"）：MotionConfig 关闭 transform/layout 动画，停错峰/循环/弹簧/模糊，
     缩为 120ms 淡入，手势保留。覆盖范围限于 motion/react 受 MotionConfig 管束的组件与 motion.tsx
     导出（裸 imperative animate 或未包 <MotionRoot> 的节点不受控；共享元素请用 sharedTransition()）。
   - 页面转场容器会带 transform，内部不要放 position:fixed 的常驻固定层
     （Sheet 请用 <Sheet> 或 portal）。
   ============================================================ */

import {
  AnimatePresence,
  LayoutGroup,
  MotionConfig,
  motion,
  useDragControls,
  useIsPresent,
  useMotionValue,
  useTransform,
  animate,
  type HTMLMotionProps,
  type Transition,
} from "motion/react";
import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useSyncExternalStore,
  type ReactNode,
} from "react";

export {
  AnimatePresence,
  LayoutGroup,
  motion,
  useReducedMotion,
} from "motion/react";
export type { HTMLMotionProps, Transition } from "motion/react";

/* ============================================================
   1. 时长 / 曲线 / 过渡预设（与 motion.css 变量一致）
   ============================================================ */

export const DURATION = {
  press: 0.08,
  fast: 0.12,
  local: 0.18,
  page: 0.24,
  settle: 0.32,
} as const;

export const EASE = {
  /** E = cubic-bezier(.22, 1, .36, 1)：默认入场 */
  enter: [0.22, 1, 0.36, 1] as [number, number, number, number],
  /** O = cubic-bezier(.4, 0, 1, 1)：默认退场 */
  exit: [0.4, 0, 1, 1] as [number, number, number, number],
} as const;

export const TRANSITION = {
  press: { duration: DURATION.press, ease: EASE.enter } as Transition,
  release: { duration: DURATION.fast, ease: EASE.enter } as Transition,
  fast: { duration: DURATION.fast, ease: EASE.enter } as Transition,
  local: { duration: DURATION.local, ease: EASE.enter } as Transition,
  pageIn: { duration: DURATION.page, ease: EASE.enter } as Transition,
  pageOut: { duration: DURATION.local, ease: EASE.exit } as Transition,
  sheetIn: { duration: DURATION.page, ease: EASE.enter } as Transition,
  sheetOut: { duration: DURATION.local, ease: EASE.exit } as Transition,
} as const;

/** 共享元素（layoutId）默认过渡：240 E */
export const SHARED_TRANSITION: Transition = {
  duration: DURATION.page,
  ease: EASE.enter,
};

/**
 * Sheet 松手回弹候选弹簧（仅真机证明 CSS 240 E 有速度断层才启用）：
 * 质量 1、刚度 420、阻尼 40，初速限 ±1200px/s，误差 <0.5px 且速度 <5px/s。
 * 默认 Sheet 不收松时使用它，而是 240ms E。
 */
export const SPRING_SHEET: Transition = {
  type: "spring",
  mass: 1,
  stiffness: 420,
  damping: 40,
  restDelta: 0.5,
  restSpeed: 5,
};

/**
 * 共享元素（layoutId）过渡工厂：full 用 240 E；reduced/lite 缩为 120ms 线性
 * （配合 <MotionRoot> 在 lite/reduced 下关闭 layout 形变，只淡入）。
 */
export function sharedTransition(
  prefs: Pick<MotionPrefs, "reduced" | "lite">,
): Transition {
  if (prefs.reduced || prefs.lite) {
    return { duration: DURATION.fast, ease: "linear" };
  }
  return SHARED_TRANSITION;
}

/** 列表错峰：仅前 3 项，步长 16ms */
export const LIST_STAGGER = { step: 0.016, count: 3 } as const;

/* ============================================================
   2. 动效偏好：系统 reduce + 应用开关 + 低端降级
   ============================================================ */

export type MotionMode = "full" | "lite" | "reduce";

export interface MotionPrefs {
  /** 系统 prefers-reduced-motion 或应用内开关开启 */
  reduced: boolean;
  /** 低端降级：data-motion="lite" 或本地开关 */
  lite: boolean;
  /** reduce 优先于 lite */
  mode: MotionMode;
}

const REDUCE_KEY = "hermes.reduce-motion";
const LITE_KEY = "hermes.motion-lite";
const PREFS_EVENT = "hermes:motion-prefs";

const FULL_PREFS: MotionPrefs = { reduced: false, lite: false, mode: "full" };

let cachedPrefs: MotionPrefs | null = null;
const prefListeners = new Set<() => void>();
let bindingsReady = false;

function readFlag(key: string): boolean {
  try {
    return localStorage.getItem(key) === "1";
  } catch {
    return false;
  }
}

function computePrefs(): MotionPrefs {
  if (typeof document === "undefined") return FULL_PREFS;
  const root = document.documentElement;
  let systemReduce = false;
  try {
    systemReduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  } catch {
    systemReduce = false;
  }
  const reduced =
    systemReduce || root.dataset.reduce === "true" || readFlag(REDUCE_KEY);
  const lite = root.dataset.motion === "lite" || readFlag(LITE_KEY);
  const mode: MotionMode = reduced ? "reduce" : lite ? "lite" : "full";
  return { reduced, lite, mode };
}

function getPrefsSnapshot(): MotionPrefs {
  const next = computePrefs();
  if (
    cachedPrefs &&
    cachedPrefs.reduced === next.reduced &&
    cachedPrefs.lite === next.lite
  ) {
    return cachedPrefs;
  }
  cachedPrefs = next;
  return next;
}

function getServerPrefsSnapshot(): MotionPrefs {
  return FULL_PREFS;
}

function emitPrefs() {
  for (const listener of prefListeners) listener();
  try {
    window.dispatchEvent(new Event(PREFS_EVENT));
  } catch {
    /* 忽略：非浏览器环境 */
  }
}

function ensurePrefsBindings() {
  if (bindingsReady || typeof window === "undefined") return;
  bindingsReady = true;
  try {
    const mq = window.matchMedia("(prefers-reduced-motion: reduce)");
    mq.addEventListener?.("change", () => emitPrefs());
  } catch {
    /* 忽略：不支持 matchMedia */
  }
  try {
    const observer = new MutationObserver(() => emitPrefs());
    observer.observe(document.documentElement, {
      attributes: true,
      attributeFilter: ["data-reduce", "data-motion"],
    });
  } catch {
    /* 忽略：不支持 MutationObserver */
  }
  window.addEventListener("storage", () => emitPrefs());
}

function subscribePrefs(listener: () => void): () => void {
  ensurePrefsBindings();
  prefListeners.add(listener);
  return () => {
    prefListeners.delete(listener);
  };
}

function useExternalPrefs(): MotionPrefs {
  return useSyncExternalStore(
    subscribePrefs,
    getPrefsSnapshot,
    getServerPrefsSnapshot,
  );
}

/**
 * 应用内「减少动态效果」开关：
 * true/false 写入 data-reduce + localStorage；null 清除应用覆盖（仅跟系统）。
 */
export function setReducedMotion(on: boolean | null) {
  try {
    if (on === null) localStorage.removeItem(REDUCE_KEY);
    else localStorage.setItem(REDUCE_KEY, on ? "1" : "0");
  } catch {
    /* 忽略：存储不可用 */
  }
  if (typeof document !== "undefined") {
    const root = document.documentElement;
    if (on === null) delete root.dataset.reduce;
    else root.dataset.reduce = on ? "true" : "false";
  }
  cachedPrefs = null;
  emitPrefs();
}

/** 低端降级开关：true 写 data-motion="lite"；false/null 清除。 */
export function setMotionLite(on: boolean | null) {
  try {
    if (on === null) localStorage.removeItem(LITE_KEY);
    else localStorage.setItem(LITE_KEY, on ? "1" : "0");
  } catch {
    /* 忽略：存储不可用 */
  }
  if (typeof document !== "undefined") {
    const root = document.documentElement;
    if (on === null || !on) delete root.dataset.motion;
    else root.dataset.motion = "lite";
  }
  cachedPrefs = null;
  emitPrefs();
}

/** 启动时把本地开关写回 html 属性（首帧即生效，避免闪一帧完整动效）。 */
export function applyStoredMotionPrefs() {
  if (typeof document === "undefined") return;
  const root = document.documentElement;
  if (readFlag(REDUCE_KEY)) root.dataset.reduce = "true";
  if (readFlag(LITE_KEY)) root.dataset.motion = "lite";
  cachedPrefs = null;
  emitPrefs();
}

const MotionPrefsContext = createContext<MotionPrefs | null>(null);

/** 读取当前动效偏好（需放在 <MotionRoot> 内；单独使用也可工作）。 */
export function useMotionPrefs(): MotionPrefs {
  const fromRoot = useContext(MotionPrefsContext);
  const external = useExternalPrefs();
  return fromRoot ?? external;
}

/* ============================================================
   3. 根部 MotionConfig
   ============================================================ */

/**
 * 应用根：合并系统 reduce 与 toast/data-reduce 开关到 MotionConfig。
 * reducedMotion="always" 时 motion 自动停 transform/layout，保留 opacity 过渡；
 * 本库的组件另外显式降级位移/错峰。
 */
export function MotionRoot({ children }: { children: ReactNode }) {
  const prefs = useExternalPrefs();
  // lite 也交给 MotionConfig：停 transform/layout 动画（含 layoutId 形变），仅保留 opacity 过渡。
  const reducedMotion =
    prefs.reduced || prefs.lite ? "always" : "user";
  const defaultTransition = useMemo<Transition>(
    () => (prefs.mode === "full" ? TRANSITION.local : TRANSITION.fast),
    [prefs.mode],
  );
  return (
    <MotionConfig reducedMotion={reducedMotion} transition={defaultTransition}>
      <MotionPrefsContext.Provider value={prefs}>
        {children}
      </MotionPrefsContext.Provider>
    </MotionConfig>
  );
}

/* ============================================================
   4. 页面转场 / 共享元素
   ============================================================ */

export type PageDirection = "forward" | "back";

export interface PresenceSpec {
  initial: HTMLMotionProps<"div">["initial"];
  animate: HTMLMotionProps<"div">["animate"];
  exit: HTMLMotionProps<"div">["exit"];
}

function fadeSpec(duration: number): PresenceSpec {
  return {
    initial: { opacity: 0 },
    animate: { opacity: 1, transition: { duration, ease: "linear" } },
    exit: { opacity: 0, transition: { duration, ease: "linear" } },
  };
}

/** 页面转场变体：前进 12px 入 / 8px 退；返回反向 8px。减动/低端仅 120ms 淡入。 */
export function pageVariants(
  direction: PageDirection,
  prefs: Pick<MotionPrefs, "reduced" | "lite">,
): PresenceSpec {
  if (prefs.reduced || prefs.lite) return fadeSpec(DURATION.fast);
  const forward = direction === "forward";
  return {
    initial: { opacity: 0, x: forward ? 12 : -8 },
    animate: {
      opacity: 1,
      x: 0,
      transition: TRANSITION.pageIn,
    },
    exit: {
      opacity: 0,
      x: forward ? -8 : 8,
      transition: TRANSITION.pageOut,
    },
  };
}

/**
 * 页面转场容器：按 viewKey 切换，AnimatePresence 处理进退场。
 * 注意：容器本身带 transform，内部不要放 position:fixed 的常驻层。
 */
export function PageTransition({
  viewKey,
  direction = "forward",
  mode = "wait",
  className,
  children,
}: {
  viewKey: string | number;
  direction?: PageDirection;
  mode?: "wait" | "sync" | "popLayout";
  className?: string;
  children: ReactNode;
}) {
  const prefs = useMotionPrefs();
  const spec = pageVariants(direction, prefs);
  return (
    <AnimatePresence mode={mode} initial={false}>
      <motion.div
        key={viewKey}
        className={className}
        initial={spec.initial as HTMLMotionProps<"div">["initial"]}
        animate={spec.animate as HTMLMotionProps<"div">["animate"]}
        exit={spec.exit as HTMLMotionProps<"div">["exit"]}
        style={{
          willChange: prefs.mode === "full" ? "transform, opacity" : undefined,
        }}
      >
        {children}
      </motion.div>
    </AnimatePresence>
  );
}

/** 共享元素分组（layoutId 在组内匹配）。 */
export function SharedLayout({
  id,
  children,
}: {
  id?: string;
  children: ReactNode;
}) {
  return <LayoutGroup id={id}>{children}</LayoutGroup>;
}

/* ============================================================
   5. 进退场变体：审批卡 / 列表项 / Toast / 遮罩
   ============================================================ */

/** 普通局部入场/退场：上移 4px / 180 E 入，120 O 退。 */
export function risePresence(
  prefs: Pick<MotionPrefs, "reduced" | "lite">,
): PresenceSpec {
  if (prefs.reduced || prefs.lite) return fadeSpec(DURATION.fast);
  return {
    initial: { opacity: 0, y: 4 },
    animate: {
      opacity: 1,
      y: 0,
      transition: { duration: DURATION.local, ease: EASE.enter },
    },
    exit: {
      opacity: 0,
      transition: { duration: DURATION.fast, ease: EASE.exit },
    },
  };
}

/** 审批/澄清卡：新 request 入场 6px / 240 E；退场 120 linear（状态先于动画）。 */
export function approvalPresence(
  prefs: Pick<MotionPrefs, "reduced" | "lite">,
): PresenceSpec {
  if (prefs.reduced || prefs.lite) return fadeSpec(DURATION.fast);
  return {
    initial: { opacity: 0, y: 6 },
    animate: {
      opacity: 1,
      y: 0,
      transition: { duration: DURATION.page, ease: EASE.enter },
    },
    exit: {
      opacity: 0,
      transition: { duration: DURATION.fast, ease: "linear" },
    },
  };
}

/** Toast：上移 6px / 180 E 入，120 O 退。 */
export function toastPresence(
  prefs: Pick<MotionPrefs, "reduced" | "lite">,
): PresenceSpec {
  if (prefs.reduced || prefs.lite) return fadeSpec(DURATION.fast);
  return {
    initial: { opacity: 0, y: 6 },
    animate: {
      opacity: 1,
      y: 0,
      transition: { duration: DURATION.local, ease: EASE.enter },
    },
    exit: {
      opacity: 0,
      transition: { duration: DURATION.fast, ease: EASE.exit },
    },
  };
}

/** 遮罩：180ms 线性淡入/淡出（不位移）。 */
export function scrimPresence(
  prefs: Pick<MotionPrefs, "reduced" | "lite">,
): PresenceSpec {
  // 减动与低端都统一 120ms 淡入/淡出（与其它 presence 一致）
  const duration = prefs.reduced || prefs.lite ? DURATION.fast : DURATION.local;
  return {
    initial: { opacity: 0 },
    animate: { opacity: 1, transition: { duration, ease: "linear" } },
    exit: { opacity: 0, transition: { duration, ease: "linear" } },
  };
}

/* ============================================================
   6. 列表错峰：仅前 3 项 16ms
   ============================================================ */

const StaggerContext = createContext<boolean>(true);

/**
 * 列表错峰容器：enabled=false 用于续页/返回/搜索/缓存刷新（零 stagger）。
 * 配合 <StaggerItem index={i}> 使用；实现只动 opacity/translateY(4px)。
 */
export function StaggerList({
  enabled = true,
  className,
  children,
}: {
  enabled?: boolean;
  className?: string;
  children: ReactNode;
}) {
  const prefs = useMotionPrefs();
  const animateItems = enabled && !prefs.reduced && !prefs.lite;
  return (
    <StaggerContext.Provider value={animateItems}>
      <div className={className}>{children}</div>
    </StaggerContext.Provider>
  );
}

export function StaggerItem({
  index,
  className,
  children,
}: {
  index: number;
  className?: string;
  children: ReactNode;
}) {
  // 只消费 StaggerList 计算好的 context，不再逐项订阅全局偏好
  const active = useContext(StaggerContext);
  const delay =
    active && index < LIST_STAGGER.count ? index * LIST_STAGGER.step : 0;
  return (
    <motion.div
      className={className}
      initial={active ? { opacity: 0, y: 4 } : false}
      animate={{ opacity: 1, y: 0 }}
      transition={{
        duration: active ? DURATION.local : DURATION.fast,
        ease: active ? EASE.enter : "linear",
        delay,
      }}
    >
      {children}
    </motion.div>
  );
}

/* ============================================================
   7. 按钮按压
   ============================================================ */

export type PressableProps = HTMLMotionProps<"button"> & {
  /** 按压缩放，默认 .98 */
  pressScale?: number;
};

/**
 * 按钮按压：按下 80ms E 缩到 .98，松开 120ms E 复原。
 * 禁用无反馈；减动时不做缩放（仍保留语义与焦点）。
 * 原生 whileTap 在指针移出/拖动开始时自动取消。
 */
export function Pressable({
  pressScale = 0.98,
  disabled,
  whileTap,
  transition,
  type,
  children,
  ...rest
}: PressableProps) {
  const prefs = useMotionPrefs();
  const tap =
    disabled || prefs.reduced || prefs.lite
      ? undefined
      : (whileTap ?? { scale: pressScale, transition: TRANSITION.press });
  return (
    <motion.button
      {...rest}
      type={type ?? "button"}
      disabled={disabled}
      whileTap={tap}
      transition={transition ?? TRANSITION.release}
    >
      {children}
    </motion.button>
  );
}

/* ============================================================
   8. Sheet：进退场 + 拖拽吸附基础
   ============================================================ */

export interface SheetProps {
  open: boolean;
  /** 用户手势/遮罩/Esc 请求关闭；是否真的关闭由父级状态决定 */
  onClose: () => void;
  children: ReactNode;
  /** 可访问名（未提供 labelledBy 时使用） */
  label?: string;
  /** 标题节点 id，用于 aria-labelledby */
  labelledBy?: string;
  className?: string;
  /** 忙碌/提交中拒关：禁用遮罩、Esc 与拖拽，只能由父级置 open=false 退场 */
  dismissible?: boolean;
  /** 允许在面板任意位置起拖（默认仅手柄；内容可正常滚动） */
  dragAnywhere?: boolean;
  /** 限定在定位祖先内（演示/嵌入）；默认 fixed 覆盖视口 */
  contained?: boolean;
  /** 拖拽开始/结束回调（可用于暂停列表滚动等） */
  onDraggingChange?: (dragging: boolean) => void;
}

/* ---------- Sheet 焦点 / 背景锁定工具 ---------- */

const FOCUSABLE_SELECTOR = [
  "a[href]",
  "button:not([disabled])",
  'input:not([disabled]):not([type="hidden"])',
  "select:not([disabled])",
  "textarea:not([disabled])",
  '[contenteditable="true"]',
  '[tabindex]:not([tabindex="-1"])',
].join(",");

function getFocusableElements(root: HTMLElement): HTMLElement[] {
  const nodes = Array.from(
    root.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR),
  );
  return nodes.filter((el) => {
    if (el.hasAttribute("disabled")) return false;
    if (el.getAttribute("aria-hidden") === "true") return false;
    if (el.tabIndex < 0) return false;
    if (el.getClientRects().length === 0) return false;
    const style = window.getComputedStyle(el);
    return style.visibility !== "hidden" && style.display !== "none";
  });
}

interface InertRecord {
  element: Element;
  prevAriaHidden: string | null;
  hadInertAttr: boolean;
}

/**
 * 将 Sheet 层之外的同级分支设为 inert + aria-hidden（沿祖先链逐级标记，
 * 兼容 contained 非 portal 渲染）。返回清理函数，卸载/关闭时恢复原状。
 */
function inertBackgroundOf(layer: HTMLElement): () => void {
  const records: InertRecord[] = [];
  let node: Element = layer;
  while (node.parentElement && node !== document.body) {
    const parent = node.parentElement;
    for (const sibling of Array.from(parent.children)) {
      if (sibling === node) continue;
      const tag = sibling.tagName;
      if (
        tag === "SCRIPT" ||
        tag === "STYLE" ||
        tag === "LINK" ||
        tag === "META" ||
        tag === "TEMPLATE"
      ) {
        continue;
      }
      records.push({
        element: sibling,
        prevAriaHidden: sibling.getAttribute("aria-hidden"),
        hadInertAttr: sibling.hasAttribute("inert"),
      });
      sibling.setAttribute("inert", "");
      sibling.setAttribute("aria-hidden", "true");
    }
    node = parent;
  }
  return () => {
    for (const record of records) {
      if (!record.hadInertAttr) record.element.removeAttribute("inert");
      if (record.prevAriaHidden === null) {
        record.element.removeAttribute("aria-hidden");
      } else {
        record.element.setAttribute("aria-hidden", record.prevAriaHidden);
      }
    }
    records.length = 0;
  };
}

let scrollLockCount = 0;
let scrollLockPrev: { overflow: string; paddingRight: string } | null = null;

/** 当前打开的 Sheet 栈：多层叠加时只让最上层处理 Esc/Tab。 */
const openSheetStack: HTMLElement[] = [];

/** 锁定 body 滚动并补偿滚动条宽度；支持嵌套 Sheet 引用计数。 */
function lockBodyScroll(): () => void {
  if (typeof document === "undefined") return () => {};
  const body = document.body;
  if (scrollLockCount === 0) {
    scrollLockPrev = {
      overflow: body.style.overflow,
      paddingRight: body.style.paddingRight,
    };
    const scrollbarWidth =
      window.innerWidth - document.documentElement.clientWidth;
    body.style.overflow = "hidden";
    if (scrollbarWidth > 0) {
      const current =
        parseFloat(window.getComputedStyle(body).paddingRight) || 0;
      body.style.paddingRight = `${current + scrollbarWidth}px`;
    }
  }
  scrollLockCount += 1;
  let released = false;
  return () => {
    if (released) return;
    released = true;
    scrollLockCount = Math.max(0, scrollLockCount - 1);
    if (scrollLockCount === 0 && scrollLockPrev) {
      body.style.overflow = scrollLockPrev.overflow;
      body.style.paddingRight = scrollLockPrev.paddingRight;
      scrollLockPrev = null;
    }
  };
}

interface DragInfoLike {
  offset: { x: number; y: number };
  velocity: { x: number; y: number };
}

function SheetSurface({
  onClose,
  children,
  label,
  labelledBy,
  className,
  dismissible,
  dragAnywhere,
  contained,
  onDraggingChange,
}: Omit<SheetProps, "open">) {
  const prefs = useMotionPrefs();
  const isPresent = useIsPresent();
  const isPresentRef = useRef(isPresent);
  isPresentRef.current = isPresent;
  const layerRef = useRef<HTMLDivElement>(null);
  const panelRef = useRef<HTMLDivElement>(null);
  const restoreFocusRef = useRef<Element | null>(null);
  const onCloseRef = useRef(onClose);
  const dismissibleRef = useRef(dismissible);
  const dragControls = useDragControls();
  const dragY = useMotionValue(0);
  const backdropFillOpacity = useTransform(dragY, [0, 280], [1, 0.35]);

  const canDrag = dismissible !== false;
  const motionSpec = useMemo<PresenceSpec>(() => {
    if (prefs.reduced || prefs.lite) return fadeSpec(DURATION.fast);
    return {
      initial: { opacity: 0, y: 24 },
      animate: {
        opacity: 1,
        y: 0,
        transition: { duration: DURATION.page, ease: EASE.enter },
      },
      exit: {
        opacity: 0,
        y: 24,
        transition: { duration: DURATION.local, ease: EASE.exit },
      },
    };
  }, [prefs.reduced, prefs.lite]);

  const scrimSpec = useMemo(() => scrimPresence(prefs), [prefs]);

  // 回调/忙碌状态只更新 ref，不重跑焦点 effect（避免内联 onClose 或 dismissible 变化时还焦→抢焦）
  useEffect(() => {
    onCloseRef.current = onClose;
  }, [onClose]);
  useEffect(() => {
    dismissibleRef.current = dismissible;
  }, [dismissible]);

  // 仅挂载（open 变 true）时做焦点进入/背景锁定，卸载（关闭）时清理并还焦
  useEffect(() => {
    const previous =
      typeof document !== "undefined" &&
      document.activeElement instanceof HTMLElement
        ? document.activeElement
        : null;
    restoreFocusRef.current = previous;

    const layer = layerRef.current;
    const panel = panelRef.current;
    if (layer) openSheetStack.push(layer);
    const releaseBackground = layer ? inertBackgroundOf(layer) : () => {};
    const releaseScroll = lockBodyScroll();

    if (panel) {
      try {
        panel.focus({ preventScroll: true });
      } catch {
        panel.focus();
      }
    }

    const onKeyDown = (event: KeyboardEvent) => {
      // 多层 Sheet 同时打开时只让最上层响应 Esc/Tab
      const topLayer = openSheetStack[openSheetStack.length - 1];
      if (layerRef.current && topLayer !== layerRef.current) return;
      if (event.key === "Escape") {
        if (dismissibleRef.current !== false) {
          event.preventDefault();
          onCloseRef.current();
        }
        return;
      }
      if (event.key !== "Tab") return;
      const currentPanel = panelRef.current;
      if (!currentPanel) return;
      const focusables = getFocusableElements(currentPanel);
      if (focusables.length === 0) {
        event.preventDefault();
        currentPanel.focus();
        return;
      }
      const first = focusables[0];
      const last = focusables[focusables.length - 1];
      const active = document.activeElement;
      const inside =
        active instanceof Node && currentPanel.contains(active);
      if (event.shiftKey) {
        if (!inside || active === first || active === currentPanel) {
          event.preventDefault();
          last.focus();
        }
      } else if (!inside || active === last) {
        event.preventDefault();
        first.focus();
      }
    };

    document.addEventListener("keydown", onKeyDown, true);
    return () => {
      document.removeEventListener("keydown", onKeyDown, true);
      if (layer) {
        const idx = openSheetStack.lastIndexOf(layer);
        if (idx >= 0) openSheetStack.splice(idx, 1);
      }
      // 先解除背景 inert / 滚动锁，再把焦点还给触发元素
      releaseBackground();
      releaseScroll();
      const target = restoreFocusRef.current;
      if (target instanceof HTMLElement && target.isConnected) {
        try {
          target.focus({ preventScroll: true });
        } catch {
          target.focus();
        }
      }
      restoreFocusRef.current = null;
    };
  }, []);

  const snapBack = useCallback(() => {
    if (prefs.reduced || prefs.lite) {
      dragY.set(0);
      return;
    }
    animate(dragY, 0, {
      duration: DURATION.page,
      ease: EASE.enter,
    });
  }, [dragY, prefs.reduced, prefs.lite]);

  const handleDragStart = useCallback(() => {
    onDraggingChange?.(true);
  }, [onDraggingChange]);

  const handleDragEnd = useCallback(
    (_event: MouseEvent | TouchEvent | PointerEvent, info: DragInfoLike) => {
      onDraggingChange?.(false);
      const offsetY = info.offset.y;
      const velocityY = info.velocity.y;
      const shouldDismiss =
        dismissible !== false &&
        (offsetY > 90 || (offsetY > 38 && velocityY > 550));
      if (shouldDismiss) {
        onClose();
        // 父级可能拒绝关闭（忙碌/未保存确认）：两帧后仍在（未进入退场）则回弹，
        // 避免面板停留在被拖出的偏移位置（D-03）。
        requestAnimationFrame(() => {
          requestAnimationFrame(() => {
            if (isPresentRef.current && layerRef.current?.isConnected) snapBack();
          });
        });
        return;
      }
      snapBack();
    },
    [dismissible, onClose, onDraggingChange, snapBack],
  );

  return (
    <div
      ref={layerRef}
      className={
        contained
          ? "ah-sheet-layer ah-sheet-layer--contained"
          : "ah-sheet-layer"
      }
    >
      <motion.div
        className="ah-sheet-backdrop"
        initial={scrimSpec.initial as HTMLMotionProps<"div">["initial"]}
        animate={scrimSpec.animate as HTMLMotionProps<"div">["animate"]}
        exit={scrimSpec.exit as HTMLMotionProps<"div">["exit"]}
        onClick={dismissible !== false ? onClose : undefined}
      >
        <motion.div
          className="ah-sheet-backdrop-fill"
          style={{ opacity: backdropFillOpacity }}
        />
      </motion.div>

      <motion.div
        className="ah-sheet-panel-wrap"
        initial={motionSpec.initial as HTMLMotionProps<"div">["initial"]}
        animate={motionSpec.animate as HTMLMotionProps<"div">["animate"]}
        exit={motionSpec.exit as HTMLMotionProps<"div">["exit"]}
      >
        <motion.div
          ref={panelRef}
          className={className ? `ah-sheet-panel ${className}` : "ah-sheet-panel"}
          role="dialog"
          aria-modal="true"
          aria-label={labelledBy ? undefined : (label ?? "面板")}
          aria-labelledby={labelledBy}
          tabIndex={-1}
          drag={canDrag ? "y" : false}
          dragListener={Boolean(canDrag && dragAnywhere)}
          dragControls={dragControls}
          dragConstraints={{ top: 0, bottom: 480 }}
          dragElastic={{ top: 0, bottom: 0.2 }}
          dragMomentum={false}
          onDragStart={handleDragStart}
          onDragEnd={handleDragEnd}
          style={{ y: canDrag ? dragY : undefined }}
        >
          {canDrag && (
            <div
              className="ah-sheet-handle"
              aria-hidden="true"
              onPointerDown={
                dragAnywhere ? undefined : (event) => dragControls.start(event)
              }
            />
          )}
          {children}
        </motion.div>
      </motion.div>
    </div>
  );
}

/**
 * Bottom Sheet：进退场（本体上移 24px / 240 E，退 180 O；遮罩 180 线性）、
 * 拖拽跟手（1:1）、松手吸附（>90px 或 >38px 且速度 >0.55px/ms 关闭，否则 240 E 归位）。
 * 关闭后焦点归还触发元素；Esc 关闭；busy 时 dismissible=false 拒关。
 */
export function Sheet({ open, ...rest }: SheetProps) {
  return (
    <AnimatePresence>
      {open ? <SheetSurface key="ah-sheet" {...rest} /> : null}
    </AnimatePresence>
  );
}
