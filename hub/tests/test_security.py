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


if __name__ == "__main__":
    unittest.main()
