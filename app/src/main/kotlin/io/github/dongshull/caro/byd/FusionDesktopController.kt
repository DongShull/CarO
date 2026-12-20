package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.common.Base64
import io.github.dongshull.caro.core.dmsdp.FusionAppSocketProbe
import io.github.dongshull.caro.core.session.DesktopSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** 融合桌面真实下发的单个应用条目（仅来自实车解密 528 报文，绝不伪造静态条目）。 */
internal data class FusionAppItem(
    val packageName: String,
    val name: String,
    val iconPngBytes: ByteArray? = null,
    val category: String? = null,
    val rawKeys: Set<String> = emptySet(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FusionAppItem) return false
        return packageName == other.packageName &&
            name == other.name &&
            category == other.category &&
            rawKeys == other.rawKeys &&
            (iconPngBytes?.contentEquals(other.iconPngBytes) ?: (other.iconPngBytes == null))
    }

    override fun hashCode(): Int {
        var result = packageName.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + (iconPngBytes?.contentHashCode() ?: 0)
        result = 31 * result + (category?.hashCode() ?: 0)
        result = 31 * result + rawKeys.hashCode()
        return result
    }
}

/** 融合桌面覆盖层当前呈现状态；非融合档恒为 null（经典与镜像零影响）。 */
internal data class FusionPresentation(
    val attempt: Int,
    /** true=显示融合网格覆盖层；false=本地切到下方投屏画面（不重连、不销毁 Surface）。 */
    val overlayVisible: Boolean = false,
    val phoneLauncherSupport: Boolean? = null,
    val apps: List<FusionAppItem> = emptyList(),
    val featuresQueued: Boolean = false,
    val cmd5Port: Int? = null,
    val socketConnected: Boolean = false,
    val socketStatus: String = "已声明融合，等待手机能力与网络信息请求…",
    val listLoaded: Boolean = false,
    val receivedMedia: Boolean = false,
    val last532Background: Boolean? = null,
    val lastPayloadSummary: String? = null,
    val lastActionNotice: String? = null,
)

/**
 * 融合桌面应用列表自适应观测解析器：
 * - 严格按实车解出的真实 JSON 结构提取包名/名称/图标，不伪造任何应用；
 * - 若结构未命中已知键名，保留原始顶层键摘要给 UI 与日志，便于后续按真实字段收窄。
 */
internal object FusionAppListParser {
    private val CONTAINER_KEYS = listOf(
        "AppInfoList", "appInfoList", "Apps", "apps", "appList", "AppList",
        "RequestAppResp", "AppDataUpdate", "data", "Data", "list", "List", "items",
    )
    private val PACKAGE_KEYS = listOf(
        "packageName", "PackageName", "appPackage", "AppPackage",
        "pkgName", "PkgName", "pkg", "package", "AppPkg",
    )
    private val NAME_KEYS = listOf(
        "appName", "AppName", "name", "Name", "label", "Label", "title", "Title",
    )
    private val ICON_KEYS = listOf(
        "icon", "Icon", "appIcon", "AppIcon", "iconData", "IconData",
        "iconBase64", "appIconData", "AppIconData",
    )
    private val CATEGORY_KEYS = listOf(
        "appType", "AppType", "type", "Type", "category", "Category",
    )

    data class ParseResult(
        val apps: List<FusionAppItem>,
        val matchedPath: String?,
        val topKeys: Set<String>,
        val action: String? = null,
    )

    fun parse(jsonText: String): ParseResult {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || (!trimmed.startsWith("{") && !trimmed.startsWith("["))) {
            return ParseResult(emptyList(), null, emptySet())
        }
        val root = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
            ?: return ParseResult(emptyList(), null, emptySet())
        val topKeys = (root as? JsonObject)?.keys ?: emptySet()
        // SDK 的全量列表和增量共用 App 数组。损坏的信封不能退回递归搜索，否则会误删已有列表。
        val invalid = ParseResult(emptyList(), null, topKeys)
        val full = (root as? JsonObject)?.get("RequestAppResp") as? JsonObject
        val delta = (root as? JsonObject)?.get("AppDataUpdate") as? JsonObject
        val sdk = "AppDataUpdate" in topKeys || full?.containsKey("App") == true || full?.containsKey("TotalNum") == true
        val action: String?
        val path: String
        val array: JsonArray
        if (sdk) {
            if ("RequestAppResp" in topKeys && "AppDataUpdate" in topKeys) return invalid
            val body = full ?: delta ?: return invalid
            array = body["App"] as? JsonArray ?: return invalid
            if ((body["TotalNum"] as? JsonPrimitive)?.intOrNull != array.size) return invalid
            action = if (full != null) "all" else firstString(body, listOf("Action"))
                ?.takeIf { it in setOf("add", "update", "del") } ?: return invalid
            path = if (full != null) "$.RequestAppResp.App" else "$.AppDataUpdate.App"
        } else {
            val found = findAppArray(root, path = "$", depth = 0) ?: return invalid
            path = found.first
            array = found.second
            action = null
        }
        val seen = LinkedHashSet<String>()
        val items = ArrayList<FusionAppItem>(array.size)
        for (elem in array) {
            val obj = elem as? JsonObject ?: continue
            val pkg = firstString(obj, if (sdk) listOf("AppPackage") else PACKAGE_KEYS) ?: continue
            if (!seen.add(pkg)) continue
            val rawName = firstString(obj, NAME_KEYS) ?: pkg.substringAfterLast('.')
            val name = cleanDisplayName(rawName)
            val iconBytes = extractIconBytes(obj)
            val category = firstString(obj, CATEGORY_KEYS) ?: (obj["AppType"] as? JsonPrimitive)?.intOrNull?.toString()
            items += FusionAppItem(
                packageName = pkg,
                name = name,
                iconPngBytes = iconBytes,
                category = category,
                rawKeys = obj.keys,
            )
        }
        if (sdk && items.size != array.size) return invalid
        return ParseResult(items, path, topKeys, action)
    }

    private fun findAppArray(elem: JsonElement, path: String, depth: Int): Pair<String, JsonArray>? {
        if (depth > 3) return null
        when (elem) {
            is JsonArray -> {
                if (elem.any { it is JsonObject && firstString(it, PACKAGE_KEYS) != null }) {
                    return path to elem
                }
                return null
            }
            is JsonObject -> {
                for (key in CONTAINER_KEYS) {
                    val child = elem[key] ?: continue
                    findAppArray(child, "$path.$key", depth + 1)?.let { return it }
                }
                for ((key, child) in elem) {
                    if (key in CONTAINER_KEYS) continue
                    findAppArray(child, "$path.$key", depth + 1)?.let { return it }
                }
                return null
            }
            else -> return null
        }
    }

    private fun firstString(obj: JsonObject, keys: List<String>): String? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            if (!prim.isString) continue
            val value = prim.content.trim()
            if (value.isNotEmpty() && value != "null") return value
        }
        return null
    }

    private const val MAX_ICON_BYTES = 2 * 1024 * 1024
    private val HICAR_SUFFIX_REGEX = Regex("""[\s·\-|]+(?:HUAWEI\s+)?HiCar$""", RegexOption.IGNORE_CASE)

    /** 去掉华为 528 应用名末尾统一的「HUAWEI HiCar / HiCar」后缀，空串或本体即 HiCar 时回退原名。 */
    internal fun cleanDisplayName(rawName: String): String {
        val trimmed = rawName.trim()
        if (trimmed.equals("HUAWEI HiCar", ignoreCase = true) || trimmed.equals("HiCar", ignoreCase = true)) {
            return trimmed
        }
        val stripped = trimmed.replace(HICAR_SUFFIX_REGEX, "").trim()
        return stripped.ifEmpty { trimmed }
    }

    /**
     * 解析应用图标原始字节（PNG/WebP/JPEG）：
     * - 华为 HiCar 528 `AppIcon` 实车为 JSON 字节数组（`[-119,80,78,71,...]`，兼容有符号 -128..127 与无符号 0..255）；
     * - 同步兼容字符串化 JSON 数组（`"[-119,80,...]"`）与 Base64 字符串。
     */
    private fun extractIconBytes(obj: JsonObject): ByteArray? {
        for (key in ICON_KEYS) {
            val elem = obj[key] ?: continue
            when (elem) {
                is JsonArray -> decodeByteArray(elem)?.let { return it }
                is JsonPrimitive -> {
                    if (!elem.isString) continue
                    val raw = elem.content.trim()
                    if (raw.isEmpty() || raw == "null") continue
                    if (raw.startsWith("[") && raw.endsWith("]")) {
                        decodeByteArrayString(raw)?.let { return it }
                    } else {
                        decodeBase64Quietly(raw)?.let { return it }
                    }
                }
                else -> continue
            }
        }
        return null
    }

    private fun decodeByteArray(array: JsonArray): ByteArray? {
        val size = array.size
        if (size < 16 || size > MAX_ICON_BYTES) return null
        val out = ByteArray(size)
        for (i in 0 until size) {
            val v = (array[i] as? JsonPrimitive)?.intOrNull ?: return null
            if (v < -128 || v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun decodeByteArrayString(raw: String): ByteArray? {
        val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return null
        return decodeByteArray(parsed)
    }

    private fun decodeBase64Quietly(raw: String): ByteArray? {
        val cleaned = raw.substringAfter("base64,", raw).replace("\r", "").replace("\n", "").trim()
        if (cleaned.length < 16) return null
        return runCatching { Base64.decode(cleaned) }.getOrNull()?.takeIf { it.isNotEmpty() && it.size <= MAX_ICON_BYTES }
    }
}

/**
 * 每次连接独立创建的融合桌面状态控制器（严格隔离在融合档；经典/镜像不激活）。
 * 持有 [MutableStateFlow]，UI 订阅 [FusionPresentation] 渲染 CarO 内融合覆盖层。
 */
internal class FusionDesktopController(
    private val attempt: Int,
    private val desktop: DesktopSession?,
    private val presentation: MutableStateFlow<FusionPresentation?>,
    private val isFusionActive: () -> Boolean = { desktop?.fusionActive == true },
) {
    private val enabled: Boolean get() = isFusionActive()
    val listLoaded: Boolean get() = presentation.value?.let { it.attempt == attempt && it.listLoaded } == true
    val hasApps: Boolean get() = presentation.value?.let { it.attempt == attempt && it.apps.isNotEmpty() } == true

    private fun initial() = FusionPresentation(attempt = attempt, phoneLauncherSupport = desktop?.phoneLauncherSupport)

    fun activateIfFusion() {
        if (!enabled) return
        if (presentation.value?.attempt == attempt) return
        presentation.value = initial()
    }

    fun onReplyQueued(cmdId: String?) {
        if (!enabled || cmdId != "1") return
        update { cur ->
            cur.copy(
                featuresQueued = true,
                socketStatus = if (cur.cmd5Port == null && !cur.listLoaded) {
                    "能力应答已排队，等待手机提供应用列表通道…"
                } else cur.socketStatus,
            )
        }
    }

    fun onCmd5PortAnnounced(cmdId: String, port: Int?) {
        if (!enabled || cmdId != "5") return
        update { cur ->
            cur.copy(
                cmd5Port = port,
                socketStatus = if (port != null) {
                    "已收到 cmdId=5 端口 $port，正在绑定源端口并连接…"
                } else {
                    "收到 cmdId=5 但未解析到端口（详见日志）"
                },
            )
        }
    }

    fun onSocketDiagnostic(message: String) {
        if (!enabled) return
        update { cur ->
            val connected = when {
                "已连上" in message -> true
                "已关闭" in message || "I/O 异常" in message -> false
                else -> cur.socketConnected
            }
            cur.copy(
                socketConnected = connected,
                socketStatus = if (!cur.listLoaded) message else cur.socketStatus,
            )
        }
    }

    fun onSocketData(report: FusionAppSocketProbe.FeedReport): List<String> {
        if (!enabled) return emptyList()
        return report.frames.mapNotNull { frame ->
            if (frame.frameType != 528 && frame.frameType != 515) return@mapNotNull null
            val verified = frame.attempts.firstOrNull {
                it.succeeded && it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128
            } ?: return@mapNotNull null
            if (frame.frameType == 515) {
                update { cur ->
                    if (cur.listLoaded || cur.receivedMedia) cur
                    else cur.copy(receivedMedia = true, socketStatus = "已收到手机媒体数据，等待 528 应用列表")
                }
                return@mapNotNull null
            }
            val text = verified.plaintextText ?: return@mapNotNull null
            acceptList(text, verified.jsonObservation)
        }
    }

    fun onDmsdp528Received(data: ByteArray, receiptAction: String?): String? {
        if (!enabled || receiptAction != null) return null
        return acceptList(data.decodeToString(), null)
    }

    /** 仅在已应用完整的 SDK 消息后才给手机回执。兼容格式可以显示，但不能据此确认同步。 */
    private fun acceptList(text: String, summary: String?): String? {
        val parsed = FusionAppListParser.parse(text)
        if (parsed.matchedPath == null) {
            update { it.copy(lastPayloadSummary = summary ?: "528 未识别或校验失败，顶层键=${parsed.topKeys}") }
            return null
        }
        val action = parsed.action
        if (action != null && action != "all" && !listLoaded) return null
        update { cur ->
            val apps = when (action) {
                "del" -> {
                    val removed = parsed.apps.mapTo(hashSetOf()) { it.packageName }
                    cur.apps.filterNot { it.packageName in removed }
                }
                "add", "update" -> cur.apps.associateByTo(linkedMapOf()) { it.packageName }.apply {
                    for (app in parsed.apps) put(app.packageName, app)
                }.values.toList()
                else -> parsed.apps
            }
            cur.copy(
                apps = apps,
                listLoaded = true,
                socketStatus = "已收到 ${apps.size} 个融合应用（${parsed.matchedPath}）",
                lastPayloadSummary = summary,
            )
        }
        return action
    }

    fun receiptPayload(caller: String, action: String): ByteArray {
        require(action in setOf("all", "add", "del", "update"))
        return """{"RequestData":"all","RequestCaller":${JsonPrimitive(caller)},"RequestCode":0,"ReceiptAction":${JsonPrimitive(action)}}"""
            .encodeToByteArray()
    }

    fun on529Queued(appPackage: String, sent: Boolean, plugged: Boolean) {
        if (!enabled) return
        update { cur ->
            cur.copy(
                overlayVisible = if (sent) false else cur.overlayVisible,
                lastActionNotice = if (sent) {
                    "已发送 529 启动 $appPackage，已切到投屏画面"
                } else {
                    "529 未发送（plug529=$plugged）"
                },
            )
        }
    }

    fun on529Result(appPackage: String?, respCode: Int?, description: String?) {
        if (!enabled) return
        update { cur ->
            cur.copy(
                lastActionNotice = "529 应答 RespCode=${respCode ?: "-"} app=${appPackage ?: "-"} ${description.orEmpty()}".trim(),
            )
        }
    }

    fun on532BackgroundChanged(background: Boolean?) {
        if (!enabled || background == null) return
        update { cur ->
            cur.copy(
                last532Background = background,
                overlayVisible = background && (cur.listLoaded || cur.overlayVisible),
                lastActionNotice = if (background) "手机请求显示融合桌面" else "手机请求显示投屏画面",
            )
        }
    }

    fun showOverlay(id: Int) {
        if (id != attempt || !enabled) return
        update { it.copy(overlayVisible = true) }
    }

    fun showProjection(id: Int) {
        if (id != attempt || !enabled) return
        update { it.copy(overlayVisible = false) }
    }

    fun notifyWaitingForHandshake(id: Int) {
        if (id != attempt || !enabled) return
        update { it.copy(lastActionNotice = "等待能力交换完成后自动请求列表") }
    }

    fun onRequestAttempt(plugged: Boolean, trigger: String) {
        if (!enabled) return
        update { it.copy(lastActionNotice = if (plugged) "请求应用列表 · $trigger" else "528 已关闭") }
    }

    fun clear() {
        if (presentation.value?.attempt == attempt) {
            presentation.value = null
        }
    }

    private inline fun update(transform: (FusionPresentation) -> FusionPresentation) {
        val current = presentation.value?.takeIf { it.attempt == attempt }
            ?: initial()
        val next = transform(current)
        // 列表与首条 532 可以乱序到达。后续列表更新不得盖住用户已打开的投屏。
        presentation.value = if (!current.listLoaded && next.listLoaded && next.last532Background == true) {
            next.copy(overlayVisible = true)
        } else next
    }
}
