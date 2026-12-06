# 仅在编入 :extensions:carplay 时生效的 R8 规则；切割本模块后自动失效。
# JmDNS 依赖 slf4j-api，安卓车机无需绑定第三方日志后端，忽略未绑定的静态日志器告警。
-dontwarn org.slf4j.**
-dontwarn javax.jmdns.**

-keep class javax.jmdns.** { *; }
-keep class org.slf4j.** { *; }
-keep class org.concentus.** { *; }
-keep class com.shilapi.xcertplay.network.CarPlayVpnService { *; }
-keep class com.shilapi.xcertplay.telecom.PhoneAudioConnectionService { *; }
# 经本机网络 ADB（app_process）执行的命令行入口（Release R8 必须全部保留 main 方法）。
-keep class com.shilapi.xcertplay.hud.BydClusterSongTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.network.WifiScanPauseMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.transport.IphoneUsbGrantTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.network.CarHotspotStartMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.network.HotspotJoinRepairMain {
    public static void main(java.lang.String[]);
}
