package io.github.dongshull.caro.byd

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import io.github.dongshull.caro.platform.log.Log
import java.lang.reflect.Method

/**
 * 比亚迪 360 全景影像（AVM / `BYDAutoPanoramaDevice`）运行状态轻量探测器。
 *
 * - 仅做只读查询，**绝不暂停或干预投屏**；
 * - 全反射防御性调用，带最小查询间隔节流（1 秒），在非比亚迪车机或系统权限受限时静默返回 `false`，零崩溃零阻塞。
 */
internal class BydPanoramaMonitor(context: Context) {
    private val app = context.applicationContext ?: context
    private val lock = Any()

    private var initialized = false
    private var device: Any? = null
    private var stateMethod: Method? = null
    private val policy = BydPanoramaPolicy()

    /** 查询当前 AVM 全景是否处于激活状态（带节流，可在任意后台线程调用）。 */
    fun isPanoramaActive(): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            policy.cachedIfThrottled(now)?.let { return it }
            if (!initialized) {
                initLocked()
            }
            val inst = device
            val method = stateMethod
            val raw = if (inst != null && method != null) {
                runCatching { method.invoke(inst) }.getOrNull()
            } else {
                null
            }
            val update = policy.recordQueryResult(now, raw)
            if (update.stateChanged) {
                Log.i(TAG, if (update.active) "检测到比亚迪 AVM 全景已激活（保持投屏共存不中断）" else "检测到比亚迪 AVM 全景已退出")
            }
            return update.active
        }
    }

    @SuppressLint("PrivateApi")
    private fun initLocked() {
        initialized = true
        try {
            val clazz = Class.forName("android.hardware.bydauto.panorama.BYDAutoPanoramaDevice")
            val getInstance = clazz.getMethod("getInstance", Context::class.java)
            val inst = getInstance.invoke(null, app) ?: return
            val method = listOf("getPanoWorkState", "getPanoOutputState", "getPanoramaWorkState")
                .firstNotNullOfOrNull { name -> runCatching { clazz.getMethod(name) }.getOrNull() }
                ?: return
            device = inst
            stateMethod = method
            Log.i(TAG, "比亚迪 AVM 全景状态监听已就绪（${method.name}）")
        } catch (_: Throwable) {
            device = null
            stateMethod = null
        }
    }

    private companion object {
        const val TAG = "CarO-BydPano"
    }
}
