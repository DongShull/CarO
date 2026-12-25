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

// 协议宿主插槽：-Pcaro.protocols（默认 hicar）；空时彻底不编入任何 HiCar 模块，底座走无协议 fallback 薄壳。
val enabledProtocolNames: List<String> = (
    providers.gradleProperty("caro.protocols").orNull
        ?: providers.environmentVariable("CARO_PROTOCOLS").orNull
        ?: "hicar"
    )
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    .orEmpty()

// 协议核心：纯 Kotlin/JVM，不依赖安卓，可在电脑上直接跑测试。按协议分层拆模块。
// 多协议投屏扩展契约层：纯 JVM，零 HiCar 依赖；外部扩展模块只依赖本模块与 :platform，支持随时切割。
include(":base:contract:projection-api")
// 宿主 UI/服务入口契约层：Compose 入口与服务事件接口，底座只摆位置、不认协议。
include(":base:contract:host-ui")
// 车型插槽契约：纯 JVM，零安卓依赖、零协议依赖；通用底座与 vehicles/<车型> 之间唯一的编译期接口。
include(":base:contract:vehicle")
// 原生安卓兜底车型（无车型适配命中时使用）；真实车型适配放在 vehicles/<车型>。
include(":vehicles:generic")
// 可选车型适配插槽：通过 -Pcaro.vehicle=foo,bar 或环境变量 CARO_VEHICLE 按需编入。
// 不传参数时编入 vehicles/<名称>/default-vehicle.flag 标记的默认车型（保持既有默认行为）；
// 传 generic 时只编入通用兜底，不编入任何真车型；新车型按 vehicles/<名称> 目录提供，底座源码不点名任何车型。
val requestedVehicleNames: List<String> = (
    providers.gradleProperty("caro.vehicle").orNull
        ?: providers.environmentVariable("CARO_VEHICLE").orNull
    )
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    .orEmpty()
val defaultVehicleNames: List<String> = rootDir.resolve("vehicles").listFiles()
    ?.filter { it.isDirectory && File(it, "default-vehicle.flag").isFile && it.name != "generic" }
    ?.map { it.name }
    ?.sorted()
    .orEmpty()
val enabledVehicleNames: List<String> = if (requestedVehicleNames.isEmpty()) defaultVehicleNames else requestedVehicleNames
for (vehicleName in enabledVehicleNames) {
    require(Regex("^[a-z][a-z0-9_-]*$").matches(vehicleName)) {
        "车型适配模块名称非法：$vehicleName（仅允许小写字母、数字、下划线与短横线）"
    }
    if (vehicleName == "generic") continue
    val vehicleDir = rootDir.resolve("vehicles/$vehicleName")
    require(vehicleDir.resolve("build.gradle.kts").isFile || vehicleDir.resolve("build.gradle").isFile) {
        "找不到启用的车型适配模块：vehicles/$vehicleName（未发现 build.gradle.kts）"
    }
    include(":vehicles:$vehicleName")
}
if (enabledProtocolNames.contains("hicar")) {
    include(":protocols:hicar:common")
    include(":protocols:hicar:nearby")
    include(":protocols:hicar:auth")
    include(":protocols:hicar:dmsdp")
    include(":protocols:hicar:hisight")
    // 会话编排：把上面几层串成一次完整连接，并提供基于 java.net 的阻塞 I/O 执行器（纯 JVM）。
    include(":protocols:hicar:session")
    // HiCar 安卓适配层（融合桌面/镜像/能力注册表等），org.caro.receiver.hicar 包落点。
    include(":protocols:hicar:android")
}
if (enabledProtocolNames.contains("hicar")) {
    include(":protocols:hicar:host")
}

// 安卓适配层（USB、网络、解码、蓝牙、WiFi）。
include(":base:platform")

// 可选协议扩展插槽：通过 -Pcaro.extensions=foo,bar 或环境变量 CARO_EXTENSIONS 按需编入。
// 默认留空（仅华为 HiCar 核心）；清空参数或删除 extensions/<名称> 目录即可彻底切割，不残留任何构建依赖。
val enabledExtensionNames: List<String> = (
    providers.gradleProperty("caro.extensions").orNull
        ?: providers.environmentVariable("CARO_EXTENSIONS").orNull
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
    val extDir = rootDir.resolve("protocols/$extName")
    require(extDir.resolve("build.gradle.kts").isFile || extDir.resolve("build.gradle").isFile) {
        "找不到启用的扩展模块：protocols/$extName（未发现 build.gradle.kts）"
    }
    include(":protocols:$extName")
}

// 应用本体。
include(":base:app")

// 开发工具：在电脑的 JVM 上直接连真手机跑完整会话（不打进安装包）。
include(":base:tools:desktop")
// 真机实测用的小工具，不进应用本体。
include(":base:tools:btprobe")
