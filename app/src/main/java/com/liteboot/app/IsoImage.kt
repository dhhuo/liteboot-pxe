package com.liteboot.app

import java.io.File
import java.io.RandomAccessFile

/** 让本文件里直接写 Extent 也能指到 DiscImage.Extent。 */
private typealias Extent = DiscImage.Extent

/**
 * 极简 ISO9660 只读解析器：只做「按路径把文件从镜像里抠出来」这一件事。
 *
 * Windows 安装盘是 ISO9660 + Joliet + UDF 混合结构，这里读主卷描述符（PVD）里的
 * ISO9660 目录树即可（文件名形如 BOOTMGR / BCD，带 ;1 版本号）。
 * 之所以自己解析而不挂载：Android 上 `mount -t iso9660 -o loop` 不可用（历史结论）。
 *
 * 用法：
 *   IsoImage(File("Windows.iso")).use { img ->
 *       val extents = img.find("sources/boot.wim") ?: return
 *       img.extract(extents, File("boot.wim"))
 *   }
 */
class IsoImage(file: File) : DiscImage {

    override val kind: String = "ISO9660"

    private class Rec(
        val name: String,
        val offset: Long,
        val length: Long,
        val dir: Boolean,
        val more: Boolean,
    )

    private val raf = RandomAccessFile(file, "r")
    private val sector = 2048L

    /** 主卷描述符（PVD，类型 1）所在的扇区号。 */
    private val pvdSector: Long

    init {
        val vd = ByteArray(sector.toInt())
        var found = -1L
        // 卷描述符从 16 号扇区开始连续排列，逐个找类型 1（PVD）；标识 "CD001" 在偏移 1..5
        for (s in 16L..40L) {
            raf.seek(s * sector)
            if (raf.read(vd) < 7) break
            val magic = String(vd, 1, 5, Charsets.US_ASCII)
            if (magic != "CD001") break
            if ((vd[0].toInt() and 0xFF) == 1) { found = s; break }
        }
        require(found >= 0) { "不是 ISO9660 镜像（缺少主卷描述符）" }
        pvdSector = found
    }

    override fun close() {
        try { raf.close() } catch (_: Exception) {}
    }

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)

    /** PVD 偏移 156 处是根目录记录（34 字节）。 */
    private fun rootRec(): Rec {
        val b = ByteArray(34)
        raf.seek(pvdSector * sector + 156)
        raf.readFully(b)
        return Rec("", u32(b, 2) * sector, u32(b, 10), true, false)
    }

    private fun readRecords(offset: Long, length: Long): List<Rec> {
        if (length <= 0) return emptyList()
        val size = minOf(length, 32L * 1024 * 1024).toInt()
        val buf = ByteArray(size)
        raf.seek(offset)
        raf.readFully(buf)
        val out = ArrayList<Rec>()
        var p = 0
        while (p + 33 < buf.size) {
            val len = buf[p].toInt() and 0xFF
            if (len == 0) {
                // 记录不跨扇区：长度 0 表示本扇区剩余空间全是填充
                p = ((p / sector.toInt()) + 1) * sector.toInt()
                continue
            }
            if (p + len > buf.size) break
            val lba = u32(buf, p + 2)
            val dataLen = u32(buf, p + 10)
            val flags = buf[p + 25].toInt() and 0xFF
            val nameLen = buf[p + 32].toInt() and 0xFF
            val raw = String(buf, p + 33, nameLen, Charsets.US_ASCII)
            p += len
            if (nameLen <= 1) continue                        // "." 与 ".."
            val name = raw.substringBefore(';').trimEnd('.')  // 去掉 ;1 版本号与结尾点
            if (name.isEmpty()) continue
            out.add(Rec(name, lba * sector, dataLen, flags and 0x02 != 0, flags and 0x80 != 0))
        }
        return out
    }

    /** 按 / 分隔路径查找，大小写不敏感；返回文件的所有区段。 */
    override fun find(path: String): List<Extent>? {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var cur = rootRec()
        for ((i, part) in parts.withIndex()) {
            if (!cur.dir) return null
            val recs = readRecords(cur.offset, cur.length)
            val idx = recs.indexOfFirst { it.name.equals(part, true) }
            if (idx < 0) return null
            if (i == parts.size - 1) {
                val out = ArrayList<Extent>()
                var j = idx
                out.add(Extent(recs[j].offset, recs[j].length))
                // flags bit7 = 该文件还有后续区段（>4GB 文件）
                while (recs[j].more && j + 1 < recs.size) {
                    j++
                    out.add(Extent(recs[j].offset, recs[j].length))
                }
                return out
            }
            cur = recs[idx]
        }
        return null
    }

    /**
     * 递归走一遍 ISO9660 目录树，返回所有文件路径（`BOOT/USM1PE6F.WIM` 这种形式）。
     * 只用于识别第三方 PE 把 wim 放在了哪里，对目录层级和总量都设了上限，避免异常盘把内存吃光。
     */
    override fun walk(maxFiles: Int): List<String> {
        val out = ArrayList<String>()
        fun dfs(rec: Rec, prefix: String, depth: Int) {
            if (depth > 6 || out.size >= maxFiles) return
            val recs = try { readRecords(rec.offset, rec.length) } catch (_: Exception) { return }
            for (r in recs) {
                if (out.size >= maxFiles) return
                val path = if (prefix.isEmpty()) r.name else "$prefix/${r.name}"
                if (r.dir) dfs(r, path, depth + 1) else out.add(path)
            }
        }
        try { dfs(rootRec(), "", 0) } catch (_: Exception) {}
        return out
    }

    /** 把若干区段顺序写出到 dest，progress(done, total) 用于进度回调。 */
    override fun extract(extents: List<Extent>, dest: File, progress: ((Long, Long) -> Unit)?) {
        val total = extents.sumOf { it.length }
        val buf = ByteArray(1 shl 20)
        var done = 0L
        dest.outputStream().use { os ->
            for (e in extents) {
                raf.seek(e.offset)
                var left = e.length
                while (left > 0) {
                    val n = minOf(buf.size.toLong(), left).toInt()
                    raf.readFully(buf, 0, n)
                    os.write(buf, 0, n)
                    left -= n
                    done += n
                    progress?.invoke(done, total)
                }
            }
        }
    }
}