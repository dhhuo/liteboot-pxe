package com.liteboot.app.server

import com.liteboot.app.SessionTracker
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * 纯 Java TFTP 服务器（UDP 69，需 root）。
 * 支持 RRQ 读取与 blksize 大块选项；用于下发 iPXE 引导文件。
 */
class TftpServer(
    private val rootDir: () -> File,
    private val log: (String) -> Unit,
    private val serverIp: String,
    private val soMark: Int = 0,
) {
    private var socket: DatagramSocket? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        running = true
        thread = Thread(::loop, "pxe-tftp").also { it.start() }
    }

    fun stop() {
        running = false
        socket?.close()
        thread?.join(1200)
    }

    private fun loop() {
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(69))
                // 监听 socket 也要打 mark：后面直接用它回 DATA（源端口必须是 69）
                setSoMark(this)
            }
            log("TFTP 已监听 UDP 0.0.0.0:69")
        } catch (e: Exception) {
            log("TFTP 启动失败: ${e.message}")
            running = false
            return
        }
        val buf = ByteArray(1500)
        while (running) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                socket!!.receive(pkt)
                val data = buf.copyOf(pkt.length)
                // 串行处理：传输必须复用这个 :69 socket 收发。
                // UEFI/EDK2 的 PXE 客户端只接受来源端口为 69 的 TFTP 报文（BIOS PXE ROM 不挑），
                // 用临时端口回包时表现为「RRQ 收到了但 DATA 永远没有 ACK」。
                val op = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                if (op == 1) {
                    try { handleRrq(data, pkt.address, pkt.port) }
                    catch (e: Exception) { log("TFTP: ${e.message}") }
                }
            } catch (e: Exception) {
                if (running) log("TFTP 收包异常: ${e.message}")
            }
        }
    }

    private fun handleRrq(pkt: ByteArray, addr: java.net.InetAddress, port: Int) {
        if (pkt.size < 4) return
        val op = ((pkt[0].toInt() and 0xFF) shl 8) or (pkt[1].toInt() and 0xFF)
        if (op != 1) return  // 只处理 RRQ

        // 解析 filename \0 mode \0 [options]
        var i = 2
        val filename = readString(pkt, i); i += filename.length + 1
        val mode = readString(pkt, i); i += mode.length + 1

        // 防路径穿越
        if (filename.contains("..") || filename.startsWith("/") || filename.contains("\\")) {
            sendError(addr, port, 2, "Access violation")
            return
        }
        val file = File(rootDir(), filename)
        if (!file.exists() || !file.isFile) {
            log("TFTP: 请求文件不存在 -> $filename")
            sendError(addr, port, 1, "File not found")
            return
        }
        if (!file.canonicalPath.startsWith(rootDir().canonicalPath)) {
            sendError(addr, port, 2, "Access violation")
            return
        }

        // 解析 RRQ 选项：key \0 value \0 ...
        val asked = LinkedHashMap<String, String>()
        while (i < pkt.size && pkt[i] != 0.toByte()) {
            val key = readString(pkt, i); i += key.length + 1
            if (i >= pkt.size) break
            val value = readString(pkt, i); i += value.length + 1
            if (key.isNotEmpty()) asked[key.lowercase()] = value
        }
        var blksize = asked["blksize"]?.toIntOrNull()?.coerceIn(512, 1468) ?: 512

        val data = file.readBytes()
        log("TFTP: RRQ $filename from ${addr.hostAddress}:$port (${data.size} bytes, opts=$asked)")
        SessionTracker.tftp(addr.hostAddress ?: "", filename)

        // 回包用临时端口（与 dnsmasq 一致，netboot.xyz 就是靠 dnsmasq 给 UEFI 客户端发 iPXE）。
        // Android 策略路由要求给 socket 打 eth0 的 SO_MARK，否则 DATA 会被判给 wlan0。
        val tmp = DatagramSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName(serverIp), 0))
            setSoMark(this)
        }
        try {
            tmp.soTimeout = 3000
            // 客户端带了 option 就必须回 OACK，且要把它能接受的选项全回显；
            // 少回一项（例如请求了 tsize 却只回 blksize）EDK2 会判为不支持并中止传输。
            if (asked.isNotEmpty()) {
                val oack = buildOack(blksize, data.size.toLong(), asked)
                tmp.send(DatagramPacket(oack, oack.size, addr, port))
                if (!waitAck(tmp, 0)) {
                    log("TFTP: OACK 无 ACK，改为直接按 512 字节块发送")
                    blksize = 512
                }
            }
            // 分块发送
            var block = 1
            var off = 0
            while (true) {
                val len = minOf(blksize, data.size - off)
                val p = ByteArray(4 + len)
                p[0] = 0; p[1] = 3  // DATA
                p[2] = ((block ushr 8) and 0xFF).toByte()
                p[3] = (block and 0xFF).toByte()
                if (len > 0) System.arraycopy(data, off, p, 4, len)
                tmp.send(DatagramPacket(p, p.size, addr, port))
                off += len
                // 等待 ACK；超时重发当前块一次
                if (!waitAck(tmp, block)) {
                    log("TFTP: block $block ACK 超时，重发（客户端可能收不到回包）")
                    tmp.send(DatagramPacket(p, p.size, addr, port))
                    if (!waitAck(tmp, block)) {
                        log("TFTP: block $block 重发仍无 ACK，放弃本次传输")
                        return
                    }
                }
                if (len < blksize) break  // 最后一块
                block = (block + 1) and 0xFFFF
                if (block == 0) block = 1
                if (off >= data.size) {
                    // 发送 0 长度的终止块
                    val z = ByteArray(4)
                    z[0] = 0; z[1] = 3; z[2] = ((block ushr 8) and 0xFF).toByte(); z[3] = (block and 0xFF).toByte()
                    tmp.send(DatagramPacket(z, 4, addr, port))
                    waitAck(tmp, block)
                    break
                }
            }
        } finally {
            try { tmp.close() } catch (_: Exception) {}
        }
    }

    /**
     * 给 socket 打上目标接口的 SO_MARK（fwmark）。Android 网络栈（netd eBPF 策略路由）
     * 只认已注册网络的 fwmark：单播 DATA 若不打 eth0 的 mark，fwmark=0 会查 local_network
     * 表（不含未注册的有线接口）而被错误路由到 wlan0。SO_MARK 需要 root（CAP_NET_ADMIN）。
     */
    private fun setSoMark(sock: DatagramSocket) {
        if (soMark == 0) return
        try {
            android.system.Os.setsockoptInt(fdOf(sock), 1 /*SOL_SOCKET*/, 36 /*SO_MARK*/, soMark)
            log("TFTP: SO_MARK=0x" + Integer.toHexString(soMark) + " 已设置")
        } catch (e: Exception) {
            log("TFTP: SO_MARK 设置失败: ${e.message}")
        }
    }

    /** 反射取 DatagramSocket 的 FileDescriptor（ART：DatagramSocket -> DatagramSocketImpl -> fd）。 */
    private fun fdOf(sock: DatagramSocket): java.io.FileDescriptor {
        val implField = DatagramSocket::class.java.declaredFields.firstOrNull {
            java.net.DatagramSocketImpl::class.java.isAssignableFrom(it.type)
        } ?: throw NoSuchFieldException("DatagramSocket.impl")
        implField.isAccessible = true
        val impl = implField.get(sock)
        var cls: Class<*>? = impl.javaClass
        while (cls != null) {
            try {
                val f = cls.getDeclaredField("fd")
                f.isAccessible = true
                return f.get(impl) as java.io.FileDescriptor
            } catch (e: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        throw NoSuchFieldException("fd")
    }

    /**
     * 构造 OACK：只回显我们真正支持的选项，且必须覆盖客户端请求过的每一项
     * （blksize / tsize / timeout）。EDK2 的 PXE 客户端在选项没被全部应答时会中止传输。
     */
    private fun buildOack(blksize: Int, tsize: Long, asked: Map<String, String>): ByteArray {
        val sb = StringBuilder()
        sb.append("blksize").append('\u0000').append(blksize).append('\u0000')
        if (asked.containsKey("tsize")) sb.append("tsize").append('\u0000').append(tsize).append('\u0000')
        asked["timeout"]?.toIntOrNull()?.let {
            sb.append("timeout").append('\u0000').append(it.coerceIn(1, 60)).append('\u0000')
        }
        val body = sb.toString().toByteArray(Charsets.US_ASCII)
        val oack = ByteArray(2 + body.size)
        oack[0] = 0; oack[1] = 6  // OACK（TFTP opcode 6；5 是 ERROR）
        System.arraycopy(body, 0, oack, 2, body.size)
        return oack
    }

    private fun waitAck(sock: DatagramSocket, block: Int): Boolean {
        return try {
            val b = ByteArray(60000)
            while (true) {
                val p = DatagramPacket(b, b.size)
                sock.receive(p)
                val op = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
                if (op == 4) {
                    val ackBlock = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
                    return ackBlock == block
                }
                // 非 ACK：记录来源与类型，便于判断客户端是否在重发 RRQ / 报错
                val from = try { p.address.hostAddress + ":" + p.port } catch (_: Exception) { "?" }
                val msg = if (op == 5 && p.length > 4) {
                    String(b, 4, p.length - 4, Charsets.US_ASCII).trimEnd('\u0000')
                } else ""
                log("TFTP: 等待 ACK#$block 时收到 op=$op 来自 $from (${p.length} 字节) $msg")
            }
            false  // 不可达，但满足 Boolean 返回类型
        } catch (e: Exception) { false }
    }

    private fun sendError(addr: java.net.InetAddress, port: Int, code: Int, msg: String) {
        try {
            val m = msg.toByteArray(Charsets.US_ASCII)
            val p = ByteArray(4 + m.size)
            p[0] = 0; p[1] = 5  // ERROR
            p[2] = ((code ushr 8) and 0xFF).toByte(); p[3] = (code and 0xFF).toByte()
            System.arraycopy(m, 0, p, 4, m.size)
            DatagramSocket().apply {
                send(DatagramPacket(p, p.size, addr, port))
                close()
            }
        } catch (_: Exception) {}
    }

    private fun readString(buf: ByteArray, from: Int): String {
        var i = from
        val sb = StringBuilder()
        while (i < buf.size && buf[i] != 0.toByte()) { sb.append(buf[i].toInt().toChar()); i++ }
        return sb.toString()
    }
}
