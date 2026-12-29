package app.dsh.mobile.engine

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxDnsListenerTest {
    private val host = InetAddress.getByName("127.0.0.1")

    private fun exercise(listener: LinuxDnsListener, client: DatagramSocket) {
        val port = listener.port
        assertEquals(port, listener.tcp.localPort)
        assertEquals(port, listener.udp.localPort)
        listener.udp.soTimeout = 2000
        listener.tcp.soTimeout = 2000
        client.send(DatagramPacket(byteArrayOf(9), 1, host, port))
        val received = DatagramPacket(ByteArray(1), 1)
        listener.udp.receive(received)
        assertEquals(9, received.data[0].toInt())
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 2000)
            listener.tcp.accept().use { assertEquals(port, it.localPort) }
        }
    }

    @Test fun occupiedUdpFallsBackToOnePortAndTheSameClientSurvivesRebind() {
        DatagramSocket(0, host).use { client ->
            val port = LinuxDnsListener.bind(client.localPort, 0).use {
                assertTrue(it.port != client.localPort)
                exercise(it, client)
                it.port
            }
            LinuxDnsListener.bind(client.localPort, port).use {
                assertEquals(port, it.port)
                exercise(it, client)
            }
        }
    }

    @Test fun occupiedTcpDoesNotLeakUdpOrChangePublishedPort() {
        val port = ServerSocket(0, 1, host).use { blocker ->
            val busy = blocker.localPort
            LinuxDnsListener.bind(busy, 0).use { assertTrue(it.port != busy) }
            val attempt = runCatching { LinuxDnsListener.bind(0, busy).use { } }
            assertTrue(attempt.exceptionOrNull() is IOException)
            DatagramSocket(busy, host).use { assertEquals(busy, it.localPort) }
            busy
        }
        LinuxDnsListener.bind(0, port).use { assertEquals(port, it.port) }
    }

    @Test fun staleOrClosedListenersCannotPublishAPortAndRestartRetainsThePort() {
        val proxy = LinuxDnsProxy
        fun field(name: String) = proxy.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(proxy)
        try {
            val port = proxy.start()
            assertTrue(port > 0)
            assertEquals(port, proxy.currentPort())
            synchronized(proxy) {
                val last = field("lastProbeOkAt") as java.util.concurrent.atomic.AtomicLong
                last.set(System.currentTimeMillis() - 61_000L)
                assertEquals(0, proxy.currentPort())
                assertEquals(port, proxy.start())
                assertEquals(port, proxy.currentPort())
                // While this lock is held, neither listener thread can mark its own failure.
                (field("server") as ServerSocket).close()
                assertEquals(0, proxy.currentPort())
                assertEquals(port, proxy.start())
                (field("udp") as DatagramSocket).close()
                assertEquals(0, proxy.currentPort())
                assertEquals(port, proxy.start())
            }
            assertEquals(port, proxy.currentPort())
        } finally {
            proxy.stop()
        }
        assertEquals(0, proxy.currentPort())
    }

    @Test fun interruptedRebindKeepsInterruptAndPublishedPort() {
        DatagramSocket(0, host).use { blocker ->
            val busy = blocker.localPort
            Thread.currentThread().interrupt()
            try {
                val attempt = runCatching { LinuxDnsListener.bind(0, busy).use { } }
                assertTrue(attempt.exceptionOrNull() is java.net.BindException)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }
}
