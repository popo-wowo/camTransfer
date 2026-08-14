# Android Gallery、Preview、Download 与 Quick Download 终态优化设计

日期：2026-08-14

状态：等待用户 review；批准前不得继续修改生产代码，不得执行旧 implementation plan

## 1. 设计结论

本次优化不是把 iOS Swift 文件翻译成 Kotlin，也不是重新发明一套 Android 媒体架构。目标是理解并继承 iOS 已验证的架构思想，再根据 Kotlin coroutine、Compose、Android Service 和 MediaStore 的平台约束实现更严格的状态与恢复语义。

最终结构遵循以下原则：

1. 全局只有一个 App-level `CameraSessionRuntime`，它是相机会话生命周期、authoritative `ExecutionState`、session/generation fence 和下载 admission 的唯一 owner。
2. 每个领域只有一个 owner：一个 Catalog owner、一个 GallerySession、一个 Thumbnail pipeline、一个 HD Preview pipeline、一个 Download runtime、一个物理 CommandLane。
3. “全局唯一”不等于巨型类。Runtime 决定状态和 admission；领域模块只处理自己的任务、缓存和状态，不复制其他模块的规则。
4. 所有相机物理 I/O 最终进入同一 CommandLane。同一时刻只能执行一个物理命令；HD、Thumbnail、Catalog 和 Download 不存在旁路 gateway。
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

Android 不新增一个与 Runtime 竞争的万能 `CameraMediaOperationArbiter`。Admission 是 `CameraSessionRuntime` 权威状态转换的一部分，各领域 owner 通过身份化 lease 协作。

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

### 6.2 Catalog replacement

```text
submit new filter / reload
  -> fence old catalog generation
  -> suspendAndJoin Thumbnail / HD / metadata
  -> acquire Catalog query owner lease
  -> execute dynamic query plan
  -> validate and install immutable membership snapshot
  -> publish GalleryReady
  -> resume latest viewport only
```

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

## 7. Catalog identity、metadata revision 与筛选

Catalog identity 只描述成员关系和顺序：

```kotlin
data class CameraCatalogIdentity(
    val cameraID: String,
    val sessionEpoch: UUID,
    val generation: Long,
    val snapshotID: UUID,
)
```

定义：

- `sessionEpoch`：建立新的物理相机会话时改变；
- `generation`：提交新的 Catalog membership query 时改变；
- `snapshotID`：该 generation 成功安装的不可变 membership snapshot；
- `metadataRevision`：同一 snapshot 上 filename、format、size、captureDate 等详情补全次数。

metadata expansion 每完成一批对象只能递增 `metadataRevision`，不能生成新 `snapshotID`。只有以下事件可以改变 snapshot identity：

- 新 session；
- 用户提交改变 membership 的格式筛选；
- 显式 reload；
- 相机目录事实改变并完成新的权威查询；
- transport loss 后重新建立 Catalog。

Thumbnail/HD encoded cache 的稳定 key 是：

```text
cameraID + sessionEpoch + handle + mediaVariant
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

仅收到 ByteArray 不能发布 UI `Loaded`。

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

Completion policy：

- `DISCONNECT_TO_HOME`：成功、取消、失败或无匹配都安全结束任务、终止 session、回首页；
- `RETURN_TO_GALLERY`：丢弃 ephemeral result，保持健康 session，加载 Gallery 自己保存的 filter 和 Catalog，再进入相册。

## 11. Manual、Quick、Recovery 统一下载

所有入口统一构造：

```kotlin
data class CameraDownloadSubmission(
    val submissionID: UUID,
    val origin: DownloadBatchOrigin,
    val requests: List<CameraDownloadRequest>,
    val completionPolicy: CameraDownloadCompletionPolicy,
    val sessionFence: CameraSessionFence,
)
```

统一流程：

```text
submission
-> exclusive admission
-> stable identity validation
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

取消必须在安全 chunk/command boundary 完成，持久化已传输字节和恢复信息，reset transfer mode，释放 admission，再按 origin 恢复 Gallery 或断开。取消不是 transport loss。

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
image/jpeg, image/heif -> MediaStore.Images
video/*                -> MediaStore.Video
RAW / unknown          -> MediaStore.Downloads
```

流程：

1. 先写 App-owned pending/staging file；
2. 校验 transferred bytes、expected bytes 和可用的内容完整性；
3. 创建 MediaStore pending row；
4. copy/stream 到 provider；
5. flush/close；
6. 更新 `IS_PENDING=0`；
7. 按 URI readback size、MIME、display name；
8. readback 成功后删除 staging file并标记 `COMPLETED`。

任一步骤失败必须保存：exception class、message、provider URI、update count、expected/actual bytes、staging path 和 commit stage。完整 staging 文件不得因 recoverable commit 失败被删除。

启动或恢复时运行 reconcile：

- MediaStore row 已完整：补记 completed 并清理 staging；
- row 存在但仍 pending/size 不一致：重试 publish/readback；
- row 不存在但 staging 完整：重新 commit，不重新从相机下载；
- staging 不完整且 session 可恢复：进入 camera transfer recovery；
- 无法证明完整：保留证据并标记 recoverable/terminal，禁止假成功。

## 13. Service、前后台与 transport loss

只要处于 Connecting、CatalogLoading、QuickQuerying、DownloadAdmitting、Downloading 或 Recovering，`CameraRuntimeService` 必须与 Runtime authoritative state 同步，并在 Android 要求的时限内进入 foreground。

Service 被系统停止不能只表现为 UI 卡住。Runtime 必须记录：

```text
SERVICE_STOP_REQUESTED
SERVICE_DESTROYED
PROCESS_RECREATED
ACTIVE_BATCH_RECOVERED
SESSION_FENCE_INVALIDATED
```

Transport loss 只由协议/物理层事实触发：PTP EOF、socket reset、fatal command-lane I/O、transfer mode reset terminal failure 或已证明 session terminal 的协议错误。单张图片内容损坏、decode 失败、MediaStore commit 失败不等于 transport loss。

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
- JPG/RAW/HEIF/VIDEO resolved/hinted/unknown 矩阵；
- Manual/Quick/Recovery 共用 submission 和 Download owner；
- Quick ephemeral result 不安装 Gallery Catalog；
- 首次/后续/设置入口的 Quick Download 交互；
- cancel 后按 completion policy 路由；
- MediaStore Images/Video/Downloads collection routing；
- commit update=0、readback size mismatch、provider exception、重启 reconcile；
- service/process recreation recovery；
- session/generation stale-result fence；
- content failure 与 transport loss 分类。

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

设计批准后，旧 `docs/superpowers/plans/2026-08-14-android-gallery-media-terminal-closure.md` 必须废弃并重新生成 TDD implementation plan，因为旧计划依赖独立 `CameraMediaOperationArbiter`，与本文 owner 决策冲突。

推荐实施顺序：

1. 保护基线、记录现有 15 个 dirty WIP 文件和测试基线；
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
- 未经明确授权不得 merge/push main 或上传商店。

## 17. 明确非目标

- 不修改已验证的动态连接主链，除非测试或日志证明它违反唯一 Runtime/ExecutionState；
- 不按某个相机型号新增 Gallery/Download 分支；
- 不让 Quick Download 复用 Gallery UI 状态；
- 不为未来假设建立第二套 scheduler、manager 或抽象层；
- 不把单测、构建、安装或模拟数据描述为真实相机成功。
