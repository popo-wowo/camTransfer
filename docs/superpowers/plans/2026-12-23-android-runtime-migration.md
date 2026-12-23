# CamTransfer Android Runtime 迁移实施计划

> 适用于 `codex/android-runtime-hardening`。按 `superpowers:executing-plans` 逐项执行，勾选表示已核实该项，设备结果单独记录。

**目标**　复用当前 Android 会话，消除可能误删注册、混用连接、错误发布目录和错误标记下载完成的路径。保留用户已有数据。

**架构**　服务持有一个 Runtime，由 Runtime 决定会话与媒体访问。继续使用单 `:app`、Kotlin、Compose、协程、Room 和 MediaStore。按步骤收集能力证据，用当前响应决定下一步。XApp 用于核实官方行为，Fujirama 机制逐个实验，末尾才做 iOS 对照。

**基线**　2026-12-23，`main@95c9befc` → `306ae482`。以下描述针对该提交。不合并其他工作区的未提交内容。`M` 表示 `app/src/main/java/com/camtransfer`，`T` 表示 `app/src/test/java/com/camtransfer`。所有批次编号只用于跟踪交付，无需新增同名类或模块。

## 1. 先对账，避免重复迁移

| 范围 | 分支上已经具备 | 尚需交付 |
|---|---|---|
| 旧方案 Phase 0 和 6 的入口切换 | [服务装配](../../../app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt#L66) 持有 Runtime。[架构测试](../../../app/src/test/java/com/camtransfer/runtime/CameraRuntimeOwnerGraphTest.kt) 约束单入口。旧 ConnectionViewModel、TransferViewModel、TransferService、CameraSessionKeepAliveService、旧连接协调器已退出 | 保留 CameraService 的配对和连接适配职责。清理其跨相机重置副作用，审查旧列表读取路径 |
| Phase 1–3 能力和连接 | 已有 Registry、Resolver、Orchestrator、ProtocolEngine、各阶段证据与媒体调度器。生产注册表中 5 条规则标为 EXPERIMENTAL | 分开验证事务、注册、路由和业务版本。未核实的能力禁止据此新增写操作 |
| Phase 3–4 目录和下载 | [目录首批记录](../../android-gallery-directory-validation-20261223.md) 已完成整表校验。已有 Catalog 安装与撤销、手动和快速下载、暂存及 MediaStore 读回 | 复核运行中切换、格式和卡槽、文件内容、断线和升级恢复。延迟读回与相机字节续传单独验收 |
| Phase 5 单独功能 | 当前 `CameraRuntimeCommand` 未提供快门或监看命令，服务装配 MediaStore | 单独放行拍摄、监看、本地编辑、SAF 或有线入口。类存在不能证明生产已接入 |
| Phase 6 发布验收 | 首批曾执行 1061 项单元测试，Debug 构建通过 | 历史设备问题和新包实测待闭环。不能以分支已合并推断发布通过 |

历史资料按用途查阅：[连接与动态兼容](2026-08-12-android-dynamic-multimodel-terminal-implementation-plan.md)、[媒体、恢复及旧代码去留](2026-08-14-android-gallery-media-terminal-closure.md)、[10 月集成审计](../../verification/2026-10-26-android-final-integration-audit.md)、[历史媒体验收失败和修复](../../verification/2026-10-26-android-media-acceptance-repair.md)、[已配对复连记录](../../verification/2026-10-26-android-remembered-reconnect-evidence.md)。原工作区 12 月主方案第 16–19 节保留目标范围，迁移起点以本分支源码为准。

## 2. 提交顺序和退出条件

- [x] **M0 继承已验证的目录改动**。`306ae482` 仅完成 9053、D620、D621 整表一致性、原目录成员保护和读取入口约束。保留合法零项、相机顺序和当前首包解码。分页、无卡、筛选为空分别记录。
- [x] **M1a** 已隔离应用 PTP session number 与响应 transaction ID，提交为 `f5a90016`。**M1b** 仍待处理错误事务和迟到响应。具体步骤见第 3 节。
- [x] **M2** 双相机防误删与 BLE 广播身份校验已提交 `742a935e`、`9f19eccf`。通过前禁止安排带真实用户注册的重置测试。
- [x] **M3 → M4** 目标网络、IPv4 路由、PTP session/TID 与 DF28 版本协商已提交 `89b3eb62`、`ed90ccc1`、`aaa4210b`。两者都依赖 M1 的会话证据。M2、M3、M4 都通过后再验主链。
- [x] **M5、M6、M7** 图库快照隔离、下载证据、权限/前台服务/Room 升级已提交 `a8a03fa5`、`64f60398`、`582e2fa8`、`00d482b2`、`4d990a7a`、`76db920c`。独立回放可先做，联合验收必须取同一个 APK。
- [x] **M8** 旧 Wi-Fi 猜测枚举、隐藏句柄旁路和跨存储错配已清理 `58bb33f0`、`dd1451c6`。远程拍摄、监看和 Darkroom 仍保持关闭。可选功能单独放行，未支持的功能保持不可用，不给主链新增探测。

### M1b 至 M7 的迁移清单

每行是一组可独立回退的变更。M2a 与 M2b 共享接口，放在同一个可编译提交。先把反例写入右列测试，再验证修复。已经通过的保护项保留回归，不重复造实现。

| 批次及生产文件，均相对 M | 迁移操作与删除条件 | 反例和通过条件，测试类名用于第 5 节命令 |
|---|---|---|
| M1b · `protocol/PtpConnection.kt`、`protocol/PtpPacket.kt`、`media/CameraMediaScheduler.kt`、`media/CameraTransportOperations.kt` | 从 sendCommand、sendCommandWithData、sendCommandGetData 传递本次 TID 到终包校验。核对不同 legacy 封包定义，保留解包前的数据头用于验证。响应不属于当前事务时丢弃累计字节，禁止发下一条命令，关闭对应旧流，通知同一代会话一次。已发命令取消需读到匹配终包或关流。验证后删无期望 TID 的调用 | `PtpConnectionInitFallbackTest`、`PtpGalleryDirectoryTest`、`CameraMediaSchedulerTest`。注入上次成功终包、数据错号、截断、取消后迟到终包。不得进入 Ready、发布文件或误关新会话。未知封包先保留原始脱敏样例，禁止凭偏移推断 |
| M2a · `ui/ConnectScreen.kt`、`viewmodel/CameraRuntimeViewModel.kt`、`runtime/CameraRuntimeCommand.kt`、`runtime/DefaultCameraSessionRuntime.kt` | 把清理未完成、过期代次与普通重试从 ResetConnection 分离。显式确认忘记一台时捕获 cameraID，传入命令、幂等键和 payloadFingerprint。空 ID、未知 ID 和过期确认均拒绝。迁完调用后删除无参 ResetPairing，旧日志同类型无目标禁止重放 | `CameraRuntimeViewModelTest`、`CameraRuntimeCommandReplayPolicyTest`、`DefaultCameraSessionRuntimeTest`。选 A 确认前切 B、重复点击、旧请求迟到，均不能误删 B。普通断网、目录坏包、用户取消的删除调用次数为零 |
| M2b · `runtime/service/CameraRuntimeService.kt`、`service/CameraService.kt`、`service/CameraVendorPairedCameraStore.kt` | 将 resetPairingAction 从无参贯通至指定相机。使用已有 remove(cameraId)，移除遍历全系统相机 bond 和整库 clear 的路径。只处理明确属于目标的唯一地址，权限不足或归属不明时引导系统设置。剩余记录仍需终端名时保留。删除最后一条才清空旧键。M2a 与 M2b 原子切换接口，合并前一并编译 | `CameraVendorPairedCameraStorePolicyTest`、`CameraVendorPairingForgetPolicyTest`、`CameraRuntimeOwnerGraphTest`。构造 A、B、第三台未注册 bond。忘记 A 后重启仍能选 B，旧单记录键不能复活 A。系统拒绝解绑须区分本地与系统状态 |
| M2c · `ble/CameraVendorBleScanner.kt`、`ble/CameraVendorBleHandshake.kt`、`runtime/connection/CameraConnectionPlanResolver.kt` | 按厂商键、类型、长度解析，普通与 RED 各自验证身份。复连必须匹配已选对象。将 AP 等待与 GATT 失败分开。只有确认合法响应才发下一步，禁止由型号、RED 名称或 bit 4 单独授权 | `CameraVendorBlePairingPolicyTest`、`CameraVendorBleTransferActivationPolicyTest`、`CameraConnectionPlanResolverTest`。错厂商、短包、同名异机、缺可选特征、AP 未就绪。前四项分别拒绝错误身份或降级对应能力，最后一项不请求 Wi-Fi |
| M3 · `wifi/WifiConnector.kt`、`runtime/connection/FujifilmProtocolEngine.kt` | 沿用目标 Network.socketFactory。核对同一请求的 Network、LinkProperties、IPv4 路由和实际本地地址，INIT 重开也复核。替换目前的 `socketBoundToTargetNetwork = true`。已有网络复用与新申请分别测丢失回调。保留一个重试预算，不自动移除已知 BSSID | `WifiConnectorLifecycleTest`、`WifiNetworkCallbackStateTest`、`ProductionFujifilmProtocolEngineAdapterTest`。双 Wi-Fi、默认移动网、身份隐藏、错路由、旧 onLost。证据不足停在网络确认，禁止默认 socket。每个请求只释放自己的资源 |
| M4 · `protocol/CameraVendorOfficialGalleryStartupPolicy.kt`、`protocol/PtpConnection.kt`、`runtime/connection/CameraConnectionOrchestrator.kt`、`media/wifi/VendorWifiCameraSessionFactory.kt` | 将 DF28 固定 3 改为按已确认的业务版本协商。先保留现有两次读取。XApp 导入业务上限 3，已验证的较低版本按相机值选择，超限、短包、两读冲突、零语义未确认均不写。区分读到候选与写入成功，核对 bootstrap 后再放行业务。标准 DeviceInfo、D22B、StorageIDs 不新增为必经步骤 | `CameraVendorOfficialGalleryStartupPolicyTest`、`CameraConnectionOrchestratorTest`、`DynamicProductionStrategyClosureTest`。回放 1/1、2/2、3/3、4/4、0/0、1/2 和截断。断言实际写值或零写入、写拒绝不查目录。低版本上机前仅作候选 |
| M5 · `catalog/CameraCatalogRuntime.kt`、`catalog/CameraMediaFilterEngine.kt`、`gallery/CameraGallerySession.kt`、`service/gallery/PtpCameraGallerySource.kt` | 保留 query 与已安装快照身份分离。日期、排序、下载状态用本地投影。远端筛选和卡槽先证实描述符、原条件和槽位映射，再在独占操作内写、读回、重查、安装。失败恢复并读回，未知时禁止用旧句柄下载。未证实时隐藏远端操作 | `CameraCatalogRuntimeTest`、`CameraMediaFilterEngineTest`、`CameraGallerySessionTest`、`PtpGalleryDirectoryTest`。两个查询反序完成、两卡同 handle、零项、合法空筛选、缩略图迟到。不得闪空、错片或触发第二次首读。无映射时不假设槽 1 |
| M6 · `protocol/PtpCommands.kt`、`download/CameraDownloadRuntime.kt`、`download/MediaStoreDownloadSink.kt`、`quickdownload/QuickDownloadUseCase.kt` | 保留手动和快速共用下载路径。先准备模式再取 fresh ObjectInfo，禁止失败后拿未经核实的旧变体长度判成功。接收、校验、提交、读回、历史逐步记账。区分取消和本地待提交，原图与压缩独立校验。SAF 单独验证 provider 权限与读回 | `CameraDownloadRuntimeTest`、`MediaStoreDownloadSinkTest`、`DownloadSinkReconciliationTest`、`QuickDownloadUseCaseTest`。短读、超长、同长度坏数据、更新零行、提交后崩溃、同任务重放。不得残片 DONE、重复 URI 或重复历史。不启用无依据的 D235 窗口或字节续传 |
| M7 · `AppPermissionPolicy.kt`、`runtime/service/CameraRuntimeServicePolicy.kt`、`runtime/service/CameraRuntimeService.kt`、`runtime/service/CameraRuntimeDatabaseFactory.kt`、`persistence/RoomRuntimeJournal.kt` | 基线连接中已要求前台服务，TransportReady 才申请锁。分别验证服务启动资格与持锁时机，不提前持锁。旋转复用会话，进程重建只对账持久化状态。升级步骤见第 4 节 | `AppPermissionPolicyTest`、`CameraRuntimeServiceLifecycleTest`、`CameraRuntimeServicePolicyTest`、`CameraRuntimeDatabaseFactoryTest`、`RoomRuntimeJournalTest`。权限撤销、后台启动被拒、重复绑定、锁屏、强杀、恢复确认。旧回调不得解绑新网络，不自动重放写入 |

## 3. 下一笔可独立提交的改动 M1a

范围仅限 OpenSession 证据归属。请求参数仍默认 1，不改请求顺序、重试次数或版本。当前 [PTP 打开](../../../app/src/main/java/com/camtransfer/protocol/PtpConnection.kt#L165) 返回操作响应，[生产适配器](../../../app/src/main/java/com/camtransfer/runtime/connection/FujifilmProtocolEngine.kt#L965) 取其 transactionId 填 sessionID。两者恰好相等时常规测试发现不了。应用 UUID 和 INIT ACK 的 connectionNumber 保持独立。

- [x] 在 `T/runtime/connection/ProductionFujifilmProtocolEngineAdapterTest.kt` 中加入 session number 与 transaction ID 的分离断言。

```kotlin
assertTrue(!productionSource.contains("sessionID = response.transactionId"))
assertTrue(productionSource.contains("sessionID = response.sessionNumber.toUInt().toString()"))
```

- [x] 在 `T/protocol/PtpConnectionInitFallbackTest.kt` 中用 INIT connection number 42、OpenSession number 7、响应 TID 1 的回放验证分离。

```kotlin
val opened = connection.openSessionOnce(sessionNumber = 7)
assertEquals(42, init.connectionNumber)
assertEquals(7, opened.sessionNumber)
assertEquals(1, opened.response.transactionId)
assertEquals(bytesAfterInit + 16, socket.output.size())
val request = java.nio.ByteBuffer.wrap(socket.output.toByteArray())
    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
assertEquals(1, request.getInt(bytesAfterInit + 8))
assertEquals(7, request.getInt(bytesAfterInit + 12))
```

- [x] 在 `M/protocol/PtpConnection.kt` 增加 `PtpOpenSessionResult`，保留 session number 和响应事务号。

```kotlin
data class PtpOpenSessionResult(val sessionNumber: Int, val response: PtpOperationResponse)
```

```kotlin
suspend fun openSessionOnce(sessionNumber: Int = 1): PtpOpenSessionResult {
    val response = sendCommand(PtpOpCode.OPEN_SESSION, listOf(sessionNumber))
    sessionOpen = true
    return PtpOpenSessionResult(sessionNumber, response)
}
```

- [x] 在 `M/runtime/connection/FujifilmProtocolEngine.kt` 使用 session number 作为连接证据，保留资源先登记。

```kotlin
val response = connection.openSessionOnce()
FujifilmOpenCameraSessionResult(
    sessionID = response.sessionNumber.toUInt().toString(),
    handle = OpenPtpSessionHandle(connection),
    resource = resource,
)
```

- [x] 定向测试通过并提交为 `f5a90016`。这不证明响应与请求已逐包核对，M1b 仍待实施。

```bash
./gradlew --offline :app:testDebugUnitTest \
  --tests '*PtpConnectionInitFallbackTest' \
  --tests '*ProductionFujifilmProtocolEngineAdapterTest'
git diff --check
```

## 4. 从旧安装升级与回退

| 数据 | 升级演练 | 失败处置 |
|---|---|---|
| 配对和终端身份 | `service/CameraVendorPairedCameraStore.kt` 使用 `camera_vendor_pairing`。准备旧单记录、两台已选第二台、损坏记录、无权限四套脱敏样本。升级前后核对 ID、选择、别名、终端名。重复启动两次验证幂等。旧单记录迁入多记录后校验再退役旧键 | 解析失败保留原值，禁止用空记录覆盖。删除后不让旧键恢复已删除相机。凭据迁移与会话迁移分开，普通日志禁记密码、token、原始广播 |
| 任务、下载和恢复 | `camtransfer-runtime.db` 使用 Room v4，保留 `app/schemas/com.camtransfer.persistence.CamTransferDatabase/1.json` 至 `4.json`。分别从 1、2、3、4 启动，核对命令幂等键、批次、逐项结果、暂存关联。v4 原地复开也要测 | 不清库、不破坏性重建。若改变 schema，先交付兼容读写与迁移测试，后续版本再删旧字段。当前批次不需要 v5 |
| 媒体和用户设置 | 分别在写暂存、已分配 URI、发布后写历史前杀进程。重启先按 allocationKey、URI、长度、名称、MIME 和 pending 状态核对。保留快速下载规则、下载目录授权和用户已提交文件 | 验证成功只补历史，完整私有文件只恢复本地提交。相机读取需新会话和对象复核。权限丢失提示重新授权，不批量清理公共目录 |
| 临时资源 | GATT、NetworkCallback、socket、事务号、锁、旧句柄不跨进程保存。新连接重新取得会话身份，旧操作拒绝写入 | 停止准入，结束或取消在途任务，确认旧资源退出再重连。写入结果未知不自动重放 |

**回退单位为整批提交和构建。** 每批记录基线 SHA、APK 摘要、schema 版本、样本和失败日志。发现误删、错误路由、错片、假成功或重复提交立即停止放量。在独立修复分支按依赖逆序撤回该批，构建同签名且满足版本要求的兼容包。先在复制的测试数据上验证可读性。旧包不能读取新数据时采用向前修复，禁止降级清库、卸载重装或运行中切回旧 owner。`95c9befc` 是代码比较点，未经设备验收不能作为稳定回退包。

## 5. 每批核验和 M8 删除门槛

- [ ] 先用第 2 节对应测试类做回归。以下为 M2 的可运行示例。Gradle 缓存不完整时首次去掉 `--offline`。Git 未跟踪 wrapper JAR 的新工作树可用已验证的本地 Gradle 8.9。
- [ ] 每批先执行定向测试再执行全量测试，单独留存两次 XML。检查实际测试数大于零，失败、错误为零，跳过项逐条解释。构建和 lint 分开记录。

```bash
git status --short --branch
git merge-base --is-ancestor 306ae482 HEAD
./gradlew --offline :app:testDebugUnitTest \
  --tests '*CameraRuntimeViewModelTest' --tests '*CameraRuntimeCommandReplayPolicyTest' \
  --tests '*DefaultCameraSessionRuntimeTest' --tests '*CameraVendorPairedCameraStorePolicyTest' \
  --tests '*CameraVendorPairingForgetPolicyTest' --tests '*CameraRuntimeOwnerGraphTest'
./gradlew --offline :app:testDebugUnitTest :app:assembleDebug
./gradlew --offline :app:lintDebug
git diff --check
shasum -a 256 app/build/outputs/apk/debug/app-debug.apk
adb devices -l
```

- [ ] 在 `M` 检查以下生产引用。只允许服务创建 Runtime、Wi-Fi 媒体端口启动协议目录。ViewModel 当前经显式用户意图发送 LoadGallery，页面重组、空列表不得触发。旧路径删除前先证明没有用户功能、恢复或测试依赖。

```bash
rg -n 'DefaultCameraSessionRuntime\(|loadCameraVendorGalleryObjectHandles\(|CameraRuntimeCommand.LoadGallery\(' app/src/main/java
rg -n 'CameraGalleryConnectionCoordinator|CameraSessionKeepAliveService|class TransferService|class ConnectionViewModel' app/src/main/java app/src/main/AndroidManifest.xml
```

- [ ] 第二条应零匹配。第一条区分类声明、调用和测试替身。保留已有 Runtime 和媒体调度器，不新增并列 Coordinator、独立重试注册中心或第二份目录。`CameraService` 的必要适配能力迁完才可删除。禁止按旧文件清单直接删除。
- [ ] 同签名覆盖升级后先复连原相机，保留配对。另测首次配对。按协议族、固件、Android 29–30、31–32、33、34–35、OEM、单卡及多卡记录覆盖。分别记录 BLE 授权、AP ready、目标 Network 与 IPv4、PTP INIT 与 OpenSession、业务协商、目录完整、GalleryReady、首缩略图及文件提交。取消、拒绝和不支持单列。
- [ ] 回归历史问题。滚动超过 60 张后回滚，切高清，至少下载 3 张逐项检查 DONE，返回时分别继续与暂停，测试断网、锁屏、强杀恢复。原图对比源摘要，压缩检查格式、尺寸和解码。记录每组成功数/尝试数、失败阶段、耗时分布、恢复结果。无同条件数据不做稳定性排名。
- [ ] 远程拍摄需独立触发证据、事件和新对象确认，结果未知不重发。监看需有界帧队列及停止回收证明。Darkroom 仅消费读回通过的本地资产。未获证据维持关闭。最后只横向检查 iOS 的用户可见结果，差异回到 Android 与官方行为核查。

**本次计划复审结论**　主链代码迁移和本地证据闭环已完成，当前分支可以进入真机验收。Android 终态仍不是“全机型已证明”的终态。未完成的是物理设备、不同 Android OEM、普通与 RED 跨固件、双卡真实切换、系统权限撤销、锁屏/强杀恢复以及同签名覆盖升级。没有新增未被 XApp 或现有 Android 证据确认的协议动作。远程拍摄、实时监看和 Darkroom 只保留边界与关闭态。
