package com.camtransfer.service.pairing

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.util.Log
import com.camtransfer.ble.CameraVendorBleHandshake
import com.camtransfer.ble.CameraVendorBleScanner
import com.camtransfer.ble.CameraVendorCameraPairingConfirmationPolicy
import com.camtransfer.service.CameraBluetoothPermissionPolicy
import com.camtransfer.service.CameraBluetoothRead
import com.camtransfer.service.CameraConnectionStep
import com.camtransfer.service.CameraPairingGuidance
import com.camtransfer.service.CameraPairingIssueClassifier
import com.camtransfer.service.CameraPairingCleanupPolicy
import com.camtransfer.service.CameraPairingIssueException
import com.camtransfer.service.CameraVendorPairedCameraRecord
import com.camtransfer.service.CameraVendorPairedCameraStore
import com.camtransfer.service.CameraVendorPairingRegistrationPolicy
import com.camtransfer.service.CameraVendorSystemBluetoothBond
import com.camtransfer.service.DiagnosticLog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout

private const val TAG = "CameraPairingService"

class CameraPairingService(
    private val context: Context,
    private val scanner: CameraVendorBleScanner,
    private val pairingStore: CameraVendorPairedCameraStore,
    private val currentHandshake: () -> CameraVendorBleHandshake?,
    private val publishHandshake: (CameraVendorBleHandshake) -> Unit,
    private val rememberedRecordFor: (CameraVendorBleHandshake) -> CameraVendorPairedCameraRecord,
) {
    suspend fun pairWithCamera(
        onStatus: (String) -> Unit = {},
        onStep: (CameraConnectionStep) -> Unit = {},
    ) {
        var step = CameraConnectionStep.BleScan
        var activeHandshake: CameraVendorBleHandshake? = null
        try {
            DiagnosticLog.append(context, TAG, "Pair with camera started")
            onStep(step)
            onStatus(CameraPairingGuidance.SCANNING_STATUS)
            val scanResult = withTimeout(15_000) {
                scanner.scanAll().first()
            }
            val identity = CameraBluetoothPermissionPolicy.readableIdentity(context, scanResult.device)
            val displayName = identity.name
                ?: scanResult.scanRecord?.deviceName
                ?: identity.address
                ?: "unknown camera"
            Log.d(TAG, "Found camera: $displayName")
            DiagnosticLog.append(context, TAG, "Found camera")
            step = CameraConnectionStep.StaleBondCheck
            ensureNoStaleSystemBondBeforeFreshPairing(scanResult.device)

            step = CameraConnectionStep.BleHandshake
            onStep(step)
            onStatus(CameraPairingGuidance.BLE_PAIRING_STATUS)
            val hs = CameraVendorBleHandshake(context).also { activeHandshake = it }
            hs.performHandshake(scanResult)
            publishHandshake(hs)
            activeHandshake = null
        } catch (error: Throwable) {
            CameraPairingCleanupPolicy.preservePrimaryFailure(error) {
                activeHandshake?.disconnect()
            }
            if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
            throw CameraPairingIssueException(CameraPairingIssueClassifier.fromThrowable(step, error))
        }
        DiagnosticLog.append(context, TAG, "BLE handshake completed")
        onStep(CameraConnectionStep.PairingConfirmation)
        onStatus(CameraVendorCameraPairingConfirmationPolicy.WAITING_FOR_PHONE_CONFIRMATION_STATUS)
    }

    suspend fun confirmPairing(
        onStatus: (String) -> Unit = {},
        onStep: (CameraConnectionStep) -> Unit = {},
    ) {
        val step = CameraConnectionStep.PairingConfirmation
        try {
            val hs = currentHandshake() ?: throw IllegalStateException("请先完成蓝牙配对")
            if (!hs.canCompletePhonePairingConfirmation()) {
                throw IllegalStateException("相机端还没有完成识别号 ACK，不能确认配对")
            }

            onStep(step)
            onStatus("正在确认手机蓝牙配对已完成")
            if (!hs.waitForSystemBondSettled()) {
                throw IllegalStateException("手机系统蓝牙配对还没有完成，请先确认系统配对弹窗和相机屏幕提示")
            }
            onStatus("正在向相机确认配对结果")
            hs.confirmCameraPairingSucceeded()
            DiagnosticLog.append(context, TAG, "Camera pairing confirmed")
            pairingStore.save(rememberedRecordFor(hs))
            onStep(CameraConnectionStep.SavePairing)
            onStatus("配对成功")
        } catch (error: CameraPairingIssueException) {
            throw error
        } catch (error: Throwable) {
            if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
            throw CameraPairingIssueException(CameraPairingIssueClassifier.fromThrowable(step, error))
        }
    }

    private fun ensureNoStaleSystemBondBeforeFreshPairing(device: BluetoothDevice) {
        val scannedDevice = when (val read = CameraBluetoothPermissionPolicy.readableSnapshotResult(context, device)) {
            is CameraBluetoothRead.Available -> read.value
            is CameraBluetoothRead.Unavailable -> {
                DiagnosticLog.append(
                    context,
                    TAG,
                    "Skipped stale BLE bond check: deviceRead=${read.reason}",
                )
                return
            }
        }
        val systemBonds = when (val read = CameraBluetoothPermissionPolicy.readableBondedDevices(context)) {
            is CameraBluetoothRead.Available -> read.value.map { bonded ->
                CameraVendorSystemBluetoothBond(
                    name = bonded.snapshot.name.orEmpty(),
                    address = bonded.snapshot.address.orEmpty(),
                    bondState = bonded.snapshot.bondState ?: BluetoothDevice.BOND_NONE,
                )
            }
            is CameraBluetoothRead.Unavailable -> {
                DiagnosticLog.append(
                    context,
                    TAG,
                    "Skipped stale BLE bond check: bondRead=${read.reason}",
                )
                return
            }
        }
        val issue = CameraVendorPairingRegistrationPolicy.freshPairingIssueForScannedCamera(
            scannedDeviceName = scannedDevice.name,
            scannedDeviceAddress = scannedDevice.address,
            systemBonds = systemBonds,
            canReadSystemBonds = true,
        ) ?: return
        DiagnosticLog.append(
            context,
            TAG,
            "Fresh pairing blocked by existing system BLE bond address=${scannedDevice.address.orEmpty()}",
        )
        throw IllegalStateException(issue.detail)
    }
}
