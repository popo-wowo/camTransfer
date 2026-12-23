# Android 终态 Runtime 与功能补齐技术方案

**状态：** 已确认进入终态设计，不兼容现有架构。

**基线：** `codex/android-thumbnail-visible-order-latest`，提交 `48898ee3`。

**文档定位：** 本文定义 Android 的目标架构、功能边界和验收标准。`docs/android-current-execution-logic.md` 继续作为已验证厂商协议、连接步骤和 Gallery 行为的事实基线；其中关于页面、ViewModel、下载对象和保活 Service 的现有所有权描述，不再作为目标架构。

## 1. 结论

Android 不继续围绕 `ConnectionViewModel`、`BrowseViewModel`、`TransferViewModel` 和普通 Kotlin `TransferService` 打补丁，而是建立一个由 Android 前台 Service 托管的应用级 `CameraSessionRuntime`。

终态只有一条权威链路：

```text
UI command
  -> CameraRuntimeClient
  -> CameraRuntimeService
  -> CameraSessionRuntime
  -> SessionMutationCoordinator / scoped CameraMediaGateway
  -> ActiveCameraSession
  -> camera
```

核心约束：

- 一个 App 进程最多一个活动 `CameraSessionRuntime`。
- 一个 Runtime 同时最多绑定一台物理相机。
- 一个活动相机会话只有一个媒体命令通道。
- 手动下载、快速下载和恢复下载只有一个下载 Owner 和一个顺序队列。
- Gallery、快速下载复用同一个 Catalog 查询和筛选领域能力，但不共享页面状态。
- ViewModel、Activity、Composable 不拥有物理连接、PTP、USB、下载任务或恢复状态。
- 进程死亡后恢复的是持久任务和用户意图，不承诺无感保留原 socket。
- Wi-Fi PTP 与 USB 统一在能力层，不强行统一底层协议细节。

## 2. 目标与非目标

### 2.1 目标

1. 收口相机会话、连接、媒体命令、后台执行和断开所有权。
2. 消除 Gallery、高清预览、快速下载、下载之间的 PTP 竞争。
3. 下载队列持久化，支持进程重建后的明确恢复。
4. 活动任务和页面结果按 `sessionID + generation` 隔离；跨会话历史和内容缓存按 `cameraID + stableMediaIdentity` 隔离。
5. 补齐快速下载、Google Play 付费权益、现场选片回传和有线大文件流式导入。
6. 保留已经验证的厂商 BLE、Wi-Fi、PTP、Catalog、RAW/HEIF、缩略图和高清预览协议能力。
7. 形成可单测、可集成测试、可真机证明的模块边界。

### 2.2 非目标

- 不支持同时连接多台相机。
- 不支持同一相机并发执行多个下载批次。
- 不引入云端照片同步或云端选片服务。
- 首版恢复不做任意字节断点续传；没有可靠协议校验时，从当前未完成文件的起点重下。
- 不允许 App 在没有用户可见动作时从后台任意拉起相机 Wi-Fi。
- 不为现有 ViewModel/Service 调用链建立长期兼容层。
- 不要求 Wi-Fi PTP 和 USB MTP 暴露完全相同的底层命令。

### 2.3 与 iOS 架构的关系

本文复用 iOS 已经形成的正确原则：应用级 Runtime、单一物理命令通道、Gallery/快速下载共享查询能力、Runtime 持有下载和恢复状态、页面不拥有物理连接。

本文不复制 iOS 的平台实现：

- iOS App Container 对应 Android 前台 Service 宿主。
- iOS background task/activity 对应 Android 用户可见的 FGS 生命周期，不承诺相同后台权限。
- Android 把 BLE/Wi-Fi/USB 连接 mutation 与已连接后的媒体 lane 明确分层。
- Android 使用 Room 表达恢复事实，使用 DataStore 表达设置；不复制 iOS 文件快照存储形式。
- Android USB 使用 MTP/USB 能力 Adapter，不套用 Wi-Fi PTP 的厂商命令序列。

因此目标是所有权和行为对齐，不是类名、线程模型或平台 API 对齐。

## 3. 当前架构需要替换的根因

| 当前实现 | 当前职责 | 终态问题 |
| --- | --- | --- |
| `ConnectionViewModel` | 配对、连接、重连和页面状态 | 生命周期绑定页面，不能成为应用级会话 Owner |
| `BrowseViewModel` | Catalog、缩略图、高清预览和暂停协调 | Gallery 状态与物理命令调度混合 |
| `TransferViewModel` | 创建 `TransferService`、启动协程 | 下载任务依赖 `viewModelScope`，页面销毁会影响所有权 |
| `TransferService` | 内存队列、顺序下载、历史展示 | 不是 Android Service，没有持久队列、独立 Scope 和进程恢复 |
| `CameraSessionKeepAliveService` | 前台通知、Wi-Fi Lock、WakeLock | 只保活，不拥有会话状态和恢复流程 |
| `MainActivity` | 切换数据源、暂停 Gallery、启动下载和导航 | UI 层承担跨模块编排，新增入口容易绕过 PTP 独占 |
| `DownloadedFileStore` | 已下载记录 | 缺少稳定 `cameraID/sessionID`，不能表达批次和恢复 Checkpoint |
| `WiredCameraService` | USB MTP 列表和文件读取 | 大文件通过 `getObject()` 整体进入内存 |
| `LocalProofingServer` | 浏览照片和预览 | 没有客户收藏写回，数据身份主要依赖 handle |
| `TrialAccessPolicy` | 构建时间试用 | 不是 Play Billing 权益来源 |

这些问题不能通过增加更多页面回调彻底解决，必须更换权威状态和任务的持有位置。

### 3.1 2026-08-02 基线证据

- `testDebugUnitTest + assembleDebug`：通过。
- 单元测试：471 tests，0 failures，0 errors，0 skipped。
- `lintDebug`：失败，6 errors、23 warnings。
- Lint error 包括两处 BLE `MissingPermission`、Fine/Coarse Location 声明、一处 USB Receiver flag，以及两处 Compose `produceState` 检查错误；阶段 0 必须逐项确认和修复，禁止用 lint baseline 隐藏。
- `adb devices -l`：当前没有连接 Android 设备，因此本文没有新增 Android/X-T5 真机场景证明。

## 4. 总体架构

```mermaid
flowchart TB
    UI["Compose / ViewModel<br/>只提交命令、渲染快照"]
    CLIENT["CameraRuntimeClient<br/>Service 绑定与 Flow 适配"]
    SERVICE["CameraRuntimeService<br/>前台 Service 与进程级宿主"]
    RUNTIME["CameraSessionRuntime<br/>唯一业务状态机"]
    MUTATION["SessionMutationCoordinator<br/>连接、断开、切换相机"]
    ACTIVE["ActiveCameraSession<br/>持有 Scheduler 与 Transport"]
    SCHEDULER["CameraMediaScheduler<br/>唯一媒体命令准入 Owner"]
    LANE["private CameraMediaCommandLane<br/>单活动会话、单物理命令通道"]
    OPS["package-private TransportOperations"]
    CATALOG["CameraCatalogRuntime"]
    GALLERY["CameraGallerySession"]
    DOWNLOAD["CameraDownloadRuntime"]
    QUICK["QuickDownloadUseCase"]
    PROOF["LocalProofingRuntime"]
    ENTITLEMENT["EntitlementRepository"]
    STORE["Room RuntimeJournal"]
    WIFI["VendorWifiPtpSession"]
    USB["UsbMediaSession"]
    MEDIA["DownloadSink<br/>MediaStore / SAF"]

    UI --> CLIENT --> SERVICE --> RUNTIME
    RUNTIME --> MUTATION
    MUTATION --> ACTIVE
    ACTIVE --> SCHEDULER
    SCHEDULER --> LANE
    LANE --> OPS
    OPS --> WIFI
    OPS --> USB
    RUNTIME --> CATALOG
    RUNTIME --> GALLERY
    RUNTIME --> DOWNLOAD
    RUNTIME --> QUICK
    RUNTIME --> PROOF
    RUNTIME --> ENTITLEMENT
    RUNTIME --> STORE
    CATALOG --> SCHEDULER
    GALLERY --> SCHEDULER
    DOWNLOAD --> SCHEDULER
    DOWNLOAD --> MEDIA
    DOWNLOAD --> STORE
    PROOF --> STORE
```

### 4.1 两层串行化

终态不把所有动作粗暴塞进一条 PTP 队列，而是分为两层：

1. `SessionMutationCoordinator`
   - 串行执行配对、BLE 重连、Wi-Fi handoff、PTP open、USB open、断开和切换相机。
   - 开始 mutation 前先停止并等待当前媒体任务到安全边界。
   - mutation 期间不允许接纳新的 Catalog、缩略图、预览或下载命令。

2. `CameraMediaCommandLane`
   - 只在 `ActiveCameraSession` 建立后存在。
   - 串行执行 Catalog 查询、ObjectInfo、缩略图、高清预览、文件读取和 keep-alive。
   - Wi-Fi 实现落到 PTP；USB 实现落到 MTP 或自有 USB/PTP 流式通道。
   - Lane 是 `CameraMediaScheduler` 的私有实现，Domain Runtime 和 Transport Adapter 都不能直接获得 Lane。

这种分层避免把 Android BLE/Wi-Fi 异步回调错误建模成普通 PTP 命令，同时保证已连接后的所有物理媒体操作只有一条执行通道。

### 4.2 唯一媒体命令入口

```text
Catalog / Gallery / Download
  -> scoped Gateway typed command
  -> CameraMediaScheduler admission + lease
  -> private CameraMediaCommandLane
  -> CameraCommandContext
  -> TransportOperations
```

硬约束：

- `CameraMediaScheduler` 是唯一创建 commandID、分配优先级、发放 lease 和决定取消的组件。
- `TransportOperations` 只能在 Scheduler 创建的 `CameraCommandContext` 内执行，不能自行 enqueue。
- 禁止嵌套或重入 Lane；同一 command context 内需要连续执行多个协议包时，它们属于一个不可插入的物理 transaction。
- PTP socket mutex 只作为最底层 wire-safety 断言保留，不承担业务优先级或第二套排队逻辑。
- transaction ID、response drain、terminal close 和 physical cleanup outcome 由 TransportOperations 产生证据，Scheduler 负责发布命令终态。

## 5. 模块职责

### 5.1 `CameraRuntimeService`

Android `Service` 只负责平台生命周期：

- 创建并持有唯一 `CameraSessionRuntime`。
- 持有独立 `SupervisorJob + CoroutineScope`。
- 根据 Runtime 活动状态进入或退出前台。
- 管理通知、WakeLock、Wi-Fi Lock 和 Binder。
- 在进程重建后读取 `RuntimeJournal`，发布“存在可恢复任务”。
- 接收通知栏的暂停、取消、重试和断开命令。

它不实现筛选、下载循环、Catalog 合并或导航规则，避免成为新的上帝 Service。

前台 Service 规则：

- 只有用户发起连接、下载或确认恢复后才启动需要相机通信的前台工作。
- 活动相机会话使用 `connectedDevice` 类型。
- 若未来 Play 政策要求单独声明数据同步类型，再针对后台写入行为评估，不能默认扩大 FGS 类型。
- Android 14+ 不允许依赖任意后台自动启动；恢复入口必须来自 App 前台、通知动作或系统允许的用户可见路径。

Service 生命周期矩阵：

| Runtime 状态 | Service 状态 | 前台状态 | 锁 |
| --- | --- | --- | --- |
| 无活动会话、无恢复清理 | 可仅 bound；无观察者时 `stopSelf()` | 否 | 无 |
| 用户发起连接 | started + bound（UI 存在时） | 在平台时限内启动连接通知 | 只允许必要的短 WakeLock；不得持有 Wi-Fi Lock |
| PTP/USB 媒体会话已建立 | started | `connectedDevice` | 允许按策略持有 WakeLock/Wi-Fi Lock |
| 下载 active/stopping | started | 持续前台 | 保持完成安全停止所需的锁 |
| 仅存在 recovery.offerAvailable | 不自动连接；App 前台或通知入口展示 | 否 | 无 |
| 断开完成、无任务 | `stopSelfResult(startId)` | 退出前台 | 全部释放 |

`startForegroundService()` 只表达用户发起的启动意图；Service 必须在系统要求的时限内先发布连接中通知。Wi-Fi Lock 只能在 PTP/媒体会话确认成功后获取，不能在 BLE、AP ready 或 `requestNetwork` handoff 阶段提前持有。

`onStartCommand()` 返回 `START_NOT_STICKY`。系统重建 Service 或传入 null Intent 时，只允许初始化 Runtime、读取 Journal 并发布 recovery offer；禁止自动重连相机、恢复 Wi-Fi 或重新执行最后 Intent。需要恢复时必须再次获得用户可见命令。

连接启动失败或用户在 connecting 阶段取消时，顺序固定为：fence mutation generation、取消并 join 连接 worker、注销 NetworkCallback/BLE/USB receiver、关闭部分 transport、释放短 WakeLock、停止前台通知、最后 `stopSelfResult(startId)`。不能先撤通知再让连接 worker 留在后台继续运行。

通知和 Binder 命令必须携带 `commandID + idempotencyKey`。系统重投 Intent、重复点击或 Activity 重建产生相同 key 时，Runtime 返回原命令结果或当前状态，不重复连接、提交批次或断开。

### 5.2 `CameraSessionRuntime`

纯 Kotlin 业务 Owner，使用 Actor/Reducer 模型顺序处理命令：

```kotlin
interface CameraSessionRuntime {
    val snapshot: StateFlow<CameraRuntimeSnapshot>
    suspend fun send(envelope: CameraRuntimeCommandEnvelope): CameraRuntimeResult
}

data class CameraRuntimeCommandEnvelope(
    val commandID: UUID,
    val idempotencyKey: String,
    val payloadFingerprint: String,
    val command: CameraRuntimeCommand,
)
```

Runtime 唯一持有：

- 当前相机和活动物理会话。
- 正交的 session/catalog/download/proofing/recovery/foreground 状态和 session generation。
- Gallery/Catalog/Download 子 Runtime。
- 下载完成后的路由策略。
- 恢复上下文和持久化 Journal。
- 后台执行资格和 Service 前台状态需求。
- transport failure、用户取消和主动断开的终态处理。
- 已接纳命令的幂等记录和最终结果。

所有外部回调必须携带期望的 `sessionID + generation`，过期回调只能完成资源清理，不能修改当前快照。

相同 command type + idempotencyKey + payloadFingerprint 重投时返回原结果；相同 key 携带不同 fingerprint 时拒绝为 invariant violation，不能把旧批次结果返回给另一组文件或规则。

### 5.3 `CameraRuntimeClient`

- 封装 Service bind/unbind。
- 把 Binder snapshot 转换为 UI 可收集的 `StateFlow`。
- UI 重建后重新订阅同一个 Runtime，而不是新建业务对象。
- 命令返回领域结果，不把 Android Service、PTP 或 USB 对象暴露给 ViewModel。

### 5.4 `SessionMutationCoordinator`

- 同时只允许一个连接 mutation。
- 使用 mutation generation 拒绝旧 BLE、Wi-Fi、NetworkCallback、socket 和 USB permission 回调。
- 对 remembered camera 做严格 `cameraID` 校验。
- 建连成功后生成新的 `CameraSessionIdentity`，并原子安装包含 Scheduler、私有 Lane 和 TransportOperations 的 `ActiveCameraSession`。
- 断开时先 fence generation，再停止子任务，最后物理释放 transport。
- transport loss 进入 Runtime 的统一恢复/失败决策，不允许 Gallery 自行触发重新配对。

### 5.5 `ActiveCameraSession` 与媒体 Gateway

统一的是上层能力，不是协议包。Scheduler 向不同 Domain Runtime 暴露最小能力 Port，避免一个模块拿到不属于自己的操作：

```kotlin
interface CatalogMediaGateway {
    val identity: CameraSessionIdentity
    val capabilities: CameraMediaCapabilities
    suspend fun queryCatalog(query: CameraCatalogQuery): CameraCatalogSnapshot
}

interface GalleryMediaGateway {
    val identity: CameraSessionIdentity
    suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails
    suspend fun readThumbnail(media: CameraMediaReference): ByteArray
    suspend fun readPreview(media: CameraMediaReference): ByteArray
}

interface DownloadMediaGateway {
    val identity: CameraSessionIdentity
    val capabilities: CameraMediaCapabilities
    suspend fun writeOriginal(media: CameraMediaReference, sink: DownloadSink): Long
    suspend fun writeCompressed(media: CameraMediaReference, sink: DownloadSink): Long
}

internal interface CameraTransportOperations {
    suspend fun queryCatalog(context: CameraCommandContext, query: CameraCatalogQuery): CameraCatalogSnapshot
    suspend fun readObjectInfo(context: CameraCommandContext, media: CameraMediaReference): CameraObjectDetails
    suspend fun readThumbnail(context: CameraCommandContext, media: CameraMediaReference): ByteArray
    suspend fun readPreview(context: CameraCommandContext, media: CameraMediaReference): ByteArray
    suspend fun writeOriginal(context: CameraCommandContext, media: CameraMediaReference, sink: DownloadSink): Long
    suspend fun writeCompressed(context: CameraCommandContext, media: CameraMediaReference, sink: DownloadSink): Long
    suspend fun close(context: SessionMutationContext, reason: String)
}
```

`ActiveCameraSession` 私有持有 `CameraMediaScheduler + CameraMediaCommandLane + CameraTransportOperations`，把 scoped Gateway 分别注入 Catalog、Gallery 和 Download Runtime。`capabilities` 明确表示 RAW、HEIF、视频、压缩下载、高清预览、流式写入和可恢复读取是否支持。上层不通过异常猜能力。

### 5.6 `CameraCatalogRuntime`

- Gallery 与快速下载共用的唯一 Catalog generation、publication、validation 和 Catalog lease Owner。
- `CameraCatalogQueryEngine` 是无状态查询计划器，只把领域筛选转换为 Adapter 查询计划，不持有 generation 或发布状态。
- `CatalogMediaGateway` 只执行 Catalog 物理命令并返回候选快照，不决定哪个快照成为当前真值。
- Gallery 和 QuickDownload 只能请求或消费 `CameraCatalogRuntime` 的不可变快照，不能直接调用 Adapter 查询。
- Runtime 区分 `ValidatedCatalogResult` 与 `PublishedGallerySnapshot`：前者可以是快速下载的一次性结果，后者才是 Gallery presentation 的权威 Catalog。
- 只有显式 `installGallerySnapshot()` 能更新 `PublishedGallerySnapshot` 和 gallery catalog generation；快速下载查询永远不隐式安装。
- 把当前已验证的 `9050 -> D22B -> 9053 -> D620 -> D621`、HEIF/RAW 扩展和必要 ObjectInfo 解析封装在 Wi-Fi Adapter 内。
- 每次查询输出不可变 `CameraCatalogSnapshot`。
- 不把缩略图 bytes 写回 Catalog 主列表。
- 查询结果必须通过声明数量、日期分组、handle 数量、唯一性和身份验证后才能发布。
- 切换 SearchMode/D604 的查询持有 Catalog exclusive lease，完成后在同一 lane 上恢复需要的相机状态。

### 5.7 `CameraGallerySession`

仅负责一个已连接会话中的相册交互：

- 相册独立筛选状态。
- 当前 Catalog identity 和展示投影。
- Thumbnail Pipeline。
- HD Preview Pipeline。
- 选择状态和手动下载批次构造。
- Gallery 页面退出时请求 Runtime 断开，不自行关闭 transport。

缩略图和高清预览具有独立 Task、队列、状态和缓存。切换模式保留缓存，但同一时刻只有当前模式可以通过 scoped Gateway 向 Scheduler 提交媒体读取。

### 5.8 `CameraDownloadRuntime`

唯一下载 Owner：

- 顺序队列和当前 item。
- 下载模式、进度、文件保存和错误状态。
- 手动、快速、恢复三种入口。
- 下载 exclusive lease。
- 持久化 Checkpoint。
- 后台前台状态需求。
- 完成、取消、失败和断线后的路由策略。

不存在第二个 Download Manager，也不允许 UI 自己维护待下载列表。

### 5.9 `EntitlementRepository`

权益属于 App 级领域能力，不属于相机会话：

- BillingClient 负责客户端购买 UI、purchase token 获取、acknowledgement 和本机商店状态刷新。
- `EntitlementVerificationGateway` 负责服务端校验 purchase token；后端通过 Google Play Developer API 和 RTDN 维护退款、撤销、续订和过期状态。
- 客户端缓存后端签发、带有效期的 entitlement lease，不把本地布尔值当成最终事实。
- Runtime 在命令 admission 阶段检查权益。
- 已经开始的文件或批次不会因瞬时 Billing 网络失败被强制破坏；下一次受限操作再重新校验。
- 恢复购买、退款、撤销和离线宽限必须有明确状态。

### 5.10 `LocalProofingRuntime`

- 从 Gallery 创建不可变分享快照，不直接读取正在变化的 Thumbnail Store。
- 为每次分享生成 `proofingSessionID + randomToken`。
- 保存客户收藏、取消收藏和备注回传。
- 摄影师端通过 Flow 实时看到客户选择结果。
- 分享结束、相机会话结束或超时后关闭 Server 并使 token 失效。

## 6. Runtime 状态模型

Runtime 使用一个 Actor 顺序处理命令，但 Snapshot 由正交状态组成，避免把连接、下载、分享、恢复提示和前台执行塞进一个组合爆炸的 enum：

```kotlin
data class CameraRuntimeSnapshot(
    val session: CameraSessionState,
    val catalog: CameraCatalogState,
    val download: CameraDownloadState,
    val proofing: LocalProofingState,
    val recovery: CameraRecoveryState,
    val foregroundExecution: ForegroundExecutionState,
    val issue: CameraRuntimeErrorEnvelope?,
)
```

### 6.1 物理会话状态

```mermaid
stateDiagram-v2
    [*] --> idle
    idle --> connecting: connect / openUsb
    connecting --> transportReady: PTP or USB media session established
    connecting --> idle: cancelled or recoverable connect failure cleaned
    connecting --> failed: invariant or terminal platform failure
    transportReady --> disconnecting: user exit / transport loss / replace camera
    failed --> disconnecting: terminal cleanup required
    disconnecting --> idle: tasks joined and resources released
```

`transportReady` 只证明物理媒体会话可用，不等于 Gallery 可以展示。

### 6.2 Catalog 与 Gallery readiness

```text
catalog.absent
  -> catalog.loading
  -> catalog.validated(ephemeral result)
  -> catalog.publishedGallerySnapshot
  -> catalog.loading(new generation)

catalog.loading
  -> catalog.failedRecoverable(previous snapshot may remain)
  -> catalog.absent(transport lost)
```

UI 的 `galleryReady` 是派生条件，不是物理 session phase：

```text
galleryReady = session == transportReady
            && catalog has current-session PublishedGallerySnapshot
            && download is not stopping/recovering exclusive ownership
```

首个 Gallery Catalog 尚未验证并显式安装时，UI 只能展示连接成功后的 Catalog loading，不得导航成已可浏览的 Gallery。切换筛选失败时，如果旧 PublishedGallerySnapshot identity 仍有效，可以保留旧页面并展示查询错误；不能把失败候选或快速下载的一次性结果发布为 Gallery Catalog。

### 6.3 Download、Proofing 与 Recovery

- Download state：`idle / queued / active / stopping / paused / recovering / completed / failed`。
- Proofing state：`inactive / starting / active / stopping / expired / failed`，可以在缓存足够且策略允许时与健康 session 并存，但不能访问媒体 Lane 绕过 Scheduler。
- Recovery state：`none / offerAvailable / reconnecting / resolvingMedia / resuming / discarded / failed`，它是对持久批次的处理状态，不替代当前物理 session state。
- Foreground execution：`none / connecting / connectedDevice / stopping`，由 Runtime 计算需求、Service 执行平台动作。

存在恢复批次时，用户仍可选择暂不恢复并连接另一台相机；原批次保持 `offerAvailable`，不能自动绑定到身份不匹配的活动 session。

### 6.4 终态规则

- 用户主动断开先增加 session generation，再取消并 join 子任务，最后关闭 socket/USB。
- transport EOF、socket reset 或 USB detach 首先 fence 当前 session，后续旧结果不能发布。
- 下载取消必须等待当前物理读取到安全边界并完成临时文件处理后，Runtime 才发布已停止。
- 重复取消、暂停和断开必须幂等，共享同一个终止任务。
- 子 Runtime 失败只更新自己的状态和 issue；只有 transport/invariant 失败才能驱动物理 session 断开。

## 7. 身份模型

### 7.1 相机身份

```kotlin
data class CameraIdentity(
    val cameraID: String,
    val serialNumber: String?,
    val vendor: String,
    val model: String?,
    val strength: CameraIdentityStrength,
)
```

- `cameraID` 是本地稳定主键。
- BLE address、SSID、BSSID、USB deviceId 都是 endpoint，不是业务身份。
- endpoint 变化不能生成另一台相机；相机身份不匹配不能复用旧任务。
- `STRONG`：厂商序列号或经配对协议验证的稳定 camera identifier。
- `REGISTERED`：设备无法提供序列号时，由一次明确用户配对产生的本地稳定身份，并保存可重复验证的厂商/model/endpoint 证据。
- `EPHEMERAL`：只能识别当前 USB/Wi-Fi endpoint。该级别允许当前 session 浏览和下载，但禁止自动跨 session 恢复和自动合并历史。
- USB `deviceId`、接口编号或插拔顺序不能升级成稳定 cameraID。

### 7.2 会话身份

```kotlin
data class CameraSessionIdentity(
    val sessionID: UUID,
    val cameraID: String,
    val transport: CameraTransportKind,
    val generation: Long,
)
```

每次物理重连生成新 `sessionID`。generation 用于同进程 fencing；持久化任务通过 `cameraID` 恢复到新 session，而不是伪装成旧 socket 仍存活。

### 7.3 媒体身份与会话定位

```kotlin
data class CameraMediaIdentity(
    val cameraID: String,
    val storageIdentity: String?,
    val persistentObjectUID: String?,
    val parentPathFingerprint: String?,
    val format: Int,
    val size: Long,
    val captureDate: String,
    val filename: String,
    val strength: CameraMediaIdentityStrength,
)

data class CameraMediaLocator(
    val sessionID: UUID,
    val storageID: Long,
    val objectHandle: Long,
)

data class CameraMediaReference(
    val identity: CameraMediaIdentity,
    val locator: CameraMediaLocator,
)
```

`CameraMediaIdentity` 用于数据库、历史、缓存、选片和跨 session 恢复；稳定哈希不包含 session handle。`CameraMediaLocator` 只用于当前物理会话发送命令。恢复连接后必须重新查询 Catalog，以 identity 解析出新 locator；单独 handle 不能用于跨相机或跨 session 去重。

身份强度：

- `PERSISTENT_UID`：相机返回可跨 session 验证的 object UID，自动恢复首选。
- `STORAGE_PATH_EXACT`：稳定 storage identity + 完整父目录/路径 + 文件属性唯一匹配。
- `ATTRIBUTE_CANDIDATE`：只有文件名、时间、大小、格式等属性，不保证唯一。
- `SESSION_ONLY`：只有当前 session locator。

自动恢复必须同时满足：camera identity 至少为 `REGISTERED`、media identity 至少为 `STORAGE_PATH_EXACT`，且新 Catalog 中只有一个精确候选。`ATTRIBUTE_CANDIDATE` 出现零个或多个候选时都停止自动恢复并提示用户，不能按“最像”或第一个结果继续。

下载完成后可以记录内容 hash 作为本地文件完整性与历史证据，但下载前不能假设已有内容 hash。

所有文件大小、已传输字节和媒体偏移统一使用 `Long`；现有 `ObjectInfo.compressedSize: Int` 不进入终态持久化模型。

### 7.4 Catalog 身份

```kotlin
data class CameraCatalogIdentity(
    val cameraID: String,
    val sessionID: UUID,
    val catalogGeneration: Long,
    val snapshotID: UUID,
    val queryFingerprint: String,
)
```

所有异步缩略图、详情和高清预览结果必须验证 Catalog identity。旧结果可以进入同 session 的内容缓存，但不能覆盖当前 presentation。

## 8. 命令通道与调度

### 8.1 优先级

```text
download exclusive
  > catalog mutation exclusive
  > explicit full-screen preview
  > visible HD preview
  > visible thumbnail
  > ObjectInfo/details
  > speculative prefetch
  > keep-alive
```

`SessionMutationCoordinator` 位于该优先级之外。发生连接 mutation 时，整个媒体 lane 被 fence 并关闭。

优先级只决定尚未开始命令的 admission 顺序，不允许粗暴抢占已经进入物理 packet/USB native 调用的命令。高优先级 lease 必须等待当前命令到达 Adapter 声明的 safe boundary。

### 8.2 Lease

- Download lease 激活前，取消并 join Catalog、Thumbnail、HD 和 Details 已接纳任务。
- Catalog mutation lease 激活时，禁止 Thumbnail、HD 和 Details 插入改变 SearchMode 的命令序列。
- Thumbnail/HD 的取消只取消该 Pipeline，不影响 Runtime 和其他缓存。
- Lease 释放后，只有 identity 仍匹配的 Pipeline 才能恢复。
- Domain Runtime 只能调用 Gateway 的 typed API 请求 lease；不能获得 lease 对象或 Lane 实例并自行执行协议操作。

### 8.3 公平性与饥饿

- 可见请求优先于预取。
- 连续可见请求达到时间片后，允许一个低优先级 metadata 命令执行，避免 Details 永久饥饿。
- keep-alive 只有在 lane 空闲且距离上次物理命令超过阈值时执行。
- 下载是业务明确的独占操作，不与 Gallery 请求做时间片并发。

### 8.4 安全取消

每个 Adapter 定义自己的 safe cancellation boundary：

- PTP：完整 packet/chunk 边界，完成必要的 response drain 或 terminal close。
- USB MTP：等待 `importFile` 返回，或关闭由实现拥有的 USB request/connection。
- MediaStore：失败时删除 pending row 或保留可识别的 staging 文件供恢复清理。

Coroutine 被 cancel 不等于物理 IO 已停止；Runtime 必须等待 Adapter 报告 drained/closed。

## 9. Catalog、筛选和 Gallery

### 9.1 共享查询领域

Gallery 和快速下载共用：

- `CameraCatalogQueryEngine`
- `CameraMediaFilterEngine`
- 格式、日期、下载范围模型
- HEIF/RAW 降级规则
- 下载资格判断
- Catalog snapshot 验证

二者只能通过 `CameraCatalogRuntime` 请求查询；`QueryEngine` 和 Adapter 不作为可注入给页面 UseCase 的公共入口。

必须独立：

- Gallery 当前筛选与快速下载规则。
- Gallery 当前 Catalog 与快速下载本次查询结果。
- Gallery 手动下载模式与快速下载默认模式。
- Thumbnail Pipeline 与 HD Preview Pipeline。

### 9.2 查询模型

```kotlin
data class CameraMediaFilterRule(
    val formats: Set<CameraMediaFormat>,
    val date: CameraMediaDateFilter,
    val downloadScope: CameraDownloadScope,
)
```

规则：

- JPG、RAW、HEIF、视频均为明确领域类型。
- “全部格式”用空限制或专门 enum 表达，不与具体格式同时存储。
- 日期支持全部、今天、指定日期和日期范围；快速下载 UI 可以只暴露产品要求的子集。
- `未下载` 通过稳定媒体身份判断，不通过 handle 判断。
- 排序属于 Gallery presentation，不进入快速下载查询条件。

### 9.3 Catalog 与缓存

- Catalog 保存有序媒体成员和日期分组，不保存 Bitmap。
- Thumbnail data cache、decoded Bitmap cache、HD preview cache 分离。
- 缓存 key 至少包含 `cameraID + mediaIdentity + rendition + transformVersion`。
- session 断开后可保留明确允许的磁盘内容缓存，但内存任务和 presentation 全部失效。
- 缓存容量由统一 CacheBudget 管理，避免 Thumbnail、HD 和现场选片各自无限增长。

## 10. 下载终态

### 10.1 下载批次

```kotlin
data class DownloadBatch(
    val batchID: UUID,
    val cameraID: String,
    val origin: DownloadOrigin,
    val completionPolicy: DownloadCompletionPolicy,
    val entitlementLeaseID: String,
    val createdAt: Instant,
    val items: List<DownloadItem>,
)
```

`origin` 只有 `GALLERY_MANUAL`、`QUICK_DOWNLOAD`。恢复不会创建另一种业务来源，也不替换原 batchID、origin 或 completionPolicy；每次恢复只增加 `recoveryAttempt` 记录。

`completionPolicy`：

- `KEEP_SESSION_AND_RETURN_GALLERY`
- `DISCONNECT_AND_RETURN_HOME`

一个 Runtime 同时最多有一个非终态批次。新批次在旧批次 `active/stopping/recovering` 时被拒绝。命令重投通过 batch idempotency key 返回已有批次，不生成重复队列。

### 10.2 Item 状态

```text
queued
  -> resolving
  -> transferring
  -> committing
  -> completed

任意非终态
  -> paused / failedRecoverable / failedTerminal / cancelled
```

- `transferring` 表示相机向 MediaStore pending、SAF/staging sink 写入。
- `committing` 表示验证长度、完成对应 Sink 的提交并写入已下载记录。
- 只有 commit 成功才标记 completed。
- 每个状态变化先写 Room，再发布 UI Snapshot；高频字节进度可以节流写库。
- 每个 item 持有不可变 `ordinal + batchMediaKey`；`batchMediaKey` 在高置信身份时来自 stableMediaKey，在 session-only 时来自创建批次时冻结的 session locator。`UNIQUE(batchID, ordinal)` 和 `UNIQUE(batchID, batchMediaKey)` 防止重建时重排或重复。
- 每次状态转换使用递增 `stateVersion` 和 compare-and-set 条件，旧协程不能覆盖恢复流程的新状态。

### 10.3 输出 Sink 与保存幂等

```kotlin
sealed interface DownloadSinkDescriptor {
    data class MediaStoreSink(val collection: String, val relativePath: String) : DownloadSinkDescriptor
    data class SafTreeSink(val treeUri: String, val relativeSegments: List<String>) : DownloadSinkDescriptor
}
```

- 每个 item 使用稳定 `downloadItemID` 和目标媒体身份。
- MediaStore 写入使用 pending row；SAF 使用持久化 URI 权限和 Sink 自己的 staging/commit 协议。
- 恢复时先检查已提交媒体、pending row/SAF document 和完整性，再决定复用、清理或重下。
- 文件名冲突不能作为“已经下载”的唯一证据。
- 下载历史按 `cameraID` 查询，可在 UI 汇总展示，但数据库不能丢失相机维度。
- 只有满足自动匹配强度的媒体才能写入用于“未下载”判断的 stableMediaKey。低置信/session-only 下载仍可显示本地完成历史和内容 hash，但不能自动把下一 session 的相似文件标记为已下载。

MediaStore 协议：

1. Room 写入 `intentPersisted`，同时持久化由 downloadItemID 派生的 `externalAllocationKey`、目标 collection/path 和预期最终文件名。
2. 先按 allocation key 查询并接管遗留 pending row；不存在时创建带确定性 staging display name 的 `IS_PENDING=1` row，再把 uri 写入 `download_commit`。
3. 写入并记录 `bytesWritten`。
4. 校验长度/内容证据，写入 `bytesComplete`。
5. 清除 `IS_PENDING`。
6. Room 事务写入 `completed + downloaded_media`。

SAF 协议：

1. 校验 persisted URI permission，Room 写入 `intentPersisted` 和确定性 `externalAllocationKey`。
2. 先按 allocation key 查找遗留临时 document/私有 staging；不存在时再创建。Provider 临时 document 名和 App 私有 staging 路径都必须包含该 key。
3. 写入并校验长度。
4. rename/move/copy 到最终 document，记录最终 uri。
5. Room 事务写入 `completed + downloaded_media`。

不能假设 Room、MediaStore 和 DocumentsProvider 存在跨系统事务；恢复必须执行 reconciliation。

### 10.4 暂停、取消与失败

- 暂停保留未完成 items 和 batch，可由用户重新连接后继续。
- 取消把未开始 items 标记 cancelled，当前 item 等待安全终止并清理未提交数据。
- transport loss 把当前和后续 items 标记为 recoverable，不继续撞击失效 socket。
- 保存权限、空间不足和不支持格式是明确错误类型，不能都映射成“连接断开”。

## 11. 持久化与恢复

### 11.1 Room 表

| 表 | 主要字段 | 用途 |
| --- | --- | --- |
| `camera_identity` | cameraID、serial、model、last endpoints | 稳定相机身份 |
| `runtime_session_log` | sessionID、cameraID、transport、sessionState、started/ended | 诊断和恢复边界 |
| `runtime_command` | commandID、idempotencyKey、payloadFingerprint、type、state、resultRef、created/completedAt | Intent 重投和重复 UI 命令去重 |
| `download_batch` | batchID、cameraID、origin、completionPolicy、entitlementLeaseID、state、stateVersion | 批次权威状态 |
| `download_item` | itemID、batchID、ordinal、batchMediaKey、stableMediaKey?、identityStrength、media identity、mode、state、stateVersion、bytes、updatedAt | 顺序队列和进度 |
| `download_commit` | itemID、externalAllocationKey、sinkType、target descriptor、staging uri/path、final uri、commitPhase、verified size/hash | 幂等保存 |
| `downloaded_media` | cameraID、media key、uri、downloadedAt | 已下载范围判断 |
| `download_recovery_attempt` | attemptID、batchID、newSessionID、startedAt、result | 保留原批次来源的恢复审计 |
| `proofing_session` | proofingSessionID、token hash、catalog identity、expiresAt | 分享生命周期 |
| `proofing_selection` | proofingSessionID、media key、clientID、state、note | 客户收藏回传 |

设置类数据继续使用 DataStore：当前相机、相册筛选、快速下载规则、下载目录和 Billing 最近状态。任务和关系数据使用 Room，不用 SharedPreferences 字符串编码。

约束：

- `download_item` 使用 `UNIQUE(batchID, ordinal)`、`UNIQUE(batchID, batchMediaKey)`；stableMediaKey 允许为空，但为空的 item 不具备自动跨 session 恢复资格。
- 具有外部副作用的 command 使用 `UNIQUE(type, idempotencyKey)`；进程重建后先查 command/batch 事实再决定是否执行。命中相同 key 时必须比较 canonical payload fingerprint：相同则 replay，不同则拒绝并记录 invariant issue。
- batch/item/commit 的业务状态转换在同一个 Room transaction 内更新，并验证旧 `stateVersion`。
- 高频进度可以节流，但 `intentPersisted`、`sinkAllocated`、`bytesComplete`、`commitStarted`、`completed` 不能跳过持久化。

### 11.2 崩溃 Reconciliation

| DB/输出状态 | 恢复动作 |
| --- | --- |
| `intentPersisted`，无输出对象 | 安全重新创建 Sink 并从头下载 |
| `intentPersisted`，URI 未落库但按 allocation key 找到 Provider/staging 对象 | 接管该对象并补写 uri/path；校验后继续或清理，禁止创建第二份 |
| `sinkAllocated/transferring`，存在 pending/staging | 校验并删除或截断未完成输出，再从头下载当前文件 |
| `bytesComplete`，输出仍 pending/staging | 重新验证长度/内容证据，执行幂等 commit |
| Provider 已完成，DB 未完成 | 查询记录的 uri 和完整性；确认后补写 `completed`，禁止重复创建文件 |
| DB completed，最终 uri 丢失或不可读 | 标记历史损坏，不把它继续视为“已下载” |
| SAF 权限失效 | 批次暂停为 storagePermissionRequired，允许用户重新授权或选择新 Sink |

### 11.3 恢复流程

```text
App/Service 创建
  -> Room 查找 recoverable batch
  -> Runtime 发布 recovery.offerAvailable
  -> 用户确认恢复
  -> 校验原批次 entitlement lease 是否允许恢复
  -> 按 cameraID 重连正确相机
  -> 创建新 sessionID
  -> 重新查询并以稳定 media identity 匹配新的 session locator
  -> 清理不完整 pending output
  -> 从当前未完成文件起点重下
  -> 继续剩余队列
```

硬规则：

- 不因恢复而复用旧 `sessionID`。
- 相机身份不匹配时停止并提示选择正确相机。
- 找不到原媒体时只失败该 item，不把同 handle 或相似文件名的其他媒体当成替代。
- 用户放弃恢复时删除批次任务和 pending 文件，但保留已完成历史。
- WorkManager 可以做孤儿 pending 文件清理和 Billing 刷新，不能成为实时相机会话 Owner。
- 恢复保留原 batchID、origin、ordinal 和 completionPolicy，只创建新的 recovery attempt 与 sessionID。
- 取消、清理和导出诊断永远不受 entitlement 阻挡。已经持久化且曾通过准入的批次可在签发的 entitlement lease 有效期内恢复；超过 lease 后按产品恢复政策明确提示，不得静默删除任务。

### 11.4 敏感数据存储与备份

- 相机 Wi-Fi passphrase、配对密钥和需要持久化的其他 secret 使用 Android Keystore 派生密钥加密，Room/DataStore 只保存密文或 secret reference。
- Billing purchase token 只保留到服务端验证完成所需时间；确需重试时加密保存并在 lease 签发后删除。
- proofing 只保存 token hash，不保存可直接访问分享页的原 token。
- Android backup/data extraction rules 排除 secret store、活动 Runtime Journal、未完成下载 staging 和 proofing session；普通用户设置是否备份单独声明。
- Keystore key 丢失或设备迁移导致 secret 无法解密时，配对记录进入 needsRePairing，不能使用空密码或旧 endpoint 猜测连接。

## 12. 快速下载

```mermaid
sequenceDiagram
    participant UI as Home UI
    participant RT as CameraSessionRuntime
    participant QD as QuickDownloadUseCase
    participant CR as CameraCatalogRuntime
    participant DL as DownloadRuntime

    UI->>RT: startQuickDownload(rule)
    RT->>RT: entitlement admission
    RT->>RT: connect selected camera
    RT->>QD: execute(rule, session identity)
    QD->>CR: request immutable catalog
    CR-->>QD: validated snapshot
    QD->>QD: shared filter projection
    QD->>DL: submit one batch
    DL-->>RT: progress / terminal result
    RT-->>UI: runtime snapshot
```

快速下载：

- 不打开或依赖 Gallery 页面。
- 不读取 Gallery 当前 presentation。
- 不把快速查询结果安装成 Gallery Catalog。
- 使用与 Gallery 相同的查询、HEIF/RAW 解析和下载范围规则。
- 默认规则持久化，但按相机身份判断已下载范围。
- 无匹配结果也执行明确 completion policy；需要断开时完成物理断开后再回首页。
- `DISCONNECT_AND_RETURN_HOME`：批次结束后安全断开，快速查询结果直接丢弃。
- `KEEP_SESSION_AND_RETURN_GALLERY`：批次结束后先丢弃快速查询结果，再使用该相机保存的 Gallery 筛选发起一次新的 Catalog 查询并显式 `installGallerySnapshot()`；只有安装完成才发布 galleryReady。不能拿快速结果直接满足 Gallery readiness。

## 13. Google Play Billing 与权限准入

### 13.1 权益模型

```kotlin
sealed interface EntitlementState {
    data object Unknown : EntitlementState
    data class Trial(val expiresAt: Instant) : EntitlementState
    data class Active(val productID: String, val leaseID: String, val verifiedAt: Instant, val validUntil: Instant) : EntitlementState
    data class Grace(val leaseID: String, val until: Instant) : EntitlementState
    data class Inactive(val reason: String) : EntitlementState
}
```

- Release 不再以构建时间常量作为正式付费判断。
- BillingClient 查询 purchases、acknowledgement 和 product details，并把 purchase token 交给验证网关。
- 后端使用 Play Developer API 校验 token，并通过 RTDN 更新退款、撤销、续订和过期；客户端不宣称仅靠 BillingClient 可以及时发现这些状态。
- 后端返回签名 entitlement lease：`leaseID、accountID、productID、features、issuedAt、validUntil、graceUntil`。
- entitlement admission 至少覆盖连接、下载、现场选片等付费能力。
- Billing/后端网络不可用时只接受尚未过期的已签名 lease；宽限由 lease 明确表达。
- 收到撤销后不破坏正在 commit 的文件；完成安全边界后禁止下一受限操作。
- UI 只展示 entitlement snapshot，不自行计算是否可用。
- 产品和 feature mapping 由后端/受签名配置返回，Runtime 只检查明确 feature，例如 `camera.connect`、`media.download`、`proofing.share`。

## 14. 现场选片终态

### 14.1 数据源

分享启动时创建 `ProofingAlbumSnapshot`：

```kotlin
data class ProofingAlbumSnapshot(
    val proofingSessionID: UUID,
    val cameraID: String,
    val catalogIdentity: CameraCatalogIdentity,
    val media: List<ProofingMedia>,
    val createdAt: Instant,
    val expiresAt: Instant,
)
```

- 媒体列表来自已验证 Catalog 投影。
- 预览来自独立 Proofing Preview Cache；可以复用相同内容哈希的数据，但不直接观察 Gallery 的可变 store。
- Gallery 切筛选不会偷偷改变已经分享给客户的相册。

### 14.2 回传接口

```text
GET    /s/{oneTimeToken}                   exchange token, set proofing session cookie
GET    /api/session                        authenticated
GET    /api/photos                         authenticated
GET    /preview/{mediaKey}.jpg             authenticated
PUT    /api/selections/{mediaKey}          authenticated + CSRF
DELETE /api/selections/{mediaKey}          authenticated + CSRF
GET    /api/selections                     authenticated
```

一次性 token 交换成功后立即标记已使用，由服务端签发随机 `clientID`、Session Cookie 和 CSRF token。选择写入 Room，并通过 Runtime snapshot 回传摄影师 UI；摄影师可以汇总或区分多位客户。

### 14.3 安全边界

- token 使用高熵随机值，数据库只存 hash。
- Server 只绑定 Runtime 明确选择的网络地址。
- 不使用全局 `Access-Control-Allow-Origin: *`；同源页面不需要开放任意来源。
- 所有 API 和 preview 请求都验证 proofing session；同源不是鉴权替代品。
- 写请求同时验证 Session Cookie、CSRF token、Origin/Host 和 media 是否属于当前分享快照。
- Cookie 使用 `HttpOnly + SameSite=Strict`；局域网 HTTP 无法使用 Secure Cookie 时，能力 token 必须短期、一次性且不得进入 API URL。
- 请求体、并发数、预览大小和速率有上限。
- 分享页禁止读取原图，只提供受控预览。
- 分享结束、过期或相机会话身份失效后 token 立即不可用。
- 日志禁止记录原始 token、Cookie、CSRF token 和客户备注正文。
- 开始分享前必须验证当前相机 AP 是否允许第二台设备接入和 client-to-client 通信；不满足时明确提示该相机网络不支持现场选片，不能把绑定成功等同于客户可访问。

## 15. 有线导入终态

### 15.1 能力边界

`UsbMediaSession` 实现与 Wi-Fi 相同的上层 Catalog/Download 能力，但保留 USB 特性：

- USB permission 和 device attach/detach 由 `SessionMutationCoordinator` 管理。
- 使用稳定设备身份映射到 `cameraID`；Android 临时 deviceId 不是业务身份。
- MTP 操作在专用串行 executor 上运行。
- 大文件禁止 `MtpDevice.getObject()` 整体进入 ByteArray。

### 15.2 流式导入

首个终态 Adapter：

1. 使用 `MtpDevice.importFile(handle, ParcelFileDescriptor)` 写入 Sink 拥有的文件描述符。
2. MediaStore 使用 pending PFD；SAF 由 Sink 决定直接 PFD 或 App 私有 staging 后复制提交。
3. 不允许以提高阈值方式继续扩大整文件内存读取。

首版 USB 下载以原图为必选能力；压缩下载、厂商高清预览按 capabilities 明确开放，不做假兼容。

`MtpDevice.importFile()` 没有细粒度进度和可靠的 cooperative cancellation。使用该 Adapter 时，“取消当前文件”表现为 `stopping`，等待 native 调用完成后丢弃未提交输出；只有后续文件可以立即取消。不能通过任意线程中关闭共享 MTP connection 来伪造安全取消。

自研 USB/PTP bulk reader 是独立 Adapter 子项目，需要单独证明 USB interface claiming、endpoint discovery、PTP session/transaction、分块取消、detach cleanup 和机型兼容性。在该 Adapter 通过验收前，`importFile` 不可用的设备应返回 `streamingImportUnsupported`，不能静默进入未经验证的 fallback。

验收必须包含超过 4 GB 或相机可提供的最大实际视频样本，并记录峰值 Java/native 内存，不能只测小 JPG。

## 16. 错误模型

```kotlin
sealed interface CameraRuntimeIssue {
    data class Permission(val permission: String) : CameraRuntimeIssue
    data class IdentityMismatch(val expected: String, val actual: String?) : CameraRuntimeIssue
    data class Connection(val stage: ConnectionStage, val cause: String) : CameraRuntimeIssue
    data class TransportLost(val transport: CameraTransportKind) : CameraRuntimeIssue
    data class Protocol(val operation: String, val code: String?) : CameraRuntimeIssue
    data class MediaMissing(val mediaKey: String) : CameraRuntimeIssue
    data class Storage(val reason: StorageFailureReason) : CameraRuntimeIssue
    data class Entitlement(val state: EntitlementState) : CameraRuntimeIssue
    data class Recovery(val reason: String) : CameraRuntimeIssue
}

data class CameraRuntimeErrorEnvelope(
    val issueID: UUID,
    val issue: CameraRuntimeIssue,
    val stage: String,
    val cameraID: String?,
    val sessionID: UUID?,
    val sessionGeneration: Long?,
    val commandID: UUID?,
    val retryDisposition: RetryDisposition,
    val cleanupOutcome: PhysicalCleanupOutcome,
    val evidence: Map<String, String>,
    val occurredAt: Instant,
)
```

原则：

- 所有对外错误使用 envelope，携带 stage、session identity、commandID、重试策略、物理清理结果和脱敏证据。
- BLE/Wi-Fi/PTP/USB/MediaStore/Billing 错误不能统一变成一个字符串。
- 子模块只返回领域错误；是否重试、恢复、断开或提示用户由 Runtime 决定。
- recoverable 与 terminal 必须明确，不能无限自动重试。

## 17. 日志与可观测性

结构化事件使用公共 envelope，但只有与事件相关的字段必填：

```text
timestamp
runtimeInstanceID
cameraID
sessionID
sessionGeneration
transport
sessionState / catalogState / downloadState
commandID
commandType
batchID / downloadItemID
catalogSnapshotID
elapsedMs
result / errorType
```

关键事件：

- Runtime/Service 创建与销毁。
- FGS 启停和锁状态。
- 每个 connection stage 的开始、完成、取消和耗时。
- lane 接纳、开始、取消、drain 和完成。
- Catalog 验证结果。
- 每个下载 item 的状态转换、字节数和 commit。
- persistence 写入和 recovery decision。
- 旧 generation 回调被丢弃。
- USB detach、Wi-Fi loss 和 PTP terminal EOF。

日志必须能够回答：哪个 Runtime、哪台相机、哪个物理会话、哪个命令、谁取消、是否完成物理清理。

隐私与保留：

- 禁止记录 Wi-Fi passphrase、Billing purchase token、proofing token/Cookie/CSRF、完整客户备注和原图内容。
- cameraID、media key 和文件名在导出日志中按诊断需求散列或脱敏；用户主动导出时明确提示包含相机操作元数据。
- Debug 可以保留更高详细度；Release 使用事件白名单、大小上限和滚动保留期。
- 不要求每条 keep-alive 或 UI 事件重复写入所有可空字段，避免日志量反过来影响下载和存储。

## 18. 目标包结构

```text
com.camtransfer
├── runtime
│   ├── CameraSessionRuntime.kt
│   ├── CameraRuntimeCommand.kt
│   ├── CameraRuntimeSnapshot.kt
│   ├── SessionMutationCoordinator.kt
│   └── service/CameraRuntimeService.kt
├── media
│   ├── ActiveCameraSession.kt
│   ├── CameraMediaGateways.kt
│   ├── CameraMediaScheduler.kt
│   ├── CameraMediaCommandLane.kt          private to scheduler package
│   ├── CameraTransportOperations.kt       package-private
│   ├── CameraMediaIdentity.kt
│   ├── wifi/VendorWifiPtpSession.kt
│   └── usb/UsbMediaSession.kt
├── catalog
│   ├── CameraCatalogRuntime.kt
│   ├── CameraCatalogQueryEngine.kt
│   └── CameraMediaFilterEngine.kt
├── gallery
│   ├── CameraGallerySession.kt
│   ├── thumbnail/
│   └── preview/
├── download
│   ├── CameraDownloadRuntime.kt
│   ├── DownloadModels.kt
│   ├── DownloadRecoveryPolicy.kt
│   ├── DownloadSink.kt
│   ├── MediaStoreSink.kt
│   └── SafDocumentSink.kt
├── persistence
│   ├── CamTransferDatabase.kt
│   ├── CameraSecretStore.kt
│   ├── dao/
│   └── entity/
├── quickdownload/QuickDownloadUseCase.kt
├── proofing/LocalProofingRuntime.kt
├── entitlement
│   ├── EntitlementRepository.kt
│   └── EntitlementVerificationGateway.kt
└── ui
    ├── connect/
    ├── gallery/
    └── download/
```

协议常量、数据解析和已验证厂商步骤可以继续保留在 `protocol`、`ble` 等底层包，但不能反向依赖 UI 或 ViewModel。

## 19. 删除与替换清单

终态切换后删除：

- 普通 Kotlin `TransferService`。
- `TransferViewModel` 持有 `transferJob/transferService` 的逻辑。
- `MainActivity` 中 `prepareGalleryLoadingForTransfer()` 编排。
- ViewModel 直接接收和切换 `CameraFileSource`。
- `DownloadedFileStore` 的 SharedPreferences 字符串记录方式。
- 只持锁、不持有 Runtime 的 `CameraSessionKeepAliveService`。
- handle-only 的下载历史、缓存和现场选片身份。
- 现场选片的只读数据模型和任意来源 CORS。
- `TrialAccessPolicy` 作为 Release 权益权威来源。
- USB 大文件 `getObject()` 整体读取路径。

可以复用但必须下沉为 Adapter/Policy：

- 厂商 BLE handshake 和配对身份策略。
- Wi-Fi NetworkSpecifier 与 bindSocket 实现。
- PTP packet、命令和厂商 Catalog 解析。
- Gallery Catalog merge、可见缩略图窗口、HD 预览策略。
- MediaStore 文件命名和目录规则。
- USB 格式识别和 ObjectInfo 转换。

## 20. 旧数据一次性迁移

“不兼容现有架构”表示不保留旧 Runtime/Owner 调用链，不表示默认删除用户数据。终态首次启动执行版本化、一次性的 legacy import：

- `CameraVendorPairedCameraStore`：迁移配对相机、当前选择、稳定身份和 endpoints。
- `CameraVendorTerminalIdentityStore`：迁移已注册终端身份。
- `DownloadFolderSettingsStore`：迁移 MediaStore/SAF 目录设置及 persisted URI 权限状态。
- Gallery/快速下载偏好：迁移能够明确映射的筛选、下载模式和目录规则。
- `DownloadedFileStore`：能解析并补足 camera identity 的记录迁移到 `downloaded_media`；无法确定相机归属的旧记录标为 `legacyUnscoped`，只展示历史，不用于自动“未下载”判断。
- 旧 `TransferService` 内存队列没有持久事实，升级时明确无法恢复，不伪造 pending batch。

迁移规则：

- 使用单一 `legacyMigrationVersion`，Room transaction 成功后再写完成标记。
- 旧记录只有经厂商配对数据验证的 serial/camera identifier 才迁移为 `STRONG`；由一次完整、仍可复验的本地注册产生但无 serial 的记录迁移为 `REGISTERED`。
- 仅由相机名、BLE address、SSID/BSSID、Android USB deviceId 或这些字段拼接得到的旧 cameraID 一律迁移为 `EPHEMERAL`，直到用户重新配对/重验身份；它们不能驱动跨 session 恢复、历史合并或自动“未下载”判断。
- 迁移失败保留旧数据并发布可诊断错误；在成功前不删除 SharedPreferences。
- 终态 Runtime 从不在正常运行时回读 legacy store；迁移完成后只有新 Store 是权威来源。
- 删除 legacy 读取代码前必须有 migration fixture 测试和真实升级安装证明。

## 21. 落地阶段

所有阶段都是同一隔离开发分支上的内部检查点，不是可独立发布版本。第一条可运行、可合并的纵向切片必须同时闭合连接、Catalog、Gallery、手动下载、持久化和恢复 Owner；在此之前不向用户发布，也不通过兼容桥让旧 Owner 接入新 Session。

### 阶段 0：工程门禁

- 引入 Room、DataStore、Lifecycle Service 和 Billing 依赖。
- 修复 `lintDebug` 全部 error。
- 建立结构化日志和 Fake Transport 测试框架。

### 阶段 1：首个完整纵向切片

- 建立 Service、Runtime、Mutation Coordinator、Scheduler、私有 Lane 和 Wi-Fi TransportOperations。
- 把现有稳定无线连接与 Gallery 协议能力接入 Adapter。
- 建立 CatalogRuntime、GallerySession、手动 DownloadRuntime、Room Journal、MediaStore/SAF Sink 和恢复流程。
- Compose/ViewModel 改为 Runtime Client；手动下载也只能提交 Runtime command。
- 禁用并删除旧页面连接所有权、`TransferService`、`TransferViewModel` 下载 Owner 和 `MainActivity` 独占编排。
- 该阶段只有全部 Owner graph 测试和无线真机主流程通过后才算完成。

### 阶段 2：共享 Catalog 与快速下载

- 抽出无状态 CatalogQueryEngine/FilterEngine。
- Gallery 和快速下载通过唯一 CatalogRuntime 使用同一查询领域实现。
- 完成两种 completion policy，并证明快速下载不安装 Gallery Catalog。

### 阶段 3：Billing 终态准入

- 接入 BillingClient、服务端 token 校验、Play Developer API/RTDN 和签名 entitlement lease。
- 完成新命令、已准入批次恢复、撤销和离线宽限策略。

### 阶段 4：现场选片

- 增加客户收藏回传、一次性 token exchange、Session/CSRF、安全限制和网络拓扑预检。

### 阶段 5：USB 流式导入

- 接入 UsbMediaSession。
- 以已验证的 `MtpDevice.importFile + ParcelFileDescriptor` 路径替换大文件 ByteArray。
- 完成 USB detach、恢复提示和内存验收。
- 自研 bulk reader 不属于本阶段 fallback；需要时另建 Adapter 设计和验收。

### 阶段 6：终态清理与唯一发布候选

- 删除所有旧 Owner、兼容桥和未使用接口。
- 更新 Android 当前执行文档。
- 完成全量自动化与真机验收。
- 完成 legacy 数据升级安装验收后，才允许形成第一个终态发布候选。

## 22. 测试策略

### 22.1 单元测试

- Runtime Reducer 的全部合法和非法状态转换。
- 正交 session/catalog/download/proofing/recovery/foreground 状态组合及派生 `galleryReady`。
- generation/session/catalog identity fencing。
- Scheduler 是唯一 Lane 调用者、禁止 nested/reentrant entry、Adapter 必须持有 command context。
- CommandLane 优先级、exclusive lease、公平性和取消 drain。
- Download batch/item 状态机、ordinal、stateVersion、命令幂等和原 batch 恢复。
- Room 重建、MediaStore/SAF reconciliation 和恢复选择。
- 稳定媒体身份的唯一、高置信、低置信和多候选匹配。
- cameraID 维度的历史、缓存和未下载筛选。
- Gallery/快速下载共享 FilterEngine 的完全一致性。
- HEIF/RAW 降级查询完整性。
- 签名 entitlement lease、admission、撤销、过期和宽限策略。
- Proofing token exchange、Session、CSRF、收藏回传、吊销和过期。
- legacy migration fixture、失败保留和幂等重跑。
- secret encryption/decryption、Keystore key 丢失和 backup exclusion policy。

### 22.2 集成测试

使用 Fake Wi-Fi PTP/USB Session 验证：

- 连接成功后只创建一个 lane。
- PTP open 只产生 transportReady；首个 Catalog 验证前不能发布 galleryReady。
- Catalog、缩略图、HD 和下载不会物理并发。
- 下载开始前 Gallery 请求全部 cancel-and-join。
- socket loss 后旧结果不能污染新 session。
- 进程重建后恢复到新 sessionID 并从未完成文件继续。
- 快速下载不安装 Gallery Catalog。
- USB 大文件不进入单个 ByteArray。
- 在 `intentPersisted/sinkAllocated/bytesComplete/providerCommitted` 每个边界注入进程死亡，恢复后不丢项、不重排、不重复生成完成文件。
- Runtime command Intent 重投和 UI 双击使用同一 idempotency key 时只执行一次。
- 相同 idempotency key 携带不同 payload fingerprint 时拒绝，不返回旧结果。
- 快速下载的 validated result 永远不能满足 galleryReady；KEEP_SESSION 完成后必须重新查询并安装 Gallery snapshot。
- 在 Provider 对象创建后、uri 写回 Room 前注入进程死亡，能通过 externalAllocationKey 接管遗留对象且不产生副本。

### 22.3 Android 仪器测试

- Activity 重建、导航和 ViewModel 重建不影响 Runtime。
- Service started/bound/foreground 状态矩阵、通知动作和 `startForeground()` 时限。
- Service `START_NOT_STICKY`、null Intent 和系统重建只发布 recovery offer，不自动重连。
- Android 29、33、34、35 权限和前台 Service 行为。
- 进程被系统杀死后的 recovery.offerAvailable 展示。
- MediaStore pending 与 SAF custom tree 的成功、权限失效、失败和孤儿清理。
- Billing purchase、restore、offline、refund/revoke 状态。
- proofing 未鉴权、过期 Cookie、缺失 CSRF、错误 media key 和 token 重放均被拒绝。
- 从旧版本真实安装包升级，配对、目录设置和可迁移历史保留且旧 Owner 不再运行。
- endpoint/name-only legacy cameraID 迁移为 EPHEMERAL，重新验证前不能自动恢复或合并历史。
- 备份/恢复或设备迁移不会恢复可直接使用的相机 passphrase、purchase token、活动批次和 proofing token。

### 22.4 真机与相机验收

至少覆盖 Android 真机 + X-T5：

1. 配对后进入 Gallery，重复 `进入 -> 退出 -> 再进入`。
2. 快速下载完成后回首页，再次快速下载。
3. Gallery 缩略图、HD 预览、手动下载连续切换。
4. 原图 JPG、RAW、HEIF、视频下载。
5. 下载中锁屏、切后台、回前台。
6. 下载中杀进程，重新打开后恢复。
7. 下载中关闭相机或断开 Wi-Fi，确认队列进入可恢复状态。
8. 两台已配对相机之间切换，历史和缓存不串。
9. 客户手机扫码、收藏、取消收藏，摄影师端收到结果。
10. USB 大视频流式导入，记录耗时、峰值内存和文件完整性。
11. 至少一个 API 34 设备和一个非 Pixel 主流 OEM 设备验证 FGS、Doze、锁屏和进程回收。
12. 相机 AP 第二客户端接入和 client-to-client 通信实测；不支持时 UI 能准确阻止现场选片。

不能把编译、安装、旧日志或 `0 tests` 当作上述场景证明。

## 23. 终态验收标准

### 架构

- 搜索代码只能找到一个 Runtime Owner、一个活动下载 Owner。
- Activity/ViewModel/Composable 不直接调用 PTP、MTP、BLE、WifiNetworkSpecifier 或文件下载接口。
- Domain Runtime 只调用各自 scoped Gateway；只有 Scheduler 能访问私有 Lane，只有持有 command context 的 TransportOperations 能碰物理协议。
- 所有连接 mutation 通过 SessionMutationCoordinator。
- 不存在新旧架构同时接管同一功能的运行路径。

### 功能

- Android 达到 iOS 已有的手动下载、快速下载、恢复下载、Gallery、HD、RAW/HEIF、历史和完成路由能力。
- Google Play entitlement 替换构建时间试用权威。
- 现场选片支持客户选择回传。
- USB 大文件使用流式路径。

### 稳定性

- `testDebugUnitTest`、`assembleDebug`、`lintDebug` 全部通过。
- Runtime/CommandLane/Recovery 核心测试没有依赖真实 Android UI。
- 下载过程中没有未受控的第二条 Catalog/Thumbnail/PTP 命令。
- 进程死亡、transport loss、用户取消均有确定状态和可验证终态。
- 多相机历史、缓存、批次和选片数据完全隔离。
- 低置信或多候选媒体身份不会自动恢复或标记已下载。
- MediaStore 与 SAF 的每个崩溃窗口都有自动化 reconciliation 证据。

### 证据

- 自动化测试报告记录实际测试数和失败数。
- 真机日志包含 cameraID、sessionID、generation、commandID 和 batchID。
- 大文件测试记录实际文件大小、完整性、耗时和峰值内存。
- Billing 和现场选片分别保留可重复的验收步骤和结果。
- 升级安装证据证明用户数据迁移与旧 Owner 删除同时成立。

## 24. 最终决策

Android 终态不是复制 iOS 类名，而是采用相同的正确所有权原则，并按 Android 平台约束实现：

- Service 托管，Runtime 决策。
- Session mutation 与媒体 Scheduler/Lane 分层；Lane 永不暴露给 Domain 或 Adapter。
- 一个活动会话、一个媒体 lane、一个下载 Owner。
- Room 保存任务事实，DataStore 保存设置。
- 恢复到新 session，不伪装旧连接仍存在。
- Wi-Fi 和 USB 统一能力，不统一协议细节。
- UI 无权直接编排物理相机操作。

这套架构作为 Android 后续功能开发和重构的唯一目标版本。
