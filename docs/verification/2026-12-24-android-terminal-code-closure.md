# Android 终态代码闭环证据

日期：2026-12-24  
工作树：`/Users/g01d-01-1224/Documents/camtransfer-android-runtime`  
分支：`codex/android-runtime-hardening`  
代码 HEAD：`ceef08bced906565ab1ab79ee1e25e7bee9deacd`

## 已执行命令和结果

| 检查 | 命令 | 结果 |
|---|---|---|
| 证据工具测试 | `(cd tools && python3 -m unittest test_android_runtime_evidence.py)` | 7 passed |
| JVM 全量测试 | `./gradlew testDebugUnitTest --no-daemon` | 1,148 tests, 0 failures, 0 errors, 0 skipped |
| Debug 构建 | `./gradlew assembleDebug --no-daemon` | BUILD SUCCESSFUL |
| Lint | `./gradlew lintDebug --no-daemon` | BUILD SUCCESSFUL, error 0 |
| 空白检查 | `git diff --check` | 通过 |

APK：`app/build/outputs/apk/debug/app-debug.apk`  
SHA-256：`ba3990b0d8e258e823153da9a83b9993156913b558a618aac3f0c9d574de0141`

## 已完成的代码层收敛

- UI 和 ViewModel 只有 `CameraRuntimeClient` 生产入口。
- Manifest 只有 `CameraRuntimeService` 生产 Service。
- `DefaultCameraSessionRuntime` 是唯一 Runtime 状态 owner。
- BLE probe 不可读时保持 UNKNOWN，唯一 GATT pairing service 可按事实选择，双 service 仍 fail-closed。
- Registry/Resolver 按 GATT、PTP 和 function 事实修订当前会话 Plan，未知能力保持 EXPERIMENTAL 或 UNKNOWN。
- Wi‑Fi 绑定使用目标 `Network`，PTP socket 使用目标 `Network.socketFactory`。
- PTP transport、INIT、session 和 function barrier 独立记录。
- Catalog 安装、GalleryReady、下载校验、provider publish/readback 和恢复状态独立记录。
- 旧连接 owner、旧 Transfer owner 和 KeepAlive Service 没有 Manifest 或 UI 生产入口。

## 尚未完成的证据层

本文件只证明代码、测试、构建和 lint 层。它不证明真实相机已经完成 BLE、Wi‑Fi、PTP、Catalog、GalleryReady 或下载闭环，也不证明全机型、全固件、全 OEM 稳定。下一步必须使用该 APK 在真实手机和相机上按验收顺序取证。
