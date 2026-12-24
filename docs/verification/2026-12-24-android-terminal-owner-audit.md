# Android 终态 Owner 审计

日期：2026-12-24  
工作树：`/Users/g01d-01-1224/Documents/camtransfer-android-runtime`  
分支：`codex/android-runtime-hardening`

## 基线证据

- `git status --short --branch` 在审计开始时只有方案文件变更，方案已在提交 `18c9d1ea` 中提交。
- 生产入口只有 `CameraRuntimeService`，Android Manifest 未声明旧连接、传输或 KeepAlive Service。
- `CameraRuntimeViewModel` 通过 `CameraRuntimeClient` 绑定 `CameraRuntimeService`，UI 和 ViewModel 未直接导入 PTP、GATT、CameraService、WiredCameraService 或 CameraFileSource。
- `CameraRuntimeService` 创建 `DefaultCameraSessionRuntime`、`SessionMutationCoordinator` 和 `VendorWifiCameraSessionFactory`，并把配对、Network 丢失和连接原语交给 Runtime 使用。
- `CameraService` 当前作为 Runtime 的底层事实/资源 facade，生产构造调用只有 `runtime/service/CameraRuntimeService.kt`。它不能被 UI、ViewModel 或旧连接入口直接构造。
- `GalleryService`、`WiredCameraService` 和 `CameraFileSource` 没有生产消费者。它们不在主连接、Catalog、Gallery 或 Download 命令路径中。
- 旧 `CameraGalleryConnectionCoordinator`、旧连接步骤 runner、`TransferService` 和 `CameraSessionKeepAliveService` 不存在或未注册到 Manifest。

## Owner 图

```text
Compose UI
  -> CameraRuntimeViewModel
  -> CameraRuntimeClient
  -> CameraRuntimeService
  -> DefaultCameraSessionRuntime
  -> SessionMutationCoordinator / CameraConnectionOrchestrator
  -> FujifilmProtocolEngine / CameraCatalogRuntime / CameraDownloadRuntime
```

`CameraService` 仅作为 Runtime 装配时注入的 BLE 配对、配对记录和 Network 事件 facade。它没有 Gallery 目录读取、下载提交或旧连接协调器入口。

## 仍需在后续任务完成的边界

1. 将 `CameraService` 的 facade 责任继续收敛到明确的 Runtime 依赖接口，防止后续代码重新把它当成业务 owner。
2. 完成 BLE、Wi‑Fi、PTP、Catalog、GalleryReady 和 Download 的阶段证据门禁。
3. 完成 A6 后再次运行本审计和 `CameraRuntimeOwnerGraphTest`，确认迁移期间没有新增旁路。

## 结论

当前生产入口已经是单 Runtime 入口，未发现旧架构从 UI 或 Manifest 可达。代码层终态尚未完成，后续必须继续执行 BLE、动态 Plan、Network/PTP、Catalog/Gallery、Download、生命周期和真机验收任务。
