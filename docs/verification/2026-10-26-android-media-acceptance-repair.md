# Android 媒体验收失败与修复记录

日期：2026-10-26，Asia/Shanghai。工作树：`android-final-integration/camtransfer`，分支：
`codex/android-final-integration`。修复基线 `4812be24`；main 保持 `c42e8b01`，不合入、不推送。

## 验收结论

APK `67ecba3f97c199b2bcc77f55c19bbc0a04035f3e31264800ce5216bcd8e77117` 真机验收失败。
用户报告进入相册多次闪空、缩略图部分加载后停载且卡顿、下载全部失败、高清切换异常。
历史 1008 个单测和成功构建不能覆盖这些缺陷，也不能当作稳定版本证据。

失败现场独立冻结于工作树 `tmp/device-logs/android-final-integration/failed-acceptance-20261026-1700/`。
持续日志位于同级 `20261026-164836-1272698e-67ecba3f97c1/`；diagnostic 文件重写会重放历史，
查询必须限定 2026-10-26 的验收时间并去重，不能把 8 月记录当作本次证据。

## 已确认的问题与当前修复

| 用户症状 | 代码原因 | 修复边界与证明 |
| --- | --- | --- |
| 全部下载失败 | StableCameraDownloadRequest 在普通下载也要求稳定跨会话身份；当前照片 hydrate 后仍为 ATTRIBUTE_CANDIDATE，stableMediaKey 为空即抛错 | CameraDownloadRequest 携带本次 locator + hydrated identity；NORMAL 校验 session fence、camera、locator、identity；RECOVERY 仍要求 journal stable identity |
| 提交失败后相册停载 | exclusive access 已获取，但 submission 构造位于旧 hydration catch 之外，异常未释放访问权 | Manual/Quick/Recovery 在交接异步执行前使用 NonCancellable finally；接管后仍由下载任务 finally 释放 |
| 闪空、卡顿 | VM 每次缩略图/HD publication 重投影整个 3534 项目录，重复构建 cache map；缺少 Catalog 时 isLoading=false；UI 再合并目录 | 按 immutable snapshot/map 引用判断是否重投影；未取得权威 Catalog 时保持 loading；UI 直接消费 VM 投影，缓存批量替换 |
| 缩略图部分加载后停载 | remember 的 derivedStateOf 捕获首次 sortedFiles/columnCount，目录替换后仍沿用旧输入；intents 晚绑定可能丢失视口 | 显式 remember 输入键；Compose 重组回归验证目录、可见项、列数改变；绑定到达后重放最新视口 |
| 高清只加载一张、模式竞争 | LIST intent 仅带首张，dialog 同时提交 thumbnail 请求，下载释放固定恢复 thumbnails | LIST 携带全部可见 handle；大图不提交 thumbnail；下载恢复原 mode；activate 新 focus 后再 resume |
| 高清下载后仍卡顿 | release 的局部 mode 判断会被 terminal ReturnToGallery 无条件 metadata 重启绕过 | metadata 启动入口统一检查 THUMBNAILS；阻塞 unresolved metadata 的测试检查下载结束后仅新增选中项 hydration 读取 |
| 排序/筛选后滑到下一张仍等待 | FULLSCREEN 预取用原始 Catalog 顺序，pager 使用 sortedFiles | VM 从实际展示序列取 previous/current/next；Runtime 复制并校验最多三项，再按 current/next/previous 读取 |

设备证据：16:54:51-52 的日志显示下载进入 DOWNLOAD_ADMITTING，并成功读取选中对象 ObjectInfo（HEIF，
已取得 filename/size），随后未见该次原图传输启动。日志没有记录 submission 异常堆栈；身份约束缺陷由源码
和修复前失败的回归测试确认，不能声称设备直接打印了该异常。下载是否能保存成功仍需新包真机验证。

## 与历史分支的关系

不是所有旧优化都缺失。新集成基线已包含统一 Runtime、动态适配、viewport pipeline、后台 decode 和缓存。
8502 WIP 对 NORMAL session locator / RECOVERY stable identity 的区分在第一版候选中暂缓迁移，
这次失败证实该需求必须在新 submission 契约中实施。保留新架构，不恢复旧 UI-owned GallerySession、
隐式 discard、宽松 JPEG 完整性判定或无依据的 RAW 邻接 handle。

## 本次自动化及审查

- 已有修复先前已执行完整单测和 assemble；新增审查修复后重新执行，以最终记录为准。
- 两个新增审查回归在修复前实际失败：HD 完成后 ObjectInfo 次数 expected 2 / actual 3；
  fullscreen 展示序列 expected [4,2,1] / actual [2]。首次测试夹具阻塞了下载本身的 hydration，
  已改为仅阻塞未选中的 handle 2，之后才获得上述行为失败证据。
- 只读复审确认两项 P2 路径收口，未发现新增 Critical/Important；复审没有执行构建或真机操作。
- 最终完整单测：124 suites / 1026 tests / 0 failures / 0 errors / 0 skipped；
  `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug` 同次运行 exit 0，47 秒。
- lint：0 Error/Fatal、34 Warning、4 Information；diff whitespace 检查通过。
- 前一轮完整测试 1026 项中有 1 项因测试辅助 RecordingCameraRuntimeTelemetrySink 的 ArrayList
  并发遍历抛 ConcurrentModificationException；已改为同步写入/读取快照，再获得上述全量通过结果。
  原有 HD 模式切换用例的无界等待也已加超时，不用无限等待掩盖失败。

## 修复候选安装

- 已验证 `app` Git tree：`1864cb5330f217600f672096b3b52a7400b19d00`。
- APK：`app/build/outputs/apk/debug/app-debug.apk`，35,352,021 bytes。
- SHA-256：`7e07da91ba7942d179e2f40d8caeffc717548460475ec014f00dafbc889b227f`。
- 2026-10-26 17:58:26 覆盖安装 Xiaomi `1272698e`，`adb install -r` 返回 Success，保留应用数据。
- 安装后从设备拉回 base.apk 核对同一 SHA-256；versionName `0.6`、versionCode `8`。
- MainActivity 冷启动返回 Status ok，575 ms。启动证据不代表相机验收通过。
- 持续 collector PID `15663`，原 exec session `99046`；本轮用
  `REPAIR_7e07da91ba79_INSTALL_BEGIN`、`REPAIR_7e07da91ba79_LAUNCH_BEGIN`、
  `REPAIR_7e07da91ba79_USER_ACCEPTANCE_READY` 分隔版本。
- 修复前诊断快照保存在原 capture 目录 `diagnostic-before-repair-7e07da91ba79.log`，
  新安装包回读为 `installed-repair-7e07da91ba79.apk`，旧失败日志/旧 APK 未覆盖。
- 准备时手机锁屏且屏幕休眠，尚未操作真实相机；新包下载、相册体验和高清均待用户解锁验收。

## 真机重新验收顺序

1. 优先下载 1 张，再下载多张，分别检查原图/压缩和系统相册中的实际文件；核对 batch/item 终态、
   传输 bytes、MediaStore commit/readback，不能只看“命令已接收”。
2. 冷启动重新连接后进入相册，确认 loading 不闪成“无照片”；滚动多屏、回滚，检查自动续载和重复读取。
3. 高清列表连续滚动，打开大图并滑页；更改排序/筛选再验证相邻预取；下载后确认仍保持对应模式。
4. 再测取消、Quick、断线重连、前后台；独立记录机型/固件、session/batch 和时间。

完整 JPEG framing、RAW preview variant/capability 以及最终帧耗时/内存预算仍按集成审计中的独立工作推进。
本次针对已证实的提交、所有权和投影缺陷；不得将代码修复、模拟测试或安装成功表述为全部真机问题已解决。

## 第二次验收反馈：重连、逐张状态、缓存、暂停

用户反馈：安装后需重配、下载状态不逐张更新、回滚重复加载、下载页缺少明确暂停/返回确认。

| 问题 | 本轮证据和处理 | 尚需真机证明 |
| --- | --- | --- |
| 重配后才可连接 | 覆盖安装后配对记录与 terminal 身份仍存在；remembered BLE 成功后实时 AP 读取始终未 ready。修正 GATT133/timeout 被误报 PAIRING_REJECTED，并增加脱敏关联日志；不重放未经证实的安全写入 | AP 未就绪根因尚未确认。须保留 bond/记录冷启动重连；不能宣称已解决。详见同目录 remembered-reconnect-evidence 文档 |
| 下载一张应更新一张 | 20:57 的 20 张 batch 已逐项传输成功，旧 UI 却只消费整批终态。DownloadRuntime 现从 journal 发布逐项进度，沿 Runtime/Client 到 VM；COMPLETED 且有 durable finalUri 才显示 DONE，另一项失败不覆盖已完成项 | 下载 3 张以上，第一张保存后、末张仍在下载时，下载页与相册状态必须已更新 |
| 滚回重复加载 | 同 session/catalog 的 handle4584 在 61 次其他读取后再次请求相机，吻合原 60 项耦合 LRU。编码和解码缓存独立，各限32MiB/1000项；DecodeRuntime 也按 allocationByteCount 限32MiB | 滚过60张再回滚；缓存预算内不再重复读取。超预算后允许从编码缓存重新解码，全部超预算才重新取相机 |
| 暂停/返回 | 参照 iOS 共用退出确认，但 Android 保留 journal 暂停语义。新增明确暂停按钮，系统/顶部返回统一确认；继续下载不退出，暂停等 admission 完成、任务取消及媒体访问释放后才返回；失败留页可重试 | 下载开始即返回、下载中返回、确认时刚好自然完成、取消确认、暂停后恢复再暂停 |

新增的行状态携带 sourceSession，提交、进度投影和相册显示均校验会话；历史去重及 Compose key
使用 session+generation+handle，避免新旧相机复用 handle 导致串行或重复 key。Client 在命令返回前
同步 reducer fence 后的 snapshot/progress，并保留 binder/generation 检查，防止 admission 与返回竞争。

缓存三层独立引用的保守上限约96MiB，通常共享引用更低；不含既有HD缓存及瞬时解码分配。
当前不会声称“滚动任何数量永远不重载”，也未取得本轮帧耗时/峰值内存真机数据。

回归证据：原61项缓存回归、逐项保存中断点回归、暂停返回策略、GATT分类四项及旧会话同handle
投影回归，均先在旧行为实际失败后验证修复。另有预算/URI/失败保留/确认幂等及历史键测试。
新增诊断与分类未改动官方握手写入顺序、bond或配对存储。

### 本轮候选验证与安装

- 最终门禁 `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug` exit0，46秒；
  127 suites /1046 tests /0failures /0errors /0skipped。lint0error、34warning、4information。
- 复审发现的旧会话行污染已补齐，新增回归先失败；选择性复查未再发现实质问题。
  首次全量运行仅旧源码邻接字符串断言因新增诊断失败，已改为资源注册先于握手的顺序断言；
  最终全量结果如上。测试、构建和静态检查不能替代相机验收。
- APK35,688,077bytes，SHA256 `bf84772d88ec3acf2047837b6c5b873ba2e830422ebcf7d38c36b69d46aa49de`。
- 21:38覆盖安装Xiaomi1272698e，`install -r` Success；回读设备base.apk核对相同SHA。
  配对prefs和terminal身份prefs安装前后SHA分别完全一致，未清数据、未解除bond、未重新配对。
- `MainActivity`冷启动Status ok，505ms；仍需解锁后真实相机验收，未宣称四项全部修复通过。
- 新日志分段为原capture目录的 `logcat-round2-2129.log` 和 `diagnostic-round2-live.log`，
  对应exec sessions38074/12185；使用 `ROUND2_bf84772d88ec_INSTALL_BEGIN` 与
  `ROUND2_bf84772d88ec_ACCEPTANCE_READY` 标记。旧collector仍在但原logcat停在21:00，
  本轮不依赖其继续采集；旧文件未覆盖。
- 安装前诊断快照 `diagnostic-before-round2-bf84772d88ec.log`，设备回读APK
  `installed-round2-bf84772d88ec.apk`；均保存在未跟踪的tmp验收目录。
- main保持`c42e8b0174bfb19ae0ea602f37eeb59def9c2b23`；候选仅留Android集成分支，不推送/合并main。

下一次验收先直接连接已有相机，不删除记录或进入新配对；若失败立即按本轮关联日志区分GATT和AP。
随后下载至少3张观察逐张DONE，滚动超过60张再回滚，下载中返回并分别验证继续下载、暂停返回。
