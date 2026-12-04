package io.github.gcbond.openhc.hotpatch

import android.content.Context
import android.os.Build
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import io.github.gcbond.openhc.core.hotpatch.HotPatchArchive
import io.github.gcbond.openhc.core.hotpatch.HotPatchCrypto
import io.github.gcbond.openhc.core.hotpatch.HotPatchSlotStore
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.ServiceLoader

/**
 * 纯 Dex 动态加载器（零 `.so` 依赖）：
 * - **Android 8.0+（API 26+）**：通过 `InMemoryDexClassLoader(ByteBuffer[], parent)` 直接在内存加载解密后的 `.dex`，
 *   明文代码绝不落地磁盘；
 * - **Android 6.0–7.1（API 23–25）**：在应用私有 `codeCacheDir` 写入并立即设为只读（`setReadOnly()`）后经 `DexClassLoader` 加载；
 * - 任何单个模块加载异常均在内部捕获隔离，绝不拉崩主壳。
 */
internal object HotPatchDexLoader {
    private const val TAG = "OpenHC-HotPatch"

    class LoadedModule(
        val module: String,
        val patchVersion: Int,
        val slot: HotPatchSlotStore.Slot,
        val providers: List<ProjectionExtensionProvider>,
        val configFiles: Map<String, String>,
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
        val providers = if (unpacked.dexFiles.isEmpty()) {
            emptyList()
        } else {
            val childFirstPrefixes = computeChildFirstPrefixes(unpacked.manifest.module, unpacked.manifest.entryProviders)
            val classLoader = buildDexClassLoader(
                context = context,
                module = unpacked.manifest.module,
                version = unpacked.manifest.patchVersion,
                dexFiles = unpacked.dexFiles,
                parent = parentClassLoader,
                childFirstPrefixes = childFirstPrefixes,
            )
            discoverProviders(classLoader, unpacked.manifest.entryProviders)
        }
        Log.i(
            TAG,
            "热更模块加载完成：${unpacked.manifest.module} v${unpacked.manifest.patchVersion}（${slot.dirName}，" +
                "dex=${unpacked.dexFiles.size}个，providers=${providers.size}个，configs=${unpacked.configFiles.size}个，" +
                "模式=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) "纯内存InMemoryDex" else "只读Dex"}）",
        )
        return LoadedModule(
            module = unpacked.manifest.module,
            patchVersion = unpacked.manifest.patchVersion,
            slot = slot,
            providers = providers,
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
        // API 23~25 回退路径：私有 codeCacheDir 写入只读 .dex 后加载。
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
            // Android 14+ 强约束：动态加载前必须设为只读；低版本统一遵循保证安全。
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

    /**
     * 计算应由补丁 ClassLoader 优先加载的业务包前缀：
     * - 宿主公共契约（`projection.api` / `platform` / `core`）及系统/Kotlin 类永远走父类优先，避免接口 `ClassCastException`；
     * - 扩展业务包（如 `io.github.gcbond.openhc.ext.*`）走子类优先，确保热更补丁能真正覆盖主壳内置旧版扩展实现。
     */
    private fun computeChildFirstPrefixes(module: String, entryProviders: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        out.add("io.github.gcbond.openhc.ext.")
        out.add("io.github.gcbond.openhc.patch.")
        if (module.equals("hicar", ignoreCase = true)) {
            out.add("io.github.gcbond.openhc.core.nearby.")
            out.add("io.github.gcbond.openhc.core.auth.")
            out.add("io.github.gcbond.openhc.core.dmsdp.")
            out.add("io.github.gcbond.openhc.core.hisight.")
            out.add("io.github.gcbond.openhc.core.session.")
        }
        for (cls in entryProviders) {
            val dot = cls.lastIndexOf('.')
            if (dot > 0) {
                val pkg = cls.substring(0, dot + 1)
                if (!isHostSharedPackage(pkg)) out.add(pkg)
            }
        }
        return out.toList()
    }

    private fun isHostSharedPackage(name: String): Boolean =
        name.startsWith("java.") ||
            name.startsWith("javax.") ||
            name.startsWith("android.") ||
            name.startsWith("androidx.") ||
            name.startsWith("dalvik.") ||
            name.startsWith("kotlin.") ||
            name.startsWith("kotlinx.") ||
            name.startsWith("io.github.gcbond.openhc.projection.api.") ||
            name.startsWith("io.github.gcbond.openhc.platform.") ||
            name.startsWith("io.github.gcbond.openhc.core.common.") ||
            name.startsWith("io.github.gcbond.openhc.core.hotpatch.")

    private fun shouldLoadChildFirst(name: String, prefixes: List<String>): Boolean =
        !isHostSharedPackage(name) && prefixes.any { name.startsWith(it) }

    /**
     * 过滤型父加载器：由于 Android SDK 的 `InMemoryDexClassLoader` 为 `final` 类，
     * 通过在父链拦截扩展业务包名（抛出 `ClassNotFoundException`），让子 `InMemoryDexClassLoader` / `DexClassLoader`
     * 直接加载内存中的热更 Dex 新类，同时所有宿主公共契约与系统类照常委派给主壳加载。
     */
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

    private fun discoverProviders(
        loader: ClassLoader,
        entryClasses: List<String>,
    ): List<ProjectionExtensionProvider> {
        val out = ArrayList<ProjectionExtensionProvider>()
        if (entryClasses.isNotEmpty()) {
            for (clsName in entryClasses) {
                try {
                    val cls = Class.forName(clsName, true, loader)
                    val instance = cls.getDeclaredConstructor().newInstance()
                    if (instance is ProjectionExtensionProvider) {
                        out.add(instance)
                    } else {
                        Log.w(TAG, "热更入口类 $clsName 未实现 ProjectionExtensionProvider，已跳过")
                    }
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
