package org.caro.receiver.vehicle

import org.caro.receiver.identity.relabelVehicle
import org.caro.receiver.vehicle.api.AccessibilityKeepAlive
import org.caro.receiver.vehicle.api.AppYieldOutput
import org.caro.receiver.vehicle.api.CallPopupShield
import org.caro.receiver.vehicle.api.ClusterSongOutput
import org.caro.receiver.vehicle.api.GENERIC_VEHICLE_ID
import org.caro.receiver.vehicle.api.GenericVehicle
import org.caro.receiver.vehicle.api.Vehicle
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleAdbConnection
import org.caro.receiver.vehicle.api.VehicleChoice
import org.caro.receiver.vehicle.api.VehicleClassInfo
import org.caro.receiver.vehicle.api.VehicleDisplay
import org.caro.receiver.vehicle.api.VehicleFingerprint
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleIdentity
import org.caro.receiver.vehicle.api.VehicleLifecycle
import org.caro.receiver.vehicle.api.VehicleLog
import org.caro.receiver.vehicle.api.VehicleNetwork
import org.caro.receiver.vehicle.api.VehicleOutputs
import org.caro.receiver.vehicle.api.VehicleProvider
import org.caro.receiver.vehicle.api.VehicleSelector
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.vehicle.api.VehicleSignals
import org.caro.receiver.vehicle.api.VehicleWheelKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 回归：手动切换车型必须旧车型 teardown + 新车型 onAppStart 重跑；车型适配插件构造抛错时降级通用安卓并记日志。
 */
class VehicleSwitchFallbackTest {

    private class FakeVehicle(
        override val identity: VehicleIdentity,
        private val onTeardown: () -> Unit = {},
    ) : Vehicle {
        override val display: VehicleDisplay? = null
        override val wheelKeys: VehicleWheelKeys? = null
        override val accessibility: AccessibilityKeepAlive? = null
        override val signals: VehicleSignals? = null
        override val outputs: VehicleOutputs? = null
        override val lifecycle: VehicleLifecycle? = null
        override val network: VehicleNetwork? = null
        override fun teardown() = onTeardown()
    }

    private val fakeIdentity = object : VehicleIdentity {
        override val id: String = "fake"
        override val displayName: String = "测试车型"
        override val detected: Boolean = true
        override fun defaultOf(setting: VehicleSetting): Boolean? = null
    }

    private val host = object : VehicleHost {
        override val applicationContext: Any = Any()
        override val adb: VehicleAdbChannel = object : VehicleAdbChannel {
            override fun open(connectTimeoutMillis: Int): VehicleAdbConnection? = null
        }
        override val log: VehicleLog = VehicleLog { _, _ -> }
        override fun onVehicleSettingChanged(setting: VehicleSetting, enabled: Boolean) {}
    }

    @Test
    fun providerCreateFailureFallsBackToGenericAndLogs() {
        val throwingProvider = object : VehicleProvider {
            override val id: String = "broken"
            override val displayName: String = "坏插件"
            override fun matches(fingerprint: VehicleFingerprint): Boolean = true
            override fun create(host: VehicleHost): Vehicle = throw IllegalStateException("synthetic constructor failure")
        }
        val logs = mutableListOf<String>()
        val created = VehicleRuntime.createVehicleFor(
            VehicleChoice("broken", throwingProvider, VehicleSelector.REASON_FINGERPRINT),
            host,
            logs::add,
        )
        assertSame(GenericVehicle, created.vehicle)
        assertEquals(GENERIC_VEHICLE_ID, created.choice.id)
        assertNull(created.choice.provider)
        assertTrue(created.choice.reason.contains("broken"))
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("IllegalStateException"), logs.single())
        assertTrue(logs.single().contains("broken"), logs.single())
    }

    @Test
    fun switchingVehicleRunsOldTeardownThenNewPluginStart() {
        val events = mutableListOf<String>()
        val old = FakeVehicle(fakeIdentity) { events += "teardown" }
        val fresh = FakeVehicle(fakeIdentity)
        val returned = VehicleRuntime.switchVehicleHooks(
            oldVehicle = old,
            oldPluginStop = { events += "stop" },
            resetAndResolve = { events += "resolve"; fresh },
            newPluginStart = { events += "start" },
            onResolved = { events += "resolved" },
            logWarning = { events += "warn:$it" },
        )
        assertSame(fresh, returned)
        assertEquals(listOf("stop", "teardown", "resolve", "start", "resolved"), events)
    }

    @Test
    fun switchingVehicleStillResolvesNewAndLogsWhenHooksThrow() {
        val events = mutableListOf<String>()
        val old = FakeVehicle(fakeIdentity) { error("synthetic teardown failure") }
        val fresh = FakeVehicle(fakeIdentity)
        val returned = VehicleRuntime.switchVehicleHooks(
            oldVehicle = old,
            oldPluginStop = { error("synthetic stop failure") },
            resetAndResolve = { events += "resolve"; fresh },
            newPluginStart = { error("synthetic start failure") },
            onResolved = { events += "resolved" },
            logWarning = { events += "warn:$it" },
        )
        assertSame(fresh, returned)
        assertEquals(listOf("resolve", "resolved"), events.filterNot { it.startsWith("warn:") })
        assertEquals(3, events.count { it.startsWith("warn:") })
        assertTrue(events.any { it.contains("旧车型插件停止失败：IllegalStateException") })
        assertTrue(events.any { it.contains("旧车型 teardown 失败：IllegalStateException") })
        assertTrue(events.any { it.contains("新车型插件启动失败：IllegalStateException") })
    }

    @Test
    fun identityRelabelOnVehicleSwitchKeepsLongAndShortIds() {
        val code = org.caro.receiver.platform.identity.CaroIdentityCode.compute(
            org.caro.receiver.platform.identity.CaroIdentityCode.Materials(serial = "SN-ABC-123"),
        )
        val before = org.caro.receiver.identity.DeviceIdentitySnapshot(
            code = code,
            vehicleId = "generic",
            vehicleClass = VehicleClassInfo.of("b", "h", "m"),
        )
        val after = before.relabelVehicle("byd-dilink3", VehicleClassInfo.of("dilink", "vendor", "dilink4"))
        assertEquals(before.longId, after.longId)
        assertEquals(before.shortId, after.shortId)
        assertEquals(before.code, after.code)
        assertEquals("byd-dilink3", after.vehicleId)
        assertEquals("dilink/vendor/dilink4", after.vehicleClass.summary)
    }
}
