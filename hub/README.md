# AgentHub Hub

每台电脑上的统一入口（v0）。手机只连 Hub；Hub 反向代理到本机网页端，
并留出 `/hub/*` 端点给后续多 agent / 配对 / 推送使用。

## 结构

```
hermes_hub/
  __main__.py   CLI：serve / pair
  app.py        FastAPI：/hub/* 端点 + /api/ws 代理 + 全量 HTTP 反向代理
  store.py      配对码（6 位、10 分钟、一次性）+ 设备 token（只存 sha256）
start-hub.cmd   0.0.0.0:9119 → 127.0.0.1:9120（供自启/手运行）
start-hub.vbs   Startup 文件夹里的静默启动器
scripts/switch_ports.py  一次性：重启 gateway（webapp→9120）+ Hub 接管 9119
```

## 拓扑

- Agent Hub：`0.0.0.0:9119`（手机入口）
- 上游网页端：`127.0.0.1:9120`（仅本机，官方原样）
- 状态：`%LOCALAPPDATA%\hermes\hub\state.json`
- 日志：`%LOCALAPPDATA%\hermes\hub\hub.log`、`switch.log`

## 用法

```
python -m hermes_hub serve --host 0.0.0.0 --port 9119 --upstream http://127.0.0.1:9120
python -m hermes_hub pair          # 显示当前配对码
python -m hermes_hub pair --new    # 强制换新码
```

需要已装 fastapi / uvicorn / httpx / websockets 的 Python 环境。

## 端点

- `GET /hub/health` → `{ok, name, version, hub:true, upstream, upstream_ok}`
- `POST /hub/pair {code, name}` → 校验配对码，发 `hermes_hub_device` HttpOnly cookie
- `GET /hub/me` → `{paired, device}`
- `GET /hub/devices` / `DELETE /hub/devices/{id}` → 设备列表/撤销：手机端只能看到并撤销自己这台；跨设备管理只认电脑本机直连（`_is_local_admin`）或本机管理端点
- `/api/ws`（WebSocket 代理）、其余路径 HTTP 反向代理

## 设备门禁与来源校验（代理层强制执行）

- 所有反代 HTTP 与 `/api/ws` 先校验 `hermes_hub_device` 设备 cookie：未配对的 HTML 导航 302 `/hub/login`，API 401 `{"error":"device_unpaired"}`，WS 以 1008 拒绝。唯一例外是 `POST /auth/password-login`（账号密码登录接口）：未配对设备可直接提交，登录成功（上游 2xx）时 Hub 自动登记设备并下发设备 cookie；失败按真实客户端 IP 限速（10 分钟 20 次，`HERMES_HUB_LOGIN_LIMIT` 可调）。
- 写请求（非 GET/HEAD/OPTIONS）带 `Origin` 时必须与 Hub 的协议+主机+端口完全一致（如 `https://<隧道域名>` 或 `http://<局域网IP>:9119`），否则 403 `bad_origin`；不带 `Origin` 时必须带自定义头 `X-Hub-Client`（内置网页客户端已默认加），否则 403。WS 的 `Origin` 必须同源，否则 1008。
- 转发头只信可信反代：`X-Forwarded-For` / `CF-Connecting-IP` / `X-Forwarded-Proto` / `X-Forwarded-Host` 只在直连 peer 是回环（本机 cloudflared/nginx 等）或 `HERMES_HUB_TRUSTED_PROXIES`（逗号分隔 IP）列出的地址时才采信。
- 配对限流：同一 IP 10 分钟内错 10 次锁 10 分钟；全局 10 分钟失败 60 次（`HERMES_HUB_PAIR_GLOBAL_LIMIT`）后暂停配对。被拒请求记 warning 日志（`refused ...`，不含 cookie/正文）。
- 新设备在 `/hub/login` 直接输入那台电脑的上游账号密码即可：登录成功自动登记这台设备（设备名按 UA 粗略取）并发设备 cookie，不再先要配对码。也可以点「没有账号密码？用配对码连接」，输入电脑上的 6 位配对码（`python -m hermes_hub pair`）或邀请码/邀请链接兜底。`DELETE /hub/devices/{id}` 撤销设备会立刻关闭该设备的 WS，旧 cookie 随即 401。设备 cookie 不向上游 gateway 透传。
- 自检：未配对 `/api/sessions` 应为 401 `device_unpaired`；配对但未登录为 401；跨站 Origin 写请求为 403；撤销后旧 WS 应在 1 秒内关闭。上游 9120 必须保持仅回环/不公网暴露——撤销设备不等于撤销网关登录 cookie。
- 回归测试：在 `hub/` 目录用项目 Python 环境跑 `python -m unittest tests.test_security -v`。

## 配对（v0）

1. 终端看配对码：`python -m hermes_hub pair`（启动日志不再打印配对码，避免写进日志文件）
2. `POST /hub/pair {"code":"123456","name":"my-phone"}` → 拿 `hermes_hub_device` cookie
3. `/hub/me` 应返回 `paired: true`

说明：v0 只是透明代理，上游自身的登录（/login → /auth/password-login）仍然生效。

## 多机分发与中文登录（2026-12-21）

- `GET /hub/login`：中文登录页（上游 302 到 `/login` 时改写到这里；提交 `POST /auth/password-login` 后回到 `next`）。
- `GET /hub/download/hermes-hub.zip`：分发本安装包（zip 里无凭据无 state.json；源文件在 `dist/hermes-hub-0.1.0.zip`）。
- 新机器安装：下载 zip → 解压 → `powershell -ExecutionPolicy Bypass -File install.ps1 -Dest D:\hermes-hub -PublicUrl https://<隧道域名>`（`-PublicUrl` 是手机浏览器里打开的地址；安装脚本保持 `webapp.host=127.0.0.1` 并写 `webapp.public_url`，靠它开密码登录门禁，**不会**把 9120 改成 0.0.0.0；9119 防火墙只放行 `LocalSubnet`；纯隧道加 `-TunnelOnly`，Hub 只监听 127.0.0.1）→ 用计划任务 `schtasks /Create ... /TR "wscript.exe \"D:\hermes-hub\start-hub.vbs\"" ... /Run` 的方式拉起 → 自检 `/hub/health`、匿名 `/api/sessions`=401、`/`=302 `/hub/login`。

## PWA（添加到主屏幕）

- Hub 自己免登录提供 `/manifest.webmanifest`、`/sw.js`、`/icon-192.png`、`/icon-512.png`（文件在 `hermes_hub/static/pwa/`；客户端重建 dist 后要同步拷一份进去）。此前这些路径会被 webapp 302 到登录页，浏览器取不到 manifest。
- service worker 只缓存外壳（manifest、图标、首页 HTML 备份），**不缓存** `/api/`、`/hub/`、`/auth/`。
- 手机浏览器打开 `https://<隧道域名>` 登录后：浏览器菜单「添加到桌面/安装应用」→ 桌面图标，点开无地址栏。
- 登录过期：客户端收到 401/WS 4401 自动整页跳 `/hub/login?next=当前路径`，重新登录后回原页面。

## 双机只读聚合

- 配置文件：`%LOCALAPPDATA%\hermes\hub\peers.json`（UTF-8，**不要**打进 zip/仓库）：
  ```json
  {
    "token": "每对 Hub 共用的随机字符串",
    "peers": [{"name": "office-pc", "url": "http://192.168.1.10:9119", "profile": "default"}]
  }
  ```
- 两台 Hub 的 `peers.json` 配同一个 `token`，各自 `peers` 填对方 Hub 地址；文件每次请求热读，改完不用重启。
- 本端只读接口（对端调用，需 `X-Hub-Peer-Token`）：
  - `GET /hub/peer/sessions?q=&limit=`：读本机 Hermes `state.db` 的会话标题/摘要/消息数；`q` 同时匹配会话标题与对话正文；排除 cron 与 subagent。
  - `GET /hub/peer/sessions/{sid}/messages`：只读返回会话的 user/assistant 正文。
- 聚合接口（手机已配对设备调用，且必须当前 Hermes 登录仍有效——Hub 会拿调用者自己的 Cookie 探一次上游 `/api/sessions` 确认；已退出登录立即拒绝，旧网关无法确认身份时返回 503 并停用聚合）：
  - `GET /hub/peers/sessions?q=&limit=&profile=`：并发请求所有 peer 并合并返回，单台失败只标记错误、不影响其他。
  - `GET /hub/peers/sessions/{peer}/messages?sid=&profile=`：代读对端会话正文。对端正文与列表共用同一套过滤（同档案、未隐藏、未归档、排除 subagent/cron）。
- 对端地址：`https://` 一律可以；`http://` 只允许本机/私网地址（局域网 IP、Tailscale/CGNAT 100.x），公网域名必须走 https。
- 只读边界：聚合接口只能 `GET`，不写 DB、不调 RPC；手机端只做预览，需要继续对话时再切换电脑。
- 终端（`/api/host-terminal`）：公网（隧道域名）默认关闭，需在 Hub 进程设 `HERMES_HUB_PUBLIC_TERMINAL=1` 显式授权；局域网 IP 访问不受此限。
