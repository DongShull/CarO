// 热更补丁打包、Ed25519 签名、二进制差分与离线校验 CLI 工具（仅开发机与 CI 使用，不进入 APK）。
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass.set("io.github.gcbond.openhc.tools.hotpatch.HotPatchCliMainKt")
}

dependencies {
    implementation(project(":core:hotpatch"))
}
