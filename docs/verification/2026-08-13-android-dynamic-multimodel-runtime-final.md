# Android Dynamic Multimodel Runtime Final Verification

日期：2026-08-13

## 交付边界

- Branch: `codex/android-dynamic-multimodel-terminal`
- 验证前 HEAD: `df3733dcb3f0588bbface0a74683b4b56380a715`
- 发布权威基线: `origin/main@0dcec69011db28b3e762df70ae3ae4dd5560135f`
- 验证前关系: `origin/main...HEAD = 0 behind / 69 ahead`
- `origin/main` 是当前分支祖先。
- 最终提交 SHA 以包含本文件的 Git 提交及交付报告为准。
- 未 merge/push 到 `main`，未上传商店。

## 终态实现

本分支沿用既有 Android 终态成果，没有从头重写。当前实现保持：

- 单一 `CameraSessionRuntime`、Orchestrator 和 reducer-owned `CameraRuntimeSnapshot`。
- 动态 facts、compatibility registry、Plan Resolver 与 typed ExecutionState。
- BLE/Wi-Fi/PTP Protocol Engine、唯一 Catalog Runtime 和 command/media lane。
- 唯一 `CameraDownloadRuntime`、持久恢复、diagnostic/telemetry 与 generation/session fence。
- UI 只提交 typed command 并观察 snapshot，不恢复 legacy production connection owner。

本次收口迁移了旧 Android WIP 的共享媒体筛选和 Quick Download 方向，并完成：

- `CameraMediaFilterEngine` 的格式、日期、`NOT_DOWNLOADED` 共享筛选。
- `QuickDownloadUseCase` 使用 EPHEMERAL Catalog，命令经唯一 Runtime mailbox。
- Quick Download 复用唯一 Download owner，支持 `DISCONNECT_AFTER_COMPLETION` 和 `KEEP_SESSION_AND_RETURN_GALLERY`。
- KEEP 路径先撤销旧 Gallery publication，并在完成后显式重查、安装新 Gallery；旧 session 引用受 catalog identity fence 拒绝。
- no-match 不创建 batch；query/reload 失败发布可恢复 Catalog 状态且不杀死 mailbox。
- pairing startup issue typed 贯通 Runtime、ViewModel 和 UI；独立 confirm action 复用 surviving handshake，不重新扫描。
- cleanup 异常不覆盖首个 pairing failure，新 command attempt 可替换旧 startup issue。

## 旧 WIP 保护证据

受保护 worktree：`/Users/g01d-01-1224/Documents/camtransfer-android-thumbnail-visible-order-latest`

- HEAD: `7952451c2b98e35bb7ab2f7a04d08df50a21de9a`
- tracked diff SHA-256: `4ed648aa1b2fbe34693281e7c03ac99efd33ff924b15437b445c148b1199153e`
- `CameraMediaFilterEngine.kt`: `6956d76e60281793eabf8dd3223d309447262a7638c8f93483fb46990f6a69a2`
- `QuickDownloadUseCase.kt`: `5add15dc99d88d09d00d0a0d80d6d2e885577f7b7941b276540017ddeb116fd1`
- `QuickDownloadUseCaseTest.kt`: `03dbfc988f7bdb9cfced04ebfd0c204e7448103b9a06c9d1c1a50134c46d687e`
- status entries: 7（保持 dirty，未修改、stash、reset、clean 或覆盖）。

主 worktree `/Users/g01d-01-1224/Documents/camtransfer` 仍有 107 个 status entries；本任务未修改、stash、reset、clean 或覆盖该 worktree。

## 自动化验证

Fresh command：

```bash
JAVA_HOME='/Applications/Android Studio.app/Contents/jbr/Contents/Home' \
ANDROID_HOME='/Users/g01d-01-1224/Library/Android/sdk' \
/Users/g01d-01-1224/.gradle/wrapper/dists/gradle-8.9-bin/78qddjpeqn5v6yec3xb8kv9ca/gradle-8.9/bin/gradle \
  :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --no-daemon
```

结果：

- `BUILD SUCCESSFUL in 35s`
- 57 actionable tasks: 19 executed, 38 up-to-date
- JUnit XML: 96 files, 710 tests, 0 failures, 0 errors, 0 skipped
- Lint: 0 Error, 50 Warning, 4 Information
- 独立最终 review: `APPROVED`，0 Critical / 0 Important
- `git diff --check`: passed

## APK

- Path: `/Users/g01d-01-1224/.codex/worktrees/f6df/camtransfer/app/build/outputs/apk/debug/app-debug.apk`
- applicationId: `com.camtransfer`
- versionCode: `8`
- versionName: `0.6`
- size: `34,815,665` bytes
- SHA-256: `056b18d735a33b76f905b0a442cdd3af71f3ab0c9b59e8f901e88fc4942fe25b`

## 设备与真实相机证据边界

`adb devices -l` 返回空设备列表。因此以下项目为**未验证**，不能由单元测试、构建或 iOS/XApp 证据替代：

- APK 真机安装、冷启动和 `CameraRuntimeService` 生命周期。
- BLE scan、system bond、registration ACK、surviving-handshake confirm。
- Wi-Fi/PTP/Catalog 完整连接链路。
- X-T5、X-M5、X-E5 或其他真实机型连接成功。
- thumbnail、HD preview、manual download、Quick Download、断连和恢复。

真实相机验收必须记录相机型号/固件、Android 设备/OS、应用 SHA、每个连接 barrier、Catalog counts/snapshot identity、媒体路径和 redacted persistent diagnostics。
