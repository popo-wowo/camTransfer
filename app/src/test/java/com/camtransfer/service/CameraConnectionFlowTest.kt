package com.camtransfer.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class CameraConnectionFlowTest {
    @Test
    fun pairingCleanupFailureNeverReplacesThePrimaryFailure() = runBlocking {
        val primary = IllegalStateException("primary pairing failure")
        var cleanupAttempted = false

        val preserved = CameraPairingCleanupPolicy.preservePrimaryFailure(primary) {
            cleanupAttempted = true
            error("cleanup failure")
        }

        assertTrue(cleanupAttempted)
        assertTrue(primary === preserved)
    }

    @Test
    fun pairingAckIssueBlocksGalleryEntry() {
        val issue = CameraConnectionIssue.pairingAckPending()

        assertEquals(CameraConnectionPhase.PAIR_CAMERA, issue.phase)
        assertEquals(CameraConnectionStep.PairingConfirmation, issue.step)
        assertFalse(issue.allowedActions.contains(CameraConnectionAction.EnterGallery))
        assertTrue(issue.allowedActions.contains(CameraConnectionAction.ConfirmCameraReady))
    }

    @Test
    fun cameraPairingModeIssueRequiresUserConfirmationBeforeScanning() {
        val issue = CameraConnectionIssue.cameraPairingModeRequired()

        assertEquals(CameraConnectionPhase.PAIR_CAMERA, issue.phase)
        assertEquals(CameraConnectionStep.CameraPairingMode, issue.step)
        assertEquals(CameraConnectionFailure.CameraNotInPairingMode, issue.failure)
        assertTrue(issue.title.contains("两件事"))
        assertTrue(issue.detail.contains("1."))
        assertTrue(issue.detail.contains("2."))
        assertTrue(issue.detail.contains("删除旧蓝牙"))
        assertTrue(issue.allowedActions.contains(CameraConnectionAction.ConfirmCameraPairingMode))
        assertFalse(issue.allowedActions.contains(CameraConnectionAction.EnterGallery))
    }

    @Test
    fun pairingAckIssueTellsUserToConfirmOnCameraScreen() {
        val issue = CameraConnectionIssue.pairingAckPending()

        assertTrue(issue.detail.contains("相机屏幕"))
        assertTrue(issue.detail.contains("OK"))
        assertTrue(issue.detail.contains("确定"))
    }

    @Test
    fun wifiTimeoutSwitchesAutoFlowToGuidedModeAtWifiStep() {
        val transition = CameraConnectionFlowPolicy.onFailure(
            mode = CameraConnectionMode.AUTO,
            step = CameraConnectionStep.JoinCameraWifi,
            failure = CameraConnectionFailure.WifiJoinTimeout,
            attempt = 2,
        )

        assertEquals(CameraConnectionMode.GUIDED, transition.mode)
        assertEquals(CameraConnectionStep.JoinCameraWifi, transition.step)
        assertEquals(CameraConnectionFailure.WifiJoinTimeout, transition.issue.failure)
        assertTrue(transition.issue.detail.contains("手机系统"))
        assertTrue(transition.issue.detail.contains("不能上网"))
    }

    @Test
    fun wifiJoinStatusShowsTargetSsid() {
        val status = CameraWifiJoinStatusPolicy.waitingForWifiJoin(
            ssid = "FUJIFILM-X-T5-003B",
            attempt = 1,
            total = 1,
        )

        assertTrue(status.contains("FUJIFILM-X-T5-003B"))
        assertTrue(status.contains("手机系统"))
    }

    @Test
    fun wifiTimeoutIssueKeepsManualWifiCredentials() {
        val issue = CameraConnectionIssueClassifier.fromThrowable(
            step = CameraConnectionStep.JoinCameraWifi,
            throwable = IllegalStateException(
                "手机没有自动加入相机 Wi-Fi，请手动加入后重试。\n" +
                    "SSID: FUJIFILM-X-T5-003B\n" +
                    "密码: abcdefgh1234567890\n" +
                    "这是隐藏网络，请在 Wi-Fi 的“其他网络”里手动输入。",
            ),
        )

        assertEquals(CameraConnectionFailure.WifiJoinTimeout, issue.failure)
        assertEquals("FUJIFILM-X-T5-003B", issue.wifiSsid)
        assertEquals("abcdefgh1234567890", issue.wifiPassphrase)
        assertTrue(issue.detail.contains("FUJIFILM-X-T5-003B"))
        assertTrue(issue.detail.contains("abcdefgh1234567890"))
        assertEquals(CameraConnectionAction.RetryConnection, issue.primaryAction)
        assertTrue(issue.detail.contains("重新检测"))
    }

    @Test
    fun pairingStartupClassifierKeepsScanAckSystemBondAndUnknownDistinct() = runBlocking {
        val scanTimeout = runCatching {
            kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.delay(100) }
        }.exceptionOrNull()!!
        val scan = CameraPairingIssueClassifier.fromThrowable(
            CameraConnectionStep.BleScan,
            scanTimeout,
        )
        val ack = CameraPairingIssueClassifier.fromThrowable(
            CameraConnectionStep.PairingConfirmation,
            IllegalStateException("相机端还没有完成识别号 ACK，不能确认配对"),
        )
        val systemBond = CameraPairingIssueClassifier.fromThrowable(
            CameraConnectionStep.PairingConfirmation,
            IllegalStateException("手机系统蓝牙配对还没有完成，请先确认系统配对弹窗和相机屏幕提示"),
        )
        val unknown = CameraPairingIssueClassifier.fromThrowable(
            CameraConnectionStep.BleHandshake,
            IllegalStateException("unexpected pairing failure"),
        )

        assertEquals(CameraConnectionFailure.BleScanTimeout, scan.failure)
        assertEquals(CameraConnectionFailure.PairingAckPending, ack.failure)
        assertEquals(CameraConnectionFailure.SystemBondPending, systemBond.failure)
        assertEquals(CameraConnectionFailure.Unknown, unknown.failure)
    }

    @Test
    fun ptpTimeoutOffersNonDestructiveReconnect() {
        val issue = CameraConnectionIssue.ptpNotReady()

        assertEquals(CameraConnectionPhase.ENTER_GALLERY, issue.phase)
        assertEquals(CameraConnectionStep.ConnectPtp, issue.step)
        assertEquals(CameraConnectionAction.RetryConnection, issue.primaryAction)
        assertTrue(issue.allowedActions.contains(CameraConnectionAction.RetryConnection))
        assertTrue(issue.allowedActions.contains(CameraConnectionAction.ExportDiagnosticLog))
        assertTrue(issue.detail.contains("原厂 App"))
        assertTrue(issue.detail.contains("重新连接"))
    }

    @Test
    fun staleSystemBondErrorClassifiesAsPairingGate() {
        val issue = CameraConnectionIssueClassifier.fromThrowable(
            step = CameraConnectionStep.StaleBondCheck,
            throwable = IllegalStateException("手机系统里还保留着 X-H2 的蓝牙配对记录。"),
        )

        assertEquals(CameraConnectionFailure.StaleSystemBond, issue.failure)
        assertEquals(CameraConnectionStep.StaleBondCheck, issue.step)
    }

    @Test
    fun wifiTimeoutClassifiesAsJoinWifiIssue() {
        val issue = CameraConnectionIssueClassifier.fromThrowable(
            step = CameraConnectionStep.JoinCameraWifi,
            throwable = IllegalStateException("自动连接相机 WiFi 失败，请手动加入后重试。"),
        )

        assertEquals(CameraConnectionFailure.WifiJoinTimeout, issue.failure)
        assertEquals(CameraConnectionStep.JoinCameraWifi, issue.step)
    }

    @Test
    fun rememberedBleReconnectFailureStaysAtBleReconnectStep() {
        val issue = CameraConnectionIssueClassifier.fromThrowable(
            step = CameraConnectionStep.ReconnectPairedBle,
            throwable = IllegalStateException("无法连接已配对相机，请确认相机蓝牙已开启并停留在可传图/配对连接界面后重试"),
        )

        assertEquals(CameraConnectionFailure.Unknown, issue.failure)
        assertEquals(CameraConnectionStep.ReconnectPairedBle, issue.step)
        assertEquals(CameraConnectionAction.RetryStep, issue.primaryAction)
    }

    @Test
    fun rememberedBleIdentityMismatchOffersSystemBluetoothSettings() {
        val issue = CameraConnectionIssueClassifier.fromThrowable(
            step = CameraConnectionStep.ReconnectPairedBle,
            throwable = IllegalStateException("已连接的相机不是当前选中的已配对相机，请重新配对后再进入相册"),
        )

        assertEquals(CameraConnectionFailure.PairingRegistrationOutOfSync, issue.failure)
        assertEquals(CameraConnectionStep.RegistrationConsistencyCheck, issue.step)
        assertEquals(CameraConnectionAction.OpenSystemBluetoothSettings, issue.primaryAction)
        assertTrue(issue.detail.contains("核对系统蓝牙"))
    }

    @Test
    fun notConnectedToCameraWhileLoadingGalleryClassifiesAsGalleryLoadFailure() {
        val issue = CameraConnectionIssueClassifier.fromThrowable(
            step = CameraConnectionStep.ConfirmGalleryMode,
            throwable = IllegalStateException("Not connected to camera"),
        )

        assertEquals(CameraConnectionFailure.GalleryLoadFailed, issue.failure)
        assertEquals(CameraConnectionStep.ConfirmGalleryMode, issue.step)
    }
}
