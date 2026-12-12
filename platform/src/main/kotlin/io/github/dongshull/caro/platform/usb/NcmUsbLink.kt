package io.github.dongshull.caro.platform.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.dongshull.caro.core.common.MalformedMessageException
import io.github.dongshull.caro.platform.net.NtbOutLayout
import io.github.dongshull.caro.platform.net.NtbPort
import io.github.dongshull.caro.platform.net.NtbPortError
import java.io.Closeable
import java.io.IOException

/**
 * 抢下手机的 USB 网卡接口，用两个批量端点收发 NTB。
 *
 * 车机内核里如果有 CDC NCM 驱动，手机一切过来它就会先绑上；强占（`claimInterface(…, true)`）会把它踢开，
 * 普通应用就能做到（实测）。关闭后内核驱动可以重新绑上。
 *
 * 关闭前要先停掉所有在用 [receive] / [send] 的线程（见 [io.github.dongshull.caro.platform.net.NcmDataPath.stop]）。
 */
internal class NcmUsbLink private constructor(
    private val connection: UsbDeviceConnection,
    private val controlInterface: UsbInterface,
    private val dataInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    override val receiveSize: Int,
    override val outLayout: NtbOutLayout,
    override val maxOutBlockLength: Int,
    override val zlpPacketSize: Int,
    override val maxOutDatagrams: Int,
    /** 手机报的 NTB 参数；取不到时为 null（用了默认值）。 */
    val parameters: NtbParameters?,
) : NtbPort, NtbPortError, Closeable {

    private var closed = false

    @Volatile
    override var outputBroken = false
        private set

    override var lastError: String? = null
        private set

    @Synchronized
    override fun reclaim(): Boolean {
        if (closed || outputBroken) return false
        return try {
            connection.claimInterface(controlInterface, true) &&
                connection.claimInterface(dataInterface, true) &&
                connection.setInterface(dataInterface)
        } catch (e: RuntimeException) {
            false
        }
    }

    override fun receive(buffer: ByteArray, timeoutMs: Int): Int {
        lastError = null
        val startedAt = SystemClock.elapsedRealtime()
        val n = try {
            connection.bulkTransfer(bulkIn, buffer, minOf(receiveSize, buffer.size), timeoutMs)
        } catch (e: RuntimeException) {
            lastError = e.javaClass.simpleName
            return -1
        }
        if (n >= 0) return n
        // bulkTransfer 超时和出错都返回 -1，只能看耗时区分：设备拔掉、权限没了时会立刻返回。
        if (SystemClock.elapsedRealtime() - startedAt >= timeoutMs / 2) return 0
        lastError = "bulk-IN 返回 $n"
        return -1
    }

    @Synchronized
    override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean {
        if (closed || outputBroken) return false
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var offset = 0
        while (offset < length) {
            val remainingTime = if (timeoutMs == 0) 0 else deadline - SystemClock.elapsedRealtime()
            if (remainingTime < 0) break
            val remaining = length - offset
            val written = try {
                connection.bulkTransfer(bulkOut, buffer, offset, remaining, if (timeoutMs == 0) 0 else remainingTime.toInt().coerceAtLeast(1))
            } catch (e: RuntimeException) {
                -1
            }
            if (written !in 1..remaining) break
            offset += written
        }
        // 对端可能还留着这块 NTB 的前缀，不能在同一链路接着发下一块。
        if (offset in 1 until length) outputBroken = true
        return offset == length
    }

    /** 释放接口并关闭连接。可重复调用。 */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            connection.releaseInterface(dataInterface)
            connection.releaseInterface(controlInterface)
        } catch (e: RuntimeException) {
            // 设备已拔出时释放会失败，照样关连接。
        }
        connection.close()
    }

    companion object {
        private const val CONTROL_TIMEOUT_MS = 1000
        private const val NOTIFICATION_TIMEOUT_MS = 300
        private const val DEFAULT_ZLP_PACKET_SIZE = 512
        /** 单块出向 NTB 最多打包的数据报数上限（NCM 规范中 0 表示不限，这里封顶在 8 保持 NDP16 头紧凑）。 */
        private const val MAX_OUT_DATAGRAMS = 8

        /**
         * 打开切成 USB 网卡的手机：强占控制口和数据口 → 读 NTB 参数 → 数据口切到备用 0（NCM 功能复位）→
         * 需要时压低手机的 NTB 上限 → 切到带端点的备用设置 → 读掉一条连接通知。
         * 任何一步失败都关掉连接并抛 [IOException]，消息说明是哪一步。
         *
         * @param log 记录过程的回调（不含设备标识）。
         */
        fun open(usbManager: UsbManager, device: UsbDevice, sdkInt: Int, log: (String) -> Unit): NcmUsbLink {
            val selection = NcmInterfaces.select(UsbDescriber.describe(device))
                ?: throw IOException("没找到 NCM 控制口或带批量端点的数据口")
            val control = device.getInterface(selection.control.index)
            val dataActive = device.getInterface(selection.dataActive.index)
            val dataIdle = selection.dataIdle?.let { device.getInterface(it.index) }
            val bulkIn = dataActive.getEndpoint(selection.bulkIn.index)
            val bulkOut = dataActive.getEndpoint(selection.bulkOut.index)
            val notification = selection.notification?.let { control.getEndpoint(it.index) }

            val connection = try {
                usbManager.openDevice(device)
            } catch (e: RuntimeException) {
                null
            } ?: throw IOException("打开设备失败（没有授权或已拔出）")
            try {
                if (!connection.claimInterface(control, true) || !connection.claimInterface(dataActive, true)) {
                    throw IOException("抢占 NCM 接口失败")
                }
                val parameters = readNtbParameters(connection, control.id, log)
                if (dataIdle != null && !connection.setInterface(dataIdle)) log("数据口切到备用 0 失败，继续")
                val plan = CdcNcm.receivePlan(parameters?.ntbInMaxSize, sdkInt)
                plan.setInputSize?.let { size ->
                    // 规范要求数据口在备用 0 时才能改 NTB 输入上限。
                    val payload = CdcNcm.encodeNtbInputSize(size)
                    val n = connection.controlTransfer(
                        CdcNcm.REQUEST_TYPE_OUT, CdcNcm.SET_NTB_INPUT_SIZE, 0, control.id,
                        payload, payload.size, CONTROL_TIMEOUT_MS,
                    )
                    if (n != payload.size) throw IOException("无法把手机 NTB 上限限制在 $size 字节（返回 $n）")
                    log("已把手机的 NTB 上限压到 $size 字节（系统单次传输上限）")
                }
                if (!connection.setInterface(dataActive)) throw IOException("数据口切到备用 ${dataActive.alternateSetting} 失败")
                notification?.let {
                    // 手机切好后会在通知端点上报连接状态与速率；读掉一条，与实测通过的做法一致。读不到也不要紧。
                    connection.bulkTransfer(it, ByteArray(16), 16, NOTIFICATION_TIMEOUT_MS)
                }
                val layout = parameters
                    ?.takeIf { NtbOutLayout.isValid(it.outDivisor, it.outAlignment) }
                    ?.let { NtbOutLayout.of(it.outDivisor, it.outPayloadRemainder, it.outAlignment) }
                    ?: NtbOutLayout.DEFAULT
                val maxOut = CdcNcm.maxSendSize(parameters?.ntbOutMaxSize, sdkInt)
                val maxOutDatagrams = when {
                    parameters == null -> 1
                    parameters.outMaxDatagrams == 0 -> MAX_OUT_DATAGRAMS
                    else -> parameters.outMaxDatagrams.coerceIn(1, MAX_OUT_DATAGRAMS)
                }
                val zlp = bulkOut.maxPacketSize.takeIf { it > 0 } ?: DEFAULT_ZLP_PACKET_SIZE
                log(
                    "USB 网卡就绪：每次接收 ${plan.receiveSize} 字节，出向上限 $maxOut 字节（最多 $maxOutDatagrams 帧/块），$layout，" +
                        "端点包长 IN ${bulkIn.maxPacketSize} / OUT ${bulkOut.maxPacketSize}",
                )
                return NcmUsbLink(
                    connection, control, dataActive, bulkIn, bulkOut,
                    plan.receiveSize, layout, maxOut, zlp, maxOutDatagrams, parameters,
                )
            } catch (e: IOException) {
                closeQuietly(connection, control, dataActive)
                throw e
            } catch (e: RuntimeException) {
                closeQuietly(connection, control, dataActive)
                throw IOException("打开 USB 网卡出错: ${e.javaClass.simpleName}", e)
            }
        }

        private fun readNtbParameters(connection: UsbDeviceConnection, controlId: Int, log: (String) -> Unit): NtbParameters? {
            val buffer = ByteArray(CdcNcm.NTB_PARAMETERS_LENGTH)
            val n = try {
                connection.controlTransfer(
                    CdcNcm.REQUEST_TYPE_IN, CdcNcm.GET_NTB_PARAMETERS, 0, controlId,
                    buffer, buffer.size, CONTROL_TIMEOUT_MS,
                )
            } catch (e: RuntimeException) {
                log("读 NTB 参数异常（${e.javaClass.simpleName}），用默认值")
                return null
            }
            val parameters = try {
                NtbParameters.parse(buffer, maxOf(n, 0))
            } catch (e: MalformedMessageException) {
                log("读 NTB 参数失败（返回 $n），用默认值")
                return null
            }
            log(
                "NTB 参数：格式 0x${Integer.toHexString(parameters.formatsSupported)}，" +
                    "入向上限 ${parameters.ntbInMaxSize}，出向上限 ${parameters.ntbOutMaxSize}，" +
                    "出向对齐 ${parameters.outDivisor}/${parameters.outPayloadRemainder}/${parameters.outAlignment}",
            )
            if (!parameters.supportsNtb16) log("手机说不支持 NTB16，照常按 NTB16 收发")
            return parameters
        }

        private fun closeQuietly(connection: UsbDeviceConnection, vararg interfaces: UsbInterface) {
            try {
                for (iface in interfaces) connection.releaseInterface(iface)
            } catch (e: RuntimeException) {
                // 照样关连接。
            }
            connection.close()
        }
    }
}
