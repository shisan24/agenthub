# AgentHub 原生 4.2.0 发布说明

## Android 原生 4.2.0（versionCode 3，release 签名）

- **语音输入**：输入栏麦克风按钮，运行时申请 `RECORD_AUDIO`；录音（MPEG-4/AAC，最长 60 秒）→ `POST /api/audio/transcribe` → 转写文本追加到输入框（可编辑、不自动发送）；权限拒绝/永久拒绝、未配置 STT、文件过大等中文提示；离页/切后台自动停录并释放。
- **朗读**：助手消息操作行「朗读 / 停止」，`POST /api/audio/speak` 取回音频并用 MediaPlayer 播放；自动清洗代码块并限制 4000 字；切换会话或离开页面时停止。
- **会话操作菜单**：压缩上下文（`session.mutate` compress，180 秒超时）、分叉为新会话（branch）、回退到某条用户消息（rewind，二次确认）、切换模型（`/api/model/options` + model）、思考强度（reasoning）、导出会话文本（预览/复制/系统分享）。每次修改前取 `mutation-snapshot` 的 revision/generation 栅栏，409 冲突有提示；同一时刻只允许一个操作。
- **斜杠命令**：进入聊天拉取 `commands.catalog`；输入 `/` 弹出补全列表（点击或键盘上下/回车/Tab/Esc）；`/new`、`/stop`、`/compress`、`/compact` 本地处理，其余走 `command.dispatch`（alias / prefill / send / skill / output 分派；未知命令回退为普通消息；失败保留输入）。
- **跨会话待办收件箱**：应用级 WS 在线时每 30 秒（重连/回前台也触发）调用 `session.active_list` + `session.events.since` 的 `open_requests`，最多 4 路并发；与当前会话待办合并去重；按 host+profile 持久化（≤100 条，重启保留）；待办页展示摘要/类型/时间并可点击进入对应会话；新待办本地通知（已通知 id 持久化去重）。
- **Git 写操作**：单文件暂存/取消暂存、提交（多行说明、可同时 push、二次确认）、推送当前分支；成功/失败提示与列表/diff 刷新。
- **定时任务管理**：新建（名称、cron 表达式 + 常用 chip、提示词）、编辑（仅提交改动字段）、删除、暂停/恢复、立即触发、取消运行、运行历史（时间/状态/摘要）；5/6 段 cron 本地校验。
- **同步修复**：从聊天页打开新会话时重置聊天状态（`key(sessionId, host, profile)`）；新增 4.1.0 以来 27 个 JVM 单测（合计 341 个全部通过）。
- 验证：模拟器 + mock Hub 走通语音/朗读、会话操作、斜杠命令、待办收件箱（含重启保留）、Git 写、Cron 管理关键 UI 路径；真实 9119 用脚本验证了 `commands.catalog`/`command.dispatch`、`session.active_list`/`events.since`、Git 写、Cron CRUD/trigger/runs、model/reasoning/branch/rewind 等契约。

## HarmonyOS 原生 1.2.0 Beta（未签名 HAP）

- 与 Android 4.2.0 同等功能：语音输入与朗读、会话操作菜单（压缩/分叉/回退/模型/思考强度/导出）、斜杠命令、跨会话待办收件箱（轮询/持久化/待办页/通知）、Git 写操作、定时任务管理。
- 逻辑测试 14 套全部通过（chat-reducer 13、m3 10、m4 11、m5 10、m6 11、m7 8、m8 8、m9 11、m10 8、m11 9、m12 7、m13 8、m14 6、m15 5 组）；HAP 3,574,252 B。
- 仍为未签名 Beta，运行期未真机验证；需电脑端 Hub 0.1.3。

## Hub 0.1.3

- WebSocket 同源校验支持携带一次性 ticket 的原生客户端（系统接管 Origin 的鸿蒙等），浏览器跨站防护不放宽。
- 修复 Windows 下 peers 配置锁并发读写偶发失败；安全测试 40 项通过。

## 兼容说明

- 原生 Android 包名 `com.tangxy.agenthub.native`，与旧 WebView 壳（`com.tangxy.agenthub`，3.12）不同，可共存，不覆盖升级。
- 旧 WebView 壳的「检查更新」读最新 Release 的 `manifest.json`：网页 0.31.0、旧安卓壳 3.12、Hub 0.1.3，不会误提示升级到原生 4.x。
- 通知为本地在线提醒，不是服务端推送；鸿蒙退到后台/Android 进程被杀后不保证收到通知。
- 仍未实现：文件保存/大文本分块、对端 peers、独立搜索区、应用商店上架、鸿蒙真机签名验收。

## 发布包

- `AgentHub-android-native-4.2.0.apk`
- `AgentHub-harmony-native-1.2.0-unsigned.hap`
- `AgentHub-native-4.2.0.zip`
- `hermes-hub-0.1.3.zip`
- `SHA256SUMS.txt`、`manifest.json`

Android keystore 与口令文件不随包分发；升级同包名需用同一签名 keystore。
