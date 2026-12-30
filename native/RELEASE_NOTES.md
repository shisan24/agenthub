# AgentHub 原生 4.1.0 发布说明

## Android 原生 4.1.0（versionCode 2，release 签名）

- **历史消息 REST 兜底**：`session.resume` 快照缺失/不完整时按 `GET /api/sessions/{id}/messages?order=latest&limit=100` 补齐；支持 `before_cursor` + `pagination.has_more/next_cursor` 分页，聊天顶部「加载更早消息」，合并去重，不打断流式；加载失败可重试。
- **会话列表离线缓存**：按电脑 + Profile 缓存最近 200 条会话关键字段（不含正文）；冷启动先显示缓存并标记「离线缓存」，联网后刷新；退出登录/删除电脑清理缓存。
- **失败消息重试 / 排队**：发送被拒或回执不明的消息气泡显示状态与「重试」；重试前先 `session.resume`，沿用原 `submission_id` 与附件（回执不明需二次确认）；`queued` 回执显示「排队中」。
- **澄清多选 / 可跳过**：多选题 checkbox 多选提交；必填题校验，非必填题可「跳过此题」；当前会话与全局待办深链共用。
- **配对码连接**：登录页可在「账号密码 / 配对码」切换，输入电脑上 `python -m hermes_hub pair` 显示的 6 位配对码 + 设备名；成功后引导完成账号密码登录（配对只下发设备 cookie，不替代上游登录）；已有上游 cookie 时直接进入会话。
- **设备管理**：设置页新增当前设备卡片与「配对设备」页；展示设备名/ID/创建/最近活动/到期；手机端只可见自己（其他设备请在电脑上管理），支持撤销本机配对并清理本地登录状态。
- 修复鸿蒙侧同类问题后的对齐：登录态判定区分设备 cookie 与上游登录 cookie（Android 原有 `hasUpstreamCookiesFor`）。
- 测试：197 个 JVM 单测全部通过；模拟器实测历史兜底/离线缓存/重试/澄清多选/配对码与设备撤销。

## HarmonyOS 原生 1.1.0 Beta（未签名 HAP）

- 与 Android 4.1.0 同等功能：历史消息 REST 兜底与分页「加载更早消息」、会话列表离线缓存、失败消息重试与排队中、澄清多选/可跳过、配对码连接、设备管理与登录态三态（已登录/已配对待登录/未登录）。
- 逻辑测试 8 套全部通过（chat-reducer 13、m3 10、m4 11、m5 10、m6 11、m7 8、m8 8、m9 11 组）；HAP 2,922,723 B。
- 仍为未签名 Beta，运行期未真机验证；需电脑端 Hub 0.1.3。

## Hub 0.1.3

- WebSocket 同源校验支持携带一次性 ticket 的原生客户端（系统接管 Origin 的鸿蒙等），浏览器跨站防护不放宽。
- 修复 Windows 下 peers 配置锁并发读写偶发失败；安全测试 40 项通过。

## 兼容说明

- 原生 Android 包名 `com.tangxy.agenthub.native`，与旧 WebView 壳（`com.tangxy.agenthub`，3.12）不同，可共存，不覆盖升级。
- 旧 WebView 壳的「检查更新」读最新 Release 的 `manifest.json`：网页 0.31.0、旧安卓壳 3.12、Hub 0.1.3，不会误提示升级到原生 4.x。
- 通知为本地在线提醒，不是服务端推送；鸿蒙退到后台/Android 进程被杀后不保证收到通知。
- 未实现增强项（语音输入、TTS、斜杠命令、模型切换、Git 写操作、Cron 编辑、文件保存、对端 peers、应用商店上架）仍列为后续工作。

## 发布包

- `AgentHub-android-native-4.1.0.apk`
- `AgentHub-harmony-native-1.1.0-unsigned.hap`
- `AgentHub-native-4.1.0.zip`
- `hermes-hub-0.1.3.zip`
- `SHA256SUMS.txt`、`manifest.json`

Android keystore 与口令文件不随包分发；升级同包名需用同一签名 keystore。
