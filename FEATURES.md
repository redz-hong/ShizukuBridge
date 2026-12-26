====================================================================
ShizukuBridge —— 当前代码功能总结
====================================================================
说明：本文件仅作为项目文档，位于项目根目录，不参与 Gradle 编译，
      也不会被打包进 APK（打包内容仅来自 app/src/main 与依赖）。
整理时间：2026-12-26

--------------------------------------------------------------------
一、项目基础信息
--------------------------------------------------------------------
- 类型：Android 本地 HTTPS 桥接客户端应用（配合 Minecraft
  ShizukuBridgeLib 模组使用）
- 应用名：ShizukuBridge
- 包名 / namespace / applicationId：com.hongzhong.shizukubridge
- 版本：versionName 1.4.2，versionCode 11
- SDK：minSdk 26 / targetSdk 35 / compileSdk 35
- 语言与界面：Kotlin 2.0.21，传统 View + XML（禁止 Compose）
- CI：.github/workflows/android-ci.yml（GitHub Actions，push/PR/手动触发，
  JDK 21 + Android SDK 35，构建 Debug/Release 并上传 APK 产物）
- 网络框架：Android 内置 HttpsURLConnection；JSON 使用 org.json；
  已移除 NanoHTTPD 2.3.1，不再在 Android 侧监听端口
- 加密存储：Android Keystore 不可导出 AES-256-GCM 密钥加密 Token 文件；
  SecureRandom 生成 32 字节随机 Token
- 权限框架：
  * Shizuku API / Provider 13.1.5（官方坐标 dev.rikka.shizuku，ADB/root 权限模型）；
  * Dhizuku API 2.5.4（io.github.iamr0s:Dhizuku-API，DeviceOwner
    设备所有者权限模型，与 Shizuku 集成相互独立；2.6.0+ 要求
    compileSdk 36/37，当前 SDK 仅 android-35，故固定 2.5.4）；
    通过 Dhizuku UserService 在 Dhizuku 进程执行 DeviceOwner
    后台保活策略（应用管控锁定、App Standby/系统应用豁免等）
- 明确未引入：Compose、Ktor、Netty、OkHttp、NanoHTTPD、Gson、Moshi、
  Jackson、Retrofit、Room、依赖注入框架、协程
- 构建配置：AGP 8.7.3，Gradle Wrapper 8.9，Java / Kotlin 目标 17，
  buildConfig 关闭；buildToolsVersion = "35.0.0"；
  release 开启 isMinifyEnabled 与 isShrinkResources，
  使用 proguard-android-optimize.txt + app/proguard-rules.pro
- Release 签名：构建时从外部路径读取
  ~/.android-keystores/shizukubridge/shizukubridge-release.p12（PKCS12，
  别名 shizukubridge）与同目录 keystore-password.txt；文件缺失时
  release 不启用签名配置，产出 unsigned APK；仓库不保存密钥或密码
- 构建命令：./gradlew assembleDebug / ./gradlew assembleRelease
  （gradle.properties 已配置 android.builder.sdkDownload=false，
  所需 SDK 组件预装在本地时不再联网拉取 SDK 清单）
- 入口组件：
  * 界面：com.hongzhong.shizukubridge.MainActivity
  * 前台服务：com.hongzhong.shizukubridge.BridgeService
  * 开机/更新广播：com.hongzhong.shizukubridge.BootReceiver
- 唤醒 Action：
  * com.hongzhong.shizukubridge.action.START
  * com.hongzhong.shizukubridge.action.WAKE
  * com.hongzhong.shizukubridge.action.STOP
  * com.hongzhong.shizukubridge.action.REFRESH_KEEPALIVE
    （刷新 Dhizuku 后台保活状态，内部使用）
- 自启动入口：应用 onResume、BOOT_COMPLETED、QUICKBOOT_POWERON、
  MY_PACKAGE_REPLACED

--------------------------------------------------------------------
二、整体架构与运行流程
--------------------------------------------------------------------
- 定位：Minecraft Java 版模组运行在独立 JVM 中，无法直接调用 Android
  系统能力；由 ShizukuBridgeLib 在该 JVM 内启动本地 HTTPS 服务端，
  ShizukuBridge Android 应用作为 HTTPS 客户端连接服务端，双方通过
  共享 Token 鉴权。
- 客户端角色：
  * 不监听任何本地端口，不再生成/维护 port.txt；
  * 固定目标地址：https://127.0.0.1:47110；
  * 通过 APK 内置证书 assets/shizukubridge_cert.der 精确固定信任
    ShizukuBridgeLib 的自签名证书；
  * 每次请求自动携带应用本地保存的 Token（X-Bridge-Token）。
- 请求链路：
  前台客户端服务 BridgeService
    → 单线程 daemon 调度器（bridge-client-health，每 5 秒，PARTIAL_WAKE_LOCK 守护）
    → BridgeHttpClient（HttpsURLConnection + 固定证书）
    → POST https://127.0.0.1:47110/api/hello
    → ShizukuBridgeLib LocalHttpsBridgeServer（读取请求体 → Token
       常量时间校验 → 路由 → 统一 JSON 响应）
    → 健康检查成功后 POST /api/commands/poll 拉取服务端命令
    → 轮询响应解析 taskType/action、payload 与顶层 devMode
    → CapabilityExecutor.executeRemoteCommand：
       vibrate → 检查 cap_vibrate → VibrationEffect 本机震动
       playSystemSound → RingtoneManager（失败回退 ToneGenerator）
       tts → 检查 cap_tts → TextToSpeech（rate/pitch/volume）
       notify → 检查 cap_notify → NotificationManager（高优先级/自定义提示音）
       shell → 检查 cap_shizuku_exec → ShellExecutor → ShizukuHelper.runProcess：
               通过 Shizuku newProcess 远程进程执行（本地 untrusted_app 不直接执行）
               普通模式参数数组 + /system/bin 绝对路径映射 + -- 分隔，不用 sh -c
               作者模式（服务端标记 devMode=true）→ 远程 /system/bin/sh -c
               Shizuku 未就绪返回 503 shizuku_not_ready
    → 客户端日志记录 /api/commands/<action> 与耗时
    → POST /api/commands/result 回传结果（Shell 附 stdout/stderr/exitCode）
    → 客户端解析响应并更新连接状态、记录内存请求日志。
- 服务端由用户配置 Token 后启动（详细信息见
  ../ShizukuBridgeLib/README.md）；客户端负责连接、健康检查与执行
  服务端下发的设备命令，停止客户端不会停止 ShizukuBridgeLib 服务端。

--------------------------------------------------------------------
三、客户端服务生命周期（BridgeService）
--------------------------------------------------------------------
1. onCreate
   - 初始化 TokenManager(filesDir)，调用 getToken() 确保 Token
     已生成/校验并加密保存；
   - 创建 NotificationHelper、BridgeHttpClient；
   - 创建 ShizukuHelper 与 CapabilityExecutor，供服务端下发的命令调用；
   - 通过 getSystemService(PowerManager::class.java) 获取 PARTIAL_WAKE_LOCK
     （tag ShizukuBridge::poll，setReferenceCounted(false)），以 10 分钟超时
     acquire 并捕获异常；
   - 目标固定为 https://127.0.0.1:47110。
2. 自动启动
   - Manifest 中 BridgeService 为 exported=false；
   - MainActivity.onResume 检测到服务未运行时自动调用
     BridgeService.start()（startForegroundService + ACTION_WAKE）；
   - BootReceiver 在 BOOT_COMPLETED / QUICKBOOT_POWERON /
     MY_PACKAGE_REPLACED 时调用 BridgeService.start() 自动拉起；
   - 外部仍可通过带 ACTION_WAKE / ACTION_START 的 Intent 唤醒；
   - onStartCommand 收到 ACTION_STOP 时立即执行统一停止流程；
   - 若已在运行则刷新前台通知并返回 START_STICKY，不重复创建调度器；
   - 正常启动、已运行刷新、前台启动失败及启动异常路径均返回
     START_STICKY，被系统回收后由系统重建并恢复轮询与常驻通知
     （仅手动 ACTION_STOP 返回 START_NOT_STICKY）；onStartCommand 外层
     try-catch 防止异常导致进程崩溃或重建失败。
3. 前台服务与通知守护
   - Manifest 声明 foregroundServiceType="specialUse"，并配置
     PROPERTY_SPECIAL_USE_FGS_SUBTYPE 属性文案；
   - Android 14+ 使用带 ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
     的 startForeground 重载，其他版本使用两参数版本；
   - Android 12+ 设置 FOREGROUND_SERVICE_IMMEDIATE，通知立即显示；
   - 前台通知标题“ShizukuBridge 客户端正在运行”，内容按连接状态显示
     “等待连接 https://127.0.0.1:47110”或“已连接 https://127.0.0.1:47110”；
   - 通知 setOngoing(true)、setOnlyAlertOnce(true)、setShowWhen(false)、
     CATEGORY_SERVICE、VISIBILITY_PRIVATE，点击通知打开 MainActivity；
   - 连接状态变化时通过 NotificationManager.notify 更新同一前台通知；
   - 通知通道 bridge_service 使用 IMPORTANCE_LOW、无声音无震动；
   - startForeground 包裹 try-catch，失败时返回 false 并立即清理，
     不抛出未捕获异常导致崩溃；
   - 实现 onTimeout(startId, fgsType)，触发后立即走停止与清理流程；
   - onTaskRemoved 仅记录日志，服务在任务移除后继续运行；Manifest
     stopWithTask=false；
   - 使用 PARTIAL_WAKE_LOCK（tag ShizukuBridge::poll）防止息屏后 CPU 休眠：
     10 分钟超时自动释放，每轮健康检查与命令轮询成功后重新 acquire 续期，
     停止流程与 onDestroy 释放；
   - Manifest 声明 WAKE_LOCK 权限（普通权限）。
4. 周期健康检查
   - 创建单线程 ScheduledExecutorService，线程名 bridge-client-health，
     为 daemon 线程；
   - 初始延迟 0 秒立即执行一次，之后 scheduleWithFixedDelay 每 5 秒执行；
   - 调度任务外层 try-catch 捕获异常，避免单次异常终止后续健康检查；
   - 息屏时依赖 PARTIAL_WAKE_LOCK 保持 CPU 唤醒；/api/hello 成功且
     /api/commands/poll 成功时调用 renewPollWakeLock() 重新 acquire 续期
     （10 分钟超时），避免永久持锁耗电；
   - 调用 BridgeHttpClient.hello()，即 POST /api/hello；
   - 仅当 HTTP 状态为 200 且响应 JSON 中 ok=true 时标记 isConnected=true，
     否则 isConnected=false 并记录 lastError；
   - 每次健康检查记录一条 LogBuffer 日志（uri=/api/hello，ip=127.0.0.1，
     状态码与耗时）；
   - /api/hello 成功后调用 BridgeHttpClient.pollCommands()，即
     POST /api/commands/poll（默认 max=16）；
   - 解析轮询响应中的 commands（action 缺省回退 taskType）与 devMode；
     shell 任务若 payload 缺少 devMode 则用顶层 devMode 补齐（不覆盖服务端值）；
   - 对返回的每条命令调用 CapabilityExecutor.executeRemoteCommand：
     * vibrate：检查 Capability.VIBRATE（cap_vibrate），把 milliseconds
       转为 waveform {0, ms} 后调用 executeVibrate（VibrationEffect）；
     * playSystemSound：校验 soundId，使用 RingtoneManager 按 soundId
       选择通知/铃声/闹钟默认音，失败回退 ToneGenerator；
     * tts：检查 Capability.TTS（cap_tts），校验 rate/pitch/volume，
       调用 TextToSpeech.speak（Bundle 传入 KEY_PARAM_VOLUME）；
     * notify：检查 Capability.NOTIFY（cap_notify），校验 priority/sound，
       调用 NotificationHelper.showNotification（高优先级通道与自定义提示音 URI）；
     * shell：检查 Capability.SHIZUKU_EXEC（cap_shizuku_exec），交给
       ShellExecutor.executeShell；所有命令均通过 ShizukuHelper.runProcess()
       调用 Shizuku newProcess 远程进程执行，本地应用不直接 ProcessBuilder；
       普通模式绝不使用 sh -c，按服务端结构化 binary/fixedArgs/userArgs 通过
       固定映射绝对路径 + 参数数组执行，固定选项与用户参数间插入 --；
       仅 payload.devMode=true 时才经 Shizuku 执行 /system/bin/sh -c 原始 command；
       Shizuku 未就绪时返回 503 shizuku_not_ready；
   - 执行结果通过 POST /api/commands/result 回传 id/ok/status/detail/
     durationMs，Shell 额外回传 stdout/stderr/exitCode；每条命令在
     LogBuffer 记录 /api/commands/<action>
     （如 /api/commands/vibrate）及状态码、耗时，失败/回传失败记录日志；
   - 更新 lastCheckedAt；连接/断开状态变化时写入 Log 并更新前台通知；
5. 停止
   - ACTION_STOP、前台服务超时、前台启动失败均走 shutdownService：
     释放调度器（shutdownNow）并释放 PARTIAL_WAKE_LOCK → stopSelf() →
     stopForeground 移除通知；
   - onDestroy 兜底停止调度器、释放 PARTIAL_WAKE_LOCK、移除前台通知并取消
     NotificationManager 通知，并调用 CapabilityExecutor.release() 释放
     TTS/提示音资源、ShizukuHelper.release() 解除权限监听与 Binder 死亡监听；
   - 当前版本没有空闲自动退出机制，客户端服务会持续运行直到用户手动停止
     或系统回收；手动停止后下次打开应用/开机/应用更新仍会自动启动。
6. 开机与更新广播
   - BootReceiver 响应 BOOT_COMPLETED、QUICKBOOT_POWERON、
     com.htc.intent.action.QUICKBOOT_POWERON、MY_PACKAGE_REPLACED；
   - 收到广播后调用 BridgeService.start() 自动启动前台服务；
   - 启动成功记录日志；启动失败记录警告并尝试发送状态提示通知，
     提示检查系统自启动/后台运行权限。
7. 内存回收
   - onTrimMemory 达到 TRIM_MEMORY_UI_HIDDEN 时清空请求日志；
   - 达到 TRIM_MEMORY_BACKGROUND 时清空日志并调用 System.gc()。
8. Dhizuku 后台保活
   - 开关持久化于 bridge_ui_prefs 的 dhizuku_keep_alive_enabled，
     默认开启；界面复选框可随时切换并通知服务立即刷新；
   - BridgeService.onCreate 创建 DhizukuKeepAliveManager，服务启动后
     调用 start()，每轮健康检查后调用 refresh()，停止时调用 stop()；
   - 仅当 Dhizuku 状态探测为 ready 时，使用 DhizukuUserServiceArgs
     （ComponentName 指向本应用 DhizukuKeepAliveUserService）调用
     Dhizuku.bindUserService 绑定；未安装/未激活/未授权时安全降级
     并显示等待状态，不阻塞 HTTPS 健康检查与命令轮询；
   - 绑定成功后在单线程 daemon 调度器（dhizuku-keepalive）通过私有
     Binder 协议 com.hongzhong.shizukubridge.IDhizukuKeepAlive
     的 TRANSACTION_APPLY（FIRST_CALL_TRANSACTION + 100）/
     TRANSACTION_RELEASE（FIRST_CALL_TRANSACTION + 101）发起同步事务，
     避开 Dhizuku 内部使用的 FIRST_CALL_TRANSACTION + 1/+2；
   - Dhizuku 在自身进程加载本应用类 DhizukuKeepAliveUserService 并以
     (Context) 构造器实例化；该类继承 Binder，重写
     getInterfaceDescriptor() 返回协议描述符，onTransact 处理
     APPLY/RELEASE 并返回结果字符串；
   - APPLY 策略：
     * Android 11+（API 30）：保留现有列表并加入本应用包名，调用
       DevicePolicyManager.setUserControlDisabledPackages，禁止用户
       强行停止/清除数据并豁免 App Standby Buckets；
     * Android 15+：反射查找并调用隐藏/SystemApi
       DevicePolicyManager.setApplicationExemptions(packageName, Set)，
       设置 EXEMPT_FROM_ACTIVITY_BG_START_RESTRICTION(2)、
       EXEMPT_FROM_HIBERNATION(3)、EXEMPT_FROM_POWER_RESTRICTIONS(4)，
       方法不存在或调用失败记录日志并降级；
     * Android 13+（API 33）：调用 DevicePolicyManager.
       setPermissionGrantState 自动授予 POST_NOTIFICATIONS，
       保证常驻前台通知可见；
     * 目标包名不能为空且不能等于 Dhizuku 自身包名，所有异常均被
       try-catch 捕获并以失败结果回传；
     * 只要应用管控或 Android 15+ 系统应用豁免任一成功即视为生效；
   - RELEASE 策略：从应用管控列表仅移除本应用包名（保留其他条目），
     并在 setApplicationExemptions 可用时清空本应用豁免；不主动撤销
     已自动授予的 POST_NOTIFICATIONS；
   - 绑定超时 8 秒；Binder 断开/绑定失败/应用失败后由后续 refresh
     自动重试；服务停止时最多等待 500ms 完成解除事务并解绑；
   - 手动停止（ACTION_STOP）时传 releasePolicies=true，
     系统回收/前台超时等停止场景仅解绑不解除已有策略，
     以便系统重建服务后继续保活；界面下方实时显示
     已生效/等待/失败原因。

--------------------------------------------------------------------
四、HTTPS 客户端与统一协议
--------------------------------------------------------------------
- 实现类：BridgeHttpClient.kt
- 目标地址：https://127.0.0.1:47110 + path（端口常量
  BridgeService.DEFAULT_PORT = 47110，不自动探测其他端口）
- 传输安全：
  * 使用 HttpsURLConnection；
  * 从 assets/shizukubridge_cert.der 读取 X.509 证书，构造仅包含该证书
    的 KeyStore 与 TrustManagerFactory，再初始化 TLS SSLContext；
  * 仅信任与 ShizukuBridgeLib 打包证书一致的证书，不信任系统 CA；
  * HostnameVerifier 额外校验主机名必须为 127.0.0.1，并校验服务端证书
    DER 的 SHA-256 指纹与固定值一致；
  * 自定义 Tls12PlusSocketFactory 仅启用 TLSv1.2 / TLSv1.3
    （按平台支持情况），禁用更旧协议；
  * 客户端证书固定目标证书 SHA-256：
    E846F84183605E595227E098C7384E35557C28208014E9DEBBEA812FCCBC630E
- 请求配置：
  * 方法固定 POST，doOutput=true；
  * Content-Type: application/json; charset=utf-8；
  * Cache-Control: no-store；
  * X-Bridge-Token: 来自 TokenManager.getToken()；
  * 关闭缓存（useCaches=false）与自动重定向（instanceFollowRedirects=false）；
  * 连接超时 3 秒，读取超时 5 秒；
  * 请求体以 UTF-8 JSON 字节写出，使用固定长度流模式；
  * 请求结束在 finally 中 disconnect()。
- 响应处理：
  * 读取状态码与响应体（2xx 读 inputStream，其他读 errorStream）；
  * 异常不向上抛出，记录日志并返回 ok=false、status=0、error=message；
  * isSuccessful 要求 result.ok=true、HTTP 200 且响应 JSON ok=true；
  * 业务方法解析 data 对象并返回对应值，失败返回 null/false。
- 封装方法：
  * hello()：POST /api/hello，空 JSON 对象 {}
  * readFile(path)：POST /api/readFile，请求 {"path":...}，解析
    data.content 后进行 Base64 解码，失败或空内容返回 null
  * writeFile(path, data)：POST /api/writeFile，data 以 Base64（NO_WRAP）
    编码，成功返回 data.written == true
  * playSystemSound(soundId)：POST /api/playSystemSound，成功返回
    data.queued == true（服务端入队交给 Android 客户端执行）
  * vibrate(milliseconds)：POST /api/vibrate，成功返回
    data.queued == true（服务端入队交给 Android 客户端执行）
  * pollCommands(maxCommands=16)：POST /api/commands/poll，解析
    data.commands 为 RemoteCommand(id, action/taskType, payload)，并解析
    顶层 data.devMode 到 PollResult.devMode
  * reportCommandResult(id, ok, status, detail, durationMs, stdout?, stderr?, exitCode?)：
    POST /api/commands/result，按需附带结构化 stdout/stderr/exitCode，
    成功返回 data.recorded == true
  * shutdown()：POST /api/shutdown，成功返回 data.bye == true
  * BridgeService 每轮使用 hello() 与 pollCommands()，执行命令后使用
    reportCommandResult()；其余封装备用。
- 通用响应约定（由 ShizukuBridgeLib 实现）：
  * 成功：{"ok":true,"data":{...}}
  * 失败：{"ok":false,"error":"..."}
  * 所有响应均带 Content-Type: application/json; charset=utf-8 与
    Cache-Control: no-store。

--------------------------------------------------------------------
五、ShizukuBridgeLib 本地 HTTPS 服务端接口概览
--------------------------------------------------------------------
- 服务端实现：LocalHttpsBridgeServer / BridgeServerConfig / JsonUtil
  （详见 ../ShizukuBridgeLib/README.md）
- 监听地址：仅 127.0.0.1，默认端口 47110，HTTP 服务端类型为 JDK 内置
  com.sun.net.httpserver.HttpsServer，使用随库打包的自签名证书
  /shizukubridge-lib/localhost.p12（别名 shizukubridge）。
- 请求处理顺序：仅 POST（否则 405）→ 先读完请求体并限制 1MB
  （超出 413 payload_too_large）→ 校验 X-Bridge-Token（缺失/错误 401
  unauthorized）→ 路径必须以 /api/ 开头（否则 404 not_found）→
  JSON 解析（非法 400 invalid_json）→ 路由。
- 除 /api/hello 允许空请求体外，其余接口空请求体会解析失败；
  统一响应为 JSON。
- 接口列表（全部需要 Token）：

  1. POST /api/hello
     - 请求体可空或 {}；
     - 返回 data：version、service（"shizukubridge-lib"）、port、
       android（PlatformUtil.isAndroid()）、windows
       （PlatformUtil.isWindows()）、pendingCommands、inFlightCommands、
       devMode（服务端作者模式状态）。

  2. POST /api/readFile
     - 参数 path 必填，缺失/空返回 400 missing_path；
     - 调用 ISystemBridge.readFile(path)；
     - 返回 data.content：读取成功为 Base64 字符串，读取失败为 null。

  3. POST /api/writeFile
     - 参数 path、data 必填，缺失分别返回 400 missing_path /
       missing_data；data 非法 Base64 返回 400 invalid_data；
     - 调用 ISystemBridge.writeFile(path, bytes)（当前 PcSystemBridge
       自动创建父目录并覆盖写入）；
     - 返回 data.written：布尔值。

  4. POST /api/playSystemSound
     - 参数 soundId 必填，缺失返回 400 missing_sound_id；
     - 服务端写入内存命令队列（队列满 503 command_queue_full）；
     - 返回 data：queued=true、commandId、soundId；
     - 由 ShizukuBridge 客户端轮询后在本机播放。

  5. POST /api/vibrate
     - 参数 milliseconds 必填，范围 0~60000；
       缺失或非法返回 400 invalid_milliseconds；
     - 服务端写入内存命令队列（队列满 503 command_queue_full）；
     - 返回 data：queued=true、commandId、milliseconds；
     - 由 ShizukuBridge 客户端轮询后在本机震动。

  6. POST /api/tts（新增）
     - 参数 text 非空且 ≤500 字符；可选 rate/pitch（0.1~4.0）、volume（0~1）；
     - 不经过 Shell 白名单；入队 action=tts，由客户端 TextToSpeech 朗读。

  7. POST /api/notify（新增）
     - 参数 text 必填；title 缺省 ShizukuBridge；可选 channel、priority
       （low/default/high）、sound（default/notification/alarm/ringtone/none
       或 content:// / android.resource:// URI）；
     - 不经过 Shell 白名单；入队 action=notify，客户端按优先级/提示音发通知。

  8. POST /api/shell（新增）
     - 参数 command 必填且 ≤4096 字符；
     - 全部安全校验在服务端完成：devMode=false 仅严格白名单（dumpsys/settings
       get/getprop/pm list packages/screencap 等）通过，越界命令 403 且绝不入队；
       通过后 payload 仅含结构化 binary/fixedArgs/userArgs（devMode=false）；
     - devMode=true 跳过白名单，但服务端先向全服广播红色警告
       “警告 作者模式 正在执行高危命令 <command>”，再入队原始 command；
     - 返回 data：queued=true、commandId、devMode。

  9. POST /api/commands/poll
     - 可选参数 max（1~16，默认 16），非法返回 400 invalid_max；
     - 返回 data.commands 数组，每项含 id、action、taskType、payload、
       createdAtMillis；顶层含 data.devMode；服务端对已派发命令保留 15 秒
       租约，超时重排，命令总有效期 60 秒；devMode 关闭时残留作者模式命令
       不下发。

  10. POST /api/commands/result
     - 参数 id、ok 必填，可选 status（100~599）、durationMs（>=0）、
       detail（字符串）、stdout/stderr（≤8192 字符）、exitCode（-1~65535）；
       失败返回 400 对应错误码；
     - 未知命令 id 返回 404 unknown_command；重复回传幂等；
     - action=shell 时服务端把结构化结果打印/广播到 Minecraft 聊天栏；
     - 返回 data：recorded=true、id、action、ok、status。

  11. POST /api/shutdown
     - 返回 data.bye：true；
     - 约 300ms 后 daemon 线程调用 stop() 关闭 HTTPS 服务并释放线程池。

- 服务端通用状态码：
  * 400：invalid_json / missing_path / missing_data / invalid_data /
    missing_sound_id / invalid_milliseconds / empty_text / text_too_long /
    missing_text / invalid_notify / empty_command / command_too_long /
    invalid_stdout / invalid_stderr / invalid_exit_code / invalid_max /
    missing_id / invalid_ok / invalid_status / invalid_duration /
    invalid_detail
  * 403：普通模式 Shell 命令未通过服务端白名单（错误标识如 command_not_allowed /
    shell_metacharacter_not_allowed / settings_command_not_allowed 等）
  * 401：unauthorized
  * 404：not_found / unknown_command
  * 405：method_not_allowed
  * 413：payload_too_large
  * 500：internal_error
  * 503：command_queue_full

--------------------------------------------------------------------
六、Token 与证书配置
--------------------------------------------------------------------
1. 客户端 Token（TokenManager）
   - 首次使用或需要轮换时使用 SecureRandom 生成 32 字节（256 位）随机数；
   - Base64 URL-safe、NO_WRAP、NO_PADDING 编码（43 字符）；
   - 强 Token 校验：必须匹配 43 位 URL-safe Base64，解码后为 32 字节，
     且解码字节中不同取值数量 >= 24；旧版弱/非随机/固定/低熵 Token
     会被判定无效并自动轮换为新随机 Token；
   - 使用 Android Keystore（AndroidKeyStore）中别名
     shizukubridge_token_v1 的不可导出 AES-256-GCM 密钥加密 Token；
   - 加密文件格式：MAGIC "SBT1"(4) + IV长度(1) + IV(12~16) +
     GCM 密文与 16 字节认证标签；AAD 为 "shizukubridge-token-v1"；
   - 保存于 filesDir/token.enc，权限 600（Os.chmod 0x180；失败时回退
     File.setReadable/setWritable）；临时文件写入并 sync 后原子替换；
   - 兼容旧版 filesDir/token.txt：
     * 旧 Token 满足强格式时读取并加密写入 token.enc，成功后删除明文文件；
     * 旧 Token 为弱/非随机时直接删除并生成新的随机 Token；
     * 加密 Token 文件损坏或 Keystore 密钥失效时重新生成并覆盖；
   - 内存缓存于 @Volatile cachedToken，后续读取复用；
   - 若加密写入失败仍返回本次生成的 Token 供当前进程使用，并记录错误日志；
   - 界面通过 TokenManager 读取同一 Token，默认脱敏显示前 4 位 +
     **** + 后 4 位（长度 <= 8 时显示 ****）；
   - 用户点击“复制 Token”或长按 Token 文本复制到系统剪贴板；
   - 当前应用不再自行校验 Token，Token 校验由 ShizukuBridgeLib 服务端
     使用 MessageDigest.isEqual 常量时间完成。
2. 服务端 Token 来源优先级（BridgeServerConfig）
   - JVM 系统属性 -Dshizukubridge.token=...
   - 环境变量 SHIZUKUBRIDGE_TOKEN
   - config/shizukubridge-lib.properties 的 token=...
   - config/shizukubridge-token.txt 单行文本
   - 旧版应用可能生成明文 /data/data/com.hongzhong.shizukubridge/files/token.txt，
     当前客户端版本默认仅加密保存 token.enc 并删除明文旧文件，因此请从应用
     界面复制 Token 配置服务端；服务端保留旧路径读取逻辑用于兼容旧版应用
   - 无 Token 时服务端不启动并记录日志；
   - 端口来源：-Dshizukubridge.port、SHIZUKUBRIDGE_PORT、配置文件 port，
     默认 47110（客户端固定 47110）。
3. TLS 证书
   - 服务端证书/密钥：ShizukuBridgeLib 的
     src/main/resources/shizukubridge-lib/localhost.p12 与 localhost.cer，
     服务端启动时从 classpath 加载，启用 TLSv1.2 / TLSv1.3；
   - 客户端固定证书：ShizukuBridge 的
     app/src/main/assets/shizukubridge_cert.der（与 localhost.cer 相同）；
   - 双方证书 SHA-256 均为
     E846F84183605E595227E098C7384E35557C28208014E9DEBBEA812FCCBC630E。

--------------------------------------------------------------------
七、安全机制
--------------------------------------------------------------------
1. 传输安全
   - 客户端目标固定为 https://127.0.0.1:47110；
   - Manifest 设置 android:usesCleartextTraffic="false"；
   - HttpsURLConnection 使用仅包含内置证书的 TrustManager，精确固定
     服务端证书，防止被其他本地服务或错误证书冒充；
   - HostnameVerifier 校验目标主机必须为 127.0.0.1 且证书 DER 的
     SHA-256 指纹等于固定值；
   - Tls12PlusSocketFactory 强制仅启用 TLS 1.2 / TLS 1.3。
2. Token 保护
   - 32 字节 SecureRandom 随机 Token，严格校验旧 Token 随机性，
     弱/非随机 Token 自动轮换；
   - Android Keystore 不可导出 AES-256-GCM 密钥加密保存于 token.enc，
     文件权限 600；旧明文 token.txt 迁移后删除；
   - 请求头 X-Bridge-Token 携带 Token，仅通过固定证书的 HTTPS 发送；
   - 服务端对所有接口（包括 /api/hello、/api/commands/*）强制校验
     Token，缺失或错误返回 401 unauthorized，使用 MessageDigest.isEqual
     常量时间比较；
   - 服务端未配置 Token 时拒绝启动；
   - 命令队列仅保存在服务端内存，客户端仅执行服务端下发动作
     vibrate/playSystemSound/tts/notify/shell，未知动作返回 400 unsupported_action；
   - 客户端是哑终端：Shell 白名单/作者模式校验 100% 在 Minecraft 服务端完成，
     客户端不包含任何 Shell 白名单/黑名单安全判断；所有 Shell 通过 Shizuku
     newProcess 远程进程执行，本地 untrusted_app 不直接执行命令；普通模式绝不
     使用 sh -c，只用固定表把 binary 映射为 /system/bin 绝对路径并用参数数组执行，
     固定选项与用户参数间插入 --，防止 PATH/符号链接/重命名与参数注入；
   - 作者模式 devMode 仅在服务端内存保存（硬编码随机盐 + PBKDF2-HMAC-SHA256
     210000 次迭代哈希 + 恒定时间比较），MC 重启自动失效；客户端仅在服务端
     下发 devMode=true 时使用 /system/bin/sh -c。
3. 网络面控制
   - 客户端不监听任何端口，减少 Android 侧攻击面；
   - 服务端只绑定 127.0.0.1，不接受局域网连接；
   - 仅接受 POST，请求体上限 1MB。
4. 隐私与系统配置
   - 请求日志仅保存时间戳、uri、来源 IP、状态码、耗时，不记录请求体
     或 Token，不写磁盘；命令执行记录以 /api/commands/<action> 形式
     写入同一内存环形日志；
   - android:allowBackup="false"；
   - android:hardwareAccelerated="false"；
   - 外部签名 keystore 与密码不存入仓库。
5. Dhizuku 保活边界
   - 所有 Dhizuku API、DevicePolicyManager 调用与 Binder 事务均包裹
     try-catch，任何异常只降级为界面状态/日志，不导致应用或 Dhizuku
     进程崩溃；
   - 私有 Binder 协议仅用于本应用向自己的 UserService 传递应用/解除
     保活请求，UserService 不在 Manifest 暴露组件，目标包名经过校验；
   - 系统应用豁免通过反射调用并按 Android 版本/方法存在性降级；
   - 关闭开关或手动停止服务恢复应用管控与系统应用豁免，保留用户
     通知权限授予状态；Dhizuku 暂不可达时在恢复就绪后自动清理。

--------------------------------------------------------------------
八、内存与资源管理
--------------------------------------------------------------------
- BridgeService 健康检查使用单线程 ScheduledExecutorService，线程名
  bridge-client-health，daemon 线程，停止时 shutdownNow 释放。
- BridgeHttpClient 每次请求独立创建 HttpsURLConnection，finally 中断开。
- LogBuffer 使用内存中 ArrayDeque 环形缓冲，最多保存 20 条请求日志，
  仅记录时间、uri、来源 IP、状态码、耗时；命令执行记录同样写入该缓冲。
- CapabilityExecutor 的 Ringtone/ToneGenerator/TTS 在 release() 时停止并
  释放，避免长生命周期服务持有播放资源。
- Service 单例状态与 Helper 只持有 Application Context，不持有
  Activity、Bitmap 或大体积缓存。
- BridgeService 实现 onTrimMemory：
  * 达到 TRIM_MEMORY_UI_HIDDEN 时清空请求日志；
  * 达到 TRIM_MEMORY_BACKGROUND 时清空日志并触发 System.gc()。
- BridgeService 持有 PARTIAL_WAKE_LOCK（tag ShizukuBridge::poll），
  超时 10 分钟自动释放，轮询成功续期，停止与 onDestroy 释放；
  未新增线程或协程，继续复用单线程 daemon 调度器。
- 界面在 onPause 时停止 1 秒周期刷新，onDestroy 时清理 Handler 回调。
- Dhizuku 保活使用单线程 daemon 调度器（dhizuku-keepalive），
  refresh 通过 AtomicBoolean 合并重复请求，绑定超时 8 秒，
  停止时 shutdownNow 释放；连接回调由 Dhizuku API 切回主线程后
  提交到该调度器处理，避免在主线程执行 Binder 事务。

--------------------------------------------------------------------
九、界面功能（MainActivity）
--------------------------------------------------------------------
- 纯平台 Activity（android.app.Activity），布局为 ScrollView + LinearLayout，
  关闭硬件加速，不使用 Compose / AndroidX UI。
- 权限来源切换与 Dhizuku 后台保活：
  * 状态卡片顶部“权限来源”提供水平 RadioGroup：Shizuku、Dhizuku；
  * 选择持久化于 SharedPreferences bridge_ui_prefs 的 privilege_provider
    （取值 shizuku / dhizuku，默认 shizuku），onResume 同步选中状态；
  * 切换只改变状态探测与授权请求目标，不启动/停止 BridgeService，
    也不改变 HTTPS Token、目标地址和 ShizukuBridgeLib 连接逻辑；
  * 状态卡片新增复选框“启用 Dhizuku 后台保活（设备所有者）”
    （dhizukuKeepAliveCheck，默认勾选）及状态文本
    dhizukuKeepAliveStatus；开关持久化于 bridge_ui_prefs 的
    dhizuku_keep_alive_enabled；
  * 切换开关立即保存偏好、Toast 提示并发送 ACTION_REFRESH_KEEPALIVE
    刷新服务（若服务未运行且开关开启则自动启动服务）；状态文本按
    启用/服务运行/保活级别显示已生效（绿色）、等待（橙色）、
    失败（红色）或已停用（灰色），并展示具体策略明细或失败原因；
  * Dhizuku 权限请求回调成功后同时触发一次保活刷新；
  * 在关于弹窗中同步说明 Dhizuku 后台保活机制。
- 电池优化白名单引导：
  * MainActivity.onCreate 启动时通过 PowerManager.isIgnoringBatteryOptimizations
    检查本应用是否已豁免电池优化，异常捕获并记录日志；
  * 未豁免时先弹出平台 AlertDialog 说明息屏轮询需要白名单（不静默跳转），
    用户点击“去设置”后尝试启动带 package:<packageName> URI 的
    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 系统页面；
  * 启动异常（ActivityNotFoundException 等 Throwable）回退到带同一
    package URI 的 Settings.ACTION_APPLICATION_DETAILS_SETTINGS，
    两次均失败则 Toast 提示手动设置；
  * 用户点击“暂不”、取消/关闭弹窗或确认去设置后，在 bridge_ui_prefs
    写入 battery_optimization_prompted=true，拒绝后不重复弹窗；
  * Manifest 声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 权限。
- 右上角更多菜单与关于弹窗：
  * 界面右上角为三个点 ImageButton（moreButton，矢量图标 ic_more_vert）；
  * 点击弹出 PopupMenu（res/menu/menu_main.xml），菜单项为：
    - 「关于」（action_about）：使用平台 AlertDialog 展示关于文案；
    - 「GitHub 源码」（action_github）：通过 ACTION_VIEW 打开
      https://github.com/redz-hong/ShizukuBridge，异常时 Toast 提示；
  * 关于文案 intro_message 包含客户端定位、HTTPS 证书固定与 TLS 1.2/1.3、
    Token 随机生成与 Android Keystore AES-256-GCM 加密保存、自启动与
    常驻通知守护、Shizuku/Dhizuku 权限来源、不监听本地端口与日志仅存内存等；
    文案中的 `100%` 已转义为 `100%%`，修复 getString(..., args) 格式化
    抛异常导致点击即闪退的问题；
  * 关于弹窗末尾通过 PackageManager 动态读取并显示当前 versionName。
- 本地能力开关：
  * 主界面状态卡片下方提供「本地能力开关」卡片（capabilityContainer），
    遍历 Capability.entries 动态生成复选框（通知/震动/TTS/剪贴板/
    Shizuku 命令执行），显示名称与说明；
  * 勾选状态直接读写 SharedPreferences bridge_prefs 的 cap_* 键，
    无需连接服务端即可修改；TTS 与 Shell 默认关闭，开启后客户端才执行
    对应任务；该开关仅为本机用户授权，不参与服务端 Shell 白名单校验。
- 状态卡片：
  * 状态行标题按权限来源显示“Shizuku 状态”或“Dhizuku 状态”，通过
    PrivilegeManager.detectState 展示四态（ShizukuHelper / DhizukuHelper）：
    ready 绿色“就绪 (ready)”、no_permission 橙色“未授权 (no_permission)”、
    not_running 红色（Shizuku 显示“未运行 (not_running)”，Dhizuku 显示
    “未激活 (not_running)”）、not_installed 灰色“未安装 (not_installed)”；
  * 状态行下方提示文案按来源说明当前状态与处理方式：
    Shizuku 使用 ADB/root 权限模型；Dhizuku 使用 DeviceOwner 设备所有者模型，
    未激活时提示在 Dhizuku 中完成激活；
  * 仅当状态为 no_permission 时显示“请求 Shizuku 权限”/
    “请求 Dhizuku 权限”按钮：
    - Shizuku：ShizukuHelper.requestPermissionFromUi 调用
      Shizuku.requestPermission(4101) 拉起 Shizuku 授权；
    - Dhizuku：DhizukuHelper.requestPermission 调用
      Dhizuku.requestPermission(DhizukuRequestPermissionListener) 拉起
      Dhizuku 授权，回调切回主线程后 Toast 并刷新状态；
  * 界面状态卡片左侧“服务状态”显示客户端服务状态：未运行显示“已停止”（红色）；
    运行中未连接显示“连接中...”或“未连接”（橙色）；已连接显示
    “已连接”（绿色）；
  * “服务地址”运行中显示 https://127.0.0.1:47110，未运行显示“未启动”；
  * 服务地址下方提示“服务随应用启动/开机自动运行，并由常驻通知守护后台进程”；
  * MainActivity.onResume 时若 BridgeService.isRunning 为 false，自动调用
    startBridgeService()（startForegroundService + ACTION_WAKE）拉起服务；
  * Token 默认脱敏显示，点击眼睛图标显示/隐藏完整 Token，长按 Token
    复制到剪贴板。
- 服务控制：
  * “启动服务”和“停止服务”按钮根据运行状态切换可见性；
  * 自动启动让用户通常无需点击启动按钮；“启动服务”保留作为手动停止后的
    恢复入口；启动按钮发送 ACTION_WAKE 并调用 startForegroundService；
  * 停止按钮发送 ACTION_STOP 并调用 startService，异常时回退
    stopService 并刷新状态。
- 复制按钮：
  * “复制 Token”复制 Token 到剪贴板，并 Toast 提示“Token 已复制，
    可填入 ShizukuBridgeLib 配置”；
  * “复制唤醒命令”复制 adb 唤醒命令：
    adb shell am start-foreground-service -n
    com.hongzhong.shizukubridge/.BridgeService -a
    com.hongzhong.shizukubridge.action.WAKE
- 最近请求日志：
  * 等宽字体 TextView 显示最近 20 条请求日志（含 /api/hello 与
    /api/commands/vibrate、/api/commands/playSystemSound 等命令执行记录）；
  * onResume 刷新并启动 1 秒周期刷新，onPause 停止；
  * 提供“清空”按钮调用 LogBuffer.clear()。
- 通知权限：
  * Android 13+ 首次进入时动态申请 POST_NOTIFICATIONS；
  * 使用 SharedPreferences bridge_ui_prefs 记录已询问状态；
  * 被拒绝时 Toast 提示“未授予通知权限：常驻守护通知和桥接通知将无法显示”。

--------------------------------------------------------------------
十、AndroidManifest 与打包配置
--------------------------------------------------------------------
- 权限：
  * android.permission.FOREGROUND_SERVICE
  * android.permission.FOREGROUND_SERVICE_SPECIAL_USE
  * android.permission.POST_NOTIFICATIONS
  * android.permission.INTERNET（HTTPS 客户端连接回环地址所需）
  * android.permission.RECEIVE_BOOT_COMPLETED
  * android.permission.VIBRATE
  * android.permission.WAKE_LOCK（PARTIAL_WAKE_LOCK 所需普通权限）
  * android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS（电池优化
    白名单引导所需）
  * com.rosan.dhizuku.permission.API（Dhizuku API 权限）
  * 合并 Shizuku Provider 自带的 moe.shizuku.manager.permission.API_V23
  * Dhizuku 保活策略由 Dhizuku 进程内的 DeviceOwner 身份执行，
    本应用不新增 Manifest 权限；保活 UserService 为普通 Binder 类，
    无需也不会在 Manifest 暴露 Service 组件
- Android 11+ 包可见性 <queries>：
  * <package android:name="moe.shizuku.privileged.api" />，用于检测已安装
    Shizuku（即使 Shizuku 服务尚未启动，也能显示 not_running 而非
    not_installed）；
  * <package android:name="com.rosan.dhizuku" />，用于检测 Dhizuku 是否安装；
  * <provider android:authorities="com.rosan.dhizuku.server.provider" />，
    用于 Dhizuku.init(context) 通过 ContentProvider 获取服务 Binder；
  * intent action com.rosan.dhizuku.server.provider 与
    com.rosan.dhizuku.action.request.permission，用于发现 Dhizuku Provider
    与拉起授权界面。
- application 属性：
  * usesCleartextTraffic=false（禁止明文 HTTP）
  * allowBackup=false
  * hardwareAccelerated=false
- 组件：
  * MainActivity：exported=true，MAIN / LAUNCHER；
  * BridgeService：exported=false，foregroundServiceType=specialUse，
    stopWithTask=false，并声明 PROPERTY_SPECIAL_USE_FGS_SUBTYPE
    属性文案（本地 HTTPS 客户端，携带共享 Token 连接本地
    ShizukuBridgeLib 服务并监控连接）；
  * BootReceiver：exported=true，监听 BOOT_COMPLETED、
    QUICKBOOT_POWERON、com.htc.intent.action.QUICKBOOT_POWERON 与
    MY_PACKAGE_REPLACED，收到后自动启动 BridgeService，启动失败时发提示通知；
  * ShizukuProvider：authorities=${applicationId}.shizuku，
    exported=true，permission=INTERACT_ACROSS_USERS_FULL，
    multiprocess=false。
- FCL 插件识别（原生库插件身份）：
  * 在 <application> 下声明 5 个 meta-data：
    FCLNativePlugin=true、des="ShizukuBridge 本地 HTTP 桥"、
    environment=""、minMCVer=""、maxMCVer=""；
  * FCL 通过 queryIntentActivities(ACTION_MAIN, GET_META_DATA)
    扫描非系统应用，并按 FCLNativePlugin 将本应用列为“原生库插件”；
  * FCL 的插件开关只维护自身 disabledPlugins 禁用名单，
    不会 setComponentEnabledSetting、force-stop 或停止 BridgeService；
  * 本应用没有原生库，environment 为空，因此 Pojav 启动链路
    仅会追加一个空的 nativeLibraryDir，不注入环境变量。
- ProGuard/R8 keep 规则：
  * 保留 SourceFile / LineNumberTable；
  * 保留 moe.shizuku.**（规范要求保留）；
  * 保留 rikka.shizuku.Shizuku（含内部类）、ShizukuRemoteProcess、
    ShizukuProvider（含内部类），确保 Shizuku 相关反射调用不被裁剪或改名；
  * 保留 com.rosan.dhizuku.**，确保 Dhizuku AIDL、Binder 代理与
    DhizukuRequestPermissionListener 回调在 R8 压缩后仍可跨进程通信；
  * 保留 com.hongzhong.shizukubridge.DhizukuKeepAliveProtocol 与
    DhizukuKeepAliveUserService（含内部类），确保 Dhizuku 进程按类名
    反射实例化 UserService、调用 (Context) 构造器与私有 Binder 协议；
  * 保留 androidx.core.os.BundleCompat：Dhizuku-API 2.5.4 的
    DhizukuUserServiceArgs 引用了 BundleCompat.getParcelable，
    但制品未声明 androidx.core 传递依赖；应用内置最小兼容实现
    （app/src/main/java/androidx/core/os/BundleCompat.java）修复
    NoClassDefFoundError，无需联网引入完整 androidx.core；
  * dontwarn android.app.ActivityThread（Dhizuku 无参 init() 引用）与
    androidx.annotation.**（Dhizuku 类上的编译期注解）。
- 资源与资产：
  * assets/shizukubridge_cert.der 随 APK 打包，用于 HTTPS 证书固定；
  * Release 构建启用 R8 代码压缩与资源压缩，v1.3.1 已签名
    发行包体积约 92KB（94,244 字节）。

--------------------------------------------------------------------
十一、主要文件与职责
--------------------------------------------------------------------
根目录：
- .github/workflows/android-ci.yml  GitHub Actions CI：push/PR/手动触发，
                                  安装 JDK 21 与 Android SDK 35，覆盖
                                  aapt2 路径后构建 Debug/Release 并上传 APK
- settings.gradle.kts          项目名与仓库、模块声明
- build.gradle.kts             AGP 8.7.3 与 Kotlin 2.0.21 插件版本
- gradle.properties            JVM 内存、AndroidX、R 类非传递配置、
                               Termux aapt2 覆盖
- gradlew / gradlew.bat        Gradle Wrapper 启动脚本
- gradle/wrapper/*             Gradle 8.9 Wrapper 配置与 jar
- .gitignore                   构建产物与 IDE 配置忽略规则
- app/build.gradle.kts         模块配置（包名、SDK、buildToolsVersion、
                              外部 release 签名、依赖）
- app/proguard-rules.pro       R8 / ProGuard keep 规则
- README.md                    项目说明与构建/使用文档
- FEATURES.md                  本文件：功能与验收要点

app/src/main/：
- AndroidManifest.xml          权限、Activity、Service、Receiver、Provider、
                              Dhizuku queries、FCL 元数据、禁用明文流量
- assets/shizukubridge_cert.der 固定信任的 ShizukuBridgeLib TLS 证书
- java/com/hongzhong/shizukubridge/：
  * MainActivity.kt            界面交互、权限来源切换、Dhizuku 保活开关/状态刷新、电池优化白名单引导、
                               自动启动服务、Token 显示/复制、日志展示
  * BridgeService.kt           前台客户端服务生命周期、自动启动/START_STICKY、PARTIAL_WAKE_LOCK 获取/续期/释放、
                               5 秒健康检查、命令轮询/本机执行/结果回传与日志记录、
                               Dhizuku 保活启动/刷新/停止、通知状态更新
  * BridgeHttpClient.kt        HttpsURLConnection、证书/指纹/主机名固定、TLS1.2+、Token 请求头、
                               各 HTTPS 接口封装（含 commands/poll、commands/result）
  * TokenManager.kt            SecureRandom Token 生成、强随机校验与旧 Token 轮换、
                               Android Keystore AES-256-GCM 加密保存与旧明文迁移
  * NotificationHelper.kt      通知通道、常驻前台通知、连接状态更新、普通通知与剪贴板降级通知
  * LogBuffer.kt               内存中 20 条请求日志环形缓冲
  * BootReceiver.kt            开机/应用更新后自动启动 BridgeService
  * PrivilegeManager.kt        权限来源枚举、四态枚举、Shizuku/Dhizuku 选择持久化与状态分发
  * ShizukuHelper.kt           Shizuku 四态检测与 UI 授权请求（MainActivity 使用）；
                               BridgeService 也持有实例供 CapabilityExecutor 的
                               shizuku_exec 能力使用
  * DhizukuHelper.kt           Dhizuku 安装/激活/授权四态检测与授权请求回调（独立于 Shizuku）
  * DhizukuKeepAliveManager.kt Dhizuku 后台保活开关持久化、UserService 绑定/解绑、
                               单线程调度与重试、策略应用/解除、界面状态发布
  * DhizukuKeepAliveProtocol.kt 私有 Binder 协议描述符与 APPLY/RELEASE 事务码
  * DhizukuKeepAliveUserService.kt
                               在 Dhizuku 进程中执行的 DeviceOwner 保活策略
                               （应用管控锁定、Android 15+ 系统应用豁免、通知权限授予）
  * Capability.kt             本地用户能力开关（notify/vibrate/tts/clipboard/shizuku_exec）
  * CapabilityExecutor.kt     服务端任务分发执行：vibrate/playSystemSound/tts/notify/shell
  * ShellExecutor.kt          哑终端 Shell 执行器：通过 ShizukuHelper.runProcess
                               调用 Shizuku 远程进程执行；固定绝对路径映射、-- 分隔、
                               参数数组（普通模式）/ /system/bin/sh -c（仅 devMode）
  * SecurityGuard.kt / RateLimiter.kt  历史辅助模块
- java/androidx/core/os/BundleCompat.java：
                               Dhizuku-API 2.5.4 引用但未声明依赖的
                               BundleCompat.getParcelable 最小兼容实现
- res/layout/activity_main.xml 主界面：权限来源切换、状态卡片、Token 区、控制按钮、日志区
- res/drawable/：
  * bg_card.xml                卡片圆角/描边背景
  * ic_eye.xml / ic_eye_off.xml Token 显示/隐藏图标
  * ic_stat_bridge.xml         通知小图标
  * ic_launcher.xml            应用图标
- res/values/：
  * strings.xml                应用名与界面文案
  * colors.xml                 状态/文本/背景色
  * themes.xml                 平台 Material 主题（无 ActionBar）

--------------------------------------------------------------------
十二、当前验收要点与自测
--------------------------------------------------------------------
已完成的构建与测试：
- ShizukuBridgeLib：./gradlew build 通过（BUILD SUCCESSFUL，v1.2.3）；
- ShizukuBridgeLib HTTPS 冒烟测试覆盖：Token 鉴权 401、GET 405、
  未知路径 404、非法 JSON 400、Base64 校验、文件读写/自动建目录/覆盖
  截断、缺失文件返回 null、提示音/震动入队与命令队列轮询/结果回传、
  /api/shutdown 停止服务；
- ShizukuBridge：v1.4.2（versionCode 11）执行
  ./gradlew assembleDebug assembleRelease --console=plain --offline
  构建通过（BUILD SUCCESSFUL）；gradle.properties 配置
  android.builder.sdkDownload=false 避免配置阶段联网拉取 SDK 清单；
- Release 已使用 ~/.android-keystores/shizukubridge/ 下签名文件完成签名，
  apksigner verify 通过（APK Signature Scheme v2），签名证书 SHA-256 为
  69bd0c18bc200000cba8aac3c50e0a339cf1259393f2219dbd5bf58a5ca2f67e；
  Debug 体积约 929KB（951,187 字节），Release 体积约 92KB（94,244 字节）；
- aapt2 dump badging 确认 Debug/Release 均为 versionCode='8'
  versionName='1.3.1'；合并 Manifest 保留 com.rosan.dhizuku.permission.API、
  Dhizuku queries、BootReceiver 广播与 BridgeService specialUse 声明，
  并新增 WAKE_LOCK 与 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 权限；
- R8 mapping 与 classes.dex 确认保留
  com.hongzhong.shizukubridge.DhizukuKeepAliveUserService
  (Context) 构造器、onTransact、getInterfaceDescriptor 与
  DhizukuKeepAliveProtocol；DEX 包含 setUserControlDisabledPackages、
  setApplicationExemptions、setPermissionGrantState、
  dhizuku_keep_alive_enabled、IDhizukuKeepAlive 等保活实现标记；Debug 与
  Release DEX 均已保留 androidx/core/os/BundleCompat 与
  getParcelable(Bundle,String,Class)（R8 mapping 未混淆），修复
  DhizukuUserServiceArgs 绑定时的 NoClassDefFoundError；并保留
  AndroidKeyStore、shizukubridge_token_v1、token.enc、SBT1、
  TLSv1.3 等既有实现标记；DEX 同时包含 ShizukuBridge::poll（WakeLock tag）、
  PARTIAL_WAKE_LOCK 相关调用标记、isIgnoringBatteryOptimizations、
  android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS、
  android.settings.APPLICATION_DETAILS_SETTINGS 与
  battery_optimization_prompted；
- 服务端证书与客户端固定证书 SHA-256 一致，APK 内 assets 证书 SHA-256 为：
  e846f84183605e595227e098c7384e35557c28208014e9debbea812fccbc630e。

当前架构验收要点：
- 应用包名为 com.hongzhong.shizukubridge，APK 内 Manifest 与代码包一致；
- ShizukuProvider authority 为 com.hongzhong.shizukubridge.shizuku；
- 界面唤醒命令与 Service Action 使用 com.hongzhong.shizukubridge 前缀；
- Debug 与 Release 构建通过，Release 开启 R8 与资源压缩并带签名；
- 应用启动后不监听任何本地 HTTP/HTTPS 端口，不生成 port.txt；
- 首次打开界面或自动启动服务时生成/校验 Token，保存为加密文件
  files/token.enc（权限 600），不再保留明文 files/token.txt；
- 旧版弱/非随机 Token 会被自动轮换为新随机 Token；强旧 Token 迁移加密
  保存后删除旧明文文件；
- Token 使用 Android Keystore AES-256-GCM 加密，篡改/损坏密文或密钥失效
  时重新生成；界面展示与请求头使用相同 Token；
- 打开应用（onResume）自动启动 BridgeService，无需手动点击启动；开机
  （BOOT_COMPLETED）与应用更新（MY_PACKAGE_REPLACED）后 BootReceiver
  自动启动服务；
- 客户端前台服务启动后请求 https://127.0.0.1:47110/api/hello，并携带
  X-Bridge-Token；服务端未启动、Token 错误或证书/指纹不匹配时显示未连接；
- 常驻前台通知显示客户端运行与连接状态，状态变化时刷新通知，点击通知
  打开应用；服务在非手动停止路径返回 START_STICKY，被回收重建后恢复
  轮询与通知；
- BridgeService.onCreate 获取 tag 为 ShizukuBridge::poll 的
  PARTIAL_WAKE_LOCK，超时 10 分钟，每轮轮询成功续期，onDestroy 与停止
  流程释放；健康检查/命令轮询周期为 5 秒，仍使用单线程 daemon 调度器；
- 应用启动时未豁免电池优化会弹窗说明，确认后打开带 package URI 的
  ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，异常回退应用详情页；
  点击暂不/取消后写入 bridge_ui_prefs 的 battery_optimization_prompted，
  不再重复弹窗；
- 服务端启动且 Token 匹配时显示“已连接”，日志记录 /api/hello 200，
  前台通知显示已连接；
- 服务端收到 /sbl vibrate 或 POST /api/vibrate 后返回 queued=true 和
  commandId；客户端下一轮轮询拉取命令，在本机执行震动（受 cap_vibrate
  开关控制），客户端日志新增 /api/commands/vibrate 记录，并通过
  /api/commands/result 回传执行结果；
- 服务端提示音/震动/TTS/通知/Shell HTTP 接口与游戏内测试指令不再直接在
  服务端 JVM 调用 AndroidSystemBridge 执行，所有设备动作统一由 Android
  客户端完成；
- /sbl tts 或 POST /api/tts 入队后客户端使用 TextToSpeech 朗读（rate/pitch/volume
  生效，受 cap_tts 开关控制）；/sbl notify 或 POST /api/notify
  使用 NotificationManager 发送（high 映射 IMPORTANCE_HIGH，自定义提示音绑定到
  通道，受 cap_notify 开关控制）；
- /sbl shell 普通模式仅白名单命令可入队，越界命令被服务端直接拒绝且客户端
  永远不会收到；客户端所有 Shell 均通过 Shizuku 远程进程执行，本地
  untrusted_app 不直接 ProcessBuilder；普通模式使用 /system/bin 绝对路径与参数
  数组，不出现 sh -c，固定选项与用户参数间带 --；作者模式经 PBKDF2 校验开启后
  每次执行前全服广播红色警告，客户端按 devMode=true 通过 Shizuku 远程进程用
  /system/bin/sh -c 执行；Shizuku 未就绪时返回 503 shizuku_not_ready；
- Shell 执行完成回传 stdout/stderr/exitCode 后，Minecraft 聊天栏显示结构化结果；
- 点击“停止服务”后前台通知移除、服务停止，不再执行健康检查；下次打开
  应用或重启后仍会自动启动；手动停止时若 Dhizuku 保活已连接，会先尝试
  解除应用管控与系统应用豁免；
- 界面默认勾选“启用 Dhizuku 后台保活（设备所有者）”，保存于
  bridge_ui_prefs 的 dhizuku_keep_alive_enabled；Dhizuku 未安装/未激活/
  未授权时显示等待提示且不影响前台服务；授权就绪后服务通过
  Dhizuku.bindUserService 绑定 DhizukuKeepAliveUserService，在 Dhizuku
  进程执行 setUserControlDisabledPackages（Android 11+）、反射
  setApplicationExemptions（Android 15+）与通知权限自动授予
  （Android 13+），界面显示已生效/失败明细；关闭开关或手动停止服务时
  恢复本应用的应用管控与系统应用豁免；
- DhizukuKeepAliveUserService 在 Release 中保留完整类名与 (Context)
  构造器，可在 Dhizuku 进程被反射加载，私有 Binder 协议事务可返回
  应用/解除结果；系统能力不支持或调用失败时仅降级显示错误，不崩溃；
- 界面右上角显示三个点「更多」按钮，点击展开「关于」与「GitHub 源码」菜单；关于弹窗显示应用介绍与当前版本号；
- 界面提供本地能力开关（通知/震动/TTS/剪贴板/Shell），持久化于 cap_* 偏好；
- 界面可显示/隐藏并复制 Token，可复制唤醒命令；
- 界面“权限来源”可在 Shizuku / Dhizuku 间切换，选择保存于
  bridge_ui_prefs 的 privilege_provider，重建界面/重启应用后保持；
- 选择 Shizuku 时显示 Shizuku 四态：手机已安装 Shizuku 但服务未启动时，
  应显示“未运行 (not_running)”而非“未安装 (not_installed)”（Android 11+
  需依赖 Manifest 中 Shizuku 包的 <queries> 声明）；选择 Dhizuku 时独立检测 Dhizuku：
  未安装→not_installed；已安装但未激活为设备所有者或服务不可达→
  not_running；已连接但未授权→no_permission；已授权→ready；
  两种来源的异常均被捕获并降级为可展示状态，不导致应用崩溃；
- 状态为 no_permission 时显示请求权限按钮，分别拉起 Shizuku 或 Dhizuku
  授权流程；Dhizuku 回调结果切回主线程刷新状态并 Toast 提示；
- 切换权限来源不会停止/重启 BridgeService，不影响 HTTPS 连接、Token、
  请求日志与 ShizukuBridgeLib 服务端；
- BOOT_COMPLETED / QUICKBOOT_POWERON / MY_PACKAGE_REPLACED 自动启动
  BridgeService，启动失败时尝试发送状态提示通知；
- FCL 设置→插件管理可看到 ShizukuBridge，类型显示为原生库插件，
  开关可切换；关闭后客户端后台服务仍按原有逻辑独立运行；
- HTTPS 服务端接口行为与 Token 校验详见 ShizukuBridgeLib 文档及冒烟测试。
