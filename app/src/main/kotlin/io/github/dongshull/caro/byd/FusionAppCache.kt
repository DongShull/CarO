package io.github.dongshull.caro.byd

import android.util.AtomicFile
import io.github.dongshull.caro.platform.log.Log
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 有线/无线共用一个串行文件队列。先落图标再原子替换索引，切换手机时作废旧索引。 */
internal class FusionAppCache(private val directory: File) {
    private val index get() = AtomicFile(File(directory, "apps.json"))

    fun read(phone: String, deliver: (List<FusionAppItem>) -> Unit) = io.execute {
        val apps = runCatching {
            if (!index.baseFile.exists()) return@runCatching emptyList()
            val saved = Json.parseToJsonElement(index.readFully().decodeToString()).jsonObject
            if (saved.getValue("phone").jsonPrimitive.content != phone) {
                Log.i(TAG, "融合缓存配对设备变化，清除旧列表与图标")
                directory.deleteRecursively()
                return@runCatching emptyList()
            }
            saved.getValue("apps").jsonArray.map { item ->
                val row = item.jsonObject
                val icon = row["icon"]?.jsonPrimitive?.content?.takeIf { digest.matches(it) }
                    ?.let { File(directory, it) }?.takeIf { it.length() in 1L..2_097_152L }?.readBytes()
                FusionAppItem(
                    packageName = row.getValue("package").jsonPrimitive.content,
                    name = row.getValue("name").jsonPrimitive.content,
                    iconPngBytes = icon,
                    category = row["category"]?.jsonPrimitive?.content,
                )
            }
        }.getOrElse {
            Log.w(TAG, "融合缓存读取失败，等待手机列表", it)
            emptyList()
        }
        deliver(apps)
    }

    fun write(phone: String, apps: List<FusionAppItem>) = io.execute {
        runCatching {
            directory.mkdirs()
            val used = hashSetOf<String>()
            val rows = buildJsonArray {
                for (app in apps) add(buildJsonObject {
                    put("package", app.packageName)
                    put("name", app.name)
                    app.category?.let { put("category", it) }
                    app.iconPngBytes?.let { bytes ->
                        val key = MessageDigest.getInstance("SHA-256").digest(bytes)
                            .joinToString("") { "%02x".format(it) }
                        if (!File(directory, key).isFile) save(AtomicFile(File(directory, key)), bytes)
                        used += key
                        put("icon", key)
                    }
                })
            }
            val data = buildJsonObject {
                put("phone", phone)
                put("apps", rows)
            }
            save(index, data.toString().encodeToByteArray())
            directory.listFiles()?.filter { digest.matches(it.name) && it.name !in used }?.forEach { it.delete() }
            Log.i(TAG, "融合缓存写入 ${rows.size} 个应用，${used.size} 个图标")
        }.onFailure { Log.w(TAG, "融合缓存写入失败", it) }
    }

    /** 545 重置 SDK 数据：清空本地 528 应用列表索引与磁盘图标文件，并回调清理前条目数用于全量日志。 */
    fun clear(onCleared: (beforeApps: Int, beforeDiskIcons: Int) -> Unit = { _, _ -> }) = io.execute {
        var beforeApps = 0
        var beforeIcons = 0
        runCatching {
            if (index.baseFile.exists()) {
                val saved = Json.parseToJsonElement(index.readFully().decodeToString()).jsonObject
                beforeApps = saved["apps"]?.jsonArray?.size ?: 0
            }
            beforeIcons = directory.listFiles()?.count { digest.matches(it.name) } ?: 0
            if (directory.exists()) {
                directory.deleteRecursively()
            }
            Log.i(TAG, "545 融合磁盘缓存已清空：清理前 应用=$beforeApps 磁盘图标=$beforeIcons -> 清理后 应用=0 磁盘图标=0")
        }.onFailure { Log.w(TAG, "545 融合磁盘缓存清理失败", it) }
        onCleared(beforeApps, beforeIcons)
    }

    private fun save(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    private companion object {
        const val TAG = "CarO-HiCarCaps"
        val digest = Regex("[0-9a-f]{64}")
        val io = Executors.newSingleThreadExecutor { Thread(it, "CarO-FusionCache") }
    }
}
