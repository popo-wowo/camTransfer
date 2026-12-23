# Android Dynamic Terminal Closure Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Execute every production change with RED -> GREEN evidence.

**Goal:** 完成动态多机型 Strategy 真执行、Transport/Catalog/Gallery 状态闭环、全量渐进 Catalog、JPG 筛选与 Runtime-owned 下载真机验证。

**Architecture:** 保留唯一 Runtime/Orchestrator/Scheduler/Download owner。连接由 Facts/Registry/Plan 驱动；Catalog 先由 Runtime 发布全量 handle placeholder snapshot，再由 generation-fenced 后台任务经媒体 lane 增量补齐 metadata。

**Tech Stack:** Kotlin, Coroutines/StateFlow, Android BLE/Wi-Fi/PTP, Room, JUnit4, Gradle 8.9.

---

### Task 1: Presentation state closure

**Files:**
- Modify: `app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/ConnectScreen.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/CameraRuntimeViewModelTest.kt`
- Test: `app/src/test/java/com/camtransfer/ui/ConnectionLiveGuidancePolicyTest.kt`

- [ ] Add failing tests proving `TransportReady + Catalog.Loading` maps to a loading state and never the final connected label.
- [ ] Run focused tests and record expected RED assertions.
- [ ] Add the minimum typed presentation state/button policy.
- [ ] Run focused tests GREEN.

### Task 2: Full-handle initial Catalog

**Files:**
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaModels.kt`
- Modify: `app/src/main/java/com/camtransfer/media/CameraMediaGateways.kt`
- Modify: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiMediaPort.kt`
- Modify: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiTransportOperations.kt`
- Modify: `app/src/main/java/com/camtransfer/service/gallery/PtpCameraGallerySource.kt`
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogModels.kt`
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- Test: focused protocol/media/catalog tests.

- [ ] Add failing behavior tests with 2435 handles proving the initial snapshot contains all handles and does not invoke 200 ObjectInfo reads.
- [ ] Run focused tests RED.
- [ ] Introduce a transport Catalog seed containing ordered placeholder media plus total/progress facts.
- [ ] Make `initialCatalogStrategy` select the seed loader through a production dispatcher.
- [ ] Publish the authoritative initial Gallery snapshot from the seed.
- [ ] Run focused tests GREEN.

### Task 3: Runtime-owned metadata expansion

**Files:**
- Modify: `app/src/main/java/com/camtransfer/catalog/CameraCatalogRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Modify: `app/src/main/java/com/camtransfer/gallery/CameraGallerySession.kt`
- Modify: `app/src/main/java/com/camtransfer/viewmodel/BrowseViewModel.kt`
- Test: catalog/runtime/gallery tests.

- [ ] Add failing tests for incremental immutable snapshots, stable camera order, stale generation rejection, and download-lane pause/resume.
- [ ] Run focused tests RED.
- [ ] Add a single Catalog expansion child job owned and cancelled by Runtime.
- [ ] Resolve metadata in bounded batches through `GalleryMediaGateway.readObjectInfo` and publish replacement snapshots.
- [ ] Make Gallery/Browse observe current published snapshots without owning camera I/O.
- [ ] Run focused tests GREEN.

### Task 4: Dynamic production Strategy closure

**Files:**
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/CameraConnectionPlan.kt`
- Modify: `app/src/main/java/com/camtransfer/runtime/connection/FujifilmProtocolEngine.kt`
- Modify: `app/src/main/java/com/camtransfer/media/wifi/VendorWifiCameraSessionFactory.kt`
- Test: Registry, Resolver, Orchestrator and production adapter tests.

- [ ] Add failing tests proving distinct GATT/wire facts dispatch distinct registered Strategy IDs and unknown Strategy fails before wire mutation.
- [ ] Run focused tests RED.
- [ ] Replace string-created baseline IDs with declared Strategy IDs and explicit production dispatchers.
- [ ] Add typed initial Catalog dispatcher and ensure every selected Plan field affects execution.
- [ ] Add static tests rejecting model-name control flow in production connection packages.
- [ ] Run focused tests GREEN.

### Task 5: JPG filtering and download completion

**Files:**
- Modify only files proven by focused RED tests and fresh device logs.
- Test: `CameraMediaFilterEngineTest`, `GalleryUiPolicyTest`, download Runtime tests.

- [ ] Add failing tests for JPG format hints before metadata and resolved JPG after metadata.
- [ ] Run focused tests RED and make minimal filter changes if required.
- [ ] Reproduce one device download failure and export fresh diagnostics/Runtime DB.
- [ ] Add a failing regression test at the first confirmed download barrier.
- [ ] Implement the minimal Runtime-owned fix and run focused tests GREEN.

### Task 6: Full verification and device evidence

- [ ] Run `:app:testDebugUnitTest`; report XML test/failure/error/skipped totals.
- [ ] Run `:app:assembleDebug`, `:app:lintDebug`, and `git diff --check` separately.
- [ ] Install the exact APK and prove installed SHA-256 matches.
- [ ] Cold-launch and record launch evidence.
- [ ] Connect a real camera and export a fresh barrier/Catalog timeline.
- [ ] Verify Catalog total, oldest visible date, JPG filter and a completed download.
- [ ] Record unverified camera models explicitly; do not infer cross-model success.
