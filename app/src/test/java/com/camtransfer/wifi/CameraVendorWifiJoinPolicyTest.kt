package com.camtransfer.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraVendorWifiJoinPolicyTest {
    @Test
    fun exactJoinEvidenceRequiresTargetIdentityRouteAndBoundNetwork() {
        assertTrue(
            CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
                expectedSsid = "CAMERA-SSID",
                expectedBssid = "00:11:22:33:44:55",
                actualSsid = "\"CAMERA-SSID\"",
                actualBssid = "00:11:22:33:44:55",
                routeAddress = "192.168.0.138",
                networkBound = true,
                deliveredByExactRequest = false,
            ),
        )
        assertFalse(
            CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
                expectedSsid = "CAMERA-SSID",
                expectedBssid = "00:11:22:33:44:55",
                actualSsid = "OTHER",
                actualBssid = "00:11:22:33:44:55",
                routeAddress = "192.168.0.138",
                networkBound = true,
                deliveredByExactRequest = false,
            ),
        )
        assertFalse(
            CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
                expectedSsid = "CAMERA-SSID",
                expectedBssid = null,
                actualSsid = "CAMERA-SSID",
                actualBssid = null,
                routeAddress = null,
                networkBound = true,
                deliveredByExactRequest = false,
            ),
        )
    }

    @Test
    fun exactSpecifierDeliverySurvivesTemporarilyStaleGlobalWifiIdentity() {
        assertTrue(
            CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
                expectedSsid = "CAMERA-SSID",
                expectedBssid = "00:11:22:33:44:55",
                actualSsid = "OFFICE-WIFI",
                actualBssid = "66:55:44:33:22:11",
                routeAddress = "192.168.0.138",
                networkBound = true,
                deliveredByExactRequest = true,
            ),
        )
    }

    @Test
    fun exactSpecifierDeliveryStillRequiresCameraRouteAndProcessBinding() {
        assertFalse(
            CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
                expectedSsid = "CAMERA-SSID",
                expectedBssid = null,
                actualSsid = "OFFICE-WIFI",
                actualBssid = null,
                routeAddress = null,
                networkBound = true,
                deliveredByExactRequest = true,
            ),
        )
        assertFalse(
            CameraVendorWifiJoinEvidencePolicy.isExactTargetEvidence(
                expectedSsid = "CAMERA-SSID",
                expectedBssid = null,
                actualSsid = "OFFICE-WIFI",
                actualBssid = null,
                routeAddress = "192.168.0.138",
                networkBound = false,
                deliveredByExactRequest = true,
            ),
        )
    }

    @Test
    fun requestDeliveryProvenanceRequiresAppliedExactSsidAndConfiguredBssid() {
        assertTrue(
            CameraVendorWifiJoinEvidencePolicy.hasExactRequestProvenance(
                exactSsidApplied = true,
                expectedBssid = "00:11:22:33:44:55",
                exactBssidApplied = true,
            ),
        )
        assertFalse(
            CameraVendorWifiJoinEvidencePolicy.hasExactRequestProvenance(
                exactSsidApplied = true,
                expectedBssid = "not-a-mac",
                exactBssidApplied = false,
            ),
        )
        assertFalse(
            CameraVendorWifiJoinEvidencePolicy.hasExactRequestProvenance(
                exactSsidApplied = false,
                expectedBssid = null,
                exactBssidApplied = false,
            ),
        )
    }

    @Test
    fun networkEvidenceDigestDoesNotExposeRawNetworkHandle() {
        val digest = CameraVendorWifiJoinEvidencePolicy.networkHandleDigest(42L)

        assertTrue(digest.matches(Regex("sha256:[0-9a-f]{64}")))
        assertFalse(digest == "42")
    }
    @Test
    fun autoJoinTimeoutAllowsAndroidHiddenNetworkMatchingToComplete() {
        assertEquals(30_000L, CameraVendorWifiJoinPolicy.AUTO_JOIN_TIMEOUT_MS)
    }

    @Test
    fun exactWifiRequestSurfacesUnavailableWithoutInternalRetryLoop() {
        assertEquals(1, CameraVendorWifiJoinPolicy.AUTO_JOIN_ATTEMPTS_PER_EXACT_NETWORK)
        assertEquals(1_500L, CameraVendorWifiJoinPolicy.retryDelayMs(afterFailedAttempt = 1))
        assertEquals(3_000L, CameraVendorWifiJoinPolicy.retryDelayMs(afterFailedAttempt = 2))
        assertEquals(4_000L, CameraVendorWifiJoinPolicy.retryDelayMs(afterFailedAttempt = 3))
        assertEquals(6_000L, CameraVendorWifiJoinPolicy.retryDelayMs(afterFailedAttempt = 4))
    }

    @Test
    fun probesExistingPtpBeforeRequestingWifiAgain() {
        assertEquals(true, CameraVendorWifiJoinPolicy.SHOULD_PROBE_EXISTING_PTP_BEFORE_WIFI_REQUEST)
    }
}
