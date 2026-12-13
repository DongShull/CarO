package io.github.dongshull.caro.connection

/** 探测顺序与共享缓存。成功结果保留到进程结束，失败只在冷却期内缓存。 */
internal class BluetoothAddressProbe(
    private val now: () -> Long,
    private val retryMillis: Long,
    private val report: (String, String) -> Unit,
) {
    data class Path(val source: String, val read: () -> String?)

    private var cached: String? = null
    private var retryAt = Long.MIN_VALUE
    private var lastAllowed: Boolean? = null

    @Synchronized
    fun read(allowed: Boolean, paths: () -> Sequence<Path>): String? {
        cached?.let { return it }
        if (allowed == lastAllowed && now() < retryAt) return null
        lastAllowed = allowed
        for (path in paths()) {
            val raw = try {
                path.read()
            } catch (e: Exception) {
                report(path.source, "异常（${e.javaClass.simpleName}）")
                continue
            } catch (e: LinkageError) {
                report(path.source, "接口不可用（${e.javaClass.simpleName}）")
                continue
            }
            val address = BluetoothAddressPolicy.normalize(raw)
            val outcome = when {
                address != null -> "成功"
                raw.isNullOrBlank() -> "空或不可读"
                raw.trim().filterNot { it == ':' || it == '-' } == "020000000000" -> "系统占位地址 02:00:00:00:00:00"
                else -> "格式错误或保留地址"
            }
            report(path.source, outcome)
            if (address != null) {
                cached = address
                return address
            }
        }
        retryAt = now() + retryMillis
        report("本机蓝牙地址", "所有候选均不可用")
        return null
    }
}
