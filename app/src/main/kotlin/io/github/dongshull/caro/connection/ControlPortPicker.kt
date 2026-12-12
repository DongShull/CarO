package io.github.dongshull.caro.connection

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/** 选一个空闲端口作控制监听端口。从 ConnectionController 拆出的无状态工具。 */
@Throws(IOException::class)
internal fun pickControlPort(): Int = ServerSocket().use { probe ->
    probe.reuseAddress = true
    probe.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
    probe.localPort
}
