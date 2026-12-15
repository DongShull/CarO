package io.github.dongshull.caro.byd

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.log.BydResults
import java.lang.reflect.Method

/**
 * 比亚迪 360 全景影像（AVM / `BYDAutoPanoramaDevice`）运行状态轻量探测器。
 *
 * - 仅做只读查询，**绝不暂停或干预投屏**；
 * - 全反射防御性调用，带最小查询间隔节流（1 秒），在非比亚迪车机或系统权限受限时记录原因并返回 `false`，零崩溃零阻塞。
 */
internal class BydPanoramaMonitor(context: Context) {
    private val app = context.applicationContext ?: context
    private val lock = Any()

    private var initialized = false
    private var device: Any? = null
    private var stateMethod: Method? = null
    private var lastQueryAt = 0L
    private var lastActive = false
    private var queryFailed = false
    private var loggedStateChange = false

    /** 查询当前 AVM 全景是否处于激活状态（带节流，可在任意后台线程调用）。 */
    fun isPanoramaActive(): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (now - lastQueryAt < QUERY_INTERVAL_MS && initialized) {
                return lastActive
            }
            lastQueryAt = now
            if (!initialized) {
                initLocked()
            }
            val inst = device ?: return false
            val method = stateMethod ?: return false
            val active = try {
                val raw = method.invoke(inst)
                when (raw) {
                    is Int -> raw > 0
                    is Boolean -> raw
                    else -> error("未知状态类型 ${raw?.javaClass?.name}")
                }
            } catch (e: Throwable) {
                if (!queryFailed) failure("查询", e)
                queryFailed = true
                return false
            }
            if (queryFailed) loggedStateChange = false
            queryFailed = false
            if (active != lastActive || !loggedStateChange) {
                BydResults.record(app, "全景应用", "AVM 查询成功 active=$active")
                if (active != lastActive) {
                    Log.i(TAG, if (active) "检测到比亚迪 AVM 全景已激活（保持投屏共存不中断）" else "检测到比亚迪 AVM 全景已退出")
                }
                loggedStateChange = true
                lastActive = active
            }
            return active
        }
    }

    @SuppressLint("PrivateApi")
    private fun initLocked() {
        initialized = true
        try {
            val clazz = Class.forName("android.hardware.bydauto.panorama.BYDAutoPanoramaDevice")
            val getInstance = clazz.getMethod("getInstance", Context::class.java)
            val inst = getInstance.invoke(null, app) ?: error("getInstance 返回空")
            val method = listOf("getPanoWorkState", "getPanoOutputState", "getPanoramaWorkState")
                .firstNotNullOfOrNull { name -> runCatching { clazz.getMethod(name) }.getOrNull() }
                ?: error("找不到状态方法，可见方法=${clazz.methods.map { it.name }.distinct()}")
            device = inst
            stateMethod = method
            Log.i(TAG, "比亚迪 AVM 全景状态监听已就绪（${method.name}）")
        } catch (e: Throwable) {
            failure("初始化", e)
            device = null
            stateMethod = null
        }
    }

    private fun failure(stage: String, e: Throwable) {
        BydResults.record(app, "全景应用", "$stage 失败 ${(e.cause ?: e).javaClass.simpleName}")
        val causes = generateSequence(e) { it.cause }.take(6).joinToString(" -> ") { "${it.javaClass.name}: ${it.message}" }
        Log.w(TAG, "AVM $stage 失败，保留拥塞保护：$causes")
    }

    private companion object {
        const val TAG = "CarO-BydPano"
        const val QUERY_INTERVAL_MS = 1_000L
    }
}
