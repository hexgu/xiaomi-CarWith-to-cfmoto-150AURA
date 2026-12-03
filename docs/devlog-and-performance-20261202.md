# CarWith 投屏卡顿优化与开发者日志（2026-12-02）

## 目标

在「小米手机 CarWith → 春风 150AURA 6.2 英寸仪表」场景下，手机操控 CarWith 的界面明显卡顿、
帧率低，点击响应偶发十几秒。将响应性能优化到 100 分，并新增默认开启的开发者日志与一键导出。

## 根因分析

旧链路对每一帧 CarLife H.264 做了两次解码和一次再编码：

1. `SurfaceAvcDecoder` 把 CarLife 帧解码到 `SurfaceView` 做手机预览（GPU，成本可接受）。
2. `H264Decoder` 再把同一帧用 `MediaCodec` 解成 YUV，在 Java 里逐像素 `YUV→ARGB` 转成
   `Bitmap`（1024×514 ≈ 52.6 万像素 × 30 FPS）。
3. `VideoPreview` 复制一次 Bitmap，`MirrorSession` 再把 Bitmap 画到编码画布、做 GL 纹理上传，
   `MediaCodec` 重新编码后经 PXC 发给仪表。

第 2、3 步在后台持续占用约半个到接近一个 CPU 核。CarWith 前台渲染和输入线程与之争抢 CPU，
于是出现「界面帧率很低、点击十几秒才响应」。同时 CarLife 的 VIDEO 读取线程同步做上述重活，
读取被拖慢后回压整条链路，进一步放大延迟。

## 优化方案

### 1. H.264 直传（春风主路径，默认开启）

春风 6.2 寸向 CarLife 申请的画布是 1024×514，与仪表 PXC 协商出的画布一致。因此新增
`MirrorSession.AvcTap`：

- `CarLifeSession` 把收到的 Annex-B access unit 放入容量 8 的队列；队列满时丢到下一个关键帧，
  关键帧若缺 SPS/PPS 会自动补上。
- `MirrorSession.run()` 在 PXC 协商后比较 CarLife 画布与仪表画布；一致则 `tap.claim()`，
  以独立发送线程逐帧 `sendAvc` 直传，**完全跳过解码、Bitmap 复制与重编码**。
- 发送线程只做 socket 写入；不占用 VIDEO 读取线程，不阻塞预览。
- 尺寸不一致、无 CarLife 画面（测试图）或非春风仪表时，自动回退到原有解码转码链路，
  功能不受影响。

效果：春风场景下手机侧视频处理从「每帧 CPU 解 YUV + Bitmap + 重编码」降为「仅拷贝字节」，
为前台 CarWith 让出 CPU，这是解决卡顿的关键。

### 2. 让出前台资源

- 需要转码时，`MirrorSession` 发送线程降为 `THREAD_PRIORITY_BACKGROUND`，优先保证前台 UI。
- 编码器声明 `KEY_OPERATING_RATE`，按实际帧率工作，避免被驱动按更高频率拉满。
- 直传路径不创建编码器，不再有编码器预热与码率控制开销。

### 3. 响应性能评分

`MirrorSession` 每秒根据每帧处理耗时与帧预算计算 0–100 分，并通过 `Listener.score()` 上报；
直传路径固定 100。设置 →「诊断与实验」显示当前评分，用于判断是否达到目标。

## 开发者日志（默认开启）

新增 `DevLog`：

- 默认开启，可在「诊断与实验 → 开发者日志」关闭；开关持久化。
- 单后台线程 + 有界队列写文件（`filesDir/devlogs/carwithin.log`），2 MB 轮转、保留 3 份；
  队列满只丢弃日志行，绝不阻塞投屏。
- 收集内容：
  - 应用内全部 `record()` 消息、CarLife 协议日志（`CarLifeLink` sink）、投屏会话与性能统计；
  - 设备/系统/ABI/内存/电池/热状态/屏幕等环境信息；
  - 当前设置快照（Wi-Fi 密码等敏感字段脱敏为 `***`）；
  - 未捕获异常堆栈（`crash-*.log`）。
- **一键导出**：`DevLog.buildReport()` 把内存环形缓冲、日志文件末尾、环境信息、设置、本进程
  Logcat（`logcat -d --pid`，最近 3000 行）与崩溃记录合并为一个文本文件，经 `FileProvider`
  调起系统分享面板，可直接发微信/邮件/存档。

## 验证

- 单元测试：`testDebugUnitTest` 全部通过。
- 仪器化 BDD e2e：
  - `DevLogE2eTest`：写入标记消息后，导出报告包含环境、设置、日志与 Logcat 段落。
  - `PassthroughE2eTest`：伪造春风仪表逐帧拉取，`MirrorSession` 以 raw tap 运行时，
    仪表收到的每一帧与 CarLife 输入逐字节一致（证明直传未解码/重编码）。
  - 既有春风 5/6.2 寸协议、UI、选型 e2e 继续通过。
- 产物：`deliverables/CarWithin-Android-CFMoto-1.4.0.apk`。


## 1.4.1 追加优化

- CarLife 视频读取线程降为后台优先级，触控线程保持前台优先级，前台 CarWith 渲染优先获得 CPU。
- 直传热路径不再整帧 `clone`：CarLife 已是 Annex-B 时直接复用该帧缓冲。
- 直传静止补帧：画面不变时每 500ms 重发最后一帧，避免仪表逐帧拉取超时黑屏；等待关键帧超过 5s 会明确报错。
- 验收：单元测试全过，仪器化 e2e 13/13 通过（含 `PassthroughE2eTest`）。

## 待实车验证

- 真机小米 CarWith + 春风 150AURA：确认 CarLife 上报画布与仪表协商一致而走直传；
  若不一致会自动回退转码，需在日志中确认实际走了哪条路径（搜索「高性能直传」/「回退解码转码」）。
- 直传直接使用 CarLife 的 H.264，若个别固件对 SPS/PPS 或 profile 挑剔，可先在诊断页关闭
  「高性能直传」再复测（后续可加开关）。
- 长时间运行、锁屏/后台、热点直连与 P2P 直连仍需分别复测。

## 1.8.2：按实车长日志重做转码链路（2026-12-02 夜）

### 日志里到底发生了什么

`CarWithin-diagnostics-20261202-223821.jsonl`（13 549 行，含 9 次 incident）覆盖 5 场会话：
8462（失败）、c919（九号 5 寸）、c349（春风 6.2 寸 21 分钟）、1693 / 3742 / 687a（春风 6.2 寸，687a 19 分钟）。

| 证据 | 数值 | 结论 |
| --- | --- | --- |
| `dash` 快照 `processCpuTicks` 差分 | 常驻 **108–130 %**（≈1.2 核） | 本进程一整核在跑视频 |
| `FPS：来源 18–20 / 编码 19–20` | CarLife 画布写的是 30 fps | 读取链路只能吃到 20 fps |
| `请求画布 1024x514@30` → `画布 1024x576@30` | CarWith 把高度取整成 16:9 | 直传永远对不上尺寸 |
| `直传尺寸不匹配，回退解码转码：1024×576 → 1024×514` | 4 场会话全部命中 | 一直走 CPU 位图链路 |
| `视频帧 #N … 加密=true`（VIDEO 8240，本地 TCP） | 手机在同一台机器上 | 读取慢 → TCP 回压 → CarWith 渲染/输入排队 |
| `H264Decoder.queue` 里 `dequeueInputBuffer(8000)+dequeueInputBuffer(40000)` | 每帧最坏 48 ms | **这就是 20 fps 的天花板**：读取线程被解码器阻塞 |
| `previous_exit / reason=low_memory`、`trim_memory` ×5 | 堆 256 MB | 每帧 2 张 1024×576 ARGB 位图 + int[] 的代价 |

也就是说：卡顿不是「投屏协议慢」，而是**我们在手机本地抢了一整核，还替手机把读取速度锁在 20 fps**。
点一下 1 秒、高德里 10 秒，是 CarWith（以及它里面跑的高德）在等被我们回压住的发送队列。
导航位置晚一分钟同源：手机侧画面与输入都被拖住，地图上的定位于是落后（本应用全程不碰定位，
见下）。

### 改了什么

1. **新增 `GpuVideoPipeline`（CFMOTO 转码主路径）**：MediaCodec 解码到 `SurfaceTexture`，
   GL 把外置纹理按 `StreamProfile.rect()` 缩放进编码器 `Surface`，再硬件编码。
   CPU 只搬压缩字节，不再做 YUV→ARGB、不再 Bitmap 复制。尺寸一致时仍走原地直传，逻辑不变。
2. **读取线程彻底解耦**：投影只在读取线程做「解析 SPS/PPS + 入队（8 格，满了丢到下一个关键帧）」，
   解码/绘制/编码/发送都在投屏线程按仪表拉帧节奏跑。读取线程不再等解码器，20 fps 天花板消失。
3. **不再每 500 ms 强塞关键帧**：编码器 I 帧间隔 1 s→2 s，去掉固定 `REQUEST_SYNC_FRAME`，
   码率不再被无意义 IDR 吃掉（日志里每窗口 2 个关键帧、最大压缩帧 30+ KiB）。
4. **评分改成真话**：旧评分只看「每帧处理耗时」，20 fps 也永远 100 分。新评分同时看解码 fps
   与目标 fps、发帧等待、队列丢帧，20 fps 场景会掉到 80 分左右；GPU 链路达标才是 100。
   顺带把 `lastSendAgeMs` 的 `Long.MAX_VALUE` 收敛成 -1，incident 里不再出现 9223372036854775807。
5. **诊断补料**：GPU 链路每秒上报解码/编码 fps、发帧等待、丢帧；每 10 秒一行明细；
   仪表盘快照 `instrument.session.gpu` 里带 `decodedFps / encodedFps / queueDrops / decoderDrops`。
   新增 `location` 探针（只读系统开关，`appLocationRequests=0`、`carGpsSent=0`），
   用来下次日志直接回答「有没有重复占用高精定位」。

### 与导航延迟的关系

本应用没有 `LocationManager` 调用，Manifest 里定位权限止于 `maxSdkVersion=32`，
P2P 用的是 `NEARBY_WIFI_DEVICES`（`neverForLocation`）；CarLife 侧也从不发车机 GPS
（`MSG_CMD_CAR_GPS=0x18010` 一次都没发过）。导航只能、也确实是手机自己的 GPS。
上一版把手机 CPU 占满、把 CarLife 发送回压到 20 fps，高德的定位回调与地图刷新一起被拖慢，
于是表现为「定位晚一分钟」。这条链路的修复要靠上面的 1、2，不靠动定位。

### 验证

- `./gradlew testDebugUnitTest`：全过（含新增的硬按键枚举/滑动/协议对照用例）。
- `GpuTranscodeE2eTest`（仪器化 BDD）：在设备上用硬件编码器造 1024×576 的 CarLife 码流，
  伪造 150AURA 走完探测/身份/协商（仪表要 1024×515），断言仪表收到的是能解、且解出
  **1024×514** 的合法 H.264，并且日志里出现「GPU 转码」而不是回退位图链路。
- 待实车：看新日志里 `GPU 转码：解码 x / 编码 y FPS` 是否到 30、`dash` 快照 `processCpuTicks`
  应显著低于 100 %，以及点一下的响应时间。

## 1.8.3 修复：仪表画面上下颠倒

1.8.2 的 GPU 转码把 CarLife 的 H.264 解到 `SurfaceTexture` 后，纹理坐标又按「GL 的 y 向上、
纹理的 y 向下」手动翻了一次。但 `SurfaceTexture.getTransformMatrix()` 返回的矩阵本身已经带了
解码器画面自上而下的翻转，两处翻转叠加，仪表上就成了上下颠倒（整屏 180° 镜像，不是旋转）。

修法是让纹理坐标与顶点同向（`0,0 / 1,0 / 0,1 / 1,1`），只保留变换矩阵里那一次翻转：
`GpuVideoPipeline.rebuildLayout()`。填充模式（拉伸/裁切/完整显示）走的仍是 `StreamProfile.rect()`，
不受影响；直传链路（尺寸一致时逐字节转发）本来就没有二次翻转，不受影响。

回归用例：`GpuTranscodeE2eTest.givenCarLifePictureWithBrightTop_thenDashboardReceivesUprightPicture`。
它让 CarLife 码流「顶白底黑」，再解仪表收到的码流，断言上半幅平均亮度显著高于下半幅。
修复前该用例实测 `顶 0 / 底 227`（正好颠倒），修复后 `顶 227 / 底 0`。
