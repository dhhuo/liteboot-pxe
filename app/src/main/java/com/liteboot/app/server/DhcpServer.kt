package com.liteboot.app.server

import com.liteboot.app.ServerConfig
import com.liteboot.app.SessionTracker
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * 纯 Java DHCP 服务器（UDP 67，需 root）。
 * 处理 DISCOVER/OFFER、REQUEST/ACK，下发 IP 及 PXE option 66/67。
 */
class DhcpServer(
    private val cfg: () -> ServerConfig,
    private val log: (String) -> Unit,
    private val leasePath: String? = null,
) {
    private var socket: DatagramSocket? = null
    private val leases = ConcurrentHashMap<String, Int>()  // mac -> host last octet
    private var lastLeaseSave = 0L

    init { loadLeases() }

    /** 从文件恢复租约：重启后同一台客户端仍拿同一个 IP，省掉一轮重新协商。 */
    private fun loadLeases() {
        val p = leasePath ?: return
        try {
            val f = java.io.File(p)
            if (!f.isFile) return
            f.readLines(Charsets.UTF_8).forEach { line ->
                val i = line.indexOf('=')
                if (i > 0) {
                    val mac = line.substring(0, i).trim()
                    val oct = line.substring(i + 1).trim().toIntOrNull()
                    if (mac.isNotEmpty() && oct != null && oct in 1..254) leases[mac] = oct
                }
            }
            if (leases.isNotEmpty()) log("DHCP: 已恢复 ${leases.size} 条历史租约")
        } catch (_: Exception) {}
    }

    private fun saveLeases(force: Boolean = false) {
        val p = leasePath ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastLeaseSave < 1500) return
        lastLeaseSave = now
        try {
            java.io.File(p).writeText(
                leases.entries.joinToString("\n") { "${it.key}=${it.value}" }, Charsets.UTF_8
            )
        } catch (_: Exception) {}
    }

    /** MAC 白名单：支持完整 MAC 或前缀；: - 空格、大小写都不敏感。 */
    private fun macAllowed(list: String, mac: String): Boolean {
        val m = mac.replace(":", "").replace("-", "").lowercase()
        return list.split(',', ';', ' ', '\n', '\t')
            .map { it.replace(":", "").replace("-", "").trim().lowercase() }
            .filter { it.isNotEmpty() }
            .any { m.startsWith(it) }
    }
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        running = true
        thread = Thread(::loop, "pxe-dhcp").also { it.start() }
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
                broadcast = true
                bind(InetSocketAddress(67))
            }
            log("DHCP 已监听 UDP 0.0.0.0:67")
        } catch (e: Exception) {
            log("DHCP 启动失败: ${e.message}")
            running = false
            return
        }
        val buf = ByteArray(1500)
        while (running) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                socket!!.receive(pkt)
                handle(buf, pkt.length, pkt.address)
            } catch (e: Exception) {
                if (running) log("DHCP 收包异常: ${e.message}")
            }
        }
    }

    private fun handle(buf: ByteArray, len: Int, from: InetAddress) {
        if (len < 240) return
        if ((buf[0].toInt() and 0xFF) != 1) return  // op must be BOOTREQUEST

        val xid = ByteArray(4).also { System.arraycopy(buf, 4, it, 0, 4) }
        val mac = ByteArray(6).also { System.arraycopy(buf, 28, it, 0, 6) }
        val macStr = mac.joinToString(":") { "%02x".format(it) }
        val broadcastBit = (buf[10].toInt() and 0x80) != 0

        val opts = parseOptions(buf, 240, len)
        val msgType = opts[53]?.firstOrNull()?.toInt() ?: return
        val requestedIp = opts[50]?.let { ipInt(it) }
        val serverId = opts[54]?.let { ipInt(it) }
        // iPXE 标志：iPXE 2.x 的 DHCP 参数请求列表（option 55）含 175(0xAF)、直接携带 option 175，
        // 或 option 60 vendor class 前缀为 "iPXE"。Intel/EDK2 PXE ROM 均不带 175。
        // iPXE 二次 DHCP 必须拿到 boot.ipxe 脚本，否则再发 ipxe.pxe 会导致自举循环。
        val vc60 = opts[60]?.let { String(it, Charsets.US_ASCII) } ?: ""
        val isIPXE = opts.containsKey(175)
            || opts[55]?.any { (it.toInt() and 0xFF) == 175 } == true
            || vc60.startsWith("iPXE")
        if (isIPXE) log("DHCP: 识别 iPXE 客户端 (vendor=$vc60) -> bootfile=boot.ipxe")

        log("DHCP: 收到 type=$msgType 来自 $from MAC=$macStr 应答=${if (broadcastBit) "广播" else "单播"}")

        val c = cfg()
        val serverIp = c.ip
        if (c.macWhitelist.isNotBlank() && !macAllowed(c.macWhitelist, macStr)) {
            log("DHCP: $macStr 不在白名单内，忽略")
            return
        }

        // ---- ProxyDHCP 模式 ----
        // 局域网里已经有 DHCP（路由器）时，本机不再分地址，只回答 PXE 客户端：
        // OFFER/ACK 的 yiaddr 填 0，只给 siaddr + 引导文件名（PXE 规范里的 proxyDHCP 应答）。
        // 非 PXE 客户端一句话都不回，避免和路由器抢答；RELEASE/NAK 也不参与。
        if (c.dhcpMode == "proxy") {
            val pxeClient = vc60.startsWith("PXEClient", true) || isIPXE || opts.containsKey(93)
            if (!pxeClient) return
            if (msgType != 1 && msgType != 3) return
            val reply = buildReply(
                if (msgType == 1) 2 else 5, xid, 0, mac, c, serverIp, opts, isIPXE, true, proxy = true
            )
            send(reply, from, true, 0, c)
            val file = if (isIPXE) "boot.ipxe" else if ((opts[93]?.let { it.size >= 2 && it[0].toInt() != 0 } ?: false)) "ipxe.efi" else c.bootFile()
            log("DHCP(proxy): ${if (msgType == 1) "OFFER" else "ACK"} 只下发引导 -> $macStr 引导=$file")
            SessionTracker.dhcp(macStr, "局域网 DHCP 分配", "ProxyDHCP 已下发引导 $file")
            return
        }
        if (serverId != null && serverId != ipInt(ipBytes(serverIp))) {
            // 请求目标是别的服务器，忽略（避免干扰其他 DHCP）
            log("DHCP: 忽略指向其他服务器 ${ipOf(serverId)} 的请求")
            return
        }

        when (msgType) {
            1 -> { // DISCOVER -> OFFER
                val octet = alloc(macStr, requestedIp, c)
                if (octet < 0) { log("DHCP: 地址池已满"); return }
                val reply = buildReply(2, xid, octet, mac, c, serverIp, opts, isIPXE, broadcastBit)
                send(reply, from, broadcastBit, octet, c)
                log("DHCP: OFFER ${c.rangeStart.substringBeforeLast('.')}.$octet -> $macStr")
                log("DHCP: OFFER opts=" + reply.copyOfRange(236, reply.size).joinToString("") { "%02x".format(it) })
                SessionTracker.dhcp(macStr, "${c.rangeStart.substringBeforeLast('.')}.$octet", "已 Offer")
                saveLeases()
            }
            3 -> { // REQUEST -> ACK
                val octet = leases[macStr] ?: alloc(macStr, requestedIp, c)
                if (octet < 0) { log("DHCP: 地址池已满"); return }
                val reply = buildReply(5, xid, octet, mac, c, serverIp, opts, isIPXE, broadcastBit)
                send(reply, from, broadcastBit, octet, c)
                log("DHCP: ACK ${c.rangeStart.substringBeforeLast('.')}.$octet -> $macStr")
                SessionTracker.dhcp(macStr, "${c.rangeStart.substringBeforeLast('.')}.$octet", "已分配地址，等待取引导文件")
                saveLeases(force = true)
            }
            8 -> { leases.remove(macStr); saveLeases(force = true) }  // RELEASE
            7 -> { leases.remove(macStr) }  // NAK? ignore
            else -> {}
        }
    }

    private fun alloc(macStr: String, requested: Int?, c: ServerConfig): Int {
        leases[macStr]?.let { return it }
        val start = lastOctet(c.rangeStart)
        val end = lastOctet(c.rangeEnd)
        val used = leases.values.toSet()
        // 优先用户请求的 IP
        if (requested != null) {
            val reqHost = requested and 0xFF
            if (reqHost in start..end && reqHost !in used) {
                leases[macStr] = reqHost
                return reqHost
            }
        }
        var o = start
        while (o <= end) {
            if (o !in used) { leases[macStr] = o; return o }
            o++
        }
        return -1
    }

    private fun buildReply(
        type: Int, xid: ByteArray, octet: Int, mac: ByteArray,
        c: ServerConfig, serverIp: String, reqOpts: Map<Int, ByteArray>, ipxe: Boolean,
        broadcast: Boolean, proxy: Boolean = false
    ): ByteArray {
        // ProxyDHCP 应答：yiaddr 必须为 0（告诉客户端「地址不是我给的」），
        // 同时不能带租期/掩码/网关/DNS，否则客户端会把这套网络参数当成真的。
        val yiaddr = if (proxy) 0 else ipInt(ipBytes("${c.rangeStart.substringBeforeLast('.')}.$octet"))
        // client arch（RFC 4578）：0000=BIOS，0007=EFI x64，0009=EFI x64 HTTP 等。
        // 按 arch 自动判定 BIOS/UEFI，不再依赖用户手工切换 bootMode：
        // 同一个服务器可以同时给 BIOS 机器下发 ipxe.pxe、给 UEFI 机器下发 ipxe.efi。
        val arch = reqOpts[93]?.takeIf { it.size >= 2 }
            ?.let { (it[0].toInt() and 0xFF) shl 8 or (it[1].toInt() and 0xFF) } ?: 0
        val uefi = arch != 0
        // 512 缓冲：BOOTP 头(236) + options(53/54/51/1/3/6/66/67 + vendor) + bootfile 名
        val out = ByteArray(512)
        out[0] = 2            // BOOTREPLY
        out[1] = 1
        out[2] = 6
        out[3] = 0
        System.arraycopy(xid, 0, out, 4, 4)
        // secs(2)=0；flags 必须回显客户端的 broadcast 位：置 0 会让 iPXE 在还没有 IP 时
        // 去单播 REQUEST，直接报 "Network unreachable"，表现为永远只 DISCOVER 不 REQUEST。
        out[8] = 0; out[9] = 0
        if (broadcast) out[10] = 0x80.toByte()
        out[11] = 0
        writeInt(out, 12, 0)      // ciaddr
        writeInt(out, 16, yiaddr) // yiaddr
        writeInt(out, 20, ipInt(ipBytes(serverIp)))  // siaddr = TFTP server
        writeInt(out, 24, 0)      // giaddr
        System.arraycopy(mac, 0, out, 28, 6)
        // chaddr 16 bytes: mac at 28..33, rest 0
        // file(128) at 108: put boot file name
        val bootFile = (if (ipxe) "boot.ipxe" else if (uefi) "ipxe.efi" else c.bootFile()).toByteArray(Charsets.US_ASCII)
        System.arraycopy(bootFile, 0, out, 108, minOf(bootFile.size, 128))

        var o = 236
        val cookie = byteArrayOf(0x63.toByte(), 0x82.toByte(), 0x53.toByte(), 0x63.toByte())
        System.arraycopy(cookie, 0, out, o, 4); o += 4
        // option 53 msgtype
        out[o++] = 53; out[o++] = 1; out[o++] = type.toByte()
        // option 54 server id
        out[o++] = 54; out[o++] = 4
        writeInt(out, o, ipInt(ipBytes(serverIp))); o += 4
        // option 51 lease 12h / 1 掩码 / 3 网关 / 6 DNS：仅「完整 DHCP」模式下发。
        // ProxyDHCP 模式下这些字段必须缺席，地址与网络参数归局域网里的 DHCP。
        if (!proxy) {
            // option 51 lease 12h
            out[o++] = 51; out[o++] = 4
            writeInt(out, o, 43200); o += 4
            // option 1 subnet mask
            out[o++] = 1; out[o++] = 4
            writeInt(out, o, ipInt(ipBytes(c.netmask))); o += 4
            // option 3 router
            out[o++] = 3; out[o++] = 4
            writeInt(out, o, ipInt(ipBytes(c.gateway))); o += 4
            // option 6 dns = server
            out[o++] = 6; out[o++] = 4
            writeInt(out, o, ipInt(ipBytes(serverIp))); o += 4
        }
        // option 66 tftp server name
        val tftpName = serverIp.toByteArray(Charsets.US_ASCII)
        out[o++] = 66; out[o++] = tftpName.size.toByte()
        System.arraycopy(tftpName, 0, out, o, tftpName.size); o += tftpName.size
        // UEFI PXE ROM（EDK2 PxeBc）对 OFFER 的 PXE 扩展选项（93/97/94/60/43）回显解析严格，
        // 任何非标准/不匹配内容都可能让固件整包丢弃（表现为只 DISCOVER 不 REQUEST）；
        // 对 UEFI（arch!=0）只给纯标准字段（53/54/51/1/3/6/66/67 + siaddr + file），
        // BIOS（arch=0）保留回显与 option 43（PXE-E55 修复）。
        // option 93 client arch（echo 请求，仅 OFFER；BIOS PXE ROM 校验架构）
        // iPXE 例外：iPXE 一旦在 OFFER 里看到 PXE 扩展字段（60/93/94/97/43），会把它当作
        // proxyDHCP 应答而拒绝认领 yiaddr，表现为只发 DISCOVER、永不发送 REQUEST。
        if (type == 2 && !uefi && !ipxe) reqOpts[93]?.let { if (it.size >= 2) {
            out[o++] = 93; out[o++] = 2; out[o++] = it[0]; out[o++] = it[1]
        } }
        // option 97 client GUID/UUID（echo 请求的 17 字节 type+GUID，仅 OFFER；BIOS PXE ROM 要求 OFFER 回带）
        if (type == 2 && !uefi && !ipxe) reqOpts[97]?.let { if (it.size == 17) {
            out[o++] = 97; out[o++] = 17
            System.arraycopy(it, 0, out, o, 17); o += 17
        } }
        // option 94 NDI（UNDI 版本 3 字节）echo：BIOS PXE ROM 校验 UNDI 版本
        if (type == 2 && !uefi && !ipxe) reqOpts[94]?.let { if (it.size == 3) {
            out[o++] = 94; out[o++] = 3
            System.arraycopy(it, 0, out, o, 3); o += 3
        } }
        // option 60 vendor class：固件 PXE 栈以"PXEClient"前缀识别 PXE 服务器 OFFER，
        // 部分固件（VMware UEFI）要求完整回显客户端 vendor class（含 Arch/UNDI 段）；
        // 统一回显客户端 DISCOVER 的 option 60 原值（不存在时用标准 "PXEClient"）。
        // iPXE 不回显：带 PXEClient 的 OFFER 会被 iPXE 判为 proxyDHCP（只发 boot 不给地址）。
        if (type == 2 && !ipxe) {
            val vendor = reqOpts[60]?.takeIf { it.isNotEmpty() } ?: "PXEClient".toByteArray(Charsets.US_ASCII)
            out[o++] = 60; out[o++] = vendor.size.toByte()
            System.arraycopy(vendor, 0, out, o, vendor.size); o += vendor.size
        }
        // option 43 vendor encapsulated：OFFER 均携带（BIOS 消除 PXE-E55；UEFI 使固件按
        // DhcpPxe10（PXEClient 前缀 + discover vendor option）最高优先级处理 OFFER，
        // 无 43 时固件落入 Binl 类型或等待 boot server 信息而卡住）。
        // iPXE 客户端不携带（收到 43 会走 4011 二次引导流程破坏网络栈）。
        // discovery control=0x08：只用 boot server list，避免向 4011 proxyDHCP 探测；
        // boot server type 恒为 0x0000（PXE Boot Server，PXE 2.1 标准类型）。
        if (!ipxe) {
            val pxe = ByteArray(3 + 2 + 2 + 1 + 4 + 1)
            var pi = 0
            pxe[pi++] = 6; pxe[pi++] = 1; pxe[pi++] = 0x08
            pxe[pi++] = 8; pxe[pi++] = 7
            pxe[pi++] = 0; pxe[pi++] = 0; pxe[pi++] = 1
            val sip = ipBytes(serverIp)
            System.arraycopy(sip, 0, pxe, pi, 4); pi += 4
            pxe[pi++] = 0xFF.toByte()
            out[o++] = 43; out[o++] = pxe.size.toByte()
            System.arraycopy(pxe, 0, out, o, pxe.size); o += pxe.size
        }
        // option 67 boot file name
        out[o++] = 67; out[o++] = bootFile.size.toByte()
        System.arraycopy(bootFile, 0, out, o, bootFile.size); o += bootFile.size
        // option 255 end + pad
        out[o++] = 255.toByte()
        // BOOTP/DHCP 报文最小 300 字节（RFC 951/1542）：不足时必须用 0 补齐。
        // 去掉 PXE 扩展后给 iPXE 的 OFFER 只有 298 字节，iPXE 会当成非法报文丢弃，
        // 表现为只发 DISCOVER、永不发 REQUEST（PXE 固件因报文带扩展超过 300 才没事）。
        return if (o < 300) out.copyOf(300) else out.copyOf(o)
    }

    private fun send(reply: ByteArray, from: InetAddress, broadcast: Boolean, octet: Int, c: ServerConfig) {
        try {
            // 用绑定 eth0 地址为源的独立 socket 发送：Android 策略路由对 fwmark=0 的 socket 只查
            // local_network 表（不含未注册接口路由），普通 socket 会把 OFFER 路由到 wlan0；绑定源
            // 地址后内核按源地址路由（local 表 192.168.66.1 dev eth0）强制从 eth0 发出。
            val out = DatagramSocket(null).apply {
                reuseAddress = true
                this.broadcast = true
                val addr = InetAddress.getByName(c.ip)
                // 源端口必须是 67：PXE 固件不检查源端口，但 iPXE 会严格校验
                // （非 67 的应答被当成无效包丢弃，表现为永远只 DISCOVER 不 REQUEST）。
                // 与监听用的 0.0.0.0:67 socket 靠 SO_REUSEADDR 共存。
                try {
                    bind(InetSocketAddress(addr, 67))
                } catch (e: Exception) {
                    log("DHCP: 绑定 67 端口发送失败（${e.message}），回退随机端口")
                    bind(InetSocketAddress(addr, 0))
                }
            }
            try {
                if (broadcast || from.isAnyLocalAddress) {
                    // 子网定向广播（192.168.66.255）：源地址路由必然匹配 eth0
                    val bcast = InetAddress.getByAddress(broadcastBytes(c.ip, c.netmask))
                    out.send(DatagramPacket(reply, reply.size, bcast, 68))
                    // 兜底：再发一次全局广播（兼容部分客户端/内核）
                    out.send(DatagramPacket(reply, reply.size, InetAddress.getByName("255.255.255.255"), 68))
                } else {
                    // 单播应答到请求源
                    out.send(DatagramPacket(reply, reply.size, from, 68))
                }
            } finally {
                out.close()
            }
        } catch (e: Exception) {
            log("DHCP 发送失败: ${e.message}")
        }
    }

    private fun broadcastBytes(ip: String, mask: String): ByteArray {
        val ipB = ipBytes(ip)
        val mk = ipBytes(mask)
        val bc = ByteArray(4)
        for (i in 0..3) {
            bc[i] = ((ipB[i].toInt() and 0xFF) or ((mk[i].toInt() and 0xFF).inv() and 0xFF)).toByte()
        }
        return bc
    }

    // ---- helpers ----
    private fun parseOptions(buf: ByteArray, start: Int, end: Int): Map<Int, ByteArray> {
        val map = HashMap<Int, ByteArray>()
        var o = start
        if (o + 4 > end || o - 4 < 0) return map
        // magic cookie 位于 start-4..start-1（BOOTP header 后 236..239），options 从 start(240) 开始
        if (buf[o - 4] != 0x63.toByte() || buf[o - 3] != 0x82.toByte() ||
            buf[o - 2] != 0x53.toByte() || buf[o - 1] != 0x63.toByte()) return map
        while (o < end && (buf[o].toInt() and 0xFF) != 255) {
            val code = buf[o].toInt() and 0xFF
            o++
            if (code == 0) continue
            if (o >= end) break
            val len = buf[o].toInt() and 0xFF
            o++
            if (o + len > end) break
            map[code] = buf.copyOfRange(o, o + len)
            o += len
        }
        return map
    }

    private fun ipBytes(ip: String): ByteArray =
        ip.split(".").map { it.trim().toInt().toByte() }.toByteArray()

    private fun ipInt(bytes: ByteArray): Int {
        var v = 0
        for (b in bytes) v = (v shl 8) or (b.toInt() and 0xFF)
        return v
    }

    private fun ipOf(v: Int): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    private fun lastOctet(ip: String): Int = try {
        ip.split(".").last().trim().toInt()
    } catch (e: Exception) { 100 }

    private fun writeInt(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 3] = (v and 0xFF).toByte()
    }
}
