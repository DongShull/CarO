// 可拔插 CarPlay 扩展模块（基于 GPL-3.0 DiPlay / xcertplay 纯 Kotlin 协议核心，已剥离 JNI/NDK、HUD 与 UI 外壳）。
// 本模块只依赖 :core:projection-api 与 :platform，绝不依赖任何华为 HiCar 核心模块；
// 构建时清空 -Popenhc.extensions 或直接删除本目录即可彻底切割，零残留。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.gcbond.openhc.ext.carplay"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        // DiPlay 协议引擎使用了 Kotlin 2.2 稳定的 HexFormat/toHexString，在 Kotlin 2.1 下统一开启 OptIn。
        freeCompilerArgs += "-opt-in=kotlin.ExperimentalStdlibApi"
    }

    lint {
        // 移入的第三方协议引擎保留原生日志与版本兼容写法，不影响主应用严格 Lint 检查。
        abortOnError = false
    }
}

dependencies {
    implementation(project(":core:projection-api"))
    implementation(project(":platform"))
    implementation(libs.bouncycastle.prov)
    implementation(libs.jmdns)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}

// 供 CI 打包自包含 carplay-v<ver>.hcp 时导出 jmdns 及其传递依赖 slf4j-api JAR，确保瘦身纯壳零内嵌且运行零缺失类。
tasks.register<Copy>("exportPatchDeps") {
    val runtimeCfg = configurations.named("releaseRuntimeClasspath")
    from(runtimeCfg.map { cfg ->
        cfg.incoming.artifactView {
            attributes {
                attribute(
                    org.gradle.api.attributes.Attribute.of("artifactType", String::class.java),
                    "android-classes-jar",
                )
            }
        }.files.filter { file ->
            file.name.endsWith(".jar") &&
                (file.name.startsWith("jmdns-") || file.name.startsWith("slf4j-api-"))
        }
    })
    into(layout.buildDirectory.dir("patch-deps"))
}
