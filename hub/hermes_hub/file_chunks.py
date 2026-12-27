"""分块读（``GET /hub/files/read-chunk``）的纯逻辑：参数校验 + Range 转发 + 分块语义。

上游用调用者自己的 Cookie（已剥掉 Hub 设备 cookie）请求网关 ``GET /api/files/download``，
带 ``Range: bytes=<offset>-<offset+limit-1>``（网关的 FileResponse 支持 Range）：

- ``206`` + ``Content-Range: bytes start-end/total``：只回请求的窗口；
- ``200``：上游忽略了 Range（或文件很小）——整个文件从头开始，这里边流式跳过 offset 字节
  再截取最多 limit 字节，绝不把整个文件读进内存；
- ``416`` + ``Content-Range: bytes */total``：offset 已到/越过文件尾 → 当作 EOF（空块，eof=true）。

网关 ``/api/files/download`` 的处理函数只声明 ``path`` 一个 query 参数；``profile`` 与上传
（``/api/files/upload-stream``）同一约定走 query，由网关 ``web_server._requested_profile_secrets``
中间件读取（best-effort，未知名字不报错）。
"""
from __future__ import annotations

import base64
import json
import re
from typing import Any

import httpx

DEFAULT_LIMIT = 131072          # 128 KiB
MIN_LIMIT = 1
MAX_LIMIT = 524288              # 512 KiB
MAX_PATH_LEN = 4096
# 上游忽略 Range 返回 200 整文件时，最多允许流式跳过这么多字节（网关 download 本身 100MB 上限）
MAX_SKIP_BYTES = 128 * 1024 * 1024
ERROR_BODY_MAX = 8192           # 上游错误体最多读这么多字节（只用于抽 detail）

PROFILE_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
_OFFSET_RE = re.compile(r"^[0-9]{1,18}$")
_LIMIT_RE = re.compile(r"^[0-9]{1,18}$")
_RANGE_RE = re.compile(r"^bytes\s+(\d+)-(\d+)/(\d+|\*)$", re.IGNORECASE)
_UNSAT_RE = re.compile(r"^bytes\s+\*/(\d+|\*)$", re.IGNORECASE)


class ChunkError(Exception):
    """带 HTTP 语义的分块读错误；路由层把它转成 JSONResponse。"""

    def __init__(self, status: int, error: str, *, detail: str | None = None, extra: dict | None = None):
        super().__init__(error)
        self.status = int(status)
        self.error = error
        self.detail = detail
        self.extra = dict(extra or {})

    def payload(self) -> dict:
        out: dict[str, Any] = {"ok": False, "error": self.error}
        if self.detail:
            out["detail"] = self.detail
        out.update(self.extra)
        return out


# ---------------------------------------------------------------- 参数校验
def validate_path(path: Any) -> str:
    """目标路径：只做类型/空值/控制字符/长度校验；绝对/相对与穿越规则交给网关（同 /api/files/read）。"""
    if path is None:
        raise ChunkError(400, "path_required", detail="缺少 path 查询参数（网关 /api/files 的读取路径）")
    if not isinstance(path, str):
        raise ChunkError(400, "bad_path", detail="path 必须是字符串")
    if not path.strip():
        raise ChunkError(400, "path_required", detail="缺少 path 查询参数（网关 /api/files 的读取路径）")
    if len(path) > MAX_PATH_LEN:
        raise ChunkError(400, "bad_path", detail="path 过长")
    if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in path):
        raise ChunkError(400, "bad_path", detail="path 含控制字符（NUL/换行/DEL 等）")
    return path


def validate_offset(raw: Any) -> int:
    if raw is None:
        return 0
    if isinstance(raw, bool):
        raise ChunkError(400, "bad_offset", detail="offset 必须是非负整数")
    if isinstance(raw, int):
        if raw < 0:
            raise ChunkError(400, "bad_offset", detail="offset 不能为负")
        return raw
    if not isinstance(raw, str):
        raise ChunkError(400, "bad_offset", detail="offset 必须是非负整数")
    s = raw.strip()
    if not s:
        return 0
    if not _OFFSET_RE.fullmatch(s):
        raise ChunkError(400, "bad_offset", detail="offset 必须是非负整数")
    return int(s)


def validate_limit(raw: Any) -> int:
    if raw is None:
        return DEFAULT_LIMIT
    if isinstance(raw, bool):
        raise ChunkError(400, "bad_limit", detail=f"limit 需在 {MIN_LIMIT}..{MAX_LIMIT}")
    if isinstance(raw, int):
        limit = raw
    elif isinstance(raw, str):
        s = raw.strip()
        if not s:
            return DEFAULT_LIMIT
        if not _LIMIT_RE.fullmatch(s):
            raise ChunkError(400, "bad_limit", detail=f"limit 需在 {MIN_LIMIT}..{MAX_LIMIT} 的整数")
        limit = int(s)
    else:
        raise ChunkError(400, "bad_limit", detail=f"limit 需在 {MIN_LIMIT}..{MAX_LIMIT} 的整数")
    if limit < MIN_LIMIT or limit > MAX_LIMIT:
        raise ChunkError(400, "bad_limit", detail=f"limit 需在 {MIN_LIMIT}..{MAX_LIMIT}（收到 {limit}）")
    return limit


def validate_profile(raw: Any) -> str | None:
    if raw is None:
        return None
    if not isinstance(raw, str):
        raise ChunkError(400, "bad_profile", detail="profile 参数非法")
    s = raw.strip()
    if not s:
        return None
    if not PROFILE_RE.fullmatch(s):
        raise ChunkError(400, "bad_profile", detail="profile 参数非法")
    return s


# ---------------------------------------------------------------- 上游头解析
def parse_content_range(value: str | None) -> tuple[int | None, int | None, int | None]:
    """解析 ``Content-Range``：返回 (start, end, total)，未知/非法为 None。"""
    if not value:
        return None, None, None
    text = value.strip()
    m = _RANGE_RE.fullmatch(text)
    if m:
        total = None if m.group(3) == "*" else int(m.group(3))
        return int(m.group(1)), int(m.group(2)), total
    m = _UNSAT_RE.fullmatch(text)
    if m:
        total = None if m.group(1) == "*" else int(m.group(1))
        return None, None, total
    return None, None, None


def _content_length(value: str | None) -> int | None:
    if not value:
        return None
    s = value.strip()
    if not s or not s.isdigit():
        return None
    return int(s)


def _upstream_detail(body: bytes, content_type: str) -> str:
    """从上游错误响应里抽可读 detail：JSON 优先（detail/error/message），否则剪短后的纯文本。"""
    text = ""
    ctype = (content_type or "").lower()
    if body and ("json" in ctype or body.lstrip()[:1] in (b"{", b"[")):
        try:
            data = json.loads(body.decode("utf-8", errors="replace"))
        except Exception:
            data = None
        if isinstance(data, dict):
            for key in ("detail", "error", "message"):
                val = data.get(key)
                if isinstance(val, str) and val.strip():
                    text = val.strip()
                    break
                if isinstance(val, dict):
                    sub = val.get("detail") or val.get("message")
                    if isinstance(sub, str) and sub.strip():
                        text = sub.strip()
                        break
        elif isinstance(data, str) and data.strip():
            text = data.strip()
    if not text and body:
        text = body.decode("utf-8", errors="replace")
        if text.lstrip().startswith("<"):
            text = re.sub(r"<[^>]+>", " ", text)
        text = re.sub(r"\s+", " ", text).strip()
    return text[:300]


# ---------------------------------------------------------------- 转发 + 读取
async def _read_capped(resp: httpx.Response, max_bytes: int) -> bytes:
    out = bytearray()
    async for piece in resp.aiter_bytes():
        if not piece:
            continue
        out += piece[: max_bytes - len(out)]
        if len(out) >= max_bytes:
            break
    return bytes(out)


async def fetch_chunk(
    *,
    client: httpx.AsyncClient,
    upstream_base: str,
    netloc: str,
    origin: str,
    path: str,
    offset: int,
    limit: int,
    profile: str | None = None,
    cookie_header: str = "",
    user_agent: str | None = None,
) -> dict:
    """向上游 ``/api/files/download`` 要 ``Range: bytes=<offset>-<offset+limit-1>`` 并算分块语义。

    返回 ``{ok, offset, data_b64, next_offset, eof, total_size, content_type}``；上游 4xx/5xx
    抛 ``ChunkError``（status 透传），上游不可达/重定向也转成 ChunkError。
    """
    url = f"{upstream_base.rstrip('/')}/api/files/download"
    params: dict[str, str] = {"path": path}
    if profile:
        params["profile"] = profile
    headers: dict[str, str] = {
        "Host": netloc,
        "Origin": origin,
        "Accept": "*/*",
        "Accept-Encoding": "identity",
        "Range": f"bytes={offset}-{offset + limit - 1}",
    }
    if cookie_header:
        headers["Cookie"] = cookie_header
    if user_agent:
        headers["User-Agent"] = user_agent

    req = client.build_request("GET", url, headers=headers, params=params)
    resp = await client.send(req, stream=True)
    try:
        status = resp.status_code
        ctype_raw = (resp.headers.get("content-type") or "").strip()
        ctype_base = ctype_raw.split(";")[0].strip().lower()

        # 416：offset 已到/越过文件尾 → 语义化的 EOF
        if status == 416:
            _start, _end, total = parse_content_range(resp.headers.get("content-range"))
            return {
                "ok": True, "offset": offset, "data_b64": "",
                "next_offset": offset, "eof": True, "total_size": total,
                "content_type": None,
            }

        if status not in (200, 206):
            if status in (301, 302, 303, 307, 308):
                raise ChunkError(
                    401, "upstream_redirect",
                    detail="上游要求登录（网关返回重定向），请先在 Hub 登录页登录",
                    extra={"upstream_status": status},
                )
            body = await _read_capped(resp, ERROR_BODY_MAX)
            detail = _upstream_detail(body, ctype_raw)
            code = status if 400 <= status <= 599 else 502
            raise ChunkError(
                code, "upstream_error",
                detail=detail or f"上游返回 HTTP {status}",
                extra={"upstream_status": status},
            )

        range_start = range_end = range_total = None
        if status == 206:
            range_start, range_end, range_total = parse_content_range(resp.headers.get("content-range"))
            if range_start is not None and range_start > offset:
                raise ChunkError(
                    502, "upstream_range_mismatch",
                    detail=f"上游返回的区间起点 {range_start} 大于请求的 offset {offset}",
                )
        body_start = range_start if (status == 206 and range_start is not None) else 0
        skip = offset - body_start if offset > body_start else 0
        if skip > MAX_SKIP_BYTES:
            raise ChunkError(
                502, "range_not_supported",
                detail="上游未按 Range 返回（200 整文件）且需跳过的偏移过大，已拒绝整包读取",
            )

        want = limit + 1            # 多收 1 字节用来判断“后面还有”
        collected = bytearray()
        pulled = 0                  # 从响应体读出的总字节（含跳过的）
        stream_ended = False
        async for piece in resp.aiter_bytes():
            # 用了 aiter_bytes（不是 aiter_raw）：请求已带 Accept-Encoding: identity，不会解压；
            # 且 MockTransport/已缓存的 Response 上 aiter_raw 会抛 StreamConsumed。
            if not piece:
                continue
            pulled += len(piece)
            buf = piece
            if skip:
                if len(buf) <= skip:
                    skip -= len(buf)
                    continue
                buf = buf[skip:]
                skip = 0
            room = want - len(collected)
            if room > 0:
                collected += buf[:room]
            if len(collected) >= want:
                break
        else:
            stream_ended = True

        data = bytes(collected[:limit])
        has_more = len(collected) > limit
        next_offset = offset + len(data)

        if status == 206:
            total = range_total
            if range_total is not None:
                eof = next_offset >= range_total
            elif range_end is not None:
                eof = next_offset >= range_end + 1
            else:
                eof = (not has_more) and stream_ended
        else:  # 200：上游给的是整文件（或文件很小），按 offset 截取
            if stream_ended:
                total = pulled
            else:
                total = _content_length(resp.headers.get("content-length"))
            eof = (not has_more) and stream_ended
            if total is not None and not has_more and next_offset >= total:
                eof = True
        if not data and not has_more:
            eof = True

        return {
            "ok": True,
            "offset": offset,
            "data_b64": base64.b64encode(data).decode("ascii"),
            "next_offset": next_offset,
            "eof": bool(eof),
            "total_size": total,
            "content_type": ctype_raw or "application/octet-stream",
        }
    finally:
        try:
            await resp.aclose()
        except Exception:
            pass
