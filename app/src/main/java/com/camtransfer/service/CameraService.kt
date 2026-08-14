package com.camtransfer.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.camtransfer.ble.CameraVendorBleHandshake
import com.camtransfer.ble.CameraVendorBleScanner
import com.camtransfer.ble.CameraVendorBleSessionReusePolicy
import com.camtransfer.ble.CameraVendorBleTransferActivationPolicy
import com.camtransfer.ble.CameraVendorConnectedDeviceNameStore
import com.camtransfer.media.wifi.VendorWifiProductionConnectionPrimitives
import com.camtransfer.media.wifi.VendorWifiRuntimeHandshakeLease
import com.camtransfer.protocol.CameraVendorPtpIdentityPolicy
import com.camtransfer.protocol.PtpCommands
import com.camtransfer.protocol.PtpConnection
import com.camtransfer.runtime.CameraSessionIdentity
import com.camtransfer.runtime.CameraWifiTransportBinding
import com.camtransfer.service.gallery.PtpCameraGallerySource
import com.camtransfer.service.pairing.CameraPairingService
import com.camtransfer.service.CameraConnectionIssue
import com.camtransfer.service.CameraPairingIssueException
import com.camtransfer.wifi.WifiConnector
import kotlinx.coroutines.delay

private const val TAG = "CameraService"

class CameraService(private val context: Context) {

    private val scanner = CameraVendorBleScanner(context)
    private var handshake: CameraVendorBleHandshake? = null
    private var handshakeUpdatedAtMs: Long = 0L
    private val wifiConnector = WifiConnector(context)
    private val pairingStore = CameraVendorPairedCameraStore(context)
    private val diagnosticIdentityStore = CameraDiagnosticIdentityStore(context)
    private val transferPrefs = context.getSharedPreferences("camtransfer.transfer", Context.MODE_PRIVATE)
    private val connection = PtpConnection()
    private val commands by lazy { PtpCommands(connection, context) }
    private val gallerySource by lazy { PtpCameraGallerySource(context, connection, commands) }
    private var onTransportBinding: (CameraWifiTransportBinding) -> Unit = {}
    private val pairingService by lazy {
        CameraPairingService(
            context = context,
            scanner = scanner,
            pairingStore = pairingStore,
            currentHandshake = { handshake },
            publishHandshake = ::publishHandshake,
            rememberedRecordFor = ::rememberedRecordFor,
        )
    }
    @SuppressLint("MissingPermission")
    fun rememberedPairing(): CameraVendorPairedCameraRecord? {
        return pairingStore.load()
    }

    fun pairedCameras(): List<CameraVendorPairedCameraRecord> =
        pairingStore.loadAll()

    fun selectedCameraId(): String? =
        rememberedPairing()?.cameraId

    fun selectPairedCamera(cameraId: String) {
        pairingStore.select(cameraId)
        clearHandshake()
    }

    fun renamePairedCamera(cameraId: String, localDisplayName: String?) {
        pairingStore.renameLocalDisplayName(cameraId, localDisplayName)
    }

    fun registrationConsistencyIssue(): CameraConnectionIssue? =
        registrationConsistencyIssue(requireNotNull(pairingStore.selectedCameraId()) {
            "selected paired camera record disappeared during connection preflight"
        })

    fun registrationConsistencyIssue(cameraID: String): CameraConnectionIssue? {
        val systemBondRead = systemBluetoothBondRead()
        val systemBonds = when (systemBondRead) {
            is CameraBluetoothRead.Available -> systemBondRead.value
            is CameraBluetoothRead.Unavailable -> {
                DiagnosticLog.append(
                    context,
                    TAG,
                    "Skipped registration consistency check: bluetoothRead=${systemBondRead.reason}",
                )
                emptyList()
            }
        }
        val canReadSystemBonds = systemBondRead is CameraBluetoothRead.Available
        val savedRegistration = pairingStore.load(cameraID)
        DiagnosticLog.append(
            context,
            TAG,
            "Registration consistency check saved=${savedRegistration != null} " +
                "cameraDiagnosticID=${savedRegistration?.cameraId?.let(::cameraDiagnosticID) ?: "none"} " +
                "savedBluetoothAddressPresent=${!savedRegistration?.bluetoothAddress.isNullOrBlank()} " +
                "registeredTerminalNamePresent=${!savedRegistration?.registeredTerminalName.isNullOrBlank()} " +
                "registeredTerminalNameLength=${savedRegistration?.registeredTerminalName.orEmpty().length} " +
                "canReadSystemBonds=$canReadSystemBonds systemBondCount=${systemBonds.size}",
        )
        val issue = CameraVendorPairingRegistrationPolicy.issueFor(
            savedRegistration = savedRegistration,
            systemBonds = systemBonds,
            canReadSystemBonds = canReadSystemBonds,
        )
        DiagnosticLog.append(
            context,
            TAG,
            "Registration consistency result issue=${issue?.failure ?: "none"} action=${issue?.primaryAction ?: "none"}",
        )
        if (issue == null) {
            val registeredTerminalName = savedRegistration?.registeredTerminalName
            if (!registeredTerminalName.isNullOrBlank()) {
                val repaired = CameraVendorConnectedDeviceNameStore(context).rememberRegisteredTerminalName(registeredTerminalName)
                DiagnosticLog.append(
                    context,
                    TAG,
                    "Registered terminal name cache sync repaired=$repaired length=${registeredTerminalName.length}",
                )
            }
        }
        return issue
    }

    private fun systemBluetoothBonds(): List<CameraVendorSystemBluetoothBond> {
        return when (val read = systemBluetoothBondRead()) {
            is CameraBluetoothRead.Available -> read.value
            is CameraBluetoothRead.Unavailable -> emptyList()
        }
    }

    private fun systemBluetoothBondRead(): CameraBluetoothRead<List<CameraVendorSystemBluetoothBond>> =
        when (val read = CameraBluetoothPermissionPolicy.readableBondedDevices(context)) {
            is CameraBluetoothRead.Available -> CameraBluetoothRead.Available(
                read.value.map { bonded ->
                    CameraVendorSystemBluetoothBond(
                        name = bonded.snapshot.name.orEmpty(),
                        address = bonded.snapshot.address.orEmpty(),
                        bondState = bonded.snapshot.bondState ?: BluetoothDevice.BOND_NONE,
                    )
                }
            )
            is CameraBluetoothRead.Unavailable -> read
        }

    suspend fun pairWithCamera(
        onStatus: (String) -> Unit = {},
        onStep: (CameraConnectionStep) -> Unit = {},
    ) {
        pairingService.pairWithCamera(onStatus, onStep)
    }

    suspend fun confirmPairing(
        onStatus: (String) -> Unit = {},
        onStep: (CameraConnectionStep) -> Unit = {},
    ) {
        pairingService.confirmPairing(onStatus, onStep)
    }

    internal suspend fun pairNewCameraForRuntime(): String {
        pairWithCamera()
        throw CameraPairingIssueException(CameraConnectionIssue.pairingAckPending())
    }

    internal suspend fun confirmPairingForRuntime(): String {
        confirmPairing()
        return requireNotNull(rememberedPairing()?.cameraId) {
            "paired camera identity was not persisted"
        }
    }

    internal fun cancelPairingForRuntime() {
        handshake?.disconnect()
        clearHandshake()
    }

    internal fun setTransportLossListener(listener: (CameraWifiTransportBinding) -> Unit) {
        wifiConnector.setTransportEventListener { event ->
            when (event) {
                is com.camtransfer.wifi.WifiTransportEvent.Lost -> listener(event.binding)
            }
        }
    }

    internal fun setTransportBindingListener(listener: (CameraWifiTransportBinding) -> Unit) {
        onTransportBinding = listener
    }

    internal fun bindTransportSession(identity: CameraSessionIdentity) {
        wifiConnector.bindTransportSession(identity)?.let(onTransportBinding)
    }

    internal fun productionConnectionPrimitives(): VendorWifiProductionConnectionPrimitives =
        VendorWifiProductionConnectionPrimitives(
            scanner = scanner,
            handshakeLease = ::runtimeHandshake,
            wifiConnector = wifiConnector,
            connection = connection,
            gallerySource = gallerySource,
            pairingRecord = pairingStore::load,
            ptpClientName = ::cameraVendorPtpClientName,
            directBluetoothDevice = { address ->
                (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
                    .adapter.getRemoteDevice(address)
            },
            preferCompressedDownloads = ::preferCompressedDownloads,
            bindTransportSession = ::bindTransportSession,
        )

    private fun cameraVendorPtpClientName(): String {
        val rememberedName = rememberedPairing()?.registeredTerminalName?.takeIf { it.isNotBlank() }
        val decision = CameraVendorConnectedDeviceNameStore(context).currentDecision()
        val terminalName = rememberedName ?: decision.name
        val source = if (rememberedName != null) "paired_camera_registered_terminal_name" else decision.source
        DiagnosticLog.append(
            context,
            TAG,
            "Terminal name consistency before PTP rememberedPresent=${rememberedName != null} " +
                "rememberedLength=${rememberedName.orEmpty().length} storeSource=${decision.source} " +
                "storeLength=${decision.name.length} same=${rememberedName == null || rememberedName == decision.name}",
        )
        val ptpName = CameraVendorPtpIdentityPolicy.legacyInitFriendlyName(terminalName)
        DiagnosticLog.append(
            context,
            TAG,
            "PTP client name decision name=$ptpName source=$source " +
                "rawLength=${decision.rawLength} normalizedLength=${decision.normalizedLength} " +
                "utf16BytesWithNull=${ptpName.toByteArray(Charsets.UTF_16LE).size + 2}",
        )
        return ptpName
    }

    private fun publishHandshake(hs: CameraVendorBleHandshake) {
        handshake = hs
        handshakeUpdatedAtMs = SystemClock.elapsedRealtime()
    }

    private fun clearHandshake() {
        handshake = null
        handshakeUpdatedAtMs = 0L
    }

    internal fun runtimeHandshakeAgeMs(): Long =
        if (handshakeUpdatedAtMs == 0L) Long.MAX_VALUE
        else (SystemClock.elapsedRealtime() - handshakeUpdatedAtMs).coerceAtLeast(0L)

    private fun runtimeHandshake(cameraID: String): VendorWifiRuntimeHandshakeLease {
        val existing = handshake
        val canReuse = existing != null && canReuseRuntimeHandshake(cameraID, existing)
        if (canReuse) {
            DiagnosticLog.append(
                context,
                TAG,
                "Runtime reusing validated pairing BLE handshake cameraDiagnosticID=${cameraDiagnosticID(cameraID)}",
            )
            handshake = null
            handshakeUpdatedAtMs = 0L
            return VendorWifiRuntimeHandshakeLease(existing, reusable = true)
        }
        if (existing != null) {
            DiagnosticLog.append(
                context,
                TAG,
                "Runtime rejected cached BLE handshake; reconnect required " +
                    "cameraDiagnosticID=${cameraDiagnosticID(cameraID)}",
            )
            existing.disconnect()
            clearHandshake()
        }
        return VendorWifiRuntimeHandshakeLease(CameraVendorBleHandshake(context), reusable = false)
    }

    private fun canReuseRuntimeHandshake(cameraID: String, candidate: CameraVendorBleHandshake): Boolean {
        val remembered = pairingStore.load(cameraID) ?: return false
        val identityMatches = CameraVendorCameraIdentityPolicy.matches(
            remembered = remembered,
            candidateCameraId = CameraVendorCameraIdentityPolicy.cameraId(
                serialNumber = candidate.cameraSerial(),
                deviceName = candidate.cameraName(),
                bluetoothAddress = candidate.bluetoothAddress(),
                wifiSsid = candidate.referenceAppWifiConfigurations().firstOrNull()?.ssid,
            ),
            candidateSerialNumber = candidate.cameraSerial(),
            candidateDeviceName = candidate.cameraName(),
            candidateBluetoothAddress = candidate.bluetoothAddress(),
        )
        return CameraVendorBleSessionReusePolicy.canReuseForTransferActivation(
            hasLiveGatt = candidate.hasLiveGattConnection(),
            hasRequiredTransferCharacteristics = candidate.hasRequiredTransferActivationCharacteristics(),
            rememberedCameraMatches = identityMatches,
            hasCompletedCameraAck = candidate.hasCompletedCameraPairingAck(),
            ageMs = runtimeHandshakeAgeMs(),
        )
    }

    private fun rememberedRecordFor(hs: CameraVendorBleHandshake): CameraVendorPairedCameraRecord {
        val wifiConfigurations = hs.referenceAppWifiConfigurations()
        val record = CameraVendorPairedCameraRecord(
            deviceName = hs.cameraName(),
            serialNumber = hs.cameraSerial(),
            wifiConfigurations = wifiConfigurations,
            bluetoothAddress = hs.bluetoothAddress(),
            cameraId = CameraVendorCameraIdentityPolicy.cameraId(
                serialNumber = hs.cameraSerial(),
                deviceName = hs.cameraName(),
                bluetoothAddress = hs.bluetoothAddress(),
                wifiSsid = wifiConfigurations.firstOrNull()?.ssid,
            ),
            registeredTerminalName = CameraVendorConnectedDeviceNameStore(context).currentDecision().name,
            lastConnectedAtMillis = System.currentTimeMillis(),
        )
        DiagnosticLog.append(
            context,
            TAG,
            "Remembered pairing record prepared cameraDiagnosticID=${cameraDiagnosticID(record.cameraId)} " +
                "bluetoothAddressPresent=${!record.bluetoothAddress.isNullOrBlank()} " +
                "registeredTerminalNamePresent=${!record.registeredTerminalName.isNullOrBlank()} " +
                "registeredTerminalNameLength=${record.registeredTerminalName.orEmpty().length}",
        )
        return record
    }

    private fun rememberedBluetoothAddressCandidates(
        remembered: CameraVendorPairedCameraRecord,
    ): List<String> {
        val systemBonds = when (val read = CameraBluetoothPermissionPolicy.readableBondedDevices(context)) {
            is CameraBluetoothRead.Available -> read.value.map { bonded ->
                CameraVendorBleEndpointPolicy.SystemBond(
                    name = bonded.snapshot.name.orEmpty(),
                    address = bonded.snapshot.address.orEmpty(),
                    type = bonded.snapshot.type ?: BluetoothDevice.DEVICE_TYPE_UNKNOWN,
                )
            }
            is CameraBluetoothRead.Unavailable -> {
                DiagnosticLog.append(
                    context,
                    TAG,
                    "Skipped system BLE endpoint candidates: bluetoothRead=${read.reason}",
                )
                emptyList()
            }
        }
        val candidates = CameraVendorBleEndpointPolicy.identityVerifiedCandidates(
            remembered = remembered,
            systemBonds = systemBonds,
        )
        Log.d(TAG, "Remembered BLE endpoint candidates count=${candidates.size}")
        DiagnosticLog.append(context, TAG, "Remembered BLE address candidates count=${candidates.size}")
        return candidates.map { it.address }
    }

    fun preferCompressedDownloads(): Boolean =
        if (transferPrefs.contains(TRANSFER_COMPRESSION_KEY)) {
            transferPrefs.getBoolean(
                TRANSFER_COMPRESSION_KEY,
                CameraVendorBleTransferActivationPolicy.defaultPreferCompressedDownloads(),
            )
        } else {
            CameraVendorBleTransferActivationPolicy.defaultPreferCompressedDownloads()
        }

    private fun cameraDiagnosticID(cameraID: String): String =
        diagnosticIdentityStore.opaqueID(cameraID).value

    fun setPreferCompressedDownloads(preferCompressedDownloads: Boolean) {
        transferPrefs.edit().putBoolean(TRANSFER_COMPRESSION_KEY, preferCompressedDownloads).apply()
        DiagnosticLog.append(
            context,
            TAG,
            "Transfer size preference=${if (preferCompressedDownloads) "compressed" else "original"}",
        )
    }

    private suspend fun disconnect() {
        DiagnosticLog.append(context, TAG, "Disconnecting services")
        connection.disconnect()
        wifiConnector.disconnect()
        handshake?.disconnect()
        clearHandshake()
    }

    suspend fun forgetPairing() {
        resetConnectionForFreshPairing()
    }

    suspend fun resetConnectionForFreshPairing() {
        DiagnosticLog.append(context, TAG, "Reset connection for fresh pairing")
        val remembered = rememberedPairing()
        val bluetoothAddresses = remembered
            ?.let {
                (listOfNotNull(it.bluetoothAddress) + rememberedBluetoothAddressCandidates(it))
                    .filter { address -> address.isNotBlank() }
                    .distinct()
            }
            .orEmpty() + CameraVendorPairingRegistrationPolicy.systemCameraBondAddresses(systemBluetoothBonds())
        disconnect()
        val cleanupAddresses = bluetoothAddresses.distinct()
        pairingStore.rememberDeletedBluetoothAddresses(cleanupAddresses)
        val remainingSystemBondAddresses = removeSystemBluetoothBonds(cleanupAddresses)
        if (remainingSystemBondAddresses.isNotEmpty()) {
            DiagnosticLog.append(context, TAG, "System BLE bonds still present after removal wait: $remainingSystemBondAddresses")
        }
        pairingStore.clear()
        CameraVendorTerminalIdentityStore(context).clearRegisteredTerminalName()
        DiagnosticLog.append(context, TAG, "Cleared pairing store and registered terminal name for fresh pairing")
    }

    @SuppressLint("MissingPermission")
    private suspend fun removeSystemBluetoothBonds(bluetoothAddresses: List<String>): List<String> {
        val normalizedAddresses = bluetoothAddresses
            .map(CameraVendorPairingForgetPolicy::normalizeBluetoothAddress)
            .toSet()
        if (normalizedAddresses.isEmpty()) return emptyList()
        if (!CameraBluetoothPermissionPolicy.canReadSystemBonds(context)) {
            DiagnosticLog.append(context, TAG, "Skipped system BLE bond removal: missing BLUETOOTH_CONNECT")
            return normalizedAddresses.toList()
        }

        val bondedDevices = when (val read = CameraBluetoothPermissionPolicy.readableBondedDevices(context)) {
            is CameraBluetoothRead.Available -> read.value
            is CameraBluetoothRead.Unavailable -> {
                DiagnosticLog.append(
                    context,
                    TAG,
                    "Skipped system BLE bond removal: bluetoothRead=${read.reason}",
                )
                return normalizedAddresses.toList()
            }
        }
        bondedDevices.filter { bonded ->
            val address = bonded.snapshot.address ?: return@filter false
            CameraVendorPairingForgetPolicy.normalizeBluetoothAddress(address) in normalizedAddresses
        }
            .forEach { bonded ->
                val device = bonded.device
                runCatching { removeSystemBluetoothBond(device) }
                    .onSuccess { removed ->
                        DiagnosticLog.append(context, TAG, "System BLE bond remove requested success=$removed")
                    }
                    .onFailure { error ->
                        DiagnosticLog.append(context, TAG, "System BLE bond remove failed", error)
                    }
            }
        val remaining = waitForSystemBluetoothBondRemoval(normalizedAddresses)
        return remaining
    }

    private suspend fun waitForSystemBluetoothBondRemoval(normalizedAddresses: Set<String>): List<String> {
        val deadlineMs = SystemClock.elapsedRealtime() + SYSTEM_BOND_REMOVAL_WAIT_TIMEOUT_MS
        var remaining = remainingSystemBondAddresses(normalizedAddresses)
        while (remaining.isNotEmpty() && SystemClock.elapsedRealtime() < deadlineMs) {
            delay(SYSTEM_BOND_REMOVAL_POLL_INTERVAL_MS)
            remaining = remainingSystemBondAddresses(normalizedAddresses)
        }
        return remaining
    }

    private fun remainingSystemBondAddresses(normalizedAddresses: Set<String>): List<String> {
        val systemBonds = when (val read = systemBluetoothBondRead()) {
            is CameraBluetoothRead.Available -> read.value
            is CameraBluetoothRead.Unavailable -> return normalizedAddresses.toList()
        }
        return CameraVendorPairingForgetPolicy.remainingSystemBondAddresses(
            requestedAddresses = normalizedAddresses,
            systemBonds = systemBonds,
        )
    }

    private fun removeSystemBluetoothBond(device: BluetoothDevice): Boolean {
        val method = device.javaClass.getMethod("removeBond")
        return method.invoke(device) as? Boolean ?: false
    }

    private companion object {
        const val TRANSFER_COMPRESSION_KEY = "downloadCompressionEnabled"
        const val SYSTEM_BOND_REMOVAL_WAIT_TIMEOUT_MS = 2_500L
        const val SYSTEM_BOND_REMOVAL_POLL_INTERVAL_MS = 250L
    }
}
