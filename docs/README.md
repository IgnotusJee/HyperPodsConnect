# Current Device Support & Real-Device Verification Ledger

适用范围与验收规则以 [v2 审计与 HyperOS 4 APK 基线](v2/PROJECT_AUDIT_AND_HYPEROS4_RESEARCH.md)和
[AGENTS.md](../AGENTS.md) 为准。旧计划与实测原始记录见 [Phase 0–16 档案](archive/)。

## 设备支持与既有真机证据

以下结果限于记录中的型号、固件、传输和测试场景，主要来自 Android 16 / HyperOS 3。每项写能力以该功能实际观察到的独立回读和恢复结果为依据。当前驱动在握手后按实际 capability 开放控件。

| 型号 / 固件 / 传输 | 已有真机验证 | 证据 |
| --- | --- | --- |
| OPPO Enco Air5s / 163.163.102 / Classic SPP | 握手、电量、佩戴与 ANC 报告。ANC、内置 EQ、低延迟和空间声开关有可逆回读。自定义 EQ 临时槽创建、编辑、重命名和删除均有回读，用户槽保留，重连后无测试槽残留。历史 MiLink 空间音频能力为只读，独立的空间声开关可写。 | [设备抓包](../testdata/fixtures/oppo/device-capture/)、[OPPO 基线](archive/PHASE0_OPPO_BASELINE.md)、[EQ 恢复](archive/PHASE14_CUSTOM_EQ.md)、[HyperOS 3 实机回归](reverse-engineering/HYPEROS3_ROM_API_ANALYSIS.md) |
| Sony WH-1000XM4 / 2.5.1 / MDR v1 Classic SPP | 握手和电量。NC/ASM 含全效果关闭、环境声等级、NORMAL/VOICE、受支持 EQ 预设，以及活动自定义曲线的最小改动均有回读与恢复。NC/ASM 连接控制循环 20/20。 | [设备抓包](../testdata/fixtures/sony/device-capture/wh-1000xm4-2.5.1/)、[SPP 只读](archive/PHASE8_SONY_CLASSIC_SPP_READONLY.md)、[SPP 控制](archive/PHASE13_SONY_SPP_CONTROLS.md)、[EQ 恢复](archive/PHASE14_CUSTOM_EQ.md) |
| Sony LinkBuds S / 4.2.1 / Tandem v2 BLE GATT | 两台 Android 16 / HyperOS 手机验证握手和电量。NC/ASM 三态、NORMAL/VOICE、12 个官方 EQ 预设及活动自定义曲线均有回读与恢复。环境声支持 1–20 级，实测回读等级为 1、10、11、20，并恢复至初始等级 10。LE Audio 开启时，主会话保持 Ready，佩戴辅助通道未取得有效状态，佩戴保持未知。 | [设备抓包](../testdata/fixtures/sony/device-capture/linkbuds-s-4.2.1/)、[GATT 双机记录](archive/PHASE9_SONY_BLE_GATT_READONLY.md)、[可逆控制](archive/PHASE10_SONY_REVERSIBLE_CONTROLS.md)、[EQ 恢复](archive/PHASE14_CUSTOM_EQ.md)、[佩戴记录](archive/SONY_WEARING_DETECTION.md) |

历史展示验证覆盖三款耳机的官方图片缓存与 Settings 显示、Air5s 的 MiLink 卡片和官方岛，以及 LinkBuds S 的单次解锁亮屏连接弹窗。LinkBuds S 的快照已送达 MiLink，单独重启 MiLink 时蓝牙连接与 Ready 会话均保持；重启后的快照恢复、最终卡片渲染与详情点击仍待验证。跨设备弹窗、锁屏、横屏、通话和快速重连矩阵仍待闭环。见[图片记录](archive/PHASE15_DEVICE_ARTWORK.md)、[HyperOS 3 实机回归](reverse-engineering/HYPEROS3_ROM_API_ANALYSIS.md)和 [MiLink 与弹窗记录](archive/PHASE16_MILINK_POPUP.md)。

## v2 Phase 1–3 离线证据

| 证据 | 已有覆盖 |
| --- | --- |
| APK 静态核对 | Xiaomi 13 Pro 提取的 HyperOS 4 APK 确认三参空间音频 setter、11 参 HeadsetInfo、setMiRingVisible 和 MiLink 操作状态码语义。样本版本、哈希和符号见 [v2 审计](v2/PROJECT_AUDIT_AND_HYPEROS4_RESEARCH.md)。 |
| Phase 1 JVM / Robolectric 测试 | 覆盖精确会话目标和重连代次、迟到 GATT I/O 失败隔离、MiLink 签名和状态码、卡片解绑还原及图片访问和精确匹配。见[会话测试](../core/src/test/kotlin/moe/chenxy/headphones/engine/HeadphoneSessionManagerTest.kt)、[GATT 测试](../transport/android/src/test/kotlin/moe/chenxy/headphones/transport/android/GattTransportTest.kt)、[MiLink 契约测试](../app/src/test/java/org/hyperpods/connect/hook/milink/MiLinkPhase1ContractTest.kt)和[图片访问测试](../app/src/test/java/org/hyperpods/connect/config/PodImageAccessTest.kt)。 |
| Phase 2–3 静态、打包与 JVM 测试 | 会话编排已并入 core，第三厂商测试 Provider 经注册贯通核心、IPC 与共享 UI；OPPO 与 Sony 会话拆解并覆盖同链路命令串行、拼接帧/回读/失败路径及 Classic A2DP 与 LE Audio 路由区分；V3 恢复语义、旧广播退役与 8 份源码匹配测试替换为编译/打包/行为契约测试，OPPO 黄金/抓包测试迁至生产 `:protocol:oppo`。见[第三厂商测试](../app/src/test/java/org/hyperpods/connect/ipc/ThirdVendorIntegrationTest.kt)、[OPPO 会话测试](../protocol/oppo/src/test/kotlin/moe/chenxy/headphones/protocol/oppo/OppoSessionTest.kt)、[Sony 会话测试](../protocol/sony/src/test/kotlin/moe/chenxy/headphones/protocol/sony/SonySessionTest.kt)和[打包与边界测试](../app/src/test/java/org/hyperpods/connect/integration/CompiledBoundaryTest.kt)。 |

## HyperOS 4 真机验收

实测设备为 Xiaomi 13 Pro（nuwa / 2210132C），运行 Android 17（API 37）和 HyperOS **OS4.0.2.0.XMBCNXM**，模块版本 `2.0.7 (15)`。下表按实测基线明确区分 **`d43efc7`**（Track 2，APK SHA-256 `0b0d4b461ebbeaa991313a8fb30d372b329f6d8d418655b3f04dd796cd606c27`）与 **`f5e7051` / `098db22`**（Track 1 前实测）。

| 验收项 | 真机通过条件与当前实测结果 | 状态 |
| --- | --- | --- |
| LSPosed 作用域 | （`d43efc7`）定向重启后，4 个作用域进程均以新 PID 运行，6 组契约全部为 `ACTIVE`。覆盖 `com.xiaomi.bluetooth`（`bluetooth-binder` / `official-island`）、`com.android.settings`（`settings-headset`）、`com.milink.service:core`（`milink-core` / `milink-spatial`）和 `com.milink.service:ui`（`milink-ui`）。 | **PASS** |
| Air5s · 建链与低延迟可逆写入 | （`d43efc7`）OPPO Enco Air5s（`163.163.102` / `CLASSIC_SPP`）达成 `Ready` / `CONTROLLED`。游戏模式（`LOW_LATENCY`）完成 `Off → On → Off`，蓝牙宿主回包和稳定后的 UI 均确认状态变化及恢复原值。logcat 未逐字打印 `READ_BACK_CONFIRMED`。未佩戴时点击 ANC 后仍为 `Off`，佩戴后的 ANC 写入仍待验证。 | **PASS**（限低延迟写入） |
| LinkBuds S · Classic SPP 只读 | （`d43efc7`）Sony LinkBuds S（`4.3.1` / `CLASSIC_SPP`）达成 `Ready` / `READ_ONLY`，点击只读控件触发零写入。 | **PASS** |
| 其余链路与可逆写入 | LinkBuds S LE Audio（`BLE_GATT`）、WH-1000XM4（`CLASSIC_SPP`），以及佩戴状态下 ANC、EQ 和空间音频的写入、回读和还原矩阵。 | **PENDING** |
| Settings · `PodImageProvider` 双向访问控制 | 未授权 Shell 调用被拒绝并返回 `SecurityException`（`098db22`）。（`d43efc7`）`com.android.settings`（UID `1000`）成功读取并渲染 `128×128` 自定义位图，记录到 `Settings hero replaced`，该次合法访问未触发 `SecurityException`；随后通过 App UI 清除自定义图片，Settings 恢复默认图片。 | **PASS** |
| MiLink 卡片 | Air5s（`d43efc7`）和 LinkBuds S（`f5e7051`）卡片正确渲染，未观察到反射异常。 | **PASS** |
| 官方图片、岛与弹窗 | 官方 CDN 图片下载受设备 TLS `SSLHandshakeException` 阻塞（`f5e7051`）。佩戴时的官方岛显示与弹窗矩阵待验证。 | **PENDING** |
| 所有权与切换隔离 | 小米 Air4 SE 原生路径未受干预（`098db22`）；（`d43efc7`）双受管设备从 Sony LinkBuds S（gen 1）切换至 OPPO Enco Air5s（gen 2），未见 Sony 状态、固件信息或 `GENERATION_INVALIDATED` 串入 OPPO 会话。 | **PASS** |
| 普通蓝牙设备负向回归 | 普通非小米、非受管蓝牙设备。 | **PENDING** |
| App 前后台与 MiLink 重启恢复 | （`098db22` / `f5e7051`）App 前后台快照恢复用时 4–77 ms，在 77–84 秒观测窗内均未出现 30 秒硬件轮询；重启 `com.milink.service:core` 后，新 PID 恢复 `ACTIVE` 并重新投影当前快照，蓝牙进程与音频链路不中断。 | **PASS** |
| 蓝牙宿主重启恢复 | （`d43efc7`）`com.android.bluetooth` PID 从 `19217` 变为 `23945` 后，会话自动恢复为 `Ready`。日志未明确记录 `hostInstanceId` 切换和旧控制失效窗口，两项均为 **PENDING**。 | **PARTIAL** |
| 断线超时命令对账 | 断线超时后待处理命令的对账仍待真机验证。 | **PENDING** |

ROM 用户可见问题需记录复现路径、前后真机结果及原生设备负向回归，再更新状态。

## 短接入清单

1. 记录精确型号、固件、传输、Android/ROM、官方 App 和模块构建。区分 [OPPO 静态向量](../testdata/fixtures/oppo/official-source/)、[Sony 静态向量](../testdata/fixtures/sony/official-static/)与设备抓包。原始数据留在忽略目录，入库前脱敏并运行隐私检查。
2. 将私有指令与型号策略留在 vendor driver。共享层消费通用 capability 或版本化厂商扩展。名称、UUID 和静态表只支持候选识别，实际状态回读确定可读能力。
3. 每项写能力记录原值、设备响应、独立回读、恢复后的再次回读和重连结果。未知固件或证据不足的功能保持保守门禁。
4. ROM 适配记录精确 APK 符号、目标谓词、安全回退和负向测试。部署完整 APK，重启选定作用域，并将适用矩阵结果及证据补回本账本。
