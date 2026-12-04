package io.github.gcbond.openhc.hotpatch

import android.content.Context
import android.os.Build
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import io.github.gcbond.openhc.core.hotpatch.HotPatchArchive
import io.github.gcbond.openhc.core.hotpatch.HotPatchCrypto
import io.github.gcbond.openhc.core.hotpatch.HotPatchSlotStore
import io.github.gcbond.openhc.host.CarOUiProvider
import io.github.gcbond.openhc.host.HiCarRuntimeProvider
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.ServiceLoader

/**
 * 纯 Dex 动态加载器（零 `.so` 依赖），统一支持三大独立热更模块形态：
 * - `ui`（[CarOUiProvider]）：自包含裁剪版 Jetpack Compose 与 ZXing，主壳零 Compose 字节码；
 * - `hicar`（[HiCarRuntimeProvider]）：华为 HiCar 协议与调度全量热更；
 * - `carplay` / 未来 `carlink` 等（[ProjectionExtensionProvider]）：可拔插多协议扩展热更；
 *
 * Android 8.0+ 使用 `InMemoryDexClassLoader` 纯内存加载，Android 6.0–7.1 回退私有只读 `DexClassLoader`。
 */
internal object HotPatchDexLoader {
    private const val TAG = "OpenHC-HotPatch"

    class LoadedModule(
        val module: String,
        val patchVersion: Int,
        val slot: HotPatchSlotStore.Slot,
        val uiProvider: CarOUiProvider? = null,
        val hiCarProvider: HiCarRuntimeProvider? = null,
        val extensionProviders: List<ProjectionExtensionProvider> = emptyList(),
        val configFiles: Map<String, String> = emptyMap(),
    )

    fun loadModule(
        context: Context,
        slot: HotPatchSlotStore.Slot,
        record: HotPatchSlotStore.SlotRecord,
        archiveBytes: ByteArray,
        parentClassLoader: ClassLoader,
    ): LoadedModule {
        val aesKey = if (record.encrypted) {
            val fragment = HotPatchKeyring.shellAesSecretFragment()
                ?: throw IllegalStateException("补丁已加密，但当前主壳未内置解密密钥片")
            HotPatchCrypto.deriveAesKey(fragment, record.encryptionSalt.orEmpty())
        } else {
            null
        }
        val unpacked = HotPatchArchive.unpackInMemory(
            archiveBytes = archiveBytes,
            expectedModule = null,
            aesKey32 = aesKey,
        )
        require(unpacked.manifest.moduleProtoVersion <= HotPatchKeyring.SHELL_MAX_MODULE_PROTO) {
            "模块协议版本 v${unpacked.manifest.moduleProtoVersion} 超出当前主壳支持上限 v${HotPatchKeyring.SHELL_MAX_MODULE_PROTO}"
        }
        var uiProvider: CarOUiProvider? = null
        var hiCarProvider: HiCarRuntimeProvider? = null
        val extProviders = ArrayList<ProjectionExtensionProvider>()

        if (unpacked.dexFiles.isNotEmpty()) {
            val childFirstPrefixes = computeChildFirstPrefixes(unpacked.manifest.module, unpacked.manifest.entryProviders)
            val classLoader = buildDexClassLoader(
                context = context,
                module = unpacked.manifest.module,
                version = unpacked.manifest.patchVersion,
                dexFiles = unpacked.dexFiles,
                parent = parentClassLoader,
                childFirstPrefixes = childFirstPrefixes,
            )
            val discovered = discoverEntries(classLoader, unpacked.manifest.entryProviders)
            for (inst in discovered) {
                when (inst) {
                    is CarOUiProvider -> uiProvider = inst
                    is HiCarRuntimeProvider -> hiCarProvider = inst
                    is ProjectionExtensionProvider -> extProviders.add(inst)
                    else -> Log.w(TAG, "热更入口实例 ${inst.javaClass.name} 未实现已知宿主契约，已跳过")
                }
            }
        }
        Log.i(
            TAG,
            "热更模块加载完成：${unpacked.manifest.module} v${unpacked.manifest.patchVersion}（${slot.dirName}，" +
                "dex=${unpacked.dexFiles.size}个，ui=${uiProvider != null}，hicar=${hiCarProvider != null}，" +
                "ext=${extProviders.size}个，configs=${unpacked.configFiles.size}个，" +
                "模式=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) "纯内存InMemoryDex" else "只读Dex"}）",
        )
        return LoadedModule(
            module = unpacked.manifest.module,
            patchVersion = unpacked.manifest.patchVersion,
            slot = slot,
            uiProvider = uiProvider,
            hiCarProvider = hiCarProvider,
            extensionProviders = extProviders,
            configFiles = unpacked.configFiles,
        )
    }

    private fun buildDexClassLoader(
        context: Context,
        module: String,
        version: Int,
        dexFiles: Map<String, ByteArray>,
        parent: ClassLoader,
        childFirstPrefixes: List<String>,
    ): ClassLoader {
        val ordered = dexFiles.entries.sortedBy { it.key }
        val filteredParent = HostOnlyFilterClassLoader(parent, childFirstPrefixes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val buffers = Array(ordered.size) { idx -> ByteBuffer.wrap(ordered[idx].value) }
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                InMemoryDexClassLoader(buffers, filteredParent)
            } else {
                InMemoryDexClassLoader(buffers[0], filteredParent)
            }
        }
        val baseDir = File(context.codeCacheDir, "hotpatch-dex/$module-v$version").apply {
            if (!isDirectory) mkdirs()
        }
        val optDir = File(baseDir, "opt").apply { if (!isDirectory) mkdirs() }
        val paths = ArrayList<String>(ordered.size)
        for ((idx, entry) in ordered.withIndex()) {
            val dexFile = File(baseDir, "classes$idx.dex")
            if (dexFile.exists()) {
                dexFile.setWritable(true)
                dexFile.delete()
            }
            FileOutputStream(dexFile).use { fos ->
                fos.write(entry.value)
                fos.flush()
                fos.fd.sync()
            }
            dexFile.setReadOnly()
            paths.add(dexFile.absolutePath)
        }
        return DexClassLoader(
            paths.joinToString(File.pathSeparator),
            optDir.absolutePath,
            null,
            filteredParent,
        )
    }

    private fun computeChildFirstPrefixes(module: String, entryProviders: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        out.add("io.github.gcbond.openhc.ext.")
        out.add("io.github.gcbond.openhc.patch.")
        when (module.lowercase()) {
            "ui" -> {
                out.add("io.github.gcbond.openhc.ui.")
                out.add("io.github.gcbond.openhc.projection.ProjectionSurface")
                out.add("androidx.compose.")
                out.add("androidx.activity.compose.")
                out.add("androidx.customview.poolingcontainer.")
                out.add("androidx.autofill.")
                out.add("com.google.zxing.")
            }
            "hicar" -> {
                out.add("io.github.gcbond.openhc.core.nearby.")
                out.add("io.github.gcbond.openhc.core.auth.")
                out.add("io.github.gcbond.openhc.core.dmsdp.")
                out.add("io.github.gcbond.openhc.core.hisight.")
                out.add("io.github.gcbond.openhc.core.session.")
                out.add("io.github.gcbond.openhc.audio.AudioCapture")
                out.add("io.github.gcbond.openhc.audio.AudioOutput")
                out.add("io.github.gcbond.openhc.audio.MicInput")
                out.add("io.github.gcbond.openhc.connection.ConnectionController")
                out.add("io.github.gcbond.openhc.connection.ConnectionReducer")
                out.add("io.github.gcbond.openhc.connection.ConnectionSignal")
                out.add("io.github.gcbond.openhc.connection.WiredProgress")
                out.add("io.github.gcbond.openhc.connection.EndCauseTracker")
                out.add("io.github.gcbond.openhc.connection.ReplugGate")
                out.add("io.github.gcbond.openhc.connection.HiCarSessionBridges")
                out.add("io.github.gcbond.openhc.input.")
                out.add("io.github.gcbond.openhc.trust.")
                out.add("io.github.gcbond.openhc.wireless.WirelessController")
                out.add("io.github.gcbond.openhc.wireless.WirelessReducer")
                out.add("io.github.gcbond.openhc.wireless.WirelessSignal")
                out.add("io.github.gcbond.openhc.wireless.WirelessEndTracker")
                out.add("io.github.gcbond.openhc.wireless.WirelessPlatformExecutor")
                out.add("io.github.gcbond.openhc.wireless.ReconnectBeacon")
                out.add("io.github.gcbond.openhc.wireless.ReconnectPolicy")
                out.add("io.github.gcbond.openhc.wireless.WifiRestore")
                out.add("io.github.gcbond.openhc.wireless.DebugOverrides")
                out.add("io.github.gcbond.openhc.projection.HiCarProjectionBackend")
                out.add("io.github.gcbond.openhc.projection.ProjectionAdapters")
                out.add("io.github.gcbond.openhc.platform.bluetooth.BeaconGattServer")
                out.add("io.github.gcbond.openhc.settings.AudioPreferencesHiCarExt")
            }
            "carplay" -> {
                out.add("com.shilapi.")
                out.add("org.concentus.")
                out.add("javax.jmdns.")
                out.add("org.slf4j.")
            }
        }
        for (cls in entryProviders) {
            val dot = cls.lastIndexOf('.')
            if (dot > 0) {
                val pkg = cls.substring(0, dot + 1)
                if (!isAlwaysHostClass(pkg)) out.add(pkg)
            }
        }
        return out.toList()
    }

    /**
     * 永远由主壳父类加载器提供的稳定类集合：
     * - 所有 `R` / `R$*` 资源表必须走主壳（确保资源 ID 与 APK 的 `resources.arsc` 精确一致）；
     * - 宿主共享契约、Android 框架、Kotlin/协程/BouncyCastle 与原生路径桥走主壳。
     */
    private fun isAlwaysHostClass(name: String): Boolean {
        if (name.endsWith(".R") || ".R$" in name) return true
        if (name == "io.github.gcbond.openhc.ui.LauncherIconController" ||
            name.startsWith("io.github.gcbond.openhc.ui.LauncherIconController$")
        ) {
            return true
        }
        if (name.startsWith("io.github.gcbond.openhc.platform.bluetooth.BeaconGattServer")) {
            return false
        }
        if (name.startsWith("javax.jmdns.")) return false
        if (name.startsWith("androidx.compose.") ||
            name.startsWith("androidx.activity.compose.") ||
            name.startsWith("androidx.customview.poolingcontainer.") ||
            name.startsWith("androidx.autofill.")
        ) {
            return false
        }
        return name.startsWith("java.") ||
            name.startsWith("javax.") ||
            name.startsWith("android.") ||
            name.startsWith("androidx.") ||
            name.startsWith("dalvik.") ||
            name.startsWith("kotlin.") ||
            name.startsWith("kotlinx.") ||
            name.startsWith("org.bouncycastle.") ||
            name.startsWith("io.github.gcbond.openhc.host.") ||
            name.startsWith("io.github.gcbond.openhc.projection.api.") ||
            name.startsWith("io.github.gcbond.openhc.platform.") ||
            name.startsWith("io.github.gcbond.openhc.core.common.") ||
            name.startsWith("io.github.gcbond.openhc.core.hotpatch.")
    }

    private fun shouldLoadChildFirst(name: String, prefixes: List<String>): Boolean =
        !isAlwaysHostClass(name) && prefixes.any { name.startsWith(it) }

    private class HostOnlyFilterClassLoader(
        parent: ClassLoader,
        private val blockedFromParentPrefixes: List<String>,
    ) : ClassLoader(parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (shouldLoadChildFirst(name, blockedFromParentPrefixes)) {
                throw ClassNotFoundException("交由热更补丁 ClassLoader 优先加载：$name")
            }
            return super.loadClass(name, resolve)
        }
    }

    private fun discoverEntries(
        loader: ClassLoader,
        entryClasses: List<String>,
    ): List<Any> {
        val out = ArrayList<Any>()
        if (entryClasses.isNotEmpty()) {
            for (clsName in entryClasses) {
                try {
                    val cls = Class.forName(clsName, true, loader)
                    out.add(cls.getDeclaredConstructor().newInstance())
                } catch (t: Throwable) {
                    Log.w(TAG, "实例化热更入口类 $clsName 失败：${t.javaClass.simpleName}：${t.message}")
                    throw t
                }
            }
            return out
        }
        val sl = ServiceLoader.load(ProjectionExtensionProvider::class.java, loader)
        val it = sl.iterator()
        while (it.hasNext()) {
            val provider = it.next()
            if (provider.javaClass.classLoader === loader) {
                out.add(provider)
            }
        }
        return out
    }
}
