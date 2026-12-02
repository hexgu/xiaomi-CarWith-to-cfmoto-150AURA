# Material 3 Expressive 安卓端重构记录（2026-12-01）

## 目标

把 CarWithin 安卓端从「普通 Material 3 + 硬编码颜色」重构为 **Material 3 Expressive** 的设计语言与产品哲学：personal（个人化）、adaptive（自适应）、expressive（表现力）。

## 产品哲学落地

| 支柱 | 落地方式 |
|---|---|
| Personal 个人化 | 完整实现 Material You 动态取色能力（`dynamicLightColorScheme` / `dynamicDarkColorScheme`）；默认使用品牌靛蓝种子以保持跨设备视觉一致，Android 12+ 可置 `USE_DYNAMIC_COLOR = true` 跟随壁纸。浅色/深色自动适配。 |
| Adaptive 自适应 | 全部颜色取自 `MaterialTheme.colorScheme` 语义角色（primary / surfaceContainer* / outlineVariant / error…）；字号与圆角走 theme token；内容区可滚动适配不同高度。 |
| Expressive 表现力 | 更圆的形状令牌、强调字重字阶、色调表面分层、药丸按钮、`SegmentedButton`、spring 物理动效。 |

## 设计令牌

- **颜色**：`ui/theme/Color.kt` — `LightScheme` / `DarkScheme`，完整 `surface`、`surfaceContainerLowest…Highest`、`outlineVariant`、`errorContainer` 等角色。
- **形状**：`ui/theme/Theme.kt` — `CarWithinShapes`：extraSmall 8 / small 12 / medium 18 / large 24 / extraLarge 32 dp。
- **字体**：`ui/theme/Type.kt` — `CarWithinTypography`：display/headline 使用 Bold，title 使用 SemiBold，行高放宽。
- **动效**：接入 Material 3 Expressive Motion-physics 系统 —— `MaterialExpressiveTheme` + `MotionScheme.expressive()`，页面切换读取 `MaterialTheme.motionScheme.defaultSpatialSpec()` / `defaultEffectsSpec()`（M3 弹簧令牌），组件自动继承本地 MotionScheme。

## 组件重构

- `Group` → 色调卡片（`surfaceContainerLow` + `shapes.large`），标题使用 `titleSmall` + primary 色。
- `Setting` → 40dp 圆角色调图标块（primary/secondary/tertiary/error container）+ `bodyLarge` 标签；不再使用硬编码 `Blue/Indigo/Orange/Red`。
- 顶部栏 → `FilledTonalIconButton` 设置/返回入口。
- 主操作按钮 → 56dp 药丸按钮（`shapes.extraLarge`）。
- 仪表连接方式（WLAN 直连 / 车机热点）→ `SingleChoiceSegmentedButtonRow` + `SegmentedButton`。
- 预览画面与图标裁剪改用形状令牌。

## 文件改动

- `ui/theme/Theme.kt`、`ui/theme/Color.kt`、`ui/theme/Type.kt`
- `MainActivity.kt`（UI 层；业务逻辑、协议、服务未改动）
- 新增 `androidTest/.../MaterialExpressiveE2eTest.kt`（BDD）

## 验证

- 单元测试：12 个测试类、86 个用例全部通过。
- 仪器化 e2e（`connectedDebugAndroidTest`，API 36 模拟器）8 个用例全部通过，含新增 2 个 Expressive BDD 用例与既有 CFMoto 协议/UI 用例。
- 版本：`versionCode 5`，`versionName 1.3.0`。
- 产物：`deliverables/CarWithin-Android-CFMoto-1.3.0.apk`（debug 签名，可直接侧载安装）。

## 1.3.1 修复：春风 6.2 寸（150AURA）文字布局

选择该仪表时，设置页「CarLife 画布尺寸」右侧长文案 `1200×544（赛600超宽满屏）` 会挤压左侧标签，导致 `CarLife 画布尺寸` 被逐字折行成 `CarLif / e 画布 / 尺寸`，整段文字布局错乱。

根因是共享 `Setting` 行采用「标签单行 + 无宽度约束的 detail」，长 detail 抢占整行宽度。已改为 Material 3 双行列表：标签在上、说明在下，detail 不再争抢标签宽度。

- 新增 BDD e2e 测试 `androidTest/.../Cfmoto62SelectionE2eTest.kt`，3 个用例：
  1. `givenCfmoto62Selected_thenSettingsTextLayoutIsNotSqueezed` —— 断言「CarLife 画布尺寸」文本宽度 ≥ 100dp 且高度 ≤ 40dp（单行），并断言完整画布预设文案可见；
  2. `givenCfmoto62Selected_thenOutputShowsPxcSectionAndSegmentedLinkMode` —— 断言输出页出现「春风仪表（PXC）」与「WLAN 直连 / 车机热点」分段按钮；
  3. `givenCfmoto62Selected_thenChoicePersists` —— 断言选择持久化为 `CFMOTO_62`。
- 在小米 14 配置（1200×2670 px @ 480 dpi = 400×890 dp）复现并验证：修复前该标签被挤压折行，修复后单行显示、完整 detail 可见。
- 结果：`Cfmoto62SelectionE2eTest` 3/3 通过；全量仪器化 11/11 通过。
- 版本：`versionCode 6`，`versionName 1.3.1`；产物 `deliverables/CarWithin-Android-CFMoto-1.3.1.apk`。

## 1.3.2 动效：接入 Material 3 Expressive Motion-physics 系统

1.3.0–1.3.1 的主题基于 `material3 1.4.0`，其中的 `MaterialExpressiveTheme`、`MotionScheme`、`MaterialTheme.motionScheme` 在该版本被标记为 `internal`，外部无法调用，只能手写一条 `spring()` 近似，因此**并未真正使用 M3 Expressive 的 MotionScheme**。

1.3.2 起改用真正的 Motion-physics 系统：

- 依赖：`material3` 显式升级到 **1.5.0**（Compose BOM 保持 2026.02.01；material3 1.5.0 的 POM 自带 compose 1.12.0，满足 compileSdk 37.0）。在 1.5.0 中 `MotionScheme`/`MaterialExpressiveTheme` 为公开 API。
- 主题：`CarWithinTheme` 改用 `MaterialExpressiveTheme(colorScheme, motionScheme = MotionScheme.expressive(), shapes, typography)`，把 expressive MotionScheme 注入本地 CompositionLocal，所有 Material 组件（按钮、开关、菜单、Scrim 等）自动采用 M3 弹簧物理。
- 转场：`AnimatedContent` 的 `transitionSpec` 读取 `MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()`（位移/尺寸=spatial）与 `defaultEffectsSpec<Float>()`（透明度/颜色=effects），不再使用硬编码弹簧常数。
- 验证：小米 14 规格（1200×2670px @480dpi = 400×890dp）下全量仪器化 11/11 通过；单元测试 86 个通过；首页/设置/仪表投屏渲染正常。
- 版本：`versionCode 7`，`versionName 1.3.2`；产物 `deliverables/CarWithin-Android-CFMoto-1.3.2.apk`。


