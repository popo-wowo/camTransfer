# Android Dynamic Multimodel Connection Terminal Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Execute with TDD and review checkpoints.

**Goal:** 在保留 7952451c Runtime 成果的基础上，合并 origin/main@0dcec690，建立动态 Facts/Registry/Plan/Resolver、唯一 Connection Orchestrator/ExecutionState/Protocol Engine，并收口 CatalogReady 与旧连接旁路。

**Architecture:** 先完成纯领域 compatibility 类型和 Resolver，再用 fake Engine 实现唯一 Orchestrator；之后串行迁移 Mutation/PreparedSession/真实 BLE-Wi-Fi-PTP adapter。Orchestrator 只准备 Session，Catalog 由 Runtime 安装 Active Session 后显式启动；所有媒体操作继续走唯一 Scheduler/lane。Quick Download 属于后续独立计划。

**Tech Stack:** Kotlin 2.0.21, Android SDK 35, Room, Coroutines, JUnit4/Robolectric, Gradle 8.9, Android foreground Service, BLE/Wi-Fi/PTP adapters.

---

## Task 0: Baseline seal and main merge

**Files**

- Modify: app/src/main/AndroidManifest.xml
- Create: docs/verification/2026-08-12-android-dynamic-multimodel-baseline.md

- [x] Step 0.1: Run the recorded old-WIP status/hash script and record delivery branch, HEAD, origin/main, ancestry and ahead/behind counts. Expected: delivery HEAD e079befc, old WIP HEAD 7952451c, old WIP hashes unchanged.
- [x] Step 0.2: Run git merge --no-ff origin/main -m "merge: sync Android terminal with latest main". Keep Runtime Service declaration from Android and icon/roundIcon from main. Do not touch iOS or old WIP.
- [x] Step 0.3: Record merge SHA, conflict files, WIP hashes, and toolchain fact: gradle/wrapper/gradle-wrapper.jar is absent in HEAD and origin/main; local Gradle 8.9 is /Users/g01d-01-1224/.gradle/wrapper/dists/gradle-8.9-bin/78qddjpeqn5v6yec3xb8kv9ca/gradle-8.9/bin/gradle.
- [x] Step 0.4: Run the local Gradle binary separately for :app:testDebugUnitTest, :app:assembleDebug, and :app:lintDebug. Summarize JUnit XML tests/failures/errors/skipped. If dependency/toolchain fails, record exact error and stop before architecture changes.
- [x] Step 0.5: Commit the baseline report and merge resolution.

## Task 1: Pure compatibility domain (parallel-safe after Task 0)

**Files**

- Create: app/src/main/java/com/camtransfer/runtime/connection/CameraCompatibilityFacts.kt
- Create: app/src/main/java/com/camtransfer/runtime/connection/CameraCompatibilityRegistry.kt
- Create: app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionPlan.kt
- Create: app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionPlanResolver.kt
- Create: app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionBarrier.kt
- Create: app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionExecutionState.kt
- Test: app/src/test/java/com/camtransfer/runtime/connection/CameraCompatibilityRegistryTest.kt
- Test: app/src/test/java/com/camtransfer/runtime/connection/CameraConnectionPlanResolverTest.kt
- Test: app/src/test/java/com/camtransfer/runtime/connection/CameraConnectionExecutionStateTest.kt

- [x] Step 1.1: Write RED table tests for wire evidence precedence over GATT/model/family, GATT over firmware/model, unknown safe unsupported, missing capability rejection, and Plan revision preserving completed barriers.
- [x] Step 1.2: Run :app:testDebugUnitTest --tests 'com.camtransfer.runtime.connection.*'. Expected RED because the package/types do not exist.
- [x] Step 1.3: Implement immutable Facts, versioned read-only Registry rules, Plan IDs/revisions/strategy IDs, Resolver decision metadata, barrier evidence/failure taxonomy, and ExecutionState. Model name remains a fact, never a routing class.
- [x] Step 1.4: Run the same focused tests and summarize XML totals. Commit: feat(android): add dynamic camera compatibility domain.

## Task 2: Orchestrator contract with scripted Engine

**Files**

- Create: app/src/main/java/com/camtransfer/runtime/connection/FujifilmProtocolEngine.kt
- Create: app/src/main/java/com/camtransfer/runtime/connection/PreparedCameraSession.kt
- Create: app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionOrchestrator.kt
- Test: app/src/test/java/com/camtransfer/runtime/connection/CameraConnectionOrchestratorTest.kt
- Test: app/src/test/java/com/camtransfer/runtime/connection/FujifilmProtocolEngineContractTest.kt

- [x] Step 2.1: Write RED fake-Engine tests for exact barrier order, cancellation, timeout, identity mismatch, stale generation, first-failure preservation, cleanup, and no Catalog query/install.
- [x] Step 2.2: Run the focused Orchestrator tests. Expected RED because contracts do not exist.
- [x] Step 2.3: Implement one-attempt typed Engine calls, Orchestrator-owned retry/timeout/cancel/cleanup, PreparedCameraSession output, and no GalleryReady/Catalog behavior.
- [x] Step 2.4: Run focused tests, request spec review then quality review, fix findings, and commit: feat(android): add connection orchestrator contract.

## Task 3: Prepared Session and mutation integration

**Files**

- Modify: app/src/main/java/com/camtransfer/runtime/SessionMutationCoordinator.kt
- Modify: app/src/main/java/com/camtransfer/runtime/CameraSessionFactory.kt
- Modify: app/src/main/java/com/camtransfer/media/ActiveCameraSession.kt
- Modify: app/src/main/java/com/camtransfer/media/wifi/VendorWifiCameraSessionFactory.kt
- Test: app/src/test/java/com/camtransfer/runtime/SessionMutationCoordinatorTest.kt
- Test: app/src/test/java/com/camtransfer/media/wifi/VendorWifiCameraSessionFactoryTest.kt

- [x] Step 3.1: Add RED tests proving one Orchestrator inside the generation fence, atomic PreparedSession install, partial-resource cleanup, and production factory cannot bypass Orchestrator.
- [x] Step 3.2: Implement PreparedSession conversion to ActiveSession while preserving fence, mutex, child cancel/join, and physical close order. Keep factory injection only as a test/narrow constructor boundary.
- [x] Step 3.3: Run mutation/factory tests, perform spec and quality reviews, and commit: refactor(android): install prepared camera sessions through orchestrator.

## Task 4: Wire-preserving Protocol Engine adapters

**Files**

- Modify: app/src/main/java/com/camtransfer/ble/CameraVendorBleHandshake.kt
- Modify: app/src/main/java/com/camtransfer/ble/CameraVendorBleProfile.kt
- Modify: app/src/main/java/com/camtransfer/ble/CameraVendorBleHandshakeCoordinator.kt
- Modify: app/src/main/java/com/camtransfer/ble/CameraVendorBleTransferActivationPolicy.kt
- Modify: app/src/main/java/com/camtransfer/wifi/WifiConnector.kt
- Modify: app/src/main/java/com/camtransfer/wifi/CameraVendorWifiJoinPolicy.kt
- Modify: app/src/main/java/com/camtransfer/protocol/PtpConnection.kt
- Modify: app/src/main/java/com/camtransfer/protocol/CameraVendorPtpInitPolicy.kt
- Modify: app/src/main/java/com/camtransfer/protocol/CameraVendorPtpConnectionStartupPolicy.kt
- Modify: app/src/main/java/com/camtransfer/protocol/CameraVendorOfficialCameraOpenPolicy.kt
- Modify: app/src/main/java/com/camtransfer/service/CameraVendorOfficialCameraOpenAdapter.kt
- Test: existing BLE/Wi-Fi/PTP tests plus FujifilmProtocolEngineContractTest

- [x] Step 4.1: Freeze RED/characterization tests for INIT packet bytes, ACK parsing, timeout values, retry counts/delays, Wi-Fi target Network evidence, BLE typed facts, and existing PTP ordering.
- [x] Step 4.2: Implement adapters behind Engine without changing wire bytes, command order or timeout baseline. One adapter invocation is one attempt; Orchestrator owns retry. PTP mutex remains wire safety only.
- [x] Step 4.3: Run focused protocol tests, perform reviews, and commit: refactor(android): expose wire-preserving protocol engine adapters.

## Task 5: Production graph and Catalog boundary

**Files**

- Modify: app/src/main/java/com/camtransfer/service/CameraService.kt
- Modify: app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionCoordinator.kt
- Modify: app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionService.kt
- Modify: app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionStepRunner.kt
- Modify/delete after comparison: app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionSteps.kt
- Modify: app/src/main/java/com/camtransfer/service/CameraConnectionFlow.kt
- Modify: app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt
- Test: app/src/test/java/com/camtransfer/service/CameraGalleryConnectionServiceTest.kt
- Test: app/src/test/java/com/camtransfer/service/CameraModuleBoundaryTest.kt
- Test: app/src/test/java/com/camtransfer/runtime/CameraRuntimeOwnerGraphTest.kt

- [x] Step 5.1: Add RED architecture tests proving only Runtime → Mutation → Orchestrator opens production connection, old loadGallery cannot run in production, LoadGallery is Runtime-owned Catalog intent, and Orchestrator never installs Catalog.
- [x] Step 5.2: Migrate CameraService to pairing/store/facts facade; construct one Engine/Orchestrator/Mutation graph in Runtime Service; convert old Coordinator/StepRunner to adapter-only or delete after comparison tests; remove direct PTP/Catalog calls.
- [x] Step 5.3: Run owner/Catalog tests, perform reviews, and commit: refactor(android): close legacy connection and catalog bypasses.

## Task 6: Runtime snapshot and UI state migration

**Files**

- Modify: app/src/main/java/com/camtransfer/runtime/CameraRuntimeSnapshot.kt
- Modify: app/src/main/java/com/camtransfer/runtime/CameraRuntimeReducer.kt
- Modify: app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt
- Modify: app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt
- Modify: app/src/main/java/com/camtransfer/ui/ConnectScreen.kt
- Modify: app/src/main/java/com/camtransfer/MainActivity.kt
- Test: app/src/test/java/com/camtransfer/runtime/CameraRuntimeSnapshotTest.kt
- Test: app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt
- Test: app/src/test/java/com/camtransfer/viewmodel/CameraRuntimeViewModelTest.kt

- [x] Step 6.1: Add RED tests proving connection execution is orthogonal to Catalog/Gallery, Plan revision/evidence/first failure are observable without GalleryReady, stale events are ignored, and page lifecycle cannot replay startup.
- [x] Step 6.2: Implement reducer-only snapshot writes, Runtime connection presentation, UI command submission, and removal of UI-owned step ledger/direct physical callbacks. Keep LoadGallery as Runtime Catalog intent.
- [x] Step 6.3: Run focused/full runtime tests, perform reviews, and commit: refactor(android): publish connection execution through runtime snapshot.

## Task 7: Legacy deletion gate

**Files**

- Delete or seal: app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionService.kt
- Delete or seal: app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionStepRunner.kt
- Delete or seal: app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionSteps.kt
- Modify related service/runtime/viewmodel tests

- [x] Step 7.1: Run ownership searches proving no UI/ViewModel/legacy Service direct PTP, PtpCommands, CameraFileSource, Catalog startup, or private-lane access.
- [x] Step 7.2: Delete obsolete step ledger and LoadGallery step only after comparison tests pass. Do not delete CameraRuntimeCommand.LoadGallery.
- [x] Step 7.3: Run full unit tests, assemble, lint and diff-check; review and commit.

## Task 8: Final automated and physical verification

**Files**

- Modify: docs/verification/2026-08-12-android-dynamic-multimodel-baseline.md
- Create: docs/verification/2026-08-13-android-dynamic-multimodel-runtime-final.md

- [x] Step 8.1: Run testDebugUnitTest, assembleDebug, lintDebug separately using wrapper if available, otherwise local Gradle 8.9. Summarize XML tests/failures/errors/skipped and record each exit code.
- [x] Step 8.2: Verify app/build/outputs/apk/debug/app-debug.apk, compute SHA-256, record absolute path, versionCode/versionName, branch and commit.
- [x] Step 8.3: Run adb devices -l; adb install -r; dumpsys package com.camtransfer; force-stop; monkey launch; capture redacted Runtime/crash logs. **Completed on Xiaomi 23127PN0CC / Android 16: streamed install succeeded, v0.6(8) confirmed, cold launch succeeded, Runtime Service bound, and no app FATAL/ANR was found in the captured startup window.**
- [x] Step 8.4: Record real-camera matrix: model, firmware, Android device/OS, app SHA, every connection barrier, Catalog counts/snapshot identity, thumbnail/HD/manual/Quick Download routes, disconnect/recovery, and 已验证/失败/未验证. No Android camera log means 未验证.

## Self-review

- Spec coverage: Facts/Registry/Resolver, Orchestrator/ExecutionState, Protocol Engine, CatalogReady separation, owner graph, main merge, WIP protection, TDD and final evidence each have tasks.
- Placeholder scan: no unspecified implementation step is allowed; each task names files, RED behavior, GREEN boundary, command and commit/review gate.
- Parallelism boundary: only Task 1 pure domain and Task 8 evidence templates may be implemented in parallel. Tasks 2-7 have shared-file owners and are serialized.
