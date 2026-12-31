package org.caro.receiver.protocolhost

import org.caro.receiver.core.session.DesktopMode
import org.caro.receiver.core.session.DesktopSession
import org.caro.receiver.core.session.SessionEvent
import org.caro.receiver.platform.log.Log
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
object FusionProbeLogger {
    private const val LOGCAT_CHUNK_CHARS = 2800
    const val FUSION_514_DELAY_AFTER_101_MS = 500L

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
            "融合(已声明=${desktop.fusionActive},手机支持=${desktop.phoneLauncherSupport},current=${desktop.activeDesktop},enableIntegration=${desktop.integrationDeclared})"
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
        true -> "Background=true（切后台/隐藏投屏回融合页）"
        false -> "Background=false（前台/无条件揭开投屏层，529启动中保留原过渡揭层时序）"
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
        ProtocolCapabilityRegistry.update(
            528,
            ProtocolCapabilityRegistry.Availability.WAITING,
            if (sent) "QUEUED($trigger) 528(RequestCode=${requestCode ?: "无"},cmdId5=$cmd5Desc)" else "未发送($trigger, plug528=$plugged)",
            stepRaw = "触发=$trigger, RequestCaller=$callerModel, RequestCode=${requestCode ?: "无"}, cmdId5=$cmd5Desc",
            stepTranslated = "528 请求 RequestData=all | 三处ModelId同值=$sameModelId($callerModel) | RequestCode=${requestCode ?: "无"}",
            stepSend = if (sent) "等待写入 $payloadJson" else "已阻断（$trigger, plug=$plugged）",
            stepAck = if (sent) "等待手机下发 cmdId=5 端口和应用列表" else "未发送",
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
            Log.i(tag, "[$attemptId] RECV DMSDP module=1 type=528 数据 mode=$modeDesc $receiptDesc $shape payload=${chunks[0]}")
        } else {
            Log.i(tag, "[$attemptId] RECV DMSDP module=1 type=528 数据 mode=$modeDesc $receiptDesc $shape chunks=${chunks.size}（全文分片如下）")
            chunks.forEachIndexed { idx, part ->
                Log.i(tag, "[$attemptId] RECV DMSDP module=1 type=528 chunk[${idx + 1}/${chunks.size}] $part")
            }
        }
        ProtocolCapabilityRegistry.update(
            528,
            ProtocolCapabilityRegistry.Availability.WAITING,
            "RECV DMSDP 528 数据 $receiptDesc mode=$modeDesc $shape",
            missingSignal = "已收到 DMSDP 528 数据（$receiptDesc），列表本体请看加密 TCP socket 日志",
            stepRaw = "RECV 528 ${event.rawPreview}",
            stepTranslated = "mode=$modeDesc | DMSDP 528 数据 $receiptDesc | $shape（列表本体走加密 TCP socket）",
            stepAck = "已收到 DMSDP 528 数据（$receiptDesc，${event.data.size}B）",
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
        ProtocolCapabilityRegistry.update(
            529,
            ProtocolCapabilityRegistry.Availability.WAITING,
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
        ProtocolCapabilityRegistry.update(
            529,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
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
        val plugged = ProtocolCapabilityRegistry.isPlugged(532)
        val modeDesc = desktopModeLabel(desktop, classicProbe)
        val formDesc = when (event.form) {
            "AuthorizedData" -> "AuthorizedData(Authorized=${event.authorized},stringified=${event.stringified}) -> " +
                when (event.authorized) {
                    true -> "已授权/回融合页(onAuthed=true->finishActivity)"
                    false -> "未授权/拉投屏页(onAuthed=false->toHiCarActivityAuth)"
                    null -> "未解析"
                }
            "ProjectAction" -> "ProjectAction(Background=${event.background},RespCode=${event.respCode ?: "-"},stringified=${event.stringified}) -> " +
                describe532Background(event.background)
            else -> describe532Background(event.background)
        }
        Log.i(
            tag,
            "[$attemptId] RECV module=1 type=532 mode=$modeDesc plug532=$plugged payload=${event.rawPreview} -> " +
                "$formDesc -> 按原厂SDK不发532回包",
        )
        ProtocolCapabilityRegistry.update(
            532,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "RECV 532 ${event.form ?: "?"} bg=${event.background} auth=${event.authorized} resp=${event.respCode ?: "-"}（按原厂不回包）",
            missingSignal = "已收到 532（${event.form ?: "未知形态"}，对齐原厂 SDK 不发 532 回包）",
            stepRaw = "RECV 532 ${event.rawPreview}",
            stepTranslated = "mode=$modeDesc | $formDesc",
            stepSend = "不发回包（对齐比亚迪 PhoneCar SDK：原厂无 ProjectActionResp）",
            stepAck = if (plugged) "单向通知（原厂无回包）" else "插头已拔出（仅记录不切层）",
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
                "[$attemptId] RECV 融合 type=17 mode=$modeDesc cmdId=${event.cmdId ?: "-"} replyQueued=${event.replyQueued} " +
                    "payload=${chunks[0]} base64=${event.rawBase64}",
            )
        } else {
            Log.i(tag, "[$attemptId] RECV 融合 type=17 mode=$modeDesc cmdId=${event.cmdId ?: "-"} replyQueued=${event.replyQueued} chunks=${chunks.size}")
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
        ProtocolCapabilityRegistry.update(
            528,
            ProtocolCapabilityRegistry.Availability.WAITING,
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

    // 同一通道承载 528 列表、515 媒体（含封面）、530 场景与 531 授权帧；原始图片/封面绝不打印 base64 全文，只记字节长度。
    fun recordFusionSocketData(
        tag: String,
        attemptId: Int,
        event: SessionEvent.FusionSocketDataReceived,
        receipts: List<String>,
    ) {
        for (frame in event.report.frames) {
            Log.i(tag, "[$attemptId] 融合 socket 帧#${frame.seq} type=${frame.frameType} len=${frame.frameLen}")
        }
        if (receipts.isEmpty()) return
        ProtocolCapabilityRegistry.update(
            528,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "融合应用列表已校验并应用 $receipts",
            missingSignal = "已收到应用列表，显示状态由 532 决定",
            stepRaw = "socket cmdId=${event.cmdId} port=${event.port} type=528",
            stepTranslated = "列表操作 $receipts",
            stepAck = "已处理 528，准备发送确认",
        )
    }

    /** 记录每帧融合 socket 515 音频元数据解析结果与回包状态；封面只记字节数与原始编码长度，绝不输出 base64 全文。 */
    fun recordFusion515Frame(
        tag: String,
        attemptId: Int,
        mediaEvent: FusionMedia515Event,
        plugged: Boolean,
        replyQueued: Boolean,
    ) {
        val parsed = mediaEvent.parsed
        val merged = mediaEvent.merged
        val statusCode = parsed.status ?: merged?.status
        val statusText = FusionMedia515Parser.statusLabel(statusCode)
        val playing = merged?.playing ?: false
        val frameCoverBytes = parsed.coverBytes?.size ?: 0
        val currentCoverBytes = merged?.coverBytes?.size ?: 0
        val frameAppIconBytes = parsed.appIconBytes?.size ?: 0
        val currentAppIconBytes = merged?.appIconBytes?.size ?: 0
        val urlLen = merged?.albumArtUrl?.length ?: 0
        val elapsed = merged?.elapsedSec?.toString() ?: "-"
        val total = merged?.totalSec?.toString() ?: "-"
        val replyDesc = when {
            !plugged -> "BLOCKED(插头断开，未回MediaDataResp)"
            replyQueued -> "REPLY {\"MediaDataResp\":{\"RespCode\":100000}}"
            else -> "REPLY_SKIP(通道未就绪)"
        }
        Log.i(
            tag,
            "[$attemptId] 融合515 帧#${mediaEvent.seq} len=${mediaEvent.frameLen} valid=${parsed.valid} " +
                "歌名=${merged?.name ?: "-"} 歌手=${merged?.artist ?: "-"} 专辑=${merged?.albumName ?: "-"} " +
                "状态=${statusCode ?: "-"}($statusText->playing=$playing) " +
                "进度=$elapsed/${total}s " +
                "本帧封面=${frameCoverBytes}B(键=${parsed.coverKey ?: "-"},原始编码=${parsed.rawCoverEncodedLen}) 当前封面=${currentCoverBytes}B " +
                "AppIcon=${frameAppIconBytes}B(当前=${currentAppIconBytes}B,原始编码=${parsed.rawAppIconEncodedLen}) AlbumArtURL长度=$urlLen " +
                "应用=${merged?.appName ?: "-"}(${merged?.appPackage ?: "-"}) " +
                "keys=${parsed.mediaKeys} -> $replyDesc",
        )
        ProtocolCapabilityRegistry.update(
            515,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "融合515 歌名=${merged?.name ?: "-"} 歌手=${merged?.artist ?: "-"} 状态=$statusText(${statusCode ?: "-"}) 封面=${currentCoverBytes}B -> $replyDesc",
            missingSignal = "无缺失（手机已通过融合 socket cmdId=5 推送 515 音频元数据）",
            stepRaw = "融合socket 515 帧#${mediaEvent.seq} len=${mediaEvent.frameLen} keys=${parsed.mediaKeys} 封面=${frameCoverBytes}B(原始编码=${parsed.rawCoverEncodedLen}) AppIcon=${frameAppIconBytes}B",
            stepTranslated = "歌名=${merged?.name ?: "-"} 歌手=${merged?.artist ?: "-"} Status=${statusCode ?: "-"}($statusText->playing=$playing) 进度=$elapsed/${total}s 当前封面=${currentCoverBytes}B",
            stepSend = if (plugged) "已回 MediaDataResp=100000（融合信息栏已更新）" else "已阻断（插头已拔出，未回 100000）",
            stepAck = if (plugged && replyQueued) "已回 100000" else if (!plugged) "未应答（插头断开）" else "待应答",
        )
    }

    /** 记录每帧融合 socket 530 场景元数据关键字段与回包（图标/配图只记字节长度，不记 base64 全文）。 */
    fun recordFusion530Frame(
        tag: String,
        attemptId: Int,
        sceneEvent: FusionScene530Event,
        plugged: Boolean,
        replyJson: String?,
        replyQueued: Boolean,
    ) {
        val p = sceneEvent.parsed
        val typeText = FusionScene530Parser.typeLabel(p.type)
        val statusText = FusionScene530Parser.statusLabel(p.status)
        val replyDesc = when {
            !plugged -> "BLOCKED(插头断开，未回ScenceDataResp)"
            replyJson != null && replyQueued -> "REPLY $replyJson"
            replyJson != null -> "REPLY_SKIP(通道未就绪) $replyJson"
            else -> "NO_REPLY"
        }
        Log.i(
            tag,
            "[$attemptId] 融合530 帧#${sceneEvent.seq} len=${sceneEvent.frameLen} valid=${p.valid} " +
                "Id=${p.id ?: "-"} Type=${p.type ?: "-"}($typeText) Status=${p.status ?: "-"}($statusText) " +
                "App=${p.appName ?: "-"}(${p.appPackage ?: "-"}) " +
                "Title=${p.title ?: "-"} Main=${p.mainText ?: "-"} Sub=${p.subText ?: "-"} Opt=${p.optText ?: "-"} Btn=${p.btnText ?: "-"} " +
                "图片字节(AppIcon=${p.appIconBytesLen}B,InfoImage=${p.infoImageBytesLen}B,OptImage=${p.optImageBytesLen}B) " +
                "keys=${p.bodyKeys} -> $replyDesc",
        )
        ProtocolCapabilityRegistry.update(
            530,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "融合530 $typeText(${p.type ?: "-"}) Id=${p.id ?: "-"} Main=${p.mainText ?: "-"} -> $replyDesc",
            missingSignal = "无缺失（手机已通过融合 socket 推送 530 场景数据）",
            stepRaw = "融合socket 530 帧#${sceneEvent.seq} len=${sceneEvent.frameLen} keys=${p.bodyKeys}",
            stepTranslated = "Type=$typeText(${p.type ?: "-"}) Status=$statusText Id=${p.id ?: "-"} Main=${p.mainText ?: "-"} Sub=${p.subText ?: "-"} Opt=${p.optText ?: "-"}",
            stepSend = if (plugged && replyJson != null) "已回 $replyJson" else "已阻断/未发送",
            stepAck = if (plugged && replyQueued) "已回 100000" else if (!plugged) "未应答（插头断开）" else "待应答",
        )
    }

    /** 记录每帧融合 socket 531 消息/授权元数据关键字段与回包或待确认状态（图标/配图只记字节长度）。 */
    fun recordFusion531Frame(
        tag: String,
        attemptId: Int,
        msgEvent: FusionMessage531Event,
        plugged: Boolean,
        replyJson: String?,
        replyQueued: Boolean,
        awaitingUserConfirm: Boolean,
    ) {
        val p = msgEvent.parsed
        val typeText = FusionMessage531Parser.typeLabel(p.type)
        val statusText = FusionMessage531Parser.statusLabel(p.status)
        val actionDesc = when {
            !plugged -> "BLOCKED(插头断开，未回MessageDataResp)"
            awaitingUserConfirm -> "WAIT_USER_CONFIRM(弹框待用户点击)"
            msgEvent.remembered && replyQueued -> "复用本配对手机授权 REPLY $replyJson"
            replyJson != null && replyQueued -> "REPLY $replyJson"
            replyJson != null -> "REPLY_SKIP(通道未就绪) $replyJson"
            else -> "NO_REPLY"
        }
        Log.i(
            tag,
            "[$attemptId] 融合531 帧#${msgEvent.seq} len=${msgEvent.frameLen} valid=${p.valid} " +
                "Id=${p.id ?: "-"} Type=${p.type ?: "-"}($typeText) Status=${p.status ?: "-"}($statusText) " +
                "App=${p.appPackage ?: "-"} AppName=${p.appName ?: "-"} Title=${p.title ?: "-"} Main=${p.mainText ?: "-"} Sub=${p.subText ?: "-"} Opt=${p.optText ?: "-"} " +
                "Buttons=[1:${p.button1 ?: "-"}, 2:${p.button2 ?: "-"}, 3:${p.button3 ?: "-"}] " +
                "图片字节(AppIcon=${p.appIconBytesLen}B,InfoImage=${p.infoImageBytesLen}B) " +
                "keys=${p.bodyKeys} -> $actionDesc",
        )
        ProtocolCapabilityRegistry.update(
            531,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "融合531 $typeText(${p.type ?: "-"}) Id=${p.id ?: "-"} Main=${p.mainText ?: "-"} -> $actionDesc",
            missingSignal = if (awaitingUserConfirm) "等待用户在车机弹框点击确认/拒绝" else "无缺失（手机已推送 531 消息/授权帧）",
            stepRaw = "融合socket 531 帧#${msgEvent.seq} len=${msgEvent.frameLen} keys=${p.bodyKeys}",
            stepTranslated = "Type=$typeText Status=$statusText Id=${p.id ?: "-"} Title=${p.title ?: "-"} Main=${p.mainText ?: "-"} Btn=[${p.button1 ?: "-"},${p.button2 ?: "-"},${p.button3 ?: "-"}]",
            stepSend = when {
                !plugged -> "已阻断（插头已拔出）"
                awaitingUserConfirm -> "等待用户点击弹框按钮后再回 MessageDataResp"
                replyJson != null -> "已回 $replyJson"
                else -> "未发送"
            },
            stepAck = if (awaitingUserConfirm) "待用户操作" else if (plugged && replyQueued) "已回 100000" else "未应答",
        )
    }

    /** 记录用户点击 531 授权弹框按钮后发送官方 MessageDataResp 的全量日志。 */
    fun recordFusion531UserAction(
        tag: String,
        attemptId: Int,
        messageId: Int,
        messageType: Int?,
        buttonIndex: Int,
        buttonLabel: String?,
        remembered: Boolean,
        plugged: Boolean,
        replyJson: String,
        replyQueued: Boolean,
    ) {
        val origin = if (remembered) "复用本配对手机授权" else "用户点击"
        val status = when {
            !plugged -> "BLOCKED(插头断开)"
            replyQueued -> "TX $replyJson"
            else -> "TX_SKIP(通道未就绪) $replyJson"
        }
        Log.i(
            tag,
            "[$attemptId] [$origin] 融合531 授权弹框 Id=$messageId Type=${messageType ?: "-"} 按钮#$buttonIndex(${buttonLabel ?: "-"}) -> $status",
        )
        ProtocolCapabilityRegistry.update(
            531,
            ProtocolCapabilityRegistry.Availability.AVAILABLE,
            "${origin}531弹框 Id=$messageId 按钮#$buttonIndex(${buttonLabel ?: "-"}) -> $status",
            stepSend = if (plugged) "已回 $replyJson" else "已阻断（插头已拔出）",
            stepAck = if (plugged && replyQueued) "已发送用户选择 100000" else "未发送",
        )
    }
}
