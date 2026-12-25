// HiCar 宿主模块：承接原 base/app 中的 HiCar 专属宿主控制器/无线/音频/设置页/UI 与 ServiceLoader 入口。
// 只依赖 HiCar 协议手指、base/contract 与 base/platform；不反向依赖 base/app。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.caro.receiver.protocol.hicar.host"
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
        buildConfig = true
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
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
