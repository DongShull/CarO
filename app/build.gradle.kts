import com.android.build.api.artifact.SingleArtifact
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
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

// 连接参数（caro-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 CARO_IDENTITY_DIR 优先，其次 local.properties 的 caro.identity.dir；都没有就不打包，装上后首页提示缺少。
val identityFileName = "caro-identity.json"
val identityDir: File? = (
    providers.environmentVariable("CARO_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("caro.identity.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

val overrideVersionName: String? = providers.gradleProperty("caro.versionName").orNull?.takeIf { it.isNotBlank() }
val overrideVersionCode: Int? = providers.gradleProperty("caro.versionCode").orNull?.toIntOrNull()
    ?: overrideVersionName?.let { ver ->
        val parts = ver.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size == 3) parts[0] * 10000 + parts[1] * 100 + parts[2] else null
    }
val allowDebugSignedRelease: Boolean = (
    providers.gradleProperty("caro.allowDebugSignedRelease").orNull
        ?: providers.environmentVariable("CI").orNull
    )?.equals("true", ignoreCase = true) == true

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

// 更新通道动态参数（代理站失效或换镜像仓库时，无需改代码，在 GitHub Actions 网页/Variables 改配置重打即可）。
val updateRepo: String = (
    providers.gradleProperty("caro.updateRepo").orNull
        ?: providers.environmentVariable("CARO_UPDATE_REPO").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "DongShull/CarO"

val updateProxyOrigin: String = (
    providers.gradleProperty("caro.updateProxyOrigin").orNull
        ?: providers.environmentVariable("CARO_UPDATE_PROXY_ORIGIN").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "https://ghfast.top"

val giteeMirrorOwner: String = (
    providers.gradleProperty("caro.giteeOwner").orNull
        ?: providers.environmentVariable("GITEE_OWNER").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "DongShul"

val giteeMirrorRepo: String = (
    providers.gradleProperty("caro.giteeRepo").orNull
        ?: providers.environmentVariable("GITEE_REPO").orNull
    )?.trim()?.takeIf { it.isNotEmpty() } ?: "openhc-releases"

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

// CarPlay 扩展可选外部认证资料目录（不进仓库）：仅当启用 carplay 扩展时读取，
// 环境变量 CARO_CARPLAY_AUTH_DIR 优先，其次 local.properties 的 caro.carplay.auth.dir。
// 目录内必须仅包含 offline-mfi/certificate.p7b 与 offline-mfi/identity.pk8。
val carplayAuthDir: File? = if ("carplay" in enabledExtensions) {
    (
        providers.environmentVariable("CARO_CARPLAY_AUTH_DIR").orNull
            ?: localProperties.getProperty("caro.carplay.auth.dir")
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
} else {
    null
}

val buildFeaturesSummary: String = listOf(
    "应用内更新=${if (includeUpdater) "开" else "关(纯离线)"}",
    "开源致谢=${if (includeCreditsPage) "开" else "关"}",
    "Beta共存=${if (betaCoexist) "开" else "关"}",
    "扩展协议=${if (enabledExtensions.isEmpty()) "无(纯HiCar)" else enabledExtensions.joinToString(",")}",
).joinToString(" · ")

fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "")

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

val diagnosticsToken = providers.environmentVariable("CARO_REPORT_TOKEN").orElse("").get().trim()
val diagnosticsOwner = providers.gradleProperty("caro.reportOwner").orElse("Car_O").get()
val diagnosticsRepo = providers.gradleProperty("caro.reportRepo").orElse("caro-diagnostics").get()
val diagnosticsEnabled = providers.gradleProperty("caro.reportEnabled").orElse("true").get().toBoolean()
require(listOf(diagnosticsOwner, diagnosticsRepo).all { it.matches(Regex("[A-Za-z0-9_-]+")) })

android {
    namespace = "io.github.dongshull.caro"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.dongshull.caro"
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
        buildConfigField("boolean", "BETA_COEXIST", betaCoexist.toString())
        buildConfigField("String", "UPDATE_REPO", "\"${escapeBuildConfigString(updateRepo)}\"")
        buildConfigField("boolean", "REPORT_ENABLED", diagnosticsEnabled.toString())
        buildConfigField("String", "REPORT_TOKEN", "\"${escapeBuildConfigString(if (diagnosticsEnabled) diagnosticsToken else "")}\"")
        buildConfigField("String", "REPORT_OWNER", "\"$diagnosticsOwner\"")
        buildConfigField("String", "REPORT_REPO", "\"$diagnosticsRepo\"")
        buildConfigField("String", "UPDATE_PROXY_ORIGIN", "\"${escapeBuildConfigString(updateProxyOrigin)}\"")
        buildConfigField("String", "GITEE_MIRROR_OWNER", "\"${escapeBuildConfigString(giteeMirrorOwner)}\"")
        buildConfigField("String", "GITEE_MIRROR_REPO", "\"${escapeBuildConfigString(giteeMirrorRepo)}\"")
        buildConfigField("String", "ENABLED_EXTENSIONS", "\"${escapeBuildConfigString(enabledExtensions.joinToString(","))}\"")
        buildConfigField("boolean", "CARPLAY_MFI_BUNDLED", (carplayAuthDir != null).toString())
        buildConfigField("String", "BUILD_FEATURES", "\"${escapeBuildConfigString(buildFeaturesSummary)}\"")
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
            carplayAuthDir?.let { assets.srcDir(it) }
            if (includeCreditsPage) {
                kotlin.srcDir("src/creditsEnabled/kotlin")
                res.srcDir("src/creditsEnabled/res")
            } else {
                kotlin.srcDir("src/creditsDisabled/kotlin")
            }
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
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        warningsAsErrors = false
        textReport = true
        baseline = file("lint-baseline.xml")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    androidResources {
        // 仅保留中英文 BCP-47 资源（本应用界面为中文，裁剪 AndroidX 附带的 70+ 种车机无用语言字符串表）。
        localeFilters += listOf("zh", "en")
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
    implementation(project(":core:common"))
    implementation(project(":core:projection-api"))
    // 会话编排：把四个协议层串成一次有线连接，执行器用 java.net，安卓上直接用。
    implementation(project(":core:session"))
    implementation(project(":platform"))
    for (extName in enabledExtensions) {
        implementation(project(":extensions:$extName"))
    }
    // 连接状态用 StateFlow 交给界面。
    implementation(libs.kotlinx.coroutines.core)
    // 无线连接页显示配对二维码（Apache-2.0）。
    implementation(libs.zxing.core)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.androidx.core.ktx)
    implementation("androidx.core:core-splashscreen:1.0.1")

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}

// 本地未配置正式签名参数时直接打 assembleRelease/bundleRelease 立即报错提示，避免误产 debug 签名或陈旧 0.3.0(300) 正式包。
gradle.taskGraph.whenReady {
    val buildingRelease = allTasks.any { task ->
        task.project == project && task.name.contains("Release") && (task.name.startsWith("assemble") || task.name.startsWith("bundle"))
    }
    if (buildingRelease && signingProperties == null && !allowDebugSignedRelease) {
        throw GradleException(
            "未配置正式签名参数（CARO_SIGNING 或 local.properties 中的 caro.signing），禁止本地打包未正式签名的 Release 安装包。" +
                "请走 GitHub Actions 发版流程；若确需本地调试 Release 包，请追加 -Pcaro.allowDebugSignedRelease=true。",
        )
    }
}
