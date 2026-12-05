# 第三方组件声明 / Third-party notices

本项目（轻启 LiteBoot）除下列第三方组件外，其余源码均为原创，采用 **Apache-2.0** 许可（见 [LICENSE](LICENSE)）。

内置的 iPXE 组件以**独立二进制文件**形式随 APK 分发，作为 TFTP 下发的引导文件使用，
不与本项目源码链接或编译合并（属 GPL v2 所称的 *mere aggregation*），因此不影响本项目自身的许可选择。

---

## iPXE 与 wimboot

| 项 | 内容 |
|---|---|
| 上游项目 | iPXE — <https://ipxe.org> / <https://github.com/ipxe/ipxe> |
| 许可证 | GNU General Public License v2（GPL-2.0），全文见 `third_party/ipxe/GPL-2.0.txt` |
| 分发方式 | 作为 App 资源文件内置于 `app/src/main/assets/ipxe/`，运行时经 TFTP 下发给 PXE 客户端 |
| 是否修改 | **未修改**。均为上游官方预编译二进制，未改动源码，未重新编译 |
| 获取渠道 | 官方下载站 <https://boot.ipxe.org/>（wimboot 亦可取自 <https://github.com/ipxe/wimboot/releases>） |

具体文件：

| 文件 | 大小(字节) | SHA-256 | 版本标记 |
|---|---|---|---|
| `ipxe.efi` | 1187328 | `e5ae1d391ca560677592d6a07c078aa1c57394f0f37c680f832a4cc4012f08fc` | 二进制内标记 `2.0.0+ (gb87b9)` |
| `ipxe.pxe` | 428589 | `e5946e6648360714bbd68e933a394a39d7e283e8b2a0ff8dfd54c328d2974247` | 二进制内无版本串（压缩镜像） |
| `undionly.kpxe` | 80942 | `d97b16a1bbb6077f3ee023530f13f27dbfc60ed04dd50fe7280b8aefe984abc2` | 二进制内无版本串（压缩镜像） |
| `wimboot` | 76064 | `5f067ccdc4d084d5bf77b6c853bd0f8402dfc2b4cd1b103d358993ae97fae8e3` | `wimboot v2.9.0`（x86_64 unsigned） |

> 说明：`ipxe.pxe` 与 `undionly.kpxe` 为压缩镜像，文件内不含可读版本字符串；它们与 `ipxe.efi`
> 同批自官方渠道获取。对应源码按 [SOURCE_OFFER.md](SOURCE_OFFER.md) 提供。

### 你的义务（如果你再分发本项目或其 APK）

GPL-2.0 要求你在分发这些二进制时：

1. 附带 GPL-2.0 许可证全文（本仓库 `third_party/ipxe/GPL-2.0.txt`）；
2. 保留版权声明与本声明文件；
3. 能向接收者提供**完整对应源码**（按 GPL v2 §3，可用书面要约方式，见 `SOURCE_OFFER.md`）；
4. 不得对这些二进制附加额外限制（例如禁止商用），否则与 GPL 冲突。

如果你只修改本项目自有代码、不动 iPXE 二进制，你自己的代码可以继续用 Apache-2.0。

---

## AndroidX / Material Components 等

通过 Gradle 依赖引入（`androidx.core:core-ktx`、`androidx.appcompat:appcompat`、
`com.google.android.material:material`、`androidx.activity:activity-ktx`、
`androidx.lifecycle:lifecycle-runtime-ktx`），均采用 **Apache-2.0**，未修改源码。
其版权归 The Android Open Source Project 及各库作者所有，许可证全文见各依赖包内的 `LICENSE` 文件。

## Gradle Wrapper

`gradlew`、`gradlew.bat`、`gradle/wrapper/*` 由 Gradle 官方生成，采用 **Apache-2.0**。