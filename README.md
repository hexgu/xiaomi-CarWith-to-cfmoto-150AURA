# CarWithin for Android · 小米 CarWith → 春风 150AURA 6.2″

> [!WARNING]
> **不建议使用本仓库及相关产物。** 本项目仅用于代开发与研究用途，不是面向普通用户的发行版。
> 作者本人没有小米手机，也没有春风 150AURA，无法进行实车验证，不会长期维护。
>
> 针对小米 CarWith 与春风 150AURA 协议的研究和逆向成果，会持续向上游
> [xmz28/CarWithin](https://github.com/xmz28/CarWithin) 提交 PR。
>
> 日常使用建议改用：
> - iOS：[xmz28/CarWithin](https://github.com/xmz28/CarWithin)
> - Android：[yuppiesnotzhuhao/QITOU](https://github.com/yuppiesnotzhuhao/QITOU)

这是从 [xmz28/CarWithin](https://github.com/xmz28/CarWithin) 分出的 **Android 专用分支**，只保留 Android 端，并针对
**小米 14 的 CarWith → 春风 150AURA 6.2 英寸仪表**做单独优化与设计。iOS 端代码、构建脚本与文档已从本分支移除，
上游仍保留完整的 iOS 版本。

本分支在 Android 上接收系统 CarLife 画面，提供手机预览、触控回传、Wi-Fi Direct / 热点仪表投屏，并针对
150AURA 增加了 H.264 直传、蓝牙车把按键桥和常开的黑匣子诊断日志。

## 特性

- **H.264 直传（春风 6.2 寸默认）**：手机侧 CarLife 画布与仪表协商画布一致时，逐帧直接转发 H.264，
  跳过 CPU 解码、Bitmap 复制与重新编码，解决 CarWith 界面卡顿、点击十几秒才响应的问题；尺寸不一致或
  码流异常时自动回退转码。
- **响应性能评分**：诊断页实时显示 0–100 分，可判断当前是否走直传。
- **车把按键桥（实验）**：CFMOTO 车把按键经蓝牙 AVRCP 到达手机后，由应用识别单按/双击/长按，再经
  CarLife TOUCH 通道的 `0x68008` 硬按键帧转发给小米 CarWith；提供导航键 / 媒体键 / 混合三套映射。
- **黑匣子诊断日志（默认开启）**：JSON Lines、mmap 落盘、会话号、10 秒仪表盘、异常自动冻结最近 3 分钟，
  可在应用内一键导出并分享。
- **亿连 EasyConn / PXC**：TCP 10920→10922，探测 10930；支持 10915–10935 回退、RSA HUID 签名、SN 校验、
  动态画布协商与逐帧 114 拉取。
- **多地址 CarLife 接收**：先探测回环，再探测本机 Wi-Fi/P2P IPv4，同一会话的全部通道固定同一地址。
- **扫码配对**：离线 ZXing 扫描仪表二维码，自动回填 SSID / 密码 / MAC / 型号；支持 WLAN 直连与车机热点。
- **Material 3 Expressive**：完整主题令牌、Material You 动态取色（可选，默认品牌靛蓝）、形状与字阶令牌、spring 物理动效。

## 兼容性

| 场景 | 状态 |
| --- | --- |
| 小米 14 + 春风 150AURA 6.2 寸 | 仅有测试用户的实机日志，作者未持有该设备。PXC 画布 1024×515、编码取偶 1024×514；蓝牙车把按键已有实机日志 |
| 春风 5 寸 | 继承上游 PXC 支持 |
| 九号、台铃、极核等其他仪表 | 保留上游配置，不是本分支的优化重点 |
| OPPO PHB110 + Car+ 同机 CarLife | 上游已验证出画与触控 |

最低安装目标为 **Android 8.0（API 26）**。同机 CarLife 需要手机自带兼容的车联组件；本分支以小米
CarWith 为主路径，其他手机、系统版本和 Car+ 版本需要独立验证。H.264 直传实际走哪条路径，可在
「诊断与实验」的日志中搜索「高性能直传」或「回退解码转码」。

## 下载与安装

从本仓库的 [GitHub Releases](https://github.com/hexgu/xiaomi-CarWith-to-cfmoto-150AURA/releases) 下载带 APK
附件的版本，在手机上打开并按系统提示安装。当前源码版本为 **1.8.1（versionCode 15）**；尚未发布 Release 时，
可按下方「从源码构建」自行生成 debug 包（debug 签名，可覆盖安装升级）。

## 快速开始

1. **先配对蓝牙**：手机与 150AURA 车机保持蓝牙连接（不是 Wi-Fi）。车把按键走蓝牙 AVRCP，没有这步就收不到按键。
2. 打开手机 Wi-Fi，让仪表进入投屏或导航互联模式。
3. 打开 CarWithin →「当前输出」→ 选择「春风 6.2 寸（150AURA）」→ 扫描或输入仪表配对信息并连接。
4. 回首页点「启动本机 CarLife」，应用会优先唤起小米 CarWith 入口；进入 CarWith 后可切回 CarWithin 预览或全屏。
5. 无画面时先试「当前输出」里的动态测试图；结束后在首页停止 CarLife。

小米 CarWith 可能把 CarLife 端口绑在本机 Wi-Fi/P2P 地址而不是回环。应用会先探测回环，再尝试本机
Wi-Fi/P2P IPv4，并按同一地址建立全部通道。

「设置 → 画面帧率」支持 20 / 25 / 30 FPS。实际帧率取决于手机与仪表。

### 车把按键（春风 150AURA，实验）

在「诊断与实验 → 车把按键」中可开关并切换映射：

- **导航键**：▲/▼ → DPAD_UP/DOWN，OK → DPAD_CENTER，OK 双击 → BACK，OK 长按 → HOME，▲/▼ 双击 → LEFT/RIGHT。
- **媒体键**：▲/▼ → 上一曲/下一曲，OK → 播放/暂停，OK 长按 → 停止。
- **混合**：▲/▼ 切歌，OK 播放暂停，OK 长按 → HOME。

150AURA 是否走 AVRCP、CarWith 是否响应方向硬按键，均以实车日志为准；诊断页提供 DPAD_DOWN、
MEDIA_NEXT、MEDIA_PLAY_PAUSE 三个自检按钮，可分别验证硬按键通路。详见
[车把按键适配记录](docs/米-carwith-春风150aura-车把按键适配-20261202.md)。

### 诊断日志

日志默认开启，写入应用私有目录，目录上限 1 GB、单文件 64 MB 自动分片，连续重复日志合并为一行。
连接/协议/音视频/触摸/系统五层覆盖；非正常断连、无画面、崩溃等会冻结最近 3 分钟到 `incident/`。
「诊断与实验 → 一键导出」会合并当前与历史轮次，优先直接拉起微信，没有微信则走系统分享。
内测期默认全量、不脱敏（Wi-Fi 密码、MAC、蓝牙名原样写入），只发给维护者，不要公开上传。

## 从源码构建

需要 **JDK 21**、**Android SDK 37** 和 Gradle Wrapper（自动下载 Gradle 9.4.1）。

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Windows 使用 `gradlew.bat`，参数相同。Debug APK 位于 `app/build/outputs/apk/debug/`。正式发行包请使用
自己的 release key 签名；版本号与构建号定义在 `app/build.gradle.kts`。

本仓库的「关于 → 检查更新」从本仓库 Latest Release 读取 `update.json` 与 APK 附件，因此发布时需要同时
上传 `update.json` 与对应 APK。

## 项目结构

```
app/                    Android 应用（Kotlin + Java + Compose）
gradle/                 Gradle Wrapper 与版本目录
docs/                   本分支的调研、适配与重构记录
THIRD_PARTY_NOTICES.md  第三方代码与许可声明
LICENSE                 AGPL-3.0
```

## 文档

- [小米 CarWith + 春风 150AURA 外部仓库调研与适配](docs/米-carwith-春风150aura-调研-20261201.md)
- [车把按键控制：调研、适配与实车日志](docs/米-carwith-春风150aura-车把按键适配-20261202.md)
- [投屏卡顿优化与开发者日志](docs/devlog-and-performance-20261202.md)
- [Material 3 Expressive 重构记录](docs/material3-expressive-refactor-20261201.md)

## 来源与致谢

本分支的代码与结论来自上游、上游 PR、公开仓库调研以及第三方组件。下面按来源列出，完整许可文本见
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

### 上游与本分支基础

| 来源 | 作者 | 在本项目中的角色 | 许可 |
| --- | --- | --- | --- |
| [xmz28/CarWithin](https://github.com/xmz28/CarWithin) | [xmz28](https://github.com/xmz28) | iOS 与 Android 原始项目，本仓库的上游与设计基础 | AGPL-3.0 |
| [CarWithin PR #92](https://github.com/xmz28/CarWithin/pull/92) | [xiaoA0v0 / fanzhenwei](https://github.com/xiaoA0v0) | Android 端亿连 EasyConn/PXC 输出、二维码扫码配对、小米 CarWith 入口（上游 PR，仍开放） | AGPL-3.0 |
| [xmz28/ninebot_pro](https://github.com/xmz28/ninebot_pro) | [xmz28](https://github.com/xmz28) | 九号/台铃/极核仪表输出、P2P 核验、视频编码与测试的实现来源 | 见上游仓库 |

### 调研与思路参考（未复制其源码）

| 来源 | 作者 | 参考内容 | 许可 |
| --- | --- | --- | --- |
| [Lw-erpang/MoreLife](https://github.com/Lw-erpang/MoreLife) | [Lw-erpang](https://github.com/Lw-erpang) | CarWith → 150AURA 的 1024×515 画布、515→514 向下取偶、PXC 10920/10921/10922 与 10930 探测 | MIT |
| [yuppiesnotzhuhao/QITOU](https://github.com/yuppiesnotzhuhao/QITOU) | [yuppiesnotzhuhao](https://github.com/yuppiesnotzhuhao) | 多地址 CarLife 接收、PXC 多命令/多身份兜底 | AGPL-3.0 |
| [zanderp/open-cfmoto](https://github.com/zanderp/open-cfmoto) | [zanderp](https://github.com/zanderp) | PXC/EasyConn 逆向结论、CFDL16/CFDL26 两代仪表、车把 AVRCP 实测 | AGPL-3.0 |
| [vincenzobpt/MOTO-HUB](https://github.com/vincenzobpt/MOTO-HUB) / [charliecharlieO-o/ridedaemon-lib](https://github.com/charliecharlieO-o/ridedaemon-lib) | [vincenzobpt](https://github.com/vincenzobpt) / [charliecharlieO-o](https://github.com/charliecharlieO-o) | EasyConn/T-Box 协议库与多品牌仪表思路 | AGPL-3.0 / GPL-3.0 |
| [taksssss/carone](https://github.com/taksssss/carone) | [taksssss](https://github.com/taksssss) | CarLife 硬按键 `0x68008` 与方控媒体键转发 | GPL 系 |
| [XaoZzzzz/CarWithin-450SR](https://github.com/XaoZzzzz/CarWithin-450SR) | [XaoZzzzz](https://github.com/XaoZzzzz) | CFMOTO 450SR 车把按键走蓝牙 AVRCP 的实证（iOS） | AGPL-3.0 |
| [z626213826/CarWithin-handlebar](https://github.com/z626213826/CarWithin-handlebar) | [z626213826](https://github.com/z626213826) | 「不猜协议、先抓日志」的未知报文嗅探思路（九号/iOS） | 见上游仓库 |
| [jjuugk/CarPToCarL](https://github.com/jjuugk/CarPToCarL) | [jjuugk](https://github.com/jjuugk) | CarLife→CarPlay 反向链路，仅作对照 | MIT |
| [iamr0s/carvex-android](https://github.com/iamr0s/carvex-android) | [iamr0s](https://github.com/iamr0s) | CarLife 宿主绑定参考 | GPL-3.0 |

以上项目仅用于核对协议事实与交互思路；本分支的 Android 实现为独立编写。各项目的许可与版权归其作者所有。
也感谢 [xmz28/CarWithin](https://github.com/xmz28/CarWithin) 其他公开 fork 的作者（如五羊 PXC 等适配分支）
在车型协议与实车验证上的分享。

### 随代码分发的第三方组件

| 组件 | 作者 | 用途 | 许可 |
| --- | --- | --- | --- |
| [CarNine](https://github.com/xiaolu5hao/CarNine-Ninebot) | [xiaolu5hao](https://github.com/xiaolu5hao) | CarLife 会话与软件解码（`CarLifeLink`、`H264Decoder`） | Apache-2.0 |
| [KCP](https://github.com/skywind3000/kcp) | [skywind3000](https://github.com/skywind3000) | 可靠 UDP 核心的 Java 移植 | MIT |
| [ZXing](https://github.com/zxing/zxing) / [ZXing Android Embedded](https://github.com/journeyapps/zxing-android-embedded) | ZXing / JourneyApps | 离线二维码扫描 | Apache-2.0 |
| AndroidX / Jetpack Compose / Material 3 | Google | UI、生命周期与 Material 3 Expressive | Apache-2.0 |

## 许可

本仓库沿用上游的 [AGPL-3.0](LICENSE)。第三方代码与文本的许可见
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 以及 `app/src/main/assets/licenses/`。
本项目按现状提供，不对仪表协议兼容性、实车安全或数据完整性作任何担保；刷写、接线与骑行风险由使用者自行承担。
