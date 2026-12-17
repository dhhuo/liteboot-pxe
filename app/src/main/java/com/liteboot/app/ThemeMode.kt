package com.liteboot.app

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * 主题偏好的唯一来源。
 *
 * 以前 AppCompat 的夜间模式是在 MainActivity.onCreate 里改的，切换主题时会
 * 「自己 recreate + AppCompat 再 recreate」叠在一起，偶发闪退。现在改成：
 * 进程启动时（Application）按这里设置一次全局夜间模式，Activity 只负责挑 style，
 * 运行时切换主题由调用方写偏好 + setDefaultNightMode 交给 AppCompat 重建。
 */
object ThemeMode {
    const val PREFS = "ui_prefs"
    const val KEY = "theme"
    const val GLASS = "glass"
    const val DAY = "day"
    const val NIGHT = "night"
    const val SYSTEM = "system"

    /** 当前选中的主题 key，未设置时默认玻璃质感。 */
    fun key(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, GLASS) ?: GLASS

    /** 该主题对应的 AppCompat 夜间模式。 */
    fun nightMode(key: String): Int = when (key) {
        NIGHT -> AppCompatDelegate.MODE_NIGHT_YES
        SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        else -> AppCompatDelegate.MODE_NIGHT_NO
    }
}
