package com.liteboot.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 通过 GitHub 检查并下载新版本。
 *
 * 优先读 releases/latest；仓库还没发 Release 时退回 tags 列表，
 * 那种情况下只有版本号、没有安装包，只能引导用户去发布页手动下载。
 */
object Update {

    private const val REPO = "dhhuo/liteboot-pxe"
    private const val UA = "LiteBoot-Updater"

    val PAGE = "https://github.com/$REPO/releases"

    data class Info(
        val version: String,
        val notes: String,
        val apkUrl: String?,
        val pageUrl: String,
    )

    /** 拉最新版本信息；网络失败返回 null。阻塞调用，别在主线程跑。 */
    fun check(): Info? = release() ?: tags()

    private fun get(url: String, accept: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8000
            c.readTimeout = 12000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept", accept)
            val code = c.responseCode
            val s = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            code to s
        } finally {
            c.disconnect()
        }
    }

    private fun release(): Info? = try {
        val (code, body) = get(
            "https://api.github.com/repos/$REPO/releases/latest",
            "application/vnd.github+json"
        )
        if (code != 200) null else {
            val o = JSONObject(body)
            val tag = o.optString("tag_name").ifBlank { o.optString("name") }
            val assets = o.optJSONArray("assets")
            var apk: String? = null
            for (i in 0 until (assets?.length() ?: 0)) {
                val a = assets!!.getJSONObject(i)
                if (a.optString("name").endsWith(".apk", true)) {
                    apk = a.optString("browser_download_url")
                    break
                }
            }
            Info(
                version = tag.trim().removePrefix("v").removePrefix("V"),
                notes = o.optString("body").trim(),
                apkUrl = apk,
                pageUrl = o.optString("html_url").ifBlank { PAGE }
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun tags(): Info? = try {
        val (code, body) = get(
            "https://api.github.com/repos/$REPO/tags?per_page=100",
            "application/vnd.github+json"
        )
        if (code != 200) null else {
            val arr = JSONArray(body)
            var best: String? = null
            for (i in 0 until arr.length()) {
                val n = arr.getJSONObject(i).optString("name").trim()
                    .removePrefix("v").removePrefix("V")
                if (n.isEmpty()) continue
                if (best == null || newer(n, best)) best = n
            }
            best?.let { Info(it, "", null, "$PAGE/tag/v$it") }
        }
    } catch (_: Exception) {
        null
    }

    /** a 是否比 b 新：逐段比数字，段数不同按 0 补齐。 */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }
            val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    interface Progress {
        fun onProgress(done: Long, total: Long)
    }

    /** 下载 APK 到 dir，返回落地文件；失败返回 null。阻塞调用。 */
    fun download(url: String, dir: File, name: String, progress: Progress?): File? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 10000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", UA)
            c.instanceFollowRedirects = true
            if (c.responseCode !in 200..299) null else {
                val total = c.contentLengthLong
                val f = File(dir, name)
                c.inputStream.use { ins ->
                    FileOutputStream(f).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var last = 0L
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (progress != null && done - last >= 256 * 1024) {
                                last = done
                                progress.onProgress(done, total)
                            }
                        }
                        progress?.onProgress(done, total)
                    }
                }
                f
            }
        } catch (_: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }
}