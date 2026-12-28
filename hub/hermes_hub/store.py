"""Hub 本地状态：配对码、设备令牌（只存 sha256）、一次性邀请、HMAC 密钥。

状态文件：%LOCALAPPDATA%\\hermes\\hub\\state.json（可用 HERMES_HUB_HOME 覆盖）。

并发：所有读改写都在同一把进程内 RLock（可重入）下完成，verify_pair / verify_token /
create_device / revoke / 邀请消费都是原子的，避免并发请求互相覆盖 state.json。
（跨进程，如 CLI 与 Hub 同时写，依赖 os.replace 的原子替换，不做文件锁。）
"""
from __future__ import annotations

import hashlib
import json
import os
import secrets
import threading
import time
from urllib.parse import urlsplit

PAIR_TTL = 600  # 配对码 10 分钟
DEVICE_TTL_DEFAULT_DAYS = 90  # 设备 cookie / token 默认有效期（天）；HERMES_HUB_DEVICE_TTL_DAYS 可覆盖


def device_ttl_seconds() -> int:
    try:
        days = float(os.environ.get("HERMES_HUB_DEVICE_TTL_DAYS", "") or DEVICE_TTL_DEFAULT_DAYS)
    except Exception:
        days = DEVICE_TTL_DEFAULT_DAYS
    return int(max(1.0, days) * 86400)

INVITE_TTL_DEFAULT = 300  # 邀请默认 5 分钟
INVITE_TTL_MIN = 120
INVITE_TTL_MAX = 600
INVITE_CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"  # 去掉 0/O/1/I/L 等易混字符
INVITE_CODE_LEN = 8
INVITE_TOKEN_BYTES = 32  # secrets.token_urlsafe(32) -> 43 字符
INVITE_KEEP_AFTER_EXPIRY = 7 * 24 * 3600  # 过期超过 7 天的邀请记录顺手清掉

_LOCK = threading.RLock()


# ---------------------------------------------------------------- 异常（可区分）


class InviteError(Exception):
    """邀请兑换失败基类；code 供 HTTP 层映射状态码：invalid / used / expired。"""

    code = "invite_error"

    def __init__(self, detail: str = "", *, code: str | None = None):
        super().__init__(detail or self.code)
        if code:
            self.code = code
        self.detail = detail or self.code


class InviteInvalid(InviteError):
    """令牌/短码对不上任何邀请（或彼此不匹配）。"""

    code = "invalid"


class InviteUsed(InviteError):
    """邀请已被消费过（一次性）。"""

    code = "used"


class InviteExpired(InviteError):
    """邀请已过期。"""

    code = "expired"


# ---------------------------------------------------------------- 路径与读写


def hub_home() -> str:
    p = os.environ.get("HERMES_HUB_HOME") or os.path.join(
        os.environ.get("LOCALAPPDATA") or os.path.expanduser("~"), "hermes", "hub"
    )
    os.makedirs(p, exist_ok=True)
    return p


def state_path() -> str:
    return os.path.join(hub_home(), "state.json")


def load() -> dict:
    with _LOCK:
        p = state_path()
        if os.path.exists(p):
            try:
                with open(p, encoding="utf-8") as f:
                    data = json.load(f)
                if isinstance(data, dict):
                    return data
            except Exception:
                pass
        return {}


def save(s: dict) -> None:
    with _LOCK:
        p = state_path()
        tmp = p + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(s, f, ensure_ascii=False, indent=2)
            f.flush()
            try:
                os.fsync(f.fileno())
            except Exception:
                pass
        os.replace(tmp, p)


def ensure_secret(s: dict) -> None:
    if not s.get("secret"):
        s["secret"] = secrets.token_urlsafe(32)


def _hash(tok: str) -> str:
    return hashlib.sha256(tok.encode("utf-8")).hexdigest()


# ---------------------------------------------------------------- 配对码（旧 6 位流程）


def _new_code() -> tuple[str, float]:
    return f"{secrets.randbelow(1_000_000):06d}", time.time() + PAIR_TTL


def ensure_pair(force_new: bool = False) -> tuple[str, float]:
    """返回当前有效配对码（过期则换新）。"""
    with _LOCK:
        s = load()
        ensure_secret(s)
        pair = s.get("pair") or {}
        now = time.time()
        if force_new or not pair.get("code") or float(pair.get("expires", 0)) < now:
            code, exp = _new_code()
            s["pair"] = {"code": code, "expires": exp}
            save(s)
        return s["pair"]["code"], float(s["pair"]["expires"])


def peek_pair() -> dict:
    with _LOCK:
        return dict(load().get("pair") or {})


def verify_pair(code: str) -> bool:
    code = (code or "").strip()
    if len(code) != 6 or not code.isdigit():
        return False
    with _LOCK:
        s = load()
        pair = s.get("pair") or {}
        ok = (
            bool(pair.get("code"))
            and secrets.compare_digest(str(pair.get("code")), code)
            and float(pair.get("expires", 0)) >= time.time()
        )
        if ok:
            # 一次性：用掉就立刻换新码，旧码作废（整个过程在同一把锁里，并发只成功一次）
            new_code, exp = _new_code()
            s["pair"] = {"code": new_code, "expires": exp}
            save(s)
        return ok


# ---------------------------------------------------------------- 设备


def _create_device_in(s: dict, name: str) -> tuple[dict, str]:
    """在已持有的 state 上追加设备（调用方负责 save）。"""
    ensure_secret(s)
    dev = {
        "id": "d_" + secrets.token_hex(6),
        "name": (name or "phone")[:60],
        "created": time.time(),
        "last_seen": 0,
        "expires": time.time() + device_ttl_seconds(),
    }
    token = secrets.token_urlsafe(32)
    dev["token_hash"] = _hash(token)
    s.setdefault("devices", []).append(dev)
    return dev, token


def create_device(name: str) -> tuple[dict, str]:
    with _LOCK:
        s = load()
        dev, token = _create_device_in(s, name)
        save(s)
        return dev, token


def verify_token(token: str) -> dict | None:
    """校验设备令牌；服务端判到期（不再只靠浏览器 cookie 的 max-age）。

    旧版本建的设备没有 expires 字段：首次校验时补上期限（续期而不是立即失效，避免集中失联）。
    """
    if not token:
        return None
    h = _hash(token)
    now = time.time()
    with _LOCK:
        s = load()
        for d in s.get("devices", []):
            if d.get("token_hash") and secrets.compare_digest(d["token_hash"], h):
                exp = d.get("expires")
                if exp is None:
                    d["expires"] = now + device_ttl_seconds()
                    save(s)
                elif float(exp) < now:
                    return None
                if now - float(d.get("last_seen") or 0) > 60:
                    d["last_seen"] = now
                    save(s)
                return d
        return None


def list_devices() -> list[dict]:
    with _LOCK:
        return list(load().get("devices", []))


def revoke(device_id: str) -> bool:
    with _LOCK:
        s = load()
        devs = s.get("devices", [])
        left = [d for d in devs if d.get("id") != device_id]
        if len(left) == len(devs):
            return False
        s["devices"] = left
        save(s)
        return True


# ---------------------------------------------------------------- 一次性邀请


def normalize_invite_code(code: str) -> str:
    """短码归一化：大写、去掉分隔符（- _ 空格）。"""
    s = str(code or "").upper()
    return "".join(ch for ch in s if ch.isalnum())


def _invite_ttl(ttl) -> int:
    if ttl is None or ttl == "":
        try:
            env = int(os.environ.get("HERMES_HUB_INVITE_TTL", "") or INVITE_TTL_DEFAULT)
        except Exception:
            env = INVITE_TTL_DEFAULT
        ttl = env
    try:
        v = int(float(ttl))
    except Exception:
        v = INVITE_TTL_DEFAULT
    return max(INVITE_TTL_MIN, min(INVITE_TTL_MAX, v))


def _new_invite_code() -> str:
    return "".join(secrets.choice(INVITE_CODE_ALPHABET) for _ in range(INVITE_CODE_LEN))


def _prune_invites(invites: dict, now: float) -> None:
    dead = [
        k for k, v in invites.items()
        if float(v.get("expires") or 0) + INVITE_KEEP_AFTER_EXPIRY < now
    ]
    for k in dead:
        invites.pop(k, None)


def create_invite(ttl=None, name_hint: str = "", created_by: str = "local") -> dict:
    """新建一次性邀请。返回值里带明文 token/code（只此一次，state 只存 sha256）。"""
    with _LOCK:
        s = load()
        ensure_secret(s)
        invites = s.get("invites")
        if not isinstance(invites, dict):
            invites = {}
        now = time.time()
        _prune_invites(invites, now)
        ttl_s = _invite_ttl(ttl)
        expires = now + ttl_s

        live_codes = {
            v.get("code_hash") for v in invites.values()
            if not v.get("used_at") and float(v.get("expires") or 0) >= now
        }
        code = ""
        for _ in range(32):
            cand = _new_invite_code()
            if _hash(cand) not in live_codes:
                code = cand
                break
        if not code:
            code = _new_invite_code()

        token = secrets.token_urlsafe(INVITE_TOKEN_BYTES)
        iid = "inv_" + secrets.token_hex(8)
        invites[iid] = {
            "id": iid,
            "token_hash": _hash(token),
            "code_hash": _hash(code),
            "created": now,
            "expires": expires,
            "used_at": None,
            "used_by": None,
            "created_by": str(created_by or "local")[:32],
            "name_hint": str(name_hint or "")[:40],
            "attempts": 0,
        }
        s["invites"] = invites
        save(s)
    return {
        "id": iid,
        "token": token,
        "code": code,
        "created": now,
        "expires": expires,
        "ttl": ttl_s,
        "name_hint": str(name_hint or "")[:40],
        "created_by": str(created_by or "local")[:32],
    }


def _invite_public(inv: dict, now: float) -> dict:
    """对外可见字段：绝不带 token_hash / code_hash。"""
    used_at = inv.get("used_at")
    expires = float(inv.get("expires") or 0)
    if used_at:
        status = "used"
    elif expires < now:
        status = "expired"
    else:
        status = "pending"
    return {
        "id": inv.get("id"),
        "created": inv.get("created"),
        "expires": expires,
        "used_at": used_at,
        "used_by": inv.get("used_by"),
        "name_hint": inv.get("name_hint") or "",
        "status": status,
    }


def list_invites() -> list[dict]:
    """邀请列表（新→旧）。只给公开字段，不含 hash/token。"""
    now = time.time()
    with _LOCK:
        invites = load().get("invites") or {}
        rows = [_invite_public(v, now) for v in invites.values() if isinstance(v, dict)]
    rows.sort(key=lambda r: float(r.get("created") or 0), reverse=True)
    return rows


def invite_exists(invite_id: str) -> bool:
    with _LOCK:
        return bool(invite_id) and invite_id in (load().get("invites") or {})


def revoke_invite(invite_id: str) -> bool:
    """撤销（删除）一条邀请；已用/已过期的也能删。"""
    with _LOCK:
        s = load()
        invites = s.get("invites") or {}
        if invite_id not in invites:
            return False
        invites.pop(invite_id, None)
        s["invites"] = invites
        save(s)
        return True


def verify_invite_secret(invite_id: str, token: str | None = None, code: str | None = None) -> bool:
    """校验 token/code 是否属于该邀请（不消费）。用于二维码端点重建邀请链接。"""
    tok = (token or "").strip()
    cd = normalize_invite_code(code or "")
    with _LOCK:
        inv = (load().get("invites") or {}).get(invite_id) or {}
        if not inv:
            return False
        if tok and inv.get("token_hash") and secrets.compare_digest(inv["token_hash"], _hash(tok)):
            return True
        if cd and inv.get("code_hash") and secrets.compare_digest(inv["code_hash"], _hash(cd)):
            return True
    return False


def consume_invite(token: str | None = None, code: str | None = None, name: str | None = None) -> tuple[dict, str]:
    """原子消费一条邀请：定位 → 校验未用/未过期 → 建设备 → 标记 used → 一次 save。

    并发调用同一 token/code 只会成功一次，其余抛 InviteUsed。
    失败抛 InviteInvalid / InviteUsed / InviteExpired（均为 InviteError 子类）。
    """
    tok = (token or "").strip()
    cd = normalize_invite_code(code or "")
    if not tok and not cd:
        raise InviteInvalid("缺少邀请令牌或邀请码")
    with _LOCK:
        s = load()
        invites = s.get("invites")
        if not isinstance(invites, dict) or not invites:
            raise InviteInvalid("邀请无效")

        inv = None
        if tok:
            h = _hash(tok)
            for rec in invites.values():
                if isinstance(rec, dict) and rec.get("token_hash") and secrets.compare_digest(rec["token_hash"], h):
                    inv = rec
                    break
        if inv is None and cd:
            h = _hash(cd)
            for rec in invites.values():
                if isinstance(rec, dict) and rec.get("code_hash") and secrets.compare_digest(rec["code_hash"], h):
                    inv = rec
                    break
        if inv is None:
            raise InviteInvalid("邀请无效")
        # token 命中时若同时给了短码，短码也必须对得上（防止串码）
        if tok and cd and not (inv.get("code_hash") and secrets.compare_digest(inv["code_hash"], _hash(cd))):
            raise InviteInvalid("邀请码与邀请链接不匹配")

        now = time.time()
        if inv.get("used_at"):
            # 记录一次失败尝试（不改变 used 状态），便于审计/风控
            inv["attempts"] = int(inv.get("attempts") or 0) + 1
            save(s)
            raise InviteUsed("邀请已被使用")
        if float(inv.get("expires") or 0) < now:
            inv["attempts"] = int(inv.get("attempts") or 0) + 1
            save(s)
            raise InviteExpired("邀请已过期")

        dev, dev_token = _create_device_in(s, (name or inv.get("name_hint") or "phone"))
        inv["used_at"] = now
        inv["used_by"] = dev["id"]
        save(s)  # 设备 + used 标记同一次落盘：不会出现「设备建了但邀请没消耗」的中间态
        return dev, dev_token


# ---------------------------------------------------------------- 对外地址


def normalize_base(u: str | None) -> str:
    """校验并归一化对外地址（只接受 http/https，去掉尾斜杠）。非法返回空串。"""
    raw = (u or "").strip()
    if not raw:
        return ""
    try:
        p = urlsplit(raw)
    except Exception:
        return ""
    if p.scheme not in ("http", "https") or not p.netloc:
        return ""
    if any(ch.isspace() for ch in raw):
        return ""
    return f"{p.scheme}://{p.netloc}".rstrip("/")


def public_base(
    explicit: str | None = None,
    *,
    observed: str | None = None,
    default: str | None = None,
) -> str:
    """Hub 对外地址：显式参数 > HERMES_HUB_PUBLIC_URL > state.public_url > 最近观察 > 本机默认。"""
    env = os.environ.get("HERMES_HUB_PUBLIC_URL")
    state_url = None
    try:
        state_url = load().get("public_url")
    except Exception:
        state_url = None
    for cand in (explicit, env, state_url, observed, default):
        u = normalize_base(cand if isinstance(cand, str) else "")
        if u:
            return u
    host = os.environ.get("HERMES_HUB_HOST", "127.0.0.1")
    port = os.environ.get("HERMES_HUB_PORT", "9119")
    return f"http://{host}:{port}"


def set_public_url(url: str) -> bool:
    """记住最近观察到的公网地址（可选；只在变化时写 state）。"""
    u = normalize_base(url)
    if not u:
        return False
    with _LOCK:
        s = load()
        if s.get("public_url") == u:
            return False
        s["public_url"] = u
        save(s)
        return True
