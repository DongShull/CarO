// 安卓适配层：把协议核心需要的「字节进出」接到安卓的 USB、网络、编解码、蓝牙、WiFi 上。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    buildFeatures { buildConfig = true }
    namespace = "org.caro.receiver.platform"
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
    api(project(":protocols:hicar:common"))
    api(project(":base:contract:projection-api"))
    // 镜像几何默认值来自车型契约（纯 JVM），小窗 Surface 尺寸用 core.session 的 MirrorSize。
    api(project(":base:contract:vehicle"))
    api(project(":protocols:hicar:session"))
    // media 包的对外接口直接用协议层的类型（解码器实现 AccessUnitSink，触控换算产出 HiSightInput），
    // 所以用 api 暴露给依赖方。
    api(project(":protocols:hicar:hisight"))
    // bluetooth 包的 GATT 服务端按 nearby 的布局挂服务、按它的规则回应请求（只在内部用，不出现在对外接口上）。
    implementation(project(":protocols:hicar:nearby"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
