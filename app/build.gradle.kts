import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 发布签名：密钥不进仓库。环境变量 OPENHC_SIGNING 或 local.properties 里的 openhc.signing 指向一份配置文件
// （storeFile、storePassword、keyAlias、keyPassword）；都没有时正式包不签名，调试包照常用调试密钥。
val signingProperties: Properties? = (
    providers.environmentVariable("OPENHC_SIGNING").orNull
        ?: localProperties.getProperty("openhc.signing")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

// 连接参数（openhc-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 OPENHC_IDENTITY_DIR 优先，其次 local.properties 的 openhc.identity.dir；都没有就不打包，装上后首页提示缺少。
val identityFileName = "openhc-identity.json"
val identityDir: File? = (
    providers.environmentVariable("OPENHC_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("openhc.identity.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

val overrideVersionName: String? = providers.gradleProperty("openhc.versionName").orNull?.takeIf { it.isNotBlank() }
val overrideVersionCode: Int? = providers.gradleProperty("openhc.versionCode").orNull?.toIntOrNull()

// 是否将设置页「诊断」下方的「开源致谢」页面打进安装包：
// 可由 GitHub Actions 参数（-Popenhc.includeCredits=true/false）或环境变量 OPENHC_INCLUDE_CREDITS 控制，默认 true。
// 设为 false 时通过 Gradle sourceSet 彻底剔除源码与字符串资源，包内不包含该页面。
val includeCreditsPage: Boolean = (
    providers.gradleProperty("openhc.includeCredits").orNull
        ?: providers.environmentVariable("OPENHC_INCLUDE_CREDITS").orNull
    )
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.equals("true", ignoreCase = true)
    ?: true

// 是否包含应用内热更新补丁检测能力：设为 false 时变身纯离线版（不发联网检查）。
val includeUpdater: Boolean = (
    providers.gradleProperty("openhc.includeUpdater").orNull
        ?: providers.environmentVariable("OPENHC_INCLUDE_UPDATER").orNull
    )
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.equals("true", ignoreCase = true)
    ?: true

// Beta 共存测试包开关：设为 true 时包名追加 `.beta`、桌面名显示「OpenHC Beta」，可与车机稳定版同时安装互不覆盖。
val betaCoexist: Boolean = (
    providers.gradleProperty("openhc.betaCoexist").orNull
        ?: providers.environmentVariable("OPENHC_BETA_COEXIST").orNull
    )
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.equals("true", ignoreCase = true)
    ?: false

// 更新通道动态参数（代理站失效或换镜像仓库时，无需改代码，在 GitHub Actions 网页/Variables 改配置重打即可）。
val updateRepo: String = (
    providers.gradleProperty("openhc.updateRepo").orNull
        ?: providers.environmentVariable("OPENHC_UPDATE_REPO").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "DongShull/CarO"

val updateProxyOrigin: String = (
    providers.gradleProperty("openhc.updateProxyOrigin").orNull
        ?: providers.environmentVariable("OPENHC_UPDATE_PROXY_ORIGIN").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "https://ghfast.top"

val giteeMirrorOwner: String = (
    providers.gradleProperty("openhc.giteeOwner").orNull
        ?: providers.environmentVariable("GITEE_OWNER").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "DongShul"

val giteeMirrorRepo: String = (
    providers.gradleProperty("openhc.giteeRepo").orNull
        ?: providers.environmentVariable("GITEE_REPO").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "openhc-releases"

// 可选：扫码取日志手机页内置的在线反馈收集表（飞书多维表格表单 / WPS 表单 / 腾讯文档收集表，仅支持 https://）。
// 可由 GitHub Actions 参数（-Popenhc.feedbackFormUrl=...）或仓库 Variable OPENHC_FEEDBACK_FORM_URL 动态注入；留空时不显示该入口。
val feedbackFormUrl: String = (
    providers.gradleProperty("openhc.feedbackFormUrl").orNull
        ?: providers.environmentVariable("OPENHC_FEEDBACK_FORM_URL").orNull
    )?.trim().orEmpty()

val feedbackFormLabel: String = (
    providers.gradleProperty("openhc.feedbackFormLabel").orNull
        ?: providers.environmentVariable("OPENHC_FEEDBACK_FORM_LABEL").orNull
    )?.trim().orEmpty()

// 可拔插协议扩展列表（与 settings.gradle.kts 保持一致）：留空时仅编译纯净华为 HiCar 核心。
val enabledExtensions: List<String> = (
    providers.gradleProperty("openhc.extensions").orNull
        ?: providers.environmentVariable("OPENHC_EXTENSIONS").orNull
    )
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    .orEmpty()

// CarPlay 扩展可选离线 MFi 认证目录（不进仓库）：无论是否静态打入 carplay 模块，只要配置了目录就仅把 2 KB 认证资产放进壳，
// 供按需下载 carplay-v*.hcp 热更补丁后即刻完成离线 MFi 鉴权。
val carplayAuthDir: File? = (
    providers.environmentVariable("OPENHC_CARPLAY_AUTH_DIR").orNull
        ?: localProperties.getProperty("openhc.carplay.auth.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val topEntries = dir.listFiles()?.map { it.name }?.sorted()
        require(topEntries == listOf("offline-mfi")) {
            "CarPlay 认证目录 $dir 顶层必须只有 offline-mfi 目录（实际：$topEntries）"
        }
        val mfiDir = dir.resolve("offline-mfi")
        val files = mfiDir.listFiles()?.map { it.name }?.sorted().orEmpty()
        require(files == listOf("certificate.p7b", "identity.pk8")) {
            "offline-mfi 目录必须只包含 certificate.p7b 与 identity.pk8（实际：$files）"
        }
        for (name in files) {
            require(mfiDir.resolve(name).let { it.isFile && it.length() > 0L }) {
                "CarPlay 认证文件为空或不可读：$name"
            }
        }
    }

// 可选：热更补丁信任的 Ed25519 公钥环（格式：`keyId:base64;keyId2:base64`）与加密密钥片段。
// 私钥绝不进仓库（仅存放于 GitHub Actions Secrets）；公钥由构建阶段动态注入 BuildConfig。
val hotpatchPubkeys: String = (
    providers.gradleProperty("openhc.hotpatchPubkeys").orNull
        ?: providers.environmentVariable("HOTPATCH_PUBKEYS").orNull
        ?: localProperties.getProperty("openhc.hotpatch.pubkeys")
    )?.trim().orEmpty()

val hotpatchAesSecret: String = (
    providers.gradleProperty("openhc.hotpatchAesSecret").orNull
        ?: providers.environmentVariable("HOTPATCH_AES_SECRET").orNull
        ?: localProperties.getProperty("openhc.hotpatch.aesSecret")
    )?.trim().orEmpty()

val buildFeaturesSummary: String = listOf(
    "应用内更新=${if (includeUpdater) "开" else "关(纯离线)"}",
    "开源致谢=${if (includeCreditsPage) "开" else "关"}",
    "Beta共存=${if (betaCoexist) "开" else "关"}",
    "反馈收集表=${if (feedbackFormUrl.isNotEmpty()) "已配" else "未配"}",
    "热更公钥=${if (hotpatchPubkeys.isNotEmpty()) "已配" else "未配"}",
    "扩展协议=${if (enabledExtensions.isEmpty()) "全模块按需热更(零内嵌)" else enabledExtensions.joinToString(",")}",
).joinToString(" · ")

fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "")

android {
    namespace = "io.github.gcbond.openhc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.gcbond.openhc"
        if (betaCoexist) {
            applicationIdSuffix = ".beta"
        }
        manifestPlaceholders["appLabel"] = if (betaCoexist) "CarO Beta" else "@string/app_name"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // 版本号规则：X.Y.Z = 大版本.正式版.测试预发布版（Z=0 为正式版，Z>=1 为测试预发布版）。
        // versionCode = 大版本 × 10000 + 正式版 × 100 + 测试预发布版。
        versionCode = overrideVersionCode ?: 300
        versionName = overrideVersionName ?: "0.3.0"
        buildConfigField("boolean", "INCLUDE_UPDATER", includeUpdater.toString())
        buildConfigField("boolean", "INCLUDE_CREDITS", includeCreditsPage.toString())
        buildConfigField("boolean", "BETA_COEXIST", betaCoexist.toString())
        buildConfigField("String", "UPDATE_REPO", "\"${escapeBuildConfigString(updateRepo)}\"")
        buildConfigField("String", "UPDATE_PROXY_ORIGIN", "\"${escapeBuildConfigString(updateProxyOrigin)}\"")
        buildConfigField("String", "GITEE_MIRROR_OWNER", "\"${escapeBuildConfigString(giteeMirrorOwner)}\"")
        buildConfigField("String", "GITEE_MIRROR_REPO", "\"${escapeBuildConfigString(giteeMirrorRepo)}\"")
        buildConfigField("String", "FEEDBACK_FORM_URL", "\"${escapeBuildConfigString(feedbackFormUrl)}\"")
        buildConfigField("String", "FEEDBACK_FORM_LABEL", "\"${escapeBuildConfigString(feedbackFormLabel)}\"")
        buildConfigField("String", "ENABLED_EXTENSIONS", "\"${escapeBuildConfigString(enabledExtensions.joinToString(","))}\"")
        buildConfigField("boolean", "CARPLAY_MFI_BUNDLED", (carplayAuthDir != null).toString())
        buildConfigField("String", "HOTPATCH_PUBKEYS", "\"${escapeBuildConfigString(hotpatchPubkeys)}\"")
        buildConfigField("String", "HOTPATCH_AES_SECRET", "\"${escapeBuildConfigString(hotpatchAesSecret)}\"")
        buildConfigField("String", "BUILD_FEATURES", "\"${escapeBuildConfigString(buildFeaturesSummary)}\"")
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
            carplayAuthDir?.let { assets.srcDir(it) }
        }
    }

    signingConfigs {
        signingProperties?.let { props ->
            create("release") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = false
        buildConfig = true
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    androidResources {
        // 仅保留中英文资源（本应用界面为中文，裁剪 AndroidX 附带的 70+ 种车机无用语言字符串表）。
        localeFilters += listOf("zh", "zh-rCN", "zh-rHK", "zh-rTW", "en", "en-rAU", "en-rCA", "en-rGB", "en-rIN")
    }

    packaging {
        resources {
            // 剔除 BouncyCastle 未使用的后量子查表资源（约 1.2 MB 压缩体积）及无用编译期元数据，保留全架构原生库与协程 SPI。
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/**/OSGI-INF/MANIFEST.MF",
                "org/bouncycastle/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "kotlin/*.kotlin_builtins",
                "kotlin/**/*.kotlin_builtins",
                "META-INF/*.version",
                "META-INF/androidx/**",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "META-INF/version-control-info.textproto",
            )
        }
    }
}

dependencies {
    // 超轻主壳只依赖共享契约/设置/诊断/硬件适配与热更内核：
    // 零 HiCar 协议代码、零 CarPlay 代码、零 ZXing、零 Compose UI 源码（均通过独立 .hcp 按需热更加载）。
    implementation(project(":core:host-api"))
    for (extName in enabledExtensions) {
        implementation(project(":extensions:$extName"))
    }
    // 仅在资源合并期引入 Compose 的 R$id / R$string 与 37KB graphics-path 原生库供 ui.hcp 运行时挂载；
    // 主壳自身无任何 Compose 界面代码，R8 会将全部 Compose 字节码彻底裁剪出主壳 classes.dex！
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
