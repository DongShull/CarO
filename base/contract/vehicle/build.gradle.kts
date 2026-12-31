// 车型插槽契约（纯 Kotlin/JVM）：通用底座与各车型适配（vehicles/<车型>）之间唯一的编译期接口。
// 不依赖安卓、不依赖任何协议模块，可直接在电脑 JVM 上单测；与 :core:projection-api（协议契约）并列，互不引用。
// 通用配置（Java 11 字节码、JUnit、安卓 API 23 签名检查）见根目录 build.gradle.kts。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}
