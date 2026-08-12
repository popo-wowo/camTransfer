package com.camtransfer.wifi

import java.nio.ByteBuffer
import java.security.MessageDigest

internal object CameraVendorWifiJoinEvidencePolicy {
    fun networkHandleDigest(networkHandle: Long): String =
        "sha256:" + MessageDigest.getInstance("SHA-256")
            .digest(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(networkHandle).array())
            .joinToString("") { "%02x".format(it) }

    fun isExactTargetEvidence(
        expectedSsid: String,
        expectedBssid: String?,
        actualSsid: String?,
        actualBssid: String?,
        routeAddress: String?,
        networkBound: Boolean,
    ): Boolean {
        val normalizedActualSsid = actualSsid?.trim()?.removeSurrounding("\"")
        if (!normalizedActualSsid.equals(expectedSsid.trim(), ignoreCase = true)) return false
        if (expectedBssid != null && !actualBssid.equals(expectedBssid, ignoreCase = true)) return false
        return !routeAddress.isNullOrBlank() && networkBound
    }
}
