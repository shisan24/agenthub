# AgentHub 原生客户端（Android 4.1.0 / HarmonyOS 1.1.0 Beta）

AgentHub 原生 4.1.0：Android（Kotlin + Jetpack Compose）与 HarmonyOS NEXT（ArkTS + ArkUI）双端原生实现，不使用 WebView。两端共享协议文档与设计 token，不共享 UI 运行时。

## 目录

| 路径 | 说明 |
| --- | --- |
| `android/` | Android 原生工程（`com.tangxy.agenthub.native`，4.1.0 / versionCode 2，minSdk 24 / targetSdk 35） |
| `harmony/` | HarmonyOS 原生工程（`com.tangxy.agenthubnative`，1.1.0 / 1001000，compatibleSdkVersion 5.0.0(12)） |
| `design/tokens.json` | 双端共享的科技版冷青蓝设计 token |
| `RELEASE_NOTES.md` | 本次发布内容与已知限制 |
| `HARMONY-INSTALL.md` | 鸿蒙未签名 HAP 在 DevEco Studio 中签名并安装的步骤 |

旧版 WebView 壳继续保留在仓库根目录的 `web/`、`android/`、`harmony/`、`hub/`，与 `native/` 并存。

## 状态（4.1.0）

- **Android**：模拟器 + 真实 Hub 实测通过主要链路——多电脑/局域网扫描/登录/配对码、会话搜索/分组/置顶/重命名/删除、新建会话、流式正文/思考/工具、停止、审批与澄清（多选/可跳过）、附件（≤16 MB，>8 MB 分块）、草稿与发件箱、失败消息重试与排队中、历史消息 REST 兜底与分页「加载更早消息」、会话列表离线缓存、待办、工作台、设置与更多设置、设备管理、通知与深链、文本分享入站、全局 WS、Profile 切换、Cron、技能、文件只读、Git 只读。197 个 JVM 单测全部通过。
- **HarmonyOS**：功能与 Android 主线对齐，已通过 Hvigor 构建与 8 套 Node 纯逻辑测试；**未签名、未经真机运行验证**，按 Beta 提供。运行期需要电脑端 Hub 0.1.3。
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

产出 `entry/build/default/outputs/default/entry-default-unsigned.hap`，不能直接安装。真机需在 DevEco Studio 登录华为账号并启用自动签名后 Run，详见 `HARMONY-INSTALL.md`。

## 电脑端 Hub

原生端连接 AgentHub Hub（默认端口 9119）。鸿蒙的 WS 握手依赖 Hub 0.1.3 起的原生 ticket Origin 支持；Android 在 Hub 0.1.2 下可用，但建议两端统一升级到 0.1.3。Hub 源码在仓库根 `hub/`，发布包中附 `hermes-hub-0.1.3.zip`。

配对码：在电脑 Hub 目录运行 `python -m hermes_hub pair` 查看 6 位配对码（10 分钟有效）；手机端配对后仍需账号密码登录上游。

## 说明

- 原生端不包含任何账号、token、keystore 或本机路径。
- 登录后 Cookie 在 Android 使用 Android Keystore AES-GCM 加密存储；鸿蒙使用 AssetStore。草稿、发件箱、离线会话列表缓存保存在应用私有存储。
- 上游连接 Hermes Agent。许可证见仓库根 `LICENSE`。
