# AgentHub 手机端

AgentHub 是手机端客户端与配套组件：网页前端、安卓壳、鸿蒙壳、Hub 反向代理。手机上连自己的电脑，看会话、发消息、处理审批/提问，并可在应用内检查更新。

## 版本亮点（原生 4.0.0）

- 新增原生双端客户端（`native/`）：Android（Kotlin + Compose）与 HarmonyOS NEXT（ArkTS + ArkUI），不使用 WebView
- 功能：多电脑/局域网扫描/登录、会话搜索与置顶/重命名/删除、新建会话、流式对话、停止、审批与澄清、附件、草稿/发件箱、待办、工作台、设置/更多设置、通知与深链、文本分享、Profile 切换、Cron、技能、文件只读、Git 只读
- 电脑端 Hub 0.1.3：WebSocket 同源校验支持携带一次性 ticket 的原生客户端（鸿蒙系统接管 Origin），不放松浏览器跨站防护
- Android release 签名包已验证主要链路；鸿蒙为未签名 Beta，仅编译与逻辑测试通过，待真机验证
- 旧 WebView 壳保持 0.31.0（`web/`、`android/`、`harmony/`、`hub/`）

## WebView 壳版本亮点（0.31.0）

- 网页：科技版界面与动效（统一设计 token、按压与转场动效、减动偏好自动降级）
- 通知与分享 V2：独立通知渠道与锁屏隐私文案；系统分享带 shareId 去重与回执
- 发件箱核对：回执不明的消息保留在本机发件箱，可重发、核对回执或确认已收到后移除
- Hub 0.1.2：peerId 稳定标识与 effectiveProfile
- 安卓壳 3.12（versionCode 16）

## 目录

| 路径 | 说明 |
| --- | --- |
| `native/` | 原生双端客户端（Android Kotlin/Compose、HarmonyOS ArkTS/ArkUI），见 `native/README.md` |
| `web/` | React + Vite 网页前端（旧版手机端界面） |
| `android/` | 旧安卓壳（Capacitor，内置连接器页） |
| `harmony/` | 旧鸿蒙壳（ArkWeb，内置连接器页） |
| `hub/` | AgentHub Hub（反向代理、登录页、配对与访问策略） |

## 检查更新

手机端「设置 → 关于 → 检查更新」会读取本仓库的 Release 最新版本，比较版本号后给出下载按钮（安卓 APK、鸿蒙 HAP、Web 前端包），并附 GitHub Release 链接。版本号来自 `web/src/next/OtherScreens.tsx` 的 `APP_VERSION`，与 Release 标签（如 `v0.29.1`）对应。

## 发布 Release

标签格式 `vX.Y.Z`，上传以下文件（名称里的版本号随发布变化）：

- `AgentHub-android-native-4.0.0.apk`：Android 原生 4.0.0（release 签名，包名 `com.tangxy.agenthub.native`）
- `AgentHub-harmony-native-1.0.0-unsigned.hap`：鸿蒙原生 1.0.0（未签名 Beta）
- `AgentHub-native-4.0.0.zip`：原生 4.0.0 发布包（APK、HAP、Hub 0.1.3、文档）
- `AgentHub-web-X.Y.Z.zip`：旧 Web 前端静态文件
- `AgentHub-hub-<Hub 版本>.zip`：Hub 安装包（当前 0.1.3）
- `SHA256SUMS.txt`

旧 WebView 壳的「检查更新」读取本仓库最新 Release；`v4.0.0` 为原生新包（不同包名，不是旧壳覆盖升级），旧壳用户仍可继续使用 0.31.0。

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

- 登录、配对、设备 token 都由运行中的 AgentHub Hub 与上游服务管理；仓库不含任何账号、密钥或本机路径。
- 安卓壳使用 debug 签名；鸿蒙壳签名需在本机用 DevEco 自动签名生成，因此发布的安装包签名与源码需分别对应。
- 安卓壳：发布包关闭 WebView 调试与混合内容；只有连接器页（localhost）或已连接主机留在 WebView 内，外链交系统浏览器；原生桥只对受信页面（https / 本机私网地址 / 连接器页）开放，iframe 子帧请求一律拦截。
- 鸿蒙壳：关闭 fileAccess 与混合内容；原生桥按当前页面地址校验来源；系统分享由页面就绪后主动取走，避免冷启动丢失。
- 连接器页：https 不再被自动补成 9119；保存服务器列表保留各自 profile；首次连接或换电脑地址需在页内确认。
- 上游连接 Hermes Agent（NousResearch）。
- 许可证：PolyForm Noncommercial License 1.0.0，仅限非商业用途；商业使用需另行取得授权（全文见 `LICENSE`）。
