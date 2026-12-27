"""Hub 白名单策略：WS RPC 白名单 + HTTP 路由白名单 + off|audit|enforce 开关 + 脱敏审计。

设计要点：
- 开关全部走环境变量、每次请求实时读取（便于测试/热切换），默认 off → 完全沿用旧行为：
    HERMES_HUB_RPC_POLICY    = off | audit | enforce   （/api/ws 上行 JSON-RPC 方法过滤）
    HERMES_HUB_ROUTE_POLICY  = off | audit | enforce   （HTTP 反向代理路由白名单）
    HERMES_HUB_STRICT_MUTATE = 1                        （可选：限制 session.mutate 的 operation）
- 没有 method 的 WS 文本帧（客户端响应帧/通知回执）一律原样转发；二进制帧不经本模块。
- 审计文件：<hub_home>/policy-audit.jsonl（hub_home 见 store.hub_home()），单文件上限约 1MB，
  超限轮转为 .1（只留一份旧档）。每行只记 ts/method/path/allowed/reason，
  **绝不记录 payload、正文、query、token、cookie**。
"""
from __future__ import annotations

import json
import os
import posixpath
import re
import shutil
import tempfile
import threading
from datetime import datetime
from urllib.parse import unquote

from . import store

# ---------------------------------------------------------------- 模式开关

MODES = ("off", "audit", "enforce")

ENV_RPC_POLICY = "HERMES_HUB_RPC_POLICY"
ENV_ROUTE_POLICY = "HERMES_HUB_ROUTE_POLICY"
ENV_STRICT_MUTATE = "HERMES_HUB_STRICT_MUTATE"

AUDIT_FILENAME = "policy-audit.jsonl"
AUDIT_MAX_BYTES = 1_000_000  # 约 1MB；超限轮转为 .1

BIG_FRAME_BYTES = 64 * 1024  # 超过该大小的文本帧在 ws_proxy 里丢给线程解析
MAX_RPC_PARSE_BYTES = 2 * 1024 * 1024  # 无 "method" 标记的大帧直接跳过解析

_METHOD_MARK = '"method"'
_UNICODE_ESCAPE = "\\u"


def _norm_mode(v: str | None) -> str:
    s = (v or "").strip().lower()
    return s if s in MODES else "off"


def rpc_mode() -> str:
    return _norm_mode(os.environ.get(ENV_RPC_POLICY))


def route_mode() -> str:
    return _norm_mode(os.environ.get(ENV_ROUTE_POLICY))


def strict_mutate_enabled() -> bool:
    return (os.environ.get(ENV_STRICT_MUTATE) or "").strip().lower() in ("1", "true", "yes", "on")


def policy_summary() -> dict:
    """给 /hub/health、/hub/doctor、/hub/diagnostics 用的模式摘要（不含任何密钥/路径）。"""
    return {
        "rpc": rpc_mode(),
        "route": route_mode(),
        "strict_mutate": strict_mutate_enabled(),
    }


# ---------------------------------------------------------------- WS RPC 白名单

# 移动端实际在用（第二批实施时对照 hermes-mobile-app/src/store.ts 核对）
RPC_ALLOW = frozenset({
    "gateway.ping",
    "client.capabilities",
    "session.create",
    "session.resume",
    "session.mutate",
    "session.interrupt",
    "prompt.submit",
    "command.dispatch",
    "commands.catalog",
    "approval.received",
    "approval.respond",
    "clarify.respond",
    "file.attach",
})

# 预置 future：客户端后续版本会用到，先在白名单里留位（enforce 下放行）
RPC_FUTURE = frozenset({
    "client.hello",
    "session.events.since",
    "session.activate",
    "session.list",
    "session.active_list",
    "approval.pending",
    "request.answer",
    "clarify.lock",
})

RPC_ALLOWED = RPC_ALLOW | RPC_FUTURE

MUTATE_METHOD = "session.mutate"
# 只允许移动端 UI 实际用到的 5 个 operation（见 store.ts）
MUTATE_OPS_ALLOWED = frozenset({"compress", "branch", "rewind", "model", "reasoning"})

_SAFE_TOKEN_RE = re.compile(r"^[A-Za-z0-9_.:+-]{1,64}$")


def _rpc_error_reply(rid, method: str, *, operation: str | None = None, reason: str | None = None) -> dict:
    data: dict = {"method": method}
    if operation is not None:
        data["operation"] = operation
    if reason is not None:
        data["reason"] = reason
    return {
        "jsonrpc": "2.0",
        "id": rid,
        "error": {"code": -32601, "message": "rpc_not_allowed", "data": data},
    }


def inspect_rpc(text: str) -> dict | None:
    """判定一条 WS 上行文本帧。

    返回 None 表示「不是带 method 的 JSON-RPC 请求」（响应帧、非 JSON、超限大帧）→ 调用方原样转发。
    返回 dict：{allowed, method, id, has_id, reason, operation, reply}。
    """
    if not isinstance(text, str) or not text:
        return None
    n = len(text)
    has_mark = _METHOD_MARK in text
    # 大帧（file.attach 等）只有明显带 "method" 才解析；没有就跳过，避免白耗 CPU
    if n > MAX_RPC_PARSE_BYTES and not has_mark:
        return None
    # 快速路径：既没有 "method" 字面量也没有 \u 转义 → 不可能是带 method 的请求，直接放过
    if not has_mark and _UNICODE_ESCAPE not in text:
        return None
    try:
        obj = json.loads(text)
    except Exception:
        return None
    if not isinstance(obj, dict):
        return None
    method = obj.get("method")
    if not isinstance(method, str) or not method:
        return None

    has_id = "id" in obj
    rid = obj.get("id")
    op = None
    allowed = method in RPC_ALLOWED
    reason = "allowed" if allowed else "rpc_not_allowed"

    # 可选严格模式：session.mutate 只放行已知 operation（默认关，不影响现有行为）
    if allowed and method == MUTATE_METHOD and strict_mutate_enabled():
        params = obj.get("params")
        raw_op = params.get("operation") if isinstance(params, dict) else None
        op = raw_op if isinstance(raw_op, str) else None
        if op not in MUTATE_OPS_ALLOWED:
            allowed = False
            reason = "mutate_op_not_allowed"

    m_short = method[:128]
    dec: dict = {
        "allowed": allowed,
        "method": m_short,
        "id": rid,
        "has_id": has_id,
        "reason": reason,
        "operation": op[:64] if isinstance(op, str) else op,
        "reply": None,
    }
    if not allowed and has_id:
        dec["reply"] = _rpc_error_reply(
            rid, m_short,
            operation=(op[:64] if isinstance(op, str) else None),
            reason=(None if reason == "rpc_not_allowed" else reason),
        )
    return dec


# ---------------------------------------------------------------- HTTP 路由白名单

_ID = r"[^/]+"

# (方法, 编译后的正则, 原因标签)；路径已归一化、已解码
_STRICT_RULES: list[tuple[str, re.Pattern, str]] = [
    # ---- sessions
    ("GET", re.compile(r"/api/sessions"), "sessions"),
    ("GET", re.compile(r"/api/sessions/search"), "sessions"),
    ("GET", re.compile(r"/api/sessions/stats"), "sessions"),
    ("GET", re.compile(r"/api/sessions/empty/count"), "sessions"),
    ("GET", re.compile(rf"/api/sessions/{_ID}"), "sessions"),
    ("GET", re.compile(rf"/api/sessions/{_ID}/messages"), "sessions"),
    ("GET", re.compile(rf"/api/sessions/{_ID}/mutation-snapshot"), "sessions"),
    ("GET", re.compile(rf"/api/sessions/{_ID}/export"), "sessions"),
    ("DELETE", re.compile(r"/api/sessions/empty"), "sessions"),
    ("DELETE", re.compile(rf"/api/sessions/{_ID}"), "sessions"),
    ("PATCH", re.compile(rf"/api/sessions/{_ID}"), "sessions"),
    # ---- cron
    ("GET", re.compile(r"/api/cron/jobs"), "cron"),
    ("POST", re.compile(r"/api/cron/jobs"), "cron"),
    ("PUT", re.compile(rf"/api/cron/jobs/{_ID}"), "cron"),
    ("DELETE", re.compile(rf"/api/cron/jobs/{_ID}"), "cron"),
    ("POST", re.compile(rf"/api/cron/jobs/{_ID}/(?:pause|resume|trigger|cancel)"), "cron"),
    ("GET", re.compile(rf"/api/cron/jobs/{_ID}/runs"), "cron"),
    # ---- skills
    ("GET", re.compile(r"/api/skills"), "skills"),
    ("GET", re.compile(r"/api/skills/content"), "skills"),
    ("POST", re.compile(r"/api/skills/toggle"), "skills"),
    ("PUT", re.compile(r"/api/skills/toggle"), "skills"),   # 移动端/gateway 实际用 PUT
    ("PUT", re.compile(r"/api/skills/content"), "skills"),  # 移动端保存技能编辑用 PUT
    # ---- files
    ("GET", re.compile(r"/api/files"), "files"),
    ("GET", re.compile(r"/api/files/read"), "files"),
    ("GET", re.compile(r"/api/files/(?:download|stream)"), "files"),  # 移动端下载/预览附件（HEAD 随 GET 放行）
    ("POST", re.compile(r"/api/files/upload-stream"), "files"),
    ("POST", re.compile(r"/api/chat/file-upload"), "files"),
    # ---- audio
    ("POST", re.compile(r"/api/audio/transcribe"), "audio"),
    ("POST", re.compile(r"/api/audio/speak"), "audio"),
    # ---- git review（只读 + 暂存/取消暂存 + 提交/推送）
    ("GET", re.compile(r"/api/git/review/(?:list|diff)"), "git"),
    ("POST", re.compile(r"/api/git/review/(?:stage|unstage|commit|push)"), "git"),
    # ---- webapp：一次性 socket 票据（/api/ws 与语音流；socket/profile 走 query，不在路径里）
    ("POST", re.compile(r"/api/webapp/socket-ticket"), "webapp"),
    # ---- 发布/运维（管理面板与发布工具）
    ("GET", re.compile(r"/api/hermes/update/check"), "update"),
    ("POST", re.compile(r"/api/ops/backup"), "ops"),
    ("POST", re.compile(r"/api/ops/import-upload"), "ops"),  # 手机上传备份 zip 并恢复（服务端校验 zip / 单任务锁）
    # ---- 后台 action 状态轮询（备份创建后轮询 /api/actions/{name}/status?lines=1；
    # name 只允许字母数字-（如 backup / hermes-update），见 gateway web_routers/actions.py）
    ("GET", re.compile(r"/api/actions/[A-Za-z0-9-]{1,64}/status"), "actions"),
    # ---- profiles / model（只读）
    ("GET", re.compile(r"/api/profiles"), "profiles"),
    ("GET", re.compile(r"/api/model/(?:info|auxiliary|options)"), "model"),
    # ---- auth
    ("GET", re.compile(r"/api/auth/me"), "auth"),
    ("GET", re.compile(r"/api/auth/providers"), "auth"),  # 登录页 provider 引导（dashboard_auth/routes.py）
    ("POST", re.compile(r"/api/auth/(?:ws-ticket|logout|password-login)"), "auth"),
    # gateway 真实登录/登出路由（Hub 登录页与移动端都用 /auth/*，不是 /api/auth/*）
    ("POST", re.compile(r"/auth/(?:password-login|logout)"), "auth"),
    # ---- status / health
    ("GET", re.compile(r"/api/status"), "status"),
    ("GET", re.compile(r"/api/health"), "status"),
]

# 静态资源（只读 GET/HEAD）
_STATIC_RULES: list[tuple[str, re.Pattern, str]] = [
    ("GET", re.compile(r"/"), "static"),
    ("GET", re.compile(r"/assets/.+"), "static"),
    ("GET", re.compile(r"/(?:favicon\.ico|manifest\.webmanifest|sw\.js)"), "static"),
    ("GET", re.compile(r"/icon-[^/]+\.png"), "static"),
]

_STRICT_PREFIXES = ("/api", "/auth", "/hub")


def normalize_route_path(path: str) -> str | None:
    """把代理传进来的 path 归一化成 "/..."；可疑路径（..、反斜杠、NUL、控制字符）返回 None。"""
    if not isinstance(path, str):
        return None
    if "\x00" in path or "\\" in path:
        return None
    if any(ord(ch) < 0x20 for ch in path):
        return None
    try:
        p = unquote(path)
    except Exception:
        return None
    if "\x00" in p or "\\" in p or any(ord(ch) < 0x20 for ch in p):
        return None
    if not p.startswith("/"):
        p = "/" + p
    if "//" in p:
        # 多斜杠可能与上游解析不一致（歧义路径）：直接拒绝
        return None
    segs = p.split("/")
    if any(s in (".", "..") for s in segs):
        return None
    norm = posixpath.normpath(p)
    if not norm.startswith("/"):
        norm = "/" + norm
    if not norm.startswith("/"):
        return None
    return norm


def _match(rules: list[tuple[str, re.Pattern, str]], method: str, path: str) -> str | None:
    for rule_method, pattern, reason in rules:
        if method == rule_method or (method == "HEAD" and rule_method == "GET"):
            if pattern.fullmatch(path):
                return reason
    return None


def route_allowed(method: str, path: str) -> tuple[bool, str]:
    """HTTP 路由白名单判定。返回 (allowed, reason)。

    - /api、/auth、/hub 走严格清单（不做 SPA 兜底），/hub/* 本就不应进 proxy；
    - 其余路径只读 GET/HEAD 视为 SPA 导航/静态资源；
    - 写方法（POST/PUT/PATCH/DELETE/OPTIONS）一律要求命中严格清单。
    """
    m = (method or "").upper()
    norm = normalize_route_path(path)
    if norm is None:
        return False, "bad_path"
    is_strict = norm == "/api" or norm.startswith("/api/") \
        or norm == "/auth" or norm.startswith("/auth/") \
        or norm == "/hub" or norm.startswith("/hub/")
    if is_strict:
        reason = _match(_STRICT_RULES, m, norm)
        if reason is not None:
            return True, reason
        # 路径在白名单里但方法不对 → method_not_allowed；路径本身不在清单 → not_in_allowlist
        if any(pattern.fullmatch(norm) for _m, pattern, _r in _STRICT_RULES):
            return False, "method_not_allowed"
        return False, "not_in_allowlist"
    reason = _match(_STATIC_RULES, m, norm)
    if reason is not None:
        return True, reason
    if m in ("GET", "HEAD"):
        return True, "spa_nav"
    return False, "method_not_allowed"


def route_rules_summary() -> list[str]:
    """给 /hub/diagnostics 的白名单摘要（规则文本，不含任何敏感值）。"""
    rows = [f"{m} {p.pattern}" for m, p, _ in _STRICT_RULES]
    rows += [f"{m} {p.pattern}" for m, p, _ in _STATIC_RULES]
    rows.append("GET|HEAD <non /api,/auth,/hub> (SPA navigation)")
    return rows


# ---------------------------------------------------------------- 上游状态脱敏


def sanitize_gateway_status(data) -> dict:
    """把上游 /api/status 的 JSON 收敛成白名单字段（版本/运行态/组件枚举），绝不带路径或主机信息。"""
    out: dict = {}
    if not isinstance(data, dict):
        return out
    for key in ("version", "release_date", "gateway_state", "overall"):
        v = data.get(key)
        if isinstance(v, str) and _SAFE_TOKEN_RE.fullmatch(v):
            out[key] = v
    if isinstance(data.get("gateway_running"), bool):
        out["gateway_running"] = data["gateway_running"]
    comps = data.get("components")
    if isinstance(comps, dict):
        clean: dict = {}
        for name, entry in list(comps.items())[:32]:
            if not isinstance(name, str) or not _SAFE_TOKEN_RE.fullmatch(name) or not isinstance(entry, dict):
                continue
            row: dict = {}
            for f in ("status", "state", "reason"):
                v = entry.get(f)
                if isinstance(v, str) and _SAFE_TOKEN_RE.fullmatch(v):
                    row[f] = v
            for f in ("configured", "connected"):
                v = entry.get(f)
                if isinstance(v, int) and not isinstance(v, bool):
                    row[f] = v
            clean[name] = row
        out["components"] = clean
    return out


# ---------------------------------------------------------------- 审计日志


def hub_home() -> str:
    return store.hub_home()


def audit_path() -> str:
    return os.path.join(hub_home(), AUDIT_FILENAME)


def audit_size() -> int:
    try:
        return int(os.path.getsize(audit_path()))
    except Exception:
        return 0


_AUDIT_LOCK = threading.Lock()


def _now_iso() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def _append_audit(entry: dict) -> None:
    """追加一行 JSONL；单文件超过 AUDIT_MAX_BYTES 轮转为 .1。任何异常都吞掉，不影响业务请求。"""
    try:
        line = json.dumps(entry, ensure_ascii=False, separators=(",", ":")) + "\n"
        raw = line.encode("utf-8")
        p = audit_path()
        with _AUDIT_LOCK:
            try:
                size = os.path.getsize(p)
            except OSError:
                size = 0
            if size > 0 and size + len(raw) > AUDIT_MAX_BYTES:
                try:
                    os.replace(p, p + ".1")
                except OSError:
                    try:
                        os.remove(p)
                    except OSError:
                        pass
            with open(p, "a", encoding="utf-8") as f:
                f.write(line)
    except Exception:
        pass


def audit_rpc(mode: str, dec: dict | None) -> None:
    """WS RPC 审计：audit 模式记录全部带 method 的帧；enforce 只记被拒的。payload 绝不落盘。"""
    if mode not in ("audit", "enforce") or not dec:
        return
    if mode == "enforce" and dec.get("allowed"):
        return
    _append_audit({
        "ts": _now_iso(),
        "method": str(dec.get("method") or "")[:128],
        "path": "/api/ws",
        "allowed": bool(dec.get("allowed")),
        "reason": str(dec.get("reason") or "")[:64],
    })


def audit_http(mode: str, method: str, path: str, allowed: bool, reason: str) -> None:
    """HTTP 审计：audit 模式记录全部代理请求；enforce 只记被拒的。只记 method/path/allowed/reason。"""
    if mode not in ("audit", "enforce"):
        return
    if mode == "enforce" and allowed:
        return
    _append_audit({
        "ts": _now_iso(),
        "method": str(method or "").upper()[:16],
        "path": str(path or "")[:300],
        "allowed": bool(allowed),
        "reason": str(reason or "")[:64],
    })


# ---------------------------------------------------------------- 体检辅助


def data_health(home: str) -> dict:
    """data 目录可写性 + 磁盘余量（MB）。不返回任何路径。"""
    out: dict = {"writable": False, "disk_free_mb": None, "disk_total_mb": None}
    try:
        fd, probe = tempfile.mkstemp(prefix=".doctor-", dir=home)
        try:
            os.write(fd, b"ok")
        finally:
            os.close(fd)
            try:
                os.remove(probe)
            except OSError:
                pass
        out["writable"] = True
    except Exception:
        out["writable"] = False
    try:
        du = shutil.disk_usage(home)
        out["disk_free_mb"] = round(du.free / (1024 * 1024), 1)
        out["disk_total_mb"] = round(du.total / (1024 * 1024), 1)
    except Exception:
        pass
    return out


def now_iso() -> str:
    return _now_iso()
