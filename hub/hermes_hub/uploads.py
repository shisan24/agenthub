"""Hub 层分块上传会话（大文件断点续传，不改网关）。

为什么在 Hub 做：网关的 ``POST /api/files/upload-stream`` 是一次性 multipart（内部 1MB 分块写盘 +
原子 rename），``POST /api/files/upload`` 是 JSON data URL；两者都不能断点续传，而 Hub 的 HTTP
反代 ``await request.body()`` 会把整包读进内存。这里把大文件拆成会话：

    HERMES_HUB_HOME/uploads/<upload_id>/meta.json   会话元数据（原子写：tmp + os.replace）
    HERMES_HUB_HOME/uploads/<upload_id>/data.part   追加写的数据体（目录内只写这一个文件）

完成时用调用者自己的 Cookie（剥掉 Hub 设备 cookie）把 data.part 以 multipart 字段 ``file``
流式转发给上游 ``/api/files/upload-stream``，由网关做它自己的路径/权限校验与原子落盘。
会话只对创建它的 device_id 可见；upload_id 为 ``up_<12hex>`` 随机值，不接受任何调用方路径。

网关参数名以 hermes_cli/web_routers/files.py 为准（已 read 确认）::

    @router.post("/api/files/upload-stream")
    async def upload_managed_file_stream(request: Request,
                                         file: UploadFile = File(...),
                                         path: str = Form(...),
                                         overwrite: bool = Form(True)):

即 ``path`` / ``overwrite`` 是 **multipart 表单字段**（不是 query），所以这里用
``data={"path": ..., "overwrite": ...}`` + ``files={"file": (...)}`` 发；``profile`` 走 query
（网关 ``web_server._requested_profile_secrets`` 读 ``request.query_params["profile"]``）。

本模块不 import FastAPI，路由在 app.py 里注册；便于单测直接调 store 逻辑。
"""
from __future__ import annotations

import asyncio
import json
import os
import re
import secrets
import shutil
import threading
import time
import unicodedata
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

import httpx

# ---------------------------------------------------------------- 常量 / 默认配置
CHUNK_SIZE = 2 * 1024 * 1024                 # 建议分块 2MB
HARD_MAX_CHUNK = 8 * 1024 * 1024             # 单次 PUT 硬上限（再多也不收）
DEFAULT_MAX_SIZE = 200 * 1024 * 1024         # 单会话默认上限 200MB
DEFAULT_TTL = 24 * 3600.0                    # 会话 24h 过期
DEFAULT_MAX_SESSIONS = 5                     # 单设备并发会话数
DEFAULT_CREATE_LIMIT = 60                    # 单设备 10 分钟最多建多少个会话（防滥用）
DEFAULT_CREATE_WINDOW = 600.0

MIN_CHUNK = 64 * 1024
MAX_NAME_LEN = 200
MAX_PATH_LEN = 1024
MAX_MIME_LEN = 120
MAX_RESPONSE_BYTES = 2 * 1024 * 1024         # 上游 JSON 响应读取上限（防畸形大包）

UPLOAD_ID_RE = re.compile(r"^up_[0-9a-f]{12}$")
META_NAME = "meta.json"
PART_NAME = "data.part"
_META_TMP = "meta.json.tmp"

# 文件名禁用字符：路径分隔 + Windows 非法字符 + 控制字符（含 DEL）
_BAD_NAME_CHARS = set('/\\<>:"|?*')
_BIDI_CONTROLS = set("\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069\u200e\u200f")


def _iso(ts: float) -> str:
    return datetime.fromtimestamp(float(ts), tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _env_int(name: str, default: int) -> int:
    try:
        raw = os.environ.get(name, "")
        return int(raw) if str(raw).strip() else int(default)
    except Exception:
        return int(default)


class UploadError(Exception):
    """带 HTTP 语义的会话错误；路由层把它转成 JSONResponse。"""

    def __init__(self, status: int, error: str, *, detail: str | None = None, extra: dict | None = None):
        super().__init__(error)
        self.status = int(status)
        self.error = error
        self.detail = detail
        self.extra = dict(extra or {})

    def payload(self) -> dict:
        out: dict[str, Any] = {"error": self.error}
        if self.detail:
            out["detail"] = self.detail
        out.update(self.extra)
        return out


# ---------------------------------------------------------------- 校验助手
def validate_name(name: Any) -> str:
    """上传文件名：仅作 multipart filename 用，绝不进路径。basename、无分隔/控制字符。"""
    if not isinstance(name, str):
        raise UploadError(400, "bad_name", detail="name 必须是字符串")
    raw = name
    norm = unicodedata.normalize("NFC", raw)
    if norm != norm.strip():
        raise UploadError(400, "bad_name", detail="文件名首尾不能有空白")
    if not norm or len(norm) > MAX_NAME_LEN:
        raise UploadError(400, "bad_name", detail=f"文件名长度需在 1..{MAX_NAME_LEN}")
    if norm in (".", ".."):
        raise UploadError(400, "bad_name", detail="文件名不能是 . 或 ..")
    for ch in norm:
        if ch in _BAD_NAME_CHARS or ch in _BIDI_CONTROLS:
            raise UploadError(400, "bad_name", detail="文件名含非法字符（路径分隔/控制/保留符号）")
        if ord(ch) < 0x20 or ord(ch) == 0x7F:
            raise UploadError(400, "bad_name", detail="文件名含控制字符")
    if norm.endswith("."):
        raise UploadError(400, "bad_name", detail="文件名不能以 . 结尾")
    # 双保险：basename 必须等于自身，且不能带盘符
    if os.path.basename(norm) != norm or Path(norm).name != norm:
        raise UploadError(400, "bad_name", detail="文件名必须是 basename")
    return norm


def validate_size(size: Any, max_size: int) -> int:
    if isinstance(size, bool) or not isinstance(size, int):
        raise UploadError(400, "bad_size", detail="size 必须是整数（字节）")
    if size < 0:
        raise UploadError(400, "bad_size", detail="size 不能为负")
    if size > max_size:
        raise UploadError(413, "too_large", detail="文件超过单会话上限", extra={"max_size": max_size, "size": size})
    return size


def validate_mime(mime: Any) -> str:
    if mime is None or mime == "":
        return "application/octet-stream"
    if not isinstance(mime, str):
        raise UploadError(400, "bad_mime", detail="mime 必须是字符串")
    m = mime.strip()
    if not m:
        return "application/octet-stream"
    if len(m) > MAX_MIME_LEN or any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in m):
        raise UploadError(400, "bad_mime", detail="mime 非法")
    return m


def validate_target_path(path: Any) -> str:
    """网关目标路径：只做穿越/控制字符/长度校验；真正的落盘权限由网关判断。"""
    if path is None:
        raise UploadError(400, "path_required", detail="complete 需要 path（网关 /api/files 的目标路径）")
    if not isinstance(path, str):
        raise UploadError(400, "bad_path", detail="path 必须是字符串")
    p = path.strip()
    if not p:
        raise UploadError(400, "path_required", detail="complete 需要 path（网关 /api/files 的目标路径）")
    if len(p) > MAX_PATH_LEN:
        raise UploadError(400, "bad_path", detail="path 过长")
    if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in p):
        raise UploadError(400, "bad_path", detail="path 含控制字符")
    if p.lower().startswith("file:"):
        raise UploadError(400, "bad_path", detail="path 不支持 file: URL")
    parts = re.split(r"[\\/]+", p)
    if ".." in parts:
        raise UploadError(400, "bad_path", detail="path 不能包含 ..")
    return p


def validate_offset(offset: Any) -> int:
    if isinstance(offset, bool) or not isinstance(offset, int):
        raise UploadError(400, "bad_offset", detail="offset 必须是整数")
    if offset < 0:
        raise UploadError(400, "bad_offset", detail="offset 不能为负")
    return offset


# ---------------------------------------------------------------- 会话存储
class UploadStore:
    """文件系统上的分块上传会话存储（单进程，asyncio 锁串行化同一会话的写与完成）。"""

    def __init__(
        self,
        home: str | Callable[[], str],
        *,
        max_size: int | None = None,
        chunk_size: int | None = None,
        max_chunk: int | None = None,
        ttl: float | None = None,
        max_sessions: int | None = None,
    ):
        self._home: Callable[[], str] = home if callable(home) else (lambda: str(home))
        cs = int(chunk_size if chunk_size is not None else _env_int("HERMES_HUB_UPLOAD_CHUNK_SIZE", CHUNK_SIZE))
        cs = max(MIN_CHUNK, min(cs, HARD_MAX_CHUNK))
        self.chunk_size = cs
        mc = int(max_chunk if max_chunk is not None else _env_int("HERMES_HUB_UPLOAD_MAX_CHUNK", min(cs * 2, HARD_MAX_CHUNK)))
        self.max_chunk = max(cs, min(mc, HARD_MAX_CHUNK))
        self.max_size = max(1, int(max_size if max_size is not None else _env_int("HERMES_HUB_UPLOAD_MAX_SIZE", DEFAULT_MAX_SIZE)))
        self.ttl = float(ttl if ttl is not None else _env_int("HERMES_HUB_UPLOAD_TTL", int(DEFAULT_TTL)))
        self.ttl = max(60.0, self.ttl)
        self.max_sessions = max(1, int(max_sessions if max_sessions is not None else _env_int("HERMES_HUB_UPLOAD_MAX_SESSIONS", DEFAULT_MAX_SESSIONS)))
        self._locks: dict[str, asyncio.Lock] = {}
        self._locks_guard = threading.Lock()

    # ---- 目录 ----
    @property
    def root(self) -> Path:
        override = (os.environ.get("HERMES_HUB_UPLOAD_DIR") or "").strip()
        if override:
            return Path(os.path.abspath(override))
        return Path(os.path.abspath(self._home())) / "uploads"

    def _root_real(self) -> str:
        try:
            return os.path.realpath(self.root)
        except OSError:
            return str(self.root)

    def session_lock(self, upload_id: str) -> asyncio.Lock:
        key = upload_id if UPLOAD_ID_RE.fullmatch(upload_id or "") else "?invalid"
        with self._locks_guard:
            lk = self._locks.get(key)
            if lk is None:
                if len(self._locks) > 256:
                    # 偶发清理：只丢没用着的
                    for k in [k for k, v in list(self._locks.items()) if not v.locked() and k != key]:
                        self._locks.pop(k, None)
                lk = self._locks[key] = asyncio.Lock()
            return lk

    # ---- meta 读写（原子） ----
    def _meta_path(self, d: Path) -> Path:
        return d / META_NAME

    def _part_path(self, d: Path) -> Path:
        return d / PART_NAME

    def _read_meta(self, d: Path) -> dict | None:
        try:
            with open(self._meta_path(d), "r", encoding="utf-8") as fh:
                meta = json.load(fh)
        except (OSError, ValueError, UnicodeDecodeError):
            return None
        if not isinstance(meta, dict):
            return None
        if not isinstance(meta.get("id"), str) or not isinstance(meta.get("name"), str):
            return None
        return meta

    def _write_meta(self, d: Path, meta: dict) -> None:
        tmp = d / _META_TMP
        data = json.dumps(meta, ensure_ascii=False, separators=(",", ":"))
        with open(tmp, "w", encoding="utf-8") as fh:
            fh.write(data)
            fh.flush()
            try:
                os.fsync(fh.fileno())
            except OSError:
                pass
        os.replace(tmp, self._meta_path(d))

    def part_path(self, d: Path) -> Path:
        """会话数据文件路径（只允许 uploads 根下的会话目录）。"""
        return self._part_path(d)

    def _part_size(self, d: Path) -> int:
        try:
            return os.path.getsize(self._part_path(d))
        except OSError:
            return 0

    # ---- 过期 ----
    def _expired(self, meta: dict, now: float) -> bool:
        try:
            exp = float(meta.get("expires") or 0)
        except (TypeError, ValueError):
            exp = 0.0
        if exp <= 0:
            try:
                exp = float(meta.get("created") or 0) + self.ttl
            except (TypeError, ValueError):
                exp = 0.0
        return exp <= now

    def cleanup_expired(self, now: float | None = None) -> int:
        """懒清理：删掉过期会话目录（以及无 meta 的孤儿子目录 / 残留 tmp 文件）。返回删除数。"""
        now = time.time() if now is None else float(now)
        root = self.root
        if not root.is_dir():
            return 0
        try:
            entries = list(root.iterdir())
        except OSError:
            return 0
        removed = 0
        for d in entries:
            try:
                if d.is_symlink():
                    continue
                if d.is_file():
                    if now - d.stat().st_mtime > 3600:
                        d.unlink(missing_ok=True)
                        removed += 1
                    continue
                if not d.is_dir():
                    continue
                valid_id = bool(UPLOAD_ID_RE.fullmatch(d.name))
                meta = self._read_meta(d) if valid_id else None
                if meta is None:
                    age = now - d.stat().st_mtime
                    if age > (self.ttl if valid_id else 3600.0):
                        shutil.rmtree(d, ignore_errors=True)
                        removed += 1
                    continue
                if self._expired(meta, now):
                    shutil.rmtree(d, ignore_errors=True)
                    removed += 1
            except OSError:
                continue
        return removed

    def _active_for(self, device_id: str, now: float) -> int:
        """该设备未过期的会话数（顺带清理过期目录）。"""
        self.cleanup_expired(now)
        root = self.root
        if not root.is_dir():
            return 0
        n = 0
        try:
            entries = list(root.iterdir())
        except OSError:
            return 0
        for d in entries:
            try:
                if not d.is_dir() or d.is_symlink() or not UPLOAD_ID_RE.fullmatch(d.name):
                    continue
                meta = self._read_meta(d)
                if meta and meta.get("created_by") == device_id and not self._expired(meta, now):
                    n += 1
            except OSError:
                continue
        return n

    # ---- 加载 + 归属 + 对账 ----
    def _load(self, upload_id: Any, device_id: str, now: float | None = None) -> tuple[Path, dict]:
        """取会话目录与 meta：id 形状校验 → 目录存在 → 归属（非本设备一律 404）→ 过期。"""
        if not isinstance(upload_id, str) or not UPLOAD_ID_RE.fullmatch(upload_id):
            raise UploadError(404, "not_found", detail="上传会话不存在")
        root = self.root
        d = root / upload_id
        try:
            if d.is_symlink() or not d.is_dir():
                raise UploadError(404, "not_found", detail="上传会话不存在")
            if os.path.realpath(d.parent) != self._root_real():
                raise UploadError(404, "not_found", detail="上传会话不存在")
        except OSError:
            raise UploadError(404, "not_found", detail="上传会话不存在")
        meta = self._read_meta(d)
        if meta is None or meta.get("id") != upload_id:
            raise UploadError(404, "not_found", detail="上传会话不存在")
        if not device_id or meta.get("created_by") != device_id:
            # 别的设备的会话：404，不暴露存在
            raise UploadError(404, "not_found", detail="上传会话不存在")
        now = time.time() if now is None else float(now)
        if self._expired(meta, now):
            shutil.rmtree(d, ignore_errors=True)
            raise UploadError(410, "upload_expired", detail="上传会话已过期，请重新创建")
        return d, meta

    def _reconcile(self, d: Path, meta: dict) -> dict:
        """data.part 的真实大小是 received 的真值；meta 不一致时以磁盘为准并修复 meta。"""
        try:
            size = int(meta.get("size") or 0)
        except (TypeError, ValueError):
            size = 0
        actual = self._part_size(d)
        if actual > size:
            # 不该发生（写前已按 size 限长）：截回声明的总长
            try:
                with open(self._part_path(d), "r+b") as fh:
                    fh.truncate(size)
            except OSError:
                pass
            actual = size
        if int(meta.get("received") or 0) != actual:
            meta = dict(meta)
            meta["received"] = actual
            try:
                self._write_meta(d, meta)
            except OSError:
                pass
        return meta

    # ---- 创建 ----
    def create(self, *, name: Any, size: Any, mime: Any = None, device_id: str, now: float | None = None) -> dict:
        if not device_id:
            raise UploadError(401, "device_unpaired")
        name = validate_name(name)
        size = validate_size(size, self.max_size)
        mime = validate_mime(mime)
        now = time.time() if now is None else float(now)
        active = self._active_for(device_id, now)
        if active >= self.max_sessions:
            raise UploadError(
                429, "too_many_sessions",
                detail=f"同时进行的上传会话不能超过 {self.max_sessions} 个",
                extra={"max_sessions": self.max_sessions, "active": active},
            )
        root = self.root
        try:
            root.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            raise UploadError(500, "storage_error", detail=f"无法创建上传目录: {exc}")
        d = None
        uid = ""
        for _ in range(16):
            cand = "up_" + secrets.token_hex(6)
            try:
                os.mkdir(root / cand)
                d, uid = root / cand, cand
                break
            except FileExistsError:
                continue
            except OSError as exc:
                raise UploadError(500, "storage_error", detail=f"无法创建上传目录: {exc}")
        if d is None:
            raise UploadError(500, "storage_error", detail="无法分配 upload_id")
        meta = {
            "id": uid, "name": name, "size": size, "mime": mime,
            "created": now, "received": 0, "expires": now + self.ttl,
            "created_by": device_id,
        }
        try:
            with open(self._part_path(d), "wb"):
                pass
            self._write_meta(d, meta)
        except OSError as exc:
            shutil.rmtree(d, ignore_errors=True)
            raise UploadError(500, "storage_error", detail=f"无法初始化上传会话: {exc}")
        return {
            "ok": True,
            "upload_id": uid,
            "chunk_size": self.chunk_size,
            "received": 0,
            "max_size": self.max_size,
            "size": size,
            "name": name,
            "mime": mime,
            "expires": meta["expires"],
            "expires_at": _iso(meta["expires"]),
            "max_chunk": self.max_chunk,
        }

    # ---- 查询 ----
    def status(self, upload_id: str, device_id: str, now: float | None = None) -> dict:
        d, meta = self._load(upload_id, device_id, now)
        meta = self._reconcile(d, meta)
        received = int(meta.get("received") or 0)
        size = int(meta.get("size") or 0)
        return {
            "upload_id": upload_id,
            "name": meta.get("name"),
            "size": size,
            "received": received,
            "complete": received >= size,
            "chunk_size": self.chunk_size,
            "max_chunk": self.max_chunk,
            "expires": meta.get("expires"),
            "expires_at": _iso(float(meta.get("expires") or 0)),
        }

    # ---- 追加一块 ----
    async def append_chunk(
        self,
        upload_id: str,
        device_id: str,
        offset: int,
        stream,
        *,
        content_length: int | None = None,
        now: float | None = None,
    ) -> dict:
        """把请求体原始字节追加到 data.part。

        - offset 必须严格等于当前 received（否则 409 offset_mismatch + received）；
        - 单块 1..max_chunk 字节（max_chunk 默认 chunk_size*2，硬上限 8MB）；
        - 追加后不得超 total size；任何中途失败都把文件截回原 received，meta 不动。
        """
        offset = validate_offset(offset)
        if content_length is not None and content_length <= 0:
            raise UploadError(400, "empty_chunk", detail="分块不能是 0 字节")
        if content_length is not None and content_length > self.max_chunk:
            raise UploadError(413, "chunk_too_large", detail="单块超过上限", extra={"max_chunk": self.max_chunk, "got": content_length})
        async with self.session_lock(upload_id):
            d, meta = self._load(upload_id, device_id, now)
            meta = self._reconcile(d, meta)
            received = int(meta.get("received") or 0)
            size = int(meta.get("size") or 0)
            if offset != received:
                raise UploadError(409, "offset_mismatch", detail="offset 与已收字节数不一致", extra={"received": received, "size": size})
            if received >= size:
                raise UploadError(409, "already_complete", detail="已收满，可直接 complete", extra={"received": received, "size": size})
            room = size - received
            limit = min(self.max_chunk, room)
            if content_length is not None and content_length > room:
                raise UploadError(413, "size_exceeded", detail="分块超过会话声明总大小", extra={"size": size, "received": received, "room": room})
            part = self._part_path(d)
            total = 0
            try:
                fh = open(part, "r+b")
            except OSError as exc:
                raise UploadError(500, "storage_error", detail=f"打不开数据文件: {exc}")
            try:
                fh.seek(received)
                fh.truncate(received)
                async for piece in stream:
                    if not piece:
                        continue
                    total += len(piece)
                    if total > limit:
                        raise UploadError(
                            413, "size_exceeded", detail="分块超过允许长度",
                            extra={"size": size, "received": received, "max_chunk": limit},
                        )
                    await asyncio.to_thread(fh.write, piece)
                if total <= 0:
                    raise UploadError(400, "empty_chunk", detail="分块不能是 0 字节")
                fh.flush()
                try:
                    await asyncio.to_thread(os.fsync, fh.fileno())
                except OSError:
                    pass
            except UploadError:
                try:
                    fh.truncate(received)
                    fh.flush()
                except OSError:
                    pass
                raise
            except asyncio.CancelledError:
                try:
                    fh.truncate(received)
                    fh.flush()
                except OSError:
                    pass
                raise
            except Exception:
                try:
                    fh.truncate(received)
                    fh.flush()
                except OSError:
                    pass
                raise
            finally:
                try:
                    fh.close()
                except OSError:
                    pass
            new_received = received + total
            meta = dict(meta)
            meta["received"] = new_received
            meta["updated"] = time.time() if now is None else float(now)
            try:
                self._write_meta(d, meta)
            except OSError as exc:
                try:
                    with open(part, "r+b") as fh2:
                        fh2.truncate(received)
                except OSError:
                    pass
                raise UploadError(500, "storage_error", detail=f"写 meta 失败: {exc}")
            return {"ok": True, "received": new_received, "size": size, "complete": new_received >= size}

    # ---- 取消 ----
    def delete(self, upload_id: str, device_id: str, now: float | None = None) -> dict:
        try:
            d, _meta = self._load(upload_id, device_id, now)
        except UploadError as exc:
            if exc.status == 410:
                # 已过期：_load 已把目录删掉，取消视作成功（幂等）
                return {"ok": True, "upload_id": upload_id, "deleted": False, "expired": True}
            raise
        try:
            shutil.rmtree(d)
        except OSError:
            shutil.rmtree(d, ignore_errors=True)
        return {"ok": True, "upload_id": upload_id, "deleted": True}

    # ---- 完成：取可转发状态 ----
    def ready_for_complete(self, upload_id: str, device_id: str, now: float | None = None) -> tuple[Path, dict]:
        """complete 前置校验：会话有效且 received == size，否则 409 incomplete。"""
        d, meta = self._load(upload_id, device_id, now)
        meta = self._reconcile(d, meta)
        received = int(meta.get("received") or 0)
        size = int(meta.get("size") or 0)
        if received != size:
            raise UploadError(
                409, "incomplete", detail="还没收完，不能完成",
                extra={"received": received, "size": size},
            )
        return d, meta

    def purge(self, d: Path) -> bool:
        """删会话目录（完成成功后调用）。只删 uploads 根下的目录。"""
        try:
            if d.is_symlink():
                return False
            if os.path.realpath(d.parent) != self._root_real():
                return False
            shutil.rmtree(d, ignore_errors=True)
            return not d.exists()
        except OSError:
            return False


async def forward_complete(
    *,
    client: httpx.AsyncClient,
    upstream_base: str,
    netloc: str,
    origin: str,
    part_path: Path,
    name: str,
    mime: str,
    target_path: str,
    profile: str | None = None,
    cookie_header: str = "",
    overwrite: bool = True,
    user_agent: str | None = None,
    extra_headers: dict | None = None,
) -> tuple[int, bytes, str]:
    """把 data.part 以 multipart ``file`` 流式转发到上游 /api/files/upload-stream。

    用调用者自己的（已剥掉 Hub 设备 cookie 的）Cookie 转发；httpx 的 MultipartStream 从磁盘
    文件对象按块读，不会把整包读进内存（文件句柄在发送期间保持打开，响应读完再关）。
    返回 (status_code, body_bytes, content_type)。
    """
    url = f"{upstream_base.rstrip('/')}/api/files/upload-stream"
    headers: dict[str, str] = {"Host": netloc, "Accept": "application/json", "Origin": origin}
    if cookie_header:
        headers["Cookie"] = cookie_header
    if user_agent:
        headers["User-Agent"] = user_agent
    if extra_headers:
        headers.update({k: v for k, v in extra_headers.items() if v is not None})
    params = {"profile": profile} if profile else None
    data = {"path": target_path, "overwrite": "true" if overwrite else "false"}
    fh = open(part_path, "rb")
    try:
        req = client.build_request(
            "POST", url,
            headers=headers,
            params=params,
            data=data,
            files={"file": (name, fh, mime or "application/octet-stream")},
        )
        resp = await client.send(req, stream=True)
        try:
            chunks: list[bytes] = []
            total = 0
            async for piece in resp.aiter_bytes():
                if not piece:
                    continue
                total += len(piece)
                if total > MAX_RESPONSE_BYTES:
                    break
                chunks.append(piece)
            body = b"".join(chunks)
            ctype = resp.headers.get("content-type") or "application/json"
            return resp.status_code, body, ctype
        finally:
            try:
                await resp.aclose()
            except Exception:
                pass
    finally:
        try:
            fh.close()
        except OSError:
            pass
