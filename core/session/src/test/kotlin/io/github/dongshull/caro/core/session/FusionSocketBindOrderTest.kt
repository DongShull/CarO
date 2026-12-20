package io.github.dongshull.caro.core.session

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 验证融合 cmdId=5 建连：先在车机 IP 绑定 30000..59999 源端口并触发 onLocalPortBound，再从该源端口连到手机端。 */
class FusionSocketBindOrderTest {

    @Test
    fun connectBindsSourcePortInRangeAndNotifiesBeforeConnecting() {
        val phoneServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val boundPortRef = AtomicInteger(0)
        val connectedLatch = CountDownLatch(1)
        val acceptedSourcePort = AtomicInteger(0)
        val order = ArrayList<String>()

        val acceptThread = Thread {
            phoneServer.use { srv ->
                srv.accept().use { peer ->
                    acceptedSourcePort.set(peer.port)
                    connectedLatch.await(3, TimeUnit.SECONDS)
                }
            }
        }
        acceptThread.start()

        val logic = object : SessionLogic {
            override val nextTickAtMillis: Long? = null
            @Volatile override var isEnded: Boolean = false

            override fun start(nowMillis: Long): List<SessionOutput> = listOf(
                SessionAction.Connect(
                    id = 1,
                    channel = SessionChannel.FUSION_APP_SOCKET,
                    host = "127.0.0.1",
                    port = phoneServer.localPort,
                    localHost = "127.0.0.1",
                    localPortMin = 30_000,
                    localPortMax = 59_999,
                ),
            )

            override fun onListening(id: Int, port: Int, nowMillis: Long) = emptyList<SessionOutput>()
            override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long) = emptyList<SessionOutput>()

            override fun onLocalPortBound(id: Int, localPort: Int, nowMillis: Long): List<SessionOutput> {
                boundPortRef.set(localPort)
                synchronized(order) { order += "bound:$localPort" }
                return emptyList()
            }

            override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> {
                synchronized(order) { order += "connected" }
                connectedLatch.countDown()
                isEnded = true
                return listOf(SessionAction.Close(id), SessionEvent.Ended(EndReason.LocalStop))
            }

            override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) = emptyList<SessionOutput>()
            override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long) = emptyList<SessionOutput>()
            override fun onClosed(id: Int, nowMillis: Long) = emptyList<SessionOutput>()
            override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> {
                isEnded = true
                return listOf(SessionEvent.Ended(EndReason.LocalStop))
            }

            override fun onTick(nowMillis: Long) = emptyList<SessionOutput>()
            override fun stop(nowMillis: Long): List<SessionOutput> {
                isEnded = true
                return listOf(SessionEvent.Ended(EndReason.LocalStop))
            }
        }

        val runner = SocketRunner(logic, events = {})
        runner.start()
        assertTrue(connectedLatch.await(5, TimeUnit.SECONDS), "融合 socket 应在 5s 内连上模拟手机服务端")
        runner.close()
        acceptThread.join(3_000)

        val bound = boundPortRef.get()
        assertTrue(bound in 30_000..59_999, "绑定源端口应在 30000..59999，实际 $bound")
        assertEquals(bound, acceptedSourcePort.get(), "手机侧 accept 看到的对端源端口必须与先报出的车机源端口一致")
        assertEquals(listOf("bound:$bound", "connected"), order)
    }
}
