package com.liteboot.app

import com.liteboot.app.server.DhcpServer
import com.liteboot.app.server.HttpFileServer
import com.liteboot.app.server.TftpServer
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * v1.6 Root Helper：由 App 通过 su + app_process 以 root 身份启动的独立服务进程。
 *
 * 背景：Android 网络栈（netd/eBPF）对「应用 UID(>=10000)」在未注册网络接口(如 USB 有线网卡)
 * 上的 UDP 入站（单播+广播）做了过滤；实测 root/shell(uid<10000) 的 socket 可正常收到广播，
 * 而 App(uid=10396) 的 socket 永远收不到 DHCP DISCOVER。因此 DHCP/TFTP/HTTP 必须由 root 进程持有。
 *
 * 本类在 app_process 中运行（root），只依赖 java.* 与工程内的纯 Java 服务类，
 * 不触碰任何 Android SDK API，可通过 `CLASSPATH=<base.apk> app_process /system/bin com.liteboot.app.RootHelper <base64配置>` 启动。
 */
object RootHelper {

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("usage: RootHelper <base64(kv)>")
            return
        }
        val kv = decodeConfig(args[0])
        val logPath = kv["logPath"] ?: "/data/local/tmp/root_helper.log"
        val readyPath = kv["readyPath"] ?: "/data/local/tmp/root_helper.ready"
        val stopPath = kv["stopPath"] ?: "/data/local/tmp/root_helper.stop"
        val tftpDir = kv["tftpDir"] ?: "/data/local/tmp/tftp"
        val log: (String) -> Unit = { writeLog(logPath, it) }
        val sessionPath = kv["sessionPath"] ?: "/data/local/tmp/pxe_clients.txt"
        val leasePath = kv["leasePath"]
        val probePath = kv["probePath"]

        File(tftpDir).mkdirs()
        File(stopPath).delete()  // 清除历史停止标记
        SessionTracker.bind(sessionPath)

        val cfg = ServerConfig(
            iface = kv["iface"] ?: "eth0",
            ip = kv["ip"] ?: "192.168.66.1",
            netmask = kv["netmask"] ?: "255.255.255.0",
            rangeStart = kv["rangeStart"] ?: "192.168.66.100",
            rangeEnd = kv["rangeEnd"] ?: "192.168.66.200",
            gateway = kv["gateway"] ?: "192.168.66.1",
            httpPort = kv["httpPort"]?.toIntOrNull() ?: 8080,
            bootMode = kv["bootMode"] ?: "bios",
            bootType = kv["bootType"] ?: "iso",
            imagePath = kv["imagePath"] ?: "",
            kernelPath = kv["kernelPath"] ?: "",
            initrdPath = kv["initrdPath"] ?: "",
            bootArgs = kv["bootArgs"] ?: "",
            scriptPath = kv["scriptPath"] ?: "",
            menuOn = (kv["menuOn"] ?: "1") != "0",
            menuTimeout = kv["menuTimeout"]?.toIntOrNull() ?: 15000,
            macWhitelist = kv["macWhitelist"] ?: "",
            dhcpMode = kv["dhcpMode"] ?: "full",
        )
        if (cfg.dhcpMode == "proxy") {
            log("模式: ProxyDHCP（不分地址，只给 PXE 客户端下发引导；IP 由局域网 DHCP 分配）")
        }

        // Linux live ISO（Ubuntu casper）：把 ISO 里的内核与 initrd 抽出来走 kernel 直启，
        // 因为 sanboot 只把 ISO 以 INT13/EFI 块设备交给固件，内核起来后读不到，casper 必然失败。
        var linux: LinuxBoot.Prepared? = null
        if (cfg.bootType == "iso" && cfg.imagePath.isNotBlank()) {
            val img = File(cfg.imagePath)
            if (img.isFile) linux = LinuxBoot.prepare(img, log)
        }

        // 预生成 iPXE 引导脚本到 TFTP 目录：iPXE 二次 DHCP 拿到 boot.ipxe 后从 TFTP 下载执行
        try {
            File(tftpDir, "boot.ipxe").writeText(buildBootScript(cfg, linux), Charsets.UTF_8)
            log(if (cfg.menuOn) "TFTP: 已生成 boot.ipxe（引导菜单，超时 ${cfg.menuTimeout}ms）"
                else "TFTP: 已生成 boot.ipxe（直接引导 ${cfg.bootType}）")
        } catch (e: Exception) {
            log("警告: 生成 boot.ipxe 失败 ${e.message}")
        }

        val pid = myPid()
        log("Root Helper 启动 (pid=$pid)")

        val bootScriptProvider = { buildBootScript(cfg, linux) }
        val dhcp = DhcpServer({ cfg }, log, leasePath)
        var useIface = cfg.iface
        var eth0Mark = resolveMark(useIface)
        if (eth0Mark == 0) {
            // 用户填的网卡名不存在（常见：USB 网卡被重命名成 eth1，或网卡没插）。
            // 若配置的 IP 实际挂在别的网卡上，自动改用它，避免 DHCP/TFTP 全部静默失败。
            val owner = ifaceOwningIp(cfg.ip)
            if (owner != null && owner != useIface) {
                val m = resolveMark(owner)
                if (m != 0) {
                    useIface = owner
                    eth0Mark = m
                    log("接口 ${cfg.iface} 不存在，自动改用 $owner（IP ${cfg.ip} 在该网卡上）")
                }
            }
        }
        if (eth0Mark != 0) {
            log("接口 $useIface netId mark=0x" + Integer.toHexString(eth0Mark))
        } else {
            log("警告: 接口 ${cfg.iface} 不存在或没有 netId mark，DHCP/TFTP 回复可能发不出去" +
                "（本机接口: ${listIfaces().joinToString(",")}）")
        }
        val tftp = TftpServer({ File(tftpDir) }, log, cfg.ip, eth0Mark)
        val http = HttpFileServer(cfg.httpPort, bootScriptProvider, log)

        // 注册 HTTP 文件（镜像/内核/脚本），校验存在性
        val regs = linkedMapOf<String, File>()
        if (cfg.imagePath.isNotBlank()) regs["image-" + basename(cfg.imagePath)] = File(cfg.imagePath)
        if (cfg.kernelPath.isNotBlank()) regs["kernel-" + basename(cfg.kernelPath)] = File(cfg.kernelPath)
        if (cfg.initrdPath.isNotBlank()) regs["initrd-" + basename(cfg.initrdPath)] = File(cfg.initrdPath)
        if (cfg.scriptPath.isNotBlank()) regs["script-" + basename(cfg.scriptPath)] = File(cfg.scriptPath)
        // Linux 直启：抽出来的内核与 initrd 单独注册，文件名固定，脚本里直接引用
        linux?.let {
            regs[it.kernelUrlName] = it.kernel
            regs[it.initrdUrlName] = it.initrd
        }
        for ((k, f) in regs) {
            if (f.exists() && f.isFile) {
                http.register(k, f)
                log("HTTP 已注册: /images/$k <- ${f.absolutePath}")
            } else {
                log("警告: 文件不存在 ${f.absolutePath}")
            }
        }

        // wimboot：Windows 安装引导器（App 已从 assets 解压到 TFTP 目录）
        val wimbootFile = File(tftpDir, "wimboot")
        if (wimbootFile.exists() && wimbootFile.length() > 1000) {
            http.register("wimboot", wimbootFile)
            log("HTTP 已注册: /images/wimboot (${wimbootFile.length()} bytes)")
        } else {
            log("提示: wimboot 缺失 ${wimbootFile.absolutePath}（Windows 安装引导不可用）")
        }

        // Windows 安装文件：wimboot 在 BIOS 下需要 iPXE 打包 cpio，
        // 因此 bootmgr / bcd / boot.sdi / boot.wim 四个文件都要提供（见脚本生成处说明）。
        val winDir = File(cfg.winDir())
        if (!winDir.isDirectory) winDir.mkdirs()
        for ((url, name) in listOf("bootmgr" to "bootmgr", "bcd" to "bcd", "boot-sdi" to "boot.sdi")) {
            val f = File(winDir, name)
            if (f.isFile && f.length() > 0) {
                http.register(url, f)
                log("HTTP 已注册: /images/$url <- ${f.absolutePath} (${f.length()} bytes)")
            } else {
                log("提示: 缺少 $name（wimboot 必需，从 ISO 复制到 ${winDir.absolutePath}）")
            }
        }
        val bootWim = File(winDir, "boot.wim")
        if (bootWim.exists() && bootWim.isFile) {
            http.register("boot-wim", bootWim)
            log("HTTP 已注册: /images/boot-wim <- ${bootWim.absolutePath} (${bootWim.length()} bytes)")
        } else {
            log("提示: Windows 安装镜像缺失 ${bootWim.absolutePath}（从 ISO 的 sources/boot.wim 复制）")
        }

        // 工具与诊断目录：每个子目录一个工具，子目录内 entry.ipxe 为执行入口。
        // HTTP 以 /tools/** 整树挂载（带防穿越），iPXE 菜单项 chain /tools/<slug>/entry.ipxe。
        val toolsDir = File(cfg.toolsDir())
        if (!toolsDir.isDirectory) toolsDir.mkdirs()
        http.mount("/tools", toolsDir)
        val toolList = scanTools(cfg)
        if (toolList.isEmpty()) {
            log("工具目录 ${toolsDir.absolutePath} 为空（放入 <子目录>/entry.ipxe 即出现在菜单）")
        } else {
            log("工具目录 ${toolsDir.absolutePath}：发现 ${toolList.size} 个工具项 " +
                toolList.joinToString(",") { it.first })
        }

        // 启动前探测本网段是否已有别的 DHCP 服务器：有就写字给 App 提示，不阻断（用户可能就是要接管）
        try {
            val other = probeDhcp(cfg, log)
            if (probePath != null) {
                try {
                    File(probePath).writeText(if (other != null) "conflict|$other" else "ok", Charsets.UTF_8)
                } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            log("DHCP 冲突探测异常: ${e.message}")
        }

        // 关掉 USB 自动挂起：长传输期间网卡被 autosuspend 会导致客户端超时
        val autoSuspendBackup = disableUsbAutosuspend(log)

        dhcp.start()
        tftp.start()
        http.start()
        File(readyPath).writeText("OK $pid")

        log("PXE 服务（root 进程）运行中：接口=$useIface IP=${cfg.ip} HTTP=${cfg.httpPort} 引导=${cfg.bootFile()}")
        log("等待 DHCP 广播…")

        // 主循环：监控 stop 文件（App 停止服务时写入）；
        // 同时看门狗盯着 App 主进程，App 被划掉/强停后自己收摊，不留没主的 DHCP/TFTP。
        var ticks = 0
        var missCount = 0
        while (true) {
            Thread.sleep(1500)
            if (File(stopPath).exists()) break
            if (++ticks % 4 == 0) {
                if (appProcessAlive()) {
                    missCount = 0
                } else if (++missCount >= 2) {
                    log("App 进程已不存在，自动退出服务")
                    break
                }
            }
        }

        log("收到停止信号，正在退出")
        http.stop()
        tftp.stop()
        dhcp.stop()
        restoreUsbAutosuspend(autoSuspendBackup, log)
        SessionTracker.unbind()
        File(readyPath).delete()
        log("Root Helper 已退出")
    }

    /**
     * 启动前探测：在 68 端口发一个 DHCPDISCOVER，看有没有别的服务器回 OFFER。
     * 有的话把它的 IP 带回去，让 App 提示「这个网段已经有 DHCP，继续会冲突」。
     * 用子网广播地址发送，天然走目标网卡的直连路由，不用改路由表。
     */
    private fun probeDhcp(cfg: ServerConfig, log: (String) -> Unit): String? {
        val bcast = subnetBroadcast(cfg.ip, cfg.netmask) ?: "255.255.255.255"
        var sock: java.net.DatagramSocket? = null
        return try {
            val pkt = buildDiscover()
            sock = java.net.DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(java.net.InetSocketAddress(68))
            }
            sock.soTimeout = 800
            val target = java.net.InetAddress.getByName(bcast)
            var server: String? = null
            for (tryIdx in 1..2) {
                if (server != null) break
                sock.send(java.net.DatagramPacket(pkt, pkt.size, target, 67))
                val deadline = System.currentTimeMillis() + 1600
                while (server == null && System.currentTimeMillis() < deadline) {
                    val buf = ByteArray(1500)
                    val p = java.net.DatagramPacket(buf, buf.size)
                    try { sock.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                    if (p.length < 240) continue
                    if ((buf[0].toInt() and 0xFF) != 2) continue
                    var i = 240
                    while (i < p.length) {
                        val code = buf[i].toInt() and 0xFF
                        if (code == 255) break
                        if (code == 0) { i++; continue }
                        if (i + 1 >= p.length) break
                        val len = buf[i + 1].toInt() and 0xFF
                        if (code == 54 && len >= 4 && i + 5 < p.length) {
                            server = "${buf[i + 2].toInt() and 0xFF}.${buf[i + 3].toInt() and 0xFF}." +
                                "${buf[i + 4].toInt() and 0xFF}.${buf[i + 5].toInt() and 0xFF}"
                        }
                        i += 2 + len
                    }
                }
            }
            if (server != null) log("⚠ 本网段已有 DHCP 服务器 $server（广播 $bcast），继续服务可能与之冲突")
            else log("DHCP 冲突探测：$bcast 上没有其它 DHCP 服务器回应，可以安全接管")
            server
        } catch (e: Exception) {
            log("DHCP 冲突探测失败（不影响启动）: ${e.message}")
            null
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    /** 构造一个最小可用的 DHCPDISCOVER（广播位，客户端 MAC 用本地管理地址段随机值）。 */
    private fun buildDiscover(): ByteArray {
        val p = ByteArray(300)
        p[0] = 1                    // BOOTREQUEST
        p[1] = 1                    // Ethernet
        p[2] = 6                    // hlen
        val xid = java.util.Random().nextInt()
        p[4] = (xid ushr 24).toByte(); p[5] = (xid ushr 16).toByte()
        p[6] = (xid ushr 8).toByte(); p[7] = xid.toByte()
        p[10] = 0x80.toByte()       // 广播标志
        val rnd = java.util.Random()
        for (k in 0..5) p[28 + k] = rnd.nextInt(256).toByte()
        p[28] = (p[28].toInt() and 0xFC or 0x02).toByte()  // 本地管理单播 MAC
        p[236] = 99; p[237] = (130).toByte(); p[238] = 83; p[239] = 99
        var i = 240
        p[i++] = 53; p[i++] = 1; p[i++] = 1              // DISCOVER
        p[i++] = 55; p[i++] = 3; p[i++] = 1; p[i++] = 3; p[i++] = 6
        p[i++] = 12; p[i++] = 14
        "liteboot-probe".toByteArray(Charsets.US_ASCII).copyInto(p, i); i += 14
        p[i] = 255.toByte()
        return p
    }

    /** 由 IP + 掩码算子网广播地址。 */
    private fun subnetBroadcast(ip: String, mask: String): String? {
        fun toInt(s: String): Int? {
            val parts = s.trim().split('.')
            if (parts.size != 4) return null
            var v = 0
            for (p in parts) {
                val b = p.toIntOrNull() ?: return null
                if (b !in 0..255) return null
                v = (v shl 8) or b
            }
            return v
        }
        val a = toInt(ip) ?: return null
        val m = toInt(mask) ?: return null
        val b = (a and m) or (m.inv())
        return "${(b ushr 24) and 0xFF}.${(b ushr 16) and 0xFF}.${(b ushr 8) and 0xFF}.${b and 0xFF}"
    }

    /** 服务期间关掉 USB autosuspend，返回 (文件, 原值) 以便停止时还原。 */
    private fun disableUsbAutosuspend(log: (String) -> Unit): List<Pair<File, String>> {
        val backup = ArrayList<Pair<File, String>>()
        try {
            val devs = File("/sys/bus/usb/devices").listFiles() ?: return backup
            for (d in devs) {
                val f = File(d, "power/autosuspend")
                if (!f.isFile) continue
                try {
                    val old = f.readText().trim()
                    if (old != "-1") {
                        f.writeText("-1")
                        backup.add(f to old)
                    }
                } catch (_: Exception) {}
            }
            if (backup.isNotEmpty()) log("已关闭 ${backup.size} 个 USB 设备的自动挂起（防止长传输中超时）")
        } catch (e: Exception) {
            log("关闭 USB 自动挂起失败: ${e.message}")
        }
        return backup
    }

    private fun restoreUsbAutosuspend(backup: List<Pair<File, String>>, log: (String) -> Unit) {
        if (backup.isEmpty()) return
        var n = 0
        for ((f, old) in backup) {
            try { f.writeText(old); n++ } catch (_: Exception) {}
        }
        log("已还原 $n 个 USB 设备的自动挂起设置")
    }

    private fun myPid(): Int = try {
        File("/proc/self").name.toInt()
    } catch (e: Exception) { -1 }

    /**
     * App 主进程是否还活着（cmdline 恰好是包名）。
     * helper 自己跑 app_process，cmdline 是 com.liteboot.app.RootHelper，不会被自己匹配上。
     * 读不到 /proc 时返回 true，宁可多跑一会儿也不要误杀。
     */
    private fun appProcessAlive(): Boolean {
        return try {
            val procs = File("/proc").listFiles() ?: return true
            var alive = false
            for (p in procs) {
                if (p.name.isEmpty() || !p.name[0].isDigit()) continue
                val cmd = try {
                    File(p, "cmdline").readText().trim('\u0000', '\n')
                } catch (_: Exception) {
                    continue
                }
                if (cmd == "com.liteboot.app") {
                    alive = true
                    break
                }
            }
            alive
        } catch (_: Exception) {
            true
        }
    }

    private fun decodeConfig(b64: String): Map<String, String> {
        val raw = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
        val m = HashMap<String, String>()
        for (line in raw.split("\n")) {
            val i = line.indexOf('=')
            if (i > 0) m[line.substring(0, i)] = line.substring(i + 1)
        }
        return m
    }

    private fun writeLog(path: String, msg: String) {
        try {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            File(path).appendText("[$ts] $msg\n", Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    private fun basename(p: String): String = p.substringAfterLast('/').substringAfterLast('\\')

    /**
     * 解析指定接口在 Android 策略路由中的 netId mark（fwmark）。
     * 例：`16000: from all fwmark 0x1008a/0x1ffff iif lo lookup eth0` → 0x1008a。
     * TFTP/DHCP 的单播数据必须打上该 mark 才会走对应接口（Android eBPF 策略路由），
     * 否则 fwmark=0 查 local_network 表（不含未注册的有线接口）导致包走 wlan0。
     */
    private fun resolveMark(iface: String): Int {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", "ip rule"))
            val out = p.inputStream.bufferedReader().readText()
            val re = Regex("fwmark\\s+0x([0-9a-fA-F]+)/[^\\s]+\\s+iif\\s+lo\\s+lookup\\s+" + iface)
            re.find(out)?.groupValues?.get(1)?.toInt(16) ?: 0
        } catch (e: Exception) {
            0
        }
    }

    /** 找出持有指定 IPv4 的网卡名（用于配置里的网卡名写错时自动纠正）。 */
    private fun ifaceOwningIp(ip: String): String? = try {
        NetworkInterface.getNetworkInterfaces()?.toList()
            ?.filter { it.isUp && !it.isLoopback }
            ?.firstOrNull { nif ->
                nif.inetAddresses.toList().any { it is Inet4Address && it.hostAddress == ip }
            }?.name
    } catch (_: Exception) {
        null
    }

    private fun listIfaces(): List<String> = try {
        File("/sys/class/net").list()?.filter { it != "lo" }?.sorted() ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    /** 生成 iPXE 引导脚本：菜单模式走 buildMenuScript，否则直接引导配置目标。 */
    private fun buildBootScript(cfg: ServerConfig, linux: LinuxBoot.Prepared? = null): String =
        if (cfg.menuOn) buildMenuScript(cfg, linux) else buildDirectScript(cfg, linux)

    /**
     * 引导菜单（参考 netboot.xyz 的「一次引导、现场选」）。
     *
     * 设计要点：
     * - 只有文件真实存在的条目才渲染成可选项，缺失项用 `item --gap` 标注原因，避免选了才发现没有；
     * - `choose --default <首项> --timeout <ms>`：无人值守时超时自动引导默认项；
     * - 固定提供 iPXE Shell：链路出问题时可直接敲 dhcp / ifstat / ping 定位，不必改固件重编；
     * - 标签全部使用 ASCII：iPXE 的 BIOS/EFI 控制台没有中文字库，中文会显示为乱码。
     */
    private fun buildMenuScript(cfg: ServerConfig, linux: LinuxBoot.Prepared? = null): String {
        val base = "http://${cfg.ip}:${cfg.httpPort}"
        val hasWin = winPayloadReady(cfg)
        val isoFile = cfg.imagePath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val kernelFile = cfg.kernelPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val initrdFile = cfg.initrdPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val scriptFile = cfg.scriptPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
        val tools = scanTools(cfg)
        val tmo = cfg.menuTimeout.coerceIn(3000, 600000)

        val sb = StringBuilder()
        sb.append("#!ipxe\n")
        sb.append("# LiteBoot boot menu (auto generated; labels are ASCII only:\n")
        sb.append("# the iPXE BIOS/EFI console has no CJK font, Chinese shows as garbage)\n")
        sb.append("set base $base\nset tmo $tmo\n")
        sb.append(":start\n")
        sb.append("menu LiteBoot Boot Menu\n")

        var def = ""
        sb.append("item --gap --      --- Install ---\n")
        if (isoFile != null && linux != null) {
            // Linux live ISO 首选内核直启：同一份 ISO 交给 sanboot 只能走到内核加载完，
            // 之后 casper 找不到 live 介质，必然失败。
            sb.append("item lin     Linux Netboot: ${labelOf(isoFile.name)}\n")
            def = "lin"
        }
        if (hasWin) {
            sb.append("item win     Windows Setup (wimboot)\n")
            if (def.isEmpty()) def = "win"
        } else {
            sb.append("item --gap --      Windows Setup [need boot.wim/BCD/boot.sdi]\n")
        }
        if (isoFile != null) {
            // 同一份镜像文件按扩展名区分说法：.iso 当光盘挂，其余（img/raw/vhd…）当硬盘挂。
            val disk = !isIsoName(isoFile.name)
            val kind = if (disk) "Boot Disk Image" else "Boot ISO (sanboot)"
            sb.append("item iso     $kind: ${labelOf(isoFile.name)}\n")
            if (def.isEmpty()) def = "iso"
        } else {
            sb.append("item --gap --      Boot ISO / Disk Image [no image file]\n")
        }
        if (kernelFile != null) {
            sb.append("item krn     Boot Kernel: ${labelOf(kernelFile.name)}\n")
            if (def.isEmpty()) def = "krn"
        }
        if (scriptFile != null) {
            sb.append("item scr     Custom iPXE: ${labelOf(scriptFile.name)}\n")
            if (def.isEmpty()) def = "scr"
        }
        sb.append("item --gap --      --- Diagnostics ---\n")
        sb.append("item tools   Tools & Diagnostics (${tools.size})\n")
        sb.append("item shell   iPXE Shell\n")
        sb.append("item --gap --      --- Power ---\n")
        sb.append("item reboot  Reboot PC\n")
        sb.append("item poweroff  Power Off\n")
        sb.append("item exit    Exit to Local Disk\n")
        // 默认项：优先第一个可用引导目标；没有任何引导文件时落到工具菜单，工具也空则直接进 Shell
        if (def.isEmpty()) def = if (tools.isNotEmpty()) "tools" else "shell"
        sb.append("item --gap --      Auto boot '").append(def).append("' in \${tmo} ms\n")
        sb.append("choose --default ").append(def).append(" --timeout \${tmo} target || goto shell\n")
        sb.append("goto \${target}\n\n")

        // ---- Windows 安装（wimboot）----
        if (hasWin) {
            sb.append(":win\n")
            sb.append("echo Loading Windows PE via wimboot ...\n")
            // wimboot 在 BIOS 下只接受 iPXE 打包好的 cpio（源码里固定走 cpio_extract），
            // 所以必须把 bootmgr / bcd / boot.sdi 和 boot.wim 一起作为 initrd 传过去，
            // 只给一个 boot.wim 会退化到 cpio 解析并报 "Bad CPIO magic"。
            // 这套写法与 netboot.xyz 的 Windows 菜单一致；imgfree 用来清掉 PXE 加载的默认镜像。
            sb.append("imgfree\n")
            sb.append("kernel \${base}/images/wimboot\n")
            sb.append("initrd -n bootmgr  \${base}/images/bootmgr  bootmgr\n")
            sb.append("initrd -n bcd      \${base}/images/bcd      bcd\n")
            sb.append("initrd -n boot.sdi \${base}/images/boot-sdi boot.sdi\n")
            sb.append("initrd -n boot.wim \${base}/images/boot-wim boot.wim\n")
            sb.append("boot || goto failed\n\n")
        }

        // ---- Linux live ISO（内核 + initrd 直启，ISO 由 casper 自己走 HTTP 拉）----
        if (isoFile != null && linux != null) {
            sb.append(":lin\n")
            sb.append("echo Loading Linux kernel: ${labelOf(isoFile.name)} ...\n")
            sb.append("kernel \${base}/images/${linux.kernelUrlName} ${linux.kernelTrailer} ")
                .append(linux.casperArgs(base, "image-${isoFile.name}", cfg.bootArgs)).append("\n")
            sb.append("initrd \${base}/images/${linux.initrdUrlName}\n")
            sb.append("boot || goto failed\n\n")
        }

        // ---- ISO / 虚拟磁盘（sanboot；iPXE 用 HTTP 块设备直接把远端文件当本地盘）----
        if (isoFile != null) {
            val disk = !isIsoName(isoFile.name)
            sb.append(":iso\n")
            sb.append("echo Booting ${if (disk) "disk image" else "ISO"}: ${labelOf(isoFile.name)} ...\n")
            sb.append(sanbootCmd(cfg, "\${base}/images/image-${isoFile.name}")).append(" || goto failed\n\n")
        }

        // ---- 内核（Linux kernel + initrd）----
        if (kernelFile != null) {
            sb.append(":krn\n")
            sb.append("echo Booting kernel: ${labelOf(kernelFile.name)} ...\n")
            sb.append("kernel \${base}/images/kernel-${kernelFile.name} ${cfg.bootArgs}\n")
            if (initrdFile != null) sb.append("initrd \${base}/images/initrd-${initrdFile.name}\n")
            sb.append("boot || goto failed\n\n")
        }

        // ---- 自定义 iPXE 脚本 ----
        if (scriptFile != null) {
            sb.append(":scr\n")
            sb.append("echo Chaining custom script: ${labelOf(scriptFile.name)} ...\n")
            sb.append("chain \${base}/images/script-${scriptFile.name} || goto failed\n\n")
        }

        // ---- 工具与诊断 ----
        sb.append(":tools\n")
        if (tools.isEmpty()) {
            sb.append("echo No tools installed.\n")
            sb.append("echo Put <name>/entry.ipxe under ${cfg.toolsDir()}\n")
            sb.append("sleep 4\n")
            sb.append("goto start\n\n")
        } else {
            sb.append("menu Tools & Diagnostics\n")
            sb.append("item --gap --      --- Tools ---\n")
            tools.forEachIndexed { i, t ->
                sb.append("item t$i      ${t.second}\n")
            }
            sb.append("item --gap --      ---\n")
            sb.append("item back    Back to main menu\n")
            sb.append("choose --default back --timeout 60000 t || goto back\n")
            sb.append("goto \${t}\n\n")
            tools.forEachIndexed { i, t ->
                sb.append(":t$i\n")
                sb.append("chain \${base}/tools/${t.first}/entry.ipxe || goto failed\n\n")
            }
            sb.append(":back\n")
            sb.append("goto start\n\n")
        }

        // ---- iPXE Shell / 电源 ----
        sb.append(":shell\n")
        sb.append("echo Type 'exit' to return to menu, 'reboot' to restart.\n")
        sb.append("shell\n")
        sb.append("goto start\n\n")
        sb.append(":reboot\n")
        sb.append("reboot\n\n")
        sb.append(":poweroff\n")
        sb.append("poweroff\n\n")
        sb.append(":exit\n")
        sb.append("exit\n\n")
        sb.append(":failed\n")
        sb.append("echo Boot failed. Returning to menu in 5s ...\n")
        sb.append("sleep 5\n")
        sb.append("goto start\n")
        return sb.toString()
    }

    /**
     * 四件套是否可用作当前镜像的 wimboot 载荷。
     *
     * 除了四个文件都在，还要看这套文件是给哪份镜像备的（winboot/source.txt）：
     * 换镜像后若还留着上一个 PE 的 boot.wim，走 wimboot 会把机器引导成上一个 PE，
     * 这种情况必须回落到 sanboot。
     */
    private fun winPayloadReady(cfg: ServerConfig): Boolean {
        val winDir = File(cfg.winDir())
        if (!cfg.winFiles().all { File(winDir, it).isFile }) return false
        val stamp = WinPayload.preparedFrom(winDir) ?: return true   // 没有标记：用户手工放的，按可用处理
        val image = cfg.imagePath.takeIf { it.isNotBlank() }?.let { basename(it) } ?: return false
        return stamp.equals(image, true)
    }

    /** 非菜单模式：直接引导配置里的单一目标（v2.5 行为）。 */
    private fun buildDirectScript(cfg: ServerConfig, linux: LinuxBoot.Prepared? = null): String {
        val base = "http://${cfg.ip}:${cfg.httpPort}"
        val sb = StringBuilder("#!ipxe\nset base $base\n")
        when (cfg.bootType) {
            "iso" -> {
                val isoName = basename(cfg.imagePath)
                if (linux != null) {
                    // Linux live ISO：内核 + initrd 由 iPXE 直接下发，ISO 交给 casper 用 url= 自己拉。
                    // sanboot 对这类盘只能到「内核加载完」，之后必定找不到 live 介质。
                    sb.append("echo Booting Linux live ISO: $isoName ...\n")
                    sb.append("kernel \${base}/images/${linux.kernelUrlName} ${linux.kernelTrailer} ")
                        .append(linux.casperArgs(base, "image-$isoName", cfg.bootArgs)).append("\n")
                    sb.append("initrd \${base}/images/${linux.initrdUrlName}\n")
                    sb.append("boot\n")
                    return sb.toString()
                }
                val hasWin = winPayloadReady(cfg)
                if (hasWin) {
                    // Windows 安装盘必须走 wimboot：挂载 ISO（sanboot）无法启动 WinPE。
                    // wimboot 在 BIOS 下需要 cpio，四个 initrd 缺一不可。
                    sb.append("echo Booting WinPE via wimboot\n")
                    sb.append("imgfree\n")
                    sb.append("kernel \${base}/images/wimboot\n")
                    sb.append("initrd -n bootmgr  \${base}/images/bootmgr  bootmgr\n")
                    sb.append("initrd -n bcd      \${base}/images/bcd      bcd\n")
                    sb.append("initrd -n boot.sdi \${base}/images/boot-sdi boot.sdi\n")
                    sb.append("initrd -n boot.wim \${base}/images/boot-wim boot.wim\n")
                    sb.append("boot\n")
                } else {
                    val img = basename(cfg.imagePath)
                    val disk = !isIsoName(img)
                    sb.append("echo Booting ${if (disk) "disk image" else "ISO"}: $img\n")
                    sb.append(sanbootCmd(cfg, "\${base}/images/image-$img")).append("\n")
                }
            }
            // 虚拟磁盘（img / raw / 定长 vhd）：不做 wimboot 判定，一律按磁盘 sanboot
            "img" -> {
                val img = basename(cfg.imagePath)
                sb.append("echo Booting disk image: $img\n")
                sb.append(sanbootCmd(cfg, "\${base}/images/image-$img")).append("\n")
            }
            "kernel" -> {
                val kernel = basename(cfg.kernelPath)
                sb.append("echo Booting kernel: $kernel\n")
                sb.append("kernel \${base}/images/kernel-$kernel ${cfg.bootArgs}\n")
                if (cfg.initrdPath.isNotBlank()) {
                    sb.append("initrd \${base}/images/initrd-${basename(cfg.initrdPath)}\n")
                }
                sb.append("boot\n")
            }
            "ipxe" -> {
                val script = basename(cfg.scriptPath)
                sb.append("echo Chaining user script: $script\n")
                sb.append("chain \${base}/images/script-$script\n")
            }
            else -> sb.append("echo No valid boot type configured\n")
        }
        return sb.toString()
    }

    /** 只有 .iso 按光盘挂，img/raw/vhd 等一律按硬盘挂。 */
    private fun isIsoName(name: String): Boolean = name.endsWith(".iso", true)

    /**
     * sanboot 命令：用 iPXE 的 HTTP 块设备（httpblock）把远端文件当成一块本地盘。
     * BIOS 下必须给 --drive 0x80 才能接管 C: 并让固件从盘上引导；
     * EFI 下由 iPXE 注册 EFI block device，写 --drive 反而可能报「没有这块盘」。
     */
    private fun sanbootCmd(cfg: ServerConfig, url: String): String =
        if (cfg.bootMode == "uefi") "sanboot --no-describe $url"
        else "sanboot --no-describe --drive 0x80 $url"

    /**
     * 扫描工具目录：返回 (目录名, 菜单标签)。
     * 只接受 [A-Za-z0-9._-] 的目录名（直接拼进 URL，避免转义问题）；
     * 标签默认取目录名，存在 label.txt 时取文件内容（仍需 ASCII，否则控制台乱码）。
     */
    private fun scanTools(cfg: ServerConfig): List<Pair<String, String>> {
        val dir = File(cfg.toolsDir())
        if (!dir.isDirectory) return emptyList()
        val okName = Regex("^[A-Za-z0-9._-]{1,40}$")
        val out = ArrayList<Pair<String, String>>()
        val subs = dir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name.lowercase() } ?: emptyList()
        for (sub in subs) {
            if (!okName.matches(sub.name)) continue
            if (!File(sub, "entry.ipxe").isFile) continue
            val labelFile = File(sub, "label.txt")
            val raw = if (labelFile.isFile) labelFile.readText(Charsets.UTF_8).trim() else sub.name
            out.add(sub.name to labelOf(if (raw.isEmpty()) sub.name else raw))
            if (out.size >= 20) break
        }
        return out
    }

    /** 把任意文本压成单行安全标签（去换行、防止 ${...} 被展开）。 */
    private fun labelOf(s: String): String = s
        .replace("\r", " ").replace("\n", " ").replace("\t", " ")
        .replace("\${", "$ {")
        .trim()
        .take(60)
}
