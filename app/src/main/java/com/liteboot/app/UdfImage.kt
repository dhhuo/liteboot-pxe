package com.liteboot.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * 极简 UDF 只读解析器（UDF 2.01/2.60，ISO 桥接盘）。
 *
 * 为什么需要它：近年大量 Windows 安装盘（ESD_ISO / 二次封装盘）的 ISO9660 根目录只剩空壳
 * （只有 . 和 ..），真实文件树仅存在于 UDF 分区里。参考实现 netboot-android 用 libudfread
 * （C + JNI），本项目没有 NDK，因此按 ECMA-167 走最短路用纯 Kotlin 解析：
 *
 *   AVDP(扇区 256) → 主卷描述符序列 → 分区描述符(分区起点)
 *                                  → 逻辑卷描述符(块大小 + 文件集描述符位置)
 *   → 文件集描述符(根目录 ICB) → 文件条目(tag 261/266) 的分配描述符 → 目标文件区段
 *
 * 只做「路径查找 + 顺序导出」，不处理扩展属性、流、软链接等。
 */
class UdfImage(file: File) : DiscImage {

    override val kind: String = "UDF"

    private class Node(val name: String, val isDir: Boolean, val icb: Long)

    /** 一个文件条目的解析结果。 */
    private class Entry(
        val isDir: Boolean,
        val length: Long,
        val extents: List<DiscImage.Extent>,
        /** 数据内嵌在文件条目里时（ad_type=3）这里非空。 */
        val embedded: ByteArray? = null,
    )

    private val raf = RandomAccessFile(file, "r")

    private var dbg = ""
    private var lastFe = ""

    private var partStart = 0L
    private var rootIcb = -1L

    private val SECTOR = 2048L

    init {
        parse()
    }

    // ---------- 基础读取 ----------

    private fun u16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun u64(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0..7) v = v or ((b[o + i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    /** 从 [sector] 起读 [count] 个 2048 字节扇区。 */
    private fun sectors(sector: Long, count: Int): ByteArray {
        val buf = ByteArray((SECTOR * count).toInt())
        raf.seek(sector * SECTOR)
        raf.readFully(buf)
        return buf
    }

    // ---------- 卷结构 ----------

    private fun parse() {
        val avdp = sectors(256, 1)
        require(u16(avdp, 0) == 2) { "不是 UDF 镜像（缺少锚点卷描述符）" }
        val vdsLen = u32(avdp, 16)
        val vdsLoc = u32(avdp, 20)
        require(vdsLen in 2048..(4L * 1024 * 1024)) { "UDF 卷描述符序列长度异常：$vdsLen" }

        val vds = sectors(vdsLoc, (vdsLen / SECTOR).toInt().coerceAtLeast(1))
        var fsdLoc = -1L
        var sawLvd = false
        var p = 0
        while (p + 2048 <= vds.size) {
            when (u16(vds, p)) {
                8 -> break                                  // 终止描述符
                5 -> partStart = u32(vds, p + 188)          // 分区描述符：分区起始扇区
                6 -> {                                      // 逻辑卷描述符
                    val lbs = u32(vds, p + 212)
                    require(lbs == 2048L) { "UDF 逻辑块大小 $lbs 不受支持" }
                    fsdLoc = u32(vds, p + 252)              // 逻辑卷内容用途 = 文件集描述符 long_ad
                    sawLvd = true
                }
            }
            p += 2048
        }
        require(partStart > 0) { "UDF 缺少分区描述符" }
        require(sawLvd && fsdLoc >= 0) { "UDF 缺少文件集描述符位置" }

        val fsd = sectors(partStart + fsdLoc, 1)
        require(u16(fsd, 0) == 256) { "UDF 文件集描述符无效（tag=${u16(fsd, 0)}）" }
        rootIcb = u32(fsd, 404)
        require(rootIcb > 0) { "UDF 根目录位置无效" }
    }

    /** 解析 ICB 指向的文件条目。 */
    private fun readEntry(icb: Long): Entry {
        var buf = sectors(partStart + icb, 1)
        val tag = u16(buf, 0)
        require(tag == 261 || tag == 266) { "UDF 文件条目类型异常：$tag（ICB $icb）" }

        val adType = u16(buf, 34) and 0x07
        lastFe = "tag=$tag adType=$adType"
        val isDir = (buf[27].toInt() and 0x07) == 4
        val infoLen = u64(buf, 56)
        val (eaLen, adLen) = if (tag == 261) u32(buf, 168).toInt() to u32(buf, 172).toInt()
        else u32(buf, 208).toInt() to u32(buf, 212).toInt()
        val adOff = (if (tag == 261) 176 else 216) + eaLen

        // 分配描述符表可能跨扇区，补读
        if (adOff + adLen > buf.size) {
            val need = ((adOff + adLen + SECTOR - 1) / SECTOR).toInt()
            buf = sectors(partStart + icb, need)
        }

        if (adType == 3) {
            val end = minOf(adOff + adLen, buf.size)
            return Entry(isDir, infoLen, emptyList(), buf.copyOfRange(adOff, end))
        }

        val step = when (adType) { 0 -> 8; 1 -> 16; 2 -> 20; else -> 16 }
        val posField = when (adType) { 2 -> 12; else -> 4 }
        val out = ArrayList<DiscImage.Extent>()
        var p = adOff
        val end = minOf(adOff + adLen, buf.size)
        while (p + step <= end) {
            val len = u32(buf, p) and 0x3FFFFFFF
            val pos = u32(buf, p + posField)
            if (len > 0) out.add(DiscImage.Extent((partStart + pos) * SECTOR, len))
            p += step
        }
        return Entry(isDir, infoLen, out)
    }

    private fun dataOf(e: Entry): ByteArray {
        e.embedded?.let { return it.copyOf(minOf(it.size.toLong(), e.length).toInt()) }
        val out = ByteArrayOutputStream()
        for (x in e.extents) {
            val n = minOf(x.length, e.length - out.size()).toInt()
            if (n <= 0) break
            raf.seek(x.offset)
            val b = ByteArray(n)
            raf.readFully(b)
            out.write(b)
        }
        return out.toByteArray()
    }

    private fun listDir(icb: Long): List<Node> {
        val e = readEntry(icb)
        val data = dataOf(e)
        dbg = "ICB $icb：$lastFe，数据 ${data.size} B，头部 ${data.take(64).joinToString(" ") { "%02x".format(it) }}"
        val out = ArrayList<Node>()
        var p = 0
        while (p + 38 <= data.size) {
            if (u16(data, p) != 257) break                   // 文件标识描述符
            val ch = data[p + 18].toInt() and 0xFF
            val nameLen = data[p + 19].toInt() and 0xFF
            val childIcb = u32(data, p + 24)
            val iuLen = u16(data, p + 36)
            val ns = p + 38 + iuLen
            if (ns + nameLen > data.size) break
            val next = (ns + nameLen + 3) and 3.inv()        // 记录 4 字节对齐
            if (next <= p) break                             // 防止死循环
            p = next
            // 「..」这一项在部分封装工具里 nameLen 为 0，跳过而不是终止
            if (nameLen == 0) continue
            val comp = data[ns].toInt() and 0xFF
            val raw = data.copyOfRange(ns + 1, ns + nameLen)
            if (ch and 0x08 != 0) continue                    // 父目录项
            val name = if (comp == 16) String(raw, Charsets.UTF_16BE) else String(raw, Charsets.ISO_8859_1)
            if (name.isEmpty() || name == "." || name == "..") continue
            out.add(Node(name, ch and 0x02 != 0, childIcb))
        }
        return out
    }

    // ---------- DiscImage ----------

    override fun find(path: String): List<DiscImage.Extent>? {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var cur = rootIcb
        for ((i, part) in parts.withIndex()) {
            val nodes = try {
                listDir(cur)
            } catch (e: Exception) {
                LogStore.log("UDF 读取目录失败（ICB $cur）：${e.javaClass.simpleName}: ${e.message}")
                return null
            }
            val node = nodes.firstOrNull { it.name.equals(part, true) }
            if (node == null) {
                LogStore.log("UDF 未命中「$part」（共 ${nodes.size} 项：${nodes.take(10).joinToString("、") { it.name }}）；$dbg")
                return null
            }
            if (i == parts.size - 1) {
                val e = readEntry(node.icb)
                if (e.isDir) return null
                if (e.extents.isEmpty() && e.embedded == null) return null
                return e.extents.ifEmpty { listOf(DiscImage.Extent(-1, e.length)) }
            }
            if (!node.isDir) return null
            cur = node.icb
        }
        return null
    }

    /**
     * 递归走一遍 UDF 目录树，返回所有文件路径。
     * HotPE / USM 这类 Ventoy 结构的盘真实文件树在 UDF 里，识别 wim 位置必须先走树。
     */
    override fun walk(maxFiles: Int): List<String> {
        val out = ArrayList<String>()
        fun dfs(icb: Long, prefix: String, depth: Int) {
            if (depth > 6 || out.size >= maxFiles) return
            val nodes = try { listDir(icb) } catch (_: Exception) { return }
            for (n in nodes) {
                if (out.size >= maxFiles) return
                val path = if (prefix.isEmpty()) n.name else "$prefix/${n.name}"
                if (n.isDir) dfs(n.icb, path, depth + 1)
                else if (n.name.isNotEmpty()) out.add(path)
            }
        }
        try { dfs(rootIcb, "", 0) } catch (_: Exception) {}
        return out
    }

    override fun extract(extents: List<DiscImage.Extent>, dest: File, progress: ((Long, Long) -> Unit)?) {
        // 内嵌区段（offset<0）无法按偏移流式读，交给 DiscImage.open 的 Multi 用 ISO 侧或拒绝
        val total = extents.sumOf { it.length }
        val buf = ByteArray(1 shl 20)
        var done = 0L
        dest.outputStream().use { os ->
            for (x in extents) {
                if (x.offset < 0) continue
                raf.seek(x.offset)
                var left = x.length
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

    override fun close() {
        try { raf.close() } catch (_: Exception) {}
    }
}