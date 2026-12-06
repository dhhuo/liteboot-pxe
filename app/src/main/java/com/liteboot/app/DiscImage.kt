package com.liteboot.app

import java.io.Closeable
import java.io.File

/**
 * 光盘镜像的只读「按路径取文件」抽象。
 *
 * Windows 安装盘有两种常见布局：
 *  1. ISO9660（老盘 / 大多数微软官方 MCT 盘）：文件名在 ISO9660 目录树里，形如 BOOTMGR、BCD。
 *  2. UDF（近年大量 ESD_ISO / 二次封装的盘，ISO9660 根目录只剩空壳，真数据在 UDF 分区里）。
 * 参考 netboot-android 的做法（它直接编 libudfread），本机没有 NDK，这里用纯 Kotlin 解析。
 *
 * [open] 会同时尝试两种解析器，find 时按顺序命中，因此对两种盘都适用。
 */
interface DiscImage : Closeable {
    /** 文件在镜像中的一段连续区间（>4GB 文件会有多段）。 */
    data class Extent(val offset: Long, val length: Long)

    /** 识别到的文件系统类型，用于日志。 */
    val kind: String

    /** 解析过程中的补充信息（某个解析器为何失败等）。 */
    val notes: String get() = ""

    /** 按 / 分隔路径查找（大小写不敏感），返回所有区段。 */
    fun find(path: String): List<Extent>?

    /**
     * 递归列出镜像里的全部文件路径（形如 `HotPE/Boot.wim`，不含目录项）。
     *
     * 标准 Windows 安装盘的路径是固定的，`find("sources/boot.wim")` 就够；
     * 但第三方 PE（微PE / HotPE / USM / FirPE）各自把 wim 放在 `WEPE\WEPE64.WIM`、
     * `HotPE\Boot.wim`、`BOOT\USM1PE6F.WIM` 之类的位置，光靠固定路径识别不出来，
     * 只能先把目录树走一遍再按名字挑。
     */
    fun walk(maxFiles: Int = 4096): List<String> = emptyList()

    /** 把若干区段顺序写出到 dest。 */
    fun extract(extents: List<Extent>, dest: File, progress: ((Long, Long) -> Unit)? = null)

    companion object {
        fun open(file: File): DiscImage {
            val list = ArrayList<DiscImage>()
            val notes = ArrayList<String>()
            runCatching { list.add(IsoImage(file)) }
                .onFailure { notes.add("ISO9660: ${it.message}") }
            runCatching { list.add(UdfImage(file)) }
                .onFailure { notes.add("UDF: ${it.message}") }
            if (list.isEmpty()) throw IllegalArgumentException(notes.joinToString("；"))
            return if (list.size == 1) list[0] else Multi(file, list, notes.joinToString("；"))
        }

        private class Multi(private val file: File, val parts: List<DiscImage>, private val info: String) : DiscImage {
            override val kind: String get() = parts.joinToString("+") { it.kind }
            override val notes: String get() = info

            override fun find(path: String): List<Extent>? {
                var err: Throwable? = null
                for (p in parts) {
                    try {
                        val r = p.find(path)
                        if (!r.isNullOrEmpty()) return r
                    } catch (t: Throwable) {
                        if (err == null) err = t
                    }
                }
                if (err != null) {
                    throw IllegalStateException("${err.javaClass.simpleName}: ${err.message}", err)
                }
                return null
            }

            override fun walk(maxFiles: Int): List<String> {
                for (p in parts) {
                    val r = runCatching { p.walk(maxFiles) }.getOrNull()
                    if (!r.isNullOrEmpty()) return r
                }
                return emptyList()
            }

            override fun extract(extents: List<Extent>, dest: File, progress: ((Long, Long) -> Unit)?) {
                // 区段来自哪个解析器都无所谓：都是镜像内的绝对字节偏移
                parts[0].extract(extents, dest, progress)
            }

            override fun close() {
                parts.forEach { runCatching { it.close() } }
            }
        }
    }
}