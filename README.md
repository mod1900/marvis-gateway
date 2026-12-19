# Marvis 反代（MarvisGateway）

一个轻量 Android App，支持：

- **本机反代**：登录自己的腾讯 Marvis（马维斯）账号，把登录态转为本机 OpenAI Chat Completions 接口；
- **外部接口**：连接已有 magpie / OpenAI 兼容服务，自动发现模型并兼容 `marvis/...` 模型 ID。

- 应用名：**Marvis 反代**
- 包名：`app.marvis.gateway`
- 版本：0.0.2（versionCode 14）
- 源码：https://github.com/mod1900/marvis-gateway
- 更新清单：https://github.com/mod1900/marvis-gateway-updates
- 最低系统：Android 8.0（API 26）
- 本机默认地址：`http://127.0.0.1:8787/v1`
- 默认模型：`deepseek-v4-1-flash-261017-antidowngrade`（上游槽位 `deepseek-v4-pro-external`）

> 本机反代是非官方工具。Marvis 并未授权把账号额度用于第三方客户端，存在风控、限流、互踢或封号风险，建议只用自己的备用账号，并自行承担风险。外部服务由第三方运营，请注意对话隐私和凭证安全。

## 1. 连接 magpie 外部接口

1. 在「设置」填写 Base URL（例如 `https://example.com/v1`）和自己的 API Key；
2. 点 **测试连接并获取模型**；
3. 从模型下拉列表选择，或让 App 自动匹配；
4. 保存后回到「对话」使用。

模型解析兼容：

- `marvis/hy4` ↔ `hy4`；
- `main-auto`、真实模型名 `deepseek-v4-1-flash-261017` → 防降级模型；
- 外部 `/v1/models` 返回的 ID 与 `display_name`；
- 旧版持久化的数字模型下标（本机反代）。

App 不内置任何第三方 API Key。可选联网测试也只从环境变量读取凭据，不会把凭据写进源码或 APK。

## 2. 登录自己的 Marvis

1. 打开「反代」页，点 **QQ 登录** 或 **微信登录**；
2. 在 App 内授权页完成登录：
   - QQ：按页面提示登录并授权；
   - 微信：扫码授权，可截图后从微信扫一扫的相册识别，或复制链接到另一台设备扫码；
3. 成功后自动换取登录态、启动本地服务，并显示昵称和今日额度。

如果授权页打不开，可用系统浏览器完成授权，再复制完整的 `marvis_oauth?...&code=...` 回调地址，回 App 点「粘贴回调」。

登录态使用 Android Keystore 加密保存在本机。

## 2.1 多账号

「反代」页账号卡右上角点「账号 / 切换账号」可以：

- 查看所有已保存账号，点一下切换当前账号（切换后新请求立即用新账号，不用重启服务）；
- **添加 QQ / 微信账号**：可以同时保存多个账号，各自独立保存登录态（Keystore 加密）、设备指纹（qimei36）和**独立的 guid（客户端实例 ID）**；
- 移除任意账号；移除当前账号时会自动切到下一个已保存账号；
- 某个账号被上游判定登录失效时，会保留在列表里标成「登录已失效」并给出「重新登录」，不再静默消失。

同一时间只有一个「当前账号」，本机反代、额度、自检、App 内对话都跟随当前账号。

> 为什么每个账号要独立的 guid：上游把登录态绑定在「登录时用的 guid」上，多个账号共用一个 guid 会互相顶号（表现就是登录了 B，A 被退出）。现在每次点「添加账号」都会生成一枚新的 guid，随该账号保存，刷新、对话、出票都用它自己的 guid；登录兑换请求也会带上和对话链路一致的设备头（`X-Device-GUID` / `Ual-Access-Login-Type: 6` / `Marvis-Protocol-Version: 1000` / `Ual-Access-MarvisExt`）。
> 从 0.0.1 升级上来：0.0.1 里添加的第二个账号和原账号共用旧 guid，已经被顶掉的账号请在「切换账号」里点「重新登录」（或移除后重新添加）一次，之后就会拿到自己的 guid；原账号不用动。

### 4100404 风控防护

依据《供应商修复说明》的实测结论（刚恢复时连续压测容易再次触发风控、同一账号重试不会解除拦截）：

- 某个账号收到 `4100404` 后进入 **60 秒冷却**，冷却期内不再向它发请求（直接返回 `risk_cooldown` 提示）；
- 如果还保存了其它账号，**自动切换到下一个未冷却的账号重试本次请求一次**（最多切 3 个），客户端无感；
- 「上游自检」做了 5 秒节流，自检被风控同样进入冷却；
- `uskey` 仍由随包 `libqimei.so` 按本次请求的七个 bus_info 字段现签（`marvisAgentTag` / `marvisConversationID` / `marvisResponseID` / `marvisScene` / `model` / `nonce` / `originOpenID`），与修复说明里的 `getUskey("marvis", busInfo)` 一致。

## 3. 其他客户端连接本机网关

| 配置项 | 值 |
| --- | --- |
| API 类型 | OpenAI 兼容 / OpenAI Chat Completions |
| Base URL | `http://127.0.0.1:8787/v1` |
| API Key | App 里 `mv-` 开头的本地 Key |
| 模型 | `deepseek-v4-1-flash-261017-antidowngrade` 或 `hy4` |

同一 Wi-Fi 的电脑/平板可打开「允许局域网访问」，再使用页面显示的 `http://<手机IP>:<端口>/v1`。公共 Wi-Fi 下不要开启，也不要泄露 Key。

### 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 运行状态、登录状态、当前模型（无需 Key） |
| GET | `/v1/models` | 模型列表（需要 Key） |
| POST | `/v1/chat/completions` | 聊天，支持 `stream: true`（需要 Key） |
| OPTIONS | `*` | CORS 预检 |

鉴权支持 `Authorization: Bearer mv-...` 和 `x-api-key: mv-...`。`/v1/messages`、`/v1/responses` 会返回明确的不支持提示。

## 4. magpie 兼容细节

- 对外接受 `marvis/` provider 前缀，发往腾讯时移除；
- 默认槽位从旧 `main-auto` 迁移到 `deepseek-v4-pro-external`；
- 保留 `hy4` 及旧 Claude / GPT / Hy3 槽位的手动识别，但模型列表只展示当前两项；
- 删除空 `tools: []`，避免上游把函数调用写成正文 DSML；
- 补全嵌套 tool schema 的 `type: "object"`；
- 默认兜底首行：`你是运行在开发者终端里的编程助手`；
- 发送前恒定改写 system / developer 里的英文身份句（只换身份本体，同位语与后续约束原样保留），对齐 magpie 0.13.27；
- `4100406 / 非法请求` 触发首行改写重试；
- `4100402` 归为模型不可用；
- 瞬时 `3000101` 用同一报文自动重试一次；
- 保留登录过期自动续期；`4100404` 不重试，直接如实上报并给出可核对信息。
- 每次请求由官方 QIMEI SDK 出票（见第 6 节），出票失败直接报错并说明原因，不会硬发一个必被拦的请求。

## 5. 看日志

底部第 3 个 Tab「日志」是完整的运行日志页：

- 每次请求都有模型、HTTP 状态码、耗时和上游原话，错误条目前会用红点标出，Tab 上带错误数角标；
- 可按「全部 / 请求 / 警告 / 错误」筛选，可按模型名、状态码或正文关键词搜索；
- 点条目展开「详情」，里面有请求体片段、上游原始响应、异常堆栈；
- 「复制」把当前日志拷到剪贴板，「导出」（右上角分享）生成 txt 交给微信 / 邮件 / 网盘；
- 日志同时写入 `files/logs/gateway.log`（512KB 轮转），App 被杀或重启后仍能看到上一次运行的记录；
- 「记录请求正文」默认开启，只存本机、每条截断 1.5KB，用来排查乱码和参数错误；介意可以把开关关掉。

运行中日志刷新做了 200ms 节流，大量请求时也不会拖慢界面；列表很长时可关掉「实时刷新」再滚动，避免被新日志顶走。

## 5.1 应用内更新

- 启动时每 24 小时静默检查一次 GitHub 上的版本清单 `mod1900/marvis-gateway-updates/update.json`（raw / jsDelivr 共三个地址依次回退）；
- 发现 `versionCode` 更大的版本就弹窗：点「立即更新」在 App 内下载 APK（支持直接链接与 `.b64` 文本镜像），校验大小与 SHA-256 后交给系统安装器覆盖安装；
- 首次使用需在系统弹窗里允许本应用「安装未知应用」；同签名覆盖安装，账号、设置与日志都保留；
- 「设置」页底部「版本与更新」可以手动检查、查看进度和当前版本号。

## 6. 常见问题

- **模型无效**：外部服务在「设置」重新获取模型；本机反代换用默认防降级模型或 `hy4`。
- **401 登录过期**：App 自动续期并重试；仍失败需重新登录。微信登录态约 2 小时，QQ 约 30 天。
- **对方模型说收到的消息是乱码（显示为 `?` / ``）**：2.5.1 已修：第三方客户端只发 `Content-Type: application/json`（不带 charset）时，旧版按 US-ASCII 解码请求体，中文全变成问号。升级后重启反代即可。
- **403 / 4100406 非法请求**：把「系统提示词首行」设为「被拦时」或「总是」。
- **4100404 风控**：uskey 由随包携带的官方 QIMEI SDK（`libqimei.so`）按本次请求现签。仍被拦时账号会自动冷却 60 秒；已保存多个账号会自动切到下一个重试。也可以在「账号」弹窗里添加备用账号，或在「高级工具」里点「更换设备指纹」换一台设备后再自检。还不行再用官方客户端在同一网络确认账号可用、对比 Wi-Fi 与移动数据、隔一段时间再试。「上游自检」可绕过本机网关直接看上游原话。
- **设备指纹申请失败 / 设备指纹出票失败**：`qimei36` 申请或 SDK 出票失败，前者多为网络问题，后者说明手机架构不支持（当前仅 arm64-v8a）。
- **Cloudflare 1010**：外部服务的防火墙拦截当前客户端或网络，请换网络或联系服务提供方。
- **后台断连**：允许通知，把电池策略设为「不限制 / 允许后台活动」。
- **端口变化**：8787 被占用时会尝试 8788–8794，以页面显示为准。

## 7. 协议要点（维护者）

上游：`https://yybadaccess.3g.qq.com`。

- 推理：`POST /v1/chat/completions`；`model` 是槽位名，不是真实模型名。
- 模型网关 UA：`AsyncOpenAI/Python 2.32.0`；请求头带 `Ual-Access-Openid / Access-Token / Login-Type / Guid / MarvisExt`。
- `MarvisExt` 是紧凑 JSON：`qimei36` / `osVersion` / `guid` / `uskey` / `nonce` / `reqScene` / `taskType` / `clientVersion` / `isIoa`。
- **uskey 必须由官方 QIMEI SDK 按本次请求现签**（上游 2026-11-17 16:42 起校验）：随机字节和自签的 376 字节旧格式一律 `403 / 4100404`。
  2.5.0 随包携带参考仓库验证过的 `libqimei.so`（arm64-v8a，原 `libqimei_patched.so`），通过 `com.tencent.qimei.codez.jni.X.uk(appKey, qimei36, guid, "marvis", bus_info)` 出票，Android 票据约 332 字符。
  bus_info 是七字段——`marvisAgentTag` / `marvisConversationID` / `marvisResponseID` / `marvisScene` / `model` / `nonce` / `originOpenID`，
  其中 `model` 必须与请求体一字不差；这些值同时写进 `Marvis-AgentTag` / `Marvis-Conversation-ID` / `Marvis-Response-ID` / `Marvis-Scene` 请求头。
  对话链路 `Ual-Access-Login-Type` 固定发 `6`，并带 `Ual-Access-Requestid`（UUID）；conversation id 是 `conv_` + 32 位 hex，response id 是 `resp_` + 32 位 hex。
- `qimei36`（设备指纹）向 `https://snowflake.qq.com/ola/v2` 申请，按 openid 派生固定 MAC，同一账号跨请求、跨重启稳定，并落盘缓存。
  「更换设备指纹」会把设备代号 +1（MAC / guid 随之改变）并重新申请 qimei36，对应参考仓库的「风控后换设备码」。
- 登录回调：`/marvis_client_login/marvis_oauth`；换登录态必须带 `Ual-Access-Guid`，不能跟随 302。
- 续期：`/marvis_client_login/marvis_refresh_token`；body 的 `loginType` 恒为 `Marvis`，refresh token 返回空串时保留旧值。
- 用户信息：`/marvis_client/marvis_get_user_info`；额度：`/v3/marvis_get_wallet`。
- 业务签名：`md5(query + timestamp + accessKey + nonce)`，推理请求不加业务签名。

协议可能随官方客户端更新而变化，上游改动时以实际抓包为准。

## 8. 测试与构建

环境：JDK 17、Android SDK 35、Gradle 8.9。

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

- 38 项 JVM 测试通过，0 跳过（联网验收凭据由环境变量临时提供）；
- 发布构建当前关闭了 R8 压缩（构建机内存受限会导致卡死），因此安装包约 7.3 MB，功能不受影响；
- 覆盖模型前缀与槽位映射、外部 `/models` 解析、非流式对话、SSE、空 `tools`、嵌套 schema、首行改写、鉴权、续期、流式转发和错误重试；
- 签名：`app/mavis-release.keystore`，alias `mavis`，store/key password `mavis-local-build`；这是本地自签名证书；
- 产物：`app/build/outputs/apk/release/app-release.apk`。

## 9. 目录

```
app/src/main/java/app/marvis/gateway/
├── marvis/     Marvis 协议、OAuth、账号与加密存储
├── proxy/      NanoHTTPD 网关、请求适配、前台服务、界面
├── network/    OpenAI 客户端、模型发现、SSE 解析
├── ui/         对话、登录 WebView、设置、主题
└── security/   Android Keystore AES-GCM
```

## 10. 版本

> 版本号规则：从 0.0.1 重新开始，每次更新只缓慢递增第三位（0.0.1 → 0.0.2 → 0.0.3…），只有大改版才动第二位。`versionCode` 每次构建 +1（不低于上一次已发布的值，保证能覆盖安装）。

- **0.0.2**：修复多账号「登录另一个账号，原账号被退出」——每个账号的登录都生成独立 guid（客户端实例 ID）并随账号保存，登录兑换补齐设备头（`X-Device-GUID` / `Ual-Access-Login-Type` / `Marvis-Protocol-Version` / `Ual-Access-MarvisExt`）；登录 WebView 每次清掉残留 Cookie，添加账号不再沿用上一个账号；刷新被判失效的账号不再静默删除，改为在账号列表标记「登录已失效」并提供「重新登录」。
- **0.0.1**：多账号（添加 / 切换 / 移除，登录态各自加密保存，旧单账号数据自动迁移）；4100404 风控防护（账号 60 秒冷却 + 多账号自动切换重试 + 自检节流）；应用内更新（GitHub 版本清单、应用内下载校验、系统安装器覆盖安装、设置页「版本与更新」）；性能（账号令牌常驻内存，网关每条请求不再读盘 + Keystore 解密）；版本号重新从 0.0.1 开始。
- **2.5.2**：首页重排，去掉重复的日志预览卡（日志只留底部独立 Tab），「模型 / API Key / 局域网」合并为一张「连接」卡，自检、提示词首行、App 内对话收进默认折叠的「高级工具」，统一 20dp 圆角描边卡片；日志重做——独立「日志」页（筛选 / 搜索 / 展开详情 / 复制 / 导出 txt / 错误角标），日志落盘 512KB 轮转、重启可回看，并记录请求与响应正文、上游原话和异常堆栈；崩溃自动写日志。流畅性：日志从整页状态里移出，UI 每 200ms 最多刷新一次，不再每条日志触发整页重组；`SimpleDateFormat` 换成线程安全的 `DateTimeFormatter`。并发：NanoHTTPD 工作线程 8→16、OkHttp 调度器 32/16、读超时 5s→15s。
- **2.5.1**：修第三方客户端（DSH、Node fetch 等）发中文变乱码：请求体改由本机按 UTF-8 解码（NanoHTTPD 在 `Content-Type` 不带 `charset=` 时会按 US-ASCII 解码，中文变成 `?`），并补上 `Transfer-Encoding: chunked` 请求体支持。
- **2.5.0**：改用官方 QIMEI SDK（`libqimei.so`）按本次请求现签 uskey，替换自签的 376 字节旧票据；请求形态对齐参考仓库（`Login-Type: 6`、`Ual-Access-Requestid`、`conv_` / `resp_` id、官方客户端版本号）；新增「更换设备指纹」。
- **2.4.1**：4100404 提示里带上实际发出的场景 / agentTag 与 App 版本号，方便一眼确认跑的是不是新包。
- **2.4.0**：修复 4100404 的真正成因——上游自 2026-11-17 起校验 `uskey` 必须按本次请求的 bus_info 现签，随机字节一律被拦。新增纯 Kotlin 的 uskey 现签与 QIMEI 设备指纹申请（与社区参考实现逐字节对拍），`MarvisExt` 补 `qimei36`，`Marvis-*` 头与 bus_info 严格对应；模型列表新增主槽位 `deepseek-v4.1-flash-external`。
- **2.3.0**：新增「上游自检」（绕过本机网关直连上游，直接看上游原话）；发送前恒定改写 system/developer 英文身份句（对齐 magpie 0.13.27，只换身份本体、保留同位语与约束）；`4100406` 不再限定 403 才触发首行改写；4100404 提示改为分步骤、并给出实际槽位名。
- **2.2.0**：发送前自动拉起本机服务并修正端口；对话页显示未登录/未启动提示条；4100404 不再盲目重试，改为给出可核对的账号、槽位与设备信息；上游连接固定使用 HTTP/1.1，与 magpie 保持一致。
- **2.1.0**：修复 magpie 接口兼容性；新增模型自动发现与下拉选择、`marvis/` 前缀、新版默认槽位、空 `tools` 清理和新版错误码处理。
- **2.0.0**：腾讯 Marvis QQ/微信登录、本机 OpenAI 网关、局域网、自动续期、额度显示与 Marvis 品牌图标。
- 1.1.0：旧 MiniMax Mavis 版本，已废弃。
