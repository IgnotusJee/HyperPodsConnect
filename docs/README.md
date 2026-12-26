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

## v2 Phase 1–2 离线证据

| 证据 | 已有覆盖 |
| --- | --- |
| APK 静态核对 | Xiaomi 13 Pro 提取的 HyperOS 4 APK 确认三参空间音频 setter、11 参 HeadsetInfo、setMiRingVisible 和 MiLink 操作状态码语义。样本版本、哈希和符号见 [v2 审计](v2/PROJECT_AUDIT_AND_HYPEROS4_RESEARCH.md)。 |
| Phase 1 JVM 测试 | 覆盖精确会话目标和重连代次、迟到 GATT I/O 失败隔离、MiLink 签名和状态码、卡片解绑还原及图片访问和精确匹配。见[会话测试](../core/src/test/kotlin/moe/chenxy/headphones/engine/HeadphoneSessionManagerTest.kt)、[GATT 测试](../transport/android/src/test/kotlin/moe/chenxy/headphones/transport/android/GattTransportTest.kt)、[MiLink 契约测试](../app/src/test/java/org/hyperpods/connect/hook/milink/MiLinkPhase1ContractTest.kt)和[图片访问测试](../app/src/test/java/org/hyperpods/connect/config/PodImageAccessTest.kt)。 |
| Phase 2 静态与 JVM 测试 | 会话编排已并入 core。第三厂商测试 Provider 经注册贯通核心、IPC 与共享 UI。OPPO 与 Sony 会话测试覆盖同链路命令串行、回读和失败路径。见[第三厂商测试](../app/src/test/java/org/hyperpods/connect/ipc/ThirdVendorIntegrationTest.kt)、[OPPO 会话测试](../protocol/oppo/src/test/kotlin/moe/chenxy/headphones/protocol/oppo/OppoSessionTest.kt)和 [Sony 会话测试](../protocol/sony/src/test/kotlin/moe/chenxy/headphones/protocol/sony/SonySessionTest.kt)。 |

## HyperOS 4 真机验收

目标为 Xiaomi 13 Pro（nuwa / 2210132C）、Android 17（API 37）、HyperOS **OS4.0.2.0.XMBCNXM**。
本仓库已有该 ROM 的静态 APK 样本记录。以下运行结果均待记录。

| 验收项 | 真机通过条件 | 状态 |
| --- | --- | --- |
| Phase 1 · LSPosed 作用域 | 安装完整 APK 后仅重启所选作用域，核对新 PID 与模块版本。检查 Android Bluetooth、Xiaomi Bluetooth、Settings 和 MiLink 目标进程的预期 Hook 组 ACTIVE，缺失签名时对应组安全回退。 | **PENDING** |
| Phase 1–2 · Air5s / WH-1000XM4 / LinkBuds S | 分别验证表中精确组合的 Ready、状态和断线重连。对已证实可写的功能做最小改动、强制回读、恢复并复查；确认 Classic SPP 和 BLE GATT 的同步与控制顺序。 | **PENDING** |
| Phase 1 · MiLink / Settings / 岛 / 弹窗 | 对三款耳机检查卡片投影、详情点击、ANC、空间音频合法值和原操作状态码；核对 Settings 图片与换机/解绑还原、图片调用方权限、官方岛与模块通知/弹窗的一致性、去重与降级。 | **PENDING** |
| Phase 1–2 · 所有权与原生回退 | 在受管设备、另一台受管设备、小米原生耳机及普通蓝牙设备间切换；检查命令只到原 Ready 会话，旧 GATT 失败不影响新代会话，原生卡片、操作和连接展示沿原路径工作。 | **PENDING** |
| Phase 2 · 跨进程恢复 | 验证前后台切换、UI 重新附着和单独重启各选定作用域后，卡片与应用恢复同一新鲜快照。检查宿主换代、过期命令、断线重连和无结果的写入，对账用回读。 | **PENDING** |

ROM 用户可见问题需记录复现路径、前后真机结果及原生设备负向回归，再更新状态。

## 短接入清单

1. 记录精确型号、固件、传输、Android/ROM、官方 App 和模块构建。区分 [OPPO 静态向量](../testdata/fixtures/oppo/official-source/)、[Sony 静态向量](../testdata/fixtures/sony/official-static/)与设备抓包。原始数据留在忽略目录，入库前脱敏并运行隐私检查。
2. 将私有指令与型号策略留在 vendor driver。共享层消费通用 capability 或版本化厂商扩展。名称、UUID 和静态表只支持候选识别，实际状态回读确定可读能力。
3. 每项写能力记录原值、设备响应、独立回读、恢复后的再次回读和重连结果。未知固件或证据不足的功能保持保守门禁。
4. ROM 适配记录精确 APK 符号、目标谓词、安全回退和负向测试。部署完整 APK，重启选定作用域，并将适用矩阵结果及证据补回本账本。
