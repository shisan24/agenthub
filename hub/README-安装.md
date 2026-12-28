# Hermes Hub 安装包（另一台电脑）

用途：把另一台 Windows 电脑也变成手机可连的入口。

## 前提

那台电脑已经装好 Hermes（存在 `%LOCALAPPDATA%\hermes\hermes-agent\venv`），且 Hermes 版本支持 `webapp.public_url`（`hermes config get webapp.public_url` 不报未知键）。

## 安装

1. 把本文件夹整个拷到那台电脑（例如 `D:\hermes-hub-0.1.0`）。
2. 以管理员身份打开 PowerShell，运行（`-PublicUrl` 填手机浏览器里要打开的地址：局域网用 `http://<本机IP>:9119`，走隧道用 `https://<隧道域名>`；不填则自动取第一块网卡的局域网 IP）：

   ```
   powershell -ExecutionPolicy Bypass -File .\install.ps1 -PublicUrl https://你的域名.ts.net
   ```

   它做这几件事：拷 Hub 到 `D:\hermes-hub`、写 `start-hub.cmd` / `start-hub.vbs`、写登录自启（HKCU Run `HermesHub`）、把 Hermes 的 `webapp.host=127.0.0.1`、`webapp.port=9120`、`webapp.public_url=<PublicUrl>`（9120 只留本机回环，靠 `webapp.public_url` 开密码登录门禁）、放行 9119（仅本地子网 `LocalSubnet`，不给 9120 放行）。改动前会把旧的 webapp 配置备份到 `D:\hermes-hub\webapp-config-backup.json`，并生成 `restore-webapp-config.cmd` 用于回滚。

   纯隧道使用（cloudflared / Tailscale 只指本机）时加 `-TunnelOnly`：Hub 只监听 `127.0.0.1:9119`，不放行防火墙。

3. 重启那台电脑的 Hermes 网关：

   ```
   & "$env:LOCALAPPDATA\hermes\hermes-agent\.hermes\bin\hermes.exe" gateway restart --detach -y
   ```

4. 启动 Hub：

   ```
   wscript D:\hermes-hub\start-hub.vbs
   ```

5. 看配对码（启动日志里不再打印）：

   ```
   cd D:\hermes-hub
   & "$env:LOCALAPPDATA\hermes\hermes-agent\venv\Scripts\python.exe" -m hermes_hub pair
   ```

6. 手机浏览器打开 `-PublicUrl` 填的地址，输入那台电脑的 Hermes 账号密码登录即可（登录成功自动登记这台设备，不需要配对码；没有账号密码时才用「用配对码连接」兜底，配对码用 `python -m hermes_hub pair` 查）。

## 注意

- **9120 只留本机**：`webapp.host` 必须是 `127.0.0.1`，用 `webapp.public_url` 让密码登录在回环绑定下也生效。不要把 `webapp.host` 改成 `0.0.0.0`——那会让局域网其他设备绕过 Hub 直连 gateway。
- 如果网关版本不认 `webapp.public_url`：先升级 Hermes。安装脚本遇到这种情况会停手（不会自动把 9120 扩到全网卡）；手机登录报 403 或“私链模式”时运行 `D:\hermes-hub\restore-webapp-config.cmd` 回滚。
- **9119 防火墙只放行本地子网**（`RemoteAddress LocalSubnet`）；不要给 9120 加任何放行规则。
- 外网访问需要 HTTPS 隧道（Cloudflare Tunnel / Tailscale 等）：把 `-PublicUrl` 设成隧道域名，客户端经 HTTPS 访问；纯本机反代模式可加 `-TunnelOnly`。
