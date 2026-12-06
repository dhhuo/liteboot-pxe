package com.liteboot.app

import java.io.File

/**
 * 有线网卡在线检查。
 *
 * PXE 全靠 eth0 发包，网卡一旦被拔掉（r8152 掉线、U盘模式抢走 USB 口）或网线松了，
 * DHCP 就再也发不出去，但服务看着还在跑。这里给两边（前台服务 / 界面）一个统一判断。
 */
object NicWatch {

    /** 返回 null 表示正常；否则返回一句人话说明为什么算断开。 */
    fun reason(iface: String): String? {
        if (iface.isBlank()) return null
        val dir = File("/sys/class/net/$iface")
        if (!dir.isDirectory) {
            return "有线网卡 $iface 已消失（USB 网卡被拔掉，或被 U盘模式占用）"
        }
        // carrier 读不到（接口还没 up 完）按“未知”处理，不当成断线
        val carrier = try {
            File(dir, "carrier").readText().trim()
        } catch (_: Exception) {
            ""
        }
        if (carrier == "0") {
            return "有线网卡 $iface 链路断开（网线被拔出）"
        }
        return null
    }
}