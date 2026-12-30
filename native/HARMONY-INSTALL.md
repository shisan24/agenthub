# 鸿蒙端安装说明（Beta，未签名）

## 现状

- 随包 `AgentHub-harmony-native-1.0.0-unsigned.hap` 是未签名 HAP，**不能直接安装**；`hdc install` 会校验签名失败。
- bundleName：`com.tangxy.agenthubnative`，版本 1.0.0 / 1000000，compatibleSdkVersion 5.0.0(12)。
- 未经真机验证；运行期需电脑端 Hub 0.1.3（旧 Hub 会以 `1008 bad origin` 拒绝鸿蒙 WS 握手）。

## DevEco Studio 签名并安装

本机 DevEco Studio 版本为 26.0.1.450。以下菜单名称参考工程 spike 文档记录；不同 DevEco 版本的入口文字可能略有差异，以实际界面为准。

1. 用 DevEco Studio 打开工程 `native/harmony`。
2. 登录华为账号：通过 DevEco Studio 的账号入口登录（右上角账号区，具体入口随版本略有差异）。
3. 自动签名：打开 `File > Project Structure > Signing Configs`，勾选自动签名（Automatically generate signature），等待 DevEco 生成调试证书与 provisioning profile。新 bundle 必须重新生成；旧的 `com.tangxy.agenthub` 签名材料不能复用。
4. 连接设备：真机开启开发者模式与 USB 调试并连接电脑；或在 DevEco 的设备管理器启动模拟器（首次使用需先同意 HarmonyOS 软件服务协议）。
5. 安装到设备：
   - 直接点 DevEco 的 Run 即可签名、安装并启动；
   - 或构建已签名 HAP：在 DevEco 中执行构建（`Build > Build Hap(s)/APP(s)`，菜单名以实际版本为准），签名产物通常位于 `entry/build/default/outputs/default/entry-default-signed.hap`，再执行 `hdc install <signed.hap 路径>`（hdc 在 DevEco/OpenHarmony SDK 的 `toolchains` 目录）。
   - 仅需未签名包时可在工程根目录执行 `bash build-unsigned.sh`（需要 `JAVA_HOME=C:/Program Files/Huawei/DevEco Studio/jbr`），产出 unsigned HAP，不能直接安装。
6. 首次连接：确认电脑 Hub 已升级并重启到 0.1.3（`/hub/health` 返回 `"version":"0.1.3"`）；手机与电脑连同一 Wi-Fi；在应用里添加电脑，填 `http://<电脑IP>:9119` 或使用局域网扫描，然后登录。
7. 若连不上，先检查电脑防火墙是否放行 9119、手机与电脑是否同一子网（路由器未开 AP 隔离），并确认 Hub 版本为 0.1.3。

## 预期风险与限制

- WS 握手可能因设备/系统对 Origin、ticket 的处理差异失败（`1008 bad origin` 或鉴权失败）；失败说明运行期兼容问题尚未解决。
- 系统 API 兼容：文件选择器、PATCH、通知、分享等在不同设备/系统版本上可能表现不同。
- 鸿蒙端无后台保活；通知不是服务端推送，退后台或进程被杀后可能收不到。
- 签名与真机安装步骤本次未执行，HAP 按 Beta 提供，不应作为已验收正式版分发。
