package io.github.dongshull.caro.diagnostics

import io.github.dongshull.caro.projection.api.ProjectionLogProfile
import java.util.Locale

/**
 * 诊断日志处理管线（纯 JVM 逻辑，单元测试全覆盖）：
 * 1. **分通道路由**：将「App 运行日志」与各投屏协议「连接日志」（`HiCar`、`CarPlay` 及未来 `ICCOA CarLink`）清晰分开，
 *    自动为每行打上 `[App]` / `[HiCar]` / `[CarPlay]` / `[CarLink]` 标识；
 * 2. **全中文语义解析**：把底层英文协议日志（CarPlay/AirPlay/iAP2/MFi、MediaCodec、蓝牙、网络、崩溃异常等）
 *    解析为易读中文；无法精准解析的底层英文行保留原文，不丢失任何关键信息；
 * 3. **可切换关键信息脱敏**：支持一键开启/关闭脱敏（MAC、IP、Wi-Fi SSID/密码、公钥/序列号/Token、经纬度、手机号）。
 */
internal object DiagnosticsLogPipeline {
    const val CHANNEL_ALL = "all"
    const val CHANNEL_APP = "app"
    const val BADGE_APP = "App"

    /** 筛选栏通道定义。 */
    data class ChannelTab(
        val id: String,
        val badge: String,
        val isConnectionProtocol: Boolean,
    )

    /** 自动识别的异常严重程度（不仅按日志级别 W/E/F/A，还自动识别内容中的异常/超时/失败/崩溃/断连信号）。 */
    enum class AnomalyLevel { NONE, WARN, ERROR }

    /** 异常分类：区分「应用异常」与「环境噪声（BYD aplog 轮转 EOF / 系统音频框架常规通知）」。 */
    enum class AnomalyCategory { NONE, APP, ENV_NOISE }

    /** 单行日志经过通道归类、中文解析、异常识别与双版本（脱敏/原始）渲染后的结构。 */
    data class ParsedLine(
        val channelId: String,
        val channelBadge: String,
        val kind: DiagnosticsReport.LineKind,
        val redactedFormatted: String,
        val rawFormatted: String,
        val anomaly: AnomalyLevel = AnomalyLevel.NONE,
        val anomalyCategory: AnomalyCategory = if (anomaly != AnomalyLevel.NONE) AnomalyCategory.APP else AnomalyCategory.NONE,
        val level: Char? = null,
    ) {
        val isConnectionLog: Boolean get() = channelId != CHANNEL_APP
        val isAnomaly: Boolean get() = anomaly != AnomalyLevel.NONE && anomalyCategory == AnomalyCategory.APP
        val isEnvNoise: Boolean get() = anomalyCategory == AnomalyCategory.ENV_NOISE

        fun formatted(redact: Boolean): String = if (redact) redactedFormatted else rawFormatted

        /** 用于时间段自动落盘文件的行格式：仅真实应用异常行加注【异常】/【严重异常】标签便于快速检索。 */
        fun archivedLine(): String {
            val base = redactedFormatted
            if (anomalyCategory != AnomalyCategory.APP) return base
            return when (anomaly) {
                AnomalyLevel.ERROR -> "【严重异常】$base"
                AnomalyLevel.WARN -> "【异常】$base"
                AnomalyLevel.NONE -> base
            }
        }
    }

    /** 根据已注册协议列表动态生成筛选按钮顺序：全部 → App → HiCar → CarPlay →（未来 CarLink 等）。 */
    fun channelTabs(profiles: List<ProjectionLogProfile>): List<ChannelTab> {
        val out = ArrayList<ChannelTab>(profiles.size + 2)
        out += ChannelTab(CHANNEL_ALL, "全部", isConnectionProtocol = false)
        out += ChannelTab(CHANNEL_APP, BADGE_APP, isConnectionProtocol = false)
        val seen = HashSet<String>().apply {
            add(CHANNEL_ALL)
            add(CHANNEL_APP)
        }
        for (p in profiles) {
            val id = p.channelId.trim().lowercase(Locale.ROOT)
            if (id.isNotEmpty() && seen.add(id)) {
                out += ChannelTab(id, p.badge, isConnectionProtocol = true)
            }
        }
        return out
    }

    /**
     * 解析一行原始日志：识别通道、做中文语义解析，并分别产出脱敏版与原始版展示文本。
     * [customTranslator] 可注入协议后端自身的 [io.github.dongshull.caro.projection.api.ProjectionBackend.formatDiagnosticLine]。
     */
    fun parseLine(
        rawLine: String,
        profiles: List<ProjectionLogProfile>,
        customTranslator: ((channelId: String, tag: String, message: String) -> String?)? = null,
    ): ParsedLine {
        val baseKind = DiagnosticsReport.classifyLine(rawLine)
        val parts = splitThreadtime(rawLine)
        if (parts == null) {
            val brief = splitBriefLine(rawLine)
            val briefNoiseNotice = brief != null && shouldDemoteNoiseNotice(brief.tag, brief.message)
            val briefLevel = brief?.let { if (briefNoiseNotice && (it.level == 'W' || it.level == 'E')) 'D' else it.level }
            val translatedBase = translateNonThreadtime(rawLine)
            val translated = if (brief != null && briefLevel != null && briefLevel != brief.level && translatedBase === rawLine) {
                "$briefLevel${rawLine.substring(1)}"
            } else {
                translatedBase
            }
            val channel = detectExplicitChannel(rawLine, profiles)
            val envNoise = briefNoiseNotice || isSystemEnvNoiseExcludingNotices(
                tag = brief?.tag.orEmpty(),
                rawLine = rawLine,
                message = brief?.message ?: translated,
            )
            val anomaly = if (envNoise) {
                AnomalyLevel.NONE
            } else {
                detectAnomalyCore(level = briefLevel, rawLine = rawLine, message = translated)
            }
            val category = when {
                envNoise -> AnomalyCategory.ENV_NOISE
                anomaly != AnomalyLevel.NONE -> AnomalyCategory.APP
                else -> AnomalyCategory.NONE
            }
            val kind = when {
                envNoise -> if (baseKind == DiagnosticsReport.LineKind.MARKER) DiagnosticsReport.LineKind.MARKER else DiagnosticsReport.LineKind.NORMAL
                anomaly != AnomalyLevel.NONE && baseKind == DiagnosticsReport.LineKind.NORMAL -> DiagnosticsReport.LineKind.WARN
                else -> baseKind
            }
            val tagged = if (rawLine.startsWith("===== ") && rawLine.endsWith(" =====")) {
                translated
            } else {
                "[${channel.second}] $translated"
            }
            return ParsedLine(
                channelId = channel.first,
                channelBadge = channel.second,
                kind = kind,
                redactedFormatted = redactSensitive(tagged),
                rawFormatted = tagged,
                anomaly = anomaly,
                anomalyCategory = category,
                level = briefLevel,
            )
        }

        val (channelId, channelBadge) = classifyChannel(parts.tag, parts.message, profiles)
        val cleanMsg = stripDuplicateBadge(parts.message, channelBadge)
        val customZh = customTranslator?.invoke(channelId, parts.tag, cleanMsg)?.takeIf { it.isNotBlank() }
        val localizedMsg = customZh ?: translateMessage(parts.tag, cleanMsg)
        val noiseNotice = shouldDemoteNoiseNotice(parts.tag, cleanMsg)
        val envNoise = noiseNotice ||
            isSystemEnvNoiseExcludingNotices(tag = parts.tag, rawLine = rawLine, message = cleanMsg) ||
            (localizedMsg !== cleanMsg && isSystemEnvNoiseExcludingNotices(tag = parts.tag, rawLine = rawLine, message = localizedMsg))
        val anomaly = if (envNoise) {
            AnomalyLevel.NONE
        } else {
            val scanMsg = if (localizedMsg === cleanMsg) cleanMsg else "$cleanMsg $localizedMsg"
            detectAnomalyCore(level = parts.level, rawLine = rawLine, message = scanMsg)
        }
        val category = when {
            envNoise -> AnomalyCategory.ENV_NOISE
            anomaly != AnomalyLevel.NONE -> AnomalyCategory.APP
            else -> AnomalyCategory.NONE
        }
        val kind = when {
            envNoise -> DiagnosticsReport.LineKind.NORMAL
            anomaly != AnomalyLevel.NONE && baseKind == DiagnosticsReport.LineKind.NORMAL -> DiagnosticsReport.LineKind.WARN
            else -> baseKind
        }
        val tagNote = if (parts.tag.startsWith("CarO", ignoreCase = true) ||
            parts.tag.startsWith("xcertplay", ignoreCase = true) ||
            parts.tag.startsWith("DiPlay", ignoreCase = true)
        ) {
            ""
        } else {
            "${parts.tag}: "
        }
        val level = if (noiseNotice && (parts.level == 'W' || parts.level == 'E')) 'D' else parts.level
        val rawFormatted = "${parts.time} ${level} [$channelBadge] $tagNote$localizedMsg"
        val redactedFormatted = redactSensitive(rawFormatted)
        return ParsedLine(
            channelId = channelId,
            channelBadge = channelBadge,
            kind = kind,
            redactedFormatted = redactedFormatted,
            rawFormatted = rawFormatted,
            anomaly = anomaly,
            anomalyCategory = category,
            level = level,
        )
    }

    /** 根据标签与内容判定归属通道（优先显式标识，其次按已注册协议前缀动态匹配，其余归入 App 运行日志）。 */
    fun classifyChannel(
        tag: String,
        message: String,
        profiles: List<ProjectionLogProfile>,
    ): Pair<String, String> {
        val trimmedTag = tag.trim()
        for (p in profiles) {
            val badgePrefix = "[${p.badge}]"
            if (message.startsWith(badgePrefix, ignoreCase = true)) {
                return p.channelId.lowercase(Locale.ROOT) to p.badge
            }
        }
        if (message.startsWith("[$BADGE_APP]", ignoreCase = true)) {
            return CHANNEL_APP to BADGE_APP
        }
        for (p in profiles) {
            if (p.tagPrefixes.any { prefix -> matchesTagPrefix(trimmedTag, prefix) }) {
                return p.channelId.lowercase(Locale.ROOT) to p.badge
            }
        }
        return CHANNEL_APP to BADGE_APP
    }

    private fun detectExplicitChannel(line: String, profiles: List<ProjectionLogProfile>): Pair<String, String> {
        for (p in profiles) {
            if (line.contains("[${p.badge}]", ignoreCase = true)) {
                return p.channelId.lowercase(Locale.ROOT) to p.badge
            }
        }
        return CHANNEL_APP to BADGE_APP
    }

    private fun matchesTagPrefix(tag: String, prefix: String): Boolean {
        if (tag.equals(prefix, ignoreCase = true)) return true
        if (!tag.startsWith(prefix, ignoreCase = true)) return false
        if (tag.length == prefix.length) return true
        val next = tag[prefix.length]
        return next == '-' || next == '_' || next == ':' || next == '.' || next == ' '
    }

    private fun stripDuplicateBadge(message: String, badge: String): String {
        val token = "[$badge]"
        return if (message.startsWith(token, ignoreCase = true)) {
            message.substring(token.length).trimStart()
        } else {
            message
        }
    }

    /**
     * 关键信息全面脱敏（眼睛关闭/脱敏开启时启用）：
     * - 完整 MAC / 蓝牙地址 → 首尾保留（沿用 DiagnosticsReport.redact 规则）；
     * - IPv4 地址（保留 127.0.0.1 / 0.0.0.0）→ 前两段保留，后两段打码（如 192.168.*.*）；
     * - IPv6 地址 → 保留首段并遮蔽其余地址和作用域；
     * - 邮箱地址 → 整体打码；
     * - Wi-Fi SSID / passphrase / password / token / publicKey / usbIdentifier / 经纬度 / 11 位手机号 → 自动打码。
     */
    fun redactSensitive(text: String): String {
        var out = IPV6_CANDIDATE.replace(text) { match ->
            val address = match.value.substringBefore('%')
            if (isIpv6(address)) "${address.substringBefore(':')}::****" else match.value
        }
        out = DiagnosticsReport.redact(out)
        out = EMAIL.replace(out) { "${it.groupValues[1]}<已脱敏邮箱>" }
        out = PRIVATE_FIELD.replace(out) { match -> "${match.groupValues[1]}${match.groupValues[2]}<已脱敏>" }
        out = SHARE_TOKEN_URL.replace(out) { m -> "${m.groupValues[1]}<已脱敏>" }
        out = IPV4.replace(out) { m ->
            val ip = m.value
            if (ip == "127.0.0.1" || ip == "0.0.0.0") {
                ip
            } else {
                val p = ip.split('.')
                "${p[0]}.${p[1]}.*.*"
            }
        }
        out = GEO_COORD.replace(out) { m -> "${m.groupValues[1]}<已脱敏>" }
        out = CN_MOBILE.replace(out) { m ->
            val num = m.value
            "${num.substring(0, 3)}****${num.substring(7)}"
        }
        return out
    }

    private fun isIpv6(address: String): Boolean {
        val groups = address.split(':')
        val compressed = "::" in address
        if (":::" in address || (compressed && address.indexOf("::") != address.lastIndexOf("::"))) return false
        if ((address.startsWith(':') && !address.startsWith("::")) ||
            (address.endsWith(':') && !address.endsWith("::"))
        ) return false

        val nonEmpty = groups.filter { it.isNotEmpty() }
        val ipv4Tail = nonEmpty.lastOrNull()?.contains('.') == true
        if (ipv4Tail && !IPV4.matches(nonEmpty.last())) return false
        val hextets = if (ipv4Tail) nonEmpty.dropLast(1) else nonEmpty
        if (hextets.any { !IPV6_HEXTET.matches(it) }) return false
        val groupCount = hextets.size + if (ipv4Tail) 2 else 0
        return if (compressed) groupCount < 8 else groupCount == 8
    }

    /**
     * 常见英文协议/系统日志全中文语义解析；无法确定语义的英文原文原样保留，绝不臆造或丢信息。
     */
    fun translateMessage(tag: String, message: String): String {
        val m = message.trim()
        if (m.isEmpty()) return m

        // 1. CarPlay / AirPlay / iAP2 / MFi 结构化英文日志解析
        translateCarPlayMessage(m)?.let { return it }

        // 2. 通用安卓系统 / 崩溃 / 音视频 / 蓝牙 / 网络英文日志解析
        translateSystemMessage(tag, m)?.let { return it }

        // 3. 已含中文或未匹配规则的英文行原样保留
        return m
    }

    private fun translateCarPlayMessage(m: String): String? {
        // 视频首帧 / 尺寸 / 统计 / 离屏 / 失败
        if (m.contains("first frame rendered", ignoreCase = true) || m.contains("rendered first frame", ignoreCase = true)) {
            return "视频解码：首帧画面已上屏"
        }
        if (m.equals("video decoder parked off screen", ignoreCase = true)) {
            return "视频解码：已切至离屏占位画面（退回后台或等待恢复上屏）"
        }
        VIDEO_STATS.find(m)?.let { r ->
            val rx = r.groupValues[1]
            val shown = r.groupValues[2]
            val kbps = r.groupValues[3]
            val p50 = r.groupValues[4]
            return "视频实时统计：接收 ${rx}fps · 上屏 ${shown}fps · 码率 ${kbps}kbps · 解码延迟中位数 ${p50}ms"
        }
        VIDEO_OUTPUT_FORMAT.find(m)?.let { r ->
            return "视频解码：输出格式已就绪（画面尺寸 ${r.groupValues[1]}）"
        }
        VIDEO_DECODER_START.find(m)?.let { r ->
            return "视频解码器已启动（${r.groupValues[1]} · ${r.groupValues[2]}）"
        }
        if (m.startsWith("Video: decoder failed", ignoreCase = true) || m.startsWith("video decoder configure failed", ignoreCase = true)) {
            val err = Regex("""error=([^\s]+)""").find(m)?.groupValues?.get(1)
            val size = Regex("""size=([^\s]+)""").find(m)?.groupValues?.get(1)
            val detail = listOfNotNull(err?.let { "异常=$it" }, size?.let { "尺寸=$it" }).joinToString("，")
            return if (detail.isNotEmpty()) "视频解码器初始化失败（$detail）" else "视频解码器初始化失败：$m"
        }
        VIDEO_RECEIVE_STATS.find(m)?.let { r ->
            val pkts = r.groupValues[1]
            val bytes = r.groupValues[2].toLongOrNull() ?: 0L
            val kb = bytes / 1024L
            val decUs = r.groupValues[3]
            return "视频流接收统计：收到 $pkts 包（约 ${kb}KB），解密均值 ${decUs}μs"
        }
        if (m.startsWith("video first decrypted frame", ignoreCase = true)) {
            return "视频流：已成功解密第一帧加密视频数据"
        }
        if (m.startsWith("video codec config", ignoreCase = true)) {
            val codec = Regex("""codec=([^\s]+)""").find(m)?.groupValues?.get(1) ?: "H264"
            return "视频流：收到编码器配置参数（$codec SPS/PPS）"
        }

        // 扩展初始化状态
        MFI_READY.find(m)?.let { r ->
            return "连接服务已就绪（协议版本 v${r.groupValues[1]}）"
        }
        MFI_SIGN.find(m)?.let { r ->
            return "设备握手签名完成（第 ${r.groupValues[1]} 次）"
        }
        if (m.contains("mfi certificate loaded", ignoreCase = true)) {
            return "扩展连接组件已加载"
        }

        // iAP2 握手与隧道
        when {
            m.contains("AuthenticationSucceeded", ignoreCase = true) ||
                m.contains("authentication-succeeded", ignoreCase = true) ||
                m.contains("authentication accepted", ignoreCase = true) ->
                return "iAP2 通道：握手校验已通过"
            m.contains("RequestAuthenticationCertificate", ignoreCase = true) || m.contains("request-certificate", ignoreCase = true) ->
                return "iAP2 通道：iPhone 请求握手凭证"
            m.contains("AuthenticationCertificate", ignoreCase = true) || m.contains("mfi tx=0xaa01", ignoreCase = true) ->
                return "iAP2 通道：已向 iPhone 发送握手凭证"
            m.contains("RequestAuthenticationChallengeResponse", ignoreCase = true) || m.contains("mfi rx=0xaa02", ignoreCase = true) ->
                return "iAP2 通道：收到 iPhone 随机握手挑战"
            m.contains("AuthenticationResponse", ignoreCase = true) || m.contains("mfi tx=0xaa03", ignoreCase = true) ->
                return "iAP2 通道：已回复挑战签名结果"
            m.contains("identification accepted", ignoreCase = true) ->
                return "iAP2 握手：设备身份识别已接受"
            m.contains("RequestAccessoryWiFiConfigurationInformation", ignoreCase = true) || m.contains("request-wifi-configuration", ignoreCase = true) ->
                return "iAP2 无线：iPhone 请求车机热点 Wi-Fi 参数"
            m.contains("AccessoryWiFiConfigurationInformation", ignoreCase = true) || m.contains("accessory-wifi-configuration", ignoreCase = true) ->
                return "iAP2 无线：已下发车机热点 Wi-Fi 连接参数"
            m.contains("CarPlayAvailability", ignoreCase = true) || m.contains("carplay-availability", ignoreCase = true) ->
                return "iAP2 会话：收到 iPhone CarPlay 可用状态通知"
            m.contains("CarPlayStartSession", ignoreCase = true) || m.contains("carplay-start-session", ignoreCase = true) ->
                return "iAP2 会话：已向 iPhone 发送启动 CarPlay 会话指令"
            m.contains("WirelessCarPlayUpdate", ignoreCase = true) || m.contains("wireless-carplay-update", ignoreCase = true) ->
                return "iAP2 无线：收到无线 CarPlay 状态更新"
            m.contains("DeviceTransportIdentifierNotification", ignoreCase = true) || m.contains("device-transport-identifier", ignoreCase = true) ->
                return "iAP2 无线：收到 iPhone 蓝牙/USB 传输标识"
            m.contains("NowPlayingUpdate", ignoreCase = true) ->
                return "iAP2 媒体：收到 iPhone 正在播放媒体信息更新"
            m.contains("StartNowPlayingUpdates", ignoreCase = true) ->
                return "iAP2 媒体：已订阅 iPhone 正在播放信息"
            m.contains("StartRouteGuidanceUpdates", ignoreCase = true) ->
                return "iAP2 导航：已订阅 iPhone 导航指引信息"
            m.contains("StartCallStateUpdates", ignoreCase = true) || m.contains("startCallStateUpdates", ignoreCase = true) ->
                return "iAP2 通话：已订阅 iPhone 通话状态更新"
            m.contains("iap2 subscriptions sent", ignoreCase = true) ->
                return "iAP2 隧道：媒体/导航/通话状态订阅已发送"
            m.contains("wireless handoff ready; closing Bluetooth bootstrap", ignoreCase = true) ->
                return "无线交接完成：关闭引导蓝牙通道，由 Wi-Fi 维持投屏"
            m.contains("wireless iAP2 tunnel ready", ignoreCase = true) ->
                return "无线 iAP2 加密隧道已就绪"
            m.startsWith("wireless RFCOMM EOF", ignoreCase = true) ->
                return "无线引导蓝牙通道正常关闭（交接完成）"
            m.startsWith("Wi-Fi P2P remembered", ignoreCase = true) ->
                return "Wi-Fi 直连配置已记忆保存"
            m.contains("airplay control encryption enabled", ignoreCase = true) ->
                return "AirPlay 控制通道加密已开启"
        }

        // AirPlay HTTP/RTSP 请求
        AIRPLAY_RX.find(m)?.let { r ->
            val method = r.groupValues[1]
            val path = r.groupValues[2]
            val zhAction = when {
                path.contains("pair-setup", true) -> "首次配对（pair-setup）"
                path.contains("pair-verify", true) -> "会话密钥校验（pair-verify）"
                path.contains("auth-setup", true) -> "MFi 鉴权（auth-setup）"
                path.contains("info", true) -> "查询车机能力（/info）"
                path.contains("feedback", true) -> "心跳保活（/feedback）"
                path.contains("command", true) -> "控制指令（/command）"
                method.equals("SETUP", true) -> "建立音视频流通道（SETUP）"
                method.equals("RECORD", true) -> "开始音视频流传输（RECORD）"
                method.equals("TEARDOWN", true) -> "断开音视频会话（TEARDOWN）"
                else -> "$method $path"
            }
            return "AirPlay 收到请求：$zhAction"
        }
        AIRPLAY_TX.find(m)?.let { r ->
            val status = r.groupValues[1]
            val cseq = r.groupValues[2]
            return "AirPlay 回复应答：状态码 $status（序号 $cseq）"
        }

        // CarPlay 会话生命周期 / 指令 / 设备信息 / 音频
        if (m.startsWith("AirPlay session active", ignoreCase = true)) {
            return "AirPlay 会话已激活（$m）"
        }
        if (m.startsWith("AirPlay session ended", ignoreCase = true)) {
            return "AirPlay 会话已结束（$m）"
        }
        if (m.startsWith("AirPlay device info", ignoreCase = true)) {
            return "收到 iPhone 设备信息（$m）"
        }
        if (m.startsWith("AirPlay command type=", ignoreCase = true)) {
            val cmd = Regex("""type=([^\s]+)""").find(m)?.groupValues?.get(1) ?: ""
            return "收到 AirPlay 控制命令：$cmd"
        }
        if (m.startsWith("AirPlay transport error:", ignoreCase = true)) {
            return "AirPlay 传输异常：${m.substringAfter(':').trim()}"
        }
        if (m.contains("audio focus", ignoreCase = true)) {
            val lowered = m.lowercase(Locale.ROOT)
            return when {
                "loss_transient_can_duck" in lowered -> "音频焦点：暂时压低音量（其他应用播报中）"
                "loss_transient" in lowered -> "音频焦点：暂时失去焦点（已暂停或让出声音）"
                "loss" in lowered -> "音频焦点：失去焦点（被车机其他音源接管）"
                "gain" in lowered -> "音频焦点：已获得播放焦点"
                "abandon" in lowered -> "音频焦点：已释放音频焦点"
                else -> "音频焦点变化：$m"
            }
        }
        if (m.contains("Bluetooth", ignoreCase = true) && m.contains("connect", ignoreCase = true)) {
            if (m.contains("failed", ignoreCase = true) || m.contains("error", ignoreCase = true)) {
                return "蓝牙连接失败：$m"
            }
            if (m.contains("disconnect", ignoreCase = true)) {
                return "蓝牙连接已断开：$m"
            }
            if (m.contains("connected", ignoreCase = true)) {
                return "蓝牙连接已建立：$m"
            }
        }
        if (m.contains("LocalOnlyHotspot", ignoreCase = true) || m.contains("Wi-Fi P2P", ignoreCase = true)) {
            when {
                m.contains("failed", ignoreCase = true) || m.contains("error", ignoreCase = true) ->
                    return "无线热点/直连启动失败：$m"
                m.contains("started", ignoreCase = true) || m.contains("ready", ignoreCase = true) ->
                    return "无线热点/直连已就绪：$m"
                m.contains("stopped", ignoreCase = true) || m.contains("closed", ignoreCase = true) ->
                    return "无线热点/直连已关闭：$m"
            }
        }

        // CarPlay 阶段诊断
        CARPLAY_STAGE.find(m)?.let { r ->
            val stage = r.groupValues[1]
            val zhStage = when (stage) {
                "DiscoveringMfi", "WaitingForMfi" -> "初始化连接环境"
                "MfiReady" -> "连接环境就绪"
                "StartingHotspot" -> "创建无线投屏热点"
                "HotspotReady" -> "无线热点已就绪"
                "WaitingForPairedIphone" -> "等待已配对 iPhone 蓝牙连接"
                "ConnectingBluetooth" -> "建立蓝牙引导通道"
                "RunningWireless" -> "拉起无线 CarPlay 通道"
                "WirelessActive", "WirelessActiveFallback" -> "无线 CarPlay 隧道已激活"
                "DiscoveringIphone", "WaitingForIphone" -> "等待 USB 插入 iPhone"
                "Pairing" -> "等待 iPhone 信任配对"
                "RunningControl" -> "投屏控制会话运行中"
                "ControlEnded" -> "CarPlay 会话已结束"
                "Failed" -> "CarPlay 连接失败"
                else -> stage
            }
            return "CarPlay 状态流转：$zhStage（$stage）"
        }
        return null
    }

    private fun translateSystemMessage(tag: String, m: String): String? {
        if (m.contains("OutOfMemoryError", ignoreCase = true)) {
            return "【严重】内存不足异常（OutOfMemoryError）：$m"
        }
        if (m.contains("SecurityException", ignoreCase = true)) {
            return "系统权限拒绝（SecurityException）：$m"
        }
        if (m.contains("IllegalStateException", ignoreCase = true)) {
            return "组件状态异常（IllegalStateException）：$m"
        }
        if (m.contains("NullPointerException", ignoreCase = true)) {
            return "空指针异常（NullPointerException）：$m"
        }
        if (m.contains("ConnectException", ignoreCase = true) || m.contains("Connection refused", ignoreCase = true)) {
            return "网络连接被拒绝（Connection refused）"
        }
        if (m.contains("CodecException", ignoreCase = true) || (tag.contains("MediaCodec", ignoreCase = true) && m.contains("error", ignoreCase = true))) {
            return "硬件解码器异常（MediaCodec）：$m"
        }
        if (tag.contains("AudioTrack", ignoreCase = true) && (m.contains("error", ignoreCase = true) || m.contains("fail", ignoreCase = true))) {
            return "车机音轨播放异常（AudioTrack）：$m"
        }
        if (m.startsWith("FATAL EXCEPTION:", ignoreCase = true)) {
            val thread = m.substringAfter(':').trim()
            return "【致命崩溃】线程 $thread 发生未捕获异常"
        }
        if (m.contains("java.net.SocketException: Broken pipe", ignoreCase = true)) {
            return "网络连接断开（对端已关闭连接：Broken pipe）"
        }
        if (m.contains("java.net.SocketException: Connection reset", ignoreCase = true)) {
            return "网络连接重置（对端主动断开：Connection reset）"
        }
        if (m.contains("SocketTimeoutException", ignoreCase = true)) {
            return "网络连接或读取超时（SocketTimeoutException）"
        }
        if (m.contains("The surface has been released", ignoreCase = true)) {
            return "视频渲染 Surface 已销毁导致解码器配置失败（The surface has been released）"
        }
        if (m.contains("nativeWindowDisconnect returned an error", ignoreCase = true) ||
            m.contains("Failed to disconnect from surface", ignoreCase = true)
        ) {
            return "系统渲染 Surface 解绑异常（窗口可能已先销毁）"
        }
        if (m.contains("BufferQueue has been abandoned", ignoreCase = true)) {
            return "渲染帧队列已释放（BufferQueue 已关闭）"
        }
        if (tag.equals("BluetoothSocket", ignoreCase = true) && m.startsWith("close()")) {
            return "系统蓝牙连接 Socket 已关闭"
        }
        if (tag.equals("ActivityResultRegistry", ignoreCase = true) && m.contains("Dropping pending result")) {
            return "系统页面回调已丢弃（发起跳转的弹窗已关闭）"
        }
        if (tag.equals("NetworkSecurityConfig", ignoreCase = true) && m.contains("using platform default")) {
            return "系统网络安全策略：使用默认配置"
        }
        if (tag.equals("Looper", ignoreCase = true) && m.startsWith("Slow delivery took")) {
            val ms = Regex("""(\d+ms)""").find(m)?.groupValues?.get(1) ?: ""
            return "主线程消息派发耗时较长（$ms）"
        }
        if (tag.equals("AudioSystem", ignoreCase = true) && m.startsWith("getLatency()")) {
            val latency = Regex("""latency\s+(\d+)""").find(m)?.groupValues?.get(1)
            return if (latency != null) "系统音频输出延迟查询：${latency}ms" else null
        }
        return null
    }

    private fun isTrackSessionNotice(tag: String, message: String): Boolean =
        tag.equals("AudioTrack", ignoreCase = true) && TRACK_SESSION_NOTICE.matches(message.trim())

    private fun isBluetoothServiceNotice(tag: String, message: String): Boolean =
        tag.equals("BluetoothAdapter", ignoreCase = true) &&
            message.trim() == "getBluetoothService() called with no BluetoothManagerCallback"

    private fun shouldDemoteNoiseNotice(tag: String, message: String): Boolean =
        isTrackSessionNotice(tag, message) || isBluetoothServiceNotice(tag, message)

    /**
     * 识别车机环境噪声（不计入「应用异常」，避免稀释真正的问题）：
     * 1. BYD `aplog` 轮转导致的单次 `logcat` EOF 重连（未升级为连续空产出异常）；
     * 2. Android / BYD 音频框架在通话开始/暂停时打出的 E 级常规通知
     *    （`AudioTrack`/`AudioRecord` 的 `notifyTrackSessionId`、`createRecord_l`、`isKaraokeUsbMicDisable` 等）。
     */
    fun isSystemEnvNoise(tag: String, rawLine: String, message: String): Boolean =
        shouldDemoteNoiseNotice(tag, message) || isSystemEnvNoiseExcludingNotices(tag, rawLine, message)

    private fun isSystemEnvNoiseExcludingNotices(tag: String, rawLine: String, message: String): Boolean {
        if (rawLine == "read: unexpected EOF!") return true
        if ("系统日志管道重连" in rawLine || ("系统日志管道中断（EOF）" in rawLine && "无日志产出" !in rawLine)) {
            return true
        }
        if (AUDIO_FRAMEWORK_NOISE_TAGS.any { tag.equals(it, ignoreCase = true) }) {
            if (AUDIO_FRAMEWORK_ROUTINE_PATTERNS.any { message.contains(it, ignoreCase = true) }) {
                return true
            }
        }
        // 0.3.54 附录 B 降噪：投屏 Surface 切换/重建时系统 BufferQueueProducer 常规帧队列释放提示不计入应用异常。
        if (tag.equals("BufferQueueProducer", ignoreCase = true) &&
            (message.contains("abandoned", ignoreCase = true) ||
                message.contains("disconnect", ignoreCase = true) ||
                message.contains("渲染帧队列已释放"))
        ) {
            return true
        }
        return false
    }

    /**
     * 自动识别异常日志：
     * - 级别 E / F / A 直接标为 [AnomalyLevel.ERROR]，W 标为 [AnomalyLevel.WARN]；
     * - 即使日志级别为 I/D，只要内容命中崩溃、异常类名、断流、超时、拒绝、无声、黑屏、ADB/解码/音频失败等关键词，
     *   也会自动识别为异常（同时排除明确无害的 0 异常 / 未发现异常 汇总句）。
     */
    fun detectAnomaly(level: Char?, rawLine: String, message: String): AnomalyLevel {
        if (isSystemEnvNoise(tag = "", rawLine = rawLine, message = message)) return AnomalyLevel.NONE
        return detectAnomalyCore(level, rawLine, message)
    }

    private fun detectAnomalyCore(level: Char?, rawLine: String, message: String): AnomalyLevel {
        if (rawLine.startsWith("===== ") && rawLine.endsWith(" =====")) {
            return if ("丢了" in rawLine || "退出了" in rawLine || "崩溃" in rawLine || "无日志产出" in rawLine) {
                AnomalyLevel.WARN
            } else {
                AnomalyLevel.NONE
            }
        }
        if (level == 'E' || level == 'F' || level == 'A') return AnomalyLevel.ERROR
        if ((level == 'I' || level == 'D') && PERIODIC_AUDIO_SUMMARY.containsMatchIn(message)) {
            return AnomalyLevel.NONE
        }
        if (BENIGN_ANOMALY_PHRASES.any { message.contains(it, ignoreCase = true) }) {
            return if (level == 'W') AnomalyLevel.WARN else AnomalyLevel.NONE
        }
        if (CRITICAL_ANOMALY_PATTERN.containsMatchIn(message)) return AnomalyLevel.ERROR
        if (level == 'W') return AnomalyLevel.WARN
        if (WARN_ANOMALY_PATTERN.containsMatchIn(message)) return AnomalyLevel.WARN
        return AnomalyLevel.NONE
    }

    private data class BriefParts(
        val level: Char,
        val tag: String,
        val message: String,
    )

    /** 解析 `E/AudioTrack( 3210): ...` / `W/BluetoothAdapter: ...` 等非 threadtime 简式 logcat 行。 */
    private fun splitBriefLine(line: String): BriefParts? {
        if (line.length < 4 || line[1] != '/' || "VDIWEFAS".indexOf(line[0]) < 0) return null
        val colon = line.indexOf(':', 2)
        if (colon <= 2) return null
        val rawTag = line.substring(2, colon)
        val paren = rawTag.indexOf('(')
        val tag = (if (paren >= 0) rawTag.substring(0, paren) else rawTag).trim()
        if (tag.isEmpty()) return null
        val msgStart = if (colon + 1 < line.length && line[colon + 1] == ' ') colon + 2 else colon + 1
        val message = if (msgStart <= line.length) line.substring(msgStart) else ""
        return BriefParts(level = line[0], tag = tag, message = message)
    }

    private fun translateNonThreadtime(line: String): String = when {
        line.startsWith("--------- beginning of main") -> "—— 系统主日志缓冲区开始 ——"
        line.startsWith("--------- beginning of system") -> "—— 系统服务日志缓冲区开始 ——"
        line.startsWith("--------- beginning of crash") -> "—— 系统崩溃日志缓冲区开始 ——"
        else -> line
    }

    private data class ThreadtimeParts(
        val time: String,
        val level: Char,
        val tag: String,
        val message: String,
    )

    private fun splitThreadtime(line: String): ThreadtimeParts? {
        val n = line.length
        if (n < 22 || line[2] != '-' || line[5] != ' ' || line[8] != ':' || line[11] != ':' || line[14] != '.') {
            return null
        }
        var i = 15
        if (i >= n || line[i] !in '0'..'9') return null
        while (i < n && line[i] in '0'..'9') i++
        val timeEnd = i
        if (i >= n || line[i] != ' ') return null
        while (i < n && line[i] == ' ') i++
        if (i >= n || line[i] !in '0'..'9') return null
        while (i < n && line[i] in '0'..'9') i++
        if (i >= n || line[i] != ' ') return null
        while (i < n && line[i] == ' ') i++
        if (i >= n || line[i] !in '0'..'9') return null
        while (i < n && line[i] in '0'..'9') i++
        if (i + 2 >= n || line[i] != ' ' || line[i + 2] != ' ') return null
        val level = line[i + 1]
        if ("VDIWEFAS".indexOf(level) < 0) return null
        val tagStart = i + 3
        val colon = line.indexOf(':', tagStart)
        if (colon <= tagStart) return null
        val tag = line.substring(tagStart, colon).trim()
        val msgStart = if (colon + 1 < n && line[colon + 1] == ' ') colon + 2 else colon + 1
        val message = if (msgStart <= n) line.substring(msgStart) else ""
        return ThreadtimeParts(
            time = line.substring(0, timeEnd),
            level = level,
            tag = tag,
            message = message,
        )
    }

    private val VIDEO_STATS = Regex("""video stats rx=([0-9.]+)fps shown=([0-9.]+)fps.*?kbps=(\d+).*?decode p50=(\d+)ms""", RegexOption.IGNORE_CASE)
    private val VIDEO_OUTPUT_FORMAT = Regex("""(?:output format requested|output format size)=([0-9]+x[0-9]+)""", RegexOption.IGNORE_CASE)
    private val VIDEO_DECODER_START = Regex("""Video:\s*decoder=([^\s]+).*?size=([0-9]+x[0-9]+)""", RegexOption.IGNORE_CASE)
    private val VIDEO_RECEIVE_STATS = Regex("""Receive:\s*video packets=(\d+)\s+bytes=(\d+).*?decryptAvgUs=(\d+)""", RegexOption.IGNORE_CASE)
    private val MFI_READY = Regex("""mfi local offline ready protocolMajor=(\d+)\s+certificateBytes=(\d+)""", RegexOption.IGNORE_CASE)
    private val MFI_SIGN = Regex("""mfi local signature count=(\d+)""", RegexOption.IGNORE_CASE)
    private val AIRPLAY_RX = Regex("""airplay rx\s+([A-Z]+)\s+(\S+)""", RegexOption.IGNORE_CASE)
    private val AIRPLAY_TX = Regex("""airplay tx status=(\d+)\s+cseq=(\d+)""", RegexOption.IGNORE_CASE)
    private val CARPLAY_STAGE = Regex("""stage=CarPlayStatus\$?([A-Za-z0-9_]+)""")

    private val PRIVATE_FIELD = Regex(
        """(\b(?:ssid|access_token|accessToken|apiKey|passphrase|password|passwd|psk|secret|publicKey|privateKey|usbTransportIdentifier|usbIdentifier|serialNumber|serial|deviceId|token)|密码|序列号|密钥)(["']?\s*[:=：]\s*)(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^,;，；\r\n]+?(?=\s+(?:[A-Za-z][A-Za-z0-9_-]*|密码|序列号|密钥)\s*[:=：]|[,;，；]|$))""",
        RegexOption.IGNORE_CASE,
    )
    private val SHARE_TOKEN_URL = Regex("""(/d/)[0-9a-fA-F]{16,}""")
    private val IPV4 = Regex("""(?<![0-9.])(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}(?![0-9.])""")
    private val IPV6_CANDIDATE = Regex(
        """(?<![\p{L}\p{N}_:])(?:[0-9A-Fa-f]{0,4}:){2,8}[0-9A-Fa-f]{0,4}(?:\.\d{1,3}){0,3}(?:%[\w.-]*[\w-])?(?![\p{L}\p{N}_:*]|\.\d)""",
    )
    private val IPV6_HEXTET = Regex("[0-9A-Fa-f]{1,4}")
    private val EMAIL = Regex("""(?i)(\b(?:email|e-mail|mail)=|邮箱=)?[\p{L}\p{N}.!#$%&'*+/=?^_`{|}~-]+@[\p{L}\p{N}-]+(?:\.[\p{L}\p{N}-]+)+""")
    private val GEO_COORD = Regex("""((?:lat|lon|latitude|longitude|纬度|经度)\s*[:=：]\s*)-?\d{1,3}\.\d{3,}""", RegexOption.IGNORE_CASE)
    private val CN_MOBILE = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")
    private val TRACK_SESSION_NOTICE = Regex(
        """(?:(?:start|pause|stop)\(\):\s*notifyTrackSessionId\s+\d+|notifyTrackSessionId:\s*sessionId=\d+)""",
    )
    private val AUDIO_FRAMEWORK_NOISE_TAGS = listOf(
        "AudioTrack",
        "AudioRecord",
        "AudioFlinger",
        "AudioPolicyManager",
        "APM_AudioPolicyManager",
        "audio_hw_primary",
    )
    private val AUDIO_FRAMEWORK_ROUTINE_PATTERNS = listOf(
        "createRecord_l",
        "isKaraokeUsbMicDisable",
        "setClientName",
        "getMinBufferSize",
    )
    private val BENIGN_ANOMALY_PHRASES = listOf(
        "未发现异常",
        "无异常",
        "异常 0 条",
        "0 条异常",
        "error=null",
        "error=0",
        "errors=0",
        "failed=0",
        "rejected=0",
        "unanswered=0",
        "isfailure=false",
        "no error",
        "失败次数=0",
    )
    private val CRITICAL_ANOMALY_PATTERN = Regex(
        """FATAL EXCEPTION|Fatal signal|OutOfMemoryError|NullPointerException|IllegalStateException|SecurityException|CodecException|【致命崩溃】|未捕获异常|崩溃""",
        RegexOption.IGNORE_CASE,
    )
    private val PERIODIC_AUDIO_SUMMARY = Regex("""^\[\d+] .+已送进播放器 \d+ 包（静音 [^）]*）；""")

    private val WARN_ANOMALY_PATTERN = Regex(
        """SocketException|SocketTimeoutException|ConnectException|IOException|Broken pipe|Connection reset|Connection refused|timed out|timeout|refused|rejected|denied|The surface has been released|BufferQueue has been abandoned|err -\d+|失败|异常|超时|断流|黑屏|无声|被拒绝|丢了\s*\d+\s*行|突发超限丢\s*[1-9]\d*ms|积压超限丢掉旧数据|缓冲放空|音轨欠载\s*[1-9]\d*\s*次""",
        RegexOption.IGNORE_CASE,
    )
}
