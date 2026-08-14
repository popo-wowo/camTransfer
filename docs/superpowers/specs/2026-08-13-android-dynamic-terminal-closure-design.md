# CamTransfer Android 动态终态闭环设计

**状态：** 用户已确认实施。

**依赖设计：** `2026-08-12-android-dynamic-multimodel-terminal-architecture-design.md`

## 1. 结论

当前实现已经具备单一 `CameraSessionRuntime`、单一连接 Orchestrator、Facts/Registry/Plan Resolver、媒体 lane、Catalog Runtime、唯一 Download owner 和 generation/session fence，但尚未达到终态完成：生产执行仍主要落到一套 `current-baseline` Strategy，`initialCatalogStrategy` 未实际控制 Catalog，Runtime cutover 丢失了 main 原有的全量占位 Catalog 和后台 metadata 扩展语义，Presentation 还把 `TransportReady` 提前呈现为最终连接成功。

本轮必须完成终态闭环，不接受按 X-T5 或任何单机型写死，也不恢复 ViewModel/Compose 对 BLE、Wi-Fi、PTP 或 Catalog 的直接所有权。

## 1.1 XApp 证据与 Android 复用边界

本设计不是凭空推测，也不是复制 XApp 的 Java/Native 文件。每条连接行为按以下证据等级进入实现：

| 行为 | 证据来源 | Android 复用方式 | 生产约束 |
|---|---|---|---|
| BLE 发现、`connectGatt`、`discoverServices`、配对记录和相机身份 | 官方 Android XApp APK 静态分析与同机 Android logcat；见 `docs/android-official-xapp-connection-analysis.md` 的配对/GATT章节 | 复用 Android `BluetoothLeScanner`、`BluetoothGatt`、bonded-device API；由 `CameraVendorBleHandshake` 重新实现 | address/serial/GATT identity 必须匹配；同名多候选 fail-closed |
| 相机 AP 启动顺序、AP state barrier | 官方 Android XApp characteristic/写入顺序 | 复用现有 GATT characteristic read/write/notify 能力 | 未拿到 AP-ready evidence 不得进入 Wi-Fi |
| 精确 Wi-Fi handover | 官方 Android XApp `WifiNetworkSpecifier`/`requestNetwork` 静态分析和实机日志 | 复用 `WifiNetworkSpecifier`、`ConnectivityManager.NetworkCallback`、`NetworkCapabilities`、`LinkProperties` | literal SSID + passphrase + optional BSSID；禁止前缀猜测和无身份候选穷举 |
| PTP socket 绑定 | 官方 `ControlFFIR` 可见的 `Network.getSocketFactory`/`bindProcessToNetwork` 行为；PTP opcode 另由 XApp/iPhone 抓包证明 | 复用目标 `Network.socketFactory`、Android `Socket`、现有 `FujifilmProtocolEngine`/`PtpConnection` | Android 平台 API 可复用；`ControlFFIR` native 黑盒不能直接链接或假装复用 |
| Catalog、缩略图、导入/下载 | XApp 可观察调用顺序与 PTP 抓包；同机同固件 A/B 才能升级 wire 规则 | 复用现有 Kotlin PTP parser、MediaStore、Runtime media lane | 未验证的 opcode/重试保持 `EXPERIMENTAL`，不进入全局默认策略 |

明确区分三类结论：

1. **已证实行为**：官方 Android APK/API 或同机抓包/logcat 直接观察到，可进入共享平台适配层。
2. **实现假设**：为兼容黑盒 `ControlFFIR` 而重实现的 Kotlin primitive，只能通过测试和日志验证，不能称为 XApp 内部实现。
3. **真机兼容结论**：必须有同机型、同固件、同路径的 Android 成功日志；没有相机证据时只标记“动态路径覆盖，真机未验证”。

## 2. 动态连接原则

生产连接决策的证据优先级固定为：

```text
remembered identity / endpoint candidate
  -> BLE advertisement evidence
  -> live GATT services and characteristics
  -> pairing ACK and current-session Wi-Fi credentials
  -> AP-ready evidence
  -> exact Android Network binding evidence
  -> PTP INIT acknowledgement and transport evidence
  -> function/version evidence
  -> session-local Plan revision
```

机型名称和固件版本是低优先级事实或经过验证的 Registry 条件，不能在生产主链中直接 `if/when` 路由。未知相机只能执行 Registry 明确允许的安全 bootstrap；证据不足时停止并输出 typed failure，不得穷举私有命令。

每个 Plan 字段必须有真实生产 dispatcher：pairing、activation、BLE endpoint、PTP INIT、function negotiation、gallery bootstrap、initial catalog、retry。若 Registry 选择了没有 dispatcher 的 Strategy，必须在对应 barrier 前失败，不能静默回退 baseline。

## 3. 连接与 Gallery 状态

状态语义固定为：

- `TransportReady`：BLE/Wi-Fi/PTP/Function 已建立，尚不能承诺相册可用。
- `CatalogLoading`：已取得或正在取得 Catalog，UI 显示“正在读取相机相册”，不得显示最终“已连接”。
- `GalleryReady`：当前 `cameraID + sessionID + generation + catalogGeneration + snapshotID` 的 authoritative Catalog 已验证并发布。
- `CatalogExpanding`：首屏已经可用，唯一 Catalog owner 正在后台补齐 metadata；不阻止进入相册。
- `CatalogComplete`：全量 handle 已被 Catalog 接纳，metadata 补齐任务已完成或每个失败项都有明确状态。

连接页只在 `GalleryReady` 时显示最终完成态并自动进入相册。`TransportReady/CatalogLoading` 显示进度状态；取消操作可以保留，但文案必须明确为“取消读取相册”，不能与“已连接”并存。

## 4. 全量渐进 Catalog

阻塞首屏路径只做：

1. 按 Plan 执行官方 Catalog bootstrap，取得 baseline/扩展 handle 列表、日期分组和格式提示。
2. 保留相机返回顺序，接纳全部 handles，而不是只取最新 200 条。
3. 立即由 `CameraCatalogRuntime` 发布全量 placeholder snapshot，使 Gallery 可进入。

后台扩展由同一个 `CameraCatalogRuntime` 创建 generation-fenced child job，经唯一 `CameraMediaScheduler` 分批解析 ObjectInfo：

- 可见窗口缩略图优先于后台 metadata。
- 每批增量生成新的 immutable Gallery snapshot；不得在原 snapshot 上原地修改。
- 新 snapshot 保留 `cameraID/sessionID/catalogGeneration`，更新 `snapshotID` 和 metadata progress。
- 旧 generation/session 的结果只能丢弃，不能发布。
- download exclusive lane 会暂停后台 metadata，结束后由 Runtime 恢复。
- Catalog 完整度表达 `acceptedHandles/resolvedMetadata/failedMetadata/totalHandles`。

首屏不再串行读取 200 个 ObjectInfo。200 可以作为后台批次或节流参数，但不能成为 Catalog 总量上限。

## 5. 筛选和下载

JPG/HEIF/RAW/视频筛选必须使用 Catalog 中的 resolved format 和 handle-format hints；placeholder 未解析时只能使用真实 hint，不能猜测格式。随着 metadata snapshot 更新，筛选结果自动更新。

手动下载、快速下载和恢复下载继续提交到唯一 `CameraDownloadRuntime`。下载前必须把选中 media 从当前 Catalog snapshot 解析为 session-fenced `CameraMediaReference`，所有 PTP 属性写入、ObjectInfo 和流式读取均走同一媒体 lane。命令被 Runtime 接受不等于下载成功；只有 sink commit 和持久记录完成才发布 Completed。

## 6. 测试与真机验收

自动化必须覆盖：

- `TransportReady + CatalogLoading` 不呈现最终 Connected。
- 全量 2435 handles 首次 snapshot 不截断且无需 200 条 metadata 完成。
- metadata 分批发布、顺序保持、generation/session stale rejection。
- 下载独占暂停/恢复 Catalog expansion。
- Registry 为不同 GATT/wire facts 选择不同 Strategy；未实现 Strategy 明确失败。
- production source 无型号名控制流。
- JPG hint/resolved metadata 两条筛选路径。
- 下载只有 sink commit 后才完成。

真机必须证明：

- 连接时间线各 barrier 耗时。
- Wi-Fi/PTP 成功后 UI 状态一致。
- 首屏进入时间显著早于全 metadata 完成。
- Catalog total 等于相机返回的 handle 总量；当前样本应为 2435。
- 可以浏览 7 月 11 日之前的历史照片。
- JPG 筛选可见真实 JPG。
- 至少一张 JPG 原图或压缩图下载完成并能在系统相册读取。

其他型号没有对应真实相机日志时，只能标记“动态路径已覆盖、真机未验证”，不能升级为 VERIFIED。
