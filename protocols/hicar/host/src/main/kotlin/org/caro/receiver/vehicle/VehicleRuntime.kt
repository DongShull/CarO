package org.caro.receiver.vehicle

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.caro.receiver.CaroApp
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.vehicleui.VehicleUiPlugins
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.vehicle.api.Vehicle
import org.caro.receiver.vehicle.api.VehicleChoice
import org.caro.receiver.vehicle.api.GENERIC_VEHICLE_ID
import org.caro.receiver.vehicle.api.VehicleFingerprint
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleSelector
import org.caro.receiver.vehicle.api.VehicleProvider
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.vehicle.api.VehicleSettingDefaults
import java.util.ServiceLoader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private object GenericVehicleLookup {
    val instance: org.caro.receiver.vehicle.api.Vehicle by lazy {
        runCatching {
            val clazz = Class.forName("org.caro.receiver.vehicle.api.GenericVehicle")
            clazz.getField("INSTANCE").get(null) as org.caro.receiver.vehicle.api.Vehicle
        }.getOrElse { LocalGenericVehicle }
    }
}

private object LocalGenericVehicle : org.caro.receiver.vehicle.api.Vehicle {
    override val identity: org.caro.receiver.vehicle.api.VehicleIdentity = object : org.caro.receiver.vehicle.api.VehicleIdentity {
        override val id: String = org.caro.receiver.vehicle.api.GENERIC_VEHICLE_ID
        override val displayName: String = "通用安卓"
        override val detected: Boolean = true
        override fun defaultOf(setting: org.caro.receiver.vehicle.api.VehicleSetting): Boolean? = null
    }
    override val display: org.caro.receiver.vehicle.api.VehicleDisplay? = null
    override val wheelKeys: org.caro.receiver.vehicle.api.VehicleWheelKeys? = null
    override val accessibility: org.caro.receiver.vehicle.api.AccessibilityKeepAlive? = null
    override val signals: org.caro.receiver.vehicle.api.VehicleSignals? = null
    override val outputs: org.caro.receiver.vehicle.api.VehicleOutputs? = null
    override val lifecycle: org.caro.receiver.vehicle.api.VehicleLifecycle? = null
    override val network: org.caro.receiver.vehicle.api.VehicleNetwork? = null
    override val identityProvider: org.caro.receiver.vehicle.api.VehicleIdentityProvider =
        object : org.caro.receiver.vehicle.api.VehicleIdentityProvider {
            override val vehicleId: String = org.caro.receiver.vehicle.api.GENERIC_VEHICLE_ID
            override fun classInfo(): org.caro.receiver.vehicle.api.VehicleClassInfo =
                org.caro.receiver.vehicle.api.VehicleClassInfo.of(
                    board = runCatching { android.os.Build.BOARD }.getOrNull(),
                    hardware = runCatching { android.os.Build.HARDWARE }.getOrNull(),
                    model = runCatching { android.os.Build.MODEL }.getOrNull(),
                )
        }
    override fun toString(): String = "GenericVehicle"
}

/**
 * 车型运行时：按指纹（加设置手动覆盖）挑出当前车型的适配实例，进程内选一次。
 *
 * 底座里所有需要车型能力的地方都从这里拿 [Vehicle]，不直接引用任何车型类；拿不到的能力是 `null`，
 * 按「不支持」处理。没有车型适配时是 [GenericVehicleLookup.instance]（原生安卓，八组能力全部如实标缺）。
 */
internal object VehicleRuntime {
    private const val TAG = "CarO-App"

    /**
     * 编入包的车型适配全部经 ServiceLoader 发现（`META-INF/services/...VehicleProvider`），
     * 底座源码不点名任何车型；默认构建编入的模块由 `-Pcaro.vehicle` / settings.gradle.kts 决定。
     */
    private val providers: List<VehicleProvider> = run {
        val list = mutableListOf<VehicleProvider>()
        val seen = mutableSetOf<String>()
        val iterator = runCatching {
            ServiceLoader.load(VehicleProvider::class.java, VehicleRuntime::class.java.classLoader).iterator()
        }.onFailure {
            Log.w(TAG, "车型适配枚举失败，按通用安卓处理：${it.javaClass.simpleName}")
        }.getOrNull()
        if (iterator != null) {
            while (true) {
                val hasNext = try {
                    iterator.hasNext()
                } catch (e: Throwable) {
                    Log.w(TAG, "车型适配列表枚举异常，停止继续发现：${e.javaClass.simpleName}")
                    break
                }
                if (!hasNext) break
                val provider = try {
                    iterator.next()
                } catch (e: Throwable) {
                    Log.w(TAG, "车型适配插件构造失败，已跳过：${e.javaClass.simpleName}")
                    continue
                }
                val id = runCatching { provider.id }.getOrNull().orEmpty()
                if (id.isNotBlank() && seen.add(id)) list += provider
            }
        }
        list
    }

    /** 车型清单/覆盖变化时递增，界面按它重组（手动改车型后设置页立即跟着换）。 */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    data class VehicleOption(val id: String, val displayName: String)

    /** 可手动选择的车型清单：自动识别、各编入车型、通用安卓兜底。 */
    fun options(): List<VehicleOption> = listOf(VehicleOption("", "自动识别")) +
        providers.map { VehicleOption(it.id, it.displayName) } +
        VehicleOption(GENERIC_VEHICLE_ID, "通用安卓")

    @Volatile
    private var resolved: VehicleChoice? = null

    @Volatile
    private var vehicle: Vehicle = GenericVehicleLookup.instance

    /** 当前车型；第一次调用时采集指纹、做选择并创建适配实例（线程安全，只创建一次）。 */
    fun current(context: Context): Vehicle {
        resolved?.let { return vehicle }
        synchronized(this) {
            resolved?.let { return vehicle }
            val app = context.applicationContext
            val choice = VehicleSelector.pick(providers, fingerprint(app), overrideId(app))
            val created = createVehicleFor(choice, CaroVehicleHost(app)) { message -> Log.w(TAG, message) }
            vehicle = created.vehicle
            resolved = created.choice
            VehicleUiPlugins.setActiveVehicle(vehicle.identity.id)
            return vehicle
        }
    }

    /** 当前车型，还没选过时返回 `null`（只想看一眼状态时不为此去创建适配实例）。 */
    fun currentIfResolved(): Vehicle? = if (resolved == null) null else vehicle

    /**
     * 手动改车型：写回既有 `vehicle_override` 设置（键名不变），旧车型先 teardown，再重建新车型并重跑
     * 新车型插件的 onAppStart；身份码车型分类与方控绑定由 [CaroApp.onVehicleSwitched] 即时刷新，
     * 最后通知界面重组（长/短身份码本身不变）。
     */
    fun setOverride(context: Context, vehicleId: String) {
        val app = context.applicationContext ?: context
        AppSettings(app).vehicleOverride = vehicleId.trim()
        val oldVehicle = synchronized(this) { resolved?.let { vehicle } }
        val next = switchVehicleHooks(
            oldVehicle = oldVehicle,
            oldPluginStop = { old -> VehicleUi.pluginFor(old.identity.id)?.onAppStop(app) },
            resetAndResolve = {
                synchronized(this) {
                    resolved = null
                    vehicle = GenericVehicleLookup.instance
                }
                VehicleUiPlugins.setActiveVehicle(null)
                current(app)
            },
            newPluginStart = { next -> VehicleUi.pluginFor(next.identity.id)?.onAppStart(app) },
            onResolved = { (app as? CaroApp)?.onVehicleSwitched() },
            logWarning = { message -> Log.w(TAG, message) },
        )
        check(next === vehicle) { "车型切换后实例不一致" }
        _version.value += 1
        logChoice(app)
    }

    /** 旧的车型适配实例是否已创建（手动切换前记录旧实例用）。 */
    internal fun currentResolved(): Vehicle? = synchronized(this) { resolved?.let { vehicle } }

    /** 选择结果（车型 id 与依据）；还没选过时先选。 */
    fun choice(context: Context): VehicleChoice {
        current(context)
        return checkNotNull(resolved)
    }

    /** 车型选择一行日志：选了谁、依据是什么。全量日志里车型相关新增日志只此一行。 */
    fun describeChoice(context: Context): String {
        val choice = choice(context)
        return "车型选择：${vehicle.identity.id}（${choice.reason}），车型=${vehicle.identity.displayName}"
    }

    fun logChoice(context: Context) {
        runCatching { Log.i(TAG, describeChoice(context)) }
    }

    /**
     * 一项车型联动开关的生效值：用户设置 > 车型默认 > 通用默认。
     * [userValue] 传 `null` 表示偏好文件里没有这个键（用户从没设置过）。
     */
    fun setting(context: Context, setting: VehicleSetting, userValue: Boolean?): Boolean =
        VehicleSettingDefaults.resolve(setting, userValue, current(context).identity.defaultOf(setting))

    /** 创建筛选出的车型适配；插件构造抛错时如实降级通用安卓并记日志，不崩。 */
    internal fun createVehicleFor(
        choice: VehicleChoice,
        host: VehicleHost,
        logWarning: (String) -> Unit,
    ): CreatedVehicle {
        val provider = choice.provider ?: return CreatedVehicle(GenericVehicleLookup.instance, choice)
        return try {
            val created = provider.create(host)
            if (created.identity.id.isBlank()) {
                logWarning("车型适配插件返回空车型标识，已降级通用安卓：id=${choice.id}")
                CreatedVehicle(GenericVehicleLookup.instance, VehicleChoice(GENERIC_VEHICLE_ID, null, "${VehicleSelector.REASON_GENERIC}（${choice.id} 适配无效）"))
            } else {
                CreatedVehicle(created, choice)
            }
        } catch (e: Throwable) {
            logWarning("车型适配插件构造失败，已降级通用安卓：id=${choice.id} 异常=${e.javaClass.simpleName}")
            CreatedVehicle(
                GenericVehicleLookup.instance,
                VehicleChoice(GENERIC_VEHICLE_ID, null, "${VehicleSelector.REASON_GENERIC}（${choice.id} 适配构造失败）"),
            )
        }
    }

    internal data class CreatedVehicle(val vehicle: Vehicle, val choice: VehicleChoice)

    /** 切换车型时的固定顺序：旧插件停止 -> 旧实例 teardown -> 解析新实例 -> 新插件 onAppStart -> 底座重绑。 */
    internal fun switchVehicleHooks(
        oldVehicle: Vehicle?,
        oldPluginStop: (Vehicle) -> Unit,
        resetAndResolve: () -> Vehicle,
        newPluginStart: (Vehicle) -> Unit,
        onResolved: (Vehicle) -> Unit,
        logWarning: (String) -> Unit,
    ): Vehicle {
        if (oldVehicle != null) {
            runCatching { oldPluginStop(oldVehicle) }
                .onFailure { logWarning("旧车型插件停止失败：${it.javaClass.simpleName}") }
            runCatching { oldVehicle.teardown() }
                .onFailure { logWarning("旧车型 teardown 失败：${it.javaClass.simpleName}") }
        }
        val next = resetAndResolve()
        runCatching { newPluginStart(next) }
            .onFailure { logWarning("新车型插件启动失败：${it.javaClass.simpleName}") }
        runCatching { onResolved(next) }
            .onFailure { logWarning("车型切换绑定刷新失败：${it.javaClass.simpleName}") }
        return next
    }

    /** 采集本机指纹：Build 字段 + 各车型声明的私有入口里本机实际能解析到的动作。 */
    private fun fingerprint(context: Context): VehicleFingerprint {
        val resolvable = providers.flatMap { it.detectionEntryActions }
            .filterTo(LinkedHashSet()) { resolvesAction(context, it) }
        return toFingerprint(
            BuildInfo(
                manufacturer = Build.MANUFACTURER.orEmpty(),
                brand = Build.BRAND.orEmpty(),
                model = Build.MODEL.orEmpty(),
                product = Build.PRODUCT.orEmpty(),
            ),
            resolvable,
        )
    }

    /** 只做指纹匹配与手动覆盖的选择，不创建适配实例（纯逻辑，单测用）。 */
    internal fun pick(build: BuildInfo, resolvable: Set<String>, overrideId: String?): VehicleChoice =
        VehicleSelector.pick(providers, toFingerprint(build, resolvable), overrideId)

    private fun toFingerprint(build: BuildInfo, resolvable: Set<String>): VehicleFingerprint = VehicleFingerprint(
        manufacturer = build.manufacturer,
        brand = build.brand,
        model = build.model,
        product = build.product,
        resolvableEntryActions = resolvable,
    )

    /** Build 字段的只读快照，便于在不碰安卓类的单测里构造指纹。 */
    internal data class BuildInfo(
        val manufacturer: String,
        val brand: String,
        val model: String,
        val product: String,
    )

    /** 设置里的手动指定：空串 = 不指定（按指纹）。改了要重启应用才生效。 */
    private fun overrideId(context: Context): String? = runCatching {
        AppSettings(context).vehicleOverride
    }.getOrNull()

    /** 当前上下文能不能解析到某个动作（与开机自启入口的解析方式一致）。 */
    private fun resolvesAction(context: Context, action: String): Boolean {
        val pm = context.packageManager
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(Intent(action), PackageManager.ResolveInfoFlags.of(0)) != null
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(Intent(action), 0) != null
            }
        } catch (_: RuntimeException) {
            false
        }
    }
}
