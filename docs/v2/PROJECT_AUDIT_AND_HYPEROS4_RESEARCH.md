# HyperPodsConnect 全面资产盘点、代码质量诊断与 HyperOS 4 实证调研报告

> **审查基线**：`origin/master` @ `ffccaf6`（当前工作分支 `refactor/v2-audit-and-governance`）<br>
> **逆向实机样本**：Xiaomi 13 Pro (`nuwa`, `2210132C`) / Android 17 (API 37) / HyperOS `OS4.0.2.0.XMBCNXM`<br>
> **协作核对流程**：GPT 6.2 Sol 完成代码初筛与 HyperOS 4 实机 APK 拉取反编译（原始证据见本地 git 忽略目录 `build/audit-v2/CODEBASE_SCREENING_RAW.md` 与 `build/rom-analysis-hyperos4/FINDINGS_RAW.md`）；Gemini Neon 与 GPT 6.3 Astra 完成独立双强交叉核对与源码/字节码抽检（`build/audit-v2/ASTRA_CROSSCHECK.md`）。本文档严格遵循**奥卡姆剃刀原则**与**实证优先原则**，不含未经验证的猜测。

---

## 一、核心结论摘要

1. **不要推倒重来，但也不要沿旧计划继续堆代码**：协议字节层、脱敏真机 fixture、确认回读语义和抓包工具链是真正的高价值核心资产；但外围的会话生命周期、IPC 恢复语义、巨型 Session/Hook/UI 壳以及旧的 16 阶段路线图已经明显膨胀且存在严重缺陷，需要**有边界地收缩与重构**。
2. **发现 5 类发版阻塞与高优先级代码缺陷（3 项 P0 + 2 项 P1，其中含 3 处当前 HyperOS 4 APK 已确认的 Hook 契约不兼容）**：
   - **P0 控制命令跨设备误写**：校验设备与抓取会话分离，切换设备或重连时可能把 A 设备的写入打到 B 设备上。
   - **P0 会话归属分裂与生命周期竞态**：连接不支持设备会发布 `Failed(B)` 却保留旧会话 `A` 存活；锁外判重与并发调度存在竞态。
   - **P0 GATT 跨 generation 延迟失败误杀**：`GattTransport` 失败回调读取当前 generation，旧 I/O 失败可能误杀新重连链路。
   - **P1 MiLink 状态码被电量覆盖 + 当前 HyperOS 4 APK 三处 Hook 契约不兼容**：`MiLinkServiceHook` 对 `getHeadsetPropertyBlock()` 覆写了电量百分比，而实际契约要求返回操作状态码（`100/201/202/206`）；在当前 `OS4.0.2.0.XMBCNXM` APK 上，`ProfileContext.setAudioEffectState` 为三参（导致整个空间音频 Hook 组被禁用）、`HeadsetInfo` 构造器为 11 参（10 参构造 Hook 跳过并记录告警，构造投影失效）、`HeadSetsDetail` 为 `setMiRingVisible` 而无 `setRingVisible`（抛出异常并跳过同一代码块后续空间音频与卡片更新）。
   - **P1 跨进程图片 Provider 权限与回退隐患**：`PodImageProvider` 导出后仅校验文件名白名单、未校验调用方身份；`PodImageLoader` 使用 `findOrLatest` 回退存在错图风险。
3. **HyperOS 4 小米互联中心（MiLink）痛点经字节码实证后去伪存真**：部分传闻（如音量整数除法 Bug）已被 Dalvik 字节码证伪；真正存在代码级缺陷或明确限制的包括 `AncBatteryController` 旧回调缺少地址核对、`EarphoneSupervisorKt` 将 `127` 钳制成 `100`、`DiscoveryImpl` 单活跃快照且先发布再刷新、`MiuiBluetoothNotification` 缺失 `ConnectManager` 丢弃提示等。**只修有明确字节码/复现证据且边界可控的问题，不做泛化“系统补丁框架”或重型 C++ Native Hook。**

---

## 二、项目资产真伪盘点与代码质量诊断

### 1. 代码规模分布（`origin/master` @ `ffccaf6`）

全仓库业务代码约 **25,358 行**（其中 `:app` 占 **15,049 行 / 60%**），测试代码约 **13,244 行**。表面上拆了 6 个 Gradle 模块，但核心复杂度高度堆积在少数巨型文件（God Class）中：

| 热点文件 | 行数 | 核心问题诊断 |
| --- | ---: | --- |
| `protocol/sony/.../SonySession.kt` | 1,622 | 含 4 把 Mutex（lifecycle / primary exchange / AutoPlay exchange / operation）；将握手、路由、轮询、ACK/响应等待、5 条写操作重复样板、辅助 GATT 和同步诊断日志全塞在一个类里；诊断 `emit` 阻塞 RX/TX 路径。 |
| `protocol/oppo/.../OppoSession.kt` | 1,078 | 含 2 把 Mutex；传输生命周期、批量能力发现、选择器规则、写事务、自定义 EQ 槽位管理与诊断全耦合在同一类里。 |
| `app/.../ui/MainUI.kt` | 1,070 | 单个 Composable 内复制了几十个本地 `mutableStateOf` 状态副本、每 30 秒周期性下发硬件 `RefreshAll`（配合每 5 秒检查一次的 75 秒响应超时阈值作为保活判断）以及直接广播收发；`MainTabs.kt`（638 行）大量透传重复参数和回调。 |
| `app/.../hook/BluetoothUpstreamHeadsetHook.kt` | 779 | 混杂重载探测、伪造小米耳机标记、短混淆别名（`B`/`O0`/`z1`/`m0`——其中 `O0` 在 HyperOS 4 已有歧义）、官方超级岛与旧版数字 ANC 映射。 |
| `app/.../hook/SettingsHeadsetHook.kt` | 756 | 强依赖内部字段反射（`mRootView`/`mDevice`/`mDeviceId`/`mAncCached` 等），UI 刷新路径与反射状态紧耦合。 |
| `app/.../hook/milink/MiLinkServiceHook.kt` | 717 | 进程内保留独立可变缓存、存在 `getHeadsetPropertyBlock` 状态码覆盖 Bug、3 处 HyperOS 4 签名不兼容、视图更新缺少 detach/rebind 还原，且外层探测 `ACTIVE` 会掩盖内嵌安装静默失败。 |
| `transport/android/.../GattTransport.kt` | 623 | 存在旧 I/O 失败读取当前 generation 的竞态风险；通知队列与回调队列无界（缺明确溢出失败语义）。 |
| `app/.../pods/HeadphoneSessionCoordinator.kt` | 607 | 与 `HeadphoneUiState`、Hook 进程一起形成多份平行状态缓存，仍残留旧版数字 ANC 编码（`1/2/3/4`），并在内部直接消费 11 条兼容广播 action（`HeadphoneSessionCoordinator.kt:93–135`）。 |
| `app/.../ipc/HeadphoneIpcContract.kt` | 576 | 承载完整快照序列化与 14 种命令类型（2 条 V3 主广播）；外部仍并存声明了 16 个 action 常量的 `HeadphoneActionContract`（`HeadphoneActionContract.kt:9–30`）；消费端 `HeadphoneUiState` 仅在 `hostInstanceId` 相同时比较顺序，宿主重启切换时可能受旧包干扰。 |

### 2. 必须优先修复的阻塞级缺陷（双强交叉核实）

1. **P0 — 控制命令跨设备误写**（`HeadphoneCommandClient.kt:15–24` → `BluetoothProcessRuntimeHost.kt:206–211, 315–337` → `HeadphoneSessionManager.kt:112–132`）
   - 发送端重读全局当前设备，Host 校验设备/厂商后异步提交，Manager 执行时再次读取“当前活动会话”。若期间从 A 切换到 B（或 A 断开重连），A 的写命令会打到 B 上，事后 generation 校验无法撤销已发生的写入。
   - **修复原则**：命令从用户手势产生起必须携带 `hostInstanceId + logicalDeviceId + generationId`，在串行生命周期所有权内原子校验并捕获精确 Ready 会话；会话退役时取消排队操作，绝不重定向到新会话。
2. **P0 — 会话归属分裂与生命周期竞态**（`HeadphoneSessionManager.kt:81–102, 135–150, 168–193, 278–313`）
   - 连接不支持的设备 B 时，先改写 `desired` 并发布 `Failed(B)` 快照后直接返回，但未摘除旧活动会话 A，导致 UI 显示失败而底层仍接受 A 的命令；此外重复连接判断在锁外执行、断开后在锁外写 `Idle`、`reconnectJob` 与 `desired` 存在并发竞态。
   - **修复原则**：拒绝不支持候选设备必须在改动 `desired`/活动会话/重试任务/快照之前完成；生命周期状态转移统一串行化，且禁止持锁跨越阻塞式 open/close。
3. **P0 — GATT 跨 generation 延迟失败误杀**（`GattTransport.kt:279–315, 529–546`）
   - 读写操作使用捕获的旧 client/queue，但失败处理 `failActiveOperation` 读取的是**当前** generation，旧操作延迟报错可能拆毁已重连的新链路。同时 `AndroidBluetoothTransportFactory.kt:31–39` 允许 Sony AutoPlay 辅助端点回退污染无关 GATT 路由。
   - **修复原则**：将每次 I/O 失败绑定到发起时捕获的 generation（或每代独立 transport 实例），为字节队列设定有界容量与显式溢出失败，辅助端点解析严格限定到声明该路由的协议。
4. **P1 — MiLink 覆盖操作状态码 + 三处 HyperOS 4 契约失效**（详见第三节）。
5. **P1 — 跨进程图片 Provider 权限与回退隐患**（`AndroidManifest.xml:55–59`、`PodImagePrefs.kt`、`PodImageLoader.kt`）
   - `PodImageProvider` 导出后只校验文件名白名单、未校验调用方身份；`findOrLatest` 回退在绑定具体设备的路径中可能误读上一台设备的图片。

### 3. 资产处置矩阵（留 / 重构 / 删）

| 处置 | 资产 / 模块 | 依据与处理边界 |
| --- | --- | --- |
| **保留（真正高价值）** | 协议字节编解码与解析器（`OppoFrameStreamDecoder`、`OppoMessageCodec`、`OppoParsers`、Sony `TandemCodec`、`TandemStreamDecoder`、MDR v1/v2 解析器） | 经真机分片/粘包与硬件回读验证的纯 JVM 资产，直接复用。 |
| **保留（真正高价值）** | 脱敏真机 Fixture（25 个 hex + 13 份元数据）、协议 JVM 回归测试、硬件写入门禁与读回/恢复契约 | 项目最稀缺的正确性护城河；保持 `official-static` 与 `device-capture` 严格隔离。 |
| **保留（修旧包名后）** | 抓包工具链（`correlate.py`、`oppo_frames.py`、`sanitize.py`、`verify_fixture_privacy.py`） | 极有价值的取证工具；需先修复 `capture.ps1:70` 与 4 个 Sony implementation scenario 中残留的旧包名 `moe.chenxy.oppopods`，UI 自动点击脚本视为一次性辅助工具。 |
| **保留核心、重构外壳** | `SppTransport` / `GattTransport` / `AndroidLeAudioGroupResolver` | 保留 close-before-cancel、GATT 串行队列、CCCD/MTU 协商与 fake 测试；修复 generation 竞态、代理取消泄漏与无界队列。 |
| **保留核心、重构外壳** | `OppoSession` / `SonySession`、`HeadphoneSessionManager`、`MainUI` / `MainTabs` / `PopupActivity`、`MiLinkServiceHook` / `SettingsHeadsetHook` / `BluetoothUpstreamHeadsetHook`、`PodImagePrefs` / `ConfigManager` | 拆离纯协议状态机与生命周期壳；将 `:engine`（仅 5 个文件 492 行）并入 `:core`；消除多份平行状态副本与反射耦合；收紧 `PodImageProvider` 访问控制并将设备图查找改为精确匹配。 |
| **迁移后删除** | `app/src/test/.../pods/Packets.kt`（873 行）及测试专用 `OppoFrameStreamDecoder.kt` | 生产代码早已不用，但 `OppoPacketGoldenTest`、`DeviceCapture*Test` 等仍测着这份克隆代码，造成“假绿灯”；必须将测试向量迁至真实 `:protocol:oppo` 后删除。 |
| **替换后删除** | 全部 8 份源码文本匹配类 `*ArchitectureTest.kt`（含 `Phase5/6/7/11`、`BrandNeutralPresentation`、`HeadphoneSessionCoordinator`、`HyperOsRomContract`、`core/ArchitectureTest`） | 脆弱且会漏报真实 Bug（例如 `HyperOsRomContractArchitectureTest.kt:45` 仅按方法名匹配，直接放过了 HyperOS 4 失效的 `setAudioEffectState`）；改用编译依赖边界、行为契约测试与打包产物校验替代。 |
| **清理 / 归档** | `ACTION_GAME_MODE_IMPLEMENTATION_CHANGED`（空实现）、全局 OPPO `GameModeImplementation` UI 入口、`HeadphoneActionContract` 旧广播（随调用方迁移逐步退出）；`MULTI_BRAND_REFACTOR_PLAN.md` 与 `PHASE13_16_NEXT_STAGE_ROADMAP.md` | 停止作为活跃路线图；历史 Phase 0–16 文档保留固件/抓包证据并归档，日常仅维护一份精简的“当前设备支持与实测账本”。 |

---

## 三、HyperOS 4 实机 APK 逆向实证与“修小米 Bug”边界

### 1. 实机提取的 APK 样本基线（HyperOS `OS4.0.2.0.XMBCNXM`，Android 17 / API 37）

| 包名 / 产物 | 版本号 | SHA-256 |
| --- | --- | --- |
| `com.milink.service` | `18.2.1.0.2609031004` (`180020100`) | `1DD9F719C59DEFE5FFE5C57C7304327C3D42ADA6E5C0C0E41CA5401422C9462D` |
| `com.xiaomi.bluetooth` | `17` (`37`) | `F305DE0F5039D2802A3953A365D556B2185D91806B391731914A58FD8083D061` |
| `com.xiaomi.bluetooth` Qigsaw split `preloadedFeature` | `13` (`1`), `1.14@1`（与内置 `assets/qigsaw/preloadedFeature-master.zip` 字节完全一致） | `AB50559C1BC703BEE9A94EE26596ABAC91260D8731734DFE434E15B4245A5009` |
| `com.android.bluetooth` | `17` (`37`) | `5C65E7B75A487432C9641BE863A00D43437AD5ED43F4F58D3CF68AD24CC9EDAE` |
| `com.android.settings` | `17` (`37`) | `9917EC54F6FC6D09C06B693F34F3AD261EB9D6DA9E31AED79EE21F1D247AA4C9` |
| `com.android.systemui` | `17.03.260226.r` (`202602260`) | `20AA75A52BF1721BD0DCC2CEB7AAD58912EC4E27B221AE24E0E098A6C45633B1` |

### 2. 当前 HyperOS 4 APK 已确认的 Hook 契约不兼容与我方错误

> 说明：由于本地未保留 HyperOS 3 原始反编译目录，以下区分“与仓库已记录的 HyperOS 3 基线明确的变更”和“在当前 `OS4.0.2.0.XMBCNXM` APK 上已证实的不兼容（具体引入版本不做推断）”。

| 位置 | 我方当前代码假设 | 当前 HyperOS 4 APK 反编译实证 | 实际后果 |
| --- | --- | --- | --- |
| **空间音频写入**（确认的 OS3→OS4 破坏性变更） | `ProfileContext.setAudioEffectState(String, int)`（见 `HYPEROS3_ROM_API_ANALYSIS.md`） | `ProfileContext.java:814` 为 **`setAudioEffectState(BluetoothDevice, String, int)`**（`String` 为 productId）；`VolumeController.java:490–524` 通用路径写 `0/1`，特定小米 `deviceId` 分支新增 `2`（头追） | `HyperOsHookCompatibility` 判定契约缺失，**禁用整个空间音频 Hook 组（连有效 getter 一起禁用）** |
| **HeadsetInfo 构造器**（当前 APK 已确认不兼容，引入版本未定） | 10 参数构造器（`MiLinkServiceHook.kt:202–225`） | `HeadsetInfo.java:61,75` 与 `DiscoveryImpl.java:273` 为 **11 参数**（包含 `findRingState`） | 构造器匹配失败，在 `MiLinkServiceHook.kt:225` 记录告警并跳过构造后 backing-field 投影 |
| **HeadSetsDetail 铃声可见性**（当前 APK 已确认不兼容，引入版本未定） | `setRingVisible(boolean)`（`MiLinkServiceHook.kt:299–305`） | `HeadSetsDetail.java:1085–1120` 为 **`setMiRingVisible(boolean)`**，无 `setRingVisible` | `HookContext` 抛异常被外层 `runCatching` 吞掉，**同一代码块后续空间音频和卡片状态更新全部跳过** |
| **操作状态码误覆盖（我方语义 Bug）** | `MiLinkServiceHook.kt:179,398–410,582–587` 用最小电量百分比覆写 `getHeadsetPropertyBlock()` 返回值 | `AncBatteryController.java:1241–1292` / `ProfileImpl.java:2911–2956` 返回操作码：**`100` 成功 / `201` 失败 / `202` 超时 / `206` 目标不匹配** | 原方法可能阻塞 5s 后被覆盖成错误状态码（例如 37% 电量返回状态码 `37`） |
| **蓝牙 Binder 混淆别名** | 依赖短别名 `B` / `O0` / `z1` / `m0` | `BluetoothHeadsetService$HeadsetBinder` 保留完整语义方法 `checkIsMiTWS(String)`、`getDeviceInfo(String)`、`isSupportAudioSwitch(String)`；`O0` 在服务与合成方法上**已有歧义** | 不应依赖单字母/双字母混淆别名做匹配 |

> 保留未变的核心契约：`ProfileContext.getAudioSpatialEffectState(BluetoothDevice)`、`ProfileContext.switchToHeadsetActivity(BluetoothDevice)`、`MiuiBluetoothNotification.handleShowConnectedToast(6 args)`、`MiuiBluetoothNotificationApi.addConnectManager/showNewConnectedToast`、Settings Proxy 单参数 `getDeviceInfo(String)` / `isSupportAudioSwitch(String)`、SystemUI `DeviceNotificationListenerImpl.setStatus` 接收 `strong_toast_action` + `island_param`；且 `preloadedFeature` split 保留了 `com.xiaomi.bluetooth.peripheral.R`（并未整体剥离 `R`）。

### 3. 小米互联中心（MiLink）& 蓝牙系统痛点：去伪存真与修复边界

| 痛点 / 现象 | HyperOS 4 字节码实证结论 | 性质判定 | 建议处置边界 |
| --- | --- | --- | --- |
| **跨设备电量回调污染** | `MxBluetoothService` 广播带设备数组、`MxBluetoothManager` 分发给所有回调，而 `AncBatteryController.batteryChange` (`1095–1124`) **写入当前 `ancBatteryModel` 前确实未校验设备地址**（与同文件 `169`/`1179` 处的地址校验不一致） | **条件性代码缺陷（跨设备实际投递与双设备切换触发频率尚未实机证实）** | 先确保我方受管投影严格按精确设备隔离；仅在真机复现跨设备投递后，针对明确可识别的受管设备加精准回调过滤 |
| **`127` 未知电量变 `100%`** | `EarphoneSupervisorKt:38–85` 对非 `255` 值去 bit 7 后执行 `i10 > 100 ? 100 : -1`，确实会把 `127` 钳制成 `100`；但 `OpenProtocolHandler:79–95` 对第三方协议显式将 `127` 映射为 `-1`，我方 `HyperOsHeadphoneAdapter` 已对缺失槽发 `255` | **特定路径编码边界**（未证全局端到端传播） | 在我方适配器内规范化已知哨兵值，保留真实 `100%` 与盒缺失态，**禁止全局改写小米内部函数** |
| **音量滑块失步 / 换算 Bug** | `VolumeBytecode.java:27–48` 确认使用**浮点换算**（证伪整数除法 Bug）；`HeadSetsDetail:599–604` 仅在实时读取返回 `-1` 时回退缓存 `headsetVolume`；`VolumeController` 在通话流 `0` 与媒体流 `3` 间切换可能产生短暂陈旧 | **持续失步未证实（存在实时读取 `-1` 时的瞬态回退与流切换语义边界）** | 优先沿用原生 `AudioManager` 路径，补实机通话/媒体切换与硬件按键回归，暂不做全局音量接管 |
| **单活跃设备卡片 & 切换瞬态旧值** | `DiscoveryImpl:62,263–276,651–674` 结构上只为 1 台 `activeHeadset` 组装详卡，且 `onRealActiveDeviceChanged` 先发发现/丢失快照再触发 ANC/电量刷新 | **ROM 当前设计限制** | 在我方状态投影与卡片刷新时处理瞬态重刷，不强行魔改 MiLink 多详卡引擎 |
| **原生超级岛丢弃 / `target=null`** | `NotificationBytecode.java:4091–4114,4537–4540` 证实缺每设备 `ConnectManager` 会直接返回（JADX Java 反编译把空判断反转了，以字节码为准）；多处岛 payload 显式设 `target=null`（下游 SystemUI 点击兜底待实机验证） | **宿主状态机约束 + 待验证行为** | 保留我方 `addConnectManager` 队列补齐，不全局绕过系统检查；点击行为经实机复现后再定 |
| **属性事件码 `4` vs `7`** | `DiscoveryImpl:613–642` 定义 `4`=通用属性、`6`=音量、`7`=电量、`8`=模式、`9`=音效、`10`=响铃，但原生查询自身也发 `4` | **未构成已知 Bug** | 实机验证后再决定是否细化事件码 |
| **C++ CodecInjector / Dolby HAL / 伪造头追 `2`** | `VolumeController:490–524` 仅对特定 `deviceId` 映射表开放模式 `2`；未发现通用音频栈安全接入口 | **高维护成本 / 偏离多品牌核心边界** | **明确排除**（不纳入核心规划） |

**“修小米 Bug”铁律**：不单独建“通用 ROM 补丁框架”。每一项兼容性修复必须同时具备：ROM 版本范围、精确符号与实证语义、严格作用对象（受管设备）、失败自动回退与负向测试；对外宣称修复某个用户可见 ROM Bug 时，必须附复现路径与修复前后实机证据。

---

## 四、开源竞品架构学习与取舍

> **来源与范围说明**：本节竞品信息为 Gemini Neon 于 2026-12-26 通过 GitHub API 抽检各仓库公开 `README`、架构文档与部分核心源码文件所得的外部输入快照，GPT 6.3 Astra 未对竞品仓库执行独立本地签出、编译或全量审计；此处仅用于架构借鉴与边界取舍。

| 竞品（外部输入快照） | 明确值得吸收的思路 | 按剃刀原则明确舍弃 / 暂缓的部分 |
| --- | --- | --- |
| **`silverpoetry/HyperEars`**（多品牌 HyperOS/MiLink 集成项目） | 1. **一协议家族一适配器 + 轻量型号配置**（不再把型号差异写进全局框架）；<br>2. **开放式命名空间特性与控制契约**（新功能不反复改写中心 `HeadphoneState` 与巨型 IPC）；<br>3. **`MiLinkCardAdapter` 视图生命周期托管**（`WeakHashMap` + `attach/detach` + 归属变更时 `unbind` 还原视图）；<br>4. **小米/Apple 原生设备归属优先退让**；<br>5. **清晰的诊断状态呈现**（设备侧 / MiLink 侧 / 控制权）。 | 1. **不照搬强制三层继承 + 自动 `Replace` 机制**（两到三个品牌阶段保持每协议族清晰适配 + 握手后解析型号即可）；<br>2. **暂缓 Qigsaw 弹窗插件深度注入与厂商 App 进程监控**（先稳定核心链路与已连接弹窗，对官方 App 冲突先以有界退避 + 手动重试兜底）；<br>3. **不照搬其放弃 EQ/Sony GATT/官方高清图的自我设限**（这些恰是我们的差异化优势）。 |
| **`YeFeng233/HyperPods-X`**（AirPods 专精 HyperOS 集成项目） | 1. 强约束的跨进程 Wire 契约思想；<br>2. 对 Android 17 / HyperOS 4 宿主进程的适配参考。 | 1. **暂不立即重写为 Binder Host Hub**（当前唯一实证的冻结丢广播记录发生在 instrumentation 中；在 4 个注入系统作用域里引入 Binder 服务发现、UID 鉴权、死亡重连与背压复杂度远高于修复 V3 广播恢复语义；**仅当真实前台可靠性测试证明广播失效时再切换 Binder**）；<br>2. **明确排除 C++ Native `CodecInjector` 与 Dolby HAL 注入**。 |
| **`Nshpiter/HuaweiPods`** & **`1812z/OppoPods`**（单品牌 HyperOS 集成项目） | 作为后续新增华为协议族、补齐 OPPO 手势/查找等**协议参考**与卡片交互参考。 | 彻底摒弃单品牌巨型 Controller 堆叠与全局硬编码写法。 |
| **`IgnotusJee/OpenBuds`**（你的历史仓库，分支 `feat/milink-sony-card`） | 提炼其已验证的 `AudioManager` 0–100% 音量对齐记录与多设备归属思考后可归档。 | 不合并其早期重复的 Sony 控制代码。 |

---

## 五、目标架构与关键技术裁决（双强共识）

经 Gemini Neon 与 GPT 6.3 Astra 交叉辩论并按奥卡姆剃刀收敛，确立以下 5 项核心架构裁决：

1. **模块收缩（6 模块 → 4 模块，择机一步到位）**：
   - **`:core`**（纯 JVM）：合并现有 `:core` + `:engine`（仅 5 个文件 492 行）+ 传输抽象契约；不依赖任何 Android/Xposed。
   - **`:protocol`**（纯 JVM，或仅在需要编译器硬隔离厂商家族时保留 `:protocol:oppo`/`:protocol:sony`）：存放各品牌纯协议编解码、解析器、握手/状态机与脱敏 fixture。
   - **`:transport:android`**：仅依赖 `:core`，负责 SPP / GATT / LE Audio 路由解析，零厂商分支。
   - **`:app`**：组合根、IPC、HyperOS Hook 适配层与精简 UI。
   - *不额外新建 `:integration` 模块，不在当前阶段为了美观做全库 `moe.chenxy` 包名大重命名（在触及模块边界时顺手收口）*。
2. **设备归属按 ID 隔离，默认维持单活动控制会话**：
   - 立即将候选设备、端点别名、LE Audio 成员与所有权按 `logicalDeviceId`（精确身份）隔离，确保未受管/原生设备交还 ROM、第二台设备 profile 事件不窃取焦点。
   - 默认维持 **1 条活跃控制会话**（符合 MiLink `DiscoveryImpl` 单详卡现实，避免过早引入多会话并发队列、多通知生命周期与多端仲裁复杂度）；仅当有明确的“双耳机同时独立控制/遥测”刚需时再扩展多会话。
3. **IPC 保持轻量 V3 显式广播，但彻底重构恢复语义**：
   - 保留已验证的发送方身份校验（`setShareIdentityEnabled(true)`）、新鲜度与防重放，**将广播发布与 Coordinator 副作用彻底解耦**。
   - 改为**“请求/重同步驱动”**：在注册、页面 resume、视图 attach、宿主 `hostInstanceId` 变更和超时时主动请求快照；首次连接前也明确返回 `Idle`；用 `hostInstanceId + generationId + monotonicRevision` 严格定序并使陈旧控件失效；命令结果独立短时可查，未知结果通过 readback 对账而非自动重放写操作；移除 `MainUI.kt:358–378` 每 30 秒下发硬件 `RefreshAll`（及配合 75 秒响应超时阈值）的伪保活机制。
   - 逐步清空 `HeadphoneActionContract` 残留广播。
4. **真正干净的多品牌抽象（一协议家族一适配器 + 开放特性记录）**：
   - 保留极简、强类型的共通核心词汇（电量拓扑、降噪模式、佩戴、均衡器曲线、低延迟等），**剥离所有品牌特化策略字段**（如把 OPPO `GameModeImplementation`、Sony `CLEAR_BASS` 特化枚举移回各自驱动/类型化标签）。
   - 用统一、带稳定 `FeatureId` + 证据等级 + 约束 + `confirmed/pending/stale` 的类型化特性记录承载状态；厂商扩展使用带命名空间的 ID + 版本 + 有界载荷，未知状态自动跳过、未知写入 fail-closed。
   - **验收试金石**：引入一个最小测试厂商 Provider（复用现有通用控件 + 1 个未知扩展特性），证明除组合根注册外**零改动**核心状态机、IPC 与共享 UI。
5. **会话与 Hook 瘦身**：
   - 拆解 `SonySession`（1,622 行）与 `OppoSession`（1,078 行）：将纯包构造/状态归约抽离为无锁纯函数，同一物理链路串行化 GET/SET/readback（含 refresh），保留 OPPO 读回确认与 Sony Tandem ACK 语义差异，不强造“通用线级事务 DSL”。
   - Hook 层拆离“状态投影”与“视图/反射适配”，所有可选方法独立解析、精确校验构造器与参数签名、视图刷新严格绑定当前 MAC/generation 并在 detach/reassign 时还原。

---

## 六、建议的分阶段推进计划（待你拍板）

严格按奥卡姆剃刀收敛为 **3 个清晰、可独立验收的阶段**（每阶段由 GPT 6.2 Sol 执行、GPT 6.3 Astra 终审）：

| 阶段 | 目标与核心交付 | 验收标准（Gate） |
| --- | --- | --- |
| **Phase 1：止血与 HyperOS 4 兼容修复** | 1. 修复 P0 命令跨设备误写（绑定 `hostInstanceId + logicalDeviceId + generationId`）、P0 `HeadphoneSessionManager` 归属分裂与生命周期竞态、P0 `GattTransport` 延迟失败跨 generation 竞态与队列有界化；<br>2. 修复 P1 `MiLinkServiceHook` 状态码被电量覆盖的 Bug，并修复 3 处 HyperOS 4 破坏性 Hook 契约（`setAudioEffectState` 3 参、`HeadsetInfo` 11 参、`setMiRingVisible`）与卡片 detach/rebind 还原；<br>3. 修复 `PodImageProvider` 权限边界与 `PodImageLoader` 精确查图；<br>4. 更新抓包工具 5 处旧包名引用。 | 补齐跨设备误写、重叠连接/断开、GATT 重连旧 I/O 失败单测；全量 JVM 单测与 `:app:assembleDebug` 通过；HyperOS 4 真机实测 4 个作用域 `ACTIVE`、MiLink/Settings/岛正常工作且无原生耳机误劫持。 |
| **Phase 2：架构瘦身与真正多品牌抽象** | 1. 合并 `:engine` 入 `:core`，消除 `DefaultDriverCatalog` 重复匹配与 Sony 辅助路由越界；<br>2. 重构 `OppoSession` / `SonySession` 拆出纯包逻辑与单链串行调度，诊断日志脱离 RX/TX 关键路径；<br>3. 落地开放式类型化特性记录与精简 V3 快照恢复语义（解耦发布与副作用、解决 host rollover、移除每 30 秒硬件刷新保活、退役 `HeadphoneActionContract`）；<br>4. 瘦身 `MainUI` / `MainTabs` / `PopupActivity` / `HeadphoneSessionCoordinator` 为单一不可变投影 + 本地草稿；<br>5. 编写一个最小第 3 厂商测试 Provider 验证“零核心修改扩展”。 | 第 3 测试厂商接入不改核心/IPC/共享 UI；关键大文件复杂度大幅下降；前台切后台/作用域重启恢复快照真机验证通过。 |
| **Phase 3：清理历史包袱与真机全矩阵收口** | 1. 将依赖旧 `Packets.kt` 的黄金测试全部迁移到生产 `:protocol:oppo`，删除 `Packets.kt` 与重复解码器；<br>2. 删除 8 份脆弱源码文本匹配 `*ArchitectureTest.kt`，保留编译边界与行为契约测试；<br>3. 归档旧 Phase 0–16 路线图，收敛 `docs/README.md` 为单一设备支持与实测账本；<br>4. 按 `AGENTS.md` 执行完整 OPPO + Sony + 小米原生/普通蓝牙设备真机矩阵验收，评估首个公开发布（或按需开启可选增强项，如官方 App 退避 / 新品牌接入）。 | 零克隆测试、零空实现广播、全量测试与 Release 构建通过、真机回归全绿。 |

---

### 待你拍板的 2 个边界确认（如无异议将按默认方案执行）
1. **暂缓项确认**：默认按双强共识**暂缓**“Binder Host Hub 重写”、“Qigsaw 原生弹窗插件深度注入”与“官方 App 进程退避监控”，优先完成上述 Phase 1–3；你是否同意该顺序，还是希望将其中某项提前？
2. **历史仓库 `OpenBuds`**：在保留其 `AudioManager` 音量映射参考后，是否保持不动或由你自行归档？
