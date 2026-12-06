package com.liteboot.app

import java.io.File

/**
 * 镜像类型探测：判断一个 ISO 能不能走 PXE 引导。
 *
 * 实测结论（决定了这里的判定规则）：
 *  - 微PE 这类「单 wim 自包含」PE：把 wim 抽出来配微软引导三件套即可用 wimboot 引导；
 *  - HotPE / USM 这类 **Ventoy 结构**盘：ISO 根目录有 `ventoy.dat`（还有 GRLDR / EZBOOT），
 *    启动链依赖 Ventoy 自己的 stage2 helper 和私有分区。iPXE 的 sanboot 只是把 ISO 当普通光盘挂上，
 *    虚拟机停在 `Registered SAN device 0x00 / Booting from SAN device 0x00 / Missing helper.`；
 *    硬抽 wim 也没用——HotPE 的 Boot.wim 其实是完整 Windows 11 企业版镜像（解压 1.74GB），
 *    不是精简 PE，配微软 BCD 起会纯黑屏，配它自带 BCD 会 0xc000000f。
 *
 * 所以对 Ventoy 盘应该提前识别、明确告诉用户换路线，而不是让它黑屏或卡在 sanboot。
 */
object PeProbe {

    /** 光驱（U盘模式）受内核限制的单个 ISO 上限。 */
    const val CDROM_LIMIT = 1151999L * 2048L   // ≈2.36GB

    data class Result(
        /** 是否 Ventoy 结构盘：PXE 基本无解。 */
        val ventoy: Boolean,
        /** 是否看起来是 Windows / WinPE 类镜像（有 wim）。 */
        val hasWim: Boolean,
        /** 人话说明，写日志用。 */
        val note: String,
    )

    /** 快速看根目录，不做全盘遍历（大 ISO 也能秒回）。 */
    fun inspect(iso: File): Result {
        if (!iso.isFile) return Result(false, false, "镜像不可读")
        val img = try {
            DiscImage.open(iso)
        } catch (e: Exception) {
            return Result(false, false, "镜像无法解析：${e.message}")
        }
        try {
            val root = runCatching { img.walk(512) }.getOrDefault(emptyList())
                .map { it.substringBefore('/').lowercase() }
                .toSet()
            val ventoyDat = root.contains("ventoy.dat") || exists(img, "ventoy.dat")
            val grldr = root.contains("grldr") || exists(img, "grldr")
            val ezBoot = root.contains("ezboot") || exists(img, "ezboot")
            // Ventoy 盘一定带 ventoy.dat；老式合盘（EZBOOT + GRLDR）同样无法直接 sanboot
            val ventoy = ventoyDat || (grldr && ezBoot)
            val hasWim = root.any { it.endsWith(".wim") } ||
                exists(img, "sources/boot.wim") || exists(img, "boot/boot.wim")
            return when {
                ventoyDat -> Result(true, hasWim, "Ventoy 结构盘（根目录有 ventoy.dat）：PXE 无法直接引导")
                ventoy -> Result(true, hasWim, "合盘结构（GRLDR + EZBOOT）：PXE 无法直接引导")
                hasWim -> Result(false, true, "含 wim，可尝试 wimboot")
                else -> Result(false, false, "无 wim，按 ISO 直挂尝试 sanboot")
            }
        } finally {
            runCatching { img.close() }
        }
    }

    private fun exists(img: DiscImage, path: String): Boolean =
        runCatching { !img.find(path).isNullOrEmpty() }.getOrDefault(false)
}