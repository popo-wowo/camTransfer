# iOS X-M5 Catalog A/B Experiment Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Add a reversible iOS experiment that determines whether X-M5's 1815-handle catalog is caused by retained SearchMode or by missing ObjectInfo enrichment, then build and install the experiment app.

**Architecture:** Keep the existing Catalog membership path and XT5 behavior unchanged by default. Add a session-scoped experiment switch for one optional empty SearchMode reset before the initial catalog, plus bounded diagnostic ObjectInfo reads for the first 20 handles. Diagnostics never mutate membership or classify unknown objects as RAW.

**Tech Stack:** Swift, XCTest, Xcode command line tools, existing CamTransfer iOS PTP session and diagnostic logger.

---

### Task 1: Add failing tests for experiment policy

**Files:**
- Create: `ios/RunnerTests/XM5CatalogABExperimentTests.swift`
- Modify: `ios/Runner/CameraVendorCatalogPolicy.swift`

- [ ] Add tests asserting the default experiment arm is A, B enables one reset, and diagnostic sampling is capped at 20 handles.
- [ ] Run the targeted test and confirm it fails because the policy does not exist.
- [ ] Implement the smallest policy types and defaults.
- [ ] Run the targeted test and confirm it passes.

### Task 2: Wire SearchMode A/B and bounded ObjectInfo diagnostics

**Files:**
- Modify: `ios/Runner/CameraVendorPtpSession.swift`
- Modify: `ios/Runner/CameraVendorCatalogPolicy.swift`

- [ ] Add a session-scoped experiment arm read from a compile-time-safe runtime setting, defaulting to A.
- [ ] Before `cameraVendorInitialCatalogSnapshot()` requests `9053`, if arm B is active, call the existing empty SearchMode writer once and log the response.
- [ ] After the initial `D621` snapshot, read standard `1008 ObjectInfo` for at most the first 20 handles on the command lane.
- [ ] Log handle, formatCode, filename, capture date, and aggregate JPG/HEIF/RAW/Video/Unknown counts.
- [ ] Keep diagnostic failures non-fatal and never change the returned snapshot.

### Task 3: Verify automated gates

**Files:**
- No new production files.

- [ ] Run targeted A/B policy and PTP parser tests.
- [ ] Run the existing iOS RunnerTests target or the project’s documented equivalent.
- [ ] Run `git diff --check` and inspect the diff for XT5-path changes.

### Task 4: Build and install

- [ ] Confirm an iPhone is visible to Xcode tooling.
- [ ] Build the iOS app from the experiment worktree using the existing project scheme and signing configuration.
- [ ] Install the built app to the connected iPhone.
- [ ] Confirm install and launch separately; report any signing/device barrier precisely.
