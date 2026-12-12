package io.github.dongshull.caro.update

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import io.github.dongshull.caro.BuildConfig
import io.github.dongshull.caro.SystemIntents
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.update.AppUpdateLogic.CheckFormat
import io.github.dongshull.caro.update.AppUpdateLogic.DownloadRoute
import io.github.dongshull.caro.update.AppUpdateLogic.ReleaseInfo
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
        val switchedToProxy: Boolean,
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
 * - 更新元数据走 GitHub / Gitee 直连，APK 下载可使用 ghfast.top 代理；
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
    private const val DIRECT_CONNECT_TIMEOUT_MS = 4_500
    private const val DIRECT_READ_TIMEOUT_MS = 10_000
    private const val PROXY_CONNECT_TIMEOUT_MS = 6_000
    private const val PROXY_READ_TIMEOUT_MS = 15_000
    private const val GITEE_CONNECT_TIMEOUT_MS = 8_000
    private const val GITEE_READ_TIMEOUT_MS = 15_000
    private const val MAX_REDIRECTS = 6
    private const val PROGRESS_INTERVAL_MS = 120L
    private const val MAX_META_BYTES = 512 * 1024
    private const val CHECK_BACKOFF_INITIAL_MS = 5_000L
    private const val CHECK_BACKOFF_MAX_MS = 5 * 60_000L
    internal const val MAX_APK_DOWNLOAD_BYTES = 300L * 1024L * 1024L
    internal const val MAX_DOWNLOAD_DURATION_MS = 5L * 60L * 1000L

    private val trustedUpdateHosts = setOf(
        "api.github.com", "github.com", "release-assets.githubusercontent.com",
        "objects.githubusercontent.com", "gitee.com",
    )

    private val channelConfig: AppUpdateLogic.ChannelConfig = AppUpdateLogic.parseChannelConfig(
        repo = BuildConfig.UPDATE_REPO,
        proxyOrigin = BuildConfig.UPDATE_PROXY_ORIGIN,
        giteeOwner = BuildConfig.GITEE_MIRROR_OWNER,
        giteeRepo = BuildConfig.GITEE_MIRROR_REPO,
    )

    private val mutableState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = mutableState.asStateFlow()

    // checking 覆盖等待期与执行期，保证多次点击只排一轮检查。
    private val checking = AtomicBoolean(false)
    private val checkHandler by lazy { Handler(Looper.getMainLooper()) }
    private var checkBackoffMs = 0L
    private var nextCheckAtMs = 0L
    private val downloading = AtomicBoolean(false)
    private val sessionInstalling = AtomicBoolean(false)

    @Volatile
    private var downloadCancel: AtomicBoolean? = null

    /** 进入设置页时若尚未检查过，后台自动静默查一次。 */
    fun checkIfNeeded() {
        if (!BuildConfig.INCLUDE_UPDATER) return
        if (mutableState.value !is UpdateState.Idle) return
        checkNow()
    }

    /** 主动检查最新版本（GitHub 直连优先，Gitee 兜底）。 */
    fun checkNow() {
        if (!BuildConfig.INCLUDE_UPDATER) return
        if (downloading.get()) return
        if (!checking.compareAndSet(false, true)) return
        val delayMs = nextCheckAtMs - SystemClock.elapsedRealtime()
        if (delayMs > 0L) {
            Log.i(TAG, "更新检查将在 ${delayMs}ms 后重试")
            if (!checkHandler.postDelayed({ startCheck() }, delayMs)) checking.set(false)
        } else {
            startCheck()
        }
    }

    private fun startCheck() {
        if (downloading.get()) {
            checking.set(false)
            return
        }
        mutableState.value = UpdateState.Checking
        Thread({
            try {
                if (performCheck()) {
                    checkBackoffMs = 0L
                    nextCheckAtMs = 0L
                } else {
                    checkBackoffMs = (checkBackoffMs * 2).coerceIn(CHECK_BACKOFF_INITIAL_MS, CHECK_BACKOFF_MAX_MS)
                    nextCheckAtMs = SystemClock.elapsedRealtime() + checkBackoffMs
                }
            } finally {
                checking.set(false)
            }
        }, "CarO-UpdateCheck").apply {
            isDaemon = true
            start()
        }
    }

    /** 下载指定版本 APK：先测原始 GitHub 下载链接，连不上自动切换代理与 Gitee 兜底。 */
    fun download(context: Context, release: ReleaseInfo) {
        if (!BuildConfig.INCLUDE_UPDATER) return
        if (!downloading.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        val cancel = AtomicBoolean(false)
        downloadCancel = cancel
        mutableState.value = UpdateState.Downloading(
            release = release,
            downloadedBytes = 0L,
            totalBytes = release.apkSizeBytes,
            route = DownloadRoute.DIRECT,
            switchedToProxy = false,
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

    /** 统一的「安装未知应用」权限评估状态（复用于更新弹窗、开机自启设置与首次启动授权向导，改进 4）。 */
    enum class UnknownInstallStatus {
        NOT_REQUIRED_OS,
        HANDLED_BY_BYD_SYSTEM,
        GRANTED,
        MISSING,
    }

    /** 安卓 8.0 起本应用是否已获「安装未知应用」权限。 */
    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || try {
            context.packageManager.canRequestPackageInstalls()
        } catch (_: RuntimeException) {
            false
        }

    /** 是否为比亚迪 DiLink 车机（该系统对 ACTION_MANAGE_UNKNOWN_APP_SOURCES 会弹出「多媒体不支持这个操作」并直接退回）。 */
    fun isBydHeadUnit(context: Context): Boolean {
        val brand = "${Build.MANUFACTURER} ${Build.BRAND} ${Build.MODEL} ${Build.PRODUCT}".lowercase(java.util.Locale.ROOT)
        if ("byd" in brand || "dilink" in brand) return true
        return io.github.dongshull.caro.startup.BootStart.bydAutostartIntent(context) != null
    }

    /** 纯 JVM 可测的「安装未知应用」统一评估口径。 */
    fun evaluateUnknownInstallStatus(
        sdkInt: Int,
        isByd: Boolean,
        canRequestInstalls: Boolean,
    ): UnknownInstallStatus = when {
        sdkInt < Build.VERSION_CODES.O -> UnknownInstallStatus.NOT_REQUIRED_OS
        isByd -> UnknownInstallStatus.HANDLED_BY_BYD_SYSTEM
        canRequestInstalls -> UnknownInstallStatus.GRANTED
        else -> UnknownInstallStatus.MISSING
    }

    /** 运行时统一查询当前宿主机的「安装未知应用」状态。 */
    fun unknownInstallStatus(context: Context): UnknownInstallStatus =
        evaluateUnknownInstallStatus(
            sdkInt = Build.VERSION.SDK_INT,
            isByd = isBydHeadUnit(context),
            canRequestInstalls = canInstallPackages(context),
        )

    /** 更新弹窗内是否显示「安装未知应用权限」卡片：仅 Android 8.0+ 且非比亚迪宿主机显示。 */
    fun shouldShowUnknownSourcesCard(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isBydHeadUnit(context)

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
        if (isBydHeadUnit(context)) {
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
     * 1) `ACTION_VIEW` + FileProvider（通过 ClipData 向实际接收方授权）；
     * 2) `ACTION_INSTALL_PACKAGE` + FileProvider；
     * 3) `PackageInstaller.Session` 官方会话接口（不依赖 `ACTION_VIEW` / `FileProvider`）；
     * 4) 若三路均被车机拦截，自动导出 APK 到公共「下载/CarO」目录，供车机自带文件管理点击安装。
     */
    fun launchInstaller(context: Context, apkPath: String): Boolean {
        val ready = mutableState.value as? UpdateState.ReadyToInstall ?: return false
        if (!ready.verifiedSha256 || ready.apkPath != apkPath) return false
        val file = File(apkPath)
        if (!file.isFile || file.length() <= 0L) {
            updateReadyState { it.copy(installHint = "安装包文件不存在，请重新下载。") }
            return false
        }
        val app = context.applicationContext ?: context
        if (!validateUpdateApk(app, file)) return false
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
        if (!ready.verifiedSha256 || !file.isFile || file.length() <= 0L) return
        val app = context.applicationContext ?: context
        Thread({
            if (!validateUpdateApk(app, file)) return@Thread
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
                    "$reasonPrefix（导出下载目录也失败：$err），可点击「打开 GitHub」手动下载安装。"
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

    /** 用系统浏览器打开 GitHub Releases 页面；无浏览器车机返回 false。 */
    fun openReleasesPage(context: Context, url: String = channelConfig.releasesPageUrl): Boolean =
        SystemIntents.openUrl(context, url)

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

    @Suppress("DEPRECATION")
    private fun validateUpdateApk(app: Context, file: File): Boolean {
        val error = try {
            val pm = app.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val installed = pm.getPackageInfo(app.packageName, flags)
            val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
                ?: throw IOException("无法读取更新安装包")
            updateApkError(
                app.packageName,
                archive.packageName,
                signerCertificates(installed),
                signerCertificates(archive),
                PackageInfoCompat.getLongVersionCode(installed),
                PackageInfoCompat.getLongVersionCode(archive),
            )
        } catch (e: Exception) {
            Log.w(TAG, "无法验证更新安装包：${e.message}")
            "无法验证更新安装包，请重新下载。"
        }
        if (error == null) return true
        updateReadyState { it.copy(installHint = error, installingViaSession = false) }
        return false
    }

    @Suppress("DEPRECATION")
    private fun signerCertificates(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            info.signatures
        }
        return signatures.orEmpty().map { it.toCharsString() }.toSet()
    }

    internal fun updateApkError(
        expectedPackage: String,
        archivePackage: String,
        installedSigners: Set<String>,
        archiveSigners: Set<String>,
        installedVersion: Long,
        archiveVersion: Long,
    ): String? = when {
        archivePackage != expectedPackage -> "更新安装包的包名与当前应用不一致。"
        installedSigners.isEmpty() || archiveSigners != installedSigners -> "更新安装包的签名与当前应用不一致。"
        archiveVersion <= installedVersion -> "更新安装包的版本号必须高于当前版本。"
        else -> null
    }

    private fun updateReadyState(transform: (UpdateState.ReadyToInstall) -> UpdateState.ReadyToInstall) {
        val cur = mutableState.value as? UpdateState.ReadyToInstall ?: return
        mutableState.value = transform(cur)
    }

    // ---------------------------------------------------------------- 网络执行

    private fun performCheck(): Boolean {
        val includePrereleases = BuildConfig.BETA_COEXIST
        var lastError = "无法连接 GitHub"
        var lastFilteredRoute: DownloadRoute? = null
        for (candidate in AppUpdateLogic.checkCandidates(channelConfig)) {
            try {
                val (connectMs, readMs) = timeoutsFor(candidate.route)
                val body = fetchText(candidate.url, connectMs, readMs, trustedHostsOnly = true)
                val release = when (candidate.format) {
                    CheckFormat.JSON_API -> AppUpdateLogic.parseLatestReleaseJson(body, channelConfig, includePrereleases)
                    CheckFormat.ATOM_FEED -> AppUpdateLogic.parseLatestReleaseAtom(body, channelConfig, includePrereleases)
                    CheckFormat.GITEE_MANIFEST -> AppUpdateLogic.parseGiteeManifestJson(body, channelConfig, includePrereleases)
                }
                if (release != null) {
                    val current = BuildConfig.VERSION_NAME
                    val newer = AppUpdateLogic.isUpdateAvailable(current, release, includePrereleases)
                    Log.i(TAG, "版本检查完成（${candidate.route}）：当前 $current，最新 ${release.versionName}，有更新=$newer")
                    mutableState.value = if (newer) {
                        UpdateState.Available(release, candidate.route)
                    } else {
                        UpdateState.UpToDate(current, release.versionName, System.currentTimeMillis(), candidate.route)
                    }
                    return true
                }
                if (!includePrereleases) {
                    val filteredPrerelease = when (candidate.format) {
                        CheckFormat.JSON_API -> AppUpdateLogic.parseLatestReleaseJson(body, channelConfig, includePrereleases = true)
                        CheckFormat.ATOM_FEED -> AppUpdateLogic.parseLatestReleaseAtom(body, channelConfig, includePrereleases = true)
                        CheckFormat.GITEE_MANIFEST -> AppUpdateLogic.parseGiteeManifestJson(body, channelConfig, includePrereleases = true)
                    }
                    if (filteredPrerelease != null) {
                        lastFilteredRoute = candidate.route
                    }
                }
            } catch (e: Exception) {
                lastError = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                Log.w(TAG, "检查更新尝试失败（${candidate.route} ${candidate.format}）：$lastError")
            }
        }
        if (lastFilteredRoute != null) {
            val current = BuildConfig.VERSION_NAME
            Log.i(TAG, "版本检查完成（$lastFilteredRoute）：当前 $current，暂无正式版更新（已忽略预发布测试版）")
            mutableState.value = UpdateState.UpToDate(current, current, System.currentTimeMillis(), lastFilteredRoute)
            return true
        }
        mutableState.value = UpdateState.Failed("检查更新失败：$lastError")
        return false
    }

    private fun performDownload(app: Context, release: ReleaseInfo, cancel: AtomicBoolean) {
        val dir = File(app.cacheDir, UPDATES_DIR).apply { mkdirs() }
        val partFile = File(dir, "${release.apkName}.part")
        val targetFile = File(dir, release.apkName)
        var lastError = "下载失败"
        var switchedToProxy = false

        for ((route, url) in AppUpdateLogic.releaseDownloadCandidates(release, channelConfig.proxyBase)) {
            if (cancel.get()) {
                partFile.delete()
                mutableState.value = UpdateState.Available(release, DownloadRoute.DIRECT)
                return
            }
            if (route == DownloadRoute.PROXY) {
                switchedToProxy = true
                Log.i(TAG, "原始地址不可达，已切换 ghfast.top 代理加速下载：${release.apkName}")
            } else if (route == DownloadRoute.GITEE) {
                switchedToProxy = true
                Log.i(TAG, "GitHub 直连与 ghfast.top 均不可达，已切换 Gitee 国内镜像兜底下载：${release.apkName}")
            }
            mutableState.value = UpdateState.Downloading(
                release = release,
                downloadedBytes = 0L,
                totalBytes = release.apkSizeBytes,
                route = route,
                switchedToProxy = switchedToProxy,
            )
            try {
                val (connectMs, readMs) = timeoutsFor(route)
                val sha256 = streamToFile(
                    url = url,
                    dest = partFile,
                    connectTimeoutMs = connectMs,
                    readTimeoutMs = readMs,
                    cancel = cancel,
                    expectedSizeBytes = release.apkSizeBytes,
                ) { downloaded, total ->
                    val effectiveTotal = if (total > 0L) total else release.apkSizeBytes
                    mutableState.value = UpdateState.Downloading(
                        release = release,
                        downloadedBytes = downloaded,
                        totalBytes = effectiveTotal,
                        route = route,
                        switchedToProxy = switchedToProxy,
                    )
                }
                if (cancel.get()) {
                    partFile.delete()
                    mutableState.value = UpdateState.Available(release, route)
                    return
                }
                val expectedSha = fetchExpectedChecksum(release.checksumUrl, release.apkName)
                val result = completeDownload(release, route, partFile, targetFile, sha256, expectedSha)
                if (result is UpdateState.ReadyToInstall) {
                    cleanupOldApks(dir, keepName = targetFile.name)
                    Log.i(TAG, "安装包下载完成（$route，${targetFile.length()} 字节，SHA-256 校验通过）")
                }
                mutableState.value = result
                return
            } catch (e: Exception) {
                partFile.delete()
                if (cancel.get()) {
                    mutableState.value = UpdateState.Available(release, route)
                    return
                }
                lastError = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                Log.w(TAG, "下载尝试失败（$route）：$lastError")
            }
        }
        mutableState.value = UpdateState.Failed("下载失败（GitHub、ghfast.top 与 Gitee 兜底均不可用）：$lastError", release)
    }

    internal fun completeDownload(
        release: ReleaseInfo,
        route: DownloadRoute,
        partFile: File,
        targetFile: File,
        sha256: String,
        expectedSha: String?,
    ): UpdateState {
        if (expectedSha == null) {
            partFile.delete()
            return UpdateState.Failed("无法从 GitHub 或 Gitee 直连获取安装包 SHA-256 校验和。", release)
        }
        if (!expectedSha.equals(sha256, ignoreCase = true)) {
            throw IOException("安装包 SHA-256 校验不一致")
        }
        if (targetFile.exists()) targetFile.delete()
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
        return UpdateState.ReadyToInstall(release, targetFile.absolutePath, route, verifiedSha256 = true)
    }

    internal fun fetchExpectedChecksum(
        checksumUrl: String?,
        apkName: String,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): String? {
        val candidates = listOf(
            DownloadRoute.DIRECT to checksumUrl,
            DownloadRoute.GITEE to channelConfig.giteeChecksumUrl,
        )
        for ((route, url) in candidates) {
            if (url.isNullOrBlank()) continue
            try {
                val (connectMs, readMs) = timeoutsFor(route)
                val text = fetchText(url, connectMs, readMs, trustedHostsOnly = true, openConnection = openConnection)
                val parsed = AppUpdateLogic.parseChecksumFor(text, apkName)
                if (parsed != null) return parsed
            } catch (_: Exception) {
                // 尝试另一个直连来源。
            }
        }
        return null
    }

    private fun cleanupOldApks(dir: File, keepName: String) {
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.name != keepName) f.delete()
        }
    }

    private fun timeoutsFor(route: DownloadRoute): Pair<Int, Int> = when (route) {
        DownloadRoute.DIRECT -> DIRECT_CONNECT_TIMEOUT_MS to DIRECT_READ_TIMEOUT_MS
        DownloadRoute.PROXY -> PROXY_CONNECT_TIMEOUT_MS to PROXY_READ_TIMEOUT_MS
        DownloadRoute.GITEE -> GITEE_CONNECT_TIMEOUT_MS to GITEE_READ_TIMEOUT_MS
    }

    @Throws(IOException::class)
    private fun fetchText(
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        trustedHostsOnly: Boolean,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): String {
        val conn = openWithRedirects(
            url, connectTimeoutMs, readTimeoutMs, "application/vnd.github+json, application/atom+xml, text/plain, */*",
            trustedHostsOnly, openConnection,
        )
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

    /** 计算单次安装包下载字节上限：已知预期体积时放宽 +5%，否则采用硬上限 [MAX_APK_DOWNLOAD_BYTES]（两者均封顶）。 */
    internal fun maxDownloadBytes(expectedSizeBytes: Long): Long {
        if (expectedSizeBytes <= 0L) return MAX_APK_DOWNLOAD_BYTES
        if (expectedSizeBytes >= MAX_APK_DOWNLOAD_BYTES) return MAX_APK_DOWNLOAD_BYTES
        val slack = (expectedSizeBytes / 20L).coerceAtLeast(1L)
        return minOf(expectedSizeBytes + slack, MAX_APK_DOWNLOAD_BYTES)
    }

    @Throws(IOException::class)
    internal fun streamToFile(
        url: String,
        dest: File,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        cancel: AtomicBoolean,
        expectedSizeBytes: Long = 0L,
        maxDurationMs: Long = MAX_DOWNLOAD_DURATION_MS,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        onProgress: (Long, Long) -> Unit,
    ): String {
        val maxBytes = maxDownloadBytes(expectedSizeBytes)
        val startedAtMs = clockMs()
        val conn = openWithRedirects(
            url,
            connectTimeoutMs,
            readTimeoutMs,
            accept = "application/vnd.android.package-archive, application/octet-stream, */*",
            openConnection = openConnection,
        )
        var succeeded = false
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: conn.contentLength.toLong()
            if (total > maxBytes) {
                throw IOException("安装包体积超出上限（$total > $maxBytes 字节）")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReport = startedAtMs - PROGRESS_INTERVAL_MS
            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(32 * 1024)
                    var verifiedApkMagic = false
                    while (true) {
                        if (cancel.get()) throw IOException("已取消")
                        if (clockMs() - startedAtMs > maxDurationMs) {
                            throw IOException("安装包下载超时")
                        }
                        val n = input.read(buf)
                        if (clockMs() - startedAtMs > maxDurationMs) {
                            throw IOException("安装包下载超时")
                        }
                        if (n < 0) break
                        if (n == 0) continue
                        if (!verifiedApkMagic) {
                            // 拦截代理错误页或认证网关返回的 HTML 200 响应，确保真正下载到 ZIP/APK 二进制流。
                            if (n < 2 || buf[0] != 0x50.toByte() || buf[1] != 0x4B.toByte()) {
                                throw IOException("返回内容不是有效 APK 安装包")
                            }
                            verifiedApkMagic = true
                        }
                        if (downloaded + n > maxBytes) {
                            throw IOException("安装包下载体积超出上限（>$maxBytes 字节）")
                        }
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        val now = clockMs()
                        if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                            lastReport = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
            if (downloaded <= 0L) throw IOException("下载内容为空")
            onProgress(downloaded, if (total > 0L) total else downloaded)
            succeeded = true
            digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            if (!succeeded && dest.exists()) dest.delete()
            conn.disconnect()
        }
    }

    /** 手动跟随 301/302/303/307/308 跨主机重定向（github.com → release-assets.githubusercontent.com）。 */
    @Throws(IOException::class)
    internal fun openWithRedirects(
        startUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        accept: String,
        trustedHostsOnly: Boolean = false,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): HttpURLConnection {
        var current = URL(startUrl)
        for (hop in 0..MAX_REDIRECTS) {
            if (current.protocol != "https") throw IOException("更新请求仅允许 HTTPS")
            if (trustedHostsOnly && current.host.lowercase() !in trustedUpdateHosts) {
                throw IOException("更新元数据来源不受信任：${current.host}")
            }
            val conn = openConnection(current).apply {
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
                current = URL(current, location)
                continue
            }
            return conn
        }
        throw IOException("重定向次数过多")
    }
}
