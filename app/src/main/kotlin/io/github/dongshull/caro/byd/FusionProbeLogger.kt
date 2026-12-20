package io.github.dongshull.caro.byd

import io.github.dongshull.caro.core.session.DesktopMode
import io.github.dongshull.caro.core.session.DesktopSession
import io.github.dongshull.caro.core.session.SessionEvent
import io.github.dongshull.caro.platform.log.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 融合桌面一期探针（528/529/532）共享判断与全量诊断记录。
 * - 源头绝不自行脱敏，脱敏统一由诊断页「眼睛」开关控制；
 * - 超长回包（例如 528 应用清单含图标数据）按 2800 字符分片输出，避免 logcat 单行 4 KB 截断；
 * - 不编造未公开字段，528 回包仅做客观结构观测（顶层键名/数组长度/字节数）。
 */
internal object FusionProbeLogger {
    private const val LOGCAT_CHUNK_CHARS = 2800
    const val FUSION_514_DELAY_AFTER_101_MS = 500L
    const val FUSION_528_DELAY_AFTER_101_MS = 600L
    const val FUSION_528_PERIOD_MS = 15_000L

    /**
     * 决定当前连接就绪后是否主动发送一次 528 应用列表请求：
     * - 融合档且成功协商 currentDesktop=2 -> 触发；
     * - 经典档且开启「经典档 528 探针」开关 -> 触发；
     * - 镜像档、未开探针的经典档、未协商成 currentDesktop=2 的融合档 -> 不触发（返回 null）。
     */
    fun appsListTrigger(desktop: DesktopSession?, classicProbe: Boolean): String? = when {
        desktop == null -> null
        desktop.fusionActive -> "融合档连接就绪(currentDesktop=2,enableIntegration=${desktop.integrationDeclared})"
        desktop.mode == DesktopMode.CLASSIC && classicProbe -> "经典档528探针"
        else -> null
    }

    /** 528 回包客观结构观测（仅记录 JSON 顶层形态/键名或二进制头，绝不臆测字段语义）。 */
    fun observeAppsListPayload(data: ByteArray): String {
        if (data.isEmpty()) return "空载荷(0B)"
        val text = data.toString(Charsets.UTF_8)
        val nonPrintable = text.count { (it.code < 0x20 && it != '\r' && it != '\n' && it != '\t') || it == '\uFFFD' }
        if (nonPrintable * 5 > text.length) {
            val head = data.take(32).joinToString("") { "%02x".format(it) }
            return "疑似二进制 bytes=${data.size} hexHead=$head"
        }
        return runCatching {
            when (val element = Json.parseToJsonElement(text)) {
                is JsonObject -> {
                    val shape = element.entries.joinToString(",") { (k, v) ->
                        when (v) {
                            is JsonArray -> "$k:array(${v.size})"
                            is JsonObject -> "$k:obj(${v.keys.take(8).joinToString("/")})"
                            else -> "$k:prim"
                        }
                    }
                    "JSON对象 bytes=${data.size} keys=[$shape]"
                }
                is JsonArray -> "JSON数组 bytes=${data.size} size=${element.size}"
                else -> "JSON标量 bytes=${data.size}"
            }
        }.getOrElse { "非JSON文本 bytes=${data.size} chars=${text.length}" }
    }

    /** 把超长日志按固定字符长度切分，保证 logcat 与诊断落盘都不丢字节。 */
    fun chunkText(text: String, chunkSize: Int = LOGCAT_CHUNK_CHARS): List<String> {
        require(chunkSize > 0)
        if (text.length <= chunkSize) return listOf(text)
        val total = (text.length + chunkSize - 1) / chunkSize
        return List(total) { i ->
            val start = i * chunkSize
            val end = minOf(start + chunkSize, text.length)
            text.substring(start, end)
        }
    }

    fun desktopModeLabel(desktop: DesktopSession?, classicProbe: Boolean): String = when {
        desktop == null -> "未配置"
        desktop.mode == DesktopMode.FUSION ->
            "融合(active=${desktop.fusionActive},current=${desktop.activeDesktop},enableIntegration=${desktop.integrationDeclared})"
        desktop.mode == DesktopMode.MIRROR ->
            "镜像(active=${desktop.mirrorActive},current=${desktop.activeDesktop})"
        classicProbe -> "经典(528探针=开)"
        else -> "经典"
    }

    fun describe529RespCode(respCode: Int?): String = when (respCode) {
        100000 -> "100000(成功)"
        100001 -> "100001(失败)"
        100002 -> "100002(应用不存在/失败)"
        null -> "未知(未解析到RespCode)"
        else -> "$respCode(未公开错误码/待实车核实)"
    }

    fun describe532Background(background: Boolean?): String = when (background) {
        true -> "Background=true（官方语义：切后台/关投屏回融合，方向待实车核实）"
        false -> "Background=false（官方语义：拉投屏前台/未授权过界面，方向待实车核实）"
        null -> "Background=null（未解析到布尔字段，详见原始报文）"
    }

    fun build528PayloadJson(
        callerModel: String,
        requestData: String = "all",
        requestCode: Int? = -57,
    ): String = if (requestCode != null) {
        """{"RequestData":${JsonPrimitive(requestData)},"RequestCaller":${JsonPrimitive(callerModel)},"RequestCode":$requestCode}"""
    } else {
        """{"RequestData":${JsonPrimitive(requestData)},"RequestCaller":${JsonPrimitive(callerModel)}}"""
    }

    fun build529PayloadJson(appPackage: String, action: String = "start"): String =
        """{"RequestApp":{"Action":${JsonPrimitive(action)},"AppPackage":${JsonPrimitive(appPackage)}}}"""

    fun record528Send(
        tag: String,
        attemptId: Int,
        trigger: String,
        callerModel: String,
        plugged: Boolean,
        sent: Boolean,
        requestCode: Int? = -57,
        modelId2003: String = callerModel,
        carModeId: String = callerModel,
        cmd5PortReceived: Int? = null,
    ) {
        val payloadJson = build528PayloadJson(callerModel, requestCode = requestCode)
        val sameModelId = (modelId2003 == carModeId && carModeId == callerModel)
        val cmd5Desc = cmd5PortReceived?.let { "已收到(port=$it)" } ?: "未收到"
        Log.i(
            tag,
            "[$attemptId] ${if (sent) "QUEUED($trigger)" else "BLOCKED($trigger, plug528=$plugged)"} " +
                "module=1 type=528 RequestCaller=$callerModel RequestCode=${requestCode ?: "无"} " +
                "三处ModelId核验(2003=$modelId2003,CAR_MODE_ID=$carModeId,RequestCaller=$callerModel,同值=$sameModelId) " +
                "cmdId5=$cmd5Desc payload=$payloadJson",
        )
        HiCarCapabilityRegistry.update(
            528,
            HiCarCapabilityRegistry.Availability.WAITING,
            if (sent) "QUEUED($trigger) 528(RequestCode=${requestCode ?: "无"},cmdId5=$cmd5Desc)" else "未发送($trigger, plug528=$plugged)",
            stepRaw = "触发=$trigger, RequestCaller=$callerModel, RequestCode=${requestCode ?: "无"}, cmdId5=$cmd5Desc",
            stepTranslated = "528 请求 RequestData=all | 三处ModelId同值=$sameModelId($callerModel) | RequestCode=${requestCode ?: "无"}",
            stepSend = if (sent) "等待写入 $payloadJson" else "已阻断（$trigger, plug=$plugged）",
            stepAck = if (sent) "等待 DMSDP 528 ReceiptAction 回执与 cmdId=5 AES-GCM socket 列表帧..." else "未发送",
        )
    }

    fun record528Recv(
        tag: String,
        attemptId: Int,
        desktop: DesktopSession?,
        classicProbe: Boolean,
        event: SessionEvent.AppsListReceived,
    ) {
        val modeDesc = desktopModeLabel(desktop, classicProbe)
        val shape = observeAppsListPayload(event.data)
        val receiptDesc = event.receiptAction?.let { "ReceiptAction=$it" } ?: "ReceiptAction=无"
        val chunks = chunkText(event.rawPreview)
        if (chunks.size == 1) {
            Log.i(tag, "[$attemptId] RECV DMSDP module=1 type=528 回执 mode=$modeDesc $receiptDesc $shape payload=${chunks[0]}")
        } else {
            Log.i(tag, "[$attemptId] RECV DMSDP module=1 type=528 回执 mode=$modeDesc $receiptDesc $shape chunks=${chunks.size}（全文分片如下）")
            chunks.forEachIndexed { idx, part ->
                Log.i(tag, "[$attemptId] RECV DMSDP module=1 type=528 chunk[${idx + 1}/${chunks.size}] $part")
            }
        }
        HiCarCapabilityRegistry.update(
            528,
            HiCarCapabilityRegistry.Availability.AVAILABLE,
            "RECV DMSDP 528 回执 $receiptDesc mode=$modeDesc $shape",
            missingSignal = "已收到 DMSDP 528 回执（$receiptDesc），列表本体请看加密 TCP socket 日志",
            stepRaw = "RECV 528 ${event.rawPreview}",
            stepTranslated = "mode=$modeDesc | DMSDP 528 回执 $receiptDesc | $shape（列表本体走加密 TCP socket）",
            stepAck = "已收到 DMSDP 528 回执（$receiptDesc，${event.data.size}B）",
        )
    }

    fun record529Send(
        tag: String,
        attemptId: Int,
        appPackage: String,
        action: String,
        plugged: Boolean,
        sent: Boolean,
    ) {
        val payloadJson = build529PayloadJson(appPackage, action)
        Log.i(
            tag,
            "[$attemptId] ${if (sent) "QUEUED" else "BLOCKED(plug529=$plugged)"} " +
                "module=1 type=529 action=$action appPackage=$appPackage payload=$payloadJson",
        )
        HiCarCapabilityRegistry.update(
            529,
            HiCarCapabilityRegistry.Availability.WAITING,
            if (sent) "QUEUED 529 $action $appPackage（等待手机 RespCode）" else "未发送 529（plug529=$plugged）",
            stepRaw = "Action=$action, AppPackage=$appPackage",
            stepTranslated = "529 应用操作 $action -> $appPackage",
            stepSend = if (sent) "等待写入 $payloadJson" else "已阻断（plug=$plugged）",
            stepAck = if (sent) "等待手机 529 RequestAppResp..." else "未发送",
        )
    }

    fun record529Recv(
        tag: String,
        attemptId: Int,
        event: SessionEvent.AppOperationResult,
    ) {
        val codeDesc = describe529RespCode(event.respCode)
        Log.i(
            tag,
            "[$attemptId] RECV module=1 type=529 payload=${event.rawPreview} -> " +
                "RespCode=$codeDesc appPackage=${event.appPackage} desc=${event.description}",
        )
        HiCarCapabilityRegistry.update(
            529,
            HiCarCapabilityRegistry.Availability.AVAILABLE,
            "RECV 529 RespCode=$codeDesc app=${event.appPackage ?: "-"}",
            missingSignal = "已收到 529 回包（$codeDesc）",
            stepRaw = "RECV 529 ${event.rawPreview}",
            stepTranslated = "RespCode=$codeDesc appPackage=${event.appPackage ?: "-"} desc=${event.description ?: "-"}",
            stepAck = "RECV 529 $codeDesc",
        )
    }

    fun record532Recv(
        tag: String,
        attemptId: Int,
        desktop: DesktopSession?,
        classicProbe: Boolean,
        event: SessionEvent.ScreenCastBackgroundChanged,
    ) {
        val plugged = HiCarCapabilityRegistry.isPlugged(532)
        val modeDesc = desktopModeLabel(desktop, classicProbe)
        val meaning = describe532Background(event.background)
        val replyJson = """{"ProjectActionResp":{"RespCode":100000}}"""
        Log.i(
            tag,
            "[$attemptId] RECV module=1 type=532 mode=$modeDesc payload=${event.rawPreview} -> " +
                "$meaning -> ${if (plugged) "REPLY $replyJson" else "BLOCKED(插头断开)"}",
        )
        HiCarCapabilityRegistry.update(
            532,
            HiCarCapabilityRegistry.Availability.AVAILABLE,
            "RECV 532 background=${event.background} -> ${if (plugged) "REPLY 100000" else "插头阻断"}",
            missingSignal = "已收到 532 报文（方向与前后台语义待对照实车画面核实）",
            stepRaw = "RECV 532 ${event.rawPreview}",
            stepTranslated = "mode=$modeDesc | $meaning（一期仅记录，不切页面）",
            stepSend = if (plugged) "已回 $replyJson" else "已阻断（插头已拔出，未回 100000）",
            stepAck = if (plugged) "已应答 100000" else "未应答（插头断开）",
        )
    }

    fun recordType17Recv(
        tag: String,
        attemptId: Int,
        desktop: DesktopSession?,
        classicProbe: Boolean,
        event: SessionEvent.FusionManagementMessage,
    ) {
        val modeDesc = desktopModeLabel(desktop, classicProbe)
        val chunks = chunkText(event.rawPayload)
        if (chunks.size == 1) {
            Log.i(
                tag,
                "[$attemptId] RECV 融合 type=17 mode=$modeDesc cmdId=${event.cmdId ?: "-"} " +
                    "payload=${chunks[0]} base64=${event.rawBase64}",
            )
        } else {
            Log.i(tag, "[$attemptId] RECV 融合 type=17 mode=$modeDesc cmdId=${event.cmdId ?: "-"} chunks=${chunks.size}")
            chunks.forEachIndexed { idx, part ->
                Log.i(tag, "[$attemptId] RECV 融合 type=17 chunk[${idx + 1}/${chunks.size}] $part")
            }
        }
    }

    fun recordType17SocketPort(
        tag: String,
        attemptId: Int,
        desktop: DesktopSession?,
        classicProbe: Boolean,
        event: SessionEvent.FusionSocketPortAnnounced,
    ) {
        val modeDesc = desktopModeLabel(desktop, classicProbe)
        Log.i(
            tag,
            "[$attemptId] RECV 融合 type=17 列表 socket 端口通告 mode=$modeDesc cmdId=${event.cmdId} " +
                "port=${event.port ?: "未解析"} payload=${event.rawPayload} base64=${event.rawBase64}",
        )
        HiCarCapabilityRegistry.update(
            528,
            HiCarCapabilityRegistry.Availability.WAITING,
            "收到 type=17 cmdId=${event.cmdId} socket 端口=${event.port ?: "未解析"}",
            missingSignal = "已获融合列表 socket 端口（cmdId=${event.cmdId}, port=${event.port ?: "未解析"}）",
            stepRaw = "RECV type=17 cmdId=${event.cmdId} ${event.rawPayload}",
            stepTranslated = "融合列表 socket 端口通告 cmdId=${event.cmdId} port=${event.port ?: "未解析"}",
            stepAck = if (event.port != null) "已解析端口 ${event.port}" else "端口字段未识别（见原文日志）",
        )
    }

    fun recordFusionSocketDiagnostic(tag: String, attemptId: Int, event: SessionEvent.FusionSocketDiagnostic) {
        Log.i(tag, "[$attemptId] 融合列表socket ${event.message}")
    }

    fun recordFusionSocketData(tag: String, attemptId: Int, event: SessionEvent.FusionSocketDataReceived) {
        val report = event.report
        if (report.rawChunkBytes > 0) {
            val rawChunks = chunkText(report.rawChunkBase64)
            if (rawChunks.size == 1) {
                Log.i(
                    tag,
                    "[$attemptId] 融合列表socket RAW cmdId=${event.cmdId} port=${event.port} " +
                        "bytes=${report.rawChunkBytes} buffered=${report.bufferedBytes} base64=${rawChunks[0]}",
                )
            } else {
                Log.i(
                    tag,
                    "[$attemptId] 融合列表socket RAW cmdId=${event.cmdId} port=${event.port} " +
                        "bytes=${report.rawChunkBytes} buffered=${report.bufferedBytes} chunks=${rawChunks.size}",
                )
                rawChunks.forEachIndexed { idx, part ->
                    Log.i(tag, "[$attemptId] 融合列表socket RAW chunk[${idx + 1}/${rawChunks.size}] $part")
                }
            }
        }
        report.note?.let { Log.i(tag, "[$attemptId] 融合列表socket note=$it") }

        for (frame in report.frames) {
            val is528Frame = frame.frameType == 528
            Log.i(
                tag,
                "[$attemptId] 融合列表socket(cmdId=${event.cmdId}) 帧#${frame.seq} dataType=${frame.frameType}" +
                    "${if (is528Frame) "(528应用列表)" else ""} len=${frame.frameLen} " +
                    "endian=${frame.endian} lenMeaning=${frame.lenMeaning} ctBytes=${frame.ciphertextBytes} " +
                    "ivBase64=${frame.ivBase64}",
            )
            for (attempt in frame.attempts) {
                if (attempt.succeeded) {
                    Log.i(
                        tag,
                        "[$attemptId] 融合列表socket 帧#${frame.seq} 解密[${attempt.mode.label}] 成功 " +
                            "readable=${attempt.looksLikeText} obs=${attempt.jsonObservation ?: "-"}",
                    )
                    val plainText = attempt.plaintextText
                    if (plainText != null) {
                        val textChunks = chunkText(plainText)
                        textChunks.forEachIndexed { idx, part ->
                            Log.i(
                                tag,
                                "[$attemptId] 融合列表socket 帧#${frame.seq} 明文[${attempt.mode.label}] " +
                                    "chunk[${idx + 1}/${textChunks.size}] $part",
                            )
                        }
                    } else if (attempt.plaintextBase64 != null) {
                        val b64Chunks = chunkText(attempt.plaintextBase64!!)
                        b64Chunks.forEachIndexed { idx, part ->
                            Log.i(
                                tag,
                                "[$attemptId] 融合列表socket 帧#${frame.seq} 明文Base64[${attempt.mode.label}] " +
                                    "chunk[${idx + 1}/${b64Chunks.size}] $part",
                            )
                        }
                    }
                } else {
                    Log.i(
                        tag,
                        "[$attemptId] 融合列表socket 帧#${frame.seq} 解密[${attempt.mode.label}] 失败 err=${attempt.error}",
                    )
                }
            }
            val best = frame.bestTextAttempt()
            if (best != null) {
                HiCarCapabilityRegistry.update(
                    528,
                    HiCarCapabilityRegistry.Availability.AVAILABLE,
                    "融合 socket 帧#${frame.seq} type=${frame.frameType} 解密成功[${best.mode.name}] ${best.jsonObservation ?: ""}",
                    missingSignal = "已解出融合应用列表明文（详见诊断日志分片）",
                    stepRaw = "socket cmdId=${event.cmdId} port=${event.port} type=${frame.frameType} len=${frame.frameLen}",
                    stepTranslated = "解密[${best.mode.label}] ${best.jsonObservation ?: "二进制明文"}",
                    stepAck = "socket 帧#${frame.seq} 已解出",
                )
            }
        }
    }
}
