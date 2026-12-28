import type { ReactNode } from "react";
import { IconButton, ToastHost } from "./ui";
import { backSub } from "./nav";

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
      <header className="n-sub-head">
        <IconButton
          icon="back"
          label="返回"
          onClick={() => {
            if (onBack) onBack();
            else backSub();
          }}
        />
        <div className="n-sub-titlebox">
          <div className="n-sub-title">{title}</div>
          {sub ? <div className="n-sub-sub">{sub}</div> : null}
        </div>
        <div className="n-sub-action">{action}</div>
      </header>
      <div className="n-scroll n-scroll-pad">{children}</div>
      <ToastHost />
    </div>
  );
}
