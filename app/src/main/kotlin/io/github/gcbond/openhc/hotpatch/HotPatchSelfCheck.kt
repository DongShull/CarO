package io.github.gcbond.openhc.hotpatch

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.gcbond.openhc.core.hotpatch.HotPatchSlotStore
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.wireless.WirelessPermissions
import java.io.File
import java.io.FileOutputStream

/**
 * 启动自检模块（对应方案 §5）：
 * - 检查项：Android 版本与 ABI、私有热更目录真实写入/回读/删除探测、目标分区可用空间、
 *   内存 Dex 加载能力（API 26+ `InMemoryDexClassLoader` vs API 23–25 只读回退）、无线权限状态、车型硬件标识、信任公钥状态；
 * - 自检结果本地持久缓存 24 小时，启动零阻塞优先读缓存，支持用户手动「立即重检」。
 */
internal object HotPatchSelfCheck {
    private const val TAG = "OpenHC-HotPatch"
    private const val PREFS_NAME = "openhc_hotpatch_selfcheck"
    private const val CACHE_TTL_MS = 24L * 60L * 60L * 1000L

    data class Report(
        val checkedAtMillis: Long,
        val androidLabel: String,
        val abiLabel: String,
        val vehicleLabel: String,
        val boardId: String,
        val privateDirWritable: Boolean,
        val privateDirNote: String,
        val freeSpaceBytes: Long,
        val inMemoryDexSupported: Boolean,
        val wirelessMissingPerms: List<String>,
        val trustedKeyCount: Int,
        val canRunHotPatch: Boolean,
    )

    fun loadCachedOrRun(context: Context, hotPatchRoot: File, forceRefresh: Boolean = false): Report {
        val app = context.applicationContext ?: context
        if (!forceRefresh) {
            readCache(app)?.let { cached ->
                if (System.currentTimeMillis() - cached.checkedAtMillis in 0..CACHE_TTL_MS) {
                    return cached
                }
            }
        }
        val report = runFullCheck(app, hotPatchRoot)
        saveCache(app, report)
        Log.i(
            TAG,
            "热更自检完成：可热更=${report.canRunHotPatch}，私有目录实写=${report.privateDirWritable}，" +
                "剩余空间=${report.freeSpaceBytes / (1024 * 1024)}MB，加载方式=${if (report.inMemoryDexSupported) "纯内存InMemoryDex" else "只读Dex"}，" +
                "信任公钥=${report.trustedKeyCount}个，车型=${report.vehicleLabel}",
        )
        return report
    }

    fun runFullCheck(context: Context, hotPatchRoot: File): Report {
        val sdk = Build.VERSION.SDK_INT
        val abis = Build.SUPPORTED_ABIS?.joinToString(" / ").orEmpty().ifBlank { "未知" }
        val vehicle = "${Build.MANUFACTURER} ${Build.MODEL}（${Build.BOARD}）"
        val boardId = HotPatchKeyring.boardIdentifier()
        val (writable, writeNote) = probePrivateDirectoryWrite(hotPatchRoot)
        val freeBytes = runCatching {
            if (!hotPatchRoot.isDirectory) hotPatchRoot.mkdirs()
            hotPatchRoot.usableSpace
        }.getOrDefault(0L)
        val missingPerms = WirelessPermissions.missing(sdk) {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }.map { it.substringAfterLast('.') }
        val keyCount = HotPatchKeyring.trustedPublicKeys().size
        val inMemory = sdk >= Build.VERSION_CODES.O
        val hasSpace = freeBytes >= HotPatchSlotStore.SPACE_SAFETY_MARGIN_BYTES
        return Report(
            checkedAtMillis = System.currentTimeMillis(),
            androidLabel = "Android ${Build.VERSION.RELEASE}（API $sdk）",
            abiLabel = abis,
            vehicleLabel = vehicle,
            boardId = boardId,
            privateDirWritable = writable,
            privateDirNote = writeNote,
            freeSpaceBytes = freeBytes,
            inMemoryDexSupported = inMemory,
            wirelessMissingPerms = missingPerms,
            trustedKeyCount = keyCount,
            canRunHotPatch = writable && hasSpace,
        )
    }

    /** 真实写入临时文件、回读校验字节并删除，避免部分锁死私有目录的定制车机只返 `canWrite() == true`。 */
    private fun probePrivateDirectoryWrite(dir: File): Pair<Boolean, String> {
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) {
                return false to "无法创建私有补丁目录（车机可能锁死写入权限）"
            }
            val probe = File(dir, ".write_probe.tmp")
            val token = "OHCP_PROBE_${System.nanoTime()}".toByteArray(Charsets.UTF_8)
            FileOutputStream(probe).use { fos ->
                fos.write(token)
                fos.flush()
                fos.fd.sync()
            }
            val readBack = probe.readBytes()
            val deleted = probe.delete()
            if (!readBack.contentEquals(token)) {
                false to "写入校验不一致（存储异常）"
            } else if (!deleted) {
                false to "临时文件删除失败"
            } else {
                true to "私有目录真实读写正常"
            }
        } catch (e: Exception) {
            false to "私有目录不可写：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun readCache(context: Context): Report? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ts = prefs.getLong("checked_at", 0L)
        if (ts <= 0L) return null
        val missingStr = prefs.getString("missing_perms", "").orEmpty()
        return Report(
            checkedAtMillis = ts,
            androidLabel = prefs.getString("android_label", "") ?: "",
            abiLabel = prefs.getString("abi_label", "") ?: "",
            vehicleLabel = prefs.getString("vehicle_label", "") ?: "",
            boardId = prefs.getString("board_id", "") ?: "",
            privateDirWritable = prefs.getBoolean("writable", false),
            privateDirNote = prefs.getString("write_note", "") ?: "",
            freeSpaceBytes = prefs.getLong("free_bytes", 0L),
            inMemoryDexSupported = prefs.getBoolean("in_memory_dex", Build.VERSION.SDK_INT >= Build.VERSION_CODES.O),
            wirelessMissingPerms = if (missingStr.isBlank()) emptyList() else missingStr.split(','),
            trustedKeyCount = prefs.getInt("trusted_keys", 0),
            canRunHotPatch = prefs.getBoolean("can_hotpatch", false),
        )
    }

    private fun saveCache(context: Context, r: Report) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong("checked_at", r.checkedAtMillis)
            .putString("android_label", r.androidLabel)
            .putString("abi_label", r.abiLabel)
            .putString("vehicle_label", r.vehicleLabel)
            .putString("board_id", r.boardId)
            .putBoolean("writable", r.privateDirWritable)
            .putString("write_note", r.privateDirNote)
            .putLong("free_bytes", r.freeSpaceBytes)
            .putBoolean("in_memory_dex", r.inMemoryDexSupported)
            .putString("missing_perms", r.wirelessMissingPerms.joinToString(","))
            .putInt("trusted_keys", r.trustedKeyCount)
            .putBoolean("can_hotpatch", r.canRunHotPatch)
            .apply()
    }
}
