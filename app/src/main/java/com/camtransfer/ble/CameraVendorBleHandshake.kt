package com.camtransfer.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.camtransfer.service.CameraBluetoothPermissionPolicy
import com.camtransfer.service.DiagnosticLog
import com.camtransfer.runtime.connection.CameraPairingAuthorizationFact
import com.camtransfer.wifi.CameraVendorWifiNetworkConfiguration
import com.camtransfer.wifi.CameraVendorWifiNetworkConfigurationPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "CameraVendorBleHandshake"

@SuppressLint("MissingPermission")
class CameraVendorBleHandshake(private val context: Context) {

    @Volatile private var gatt: BluetoothGatt? = null
    private var connected = CompletableDeferred<Unit>()
    private var servicesDiscovered = CompletableDeferred<List<BluetoothGattService>>()
    private val gattOperationMutex = Mutex()
    private var gattOperationToken = 0L
    @Volatile private var pendingWriteOperation: PendingCharacteristicWrite? = null
    @Volatile private var pendingReadOperation: PendingCharacteristicRead? = null
    @Volatile private var pendingDescriptorWriteOperation: PendingDescriptorWrite? = null
    private val observedCharacteristicValues = ConcurrentHashMap<UUID, ByteArray>()
    private var connectedDevice: BluetoothDevice? = null
    private var hasWrittenPairingIdentifier = false
    private var hasPendingHandshakeSummary = false
    private var secureIdentificationNumberAlreadyPaired = false
    private var cameraDeviceName: String? = null
    private var cameraSerialNumber: String? = null
    private var cameraModelName: String? = null
    private var cameraFirmwareVersion: String? = null
    private var protocolProbeValues: Map<UUID, ByteArray> = emptyMap()
    private var advertisedServices: Set<UUID> = emptySet()
    private var preferredWifiNetwork: CameraVendorWifiNetworkConfiguration? = null
    @Volatile
    private var connectionDiagnosticContext = "connectionSessionID=none connectionGeneration=0"

    internal fun recordRememberedConnectionAttempt(
        sessionID: UUID,
        generation: Long,
        authorization: CameraPairingAuthorizationFact?,
        reuseHandshake: Boolean,
    ) {
        connectionDiagnosticContext = CameraVendorBleConnectionDiagnostics.correlation(sessionID, generation)
        DiagnosticLog.append(
            context, TAG,
            CameraVendorBleConnectionDiagnostics.rememberedAttempt(sessionID, generation, authorization, reuseHandshake),
        )
    }

    var wifiSSID: String? = null
        private set
    var wifiPassphrase: String? = null
        private set

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "GATT state=$newState status=$status")
            DiagnosticLog.append(
                context, TAG,
                "GATT connection callback $connectionDiagnosticContext status=$status " +
                    "newState=$newState currentGatt=${gatt === g}",
            )
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (g !== gatt) {
                        Log.d(TAG, "Ignoring stale GATT connected callback")
                        return
                    }
                    if (!connected.isCompleted) connected.complete(Unit)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (g !== gatt) {
                        Log.d(TAG, "Ignoring stale GATT disconnected callback")
                        return
                    }
                    if (CameraVendorBleConnectionLifecyclePolicy.shouldClearLiveConnection(
                            callbackBelongsToCurrentGatt = gatt === g,
                            newState = newState,
                        )
                    ) {
                        gatt = null
                        connectedDevice = null
                    }
                    if (!connected.isCompleted)
                        connected.completeExceptionally(Exception("GATT连接失败 status=$status"))
                    if (!servicesDiscovered.isCompleted)
                        servicesDiscovered.completeExceptionally(Exception("蓝牙断开"))
                    failPendingOperations(Exception("蓝牙断开"))
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.d(TAG, "Services: ${g.services.size} status=$status")
            if (g !== gatt) {
                Log.d(TAG, "Ignoring stale services callback")
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) servicesDiscovered.complete(g.services)
            else servicesDiscovered.completeExceptionally(Exception("Discovery failed: $status"))
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int
        ) {
            Log.d(TAG, "Write ${c.uuid.short()}: status=$status")
            val pending = pendingWriteOperation
            if (!CameraVendorBleCallbackPolicy.matchesCharacteristic(
                    g, gatt, c.uuid, pending?.gatt, pending?.characteristicUuid
                    , pending?.token
                )
            ) {
                Log.d(TAG, "Ignoring stale/unexpected write callback ${c.uuid.short()}")
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) pending!!.result.complete(true)
            else pending!!.result.completeExceptionally(Exception("Write failed: $status"))
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic,
            value: ByteArray, status: Int
        ) {
            Log.d(TAG, "Read ${c.uuid.short()}: status=$status len=${value.size}")
            val pending = pendingReadOperation
            if (!CameraVendorBleCallbackPolicy.matchesCharacteristic(
                    g, gatt, c.uuid, pending?.gatt, pending?.characteristicUuid
                    , pending?.token
                )
            ) {
                Log.d(TAG, "Ignoring stale/unexpected read callback ${c.uuid.short()}")
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) pending!!.result.complete(value.copyOf())
            else pending!!.result.completeExceptionally(Exception("Read failed: $status"))
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int
        ) {
            val value = c.value ?: ByteArray(0)
            Log.d(TAG, "Read ${c.uuid.short()}: status=$status len=${value.size}")
            val pending = pendingReadOperation
            if (!CameraVendorBleCallbackPolicy.matchesCharacteristic(
                    g, gatt, c.uuid, pending?.gatt, pending?.characteristicUuid
                    , pending?.token
                )
            ) {
                Log.d(TAG, "Ignoring stale/unexpected read callback ${c.uuid.short()}")
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) pending!!.result.complete(value.copyOf())
            else pending!!.result.completeExceptionally(Exception("Read failed: $status"))
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            Log.d(TAG, "Descriptor write ${descriptor.characteristic.uuid.short()}: status=$status")
            val pending = pendingDescriptorWriteOperation
            if (!CameraVendorBleCallbackPolicy.matchesDescriptor(
                    g, gatt, descriptor, pending?.gatt, pending?.descriptor,
                    pending?.characteristicUuid, pending?.token,
                )
            ) {
                Log.d(TAG, "Ignoring stale/unexpected descriptor callback")
                return
            }
            if (status == BluetoothGatt.GATT_SUCCESS) pending!!.result.complete(true)
            else pending!!.result.completeExceptionally(Exception("Descriptor write failed: $status"))
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (g !== gatt) return
            observedCharacteristicValues[c.uuid] = value.copyOf()
            Log.d(TAG, "Notify ${c.uuid.short()}: len=${value.size}")
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val value = c.value ?: ByteArray(0)
            if (g !== gatt) return
            observedCharacteristicValues[c.uuid] = value.copyOf()
            Log.d(TAG, "Notify ${c.uuid.short()}: len=${value.size}")
        }
    }

    suspend fun performHandshake(
        scanResult: ScanResult,
        activateTransfer: Boolean = false,
        mode: CameraVendorBleHandshakeMode = CameraVendorBleHandshakeMode.Pairing,
    ): CameraVendorBleProfileType {
        advertisedServices = scanResult.scanRecord?.serviceUuids.orEmpty().mapTo(linkedSetOf()) { it.uuid }
        val scannedDevice = scanResult.device
        val advertisement = requireNotNull(CameraVendorBleScanner.advertisement(scanResult)) {
            "Unrecognized BLE advertisement"
        }
        return performHandshakeWithDevice(
            device = scannedDevice,
            advertisedName = scanResult.scanRecord?.deviceName ?: scannedDevice.name.orEmpty(),
            token = (advertisement as? CameraVendorAdvertisement.Ordinary)?.pairingKey,
            activateTransfer = activateTransfer,
            mode = mode,
        )
    }

    suspend fun performHandshake(
        device: BluetoothDevice,
        activateTransfer: Boolean = false,
        autoConnect: Boolean = false,
        mode: CameraVendorBleHandshakeMode = CameraVendorBleHandshakeMode.Pairing,
    ): CameraVendorBleProfileType {
        advertisedServices = emptySet()
        return performHandshakeWithDevice(
            device = device,
            advertisedName = device.name ?: "",
            token = null,
            activateTransfer = activateTransfer,
            autoConnect = autoConnect,
            mode = mode,
        )
    }

    private suspend fun performHandshakeWithDevice(
        device: BluetoothDevice,
        advertisedName: String,
        token: ByteArray?,
        activateTransfer: Boolean,
        autoConnect: Boolean = false,
        mode: CameraVendorBleHandshakeMode,
    ): CameraVendorBleProfileType {
        connectedDevice = device
        hasWrittenPairingIdentifier = false
        hasPendingHandshakeSummary = false
        secureIdentificationNumberAlreadyPaired = false
        cameraModelName = null
        cameraFirmwareVersion = null
        protocolProbeValues = emptyMap()

        connectGatt(device, autoConnect)
        val services = discoverServices()
        val coordinator = CameraVendorBleHandshakeCoordinator()

        for (svc in services) {
            coordinator.registerServiceForCharacteristicDiscovery(svc.uuid.toString())
            val chars = svc.characteristics.map { it.uuid.short() }
            if (chars.isNotEmpty()) Log.d(TAG, "  ${svc.uuid.short()}: $chars")
            coordinator.completeCharacteristicDiscovery(svc.uuid.toString())
        }
        readHandshakeMetadata(services, coordinator)
        protocolProbeValues = readProtocolProbes(services)
        subscribeToNotifiableCharacteristics(services, coordinator)

        val serviceUuids = services.map { it.uuid }.toSet()
        val hasModernPair = CameraVendorBleProfile.MODERN_PAIR_SERVICE in serviceUuids
        val hasLegacyPair = CameraVendorBleProfile.LEGACY_PAIR_SERVICE in serviceUuids
        Log.d(TAG, "modern=$hasModernPair legacy=$hasLegacyPair token=${token != null}")

        // The protocol flag is authoritative when the camera exposes a readable
        // probe. Some confirmed cameras expose 85b9163e as write-only, so there
        // is no readable flag even though the GATT service is fully discoverable.
        // In that case use the mutually exclusive discovered pairing service as
        // the transport fact and keep the probe observation unknown. Do not
        // fabricate a flag value or force the handshake to fail.
        val pairService = when (pairingProtocolSelectionForServices(services)) {
            CameraVendorBleProtocolSelection.MODERN -> CameraVendorBleProfile.MODERN_PAIR_SERVICE
            CameraVendorBleProtocolSelection.LEGACY -> CameraVendorBleProfile.LEGACY_PAIR_SERVICE
            CameraVendorBleProtocolSelection.UNKNOWN -> throw Exception("无法根据协议标志选择配对服务")
        }.takeIf { it in serviceUuids } ?: throw Exception("协议标志对应的配对服务不存在")

        val pairCharacteristics = services.find { it.uuid == pairService }
            ?.characteristics.orEmpty()
        val pairChars = pairCharacteristics.map { it.uuid }
        val hasSecureStatus = CameraVendorBleProfile.SECURE_STATUS_CHAR in pairChars
        val hasPairToken = CameraVendorBleProfile.PAIR_TOKEN_CHAR in pairChars
        val hasIdentifier = CameraVendorBleProfile.IDENTIFIER_CHAR in pairChars
        val writablePairingCandidates = pairCharacteristics
            .filter { it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 }
            .map { it.uuid }
        Log.d(
            TAG,
            "Pairing register candidates=${writablePairingCandidates.joinToString { it.short() }} " +
                "knownToken=$hasPairToken identifier=$hasIdentifier",
        )
        if (token != null && !hasPairToken) {
            Log.d(TAG, "No token/flags register found, continuing with discovered identifier/secure flow")
        }

        val protocolSelection = pairingProtocolSelectionForServices(services)

        val profile: CameraVendorBleProfileType

        if (!mode.shouldRunPairingHandshake) {
            Log.d(TAG, "=== Remembered gallery flow ===")
            profile = when {
                protocolSelection == CameraVendorBleProtocolSelection.MODERN && hasSecureStatus ->
                    CameraVendorBleProfileType.MODERN_SECURE
                protocolSelection == CameraVendorBleProtocolSelection.MODERN ->
                    CameraVendorBleProfileType.MODERN_TOKEN
                protocolSelection == CameraVendorBleProtocolSelection.LEGACY ->
                    CameraVendorBleProfileType.LEGACY_BASIC
                else -> CameraVendorBleProfileType.UNKNOWN
            }
        } else if (token != null && hasPairToken) {
            if (!coordinator.canStartHandshake(hasIdentifierCharacteristic = hasIdentifier)) {
                throw Exception(coordinator.waitReason(false, hasIdentifier, hasConnectedDeviceIdentification = false))
            }
            coordinator.markHandshakeStarted()
            Log.d(TAG, "=== Token flow ===")
            profile = when (protocolSelection) {
                CameraVendorBleProtocolSelection.MODERN -> CameraVendorBleProfileType.MODERN_TOKEN
                CameraVendorBleProtocolSelection.LEGACY -> CameraVendorBleProfileType.LEGACY_BASIC
                CameraVendorBleProtocolSelection.UNKNOWN ->
                    throw Exception("配对协议标志未知，停止选择 BLE 写入分支")
            }
            writeChar(pairService, CameraVendorBleProfile.PAIR_TOKEN_CHAR, token)
            if (hasIdentifier) writeChar(pairService, CameraVendorBleProfile.IDENTIFIER_CHAR, appName())
            hasWrittenPairingIdentifier = hasIdentifier
            hasPendingHandshakeSummary = true
        } else if (hasSecureStatus) {
            if (!coordinator.canStartSecureHandshake(
                    hasConnectedDeviceNameCharacteristic = hasIdentifier,
                    hasConnectedDeviceIdentificationCharacteristic = hasSecureStatus,
                )
            ) {
                throw Exception(coordinator.waitReason(true, hasIdentifier, hasSecureStatus))
            }
            coordinator.markHandshakeStarted()
            Log.d(TAG, "=== Secure flow ===")
            if (protocolSelection == CameraVendorBleProtocolSelection.UNKNOWN) {
                throw Exception("安全配对协议标志未知，停止选择 BLE 写入分支")
            }
            profile = CameraVendorBleProfileType.MODERN_SECURE
            performSecureHandshake(pairService, hasIdentifier, device, mode)
        } else if (hasIdentifier) {
            if (!coordinator.canStartHandshake(hasIdentifierCharacteristic = true)) {
                throw Exception(coordinator.waitReason(false, hasIdentifier, hasConnectedDeviceIdentification = false))
            }
            coordinator.markHandshakeStarted()
            Log.d(TAG, "=== Identifier-only flow ===")
            profile = when (protocolSelection) {
                CameraVendorBleProtocolSelection.MODERN -> CameraVendorBleProfileType.MODERN_TOKEN
                CameraVendorBleProtocolSelection.LEGACY -> CameraVendorBleProfileType.LEGACY_BASIC
                CameraVendorBleProtocolSelection.UNKNOWN ->
                    throw Exception("配对协议标志未知，停止选择 BLE 写入分支")
            }
            writeChar(pairService, CameraVendorBleProfile.IDENTIFIER_CHAR, appName())
            hasWrittenPairingIdentifier = true
            hasPendingHandshakeSummary = true
        } else {
            throw Exception("配对服务中没有可用的特征值")
        }

        refreshReferenceAppNetworkConfig()
        readCameraName(device)
        if (activateTransfer) {
            performReferenceAppTransferActivation()
        }
        Log.d(TAG, "Handshake done: profile=$profile ssidPresent=${!wifiSSID.isNullOrBlank()}")
        return profile
    }

    suspend fun prepareTransferActivation(
        preferCompressedDownloads: Boolean = CameraVendorBleTransferActivationPolicy.defaultPreferCompressedDownloads(),
    ) {
        writeTransferActivationRequest(preferCompressedDownloads)
        waitForTransferWifiReady()
    }

    suspend fun writeTransferActivationRequest(
        preferCompressedDownloads: Boolean = CameraVendorBleTransferActivationPolicy.defaultPreferCompressedDownloads(),
    ) {
        writeReferenceAppTransferActivationRequest(preferCompressedDownloads)
    }

    suspend fun waitForTransferWifiReady() {
        if (CameraVendorBleTransferActivationPolicy.shouldFastHandoffAfterCommandWrites()) {
            Log.d(TAG, "Transfer activation commands written; fast handoff to WiFi/PTP")
            return
        }
        waitForReferenceAppApReady()
    }

    fun disconnectForWifiHandoff() {
        if (CameraVendorBleTransferActivationPolicy.shouldActivelyDisconnectBluetoothBeforeWifi()) {
            Log.d(TAG, "Disconnecting BLE for WiFi/PTP handoff")
            disconnect()
        }
    }

    suspend fun refreshWifiConfigurations(): List<CameraVendorWifiNetworkConfiguration> {
        refreshReferenceAppNetworkConfig()
        return wifiConfigurations()
    }

    suspend fun refreshReferenceAppWifiConfiguration(): CameraVendorWifiNetworkConfiguration? {
        refreshReferenceAppNetworkConfig()
        return preferredWifiNetwork
    }

    fun referenceAppWifiConfigurations(): List<CameraVendorWifiNetworkConfiguration> =
        preferredWifiNetwork?.let { listOf(it) }.orEmpty()

    fun wifiConfigurations(): List<CameraVendorWifiNetworkConfiguration> {
        return CameraVendorWifiNetworkConfigurationPolicy.configurations(
            deviceName = cameraDeviceName ?: wifiSSID,
            serialNumber = cameraSerialNumber,
            preferredWifiNetwork = preferredWifiNetwork,
        )
    }

    fun cameraName(): String {
        return cameraDeviceName ?: wifiSSID ?: connectedDevice?.name ?: "CAMERA_VENDOR"
    }

    fun cameraSerial(): String {
        return cameraSerialNumber ?: ""
    }

    fun bluetoothAddress(): String? {
        return connectedDevice?.address
    }

    fun transferCredentialReferenceDigest(): String? =
        wifiPassphrase?.takeIf { it.isNotBlank() }?.let(
            CameraVendorBleTransferActivationPolicy::credentialReferenceDigest,
        )

    fun currentGattFacts(): CameraVendorBleGattFacts = CameraVendorBleGattFacts.from(
        characteristicsByService = gatt?.services.orEmpty().associate { service ->
            service.uuid to service.characteristics.mapTo(linkedSetOf()) { it.uuid }
        },
        advertisedServices = advertisedServices,
        metadata = CameraVendorBleGattMetadata(
            modelName = cameraModelName,
            firmwareVersion = cameraFirmwareVersion,
        ),
        protocolProbeValues = protocolProbeValues,
    )

    fun canCompletePhonePairingConfirmation(): Boolean {
        return CameraVendorCameraPairingConfirmationPolicy.canCompleteQueuedPhoneConfirmation(
            hasWrittenIdentifier = hasWrittenPairingIdentifier,
            hasPendingHandshakeSummary = hasPendingHandshakeSummary,
            hasQueuedPhoneConfirmation = true,
        )
    }

    fun hasCompletedCameraPairingAck(): Boolean {
        return hasWrittenPairingIdentifier && hasPendingHandshakeSummary
    }

    fun hasLiveGattConnection(): Boolean {
        return gatt != null && connectedDevice != null
    }

    fun hasRequiredTransferActivationCharacteristics(): Boolean {
        val required = listOf(
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            CameraVendorBleProfile.AP_STATE_CHAR,
        )
        return hasLiveGattConnection() && required.all { findCharacteristic(it) != null }
    }

    fun currentSystemBondState(): Int {
        if (!CameraBluetoothPermissionPolicy.canReadSystemBonds(context)) {
            return CameraVendorCameraPairingConfirmationPolicy.SYSTEM_BOND_NONE
        }
        return connectedDevice?.bondState?.toPairingPolicyBondState()
            ?: CameraVendorCameraPairingConfirmationPolicy.SYSTEM_BOND_NONE
    }

    suspend fun waitForSystemBondSettled(timeoutMs: Long = 5_000L): Boolean {
        if (!CameraBluetoothPermissionPolicy.canReadSystemBonds(context)) return true
        val device = connectedDevice ?: return true
        val settledState = if (device.bondState == BluetoothDevice.BOND_BONDING) {
            withTimeoutOrNull(timeoutMs) {
                while (device.bondState == BluetoothDevice.BOND_BONDING) {
                    delay(100)
                }
                device.bondState
            } ?: device.bondState
        } else {
            device.bondState
        }
        Log.d(TAG, "System bond state after pairing confirmation: $settledState")
        return CameraVendorCameraPairingConfirmationPolicy.canSaveConfirmedPairing(
            hasCompletedCameraAck = hasCompletedCameraPairingAck(),
            systemBondState = settledState.toPairingPolicyBondState(),
        )
    }

    suspend fun confirmCameraPairingSucceeded() {
        if (!canCompletePhonePairingConfirmation()) {
            throw Exception("相机端还没有完成识别号 ACK，不能确认配对")
        }
        if (CameraVendorCameraPairingConfirmationPolicy.shouldReconnectAfterPhoneConfirmation(
                hasWrittenIdentifier = hasWrittenPairingIdentifier,
                hasPendingHandshakeSummary = hasPendingHandshakeSummary,
                shouldBypassManualConfirmation = shouldBypassManualPairingConfirmation(),
                systemBondState = currentSystemBondState(),
            )
        ) {
            confirmCameraSidePairingAfterPhoneConfirmation()
        }
    }

    private suspend fun performSecureHandshake(
        pairService: UUID,
        hasIdentifier: Boolean,
        device: BluetoothDevice,
        mode: CameraVendorBleHandshakeMode,
    ) {
        var lastError: Exception? = null
        val maxAttempts = CameraVendorBlePairingPolicy.maxSecureHandshakeAttempts(mode)

        for (attempt in 1..maxAttempts) {
            try {
                for (step in CameraVendorBlePairingPolicy.secureSteps(hasIdentifier)) {
                    when (step) {
                        CameraVendorBleSecurePairingStep.WRITE_CONNECTED_DEVICE_NAME -> {
                            Log.d(TAG, "Writing connected device name before secure identification read")
                            writeChar(pairService, CameraVendorBleProfile.IDENTIFIER_CHAR, appName())
                        }
                        CameraVendorBleSecurePairingStep.READ_IDENTIFICATION_NUMBER -> Unit
                        CameraVendorBleSecurePairingStep.WRITE_IDENTIFICATION_ACK -> Unit
                    }
                }

                Log.d(TAG, "Secure status read attempt $attempt/$maxAttempts")
                val status = readChar(
                    pairService,
                    CameraVendorBleProfile.SECURE_STATUS_CHAR,
                    timeoutMs = CameraVendorBlePairingPolicy.SECURE_IDENTIFICATION_READ_TIMEOUT_MS,
                )
                Log.d(TAG, "Secure status read len=${status.size}")

                val ack = CameraVendorBlePairingPolicy.identificationAckPayload(status)
                    ?: throw Exception("安全握手识别号长度异常")
                secureIdentificationNumberAlreadyPaired =
                    CameraVendorBlePairingPolicy.isAlreadyPairedIdentificationNumber(status)
                if (secureIdentificationNumberAlreadyPaired) {
                    Log.d(TAG, "Secure identification number already has paired application bit")
                }
                if (CameraVendorBlePairingPolicy.shouldWriteIdentificationAckDuringHandshake(hasAckPayload = true)) {
                    Log.d(TAG, "Secure ACK prepared len=${ack.size}")
                    writeChar(pairService, CameraVendorBleProfile.SECURE_STATUS_CHAR, ack)
                    hasWrittenPairingIdentifier = true
                    hasPendingHandshakeSummary = true
                }
                return
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Secure handshake failed ($attempt/$maxAttempts) errorType=${e.javaClass.simpleName}")
                if (mode == CameraVendorBleHandshakeMode.Pairing) {
                    DiagnosticLog.append(
                        context,
                        TAG,
                        "Fresh secure pairing attempt failed " +
                            "willRetry=${isInsufficientEncryptionError(e) && attempt < maxAttempts} " +
                            "errorType=${e.javaClass.simpleName}",
                    )
                }
                if (isInsufficientEncryptionError(e) && attempt < maxAttempts) {
                    Log.d(TAG, "Encryption error, reconnecting...")
                    reconnect(device)
                } else if (attempt < maxAttempts) {
                    delay(4000)
                }
            }
        }

        throw Exception(
            "蓝牙配对没有完成，已停在当前步骤。请确认：\n" +
            "1. 相机处于[配对注册]模式\n" +
            "2. 如果手机弹出蓝牙配对框，请点确认\n" +
            "3. 如果相机屏幕有提示，也请确认\n" +
            "如果相机没有显示配对成功，请退出相机配对注册后重新进入，再重试。\n" +
            "错误类型: ${lastError?.javaClass?.simpleName ?: "Unknown"}"
        )
    }

    private suspend fun confirmCameraSidePairingAfterPhoneConfirmation() {
        val device = connectedDevice ?: throw Exception("没有可重新确认的相机连接")
        Log.d(TAG, "Phone confirmed pairing; rediscovering services to complete camera-side confirmation")
        val services = runCatching {
            rediscoverServicesForConfirmation()
        }.getOrElse { error ->
            Log.w(
                TAG,
                "Service rediscovery for phone confirmation failed, reconnecting " +
                    "errorType=${error.javaClass.simpleName}",
            )
            reconnect(device)
        }

        val pairService = when {
            services.any { it.uuid == CameraVendorBleProfile.MODERN_PAIR_SERVICE } ->
                CameraVendorBleProfile.MODERN_PAIR_SERVICE
            services.any { it.uuid == CameraVendorBleProfile.LEGACY_PAIR_SERVICE } ->
                CameraVendorBleProfile.LEGACY_PAIR_SERVICE
            else -> throw Exception("重新确认时未找到配对服务")
        }
        val pairChars = services.find { it.uuid == pairService }
            ?.characteristics?.map { it.uuid } ?: emptyList()
        val hasSecureStatus = CameraVendorBleProfile.SECURE_STATUS_CHAR in pairChars
        val hasConnectedDeviceName = CameraVendorBleProfile.IDENTIFIER_CHAR in pairChars

        if (hasSecureStatus) {
            if (hasConnectedDeviceName) {
                Log.d(TAG, "Phone confirmation: writing connected device name before ACK replay")
                writeChar(pairService, CameraVendorBleProfile.IDENTIFIER_CHAR, appName())
            }
            val status = readChar(
                pairService,
                CameraVendorBleProfile.SECURE_STATUS_CHAR,
                timeoutMs = CameraVendorBlePairingPolicy.SECURE_IDENTIFICATION_READ_TIMEOUT_MS,
            )
            Log.d(TAG, "Phone confirmation secure status length=${status.size}")
            val ack = CameraVendorBlePairingPolicy.identificationAckPayload(status)
                ?: throw Exception("重新确认时识别号长度异常")
            Log.d(TAG, "Phone confirmation replay ACK length=${ack.size}")
            writeChar(pairService, CameraVendorBleProfile.SECURE_STATUS_CHAR, ack)
        } else if (hasConnectedDeviceName) {
            Log.d(TAG, "Phone confirmation: replaying connected device name on identifier-only flow")
            writeChar(pairService, CameraVendorBleProfile.IDENTIFIER_CHAR, appName())
        } else {
            throw Exception("重新确认时没有可写入的相机配对特征")
        }

        hasWrittenPairingIdentifier = true
        hasPendingHandshakeSummary = true
        delay(500)
    }

    private fun Int.toPairingPolicyBondState(): Int =
        when (this) {
            BluetoothDevice.BOND_BONDED ->
                CameraVendorCameraPairingConfirmationPolicy.SYSTEM_BOND_BONDED
            BluetoothDevice.BOND_BONDING ->
                CameraVendorCameraPairingConfirmationPolicy.SYSTEM_BOND_BONDING
            else ->
                CameraVendorCameraPairingConfirmationPolicy.SYSTEM_BOND_NONE
        }

    private fun shouldBypassManualPairingConfirmation(): Boolean {
        return secureIdentificationNumberAlreadyPaired
    }

    private suspend fun connectGatt(device: BluetoothDevice, autoConnect: Boolean = false) {
        connected = CompletableDeferred()
        Log.d(TAG, "Connecting to BLE endpoint autoConnect=$autoConnect")
        val newGatt = device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
            ?: throw Exception("GATT connect start failed")
        gatt = newGatt
        withTimeout(
            if (autoConnect) {
                CameraVendorBleReconnectPolicy.REMEMBERED_DIRECT_CONNECT_TIMEOUT_MS
            } else {
                15_000L
            }
        ) { connected.await() }
        Log.d(TAG, "GATT connected")
    }

    private suspend fun discoverServices(): List<BluetoothGattService> {
        servicesDiscovered = CompletableDeferred()
        val currentGatt = gatt ?: throw Exception("GATT disconnected")
        if (!currentGatt.discoverServices()) {
            throw Exception("Service discovery start failed")
        }
        return withTimeout(15_000) { servicesDiscovered.await() }
    }

    private suspend fun reconnect(device: BluetoothDevice): List<BluetoothGattService> {
        Log.d(TAG, "Reconnecting...")
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        delay(1000)
        connectGatt(device)
        val services = discoverServices()
        prepareDiscoveredServices(services)
        return services
    }

    private suspend fun rediscoverServicesForConfirmation(): List<BluetoothGattService> {
        if (gatt == null) {
            val device = connectedDevice ?: throw Exception("GATT disconnected")
            return reconnect(device)
        }
        observedCharacteristicValues.clear()
        val services = discoverServices()
        prepareDiscoveredServices(services)
        return services
    }

    private suspend fun prepareDiscoveredServices(services: List<BluetoothGattService>) {
        val coordinator = CameraVendorBleHandshakeCoordinator()
        for (svc in services) {
            coordinator.registerServiceForCharacteristicDiscovery(svc.uuid.toString())
            val chars = svc.characteristics.map { it.uuid.short() }
            if (chars.isNotEmpty()) Log.d(TAG, "  ${svc.uuid.short()}: $chars")
            coordinator.completeCharacteristicDiscovery(svc.uuid.toString())
        }
        readHandshakeMetadata(services, coordinator)
        subscribeToNotifiableCharacteristics(services, coordinator)
    }

    private suspend fun readCameraName(device: BluetoothDevice) {
        if (!wifiSSID.isNullOrBlank()) return
        try {
            val raw = readChar(
                CameraVendorBleProfile.DEVICE_NAME_SERVICE, CameraVendorBleProfile.DEVICE_NAME_CHAR
            )
            val name = raw.trimmedUtf8()
            if (name.isNotEmpty()) {
                cameraDeviceName = name
                wifiSSID = name
                Log.d(TAG, "Camera WiFi identity read from device metadata length=${name.length}")
                return
            }
        } catch (e: Exception) {
            Log.w(TAG, "readCameraName failed errorType=${e.javaClass.simpleName}")
        }
        cameraDeviceName = device.name
        wifiSSID = device.name
        Log.d(TAG, "Camera WiFi identity fallback present=${!wifiSSID.isNullOrBlank()}")
    }

    private suspend fun refreshReferenceAppNetworkConfig() {
        if (preferredWifiNetwork != null && !wifiSSID.isNullOrBlank() && !wifiPassphrase.isNullOrBlank()) {
            Log.d(TAG, "ReferenceApp WiFi config already available; skip BLE reread")
            return
        }

        val observedSsid = observedCharacteristicValues[CameraVendorBleProfile.CAMERA_WIFI_SSID_CHAR]?.trimmedUtf8()
        val observedPassphrase = observedCharacteristicValues[CameraVendorBleProfile.CAMERA_WIFI_PASSPHRASE_CHAR]?.trimmedUtf8()
        val observedMacAddress = observedCharacteristicValues[CameraVendorBleProfile.CAMERA_WIFI_MAC_ADDRESS_CHAR]
            ?.cameraVendorMacAddressString()
        val ssid = observedSsid ?: runCatching {
            readCharAny(CameraVendorBleProfile.CAMERA_WIFI_SSID_CHAR).trimmedUtf8()
        }.onFailure {
            Log.w(TAG, "ReferenceApp WiFi identity read failed type=${it.javaClass.simpleName}")
        }.getOrNull()
        val passphrase = observedPassphrase ?: runCatching {
            readCharAny(CameraVendorBleProfile.CAMERA_WIFI_PASSPHRASE_CHAR).trimmedUtf8()
        }.onFailure {
            Log.w(TAG, "ReferenceApp WiFi credential read failed type=${it.javaClass.simpleName}")
        }.getOrNull()
        val macAddress = observedMacAddress ?: runCatching {
            readCharAny(CameraVendorBleProfile.CAMERA_WIFI_MAC_ADDRESS_CHAR).cameraVendorMacAddressString()
        }.onFailure {
            Log.w(TAG, "ReferenceApp WiFi endpoint read failed type=${it.javaClass.simpleName}")
        }.getOrNull()

        if (!ssid.isNullOrBlank() && !passphrase.isNullOrBlank()) {
            preferredWifiNetwork = CameraVendorWifiNetworkConfigurationPolicy.referenceAppConfiguration(
                ssid = ssid,
                passphrase = passphrase,
                macAddress = macAddress,
            )
            wifiSSID = ssid
            wifiPassphrase = passphrase
            Log.d(
                TAG,
                "ReferenceApp WiFi config available hidden=false ssidLength=${ssid.length} " +
                    "passphraseLength=${passphrase.length} " +
                    "hasBssid=${preferredWifiNetwork?.bssid != null}",
            )
        } else {
            Log.d(
                TAG,
                "ReferenceApp WiFi config unavailable: ssidPresent=${!ssid.isNullOrBlank()} " +
                    "passphrasePresent=${!passphrase.isNullOrBlank()}",
            )
        }
    }

    private suspend fun performReferenceAppTransferActivation(
        preferCompressedDownloads: Boolean = CameraVendorBleTransferActivationPolicy.defaultPreferCompressedDownloads(),
    ) {
        writeReferenceAppTransferActivationRequest(preferCompressedDownloads)
        waitForTransferWifiReady()
    }

    private suspend fun writeReferenceAppTransferActivationRequest(
        preferCompressedDownloads: Boolean = CameraVendorBleTransferActivationPolicy.defaultPreferCompressedDownloads(),
    ) {
        val required = listOf(
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR,
            CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR,
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            CameraVendorBleProfile.AP_STATE_CHAR,
        )
        if (required.any { findCharacteristic(it) == null }) {
            throw Exception("相机还没有进入可传图的配对服务，已停止连接 WiFi。请确认相机处于配对/传图确认界面后重试")
        }

        observedCharacteristicValues.remove(CameraVendorBleProfile.AP_STATE_CHAR)
        observedCharacteristicValues.remove(CameraVendorBleProfile.TRANSFER_STATE_CHAR)
        Log.d(TAG, "=== ReferenceApp official import-image activation ===")
        Log.d(TAG, "Transfer resize mode=${if (preferCompressedDownloads) "compressed" else "original"}")
        DiagnosticLog.append(context, TAG, "ReferenceApp activation started mode=${if (preferCompressedDownloads) "compressed" else "original"}")
        writeCharAny(CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_CHAR, byteArrayOf(0x00))
        DiagnosticLog.append(context, TAG, "ReferenceApp activation write ImageTransferSetting=00")
        writeCharAny(CameraVendorBleProfile.IMAGE_TRANSFER_SETTING_EX_CHAR, byteArrayOf(0x01))
        DiagnosticLog.append(context, TAG, "ReferenceApp activation write ImageTransferSettingEx=01")
        writeCharAny(
            CameraVendorBleProfile.IMAGE_RESIZE_SETTING_CHAR,
            CameraVendorBleTransferActivationPolicy.galleryActivationResizePayload(preferCompressedDownloads),
        )
        DiagnosticLog.append(
            context,
            TAG,
            "ReferenceApp activation write ImageResizeSetting=${if (preferCompressedDownloads) "01" else "00"}",
        )
        delay(500)
        writeCharAny(
            CameraVendorBleProfile.LAUNCH_REQUEST_CHAR,
            CameraVendorBleTransferActivationPolicy.importImageLaunchRequestPayload(),
        )
        DiagnosticLog.append(
            context,
            TAG,
            "ReferenceApp activation write FunctionLaunchRequest " +
                "payloadLength=${CameraVendorBleTransferActivationPolicy.importImageLaunchRequestPayload().size}",
        )
    }

    private suspend fun waitForReferenceAppApReady() {
        val startedMs = SystemClock.elapsedRealtime()
        var attempt = 0
        var lastState: ByteArray? = null
        var lastStateSource = "none"
        while (SystemClock.elapsedRealtime() - startedMs < CameraVendorBleTransferActivationPolicy.AP_READY_TIMEOUT_MS) {
            attempt += 1
            check(hasLiveGattConnection()) { "Bluetooth GATT disconnected while waiting for camera access point" }
            val notificationState = observedCharacteristicValues.remove(CameraVendorBleProfile.AP_STATE_CHAR)
            val state = notificationState
                ?: withTimeoutOrNull(CameraVendorBleTransferActivationPolicy.AP_READY_READ_TIMEOUT_MS) {
                    readCharAny(
                        CameraVendorBleProfile.AP_STATE_CHAR,
                        timeoutMs = CameraVendorBleTransferActivationPolicy.AP_READY_READ_TIMEOUT_MS,
                    )
                }
            val source = if (notificationState != null) "notification_cache" else if (state != null) "gatt_read" else "unavailable"
            if (state != null) lastStateSource = source
            if (state != null) lastState = state
            DiagnosticLog.append(
                context, TAG,
                "AP observation $connectionDiagnosticContext attempt=$attempt " +
                    "apState=${CameraVendorBleConnectionDiagnostics.apStateLabel(state)} source=$source",
            )
            if (state != null && state.size >= 2) {
                val elapsedMs = SystemClock.elapsedRealtime() - startedMs
                val readyToJoinWifi = CameraVendorBleTransferActivationPolicy.isReadyToJoinWifi(state)
                Log.d(
                    TAG,
                    "AP state attempt=$attempt length=${state.size} " +
                        "readyToJoinWifi=$readyToJoinWifi elapsedMs=$elapsedMs",
                )
                DiagnosticLog.append(
                    context,
                    TAG,
                    "ReferenceApp AP state attempt=$attempt length=${state.size} " +
                        "readyToJoinWifi=$readyToJoinWifi elapsedMs=$elapsedMs",
                )
                if (readyToJoinWifi) {
                    DiagnosticLog.append(context, TAG, "ReferenceApp AP ready elapsedMs=$elapsedMs")
                    return
                }
            }
            delay(CameraVendorBleTransferActivationPolicy.AP_READY_POLL_INTERVAL_MS)
        }
        DiagnosticLog.append(
            context,
            TAG,
            "ReferenceApp AP ready timed out lastStatePresent=${lastState != null} " +
                "lastStateLength=${lastState?.size ?: 0} " +
                "apState=${CameraVendorBleConnectionDiagnostics.apStateLabel(lastState)} " +
                "source=$lastStateSource $connectionDiagnosticContext " +
                "timeoutMs=${CameraVendorBleTransferActivationPolicy.AP_READY_TIMEOUT_MS}",
        )
        throw CameraAccessPointReadyTimeout()
    }

    private fun ByteArray.cameraVendorMacAddressString(): String {
        val text = trimmedUtf8()
        if (CameraVendorWifiNetworkConfigurationPolicy.normalizeBssid(text) != null) return text
        return joinToString("") { "%02x".format(it) }
    }

    private suspend fun writeChar(serviceUuid: UUID, charUuid: UUID, value: ByteArray) {
        val g = gatt ?: throw Exception("GATT disconnected")
        val svc = g.getService(serviceUuid) ?: throw Exception("Service missing")
        val ch = svc.getCharacteristic(charUuid) ?: throw Exception("Char missing")

        gattOperationMutex.withLock {
            val operation = PendingCharacteristicWrite(nextGattOperationToken(), g, ch.uuid, CompletableDeferred())
            pendingWriteOperation = operation
            try {
                val wt = if (CameraVendorBleWriteTypePolicy.shouldWriteWithResponse(
                        ch.uuid,
                        ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0,
                    )
                ) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                Log.d(TAG, "Write request ${ch.uuid.short()} properties=${ch.properties} writeType=$wt len=${value.size}")
                writeCharacteristic(g, ch, value, wt, operation.result)
                withTimeout(10_000) { operation.result.await() }
            } finally {
                if (pendingWriteOperation === operation) pendingWriteOperation = null
            }
        }
    }

    private suspend fun writeCharAny(charUuid: UUID, value: ByteArray) {
        val ch = findCharacteristic(charUuid) ?: throw Exception("Char missing: $charUuid")
        val currentGatt = gatt ?: throw Exception("GATT disconnected")
        gattOperationMutex.withLock {
            val operation = PendingCharacteristicWrite(nextGattOperationToken(), currentGatt, ch.uuid, CompletableDeferred())
            pendingWriteOperation = operation
            try {
                val wt = if (CameraVendorBleWriteTypePolicy.shouldWriteWithResponse(
                        ch.uuid,
                        ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0,
                    )
                ) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                Log.d(TAG, "Write request ${ch.uuid.short()} properties=${ch.properties} writeType=$wt len=${value.size}")
                writeCharacteristic(currentGatt, ch, value, wt, operation.result)
                withTimeout(10_000) { operation.result.await() }
            } finally {
                if (pendingWriteOperation === operation) pendingWriteOperation = null
            }
        }
    }

    private suspend fun readChar(
        serviceUuid: UUID,
        charUuid: UUID,
        timeoutMs: Long = 8_000L,
    ): ByteArray {
        val g = gatt ?: throw Exception("GATT disconnected")
        val svc = g.getService(serviceUuid) ?: throw Exception("Service missing")
        val ch = svc.getCharacteristic(charUuid) ?: throw Exception("Char missing")

        return gattOperationMutex.withLock {
            val operation = PendingCharacteristicRead(nextGattOperationToken(), g, ch.uuid, CompletableDeferred())
            pendingReadOperation = operation
            try {
                startCharacteristicRead(g, ch, operation.result)
                withTimeout(timeoutMs) { operation.result.await() }
            } finally {
                if (pendingReadOperation === operation) pendingReadOperation = null
            }
        }
    }

    private suspend fun readCharAny(charUuid: UUID, timeoutMs: Long = 8_000L): ByteArray {
        val ch = findCharacteristic(charUuid) ?: throw Exception("Char missing: $charUuid")
        val currentGatt = gatt ?: throw Exception("GATT disconnected")
        return gattOperationMutex.withLock {
            val operation = PendingCharacteristicRead(nextGattOperationToken(), currentGatt, ch.uuid, CompletableDeferred())
            pendingReadOperation = operation
            try {
                startCharacteristicRead(currentGatt, ch, operation.result)
                withTimeout(timeoutMs) { operation.result.await() }
            } finally {
                if (pendingReadOperation === operation) pendingReadOperation = null
            }
        }
    }

    private suspend fun readHandshakeMetadata(
        services: List<BluetoothGattService>,
        coordinator: CameraVendorBleHandshakeCoordinator,
    ) {
        val metadataChars = setOf(
            CameraVendorBleProfile.DEVICE_NAME_CHAR,
            CameraVendorBleProfile.MODEL_NUMBER_CHAR,
            CameraVendorBleProfile.SERIAL_NUMBER_CHAR,
            CameraVendorBleProfile.FIRMWARE_VERSION_CHAR,
            CameraVendorBleProfile.MANUFACTURER_NAME_CHAR,
        )
        val targets = services.flatMap { it.characteristics }.filter { it.uuid in metadataChars }
        for (characteristic in targets) {
            if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) continue
            coordinator.registerMetadataRead(characteristic.uuid.toString())
            runCatching {
                val value = readChar(characteristic.service.uuid, characteristic.uuid)
                if (characteristic.uuid == CameraVendorBleProfile.DEVICE_NAME_CHAR) {
                    val name = value.trimmedUtf8()
                    if (name.isNotBlank()) {
                        cameraDeviceName = name
                        wifiSSID = name
                    }
                } else if (characteristic.uuid == CameraVendorBleProfile.SERIAL_NUMBER_CHAR) {
                    val serial = value.trimmedUtf8()
                    if (serial.isNotBlank()) cameraSerialNumber = serial
                } else if (characteristic.uuid == CameraVendorBleProfile.MODEL_NUMBER_CHAR) {
                    cameraModelName = value.trimmedUtf8().takeIf { it.isNotBlank() }
                } else if (characteristic.uuid == CameraVendorBleProfile.FIRMWARE_VERSION_CHAR) {
                    cameraFirmwareVersion = value.trimmedUtf8().takeIf { it.isNotBlank() }
                }
                Log.d(TAG, "Metadata ${characteristic.uuid.short()} read length=${value.size}")
            }.onFailure {
                Log.w(
                    TAG,
                    "Metadata read failed ${characteristic.uuid.short()} " +
                        "errorType=${it.javaClass.simpleName}",
                )
            }
            coordinator.completeMetadataRead(characteristic.uuid.toString())
        }
    }

    private suspend fun readProtocolProbes(services: List<BluetoothGattService>): Map<UUID, ByteArray> {
        val candidates = services.asSequence()
            .flatMap { it.characteristics.asSequence() }
            .filter { it.uuid in CameraVendorBleProfile.PROTOCOL_FLAG_PROBE_CHARS }
            .filter { it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 }
            .distinctBy { it.uuid }
            .toList()
        val values = linkedMapOf<UUID, ByteArray>()
        for (characteristic in candidates) {
            runCatching {
                readChar(characteristic.service.uuid, characteristic.uuid, timeoutMs = 8_000L)
            }.onSuccess { value ->
                values[characteristic.uuid] = value.copyOf()
                Log.d(
                    TAG,
                    "Protocol probe ${characteristic.uuid.short()} read len=${value.size} " +
                        "bit4=${value.firstOrNull()?.toInt()?.and(0x10) != 0}",
                )
            }.onFailure {
                Log.w(
                    TAG,
                    "Protocol probe ${characteristic.uuid.short()} read failed " +
                        "errorType=${it.javaClass.simpleName}",
                )
            }
        }
        return values
    }

    private fun protocolSelectionForServices(services: List<BluetoothGattService>): CameraVendorBleProtocolSelection =
        CameraVendorBleGattFacts.from(
            characteristicsByService = services.associate { service ->
                service.uuid to service.characteristics.mapTo(linkedSetOf()) { it.uuid }
            },
            protocolProbeValues = protocolProbeValues,
        ).protocolSelection

    private fun pairingProtocolSelectionForServices(
        services: List<BluetoothGattService>,
    ): CameraVendorBleProtocolSelection {
        val observed = protocolSelectionForServices(services)
        if (observed != CameraVendorBleProtocolSelection.UNKNOWN) return observed

        val serviceUuids = services.map { it.uuid }.toSet()
        return when {
            CameraVendorBleProfile.MODERN_PAIR_SERVICE in serviceUuids &&
                CameraVendorBleProfile.LEGACY_PAIR_SERVICE !in serviceUuids ->
                CameraVendorBleProtocolSelection.MODERN
            CameraVendorBleProfile.LEGACY_PAIR_SERVICE in serviceUuids &&
                CameraVendorBleProfile.MODERN_PAIR_SERVICE !in serviceUuids ->
                CameraVendorBleProtocolSelection.LEGACY
            else -> CameraVendorBleProtocolSelection.UNKNOWN
        }
    }

    private suspend fun subscribeToNotifiableCharacteristics(
        services: List<BluetoothGattService>,
        coordinator: CameraVendorBleHandshakeCoordinator,
    ) {
        val targets = services.flatMap { it.characteristics }
            .filter {
                CameraVendorBleNotificationSubscriptionPolicy.shouldSubscribeDuringHandshake(it.uuid) &&
                    (
                        it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ||
                            it.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                        )
            }

        for (characteristic in targets) {
            subscribeToCharacteristic(characteristic, coordinator)
        }
    }

    private suspend fun subscribeToCharacteristic(
        characteristic: BluetoothGattCharacteristic,
        coordinator: CameraVendorBleHandshakeCoordinator,
    ) {
        val g = gatt ?: throw Exception("GATT disconnected")
        val cccd = characteristic.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG)
            ?: throw Exception("Notification descriptor missing: ${characteristic.uuid}")
        coordinator.registerNotificationSubscription(characteristic.uuid.toString())
        if (!g.setCharacteristicNotification(characteristic, true)) {
            throw Exception("Notify start failed: ${characteristic.uuid}")
        }

        val value =
            if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
        try {
            gattOperationMutex.withLock {
                val operation = PendingDescriptorWrite(nextGattOperationToken(), g, cccd, characteristic.uuid, CompletableDeferred())
                pendingDescriptorWriteOperation = operation
                try {
                    writeDescriptor(g, cccd, value, operation.result)
                    withTimeout(8_000) { operation.result.await() }
                } finally {
                    if (pendingDescriptorWriteOperation === operation) pendingDescriptorWriteOperation = null
                }
            }
        } catch (error: Exception) {
            Log.w(
                TAG,
                "Notify subscription failed ${characteristic.uuid.short()} " +
                    "errorType=${error.javaClass.simpleName}",
            )
            if (CameraVendorBleNotificationSubscriptionPolicy.isRequiredDuringHandshake(characteristic.uuid)) {
                throw error
            }
        } finally {
            coordinator.completeNotificationSubscription(characteristic.uuid.toString())
        }
    }

    private fun findCharacteristic(charUuid: UUID): BluetoothGattCharacteristic? {
        val services = gatt?.services ?: return null
        for (service in services) {
            service.getCharacteristic(charUuid)?.let { return it }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int,
        resultDeferred: CompletableDeferred<Boolean>,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val result = gatt.writeCharacteristic(characteristic, value, writeType)
            if (result != BluetoothStatusCodes.SUCCESS) {
                Log.w(
                    TAG,
                    "Write start failed ${characteristic.uuid.short()} result=$result " +
                        "properties=${characteristic.properties} writeType=$writeType",
                )
                resultDeferred.completeExceptionally(Exception("Write start failed: $result"))
            }
            return
        }
        characteristic.writeType = writeType
        characteristic.value = value
        if (!gatt.writeCharacteristic(characteristic)) {
            resultDeferred.completeExceptionally(Exception("Write start failed"))
        }
    }

    @Suppress("DEPRECATION")
    private fun startCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        resultDeferred: CompletableDeferred<ByteArray>,
    ) {
        if (!gatt.readCharacteristic(characteristic)) {
            resultDeferred.completeExceptionally(Exception("Read start failed"))
        }
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptor(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
        resultDeferred: CompletableDeferred<Boolean>,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val result = gatt.writeDescriptor(descriptor, value)
            if (result != BluetoothStatusCodes.SUCCESS) {
                resultDeferred.completeExceptionally(Exception("Descriptor write start failed: $result"))
            }
            return
        }
        descriptor.value = value
        if (!gatt.writeDescriptor(descriptor)) {
            resultDeferred.completeExceptionally(Exception("Descriptor write start failed"))
        }
    }

    private fun failPendingOperations(error: Exception) {
        pendingWriteOperation?.result?.completeExceptionally(error)
        pendingReadOperation?.result?.completeExceptionally(error)
        pendingDescriptorWriteOperation?.result?.completeExceptionally(error)
    }

    private fun nextGattOperationToken(): Long = ++gattOperationToken

    fun disconnect() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        connectedDevice = null
    }

    private fun isInsufficientEncryptionError(error: Exception): Boolean {
        return CameraVendorBleEncryptionErrorPolicy.isInsufficientEncryption(error.message)
    }

    private fun appName(): ByteArray {
        val decision = CameraVendorConnectedDeviceNameStore(context).currentDecision()
        val message =
            "Connected device name decision source=${decision.source} nameLength=${decision.name.length} " +
                "rawLength=${decision.rawLength} normalizedLength=${decision.normalizedLength}"
        Log.d(TAG, message)
        DiagnosticLog.append(context, TAG, message)
        return decision.name.toByteArray(Charsets.UTF_8)
    }
    private fun ByteArray.trimmedUtf8(): String =
        copyOfRange(0, indexOf(0).takeIf { it >= 0 } ?: size)
            .toString(Charsets.UTF_8)
            .trim()
    private fun UUID.short() = toString().take(8)

    private data class PendingCharacteristicWrite(
        val token: Long,
        val gatt: BluetoothGatt,
        val characteristicUuid: UUID,
        val result: CompletableDeferred<Boolean>,
    )

    private data class PendingCharacteristicRead(
        val token: Long,
        val gatt: BluetoothGatt,
        val characteristicUuid: UUID,
        val result: CompletableDeferred<ByteArray>,
    )

    private data class PendingDescriptorWrite(
        val token: Long,
        val gatt: BluetoothGatt,
        val descriptor: BluetoothGattDescriptor,
        val characteristicUuid: UUID,
        val result: CompletableDeferred<Boolean>,
    )

    companion object {
        private val CLIENT_CHARACTERISTIC_CONFIG =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}

internal object CameraVendorBleConnectionLifecyclePolicy {
    fun shouldClearLiveConnection(
        callbackBelongsToCurrentGatt: Boolean,
        newState: Int,
    ): Boolean = callbackBelongsToCurrentGatt && newState == BluetoothProfile.STATE_DISCONNECTED
}

internal object CameraVendorBleCallbackPolicy {
    fun matchesCharacteristic(
        callbackGatt: BluetoothGatt,
        currentGatt: BluetoothGatt?,
        callbackUuid: UUID,
        operationGatt: BluetoothGatt?,
        operationUuid: UUID?,
        operationToken: Long?,
    ): Boolean = callbackGatt === currentGatt &&
        callbackGatt === operationGatt &&
        callbackUuid == operationUuid && operationToken != null

    fun matchesDescriptor(
        callbackGatt: BluetoothGatt,
        currentGatt: BluetoothGatt?,
        callbackDescriptor: BluetoothGattDescriptor,
        operationGatt: BluetoothGatt?,
        operationDescriptor: BluetoothGattDescriptor?,
        operationCharacteristicUuid: UUID?,
        operationToken: Long?,
    ): Boolean = callbackGatt === currentGatt &&
        callbackGatt === operationGatt &&
        callbackDescriptor === operationDescriptor &&
        callbackDescriptor.characteristic.uuid == operationCharacteristicUuid && operationToken != null
}

internal object CameraVendorBleEncryptionErrorPolicy {
    private val explicitTokens = setOf(
        "insufficient encryption",
        "insufficient authentication",
        "authentication required",
        "encryption required",
        "insufficient security",
    )

    fun isInsufficientEncryption(message: String?): Boolean {
        val text = message?.lowercase()?.trim().orEmpty()
        if (text.isEmpty()) return false
        return explicitTokens.any { it in text } ||
            Regex("\\b(?:gatt|status|failed:)\\s*(?:error\\s*)?(5|15)\\b").containsMatchIn(text)
    }
}

internal class CameraAccessPointReadyTimeout : Exception("相机未报告 Wi-Fi 已就绪，请保持传图模式后重试")
