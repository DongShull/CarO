package io.github.dongshull.caro.core.auth

import io.github.dongshull.caro.core.auth.hichain.HcFailure
import java.security.SecureRandom

/**
 * 一个配对码的尝试预算。显示同一个码期间，所有认证连接必须共享此对象。
 * 失效后由调用方用新码创建新预算。[onInvalidated] 在首次发现失效时同步调用。
 * [clockMillis] 必须是单调时钟。
 */
class PinPairingBudget private constructor(
    pin: String?,
    private val clockMillis: () -> Long,
    private val onInvalidated: () -> Unit,
    startTimerOnFirstUse: Boolean,
) {
    constructor(
        pin: String?,
        clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
        onInvalidated: () -> Unit = {},
    ) : this(pin, clockMillis, onInvalidated, startTimerOnFirstUse = false)

    private var code = pin
    private var issuedAt = if (startTimerOnFirstUse) null else pin?.let { clockMillis() }
    private var failures = 0
    private var invalid = false

    init {
        require(pin == null || PinCodes.isValid(pin)) { "连接码必须是 6 位 ASCII 数字" }
    }

    @Synchronized
    internal fun pin(random: SecureRandom): String? {
        if (!isAvailable()) return null
        val current = code ?: PinCodes.random(random).also { code = it }
        if (issuedAt == null) issuedAt = clockMillis()
        return current
    }

    @Synchronized
    internal fun isAvailable(): Boolean {
        if (!invalid && (failures >= MAX_FAILURES || issuedAt?.let { clockMillis() - it >= LIFETIME_MILLIS } == true)) {
            invalid = true
            code = null
            onInvalidated()
        }
        return !invalid
    }

    /** 将预算检查和验证串行化，避免并发连接在最后一次机会同时猜码。 */
    @Synchronized
    internal fun verify(block: () -> String): String {
        if (!isAvailable()) throw HcFailure(HcError.SERVICE_CONFIRM_ERROR)
        if (issuedAt == null) issuedAt = clockMillis()
        try {
            return block()
        } catch (failure: HcFailure) {
            if (failure.error == HcError.VERIFY_PROOF_FAILED) {
                failures++
                isAvailable()
            }
            throw failure
        }
    }

    companion object {
        private const val MAX_FAILURES = 5
        const val LIFETIME_MILLIS = 5 * 60 * 1000L

        /**
         * 构造「首次使用才开始计时」的配对码预算：即使提前指定了连接码，在首次取码（[pin]）或首次验证之前
         * 也不开始 [LIFETIME_MILLIS] 计时。用于有线配对等构造配置时尚未向用户展示连接码的场景。
         */
        fun startOnFirstUse(
            pin: String?,
            clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
            onInvalidated: () -> Unit = {},
        ): PinPairingBudget = PinPairingBudget(pin, clockMillis, onInvalidated, startTimerOnFirstUse = true)
    }
}
