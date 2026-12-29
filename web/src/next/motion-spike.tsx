/* ============================================================
   AgentHub v0.31 · Motion Spike（独立演示，不接入主入口）
   ------------------------------------------------------------
   验证项：
   1. 会话列表 → 聊天：共享元素（layoutId 图标/标题）+ 页面转场
   2. Sheet 拖拽吸附（手柄拖动，>90px 或 >38px 且 >0.55px/ms 关闭）
   3. 审批卡进退场（提交锁定 → 结果替换 → 新请求再入场）
   4. Composer 发送 ↔ 停止状态变形（layout + 图标/文字切换）
   5. 按钮按压（Pressable，80 E / 120 E）
   6. 列表 stagger（仅前 3 项 16ms，仅首次）
   7. 主题（跟随系统/浅色/深色）、减少动态效果、低端降级开关
   ============================================================ */

import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import {
  AnimatePresence,
  PageTransition,
  Pressable,
  SharedLayout,
  Sheet,
  StaggerItem,
  StaggerList,
  TRANSITION,
  approvalPresence,
  risePresence,
  setMotionLite,
  setReducedMotion,
  useMotionPrefs,
  type HTMLMotionProps,
} from "./motion";
import { motion } from "motion/react";
import { getThemePref, setThemePref, type ThemePref } from "./theme";

/* ---------- 图标（沿用 ui.tsx 24 网格 / 1.8 圆端线） ---------- */
const PATHS = {
  mark: "M3 15 9 4h6L9 15H3Zm6 5 6-11h6l-6 11H9Z",
  chat:
    "M5 18 3 21V8a5 5 0 0 1 5-5h8a5 5 0 0 1 5 5v5a5 5 0 0 1-5 5H5ZM8 9h8m-8 4h5",
  shield: "m12 2 8 3v6q0 7-8 11-8-4-8-11V5l8-3Zm-4 9 3 3 5-5",
  code: "m8 6-6 6 6 6m8-12 6 6-6 6M14 4l-4 16",
  file: "M5 3h9l5 5v13H5zm9 0v6h5M9 13h6m-6 4h4",
  folder: "M3 6V4h7l2 3h9v13H3V6ZM3 10h18",
  wave: "M3 12h3l3-8 5 16 3-8h4",
  pc: "M3 4h18v13H3zM8 21h8m-4-4v4",
  back: "m14 5-7 7 7 7",
  more: "M5 12h.1M12 12h.1M19 12h.1",
  send: "M12 20V4m-7 7 7-7 7 7",
  stop: "M6 6h12v12H6z",
  search: "M17 10A7 7 0 1 1 3 10a7 7 0 1 1 14 0Zm-2 5 6 6",
  check: "m4 12 5 5L20 6",
  x: "m6 6 12 12M18 6 6 18",
  down: "m6 9 6 6 6-6",
  share: "M12 16V3m-5 5 5-5 5 5M5 14v5a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-5",
  spark: "m10 3 2.4 6.6L19 12l-6.6 2.4L10 21l-2.4-6.6L1 12l6.6-2.4L10 3Z",
  clock: "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0ZM12 7v5l3 2",
} as const;

type IconName = keyof typeof PATHS;

function Icon({
  name,
  size = 20,
  filled = false,
}: {
  name: IconName;
  size?: number;
  filled?: boolean;
}) {
  return (
    <svg
      aria-hidden="true"
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill={filled ? "currentColor" : "none"}
      stroke="currentColor"
      strokeWidth={name === "more" ? 3.5 : filled ? 0 : 1.8}
      strokeLinecap="round"
      strokeLinejoin="round"
      style={{ flex: "none", verticalAlign: "middle" }}
    >
      <path d={PATHS[name]} />
    </svg>
  );
}

/* ---------- 演示数据 ---------- */
interface Session {
  id: number;
  title: string;
  preview: string;
  time: string;
  icon: IconName;
  tone?: "warm" | "good";
  badge?: string;
  unread?: boolean;
}

const SESSIONS: Session[] = [
  {
    id: 0,
    title: "整理项目周报",
    preview: "汇总本周改动，生成周报草稿",
    time: "14:32",
    icon: "shield",
    tone: "warm",
    badge: "待审批",
    unread: true,
  },
  {
    id: 1,
    title: "首页动效走查",
    preview: "已整理 3 处转场建议",
    time: "13:48",
    icon: "wave",
    tone: "good",
    badge: "进行中",
  },
  {
    id: 2,
    title: "检查同步脚本",
    preview: "正在核对文件清单",
    time: "11:20",
    icon: "code",
    tone: "good",
    badge: "进行中",
  },
  {
    id: 3,
    title: "旅行清单",
    preview: "已补充周末天气和路线",
    time: "09:05",
    icon: "chat",
  },
  {
    id: 4,
    title: "设计规范归档",
    preview: "已将图标按用途分组",
    time: "21:16",
    icon: "folder",
  },
  {
    id: 5,
    title: "整理读书笔记",
    preview: "已提取 5 条关键结论",
    time: "18:40",
    icon: "file",
  },
];

/* ============================================================
   会话列表页
   ============================================================ */
function SessionsPage({
  stagger,
  onOpen,
}: {
  stagger: boolean;
  onOpen: (id: number) => void;
}) {
  return (
    <div className="spike-screen">
      <header className="spike-top">
        <h1>会话</h1>
        <span className="spike-host">
          <span className="spike-dot" />
          书房电脑
          <span className="spike-host-on">在线</span>
        </span>
      </header>

      <div className="spike-search" aria-hidden="true">
        <Icon name="search" size={20} />
        <span>搜索会话</span>
      </div>

      <div className="spike-chips" role="group" aria-label="筛选会话">
        <span className="spike-chip" aria-pressed="true">
          全部
        </span>
        <span className="spike-chip">来自电脑</span>
        <span className="spike-chip">未读</span>
        <span className="spike-chip">进行中</span>
      </div>

      <div className="spike-scroll">
        <h2 className="spike-cap">今天</h2>
        <StaggerList enabled={stagger} className="spike-items">
          {SESSIONS.map((s, index) => (
            <StaggerItem key={s.id} index={index}>
              <Pressable
                className="spike-row"
                onClick={() => onOpen(s.id)}
                aria-label={`${s.title}，${s.preview}`}
              >
                <motion.span
                  className={`spike-tile${s.tone ? ` spike-tile--${s.tone}` : ""}`}
                  layoutId={`spike-tile-${s.id}`}
                  transition={TRANSITION.pageIn}
                >
                  <Icon name={s.icon} size={21} />
                </motion.span>
                <span className="spike-grow">
                  <span className="spike-row-top">
                    <motion.span
                      className="spike-title"
                      layoutId={`spike-title-${s.id}`}
                      layout="position"
                      transition={TRANSITION.pageIn}
                    >
                      {s.title}
                    </motion.span>
                    {s.unread && <span className="spike-unread" aria-label="未读" />}
                    <time className="spike-time">{s.time}</time>
                  </span>
                  <span className="spike-preview">
                    {s.badge && (
                      <span
                        className={`spike-badge${
                          s.tone === "warm" ? " spike-badge--warm" : " spike-badge--good"
                        }`}
                      >
                        {s.badge}
                      </span>
                    )}
                    {s.preview}
                  </span>
                </span>
              </Pressable>
            </StaggerItem>
          ))}
        </StaggerList>
      </div>

      <nav className="spike-tabbar" aria-label="主导航（演示）">
        <span className="spike-tab is-on">
          <Icon name="chat" size={23} />
          会话
        </span>
        <span className="spike-tab">
          <Icon name="shield" size={23} />
          待办
        </span>
        <span className="spike-tab">
          <Icon name="folder" size={23} />
          工作台
        </span>
        <span className="spike-tab">
          <Icon name="more" size={23} />
          设置
        </span>
      </nav>
    </div>
  );
}

/* ============================================================
   聊天页
   ============================================================ */
type ApprovalState = "ask" | "submitting" | "done";

function ChatPage({
  session,
  onBack,
  onOpenSheet,
}: {
  session: Session;
  onBack: () => void;
  onOpenSheet: () => void;
}) {
  const prefs = useMotionPrefs();
  const [draft, setDraft] = useState("");
  const [streaming, setStreaming] = useState(false);
  const [stepsOpen, setStepsOpen] = useState(false);
  const [approval, setApproval] = useState<{
    id: number;
    state: ApprovalState;
    ok?: boolean;
  }>({ id: 1, state: "ask" });
  const timerRef = useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    };
  }, []);

  const decide = (ok: boolean) => {
    if (approval.state !== "ask") return;
    setApproval((a) => ({ ...a, state: "submitting", ok }));
    timerRef.current = window.setTimeout(() => {
      setApproval((a) => ({ ...a, state: "done" }));
      timerRef.current = null;
    }, 480);
  };

  const resetApproval = () => {
    if (timerRef.current !== null) {
      window.clearTimeout(timerRef.current);
      timerRef.current = null;
    }
    setApproval((a) => ({ id: a.id + 1, state: "ask" }));
  };

  const toggleStreaming = () => {
    if (streaming) {
      setStreaming(false);
      return;
    }
    setStreaming(true);
    setDraft("");
  };

  const sendDisabled = !streaming && !draft.trim();
  const cardPresence = approvalPresence(prefs);
  const resultPresence = risePresence(prefs);
  const detailsPresence = risePresence(prefs);

  return (
    <div className="spike-screen">
      <header className="spike-chathead">
        <Pressable
          className="spike-iconbtn"
          onClick={onBack}
          aria-label="返回会话列表"
        >
          <Icon name="back" size={22} />
        </Pressable>
        <motion.span
          className="spike-tile spike-tile--chathead"
          layoutId={`spike-tile-${session.id}`}
          transition={TRANSITION.pageIn}
        >
          <Icon name={session.icon} size={19} />
        </motion.span>
        <span className="spike-grow spike-chathead-text">
          <motion.span
            className="spike-title"
            layoutId={`spike-title-${session.id}`}
            layout="position"
            transition={TRANSITION.pageIn}
          >
            {session.title}
          </motion.span>
          <span className="spike-subline">
            <span className="spike-dot" />
            书房电脑 · 工作
          </span>
        </span>
        <Pressable
          className="spike-iconbtn"
          onClick={onOpenSheet}
          aria-label="打开会话操作面板"
        >
          <Icon name="share" size={21} />
        </Pressable>
      </header>

      <div className="spike-chatbody">
        <div className="spike-mine">把这周的项目改动整理成一份周报，先保存草稿。</div>
        <div className="spike-agent">
          <Icon name="mark" size={18} filled />
          AgentHub
        </div>
        <p className="spike-para">
          已核对 12 次提交，归纳出 3 项进展。草稿将保存到项目目录。
        </p>

        <Pressable
          className="spike-trace"
          aria-expanded={stepsOpen}
          onClick={() => setStepsOpen((v) => !v)}
        >
          <Icon name="check" size={16} />
          已完成 2 个步骤
          <motion.span
            className="spike-chev"
            animate={{ rotate: stepsOpen ? 180 : 0 }}
            transition={TRANSITION.local}
          >
            <Icon name="down" size={16} />
          </motion.span>
        </Pressable>

        <AnimatePresence initial={false}>
          {stepsOpen && (
            <motion.div
              key="steps"
              className="spike-details"
              initial={detailsPresence.initial as HTMLMotionProps<"div">["initial"]}
              animate={detailsPresence.animate as HTMLMotionProps<"div">["animate"]}
              exit={detailsPresence.exit as HTMLMotionProps<"div">["exit"]}
            >
              <p>✓ 读取本周提交记录　0.8 秒</p>
              <p>✓ 汇总变更与测试结果　1.2 秒</p>
            </motion.div>
          )}
        </AnimatePresence>

        <AnimatePresence initial={false} mode="wait">
          {approval.state === "done" ? (
            <motion.div
              key={`result-${approval.id}`}
              className={`spike-result${approval.ok ? " is-good" : ""}`}
              role="status"
              initial={resultPresence.initial as HTMLMotionProps<"div">["initial"]}
              animate={resultPresence.animate as HTMLMotionProps<"div">["animate"]}
              exit={resultPresence.exit as HTMLMotionProps<"div">["exit"]}
            >
              <span>
                {approval.ok ? "已允许这次" : "已拒绝 · 未写入文件"}
              </span>
              <Pressable className="spike-link" onClick={resetApproval}>
                新审批请求
              </Pressable>
            </motion.div>
          ) : (
            <motion.section
              key={`card-${approval.id}`}
              className="spike-approval"
              aria-label="需要审批"
              initial={cardPresence.initial as HTMLMotionProps<"section">["initial"]}
              animate={cardPresence.animate as HTMLMotionProps<"section">["animate"]}
              exit={cardPresence.exit as HTMLMotionProps<"section">["exit"]}
            >
              <div className="spike-approval-top">
                <span className="spike-approval-badge">
                  <Icon name="shield" size={16} />
                  需要你批准
                </span>
                <small>书房电脑 · 工作</small>
              </div>
              <h2>允许新建周报文件？</h2>
              <code>reports/本周周报.md</code>
              {approval.state === "submitting" ? (
                <div className="spike-result" role="status">
                  正在提交选择…
                </div>
              ) : (
                <div className="spike-choices">
                  <Pressable
                    className="spike-btn spike-btn--secondary"
                    onClick={() => decide(false)}
                  >
                    拒绝
                  </Pressable>
                  <Pressable
                    className="spike-btn spike-btn--primary"
                    onClick={() => decide(true)}
                  >
                    仅允许这次
                  </Pressable>
                </div>
              )}
            </motion.section>
          )}
        </AnimatePresence>

        {streaming && (
          <div className="spike-response">
            <span className="spike-response-role">
              <Icon name="mark" size={17} filled />
              AgentHub
            </span>
            <p className="spike-para ah-caret">草稿已保存到 reports/本周周报.md。</p>
          </div>
        )}
      </div>

      <div className="spike-dock">
        <div className="spike-hint" role="status">
          {streaming ? "正在回复 · 本地模拟" : "本地模拟 · 不会发往电脑"}
        </div>
        <div className="spike-entry">
          <textarea
            className="spike-textarea"
            rows={1}
            value={draft}
            onChange={(event) => setDraft(event.target.value)}
            placeholder="发送消息"
            aria-label="消息"
          />
          <Pressable
            className={`spike-send${streaming ? " spike-send--stop" : ""}`}
            onClick={toggleStreaming}
            disabled={sendDisabled}
            aria-label={streaming ? "停止生成" : "发送"}
            layout
            transition={{
              layout: TRANSITION.pageIn,
              ...TRANSITION.release,
            }}
          >
            <AnimatePresence initial={false} mode="popLayout">
              <motion.span
                key={streaming ? "stop" : "send"}
                className="spike-send-inner"
                initial={{ opacity: 0, scale: 0.8 }}
                animate={{ opacity: 1, scale: 1 }}
                exit={{ opacity: 0, scale: 0.8 }}
                transition={TRANSITION.fast}
              >
                <Icon
                  name={streaming ? "stop" : "send"}
                  size={18}
                  filled={streaming}
                />
                {streaming && <span>停止</span>}
              </motion.span>
            </AnimatePresence>
          </Pressable>
        </div>
      </div>
    </div>
  );
}

/* ============================================================
   Spike 外壳：主题 / 降级开关 + 手机框 + Sheet
   ============================================================ */
export function MotionSpike() {
  const prefs = useMotionPrefs();
  const [pref, setPref] = useState<ThemePref>(() => getThemePref());
  const [appReduce, setAppReduce] = useState<boolean>(() => {
    try {
      return (
        localStorage.getItem("hermes.reduce-motion") === "1" ||
        document.documentElement.dataset.reduce === "true"
      );
    } catch {
      return false;
    }
  });
  const [lite, setLite] = useState<boolean>(() => {
    try {
      return (
        localStorage.getItem("hermes.motion-lite") === "1" ||
        document.documentElement.dataset.motion === "lite"
      );
    } catch {
      return false;
    }
  });
  const systemReduce = useMemo(() => {
    try {
      return window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    } catch {
      return false;
    }
  }, []);

  const [view, setView] = useState<
    { name: "sessions" } | { name: "chat"; id: number }
  >({ name: "sessions" });
  const [direction, setDirection] = useState<"forward" | "back">("forward");
  const [firstStagger, setFirstStagger] = useState(true);
  const [sheetOpen, setSheetOpen] = useState(false);
  const [sheetBusy, setSheetBusy] = useState(false);

  useEffect(() => {
    const timer = window.setTimeout(() => setFirstStagger(false), 700);
    return () => window.clearTimeout(timer);
  }, []);

  const openSession = useCallback((id: number) => {
    setDirection("forward");
    setView({ name: "chat", id });
  }, []);

  const goBack = useCallback(() => {
    setDirection("back");
    setView({ name: "sessions" });
  }, []);

  const changeTheme = (next: ThemePref) => {
    setPref(next);
    setThemePref(next);
  };

  const toggleReduce = () => {
    const next = !appReduce;
    setAppReduce(next);
    setReducedMotion(next);
  };

  const toggleLite = () => {
    const next = !lite;
    setLite(next);
    setMotionLite(next);
  };

  const closeSheet = useCallback(() => {
    setSheetOpen(false);
    setSheetBusy(false);
  }, []);

  const openingChat = view.name === "chat";
  const session =
    view.name === "chat"
      ? SESSIONS.find((s) => s.id === view.id) ?? SESSIONS[0]
      : SESSIONS[0];

  return (
    <div className="spike-shell">
      <aside className="spike-aside" aria-label="Spike 控制">
        <div className="spike-brand">
          <span className="spike-brand-mark">
            <Icon name="mark" size={28} filled />
          </span>
          AgentHub
        </div>
        <p className="spike-aside-sub">
          v0.31 科技版动效 Spike
          <br />
          motion/react 独立演示
        </p>

        <section className="spike-panel">
          <h2>主题</h2>
          <div className="spike-seg" role="group" aria-label="主题">
            {(
              [
                ["system", "跟随系统"],
                ["light", "浅色"],
                ["dark", "深色"],
              ] as [ThemePref, string][]
            ).map(([value, label]) => (
              <button
                key={value}
                type="button"
                aria-pressed={pref === value}
                onClick={() => changeTheme(value)}
              >
                {label}
              </button>
            ))}
          </div>
          <p className="spike-note">
            当前 data-theme：{document.documentElement.dataset.theme || "未设置"}
          </p>
        </section>

        <section className="spike-panel">
          <h2>动效开关</h2>
          <button
            type="button"
            className="spike-switchrow"
            role="switch"
            aria-checked={appReduce || systemReduce}
            disabled={systemReduce}
            onClick={toggleReduce}
          >
            <span>
              <strong>减少动态效果</strong>
              <small>
                {systemReduce
                  ? "系统已开启 prefers-reduced-motion"
                  : "data-reduce：停位移/错峰/循环"}
              </small>
            </span>
            <span className="spike-switch" aria-hidden="true" />
          </button>
          <button
            type="button"
            className="spike-switchrow"
            role="switch"
            aria-checked={lite}
            onClick={toggleLite}
          >
            <span>
              <strong>低端降级</strong>
              <small>data-motion=lite：120ms 淡入，保留手势</small>
            </span>
            <span className="spike-switch" aria-hidden="true" />
          </button>
          <p className="spike-note">
            生效模式：<code>{prefs.mode}</code>
          </p>
        </section>

        <section className="spike-panel">
          <h2>演示路径</h2>
          <ol className="spike-steps">
            <li>首屏会话列表：前 3 行 16ms stagger</li>
            <li>点会话：图标/标题共享元素 + 页面转场</li>
            <li>审批卡：拒绝/允许 → 提交锁定 → 结果替换</li>
            <li>输入框：发送 ↔ 停止变形（按停止）</li>
            <li>右上分享：Sheet 拖手柄下拉关闭</li>
          </ol>
        </section>

        <p className="spike-foot">本地演示，不连接电脑；刷新可重置。</p>
      </aside>

      <main className="spike-phone" aria-label="AgentHub 动效演示">
        <SharedLayout id="spike">
          <div className="spike-viewport">
            <PageTransition
              viewKey={openingChat ? `chat-${session.id}` : "sessions"}
              direction={direction}
              mode="popLayout"
              className="spike-page"
            >
              {openingChat ? (
                <ChatPage
                  key={`chat-${session.id}`}
                  session={session}
                  onBack={goBack}
                  onOpenSheet={() => setSheetOpen(true)}
                />
              ) : (
                <SessionsPage stagger={firstStagger} onOpen={openSession} />
              )}
            </PageTransition>
          </div>
        </SharedLayout>

        <Sheet
          open={sheetOpen}
          onClose={closeSheet}
          dismissible={!sheetBusy}
          labelledBy="spike-sheet-title"
          contained
        >
          <h2 id="spike-sheet-title" className="spike-sheet-title">
            分享会话
          </h2>
          <p className="spike-sheet-text">
            拖动手柄下拉可关闭：超过 90px，或超过 38px 且速度大于 0.55px/ms。
          </p>
          <div className="spike-sheet-actions">
            <Pressable
              className="spike-btn spike-btn--secondary"
              onClick={closeSheet}
            >
              取消
            </Pressable>
            <Pressable
              className="spike-btn spike-btn--primary"
              onClick={closeSheet}
            >
              复制链接
            </Pressable>
          </div>
          <button
            type="button"
            className="spike-switchrow spike-switchrow--sheet"
            role="switch"
            aria-checked={sheetBusy}
            onClick={() => setSheetBusy((v) => !v)}
          >
            <span>
              <strong>模拟提交中（拒关）</strong>
              <small>
                {sheetBusy
                  ? "遮罩、Esc 与拖拽已禁用，仅父级可关闭"
                  : "开启后 dismissible=false"}
              </small>
            </span>
            <span className="spike-switch" aria-hidden="true" />
          </button>
        </Sheet>
      </main>
    </div>
  );
}
