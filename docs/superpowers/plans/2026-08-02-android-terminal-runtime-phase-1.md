# Android Terminal Runtime Phase 1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace Android's page-owned wireless connection, Gallery, and manual-download path with one Service-hosted `CameraSessionRuntime` vertical slice whose commands, physical media lane, persistent queue, recovery, and UI snapshots have one owner.

**Architecture:** Build the new route behind pure Kotlin contracts first, then connect the existing proven BLE/Wi-Fi/PTP protocol code as a transport adapter. The old UI route remains untouched only while the new graph is incomplete; the first production wiring switches the entire connect → catalog → gallery → manual download → recovery chain at once, after which the old ViewModel/Service owners are deleted rather than bridged.

**Tech Stack:** Kotlin 2.0.21, coroutines/Flow 1.9.0, Android Lifecycle Service 2.8.7, Room 2.6.1 with KSP, DataStore 1.2.1, JUnit 4, Compose, MediaStore and SAF.

---

## Non-negotiable cutover rules

- There is no production path in which an old ViewModel calls the new Runtime while still owning connection, Catalog, or download state.
- `CameraRuntimeService` creates the only application-process Runtime instance.
- Only `SessionMutationCoordinator` installs or tears down `ActiveCameraSession`.
- Only `CameraMediaScheduler` can enter its private `CameraMediaCommandLane`.
- `CameraCatalogRuntime`, `CameraGallerySession`, and `CameraDownloadRuntime` receive scoped gateways, never a PTP connection or lane.
- Every asynchronous publication validates `sessionID + generation`; Gallery publications additionally validate `CameraCatalogIdentity`.
- Room is authoritative for accepted side-effect commands, download batches/items/commits, and recovery. DataStore remains settings-only.
- A phase checkpoint may add unused foundations, but no checkpoint may expose a second production Owner.

## Verification commands

All commands run from this worktree:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest
```

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
assembleDebug lintDebug
```

Instrumented tests use `connectedDebugAndroidTest` only when an Android device or emulator is actually present. X-T5 acceptance remains a separate physical-device gate.

### Task 1: Runtime contracts, identities, snapshots, and command replay policy

**Files:**
- Create: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeCommand.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeIdentity.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeSnapshot.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeCommandReplayPolicy.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/CameraRuntimeSnapshotTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/CameraRuntimeCommandReplayPolicyTest.kt`

- [ ] **Step 1: Write failing snapshot tests**

Cover these exact rules:

```kotlin
assertFalse(CameraRuntimeSnapshot.initial().galleryReady)
assertFalse(snapshot(session = readySession, catalog = absentCatalog).galleryReady)
assertFalse(snapshot(session = readySession, catalog = currentPublished, download = stopping).galleryReady)
assertTrue(snapshot(session = readySession, catalog = currentPublished, download = idle).galleryReady)
assertFalse(snapshot(session = newSession, catalog = oldSessionPublished, download = idle).galleryReady)
```

- [ ] **Step 2: Run focused tests and verify RED**

Run `testDebugUnitTest --tests 'com.camtransfer.runtime.CameraRuntimeSnapshotTest'`. Expected: compilation fails because the runtime contract types do not exist.

- [ ] **Step 3: Add minimal immutable contracts**

Define:

```kotlin
data class CameraSessionIdentity(
    val sessionID: UUID,
    val cameraID: String,
    val transport: CameraTransportKind,
    val generation: Long,
)

sealed interface CameraSessionState {
    data object Idle : CameraSessionState
    data class Connecting(val generation: Long) : CameraSessionState
    data class TransportReady(val identity: CameraSessionIdentity) : CameraSessionState
    data class Disconnecting(val identity: CameraSessionIdentity?) : CameraSessionState
    data class Failed(val identity: CameraSessionIdentity?, val issueID: UUID) : CameraSessionState
}

data class CameraCatalogIdentity(
    val cameraID: String,
    val sessionID: UUID,
    val catalogGeneration: Long,
    val snapshotID: UUID,
    val queryFingerprint: String,
)
```

Represent Catalog, Download, Recovery, and Foreground Execution as orthogonal sealed states. Implement `galleryReady` as a derived property requiring a matching `TransportReady` identity, current-session published Catalog, and a Download state that is not `Stopping` or `Recovering`.

- [ ] **Step 4: Add failing replay tests**

Test `Execute`, `Replay`, and `FingerprintConflict` for `(commandType, idempotencyKey, payloadFingerprint)`.

- [ ] **Step 5: Implement the replay policy**

Use a pure decision type:

```kotlin
sealed interface CameraRuntimeReplayDecision {
    data object Execute : CameraRuntimeReplayDecision
    data class Replay(val commandID: UUID, val resultReference: String?) : CameraRuntimeReplayDecision
    data class FingerprintConflict(val existingCommandID: UUID) : CameraRuntimeReplayDecision
}
```

The policy must compare both command type and canonical fingerprint; it must never return an old result for a different payload.

- [ ] **Step 6: Run both focused test classes and commit**

Commit message: `feat(android): define terminal runtime contracts`.

### Task 2: Room Runtime Journal and one-time legacy import boundary

**Files:**
- Modify: `app/build.gradle.kts`
- Create: `app/src/main/java/com/camtransfer/persistence/CamTransferDatabase.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/entity/RuntimeCommandEntity.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/entity/DownloadBatchEntity.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/entity/DownloadItemEntity.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/entity/DownloadCommitEntity.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/entity/DownloadedMediaEntity.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/dao/RuntimeCommandDao.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/dao/DownloadJournalDao.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/RuntimeJournal.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/RoomRuntimeJournal.kt`
- Create: `app/src/main/java/com/camtransfer/persistence/LegacyRuntimeDataMigrator.kt`
- Test: `app/src/test/java/com/camtransfer/persistence/RuntimeJournalContractTest.kt`
- Test: `app/src/androidTest/java/com/camtransfer/persistence/CamTransferDatabaseTest.kt`

- [ ] **Step 1: Add test-only Room/Android dependencies**

Add `testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")`, `androidTestImplementation("androidx.room:room-testing:2.6.1")`, AndroidX test runner/core, and configure the instrumentation runner.

- [ ] **Step 2: Write failing journal contract tests**

Require atomic command acceptance, same-key replay, fingerprint conflict, `stateVersion` compare-and-set, stable batch ordinal, and a single recoverable non-terminal batch.

- [ ] **Step 3: Define Room entities and constraints**

Use `UNIQUE(type, idempotencyKey)`, `UNIQUE(batchID, ordinal)`, and `UNIQUE(batchID, batchMediaKey)`. Store byte counts and media sizes as `Long`. A nullable `stableMediaKey` never qualifies for automatic cross-session recovery.

- [ ] **Step 4: Implement transaction-backed Journal operations**

The interface exposes `acceptCommand`, `completeCommand`, `createBatch`, `compareAndSetItemState`, `recordCommitPhase`, `findRecoverableBatch`, and `discardRecoverableBatch`. Every side-effect boundary writes Room before publishing Runtime state.

- [ ] **Step 5: Add migration fixture tests**

Import paired-camera identity, terminal identity, folder settings, and only camera-scoped completed history. Name/endpoint-only identities become `EPHEMERAL`; unscoped history becomes display-only and cannot satisfy “not downloaded”. Mark the migration version only after the Room transaction succeeds.

- [ ] **Step 6: Run unit and instrumented tests when available; commit**

Commit message: `feat(android): persist runtime journal and recovery facts`.

### Task 3: Scheduler, private media lane, scoped gateways, and cancellation drain

**Files:**
- Create: `app/src/main/java/com/camtransfer/media/CameraMediaModels.kt`
- Create: `app/src/main/java/com/camtransfer/media/CameraMediaGateways.kt`
- Create: `app/src/main/java/com/camtransfer/media/CameraTransportOperations.kt`
- Create: `app/src/main/java/com/camtransfer/media/CameraMediaScheduler.kt`
- Create: `app/src/main/java/com/camtransfer/media/internal/CameraMediaCommandLane.kt`
- Create: `app/src/main/java/com/camtransfer/media/ActiveCameraSession.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaSchedulerTest.kt`
- Test: `app/src/test/java/com/camtransfer/media/CameraMediaArchitectureTest.kt`

- [ ] **Step 1: Write failing lane ordering and exclusivity tests**

Use `FakeTransportScript` to prove physical operations never overlap, download exclusive cancels and joins admitted Gallery work, Catalog mutation excludes thumbnail/preview insertion, and reentrant lane entry is rejected.

- [ ] **Step 2: Verify RED**

Expected failure: scheduler and scoped gateway types do not exist.

- [ ] **Step 3: Implement a scheduler-owned private lane**

`CameraMediaCommandLane` is `internal` under `media.internal`; its entry token constructor is private to the scheduler package. `CameraTransportOperations` methods require `CameraCommandContext`. Domain code receives only `CatalogMediaGateway`, `GalleryMediaGateway`, or `DownloadMediaGateway`.

- [ ] **Step 4: Implement priorities and safe termination**

Admission order is download exclusive, Catalog mutation, explicit preview, visible HD, visible thumbnail, details, prefetch, keep-alive. Cancellation completes only after `CameraTransportOperations` reports `Drained` or `Closed`.

- [ ] **Step 5: Add source-boundary architecture assertions**

Assert ViewModel/UI packages do not import `CameraTransportOperations`, `CameraMediaCommandLane`, `PtpConnection`, or `PtpCommands`; only the scheduler package references the lane.

- [ ] **Step 6: Run focused tests and commit**

Commit message: `feat(android): add single media scheduler and lane`.

### Task 4: Wi-Fi transport adapter over proven BLE/Wi-Fi/PTP behavior

**Files:**
- Create: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiPtpSession.kt`
- Create: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiTransportOperations.kt`
- Modify: `app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionCoordinator.kt`
- Modify: `app/src/main/java/com/camtransfer/service/gallery/PtpCameraGallerySource.kt`
- Modify: `app/src/main/java/com/camtransfer/service/CameraService.kt`
- Test: `app/src/test/java/com/camtransfer/media/wifi/VendorWifiTransportOperationsTest.kt`

- [ ] **Step 1: Write failing adapter tests**

Prove connect/open returns `TransportReady` without claiming Gallery readiness, Catalog preserves the verified `9050 → D22B → 9053 → D620 → D621` route, every PTP operation carries a scheduler context, original/compressed download streams to a sink, and close is exactly-once.

- [ ] **Step 2: Extract transport-neutral ports without changing wire behavior**

Move orchestration ownership out of `CameraService`; retain the existing scanner, handshake, `WifiConnector`, `PtpConnection`, `PtpCommands`, and `PtpCameraGallerySource` implementation behind `VendorWifiPtpSession`.

- [ ] **Step 3: Implement `VendorWifiTransportOperations`**

Translate scoped commands to existing proven protocol calls. Do not add a second mutex or queue; the low-level PTP mutex remains only a wire-safety assertion.

- [ ] **Step 4: Run protocol, connection, gallery, and adapter tests; commit**

Commit message: `refactor(android): move wifi ptp behind runtime transport`.

### Task 5: Session mutation coordinator and active-session generation fencing

**Files:**
- Create: `app/src/main/java/com/camtransfer/runtime/SessionMutationCoordinator.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/CameraSessionFactory.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/SessionMutationCoordinatorTest.kt`

- [ ] **Step 1: Write failing mutation tests**

Cover one mutation at a time, stale BLE/Wi-Fi/PTP callback rejection, strict expected-camera matching, atomic active-session install, disconnect order (`fence → cancel/join children → physical close`), and repeated disconnect sharing one termination result.

- [ ] **Step 2: Implement coordinator-owned generation**

The coordinator increments mutation/session generation before cancellation. A successful connection creates a fresh UUID session and installs exactly one `ActiveCameraSession`; a failed or cancelled connection removes callbacks and partial transports before returning idle.

- [ ] **Step 3: Run focused tests and commit**

Commit message: `feat(android): centralize camera session mutation`.

### Task 6: Catalog Runtime and Gallery Session

**Files:**
- Create: `app/src/main/java/com/camtransfer/catalog/CameraCatalogModels.kt`
- Create: `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- Create: `app/src/main/java/com/camtransfer/gallery/CameraGallerySession.kt`
- Move/refactor: `app/src/main/java/com/camtransfer/viewmodel/gallery/*` into `catalog` or `gallery` packages according to ownership
- Test: `app/src/test/java/com/camtransfer/catalog/CameraCatalogRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/gallery/CameraGallerySessionTest.kt`

- [ ] **Step 1: Write failing Catalog publication tests**

Require immutable candidate validation, explicit Gallery installation, one Catalog generation owner, quick/ephemeral results never satisfying `galleryReady`, and old snapshot callbacks never mutating presentation.

- [ ] **Step 2: Implement `CameraCatalogRuntime`**

It owns Catalog generation, validation, publication, and leases. Adapter/query helpers return candidates only. `installGallerySnapshot` is the only operation that changes the published Gallery identity.

- [ ] **Step 3: Write failing Gallery pipeline tests**

Prove thumbnail and HD tasks/caches are independent, only the visible mode submits new reads, stale Catalog identity cannot publish, and Gallery exit emits a Runtime disconnect command rather than closing transport.

- [ ] **Step 4: Implement `CameraGallerySession` and migrate reusable controllers**

Keep selection and presentation state in Gallery; keep physical reads in the scoped gateway. Remove any `CameraFileSource` ownership from Gallery controllers.

- [ ] **Step 5: Run focused and existing Gallery tests; commit**

Commit message: `feat(android): add catalog and gallery runtimes`.

### Task 7: Download Runtime, MediaStore/SAF sinks, and reconciliation

**Files:**
- Create: `app/src/main/java/com/camtransfer/download/DownloadModels.kt`
- Create: `app/src/main/java/com/camtransfer/download/DownloadSink.kt`
- Create: `app/src/main/java/com/camtransfer/download/MediaStoreDownloadSink.kt`
- Create: `app/src/main/java/com/camtransfer/download/SafDocumentDownloadSink.kt`
- Create: `app/src/main/java/com/camtransfer/download/DownloadRecoveryPolicy.kt`
- Create: `app/src/main/java/com/camtransfer/download/CameraDownloadRuntime.kt`
- Test: `app/src/test/java/com/camtransfer/download/CameraDownloadRuntimeTest.kt`
- Test: `app/src/androidTest/java/com/camtransfer/download/DownloadSinkReconciliationTest.kt`

- [ ] **Step 1: Write failing batch/item state-machine tests**

Require one non-terminal batch, immutable ordinal/media key, stateVersion CAS, sequential writes, commit-before-completed, cancel safe-boundary wait, transport-loss recovery marking, and repeated command replay.

- [ ] **Step 2: Implement one Download Owner**

Manual submissions persist the batch before queue publication. The Runtime acquires one download-exclusive gateway, writes items sequentially, and publishes state only after Journal transitions succeed.

- [ ] **Step 3: Write crash-window sink tests**

Inject death after `intentPersisted`, provider allocation before URI persistence, `sinkAllocated`, `bytesComplete`, provider commit, and DB completion. Reconciliation must adopt by deterministic allocation key and never create duplicate final files.

- [ ] **Step 4: Implement MediaStore and SAF sink protocols**

MediaStore uses `IS_PENDING=1`; SAF verifies persisted permission and uses a deterministic staging key. Completed history includes `cameraID`; session-only identities are display-only across sessions.

- [ ] **Step 5: Run download, sink, and existing file-policy tests; commit**

Commit message: `feat(android): persist manual download runtime`.

### Task 8: Actor Runtime and full vertical integration

**Files:**
- Create: `app/src/main/java/com/camtransfer/runtime/CameraSessionRuntime.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/CameraRuntimeReducer.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/CameraRuntimeVerticalSliceTest.kt`

- [ ] **Step 1: Write failing Actor and idempotency tests**

Prove sequential command handling, Journal-before-side-effect admission, replay after Runtime reconstruction, conflict on changed fingerprint, stale session result cleanup without publication, and one termination task for repeated cancel/disconnect.

- [ ] **Step 2: Implement the Actor/Reducer Runtime**

Use one mailbox and one owned scope. Commands call Mutation, Catalog, Gallery, and Download child runtimes; children return typed events. Reducer is the only writer of `CameraRuntimeSnapshot`.

- [ ] **Step 3: Add the complete fake-transport vertical test**

Execute connect → transportReady → Catalog candidate → explicit install → Gallery thumbnail → manual batch → download-exclusive cancellation/join → sink commit → completion → disconnect. Assert one physical lane, one batch, and no stale publication.

- [ ] **Step 4: Run Runtime and full unit tests; commit**

Commit message: `feat(android): integrate terminal camera runtime`.

### Task 9: Foreground Service host, Binder client, and lifecycle matrix

**Files:**
- Create: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeClient.kt`
- Create: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeServiceController.kt`
- Modify: `app/src/main/AndroidManifest.xml`
- Test: `app/src/test/java/com/camtransfer/runtime/service/CameraRuntimeServicePolicyTest.kt`
- Test: `app/src/androidTest/java/com/camtransfer/runtime/service/CameraRuntimeServiceTest.kt`

- [ ] **Step 1: Write lifecycle policy tests**

Cover bound-idle stop, connecting notification deadline, Wi-Fi lock only after media session readiness, connected/download foreground, stopping cleanup, `START_NOT_STICKY`, null Intent recovery offer only, and idempotent notification actions.

- [ ] **Step 2: Implement the thin platform host**

The Service owns the Runtime scope, notification, WakeLock/Wi-Fi Lock, and Binder. It delegates every business command to Runtime and never contains Catalog or download loops.

- [ ] **Step 3: Implement Runtime Client**

Client binding exposes snapshot `StateFlow` and typed `send`; Activity/ViewModels never see Service, PTP, BLE, Wi-Fi, USB, or sink objects.

- [ ] **Step 4: Replace the manifest Service declaration and run tests; commit**

Commit message: `feat(android): host camera runtime in foreground service`.

### Task 10: Atomic UI cutover and old Owner deletion

**Files:**
- Modify: `app/src/main/java/com/camtransfer/MainActivity.kt`
- Create: `app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/ConnectScreen.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/BrowseScreen.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/TransferScreen.kt`
- Delete: `app/src/main/java/com/camtransfer/viewmodel/ConnectionViewModel.kt`
- Delete: `app/src/main/java/com/camtransfer/viewmodel/TransferViewModel.kt`
- Delete: `app/src/main/java/com/camtransfer/service/TransferService.kt`
- Delete: `app/src/main/java/com/camtransfer/service/CameraSessionKeepAliveService.kt`
- Delete or reduce to presentation-only: `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- Update tests under `app/src/test/java/com/camtransfer/viewmodel`, `service`, and `ui`

- [ ] **Step 1: Write failing owner-graph tests**

Assert there is one Runtime Service declaration; Activity/ViewModel/UI do not instantiate `CameraService`, `TransferService`, `WiredCameraService`, `PtpConnection`, or `CameraFileSource`; and `prepareGalleryLoadingForTransfer` no longer exists.

- [ ] **Step 2: Switch all three screens to one Runtime ViewModel**

The ViewModel binds the client, submits commands, and maps immutable Runtime snapshots to presentation state. Screen navigation derives from Runtime state and explicit completion results, never from direct physical callbacks.

- [ ] **Step 3: Delete old owners in the same commit**

Remove ViewModel scopes that own connection/download jobs, the in-memory transfer queue, keep-alive-only Service, source switching, and MainActivity's Gallery-pause/download orchestration.

- [ ] **Step 4: Run all unit tests, assemble, and Lint; commit**

Commit message: `refactor(android): cut over to terminal runtime owner`.

### Task 11: Process-death recovery and upgrade-install proof

**Files:**
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt`
- Modify: `app/src/main/java/com/camtransfer/persistence/LegacyRuntimeDataMigrator.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/CameraRuntimeRecoveryTest.kt`
- Test: `app/src/androidTest/java/com/camtransfer/runtime/CameraRuntimeProcessDeathTest.kt`
- Test fixtures: `app/src/androidTest/assets/legacy-runtime-fixtures/*`

- [ ] **Step 1: Write recovery-offer tests**

Service/Runtime reconstruction finds a recoverable batch and publishes `offerAvailable` without reconnecting. Confirmation requires matching `cameraID`, creates a new session UUID, re-resolves stable media identities, cleans/adopts sink state, and retains original batch ID/origin/ordinal/completion policy.

- [ ] **Step 2: Implement explicit confirm/discard recovery commands**

Discard deletes pending task facts and uncommitted outputs but preserves completed history. Ambiguous or low-confidence media never auto-resumes.

- [ ] **Step 3: Verify upgrade fixtures and commit**

Commit message: `feat(android): recover persisted downloads after process death`.

### Task 12: Final automated, architecture, and physical-device gates

**Files:**
- Modify: `docs/android-current-execution-logic.md`
- Create: `docs/verification/2026-08-02-android-terminal-runtime-phase-1.md`

- [ ] **Step 1: Run all automated gates fresh**

Run `testDebugUnitTest assembleDebug lintDebug`, record actual test count/failures/errors/skips, and run `connectedDebugAndroidTest` only when a device is listed by `adb devices -l`.

- [ ] **Step 2: Run source ownership searches**

Verify exactly one Runtime owner and no UI/ViewModel imports of PTP/MTP/BLE/Wi-Fi/file-download APIs. Verify only Scheduler accesses the private lane and only TransportOperations access physical protocols.

- [ ] **Step 3: Run Android + X-T5 phase-1 acceptance**

Prove wireless pair/reconnect, first Catalog readiness, thumbnail/HD/manual download switching, background/lock screen, process-kill recovery, transport loss recovery, and two-camera history isolation. Record logs containing redacted camera/session/generation/command/batch identities.

- [ ] **Step 4: Request code review, resolve findings, and commit evidence**

Commit message: `docs(android): verify terminal runtime phase one`.

## Plan self-review

- Spec coverage: phase 1's Service, Runtime, mutation coordinator, one scheduler/lane, Wi-Fi adapter, Catalog, Gallery, manual download, Room, sinks, recovery, UI cutover, and old-owner deletion each have an implementation and proof task.
- Placeholder scan: no `TBD`, deferred implementation, or compatibility bridge is permitted.
- Type consistency: `CameraSessionIdentity`, `CameraCatalogIdentity`, scoped gateways, command envelope/replay decision, Runtime snapshot, Journal, and child Runtime names remain stable across tasks.
- Scope: quick download, Billing behavior, proofing write-back, and USB terminal adapter remain phases 2–5; phase 1 only keeps their architectural extension points and must not speculate implementations.
