# Android 首次配对回归修复设计

## 结论

当前首次配对回归不是权限或系统未扫描。真机持久日志证明 App 多次启动扫描、找到相机并完成过一次 BLE handshake。失败由三个行为叠加产生：首次点击被 preflight 硬门截断；扫描期间 Runtime 仍显示 `IDLE`；连续点击使用随机 idempotency key 入队多个 `PairAndConnect`。第一个命令建立系统 bond 后，第二个命令再次执行 fresh pairing，随后被 stale-bond 校验阻断。

## 目标行为

- 无已保存相机时，点击“开始配对”立即提交一次 `PairAndConnect`，配对模式说明仍显示但不作为二次确认门。
- 同一个在途连接意图只允许执行一次；连续点击、重复回调和重复 envelope 不得再次扫描。
- Runtime 在 BLE 扫描开始时立即发布 `DISCOVERING`，UI 显示“正在发现相机”并移除可重复配对入口。
- `PairAndConnect` 到达等待相机/手机确认阶段后，只允许 `ConfirmPairingAndConnect` 继续，不允许再次 fresh pairing。
- 保留真正的 stale system bond 校验；不自动删除系统 bond，不按具体机型放行。

## 边界

修改范围限于首次配对意图 admission、Runtime 配对阶段状态和连接呈现。BLE 广播识别、GATT wire sequence、Wi-Fi/PTP/Catalog 与下载链路不在本次修改范围内。`Write start failed: 201` 保留为独立诊断信号，不用重试或放宽安全门掩盖。

## 验证

- RED→GREEN 单测覆盖一次点击直接配对、preflight 单次消费、连接 single-flight、稳定 idempotency key、等待确认阶段拒绝重复 fresh pairing。
- 运行 Android 全量 unit test、assembleDebug、lintDebug 和 `git diff --check`。
- 覆盖安装到 `1272698e`，冷启动后检查 package/version。
- 真机操作配对时，持久日志必须显示单次用户意图仅有一条 `Pair with camera started`，并在找到相机后进入 handshake/confirmation；没有真实相机完成证据时明确标注未验证。

## 最终实现与证据（2026-08-13）

- `CameraConnectionIntentAdmission` 将一次用户动作限制为一个稳定 attempt；首次点击直接配对，连续点击不再重复提交 fresh pairing。
- Runtime 发布 typed `CameraPairingState.SCANNING/AWAITING_CONFIRMATION`，等待确认时拒绝重复 `PairAndConnect`。
- `activeConnectionTask` 是配对、确认、记忆相机直连以及 Wi-Fi/PTP connect 的统一 cancellation owner；用户、通知和 Service 销毁都先做 out-of-band cancellation，再提交唯一 idempotency key 的 Disconnect。
- 配对确认后的 Service-owned BLE handshake 通过一次性 `VendorWifiRuntimeHandshakeLease` 移交给 Runtime；复用必须同时满足 live GATT、传输特征、身份、相机 ACK 和 TTL，移交后 Service 立即放弃引用，物理清理由 Orchestrator 单一 owner 执行。
- Runtime 的生产连接计划将 Wi-Fi barrier 的 `wifiMaxAttempts` 设为 3；Wi-Fi 失败只重试 `WIFI_BOUND`，不重新执行 BLE、传输授权或 AP 激活。
- remembered direct-address 连接在 UI 中显示“正在直连已配对相机”，fresh pairing 才显示“正在发现相机”。
- 保留 stale system bond policy 和 BLE wire sequence，没有按 X-T5 或其他单机型写死。
- 最终只读 code review：APPROVED，无 Critical/Important blocker。
- 本轮最新单测：726 / 0 failures / 0 errors / 0 skipped；`assembleDebug`、单 worker `lintDebug`、`git diff --check` 均成功。
- 最新 APK：`app/build/outputs/apk/debug/app-debug.apk`，SHA-256 `673805e2c75d27a2ae40fb5359968d0238dbac858d58cd6498afefabdfe8843f`。
- 设备 `1272698e` 覆盖安装成功；冷启动 `Status: ok`、`LaunchState: COLD`、421ms，0.6(8)，Runtime Service 已绑定；安装后 DB 没有自动新增 Connect/Disconnect，未发现启动 crash/ANR。
- 真实相机配对/连接仍未验证：本次没有相机端配对注册模式与确认动作证据，不能据安装/启动结果声称搜索、BLE handshake、Wi-Fi/PTP 或 Catalog 成功。
