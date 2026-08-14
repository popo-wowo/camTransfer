# Android Gallery Media Terminal Closure TDD Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 Android Gallery、Thumbnail、HD Preview、Manual/Quick/Recovery Download、MediaStore 与 Service recovery 收口到一个 `CameraSessionRuntime`、一个 authoritative `CameraExecutionState` 和一个 Prepared Session 后的物理 CommandLane。

**Architecture:** 保留现有 session-local `CameraMediaOperationArbiter` 作为 Runtime 下属 lease mechanism；分离 Catalog query identity 与 installed Gallery identity；UI 只通过 Runtime-owned intent gateway 提交相机动作。所有下载入口统一为稳定身份的 `CameraDownloadSubmission`，相机 bytes 先进入 App-owned durable staging，再 commit/readback MediaStore；cold start 先 local reconcile，只有缺失相机 bytes 才等待用户确认重连。

**Tech Stack:** Kotlin, Coroutines, StateFlow, Compose, Android Service, Room, MediaStore, JUnit4, Gradle, adb/logcat.

---

## Protected WIP migration ledger

迁移前权威证据：旧 worktree `/Users/g01d-01-1224/.codex/worktrees/f6df/camtransfer` 位于 `75c3dc53f1d1`，15-file tracked diff SHA-256 为 `60cc37db2aff3920e0b7be57b526e5363e73a14da63fe1132ea38664168db5cc`。禁止修改、reset、clean、stash 或覆盖旧 worktree。

- 按设计重写并保留意图：`CameraGalleryHDPreviewModels.kt`、`CameraGalleryHDPreviewPipelineTest.kt`、`BrowseScreen.kt`、`BrowseViewModel.kt`。
- 选择性迁移：`CameraDownloadRuntime.kt`、`MediaStoreDownloadSink.kt`、`CameraDownloadRuntimeTest.kt`、`CameraGalleryThumbnailPipeline.kt`、`CameraGalleryThumbnailPipelineTest.kt`、`PtpCommands.kt`、`CameraVendorThumbnailReadPolicyTest.kt`。
- 可迁移 RAF collection 决策，但改为 App-owned staging：`MediaStoreCollectionPolicy.kt`、`MediaStoreCollectionPolicyTest.kt`。
- 禁止迁移 64 KiB 缺 EOI 自动补 marker：`CameraPreviewPayloadValidator.kt`、`CameraPreviewPayloadValidatorTest.kt`。

每个 task 只迁移列出的逻辑，不直接整包 `git apply`。每次迁移后记录新分支 diff hash和通过的 RED/GREEN 命令。

## Task 1: Authoritative ExecutionState and Runtime-only Gallery intents

**Files:**
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeSnapshot.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeIdentity.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeReducer.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt`
- Create: `app/src/main/java/com/camtransfer/gallery/CameraGalleryPresentation.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/MainActivity.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/CameraRuntimeSnapshotTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/CameraRuntimeViewModelTest.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/BrowseViewModelSnapshotTest.kt`

- [ ] **Step 1: Write RED state-transition tests**

Add tests proving `GalleryReady -> DownloadAdmitting -> Downloading`, stale session fences are rejected, and UI state is projected only from one phase:

```kotlin
@Test fun staleGalleryIntentIsRejectedAfterDownloadAdmission() = runBlocking {
    val runtime = runtimeAtGalleryReady()
    val gateway = runtime.galleryIntents.value!!
    runtime.send(startManualDownloadEnvelope())
    assertFalse(gateway.submitViewport(listOf(1L), revision = 2L))
    assertTrue(runtime.snapshot.value.execution is CameraExecutionState.DownloadAdmitting ||
        runtime.snapshot.value.execution is CameraExecutionState.Downloading)
}
```

- [ ] **Step 2: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*CameraRuntimeSnapshotTest' --tests '*DefaultCameraSessionRuntimeTest' --tests '*CameraRuntimeViewModelTest' --tests '*BrowseViewModelSnapshotTest'`

Expected: FAIL because `CameraExecutionState` and Runtime intent gateway do not exist.

- [ ] **Step 3: Add the minimal authoritative types**

```kotlin
sealed interface CameraExecutionState {
    data object Idle : CameraExecutionState
    data class Connecting(val attemptGeneration: Long) : CameraExecutionState
    data class SessionPrepared(val session: CameraSessionIdentity) : CameraExecutionState
    data class CatalogLoading(val session: CameraSessionIdentity, val previous: CameraCatalogIdentity?) : CameraExecutionState
    data class GalleryReady(val session: CameraSessionIdentity, val catalog: CameraCatalogIdentity) : CameraExecutionState
    data class QuickQuerying(val session: CameraSessionIdentity, val queryID: UUID) : CameraExecutionState
    data class DownloadAdmitting(val submissionID: UUID) : CameraExecutionState
    data class Downloading(val batchID: UUID) : CameraExecutionState
    data class Recovering(val batchID: UUID?, val kind: CameraRecoveryKind) : CameraExecutionState
    data class Terminating(val reason: String) : CameraExecutionState
    data class Failed(val failure: CameraRuntimeFailure) : CameraExecutionState
}

enum class CameraRecoveryKind { LOCAL_COMMIT, CAMERA_TRANSFER }

data class CameraSessionFence(val sessionID: UUID, val generation: Long) {
    init { require(generation > 0) }
}

data class CameraRuntimeFailure(
    val code: String,
    val message: String,
    val session: CameraSessionIdentity? = null,
)
```

Keep pairing/recovery offers as data projected beside `execution`; they must not independently authorize camera work.

- [ ] **Step 4: Replace callable GallerySession exposure**

Expose immutable state plus:

```kotlin
interface CameraGalleryIntentGateway {
    suspend fun submitViewport(handles: List<Long>, revision: Long): Boolean
    suspend fun activateHd(currentHandle: Long, mode: CameraGalleryHDPreviewMode): Boolean
    suspend fun exitHd(): Boolean
}
```

The gateway captures `CameraSessionFence + CameraCatalogIdentity` and rechecks Runtime phase before dispatch. Remove `CameraRuntimeClient.gallerySession` from UI-facing APIs; `CameraRuntimeViewModel`, `MainActivity`, and `BrowseViewModel` consume `galleryPresentation` only. Manual-download media lookup uses `galleryPresentation.catalog`, so no production caller remains on the removed session API.

Expose Runtime-owned immutable presentation:

```kotlin
data class CameraGalleryPresentation(
    val catalog: CameraGallerySnapshot?,
    val thumbnails: CameraGalleryThumbnailPipelineState,
    val hd: CameraGalleryHDPreviewSnapshot?,
    val mode: CameraGalleryMode,
)
```

`CameraSessionRuntime.galleryPresentation: StateFlow<CameraGalleryPresentation>` is the only UI read model. `CameraGallerySession` remains internal.

- [ ] **Step 5: Run GREEN and commit**

Run the Step 2 command. Expected: PASS.

Commit: `refactor(android): make runtime execution state authoritative`

## Task 2: Separate query identity, installed Gallery identity, and metadata revision

**Files:**
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeIdentity.kt`
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogModels.kt`
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaModels.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt`
- Modify: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiTransportOperations.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/quickdownload/QuickDownloadUseCase.kt`
- Test: `app/src/test/java/com/camtransfer/catalog/CameraCatalogRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/catalog/CameraCatalogHydrationTest.kt`
- Test: `app/src/test/java/com/camtransfer/quickdownload/QuickDownloadUseCaseTest.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaSchedulerTest.kt`
- Test: `app/src/test/java/com/camtransfer/media/wifi/VendorWifiTransportOperationsTest.kt`

- [ ] **Step 1: Write RED identity tests**

```kotlin
@Test fun ephemeralQueryDoesNotAdvanceInstalledGalleryIdentity() = runBlocking {
    val first = runtime.installGallery(runtime.query(gateway, "gallery", AUTHORITATIVE))
    runtime.query(gateway, "quick", EPHEMERAL)
    assertEquals(first.identity, runtime.publishedGallery.value!!.identity)
}

@Test fun metadataExpansionKeepsSnapshotIdAndIncrementsRevision() = runBlocking {
    val before = installedSnapshot()
    val after = expandOneBatch(before)
    assertEquals(before.identity, after.identity)
    assertEquals(before.metadataRevision + 1, after.metadataRevision)
}
```

- [ ] **Step 2: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*CameraCatalogRuntimeTest' --tests '*CameraCatalogHydrationTest' --tests '*QuickDownloadUseCaseTest' --tests '*CameraMediaSchedulerTest' --tests '*VendorWifiTransportOperationsTest'`

Expected: FAIL because query currently advances `catalogGeneration/snapshotID` and metadata changes `snapshotID`.

- [ ] **Step 3: Implement query resolution and install-only identity**

```kotlin
data class CameraCatalogQueryIdentity(val cameraID: String, val sessionID: UUID, val queryID: UUID, val queryFingerprint: String)
data class CameraCatalogResolution(val query: CameraCatalogQueryIdentity, val media: List<CameraMediaReference>, val kind: CatalogCandidateKind)
data class CameraGallerySnapshot(val identity: CameraCatalogIdentity, val media: List<CameraMediaReference>, val metadataRevision: Long = 0L)
```

`query()` returns resolution only. `installGallerySnapshot()` allocates the next generation and snapshot ID. Update `CameraCatalogQuery`, scheduler/transport gateways, Quick and Runtime consumers to use query identity. Failed/cancelled queries restore previous Runtime intent admission without replacing presentation.

- [ ] **Step 4: Keep cache identity stable**

Use `cameraID + sessionID + handle + mediaVariant`; remove metadata-revision/snapshot-ID invalidation for already stable encoded bytes.

- [ ] **Step 5: Run GREEN and commit**

Run Step 2. Expected: PASS.

Commit: `refactor(android): separate catalog query and gallery identity`

## Task 3: Runtime-owned Gallery mode, Thumbnail/HD pipelines, and encoded/decode states

**Files:**
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGallerySession.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGalleryThumbnailPipeline.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGalleryHDPreviewModels.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGalleryHDPreviewPipeline.kt`
- Create: `app/src/main/java/com/camtransfer/gallery/CameraGalleryDecodeRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraPreviewPayloadValidator.kt`
- Modify: `app/src/main/java/com/camtransfer/protocol/PtpCommands.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGalleryPresentation.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/BrowseScreen.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- Test: `app/src/test/java/com/camtransfer/gallery/CameraGallerySessionTest.kt`
- Test: `app/src/test/java/com/camtransfer/gallery/CameraGalleryThumbnailPipelineTest.kt`
- Test: `app/src/test/java/com/camtransfer/gallery/CameraGalleryHDPreviewPipelineTest.kt`
- Create: `app/src/test/java/com/camtransfer/gallery/CameraGalleryDecodeRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraPreviewPayloadValidatorTest.kt`
- Test: `app/src/test/java/com/camtransfer/protocol/CameraVendorThumbnailReadPolicyTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/BrowseViewModelSnapshotTest.kt`

- [ ] **Step 1: Write RED mode and cache tests**

Cover: latest viewport wins, same-handle single-flight, HD current-next-previous priority, activating HD joins Thumbnail/metadata, returning resumes only latest viewport, and metadata revision keeps caches.

```kotlin
@Test fun fullscreenPriorityUsesCatalogOrder() {
    assertEquals(listOf(3L, 4L, 2L), CameraGalleryHDPreviewFocusPolicy.fullscreen(media(1,2,3,4), 3)!!.priorityHandles())
}
```

- [ ] **Step 2: Write RED encoded/decode test**

```kotlin
@Test fun missingEoiCannotBecomeNormalDecodedReady() {
    val payload = byteArrayOf(0xff.toByte(), 0xd8.toByte()) + ByteArray(64 * 1024)
    assertTrue(CameraPreviewPayloadValidator.validate(payload) is CameraEncodedValidation.Incomplete)
    assertFalse(CameraPreviewPublicationPolicy.canPublishLoaded(CameraDecodedState.DegradedDecoded(payload.size)))
}
```

Also cover encoded-success/decode-null, decode exception, OOM classification, stale publication fence, decoded-cache eviction, and `DegradedDecoded` exclusion from normal caches.

- [ ] **Step 3: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*CameraGallerySessionTest' --tests '*CameraGalleryThumbnailPipelineTest' --tests '*CameraGalleryHDPreviewPipelineTest' --tests '*CameraGalleryDecodeRuntimeTest' --tests '*CameraPreviewPayloadValidatorTest' --tests '*CameraVendorThumbnailReadPolicyTest' --tests '*DefaultCameraSessionRuntimeTest' --tests '*BrowseViewModelSnapshotTest'`

- [ ] **Step 4: Implement minimal mode transition**

Runtime closes old mode intent admission, joins metadata, calls `CameraGallerySession.suspendAndJoinAll()`, then activates one pipeline. Thumbnail retry uses typed `CameraMediaFailureDisposition`, not message substring matching.

`CameraGalleryDecodeRuntime` owns background decode jobs and a variant-keyed decoded LRU. Thumbnail and HD keep separate task/loading/failed state while sharing only the decode executor/cache primitive. Publication requires current session/catalog fence.

- [ ] **Step 5: Migrate only safe WIP intent**

Port HD priority only. Defer RAW companion matching to Task 7 after the capability/Plan policy exists. Do not port `handle + 1` as a universal rule and do not port EOI appending.

- [ ] **Step 6: Run GREEN and commit**

Run Step 3. Expected: PASS.

Commit: `feat(android): close gallery thumbnail and hd pipelines`

## Task 4: Unified DownloadSubmission and terminal outcome router

**Files:**
- Modify: `app/src/main/java/com/camtransfer/download/DownloadModels.kt`
- Modify: `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeCommand.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/RuntimeJournal.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/entity/DownloadBatchEntity.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/dao/DownloadJournalDao.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/RoomRuntimeJournal.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/CamTransferDatabase.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeDatabaseFactory.kt`
- Modify: `app/build.gradle.kts`
- Add: `app/schemas/com.camtransfer.persistence.CamTransferDatabase/3.json`
- Test: `app/src/test/java/com/camtransfer/download/CameraDownloadRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/persistence/RoomRuntimeJournalTest.kt`
- Create: `app/src/test/java/com/camtransfer/runtime/service/CameraRuntimeDatabaseFactoryTest.kt`

- [ ] **Step 1: Write RED unified-entry tests**

Assert Manual, Quick, Recovery all call one `submitDownload`, persist `rootOrigin + attemptKind`, reject a new submission while a recoverable batch exists, and resolve stable identity to a fresh session locator.

- [ ] **Step 2: Write RED outcome matrix**

```kotlin
@Test fun quickUserCancelOverridesDisconnectPolicy() {
    assertEquals(ReturnToGallery, router.route(QUICK_DOWNLOAD, DISCONNECT_TO_HOME, USER_CANCELLED, transportHealthy = true))
}
```

Cover Completed, UserCancelled, Paused, NoMatch, QueryFailed, AdmissionRejected, FailedRecoverable, FailedTerminal, SystemStopped.

- [ ] **Step 3: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*CameraDownloadRuntimeTest' --tests '*DefaultCameraSessionRuntimeTest' --tests '*RoomRuntimeJournalTest' --tests '*CameraRuntimeDatabaseFactoryTest'`

- [ ] **Step 4: Implement DTO and router**

```kotlin
data class CameraDownloadSubmission(
    val submissionID: UUID,
    val rootOrigin: DownloadBatchOrigin,
    val attemptKind: DownloadAttemptKind,
    val requests: List<StableCameraDownloadRequest>,
    val completionPolicy: DownloadCompletionPolicy,
    val target: CameraDownloadTarget,
)
```

```kotlin
sealed interface CameraDownloadTarget {
    data class CameraSessionTarget(val fence: CameraSessionFence) : CameraDownloadTarget
    data class LocalCommitTarget(val persistedBatchID: UUID) : CameraDownloadTarget
}
```

`CameraDownloadBatchIdentity` contains persisted batch ID, root origin, attempt kind, completion policy, prior Gallery identity, and active target.

Pause retains recoverable state. Cancel is terminal but preserves completed staging/commit evidence. Do not claim byte-offset resume.

Keep the existing Room column/property `origin` as the persisted root origin; map it to domain field `rootOrigin` in `RoomRuntimeJournal` instead of renaming the column. Add only `attemptKind TEXT NOT NULL DEFAULT 'NORMAL'`. Bump `CamTransferDatabase` to version 3, register `MIGRATION_2_3` beside `MIGRATION_1_2`, add both migrations to the production `CameraRuntimeService` database builder, and export `3.json`.

Configure the Android unit-test source set in `app/build.gradle.kts` so `app/schemas` is packaged as test assets for Robolectric `MigrationTestHelper` (for example `sourceSets.getByName("test").assets.srcDir("schemas")`). Then create a real v2 database from the exported schema, migrate/reopen it, and prove old rows keep `origin` and receive `attemptKind=NORMAL`. Extract the production Room builder into `CameraRuntimeDatabaseFactory`; its test opens the factory database and proves the production chain includes `MIGRATION_1_2` and `MIGRATION_2_3`. Task 6 reuses the same harness/factory for v3.

- [ ] **Step 5: Run GREEN and commit**

Run Step 3. Expected: PASS.

Commit: `refactor(android): unify download submission and routing`

## Task 5: Quick Download product parity and persisted rule

**Files:**
- Modify: `app/src/main/java/com/camtransfer/quickdownload/QuickDownloadUseCase.kt`
- Create: `app/src/main/java/com/camtransfer/quickdownload/QuickDownloadRuleStore.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/ConnectScreen.kt`
- Modify: `app/src/main/java/com/camtransfer/MainActivity.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeNavigationEffect.kt`
- Create: `app/src/main/java/com/camtransfer/ui/QuickDownloadSettingsScreen.kt`
- Test: `app/src/test/java/com/camtransfer/quickdownload/QuickDownloadUseCaseTest.kt`
- Create: `app/src/test/java/com/camtransfer/quickdownload/QuickDownloadRuleStoreTest.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/CameraConnectionEntryPolicyTest.kt`
- Create: `app/src/test/java/com/camtransfer/ui/QuickDownloadSettingsPolicyTest.kt`
- Create: `app/src/test/java/com/camtransfer/runtime/CameraRuntimeNavigationEffectTest.kt`
- Create: `app/src/test/java/com/camtransfer/ui/MainActivityNavigationPolicyTest.kt`

- [ ] **Step 1: Write RED first-use/subsequent/settings tests**

```kotlin
@Test fun firstTapConfiguresAndStartsOriginalCamera() { assertEquals(ConfigureAndStart("camera-a"), policy.action(false, "camera-a")) }
@Test fun subsequentTapStartsSavedRule() { assertEquals(StartSaved("camera-a"), policy.action(true, "camera-a")) }
@Test fun settingsSaveDoesNotStart() { assertEquals(SaveOnly, policy.settingsAction()) }
```

- [ ] **Step 2: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*QuickDownloadUseCaseTest' --tests '*QuickDownloadRuleStoreTest' --tests '*CameraConnectionEntryPolicyTest' --tests '*QuickDownloadSettingsPolicyTest' --tests '*CameraRuntimeNavigationEffectTest' --tests '*MainActivityNavigationPolicyTest'`

- [ ] **Step 3: Implement App-global store and intents**

Use a named private `SharedPreferences` file with an explicit schema version. Persist `configured` separately from the default rule. Default: JPG, all dates, not downloaded, original, disconnect-to-home. `ConfigureAndStart(cameraID)` retains the clicked camera ID through save and dispatch. Unknown or corrupt values fall back to defaults with `configured=false`.

Create a settings destination with format/date/download-scope/quality/completion controls. `MainActivity` collects the one-shot Runtime navigation effect. First-use primary action is Save-and-Start; the independent settings entry is SaveOnly; back/cancel leaves the persisted rule unchanged. Tests cover round-trip, corrupt-value fallback, process recreation, and save-to-dispatch of the original camera ID.

The navigation effect carries a monotonically increasing effect ID and is acknowledged after routing. A recreated `MainActivity` must not replay an acknowledged Gallery/Home effect; `MainActivityNavigationPolicyTest` proves each Runtime outcome maps to exactly one destination.

- [ ] **Step 4: Ensure ephemeral behavior**

Quick query returns `CameraCatalogResolution(EPHEMERAL)`, never installs Gallery state, and submits through Task 4 only. Navigation is a one-shot Runtime effect.

- [ ] **Step 5: Run GREEN and commit**

Run Step 2. Expected: PASS.

Commit: `feat(android): align quick download product flow`

## Task 6: App-owned staging, MediaStore commit/readback, and local reconcile

**Files:**
- Modify: `app/src/main/java/com/camtransfer/download/DownloadSink.kt`
- Modify: `app/src/main/java/com/camtransfer/download/MediaStoreCollectionPolicy.kt`
- Modify: `app/src/main/java/com/camtransfer/download/MediaStoreDownloadSink.kt`
- Modify: `app/src/main/java/com/camtransfer/download/SafDocumentDownloadSink.kt`
- Modify: `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/RuntimeJournal.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/RoomRuntimeJournal.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/entity/DownloadCommitEntity.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/entity/RuntimeRecoveryEntity.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/dao/DownloadJournalDao.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/dao/RuntimeRecoveryDao.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/CamTransferDatabase.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeDatabaseFactory.kt`
- Add: `app/schemas/com.camtransfer.persistence.CamTransferDatabase/4.json`
- Test: `app/src/test/java/com/camtransfer/download/MediaStoreCollectionPolicyTest.kt`
- Test: `app/src/test/java/com/camtransfer/download/DownloadSinkReconciliationTest.kt`
- Test: `app/src/test/java/com/camtransfer/download/CameraDownloadRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/persistence/RoomRuntimeJournalTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/service/CameraRuntimeDatabaseFactoryTest.kt`

- [ ] **Step 1: Write RED collection and staging tests**

Recognized RAF `image/x-fuji-raf -> Images`; unknown binary -> Downloads. Assert staging path is under `filesDir/camera-download-staging`, never cache.

- [ ] **Step 2: Write RED failure/reconcile tests**

Cover provider insert exception, update count 0, post-publish `IS_PENDING != 0`, size mismatch, normalized MIME/name, crash after publish before journal completion, cancelled copy, and local reconcile without a camera gateway.

Keep the existing `download_commit.stagingUriOrPath` and `download_commit.commitPhase` DB column names; map them to domain names `appStagingPath` and `commitStage` in `RoomRuntimeJournal` without renaming/rebuilding those columns. Add the provider URI, error class/message, update count, expected bytes, and actual bytes as new nullable/defaulted commit columns.

Create singleton table `runtime_recovery` (`id=1`, `lastStopCause`, nullable `lastSessionID`, `lastGeneration`, `cameraRecoveryRequired`, nullable `activeBatchID`, `updatedAtEpochMillis`) with its own DAO and `RuntimeJournal` API. This record persists service/session stop evidence even when no download commit exists; batch/item/commit state remains in the existing download tables. Add a Room `3 -> 4` migration/reopen test with `MigrationTestHelper` and a real file-backed v3 database proving both the commit mappings and singleton runtime-recovery record survive process recreation. Update `CameraRuntimeDatabaseFactory` and its production-wiring test to require the complete `MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4` chain plus `RoomRuntimeJournal` and production `MediaStoreDownloadSink` wiring. Keep `SafDocumentDownloadSink` source-compatible and run its existing reconciliation tests. These v4 fields/tables are the final schema used by Task 8; Task 8 must not introduce an implicit v5.

- [ ] **Step 3: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*MediaStoreCollectionPolicyTest' --tests '*DownloadSinkReconciliationTest' --tests '*CameraDownloadRuntimeTest' --tests '*RoomRuntimeJournalTest' --tests '*CameraRuntimeDatabaseFactoryTest'`

- [ ] **Step 4: Implement durable staging and short commit critical section**

Transfer writes App file first. Persist provider URI before copy. Copy is cancellable. Only `publish -> readback -> journal transition` runs in `NonCancellable`. Readback validates pending, size, compatible MIME, and display name. Delete App staging only after `READBACK_VERIFIED`.

- [ ] **Step 5: Migrate WIP safely**

Reuse WIP evidence that a completed provider object can be adopted, but do not make the provider row the sole staging owner and do not abort/delete complete evidence on recoverable failure.

- [ ] **Step 6: Run GREEN and commit**

Run Step 3. Expected: PASS.

Commit: `feat(android): make media store commit recoverable`

## Task 7: Typed transport loss and production compatibility fail-closed

**Files:**
- Modify: `app/src/main/java/com/camtransfer/media/CameraTransportOperations.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionPlanResolver.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/CameraCompatibilityRegistry.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionPlan.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/FujifilmProtocolEngine.kt`
- Modify: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiCameraSessionFactory.kt`
- Modify: `app/src/main/java/com/camtransfer/ble/CameraVendorBleHandshakeMode.kt`
- Modify: `app/src/main/java/com/camtransfer/protocol/PtpCommands.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaSchedulerTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/connection/CameraConnectionPlanResolverTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/connection/CameraCompatibilityRegistryTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/connection/FujifilmProtocolEngineContractTest.kt`
- Test: `app/src/test/java/com/camtransfer/protocol/CameraVendorThumbnailReadPolicyTest.kt`

- [ ] **Step 1: Write RED transport ordering test**

Record events and assert `fence-invalidated, failure-published, transport-terminated, children-joined`; cleanup failure must not replace the original typed cause. Concurrent/repeated PTP and Wi-Fi fatal notifications must publish one typed failure and close physical transport exactly once.

- [ ] **Step 2: Write RED compatibility tests**

Required unresolved family/GATT/PTP facts reject the current barrier. RememberedGallery does not run pairing writes unless authorization facts explicitly require it. Generic strategies require explicit `requiredFacts` contracts.

- [ ] **Step 3: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*CameraMediaSchedulerTest' --tests '*DefaultCameraSessionRuntimeTest' --tests '*CameraConnectionPlanResolverTest' --tests '*CameraCompatibilityRegistryTest' --tests '*FujifilmProtocolEngineContractTest' --tests '*CameraVendorThumbnailReadPolicyTest'`

- [ ] **Step 4: Implement minimal fail-closed behavior**

Keep model name as a fact, never a Runtime branch key. Add explicit `requiredFacts` to Plan/strategy contracts and enforce them in Resolver and ProtocolEngine. RememberedGallery skips pairing writes unless authorization facts require them. Only now migrate RAW companion selection behind an explicit capability; never make `handle + 1` universal. Preserve typed `operation/causeKind/session/generation/commandID`. Publish failure before best-effort cleanup.

- [ ] **Step 5: Run GREEN and commit**

Run Step 3. Expected: PASS.

Commit: `fix(android): fail closed on terminal transport and unknown facts`

## Task 8: Foreground Service and cold-start recovery

**Files:**
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeServicePolicy.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeServiceController.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/CameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/download/MediaStoreDownloadSink.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/RuntimeJournal.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/RoomRuntimeJournal.kt`
- Modify: `app/src/main/java/com/camtransfer/MainActivity.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt`
- Modify: `app/src/main/AndroidManifest.xml`
- Test: `app/src/test/java/com/camtransfer/runtime/service/CameraRuntimeServicePolicyTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/service/CameraRuntimeClientTest.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/CameraRuntimeViewModelTest.kt`
- Test: `app/src/test/java/com/camtransfer/download/CameraDownloadRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/download/DownloadSinkReconciliationTest.kt`
- Create: `app/src/test/java/com/camtransfer/runtime/service/CameraRuntimeServiceLifecycleTest.kt`

- [ ] **Step 1: Write RED service-policy tests**

Assert live SessionPrepared/GalleryReady uses connectedDevice FGS; RecoveryOfferAvailable uses no FGS; LocalCommitRecovering never uses connectedDevice; unconfirmed CameraTransferRecoveryRequired does not create a session; confirmed CameraTransferRecovering does.

- [ ] **Step 2: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*CameraRuntimeServicePolicyTest' --tests '*CameraRuntimeServiceLifecycleTest' --tests '*DefaultCameraSessionRuntimeTest' --tests '*CameraRuntimeClientTest' --tests '*CameraRuntimeViewModelTest' --tests '*CameraDownloadRuntimeTest' --tests '*DownloadSinkReconciliationTest'`

- [ ] **Step 3: Implement started/bound lifecycle**

All Connect/Quick/Download/Recovery commands ensure a started service before dispatch. `onDestroy()` invalidates fence and persists stop cause before best-effort cleanup; it is not user cancel. Cold start automatically local-reconciles and never restores old sockets, PTP transaction IDs, lane, or fence.

Split Service entry explicitly: `CameraRuntimeServiceController.ensureCameraForegroundStarted()` is used only before commands that may create/hold a physical camera session and may start `connectedDevice` FGS; `CameraRuntimeClient.bindForForegroundLocalRecovery()` uses `bindService(BIND_AUTO_CREATE)` while the App is foreground and does not call `startForegroundService` or claim `connectedDevice`. If local recovery discovers missing camera bytes, it persists/publishes `CameraTransferRecoveryRequired` and stops; only the user's confirmed recovery command takes the camera-FGS path. Controller/client tests assert the exact Android API path and Service action for each case.

- [ ] **Step 4: Implement the selected local recovery execution**

Do not add WorkManager or `dataSync` FGS in this closure. `LocalCommitRecovering` runs only while the App is foreground and bound; when the App leaves foreground, cancel the provider copy at its cancellable boundary, persist the exact commit stage, and resume local-first on the next foreground/App creation. OEM kill is recovered on the next App/Service creation. `LocalCommitRecovering` never uses `connectedDevice`; camera reconnect waits for user confirmation.

`MainActivity` owns exactly one Activity-scoped instance via `private val runtimeViewModel by viewModels<CameraRuntimeViewModel>()`, passes that same instance into `CamTransferApp(runtimeVM = runtimeViewModel, ...)`, and forwards `onStart/onStop` through its single `CameraRuntimeClient` to `CameraSessionRuntime`; binding lifetime is not treated as foreground truth. The Runtime owns the transition and tells the download/commit owner to pause or resume. Add tests proving the same VM/client receives both UI commands and lifecycle signals, `foreground(false)` is observed before any further local-copy admission, background transition persists a resumable local-commit stage without user cancel, and the next foreground signal resumes without a camera gateway.

Add `suspend fun setAppForeground(isForeground: Boolean)` to `CameraSessionRuntime`; Client and ViewModel never cast to `DefaultCameraSessionRuntime`. `DefaultCameraSessionRuntime` is the sole lifecycle policy owner and delegates pause/resume to `CameraDownloadRuntime`/`MediaStoreDownloadSink` at the cancellable provider-copy boundary.

- [ ] **Step 5: Run GREEN and commit**

Run Step 2. Expected: PASS.

Commit: `feat(android): recover runtime across service recreation`

## Task 9: Structured Runtime diagnostics for device acceptance

**Files:**
- Modify: `app/src/main/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEvent.kt`
- Modify: `app/src/main/java/com/camtransfer/service/DiagnosticLog.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt`
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGalleryThumbnailPipeline.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGalleryHDPreviewPipeline.kt`
- Modify: `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/download/MediaStoreDownloadSink.kt`
- Modify: `app/src/main/java/com/camtransfer/quickdownload/QuickDownloadUseCase.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionOrchestrator.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/FujifilmProtocolEngine.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEventTest.kt`
- Test: `app/src/test/java/com/camtransfer/service/DiagnosticLogTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/connection/CameraConnectionOrchestratorTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/connection/FujifilmProtocolEngineContractTest.kt`

- [ ] **Step 1: Write RED event-schema tests**

Every event renders `event`, `sessionID`, `generation`, `executionState`, `owner`, optional handle, outcome, elapsedMs, and correlation IDs. Redaction tests must reject Wi-Fi credentials, BLE payload secrets, local full paths, and raw stack data.

- [ ] **Step 2: Run RED**

Run: `./gradlew :app:testDebugUnitTest --tests '*CameraRuntimeLogEventTest' --tests '*DiagnosticLogTest'`

- [ ] **Step 3: Wire production events**

Emit execution transition and connection barrier causal events from Orchestrator/ProtocolEngine; admission requested/granted/rejected/released; Catalog query/resolved/installed/metadata revision; Thumbnail/HD encoded/decode/failure; Quick rule/matched/no-match/routed; submission accepted/rejected; transfer verified; MediaStore started/published/readback/failed; user cancel/system stop; transport lost; service lifecycle/recovery. At Download admission close, emit one bounded `DOWNLOAD_GALLERY_REQUEST_SUMMARY` with accepted/rejected/requested counts so “zero Gallery camera requests” is positive evidence rather than absence of logs.

Use one injected telemetry sink; do not make each owner invent unrelated log strings.

- [ ] **Step 4: Verify causal fields and commit**

Run Step 2 plus `./gradlew :app:testDebugUnitTest --tests '*DefaultCameraSessionRuntimeTest' --tests '*CameraDownloadRuntimeTest' --tests '*CameraGalleryThumbnailPipelineTest' --tests '*CameraGalleryHDPreviewPipelineTest' --tests '*CameraConnectionOrchestratorTest' --tests '*FujifilmProtocolEngineContractTest'`. Each production-owner test injects one recording telemetry sink and asserts the actual Runtime, Catalog, Quick, MediaStore, Service, Orchestrator, and ProtocolEngine path emits the required event and correlation fields; DTO render tests alone are insufficient.

Commit: `feat(android): add terminal media runtime diagnostics`

## Task 10: Full review, automated gates, APK, phone, and camera evidence

**Files:**
- Review all files changed since `1176543e`
- Evidence output: `app/build/outputs/apk/debug/app-debug.apk`

- [ ] **Step 1: Request spec-compliance and code-quality review**

Review every requirement in the design and every migrated WIP item. Fix all Critical/Important findings with a new RED/GREEN cycle.

- [ ] **Step 2: Run targeted and full gates**

```bash
rm -f app/build/test-results/testDebugUnitTest/TEST-*.xml
./gradlew :app:testDebugUnitTest --console=plain
./gradlew :app:assembleDebug --console=plain
./gradlew :app:lintDebug --console=plain
git diff --check
python3 - <<'PY'
from pathlib import Path
from xml.etree import ElementTree

totals = {key: 0 for key in ("tests", "failures", "errors", "skipped")}
files = sorted(Path("app/build/test-results/testDebugUnitTest").glob("TEST-*.xml"))
assert files, "no fresh test XML files"
for path in files:
    root = ElementTree.parse(path).getroot()
    for key in totals:
        totals[key] += int(root.attrib.get(key, 0))
print({"xml_files": len(files), **totals})
assert totals["failures"] == totals["errors"] == 0
PY
```

Parse `app/build/test-results/testDebugUnitTest/TEST-*.xml` and report exact tests/failures/errors/skipped, including the actual count for each targeted suite. Do not infer counts from Gradle's success line.

- [ ] **Step 3: Record ancestry and APK**

```bash
git rev-parse HEAD
git merge-base HEAD 0dcec69011db28b3e762df70ae3ae4dd5560135f
git rev-list --left-right --count 0dcec69011db28b3e762df70ae3ae4dd5560135f...HEAD
APK_ABSOLUTE_PATH="$(pwd)/app/build/outputs/apk/debug/app-debug.apk"
shasum -a 256 "$APK_ABSOLUTE_PATH"
```

- [ ] **Step 4: Install and launch Xiaomi phone**

```bash
adb devices -l
DEVICE_SERIALS="$(adb devices -l | awk 'NR > 1 && $2 == "device" { print $1 }')"
DEVICE_COUNT="$(printf '%s\n' "$DEVICE_SERIALS" | awk 'NF { count++ } END { print count + 0 }')"
test "$DEVICE_COUNT" -eq 1
DEVICE_SERIAL="$DEVICE_SERIALS"
SDK_DIR="$(sed -n 's/^sdk.dir=//p' local.properties)"
APK_ANALYZER="$SDK_DIR/cmdline-tools/latest/bin/apkanalyzer"
test -x "$APK_ANALYZER"
APK_ABSOLUTE_PATH="$(pwd)/app/build/outputs/apk/debug/app-debug.apk"
APK_VERSION_NAME="$($APK_ANALYZER manifest version-name "$APK_ABSOLUTE_PATH")"
APK_VERSION_CODE="$($APK_ANALYZER manifest version-code "$APK_ABSOLUTE_PATH")"
APK_SHA256="$(shasum -a 256 "$APK_ABSOLUTE_PATH" | awk '{print $1}')"
RUN_TIMESTAMP="$(date +%Y%m%d-%H%M%S)"
APK_SHA_PREFIX="$(printf '%.12s' "$APK_SHA256")"
DEVICE_LOG_DIR="$(pwd)/tmp/device-logs/android-terminal-closure/${RUN_TIMESTAMP}-${DEVICE_SERIAL}-${APK_VERSION_NAME}-${APK_SHA_PREFIX}"
DEVICE_LOG_PATH="$DEVICE_LOG_DIR/runtime.log"
mkdir -p "$DEVICE_LOG_DIR"
adb -s "$DEVICE_SERIAL" install -r "$APK_ABSOLUTE_PATH"
adb -s "$DEVICE_SERIAL" shell pm path com.camtransfer
INSTALLED_PACKAGE="$(adb -s "$DEVICE_SERIAL" shell dumpsys package com.camtransfer | rg 'versionName=|versionCode=' | tr -d '\r')"
printf '%s\n' "$INSTALLED_PACKAGE"
printf '%s\n' "$INSTALLED_PACKAGE" | rg "versionName=${APK_VERSION_NAME}"
printf '%s\n' "$INSTALLED_PACKAGE" | rg "versionCode=${APK_VERSION_CODE}"
adb -s "$DEVICE_SERIAL" logcat -c
adb -s "$DEVICE_SERIAL" shell mkdir -p /sdcard/Download/camtransfer-terminal-closure
adb -s "$DEVICE_SERIAL" shell rm -f /sdcard/Download/camtransfer-terminal-closure/runtime.log
DEVICE_LOGCAT_PID="$(adb -s "$DEVICE_SERIAL" shell 'logcat -f /sdcard/Download/camtransfer-terminal-closure/runtime.log -v threadtime >/dev/null 2>&1 & echo $!' | tr -d '\r')"
case "$DEVICE_LOGCAT_PID" in ''|*[!0-9]*) exit 1 ;; esac
adb -s "$DEVICE_SERIAL" shell ps -A | rg "[[:space:]]${DEVICE_LOGCAT_PID}[[:space:]].*logcat"
adb -s "$DEVICE_SERIAL" shell am force-stop com.camtransfer
adb -s "$DEVICE_SERIAL" shell log -t CamTransferAcceptance "LAUNCH_BEGIN"
adb -s "$DEVICE_SERIAL" shell monkey -p com.camtransfer -c android.intent.category.LAUNCHER 1
adb -s "$DEVICE_SERIAL" shell pidof com.camtransfer
adb -s "$DEVICE_SERIAL" shell dumpsys activity activities | rg 'mResumedActivity|topResumedActivity' | rg 'com.camtransfer'
adb -s "$DEVICE_SERIAL" shell log -t CamTransferAcceptance "LAUNCH_END"
# Complete launch/camera actions, then stop only the recorded device-side logcat process.
adb -s "$DEVICE_SERIAL" shell kill -0 "$DEVICE_LOGCAT_PID"
adb -s "$DEVICE_SERIAL" shell kill "$DEVICE_LOGCAT_PID"
! adb -s "$DEVICE_SERIAL" shell kill -0 "$DEVICE_LOGCAT_PID" 2>/dev/null
adb -s "$DEVICE_SERIAL" pull /sdcard/Download/camtransfer-terminal-closure/runtime.log "$DEVICE_LOG_PATH"
test -s "$DEVICE_LOG_PATH"
rg 'CamTransferAcceptance: LAUNCH_BEGIN' "$DEVICE_LOG_PATH"
rg 'CamTransferAcceptance: LAUNCH_END' "$DEVICE_LOG_PATH"
! rg 'FATAL EXCEPTION|Process: com.camtransfer.*has died' "$DEVICE_LOG_PATH"
shasum -a 256 "$DEVICE_LOG_PATH"
adb -s "$DEVICE_SERIAL" shell getprop ro.product.model
adb -s "$DEVICE_SERIAL" shell getprop ro.build.version.release
adb -s "$DEVICE_SERIAL" shell getprop ro.build.display.id
```

If unlock/confirmation is required, finish all other gates first, then ask the user.

- [ ] **Step 5: Run real-camera matrix when available**

Start continuous logcat before touching the camera and save it at the Step 4 absolute `$DEVICE_LOG_PATH`. Record matrix start/end markers. Success predicates are the Task 9 structured events for BLE, Wi-Fi, PTP, Catalog counts, JPG input/output/unknown, Thumbnail scroll/revisit, Thumbnail-to-HD current/adjacent, HD list/fullscreen, Manual original/compressed, Quick first/subsequent, zero Gallery camera requests during Download, MediaStore published/readback, user cancel, network loss, local reconcile, confirmed camera recovery, and Gallery/Home routing. Any row without matching begin/end/outcome events is `未验证`.

Before each named matrix row run `adb -s "$DEVICE_SERIAL" shell log -t CamTransferAcceptance "MATRIX_${ROW}_BEGIN"`; perform the recorded user/camera action; then inject `MATRIX_${ROW}_END`. Save camera model/firmware, correlation ID, begin/end timestamps, expected events, observed outcome, and artifact path. For process recreation, execute `adb -s "$DEVICE_SERIAL" shell am force-stop com.camtransfer`, relaunch with the Step 4 `monkey` command, and require `PROCESS_RECREATED` plus the expected local-reconcile/recovery-offer event. For network loss, disable the camera Wi-Fi/PTP link during an admitted operation and require the typed transport-loss ordering from Task 7. During download, require `DOWNLOAD_GALLERY_REQUEST_SUMMARY requested=0 accepted=0`; absence of Gallery log lines is not proof. Any missing begin/end/correlation/outcome remains `未验证`.

- [ ] **Step 6: Final commit only after fresh verification**

Commit any verification-driven fixes with scoped files. Do not merge/push main and do not upload a store build.
