package io.github.dongshull.caro.core.auth

import io.github.dongshull.caro.core.auth.hichain.HcFailure
import java.security.SecureRandom

/**
 * 一个配对码的尝试预算。显示同一个码期间，所有认证连接必须共享此对象。
 * 失效后由调用方用新码创建新预算。[onInvalidated] 在首次发现失效时同步调用。
 * [clockMillis] 必须是单调时钟。
 */
class PinPairingBudget(
    pin: String?,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onInvalidated: () -> Unit = {},
) {
    private var code = pin
    private var issuedAt = pin?.let { clockMillis() }
    private var failures = 0
    private var invalid = false

    init {
        require(pin == null || PinCodes.isValid(pin)) { "连接码必须是 6 位 ASCII 数字" }
    }

    @Synchronized
    internal fun pin(random: SecureRandom): String? {
        if (!isAvailable()) return null
        return code ?: PinCodes.random(random).also {
            code = it
            issuedAt = clockMillis()
        }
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
    }
}
