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
