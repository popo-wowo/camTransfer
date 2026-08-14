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
├── CameraMediaOperationArbiter
│   └── CameraMediaScheduler
│       └── single PTP command lane
└── CameraVendorTransferModeCoordinator
```

UI 只能提交 intent 和订阅 StateFlow；UI 不直接 launch 相机读取 coroutine，不直接操作 PTP、Catalog gateway 或 Download sink。

## 4. 全局 Media Admission

### 4.1 状态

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

逻辑 pipeline 可以独立维护状态，但物理相机访问必须由 `CameraMediaOperationArbiter` 统一发放。`GALLERY_SHARED` 不是物理并发，而是多个 Gallery intent 在同一 lane 上按优先级排队。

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
→ targeted authoritative metadata hydration
→ stable identity validation
→ acquire DOWNLOAD_EXCLUSIVE lease
→ execute journaled batch
→ reset transfer mode
→ release lease
→ resume latest viewport only
```

下载期间可以继续展示内存/磁盘缓存和更新本地进度，但不能启动任何新的相机图片读取。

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

格式计划由动态 Strategy 提供事实：ALL、exact format、subtract baseline 等。主链只依赖抽象的 `CameraCatalogQueryPlan`，不依赖 Fujifilm/X-T5 分支。

### 5.2 格式三态

每个媒体必须区分：

- `RESOLVED`：来自 authoritative ObjectInfo；
- `HINTED`：来自相机 Catalog format mask 或可靠 wire hint；
- `UNKNOWN`：placeholder 或冲突信息。

JPG filter 不得把所有 unknown 永久伪装成 JPG。UI 可以显示待解析占位，但必须保留三态计数，并在 metadata hydration 后重新生成 projection。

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
→ targeted hydration
→ CameraDownloadSubmission
→ global download admission
→ CameraDownloadRuntime journal
→ transfer mode coordinator
→ MIME-aware sink
```

Quick Download 只负责 rule resolution，不拥有第二个下载执行器。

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
