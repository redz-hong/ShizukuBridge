# ShizukuBridge

> 为 Minecraft Java 版模组打造的 Android 侧本地 HTTPS 桥接客户端：与 `ShizukuBridgeLib` 本地 HTTPS 服务配合，通过回环 TLS 与共享 Token 提供受鉴权的系统桥接能力。

[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)](#环境要求)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

## 目录

- [简介](#简介)
- [特性](#特性)
- [工作原理](#工作原理)
- [环境要求](#环境要求)
- [持续集成（GitHub Actions）](#持续集成github-actions)
- [构建与签名](#构建与签名)
- [使用](#使用)
- [HTTPS 接口](#https-接口)
- [Shizuku 与 Dhizuku 集成](#shizuku-与-dhizuku-集成)
- [安全机制](#安全机制)
- [项目结构](#项目结构)
- [文档与协议](#文档与协议)
- [参与贡献](#参与贡献)
- [版本记录](#版本记录)
- [许可证](#许可证)

## 简介

Minecraft Java 版（含 PojavLauncher / FCL 等移动端启动器）运行在独立的 JVM 中，无法直接访问 Android 系统能力。现在由 **`ShizukuBridgeLib`** 在 Minecraft 进程中启动本地 HTTPS 服务（默认 `127.0.0.1:47110`），**`ShizukuBridge`** 则作为 Android 侧 HTTPS 客户端连接该服务并携带共享 Token 进行鉴权。

- 包名：`com.hongzhong.shizukubridge`
- 当前版本：`1.4.2`（versionCode 11）
- 技术栈：Kotlin 2.0.21 · 传统 View + XML · Android 内置 `HttpsURLConnection` / `org.json` / Android Keystore · Shizuku 13.1.5 · Dhizuku API 2.5.4
- 网络角色：**仅作为 HTTPS 客户端**，不再在 Android 侧监听 HTTP/HTTPS 端口
- 体积小巧：无 AndroidX UI、无 Compose、无 OkHttp、无 NanoHTTPD、无 Gson

## 特性

- **HTTPS 客户端**：固定连接 `https://127.0.0.1:47110`，仅发送 `POST` JSON 请求。
- **证书固定**：使用随 APK 打包的 `assets/shizukubridge_cert.der` 精确信任 `ShizukuBridgeLib` 的自签名证书，不信任系统其他 CA；额外校验主机名与证书 SHA-256 指纹，并仅启用 TLS 1.2 / TLS 1.3。
- **共享 Token 鉴权与加密保存**：应用使用 `SecureRandom` 生成 32 字节（256 位）Token，自动校验并轮换旧版弱/非随机 Token；Token 使用 Android Keystore 中不可导出的 AES-256-GCM 密钥加密保存于 `files/token.enc`（权限 `600`），旧版明文 `files/token.txt` 迁移后删除。所有请求自动携带 `X-Bridge-Token`；Token 由用户在应用界面复制并配置给 `ShizukuBridgeLib`。
- **自动启动与通知守护**：`BridgeService` 随应用启动、开机完成（`BOOT_COMPLETED` / 快速开机）及应用更新（`MY_PACKAGE_REPLACED`）自动启动，返回 `START_STICKY` 由系统保活；常驻前台通知实时显示与 `ShizukuBridgeLib` 的连接状态并可点击打开应用，无需手动点击启动。每 5 秒携带 Token 调用 `POST /api/hello` 检查连通性。
- **息屏后台轮询保活**：`BridgeService` 在 `onCreate` 获取 `PARTIAL_WAKE_LOCK`（tag `ShizukuBridge::poll`，10 分钟超时自动释放），每次健康检查/命令轮询成功后重新 `acquire` 续期，`onDestroy` 与停止流程释放；应用启动时若未豁免电池优化，先弹窗说明再引导到系统电池优化白名单设置（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，带 `package:` URI，失败回退 `ACTION_APPLICATION_DETAILS_SETTINGS`；用户拒绝或取消后不再重复弹窗）。
- **Dhizuku 后台保活**：默认开启，在 Dhizuku 已激活为设备所有者且本应用已获授权时，通过 `Dhizuku.bindUserService` 在 Dhizuku 进程运行保活 UserService：Android 11+ 调用 `setUserControlDisabledPackages` 禁止用户强行停止/清除数据并豁免 App Standby Buckets；Android 15+ 反射调用 `setApplicationExemptions` 豁免休眠、电源限制与后台启动限制；Android 13+ 自动授予通知权限。所有调用均捕获异常并按系统版本降级，界面显示保活状态；关闭开关或手动停止服务时恢复应用管控与系统应用豁免，也可继续手动「停止服务」。
- **服务端命令本机执行**：每轮健康检查成功后调用 `POST /api/commands/poll` 拉取 `ShizukuBridgeLib` 下发的任务（响应包含任务类型 `action`/`taskType` 与 `devMode`），按类型分发：`vibrate`（`VibrationEffect`）、`playSystemSound`（`RingtoneManager`，失败回退 `ToneGenerator`）、`tts`（Android `TextToSpeech`，支持 rate/pitch/volume）、`notify`（`NotificationManager`，支持高优先级 `IMPORTANCE_HIGH` 与自定义提示音）、`shell`，随后调用 `POST /api/commands/result` 回传结果（Shell 结构化回传 `stdout`/`stderr`/`exitCode`）；执行记录（`/api/commands/vibrate` 等）显示在应用最近日志中。
- **哑终端安全模型**：所有 Shell 白名单/安全校验 100% 在 Minecraft 服务端 `ShizukuBridgeLib` 完成，客户端不做安全策略判断。普通模式（`devMode=false`）绝不使用 `sh -c`，通过 `ShizukuHelper.runProcess()`（Shizuku `newProcess` 远程进程）以参数数组执行服务端结构化下发的 `binary`/`fixedArgs`/`userArgs`，强制把二进制名映射为 `/system/bin/...` 绝对路径，并在固定选项与用户参数间插入 `--`；本地应用进程（untrusted_app）不直接执行命令，Shizuku 未就绪时返回 `503 shizuku_not_ready`。只有服务端明确标记 `devMode=true`（作者模式）时才通过 Shizuku 远程进程执行 `/system/bin/sh -c`，且服务端会在每次执行前向全服广播红色警告 `警告 作者模式 正在执行高危命令 <命令>`。
- **仅本机通信**：目标固定为回环地址 `127.0.0.1`，关闭明文流量（`usesCleartextTraffic="false"`）。
- **Token 界面管理**：默认脱敏显示 Token，支持点击眼睛图标显示/隐藏、长按复制及「复制 Token」按钮；仍保留手动「停止服务 / 启动服务」作为可选控制。
- **更多菜单与关于**：界面右上角为三个点「更多」按钮，点击展开菜单：「关于」（展示应用定位、HTTPS/Token 安全机制、自动启动与通知守护、Shizuku/Dhizuku 权限来源和当前版本号，并修复了关于文案 `%` 未转义导致的闪退）与「GitHub 源码」（在浏览器打开 `https://github.com/redz-hong/ShizukuBridge`）。
- **本机能力开关界面**：主界面提供「本地能力开关」卡片，可为通知、震动、TTS、剪贴板和 Shizuku 命令执行逐项开启/关闭，状态直接保存在 SharedPreferences 的 `cap_*` 键，无需连接服务端即可修改；TTS 与 Shell 默认关闭，开启后客户端才会执行对应任务。
- **低内存占用**：单线程 daemon 健康检查调度器、20 条内存环形请求日志，不写请求日志文件。
- **Shizuku / Dhizuku 权限状态与切换**：界面顶部可在 Shizuku（ADB/root 模型）与 Dhizuku（DeviceOwner 设备所有者模型）间切换并记住选择；独立检测各自四态，未授权时可直接发起对应授权请求。两种权限来源相互独立，切换不影响 HTTPS 客户端服务与 Token。
- **FCL 原生库插件识别**：Manifest 声明 `FCLNativePlugin` 元数据，可在 FCL 插件管理中被识别；不注入环境变量、不启动或停止本服务。
- **外部签名配置**：Release 构建在构建时从 `~/.android-keystores/shizukubridge/` 读取 keystore 与密码文件，不在仓库保存密钥。

## 工作原理

```text
ShizukuBridge Android 应用（HTTPS 客户端，不监听端口）
        │  POST https://127.0.0.1:47110/api/...
        │  X-Bridge-Token: <ShizukuBridge 应用提供的 Token>
        │  TLS + 固定证书校验（assets/shizukubridge_cert.der）
        ▼
ShizukuBridgeLib（Minecraft 进程内本地 HTTPS 服务端）
        │  先读取请求体 → Token 鉴权 → 路由 → 统一 JSON 响应
        ├──▶ /api/hello           服务与平台状态（含命令队列数量）
        ├──▶ /api/readFile        文件读取
        ├──▶ /api/writeFile       文件写入
        ├──▶ /api/playSystemSound 提示音命令入队（由 Android 客户端执行）
        ├──▶ /api/vibrate         震动命令入队（由 Android 客户端执行）
        ├──▶ /api/tts             文本转语音任务入队
        ├──▶ /api/notify          自定义通知任务入队（高优先级/提示音）
        ├──▶ /api/shell           服务端白名单/作者模式校验后 Shell 任务入队
        ├──▶ /api/commands/poll   拉取服务端下发的任务（含 taskType/action 与 devMode）
        ├──▶ /api/commands/result 回传结构化执行结果（含 stdout/stderr/exitCode）
        └──▶ /api/shutdown        停止本地 HTTPS 服务
```

1. 安装并打开 **ShizukuBridge**，应用自动生成/迁移 Token 并加密保存，同时自动启动客户端前台服务；应用界面「复制 Token」。
2. 将 Token 配置到 Minecraft 实例的 `ShizukuBridgeLib` 配置中并启动游戏，由 `ShizukuBridgeLib` 在 `127.0.0.1:47110` 启动 HTTPS 服务。
3. 打开 ShizukuBridge 后客户端服务自动进入前台并立即调用 `/api/hello`，之后每 5 秒检查一次连接状态并轮询 `/api/commands/poll` 执行服务端下发的震动/提示音/TTS/通知/Shell 任务；息屏期间通过 `PARTIAL_WAKE_LOCK` 保持 CPU 唤醒；开机和应用更新后也会自动启动。
4. 常驻通知显示客户端运行与连接状态，点击可打开应用；应用界面显示服务状态、目标地址 `https://127.0.0.1:47110` 与最近请求日志；若尚未豁免电池优化，首次启动会弹窗引导加入白名单（拒绝后不再打扰）；服务端执行 `/sbl vibrate` 或 `POST /api/vibrate` 后，客户端将在下一轮轮询中本机震动，日志新增 `/api/commands/vibrate ... HTTP 200` 记录；`ShizukuBridge` 本身不会监听任何本地端口。
5. 若已安装并激活 Dhizuku（Device Owner）且已授权本应用，客户端服务会自动绑定 Dhizuku 保活 UserService 并应用系统保活策略，无需把 ShizukuBridge 作为浮窗挂在前台；应用外仍可继续游玩，按需可在界面关闭「启用 Dhizuku 后台保活」开关。

## 环境要求

| 项目 | 要求 |
| --- | --- |
| Android | 8.0（API 26）及以上，targetSdk 35 |
| 构建 JDK | JDK 21（Termux 推荐 `$PREFIX/lib/jvm/java-21-openjdk`；字节码目标为 Java 17） |
| 构建工具 | Gradle Wrapper 8.9、Android Gradle Plugin 8.7.3、Kotlin 2.0.21、Android SDK Platform 35、Build-Tools 35.0.0 |
| 可选依赖 | [Shizuku](https://shizuku.rikka.app/) 应用（ADB/root 权限模型）与 [Dhizuku](https://github.com/iamr0s/Dhizuku) 应用（DeviceOwner 设备所有者模型）；相互独立，仅用于界面权限状态检测与授权请求 |
| 配套服务端 | `ShizukuBridgeLib`（Fabric 1.21.1 / Java 21 模组，本地 HTTPS 服务端） |

> Termux 环境使用系统原生 `aarch64` 的 `aapt2`。`gradle.properties` 已包含 `android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2` 与 `android.builder.sdkDownload=false`（SDK 组件已预装时禁止 AGP 联网拉取清单），`app/build.gradle.kts` 已指定 `buildToolsVersion = "35.0.0"`。离线环境可在命令后加 `--offline`。

## 持续集成（GitHub Actions）

`.github/workflows/android-ci.yml` 在 `push`、`pull_request` 和手动触发时运行：

- 使用 JDK 21（Temurin）与 Android SDK Platform 35 / Build-Tools 35.0.0；
- 通过 `-Pandroid.aapt2FromMavenOverride=<CI 本机 aapt2 路径>` 覆盖 Termux 专用路径；
- 执行 `./gradlew assembleDebug assembleRelease --console=plain --stacktrace`；
- 上传 Debug APK 与 Release APK 为构建产物（CI 无外部 keystore 时 Release 为未签名包）。

## 构建与签名

```bash
export JAVA_HOME="$PREFIX/lib/jvm/java-21-openjdk"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME=/data/data/com.termux/files/usr/tmp/opencode/android-sdk
export ANDROID_SDK_ROOT="$ANDROID_HOME"

# Debug 构建
./gradlew assembleDebug

# Release 构建（R8 代码压缩 + 资源压缩 + 外部签名）
./gradlew assembleRelease
```

产物位于：

- Debug：`app/build/outputs/apk/debug/app-debug.apk`
- Release：`app/build/outputs/apk/release/app-release.apk`（已签名）

Release 签名在构建时读取以下外部文件，项目中不保存任何密钥或密码：

- Keystore：`~/.android-keystores/shizukubridge/shizukubridge-release.p12`（PKCS12，别名 `shizukubridge`）
- 密码文件：`~/.android-keystores/shizukubridge/keystore-password.txt`

`app/build.gradle.kts` 仅在 keystore 与密码文件同时存在时启用 `release` 签名配置；缺失时 Release 产物为未签名 APK。可使用以下命令校验证书：

```bash
apksigner verify --verbose --print-certs app/build/outputs/apk/release/app-release.apk
```

> 请勿提交 keystore、密码文件、`local.properties`、Token 文件或构建产物。

## 使用

1. 安装并打开 **ShizukuBridge**，应用会自动生成随机 Token（旧版弱/非随机 Token 会自动轮换）并使用 Android Keystore AES-256-GCM 加密保存；同时自动启动客户端前台服务。
2. 点击「复制 Token」，将其配置到 `ShizukuBridgeLib`：
   - 新建 `config/shizukubridge-lib.properties`：

     ```properties
     port=47110
     token=从 ShizukuBridge 应用复制的 Token
     ```

   - 也支持 `-Dshizukubridge.token=...`、环境变量 `SHIZUKUBRIDGE_TOKEN`、`config/shizukubridge-token.txt`。当前版本不再生成明文 `files/token.txt`，升级时会迁移并删除旧明文文件，请通过应用界面复制 Token 进行配置。
3. 启动 Minecraft，让 `ShizukuBridgeLib` 启动 `127.0.0.1:47110` 的 HTTPS 服务。
4. 客户端服务随应用启动/开机/应用更新自动运行并由常驻通知守护，无需手动点击启动；界面显示「已连接」即表示 Token 校验通过且 HTTPS 服务可达。
5. 如需临时停止，可点击「停止服务」；应用不会关闭 `ShizukuBridgeLib` 的服务端，下次打开应用/开机后会再次自动启动。

**权限来源切换（可选）：** 状态卡片顶部「权限来源」可选择 `Shizuku` 或 `Dhizuku`，选择会保存到应用偏好并在重启后保持。选中来源显示对应四态与说明；当状态为 `no_permission` 时出现「请求 Shizuku 权限」/「请求 Dhizuku 权限」按钮。Dhizuku 需先在系统中安装并激活为设备所有者；切换来源不会启动、停止或改变本地 HTTPS 桥接连接。

**自动启动与常驻通知守护：**

- 打开应用（`MainActivity.onResume`）即自动启动 `BridgeService`，无需手动点击；
- 系统开机完成（`BOOT_COMPLETED` / `QUICKBOOT_POWERON`）和应用更新（`MY_PACKAGE_REPLACED`）时由 `BootReceiver` 自动启动；
- 服务 `onStartCommand` 除手动 `ACTION_STOP` 外均返回 `START_STICKY`（含前台启动失败/异常路径），被系统回收后由系统重建并恢复轮询与常驻通知；
- 前台服务使用 `specialUse` 类型并发布常驻通知（`setOngoing(true)`、`setOnlyAlertOnce(true)`），实时显示与 `ShizukuBridgeLib` 的连接状态，点击通知可打开应用；
- Android 13+ 首次打开应用会请求 `POST_NOTIFICATIONS` 权限，请允许以保证常驻通知和桥接通知正常显示；
- `BridgeService.onCreate` 获取 10 分钟超时的 `PARTIAL_WAKE_LOCK`（tag `ShizukuBridge::poll`），每次轮询成功后续期，`onDestroy`/停止时释放，避免息屏后 CPU 休眠冻结轮询（`WAKE_LOCK` 为普通权限，已声明）；
- 应用启动时检查 `PowerManager.isIgnoringBatteryOptimizations(packageName)`：未豁免时先弹出说明对话框（不静默跳转），用户确认后打开带 `package:` URI 的 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 系统页，异常时回退到 `ACTION_APPLICATION_DETAILS_SETTINGS`；用户拒绝/取消记录到 `bridge_ui_prefs` 的 `battery_optimization_prompted`，之后不再重复弹窗。

**Dhizuku 后台保活：**

- 界面状态卡片提供「启用 Dhizuku 后台保活（设备所有者）」复选框，**默认开启**，开关持久化于 `bridge_ui_prefs` 的 `dhizuku_keep_alive_enabled`；
- 需要先安装 Dhizuku 并将其激活为设备所有者，同时在应用内完成 Dhizuku 授权（状态显示 `ready`）；未就绪时界面显示等待提示，不影响前台服务与 HTTPS 桥接；
- 客户端服务绑定 Dhizuku UserService 后在 Dhizuku 进程执行 DeviceOwner 策略：
  - Android 11+：`DevicePolicyManager.setUserControlDisabledPackages` 禁止用户强行停止/清除数据，并自动豁免 App Standby Buckets；
  - Android 15+：反射尝试 `DevicePolicyManager.setApplicationExemptions`，豁免休眠（`EXEMPT_FROM_HIBERNATION`）、电源限制（`EXEMPT_FROM_POWER_RESTRICTIONS`）与后台启动限制（`EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION`）；若系统或权限不支持则记录日志并降级，不影响其他保活能力；
  - Android 13+：尝试通过 `setPermissionGrantState` 自动授予 `POST_NOTIFICATIONS`，保证常驻通知可见；
- 所有策略调用均使用 `try-catch` 防护，界面显示「已生效 / 等待 / 失败」状态与具体原因；
- 关闭该开关或手动点击「停止服务」时，会尝试恢复本应用的 `setUserControlDisabledPackages` 条目并清除系统应用豁免（已自动授予的通知权限不会主动撤销）；如 Dhizuku 暂时不可达，会在其恢复就绪后清理；
- 使用 Shizuku 或未启用 Dhizuku 时，仍保持原有的前台服务 + 常驻通知 + `START_STICKY` 守护；如遇个别 OEM 省电策略，可在系统设置中额外将 ShizukuBridge 设为“无限制 / 允许后台运行”。

**手动唤醒客户端前台服务（adb，可选）：**

```bash
adb shell am start-foreground-service -n \
  com.hongzhong.shizukubridge/.BridgeService \
  -a com.hongzhong.shizukubridge.action.WAKE
```

应用界面「复制唤醒命令」按钮可一键复制该命令。

客户端处理的 Intent Action：`com.hongzhong.shizukubridge.action.WAKE` / `START`（启动或唤醒客户端服务）、`com.hongzhong.shizukubridge.action.STOP`（手动停止）与 `com.hongzhong.shizukubridge.action.REFRESH_KEEPALIVE`（刷新 Dhizuku 后台保活状态，内部使用）。应用界面保留「启动服务」（异常恢复用）与「停止服务」按钮。

> 端口固定为 `47110`：客户端不会探测其他端口；如需修改端口，需要同时调整 `ShizukuBridgeLib` 与客户端代码中的 `BridgeService.DEFAULT_PORT`。

## HTTPS 接口

当前客户端通过 `BridgeHttpClient` 封装以下 HTTPS 接口（服务端由 `ShizukuBridgeLib` 提供）：

- 服务地址：`https://127.0.0.1:47110`
- 请求方式：仅 `POST`，请求与响应均为 JSON
- 鉴权请求头：`X-Bridge-Token: <token>`，**所有接口（包括 `/api/hello`）都必须携带**
- 请求体上限：1 MiB，超出返回 `413 payload_too_large`
- 统一响应格式：

```json
{ "ok": true, "data": { } }
{ "ok": false, "error": "错误标识" }
```

| 接口 | 请求体 | 响应 `data` |
| --- | --- | --- |
| `POST /api/hello` | 可空或 `{}` | `version`、`service`、`port`、`android`、`windows`、`pendingCommands`、`inFlightCommands`、`devMode` |
| `POST /api/readFile` | `{"path":"..."}` | `content`：Base64 字符串；读取失败为 `null` |
| `POST /api/writeFile` | `{"path":"...","data":"<Base64>"}` | `written`：布尔值（自动创建父目录、覆盖写入） |
| `POST /api/playSystemSound` | `{"soundId":"..."}` | `queued`：`true`、`commandId`、`soundId`（入队由 Android 客户端执行） |
| `POST /api/vibrate` | `{"milliseconds":200}` | `queued`：`true`、`commandId`、`milliseconds`（0~60000 ms，入队由 Android 客户端执行） |
| `POST /api/tts` | `{"text":"你好","rate":1.0,"pitch":1.0,"volume":1.0}` | `queued`：`true`、`commandId`（文本上限 500 字符，rate/pitch 0.1~4.0，volume 0~1） |
| `POST /api/notify` | `{"title":"标题","text":"正文","channel":"bridge","priority":"high","sound":"alarm"}` | `queued`：`true`、`commandId`（priority 为 low/default/high，sound 支持内置提示音名或 content:// URI） |
| `POST /api/shell` | `{"command":"getprop ro.build.version.release"}` | `queued`：`true`、`commandId`、`devMode`（普通模式越界命令返回 403 且绝不入队；作者模式跳过白名单并全服广播红色警告） |
| `POST /api/commands/poll` | `{}` 或 `{"max":16}` | `commands`：待执行任务数组，每项含 `id`、`action`、`taskType`、`payload`、`createdAtMillis`；顶层含 `devMode` |
| `POST /api/commands/result` | `{"id":"...","ok":true,"status":200,"detail":"...","durationMs":12,"stdout":"...","stderr":"...","exitCode":0}` | `recorded`：`true`、`id`、`action`、`ok`、`status` |
| `POST /api/shutdown` | `{}` | `bye`：`true`，约 300ms 后停止本地 HTTPS 服务 |

`BridgeService` 每轮调用 `/api/hello` 检查连接，成功后调用 `/api/commands/poll` 拉取任务；`CapabilityExecutor.executeRemoteCommand()` 按 `action`/`taskType` 分发：`vibrate`（检查 `cap_vibrate` 后 `VibrationEffect`）、`playSystemSound`（`RingtoneManager`，失败回退 `ToneGenerator`）、`tts`（检查 `cap_tts` 后 `TextToSpeech`，`Bundle` 传入 volume）、`notify`（检查 `cap_notify` 后 `NotificationManager` 高优先级/自定义提示音通道）、`shell`（检查 `cap_shizuku_exec` 后交给 `ShellExecutor`：通过 Shizuku 远程进程执行，普通模式参数数组 + 绝对路径映射 + `--` 分隔，作者模式 `/system/bin/sh -c`），随后通过 `/api/commands/result` 回传结果（Shell 附 `stdout`/`stderr`/`exitCode`）并把执行记录写入内存日志（如 `/api/commands/vibrate`）。`BridgeHttpClient` 仍封装 `readFile` / `writeFile` / `playSystemSound` / `vibrate` / `shutdown` 等接口。

通用状态码：`400 invalid_json` / 参数错误、`401 unauthorized`、`404 not_found` / `unknown_command`、`405 method_not_allowed`、`413 payload_too_large`、`500 internal_error`、`503 command_queue_full`。

示例（使用 `ShizukuBridgeLib` 打包的证书校验服务端）：

```bash
curl --cacert ../ShizukuBridgeLib/src/main/resources/shizukubridge-lib/localhost.cer \
  -X POST https://127.0.0.1:47110/api/hello \
  -H "X-Bridge-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{}'
```

## Shizuku 与 Dhizuku 集成

两种权限来源完全独立：Shizuku 基于 ADB/root 权限模型，Dhizuku 基于 DeviceOwner（设备所有者）权限模型；界面同一时间只展示所选来源的状态。选择持久化于 `bridge_ui_prefs` 的 `privilege_provider`（`shizuku` / `dhizuku`，默认 `shizuku`），切换不会影响本地 HTTPS 桥接服务。

### Shizuku

- 依赖：`dev.rikka.shizuku:api:13.1.5` 与 `dev.rikka.shizuku:provider:13.1.5`
- Manifest 注册 `rikka.shizuku.ShizukuProvider`，authority 为 `com.hongzhong.shizukubridge.shizuku`。
- Manifest 通过 `<queries>` 声明 Shizuku 包名 `moe.shizuku.privileged.api`（Android 11+ 包可见性）；即使 Shizuku 服务尚未启动，也能正确识别“已安装未运行”，不再误报“未安装”。
- 界面通过 `ShizukuHelper.detectState()` 展示四态；`no_permission` 时可点击按钮调用 `Shizuku.requestPermission(4101)` 发起授权。

### Dhizuku

- 依赖：`io.github.iamr0s:Dhizuku-API:2.5.4`（2.6.0+ 要求 compileSdk 36/37，当前 SDK 为 android-35，因此固定 2.5.4）。
- Manifest 声明 `com.rosan.dhizuku.permission.API`，并通过 `<queries>` 声明 Dhizuku 包名、Provider authority `com.rosan.dhizuku.server.provider` 与授权 Action `com.rosan.dhizuku.action.request.permission`（Android 11+ 包可见性）。
- `DhizukuHelper.detectState()` 独立检测：未安装 → `not_installed`；已安装但未激活为设备所有者或服务不可达 → `not_running`（界面显示“未激活”）；已连接但未授权 → `no_permission`；已授权 → `ready`。
- `no_permission` 时点击按钮调用 `Dhizuku.requestPermission(DhizukuRequestPermissionListener)`，结果回调切回主线程刷新状态并 Toast 提示。
- 授权就绪后，客户端服务通过 `Dhizuku.bindUserService` 绑定 `DhizukuKeepAliveUserService`（Dhizuku 在自身进程按类名反射加载并调用 `(Context)` 构造器）。两者使用私有 Binder 协议 `com.hongzhong.shizukubridge.IDhizukuKeepAlive`（事务码避开 Dhizuku 内部的 `FIRST_CALL_TRANSACTION + 1/+2`）传递“应用/解除保活”请求与结果；该 UserService 无需在 Manifest 注册，但已通过 ProGuard `-keep` 保留类名、构造器、协议常量与 `Binder.onTransact`。
- 保活策略执行结果、失败原因与等待状态实时显示在界面「启用 Dhizuku 后台保活」下方；`BridgeService` 健康检查每 5 秒刷新一次绑定/重试状态，绑定失败或 Binder 断开后自动重试，所有调用均有异常捕获与版本判断。

两种来源的四态对照：

| 状态 | Shizuku 含义 | Dhizuku 含义 |
| --- | --- | --- |
| `not_installed` | 未安装 Shizuku | 未安装 Dhizuku |
| `not_running` | 已安装但 Shizuku 服务未运行 | 已安装但未激活为设备所有者，或 Dhizuku 服务不可达 |
| `no_permission` | Shizuku 正在运行但尚未授权本应用 | 已连接 Dhizuku 但尚未授权本应用 |
| `ready` | 已就绪 | 已获得 DeviceOwner 共享权限 |

> Dhizuku 现同时支持独立权限来源检测/授权与 DeviceOwner 后台保活（应用管控锁定、App Standby 豁免及 Android 15+ 系统应用豁免）；两者均不改变 `ShizukuBridgeLib` 服务端。

## 安全机制

| 机制 | 说明 |
| --- | --- |
| HTTPS 传输 | 客户端固定连接 `https://127.0.0.1:47110`，`usesCleartextTraffic="false"` |
| 证书固定 | APK 内置 `assets/shizukubridge_cert.der`，仅信任与 `ShizukuBridgeLib` 打包证书一致的 TLS 证书（证书 SHA-256：`E846F84183605E595227E098C7384E35557C28208014E9DEBBEA812FCCBC630E`）；额外校验主机名与证书 SHA-256 指纹，仅启用 TLS 1.2 / TLS 1.3 |
| Token 生成与加密保存 | `SecureRandom` 生成 32 字节（256 位）随机 Token，Base64 URL-safe 无填充编码；校验旧 Token 随机性，弱/非随机 Token 自动轮换；使用 Android Keystore 不可导出 AES-256-GCM 密钥加密保存于 `files/token.enc`（权限 `600`），迁移后删除旧明文 `files/token.txt` |
| Token 鉴权 | 客户端所有请求自动携带 `X-Bridge-Token`；服务端使用 `MessageDigest.isEqual` 常量时间比较，缺失或错误返回 `401 unauthorized` |
| 服务端 Shell 白名单 | 普通模式命令 100% 在 Minecraft 服务端解析并校验：仅允许 `dumpsys` 只读服务/`-l`、`settings get`、`getprop`、`pm list packages`、`screencap -p` 等；拒绝 Shell 元字符、选项注入与越界参数，未通过绝不入队 |
| 客户端哑终端执行 | 所有 Shell 均通过 Shizuku 远程进程执行，本地应用进程不直接执行命令；普通模式绝不使用 `sh -c`，`ShellExecutor` 用固定只读表把 `binary` 映射为 `/system/bin/...` 绝对路径，用 Shizuku `newProcess` 参数数组执行并在固定选项与用户参数间插入 `--`，避免 PATH/符号链接/重命名劫持与参数注入；Shizuku 未就绪返回 `503 shizuku_not_ready` |
| 作者模式（devMode） | 服务端 `/sbl dev unlock <password>` 使用硬编码随机盐 + PBKDF2-HMAC-SHA256 210000 次迭代哈希与恒定时间比较，仅内存保存、MC 重启自动失效；开启后每次高危命令执行前向全服广播红色警告 `警告 作者模式 正在执行高危命令 <命令>`，客户端仅按服务端下发的 `devMode` 选择 `/system/bin/sh -c` |
| 后台进程守护 | 应用启动/开机/应用更新自动启动前台服务，`START_STICKY` 系统重建，常驻前台通知实时显示连接状态并守护后台进程 |
| 息屏轮询保活 | `PARTIAL_WAKE_LOCK`（tag `ShizukuBridge::poll`，10 分钟超时并随轮询成功续期，停止/`onDestroy` 释放）防止 CPU 休眠；5 秒健康检查/命令轮询；电池优化白名单引导仅在用户同意后跳转，拒绝不重复弹窗 |
| Dhizuku 后台保活 | DeviceOwner 模式下默认通过 Dhizuku UserService 应用 `setUserControlDisabledPackages`、Android 15+ 反射 `setApplicationExemptions` 与通知权限自动授予；所有策略调用异常捕获并降级，关闭开关/手动停止时恢复应用管控与系统豁免 |
| 仅回环通信 | 客户端目标固定为 `127.0.0.1`，服务端仅绑定 `127.0.0.1` |
| 仅 POST | 服务端所有接口仅接受 `POST`，其他方法返回 `405 method_not_allowed` |
| 隐私日志 | 仅记录时间、路径、来源 IP、状态码与耗时，不记录请求体或 Token，且只保存在内存中 |
| 禁止备份 | `android:allowBackup="false"` |
| 外部签名 | keystore 与密码不进入仓库，仅在构建时从用户主目录读取 |
| 权限来源隔离 | Shizuku / Dhizuku 检测与授权异常均被捕获降级，状态探测不持有 Activity；切换来源不影响 HTTPS 鉴权与服务生命周期 |

## 项目结构

```text
ShizukuBridge/
├── .github/workflows/android-ci.yml        # GitHub Actions CI：JDK 21 + Android SDK 35 构建 Debug/Release 并上传产物
├── app/
│   ├── build.gradle.kts                  # 模块配置、外部 release 签名、Termux buildTools
│   ├── proguard-rules.pro                # R8 keep 规则
│   └── src/main/
│       ├── AndroidManifest.xml           # 权限、客户端前台服务、Dhizuku queries、FCL 元数据
│       ├── assets/shizukubridge_cert.der # 固定信任的 ShizukuBridgeLib 证书
│       ├── java/com/hongzhong/shizukubridge/
│       │   ├── MainActivity.kt           # 界面、权限来源切换、状态刷新、电池优化白名单引导、Token 显示/复制、日志展示
│       │   ├── BridgeService.kt          # HTTPS 客户端前台服务、自动启动/保活、PARTIAL_WAKE_LOCK、5 秒健康检查、START_STICKY、通知状态更新
│       │   ├── BridgeHttpClient.kt       # HttpsURLConnection、证书与主机名固定、Token 请求头
│       │   ├── TokenManager.kt           # SecureRandom Token 生成、随机性校验、Android Keystore AES-GCM 加密保存
│       │   ├── NotificationHelper.kt     # 通知通道、常驻前台通知与连接状态更新
│       │   ├── LogBuffer.kt              # 内存环形请求日志（20 条）
│       │   ├── BootReceiver.kt           # 开机/应用更新自动启动客户端前台服务
│       │   ├── PrivilegeManager.kt       # 权限来源与四态定义、选择持久化、状态分发
│       │   ├── ShizukuHelper.kt          # Shizuku 状态检测、UI 授权请求（及历史能力辅助代码）
│       │   ├── DhizukuHelper.kt          # Dhizuku 状态检测与授权回调（DeviceOwner 权限模型）
│       │   ├── DhizukuKeepAliveManager.kt # Dhizuku 保活开关、UserService 绑定、状态轮询/重试与界面状态发布
│       │   ├── DhizukuKeepAliveProtocol.kt # 客户端与保活 UserService 的私有 Binder 事务协议常量
│       │   ├── DhizukuKeepAliveUserService.kt # 运行在 Dhizuku 进程的 DeviceOwner 保活策略执行器
│       │   ├── CapabilityExecutor.kt     # 服务端命令分发：TTS/通知/震动/提示音/Shell 及能力开关
│       │   ├── ShellExecutor.kt          # 哑终端 Shell：通过 Shizuku 远程进程执行，绝对路径映射、-- 分隔、普通/作者模式与超时回收
│       │   └── Capability*.kt / SecurityGuard.kt / RateLimiter.kt
│       │                                 # 能力枚举与历史辅助模块
│       └── res/                          # 布局、图标、颜色、文案与主题
├── gradle/wrapper/                       # Gradle Wrapper
├── build.gradle.kts                      # AGP / Kotlin 插件版本
├── settings.gradle.kts
├── gradle.properties                     # JVM 内存、AndroidX、Termux aapt2 覆盖
├── FEATURES.md                           # 详细功能与验收要点
├── README.md                             # 项目说明
├── LICENSE                               # Apache-2.0
└── .gitignore
```

## 文档与协议

- 更完整的功能说明、验收要点与实现细节见 [FEATURES.md](FEATURES.md)。
- 服务端配置与接口说明见 [../ShizukuBridgeLib/README.md](../ShizukuBridgeLib/README.md)。
- 本项目使用 [Apache License 2.0](LICENSE) 开源。

## 参与贡献

1. Fork 本仓库并创建特性分支：`git checkout -b feature/your-feature`
2. 提交改动：`git commit -m "feat: ..."`
3. 推送并发起 Pull Request。

提交前请确保：`./gradlew assembleDebug` / `./gradlew assembleRelease` 构建通过，且不要提交任何 APK、签名密钥、密码文件、`local.properties` 或 Token 文件（`.gitignore` 已做屏蔽）。

## 版本记录

- **1.4.2**（versionCode 11）：修复客户端 Shell 任务未调用 Shizuku、直接以应用 untrusted_app 身份本地 `ProcessBuilder` 执行的问题（表现为作者模式 `reboot` 报 `Permission denied`、`id` 输出 `untrusted_app`）。`ShellExecutor` 改为经 `ShizukuHelper.runProcess()` 调用 Shizuku `newProcess` 远程进程执行参数数组；普通模式仍不经过 `sh -c`，作者模式经 Shizuku 执行 `/system/bin/sh -c`；Shizuku 未就绪时返回 `503 shizuku_not_ready`，不再回退到本地低权限执行。
- **1.4.1**（versionCode 10）：修复点击应用介绍时因 `intro_message` 中 `%` 未转义导致 `getString(..., args)` 抛异常而闪退；将右上角「应用介绍」按钮改为三个点「更多」弹出菜单（含「关于」与指向 `https://github.com/redz-hong/ShizukuBridge` 的「GitHub 源码」）；主界面新增可见的「本地能力开关」卡片（通知/震动/TTS/剪贴板/Shell），直接读写已有 `cap_*` 偏好。
- **1.4.0**（versionCode 9）：新增 TTS（支持 rate/pitch/volume）、自定义通知（高优先级与自定义提示音）、服务端严格 Shell 白名单与作者模式（PBKDF2-HMAC-SHA256 210000 次迭代、仅内存状态、全服红色警告）；新增 `ShellExecutor` 哑终端执行器（普通模式 `ProcessBuilder` 字符串数组、绝对路径固定映射、`--` 隔离选项，绝不使用 `sh -c`；作者模式使用 `/system/bin/sh -c`）；`/api/commands/poll` 携带 `devMode` 与任务类型，Shell 结构化 `stdout`/`stderr`/`exitCode` 回传并由服务端打印到 Minecraft 聊天栏。
- **1.3.1**（versionCode 8）：修复息屏后后台轮询被冻结导致命令延迟执行：`BridgeService` 增加 `PARTIAL_WAKE_LOCK`（tag `ShizukuBridge::poll`，10 分钟超时，每次轮询成功续期，`onDestroy`/停止释放）；应用启动时检查电池优化状态，未豁免时弹窗引导到带 `package:` URI 的系统电池优化白名单设置页（异常回退应用详情，拒绝/取消后不重复弹窗）；健康检查与命令轮询间隔由 10 秒缩短为 5 秒；加固 `onStartCommand`，除手动停止外统一返回 `START_STICKY`，系统回收重建后自动恢复轮询与通知。
- **1.3.0**（versionCode 7）：新增 Dhizuku（DeviceOwner）后台保活机制：客户端服务默认通过 Dhizuku UserService 绑定执行 `setUserControlDisabledPackages`（防强行停止/清除数据并豁免 App Standby）、Android 15+ 反射 `setApplicationExemptions`（休眠/电源/后台启动限制豁免）与 Android 13+ 通知权限自动授予；界面新增保活开关与实时状态展示，关闭开关或手动停止服务时恢复应用管控与系统应用豁免，全部调用异常捕获并按系统版本降级。修复 Dhizuku-API 2.5.4 `DhizukuUserServiceArgs` 缺少 `androidx.core.os.BundleCompat` 依赖导致的绑定 `NoClassDefFoundError`，随应用提供最小兼容实现。
- **1.2.2**（versionCode 6）：新增服务端到客户端命令轮询与执行链路；`BridgeService` 在健康检查后拉取 `vibrate` / `playSystemSound` 命令并在 Android 本机执行、回传结果，客户端日志显示 `/api/commands/vibrate` 等执行记录。
- **1.2.1**（versionCode 5）：界面右上角新增「应用介绍」按钮与介绍弹窗；新增 GitHub Actions 自动化 CI，构建 Debug/Release 并上传 APK 产物。
- **1.2.0**（versionCode 4）：客户端前台服务改为应用启动/开机/更新后自动启动并由常驻通知守护后台进程、实时显示连接状态；修复旧版弱/非随机 Token 被沿用问题，Token 改为使用 Android Keystore AES-256-GCM 加密保存并自动迁移删除旧明文文件；加强 TLS 证书指纹/主机名校验并仅启用 TLS 1.2+。
- **1.1.1**（versionCode 3）：修复 Android 11+ 下已安装但未启动服务的 Shizuku 被误判为“未安装”的问题；补充 Shizuku 包可见性声明。
- **1.1.0**（versionCode 2）：新增 Dhizuku 权限来源支持与界面切换，同步文档。

## 许可证

本项目基于 [Apache License 2.0](LICENSE) 授权。

---

**免责声明**：本项目与 Mojang、Microsoft、Minecraft、Shizuku、PojavLauncher、FCL 等项目无隶属关系。使用本应用及配套 `ShizukuBridgeLib` 产生的一切后果由使用者自行承担。
