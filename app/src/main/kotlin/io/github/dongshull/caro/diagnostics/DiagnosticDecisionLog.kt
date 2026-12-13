package io.github.dongshull.caro.diagnostics

import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.wifi.MacText
import java.util.concurrent.ConcurrentHashMap

/**
 * 关键运行状态与决策诊断日志防刷屏去重器（纯 JVM 可测）：
 * - 按 [key] 缓存上一次记录的摘要；相同摘要重复命中时静默跳过，避免界面重组/轮询刷屏；
 * - 变化时立即放行并记入日志，确保连接/热点/MAC/权限/档位等所有关键决策点均有完整留痕。
 */
internal class DiagnosticDeduplicator {
    private val lastByKey = ConcurrentHashMap<String, String>()

    /** 若 [summary] 与同 [key] 上一次不同则返回 true 并更新缓存；相同返回 false。 */
    fun shouldEmit(key: String, summary: String): Boolean {
        val prev = lastByKey.put(key, summary)
        return prev != summary
    }

    fun clear() {
        lastByKey.clear()
    }
}

/** 进程级统一诊断决策留痕入口（只记日志，不改变任何业务行为，所有敏感信息脱敏）。 */
internal object DiagnosticDecisionLog {
    const val TAG = "CarO-Diag"
    const val PREFIX_STATE = "运行诊断："
    const val PREFIX_DECISION = "决策记录："

    private val deduplicator = DiagnosticDeduplicator()

    /** 记录会重复查询的运行状态快照（权限体检、主题判定、网络/配置快照等），仅在变化时输出。 */
    fun stateIfChanged(key: String, summary: String) {
        if (deduplicator.shouldEmit(key, summary)) {
            Log.i(TAG, "$PREFIX_STATE$summary")
        }
    }

    /** 记录一次性显式决策（用户切换档位/模式、连接前参数定档、权限回调结果等）。 */
    fun decision(summary: String) {
        Log.i(TAG, "$PREFIX_DECISION$summary")
    }

    /** 记录带去重的决策（例如连接/重连循环中可能反复命中同一决策）。 */
    fun decisionIfChanged(key: String, summary: String) {
        if (deduplicator.shouldEmit("decision:$key", summary)) {
            Log.i(TAG, "$PREFIX_DECISION$summary")
        }
    }

    /** 统一脱敏蓝牙/Wi-Fi MAC 地址；为空时返回「无」。 */
    fun maskAddress(address: String?): String =
        address?.takeIf { it.isNotBlank() }?.let { MacText.mask(it) } ?: "无"
}
