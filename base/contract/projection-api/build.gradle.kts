// 多协议投屏扩展契约层：纯 Kotlin/JVM，不依赖安卓与华为 HiCar 协议，可直接在电脑 JVM 上单测。
// 华为核心与未来任何可选扩展协议（放进 extensions/<名称>）均只通过本模块与宿主解耦交互，支持随时整包切割。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}
