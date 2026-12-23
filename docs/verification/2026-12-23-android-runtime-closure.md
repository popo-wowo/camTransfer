# Android 相机运行时实施复审与设备验收

2026-12-23 · `codex/android-runtime-hardening` · 比较点 `main@95c9befc` · Android 实现 `bc7c58c3` · 取证工具 `57f9c37d`

**结论**　主链的会话归属、分阶段证据、目录安装与单项下载提交已经实现，可以开始真机验收。当前不能批准全机型发布。物理连接和系统行为没有本次设备样本，远程筛选与卡槽写入、快门、监看、Darkroom 尚未开放。完整迁移依赖、旧数据和回退操作见[执行计划](../superpowers/plans/2026-12-23-android-runtime-migration.md)。

## 1. 实际工程和边界

原仓库 `/Users/g01d-01-1224/Documents/camtransfer` 处于 iOS 开发分支。独立 Android 集成工作树为 `/Users/g01d-01-1224/Documents/camtransfer-android-runtime`。Gradle 根目录直接包含 `:app`。生产源码为 `app/src/main/java/com/camtransfer`，测试为 `app/src/test/java/com/camtransfer`。Kotlin、Compose、协程，minSdk 29，compile/target 35，Room v4。以下方框是包和职责，未新增 Gradle 工程。

```mermaid
flowchart TB
  UI[Compose + ViewModel] --> Client[CameraRuntimeClient]
  Client --> S[CameraRuntimeService]
  S --> R[DefaultCameraSessionRuntime + Reducer]
  R --> M[SessionMutationCoordinator]
  M --> C[CameraConnectionOrchestrator]
  C --> F[兼容规则和当前事实]
  C --> E[FujifilmProtocolEngine]
  E --> BLE[配对存储 + BLE/GATT]
  E --> W[WifiConnector + Network]
  E --> P[PtpConnection]
  R --> A[CameraCatalogRuntime]
  R --> G[CameraGallerySession]
  R --> D[CameraDownloadRuntime]
  R --> Q[QuickDownloadUseCase]
  Q --> A
  A --> L[CameraMediaScheduler]
  G --> L
  D --> L
  L --> T[VendorWifiTransportOperations + MediaPort]
  T --> P
  D --> J[Room 日志与历史]
  D --> V[私有暂存 + MediaStore]
  V -. 已核实本地资产 .-> DR[Darkroom 待接入]
  R -. 未开放 .-> X[拍摄与监看]
  X -. 互斥申请 .-> L
```

[装配](../../app/src/main/java/com/camtransfer/runtime/service/CameraRuntimeService.kt)只创建一个 Runtime。`CameraService` 提供配对与协议原语，不能调度目录或下载。`CameraRuntimeOwnerGraphTest` 防止旧入口回流。`58bb33f0` 删除 Wi-Fi 邻接句柄猜测、隐藏枚举、旧列表旁路。`ae7c8ebe` 移除首目录自动 9051 写入。保留独立 USB 代码但入口不启动它，SAF 也没有接入生产。不得运行中切换到旧连接协调器。

| 边界 | 已有接口或模型 | 唯一责任及不可跨越的边界 |
|---|---|---|
| 命令与状态 | `CameraSessionRuntime.send(CameraRuntimeCommandEnvelope)`、`snapshot`、`navigationEffect` | 命令 ID、幂等键、指纹分离。Runtime 串行处理，Reducer 发布快照。页面只消费状态、投递用户意图并确认导航 |
| BLE | `discover → resolveIdentity → reconnectOrPair → authorizeTransfer → activateWirelessGallery` | 区分已选注册、实际端点、GATT、传输授权与 AP 就绪。`ForgetPairing(cameraID, selectionRevision, confirmationID)` 只处置当前确认的目标。损坏记录拒绝覆盖，普通失败禁止删配对 |
| Wi-Fi | `joinCameraWifi → WifiBinding`、`WifiConnector.evidenceFor` | 请求 token、目标 SSID 和可用 BSSID、特定 Network、进程绑定、IPv4 路由。身份受限仅按精确请求来源或可证明的既有网络放行。用该网络的 socketFactory，核对 socket 本地地址。旧 onLost 不得释放新请求 |
| PTP | `openPtpTransport → initializePtp → openCameraSession → inspectGalleryFunction → prepareGallerySession` | Runtime 会话 UUID、generation、INIT connectionNumber、OpenSession number、TID 各自独立。先登记资源再交付，控制流同一时间只有一个读者 |
| 目录与筛选 | `CameraCatalogRuntime.query / prepareGalleryInstallation / commitGalleryInstallation / rollbackGalleryInstallation`、`CameraMediaFilterRule` | 目录查询 ID 与已安装 snapshotID 分离。快速查询可临时使用结果。排序、日期、格式、已下载等仅基于已有证据投影。未知格式保留未知，卡号无映射时不可选择 |
| Gallery | `GalleryMediaGateway.readObjectInfo / readThumbnail / readPreview`、`CameraGallerySession` | 按 session、目录成员、当前视口和版本约束缩略图、高清及选择。`CameraMediaLocator` 只在当前会话定位。ObjectInfo 补充 storage、parent、名称、长度、方向等，不改写占位 locator。不同存储相同 handle 无选择证据时拒绝歧义目录 |
| 下载 | `StartManualDownload / StartQuickDownload → CameraDownloadSubmission → submit`、`DownloadMediaGateway.writeOriginal / writeCompressed` | batch、item、变体、身份和本地 allocation 分离。共用独占通道，模式切换后以新 ObjectInfo 核对。禁止用旧变体长度补成功 |
| 提交与恢复 | `DownloadSink.acquire / reconcile / resumeLocal / discard`、`RoomRuntimeJournal` | 任务版本和提交阶段使用条件更新。先恢复手机文件，缺字节才讨论相机。无可靠身份时需重新选片，不能重用旧 handle。放弃需二次确认，已发布文件保留 |

## 2. 关键时序与状态

```mermaid
sequenceDiagram
  actor U as 用户
  participant R as Runtime
  participant C as 连接编排
  participant B as BLE
  participant W as Android Network
  participant P as PTP
  participant G as Catalog 和 Gallery
  U->>R: 进入相册或确认配对
  R->>C: 权限及前台服务确认，创建会话
  C->>B: 核验注册、端点与 GATT
  B-->>C: BLE 已配对或复连
  B-->>C: 授权成立，再确认 AP ready
  C->>W: 精确请求或验证现有网络
  W-->>C: 目标网络及 IPv4 路由
  C->>P: 绑定 socket，INIT，OpenSession
  P-->>C: 当前事务成功
  C->>P: 导入模式与版本协商，准备业务
  C-->>R: SessionPrepared
  R->>G: 当前进入意图对应的 LoadGallery
  G->>P: 读取当前日期组、数量与句柄
  alt 整表可核对
    P-->>G: 同次查询的合法目录，允许明确零项
    G-->>R: 安装快照并绑定展示
    R-->>U: GalleryReady，随后验证首缩略图
  else 目录不完整
    G-->>R: 拒绝安装或撤销本次安装
    R-->>U: 明确失败或保留仍有效的旧快照
  end
```

```mermaid
sequenceDiagram
  participant R as Runtime
  participant D as 下载
  participant L as 独占媒体通道
  participant J as Room
  participant S as MediaStore
  R->>D: 手动选择或快速规则命中
  D->>J: 创建批次、逐项意图和暂存关联
  D->>L: 切换模式，核对对象，分段读取
  L-->>D: 当前变体长度和内容边界，安全复位
  D->>J: 私有文件大小和摘要已核实
  D->>S: 插入 pending 行
  D->>J: 先持久化 URI
  D->>S: 核对归属，复制并比对摘要，条件发布
  alt 更新一行且读回匹配
    S-->>D: URI、名称、类型、大小、摘要
    D->>J: 提交记录、历史与逐项完成
    D-->>R: 本项完成，全部完成再结束批次
  else 发布结果不明
    D->>J: 保留证据，等待本地对账
    D-->>R: 不报完成，不按名称重新分配
  end
```

| 状态或事件 | 放行证据 | 拒绝、取消及恢复 |
|---|---|---|
| Idle → Connecting | 显式命令、权限、前台服务实际确认 | 29–30 精确位置，31 起蓝牙扫描及连接，33 起附近 Wi-Fi。通知单独请求，拒绝通知不阻断相机。已去除不消费结果的主动 Wi-Fi 扫描 |
| BLE → AP → Wi-Fi | 普通与 RED 广播按厂商键 1240、类型、长度和注册核对。AP 状态按当前 Android 策略 8000 等待，8001/8003 就绪，均为十六进制 | 未就绪不申请网络。目标错误、旧回调、地址不符、路由缺失或 INIT 重开不符不放行。重试预算归编排器 |
| PTP → SessionPrepared | 传输建立、INIT ACK、OpenSession 匹配终包、导入业务准备分别成立 | 数据、嵌套 9053 和终包检查事务归属。kind 2 检查 opcode，kind 21 保留未知前缀语义。失步、截断、命令中途取消关闭对应流，完整业务拒绝分开处理。控制包 64 KiB、单次数据 8 MiB、8192 包为本地防护上限，原图按块计，不限制整张为 8 MiB |
| CatalogLoading → GalleryReady | 9053 日期合计与 D620 数量、D621 句柄一致，编码完整、无重复。当前 query 安装且 Runtime 接受相同 catalogID | 空卡、无卡、筛选零结果分别记录。取消、重复或新旧查询逆序不能覆盖现有快照。页面重组和空列表不发第二次首读 |
| QuickQuerying / DownloadAdmitting → Downloading | 快速查询可以先于 GalleryReady。当前参数、成员、变体与租约通过，再准备文件 | 暂停停止准入，归还通道，发布恢复的 HD 状态后再导航。已接受的模式在安全边界内复位，流失步后不继续写命令 |
| Recovering → 已完成或待确认 | 文件阶段、URI、私有路径、本任务名、归属、长度与 SHA-256 匹配 | 完整私有暂存只续本地提交，已发布只补对账。旧记录无可信摘要不补 DONE。未完成项需要持久 UID 或精确路径且新目录唯一匹配。当前 Wi-Fi 大多只有属性候选，提示重新选择。放弃后回到 None，不发送恢复成功事件 |
| Terminating / Failed | 先使旧会话失效，取消等待、停止准入、释放锁和资源 | 服务销毁不在主线程等待 Room 和 socket。异步清理完才释放进程内持有权，期间新服务返回可重试不可用。进程被杀不保证 onDestroy，重启依靠已写入日志 |

只在已建立传输且前台服务有效时持锁。唤醒锁每次最多 10 分钟，半程复核当前持有者、前台、权限与会话后续期。该数值是本地资源预算。系统限电、后台启动拒绝和 OEM 保活仍需实测。Android 查询 pending 记录和打开输出流分两次调用，存在时间窗口。发布与删除再用 owner、名称和 pending 条件约束。插入后未写入 URI 就强杀可能留下私有待发布行，禁止凭文件名前缀接管它。

## 3. XApp、Fujirama 和 iOS 横向复审

| 主题 | XApp 事实 | Fujirama 事实或线索 | Android 取舍 |
|---|---|---|---|
| BLE 身份 | XApp `BTManager` 区分普通与 RED 广播、服务特征和注册状态。`setFunctionMode` 版本比较可见 | Java 桥接保存广播和端点，AOT 有 bit 4 与重连线索 | 不按型号、名称或 bit 单独放行。生产五条规则按当前 GATT/INIT 证据选择，均标 EXPERIMENTAL |
| Wi-Fi | 按 SSID，可选 BSSID，官方路径有重试预算 | 首次固定 BSSID、后续 SSID 线索不足以作为统一规则 | 使用 Android `Network`、LinkProperties、IPv4、socket 本地地址和 request token，不移除已知 BSSID，不把扫描结果当连接证据 |
| PTP | 官方导入含模式、版本、目录和 Complete，但 DEX 不足以推出所有必经标准请求 | 有窗口、访问等待和重连线索，未证实参数覆盖 | 只保留已在 Android 资料和代码中核实的动作。DF28 两次一致、1–3 和实际写入成立后才准备图库。未知 kind 21 不猜语义 |
| Gallery | 过滤和卡槽是独立导入能力 | 多卡和过滤有调用线索，完整映射未知 | 本地投影和快照优先。远端筛选、切卡、D235 分块与续传不作为默认路径 |
| 下载 | 导入之后另等接收完成 | 静态线索支持窗口和恢复 | 逐项长度、格式边界、暂存摘要、MediaStore 读回和历史共同决定完成。源端没有摘要时声明等长坏片无法全检 |
| 生命周期 | 官方应用存在连接模型、导入任务和页面协同 | 有 Runtime/Reducer/命令通道线索，内部治理不全 | 单 Service → Runtime → 独占媒体通道。Android 前台服务、权限和进程重建单独处理 |
| 可选功能 | 拍摄、实时图像和相册有分离边界 | 没有足够证据复原完整停止与背压 | `CameraRuntimeCommand` 当前没有快门和监看命令。Darkroom 只接受已提交 `DownloadedAsset`。不制造空壳协议接口 |

iOS 已实现终态仅作横向查漏。它确认命令、恢复、GalleryReady、下载元数据和可恢复中断应分离。iOS 的后台时限、BLE 和系统网络模型不授权 Android 复制具体协议动作。Android 适配了 Android 的前台服务、权限、`Network.bindSocket`、MediaStore pending、Room 重开和服务销毁约束。

## 4. 迁移、删除和回退

- M0–M8 已按提交顺序合入本分支，旧 ViewModel、Transfer Service、KeepAlive Service、旧连接协调器未保留生产入口。`CameraService` 只保留配对和连接原语。`CameraRuntimeOwnerGraphTest` 约束 `CameraRuntimeService` 是 Runtime 唯一生产创建者。
- Room v1–v4 带数据迁移测试通过两次重开。配对记录、下载批次、逐项状态、暂存与 URI 不清库。回退按整批 APK、schema 和数据样本执行，不能运行中切换旧 owner。出现误删、错路由、假完成、重复 URI 时停止放量，保留日志。
- 同签名覆盖、升级后的复连、权限撤销、不同 OEM、普通与 RED、Android 29–30、31–32、33、34–35、单卡多卡、空卡和大文件仍未取证。下表是设备验收门槛。

## 5. 事实依据、阻塞项和过度设计

**已核实的代码事实** 来自本分支源码、1136 项本地测试、Debug 和 Release 构建。XApp 证据定位于 `BTManager.java:537–551,648–673,909–939`、`CameraConnectModel$setFunctionMode$1` 的 DEX 分支。Fujirama 证据定位于 `MainActivity.java:90–103`、`qs2.java:41–70` 和 AOT 线索。iOS 只查 `CameraSessionRuntime.swift` 的生命周期和恢复状态。

**阻塞项**

1. 无授权 Android 调试手机和相机，ADB 列表为空。无法证明 BLE、Wi-Fi、PTP、目录、GalleryReady、下载读回或 OEM 稳定性。
2. MediaStore 的查询、`openOutputStream` 和发布是分开系统调用。代码做 URI、collection、owner、pending、暂存名和摘要检查，但未在真实 Provider 上证明系统改名、强杀和重启窗口。
3. 未覆盖普通与 RED 跨固件、双卡真实切换、不同 Android 29–35/OEM、锁屏、后台启动、系统权限撤销和强杀恢复。
4. 现有连接规则的五项 GATT 要求是工程事实，全部仍是 EXPERIMENTAL。不同机身缺少可选特征时能否降级为较小能力需官方或真机证据。
5. 设备验收前不开放远程拍摄、实时监看、远端筛选、卡槽切换、SAF、有线导入或 Darkroom 算法。

**非阻塞项**

- lint 的 47 条警告主要是依赖版本、图标资源、API 注解和弃用 API。没有错误。
- PTP 本地包预算保护是客户端防护，不是相机能力限制。大原图需要在设备上测额外 IO 和耗时。
- 日志脚本按 session、generation、query、catalog、batch、transfer 严格串联。它是只读证据工具，不是生产第二状态机。缺日志只输出缺证据，不拼接成功。

**过度设计风险和控制**

- 没有引入并列 Coordinator、全局 RetryOwnerRegistry、FactsStore 或第二目录。内部以一个 Runtime、一个 reducer、一个独占媒体调度器串行化。
- 五条能力规则仍是实验性注册，不把版本、型号、RED、bit4 作为硬编码业务分支。
- 远程功能只保留产品边界和禁入口，未创建没有协议事实的命令。
- D235、窗口续传、默认多卡探测和标准 `0x1001` 等未证实动作没有进入主链。
- “稳定性”只对本地自动化成立。没有物理样本，不能给成功率、机型覆盖或全功能终态背书。

## 6. 设备验收矩阵和闭环标准

用同一个最终 APK，导出诊断日志，再运行：

```bash
python3 tools/android_runtime_evidence.py --log camtransfer-diagnostic-export.txt
```

| 维度 | 最小样本 | 逐项证据 |
|---|---|---|
| 连接主链 | 普通/RED 各一台，至少两固件，首次配对和复连 | `PAIRED_OR_RECONNECTED → TRANSFER_AUTHORIZED → CAMERA_ACCESS_POINT_READY → WIFI_BOUND → PTP_TRANSPORT_CONNECTED → PTP_INIT_ACKNOWLEDGED → PTP_SESSION_OPENED → FUNCTION_NEGOTIATED → GALLERY_SESSION_PREPARED → PREPARED_CAMERA_SESSION` |
| Gallery | 空卡、单卡、混合 JPG/HEIF/RAW、大目录、多次进入 | 同一 query `CATALOG_QUERY_STARTED → CATALOG_RESOLVED → CATALOG_INSTALLED`，随后同 catalog 的 `GALLERY_READY`，无重复安装或错序 |
| 下载 | 原图、压缩、高清预览、至少 3 项、暂停、取消、锁屏、断网、强杀恢复 | 同 batch/item 且 bytes>0 的 `DOWNLOAD_TRANSFER_VERIFIED → MEDIA_STORE_PUBLISHED → MEDIA_STORE_READBACK_VERIFIED → DOWNLOAD_ITEM_COMPLETED`。每项独立统计 |
| 权限和生命周期 | API 29–30、31–32、33–35，各一台 OEM | 首次授权、拒绝后重试、前台服务确认、进程重建、服务销毁、旧网络回调隔离、锁释放 |
| 数据升级和回退 | v1→v4 带数据、同签名覆盖、失败中回退 | 配对、已完成 URI、未完成暂存、幂等命令保持。禁止卸载清库作为验收 |
| 可选功能 | 另开实验批次 | 仅当有正式协议和设备证据后再设计并放行。拍摄结果未知不重发，监看必须有界背压和停止回收，Darkroom 只消费已提交资产 |

验收闭环条件为主链每个阶段都有同会话和代次证据，目录与 GalleryReady 分开，下载每项有读回，取消和恢复不误删，权限和服务重建通过，未知能力保持禁用。任一缺证据项标记为未完成，不能用本地测试替代。

## 7. 本次执行结果

- 本地单元测试：136 个测试套件，1136 项，失败 0，错误 0，跳过 0。
- Debug：`/Users/g01d-01-1224/Documents/camtransfer-android-runtime/app/build/outputs/apk/debug/app-debug.apk`，SHA-256 `0b2aea9291fe3ef065d57261e4a61e2aea8be28aabb8fc530f070da922af22d6`，使用本地 debug 证书通过 v2 签名校验。
- Release：`/Users/g01d-01-1224/Documents/camtransfer-android-runtime/app/build/outputs/apk/release/app-release-unsigned.apk`，SHA-256 `e8a5cf62e973db59b1af097b7ea10f3fd9eee1fda2bd83c4130f08c2aced23f9`。这是 R8 构建的未签名包，签名校验不通过属于预期，不能直接安装发布。
- lint：0 errors，47 warnings。警告集中在依赖版本、图标资源、API 注解和弃用 API。
- 设备：`adb devices -l` 没有设备。没有执行安装、覆盖升级、配对删除、清库、推送文件或相机操作。
