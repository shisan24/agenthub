"""FastAPI 应用：/hub/* 自有端点 + 其余全部反向代理到本机 Hermes webapp（HTTP + WebSocket）。"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import ipaddress
import json
import logging
import sqlite3
import math
import os
import platform
import re
import secrets
import threading
import time
from contextlib import asynccontextmanager
from urllib.parse import urlsplit

import httpx
import websockets
from fastapi import FastAPI, HTTPException, Request, WebSocket
from pathlib import Path

from fastapi.responses import (
    FileResponse,
    HTMLResponse,
    JSONResponse,
    RedirectResponse,
    Response,
    StreamingResponse,
)

from . import __version__, file_chunks, policy, qr, store, uploads

HOP_REQ = {
    "host", "connection", "content-length", "transfer-encoding", "keep-alive",
    "proxy-authenticate", "proxy-authorization", "te", "trailers", "upgrade",
}
HOP_RESP = {
    "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
    "te", "trailers", "transfer-encoding", "upgrade", "content-length",
    "date", "server",
}
PAIR_COOKIE = "hermes_hub_device"
_LOG = logging.getLogger("hermes_hub")

# ---------- 真实客户端 IP / 本机管理鉴权 / 限流（模块级，便于单测直接引用） ----------
def _auto_device_name(request) -> str:
    """账号密码登录成功后自动登记设备时的默认设备名（按 UA 粗分）。"""
    ua = request.headers.get("user-agent") or ""
    if "HarmonyOS" in ua or "OpenHarmony" in ua:
        return "鸿蒙设备"
    if "iPhone" in ua:
        return "iPhone"
    if "iPad" in ua:
        return "iPad"
    if "Android" in ua:
        return "安卓设备"
    if "Windows" in ua:
        return "Windows 浏览器"
    if "Macintosh" in ua or "Mac OS X" in ua:
        return "Mac 浏览器"
    return "浏览器"


def _proxy_body_limit() -> int:
    """普通代理请求体上限（字节）：HERMES_HUB_MAX_BODY_MB，默认 32 MB；<=0 或非法时回落默认。"""
    raw = os.environ.get("HERMES_HUB_MAX_BODY_MB", "").strip()
    try:
        mb = float(raw) if raw else 32.0
    except Exception:
        mb = 32.0
    if mb <= 0:
        mb = 32.0
    return int(mb * 1024 * 1024)


_LOOPBACK_PEERS = {"127.0.0.1", "::1", "::ffff:127.0.0.1"}
_LOCAL_HOSTNAMES = {"127.0.0.1", "localhost", "::1"}
# 出现任何一个都说明请求是经代理/隧道来的（cloudflared、nginx、frp…），一律不算本机直连
_PROXY_HEADERS = (
    "cf-connecting-ip", "cf-ray", "x-forwarded-for", "x-forwarded-host",
    "forwarded", "x-forwarded-proto", "x-real-ip", "true-client-ip", "via",
)
_INVITE_TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{40,64}$")
_INVITE_CODE_RE = re.compile(r"^[" + store.INVITE_CODE_ALPHABET + r"]{8}$")


def _valid_ip(s: str) -> bool:
    try:
        ipaddress.ip_address(s.strip())
        return True
    except ValueError:
        return False


def _trusted_proxy_peers() -> set[str]:
    """可信反代（cloudflared/nginx 等）的直连 peer 集合：默认只有回环，可用
    HERMES_HUB_TRUSTED_PROXIES（逗号分隔 IP）追加。只有这些 peer 发来的
    X-Forwarded-* / CF-Connecting-IP 才被采信。"""
    peers = set(_LOOPBACK_PEERS)
    raw = os.environ.get("HERMES_HUB_TRUSTED_PROXIES") or ""
    for part in raw.split(","):
        p = part.strip()
        if p:
            peers.add(p)
    return peers


def _peer_host(request) -> str:
    return (request.client.host if request.client else "") or ""


def _from_trusted_proxy(request) -> bool:
    return _peer_host(request) in _trusted_proxy_peers()


def _client_ip(request) -> str:
    """限流用的真实客户端 IP：仅当直连 peer 是可信反代时才采信转发头。

    本机 cloudflared 的 peer 是 127.0.0.1；不校验来源就采信 X-Forwarded-For，
    任何客户端都能编造 IP 绕过限流桶。非法 IP 文本忽略，退回 peer。
    """
    peer = _peer_host(request) or "?"
    if peer in _trusted_proxy_peers():
        cf = (request.headers.get("cf-connecting-ip") or "").strip()
        if cf and _valid_ip(cf):
            return cf[:64]
        xff = (request.headers.get("x-forwarded-for") or "").split(",")[0].strip()
        if xff and _valid_ip(xff):
            return xff[:64]
    return peer[:64]


def _norm_netloc(v: str) -> str:
    s = (v or "").strip().lower()
    if s.endswith(":80"):
        s = s[:-3]
    elif s.endswith(":443"):
        s = s[:-4]
    return s


def _is_local_admin(request) -> bool:
    """只有「本机直连、且没有任何代理头」的管理请求才通过；其余一律当不存在。"""
    for h in _PROXY_HEADERS:
        if request.headers.get(h) is not None:
            return False
    peer = (request.client.host if request.client else "") or ""
    if peer not in _LOOPBACK_PEERS:
        return False
    raw_host = (request.headers.get("host") or "").strip().lower()
    if not raw_host:
        return False
    try:
        hp = urlsplit("//" + raw_host)
    except Exception:
        return False
    if (hp.hostname or "").lower() not in _LOCAL_HOSTNAMES:
        return False
    origin = request.headers.get("origin")
    if origin:
        try:
            op = urlsplit(origin)
        except Exception:
            return False
        if _norm_netloc(op.netloc) != _norm_netloc(hp.netloc):
            return False
    admin_token = os.environ.get("HERMES_HUB_ADMIN_TOKEN") or ""
    if admin_token:
        got = request.headers.get("x-hermes-hub-admin") or ""
        if not got or not secrets.compare_digest(got, admin_token):
            return False
    return True


class _WindowLimiter:
    """内存滑动时间窗计数器（进程重启归零）。retry_after() 返回需等待秒数（0=放行）。"""

    def __init__(self, limit: int, window: float):
        self.limit = max(1, int(limit))
        self.window = max(1.0, float(window))
        self._hits: dict[str, list[float]] = {}
        self._lock = threading.Lock()

    def _prune(self, key: str, now: float) -> list[float]:
        lst = [t for t in self._hits.get(key, ()) if now - t < self.window]
        if lst:
            self._hits[key] = lst
        else:
            self._hits.pop(key, None)
        return lst

    def retry_after(self, key: str, now: float | None = None) -> int:
        now = time.time() if now is None else now
        with self._lock:
            lst = self._prune(key, now)
            if len(lst) < self.limit:
                return 0
            return max(1, int(math.ceil(self.window - (now - lst[0]))))

    def hit(self, key: str, now: float | None = None) -> None:
        now = time.time() if now is None else now
        with self._lock:
            lst = self._prune(key, now)
            lst.append(now)
            self._hits[key] = lst

    def clear(self, key: str) -> None:
        with self._lock:
            self._hits.pop(key, None)

    def reset(self) -> None:
        with self._lock:
            self._hits.clear()

LOGIN_PAGE = """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="theme-color" content="#F2F6FA" media="(prefers-color-scheme: light)">
<meta name="theme-color" content="#070C11" media="(prefers-color-scheme: dark)">
<title>登录 · AgentHub</title>
<style>
:root{color-scheme:light dark;
  --bg:#F2F6FA;--paper:#FFFFFF;--soft:#E7EEF5;--line:#D0DCE7;--hair:#E4ECF3;
  --ink:#0B1520;--muted:#4A5F70;
  --signal:#00647D;--signal-soft:rgba(0,100,125,.16);--tint:#D6EEF7;--on-signal:#FFFFFF;
  --primary:#0B1520;--on-primary:#FFFFFF;
  --warn:#854507;--warm:#FFF1D9;--danger:#AE3035;--cut:#FFEBE9;
  --r-control:14px;--r-card:20px;}
@media (prefers-color-scheme:dark){:root{
  --bg:#070C11;--paper:#0E151D;--soft:#16212B;--line:#263645;--hair:#1B2835;
  --ink:#EDF4FA;--muted:#A7B8C6;
  --signal:#5CD8F2;--signal-soft:rgba(92,216,242,.16);--tint:#0C3440;--on-signal:#04161C;
  --primary:#EDF4FA;--on-primary:#04161C;
  --warn:#FFC477;--warm:#3D2C17;--danger:#FFAAA4;--cut:#472325;
  --r-card:20px;}}
*{box-sizing:border-box}
body{margin:0;min-height:100vh;min-height:100dvh;background:var(--bg);color:var(--ink);
  font-family:-apple-system,BlinkMacSystemFont,"PingFang SC","HarmonyOS Sans SC","Microsoft YaHei","Noto Sans SC",system-ui,sans-serif;
  display:flex;align-items:center;justify-content:center;padding:24px}
body:before{content:"";position:fixed;inset:0 0 auto;height:300px;pointer-events:none;z-index:0;
  background:radial-gradient(120% 100% at 50% 0%,var(--tint) 0%,transparent 72%);opacity:.9}
.card{position:relative;z-index:1;width:100%;max-width:360px}
.brandmark{width:52px;height:52px;border-radius:16px;background:var(--signal);color:var(--on-signal);
  display:grid;place-items:center;font-weight:800;font-size:23px;letter-spacing:-.04em;margin:0 auto 14px;
  box-shadow:0 12px 28px var(--signal-soft)}
.brand{color:var(--ink);font-weight:700;letter-spacing:.01em;font-size:22px;text-align:center}
.sub{text-align:center;color:var(--muted);margin:6px 0 26px;font-size:14px}
label{display:block;font-size:12px;font-weight:500;color:var(--muted);margin:0 0 6px 2px}
input{width:100%;background:var(--paper);border:1px solid var(--line);border-radius:14px;color:var(--ink);font-size:16px;padding:13px 14px;outline:none;margin-bottom:16px}
input::placeholder{color:var(--muted);opacity:.55}
input:focus{border-color:var(--signal);box-shadow:0 0 0 3px var(--signal-soft)}
button{width:100%;background:var(--primary);color:var(--on-primary);border:0;border-radius:14px;padding:14px;font-size:16px;font-weight:700;min-height:48px}
button:active{opacity:.85}
button:disabled{opacity:.55}
button:focus-visible,input:focus-visible,a:focus-visible{outline:2px solid var(--signal);outline-offset:2px}
.err{min-height:20px;color:var(--danger);font-size:13px;margin:12px 2px 0;line-height:1.5}
.err:not(:empty){background:var(--cut);border-radius:12px;padding:9px 12px}
.foot{color:var(--muted);font-size:12px;margin-top:20px;text-align:center;line-height:1.7}
.foot a{color:var(--signal);text-decoration:none;font-weight:600}
.pair{display:none;background:var(--paper);border:1px solid var(--line);border-radius:20px;padding:16px;margin-bottom:18px}
.pair.on{display:block}
.ptitle{font-size:15px;font-weight:600;color:var(--ink);margin-bottom:4px}
.pdesc{font-size:12.5px;color:var(--muted);line-height:1.6;margin-bottom:10px}
.pdesc code{color:var(--signal);background:var(--tint);border-radius:6px;padding:1px 5px;font-family:ui-monospace,"SFMono-Regular",Consolas,monospace;font-size:12px}
.pair input{margin-bottom:10px}
.pair .err{margin:8px 2px 0}
#f.unpaired > label,#f.unpaired > #u,#f.unpaired > #p,#f.unpaired > #b,#f.unpaired > #e,#f.unpaired > .foot{display:none}
#f.inviteonly > #pairbox{display:none}
.pair .hint{font-size:12px;color:var(--warn);background:var(--warm);border-radius:8px;padding:6px 8px;margin:-2px 0 10px;word-break:break-all}
.pair .hint:empty{display:none}
</style></head><body>
<form class="card" id="f" method="post" action="/login">
  <div class="brandmark" aria-hidden="true">H</div>
  <div class="brand">AgentHub</div>
  <div class="sub">登录这台电脑上的 Hermes</div>
  <div class="pair" id="invbox">
    <div class="ptitle">扫码配对这台设备</div>
    <div class="pdesc">已识别到邀请。<b>确认后</b>才会把这台设备配对到电脑上的 Hermes。</div>
    <div class="hint" id="ihint"></div>
    <input id="inn" maxlength="32" placeholder="设备名，如：我的手机" value="我的手机">
    <button id="ib" type="button">配对这台设备</button>
    <div class="err" id="ie"></div>
  </div>
  <div class="pair" id="pairbox">
    <div class="ptitle">这台设备还没配对</div>
    <div class="pdesc">在电脑上运行 <code>python -m hermes_hub invite</code> 扫码，或用 <code>python -m hermes_hub pair</code> 的 6 位配对码。</div>
    <input id="pc" inputmode="text" autocapitalize="characters" autocorrect="off" maxlength="12" placeholder="6 位配对码 或 8 位邀请码" autocomplete="one-time-code">
    <input id="pn" maxlength="32" placeholder="设备名，如：我的手机">
    <button id="pb" type="button">配对这台设备</button>
    <div class="err" id="pe"></div>
    <div class="foot" style="margin-top:10px"><a href="#" id="plink2">← 用账号密码登录</a></div>
  </div>
  <label for="u">用户名</label><input id="u" name="username" autocomplete="username" autocapitalize="none" autocorrect="off" required>
  <label for="p">密码</label><input id="p" name="password" type="password" autocomplete="current-password" required>
  <button id="b" type="submit">登录</button>
  <div class="err" id="e"></div>
  <div class="foot">登录一次，这台手机记住 30 天<br>忘记密码：在电脑上重设 dashboard 登录密码<br><a href="#" id="plink">没有账号密码？用配对码连接</a></div>
</form>
<script>
(function(){
  var q = new URLSearchParams(location.search);
  var next = q.get('next') || '/';
  try {
    var nu = new URL(next, location.origin);
    next = (nu.origin === location.origin) ? (nu.pathname + nu.search + nu.hash) : '/';
  } catch (_) { next = '/'; }
  var f=document.getElementById('f'), e=document.getElementById('e'), b=document.getElementById('b');
  var pairbox=document.getElementById('pairbox'), pc=document.getElementById('pc'), pn=document.getElementById('pn'), pb=document.getElementById('pb'), pe=document.getElementById('pe');
  var invbox=document.getElementById('invbox'), ib=document.getElementById('ib'), inn=document.getElementById('inn'), ie=document.getElementById('ie'), ihint=document.getElementById('ihint');
  try{ if(sessionStorage.getItem('hermes.logoutPending')){ sessionStorage.removeItem('hermes.logoutPending'); e.textContent='本机数据已清除；刚才没连上电脑，电脑端登录可能还没退出'; } }catch(_){}
  var CODE_RE=/^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8}$/, TOKEN_RE=/^[A-Za-z0-9_-]{40,64}$/;
  function normCode(s){ return String(s||'').toUpperCase().replace(/[^A-Z0-9]/g,''); }
  function inviteFromHash(){
    var h=(location.hash||'').replace(/^#/,'');
    if(!h) return null;
    var v='';
    try{ v=new URLSearchParams(h).get('invite')||''; }catch(_){ v=''; }
    v=v.trim();
    if(!v) return null;
    var c=normCode(v);
    if(CODE_RE.test(c)) return {kind:'code', value:c};
    if(TOKEN_RE.test(v)) return {kind:'token', value:v};
    return {kind:'bad', value:''};
  }
  function clearHash(){
    if(location.hash){ try{ history.replaceState(null,'',location.pathname+location.search); }catch(_){ location.hash=''; } }
  }
  function showLogin(){ invbox.classList.remove('on'); pairbox.classList.remove('on'); f.classList.remove('unpaired'); f.classList.remove('inviteonly'); f.style.display='block'; }
  function showInvite(inv){
    invbox.classList.add('on'); pairbox.classList.remove('on'); f.classList.add('unpaired'); f.classList.add('inviteonly'); f.style.display='block';
    ihint.textContent = (inv.kind==='code') ? ('邀请码 '+inv.value) : ('邀请链接已识别（' + inv.value.slice(0,6) + '…）');
  }
  function showPair(msg){ pairbox.classList.add('on'); invbox.classList.remove('on'); f.classList.add('unpaired'); f.classList.remove('inviteonly'); f.style.display='block'; if(msg) pe.textContent=msg; }
  function errText(status, j){
    if(j && typeof j.detail==='string' && j.detail) return j.detail;
    if(status===400) return '邀请信息不完整或有误，请重新扫码';
    if(status===403) return '邀请无效或已被撤销，请在电脑上重新生成';
    if(status===410) return '邀请已使用或已过期，请在电脑上重新生成';
    if(status===429) return '尝试太频繁了，请稍等几分钟再试';
    return '配对失败 '+status;
  }
  function postJson(url, body){
    return fetch(url,{method:'POST',credentials:'include',headers:{'Content-Type':'application/json','X-Hub-Client':'1'},body:JSON.stringify(body)})
      .then(function(r){ return r.json().catch(function(){ return {}; }).then(function(j){ return {ok:r.ok, status:r.status, j:j||{}}; }); });
  }
  var inv=inviteFromHash();
  fetch('/hub/me',{credentials:'include'}).then(function(r){return r.json();}).then(function(j){
    if(j && j.paired){ clearHash(); showLogin(); }
    else if(inv && inv.kind!=='bad'){ showInvite(inv); }
    else { showLogin(); }
  }).catch(function(){ if(inv && inv.kind!=='bad') showInvite(inv); else showLogin(); });
  ib.addEventListener('click', async function(){
    if(!inv || inv.kind==='bad') return;
    ie.textContent=''; ib.disabled=true; ib.textContent='配对中…';
    var body={name: inn.value.trim()||'我的手机'};
    if(inv.kind==='token'){ body.token=inv.value; } else { body.code=inv.value; }
    try{
      var res=await postJson('/hub/invite/redeem', body);
      if(res.ok){ clearHash(); showLogin(); }
      else { ie.textContent=errText(res.status, res.j); }
    }catch(err){ ie.textContent='连不上，检查 Wi-Fi 和地址'; }
    ib.disabled=false; ib.textContent='配对这台设备';
  });
  pb.addEventListener('click', async function(){
    var raw=pc.value.trim(), c=normCode(raw);
    pe.textContent='';
    if(/^[0-9]{6}$/.test(raw)){
      pb.disabled=true; pb.textContent='配对中…';
      try{
        var r1=await postJson('/hub/pair',{code:raw,name:pn.value.trim()||'手机'});
        if(r1.ok){ clearHash(); showLogin(); } else { pe.textContent=errText(r1.status, r1.j); }
      }catch(err){ pe.textContent='连不上，检查 Wi-Fi 和地址'; }
      pb.disabled=false; pb.textContent='配对这台设备'; return;
    }
    if(CODE_RE.test(c)){
      pb.disabled=true; pb.textContent='配对中…';
      try{
        var r2=await postJson('/hub/invite/redeem',{code:c,name:pn.value.trim()||'手机'});
        if(r2.ok){ clearHash(); showLogin(); } else { pe.textContent=errText(r2.status, r2.j); }
      }catch(err){ pe.textContent='连不上，检查 Wi-Fi 和地址'; }
      pb.disabled=false; pb.textContent='配对这台设备'; return;
    }
    pe.textContent='填 6 位数字配对码，或 8 位邀请码';
  });
  var plink=document.getElementById('plink'), plink2=document.getElementById('plink2');
  if(plink) plink.addEventListener('click', function(ev){ ev.preventDefault(); showPair(''); });
  if(plink2) plink2.addEventListener('click', function(ev){ ev.preventDefault(); showLogin(); });
  f.addEventListener('submit', async function(ev){
    ev.preventDefault();
    var u=document.getElementById('u').value.trim(), p=document.getElementById('p').value;
    if(!u||!p){ e.textContent='填一下用户名和密码'; return; }
    e.textContent=''; b.disabled=true; b.textContent='登录中…';
    try{
      var r=await fetch('/auth/password-login',{method:'POST',credentials:'include',headers:{'Content-Type':'application/json','Accept':'application/json','X-Hub-Client':'1'},body:JSON.stringify({provider:'basic',username:u,password:p,next:next})});
      if(r.ok){ location.replace(next); return; }
      if(r.status===401){ e.textContent='用户名或密码不对'; }
      else if(r.status===403){ e.textContent='这台电脑的登录入口没开放：检查 Hermes 的 webapp.public_url 配置'; }
      else { e.textContent='登录失败 '+r.status; }
    }catch(err){ e.textContent='连不上，检查 Wi-Fi 和地址'; }
    b.disabled=false; b.textContent='登录';
  });
})();
</script></body></html>"""


class _NoCookieJar(httpx.Cookies):
    """Hub 自己绝不能保存上游的 Set-Cookie。

    否则任何一次登录/配对后，httpx 的 cookie jar 会把会话 cookie 自动带给
    之后所有的客户端请求——任何人都会变成"已登录"。Cookie 只在请求/响应里透传。
    """

    def extract_cookies(self, response) -> None:  # noqa: D401
        return None

    def set_cookie_header(self, request) -> None:
        return None



# ---------- 双机只读聚合（peer）：本端只读 DB + 对端 Hub 代理 ----------
_PEER_SID_RE = re.compile(r"^[A-Za-z0-9_-]{1,100}$")
_PEER_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
_PEER_CFG_LOCK = threading.RLock()
_CGNAT_NET = ipaddress.ip_network("100.64.0.0/10", strict=False)
_DIST_DIR = Path(__file__).resolve().parent.parent / "dist"


def _env_flag(name: str) -> bool:
    return (os.environ.get(name) or "").strip().lower() in ("1", "true", "yes", "on")


def _host_addr_private(host: str) -> bool:
    """主机名是否属于本机/私网：localhost、IP 私网/回环/链路本地/CGNAT（Tailscale）。域名视为公网。"""
    h = (host or "").strip().lower().strip("[]")
    if not h:
        return False
    if h == "localhost":
        return True
    try:
        ip = ipaddress.ip_address(h.split("%")[0])
    except ValueError:
        return False
    return bool(ip.is_private or ip.is_loopback or ip.is_link_local or (ip.version == 4 and ip in _CGNAT_NET))


def _peer_url_ok(u: str) -> bool:
    """对端地址：https 一律可以；http 只允许本机/私网（局域网、Tailscale），公网域名必须走 https。"""
    try:
        p = urlsplit(u or "")
    except Exception:
        return False
    if p.scheme == "https" and p.hostname:
        return True
    if p.scheme == "http" and p.hostname:
        return _host_addr_private(p.hostname)
    return False


def _peer_profile(value) -> str:
    """对端有效 Profile：对端配置优先，未配置（或空）取约定 default。"""
    s = str(value or "").strip()[:32]
    return s or "default"


def _new_peer_id() -> str:
    return "p_" + secrets.token_hex(8)


def _write_peer_cfg(path: Path, data: dict) -> None:
    """原子写回 peers.json（保留未知字段）。"""
    tmp = path.with_name(path.name + f".tmp-{os.getpid()}-{secrets.token_hex(4)}")
    try:
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        os.replace(tmp, path)
    except Exception:
        try:
            tmp.unlink(missing_ok=True)
        except Exception:
            pass
        raise


_PEER_ID_CACHE: dict[str, list[tuple[str, str, str]]] = {}


class _PeerCfgFileLock:
    """peers.json 迁移用的跨进程锁（peers.json.lock），防止多进程首读各生成一套 peerId。"""

    def __init__(self, target: Path, timeout: float = 10.0):
        self.path = target.with_name(target.name + ".lock")
        self.timeout = timeout
        self._fd: int | None = None

    def __enter__(self):
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            fd = os.open(str(self.path), os.O_CREAT | os.O_RDWR, 0o600)
            self._fd = fd
            self._acquire(fd)
        except Exception as exc:
            # 锁文件本身不可用时不阻断读取（进程内 RLock + 原子替换兜底），但必须留痕
            _LOG.warning("peer config lock unavailable (%s): %s", self.path.name, exc)
        return self

    def _acquire(self, fd: int) -> None:
        deadline = time.time() + self.timeout
        if os.name == "nt":
            import msvcrt
            if os.fstat(fd).st_size == 0:
                os.lseek(fd, 0, os.SEEK_SET)
                os.write(fd, b"\0")
            while True:
                try:
                    os.lseek(fd, 0, os.SEEK_SET)
                    msvcrt.locking(fd, msvcrt.LK_NBLCK, 1)
                    return
                except OSError:
                    if time.time() >= deadline:
                        raise TimeoutError(f"timeout waiting for {self.path.name}")
                    time.sleep(0.02)
        else:
            import fcntl
            while True:
                try:
                    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    return
                except OSError:
                    if time.time() >= deadline:
                        raise TimeoutError(f"timeout waiting for {self.path.name}")
                    time.sleep(0.02)

    def __exit__(self, *exc):
        fd, self._fd = self._fd, None
        if fd is None:
            return False
        try:
            if os.name == "nt":
                import msvcrt
                os.lseek(fd, 0, os.SEEK_SET)
                msvcrt.locking(fd, msvcrt.LK_UNLCK, 1)
            else:
                import fcntl
                fcntl.flock(fd, fcntl.LOCK_UN)
        except Exception:
            pass
        try:
            os.close(fd)
        except Exception:
            pass
        return False


def _cached_peer_id(cache: list[tuple[str, str, str]], url: str, used_ids: set[str]) -> str:
    """写回失败时复用本进程缓存的 peerId，避免每次热读都换新 id。"""
    for c_url, _c_name, c_pid in cache:
        if c_url == url and c_pid and c_pid not in used_ids and _PEER_ID_RE.match(c_pid):
            return c_pid
    return ""


def _peer_cfg() -> dict:
    """读 %LOCALAPPDATA%\\hermes\\hub\\peers.json（每次热读；格式 {token, peers:[{peerId,name,url,profile}]}）。

    旧配置没有 peerId 时自动生成稳定 id 并原子写回；名称只用于展示，改名/重排不改变 peerId。
    跨进程用 peers.json.lock 串行化首读迁移，避免多进程各生成一套 id；写回失败记 warning
    并在进程内缓存本次 id（重复读不抖动）。
    返回值里的 token 仅限 Hub 内部拼请求头，绝不放进任何浏览器响应。
    """
    with _PEER_CFG_LOCK:
        f = Path(store.hub_home()) / "peers.json"
        if not f.is_file():
            return {"token": "", "peers": [], "persistError": ""}
        cache_key = str(f.resolve())
        try:
            with _PeerCfgFileLock(f):
                j = json.loads(f.read_text(encoding="utf-8"))
                if not isinstance(j, dict):
                    _LOG.warning("peer config invalid (not an object): %s", f.name)
                    return {"token": "", "peers": [], "persistError": ""}
                tok = str(j.get("token") or "")
                raw_peers = j.get("peers") if isinstance(j.get("peers"), list) else []
                peers = []
                used_ids: set[str] = set()
                changed = False
                valid_seen = 0
                cache = _PEER_ID_CACHE.get(cache_key) or []
                for p in raw_peers:
                    if not isinstance(p, dict):
                        continue
                    u = str(p.get("url") or "").strip().rstrip("/")
                    if not (u.startswith("http://") or u.startswith("https://")):
                        continue
                    if valid_seen >= 8:
                        break
                    valid_seen += 1
                    pid = str(p.get("peerId") or p.get("id") or "").strip()
                    if not _PEER_ID_RE.match(pid) or pid in used_ids:
                        pid = _cached_peer_id(cache, u, used_ids)
                    if not pid:
                        while True:
                            pid = _new_peer_id()
                            if pid not in used_ids:
                                break
                    if p.get("peerId") != pid:
                        p["peerId"] = pid
                        changed = True
                    used_ids.add(pid)
                    peers.append({
                        "peerId": pid,
                        "name": str(p.get("name") or u)[:40],
                        "url": u,
                        "profile": _peer_profile(p.get("profile")),
                    })
                persist_error = ""
                if changed:
                    try:
                        _write_peer_cfg(f, j)
                        _PEER_ID_CACHE.pop(cache_key, None)
                    except Exception as exc:
                        persist_error = str(exc)[:120] or type(exc).__name__
                        _LOG.warning("failed to persist peerId migration to %s: %s", f.name, persist_error)
                        _PEER_ID_CACHE[cache_key] = [(x["url"], x["name"], x["peerId"]) for x in peers]
                        if len(_PEER_ID_CACHE) > 32:
                            for k in list(_PEER_ID_CACHE)[:-32]:
                                _PEER_ID_CACHE.pop(k, None)
                return {"token": tok, "peers": peers, "persistError": persist_error}
        except Exception as exc:
            _LOG.warning("failed to read peer config %s: %s", f.name, str(exc)[:120] or type(exc).__name__)
            return {"token": "", "peers": [], "persistError": ""}


def _peer_meta(peer: dict) -> dict:
    """浏览器可见的对端元信息：绝不含 token。"""
    return {
        "peerId": str(peer.get("peerId") or ""),
        "name": str(peer.get("name") or ""),
        "sourceLabel": str(peer.get("name") or ""),
        "url": str(peer.get("url") or ""),
        "effectiveProfile": _peer_profile(peer.get("profile")),
    }


def _peer_exception_result(exc: Exception) -> tuple[str, str, bool, str]:
    """网络异常 → (status, errorCode, retryable, legacy error)。"""
    if isinstance(exc, (httpx.TimeoutException, asyncio.TimeoutError)):
        return "unreachable", "peer_timeout", True, (str(exc) or "timeout")[:120]
    return "unreachable", "peer_unreachable", True, (str(exc) or type(exc).__name__)[:120]


_PEER_STATUSES = {"unconfigured", "unreachable", "auth_failed", "unsupported", "error"}
_PEER_REMOTE_CODE_RE = re.compile(r"^peer_[a-z0-9_]{1,40}$")
_TOKEN_IN_TEXT_RE = re.compile(r"(?i)(x-hub-peer-token\s*[:=]\s*)([^\s,;\"']+)")


def _peer_redact(text, secret: str = "", limit: int = 200) -> str:
    """对远端/异常文案做截断与 token 脱敏（共享 token 与疑似 X-Hub-Peer-Token 回显）。"""
    s = str(text or "")
    if secret:
        s = s.replace(secret, "***")
    s = _TOKEN_IN_TEXT_RE.sub(lambda m: m.group(1) + "***", s)
    return s[:limit]


def _peer_http_failure(status_code: int) -> tuple[str, str, bool, str]:
    """对端 HTTP 非 200 → (status, errorCode, retryable, legacy error)。"""
    if status_code in (401, 403):
        return "auth_failed", "peer_auth_failed", False, f"HTTP {status_code}"
    if status_code == 404:
        return "unsupported", "peer_unsupported", False, "HTTP 404"
    if status_code == 408:
        return "unreachable", "peer_timeout", True, "HTTP 408"
    if status_code == 429:
        return "unreachable", "peer_rate_limited", True, "HTTP 429"
    if status_code >= 500:
        return "unreachable", "peer_unreachable", True, f"HTTP {status_code}"
    return "error", "peer_error", False, f"HTTP {status_code}"


def _peer_remote_failure(j: dict) -> tuple[str, str, bool, str]:
    """对端业务失败（ok:false）→ (status, errorCode, retryable, legacy error)。

    优先透传对端结构化 errorCode/status/retryable（如 peer_db_unavailable / peer_bad_request）；
    仅对旧对端（无结构化字段）回落英文文案匹配。
    """
    err = str(j.get("error") or j.get("detail") or "peer error")[:120]
    raw_code = str(j.get("errorCode") or "").strip()
    if _PEER_REMOTE_CODE_RE.match(raw_code):
        code = raw_code
    else:
        low = err.lower()
        if "state.db" in low:
            code = "peer_db_unavailable"
        elif "bad session" in low or "bad request" in low:
            code = "peer_bad_request"
        elif "not found" in low:
            code = "peer_session_not_found"
        else:
            code = "peer_error"
    raw_status = str(j.get("status") or "").strip()
    status = raw_status if raw_status in _PEER_STATUSES else "error"
    if isinstance(j.get("retryable"), bool):
        retryable = j["retryable"]
    else:
        retryable = code in ("peer_timeout", "peer_rate_limited", "peer_unreachable")
    return status, code, retryable, err


def _peer_parse_json(r: httpx.Response) -> dict | None:
    """统一解析对端响应；非 JSON/非对象都视为旧版或异常对端。"""
    try:
        j = r.json()
    except Exception:
        return None
    return j if isinstance(j, dict) else None


def _peer_error_payload(peer_or_id, status: str, error_code: str, retryable: bool, *, detail: str,
                        secret: str = "", extra: dict | None = None) -> dict:
    peer = peer_or_id if isinstance(peer_or_id, dict) else None
    if peer is not None:
        body = _peer_meta(peer)
    else:
        # 无对端（未知 peerId / 重名 409）：绝不把客户端传入的名称回显成 peerId；
        # effectiveProfile 显式 null，与成功路径的字符串语义区分开。
        body = {
            "peerId": None, "name": "", "sourceLabel": "",
            "url": "", "effectiveProfile": None,
        }
    err = _peer_redact(detail, secret, 200)
    body.update({
        "ok": False, "status": status, "errorCode": error_code,
        "retryable": bool(retryable), "error": err, "detail": err,
    })
    if extra:
        body.update(extra)
    return body


def _peer_list_result(peer: dict, *, ok: bool, sessions: list | None = None, status: str = "ok",
                      error: str = "", error_code: str = "", retryable: bool = False) -> dict:
    body = _peer_meta(peer)
    body.update({
        "ok": bool(ok),
        "status": status,
        "errorCode": error_code,
        "retryable": bool(retryable),
        "error": error[:200] if error else "",
        "sessions": sessions if isinstance(sessions, list) else [],
    })
    return body


def _hub_package_filename() -> str:
    """Hub 安装包文件名与 hermes_hub.__version__ 单一来源保持一致。"""
    return f"hermes-hub-{__version__}.zip"


def _peer_token_ok(request: Request) -> bool:
    tok = _peer_cfg().get("token") or ""
    got = request.headers.get("x-hub-peer-token") or ""
    return bool(tok) and hmac.compare_digest(tok.encode("utf-8"), got.encode("utf-8"))


def _peer_db_path() -> str:
    return os.environ.get("HERMES_STATE_DB") or os.path.join(
        os.environ.get("LOCALAPPDATA") or os.path.expanduser("~"), "hermes", "state.db"
    )


def _peer_preview(con: sqlite3.Connection, sid: str) -> str:
    try:
        row = con.execute(
            "SELECT content FROM messages WHERE session_id=? AND coalesce(active,1)=1 AND role IN ('user','assistant') AND content <> '' ORDER BY id DESC LIMIT 1",
            (sid,),
        ).fetchone()
        return re.sub(r"\s+", " ", str(row[0] if row else ""))[:160]
    except Exception:
        return ""


def _peer_sessions_data(q: str = "", profile: str = "default", limit: int = 12) -> dict:
    """只读查询本机 Hermes state.db 的会话列表；q 同时匹配标题与对话正文。"""
    eff = _peer_profile(profile)
    db = _peer_db_path()
    if not os.path.isfile(db):
        return {
            "ok": False, "error": "state.db not found", "status": "error",
            "errorCode": "peer_db_unavailable", "retryable": False,
            "effectiveProfile": eff, "sessions": [],
        }
    limit = max(1, min(int(limit or 12), 30))
    q = (q or "").strip()[:120]
    con = None
    try:
        con = sqlite3.connect(f"file:{db}?mode=ro", uri=True, timeout=2.0)
        con.row_factory = sqlite3.Row
        where = [
            "coalesce(hidden,0)=0", "coalesce(archived,0)=0",
            "coalesce(source,'') NOT IN ('subagent','cron')", "coalesce(profile_name,'default')=?",
        ]
        params: list = [eff]
        if q:
            like = f"%{q}%"
            where.append("(coalesce(title,'') LIKE ? OR EXISTS (SELECT 1 FROM messages m WHERE m.session_id=sessions.id AND coalesce(m.active,1)=1 AND m.role IN ('user','assistant') AND m.content LIKE ?))")
            params += [like, like]
        params.append(limit)
        rows = con.execute(
            "SELECT id,title,source,message_count,started_at,last_activity_at,pinned,ended_at FROM sessions "
            "WHERE " + " AND ".join(where) + " ORDER BY coalesce(last_activity_at, started_at, 0) DESC LIMIT ?",
            params,
        ).fetchall()
        out = []
        for r in rows:
            sid = str(r["id"])
            title = str(r["title"] or "").strip() or "未命名会话"
            snip = ""
            if q:
                try:
                    m = con.execute(
                        "SELECT content FROM messages WHERE session_id=? AND coalesce(active,1)=1 AND role IN ('user','assistant') AND content LIKE ? ORDER BY id DESC LIMIT 1",
                        (sid, f"%{q}%"),
                    ).fetchone()
                    if m and m[0]:
                        text = re.sub(r"\s+", " ", str(m[0]))
                        pos = text.lower().find(q.lower())
                        snip = text[max(0, pos - 40): pos + 120] if pos >= 0 else text[:140]
                except Exception:
                    snip = ""
            out.append({
                "id": sid, "title": title[:160], "source": str(r["source"] or ""),
                "message_count": int(r["message_count"] or 0),
                "started_at": r["started_at"], "last_activity_at": r["last_activity_at"] or r["started_at"],
                "pinned": bool(r["pinned"]), "ended_at": r["ended_at"],
                "preview": (snip or _peer_preview(con, sid))[:160],
            })
        return {
            "ok": True, "status": "ok", "errorCode": "", "retryable": False,
            "effectiveProfile": eff, "sessions": out,
        }
    except Exception as e:
        return {
            "ok": False, "error": str(e)[:120], "status": "error",
            "errorCode": "peer_error", "retryable": False,
            "effectiveProfile": eff, "sessions": [],
        }
    finally:
        try:
            con and con.close()
        except Exception:
            pass


def _peer_messages_data(sid: str, limit: int = 200, profile: str = "default") -> dict:
    """只读查询单个会话的 user/assistant 正文（不返回工具调用）。

    与列表共用同一套过滤：指定档案（未配置取 default）、未隐藏、未归档、排除 subagent/cron。
    """
    eff = _peer_profile(profile)
    if not _PEER_SID_RE.match(sid or ""):
        return {
            "ok": False, "error": "bad session id", "status": "error",
            "errorCode": "peer_bad_request", "retryable": False,
            "effectiveProfile": eff, "messages": [],
        }
    db = _peer_db_path()
    if not os.path.isfile(db):
        return {
            "ok": False, "error": "state.db not found", "status": "error",
            "errorCode": "peer_db_unavailable", "retryable": False,
            "effectiveProfile": eff, "messages": [],
        }
    con = None
    try:
        con = sqlite3.connect(f"file:{db}?mode=ro", uri=True, timeout=2.0)
        con.row_factory = sqlite3.Row
        meta = con.execute(
            "SELECT id,title,source,message_count,last_activity_at,started_at FROM sessions "
            "WHERE id=? AND coalesce(hidden,0)=0 AND coalesce(archived,0)=0 "
            "AND coalesce(profile_name,'default')=? AND coalesce(source,'') NOT IN ('subagent','cron')",
            (sid, eff),
        ).fetchone()
        if not meta:
            return {
                "ok": False, "error": "session not found", "status": "error",
                "errorCode": "peer_session_not_found", "retryable": False,
                "effectiveProfile": eff, "messages": [],
            }
        lim = max(1, min(int(limit or 200), 400))
        rows = con.execute(
            "SELECT id,role,content,timestamp FROM messages WHERE session_id=? AND coalesce(active,1)=1 AND role IN ('user','assistant') AND content <> '' ORDER BY id DESC LIMIT ?",
            (sid, lim),
        ).fetchall()
        msgs = [{"id": int(r["id"]), "role": str(r["role"]), "content": str(r["content"])[:8000], "timestamp": r["timestamp"]} for r in reversed(rows)]
        return {
            "ok": True, "status": "ok", "errorCode": "", "retryable": False,
            "effectiveProfile": eff,
            "session": {"id": sid, "title": str(meta["title"] or "未命名会话"), "source": meta["source"] or "", "message_count": int(meta["message_count"] or 0)},
            "messages": msgs,
        }
    except Exception as e:
        return {
            "ok": False, "error": str(e)[:120], "status": "error",
            "errorCode": "peer_error", "retryable": False,
            "effectiveProfile": eff, "messages": [],
        }
    finally:
        try:
            con and con.close()
        except Exception:
            pass


def create_app(upstream: str = "http://127.0.0.1:9120", *, redeem_limits: dict | None = None) -> FastAPI:
    up = urlsplit(upstream.rstrip("/"))
    base = f"{up.scheme}://{up.netloc}"
    ws_base = f"{'wss' if up.scheme == 'https' else 'ws'}://{up.netloc}"

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.client = httpx.AsyncClient(
            timeout=httpx.Timeout(120.0, connect=10.0), follow_redirects=False
        )
        app.state.client._cookies = _NoCookieJar()  # 不持有任何上游 cookie（见 _NoCookieJar）
        yield
        await app.state.client.aclose()

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    _ws_by_device: dict[str, set[WebSocket]] = {}

    # 邀请兑换限流（内存态；阈值可用 redeem_limits= 参数或 HERMES_HUB_REDEEM_* 环境变量覆盖）
    def _env_int(name: str, default: int) -> int:
        try:
            return int(os.environ.get(name, "") or default)
        except Exception:
            return default

    rl = {
        "ip": _env_int("HERMES_HUB_REDEEM_IP_LIMIT", 20),
        "global": _env_int("HERMES_HUB_REDEEM_GLOBAL_LIMIT", 100),
        "code": _env_int("HERMES_HUB_REDEEM_CODE_LIMIT", 5),
        "window": float(_env_int("HERMES_HUB_REDEEM_WINDOW", 600)),
    }
    if redeem_limits:
        for k, v in redeem_limits.items():
            if k in rl and v is not None:
                rl[k] = float(v) if k == "window" else int(v)
    _rl_redeem_ip = _WindowLimiter(rl["ip"], rl["window"])
    _rl_redeem_global = _WindowLimiter(rl["global"], rl["window"])
    _code_fails: dict[str, int] = {}  # code_hash -> 失败次数；达到 rl["code"] 即作废
    _code_fails_lock = threading.Lock()
    _observed: dict[str, str] = {}  # 最近观察到的公网 base（不落盘，除非已配对设备流量）

    # ---------- 访问门禁助手：设备门禁 + 来源校验（代理层真正执行） ----------
    def _netloc_of(u: str) -> str:
        try:
            return (urlsplit(u or "").netloc or "").lower()
        except Exception:
            return ""

    def _client_origin(request) -> tuple[str, str]:
        """浏览器侧看到的 (scheme, host)：Host 头 + 可信反代给的 X-Forwarded-Proto/Host。"""
        host = (request.headers.get("host") or getattr(request.url, "netloc", "") or "").strip()
        proto = (request.url.scheme or "http").lower()
        if proto == "ws":
            proto = "http"
        elif proto == "wss":
            proto = "https"
        if _from_trusted_proxy(request):
            xfh = (request.headers.get("x-forwarded-host") or "").split(",")[0].strip()
            if xfh:
                host = xfh
            xfp = (request.headers.get("x-forwarded-proto") or "").split(",")[0].strip().lower()
            if xfp in ("http", "https"):
                proto = xfp
        return proto, host

    def _origin_tuple(u: str | None):
        try:
            p = urlsplit(u or "")
            if p.scheme not in ("http", "https") or not p.hostname:
                return None
            port = p.port or (443 if p.scheme == "https" else 80)
            return (p.scheme.lower(), p.hostname.lower(), port)
        except Exception:
            return None

    def _origin_allowed(origin: str | None, request) -> bool:
        """浏览器来源必须与 Hub 自己的协议+主机+端口完全一致（不能只看 netloc）。"""
        got = _origin_tuple(origin)
        if got is None:
            return False
        scheme, host = _client_origin(request)
        if not host:
            return False
        try:
            hp = urlsplit("//" + host)
            if not hp.hostname:
                return False
            hport = hp.port or (443 if scheme == "https" else 80)
        except Exception:
            return False
        return got == (scheme, hp.hostname.lower(), hport)

    def _is_https(request) -> bool:
        return _client_origin(request)[0] == "https"

    def _write_allowed(request) -> bool:
        """写请求来源校验：带 Origin 必须同源；不带 Origin 时要求自定义头 X-Hub-Client
        （浏览器跨站请求无法在无预检情况下加自定义头，相当于防伪令牌）。"""
        origin = request.headers.get("origin")
        if origin is not None:
            return _origin_allowed(origin, request)
        return bool((request.headers.get("x-hub-client") or "").strip())

    def _refusal(kind: str, request, detail: str = "") -> None:
        _LOG.warning(
            "refused %s%s peer=%s host=%s",
            kind, (": " + detail) if detail else "", _peer_host(request),
            (request.headers.get("host") or "")[:80],
        )

    def _strip_hub_cookie(cookie_header: str) -> str:
        """不要把 Hub 的设备令牌透传给上游 gateway。"""
        parts = [p.strip() for p in (cookie_header or "").split(";") if p.strip()]
        return "; ".join(p for p in parts if not p.lower().startswith(PAIR_COOKIE.lower() + "="))

    def _issue_device(resp, token: str, request):
        """统一的设备 cookie 签发（/hub/pair 与 /hub/invite/redeem 共用同一套属性）。"""
        resp.set_cookie(
            PAIR_COOKIE, token, max_age=store.device_ttl_seconds(),
            httponly=True, samesite="lax", path="/", secure=_is_https(request),
        )
        resp.headers["Cache-Control"] = "no-store"
        return resp

    def _no_store(resp):
        resp.headers["Cache-Control"] = "no-store"
        resp.headers["Pragma"] = "no-cache"
        return resp

    _SENSITIVE_NO_STORE_PREFIXES = (
        "/hub/peers/", "/hub/peer/", "/hub/devices", "/hub/invites", "/hub/diagnostics",
    )

    @app.middleware("http")
    async def _no_store_sensitive(request: Request, call_next):
        """敏感接口（多机聚合/对端配置/设备/邀请）一律不允许浏览器或中间层缓存，含错误分支。"""
        resp = await call_next(request)
        path = request.url.path
        if path.startswith(_SENSITIVE_NO_STORE_PREFIXES) or path in ("/hub/peers", "/hub/peer"):
            resp.headers["Cache-Control"] = "no-store"
            resp.headers.setdefault("Pragma", "no-cache")
        return resp

    def _note_observed(request) -> None:
        """记住最近一次经公网隧道访问时的对外地址（X-Forwarded-Proto/Host）。"""
        if not _from_trusted_proxy(request):
            return
        xfh = (request.headers.get("x-forwarded-host") or "").split(",")[0].strip()
        if not xfh:
            return
        proto = (request.headers.get("x-forwarded-proto") or "").split(",")[0].strip().lower()
        if proto not in ("http", "https"):
            proto = "https"
        cand = store.normalize_base(f"{proto}://{xfh}")
        if not cand:
            return
        # 未配对流量不采信 X-Forwarded-Host：否则匿名请求能用 Host 头把邀请链接投毒
        try:
            if not _device_from_cookie(request.cookies.get(PAIR_COOKIE) or ""):
                return
        except Exception:
            return
        _observed["base"] = cand
        if _observed.get("persisted") == cand:
            return
        _observed["persisted"] = cand
        try:
            store.set_public_url(cand)
        except Exception:
            pass

    def _admin_deny() -> JSONResponse:
        # 不暴露存在：非本机直连一律 404
        return JSONResponse({"detail": "Not Found"}, status_code=404, headers={"Cache-Control": "no-store"})

    def _admin_base(request) -> str:
        host = (request.headers.get("host") or "").strip()
        default = f"http://{host}" if host else None
        return store.public_base(observed=_observed.get("base"), default=default)

    def _device_from_cookie(tok: str):
        return store.verify_token(tok) if tok else None

    def _drop_ws(did: str, ws: WebSocket) -> None:
        conns = _ws_by_device.get(did)
        if conns:
            conns.discard(ws)
            if not conns:
                _ws_by_device.pop(did, None)

    # ---------- Hub 自有端点 ----------
    @app.get("/hub/health")
    async def health():
        upstream_ok = False
        try:
            r = await app.state.client.get(f"{base}/api/status", timeout=4.0)
            upstream_ok = r.status_code == 200
        except Exception:
            pass
        body = {
            "ok": True, "name": "hermes-hub", "version": __version__,
            "hub": True, "upstream": "configured", "upstream_ok": upstream_ok,
            "machine": platform.node() or "Hermes",
            "policy": policy.policy_summary(),
        }
        # 供手机端局域网扫描（file:// / resource:// 页面跨域读取 /hub/health）
        return JSONResponse(body, headers={
            "Access-Control-Allow-Origin": "*",
            "Access-Control-Allow-Methods": "GET, OPTIONS",
            "Cache-Control": "no-store",
        })

    # 配对码只有 6 位且走公网隧道：同一来源 10 分钟内错 10 次就锁一会，防穷举
    _pair_fails: dict[str, list[float]] = {}
    _pair_fails_global: list[float] = []
    _PAIR_FAIL_LIMIT = 10
    _PAIR_FAIL_GLOBAL_LIMIT = int(os.environ.get("HERMES_HUB_PAIR_GLOBAL_LIMIT", "60") or 60)
    _PAIR_FAIL_WINDOW = 600.0
    # 未配对也能直接打账号密码登录接口后，Hub 自己按真实客户端 IP 限速（上游看到的都是 127.0.0.1，分不出来）
    _login_limiter = _WindowLimiter(int(os.environ.get("HERMES_HUB_LOGIN_LIMIT", "20") or 20), 600.0)

    @app.post("/hub/pair")
    async def pair(payload: dict, request: Request):
        if not _write_allowed(request):
            _refusal("pair_origin", request)
            return _no_store(JSONResponse({"ok": False, "error": "bad_origin"}, status_code=403))
        # 限流桶按真实客户端 IP（cloudflared 下 peer 全是 127.0.0.1，不能拿它当键）
        ip = _client_ip(request)
        now = time.time()
        fails = [t for t in _pair_fails.get(ip, []) if now - t < _PAIR_FAIL_WINDOW]
        if len(fails) >= _PAIR_FAIL_LIMIT:
            ra = max(1, int(math.ceil(_PAIR_FAIL_WINDOW - (now - fails[0]))))
            return _no_store(JSONResponse(
                {"ok": False, "error": "rate_limited", "detail": "配对码错误次数过多，请 10 分钟后再试，或在电脑上重新生成配对码"},
                status_code=429, headers={"Retry-After": str(ra)},
            ))
        # 全局失败闸：防换 IP 轮流穷举（配合每 IP 限流）
        _pair_fails_global[:] = [t for t in _pair_fails_global if now - t < _PAIR_FAIL_WINDOW]
        if len(_pair_fails_global) >= _PAIR_FAIL_GLOBAL_LIMIT:
            return _no_store(JSONResponse(
                {"ok": False, "error": "rate_limited", "detail": "配对失败次数过多，请 10 分钟后再试"},
                status_code=429, headers={"Retry-After": str(int(_PAIR_FAIL_WINDOW))},
            ))
        code = str(payload.get("code") or "").strip()
        name = str(payload.get("name") or "phone").strip()[:32] or "phone"
        if not store.verify_pair(code):
            fails.append(now)
            _pair_fails[ip] = fails
            _pair_fails_global.append(now)
            if len(_pair_fails) > 2000:  # 桶别无限长大：偶发清理过期键
                for _k in [k for k, v in list(_pair_fails.items()) if not any(now - t < _PAIR_FAIL_WINDOW for t in v)]:
                    _pair_fails.pop(_k, None)
            return _no_store(JSONResponse(
                {"ok": False, "error": "bad_pair_code", "detail": "配对码错误或已过期"}, status_code=403,
            ))
        _pair_fails.pop(ip, None)
        dev, token = store.create_device(name)
        resp = JSONResponse({"ok": True, "device": {"id": dev["id"], "name": dev["name"]}})
        return _issue_device(resp, token, request)

    # ---------- 一次性邀请：本机管理端点（严格本机直连，经代理一律 404） ----------
    def _admin_guard(request: Request):
        return None if _is_local_admin(request) else _admin_deny()

    @app.post("/hub/invites")
    async def invites_create(request: Request):
        deny = _admin_guard(request)
        if deny is not None:
            return deny
        try:
            payload = await request.json()
        except Exception:
            payload = {}
        if not isinstance(payload, dict):
            payload = {}
        ttl = None
        raw_ttl = payload.get("ttl")
        if raw_ttl is not None and raw_ttl != "":
            try:
                ttl = int(float(raw_ttl))
            except Exception:
                return _no_store(JSONResponse(
                    {"ok": False, "error": "bad_ttl", "detail": "ttl 必须是秒数（120-600）"}, status_code=400,
                ))
        name_hint = str(payload.get("name_hint") or "").strip()[:40]
        # 可选：顺手把对外地址写进 state.public_url（下发给手机用的就是它）
        pub_in = payload.get("public_url")
        if isinstance(pub_in, str) and pub_in.strip():
            if not store.normalize_base(pub_in):
                return _no_store(JSONResponse(
                    {"ok": False, "error": "bad_public_url", "detail": "public_url 必须是 http(s)://host[:port]"}, status_code=400,
                ))
            store.set_public_url(pub_in)
        inv = store.create_invite(ttl=ttl, name_hint=name_hint, created_by="local")
        pub = _admin_base(request)
        url = f"{pub}/hub/login#invite={inv['token']}"
        code_url = f"{pub}/hub/login#invite={inv['code']}"
        return _no_store(JSONResponse({
            "ok": True, "id": inv["id"], "url": url, "token": inv["token"], "code": inv["code"],
            "code_url": code_url, "expires_in": inv["ttl"], "expires": inv["expires"],
            "name_hint": inv["name_hint"], "local_only": True,
        }))

    @app.get("/hub/invites")
    async def invites_list(request: Request):
        deny = _admin_guard(request)
        if deny is not None:
            return deny
        return _no_store(JSONResponse({"ok": True, "invites": store.list_invites(), "now": time.time()}))

    @app.delete("/hub/invites/{iid}")
    async def invites_delete(iid: str, request: Request):
        deny = _admin_guard(request)
        if deny is not None:
            return deny
        if not store.revoke_invite(iid):
            return _no_store(JSONResponse({"ok": False, "error": "not_found", "detail": "邀请不存在"}, status_code=404))
        return _no_store(JSONResponse({"ok": True, "id": iid}))

    @app.get("/hub/invites/{iid}/qr.svg")
    async def invite_qr(iid: str, request: Request, token: str | None = None, code: str | None = None):
        deny = _admin_guard(request)
        if deny is not None:
            return deny
        if not store.invite_exists(iid):
            return _no_store(JSONResponse({"ok": False, "error": "not_found", "detail": "邀请不存在"}, status_code=404))
        secret = ""
        if token and store.verify_invite_secret(iid, token=token):
            secret = token.strip()
        elif code and store.verify_invite_secret(iid, code=code):
            secret = store.normalize_invite_code(code)
        if not secret:
            # state 只存 sha256，服务端无法重建邀请链接，必须由调用方带上 token 或 code
            return _no_store(JSONResponse({
                "ok": False, "error": "secret_required",
                "detail": "需要 ?token=<token> 或 ?code=<短码>（服务端只存哈希，无法自行重建邀请链接）",
            }, status_code=400))
        url = f"{_admin_base(request)}/hub/login#invite={secret}"
        svg = qr.qr_svg(url)
        if svg is None:
            return _no_store(JSONResponse({
                "ok": False, "error": "qr_unavailable",
                "detail": "服务端未安装 qrcode 库，无法生成二维码；请直接复制邀请链接或用 CLI --qr-svg",
            }, status_code=503))
        data = svg.encode("utf-8") if isinstance(svg, str) else svg
        return Response(content=data, media_type="image/svg+xml",
                        headers={"Cache-Control": "no-store", "Pragma": "no-cache"})

    # ---------- 公网兑换：无需登录，凭邀请 token/短码换设备 cookie ----------
    def _redeem_fail(status: int, error: str, detail: str, headers: dict | None = None):
        return _no_store(JSONResponse({"ok": False, "error": error, "detail": detail},
                                      status_code=status, headers=headers or {}))

    @app.post("/hub/invite/redeem")
    async def invite_redeem(request: Request):
        if not _write_allowed(request):
            _refusal("redeem_origin", request)
            return _redeem_fail(403, "bad_origin", "请求来源不对")
        ip = _client_ip(request)
        now = time.time()
        wait = max(_rl_redeem_global.retry_after("all", now), _rl_redeem_ip.retry_after("ip:" + ip, now))
        if wait > 0:
            return _redeem_fail(429, "rate_limited", "尝试过于频繁，请稍后再试",
                                {"Retry-After": str(wait)})
        try:
            payload = await request.json()
        except Exception:
            payload = None
        if not isinstance(payload, dict):
            return _redeem_fail(400, "bad_request", "请求格式不对")

        raw_token = payload.get("token")
        raw_code = payload.get("code")
        name = str(payload.get("name") or "").strip()[:32]
        token = raw_token.strip() if isinstance(raw_token, str) else ""
        code = store.normalize_invite_code(raw_code) if isinstance(raw_code, str) else ""
        if not token and not code:
            return _redeem_fail(400, "bad_request", "缺少邀请令牌或邀请码")
        if token and not _INVITE_TOKEN_RE.match(token):
            return _redeem_fail(400, "bad_request", "邀请链接格式不对")
        if code and not _INVITE_CODE_RE.match(code):
            return _redeem_fail(400, "bad_request", "邀请码应为 8 位字母数字（不含 0/1/I/L/O）")

        # 格式合法的尝试才计数（每次尝试都占配额，防穷举）
        _rl_redeem_global.hit("all", now)
        _rl_redeem_ip.hit("ip:" + ip, now)

        ck = hashlib.sha256(code.encode("utf-8")).hexdigest() if code else ""
        if ck:
            with _code_fails_lock:
                burned = _code_fails.get(ck, 0) >= int(rl["code"])
            if burned:
                return _redeem_fail(410, "invite_burned", "该邀请码失败次数过多，已作废，请在电脑上重新生成")

        try:
            dev, dev_token = store.consume_invite(token=token or None, code=code or None, name=name or None)
        except store.InviteUsed:
            return _redeem_fail(410, "invite_used", "邀请已被使用，请在电脑上重新生成")
        except store.InviteExpired:
            return _redeem_fail(410, "invite_expired", "邀请已过期，请在电脑上重新生成")
        except store.InviteInvalid:
            if ck:
                with _code_fails_lock:
                    _code_fails[ck] = _code_fails.get(ck, 0) + 1
            return _redeem_fail(403, "invite_invalid", "邀请无效或已被撤销")

        if ck:
            with _code_fails_lock:
                _code_fails.pop(ck, None)
        resp = JSONResponse({"ok": True, "device": {"id": dev["id"], "name": dev["name"]}})
        return _issue_device(resp, dev_token, request)

    def _device(request: Request):
        tok = request.cookies.get(PAIR_COOKIE) or ""
        return store.verify_token(tok) if tok else None

    @app.get("/hub/me")
    async def me(request: Request):
        d = _device(request)
        return {"paired": bool(d), "device": {"id": d["id"], "name": d["name"], "expires": d.get("expires")} if d else None}

    # ---------- 分块上传会话（P2 大文件断点续传；Hub 自有端点，不参与 policy 路由白名单） ----------
    # 会话存 HERMES_HUB_HOME/uploads/<upload_id>/（meta.json + data.part）；完成时用调用者自己的
    # （剥掉 Hub 设备 cookie 的）Cookie 把 data.part 流式转发上游 /api/files/upload-stream。
    uploads_store = uploads.UploadStore(store.hub_home)
    app.state.uploads_store = uploads_store
    _rl_upload_create = _WindowLimiter(
        _env_int("HERMES_HUB_UPLOAD_CREATE_LIMIT", uploads.DEFAULT_CREATE_LIMIT),
        float(_env_int("HERMES_HUB_UPLOAD_CREATE_WINDOW", int(uploads.DEFAULT_CREATE_WINDOW))),
    )

    def _upload_err(exc: "uploads.UploadError") -> JSONResponse:
        return _no_store(JSONResponse(exc.payload(), status_code=exc.status))

    def _upload_guard(request: Request, *, write: bool) -> tuple[dict | None, JSONResponse | None]:
        """设备 cookie 必填（不匿名）；写请求带 Origin 时必须同源（规则同代理层）。"""
        d = _device(request)
        if not d:
            return None, _no_store(JSONResponse(
                {"error": "device_unpaired", "detail": "这台设备还没配对，请先在 /hub/login 配对"},
                status_code=401,
            ))
        if write and not _write_allowed(request):
            _refusal("upload_write", request)
            return None, _no_store(JSONResponse({"error": "bad_origin"}, status_code=403))
        return d, None

    _PROFILE_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")

    @app.post("/hub/uploads")
    async def uploads_create(request: Request):
        dev, deny = _upload_guard(request, write=True)
        if deny is not None:
            return deny
        try:
            payload = json.loads(await request.body() or b"null")
        except Exception:
            payload = None
        if not isinstance(payload, dict):
            return _no_store(JSONResponse({"error": "bad_json", "detail": "请求体需要 JSON 对象 {name, size, mime?}"}, status_code=400))
        ra = _rl_upload_create.retry_after(dev["id"])
        if ra:
            return _no_store(JSONResponse(
                {"error": "rate_limited", "detail": "创建上传会话过于频繁，请稍后再试", "retry_after": ra},
                status_code=429, headers={"Retry-After": str(ra)},
            ))
        try:
            res = await asyncio.to_thread(
                uploads_store.create,
                name=payload.get("name"), size=payload.get("size"),
                mime=payload.get("mime"), device_id=dev["id"],
            )
        except uploads.UploadError as exc:
            return _upload_err(exc)
        _rl_upload_create.hit(dev["id"])
        return _no_store(JSONResponse(res))

    @app.put("/hub/uploads/{upload_id}/chunk")
    async def uploads_chunk(upload_id: str, request: Request):
        dev, deny = _upload_guard(request, write=True)
        if deny is not None:
            return deny
        raw_off = str(request.query_params.get("offset") or "").strip()
        if not raw_off:
            return _upload_err(uploads.UploadError(400, "bad_offset", detail="缺少 offset 查询参数"))
        if not re.fullmatch(r"[0-9]{1,18}", raw_off):
            return _upload_err(uploads.UploadError(400, "bad_offset", detail="offset 必须是非负整数"))
        offset = int(raw_off)
        clen: int | None = None
        raw_cl = request.headers.get("content-length")
        if raw_cl is not None:
            try:
                clen = int(raw_cl)
            except (TypeError, ValueError):
                clen = None
        try:
            res = await uploads_store.append_chunk(
                upload_id, dev["id"], offset, request.stream(), content_length=clen,
            )
        except uploads.UploadError as exc:
            return _upload_err(exc)
        return _no_store(JSONResponse(res))

    @app.get("/hub/uploads/{upload_id}")
    async def uploads_status(upload_id: str, request: Request):
        dev, deny = _upload_guard(request, write=False)
        if deny is not None:
            return deny
        try:
            res = await asyncio.to_thread(uploads_store.status, upload_id, dev["id"])
        except uploads.UploadError as exc:
            return _upload_err(exc)
        return _no_store(JSONResponse(res))

    @app.delete("/hub/uploads/{upload_id}")
    async def uploads_delete(upload_id: str, request: Request):
        dev, deny = _upload_guard(request, write=True)
        if deny is not None:
            return deny
        try:
            res = await asyncio.to_thread(uploads_store.delete, upload_id, dev["id"])
        except uploads.UploadError as exc:
            return _upload_err(exc)
        return _no_store(JSONResponse(res))

    @app.post("/hub/uploads/{upload_id}/complete")
    async def uploads_complete(upload_id: str, request: Request):
        dev, deny = _upload_guard(request, write=True)
        if deny is not None:
            return deny
        raw = await request.body()
        payload: dict = {}
        if raw:
            try:
                payload = json.loads(raw)
            except Exception:
                payload = None
            if not isinstance(payload, dict):
                return _no_store(JSONResponse({"error": "bad_json"}, status_code=400))
        target = payload.get("path")
        if target is None:
            target = request.query_params.get("path")
        profile = payload.get("profile") if payload.get("profile") is not None else request.query_params.get("profile")
        overwrite = payload.get("overwrite", True)
        if not isinstance(overwrite, bool):
            return _no_store(JSONResponse({"error": "bad_overwrite", "detail": "overwrite 必须是布尔值"}, status_code=400))
        if profile is not None and (not isinstance(profile, str) or not _PROFILE_RE.fullmatch(profile)):
            return _no_store(JSONResponse({"error": "bad_profile", "detail": "profile 参数非法"}, status_code=400))
        try:
            target_path = uploads.validate_target_path(target)
        except uploads.UploadError as exc:
            return _upload_err(exc)

        # 同一会话的 complete 与 chunk 串行：转发期间 data.part 不能被改写
        async with uploads_store.session_lock(upload_id):
            try:
                d, meta = uploads_store.ready_for_complete(upload_id, dev["id"])
            except uploads.UploadError as exc:
                return _upload_err(exc)
            cookie = _strip_hub_cookie(request.headers.get("cookie") or "")
            try:
                status, body, ctype = await uploads.forward_complete(
                    client=app.state.client,
                    upstream_base=base,
                    netloc=up.netloc,
                    origin=base,
                    part_path=uploads_store.part_path(d),
                    name=meta["name"],
                    mime=meta.get("mime") or "application/octet-stream",
                    target_path=target_path,
                    profile=profile,
                    cookie_header=cookie,
                    overwrite=overwrite,
                    user_agent=request.headers.get("user-agent"),
                )
            except httpx.HTTPError as exc:
                return _no_store(JSONResponse(
                    {"error": "upstream_unreachable", "detail": str(exc)}, status_code=502,
                ))
            if 200 <= status < 300:
                # 成功才删临时目录；失败保留会话，可重试 complete 或 DELETE 取消
                await asyncio.to_thread(uploads_store.purge, d)
            return Response(
                content=body, status_code=status,
                headers={
                    "content-type": ctype or "application/json",
                    "Cache-Control": "no-store", "Pragma": "no-cache",
                },
            )

    # ---------- 分块读（P2 大文件读取；Hub 自有端点，不参与 policy 路由白名单） ----------
    # 设备 cookie 必填；用调用者自己的（剥掉 Hub 设备 cookie 的）Cookie + Range 转发上游
    # /api/files/download，把 [offset, offset+limit) 这窗口以 base64 分块返回，带 next_offset/eof/total_size。
    @app.get("/hub/files/read-chunk")
    async def files_read_chunk(request: Request):
        if not _device(request):
            return _no_store(JSONResponse(
                {"ok": False, "error": "device_unpaired", "detail": "这台设备还没配对，请先在 /hub/login 配对"},
                status_code=401,
            ))
        try:
            target = file_chunks.validate_path(request.query_params.get("path"))
            offset = file_chunks.validate_offset(request.query_params.get("offset"))
            limit = file_chunks.validate_limit(request.query_params.get("limit"))
            profile = file_chunks.validate_profile(request.query_params.get("profile"))
        except file_chunks.ChunkError as exc:
            return _no_store(JSONResponse(exc.payload(), status_code=exc.status))
        cookie = _strip_hub_cookie(request.headers.get("cookie") or "")
        try:
            payload = await file_chunks.fetch_chunk(
                client=app.state.client,
                upstream_base=base,
                netloc=up.netloc,
                origin=base,
                path=target,
                offset=offset,
                limit=limit,
                profile=profile,
                cookie_header=cookie,
                user_agent=request.headers.get("user-agent"),
            )
        except file_chunks.ChunkError as exc:
            return _no_store(JSONResponse(exc.payload(), status_code=exc.status))
        except httpx.HTTPError as exc:
            return _no_store(JSONResponse(
                {"ok": False, "error": "upstream_unreachable", "detail": str(exc)}, status_code=502,
            ))
        return _no_store(JSONResponse(payload))


    # ---------- 双机只读聚合 ----------
    @app.get("/hub/peer/sessions")
    async def peer_sessions(request: Request):
        if not _peer_token_ok(request):
            raise HTTPException(status_code=403, detail="forbidden")
        q = request.query_params.get("q") or ""
        profile = request.query_params.get("profile") or "default"
        try:
            limit = int(request.query_params.get("limit") or "12")
        except ValueError:
            limit = 12
        return JSONResponse(_peer_sessions_data(q, profile, limit))

    @app.get("/hub/peer/sessions/{sid}/messages")
    async def peer_messages(sid: str, request: Request):
        if not _peer_token_ok(request):
            raise HTTPException(status_code=403, detail="forbidden")
        try:
            limit = int(request.query_params.get("limit") or "200")
        except ValueError:
            limit = 200
        profile = request.query_params.get("profile") or "default"
        return JSONResponse(_peer_messages_data(sid, limit, profile))

    async def _upstream_session_ok(request: Request) -> bool | None:
        """用调用者自己的 Cookie 探上游 /api/sessions：True 已登录 / False 未登录 / None 无法确认。"""
        cookie = _strip_hub_cookie(request.headers.get("cookie") or "")
        if not cookie:
            return False
        try:
            r = await app.state.client.get(
                f"{base}/api/sessions", params={"limit": 1},
                headers={"Host": up.netloc, "Accept": "application/json", "Cookie": cookie},
                timeout=4.0,
            )
        except Exception:
            return None
        if r.status_code == 200:
            return True
        if r.status_code in (401, 403):
            return False
        return None

    async def _aggregate_guard(request: Request):
        if not _device(request):
            raise HTTPException(status_code=401, detail="未配对")
        ok = await _upstream_session_ok(request)
        if ok is True:
            return
        if ok is False:
            raise HTTPException(status_code=401, detail="登录已失效，请重新登录后再查看其他电脑的会话")
        raise HTTPException(status_code=503, detail="无法确认当前登录状态（网关不可达或不支持），多机聚合已停用")

    @app.get("/hub/peers/sessions")
    async def peers_sessions(request: Request):
        await _aggregate_guard(request)
        q = request.query_params.get("q") or ""
        try:
            limit = int(request.query_params.get("limit") or "8")
        except ValueError:
            limit = 8
        cfg = _peer_cfg()
        token = cfg.get("token") or ""
        peers = cfg.get("peers") or []
        if not peers:
            return JSONResponse({
                "ok": True, "peers": [],
                "status": "unconfigured", "errorCode": "peers_not_configured", "retryable": False,
            })

        async def one(peer: dict) -> dict:
            # effectiveProfile 只由对端配置决定；请求方 apiFetch 附带的本地 profile 一律忽略。
            eff = _peer_profile(peer.get("profile"))
            if not token:
                return _peer_list_result(
                    peer, ok=False, status="unconfigured", error_code="peer_token_unconfigured",
                    retryable=False, error="peer token not configured",
                )
            if not _peer_url_ok(peer["url"]):
                return _peer_list_result(
                    peer, ok=False, status="unconfigured", error_code="peer_config_invalid",
                    retryable=False, error="peer url must be https or a private-network address",
                )
            url = peer["url"] + "/hub/peer/sessions"
            try:
                async with httpx.AsyncClient(timeout=httpx.Timeout(6.0, connect=2.0)) as c:
                    r = await c.get(
                        url,
                        params={"q": q, "limit": limit, "profile": eff},
                        headers={"X-Hub-Peer-Token": token},
                    )
            except Exception as e:
                status, code, retryable, err = _peer_exception_result(e)
                return _peer_list_result(
                    peer, ok=False, status=status, error_code=code, retryable=retryable,
                    error=_peer_redact(err, token, 200),
                )
            if r.status_code != 200:
                status, code, retryable, err = _peer_http_failure(r.status_code)
                return _peer_list_result(
                    peer, ok=False, status=status, error_code=code, retryable=retryable,
                    error=_peer_redact(err, token, 200),
                )
            j = _peer_parse_json(r)
            if j is None:
                return _peer_list_result(
                    peer, ok=False, status="unsupported", error_code="peer_unsupported",
                    retryable=False, error="peer response is not valid JSON",
                )
            if not bool(j.get("ok")):
                status, code, retryable, err = _peer_remote_failure(j)
                return _peer_list_result(
                    peer, ok=False, status=status, error_code=code,
                    retryable=retryable, error=_peer_redact(err, token, 200),
                )
            sessions = j.get("sessions")
            return _peer_list_result(
                peer, ok=True, sessions=sessions if isinstance(sessions, list) else [],
                status="ok", error_code="", retryable=False, error="",
            )

        results = await asyncio.gather(*[one(p) for p in peers])
        return JSONResponse({"ok": True, "peers": list(results)})

    @app.get("/hub/peers/sessions/{peer_id}/messages")
    async def peers_messages(peer_id: str, request: Request):
        await _aggregate_guard(request)
        sid = request.query_params.get("sid") or ""
        if not _PEER_SID_RE.match(sid):
            raise HTTPException(status_code=400, detail="bad sid")
        cfg = _peer_cfg()
        token = cfg.get("token") or ""
        peers = cfg.get("peers") or []
        # 新端按稳定 peerId 取；旧客户端按名称取仅在该名称唯一时兼容，重名绝不猜。
        peer = next((p for p in peers if p.get("peerId") == peer_id), None)
        if not peer:
            by_name = [p for p in peers if p.get("name") == peer_id]
            if len(by_name) == 1:
                peer = by_name[0]
            elif len(by_name) > 1:
                return JSONResponse(_peer_error_payload(
                    peer_id, "error", "peer_ambiguous", False,
                    detail="peer id required: duplicate peer name", secret=token,
                    extra={"peers": [{"peerId": p.get("peerId"), "name": p.get("name")} for p in by_name]},
                ), status_code=409)
        if not peer:
            return JSONResponse(_peer_error_payload(
                peer_id, "unconfigured", "peer_not_configured", False, detail="peer not found", secret=token,
            ), status_code=404)
        eff = _peer_profile(peer.get("profile"))
        if not token:
            return JSONResponse(_peer_error_payload(
                peer, "unconfigured", "peer_token_unconfigured", False,
                detail="peer token not configured", secret=token,
            ), status_code=503)
        if not _peer_url_ok(peer["url"]):
            return JSONResponse(_peer_error_payload(
                peer, "unconfigured", "peer_config_invalid", False,
                detail="peer url must be https or a private-network address", secret=token,
            ), status_code=400)
        try:
            async with httpx.AsyncClient(timeout=httpx.Timeout(8.0, connect=2.0)) as c:
                r = await c.get(
                    peer["url"] + f"/hub/peer/sessions/{sid}/messages",
                    params={"profile": eff},
                    headers={"X-Hub-Peer-Token": token},
                )
        except Exception as e:
            status, code, retryable, err = _peer_exception_result(e)
            return JSONResponse(_peer_error_payload(
                peer, status, code, retryable, detail=err, secret=token,
            ), status_code=502)
        if r.status_code != 200:
            status, code, retryable, err = _peer_http_failure(r.status_code)
            return JSONResponse(_peer_error_payload(
                peer, status, code, retryable, detail=f"peer HTTP {r.status_code}", secret=token,
            ), status_code=502)
        j = _peer_parse_json(r)
        if j is None:
            return JSONResponse(_peer_error_payload(
                peer, "unsupported", "peer_unsupported", False,
                detail="peer response is not valid JSON", secret=token,
            ), status_code=502)
        body = dict(j)
        body.update(_peer_meta(peer))
        if j.get("ok"):
            body.update({"ok": True, "status": "ok", "errorCode": "", "retryable": False})
            body.setdefault("error", "")
            body.setdefault("messages", [])
        else:
            status, code, retryable, err = _peer_remote_failure(j)
            err = _peer_redact(err, token, 120)
            body.update({
                "ok": False, "status": status, "errorCode": code,
                "retryable": bool(retryable), "error": err, "detail": err,
            })
            body.setdefault("messages", [])
        for _k in ("error", "detail"):
            if isinstance(body.get(_k), str):
                body[_k] = _peer_redact(body[_k], token, 200)
        return JSONResponse(body)

    @app.get("/hub/devices")
    async def devices(request: Request):
        d = _device(request)
        admin = _is_local_admin(request)
        if not d and not admin:
            raise HTTPException(status_code=401, detail="未配对")
        rows = store.list_devices()
        if not admin:
            # 手机端只看得到自己这台；其余设备在电脑上管理（本机直连 127.0.0.1:9119 或设 HERMES_HUB_ADMIN_TOKEN）
            rows = [x for x in rows if x.get("id") == (d or {}).get("id")]
        return {"devices": [
            {"id": x["id"], "name": x["name"], "created": x.get("created"), "last_seen": x.get("last_seen"),
             "expires": x.get("expires"), "self": bool(d) and x.get("id") == d.get("id")}
            for x in rows
        ]}

    @app.delete("/hub/devices/{did}")
    async def del_device(did: str, request: Request):
        d = _device(request)
        admin = _is_local_admin(request)
        if not d and not admin:
            raise HTTPException(status_code=401, detail="未配对")
        if not admin:
            # 手机只能撤销自己；跨设备管理是电脑本机管理操作（复用 _is_local_admin 校验）
            if d.get("id") != did:
                raise HTTPException(status_code=403, detail="只能解除本机配对；其他设备请在电脑上管理")
            if not _write_allowed(request):
                _refusal("device_delete_origin", request)
                return JSONResponse({"error": "bad_origin"}, status_code=403)
        ok = store.revoke(did)
        if ok:
            # 撤销后立刻踢掉该设备已经连上的 WS（否则旧连接还能继续读事件）
            for w in list(_ws_by_device.get(did, set())):
                try:
                    await w.close(code=1008, reason="device revoked")
                except Exception:
                    pass
        return {"ok": ok}

    # ---------- 发布/诊断体检（脱敏：不含 token/hash/cookie/路径/上游 URL/聊天正文） ----------
    def _diag_guard(request: Request):
        """已配对设备 cookie 或本机直连管理（无代理头）才放行。"""
        if _device(request) or _is_local_admin(request):
            return None
        return _no_store(JSONResponse(
            {"error": "unauthorized", "detail": "需要已配对设备或本机管理权限"}, status_code=401,
        ))

    async def _gateway_status_snapshot(request: Request) -> dict:
        """调上游 /api/status 取脱敏快照（透传非 Hub cookie）；失败返回 {"ok": False}，绝不抛错。"""
        try:
            headers = {"Host": up.netloc, "Accept": "application/json"}
            c = _strip_hub_cookie(request.headers.get("cookie") or "")
            if c:
                headers["Cookie"] = c
            r = await app.state.client.get(f"{base}/api/status", headers=headers, timeout=4.0)
            if r.status_code != 200:
                return {"ok": False}
            safe = policy.sanitize_gateway_status(r.json())
            safe["ok"] = True
            return safe
        except Exception:
            return {"ok": False}

    def _doctor_payload(gw: dict) -> dict:
        try:
            devices = store.list_devices()
        except Exception:
            devices = []
        try:
            invites_active = sum(1 for i in store.list_invites() if i.get("status") == "pending")
        except Exception:
            invites_active = 0
        gok = bool(gw.get("ok"))
        return {
            "ok": True,
            "name": "hermes-hub",
            "hub_version": __version__,
            "time": policy.now_iso(),
            "upstream_ok": gok,
            "upstream_configured": True,
            "devices_count": len(devices),
            "invites_active": invites_active,
            "policy": policy.policy_summary(),
            "python_version": platform.python_version(),
            "data": policy.data_health(store.hub_home()),
            "gateway_version": gw.get("version") if gok else None,
            "gateway": {k: v for k, v in gw.items() if k != "ok"} if gok else None,
        }

    @app.get("/hub/doctor")
    async def hub_doctor(request: Request):
        deny = _diag_guard(request)
        if deny is not None:
            return deny
        gw = await _gateway_status_snapshot(request)
        return _no_store(JSONResponse(_doctor_payload(gw)))

    @app.get("/hub/diagnostics")
    async def hub_diagnostics(request: Request):
        deny = _diag_guard(request)
        if deny is not None:
            return deny
        gw = await _gateway_status_snapshot(request)
        body = _doctor_payload(gw)
        try:
            names = [str(d.get("name") or "")[:60] for d in store.list_devices()]
        except Exception:
            names = []
        body["config"] = {
            "policy": policy.policy_summary(),
            "rpc_allow": sorted(policy.RPC_ALLOW),
            "rpc_future": sorted(policy.RPC_FUTURE),
            "strict_mutate_ops": sorted(policy.MUTATE_OPS_ALLOWED),
            "route_rules": policy.route_rules_summary(),
            "devices": names,
            "audit_log_bytes": policy.audit_size(),
        }
        fname = "hub-diagnostics-" + time.strftime("%Y%m%d-%H%M%S") + ".json"
        return Response(
            content=json.dumps(body, ensure_ascii=False, indent=2),
            media_type="application/json",
            headers={
                "Content-Disposition": f'attachment; filename="{fname}"',
                "Cache-Control": "no-store",
                "Pragma": "no-cache",
            },
        )

    # ---------- WebSocket 代理 ----------
    @app.websocket("/api/ws")
    async def ws_proxy(ws: WebSocket):
        # 代理层自己校验：Origin 必须是 Hub 来源 + 设备 cookie 有效；不依赖上游登录页
        if not _origin_allowed(ws.headers.get("origin"), ws):
            await ws.close(code=1008, reason="bad origin")
            return
        dev = _device_from_cookie(ws.cookies.get(PAIR_COOKIE) or "")
        if not dev:
            await ws.close(code=1008, reason="device unpaired")
            return
        await ws.accept()
        did = dev["id"]
        _ws_by_device.setdefault(did, set()).add(ws)
        qs = ws.url.query
        target = f"{ws_base}/api/ws" + (f"?{qs}" if qs else "")
        headers = {"Host": up.netloc, "Origin": base}
        c = ws.headers.get("cookie")
        c = _strip_hub_cookie(c or "")
        if c:
            headers["Cookie"] = c
        ua = ws.headers.get("user-agent")
        if ua:
            headers["User-Agent"] = ua
        try:
            async with websockets.connect(
                target, additional_headers=headers, max_size=2 ** 24, open_timeout=15
            ) as upconn:
                send_lock = asyncio.Lock()

                async def _ws_send_text(s: str):
                    async with send_lock:
                        await ws.send_text(s)

                async def c2u():
                    try:
                        while True:
                            msg = await ws.receive()
                            if msg.get("type") == "websocket.disconnect":
                                return
                            data = msg.get("bytes")
                            if data is not None:
                                # 二进制帧原样转发（不解析，也不受 RPC 白名单影响）
                                await upconn.send(data)
                                continue
                            text = msg.get("text")
                            if text is None:
                                continue
                            mode = policy.rpc_mode()
                            if mode == "off":
                                # 默认 off：零变化，原样转发、不解析
                                await upconn.send(text)
                                continue
                            # 大帧（file.attach 等）丢线程解析，避免卡事件循环
                            if len(text) >= policy.BIG_FRAME_BYTES:
                                dec = await asyncio.to_thread(policy.inspect_rpc, text)
                            else:
                                dec = policy.inspect_rpc(text)
                            if dec is None:
                                # 无 method 的响应帧 / 非 JSON / 超限跳过 → 直接转发
                                await upconn.send(text)
                                continue
                            policy.audit_rpc(mode, dec)
                            if dec["allowed"] or mode != "enforce":
                                await upconn.send(text)
                            elif dec.get("reply") is not None:
                                await _ws_send_text(json.dumps(
                                    dec["reply"], ensure_ascii=False, separators=(",", ":")
                                ))
                            # 被拒且无 id 的通知：静默丢弃，不转发；连接保持不断
                    except Exception:
                        return

                async def u2c():
                    try:
                        async for m in upconn:
                            await _ws_send_text(m if isinstance(m, str) else m.decode("utf-8", "replace"))
                    except Exception:
                        return

                tasks = [asyncio.create_task(c2u()), asyncio.create_task(u2c())]
                done, pending = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                for t in pending:
                    t.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
                # 透传网关的关闭码（例如 4401 登录过期 / 4403 设备撤销），
                # 否则客户端只能看到 1000/1006，分不清「登录失效」与「网络断开」。
                _relay_code, _relay_reason = 1000, ""
                uc = getattr(upconn, "close_code", None)
                ur = getattr(upconn, "close_reason", None) or ""
                if isinstance(uc, int) and (uc in (1000, 1001) or 3000 <= uc <= 4999):
                    _relay_code, _relay_reason = uc, str(ur)[:120]
        except Exception:
            try:
                await ws.close(code=1011)
            except Exception:
                pass
            _drop_ws(did, ws)
            return
        try:
            await ws.close(code=_relay_code, reason=_relay_reason or None)
        except Exception:
            pass
        _drop_ws(did, ws)

    # ---------- 语音流 WebSocket 代理（/api/audio/speak-stream、/api/audio/transcribe-stream） ----------
    # 与 /api/ws 同一套门禁（Origin 同源 + 设备 cookie），但**双向原样转发帧类型**：
    # 客户端的文本帧→上游 send_text、二进制帧→上游 send_bytes；上游返回的文本/二进制也按类型
    # 回给客户端（speak-stream 的 PCM 是二进制 int16 mono，绝不能当文本 decode）。
    # 不解析 JSON-RPC、不做白名单过滤：ticket/profile 等 query 参数（含一次性 socket ticket）原样保留。
    async def _audio_stream_proxy(ws: WebSocket, upstream_path: str, *, subprotocols: list[str] | None = None) -> None:
        if not _origin_allowed(ws.headers.get("origin"), ws):
            await ws.close(code=1008, reason="bad origin")
            return
        dev = _device_from_cookie(ws.cookies.get(PAIR_COOKIE) or "")
        if not dev:
            await ws.close(code=1008, reason="device unpaired")
            return
        accept_subprotocol = None
        if subprotocols:
            accept_subprotocol = "hermes-gateway-v1" if "hermes-gateway-v1" in subprotocols else None
        await ws.accept(subprotocol=accept_subprotocol)
        did = dev["id"]
        _ws_by_device.setdefault(did, set()).add(ws)
        # 可选审计：route 策略开启时记一条升级事件（只记路径，不记 query/ticket；不拦截）
        _rmode = policy.route_mode()
        if _rmode != "off":
            policy.audit_http(_rmode, "WS", upstream_path, True, "audio_stream")
        qs = ws.url.query
        target = f"{ws_base}{upstream_path}" + (f"?{qs}" if qs else "")
        headers = {"Host": up.netloc, "Origin": base}
        c = _strip_hub_cookie(ws.headers.get("cookie") or "")
        if c:
            headers["Cookie"] = c
        ua = ws.headers.get("user-agent")
        if ua:
            headers["User-Agent"] = ua
        try:
            connect_kwargs = {}
            if subprotocols:
                connect_kwargs["subprotocols"] = subprotocols
            async with websockets.connect(
                target, additional_headers=headers, max_size=2 ** 24, open_timeout=15, **connect_kwargs
            ) as upconn:
                send_lock = asyncio.Lock()

                async def _ws_send_text_frame(s: str):
                    async with send_lock:
                        await ws.send_text(s)

                async def _ws_send_bytes_frame(b: bytes):
                    async with send_lock:
                        await ws.send_bytes(b)

                async def c2u():
                    try:
                        while True:
                            msg = await ws.receive()
                            if msg.get("type") == "websocket.disconnect":
                                return
                            data = msg.get("bytes")
                            if data is not None:
                                # 二进制帧（如 transcribe-stream 的 PCM 上行）→ 上游二进制帧
                                await upconn.send(data)
                                continue
                            text = msg.get("text")
                            if text is None:
                                continue
                            # 文本帧（{"text"}/{"done"}/{"stop":true} 等）→ 上游文本帧
                            await upconn.send(text)
                    except Exception:
                        return

                async def u2c():
                    try:
                        async for m in upconn:
                            if isinstance(m, str):
                                await _ws_send_text_frame(m)
                            else:
                                await _ws_send_bytes_frame(m)
                    except Exception:
                        return

                tasks = [asyncio.create_task(c2u()), asyncio.create_task(u2c())]
                done, pending = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                for t in pending:
                    t.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
                # 透传网关的关闭码（例如 4401 登录过期 / 4403 设备撤销），
                # 否则客户端只能看到 1000/1006，分不清「登录失效」与「网络断开」。
                _relay_code, _relay_reason = 1000, ""
                uc = getattr(upconn, "close_code", None)
                ur = getattr(upconn, "close_reason", None) or ""
                if isinstance(uc, int) and (uc in (1000, 1001) or 3000 <= uc <= 4999):
                    _relay_code, _relay_reason = uc, str(ur)[:120]
        except Exception:
            try:
                await ws.close(code=1011)
            except Exception:
                pass
            _drop_ws(did, ws)
            return
        try:
            await ws.close(code=_relay_code, reason=_relay_reason or None)
        except Exception:
            pass
        _drop_ws(did, ws)

    @app.websocket("/api/audio/speak-stream")
    async def speak_stream_proxy(ws: WebSocket):
        await _audio_stream_proxy(ws, "/api/audio/speak-stream")

    @app.websocket("/api/audio/transcribe-stream")
    async def transcribe_stream_proxy(ws: WebSocket):
        await _audio_stream_proxy(ws, "/api/audio/transcribe-stream")

    @app.websocket("/api/host-terminal")
    async def host_terminal_proxy(ws: WebSocket):
        """Host terminal: forwards the ticket-bearing gateway subprotocols untouched."""
        # 公网（经隧道/域名）默认关闭终端，需 HERMES_HUB_PUBLIC_TERMINAL=1 显式授权
        _, _host = _client_origin(ws)
        try:
            _hostname = urlsplit("//" + _host).hostname or ""
        except Exception:
            _hostname = ""
        if not _host_addr_private(_hostname) and not _env_flag("HERMES_HUB_PUBLIC_TERMINAL"):
            _LOG.warning("refused host-terminal on public host=%s", _hostname[:80])
            await ws.close(code=1008, reason="terminal disabled on public access")
            return
        offered = [p.strip() for p in (ws.headers.get("sec-websocket-protocol") or "").split(",") if p.strip()]
        offered = [p for p in offered if p == "hermes-gateway-v1" or p.startswith("hermes-gateway-ticket.")]
        if "hermes-gateway-v1" not in offered:
            await ws.close(code=1008, reason="missing gateway protocol")
            return
        await _audio_stream_proxy(ws, "/api/host-terminal", subprotocols=offered)

    @app.get("/hub/login")
    async def hub_login(request: Request):
        """中文登录页：上游 302 到 /login 时改到这里（见 proxy 的 Location 改写）。"""
        _note_observed(request)
        return HTMLResponse(LOGIN_PAGE, headers={"Cache-Control": "no-store"})

    @app.get("/hub/download/hermes-hub.zip")
    async def hub_download():
        """分发 Hub 安装包（Zip 里只有 install.ps1 / README / hermes_hub 源码，不含 state.json 与任何凭据）。"""
        filename = _hub_package_filename()
        f = _DIST_DIR / filename
        if not f.is_file():
            raise HTTPException(404, "installer not found")
        return FileResponse(str(f), media_type="application/zip", filename=filename)

    @app.get("/hub/download/hermes-mobile-web.zip")
    async def hub_download_web():
        """分发手机端 Web 客户端构建产物（由 Hermes webapp 通过 HERMES_WEBAPP_DIST 托管）。"""
        f = _DIST_DIR / "hermes-mobile-web.zip"
        if not f.is_file():
            raise HTTPException(404, "web client package not found")
        return FileResponse(str(f), media_type="application/zip", filename="hermes-mobile-web.zip")

    # ---------- PWA 静态资源（免登录）----------
    # 浏览器取 manifest / sw / 图标时可能不带登录 cookie，且 webapp 会 302 到 /login；
    # 所以这几样由 Hub 自己从 hermes_hub/static/pwa/ 直接发。客户端重建 dist 后要同步拷到这。
    _pwa_dir = Path(__file__).resolve().parent / "static" / "pwa"
    _pwa_files = {
        "manifest.webmanifest": ("application/manifest+json", "manifest.webmanifest"),
        "sw.js": ("application/javascript; charset=utf-8", "sw.js"),
        "icon-192.png": ("image/png", "icon-192.png"),
        "icon-512.png": ("image/png", "icon-512.png"),
    }

    def _pwa_handler(asset: str):
        async def _serve():
            media, fname = _pwa_files[asset]
            f = _pwa_dir / fname
            if not f.is_file():
                raise HTTPException(404, f"{asset} not found")
            return FileResponse(str(f), media_type=media, headers={"Cache-Control": "no-cache"})
        return _serve

    for _asset in _pwa_files:
        app.add_api_route("/" + _asset, _pwa_handler(_asset), methods=["GET"], include_in_schema=False)

    # 浏览器会主动请求 /favicon.ico（登录前也可能请求），必须免登录并由 Hub 自己返回；
    # 放在全量反代之前，避免未配对时被设备 cookie 门禁挡成 401。
    @app.get("/favicon.ico", include_in_schema=False)
    async def favicon():
        f = _pwa_dir / "icon-192.png"
        if not f.is_file():
            return Response(status_code=204)
        return FileResponse(
            str(f), media_type="image/png",
            headers={"Cache-Control": "public,max-age=86400"},
        )

    # ---------- HTTP 全量反向代理 ----------
    @app.api_route(
        "/{path:path}",
        methods=["GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD"],
    )
    async def proxy(path: str, request: Request):
        _note_observed(request)
        # 代理层统一门禁：未配对设备的请求一律拒绝（HTML 导航回登录/配对页）
        dev = _device_from_cookie(request.cookies.get(PAIR_COOKIE) or "")
        # 账号密码登录接口允许未配对设备直接打到上游：登录成功时 Hub 自动登记设备并下发设备 cookie
        _auto_login = (path == "auth/password-login" and request.method.upper() == "POST")
        if _auto_login:
            _lr = _login_limiter.retry_after(_client_ip(request))
            if _lr:
                return JSONResponse(
                    {"error": "rate_limited", "detail": f"登录尝试太频繁，请 {_lr} 秒后再试"},
                    status_code=429, headers={"Retry-After": str(_lr)},
                )
        if not dev and not _auto_login:
            wants_html = request.method in ("GET", "HEAD") and (
                path in ("", "index.html") or "text/html" in (request.headers.get("accept") or "")
            )
            if wants_html:
                return RedirectResponse("/hub/login?need=pair", status_code=302)
            _refusal("unpaired_api", request, request.method)
            return JSONResponse(
                {"error": "device_unpaired", "detail": "这台设备还没配对，请先在 /hub/login 输入电脑上的 6 位配对码"},
                status_code=401,
            )
        # 写请求来源校验：带 Origin 必须同源；缺 Origin 时要有 X-Hub-Client 头（防 CSRF）
        if request.method.upper() not in ("GET", "HEAD", "OPTIONS") and not _write_allowed(request):
            _refusal("write_origin", request, request.method)
            return JSONResponse({"error": "bad_origin"}, status_code=403)

        # 路由白名单（off=零变化；audit=只记；enforce=不命中即 403）
        _rmode = policy.route_mode()
        if _rmode != "off":
            _rpath = "/" + path if path else "/"
            _ok, _reason = policy.route_allowed(request.method, _rpath)
            policy.audit_http(_rmode, request.method, _rpath, _ok, _reason)
            if _rmode == "enforce" and not _ok:
                return JSONResponse(
                    {"error": "route_not_allowed", "method": request.method, "path": _rpath},
                    status_code=403,
                )

        url = f"{base}/{path}"
        if request.url.query:
            url += "?" + request.url.query
        headers = {}
        for k, v in request.headers.items():
            lk = k.lower()
            if lk in HOP_REQ:
                continue
            if lk == "cookie":
                v = _strip_hub_cookie(v)
                if not v:
                    continue
            if lk in ("origin", "sec-fetch-site"):
                # 这两个头由 Hub 自己校验（同源 Origin / X-Hub-Client 防伪头）后就不再转给上游。
                # Hermes 的 Webapp cookie 写校验会把 Origin 与 webapp.public_url（如 https://xxx.ts.net）
                # 比对，手机走局域网 http://IP:9119 时 Origin 对不上、纯 http 又不带 Sec-Fetch-Site，
                # 上游会 403 所有写请求（表现为登录成功但取不到 ws-ticket，又被弹回登录页）。
                continue
            headers[k] = v
        headers["Host"] = up.netloc
        # 普通代理请求体上限：防止一次把超大请求整包读进内存（大文件走 /hub/uploads 分块上传）。
        # 备份/恢复/导入类路径豁免（防止误拦旧版备份导入）。
        _lower_path = path.lower()
        _exempt = any(h in _lower_path for h in ("backup", "restore", "import"))
        _limit = _proxy_body_limit()
        _cl_raw = request.headers.get("content-length")
        if not _exempt and _cl_raw:
            try:
                _cl = int(_cl_raw)
            except Exception:
                _cl = -1
            if _cl > _limit:
                return JSONResponse(
                    {"error": "request_too_large", "limit": _limit, "detail": "请求体过大，大文件请走分块上传 /hub/uploads"},
                    status_code=413,
                )
        _chunks: list[bytes] = []
        _total = 0
        async for _chunk in request.stream():
            _total += len(_chunk)
            if not _exempt and _total > _limit:
                return JSONResponse(
                    {"error": "request_too_large", "limit": _limit, "detail": "请求体过大，大文件请走分块上传 /hub/uploads"},
                    status_code=413,
                )
            _chunks.append(_chunk)
        body = b"".join(_chunks)
        req = app.state.client.build_request(
            request.method, url, headers=headers, content=body if body else None
        )
        try:
            r = await app.state.client.send(req, stream=True)
        except Exception as e:  # upstream unreachable
            return JSONResponse(
                {"error": "upstream_unreachable", "detail": str(e)}, status_code=502
            )

        async def _stream_and_close():
            # 客户端取消下载/断开时必须关闭 httpx 流式响应，否则连接不回落（httpx 文档要求 aclose）
            try:
                async for chunk in r.aiter_raw():
                    yield chunk
            finally:
                try:
                    await r.aclose()
                except BaseException:
                    pass

        out = StreamingResponse(_stream_and_close(), status_code=r.status_code)
        for k, v in r.headers.multi_items():
            if k.lower() in HOP_RESP:
                continue
            # 未登录时上游 302 到它的英文 /login：改送 Hub 自己的中文登录页（页内仍打到上游鉴权接口）
            if k.lower() == "location" and v.startswith("/login"):
                v = "/hub/login" + v[len("/login"):]
            out.headers.append(k, v)
        if _auto_login:
            _ip = _client_ip(request)
            if r.status_code == 401:
                _login_limiter.hit(_ip)
            elif 200 <= r.status_code < 300:
                _login_limiter.clear(_ip)
                if not dev:
                    try:
                        _adev, _atok = store.create_device(_auto_device_name(request))
                        _issue_device(out, _atok, request)
                    except Exception:
                        _LOG.warning("auto-pair failed", exc_info=True)
        return out

    return app
