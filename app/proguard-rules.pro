-keepattributes SourceFile,LineNumberTable

# 规范要求的 Shizuku keep 规则
-keep class moe.shizuku.** { *; }

# 官方坐标 dev.rikka.shizuku 的包名是 rikka.shizuku，
# Shizuku.newProcess 通过反射调用，必须保留类名与方法名。
-keep class rikka.shizuku.Shizuku { *; }
-keep class rikka.shizuku.Shizuku$* { *; }
-keep class rikka.shizuku.ShizukuRemoteProcess { *; }
-keep class rikka.shizuku.ShizukuProvider { *; }
-keep class rikka.shizuku.ShizukuProvider$* { *; }

# Dhizuku API：AIDL 与权限请求回调跨进程传输，保留接口、实现类与 RequestPermissionListener。
-keep class com.rosan.dhizuku.** { *; }

# Dhizuku 后台保活 UserService：Dhizuku 在自身进程按类名反射实例化，
# 需保留类名、(Context) 构造器、Binder 协议与协议常量。
-keep class com.hongzhong.shizukubridge.DhizukuKeepAliveProtocol { *; }
-keep class com.hongzhong.shizukubridge.DhizukuKeepAliveUserService { *; }
-keep class com.hongzhong.shizukubridge.DhizukuKeepAliveUserService$* { *; }
# Dhizuku 内部 ActivityThread 仅用于无参 init()，本项目使用 init(context)。
-dontwarn android.app.ActivityThread
-dontwarn androidx.annotation.**
