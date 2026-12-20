-keepattributes SourceFile,LineNumberTable

# 规范要求的 Shizuku / NanoHTTPD keep 规则
-keep class org.nanohttpd.** { *; }
-keep class moe.shizuku.** { *; }
-keepclassmembers class * extends org.nanohttpd.protocols.http.IHTTPSession

# org.nanohttpd:nanohttpd:2.3.1 的实际包名是 fi.iki.elonen，
# 保留实际使用且包含大量内部类/反射状态处理的 NanoHTTPD 及其内部类。
-keep class fi.iki.elonen.NanoHTTPD { *; }
-keep class fi.iki.elonen.NanoHTTPD$* { *; }

# 官方坐标 dev.rikka.shizuku 的包名是 rikka.shizuku，
# Shizuku.newProcess 通过反射调用，必须保留类名与方法名。
-keep class rikka.shizuku.Shizuku { *; }
-keep class rikka.shizuku.Shizuku$* { *; }
-keep class rikka.shizuku.ShizukuRemoteProcess { *; }
-keep class rikka.shizuku.ShizukuProvider { *; }
-keep class rikka.shizuku.ShizukuProvider$* { *; }
