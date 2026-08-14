# Android Gallery Media Terminal Closure Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 Android Catalog、筛选、缩略图、高清预览、普通下载、Quick Download 和恢复下载收口到一个动态、可证明、全局相机权限唯一的终态媒体架构。

**Architecture:** 保留现有 `CameraSessionRuntime`、`CameraCatalogRuntime`、`CameraMediaScheduler` 和 `CameraDownloadRuntime`，在 `ActiveCameraSession` 内增加显式 session-scoped admission lease，由 Scheduler 校验 lease 后进入唯一 PTP lane。Gallery 新增 Runtime-owned Thumbnail/HD pipelines；所有下载入口通过同一个 exclusive admission、targeted identity hydration、transfer-mode coordinator 和 MIME-aware sink。

**Tech Stack:** Kotlin, Coroutines, StateFlow, Android MediaStore, Room/runtime journal, JUnit, Gradle Android plugin, ADB/logcat。

---

## File ownership map

### Create

- `app/src/main/java/com/camtransfer/media/CameraMediaAdmission.kt` — lease、admission kind、arbiter 和公开状态。
- `app/src/main/java/com/camtransfer/catalog/CameraCatalogQueryEngine.kt` — 共享 Catalog query plan、membership cache 和 projection。
- `app/src/main/java/com/camtransfer/catalog/CameraCatalogFormatResolution.kt` — RESOLVED/HINTED/UNKNOWN 三态。
- `app/src/main/java/com/camtransfer/gallery/CameraGalleryMediaIdentity.kt` — pipeline cache/fence identity。
- `app/src/main/java/com/camtransfer/gallery/CameraGalleryThumbnailPipeline.kt` — 缩略图唯一任务 owner。
- `app/src/main/java/com/camtransfer/gallery/CameraGalleryHDPreviewPipeline.kt` — HD list/fullscreen 唯一任务 owner。
- `app/src/main/java/com/camtransfer/protocol/CameraVendorTransferModeCoordinator.kt` — preview/compressed/original 物理模式唯一 owner。
- `app/src/main/java/com/camtransfer/protocol/CameraPreviewPayloadValidator.kt` — preview encoded payload 完整性验证。
- `app/src/main/java/com/camtransfer/download/MediaStoreCollectionPolicy.kt` — MIME/扩展名到 MediaStore collection/path 的纯策略。

### Modify

- `app/src/main/java/com/camtransfer/media/CameraMediaGateways.kt`
- `app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt`
- `app/src/main/java/com/camtransfer/media/ActiveCameraSession.kt`
- `app/src/main/java/com/camtransfer/media/CameraTransportOperations.kt`
- `app/src/main/java/com/camtransfer/media/wifi/VendorWifiTransportOperations.kt`
- `app/src/main/java/com/camtransfer/media/wifi/VendorWifiMediaPort.kt`
- `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- `app/src/main/java/com/camtransfer/catalog/CameraMediaFilterEngine.kt`
- `app/src/main/java/com/camtransfer/gallery/CameraGallerySession.kt`
- `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- `app/src/main/java/com/camtransfer/runtime/CameraRuntimeSnapshot.kt`
- `app/src/main/java/com/camtransfer/runtime/CameraRuntimeReducer.kt`
- `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- `app/src/main/java/com/camtransfer/ui/BrowseScreen.kt`
- `app/src/main/java/com/camtransfer/ui/HighDefinitionPreviewScreen.kt`
- `app/src/main/java/com/camtransfer/ui/GalleryUiPolicy.kt`
- `app/src/main/java/com/camtransfer/protocol/PtpCommands.kt`
- `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- `app/src/main/java/com/camtransfer/download/MediaStoreDownloadSink.kt`
- `app/src/main/java/com/camtransfer/quickdownload/QuickDownloadUseCase.kt`

每个任务只提交该任务列出的文件。禁止 `git add -A`，禁止 reset/clean/stash，禁止改动主工作树或 iOS dirty WIP。

## Task 1: 锁定现状和失败回归

**Files:**
- Test: `app/src/test/java/com/camtransfer/viewmodel/BrowseViewModelSnapshotTest.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaSchedulerTest.kt`
- Test: `app/src/test/java/com/camtransfer/download/MediaStoreCollectionPolicyTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/CameraDownloadAdmissionTest.kt`

- [ ] **Step 1: 记录保护基线**

Run:

```bash
git status --short
git rev-parse HEAD
git rev-parse origin/main
git rev-list --left-right --count origin/main...HEAD
```

Expected: 当前分支为 `codex/android-dynamic-multimodel-terminal`；所有既有 dirty 文件保持不变，只新增本计划允许的文件。

- [ ] **Step 2: 写 HD 重复请求失败测试**

测试必须构造两次相同 viewport submission，并断言同一 handle 的 gateway `readPreview` 调用次数最终为 1：

```kotlin
@Test
fun repeatedHdViewportDoesNotReadSameHandleTwice() = runTest {
    val gateway = RecordingGalleryGateway()
    val pipeline = CameraGalleryHDPreviewPipeline(gateway, backgroundScope)
    pipeline.install(catalogIdentity(), media(41))
    pipeline.activateList(listOf(41))
    pipeline.activateList(listOf(41))
    pipeline.awaitIdle()
    assertEquals(1, gateway.previewReads[41])
}
```

- [ ] **Step 3: 写下载期间禁止 Gallery 请求失败测试**

```kotlin
@Test
fun downloadExclusiveRejectsNewGalleryCommandsUntilReleased() = runTest {
    val exclusive = arbiter.acquireDownloadExclusive(owner = "batch-1") { }
    assertFailsWith<CameraMediaAdmissionDenied> {
        arbiter.acquireGalleryShared(owner = "thumbnail")
    }
    exclusive.release()
    assertNotNull(arbiter.acquireGalleryShared(owner = "thumbnail"))
}
```

- [ ] **Step 4: 写 MediaStore collection 失败测试**

覆盖 JPG、HEIF、MOV、MP4、RAF/RAW 和 unknown，明确期望 `Images`、`Video`、`Downloads`。

- [ ] **Step 5: 运行测试并确认按预期失败**

Run:

```bash
./gradlew :app:testDebugUnitTest --tests '*BrowseViewModelSnapshotTest' --tests '*CameraMediaSchedulerTest' --tests '*MediaStoreCollectionPolicyTest' --tests '*CameraDownloadAdmissionTest'
```

Expected: FAIL，原因是 terminal pipeline/admission/collection policy 尚未存在或现有行为允许重复请求。

## Task 2: 全局 admission lease 和唯一物理 lane

**Files:**
- Create: `app/src/main/java/com/camtransfer/media/CameraMediaAdmission.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaGateways.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt`
- Modify: `app/src/main/java/com/camtransfer/media/ActiveCameraSession.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaOperationArbiterTest.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaSchedulerTest.kt`

- [ ] **Step 1: 定义显式 lease 类型**

```kotlin
internal enum class CameraMediaAdmissionKind {
    GALLERY_SHARED,
    HD_PREVIEW_EXCLUSIVE,
    CATALOG_REPLACEMENT,
    DOWNLOAD_EXCLUSIVE,
    TERMINATING,
}

internal data class CameraMediaLease(
    val leaseID: UUID,
    val sessionID: UUID,
    val sessionGeneration: Long,
    val kind: CameraMediaAdmissionKind,
    val ownerID: String,
    val issuedRevision: Long,
)

internal sealed interface CameraMediaAdmissionState {
    data object Idle : CameraMediaAdmissionState
    data class Active(val kind: CameraMediaAdmissionKind, val ownerID: String) : CameraMediaAdmissionState
    data class PendingExclusive(val kind: CameraMediaAdmissionKind, val ownerID: String) : CameraMediaAdmissionState
    data object Terminating : CameraMediaAdmissionState
}
```

- [ ] **Step 2: 实现两阶段 exclusive acquisition**

`acquireExclusive` 必须在 mutex 内先进入 `PendingExclusive` 并递增 revision，使旧 shared leases 立即失效；随后执行传入的 `suspendAndJoin`；最后才颁发 exclusive lease。失败时恢复 Idle 或进入 Terminating，不能短暂恢复 shared admission。

- [ ] **Step 3: 让 gateway 调用显式携带 lease**

把 gateway 签名收口为：

```kotlin
interface GalleryMediaGateway {
    val identity: CameraSessionIdentity
    suspend fun readObjectInfo(lease: CameraMediaLease, media: CameraMediaReference): CameraObjectDetails
    suspend fun readThumbnail(lease: CameraMediaLease, media: CameraMediaReference): ByteArray
    suspend fun readPreview(lease: CameraMediaLease, media: CameraMediaReference): ByteArray
}
```

Catalog 和 Download gateways 使用相同规则。

- [ ] **Step 4: Scheduler 验证 lease 后才入 lane**

移除 Scheduler 内部第二套 `exclusiveRelease/downloadLeaseMutex` 权限真相；Scheduler 保留唯一 command lane、priority 和 cancellation drain。每个命令在入队前及实际执行前都调用 `arbiter.requireValid(lease, allowedKinds)`。

- [ ] **Step 5: 测试 stale generation、撤销和 exclusive**

覆盖：旧 generation lease 被拒绝、pending exclusive 后 shared 请求被拒绝、exclusive release 后新 shared lease 可取得、terminating 后所有新请求被拒绝。

- [ ] **Step 6: 运行测试**

```bash
./gradlew :app:testDebugUnitTest --tests '*CameraMediaOperationArbiterTest' --tests '*CameraMediaSchedulerTest'
```

Expected: PASS，0 failures。

- [ ] **Step 7: 提交**

```bash
git add app/src/main/java/com/camtransfer/media/CameraMediaAdmission.kt app/src/main/java/com/camtransfer/media/CameraMediaGateways.kt app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt app/src/main/java/com/camtransfer/media/ActiveCameraSession.kt app/src/test/java/com/camtransfer/media/CameraMediaOperationArbiterTest.kt app/src/test/java/com/camtransfer/media/CameraMediaSchedulerTest.kt
git commit -m "refactor(android): enforce global media admission leases"
```

## Task 3: 共享 Catalog Query/Filter 终态

**Files:**
- Create: `app/src/main/java/com/camtransfer/catalog/CameraCatalogQueryEngine.kt`
- Create: `app/src/main/java/com/camtransfer/catalog/CameraCatalogFormatResolution.kt`
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraMediaFilterEngine.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/GalleryUiPolicy.kt`
- Test: `app/src/test/java/com/camtransfer/catalog/CameraCatalogQueryEngineTest.kt`
- Test: `app/src/test/java/com/camtransfer/catalog/CameraMediaFilterEngineTest.kt`
- Test: `app/src/test/java/com/camtransfer/ui/GalleryUiPolicyTest.kt`

- [ ] **Step 1: 定义格式三态**

```kotlin
enum class CameraCatalogFormatEvidence { RESOLVED, HINTED, UNKNOWN }

data class CameraCatalogFormatResolution(
    val formats: Set<CameraMediaFormat>,
    val evidence: CameraCatalogFormatEvidence,
)
```

- [ ] **Step 2: 定义动态 query plan**

```kotlin
sealed interface CameraCatalogQueryPlan {
    data object All : CameraCatalogQueryPlan
    data class Exact(val formats: Set<CameraMediaFormat>) : CameraCatalogQueryPlan
    data class SubtractBaseline(val formats: Set<CameraMediaFormat>) : CameraCatalogQueryPlan
    data class Unsupported(val unresolvedFacts: Set<String>) : CameraCatalogQueryPlan
}
```

Plan Resolver 只能使用 live compatibility/capability facts；`Unsupported` 必须 fail closed，不能按型号猜路径。

- [ ] **Step 3: 实现 membership cache 和 projection**

Cache key 至少包含 sessionID、session generation 和 format membership selection。日期与 download scope 只做 projection，不创建第二个 Catalog owner。

- [ ] **Step 4: 删除 unknown-as-JPG 语义**

`GalleryUiPolicy.filterFormats` 不再为 undefined placeholder 返回 JPG。严格结果只包含 RESOLVED 或可靠 HINTED；unknown 数量通过独立 StateFlow/diagnostic 输出。

- [ ] **Step 5: 写格式矩阵测试**

覆盖：resolved JPG、hinted JPG、unknown、HEIF/RAW overlap candidate、video、unsupported capability facts、date projection 和 not-downloaded projection。

- [ ] **Step 6: 运行测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*CameraCatalogQueryEngineTest' --tests '*CameraMediaFilterEngineTest' --tests '*GalleryUiPolicyTest'
git add app/src/main/java/com/camtransfer/catalog app/src/main/java/com/camtransfer/ui/GalleryUiPolicy.kt app/src/test/java/com/camtransfer/catalog app/src/test/java/com/camtransfer/ui/GalleryUiPolicyTest.kt
git commit -m "refactor(android): unify dynamic catalog query and filtering"
```

Expected: tests PASS；提交只包含本任务文件。

## Task 4: Targeted identity hydration

**Files:**
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaModels.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Test: `app/src/test/java/com/camtransfer/catalog/CameraCatalogRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`

- [ ] **Step 1: 写 placeholder 下载失败测试**

构造 filename=`0x00000950`、size=0、strength=`SESSION_ONLY` 的媒体，断言 Runtime 在建立 batch 前调用一次 authoritative ObjectInfo，并用返回的 filename/size/format 替换 identity。

- [ ] **Step 2: 实现 hydration API**

```kotlin
suspend fun hydrateSelectedMedia(
    lease: CameraMediaLease,
    gateway: GalleryMediaGateway,
    snapshot: CameraGallerySnapshot,
    handles: Set<Long>,
): List<CameraMediaReference>
```

返回顺序必须与用户选择顺序一致；每个结果必须仍属于同一个 session/generation/snapshot membership。

- [ ] **Step 3: 定义可下载 identity 条件**

正常下载至少要求非 placeholder filename、正数 size、非 undefined format、非 `SESSION_ONLY`。不满足时以 typed recoverable admission failure 拒绝该 item，不创建 bytes=0 journal record。

- [ ] **Step 4: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*CameraCatalogRuntimeTest' --tests '*DefaultCameraSessionRuntimeTest'
git add app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt app/src/main/java/com/camtransfer/media/CameraMediaModels.kt app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt app/src/test/java/com/camtransfer/catalog/CameraCatalogRuntimeTest.kt app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt
git commit -m "feat(android): hydrate authoritative download identities"
```

## Task 5: Runtime-owned Thumbnail Pipeline

**Files:**
- Create: `app/src/main/java/com/camtransfer/gallery/CameraGalleryMediaIdentity.kt`
- Create: `app/src/main/java/com/camtransfer/gallery/CameraGalleryThumbnailPipeline.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGallerySession.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- Test: `app/src/test/java/com/camtransfer/gallery/CameraGalleryThumbnailPipelineTest.kt`
- Test: `app/src/test/java/com/camtransfer/gallery/CameraGallerySessionTest.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/BrowseViewModelSnapshotTest.kt`

- [ ] **Step 1: 定义 pipeline identity**

```kotlin
data class CameraGalleryMediaIdentity(
    val sessionID: UUID,
    val sessionGeneration: Long,
    val catalogGeneration: Long,
    val snapshotID: UUID,
    val handle: Long,
    val variant: CameraGalleryMediaVariant,
)
```

- [ ] **Step 2: 写 viewport single-flight 测试**

覆盖 cache hit、相同 submission 重复、旧 submission、Catalog replacement、retryable failure、content failure、terminal transport failure 和 suspend/cancelAndJoin。

- [ ] **Step 3: 实现单 worker**

Pipeline 维护 `latestSubmissionID`、membership、orderedMembership、cache、retryCounts、failedKeys 和 worker Job。一次只调用一个 `gateway.readThumbnail(lease, media)`。

- [ ] **Step 4: 收口 ViewModel**

删除 `BrowseViewModel.thumbnailLoadsInFlight` 和直接 `viewModelScope.launch { current.loadThumbnail(...) }`。ViewModel 只调用 `gallery.requestVisibleThumbnails(handles, submissionID)` 并订阅 pipeline publication。

- [ ] **Step 5: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*CameraGalleryThumbnailPipelineTest' --tests '*CameraGallerySessionTest' --tests '*BrowseViewModelSnapshotTest'
git add app/src/main/java/com/camtransfer/gallery app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt app/src/test/java/com/camtransfer/gallery app/src/test/java/com/camtransfer/viewmodel/BrowseViewModelSnapshotTest.kt
git commit -m "refactor(android): move thumbnails into runtime pipeline"
```

## Task 6: Runtime-owned HD Preview Pipeline

**Files:**
- Create: `app/src/main/java/com/camtransfer/gallery/CameraGalleryHDPreviewPipeline.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGallerySession.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/gallery/GalleryPreviewStore.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/gallery/HighDefinitionPreviewSession.kt`
- Test: `app/src/test/java/com/camtransfer/gallery/CameraGalleryHDPreviewPipelineTest.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/HighDefinitionPreviewSessionTest.kt`

- [ ] **Step 1: 写状态机失败测试**

覆盖 loaded/loading/failed 去重、list priority、fullscreen priority、Catalog fence、30-entry LRU、retry rearm、download suspension 和 terminal latch。

- [ ] **Step 2: 实现 focus 和 priority**

```kotlin
sealed interface CameraHDPreviewFocus {
    data class ListViewport(val visibleHandles: List<Long>) : CameraHDPreviewFocus
    data class FullScreen(val currentHandle: Long) : CameraHDPreviewFocus
}
```

list priority 为 visible → below → above；fullscreen 为 current → next → previous。pending priority 可替换，当前已执行命令只在安全边界结束。

- [ ] **Step 3: 实现 pipeline state**

单 worker 维护 loaded/loading/failed，成功后写 encoded LRU，失败按 content/retryable/terminal 分类。terminal 后 pipeline latch，禁止继续发请求并上报 Runtime。

- [ ] **Step 4: 删除 ViewModel 直接 launch**

`prioritizeHighDefinitionPreviewVisibleHandles` 改为只提交 viewport intent，不再针对每个 handle 启 coroutine。

- [ ] **Step 5: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*CameraGalleryHDPreviewPipelineTest' --tests '*HighDefinitionPreviewSessionTest' --tests '*BrowseViewModelSnapshotTest'
git add app/src/main/java/com/camtransfer/gallery app/src/main/java/com/camtransfer/viewmodel app/src/test/java/com/camtransfer/gallery app/src/test/java/com/camtransfer/viewmodel
git commit -m "refactor(android): add terminal hd preview pipeline"
```

## Task 7: Preview payload 和 transfer mode 唯一 owner

**Files:**
- Create: `app/src/main/java/com/camtransfer/protocol/CameraVendorTransferModeCoordinator.kt`
- Create: `app/src/main/java/com/camtransfer/protocol/CameraPreviewPayloadValidator.kt`
- Modify: `app/src/main/java/com/camtransfer/protocol/PtpCommands.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraTransportOperations.kt`
- Modify: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiTransportOperations.kt`
- Test: `app/src/test/java/com/camtransfer/protocol/CameraVendorTransferModeCoordinatorTest.kt`
- Test: `app/src/test/java/com/camtransfer/protocol/CameraPreviewPayloadValidatorTest.kt`
- Test: `app/src/test/java/com/camtransfer/protocol/CameraVendorPtpDataParserImageTest.kt`

- [ ] **Step 1: 写缺失 EOI 失败测试**

JPEG 只有 SOI 没有 EOI 时 validator 必须失败；带前后 vendor framing 时只能提取完整 SOI...EOI；HEIF 必须验证 `ftyp` brand 和边界。

- [ ] **Step 2: 定义物理 transfer purpose**

```kotlin
enum class CameraVendorPhysicalTransferPurpose {
    RESET,
    SCREEN_PREVIEW,
    COMPRESSED_DOWNLOAD,
    ORIGINAL_DOWNLOAD,
}
```

- [ ] **Step 3: 把 property prepare/reset 收口到 coordinator**

`PtpCommands.getPreviewImage/getObject/writeObjectToStream` 不再各自直接维护 D226/压缩属性。Coordinator 在 Scheduler 串行边界内完成 prepare → fresh ObjectInfo → read → reset；reset 失败返回 typed terminal transport failure。

- [ ] **Step 4: 实现两阶段 ObjectInfo**

Batch identity 使用 Task 4 hydration；每个实际 transfer 在 mode prepare 后读取 fresh ObjectInfo，并以 fresh size 驱动 partial read。禁止用 size=0 fallback 进入正常传输。

- [ ] **Step 5: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*CameraVendorTransferModeCoordinatorTest' --tests '*CameraPreviewPayloadValidatorTest' --tests '*CameraVendorPtpDataParserImageTest'
git add app/src/main/java/com/camtransfer/protocol app/src/main/java/com/camtransfer/media/CameraTransportOperations.kt app/src/main/java/com/camtransfer/media/wifi/VendorWifiTransportOperations.kt app/src/test/java/com/camtransfer/protocol
git commit -m "refactor(android): centralize physical transfer modes"
```

## Task 8: Download exclusive transaction 和 MediaStore 路由

**Files:**
- Create: `app/src/main/java/com/camtransfer/download/MediaStoreCollectionPolicy.kt`
- Modify: `app/src/main/java/com/camtransfer/download/MediaStoreDownloadSink.kt`
- Modify: `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeSnapshot.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeReducer.kt`
- Test: `app/src/test/java/com/camtransfer/download/MediaStoreCollectionPolicyTest.kt`
- Test: `app/src/test/java/com/camtransfer/download/CameraDownloadRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/CameraDownloadAdmissionTest.kt`

- [ ] **Step 1: 实现 collection policy**

```kotlin
internal enum class MediaStoreCollectionKind { IMAGES, VIDEO, DOWNLOADS }

internal data class MediaStoreTarget(
    val collection: MediaStoreCollectionKind,
    val relativePath: String,
)
```

Images → `Pictures/CamTransfer`；Video → `Movies/CamTransfer`；RAW/unknown → `Download/CamTransfer`。

- [ ] **Step 2: 修复 provider allocate/find**

`allocate` 使用 policy 返回的同一 collection；`find` 必须依据持久化的 staging URI 直接恢复，不能只在 `MediaStore.Files` 全局集合中猜测。Commit 校验 size 后清除 `IS_PENDING`。

- [ ] **Step 3: 实现原子 download admission transaction**

Runtime 调用 Arbiter `acquireDownloadExclusive`，其 suspend callback 必须同时 cancelAndJoin Thumbnail、HD、metadata。取得 lease 后执行 hydration、persist batch intent、transfer；finally 中 reset mode、release lease、恢复 latest viewport。

- [ ] **Step 4: 明确 UI 状态**

Snapshot 发布 `mediaAdmission=DOWNLOAD_EXCLUSIVE` 和 `galleryCameraLoadingSuspended=true`。下载期间 cached media 仍可展示，新 viewport 只记 latest intent。

- [ ] **Step 5: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*MediaStoreCollectionPolicyTest' --tests '*CameraDownloadRuntimeTest' --tests '*CameraDownloadAdmissionTest' --tests '*DefaultCameraSessionRuntimeTest'
git add app/src/main/java/com/camtransfer/download app/src/main/java/com/camtransfer/runtime app/src/test/java/com/camtransfer/download app/src/test/java/com/camtransfer/runtime
git commit -m "fix(android): make downloads globally exclusive and media aware"
```

## Task 9: Manual、Quick、Recovery 共用 submission

**Files:**
- Modify: `app/src/main/java/com/camtransfer/quickdownload/QuickDownloadUseCase.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/download/DownloadRecoveryPolicy.kt`
- Test: `app/src/test/java/com/camtransfer/quickdownload/QuickDownloadUseCaseTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/download/DownloadRecoveryPolicyTest.kt`

- [ ] **Step 1: 定义统一入口**

```kotlin
private suspend fun submitResolvedDownload(
    origin: DownloadBatchOrigin,
    completionPolicy: DownloadCompletionPolicy,
    selected: List<CameraMediaReference>,
    mode: DownloadTransferMode,
    batchID: UUID,
): UUID
```

Manual、Quick 和 Recovery 都必须调用该入口；禁止直接调用 `downloadRuntime.execute` 绕过 admission。

- [ ] **Step 2: Quick Download 复用 QueryEngine**

Quick rule 先取得 Catalog admission，通过共享 QueryEngine resolve，再进入同一 download transaction。无匹配时按 completion policy 路由，不创建空 batch。

- [ ] **Step 3: Recovery 强制 stable identity**

Recovery 只能按 stable key 匹配当前 Catalog；匹配后仍执行 targeted hydration 和 session locator refresh。SESSION_ONLY item 明确拒绝自动恢复。

- [ ] **Step 4: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*QuickDownloadUseCaseTest' --tests '*DefaultCameraSessionRuntimeTest' --tests '*DownloadRecoveryPolicyTest'
git add app/src/main/java/com/camtransfer/quickdownload app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt app/src/main/java/com/camtransfer/download app/src/test/java/com/camtransfer/quickdownload app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt app/src/test/java/com/camtransfer/download
git commit -m "refactor(android): unify all download submissions"
```

## Task 10: UI intent-only 和预览入口语义

**Files:**
- Modify: `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/BrowseScreen.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/HighDefinitionPreviewScreen.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/GalleryUiPolicy.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/BrowseViewModelSnapshotTest.kt`
- Test: `app/src/test/java/com/camtransfer/ui/GalleryUiPolicyTest.kt`

- [ ] **Step 1: 缩略图全屏 current-only**

页面只有在 settled/current 时提交 explicit preview intent；Compose 预创建相邻页面不得触发 camera request。首屏始终先显示 thumbnail/cache。

- [ ] **Step 2: HD 全屏复用 HD pipeline**

进入时提交 `FullScreen(currentHandle)`；settle 后更新 current；退出时返回 handle + snapshot identity，并按当前 snapshot 恢复滚动位置。

- [ ] **Step 3: 下载暂停展示**

下载期间 UI 显示 cached image；未缓存项显示“相机正在传输，暂停加载新图片”。禁止重新连接、重新配对或重建 Gallery session。

- [ ] **Step 4: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*BrowseViewModelSnapshotTest' --tests '*GalleryUiPolicyTest'
git add app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt app/src/main/java/com/camtransfer/ui app/src/test/java/com/camtransfer/viewmodel/BrowseViewModelSnapshotTest.kt app/src/test/java/com/camtransfer/ui/GalleryUiPolicyTest.kt
git commit -m "refactor(android): make gallery ui intent only"
```

## Task 11: Typed transport loss、diagnostics 和 terminal fence

**Files:**
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeCommand.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeReducer.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/service/DiagnosticLog.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaSchedulerTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`

- [ ] **Step 1: 定义 transport loss evidence**

```kotlin
data class CameraTransportLossEvidence(
    val sessionID: UUID,
    val generation: Long,
    val operation: CameraMediaCommandOperation,
    val cause: CameraTransportLossCause,
)
```

- [ ] **Step 2: 分类错误**

EOF/socket reset/fatal PTP/reset-mode failure → terminal；decode/unsupported content → content failure；用户取消 → cancelled。Terminal 只回灌一次，撤销全部 leases，关闭 lane，并由 Runtime 唯一执行 session teardown。

- [ ] **Step 3: 加入可计数 diagnostics**

至少记录 admission transition、leaseID、session/generation、format counts、viewport classification、HD priority、preview validation、download hydration、MediaStore target、fresh transfer size 和 terminal loss。

- [ ] **Step 4: 测试并提交**

```bash
./gradlew :app:testDebugUnitTest --tests '*CameraMediaSchedulerTest' --tests '*DefaultCameraSessionRuntimeTest'
git add app/src/main/java/com/camtransfer/media app/src/main/java/com/camtransfer/runtime app/src/main/java/com/camtransfer/service/DiagnosticLog.kt app/src/test/java/com/camtransfer/media app/src/test/java/com/camtransfer/runtime
git commit -m "feat(android): propagate terminal media transport loss"
```

## Task 12: 全量验证、APK 和真机证据

**Files:**
- Modify only if evidence documentation is needed: `docs/android-current-execution-logic.md`
- Create: `docs/superpowers/verification/2026-08-14-android-gallery-media-terminal-evidence.md`

- [ ] **Step 1: dirty diff boundary check**

```bash
git status --short
git diff --check
git diff --name-only origin/main...HEAD
```

Expected: 无 whitespace error；用户原有 dirty WIP 未被清理或覆盖。

- [ ] **Step 2: 全量单测**

```bash
./gradlew :app:testDebugUnitTest
```

Expected: exit 0；记录实际 tests 数和 failures 数。

- [ ] **Step 3: lint 和 build**

```bash
./gradlew :app:lintDebug :app:assembleDebug
```

Expected: exit 0；记录 lint error/warning 和 APK 路径、SHA256。

- [ ] **Step 4: 安装和启动**

```bash
adb devices -l
adb -s 1272698e install -r app/build/outputs/apk/debug/app-debug.apk
adb -s 1272698e shell am force-stop com.camtransfer
adb -s 1272698e shell monkey -p com.camtransfer -c android.intent.category.LAUNCHER 1
adb -s 1272698e shell pidof com.camtransfer
```

Expected: device online、install success、App 有 PID。若 serial 变化，先用 `adb devices -l` 的唯一在线真机 serial，不猜测设备。

- [ ] **Step 5: 真机相机矩阵**

依次证明连接、Catalog 总数、JPG/RAW/HEIF/VIDEO filter、thumbnail、HD single-flight、manual original/compressed、Quick Download、download 期间零新图片请求、cancel return、transport loss/recovery。

必须从 logcat/diagnostic DB 给出计数和时间线。没有真实相机时明确写“未验证”，不能用 unit/build 代替。

- [ ] **Step 6: 最终 review**

逐条对照设计文档 12 个章节，确认每个硬约束都有代码 owner、自动化测试和证据边界。然后使用 `superpowers:requesting-code-review`；修复所有 Critical/Important 后重新执行 Steps 1–5。

