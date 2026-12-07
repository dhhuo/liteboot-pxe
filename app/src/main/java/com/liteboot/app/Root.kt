package com.liteboot.app

import java.io.File
import java.util.concurrent.TimeUnit

/** 通过 su 执行 root 命令。支持 Magisk / KernelSU / 传统 su。 */
object Root {
    /** root 授权状态：请求过一次就定下来，不再反复弹窗。 */
    enum class State { UNKNOWN, GRANTED, DENIED }

    @Volatile
    var state: State = State.UNKNOWN
        private set

    private var stateFile: File? = null

    /** 启动时绑一次：读回上次结果，已授权/已拒绝都直接跳过请求。 */
    fun bindState(f: File) {
        stateFile = f
        state = when (runCatching { f.readText().trim() }.getOrDefault("")) {
            "granted" -> State.GRANTED
            "denied" -> State.DENIED
            else -> State.UNKNOWN
        }
    }

    private fun save(s: State) {
        state = s
        stateFile?.let {
            runCatching {
                it.writeText(if (s == State.GRANTED) "granted" else "denied")
            }
        }
    }

    /**
     * 请求一次 root 权限。
     *
     * - 已授权：直接返回，不再调 su（授权管理器不会重复弹窗）；
     * - 已拒绝：直接返回，本次运行不再请求（连后台的探活都不再碰 su）；
     * - 未知：执行一次 `su -c id` 触发授权，结果落盘。
     */
    fun requestOnce(log: (String) -> Unit): State {
        if (state != State.UNKNOWN) return state
        log("正在请求 root 权限…")
        val r = execViaSu("id", timeoutMs = 15000)
        val ok = r.ok && r.output.contains("uid=0")
        save(if (ok) State.GRANTED else State.DENIED)
        log(
            if (ok) "root 权限已授予（之后不再请求）"
            else "root 权限未授予，本次启动不再重复请求；需要时点「重新检测」再申请一次"
        )
        return state
    }

    /** 用户手动点「重新检测」：清掉否定结论，允许再申请一次。 */
    fun resetForManualRequest() {
        if (state == State.DENIED) save(State.UNKNOWN)
    }

    val isGranted: Boolean get() = state == State.GRANTED

    /**
     * su 的可能路径。
     *
     * Magisk 新版把 su 放在 /debug_ramdisk/su 并在 /product/bin/su 建了符号链接，
     * /system/bin/su 反而不存在；只认老路径会直接把「有 root」误判成「无 root」。
     */
    private val suPaths = listOf(
        "/product/bin/su",
        "/debug_ramdisk/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "su",
    )

    /** 是否已获授权（只看本地结论，不触发 su 弹窗）。 */
    fun isRooted(): Boolean = isGranted

    data class Result(val ok: Boolean, val output: String, val exitCode: Int)

    /** 执行 su 命令，带超时保护（避免未授权时 su 挂起导致卡死）。 */
    fun execViaSu(cmd: String, timeoutMs: Long = 8000): Result {
        // 已知被拒绝就不再调 su：每次调用都可能把授权框再弹一遍
        if (state == State.DENIED) return Result(ok = false, output = "", exitCode = -1)
        for (path in suPaths) {
            try {
                val pb = ProcessBuilder(path, "-c", cmd)
                pb.redirectErrorStream(true)
                val proc = pb.start()
                // 必须先并发读 stdout：输出超过管道缓冲(64K)时，
                // 先 waitFor 会与写端互锁，直到超时（读 /proc/config.gz 时踩过）
                val sb = StringBuilder()
                val reader = Thread {
                    try {
                        proc.inputStream.bufferedReader().use { r ->
                            val buf = CharArray(8192)
                            while (true) {
                                val n = r.read(buf)
                                if (n <= 0) break
                                sb.append(buf, 0, n)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                reader.isDaemon = true
                reader.start()
                if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    // 超时未返回（多半是授权弹窗被忽略/拒绝），销毁后尝试下一条
                    proc.destroyForcibly()
                    continue
                }
                reader.join(600)
                val out = sb.toString()
                val code = proc.exitValue()
                if (code == 0 || out.isNotBlank()) {
                    return Result(ok = (code == 0), output = out.trim(), exitCode = code)
                }
            } catch (_: Exception) {
                // 尝试下一条 su 路径
            }
        }
        return Result(ok = false, output = "", exitCode = -1)
    }

    // ===== v1.6：Root Helper（app_process 独立进程）=====

    /**
     * 通过 su 以 root 身份启动独立服务进程（app_process 运行 RootHelper）。
     * 该进程持有 UDP 67/69 与 HTTP 端口，绕开 Android 对应用 UID 的入站 UDP 广播过滤。
     *
     * @param apkPath  本 App 的 base.apk 绝对路径（作为 CLASSPATH，内含 RootHelper 与 kotlin-stdlib）
     * @param b64cfg   Base64(配置 KV)
     * @param logPath  日志文件（root 进程追加写，App 轮询读）
     * @param readyPath 就绪标记文件
     * @param stopPath  停止标记文件
     */
    fun startHelper(
        apkPath: String,
        b64cfg: String,
        logPath: String,
        readyPath: String,
        stopPath: String,
    ): Result {
        val cmd = "rm -f $readyPath $stopPath; " +
            "CLASSPATH=$apkPath nohup app_process /system/bin com.liteboot.app.RootHelper $b64cfg >/dev/null 2>&1 &"
        return execViaSu(cmd, timeoutMs = 6000)
    }

    /** 停止 root helper 进程（先写停止标记让它优雅退出，再 pkill 兜底）。 */
    fun stopHelper(stopPath: String) {
        execViaSu("echo stop > $stopPath")
        execViaSu("pkill -9 -f com.liteboot.app.RootHelper")
    }

    /** 查询 root helper 进程是否存活。 */
    fun isHelperAlive(): Boolean {
        val r = execViaSu("ps -ef | grep com.liteboot.app.RootHelper | grep -v grep")
        return r.output.contains("RootHelper")
    }

    // ===== v3.6：USB 模式（U 盘 / 只读光驱）=====

    /** 以 root 启动 UsbHelper（configfs 操作必须 root，故独立成进程）。 */
    fun startUsbHelper(
        apkPath: String,
        b64cfg: String,
        logPath: String,
        statusPath: String,
        stopPath: String,
    ): Result {
        val cmd = "rm -f $statusPath $stopPath; " +
            "CLASSPATH=$apkPath nohup app_process /system/bin com.liteboot.app.UsbHelper $b64cfg >/dev/null 2>&1 &"
        return execViaSu(cmd, timeoutMs = 6000)
    }

    /** 停止 UsbHelper：先写停止标记让它自己收拾 configfs，再 pkill 兜底。 */
    fun stopUsbHelper(stopPath: String) {
        execViaSu("echo stop > $stopPath")
        Thread.sleep(1200)
        execViaSu("pkill -9 -f com.liteboot.app.UsbHelper")
    }

    fun isUsbHelperAlive(): Boolean {
        val r = execViaSu("ps -ef | grep com.liteboot.app.UsbHelper | grep -v grep")
        return r.output.contains("UsbHelper")
    }
}

