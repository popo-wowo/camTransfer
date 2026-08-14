# Android Pairing Regression Repair Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 恢复 Android 首次配对的一次点击、即时反馈和单次执行语义，并重新安装到真机验证。

**Architecture:** ViewModel 负责将一次用户动作转换为一个稳定连接 attempt；Runtime 是最终 admission owner，发布配对发现状态并拒绝等待确认阶段的重复 fresh pairing。现有 stale-bond policy 和 BLE wire behavior 保持不变。

**Tech Stack:** Kotlin, Coroutines/Flow, Jetpack Compose, Room journal, JUnit4, Gradle, adb

---

### Task 1: 首次配对意图 admission

**Files:**
- Modify: `app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/CameraRuntimeViewModelTest.kt`

- [x] 写失败测试：无保存相机时首次动作立即获得 attempt；连续动作在 attempt 完成前被拒绝；完成后显式重试获得新 attempt。
- [x] 运行 focused test，确认因缺少 admission 行为而失败。
- [x] 最小实现 `CameraConnectionIntentAdmission`，让连接 attempt 具有稳定 token，并由 `finally` 释放。
- [x] 运行 focused test，确认通过。

### Task 2: Runtime 配对状态与重复命令门

**Files:**
- Modify: `app/src/main/java/com/camtransfer/runtime/DefaultCameraSessionRuntime.kt`
- Test: `app/src/test/java/com/camtransfer/runtime/DefaultCameraSessionRuntimeTest.kt`

- [x] 写失败测试：`PairAndConnect` 进入 pairing confirmation 后，重复 `PairAndConnect` 不得再次调用 `pairNewCamera`；`ConfirmPairingAndConnect` 仍可继续。
- [x] 写失败测试：配对开始即发布 `DISCOVERING`/`Connecting` snapshot。
- [x] 运行 focused tests，确认正确失败。
- [x] 最小实现 Runtime pairing phase 与 admission gate，不修改 BLE stale-bond policy。
- [x] 运行 focused tests，确认通过。

### Task 3: 一次点击和 UI 即时反馈

**Files:**
- Modify: `app/src/main/java/com/camtransfer/viewmodel/CameraRuntimeViewModel.kt`
- Modify: `app/src/main/java/com/camtransfer/ui/ConnectScreen.kt`
- Test: `app/src/test/java/com/camtransfer/viewmodel/CameraRuntimeViewModelTest.kt`
- Test: `app/src/test/java/com/camtransfer/ui/ConnectionLiveGuidancePolicyTest.kt`

- [x] 写失败测试：首次点击直接路由到配对 attempt，不再要求 `ConfirmCameraPairingMode` 二次点击。
- [x] 运行 focused tests，确认正确失败。
- [x] 移除阻塞式 preflight，保留配对准备说明；连接中仅显示取消动作。
- [x] 运行 focused tests，确认通过。

### Task 4: 全量验证与真机安装

**Files:**
- Modify: `docs/superpowers/specs/2026-08-13-android-pairing-regression-repair-design.md`（仅在验证结论需要补充时）

- [x] 分别运行 `:app:testDebugUnitTest`、`:app:assembleDebug`、`:app:lintDebug` 和 `git diff --check`；最终结果为 716 tests / 0 failures / 0 errors / 0 skipped，全部 exit 0。
- [x] APK SHA-256 为 `63138c7a91b54a97c206d6a3da942b41aae4e1661d30e9500d8aa8cc695aec61`，已使用 `adb -s 1272698e install -r` 覆盖安装并返回 `Success`。
- [x] 冷启动 `Status: ok`、`LaunchState: COLD`、`TotalTime: 435ms`；安装包为 `com.camtransfer` 0.6(8)，进程和 `CameraRuntimeService` 存在，启动日志未发现 crash/ANR。
- [ ] 真实相机配对未在本次自动化窗口完成：仍需相机切到配对注册模式后，核对单次 attempt 的扫描/发现/握手/确认以及取消链路。
