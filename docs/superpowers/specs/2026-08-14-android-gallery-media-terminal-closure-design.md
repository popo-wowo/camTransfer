# Android Gallery、Preview、Download 与 Quick Download 终态优化设计

日期：2026-08-14

状态：严格 review 后修订；本版替代 `75c3dc53f1d1` 中的初稿，旧 implementation plan 继续废弃

## 1. 设计结论

本次优化不是把 iOS Swift 文件翻译成 Kotlin，也不是重新发明一套 Android 媒体架构。目标是理解并继承 iOS 已验证的架构思想，再根据 Kotlin coroutine、Compose、Android Service 和 MediaStore 的平台约束实现更严格的状态与恢复语义。

最终结构遵循以下原则：

1. 全局只有一个 App-level `CameraSessionRuntime`，它是相机会话生命周期、authoritative `ExecutionState`、session/generation fence 和下载 admission 的唯一 owner。
2. 每个领域只有一个 owner：一个 Catalog owner、一个 GallerySession、一个 Thumbnail pipeline、一个 HD Preview pipeline、一个 Download runtime、一个物理 CommandLane。
3. “全局唯一”不等于巨型类。Runtime 决定状态和 admission；领域模块只处理自己的任务、缓存和状态，不复制其他模块的规则。
4. Prepared Session 完成 ownership transfer 后，所有 media PTP I/O 最终进入同一 CommandLane。同一时刻只能执行一个物理命令；HD、Thumbnail、Catalog 和 Download 不存在旁路 gateway。BLE、Wi-Fi 和 PTP INIT 仍由 connection Orchestrator 的 attempt-local primitive 执行。
5. Manual、Quick、Recovery 下载统一转换为 `CameraDownloadSubmission`，进入同一个 Download owner。
6. Quick Download 复用 Catalog Query、Filter、admission 和 Download runtime，但使用 ephemeral 查询结果，不安装、不覆盖 Gallery Catalog。
7. Catalog membership identity、metadata revision、encoded payload 和 decoded image 是四种不同事实，禁止互相替代。
8. 所有连接和媒体能力保持动态，由 session-local compatibility facts 和 Plan Resolver 决定，禁止在 Gallery/Download 主链写死 X-T5 或任何单机型路径。
9. 自动化测试、APK 构建和手机安装不能冒充真实相机证明。Catalog、筛选、Thumbnail、HD、Quick 和 Download 必须分别保留真机日志证据。

## 2. 当前问题与证据边界

本轮真机日志已经证明：

- BLE、Wi-Fi、PTP 和 Catalog 主链能够成功，最新会话读取到 2435 个 handles；
- Thumbnail 大部分请求成功，但同一热点 handle 被重复读取 3–6 次；
- HD Preview 能收到 0.5–4.6 MB JPEG，但 Thumbnail 与 HD 逻辑任务仍会交替争抢物理 lane；
- 原图下载已从相机完整收到 22,662,596 bytes，但失败发生在 MediaStore commit/readback；
- 完整 pending 文件仍存在，因此不能把该故障归因为相机传输失败；
- MIUI 后续停止 `CameraRuntimeService`，不是上述 commit 失败的直接原因，但属于长期浏览和恢复下载的生命周期风险。

尚未证明：

- 所有支持机型上的 JPG/RAW/HEIF/VIDEO 查询语义；
- Thumbnail、HD Preview、Manual Download、Quick Download 在真实相机上的完整互斥矩阵；
- MIUI MediaStore commit/readback 修复后的稳定性；
- Android 前后台切换和进程重建后的下载恢复。

因此本文是终态设计基线，不是“真实相机全部验证完成”的声明。

## 3. 从 iOS 继承的设计思想

iOS live implementation 提供以下权威原则：

- `CameraSessionRuntime` 是唯一 session/download owner；
- `CameraCatalogQueryEngine` 为 Gallery 和 Quick Download 提供共享查询能力；
- `CameraCatalogAccessGate` 用 owner lease 防止两个 Catalog 查询同时占用相机；
- `CameraGallerySession` 协调 Catalog、Thumbnail 和 HD Preview 子任务；
- `CameraGalleryCatalogRuntime` 是 Gallery Catalog generation、安装和发布的唯一 owner；
- Thumbnail 与 HD Preview 拥有独立任务、缓存和失败状态，但共享一个物理 CommandLane；
- Download admission 在开始下载前 suspend 并 join Gallery child work；
- Quick Download 通过 ephemeral query 产生 `CameraDownloadSubmission`，不读取或污染 Gallery presentation；
- Manual、Quick、Recovery 进入同一个下载提交入口。

Android 不复制 iOS 的具体类大小、布尔字段组合或 UIKit 生命周期。Android 在保持上述边界不变的前提下强化：

1. 用 sealed `ExecutionState` 代替互相依赖的布尔字段；
2. 用带身份的 admission lease 代替容易失配的裸 suspension counter；
3. 明确区分 Catalog identity 和 metadata revision；
4. 明确区分 encoded receive 与 decoded ready；
5. 为 MediaStore 增加可恢复 commit/reconcile 事务。

## 4. Owner 与模块边界

```text
CameraSessionRuntime
├── CameraConnectionOrchestrator
│   └── BLE / Wi-Fi / PTP Protocol Engine + dynamic Plan Resolver
├── CameraCatalogQueryEngine
│   └── shared query plans, membership cache, owner lease
├── CameraGallerySession
│   ├── CameraGalleryCatalogRuntime
│   ├── CameraGalleryThumbnailPipeline
│   ├── CameraGalleryHDPreviewPipeline
│   └── CameraGalleryDecodeRuntime
├── CameraDownloadRuntime
│   ├── Download journal / recovery
│   ├── TransferModeCoordinator
│   └── MediaStoreDownloadSink
└── ActiveCameraSession
    └── CameraMediaScheduler
        └── single physical PTP CommandLane

QuickDownloadUseCase
└── rule -> shared Query/Filter -> CameraDownloadSubmission
```

职责约束：

- `CameraSessionRuntime`：接受用户 intent，维护唯一 `ExecutionState`，决定 admission、路由、session termination 和 generation fence。
- `CameraCatalogQueryEngine`：根据动态 query plan 读取 membership，缓存 session-local membership，返回不可变 resolution；它不安装 Gallery presentation。
- `CameraGalleryCatalogRuntime`：唯一安装、替换和发布 Gallery Catalog；metadata enrichment 只能更新 revision。
- `CameraGalleryThumbnailPipeline`：唯一 Thumbnail task/cache owner。
- `CameraGalleryHDPreviewPipeline`：唯一 HD task/cache/focus owner。
- `CameraGalleryDecodeRuntime`：后台 target decode、decode cancellation、decoded cache 和 decode diagnostics。
- `CameraDownloadRuntime`：唯一 batch/item/progress/recovery owner。
- `CameraMediaScheduler`：只负责优先级、命令串行和安全取消边界，不拥有业务状态。
- UI/ViewModel：只提交 intent 和渲染不可变 StateFlow；不得直接持有 PTP gateway、Catalog generation 或下载协程。

Runtime 必须提供 Gallery media intent API（viewport、HD focus、退出 HD、下载提交），UI 不得再通过
`CameraRuntimeClient.gallerySession` 取得可调用的 `CameraGallerySession`。`GallerySession` 可以作为 Runtime
内部 owner 存在，但不能成为绕过 authoritative `ExecutionState` 和 admission 的第二个命令入口。
该 API 命名为 session/catalog-bound `CameraGalleryIntentGateway`，每次调用都校验当前 Runtime phase、
session fence、Catalog identity 和 admission lease。

禁止新增第二个 Catalog coordinator、Download manager、Quick Download executor、PTP lane 或 UI-owned camera coroutine。

## 5. 唯一 ExecutionState

Runtime 必须以一个 sealed state 表达当前权威执行阶段，不能再依赖多个布尔字段推导状态：

```kotlin
sealed interface CameraExecutionState {
    data object Idle : CameraExecutionState
    data class Connecting(val attempt: ConnectionAttempt) : CameraExecutionState
    data class SessionPrepared(val session: CameraSessionIdentity) : CameraExecutionState
    data class CatalogLoading(val context: CatalogExecutionContext) : CameraExecutionState
    data class GalleryReady(val context: GalleryExecutionContext) : CameraExecutionState
    data class QuickQuerying(val context: QuickDownloadExecutionContext) : CameraExecutionState
    data class DownloadAdmitting(val submission: CameraDownloadSubmission) : CameraExecutionState
    data class Downloading(val batch: CameraDownloadBatchIdentity) : CameraExecutionState
    data class Recovering(val recovery: CameraRecoveryContext) : CameraExecutionState
    data class Terminating(val reason: CameraTerminationReason) : CameraExecutionState
    data class Failed(val failure: CameraRuntimeFailure) : CameraExecutionState
}
```

各 context 只携带本阶段权威字段：`GalleryExecutionContext` 必须包含 `sessionFence + catalogIdentity + mode`；
`QuickDownloadExecutionContext` 必须包含 `sessionFence + cameraID + rule + priorGalleryIdentity + completionPolicy`；
`CameraDownloadBatchIdentity` 必须包含 persisted batch identity、`rootOrigin + attemptKind + completionPolicy +
sessionFence`；`CameraRecoveryContext` 必须包含 persisted batch identity、recovery kind、root origin 和可选的
新 session fence。连接 Orchestrator 的
`CameraConnectionExecutionState` 只是一轮 attempt 的 evidence ledger；只有 Runtime
`CameraExecutionState` 可以驱动 UI、admission、Service 和导航 effect。

每次状态转换必须由 Runtime reducer/transition API 完成，并同时校验：

```text
sessionID
sessionGeneration
command origin
expected current state
transport health
```

UI 的“已连接”“可进入相册”“取消连接”等展示全部从该状态投影，禁止 ViewModel 另外维护一份连接真相。这直接解决“相机会话已连接但按钮仍显示取消连接”“过一会才跳相册”等状态不一致问题。

## 6. Hierarchical admission，而不是第二个总 owner

Android 不新增一个与 Runtime 竞争的万能总 owner。现有 session-local
`CameraMediaOperationArbiter` 保留为 `CameraSessionRuntime` 下属的 lease/admission 机制；它不能拥有
业务状态，也不能独立决定 Runtime phase。Admission 是 `CameraSessionRuntime` 权威状态转换的一部分，
各领域 owner 通过身份化 lease 协作。

```kotlin
data class CameraMediaAdmissionLease(
    val leaseID: UUID,
    val sessionID: UUID,
    val sessionGeneration: Long,
    val owner: CameraMediaOwner,
    val kind: CameraMediaAdmissionKind,
)
```

Lease 只代表被 Runtime 接纳的能力，不拥有业务状态。每个 admitted gateway 在入队前和真正执行前都校验 lease。session/generation 改变、Runtime terminating 或 lease 被撤销后，旧请求立即失效。

从 `DownloadAdmitting` 或 Catalog replacement admission 开始，Runtime 先关闭对应 UI intent admission，
再 suspend-and-join child work，最后发放 exclusive lease。这样即使 Compose 在状态切换期间重组，也不能
通过旧 `GallerySession` 引用提交新的相机请求。

### 6.1 Browse 模式

```text
Thumbnail mode
  -> Thumbnail camera worker active
  -> HD camera worker inactive
  -> metadata 仅在无可见图片请求时使用低优先级空档

HD mode
  -> suspendAndJoin Thumbnail + metadata
  -> HD current / next / previous worker active
```

模式切换只能通过 Runtime `transitionGalleryMode(intent)`：先关闭旧 mode intent admission，随后由 Runtime
join 它持有的 metadata job，并命令 `CameraGallerySession` join Thumbnail/HD child work，最后发放新 mode
lease。`CameraGallerySession.activateHighDefinitionFocus()` 不能单独完成权威 mode 切换。

2026-10-26 验收修订：HD LIST 使用当前可见 handle 的有序、去重集合；FULLSCREEN 使用 pager 当前排序及
筛选结果中的 previous/current/next，最多三项。UI 仅提交 handle intent，Runtime 校验当前 Catalog membership
并生成 media focus，禁止用原始 Catalog 邻居替代用户实际下一页。下载释放时按原 mode 恢复 child pipeline；
所有 metadata 重启入口统一检查 THUMBNAILS，terminal routing 不得绕过此约束。

### 6.2 Catalog replacement

```text
submit new filter / reload
  -> close old identity's new camera-intent admission; retain previous presentation
  -> suspendAndJoin Thumbnail / HD / metadata
  -> acquire Catalog query owner lease
  -> execute dynamic query plan
  -> validate and install immutable membership snapshot
  -> only now advance Gallery generation/snapshotID
  -> publish GalleryReady
  -> resume latest viewport only
```

query 失败或取消时恢复 previous Gallery identity 的 intent admission 和 presentation；因为安装没有发生，
generation/snapshotID 保持不变。previous presentation 的缓存展示不等于允许 stale camera request，恢复前仍需
校验 session/transport health。

### 6.3 Download exclusive admission

```text
submit CameraDownloadSubmission
  -> Runtime enters DownloadAdmitting
  -> freeze new Gallery camera intents
  -> GallerySession suspendAndJoin Thumbnail / HD / metadata
  -> drain current PTP command to safe boundary
  -> validate current session/generation
  -> hydrate missing authoritative identity
  -> persist batch intent
  -> Runtime enters Downloading
  -> execute batch through single CommandLane
  -> finalize or safely cancel
  -> release admission
  -> resume latest Gallery mode or follow completion policy
```

从 `DownloadAdmitting` 开始到 lease 释放之间，不允许任何新的 Thumbnail、HD、metadata 或 Catalog camera request。内存/磁盘缓存仍可展示，UI 进度仍可更新。

## 7. Catalog query identity、Gallery identity、metadata revision 与筛选

相机查询尝试和已安装 Gallery membership 使用不同 identity：

```kotlin
data class CameraCatalogQueryIdentity(
    val cameraID: String,
    val sessionID: UUID,
    val queryID: UUID,
    val queryFingerprint: String,
)

data class CameraCatalogResolution(
    val queryIdentity: CameraCatalogQueryIdentity,
    val media: List<CameraMediaReference>,
    val kind: CatalogResolutionKind, // AUTHORITATIVE 或 EPHEMERAL
)
```

Quick Download 的 ephemeral query 只能产生 `CameraCatalogResolution`；它不得递增 Gallery generation，
不得分配或替换 Gallery `snapshotID`，也不得成为 Gallery current identity。

Catalog identity 只描述成员关系和顺序：

```kotlin
data class CameraCatalogIdentity(
    val cameraID: String,
    val sessionID: UUID,
    val generation: Long,
    val snapshotID: UUID,
)
```

定义：

- `sessionID`：建立新的物理相机会话时改变，复用现有 `CameraSessionIdentity.sessionID`；
- `generation`：`CameraGalleryCatalogRuntime` 成功安装新的 Gallery membership 时改变；
- `snapshotID`：该 generation 成功安装的不可变 Gallery membership snapshot；
- `metadataRevision`：同一 snapshot 上 filename、format、size、captureDate 等详情补全次数。

metadata expansion 每完成一批对象只能递增 `metadataRevision`，不能生成新 `snapshotID`。只有以下事件可以改变 snapshot identity：

- 新 session；
- 用户提交改变 membership 的格式筛选；
- 显式 reload；
- 相机目录事实改变并完成新的权威查询；
- transport loss 后重新建立 Catalog。

失败或取消的 query、Quick ephemeral query、metadata hydration 都不能改变 Gallery identity。

Thumbnail/HD encoded cache 的稳定 key 是：

```text
cameraID + sessionID + handle + mediaVariant
```

Catalog publication 仍携带 generation/snapshot fence；metadata revision 不得使相同 handle 的图片字节缓存失效。

### 7.1 动态 Query/Filter

`CameraCatalogQueryEngine` 根据 session-local capability facts 选择：

```text
AllCatalog
ExactFormats
SubtractBaseline
Unsupported(unresolvedFacts)
```

主链禁止根据 model name 写死 query。事实不足时必须 fail closed 或使用已证明正确的通用计划。

每个媒体格式必须携带 evidence：

- `RESOLVED`：来自权威 ObjectInfo；
- `HINTED`：来自该协议族已证明可靠的 Catalog hint；
- `UNKNOWN`：placeholder、缺失或冲突。

JPG 筛选不能把 `UNKNOWN` 当 JPG。筛选结果必须同时报告 input、resolved、hinted、unknown 和 output 数量。metadata hydration 后在同一 snapshot 上重新投影，不重新读取已经稳定的 Thumbnail。

## 8. Thumbnail 终态

`CameraGalleryThumbnailPipeline` 只接受 viewport intent：

```text
submitViewport(handles, viewportRevision, expectedCatalogIdentity)
```

它负责：

- latest viewport wins；
- handle single-flight；
- encoded cache hit / pending / failed 分类；
- retryable content failure 与 terminal transport failure 区分；
- suspend、cancel-and-join、resume latest viewport；
- stale catalog/session publication fence；
- 不因 Compose recomposition 重复请求相同 handle。

Compose `LazyGrid` callback 只能提交 viewport。metadata 更新、列表重组或 recomposition 不能直接 launch camera coroutine。

成功条件必须是：

```text
PTP payload complete
-> encoded validator success
-> background decode success
-> publication fence success
-> DecodedReady
```

仅收到 ByteArray 不能发布 UI `Loaded`。人工追加 marker、decoder 容错成功或其他 normalization 都不能把
`EncodedIncomplete` 改成 encoded complete，也不能进入正常 `DecodedReady` 或正式 encoded cache。若产品需要
诊断性容错展示，只能发布独立 `DegradedDecoded` 状态，保留原始 bytes/完整性结论并禁止作为下载或正常预览
成功证据。受保护 WIP 中仅按 64 KiB 阈值补 EOI 的实现不得迁移。

## 9. HD Preview 与大图入口

HD pipeline 拥有独立的：

```text
focus
priority plan
loading handles
loaded handles
failed handles
encoded cache
decoded cache
load task
decode task
```

优先级：

```text
fullscreen: current -> next -> previous
list: visible -> below -> above
```

进入 HD 前必须 `suspendAndJoin` Thumbnail/metadata。退出 HD 后恢复最新 Thumbnail viewport，不重放旧 viewport。

从 Thumbnail 网格打开大图时：

1. 立即展示已有 Thumbnail；
2. current handle 获得最高 HD 优先级；
3. current 解码成功后替换 Thumbnail；
4. next/previous 只作为有界预取；
5. metadata 更新不能取消 current focus；
6. 滑动到相邻项时复用已预取 encoded/decoded cache。

HD encoded receive、decode 和 UI ready 必须是不同状态。decode null、图片不完整、OOM/内存压力和 transport loss 分别记录，不能统一显示 placeholder 后静默失败。

## 10. Quick Download 完整产品与架构流程

Android 交互完全对齐 iOS：

- 相机卡片同时提供“快速下载”和“进入相册”；
- 首次点击“快速下载”进入参数页；
- 用户点击“开始下载”时保存并启用规则，然后立即连接和执行；
- 后续点击直接复用上次规则；
- 保留独立“快速下载参数”入口，该入口只保存规则，不自动连接或下载。

Quick Download rule 是 App-global persisted rule，并具有独立 `configured` 事实；默认值不代表用户已经完成
首次配置。入口 intent 固定为：

```text
ConfigureAndStart(cameraID)
StartSaved(cameraID)
SaveOnly(rule)
```

`ConfigureAndStart` 保存成功后继续使用最初点击卡片的 `cameraID`，不能重新读取可能已经变化的 selection。
Runtime 产生单次 navigation destination effect；Compose/ViewModel 不自行推断连接、下载或返回页面。

默认规则：

```text
JPG
全部日期
未下载
原图
完成后断开并返回首页
```

执行链：

```text
QuickDownloadUseCase
-> load persisted rule
-> Runtime establishes or reuses healthy session
-> Runtime enters QuickQuerying
-> shared CameraCatalogQueryEngine.resolve(owner = QuickDownload)
-> shared CameraFilterEngine projection
-> ephemeral CameraCatalogResolution
-> targeted identity hydration for matched items
-> CameraDownloadSubmission(origin = QUICK_DOWNLOAD)
-> Runtime unified download admission
-> CameraDownloadRuntime
```

Quick Download 不得：

- 安装 Gallery Catalog；
- 读取 Gallery 当前 filter/presentation；
- 修改 Gallery 保存的筛选和排序；
- 创建自己的 Download runtime、journal、MediaStore sink 或 CommandLane；
- 在无匹配或失败时留下半连接、半暂停状态。

Completion policy 与 outcome routing：

- `DISCONNECT_TO_HOME`：成功、无匹配、query/transfer/commit 失败时安全结束任务、终止 session、回首页；
- `RETURN_TO_GALLERY`：成功、无匹配或失败时丢弃 ephemeral result，保持健康 session，加载 Gallery 自己保存的 filter 和 Catalog，再进入相册；
- 用户主动取消：无论原 submission completion policy 是什么，都覆盖为 `RETURN_TO_GALLERY`，与 iOS live
  `stopDownloadAndWait()` 一致；若 transport 已 terminal，先发布 failure，再回首页，不伪造 Gallery 可恢复；
- 系统终止或进程死亡：不直接套用 UI completion policy，持久化 recovery intent，下一次进程启动进入
  `LocalCommitRecovering` 自动执行 local-only reconcile；只有 staging 不完整、必须重新连接相机时才发布
  `CameraTransferRecoveryRequired`，默认等待用户明确确认后再连接。

Runtime 必须对 `success / no-match / query-failure / admission-failure / transfer-failure / commit-failure /
user-cancel / system-stop` 给出完整路由矩阵，不能只在 Completed 分支处理 completion policy。

## 11. Manual、Quick、Recovery 统一下载

所有入口统一构造：

```kotlin
data class CameraDownloadSubmission(
    val submissionID: UUID,
    val rootOrigin: DownloadBatchOrigin,
    val attemptKind: DownloadAttemptKind,
    val requests: List<CameraDownloadRequest>,
    val completionPolicy: CameraDownloadCompletionPolicy,
    val sessionFence: CameraSessionFence?,
)
```

`sessionFence` 仅在需要相机 I/O 的 NORMAL/RECOVERY attempt 中必填；local-only commit reconcile 必须为 null，
从而不能意外访问旧 session locator。

唯一入口为：

```text
submitDownload(CameraDownloadSubmission)
-> validate/admit
-> NORMAL: validate current session locator and fresh ObjectInfo
-> RECOVERY: resolve and validate stable media identity in the new session
-> persist rootOrigin + attemptKind(NORMAL|RECOVERY) + completion route
-> execute transfer or local commit reconcile
-> routeTerminalOutcome
```

Manual、Quick 和 Recovery 不得各自绕过该入口构造并直接执行 `DownloadBatchRequest`。

2026-10-26 真机验收修订：普通下载不要求相机提供 persistent UID 或可验证的 storage/path 身份。
`CameraDownloadRequest` 同时携带本次 locator 和已刷新 identity；NORMAL 必须校验目标 session/generation、
cameraID、locator 和 hydrated identity 一致，不得把 ATTRIBUTE_CANDIDATE 伪装为稳定身份。
批内 session-only identity 可以持久化以记录当前传输及本地 commit；其 stableMediaKey 为 null，
不具备跨会话自动恢复或跨会话已下载历史资格。RECOVERY 仍必须使用稳定身份重新定位；完整 staging
优先执行不访问相机的 local commit reconcile，不得因普通下载放宽了入口就恢复旧 handle。

session-local handle 只能是本次 attempt locator。存在 recoverable batch 时，新 submission
必须拒绝、先 reconcile，或等待用户明确 discard；禁止为了开始新下载而隐式删除旧 staging/commit 证据。

统一流程：

```text
submission
-> exclusive admission
-> NORMAL session locator validation / RECOVERY stable identity validation
-> persist batch + items
-> per-item transfer mode preparation
-> fresh ObjectInfo / expected bytes
-> sequential transfer
-> pending-file verification
-> MediaStore commit
-> authoritative readback
-> completed or recoverable failure
```

Download owner 持有 batch/item/progress/retry/cancel/recovery。UI 只能发 `SubmitDownload`、`CancelDownload`、`RetryDownload` intent。

Pause 与 Cancel 分离：

- `Pause`：在安全 chunk/command boundary 停止，保留 batch、完整 staging 和 recovery intent；
- `Cancel`：终态并执行用户取消路由，清理未完成 staging 必须 journaled；已经传输完整或进入 recoverable
  commit 的证据不能删除；
- 在真实协议证明 offset/range resume 前，`bytesTransferred` 只作为诊断；重新从相机恢复必须从对象起点读取，
  不能宣称字节级断点续传。

两者都必须 reset transfer mode、释放 admission；Cancel 不是 transport loss。

## 12. Android MediaStore commit/reconcile

下载传输成功和系统媒体库保存成功是两个独立阶段。每个 item 必须持久化：

```text
TRANSFER_STARTED
TRANSFER_RECEIVING
TRANSFER_VERIFIED
COMMIT_STARTED
COMMIT_PUBLISHED
READBACK_VERIFIED
COMPLETED
FAILED_RECOVERABLE / FAILED_TERMINAL
```

写入策略：

```text
image/jpeg, image/heif, recognized image RAW MIME -> MediaStore.Images
video/*                                      -> MediaStore.Video
unknown / non-image binary                   -> MediaStore.Downloads
```

流程：

1. 先写 App-owned durable staging file（`filesDir` 下的受管目录，禁止使用普通 cache）；MediaStore pending row 不能替代唯一恢复副本；
2. 校验 transferred bytes、expected bytes 和可用的内容完整性；
3. 创建 MediaStore pending row，并在开始 copy 前持久化 provider URI；
4. copy/stream 到 provider；
5. flush/close；
6. 更新 `IS_PENDING=0`；
7. 重新按 URI readback `IS_PENDING`、size、MIME、display name；
8. readback 成功后删除 App-owned staging file 并标记 `COMPLETED`。

App staging 到 provider 的大文件 copy 可取消，取消后保留 App staging、provider URI 和已写入状态供 reconcile；
只有 `IS_PENDING=0` publish、紧随其后的 readback 与 journal 状态落盘属于短的 non-cancellable critical
section。NonCancellable 只解决协程取消，不替代 crash/process-death reconcile。用户取消可以停止后续 item，
但不能在 publish 与 journal/readback 之间留下无归属成功文件。recognized RAF 使用
`image/x-fuji-raf` 并进入 `MediaStore.Images`；无法识别为 image 的 RAW/二进制才进入 Downloads。

任一步骤失败必须保存：exception class、message、provider URI、update count、expected/actual bytes、staging path 和 commit stage。完整 staging 文件不得因 recoverable commit 失败被删除。

启动或恢复时运行 reconcile：

- MediaStore row 已完整：补记 completed 并清理 staging；
- row 存在但仍 pending/size 不一致：重试 publish/readback；
- row 不存在但 staging 完整：重新 commit，不重新从相机下载；
- staging 不完整且 session 可恢复：进入 camera transfer recovery；
- 无法证明完整：保留证据并标记 recoverable/terminal，禁止假成功。

reconcile local-first：进程重建后先检查 App staging、已持久化 provider URI 和 readback，不先连接相机；只有
staging 不完整且确实需要重新传输时，才建立新的 session/generation 并重新解析 stable identity。禁止恢复旧
socket、PTP transaction ID、CommandLane 或 session fence。

## 13. Service、前后台与 transport loss

只要物理相机会话存在，或处于 Connecting、SessionPrepared、CatalogLoading、GalleryReady、QuickQuerying、
DownloadAdmitting、Downloading、CameraTransferRecovering、Terminating，`CameraRuntimeService` 必须与 Runtime authoritative
state 同步，并在 Android 要求的时限内进入 foreground。`GalleryReady` 不能因为暂时没有下载就撤销前台，
否则 MIUI 可能在 PTP/Wi-Fi 仍被持有时停止 Service。

Recovery 明确分为：

- `RecoveryOfferAvailable`：只发布可恢复事实，不代表正在工作，不单独保持 FGS；
- `LocalCommitRecovering`：不持有相机，前台 App 内可由 bound lifecycle 执行；后台执行使用合法的
  WorkManager 或声明了 `dataSync` 类型的 foreground execution，不能冒用 `connectedDevice`；
- `CameraTransferRecoveryRequired`：只发布 offer，默认等待用户明确确认，不单独保持 FGS；
- `CameraTransferRecovering`：用户确认并建立新物理 session 后使用 `connectedDevice` FGS，并遵守新的 session fence。

Service 被系统停止不能只表现为 UI 卡住。Runtime 必须记录：

```text
SERVICE_STOP_REQUESTED
SERVICE_DESTROYED
PROCESS_RECREATED
ACTIVE_BATCH_RECOVERED
SESSION_FENCE_INVALIDATED
```

所有可能建立 live session、执行 Quick/Download/Recovery/reconcile 的 command，在 dispatch 前都必须确保
started Service。Service 使用 started + bound 双重生命周期；只要存在可恢复 batch 或物理 session就不能依赖
`START_NOT_STICKY` + `onDestroy()` 同步 disconnect 作为唯一语义。cold start 必须先打开 journal并自动执行
`LocalCommitRecovering`；若需要相机才发布 `CameraTransferRecoveryRequired` 并等待用户确认；`onDestroy()` 先失效 fence、持久化 stop cause、关闭 admission，
best-effort cleanup 不能抹掉 recovery 证据。

本设计不承诺 OEM 一定自动重启 Service；最低保证是下次 App 或 Service 创建时执行 local-first recovery。

Transport loss 只由协议/物理层事实触发：PTP EOF、socket reset、fatal command-lane I/O、transfer mode reset terminal failure 或已证明 session terminal 的协议错误。单张图片内容损坏、decode 失败、MediaStore commit 失败不等于 transport loss。

Transport loss 顺序固定为：

```text
close admission + invalidate session/generation fence
-> publish typed TRANSPORT_LOST/Failed（保留 exception class/cause/operation）
-> terminate physical PTP exactly once
-> best-effort cancel-and-join Catalog/Thumbnail/HD/Download child work
-> persist recovery or terminal outcome
```

failure publication 不得等待可能挂起的 cleanup；cleanup 失败只能作为附加诊断，不能覆盖原始 cause。

### 13.1 Dynamic compatibility production policy

production Plan 必须 fail closed：只要当前 barrier 所需的 protocol family、GATT capability、PTP init/query
capability 仍在 `unresolvedFacts`，就不得进入该 barrier。只有 wire primitive 已由 capability facts 明确证明为
通用时，才能使用 generic strategy；model name 既不是放行条件，也不是 Runtime 分支键。

RememberedGallery 不得默认重放 pairing write。仅当当前 Plan 明确判定 authorization barrier 未完成且 pairing
事实允许时才运行 pairing handshake；否则使用 remembered reconnect primitive，事实不足则 fail closed 并提示
重新配对。策略 label 相同不代表 wire 行为已验证，真实机型能力仍按证据矩阵标记。

## 14. 必需诊断事件

每个事件至少包含 `sessionID`、`generation`、`executionState`、`owner`、`handle`（适用时）和 elapsed time：

```text
EXECUTION_STATE_TRANSITION
CATALOG_QUERY_STARTED / RESOLVED / INSTALLED
CATALOG_FORMAT_COUNTS
CATALOG_METADATA_REVISION
MEDIA_ADMISSION_REQUESTED / GRANTED / RELEASED / REJECTED
THUMBNAIL_VIEWPORT_CLASSIFIED
THUMBNAIL_ENCODED_RECEIVED / DECODED_READY / FAILED
HD_FOCUS_CHANGED / ENCODED_RECEIVED / DECODED_READY / FAILED
DOWNLOAD_SUBMISSION_ACCEPTED / REJECTED
DOWNLOAD_ITEM_TRANSFER_VERIFIED
MEDIASTORE_COMMIT_STARTED / PUBLISHED / READBACK / FAILED
QUICK_DOWNLOAD_RULE / MATCHED / NO_MATCH / ROUTED
TRANSPORT_LOST
SERVICE_LIFECYCLE
```

日志必须能回答：谁拥有相机、为什么某请求被允许/拒绝、相机字节是否完整、decode 是否成功、MediaStore 卡在哪一步、迟到结果为何被丢弃。

## 15. TDD 与验收矩阵

### 15.1 自动化测试

必须先写失败测试，再实现：

- sealed ExecutionState 合法/非法转换；
- UI connection state 只来自 Runtime projection；
- Catalog snapshot 在 metadata enrichment 时保持稳定；
- metadata revision 不清空 Thumbnail/HD cache；
- Thumbnail same-handle single-flight；
- Compose 重复 viewport latest-wins；
- HD 激活会 suspend-and-join Thumbnail；
- Fullscreen current/next/previous priority；
- Download admission 阻止全部新 Gallery camera request；
- encoded success 但 decode failure 不发布 Loaded；
- `DegradedDecoded` 不进入正常 decoded/encoded cache，也不发布 Loaded；
- JPG/RAW/HEIF/VIDEO resolved/hinted/unknown 矩阵；
- Manual/Quick/Recovery 共用 submission 和 Download owner；
- Quick ephemeral result 不安装 Gallery Catalog；
- 首次/后续/设置入口的 Quick Download 交互；
- cancel 后按 completion policy 路由；
- terminal outcome matrix 覆盖 Completed、UserCancelled、Paused、NoMatch、QueryFailed、AdmissionRejected、
  FailedRecoverable、FailedTerminal 和 SystemStopped；
- MediaStore Images/Video/Downloads collection routing；
- commit update=0、readback size mismatch、provider exception、重启 reconcile；
- service/process recreation recovery；
- `LocalCommitRecovering` 不使用 `connectedDevice` FGS；
- session/generation stale-result fence；
- content failure 与 transport loss 分类。
- ephemeral query identity 不改变 Gallery generation/snapshotID；
- UI media intent 在 DownloadAdmitting 后被拒绝且不能通过旧 GallerySession 引用旁路；
- user cancel 覆盖 Quick completion policy 并返回 Gallery；
- transport loss 在 cleanup 前发布 typed failure；
- unresolved compatibility facts 和 remembered pairing write 均 fail closed。

### 15.2 构建门禁

```text
targeted unit tests
-> full Android unit tests
-> assembleDebug
-> lintDebug
-> git diff --check
-> APK install
-> app launch + version verification
```

### 15.3 真实相机门禁

每项必须从新安装版本采集日志：

1. BLE discovery/pairing；
2. Wi-Fi join；
3. PTP open；
4. Catalog 总数、日期范围和格式证据；
5. JPG filter 的 input/output/unknown；
6. Thumbnail 滚动、回滚和重复 viewport；
7. Thumbnail 打开大图、current HD 替换和相邻预取；
8. HD list/fullscreen 切换；
9. Manual 原图/压缩下载；
10. Quick Download 首次配置和后续一键执行；
11. 下载期间相机图片请求为 0；
12. MediaStore commit/readback；
13. cancel、断网、恢复和重启 reconcile；
14. 返回 Gallery/Home 的 completion routing。

没有对应日志的项目明确标记“未验证”，不能写“已完成”。

## 16. 实施阶段与现有 WIP 保护

设计批准后，旧 `docs/superpowers/plans/2026-08-14-android-gallery-media-terminal-closure.md` 必须废弃并重新生成 TDD implementation plan，因为旧计划把 `CameraMediaOperationArbiter` 当作独立总 owner；新计划必须保留现有 session-local arbiter，并把它限定为 Runtime 下属的 lease mechanism。

推荐实施顺序：

1. 保护基线、记录现有 15 个 dirty WIP 文件和测试基线；逐文件迁移，禁止整包套用；
2. ExecutionState 与 UI 单一事实源；
3. Catalog identity / metadata revision；
4. GallerySession admission、Thumbnail 和 HD pipeline；
5. encoded/decode 双阶段；
6. unified Download submission 和 Quick Download 完整入口；
7. MediaStore commit/reconcile；
8. foreground service 与 recovery；
9. 全量测试/build/lint/diff-check；
10. 安装小米手机并执行真实相机矩阵。

实施过程中：

- 不得 reset、clean、stash 或覆盖当前 WIP；
- 不修改主工作树及其 iOS dirty WIP；
- 不从头重写现有 Android terminal branch；
- 每项修改必须能追溯到本文目标和失败测试；
- 旧 WIP 中 provider pending-row recovery、RAF collection、缺 EOI normalization 等修改必须逐项按本设计
  复核；保留原始 patch/hash 证据，冲突项不能直接进入生产分支；
- 未经明确授权不得 merge/push main 或上传商店。

## 17. 明确非目标

- 不修改已验证的动态连接主链，除非测试或日志证明它违反唯一 Runtime/ExecutionState；
- 不按某个相机型号新增 Gallery/Download 分支；
- 不让 Quick Download 复用 Gallery UI 状态；
- 不为未来假设建立第二套 scheduler、manager 或抽象层；
- 不把单测、构建、安装或模拟数据描述为真实相机成功。
