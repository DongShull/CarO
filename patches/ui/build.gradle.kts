// CarO 全量界面与交互热更补丁模块（Android Library + Compose，minSdk 23）：
// 绝不编入主壳 :app APK，专供 CI 经 R8 裁剪后编译为独立 ui-v<ver>.hcp 补丁包（含裁剪后的 Compose 运行时与 ZXing 二维码），
// 实现主壳零 Compose 字节码 + 后续所有界面布局/文案/交互/新协议页 100% 免重装热更新。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.github.gcbond.openhc.patch.ui"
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

    lint {
        abortOnError = false
    }
}

dependencies {
    // 宿主契约、平台适配、共享设置/诊断/资源层仅编译期引用，运行时由超轻主壳 APK 父类加载器提供。
    compileOnly(project(":core:host-api"))

    // 界面补丁自包含 Jetpack Compose 运行时与 ZXing 二维码编码，供 R8 按实际用到类裁剪后打入 ui-v<ver>.hcp。
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.zxing.core)

    testImplementation(project(":core:host-api"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}

// 供 CI 执行 R8 裁剪生成超轻 ui-v<ver>.hcp：
// 将 releaseRuntimeClasspath 精确切分为「进补丁的 program JAR（Compose + ZXing + ui 自身）」与「主壳已有的 lib JAR」。
tasks.register("exportPatchJars") {
    val programDir = layout.buildDirectory.dir("patch-program")
    val libDir = layout.buildDirectory.dir("patch-libs")
    val r8ClasspathFile = layout.buildDirectory.file("r8-jar-path.txt")
    val runtimeCfg = configurations.named("releaseRuntimeClasspath")
    val compileCfg = configurations.named("releaseCompileClasspath")

    doLast {
        val prog = programDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val libs = libDir.get().asFile.apply { deleteRecursively(); mkdirs() }

        // 记录 AGP 当前内置的精确 R8 JAR 路径，供 CI 直接调用与主壳同版本 R8，零额外下载。
        val r8Jar = com.android.tools.r8.R8::class.java.protectionDomain.codeSource.location.toURI().let(::File)
        r8ClasspathFile.get().asFile.apply { parentFile.mkdirs(); writeText(r8Jar.absolutePath) }

        val programPrefixes = listOf(
            "androidx.compose.",
            "androidx.activity:activity-compose",
            "androidx.customview:customview-poolingcontainer",
            "androidx.autofill:",
            "com.google.zxing:",
        )

        val resolved = runtimeCfg.get().incoming.artifactView {
            attributes {
                attribute(
                    org.gradle.api.attributes.Attribute.of("artifactType", String::class.java),
                    "android-classes-jar",
                )
            }
        }.artifacts

        var idx = 0
        for (art in resolved) {
            val id = art.id.componentIdentifier.displayName
            val file = art.file
            if (!file.isFile || !file.name.endsWith(".jar")) continue
            val isProgram = programPrefixes.any { id.startsWith(it) }
            val targetDir = if (isProgram) prog else libs
            val safeName = "${idx++}-" + id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".jar"
            file.copyTo(File(targetDir, safeName), overwrite = true)
        }

        // 额外把 compileOnly 宿主依赖（:core:host-api、:platform 等）放进 libDir 供 R8 类型解析。
        val compileResolved = compileCfg.get().incoming.artifactView {
            attributes {
                attribute(
                    org.gradle.api.attributes.Attribute.of("artifactType", String::class.java),
                    "android-classes-jar",
                )
            }
        }.artifacts
        for (art in compileResolved) {
            val id = art.id.componentIdentifier.displayName
            val file = art.file
            if (!file.isFile || !file.name.endsWith(".jar")) continue
            if (programPrefixes.any { id.startsWith(it) }) continue
            val safeName = "compile-${idx++}-" + id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".jar"
            file.copyTo(File(libs, safeName), overwrite = true)
        }
    }
}
