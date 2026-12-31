# AgentHub 原生客户端（Android 4.3.0 / HarmonyOS 1.3.0 Beta）

AgentHub 原生 4.3.0：Android（Kotlin + Jetpack Compose）与 HarmonyOS NEXT（ArkTS + ArkUI）双端原生实现，不使用 WebView。两端共享协议文档与设计 token，不共享 UI 运行时。

## 目录

| 路径 | 说明 |
| --- | --- |
| `android/` | Android 原生工程（`com.tangxy.agenthub.native`，4.3.0 / versionCode 4，minSdk 24 / targetSdk 35） |
| `harmony/` | HarmonyOS 原生工程（`com.tangxy.agenthubnative`，1.3.0 / 1003000，compatibleSdkVersion 5.0.0(12)） |
| `design/tokens.json` | 双端共享的科技版冷青蓝设计 token |
| `RELEASE_NOTES.md` | 本次发布内容与已知限制 |
| `HARMONY-INSTALL.md` | 鸿蒙未签名 HAP 在 DevEco Studio 中签名并安装的步骤 |

旧版 WebView 壳继续保留在仓库根目录的 `web/`、`android/`、`harmony/`、`hub/`，与 `native/` 并存。

## 状态（4.3.0）

- **Android**：模拟器 + 真实 Hub 实测通过主要链路——多电脑/局域网扫描/登录/配对码、会话搜索（本地 + 全文消息匹配 + 其他电脑只读）、分组/置顶/重命名/删除、新建会话、流式正文/思考/工具、停止、审批与澄清（多选/可跳过）、附件（≤16 MB，>8 MB 分块）、草稿与发件箱、失败消息重试与排队中、历史消息 REST 兜底与分页、会话列表离线缓存、语音输入与朗读、会话操作（压缩/分叉/回退/模型/思考强度/导出）、斜杠命令、跨会话待办收件箱、待办、工作台、设置与更多设置、设备管理、通知与深链、文本分享入站、全局 WS、Profile 切换、Cron 管理、技能、文件只读/分块预览/保存、Git 读写。426 个 JVM 单测全部通过。
- **HarmonyOS**：功能与 Android 主线对齐，已通过 Hvigor 构建与 17 套 Node 纯逻辑测试；**未签名、未经真机运行验证**，按 Beta 提供。运行期需要电脑端 Hub 0.1.3。
- **已知限制**：通知是本地在线提醒，不是服务端推送；Android 离开前台或进程被杀、鸿蒙退到后台后不保证收到通知；未实现的增强项见 `RELEASE_NOTES.md`。

## 构建 Android

需要 JDK 17+（推荐 21）与 Android SDK（platform 35、build-tools 35）。

```bash
cd native/android
gradle :app:assembleDebug :app:testDebugUnitTest --offline
```

发布签名：在 `native/android/keystore.properties` 配置 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`（示例见 `.gitignore` 排除项），`gradle :app:assembleRelease` 会读取并签名；没有该文件时 release 构建不签名。**不要把 keystore 与口令提交到仓库。**

## 构建 HarmonyOS

需要 DevEco Studio（含 HarmonyOS SDK）与 JDK。未签名构建：

```bash
cd native/harmony
bash build-unsigned.sh
```

## 连接与使用

1. 电脑端运行 Hub 0.1.3（`/hub/health` 返回 `version: 0.1.3`），默认监听 `9119`。
2. 手机与电脑同一 Wi-Fi：在 app 添加电脑 `http://<电脑IP>:9119`（或局域网扫描），用电脑端 Web 登录的账号密码登录；也可用电脑上 `python -m hermes_hub pair` 显示的 6 位配对码配对后再登录。
3. 支持多台电脑保存与切换；每台电脑按 profile 区分空间。

## 协议说明

- 会话/流式/审批/澄清/命令走 WebSocket JSON-RPC（`prompt.submit` 幂等 `submission_id`、`approval.respond`、`clarify.respond`、`session.mutate`、`command.dispatch` 等）。
- 管理类接口走 Hub 代理的 REST（`/api/sessions`、`/api/cron/jobs`、`/api/git/review/*`、`/api/audio/*`、`/api/model/options`、`/hub/files/read-chunk`、`/hub/peers/*` 等）。
- 审批待办：`session.active_list` + `session.events.since` 的 `open_requests` 跨会话聚合。

## 已知限制

- 无服务端推送；后台通知依赖进程/WS 存活。
- 鸿蒙端为未签名 Beta，无真机运行验证。
- 其他电脑只读正文为纯文本；鸿蒙保存文件走 DocumentViewPicker。
