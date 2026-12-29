import type { CSSProperties, ReactNode } from "react";
import { Icon, IconButton, ToastHost } from "./ui";
import { backSub } from "./nav";

/* ============================================================
   二级页共用视觉原语（内联样式 + --ah-* / --n-* token）
   CSS 文件由另一团队维护，这里不改全局样式，只复用现有类。
   ============================================================ */

const ELLIPSIS: CSSProperties = {
  minWidth: 0,
  overflow: "hidden",
  textOverflow: "ellipsis",
  whiteSpace: "nowrap",
};

/** 骨架屏：与空态/错误一致的卡片行，沿用 .n-skel-line 的脉冲动画。 */
export function SkelPanel({ rows = 3, style }: { rows?: number; style?: CSSProperties }) {
  return (
    <div
      className="n-sk-list"
      aria-hidden="true"
      style={{ padding: "4px 16px 8px", display: "flex", flexDirection: "column", gap: 10, ...style }}
    >
      {Array.from({ length: rows }).map((_, i) => (
        <div
          key={i}
          className="n-skel-row"
          style={{
            padding: "15px 14px",
            border: "1px solid var(--ah-line)",
            borderRadius: 16,
            background: "var(--ah-paper)",
          }}
        >
          <div className="n-skel-line w60" style={{ height: 12, marginBottom: 10 }} />
          <div className="n-skel-line w90" style={{ height: 10, marginBottom: 0, opacity: 0.72 }} />
        </div>
      ))}
    </div>
  );
}

/** 空态 / 错误态 / 无结果：图标底、标题、说明、主行动统一。 */
export function EmptyState({
  icon,
  title,
  text,
  action,
  tone = "neutral",
  compact,
  role,
}: {
  icon: string;
  title: ReactNode;
  text?: ReactNode;
  action?: ReactNode;
  tone?: "neutral" | "danger";
  compact?: boolean;
  role?: "alert" | "status";
}) {
  const danger = tone === "danger";
  return (
    <div
      className="n-empty"
      role={role}
      style={{ padding: compact ? "26px 20px 18px" : "44px 24px 24px", gap: 8 }}
    >
      <span
        className="n-empty-ic"
        style={{
          width: compact ? 44 : 60,
          height: compact ? 44 : 60,
          borderRadius: compact ? 14 : 20,
          background: danger
            ? "var(--ah-cut)"
            : "color-mix(in srgb, var(--ah-tint) 78%, var(--ah-paper))",
          color: danger ? "var(--ah-danger)" : "var(--ah-signal)",
          boxShadow: `inset 0 0 0 1px ${
            danger
              ? "color-mix(in srgb, var(--ah-danger) 26%, transparent)"
              : "color-mix(in srgb, var(--ah-signal) 24%, transparent)"
          }`,
          marginBottom: compact ? 2 : 6,
        }}
      >
        <Icon name={icon} size={compact ? 22 : 28} />
      </span>
      <div
        className="n-empty-title"
        style={{ fontSize: compact ? 15 : 17, fontWeight: 650, lineHeight: 1.35, overflowWrap: "anywhere" }}
      >
        {title}
      </div>
      {text ? (
        <div
          className="n-empty-text"
          style={{
            fontSize: compact ? "0.8rem" : "0.85rem",
            lineHeight: 1.6,
            color: "var(--ah-muted)",
            maxWidth: 320,
            overflowWrap: "anywhere",
            whiteSpace: "pre-line",
            marginBottom: action ? 8 : 0,
          }}
        >
          {text}
        </div>
      ) : null}
      {action ? action : null}
    </div>
  );
}

/** 行内状态横幅：错误/离线/只读边界提示，统一圆角、描边、强调色。 */
export function InlineBanner({
  tone = "info",
  icon = "info",
  children,
  action,
  role = "status",
  style,
}: {
  tone?: "info" | "warn" | "danger" | "plain";
  icon?: string;
  children: ReactNode;
  action?: ReactNode;
  role?: "status" | "alert";
  style?: CSSProperties;
}) {
  const map = {
    info: {
      bg: "color-mix(in srgb, var(--ah-tint) 48%, var(--ah-paper))",
      fg: "var(--ah-signal)",
      bd: "color-mix(in srgb, var(--ah-signal) 24%, transparent)",
    },
    warn: {
      bg: "var(--ah-warm)",
      fg: "var(--ah-warn)",
      bd: "color-mix(in srgb, var(--ah-warn) 26%, transparent)",
    },
    danger: {
      bg: "var(--ah-cut)",
      fg: "var(--ah-danger)",
      bd: "color-mix(in srgb, var(--ah-danger) 26%, transparent)",
    },
    plain: { bg: "var(--ah-soft)", fg: "var(--ah-muted)", bd: "var(--ah-line)" },
  }[tone];
  return (
    <div
      className="n-banner"
      role={role}
      style={{
        display: "flex",
        alignItems: "center",
        gap: 8,
        margin: "0 16px 10px",
        padding: "10px 12px",
        borderRadius: 14,
        background: map.bg,
        color: map.fg,
        border: `1px solid ${map.bd}`,
        fontSize: "0.78rem",
        lineHeight: 1.5,
        ...style,
      }}
    >
      <Icon name={icon} size={16} style={{ flex: "0 0 auto" }} />
      <span style={{ flex: "1 1 auto", minWidth: 0, overflowWrap: "anywhere" }}>{children}</span>
      {action ? <span style={{ flex: "0 0 auto", display: "inline-flex", gap: 6 }}>{action}</span> : null}
    </div>
  );
}

/** 只读 / 安全边界说明：浅 tint 面板 + 图标，避免脚下注释被忽略。 */
export function ScopeNote({
  icon = "info",
  children,
  tone = "readonly",
  style,
}: {
  icon?: string;
  children: ReactNode;
  tone?: "readonly" | "plain" | "warn";
  style?: CSSProperties;
}) {
  const map = {
    readonly: {
      bg: "color-mix(in srgb, var(--ah-tint) 40%, var(--ah-paper))",
      fg: "var(--ah-signal)",
      bd: "color-mix(in srgb, var(--ah-signal) 20%, transparent)",
    },
    plain: { bg: "var(--ah-soft)", fg: "var(--ah-muted)", bd: "var(--ah-line)" },
    warn: {
      bg: "var(--ah-warm)",
      fg: "var(--ah-warn)",
      bd: "color-mix(in srgb, var(--ah-warn) 22%, transparent)",
    },
  }[tone];
  return (
    <div
      className="n-scope-note"
      style={{
        display: "flex",
        alignItems: "flex-start",
        gap: 8,
        margin: "12px 16px 0",
        padding: "10px 12px",
        borderRadius: 14,
        background: map.bg,
        color: "var(--ah-muted)",
        border: `1px solid ${map.bd}`,
        fontSize: "0.76rem",
        lineHeight: 1.55,
        ...style,
      }}
    >
      <Icon name={icon} size={15} style={{ flex: "0 0 auto", marginTop: 2, color: map.fg, opacity: 0.95 }} />
      <span style={{ minWidth: 0, overflowWrap: "anywhere" }}>{children}</span>
    </div>
  );
}

/** 二级页分组标题：左侧 signal 色条 + 右侧统计。 */
export function GroupTitle({ title, extra }: { title: ReactNode; extra?: ReactNode }) {
  return (
    <div
      className="n-group-title"
      style={{
        display: "flex",
        alignItems: "center",
        justifyContent: "space-between",
        gap: 10,
        padding: "16px 20px 8px",
        fontSize: 12.5,
        fontWeight: 700,
        letterSpacing: "0.04em",
        color: "var(--ah-ink)",
      }}
    >
      <span style={{ display: "inline-flex", alignItems: "center", gap: 8, minWidth: 0 }}>
        <span
          aria-hidden="true"
          style={{ width: 3, height: 12, borderRadius: 999, background: "var(--ah-signal)", flex: "0 0 auto" }}
        />
        <span style={ELLIPSIS}>{title}</span>
      </span>
      {extra ? (
        <span
          style={{
            flex: "0 0 auto",
            display: "inline-flex",
            alignItems: "center",
            gap: 6,
            fontSize: 12,
            fontWeight: 500,
            letterSpacing: 0,
            color: "var(--ah-muted)",
          }}
        >
          {extra}
        </span>
      ) : null}
    </div>
  );
}

/** 新界面二级页外壳：返回按钮 + 标题/副标题 + 右上动作，统一滚动区与 Toast。 */
export default function SubPage({
  title,
  sub,
  onBack,
  action,
  children,
  className = "",
}: {
  title: ReactNode;
  sub?: ReactNode;
  onBack?: () => void;
  action?: ReactNode;
  children: ReactNode;
  className?: string;
}) {
  return (
    <div className={"n-app n-subpage " + className} data-enter="forward">
      <header
        className="n-sub-head"
        style={{
          gap: 4,
          padding: "8px 12px 8px 6px",
          minHeight: 60,
          borderBottom: "1px solid color-mix(in srgb, var(--ah-line) 78%, transparent)",
          background:
            "linear-gradient(180deg, color-mix(in srgb, var(--ah-tint) 30%, var(--ah-bg)) 0%, var(--ah-bg) 100%)",
        }}
      >
        <span style={{ flex: "0 0 auto", width: 44, height: 44, display: "grid" }}>
          <IconButton
            icon="back"
            label="返回"
            onClick={() => {
              if (onBack) onBack();
              else backSub();
            }}
          />
        </span>
        <div className="n-sub-titlebox" style={{ gap: 2, paddingLeft: 2 }}>
          <div
            className="n-sub-title"
            title={typeof title === "string" ? title : undefined}
            style={{
              display: "flex",
              alignItems: "center",
              gap: 8,
              fontSize: 20,
              lineHeight: "26px",
              fontWeight: 700,
              letterSpacing: "-0.015em",
            }}
          >
            <span
              aria-hidden="true"
              style={{ width: 3, height: 16, borderRadius: 999, background: "var(--ah-signal)", flex: "0 0 auto" }}
            />
            <span style={ELLIPSIS}>{title}</span>
          </div>
          {sub ? (
            <div
              className="n-sub-sub"
              title={typeof sub === "string" ? sub : undefined}
              style={{ paddingLeft: 11, fontSize: 12, lineHeight: "17px", letterSpacing: "0.005em" }}
            >
              {sub}
            </div>
          ) : null}
        </div>
        <div className="n-sub-action" style={{ minWidth: 0, gap: 2 }}>
          {action}
        </div>
      </header>
      <div className="n-scroll n-scroll-pad" style={{ paddingTop: 8 }}>
        {children}
      </div>
      <ToastHost />
    </div>
  );
}
