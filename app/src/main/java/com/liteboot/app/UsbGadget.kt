package com.liteboot.app

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

/**
 * USB 大容量存储（U 盘 / 只读光驱）模式。
 *
 * 结构参考 sky22333/netboot-android 的 UsbGadgetController：**不新建 gadget、不改平台描述符**，
 * 只在现有 gadget 的唯一 configuration 里加一个自己的 `mass_storage.pxe` function，然后
 * 「解绑 UDC → 建链接 → 重新绑定」。链接名不叫 f1/f2/f3，所以 Android init 的
 * `rm configs/b.1/f1..f3` 不会把它清掉，adb/MTP 与本功能可以共存。
 *
 * 与旧版的差别（真机踩坑后重写）：
 *  1. 不再「复用系统预置的 mass_storage」—— 复用一个状态不明的实例会让电脑侧根本看不到盘；
 *     每次都用 journal（状态文件）记录所有权，新建 → 挂载 → 绑定，失败即回滚。
 *  2. 绑定阶段做「解绑-链接-绑定」的多次重试：这台机器 init 会在毫秒级把 adb 抢着绑回去，
 *     单次写入经常撞上 EBUSY。
 *  3. restore() 永不整体失败：rebind 失败只记一笔并保留 journal，下次启动继续收拾。
 *  4. 光驱模式有内核硬上限：cdrom LUN 最多 1151999 个 2048 字节块（≈2.36GB），超过会被内核
 *     静默截断（dmesg: "using only first 1151999 blocks"），所以超限直接拒绝并提示改走磁盘
 *     模式 / wimboot，而不是让用户以为挂上了。
 *
 * 只在 root 进程（UsbHelper）里使用；依赖 java.nio.file，不触碰 Android SDK。
 */
class UsbGadget(
    private val configRoots: List<File> = listOf(
        File("/config/usb_gadget"),
        File("/sys/kernel/config/usb_gadget"),
    ),
    private val udcRoot: File = File("/sys/class/udc"),
    private val stateFile: File,
) {

    class UsbException(val code: String, msg: String = code) : Exception(msg)

    private data class Ctx(
        val gadget: File,
        val config: File,
        val udc: String,
        val udcNode: File,
    )

    private val funcName = "mass_storage.pxe"

    /** 平台预置的 adb 功能与它在 configuration 里的链接名（本 ROM 为 ffs.adb / f1）。 */
    private val adbFuncName = "ffs.adb"
    private val adbLinkName = "f1"

    /** cdrom LUN 的内核硬上限：256×60×75−1 个 2048 字节块。 */
    private val opticalLimit = 1151999L * 2048L

    /**
     * U盘模式期间使用的专用 PID。
     *
     * Windows 会按 (VID, PID, 序列号) 缓存设备描述符：同一个 0x4EE7 反复「解绑→加接口→重绑」
     * 时，主机常常沿用旧的单接口 ADB 配置，导致 mass_storage 接口根本不出现（实测必现）。
     * 换一个 PID 就等价于「插入了一台新设备」，Windows 会重新读复合描述符，磁盘立刻出现。
     */
    private val hostProduct = "0x4ee8"

    // ---------- 对外 ----------

    /** 能力探测：返回空串表示可用，否则返回错误码。 */
    fun probe(): String = try {
        val real = udcControllerNames().filter { !it.startsWith("dummy_udc") }
        if (real.isEmpty()) {
            // 只有 dummy_udc：USB 口当前处于主机模式（插着网卡 / U 盘），无法作为设备被电脑识别
            "host_mode"
        } else {
            resolve()
            ""
        }
    } catch (e: UsbException) {
        e.code
    } catch (e: Exception) {
        "probe_failed:${e.message}"
    }

    fun udcControllers(): List<String> = udcControllerNames()

    /** 一行式诊断信息，写进 helper 日志，便于远程排查。 */
    fun diagnose(): String {
        val sb = StringBuilder()
        for (r in configRoots) sb.append("${r.absolutePath}=${r.isDirectory}; ")
        val root = configRoots.firstOrNull { it.isDirectory }
        root?.listFiles()?.filter { it.isDirectory }?.forEach { g ->
            val udc = read(File(g, "UDC")).ifEmpty { "-" }
            val funcs = File(g, "functions").list()?.joinToString(",") ?: "-"
            sb.append("gadget=${g.name}(UDC=$udc,functions=$funcs); ")
            File(g, "configs").listFiles()?.filter { it.isDirectory }?.forEach { c ->
                val links = c.list()?.joinToString(",") ?: "-"
                sb.append("  config=${c.name}[$links]; ")
            }
        }
        sb.append("udc=[${udcControllerNames().joinToString(",")}]")
        return sb.toString()
    }

    /**
     * 主机是否真的看到了我们的 U 盘：链接在 + UDC 是预期控制器 + LUN 只读且有文件 + 已配置。
     * 旧版只看 `state == configured`，adb 连着就误报「电脑已识别」，导致 UI 一直显示成功。
     */
    fun hostConnected(): Boolean = try {
        val s = readState()
        s != null && isAttached(s) && read(File(udcRoot, "${s.udc}/state")) == "configured"
    } catch (e: Exception) {
        false
    }

    fun isAttached(): Boolean = try {
        val s = readState()
        s != null && isAttached(s)
    } catch (e: Exception) {
        false
    }

    /**
     * 挂载镜像。cdrom=true 报成只读光驱（ISO），否则报成只读移动磁盘（img/raw/vhd）。
     *
     * 与 adb 共存：adb 的 `f1` 始终保持为接口 0，mass_storage 排在接口 1。
     * （试过把 f1 摘掉做「独占」，该 ROM 的 USB 管理会反复重写 gadget 配置把它抢回去，不可靠。）
     */
    fun attach(image: File, cdrom: Boolean, log: (String) -> Unit) {
        if (!image.isFile || image.length() == 0L) {
            throw UsbException("image_missing", "镜像不存在：${image.absolutePath}")
        }
        if (Files.isSymbolicLink(image.toPath())) throw UsbException("image_symlink", "镜像不能是软链接")
        if (cdrom && image.length() > opticalLimit) {
            throw UsbException(
                "image_too_large_cdrom",
                "光盘模式内核最多只认 2.36GB（1151999×2048 字节），当前 ${image.length() / 1024 / 1024} MB。" +
                    "这个 ISO 挂上去会被截断，Windows 安装会失败；请改用 wimboot 装配，或换小于 2.36GB 的 ISO"
            )
        }

        // 上次异常退出可能留下状态，先收拾干净；收拾不干净就不要在脏地上开工
        if (stateFile.exists()) {
            val fails = restore(log)
            if (fails.isNotEmpty()) throw UsbException("restore_failed", "上次状态清理失败：${fails.joinToString()}")
        }

        val ctx = resolve()
        val func = File(ctx.gadget, "functions/$funcName")
        val link = File(ctx.config, funcName)

        // 清掉崩溃残留的孤儿链接（只动自己的名字，绝不碰 f1/f2/f3）
        if (Files.isSymbolicLink(link.toPath()) || link.exists()) {
            runCatching { Files.delete(link.toPath()) }
                .onFailure { throw UsbException("function_busy", "清理残留链接失败：${it.message}") }
        }
        if (func.exists()) throw UsbException("function_busy", "gadget 上已存在同名 function，请重启手机后再试")

        log("USB: gadget=${ctx.gadget.name} 配置=${ctx.config.name} 控制器=${ctx.udc}")
        // 先写 journal 再动文件系统：中途崩溃也能靠它收拾（记下原始 PID 以便恢复）
        val origProduct = read(File(ctx.gadget, "idProduct")).ifEmpty { "0x4ee7" }
        writeState(ctx, image.canonicalPath, cdrom, origProduct)

        try {
            Files.createDirectory(func.toPath())
            setupLun(func, image, cdrom, log)
            attachAtomically(ctx, func, link, log)
            log("USB: 已挂载 ${image.name}（${if (cdrom) "只读光驱" else "只读磁盘"}，${image.length()} 字节）")
        } catch (e: Exception) {
            val fails = restore(log)
            val suffix = if (fails.isEmpty()) "" else "；清理失败：${fails.joinToString()}"
            val code = (e as? UsbException)?.code ?: "attach_failed"
            throw UsbException(code, "${e.message ?: code}$suffix")
        }
    }

    /** 撤掉 mass_storage 并恢复原 gadget 绑定；返回清理失败的步骤（永不抛异常）。 */
    fun restore(log: (String) -> Unit = {}): List<String> {
        val s = readState() ?: return emptyList()
        val fails = ArrayList<String>()
        val func = File(s.gadget, "functions/${s.func}")
        val link = File(s.config, s.func)

        fun step(name: String, action: () -> Unit) {
            try {
                action()
            } catch (e: Exception) {
                fails.add("$name:${e.message}")
            }
        }

        // 1. 先摘掉挂载的文件（否则 rmdir 会被内核拒绝）
        val backing = File(func, "lun.0/file")
        if (read(backing).isNotEmpty()) step("clear_file") { write(backing, "") }

        // 2. 先解绑（幂等），有链接再删链接
        step("unbind") { unbindState(s) }
        if (Files.isSymbolicLink(link.toPath()) && read(File(s.gadget, "UDC")).isEmpty()) {
            step("unlink") { Files.delete(link.toPath()) }
        }

        // 3. 链接没了才 rmdir function（configfs 会自动释放属性节点，不能递归删）
        if (!Files.isSymbolicLink(link.toPath()) && !link.exists() && func.exists()) {
            step("rmdir") { Files.delete(func.toPath()) }
        }

        // 4. 把产品 ID 换回原值（不然电脑侧会当成另一台设备），再把平台组合绑回去
        step("pid") { restoreProduct(s) }
        step("rebind") { rebindTolerant(s) }

        if (fails.isEmpty()) {
            stateFile.delete()
            log("USB: 已恢复为普通 USB 设备")
        } else {
            log("USB: 恢复未完成 ${fails.joinToString()}")
        }
        return fails
    }

    // ---------- 内部 ----------

    private fun resolve(): Ctx {
        val root = configRoots.firstOrNull { it.isDirectory }
            ?: throw UsbException("configfs_unavailable", "内核未启用 configfs 的 usb_gadget")
        val all = root.listFiles().orEmpty().filter { it.isDirectory && File(it, "UDC").isFile }
        val bound = all.filter { read(File(it, "UDC")).isNotEmpty() }
        val pool = if (bound.isNotEmpty()) bound else all
        val gadget = when (pool.size) {
            0 -> throw UsbException("gadget_unavailable", "configfs 里没有 gadget 节点")
            1 -> pool[0]
            else -> pool.firstOrNull { File(it, "functions").list()?.contains("ffs.adb") == true }
                ?: pool.firstOrNull { it.name == "g1" }
                ?: throw UsbException("gadget_unavailable", "存在 ${pool.size} 个 gadget 且无法判断该操作哪一个")
        }
        val configs = File(gadget, "configs").listFiles().orEmpty().filter { it.isDirectory }
        val config = configs.singleOrNull()
            ?: throw UsbException("config_unavailable", "gadget 的 configuration 不是唯一（${configs.size} 个），不自动操作")
        val udcNode = File(gadget, "UDC")
        val cur = read(udcNode)
        val udc = if (cur.isNotEmpty()) cur
        else udcControllerNames().firstOrNull { !it.startsWith("dummy_udc") }
            ?: throw UsbException("host_mode", "USB 口处于主机模式或内核未注册设备控制器")
        return Ctx(gadget, config, udc, udcNode)
    }

    /** 写 lun.0 各项属性并回读校验（cdrom 必须在挂文件之前设）。 */
    private fun setupLun(func: File, image: File, cdrom: Boolean, log: (String) -> Unit) {
        val lun = File(func, "lun.0")
        if (!lun.isDirectory) throw UsbException("lun_missing", "内核缺少 lun.0 节点")

        val cdromNode = File(lun, "cdrom")
        if (cdrom) {
            if (cdromNode.exists()) {
                write(cdromNode, "1")
            } else {
                log("USB: 内核未提供 cdrom 属性，退回只读磁盘模式（部分主板无法从该模式启动）")
            }
        } else if (cdromNode.exists()) {
            write(cdromNode, "0")
        }
        write(File(lun, "ro"), "1")
        write(File(lun, "removable"), "1")

        val inquiry = File(lun, "inquiry_string")
        if (inquiry.exists()) {
            runCatching { write(inquiry, "LiteBoot        USB Media       0001") }
        }
        write(File(lun, "file"), image.absolutePath)

        if (read(File(lun, "ro")) != "1") throw UsbException("lun_readonly_failed", "只读属性未生效")
        if (cdrom && cdromNode.exists() && read(cdromNode) != "1") {
            throw UsbException("lun_cdrom_failed", "光驱属性未生效")
        }
        val backing = read(File(lun, "file"))
        if (backing.isEmpty()) throw UsbException("lun_file_empty", "内核没有接受镜像路径")
        val same = runCatching { File(backing).canonicalPath == image.canonicalPath }.getOrDefault(false)
        if (!same) throw UsbException("lun_file_mismatch", "内核实际挂载的是 $backing")
        log("USB: LUN 就绪（ro=1, cdrom=${if (cdrom) 1 else 0}, ${image.length()} 字节）")
    }

    /**
     * 「解绑 → 加接口 → 绑定」原子化执行，并重试。
     *
     * 两个必须同时满足的条件（真机实测缺一不可）：
     *  1. **接口顺序**：mass_storage 的链接必须排在 `f1`（adb）之后。它一旦成了接口 0，
     *     Windows 会把 adb 的 WinUSB 兼容 ID 套到它身上，认成「Android ADB 接口」，永远不出盘。
     *     做法是每次 bind 前把链接删掉再建，让它排到链表末尾。
     *  2. **专用 PID**：Windows 按 (VID,PID,序列号) 缓存描述符，沿用 0x4EE7 时经常不重新读配置，
     *     换成 hostProduct 等价于插入新设备，主机才会重新枚举出复合描述符。
     */
    private fun attachAtomically(ctx: Ctx, func: File, link: File, log: (String) -> Unit) {
        var last = ""
        val f1 = File(ctx.config, adbLinkName)
        for (attempt in 1..8) {
            try {
                unbind(ctx)
                // 保证 adb 的 f1 就位：它是接口 0，否则 Windows 会把 adb 的 WinUSB 兼容 ID 套到存储接口上
                if (!linkExists(f1)) {
                    runCatching { Files.createSymbolicLink(f1.toPath(), File(ctx.gadget, "functions/$adbFuncName").toPath()) }
                }
                writeProduct(ctx, hostProduct)
                // 删了再建 → 排到末尾，成为接口 1
                if (linkExists(link)) runCatching { Files.delete(link.toPath()) }
                Files.createSymbolicLink(link.toPath(), func.toPath())
                bind(ctx)
                if (isAttachedCtx(ctx)) {
                    if (attempt > 1) log("USB: 第 $attempt 次尝试绑定成功")
                    log("USB: 接口顺序 adb=0 / mass_storage=1，PID=$hostProduct")
                    return
                }
                last = "verify_failed"
            } catch (e: UsbException) {
                last = e.code
            } catch (e: Exception) {
                last = e.message ?: e.javaClass.simpleName
            }
            Thread.sleep(150)
        }
        throw UsbException("usb_attach_failed", "8 次绑定均未成功（最后一次：$last），init 可能在反复抢绑 adb")
    }

    /** 只有解绑状态下才能改 idProduct，失败即抛（调用方会重试）。 */
    private fun writeProduct(ctx: Ctx, value: String) {
        val node = File(ctx.gadget, "idProduct")
        if (read(node).equals(value, ignoreCase = true)) return
        write(node, value)
        if (!read(node).equals(value, ignoreCase = true)) {
            throw UsbException("pid_switch_failed", "切换 USB 产品 ID 失败（系统可能已抢绑）")
        }
    }

    private fun udcControllerNames(): List<String> = udcRoot.listFiles().orEmpty().map { it.name }

    /** 把 idProduct 换回原始值（仅在解绑状态可写）。 */
    private fun restoreProduct(s: St) {
        val node = File(s.gadget, "idProduct")
        if (read(node).equals(s.origProduct, ignoreCase = true)) return
        if (read(File(s.gadget, "UDC")).isNotEmpty()) throw UsbException("still_bound", "gadget 仍在绑定状态，无法改回 PID")
        write(node, s.origProduct)
        if (!read(node).equals(s.origProduct, ignoreCase = true)) {
            throw UsbException("pid_restore_failed", "PID 未恢复为 ${s.origProduct}")
        }
    }

    /** 幂等解绑：已经是空的就直接返回；失败重试由调用方负责。 */
    private fun unbind(ctx: Ctx) {
        val cur = read(ctx.udcNode)
        if (cur.isEmpty()) return
        if (cur != ctx.udc) throw UsbException("controller_changed", "控制器已变化：$cur")
        write(ctx.udcNode, "")
        if (read(ctx.udcNode).isNotEmpty()) {
            throw UsbException("unbind_failed", "解绑 UDC 失败（内核没接受空值）")
        }
    }

    /** 幂等绑定：已经被绑上就直接过（可能是 init 抢先绑的），交给 isAttached 复核。 */
    private fun bind(ctx: Ctx) {
        val cur = read(ctx.udcNode)
        if (cur == ctx.udc) return
        if (cur.isNotEmpty()) throw UsbException("controller_changed", "控制器已被占用：$cur")
        try {
            write(ctx.udcNode, ctx.udc)
        } catch (e: Exception) {
            throw UsbException("bind_busy", e.message ?: "写入 UDC 失败")
        }
        if (read(ctx.udcNode) != ctx.udc) throw UsbException("bind_failed", "重新绑定 UDC 未生效")
    }

    private fun isAttachedCtx(ctx: Ctx): Boolean {
        val link = File(ctx.config, funcName)
        if (!Files.isSymbolicLink(link.toPath())) return false
        if (read(ctx.udcNode) != ctx.udc) return false
        // PID 必须还是专用的那个：被系统改回去就等于主机看不到盘
        if (!read(File(ctx.gadget, "idProduct")).equals(hostProduct, ignoreCase = true)) return false
        val lun = File(ctx.gadget, "functions/$funcName/lun.0")
        return read(File(lun, "ro")) == "1" && read(File(lun, "file")).isNotEmpty()
    }

    private fun isAttached(s: St): Boolean {
        val link = File(s.config, s.func)
        if (!Files.isSymbolicLink(link.toPath())) return false
        if (read(File(s.gadget, "UDC")) != s.udc) return false
        if (!read(File(s.gadget, "idProduct")).equals(hostProduct, ignoreCase = true)) return false
        val lun = File(s.gadget, "functions/${s.func}/lun.0")
        return read(File(lun, "ro")) == "1" && read(File(lun, "file")).isNotEmpty()
    }

    private fun unbindState(s: St) {
        val node = File(s.gadget, "UDC")
        val cur = read(node)
        if (cur.isEmpty()) return
        if (cur != s.udc) throw UsbException("controller_changed", "控制器已变化：$cur")
        write(node, "")
    }

    /** 恢复时的重绑：失败只记录，不抛；必要时重试几次把平台组合绑回去。 */
    private fun rebindTolerant(s: St) {
        val node = File(s.gadget, "UDC")
        if (read(node) == s.udc) return
        var last = ""
        for (attempt in 1..5) {
            try {
                if (read(node).isEmpty()) write(node, s.udc)
                if (read(node) == s.udc) return
                last = "udc_empty_after_write"
            } catch (e: Exception) {
                last = e.message ?: "write_failed"
            }
            Thread.sleep(200)
        }
        throw UsbException("rebind_failed", last)
    }

    private data class St(
        val gadget: String,
        val config: String,
        val udc: String,
        val image: String,
        val cdrom: Boolean,
        val func: String,
        val origProduct: String,
    )

    private fun writeState(ctx: Ctx, image: String, cdrom: Boolean, origProduct: String) {
        stateFile.parentFile?.mkdirs()
        val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(
                listOf(
                    "gadget=${ctx.gadget.absolutePath}",
                    "config=${ctx.config.absolutePath}",
                    "udc=${ctx.udc}",
                    "image=$image",
                    "cdrom=${if (cdrom) 1 else 0}",
                    "func=$funcName",
                    "origProduct=$origProduct",
                ).joinToString("\n").toByteArray()
            )
            out.fd.sync()
        }
        if (!tmp.renameTo(stateFile)) throw UsbException("state_write_failed", "状态文件写入失败")
    }

    private fun readState(): St? {
        if (!stateFile.exists()) return null
        val m = HashMap<String, String>()
        stateFile.readText().split("\n").forEach { line ->
            val i = line.indexOf('=')
            if (i > 0) m[line.substring(0, i)] = line.substring(i + 1)
        }
        val gadget = m["gadget"] ?: return null
        val config = m["config"] ?: return null
        val udc = m["udc"] ?: return null
        // 防呆：只操作 usb_gadget 目录下的路径，且 func 名必须是自己的
        if (!configRoots.any { gadget.startsWith(it.absolutePath + "/") }) return null
        val func = m["func"] ?: funcName
        if (func != funcName) return null
        return St(
            gadget = gadget,
            config = config,
            udc = udc,
            image = m["image"] ?: "",
            cdrom = m["cdrom"] == "1",
            func = func,
            origProduct = m["origProduct"] ?: "0x4ee7",
        )
    }

    /** configfs 里的链接用 File.exists() 判断会漏掉「悬空软链」，统一走这里。 */
    private fun linkExists(f: File): Boolean = Files.isSymbolicLink(f.toPath()) || f.exists()

    /** configfs 属性是「命令」不是普通文件：写入带换行，读回时内核会 trim。 */
    private fun write(node: File, value: String) {
        FileOutputStream(node).use { it.write((value + "\n").toByteArray(Charsets.UTF_8)) }
    }

    private fun read(node: File): String = try {
        if (node.exists()) node.readText().trim() else ""
    } catch (e: Exception) {
        ""
    }
}