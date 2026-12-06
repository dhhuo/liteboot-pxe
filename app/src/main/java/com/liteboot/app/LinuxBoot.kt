package com.liteboot.app

import java.io.File

/**
 * Linux live ISO（Ubuntu casper 布局）的网络引导落地。
 *
 * 为什么不走 sanboot：
 * sanboot 只是把 ISO 以 INT13 磁盘（BIOS）或 EFI 块设备的形式交给固件，
 * 内核接手后没有任何驱动还能读这块虚拟盘，casper 必然报
 * "Unable to find a medium containing a live file system"。
 * 实测 sanboot 一份 6.35 GB 的 Ubuntu 桌面 ISO：iPXE 成功读出约 92 MB
 * （正好是 vmlinuz + initrd 的大小），随后内核起来就卡在找 live 介质。
 *
 * 正确做法（Ubuntu 官方 netboot 文档的同一套路）：
 *   1. 把 ISO 里的 casper/vmlinuz 与 casper/initrd 抽出来，由 iPXE 直接 kernel/initrd 加载；
 *   2. 内核参数带 `boot=casper ip=dhcp url=http://<本机IP>:<端口>/images/image-<iso>`
 *      与 `cloud-config-url=/dev/null`（不加这一步 cloud-init 会把 ISO 再下一遍）；
 *   3. initrd 自己走 HTTP 把整份 ISO 拉下来 loop 挂载。
 *
 * 代价：整份 ISO 会进目标机内存，所以目标机内存必须大于 ISO 体积（6.35 GB 的桌面盘就要 8 GB 以上）。
 */
object LinuxBoot {

    /** 抽好的引导文件 + 它们的 HTTP 注册名。 */
    data class Prepared(
        val kernel: File,
        val initrd: File,
        val kernelUrlName: String = "linux-vmlinuz",
        val initrdUrlName: String = "linux-initrd",
    ) {
        /** iPXE kernel 行里紧跟文件名的 initrd 提示，iPXE 用它把两个文件配对。 */
        val kernelTrailer: String get() = "initrd=$initrdUrlName"

        /**
         * casper 的内核参数。
         * [base] 形如 http://192.168.66.1:8080 ，[isoName] 是镜像在 HTTP 上的注册名（image-xxx.iso）。
         */
        fun casperArgs(base: String, isoName: String, extra: String): String {
            val sb = StringBuilder()
            sb.append("boot=casper ip=dhcp")
            sb.append(" url=").append(base).append("/images/").append(isoName)
            // 官方文档：否则 cloud-init 会把 ISO 再下载一次
            sb.append(" cloud-config-url=/dev/null")
            val tail = extra.trim()
            if (tail.isNotEmpty()) sb.append(' ').append(tail)
            sb.append(" ---")
            return sb.toString()
        }
    }

    /** casper 盘的两种常见顶层目录：Ubuntu 用 casper/，Debian live 用 live/。 */
    private val KERNELS = listOf("casper/vmlinuz", "casper/vmlinuz.efi")
    private val INITRDS = listOf(
        "casper/initrd", "casper/initrd.gz", "casper/initrd.lz", "casper/initrd.lz4",
    )

    /** 抽取目录：放 App 私有区，root 进程能读，也不会被 U 盘模式/清理工具碰到。 */
    fun dir(): File = File("/data/user/0/com.liteboot.app/files/linuxboot")

    /** 探测到的 casper 布局路径。 */
    data class Layout(val kernelPath: String, val initrdPath: String)

    /**
     * 只看 ISO 目录结构判断是不是 casper 布局，不落盘。
     * 选镜像时用它秒判「这份盘该走内核直启还是 wimboot / sanboot」。
     */
    fun detect(iso: File): Layout? {
        if (!iso.isFile || iso.length() <= 0) return null
        val image = try {
            DiscImage.open(iso)
        } catch (e: Exception) {
            return null
        }
        try {
            val k = KERNELS.firstOrNull { p -> runCatching { image.find(p) }.getOrNull()?.isNotEmpty() == true }
                ?: return null
            val i = INITRDS.firstOrNull { p -> runCatching { image.find(p) }.getOrNull()?.isNotEmpty() == true }
                ?: return null
            return Layout(k, i)
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { image.close() }
        }
    }

    /**
     * 探测并（按需）抽取 [iso] 里的内核与 initrd。
     *
     * 返回 null 表示这份 ISO 不是 casper 布局（Windows 安装盘、PE、磁盘镜像等都走原逻辑）。
     * 已经抽过且体积对得上时直接复用，不重复读 6 GB 的盘。
     */
    fun prepare(iso: File, log: (String) -> Unit): Prepared? {
        if (!iso.isFile || iso.length() <= 0) return null
        val image = try {
            DiscImage.open(iso)
        } catch (e: Exception) {
            log("Linux 直启：跳过探测，ISO 解析失败（${e.message}）")
            return null
        }
        try {
            val k = KERNELS.firstNotNullOfOrNull { p -> runCatching { image.find(p) }.getOrNull()?.let { p to it } }
                ?: return null
            val i = INITRDS.firstNotNullOfOrNull { p -> runCatching { image.find(p) }.getOrNull()?.let { p to it } }
                ?: run {
                    log("Linux 直启：发现 ${k.first}，但没有 initrd，按普通 sanboot 处理")
                    return null
                }
            val kLen = k.second.sumOf { it.length }
            val iLen = i.second.sumOf { it.length }
            if (kLen <= 0 || iLen <= 0) return null

            val out = dir()
            val fk = File(out, "vmlinuz")
            val fi = File(out, "initrd")
            val stampFile = File(out, "stamp.txt")
            val stamp = listOf(iso.name, iso.length().toString(), kLen.toString(), iLen.toString()).joinToString("|")

            if (fk.isFile && fi.isFile && fk.length() == kLen && fi.length() == iLen &&
                stampFile.isFile && runCatching { stampFile.readText().trim() }.getOrNull() == stamp
            ) {
                log("Linux 直启：已就绪 ${k.first}（${fmt(kLen)}）+ ${i.first}（${fmt(iLen)}），复用上次抽取结果")
                return Prepared(fk, fi)
            }

            out.mkdirs()
            log("Linux 直启：从 ${iso.name} 抽出 ${k.first}（${fmt(kLen)}）与 ${i.first}（${fmt(iLen)}）")
            val tk = File(out, "vmlinuz.tmp")
            val ti = File(out, "initrd.tmp")
            image.extract(k.second, tk) { done, total -> logStep(log, "vmlinuz", done, total) }
            image.extract(i.second, ti) { done, total -> logStep(log, "initrd", done, total) }
            if (tk.length() != kLen || ti.length() != iLen) {
                tk.delete(); ti.delete()
                log("Linux 直启：抽取长度不符（${tk.length()}/$kLen, ${ti.length()}/$iLen），回退 sanboot")
                return null
            }
            tk.renameTo(fk)
            ti.renameTo(fi)
            runCatching { stampFile.writeText(stamp, Charsets.UTF_8) }
            log("Linux 直启：就绪 ${fk.absolutePath} + ${fi.absolutePath}")
            return Prepared(fk, fi)
        } catch (e: Exception) {
            log("Linux 直启：准备失败（${e.message}），回退 sanboot")
            return null
        } finally {
            runCatching { image.close() }
        }
    }

    private fun logStep(log: (String) -> Unit, what: String, done: Long, total: Long) {
        if (total <= 0) return
        val pct = (done * 100 / total).toInt()
        if (pct == 0 || pct == 100) return
        if (pct % 50 == 0 && done == total * pct / 100) log("  $what $pct%")
    }

    private fun fmt(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.2f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}