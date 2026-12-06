package com.liteboot.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.File

/**
 * 前台服务：承载 PXE 服务器，常驻通知栏。
 *
 * 本轮补的三件事：
 * 1. PARTIAL_WAKE_LOCK —— 让屏幕熄了以后 CPU 不睡，DHCP 应答和 TFTP 重传才不会慢半拍；
 * 2. 通知栏实时显示「几台客户端 / 几台在传」，锁屏也能看到进度；
 * 3. 点通知直接进「已连接客户端」页。
 */
class PxeService : Service() {
    private lateinit var server: PxeServer
    private val channelId = "pxe_channel"
    private val notifId = 1001
    private var wakeLock: PowerManager.WakeLock? = null
    private var statusThread: Thread? = null

    companion object {
        const val ACTION_START = "com.liteboot.app.action.START"
        const val ACTION_STOP = "com.liteboot.app.action.STOP"
        private const val TAG = "PxeService"
    }

    override fun onCreate() {
        super.onCreate()
        server = PxeServer(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForeground(notifId, buildNotification("启动中", "正在配置网卡并启动服务…"))
                acquireWake()
                Thread {
                    try {
                        runStart()
                    } catch (e: Exception) {
                        Log.e(TAG, "start failed", e)
                        LogStore.log("启动异常: ${e.message}")
                        getSystemService(NotificationManager::class.java)
                            .notify(notifId, buildNotification("启动失败", e.message ?: "未知错误"))
                    }
                }.start()
            }
            ACTION_STOP -> {
                server.stop()
                stopStatusLoop()
                releaseWake()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun runStart() {
        val cfg = ConfigStore.load(applicationContext)
        val err = server.start(cfg)
        val mgr = getSystemService(NotificationManager::class.java)
        if (err.isEmpty()) {
            mgr.notify(
                notifId,
                buildNotification(
                    "PXE 运行中",
                    "${cfg.ip}:${cfg.httpPort}  @${cfg.iface}  等待客户端连接"
                )
            )
            startStatusLoop(cfg)
        } else {
            releaseWake()
            mgr.notify(notifId, buildNotification("启动失败", err))
        }
    }

    /** 每 4 秒读一次客户端会话文件，把「几台在传」刷到通知栏；顺便盯着网卡还在不在。 */
    private fun startStatusLoop(cfg: ServerConfig) {
        if (statusThread?.isAlive == true) return
        statusThread = Thread({
            val f = File(filesDir, "clients.txt")
            var lostStreak = 0
            var lostReason: String? = null
            while (server.running) {
                try {
                    val rows = SessionTracker.readFile(f.absolutePath)
                    val active = rows.count { it.step == "HTTP" || it.step == "TFTP" }
                    val done = rows.count { it.step == "DONE" }
                    val fail = rows.count { it.step == "FAIL" }
                    val text = when {
                        rows.isEmpty() -> "${cfg.ip}:${cfg.httpPort}  @${cfg.iface}  等待客户端连接"
                        else -> "${rows.size} 台客户端 · 传输中 $active · 完成 $done" +
                                (if (fail > 0) " · 失败 $fail" else "")
                    }
                    getSystemService(NotificationManager::class.java)
                        .notify(notifId, buildNotification("PXE 运行中", text))
                } catch (_: Exception) {
                }
                // 连续 3 次（≈12 秒）都判到断开才收工：r8152 偶尔会自己重新枚举，一次抖动不算
                val reason = NicWatch.reason(cfg.iface)
                if (reason != null) {
                    lostStreak++
                    if (lostStreak >= 3) {
                        lostReason = reason
                        break
                    }
                } else {
                    lostStreak = 0
                }
                try {
                    Thread.sleep(4000)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            if (lostReason != null) {
                LogStore.log("$lostReason，已自动停止 PXE 服务")
                AppState.running = false
                try {
                    server.stop()
                } catch (_: Exception) {
                }
                try {
                    getSystemService(NotificationManager::class.java)
                        .notify(notifId, buildNotification("PXE 已停止", lostReason))
                } catch (_: Exception) {
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "pxe-status").apply { isDaemon = true; start() }
    }

    private fun stopStatusLoop() {
        statusThread?.interrupt()
        statusThread = null
    }

    private fun acquireWake() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiteBoot:pxe").apply {
                setReferenceCounted(false)
                acquire(8 * 60 * 60 * 1000L)   // 最长 8 小时，到点自动释放，防止忘记关
            }
        } catch (e: Exception) {
            LogStore.log("申请 WakeLock 失败: ${e.message}")
        }
    }

    private fun releaseWake() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            channelId, "PXE 服务", NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
            .putExtra("openClients", true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        // 不管是被正常 stopSelf、还是被系统 stopWithTask 收掉，
        // 都要确保 root 侧的 DHCP/TFTP/HTTP 一起退出，否则端口和地址池会一直悬着。
        try {
            if (::server.isInitialized && server.running) {
                LogStore.log("服务被销毁，停止 root 服务")
                server.stop()
            }
        } catch (e: Exception) {
            LogStore.log("销毁清理异常: ${e.message}")
        }
        stopStatusLoop()
        releaseWake()
        super.onDestroy()
    }

    /**
     * 用户在最近任务里把 App 划掉时先走这里，抢在 onDestroy 之前把服务收干净。
     * Manifest 里已给本服务加 android:stopWithTask="true"。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        LogStore.log("App 已从最近任务移除，停止 PXE 服务")
        try {
            if (::server.isInitialized) server.stop()
        } catch (_: Exception) {
        }
        stopStatusLoop()
        releaseWake()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}