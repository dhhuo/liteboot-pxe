package com.liteboot.app

import android.app.Application
import android.os.Build
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 进程级初始化。
 *
 * 1. 夜间模式只在这里设置一次：AppCompat 要求「在第一个 Activity 创建之前」定好默认夜间模式。
 *    以前放在 MainActivity.onCreate 里，切主题时的 recreate 会和 AppCompat 自己的
 *    重建逻辑叠在一起，偶发闪退。
 * 2. 装一个兜底崩溃记录：闪退时把堆栈追加到 files/app.log，
 *    下次打开 App 的「设置 → 运行日志」就能直接看到，不用连电脑抓 logcat。
 */
class LiteBootApp : Application() {

    override fun onCreate() {
        super.onCreate()
        try {
            AppCompatDelegate.setDefaultNightMode(ThemeMode.nightMode(ThemeMode.key(this)))
        } catch (_: Throwable) {
        }
        installCrashLogger()
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
                val head = "==== 崩溃 $stamp  ${thread.name}  Android/${Build.VERSION.RELEASE}  " +
                    "${Build.MODEL}  v${packageManager.getPackageInfo(packageName, 0).versionName} ===="
                val f = File(filesDir, "app.log")
                if (f.length() > 2 * 1024 * 1024) f.writeText("")
                f.appendText(
                    head + "\n" + Log.getStackTraceString(error).trimEnd() + "\n\n"
                )
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, error)
        }
    }
}
