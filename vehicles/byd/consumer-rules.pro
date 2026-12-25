# 经车机本机网络 ADB（app_process）按类名反射启动的比亚迪入口类；全类名与包名保持历史契约不变。
-keep class org.caro.receiver.byd.BydCallPopupTool {
    public static void main(java.lang.String[]);
}
-keep class org.caro.receiver.byd.BydClusterSongMain {
    public static void main(java.lang.String[]);
}
-keep class org.caro.receiver.byd.BydGearProbeMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.hud.BydClusterSongTool {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.network.WifiScanPauseMain {
    public static void main(java.lang.String[]);
}
-keep class com.shilapi.xcertplay.telecom.PhoneAudioConnectionService { *; }
