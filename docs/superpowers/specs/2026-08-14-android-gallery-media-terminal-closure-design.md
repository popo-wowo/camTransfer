# Android Gallery Media Terminal Closure Design

日期：2026-08-14

状态：设计已获用户批准，等待文档 review 后进入 implementation plan

## 1. 目标与不可违反约束

本设计把 Android 的 Catalog、筛选、缩略图、高清预览、普通下载、Quick Download 和恢复下载收口到同一个动态 CameraSessionRuntime 终态。

本设计不按 X-T5 或其他单一机型写死主链，也不复制 iOS 文件结构。iOS live code 用作 owner、状态机、admission 和 fence 的参考；XApp 只作为 BLE/Wi-Fi/PTP/Catalog/media wire 行为事实；Android 平台能力通过动态 Strategy 和现有系统 API 复用。

不可违反约束：

1. 一个 App-level CameraSessionRuntime。
2. 一个 Catalog owner 和一个共享 Query/Filter engine。
3. 一个全局 CameraMediaOperationArbiter。
4. 一个物理 PTP command lane；任何相机 I/O 同时只能有一个操作。
5. Thumbnail、HD preview、metadata expansion 是独立逻辑 pipeline，但不拥有独立物理 lane。
6. Download、Quick Download、Recovery 共用同一 Download owner、admission、journal、transfer mode 和 sink。
7. Download exclusive admission 期间，不允许新的 thumbnail、HD preview、metadata 或 Catalog camera request。
8. 所有异步结果必须经过 sessionID、generation、snapshotID、handle 和 media variant fence。
9. Catalog identity 不完整时，不能把 session-only placeholder 直接作为正常下载身份。
10. 连接、筛选、预览、下载的真实相机能力必须用真机日志证明；自动化测试不能冒充真机证据。

## 2. 参考事实

### 2.1 iOS live code

- `CameraGalleryThumbnailPipeline` 负责 viewport 去重、单 worker、cache/failed 状态、retry、cancel-and-join、ObjectInfo enrichment 和 Catalog identity fence。
- `CameraGalleryHDPreviewPipeline` 负责 list/fullscreen focus、loaded/loading/failed 去重、优先级窗口、串行读取和 HD cache。
- `CameraCatalogQueryEngine` 共享 Catalog membership、format query plan、date/download projection 和 snapshot identity。
- `CameraGalleryCatalogRuntime` 统一暂停 thumbnail/detail child work，并在 download admission 时 cancel-and-join。
- `CameraSessionRuntime` 统一 Manual/Quick/Recovery download submission 和 exclusive admission。
- Quick Download 通过 authoritative Catalog query/filter 后调用统一 `submitDownload`。

### 2.2 XApp wire/reference facts

XApp 的参考主干是 BLE discovery/pairing → activation → Wi-Fi → PTP → Catalog/filter-specific query → media reads。具体型号、固件和响应差异必须由 Strategy/Protocol Engine 解释，不能扩散到 Gallery、Download 或 UI 主链。

## 3. Owner 图

```text
CameraSessionRuntime
├── CameraConnectionOrchestrator
├── CameraCatalogRuntime
│   ├── CameraCatalogQueryEngine
│   └── CameraFilterEngine
├── CameraGallerySession
│   ├── CameraGalleryThumbnailPipeline
│   └── CameraGalleryHDPreviewPipeline
├── CameraDownloadRuntime
└── ActiveCameraSession
    ├── CameraMediaOperationArbiter
    └── CameraMediaScheduler
        ├── CameraVendorTransferModeCoordinator
        └── single PTP command lane
```

UI 只能提交 intent 和订阅 StateFlow；UI 不直接 launch 相机读取 coroutine，不直接操作 PTP、Catalog gateway 或 Download sink。

`CameraMediaOperationArbiter` 和 `CameraMediaScheduler` 不得成为两个竞争 owner：

- Arbiter 只决定某类逻辑操作是否获得 session-scoped admission lease，以及何时需要 suspend/cancel-and-join 其他 owner；
- ActiveCameraSession 将 lease 封装成不可伪造的 admitted gateway capability object；业务调用者拿不到裸 gateway，也不需要把 lease 参数扩散到每个方法；
- Scheduler 只接受 admitted capability object 内部携带的有效 lease，负责优先级、公平性、安全取消边界和唯一 PTP lane；
- transport implementation 不能绕过 Scheduler 直接执行 PTP；
- transfer mode coordinator 位于 Scheduler 的串行物理边界内，不能独立持有第二条命令通道。

## 4. 全局 Media Admission

### 4.1 Lease 和公开状态

```kotlin
enum class CameraMediaAdmission {
    IDLE,
    GALLERY_SHARED,
    HD_PREVIEW_EXCLUSIVE,
    DOWNLOAD_EXCLUSIVE,
    CATALOG_REPLACEMENT,
    TERMINATING,
}
```

`CameraMediaAdmission` 只是对 UI/diagnostics 发布的状态投影，不是权限本身。真实权限是由 Arbiter 颁发的不可伪造 `CameraMediaLease`，至少绑定：

```text
leaseID
sessionID
sessionGeneration
admissionKind
ownerID
issuedRevision
```

Scheduler 在每个命令执行前校验 capability object 内封装的 lease；session/generation 改变、lease 被撤销或 Runtime 进入 terminating 后，旧 capability 立即失效。逻辑 pipeline 可以独立维护状态，但物理相机访问必须由 Arbiter 统一发放。`GALLERY_SHARED` 不是物理并发，而是多个 Gallery intent 持有可调度的 shared capability，最终仍在同一 lane 上串行执行。

推荐边界：

```kotlin
interface CameraMediaAccess<out G> {
    val gateway: G
    val admission: CameraMediaAdmissionKind
    suspend fun release()
}

suspend fun acquireGalleryAccess(ownerID: String): CameraMediaAccess<GalleryMediaGateway>
suspend fun acquireCatalogAccess(ownerID: String): CameraMediaAccess<CatalogMediaGateway>
suspend fun acquireDownloadExclusiveAccess(
    ownerID: String,
    suspendAndJoin: suspend () -> Unit,
): CameraMediaAccess<DownloadMediaGateway>
```

`CameraMediaAccess.release()` 以 suspend 方式释放 admission，保证释放顺序可等待且不使用阻塞桥接。任何 raw transport gateway 都只能存在于 `ActiveCameraSession/CameraMediaScheduler` 内部，不能暴露给 Runtime、pipeline 或 UI。

### 4.2 优先级

```text
TERMINATING / TransportLost
> DOWNLOAD_EXCLUSIVE
> CATALOG_REPLACEMENT
> targeted metadata hydration
> current full-screen preview
> visible HD preview
> visible thumbnail
> background metadata
```

### 4.3 Download admission

```text
submitDownload
→ freeze new Gallery camera intents
→ suspend ThumbnailPipeline
→ suspend HDPreviewPipeline
→ suspend MetadataExpansion
→ cancelAndJoin all cancellable child work
→ drain current safe PTP boundary
→ atomically acquire DOWNLOAD_EXCLUSIVE lease
→ targeted authoritative identity hydration
→ stable identity validation
→ create and persist DownloadBatch intent
→ execute journaled batch
→ reset transfer mode
→ release lease
→ resume latest viewport only
```

从 freeze 开始到 exclusive lease 释放之间属于同一个 admission transaction；任何失败都必须恢复或终止该 transaction，不能让 Gallery child work 在 hydration 和下载之间重新进入。下载期间可以继续展示内存/磁盘缓存和更新本地进度，但不能启动任何新的相机图片读取。

## 5. Catalog、筛选和 metadata

### 5.1 Catalog 数据流

```text
CameraCatalogQueryEngine.resolve(rule)
→ membership snapshot
→ format plan
→ authoritative/hinted/unknown classification
→ date/download projection
→ snapshotID + generation
→ Gallery projection / Quick Download selection
```

格式计划由动态 Strategy 根据已解析 capability facts 提供：ALL、exact format、subtract baseline 等。主链只依赖抽象的 `CameraCatalogQueryPlan`，不依赖 Fujifilm/X-T5 分支。若当前相机没有足够事实证明某种 query 语义，Resolver 必须 fail closed 或选择已证明正确的通用查询，不能猜测 wire 行为。

### 5.2 格式三态

每个媒体必须区分：

- `RESOLVED`：来自 authoritative ObjectInfo；
- `HINTED`：来自相机 Catalog format mask 或可靠 wire hint；
- `UNKNOWN`：placeholder 或冲突信息。

JPG filter 不得把 unknown 伪装成 JPG。严格格式结果只包含 `RESOLVED` 匹配项和语义已证明可靠的 `HINTED` 匹配项；`UNKNOWN` 作为独立的“格式解析中”状态展示，不进入 JPG/RAW/HEIF/VIDEO 的严格结果计数。metadata hydration 后必须重新生成 projection。

必需日志：

```text
CATALOG_FORMAT_COUNTS generation=... resolved=... hinted=... unknown=...
FILTER_SUBMITTED formats=... date=... downloadScope=...
FILTER_RESULT input=... output=... resolved=... hinted=... unknown=...
CATALOG_SNAPSHOT_PUBLISHED generation=... revision=... snapshot=... total=...
```

### 5.3 Targeted metadata hydration

以下场景必须执行 targeted authoritative ObjectInfo：

- 选中 placeholder 下载；
- Quick Download 解析出的待下载项目；
- 文件名、size、format 不完整；
- recovery 需要重新建立 stable identity。

Hydration 成功后才能建立 DownloadItemRequest；失败必须阻止该 item 进入正常传输，并记录可恢复失败原因。

下载 metadata 分为两个不同阶段：

1. admission 内的 identity hydration：取得稳定 filename、format、captureDate、storage identity 和可恢复 media key；
2. 每个 item 在对应 preview/compressed/original transfer mode 准备完成后的 fresh ObjectInfo：取得该物理模式下权威 expected bytes、companion/sidecar 关系和传输参数。

第一阶段不能替代第二阶段，因为相机 transfer property 可能改变可读取对象大小和伴生文件语义。

## 6. Thumbnail Pipeline

`CameraGalleryThumbnailPipeline` 是 Runtime-owned 单 worker，负责：

- visible viewport submission ID；
- cache hit / pending / failed 分类；
- session/generation/snapshot fence；
- retryable/content/terminal failure 区分；
- single-flight handle 去重；
- cancel-and-join；
- thumbnail 与 ObjectInfo enrichment publication；
- 被 HD preview 和 Download admission suspend。

Compose 的 recomposition 或 lazy list callback 只能提交新 viewport，不得直接发起 camera request。

## 7. HD Preview Pipeline

HD pipeline 是唯一 HD camera read owner，支持两个逻辑 focus：

```text
list: visible → below → above
fullscreen: current → next → previous
```

每个 identity 维护：

```text
loadedHandles
loadingHandles
failedHandles
previewCache
focus
viewportRevision
```

同一个 handle 处于 loaded/loading/failed 时不得重复读取。新的 viewport 只替换 pending priority，不强杀当前已进入安全边界的 PTP 命令。

预览成功必须验证编码完整性和可解码性。不能把缺少 JPEG EOI 的中间字节当作成功图片发布；解析失败属于 content failure，PTP EOF/reset 则回灌 Runtime typed transport loss。

## 8. 预览入口与 cache

### Thumbnail 网格全屏

- 首屏立即显示缩略图；
- 只请求当前显示页的高清 preview；
- 相邻页面 controller 创建不等于启动 camera request；
- 不改变 HD list cache priority。

### HD 列表全屏

- 复用同一个 HD pipeline；
- current 必须优先；
- next/previous 只作为可选 prefetch；
- 返回时按 handle + snapshot identity 恢复列表位置。

encoded preview cache 使用带 identity 的 LRU。cache、loaded state、decoded image state 分离；内存压力只释放 decode，不改变 Catalog membership 和 admission 规则。

## 9. Download、Quick Download 和 Recovery

三条入口统一为：

```text
resolve selection
→ global download admission
→ targeted identity hydration
→ CameraDownloadSubmission / persisted batch intent
→ per-item transfer mode preparation
→ fresh transfer ObjectInfo
→ CameraDownloadRuntime journal
→ transfer mode coordinator
→ MIME-aware sink
```

Quick Download 只负责 rule resolution，不拥有第二个下载执行器。它的 Catalog query 必须取得同一个 Arbiter 的 Catalog admission；如果 Gallery 已存在，只能复用共享 QueryEngine cache 或执行受仲裁的 Catalog replacement/query，不能绕过正在运行的 Thumbnail/HD/Download owner。

Download sink 路由：

```text
image/jpeg、image/heif → MediaStore.Images
video/*                → MediaStore.Video
RAW/未知               → MediaStore.Downloads
```

禁止 `MediaStore.Files + Pictures/...` 组合。

下载取消不是 Gallery 退出：

```text
soft cancel
→ safe chunk boundary
→ finalize item journal
→ reset transfer mode
→ release exclusive lease
→ resume originating Gallery mode
```

只有已证明的 terminal transport/session loss 才能路由 Home 或断开。

## 10. Transfer mode 和 transport loss

所有 D226/压缩模式/原图模式准备和 reset 由唯一 `CameraVendorTransferModeCoordinator` 管理。Preview、compressed download、original download 不能各自直接写物理 transfer property。

以下错误必须升级为 Runtime typed transport loss：

- PTP EOF；
- socket reset；
- command lane fatal I/O；
- transfer mode reset 失败；
- 已证明 session terminal 的协议错误。

单张图片内容损坏不能直接关闭 session；必须区分 content failure 与 transport terminal failure。

## 11. 测试和真机验收

### 自动化测试

- single-flight thumbnail；
- HD loaded/loading/failed 去重；
- viewport latest-wins；
- Catalog identity fence；
- JPG/RAW/HEIF/VIDEO 三态筛选；
- targeted metadata hydration；
- download admission suspend/join；
- MediaStore collection routing；
- Quick/Manual/Recovery 共用 submission；
- transfer mode reset；
- transport loss typed propagation；
- download cancel return；
- cache eviction 和 decode fallback。

### 真机验收证据

必须分别采集：

1. BLE discovery/pairing；
2. Wi-Fi join；
3. PTP open；
4. Catalog total/date/format counts；
5. JPG filter output；
6. thumbnail success/decode；
7. HD current/adjacent request count；
8. manual original/compressed download；
9. Quick Download；
10. download 期间无新的 camera image request；
11. cancel/recovery；
12. disconnect/transport loss。

任何未通过真实相机日志证明的能力都必须标记为未验证。

## 12. Implementation boundary

本设计先不修改实现代码。用户 review 本文档并确认后，下一步编写 implementation plan，再按 TDD 实现；实现过程中保留现有 dirty WIP，不修改主工作树，不 reset/clean/stash。
