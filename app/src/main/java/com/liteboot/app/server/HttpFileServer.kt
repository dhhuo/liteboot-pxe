package com.liteboot.app.server

import com.liteboot.app.SessionTracker
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap

/**
 * 轻量 HTTP 文件服务器（TCP）。
 *
 * 关键点（都是被真实客户端坑出来的）：
 *  1. 必须把整个请求头读完再响应。只读请求行就 close() 时，接收缓冲里残留的
 *     请求头会让内核发 RST 而不是 FIN，对端会丢掉还没读走的响应体 ——
 *     表现就是「HTTP 200 但 body 只有几 KB」或 0 字节。
 *  2. 必须支持 Range（206）。iPXE 的 wimboot 会按偏移反复读 WIM 头，
 *     不支持 Range 时 500 MB 的 boot.wim 会失败或反复整包重下。
 *  3. 只服务显式注册的文件 + 目录挂载，且做 canonical 校验防 ../ 穿越。
 */
class HttpFileServer(
    private val port: Int,
    private val scriptProvider: () -> String,
    private val log: (String) -> Unit,
) {
    private val files = ConcurrentHashMap<String, File>()  // urlName -> file
    private val slots = java.util.concurrent.Semaphore(2)  // 最多 2 路并发传输，防止多台客户端拖死手机
    private val mounts = ConcurrentHashMap<String, File>() // urlPrefix (如 /tools) -> directory
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    private var acceptThread: Thread? = null

    fun start() {
        running = true
        acceptThread = Thread(::acceptLoop, "pxe-http").also { it.start() }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        acceptThread?.join(1200)
    }

    fun register(urlName: String, file: File) {
        files[urlName] = file
    }

    /**
     * 挂载一个目录树到 URL 前缀（如 "/tools"）。
     * 用于「工具与诊断」菜单：用户把脚本/内核放进手机目录，iPXE 直接按
     * http://<ip>:<port>/tools/<子目录>/<文件> 取用，无需逐个注册。
     * 访问时做 canonical 路径校验，阻止 ../ 穿越。
     */
    fun mount(prefix: String, dir: File) {
        mounts[prefix] = dir
    }

    fun clear() { files.clear() }

    private fun acceptLoop() {
        try {
            serverSocket = ServerSocket(port)
            log("HTTP 已监听 0.0.0.0:$port")
        } catch (e: Exception) {
            log("HTTP 启动失败: ${e.message}")
            running = false
            return
        }
        while (running) {
            try {
                val sock = serverSocket!!.accept()
                Thread { handle(sock) }.start()
            } catch (e: SocketException) {
                // socket closed
            } catch (e: Exception) {
                if (running) log("HTTP 接受连接异常: ${e.message}")
            }
        }
    }

    private class Request(val path: String, val method: String, val range: LongRange?)

    private fun handle(sock: Socket) {
        sock.soTimeout = 30000
        if (!slots.tryAcquire()) {
            log("HTTP: 并发已满（最多 2 路），拒绝 ${sock.inetAddress.hostAddress}")
            try {
                val u = sock.getOutputStream()
                u.write(
                    ("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n" +
                        "Retry-After: 5\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
                )
                u.flush()
                try { sock.shutdownOutput() } catch (_: Exception) {}
            } catch (_: Exception) {}
            try { sock.close() } catch (_: Exception) {}
            return
        }
        try {
            val input = sock.getInputStream()
            val req = parseRequest(input) ?: return
            if (req.method != "HEAD") log("HTTP: 连接 ${sock.inetAddress.hostAddress} → ${req.method} ${req.path}${req.range?.let { " range=$it" } ?: ""}")
            val os = sock.getOutputStream()
            dispatch(sock, os, req)
            try { os.flush() } catch (_: Exception) {}
            // 全部请求头已读完，正常 shutdown 只会发 FIN，不会再 RST
            try { sock.shutdownOutput() } catch (_: Exception) {}
        } catch (_: Exception) {
            // 客户端断开
        } finally {
            slots.release()
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun dispatch(sock: Socket, os: OutputStream, req: Request) {
        val headOnly = req.method == "HEAD"
        val p = req.path.substringBefore('?')
        when {
            p == "/ipxe/boot.ipxe" -> {
                val body = scriptProvider().toByteArray(Charsets.UTF_8)
                sendBytes(os, 200, "text/plain; charset=utf-8", body, headOnly)
                log("HTTP: 下发引导脚本 boot.ipxe")
            }
            p == "/" || p == "/index.html" -> {
                sendBytes(os, 200, "text/plain; charset=utf-8", indexPage().toByteArray(Charsets.UTF_8), headOnly)
            }
            p.startsWith("/images/") -> {
                val name = decodeUrl(p.removePrefix("/images/"))
                val file = files[name]
                if (file != null && file.isFile) {
                    serveFile(os, file, name, req.range, headOnly, sock.inetAddress.hostAddress ?: "")
                }
                else sendBytes(os, 404, "text/plain", "Not Found".toByteArray(), headOnly)
            }
            else -> {
                val mounted = mounts.entries.firstOrNull { p.startsWith(it.key + "/") }
                if (mounted == null) {
                    sendBytes(os, 404, "text/plain", "Not Found".toByteArray(), headOnly)
                    return
                }
                val rel = decodeUrl(p.removePrefix(mounted.key + "/"))
                val rootPath = mounted.value.canonicalFile
                val target = try { File(rootPath, rel).canonicalFile } catch (_: Exception) {
                    sendBytes(os, 400, "text/plain", "Bad Path".toByteArray(), headOnly)
                    return
                }
                // 防穿越：必须仍在挂载目录内
                if (target.path != rootPath.path && !target.path.startsWith(rootPath.path + File.separator)) {
                    sendBytes(os, 403, "text/plain", "Forbidden".toByteArray(), headOnly)
                    return
                }
                if (target.isFile) {
                    serveFile(os, target, rel, req.range, headOnly, sock.inetAddress.hostAddress ?: "")
                }
                else sendBytes(os, 404, "text/plain", "Not Found".toByteArray(), headOnly)
            }
        }
    }

    private fun indexPage(): String = buildString {
        append("LiteBoot HTTP server\n\n")
        append("boot script : /ipxe/boot.ipxe\n")
        append("images      :\n")
        if (files.isEmpty()) append("  (none)\n")
        files.forEach { (k, v) ->
            append("  /images/").append(k).append("   ").append(if (v.isFile) "${v.length()} bytes" else "MISSING").append('\n')
        }
        append("mounts      :\n")
        if (mounts.isEmpty()) append("  (none)\n")
        mounts.forEach { (k, v) -> append("  ").append(k).append(" -> ").append(v.path).append('\n') }
    }

    /**
     * 读完整请求（请求行 + 全部头部直到空行）。这一步不能省，否则残留的头部
     * 会让 close() 变成 RST，响应体被对端丢弃。
     */
    private fun parseRequest(input: InputStream): Request? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        var range: LongRange? = null
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            val idx = h.indexOf(':')
            if (idx <= 0) continue
            val key = h.substring(0, idx).trim()
            if (!key.equals("Range", true)) continue
            val value = h.substring(idx + 1).trim()
            if (!value.startsWith("bytes=")) continue
            // 只支持单区间
            val spec = value.removePrefix("bytes=").substringBefore(',').trim()
            val a = spec.substringBefore('-').trim()
            val b = spec.substringAfter('-', "").trim()
            if (a.isEmpty()) {
                val suffix = b.toLongOrNull() ?: continue
                if (suffix > 0) range = LongRange(-suffix, -1)   // 负值标记「末尾 N 字节」
            } else {
                val s = a.toLongOrNull() ?: continue
                val e = if (b.isEmpty()) Long.MAX_VALUE else (b.toLongOrNull() ?: continue)
                if (e >= s) range = s..e
            }
        }
        return Request(parts[1], method, range)
    }

    private fun serveFile(
        os: OutputStream, file: File, name: String,
        requested: LongRange?, headOnly: Boolean, client: String,
    ) {
        val len = file.length()
        if (len <= 0) {
            sendBytes(os, 404, "text/plain", "Not Found".toByteArray(), headOnly)
            return
        }
        var start = 0L
        var end = len - 1
        var partial = false
        if (requested != null) {
            if (requested.first < 0) {                       // 末尾 N 字节
                val n = -requested.first
                start = if (n >= len) 0 else len - n
                end = len - 1
                partial = true
            } else {
                start = requested.first
                end = if (requested.last == Long.MAX_VALUE) len - 1 else minOf(requested.last, len - 1)
                if (start >= len) {
                    val head = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$len\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    os.write(head.toByteArray(Charsets.ISO_8859_1))
                    return
                }
                partial = true
            }
        }
        val count = end - start + 1
        val ct = contentType(name)
        val head = buildString {
            append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(ct).append("\r\n")
            append("Content-Length: ").append(count).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (partial) append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(len).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        var sent = 0L
        SessionTracker.http(client, name, count)
        try {
            os.write(head.toByteArray(Charsets.ISO_8859_1))
            if (headOnly) {
                log("HTTP: HEAD $name (${count} bytes)")
                return
            }
            FileInputStream(file).use { fis ->
                var skipped = 0L
                while (skipped < start) {
                    val s = fis.skip(start - skipped)
                    if (s <= 0) break
                    skipped += s
                }
                BufferedInputStream(fis, 256 * 1024).use { bis ->
                    val buf = ByteArray(256 * 1024)
                    var remain = count
                    var nextMark = count / 10          // 每 10% 记一次，便于定位卡在哪一段
                    while (remain > 0) {
                        val want = minOf(remain, buf.size.toLong()).toInt()
                        val n = bis.read(buf, 0, want)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                        remain -= n
                        sent += n
                        if (sent >= nextMark && nextMark < count) {
                            log("HTTP: $name 进度 ${sent * 100 / count}%（$sent/$count 字节）")
                            SessionTracker.progress(client, sent)
                            nextMark += count / 10
                        }
                    }
                }
            }
            os.flush()
            log("HTTP: 下发 $name (${count} bytes${if (partial) ", range $start-$end/$len" else ""})")
            SessionTracker.done(client, "文件已传完")
        } catch (e: Exception) {
            // 打出已发字节数：0 表示客户端连数据都没收；接近 count 表示对端提前关连接
            log("HTTP: 发送 $name 中断（已发 $sent/$count 字节）：${e.javaClass.simpleName}: ${e.message}")
            SessionTracker.fail(client, "传输中断，已发 ${sent} / ${count}")
        }
    }

    private fun sendBytes(os: OutputStream, code: Int, ct: String, body: ByteArray, headOnly: Boolean) {
        val head = "HTTP/1.1 $code ${status(code)}\r\n" +
            "Content-Type: $ct\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        try {
            os.write(head.toByteArray(Charsets.ISO_8859_1))
            if (!headOnly) os.write(body)
            os.flush()
        } catch (_: Exception) {}
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == 0x0A) break
            if (b != 0x0D) sb.append(b.toInt().toChar())
        }
        return sb.toString()
    }

    /** 最小 URL 解码（只处理 %XX，够 iPXE 上传的文件名用）。 */
    private fun decodeUrl(s: String): String {
        if (!s.contains('%')) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.write(hex); i += 3; continue
                }
            }
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun contentType(name: String): String = when {
        name.endsWith(".iso") -> "application/octet-stream"
        name.endsWith(".wim") -> "application/octet-stream"
        name.endsWith(".ipxe") || name.endsWith(".txt") -> "text/plain"
        name.endsWith(".efi") || name.endsWith(".kpxe") || name.endsWith(".pxe") -> "application/octet-stream"
        else -> "application/octet-stream"
    }

    private fun status(code: Int): String = when (code) {
        200 -> "OK"; 206 -> "Partial Content"; 400 -> "Bad Request"; 403 -> "Forbidden"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 416 -> "Range Not Satisfiable"; else -> "Error"
    }
}
