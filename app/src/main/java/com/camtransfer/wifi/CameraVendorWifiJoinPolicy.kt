package com.camtransfer.wifi

import java.nio.ByteBuffer
import java.security.MessageDigest

internal object CameraVendorWifiJoinEvidencePolicy {
    fun matchesNetworkIdentity(
        expectedSsid: String,
        expectedBssid: String?,
        networkSsid: String?,
        networkBssid: String?,
        deliveredByExactRequest: Boolean,
        trustedCurrentNetwork: Boolean = false,
    ): Boolean = if (expectedBssid != null && !networkBssid.isNullOrBlank() &&
        !networkBssid.equals("02:00:00:00:00:00", ignoreCase = true) &&
        !networkBssid.equals(expectedBssid, ignoreCase = true)) {
        false
    } else if (networkSsid.isNullOrBlank() || networkSsid.equals("<unknown ssid>", ignoreCase = true)) {
        deliveredByExactRequest || trustedCurrentNetwork
    } else {
        identityMatches(expectedSsid, expectedBssid, networkSsid, networkBssid) ||
            ((deliveredByExactRequest || trustedCurrentNetwork) && expectedBssid != null &&
                (networkBssid.isNullOrBlank() || networkBssid.equals("02:00:00:00:00:00", ignoreCase = true)) &&
                identityMatches(expectedSsid, null, networkSsid, networkBssid))
    }

    fun networkHandleDigest(networkHandle: Long): String =
        "sha256:" + MessageDigest.getInstance("SHA-256")
            .digest(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(networkHandle).array())
            .joinToString("") { "%02x".format(it) }

    fun identityMatches(
        expectedSsid: String,
        expectedBssid: String?,
        actualSsid: String?,
        actualBssid: String?,
    ): Boolean {
        val normalizedActualSsid = actualSsid?.trim()?.removeSurrounding("\"")
        return normalizedActualSsid == expectedSsid.trim() &&
            (expectedBssid == null || actualBssid.equals(expectedBssid, ignoreCase = true))
    }

    fun isExactTargetEvidence(
        expectedSsid: String,
        expectedBssid: String?,
        actualSsid: String?,
        actualBssid: String?,
        routeAddress: String?,
        networkBound: Boolean,
        deliveredByExactRequest: Boolean = false,
    ): Boolean {
        if (!identityMatches(expectedSsid, expectedBssid, actualSsid, actualBssid) &&
            !deliveredByExactRequest
        ) return false
        return !routeAddress.isNullOrBlank() && networkBound
    }

    fun hasExactRequestProvenance(
        exactSsidApplied: Boolean,
        expectedBssid: String?,
        exactBssidApplied: Boolean,
    ): Boolean = exactSsidApplied && (expectedBssid == null || exactBssidApplied)
}
