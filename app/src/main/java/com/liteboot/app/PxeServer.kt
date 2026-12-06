package com.liteboot.app

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64

/**
 * v1.6 PXE 服务编排（Root Helper 模式）：
 * 1) root 配置有线网卡 IP
 * 2) 将内置 iPXE 引导文件复制到 TFTP 目录（App 预部署，root 进程读取）
 * 3) 通过 su + app_process 启动独立 root 进程（RootHelper）承载 DHCP/TFTP/HTTP
 *    —— 绕开 Android 网络栈对应用 UID 的入站 UDP 广播过滤
 * 4) 轮询 root 进程日志，同步到 UI 日志
 */
class PxeServer(private val appContext: Context) {

    @Volatile
    var running: Boolean = false
        private set

    private var logTailThread: Thread? = null
    private var logOffset = 0L

    private fun helperLogPath() = File(appContext.filesDir, "root_helper.log")
    private fun helperReadyPath() = File(appContext.filesDir, "root_helper.ready")
    private fun helperStopPath() = File(appContext.filesDir, "root_helper.stop")

    fun tftpDir(): File = File(appContext.filesDir, "tftp")

    fun imagesDir(): File = File(appContext.filesDir, "images").apply { mkdirs() }

    private fun log(msg: String) = LogStore.log(msg)

    /** 启动全部服务。返回错误信息，空串表示成功。 */
    fun start(cfg: ServerConfig): String {
        if (running) return "服务已在运行"
        if (!Root.isRooted()) {
            log("检测到未授予 root 权限")
            return "需要 root 权限（Magisk/KernelSU）。请先在 Root 管理器授权。"
        }
        // 1) 配置网卡
        log("开始配置接口 ${cfg.iface}")
        val netRes = NetConfig.configure(cfg)
        netRes.messages.forEach { log(it) }
        if (cfg.dhcpMode == "proxy" && cfg.ip.startsWith("192.168.66.")) {
            log("提示: ProxyDHCP 模式下本机 IP 要与局域网路由器同网段（当前 ${cfg.ip} 像独立组网地址），" +
                "否则客户端拿到了 IP 也找不到这台引导服务器。")
        }

        // 2) 准备 TFTP 目录，复制内置 iPXE（root 进程直接读该目录）
        try {
            prepareTftp(cfg)
        } catch (e: Exception) {
            log("准备 TFTP 目录失败: ${e.message}")
            return "内置引导文件准备失败: ${e.message}"
        }
        // 工具目录由 App(uid) 创建，保证属主可写，用户可用文件管理器往里放脚本
        try {
            val tools = File(cfg.toolsDir())
            if (!tools.isDirectory) {
                tools.mkdirs()
                log("已创建工具目录 ${tools.absolutePath}（放入 <子目录>/entry.ipxe 即出现在菜单）")
            }
        } catch (e: Exception) {
            log("提示: 创建工具目录失败 ${e.message}")
        }

        // 3) 清理可能残留的旧 root 进程与状态文件
        Root.stopHelper(helperStopPath().absolutePath)
        Thread.sleep(400)
        helperReadyPath().delete()
        helperLogPath().delete()
        helperStopPath().delete()
        File(appContext.filesDir, "clients.txt").delete()
        File(appContext.filesDir, "dhcp_probe.txt").delete()

        // 4) 构造配置（KV + Base64，避免命令行引号问题）并启动 root helper
        val kv = buildConfigKv(cfg)
        val b64 = Base64.getEncoder().encodeToString(kv.toByteArray(Charsets.UTF_8))
        val apkPath = appContext.packageCodePath
        log("通过 su 启动 root 服务进程 (app_process)...")
        val res = Root.startHelper(
            apkPath, b64,
            helperLogPath().absolutePath,
            helperReadyPath().absolutePath,
            helperStopPath().absolutePath,
        )
        if (!res.ok) {
            log("启动 root 服务失败: ${res.output}")
            return "启动 root 服务失败: ${res.output}"
        }

        // 5) 等待 root 进程就绪（最长 15s）
        var waited = 0L
        while (waited < 15000 && !helperReadyPath().exists()) {
            Thread.sleep(400)
            waited += 400
        }
        if (!helperReadyPath().exists()) {
            val tail = if (helperLogPath().exists()) helperLogPath().readText().takeLast(800) else "无日志"
            log("root 服务未就绪：$tail")
            return "root 服务启动失败，请查看日志"
        }

        running = true
        AppState.running = true
        startLogTail()
        log("PXE 服务启动完成（root 模式）：接口=${cfg.iface} IP=${cfg.ip} HTTP端口=${cfg.httpPort} " +
            "DHCP=${if (cfg.dhcpMode == "proxy") "ProxyDHCP（只下发引导）" else "完整 DHCP（自己分地址）"} 引导=${cfg.bootFile()}")
        return ""
    }

    fun stop() {
        if (!running) return
        log("正在停止 PXE 服务…")
        running = false
        AppState.running = false
        Root.stopHelper(helperStopPath().absolutePath)
        logTailThread?.interrupt()
        logTailThread = null
        log("PXE 服务已停止（root 服务已退出）")
    }

    /** 轮询 root 进程日志文件，增量同步到 UI。 */
    private fun startLogTail() {
        logOffset = 0
        logTailThread = Thread({
            val f = helperLogPath()
            while (running) {
                try {
                    if (f.exists()) {
                        val len = f.length()
                        if (len > logOffset) {
                            val raf = RandomAccessFile(f, "r")
                            raf.seek(logOffset)
                            val size = (len - logOffset).toInt().coerceAtMost(65536)
                            val buf = ByteArray(size)
                            raf.readFully(buf)
                            logOffset = raf.filePointer
                            raf.close()
                            val text = String(buf, Charsets.UTF_8)
                            val lastNl = text.lastIndexOf('\n')
                            // 丢弃可能的半行
                            val complete = if (lastNl >= 0) text.substring(0, lastNl) else return@Thread
                            complete.split("\n").filter { it.isNotBlank() }.forEach { LogStore.log(it) }
                            if (lastNl >= 0 && lastNl < text.length - 1) {
                                logOffset -= (text.length - 1 - lastNl).toLong()
                            }
                        }
                    }
                } catch (_: Exception) {
                    // 文件可能正被写入，下轮重试
                }
                Thread.sleep(1000)
            }
        }, "pxe-helper-log-tail").apply {
            isDaemon = true
            start()
        }
    }

    /** 序列化配置为 KV 行（供 root helper 解析）。 */
    private fun buildConfigKv(c: ServerConfig): String {
        return listOf(
            "iface=${c.iface}",
            "ip=${c.ip}",
            "netmask=${c.netmask}",
            "rangeStart=${c.rangeStart}",
            "rangeEnd=${c.rangeEnd}",
            "gateway=${c.gateway}",
            "httpPort=${c.httpPort}",
            "bootMode=${c.bootMode}",
            "bootType=${c.bootType}",
            "imagePath=${c.imagePath}",
            "kernelPath=${c.kernelPath}",
            "initrdPath=${c.initrdPath}",
            "bootArgs=${c.bootArgs}",
            "scriptPath=${c.scriptPath}",
            "menuOn=${if (c.menuOn) "1" else "0"}",
            "menuTimeout=${c.menuTimeout}",
            "macWhitelist=${c.macWhitelist}",
            "dhcpMode=${c.dhcpMode}",
            "sessionPath=${File(appContext.filesDir, "clients.txt").absolutePath}",
            "leasePath=${File(appContext.filesDir, "leases.txt").absolutePath}",
            "probePath=${File(appContext.filesDir, "dhcp_probe.txt").absolutePath}",
            "tftpDir=${tftpDir().absolutePath}",
            "logPath=${helperLogPath().absolutePath}",
            "readyPath=${helperReadyPath().absolutePath}",
            "stopPath=${helperStopPath().absolutePath}",
        ).joinToString("\n")
    }

    private fun prepareTftp(cfg: ServerConfig) {
        val dir = tftpDir().apply { mkdirs() }
        // ipxe.pxe：BIOS 全驱动版（替代 undionly.kpxe，后者在 VMware e1000 下网络栈失效）
        // wimboot：Windows 安装引导器（HTTP 下发，helper 侧注册）
        for (asset in listOf("ipxe/ipxe.pxe", "ipxe/undionly.kpxe", "ipxe/ipxe.efi", "ipxe/wimboot")) {
            val target = File(dir, asset.substringAfter('/'))
            // wimboot 体积小但每次构建可能更新，强制覆盖；其余保留已部署的大文件
            if (target.exists() && target.length() > 1000 && target.name != "wimboot") continue
            appContext.assets.open(asset).use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            }
            log("已部署引导文件 ${target.name} (${target.length()} bytes)")
        }
    }
}
