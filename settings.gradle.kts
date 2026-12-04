pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "CarO"

// 协议核心：纯 Kotlin/JVM，不依赖安卓，可在电脑上直接跑测试。按协议分层拆模块。
include(":core:common")
// 多协议投屏扩展契约层：纯 JVM，零 HiCar 依赖；外部扩展模块只依赖本模块与 :platform，支持随时切割。
include(":core:projection-api")
// 车机模块化热更内核：纯 JVM（API 23 兼容），涵盖 Ed25519 验签、AES-256-GCM 解密、A/B 双槽、看门狗、灰度与差分合并。
include(":core:hotpatch")
include(":core:nearby")
include(":core:auth")
include(":core:dmsdp")
include(":core:hisight")
// 会话编排：把上面几层串成一次完整连接，并提供基于 java.net 的阻塞 I/O 执行器（纯 JVM）。
include(":core:session")

// 安卓适配层（USB、网络、解码、蓝牙、WiFi，已与具体协议彻底解耦）。
include(":platform")
// 宿主共享契约、设置、诊断与公共资源层（供超轻主壳 :app 与独立热更补丁 :patches:ui / :patches:hicar 共享）。
include(":core:host-api")

// 可选协议扩展插槽：通过 -Popenhc.extensions=foo,bar 或环境变量 OPENHC_EXTENSIONS 按需编入。
// 默认留空（超轻主壳零内嵌协议，所有协议均走独立 .hcp 按需热更下载）；删除 extensions/<名称> 目录即可彻底切割。
val enabledExtensionNames: List<String> = (
    providers.gradleProperty("openhc.extensions").orNull
        ?: providers.environmentVariable("OPENHC_EXTENSIONS").orNull
    )
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    .orEmpty()

for (extName in enabledExtensionNames) {
    require(Regex("^[a-z][a-z0-9_-]*$").matches(extName)) {
        "扩展模块名称非法：$extName（仅允许小写字母、数字、下划线与短横线）"
    }
    val extDir = rootDir.resolve("extensions/$extName")
    require(extDir.resolve("build.gradle.kts").isFile || extDir.resolve("build.gradle").isFile) {
        "找不到启用的扩展模块：extensions/$extName（未发现 build.gradle.kts）"
    }
    include(":extensions:$extName")
}

// 独立热更补丁模块（绝不打入主壳 APK，专供 CI 编译为 ui-v<ver>.hcp / hicar-v<ver>.hcp 独立热更补丁包）。
include(":patches:hicar")
include(":patches:ui")

// 应用本体。
include(":app")

// 开发工具：在电脑的 JVM 上直接连真手机跑完整会话（不打进安装包）。
include(":tools:desktop")
// 真机实测用的小工具，不进应用本体。
include(":tools:btprobe")
// 热更补丁打包、签名、差分与离线校验 CLI 工具（不进应用本体，供开发机与 CI 调用）。
include(":tools:hotpatch-cli")
