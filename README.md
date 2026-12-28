# AgentHub 手机端

AgentHub：Hermes Agent 的手机客户端与配套组件：网页前端、安卓壳、鸿蒙壳、Hub 反向代理。手机上连自己的电脑，看会话、发消息、处理审批/提问，并可在应用内检查更新。

## 目录

| 路径 | 说明 |
| --- | --- |
| `web/` | React + Vite 网页前端（手机端主界面） |
| `android/` | 安卓壳（Capacitor，内置连接器页） |
| `harmony/` | 鸿蒙壳（ArkWeb，内置连接器页） |
| `hub/` | Hermes Hub（反向代理、登录页、配对与访问策略） |

## 检查更新

手机端「设置 → 关于 → 检查更新」会读取本仓库的 Release 最新版本，比较版本号后给出下载按钮（安卓 APK、鸿蒙 HAP、Web 前端包），并附 GitHub Release 链接。版本号来自 `web/src/next/OtherScreens.tsx` 的 `APP_VERSION`，与 Release 标签（如 `v0.25.7`）对应。

## 发布 Release

标签格式 `vX.Y.Z`，上传以下文件（名称里的版本号随发布变化）：

- `hermes-mobile-web-X.Y.Z.zip`：构建后的网页静态文件，解压到 Hub 的 `HERMES_WEBAPP_DIST` 指向目录
- `hermes-hub-0.1.0.zip`：Hub 安装包
- `hermes-android-X.Y.apk`：安卓安装包
- `hermes-harmony-1.0.0-signed.hap`：鸿蒙安装包
- `SHA256SUMS.txt`

## 构建

网页前端：

```bash
cd web
npm install
npm run build
```

安卓壳（需要 JDK 21 与 Android SDK）：

```bash
cd android/android
.\gradlew.bat assembleDebug --offline
```

鸿蒙壳：用 DevEco Studio 打开 `harmony/`，在「Project Structure → Signing Configs」里用自动签名生成证书（仓库里的 `build-profile.json5` 已去掉签名信息），再构建 entry 模块。

Hub：

```powershell
powershell -ExecutionPolicy Bypass -File .\hub\install.ps1
```

## 说明

- 登录、配对、设备 token 都由运行中的 Hermes Hub / Hermes Agent 自己管理；仓库不含任何账号、密钥或本机路径。
- 安卓壳使用 debug 签名；鸿蒙壳签名需在本机用 DevEco 自动签名生成，因此发布的安装包签名与源码需分别对应。
- 安卓壳：发布包关闭 WebView 调试与混合内容；只有连接器页（localhost）或已连接主机留在 WebView 内，外链交系统浏览器；原生桥只对受信页面（https / 本机私网地址 / 连接器页）开放，iframe 子帧请求一律拦截。
- 鸿蒙壳：关闭 fileAccess 与混合内容；原生桥按当前页面地址校验来源；系统分享由页面就绪后主动取走（`__hermesPullPendingShare` → `getPendingShare`），取走后原生才清空，避免冷启动丢失。
- 连接器页：https 不再被自动补成 9119；保存服务器列表保留各自 profile；首次连接或换电脑地址需在页内确认。
- 上游依赖 Hermes Agent（NousResearch），本项目提供的是移动端壳与配套 Hub。
- 许可证：PolyForm Noncommercial License 1.0.0，仅限非商业用途；商业使用需另行取得授权（全文见 `LICENSE`）。
