# Android Dynamic Multimodel Runtime Final Verification

日期：2026-08-13

## 交付边界

- Branch：`codex/android-dynamic-multimodel-terminal`
- 最终代码 HEAD：`a52da2b128757b1f46b055175636e98e371e8e7f`
- 发布权威基线：`origin/main@0dcec69011db28b3e762df70ae3ae4dd5560135f`
- `origin/main...HEAD = 0 behind / 71 ahead`
- `origin/main` 是最终代码 HEAD 的祖先，ancestry check exit code 为 `0`。
- 未 merge/push 到 `main`，未上传商店。

## 终态实现

本分支沿用并收口既有 Android 终态成果，没有从头重写：

- 单一 `CameraSessionRuntime`、`SessionMutationCoordinator`、Connection Orchestrator 和 reducer-owned `CameraRuntimeSnapshot`。
- 动态 Facts、Compatibility Registry、Plan Resolver、per-strategy timeout/retry 与 typed ExecutionState。
- BLE remembered direct-address → official scan 的显式 Plan/Execution fallback；addressless/name-only 记录 fail-closed。
- BLE/Wi-Fi/PTP Protocol Engine 保留既有 wire cadence，camera-open complete round 覆盖 transport、INIT、OpenSession、Function/bootstrap，但不包含 Catalog。
- Catalog 仅由 Runtime 的 `CameraRuntimeCommand.LoadGallery` 启动；Orchestrator 不查询或安装 Catalog。
- 唯一 `CameraDownloadRuntime`、command/media lane、持久恢复、diagnostic/telemetry 与 generation/session fence。
- Connection execution 通过独立 reducer mailbox 实时发布；Plan revision、evidence、current barrier、first failure 在 GalleryReady 前可观察。
- UI 只提交 typed Runtime command 并观察 snapshot；旧 Gallery connection step ledger、Coordinator、Service、StepRunner、Steps、Policy/Adapter 均已删除。

## 旧 WIP 安全迁移

迁入当前终态分支：

- `CameraMediaFilterEngine`：格式、日期、`NOT_DOWNLOADED` 共享筛选。
- `QuickDownloadUseCase`：EPHEMERAL Catalog 查询，经唯一 Runtime mailbox 和 Download owner 执行。
- Quick Download 支持 `DISCONNECT_AFTER_COMPLETION` 与 `KEEP_SESSION_AND_RETURN_GALLERY`。
- KEEP 路径在开始时撤销旧 Gallery publication，并在完成后显式重查、安装新 Gallery；旧 session 引用受 Catalog identity fence 拒绝。
- no-match 不创建 batch；query/reload 失败发布 `CatalogFailedRecoverable`，不会终止 Runtime mailbox。
- `Queued` 也占用 exclusive media lane，Quick Download 完成和新 Gallery 发布之间不会重新暴露旧 `galleryReady`。
- pairing startup issue typed 贯通 Runtime、ViewModel 和 UI；独立 confirm intent 可复用 surviving handshake。
- cleanup 异常不会覆盖首个 pairing failure；新 command attempt 可以替换旧 startup issue。

受保护 worktree：`/Users/g01d-01-1224/Documents/camtransfer-android-thumbnail-visible-order-latest`

- HEAD：`7952451c2b98e35bb7ab2f7a04d08df50a21de9a`
- tracked diff SHA-256：`4ed648aa1b2fbe34693281e7c03ac99efd33ff924b15437b445c148b1199153e`
- `CameraMediaFilterEngine.kt`：`6956d76e60281793eabf8dd3223d309447262a7638c8f93483fb46990f6a69a2`
- `QuickDownloadUseCase.kt`：`5add15dc99d88d09d00d0a0d80d6d2e885577f7b7941b276540017ddeb116fd1`
- `QuickDownloadUseCaseTest.kt`：`03dbfc988f7bdb9cfced04ebfd0c204e7448103b9a06c9d1c1a50134c46d687e`
- status entries：`7`。

以上 HEAD、diff 和文件 hash 与初始保护证据一致。旧 worktree 未被修改、stash、reset、clean 或覆盖。

主 worktree `/Users/g01d-01-1224/Documents/camtransfer` 仍为 dirty；本任务未修改、stash、reset、clean 或覆盖它。其 status 数量包含大量既有/生成项，不能作为本分支交付文件数。

## 最终自动化验证

工具链：

- `JAVA_HOME=/Applications/Android Studio.app/Contents/jbr/Contents/Home`
- `ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk`
- Gradle 8.9：`/Users/g01d-01-1224/.gradle/wrapper/dists/gradle-8.9-bin/78qddjpeqn5v6yec3xb8kv9ca/gradle-8.9/bin/gradle`
- Repository wrapper JAR 仍不存在，因此使用上述本机缓存 Gradle。

命令分别执行，均使用 `--no-daemon --no-parallel --console=plain`：

| Gate | Exit | 结果 |
|---|---:|---|
| `:app:testDebugUnitTest` | 0 | `BUILD SUCCESSFUL in 15s` |
| `:app:assembleDebug` | 0 | `BUILD SUCCESSFUL in 8s` |
| `:app:lintDebug` | 0 | `BUILD SUCCESSFUL in 33s` |
| `git diff --check` | 0 | clean |

JUnit XML：

- XML files：`96`
- tests：`704`
- failures：`0`
- errors：`0`
- skipped：`0`

Lint XML：

- Error：`0`
- Warning：`50`
- Information：`4`
- 未新增 lint baseline suppression。

最终工作树：clean。最终代码审查中 Task 4、Task 5、Task 6/Quick Download 集成和 Task 7 均已关闭 Critical/Important finding；真实相机 E2E 不属于静态/单测 review 的证明范围。

## APK

- Path：`/Users/g01d-01-1224/.codex/worktrees/f6df/camtransfer/app/build/outputs/apk/debug/app-debug.apk`
- applicationId：`com.camtransfer`
- versionCode：`8`
- versionName：`0.6`
- minSdk：`29`
- targetSdk：`35`
- size：`34,815,645` bytes
- SHA-256：`c20592c461eefef077030d9e9a6847fed2ad10471e5a636c01d01df4897da2cf`
- APK build time：`2026-08-13 04:28:58 +0800`
- final code commit time：`2026-08-13 04:26:15 +0800`

APK 的生成时间晚于最终代码 HEAD，产物与本次最终 `assembleDebug` 绑定。

## Android 设备验证

连接设备（serial 已从报告中省略）：

- Manufacturer：Xiaomi
- Model：`23127PN0CC`
- Device codename：`houji`
- Android：`16` / API `36`
- OS build：`OS3.0.303.0.WNCCNXM`

安装与启动结果：

- `adb install -r app-debug.apk`：exit `0`，`Performing Streamed Install` / `Success`。
- 设备端包名：`com.camtransfer`
- 设备端版本：versionCode `8`、versionName `0.6`
- `lastUpdateTime=2026-08-13 11:04:49`
- Launcher：`com.camtransfer/.MainActivity`
- force-stop 后 `am start -W -n com.camtransfer/.MainActivity`：`Status: ok`、`LaunchState: COLD`。
- 冷启动 `TotalTime=512ms`、`WaitTime=515ms`。
- 冷启动后应用 PID 存在，`MainActivity` 为 `topResumedActivity` / `ResumedActivity`。
- `CameraRuntimeService` 存在有效 `ServiceRecord`，绑定到同一应用进程，`createdFromFg=true`。
- 清空 logcat 后启动并等待约 5 秒，未检出 `FATAL EXCEPTION`、`Process: com.camtransfer` crash、`ANR in com.camtransfer` 或 Activity startup failure。

结论：APK 覆盖安装、包版本、冷启动、前台 Activity 和 Runtime Service 绑定已在上述 Xiaomi Android 16 真机验证。未执行相机配对/连接，因此该证据不证明 BLE、Wi-Fi、PTP、Catalog 或媒体链路成功。

## 真实相机矩阵

当前没有 Android 设备与相机日志；所有机型均只能标记为未验证。

| Camera | Firmware | Android device / OS | APK SHA | Connection barriers | Catalog | Thumbnail / HD | Manual / Quick Download | Disconnect / Recovery | 结果 |
|---|---|---|---|---|---|---|---|---|---|
| X-T5 | 未提供 | Xiaomi 23127PN0CC / Android 16 | `c20592c…a2cf` | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证：未执行相机连接 |
| X-M5 | 未提供 | Xiaomi 23127PN0CC / Android 16 | `c20592c…a2cf` | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证：未执行相机连接 |
| X-E5 | 未提供 | Xiaomi 23127PN0CC / Android 16 | `c20592c…a2cf` | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证：未执行相机连接 |
| 其他动态兼容机型 | 未提供 | Xiaomi 23127PN0CC / Android 16 | `c20592c…a2cf` | 未验证 | 未验证 | 未验证 | 未验证 | 未验证 | 未验证：不得由模型名或 iOS 证据推断成功 |

真实验收时必须为每次运行记录相机型号/固件、Android 设备/OS、APK SHA、Plan/rule、每个 barrier、Catalog count/snapshot identity、thumbnail/HD/manual/Quick Download 路径、断连恢复和脱敏 persistent diagnostics。

## 最终结论

- Android 终态架构、生产 owner 收口、Quick Download/Filter 迁移、legacy 删除和自动化门禁已完成。
- debug APK 已绑定最终代码 HEAD，并在 Xiaomi 23127PN0CC / Android 16 上完成覆盖安装、版本核对和冷启动验证。
- 真实相机多机型连接仍是明确的未验证项；在取得 BLE/Wi-Fi/PTP/Catalog 和媒体路径日志前不得宣称相机连接成功。
