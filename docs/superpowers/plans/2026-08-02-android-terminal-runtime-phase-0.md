# Android Terminal Runtime Phase 0 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Establish the Android terminal-runtime engineering gate by adding the approved persistence/service/billing dependencies, eliminating every current Lint error, adding structured runtime log records, and providing a deterministic fake-transport script for the first vertical slice.

**Architecture:** Phase 0 does not install a second runtime or route production traffic through new Owners. It prepares build dependencies and reusable test/logging primitives while keeping current behavior intact; the complete Service/Runtime/Catalog/Gallery/Download cutover remains one later vertical slice on this isolated branch.

**Tech Stack:** Kotlin 2.0.21, Android Gradle Plugin 8.7.3, KSP, AndroidX Room, DataStore, Lifecycle Service, Google Play Billing, Jetpack Compose, coroutines, JUnit 4.

---

## File map

- `build.gradle.kts`: register the Kotlin-matched KSP plugin once for the build.
- `app/build.gradle.kts`: enable KSP and add Room, DataStore, Lifecycle Service, and Billing dependencies.
- `app/src/main/AndroidManifest.xml`: make the pre-Android-12 location permission pair explicit.
- `app/src/main/java/com/camtransfer/service/CameraBluetoothPermissionPolicy.kt`: centralize permission-gated, `SecurityException`-safe Bluetooth identity, bond-state, type, and bonded-device snapshots.
- `app/src/test/java/com/camtransfer/service/CameraBluetoothPermissionPolicyTest.kt`: characterize denied, granted, and revoked-during-read behavior.
- `app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionCoordinator.kt`: consume the centralized Bluetooth identity snapshot.
- `app/src/main/java/com/camtransfer/service/pairing/CameraPairingService.kt`: consume the centralized Bluetooth identity snapshot for diagnostic output.
- `app/src/main/java/com/camtransfer/service/WiredCameraService.kt`: register the private USB permission receiver through `ContextCompat` with `RECEIVER_NOT_EXPORTED`.
- `app/src/main/java/com/camtransfer/ui/GalleryGridItem.kt`: make the `produceState` value assignment explicit.
- `app/src/main/java/com/camtransfer/ui/GalleryImageDecode.kt`: include thumbnail byte content in decoded-cache identity.
- `app/src/main/java/com/camtransfer/ui/HighDefinitionPreviewScreen.kt`: make the `produceState` value assignment explicit.
- `app/src/main/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEvent.kt`: define deterministic structured runtime records, installation-scoped camera diagnostic IDs, and fixed-schema evidence.
- `app/src/test/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEventTest.kt`: prove stable fields, omission of absent identities, and redaction.
- `app/src/main/java/com/camtransfer/service/DiagnosticLog.kt`: add the runtime-event append entrypoint without changing existing callers.
- `app/src/test/java/com/camtransfer/testing/FakeTransportScript.kt`: reusable scripted fake with call order, concurrency, result, and failure control.
- `app/src/test/java/com/camtransfer/testing/FakeTransportScriptTest.kt`: prove deterministic order, failure propagation, and concurrency evidence.

### Task 1: Add terminal-runtime build dependencies

**Files:**
- Modify: `build.gradle.kts:1-5`
- Modify: `app/build.gradle.kts:1-62`

- [x] **Step 1: Record the current dependency/build baseline**

Run:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest assembleDebug
```

Expected: `BUILD SUCCESSFUL` with 471 tests and zero failures.

- [x] **Step 2: Register KSP in the root build**

Add the Kotlin-matched plugin:

```kotlin
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("com.google.devtools.ksp") version "2.0.21-1.0.28" apply false
}
```

- [x] **Step 3: Enable KSP and add approved dependencies**

Use these exact additions in `app/build.gradle.kts`:

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

dependencies {
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.datastore:datastore-preferences:1.2.1")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("com.android.billingclient:billing-ktx:8.0.0")
}
```

The explicit Fragment constraint prevents Billing 8.0.0's old transitive Fragment 1.1.0 from violating Activity Result requirements.

Keep the existing Compose, navigation, core, coroutine, ZXing, JUnit, and tooling dependencies unchanged.

- [x] **Step 4: Verify dependency resolution and compilation**

Run the baseline command from Step 1.

Expected: `BUILD SUCCESSFUL`; Room compiler resolution succeeds even though no database entity exists yet.

- [x] **Step 5: Commit the dependency gate**

```bash
git add build.gradle.kts app/build.gradle.kts
git commit -m "build(android): add terminal runtime dependencies"
```

### Task 2: Close Bluetooth, location, and USB permission Lint errors

**Files:**
- Modify: `app/src/main/AndroidManifest.xml:13-19`
- Modify: `app/src/main/java/com/camtransfer/service/CameraBluetoothPermissionPolicy.kt`
- Modify: `app/src/test/java/com/camtransfer/service/CameraBluetoothPermissionPolicyTest.kt`
- Modify: `app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionCoordinator.kt:410-422`
- Modify: `app/src/main/java/com/camtransfer/service/pairing/CameraPairingService.kt:35-47`
- Modify: `app/src/main/java/com/camtransfer/service/WiredCameraService.kt:110-138`

- [x] **Step 1: Write failing Bluetooth identity policy tests**

Add tests that call this wished-for API:

```kotlin
@Test
fun deniedBluetoothConnectPermissionDoesNotReadDeviceIdentity() {
    var readCount = 0

    val identity = CameraBluetoothPermissionPolicy.readableIdentity(
        sdkInt = Build.VERSION_CODES.S,
        hasBluetoothConnectPermission = false,
        readName = { readCount += 1; "X-T5" },
        readAddress = { readCount += 1; "AA:BB:CC:DD:EE:FF" },
    )

    assertEquals(CameraBluetoothDeviceIdentity(), identity)
    assertEquals(0, readCount)
}

@Test
fun revokedBluetoothPermissionDuringReadReturnsEmptyIdentity() {
    val identity = CameraBluetoothPermissionPolicy.readableIdentity(
        sdkInt = Build.VERSION_CODES.S,
        hasBluetoothConnectPermission = true,
        readName = { throw SecurityException("revoked") },
        readAddress = { "AA:BB:CC:DD:EE:FF" },
    )

    assertEquals(CameraBluetoothDeviceIdentity(), identity)
}

@Test
fun grantedBluetoothPermissionReadsNameAndAddress() {
    val identity = CameraBluetoothPermissionPolicy.readableIdentity(
        sdkInt = Build.VERSION_CODES.S,
        hasBluetoothConnectPermission = true,
        readName = { "X-T5" },
        readAddress = { "AA:BB:CC:DD:EE:FF" },
    )

    assertEquals(
        CameraBluetoothDeviceIdentity("X-T5", "AA:BB:CC:DD:EE:FF"),
        identity,
    )
}
```

- [x] **Step 2: Run the focused test and verify RED**

Run:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest --tests com.camtransfer.service.CameraBluetoothPermissionPolicyTest
```

Expected: compilation fails because `CameraBluetoothDeviceIdentity` and `readableIdentity` do not exist.

- [x] **Step 3: Implement the permission-safe identity policy**

Add:

```kotlin
data class CameraBluetoothDeviceIdentity(
    val name: String? = null,
    val address: String? = null,
)

fun readableIdentity(
    sdkInt: Int,
    hasBluetoothConnectPermission: Boolean,
    readName: () -> String?,
    readAddress: () -> String?,
): CameraBluetoothDeviceIdentity {
    if (!canReadSystemBonds(sdkInt, hasBluetoothConnectPermission)) {
        return CameraBluetoothDeviceIdentity()
    }
    return try {
        CameraBluetoothDeviceIdentity(
            name = readName(),
            address = readAddress(),
        )
    } catch (_: SecurityException) {
        CameraBluetoothDeviceIdentity()
    }
}
```

Add this context/device wrapper in the same object:

```kotlin
@SuppressLint("MissingPermission")
fun readableIdentity(
    context: Context,
    device: BluetoothDevice,
): CameraBluetoothDeviceIdentity = readableIdentity(
    sdkInt = Build.VERSION.SDK_INT,
    hasBluetoothConnectPermission = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.BLUETOOTH_CONNECT,
    ) == PackageManager.PERMISSION_GRANTED,
    readName = { device.name },
    readAddress = { device.address },
)
```

- [x] **Step 4: Replace direct Bluetooth reads**

In the reconnect matcher use:

```kotlin
val identity = CameraBluetoothPermissionPolicy.readableIdentity(context, result.device)
val name = identity.name ?: result.scanRecord?.deviceName.orEmpty()
val address = identity.address
return address != null && address == remembered.bluetoothAddress ||
    name.isNotBlank() && name == remembered.deviceName
```

In the pairing log use:

```kotlin
val identity = CameraBluetoothPermissionPolicy.readableIdentity(context, scanResult.device)
val displayName = identity.name
    ?: scanResult.scanRecord?.deviceName
    ?: identity.address
    ?: "unknown camera"
Log.d(TAG, "Found camera: $displayName")
```

- [x] **Step 5: Fix manifest and USB receiver declarations**

Add the matching pre-Android-12 coarse permission:

```xml
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="30"/>
```

Replace the SDK branch around `registerReceiver` with:

```kotlin
ContextCompat.registerReceiver(
    context,
    receiver,
    filter,
    ContextCompat.RECEIVER_NOT_EXPORTED,
)
```

- [x] **Step 6: Verify focused tests and Lint progress**

Run the focused unit test, then:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar lintDebug
```

Expected: the two `MissingPermission`, one `CoarseFineLocation`, and one `UnspecifiedRegisterReceiverFlag` errors disappear; only the two Compose errors may remain.

- [x] **Step 6a: Close permission-revocation review gap**

Expand the identity helper into one atomic `CameraBluetoothDeviceSnapshot` read containing name, address, bond state, and device type. `CameraBluetoothRead.Available(value)` distinguishes a legitimate empty bond list from `Unavailable(MissingPermission|PermissionRevoked)`. Catch only `SecurityException`; do not fold arbitrary programming/platform failures into empty business state. Route `CameraService`, `CameraPairingService`, and `CameraGalleryConnectionCoordinator` through the availability from the same read operation instead of caching a prior permission boolean.

Regression proof: the snapshot getter test covers mid-read revocation; bond-enumeration tests prove revocation is explicitly unavailable while a real empty enumeration stays `Available(emptyList())`.

- [x] **Step 7: Commit the platform permission fixes**

```bash
git add app/src/main/AndroidManifest.xml \
  app/src/main/java/com/camtransfer/service/CameraBluetoothPermissionPolicy.kt \
  app/src/test/java/com/camtransfer/service/CameraBluetoothPermissionPolicyTest.kt \
  app/src/main/java/com/camtransfer/service/connection/CameraGalleryConnectionCoordinator.kt \
  app/src/main/java/com/camtransfer/service/pairing/CameraPairingService.kt \
  app/src/main/java/com/camtransfer/service/WiredCameraService.kt
git commit -m "fix(android): harden device permission reads"
```

### Task 3: Close Compose state-production Lint errors

**Files:**
- Modify: `app/src/main/java/com/camtransfer/ui/GalleryGridItem.kt:125-148`
- Modify: `app/src/main/java/com/camtransfer/ui/HighDefinitionPreviewScreen.kt:470-492`

- [x] **Step 1: Preserve the current decode-policy unit baseline**

Run:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest --tests 'com.camtransfer.ui.*'
```

Expected: current UI policy tests pass. The RED evidence for this task is the existing `ProduceStateDoesNotAssignValue` Lint failure.

- [x] **Step 2: Move grid decoding to remembered state plus keyed effect**

Use state keyed by the cache identity and let `LaunchedEffect` own cancellation when the file or bytes change. The final cache identity includes byte count, a SHA-256 content digest, orientation, original image dimensions, and thumbnail dimensions. This prevents equal-sized replacement bytes, 32-bit hash collisions, and late rotation-metadata updates from replaying a stale decoded Bitmap. Compute the key once per `file.info + thumbnail` Compose identity:

```kotlin
val cacheKey = remember(file.info, thumb) {
    GalleryDecodedThumbnailCache.key(
        file = file,
        thumbnail = thumb,
        maxDecodedSide = GalleryThumbnailDecodePolicy.GRID_MAX_DECODED_SIDE,
    )
}
var bitmap by remember(cacheKey, decodedThumbnailCache) {
    mutableStateOf(decodedThumbnailCache.get(cacheKey))
}
LaunchedEffect(cacheKey, thumb, decodedThumbnailCache) {
    bitmap = decodedThumbnailCache.get(cacheKey)
    if (bitmap == null) {
        bitmap = withContext(Dispatchers.Default) {
            decodeThumbnailBitmapForDisplay(
                file = file,
                data = thumb,
                maxDecodedSide = GalleryThumbnailDecodePolicy.GRID_MAX_DECODED_SIDE,
            )?.also { decoded -> decodedThumbnailCache.put(cacheKey, decoded) }
        }
    }
}
```

Regression proof: content-change and Java-hash-collision tests require misses; `decodedThumbnailCacheMissesWhenRotationMetadataChanges` separately changes camera orientation, original dimensions, and thumbnail dimensions while retaining identical bytes.

- [x] **Step 3: Move HD decoding to remembered state plus keyed effect**

Use the same lifecycle shape for HD preview:

```kotlin
var displayBitmap by remember(file.info, previewImage) { mutableStateOf<Bitmap?>(null) }
LaunchedEffect(file.info, previewImage) {
    displayBitmap = withContext(Dispatchers.Default) {
        val decoded = decodeThumbnailBitmap(
            data = previewImage,
            maxDecodedSide = GalleryPreviewImagePolicy.FULL_IMAGE_MAX_DECODED_SIDE,
        ) ?: return@withContext null
        val rotationDegrees = GalleryPreviewRotationPolicy.autoRotationDegrees(
            file = file,
            decodedWidth = decoded.width,
            decodedHeight = decoded.height,
            imageData = previewImage,
        )
        rotateGalleryBitmapForDisplay(decoded, rotationDegrees)
    }
}
```

- [x] **Step 4: Verify all Lint errors are closed**

Run `lintDebug`.

Expected: exit code 0 and no Lint errors. Existing warnings are visible and are not hidden by a baseline.

- [x] **Step 5: Commit the Compose correction**

```bash
git add app/src/main/java/com/camtransfer/ui/GalleryGridItem.kt \
  app/src/main/java/com/camtransfer/ui/HighDefinitionPreviewScreen.kt
git commit -m "fix(android): make compose image state explicit"
```

### Task 4: Add structured Runtime log events

**Files:**
- Create: `app/src/main/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEvent.kt`
- Create: `app/src/test/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEventTest.kt`
- Modify: `app/src/main/java/com/camtransfer/service/DiagnosticLog.kt`

- [x] **Step 1: Write failing deterministic-rendering tests**

The final tests construct an installation-scoped diagnostic identity before creating the event:

```kotlin
val cameraDiagnosticID = CameraDiagnosticID.from(
    cameraID = "camera-secret",
    installationSalt = "installation-salt-secret-123456".toByteArray(),
)
val event = CameraRuntimeLogEvent(
    event = CameraRuntimeEventName.of("command.completed"),
    stage = CameraRuntimeStageName.of("download.write"),
    cameraDiagnosticID = cameraDiagnosticID,
    sessionID = CameraRuntimeCorrelationID.of("session-1"),
    generation = 7,
    commandID = CameraRuntimeCorrelationID.of("command-1"),
    batchID = CameraRuntimeCorrelationID.of("batch-1"),
    outcome = CameraRuntimeOutcome.of("SUCCESS"),
    evidence = CameraRuntimeLogEvidence(
        transport = "PTP",
        commandType = "DOWNLOAD_WRITE",
        errorType = "NONE",
        elapsedMs = 125,
        bytes = 1_024,
    ),
)
```

Assertions:

```kotlin
val rendered = event.render()
assertTrue(rendered.contains("event=command.completed"))
assertTrue(rendered.contains("stage=download.write"))
assertTrue(rendered.contains("generation=7"))
assertTrue(rendered.contains("commandID=command-1"))
assertFalse(rendered.contains("camera-secret"))
assertFalse(rendered.contains("installation-salt-secret-123456"))
assertTrue(rendered.contains("cameraDiagnosticID="))
assertTrue(rendered.contains("commandType=DOWNLOAD_WRITE"))
```

Also prove the same camera plus the same salt is stable, while a different installation salt produces a different diagnostic ID.

Add this second test proving null identity fields are omitted instead of rendered as `null`:

```kotlin
@Test
fun omitsAbsentOptionalIdentityFields() {
    val rendered = CameraRuntimeLogEvent(
        event = CameraRuntimeEventName.of("runtime.created"),
        stage = CameraRuntimeStageName.of("service.onCreate"),
        outcome = CameraRuntimeOutcome.of("SUCCESS"),
    ).render()

    assertFalse(rendered.contains("cameraDiagnosticID="))
    assertFalse(rendered.contains("sessionID="))
    assertFalse(rendered.contains("commandID="))
    assertFalse(rendered.contains("batchID="))
    assertFalse(rendered.contains("null"))
}
```

- [x] **Step 2: Run the focused test and verify RED**

Run:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest --tests com.camtransfer.runtime.telemetry.CameraRuntimeLogEventTest
```

Expected: the original RED failed because `CameraRuntimeLogEvent` did not exist. The privacy Review RED later failed because `CameraDiagnosticID` and the `cameraDiagnosticID` event field did not exist.

- [x] **Step 3: Implement the minimal event renderer**

Create an immutable event with these final privacy boundaries:

- `CameraRuntimeLogEvent` accepts only `CameraDiagnosticID`, never a raw camera ID.
- `CameraDiagnosticID.from(...)` uses HMAC-SHA256 with a caller-supplied per-install salt of at least 16 bytes and emits a 128-bit hexadecimal diagnostic ID. The same camera is correlatable only inside one installation salt.
- Event name, stage name, outcome, and session/command/batch IDs are validated value types; whitespace, separators, newlines, and log-injection text are rejected at construction.
- Remove the free-text `detail` field. Runtime evidence is a fixed `CameraRuntimeLogEvidence` schema containing only diagnostic codes and non-negative numeric measurements.
- Diagnostic string codes must match `[A-Z][A-Z0-9_]{0,63}`.
- The final render still passes through `DiagnosticLogRedactor`, whose secret patterns include arbitrary `*Token` field names, Cookie/Set-Cookie, CSRF, Authorization, customer notes, and proofing `/s/<token>` URL paths.

Final API shape:

```kotlin
data class CameraRuntimeLogEvent(
    val event: CameraRuntimeEventName,
    val stage: CameraRuntimeStageName,
    val cameraDiagnosticID: CameraDiagnosticID? = null,
    val sessionID: CameraRuntimeCorrelationID? = null,
    val generation: Long? = null,
    val commandID: CameraRuntimeCorrelationID? = null,
    val batchID: CameraRuntimeCorrelationID? = null,
    val outcome: CameraRuntimeOutcome? = null,
    val evidence: CameraRuntimeLogEvidence = CameraRuntimeLogEvidence(),
)
```

- [x] **Step 4: Add the DiagnosticLog entrypoint**

Add:

```kotlin
fun appendRuntime(context: Context, event: CameraRuntimeLogEvent, throwable: Throwable? = null) {
    append(context, "CameraRuntime", event.render(), throwable)
}
```

Existing `append` callers remain unchanged.

- [x] **Step 5: Verify focused and existing diagnostic tests**

Run:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest --tests com.camtransfer.runtime.telemetry.CameraRuntimeLogEventTest \
--tests com.camtransfer.service.DiagnosticLogTest
```

Expected: all focused tests pass.

- [x] **Step 6: Commit structured telemetry**

```bash
git add app/src/main/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEvent.kt \
  app/src/test/java/com/camtransfer/runtime/telemetry/CameraRuntimeLogEventTest.kt \
  app/src/main/java/com/camtransfer/service/DiagnosticLog.kt
git commit -m "feat(android): add structured runtime telemetry"
```

### Task 5: Add the deterministic Fake Transport script

**Files:**
- Create: `app/src/test/java/com/camtransfer/testing/FakeTransportScript.kt`
- Create: `app/src/test/java/com/camtransfer/testing/FakeTransportScriptTest.kt`

- [x] **Step 1: Write failing fake-script tests**

Cover these behaviors:

```kotlin
@Test
fun executesScriptedCallsInOrder() = runBlocking {
    val script = FakeTransportScript()
        .enqueue("catalog", listOf(1, 2))
        .enqueue("thumbnail:1", byteArrayOf(1))

    assertEquals(listOf(1, 2), script.execute<List<Int>>("catalog"))
    assertArrayEquals(byteArrayOf(1), script.execute<ByteArray>("thumbnail:1"))
    assertEquals(listOf("catalog", "thumbnail:1"), script.calls)
    script.assertExhausted()
}

@Test
fun propagatesScriptedFailure() = runBlocking {
    val failure = IOException("socket closed")
    val script = FakeTransportScript().enqueueFailure("preview:7", failure)

    try {
        script.execute<ByteArray>("preview:7")
        fail("Expected scripted transport failure")
    } catch (actual: IOException) {
        assertSame(failure, actual)
    }
    script.assertExhausted()
}

@Test
fun recordsMaximumPhysicalConcurrency() = runBlocking {
    val script = FakeTransportScript().enqueueSuspending("download:1")
    val first = async { script.execute<Unit>("download:1") }
    script.awaitCallStarted("download:1")
    assertEquals(1, script.maxConcurrentCalls)
    script.resume("download:1", Unit)
    first.await()
    script.assertExhausted()
}
```

- [x] **Step 2: Run the focused test and verify RED**

Expected: compilation fails because `FakeTransportScript` does not exist.

- [x] **Step 3: Implement only the scripted behaviors used by the tests**

Implement this test-only fake:

```kotlin
package com.camtransfer.testing

import kotlinx.coroutines.CompletableDeferred
import java.util.ArrayDeque

class FakeTransportScript {
    private sealed interface Outcome {
        data class Value(val value: Any?) : Outcome
        data class Failure(val error: Throwable) : Outcome
        data class Suspended(
            val started: CompletableDeferred<Unit> = CompletableDeferred(),
            val result: CompletableDeferred<Any?> = CompletableDeferred(),
        ) : Outcome
    }

    private data class Step(val operation: String, val outcome: Outcome)

    private val lock = Any()
    private val steps = ArrayDeque<Step>()
    private val suspendedByOperation = mutableMapOf<String, ArrayDeque<Outcome.Suspended>>()
    private val mutableCalls = mutableListOf<String>()
    private var activeCalls = 0
    private var mutableMaxConcurrentCalls = 0

    val calls: List<String>
        get() = synchronized(lock) { mutableCalls.toList() }

    val maxConcurrentCalls: Int
        get() = synchronized(lock) { mutableMaxConcurrentCalls }

    fun enqueue(operation: String, value: Any?): FakeTransportScript = apply {
        synchronized(lock) {
            steps.addLast(Step(operation, Outcome.Value(value)))
        }
    }

    fun enqueueFailure(operation: String, error: Throwable): FakeTransportScript = apply {
        synchronized(lock) {
            steps.addLast(Step(operation, Outcome.Failure(error)))
        }
    }

    fun enqueueSuspending(operation: String): FakeTransportScript = apply {
        synchronized(lock) {
            val outcome = Outcome.Suspended()
            suspendedByOperation.getOrPut(operation) { ArrayDeque() }.addLast(outcome)
            steps.addLast(Step(operation, outcome))
        }
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> execute(operation: String): T {
        val step = synchronized(lock) {
            val next = steps.peekFirst()
                ?: throw AssertionError("Unexpected transport call actual=$operation expected=<none>")
            if (next.operation != operation) {
                throw AssertionError(
                    "Unexpected transport call actual=$operation expected=${next.operation}"
                )
            }
            steps.removeFirst()
            mutableCalls += operation
            activeCalls += 1
            mutableMaxConcurrentCalls = maxOf(mutableMaxConcurrentCalls, activeCalls)
            next
        }

        return try {
            when (val outcome = step.outcome) {
                is Outcome.Value -> outcome.value as T
                is Outcome.Failure -> throw outcome.error
                is Outcome.Suspended -> {
                    outcome.started.complete(Unit)
                    outcome.result.await() as T
                }
            }
        } finally {
            synchronized(lock) {
                activeCalls -= 1
                val suspended = step.outcome as? Outcome.Suspended
                if (suspended != null) {
                    val operationQueue = suspendedByOperation[operation]
                    operationQueue?.remove(suspended)
                    if (operationQueue?.isEmpty() == true) {
                        suspendedByOperation.remove(operation)
                    }
                }
            }
        }
    }

    suspend fun awaitCallStarted(operation: String) {
        val outcome = synchronized(lock) {
            suspendedByOperation[operation]?.peekFirst()
                ?: throw AssertionError("No suspended transport step for $operation")
        }
        outcome.started.await()
    }

    fun resume(operation: String, value: Any?) {
        val outcome = synchronized(lock) {
            val operationQueue = suspendedByOperation[operation]
                ?: throw AssertionError("No suspended transport step for $operation")
            val started = operationQueue.firstOrNull { it.started.isCompleted }
                ?: throw AssertionError("No started suspended transport step for $operation")
            operationQueue.remove(started)
            if (operationQueue.isEmpty()) suspendedByOperation.remove(operation)
            started
        }
        outcome.result.complete(value)
    }

    fun assertExhausted() {
        val (remaining, active, suspended) = synchronized(lock) {
            Triple(
                steps.map { it.operation },
                activeCalls,
                suspendedByOperation.flatMap { (operation, queue) ->
                    List(queue.size) { operation }
                }.sorted(),
            )
        }
        if (remaining.isNotEmpty() || active != 0 || suspended.isNotEmpty()) {
            throw AssertionError(
                "Transport script not exhausted remaining=$remaining active=$active suspended=$suspended"
            )
        }
    }
}
```

Review regression coverage additionally proves that an out-of-order call does not consume the expected step, a suspended call prevents exhaustion while active, cancellation removes it from both active and resumable state, a cancelled call cannot be resumed later, and repeated suspending steps with the same operation retain independent step state.

- [x] **Step 4: Run the focused test and verify GREEN**

Run:

```bash
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest --tests com.camtransfer.testing.FakeTransportScriptTest
```

Expected: all fake-script tests pass.

- [x] **Step 5: Commit the test framework**

```bash
git add app/src/test/java/com/camtransfer/testing/FakeTransportScript.kt \
  app/src/test/java/com/camtransfer/testing/FakeTransportScriptTest.kt
git commit -m "test(android): add fake transport script"
```

### Task 6: Verify and close Phase 0

**Files:**
- Modify: `docs/superpowers/plans/2026-08-02-android-terminal-runtime-phase-0.md` (checkbox status only)

- [x] **Step 1: Run repository gates**

```bash
git diff --check
ANDROID_HOME=/Users/g01d-01-1224/Library/Android/sdk \
ANDROID_SDK_ROOT=/Users/g01d-01-1224/Library/Android/sdk \
java -jar /Users/g01d-01-1224/Documents/camtransfer/gradle/wrapper/gradle-wrapper.jar \
testDebugUnitTest assembleDebug lintDebug
```

Expected: all commands exit 0; the XML test report has zero failures and errors; `lintDebug` has zero errors without a baseline.

Fresh final-diff evidence on 2026-08-02: 492 tests, 0 failures, 0 errors, 0 skipped; `assembleDebug` succeeded; Lint reported 0 errors and 30 warnings.

- [x] **Step 2: Review scope and architecture boundaries**

Verify:

```bash
git status --short
git diff --stat HEAD~5..HEAD
rg -n "ConnectionViewModel|BrowseViewModel|TransferViewModel|TransferService" \
  app/src/main/java/com/camtransfer/runtime app/src/main/java/com/camtransfer/media 2>/dev/null || true
```

Expected: Phase 0 has not introduced a new production Owner or a compatibility bridge to old ViewModels/`TransferService`.

Fresh final-diff check found no references to those legacy owners under the new runtime/media boundary.

- [x] **Step 3: Request code review and fix any Critical/Important finding**

Review focus: permission revocation safety, dependency compatibility, privacy redaction, fake determinism, and absence of a second production runtime path.

Findings already addressed before the fresh rerun:

- removed free-text Runtime evidence and expanded secret redaction;
- replaced global camera hashing with an installation-salted `CameraDiagnosticID` boundary;
- made Fake Transport order mismatch non-consuming and cancellation/exhaustion state exact;
- made repeated same-operation suspended transport steps independent;
- represented Bluetooth reads as explicit Available/Unavailable outcomes and propagated same-read availability;
- constrained all Runtime string fields with validated value types and covered token URLs/log injection;
- made decoded-thumbnail cache identity sensitive to content, orientation, and image/thumbnail dimensions.

Independent final re-review result: 0 Critical / 0 Important. It confirmed the BLE availability boundary, installation-scoped camera identity, validated Runtime fields/redaction, Fake Transport repeated-operation lifecycle, complete thumbnail cache identity, and absence of a second production Runtime/Owner.

- [x] **Step 4: Commit the checked plan state**

```bash
git add docs/superpowers/plans/2026-08-02-android-terminal-runtime-phase-0.md
git commit -m "docs(android): record terminal runtime phase zero"
```

Phase 1 must not begin until this gate is green. Phase 1 then receives its own plan covering the single Service/Runtime/Mutation/Scheduler/Catalog/Gallery/Download/Room/Recovery cutover; it may use internal branch checkpoints but cannot be released or merged as a dual-Owner bridge.
