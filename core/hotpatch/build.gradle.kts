// 车机模块化热更内核：纯 Kotlin/JVM，通过 Android API 23 兼容检查，不依赖安卓框架，全部核心逻辑可在电脑 JVM 单测。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}

dependencies {
    api(project(":core:common"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.bouncycastle.prov)
    testImplementation(libs.junit)
}
