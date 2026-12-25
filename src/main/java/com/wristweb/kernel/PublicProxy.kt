package com.wristweb.kernel

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * 只肯连公网的本机 SOCKS5 代理，受限网页的所有连接都从这里走。
 * 域名由它解析、检查，并且只连检查过的那个地址，所以跳转、子请求和 DNS 重绑定都绕不过去。
 * 用随机的用户名和密码，手表上的其他应用用不了。
 */
internal class PublicProxy(private val allowed: (InetAddress) -> Boolean = ::isPublic) {

    val username = UUID.randomUUID().toString()
    val password = UUID.randomUUID().toString()

    private val server = ServerSocket(0, 50, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    val port get() = server.localPort

    /** 因为是内网而拒绝过的域名，用来把「连不上」说清楚 */
    private val blocked = ConcurrentHashMap.newKeySet<String>()

    init {
        run("proxy") {
            while (true) {
                val client = server.accept()
                run("proxy-client") { serve(client) }
            }
        }
    }

    fun wasBlocked(url: String?): Boolean {
        val host = runCatching { URI(url).host }.getOrNull() ?: return false
        return host.trim('[', ']').lowercase() in blocked
    }

    private fun serve(client: Socket) {
        var remote: Socket? = null
        try {
            client.soTimeout = HANDSHAKE_TIMEOUT
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val target = handshake(input, output) ?: return
            remote = target
            client.soTimeout = 0
            run("proxy-up") { pump(input, target, client) }
            pump(target.getInputStream(), client, target)
        } catch (_: IOException) {
            // 任何一头断开都按连接结束处理
        } finally {
            // 上行线程也读完了才算结束；这里关掉会让它马上退出
            client.closeQuietly()
            remote?.closeQuietly()
        }
    }

    /** 完成 SOCKS5 握手并连上目标，拒绝时返回 null */
    private fun handshake(input: DataInputStream, output: OutputStream): Socket? {
        if (input.readUnsignedByte() != 5) return null
        val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
        if (USER_PASSWORD !in methods) {
            output.write(byteArrayOf(5, -1))
            return null
        }
        output.write(byteArrayOf(5, USER_PASSWORD))
        input.readUnsignedByte()
        val known = (input.readText() == username) and (input.readText() == password)
        output.write(byteArrayOf(1, if (known) 0 else 1))
        if (!known) return null

        input.readUnsignedByte()
        val command = input.readUnsignedByte()
        input.readUnsignedByte()
        val host = when (input.readUnsignedByte()) {
            1 -> InetAddress.getByAddress(ByteArray(4).also(input::readFully)).hostAddress.orEmpty()
            3 -> input.readText().trim('[', ']').lowercase()
            4 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress.orEmpty()
            else -> return null
        }
        val port = input.readUnsignedShort()
        if (command != CONNECT) return output.refuse(7)
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (_: UnknownHostException) {
            return output.refuse(4)
        }
        // 有一个是内网就全部不连：正常网站不会这样解析
        if (!addresses.all(allowed)) {
            if (blocked.size < 1000) blocked += host
            return output.refuse(2)
        }
        for (address in addresses.take(MAX_ATTEMPTS)) {
            val remote = Socket()
            try {
                remote.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT)
                remote.tcpNoDelay = true
                output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                return remote
            } catch (_: IOException) {
                remote.closeQuietly()
            }
        }
        return output.refuse(5)
    }

    private fun OutputStream.refuse(code: Int): Socket? {
        write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        return null
    }

    private fun DataInputStream.readText() = String(ByteArray(readUnsignedByte()).also(::readFully), Charsets.ISO_8859_1)

    /** 把 [from] 的数据搬到 [to]，读完后只关这一个方向；出错就两头都断开 */
    private fun pump(from: InputStream, to: Socket, other: Socket) {
        try {
            val output = to.getOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
            }
            to.shutdownOutput()
        } catch (_: IOException) {
            to.closeQuietly()
            other.closeQuietly()
        }
    }

    private fun run(name: String, block: () -> Unit) = thread(isDaemon = true, name = name) { runCatching(block) }

    private fun Socket.closeQuietly() = runCatching { close() }

    companion object {
        /** 第一次打开受限网页时才启动 */
        val shared by lazy { PublicProxy() }

        private const val CONNECT = 1
        private const val USER_PASSWORD: Byte = 2
        private const val HANDSHAKE_TIMEOUT = 10_000
        private const val CONNECT_TIMEOUT = 10_000
        private const val MAX_ATTEMPTS = 3
    }
}

/** 公网地址。198.18.0.0/15 也算：手机上的代理软件用它当假地址，挡掉就什么网页都打不开了 */
internal fun isPublic(address: InetAddress): Boolean {
    if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
        address.isAnyLocalAddress || address.isMulticastAddress
    ) return false
    val b = address.address.map { it.toInt() and 0xFF }
    if (address is Inet4Address) {
        return b[0] != 0 && b[0] < 240 && !(b[0] == 100 && b[1] in 64..127) // 运营商级 NAT，Tailscale 等也用
    }
    fun embedded(at: Int) = isPublic(InetAddress.getByAddress(ByteArray(4) { b[at + it].toByte() }))
    return when {
        b[0] and 0xFE == 0xFC -> false // fc00::/7
        b.take(12).all { it == 0 } -> false // 旧的 IPv4 兼容地址
        b[0] == 0x20 && b[1] == 0x02 -> embedded(2) // 6to4
        b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF && b[3] == 0x9B -> embedded(12) // NAT64
        else -> true
    }
}
