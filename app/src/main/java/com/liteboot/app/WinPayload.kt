package com.liteboot.app

import java.io.File

/**
 * Windows 安装介质准备。
 *
 * wimboot 在 BIOS/UEFI 下都只接受 iPXE 打包好的 cpio，所以必须同时喂
 * bootmgr / bcd / boot.sdi / boot.wim 四个文件（与 netboot.xyz 的 Windows 菜单一致）。
 * 这四个文件都在标准 Windows 安装 ISO 里，直接按 ISO9660 目录树抽出来即可，
 * 用户只需要选一次 ISO，不用再手工拷贝。
 */
object WinPayload {

    /** isoPath：ISO 内路径；name：落盘文件名（与 HTTP 路由一一对应）。 */
    data class Part(val isoPath: String, val name: String, val label: String)

    val parts = listOf(
        Part("bootmgr", "bootmgr", "bootmgr"),
        Part("boot/bcd", "bcd", "BCD"),
        Part("boot/boot.sdi", "boot.sdi", "boot.sdi"),
        Part("sources/boot.wim", "boot.wim", "boot.wim"),
    )

    /** 返回还缺哪些文件。 */
    fun missing(dir: File): List<Part> = parts.filter { p ->
        val f = File(dir, p.name)
        !(f.isFile && f.length() > 0)
    }

    /**
     * 确保 dir 里四个文件齐备，缺的从 iso 抽取。
     * log 用于把进度写进 App 日志；返回是否全部就绪。
     */
    fun ensure(iso: File, dir: File, log: (String) -> Unit): Boolean {
        if (!iso.isFile) {
            log("ISO 不存在：${iso.absolutePath}")
            return false
        }
        if (!dir.isDirectory && !dir.mkdirs()) {
            log("无法创建目录：${dir.absolutePath}")
            return false
        }
        val need = missing(dir)
        if (need.isEmpty()) {
            log("Windows 启动文件已就绪（bootmgr / BCD / boot.sdi / boot.wim）")
            return true
        }
        log("从 ${iso.name} 抽取 Windows 启动文件：${need.joinToString("、") { it.label }}")

        val img = try {
            DiscImage.open(iso)
        } catch (e: Exception) {
            log("打开 ISO 失败：${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        log("镜像文件系统：${img.kind}")
        if (img.notes.isNotEmpty()) log("解析器信息：${img.notes}")
        try {
            for (p in need) {
                val extents = try {
                    img.find(p.isoPath)
                } catch (e: Exception) {
                    log("读取 ${p.isoPath} 失败：${e.javaClass.simpleName}: ${e.message}")
                    null
                }
                if (extents == null || extents.isEmpty()) {
                    log("ISO 内没有 ${p.isoPath}（不是 Windows 安装盘？）")
                    return false
                }
                val size = extents.sumOf { it.length }
                log("抽取 ${p.isoPath} → ${p.name}（${fmt(size)}）")
                val dest = File(dir, p.name)
                val tmp = File(dir, "${p.name}.part")
                tmp.delete()
                var lastPct = -20
                try {
                    img.extract(extents, tmp) { done, total ->
                        val pct = (done * 100 / total.coerceAtLeast(1)).toInt()
                        if (pct >= lastPct + 20) {
                            lastPct = pct
                            log("  ${p.label}  $pct%")
                        }
                    }
                } catch (e: Exception) {
                    tmp.delete()
                    log("写入 ${p.name} 失败：${e.javaClass.simpleName}: ${e.message}")
                    return false
                }
                if (tmp.length() != size) {
                    log("拷贝不完整：${p.name} 期望 $size 字节，实际 ${tmp.length()} 字节")
                    tmp.delete()
                    return false
                }
                dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, true)
                    tmp.delete()
                }
            }
        } finally {
            img.close()
        }

        // 清理历史遗留的 .part
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }

        val still = missing(dir)
        if (still.isNotEmpty()) {
            log("仍缺少：${still.joinToString("、") { it.label }}")
            return false
        }
        log("Windows 启动文件准备完成，可以直接 PXE 引导 WinPE")
        return true
    }

    fun fmt(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }
}