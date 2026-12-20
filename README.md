# ShizukuBridge

> 为 Minecraft Java 版模组打造的 Android 侧本地 HTTP 桥接应用：把通知、震动、TTS、剪贴板和 Shizuku Shell 等系统能力，通过回环 HTTP 接口暴露给运行在独立 JVM 中的 Minecraft。

[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)](#环境要求)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

## 目录

- [简介](#简介)
- [特性](#特性)
- [工作原理](#工作原理)
- [环境要求](#环境要求)
- [构建](#构建)
- [使用](#使用)
- [API 接口](#api-接口)
- [Shizuku 集成](#shizuku-集成)
- [安全机制](#安全机制)
- [项目结构](#项目结构)
- [文档与协议](#文档与协议)
- [参与贡献](#参与贡献)
- [许可证](#许可证)

## 简介

Minecraft Java 版（含 PojavLauncher / FCL 等移动端启动器）运行在独立的 JVM 中，无法直接访问 Android 系统能力。**ShizukuBridge** 在 Android 侧启动一个仅监听 `127.0.0.1` 的前台服务，将常用系统能力封装为 JSON over HTTP 接口，供 MC 模组按需调用。

- 包名：`com.hongzhong.shizukubridge`
- 当前版本：`1.0.0`（versionCode 1）
- 技术栈：Kotlin 2.0.21 · 传统 View + XML · NanoHTTPD 2.3.1 · Shizuku 13.1.5
- 体积小巧：无 AndroidX UI、无 Compose、无 OkHttp、无 Gson，Release 包经 R8 压缩后约 100KB

## 特性

- **按需启动**：服务默认不运行，由外部 Intent 唤醒或用户在应用内手动启动。
- **空闲自动退出**：空闲超过 45 秒自动关闭 HTTP 端口、释放线程池并移除前台通知。
- **仅本机可访问**：HTTP 服务只绑定 `127.0.0.1`，所有接口仅接受 `POST`。
- **Token 鉴权**：首次启动使用 `SecureRandom` 生成 32 字节 Token，保存权限为 `600`；除 `/api/hello` 外的所有接口都必须携带 Token。
- **能力白名单**：可在界面实时开关每项能力，默认仅开启 `notify` 与 `vibrate`，`tts` / `clipboard` / `shizuku_exec` 默认关闭。
- **限流保护**：按 URI 滑动窗口限流，每个接口每 60 秒最多 120 次请求。
- **命令注入防护**：执行 Shell 命令前做长度限制与危险命令正则黑名单校验。
- **Shizuku 四态检测**：`not_installed` / `not_running` / `no_permission` / `ready`，支持权限申请回调与 Binder 死亡监听。
- **低内存占用**：2 个 daemon 工作线程、20 条环形请求日志，TTS 懒加载并支持回收重建。
- **FCL 原生库插件识别**：Manifest 声明 `FCLNativePlugin` 元数据，可在 FCL 插件管理中被识别；不注入环境变量、不启动或停止本服务。

## 工作原理

```
Minecraft Java 模组（独立 JVM）
        │  HTTP POST 127.0.0.1:<port>
        ▼
NanoHTTPD（2 线程 daemon 线程池）
        ▼
BridgeHttpServer（路由 → 限流 → Token 鉴权 → 能力白名单 → 参数校验）
        ├──▶ CapabilityExecutor（notify / vibrate / tts / clipboard）
        └──▶ ShizukuHelper（Shizuku Shell 执行与状态管理）
        ▼
统一 JSON 响应  {"ok":true,"data":{...}} / {"ok":false,"error":"..."}
```

1. 模组向 `127.0.0.1:47110`（默认端口，被占用时在 `47110~47129` 中依次递增）发送 `POST` 请求。
2. 服务实际监听的端口写入应用私有目录 `files/port.txt`，Token 写入 `files/token.txt`，两者权限均为 `600`。
3. 请求经限流、鉴权、能力开关检查后由对应能力执行，并以统一 JSON 格式返回。
4. 每次请求都会刷新活跃时间；空闲超过 45 秒或调用 `/api/shutdown` 后，服务自动停止并清理资源。

## 环境要求

| 项目 | 要求 |
| --- | --- |
| Android | 8.0（API 26）及以上，targetSdk 35 |
| 构建 JDK | 17 |
| 构建工具 | Gradle Wrapper 8.9、Android Gradle Plugin 8.7.3、Kotlin 2.0.21 |
| 可选依赖 | [Shizuku](https://shizuku.rikka.app/) 应用（仅在需要 `shizuku_exec` 时安装并授权） |

## 构建

```bash
# Debug 构建
./gradlew assembleDebug

# Release 构建（开启 R8 代码压缩与资源压缩，未配置签名时产出未签名 APK）
./gradlew assembleRelease
```

产物位于：

- Debug：`app/build/outputs/apk/debug/app-debug.apk`
- Release：`app/build/outputs/apk/release/`（未签名或已签名文件）

> 仓库不包含任何签名密钥、`keystore.properties` 或 `local.properties`。发布前请自行配置签名，并确保密钥文件已被 `.gitignore` 忽略。

## 使用

1. 安装并打开 **ShizukuBridge**，在界面中点击**启动服务**（或通过下方 `adb` 命令/模组发送的 `Intent` 唤醒）。
2. 在界面查看 **Token**（默认脱敏显示，点击眼睛图标显示完整 Token，长按可复制）。
3. 在模组中读取端口与 Token：
   - 端口：`/data/data/com.hongzhong.shizukubridge/files/port.txt`
   - Token：`/data/data/com.hongzhong.shizukubridge/files/token.txt`
   - 或直接由用户在应用界面中提供。
4. 按需在界面开启对应能力开关。`shizuku_exec` 属于高危能力，开启前请确认风险。

**唤醒服务（adb）：**

```bash
adb shell am start-foreground-service -n \
  com.hongzhong.shizukubridge/.BridgeService \
  -a com.hongzhong.shizukubridge.action.WAKE
```

应用内「复制唤醒 Intent 命令」按钮可一键复制该命令。

服务处理的 Intent Action：`com.hongzhong.shizukubridge.action.WAKE` / `START`（启动）与 `com.hongzhong.shizukubridge.action.STOP`（停止）。应用界面提供「启动服务」与「停止服务」按钮，也可在应用内复制上述唤醒命令。

## API 接口

- 所有接口仅支持 `POST`，路径必须以 `/api/` 开头。
- 请求体最大 1MB；空请求体视为 `{}`。
- 鉴权请求头：`X-Bridge-Token: <token>`（请求头名称大小写不敏感）。
- 响应统一带有 `Content-Type: application/json; charset=utf-8` 与 `Cache-Control: no-store`。

### 统一响应格式

```json
{ "ok": true, "data": { } }
{ "ok": false, "error": "错误标识" }
{ "ok": false, "error": "capability_disabled", "capability": "tts" }
{ "ok": false, "error": "rate_limited", "retryAfter": 12 }
```

### 接口列表

| 接口 | Token | 能力开关 | 默认 | 说明 |
| --- | :---: | --- | :---: | --- |
| `POST /api/hello` | 否 | — | — | 探测版本、Shizuku 状态与已开启能力 |
| `POST /api/notify` | 是 | `notify` | 开启 | 发送通知 |
| `POST /api/vibrate` | 是 | `vibrate` | 开启 | 触发震动 |
| `POST /api/tts` | 是 | `tts` | 关闭 | 文本转语音朗读 |
| `POST /api/clipboard` | 是 | `clipboard` | 关闭 | 写入剪贴板（不可用时降级通知） |
| `POST /api/shizuku/exec` | 是 | `shizuku_exec` | 关闭 | 通过 Shizuku 执行 Shell 命令 |
| `POST /api/shutdown` | 是 | — | — | 返回确认后停止桥接服务 |

### `POST /api/hello`

无需 Token。返回 `version`、`shizuku` 四态（`not_installed` / `not_running` / `no_permission` / `ready`）以及当前已开启的能力数组。

```bash
curl -s -X POST http://127.0.0.1:47110/api/hello
```

```json
{ "ok": true, "data": { "version": "1.0.0", "shizuku": "ready", "capabilities": ["notify", "vibrate"] } }
```

### `POST /api/notify`

| 参数 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `title` | string | `"ShizukuBridge"` | 通知标题 |
| `text` | string | `""` | 通知正文（BigTextStyle） |
| `channel` | string | `"bridge"` | 通知通道 |
| `priority` | string | `"default"` | `low` / `default` / `high` |

```bash
curl -s -X POST http://127.0.0.1:47110/api/notify \
  -H "X-Bridge-Token: $TOKEN" \
  -d '{"title":"Minecraft","text":"服务器已启动","priority":"high"}'
```

可能错误：`403 notification_not_allowed`。

### `POST /api/vibrate`

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `pattern` | long[] | 震动时长序列，长度 1~256，每项 ≥ 0，单项上限 60000ms，不能全为 0 |

```bash
curl -s -X POST http://127.0.0.1:47110/api/vibrate \
  -H "X-Bridge-Token: $TOKEN" \
  -d '{"pattern":[100,200,100]}'
```

可能错误：`400 missing_pattern` / `invalid_pattern`、`403 cannot_vibrate`。

### `POST /api/tts`

| 参数 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `text` | string | — | 必填非空 |
| `rate` | double | `1.0` | 语速，范围 `(0, 4]` |
| `pitch` | double | `1.0` | 音调，范围 `(0, 4]` |

```bash
curl -s -X POST http://127.0.0.1:47110/api/tts \
  -H "X-Bridge-Token: $TOKEN" \
  -d '{"text":"游戏已加载完成"}'
```

可能错误：`400 empty_text` / `invalid_rate` / `invalid_pitch`、`503 tts_unavailable`。

### `POST /api/clipboard`

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `text` | string | 必填非空 |

- Android 13 以下或应用处于前台时，直接写入系统剪贴板，返回 `written: true`。
- Android 13+ 后台写入受限时，自动降级为通知「剪贴板内容（请长按复制）」，返回 `degraded: "notification"`。

```bash
curl -s -X POST http://127.0.0.1:47110/api/clipboard \
  -H "X-Bridge-Token: $TOKEN" \
  -d '{"text":"/tp 100 64 -200"}'
```

可能错误：`400 empty_text`。

### `POST /api/shizuku/exec`

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `cmd` | string | 要执行的 Shell 命令，长度 ≤ 4096 |

- 通过 `sh -c` 执行，stdout / stderr 各最多保留 64KB。
- 执行超过 10 秒会强制终止并返回 `504 command_timeout`。
- 危险命令黑名单命中时返回 `403 dangerous_command`，不会执行。

```bash
curl -s -X POST http://127.0.0.1:47110/api/shizuku/exec \
  -H "X-Bridge-Token: $TOKEN" \
  -d '{"cmd":"getprop ro.product.model"}'
```

返回 `stdout`、`stderr`、`exitCode`。可能错误：`400 empty_command` / `command_too_long`、`403 dangerous_command`、`503 shizuku_not_ready` / `shizuku_error`。

### `POST /api/shutdown`

```bash
curl -s -X POST http://127.0.0.1:47110/api/shutdown \
  -H "X-Bridge-Token: $TOKEN"
```

返回 `{"ok":true,"data":{"bye":true}}`，约 300ms 后服务自动停止。

### 通用状态码

| HTTP 状态 | 错误标识 | 说明 |
| --- | --- | --- |
| 400 | `bad_request` / `invalid_json` | 请求体读取失败或 JSON 非法 |
| 401 | `unauthorized` | Token 缺失或错误 |
| 403 | `capability_disabled` | 对应能力开关已关闭 |
| 403 | 其他 | 如 `dangerous_command`、`cannot_vibrate` 等 |
| 404 | `not_found` | 非 `/api/` 路径或未知接口 |
| 405 | `method_not_allowed` | 使用了非 POST 方法 |
| 413 | `payload_too_large` | 请求体超过 1MB |
| 429 | `rate_limited` | 超过每 URI 120 次/分钟 |
| 503 | 其他 | 如 `tts_unavailable`、`shizuku_not_ready` |
| 504 | `command_timeout` | Shell 命令执行超过 10 秒 |

## Shizuku 集成

- 依赖：`dev.rikka.shizuku:api:13.1.5` 与 `dev.rikka.shizuku:provider:13.1.5`
- Manifest 注册 `rikka.shizuku.ShizukuProvider`，authority 为 `com.hongzhong.shizukubridge.shizuku`。
- 状态检测顺序：`pingBinder()` → `checkSelfPermission()` → Shizuku 应用安装状态。

| 状态 | 含义 |
| --- | --- |
| `not_installed` | 未安装 Shizuku |
| `not_running` | 已安装但服务未运行 |
| `no_permission` | Shizuku 正在运行但尚未授权本应用 |
| `ready` | 已就绪，可使用 `shizuku_exec` |

- 服务启动时若为 `no_permission` 会自动发起授权请求；Binder 断开时状态回退为 `not_running` 并通过通知提示。

## 安全机制

| 机制 | 说明 |
| --- | --- |
| Token 鉴权 | `SecureRandom` 生成 32 字节随机 Token，`MessageDigest.isEqual` 常量时间比较 |
| 仅本机监听 | 服务只绑定 `127.0.0.1`，不暴露局域网 |
| 能力白名单 | 默认仅开启 `notify` 与 `vibrate`；`tts`、`clipboard`、`shizuku_exec` 需手动开启 |
| 速率限制 | 每 URI 每 60 秒最多 120 次请求 |
| 命令校验 | 长度上限 4096 字符，拦截 `rm -rf`、`mkfs`、`dd if=`、`reboot`、`shutdown`、`pm uninstall` 等危险命令 |
| 隐私日志 | 仅记录时间、URI、来源 IP、状态码与耗时，不记录请求体或 Token，且只保存在内存中 |
| 禁止备份 | `android:allowBackup="false"` |
| 文件权限 | `token.txt` 与 `port.txt` 均设置为 `600` |

> ⚠️ **`shizuku_exec` 为高危能力**：开启后，任何持有 Token 且能访问本机回环地址的应用都可执行受黑名单限制的 Shell 命令。请仅在可信环境中开启，并在使用后关闭或撤销 Shizuku 授权。

## 项目结构

```text
ShizukuBridge/
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/hongzhong/shizukubridge/
│       │   ├── MainActivity.kt          # 界面交互、状态刷新、Token 显示/复制、权限申请
│       │   ├── BridgeService.kt         # 前台服务生命周期、端口回退、空闲退出、清理
│       │   ├── BridgeHttpServer.kt      # NanoHTTPD 子类、路由、鉴权、限流、JSON 响应
│       │   ├── CapabilityExecutor.kt    # notify / vibrate / tts / clipboard 实现
│       │   ├── Capability.kt            # 能力枚举、默认值与开关持久化
│       │   ├── ShizukuHelper.kt         # Shizuku 四态检测、权限回调、Binder 死亡监听、命令执行
│       │   ├── SecurityGuard.kt         # 命令长度与危险命令黑名单
│       │   ├── TokenManager.kt          # Token 生成、600 权限保存与常量时间校验
│       │   ├── RateLimiter.kt           # 按 URI 的滑动窗口限流
│       │   ├── LogBuffer.kt             # 内存环形请求日志（20 条）
│       │   ├── NotificationHelper.kt    # 通知通道、前台通知与剪贴板降级通知
│       │   └── BootReceiver.kt          # 开机提示，不启动服务
│       └── res/                         # 布局、图标、颜色、文案与主题
├── gradle/wrapper/                      # Gradle Wrapper
├── build.gradle.kts                     # AGP / Kotlin 插件版本
├── settings.gradle.kts
├── gradle.properties
├── FEATURES.md                          # 详细功能与验收要点
├── LICENSE                              # Apache-2.0
└── .gitignore
```

## 文档与协议

- 更完整的功能说明、验收要点与实现细节见 [FEATURES.md](FEATURES.md)。
- 本项目使用 [Apache License 2.0](LICENSE) 开源。

## 参与贡献

1. Fork 本仓库并创建特性分支：`git checkout -b feature/your-feature`
2. 提交改动：`git commit -m "feat: ..."`
3. 推送并发起 Pull Request。

提交前请确保：`./gradlew assembleDebug` 构建通过，且不要提交任何 APK、签名密钥、`local.properties` 或 Token 文件（`.gitignore` 已做屏蔽）。

## 许可证

本项目基于 [Apache License 2.0](LICENSE) 授权。

---

**免责声明**：本项目与 Mojang、Microsoft、Minecraft、Shizuku、PojavLauncher、FCL 等项目无隶属关系。使用 `shizuku_exec` 等系统级能力产生的一切后果由使用者自行承担。
       
