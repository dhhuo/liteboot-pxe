package com.liteboot.app

import java.util.concurrent.CopyOnWriteArrayList

/** 环形日志存储，供服务写入、UI 订阅展示。 */
object LogStore {
    private const val MAX = 600
    private const val MAX_FILE = 2 * 1024 * 1024
    private val entries = java.util.ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val lock = Any()

    /** 同步落一份到文件（files/app.log），无 root 也能用 run-as 读到，便于排查。 */
    @Volatile
    var file: java.io.File? = null

    fun log(msg: String) {
        val line = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}] $msg"
        synchronized(lock) {
            entries.addLast(line)
            while (entries.size > MAX) entries.removeFirst()
            file?.let { f ->
                try {
                    if (f.length() > MAX_FILE) f.writeText("")
                    f.appendText(line + "\n")
                } catch (_: Exception) {}
            }
        }
        listeners.forEach { it(line) }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }

    fun snapshot(): List<String> = synchronized(lock) { entries.toList() }

    fun subscribe(fn: (String) -> Unit): () -> Unit {
        listeners.add(fn)
        return { listeners.remove(fn) }
    }
}
