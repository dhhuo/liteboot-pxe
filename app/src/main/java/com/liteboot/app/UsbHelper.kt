package com.liteboot.app

import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * USB 模式（U 盘 / 只读光驱）的 root 进程入口。
 *
 * 与 RootHelper 同款启动方式：
 *   CLASSPATH=<base.apk> app_process /system/bin com.liteboot.app.UsbHelper <base64(kv)>
 *
 * 生命周期：挂载镜像 → 常驻（电脑侧随便读写）→ 收到 stop 文件后摘掉 mass_storage 并恢复
 * Android 原 gadget 绑定。configfs 操作需要 root，因此不能放在 App 进程里做。
 */
object UsbHelper {

    @JvmStatic
    fun main(args: Array<String>) {
        // app_process 里 main 返回后进程不一定会退出（ART 还会挂着一些线程）。
        // 进程不走，App 侧 isUsbHelperAlive 就一直为真，下一次「启用」会被挡成「已在运行」。
        // 所以无论正常结束还是出错返回，都在这里强制收尾。
        try {
            run(args)
        } finally {
            Runtime.getRuntime().halt(0)
        }
    }

    private fun run(args: Array<String>) {
        if (args.isEmpty()) {
            println("usage: UsbHelper <base64(kv)>")
            return
        }
        val kv = decode(args[0])
        val image = kv["imagePath"] ?: ""
        val cdrom = (kv["cdrom"] ?: "1") != "0"
        val logPath = kv["logPath"] ?: "/data/local/tmp/usb_helper.log"
        val statusPath = kv["statusPath"] ?: "/data/local/tmp/usb_status"
        val stopPath = kv["stopPath"] ?: "/data/local/tmp/usb_helper.stop"
        val statePath = kv["statePath"] ?: "/data/local/tmp/usb_state"

        val log: (String) -> Unit = { writeLog(logPath, it) }
        File(stopPath).delete()

        fun status(state: String, extra: String = "") {
            try {
                File(statusPath).writeText(
                    "state=$state\nimage=$image\nmode=${if (cdrom) "cdrom" else "disk"}\n$extra"
                )
            } catch (_: Exception) {
            }
        }

        val gadget = UsbGadget(stateFile = File(statePath))
        log("UsbHelper 启动 (pid=${myPid()}，镜像=$image，模式=${if (cdrom) "只读光驱" else "只读磁盘"}，与 adb 共存)")

        val cap = gadget.probe()
        if (cap.isNotEmpty()) {
            log("USB 能力探测失败：$cap")
            log("诊断：${gadget.diagnose()}")
            status("error", "error=$cap")
            return
        }
        log("USB 能力探测通过，控制器=${gadget.udcControllers().joinToString(",")}")

        try {
            gadget.attach(File(image), cdrom, log)
        } catch (e: Exception) {
            val msg = (e as? UsbGadget.UsbException)?.code ?: e.javaClass.simpleName
            log("挂载失败：$msg ${e.message}")
            status("error", "error=$msg")
            return
        }

        status("attached")
        log("U盘模式已启用，插到电脑后即可在 BIOS/UEFI 启动菜单里选择它")

        // 状态轮询必须放在独立线程：主机在大量读盘时，读 configfs 属性偶尔会长时间阻塞。
        // 以前轮询和「等 stop 文件」在同一个循环里，一卡住就再也看不到 stop，
        // 表现就是「点了停止没反应、磁盘还在」。
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val poller = Thread {
            var lastHost: Boolean? = null
            while (running.get()) {
                try {
                    val host = gadget.hostConnected()
                    if (host != lastHost) {
                        lastHost = host
                        log(if (host) "USB: 电脑已连接并识别到本设备" else "USB: 电脑未连接（或未完成枚举）")
                    }
                    status("attached", "host=${if (host) 1 else 0}")
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(1500)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }
        poller.isDaemon = true
        poller.start()

        // 主线程只做一件事：盯 stop 文件，不碰任何 configfs 节点。
        // 顺带看门狗：App 主进程没了（划掉/强停），也别让手机一直伪装成 U 盘。
        var ticks = 0
        var missCount = 0
        while (!File(stopPath).exists()) {
            Thread.sleep(200)
            if (++ticks % 15 == 0 && !appProcessAlive()) {
                if (++missCount >= 2) {
                    log("App 进程已不存在，自动撤掉 U 盘")
                    break
                }
            } else if (ticks % 15 == 0) {
                missCount = 0
            }
        }
        running.set(false)

        log("收到停止信号，正在撤掉 U 盘…")
        // restore 也可能被主机 I/O 卡住，给它 20 秒；超时就强退，交给下次启动的 journal 收拾
        val failsRef = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())
        val worker = Thread { failsRef.set(gadget.restore(log)) }
        worker.isDaemon = true
        worker.start()
        worker.join(20000)
        if (worker.isAlive) {
            runCatching {
                File(statusPath).writeText(
                    "state=error\nimage=$image\nmode=${if (cdrom) "cdrom" else "disk"}\nerror=restore_timeout"
                )
            }
            log("USB: 恢复超时（configfs 被主机 I/O 卡住），强制退出进程；请重插一次数据线")
            File(stopPath).delete()
            Runtime.getRuntime().halt(1)
        }
        val fails = failsRef.get()
        status(if (fails.isEmpty()) "stopped" else "error", if (fails.isEmpty()) "" else "error=${fails.joinToString()}")
        File(stopPath).delete()
        log("U盘模式已停止")
    }

    private fun myPid(): Int = try {
        File("/proc/self").name.toInt()
    } catch (e: Exception) {
        -1
    }

    /** App 主进程是否还活着；读不到 /proc 时按「活着」处理，避免误撤盘。 */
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

    private fun decode(b64: String): Map<String, String> {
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
        } catch (_: Exception) {
        }
    }
}