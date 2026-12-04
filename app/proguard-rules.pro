# 保留可读类名与行号：开源应用无需混淆符号，既完整启用 R8 无用代码裁剪（BouncyCastle / ZXing / Material3）
# 与字节码内联优化，又保证车机导出的诊断日志和异常类名清晰可读。
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# 经车机本机网络 ADB（app_process）从命令行直接按类名反射启动的两个入口类，R8 静态可达性分析不到，必须保留。
-keep class io.github.gcbond.openhc.wifi.HotspotSwitchMain {
    public static void main(java.lang.String[]);
}
-keep class io.github.gcbond.openhc.wifi.ScanSwitchMain {
    public static void main(java.lang.String[]);
}

# BouncyCastle 仅用到轻量级 RFC7748/RFC8032 纯数学类，忽略其可选 JCA/LDAP/OSGi 引用告警。
-dontwarn org.bouncycastle.**

# 保留通过 ServiceLoader 与热更 Dex 动态发现的可拔插投屏协议扩展实现类及其无参构造。
-keep class * implements io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider {
    public <init>();
}

# 保留宿主暴露给外部热更 .hcp Dex 模块调用的稳定接口契约与平台适配层，防止 R8 裁剪或内联导致运行时 NoSuchMethodError。
-keep class io.github.gcbond.openhc.projection.api.** { *; }
-keep class io.github.gcbond.openhc.platform.** { *; }
-keep class io.github.gcbond.openhc.core.common.** { *; }
-keep class io.github.gcbond.openhc.core.hotpatch.** { *; }

# 保留 ZXing 二维码编码核心类与枚举，防止 R8 裁剪导致扫码连接或扫码取日志生成二维码异常。
-keep class com.google.zxing.qrcode.** { *; }
-keepclassmembers enum com.google.zxing.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
