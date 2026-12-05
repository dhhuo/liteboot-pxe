package com.liteboot.app

/**
 * 有线网卡（eth / enx）自动探测：通过 root 读 sysfs + `ip` 命令，
 * 拿到网卡名、驱动、总线、MAC、是否插网线、协商速率、IPv4、默认网关。
 * 支持同时识别多张（双网卡）场景。
 */
data class EthInfo(
    val ifName: String,
    val ipAddr: String,
    val netMask: String,
    val prefixLen: Int,
    val gateway: String?,
)

/** 单张有线网卡的运行时信息。 */
data class EthNic(
    val ifName: String,
    val driver: String,
    val bus: String,
    val mac: String,
    val carrier: Boolean,
    val speedMbps: Int,
    val ipAddr: String,
    val prefixLen: Int,
    val gateway: String?,
) {
    fun speedText(): String = when {
        speedMbps >= 1000 -> String.format("%.1f Gbps", speedMbps / 1000.0)
        speedMbps > 0 -> "$speedMbps Mbps"
        else -> "速率未知"
    }

    fun linkText(): String = if (carrier) "已插网线" else "未插网线"

    fun ipText(): String = if (ipAddr.isBlank()) "未配置 IP" else "$ipAddr/$prefixLen"

    /** 形如「r8152 · USB · 1.0 Gbps · 192.168.6.1/24」 */
    fun metaText(): String {
        val parts = mutableListOf<String>()
        parts.add(if (driver.isBlank()) "驱动未知" else driver)
        if (bus.isNotBlank()) parts.add(bus.uppercase())
        parts.add(speedText())
        parts.add(ipText())
        return parts.joinToString(" · ")
    }
}

/** 网卡 PXE 兼容性检测结果。 */
data class EthCompatResult(
    val ifName: String,
    val driverName: String,
    val isUsbEth: Boolean,
    val isOkForPxe: Boolean,
    val hintText: String,
)

object EthAutoDetector {

    /**
     * 黑名单：USB 网络共享模式驱动。内核在接收侧会丢弃 UDP 广播包，
     * 无法做 DHCP/PXE 服务端（收不到客户端 DISCOVER）。此类驱动明确不可用。
     */
    private val SHARED_MODE_DRIVERS = setOf(
        "cdc_ncm", "rndis_host", "cdc_ether", "cdc_eem", "rndis_wlan", "rndis", "usbnet",
    )

    /**
     * USB 网卡驱动名 → (芯片, 备注)。
     * 驱动名取自 /sys/bus/usb/drivers：这是内核里真正注册的驱动，
     * 比解析 /proc/config.gz 更直接、更快，也不依赖 IKCONFIG。
     */
    private val NIC_DRIVER_ITEMS = linkedMapOf(
        "r8152" to ("Realtek RTL8152 / 8153 / RTL8156" to "最常见的 USB 千兆 / 2.5G 网卡"),
        "ax88179_178a" to ("ASIX AX88179 / AX88179A / AX88178A" to "USB 3.0 千兆，稳定，做 PXE 首选"),
        "asix" to ("ASIX AX88172 / AX88772 / AX88178" to "USB 2.0 百兆 / 千兆，能引导，装系统偏慢"),
        "aqc111" to ("Aquantia AQC111U / AQC112U" to "2.5G / 5G，一般用不上"),
        "cdc_ether" to ("CDC-ECM（通用类）" to "扩展坞 / 共享类，不支持作 PXE 出口"),
        "cdc_ncm" to ("CDC-NCM" to "扩展坞 / 共享类，不支持作 PXE 出口"),
        "cdc_eem" to ("CDC-EEM" to "扩展坞 / 嵌入式类，不支持作 PXE 出口"),
        "rtl8150" to ("Realtek RTL8150" to "老百兆网卡"),
        "smsc95xx" to ("SMSC LAN95xx（LAN951x）" to "树莓派常见那种"),
        "lan78xx" to ("Microchip LAN78xx" to "树莓派 3B+/4B 常见那种"),
        "sr9700" to ("SR9700 / 9700" to "非常老的百兆芯"),
        "pegasus" to ("Pegasus / ADM8511" to "上古百兆芯"),
        "mcs7830" to ("Moschip MCS7830" to "上古百兆芯"),
    )

    /** 共享模式驱动集合（供 UI 判断能否选作 PXE 出口）。 */
    fun sharedModeDrivers(): Set<String> = SHARED_MODE_DRIVERS

    /** 检查指定网卡是否适合做 PXE-DHCP 服务（需 root 读取 sysfs 驱动信息）。 */
    fun checkEthCompatibility(ifName: String): EthCompatResult {
        val driver = readDriver(ifName)
        val isUsbEth = readBus(ifName) == "usb"
        val isOk: Boolean
        val hint: String
        when {
            driver.isBlank() -> {
                isOk = false
                hint = "❌ 无法读取网卡[$ifName]驱动信息（root 未授权或路径异常），无法确认 PXE 支持"
            }
            driver in SHARED_MODE_DRIVERS -> {
                isOk = false
                hint = "❌ 驱动[$driver] 属 USB 网络共享模式，内核丢弃广播包，DHCP 收不到客户端请求，PXE 不可用！"
            }
            else -> {
                isOk = true
                hint = "✅ 驱动[$driver]${if (isUsbEth) " USB" else ""}有线网卡，支持广播，可正常提供 PXE-DHCP"
            }
        }
        return EthCompatResult(ifName, driver, isUsbEth, isOk, hint)
    }

    /** 读取网卡驱动名（/sys/class/net/<if>/device/driver 的最后一节）。 */
    private fun readDriver(ifName: String): String {
        val r = Root.execViaSu("readlink /sys/class/net/$ifName/device/driver 2>/dev/null", 3000)
        if (!r.ok || r.output.isBlank()) return ""
        return r.output.trim().substringAfterLast('/')
    }

    /** 读取网卡挂载总线（usb/pci 等）。 */
    private fun readBus(ifName: String): String {
        val r = Root.execViaSu("cat /sys/class/net/$ifName/device/bus 2>/dev/null", 3000)
        if (!r.ok) return ""
        return r.output.trim()
    }

    /**
     * 扫描全部有线网卡（eth* / enx*），一次 root 命令拿齐驱动、总线、MAC、
     * 网线状态、协商速率，再合并 `ip` 里的 IPv4 与默认网关。
     * 双网卡场景下返回多张；顺序与内核编号一致（eth0, eth1 …）。
     */
    fun scanNics(): List<EthNic> {
        if (!Root.isRooted()) return emptyList()
        val script = "for d in /sys/class/net/eth* /sys/class/net/enx*; do [ -d \"\$d\" ] || continue; " +
            "n=\${d##*/}; drv=\$(readlink \$d/device/driver 2>/dev/null); drv=\${drv##*/}; " +
            "bus=\$(cat \$d/device/bus 2>/dev/null); mac=\$(cat \$d/address 2>/dev/null); " +
            "car=\$(cat \$d/carrier 2>/dev/null); spd=\$(cat \$d/speed 2>/dev/null); " +
            "echo \"NIC|\$n|\$drv|\$bus|\$mac|\$car|\$spd\"; done"
        val raw = Root.execViaSu(script, 6000).output
        if (raw.isBlank()) return emptyList()

        val addrMap = ipv4Map()
        val gwMap = gatewayMap()

        val list = mutableListOf<EthNic>()
        raw.lineSequence().forEach { line ->
            if (!line.startsWith("NIC|")) return@forEach
            val f = line.split("|")
            if (f.size < 7) return@forEach
            val name = f[1].trim().removeSuffix("@")
            if (name.isBlank() || name == "lo") return@forEach
            val speed = f[6].trim().toIntOrNull() ?: -1
            val v4 = addrMap[name]
            list.add(
                EthNic(
                    ifName = name,
                    driver = f[2].trim(),
                    bus = f[3].trim(),
                    mac = f[4].trim(),
                    carrier = f[5].trim() == "1",
                    speedMbps = speed,
                    ipAddr = v4?.first ?: "",
                    prefixLen = v4?.second ?: 24,
                    gateway = gwMap[name],
                )
            )
        }
        return list
    }

    /** ifName -> (ip, prefixLen) */
    private fun ipv4Map(): Map<String, Pair<String, Int>> {
        val out = Root.execViaSu("ip -o -4 addr show", 3000).output
        val m = mutableMapOf<String, Pair<String, Int>>()
        out.lineSequence().forEach { line ->
            val r = Regex("^\\d+:\\s+(\\S+?)\\s+inet\\s+([0-9.]+)/(\\d+)").find(line) ?: return@forEach
            val dev = r.groupValues[1].trim().removeSuffix("@")
            m[dev] = r.groupValues[2] to (r.groupValues[3].toIntOrNull() ?: 24)
        }
        return m
    }

    /** ifName -> 默认网关 */
    private fun gatewayMap(): Map<String, String> {
        val out = Root.execViaSu("ip route", 3000).output
        val m = mutableMapOf<String, String>()
        Regex("default via ([0-9.]+) dev (\\S+)").findAll(out).forEach {
            m[it.groupValues[2].trim()] = it.groupValues[1]
        }
        return m
    }

    /** 探测全部 eth 有线网卡信息（需 root）。WiFi/lo/rndis 等自动排除。 */
    fun detectWiredEth(): List<EthInfo> {
        return scanNics()
            .filter { it.ipAddr.isNotBlank() }
            .map { EthInfo(it.ifName, it.ipAddr, prefixToMask(it.prefixLen), it.prefixLen, it.gateway) }
    }

    /**
     * 列出所有 eth* 有线网卡名，不要求已配置 IP。
     */
    fun listWiredIfaces(): List<String> {
        if (!Root.isRooted()) return emptyList()
        val r = Root.execViaSu("ip -o link", 3000)
        if (!r.ok) return emptyList()
        return r.output.lineSequence()
            .mapNotNull { Regex("^\\d+:\\s+(\\S+?):").find(it)?.groupValues?.get(1) }
            .filter { it.startsWith("eth") || it.startsWith("enx") }
            .distinct()
            .toList()
    }

    fun prefixToMask(p: Int): String {
        val bits = p.coerceIn(0, 32)
        val m = if (bits == 32) 0xFFFFFFFFL else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
        return "${(m shr 24) and 255}.${(m shr 16) and 255}.${(m shr 8) and 255}.${m and 255}"
    }

    /**
     * 列出本机内核真正注册的 USB 网卡驱动（读 /sys/bus/usb/drivers）。
     * 读不到时返回 null，由调用方回退静态清单。
     */
    fun registeredUsbNicDrivers(): Set<String>? {
        val r = Root.execViaSu("ls /sys/bus/usb/drivers", 3000)
        if (!r.ok || r.output.isBlank()) return null
        val set = r.output.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toSet()
        return if (set.isEmpty()) null else set
    }

    /** 用内核已注册的驱动生成「网卡支持」文案；读不到时回退常见机型清单。 */
    fun nicSupportText(): String {
        val drivers = registeredUsbNicDrivers()
        val shared = SHARED_MODE_DRIVERS
        val sb = StringBuilder()
        if (drivers == null) {
            sb.append("未能读取本机 USB 驱动列表（/sys/bus/usb/drivers 不可用），下面按常见机型列出：")
                .append("\n\n")
            NIC_DRIVER_ITEMS.forEach { (k, v) ->
                sb.append(if (k in shared) "✗ " else "· ").append(v.first)
                if (k in shared) sb.append("（共享模式，不支持作 PXE 出口）")
                sb.append('\n')
            }
            return sb.toString()
        }
        val reg = NIC_DRIVER_ITEMS.filterKeys { it in drivers }
        val miss = NIC_DRIVER_ITEMS.filterKeys { it !in drivers }
        val okReg = reg.filterKeys { it !in shared }
        val noReg = reg.filterKeys { it in shared }
        sb.append("本机内核实测已注册 ").append(reg.size).append(" 个 USB 网卡驱动")
            .append("（读自 /sys/bus/usb/drivers）：\n\n")
        sb.append("✅ 可作 PXE 出口（").append(okReg.size).append("）：\n")
        if (okReg.isEmpty()) {
            sb.append("· 本机一个都没有，换网卡或换内核\n")
        }
        var i = 0
        okReg.entries.forEach { en ->
            i++
            sb.append("$i. ").append(en.value.first).append("　— ").append(en.value.second).append('\n')
        }
        if (noReg.isNotEmpty()) {
            sb.append("\n✗ 不支持作 PXE 出口（").append(noReg.size).append("，共享模式驱动，收不到 DHCP 广播）：\n")
            noReg.values.forEach { sb.append("· ").append(it.first).append('\n') }
        }
        if (miss.isNotEmpty()) {
            sb.append("\n❌ 本机未注册（插上不会有 eth）：\n")
            miss.values.forEach { sb.append("· ").append(it.first).append('\n') }
        }
        sb.append("\ncdc_ncm / cdc_ether / cdc_eem / rndis 是「网络共享」类驱动，插上能上网，")
            .append("但内核不把广播包交给它，做不了 PXE 服务端，所以这类网卡不能选作出口。")
            .append("\n判断是否识别：插上后到「设置 → 有线网卡」看有没有新网卡，")
            .append("或看「状态」页 eth 是否有 MAC 与 IP。")
        return sb.toString()
    }
}