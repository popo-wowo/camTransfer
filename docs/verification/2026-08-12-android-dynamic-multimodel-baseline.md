# Android Dynamic Multimodel Baseline

日期：2026-08-12

## Git

- Branch: codex/android-dynamic-multimodel-terminal
- Merge commit: 5ea101c317eee7de67bf1a938c2042770322cacd
- Android parent: 8b68e315659e696fe501370c645d115e1391fe28
- Main parent: 0dcec69011db28b3e762df70ae3ae4dd5560135f
- origin/main is an ancestor of the current HEAD.
- Current relation: origin/main...HEAD = 0 26.
- git diff --check: passed.

## Main merge

The merge used git merge --no-ff origin/main. The Android manifest retained:

- .runtime.service.CameraRuntimeService
- android:icon="@mipmap/ic_launcher"
- android:roundIcon="@mipmap/ic_launcher_round"

No iOS dirty worktree or old Android WIP was modified.

## Old Android WIP protection

Worktree: /Users/g01d-01-1224/Documents/camtransfer-android-thumbnail-visible-order-latest

- HEAD: 7952451c2b98e35bb7ab2f7a04d08df50a21de9a
- tracked diff SHA-256: 4ed648aa1b2fbe34693281e7c03ac99efd33ff924b15437b445c148b1199153e
- CameraMediaFilterEngine.kt: 6956d76e60281793eabf8dd3223d309447262a7638c8f93483fb46990f6a69a2
- QuickDownloadUseCase.kt: 5add15dc99d88d09d00d0a0d80d6d2e885577f7b7941b276540017ddeb116fd1
- QuickDownloadUseCaseTest.kt: 03dbfc988f7bdb9cfced04ebfd0c204e7448103b9a06c9d1c1a50134c46d687e

The old worktree status and all hashes were unchanged after the merge.

## Toolchain

- Android Studio JBR: Java 21.0.8
- Gradle: 8.9
- Repository wrapper JAR is absent; commands used the cached Gradle 8.9 binary:
  /Users/g01d-01-1224/.gradle/wrapper/dists/gradle-8.9-bin/78qddjpeqn5v6yec3xb8kv9ca/gradle-8.9/bin/gradle
- No Android device was listed by adb devices -l.

## Automated gates

Commands ran separately with JAVA_HOME=/Applications/Android Studio.app/Contents/jbr/Contents/Home:

  :app:testDebugUnitTest   BUILD SUCCESSFUL
  :app:assembleDebug      BUILD SUCCESSFUL
  :app:lintDebug          BUILD SUCCESSFUL
  git diff --check         passed

JUnit XML summary:

  xml_files=86
  tests=534 failures=0 errors=0 skipped=0

Lint XML summary:

  issues=54
  Information=4
  Warning=50
  Error=0

Warnings and informational findings remain; lint has no errors and no baseline suppression was added.

## APK

- Absolute path: /Users/g01d-01-1224/.codex/worktrees/f6df/camtransfer/app/build/outputs/apk/debug/app-debug.apk
- versionCode: 8
- versionName: 0.6
- SHA-256: 96badafc7060f555a412932d80789b0c85315678fa2532bf3a86b976c42c0701
- Size: 33,494,307 bytes

## Device boundary

adb devices -l returned no attached device. Therefore installation, cold launch, Android Runtime Service lifecycle, and real-camera connection are not verified by this baseline. XApp/iOS evidence is design input only and is not Android camera proof.
