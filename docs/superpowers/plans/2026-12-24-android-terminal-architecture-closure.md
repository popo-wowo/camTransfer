# Android 终态架构与实现闭环实施方案

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 Android 真实工程中完成一套单 Runtime、证据驱动、可取消、可恢复、可诊断的终态连接与媒体实现，先达到代码层终态基线，再以同一 APK 完成真实相机闭环验收。

**Architecture:** UI 只提交用户意图，`CameraRuntimeService` 是唯一生产 Runtime owner，`DefaultCameraSessionRuntime` 是唯一状态写入者。连接由 `CameraConnectionOrchestrator` 驱动 `Facts → Registry → Resolver → session-local Plan → FujifilmProtocolEngine`，BLE、Wi‑Fi、PTP、Catalog、Gallery、Download 各自拥有阶段边界、资源所有权、取消和证据。未知能力保持 UNKNOWN 或 EXPERIMENTAL，只有同一设备会话中的响应和能力事实可以修订当前计划。

**Tech Stack:** Kotlin、Coroutines、Jetpack Compose、LifecycleService、Room、Android Bluetooth GATT、ConnectivityManager `Network`、PTP/IP、MediaStore、SAF、JUnit、Gradle Debug 构建、ADB 真机取证。

---

## 0. 当前基线、工作区和完成定义

### 0.1 真实工作区

- Android 工作树：`/Users/g01d-01-1224/Documents/camtransfer-android-runtime`
- 分支：`codex/android-runtime-hardening`
- 当前最新修复：`58b29da4 fix(android): keep unreadable probe evidence unknown`
- iOS 工作树：`/Users/g01d-01-1224/Documents/camtransfer`，不得在其中实现 Android 代码
- Android Gradle 根目录：`/Users/g01d-01-1224/Documents/camtransfer-android-runtime`
- 生产源码：`app/src/main/java/com/camtransfer`
- 单元测试：`app/src/test/java/com/camtransfer`

### 0.2 已知真实问题及其处理方式

本方案把最近暴露的 BLE 回归定义为强制回归门禁，而不是一次性补丁。

- `85b9163e` 在真实 X‑T5 GATT 中是写入特征，不能假定可读。
- Fujirama 已确认的行为是可选 token/flags 特征找不到时记录并继续，不能把一次探测失败提升为整个配对失败。
- `bit4` 是运行时候选输入，不能等同型号、RED、modern 或完整能力族。
- 唯一已发现的现代或 legacy 配对服务可以作为配对服务选择事实。两种配对服务同时出现时必须保持 UNKNOWN 并停止写入，不能猜。
- `compatibilityFamily` 是事实模型的一部分，不能作为唯一 GATT 服务已经证明时的硬门槛。
- 未读到 probe 时 `protocolProbeCharacteristic` 和 `protocolProbeValue` 必须为空，诊断不得伪造“已探测”。

### 0.3 终态的三层定义

只有以下三层全部分别通过，才能写“终态实现”。

1. **代码层终态基线**
   - 单一 Runtime owner、单一 command lane、单一 Catalog owner、单一 Download owner。
   - 生产连接路径没有旧 Coordinator、旧 ViewModel、旧 Transfer Service、旧 KeepAlive Service 旁路。
   - 所有已知确定性错误都有回归测试。
   - 动态适配只依据实际广播、GATT、响应、Network、PTP 和文件证据。
2. **本地验证层**
   - `testDebugUnitTest` 非零执行数，失败、错误为零，跳过项有解释。
   - `assembleDebug` 成功，APK 摘要已记录。
   - lint 的 error 为零。warning 单列，不冒充功能通过。
3. **设备验收层**
   - 同一最终 APK 在真实手机和相机上分阶段证明 BLE、Wi‑Fi/IPv4、PTP transport、PTP session、Catalog、GalleryReady、下载提交和恢复。
   - 设备、固件、Android API、OEM、卡槽和文件条件明确记录。
   - 无设备证据时不得宣称全机型稳定、Fujirama 等价或发布终态。

---

## 1. 事实依据和设计约束

### 1.1 事实优先级

| 优先级 | 事实来源 | 可决定内容 | 不可推导内容 |
|---|---|---|---|
| E0 | 当前 Android 源码、测试、真实 Android 日志 | Android 生命周期、权限、回调、当前已实现接口和资源所有权 | 未运行路径的稳定性 |
| E1 | XApp 可见代码、DEX、官方 Android 行为 | 广播、GATT、官方连接阶段、能力查询和 Gallery 行为 | 所有固件都相同、未见分支不存在 |
| E1 | Fujirama AOT/Dart/桥接证据 | probe 顺序、bit4 候选、fresh reconnect、局部 fallback、恢复机制候选 | bit4 完整语义、固定次数、固定间隔、所有机型参数 |
| E2 | 当前相机真机日志和协议响应 | 具体设备/固件的事实、响应长度、状态、Network 和文件结果 | 其他机型自动兼容 |
| E3 | iOS 终态实现 | 跨平台责任边界、用户可见阶段、恢复与提交的查漏 | Android BLE、权限、后台、Network 或 PTP 参数 |

### 1.2 不允许的实现方式

- 不按型号名、产品名、单个固件或单台相机选择完整协议流程。
- 不把 `bit4`、RED 广播、GATT 服务、型号名称拼成未经证明的能力结论。
- 不把“回调成功”“命令返回成功”“文件存在”直接当成 GalleryReady 或 DownloadSucceeded。
- 不使用默认 Network、任意第一个 Network、全局 socket 或旧 generation 的回调。
- 不在同一生产路径并行维护新旧 Runtime。
- 不为了通过测试伪造 probe 值、payload、PTP opcode、窗口或续传语义。
- 不在未有协议和设备证据时开放远程拍摄、实时监看、远端筛选、切卡、SAF 生产导入或 Darkroom。

---

## 2. 终态架构和模块边界

### 2.1 生产架构

```mermaid
flowchart TB
  UI[Compose UI] --> VM[CameraRuntimeViewModel]
  VM --> Client[CameraRuntimeClient]
  Client --> Service[CameraRuntimeService]
  Service --> Runtime[DefaultCameraSessionRuntime]
  Runtime --> Reducer[CameraRuntimeReducer]
  Runtime --> Mutation[SessionMutationCoordinator]
  Mutation --> Orchestrator[CameraConnectionOrchestrator]
  Orchestrator --> Resolver[Facts / Registry / Resolver / Plan]
  Orchestrator --> Engine[FujifilmProtocolEngine]
  Engine --> BLE[BLE Scanner + GATT Handshake]
  Engine --> WiFi[WifiConnector + target Network]
  Engine --> PTP[PtpConnection + PtpCommands]
  Runtime --> Catalog[CameraCatalogRuntime]
  Runtime --> Gallery[CameraGallerySession]
  Runtime --> Download[CameraDownloadRuntime]
  Catalog --> MediaLane[CameraMediaScheduler / command lane]
  Gallery --> MediaLane
  Download --> MediaLane
  Download --> Journal[RoomRuntimeJournal]
  Download --> Sink[MediaStore or SAF sink]
  Engine --> Telemetry[DiagnosticLog / Runtime telemetry]
```

### 2.2 所有权表

| 模块 | 生产文件 | 唯一责任 | 禁止承担 |
|---|---|---|---|
| UI | `ui/ConnectScreen.kt`, `ui/BrowseScreen.kt`, `MainActivity.kt` | 展示不可变 presentation，提交意图，处理导航 effect | 直接读 GATT、直接创建 Runtime、自己重试连接 |
| ViewModel | `viewmodel/CameraRuntimeViewModel.kt`, `viewmodel/BrowseViewModel.kt` | UI 状态投影和 intent gateway | 保存物理连接状态、直接控制 PTP、维护第二目录 |
| Service | `runtime/service/CameraRuntimeService.kt` | 唯一 Runtime 装配、FGS、锁、异步销毁 | 调度业务命令、直接操作 GATT/PTP |
| Runtime | `runtime/DefaultCameraSessionRuntime.kt` | 命令串行化、状态 reducer、会话生命周期、恢复准入 | 解析具体 BLE payload、直接拼 PTP packet |
| 连接编排 | `runtime/connection/CameraConnectionOrchestrator.kt` | 阶段顺序、attempt fence、Plan 修订、资源交付 | UI 文案、全局重试注册表 |
| 协议引擎 | `runtime/connection/FujifilmProtocolEngine.kt` | BLE/Wi‑Fi/PTP 原语编排，报告阶段证据 | 写全局状态、跳过阶段、猜未知协议 |
| BLE | `ble/*`, `service/pairing/*` | 扫描、GATT、配对、通知、probe、fresh reconnect | Wi‑Fi 加入、PTP、Gallery |
| Wi‑Fi | `wifi/WifiConnector.kt` | 精确 Network 请求、目标校验、IPv4、socket 路由 | PTP 事务、全局默认路由 |
| PTP | `protocol/PtpConnection.kt`, `protocol/PtpCommands.kt` | transport、session、事务、响应边界 | Catalog 安装、下载完成判定 |
| Catalog | `catalog/CameraCatalogRuntime.kt` | 完整目录查询、校验、安装、撤销 | 直接下载、隐式首读 |
| Gallery | `gallery/*`, `service/gallery/*` | 当前 catalog/session 的缩略图、预览、选择 | 修改目录事实、创建旁路连接 |
| Download | `download/CameraDownloadRuntime.kt`, sinks | batch/item、接收、校验、提交、读回、恢复 | 重配对、隐式清理其他任务 |
| 持久化 | `persistence/*` | Room journal、幂等、恢复证据 | 推断未写入的成功状态 |
| 日志 | `service/DiagnosticLog.kt`, telemetry | 脱敏、session/generation/query/batch 关联 | 参与运行时决策 |

### 2.3 终态接口清单

```kotlin
interface CameraSessionRuntime {
    val snapshot: StateFlow<CameraRuntimeSnapshot>
    suspend fun send(command: CameraRuntimeCommandEnvelope): CameraRuntimeCommandResult
    suspend fun setAppForeground(isForeground: Boolean)
    fun requestConnectionCancellation()
}

interface CameraConnectionEngine {
    suspend fun discover(attempt: FujifilmConnectionAttempt): DiscoveredEndpoint
    suspend fun resolveIdentity(endpoint: DiscoveredEndpoint, attempt: FujifilmConnectionAttempt): ResolvedCamera
    suspend fun reconnectOrPair(camera: ResolvedCamera, attempt: FujifilmConnectionAttempt): BleSession
    suspend fun authorizeTransfer(ble: BleSession, attempt: FujifilmConnectionAttempt): TransferAuthorization
    suspend fun activateWirelessGallery(auth: TransferAuthorization, attempt: FujifilmConnectionAttempt): CameraAccessPoint
    suspend fun joinCameraWifi(ap: CameraAccessPoint, attempt: FujifilmConnectionAttempt): WifiBoundCamera
    suspend fun openCameraSession(wifi: WifiBoundCamera, attempt: FujifilmConnectionAttempt): CameraSessionOpen
}

interface DownloadSink {
    val sinkType: DownloadSinkType
    suspend fun acquire(intent: DownloadSinkIntent): DownloadAllocation
    suspend fun resumeLocal(
        intent: DownloadSinkIntent,
        stagingDescriptor: String,
        providerUri: String?,
    ): DownloadAllocation?
    suspend fun cleanupVerified(
        intent: DownloadSinkIntent,
        stagingDescriptor: String?,
    )
    suspend fun reconcile(
        intent: DownloadSinkIntent,
        persistedPhase: DownloadCommitJournalPhase,
        stagingDescriptor: String?,
        finalUri: String?,
    ): DownloadReconciliation
    suspend fun discard(
        intent: DownloadSinkIntent,
        stagingDescriptor: String?,
        providerUri: String?,
    )
}
```

接口实现必须保持当前代码中已有的具体类型和 session fence。新增接口前先证明现有接口不能表达需求，避免为未开放功能制造空壳。

---

## 3. 状态机和阶段证据

### 3.1 用户可见状态

```text
IDLE
  → SCANNING
  → CONNECTING_BLE
  → WAITING_CAMERA_CONFIRMATION
  → PAIRED
  → CONNECTING_WIFI
  → CONNECTING_PTP
  → TRANSPORT_READY
  → CATALOG_LOADING
  → CONNECTED / GalleryReady
  → DOWNLOADING
  → ERROR / RECOVERING
```

`PAIRED` 只表示本地记录已保存。它不表示当前 BLE、Wi‑Fi、PTP 或 GalleryReady 已成立。

### 3.2 连接 barrier

```text
DISCOVERING
→ IDENTITY_RESOLVED
→ PAIRED_OR_RECONNECTED
→ TRANSFER_AUTHORIZED
→ CAMERA_ACCESS_POINT_READY
→ WIFI_BOUND
→ PTP_TRANSPORT_CONNECTED
→ PTP_INIT_ACKNOWLEDGED
→ PTP_SESSION_OPENED
→ FUNCTION_NEGOTIATED
→ GALLERY_SESSION_PREPARED
→ PREPARED_CAMERA_SESSION
```

每个 barrier 必须具有：

- sessionID 和 generation
- 当前 Plan revision
- 成功证据或明确失败类型
- 资源 owner 和释放动作
- 可取消等待
- 迟到回调拒绝规则

### 3.3 Gallery 和下载的独立终点

- `CatalogResolved` 不等于 `CatalogInstalled`。
- `CatalogInstalled` 不等于 `GalleryReady`。
- `GalleryReady` 不等于缩略图全部可见。
- `DownloadTransferVerified` 不等于 `MediaStorePublished`。
- `MediaStorePublished` 不等于 `MediaStoreReadbackVerified`。
- 只有逐项 `DownloadItemCompleted` 且批次全部完成，才是 `DownloadSucceeded`。

---

## 4. 动态适配终态规则

### 4.1 事实模型

`CameraVendorBleGattFacts` 和 `CameraCompatibilityFacts` 必须区分以下字段：

- `advertisedServices`
- `discoveredServices`
- `discoveredCharacteristics`
- `modelName`
- `firmwareVersion`
- `protocolProbeValues`
- `protocolSelection = LEGACY | MODERN | UNKNOWN`
- `compatibilityFamily = LEGACY | RED | X_HALF | null`
- `pairingAuthorization = SATISFIED | REQUIRED | null`
- `successfulInit`
- `operationTransport`
- `functionEvidence`

未读到值时保持 null/UNKNOWN。不可用的探测字段不进入能力事实。

### 4.2 BLE 选择规则

1. 解析厂商广播键、类型和长度。
2. 建立 GATT 连接并枚举全部服务和特征。
3. 读取 metadata，失败只记录失败类型，不用型号名推断协议。
4. 对 Fujirama 已确认的 probe 特征逐个尝试读取，逐项记录成功、失败、长度和原始值摘要。
5. 若 `85b9163e` 可读，bit4 只作为协议候选输入。
6. 若 probe 不可读且只有现代配对服务，允许选择现代配对服务。
7. 若 probe 不可读且只有 legacy 配对服务，允许选择 legacy 配对服务。
8. 若两种配对服务同时存在，保持 UNKNOWN，停止写入并报告歧义。
9. token/flags 特征缺失时遵循 Fujirama 行为继续 identifier 或 secure flow，前提是目标特征和权限满足。
10. 必要通知订阅失败阻断需要该通知的 flow。可选通知失败记录后继续。
11. 加密失败只允许一次有界 fresh reconnect，必须保持设备身份、session fence 和失败分类。
12. GATT 迟到回调必须匹配当前 GATT、UUID、descriptor 和 operation token。

### 4.3 Registry/Resolver 规则

- GATT service/characteristic 能力规则可选择 activation strategy。
- `family` 作为额外事实时不得阻断唯一 GATT 能力规则。
- 规则必须声明 `supportStatus` 和 `provenance`。
- 当前五条生产规则继续标记 `EXPERIMENTAL`，直到设备证据升级。
- 高优先级规则冲突时停止并报告 `AMBIGUOUS_HIGHEST_PRIORITY`。
- Resolver 不直接发 wire mutation。
- Plan 修订只能发生在指定 checkpoint，不得跨 session 污染 Registry。

### 4.4 不做的动态适配

- 不用型号、固件、名称选择完整 BLE/Wi‑Fi/PTP 流程。
- 不把 Fujirama 的固定次数、固定间隔、窗口大小、D235、前缀恢复直接写成默认生产参数。
- 不把未知能力改写为默认支持。
- 不在 Gallery 首屏前置所有可选能力查询。

---

## 5. 按阶段实施的执行任务

每个任务都必须先补失败测试，再实现，再跑定向测试，最后提交。任何任务不得同时改变两个 owner 的职责。

### Task 1：冻结基线并生成 owner 图

**Files:**
- Inspect: `runtime/service/CameraRuntimeService.kt`
- Inspect: `runtime/DefaultCameraSessionRuntime.kt`
- Inspect: `runtime/CameraRuntimeReducer.kt`
- Test: `runtime/CameraRuntimeOwnerGraphTest.kt`
- Create: `docs/verification/2026-12-24-android-terminal-owner-audit.md`

- [ ] 记录当前分支 SHA、dirty 状态、APK、测试数量和真实路径。
- [ ] 执行生产引用审计。

```bash
git status --short --branch
rg -n 'DefaultCameraSessionRuntime\\(|CameraRuntimeService\\(|CameraPairingService\\(|BrowseViewModel|TransferService|KeepAlive' app/src/main/java app/src/main/AndroidManifest.xml
./gradlew testDebugUnitTest --no-daemon
```

- [ ] 对每个连接、Catalog、Gallery、Download 入口标记 owner、调用者和是否生产可达。
- [ ] 若发现旧入口生产可达，先写失败测试阻止它，再删除或改为仅测试替身。
- [ ] 输出 owner 图和旧入口清单，不能以“类存在”判断旧流程仍在运行。

**Exit:** 只有 `CameraRuntimeService` 创建生产 Runtime，所有物理连接操作都经 Runtime 命令或引擎接口。

### Task 2：BLE 事实和协议选择回归

**Files:**
- Modify: `ble/CameraVendorBleProfile.kt`
- Modify: `ble/CameraVendorBleHandshake.kt`
- Modify: `ble/CameraVendorBleScanner.kt`
- Modify: `ble/CameraVendorBleNotificationSubscriptionPolicy.kt`
- Test: `ble/CameraVendorBleHandshakeCoordinatorTest.kt`
- Test: `ble/CameraVendorBleNotificationSubscriptionPolicyTest.kt`
- Test: `ble/CameraVendorBlePairingPolicyTest.kt`
- Create: `ble/CameraVendorBleProtocolSelectionTest.kt`

- [ ] 添加以下失败测试场景。
  - `85b9163e` 不可读、唯一现代 service，选择现代 pairing service。
  - `85b9163e` 不可读、唯一 legacy service，选择 legacy pairing service。
  - 两种 pairing service 同时出现，结果 UNKNOWN 且 wire mutation 次数为零。
  - token/flags 不存在但 identifier 存在，继续 identifier flow。
  - secure status notification 是 required，AP/transfer optional 失败不阻断配对。
  - stale GATT callback 不完成当前 operation。
  - probe 未读到时 `protocolProbeCharacteristic == null`、`protocolProbeValue == null`。
- [ ] 实现最小事实模型和选择函数。
- [ ] 日志记录 probe read result、value length、selection source、fallback reason，不记录凭据和原始密钥。
- [ ] 运行定向测试。

```bash
./gradlew testDebugUnitTest --no-daemon \
  --tests '*CameraVendorBleHandshakeCoordinatorTest' \
  --tests '*CameraVendorBleProtocolSelectionTest' \
  --tests '*CameraVendorBleNotificationSubscriptionPolicyTest' \
  --tests '*CameraVendorBlePairingPolicyTest'
```

**Exit:** BLE 代码不再把单个 probe 读失败升级为整个配对失败，歧义仍 fail-closed。

### Task 3：动态 Registry/Resolver 和 Plan 修订

**Files:**
- Modify: `runtime/connection/CameraCompatibilityRegistry.kt`
- Modify: `runtime/connection/CameraConnectionPlanResolver.kt`
- Modify: `media/wifi/VendorWifiCameraSessionFactory.kt`
- Modify: `runtime/connection/CameraConnectionOrchestrator.kt`
- Test: `runtime/connection/CameraConnectionPlanResolverTest.kt`
- Test: `runtime/connection/DynamicProductionStrategyClosureTest.kt`
- Test: `runtime/connection/CameraConnectionOrchestratorTest.kt`

- [ ] 添加失败测试。
  - family null + 唯一现代 GATT service + activation characteristics，可以选择 experimental modern activation。
  - family null + 两种 GATT service，拒绝歧义。
  - GATT facts 到达后只修订当前 attempt Plan。
  - Resolver unknown 不发写操作。
  - 已完成 pairing strategy 不被后续 revision 改变。
- [ ] 移除仅由 family 造成的错误硬门槛，保留 service/characteristic 能力门槛。
- [ ] 保留 `EXPERIMENTAL` 状态，直到设备证据升级。
- [ ] 确认 `COMPATIBILITY_FAMILY` 不再是唯一 GATT strategy 的必需事实。

```bash
./gradlew testDebugUnitTest --no-daemon \
  --tests '*CameraConnectionPlanResolverTest' \
  --tests '*DynamicProductionStrategyClosureTest' \
  --tests '*CameraConnectionOrchestratorTest'
```

**Exit:** 动态适配根据能力事实选择策略，未知事实只影响对应能力，不扩大为整条链路错误。

### Task 4：BLE → Wi‑Fi handoff 和 Android Network 证据

**Files:**
- Modify: `wifi/WifiConnector.kt`
- Modify: `runtime/connection/FujifilmProtocolEngine.kt`
- Modify: `runtime/connection/CameraConnectionBarrier.kt`
- Test: `wifi/WifiConnectorLifecycleTest.kt`
- Test: `wifi/WifiNetworkCallbackStateTest.kt`
- Test: `runtime/connection/ProductionFujifilmProtocolEngineAdapterTest.kt`

- [ ] 添加失败测试。
  - AP 未 ready 时不得申请 Wi‑Fi。
  - `onAvailable` 的 Network 必须与 request token 和目标 SSID/BSSID 匹配。
  - LinkProperties 必须有目标 IPv4 路由。
  - PTP socket 必须使用目标 Network socketFactory。
  - 旧 Network 的 `onLost` 不得释放新绑定。
  - 取消请求后 callback 和 socket 都释放。
  - BSSID fallback 只能由明确 `onUnavailable` 原因和预算触发。
- [ ] 记录 `CAMERA_ACCESS_POINT_READY` 与 `WIFI_BOUND` 为两个独立 barrier。
- [ ] 禁止全局默认 Network、任意第一个 Network 和无目标 socket。
- [ ] 保留一次有界重试预算，记录 attempt、原因和耗时。

```bash
./gradlew testDebugUnitTest --no-daemon \
  --tests '*WifiConnectorLifecycleTest' \
  --tests '*WifiNetworkCallbackStateTest' \
  --tests '*ProductionFujifilmProtocolEngineAdapterTest'
```

**Exit:** Wi‑Fi 成功只在目标 Network、IPv4、socket route 和 transport evidence 全部成立时发布。

### Task 5：PTP transport、session、事务和取消

**Files:**
- Modify: `protocol/PtpConnection.kt`
- Modify: `protocol/PtpPacket.kt`
- Modify: `protocol/PtpCommands.kt`
- Modify: `media/CameraMediaScheduler.kt`
- Modify: `media/CameraTransportOperations.kt`
- Test: `protocol/PtpConnectionInitFallbackTest.kt`
- Test: `protocol/PtpGalleryDirectoryTest.kt`
- Test: `media/CameraMediaSchedulerTest.kt`

- [ ] 添加失败测试。
  - transport connected、INIT ACK、OpenSession、function negotiation 分别发布证据。
  - transaction ID、session number、connection number 不混用。
  - 错 opcode、错 transaction、截断、超长、迟到终包均拒绝。
  - 取消后不向旧 socket 发下一条命令。
  - 失步只关闭当前 transport/resource，不影响新 generation。
- [ ] 保留有界包保护，不把本地包上限写成相机文件上限。
- [ ] 所有 PTP 读写都经过独占 command lane。
- [ ] 未确认的标准 `0x1001`、D235、窗口、字节续传不进入主链。

```bash
./gradlew testDebugUnitTest --no-daemon \
  --tests '*PtpConnectionInitFallbackTest' \
  --tests '*PtpGalleryDirectoryTest' \
  --tests '*CameraMediaSchedulerTest'
```

**Exit:** PTP transport、PTP session 和业务 function 三层证据不再合并成一个 connected 布尔值。

### Task 6：Gallery Catalog、筛选、卡槽和 GalleryReady

**Files:**
- Modify: `catalog/CameraCatalogRuntime.kt`
- Modify: `catalog/CameraMediaFilterEngine.kt`
- Modify: `gallery/CameraGallerySession.kt`
- Modify: `service/gallery/PtpCameraGallerySource.kt`
- Modify: `viewmodel/gallery/*`
- Test: `catalog/CameraCatalogRuntimeTest.kt`
- Test: `catalog/CameraMediaFilterEngineTest.kt`
- Test: `gallery/CameraGallerySessionTest.kt`
- Test: `protocol/PtpGalleryDirectoryTest.kt`

- [ ] 添加失败测试。
  - 同一 query 的声明数量、日期数量和句柄数量一致。
  - 截断、重复句柄、错 storage、错 session 不安装。
  - 空卡、无卡、筛选零结果分别表达。
  - 两个 query 逆序完成不能覆盖新 snapshot。
  - 页面重组不能触发第二次隐式首目录读取。
  - 未证明卡槽映射时禁止切卡和错卡下载。
  - `CatalogInstalled` 后才允许 GalleryReady。
- [ ] 分离 query identity、catalog identity、installed snapshot、metadata revision、decoded thumbnail state。
- [ ] 远端筛选、卡槽写入、D235、RAW 复用维持关闭，除非设备证据另行放行。

```bash
./gradlew testDebugUnitTest --no-daemon \
  --tests '*CameraCatalogRuntimeTest' \
  --tests '*CameraMediaFilterEngineTest' \
  --tests '*CameraGallerySessionTest' \
  --tests '*PtpGalleryDirectoryTest'
```

**Exit:** GalleryReady 只在当前 session 的完整目录安装并通过 Runtime 接受后发布。

### Task 7：Download、MediaStore、SAF、恢复和取消

**Files:**
- Modify: `download/CameraDownloadRuntime.kt`
- Modify: `download/DownloadSink.kt`
- Modify: `download/MediaStoreDownloadSink.kt`
- Modify: `download/SafDocumentDownloadSink.kt`
- Modify: `download/DownloadRecoveryPolicy.kt`
- Modify: `persistence/RoomRuntimeJournal.kt`
- Test: `download/CameraDownloadRuntimeTest.kt`
- Test: `download/MediaStoreDownloadSinkTest.kt`
- Test: `download/DownloadSinkReconciliationTest.kt`
- Test: `download/ConfiguredDownloadSinkFactoryTest.kt`

- [ ] 添加失败测试。
  - 原图、压缩、RAW、视频分别以当前 ObjectInfo 和实际字节数校验。
  - 短读、超长、同长度坏数据、零字节不得 DONE。
  - MediaStore pending 行插入、URI 持久化、发布、读回必须按顺序记录。
  - 重名后缀、HEIF MIME alias、provider 延迟 metadata readback 可对账。
  - SAF 目录按 relative path 创建，恢复使用 journal sink type 和 persisted URI。
  - 强杀后完整私有暂存只恢复本地提交，未完成文件需要新相机会话和对象复核。
  - 取消、暂停、放弃不误删已发布文件，不删除其他 batch。
  - 发布结果不明时不重复分配同一逻辑文件。
- [ ] 保持 `MediaStore` 与 `SAF` provider 明确分离，不在恢复时因用户设置改变而跨 provider 回放。
- [ ] 禁止未经证据的字节续传和窗口复用。
- [ ] 每项完成顺序必须是 `TRANSFER_VERIFIED → PROVIDER_URI_PERSISTED → COMMIT_PUBLISHED → READBACK_VERIFIED → COMPLETED`。

```bash
./gradlew testDebugUnitTest --no-daemon \
  --tests '*CameraDownloadRuntimeTest' \
  --tests '*MediaStoreDownloadSinkTest' \
  --tests '*DownloadSinkReconciliationTest' \
  --tests '*ConfiguredDownloadSinkFactoryTest'
```

**Exit:** 下载完成是接收、校验、提交、读回和历史共同证明的结果。

### Task 8：Runtime 并发、取消、服务生命周期和权限

**Files:**
- Modify: `runtime/DefaultCameraSessionRuntime.kt`
- Modify: `runtime/CameraRuntimeReducer.kt`
- Modify: `runtime/service/CameraRuntimeService.kt`
- Modify: `runtime/service/CameraRuntimeServicePolicy.kt`
- Modify: `runtime/service/CameraRuntimeClient.kt`
- Modify: `AppPermissionPolicy.kt`
- Test: `runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `runtime/service/CameraRuntimeServiceLifecycleTest.kt`
- Test: `runtime/service/CameraRuntimeServicePolicyTest.kt`
- Test: `runtime/service/CameraRuntimeDatabaseFactoryTest.kt`

- [ ] 添加失败测试。
  - 同时点击连接、配对、Gallery、快速下载只产生一个有效命令。
  - 取消传播到 BLE、Network callback、PTP socket、Catalog、Download。
  - UI unbind 不取消需要后台继续的下载，但不保持无主连接。
  - 服务销毁异步清理，不在主线程阻塞 Room/socket。
  - 旧 Runtime 未完成清理时新 Runtime 返回可重试 unavailable，不接管旧资源。
  - API 29–30、31–32、33–35 权限分支独立验证。
  - 前台服务拒绝时不发物理相机命令。
- [ ] 保持一个 process owner 和一个 runtime mailbox。
- [ ] Wi‑Fi lock、wake lock 只在 TransportReady/Download 所需状态持有。
- [ ] 记录 cancellation reason、owner、generation 和最终 cleanup outcome。

```bash
./gradlew testDebugUnitTest --no-daemon \
  --tests '*DefaultCameraSessionRuntimeTest' \
  --tests '*CameraRuntimeServiceLifecycleTest' \
  --tests '*CameraRuntimeServicePolicyTest' \
  --tests '*CameraRuntimeDatabaseFactoryTest'
```

**Exit:** 取消、服务重建和后台限制不会生成第二套连接流程或遗留资源。

### Task 9：旧架构隔离和删除

**Files:**
- Inspect/Modify: `MainActivity.kt`
- Inspect/Modify: `viewmodel/BrowseViewModel.kt`
- Inspect: `service/GalleryService.kt`
- Inspect: `service/WiredCameraService.kt`
- Inspect: `service/CameraFileSource.kt`
- Inspect: `AndroidManifest.xml`
- Test: `runtime/CameraRuntimeOwnerGraphTest.kt`

- [ ] 列出旧类的全部生产引用和测试引用。
- [ ] 对仍有产品价值的 UI 投影迁移到 Runtime presentation，不迁移旧 owner。
- [ ] 删除或禁用旧连接协调器、旧 Transfer owner、旧 KeepAlive service 的生产入口。
- [ ] 保留 USB/有线类时明确为未开放能力，不得从主连接按钮启动。
- [ ] 检查 manifest service、通知 action、deep link 和恢复入口只指向 Runtime。
- [ ] 添加 owner graph 反例测试，禁止新旧同时可达。

```bash
rg -n 'CameraGalleryConnectionCoordinator|CameraSessionKeepAliveService|class TransferService|class ConnectionViewModel|new CameraService|GalleryService\\(' app/src/main/java app/src/main/AndroidManifest.xml
./gradlew testDebugUnitTest --no-daemon --tests '*CameraRuntimeOwnerGraphTest'
```

**Exit:** 生产代码不存在新旧流程混用。旧类可以暂时作为未开放功能或测试辅助存在，但不能被主链调用。

### Task 10：UI 终态收敛

**Files:**
- Modify: `ui/ConnectScreen.kt`
- Modify: `ui/CamTransferTheme.kt`
- Modify: `ui/BrowseScreen.kt`
- Modify: `MainActivity.kt`
- Test: `ui/MainActivityNavigationPolicyTest.kt`
- Test: `ui/ConnectionLiveGuidancePolicyTest.kt`
- Test: `ui/ConnectionPairedCameraSelectorPolicyTest.kt`
- Test: `ui/GalleryUiPolicyTest.kt`
- Test: `ui/DownloadCenterExitStateTest.kt`

- [ ] 先冻结业务状态机，不在 UI 改动中修改连接、下载或协议逻辑。
- [ ] Connect 页面按“当前状态 → 当前动作 → 次要工具”组织。
- [ ] 主 CTA 只对应当前 barrier 的一个动作。
- [ ] 配对说明改为紧凑步骤，不用大面积宣传式卡片占据操作区域。
- [ ] 失败状态只显示一条原因和一个主动作，诊断日志为次要操作。
- [ ] 已连接状态突出“进入相册”和“快速下载”，不把 BLE/Wi‑Fi/PTP 混成一个 connected。
- [ ] UI 只消费 `CameraRuntimeConnectionPresentation` 和 `CameraRuntimeSnapshot`，不读取协议原始事实。

**Exit:** UI 改造不改变任何 Runtime 命令、状态、日志和协议测试结果。

### Task 11：审计文档和证据工具

**Files:**
- Create: `docs/verification/2026-12-24-android-terminal-owner-audit.md`
- Create: `docs/verification/2026-12-24-android-terminal-code-closure.md`
- Modify: `tools/android_runtime_evidence.py`
- Test: `tools/test_android_runtime_evidence.py`

- [ ] 固化事实、设计决策和未验证边界三列。
- [ ] 每个阶段日志带 sessionID、generation、attemptID、queryID、catalogID、batchID、itemID。
- [ ] 证据解析器只读，不参与 Runtime 状态决策。
- [ ] 解析器遇到缺失阶段输出“缺证据”，不拼接为成功。
- [ ] 记录本地测试数量、构建命令、APK SHA-256、分支 SHA、设备序列号和用户操作时间。

**Exit:** 任何“稳定”“终态”“成功”结论都能回到代码、测试或设备证据。

### Task 12：本地代码终态门禁

**Files:**
- No production changes unless a failed gate identifies a defect
- Test: all `app/src/test`

- [ ] 运行完整 JVM 测试，确认 executed count > 0。
- [ ] 运行 Debug 构建、lint、diff check、owner graph grep。
- [ ] 记录 APK SHA-256，禁止使用旧 APK 做设备结论。

```bash
set -e
git status --short --branch
git diff --check
./gradlew testDebugUnitTest --no-daemon
./gradlew assembleDebug --no-daemon
./gradlew lintDebug --no-daemon
shasum -a 256 app/build/outputs/apk/debug/app-debug.apk
rg -n 'CameraGalleryConnectionCoordinator|CameraSessionKeepAliveService|class TransferService|class ConnectionViewModel' app/src/main/java app/src/main/AndroidManifest.xml
```

**Exit:** 代码层终态基线完成，才允许安装到测试手机进行主链验证。

---

## 6. 真机验收方案

### 6.1 安装和数据保护

```bash
adb devices -l
adb -s <device> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <device> shell am force-stop com.camtransfer
adb -s <device> shell am start -W -n com.camtransfer/.MainActivity
adb -s <device> shell dumpsys package com.camtransfer | grep -E 'versionName|versionCode'
```

- 使用 `install -r` 保留应用数据。
- 不使用 `pm clear`、卸载重装、`git reset` 或 `git clean` 作为验收手段。
- 安装和启动只能证明包可运行，不能证明相机连接成功。

### 6.2 主链验收顺序

每组都必须按以下顺序取证，不能只看 UI 文案：

1. BLE 扫描命中目标广播并验证厂商键、类型、长度。
2. GATT connect 成功。
3. Service discovery 成功，记录服务/特征集合。
4. Probe 逐项记录 readable/unreadable 和 selection source。
5. Pairing write/secure/identifier flow 成功。
6. 系统 bond settled 和 camera ACK 成功。
7. Pairing record 保存成功。
8. Transfer authorization 成功。
9. AP ready 成功。
10. 目标 Wi‑Fi Network 和 IPv4 路由成功。
11. PTP transport connected。
12. PTP INIT ACK。
13. PTP session opened。
14. function negotiation 成功。
15. Catalog query 完整。
16. Catalog installed。
17. GalleryReady。
18. 首缩略图或明确空目录证据。
19. 下载 transfer verified。
20. provider published。
21. provider readback verified。
22. item completed，全部 item 完成后 batch completed。

### 6.3 最小设备矩阵

| 维度 | 最小样本 | 需要记录 |
|---|---|---|
| 协议族 | 当前 X‑T5 modern，另一个 legacy 或明确未知设备 | GATT、probe、Plan、失败阶段 |
| 配对 | 首次、已有 bond、清理后再次配对 | bond 状态、camera ACK、保存记录 |
| 复连 | 同手机同相机至少 3 次 | remembered BLE、Wi‑Fi、PTP session |
| 卡状态 | 空卡、单卡、多卡 | Catalog 完整性、卡槽映射、零项语义 |
| 媒体 | JPG/HEIF/RAW/视频，各至少 3 项 | ObjectInfo、字节数、读回、解码 |
| 网络 | Wi‑Fi 成功、目标 AP 未 ready、断网、旧 onLost | request token、Network、IPv4、重试预算 |
| 生命周期 | 锁屏、切后台、旋转、强杀、服务重建 | FGS、锁、恢复状态、旧回调隔离 |
| 权限 | 首次授权、拒绝、撤销后重试 | 访问提示、命令是否被阻断 |
| Android/OEM | 当前手机，再至少一个 API/OEM | 只记录实际样本，不外推 |

### 6.4 设备证据命令

```bash
adb -s <device> logcat -c
# 用户按真实流程操作
adb -s <device> logcat -d -v threadtime > /tmp/camtransfer-device.log
python3 tools/android_runtime_evidence.py --log /tmp/camtransfer-device.log
adb -s <device> shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity'
adb -s <device> shell dumpsys wifi > /tmp/camtransfer-wifi.txt
adb -s <device> shell dumpsys bluetooth_manager > /tmp/camtransfer-bluetooth.txt
```

所有结论必须区分：

- 代码检查证据
- 单元测试证据
- 构建/安装证据
- 设备系统证据
- 真实相机协议证据
- 用户可见行为证据

### 6.5 真机失败处理

- BLE 失败只在 BLE 阶段修复，不修改 Wi‑Fi/PTP 以掩盖问题。
- Wi‑Fi 失败只检查 AP ready、目标 Network、IPv4 和 socket route，不回退成 BLE 未配对。
- PTP 失败不删除配对记录，不重新走 fresh pairing，除非有明确 bond/identity 冲突证据。
- Catalog 失败不报 GalleryReady，不清理已有有效 snapshot。
- 下载失败按 commit stage 恢复，不凭文件名或无摘要文件报完成。
- 每个修复必须先新增设备日志 fixture 或单测，再修改生产代码。

---

## 7. 迁移、升级和回退

### 7.1 迁移原则

- 新旧架构不能混合运行。
- Room 数据迁移保留配对、批次、item、commit、恢复和用户设置。
- 连接中的物理资源不写入可恢复状态，重启必须重新建立 session fence。
- SAF 权限和 MediaStore 已发布文件不因为升级被清理。
- 配对记录迁移失败保留原值，禁止空记录覆盖。

### 7.2 升级演练

- 旧单相机记录升级到多相机记录，验证 cameraID、地址、别名和选择。
- 已完成下载、未完成私有暂存、已分配 URI、发布后未写历史分别强杀升级。
- Room v1/v2/v3/v4 逐级打开并核对数据，不清库。
- 同签名 `adb install -r` 后复连原相机。
- 权限撤销、SAF URI 丢失和 MediaStore pending 行分别验证。

### 7.3 回退条件

出现以下任一项立即停止放量：

- 误删其他相机 bond 或配对记录。
- 目标 Network 错路由或 PTP socket 使用默认网络。
- 目录错卡、重复句柄、截断目录被安装。
- 已发布文件被报为未完成或未完成文件被报 DONE。
- 同一文件重复发布。
- 取消后旧回调修改新 session。
- 新旧 Runtime 同时可达。

回退以整批 APK、schema 和数据样本为单位，不能通过卸载清库解决。

---

## 8. 分阶段交付和门禁

| 阶段 | 交付 | 门禁 |
|---|---|---|
| A0 事实审计 | owner 图、事实矩阵、当前失败清单 | 无未归属生产入口 |
| A1 BLE 终态 | probe、pairing、通知、fresh reconnect、回归测试 | X‑T5 真实不可读 probe 不再阻断 |
| A2 动态计划 | Registry/Resolver/Plan 修订 | family null 的唯一 GATT 能力可执行，歧义 fail-closed |
| A3 Wi‑Fi/PTP | 目标 Network、PTP 三层 barrier、取消 | 无默认 Network、无跨 generation 回调 |
| A4 Catalog/Gallery | 完整目录、snapshot、GalleryReady | 无截断、重复、错 session、隐式首读 |
| A5 Download/Recovery | MediaStore/SAF、提交读回、恢复 | 无假 DONE、无重复 URI、无误删 |
| A6 生命周期/旧代码 | FGS、Room、owner graph、旧入口隔离 | 新旧不混用 |
| A7 UI | 任务导向 UI | 不改业务状态机和协议 |
| A8 本地终态 | 测试、构建、lint、APK | 代码层终态基线通过 |
| A9 真机闭环 | 设备矩阵和证据包 | 每阶段证据完整，未验证项明确 |

---

## 9. 仍需真机验证的边界

以下事项在没有真实相机和设备证据前都不能写成已完成：

- Fujirama/XApp 全行为等价。
- 所有 modern、legacy、X‑Half 机型兼容。
- 所有固件和 Android API/OEM 稳定。
- BLE 加密 fresh reconnect 的真实收益和上限。
- AP ready 状态字节在不同固件的完整语义。
- BSSID/SSID fallback 的必要性和预算。
- PTP function version、RAW、视频、双卡切换。
- D235、窗口、字节续传、前缀恢复。
- 锁屏、强杀、后台启动、权限撤销后的系统行为。
- MediaStore/SAF 在真实 Provider 上的延迟读回、重名和强杀窗口。
- 远程拍摄、实时监看、远端筛选、Darkroom。

---

## 10. 最终 review、阻塞项和过度设计风险

### 10.1 阻塞项

- 没有真实相机日志就不能关闭 BLE/Wi‑Fi/PTP/GalleryReady/下载主链。
- 没有完整设备矩阵就不能宣称全机型稳定。
- 任何旧 Runtime 生产入口仍可达就不能称单架构终态。
- 任何未解释的协议常量、payload、重试参数进入主链就必须退回审计。

### 10.2 非阻塞项

- UI 视觉细节可以在代码终态后独立优化。
- lint warning 可单独清理，只要无 error 且不影响连接/媒体正确性。
- 远程功能可保持关闭，不阻断当前 BLE/Wi‑Fi/PTP/Gallery/Download 终态。

### 10.3 过度设计风险

- 不为未来拍摄、监看、Darkroom 提前创建第二套 owner 或空接口。
- 不把每个 Fujirama 机制都变成 P0 主链要求。
- 不新增全局 FactsStore、RetryOwnerRegistry 或并行 Coordinator。
- 不把 unknown 变成“默认支持”，也不把所有可选特征变成 required。
- 不以增加模块数量代替边界清晰。当前继续使用单 `:app`，按职责拆文件即可。
- 不在同一提交同时修改 BLE、Network、PTP 和 UI，防止无法归因。

---

## 11. 开发执行纪律

每个生产修改都采用以下顺序：

1. 明确事实来源和当前 owner。
2. 写一个能失败的反例测试。
3. 运行测试确认失败原因正确。
4. 修改最小生产范围。
5. 运行定向测试和相关全量测试。
6. 检查 `git diff --check`、日志脱敏和 owner graph。
7. 提交一个可回退 commit。
8. 记录代码、测试、构建和设备证据层级。

禁止用“构建成功”“安装成功”“页面显示已连接”替代真实协议证据。

---

## 12. 完成判定

只有同时满足以下条件，才允许写“Android 终态实现已完成”：

- [ ] A0–A8 全部通过，且所有已知确定性问题都有回归测试。
- [ ] 生产路径只有一个 Runtime、一个连接 Orchestrator、一个 Catalog owner、一个 Download owner。
- [ ] 新旧架构没有混合生产入口。
- [ ] BLE 动态适配遵循运行时事实和 Fujirama 的局部 fallback 行为。
- [ ] BLE、Wi‑Fi、PTP transport、PTP session、Catalog、GalleryReady、DownloadSucceeded 分层有独立证据。
- [ ] 真机主链和恢复矩阵至少覆盖本方案规定的最小样本。
- [ ] 所有未验证边界列入最终报告，未把实验性能力写成稳定能力。
- [ ] 阻塞项为零，非阻塞项已明确不影响当前发布范围，过度设计风险已复核。

在这些条件满足之前，正确表述是“代码层正在收敛”或“已通过某一层验证”，不能直接称为全机型终态。
