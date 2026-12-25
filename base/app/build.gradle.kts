import com.android.build.api.artifact.SingleArtifact
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import java.security.MessageDigest
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 发布签名：密钥不进仓库。环境变量 CARO_SIGNING 或 local.properties 里的 caro.signing 指向一份配置文件
// （storeFile、storePassword、keyAlias、keyPassword）；都没有时正式包不签名，调试包照常用调试密钥。
val signingProperties: Properties? = (
    providers.environmentVariable("CARO_SIGNING").orNull
        ?: localProperties.getProperty("caro.signing")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

val overrideVersionName: String? = providers.gradleProperty("caro.versionName").orNull?.takeIf { it.isNotBlank() }
val overrideVersionCode: Int? = providers.gradleProperty("caro.versionCode").orNull?.toIntOrNull()

// 是否将设置页「诊断」下方的「开源致谢」页面打进安装包：
// 可由 GitHub Actions 参数（-Pcaro.includeCredits=true/false）或环境变量 CARO_INCLUDE_CREDITS 控制，默认 true。
// 设为 false 时通过 Gradle sourceSet 彻底剔除源码与字符串资源，包内不包含该页面。
val includeCreditsPage: Boolean = (
    providers.gradleProperty("caro.includeCredits").orNull
        ?: providers.environmentVariable("CARO_INCLUDE_CREDITS").orNull
    )
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.equals("true", ignoreCase = true)
    ?: true

// 是否包含应用内检查更新与在线升级能力：设为 false 时变身纯离线版（不发联网检查、自动移除 REQUEST_INSTALL_PACKAGES 权限）。
val sourceBranch = providers.exec {
    workingDir(rootProject.projectDir)
    commandLine("git", "branch", "--show-current")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim()
val branchChannel = if (sourceBranch == "main") "stable" else "test"
val updateChannel = providers.gradleProperty("caro.channel")
    .orElse(providers.environmentVariable("CARO_CHANNEL")).getOrElse(branchChannel)
require(sourceBranch.isEmpty() || updateChannel == branchChannel) {
    "当前分支对应 $branchChannel，请核对构建渠道"
}
require(updateChannel in setOf("stable", "test")) { "caro.channel 必须为 stable 或 test" }

val includeUpdater: Boolean = (
    providers.gradleProperty("caro.includeUpdater").orNull
        ?: providers.environmentVariable("CARO_INCLUDE_UPDATER").orNull
    )
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.equals("true", ignoreCase = true)
    ?: true

// Beta 共存测试包开关：设为 true 时包名追加 `.beta`、桌面名显示「CarO Beta」，可与车机稳定版同时安装互不覆盖。
val betaCoexist: Boolean = (
    providers.gradleProperty("caro.betaCoexist").orNull
        ?: providers.environmentVariable("CARO_BETA_COEXIST").orNull
    )
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.equals("true", ignoreCase = true)
    ?: false

// 更新通道动态参数（仅走 Gitee 国内镜像仓库；换镜像仓库时无需改代码，在 CI 变量改配置重打即可）。
val giteeMirrorOwner: String = (
    providers.gradleProperty("caro.giteeOwner").orNull
        ?: providers.environmentVariable("GITEE_OWNER").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "Car_O"

val giteeMirrorRepo: String = (
    providers.gradleProperty("caro.giteeRepo").orNull
        ?: providers.environmentVariable("GITEE_REPO").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "CarO"

// 可拔插协议扩展列表（与 settings.gradle.kts 保持一致）：留空时仅编译纯净华为 HiCar 核心。
val enabledExtensions: List<String> = (
    providers.gradleProperty("caro.extensions").orNull
        ?: providers.environmentVariable("CARO_EXTENSIONS").orNull
    )
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    .orEmpty()

// 可选车型适配模块（与 settings.gradle.kts 保持一致）：默认编入带 default-vehicle.flag 标记的车型；
// 传 generic 时只编通用兜底。base/app 源码不直接引用任何车型实现类，车型经 ServiceLoader 契约发现；
// 设置页由车型 UI 插件动态贡献。
val requestedVehicleNames: List<String> = (
    providers.gradleProperty("caro.vehicle").orNull
        ?: providers.environmentVariable("CARO_VEHICLE").orNull
    )
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?.distinct()
    .orEmpty()
val defaultVehicleNames: List<String> = rootProject.file("vehicles").listFiles()
    ?.filter { it.isDirectory && it.resolve("default-vehicle.flag").isFile && it.name != "generic" }
    ?.map { it.name }
    ?.sorted()
    .orEmpty()
val enabledVehicles: List<String> =
    (if (requestedVehicleNames.isEmpty()) defaultVehicleNames else requestedVehicleNames).filter { it != "generic" }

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

val diagnosticsToken: String = (
    providers.gradleProperty("caro.reportToken").orNull
        ?: providers.environmentVariable("CARO_REPORT_TOKEN").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "b83aed53f1f4888549587eb4484a52ca"
val diagnosticsOwner = providers.gradleProperty("caro.reportOwner").orElse("Car_O").get()
val diagnosticsRepo = providers.gradleProperty("caro.reportRepo").orElse("caro-diagnostics").get()
val diagnosticsEnabled = providers.gradleProperty("caro.reportEnabled").orElse("true").get().toBoolean()

val buildFeaturesSummary: String = listOf(
    "应用内更新=${if (includeUpdater) "开" else "关(纯离线)"}",
    "开源致谢=${if (includeCreditsPage) "开" else "关"}",
    "Beta共存=${if (betaCoexist) "开" else "关"}",
    "扩展协议=${if (enabledExtensions.isEmpty()) "无(纯HiCar)" else enabledExtensions.joinToString(",")}",
).joinToString(" · ")

fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "")

// 只向 Release 输出一个经过内容校验的文件。禁止把本机配置目录设为 assets 源。
abstract class StageReleaseIdentity : DefaultTask() {
    @get:Input abstract val sourcePath: Property<String>
    @get:Input abstract val approvedDigest: Property<String>
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun stage() {
        val dir = output.get().asFile
        dir.deleteRecursively()
        val source = File(sourcePath.get())
        check(source.isFile && source.length() in 1L..65536L) {
            "缺少 CarO 身份，请配置 CARO_IDENTITY_FILE 或 caro.identity.file"
        }
        val data = source.readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        check(digest == approvedDigest.get()) { "身份未通过 CarO 0004051E 校验，禁止打包" }
        dir.mkdirs()
        dir.resolve("caro-identity.json").writeBytes(data)
    }
}

abstract class StripUpdaterManifestTask : DefaultTask() {
    @get:InputFile
    abstract val mergedManifest: RegularFileProperty

    @get:OutputFile
    abstract val updatedManifest: RegularFileProperty

    @TaskAction
    fun strip() {
        val text = mergedManifest.get().asFile.readText(Charsets.UTF_8)
        val updated = text
            .replace(Regex("""<uses-permission[^>]*android\.permission\.REQUEST_INSTALL_PACKAGES[^>]*/>\s*"""), "")
            .replace(Regex("""<receiver[^>]*ApkInstallReceiver[^>]*/>\s*"""), "")
            .replace(Regex("""<receiver[^>]*ApkInstallReceiver[\s\S]*?</receiver>\s*"""), "")
        updatedManifest.get().asFile.writeText(updated, Charsets.UTF_8)
    }
}

// 正式版、测试版共用安装 ID，渠道独立选择。
val installId = providers.gradleProperty("caro.applicationId").get().trim()
require(installId.matches(Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+"""))) {
    "请在 gradle.properties 设置 caro.applicationId"
}

android {
    namespace = "org.caro.receiver"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = installId
        if (betaCoexist) {
            applicationIdSuffix = ".beta"
        }
        manifestPlaceholders["appLabel"] = if (betaCoexist) "CarO Beta" else "@string/app_name"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // 两个渠道共用递增版本号，main 对应正式版，功能分支对应测试版。
        // versionCode = 大版本 × 1000000 + 正式版 × 1000 + 测试预发布版（0.3.100 → 3100，避免 3 位 Z 进位撞上 0.4.0）。
        versionCode = overrideVersionCode ?: 3100
        versionName = overrideVersionName ?: "0.3.100"
        buildConfigField("boolean", "REPORT_ENABLED", diagnosticsEnabled.toString())
        buildConfigField("String", "REPORT_TOKEN", "\"${escapeBuildConfigString(if (diagnosticsEnabled) diagnosticsToken else "")}\"")
        buildConfigField("String", "REPORT_OWNER", "\"${escapeBuildConfigString(diagnosticsOwner)}\"")
        buildConfigField("String", "REPORT_REPO", "\"${escapeBuildConfigString(diagnosticsRepo)}\"")
        buildConfigField("boolean", "TEST_CHANNEL", (updateChannel == "test").toString())
        buildConfigField("boolean", "INCLUDE_UPDATER", includeUpdater.toString())
        buildConfigField("boolean", "BETA_COEXIST", betaCoexist.toString())
        buildConfigField("String", "GITEE_MIRROR_OWNER", "\"${escapeBuildConfigString(giteeMirrorOwner)}\"")
        buildConfigField("String", "GITEE_MIRROR_REPO", "\"${escapeBuildConfigString(giteeMirrorRepo)}\"")
        buildConfigField("String", "ENABLED_EXTENSIONS", "\"${escapeBuildConfigString(enabledExtensions.joinToString(","))}\"")
        buildConfigField("boolean", "CARPLAY_MFI_BUNDLED", "false")
        buildConfigField("String", "BUILD_FEATURES", "\"${escapeBuildConfigString(buildFeaturesSummary)}\"")
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(if (updateChannel == "test") "src/channelTest/assets" else "src/channelStable/assets")
            if (includeCreditsPage) {
                kotlin.srcDir("src/creditsEnabled/kotlin")
                res.srcDir("src/creditsEnabled/res")
            } else {
                kotlin.srcDir("src/creditsDisabled/kotlin")
            }
            if (!enabledProtocolNames.contains("hicar")) {
                kotlin.srcDir("src/fallback/kotlin")
            }
        }
    }

    signingConfigs {
        signingProperties?.let { props ->
            create("release") {
                enableV1Signing = true
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "CarO测试"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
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
                "kotlin/**/*.kotlin_builtins",
                "META-INF/*.version",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "META-INF/version-control-info.textproto",
            )
        }
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        val source = providers.environmentVariable("CARO_IDENTITY_FILE")
            .orElse(localProperties.getProperty("caro.identity.file").orEmpty())
        val pin = rootProject.file("gradle.properties").inputStream().use {
            Properties().apply { load(it) }.getProperty("caro.identitySha256")
        }
        val fullMode = providers.gradleProperty("android.enableR8.fullMode")
        val optimizedResources = providers.gradleProperty("android.enableResourceOptimizations")
        val stage = tasks.register<StageReleaseIdentity>("stageReleaseIdentity") {
            sourcePath.set(source)
            approvedDigest.set(pin)
            outputs.upToDateWhen { false }
            doFirst {
                check(fullMode.orNull == "true" && optimizedResources.orNull == "true") {
                    "禁止关闭 R8 全模式或资源优化"
                }
            }
        }
        checkNotNull(variant.sources.assets).addGeneratedSourceDirectory(stage, StageReleaseIdentity::output)
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach { output ->
            output.versionCode.set(overrideVersionCode ?: 351)
            output.versionName.set(overrideVersionName ?: "0.3.51-debug")
        }
    }
}

if (!includeUpdater) {
    androidComponents.onVariants { variant ->
        val taskProvider = tasks.register<StripUpdaterManifestTask>(
            "stripUpdaterManifest${variant.name.replaceFirstChar { it.uppercase() }}",
        )
        variant.artifacts.use(taskProvider)
            .wiredWithFiles(
                StripUpdaterManifestTask::mergedManifest,
                StripUpdaterManifestTask::updatedManifest,
            )
            .toTransform(SingleArtifact.MERGED_MANIFEST)
    }
}

dependencies {
    implementation(project(":base:contract:projection-api"))
    implementation(project(":base:contract:host-ui"))
    // 车型插槽契约（纯 JVM）：底座只经它认车型，不直接引用任何车型模块的类。
    implementation(project(":base:contract:vehicle"))
    implementation(project(":vehicles:generic"))
    // 会话编排：把四个协议层串成一次有线连接，执行器用 java.net，安卓上直接用。
    implementation(project(":base:platform"))
    if (enabledProtocolNames.contains("hicar")) {
        runtimeOnly(project(":protocols:hicar:host"))
    }
    for (extName in enabledExtensions) {
        implementation(project(":protocols:$extName"))
    }
    for (vehicleName in enabledVehicles) {
        implementation(project(":vehicles:$vehicleName"))
    }
    // 连接状态用 StateFlow 交给界面。
    implementation(libs.kotlinx.coroutines.core)
    // 无线连接页显示配对二维码（Apache-2.0）。
    implementation(libs.zxing.core)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
