// 宿主共享契约、设置、诊断与公共资源层（零 HiCar/CarPlay 协议依赖、零 Compose 字节码依赖）：
// 由超轻主壳 :app 打包进 APK，供独立热更补丁 :patches:ui（界面包）与 :patches:hicar（HiCar 协议包）compileOnly 引用。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.gcbond.openhc.host"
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
    api(project(":core:common"))
    api(project(":core:hotpatch"))
    api(project(":core:projection-api"))
    api(project(":platform"))
    api(libs.kotlinx.coroutines.core)
    api(libs.androidx.core.ktx)
    api(libs.androidx.activity)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}
