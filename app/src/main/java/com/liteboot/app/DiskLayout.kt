package com.liteboot.app

import java.io.File
import java.io.RandomAccessFile

/**
 * 磁盘镜像 / 光盘镜像结构探测。
 *
 * 用途：
 *  1) U 盘模式（USB mass storage）挂载前的校验：非磁盘镜像（qcow2/vmdk/vhdx/动态 vhd、
 *     或没有分区表的裸数据）挂上去机器也认不出来，提前拒掉并给出中文原因；
 *  2) PXE 虚拟磁盘直启（sanboot）前的兼容性判断：镜像里有独立的 Linux 根分区时，
 *     内核通过网络盘拿不到根分区，会在 "Waiting for root device" 卡死，提前提示用户。
 *
 * 实现只读文件头（前 512 字节 + GPT 头 + GPT 分区表 + 光盘卷描述符），
 * 不会把整个镜像读进内存，2 GB 级镜像也是毫秒级。
 */
object DiskLayout {

    const val KIND_ISO = "iso"
    const val KIND_DISK = "disk"
    const val KIND_UNKNOWN = "unknown"

    /** GPT 常见分区类型 GUID（小写无括号）。 */
    private const val GUID_ESP = "c12a7328-f81f-11d2-ba4b-00a0c93ec93b"
    private const val GUID_BIOS_BOOT = "21686148-6449-6e6f-744e-656564454649"
    private const val GUID_LINUX_FS = "0fc63daf-8483-4772-8e79-3d69d8477de4"
    private const val GUID_LINUX_ROOT_X64 = "44479540-f297-41b2-9af7-d131d5f0458a"
    private const val GUID_LINUX_ROOT_ARM = "69dad710-2ce4-4e3c-b16c-21a1d49abed3"
    private const val GUID_MS_DATA = "ebd0a0a2-b9e5-4433-87c0-68b6b72699c7"
    private const val GUID_MS_RESERVED = "e3c9e316-0b5c-4db8-817d-f92df00215ae"
    private const val GUID_MS_RECOVERY = "de94bba4-06d1-4d40-a16a-bfd50179d6ac"

    data class Part(
        val index: Int,
        val typeId: String,      // GPT 用 GUID，MBR 用 "0x07" 这种
        val firstLba: Long,
        val lastLba: Long,
        val name: String,
        val isEsp: Boolean = false,
        val isLinuxRoot: Boolean = false,
        val isBiosBoot: Boolean = false,
        val isWindows: Boolean = false,
    )

    data class Info(
        val ok: Boolean,
        val kind: String,
        /** 面向用户的中文说明：失败原因是拒绝理由，成功时是一句结构摘要。 */
        val detail: String,
        val sizeBytes: Long = 0,
        val totalSectors: Long = 0,
        val isGpt: Boolean = false,
        val parts: List<Part> = emptyList(),
    ) {
        val hasEsp: Boolean get() = parts.any { it.isEsp }
        val hasLinuxRoot: Boolean get() = parts.any { it.isLinuxRoot }
        val hasBiosBoot: Boolean get() = parts.any { it.isBiosBoot }
        val hasWindows: Boolean get() = parts.any { it.isWindows }

        /** 单行摘要，给日志/状态栏用。 */
        fun summary(): String {
            if (!ok) return detail
            return if (kind == KIND_ISO) {
                detail
            } else {
                val p = parts.joinToString("、") { it.name }
                "磁盘镜像 ${gbText(sizeBytes)}，${if (isGpt) "GPT" else "MBR"} 分区：$p"
            }
        }
    }

    private fun gbText(bytes: Long): String =
        if (bytes >= 1024L * 1024 * 1024) String.format("%.2f GB", bytes / 1073741824.0)
        else if (bytes >= 1024L * 1024) String.format("%.1f MB", bytes / 1048576.0)
        else "$bytes B"

    /** 探测镜像。任何异常都转成 ok=false + 中文说明，不抛给调用方。 */
    fun inspect(path: String, cacheDir: File? = null): Info {
        val f = File(path)
        if (!f.isFile) return Info(false, KIND_UNKNOWN, "文件不存在: $path")
        val size = f.length()
        if (size < 4096) return Info(false, KIND_UNKNOWN, "文件太小，不是有效的镜像（$size 字节）")
        return try {
            RandomAccessFile(f, "r").use { raf -> inspectRaf(raf, size) }
        } catch (e: Exception) {
            // Android 分区存储：App 进程对 /storage/emulated/0/Download 等目录可能没有读权限，
            // 而引导进程是 root 能读。这里用 su 把镜像头部抽到缓存再解析（只读几十 KB）。
            val dump = if (cacheDir != null) rootHeaderDump(path, size, cacheDir) else null
            if (dump == null) {
                Info(false, KIND_UNKNOWN, "读取镜像失败: ${e.message}（可尝试把镜像放进 App 私有目录）", size)
            } else {
                try {
                    RandomAccessFile(dump, "r").use { raf -> inspectRaf(raf, size) }
                } catch (e2: Exception) {
                    Info(false, KIND_UNKNOWN, "读取镜像失败: ${e2.message}", size)
                } finally {
                    dump.delete()
                }
            }
        }
    }

    /** 用 su 把头部若干扇区（MBR+GPT 表+光盘卷描述符）和尾部 VHD 页脚抽成临时文件。 */
    private fun rootHeaderDump(path: String, size: Long, cacheDir: File): File? {
        val head = File(cacheDir, "probe_head.bin")
        val tail = File(cacheDir, "probe_tail.bin")
        val q = { s: String -> "'" + s.replace("'", "'\\''") + "'" }
        val headSectors = 64L
        val cmd = "dd if=${q(path)} of=${q(head.absolutePath)} bs=512 count=$headSectors 2>/dev/null; " +
                "dd if=${q(path)} of=${q(tail.absolutePath)} bs=512 skip=${size / 512 - 1} count=1 2>/dev/null; " +
                "chmod 644 ${q(head.absolutePath)} ${q(tail.absolutePath)} 2>/dev/null; echo ok"
        val r = Root.execViaSu(cmd, 15000)
        if (r.output.isBlank() && !head.isFile) return null
        if (!head.isFile || head.length() < 4096) return null
        // 把尾扇区拼到头部文件后面会破坏 GPT 解析，所以只处理头部；
        // 定长 VHD 的识别在无权限场景下退化为「按 MBR/GPT 判断」，可接受。
        tail.delete()
        return head
    }

    private fun inspectRaf(raf: RandomAccessFile, size: Long): Info {
        run {
            run {
                // 1) 先排除虚拟化容器格式（头部魔数）
                val head = ByteArray(512)
                raf.seek(0)
                val hn = raf.read(head)
                if (hn >= 4) {
                    val qcow = head[0] == 0x51.toByte() && head[1] == 0x46.toByte() &&
                            head[2] == 0x49.toByte() && head[3] == 0xFB.toByte()   // QFI\xfb
                    if (qcow) return Info(false, KIND_UNKNOWN, "这是 QCOW2 虚拟盘，需要先用 qemu-img convert 转成 .img 原始镜像", size)
                    val vmdk = head[0] == 0x4B.toByte() && head[1] == 0x44.toByte() &&
                            head[2] == 0x4D.toByte() && head[3] == 0x56.toByte()   // KDMV
                    if (vmdk) return Info(false, KIND_UNKNOWN, "这是 VMDK 虚拟盘，请先转成 .img 原始镜像", size)
                }
                if (hn >= 8 && String(head, 0, 8, Charsets.US_ASCII) == "vhdxfile") {
                    return Info(false, KIND_UNKNOWN, "VHDX 动态盘不支持，请转成 .img 原始镜像", size)
                }
                // 动态 VHD：文件尾有 "conectix" 且类型是 dynamic/differencing
                if (hasVhdFooter(raf, size) && vhdFooterIsDynamic(raf, size)) {
                    return Info(false, KIND_UNKNOWN, "动态 VHD 不支持，请用定长 VHD 或转成 .img", size)
                }

                // 2) 光盘：ISO9660（CD001 @ sector16 type1）或 UDF（NSR02/NSR03 @ sector16..31）
                val optical = inspectOptical(raf, size)
                if (optical != null) return optical

                // 3) 磁盘：MBR(0x55AA) + 可选 GPT
                val info = inspectDisk(raf, size, head, hn)
                if (info != null) return info

                return Info(false, KIND_UNKNOWN, "未找到 MBR/GPT 分区表，也不是 ISO/UDF 光盘镜像", size)
            }
        }
    }

    // ===== 光盘 =====

    private fun inspectOptical(raf: RandomAccessFile, size: Long): Info? {
        // 卷描述符从第 16 扇区（2048 字节/扇区）开始，最多 32 个
        val buf = ByteArray(2048)
        var isIso = false
        var udf = ""
        for (sec in 16..31) {
            if ((sec + 1L) * 2048 > size) break
            raf.seek(sec * 2048L)
            val n = readFully(raf, buf, 2048)
            if (n < 2048) break
            val id = String(buf, 1, 5, Charsets.US_ASCII)
            if (id == "CD001") isIso = true
            if (id == "BEA01" || id == "NSR02" || id == "NSR03" || id == "TEA01") {
                if (id == "NSR02" || id == "NSR03") udf = id
            }
        }
        if (!isIso && udf.isEmpty()) return null
        if (size % 2048L != 0L) {
            return Info(false, KIND_ISO, "光盘镜像长度不是 2048 的整数倍，挂载为光驱可能在末段读失败", size)
        }
        val kindText = when {
            isIso && udf.isNotEmpty() -> "ISO9660 + UDF 光盘镜像"
            isIso -> "ISO9660 光盘镜像"
            else -> "UDF 光盘镜像"
        }
        return Info(true, KIND_ISO, kindText, size, size / 2048L)
    }

    // ===== 磁盘 =====

    private fun inspectDisk(raf: RandomAccessFile, size: Long, head: ByteArray, hn: Int): Info? {
        if (hn < 512) return null
        val sig = (head[510].toInt() and 0xFF) == 0x55 && (head[511].toInt() and 0xFF) == 0xAA
        if (!sig) return null

        // MBR 分区项
        val mbrParts = ArrayList<Part>()
        var protective = false
        for (i in 0 until 4) {
            val o = 446 + i * 16
            val type = head[o + 4].toInt() and 0xFF
            if (type == 0) continue
            if (type == 0xEE) { protective = true; continue }
            val first = readU32LE(head, o + 8).toLong() and 0xFFFFFFFFL
            val count = readU32LE(head, o + 12).toLong() and 0xFFFFFFFFL
            val last = first + count - 1
            mbrParts.add(mbrPart(i + 1, type, first, last))
        }

        if (protective) {
            val gpt = inspectGpt(raf, size)
                ?: return Info(false, KIND_DISK, "检测到 GPT 保护性 MBR，但 GPT 头校验失败（镜像可能被截断）", size, size / 512)
            return gpt
        }
        if (mbrParts.isEmpty()) return null

        // 分区范围必须落在文件内，否则说明镜像不完整
        val total = size / 512
        for (p in mbrParts) {
            if (p.firstLba < 0 || p.lastLba >= total) {
                return Info(false, KIND_DISK, "MBR 分区 ${p.index} 越界（分区末扇区 ${p.lastLba} ≥ 镜像总扇区 $total），镜像可能被截断", size, total, false, mbrParts)
            }
        }
        val desc = mbrParts.joinToString("、") { "#${it.index} ${it.name}" }
        return Info(true, KIND_DISK, "MBR 磁盘镜像 ${gbText(size)}，分区：$desc", size, total, false, mbrParts)
    }

    private fun mbrPart(index: Int, type: Int, first: Long, last: Long): Part {
        val (name, linux, win) = when (type) {
            0x83 -> Triple("Linux 数据/根分区(0x83)", true, false)
            0x82 -> Triple("Linux swap(0x82)", false, false)
            0xEF -> Triple("EFI 系统分区(0xEF)", false, false)
            0x07 -> Triple("NTFS/ExFAT(0x07)", false, true)
            0x0B, 0x0C, 0x0E -> Triple("FAT32(0x0${"%X".format(type)})", false, false)
            0x05, 0x0F, 0x85 -> Triple("扩展分区", false, false)
            0xEE -> Triple("GPT 保护分区", false, false)
            else -> Triple("类型 0x${"%02X".format(type)}", false, false)
        }
        return Part(index, "0x%02X".format(type), first, last, name, isLinuxRoot = linux, isWindows = win)
    }

    private fun inspectGpt(raf: RandomAccessFile, size: Long): Info? {
        val hdr = ByteArray(512)
        raf.seek(512)
        if (readFully(raf, hdr, 512) < 92) return null
        if (String(hdr, 0, 8, Charsets.US_ASCII) != "EFI PART") return null
        val headerSize = readU32LE(hdr, 12)
        if (headerSize < 92 || headerSize > 512) return null
        val entryLba = readU64LE(hdr, 72)
        val entryCount = readU32LE(hdr, 80)
        val entrySize = readU32LE(hdr, 84)
        if (entryCount <= 0 || entrySize < 128 || entrySize > 4096) return null
        val tableBytes = entryCount.toLong() * entrySize
        if (entryLba * 512 + tableBytes > size) return null

        val table = ByteArray(tableBytes.toInt())
        raf.seek(entryLba * 512)
        if (readFully(raf, table, table.size) < table.size) return null

        val parts = ArrayList<Part>()
        val total = size / 512
        for (i in 0 until entryCount) {
            val o = i * entrySize
            val guid = guidAt(table, o)
            if (guid == "00000000-0000-0000-0000-000000000000") continue
            val first = readU64LE(table, o + 32)
            val last = readU64LE(table, o + 40)
            val name = utf16Name(table, o + 56, 72)
            if (last >= total || first < 1 || last < first) {
                return Info(false, KIND_DISK, "GPT 分区 ${i + 1} 越界（${first}..${last}，镜像总扇区 $total），镜像可能被截断", size, total, true)
            }
            parts.add(gptPart(i + 1, guid, first, last, name))
        }
        if (parts.isEmpty()) return Info(false, KIND_DISK, "GPT 分区表里没有任何分区", size, total, true)
        val desc = parts.joinToString("、") { "#${it.index} ${it.name}" }
        val flags = buildList {
            if (parts.any { it.isEsp }) add("含 ESP")
            if (parts.any { it.isBiosBoot }) add("含 BIOS boot")
        }.joinToString("，")
        val tail = if (flags.isEmpty()) "" else "（$flags）"
        return Info(true, KIND_DISK, "GPT 磁盘镜像 ${gbText(size)}$tail，分区：$desc", size, total, true, parts)
    }

    private fun gptPart(index: Int, guid: String, first: Long, last: Long, name: String): Part {
        val (label, linux, win, esp, bios) = when (guid) {
            GUID_ESP -> quint("EFI 系统分区", false, false, true, false)
            GUID_BIOS_BOOT -> quint("BIOS 引导分区", false, false, false, true)
            GUID_LINUX_FS, GUID_LINUX_ROOT_X64, GUID_LINUX_ROOT_ARM -> quint("Linux 数据/根分区", true, false, false, false)
            GUID_MS_RESERVED -> quint("MS 保留分区", false, true, false, false)
            GUID_MS_RECOVERY -> quint("Windows 恢复分区", false, true, false, false)
            GUID_MS_DATA -> quint("Microsoft 基本数据(NTFS)", false, true, false, false)
            else -> quint("分区", false, false, false, false)
        }
        val shown = if (name.isNotBlank()) "$label「$name」" else label
        return Part(index, guid, first, last, shown, isEsp = esp, isLinuxRoot = linux, isBiosBoot = bios, isWindows = win)
    }

    private fun quint(a: String, linux: Boolean, win: Boolean, esp: Boolean, bios: Boolean) =
        Quint(a, linux, win, esp, bios)

    private data class Quint(val label: String, val linux: Boolean, val win: Boolean, val esp: Boolean, val bios: Boolean)

    // ===== 小工具 =====

    private fun readFully(raf: RandomAccessFile, buf: ByteArray, len: Int): Int {
        var off = 0
        while (off < len) {
            val n = raf.read(buf, off, len - off)
            if (n <= 0) break
            off += n
        }
        return off
    }

    private fun readU32LE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun readU64LE(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }

    /** GPT GUID：前 3 段小端。 */
    private fun guidAt(b: ByteArray, o: Int): String {
        val d1 = readU32LE(b, o).toLong() and 0xFFFFFFFFL
        val d2 = ((b[o + 4].toInt() and 0xFF) or ((b[o + 5].toInt() and 0xFF) shl 8))
        val d3 = ((b[o + 6].toInt() and 0xFF) or ((b[o + 7].toInt() and 0xFF) shl 8))
        val sb = StringBuilder()
        sb.append(String.format("%08x-%04x-%04x-", d1, d2, d3))
        for (i in 8 until 16) {
            sb.append(String.format("%02x", b[o + i]))
            if (i == 9) sb.append('-')
        }
        return sb.toString()
    }

    private fun utf16Name(b: ByteArray, o: Int, len: Int): String {
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < len) {
            val c = ((b[o + i].toInt() and 0xFF) or ((b[o + i + 1].toInt() and 0xFF) shl 8))
            if (c == 0) break
            sb.append(c.toChar())
            i += 2
        }
        return sb.toString()
    }

    private fun hasVhdFooter(raf: RandomAccessFile, size: Long): Boolean {
        if (size < 512) return false
        val b = ByteArray(512)
        raf.seek(size - 512)
        if (readFully(raf, b, 512) < 512) return false
        return String(b, 0, 8, Charsets.US_ASCII) == "conectix"
    }

    /** VHD 尾部的 disk type：2=固定、3=动态、4=差分。 */
    private fun vhdFooterIsDynamic(raf: RandomAccessFile, size: Long): Boolean {
        val b = ByteArray(512)
        raf.seek(size - 512)
        if (readFully(raf, b, 512) < 512) return false
        val type = readU32LE(b, 60)
        return type == 3 || type == 4
    }
}