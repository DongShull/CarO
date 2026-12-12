package io.github.dongshull.caro.trust

import io.github.dongshull.caro.core.auth.InMemoryTrustStore
import io.github.dongshull.caro.core.auth.LocalIdentity
import io.github.dongshull.caro.core.auth.ServiceId
import io.github.dongshull.caro.core.auth.TrustStore
import io.github.dongshull.caro.core.auth.TrustStoreCodec
import io.github.dongshull.caro.core.auth.TrustStoreSnapshot
import io.github.dongshull.caro.core.auth.TrustedPeer
import io.github.dongshull.caro.core.common.MalformedMessageException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** 信任库文件内容损坏或版本不认识。不当成空库：里面有本机长期身份，悄悄换掉会让所有已配对的手机都要重新配对。 */
class TrustStoreCorruptException(message: String) : IOException(message)

/**
 * 应用私有目录里的信任库：一个目录里一个文件，内容是 core:auth 的版本化格式（[TrustStoreCodec]），
 * 含本机长期身份的私钥。首次配对成功时整份重写：先写同目录的临时文件并刷盘，再改名覆盖，写一半断电也不会坏。
 *
 * 只用 java.io：安卓 8.0 以前没有 java.nio.file。不引用安卓类，可以直接在电脑上测。
 * 目录放在应用私有目录里（不备份的那个），其他应用读不到，所以不再单独检查文件权限。
 *
 * 写盘失败时内存里的内容不变、异常抛给认证层，本次配对按失败处理。线程安全。
 */
class FileTrustStore private constructor(
    val file: File,
    initial: TrustStoreSnapshot,
) : TrustStore {
    private var memory = InMemoryTrustStore(initial)
    private var cleared = false

    /** 已配对的手机数（日志用）。 */
    val peerCount: Int
        @Synchronized get() = memory.snapshot().peers.size

    @Synchronized
    override fun findLocalIdentity(serviceId: ServiceId, authId: ByteArray): LocalIdentity? =
        memory.findLocalIdentity(serviceId, authId)

    @Synchronized
    override fun getOrCreateLocalIdentity(serviceId: ServiceId, authId: ByteArray, generate: () -> LocalIdentity): LocalIdentity {
        if (cleared) throw IllegalStateException("信任库已重置")
        return memory.getOrCreateLocalIdentity(serviceId, authId, generate)
    }

    @Synchronized
    override fun findPeer(serviceId: ServiceId, authId: ByteArray): TrustedPeer? = memory.findPeer(serviceId, authId)

    @Synchronized
    override fun releasePendingIdentity(serviceId: ServiceId, authId: ByteArray): Boolean =
        memory.releasePendingIdentity(serviceId, authId)

    @Synchronized
    override fun commitPairing(identity: LocalIdentity, peer: TrustedPeer) {
        if (cleared) throw IOException("信任库已重置")
        // 先算出新内容、写盘成功后再换内存：写不进去时内存保持原样。
        val reserved = memory.getOrCreateLocalIdentity(identity.serviceId, identity.authId) { identity }
        if (!reserved.publicKey.contentEquals(identity.publicKey)) throw IOException("本机长期身份已变化")
        val next = InMemoryTrustStore(memory.snapshot())
        next.commitPairing(identity, peer)
        writeAtomically(file, TrustStoreCodec.encode(next.snapshot()))
        memory.commitPairing(identity, peer)
    }

    override fun toString() = "FileTrustStore(${file.name}, ${peerCount} 台手机)"

    companion object {
        const val FILE_NAME = "trust-store.bin"
        private const val TEMP_PREFIX = ".$FILE_NAME.tmp"
        private const val SET_ASIDE_PREFIX = "$FILE_NAME.bad-"
        internal const val MAX_SET_ASIDE_BACKUPS = 3
        private val dirLocks = Array(32) { Any() }
        private val sharedStores = ConcurrentHashMap<File, FileTrustStore>()

        private fun lockFor(canonicalDir: File): Any =
            dirLocks[(canonicalDir.hashCode() and Int.MAX_VALUE) % dirLocks.size]

        /** 有线和无线共用同一份内存状态。 */
        fun openShared(dir: File): FileTrustStore = open(dir)

        /**
         * 按规范路径强引用复用进程内的信任库（保留未落盘的预留本机身份）；目录不存在就新建，文件不存在就当空库。
         * 仅按目录加锁读盘，避免阻塞其他目录；冷打开时清理上次崩溃残留的临时文件（可能含私钥）。
         *
         * @throws TrustStoreCorruptException 文件内容损坏或版本不认识，见 [setAside]。
         * @throws IOException 读不了（目录建不了、不是普通文件、读出错）。
         */
        @Throws(IOException::class)
        fun open(dir: File): FileTrustStore {
            val canonicalDir = dir.canonicalFile
            return synchronized(lockFor(canonicalDir)) {
                val existing = sharedStores[canonicalDir]
                if (existing != null) return@synchronized existing
                if (!canonicalDir.isDirectory && !canonicalDir.mkdirs() && !canonicalDir.isDirectory) {
                    throw IOException("建不了信任库目录 ${canonicalDir.path}")
                }
                cleanTempFiles(canonicalDir)
                val file = File(canonicalDir, FILE_NAME)
                val snapshot = try {
                    when {
                        !file.exists() -> TrustStoreSnapshot.EMPTY
                        file.isFile -> TrustStoreCodec.decode(file.readBytes())
                        else -> throw IOException("${file.path} 不是普通文件")
                    }
                } catch (e: MalformedMessageException) {
                    throw TrustStoreCorruptException("信任库文件无法解析：${e.message}")
                }
                FileTrustStore(file, snapshot).also { created ->
                    sharedStores[canonicalDir] = created
                }
            }
        }

        /**
         * 用户确认清除时：把损坏的信任库文件改名留存（`trust-store.bin.bad-时间`，最多保留最近 [MAX_SET_ASIDE_BACKUPS] 份），
         * 之后 [open] 得到空库。已打开的实例会清空并禁止生成身份与提交，即使没有文件可归档（返回 null）。
         */
        @Throws(IOException::class)
        fun setAside(dir: File, wallClockMillis: Long): File? {
            val canonicalDir = dir.canonicalFile
            return synchronized(lockFor(canonicalDir)) {
                val shared = sharedStores[canonicalDir]
                if (shared == null) {
                    cleanTempFiles(canonicalDir)
                    return@synchronized moveAside(canonicalDir, wallClockMillis)
                }
                synchronized(shared) {
                    cleanTempFiles(canonicalDir)
                    val moved = moveAside(canonicalDir, wallClockMillis)
                    shared.memory = InMemoryTrustStore(TrustStoreSnapshot.EMPTY)
                    shared.cleared = true
                    sharedStores.remove(canonicalDir)
                    moved
                }
            }
        }

        private fun cleanTempFiles(dir: File) {
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (f.isFile && (f.name == TEMP_PREFIX || f.name.startsWith("$TEMP_PREFIX."))) {
                    f.delete()
                }
            }
        }

        private fun moveAside(dir: File, wallClockMillis: Long): File? {
            val file = File(dir, FILE_NAME)
            if (!file.exists()) return null
            var target = File(dir, SET_ASIDE_PREFIX + wallClockMillis)
            var n = 1
            while (target.exists()) target = File(dir, SET_ASIDE_PREFIX + wallClockMillis + "-" + n++)
            if (!file.renameTo(target)) throw IOException("把 ${file.name} 改名为 ${target.name} 失败")
            pruneOldSetAsideFiles(dir, keep = target)
            return target
        }

        private fun pruneOldSetAsideFiles(dir: File, keep: File) {
            val backups = dir.listFiles { f -> f.isFile && f.name.startsWith(SET_ASIDE_PREFIX) } ?: return
            if (backups.size <= MAX_SET_ASIDE_BACKUPS) return
            val sorted = backups.sortedWith(
                compareBy<File>({ parseBackupTimestamp(it.name) }, { parseBackupIndex(it.name) }, { it.name }),
            )
            var excess = sorted.size - MAX_SET_ASIDE_BACKUPS
            for (candidate in sorted) {
                if (excess <= 0) break
                if (candidate == keep) continue
                if (candidate.delete()) excess--
            }
        }

        private fun parseBackupTimestamp(name: String): Long {
            val suffix = name.removePrefix(SET_ASIDE_PREFIX)
            val dash = suffix.indexOf('-')
            val head = if (dash >= 0) suffix.substring(0, dash) else suffix
            return head.toLongOrNull() ?: Long.MIN_VALUE
        }

        private fun parseBackupIndex(name: String): Int {
            val suffix = name.removePrefix(SET_ASIDE_PREFIX)
            val dash = suffix.indexOf('-')
            if (dash < 0) return 0
            return suffix.substring(dash + 1).toIntOrNull() ?: Int.MAX_VALUE
        }

        /**
         * 原子写：先写同目录下的临时文件并刷到磁盘，再改名覆盖目标（同一文件系统内的 rename 是原子的）。
         * 中途失败时目标文件保持原样，临时文件删掉。java.io 打不开目录，改名后没法再刷目录项，这一步省掉。
         */
        @Throws(IOException::class)
        internal fun writeAtomically(
            target: File,
            bytes: ByteArray,
            rename: (File, File) -> Boolean = File::renameTo,
        ) {
            val dir = target.absoluteFile.parentFile ?: throw IOException("没有上级目录: ${target.path}")
            val temp = File.createTempFile(".${target.name}.tmp.", null, dir)
            try {
                FileOutputStream(temp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                if (!rename(temp, target)) {
                    throw IOException("把临时文件改名为 ${target.name} 失败")
                }
            } finally {
                temp.delete()
            }
        }
    }
}
