// 华为 HiCar 独立热更补丁模块（Android Library，minSdk 23）：
// 绝不编入主壳 :app APK，专供 CI 与 :core:{nearby,auth,dmsdp,hisight,session} 一并编译为独立 hicar-v<ver>.hcp 补丁包。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.gcbond.openhc.patch.hicar"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    // 宿主公共契约、平台适配与共享设置/资源层仅编译期引用，运行时由超轻主壳 APK 父类加载器提供。
    compileOnly(project(":core:host-api"))

    // 华为 HiCar 五大协议核心全部打包进 hicar-v<ver>.hcp，彻底从主壳 APK 剥离，支持 100% 独立热更。
    implementation(project(":core:nearby"))
    implementation(project(":core:auth"))
    implementation(project(":core:dmsdp"))
    implementation(project(":core:hisight"))
    implementation(project(":core:session"))

    testImplementation(project(":core:host-api"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
