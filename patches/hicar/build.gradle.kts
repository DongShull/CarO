// 华为 HiCar 独立热更补丁入口模块（纯 JVM，API 23 兼容）：
// 不编入主壳 APK，专供 CI 与 :core:{nearby,auth,dmsdp,hisight,session} 一并打包为 hicar-v<ver>.hcp 独立热更补丁。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}

dependencies {
    compileOnly(project(":core:projection-api"))
    implementation(project(":core:nearby"))
    implementation(project(":core:auth"))
    implementation(project(":core:dmsdp"))
    implementation(project(":core:hisight"))
    implementation(project(":core:session"))
}
