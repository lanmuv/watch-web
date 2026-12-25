package com.wristweb.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class PublicProxyTest {

    @Test
    fun privateAddressesAreRejected() {
        for (ip in listOf(
            "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.1.1", "100.64.0.1", "0.0.0.0", "0.1.2.3",
            "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1", "fd12::1", "ff02::1", "::ffff:192.168.1.1", "::127.0.0.1",
            "64:ff9b::a00:1", "2002:c0a8:101::1",
        )) assertFalse(ip, isPublic(InetAddress.getByName(ip)))
        // 198.18 是代理软件的假地址
        for (ip in listOf("1.1.1.1", "100.63.0.1", "100.128.0.1", "172.32.0.1", "198.18.0.5", "2606:4700::1111", "64:ff9b::101:101"))
            assertTrue(ip, isPublic(InetAddress.getByName(ip)))
    }

    /** 收到一行就原样送回的服务器，返回端口 */
    private fun echoServer(onConnect: () -> Unit = {}): Int {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) server.accept().use { onConnect(); it.getOutputStream().write(it.getInputStream().readBytes()) }
        }
        return server.localPort
    }

    /** 返回代理的答复码，-1 表示认证没过 */
    private fun connect(proxy: PublicProxy, host: String, port: Int, password: String = proxy.password): Pair<Int, Socket> {
        val socket = Socket("127.0.0.1", proxy.port).apply { soTimeout = 5000 }
        val out = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())
        fun text(value: String) = byteArrayOf(value.length.toByte()) + value.toByteArray()
        out.write(byteArrayOf(5, 1, 2))
        assertEquals(5, input.readByte().toInt()); assertEquals(2, input.readByte().toInt())
        out.write(byteArrayOf(1) + text(proxy.username) + text(password))
        input.readByte()
        if (input.readByte().toInt() != 0) return -1 to socket
        out.write(byteArrayOf(5, 1, 0, 3) + text(host) + byteArrayOf((port shr 8).toByte(), port.toByte()))
        val reply = ByteArray(10).also(input::readFully)
        return reply[1].toInt() to socket
    }

    @Test
    fun relaysBothWaysAndPassesEndOfStream() {
        val proxy = PublicProxy { true }
        val (code, socket) = connect(proxy, "localhost", echoServer())
        assertEquals(0, code)
        val data = ByteArray(300_000) { it.toByte() }
        thread { socket.getOutputStream().write(data); socket.shutdownOutput() }
        assertTrue(data.contentEquals(socket.getInputStream().readBytes()))
    }

    /** 域名解析到内网也不连，并且记下来好说明原因 */
    @Test
    fun refusesPrivateHostsWithoutConnecting() {
        var touched = false
        val port = echoServer { touched = true }
        val proxy = PublicProxy()
        for (host in listOf("localhost", "127.0.0.1", "[::1]")) assertEquals(host, 2, connect(proxy, host, port).first)
        Thread.sleep(100)
        assertFalse(touched)
        assertTrue(proxy.wasBlocked("http://localhost:$port/a?b"))
        assertTrue(proxy.wasBlocked("http://[::1]/"))
        assertFalse(proxy.wasBlocked("https://example.com/"))
        assertFalse(proxy.wasBlocked(null))
    }

    @Test
    fun strangersCannotUseIt() = assertEquals(-1, connect(PublicProxy { true }, "localhost", echoServer(), password = "x").first)
}
