import { useEffect, useState, type CSSProperties } from "react";
import { useStore } from "../store";
import { apiFetch } from "../lib/api";
import SubPage, { EmptyState, GroupTitle, InlineBanner, ScopeNote, SkelPanel } from "./SubPage";
import { AnimatePresence, Pressable, StaggerItem, StaggerList, motion, risePresence, useMotionPrefs } from "./motion";
import { Btn, ConfirmSheet, Icon, IconButton, Sheet, SheetAction, Spinner, toDate } from "./ui";

const PRESETS: [string, string][] = [
  ["每天 9:00", "0 9 * * *"],
  ["每天 18:00", "0 18 * * *"],
  ["每周一 9:00", "0 9 * * 1"],
  ["每小时", "0 * * * *"],
];

type JobTone = { bg: string; fg: string; bd: string; dot: string };

function jobState(j: any): { label: string; cls: string; tone: JobTone } {
  const s = String(j?.state || "").toLowerCase();
  if (j?.enabled === false || s === "paused")
    return {
      label: "已暂停",
      cls: "n-tag-plain",
      tone: { bg: "var(--ah-soft)", fg: "var(--ah-muted)", bd: "var(--ah-line)", dot: "var(--ah-muted)" },
    };
  if (s === "running")
    return {
      label: "运行中",
      cls: "n-tag-warm",
      tone: {
        bg: "var(--ah-warm)",
        fg: "var(--ah-warn)",
        bd: "color-mix(in srgb, var(--ah-warn) 30%, transparent)",
        dot: "var(--ah-warn)",
      },
    };
  if (s === "scheduled" || s === "active" || j?.enabled)
    return {
      label: "已启用",
      cls: "n-tag-tint",
      tone: {
        bg: "var(--ah-tint)",
        fg: "var(--ah-signal)",
        bd: "color-mix(in srgb, var(--ah-signal) 28%, transparent)",
        dot: "var(--ah-signal)",
      },
    };
  return {
    label: s || "—",
    cls: "n-tag-plain",
    tone: { bg: "var(--ah-soft)", fg: "var(--ah-muted)", bd: "var(--ah-line)", dot: "var(--ah-muted)" },
  };
}

function scheduleExpr(j: any): string {
  const s = j?.schedule;
  const e = s?.expr ?? s?.expression ?? (typeof s === "string" ? s : "");
  return typeof e === "string" ? e : "";
}

const CRON_MONTHS: Record<string, number> = {
  JAN: 1,
  FEB: 2,
  MAR: 3,
  APR: 4,
  MAY: 5,
  JUN: 6,
  JUL: 7,
  AUG: 8,
  SEP: 9,
  OCT: 10,
  NOV: 11,
  DEC: 12,
};

const CRON_WEEKDAYS: Record<string, number> = {
  SUN: 0,
  MON: 1,
  TUE: 2,
  WED: 3,
  THU: 4,
  FRI: 5,
  SAT: 6,
};

type CronField = {
  min: number;
  max: number;
  names?: Record<string, number>;
  // 日字段：L（当月最后一天）、L-n、LW；周字段：L（最后一天）、nL（当月最后一个星期 n）
  allowLast?: boolean;
  // 日字段专用：LW（当月最后一个工作日）、nW（最接近 n 号的工作日）
  allowWeekday?: boolean;
};

// 后端 parse_schedule 先做 ^[A-Za-z\d\*\-,\/]+$ 预筛再交 croniter，因此 #、? 及任何其它字符一律不接受
const CRON_FIELD_RE = /^[A-Za-z\d*,\/-]+$/;

function cronFieldValue(tok: string, spec: CronField): number | null {
  if (!tok) return null;
  if (spec.names) {
    const up = tok.toUpperCase();
    if (Object.prototype.hasOwnProperty.call(spec.names, up)) return spec.names[up];
  }
  if (!/^\d+$/.test(tok)) return null;
  const n = Number(tok);
  return n >= spec.min && n <= spec.max ? n : null;
}

// 普通项：*、单值、a-b 范围，可带 /step；名字大小写不敏感
// 先走普通项，JUL、WED 等含 L/W 的月名周名不会被误判为扩展符
function cronPlainItemOk(item: string, spec: CronField, span: number): boolean {
  if (!item) return false;
  const slash = item.split("/");
  if (slash.length > 2) return false;
  const base = slash[0];
  if (!base) return false;
  if (slash.length === 2) {
    const st = slash[1];
    if (!/^\d+$/.test(st)) return false;
    const step = Number(st);
    if (step < 1 || step > span) return false;
  }
  if (base === "*") return true;
  const range = base.split("-");
  if (range.length === 2) {
    if (!range[0] || !range[1]) return false;
    const a = cronFieldValue(range[0], spec);
    const b = cronFieldValue(range[1], spec);
    return a !== null && b !== null && a <= b;
  }
  if (range.length > 2) return false;
  return cronFieldValue(base, spec) !== null;
}

// 单项校验：普通项优先，再认各字段允许的 L/W 扩展（不支持 #、?、年字段，扩展项不带 /step）
function cronItemOk(item: string, spec: CronField): boolean {
  if (!item) return false;
  const up = item.toUpperCase();
  const span = spec.max - spec.min + 1;
  if (cronPlainItemOk(item, spec, span)) return true;
  if (up.includes("/")) return false;
  // 日字段：L、LW、L-n（n 1-31）、nW（n 1-31）；不接受 5L 这类周字段写法
  if (spec.allowWeekday) {
    if (up === "LW") return true;
    if (/^L-\d+$/.test(up)) {
      const n = Number(up.slice(2));
      return n >= spec.min && n <= spec.max;
    }
    if (/^\d+W$/.test(up)) {
      const n = Number(up.slice(0, -1));
      return n >= spec.min && n <= spec.max;
    }
    return up === "L";
  }
  // 周字段：L、nL（n 0-7 或周名后跟 L，如 5L / FRIL）；明确拒绝周字段 L-n
  if (spec.allowLast) {
    if (up === "L") return true;
    if (/^(\d+|[A-Z]{3})L$/.test(up)) {
      return cronFieldValue(up.slice(0, -1), spec) !== null;
    }
    return false;
  }
  return false;
}

function cronFieldOk(part: string, spec: CronField): boolean {
  if (!part || !CRON_FIELD_RE.test(part)) return false;
  const items = part.split(",");
  if (items.some((x) => !x)) return false;
  return items.every((item) => cronItemOk(item, spec));
}

function isValidCron(v: string): boolean {
  const parts = v.trim().split(/\s+/).filter(Boolean);
  if (parts.length !== 5 && parts.length !== 6) return false;
  if (parts.some((p) => !CRON_FIELD_RE.test(p))) return false;
  const sec: CronField = { min: 0, max: 59 };
  const min: CronField = { min: 0, max: 59 };
  const hour: CronField = { min: 0, max: 23 };
  const dom: CronField = { min: 1, max: 31, allowLast: true, allowWeekday: true };
  const month: CronField = { min: 1, max: 12, names: CRON_MONTHS };
  const dow: CronField = { min: 0, max: 7, names: CRON_WEEKDAYS, allowLast: true };
  // croniter 语义：6 段一律按“秒 分 时 日 月 周”解释，秒在最前，末段不当年份
  // 尾段若是年份（如 2027）会因超周字段范围 0-7 被拒
  if (parts.length === 6) {
    return (
      cronFieldOk(parts[0], sec) &&
      cronFieldOk(parts[1], min) &&
      cronFieldOk(parts[2], hour) &&
      cronFieldOk(parts[3], dom) &&
      cronFieldOk(parts[4], month) &&
      cronFieldOk(parts[5], dow)
    );
  }
  return (
    cronFieldOk(parts[0], min) &&
    cronFieldOk(parts[1], hour) &&
    cronFieldOk(parts[2], dom) &&
    cronFieldOk(parts[3], month) &&
    cronFieldOk(parts[4], dow)
  );
}

function scheduleText(j: any): string {
  const d = j?.schedule_display || j?.schedule?.display || j?.schedule?.expr || j?.schedule?.expression || j?.schedule;
  if (typeof d === "string") return d;
  if (d && typeof d === "object") return d.expr || d.expression || d.value || JSON.stringify(d);
  return "";
}

function fmtWhen(v: any): string {
  const d = toDate(v);
  if (!d) return "—";
  const now = new Date();
  const hm = `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
  const same = (a: Date, b: Date) => a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate();
  if (same(d, now)) return `今天 ${hm}`;
  const tmr = new Date(now);
  tmr.setDate(now.getDate() + 1);
  if (same(d, tmr)) return `明天 ${hm}`;
  const md = `${d.getMonth() + 1}月${d.getDate()}日`;
  return d.getFullYear() === now.getFullYear()
    ? `${md} ${hm}`
    : `${d.getFullYear()}年${md} ${hm}`;
}

function fmtCountdown(v: any): string {
  const d = toDate(v);
  if (!d) return "";
  const ms = d.getTime() - Date.now();
  const abs = Math.abs(ms);
  if (abs < 60000) return ms >= 0 ? "即将运行" : "刚刚超时";
  const mins = Math.round(abs / 60000);
  const h = Math.floor(mins / 60);
  let txt: string;
  if (h >= 24) {
    const days = Math.floor(h / 24);
    const rh = h % 24;
    txt = `${days} 天${rh ? ` ${rh} 小时` : ""}`;
  } else if (h >= 1) {
    const m = mins % 60;
    txt = `${h} 小时${m ? ` ${m} 分钟` : ""}`;
  } else {
    txt = `${mins} 分钟`;
  }
  return ms >= 0 ? `${txt}后` : `已逾期 ${txt}`;
}

function nextTone(v: any): { soon: boolean; overdue: boolean } {
  const d = toDate(v);
  if (!d) return { soon: false, overdue: false };
  const ms = d.getTime() - Date.now();
  return { soon: ms >= 0 && ms <= 60 * 60 * 1000, overdue: ms < 0 };
}

const KV_STYLE: CSSProperties = {
  padding: "9px 2px",
  borderBottom: "1px solid color-mix(in srgb, var(--ah-line) 65%, transparent)",
  fontSize: "0.84rem",
};

async function errText(r: Response): Promise<string> {
  try {
    const j = await r.json();
    const d = j?.detail;
    if (typeof d === "string") return d;
    if (d != null) return JSON.stringify(d);
  } catch {}
  return "";
}

type FormState = {
  mode: "new" | "edit";
  id: string;
  name: string;
  when: string;
  prompt: string;
  origName: string;
  origWhen: string;
  origPrompt: string;
};

export default function TasksScreen() {
  const cronJobs = useStore((s) => s.cronJobs);
  const cronLoaded = useStore((s) => s.cronLoaded);
  const cronLoading = useStore((s) => (s as any).cronLoading === true);
  const cronError = useStore((s) => String((s as any).cronError || ""));
  const loadCronJobs = useStore((s) => s.loadCronJobs);
  const servers = useStore((s) => s.servers);
  const currentId = useStore((s) => s.currentId);
  const toastMsg = useStore((s) => s.toastMsg);

  const srv = servers.find((x) => x.id === currentId) || servers[0];
  const prof = ((srv?.profile || "default").trim() || "default");

  const [refreshing, setRefreshing] = useState(false);
  const [busy, setBusy] = useState("");
  const [detail, setDetail] = useState<any | null>(null);
  const [form, setForm] = useState<FormState | null>(null);
  const [formInit, setFormInit] = useState("");
  const [formErr, setFormErr] = useState("");
  const [discardForm, setDiscardForm] = useState(false);
  const [saving, setSaving] = useState(false);
  const [confirmAct, setConfirmAct] = useState<{ kind: "trigger" | "delete"; job: any } | null>(null);
  const [runsFor, setRunsFor] = useState<any | null>(null);
  const [runs, setRuns] = useState<any[]>([]);
  const [runsBusy, setRunsBusy] = useState(false);
  const [runsErr, setRunsErr] = useState("");
  const prefs = useMotionPrefs();
  const [, setTick] = useState(0);

  useEffect(() => {
    void loadCronJobs();
  }, [srv?.url, loadCronJobs]);

  // 倒计时每 30 秒刷新一次展示（不触发任何请求）
  useEffect(() => {
    const t = window.setInterval(() => setTick((n) => n + 1), 30000);
    return () => window.clearInterval(t);
  }, []);

  const jobs: any[] = Array.isArray(cronJobs) ? cronJobs : [];

  const refresh = async () => {
    if (refreshing) return;
    setRefreshing(true);
    try {
      await loadCronJobs();
    } finally {
      setRefreshing(false);
    }
  };

  const formSig = (f: FormState) => JSON.stringify([f.name, f.when, f.prompt]);
  const formDirty = !!form && formSig(form) !== formInit;

  const closeForm = () => {
    if (saving) return;
    if (formDirty) setDiscardForm(true);
    else {
      setForm(null);
      setFormErr("");
    }
  };

  const openNew = () => {
    const f: FormState = { mode: "new", id: "", name: "", when: "", prompt: "", origName: "", origWhen: "", origPrompt: "" };
    setFormErr("");
    setForm(f);
    setFormInit(formSig(f));
  };

  const openEdit = (j: any) => {
    setDetail(null);
    setFormErr("");
    const origName = String(j.name || "").trim();
    const origPrompt = String(j.prompt || "").trim();
    // 预填优先用 cron 表达式（schedule 可能是字符串或对象）；旧接口只有 schedule_display 时仅用于显示，不当作 cron 提交
    const expr = scheduleExpr(j);
    const when = expr || scheduleText(j);
    const f: FormState = {
      mode: "edit",
      id: String(j.id || ""),
      name: origName,
      when,
      prompt: origPrompt,
      origName,
      origWhen: when.trim(),
      origPrompt,
    };
    setForm(f);
    setFormInit(formSig(f));
  };

  const saveJob = async () => {
    if (!srv || saving || !form) return;
    const name = form.name.trim();
    const schedule = form.when.trim();
    const prompt = form.prompt.trim();
    if (!prompt) {
      setFormErr("提示词不能为空");
      return;
    }
    let payload: any;
    if (form.mode === "edit") {
      const updates: Record<string, string> = {};
      if (name !== form.origName) updates.name = name;
      if (prompt !== form.origPrompt) updates.prompt = prompt;
      // 只提交用户真正改动的字段；只改名字/提示词时绝不改动 schedule
      if (schedule !== form.origWhen) {
        if (!isValidCron(schedule)) {
          setFormErr("日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *");
          return;
        }
        updates.schedule = schedule;
      }
      if (Object.keys(updates).length === 0) {
        toastMsg("没有改动");
        setForm(null);
        return;
      }
      payload = { updates };
    } else {
      if (!schedule) {
        setFormErr("日程和提示词都要填");
        return;
      }
      if (!isValidCron(schedule)) {
        setFormErr("日程要填 5 段或 6 段 cron 表达式，例如 0 9 * * *");
        return;
      }
      payload = { name, schedule, prompt };
    }
    setSaving(true);
    setFormErr("");
    try {
      let r: Response;
      if (form.mode === "edit") {
        r = await apiFetch(srv.url, `/api/cron/jobs/${encodeURIComponent(form.id)}?profile=${encodeURIComponent(prof)}`, {
          method: "PUT",
          body: JSON.stringify(payload),
        });
      } else {
        r = await apiFetch(srv.url, `/api/cron/jobs?profile=${encodeURIComponent(prof)}`, {
          method: "POST",
          body: JSON.stringify(payload),
        });
      }
      if (!r.ok) {
        setFormErr(`保存失败 ${r.status} ${await errText(r)}`.trim().slice(0, 140));
        return;
      }
      toastMsg(form.mode === "edit" ? "已保存修改" : "已创建定时任务");
      setForm(null);
      await loadCronJobs();
    } catch {
      setFormErr("保存失败：连不上");
    } finally {
      setSaving(false);
    }
  };

  const act = async (kind: "pause" | "resume" | "trigger", j: any, confirmed = false) => {
    if (!srv || busy) return;
    if (kind === "trigger" && !confirmed) {
      setConfirmAct({ kind: "trigger", job: j });
      return;
    }
    setBusy(kind + ":" + j.id);
    try {
      const r = await apiFetch(srv.url, `/api/cron/jobs/${encodeURIComponent(j.id)}/${kind}`, { method: "POST" });
      if (!r.ok) {
        toastMsg(`操作失败 ${r.status} ${(await errText(r)).slice(0, 80)}`.trim());
        return;
      }
      toastMsg(kind === "pause" ? "已暂停" : kind === "resume" ? "已恢复" : "已触发");
      setDetail(null);
      await loadCronJobs();
    } catch {
      toastMsg("操作失败：连不上");
    } finally {
      setBusy("");
    }
  };

  const delJob = async (j: any, confirmed = false) => {
    if (!srv || busy) return;
    if (!confirmed) {
      setConfirmAct({ kind: "delete", job: j });
      return;
    }
    setBusy("del:" + j.id);
    try {
      const r = await apiFetch(srv.url, `/api/cron/jobs/${encodeURIComponent(j.id)}?profile=${encodeURIComponent(prof)}`, {
        method: "DELETE",
      });
      if (!r.ok) {
        toastMsg(`删除失败 ${r.status} ${(await errText(r)).slice(0, 80)}`.trim());
        return;
      }
      toastMsg("已删除定时任务");
      setDetail(null);
      await loadCronJobs();
    } catch {
      toastMsg("删除失败：连不上");
    } finally {
      setBusy("");
    }
  };

  const openRuns = async (j: any) => {
    if (!srv) return;
    setDetail(null);
    setRunsFor(j);
    setRuns([]);
    setRunsErr("");
    setRunsBusy(true);
    try {
      const r = await apiFetch(srv.url, `/api/cron/jobs/${encodeURIComponent(j.id)}/runs`);
      if (!r.ok) {
        setRunsErr(`读取失败 ${r.status}`);
        return;
      }
      const jj = await r.json();
      setRuns(Array.isArray(jj) ? jj : Array.isArray(jj?.runs) ? jj.runs : []);
    } catch {
      setRunsErr("读取失败：连不上");
    } finally {
      setRunsBusy(false);
    }
  };

  const paused = (j: any) => j?.enabled === false || String(j?.state || "").toLowerCase() === "paused";

  return (
    <SubPage
      title="定时任务"
      sub={`${srv?.name || "这台电脑"} · ${prof}`}
      action={
        <>
          <IconButton icon="refresh" label="刷新" onClick={refresh} disabled={refreshing || cronLoading} />
          <IconButton icon="plus" label="新建定时任务" onClick={openNew} />
        </>
      }
    >
      <AnimatePresence initial={false}>
        {(cronLoading || (!cronLoaded && !cronError)) && jobs.length === 0 && (
          <motion.div key="tasks-skel" {...risePresence(prefs)}>
            <SkelPanel rows={3} />
          </motion.div>
        )}
      </AnimatePresence>

      {cronError && jobs.length === 0 && (
        <EmptyState
          icon="alert"
          tone="danger"
          role="alert"
          title="读不到定时任务"
          text={cronError}
          action={
            <Btn variant="secondary" onClick={() => void loadCronJobs()} disabled={cronLoading}>
              {cronLoading ? "重试中…" : "重试"}
            </Btn>
          }
        />
      )}

      <AnimatePresence initial={false}>
        {cronError && jobs.length > 0 && (
          <motion.div key="tasks-banner" {...risePresence(prefs)}>
            <InlineBanner
              tone="warn"
              icon="alert"
              action={
                <button
                  type="button"
                  className="n-mini"
                  onClick={() => void loadCronJobs()}
                  disabled={cronLoading}
                  style={{ minHeight: 36, padding: "0 12px" }}
                >
                  {cronLoading ? "重试中…" : "重试"}
                </button>
              }
            >
              刷新失败：{cronError}
            </InlineBanner>
          </motion.div>
        )}
      </AnimatePresence>

      {cronLoaded && !cronError && !cronLoading && jobs.length === 0 && (
        <EmptyState
          icon="clock"
          title="还没有定时任务"
          text="让电脑按日程自动做一件事，例如每天早上整理待办或提醒你复盘。"
          action={
            <Btn variant="primary" onClick={openNew}>
              创建第一个定时任务
            </Btn>
          }
        />
      )}

      {jobs.length > 0 && (
        <>
          <GroupTitle
            title="全部任务"
            extra={
              <span
                style={{
                  display: "inline-flex",
                  alignItems: "center",
                  minWidth: 24,
                  height: 22,
                  padding: "0 8px",
                  borderRadius: 999,
                  background: "var(--ah-soft)",
                  border: "1px solid var(--ah-line)",
                  color: "var(--ah-ink)",
                  fontSize: 12,
                  fontWeight: 600,
                  fontVariantNumeric: "tabular-nums",
                }}
              >
                {jobs.length}
              </span>
            }
          />
          <StaggerList enabled className="n-job-list">
            {jobs.map((j: any, idx: number) => {
              const st = jobState(j);
              const name = j.name || "未命名任务";
              const when = fmtWhen(j.next_run_at);
              const cd = fmtCountdown(j.next_run_at);
              const nt = nextTone(j.next_run_at);
              const failed = /fail|error|timeout|cancel|abort|exception/i.test(String(j.last_status || ""));
              return (
                <StaggerItem key={j.id || idx} index={idx}>
                  <div style={{ position: "relative" }}>
                    <button
                      type="button"
                      className="n-card n-job-card"
                      onClick={() => setDetail(j)}
                      aria-label={`${name}，状态${st.label}，下次运行 ${when}${cd ? `（${cd}）` : ""}`}
                      style={{ borderLeft: `3px solid ${st.tone.dot}`, textAlign: "left" }}
                    >
                      <span className="n-job-top" style={{ paddingRight: 76, minHeight: 44, alignItems: "center" }}>
                        <span
                          className={"n-tag " + st.cls}
                          style={{
                            display: "inline-flex",
                            alignItems: "center",
                            gap: 5,
                            flex: "0 0 auto",
                            height: 24,
                            padding: "0 8px",
                            borderRadius: 999,
                            background: st.tone.bg,
                            color: st.tone.fg,
                            border: `1px solid ${st.tone.bd}`,
                            fontSize: 11.5,
                            fontWeight: 650,
                            lineHeight: 1,
                          }}
                        >
                          <span
                            aria-hidden="true"
                            style={{ width: 6, height: 6, borderRadius: 999, background: st.tone.dot }}
                          />
                          {st.label}
                        </span>
                        <span className="n-job-name" title={String(name)} style={{ fontSize: 15.5, minWidth: 0 }}>
                          {name}
                        </span>
                      </span>
                      <span
                        className="n-job-sched"
                        style={{
                          display: "flex",
                          alignItems: "center",
                          gap: 6,
                          fontSize: 12.5,
                          lineHeight: 1.45,
                          color: "var(--ah-muted)",
                          minWidth: 0,
                          paddingRight: 70,
                        }}
                      >
                        <Icon name="clock" size={13} style={{ flex: "0 0 auto", opacity: 0.8 }} />
                        <span
                          style={{
                            minWidth: 0,
                            overflowWrap: "anywhere",
                            fontFamily: "var(--ah-font-mono)",
                            fontSize: 12,
                          }}
                        >
                          {scheduleText(j) || "—"}
                        </span>
                      </span>
                      <span
                        className="n-job-foot"
                        style={{ flexDirection: "column", alignItems: "stretch", gap: 3, fontSize: 12 }}
                      >
                        <span style={{ display: "flex", alignItems: "center", gap: 6, minWidth: 0 }}>
                          <span
                            style={{
                              flex: "0 1 auto",
                              minWidth: 0,
                              overflow: "hidden",
                              textOverflow: "ellipsis",
                              whiteSpace: "nowrap",
                              color: nt.soon ? "var(--ah-signal)" : nt.overdue ? "var(--ah-danger)" : "var(--ah-muted)",
                              fontWeight: nt.soon || nt.overdue ? 600 : 500,
                              fontVariantNumeric: "tabular-nums",
                            }}
                          >
                            下次 {when}
                            {cd ? ` · ${cd}` : ""}
                          </span>
                          <Icon
                            name="right"
                            size={15}
                            style={{ marginLeft: "auto", flex: "0 0 auto", color: "var(--ah-muted)", opacity: 0.8 }}
                          />
                        </span>
                        {j.last_status ? (
                          <span
                            className={"n-job-last" + (failed ? " bad" : "")}
                            style={{
                              display: "block",
                              maxWidth: "100%",
                              fontSize: 11.5,
                              overflow: "hidden",
                              textOverflow: "ellipsis",
                              whiteSpace: "nowrap",
                              color: failed ? "var(--ah-danger)" : "var(--ah-muted)",
                            }}
                            title={`上次 ${String(j.last_status)}`}
                          >
                            上次 {String(j.last_status).slice(0, 48)}
                          </span>
                        ) : null}
                      </span>
                    </button>
                    <Pressable
                      type="button"
                      className="n-mini"
                      aria-label={`编辑任务：${name}`}
                      title="编辑任务"
                      onClick={() => openEdit(j)}
                      style={{
                        position: "absolute",
                        top: 10,
                        right: 12,
                        height: 44,
                        minHeight: 44,
                        padding: "0 10px",
                        display: "inline-flex",
                        alignItems: "center",
                        gap: 4,
                        borderRadius: 12,
                        border: "1px solid var(--ah-line)",
                        background: "var(--ah-paper)",
                        color: "var(--ah-ink)",
                        fontSize: 12,
                        fontWeight: 600,
                        lineHeight: 1,
                      }}
                    >
                      <Icon name="edit" size={14} />
                      编辑
                    </Pressable>
                  </div>
                </StaggerItem>
              );
            })}
          </StaggerList>
        </>
      )}

      <ScopeNote icon="info" tone="plain">
        <b style={{ color: "var(--ah-ink)", fontWeight: 600 }}>在电脑上执行：</b>
        定时任务按电脑时间运行；手机关机也会照常执行，记录在任务详情里查看。
      </ScopeNote>

      {/* 任务详情 */}
      <Sheet open={!!detail} onClose={() => setDetail(null)} title={detail?.name || "定时任务"}>
        {detail && (
          <>
            <div
              className="n-kv-list"
              style={{
                padding: "2px 12px",
                borderRadius: 14,
                border: "1px solid var(--ah-line)",
                background: "var(--ah-paper)",
              }}
            >
              {(() => {
                const st = jobState(detail);
                return (
                  <div className="n-kv" style={{ ...KV_STYLE, alignItems: "center" }}>
                    <span>状态</span>
                    <b style={{ display: "inline-flex", alignItems: "center", gap: 6, color: st.tone.fg }}>
                      <span
                        aria-hidden="true"
                        style={{ width: 7, height: 7, borderRadius: 999, background: st.tone.dot }}
                      />
                      {st.label}
                    </b>
                  </div>
                );
              })()}
              <div className="n-kv" style={KV_STYLE}>
                <span>日程</span>
                <b style={{ fontFamily: "var(--ah-font-mono)", fontSize: "0.8rem" }}>{scheduleText(detail) || "—"}</b>
              </div>
              <div className="n-kv" style={KV_STYLE}>
                <span>下次运行</span>
                <b style={{ fontVariantNumeric: "tabular-nums" }}>
                  {fmtWhen(detail.next_run_at)}
                  {fmtCountdown(detail.next_run_at) ? (
                    <em
                      style={{
                        display: "block",
                        fontStyle: "normal",
                        fontSize: 11.5,
                        fontWeight: 600,
                        color: "var(--ah-signal)",
                      }}
                    >
                      {fmtCountdown(detail.next_run_at)}
                    </em>
                  ) : null}
                </b>
              </div>
              <div className="n-kv" style={KV_STYLE}>
                <span>上次运行</span>
                <b>{fmtWhen(detail.last_run_at)}</b>
              </div>
              {detail.last_status ? (
                <div className="n-kv" style={KV_STYLE}>
                  <span>上次结果</span>
                  <b
                    style={{
                      color: /(fail|error|timeout|cancel|abort|exception)/i.test(String(detail.last_status))
                        ? "var(--ah-danger)"
                        : "var(--ah-ink)",
                    }}
                  >
                    {String(detail.last_status)}
                  </b>
                </div>
              ) : null}
              {(() => {
                const rawErr = detail.last_error ? String(detail.last_error).trim().slice(0, 260) : "";
                const st = String(detail.last_status || "");
                const failed = /(fail|error|timeout|timed out|cancel|abort|exception)/i.test(st);
                const text = rawErr || (failed ? st.trim().slice(0, 260) : "");
                return text ? (
                  <div className="n-kv" style={{ ...KV_STYLE, borderBottom: detail.prompt ? undefined : "none" }}>
                    <span>上次错误</span>
                    <b style={{ color: "var(--ah-danger)" }}>{text}</b>
                  </div>
                ) : null;
              })()}
              {detail.prompt ? (
                <div className="n-job-prompt" style={{ borderBottom: "none" }}>
                  <span>提示词</span>
                  <p>{String(detail.prompt)}</p>
                </div>
              ) : null}
            </div>
            <div className="n-action-list">
              <SheetAction icon="clock" onClick={() => act(paused(detail) ? "resume" : "pause", detail)} disabled={busy.startsWith("pause") || busy.startsWith("resume")}>
                {paused(detail) ? "恢复任务" : "暂停任务"}
              </SheetAction>
              <SheetAction icon="send" onClick={() => act("trigger", detail)} disabled={busy.startsWith("trigger")}>
                立即运行一次
              </SheetAction>
              <SheetAction icon="file" onClick={() => openRuns(detail)}>
                查看运行记录
              </SheetAction>
              <SheetAction icon="edit" onClick={() => openEdit(detail)}>
                编辑任务
              </SheetAction>
              <SheetAction icon="trash" danger onClick={() => delJob(detail)} disabled={busy.startsWith("del")}>
                删除任务
              </SheetAction>
            </div>
          </>
        )}
      </Sheet>

      {/* 新建 / 编辑 */}
      <Sheet open={!!form} onClose={closeForm} title={form?.mode === "edit" ? "编辑定时任务" : "新建定时任务"}>
        {form && (
          <div className="n-form">
            <label className="n-field">
              <span className="n-field-label">名称（选填）</span>
              <input
                className="n-input"
                value={form.name}
                onChange={(e) => setForm({ ...form, name: e.target.value })}
                placeholder="例如：每天早上的待办摘要"
                maxLength={80}
              />
            </label>
            <label className="n-field">
              <span className="n-field-label">日程（cron 表达式）</span>
              <input
                className="n-input n-mono"
                value={form.when}
                onChange={(e) => setForm({ ...form, when: e.target.value })}
                placeholder="例如：0 9 * * *（每天 9 点）"
                autoCapitalize="none"
                autoCorrect="off"
              />
            </label>
            <div className="n-chips n-preset-chips">
              {PRESETS.map(([label, expr]) => (
                <button type="button" key={expr} className={"n-chip" + (form.when.trim() === expr ? " on" : "")} onClick={() => setForm({ ...form, when: expr })}>
                  {label}
                </button>
              ))}
            </div>
            {form.mode === "edit" && form.when.trim() === form.origWhen && !isValidCron(form.when) && (
              <p className="n-note n-note-tight">这项是电脑给出的日程显示文本；只有改成 5 段或 6 段 cron 表达式并保存，才会修改日程。</p>
            )}
            <label className="n-field n-field-gap">
              <span className="n-field-label">要电脑做什么（提示词）</span>
              <textarea
                className="n-textarea"
                rows={5}
                value={form.prompt}
                onChange={(e) => setForm({ ...form, prompt: e.target.value })}
                placeholder="写清楚要它做的事和结果放到哪里"
              />
            </label>
            <p className="n-note n-note-tight">按电脑上的时区执行；下三次执行时间以电脑计算结果为准。保存和立即运行是两回事。</p>
            {formErr && <div className="n-form-err" role="alert">{formErr}</div>}
            <div className="n-form-actions n-form-actions-sticky">
              <Btn variant="secondary" block onClick={closeForm} disabled={saving}>取消</Btn>
              <Btn variant="primary" block busy={saving} disabled={!form.prompt.trim() || (form.mode === "new" && !form.when.trim())} onClick={saveJob}>
                保存
              </Btn>
            </div>
          </div>
        )}
      </Sheet>

      {/* 运行记录 */}
      <Sheet open={!!runsFor} onClose={() => setRunsFor(null)} title={`运行记录 · ${runsFor?.name || ""}`}>
        {runsBusy && (
          <div className="n-note" role="status" style={{ display: "flex", alignItems: "center", gap: 8 }}>
            <Spinner size={14} /> 正在读取记录…
          </div>
        )}
        {!runsBusy && runsErr && (
          <InlineBanner tone="danger" icon="alert" role="alert" style={{ margin: "4px 0 10px" }}>
            {runsErr}
          </InlineBanner>
        )}
        {!runsBusy && !runsErr && runs.length === 0 && (
          <EmptyState compact icon="clock" title="还没有运行记录" text="这个任务运行后，记录会出现在这里。" />
        )}
        {!runsBusy && runs.length > 0 && (
          <StaggerList enabled className="n-run-list">
            {runs.map((r: any, i: number) => (
              <StaggerItem key={r.id || i} index={i}>
                <div className="n-run-row">
                  <span className="n-run-ic"><Icon name="clock" size={16} /></span>
                  <span className="n-run-meta">
                    <span className="n-run-title">{String(r.title || r.summary || "运行记录").replace(/\s+/g, " ").slice(0, 140)}</span>
                    {r.preview ? <span className="n-run-sub">{String(r.preview).replace(/\s+/g, " ").slice(0, 180)}</span> : null}
                  </span>
                </div>
              </StaggerItem>
            ))}
          </StaggerList>
        )}
        <div className="n-form-actions">
          <Btn variant="primary" block onClick={() => setRunsFor(null)}>关闭</Btn>
        </div>
      </Sheet>

      <ConfirmSheet
        open={discardForm}
        title="放弃未保存的修改？"
        text="这个定时任务的内容改动了但没有保存，关闭后会丢失。"
        confirmLabel="放弃修改"
        cancelLabel="继续编辑"
        danger
        onCancel={() => setDiscardForm(false)}
        onConfirm={() => {
          setDiscardForm(false);
          setForm(null);
          setFormErr("");
        }}
      />

      <ConfirmSheet
        open={!!confirmAct}
        title={confirmAct?.kind === "trigger" ? "立即运行这个任务？" : "删除定时任务？"}
        text={
          confirmAct?.kind === "trigger"
            ? `立即运行「${confirmAct.job?.name || confirmAct.job?.id}」一次？会马上在电脑上执行。`
            : `删除定时任务「${confirmAct?.job?.name || confirmAct?.job?.id || ""}」？删除后它的运行记录也会一并移除。`
        }
        confirmLabel={confirmAct?.kind === "trigger" ? "立即运行" : "删除任务"}
        danger={confirmAct?.kind === "delete"}
        busy={!!busy}
        onCancel={() => setConfirmAct(null)}
        onConfirm={() => {
          const c = confirmAct;
          if (!c) return;
          setConfirmAct(null);
          if (c.kind === "trigger") void act("trigger", c.job, true);
          else void delJob(c.job, true);
        }}
      />
    </SubPage>
  );
}
