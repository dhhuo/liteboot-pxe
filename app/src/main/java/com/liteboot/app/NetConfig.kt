package com.liteboot.app

import java.net.InetAddress

/** 用 root 通过 ip 命令配置 USB 有线网卡的静态 IP。 */
object NetConfig {
    data class Result(val ok: Boolean, val messages: MutableList<String> = mutableListOf())

    fun prefixLen(mask: String): Int {
        return try {
            val octets = mask.split(".").map { it.toInt() and 0xFF }
            var count = 0
            for (o in octets) count += Integer.bitCount(o)
            count
        } catch (e: Exception) { 24 }
    }

    fun baseAddress(ip: String, mask: String): String {
        return try {
            val a = InetAddress.getByName(ip).address
            val m = InetAddress.getByName(mask).address
            val b = ByteArray(4)
            for (i in 0..3) b[i] = (a[i].toInt() and m[i].toInt()).toByte()
            InetAddress.getByAddress(b).hostAddress
        } catch (e: Exception) { "192.168.66.0" }
    }

    /** 配置接口 IP。返回是否成功。 */
    fun configure(cfg: ServerConfig): Result {
        val r = Result(true)
        val prefix = prefixLen(cfg.netmask)
        val cmds = listOf(
            // 允许 app 进程绑定 DHCP(67)/TFTP(69) 特权端口
            "sysctl -w net.ipv4.ip_unprivileged_port_start=0",
            "ip addr flush dev ${cfg.iface} 2>/dev/null",
            "ip link set ${cfg.iface} up",
            "ip addr add ${cfg.ip}/${prefix} dev ${cfg.iface}",
            // 常见网络管理干扰时可选：忽略 Android 对 eth 的管理
            "ip route add ${cfg.gateway}/32 dev ${cfg.iface} 2>/dev/null",
        )
        for (cmd in cmds) {
            val res = Root.execViaSu(cmd)
            r.messages.add("$cmd  ->  ${if (res.ok) "ok" else "warn(${res.exitCode}): ${res.output}"}")
            // 非致命错误不阻断
        }
        return r
    }

    /** 校验字符串是否为合法 IPv4。 */
    fun isIPv4(s: String): Boolean {
        val parts = s.split(".")
        if (parts.size != 4) return false
        return parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } && p.toInt() in 0..255 }
    }
}
