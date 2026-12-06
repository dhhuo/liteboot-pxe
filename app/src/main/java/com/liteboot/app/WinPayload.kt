package com.liteboot.app

import java.io.File

/**
 * 引导载荷准备：既服务微软官方安装盘，也服务第三方 PE。
 *
 * wimboot 在 BIOS/UEFI 下都只接受 iPXE 打包好的 cpio，所以必须同时喂
 * bootmgr / bcd / boot.sdi / boot.wim 四个文件（与 netboot.xyz 的 Windows 菜单一致）。
 *
 * 实测结论（决定下面的路由策略）：
 *  - 微软官方盘：四件套都在标准路径（bootmgr、boot/bcd、boot/boot.sdi、sources/boot.wim），全量抽取即可；
 *  - 第三方 PE（微PE / HotPE / USM / FirPE）：wim 位置五花八门
 *    （WEPE/WEPE64.WIM、HotPE/Boot.wim、BOOT/USM1PE6F.WIM…），且自带的 bootmgr/BCD 被改过，
 *    wimboot 无法 patch（WePE 报 “no embedded bootmgr.exe found”，FirPE 报 0xc000000f）。
 *    因此对 PE 只替换 boot.wim，引导三件套沿用已缓存的微软版本；
 *  - 盘里根本没有 wim（Linux 安装盘、系统盘镜像）：不碰 wimboot，交回 sanboot 直挂。
 */
object WinPayload {

    /** isoPath：ISO 内路径；name：落盘文件名（与 HTTP 路由一一对应）。 */
    data class Part(val isoPath: String, val name: String, val label: String)

    /** 微软引导三件套（wimboot 必需，与 wim 来源无关）。 */
    val bootParts = listOf(
        Part("bootmgr", "bootmgr", "bootmgr"),
        Part("boot/bcd", "bcd", "BCD"),
        Part("boot/boot.sdi", "boot.sdi", "boot.sdi"),
    )

    /** 标准 Windows 安装盘的 wim 位置；PE 盘由 [locateWim] 兜底搜索。 */
    val wimPart = Part("sources/boot.wim", "boot.wim", "boot.wim")

    val parts: List<Part> = bootParts + wimPart

    /** 引导路线：wimboot（Windows/PE）还是 sanboot（光盘直挂）。 */
    enum class Route { WIMBOOT, SANBOOT }

    /** 准备结果：route 决定 helper 生成哪种脚本，note 写进 App 日志。 */
    data class Prep(val route: Route, val note: String)

    fun missing(dir: File): List<Part> = parts.filter { p ->
        val f = File(dir, p.name)
        !(f.isFile && f.length() > 0)
    }

    private fun missingFrom(dir: File, list: List<Part>): List<Part> = list.filter { p ->
        val f = File(dir, p.name)
        !(f.isFile && f.length() > 0)
    }

    /**
     * 确保启动载荷齐备：缺什么抽什么，并给出该走哪条引导路线。
     * 返回 SANBOOT 表示「这个 ISO 不是 Windows/PE 结构，别用 wimboot」——调用方应当照常启动服务，
     * 不要因为它不是 Windows 盘就中止（Linux 安装盘、系统盘镜像都靠 sanboot）。
     */
    fun ensure(iso: File, dir: File, log: (String) -> Unit): Prep {
        if (!iso.isFile) {
            log("ISO 不存在：${iso.absolutePath}")
            return Prep(Route.SANBOOT, "镜像文件不可读")
        }
        if (!dir.isDirectory && !dir.mkdirs()) {
            log("无法创建目录：${dir.absolutePath}")
            return Prep(Route.SANBOOT, "启动文件目录不可写")
        }

        val needBoot = missingFrom(dir, bootParts)
        val needWim = missingFrom(dir, listOf(wimPart))
        if (needBoot.isEmpty() && needWim.isEmpty()) {
            log("Windows 启动文件已就绪（bootmgr / BCD / boot.sdi / boot.wim）")
            return Prep(Route.WIMBOOT, "四件套已就绪")
        }

        val img = try {
            DiscImage.open(iso)
        } catch (e: Exception) {
            log("打开 ISO 失败：${e.javaClass.simpleName}: ${e.message}")
            return Prep(Route.SANBOOT, "镜像无法解析：${e.message}")
        }
        log("镜像文件系统：${img.kind}")
        if (img.notes.isNotEmpty()) log("解析器信息：${img.notes}")

        try {
            // 1) 找 wim：标准路径优先，找不到就按名字在整盘里搜（第三方 PE）
            var wimSrc: String? = null
            if (needWim.isNotEmpty()) {
                wimSrc = locateWim(img, log)
                if (wimSrc == null) {
                    log("镜像里没有可用 boot.wim，按 ISO 直挂（sanboot）引导")
                    return Prep(Route.SANBOOT, "非 Windows/PE 结构，没有 boot.wim")
                }
                if (wimSrc != wimPart.isoPath) log("识别到 PE 的 wim：$wimSrc")
            }

            // 2) 引导三件套：只认微软标准路径。缓存里已有就复用，避免被 PE 自带改过的 bootmgr 带偏。
            val bootSrc = ArrayList<Part>()
            if (needBoot.isNotEmpty()) {
                for (p in needBoot) {
                    if (img.find(p.isoPath) == null) {
                        log("镜像缺少微软引导件 ${p.isoPath}，无法 wimboot")
                        log("提示：先用一份 Windows 安装盘引导一次，让 App 缓存 bootmgr / BCD / boot.sdi")
                        return Prep(Route.SANBOOT, "缺少微软引导三件套")
                    }
                    bootSrc.add(p)
                }
            }

            // 3) 落盘
            for (p in bootSrc) {
                if (!copyOut(img, p.isoPath, File(dir, p.name), p.label, log)) {
                    return Prep(Route.SANBOOT, "引导件抽取失败")
                }
            }
            if (needWim.isNotEmpty() && wimSrc != null) {
                if (!copyOut(img, wimSrc, File(dir, "boot.wim"), "boot.wim", log)) {
                    log("boot.wim 抽取失败，改用 sanboot")
                    return Prep(Route.SANBOOT, "boot.wim 抽取失败")
                }
            }
        } finally {
            runCatching { img.close() }
        }

        // 清理历史遗留的 .part
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }

        val still = missing(dir)
        if (still.isNotEmpty()) {
            log("仍缺少：${still.joinToString("、") { it.label }}")
            return Prep(Route.SANBOOT, "启动文件不完整")
        }
        log("Windows 启动文件准备完成，可以直接 PXE 引导 WinPE")
        runCatching { File(dir, STAMP).writeText(iso.name) }
        return Prep(Route.WIMBOOT, "四件套已齐备")
    }

    /**
     * 找镜像里的 wim。
     *
     * 顺序：标准 `sources/boot.wim` → 整盘搜索（取名字里带 boot/pe、层级浅、体积大的优先）。
     * 这样 WePE（WEPE/WEPE64.WIM）、HotPE（HotPE/Boot.wim）、USM（BOOT/USM1PE6F.WIM）
     * 都能被自动认出来，不用人工指定路径。
     */
    private fun locateWim(img: DiscImage, log: (String) -> Unit): String? {
        val std = runCatching { img.find(wimPart.isoPath) }.getOrNull()
        if (!std.isNullOrEmpty()) return wimPart.isoPath

        val all = try {
            img.walk()
        } catch (e: Exception) {
            log("遍历镜像目录失败：${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        if (all.isEmpty()) {
            log("镜像目录树为空（可能只有 UDF 或结构异常），无法搜索 wim")
            return null
        }
        val cands = all.filter { it.endsWith(".wim", true) }
        if (cands.isEmpty()) {
            log("镜像里没有 .wim 文件（共 ${all.size} 个文件）")
            return null
        }
        data class Hit(val path: String, val size: Long, val score: Int)
        val hits = ArrayList<Hit>()
        for (c in cands.take(64)) {
            val ext = runCatching { img.find(c) }.getOrNull() ?: continue
            val size = ext.sumOf { it.length }
            if (size < 8L * 1024 * 1024) continue          // 驱动包之类的小 wim 不参与
            val leaf = c.substringAfterLast('/').lowercase()
            val depth = c.count { it == '/' }
            var score = 0
            if (leaf.contains("boot")) score += 4
            if (leaf.contains("pe")) score += 2
            if (depth <= 1) score += 2 else if (depth == 2) score += 1
            hits.add(Hit(c, size, score))
        }
        if (hits.isEmpty()) {
            log("镜像里的 wim 都太小（${cands.take(3).joinToString("、")}…），不当作 PE 引导镜像")
            return null
        }
        val best = hits.sortedWith(compareByDescending<Hit> { it.score }.thenByDescending { it.size }).first()
        log("wim 候选 ${hits.size} 个，选中 $best (${fmt(best.size)})")
        return best.path
    }

    /** 把镜像内单个文件抽到 dest（先写 .part 再改名，避免半截文件被当成可用）。 */
    private fun copyOut(img: DiscImage, isoPath: String, dest: File, label: String, log: (String) -> Unit): Boolean {
        val extents = try {
            img.find(isoPath)
        } catch (e: Exception) {
            log("读取 $isoPath 失败：${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        if (extents.isNullOrEmpty()) {
            log("ISO 内没有 $isoPath")
            return false
        }
        val size = extents.sumOf { it.length }
        log("抽取 $isoPath → ${dest.name}（${fmt(size)}）")
        val tmp = File(dest.parentFile, "${dest.name}.part")
        tmp.delete()
        var lastPct = -20
        try {
            img.extract(extents, tmp) { done, total ->
                val pct = (done * 100 / total.coerceAtLeast(1)).toInt()
                if (pct >= lastPct + 20) {
                    lastPct = pct
                    log("  $label  $pct%")
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            log("写入 ${dest.name} 失败：${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        if (tmp.length() != size) {
            log("拷贝不完整：${dest.name} 期望 $size 字节，实际 ${tmp.length()} 字节")
            tmp.delete()
            return false
        }
        dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, true)
            tmp.delete()
        }
        return true
    }

    /** 记录 winboot/ 这套四件套是给哪份镜像备的，避免换镜像后拿旧 wim 走 wimboot。 */
    private const val STAMP = "source.txt"

    /** 读出四件套对应的镜像文件名；没有标记（用户手工放的）返回 null。 */
    fun preparedFrom(dir: File): String? {
        val f = File(dir, STAMP)
        if (!f.isFile) return null
        return runCatching { f.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun fmt(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }
}