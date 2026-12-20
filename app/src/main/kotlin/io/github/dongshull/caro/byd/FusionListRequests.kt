package io.github.dongshull.caro.byd

/**
 * 每次连接独立使用，在连接控制器的同一个 Handler 上调用。
 * 101 后等 type 17 两类应答都已入队。部分手机可能不问网络信息，因此设等待上限。
 * 这些时长是 CarO 的重试策略，并非手机协议要求。
 */
internal class FusionListRequests(
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val request: (String) -> Unit,
) {
    private var exchanged = false
    private var features = false
    private var network = false
    private var settling = false
    private var stopped = false
    var started = false
        private set
    private var retries = 0

    private val first = Runnable {
        if (stopped || started) return@Runnable
        started = true
        request(if (features && network) "101及能力、网络应答入队后首发" else "等待6秒后首发(能力=$features,网络=$network)")
        if (!stopped) schedule(retry, RETRY_MS)
    }
    private val retry = object : Runnable {
        override fun run() {
            if (stopped || retries >= MAX_RETRIES) return
            retries++
            request("等待应用列表，重试 $retries/$MAX_RETRIES")
            if (!stopped && retries < MAX_RETRIES) schedule(this, RETRY_MS)
        }
    }

    fun onDeviceInfo() {
        if (stopped || exchanged) return
        exchanged = true
        if (!scheduleWhenReady()) schedule(first, WAIT_MS)
    }

    fun onReplyQueued(cmdId: String?) {
        if (stopped || started) return
        when (cmdId) {
            "1" -> features = true
            "2" -> network = true
            else -> return
        }
        scheduleWhenReady()
    }

    private fun scheduleWhenReady(): Boolean {
        if (!exchanged || !features || !network || settling) return false
        settling = true
        cancel(first)
        schedule(first, SETTLE_MS)
        return true
    }

    fun stop() {
        stopped = true
        cancel(first)
        cancel(retry)
    }

    private companion object {
        const val WAIT_MS = 6_000L
        const val SETTLE_MS = 250L
        const val RETRY_MS = 15_000L
        const val MAX_RETRIES = 3
    }
}
