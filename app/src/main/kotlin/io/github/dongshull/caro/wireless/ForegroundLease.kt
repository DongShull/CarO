package io.github.dongshull.caro.wireless

/**
 * 有线与无线共用的前台服务租约状态（纯 JVM，线程安全）：
 * - 服务销毁或启动失败时由主线程同步清除 [wantsForeground] 与 [serviceInForeground]，并返回该事件所属代次（generation）；
 * - 调度线程发起新连接或新重试时通过 [acquire] 递增代次并重新拉起前台服务；
 * - 排入调度线程的旧销毁/失败回调通过 [isCurrent] 核对代次，忽略过期回调，既避免误杀新连接，也避免新连接无前台服务裸奔。
 */
internal class ForegroundLease {
    private val lock = Any()

    @Volatile
    var wantsForeground: Boolean = false
        private set

    @Volatile
    var serviceInForeground: Boolean = false

    private var generation: Long = 0L

    /** 申请前台服务：已持有返回 null（无需重复拉起）；否则置位并返回新代次。 */
    fun acquire(): Long? = synchronized(lock) {
        if (wantsForeground) return null
        wantsForeground = true
        ++generation
    }

    /** [acquire] 后同步拉起服务抛异常时回滚，仅当仍属于同一代次才清除。 */
    fun rollback(acquiredGeneration: Long) = synchronized(lock) {
        if (generation == acquiredGeneration) {
            wantsForeground = false
            serviceInForeground = false
            ++generation
        }
    }

    /** 主动释放前台服务；仅当确实从持有变为释放时返回 true。 */
    fun release(): Boolean = synchronized(lock) {
        if (!wantsForeground) return false
        wantsForeground = false
        ++generation
        true
    }

    /** 服务销毁或启动失败时同步清除状态并返回本次丢失所属代次；若本就不要求前台则返回 null。 */
    fun onServiceLost(): Long? = synchronized(lock) {
        serviceInForeground = false
        if (!wantsForeground) return null
        wantsForeground = false
        generation
    }

    /** 判断排队的异步服务丢失回调是否仍对应当前租约代次。 */
    fun isCurrent(eventGeneration: Long): Boolean = synchronized(lock) {
        generation == eventGeneration
    }
}
