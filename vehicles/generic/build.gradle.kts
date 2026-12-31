// 原生安卓兜底车型（vehicles/generic）：没有匹配到任何魔改车机车型适配时使用。
// 八组能力全部如实标缺（null），只提供通用安卓身份；不读取/伪造车辆数据、不写仪表、不动别的应用、不内置厂商键码。
// 依赖边界：只依赖车型契约（:base:contract:vehicle）与平台能力（:platform），不依赖任何协议手指或 :app。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.caro.receiver.vehicle.generic"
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
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
