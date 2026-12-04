# CarO 界面热更包（ui-v<ver>.hcp）R8 裁剪规则：
# 完整裁剪未用到的 Material3 巨型组件与 ZXing 解码器，仅保留 CarO 实际用到的 Compose UI 与 QR 编码器，
# 同时保留可读类名与行号便于车机诊断日志定位问题。
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn **

# 保留界面热更包反射入口类与无参构造。
-keep class io.github.gcbond.openhc.patch.ui.CarOUiPatchEntry {
    public <init>();
    public *;
}

# 保留 ZXing 二维码编码核心类与枚举（供无线配对二维码与扫码取日志使用）。
-keep class com.google.zxing.qrcode.** { *; }
-keepclassmembers enum com.google.zxing.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 保留 Compose 反射访问的内部字段与状态恢复辅助类。
-keepclassmembers class androidx.compose.runtime.** {
    <fields>;
}
-keepclassmembers class androidx.compose.ui.platform.** {
    <fields>;
}
-keepclassmembers class * extends androidx.compose.ui.node.ModifierNodeElement {
    *;
}
