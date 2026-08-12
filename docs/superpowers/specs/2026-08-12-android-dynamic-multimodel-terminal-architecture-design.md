# CamTransfer Android 动态多机型终态架构设计

**状态：** 待用户评审。本文通过评审后才允许编写实施计划和修改生产代码。

**设计分支：** `codex/android-dynamic-multimodel-terminal`

**Android 起点：** `codex/android-terminal-architecture-design@7952451c2b98e35bb7ab2f7a04d08df50a21de9a`

**发布权威基线：** `origin/main@0dcec69011db28b3e762df70ae3ae4dd5560135f`

**共同祖先：** `48898ee353b14c10054989f6be9326dd0ca10059`

**文档定位：** 本文在 `2026-08-02-android-terminal-runtime-architecture-design.md` 已建立的单一 Runtime、媒体 lane、Catalog、Download 和持久化骨架上，补齐动态多机型连接架构、与最新 main 的整合策略、旧 WIP 迁移边界和最终验收规则。旧文档保留为阶段性设计与历史证据；与本文冲突时，以本文为终态决定。

## 1. 最终结论

Android 不从头重写，也不复制 Swift 文件。终态沿用 `7952451c` 已经落地的 Runtime 成果，并补齐一条唯一、动态、证据驱动的连接链：

```text
UI intent
  -> CameraRuntimeClient
  -> CameraRuntimeService
  -> CameraSessionRuntime
  -> SessionMutationCoordinator
  -> CameraConnectionOrchestrator
  -> CameraConnectionExecutionState
  -> CameraConnectionPlanResolver
  -> CameraCompatibilityRegistry
  -> FujifilmProtocolEngine
  -> PreparedCameraSession
  -> ActiveCameraSession
  -> CameraMediaScheduler / private CameraMediaCommandLane
  -> Catalog / Gallery / Download
```

终态硬规则：

- 一个 App 进程只有一个 `CameraSessionRuntime`。
- 一个 Runtime 同时只允许一个连接 Orchestrator 和一个活动物理 Session。
- 一个连接过程只有一个 `CameraConnectionExecutionState`，不再维护平行 step ledger 或页面路由状态机。
- 兼容逻辑由动态事实和规则解析 Plan，不按 X-T5、X-M5、X-E5 建立三套 Runtime 或主链。
- BLE、Wi-Fi、PTP 的协议差异封装在 `FujifilmProtocolEngine` 和稳定 Strategy 中。
- 当前 Session 的 wire response 只修订当前 Session 的 Plan，不回写全局 Registry。
- `GalleryReady` 只由当前 `sessionID + generation` 的 Catalog 成功校验并安装后产生。
- Catalog、缩略图、高清预览、手动下载、快速下载和恢复下载共享唯一媒体准入 Owner。
- 手动、快速、恢复下载共享一个 `CameraDownloadRuntime`，不存在第二个 Download Manager。
- 页面只提交命令和渲染不可变快照，不拥有 socket、BLE GATT、Network、PTP、Catalog generation 或下载任务。
- 构建、单测和安装成功不等于连接成功；多机型兼容结论必须来自对应真实相机日志。

## 2. 为什么沿用现有 Android 成果

`7952451c` 不是概念草稿，而是已经建立了终态所需的大部分所有权骨架：

| 领域 | live code 状态 | 本文决定 |
| --- | --- | --- |
| App 级 Runtime | `CameraRuntimeService` 创建并持有 `DefaultCameraSessionRuntime` | 保留并继续演进 |
| 连接 mutation | `SessionMutationCoordinator` 串行 open/disconnect，并使用 generation fence | 保留；内部连接执行改由唯一 Orchestrator 提供 |
| 活动 Session | `ActiveCameraSession` 持有 scoped Gateway 与 Scheduler | 保留；输入改为 prepared session |
| 媒体命令 | `CameraMediaScheduler` + 私有 `CameraMediaCommandLane` | 保留为唯一物理媒体准入 |
| Catalog | `CameraCatalogRuntime` 已有 generation、候选类型和安装校验 | 保留并强化 `GalleryReady` 语义 |
| Gallery | `CameraGallerySession` 已校验 session/camera identity | 保留；不得创建第二个 Catalog owner |
| Download | `CameraDownloadRuntime` 已覆盖队列、停止、恢复和写入提交 | 保留为唯一 Download owner |
| 持久化 | `RoomRuntimeJournal` 和数据库 schema 已落地 | 保留；补充连接决策和诊断所需事实边界 |
| 前台执行 | `CameraRuntimeService` 已管理通知、Wi-Fi Lock、WakeLock | 保留；按连接 barrier 修正锁与前台时机 |
| 诊断 | `CameraRuntimeLogEvent` 与 `DiagnosticLog` 已存在 | 收口为持久、脱敏、可关联的诊断链 |

推倒这些成果会重新引入页面生命周期所有权、并行 PTP 入口、下载恢复丢失和跨会话回调污染，因此不接受从 `origin/main` 重新实现 Android，也不接受复制 iOS 文件覆盖 Android 模块。

## 3. 基线、同步和用户资产保护

### 3.1 Git 关系

审计时：

- `origin/main` 为 `0dcec690`。
- Android 终态分支为 `7952451c`。
- Android 分支相对 `origin/main` 为 18 behind / 23 ahead。
- `0dcec690` 不是 Android 分支祖先；二者共同祖先为 `48898ee3`。

因此最终交付分支必须显式整合最新 main，不能把 `7952451c` 描述成已经基于 TestFlight 发布基线。

### 3.2 同步策略

采用 merge，不采用 rebase：

1. 从 `7952451c` 建立独立交付分支。
2. 在设计和实施计划获批后，将 `origin/main@0dcec690` merge 到交付分支。
3. 语义合并 `app/src/main/AndroidManifest.xml`：
   - 保留 Android 的 `.runtime.service.CameraRuntimeService`；
   - 保留 main 的 `android:icon` 和 `android:roundIcon`；
   - 权限以 live code、目标 SDK 和 `lintDebug` 结果为准，不机械取任一侧全文。
4. merge 后重新生成 as-is 矩阵并运行基线测试，之后才允许迁移旧 WIP。

选择 merge 的原因：

- 保留 Android 23 个原子提交的审计链。
- 保留 iOS 1.0(16) 发布基线和多机型终态提交的历史关系。
- 避免重写已存在的用户分支历史。
- 当前 Android 业务改动与 main 的 iOS 改动大体正交，显式 merge 更容易证明冲突处理范围。

### 3.3 旧 Android WIP

旧 worktree：

`/Users/g01d-01-1224/Documents/camtransfer-android-thumbnail-visible-order-latest`

受保护资产：

- `CameraRuntimeCommand.kt`
- `DefaultCameraSessionRuntime.kt`
- `GalleryUiPolicy.kt`
- `DefaultCameraSessionRuntimeTest.kt`
- `CameraMediaFilterEngine.kt`
- `quickdownload/QuickDownloadUseCase.kt`
- `quickdownload/QuickDownloadUseCaseTest.kt`

审计时保护摘要：

- tracked diff SHA-256：`4ed648aa1b2fbe34693281e7c03ac99efd33ff924b15437b445c148b1199153e`
- `CameraMediaFilterEngine.kt` SHA-256：`6956d76e60281793eabf8dd3223d309447262a7638c8f93483fb46990f6a69a2`
- `QuickDownloadUseCase.kt` SHA-256：`5add15dc99d88d09d00d0a0d80d6d2e885577f7b7941b276540017ddeb116fd1`
- `QuickDownloadUseCaseTest.kt` SHA-256：`03dbfc988f7bdb9cfced04ebfd0c204e7448103b9a06c9d1c1a50134c46d687e`

迁移规则：

1. 不在旧 worktree 执行 checkout、reset、clean、stash 或格式化。
2. merge main 前保留 tracked diff hash、未跟踪文件 hash、路径清单和基准提交。
3. WIP 只作为设计输入和候选实现，不作为已经完成的交付事实。
4. 按逻辑单元迁移，不整树覆盖：
   - 共享筛选领域模型与纯函数；
   - Quick Download 的 ephemeral Catalog 选择；
   - `StartQuickDownload` 命令和唯一 Download owner 接入；
   - `KEEP_SESSION_AND_RETURN_GALLERY` 的显式重新查询和 Gallery 安装语义。
5. 每个逻辑单元先建立能够正确失败的测试，再做最小实现。
6. 如果旧 WIP 与 merge 后 live code 冲突，以终态所有权和测试为准；保留原始 WIP 证据，不在旧目录修补。

### 3.4 主工作目录 iOS WIP

`/Users/g01d-01-1224/Documents/camtransfer` 的 dirty iOS 文件、文档、图标和临时资产不属于本交付分支。禁止修改、stash、reset、clean、覆盖或借用其未提交内容。需要读取当前事实时，只允许只读检查或读取 `origin/main` 中已提交文件。

## 4. As-is 与终态差距矩阵

| 能力 | live code | 终态差距 | 处理方向 |
| --- | --- | --- | --- |
| Runtime owner | 已有唯一 `DefaultCameraSessionRuntime` | 连接 worker 的事实和 Plan 尚未进入 Runtime 快照 | Runtime 持有唯一 Orchestrator 及只读连接 presentation |
| 连接编排 | `CameraGalleryConnectionCoordinator` + StepRunner/Service | step、retry、状态分散，仍可从旧 `CameraService` 入口绕行 | 演进为一个 `CameraConnectionOrchestrator`，删除平行入口 |
| 连接状态 | `CameraRuntimeSnapshot` 主要表达 session/download/gallery | 缺少 barrier evidence、Plan revision 和 first failure | 增加正交的 connection execution snapshot |
| 动态兼容 | BLE profile、PTP init variant 和 startup policy 分散存在 | 没有统一 Facts、Registry、Resolver | 建立纯数据事实模型和纯函数 Resolver |
| BLE | 已有 advert/service/characteristic、pairing/reconnect 逻辑 | 路由仍依赖旧流程和隐式状态 | Engine 按 Plan 执行，输出 typed evidence |
| Wi-Fi | 已保存 SSID/passphrase/BSSID，使用 NetworkCallback | AP ready、Network binding 和 retry evidence 未统一 | Orchestrator barrier 化并记录 route evidence |
| PTP INIT | 已有 client-IP / zero-IP variants | 当前是固定 fallback 列表，缺少 Session Plan 归因 | Strategy ID + 合法 ACK evidence；禁止无依据自动换主链 |
| Function negotiation | startup policy 固定执行 Set/Get Function | 未由相机事实和 Plan 决定 required/notRequired | Engine 返回 typed function evidence，Plan 可在固定 checkpoint 修订 |
| Catalog | Runtime 已有 candidate/install/generation | 连接层旧 `LoadGallery` 仍可能把 Catalog 当连接 step | Catalog 从 Orchestrator 移出；只有安装验证后 `GalleryReady` |
| Gallery/thumbnail/HD | 已通过 scoped Gateway 和 scheduler | legacy service/viewmodel 仍需检查是否存在旁路 | 所有物理读取只经 Scheduler |
| Download | 已有唯一 Runtime、持久化、恢复 | Quick Download WIP 尚未正式迁移 | 共享 Filter/Catalog，仍提交到同一 Download Runtime |
| Diagnostics | 有 Runtime event 和文本日志 | 连接 barrier、Plan、PTP request/response 关联不足 | 建立持久脱敏事件模型，不记录媒体 payload/文件名 |
| 多机型 | live 主链主要来自既有 Android/X-T5 路径 | X-M5/X-E5 只有参考证据或未验证行为 | 由 Facts/Plan 隔离；真实相机逐项证明 |
| USB | 已有发现与 MTP 能力 | 大文件 whole-object 路径和 Runtime 接入仍不终态 | 作为独立 transport capability 接入同一 Runtime/lane 语义 |
| Billing/Proofing | 部分或非权威实现 | 不构成连接终态阻塞，但不满足完整产品终态 | 分阶段实现，不污染连接主链 |

## 5. 终态总体架构

```mermaid
flowchart TB
    UI["Compose / ViewModel<br/>command + immutable snapshot"]
    CLIENT["CameraRuntimeClient"]
    SERVICE["CameraRuntimeService<br/>platform host"]
    RUNTIME["CameraSessionRuntime<br/>single app owner"]
    MUTATION["SessionMutationCoordinator<br/>single mutation + generation fence"]

    ORCH["CameraConnectionOrchestrator<br/>single connection owner"]
    EXEC["CameraConnectionExecutionState<br/>facts + barriers + evidence"]
    RESOLVER["CameraConnectionPlanResolver<br/>pure function"]
    REGISTRY["CameraCompatibilityRegistry<br/>versioned read-only rules"]
    PLAN["CameraConnectionPlan<br/>session-local revisions"]
    ENGINE["FujifilmProtocolEngine"]
    BLE["FujifilmBluetoothAdapter"]
    WIFI["AndroidCameraWifiAdapter"]
    PTP["FujifilmPtpAdapter"]

    SESSION["PreparedCameraSession"]
    ACTIVE["ActiveCameraSession"]
    SCHEDULER["CameraMediaScheduler"]
    LANE["private CameraMediaCommandLane"]
    CATALOG["CameraCatalogRuntime"]
    GALLERY["CameraGallerySession"]
    DOWNLOAD["CameraDownloadRuntime"]
    JOURNAL["Room RuntimeJournal"]
    DIAG["Persistent Diagnostic Pipeline"]

    UI --> CLIENT --> SERVICE --> RUNTIME
    RUNTIME --> MUTATION --> ORCH
    ORCH --> EXEC
    ORCH --> RESOLVER
    RESOLVER --> REGISTRY
    RESOLVER --> PLAN
    ORCH --> ENGINE
    ENGINE --> BLE
    ENGINE --> WIFI
    ENGINE --> PTP
    ENGINE --> SESSION
    ORCH --> SESSION
    RUNTIME --> ACTIVE
    SESSION --> ACTIVE
    ACTIVE --> SCHEDULER --> LANE
    RUNTIME --> CATALOG
    RUNTIME --> GALLERY
    RUNTIME --> DOWNLOAD
    CATALOG --> SCHEDULER
    GALLERY --> SCHEDULER
    DOWNLOAD --> SCHEDULER
    RUNTIME --> JOURNAL
    ORCH --> DIAG
    SCHEDULER --> DIAG
```

### 5.1 连接 lane 与媒体 lane

终态保留两层串行化，但收紧所有权：

- 连接 lane：由 `CameraConnectionOrchestrator` 在 `SessionMutationCoordinator` 的 mutation 临界区中执行 BLE、Wi-Fi、PTP 初始化和 Session 准备。
- 媒体 lane：只在 prepared session 被原子安装为 `ActiveCameraSession` 后创建，继续由 `CameraMediaScheduler` 和私有 `CameraMediaCommandLane` 执行 Catalog、thumbnail、preview 和 download。

禁止事项：

- 连接期间提前发 Catalog 命令。
- Catalog Runtime 自行 reconnect。
- Gallery 页面直接操作 `PtpConnection`。
- Adapter 在 Scheduler 之外执行已连接后的媒体命令。
- 为 quick download、HD preview 或 recovery 创建第二条 PTP queue。

## 6. 终态所有权

### 6.1 `CameraSessionRuntime`

唯一 App 级业务 owner：

- 创建、取消并等待唯一连接 Orchestrator。
- 持有 session generation 和活动 `CameraSessionIdentity`。
- 原子安装/撤销 `ActiveCameraSession`。
- 持有 Catalog、Gallery、Download、Recovery 状态。
- 处理 transport loss、用户断开、切换相机和进程重建后的恢复 offer。
- 向 UI 发布不可变 `CameraRuntimeSnapshot`。

不负责：

- 根据 model name 写分支。
- 选择具体 BLE characteristic、INIT packet 或 Function 命令序列。
- 直接执行 PTP 命令。

Runtime 通过 `SessionMutationCoordinator` 创建和等待 Orchestrator；它不绕过 mutation fence 直接打开连接。Runtime 仍是业务 owner，Coordinator 是互斥和 generation boundary，Orchestrator 是一次连接 attempt 的执行 owner，三者职责不重叠。

### 6.2 `SessionMutationCoordinator`

保留为 Runtime 内的 mutation 互斥和 generation fence：

- 同时只有一个 connect/disconnect/switch mutation。
- mutation 开始先关闭媒体 admission，并停止活动子任务到安全边界。
- 为新连接生成 generation 和 connection session identity。
- 调用唯一 Orchestrator，成功后原子安装 prepared session。
- 失败或取消时确保部分 BLE、Network、socket 和 PTP 资源关闭。
- generation 失效后，旧回调只能清理资源，不能修改 Runtime 快照。

它不再通过泛化 `CameraSessionFactory` 隐藏一整套旧连接编排。终态允许保留小型 factory 接口用于测试，但 production factory 只能创建唯一 Orchestrator，不得成为第二个 owner。

### 6.3 `CameraConnectionOrchestrator`

由现有 `CameraGalleryConnectionCoordinator`、`CameraGalleryConnectionStepRunner` 和相关 Service 的生产职责演进而来，不平行新增第二条生产链。

负责：

- 执行有序连接 barrier。
- 持有当前 `CameraConnectionExecutionState`。
- 在固定 checkpoint 调用 Resolver 创建或修订 Plan。
- 调用 Protocol Engine 获取 typed evidence。
- 统一 timeout、retry、cancel 和 cleanup owner。
- 输出 `PreparedCameraSession`。

不负责：

- Catalog query 和 `GalleryReady`。
- 下载。
- UI 导航和中文提示拼装。
- 保存全局可变机型开关。

### 6.4 `CameraConnectionExecutionState`

建议领域模型：

```kotlin
data class CameraConnectionExecutionState(
    val connectionSessionID: UUID,
    val generation: Long,
    val facts: CameraCompatibilityFacts,
    val plan: CameraConnectionPlan,
    val completedBarriers: Set<CameraConnectionBarrier>,
    val evidence: Map<CameraConnectionBarrier, CameraConnectionEvidence>,
    val currentBarrier: CameraConnectionBarrier?,
    val firstFailure: CameraConnectionFailure?,
)
```

硬规则：

- `firstFailure` 一经记录不被后续 cleanup error 覆盖。
- `completedBarriers` 只记录带合法 evidence 的完成项。
- `notRequired` 必须携带 Plan revision 和 rule ID，不能伪装成成功执行。
- `GalleryReady` 不进入 connection state。
- 状态只属于当前 connection session/generation，不持久化为全局相机能力事实。

### 6.5 `FujifilmProtocolEngine`

这是 Android 显式替代 XApp 私有 SDK 能力边界的模块：

```kotlin
interface FujifilmProtocolEngine {
    suspend fun reconnectOrPair(
        plan: CameraConnectionPlan,
        state: CameraConnectionExecutionState,
    ): FujifilmBleSession

    suspend fun activateWirelessGallery(
        ble: FujifilmBleSession,
        plan: CameraConnectionPlan,
    ): CameraAccessPointEvidence

    suspend fun joinCameraWifi(
        activation: CameraAccessPointEvidence,
        plan: CameraConnectionPlan,
    ): CameraWifiBinding

    suspend fun openPtpTransport(
        wifi: CameraWifiBinding,
        plan: CameraConnectionPlan,
    ): FujifilmPtpTransportBinding

    suspend fun initializePtp(
        transport: FujifilmPtpTransportBinding,
        plan: CameraConnectionPlan,
    ): FujifilmPtpInitializedConnection

    suspend fun openCameraSession(
        initialized: FujifilmPtpInitializedConnection,
        plan: CameraConnectionPlan,
    ): PreparedCameraSession

    suspend fun inspectGalleryFunction(
        session: PreparedCameraSession,
        plan: CameraConnectionPlan,
    ): CameraFunctionEvidence
}
```

Strategy 可以先是数据驱动的 sealed ID 和集中实现，不要求每个 Strategy 立即建立一个 class。只有存在两个已证明不同的 wire 行为时，才拆出独立实现。

## 7. 动态兼容事实和 Plan

### 7.1 `CameraCompatibilityFacts`

```kotlin
data class CameraCompatibilityFacts(
    val compatibilityFamily: CameraCompatibilityFamily?,
    val advertisedServices: Set<UUID>,
    val discoveredCharacteristics: Set<UUID>,
    val modelName: String?,
    val firmwareVersion: String?,
    val successfulInitStrategy: PtpInitStrategyID?,
    val operationTransport: CameraPtpTransport?,
    val functionMode: UInt?,
    val cameraFunctionVersion: UInt?,
    val selectedFunctionVersion: UInt?,
)
```

事实来源分层：

1. pairing record 和扫描广播提供初始 BLE facts。
2. GATT discovery 提供 service/characteristic facts。
3. 合法 PTP INIT ACK 提供 init/transport facts。
4. 经过 parser 校验的 Function response 提供 function facts。

约束：

- `modelName` 是事实字段，不是 Runtime 类名。
- `serialNumber` 不作为协议路由条件。
- 未知 family 或固件不能默认按 RED、Legacy 或任一具体机型执行。
- timeout、connection reset、`0x2013` 和任意未解析字节不能直接改写成兼容事实。
- 当前 Session 的响应事实在断开后失效；只有明确的用户配对信息和 Registry 版本可以跨 Session 保留。

### 7.2 `CameraCompatibilityRegistry`

首版 Registry 随 App 发布，只读并带 schema/version：

- 支持的 compatibility family。
- required advert/service/characteristic。
- 已验证 model/firmware 范围。
- 稳定 Strategy ID。
- `verified`、`experimental`、`unsupported` 状态。
- 规则来源和最小证据引用。

首版不引入远程动态下发。远程规则会扩大安全、回滚、签名和兼容责任，必须另行评审。

### 7.3 `CameraConnectionPlanResolver`

Resolver 是纯函数：

```kotlin
fun resolve(
    facts: CameraCompatibilityFacts,
    registry: CameraCompatibilityRegistry,
): CameraConnectionPlanDecision
```

优先级：

```text
当前 Session 的合法 typed wire evidence
> 当前 GATT capability evidence
> 已验证 firmware rule
> 已验证 model rule
> compatibility family baseline
> safe unsupported
```

输出必须包含：

- plan ID 和 revision。
- support status。
- selected strategies。
- matched/rejected rule IDs。
- unresolved facts。
- decision confidence。

### 7.4 `CameraConnectionPlan`

```kotlin
data class CameraConnectionPlan(
    val id: CameraConnectionPlanID,
    val revision: Int,
    val supportStatus: CameraSupportStatus,
    val pairingStrategy: PairingStrategyID,
    val activationStrategy: ActivationStrategyID,
    val ptpInitStrategy: PtpInitStrategyID,
    val negotiationStrategy: SessionNegotiationStrategyID,
    val galleryBootstrapStrategy: GalleryBootstrapStrategyID,
    val initialCatalogStrategy: InitialCatalogStrategyID,
    val retryPolicy: CameraConnectionRetryPolicy,
)
```

Plan revision 只允许出现在：

- GATT discovery 完成后。
- 合法 PTP INIT ACK 后。
- Function Mode/Version response 解析后。

新 revision：

- 只影响尚未执行的 barrier。
- 不重放已完成 barrier。
- 不修改全局 Registry。
- 必须记录 revision reason、旧/新 strategy 和 matched rule。
- 如果事实证明当前 Session 不兼容，应终止 Session；不能在同一 socket 上无限切换协议重试。

## 8. 连接 barrier 与 evidence

```text
Discovering
  -> IdentityResolved
  -> PairedOrReconnected
  -> TransferAuthorized
  -> CameraAccessPointReady
  -> WifiBound
  -> PtpTransportConnected
  -> PtpInitAcknowledged
  -> PtpSessionOpened
  -> FunctionNegotiated
  -> GallerySessionPrepared
  -> PreparedCameraSession
```

| Barrier | 必须 evidence |
| --- | --- |
| `IdentityResolved` | cameraID、BLE endpoint、compatibility family evidence 或明确 unknown |
| `PairedOrReconnected` | 当前 GATT identity 与目标 record 一致；首次配对已持久化 |
| `TransferAuthorized` | 当前 Session 的 Wi-Fi credential 或 Plan 声明的等价授权 |
| `CameraAccessPointReady` | activation ACK 和 Plan 所需 AP/transfer state |
| `WifiBound` | SSID/BSSID、Network、route/IP 与当前相机匹配 |
| `PtpTransportConnected` | 当前相机地址/端口 TCP connect 成功，socket 已绑定目标 Network |
| `PtpInitAcknowledged` | 指定 INIT Strategy 获得合法 ACK |
| `PtpSessionOpened` | OpenSession 成功和有效 session evidence |
| `FunctionNegotiated` | required negotiation 成功，或带 Plan/rule 的 `notRequired` |
| `GallerySessionPrepared` | required bootstrap 成功，允许 Catalog Runtime 启动 |

`GalleryReady` 的证据另行定义：当前 `sessionID + generation` 的 Catalog snapshot 通过 declared count、group count、handle count、唯一性和身份校验，并被 `CameraCatalogRuntime` 原子安装。空目录是合法的空 `GalleryReady`，不是连接失败。

## 9. Catalog、媒体 lane 和 Download

### 9.1 Catalog

- Orchestrator 只输出 prepared session，不执行初始 Catalog。
- `CameraSessionRuntime` 在安装活动 Session 后命令 `CameraCatalogRuntime` 查询。
- Catalog 查询通过 scoped `CatalogMediaGateway` 进入唯一 Scheduler。
- 查询结果先是 validated candidate；只有显式安装才成为 Gallery snapshot。
- 旧连接链中的 `LoadGallery` step 必须删除或改为 Runtime 层 Catalog command，不能继续作为连接成功条件。
- Catalog generation、snapshot ID 和 session identity 必须同时匹配。

### 9.2 Thumbnail 与 HD Preview

- 两者共享 Catalog membership/order 和同一 Scheduler。
- 各自保留独立 task、cache 和 presentation 状态。
- 缩略图/预览结果必须携带 session/generation/snapshot fence。
- 页面消失只取消对应消费任务，不得直接关闭物理 Session；退出 Gallery 的断开意图提交给 Runtime。

### 9.3 唯一 Download owner

- 手动、快速、恢复下载都构造 `DownloadBatchRequest` 并提交 `CameraDownloadRuntime`。
- Download Runtime 是唯一队列、当前 item、progress、sink commit、pause/cancel/recovery owner。
- 下载中断先停止新媒体 admission，再在 `NonCancellable` cleanup 中 drain 当前物理 command，最后更新持久状态。
- 相机切换或 generation 失效后，旧下载回调不能提交到当前 batch。

### 9.4 Quick Download

旧 WIP 的正确语义保留为设计要求：

- 使用共享 `CameraMediaFilterEngine`，避免 Gallery 和 Quick Download 两套格式/日期/已下载判定。
- Quick Download 查询 `EPHEMERAL` Catalog candidate，不隐式安装 Gallery snapshot。
- `DISCONNECT_AFTER_COMPLETION`：完成或 no-match 后按 Runtime 策略断开。
- `KEEP_SESSION_AND_RETURN_GALLERY`：快速下载完成后显式重新查询并安装新的 Gallery snapshot；不能把下载前 ephemeral candidate 直接提升为 GalleryReady。
- 无匹配项不创建伪下载批次，不产生重复写入。

## 10. 错误、重试、恢复和诊断

### 10.1 Retry owner

- 每个 barrier 的 retry 只由 Orchestrator 持有。
- Adapter 不得内部无限重试并隐藏失败次数。
- Runtime 只决定是否创建新的连接 attempt，不重复执行同一 Orchestrator 的已完成 barrier。
- Catalog retry 由 Catalog Runtime 持有，不回到连接 Orchestrator。
- Download item retry 由 Download Runtime 持有，不触发连接主链重放。

### 10.2 错误分类

至少区分：

- `UnsupportedCompatibility`
- `IdentityMismatch`
- `PairingRejected`
- `TransferAuthorizationMissing`
- `CameraAccessPointTimeout`
- `WifiBindingFailed`
- `PtpTransportFailed`
- `PtpInitRejected`
- `SessionNegotiationFailed`
- `GalleryBootstrapFailed`
- `CatalogValidationFailed`
- `TransportLost`
- `Cancelled`
- `CleanupIncomplete`

UI 只展示 first failure 对应的主要动作；cleanup error 进入诊断，不覆盖根失败。

### 10.3 恢复

- 进程重建恢复持久任务事实和用户意图，不恢复旧 socket。
- Service null Intent 不自动重连、自动加入 Wi-Fi 或重放最后命令。
- 用户确认恢复后创建新 session/generation，重新读取精确相机身份。
- 只有稳定 media identity 和 sink reconciliation 可以跨 Session 复用。
- 不使用第二次写入验证第一次写入；下载提交不确定时先做 sink/read-back reconciliation。

### 10.4 持久诊断

持久诊断至少包含：

- connectionSessionID、sessionID、generation。
- Registry schema/version、Plan ID/revision、matched rules。
- barrier start/end/failure/timeout/cancel。
- BLE service/characteristic 的非敏感集合摘要。
- Wi-Fi route、Network binding 和 IP 类型的脱敏摘要。
- PTP request/response 的 opcode、transaction ID、response code、duration 和 payload length。
- Catalog declared/received counts、snapshot ID 和 validation outcome。
- commandID、batchID、lane wait/run/drain outcome。

禁止记录：

- Wi-Fi passphrase、pair token、完整设备密钥。
- 媒体 payload。
- 用户照片文件名和可识别内容。

控制数据在写入持久日志前统一脱敏；PTP request/response 必须可关联，但媒体内容只记录长度和结果。

## 11. 实施阶段

### 阶段 0：基线封板和 main 整合

- 保存当前分支、SHA、worktree 状态和旧 WIP hash 证据。
- merge `origin/main@0dcec690`。
- 语义解决 Manifest 冲突。
- 运行现有全量单测、assemble、lint 和 `git diff --check`。
- 输出 merge 后 as-is 差距矩阵；基线失败必须先归因，不带病进入架构迁移。

### 阶段 1：终态类型和纯函数

- 先写失败测试。
- 增加 Facts、Rule、Registry、Plan、Resolver、Barrier、Evidence 和 ExecutionState。
- 不接生产 BLE/Wi-Fi/PTP；先用 table-driven 测试证明规则优先级、unknown 和 unsupported。

### 阶段 2：唯一 Orchestrator

- 用测试脚本覆盖成功、取消、timeout、identity mismatch 和 stale callback。
- 将现有 Coordinator/StepRunner 的生产职责迁入唯一 Orchestrator。
- `SessionMutationCoordinator` 只通过 Orchestrator open session。
- `CameraSessionFactory` 只能作为测试注入或 Orchestrator 的窄构造边界；production graph 中不得再由它绕过 Orchestrator 直接打开 transport。
- 保留旧入口直至对照测试通过，然后原子切换并删除旁路。
- 删除时必须有架构测试证明 `CameraService`、`CameraGalleryConnectionService`、旧 connection coordinator 和 UI 均不能直接调用 PTP open、Catalog startup 或 gallery reconnect。

### 阶段 3：Protocol Engine

- 将已验证 BLE、Wi-Fi、PTP 逻辑接入 Engine。
- 固化 barrier evidence 和 Plan revision checkpoint。
- PTP INIT、Function negotiation、Gallery bootstrap 分别由 Strategy 决定。
- 不增加未经真实证据的机型硬编码。

### 阶段 4：Catalog 终态语义

- 从连接 Orchestrator 移除 Catalog 和 GalleryReady。
- 强化 snapshot/generation 安装校验。
- 确认 page lifecycle 不会重放连接或 Catalog startup。
- `CameraRuntimeCommand.LoadGallery` 只保留为 Runtime-owned Catalog intent；旧 `CameraGalleryConnectionSteps.LoadGallery` 和 coordinator `loadGallery()` 生产入口必须删除，或变成不可绕过 Runtime 的内部适配层，并由架构测试锁定。

### 阶段 5：迁移旧 Quick Download WIP

- 按共享 Filter、ephemeral Catalog、命令接入、Download owner、完成策略拆分 RED→GREEN。
- 每一批迁移后核对旧 WIP 仍原样存在。

### 阶段 6：剩余产品终态能力

- Billing entitlement authority。
- Local Proofing 写回。
- USB 大文件流式导入。
- 这些能力复用 Runtime/Catalog/Download owner，不修改连接 Plan 主链。

### 阶段 7：删除旧入口和发布候选

- 删除或封闭能够绕开 Runtime/Orchestrator/Scheduler 的生产入口。
- 完成架构依赖测试。
- 构建唯一 debug/release candidate APK。
- 安装并启动到 Android 真机，拉取启动日志。
- 真实相机逐机型执行验收矩阵。

## 12. 测试和验收

### 12.1 自动化测试

必须覆盖：

- Resolver 规则优先级、unknown、unsupported 和 plan revision。
- Orchestrator barrier 顺序、evidence、first failure、取消和 cleanup。
- generation/session stale callback fence。
- Protocol Engine 的 scripted BLE/Wi-Fi/PTP 交互。
- PTP INIT 合法 ACK 与非法/超时响应不被误分类。
- Catalog validation、空目录、重复 handle、跨 generation 结果。
- media lane 公平性、取消 drain 和 transport loss。
- manual/quick/recovery 共用唯一 Download owner。
- Quick Download no-match、disconnect 和 keep-session 路由。
- Room process-death recovery 和 sink reconciliation。
- 架构测试禁止 UI、ViewModel、legacy Service 直接拥有 PTP 或下载循环。

### 12.2 仓库门禁

最终至少执行：

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
./gradlew lintDebug
git diff --check
```

报告必须包含实际 tests、failures、errors、skipped 数量；不能只写“通过”。如 Gradle 报告格式无法直接给出总数，必须从 XML 汇总。

### 12.3 Android 真机门禁

最低要求：

- `adb devices -l` 证明目标设备。
- 安装本次产出的精确 APK。
- 查询 package/version 或安装路径证明安装对象。
- 冷启动和前台 Service 启动无 crash/ANR。
- 后台/前台切换、通知、断开和进程重建恢复入口可运行。

这些证明不等于真实相机连接成功。

### 12.4 真实相机验收矩阵

每个受支持相机/固件至少记录：

- camera model、firmware、Android device/OS、App SHA。
- 首次配对和 remembered reconnect。
- BLE identity、AP activation、Wi-Fi binding、PTP INIT、OpenSession、Function negotiation barrier evidence。
- CatalogReady 的 declared/received counts 和 snapshot identity。
- 首屏缩略图、HD preview、manual download。
- Quick Download 的 disconnect/keep-session 两种策略。
- 断线、取消、后台切换和再次连接。

当前没有对应相机日志时，状态必须写“未验证”，不能写“支持”或“已兼容”。XApp 行为和 iOS 设备日志只能指导 Strategy 设计，不能替代 Android 同机型真机证明。

## 13. 终态验收标准

### 架构

- 一个 `CameraSessionRuntime`。
- 一个连接 Orchestrator/ExecutionState。
- 一个活动 Session、一个 Scheduler、一个私有媒体 lane。
- 一个 Catalog owner、一个 Download owner。
- 没有按具体机型复制主链或 Runtime。
- UI/ViewModel 不直接持有 BLE、Network、PTP、Catalog generation 或下载任务。
- production dependency graph 中不存在 Orchestrator 之外的第二个连接 owner；`CameraSessionFactory`、`CameraService` 和旧 Coordinator 只能是被 Orchestrator 调用的 adapter/facade。
- production dependency graph 中不存在连接 Orchestrator 内的 Catalog owner；Catalog startup 只能由 Runtime 安装 Active Session 后发起。

### 行为

- Plan 由事实和 Registry 解析，unknown 安全失败。
- completed barrier 不因 Plan revision 重放。
- `GalleryReady` 必须依赖当前 generation 的已安装 Catalog。
- stale callback 和 stale media result 不更新当前快照。
- manual/quick/recovery 下载共享队列、持久化和 sink commit。
- 取消/断线先 fence admission，再 physical cleanup，最后发布终态。

### 交付证据

- 分支和精确 SHA。
- 与 `origin/main@0dcec690` 的 ancestry/count 关系。
- merge conflict 处理清单。
- 旧 WIP 原始 hash、迁移文件和未迁移内容。
- 自动化测试总数与失败数。
- lint 和 `git diff --check` 结果。
- APK 绝对路径和 SHA-256。
- Android 设备安装、版本、启动日志证据。
- 每个真实相机场景的“已验证/失败/未验证”矩阵。

## 14. 非目标和发布边界

- 本方案不授权 merge、push 到 main。
- 本方案不授权上传 Google Play 或其他商店。
- 本方案不承诺没有真实相机证据的多机型兼容成功。
- 不引入远程 Compatibility Registry。
- 不通过自动重试或第二次写入掩盖未知结果。
- 不把 Billing、Proofing 或 USB 的未完成状态伪装成连接终态已完成。

## 15. 评审决定

建议批准以下方案：

1. 沿用 `7952451c` 的 Runtime、Catalog、media lane、Download、persistence 和 Service 成果。
2. 以 merge 方式同步 `origin/main@0dcec690`，保留双线历史。
3. 在现有连接组件上演进唯一 Orchestrator，不平行建立第二条生产链。
4. 通过 Facts/Registry/Resolver/Plan 表达多机型差异，不按机型写死主链。
5. 先完成连接终态和 Catalog 语义，再按 TDD 迁移旧 Quick Download WIP。
6. 自动化、APK 安装和真实相机验证分级报告，严格保留未验证边界。

本文获用户明确批准后，下一步只编写详细实施计划；实施计划再次确认文件级步骤、RED→GREEN 测试和验证命令后，才进入生产代码修改。
