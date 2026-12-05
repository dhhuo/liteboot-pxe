package com.liteboot.app

/**
 * 配置自检：把「存进去也跑不起来」的组合在启动前拦下来。
 *
 * 之前只校验了格式（是不是 IPv4），但 192.168.6.1 / 255.255.0.0 配 192.168.6.10-200 这类
 * 网段不一致的写法能存能启动，DHCP 发出去的租约目标机根本用不了，排查起来非常费劲。
 */
object ConfigCheck {

    fun validate(c: ServerConfig): String? {
        val ip = ipToLong(c.ip) ?: return "本机 IP 不合法：${c.ip}"
        val mask = ipToLong(c.netmask) ?: return "子网掩码不合法：${c.netmask}"
        val gw = ipToLong(c.gateway) ?: return "网关不合法：${c.gateway}"
        val rs = ipToLong(c.rangeStart) ?: return "地址池起始不合法：${c.rangeStart}"
        val re = ipToLong(c.rangeEnd) ?: return "地址池结束不合法：${c.rangeEnd}"

        if (!isContiguousMask(mask)) return "子网掩码必须是连续的：${c.netmask}（例如 255.255.255.0）"
        val net = ip and mask
        if (net == 0L && mask != 0L) return "本机 IP 与掩码算出的是 0.0.0.0 网段，请检查掩码：${c.netmask}"

        if (gw != ip && (gw and mask) != net) {
            return "网关 ${c.gateway} 与本机 IP ${c.ip} 不在同一网段（掩码 ${c.netmask}）"
        }
        if ((rs and mask) != net || (re and mask) != net) {
            return "地址池 ${c.rangeStart}-${c.rangeEnd} 与本机 IP ${c.ip} 不在同一网段"
        }
        if (re < rs) return "地址池起始 ${c.rangeStart} 大于结束 ${c.rangeEnd}"
        if (ip in rs..re) return "地址池包含了本机 IP ${c.ip}，会和手机自己抢地址"
        if (gw in rs..re && gw != ip) return "地址池包含了网关 ${c.gateway}"
        if (c.httpPort !in 1..65535) return "HTTP 端口不合法：${c.httpPort}"
        if (c.httpPort < 1024) return "HTTP 端口 ${c.httpPort} 需要 root 才能绑定，建议用 8080"
        return null
    }

    private fun isContiguousMask(m: Long): Boolean {
        if (m == 0L) return false
        val inv = m.inv() and 0xFFFFFFFFL
        return (inv and (inv + 1)) == 0L
    }

    private fun ipToLong(s: String): Long? {
        val parts = s.trim().split('.')
        if (parts.size != 4) return null
        var v = 0L
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            v = (v shl 8) or n.toLong()
        }
        return v
    }
}