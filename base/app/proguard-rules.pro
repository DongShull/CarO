# 正式发布包启用最高强度 R8 全量混淆与优化，防止反编译拆包还原业务结构与参数名：
# - 取消 -dontobfuscate，剥离 SourceFile / LineNumberTable / 局部变量调试表；
# - 全量拍平包名到单包 o，允许跨包访问改写与激进重载，并套用易混淆字典（I/l/1/O/0/o）；
# - 剔除 Kotlin 编译器注入的 Intrinsics 参数名校验字符串，防止源码参数名残留在 DEX 字符串池。
-repackageclasses 'o'
-allowaccessmodification
-overloadaggressively
-mergeinterfacesaggressively
-renamesourcefileattribute ""
-obfuscationdictionary obfuscation-dict.txt
-classobfuscationdictionary obfuscation-dict.txt
-packageobfuscationdictionary obfuscation-dict.txt

-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkFieldIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNull(java.lang.Object, java.lang.String);
}

# 经车机本机网络 ADB（app_process）从命令行直接按类名反射启动的入口类，R8 静态可达性分析不到，必须保留。
-keep class org.caro.receiver.wifi.HotspotSwitchMain {
    public static void main(java.lang.String[]);
}
-keep class org.caro.receiver.wifi.ScanSwitchMain {
    public static void main(java.lang.String[]);
}
-keep class org.caro.receiver.byd.BydCallPopupTool {
    public static void main(java.lang.String[]);
}
-keep class org.caro.receiver.byd.BydClusterSongMain {
    public static void main(java.lang.String[]);
}

# BouncyCastle 仅用到轻量级 RFC7748/RFC8032 纯数学类，忽略其可选 JCA/LDAP/OSGi 引用告警。
-dontwarn org.bouncycastle.**

# 保留通过 ServiceLoader 动态发现的可拔插投屏协议扩展实现类及其无参构造。
-keep class * implements org.caro.receiver.projection.api.ProjectionExtensionProvider {
    public <init>();
}

# 保留通过 ServiceLoader 动态发现的车型适配 Provider 及其无参构造（vehicles/<车型> 模块）。
-keep class * implements org.caro.receiver.vehicle.api.VehicleProvider {
    public <init>();
}

# 保留 ZXing 二维码编码核心类与枚举，防止 R8 裁剪导致扫码连接生成二维码异常。
-keep,allowobfuscation,allowoptimization class com.google.zxing.qrcode.** { *; }
-keepclassmembers enum com.google.zxing.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 本机已授权 ADB 只读蓝牙查询入口。
-keep class org.caro.receiver.adb.DeviceAdbReadMain {
    public static void main(java.lang.String[]);
}

-keep class org.caro.receiver.byd.BydGearProbeMain {
    public static void main(java.lang.String[]);
}
