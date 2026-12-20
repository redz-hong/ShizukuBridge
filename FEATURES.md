====================================================================
ShizukuBridge —— 当前代码功能总结
====================================================================
说明：本文件仅作为项目文档，位于项目根目录，不参与 Gradle 编译，
      也不会被打包进 APK（打包内容仅来自 app/src/main 与依赖）。
整理时间：2026-12-20 07:05

--------------------------------------------------------------------
一、项目基础信息
--------------------------------------------------------------------
- 类型：Android 本地 HTTP 中转网关应用（配合 Minecraft 模组使用）
- 应用名：ShizukuBridge
- 包名 / namespace / applicationId：com.hongzhong.shizukubridge
- 版本：versionName 1.0.0，versionCode 1
- SDK：minSdk 26 / targetSdk 35 / compileSdk 35
- 语言与界面：Kotlin 2.0.21，传统 View + XML（禁止 Compose）
- 网络框架：NanoHTTPD 2.3.1；JSON 使用 Android 内置 org.json
- 权限框架：Shizuku API / Provider 13.1.5（官方坐标 dev.rikka.shizuku）
- 明确未引入：Compose、Ktor、Netty、OkHttp、Gson、Moshi、Jackson、
  Retrofit、Room、依赖注入框架、协程
- 构建配置：AGP 8.7.3，Gradle Wrapper 8.9，Java / Kotlin 目标 17，
  buildConfig 关闭；release 开启 isMinifyEnabled 与 isShrinkResources，
  使用 proguard-android-optimize.txt + app/proguard-rules.pro
- 构建命令：./gradlew assembleDebug / ./gradlew assembleRelease
- 入口组件：
  * 界面：com.hongzhong.shizukubridge.MainActivity
  * 前台服务：com.hongzhong.shizukubridge.BridgeService
  * 开机广播：com.hongzhong.shizukubridge.BootReceiver
- 唤醒 Action：
  * com.hongzhong.shizukubridge.action.START
  * com.hongzhong.shizukubridge.action.WAKE
  * com.hongzhong.shizukubridge.action.STOP

--------------------------------------------------------------------
二、整体架构与运行流程
--------------------------------------------------------------------
- 定位：Minecraft Java 版模组运行在独立 JVM 中，无法直接调用 Android
  系统能力；ShizukuBridge 在 Android 侧提供本地 HTTP 接口，
  把通知、震动、TTS、剪贴板、Shizuku shell 等能力暴露给模组。
- 服务默认不运行：只有外部 Intent（例如 Minecraft 模组唤醒）或用户在
  MainActivity 手动点击“启动服务”时才会启动 BridgeService。
- 服务启动后按需监听本地回环 HTTP 服务，并进入前台服务状态，
  在通知栏显示监听端口。
- 请求链路：
  NanoHTTPD(127.0.0.1) → 2 线程 daemon 线程池 → BridgeHttpServer 路由
  → 限流 / 鉴权 / 能力白名单 / 参数校验 → CapabilityExecutor 或
  ShizukuHelper → 统一 JSON 响应。
- 运行期间每收到一次 HTTP 请求都会刷新 lastActiveTime；
  空闲超时或调用 /api/shutdown 后，服务自动回收资源并停止。

--------------------------------------------------------------------
三、服务生命周期（按需启动与空闲退出）
--------------------------------------------------------------------
1. 启动
   - Manifest 中 BridgeService 为 exported=false，防止外部应用随意绑定；
   - 用户在界面点击“启动服务”时通过 startForegroundService 发送
     ACTION_WAKE Intent；外部模组可发送带 ACTION_WAKE 的 Intent 启动；
   - onStartCommand 收到 ACTION_STOP 时立即走清理流程。
2. 端口监听
   - 只监听 127.0.0.1；
   - 默认端口 47110，被占用时依次递增，最多尝试 20 个端口
     （47110~47129）；
   - 实际端口写入 filesDir/port.txt，文件权限设置为 600；
   - 关闭服务时删除 port.txt。
3. 前台服务
   - Manifest 声明 foregroundServiceType="specialUse"，并配置
     PROPERTY_SPECIAL_USE_FGS_SUBTYPE 属性文案；
   - Android 14+ 使用带 ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
     的 startForeground 重载，其他版本按情况调用两参数版本；
   - startForeground 调用包裹 try-catch，失败时返回 false 并立即清理，
     不抛出未捕获异常导致崩溃；
   - 实现 onTimeout(startId, fgsType)，触发后立即 stopSelf()/清理；
   - 不申请 WAKE_LOCK 权限。
4. 空闲自动停止
   - 每 10 秒检查一次 lastActiveTime；
   - 空闲超过 45 秒时依次执行：
     关闭 NanoHTTPD → 释放 2 线程请求池 → 释放 TTS 等可重建对象
     → stopSelf() → 移除前台通知并删除 port.txt；
   - 使用 AtomicBoolean 保证清理流程只执行一次；
   - onDestroy 再次兜底释放 HTTP 服务、Shizuku 监听、TTS 与通知。
5. /api/shutdown
   - 校验 token 后先返回 {"ok":true,"data":{"bye":true}}；
   - 约 300ms 后延迟触发统一停止流程，确保响应先发回客户端。
6. 开机广播
   - BootReceiver 只响应 ACTION_BOOT_COMPLETED；
   - 若桥接服务未运行，仅发送通知“桥接未运行，进入 Minecraft 时会自动唤醒”；
   - 绝不在开机广播中启动 BridgeService。

--------------------------------------------------------------------
四、HTTP 服务器与统一协议
--------------------------------------------------------------------
- 服务器：NanoHTTPD 2.3.1（实际包名 fi.iki.elonen）。
- 监听地址：仅 127.0.0.1。
- 请求方式：全部接口只接受 POST，其他方法返回 405 method_not_allowed。
- 路径前缀：只处理 /api/ 路径，其他路径返回 404 not_found。
- 线程模型：自定义 NanoHTTPD.AsyncRunner 把请求交给固定 2 线程的
  ThreadPoolExecutor，线程名 bridge-http-N，全部为 daemon 线程；
  关闭服务时 shutdownExecutor() 调用 shutdownNow() 释放。
- 请求体：content-length 超过 1MB 返回 413 payload_too_large；
  读取失败返回 400 bad_request。
- JSON 解析：能力接口解析失败返回 400 invalid_json；
  空请求体视为空 JSON 对象 {}；/api/hello 不要求解析业务参数。
- 统一响应格式：
  * 成功：{"ok":true,"data":{...}}
  * 失败：{"ok":false,"error":"..."}
  * 能力关闭：{"ok":false,"error":"capability_disabled","capability":"xxx"}
  * 限流：{"ok":false,"error":"rate_limited","retryAfter":秒数}
- 所有响应均带 Content-Type: application/json; charset=utf-8 与
  Cache-Control: no-store。
- NanoHTTPD 2.3.1 内置状态枚举缺少 504，BridgeHttpServer.statusFor
  通过自定义 IStatus 补充 "504 Gateway Timeout"。

--------------------------------------------------------------------
五、API 接口明细
--------------------------------------------------------------------
1. POST /api/hello（无需 token）
   - 请求体可为空或 {}；
   - 返回 data：
     * version："1.0.0"
     * shizuku：四态小写字符串
       not_installed / not_running / no_permission / ready
     * capabilities：当前已开启能力 key 的 JSON 数组
   - 用于模组探测版本、Shizuku 状态与能力开关。

2. POST /api/notify（需要 token，能力 notify，默认开启）
   - 参数：title（缺省 "ShizukuBridge"）、text（默认空）、
     channel（默认 "bridge"）、priority（low / default / high）；
   - priority 非法返回 400 invalid_priority；
   - 发送 BigTextStyle 通知，通道 importance 按 priority 映射；
   - 无法发通知（权限被拒等）返回 403 notification_not_allowed；
   - 成功返回 data：sent=true、channel、priority。

3. POST /api/vibrate（需要 token，能力 vibrate，默认开启）
   - 参数：pattern 长整型数组，长度 1~256，每项必须 >=0，
     单项上限钳制为 60000ms，且不能全为 0；
   - 缺少或非法返回 400 missing_pattern / invalid_pattern；
   - Android 12+ 通过 VibratorManager 获取默认 Vibrator，
     低版本回退 VIBRATOR_SERVICE；
   - 优先反射检查 canVibrate()，不存在时回退 hasVibrator()；
   - 无振动马达或不可振动返回 403 cannot_vibrate；
   - 成功返回 data：vibrated=true。

4. POST /api/tts（需要 token，能力 tts，默认关闭）
   - 参数：text（必填非空）、rate（默认 1.0，(0,4]）、
     pitch（默认 1.0，(0,4]）；
   - 参数非法返回 400 empty_text / invalid_rate / invalid_pitch；
   - TextToSpeech 采用懒加载 + 5 秒等待闩，初始化失败或无可用引擎
     返回 503 tts_unavailable；
   - 朗读使用 QUEUE_FLUSH，成功返回 data：spoken=true。

5. POST /api/clipboard（需要 token，能力 clipboard，默认关闭）
   - 参数：text（必填非空），空内容返回 400 empty_text；
   - Android 13 以下或应用当前处于前台（IMPORTANCE_FOREGROUND）时
     直接写入系统剪贴板，返回 data：written=true；
   - Android 13+ 不在前台或直接写入失败时，降级为 BigTextStyle 通知
     “剪贴板内容（请长按复制）”，返回 data：
     degraded="notification"、notified=是否通知成功。

6. POST /api/shizuku/exec（需要 token，能力 shizuku_exec，默认关闭）
   - 参数：cmd（shell 命令字符串）；
   - 先由 SecurityGuard 校验长度与危险命令黑名单，再检查 Shizuku 状态；
   - 空命令返回 400 empty_command；
   - 长度超过 4096 返回 400 command_too_long；
   - 命中危险命令黑名单返回 403 dangerous_command；
   - Shizuku 未就绪或调用异常返回 503 shizuku_not_ready / shizuku_error；
   - 通过反射调用 Shizuku 私有静态方法 newProcess(String[],String[],String)，
     以 sh -c 执行命令；
   - stdout / stderr 分别由 daemon 线程读取，单流最多保留 64KB；
   - 执行超过 10 秒强制 destroy/destroyForcibly 并返回 504 command_timeout；
   - 成功返回 data：stdout、stderr、exitCode。

7. POST /api/shutdown（需要 token）
   - 成功返回 {"ok":true,"data":{"bye":true}}；
   - 随后停止服务、关闭端口并移除前台通知。

--------------------------------------------------------------------
六、Shizuku 集成与四态状态机
--------------------------------------------------------------------
- 依赖：dev.rikka.shizuku:api:13.1.5 与
  dev.rikka.shizuku:provider:13.1.5；
  Manifest 显式声明 rikka.shizuku.ShizukuProvider，
  authorities 为 ${applicationId}.shizuku
  （即 com.hongzhong.shizukubridge.shizuku），
  permission 为 android.permission.INTERACT_ACROSS_USERS_FULL。
- 四态：
  * not_installed：未检测到 Shizuku（包名 moe.shizuku.privileged.api
    不存在且 isPreV11() 为 false）
  * not_running：已安装但 binder 未运行
  * no_permission：binder 可用但 checkSelfPermission 未授权
  * ready：binder 可用且已授权
- 检测顺序：pingBinder() → checkSelfPermission() → 包安装状态。
- 权限申请：
  * 注册 Shizuku.OnRequestPermissionResultListener（请求码 4101）；
  * 服务启动时若状态为 no_permission，调用 requestPermission()；
  * 回调后 refresh() 更新状态；
  * ShizukuHelper.release() 时移除该监听。
- Binder 死亡监听：
  * 在 ready / no_permission 状态下对 binder 调用 linkToDeath 注册
    DeathRecipient；
  * Binder 断开时状态置为 not_running，并发送通知
    “Shizuku 已断开 / Shizuku 服务已断开，请重启 Shizuku 后再使用桥接服务”；
  * 释放或重新绑定时调用 unlinkToDeath。
- 所有 Shizuku API 调用均包裹 try-catch，异常写入 Log 并转换为
  503 等可返回错误，不让异常穿透到服务或界面。

--------------------------------------------------------------------
七、安全机制
--------------------------------------------------------------------
1. Token
   - 首次启动使用 SecureRandom 生成 32 字节随机数；
   - Base64 URL-safe、NO_WRAP、NO_PADDING 编码后写入
     filesDir/token.txt，权限 600（chmod 0x180，失败时回退
     File.setReadable/setWritable）；
   - 除 /api/hello 外所有接口必须携带 X-Bridge-Token 请求头；
   - header 名称忽略大小写匹配；
   - 使用 MessageDigest.isEqual() 做常量时间比较；
   - 缺失或不匹配统一返回 401 {"ok":false,"error":"unauthorized"}。
2. 能力白名单
   - 保存在 SharedPreferences bridge_prefs，key 为 cap_<能力名>；
   - 默认值：notify=true、vibrate=true、tts=false、clipboard=false、
     shizuku_exec=false；
   - 关闭的能力即使 token 正确也返回 403 capability_disabled，
     并附带 capability 字段；
   - 界面可实时切换，下一次请求立即生效。
3. 限流
   - 按 URI 做滑动窗口限流，每 URI 每 60 秒最多 120 次；
   - 使用 ConcurrentHashMap<String, ArrayDeque<Long>> 记录时间戳；
   - 超过限制返回 429 rate_limited 与 retryAfter（秒）。
4. 命令注入防护
   - SecurityGuard 对 /api/shizuku/exec 做长度与黑名单校验；
   - 黑名单正则覆盖（忽略大小写）：
     rm -rf、rm -r -f、mkfs、dd if=、重定向写入 /dev/、
     reboot、shutdown、pm uninstall、settings put global、
     am force-stop com.android.；
   - 命中即返回 403 dangerous_command，不执行命令。
5. 请求日志
   - 全部 HTTP 请求都会记录到内存日志与 Log.d("ShizukuBridge", ...)；
   - 仅保存：时间戳、uri、来源 IP、状态码、耗时（毫秒）；
   - 不记录请求体、token 等敏感内容，不写磁盘文件。

--------------------------------------------------------------------
八、内存与资源管理
--------------------------------------------------------------------
- HTTP 线程池固定 2 个 daemon 线程，线程名前缀 bridge-http-，
  服务停止时释放。
- LogBuffer 使用内存中 ArrayDeque 环形缓冲，最多保存 20 条请求日志。
- Service 单例与各 Helper 只持有 Application Context，不持有 Activity、
  Bitmap 或大体积缓存。
- BridgeService 实现 onTrimMemory：
  * 达到 TRIM_MEMORY_UI_HIDDEN 时清空请求日志；
  * 达到 TRIM_MEMORY_BACKGROUND 时清空日志、释放 TTS 并触发 System.gc()。
- TTS 仅在实际调用时懒加载，服务停止或内存回收时释放并支持之后重建。
- Shizuku 权限监听与 binder 死亡监听在服务销毁时全部移除。

--------------------------------------------------------------------
九、界面功能（MainActivity）
--------------------------------------------------------------------
- 纯平台 Activity（android.app.Activity），布局为 ScrollView + LinearLayout，
  关闭硬件加速，不使用 Compose / AndroidX UI。
- 状态卡片：
  * Shizuku 四态显示不同颜色：ready 绿色、no_permission 橙色、
    not_running 红色、not_installed 灰色；
  * 显示服务运行状态与监听端口 127.0.0.1:port；
  * Token 默认显示前 4 位 + **** + 后 4 位（长度 <=8 时显示 ****）；
    点击眼睛图标显示/隐藏完整 Token；长按 Token 复制到剪贴板。
- 服务控制：
  * “启动服务”和“停止服务”按钮根据运行状态切换可见性；
  * 启动按钮发送 ACTION_WAKE 并调用 startForegroundService；
  * 停止按钮发送 ACTION_STOP，异常时回退 stopService。
- “复制唤醒 Intent 命令”按钮复制 adb 唤醒命令，命令中的包名为
  com.hongzhong.shizukubridge：
  adb shell am start-foreground-service -n
  com.hongzhong.shizukubridge/.BridgeService -a
  com.hongzhong.shizukubridge.action.WAKE
- 能力开关列表：
  * 根据 Capability 枚举动态生成行与 Switch；
  * 开关状态读写 SharedPreferences；
  * shizuku_exec 行额外显示红色警告“高危：允许远程执行 shell 命令”。
- 最近日志：
  * 等宽字体 TextView 显示最近 20 条请求日志；
  * onResume 刷新并启动 1 秒周期刷新，onPause 停止；
  * 提供“清空”按钮调用 LogBuffer.clear()。
- 通知权限：
  * Android 13+ 首次进入时动态申请 POST_NOTIFICATIONS；
  * 使用 SharedPreferences 记录已询问状态；
  * 被拒绝时 Toast 提示“无法发送通知，桥接的 notify 能力将不可用”。

--------------------------------------------------------------------
十、AndroidManifest 与打包配置
--------------------------------------------------------------------
- 权限：
  * android.permission.FOREGROUND_SERVICE
  * android.permission.FOREGROUND_SERVICE_SPECIAL_USE
  * android.permission.POST_NOTIFICATIONS
  * android.permission.INTERNET
  * android.permission.RECEIVE_BOOT_COMPLETED
  * android.permission.VIBRATE
  * 合并 Shizuku Provider 自带的 moe.shizuku.manager.permission.API_V23
- application 属性：
  * usesCleartextTraffic=true（允许 127.0.0.1 明文 HTTP）
  * allowBackup=false
  * hardwareAccelerated=false
- 组件：
  * MainActivity：exported=true，MAIN / LAUNCHER；
  * BridgeService：exported=false，foregroundServiceType=specialUse，
    stopWithTask=false，并声明 PROPERTY_SPECIAL_USE_FGS_SUBTYPE；
  * BootReceiver：exported=true，监听 BOOT_COMPLETED；
  * ShizukuProvider：authorities=${applicationId}.shizuku，
    exported=true，permission=INTERACT_ACROSS_USERS_FULL，
    multiprocess=false。
- FCL 插件识别（原生库插件身份）：
  * 在 `<application>` 下声明 5 个 meta-data：
    FCLNativePlugin=true、des、environment（空串）、
    minMCVer（空串）、maxMCVer（空串）；
  * FCL 通过 queryIntentActivities(ACTION_MAIN, GET_META_DATA)
    扫描非系统应用，并按 FCLNativePlugin 将本应用列为“原生库插件”；
  * 不修改包名、applicationId、组件或 Kotlin 代码；
  * FCL 的插件开关只维护自身 disabledPlugins 禁用名单，
    不会 setComponentEnabledSetting、force-stop 或停止 BridgeService；
  * 本应用没有原生库，environment 为空，因此 Pojav 启动链路
    仅会追加一个空的 nativeLibraryDir，不注入环境变量。
- 未声明 WAKE_LOCK 权限。
- ProGuard/R8 keep 规则：
  * 保留 SourceFile / LineNumberTable；
  * 保留 org.nanohttpd.**、moe.shizuku.** 等规范要求规则；
  * 实际保留 fi.iki.elonen.NanoHTTPD 及其内部类；
  * 实际保留 rikka.shizuku.Shizuku（含内部类）、ShizukuRemoteProcess、
    ShizukuProvider（含内部类），确保反射调用 newProcess 不被裁剪或改名。
- Release 构建启用 R8 代码压缩与资源压缩，APK 体积约 100KB。

--------------------------------------------------------------------
十一、主要文件与职责
--------------------------------------------------------------------
根目录：
- settings.gradle.kts          项目名与仓库、模块声明
- build.gradle.kts             AGP 8.7.3 与 Kotlin 2.0.21 插件版本
- gradle.properties            JVM 内存、AndroidX、R 类非传递配置
- gradlew / gradlew.bat        Gradle Wrapper 启动脚本
- gradle/wrapper/*             Gradle 8.9 Wrapper 配置与 jar
- .gitignore                   构建产物与 IDE 配置忽略规则
- app/build.gradle.kts         模块配置（包名、SDK、签名外构建类型、依赖）
- app/proguard-rules.pro       R8 / ProGuard keep 规则

app/src/main/：
- AndroidManifest.xml          权限、Activity、Service、Receiver、Provider
- java/com/hongzhong/shizukubridge/：
  * MainActivity.kt            界面交互、状态刷新、Token 显示/复制、权限申请
  * BridgeService.kt           前台服务生命周期、端口回退、空闲退出、清理
  * BridgeHttpServer.kt        NanoHTTPD 子类、路由、鉴权、限流、JSON 响应
  * CapabilityExecutor.kt      notify/vibrate/tts/clipboard/shizuku_exec 实现
  * Capability.kt              能力枚举、默认值与 SharedPreferences 开关
  * ShizukuHelper.kt           Shizuku 四态检测、权限监听、Binder 死亡监听、命令执行
  * SecurityGuard.kt           命令长度与危险命令正则黑名单
  * TokenManager.kt            SecureRandom Token 生成、600 权限保存与常量时间校验
  * RateLimiter.kt             按 URI 的 120 次/分钟滑动窗口限流
  * LogBuffer.kt               内存中 20 条请求日志环形缓冲
  * NotificationHelper.kt      通知通道、前台通知、普通通知与剪贴板降级通知
  * BootReceiver.kt            开机提示“桥接未运行”，不启动服务
- res/layout/activity_main.xml 主界面：状态卡片、控制按钮、能力列表、日志区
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
- 应用包名为 com.hongzhong.shizukubridge，APK 内 Manifest 与代码包一致；
- ShizukuProvider authority 为 com.hongzhong.shizukubridge.shizuku；
- 界面唤醒命令与 Service Action 使用 com.hongzhong.shizukubridge 前缀；
- Debug 与 Release 构建通过，Release 开启 R8 与资源压缩；
- 首次打开界面生成 token.txt（600）与动态端口 port.txt（600）；
- /api/hello 无需 token，返回 version、小写 Shizuku 四态与已开启能力；
- 未带 token 或 token 错误返回 401 unauthorized；
- 默认能力 notify/vibrate 可用，tts/clipboard/shizuku_exec 关闭返回
  403 capability_disabled；
- 同一 URI 每分钟第 121 次请求返回 429 rate_limited；
- 危险命令命中黑名单返回 403 dangerous_command，超长返回 400，
  执行超过 10 秒返回 504 command_timeout；
- Android 13+ 剪贴板不可直接写入时降级通知并返回 degraded=notification；
- 空闲超过 45 秒服务自动停止并移除前台通知；
- /api/shutdown 返回 bye=true 后服务停止、端口关闭；
- BOOT_COMPLETED 只发提示通知，不启动 BridgeService。
- FCL 设置→插件管理可看到 ShizukuBridge，类型显示为原生库插件，
  开关可切换；关闭后桥后台服务仍按原有逻辑独立运行。
