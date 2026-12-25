// HiCar 宿主模块：承接原 base/app 中的 HiCar 专属宿主控制器/无线/音频/设置页/UI 与 ServiceLoader 入口。
// 只依赖 HiCar 协议手指、base/contract 与 base/platform；不反向依赖 base/app。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    val updateChannel = providers.gradleProperty("caro.channel").orElse(providers.environmentVariable("CARO_CHANNEL")).getOrElse("test")
    namespace = "org.caro.receiver.protocol.hicar.host"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        val diagnosticsEnabled = providers.gradleProperty("caro.reportEnabled").orElse("true").get().toBoolean()
        val diagnosticsToken = (providers.gradleProperty("caro.reportToken").orNull ?: providers.environmentVariable("CARO_REPORT_TOKEN").orNull)
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: Regex("val diagnosticsToken: String = [\\s\\S]{0,400}?\\?: \"([a-f0-9]{32})\"")
                .find(rootProject.file("base/app/build.gradle.kts").readText())?.groupValues?.get(1).orEmpty()
        val diagnosticsOwner = providers.gradleProperty("caro.reportOwner").orElse("Car_O").get()
        val diagnosticsRepo = providers.gradleProperty("caro.reportRepo").orElse("caro-diagnostics").get()
        val includeUpdater = (providers.gradleProperty("caro.includeUpdater").orNull ?: providers.environmentVariable("CARO_INCLUDE_UPDATER").orNull)
            ?.trim()?.takeIf { it.isNotEmpty() }?.equals("true", ignoreCase = true) ?: true
        val betaCoexist = (providers.gradleProperty("caro.betaCoexist").orNull ?: providers.environmentVariable("CARO_BETA_COEXIST").orNull)
            ?.trim()?.takeIf { it.isNotEmpty() }?.equals("true", ignoreCase = true) ?: false
        val giteeMirrorOwner = (providers.gradleProperty("caro.giteeOwner").orNull ?: providers.environmentVariable("GITEE_OWNER").orNull)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: "Car_O"
        val giteeMirrorRepo = (providers.gradleProperty("caro.giteeRepo").orNull ?: providers.environmentVariable("GITEE_REPO").orNull)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: "CarO"
        val enabledExtensions = (providers.gradleProperty("caro.extensions").orNull ?: providers.environmentVariable("CARO_EXTENSIONS").orNull)
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct().orEmpty().joinToString(",")
        fun esc(v: String) = v.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "APPLICATION_ID", "\"org.caro.receiver\"")
        buildConfigField("String", "VERSION_NAME", "\"0.3.100\"")
        buildConfigField("int", "VERSION_CODE", "3100")
        buildConfigField("boolean", "REPORT_ENABLED", diagnosticsEnabled.toString())
        buildConfigField("String", "REPORT_TOKEN", "\"${esc(if (diagnosticsEnabled) diagnosticsToken else "")}\"")
        buildConfigField("String", "REPORT_OWNER", "\"${esc(diagnosticsOwner)}\"")
        buildConfigField("String", "REPORT_REPO", "\"${esc(diagnosticsRepo)}\"")
        buildConfigField("boolean", "TEST_CHANNEL", (updateChannel == "test").toString())
        buildConfigField("boolean", "INCLUDE_UPDATER", includeUpdater.toString())
        buildConfigField("boolean", "BETA_COEXIST", betaCoexist.toString())
        buildConfigField("String", "GITEE_MIRROR_OWNER", "\"${esc(giteeMirrorOwner)}\"")
        buildConfigField("String", "GITEE_MIRROR_REPO", "\"${esc(giteeMirrorRepo)}\"")
        buildConfigField("String", "ENABLED_EXTENSIONS", "\"${esc(enabledExtensions)}\"")
        buildConfigField("boolean", "CARPLAY_MFI_BUNDLED", "false")
        buildConfigField("String", "BUILD_FEATURES", "\"\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    val includeCreditsPage = (providers.gradleProperty("caro.includeCredits").orNull
        ?: providers.environmentVariable("CARO_INCLUDE_CREDITS").orNull)
        ?.trim()?.takeIf { it.isNotEmpty() }?.equals("true", ignoreCase = true) ?: true
    sourceSets {
        getByName("main") {
            assets.srcDir(if (updateChannel == "test") "src/channelTest/assets" else "src/channelStable/assets")
            if (includeCreditsPage) {
                kotlin.srcDir("src/creditsEnabled/kotlin")
                res.srcDir("src/creditsEnabled/res")
            } else {
                kotlin.srcDir("src/creditsDisabled/kotlin")
            }
        }
    }
}

dependencies {
    api(project(":base:contract:projection-api"))
    api(project(":base:contract:host-ui"))
    api(project(":base:contract:vehicle"))
    api(project(":base:platform"))
    api(project(":protocols:hicar:common"))
    api(project(":protocols:hicar:session"))
    api(project(":protocols:hicar:android"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.zxing.core)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
