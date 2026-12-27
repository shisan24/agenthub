# Hermes Hub 安装包（另一台电脑）

用途：把另一台 Windows 电脑也变成手机可连的入口。

## 前提

那台电脑已经装好 Hermes（存在 `%LOCALAPPDATA%\hermes\hermes-agent\venv`）。

## 安装

1. 把本文件夹整个拷到那台电脑（例如 `D:\hermes-hub-0.1.0`）。
2. 以管理员身份打开 PowerShell，运行：

   ```
   powershell -ExecutionPolicy Bypass -File .\install.ps1
   ```

   它做五件事：拷 Hub 到 `D:\hermes-hub`、写 `start-hub.cmd` / `start-hub.vbs`、写登录自启（HKCU Run `HermesHub`）、把 Hermes 的 webapp 改到 `0.0.0.0:9120`、放行 9119 防火墙。

3. 重启那台电脑的 Hermes 网关：

   ```
   & "$env:LOCALAPPDATA\hermes\hermes-agent\.hermes\bin\hermes.exe" gateway restart --detach -y
   ```

4. 启动 Hub：

   ```
   wscript D:\hermes-hub\start-hub.vbs
   ```

5. 看配对码：

   ```
   cd D:\hermes-hub
   & "$env:LOCALAPPDATA\hermes\hermes-agent\venv\Scripts\python.exe" -m hermes_hub pair
   ```

6. 手机浏览器打开 `http://<那台电脑的IP>:9119` ，用配对码配对，然后输入那台电脑的 Hermes 账号密码。

## 注意

- 那台电脑上的 Hermes webapp 必须绑 `0.0.0.0` 才开密码登录（绑 `127.0.0.1` 会进入免登录的私有链接模式，手机登录 403）。
- 9120 不要加防火墙放行规则；只有 9119 给手机。
- 外网访问需要 Cloudflare Tunnel / Tailscale 等（另行配置）。
