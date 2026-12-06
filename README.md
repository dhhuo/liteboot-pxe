# 轻启 LiteBoot

把一台 root 过的 Android 手机变成便携 **PXE 网络启动服务器**：插上 USB OTG 有线网卡，
手机就能给同一局域网内的目标机（PVE 节点、X86 小主机、任意 PC）下发 IP、推送 iPXE
引导程序，并从 HTTP 流式加载 ISO / 内核，实现无 U 盘装机。

纯 Kotlin 实现 DHCP / TFTP / HTTP 服务，核心协议零外部二进制依赖（仅内置 iPXE 引导文件）。

> 当前版本 **1.1**（versionCode 2），包名 `com.liteboot.app`，minSdk 26 / targetSdk 34。
> 完整使用说明与排障见 [使用说明.md](使用说明.md)。

## 界面

<p align="center">
  <img src="docs/screenshots/ui-status.png" width="300" alt="状态页">
  &nbsp;&nbsp;
  <img src="docs/screenshots/ui-image-pick.png" width="300" alt="选择 U 盘镜像">
</p>

左：状态页（服务状态、U 盘模式入口、运行环境检测）　右：镜像选择（玻璃主题，选中行高亮）

## ⚠ 必须 Root 权限

**本应用不是普通 App，没有 root 完全无法使用。** 打开后状态页会直接显示「Root：未授权」，所有按钮都不可用。

- DHCP（UDP 67）、TFTP（UDP 69）、HTTP（TCP 8080）三个服务全部由 `su` 拉起的**独立 root 进程**（`app_process`）运行，App 自身进程没有这些权限
- 给 USB OTG 网卡配静态 IP、绑定 1024 以下端口、放开 `iptables` 规则，同样需要 root
- U 盘模式要操作 `/configfs` 下的 `mass_storage` gadget，也必须 root
- 支持 **Magisk / KernelSU / SukiSU**，首次启动服务时在授权弹窗中点「允许」即可

> 需要 root 意味着本应用**不会上架 Google Play**（Play 禁止要求 root 提权的应用），只通过
> [GitHub Releases](https://github.com/dhhuo/liteboot-pxe/releases) 分发。
> root 环境下的操作（改网卡、写 U 盘、在局域网内应答 DHCP）有一定风险，请自行评估后使用。

## 支持的系统版本

| 项 | 版本 |
|---|---|
| 最低要求 | **Android 8.0（API 26）**，低于此版本无法安装 |
| 推荐 | **Android 11（API 30）及以上** |
| 适配基准 | Android 14（API 34，`targetSdk` / `compileSdk`） |
| 实机验证 | **Android 15**（Redmi K60 / HyperOS OS3.0，PXE + U 盘模式均实测通过）、**Android 17**（Redmi K20 Pro / HyperOS OS4.0，U 盘模式实测通过） |

安装包不区分 ABI（纯 Kotlin，无 native 库），`arm64-v8a` / `armeabi-v7a` / `x86_64` 都能装，
但**必须是已 root 的真机**：模拟器没有 `su`、没有 USB gadget，功能不可用。

已做的版本适配：通知渠道（API 27+）、`longVersionCode`（28+）、SAF 文档 ID 解析（30+）、
`PendingIntent` 不可变标志（31+）、运行时通知权限与 `READ_MEDIA_IMAGES`（33+）、
前台服务 `dataSync` 类型声明（34+，Android 14 起不声明会直接崩）。

以下两项**与 Android 版本无关**，取决于机型和 ROM（两项均已在 Redmi K60 / Android 15 上实测通过）：

- **PXE 功能**：需要内核识别到 USB OTG 有线网卡（`r8152` / `ax88179_178a` 等），`cdc_ncm` / `cdc_ether` 共享模式驱动收不到 DHCP 广播
- **U 盘模式**：需要内核启用 `CONFIG_USB_CONFIGFS_MASS_STORAGE`，且 configfs gadget 未被系统占用

## 功能一览

界面为单 Activity + 底部 6 个页签：**状态 / PXE 启动 / 镜像 / 客户端 / U 盘 / 设置**。

### PXE 服务
- **DHCP 服务器**（UDP 67）：下发地址池，携带 PXE option 66/67 指向 TFTP 与引导文件，支持 MAC 白名单
- **ProxyDHCP 模式**：已有路由器的局域网里，本机不再分地址，只在 DHCP 应答中补「引导文件名 + TFTP 地址」
  （`yiaddr=0`、不带租期/掩码/网关/DNS），地址由路由器分配，插在别人家网络里不会抢答。开启后本机 IP 必须与路由器同网段，地址池忽略
- **TFTP 服务器**（UDP 69）：下发内置 iPXE（支持 blksize 协商）
- **HTTP 文件服务器**（TCP 8080，可改）：动态生成 iPXE 脚本，镜像/内核支持 Range 断点续传
- **root 网卡配置**：通过 `su` 给 OTG 网卡配静态 IP，并放开非特权端口绑定

### 三种引导方式
| 方式 | 说明 | 典型用途 |
|---|---|---|
| ISO 直启 | `sanboot` 把 HTTP 上的 ISO 当块设备启动 | PVE / Ubuntu / 各类安装盘 |
| 内核 + initrd | 直接加载 kernel / initrd / cmdline | 无盘系统、内核调试 |
| 自定义 iPXE | chain 用户自己的 iPXE 脚本 | 最通用，任意链载 |

- 内置 **iPXE 引导菜单**：主菜单 + 工具子菜单 + Shell，超时可自动引导默认项
- **Windows 安装（wimboot）**：boot.wim / BCD / boot.sdi 缺失时，自动从所选 ISO 里抽取
- **工具目录**：`/sdcard/Download/pxetools/<子目录>/entry.ipxe` 自动进菜单

### U 盘模式（手机当只读 U 盘）
- configfs `mass_storage`，与 adb **共存**（接口 0 = adb，接口 1 = 存储），Windows 识别为
  `USB Composite Device` + `USB 大容量存储设备`
- ISO 挂成只读光驱，`.img` / `.raw` / 定长 `.vhd` 挂成只读磁盘
- 停止 1 秒内完成：恢复普通 USB 设备，`idProduct` 由 0x4EE8 回到 0x4EE7
- 光驱模式受 CD-ROM 单会话 2.36 GB 上限约束，超限会引导改走 PXE 安装

### 网卡与镜像管理
- 多网卡扫描（`eth*` / `enx*`），自动挑 PXE 出口，`cdc_ncm` / `cdc_ether` 等共享模式驱动一律排除
- 读取本机内核配置，直接告诉你哪些 USB 网卡驱动可用
- 镜像导入（SAF 选择器，导入即移动）、结构探测（ISO9660 / UDF / MBR / GPT / ESP / Linux 根分区）、
  qcow2 / vmdk / vhdx / 动态 VHD 提前拒绝

### UI / 其他
- 四套主题：玻璃质感（默认）/ 日间 / 夜间 / 跟随系统
- 双启动图标（默认蓝 / 玻璃），可在设置里切换
- 客户端会话追踪（谁在传、传到哪一步）、实时日志、日志导出
- **退出即收服务**：返回键或划掉任务会停掉 root 侧 helper；helper 自身有 6 秒看门狗，
  系统强停、被杀进程也能自行退出，不留占着 67/69/8080 的孤儿进程

## 架构

```
┌──────────── 手机（App，root） ────────────┐
│ MainActivity（UI，6 页签）                 │
│ PxeService（前台服务 + WakeLock）          │
│   └ PxeServer  ──su──▶ RootHelper（app_process）
│                         ├ DhcpServer   UDP :67
│                         ├ TftpServer   UDP :69
│                         └ HttpFileServer TCP :8080
│ UsbHelper（app_process）── configfs mass_storage
└───────────────────┬───────────────────────┘
                    │ USB OTG 有线网卡（r8152 / ax88179…）
                    ▼  同一二层广播域
        ┌──────────────────────────┐
        │ 目标机：PXE → iPXE → 镜像 │
        └──────────────────────────┘
```

为什么服务跑在独立进程：绑定 67/69 与操作 configfs 都需要 root，而 App 进程不能提权，
所以用 `su` + `app_process` 拉起 `RootHelper` / `UsbHelper`，App 只做编排与展示。

## 工程结构

```
app/src/main/
├── java/com/liteboot/app/
│   ├── MainActivity.kt        UI 与交互（6 页签、弹窗、主题）
│   ├── PxeService.kt          前台服务：启动/停止、通知、WakeLock
│   ├── PxeServer.kt           服务编排、iPXE 脚本生成、日志回读
│   ├── RootHelper.kt          root 进程入口：起 DHCP/TFTP/HTTP + 看门狗
│   ├── UsbHelper.kt           root 进程入口：configfs 挂载 + 看门狗
│   ├── UsbGadget.kt           gadget 配置、journal 校验、restore
│   ├── Root.kt                su 检测、拉起/停止 helper
│   ├── NetConfig.kt           有线网卡配 IP、放开特权端口
│   ├── Config.kt / ConfigCheck.kt   配置模型、持久化、启动前自检
│   ├── EthAutoDetector.kt     网卡扫描与驱动能力判定
│   ├── DiskLayout.kt          镜像结构探测（MBR/GPT/ISO/UDF）
│   ├── IsoImage.kt / UdfImage.kt / DiscImage.kt / ImageProbe.kt
│   ├── WinPayload.kt          从 ISO 抽取 Windows 引导文件
│   ├── SessionTracker.kt      客户端会话
│   ├── LogStore.kt            环形日志
│   └── server/
│       ├── DhcpServer.kt      DHCP（PXE 66/67）
│       ├── TftpServer.kt      TFTP（blksize）
│       └── HttpFileServer.kt  HTTP（Range）
├── res/                       8 个布局、39 个 drawable、四套主题
└── assets/ipxe/               内置引导文件（见下）
```

## 构建

前置：JDK 17+、Android SDK（platform 34、build-tools 34）。

```bash
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

签名：把 keystore 信息写进根目录 `keystore.properties`

```properties
storeFile=/absolute/path/to/your.jks
storePassword=******
keyAlias=******
keyPassword=******
```

没有该文件时自动回退 debug 签名（保证任何人 clone 下来都能构建）。

安装（已是高版本时加 `-d` 允许降级覆盖）：

```bash
adb push app-release.apk /data/local/tmp/liteboot.apk
adb shell 'su -c "pm install -r -d /data/local/tmp/liteboot.apk"'
```

### 内置 iPXE 资产

`app/src/main/assets/ipxe/` 下需要 4 个文件，缺失会导致 PXE 引导失败：

| 文件 | 用途 |
|---|---|
| `ipxe.efi` | UEFI 引导 |
| `ipxe.pxe` | BIOS 引导（全驱动版，VMware e1000 也能用） |
| `undionly.kpxe` | BIOS 备用（复用网卡 UNDI 栈） |
| `wimboot` | Windows 安装引导 |

从 <https://boot.ipxe.org/> 下载对应产物，或按 <https://ipxe.org/download> 自行编译后放入该目录。

## 已知限制

- 必须 root（Magisk / KernelSU / SukiSU 均可），需要 `su` 可用
- 目标机必须与手机在**同一有线二层网络**；PXE 不跨网段（除非有 DHCP 中继）
- 依赖 USB OTG 有线网卡；`cdc_ncm` / `cdc_ether` 这类共享模式驱动收不到 DHCP 广播，不能作出口
- 服务期间保持前台服务常驻，长时间运行注意供电与散热
- U 盘模式光驱单会话上限 2.36 GB（CD-ROM 规范），更大的镜像请走 PXE
- **独占 U 盘模式已验证不可行**（系统 USB 管理会抢回 gadget 配置），只保留与 adb 共存的一套

## 变更记录

按版本记录的详细变更见 [使用说明.md](使用说明.md) 顶部（v3.15 → v3.0）。

## 许可

本项目源码采用 **Apache License 2.0**，版权归 dhhuo 所有（2026）。

- 许可证全文：[LICENSE](LICENSE)
- 归属声明：[NOTICE](NOTICE)
- 第三方组件（内置 iPXE 引导文件，GPL-2.0）：[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
- iPXE 源码获取书面要约：[SOURCE_OFFER.md](SOURCE_OFFER.md)
- 名称与图标使用规则：[TRADEMARK.md](TRADEMARK.md)

```
Copyright 2026 dhhuo

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

> 注意：`app/src/main/assets/ipxe/` 下的四个二进制是 iPXE 项目的 GPL-2.0 产物，
> 不适用 Apache-2.0。再分发时请遵守 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 的义务。
