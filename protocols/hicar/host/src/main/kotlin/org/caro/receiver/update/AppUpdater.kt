package org.caro.receiver.update

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import org.caro.receiver.protocol.hicar.host.BuildConfig
import org.caro.receiver.SystemIntents
import org.caro.receiver.diagnostics.RetryCounter
import org.caro.receiver.platform.log.Log
import org.caro.receiver.update.AppUpdateLogic.CheckFormat
import org.caro.receiver.update.AppUpdateLogic.DownloadRoute
import org.caro.receiver.update.AppUpdateLogic.ReleaseInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
internal sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String,
        val checkedAtMillis: Long,
        val route: DownloadRoute,
        val release: ReleaseInfo? = null,
    ) : UpdateState()

    data class Available(
        val release: ReleaseInfo,
        val route: DownloadRoute,
    ) : UpdateState()

    data class Downloading(
        val release: ReleaseInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val route: DownloadRoute,
    ) : UpdateState()

    data class ReadyToInstall(
        val release: ReleaseInfo,
        val apkPath: String,
        val route: DownloadRoute,
        val verifiedSha256: Boolean,
        val exportedPublicPath: String? = null,
        val installHint: String? = null,
        val installingViaSession: Boolean = false,
    ) : UpdateState()

    data class Failed(
        val message: String,
        val release: ReleaseInfo? = null,
    ) : UpdateState()
}

/**
 * 应用内版本检查与覆盖安装器：
 * - 检查更新与下载安装包均仅使用 Gitee 国内直连镜像通道（`README.md` + raw/master APK 直链）；
 * - 下载到私有 `cache/updates/` 目录并校对 SHA-256，安装采用四级兼容通道：
 *   1. `ACTION_VIEW` + [FileProvider]（标准安卓）；
 *   2. `ACTION_INSTALL_PACKAGE` + [FileProvider]（部分旧车机 ROM 仅监听该动作）；
 *   3. `PackageInstaller.Session` 官方会话接口（绕过 `ACTION_VIEW` / `FileProvider` 限制）；
 *   4. 自动导出到公共「下载/CarO」目录并支持一键打开车机自带「文件管理」点击安装（适配比亚迪 DiLink 等禁止第三方应用直接调起安装器的车机）。
 */
internal object AppUpdater {
    private const val TAG = "CarO-Update"
    private const val UPDATES_DIR = "updates"
    private const val PUBLIC_DOWNLOAD_SUBDIR = "CarO"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val GITEE_CONNECT_TIMEOUT_MS = 8_000
    private const val GITEE_READ_TIMEOUT_MS = 15_000
    private const val MAX_REDIRECTS = 6
    private const val PROGRESS_INTERVAL_MS = 120L
    private const val MAX_META_BYTES = 512 * 1024
    private const val MAX_APK_BYTES = 200L * 1024 * 1024
    private const val DOWNLOAD_ROUTE_MAX_RETRIES = 2
    private const val DOWNLOAD_RETRY_BASE_MS = 1_000L
    private const val DOWNLOAD_RETRY_MAX_MS = 4_000L

    private val defaultChannel = AppUpdateLogic.parseChannelConfig(
        giteeOwner = BuildConfig.GITEE_MIRROR_OWNER,
        giteeRepo = BuildConfig.GITEE_MIRROR_REPO,
        testChannel = BuildConfig.TEST_CHANNEL,
    )

    private const val CHANNEL_PREFS = "caro_update"
    private const val CHANNEL_KEY = "test_channel"
    private val selectedChannel = MutableStateFlow(defaultChannel)
    val channel: StateFlow<AppUpdateLogic.ChannelConfig> = selectedChannel.asStateFlow()
    val channelConfig get() = channel.value

    /** 先恢复用户选择，再允许网络监听器触发首次检查。 */
    fun restoreChannel(context: Context) {
        val prefs = context.getSharedPreferences(CHANNEL_PREFS, Context.MODE_PRIVATE)
        selectedChannel.value = defaultChannel.copy(
            testChannel = prefs.getBoolean(CHANNEL_KEY, defaultChannel.testChannel),
        )
    }

    @Synchronized
    fun selectChannel(context: Context, testChannel: Boolean) {
        if (!BuildConfig.INCLUDE_UPDATER || channelConfig.testChannel == testChannel) return
        if (checking.get() || downloading.get() || sessionInstalling.get()) return
        context.getSharedPreferences(CHANNEL_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(CHANNEL_KEY, testChannel).apply()
        mutableState.value = UpdateState.Idle
        selectedChannel.value = defaultChannel.copy(testChannel = testChannel)
        checkNow()
    }

    private val mutableState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = mutableState.asStateFlow()

    private val checking = AtomicBoolean(false)
    private val downloading = AtomicBoolean(false)
    private val sessionInstalling = AtomicBoolean(false)

    @Volatile
    private var downloadCancel: AtomicBoolean? = null

    /** 进入设置页时若尚未检查过，后台自动静默查一次。 */
    @Synchronized
    fun checkIfNeeded() {
        if (!BuildConfig.INCLUDE_UPDATER) return
        if (mutableState.value !is UpdateState.Idle) return
        checkNow()
    }

    /** 主动向 Gitee 镜像检查最新版本。 */
    @Synchronized
    fun checkNow() {
        if (!BuildConfig.INCLUDE_UPDATER) return
        if (downloading.get()) return
        if (!checking.compareAndSet(false, true)) return
        mutableState.value = UpdateState.Checking
        Thread({
            try {
                performCheck()
            } finally {
                checking.set(false)
            }
        }, "CarO-UpdateCheck").apply {
            isDaemon = true
            start()
        }
    }

    /** 从 Gitee 镜像直连下载指定版本 APK。 */
    @Synchronized
    fun download(context: Context, release: ReleaseInfo) {
        if (checking.get() || release.channel != channelConfig.channel) return
        if (!BuildConfig.INCLUDE_UPDATER) return
        if (!downloading.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        val cancel = AtomicBoolean(false)
        downloadCancel = cancel
        mutableState.value = UpdateState.Downloading(
            release = release,
            downloadedBytes = 0L,
            totalBytes = release.apkSizeBytes,
            route = DownloadRoute.GITEE,
        )
        Thread({
            try {
                performDownload(app, release, cancel)
            } finally {
                downloadCancel = null
                downloading.set(false)
            }
        }, "CarO-UpdateDownload").apply {
            isDaemon = true
            start()
        }
    }

    fun cancelDownload() {
        downloadCancel?.set(true)
    }

    /** 安卓 8.0 起本应用是否已获「安装未知应用」权限。 */
    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || try {
            context.packageManager.canRequestPackageInstalls()
        } catch (_: RuntimeException) {
            false
        }

    /**
     * 当前车型是否限制「安装未知应用」页（由车型 UI 插件按车型提供；未知/generic 设备走通用安卓流程）。
     * 原 DiLink 逻辑（指纹关键字 + 自启引导入口）已收进车型模块，底座不再内置任何车型判断。
     */
    fun isRestrictedInstaller(context: Context): Boolean =
        org.caro.receiver.vehicle.VehicleUi.plugin(context)
            ?.installerUi(org.caro.receiver.vehicle.VehicleUi.host(context))
            ?.restrictedInstaller == true

    /**
     * 打开本应用「允许安装未知应用」系统授权页的候选 Intent 链（与悬浮窗权限一致，不加 `FLAG_ACTIVITY_NEW_TASK`，
     * 防止 `StartActivityForResult` 立即返回导致无法跳页或回来不刷新）：
     * - 比亚迪 DiLink 车机会拦截 `ACTION_MANAGE_UNKNOWN_APP_SOURCES` 并弹出「多媒体不支持这个操作」，
     *   因此比亚迪车机跳过该动作，直接打开「应用详情」或安全设置；且更新弹窗始终允许直接点「立即覆盖安装」拉起系统安装器。
     * - 其他安卓 8.0+ 车机按「专属未知来源页 → 全部未知来源列表 → 本应用系统详情页 → 安全设置」依次回退。
     */
    fun unknownSourcesIntents(context: Context): List<Intent> {
        val pkgUri = Uri.fromParts("package", context.packageName, null)
        val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        val security = Intent(Settings.ACTION_SECURITY_SETTINGS)
        if (isRestrictedInstaller(context)) {
            return listOf(appDetails, security)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            listOf(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri),
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
                appDetails,
                security,
            )
        } else {
            listOf(security, appDetails)
        }
    }

    /** 兼容旧调用：返回首选的「允许安装未知应用」授权页 Intent（不带 `FLAG_ACTIVITY_NEW_TASK`）。 */
    fun unknownSourcesIntent(context: Context): Intent = unknownSourcesIntents(context).first()

    /** 当前车机是否存在任意可打开的「允许安装未知应用」或应用详情授权页。 */
    fun canOpenUnknownSourcesSettings(context: Context): Boolean = try {
        unknownSourcesIntents(context).any { it.resolveActivity(context.packageManager) != null }
    } catch (_: Exception) {
        false
    }

    /**
     * 四级兼容调起安装：
     * 1) `ACTION_VIEW` + FileProvider（附带 ClipData 与显式 URI 授权）；
     * 2) `ACTION_INSTALL_PACKAGE` + FileProvider；
     * 3) `PackageInstaller.Session` 官方会话接口（不依赖 `ACTION_VIEW` / `FileProvider`）；
     * 4) 若三路均被车机拦截，自动导出 APK 到公共「下载/CarO」目录，供车机自带文件管理点击安装。
     */
    fun launchInstaller(context: Context, apkPath: String): Boolean {
        val ready = mutableState.value as? UpdateState.ReadyToInstall ?: return false
        if (!ready.verifiedSha256 || ready.apkPath != apkPath || ready.release.channel != channelConfig.channel) return false
        val file = File(apkPath)
        if (!file.isFile || file.length() <= 0L) {
            updateReadyState { it.copy(installHint = "安装包文件不存在，请重新下载。") }
            return false
        }
        val app = context.applicationContext ?: context
        val uri = try {
            FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
        } catch (e: Exception) {
            Log.w(TAG, "生成 FileProvider URI 失败：${e.message}")
            null
        }

        // 通道 1：标准 ACTION_VIEW + FileProvider
        if (uri != null) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME)
                clipData = ClipData.newRawUri("apk", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartInstallerIntent(context, viewIntent, "ACTION_VIEW")) {
                updateReadyState { it.copy(installHint = null) }
                return true
            }

            // 通道 2：兼容旧版/车机定制包安装器的 ACTION_INSTALL_PACKAGE
            @Suppress("DEPRECATION")
            val installIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = uri
                clipData = ClipData.newRawUri("apk", uri)
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, app.packageName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartInstallerIntent(context, installIntent, "ACTION_INSTALL_PACKAGE")) {
                updateReadyState { it.copy(installHint = null) }
                return true
            }
        }

        // 通道 3：官方 PackageInstaller.Session API（不依赖 ACTION_VIEW / FileProvider，后台写入后由系统发回确认界面）
        startPackageInstallerSession(app, file)
        return true
    }

    /** 主动将已下载的 APK 导出到系统公共「下载/CarO」目录，方便比亚迪自带「文件管理」直接点击安装。 */
    fun exportReadyApkToDownloads(context: Context, reasonPrefix: String? = null) {
        val ready = mutableState.value as? UpdateState.ReadyToInstall ?: return
        val file = File(ready.apkPath)
        if (!file.isFile || file.length() <= 0L) return
        val app = context.applicationContext ?: context
        Thread({
            val exported = runCatching { exportApkToPublicDownloads(app, file, ready.release.apkName) }
            val path = exported.getOrNull()
            if (path != null) {
                val hint = if (reasonPrefix.isNullOrBlank()) {
                    "已保存安装包到「$path」，请点击下方「打开文件管理」或用比亚迪自带「文件管理」找到该文件点击覆盖安装。"
                } else {
                    "$reasonPrefix；已自动保存安装包到「$path」，请用车机自带「文件管理」找到该文件点击覆盖安装。"
                }
                Log.i(TAG, "已导出更新安装包到公共目录：$path")
                updateReadyState {
                    it.copy(
                        exportedPublicPath = path,
                        installHint = hint,
                        installingViaSession = false,
                    )
                }
            } else {
                val err = exported.exceptionOrNull()?.message ?: "写入下载目录失败"
                val hint = if (reasonPrefix.isNullOrBlank()) {
                    "导出到下载目录失败：$err"
                } else {
                    "$reasonPrefix（导出下载目录也失败：$err），可点击「打开 Gitee」手动下载安装。"
                }
                Log.w(TAG, "导出更新安装包失败：$err")
                updateReadyState { it.copy(installHint = hint, installingViaSession = false) }
            }
        }, "CarO-ExportApk").apply {
            isDaemon = true
            start()
        }
    }

    internal fun onSessionConfirmationLaunched() {
        sessionInstalling.set(false)
        updateReadyState { it.copy(installingViaSession = false) }
    }

    internal fun onSessionInstallFailed(context: Context, reason: String) {
        sessionInstalling.set(false)
        exportReadyApkToDownloads(context, reasonPrefix = reason)
    }

    /** 用系统浏览器打开 Gitee/Gitee Releases 页面（仅放行白名单 https 域名）；无浏览器车机返回 false。 */
    fun openReleasesPage(context: Context, url: String = channelConfig.giteePageUrl): Boolean {
        val safeUrl = if (AppUpdateLogic.isAllowedReleasePageUrl(url)) {
            url
        } else {
            Log.w(TAG, "拒绝打开非白名单发布页链接，已回退默认页：$url")
            channelConfig.giteePageUrl
        }
        return SystemIntents.openUrl(context, safeUrl)
    }

    private fun tryStartInstallerIntent(context: Context, intent: Intent, label: String): Boolean {
        val pm = context.packageManager
        val handlers = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        } catch (e: Exception) {
            Log.w(TAG, "查询 $label 安装器失败：${e.message}")
            emptyList()
        }
        if (handlers.isEmpty()) {
            Log.i(TAG, "车机未注册 $label 安装器，切换下一通道")
            return false
        }
        return try {
            context.startActivity(intent)
            Log.i(TAG, "已通过 $label 拉起系统安装器（候选 ${handlers.size} 个）")
            true
        } catch (e: Exception) {
            Log.w(TAG, "$label 启动安装器失败：${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun startPackageInstallerSession(app: Context, file: File) {
        if (!sessionInstalling.compareAndSet(false, true)) return
        updateReadyState { it.copy(installingViaSession = true, installHint = null) }
        Thread({
            var session: PackageInstaller.Session? = null
            try {
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(file.length())
                }
                val sessionId = installer.createSession(params)
                session = installer.openSession(sessionId)
                FileInputStream(file).use { input ->
                    session.openWrite("caro_update.apk", 0L, file.length()).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) out.write(buf, 0, n)
                        }
                        session.fsync(out)
                    }
                }
                val callbackIntent = Intent(app, ApkInstallReceiver::class.java).apply {
                    action = ApkInstallReceiver.ACTION_INSTALL_RESULT
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val statusReceiver = PendingIntent.getBroadcast(app, sessionId, callbackIntent, flags)
                session.commit(statusReceiver.intentSender)
                session.close()
                session = null
                Log.i(TAG, "已提交 PackageInstaller 会话（sessionId=$sessionId），等待系统安装确认")
            } catch (e: Exception) {
                try {
                    session?.abandon()
                } catch (_: Exception) {
                }
                try {
                    session?.close()
                } catch (_: Exception) {
                }
                val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                Log.w(TAG, "PackageInstaller 会话失败：$reason")
                onSessionInstallFailed(app, "车机系统不支持应用内直装（$reason）")
            }
        }, "CarO-SessionInstall").apply {
            isDaemon = true
            start()
        }
    }

    private fun exportApkToPublicDownloads(app: Context, source: File, apkName: String): String {
        val safeName = apkName.ifBlank { "CarO-update.apk" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportViaMediaStoreDownloads(app, source, safeName)
        } else {
            exportViaExternalDownloads(app, source, safeName)
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun exportViaMediaStoreDownloads(app: Context, source: File, apkName: String): String {
        val resolver = app.contentResolver
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_DOWNLOAD_SUBDIR"
        // 先清理本应用先前导出的同名 APK，避免车机出现 (1)、(2) 重复副本。
        try {
            resolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND (${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?)",
                arrayOf(apkName, relPath, "$relPath/"),
            )
        } catch (_: Exception) {
            // 清理失败不影响写入新副本。
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, apkName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("系统拒绝在「下载」目录创建文件")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("无法打开目标下载文件")
            out.use { dst ->
                FileInputStream(source).use { src ->
                    src.copyTo(dst, bufferSize = 64 * 1024)
                }
                dst.flush()
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            throw e
        }
        return "下载/$PUBLIC_DOWNLOAD_SUBDIR/$apkName"
    }

    private fun exportViaExternalDownloads(app: Context, source: File, apkName: String): String {
        val base = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IOException("外部存储不可用")
        val dir = File(base, PUBLIC_DOWNLOAD_SUBDIR)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建目录 ${dir.absolutePath}")
        val target = File(dir, apkName)
        FileInputStream(source).use { src ->
            FileOutputStream(target).use { dst ->
                src.copyTo(dst, bufferSize = 64 * 1024)
                dst.flush()
            }
        }
        return target.absolutePath
    }

    private fun updateReadyState(transform: (UpdateState.ReadyToInstall) -> UpdateState.ReadyToInstall) {
        val cur = mutableState.value as? UpdateState.ReadyToInstall ?: return
        mutableState.value = transform(cur)
    }

    // ---------------------------------------------------------------- 网络执行

    private fun performCheck() {
        var lastError = "无法连接 Gitee 更新源"
        for (candidate in AppUpdateLogic.checkCandidates(channelConfig)) {
            try {
                val (connectMs, readMs) = timeoutsFor(candidate.route)
                val body = fetchText(candidate.url, connectMs, readMs)
                val release = when (candidate.format) {
                    CheckFormat.GITEE_README -> AppUpdateLogic.parseGiteeReadme(body, channelConfig)
                }
                if (release == null) {
                    lastError = if (body.lineSequence().any { it.trim() == "暂未发布" }) "当前渠道暂未发布安装包" else "当前渠道的发布信息无效"
                    continue
                }
                val current = BuildConfig.VERSION_NAME
                val newer = AppUpdateLogic.isUpdateAvailable(current, release)
                Log.i(TAG, "版本检查完成（${candidate.route}）：当前 $current，最新 ${release.versionName}，有更新=$newer")
                mutableState.value = if (newer) {
                    UpdateState.Available(release, candidate.route)
                } else {
                    UpdateState.UpToDate(
                        current, release.versionName, System.currentTimeMillis(), candidate.route,
                        release.takeIf { it.versionName == current },
                    )
                }
                return
            } catch (e: Exception) {
                lastError = AppUpdateLogic.sanitizeUpdateMessageForLog(
                    e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName,
                )
                Log.w(TAG, "检查更新尝试失败（${candidate.route} ${candidate.format}）：$lastError")
            }
        }
        mutableState.value = UpdateState.Failed("检查更新失败：$lastError")
    }

    private fun performDownload(app: Context, release: ReleaseInfo, cancel: AtomicBoolean) {
        val dir = File(app.cacheDir, UPDATES_DIR).apply { mkdirs() }
        val partFile = File(dir, "${release.apkName}.part")
        val targetFile = File(dir, release.apkName)
        var lastError = "下载失败"

        val overallCounter = RetryCounter(
            name = "更新下载",
            maxRetries = 3,
            baseDelayMillis = DOWNLOAD_RETRY_BASE_MS,
            maxDelayMillis = DOWNLOAD_RETRY_MAX_MS,
        )

        for ((route, url) in AppUpdateLogic.releaseDownloadCandidates(release)) {
            if (cancel.get()) {
                partFile.delete()
                mutableState.value = UpdateState.Available(release, route)
                return
            }
            val routeCounter = RetryCounter(
                name = "更新下载($route)",
                maxRetries = DOWNLOAD_ROUTE_MAX_RETRIES,
                baseDelayMillis = DOWNLOAD_RETRY_BASE_MS,
                maxDelayMillis = DOWNLOAD_RETRY_MAX_MS,
            )
            while (true) {
                mutableState.value = UpdateState.Downloading(
                    release = release,
                    downloadedBytes = 0L,
                    totalBytes = release.apkSizeBytes,
                    route = route,
                )
                try {
                    val (connectMs, readMs) = timeoutsFor(route)
                    val sha256 = streamToFile(url, partFile, connectMs, readMs, cancel) { downloaded, total ->
                        val effectiveTotal = if (total > 0L) total else release.apkSizeBytes
                        mutableState.value = UpdateState.Downloading(
                            release = release,
                            downloadedBytes = downloaded,
                            totalBytes = effectiveTotal,
                            route = route,
                        )
                    }
                    if (cancel.get()) {
                        partFile.delete()
                        mutableState.value = UpdateState.Available(release, route)
                        return
                    }
                    val expectedSha = release.expectedSha256
                    val failure = AppUpdateLogic.integrityFailure(expectedSha, sha256, release.apkSizeBytes,
                        partFile.length(), AppUpdateLogic.isUpdateAvailable(BuildConfig.VERSION_NAME, release))
                        ?: verifyDownloadedApkIdentityAndSignature(app, partFile.absolutePath, release)
                    if (failure != null) {
                        partFile.delete()
                        Log.w(TAG, "$route 安装包拒绝就绪：$failure")
                        mutableState.value = UpdateState.Failed(failure)
                        return
                    }
                    if (targetFile.exists()) targetFile.delete()
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }
                    cleanupOldApks(dir, keepName = targetFile.name)
                    routeCounter.onSuccess()
                    val cleared = overallCounter.onSuccess()
                    Log.i(
                        TAG,
                        "安装包下载完成（$route，${targetFile.length()} 字节，校验通过" +
                            (if (cleared > 0) "，历史重试计数 $cleared 已清零" else "") + "）",
                    )
                    mutableState.value = UpdateState.ReadyToInstall(
                        release = release,
                        apkPath = targetFile.absolutePath,
                        route = route,
                        verifiedSha256 = true,
                    )
                    return
                } catch (e: Exception) {
                    partFile.delete()
                    if (cancel.get()) {
                        mutableState.value = UpdateState.Available(release, route)
                        return
                    }
                    lastError = AppUpdateLogic.sanitizeUpdateMessageForLog(
                        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName,
                    )
                    val retryable = AppUpdateLogic.isRetryableDownloadError(lastError)
                    val routeDecision = routeCounter.onFailure(lastError, retryable = retryable)
                    val overallDecision = overallCounter.onFailure("$route:$lastError", retryable = true)
                    Log.w(TAG, "下载尝试失败（$route）：$lastError；${describeDecision(routeDecision)}")
                    if (overallDecision is RetryCounter.Decision.Exhausted) {
                        Log.w(TAG, overallDecision.describe())
                        mutableState.value = UpdateState.Failed("下载失败（已达重试上限）：$lastError", release)
                        return
                    }
                    if (routeDecision is RetryCounter.Decision.Retry) {
                        if (!sleepWithCancel(routeDecision.delayMillis, cancel)) {
                            mutableState.value = UpdateState.Available(release, route)
                            return
                        }
                        continue
                    }
                    break
                }
            }
        }
        mutableState.value = UpdateState.Failed("下载失败（Gitee 更新源不可用）：$lastError", release)
    }

    private fun sleepWithCancel(millis: Long, cancel: AtomicBoolean): Boolean {
        if (millis <= 0L) return !cancel.get()
        var remaining = millis
        while (remaining > 0L) {
            if (cancel.get()) return false
            val step = remaining.coerceAtMost(200L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            remaining -= step
        }
        return !cancel.get()
    }

    private fun describeDecision(decision: RetryCounter.Decision): String = when (decision) {
        is RetryCounter.Decision.Retry -> decision.describe()
        is RetryCounter.Decision.Exhausted -> decision.describe()
    }

    private fun cleanupOldApks(dir: File, keepName: String) {
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.name != keepName) f.delete()
        }
    }

    private fun timeoutsFor(route: DownloadRoute): Pair<Int, Int> = when (route) {
        DownloadRoute.GITEE -> GITEE_CONNECT_TIMEOUT_MS to GITEE_READ_TIMEOUT_MS
    }

    @Throws(IOException::class)
    private fun fetchText(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): String {
        val conn = openWithRedirects(url, connectTimeoutMs, readTimeoutMs, accept = "text/markdown, text/plain, */*")
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            BufferedInputStream(conn.inputStream).use { input ->
                val buffer = ByteArray(8 * 1024)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > MAX_META_BYTES) throw IOException("响应过大")
                    out.write(buffer, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } finally {
            conn.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun streamToFile(
        url: String,
        dest: File,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        cancel: AtomicBoolean,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val conn = openWithRedirects(url, connectTimeoutMs, readTimeoutMs, accept = "application/vnd.android.package-archive, application/octet-stream, */*")
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
            if (total > MAX_APK_BYTES) throw IOException("安装包大小超出上限（$total > $MAX_APK_BYTES）")
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReport = 0L
            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(32 * 1024)
                    val magic = ByteArray(2)
                    var magicCount = 0
                    var verifiedApkMagic = false
                    while (true) {
                        if (cancel.get()) throw IOException("已取消")
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        if (downloaded + n > MAX_APK_BYTES) {
                            throw IOException("安装包下载体积超出上限（>${MAX_APK_BYTES / (1024 * 1024)} MB）")
                        }
                        if (!verifiedApkMagic) {
                            val need = (2 - magicCount).coerceAtMost(n)
                            for (i in 0 until need) {
                                magic[magicCount++] = buf[i]
                            }
                            if (magicCount == 2) {
                                // 拦截代理错误页或认证网关返回的 HTML 200 响应，确保真正下载到 ZIP/APK 二进制流。
                                if (magic[0] != 0x50.toByte() || magic[1] != 0x4B.toByte()) {
                                    throw IOException("返回内容不是有效 APK 安装包")
                                }
                                verifiedApkMagic = true
                            }
                        }
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                            lastReport = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.flush()
                    if (!verifiedApkMagic) throw IOException("返回内容不是有效 APK 安装包")
                }
            }
            if (total > 0 && total != downloaded) throw IOException("下载长度不符 $downloaded/$total")
            if (downloaded <= 0L) throw IOException("下载内容为空")
            onProgress(downloaded, if (total > 0L) total else downloaded)
            digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 强校验下载 APK 的包名、版本号与签名证书 SHA-256 指纹：
     * 必须与当前已安装应用签名证书完全一致，防止被劫持代理/未签名镜像同时篡改 APK 与 SHA-256。
     */
    private fun verifyDownloadedApkIdentityAndSignature(
        app: Context,
        apkPath: String,
        release: ReleaseInfo,
    ): String? {
        val pm = app.packageManager
        val sigFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = pm.getPackageArchiveInfo(apkPath, sigFlag)
            ?: return "无法解析下载的安装包"
        if (archiveInfo.packageName != app.packageName) return "安装包身份不符"
        val archiveVersionCode = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(archiveInfo)
        if (archiveVersionCode <= BuildConfig.VERSION_CODE.toLong()) return "安装包版本过低"
        if (archiveVersionCode != release.versionCode.toLong() || archiveInfo.versionName != release.versionName) {
            return "安装包版本与清单不符"
        }
        val archiveChannel = runCatching {
            java.util.zip.ZipFile(apkPath).use { zip ->
                val entry = zip.getEntry("assets/caro-channel.txt") ?: return@use null
                if (entry.size !in 1L..16L) return@use null
                zip.getInputStream(entry).bufferedReader().use { it.readText().trim() }
            }
        }.getOrNull()
        if (!AppUpdateLogic.matchesChannel(channelConfig, release, archiveChannel)) {
            return "安装包与当前更新渠道不一致"
        }
        val installedInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(sigFlag.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(app.packageName, sigFlag)
            }
        } catch (_: Exception) {
            return "无法读取当前应用签名证书"
        }
        val installedCerts = signingCertSha256Set(installedInfo, "已安装")
        val archiveCerts = signingCertSha256Set(archiveInfo, "下载包")
        if (installedCerts.isEmpty()) return "无法读取已安装应用签名证书，已拒绝安装"
        if (archiveCerts.isEmpty()) return "无法读取下载包签名证书，已拒绝安装"
        if (archiveCerts != installedCerts) {
            Log.w(TAG, "安装包签名证书不匹配：expected=$installedCerts actual=$archiveCerts")
            return "安装包签名证书与当前应用不一致，已拒绝安装"
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun signingCertSha256Set(info: android.content.pm.PackageInfo, side: String): Set<String> {
        val signing = if (Build.VERSION.SDK_INT >= 28) info.signingInfo else null
        val current = signing?.apkContentsSigners.orEmpty()
        val history = signing?.signingCertificateHistory.orEmpty()
        val sigs = AppUpdateLogic.signingCandidates(current.toList(), history.toList(), info.signatures.orEmpty().toList())
        val md = MessageDigest.getInstance("SHA-256")
        val fingerprints = sigs.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
        Log.i(TAG, "$side sdk=${Build.VERSION.SDK_INT} signingInfoNull=${signing == null} multiple=${signing?.hasMultipleSigners()} current=${current.size} history=${history.size} sha256=$fingerprints")
        return fingerprints
    }

    /** 手动跟随 301/302/303/307/308 跨主机重定向（强制 HTTPS + Gitee 自有域名白名单，含 raw 内容 CDN，拒绝降级与任意跨站跳转）。 */
    @Throws(IOException::class)
    private fun openWithRedirects(
        startUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        accept: String,
    ): HttpURLConnection {
        var current = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!AppUpdateLogic.isAllowedUpdateUrl(current)) {
                throw IOException("拒绝不安全的更新地址或跨站重定向：${AppUpdateLogic.sanitizeUpdateUrlForLog(current)}")
            }
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "CarO/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", accept)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("重定向缺少目标地址")
                current = URL(URL(current), location).toString()
                continue
            }
            return conn
        }
        throw IOException("重定向次数过多")
    }
}
