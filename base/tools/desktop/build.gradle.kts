// 桌面调试程序：在电脑的 JVM 上直接连真手机跑一次完整的有线会话，视频写成 H.264 文件。
// 只用于开发调试，不打进安装包。用法见 README.md。
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass.set("org.caro.receiver.tools.desktop.MainKt")
    applicationName = "caro-desktop"
}

val hicarEnabled: Boolean = (
    providers.gradleProperty("caro.protocols").orNull
        ?: providers.environmentVariable("CARO_PROTOCOLS").orNull
        ?: "hicar"
    )
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.contains("hicar") == true

dependencies {
    if (hicarEnabled) {
        implementation(project(":protocols:hicar:session"))
    }
}

if (!hicarEnabled) {
    // 空协议熔断时 HiCar 调试工具无协议核心可依赖：保留工程节点但不编入源码/测试。
    sourceSets {
        named("main") { kotlin.setSrcDirs(emptyList<String>()) }
        named("test") { kotlin.setSrcDirs(emptyList<String>()) }
    }
}

// `./gradlew :tools:desktop:run --args=…` 时，相对路径按仓库根目录解析。
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
    standardInput = System.`in`
}
