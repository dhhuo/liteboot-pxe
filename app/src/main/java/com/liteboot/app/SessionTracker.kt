package com.liteboot.app

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 客户端会话记录（跨进程）：root 服务进程负责写，App 负责读。
 *
 * 为什么走文件而不是内存：DHCP/TFTP/HTTP 都跑在 su 拉起的 RootHelper 进程里，
 * App 在另一个进程，只能通过文件交换状态。
 *
 * 文件格式（每行一个客户端，UTF-8）：
 * mac|ip|step|file|done|total|firstMs|lastMs|note
 * step = DHCP / TFTP / HTTP / DONE / FAIL
 */
object SessionTracker {

    private const val MAX_ROWS = 12
    private val lock = Any()
    private val rows = LinkedHashMap<String, Row>()
    private var path: String? = null
    private var lastWriteAt = 0L
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    data class Row(
        var mac: String = "",
        var ip: String = "",
        var step: String = "DHCP",
        var file: String = "",
        var done: Long = 0,
        var total: Long = 0,
        var first: Long = System.currentTimeMillis(),
        var last: Long = System.currentTimeMillis(),
        var note: String = "",
    ) {
        fun line(): String = listOf(
            mac, ip, step, file.replace('|', '/'), done.toString(), total.toString(),
            first.toString(), last.toString(), note.replace('|', '/')
        ).joinToString("|")

        fun clockText(): String = fmt.format(Date(last))

        fun percent(): Int = if (total <= 0) 0 else ((done * 100) / total).toInt().coerceIn(0, 100)

        fun sizeText(v: Long): String = when {
            v >= 1024L * 1024 * 1024 -> "%.1f GB".format(v / 1024.0 / 1024 / 1024)
            v >= 1024L * 1024 -> "%.1f MB".format(v / 1024.0 / 1024)
            v >= 1024 -> "%.0f KB".format(v / 1024.0)
            else -> "$v B"
        }

        fun progressText(): String = when (step) {
            "DONE" -> if (total > 0) "已完成 · ${sizeText(total)}" else "已完成"
            "FAIL" -> note.ifBlank { "失败" }
            "HTTP" -> "HTTP 传输 ${percent()}%（${sizeText(done)}/${sizeText(total)}）"
            "TFTP" -> "TFTP 取文件：$file"
            else -> note.ifBlank { "已分配地址" }
        }
    }

    /** root 进程启动时绑定会话文件，并清掉上次的残留。 */
    fun bind(p: String) {
        synchronized(lock) {
            path = p
            rows.clear()
            try { File(p).delete() } catch (_: Exception) {}
        }
    }

    /** 断开绑定（服务停止时调用，避免下次读到旧状态）。 */
    fun unbind() {
        synchronized(lock) {
            path = null
            rows.clear()
        }
    }

    fun dhcp(mac: String, ip: String, note: String = "已分配地址") = update(mac, ip) { r ->
        r.step = "DHCP"
        r.note = note
        if (ip.isNotBlank()) r.ip = ip
    }

    fun tftp(ip: String, file: String) = update(null, ip) { r ->
        r.step = "TFTP"
        r.file = file
        r.note = "取引导文件"
    }

    fun http(ip: String, file: String, total: Long) = update(null, ip) { r ->
        r.step = "HTTP"
        r.file = file
        r.total = total
        r.done = 0
        r.note = "开始传输"
    }

    fun progress(ip: String, done: Long) = update(null, ip, 1500) { r ->
        r.step = "HTTP"
        r.done = done
    }

    fun done(ip: String, note: String = "已完成") = update(null, ip) { r ->
        r.step = "DONE"
        if (r.total > 0) r.done = r.total
        r.note = note
    }

    fun fail(ip: String, note: String) = update(null, ip) { r ->
        r.step = "FAIL"
        r.note = note
    }

    private fun update(mac: String?, ip: String, minGapMs: Long = 0, block: (Row) -> Unit) {
        synchronized(lock) {
            val key = when {
                !mac.isNullOrBlank() -> mac.lowercase()
                else -> rows.entries.firstOrNull { it.value.ip == ip }?.key ?: "ip:$ip"
            }
            val row = rows.getOrPut(key) { Row(mac = mac ?: "", ip = ip) }
            if (mac != null && row.mac.isBlank()) row.mac = mac
            if (ip.isNotBlank()) row.ip = ip
            block(row)
            row.last = System.currentTimeMillis()
            // 过多的历史客户端只保留最近 12 个
            if (rows.size > MAX_ROWS) {
                val oldest = rows.entries.minByOrNull { it.value.last }?.key
                if (oldest != null) rows.remove(oldest)
            }
            val now = System.currentTimeMillis()
            if (minGapMs == 0L || now - lastWriteAt >= minGapMs) writeLocked()
        }
    }

    private fun writeLocked() {
        val p = path ?: return
        lastWriteAt = System.currentTimeMillis()
        try {
            val text = rows.values.sortedByDescending { it.last }.joinToString("\n") { it.line() }
            File(p).writeText(text, Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    fun snapshot(): List<Row> = synchronized(lock) { rows.values.toList() }

    /** App 侧读取会话文件（读不到返回空）。 */
    fun readFile(p: String): List<Row> {
        val f = File(p)
        if (!f.isFile) return emptyList()
        return try {
            f.readLines(Charsets.UTF_8).mapNotNull { parse(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parse(line: String): Row? {
        val f = line.split("|")
        if (f.size < 9) return null
        return try {
            Row(
                mac = f[0], ip = f[1], step = f[2], file = f[3],
                done = f[4].toLongOrNull() ?: 0, total = f[5].toLongOrNull() ?: 0,
                first = f[6].toLongOrNull() ?: 0, last = f[7].toLongOrNull() ?: 0,
                note = f[8],
            )
        } catch (_: Exception) {
            null
        }
    }
}