// 华为 HiCar 协议在安卓宿主上的适配层：融合桌面、镜像控制器、能力注册表、媒体/导航按键通道等。
// 只依赖 base/platform 与 base/contract；不反向依赖 base/app，也不依赖任何车型模块。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.caro.receiver.protocol.hicar.android"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    api(project(":base:platform"))
    api(project(":protocols:hicar:common"))
    api(project(":protocols:hicar:session"))
    implementation(project(":protocols:hicar:nearby"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.androidx.compose.bom))
    implementation("androidx.compose.runtime:runtime")
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
