package com.liteboot.app

import java.io.File
import java.net.NetworkInterface

/**
 * 有线网卡在线检查。
 *
 * PXE 全靠 eth0 发包，网卡一旦被拔掉（r8152 掉线、U盘模式抢走 USB 口）或网线松了，
 * DHCP 就再也发不出去，但服务看着还在跑。这里给两边（前台服务 / 界面）一个统一判断。
 *
 * 注意：App 进程读 /sys/class/net 可能被 SELinux 拦，「网卡还在不在」改用
 * NetworkInterface.getByName 判（Java 接口永远可用）；/sys 只用来补充判链路，读不到就当正常。
 */
object NicWatch {

    /** 返回 null 表示正常；否则返回一句人话说明为什么算断开。 */
    fun reason(iface: String): String? {
        if (iface.isBlank()) return null
        val ni = try {
            NetworkInterface.getByName(iface)
        } catch (_: Exception) {
            null
        } ?: return "有线网卡 $iface 已消失（USB 网卡被拔掉，或被 U盘模式占用）"

        // 接口被 down 掉（r8152 重新枚举的空档）时 carrier 读出来是 Invalid argument，
        // 不能当成“未知=正常”，否则会带着一个没起来的网卡去起服务。
        val up = try {
            ni.isUp
        } catch (_: Exception) {
            true
        }
        if (!up) return "有线网卡 $iface 链路未就绪（接口 down）"

        // carrier 读不到（无权限 / 接口正在 up）按“未知”处理，不当成断线
        val carrier = try {
            File("/sys/class/net/$iface/carrier").readText().trim()
        } catch (_: Exception) {
            ""
        }
        if (carrier == "0") return "有线网卡 $iface 链路断开（网线被拔出）"
        return null
    }
}