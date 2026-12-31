# AgentHub 原生 4.3.0 发布说明

## Android 原生 4.3.0（versionCode 4，release 签名）

- **其他电脑只读会话（Hub peers）**：会话页底部/搜索时展示「其他电脑 · 只读」区，按对端分组（名称/状态/不可达原因/会话数）；无搜索 `limit=4`、有搜索 `limit=20`；点击对端会话只读查看正文（无输入框）。完整区分旧 Hub 不支持（404 无 errorCode）、未配置（`peers_not_configured`）、401 登录过期、409 重名候选、对端不可达（可重试）与空结果，不把失败显示成空列表；本地重复会话 id 过滤。
- **文件保存 + 大文本分块预览**：超过 500KB 的文本改走 `GET /hub/files/read-chunk`（128KB/块）增量解码，累计上限 1MB 并提示「仅预览前 1MB」；旧 Hub 404/非 JSON 回退整文件（≤2MB）；每块解析在 IO 线程，错误可重试并保留已加载内容；大文本渲染上限 60,000 字。文本视图新增「保存文件」（MediaStore Downloads，同名自动 ` (n)`，截断时注明保存的是预览部分）与「复制内容」；图片新增「保存图片」（`Pictures/AgentHub`）与「复制路径」；API<29 走系统文件选择器。
- **会话全文搜索区**：搜索词非空时 340ms 防抖请求 `GET /api/sessions/search?q=&limit=20`，旧响应丢弃；独立「消息内容匹配」区显示标题、折叠空白后的 snippet、「来自消息」标签；点击打开会话；加载中/失败重试（「全文搜索失败，仅显示本地结果」）/空结果不显示；与本地标题结果同 id 去重。
- 测试：426 个 JVM 单测全部通过（新增 M16 27、M17 40、M18 18）。

## HarmonyOS 原生 1.3.0 Beta（未签名 HAP）

- 与 Android 4.3.0 同等功能：其他电脑只读会话、文件保存与大文本分块预览、会话全文搜索区。
- 逻辑测试 17 套全部通过（chat-reducer 13、m3 10、m4 11、m5 10、m6 11、m7 8、m8 8、m9 11、m10 8、m11 9、m12 7、m13 8、m14 6、m15 5、m16 6、m17 6、m18 6 组）；HAP 3,868,879 B。
- 仍为未签名 Beta，运行期未真机验证；需电脑端 Hub 0.1.3。保存走 DocumentViewPicker（未用相册权限）。

## Hub 0.1.3

- 无需升级。

## 兼容说明

- 原生 Android 包名 `com.tangxy.agenthub.native`，与旧 WebView 壳（`com.tangxy.agenthub`，3.12）不同，可共存，不覆盖升级。
- 通知为本地在线提醒，不是服务端推送；后台不保证收到通知。
- 仍未实现：应用商店上架、鸿蒙真机签名验收；其余原计划功能已覆盖。

## 发布包

- `AgentHub-android-native-4.3.0.apk`
- `AgentHub-harmony-native-1.3.0-unsigned.hap`
- `AgentHub-native-4.3.0.zip`
- `hermes-hub-0.1.3.zip`
- `SHA256SUMS.txt`、`manifest.json`

Android keystore 与口令文件不随包分发；升级同包名需用同一签名 keystore。
