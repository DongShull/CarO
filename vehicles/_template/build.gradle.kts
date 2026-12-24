// 新车型适配模块模板：复制为 vehicles/<车型id>/ 后修改 namespace 并加入 settings.gradle.kts 的 -Pcaro.vehicle 列表。
// 依赖铁律：vehicles/* 只依赖 base/contract 与 base/platform，禁止依赖任何协议手指（core/*、protocols/*）或 :app。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "org.caro.receiver.vehicle.template"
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
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
