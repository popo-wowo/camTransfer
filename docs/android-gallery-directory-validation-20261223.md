# Android 相册目录校验落地记录

2026-12-23，基线为本地 main 的 `95c9befc`。此提交已合入 `f3e5c847`，两个提交的 app 目录树均为 `f8f27b17`。旧工作区 `e3d90d16` 的历史问题须在此基线上逐项复核。未合入其他工作区的本地修改。

> 以下为 M0 历史记录。`ae7c8ebe` 已删除启动时无条件写入格式条件和扩大目录的路径。当前采用相机实际返回的整表，ObjectInfo 确认格式。事务校验已经落地，详见[集成复审](verification/2026-12-23-android-runtime-closure.md)。

## 生产路径

`DefaultCameraSessionRuntime.loadGallery` 通过 Catalog 与媒体调度器进入 `VendorWifiTransportOperations.queryCatalog`。只有 `PtpVendorWifiMediaPort.loadCatalog` 调用 `PtpConnection.loadCameraVendorGalleryObjectHandles`。协议层完成校验并交付目录，Runtime 安装后发布 Gallery。目录完成、GalleryReady 和下载成功分别验收。

| 输入 | 本批行为 |
|---|---|
| 9053 短包、声明多于实际、无法辨认或多余尾部 | 拒绝作为完整日期分组。解析时机在数据包合并后，保留既有的嵌套包处理 |
| 9053 明确零组、D620 和 D621 同为零 | 接受空目录。读取元数据不会重启目录或触发标准枚举 |
| 日期合计、数量、句柄不一致 | 新结果不对外发布。读取方一次取得同一份目录快照 |
| 可选格式响应完整但内容无效 | 不写入格式提示。扩展结果仅在包含原目录全部句柄并新增对象时替换，保留相机顺序 |
| 格式探测取消、断流、包长度非法、会话未打开、事务无效或传输不完整 | 拒绝发布本次目录，错误交给调用方 |

本批沿用已有查询和格式掩码，未增加协议动作或型号分支。只处理当前整表查询。未验证的分页、其他空卡编码、卡槽切换后句柄重映射与断线后的会话重建仍需独立验证。收到事务无效错误与主动比对每次响应的事务号是两项工作，后者尚未落地。

## 验证与后续

- [模拟相机回放](../app/src/test/java/com/camtransfer/protocol/PtpGalleryDirectoryTest.kt) 使用生产解包和目录查询代码。首批 6 个样例在修复前有 5 个失败。本批最终覆盖 13 个回放场景，另有 2 个新增解析测试。
- `./gradlew --offline :app:testDebugUnitTest :app:assembleDebug` 在本地通过。128 份 XML 共 1061 项，失败、错误、跳过均为零。Debug APK 通过本地签名验证。ADB 当时无连接设备。
- 下一批优先复核 PTP 请求与响应事务号、会话号和 INIT 连接号，验证失步时如何关闭旧流。另需核查同一 Wi-Fi Network 的实际 socket 路由与 DF28 版本分支。
- 真机分别检查空卡、正常目录、大目录、混合格式和中途断网。保留相机固件、手机系统、操作日志、实际目录成员与顺序，确认一次查询只安装一次快照。目录解析通过不能证明真机连接成功率。
