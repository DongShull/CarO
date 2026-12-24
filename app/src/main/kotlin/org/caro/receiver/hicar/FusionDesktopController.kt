package org.caro.receiver.hicar

import org.caro.receiver.core.common.Base64
import org.caro.receiver.core.dmsdp.FusionAppSocketProbe
import org.caro.receiver.core.session.DesktopSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.caro.receiver.byd.ParkingReading

/** 融合桌面真实下发的单个应用条目（仅来自实车解密 528 报文，绝不伪造静态条目）。 */
internal data class FusionAppItem(
    val packageName: String,
    val name: String,
    val iconPngBytes: ByteArray? = null,
    val category: String? = null,
    val rawKeys: Set<String> = emptySet(),
) {
    /** 华为 HiCar 528/537 规范及比亚迪实车核实：AppType=6 为娱乐类（视频/社交/图库等仅 P 档可用应用）。 */
    val isParkOnly: Boolean
        get() = category == "6"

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

/** 融合 socket 515 下发的音频媒体元数据（无真实数据时为 null，绝不伪造假数据）。 */
internal data class FusionMediaState(
    val name: String? = null,
    val artist: String? = null,
    val albumName: String? = null,
    val status: Int? = null,
    val playing: Boolean = false,
    val elapsedSec: Int? = null,
    val totalSec: Int? = null,
    val appName: String? = null,
    val appPackage: String? = null,
    val albumArtUrl: String? = null,
    val coverBytes: ByteArray? = null,
    val appIconBytes: ByteArray? = null,
) {
    /** 仅当存在真实歌名或歌手时才允许展示媒体信息栏；无数据时不渲染假数据。 */
    val hasDisplayInfo: Boolean
        get() = !name.isNullOrBlank() || !artist.isNullOrBlank()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FusionMediaState) return false
        return name == other.name &&
            artist == other.artist &&
            albumName == other.albumName &&
            status == other.status &&
            playing == other.playing &&
            elapsedSec == other.elapsedSec &&
            totalSec == other.totalSec &&
            appName == other.appName &&
            appPackage == other.appPackage &&
            albumArtUrl == other.albumArtUrl &&
            (coverBytes?.contentEquals(other.coverBytes) ?: (other.coverBytes == null)) &&
            (appIconBytes?.contentEquals(other.appIconBytes) ?: (other.appIconBytes == null))
    }

    override fun hashCode(): Int {
        var result = name?.hashCode() ?: 0
        result = 31 * result + (artist?.hashCode() ?: 0)
        result = 31 * result + (albumName?.hashCode() ?: 0)
        result = 31 * result + (status ?: 0)
        result = 31 * result + playing.hashCode()
        result = 31 * result + (elapsedSec ?: 0)
        result = 31 * result + (totalSec ?: 0)
        result = 31 * result + (appName?.hashCode() ?: 0)
        result = 31 * result + (appPackage?.hashCode() ?: 0)
        result = 31 * result + (albumArtUrl?.hashCode() ?: 0)
        result = 31 * result + (coverBytes?.contentHashCode() ?: 0)
        result = 31 * result + (appIconBytes?.contentHashCode() ?: 0)
        return result
    }
}

/** 融合 socket 530（ScenceData）场景元数据条目（1=日历 / 2=天气 / 3=情景智能）。 */
internal data class FusionSceneItem(
    val id: Int,
    val type: Int? = null,
    val status: Int? = null,
    val appName: String? = null,
    val appPackage: String? = null,
    val title: String? = null,
    val mainText: String? = null,
    val subText: String? = null,
    val optText: String? = null,
    val btnText: String? = null,
    val appIconBytes: ByteArray? = null,
    val infoImageBytes: ByteArray? = null,
    val appIconBytesLen: Int = 0,
    val infoImageBytesLen: Int = 0,
    val optImageBytesLen: Int = 0,
    val rawKeys: Set<String> = emptySet(),
) {
    /** 仅当存在真实主文本/标题/副文本时才允许展示卡片；无数据时不渲染假数据。 */
    val hasDisplayInfo: Boolean
        get() = !mainText.isNullOrBlank() || !title.isNullOrBlank() || !subText.isNullOrBlank()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FusionSceneItem) return false
        return id == other.id &&
            type == other.type &&
            status == other.status &&
            appName == other.appName &&
            appPackage == other.appPackage &&
            title == other.title &&
            mainText == other.mainText &&
            subText == other.subText &&
            optText == other.optText &&
            btnText == other.btnText &&
            appIconBytesLen == other.appIconBytesLen &&
            infoImageBytesLen == other.infoImageBytesLen &&
            optImageBytesLen == other.optImageBytesLen &&
            rawKeys == other.rawKeys &&
            (appIconBytes?.contentEquals(other.appIconBytes) ?: (other.appIconBytes == null)) &&
            (infoImageBytes?.contentEquals(other.infoImageBytes) ?: (other.infoImageBytes == null))
    }

    override fun hashCode(): Int {
        var result = id
        result = 31 * result + (type ?: 0)
        result = 31 * result + (status ?: 0)
        result = 31 * result + (appName?.hashCode() ?: 0)
        result = 31 * result + (appPackage?.hashCode() ?: 0)
        result = 31 * result + (title?.hashCode() ?: 0)
        result = 31 * result + (mainText?.hashCode() ?: 0)
        result = 31 * result + (subText?.hashCode() ?: 0)
        result = 31 * result + (optText?.hashCode() ?: 0)
        result = 31 * result + (btnText?.hashCode() ?: 0)
        result = 31 * result + (appIconBytes?.contentHashCode() ?: 0)
        result = 31 * result + (infoImageBytes?.contentHashCode() ?: 0)
        result = 31 * result + appIconBytesLen
        result = 31 * result + infoImageBytesLen
        result = 31 * result + optImageBytesLen
        result = 31 * result + rawKeys.hashCode()
        return result
    }
}

/** 融合 socket 531（MessageData）消息/授权弹框条目（1=通知消息 / 2=弹框消息）。 */
internal data class FusionMessageItem(
    val id: Int,
    val type: Int? = null,
    val status: Int? = null,
    val appName: String? = null,
    val title: String? = null,
    val mainText: String? = null,
    val subText: String? = null,
    val optText: String? = null,
    val appPackage: String? = null,
    val button1: String? = null,
    val button2: String? = null,
    val button3: String? = null,
    val appIconBytes: ByteArray? = null,
    val appIconBytesLen: Int = 0,
    val infoImageBytesLen: Int = 0,
    val rawKeys: Set<String> = emptySet(),
) {
    /** Type=2 且带按钮的消息需要明确选择，只有匹配已记忆授权时才能复用。 */
    val needsUserConfirmation: Boolean
        get() = type == 2 && status != 1 && (button1 != null || button2 != null || button3 != null)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FusionMessageItem) return false
        return id == other.id &&
            type == other.type &&
            status == other.status &&
            appName == other.appName &&
            title == other.title &&
            mainText == other.mainText &&
            subText == other.subText &&
            optText == other.optText &&
            appPackage == other.appPackage &&
            button1 == other.button1 &&
            button2 == other.button2 &&
            button3 == other.button3 &&
            appIconBytesLen == other.appIconBytesLen &&
            infoImageBytesLen == other.infoImageBytesLen &&
            rawKeys == other.rawKeys &&
            (appIconBytes?.contentEquals(other.appIconBytes) ?: (other.appIconBytes == null))
    }

    override fun hashCode(): Int {
        var result = id
        result = 31 * result + (type ?: 0)
        result = 31 * result + (status ?: 0)
        result = 31 * result + (appName?.hashCode() ?: 0)
        result = 31 * result + (title?.hashCode() ?: 0)
        result = 31 * result + (mainText?.hashCode() ?: 0)
        result = 31 * result + (subText?.hashCode() ?: 0)
        result = 31 * result + (optText?.hashCode() ?: 0)
        result = 31 * result + (appPackage?.hashCode() ?: 0)
        result = 31 * result + (button1?.hashCode() ?: 0)
        result = 31 * result + (button2?.hashCode() ?: 0)
        result = 31 * result + (button3?.hashCode() ?: 0)
        result = 31 * result + (appIconBytes?.contentHashCode() ?: 0)
        result = 31 * result + appIconBytesLen
        result = 31 * result + infoImageBytesLen
        result = 31 * result + rawKeys.hashCode()
        return result
    }
}

/** 542 导航接力地址状态（对照比亚迪 HicarHandoffSdk$4：address 可含 "|" 分隔，首段为地名/POI）。 */
internal data class FusionNavRelayState(
    val title: String,
    val address: String?,
    val latitude: Double?,
    val longitude: Double?,
) {
    val hasValidCoords: Boolean
        get() = latitude != null && longitude != null && (latitude != 0.0 || longitude != 0.0)
}

/** 融合桌面当前呈现状态；非融合档恒为 null（经典与镜像零影响）。 */
internal data class FusionPresentation(
    val attempt: Int,
    /** null 留在融合页；点击应用、点击 HiCar、532 Background=false 或摇一摇流转前台应用时揭开投屏层。 */
    val projectionSource: String? = null,
    val launchNotice: String? = null,
    val phoneLauncherSupport: Boolean? = null,
    val apps: List<FusionAppItem> = emptyList(),
    val featuresQueued: Boolean = false,
    val cmd5Port: Int? = null,
    val socketConnected: Boolean = false,
    val socketStatus: String = "已声明融合，等待手机能力与网络信息请求…",
    val listLoaded: Boolean = false,
    val receivedMedia: Boolean = false,
    val media: FusionMediaState? = null,
    val scenes: List<FusionSceneItem> = emptyList(),
    val messages: List<FusionMessageItem> = emptyList(),
    val navRelay: FusionNavRelayState? = null,
    val last532Background: Boolean? = null,
    val lastPayloadSummary: String? = null,
    val lastActionNotice: String? = null,
    val drivingRestrictionEnabled: Boolean = false,
    val drivingMode: Int? = null,
) {
    val isDrivingRestricted: Boolean
        get() = drivingRestrictionEnabled && drivingMode == ParkingReading.DRIVING
}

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
            decodeImageElement(elem)?.let { return it }
        }
        return null
    }

    /** 解析 JSON 字节数组 / 字符串化数组 / Base64 字符串中的图片原始字节，供 528 图标与 515 封面共用。 */
    internal fun decodeImageElement(elem: JsonElement): ByteArray? = when (elem) {
        is JsonArray -> decodeByteArray(elem)
        is JsonPrimitive -> {
            if (!elem.isString) null else {
                val raw = elem.content.trim()
                when {
                    raw.isEmpty() || raw == "null" -> null
                    raw.startsWith("[") && raw.endsWith("]") -> decodeByteArrayString(raw)
                    else -> decodeBase64Quietly(raw)
                }
            }
        }
        else -> null
    }

    /** 返回未解码时的原始编码长度（数组元素数或 Base64 字符数），用于脱敏/防刷屏日志记录，绝不打印全文。 */
    internal fun measureImageElementLength(elem: JsonElement?): Int = when (elem) {
        is JsonArray -> elem.size
        is JsonPrimitive -> if (elem.isString) elem.content.length else 0
        else -> 0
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
 * 融合加密 socket（cmdId=5）515 音频元数据解析器。
 * 字段来源：华为官方 515 MediaData 规范 + 比亚迪 PhoneCar-SongPlus SDK HiCarService$HiCarListener（0x01a3-0x02f0）：
 * - MediaData.{Name, Artist, TotalTime, ElapsedTime, AlbumName, AlbumArtIcon, AlbumArtURL, Status, AppName, AppPackageName/AppPackage, AppIcon}
 * - Status 官方语义：0=无任务，1=停止，2=暂停，3=播放，6=缓冲。
 * - 实测证实（2026-12-23 MI_8_Lite 酷狗音乐）：同曲后续状态/时长更新帧会带全部 13 键但 `"AlbumArtIcon":[]`（0 字节）；
 *   因此合并时绝不能因同曲帧带空 AlbumArtIcon 而抹除已收到的专辑封面，仅在换曲或 Status=0 时清理。
 */
internal object FusionMedia515Parser {
    private val ALBUM_COVER_KEYS = listOf("AlbumArtIcon", "AlbumArt", "AlbumIcon", "Cover", "cover")
    private val APP_ICON_KEYS = listOf("AppIcon", "appIcon")
    private val PACKAGE_KEYS = listOf("AppPackageName", "AppPackage", "PackageName", "appPackage")

    data class Parsed(
        val valid: Boolean,
        val name: String? = null,
        val artist: String? = null,
        val albumName: String? = null,
        val status: Int? = null,
        val elapsedSec: Int? = null,
        val totalSec: Int? = null,
        val appName: String? = null,
        val appPackage: String? = null,
        val albumArtUrl: String? = null,
        val coverKey: String? = null,
        val coverBytes: ByteArray? = null,
        val rawCoverEncodedLen: Int = 0,
        val appIconBytes: ByteArray? = null,
        val rawAppIconEncodedLen: Int = 0,
        val hasNameKey: Boolean = false,
        val hasArtistKey: Boolean = false,
        val hasCoverKey: Boolean = false,
        val topKeys: Set<String> = emptySet(),
        val mediaKeys: Set<String> = emptySet(),
    )

    fun statusLabel(status: Int?): String = when (status) {
        0 -> "无任务"
        1 -> "停止"
        2 -> "暂停"
        3 -> "播放"
        6 -> "缓冲"
        null -> "未知"
        else -> "状态$status"
    }

    fun isPlayingStatus(status: Int?): Boolean? = when (status) {
        3, 6 -> true
        0, 1, 2 -> false
        else -> null
    }

    fun parse(jsonText: String): Parsed {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
            return Parsed(valid = false)
        }
        val root = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return Parsed(valid = false)
        val topKeys = root.keys
        val body = (root["MediaData"] as? JsonObject) ?: root
        val mediaKeys = body.keys
        val hasNameKey = "Name" in mediaKeys || "name" in mediaKeys
        val hasArtistKey = "Artist" in mediaKeys || "artist" in mediaKeys
        val coverKey = ALBUM_COVER_KEYS.firstOrNull { it in mediaKeys }
        val coverElem = coverKey?.let { body[it] }
        val rawCoverLen = FusionAppListParser.measureImageElementLength(coverElem)
        val coverBytes = coverElem?.let { FusionAppListParser.decodeImageElement(it) }
        val appIconElem = APP_ICON_KEYS.firstOrNull { it in mediaKeys }?.let { body[it] }
        val rawAppIconLen = FusionAppListParser.measureImageElementLength(appIconElem)
        val appIconBytes = appIconElem?.let { FusionAppListParser.decodeImageElement(it) }
        return Parsed(
            valid = true,
            name = optString(body, "Name", "name"),
            artist = optString(body, "Artist", "artist"),
            albumName = optString(body, "AlbumName", "albumName"),
            status = optInt(body, "Status", "status"),
            elapsedSec = optInt(body, "ElapsedTime", "elapsedTime"),
            totalSec = optInt(body, "TotalTime", "totalTime"),
            appName = optString(body, "AppName", "appName"),
            appPackage = optString(body, *PACKAGE_KEYS.toTypedArray()),
            albumArtUrl = optString(body, "AlbumArtURL", "albumArtURL", "albumArtUrl"),
            coverKey = coverKey,
            coverBytes = coverBytes,
            rawCoverEncodedLen = rawCoverLen,
            appIconBytes = appIconBytes,
            rawAppIconEncodedLen = rawAppIconLen,
            hasNameKey = hasNameKey,
            hasArtistKey = hasArtistKey,
            hasCoverKey = coverKey != null,
            topKeys = topKeys,
            mediaKeys = mediaKeys,
        )
    }

    fun merge(prev: FusionMediaState?, parsed: Parsed): Pair<FusionMediaState?, Boolean> {
        if (!parsed.valid) return prev to false
        val hasAnyField = parsed.name != null || parsed.artist != null || parsed.albumName != null ||
            parsed.status != null || parsed.elapsedSec != null || parsed.totalSec != null ||
            parsed.appName != null || parsed.appPackage != null || parsed.albumArtUrl != null ||
            parsed.coverBytes != null || parsed.appIconBytes != null ||
            parsed.hasNameKey || parsed.hasArtistKey || parsed.hasCoverKey
        if (!hasAnyField) return prev to false
        // Status=0（无任务）且当前帧未携带有效曲目信息时清空媒体栏，避免残留旧歌假数据。
        if (parsed.status == 0 && parsed.name.isNullOrBlank() && parsed.artist.isNullOrBlank()) {
            val changed = prev != null
            return null to changed
        }
        val trackChanged = (parsed.name != null && parsed.name != prev?.name) ||
            (parsed.artist != null && parsed.artist != prev?.artist)
        val appChanged = parsed.appPackage != null && prev?.appPackage != null && parsed.appPackage != prev.appPackage
        // 对照比亚迪 SDK HiCarService$HiCarListener：仅非空时覆盖歌名/歌手，避免同曲空串帧抹除已有信息。
        val nextName = parsed.name ?: prev?.name
        val nextArtist = parsed.artist ?: prev?.artist
        val nextAlbum = parsed.albumName ?: if (trackChanged) null else prev?.albumName
        val nextStatus = parsed.status ?: prev?.status
        val nextPlaying = isPlayingStatus(nextStatus) ?: prev?.playing ?: false
        val nextElapsed = parsed.elapsedSec ?: if (trackChanged) null else prev?.elapsedSec
        val nextTotal = parsed.totalSec ?: if (trackChanged) null else prev?.totalSec
        val nextAppName = parsed.appName ?: prev?.appName
        val nextAppPackage = parsed.appPackage ?: prev?.appPackage
        val nextAlbumArtUrl = parsed.albumArtUrl ?: if (trackChanged) null else prev?.albumArtUrl
        // 关键修复：同曲后续全量状态帧常带 "AlbumArtIcon":[]（0 字节），绝不清空已缓存的本曲封面；仅换曲时清空。
        val rawCover = when {
            parsed.coverBytes != null -> parsed.coverBytes
            trackChanged -> null
            else -> prev?.coverBytes
        }
        val nextCover = if (prev?.coverBytes != null && rawCover != null && prev.coverBytes.contentEquals(rawCover)) {
            prev.coverBytes
        } else {
            rawCover
        }
        val rawAppIcon = when {
            parsed.appIconBytes != null -> parsed.appIconBytes
            appChanged -> null
            else -> prev?.appIconBytes
        }
        val nextAppIcon = if (prev?.appIconBytes != null && rawAppIcon != null && prev.appIconBytes.contentEquals(rawAppIcon)) {
            prev.appIconBytes
        } else {
            rawAppIcon
        }
        val merged = FusionMediaState(
            name = nextName,
            artist = nextArtist,
            albumName = nextAlbum,
            status = nextStatus,
            playing = nextPlaying,
            elapsedSec = nextElapsed,
            totalSec = nextTotal,
            appName = nextAppName,
            appPackage = nextAppPackage,
            albumArtUrl = nextAlbumArtUrl,
            coverBytes = nextCover,
            appIconBytes = nextAppIcon,
        )
        return merged to trackChanged
    }

    private fun optString(obj: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            if (!prim.isString) continue
            val value = prim.content.trim()
            if (value.isNotEmpty() && value != "null") return value
        }
        return null
    }

    private fun optInt(obj: JsonObject, vararg keys: String): Int? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            prim.intOrNull?.let { return it }
            if (prim.isString) prim.content.trim().toIntOrNull()?.let { return it }
        }
        return null
    }
}

/** 融合 socket 515 单帧解析结果，供连接控制器回 MediaDataResp=100000、写日志与同步仪表。 */
internal data class FusionMedia515Event(
    val seq: Int,
    val frameLen: Int,
    val parsed: FusionMedia515Parser.Parsed,
    val merged: FusionMediaState?,
    val trackOrStatusChanged: Boolean,
    val trackChanged: Boolean,
)

/**
 * 融合加密 socket（cmdId=5）530 场景元数据解析器。
 * 字段来源：华为官方 530 ScenceData 规范（app-metadata-scenarios-0000001557367084）：
 * - ScenceData.{Type(1日历/2天气/3情景智能), Status(0创建更新/1移除), Id, AppName, AppPackage,
 *   Title, MainText, SubText, OptText, BtnText, AppIcon, InfoImage, OptImage}
 * - 响应：{"ScenceDataResp":{"RespCode":100000,"Id":...,"Type":...,"CardClick":false}}
 * - 图片/图标字段仅统计字节长度，绝不打印 base64 或原始字节数组全文。
 */
internal object FusionScene530Parser {
    data class Parsed(
        val valid: Boolean,
        val id: Int? = null,
        val type: Int? = null,
        val status: Int? = null,
        val appName: String? = null,
        val appPackage: String? = null,
        val title: String? = null,
        val mainText: String? = null,
        val subText: String? = null,
        val optText: String? = null,
        val btnText: String? = null,
        val appIconBytes: ByteArray? = null,
        val infoImageBytes: ByteArray? = null,
        val appIconBytesLen: Int = 0,
        val infoImageBytesLen: Int = 0,
        val optImageBytesLen: Int = 0,
        val topKeys: Set<String> = emptySet(),
        val bodyKeys: Set<String> = emptySet(),
    )

    fun typeLabel(type: Int?): String = when (type) {
        1 -> "日历"
        2 -> "天气"
        3 -> "情景智能"
        null -> "未知"
        else -> "类型$type"
    }

    fun statusLabel(status: Int?): String = when (status) {
        0 -> "创建/更新"
        1 -> "移除"
        null -> "未知"
        else -> "状态$status"
    }

    fun parse(jsonText: String): Parsed {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return Parsed(valid = false)
        val root = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return Parsed(valid = false)
        val body = (root["ScenceData"] as? JsonObject)
            ?: (root["SceneData"] as? JsonObject)
            ?: (root["scenceData"] as? JsonObject)
            ?: (root["sceneData"] as? JsonObject)
            ?: root
        val appIconElem = body["AppIcon"] ?: body["appIcon"]
        val infoImgElem = body["InfoImage"] ?: body["infoImage"]
        val optImgElem = body["OptImage"] ?: body["optImage"]
        val appIconBytes = appIconElem?.let { FusionAppListParser.decodeImageElement(it) }
        val infoImgBytes = infoImgElem?.let { FusionAppListParser.decodeImageElement(it) }
        val appIconLen = appIconBytes?.size ?: FusionAppListParser.measureImageElementLength(appIconElem)
        val infoImgLen = infoImgBytes?.size ?: FusionAppListParser.measureImageElementLength(infoImgElem)
        val optImgLen = optImgElem?.let { FusionAppListParser.decodeImageElement(it)?.size ?: FusionAppListParser.measureImageElementLength(it) } ?: 0
        return Parsed(
            valid = true,
            id = optInt(body, "Id", "id"),
            type = optInt(body, "Type", "type"),
            status = optInt(body, "Status", "status"),
            appName = optString(body, "AppName", "appName"),
            appPackage = optString(body, "AppPackage", "appPackage", "AppPackageName"),
            title = optString(body, "Title", "title"),
            mainText = optString(body, "MainText", "mainText"),
            subText = optString(body, "SubText", "subText"),
            optText = optString(body, "OptText", "optText"),
            btnText = optString(body, "BtnText", "btnText"),
            appIconBytes = appIconBytes,
            infoImageBytes = infoImgBytes,
            appIconBytesLen = appIconLen,
            infoImageBytesLen = infoImgLen,
            optImageBytesLen = optImgLen,
            topKeys = root.keys,
            bodyKeys = body.keys,
        )
    }

    fun buildRespJson(id: Int?, type: Int?, cardClick: Boolean = false): String = buildString {
        append("""{"ScenceDataResp":{"RespCode":100000""")
        if (id != null) append(""","Id":$id""")
        if (type != null) append(""","Type":$type""")
        append(""","CardClick":$cardClick""")
        append("}}")
    }

    private fun optString(obj: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            if (!prim.isString) continue
            val value = prim.content.trim()
            if (value.isNotEmpty() && value != "null") return value
        }
        return null
    }

    private fun optInt(obj: JsonObject, vararg keys: String): Int? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            prim.intOrNull?.let { return it }
            if (prim.isString) prim.content.trim().toIntOrNull()?.let { return it }
        }
        return null
    }
}

/**
 * 融合加密 socket（cmdId=5）531 消息/授权元数据解析器。
 * 字段来源：华为官方 531 MessageData / MessageDataResp 规范：
 * - MessageData.{Type(1通知/2弹框), Status(0创建更新/1移除), Id, Title, MainText, SubText, OptText,
 *   AppPackage, Button1, Button2, Button3, AppIcon, InfoImage}
 * - 响应：
 *   - 通知回执：{"MessageDataResp":{"RespCode":100000,"Id":...,"Type":...}}
 *   - 弹框确认：{"MessageDataResp":{"RespCode":100000,"Id":...,"Type":2,"Button1":bool,"Button2":bool,"Button3":bool}}
 */
internal object FusionMessage531Parser {
    data class Parsed(
        val valid: Boolean,
        val id: Int? = null,
        val type: Int? = null,
        val status: Int? = null,
        val appName: String? = null,
        val title: String? = null,
        val mainText: String? = null,
        val subText: String? = null,
        val optText: String? = null,
        val appPackage: String? = null,
        val button1: String? = null,
        val button2: String? = null,
        val button3: String? = null,
        val appIconBytes: ByteArray? = null,
        val appIconBytesLen: Int = 0,
        val infoImageBytesLen: Int = 0,
        val topKeys: Set<String> = emptySet(),
        val bodyKeys: Set<String> = emptySet(),
    )

    fun typeLabel(type: Int?): String = when (type) {
        1 -> "通知消息"
        2 -> "弹框/授权确认"
        null -> "未知"
        else -> "类型$type"
    }

    fun statusLabel(status: Int?): String = when (status) {
        0 -> "创建/更新"
        1 -> "移除"
        null -> "未知"
        else -> "状态$status"
    }

    fun parse(jsonText: String): Parsed {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return Parsed(valid = false)
        val root = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return Parsed(valid = false)
        val body = (root["MessageData"] as? JsonObject)
            ?: (root["messageData"] as? JsonObject)
            ?: root
        val appIconElem = body["AppIcon"] ?: body["appIcon"]
        val infoImgElem = body["InfoImage"] ?: body["infoImage"]
        val appIconBytes = appIconElem?.let { FusionAppListParser.decodeImageElement(it) }
        val appIconLen = appIconBytes?.size ?: FusionAppListParser.measureImageElementLength(appIconElem)
        val infoImgLen = infoImgElem?.let { FusionAppListParser.decodeImageElement(it)?.size ?: FusionAppListParser.measureImageElementLength(it) } ?: 0
        return Parsed(
            valid = true,
            id = optInt(body, "Id", "id"),
            type = optInt(body, "Type", "type"),
            status = optInt(body, "Status", "status"),
            appName = optString(body, "AppName", "appName"),
            title = optString(body, "Title", "title"),
            mainText = optString(body, "MainText", "mainText"),
            subText = optString(body, "SubText", "subText"),
            optText = optString(body, "OptText", "optText"),
            appPackage = optString(body, "AppPackage", "appPackage", "AppPackageName"),
            button1 = optButtonText(body, "Button1", "button1"),
            button2 = optButtonText(body, "Button2", "button2"),
            button3 = optButtonText(body, "Button3", "button3"),
            appIconBytes = appIconBytes,
            appIconBytesLen = appIconLen,
            infoImageBytesLen = infoImgLen,
            topKeys = root.keys,
            bodyKeys = body.keys,
        )
    }

    fun buildRespJson(id: Int?, type: Int?, clickedButtonIndex: Int? = null): String = buildString {
        append("""{"MessageDataResp":{"RespCode":100000""")
        if (id != null) append(""","Id":$id""")
        if (type != null) append(""","Type":$type""")
        if (clickedButtonIndex != null) {
            append(""","Button1":${clickedButtonIndex == 1}""")
            append(""","Button2":${clickedButtonIndex == 2}""")
            append(""","Button3":${clickedButtonIndex == 3}""")
        }
        append("}}")
    }

    private fun optButtonText(obj: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val elem = obj[key] ?: continue
            when (elem) {
                is JsonPrimitive -> {
                    if (!elem.isString) continue
                    val value = elem.content.trim()
                    if (value.isNotEmpty() && value != "null") return value
                }
                is JsonObject -> {
                    val nested = optString(elem, "BtnText", "btnText", "Text", "text", "Title", "title", "Name", "name")
                    if (nested != null) return nested
                }
                else -> continue
            }
        }
        return null
    }

    private fun optString(obj: JsonObject, vararg keys: String): String? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            if (!prim.isString) continue
            val value = prim.content.trim()
            if (value.isNotEmpty() && value != "null") return value
        }
        return null
    }

    private fun optInt(obj: JsonObject, vararg keys: String): Int? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            prim.intOrNull?.let { return it }
            if (prim.isString) prim.content.trim().toIntOrNull()?.let { return it }
        }
        return null
    }
}

/** 融合 socket 530 场景单帧解析结果。 */
internal data class FusionScene530Event(
    val seq: Int,
    val frameLen: Int,
    val parsed: FusionScene530Parser.Parsed,
    val item: FusionSceneItem?,
)

/** 融合 socket 531 消息/授权单帧解析结果。 */
internal data class FusionMessage531Event(
    val seq: Int,
    val frameLen: Int,
    val parsed: FusionMessage531Parser.Parsed,
    val item: FusionMessageItem?,
    val remembered: Boolean = false,
)

internal enum class Message531Decision { IGNORE, ASK, ALLOW_REMEMBERED }

/**
 * 533 前台应用通知决策（逐分支对齐比亚迪 PhoneCar-SongPlus SDK `HicarDesktopSdk$1.onDataReceive` 0x007a-0x00d5）：
 * 1) 本机已安装 `com.huawei.maps.car.app`：原厂 `updateDelayBuffer(30)` 并回 `{"RespCode":"100000"}`；
 * 2) 否则若 `status == 1 && appType == "video"`：原厂 `updateDelayBuffer(5)` 并回 `{"RespCode":"100000"}`；
 * 3) 否则（`appType != "video"` 或 `status != 1`）：原厂 `updateDelayBuffer(20)` 并回 `{"RespCode":"100000"}`。
 */
internal object HiCar533Policy {
    const val HUAWEI_CAR_MAPS_PACKAGE = "com.huawei.maps.car.app"
    const val DELAY_BUFFER_MAPS_CAR_INSTALLED = 30
    const val DELAY_BUFFER_VIDEO_FOREGROUND = 5
    const val DELAY_BUFFER_DEFAULT = 20

    data class Decision(
        val delayBuffer: Int,
        val branch: String,
        val isVideoForeground: Boolean,
        val huaweiCarMapsInstalled: Boolean,
    )

    fun evaluate(status: Int?, appType: String?, huaweiCarMapsInstalled: Boolean): Decision = when {
        huaweiCarMapsInstalled -> Decision(
            delayBuffer = DELAY_BUFFER_MAPS_CAR_INSTALLED,
            branch = "已安装$HUAWEI_CAR_MAPS_PACKAGE(特判delayBuffer=30)",
            isVideoForeground = status == 1 && appType == "video",
            huaweiCarMapsInstalled = true,
        )
        status == 1 && appType == "video" -> Decision(
            delayBuffer = DELAY_BUFFER_VIDEO_FOREGROUND,
            branch = "video进入前台(delayBuffer=5)",
            isVideoForeground = true,
            huaweiCarMapsInstalled = false,
        )
        else -> Decision(
            delayBuffer = DELAY_BUFFER_DEFAULT,
            branch = "非video或退出前台(status=$status,appType=${appType ?: "-"},恢复delayBuffer=20)",
            isVideoForeground = false,
            huaweiCarMapsInstalled = false,
        )
    }
}

/** 融合加密 socket 单批报文分发结果（528 回执 + 515 媒体 + 530 场景 + 531 授权消息）。 */
internal data class FusionSocketDispatch(
    val receipts528: List<String> = emptyList(),
    val media515: List<FusionMedia515Event> = emptyList(),
    val scene530: List<FusionScene530Event> = emptyList(),
    val message531: List<FusionMessage531Event> = emptyList(),
)

/**
 * 每次连接独立创建的融合桌面状态控制器（严格隔离在融合档；经典/镜像不激活）。
 * 持有 [MutableStateFlow]，UI 订阅 [FusionPresentation] 渲染 CarO 内融合页面。
 */
internal class FusionDesktopController(
    private val attempt: Int,
    private val desktop: DesktopSession?,
    private val presentation: MutableStateFlow<FusionPresentation?>,
    private val cache: FusionAppCache? = null,
    private val readOrder: () -> List<String> = { emptyList() },
    private val writeOrder: (List<String>) -> Unit = {},
    private val schedule: (Long, () -> Unit) -> Unit = { _, _ -> },
    private val renderedNanos: () -> Long = { 0L },
    private val now: () -> Long = System::nanoTime,
    private val trace: (String) -> Unit = {},
    private val appTransitionSettleNs: Long = APP_TRANSITION_SETTLE_MS * 1_000_000L,
    private val minConfirmSettleNs: Long = MIN_CONFIRM_SETTLE_MS * 1_000_000L,
    private val is506Plugged: () -> Boolean = { HiCarCapabilityRegistry.isPlugged(506) },
    private val prewarmIcons: (List<FusionAppItem>) -> Unit = {},
    private val requireVideoReady: Boolean = false,
    private val hasPhoneDataGrant: () -> Boolean = { false },
    private val isFusionActive: () -> Boolean = { desktop?.fusionActive == true },
) {
    companion object {
        // 比亚迪实车 528 下发的「智慧桌面」，通过 529 让手机恢复已暂停的显示服务。
        const val HICAR_DESKTOP_PACKAGE = "com.huawei.hicar"
        const val HICAR_LAUNCHER_PACKAGE = "com.huawei.hicar.launcher"
        // 手机侧直接拉起前台（532 Background=false / 摇一摇流转）且尚无包名时的投屏来源标识。
        const val EXTERNAL_FOREGROUND_SOURCE = "phone_foreground"
        // 实车录屏：打开非智慧桌面应用时，529 确认后的首帧仍可能停留旧画面并播放约 250~400ms 过渡动画。
        const val APP_TRANSITION_SETTLE_MS = 400L
        const val MIN_CONFIRM_SETTLE_MS = 550L
        const val PARK_ONLY_NOTICE = "行车中仅 P 档可用"
        const val TRANSIENT_NOTICE_MS = 2_500L
        const val QUEUED_LAUNCH_TIMEOUT_MS = 15_000L

        /**
         * 从 537（FOREGROUND_APP_CHANGE_DATA）JSON 提取前台应用包名与是否进入前台。
         * 仅读取常见客观字段，解析不到返回 null to false，绝不编造包名。
         */
        fun parse537ForegroundChange(rawJson: String): Pair<String?, Boolean> {
            val trimmed = rawJson.trim()
            if (!trimmed.startsWith("{")) return null to false
            val root = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                ?: return null to false
            val body = (root["data"] as? JsonObject)
                ?: (root["Data"] as? JsonObject)
                ?: (root["appInfo"] as? JsonObject)
                ?: root
            val pkgKeys = listOf("AppPackage", "appPackage", "packageName", "PackageName", "appName", "AppName", "pkg")
            var pkg: String? = null
            for (k in pkgKeys) {
                val prim = (body[k] as? JsonPrimitive) ?: (root[k] as? JsonPrimitive) ?: continue
                if (!prim.isString) continue
                val v = prim.content.trim()
                if (v.isNotEmpty() && v != "null") {
                    pkg = v
                    break
                }
            }
            val status = (body["status"] as? JsonPrimitive)?.intOrNull
                ?: (body["Status"] as? JsonPrimitive)?.intOrNull
                ?: (root["status"] as? JsonPrimitive)?.intOrNull
                ?: (root["Status"] as? JsonPrimitive)?.intOrNull
            val bg = ((body["Background"] as? JsonPrimitive) ?: (body["background"] as? JsonPrimitive))
                ?.content?.lowercase()?.let {
                    when (it) {
                        "true" -> true
                        "false" -> false
                        else -> null
                    }
                }
            val entering = when {
                bg == true -> false
                status == 0 -> false
                pkg != null -> true
                else -> false
            }
            return pkg to entering
        }
    }

    private var closed = false
    private val enabled: Boolean get() = !closed && isFusionActive()
    private var cachedPhone: String? = null
    private var controlReady = false
    private var videoReady = !requireVideoReady
    private val launchReady: Boolean get() = controlReady && videoReady
    private var queuedSend: ((Long) -> Unit)? = null
    private var written = false
    private var launchId = 0L
    private var noticeId = 0L
    private var latestDrivingMode: Int? = null
    private var latest506Plugged: Boolean = is506Plugged()
    private var latestForegroundApp: String? = null
    private var launching: String? = null
    private var clickedAt = 0L
    private var foregroundAt: Long? = null
    private var acknowledgedAt: Long? = null
    val listLoaded: Boolean get() = presentation.value?.let { it.attempt == attempt && it.listLoaded } == true
    val hasApps: Boolean get() = presentation.value?.let { it.attempt == attempt && it.apps.isNotEmpty() } == true

    private fun initial() = FusionPresentation(
        attempt = attempt,
        phoneLauncherSupport = desktop?.phoneLauncherSupport,
        drivingRestrictionEnabled = latest506Plugged,
        drivingMode = latestDrivingMode,
    )

    // 稳定排序保留未保存应用的手机下发顺序。仅排序实际存在的条目，不补回卸载项。
    private fun ordered(apps: List<FusionAppItem>, order: List<String> = readOrder()): List<FusionAppItem> {
        if (order.isEmpty()) return apps
        val rank = order.withIndex().associate { it.value to it.index }
        return apps.sortedBy { rank[it.packageName] ?: Int.MAX_VALUE }
    }

    fun saveOrder(id: Int, packages: List<String>) {
        if (id != attempt || !enabled) return
        val apps = presentation.value?.takeIf { it.attempt == attempt }?.apps ?: return
        // 落位与 528 竞态时仍以手机列表为准，剔除已卸载项并追加新应用。
        val sorted = ordered(apps, packages)
        val order = sorted.map { it.packageName }
        writeOrder(order)
        update { it.copy(apps = sorted) }
        trace("融合排序已保存 共=${order.size} 顺序=$order")
    }

    fun activateIfFusion() {
        if (!enabled) return
        if (presentation.value?.attempt != attempt) {
            presentation.value = initial()
            trace("连接就绪 currentDesktop=2 → 融合页，投屏隐藏")
        }
        val phone = desktop?.pairedPhoneAddress
        if (phone == null) {
            trace("无有效配对地址，不使用融合缓存")
            return
        }
        if (cachedPhone == phone) return
        if (cachedPhone != null) {
            returnToGrid(reason = "配对设备变化")
            presentation.value = initial()
        }
        cachedPhone = phone
        cache?.read(phone) { apps ->
            val sorted = ordered(apps)
            // 在后台缓存线程先按展示顺序预解码进 LruCache，首次进入融合页即同步命中不闪首字母。
            prewarmIcons(sorted)
            schedule(0) {
                if (enabled && !listLoaded && desktop?.pairedPhoneAddress == phone) {
                    trace("融合缓存${if (sorted.isEmpty()) "未命中" else "命中"}，应用数=${sorted.size}")
                    update { it.copy(apps = sorted) }
                }
            }
        }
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

    fun onSocketData(report: FusionAppSocketProbe.FeedReport): FusionSocketDispatch {
        if (!enabled) return FusionSocketDispatch()
        val receipts528 = mutableListOf<String>()
        val media515 = mutableListOf<FusionMedia515Event>()
        val scene530 = mutableListOf<FusionScene530Event>()
        val message531 = mutableListOf<FusionMessage531Event>()
        for (frame in report.frames) {
            if (frame.frameType != 528 && frame.frameType != 515 && frame.frameType != 530 && frame.frameType != 531) continue
            val verified = frame.attempts.firstOrNull {
                it.succeeded && it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128
            } ?: continue
            val text = verified.plaintextText ?: continue
            when (frame.frameType) {
                515 -> {
                    val parsed = FusionMedia515Parser.parse(text)
                    val prev = presentation.value?.takeIf { it.attempt == attempt }?.media
                    val (merged, trackChanged) = FusionMedia515Parser.merge(prev, parsed)
                    val statusChanged = parsed.status != null && parsed.status != prev?.status
                    val trackOrStatusChanged = trackChanged || statusChanged || (prev == null && merged != null)
                    update { cur ->
                        cur.copy(
                            receivedMedia = true,
                            media = merged,
                            socketStatus = if (!cur.listLoaded && !cur.receivedMedia) {
                                "已收到手机媒体数据，等待 528 应用列表"
                            } else cur.socketStatus,
                        )
                    }
                    media515 += FusionMedia515Event(
                        seq = frame.seq,
                        frameLen = frame.frameLen,
                        parsed = parsed,
                        merged = merged,
                        trackOrStatusChanged = trackOrStatusChanged,
                        trackChanged = trackChanged,
                    )
                }
                530 -> {
                    val parsed = FusionScene530Parser.parse(text)
                    val item = if (parsed.valid) {
                        val effectiveId = parsed.id ?: (parsed.type ?: 0)
                        FusionSceneItem(
                            id = effectiveId,
                            type = parsed.type,
                            status = parsed.status,
                            appName = parsed.appName,
                            appPackage = parsed.appPackage,
                            title = parsed.title,
                            mainText = parsed.mainText,
                            subText = parsed.subText,
                            optText = parsed.optText,
                            btnText = parsed.btnText,
                            appIconBytes = parsed.appIconBytes,
                            infoImageBytes = parsed.infoImageBytes,
                            appIconBytesLen = parsed.appIconBytesLen,
                            infoImageBytesLen = parsed.infoImageBytesLen,
                            optImageBytesLen = parsed.optImageBytesLen,
                            rawKeys = parsed.bodyKeys,
                        )
                    } else null
                    if (item != null) {
                        update { cur ->
                            val next = cur.scenes.filterNot { it.id == item.id }.let { kept ->
                                if (parsed.status == 1) kept else kept + item
                            }
                            cur.copy(scenes = next)
                        }
                    }
                    scene530 += FusionScene530Event(frame.seq, frame.frameLen, parsed, item)
                }
                531 -> {
                    val parsed = FusionMessage531Parser.parse(text)
                    val item = if (parsed.valid) {
                        val effectiveId = parsed.id ?: frame.seq
                        FusionMessageItem(
                            id = effectiveId,
                            type = parsed.type,
                            status = parsed.status,
                            appName = parsed.appName,
                            title = parsed.title,
                            mainText = parsed.mainText,
                            subText = parsed.subText,
                            optText = parsed.optText,
                            appPackage = parsed.appPackage,
                            button1 = parsed.button1,
                            button2 = parsed.button2,
                            button3 = parsed.button3,
                            appIconBytes = parsed.appIconBytes,
                            appIconBytesLen = parsed.appIconBytesLen,
                            infoImageBytesLen = parsed.infoImageBytesLen,
                            rawKeys = parsed.bodyKeys,
                        )
                    } else null
                    val remembered = parsed.id != null && item?.isPhoneDataRequest == true && hasPhoneDataGrant()
                    if (item != null) {
                        update { cur ->
                            val next = cur.messages.filterNot { it.id == item.id }.let { kept ->
                                if (parsed.status == 1 || remembered) kept else kept + item
                            }
                            cur.copy(messages = next)
                        }
                    }
                    message531 += FusionMessage531Event(frame.seq, frame.frameLen, parsed, item, remembered)
                }
                else -> acceptList(text, verified.jsonObservation)?.let { receipts528 += it }
            }
        }
        return FusionSocketDispatch(
            receipts528 = receipts528,
            media515 = media515,
            scene530 = scene530,
            message531 = message531,
        )
    }

    /** 用户点击 531 弹框按钮后从状态移除对应消息，避免重复提示。 */
    fun dismissMessage531(id: Int) {
        if (!enabled) return
        update { cur -> cur.copy(messages = cur.messages.filterNot { it.id == id }) }
    }

    fun onDmsdp531Message(
        id: Int?,
        msgType: Int?,
        status: Int?,
        appName: String?,
        title: String?,
        mainText: String?,
        subText: String?,
        optText: String?,
        appPackage: String?,
        button1: String?,
        button2: String?,
        button3: String?,
        canReply: Boolean = true,
    ): Message531Decision {
        if (!enabled) return Message531Decision.IGNORE
        val effectiveId = id ?: return Message531Decision.IGNORE
        if (status == 1) {
            dismissMessage531(effectiveId)
            return Message531Decision.IGNORE
        }
        val item = FusionMessageItem(
            id = effectiveId,
            type = msgType,
            status = status,
            appName = appName,
            title = title,
            mainText = mainText,
            subText = subText,
            optText = optText,
            appPackage = appPackage,
            button1 = button1,
            button2 = button2,
            button3 = button3,
        )
        if (!item.needsUserConfirmation) return Message531Decision.IGNORE
        if (canReply && item.isPhoneDataRequest && hasPhoneDataGrant()) {
            dismissMessage531(effectiveId)
            return Message531Decision.ALLOW_REMEMBERED
        }
        update { cur ->
            val next = cur.messages.filterNot { it.id == item.id } + item
            cur.copy(messages = next)
        }
        trace("DMSDP 531 授权弹框入队 Id=$effectiveId Title=${title ?: appName ?: "-"} Main=${mainText ?: "-"} Buttons=[1:${button1 ?: "-"},2:${button2 ?: "-"},3:${button3 ?: "-"}]")
        return Message531Decision.ASK
    }

    /** 收到 542 导航接力地址（对照比亚迪 HicarHandoffSdk$4：address 按 "|" 拆出地名/全址）后保存供融合桌面提示跳转导航。 */
    fun onNavRelayReceived(address: String?, latitude: Double?, longitude: Double?) {
        if (!enabled) return
        val hasCoords = latitude != null && longitude != null && (latitude != 0.0 || longitude != 0.0)
        if (address.isNullOrBlank() && !hasCoords) return
        val title = address?.split("|")?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: address?.trim()?.takeIf { it.isNotEmpty() }
            ?: "%.5f, %.5f".format(latitude ?: 0.0, longitude ?: 0.0)
        val state = FusionNavRelayState(
            title = title,
            address = address?.trim()?.takeIf { it.isNotEmpty() },
            latitude = latitude,
            longitude = longitude,
        )
        trace("542 导航接力已更新 title=$title address=${state.address ?: "-"} lat=$latitude lng=$longitude")
        update { cur -> cur.copy(navRelay = state) }
    }

    fun dismissNavRelay() {
        if (!enabled) return
        update { cur -> cur.copy(navRelay = null) }
    }

    /**
     * 545 重置 SDK 数据（对照华为 SDK `DmsdpAdapter.dataReceive` 0x47ec96）：
     * 清空 528 应用列表内存与磁盘缓存、清空内存图标缓存并刷新融合桌面，下次连接或本次刷新重新全量拉取列表。
     */
    fun onResetSdkData(
        clearMemoryIcons: () -> Int = { 0 },
        onRefreshApps: () -> Unit = {},
    ): Pair<Int, Int> {
        val beforeMemApps = presentation.value?.takeIf { it.attempt == attempt }?.apps?.size ?: 0
        val beforeMemIcons = clearMemoryIcons()
        cachedPhone = null
        cache?.clear { beforeDiskApps, beforeDiskIcons ->
            trace("545 磁盘缓存清理汇总：应用 $beforeDiskApps -> 0，磁盘图标 $beforeDiskIcons -> 0")
        }
        if (enabled) {
            update { cur ->
                cur.copy(
                    apps = emptyList(),
                    listLoaded = false,
                    media = null,
                    scenes = emptyList(),
                    messages = emptyList(),
                    navRelay = null,
                    socketStatus = "收到 545 重置指令，已清空缓存并重新拉取应用列表…",
                    lastActionNotice = "已清空 528 缓存并刷新",
                )
            }
            trace("545 重置融合桌面数据：内存应用 $beforeMemApps -> 0，内存图标 $beforeMemIcons -> 0，触发重新拉取 528 列表")
            onRefreshApps()
        } else {
            trace("545 非融合档已清理缓存：内存应用 $beforeMemApps -> 0，内存图标 $beforeMemIcons -> 0，下次融合连接将重拉列表")
        }
        return beforeMemApps to beforeMemIcons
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
            val before = cur.apps.associateBy { it.packageName }
            val merged = when (action) {
                "del" -> {
                    val removed = parsed.apps.mapTo(hashSetOf()) { it.packageName }
                    cur.apps.filterNot { it.packageName in removed }
                }
                "add", "update" -> cur.apps.associateByTo(linkedMapOf()) { it.packageName }.apply {
                    for (app in parsed.apps) {
                        val old = get(app.packageName)
                        val next = if (action == "update" && old != null) {
                            app.copy(
                                iconPngBytes = app.iconPngBytes ?: old.iconPngBytes,
                                name = if ("AppName" in app.rawKeys) app.name else old.name,
                                category = app.category ?: old.category,
                            )
                        } else app
                        put(app.packageName, next)
                    }
                }.values.toList()
                else -> parsed.apps
            }
            val apps = ordered(merged).map { item ->
                val old = before[item.packageName]
                when {
                    old == null -> item
                    old == item -> old
                    old.iconPngBytes.contentEquals(item.iconPngBytes) -> item.copy(iconPngBytes = old.iconPngBytes)
                    else -> item
                }
            }
            val added = apps.count { it.packageName !in before }
            val changed = apps.count { app ->
                before[app.packageName]?.let { old ->
                    old.name != app.name || old.category != app.category || old.iconPngBytes !== app.iconPngBytes
                } == true
            }
            val parkCount = apps.count { it.isParkOnly }
            trace("手机 528 ${action ?: parsed.matchedPath} 增=$added 删=${before.size + added - apps.size} 改=$changed 共=${apps.size} P档应用=$parkCount")
            desktop?.pairedPhoneAddress?.let { phone ->
                if (phone == cachedPhone && (!cur.listLoaded || cur.apps != apps)) cache?.write(phone, apps)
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

    // 以下状态统一在连接调度线程更新。每次点击独立编号，返回、换应用或断开均使旧回调失效。
    fun onControlReady() {
        if (!enabled) return
        controlReady = true
        flushQueuedLaunch("控制通道已加密")
    }

    /** 实车验证：无线冷连时 DeviceSessionReady 早于 VideoStarted 约 5~6 秒，过早发 529 会被手机回 100001；须等视频会话也启动后再出队。 */
    fun onVideoReady() {
        if (!enabled) return
        videoReady = true
        flushQueuedLaunch("投屏通道已就绪")
    }

    private fun flushQueuedLaunch(reason: String) {
        if (!launchReady) return
        val send = queuedSend ?: return
        queuedSend = null
        trace("$reason，出队 $launching，等待=${(now() - clickedAt) / 1_000_000}ms")
        update { it.copy(launchNotice = null) }
        send(launchId)
    }

    private fun showTransientNotice(text: String) {
        val token = ++noticeId
        update { it.copy(launchNotice = text) }
        schedule(TRANSIENT_NOTICE_MS) {
            if (enabled && token == noticeId) {
                update { cur -> if (cur.launchNotice == text) cur.copy(launchNotice = null) else cur }
            }
        }
    }

    fun onDrivingStateChanged(drivingMode: Int?, enabled506: Boolean) {
        if (!enabled) return
        latestDrivingMode = drivingMode
        latest506Plugged = enabled506
        update { cur ->
            val restricted = enabled506 && drivingMode == ParkingReading.DRIVING
            val clearParkNotice = !restricted && cur.launchNotice == PARK_ONLY_NOTICE
            cur.copy(
                drivingRestrictionEnabled = enabled506,
                drivingMode = drivingMode,
                launchNotice = if (clearParkNotice) null else cur.launchNotice,
            )
        }
    }

    fun requestLaunch(pkg: String, send: (Long) -> Unit) {
        if (!enabled || pkg.isBlank()) return
        val current = presentation.value?.takeIf { it.attempt == attempt }
        val app = current?.apps?.firstOrNull { it.packageName == pkg }
        if (current?.isDrivingRestricted == true && app?.isParkOnly == true) {
            trace("行车中拦截 P 档应用 $pkg (AppType=${app.category})")
            showTransientNotice(PARK_ONLY_NOTICE)
            return
        }
        if (launching == pkg && written && now() - clickedAt < 2_500_000_000L) {
            trace("应用 $pkg 正在拉起中，忽略重复点击")
            return
        }
        if (queuedSend != null) trace("替换排队点击 $launching → $pkg")
        val queued = !launchReady
        val id = beginLaunch(pkg, notice = if (queued) "连接就绪后自动打开…" else null)
        schedule(QUEUED_LAUNCH_TIMEOUT_MS) {
            if (enabled && id == launchId && !written && launching != null) {
                returnToGrid("打开应用超时，请重试", reason = "打开 $pkg 超时", transient = true)
            }
        }
        if (!queued) send(id) else {
            trace("529 排队 $pkg，等待连接与投屏通道就绪(control=$controlReady,video=$videoReady)")
            queuedSend = send
        }
    }

    fun beginLaunch(pkg: String, notice: String? = null): Long {
        if (!enabled) return -1
        launchId++
        queuedSend = null
        written = false
        launching = pkg
        clickedAt = now()
        foregroundAt = null
        acknowledgedAt = null
        trace("点击应用 $pkg → 等待 529，投屏隐藏")
        update { it.copy(projectionSource = null, launchNotice = notice) }
        return launchId
    }

    fun on529Queued(id: Long, sent: Boolean, plugged: Boolean) {
        if (!enabled || id != launchId || launching == null) return
        if (!sent) {
            val userNotice = if (plugged) "连接尚未就绪，请稍候重试" else "融合应用启动开关已关闭"
            val logReason = if (plugged) "529 发送失败，连接未就绪" else "529 已关闭，无法启动应用"
            returnToGrid(userNotice, reason = logReason, transient = true)
            return
        }
        if (written) return
        written = true
        val sentAt = now()
        var firstFrameObservedAt: Long? = null
        trace("529 已发送 $launching → 等待 532 前台或同包 529 成功，随后等待新上屏帧")
        fun checkFrame() {
            if (!enabled || id != launchId) return
            val pkg = launching ?: return
            val foreground = foregroundAt
            val frame = renderedNanos()
            // 实车回后台有 532=true，重新打开 APP 只回同包成功，不一定发 532=false。
            // 忽略确认前的画面，任何新的后台通知仍立即取消本次启动。
            val confirmed = foreground ?: acknowledgedAt
            val hasFreshFrame = confirmed != null && frame > maxOf(sentAt, confirmed)
            val currentNow = now()
            if (hasFreshFrame && firstFrameObservedAt == null) {
                firstFrameObservedAt = currentNow
            }
            val ready = if (pkg == HICAR_DESKTOP_PACKAGE) {
                hasFreshFrame
            } else {
                val firstSeen = firstFrameObservedAt
                firstSeen != null && confirmed != null &&
                    currentNow - firstSeen >= appTransitionSettleNs &&
                    currentNow - confirmed >= minConfirmSettleNs
            }
            val elapsed = currentNow - sentAt
            if (!ready && elapsed < 3_000_000_000L) {
                schedule(16, ::checkFrame)
                return
            }
            val reason = if (ready) {
                "首帧 确认=${if (foreground != null) "532" else "529"} 帧=${(frame - clickedAt) / 1_000_000}ms 揭幕=${(currentNow - clickedAt) / 1_000_000}ms"
            } else "3秒超时 532前台=${foreground != null} 同包529=${acknowledgedAt != null} 帧时间=$frame"
            trace("融合页 → 投屏 $pkg $reason")
            launching = null
            update { it.copy(projectionSource = pkg, launchNotice = null) }
        }
        checkFrame()
    }

    fun on529Result(appPackage: String?, respCode: Int?, description: String?) {
        if (!enabled) return
        val notice = "529 应答 RespCode=${respCode ?: "-"} app=${appPackage ?: "-"} ${description.orEmpty()}".trim()
        val target = launching ?: presentation.value?.projectionSource
        if (respCode == 100000 && appPackage != null && appPackage == launching && queuedSend == null && acknowledgedAt == null) {
            acknowledgedAt = now()
            trace("529 同包成功 $appPackage，等待确认后新帧")
        }
        if (target != null && (appPackage == null || appPackage == target) &&
            (respCode == 100001 || respCode == 100002)
        ) {
            val userNotice = if (respCode == 100002) "手机上未找到该应用" else "应用暂未就绪，请重试"
            returnToGrid(userNotice, reason = notice, transient = true)
        }
        update { it.copy(lastActionNotice = notice) }
    }

    fun on532BackgroundChanged(
        background: Boolean?,
        rawPayload: String? = null,
        form: String? = null,
        authorized: Boolean? = null,
        respCode: String? = null,
    ) {
        if (!enabled || background == null) return
        val currentSource = presentation.value?.projectionSource
        val rawDesc = rawPayload?.takeIf { it.isNotBlank() } ?: "Background=$background"
        val formDesc = form ?: "ProjectAction"
        val decision = when {
            queuedSend != null -> "保留排队点击($launching)"
            background -> if (formDesc == "AuthorizedData") "已授权隐藏投屏回融合页" else "隐藏投屏回融合页"
            launching != null -> "529启动中记录前台等待过渡期揭层($launching)"
            else -> if (formDesc == "AuthorizedData") "未授权无条件揭开投屏层" else "无条件揭开投屏层"
        }
        trace(
            "532 形态=$formDesc 原始=$rawDesc Authorized=$authorized RespCode=${respCode ?: "-"} " +
                "后台=${presentation.value?.last532Background} → $background " +
                "决定=$decision 当前应用=${currentSource ?: "融合页"} 已知前台=$latestForegroundApp 等待=$launching",
        )
        if (queuedSend != null) {
            trace("启动阶段的 532 不改变待发点击 $launching")
        } else if (background) {
            val hideReason = if (formDesc == "AuthorizedData") {
                "532 AuthorizedData Authorized=true 已授权回融合页"
            } else {
                "532 手机切后台 entryMode=FUSION"
            }
            returnToGrid(reason = hideReason)
        } else if (launching != null) {
            if (foregroundAt == null) foregroundAt = now()
        } else {
            val target = currentSource ?: latestForegroundApp ?: EXTERNAL_FOREGROUND_SOURCE
            val revealReason = if (formDesc == "AuthorizedData") {
                "532 AuthorizedData Authorized=false 未授权拉起投屏"
            } else {
                "532 Background=false 无条件揭层"
            }
            trace("融合页 → 投屏 $target 原因=$revealReason（当前=${currentSource ?: "融合页"}）")
            update { it.copy(projectionSource = target, launchNotice = null) }
        }
        update { it.copy(last532Background = background) }
    }

    /**
     * 摇一摇流转 / 手机侧直接把应用推到前台时（533 status=1 或 537 前台应用切换）：
     * - 不破坏点图标 529 打开应用的既有过渡揭层时序（launching != null 或 queuedSend != null 时仅记录包名）；
     * - 其余场景收到非桌面真实应用前台时无条件揭开投屏层，避免应用被融合桌面遮挡。
     */
    fun onExternalForegroundApp(
        appPackage: String?,
        source: String,
        enteringForeground: Boolean,
        rawPayload: String? = null,
    ) {
        if (!enabled) return
        val pkg = appPackage?.trim()?.takeIf { it.isNotEmpty() }
        val currentSource = presentation.value?.projectionSource
        if (enteringForeground && pkg != null) {
            latestForegroundApp = pkg
        } else if (!enteringForeground && pkg != null && latestForegroundApp == pkg) {
            latestForegroundApp = null
        }
        val isLauncher = pkg == null || pkg == HICAR_DESKTOP_PACKAGE || pkg == HICAR_LAUNCHER_PACKAGE
        val decision = when {
            !enteringForeground -> "仅记录退出前台(保持当前画面)"
            isLauncher -> "桌面/空包名不自动揭层"
            queuedSend != null || launching != null -> "529启动中保持现有揭层时序($launching)"
            else -> "无条件揭开投屏层($pkg)"
        }
        trace(
            "外部前台($source) 原始=${rawPayload ?: "-"} 进入前台=$enteringForeground 应用=${pkg ?: "-"} " +
                "决定=$decision 当前=${currentSource ?: "融合页"} 等待=$launching",
        )
        if (enteringForeground && !isLauncher && queuedSend == null && launching == null) {
            val target = pkg!!
            if (currentSource != target) {
                trace("融合页 → 投屏 $target 原因=手机侧/摇一摇前台应用($source)无条件揭层")
            }
            update { it.copy(projectionSource = target, launchNotice = null) }
        }
    }

    private fun returnToGrid(notice: String? = null, reason: String = notice ?: "返回", transient: Boolean = false) {
        trace("${presentation.value?.projectionSource ?: "融合页"} → 融合页，投屏隐藏，原因=$reason，取消=$launching")
        launchId++
        queuedSend = null
        launching = null
        update { it.copy(projectionSource = null, launchNotice = notice) }
        if (transient && notice != null) showTransientNotice(notice)
    }

    /** 手机没有按钮 ID。灰箭头/车标由手机绘制，按暂停前显示的内容记录来源。 */
    fun onProjectionPaused() {
        if (!enabled) return
        val source = presentation.value?.projectionSource
        val origin = when (source) {
            HICAR_DESKTOP_PACKAGE -> "HiCar 画面（品牌主页路径）"
            null -> "融合页"
            else -> "应用 $source（灰箭头路径）"
        }
        trace("ProjectionPaused entryMode=FUSION $origin → 保持 CarO 前台，返回融合页")
        // 开机时手机会主动暂停一次，网格已可见时不打断缓存应用排队。
        if (source != null || (launching != null && (foregroundAt != null || acknowledgedAt != null))) {
            returnToGrid(reason = "手机暂停 $origin")
        }
    }

    /** 从协议线程切回界面线程，期间用户可能已进入另一个应用。 */
    fun returnHomeIfShowing(expectedSource: String, reason: String) {
        val current = presentation.value
        if (!enabled || current?.attempt != attempt || current.projectionSource != expectedSource) {
            trace("跳过本地 Home，投屏来源或会话已变化：$reason")
            return
        }
        returnToGrid(reason = reason)
    }

    fun showOverlay(id: Int, reason: String = "返回") {
        if (id != attempt || !enabled) return
        returnToGrid(reason = reason)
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
        closed = true
        launchId++
        queuedSend = null
        launching = null
        if (presentation.value?.attempt == attempt) {
            presentation.value = null
        }
    }

    private inline fun update(transform: (FusionPresentation) -> FusionPresentation) {
        val current = presentation.value?.takeIf { it.attempt == attempt }
            ?: initial()
        presentation.value = transform(current)
    }
}
