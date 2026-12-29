"""Hub 安全回归测试（stdlib unittest）。

用法：在 hub/ 目录下用 Hermes 的 venv python 跑：
    python -m unittest tests.test_security -v
"""
from __future__ import annotations

import io
import os
import tempfile
import unittest
from contextlib import redirect_stdout

import httpx
from fastapi.testclient import TestClient
from starlette.requests import Request
from starlette.websockets import WebSocketDisconnect

from hermes_hub import __main__ as hub_main
from hermes_hub import app as hub_app
from hermes_hub import store

BASE = "http://hub.test"


class _PeerStub:
    """测试用对端 Hub：记录请求（路径/查询/peer token）并返回可控响应。"""

    def __init__(self, responder):
        import json as _json
        import threading
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        from urllib.parse import parse_qsl, urlsplit

        self.requests = []
        self.responder = responder
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                parsed = urlsplit(self.path)
                query = dict(parse_qsl(parsed.query))
                outer.requests.append({
                    "path": parsed.path,
                    "query": query,
                    "peer_token": self.headers.get("X-Hub-Peer-Token") or "",
                })
                result = outer.responder(parsed.path, query)
                if isinstance(result, tuple) and len(result) == 2:
                    status, body = result
                else:
                    status, body = 200, result
                if isinstance(body, bytes):
                    data = body
                elif isinstance(body, str):
                    data = body.encode("utf-8")
                else:
                    data = _json.dumps(body, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                try:
                    self.wfile.write(data)
                except Exception:
                    pass

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        try:
            self.server.shutdown()
            self.server.server_close()
        finally:
            self.thread.join(timeout=2)


def _make_request(peer: str, headers: dict[str, str]) -> Request:
    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": "GET",
        "scheme": "http",
        "path": "/",
        "raw_path": b"/",
        "query_string": b"",
        "headers": [(k.lower().encode(), v.encode()) for k, v in headers.items()],
        "client": (peer, 50000),
        "server": ("hub.test", 9119),
    }
    return Request(scope)


class HubSecurityTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.mkdtemp(prefix="hermes_hub_test_")
        os.environ["HERMES_HUB_HOME"] = self._tmp
        os.environ["HERMES_HUB_PAIR_GLOBAL_LIMIT"] = "3"
        hub_app._PEER_ID_CACHE.clear()
        self.app = hub_app.create_app("http://upstream.test")
        self.client = TestClient(self.app, base_url=BASE, client=("127.0.0.1", 50000))
        self.client.__enter__()
        self.addCleanup(self.client.__exit__, None, None, None)
        self.addCleanup(self._restore_env)

    def _restore_env(self):
        os.environ.pop("HERMES_HUB_PAIR_GLOBAL_LIMIT", None)
        os.environ.pop("HERMES_HUB_HOME", None)
        os.environ.pop("HERMES_STATE_DB", None)

    # ---- helpers ---------------------------------------------------------

    def _wrong_code(self) -> str:
        code, _ = store.ensure_pair()
        return "111111" if code != "111111" else "222222"

    def _pair(self) -> None:
        code, _ = store.ensure_pair()
        r = self.client.post(
            "/hub/pair", json={"code": code, "name": "phone"},
            headers={"Origin": BASE},
        )
        self.assertEqual(r.status_code, 200, r.text)

    def _write_peers(self, peers, token: str = "peer-secret-token"):
        import json
        from pathlib import Path
        p = Path(self._tmp) / "peers.json"
        p.write_text(json.dumps({"token": token, "peers": peers}, ensure_ascii=False), encoding="utf-8")
        return p

    @staticmethod
    def _mock_upstream(request: httpx.Request) -> httpx.Response:
        # 用 ByteStream 给 stream=True 的代理路径用（httpx 0.28 的 MockTransport + content= 会 StreamConsumed）
        return httpx.Response(
            200, stream=httpx.ByteStream(b'{"ok": true}'),
            headers={"content-type": "application/json"},
        )

    # ---- 1. 设备门禁 -----------------------------------------------------

    def test_unpaired_api_401(self):
        r = self.client.get("/api/sessions")
        self.assertEqual(r.status_code, 401)
        self.assertEqual(r.json().get("error"), "device_unpaired")

    # ---- 2. 写请求 Origin / 防伪头 --------------------------------------

    def test_pair_requires_origin_or_client_header(self):
        code, _ = store.ensure_pair()
        body = {"code": code, "name": "phone"}
        # 跨站 Origin：拒绝
        r = self.client.post("/hub/pair", json=body, headers={"Origin": "http://evil.test"})
        self.assertEqual(r.status_code, 403)
        self.assertEqual(r.json().get("error"), "bad_origin")
        # 无 Origin、无 X-Hub-Client：拒绝（重新取码，避免被前一次失败影响）
        code, _ = store.ensure_pair()
        r = self.client.post("/hub/pair", json={"code": code, "name": "phone"})
        self.assertEqual(r.status_code, 403)
        self.assertEqual(r.json().get("error"), "bad_origin")
        # 无 Origin、带 X-Hub-Client：放行（配对成功）
        code, _ = store.ensure_pair()
        r = self.client.post(
            "/hub/pair", json={"code": code, "name": "phone"},
            headers={"X-Hub-Client": "1"},
        )
        self.assertEqual(r.status_code, 200, r.text)

    def test_origin_scheme_and_port_must_match(self):
        r = self.client.post("/hub/pair", json={"code": self._wrong_code(), "name": "x"},
                             headers={"Origin": "https://hub.test"})
        self.assertEqual(r.status_code, 403)
        self.assertEqual(r.json().get("error"), "bad_origin")
        r = self.client.post("/hub/pair", json={"code": self._wrong_code(), "name": "x"},
                             headers={"Origin": "http://hub.test:8080"})
        self.assertEqual(r.status_code, 403)
        self.assertEqual(r.json().get("error"), "bad_origin")

    def test_proxy_write_origin_rules(self):
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        # 跨站写：403
        r = self.client.post("/api/echo", content=b"{}", headers={"Origin": "http://evil.test"})
        self.assertEqual(r.status_code, 403)
        self.assertEqual(r.json().get("error"), "bad_origin")
        # 无 Origin 无防伪头：403
        r = self.client.post("/api/echo", content=b"{}")
        self.assertEqual(r.status_code, 403)
        # 同源写：放行到上游
        r = self.client.post("/api/echo", content=b"{}", headers={"Origin": BASE})
        self.assertEqual(r.status_code, 200, r.text)
        # 无 Origin 带 X-Hub-Client：放行到上游
        r = self.client.post("/api/echo", content=b"{}", headers={"X-Hub-Client": "1"})
        self.assertEqual(r.status_code, 200, r.text)
        # 读请求跨站不受写校验影响（由设备 cookie 门禁负责）
        r = self.client.get("/api/sessions", headers={"Origin": "http://evil.test"})
        self.assertEqual(r.status_code, 200)

    def test_proxy_strips_browser_origin_for_upstream(self):
        """Hub 自己校验同源后，不把浏览器 Origin / Sec-Fetch-Site 转给上游：
        上游 Webapp 要求 Origin 等于 webapp.public_url（https 隧道），手机走局域网 http 时永远对不上。"""
        seen = {}

        def _up(request):
            seen["origin"] = request.headers.get("origin")
            seen["sfs"] = request.headers.get("sec-fetch-site")
            return httpx.Response(200, stream=httpx.ByteStream(b'{"ticket":"t"}'),
                                  headers={"content-type": "application/json"})

        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(_up))
        r = self.client.post("/api/auth/ws-ticket", content=b"{}",
                             headers={"Origin": BASE, "Sec-Fetch-Site": "same-origin", "X-Hub-Client": "1"})
        self.assertEqual(r.status_code, 200, r.text)
        self.assertIsNone(seen.get("origin"))
        self.assertIsNone(seen.get("sfs"))

    def test_unpaired_password_login_auto_pairs_device(self):
        """未配对设备直接账号密码登录：上游 2xx 时 Hub 自动登记设备并发设备 cookie，不再先要配对码。"""
        def _up(request):
            if request.url.path.endswith("/auth/password-login"):
                if request.content and b"badpass" in request.content:
                    return httpx.Response(401, stream=httpx.ByteStream(b'{"detail":"bad"}'),
                                          headers={"content-type": "application/json"})
                return httpx.Response(
                    200, stream=httpx.ByteStream(b'{"ok": true}'),
                    headers={"content-type": "application/json", "set-cookie": "hermes_session=x; Path=/"},
                )
            return self._mock_upstream(request)

        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(_up))
        # 密码错（上游 401）：不发设备 cookie
        r0 = self.client.post("/auth/password-login", json={"username": "u", "password": "badpass"},
                              headers={"X-Hub-Client": "1"})
        self.assertEqual(r0.status_code, 401)
        self.assertNotIn(hub_app.PAIR_COOKIE, r0.cookies)
        # 密码对（上游 200）：自动登记设备并发设备 cookie
        r1 = self.client.post("/auth/password-login", json={"username": "u", "password": "good"},
                              headers={"X-Hub-Client": "1",
                                       "User-Agent": "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)"})
        self.assertEqual(r1.status_code, 200, r1.text)
        self.assertIn(hub_app.PAIR_COOKIE, r1.cookies)
        self.assertEqual(len(store.list_devices()), 1)
        # 带上设备 cookie 再访问 API：不再是 401 device_unpaired
        r2 = self.client.get("/api/sessions")
        self.assertEqual(r2.status_code, 200, r2.text)
        # 不带 X-Hub-Client 的跨站登录提交仍被写校验挡住
        r3 = self.client.post("/auth/password-login", json={"username": "u", "password": "good"})
        self.assertEqual(r3.status_code, 403)

    def test_ws_rejects_bad_origin(self):
        with self.assertRaises(WebSocketDisconnect) as cm:
            with self.client.websocket_connect("/api/ws", headers={"Origin": "http://evil.test"}) as _ws:
                pass
        self.assertEqual(cm.exception.code, 1008)

    # ---- 3. 配对全局限流 -------------------------------------------------

    def test_pair_global_rate_limit(self):
        for _ in range(3):
            r = self.client.post("/hub/pair", json={"code": self._wrong_code(), "name": "x"},
                                 headers={"Origin": BASE})
            self.assertEqual(r.status_code, 403)
        r = self.client.post("/hub/pair", json={"code": self._wrong_code(), "name": "x"},
                             headers={"Origin": BASE})
        self.assertEqual(r.status_code, 429)
        self.assertEqual(r.json().get("error"), "rate_limited")

    # ---- 4. 转发头只信可信代理 -------------------------------------------

    def test_forwarded_headers_only_from_trusted_proxy(self):
        # 非回环 peer 伪造 X-Forwarded-For 不生效
        r = _make_request("10.0.0.9", {"x-forwarded-for": "1.2.3.4"})
        self.assertEqual(hub_app._client_ip(r), "10.0.0.9")
        # 回环 peer（本机 cloudflared）的转发头才采信
        r = _make_request("127.0.0.1", {"x-forwarded-for": "1.2.3.4, 10.0.0.1"})
        self.assertEqual(hub_app._client_ip(r), "1.2.3.4")
        r = _make_request("127.0.0.1", {"cf-connecting-ip": "5.6.7.8", "x-forwarded-for": "1.2.3.4"})
        self.assertEqual(hub_app._client_ip(r), "5.6.7.8")
        # 非法 IP 文本被忽略
        r = _make_request("127.0.0.1", {"x-forwarded-for": "not-an-ip"})
        self.assertEqual(hub_app._client_ip(r), "127.0.0.1")

    def test_forwarded_host_proto_not_trusted_from_lan_peer(self):
        # 非回环 peer 声称自己是 https://evil.test：Host/Proto 转发头不采信，Origin 仍按 http+hub.test 判 → 拒绝
        c = TestClient(self.app, base_url=BASE, client=("10.0.0.9", 50000))
        with c:
            r = c.post("/hub/pair", json={"code": self._wrong_code(), "name": "x"},
                       headers={"Origin": "https://evil.test",
                                "X-Forwarded-Host": "evil.test",
                                "X-Forwarded-Proto": "https"})
            self.assertEqual(r.status_code, 403)
            self.assertEqual(r.json().get("error"), "bad_origin")
            # 回环 peer（本机 cloudflared）→ 转发头被采信 → 同源放行（回 bad_pair_code 而不是 bad_origin）
            r = self.client.post("/hub/pair", json={"code": self._wrong_code(), "name": "x"},
                                 headers={"Origin": "https://evil.test",
                                          "X-Forwarded-Host": "evil.test",
                                          "X-Forwarded-Proto": "https"})
            self.assertEqual(r.status_code, 403)
            self.assertEqual(r.json().get("error"), "bad_pair_code")

    # ---- 5. 启动日志不含配对码 -------------------------------------------

    def test_banner_does_not_print_pair_code(self):
        buf = io.StringIO()
        with redirect_stdout(buf):
            hub_main._print_banner("0.0.0.0", 9119, "http://127.0.0.1:9120")
        self.assertNotIn("pair code", buf.getvalue())

    # ---- 6. 设备 token 期限 / 撤销权限 ----------------------------------

    def test_device_token_expires_server_side(self):
        _dev, token = store.create_device("phone")
        self.assertIsNotNone(store.verify_token(token))
        # 把 expires 改到过去：服务端应判失效
        s = store.load()
        for d in s["devices"]:
            if d["id"] == _dev["id"]:
                d["expires"] = 1.0
        store.save(s)
        self.assertIsNone(store.verify_token(token))

    def test_legacy_device_without_expires_is_renewed(self):
        _dev, token = store.create_device("old-phone")
        s = store.load()
        for d in s["devices"]:
            if d["id"] == _dev["id"]:
                d.pop("expires", None)
        store.save(s)
        got = store.verify_token(token)
        self.assertIsNotNone(got)
        self.assertGreater(float(got.get("expires") or 0), 0)

    def test_phone_lists_only_self_and_cannot_revoke_others(self):
        self._pair()
        me = self.client.get("/hub/me").json()["device"]
        other, _ = store.create_device("other-phone")
        r = self.client.get("/hub/devices")
        self.assertEqual(r.status_code, 200)
        ids = [d["id"] for d in r.json()["devices"]]
        self.assertEqual(ids, [me["id"]])
        self.assertTrue(r.json()["devices"][0]["self"])
        # 撤销别人的设备：403
        r = self.client.delete(f"/hub/devices/{other['id']}", headers={"Origin": BASE})
        self.assertEqual(r.status_code, 403)
        self.assertIn("只能解除本机配对", r.json().get("detail", ""))
        # 撤销自己：OK，之后 /hub/me 未配对
        r = self.client.delete(f"/hub/devices/{me['id']}", headers={"Origin": BASE})
        self.assertEqual(r.status_code, 200, r.text)
        self.assertFalse(self.client.get("/hub/me").json()["paired"])

    def test_local_admin_lists_and_revokes_any_device(self):
        other, _ = store.create_device("other-phone")
        admin = TestClient(self.app, base_url="http://127.0.0.1:9119", client=("127.0.0.1", 50000))
        with admin:
            r = admin.get("/hub/devices")
            self.assertEqual(r.status_code, 200)
            names = [d["name"] for d in r.json()["devices"]]
            self.assertIn("other-phone", names)
            r = admin.delete(f"/hub/devices/{other['id']}")
            self.assertEqual(r.status_code, 200, r.text)

    # ---- 7. 多机聚合：登录校验 / 档案过滤 / 对端加密 ---------------------

    def test_aggregate_requires_valid_upstream_login(self):
        self._pair()
        # 上游 /api/sessions 返回 401 → 聚合必须拒绝（即使设备已配对）
        def denied(request: httpx.Request) -> httpx.Response:
            if request.url.path == "/api/sessions":
                return httpx.Response(401, stream=httpx.ByteStream(b"{}"),
                                      headers={"content-type": "application/json"})
            return httpx.Response(200, stream=httpx.ByteStream(b"{}"),
                                  headers={"content-type": "application/json"})
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(denied))
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 401)
        self.assertIn("登录已失效", r.json().get("detail", ""))

    def test_aggregate_denied_when_login_unconfirmed(self):
        self._pair()
        def weird(request: httpx.Request) -> httpx.Response:
            return httpx.Response(500, stream=httpx.ByteStream(b"{}"),
                                  headers={"content-type": "application/json"})
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(weird))
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 503)
        self.assertIn("多机聚合已停用", r.json().get("detail", ""))

    def test_aggregate_ok_when_logged_in(self):
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json().get("ok"), True)

    def test_peer_url_encryption_rules(self):
        self.assertTrue(hub_app._peer_url_ok("https://peer.example.ts.net:9119"))
        self.assertTrue(hub_app._peer_url_ok("http://192.168.1.10:9119"))
        self.assertTrue(hub_app._peer_url_ok("http://100.64.1.2:9119"))
        self.assertTrue(hub_app._peer_url_ok("http://127.0.0.1:9119"))
        self.assertFalse(hub_app._peer_url_ok("http://peer.example.com:9119"))
        self.assertFalse(hub_app._peer_url_ok("ftp://192.168.1.10"))
        self.assertTrue(hub_app._host_addr_private("192.168.1.10"))
        self.assertFalse(hub_app._host_addr_private("peer.example.com"))

    def test_peer_messages_shares_profile_hidden_archived_rules(self):
        import sqlite3
        db = os.path.join(self._tmp, "state.db")
        con = sqlite3.connect(db)
        con.execute("CREATE TABLE sessions (id TEXT, title TEXT, source TEXT, message_count INT, started_at REAL, last_activity_at REAL, pinned INT, ended_at REAL, hidden INT, archived INT, profile_name TEXT)")
        con.execute("CREATE TABLE messages (id INTEGER PRIMARY KEY, session_id TEXT, role TEXT, content TEXT, timestamp REAL, active INT)")
        con.execute("INSERT INTO sessions VALUES ('s1','t','',1,0,0,0,NULL,0,0,'default')")
        con.execute("INSERT INTO sessions VALUES ('s2','t','',1,0,0,0,NULL,1,0,'default')")
        con.execute("INSERT INTO sessions VALUES ('s3','t','',1,0,0,0,NULL,0,0,'work')")
        con.execute("INSERT INTO messages (session_id, role, content, timestamp, active) VALUES ('s1','user','hi',0,1)")
        con.commit()
        con.close()
        os.environ["HERMES_STATE_DB"] = db
        self.assertTrue(hub_app._peer_messages_data("s1", 10, "default")["ok"])
        self.assertFalse(hub_app._peer_messages_data("s1", 10, "work")["ok"])
        self.assertFalse(hub_app._peer_messages_data("s2", 10, "default")["ok"])
        self.assertTrue(hub_app._peer_messages_data("s3", 10, "work")["ok"])
        self.assertFalse(hub_app._peer_messages_data("s3", 10, "default")["ok"])

    # ---- 8. v0.30.1 peerId / effectiveProfile / 下载版本 --------------------

    def test_peer_cfg_assigns_and_persists_stable_peer_ids(self):
        import json
        p = self._write_peers([
            {"name": "office-pc", "url": "http://192.168.1.10:9119", "profile": "work"},
            {"name": "home-pc", "url": "http://192.168.1.11:9119"},
        ], token="peer-secret-token")
        cfg1 = hub_app._peer_cfg()
        ids = [x["peerId"] for x in cfg1["peers"]]
        self.assertEqual(len(ids), 2)
        self.assertEqual(len(set(ids)), 2)
        self.assertTrue(all(hub_app._PEER_ID_RE.match(i) for i in ids))
        raw = json.loads(p.read_text(encoding="utf-8"))
        self.assertEqual([x["peerId"] for x in raw["peers"]], ids)
        self.assertEqual(raw["token"], "peer-secret-token")
        # 再次热读（模拟重启）id 不变
        self.assertEqual([x["peerId"] for x in hub_app._peer_cfg()["peers"]], ids)
        # 改名/重排不改变已有 peerId；未配置 profile 归一为 default
        raw["peers"][0]["name"] = "office-renamed"
        raw["peers"].reverse()
        p.write_text(json.dumps(raw, ensure_ascii=False), encoding="utf-8")
        cfg2 = hub_app._peer_cfg()
        self.assertEqual([x["peerId"] for x in cfg2["peers"]], list(reversed(ids)))
        self.assertEqual(cfg2["peers"][1]["name"], "office-renamed")
        self.assertEqual(cfg2["peers"][1]["profile"], "work")
        self.assertEqual(cfg2["peers"][0]["profile"], "default")
        # 旧配置里重复 id：保留第一个、后续补新 id
        raw2 = json.loads(p.read_text(encoding="utf-8"))
        raw2["peers"][0]["peerId"] = raw2["peers"][1]["peerId"]
        p.write_text(json.dumps(raw2), encoding="utf-8")
        ids2 = [x["peerId"] for x in hub_app._peer_cfg()["peers"]]
        self.assertEqual(len(set(ids2)), 2)

    def test_aggregate_list_effective_profile_contract_and_no_token(self):
        stub = _PeerStub(lambda path, q: {"ok": True, "sessions": [{"id": "s1", "title": "T"}]})
        self.addCleanup(stub.close)
        self._write_peers([
            {"name": "office-pc", "url": stub.url, "profile": "work"},
            {"name": "home-pc", "url": stub.url},
        ], token="peer-secret-token")
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get(
            "/hub/peers/sessions?profile=phone-local&q=hello&limit=5",
            cookies={"hermes_session": "x"},
        )
        self.assertEqual(r.status_code, 200, r.text)
        body = r.json()
        self.assertTrue(body["ok"])
        self.assertEqual(len(body["peers"]), 2)
        self.assertEqual(sorted(p["effectiveProfile"] for p in body["peers"]), ["default", "work"])
        self.assertEqual(len(stub.requests), 2)
        self.assertEqual(sorted(x["query"]["profile"] for x in stub.requests), ["default", "work"])
        self.assertTrue(all(x["query"]["q"] == "hello" for x in stub.requests))
        self.assertTrue(all(x["peer_token"] == "peer-secret-token" for x in stub.requests))
        for p in body["peers"]:
            for key in (
                "peerId", "name", "sourceLabel", "url", "effectiveProfile", "status",
                "errorCode", "retryable", "ok", "sessions", "error",
            ):
                self.assertIn(key, p)
            self.assertEqual(p["status"], "ok")
            self.assertTrue(p["ok"])
            self.assertEqual(p["sessions"], [{"id": "s1", "title": "T"}])
        by_name = {p["name"]: p for p in body["peers"]}
        self.assertEqual(by_name["office-pc"]["effectiveProfile"], "work")
        self.assertEqual(by_name["office-pc"]["sourceLabel"], "office-pc")
        self.assertEqual(by_name["home-pc"]["effectiveProfile"], "default")
        self.assertNotIn("peer-secret-token", r.text)

    def test_aggregate_messages_by_peer_id_and_configured_profile(self):
        stub = _PeerStub(lambda path, q: {
            "ok": True,
            "session": {"id": "s1", "title": "T"},
            "messages": [{"id": 1, "role": "user", "content": "hi"}],
        })
        self.addCleanup(stub.close)
        self._write_peers(
            [{"name": "office-pc", "url": stub.url, "profile": "work"}],
            token="peer-secret-token",
        )
        peer_id = hub_app._peer_cfg()["peers"][0]["peerId"]
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get(
            f"/hub/peers/sessions/{peer_id}/messages?sid=s1&profile=phone-local",
            cookies={"hermes_session": "x"},
        )
        self.assertEqual(r.status_code, 200, r.text)
        body = r.json()
        self.assertTrue(body["ok"])
        self.assertEqual(body["peerId"], peer_id)
        self.assertEqual(body["effectiveProfile"], "work")
        self.assertEqual(body["sourceLabel"], "office-pc")
        self.assertEqual(body["status"], "ok")
        self.assertEqual(body["messages"][0]["content"], "hi")
        self.assertEqual(stub.requests[0]["path"], "/hub/peer/sessions/s1/messages")
        self.assertEqual(stub.requests[0]["query"], {"profile": "work"})
        self.assertNotIn("peer-secret-token", r.text)
        # 旧客户端按唯一名称读取仍兼容，并带出 peerId
        r2 = self.client.get(
            "/hub/peers/sessions/office-pc/messages?sid=s1",
            cookies={"hermes_session": "x"},
        )
        self.assertEqual(r2.status_code, 200, r2.text)
        self.assertEqual(r2.json()["peerId"], peer_id)
        # 重名时不再按名称猜
        self._write_peers(
            [
                {"name": "dup-pc", "url": stub.url, "profile": "work"},
                {"name": "dup-pc", "url": stub.url, "profile": "work"},
            ],
            token="peer-secret-token",
        )
        r3 = self.client.get(
            "/hub/peers/sessions/dup-pc/messages?sid=s1",
            cookies={"hermes_session": "x"},
        )
        self.assertEqual(r3.status_code, 409)
        self.assertEqual(r3.json().get("errorCode"), "peer_ambiguous")

    def test_peer_errors_distinguish_unconfigured_unreachable_auth_unsupported(self):
        import socket
        stub_auth = _PeerStub(lambda path, q: (403, {"detail": "forbidden"}))
        stub_old = _PeerStub(lambda path, q: (404, {"detail": "not found"}))
        stub_err = _PeerStub(lambda path, q: (500, {"detail": "boom"}))
        self.addCleanup(stub_auth.close)
        self.addCleanup(stub_old.close)
        self.addCleanup(stub_err.close)
        s = socket.socket()
        s.bind(("127.0.0.1", 0))
        dead_port = s.getsockname()[1]
        s.close()
        self._write_peers([
            {"name": "auth-pc", "url": stub_auth.url},
            {"name": "old-pc", "url": stub_old.url},
            {"name": "down-pc", "url": f"http://127.0.0.1:{dead_port}"},
            {"name": "err-pc", "url": stub_err.url},
        ], token="peer-secret-token")
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200, r.text)
        by_name = {p["name"]: p for p in r.json()["peers"]}
        self.assertEqual(by_name["auth-pc"]["status"], "auth_failed")
        self.assertEqual(by_name["auth-pc"]["errorCode"], "peer_auth_failed")
        self.assertFalse(by_name["auth-pc"]["retryable"])
        self.assertFalse(by_name["auth-pc"]["ok"])
        self.assertEqual(by_name["old-pc"]["status"], "unsupported")
        self.assertEqual(by_name["old-pc"]["errorCode"], "peer_unsupported")
        self.assertFalse(by_name["old-pc"]["retryable"])
        self.assertEqual(by_name["down-pc"]["status"], "unreachable")
        self.assertIn(by_name["down-pc"]["errorCode"], ("peer_unreachable", "peer_timeout"))
        self.assertTrue(by_name["down-pc"]["retryable"])
        self.assertEqual(by_name["err-pc"]["status"], "unreachable")
        self.assertEqual(by_name["err-pc"]["errorCode"], "peer_unreachable")
        self.assertTrue(by_name["err-pc"]["retryable"])
        self.assertNotIn("peer-secret-token", r.text)
        # 未配置共享 token：每个对端标记未配置，不发起请求
        stub = _PeerStub(lambda path, q: {"ok": True, "sessions": []})
        self.addCleanup(stub.close)
        self._write_peers([{"name": "no-token", "url": stub.url}], token="")
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200)
        peer = r.json()["peers"][0]
        self.assertEqual(peer["status"], "unconfigured")
        self.assertEqual(peer["errorCode"], "peer_token_unconfigured")
        self.assertFalse(peer["retryable"])
        self.assertEqual(stub.requests, [])
        # 未配置任何对端
        self._write_peers([])
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json().get("status"), "unconfigured")
        self.assertEqual(r.json().get("errorCode"), "peers_not_configured")
        # 未知 peerId 取正文 → 未配置；鉴权/旧版错误也可区分
        r = self.client.get("/hub/peers/sessions/p_unknown_peer/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 404)
        self.assertEqual(r.json().get("status"), "unconfigured")
        self.assertEqual(r.json().get("errorCode"), "peer_not_configured")
        self._write_peers([{"name": "old-pc", "url": stub_old.url}], token="peer-secret-token")
        pid = hub_app._peer_cfg()["peers"][0]["peerId"]
        r = self.client.get(f"/hub/peers/sessions/{pid}/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 502)
        self.assertEqual(r.json().get("status"), "unsupported")
        self.assertEqual(r.json().get("errorCode"), "peer_unsupported")

    def test_peer_local_endpoint_requires_token_and_reports_effective_profile(self):
        os.environ["HERMES_STATE_DB"] = os.path.join(self._tmp, "missing.db")
        r = self.client.get("/hub/peer/sessions?profile=work")
        self.assertEqual(r.status_code, 403)
        self._write_peers([], token="peer-secret-token")
        r = self.client.get(
            "/hub/peer/sessions?profile=work",
            headers={"X-Hub-Peer-Token": "peer-secret-token"},
        )
        self.assertEqual(r.status_code, 200, r.text)
        self.assertEqual(r.json().get("effectiveProfile"), "work")
        self.assertFalse(r.json().get("ok"))
        self.assertEqual(r.json().get("status"), "error")
        self.assertEqual(r.json().get("errorCode"), "peer_db_unavailable")

    def test_health_version_and_download_routes_match_version(self):
        from pathlib import Path
        from hermes_hub import __version__
        self.assertEqual(__version__, "0.1.2")
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get("/hub/health")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json().get("version"), __version__)
        d = Path(self._tmp) / "dist"
        d.mkdir()
        hub_name = f"hermes-hub-{__version__}.zip"
        (d / hub_name).write_bytes(b"PK\x03\x04hub")
        (d / "hermes-mobile-web.zip").write_bytes(b"PK\x03\x04web")
        old = hub_app._DIST_DIR
        hub_app._DIST_DIR = d
        self.addCleanup(setattr, hub_app, "_DIST_DIR", old)
        r = self.client.get("/hub/download/hermes-hub.zip")
        self.assertEqual(r.status_code, 200, r.text)
        self.assertEqual(r.content, b"PK\x03\x04hub")
        self.assertIn(hub_name, r.headers.get("content-disposition", ""))
        r = self.client.get("/hub/download/hermes-mobile-web.zip")
        self.assertEqual(r.status_code, 200, r.text)
        self.assertEqual(r.content, b"PK\x03\x04web")
        self.assertIn("hermes-mobile-web.zip", r.headers.get("content-disposition", ""))
        # 版本不匹配的旧包不再被当成当前安装包分发
        (d / hub_name).unlink()
        (d / "hermes-hub-0.1.1.zip").write_bytes(b"old")
        r = self.client.get("/hub/download/hermes-hub.zip")
        self.assertEqual(r.status_code, 404)

    # ---- 9. 第一波复核 P2 修复：并发 peerId / 错误码透传 / no-store / 脱敏 / 0.1.2 包 ----

    def test_peer_cfg_cross_process_migration_produces_single_stable_id(self):
        import json
        import subprocess
        import sys
        import time
        from pathlib import Path
        root = str(Path(__file__).resolve().parent.parent)
        p = self._write_peers([
            {"name": "office-pc", "url": "http://192.168.1.10:9119", "profile": "work"},
            {"name": "home-pc", "url": "http://192.168.1.11:9119"},
        ], token="peer-secret-token")
        script = (
            "import json, os, time\n"
            "from hermes_hub import app\n"
            "flag = os.environ['HUB_TEST_START']\n"
            "while not os.path.exists(flag):\n"
            "    time.sleep(0.005)\n"
            "cfg = app._peer_cfg()\n"
            "print(json.dumps([x['peerId'] for x in cfg['peers']]), flush=True)\n"
        )
        env = dict(os.environ)
        env["HERMES_HUB_HOME"] = self._tmp
        env["PYTHONPATH"] = root
        for round_no in range(2):
            raw = json.loads(p.read_text(encoding="utf-8"))
            for x in raw["peers"]:
                x.pop("peerId", None)
            p.write_text(json.dumps(raw, ensure_ascii=False), encoding="utf-8")
            flag = Path(self._tmp) / f"start-{round_no}.flag"
            env["HUB_TEST_START"] = str(flag)
            procs = [
                subprocess.Popen(
                    [sys.executable, "-c", script], cwd=root, env=env,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                )
                for _ in range(4)
            ]
            time.sleep(0.25)
            flag.write_text("go", encoding="utf-8")
            outputs = []
            for proc in procs:
                out, err = proc.communicate(timeout=30)
                self.assertEqual(proc.returncode, 0, err)
                outputs.append(json.loads(out.strip().splitlines()[-1]))
            self.assertEqual(outputs[0], outputs[1], outputs)
            self.assertEqual(outputs[0], outputs[2], outputs)
            self.assertEqual(outputs[0], outputs[3], outputs)
            self.assertEqual(len(set(outputs[0])), 2)
            final_raw = json.loads(p.read_text(encoding="utf-8"))
            self.assertEqual([x["peerId"] for x in final_raw["peers"]], outputs[0])
            self.assertEqual(final_raw.get("token"), "peer-secret-token")
        self.assertEqual(list(Path(self._tmp).glob("peers.json.tmp-*")), [])

    def test_peer_cfg_write_failure_logs_warning_and_keeps_stable_ids(self):
        import json
        from unittest import mock
        p = self._write_peers([
            {"name": "office-pc", "url": "http://192.168.1.10:9119"},
        ], token="peer-secret-token")
        with mock.patch.object(hub_app, "_write_peer_cfg", side_effect=OSError("disk full")):
            with self.assertLogs("hermes_hub", level="WARNING") as cm:
                cfg1 = hub_app._peer_cfg()
                cfg2 = hub_app._peer_cfg()
        ids1 = [x["peerId"] for x in cfg1["peers"]]
        ids2 = [x["peerId"] for x in cfg2["peers"]]
        self.assertEqual(ids1, ids2)
        self.assertEqual(len(ids1), 1)
        self.assertTrue(hub_app._PEER_ID_RE.match(ids1[0]))
        self.assertTrue(cfg1.get("persistError"))
        self.assertTrue(any("failed to persist" in line for line in cm.output))
        self.assertFalse(any("peer-secret-token" in line for line in cm.output))
        raw = json.loads(p.read_text(encoding="utf-8"))
        self.assertNotIn("peerId", raw["peers"][0])

    def test_aggregate_passes_through_remote_structured_error_codes(self):
        remote_error = {
            "ok": False, "error": "state.db not found", "status": "error",
            "errorCode": "peer_db_unavailable", "retryable": False,
            "effectiveProfile": "default", "sessions": [], "messages": [],
        }
        stub = _PeerStub(lambda path, q: remote_error)
        self.addCleanup(stub.close)
        self._write_peers([{"name": "office-pc", "url": stub.url, "profile": "work"}],
                          token="peer-secret-token")
        pid = hub_app._peer_cfg()["peers"][0]["peerId"]
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200, r.text)
        peer = r.json()["peers"][0]
        self.assertFalse(peer["ok"])
        self.assertEqual(peer["errorCode"], "peer_db_unavailable")
        self.assertEqual(peer["status"], "error")
        self.assertFalse(peer["retryable"])
        self.assertEqual(peer["error"], "state.db not found")
        r = self.client.get(f"/hub/peers/sessions/{pid}/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200, r.text)
        body = r.json()
        self.assertFalse(body["ok"])
        self.assertEqual(body["errorCode"], "peer_db_unavailable")
        self.assertNotEqual(body["errorCode"], "peer_session_not_found")
        self.assertEqual(body["status"], "error")
        self.assertFalse(body["retryable"])
        self.assertEqual(body["error"], "state.db not found")
        self.assertEqual(body["detail"], "state.db not found")
        # 列表保留远端 retryable/status 语义（例如限流）
        stub2 = _PeerStub(lambda path, q: {
            "ok": False, "error": "slow down", "status": "unreachable",
            "errorCode": "peer_rate_limited", "retryable": True,
        })
        self.addCleanup(stub2.close)
        self._write_peers([{"name": "rate-pc", "url": stub2.url}], token="peer-secret-token")
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        peer = r.json()["peers"][0]
        self.assertEqual(peer["errorCode"], "peer_rate_limited")
        self.assertEqual(peer["status"], "unreachable")
        self.assertTrue(peer["retryable"])
        # 旧对端无结构化 errorCode：回落文案匹配，不把 state.db not found 误判成会话不存在
        legacy = _PeerStub(lambda path, q: {"ok": False, "error": "state.db not found"})
        self.addCleanup(legacy.close)
        self._write_peers([{"name": "legacy-pc", "url": legacy.url}], token="peer-secret-token")
        pid = hub_app._peer_cfg()["peers"][0]["peerId"]
        r = self.client.get(f"/hub/peers/sessions/{pid}/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json()["errorCode"], "peer_db_unavailable")
        legacy2 = _PeerStub(lambda path, q: {"ok": False, "error": "session not found"})
        self.addCleanup(legacy2.close)
        self._write_peers([{"name": "legacy2-pc", "url": legacy2.url}], token="peer-secret-token")
        pid = hub_app._peer_cfg()["peers"][0]["peerId"]
        r = self.client.get(f"/hub/peers/sessions/{pid}/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.json()["errorCode"], "peer_session_not_found")

    def test_peer_404_409_do_not_echo_input_as_peer_id(self):
        stub = _PeerStub(lambda path, q: {
            "ok": True, "sessions": [], "session": {"id": "s1"}, "messages": [],
        })
        self.addCleanup(stub.close)
        self._write_peers([
            {"name": "dup-pc", "url": stub.url, "profile": "work"},
            {"name": "dup-pc", "url": stub.url},
        ], token="peer-secret-token")
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get("/hub/peers/sessions/dup-pc/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 409)
        body = r.json()
        self.assertIsNone(body["peerId"])
        self.assertIsNone(body["effectiveProfile"])
        self.assertEqual(body["errorCode"], "peer_ambiguous")
        self.assertEqual(body["detail"], "peer id required: duplicate peer name")
        self.assertEqual(len(body.get("peers", [])), 2)
        self.assertTrue(all(p.get("peerId") for p in body["peers"]))
        r = self.client.get("/hub/peers/sessions/not-a-real-peer/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 404)
        body = r.json()
        self.assertIsNone(body["peerId"])
        self.assertIsNone(body["effectiveProfile"])
        self.assertEqual(body["errorCode"], "peer_not_configured")
        self.assertNotIn("not-a-real-peer", r.text)
        # 已知对端的错误路径 effectiveProfile 与成功路径一致（配置值）
        stub_auth = _PeerStub(lambda path, q: (403, {"detail": "forbidden"}))
        self.addCleanup(stub_auth.close)
        self._write_peers([{"name": "office-pc", "url": stub_auth.url, "profile": "work"}],
                          token="peer-secret-token")
        pid = hub_app._peer_cfg()["peers"][0]["peerId"]
        r = self.client.get(f"/hub/peers/sessions/{pid}/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 502)
        self.assertEqual(r.json()["effectiveProfile"], "work")
        self.assertEqual(r.json()["peerId"], pid)

    def test_peer_sensitive_responses_are_no_store(self):
        stub = _PeerStub(lambda path, q: {
            "ok": True, "sessions": [], "session": {"id": "s1"}, "messages": [],
        })
        self.addCleanup(stub.close)
        self._write_peers([{"name": "office-pc", "url": stub.url}], token="peer-secret-token")
        pid = hub_app._peer_cfg()["peers"][0]["peerId"]
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        for url in (
            "/hub/peers/sessions",
            f"/hub/peers/sessions/{pid}/messages?sid=s1",
            "/hub/peers/sessions/unknown-peer/messages?sid=s1",
        ):
            r = self.client.get(url, cookies={"hermes_session": "x"})
            self.assertEqual(r.headers.get("cache-control"), "no-store", url)
            self.assertEqual(r.headers.get("pragma"), "no-cache", url)
        # 本地对端只读接口认证仍生效，且同样 no-store
        r = self.client.get("/hub/peer/sessions?profile=work")
        self.assertEqual(r.status_code, 403)
        self.assertEqual(r.headers.get("cache-control"), "no-store")
        r = self.client.get("/hub/peer/sessions?profile=work",
                            headers={"X-Hub-Peer-Token": "peer-secret-token"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.headers.get("cache-control"), "no-store")
        # 未配对访问聚合接口：认证仍为 401，且错误响应也 no-store
        self.client.cookies.clear()
        r = self.client.get("/hub/peers/sessions")
        self.assertEqual(r.status_code, 401)
        self.assertEqual(r.headers.get("cache-control"), "no-store")

    def test_peer_408_429_classified_retryable(self):
        stub408 = _PeerStub(lambda path, q: (408, {"detail": "timeout"}))
        stub429 = _PeerStub(lambda path, q: (429, {"detail": "slow"}))
        self.addCleanup(stub408.close)
        self.addCleanup(stub429.close)
        self._write_peers([
            {"name": "p408", "url": stub408.url},
            {"name": "p429", "url": stub429.url},
        ], token="peer-secret-token")
        p429_id = [p["peerId"] for p in hub_app._peer_cfg()["peers"] if p["name"] == "p429"][0]
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        by_name = {p["name"]: p for p in r.json()["peers"]}
        self.assertEqual(by_name["p408"]["errorCode"], "peer_timeout")
        self.assertTrue(by_name["p408"]["retryable"])
        self.assertEqual(by_name["p408"]["status"], "unreachable")
        self.assertEqual(by_name["p429"]["errorCode"], "peer_rate_limited")
        self.assertTrue(by_name["p429"]["retryable"])
        self.assertEqual(by_name["p429"]["status"], "unreachable")
        r = self.client.get(f"/hub/peers/sessions/{p429_id}/messages?sid=s1",
                            cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 502)
        body = r.json()
        self.assertEqual(body["errorCode"], "peer_rate_limited")
        self.assertTrue(body["retryable"])
        self.assertEqual(body["status"], "unreachable")

    def test_peer_error_text_redacts_peer_token(self):
        secret = "peer-secret-token"
        stub = _PeerStub(lambda path, q: {
            "ok": False,
            "error": f"upstream rejected X-Hub-Peer-Token: {secret} and echoed {secret}",
            "detail": f"token {secret}",
            "errorCode": "peer_db_unavailable",
            "status": "error",
            "retryable": False,
        })
        self.addCleanup(stub.close)
        self._write_peers([{"name": "office-pc", "url": stub.url}], token=secret)
        pid = hub_app._peer_cfg()["peers"][0]["peerId"]
        self._pair()
        self.app.state.client = httpx.AsyncClient(transport=httpx.MockTransport(self._mock_upstream))
        r = self.client.get("/hub/peers/sessions", cookies={"hermes_session": "x"})
        self.assertEqual(r.status_code, 200, r.text)
        self.assertNotIn(secret, r.text)
        self.assertIn("***", r.text)
        r2 = self.client.get(f"/hub/peers/sessions/{pid}/messages?sid=s1",
                             cookies={"hermes_session": "x"})
        self.assertEqual(r2.status_code, 200, r2.text)
        self.assertNotIn(secret, r2.text)
        self.assertIn("***", r2.text)

    def test_real_dist_package_and_download_endpoint_match_version(self):
        import hashlib
        import zipfile
        from pathlib import Path
        from hermes_hub import __version__
        f = hub_app._DIST_DIR / f"hermes-hub-{__version__}.zip"
        self.assertTrue(f.is_file(), f"missing dist package {f}")
        prefix = f"hermes-hub-{__version__}/"
        with zipfile.ZipFile(f) as z:
            names = z.namelist()
            self.assertIn(prefix + "hermes_hub/app.py", names)
            self.assertIn(prefix + "hermes_hub/__init__.py", names)
            self.assertIn(prefix + "hermes_hub/static/pwa/manifest.webmanifest", names)
            self.assertIn(f'__version__ = "{__version__}"',
                          z.read(prefix + "hermes_hub/__init__.py").decode("utf-8"))
            self.assertEqual(z.read(prefix + "hermes_hub/app.py"),
                             Path(hub_app.__file__).resolve().read_bytes())
            self.assertFalse(any("state.json" in n or "peers.json" in n for n in names))
        r = self.client.get("/hub/download/hermes-hub.zip")
        self.assertEqual(r.status_code, 200, r.text)
        self.assertEqual(r.content, f.read_bytes())
        self.assertIn(f.name, r.headers.get("content-disposition", ""))
        self.assertEqual(hashlib.sha256(r.content).hexdigest(),
                         hashlib.sha256(f.read_bytes()).hexdigest())


if __name__ == "__main__":
    unittest.main()
