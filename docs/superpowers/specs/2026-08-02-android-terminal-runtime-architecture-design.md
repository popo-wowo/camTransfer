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
  -> SessionMutationCoordinator / CameraMediaCommandLane
  -> active CameraMediaSession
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
4. 所有历史、缓存和任务按 `cameraID + sessionID` 隔离。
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
    ACTIVE["Active CameraMediaSession"]
    LANE["CameraMediaCommandLane<br/>单活动会话、单物理命令通道"]
    CATALOG["CameraCatalogRuntime"]
    GALLERY["CameraGallerySession"]
    DOWNLOAD["CameraDownloadRuntime"]
    QUICK["QuickDownloadUseCase"]
    PROOF["LocalProofingRuntime"]
    ENTITLEMENT["EntitlementRepository"]
    STORE["Room RuntimeJournal"]
    WIFI["VendorWifiPtpSession"]
    USB["UsbMediaSession"]
    MEDIA["MediaStoreSink"]

    UI --> CLIENT --> SERVICE --> RUNTIME
    RUNTIME --> MUTATION
    MUTATION --> ACTIVE
    ACTIVE --> LANE
    ACTIVE --> WIFI
    ACTIVE --> USB
    RUNTIME --> CATALOG
    RUNTIME --> GALLERY
    RUNTIME --> DOWNLOAD
    RUNTIME --> QUICK
    RUNTIME --> PROOF
    RUNTIME --> ENTITLEMENT
    RUNTIME --> STORE
    CATALOG --> LANE
    GALLERY --> LANE
    DOWNLOAD --> LANE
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
   - 只在 `ActiveCameraMediaSession` 建立后存在。
   - 串行执行 Catalog 查询、ObjectInfo、缩略图、高清预览、文件读取和 keep-alive。
   - Wi-Fi 实现落到 PTP；USB 实现落到 MTP 或自有 USB/PTP 流式通道。

这种分层避免把 Android BLE/Wi-Fi 异步回调错误建模成普通 PTP 命令，同时保证已连接后的所有物理媒体操作只有一条执行通道。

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

### 5.2 `CameraSessionRuntime`

纯 Kotlin 业务 Owner，使用 Actor/Reducer 模型顺序处理命令：

```kotlin
interface CameraSessionRuntime {
    val snapshot: StateFlow<CameraRuntimeSnapshot>
    suspend fun send(command: CameraRuntimeCommand): CameraRuntimeResult
}
```

Runtime 唯一持有：

- 当前相机和活动物理会话。
- Runtime phase 和 session generation。
- Gallery/Catalog/Download 子 Runtime。
- 下载完成后的路由策略。
- 恢复上下文和持久化 Journal。
- 后台执行资格和 Service 前台状态需求。
- transport failure、用户取消和主动断开的终态处理。

所有外部回调必须携带期望的 `sessionID + generation`，过期回调只能完成资源清理，不能修改当前快照。

### 5.3 `CameraRuntimeClient`

- 封装 Service bind/unbind。
- 把 Binder snapshot 转换为 UI 可收集的 `StateFlow`。
- UI 重建后重新订阅同一个 Runtime，而不是新建业务对象。
- 命令返回领域结果，不把 Android Service、PTP 或 USB 对象暴露给 ViewModel。

### 5.4 `SessionMutationCoordinator`

- 同时只允许一个连接 mutation。
- 使用 mutation generation 拒绝旧 BLE、Wi-Fi、NetworkCallback、socket 和 USB permission 回调。
- 对 remembered camera 做严格 `cameraID` 校验。
- 建连成功后生成新的 `CameraSessionIdentity` 和 `CameraMediaCommandLane`。
- 断开时先 fence generation，再停止子任务，最后物理释放 transport。
- transport loss 进入 Runtime 的统一恢复/失败决策，不允许 Gallery 自行触发重新配对。

### 5.5 `CameraMediaSession`

统一的是上层能力，不是协议包：

```kotlin
interface CameraMediaSession {
    val identity: CameraSessionIdentity
    val capabilities: CameraMediaCapabilities
    val commandLane: CameraMediaCommandLane

    suspend fun queryCatalog(query: CameraCatalogQuery): CameraCatalogSnapshot
    suspend fun readObjectInfo(media: CameraMediaReference): CameraObjectDetails
    suspend fun readThumbnail(media: CameraMediaReference): ByteArray
    suspend fun readPreview(media: CameraMediaReference): ByteArray
    suspend fun writeOriginal(media: CameraMediaReference, sink: CameraMediaSink): Long
    suspend fun writeCompressed(media: CameraMediaReference, sink: CameraMediaSink): Long
    suspend fun close(reason: String)
}
```

`capabilities` 明确表示 RAW、HEIF、视频、压缩下载、高清预览、流式写入和可恢复读取是否支持。上层不通过异常猜能力。

### 5.6 `CameraCatalogRuntime`

- Gallery 与快速下载共用的唯一 Catalog 查询能力。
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

缩略图和高清预览具有独立 Task、队列、状态和缓存。切换模式保留缓存，但同一时刻只有当前模式可以向命令通道提交媒体读取。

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

- Google Play BillingClient 是商店事实来源。
- 本地只缓存最近一次已验证 entitlement 和宽限信息。
- Runtime 在命令 admission 阶段检查权益。
- 已经开始的文件或批次不会因瞬时 Billing 网络失败被强制破坏；下一次受限操作再重新校验。
- 恢复购买、退款、撤销和离线宽限必须有明确状态。

### 5.10 `LocalProofingRuntime`

- 从 Gallery 创建不可变分享快照，不直接读取正在变化的 Thumbnail Store。
- 为每次分享生成 `proofingSessionID + randomToken`。
- 保存客户收藏、取消收藏和备注回传。
- 摄影师端通过 Flow 实时看到客户选择结果。
- 分享结束、相机会话结束或超时后关闭 Server 并使 token 失效。

## 6. Runtime 状态机

```mermaid
stateDiagram-v2
    [*] --> idle
    idle --> connecting: connect / openUsb
    idle --> recoveryAvailable: persisted batch found
    recoveryAvailable --> recovering: user confirms
    recoveryAvailable --> idle: discard
    connecting --> galleryReady: session established
    connecting --> failed: connection failed
    galleryReady --> catalogLoading: query catalog
    catalogLoading --> galleryReady: snapshot published or query failed
    catalogLoading --> disconnecting: transport lost
    galleryReady --> downloading: submit batch
    downloading --> galleryReady: manual batch completed
    downloading --> disconnecting: completion policy disconnect
    downloading --> stopping: cancel / pause / transport loss
    stopping --> galleryReady: safely stopped, session healthy
    stopping --> recoveryAvailable: session lost, batch persisted
    recovering --> downloading: camera validated and queue rebuilt
    recovering --> recoveryAvailable: recoverable failure
    galleryReady --> disconnecting: user exits
    failed --> disconnecting: terminal cleanup
    disconnecting --> idle: resources released
```

### 6.1 Phase 定义

| Phase | 允许的主要命令 | 禁止行为 |
| --- | --- | --- |
| `idle` | 配对、连接、打开 USB、查看历史 | 媒体读取、下载 |
| `connecting` | 取消连接 | 新建 Catalog/下载 |
| `galleryReady` | Catalog、缩略图、预览、下载、分享、断开 | 第二个物理连接 |
| `catalogLoading` | 取消查询、断开 | 下载进入 lane；必须先等待 Catalog barrier。普通查询失败返回 `galleryReady` 并携带 issue |
| `downloading` | 暂停、取消、查看进度 | 新 Catalog、缩略图、HD 命令 |
| `stopping` | 等待安全停止 | 新批次、导航触发重连 |
| `recoveryAvailable` | 恢复、放弃 | 自动静默连接相机 |
| `recovering` | 取消恢复 | 第二条恢复链或新连接 |
| `disconnecting` | 等待释放 | 任何新媒体任务 |
| `failed` | 重试允许的顶层操作、断开 | 子模块私自恢复 |

### 6.2 终态规则

- 用户主动断开先增加 session generation，再取消并 join 子任务，最后关闭 socket/USB。
- transport EOF、socket reset 或 USB detach 首先 fence 当前 session，后续旧结果不能发布。
- 下载取消必须等待当前物理读取到安全边界并完成临时文件处理后，Runtime 才发布已停止。
- 重复取消、暂停和断开必须幂等，共享同一个终止任务。

## 7. 身份模型

### 7.1 相机身份

```kotlin
data class CameraIdentity(
    val cameraID: String,
    val serialNumber: String?,
    val vendor: String,
    val model: String?,
)
```

- `cameraID` 是本地稳定主键。
- BLE address、SSID、BSSID、USB deviceId 都是 endpoint，不是业务身份。
- endpoint 变化不能生成另一台相机；相机身份不匹配不能复用旧任务。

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
    val storageFingerprint: String?,
    val format: Int,
    val size: Long,
    val captureDate: String,
    val filename: String,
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

`CameraMediaIdentity` 用于数据库、历史、缓存、选片和跨 session 恢复；稳定哈希不包含 session handle。`CameraMediaLocator` 只用于当前物理会话发送命令。恢复连接后必须重新查询 Catalog，以稳定 identity 解析出新 locator；单独 handle 不能用于跨相机或跨 session 去重。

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
  > visible HD preview
  > explicit full-screen preview
  > visible thumbnail
  > ObjectInfo/details
  > speculative prefetch
  > keep-alive
```

`SessionMutationCoordinator` 位于该优先级之外。发生连接 mutation 时，整个媒体 lane 被 fence 并关闭。

### 8.2 Lease

- Download lease 激活前，取消并 join Catalog、Thumbnail、HD 和 Details 已接纳任务。
- Catalog mutation lease 激活时，禁止 Thumbnail、HD 和 Details 插入改变 SearchMode 的命令序列。
- Thumbnail/HD 的取消只取消该 Pipeline，不影响 Runtime 和其他缓存。
- Lease 释放后，只有 identity 仍匹配的 Pipeline 才能恢复。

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
    val createdAt: Instant,
    val items: List<DownloadItem>,
)
```

`origin`：`GALLERY_MANUAL`、`QUICK_DOWNLOAD`、`RECOVERY`。

`completionPolicy`：

- `KEEP_SESSION_AND_RETURN_GALLERY`
- `DISCONNECT_AND_RETURN_HOME`

一个 Runtime 同时最多有一个非终态批次。新批次在旧批次 `active/stopping/recovering` 时被拒绝。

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

- `transferring` 表示相机到 staging/MediaStore pending sink。
- `committing` 表示验证长度、完成 MediaStore pending row 和写入已下载记录。
- 只有 commit 成功才标记 completed。
- 每个状态变化先写 Room，再发布 UI Snapshot；高频字节进度可以节流写库。

### 10.3 保存幂等

- 每个 item 使用稳定 `downloadItemID` 和目标媒体身份。
- MediaStore 写入使用 pending row；提交前记录 uri 和 staging 状态。
- 恢复时先检查已提交媒体、pending row 和完整性，再决定复用、清理或重下。
- 文件名冲突不能作为“已经下载”的唯一证据。
- 下载历史按 `cameraID` 查询，可在 UI 汇总展示，但数据库不能丢失相机维度。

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
| `runtime_session_log` | sessionID、cameraID、transport、phase、started/ended | 诊断和恢复边界 |
| `download_batch` | batchID、cameraID、origin、completionPolicy、state | 批次权威状态 |
| `download_item` | itemID、batchID、media identity、mode、state、bytes | 顺序队列和进度 |
| `download_commit` | itemID、MediaStore uri、pending、verified size | 幂等保存 |
| `downloaded_media` | cameraID、media key、uri、downloadedAt | 已下载范围判断 |
| `proofing_session` | sessionID、token hash、catalog identity、expiresAt | 分享生命周期 |
| `proofing_selection` | proofingSessionID、media key、clientID、state、note | 客户收藏回传 |

设置类数据继续使用 DataStore：当前相机、相册筛选、快速下载规则、下载目录和 Billing 最近状态。任务和关系数据使用 Room，不用 SharedPreferences 字符串编码。

### 11.2 恢复流程

```text
App/Service 创建
  -> Room 查找 recoverable batch
  -> Runtime 发布 recoveryAvailable
  -> 用户确认恢复
  -> 校验 entitlement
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

## 12. 快速下载

```mermaid
sequenceDiagram
    participant UI as Home UI
    participant RT as CameraSessionRuntime
    participant QD as QuickDownloadUseCase
    participant CQ as CatalogQueryEngine
    participant DL as DownloadRuntime

    UI->>RT: startQuickDownload(rule)
    RT->>RT: entitlement admission
    RT->>RT: connect selected camera
    RT->>QD: execute(rule, session identity)
    QD->>CQ: query immutable catalog
    CQ-->>QD: validated snapshot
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

## 13. Google Play Billing 与权限准入

### 13.1 权益模型

```kotlin
sealed interface EntitlementState {
    data object Unknown : EntitlementState
    data class Trial(val expiresAt: Instant) : EntitlementState
    data class Active(val productID: String, val verifiedAt: Instant) : EntitlementState
    data class Grace(val until: Instant) : EntitlementState
    data class Inactive(val reason: String) : EntitlementState
}
```

- Release 不再以构建时间常量作为正式付费判断。
- BillingClient 查询 purchases、acknowledgement 和 product details。
- entitlement admission 至少覆盖连接、下载、现场选片等付费能力。
- Billing 网络不可用时按最近一次验证时间和明确宽限策略处理。
- 收到撤销后不破坏正在 commit 的文件；完成安全边界后禁止下一受限操作。
- UI 只展示 entitlement snapshot，不自行计算是否可用。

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
GET    /api/session
GET    /api/photos
GET    /preview/{mediaKey}.jpg
PUT    /api/selections/{mediaKey}
DELETE /api/selections/{mediaKey}
GET    /api/selections
```

选择写入 Room，并通过 Runtime snapshot 回传摄影师 UI。每个客户拥有随机 `clientID`，可以汇总或区分多位客户。

### 14.3 安全边界

- token 使用高熵随机值，数据库只存 hash。
- Server 只绑定 Runtime 明确选择的网络地址。
- 不使用全局 `Access-Control-Allow-Origin: *`；同源页面不需要开放任意来源。
- 请求体、并发数、预览大小和速率有上限。
- 分享页禁止读取原图，只提供受控预览。
- 分享结束、过期或相机会话身份失效后 token 立即不可用。

## 15. 有线导入终态

### 15.1 能力边界

`UsbMediaSession` 实现与 Wi-Fi 相同的上层 Catalog/Download 能力，但保留 USB 特性：

- USB permission 和 device attach/detach 由 `SessionMutationCoordinator` 管理。
- 使用稳定设备身份映射到 `cameraID`；Android 临时 deviceId 不是业务身份。
- MTP 操作在专用串行 executor 上运行。
- 大文件禁止 `MtpDevice.getObject()` 整体进入 ByteArray。

### 15.2 流式导入

优先顺序：

1. 使用 `MtpDevice.importFile(handle, ParcelFileDescriptor)` 直接写入 staging/MediaStore sink。
2. 若设备或 API 路径不可靠，使用自有 USB/PTP bulk reader 分块写入 sink。
3. 不允许以提高阈值方式继续扩大整文件内存读取。

首版 USB 下载以原图为必选能力；压缩下载、厂商高清预览按 capabilities 明确开放，不做假兼容。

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
```

原则：

- 错误携带 stage、session identity、commandID 和证据。
- BLE/Wi-Fi/PTP/USB/MediaStore/Billing 错误不能统一变成一个字符串。
- 子模块只返回领域错误；是否重试、恢复、断开或提示用户由 Runtime 决定。
- recoverable 与 terminal 必须明确，不能无限自动重试。

## 17. 日志与可观测性

每条结构化事件至少包含：

```text
timestamp
runtimeInstanceID
cameraID
sessionID
sessionGeneration
transport
runtimePhase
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
│   ├── CameraMediaSession.kt
│   ├── CameraMediaCommandLane.kt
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
│   └── MediaStoreSink.kt
├── persistence
│   ├── CamTransferDatabase.kt
│   ├── dao/
│   └── entity/
├── quickdownload/QuickDownloadUseCase.kt
├── proofing/LocalProofingRuntime.kt
├── entitlement/EntitlementRepository.kt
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

## 20. 落地阶段

虽然不兼容旧架构，实施仍按可验证的垂直阶段推进；任何运行版本只允许一条实际 Owner 链，不做长期双轨。

### 阶段 0：工程门禁

- 引入 Room、DataStore、Lifecycle Service 和 Billing 依赖。
- 修复 `lintDebug` 全部 error。
- 建立结构化日志和 Fake Transport 测试框架。

### 阶段 1：Runtime 骨架与无线 Gallery 切换

- 建立 Service、Runtime、Mutation Coordinator、Media Session 和 Lane。
- 把现有稳定无线连接与 Gallery 协议能力接入 Adapter。
- Compose/ViewModel 改为 Runtime Client。
- 删除旧页面连接所有权。

### 阶段 2：下载与持久恢复

- 建立 Room Journal、DownloadRuntime 和 MediaStore pending commit。
- 手动下载切换到唯一队列。
- 完成暂停、取消、断线和进程重建恢复。
- 删除旧 TransferService/DownloadedFileStore。

### 阶段 3：共享 Catalog 与快速下载

- 抽出 CatalogQueryEngine/FilterEngine。
- Gallery 和快速下载使用同一查询领域实现。
- 完成两种 completion policy。

### 阶段 4：Billing 与现场选片

- 接入 Play Billing 和 entitlement admission。
- 增加客户收藏回传、分享快照和安全限制。

### 阶段 5：USB 流式导入

- 接入 UsbMediaSession。
- 以 ParcelFileDescriptor 或 bulk reader 替换大文件 ByteArray。
- 完成 USB detach、恢复提示和内存验收。

### 阶段 6：终态清理

- 删除所有旧 Owner、兼容桥和未使用接口。
- 更新 Android 当前执行文档。
- 完成全量自动化与真机验收。

## 21. 测试策略

### 21.1 单元测试

- Runtime Reducer 的全部合法和非法状态转换。
- generation/session/catalog identity fencing。
- CommandLane 优先级、exclusive lease、公平性和取消 drain。
- Download batch/item 状态机和幂等提交。
- Room 重建和恢复选择。
- cameraID 维度的历史、缓存和未下载筛选。
- Gallery/快速下载共享 FilterEngine 的完全一致性。
- HEIF/RAW 降级查询完整性。
- entitlement admission 和宽限策略。
- Proofing token、收藏回传和过期。

### 21.2 集成测试

使用 Fake Wi-Fi PTP/USB Session 验证：

- 连接成功后只创建一个 lane。
- Catalog、缩略图、HD 和下载不会物理并发。
- 下载开始前 Gallery 请求全部 cancel-and-join。
- socket loss 后旧结果不能污染新 session。
- 进程重建后恢复到新 sessionID 并从未完成文件继续。
- 快速下载不安装 Gallery Catalog。
- USB 大文件不进入单个 ByteArray。

### 21.3 Android 仪器测试

- Activity 重建、导航和 ViewModel 重建不影响 Runtime。
- Service bind/unbind 与通知动作。
- Android 29、33、35 权限和前台 Service 行为。
- 进程被系统杀死后的 recoveryAvailable 展示。
- MediaStore pending row 的成功、失败和孤儿清理。
- Billing purchase、restore、offline、refund/revoke 状态。

### 21.4 真机与相机验收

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

不能把编译、安装、旧日志或 `0 tests` 当作上述场景证明。

## 22. 终态验收标准

### 架构

- 搜索代码只能找到一个 Runtime Owner、一个活动下载 Owner。
- Activity/ViewModel/Composable 不直接调用 PTP、MTP、BLE、WifiNetworkSpecifier 或文件下载接口。
- 所有媒体命令通过活动 session 的 command lane。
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

### 证据

- 自动化测试报告记录实际测试数和失败数。
- 真机日志包含 cameraID、sessionID、generation、commandID 和 batchID。
- 大文件测试记录实际文件大小、完整性、耗时和峰值内存。
- Billing 和现场选片分别保留可重复的验收步骤和结果。

## 23. 最终决策

Android 终态不是复制 iOS 类名，而是采用相同的正确所有权原则，并按 Android 平台约束实现：

- Service 托管，Runtime 决策。
- Session mutation 与媒体 command lane 分层。
- 一个活动会话、一个媒体 lane、一个下载 Owner。
- Room 保存任务事实，DataStore 保存设置。
- 恢复到新 session，不伪装旧连接仍存在。
- Wi-Fi 和 USB 统一能力，不统一协议细节。
- UI 无权直接编排物理相机操作。

这套架构作为 Android 后续功能开发和重构的唯一目标版本。
