"""命令行入口：python -m hermes_hub serve|pair|invite"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time

from . import __version__, store


def _print_banner(host: str, port: int, upstream: str, code: str, exp: float) -> None:
    left = max(0, int(exp - time.time()))
    print(f"hermes-hub v{__version__}", flush=True)
    print(f"  listen   : http://{host}:{port}", flush=True)
    print(f"  upstream : {upstream}", flush=True)
    print(f"  pair code: {code}  (valid {left // 60} min)", flush=True)
    print(f"  state    : {store.state_path()}", flush=True)


def _cmd_invite(a) -> int:
    """生成一次性邀请链接（+ 可选二维码 SVG）。token 只在这一次输出里出现。"""
    base = store.public_base(explicit=a.base)
    inv = store.create_invite(ttl=a.ttl, name_hint=a.name_hint or "", created_by="cli")
    token, code = inv["token"], inv["code"]
    url = f"{base}/hub/login#invite={token}"
    code_url = f"{base}/hub/login#invite={code}"

    svg_path = None
    if a.qr_svg:
        from . import qr as qr_mod

        svg = qr_mod.qr_svg(url)
        if svg is None:
            print("warning: 没装 qrcode 库，无法生成二维码（请用上面的链接或短码）", file=sys.stderr)
        else:
            data = svg.encode("utf-8") if isinstance(svg, str) else svg
            with open(a.qr_svg, "wb") as f:
                f.write(data)
            svg_path = os.path.abspath(a.qr_svg)

    out = {
        "ok": True,
        "id": inv["id"],
        "url": url,
        "token": token,
        "code": code,
        "code_url": code_url,
        "expires_in": inv["ttl"],
        "expires": inv["expires"],
        "name_hint": inv["name_hint"],
        "base": base,
        "qr_svg": svg_path,
        "local_only": True,
    }
    if a.json:
        print(json.dumps(out, ensure_ascii=False))
        return 0

    left = max(0, int(inv["expires"] - time.time()))
    code_dashed = f"{code[:4]}-{code[4:]}"
    print(f"invite id : {inv['id']}")
    print(f"url       : {url}")
    print(f"短码      : {code}  （也可输入 {code_dashed}）")
    print(f"有效期    : {left // 60} 分 {left % 60} 秒（{inv['ttl']}s，一次性，只能配对一台设备）")
    if svg_path:
        print(f"二维码    : {svg_path}")
    print(f"state     : {store.state_path()}")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="hermes-hub")
    sub = ap.add_subparsers(dest="cmd")

    s = sub.add_parser("serve", help="启动 Hub")
    s.add_argument("--host", default=os.environ.get("HERMES_HUB_HOST", "127.0.0.1"))
    s.add_argument("--port", type=int, default=int(os.environ.get("HERMES_HUB_PORT", "9119")))
    s.add_argument("--upstream", default=os.environ.get("HERMES_HUB_UPSTREAM", "http://127.0.0.1:9120"))

    p = sub.add_parser("pair", help="显示/重发配对码")
    p.add_argument("--new", action="store_true", help="强制换新码")

    inv = sub.add_parser("invite", help="生成一次性邀请（链接/短码/二维码）")
    inv.add_argument("--ttl", type=int, default=None, help="有效期秒数（120-600，默认 300）")
    inv.add_argument("--base", default=None, help="对外地址，覆盖 HERMES_HUB_PUBLIC_URL / state.public_url")
    inv.add_argument("--name-hint", default="", help="设备名提示（写进 state，方便辨认）")
    inv.add_argument("--json", action="store_true", help="输出机器可读 JSON")
    inv.add_argument("--qr-svg", default=None, metavar="PATH", help="把登录二维码写成 SVG 文件")

    a = ap.parse_args(argv)
    if a.cmd == "pair":
        code, exp = store.ensure_pair(force_new=a.new)
        print(f"pair code: {code}  (valid {max(0, int(exp - time.time())) // 60} min)")
        return 0
    if a.cmd == "invite":
        return _cmd_invite(a)
    if a.cmd == "serve":
        code, exp = store.ensure_pair(force_new=False)
        _print_banner(a.host, a.port, a.upstream, code, exp)
        import uvicorn
        from .app import create_app

        uvicorn.run(create_app(a.upstream), host=a.host, port=a.port, log_level="warning")
        return 0

    ap.print_help()
    return 2


if __name__ == "__main__":
    sys.exit(main())
