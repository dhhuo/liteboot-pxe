package com.liteboot.app

import android.Manifest
import android.content.ClipData
import android.content.ComponentName
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.liteboot.app.databinding.ActivityMainBinding
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAB_STATUS = 0
        private const val TAB_BOOT = 1
        private const val TAB_SETTINGS = 2
        private const val TAB_USB = 3
        private const val TAB_IMAGES = 4
        private const val TAB_CLIENTS = 5

        // 主题（设置页）
        private const val UI_PREFS = "ui_prefs"
        private const val KEY_THEME = "theme"
        private const val THEME_GLASS = "glass"
        private const val THEME_DAY = "day"
        private const val THEME_NIGHT = "night"
        private const val THEME_SYSTEM = "system"

    }

    private lateinit var binding: ActivityMainBinding
    private var pendingField = 0  // 2=script, 5=导入镜像到镜像库
    private var currentCompat: EthCompatResult? = null  // 当前网卡 PXE 兼容性
    private var unsupportedNicWarned = false            // 「网卡不支持」弹窗是否已提示过
    private var currentTab = TAB_STATUS
    /** 通过 Intent extra 请求启动后，等网卡探测完成再自动拉起服务。 */
    private var pendingAutostart = false

    // ===== U盘模式（USB mass storage）=====
    private fun usbLogPath() = File(filesDir, "usb_helper.log")
    private fun usbStatusPath() = File(filesDir, "usb_status")
    private fun usbStopPath() = File(filesDir, "usb_helper.stop")
    private fun usbStatePath() = File(filesDir, "usb_state")
    private val usbPoll = android.os.Handler(android.os.Looper.getMainLooper())
    private var nicLostNotified = false
    private var nicLostStreak = 0
    private val usbPollTask = object : Runnable {
        override fun run() {
            refreshUsbStatus()
            refreshHomeUsbBtn()
            watchNicWhileRunning()
            usbPoll.postDelayed(this, 2000)
        }
    }

    /**
     * 服务在跑时每 2 秒盯一眼有线网卡：网卡被拔掉/链路断了就当面把状态切回「未启动」，
     * 服务侧也有一套同样的判断（PxeService 里），两边谁先发现都能收干净。
     */
    private fun watchNicWhileRunning() {
        if (!AppState.running) {
            nicLostNotified = false
            nicLostStreak = 0
            return
        }
        val iface = binding.ifaceInput.text.toString().trim().ifBlank { "eth0" }
        val reason = NicWatch.reason(iface)
        if (reason == null) {
            nicLostStreak = 0
            return
        }
        // 2 秒一查，连续 3 次（≈6 秒）都断开才动作，避免 r8152 抖动误停
        nicLostStreak++
        if (nicLostStreak < 3) return
        AppState.running = false
        try {
            startService(Intent(this, PxeService::class.java).setAction(PxeService.ACTION_STOP))
        } catch (_: Exception) {
        }
        updateUi()
        if (!nicLostNotified) {
            nicLostNotified = true
            LogStore.log("$reason，已自动停止 PXE 服务")
            toast("$reason，PXE 已自动停止", true)
        }
    }

    // SAF 文件选择：优先从 URI 解析真实路径（不复制，避免几 GB 的 ISO 被整包复制导致长时间不回填）
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        if (pendingField == 5) {
            // 导入到镜像库：一律复制进 App 内部，保证「镜像」页里能看到、能删
            toast("正在导入镜像，请稍候…", true)
            LogStore.log("开始导入镜像: $uri")
            copyToImages(uri) { path ->
                LogStore.log("已导入镜像: $path")
                runOnUiThread {
                    renderImages()
                    selectTab(TAB_IMAGES)
                }
            }
            return@registerForActivityResult
        }
        val real = uriToRealPath(uri)
        if (real != null && File(real).isFile) {
            fillPicked(real)
            toast("已选择: $real")
        } else {
            // 无法直接解析路径：先在输入框显示文件名给出即时反馈，再后台复制到内部目录回填真实路径
            val shown = queryName(uri)
            if (shown != null) fillPicked(shown)
            toast("正在导入文件，请稍候…", true)
            LogStore.log("无法解析真实路径，开始导入: $uri")
            copyToImages(uri) { path ->
                fillPicked(path)
                LogStore.log("已导入文件: $path")
            }
        }
    }

    /** 把选中的路径写进对应输入框（按 pendingField 区分镜像 / 脚本）。 */
    private fun fillPicked(path: String) {
        when (pendingField) {
            1 -> binding.imagePathInput.setText(path)
            2 -> binding.scriptInput.setText(path)
            3 -> binding.usbImageInput.setText(path)
        }
        // 选完立即落盘：不必等用户点「启动」，重启 App/重启手机后仍是上次的镜像
        persistQuietly()
        // 选完就定最优引导方案：不用等点「启动」再猜
        if (pendingField == 1 && path.endsWith(".iso", true)) autoRoutePicked(path)
    }

    /**
     * 选完镜像后自动定「最优引导方案」，只看镜像结构，不做任何抽取（抽取留到启动时）。
     *
     * 判定顺序：
     *  1. casper 布局（casper/vmlinuz + casper/initrd）→ Linux 内核直启，ISO 由 casper 用 url= 自取；
     *  2. Ventoy 结构 PE → PXE 无解，直接引导用户改走 U 盘模式；
     *  3. 含 wim 的 Windows / PE → wimboot（四件套在启动时抽）；
     *  4. 其余 ISO → sanboot 直挂；
     *  5. 非 .iso（img/raw/vhd）→ 按虚拟磁盘 sanboot。
     *
     * 判定结果同时写 bootType（iso / img）与 prefs 的 autoRoute，状态页「引导入口」直接显示。
     */
    private fun autoRoutePicked(path: String) {
        val f = File(path)
        if (!f.isFile) return
        Thread {
            val route = try {
                decideRoute(f)
            } catch (e: Exception) {
                LogStore.log("自动识别引导方案失败：${e.javaClass.simpleName}: ${e.message}")
                "ISO 直挂（sanboot）"
            }
            runOnUiThread {
                val c = collectConfig()
                c.bootType = if (f.name.endsWith(".iso", true)) "iso" else "img"
                ConfigStore.save(this, c)
                getSharedPreferences("pxe_config", Context.MODE_PRIVATE)
                    .edit().putString("autoRoute", route).apply()
                LogStore.log("自动引导方案：${f.name} → $route")
                updateUi()
                refreshHome()
                toast("自动方案：$route", true)
            }
        }.start()
    }

    /** 纯判路：不开抽取、不碰 UI，可在后台线程跑。 */
    private fun decideRoute(f: File): String {
        if (!f.name.endsWith(".iso", true)) return "虚拟磁盘直启（sanboot 当硬盘挂）"
        if (LinuxBoot.detect(f) != null) return "Linux 内核直启（casper 走 HTTP 取 ISO）"
        val probe = PeProbe.inspect(f)
        return when {
            probe.ventoy -> "PXE 不适用（Ventoy 结构），建议 U 盘模式"
            probe.hasWim -> "Windows / PE（wimboot）"
            else -> "ISO 直挂（sanboot）"
        }
    }

    /** 只写配置、不校验不启动，用于「选完即记住」这类静默持久化。 */
    private fun persistQuietly() {
        try {
            ConfigStore.save(this, collectConfig())
        } catch (e: Exception) {
            LogStore.log("保存配置失败：${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * 冷启动恢复上次选择的镜像。
     * 顺序：配置里的 imagePath（仍存在则直接用）→ lastImagePath → 内部 images/ 里最新的镜像 → 下载目录里最新的镜像。
     * 命中后回填输入框并写回配置，保证「重启后不用再选一次」。
     */
    private fun restoreLastImage() {
        val cur = binding.imagePathInput.text.toString().trim()
        if (cur.isNotBlank() && File(cur).isFile) {
            getSharedPreferences("pxe_config", Context.MODE_PRIVATE)
                .edit().putString("lastImagePath", cur).apply()
            return
        }
        val prefs = getSharedPreferences("pxe_config", Context.MODE_PRIVATE)
        val last = prefs.getString("lastImagePath", "").orEmpty()
        val found = when {
            last.isNotBlank() && File(last).isFile -> last
            else -> scanLatestImage()
        }
        if (found == null) {
            if (cur.isNotBlank()) LogStore.log("上次的镜像已不存在：$cur，请在「启动」页重新选择")
            return
        }
        binding.imagePathInput.setText(found)
        prefs.edit().putString("lastImagePath", found).apply()
        LogStore.log("已恢复上次选择的镜像：$found")
        persistQuietly()
    }

    /** 在 App 内部 images/ 与下载目录里找最近修改的镜像文件（images/ 优先）。 */
    private fun scanLatestImage(): String? {
        val imageExt = setOf("iso", "img", "wim", "esd", "vhd", "vhdx", "raw")
        fun newest(dir: File?): File? {
            val list = try { dir?.listFiles() } catch (e: Exception) { null } ?: return null
            return list.asSequence()
                .filter { it.isFile && it.name.substringAfterLast('.', "").lowercase() in imageExt }
                .maxByOrNull { it.lastModified() }
        }
        newest(File(filesDir, "images"))?.let { return it.absolutePath }
        newest(File("/storage/emulated/0/Download"))?.let { return it.absolutePath }
        return null
    }

    /**
     * 从 SAF content:// URI 解析可用的真实文件路径。
     * 覆盖三类来源：
     * 1) DocumentsProvider：primary:/raw:/home:（常见于「文件」「下载」管理器）
     * 2) MediaStore 文档：msf:<id>（Android 11+ 常见，如相册/最近）
     * 3) content://media/.../<id>：查 MediaStore.Files 的 _data 列
     */
    private fun uriToRealPath(uri: android.net.Uri): String? {
        try {
            if (uri.scheme == "file") return uri.path
            if (uri.authority == "media") {
                val id = uri.lastPathSegment?.toLongOrNull()
                val p = mediaDataById(id)
                if (p != null) return p
            }
            val docId = try {
                if (Build.VERSION.SDK_INT >= 30) android.provider.DocumentsContract.getDocumentId(uri) else null
            } catch (e: Exception) { null }
            if (docId != null) {
                when {
                    docId.startsWith("primary:") ->
                        return "/storage/emulated/0/" + docId.removePrefix("primary:")
                    docId.startsWith("raw:") -> return docId.removePrefix("raw:")
                    docId.startsWith("home:") ->
                        return "/storage/emulated/0/Documents/" + docId.removePrefix("home:")
                    docId.startsWith("msf:") -> return mediaDataById(docId.removePrefix("msf:").toLongOrNull())
                }
            }
        } catch (_: Exception) { }
        return null
    }

    /** 按 MediaStore 的 _id 查真实路径（DATA 列），失败返回 null。 */
    private fun mediaDataById(id: Long?): String? {
        if (id == null) return null
        return try {
            contentResolver.query(
                android.provider.MediaStore.Files.getContentUri("external"),
                arrayOf(android.provider.MediaStore.MediaColumns.DATA),
                "_id=?",
                arrayOf(id.toString()),
                null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) { null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        // 调试用：--ez wake true 时点亮屏幕并越过锁屏，便于 adb 截图
        if (intent?.getBooleanExtra("wake", false) == true) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setTurnScreenOn(true)
                setShowWhenLocked(true)
            }
            try {
                val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        android.os.PowerManager.ON_AFTER_RELEASE, "pxe:debug-wake"
                )
                wl.acquire(8000L)
            } catch (e: Exception) {
                LogStore.log("点亮屏幕失败：${e.message}")
            }
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyConfig(ConfigStore.load(this))
        // 日志同步落一份到 files/app.log，方便无 root 场景下排查
        LogStore.file = File(filesDir, "app.log")
        seedLogFromFile()
        // 重启后自动带回上次选择的镜像（路径失效时从 images/ 目录兜底找回）
        restoreLastImage()

        // 自愈：上次 App 被强停 / 被系统杀进程时，root 侧的 helper 可能还活着（DHCP 还在应答）。
        // 新进程里本地状态是「未启动」，一旦发现 helper 还活着就直接收掉。
        Thread {
            try {
                if (!AppState.running && Root.isHelperAlive()) {
                    LogStore.log("发现上次遗留的 PXE 后台进程，正在清理")
                    Root.stopHelper(File(filesDir, "root_helper.stop").absolutePath)
                }
            } catch (_: Exception) {
            }
        }.start()

        // 显式 Intent 入口：am start ... --ez autostart true → 探测完成后直接启动服务
        if (intent?.getBooleanExtra("autostart", false) == true) {
            pendingAutostart = true
        }

        binding.startStopBtn.setOnClickListener { toggle() }
        binding.imagePickRow.setOnClickListener { showImageMenu(usb = false) }
        binding.usbPickRow.setOnClickListener { showImageMenu(usb = true) }
        binding.imageImportBtn.setOnClickListener {
            pendingField = 5
            confirmMoveImport { picker.launch(arrayOf("*/*")) }
        }
        binding.scriptPickBtn.setOnClickListener { pendingField = 2; picker.launch(arrayOf("*/*")) }
        binding.clearLogBtn.setOnClickListener {
            LogStore.clear()
            binding.logView.text = ""
        }
        binding.copyLogBtn.setOnClickListener { copyLogToClipboard() }
        // 「Root 重新检测」是用户主动操作：允许清掉上次的否定结论，再申请一次
        binding.btnRootCheck.setOnClickListener {
            Thread {
                Root.resetForManualRequest()
                val st = Root.requestOnce { LogStore.log(it) }
                runOnUiThread {
                    updateRootStatusUi(st == Root.State.GRANTED)
                    detectAndFill()
                }
            }.start()
        }
        // 版本更新：进设置页手动点，App 启动时静默查一次
        binding.verCurrent.text = "当前版本 v" + appVersionName()
        binding.btnUpdateCheck.setOnClickListener { checkUpdate(manual = true) }
        binding.btnUpdateInstall.setOnClickListener { installUpdate() }
        checkUpdate(manual = false)

        binding.btnUsbBoot.setOnClickListener { toggleUsbFromHome() }
        binding.usbOnBtn.setOnClickListener { usbEnable() }
        binding.usbOffBtn.setOnClickListener { usbDisable() }
        binding.tabUsb.setOnClickListener { selectTab(TAB_USB) }
        binding.tabImages.setOnClickListener { selectTab(TAB_IMAGES) }

        binding.tabStatus.setOnClickListener { selectTab(TAB_STATUS) }
        binding.tabBoot.setOnClickListener { selectTab(TAB_BOOT) }
        binding.tabSettings.setOnClickListener { selectTab(TAB_SETTINGS) }
        binding.rowTheme.setOnClickListener { showThemePicker() }
        binding.rowNic.setOnClickListener { showNicSupport() }
        // 「重新检测网卡」不只是刷新列表：网卡可能换了、IP 可能变了或掉成空，
        // 走 detectAndFill 才能把 IP/掩码/网关/地址池一并同步过来。
        binding.btnNicRefresh.setOnClickListener { detectAndFill() }
        binding.rowLog.setOnClickListener { openLogPanel() }
        binding.rowAbout.setOnClickListener { showAbout() }
        binding.logBackBtn.setOnClickListener { closeLogPanel() }
        binding.rowClients.setOnClickListener { openClientPanel() }
        binding.tabClients.setOnClickListener { selectTab(TAB_CLIENTS) }
        binding.clientClearBtn.setOnClickListener { clearClients() }
        binding.btnClientRefresh.setOnClickListener {
            renderClients()
            refreshClientBadge()
            toast("已刷新客户端列表")
        }
        binding.exportLogBtn.setOnClickListener { exportLogFile() }
        selectTab(TAB_STATUS)
        // 桌面图标跟随主题：首次启动 / 重装后补一次。等首帧画完再改，
        // 不和 Activity 重建抢时序（以前每个 onCreate 里同步改，切主题偶发闪退）
        binding.root.post { syncLauncherIcon(currentThemeKey()) }
        // 通知栏点进来 / 调试：--ez clients true 直接打开客户端页
        if (intent?.getBooleanExtra("openClients", false) == true ||
            intent?.getBooleanExtra("clients", false) == true
        ) {
            binding.root.postDelayed({ openClientPanel() }, 350)
        }
        // 调试/自动化入口：am start ... --es tab boot 直接落到「启动」页
        when (intent?.getStringExtra("tab")) {
            "boot" -> selectTab(TAB_BOOT)
            "usb" -> selectTab(TAB_USB)
            "images" -> selectTab(TAB_IMAGES)
            "settings" -> selectTab(TAB_SETTINGS)
            "log" -> { selectTab(TAB_SETTINGS); openLogPanel() }
            "clients" -> selectTab(TAB_CLIENTS)
        }
        if (intent?.getBooleanExtra("scrollEnd", false) == true) {
            binding.pageBoot.post { binding.pageBoot.fullScroll(View.FOCUS_DOWN) }
        }
        // 自动化入口：--ez themePicker true 直接弹主题选择；--ez demoTip true 弹一次提示浮层
        if (intent?.getBooleanExtra("themePicker", false) == true) {
            binding.root.postDelayed({ showThemePicker() }, 350)
        }
        if (intent?.getBooleanExtra("demoTip", false) == true) {
            binding.root.postDelayed({ toast("已自动识别 eth0") }, 400)
        }
        // 调试入口：--ez nicUnsupported true 演示「只有不支持网卡」的换卡提示
        if (intent?.getBooleanExtra("nicUnsupported", false) == true) {
            binding.root.postDelayed({
                showUnsupportedNicDialog(
                    listOf(
                        EthNic("eth0", "cdc_ncm", "usb", "c8:4d:44:35:92:34", false, -1, "", 24, null),
                        EthNic("eth1", "cdc_ncm", "usb", "00:e0:4c:68:01:58", false, -1, "", 24, null),
                        EthNic("eth2", "cdc_ether", "usb", "00:e0:4c:11:22:33", false, -1, "", 24, null),
                    )
                )
            }, 700)
        }
        // 调试入口：--ez nicPicker true 用两张假网卡演示「多网卡选择出口」弹窗
        if (intent?.getBooleanExtra("nicPicker", false) == true) {
            nicPrefs().edit().remove("nicSetSig").remove("nicPickedIface").apply()
            binding.root.postDelayed({
                val demo = listOf(
                    EthNic("eth0", "r8152", "usb", "00:e0:4c:24:39:98", true, 1000, "192.168.6.1", 24, null),
                    EthNic("eth1", "ax88179_178a", "usb", "00:e0:4c:11:22:33", true, 1000, "", 24, "192.168.66.1"),
                )
                maybeAskNicChoice(demo, demo, demo[0])
            }, 700)
        }
        if (intent?.getBooleanExtra("nicDialog", false) == true) {
            binding.root.postDelayed({ showNicSupport() }, 500)
        }
        if (intent?.getBooleanExtra("importConfirm", false) == true) {
            binding.root.postDelayed({ confirmMoveImport { } }, 500)
        }
        // 测试入口：--es importPath /sdcard/Download/xxx.img 走一遍「导入即移动」
        intent?.getStringExtra("importPath")?.takeIf { it.isNotBlank() }?.let {
            binding.root.postDelayed({ moveFromPath(it) }, 500)
        }
        // 自动化入口：--es usbImage <path> 先定镜像，--ez usbOn true / --ez usbOff true 启停
        intent?.getStringExtra("usbImage")?.takeIf { it.isNotBlank() }?.let {
            binding.usbImageInput.setText(it)
            persistQuietly()
        }
        if (intent?.getBooleanExtra("usbOff", false) == true) {
            binding.usbImageInput.post { usbDisable() }
        } else if (intent?.getBooleanExtra("usbOn", false) == true) {
            binding.usbImageInput.post { usbEnable() }
        }

        // 填充历史日志并订阅新日志
        LogStore.snapshot().forEach { appendLog(it) }
        LogStore.subscribe { appendLog(it) }

        updateUi()

        // 打开应用时请求一次 root；已授权/已拒绝都直接读上次结论，不再弹窗
        Root.bindState(File(filesDir, "root_state"))
        Thread {
            val st = Root.requestOnce { LogStore.log(it) }
            runOnUiThread {
                updateRootStatusUi(st == Root.State.GRANTED)
                // 拿到结论后再探测网卡，避免「先探测失败、后授权成功」的错位
                detectAndFill(silent = true)
            }
        }.start()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    /**
     * 自动探测有线网卡并回填配置；探测后做 PXE 兼容性检测，不可用则禁止启动。
     * [silent] 为 true 时只更新界面和日志，不弹任何 toast / 提示框（启动时用，避免每次开 App 都被网卡提示打断）。
     */
    /**
     * 网卡地址 → 配置同步（重新检测网卡、切换出口网卡都走这里）。
     *
     * - 有可用 IPv4：IP / 掩码 / 网关 / 地址池全部跟着网卡走，
     *   避免换了网络、地址变了还拿旧 IP 起服务；
     * - 没有 IP，或只有 169.254.x.x 链路本地（OTG 网卡刚插上、路由器还没发地址）：
     *   直接覆盖成默认独立组网地址，启动时由 root 配上去，不留过期的旧值。
     *
     * 返回一句人话说明，供日志和 toast 用。
     */
    private fun syncConfigFromNic(ifName: String, ip: String, prefixLen: Int, gateway: String?): String {
        val defaultIp = "192.168.66.1"
        val defaultMask = "255.255.255.0"
        val usable = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(ip) && !ip.startsWith("169.254.")
        return if (usable) {
            val mask = EthAutoDetector.prefixToMask(prefixLen)
            binding.ipInput.setText(ip)
            binding.netmaskInput.setText(mask)
            binding.gatewayInput.setText(gateway ?: ip)
            val base = ip.substringBeforeLast('.')
            binding.rangeInput.setText("$base.10-$base.200")
            "$ifName 有 IP $ip/$prefixLen（掩码 $mask，网关 ${gateway ?: "-"}），配置已跟随网卡更新"
        } else {
            binding.ipInput.setText(defaultIp)
            binding.netmaskInput.setText(defaultMask)
            binding.gatewayInput.setText(defaultIp)
            val base = defaultIp.substringBeforeLast('.')
            binding.rangeInput.setText("$base.10-$base.200")
            "$ifName 当前没有 IP，已改用默认地址 $defaultIp/$defaultMask，" +
                "地址池 $base.10-$base.200，启动时自动配置"
        }
    }

    private fun detectAndFill(silent: Boolean = false) {
        LogStore.log("正在检测 root 权限与有线网卡…")
        Thread {
            val rooted = Root.isRooted()
            runOnUiThread { updateRootStatusUi(rooted) }
            if (!rooted) {
                runOnUiThread {
                    currentCompat = null
                    binding.tvEthCompat.text = "❌ 无 root 权限，无法检测网卡兼容性"
                    binding.tvEthCompat.setTextColor(getColor(R.color.compat_no))
                    LogStore.log("无 root 权限，无法自动探测网卡。本次启动不再重复请求；在 KernelSU/Magisk 授权后点「Root 重新检测」即可。")
                    if (!silent) toast("无 root 权限，无法自动探测网卡", true)
                    updateUi()
                }
                return@Thread
            }
            // 多网卡：扫描全部 eth*/enx*，先筛能用的，再挑一张做 PXE 出口
            val nics = EthAutoDetector.scanNics()
            val savedIface = ConfigStore.load(this).iface
            // 先筛掉共享模式驱动（收不到 DHCP 广播，做不了 PXE）
            // 只留驱动明确的网卡；cdc_ncm / cdc_ether / cdc_eem / rndis 这类共享模式驱动一律不作 PXE 出口
            val capable = nics.filter {
                it.driver.isNotBlank() && it.driver !in EthAutoDetector.sharedModeDrivers()
            }
            // 选择顺序：上次保存且插着网线 > 插着网线且有 IP > 插着网线 > 有 IP > 第一张
            val pick = capable.firstOrNull { it.ifName == savedIface && it.carrier }
                ?: capable.firstOrNull { it.carrier && it.ipAddr.isNotBlank() }
                ?: capable.firstOrNull { it.carrier }
                ?: capable.firstOrNull { it.ipAddr.isNotBlank() }
                ?: capable.firstOrNull()
            if (nics.isNotEmpty() && capable.isEmpty()) {
                LogStore.log(
                    "⚠ 检测到 ${nics.size} 张网卡，但驱动都是共享模式（" +
                        nics.joinToString("，") { "${it.ifName}/${it.driver}" } +
                        "），不支持作 PXE 出口，请换 r8152 / ax88179 等网卡"
                )
            }
            // 兼容性检测走 root sysfs，放在工作线程执行
            val compat = pick?.let { EthAutoDetector.checkEthCompatibility(it.ifName) }
            if (nics.size > 1) {
                LogStore.log(
                    "检测到 ${nics.size} 张有线网卡：" + nics.joinToString("，") {
                        "${it.ifName}(${it.driver}, ${it.linkText()}, ${it.ipText()})"
                    }
                )
            }
            runOnUiThread {
                currentCompat = compat
                renderNicList(nics, pick?.ifName ?: savedIface)
                if (pick != null) {
                    binding.ifaceInput.setText(pick.ifName)
                    val note = syncConfigFromNic(pick.ifName, pick.ipAddr, pick.prefixLen, pick.gateway)
                    LogStore.log(
                        "自动识别有线网卡 ${pick.ifName}：$note" +
                            if (nics.size > 1) "（共 ${nics.size} 张，其余为备用）" else ""
                    )
                    persistQuietly()
                    if (!silent) toast(note)
                    if (compat != null) {
                        binding.tvEthCompat.text = if (pick.ipAddr.isBlank()) {
                            compat.hintText + "（尚未配置 IP，启动时自动配置）"
                        } else {
                            compat.hintText
                        }
                        binding.tvEthCompat.setTextColor(
                            getColor(if (compat.isOkForPxe) R.color.compat_ok else R.color.compat_no)
                        )
                        LogStore.log(compat.hintText)
                    }
                } else if (nics.isNotEmpty()) {
                    // 有网卡，但驱动都是共享模式：不给出口，也不静默退回到不支持的那张
                    LogStore.log("root 正常，但 ${nics.size} 张网卡的驱动都不支持作 PXE 出口。")
                    if (!silent) {
                        toast(
                            if (nics.size == 1) {
                                "${nics[0].ifName}（${nics[0].driver}）不支持 PXE，请换 r8152 / ax88179 网卡"
                            } else {
                                "${nics.size} 张网卡（" +
                                    nics.joinToString("/") { it.driver } + "）都不支持 PXE，请换 r8152 / ax88179 网卡"
                            },
                            true
                        )
                    }
                    binding.tvEthCompat.text =
                        "❌ 检测到 ${nics.size} 张网卡（" +
                        nics.map { "${it.ifName}/${it.driver.ifBlank { "未知" }}" }.joinToString("、") +
                        "），驱动都是共享模式，不能作 PXE 出口"
                    binding.tvEthCompat.setTextColor(getColor(R.color.compat_no))
                    if (!silent) showUnsupportedNicDialog(nics)
                } else {
                    LogStore.log("root 正常，但未找到 eth 有线网卡。请确认 OTG 网卡已插好并已被系统识别。")
                    if (!silent) toast("未检测到有线网卡")
                    binding.tvEthCompat.text = "❌ 未识别有线网卡，PXE 不可用"
                    binding.tvEthCompat.setTextColor(getColor(R.color.compat_no))
                }
                updateUi()
                if (!silent) maybeAskNicChoice(nics, capable, pick)
                if (pendingAutostart) {
                    pendingAutostart = false
                    toggle()
                }
            }
        }.start()
    }

    /** 更新顶部 Root 状态指示：已授权显示绿色，未授权显示红色。 */
    private fun updateRootStatusUi(rooted: Boolean) {
        binding.rootStatusText.text = if (rooted) "Root：已授权 ✓" else "Root：未授权 ✗"
        binding.rootStatusText.setTextColor(getColor(if (rooted) R.color.root_ok else R.color.root_no))
        binding.rootStatusSetting.text =
            if (rooted) "Root：已授权 ✓" else "Root：未授权 ✗（PXE 服务无法启动，请到 KernelSU / Magisk 里授权）"
        binding.rootStatusSetting.setTextColor(getColor(if (rooted) R.color.root_ok else R.color.root_no))
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            binding.logView.append("$line\n")
            // 只在日志面板可见时滚动（否则 GONE 状态下 scrollTo 会越界，看起来像「日志是空的」）
            if (binding.logPanel.visibility == View.VISIBLE) {
                binding.logView.post { scrollLogToBottom() }
            }
        }
    }

    /** 把日志滚到末尾；按实际内容高度计算，避免 GONE 状态下 scrollTo 越界。 */
    private fun scrollLogToBottom() {
        val v = binding.logView
        if (v.height == 0) return
        val layout = v.layout ?: return
        val viewPort = v.height - v.paddingTop - v.paddingBottom
        val max = (layout.height - viewPort).coerceAtLeast(0)
        v.scrollTo(0, max)
    }

    private fun applyConfig(c: ServerConfig) {
        binding.ifaceInput.setText(c.iface)
        binding.ipInput.setText(c.ip)
        binding.netmaskInput.setText(c.netmask)
        binding.rangeInput.setText("${c.rangeStart}-${c.rangeEnd}")
        binding.gatewayInput.setText(c.gateway)
        binding.httpPortInput.setText(c.httpPort.toString())
        binding.macWhitelistInput.setText(c.macWhitelist)
        binding.radioBios.isChecked = c.bootMode != "uefi"
        binding.radioUefi.isChecked = c.bootMode == "uefi"
        when (c.bootType) {
            "iso" -> binding.radioIso.isChecked = true
            "img" -> binding.radioImg.isChecked = true
            "kernel" -> binding.radioKernel.isChecked = true
            "ipxe" -> binding.radioIpxe.isChecked = true
        }
        binding.imagePathInput.setText(c.imagePath)
        binding.kernelInput.setText(c.kernelPath)
        binding.initrdInput.setText(c.initrdPath)
        binding.bootArgsInput.setText(c.bootArgs)
        binding.scriptInput.setText(c.scriptPath)
        binding.switchMenu.isChecked = c.menuOn
        binding.menuTimeoutInput.setText(c.menuTimeout.toString())
        binding.switchProxy.isChecked = c.dhcpMode == "proxy"
        binding.usbImageInput.setText(c.usbImagePath)
    }

    private fun collectConfig(): ServerConfig {
        val range = binding.rangeInput.text.toString().trim().split("-")
        val c = ServerConfig()
        c.iface = binding.ifaceInput.text.toString().trim().ifEmpty { "eth0" }
        c.ip = binding.ipInput.text.toString().trim().ifEmpty { "192.168.6.1" }
        c.netmask = binding.netmaskInput.text.toString().trim().ifEmpty { "255.255.255.0" }
        c.rangeStart = if (range.size >= 1) range[0].trim() else c.rangeStart
        c.rangeEnd = if (range.size >= 2) range[1].trim() else c.rangeEnd
        c.gateway = binding.gatewayInput.text.toString().trim().ifEmpty { c.ip }
        c.httpPort = binding.httpPortInput.text.toString().trim().toIntOrNull() ?: 8080
        c.macWhitelist = binding.macWhitelistInput.text.toString().trim()
        c.bootMode = if (binding.radioUefi.isChecked) "uefi" else "bios"
        c.bootType = when {
            binding.radioImg.isChecked -> "img"
            binding.radioKernel.isChecked -> "kernel"
            binding.radioIpxe.isChecked -> "ipxe"
            else -> "iso"
        }
        c.imagePath = binding.imagePathInput.text.toString().trim()
        c.kernelPath = binding.kernelInput.text.toString().trim()
        c.initrdPath = binding.initrdInput.text.toString().trim()
        c.bootArgs = binding.bootArgsInput.text.toString().trim()
        c.scriptPath = binding.scriptInput.text.toString().trim()
        c.menuOn = binding.switchMenu.isChecked
        c.menuTimeout = binding.menuTimeoutInput.text.toString().trim().toIntOrNull() ?: 15000
        c.dhcpMode = if (binding.switchProxy.isChecked) "proxy" else "full"
        c.usbImagePath = binding.usbImageInput.text.toString().trim()
        return c
    }

    private fun validate(c: ServerConfig): String? {
        for (f in listOf(c.ip, c.netmask, c.gateway, c.rangeStart, c.rangeEnd)) {
            if (!NetConfig.isIPv4(f)) return "无效的 IPv4 地址: $f"
        }
        if (c.httpPort !in 1..65535) return "无效的 HTTP 端口: ${c.httpPort}"
        ConfigCheck.validate(c)?.let { return it }
        // 菜单模式下所有目标都是可选项：允许缺省配置，只校验「已填写」的文件
        if (!c.menuOn) {
            if (c.bootType == "iso" && c.imagePath.isBlank()) return "ISO 引导需要填写镜像文件路径"
            if (c.bootType == "img" && c.imagePath.isBlank()) return "虚拟磁盘引导需要填写镜像文件路径"
            if (c.bootType == "kernel" && c.kernelPath.isBlank()) return "内核引导需要填写内核路径"
            if (c.bootType == "ipxe" && c.scriptPath.isBlank()) return "自定义 iPXE 需要填写脚本路径"
        }
        for (p in listOf(c.imagePath, c.kernelPath, c.initrdPath, c.scriptPath)) {
            if (p.isNotBlank() && !File(p).exists()) return "文件不存在: $p"
        }
        if (c.bootType == "img" && c.imagePath.isNotBlank()) {
            if (c.imagePath.endsWith(".iso", true)) return "ISO 光盘请改用「ISO / 安装盘」引导类型"
            val info = DiskLayout.inspect(c.imagePath, cacheDir)
            if (!info.ok) return info.detail
            if (info.kind != DiskLayout.KIND_DISK) return "该文件不是磁盘镜像：${info.detail}"
        }
        return null
    }

    /**
     * 虚拟磁盘直启的「能引导到哪一步」预判。
     * iPXE sanboot 把远端 .img 当本地硬盘挂着，GRUB/内核能读；但内核启动后
     * 只能用系统自带驱动访问磁盘，拿不到这块网络盘，所以带独立根分区的完整系统
     * 会停在 `Waiting for root device`。返回 null 表示没发现明显问题。
     */
    private fun imgBootWarning(c: ServerConfig): String? {
        if (c.bootType != "img" || c.imagePath.isBlank()) return null
        val info = DiskLayout.inspect(c.imagePath, cacheDir)
        if (!info.ok) return null
        val name = nameOf(c.imagePath)
        return when {
            info.hasLinuxRoot -> "「$name」是完整磁盘系统（含独立 Linux 根分区）。\n\n" +
                    "iPXE 的 sanboot 只把镜像当成本地盘给 GRUB/内核读取，内核启动后无法访问这块网络盘，" +
                    "通常会在「Waiting for root device」停住。\n\n" +
                    "实测建议：这类镜像改用「U 盘模式」把 .img 挂成只读磁盘，机器从 USB 磁盘启动即可正常进系统。"
            info.hasWindows && !info.hasBiosBoot && !info.hasEsp ->
                "「$name」像是 Windows 系统盘，iPXE 里一般需要 wimboot 引导，直接 sanboot 可能失败。"
            else -> null
        }
    }

    private fun toggle() {
        if (AppState.running) {
            AppState.running = false
            updateUi()
            startService(Intent(this, PxeService::class.java).setAction(PxeService.ACTION_STOP))
            return
        }
        // root 未授权：直接拒绝，不再反复调 su 弹窗
        if (!Root.isGranted) {
            LogStore.log("禁止启动 PXE：未获得 root 授权（到 KernelSU/Magisk 授权后点「Root 重新检测」）")
            toast("未获得 root 授权，无法启动 PXE", true)
            return
        }
        // U盘模式把手机的 USB 口模拟成存储设备，网卡的 PXE 也走同一个口，两个不能同时跑。
        // usbStarting 也要算：刚点完「U盘模式启动」、进程还没起来的那两秒，缓存还是 false。
        if (usbAliveCache || usbStarting) {
            LogStore.log("禁止启动 PXE：U盘模式正在占用 USB 口")
            toast("U盘模式正在占用 USB 口，先「停止 U盘模式」再启动 PXE", true)
            return
        }
        // 内层硬校验：网卡不可用/未检测时拒绝启动（防 UI 状态异常绕过按钮禁用）
        if (currentCompat?.isOkForPxe != true) {
            LogStore.log("禁止启动：${currentCompat?.hintText ?: "未检测到可用有线网卡"}")
            toast("当前网卡不支持 PXE-DHCP，无法启动", true)
            return
        }
        val cfg = collectConfig()
        val err = validate(cfg)
        if (err != null) {
            toast(err, true)
            return
        }
        ConfigStore.save(this, cfg)
        val warn = imgBootWarning(cfg)
        if (warn != null) {
            LogStore.log("虚拟磁盘直启提示：${warn.replace("\n", " ")}")
            AlertDialog.Builder(this)
                .setTitle("虚拟磁盘直启可能进不了系统")
                .setMessage(warn)
                .setPositiveButton("仍然启动") { _, _ -> prepareWinPayloadThenStart(cfg) }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        prepareWinPayloadThenStart(cfg)
    }

    /**
     * 启动前准备引导载荷：Windows 安装盘 / 第三方 PE 抽齐四件套走 wimboot，
     * 其余镜像（Linux 安装盘、系统盘、PE 结构异常）照样启动，由 helper 走 sanboot。
     *
     * 关键点：这里不再「抽不到就中止」。以前非标准结构 ISO 因为缺固定路径的
     * bootmgr/BCD/boot.sdi/boot.wim 直接失败，表现为点按钮没反应；现在载荷只影响引导路线，
     * 不影响服务启动。
     */
    private fun prepareWinPayloadThenStart(cfg: ServerConfig) {
        val iso = File(cfg.imagePath)
        val isIso = cfg.imagePath.isNotBlank() && cfg.imagePath.endsWith(".iso", true) && iso.isFile
        val dir = File(cfg.winDir())
        val miss = WinPayload.missing(dir)
        LogStore.log("启动前检查：镜像=${cfg.imagePath.ifBlank { "(未选)" }} 是ISO=$isIso 缺少启动文件=${miss.size} 个")
        // 四件套已齐备且就是给这份镜像备的（没有标记=用户手工放的）才直接启动；
        // 换了镜像还留着旧 boot.wim 时不能直接走 wimboot，否则会引导成上一个 PE。
        val stamp = WinPayload.preparedFrom(dir)
        val sameImage = stamp == null || stamp.equals(iso.name, true)
        if (!isIso || (miss.isEmpty() && sameImage)) {
            startPxeServiceNow()
            return
        }
        // 先判镜像类型：Ventoy 结构盘（HotPE / USM）PXE 走不通，直接引导用户换路线
        if (cfg.bootType == "iso") {
            val probe = PeProbe.inspect(iso)
            LogStore.log("镜像类型探测：${probe.note}")
            if (probe.ventoy) {
                if (AppState.running) {
                    AppState.running = false
                    updateUi()
                    startService(Intent(this, PxeService::class.java).setAction(PxeService.ACTION_STOP))
                }
                promptVentoyImage(cfg, iso)
                return
            }
        }
        toast("正在识别镜像结构，请稍候…", true)
        if (AppState.running) {
            // 抽取后需要 helper 重新注册 HTTP 路由，先停掉再启动
            AppState.running = false
            updateUi()
            startService(Intent(this, PxeService::class.java).setAction(PxeService.ACTION_STOP))
        }
        Thread {
            // 先按 casper 布局认 Linux live ISO：这类盘只能「内核 + initrd 直启，ISO 由 casper 用 url= 自己拉」。
            // sanboot 只能到内核加载完，wimboot 也不适用，所以优先级最高，命中就不再抽 Windows 四件套。
            val linux = try {
                LinuxBoot.prepare(iso, { LogStore.log(it) })
            } catch (e: Exception) {
                LogStore.log("Linux 直启探测异常：${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (linux != null) {
                LogStore.log("引导路线=内核直启（Linux netboot），ISO 由 casper 走 HTTP 自取")
                runOnUiThread {
                    refreshHome()
                    toast("已按 Linux 内核直启（${iso.name}）", true)
                    startPxeServiceNow()
                }
                return@Thread
            }
            val prep = try {
                WinPayload.ensure(iso, dir) { LogStore.log(it) }
            } catch (e: Exception) {
                LogStore.log("引导载荷准备异常：${e.javaClass.simpleName}: ${e.message}")
                WinPayload.Prep(WinPayload.Route.SANBOOT, "异常")
            }
            LogStore.log(
                "引导路线=" +
                        (if (prep.route == WinPayload.Route.WIMBOOT) "wimboot（Windows/PE）" else "sanboot（ISO 直挂）") +
                        "，原因=${prep.note}"
            )
            runOnUiThread {
                refreshHome()
                if (prep.route == WinPayload.Route.SANBOOT) {
                    toast("已按 ISO 直挂引导（sanboot）", true)
                }
                startPxeServiceNow()
            }
        }.start()
    }

    /**
     * Ventoy 结构 PE 盘的引导建议。
     *
     * 实测：iPXE sanboot 挂上这类 ISO 后停在
     * `Registered SAN device 0x00 / Booting from SAN device 0x00 / Missing helper.`，
     * 因为 Ventoy 的启动链要它自己的 stage2 helper；把 wim 单独抽出来也不行
     * （HotPE 的 Boot.wim 是完整 Win11 企业版镜像：配微软 BCD 黑屏，配自带 BCD 0xc000000f）。
     * 所以这里不硬试，直接把用户导向 U 盘模式（光驱挂载，由电脑从 USB 启动）。
     */
    private fun promptVentoyImage(cfg: ServerConfig, iso: File) {
        val mb = iso.length() / 1048576
        val limitMb = PeProbe.CDROM_LIMIT / 1048576
        val fits = iso.length() <= PeProbe.CDROM_LIMIT
        LogStore.log("Ventoy 盘不适用 PXE：${iso.name}（${mb}MB，U盘模式上限 ${limitMb}MB，可挂=$fits）")
        val msg = buildString {
            append("iPXE 只会把 ISO 当普通光盘挂载，启动时会停在：\n")
            append("Registered SAN device 0x00 / Booting from SAN device 0x00 / Missing helper.\n\n")
            append("这类镜像的根目录有 ventoy.dat，启动链依赖 Ventoy 自己的引导程序和外置工具包，")
            append("把 wim 单独抽出来也起不来（HotPE 的 Boot.wim 其实是完整 Windows 11 镜像：")
            append("配微软 BCD 纯黑屏，配它自带 BCD 报 0xc000000f）。\n\n")
            if (fits) {
                append("建议改用「U 盘模式」：把 ${iso.name} 挂成只读光驱，电脑从 USB 启动，")
                append("Ventoy 引导链是完整的，能正常进它的菜单。")
            } else {
                append("这个 ISO 有 ${mb} MB，超过 U 盘模式的光驱上限 ${limitMb} MB，挂不上。")
                append("只能用 Ventoy 实体 U 盘（Ventoy2Disk 制作后把该 ISO 拷进 U 盘根目录）引导。")
            }
        }
        showThemedDialog(
            if (fits) "这类 PE 建议用 U 盘模式" else "这个 ISO 超过 U 盘模式上限",
            msg,
            if (fits) "改用 U 盘模式" else "仍然尝试 PXE",
            "取消"
        ) {
            if (fits) {
                binding.usbImageInput.setText(iso.absolutePath)
                persistQuietly()
                selectTab(TAB_USB)
                toast("已切到 U 盘页，点「U 盘模式启动」即可挂载")
                LogStore.log("Ventoy 盘已转为 U 盘模式：${iso.absolutePath}")
            } else {
                LogStore.log("用户选择仍然尝试 PXE 引导")
                startPxeServiceNow()
            }
        }
    }

    /** 正在等网卡链接（r8152 重新枚举的几秒），避免重复点启动拉出多个 helper。 */
    @Volatile private var nicWaiting = false

    /**
     * 真正拉起 helper 进程（原 toggle() 的启动部分）。
     *
     * 起服务前先「等待网卡链接」：刚退出 U盘模式时 r8152 会短暂消失再重新枚举，
     * 此时直接起服务，helper 会报 Cannot find device "eth0"，1 秒后又被网卡守卫停掉，
     * 表现为点了启动却立刻回到「未启动」。这里最多等 8 秒，网卡回来再起。
     */
    private fun startPxeServiceNow() {
        if (nicWaiting) return
        val iface = binding.ifaceInput.text.toString().trim().ifBlank { "eth0" }
        val nicIssue = NicWatch.reason(iface)
        LogStore.log("启动前网卡检查：$iface → ${nicIssue ?: "链路正常"}")
        if (nicIssue != null) {
            nicWaiting = true
            LogStore.log("等待网卡链接：$iface 尚未就绪，最多等 8 秒…")
            toast("等待网卡链接…")
            updateUi()
            Thread {
                var ready = false
                for (i in 1..8) {
                    Thread.sleep(1000)
                    if (NicWatch.reason(iface) == null) {
                        ready = true
                        LogStore.log("等待网卡链接：第 $i 秒已就绪（$iface）")
                        break
                    }
                }
                nicWaiting = false
                runOnUiThread {
                    if (ready) {
                        startPxeServiceInner()
                    } else {
                        LogStore.log("等待网卡链接超时：$iface 仍不可用，已取消启动")
                        toast("有线网卡未就绪，已取消启动", true)
                        updateUi()
                    }
                }
            }.start()
            return
        }
        startPxeServiceInner()
    }

    private fun startPxeServiceInner() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, PxeService::class.java).setAction(PxeService.ACTION_START)
        )
        AppState.running = true
        updateUi()
    }

    // ===== U盘模式（USB mass storage，独立于 PXE）=====

    /** 启用 U盘模式：ISO 挂成只读光驱，IMG/RAW/定长 VHD 挂成只读磁盘。 */
    /** 状态页的「U盘模式启动 / 停止」：没选镜像就跳去 U盘页选，选了就直接挂/卸载。 */
    private fun toggleUsbFromHome() {
        if (usbAliveCache) {
            toast("正在停止 U盘模式…")
            usbDisable()
            return
        }
        // 模式互斥：PXE 在跑时不允许再挂 U 盘（会抢 r8152 的 OTG 口，PXE 立刻断网）
        if (AppState.running) {
            LogStore.log("禁止启用 U盘模式：PXE 正在运行（两种模式互斥，一次只能跑一种）")
            toast("PXE 正在运行，先「停止 PXE」再启用 U盘模式", true)
            return
        }
        val path = binding.usbImageInput.text.toString().trim()
        if (path.isBlank() || !File(path).isFile) {
            toast("还没有可挂的镜像，先去「U盘」页选一个", true)
            selectTab(TAB_USB)
            return
        }
        usbEnable()
    }

    // U盘 helper 是否在跑：su 查进程比较慢，每 2 秒在后台线程刷新一次，UI 只读缓存
    @Volatile private var usbAliveCache = false
    @Volatile private var usbAliveChecking = false
    // 启动/停止过程中的中间态，避免点完按钮后状态行毫无反馈
    @Volatile private var usbStarting = false
    @Volatile private var usbLastError = ""
    // 上一次展示给「状态页大标题」的 U盘运行态，用于在切换时刷新标题/顶栏
    private var lastUsbAliveShown = false

    private fun refreshHomeUsbBtn() {
        val path = binding.usbImageInput.text.toString().trim()
        val name = if (path.isBlank()) "" else File(path).name
        applyHomeUsbUi(usbAliveCache, name)
        if (usbAliveChecking) return
        usbAliveChecking = true
        Thread {
            val alive = try {
                Root.isUsbHelperAlive()
            } catch (_: Exception) {
                false
            }
            usbAliveCache = alive
            usbAliveChecking = false
            runOnUiThread {
                val p = binding.usbImageInput.text.toString().trim()
                val n = if (p.isBlank()) "" else File(p).name
                applyHomeUsbUi(alive, n)
            }
        }.start()
    }

    private fun applyHomeUsbUi(alive: Boolean, name: String) {
        binding.btnUsbBoot.text = if (alive) "停止 U盘模式" else "U盘模式启动"

        val st = readUsbState()

        val hint = when {
            usbStarting -> "正在挂载 " + (if (name.isBlank()) "镜像" else name) + "，请稍候…"
            alive -> {
                val mode = if (st["mode"] == "disk") "磁盘" else "光驱"
                val img = st["image"]?.let { File(it).name } ?: name
                "已挂载 " + img + "（只读" + mode + "，电脑上会多出一个可启动 U盘）"
            }
            usbLastError.isNotBlank() -> "失败原因：" + usbLastError
            else -> ""
        }
        if (hint.isBlank()) {
            binding.tvUsbBootHint.visibility = View.GONE
        } else {
            binding.tvUsbBootHint.visibility = View.VISIBLE
            binding.tvUsbBootHint.text = hint
        }

        // U盘模式改变了运行态：让顶栏徽标与「服务状态」大标题一起跟着变
        if (alive != lastUsbAliveShown) {
            lastUsbAliveShown = alive
            updateUi()
        }
    }

    private fun usbEnable() {
        // root 未授权：U盘模式靠 root 改 configfs，直接拒绝，避免反复弹授权框
        if (!Root.isGranted) {
            LogStore.log("禁止启用 U盘模式：未获得 root 授权")
            toast("未获得 root 授权，无法启用 U盘模式", true)
            return
        }
        // 模式互斥：PXE 正在跑就不要挂 U 盘。U盘模式会把 r8152 从 host 模式抢成 device/peripheral，
        // 实测 PXE 的 eth0 会立刻消失，等于把正在提供服务的客户端全断掉。
        if (AppState.running) {
            LogStore.log("禁止启用 U盘模式：PXE 正在运行（两种模式互斥，一次只能跑一种）")
            toast("PXE 正在运行，先「停止 PXE」再启用 U盘模式", true)
            return
        }
        val path = binding.usbImageInput.text.toString().trim()
        if (path.isEmpty() || !File(path).isFile) {
            toast("请先选择 U盘镜像（.iso 或 .img）", true)
            return
        }
        val isIso = path.endsWith(".iso", true)
        val isDisk = Regex("\\.(img|raw|vhd)$", RegexOption.IGNORE_CASE).containsMatchIn(path)
        if (!isIso && !isDisk) {
            toast("只支持 .iso / .img / .raw / 定长 .vhd（VHDX、动态 VHD 不支持）", true)
            return
        }
        // 挂载前先校验镜像结构：光驱必须是 ISO/UDF，磁盘必须有 MBR/GPT 且在文件范围内的分区，
        // 否则机器侧认不到盘，只会看到「无可启动设备」。
        val info = DiskLayout.inspect(path, cacheDir)
        if (!info.ok) {
            LogStore.log("U盘模式拒绝：${info.detail}")
            toast("镜像不可用：${info.detail}", true)
            return
        }
        if (isIso && info.kind != DiskLayout.KIND_ISO) {
            toast("该文件不是 ISO/UDF 光盘镜像，无法按光驱挂载", true)
            return
        }
        if (!isIso && info.kind != DiskLayout.KIND_DISK) {
            toast("该文件不是磁盘镜像：${info.detail}", true)
            return
        }
        LogStore.log("U盘镜像校验通过：${info.summary()}")
        // cdrom LUN 的内核硬上限：1151999 个 2048 字节块（≈2.36GB），超过会被静默截断
        if (isIso) {
            val limit = 1151999L * 2048L
            val size = File(path).length()
            if (size > limit) {
                val mb = size / 1024 / 1024
                LogStore.log("U盘模式拒绝：ISO ${mb}MB 超过光驱模式上限 2.36GB")
                showThemedDialog(
                    "ISO 太大，光驱挂不上",
                    "光驱模式受内核限制，最多只认 2.36GB，这个 ISO 有 ${mb} MB。" +
                        "强行挂上去会被静默截断，装机会中途失败。\n\n" +
                        "建议改走 PXE：手机当服务器、电脑通过网络启动，没有大小限制。",
                    "改走 PXE 安装",
                    "取消"
                ) {
                    binding.imagePathInput.setText(path)
                    persistQuietly()
                    LogStore.log("已把该 ISO 设为 PXE 镜像，跳转到 PXE 页")
                    selectTab(TAB_BOOT)
                    toast("已切到 PXE 页，点「启动」后让电脑网络启动")
                }
                return
            }
        }
        val cdrom = if (isIso) 1 else 0
        persistQuietly()
        LogStore.log("启用 U盘模式：$path（${if (isIso) "只读光驱" else "只读磁盘"}）")
        toast("正在启用 U盘模式…")
        usbStarting = true
        usbLastError = ""
        refreshHomeUsbBtn()
        Thread {
            if (Root.isUsbHelperAlive()) {
                usbStarting = false
                runOnUiThread {
                    toast("U盘模式已在运行，请先停止")
                    refreshHomeUsbBtn()
                }
                return@Thread
            }
            usbLogPath().delete()
            usbStatusPath().delete()
            val kv = listOf(
                "imagePath=$path",
                "cdrom=$cdrom",
                "logPath=${usbLogPath().absolutePath}",
                "statusPath=${usbStatusPath().absolutePath}",
                "stopPath=${usbStopPath().absolutePath}",
                "statePath=${usbStatePath().absolutePath}",
            ).joinToString("\n")
            val b64 = java.util.Base64.getEncoder().encodeToString(kv.toByteArray(Charsets.UTF_8))
            val res = Root.startUsbHelper(
                packageCodePath, b64,
                usbLogPath().absolutePath,
                usbStatusPath().absolutePath,
                usbStopPath().absolutePath,
            )
            if (!res.ok) LogStore.log("启动 UsbHelper 失败：${res.output}")
            // 等 UsbHelper 写出状态（挂载大文件一般 1~3 秒）
            var waited = 0
            while (waited < 10000 && !usbStatusPath().exists()) {
                Thread.sleep(300)
                waited += 300
            }
            val st = readUsbState()
            when (st["state"]) {
                "attached" -> {
                    usbLastError = ""
                    LogStore.log("U盘模式已启用（${if (isIso) "只读光驱" else "只读磁盘"}）：$path")
                }
                "error" -> {
                    usbLastError = usbErrorText(st["error"] ?: "未知错误")
                    LogStore.log("U盘模式启用失败：${st["error"]}")
                }
                else -> {
                    // helper 没写出状态：多半是 root 没授权 / 进程起不来
                    usbLastError = if (!res.ok) "无法启动 U盘模式进程（Root 是否已授权？）"
                    else "挂载超时，没等到 U盘状态（可看 U盘页日志）"
                    LogStore.log("U盘模式未进入可用状态：${res.output}")
                }
            }
            usbStarting = false
            runOnUiThread {
                refreshUsbStatus()
                refreshHomeUsbBtn()
            }
        }.start()
    }

    private fun usbDisable() {
        toast("正在停止 U盘模式…")
        usbStarting = true
        refreshHomeUsbBtn()
        Thread {
            Root.stopUsbHelper(usbStopPath().absolutePath)
            usbLastError = ""
            usbStarting = false
            usbAliveCache = false
            LogStore.log("U盘模式已停止，可以拔线")
            runOnUiThread {
                refreshUsbStatus()
                refreshHomeUsbBtn()
            }
        }.start()
    }

    /** 把 UsbHelper 的英文错误码翻译成可执行的中文提示。 */
    private fun usbErrorText(code: String): String = when (code.substringBefore(':')) {
        "host_mode" -> "USB 口仍是主机模式：已自动尝试切到设备模式但失败。请拔掉 USB 网卡/OTG，用数据线把手机连到电脑后再点「启用」"
        "gadget_unavailable" -> "系统里没有可用的 USB gadget 节点，当前 ROM 的内核可能不支持 mass_storage"
        "configfs_unavailable" -> "内核未开启 configfs 的 usb_gadget（该 ROM 不支持 U盘模式）"
        "config_unavailable" -> "gadget 的 configuration 不唯一，出于安全不自动操作"
        "function_busy" -> "U盘功能名已被占用（可能是上次异常退出），重启手机后再试"
        "attach_failed" -> "挂载镜像失败：${code.substringAfter(':', "")}"
        "image_too_large_cdrom" -> "光盘模式最多只认 2.36GB，这个 ISO 会被截断：请改用 wimboot 装配，或换更小的 ISO"
        "usb_attach_failed" -> "绑定 U 盘没成功（系统在反复抢占用 USB）：请重插一次数据线，再点「启动 U盘模式」"
        "bind_busy" -> "USB 正被系统占用（adb 在重绑），请再点一次「启动 U盘模式」"
        "bind_failed" -> "重新绑定 USB 控制器未生效，请重插数据线后再试"
        "unbind_failed" -> "无法解绑 USB 控制器（内核没接受空值）"
        "controller_changed" -> "USB 控制器状态发生了变化，请重插数据线后再试"
        "restore_failed" -> "上次 U盘状态没清理干净，重启手机后再试"
        "restore_timeout" -> "停止时清理超时（USB 被系统占用或电脑正在读盘），已强制退出：请拔插一次数据线，再重新启用"
        "lun_readonly_failed" -> "只读属性没生效，镜像可能正被其它程序占用"
        "lun_cdrom_failed" -> "光驱属性没生效，该镜像可能不是标准 ISO"
        "lun_file_mismatch" -> "内核挂载的镜像路径与请求不一致，请重新导入镜像"
        "lun_file_empty" -> "内核没有接受镜像路径（文件可能权限不足）"
        "image_missing" -> "镜像文件不存在或已损坏"
        "image_symlink" -> "镜像不能是软链接"
        else -> code
    }

    /** 读 UsbHelper 写的状态文件（state / image / mode / host / error）。 */
    private fun readUsbState(): Map<String, String> {
        val m = HashMap<String, String>()
        try {
            val f = usbStatusPath()
            if (f.exists()) {
                f.readText().split("\n").forEach { line ->
                    val i = line.indexOf('=')
                    if (i > 0) m[line.substring(0, i)] = line.substring(i + 1)
                }
            }
        } catch (_: Exception) {
        }
        return m
    }

    /** 刷新 U盘页的状态文案。 */
    private fun refreshUsbStatus() {
        val st = readUsbState()
        val mode = if (st["mode"] == "disk") "U盘" else "光驱"
        val image = st["image"] ?: ""
        var title = "未启用"
        var hint = if (image.isNotBlank()) "镜像：" + nameOf(image) else "先选择要挂载的 ISO"
        var ok = false
        when (st["state"]) {
            "attached" -> {
                ok = true
                if (st["host"] == "1") {
                    title = "已启用 · 电脑已识别"
                    hint = "电脑上会多出一个只读$mode，开机时在启动菜单里选它即可"
                } else {
                    title = "已启用 · 等待电脑连接"
                    hint = "把数据线插到电脑，识别后这里会变成「电脑已识别」"
                }
            }
            "error" -> {
                title = "启用失败"
                hint = "原因：" + usbErrorText(st["error"] ?: "未知") + "\n详见「设置 → 运行日志」"
            }
            "stopped" -> {
                title = "已停止"
                hint = "可以拔线了"
            }
        }
        binding.usbStatus.text = title
        binding.usbStatus.setTextColor(getColor(if (ok) R.color.compat_ok else R.color.text_primary))
        binding.usbHint.text = hint
    }

    /** 切换底部标签页（状态 / 启动 / U盘 / 日志）。 */
    private fun selectTab(tab: Int) {
        currentTab = tab
        binding.pageStatus.visibility = if (tab == TAB_STATUS) View.VISIBLE else View.GONE
        binding.pageBoot.visibility = if (tab == TAB_BOOT) View.VISIBLE else View.GONE
        binding.pageSettings.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        binding.logPanel.visibility = View.GONE
        binding.clientPanel.visibility = if (tab == TAB_CLIENTS) View.VISIBLE else View.GONE
        binding.pageUsb.visibility = if (tab == TAB_USB) View.VISIBLE else View.GONE
        binding.pageImages.visibility = if (tab == TAB_IMAGES) View.VISIBLE else View.GONE

        val brand = getColor(R.color.brand)
        val inactive = getColor(R.color.tab_inactive)
        val pill = themeDrawable(R.attr.psTabPill)
        fun style(container: View, icon: android.widget.ImageView, label: TextView, idx: Int) {
            val on = idx == tab
            container.background = if (on) pill?.constantState?.newDrawable()?.mutate() else null
            icon.setColorFilter(if (on) brand else inactive)
            label.setTextColor(if (on) brand else inactive)
            label.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        style(binding.tabStatus, binding.icStatus, binding.lbStatus, TAB_STATUS)
        style(binding.tabBoot, binding.icBoot, binding.lbBoot, TAB_BOOT)
        style(binding.tabImages, binding.icImages, binding.lbImages, TAB_IMAGES)
        style(binding.tabClients, binding.icClients, binding.lbClients, TAB_CLIENTS)
        style(binding.tabUsb, binding.icUsb, binding.lbUsb, TAB_USB)
        style(binding.tabSettings, binding.icSettings, binding.lbSettings, TAB_SETTINGS)
        if (tab == TAB_STATUS) refreshHome()
        if (tab == TAB_USB) refreshUsbStatus()
        if (tab == TAB_IMAGES) renderImages()
        if (tab == TAB_CLIENTS) renderClients()
        refreshHomeUsbBtn()
        if (tab == TAB_SETTINGS) refreshSettings()
    }

    /** 进程重启后把磁盘上的 app.log 尾部灌进日志视图，避免「日志页一片空白」。 */
    private fun seedLogFromFile() {
        val f = File(filesDir, "app.log")
        if (!f.isFile) return
        try {
            val lines = f.readLines()
            if (lines.isEmpty()) return
            val tail = if (lines.size > 300) lines.subList(lines.size - 300, lines.size) else lines
            binding.logView.text = tail.joinToString("\n") + "\n"
        } catch (_: Exception) {
        }
    }

    // ===== 设置页：主题 / 日志 / 关于 =====

    private fun uiPrefs() = getSharedPreferences(UI_PREFS, MODE_PRIVATE)

    private fun currentThemeKey(): String = uiPrefs().getString(KEY_THEME, THEME_GLASS) ?: THEME_GLASS

    private fun themeLabel(key: String): String = when (key) {
        THEME_DAY -> getString(R.string.theme_day)
        THEME_NIGHT -> getString(R.string.theme_night)
        THEME_SYSTEM -> getString(R.string.theme_system)
        else -> getString(R.string.theme_glass)
    }

    /**
     * 应用主题。必须在 super.onCreate / setContentView 之前调用，只挑 style。
     *
     * 这里刻意不碰 AppCompatDelegate（夜间模式在 LiteBootApp 里设过），
     * 否则切换主题时「页面自己 recreate」和「AppCompat 因夜间模式变化再 recreate」
     * 会叠在一起，偶发闪退。
     */
    private fun applyTheme() {
        val key = currentThemeKey()
        val night = when (key) {
            THEME_NIGHT -> true
            THEME_SYSTEM -> systemInNight()
            else -> false
        }
        setTheme(
            when (key) {
                THEME_DAY -> R.style.Theme_PxePhone_Day
                THEME_NIGHT -> R.style.Theme_PxePhone_Night
                THEME_SYSTEM -> if (night) R.style.Theme_PxePhone_Night else R.style.Theme_PxePhone_Day
                else -> R.style.Theme_PxePhone
            }
        )
    }

    /**
     * 安全重建页面：避开弹窗 dismiss 的同一帧、以及已经在退出 / 已销毁的状态，
     * 避免「Activity 正在重建又被要求重建」这类偶发闪退。
     */
    private fun recreateSafely() {
        if (isFinishing || isDestroyed) return
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            try {
                recreate()
            } catch (e: Throwable) {
                LogStore.log("页面重建失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * 玻璃主题用玻璃质感图标，其余主题用默认蓝色图标。
     * Android 没有运行时改图标的接口，这里靠两个 launcher-alias 启停实现。
     */
    private fun syncLauncherIcon(key: String) {
        val wantGlass = key == THEME_GLASS
        val glass = ComponentName(packageName, "com.liteboot.app.LauncherGlass")
        val normal = ComponentName(packageName, "com.liteboot.app.LauncherDefault")
        val enable = if (wantGlass) glass else normal
        val disable = if (wantGlass) normal else glass
        try {
            val pm = packageManager
            if (pm.getComponentEnabledSetting(enable) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(
                    enable,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            if (pm.getComponentEnabledSetting(disable) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                pm.setComponentEnabledSetting(
                    disable,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        } catch (e: Exception) {
            LogStore.log("切换桌面图标失败：${e.message}")
        }
    }

    /** 系统当前是否深色模式，「跟随系统」主题据此在日间 / 夜间两套之间切换。 */
    private fun systemInNight(): Boolean =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** 主题选择弹窗：同一个页面里只允许存在一个，避免连点叠出多层弹窗。 */
    private var themeDialog: AlertDialog? = null

    private fun showThemePicker() {
        if (themeDialog?.isShowing == true) return
        val keys = arrayOf(THEME_GLASS, THEME_DAY, THEME_NIGHT, THEME_SYSTEM)
        val labels = arrayOf(
            "${getString(R.string.theme_glass)}（半透明卡片 + 渐变底）",
            "${getString(R.string.theme_day)}（纯白扁平）",
            "${getString(R.string.theme_night)}（深色，夜间护眼）",
            "${getString(R.string.theme_system)}（随手机深色模式自动切换）",
        )
        val cur = keys.indexOf(currentThemeKey()).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.theme_pick_title)
            .setSingleChoiceItems(labels, cur) { d, which ->
                val key = keys[which]
                if (key == currentThemeKey()) {
                    d.dismiss()
                    return@setSingleChoiceItems
                }
                uiPrefs().edit().putString(KEY_THEME, key).apply()
                LogStore.log("主题切换为 ${themeLabel(key)}")
                d.dismiss()
                // 先换桌面图标（此刻页面还活着，避免在重建过程中改组件状态）
                syncLauncherIcon(key)
                val mode = ThemeMode.nightMode(key)
                if (androidx.appcompat.app.AppCompatDelegate.getDefaultNightMode() != mode) {
                    // 夜间模式变化交给 AppCompat 统一重建，不再自己 recreate，避免重建两次
                    androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(mode)
                } else {
                    recreateSafely()
                }
            }
            .setNegativeButton("取消", null)
            .create()
            .also { themeDialog = it }
            .show()
    }

    /** 刷新设置页上的当前值（主题名、日志行数、版本号）。 */
    private fun refreshSettings() {
        binding.valTheme.text = themeLabel(currentThemeKey())
        val lines = binding.logView.text?.count { it == '\n' } ?: 0
        binding.valLog.text = if (binding.logView.text.isNullOrBlank()) "暂无日志" else "共 $lines 行，点开查看"
        binding.valAbout.text = "v" + appVersionName() + " · 版本信息与说明"
        refreshNicList()
    }

    private fun openLogPanel() {
        LogStore.log("打开日志面板")
        binding.logPanel.visibility = View.VISIBLE
        binding.logView.post { scrollLogToBottom() }
    }

    private fun closeLogPanel() {
        binding.logPanel.visibility = View.GONE
        refreshSettings()
    }

    // ===== 主题化浮动提示（替代系统 Toast）=====
    private var hintView: TextView? = null
    private var hintHide: Runnable? = null

    /**
     * 底部浮动提示。背景取 ?attr/psBar：玻璃主题下就是玻璃胶囊，日间纯白、夜间深色，
     * 不再出现系统 Toast 那种与主题不搭的灰底。
     */
    private fun toast(msg: String, long: Boolean = false) {
        runOnUiThread {
            val content = findViewById<android.widget.FrameLayout>(android.R.id.content) ?: return@runOnUiThread
            var chip = hintView
            if (chip == null || chip.parent == null) {
                val tv = TextView(this).apply {
                    setPadding(dpi(20), dpi(12), dpi(20), dpi(12))
                    setTextColor(getColor(R.color.text_primary))
                    textSize = 13.5f
                    gravity = android.view.Gravity.CENTER
                    maxWidth = resources.displayMetrics.widthPixels - dpi(72)
                    background = themeDrawable(R.attr.psBadge)
                    elevation = dpi(8).toFloat()
                }
                val lp = android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                lp.bottomMargin = dpi(112)
                content.addView(tv, lp)
                hintView = tv
                chip = tv
            }
            val view = chip ?: return@runOnUiThread
            view.text = msg
            view.animate().cancel()
            view.visibility = View.VISIBLE
            view.alpha = 0f
            view.translationY = dpi(10).toFloat()
            view.animate().alpha(1f).translationY(0f).setDuration(160).start()
            hintHide?.let { view.removeCallbacks(it) }
            val hide = Runnable {
                view.animate().alpha(0f).setDuration(200)
                    .withEndAction { view.visibility = View.GONE }
                    .start()
            }
            hintHide = hide
            view.postDelayed(hide, if (long) 2600L else 1800L)
        }
    }

    private fun dpi(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 从当前主题里取 drawable 属性（psCard / psTabPill 等），主题切换后自动跟着变。 */
    private fun themeDrawable(attr: Int): android.graphics.drawable.Drawable? {
        val ta = obtainStyledAttributes(intArrayOf(attr))
        val d = ta.getDrawable(0)
        ta.recycle()
        return d
    }

    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }

    // ===== 版本更新（GitHub Releases）=====

    private var updateInfo: Update.Info? = null
    private var updateBusy = false

    /** manual=false 时失败不弹 toast，只把结论写在设置页。 */
    private fun checkUpdate(manual: Boolean) {
        if (updateBusy) return
        updateBusy = true
        binding.verStatus.text = "正在检查 GitHub 上的最新版本…"
        binding.btnUpdateInstall.visibility = View.GONE
        Thread {
            val info = Update.check()
            val cur = appVersionName()
            runOnUiThread {
                updateBusy = false
                updateInfo = info
                when {
                    info == null -> {
                        binding.verStatus.text = "检查失败：网络不通或 GitHub 访问受限，可稍后重试。"
                        if (manual) toast("检查更新失败，请检查网络")
                    }

                    Update.newer(info.version, cur) -> {
                        binding.verStatus.text = buildString {
                            append("发现新版本 v").append(info.version)
                            append("（当前 v").append(cur).append("）")
                            if (info.apkUrl == null) append("。该版本未附带 APK，只能到发布页手动下载。")
                        }
                        binding.btnUpdateInstall.text =
                            if (info.apkUrl != null) "下载并安装" else "打开发布页"
                        binding.btnUpdateInstall.visibility = View.VISIBLE
                        LogStore.log("发现新版本 v${info.version}（当前 v$cur）")
                    }

                    else -> {
                        binding.verStatus.text = "已是最新版本（v$cur）。"
                    }
                }
            }
        }.start()
    }

    private fun installUpdate() {
        val info = updateInfo ?: return
        if (info.apkUrl == null) {
            openUrl(info.pageUrl)
            return
        }
        if (updateBusy) return
        // Android 8+ 装 APK 必须先允许「安装未知应用」
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            toast("请允许本应用安装未知应用，返回后再点「下载并安装」")
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
            }
            return
        }
        updateBusy = true
        binding.btnUpdateCheck.isEnabled = false
        binding.btnUpdateInstall.isEnabled = false
        Thread {
            val dir = File(cacheDir, "update").apply { mkdirs() }
            val f = Update.download(info.apkUrl, dir, "LiteBoot-${info.version}.apk",
                object : Update.Progress {
                    override fun onProgress(done: Long, total: Long) {
                        val mb = done / 1048576.0
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        runOnUiThread {
                            binding.verStatus.text = if (pct >= 0)
                                "正在下载 v${info.version}：$pct%（${"%.1f".format(mb)} MB）"
                            else
                                "正在下载 v${info.version}：${"%.1f".format(mb)} MB"
                        }
                    }
                })
            runOnUiThread {
                updateBusy = false
                binding.btnUpdateCheck.isEnabled = true
                binding.btnUpdateInstall.isEnabled = true
                if (f == null) {
                    binding.verStatus.text = "下载失败，请重试或到 GitHub 发布页手动下载。"
                    toast("下载失败")
                } else {
                    binding.verStatus.text =
                        "已下载 ${"%.1f".format(f.length() / 1048576.0)} MB，正在调起安装。"
                    LogStore.log("新版本 v${info.version} 已下载（${f.length() / 1048576} MB）")
                    if (sameSignature(f)) {
                        launchInstaller(f)
                    } else {
                        binding.verStatus.text =
                            "下载完成，但签名与已装版本不一致，系统不允许覆盖安装。"
                        showSignatureMismatch(f, info.version)
                    }
                }
            }
        }.start()
    }

    private fun launchInstaller(f: File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.updates", f
            )
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            binding.verStatus.text = "无法调起安装：${e.message}"
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (_: Exception) {
            toast("没有可用的浏览器")
        }
    }

    /** 下载的 APK 与已装包的签名是否一致；不一致时系统会拒绝覆盖安装。 */
    private fun sameSignature(f: File): Boolean = try {
        val pm = packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
        val arch = pm.getPackageArchiveInfo(f.absolutePath, flags)
        val installed = pm.getPackageInfo(packageName, flags)

        fun certs(pi: android.content.pm.PackageInfo?): Set<String> {
            if (pi == null) return emptySet()
            val arr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                pi.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                pi.signatures
            } ?: return emptySet()
            return arr.map { sig ->
                val md = java.security.MessageDigest.getInstance("SHA-256")
                md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            }.toSet()
        }

        val a = certs(arch)
        a.isNotEmpty() && a == certs(installed)
    } catch (_: Exception) {
        false
    }

    private fun showSignatureMismatch(f: File, version: String) {
        LogStore.log("新版本 v$version 签名与已装包不一致，无法覆盖安装")
        AlertDialog.Builder(this)
            .setTitle("签名不一致，无法直接升级")
            .setMessage(
                "新版本用的是正式签名，当前安装的是调试签名，Android 不允许覆盖安装。\n\n" +
                    "可以把安装包导出到 Download，卸载旧版本后再从文件管理器安装。\n" +
                    "卸载会清掉应用数据，files/images 里已导入的镜像需要重新导入。"
            )
            .setPositiveButton("导出到 Download") { _, _ -> exportApk(f, version) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportApk(f: File, version: String) {
        try {
            val name = "LiteBoot-$version.apk"
            val where = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE,
                        "application/vnd.android.package-archive")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download")
                }
                val uri = contentResolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv
                ) ?: throw IllegalStateException("无法创建下载文件")
                contentResolver.openOutputStream(uri)?.use { out ->
                    f.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("无法写入下载文件")
                "Download/$name"
            } else {
                @Suppress("DEPRECATION")
                val dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                val dst = File(dir, name)
                f.copyTo(dst, overwrite = true)
                dst.absolutePath
            }
            binding.verStatus.text = "安装包已导出到 $where，卸载旧版本后从文件管理器安装即可。"
            toast("已导出到 $where")
        } catch (e: Exception) {
            binding.verStatus.text = "导出失败：${e.message}"
        }
    }

    private fun appVersionCode(): Long = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (e: Exception) {
        0L
    }

    /** 扫描并渲染「有线网卡」卡（支持双网卡）。 */
    private fun refreshNicList() {
        binding.tvNicSummary.text = "正在检测网卡…"
        Thread {
            val nics = EthAutoDetector.scanNics()
            val saved = ConfigStore.load(this).iface
            runOnUiThread { renderNicList(nics, saved) }
        }.start()
    }

    /** 把扫描结果渲染成一行一张网卡；当前 PXE 出口带「PXE 出口」标记。 */
    private fun renderNicList(nics: List<EthNic>, selectedIface: String) {
        binding.nicList.removeAllViews()
        if (nics.isEmpty()) {
            binding.tvNicSummary.text = "未检测到有线网卡。插好 OTG/USB 网卡后点下面「重新检测网卡」。"
            return
        }
        val shared = EthAutoDetector.sharedModeDrivers()
        val usable = nics.filter { it.driver.isNotBlank() && it.driver !in shared }
        if (usable.isNotEmpty()) unsupportedNicWarned = false
        val active = usable.firstOrNull { it.ifName == selectedIface } ?: usable.firstOrNull()
        binding.tvNicSummary.text = when {
            usable.isEmpty() ->
                "检测到 ${nics.size} 张有线网卡，驱动都是共享模式，不能作 PXE 出口"
            usable.size < nics.size ->
                "检测到 ${nics.size} 张有线网卡（${nics.size - usable.size} 张驱动不支持）· PXE 出口：${active?.ifName}"
            else -> "检测到 ${nics.size} 张有线网卡 · PXE 出口：${active?.ifName ?: "-"}"
        }
        for (nic in nics) {
            val unsupported = nic.driver.isBlank() || nic.driver in shared
            val row = layoutInflater.inflate(R.layout.item_nic, binding.nicList, false)
            val name = row.findViewById<TextView>(R.id.nicName)
            name.text = nic.ifName
            name.setTextColor(getColor(if (unsupported) R.color.compat_no else R.color.text_primary))
            row.findViewById<TextView>(R.id.nicMeta).text = nic.metaText()
            row.findViewById<TextView>(R.id.nicMac).text = "MAC " + nic.mac.ifBlank { "-" }
            val link = row.findViewById<TextView>(R.id.nicLink)
            link.text = nic.linkText()
            val warn = row.findViewById<TextView>(R.id.nicWarn)
            if (unsupported) {
                warn.visibility = View.VISIBLE
                warn.text = if (nic.driver.isBlank()) {
                    "✗ 读不到驱动（root 未授权或 sysfs 异常），不能确认能否作 PXE 出口"
                } else {
                    "✗ 驱动 ${nic.driver} 属共享模式，不支持作 PXE 出口（能上网，收不到 DHCP 广播）"
                }
            } else {
                warn.visibility = View.GONE
            }
            link.setTextColor(getColor(if (nic.carrier) R.color.compat_ok else R.color.compat_no))
            val badge = row.findViewById<TextView>(R.id.nicBadge)
            badge.visibility =
                if (!unsupported && nic.ifName == active?.ifName) View.VISIBLE else View.GONE
            row.setOnClickListener {
                if (unsupported) {
                    toast("${nic.ifName} 驱动 ${nic.driver} 属共享模式，不能作 PXE 出口", true)
                } else {
                    selectNic(nic)
                }
            }
            binding.nicList.addView(row)
        }
        LogStore.log(
            "有线网卡：" + nics.joinToString("；") {
                "${it.ifName}(${it.driver}, ${it.linkText()}, ${it.ipText()})"
            }
        )
    }

    private fun nicPrefs() = getSharedPreferences("pxe_config", MODE_PRIVATE)

    /**
     * 双网卡都可用时让用户选出口：
     * - 只有 1 张可用（或没有可用）→ 不打扰，直接用自动选的；
     * - 2 张以上可用，且「用户上次的选法 + 当前网卡组合」没变 → 沿用，不再弹；
     * - 否则弹单选框，默认勾上自动选中的那张。
     */
    private fun maybeAskNicChoice(nics: List<EthNic>, capable: List<EthNic>, auto: EthNic?) {
        if (capable.size < 2) {
            val sig = capable.map { it.ifName }.sorted().joinToString(",")
            nicPrefs().edit().putString("nicSetSig", sig).apply()
            return
        }
        val sig = capable.map { it.ifName }.sorted().joinToString(",")
        val p = nicPrefs()
        val picked = p.getString("nicPickedIface", null)
        val askedSig = p.getString("nicSetSig", null)
        val stillValid = picked != null && capable.any { it.ifName == picked } && askedSig == sig
        if (stillValid) return

        val defaultIdx = capable.indexOfFirst { it.ifName == auto?.ifName }.coerceAtLeast(0)
        var chosen = defaultIdx
        val v = layoutInflater.inflate(R.layout.dialog_nic_pick, null)
        v.findViewById<TextView>(R.id.npHint).text =
            "检测到 ${capable.size} 张可做 PXE 的网卡，选一张作为 DHCP / TFTP / HTTP 的出口。"
        val listBox = v.findViewById<LinearLayout>(R.id.npList)
        val rows = mutableListOf<View>()
        fun refreshRows() {
            rows.forEachIndexed { i, r ->
                r.findViewById<TextView>(R.id.nicBadge).visibility =
                    if (i == chosen) View.VISIBLE else View.GONE
            }
        }
        capable.forEachIndexed { i, nic ->
            val row = layoutInflater.inflate(R.layout.item_nic, listBox, false)
            row.findViewById<TextView>(R.id.nicName).text = nic.ifName
            row.findViewById<TextView>(R.id.nicMeta).text = nic.metaText()
            row.findViewById<TextView>(R.id.nicMac).text = "MAC " + nic.mac.ifBlank { "-" }
            val link = row.findViewById<TextView>(R.id.nicLink)
            link.text = nic.linkText()
            link.setTextColor(getColor(if (nic.carrier) R.color.compat_ok else R.color.compat_no))
            row.findViewById<TextView>(R.id.nicWarn).visibility = View.GONE
            row.setOnClickListener { chosen = i; refreshRows() }
            listBox.addView(row)
            rows.add(row)
        }
        refreshRows()
        styleDialogCard(v)
        val dlg = Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(v)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        v.findViewById<TextView>(R.id.npCancel).setOnClickListener {
            dlg.dismiss()
            nicPrefs().edit().putString("nicSetSig", sig).apply()
        }
        v.findViewById<TextView>(R.id.npOk).setOnClickListener {
            dlg.dismiss()
            val nic = capable.getOrNull(chosen)
            if (nic != null) {
                nicPrefs().edit()
                    .putString("nicPickedIface", nic.ifName)
                    .putString("nicSetSig", sig)
                    .apply()
                selectNic(nic)
                toast("PXE 出口：${nic.ifName}", true)
            }
        }
        dlg.show()
        dlg.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        LogStore.log(
            "多网卡：${capable.size} 张可做 PXE（" +
                capable.joinToString("，") { "${it.ifName}/${it.driver}" } + "），等待用户选择出口"
        )
    }

    /** 把某张网卡设为 PXE 出口：回填 iface / IP / 网关 / 地址池并保存。 */
    private fun selectNic(nic: EthNic) {
        if (nic.driver in EthAutoDetector.sharedModeDrivers()) {
            toast("${nic.ifName} 驱动 ${nic.driver} 属共享模式，不能作 PXE 出口", true)
            LogStore.log("拒绝把 ${nic.ifName} 设为出口：驱动 ${nic.driver} 在共享模式黑名单内")
            return
        }
        binding.ifaceInput.setText(nic.ifName)
        LogStore.log(syncConfigFromNic(nic.ifName, nic.ipAddr, nic.prefixLen, nic.gateway))
        ConfigStore.save(this, collectConfig())
        nicPrefs().edit().putString("nicPickedIface", nic.ifName).apply()
        val compat = EthAutoDetector.checkEthCompatibility(nic.ifName)
        currentCompat = compat
        binding.tvEthCompat.text = compat.hintText
        binding.tvEthCompat.setTextColor(
            getColor(if (compat.isOkForPxe) R.color.compat_ok else R.color.compat_no)
        )
        LogStore.log("PXE 出口切换为 ${nic.ifName}（${nic.driver}）IP=${binding.ipInput.text}")
        if (nic.gateway != null) {
            toast("已选 ${nic.ifName}；该卡有默认网关，若与路由器同网段注意 DHCP 冲突", true)
        } else {
            toast("已把 ${nic.ifName} 设为 PXE 出口")
        }
        refreshNicList()
        updateUi()
    }

    /**
     * 设置页「网卡支持」：用 root 读 /proc/config.gz，按当前机型实际启用的驱动
     * 动态生成清单（读不到时回退常见机型清单），换机也能显示对。
     */
    private fun showNicSupport() {
        LogStore.log("网卡支持：开始读取本机内核配置…")
        Thread {
            val text = try {
                EthAutoDetector.nicSupportText()
            } catch (e: Exception) {
                LogStore.log("网卡支持：读取失败 ${e.javaClass.simpleName}: ${e.message}")
                "读取内核配置失败：${e.message}"
            }
            LogStore.log("网卡支持：文案 ${text.length} 字，准备弹窗")
            runOnUiThread {
                LogStore.log("网卡支持：弹窗")
                AlertDialog.Builder(this)
                    .setTitle("网卡支持")
                    .setMessage(text)
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }.start()
    }

    /** 旧的静态清单实现（保留签名兼容，不再调用）。 */
    @Suppress("unused")
    private fun showNicSupportStatic() {
        val msg = buildString {
            append("本机（Android 15 / 4.14 内核）实测已启用的 USB 网卡驱动：")
            append("\n\n")
            append("① Realtek RTL8152 / 8153 / RTL8156（含 2.5G）")
            append("\n最常见的 USB 千兆网卡，市面多数绿联 / 倍思 / 山泽 USB-C 网卡属此类。\n\n")
            append("② ASIX AX88179 / AX88179A / AX88178A")
            append("\nUSB 3.0 千兆，老款但极稳，做 PXE 服务器推荐。\n\n")
            append("③ ASIX AX88172 / AX88772 / AX88178")
            append("\nUSB 2.0 百兆 / 千兆，速度够跑 TFTP 引导，装系统偏慢。\n\n")
            append("④ Aquantia AQC111U / AQC112U")
            append("\n2.5G / 5G，一般用不上，价格也高。\n\n")
            append("⑤ CDC-ECM（通用类）")
            append("\n很多 USB-C 扩展坞、部分手机共享网络走这个。\n\n")
            append("⑥ CDC-NCM / CDC-EEM")
            append("\n部分扩展坞与嵌入式网卡。\n\n")
            append("不支持（内核未开启，插上不会出现 eth0）：")
            append("\n· SMSC LAN951x / LAN75xx / LAN78xx（树莓派常见那种）")
            append("\n· Microchip LAN78xx、SR9700 / 9700、Pegasus 等老芯片")
            append("\n\n选购建议：RTL8153、RTL8156B 或 AX88179A，免驱即插即用。")
            append("\n判断是否识别：插上后看「状态」页 eth0 是否出现 MAC 与 IP，或到「设置 → 运行日志」看 eth0 是否就绪。")
        }
        AlertDialog.Builder(this)
            .setTitle("网卡支持")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showAbout() {
        val msg = buildString {
            append("轻启 LiteBoot  v").append(appVersionName())
            append("（build ").append(appVersionCode()).append("）\n\n")
            append("轻量启动服务：把一台 Android 手机变成便携 PXE 服务器：手机通过 USB 有线网卡接入目标机所在局域网，" +
                    "由 root 进程提供 DHCP / TFTP / HTTP，目标机网卡启动即可拿到 iPXE 菜单。\n\n")
            append("· 支持 BIOS 与 UEFI（ipxe.pxe / ipxe.efi 自动按 option 93 分发）\n")
            append("· 引导方式：ISO 直启（sanboot）、Windows 安装（wimboot）、内核 + initrd、虚拟磁盘（IMG/RAW/定长 VHD）、自定义 iPXE 脚本\n")
            append("· U 盘模式：把镜像挂成只读光驱或只读磁盘（USB mass storage）\n\n")
            append("引导固件：iPXE（ipxe.org，GPLv2）\n")
            append("参考实现：netboot.xyz、sky22333/netboot-android\n\n")
            append(getString(R.string.app_note))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_about)
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show()
    }

    /** 状态页用：把镜像结构压成一句短标签，例如「（GPT，完整系统盘）」。 */
    private fun imgLayoutTag(path: String): String {
        val info = DiskLayout.inspect(path, cacheDir)
        LogStore.log("镜像结构探测：" + nameOf(path) + " → " + info.summary())
        if (!info.ok) return "（镜像异常：" + info.detail.take(24) + "）"
        val t = if (info.isGpt) "GPT" else "MBR"
        return when {
            info.hasLinuxRoot -> "（$t，含独立根分区）"
            info.hasEsp -> "（$t，含 ESP）"
            else -> "（$t）"
        }
    }

    /** 刷新「状态」页的只读摘要（数据来源是当前输入框内容，未启动也能看到即将生效的配置）。 */
    private fun refreshHome() {
        val c = collectConfig()
        binding.homeIface.text = c.iface
        binding.homeIp.text = c.ip
        binding.homeMask.text = c.netmask
        binding.homeRange.text =
            if (c.dhcpMode == "proxy") "由局域网 DHCP 分配（本机仅 ProxyDHCP）"
            else "${c.rangeStart} - ${c.rangeEnd}"
        binding.homePort.text = c.httpPort.toString()
        binding.homeArch.text = if (c.bootMode == "uefi") "UEFI (ipxe.efi)" else "BIOS (ipxe.pxe)"
        binding.homeBoot.text = when {
            c.menuOn -> "开机菜单（目标机现场选择）"
            c.bootType == "iso" && c.imagePath.isNotBlank() -> {
                // 选完镜像自动判出的方案直接跟在后面，避免用户以为还是老的 sanboot
                val auto = getSharedPreferences("pxe_config", Context.MODE_PRIVATE)
                    .getString("autoRoute", "").orEmpty()
                "ISO：" + nameOf(c.imagePath) + (if (auto.isNotBlank()) " · 自动：$auto" else "")
            }
            c.bootType == "img" && c.imagePath.isNotBlank() ->
                "虚拟磁盘：" + nameOf(c.imagePath) +
                        (if (c.bootMode == "uefi") "（UEFI 需 GPT/ESP）" else "") +
                        imgLayoutTag(c.imagePath)
            c.bootType == "kernel" && c.kernelPath.isNotBlank() -> "内核：" + nameOf(c.kernelPath)
            c.bootType == "ipxe" && c.scriptPath.isNotBlank() -> "iPXE 脚本：" + nameOf(c.scriptPath)
            else -> "未配置"
        }
        binding.homeMenu.text = if (c.menuOn) "开启 · ${c.menuTimeout} ms 自动引导" else "关闭 · 直接启动"
        val missWin = WinPayload.missing(File(c.winDir()))
        binding.homeWin.text = if (missWin.isEmpty()) "就绪（bootmgr / BCD / boot.sdi / boot.wim）"
        else "缺少 " + missWin.joinToString(" / ") { it.label }
        binding.homeWin.setTextColor(getColor(if (missWin.isEmpty()) R.color.compat_ok else R.color.text_secondary))
    }

    private fun nameOf(p: String): String = p.substringAfterLast('/').ifBlank { p }

    // ===== 已连接客户端（独立页）=====
    private val clientHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var clientPolling = false
    private var dhcpProbeWarned = false

    private val clientTick = object : Runnable {
        override fun run() {
            refreshClientBadge()
            if (binding.clientPanel.visibility == View.VISIBLE) renderClients()
            checkDhcpProbe()
            if (clientPolling) clientHandler.postDelayed(this, 1500)
        }
    }

    private fun startClientPolling() {
        if (clientPolling) return
        clientPolling = true
        clientHandler.removeCallbacks(clientTick)
        clientHandler.post(clientTick)
    }

    private fun stopClientPolling() {
        clientPolling = false
        clientHandler.removeCallbacks(clientTick)
    }

    private fun clientsFile() = File(filesDir, "clients.txt")

    private fun readClients(): List<SessionTracker.Row> =
        try {
            SessionTracker.readFile(clientsFile().absolutePath)
        } catch (_: Exception) {
            emptyList()
        }

    /** 状态页「客户端」那一行的小结文字。 */
    private fun refreshClientBadge() {
        val rows = readClients()
        if (rows.isEmpty()) {
            binding.tvSessions.text = "无"
            return
        }
        val active = rows.count { it.step == "HTTP" || it.step == "TFTP" }
        binding.tvSessions.text =
            if (active > 0) "${rows.size} 台 · $active 台传输中" else "${rows.size} 台"
    }

    private fun openClientPanel() {
        selectTab(TAB_CLIENTS)
    }

    private fun closeClientPanel() {
        binding.clientPanel.visibility = View.GONE
    }

    private fun clearClients() {
        try {
            clientsFile().delete()
        } catch (_: Exception) {
        }
        renderClients()
        refreshClientBadge()
        toast("已清空客户端记录")
    }

    private fun renderClients() {
        val rows = readClients().sortedByDescending { it.last }
        binding.clientSummary.text = when {
            rows.isEmpty() && !AppState.running -> "服务没在运行。先回状态页点「启动」，再来这里看客户端。"
            rows.isEmpty() -> "还没有客户端连上来。目标机设成网卡启动后，这里会实时显示它走到哪一步。"
            else -> {
                val active = rows.count { it.step == "HTTP" || it.step == "TFTP" }
                val done = rows.count { it.step == "DONE" }
                val fail = rows.count { it.step == "FAIL" }
                "共 ${rows.size} 台 · 传输中 $active · 完成 $done" + (if (fail > 0) " · 失败 $fail" else "")
            }
        }
        val list = binding.clientList
        list.removeAllViews()
        for (r in rows) {
            val v = layoutInflater.inflate(R.layout.item_client, list, false)
            v.findViewById<TextView>(R.id.clMac).text = r.mac.ifBlank { r.ip.ifBlank { "未知客户端" } }
            val st = v.findViewById<TextView>(R.id.clState)
            st.text = when (r.step) {
                "DHCP" -> if (r.ip.isNotBlank()) "地址 " + r.ip else "分配地址"
                "TFTP" -> "取引导文件"
                "HTTP" -> "传输 " + r.percent() + "%"
                "DONE" -> "完成"
                "FAIL" -> "失败"
                else -> r.step
            }
            st.setTextColor(
                getColor(
                    when (r.step) {
                        "DONE" -> R.color.compat_ok
                        "FAIL" -> R.color.compat_no
                        "HTTP", "TFTP" -> R.color.brand_dark
                        else -> R.color.text_secondary
                    }
                )
            )
            val detail = ArrayList<String>()
            if (r.file.isNotBlank()) detail.add(r.file.substringAfterLast('/'))
            if (r.total > 0) detail.add(r.sizeText(r.done) + " / " + r.sizeText(r.total))
            if (r.note.isNotBlank()) detail.add(r.note)
            v.findViewById<TextView>(R.id.clDetail).text =
                detail.joinToString("  ·  ").ifBlank { "—" }
            val secs = if (r.first > 0) ((r.last - r.first) / 1000).coerceAtLeast(0) else 0
            v.findViewById<TextView>(R.id.clTime).text =
                if (secs > 0) r.clockText() + " 更新 · 已持续 " + secs + "s" else r.clockText()
            list.addView(v)
        }
    }

    /** 服务启动后读一次 RootHelper 写的探测结果：网段里已有别的 DHCP 就提醒一次。 */
    private fun checkDhcpProbe() {
        if (dhcpProbeWarned) return
        val f = File(filesDir, "dhcp_probe.txt")
        if (!f.isFile) return
        val text = try {
            f.readText().trim()
        } catch (_: Exception) {
            return
        }
        when {
            text.startsWith("conflict|") -> {
                dhcpProbeWarned = true
                val other = text.substringAfter('|')
                LogStore.log("DHCP 冲突提醒：本网段已有 DHCP 服务器 " + other)
                showInfoDialog(
                    "这个网段已经有 DHCP",
                    "启动前探测到本网段已存在 DHCP 服务器 " + other + "。\n\n" +
                        "继续运行可能让目标机拿到对方分配的地址，然后取不到引导文件（黑屏或反复重试）。\n\n" +
                        "建议：关掉上游路由器的 DHCP，或换一个干净网段。"
                )
            }
            text == "ok" -> dhcpProbeWarned = true
        }
    }

    /** 只有「知道了」的信息弹窗（复用网卡提示的样式）。 */
    private fun showInfoDialog(title: String, message: String) {
        if (isFinishing) return
        val v = layoutInflater.inflate(R.layout.dialog_confirm, null)
        v.findViewById<TextView>(R.id.confirmTitle).text = title
        v.findViewById<TextView>(R.id.confirmMessage).text = message
        v.findViewById<TextView>(R.id.confirmCancel).visibility = View.GONE
        v.findViewById<TextView>(R.id.confirmOk).text = "知道了"
        styleDialogCard(v)
        val dlg = Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(v)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        v.findViewById<TextView>(R.id.confirmOk).setOnClickListener { dlg.dismiss() }
        dlg.show()
        dlg.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.88f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    /** 把运行日志导出成 /sdcard/Download 下的 txt（走 root 写，避开分区存储限制）。 */
    private fun exportLogFile() {
        val lines = LogStore.snapshot()
        if (lines.isEmpty()) {
            toast("暂无日志")
            return
        }
        val text = lines.takeLast(400).joinToString("\n")
        toast("正在导出日志…")
        Thread {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val name = "liteboot-log-" + stamp + ".txt"
            val tmp = File(cacheDir, name)
            val okLocal = try {
                tmp.writeText(text, Charsets.UTF_8)
                true
            } catch (_: Exception) {
                false
            }
            if (!okLocal) {
                runOnUiThread { toast("写临时文件失败", true) }
                return@Thread
            }
            val dest = "/sdcard/Download/" + name
            val r = Root.execViaSu(
                "cp '" + tmp.absolutePath + "' '" + dest + "' && chown media_rw:media_rw '" + dest +
                    "' 2>/dev/null; ls -l '" + dest + "'",
                10000
            )
            tmp.delete()
            runOnUiThread {
                if (r.ok && r.output.contains(name)) {
                    LogStore.log("日志已导出：" + dest)
                    toast("已导出到 Download/" + name)
                } else {
                    toast("导出失败：" + r.output.take(80), true)
                }
            }
        }.start()
    }

    private fun copyLogToClipboard() {
        val text = binding.logView.text?.toString().orEmpty()
        if (text.isBlank()) {
            toast("暂无日志")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("pxe-log", text))
        toast("日志已复制")
    }

    override fun onResume() {
        super.onResume()
        usbPoll.removeCallbacks(usbPollTask)
        usbPoll.post(usbPollTask)
        startClientPolling()
    }

    override fun onPause() {
        super.onPause()
        usbPoll.removeCallbacks(usbPollTask)
        stopClientPolling()
    }

    /**
     * 用户真的退出 App（返回键 / 从最近任务划掉）时，把后台的 root 服务一起收掉。
     * 以前只停了前台服务，DHCP / TFTP / HTTP 还挂在 root 进程里继续跑，
     * 表现为「App 关了，路由器那边还在发地址」。
     */
    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) {
            // 直接写停止标记 + pkill，不依赖 Service 回调：进程正在销毁时 startService 常常来不及跑。
            Thread {
                try {
                    LogStore.log("App 已退出，停止 PXE 服务")
                    Root.stopHelper(File(filesDir, "root_helper.stop").absolutePath)
                    AppState.running = false
                    if (usbAliveCache) {
                        LogStore.log("App 已退出，撤掉 U 盘模式")
                        Root.stopUsbHelper(usbStopPath().absolutePath)
                    }
                } catch (e: Exception) {
                    LogStore.log("退出清理异常：${e.javaClass.simpleName}: ${e.message}")
                }
            }.start()
            // 顺手让前台服务也走正常停止流程（服务已在跑时由它收尾）
            try {
                startService(Intent(this, PxeService::class.java).setAction(PxeService.ACTION_STOP))
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    private fun updateUi() {
        val running = AppState.running
        // PXE 没起但 U盘模式在挂载时，状态页要说清「现在是谁在跑」
        val usbOn = !running && usbAliveCache

        // 顶栏徽标 + 状态页大标题
        binding.topBadge.text = when {
            running -> "PXE 运行中"
            usbOn -> "U盘运行中"
            else -> "未启动"
        }
        binding.topBadge.setTextColor(getColor(if (running || usbOn) R.color.success else R.color.text_secondary))

        binding.statusText.text = when {
            running -> "PXE 模式运行中"
            usbOn -> "U盘模式运行中"
            else -> getString(R.string.status_stopped)
        }
        binding.statusText.setTextColor(getColor(if (running || usbOn) R.color.success else R.color.text_primary))
        binding.statusHint.text = when {
            running -> "DHCP / TFTP / HTTP 已监听，等待目标机 PXE 请求"
            usbOn -> "镜像已挂成只读设备；要跑 PXE 请先停止 U盘模式"
            currentCompat?.isOkForPxe == true -> "点击下方按钮开始提供 PXE 服务"
            else -> "先解决 Root / 网卡问题再启动"
        }

        // 运行中把「当前模式正在用的镜像」明写出来：PXE 看 PXE 镜像，U盘模式看 U盘镜像，
        // 免得两处各自记住一个镜像时看不出到底在挂哪个。
        val modePath = when {
            running -> binding.imagePathInput.text.toString().trim()
            usbOn -> binding.usbImageInput.text.toString().trim()
            else -> ""
        }
        if (modePath.isBlank()) {
            binding.statusImage.visibility = View.GONE
        } else {
            val tag = if (running) "PXE 镜像" else "U盘镜像"
            val f = File(modePath)
            val size = if (f.isFile) "  ·  ${fmtSize(f.length())}" else "  ·  文件已失效"
            binding.statusImage.text = "$tag：${f.name}$size"
            binding.statusImage.setTextColor(getColor(if (f.isFile) R.color.text_primary else R.color.danger))
            binding.statusImage.visibility = View.VISIBLE
        }

        binding.startStopBtn.text = getString(if (running) R.string.stop else R.string.start)
        // 运行中必须可点（用于停止）；未运行时按网卡兼容性控制启停按钮
        if (running) {
            binding.startStopBtn.isEnabled = true
            binding.startStopBtn.alpha = 1.0f
        } else {
            val ok = currentCompat?.isOkForPxe == true && !usbAliveCache && !nicWaiting
            binding.startStopBtn.isEnabled = ok
            binding.startStopBtn.alpha = if (ok) 1.0f else 0.45f
        }

        // U盘按钮同样做互斥：已挂载时可点（用于停止）；PXE 在跑时置灰
        if (usbAliveCache) {
            binding.btnUsbBoot.isEnabled = true
            binding.btnUsbBoot.alpha = 1.0f
        } else {
            binding.btnUsbBoot.isEnabled = !running
            binding.btnUsbBoot.alpha = if (running) 0.45f else 1.0f
        }

        if (currentTab == TAB_STATUS) refreshHome()
        if (currentTab == TAB_IMAGES) renderImages()
        refreshImageSummary()
    }

/** 刷新镜像摘要行 + 两个页面的「镜像选择器」显示。 */
    private fun refreshImageSummary() {
        val p = binding.imagePathInput.text.toString().trim()
        binding.imageSummary.text = when {
            p.isBlank() -> "尚未选择镜像 · 点上面的选择器从镜像库挑一个"
            File(p).isFile -> "${File(p).name}  ·  ${fmtSize(File(p).length())}  ·  已记住，重启后自动沿用"
            else -> "路径不存在：$p"
        }
        updatePickRows()
    }

    /** PXE / U盘 两个页面的选择器文案：显示文件名与大小，而不是一长串路径。 */
    private fun updatePickRows() {
        binding.imagePickRow.text = pickRowText(binding.imagePathInput.text.toString().trim(), "PXE 镜像")
        binding.usbPickRow.text = pickRowText(binding.usbImageInput.text.toString().trim(), "U盘镜像")
    }

    private fun pickRowText(path: String, prefix: String): String {
        if (path.isBlank()) return "$prefix：未选择 · 点这里从镜像库选"
        val f = File(path)
        return if (f.isFile) "$prefix：${f.name}  ·  ${fmtSize(f.length())}" else "$prefix：文件已失效 · 点这里重选"
    }

    /** 镜像库里的可用镜像（只含导入到 App 内部的）。 */
    private fun importedImages(): List<File> {
        val ext = setOf("iso", "img", "wim", "esd", "vhd", "vhdx", "raw")
        val dir = File(filesDir, "images")
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.length() > 0 && it.name.substringAfterLast('.', "").lowercase() in ext }
            .sortedByDescending { it.lastModified() }
    }

    /** 选镜像菜单：PXE / U盘 都从已导入镜像里选。 */
    /** 选文件前提示：导入是「移动」，原目录里的文件会消失。 */
    /**
     * 插着网卡但驱动不支持做 PXE（cdc_ncm 这类共享模式）时，明确提示换网卡。
     * 同一次会话只弹一次；等有可用网卡后再重置。
     */
    private fun showUnsupportedNicDialog(nics: List<EthNic>) {
        if (unsupportedNicWarned || isFinishing) return
        unsupportedNicWarned = true
        val list = nics.joinToString("\n") { "· ${it.ifName} — 驱动 ${it.driver.ifBlank { "未知" }}" }
        val v = layoutInflater.inflate(R.layout.dialog_confirm, null)
        v.findViewById<TextView>(R.id.confirmTitle).text = "网卡不支持做 PXE"
        v.findViewById<TextView>(R.id.confirmMessage).text =
            run {
                val count = if (nics.size == 1) "检测到 1 张网卡，" else "检测到 ${nics.size} 张网卡，"
                val allBlank = nics.all { it.driver.isBlank() }
                val someBlank = nics.any { it.driver.isBlank() }
                when {
                    allBlank -> count + "但读不到驱动信息（root 未授权或 sysfs 异常），无法确认能否做 PXE：\n"
                    someBlank -> count + "驱动是共享模式或读不到，都不是能做 PXE 的网卡：\n"
                    else -> count + (if (nics.size == 1) "驱动是共享模式（cdc_ncm 这类），"
                                     else "驱动都是共享模式（cdc_ncm 这类），") +
                        "内核收不到客户端发来的 DHCP 广播：\n"
                }
            } +
                list + "\n\n" +
                "这种网卡插上能上网、能当热点，但做不了 PXE 服务端，" +
                "请换一张 RTL8152 / RTL8153 或 AX88179 芯片的 USB 网卡。"
        v.findViewById<TextView>(R.id.confirmCancel).visibility = View.GONE
        v.findViewById<TextView>(R.id.confirmOk).text = "知道了"
        styleDialogCard(v)
        val dlg = Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(v)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        v.findViewById<TextView>(R.id.confirmOk).setOnClickListener { dlg.dismiss() }
        dlg.show()
        dlg.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.88f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    /** 自绘弹窗的卡片底：玻璃主题的 psCard 半透明，弹窗里会透出内容，这里用不透明圆角底。 */
    private fun styleDialogCard(v: View) {
        val night = when (currentThemeKey()) {
            THEME_NIGHT -> true
            THEME_SYSTEM -> systemInNight()
            else -> false
        }
        val bg = android.graphics.drawable.GradientDrawable()
        bg.setColor(if (night) Color.parseColor("#1C1F27") else Color.parseColor("#FBFDFF"))
        bg.cornerRadius = dpi(22).toFloat()
        if (currentThemeKey() == THEME_GLASS) {
            bg.setStroke(dpi(1), Color.parseColor("#33FFFFFF"))
        }
        v.background = bg
        v.elevation = dpi(18).toFloat()
    }

    /**
     * 显示卡片式弹窗：玻璃主题直接套 `?attr/psCard`（半透明白 + 竖向高光 + 亮描边），
     * 并开启系统背景模糊（Android 12+），做出真正的磨砂玻璃；其它主题仍是实色圆角卡片。
     */
    private fun showCardDialog(v: View, widthRatio: Float = 0.9f): Dialog {
        val glass = currentThemeKey() == THEME_GLASS
        if (glass) {
            // 玻璃底板：接近磨砂的白，边缘带亮描边；再叠一层系统模糊（Android 12+）
            v.background = ContextCompat.getDrawable(this, R.drawable.bg_dialog_glass)
            v.elevation = dpi(20).toFloat()
        } else {
            styleDialogCard(v)
        }
        val dlg = Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(v)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.show()
        dlg.window?.setLayout(
            (resources.displayMetrics.widthPixels * widthRatio).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (glass) {
            // 遮罩淡一点，让底下的页面透出来
            runCatching { dlg.window?.setDimAmount(0.16f) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { dlg.window?.setBackgroundBlurRadius(dpi(26)) }
            }
        }
        return dlg
    }

    /** 主题化弹窗（双按钮）；cancelText 传 null 就只留一个按钮。 */
    private fun showThemedDialog(
        title: String,
        message: String,
        okText: String,
        cancelText: String?,
        onOk: () -> Unit
    ) {
        if (isFinishing) return
        val v = layoutInflater.inflate(R.layout.dialog_confirm, null)
        v.findViewById<TextView>(R.id.confirmTitle).text = title
        v.findViewById<TextView>(R.id.confirmMessage).text = message
        val cancel = v.findViewById<TextView>(R.id.confirmCancel)
        val ok = v.findViewById<TextView>(R.id.confirmOk)
        ok.text = okText
        if (cancelText == null) cancel.visibility = View.GONE else cancel.text = cancelText
        val dlg = showCardDialog(v, 0.88f)
        ok.setOnClickListener {
            dlg.dismiss()
            onOk()
        }
        if (cancelText != null) cancel.setOnClickListener { dlg.dismiss() }
    }

    private fun confirmMoveImport(onGo: () -> Unit) {
        val v = layoutInflater.inflate(R.layout.dialog_confirm, null)
        v.findViewById<TextView>(R.id.confirmMessage).text =
            "镜像会先复制进 App 内部空间，校验通过后删除原文件。" + "\n\n" +
                "所以导入完成后，原目录（如 Download）里就不再有这个文件，" +
                "原路径失效、其它 App 也打不开。" + "\n" +
                "如果还需要在原地留一份，请先自行备份。"
        val dlg = showCardDialog(v, 0.88f)
        v.findViewById<TextView>(R.id.confirmCancel).setOnClickListener { dlg.dismiss() }
        v.findViewById<TextView>(R.id.confirmOk).setOnClickListener {
            dlg.dismiss()
            onGo()
        }
    }

    private fun showImageMenu(usb: Boolean) {
        val items = importedImages()
        if (items.isEmpty()) {
            showThemedDialog(
                "镜像库是空的",
                "先到「镜像」页点「导入镜像」，把 ISO 复制进 App 里，再回来选。",
                "去导入",
                "取消"
            ) {
                selectTab(TAB_IMAGES)
                pendingField = 5
                picker.launch(arrayOf("*/*"))
            }
            return
        }
        val cur = if (usb) binding.usbImageInput.text.toString().trim()
        else binding.imagePathInput.text.toString().trim()

        val v = layoutInflater.inflate(R.layout.dialog_pick_image, null)
        v.findViewById<TextView>(R.id.pickTitle).text = if (usb) "选择 U盘镜像" else "选择 PXE 镜像"
        v.findViewById<TextView>(R.id.pickSubtitle).text = "共 ${items.size} 个 · 点一下直接选用"

        val list = v.findViewById<LinearLayout>(R.id.pickList)
        val glassRows = currentThemeKey() == THEME_GLASS
        items.forEach { f ->
            val row = layoutInflater.inflate(R.layout.item_pick_image, list, false)
            val chosen = f.absolutePath == cur
            if (glassRows) {
                row.setBackgroundResource(
                    if (chosen) R.drawable.bg_pick_row_active_glass else R.drawable.bg_pick_row_glass
                )
            }
            row.findViewById<TextView>(R.id.pickName).text = f.name
            row.findViewById<TextView>(R.id.pickMeta).text =
                fmtSize(f.length()) + "  ·  " + dateText(f.lastModified())
            row.findViewById<TextView>(R.id.pickCheck).visibility =
                if (chosen) View.VISIBLE else View.INVISIBLE
            list.addView(row)
        }

        val dlg = showCardDialog(v, 0.9f)

        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i)
            val f = items[i]
            row.setOnClickListener {
                applyImage(f, usb)
                dlg.dismiss()
            }
        }
        v.findViewById<TextView>(R.id.pickManage).setOnClickListener {
            dlg.dismiss()
            selectTab(TAB_IMAGES)
        }
        v.findViewById<TextView>(R.id.pickCancel).setOnClickListener { dlg.dismiss() }

        // 条目太多时让列表自己滚，别把弹窗顶出屏幕
        val scroll = v.findViewById<android.widget.ScrollView>(R.id.pickScroll)
        scroll.post {
            val max = (resources.displayMetrics.heightPixels * 0.48f).toInt()
            if (scroll.height > max) {
                scroll.layoutParams.height = max
                scroll.requestLayout()
            }
        }
    }

    /** 选定镜像并落盘（两个页面互不影响）。 */
    private fun applyImage(f: File, usb: Boolean) {
        if (usb) binding.usbImageInput.setText(f.absolutePath)
        else binding.imagePathInput.setText(f.absolutePath)
        persistQuietly()
        updateUi()
        refreshUsbStatus()
        LogStore.log("已选择镜像（${if (usb) "U盘" else "PXE"}）：${f.absolutePath}")
        toast("已选用 ${f.name}")
        if (!usb) autoRoutePicked(f.absolutePath)
    }

    private fun dateText(t: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(t))

    /** 渲染「镜像」页列表。 */
    private fun renderImages() {
        val items = importedImages()
        binding.imageList.removeAllViews()
        binding.imageEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val pxe = binding.imagePathInput.text.toString().trim()
        val usb = binding.usbImageInput.text.toString().trim()
        val dir = File(filesDir, "images")
        val free = try {
            android.os.StatFs(dir.absolutePath).availableBytes
        } catch (e: Exception) {
            0L
        }
        val used = items.fold(0L) { acc, f -> acc + f.length() }
        binding.imageStoreHint.text = "已导入 ${items.size} 个 · 共 ${fmtSize(used)} · 内部空间剩余 ${fmtSize(free)}"
        for (f in items) {
            val row = layoutInflater.inflate(R.layout.item_image, binding.imageList, false)
            row.findViewById<TextView>(R.id.imgName).text = f.name
            row.findViewById<TextView>(R.id.imgMeta).text =
                "${fmtSize(f.length())}  ·  ${dateText(f.lastModified())}  ·  ${f.name.substringAfterLast('.', "").uppercase()}"
            val tag = row.findViewById<TextView>(R.id.imgTag)
            val marks = ArrayList<String>()
            if (f.absolutePath == pxe) marks.add("PXE 正在使用")
            if (f.absolutePath == usb) marks.add("U盘 正在使用")
            tag.visibility = if (marks.isEmpty()) View.GONE else View.VISIBLE
            tag.text = marks.joinToString("  ·  ")
            val probe = row.findViewById<TextView>(R.id.imgProbe)
            val pr = ImageProbe.inspect(f)
            if (pr == null) {
                probe.visibility = View.GONE
            } else {
                probe.text = (if (pr.usbOnly) "⚠ " else "✓ ") + pr.summary
                probe.setTextColor(getColor(if (pr.usbOnly) R.color.compat_no else R.color.compat_ok))
                probe.visibility = View.VISIBLE
            }
            row.findViewById<View>(R.id.btnUsePxe).setOnClickListener { applyImage(f, usb = false) }
            row.findViewById<View>(R.id.btnUseUsb).setOnClickListener { applyImage(f, usb = true) }
            row.findViewById<View>(R.id.btnDelete).setOnClickListener { confirmDeleteImage(f) }
            binding.imageList.addView(row)
        }
    }

    private fun confirmDeleteImage(f: File) {
        AlertDialog.Builder(this)
            .setTitle("删除镜像")
            .setMessage("将永久删除 ${f.name}（${fmtSize(f.length())}），无法恢复。")
            .setPositiveButton("删除") { _, _ ->
                val ok = try {
                    f.delete()
                } catch (e: Exception) {
                    false
                }
                LogStore.log(if (ok) "已删除镜像：${f.name}" else "删除失败：${f.name}")
                if (ok) {
                    if (binding.imagePathInput.text.toString().trim() == f.absolutePath) binding.imagePathInput.setText("")
                    if (binding.usbImageInput.text.toString().trim() == f.absolutePath) binding.usbImageInput.setText("")
                    persistQuietly()
                }
                updateUi()
                renderImages()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 已在前台时再次 am start：切页 / 启停 U盘 也要生效。 */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent == null) return
        setIntent(intent)
        if (intent.getBooleanExtra("openClients", false) || intent.getBooleanExtra("clients", false)) {
            openClientPanel()
        }
        when (intent.getStringExtra("tab")) {
            "boot" -> selectTab(TAB_BOOT)
            "usb" -> selectTab(TAB_USB)
            "images" -> selectTab(TAB_IMAGES)
            "settings" -> selectTab(TAB_SETTINGS)
            "log" -> { selectTab(TAB_SETTINGS); openLogPanel() }
            "clients" -> selectTab(TAB_CLIENTS)
            "status" -> selectTab(TAB_STATUS)
        }
        intent.getStringExtra("usbImage")?.takeIf { it.isNotBlank() }?.let {
            binding.usbImageInput.setText(it)
            persistQuietly()
            updatePickRows()
        }
        if (intent.getBooleanExtra("usbOff", false)) usbDisable()
        else if (intent.getBooleanExtra("usbOn", false)) usbEnable()
    }

    /** 返回键：日志面板展开时先收起面板；在非「状态」页先回主页，再按一次才退出。 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (binding.logPanel.visibility == View.VISIBLE) {
            closeLogPanel()
            return
        }
        if (currentTab != TAB_STATUS) {
            selectTab(TAB_STATUS)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** 把 SAF 选中的文件复制到内部 images 目录，返回内部绝对路径。 */
    private fun copyToImages(uri: android.net.Uri, onDone: (String) -> Unit) {
        val rawName = queryName(uri) ?: "file_${System.currentTimeMillis()}"
        val name = rawName.replace('/', '_').replace('\\', '_')
        val declared = querySize(uri)
        LogStore.log(
            "开始导入镜像: $name" + (declared?.let { "（${fmtSize(it)}）" } ?: "（大小未知）") + " uri=$uri"
        )
        Thread {
            val dir = File(filesDir, "images").apply { mkdirs() }
            val target = File(dir, name)
            var copied = 0L
            try {
                // 空间预检：内部存储写满会抛 ENOSPC，提前给出可读原因
                val st = android.os.StatFs(dir.absolutePath)
                val free = st.availableBytes
                if (declared != null && declared > free) {
                    throw java.io.IOException(
                        "内部存储空间不足：需要 ${fmtSize(declared)}，可用 ${fmtSize(free)}"
                    )
                }
                val input = contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("无法打开文件流（URI 没有读取权限，或文件已被移动/删除）")
                input.use { ins ->
                    target.outputStream().use { outs ->
                        val buf = ByteArray(1 shl 20)   // 1MB
                        var nextMark = 200L * 1024 * 1024
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            outs.write(buf, 0, n)
                            copied += n
                            if (copied >= nextMark) {
                                LogStore.log("导入进度: ${fmtSize(copied)}")
                                nextMark += 200L * 1024 * 1024
                            }
                        }
                        outs.flush()
                    }
                }
                if (copied <= 0L) throw java.io.IOException("读取到 0 字节，源文件可能不可读")
                if (declared != null && declared > 0 && copied != declared) {
                    throw java.io.IOException("复制不完整：应为 ${fmtSize(declared)}，实际 ${fmtSize(copied)}")
                }
                // 导入即移动：复制并校验通过后删掉源文件，避免一份镜像占两份空间
                val delErr = deleteSource(uri)
                LogStore.log(
                    "导入完成: ${target.absolutePath}（${fmtSize(copied)}）" +
                        if (delErr == null) "，原文件已删除" else "，原文件未删除（$delErr）"
                )
                runOnUiThread {
                    onDone(target.absolutePath)
                    if (delErr == null) toast("已移动: $name（${fmtSize(copied)}）")
                    else toast("已复制: $name（原文件未删除：$delErr）", true)
                }
            } catch (e: Exception) {
                // 失败必须清掉半截文件，否则会占着空间又被当成可用镜像
                val removed = if (target.exists()) target.delete() else false
                LogStore.log(
                    "导入失败: ${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}" +
                        "（已写入 ${fmtSize(copied)}${if (removed) "，残留文件已删除" else ""}）"
                )
                val cause = e.cause
                if (cause != null) LogStore.log("导入失败原因: ${cause.javaClass.simpleName}: ${cause.message}")
                runOnUiThread {
                    toast("导入失败: ${e.message}", true)
                }
            }
        }.start()
    }

    /**
     * 删除导入源文件（导入即移动）。优先走 SAF 的 deleteDocument，
     * 失败再用 root rm 兜底（/sdcard 对 App 进程不可写，但 root 可以）。
     * 返回 null 表示已删除，否则返回失败原因。
     */
    private fun deleteSource(uri: android.net.Uri): String? {
        try {
            if (android.provider.DocumentsContract.deleteDocument(contentResolver, uri)) {
                LogStore.log("删除原文件成功（SAF）：$uri")
                return null
            }
        } catch (e: Exception) {
            LogStore.log("删除原文件失败（SAF）：${e.javaClass.simpleName}: ${e.message}")
        }
        val real = uriToRealPath(uri) ?: return "无法定位原文件路径"
        if (!real.startsWith("/storage/") && !real.startsWith("/sdcard")) {
            return "原文件不在可删除范围（$real）"
        }
        return if (rootDelete(real)) "root 删除失败（$real）" else null
    }

    /** 用 root 删除文件；删除后仍存在则返回 true。 */
    private fun rootDelete(path: String): Boolean {
        val q = shellQuote(path)
        return try {
            val p = ProcessBuilder("su", "-c", "rm -f $q; if [ -e $q ]; then echo LEFT; else echo GONE; fi")
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val gone = out.contains("GONE")
            LogStore.log(
                if (gone) "已用 root 删除原文件：$path" else "root 删除未生效：$path（$out）"
            )
            !gone
        } catch (e: Exception) {
            LogStore.log("root 删除异常：${e.message}")
            true
        }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 调试入口：按绝对路径执行一次「导入即移动」（root 读取 + root 删除）。 */
    private fun moveFromPath(srcPath: String) {
        val name = srcPath.substringAfterLast('/')
        toast("正在导入镜像：$name", true)
        Thread {
            val dir = File(filesDir, "images").apply { mkdirs() }
            val target = File(dir, name)
            var copied = 0L
            try {
                val declared = try {
                    File(srcPath).length()
                } catch (e: Exception) {
                    0L
                }
                val proc = ProcessBuilder("su", "-c", "cat " + shellQuote(srcPath))
                    .redirectErrorStream(false)
                    .start()
                proc.inputStream.use { ins ->
                    target.outputStream().use { outs ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            outs.write(buf, 0, n)
                            copied += n
                        }
                        outs.flush()
                    }
                }
                proc.waitFor()
                if (copied <= 0L) throw java.io.IOException("读取到 0 字节，源文件可能不可读")
                if (declared > 0 && copied != declared) {
                    throw java.io.IOException("复制不完整：应为 ${fmtSize(declared)}，实际 ${fmtSize(copied)}")
                }
                val left = rootDelete(srcPath)
                LogStore.log(
                    "移动完成：$srcPath -> ${target.absolutePath}（${fmtSize(copied)}），" +
                        if (left) "原文件未删除" else "原文件已删除"
                )
                runOnUiThread {
                    renderImages()
                    selectTab(TAB_IMAGES)
                    toast(if (left) "已复制（原文件未删除）" else "已移动: $name", true)
                }
            } catch (e: Exception) {
                if (target.exists()) target.delete()
                LogStore.log("移动失败：${e.javaClass.simpleName}: ${e.message}")
                runOnUiThread { toast("移动失败: ${e.message}", true) }
            }
        }.start()
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }

    /** 查询 content URI 的声明大小（OpenableColumns.SIZE），拿不到返回 null。 */
    private fun querySize(uri: android.net.Uri): Long? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (idx < 0 || c.isNull(idx)) null else c.getLong(idx)
            }
        } catch (e: Exception) { null }
    }

    private fun queryName(uri: android.net.Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        } catch (e: Exception) { null }
    }
}
