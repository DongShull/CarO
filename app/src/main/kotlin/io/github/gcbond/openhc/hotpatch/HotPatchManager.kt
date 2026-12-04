package io.github.gcbond.openhc.hotpatch

import android.content.Context
import android.content.Intent
import android.os.Process
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.MainActivity
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.core.hotpatch.HotPatchArchive
import io.github.gcbond.openhc.core.hotpatch.HotPatchCatalog
import io.github.gcbond.openhc.core.hotpatch.HotPatchCrypto
import io.github.gcbond.openhc.core.hotpatch.HotPatchDelta
import io.github.gcbond.openhc.core.hotpatch.HotPatchManifest
import io.github.gcbond.openhc.core.hotpatch.HotPatchPolicy
import io.github.gcbond.openhc.core.hotpatch.HotPatchSlotStore
import io.github.gcbond.openhc.host.CarOUiProvider
import io.github.gcbond.openhc.host.HiCarRuntimeProvider
import io.github.gcbond.openhc.host.HotPatchHostBridge
import io.github.gcbond.openhc.host.HotPatchModuleUi
import io.github.gcbond.openhc.host.HotPatchUiState
import io.github.gcbond.openhc.host.formatPatchVersion
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider
import io.github.gcbond.openhc.settings.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程级模块化热更总管（归属 [OpenHcApp]，实现 [HotPatchHostBridge]）：
 * - 冷启动阶段执行 `verifyAndRepairAll()`、加载各模块激活槽（`ui` / `hicar` / `carplay` / 未来 `carlink`，
 *   带 2 次崩溃自动回滚看门狗）；
 * - 支持双源清单拉取、差分合并失败自动回退全量包、Ed25519 验签 + SHA-256、投屏中只后台落非活动槽不中断画面、
 *   远端 `moduleDisable` 全局紧急停用、一键回滚旧槽与一键应急救砖重置。
 */
internal class HotPatchManager(private val app: OpenHcApp) : HotPatchHostBridge {
    private val rootDir = File(app.filesDir, "hotpatch")
    private val catalogCacheFile = File(rootDir, "catalog-cache.json")
    private val slotStore = HotPatchSlotStore(rootDir)
    private val initialized = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)

    private val loadedModules = LinkedHashMap<String, HotPatchDexLoader.LoadedModule>()

    @Volatile
    private var latestCatalog: HotPatchCatalog? = null

    private val _state = MutableStateFlow(HotPatchUiState())
    override val state: StateFlow<HotPatchUiState> = _state.asStateFlow()
    override val trustedKeyCount: Int get() = HotPatchKeyring.trustedPublicKeys().size

    /**
     * 应用冷启动时调用一次：
     * 1. 修复卸载残留指针 & 使上次投屏期间下载好的 `pendingSlot` 生效；
     * 2. 通过启动看门狗逐个加载本地已安装的激活槽模块（单个失败隔离跳过，绝不影响内置 HiCar）。
     */
    @Synchronized
    fun initializeAtStartup() {
        if (!initialized.compareAndSet(false, true)) return
        val repairNotes = runCatching { slotStore.verifyAndRepairAll() }.getOrElse { emptyList() }
        for (note in repairNotes) Log.i(TAG, note)

        val watchdogAlerts = ArrayList<String>()
        for (mod in slotStore.listModules()) {
            val decision = runCatching { slotStore.beginModuleLoad(mod.module) }.getOrNull() ?: continue
            decision.note?.let {
                Log.w(TAG, it)
                watchdogAlerts += it
            }
            val slot = decision.slotToLoad ?: continue
            val rec = decision.record ?: continue
            val file = slotStore.slotPatchFile(mod.module, slot, rec.fileName)
            if (!file.isFile) continue
            try {
                val loaded = HotPatchDexLoader.loadModule(
                    context = app,
                    slot = slot,
                    record = rec,
                    archiveBytes = file.readBytes(),
                    parentClassLoader = app.classLoader,
                )
                loadedModules[mod.module] = loaded
                slotStore.markModuleHealthy(mod.module)
            } catch (t: Throwable) {
                Log.w(TAG, "加载热更模块 ${mod.module} ${formatPatchVersion(rec.patchVersion)} 失败（已隔离，看门狗已记账）：${t.javaClass.simpleName}：${t.message}")
            }
        }

        val cachedSelfCheck = runCatching { HotPatchSelfCheck.loadCachedOrRun(app, rootDir, forceRefresh = false) }.getOrNull()
        _state.update {
            it.copy(
                selfCheck = cachedSelfCheck,
                watchdogNote = watchdogAlerts.joinToString("；").ifBlank { null },
            )
        }
        rebuildModuleList()
    }

    /** 返回已通过看门狗加载的核心界面提供者（`ui-v*.hcp`），未安装时为 null（主壳展示原生引导下载页）。 */
    @Synchronized
    fun loadedUiProvider(): CarOUiProvider? =
        loadedModules["ui"]?.uiProvider ?: loadedModules.values.firstNotNullOfOrNull { it.uiProvider }

    /** 返回已通过看门狗加载的华为 HiCar 运行时提供者（`hicar-v*.hcp`），未安装时为 null。 */
    @Synchronized
    fun loadedHiCarRuntimeProvider(): HiCarRuntimeProvider? =
        loadedModules["hicar"]?.hiCarProvider ?: loadedModules.values.firstNotNullOfOrNull { it.hiCarProvider }

    /** 返回已通过看门狗加载的热更扩展协议提供者列表（如 `carplay` / 未来 `carlink`）。 */
    @Synchronized
    fun loadedExtensionProviders(): List<ProjectionExtensionProvider> =
        loadedModules.values.flatMap { it.extensionProviders }

    /** 读取某个已加载模块热更下发的 JSON 配置（例如车型按键/音频适配配置）。 */
    @Synchronized
    override fun moduleConfigJson(module: String, fileName: String): String? =
        loadedModules[module]?.configFiles?.get(fileName)

    @Synchronized
    override fun isModuleLoaded(module: String): Boolean = loadedModules.containsKey(module)

    /** 主动或定时刷新车机启动自检报告（在后台线程执行，不阻塞 UI）。 */
    override fun refreshSelfCheck(force: Boolean) {
        Thread({
            val report = runCatching { HotPatchSelfCheck.loadCachedOrRun(app, rootDir, forceRefresh = force) }.getOrNull()
            if (report != null) {
                _state.update { it.copy(selfCheck = report) }
            }
        }, "OpenHC-HotPatchSelfCheck").apply { isDaemon = true }.start()
    }

    /** 拉取云端多模块补丁清单，自动同步全局停用总开关与黑名单状态，并刷新 UI 可更新列表。 */
    override fun checkForPatches(silent: Boolean) {
        if (!busy.compareAndSet(false, true)) return
        _state.update { it.copy(checking = true, notice = if (silent) it.notice else null, noticeWarn = false) }
        Thread({
            try {
                val safety = DrivingSafetyGate.inspect(app)
                if (silent && safety.drivingDetected) {
                    Log.i(TAG, "行车安全保护：检测到 ${safety.gearLabel}，跳过自动热更检查")
                    _state.update { it.copy(checking = false) }
                    return@Thread
                }
                val fetched = HotPatchDownloader.fetchCatalog(catalogCacheFile)
                latestCatalog = fetched.catalog
                applyRemoteKillSwitches(fetched.catalog)
                rebuildModuleList()
                val updatable = _state.value.modules.count { it.canUpdate }
                val note = when {
                    fetched.catalog.patches.isEmpty() -> "已连接 ${fetched.sourceLabel}，当前还没有发布在线热更补丁包"
                    updatable > 0 -> "发现 $updatable 个可热更模块（来源：${fetched.sourceLabel}）"
                    else -> "所有热更模块均已是最新（来源：${fetched.sourceLabel}）"
                }
                _state.update {
                    it.copy(
                        checking = false,
                        lastSource = fetched.sourceLabel,
                        notice = if (silent && updatable == 0) it.notice else note,
                        noticeWarn = false,
                    )
                }
            } catch (e: Exception) {
                val msg = "检查热更清单失败：${e.message ?: e.javaClass.simpleName}"
                Log.w(TAG, msg)
                _state.update {
                    it.copy(
                        checking = false,
                        notice = if (silent) it.notice else msg,
                        noticeWarn = !silent,
                    )
                }
            } finally {
                busy.set(false)
            }
        }, "OpenHC-HotPatchCheck").apply { isDaemon = true }.start()
    }

    /** 一键串行热更新全部可更新模块（供首页/设置主更新卡直接调用，无需系统覆盖安装）。 */
    override fun installAllUpdatable() {
        val targets = _state.value.updatableModules.map { it.module }
        if (targets.isEmpty()) {
            checkForPatches(silent = false)
            return
        }
        installModulesSequential(targets)
    }

    /** 下载、验签、按需差分合并并写入指定模块的非活动槽（支持依赖串行安装与投屏中安全互斥）。 */
    override fun installOrUpdate(moduleId: String, allowDowngrade: Boolean) {
        installModulesSequential(listOf(moduleId), allowDowngrade = allowDowngrade)
    }

    /** 按用户勾选的模块列表顺序安装（供首启引导页一次勾选 `ui` + `hicar` + `carplay` 按需下载）。 */
    override fun installModules(moduleIds: List<String>, allowDowngrade: Boolean) {
        val distinct = moduleIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinct.isEmpty()) return
        installModulesSequential(distinct, allowDowngrade = allowDowngrade)
    }

    private fun installModulesSequential(targetModuleIds: List<String>, allowDowngrade: Boolean = false) {
        val catalog = latestCatalog
        if (catalog == null) {
            _state.update { it.copy(notice = "请先点击「检查热更补丁」拉取最新清单", noticeWarn = true) }
            return
        }
        val selfCheck = _state.value.selfCheck ?: HotPatchSelfCheck.loadCachedOrRun(app, rootDir, forceRefresh = false)
        if (!selfCheck.canRunHotPatch) {
            _state.update {
                it.copy(
                    notice = "当前车机私有目录不可写或分区空间不足（${selfCheck.privateDirNote}），已自动降级禁用热更",
                    noticeWarn = true,
                )
            }
            return
        }
        if (!busy.compareAndSet(false, true)) return
        val primaryLabel = if (targetModuleIds.size == 1) targetModuleIds.first() else "${targetModuleIds.size} 个模块"
        _state.update { it.copy(downloadingModule = targetModuleIds.first(), downloadPercent = 0, notice = null, noticeWarn = false) }
        Thread({
            try {
                val installedVersions = slotStore.listModules().associate { it.module to (it.activeRecord?.patchVersion ?: 0) }.toMutableMap()
                val orderedAll = LinkedHashMap<String, HotPatchManifest>()
                for (moduleId in targetModuleIds) {
                    val plan = HotPatchPolicy.resolveInstallOrder(moduleId, catalog, installedVersions)
                    if (plan is HotPatchPolicy.DependencyPlan.Missing) {
                        _state.update { it.copy(notice = plan.reason, noticeWarn = true) }
                        return@Thread
                    }
                    for (m in (plan as HotPatchPolicy.DependencyPlan.Ready).orderedModules) {
                        orderedAll[m.module] = m
                    }
                }
                val env = currentShellEnv()
                val keys = HotPatchKeyring.trustedPublicKeys()
                val revoked = catalog.revokedKeys.toSet()
                val safety = DrivingSafetyGate.inspect(app)
                // 投屏进行中严禁切槽，仅落非活动槽等待冷启动生效。
                val activateNow = !safety.projectionActive

                for (manifest in orderedAll.values) {
                    _state.update { it.copy(downloadingModule = manifest.module, downloadPercent = 0) }
                    val localState = slotStore.readState(manifest.module)
                    val elig = HotPatchPolicy.evaluate(
                        manifest = manifest,
                        catalog = catalog,
                        env = env,
                        currentInstalledVersion = localState.activeRecord?.patchVersion ?: 0,
                        localFailedVersions = localState.failedVersions,
                        allowDowngrade = allowDowngrade,
                    )
                    if (elig is HotPatchPolicy.Eligibility.Blocked) {
                        throw IllegalStateException(elig.reason)
                    }
                    if (keys.isEmpty()) {
                        throw IllegalStateException("当前主壳未配置内置 Ed25519 信任公钥，无法校验远端补丁签名")
                    }
                    val sigResult = HotPatchCrypto.verifyManifestSignature(manifest, keys, revoked)
                    if (sigResult is HotPatchCrypto.VerifyResult.Invalid) {
                        throw IllegalStateException("安全验签拦截：${sigResult.reason}")
                    }

                    val patchBytes = fetchOrApplyDeltaBytes(manifest)
                    // 写入前预做一次内存解包校验（确保不含 .so、无路径穿越、解密正常）
                    val aesKey = if (manifest.encrypted) {
                        val frag = HotPatchKeyring.shellAesSecretFragment()
                            ?: throw IllegalStateException("主壳缺少解密密钥片")
                        HotPatchCrypto.deriveAesKey(frag, manifest.encryptionSalt.orEmpty())
                    } else {
                        null
                    }
                    HotPatchArchive.unpackInMemory(patchBytes, expectedModule = manifest.module, aesKey32 = aesKey)

                    slotStore.stagePatch(manifest, patchBytes, activateImmediately = activateNow)
                    installedVersions[manifest.module] = manifest.patchVersion
                    Log.i(
                        TAG,
                        "模块 ${manifest.module} ${formatPatchVersion(manifest.patchVersion)} 已写入非活动槽（立即切槽=$activateNow，投屏活跃=${safety.projectionActive}）",
                    )
                }

                rebuildModuleList()
                val doneMsg = if (activateNow) {
                    "$primaryLabel 热更已写入新槽位，点击「立即重启生效」即可完成更新（无需覆盖安装）"
                } else {
                    "检测到正在投屏：$primaryLabel 已静默下载到备槽，绝不打断当前画面，下次冷启动自动生效"
                }
                _state.update {
                    it.copy(
                        notice = doneMsg,
                        noticeWarn = false,
                        pendingColdRestart = true,
                    )
                }
            } catch (e: Exception) {
                val msg = "热更 $primaryLabel 失败：${e.message ?: e.javaClass.simpleName}"
                Log.w(TAG, msg)
                _state.update { it.copy(notice = msg, noticeWarn = true) }
            } finally {
                _state.update { it.copy(downloadingModule = null, downloadPercent = 0) }
                busy.set(false)
            }
        }, "OpenHC-HotPatchInstall").apply { isDaemon = true }.start()
    }

    /**
     * 一键冷重启应用使新热更 A/B 槽位立即生效（投屏活跃期间拒绝重启并提示用户，绝不打断投屏画面）。
     */
    override fun restartAppNow(context: Context): Boolean {
        val safety = DrivingSafetyGate.inspect(app)
        if (safety.projectionActive) {
            _state.update {
                it.copy(
                    notice = "当前正在投屏中，已拦截立即重启以防中断画面；请停止投屏后再重启生效",
                    noticeWarn = true,
                )
            }
            return false
        }
        Log.i(TAG, "用户确认一键冷重启应用，准备激活新热更槽位")
        val launch = Intent(context.applicationContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        context.applicationContext.startActivity(launch)
        Process.killProcess(Process.myPid())
        return true
    }

    /** 优先拉取差分包并本地合并；差分不可用或合并失败时自动无缝回退拉取全量 `.hcp`。 */
    private fun fetchOrApplyDeltaBytes(manifest: HotPatchManifest): ByteArray {
        val modDir = slotStore.moduleDir(manifest.module)
        val activePair = slotStore.readActivePatchBytes(manifest.module)
        val deltaSha = manifest.deltaSha256
        val canTryDelta = activePair != null &&
            manifest.deltaBase != null &&
            activePair.first.patchVersion == manifest.deltaBase &&
            !deltaSha.isNullOrBlank() &&
            (!manifest.deltaGiteeUrl.isNullOrBlank() || !manifest.deltaDownloadUrl.isNullOrBlank())

        if (canTryDelta) {
            val deltaUrls = buildDownloadCandidates(manifest.deltaGiteeUrl, manifest.deltaDownloadUrl)
            try {
                val deltaBytes = HotPatchDownloader.downloadVerifiedBytes(
                    urls = deltaUrls,
                    samePartitionDir = modDir,
                    partName = ".${manifest.patchId}.hcd.part",
                    expectedSha256 = deltaSha!!,
                ) { done, total ->
                    if (total > 0L) _state.update { it.copy(downloadPercent = ((done * 100L) / total).toInt().coerceIn(0, 99)) }
                }
                val merged = HotPatchDelta.applyDelta(activePair!!.second, deltaBytes)
                if (HotPatchCrypto.sha256Hex(merged).equals(manifest.sha256, ignoreCase = true)) {
                    Log.i(TAG, "模块 ${manifest.module} 差分合并成功（差分 ${deltaBytes.size}B → 完整 ${merged.size}B）")
                    return merged
                }
            } catch (e: Exception) {
                Log.w(TAG, "差分合并失败，自动回退拉取全量补丁包：${e.message}")
            }
        }

        val fullUrls = buildDownloadCandidates(manifest.giteeUrl, manifest.downloadUrl)
        return HotPatchDownloader.downloadVerifiedBytes(
            urls = fullUrls,
            samePartitionDir = modDir,
            partName = ".${manifest.patchId}.hcp.part",
            expectedSha256 = manifest.sha256,
        ) { done, total ->
            if (total > 0L) _state.update { it.copy(downloadPercent = ((done * 100L) / total).toInt().coerceIn(0, 99)) }
        }
    }

    private fun buildDownloadCandidates(giteeUrl: String?, githubUrl: String?): List<Pair<String, String>> = buildList {
        giteeUrl?.takeIf { it.isNotBlank() }?.let { add("Gitee 国内源" to it) }
        val gh = githubUrl?.takeIf { it.isNotBlank() }
        val proxyOrigin = BuildConfig.UPDATE_PROXY_ORIGIN.trimEnd('/')
        if (gh != null && proxyOrigin.isNotEmpty()) {
            add("GitHub 加速代理" to "$proxyOrigin/$gh")
        }
        if (gh != null) add("GitHub 直连" to gh)
    }

    /** 手动回滚某个模块到上一个稳定槽位。 */
    override fun rollbackModule(moduleId: String) {
        val rolled = slotStore.rollbackToBackupSlot(moduleId)
        rebuildModuleList()
        if (rolled != null) {
            val ver = rolled.activeRecord?.patchVersion ?: 0
            val verLabel = formatPatchVersion(ver)
            Log.i(TAG, "用户手动回滚模块 $moduleId 至 ${rolled.activeSlot?.dirName}（$verLabel）")
            _state.update {
                it.copy(
                    notice = "已将模块 $moduleId 切回上一稳定槽（$verLabel），下次重启生效",
                    noticeWarn = false,
                    pendingColdRestart = true,
                )
            }
        } else {
            _state.update { it.copy(notice = "模块 $moduleId 没有可用的备份槽位", noticeWarn = true) }
        }
    }

    /** 应急救砖（对应方案 §8）：一键清空全部热更补丁槽位，回退到纯净初始壳内置引导页。 */
    override fun emergencyResetAll() {
        synchronized(this) {
            loadedModules.clear()
        }
        slotStore.resetAllModules()
        latestCatalog = null
        rebuildModuleList()
        Log.w(TAG, "应急救砖已执行：全部热更补丁槽位已清空，回滚至纯净内置壳状态")
        _state.update {
            it.copy(
                notice = "已清空全部热更补丁并回滚至纯净内置壳，下次重启生效",
                noticeWarn = false,
                pendingColdRestart = true,
                watchdogNote = null,
            )
        }
    }

    private fun applyRemoteKillSwitches(catalog: HotPatchCatalog) {
        val localModules = slotStore.listModules()
        for (mod in localModules) {
            val remoteForMod = catalog.patches.filter { it.module == mod.module }
            val activeVer = mod.activeRecord?.patchVersion
            val shouldDisable = mod.module in catalog.disabledModules ||
                remoteForMod.any { it.moduleDisable } ||
                (activeVer != null && remoteForMod.any { it.patchVersion == activeVer && it.blacklisted })
            if (shouldDisable != mod.disabledByRemote) {
                slotStore.setRemoteDisabled(mod.module, shouldDisable)
                if (shouldDisable) {
                    Log.w(TAG, "远端总开关或黑名单已停用本地模块 ${mod.module}（下次重启回退壳内置版）")
                }
            }
        }
    }

    private fun rebuildModuleList() {
        val localMap = slotStore.listModules().associateBy { it.module }
        val catalog = latestCatalog
        val remoteByModule = LinkedHashMap<String, HotPatchManifest>()
        if (catalog != null) {
            for (p in catalog.patches) {
                val cur = remoteByModule[p.module]
                if (cur == null || p.patchVersion > cur.patchVersion) {
                    remoteByModule[p.module] = p
                }
            }
        }
        val allIds = (localMap.keys + remoteByModule.keys).distinct().sortedWith(
            compareBy<String>({ moduleDisplayOrder(it) }, { it }),
        )
        val env = currentShellEnv()
        val uiList = allIds.map { id ->
            val local = localMap[id]
            val remote = remoteByModule[id]
            val activeVer = local?.activeRecord?.patchVersion ?: 0
            val activeSlotLabel = local?.activeSlot?.dirName ?: "未安装（按需下载）"
            val backupVer = local?.backupSlot?.let { local.recordOf(it)?.patchVersion }
            val pendingVer = local?.pendingSlot?.let { local.recordOf(it)?.patchVersion }
            val elig = if (remote != null && catalog != null) {
                HotPatchPolicy.evaluate(
                    manifest = remote,
                    catalog = catalog,
                    env = env,
                    currentInstalledVersion = activeVer,
                    localFailedVersions = local?.failedVersions.orEmpty(),
                )
            } else {
                null
            }
            val canUpdate = elig is HotPatchPolicy.Eligibility.Eligible
            val requiresShellUpgrade = (elig as? HotPatchPolicy.Eligibility.Blocked)?.requiresShellUpgrade == true
            val isLoaded = isModuleLoaded(id)
            val statusText = when {
                local?.disabledByRemote == true -> "已被云端紧急停用"
                pendingVer != null -> "新版本 ${formatPatchVersion(pendingVer)} 已就绪，重启后立即生效"
                canUpdate && remote != null -> if (activeVer == 0) {
                    "尚未安装，可按需下载 ${formatPatchVersion(remote.patchVersion)}"
                } else {
                    "可热更至 ${formatPatchVersion(remote.patchVersion)}（免重装）"
                }
                elig is HotPatchPolicy.Eligibility.Blocked -> elig.reason
                activeVer > 0 -> "当前运行热更补丁 ${formatPatchVersion(activeVer)}（$activeSlotLabel）"
                else -> "尚未安装，可按需从云端下载"
            }
            HotPatchModuleUi(
                module = id,
                activeSlotLabel = activeSlotLabel,
                activeVersion = activeVer,
                backupVersion = backupVer,
                pendingVersion = pendingVer,
                remoteVersion = remote?.patchVersion,
                remoteSummary = remote?.summary.orEmpty(),
                statusText = statusText,
                canUpdate = canUpdate,
                canRollback = backupVer != null,
                disabledByRemote = local?.disabledByRemote == true,
                requiresShellUpgrade = requiresShellUpgrade,
                loaded = isLoaded,
            )
        }
        _state.update { it.copy(modules = uiList) }
    }

    private fun moduleDisplayOrder(id: String): Int = when (id.lowercase()) {
        "ui" -> 0
        "hicar" -> 1
        "carplay" -> 2
        "carlink" -> 3
        else -> 10
    }

    private fun currentShellEnv(): HotPatchPolicy.ShellEnvironment =
        HotPatchPolicy.ShellEnvironment(
            shellVersionCode = BuildConfig.VERSION_CODE,
            shellMaxModuleProto = HotPatchKeyring.SHELL_MAX_MODULE_PROTO,
            boardId = HotPatchKeyring.boardIdentifier(),
            deviceFingerprintHash = HotPatchKeyring.deviceFingerprintHash(app),
        )

    override fun maybeAutoCheckOnStartup() {
        if (!BuildConfig.INCLUDE_UPDATER) return
        if (!AppSettings(app).hotPatchAutoCheck) return
        if (HotPatchKeyring.trustedPublicKeys().isEmpty()) return
        checkForPatches(silent = true)
    }

    private companion object {
        const val TAG = "OpenHC-HotPatch"
    }
}
