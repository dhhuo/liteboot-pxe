package com.liteboot.app

import android.content.Context

/** 服务配置模型，对应 UI 输入，可持久化到 SharedPreferences。 */
data class ServerConfig(
    var iface: String = "eth0",
    var ip: String = "192.168.3.177",
    var netmask: String = "255.255.255.0",
    var rangeStart: String = "192.168.3.200",
    var rangeEnd: String = "192.168.3.254",
    var gateway: String = "192.168.3.177",
    var httpPort: Int = 8080,
    var bootMode: String = "bios",   // bios | uefi
    var bootType: String = "iso",    // iso | kernel | ipxe
    var imagePath: String = "",
    var kernelPath: String = "",
    var initrdPath: String = "",
    var bootArgs: String = "",
    var scriptPath: String = "",
    var menuOn: Boolean = true,      // 引导菜单：iPXE 进入多目标选择界面（关闭则直接引导配置目标）
    var menuTimeout: Int = 15000,    // 菜单自动引导超时（毫秒）
    var usbImagePath: String = "",  // U盘模式使用的镜像（与 PXE 引导镜像相互独立）
    var macWhitelist: String = "",  // 只对这些 MAC（可只写前缀）应答 DHCP，空=全部
) {
    // BIOS 用全驱动版 ipxe.pxe（内置 e1000/e1000e/rtl8139 等驱动）。
    // undionly.kpxe 复用 PXE ROM 的 UNDI 栈，VMware e1000 下 iPXE 接管后
    // UNDI 失效，表现为 TXE/RXE 报 Network unreachable、socket not connected。
    fun bootFile(): String = if (bootMode == "uefi") "ipxe.efi" else "ipxe.pxe"

    /** Windows 安装文件目录（wimboot 三件套：boot.wim / BCD / boot.sdi）。 */
    fun winDir(): String = "/storage/emulated/0/Download/winboot"

    /**
     * wimboot 流程所需的文件（仅 boot.wim）。
     * BCD 与 boot.sdi 由 wimboot 从 WIM 内容自动合成，无需外部提供。
     */
    fun winFiles(): List<String> = listOf("bootmgr", "bcd", "boot.sdi", "boot.wim")

    /**
     * 工具与诊断脚本目录。约定：该目录下每个子目录为一个工具，
     * 子目录里的 entry.ipxe 即菜单项执行入口（形如 `chain ${base}/tools/<子目录>/xxx`），
     * 目录名即菜单标签，若存在 label.txt 则以其内容为标签。
     */
    fun toolsDir(): String = "/storage/emulated/0/Download/pxetools"
}

object ConfigStore {
    private const val PREFS = "pxe_config"

    fun load(ctx: Context): ServerConfig {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ServerConfig(
            iface = p.getString("iface", "eth0") ?: "eth0",
            ip = p.getString("ip", "192.168.3.177") ?: "192.168.3.177",
            netmask = p.getString("netmask", "255.255.255.0") ?: "255.255.255.0",
            rangeStart = p.getString("rangeStart", "192.168.3.200") ?: "192.168.3.200",
            rangeEnd = p.getString("rangeEnd", "192.168.3.254") ?: "192.168.3.254",
            gateway = p.getString("gateway", "192.168.3.177") ?: "192.168.3.177",
            httpPort = p.getInt("httpPort", 8080),
            bootMode = p.getString("bootMode", "bios") ?: "bios",
            bootType = p.getString("bootType", "iso") ?: "iso",
            imagePath = p.getString("imagePath", "") ?: "",
            kernelPath = p.getString("kernelPath", "") ?: "",
            initrdPath = p.getString("initrdPath", "") ?: "",
            bootArgs = p.getString("bootArgs", "") ?: "",
            scriptPath = p.getString("scriptPath", "") ?: "",
            menuOn = p.getBoolean("menuOn", true),
            menuTimeout = p.getInt("menuTimeout", 15000),
            usbImagePath = p.getString("usbImagePath", "") ?: "",
            macWhitelist = p.getString("macWhitelist", "") ?: ""
        )
    }

    fun save(ctx: Context, cfg: ServerConfig) {
        val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        // 记住「最近一次有效选择」：即便以后输入框被清空、或 ISO 校验失败，
        // 冷启动仍能凭 lastImagePath 把上次的镜像找回来。
        if (cfg.imagePath.isNotBlank()) e.putString("lastImagePath", cfg.imagePath)
        e.putString("iface", cfg.iface)
            .putString("ip", cfg.ip)
            .putString("netmask", cfg.netmask)
            .putString("rangeStart", cfg.rangeStart)
            .putString("rangeEnd", cfg.rangeEnd)
            .putString("gateway", cfg.gateway)
            .putInt("httpPort", cfg.httpPort)
            .putString("bootMode", cfg.bootMode)
            .putString("bootType", cfg.bootType)
            .putString("imagePath", cfg.imagePath)
            .putString("kernelPath", cfg.kernelPath)
            .putString("initrdPath", cfg.initrdPath)
            .putString("bootArgs", cfg.bootArgs)
            .putString("scriptPath", cfg.scriptPath)
            .putBoolean("menuOn", cfg.menuOn)
            .putInt("menuTimeout", cfg.menuTimeout)
            .putString("usbImagePath", cfg.usbImagePath)
            .putString("macWhitelist", cfg.macWhitelist)
            .apply()
    }
}
