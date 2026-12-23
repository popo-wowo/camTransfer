# Android 统一候选分支验证记录

日期：2026-10-26。分支：`codex/android-final-integration`。

**真机验收失败（16:54，APK 67ecba3f97c1）：禁止作为稳定版本或合入 main。**
用户报告相册闪空、缩略图停载/卡顿、全部下载失败、高清切换异常。
下面的 1008 tests 仅为该候选的历史自动化记录，未覆盖这些实际缺陷。
失败日志已独立保存，后续修复及重新验证见 `2026-10-26-android-media-acceptance-repair.md`。

17:58 已安装修复候选 APK `7e07da91ba79`，设备回读 SHA 一致；最终自动化 1026 tests 全通过、
assemble/lint 成功。真实相机尚未重新验收，旧包失败结论不撤销，main 合入门禁仍未通过。

工作树：`/Users/g01d-01-1224/.codex/worktrees/android-final-integration/camtransfer`。

## 源码与合入关系

- Android 起点：`49977dea7af37431594c9b1fe741a030fe02a00f`。
- 刷新后的 main：`c42e8b0174bfb19ae0ea602f37eeb59def9c2b23`。
- merge commit：`14a122cf`，父提交依次为 `49977dea`、`c42e8b01`。
- 本轮生产代码提交：`074eb81ddf9874a71e0c4093e3101158110b6cb9`。
- 已验证 `app` Git tree：`e870da3a27e7a9fc975b7c9e7deb0539c83c0006`。后续审计文档提交不改变此 tree。
- 新分支包含上述 main 与 Android 起点；旧 main 和各来源分支均未移动。

## 本轮新执行的检查

| 检查 | 结果 |
| --- | --- |
| merge 后基线全量测试 | 984 tests，0 failures，0 errors，0 skipped |
| Wi-Fi/ACK 修复前行为回归 | 21 tests，9 failures；确证失败断言后再迁移修复 |
| MediaStore 修复前回归（同时包含连接测试） | 72 tests，4 failures，均为新增 readback 场景 |
| 最终完整 `:app:testDebugUnitTest` | 122 XML suites，1008 tests，0 failures，0 errors，0 skipped |
| `:app:assembleDebug` | exit 0，BUILD SUCCESSFUL |
| `:app:lintDebug` | exit 0，0 Error/Fatal；34 Warning，4 Information |
| `git diff --check` / staged diff check | 通过 |
| 来源 WIP hash 再验证 | f6df、8502、旧 terminal、当前 iOS 工作树均未变化 |
| 安装/启动 | 已安装 Xiaomi 1272698e，原数据保留，启动成功 |
| 用户真实相机验收 | 失败：Gallery/HD/下载存在阻断缺陷；未获得通过 |

相关最终 suite：`WifiConnectorLifecycleTest` 10，`WifiNetworkCallbackStateTest` 9，`CameraVendorWifiJoinPolicyTest` 13，`CameraCurrentWifiMatchPolicyTest` 4，`CameraVendorBlePairingPolicyTest` 9，`MediaStoreDownloadSinkTest` 16，均 0 failures/errors。API 29/31 的 Robolectric 场景属于模拟平台行为证据。

## 工具链与命令

现有 Gradle wrapper JAR 不可正常以 `./gradlew` 启动，使用已缓存的同版本 Gradle，没有修改 wrapper 或借用历史 APK。

```sh
export JAVA_HOME='/Applications/Android Studio.app/Contents/jbr/Contents/Home'
export ANDROID_HOME='/Users/g01d-01-1224/Library/Android/sdk'
GRADLE_ANDROID='/Users/g01d-01-1224/.gradle/wrapper/dists/gradle-8.9-bin/78qddjpeqn5v6yec3xb8kv9ca/gradle-8.9/bin/gradle'
"$GRADLE_ANDROID" :app:testDebugUnitTest --offline --no-daemon --no-parallel --console=plain
"$GRADLE_ANDROID" :app:assembleDebug --offline --no-daemon --no-parallel --console=plain
"$GRADLE_ANDROID" :app:lintDebug --offline --no-daemon --no-parallel --console=plain
git diff --check
```

全量测试 XML 位于 `app/build/test-results/testDebugUnitTest/TEST-*.xml`；lint 位于 `app/build/reports/lint-results-debug.xml`。测试数按 XML 汇总，不根据 Gradle 的成功行推算。编译有现有 deprecated API / coroutine opt-in warnings；未新增 lint suppression。

## 本轮 APK

- 路径：`/Users/g01d-01-1224/.codex/worktrees/android-final-integration/camtransfer/app/build/outputs/apk/debug/app-debug.apk`
- SHA-256：`67ecba3f97c199b2bcc77f55c19bbc0a04035f3e31264800ce5216bcd8e77117`
- 大小：34,896,154 bytes。
- `aapt dump badging`：package `com.camtransfer`，versionName `0.6`，versionCode `8`，minSdk 29，targetSdk 35。
- 与旧 f6df APK `8485d042e2aa…`、8502 APK `c6b56bd16cc3…` 均不同。
- 代码已有基于构建时刻生成的 trial timestamp，因此相同源码重建不承诺逐字节相同 APK；验证安装对象时使用本次 SHA。

## 审查边界

本轮保留唯一 Runtime、typed transport-session binding、Room v4 全迁移链、durable staging 和统一下载路径；未导入旧 UI-owned GallerySession、implicit discard、无条件 DAO 删除、补 EOI 或首个 EOI 截断逻辑。

已验证请求退役后的迟到回调不重新绑定/干扰新请求，current loss 携带准确 session 身份且重复 loss 不重复发事件，无关 Network loss 不使当前请求失败。MediaStore 延迟重读有界且不绕过 pending/size/name/MIME 判定。

仍需真实 OEM/相机证据：首次配对、remembered reconnect、复用已连接 Wi-Fi 的平台回调、断网/取消、后台重建、缩略图流畅度和重复读取、HD、Manual/Quick、MediaStore 保存。旧 baseline 对“已连接 Wi-Fi 复用”的 transport loss 监听覆盖不能从请求网络测试外推，纳入设备矩阵。

本记录证明候选代码的自动化门禁，不证明所有 WIP 已迁移、全部机型兼容或媒体性能已达终态。分支选择、逐项去留及剩余工作见 [集成审计](2026-10-26-android-final-integration-audit.md)。
