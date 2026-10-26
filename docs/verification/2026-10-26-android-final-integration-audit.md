# Android 分支归档与集成审计

审计日期：2026-10-26，时区 Asia/Shanghai。本文记录本轮实际 Git、源码和本地产物检查；历史测试报告不等于本轮测试，更不等于真实相机验收。

## 结论与交付范围

分支有效性取决于祖先关系、补丁等价性、当前生产实现和架构约束，不能按提交日期淘汰。`main` 的 iOS 合入不会自动吸收 Android 成果。

本轮以 `49977dea7af37431594c9b1fe741a030fe02a00f` 为 Android 集成基线，在独立工作树建立 `codex/android-final-integration`，merge 当前 `origin/main`，再选择性迁移 Wi-Fi 身份/生命周期、RED ACK 和 MediaStore readback。任务分支已集成的补丁不重复 cherry-pick。未合格的 WIP 保留原地，不把它们描述成已交付。

这是统一候选基线，不是全部 WIP 收尾完成或相机终态认证。没有删除旧分支，没有覆盖旧 WIP，没有 merge/push main。

## 1. main 的时间与 ancestry

已成功执行 `git fetch origin`。

| 含义 | 提交 | Git 记录时间（北京时间） | 内容 |
| --- | --- | --- | --- |
| 远端 main 最新提交 | `c42e8b01` | 2026-08-27 20:59:42 | iOS TestFlight build 20 |
| main 最近一次第一父链 merge | `d5c16315` | 2026-08-26 22:51:42 | XM5 iOS 连接生命周期诊断 |
| 前一次 main merge | `a3f426a5` | 2026-08-26 21:12:34 | iOS dynamic gallery runtime |
| Android 旧线最近一次同步 main | `5ea101c3` | 2026-08-12 15:23:08 | 合入当时 main `0dcec690` |
| Android 较新集成基线 | `49977dea` | 2026-08-15 10:48:11 | binder 发布顺序等最终修正 |

以上是 commit/merge commit 时间，不是 GitHub 服务器接收/push 时间。仅凭本地 Git 不能确定服务器操作时间。

刷新后 `origin/main...49977dea` 为 27 / 112 个独有提交。`49977dea` 比 `75c3dc53` 多 32 个提交，原来仅保存在 `8502` detached 工作树中。新分支已为这条历史建立具名入口。

`main` 最近 Android 业务提交为 `48898ee3`（7 月 30 日）；8 月 2 日 `5a9f6f35` 还更新过 app 图标。8 月的 Android Runtime/动态适配/媒体收口工作没有随 8 月 26 日的 iOS merge 进入 main。

本轮 merge 提交为 `14a122cf`。它引入 main 的 42 个 iOS/文档文件变更，Android `app/` 没有变化，无文本冲突。main 与 `49977dea` 均成为新分支祖先。

## 2. 架构依据与优先级

1. [动态多机型终态设计](../superpowers/specs/2026-08-12-android-dynamic-multimodel-terminal-architecture-design.md)：连接、Facts/Registry/Resolver/Plan、Orchestrator 与 prepared ownership。
2. [Gallery 媒体终态修订设计](../superpowers/specs/2026-08-14-android-gallery-media-terminal-closure-design.md)：必须使用 `1176543e` 修订及后续版本，替代 `75c3dc53` 初稿；冲突处以后者为准。
3. [修订实施计划](../superpowers/plans/2026-08-14-android-gallery-media-terminal-closure.md)：任务索引。未勾选 checkbox 不足以证明代码未实现，须对照实际提交和测试。

旧文档中的“待评审”、旧 SHA、旧 as-is 和旧测试数是历史状态，不能据此重新推倒已经实施的代码。8 月 15 日的 HD/下载 WIP 方案也不能仅因文件日期较新就替代上述所有权约束。

架构判定标准：

- 一个 App-level Runtime 和 authoritative ExecutionState；连接执行状态只是一轮 attempt 的证据。
- 一个 Orchestrator，通过 Facts → versioned Registry → Resolver → session-local Plan 选择协议 primitive；响应只修订当前 Plan，不污染全局规则。
- prepared ownership transfer 后一个物理 CommandLane；Catalog/Thumbnail/HD/Download 无旁路。
- UI 仅使用不可变 presentation 和 session/catalog-bound intent gateway。
- query identity、installed membership identity、metadata revision 分离；encoded complete 与 decoded ready 分离。
- Manual/Quick/Recovery 一个 Download owner；Quick ephemeral query 不安装 Gallery。
- durable app staging → provider publish → readback；local-first reconcile；重连须新 session fence。
- 未验证机型保持 EXPERIMENTAL；Legacy 与 RED 的物理证据分别记录。

动态适配已经存在于 `35b2a880` 及后续连接提交。适配的是 GATT/授权、AP 激活、PTP INIT、Function/bootstrap、Catalog 查询能力和安全重试条件，不是多建一套 Runtime。只支持 RED 可以缩小规则/验收矩阵，但不能取消 session facts、未知能力拒绝和版本协商。

## 3. 各 Android 分支的判定

表中分支名统一带 `codex/` 前缀。判定针对补丁，不代表可以删除对应工作树。

| 分支（省略前缀） | tip | 主要独有工作 | 对集成基线的判定 / 操作 |
| --- | --- | --- | --- |
| android-thumbnail-visible-order-latest | `48898ee3` | 缩略图顺序、格式 badge | 已是祖先；不重复合并 |
| android-terminal-architecture-design | `7952451c` | Runtime、单 lane、Catalog/Gallery、journal、FGS、下载恢复 | 已是祖先；作为历史基线，7 项 WIP 保留 |
| android-dynamic-multimodel-terminal | `75c3dc53` | 动态事实/规则/计划、Orchestrator、prepared session、媒体 admission | 已是祖先；32 个后续提交已升级其架构，72 项 WIP 单独处置 |
| android-download-submission-task4 | `4f266312` | 统一 submission、origin/attempt、路由、Room v3 | patch 等价 `2e94e1a8`；不重复合并 |
| android-quickdownload-task5 | `ef1f0e67` | 规则持久化、首次配置/后续快捷入口、导航原语 | patch 等价 `7d0dab18`，实际接线还有 `40240be0`；不重复合并 |
| android-diagnostics-task9 | `7e78ae22` | 结构化 telemetry schema / 脱敏 | patch 等价 `7965b458`；不重复合并 |
| android-mediastore-task6 | `b54e0530` | durable staging、commit/readback、Room v4、reconcile | 已适配到 `276a7088`；range-diff 差异是 preflight 上下文；不重复合并 |
| android-compatibility-task7 | `16e21843` | unknown fail-closed、typed transport loss 顺序 | `395d02f6` patch 等价 `b1ebdeab`；tip 已适配到 `22b36d11`，差异为并行导航上下文；不重复合并 |
| android-telemetry-wiring-task9 | `e092ca63` | Gallery/连接事件接线 | patch 等价 `9f0f8d04`；不重复合并 |
| android-telemetry-transport-task9 | `d724b8d3` | transport/media lane 事件接线 | patch 等价 `d093d505`；不重复合并 |
| android-service-recovery-task8 | `29bf1263` | started+bound、FGS policy、前后台/local-first 恢复 | 已适配到 `87a307e7`；range-diff 为 mailbox/transport/导航集成上下文；不重复合并 |
| android-final-runtime-fixes | `a68a4136` | terminal boundary session owner/fence | patch 等价 `d9115816`；不重复合并 |
| android-final-download-fixes | `823dc250` | 下载失败分类、pending 清理 | patch 等价 `a4d03a81`；不重复合并 |
| android-final-security-client-fixes | `d0c5b2d8` | telemetry redaction、client binding | 已适配到 `34d5b0c3`；集成版还保留 transport-session binding，后有 `ad78a568` 脱敏；不重复合并 |
| android-raw-d621-diagnostics | `b89cc274` | 旧 Gallery normalization、缩略图/cache、筛选、RAW/PTP 行为诊断 | 仍有 11 个非祖先提交；禁止笼统称“已合入”。旧 UI/controller owner 不整分支恢复，保留行为参考；有价值的需求移入当前 owner 后才可交付 |
| （detached 8502） | `49977dea` | authoritative ExecutionState、Runtime intents、身份拆分、decode、统一下载、上表集成与最终修正 | 有效，选作唯一 Android 集成起点；47 项 WIP 独立审查 |
| （detached stable-verify） | `f122abe3` | 早期连接/相册/下载验证快照 | 历史对照；不是最终架构交付起点，也不是最新稳定认证 |

证据方法：对原子 commit 使用 `git cherry` 和 `git range-diff old^! integrated^!`；对祖先使用 `merge-base --is-ancestor`。`git cherry` 的 `+` 不能直接解释为“功能没合入”，也不能用整个旧 branch tip 与新集成 tip 的大 diff 代替补丁审查。

## 4. 未提交 WIP 的决定与冲突

完整逐文件清单、基准 HEAD、原文件 SHA-256 与 tracked diff hash 见 [source inventory](2026-10-26-android-source-inventory.json)。这是保护证据，不含原始 patch/凭据。

| 来源 / 逻辑单元 | 本轮决定 | 理由与后续门禁 |
| --- | --- | --- |
| f6df Wi-Fi identity/readiness/retirement + tests | 选择性迁移 | 同一 live Network 的 available + capability identity + route 后才能绑定；回调退役和绑定串行；保留精确请求脱敏 fallback |
| f6df RED Identification ACK helper + tests | 迁移 OR 位设置 | 保留第四字节其他位，不扩大到未证实的轮询/保存号码复用 |
| 8502 MediaStore readback + tests | 迁移 | 支持 provider 重名后缀、HEIF 命名/MIME alias、最多 20 次/100 ms metadata readback；仍要求 URI、pending=false、精确 size、兼容 name/MIME |
| f6df Runtime/UI/download presentation | 不原样导入 | 仍暴露 callable GallerySession、直接 DownloadBatchRequest，并在新下载时隐式 discard 旧 recoverable batch；与新 owner/submission/recovery 契约冲突 |
| f6df JPEG validator | 拒绝原样迁移 | ≥64 KiB 就补 EOI 会把不完整内容伪装成成功；保留当前完整性判定 |
| 8502 JPEG parser/partial read | 拒绝原样迁移 | 扫描第一个 EOI 截图/停读，可能命中 EXIF 内嵌缩略图，需 marker-aware framing 测试和实现 |
| 两份 RAW preview source | 不原样导入 | `handle+1` 候选及标准缩略图 fallback 不能直接作为通用 HD 能力；需 capability、关联身份和 variant 语义 |
| 8502 remembered secure authorization | 不原样导入 | 仅存在 characteristic 就重跑 secure handshake，缺少当前 Plan 的授权事实，违背 remembered 不默认重放 pairing write |
| 8502 AP state fresh read | 保留待独立证明 | 方向有价值，需验证 read/notify 时序、取消传播和 barrier budget，不能连同 remembered 授权补丁整体搬入 |
| 8502 normal locator / stable recovery identity | 初次候选暂缓；真机失败后定向实施 | 67ecba3f 候选把 NORMAL 也限制成稳定身份，真实照片被拒绝。修订规范并区分 NORMAL 当前 locator 与 RECOVERY 稳定身份，保留 stale fence/identity 校验及恢复限制；见媒体验收修复记录 |
| 8502 Runtime download presentation、progress、recovery UI | 保留待拆分 | 需求有效，但与上述身份、discard、新导航接线耦合；需 current Runtime tests，不能整文件覆盖 |
| 8502 DAO 删除状态限制 | 拒绝原样迁移 | 无状态条件的 DELETE 扩大 recoverable discard 权限，破坏 journal 防线 |
| 8502 HD 30 项预取 | 延后 | 与 current/next/previous 有界预取及内存预算有关；先保留终态已实现 pipeline，不扩大未经实测的预取窗口 |
| f6df protocol strategy rename/Function 版本/registration cleanup | 保留待独立审查 | 不与 Wi-Fi 修复混合；策略标识更名不构成适配完成，版本协商/忘记配对行为需专门契约与真实证据 |
| 7952451c 的 Filter/Quick WIP | 原地保留 | 新集成已有 Filter/ephemeral Quick owner；不恢复旧命令入口，可作需求参考 |

“未导入”不表示需求无价值；“废弃”只指与终态冲突的旧实现路径。保留源文件和分支，后续不需要找回丢失补丁。

集成时发现的具体语义冲突：f6df 的 `WifiTransportEvent.Lost(networkHandle)` 与新基线的 `Lost(CameraWifiTransportBinding)` 不同；若直接取旧文件，会丢失 session/generation 隔离。本轮保留 typed binding，且在 ready 后才允许绑定 session，并补充当前 session loss/重复 loss/无关 Network loss 测试。RED helper 同样保留新基线的 `RememberedGalleryAuthorizationRequired` 模式。

## 5. 历史构建证据（不当成本轮验收）

下列数值由当前磁盘 XML/APK 重新读取；报告可能只覆盖部分 suite，文件不与精确干净 commit 自动绑定。所有现存测试 XML 中 failures/errors/skipped 均为 0。

| 工作树 | XML 测试数 | 磁盘存在 APK | 含义 |
| --- | ---: | --- | --- |
| final-runtime | 969 | 否 | 只有历史测试报告 |
| final-download | 972 | 是 | 历史 APK，不是最终集成产物 |
| final-security | 975 | 否 | 只有历史测试报告 |
| compatibility | 869 | 否 | 只有历史测试报告 |
| mediastore | 902 | 是 | 历史 APK |
| service-recovery | 933 | 是 | 历史 APK |
| diagnostics | 17 | 是 | 仅 2 个 XML，不能声称全量测试通过 |
| submission | 870 | 否 | 只有历史测试报告 |
| quickdownload | 880 | 是 | 历史 APK |
| telemetry-transport | 938 | 否 | 只有历史测试报告 |
| telemetry-wiring | 921 | 否 | 只有历史测试报告 |
| 8502 dirty snapshot | 1023 | 是 | APK `c6b56bd16cc3…`，未绑定可复现干净提交 |
| f6df dirty snapshot | 857 | 是 | APK `8485d042e2aa…`，此前安装/用户试用来自该线 |

历史 lint XML 包含 warning/information，不能把“无 error”写成“0 issue”。旧 APK 即使 build 成功，也不能说明基线更完整。用户此前反馈连接/下载可用而缩略图卡顿，只能作为对应安装版本的交互反馈，不能推广到此集成候选。

## 6. 本轮验证与剩余工作

main merge 后、WIP 迁移前：984 tests / 0 failures / 0 errors / 0 skipped，使用新工作区完整运行。

Wi-Fi/ACK 迁移前复现 21 tests 中 9 failures（真实断言失败，不把后续 helper 缺失造成的编译失败冒充行为证明）。迁移时保留 typed session binding。MediaStore 迁移前 72 tests 中 4 failures，分别为重名后缀、HEIF extension、HEIF MIME alias、延迟 metadata readback。

最终测试/build/lint/APK 证据见 [本轮验证记录](2026-10-26-android-final-integration-verification.md)。不复用旧 APK，不在本轮自动替换手机安装版本。

下一阶段按依赖收口：

1. 当前候选真机验证：先同一 RED/固件完成首次配对、remembered reconnect、Wi-Fi 取消/断线，再测 Catalog、缩略图滚动/回滚、HD、Manual/Quick、MediaStore、后台/重建恢复。
2. 在新 Runtime 内处理下载身份/presentation 的剩余需求，补齐 admission 失败释放与稳定 identity/recovery 矩阵；禁止 implicit discard。
3. 以完整 JPEG framing、明确 variant、capability-aware RAW source 修订预览 WIP，再迁移；不能靠 marker 拼补和加预取数认定性能终态。
4. 量化 viewport single-flight、重复相机读取、decode 时间、缓存预算和 UI 帧时间。现有后台 DecodeRuntime 不是“所有性能问题已解决”的证据；整份 cache projection 的开销仍需 profile。
5. RED 保存 Identification 复用/有界轮询、SDK busy 4102 与 wire 映射、`initializeFirst(false)` 的槽位/压缩/current thumbnail 语义，仍按官方证据单独对齐；不猜测 raw PTP 错误码。
6. Legacy 保持独立物理验收，不因共享 Runtime 而宣称已验证。新分支全部门禁与目标相机矩阵确认后，才具备向 main 合入的依据。

## 7. 可复核命令

```sh
git fetch origin
git log -1 --format='%H %cI %s' origin/main
git log origin/main --first-parent --merges -3 --format='%H %cI %s'
git rev-list --left-right --count origin/main...49977dea
git cherry 49977dea codex/android-final-runtime-fixes
git range-diff '29bf1263^!' '87a307e7^!'
git range-diff 'b54e0530^!' '276a7088^!'
git range-diff '16e21843^!' '22b36d11^!'
git range-diff 'd0c5b2d8^!' '34d5b0c3^!'
git merge-base --is-ancestor origin/main HEAD
git merge-base --is-ancestor 49977dea HEAD
git diff --check
```
