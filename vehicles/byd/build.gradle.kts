// 比亚迪 DiLink3 真车型适配模块（vehicles/byd）：只依赖车型契约（:base:contract:vehicle）与底座平台（:base:platform）。
// 不依赖任何协议手指（protocols/*）或 :app；通过 VehicleProvider 契约与底座对接。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.caro.receiver.vehicle.byd"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    api(project(":base:contract:vehicle"))
    api(project(":base:platform"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
