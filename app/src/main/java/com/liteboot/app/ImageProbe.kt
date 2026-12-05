package com.liteboot.app

import java.io.File
import java.io.RandomAccessFile

/**
 * 镜像预检：只看文件头，判断「这是什么盘、能不能 PXE 直启、要不要改 U 盘模式」。
 *
 * 不解析完整分区表，只读前 36 KB（ISO9660 的描述符在 0x8001，GPT 头在 512），
 * 代价是几毫秒，可以在镜像列表里逐行调用。
 */
object ImageProbe {

    data class Result(val summary: String, val usbOnly: Boolean)

    fun inspect(f: File): Result? {
        if (!f.isFile || f.length() < 1024) return null
        val head = try {
            RandomAccessFile(f, "r").use { raf ->
                val n = minOf(raf.length(), 0x9000L).toInt()
                val b = ByteArray(n)
                raf.readFully(b)
                b
            }
        } catch (_: Exception) {
            return null
        }
        return parse(head)
    }

    private fun parse(b: ByteArray): Result? {
        // ISO9660：0x8001 处是 "CD001"
        if (b.size > 0x8006 && ascii(b, 0x8001, 5) == "CD001") {
            return Result("ISO9660 光盘镜像 · 可 PXE 直启（Windows 安装盘会自动走 wimboot）", false)
        }
        // GPT：LBA1 处是 "EFI PART"
        if (b.size > 520 && ascii(b, 512, 8) == "EFI PART") {
            val esp = hasEsp(b)
            return if (esp) Result("GPT 磁盘 · 含 ESP 分区 · UEFI 可直启", false)
            else Result("GPT 磁盘 · 无 ESP 分区 · 建议用 U 盘模式", true)
        }
        // MBR：446 起 4 个 16 字节分区项
        if (b.size >= 512 && (b[510].toInt() and 0xFF) == 0x55 && (b[511].toInt() and 0xFF) == 0xAA) {
            var linux = false
            var ntfs = false
            var bootable = false
            var fat = false
            var any = false
            for (i in 0 until 4) {
                val off = 446 + i * 16
                val type = b[off + 4].toInt() and 0xFF
                val start = le32(b, off + 8)
                val len = le32(b, off + 12)
                if (type == 0x00 || len == 0L) continue
                any = true
                if ((b[off].toInt() and 0x80) != 0) bootable = true
                when (type) {
                    0x83, 0x8E -> linux = true
                    0x07, 0x17 -> ntfs = true
                    0x0B, 0x0C, 0x01, 0x04, 0x06, 0x0E -> fat = true
                }
                if (start < 0 || len < 0) continue
            }
            if (!any) return Result("未找到分区表 · 不是可启动磁盘镜像", true)
            val bits = ArrayList<String>()
            if (bootable) bits.add("有活动分区")
            if (ntfs) bits.add("NTFS")
            if (fat) bits.add("FAT")
            if (linux) bits.add("Linux 根分区")
            val head2 = bits.joinToString(" · ").ifBlank { "MBR" }
            return if (linux) {
                // 完整 Linux 系统：内核启动后拿不到 sanboot 的网络盘，会停在 Waiting for root device
                Result("MBR 磁盘 · $head2 · 完整系统建议用 U 盘模式", true)
            } else {
                Result("MBR 磁盘 · $head2 · 可尝试 PXE 直启", false)
            }
        }
        return Result("未识别分区表 · 可能不是磁盘镜像", true)
    }

    /** GPT 分区项里找 ESP（类型 GUID C12A7328-F81F-11D2-BA4B-00A0C93EC93B）。 */
    private fun hasEsp(b: ByteArray): Boolean {
        if (b.size < 1024) return false
        val entryLba = le32(b, 512 + 72)
        val count = le32(b, 512 + 80).toInt().coerceIn(0, 128)
        val entrySize = le32(b, 512 + 84).toInt()
        if (entrySize < 128 || entryLba <= 0) return false
        // 分区项一般在 LBA2（偏移 1024），头里只读了 36 KB，够前 20 项
        val base = 1024
        for (i in 0 until count) {
            val off = base + i * entrySize
            if (off + 16 > b.size) break
            val guid = String(b, off, 16, Charsets.US_ASCII)
            val a = b[off].toInt() and 0xFF
            val b0 = b[off + 1].toInt() and 0xFF
            // C12A7328-F81F-11D2 = EFI System Partition（小端字节序 28 73 2A C1 1F F8 D2 11）
            if (a == 0x28 && b0 == 0x73 && (b[off + 2].toInt() and 0xFF) == 0x2A &&
                (b[off + 3].toInt() and 0xFF) == 0xC1
            ) return true
        }
        return false
    }

    private fun ascii(b: ByteArray, off: Int, len: Int): String {
        if (off + len > b.size) return ""
        return String(b, off, len, Charsets.US_ASCII)
    }

    private fun le32(b: ByteArray, off: Int): Long {
        if (off + 4 > b.size) return 0
        return (b[off].toLong() and 0xFF) or
                ((b[off + 1].toLong() and 0xFF) shl 8) or
                ((b[off + 2].toLong() and 0xFF) shl 16) or
                ((b[off + 3].toLong() and 0xFF) shl 24)
    }
}