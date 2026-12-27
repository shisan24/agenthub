"""二维码（纯 SVG，无浏览器、无外部 CDN）。

对外只有一个函数：qr_svg(url) -> bytes | None。
qrcode 库不可用（没装/导入失败/生成异常）时返回 None，由调用方决定降级方式
（例如只给 URL，或返回 503 JSON）。
"""
from __future__ import annotations

import io
import re


def qr_svg(url: str) -> bytes | None:
    """把 url 编成 SVG 二维码（UTF-8 字节串）；不可用时返回 None。"""
    if not url:
        return None
    try:
        import qrcode
        from qrcode.image.svg import SvgPathImage
    except Exception:
        return None
    try:
        img = qrcode.make(url, image_factory=SvgPathImage, border=2)
        buf = io.BytesIO()
        img.save(buf)
        raw = buf.getvalue().decode("utf-8")
    except Exception:
        return None
    return _responsive(raw).encode("utf-8")


def _responsive(svg: str) -> str:
    """去掉固定的 mm 尺寸改自适应（保留 viewBox），方便内嵌/缩放。"""
    out = re.sub(r'\swidth="[^"]*"', ' width="100%"', svg, count=1)
    out = re.sub(r'\sheight="[^"]*"', ' height="100%"', out, count=1)
    if "preserveAspectRatio" not in out:
        out = out.replace("<svg ", '<svg preserveAspectRatio="xMidYMid meet" ', 1)
    return out
