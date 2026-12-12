// 可拔插 CarPlay 扩展模块（基于 GPL-3.0 DiPlay / xcertplay 纯 Kotlin 协议核心，已剥离 JNI/NDK、HUD 与 UI 外壳）。
// 本模块只依赖 :core:projection-api 与 :platform，绝不依赖任何华为 HiCar 核心模块；
// 构建时清空 -Pcaro.extensions 或直接删除本目录即可彻底切割，零残留。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.dongshull.caro.ext.carplay"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
    }

    testOptions.unitTests.isReturnDefaultValues = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        // 移入的第三方协议引擎保留原生日志与版本兼容写法，产出文本报告但不阻塞主应用构建。
        abortOnError = false
        checkReleaseBuilds = false
        textReport = true
    }
}

kotlin {
    compilerOptions {
        // DiPlay 协议引擎使用了 Kotlin 2.2 稳定的 HexFormat/toHexString，在 Kotlin 2.1 下统一开启 OptIn。
        freeCompilerArgs.add("-opt-in=kotlin.ExperimentalStdlibApi")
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
