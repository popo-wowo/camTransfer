package com.camtransfer.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraVendorPtpInitPolicyTest {
    @Test
    fun legacyInitVariantsTryClientIpBeforeOfficialPlainLegacy() {
        val variants = CameraVendorPtpInitPolicy.legacyInitVariants()

        assertEquals(2, variants.size)
        assertEquals("CameraVendor legacy + client IP GUID", variants[0].label)
        assertEquals(true, variants[0].includeClientIpInGuid)
        assertEquals("CameraVendor legacy", variants[1].label)
        assertEquals(false, variants[1].includeClientIpInGuid)
    }

    @Test
    fun clientIpVariantEmbedsSocketLocalIpThenPlainLegacyDoesNot() {
        val variants = CameraVendorPtpInitPolicy.legacyInitVariants()

        assertEquals(
            "192.168.0.138",
            CameraVendorPtpInitPolicy.clientIpForVariant(variants[0], "192.168.0.138"),
        )
        assertEquals(
            null,
            CameraVendorPtpInitPolicy.clientIpForVariant(variants[1], "192.168.0.138"),
        )
    }

    @Test
    fun strategySelectsExactlyOneInitVariantPerEngineAttempt() {
        assertEquals(
            true,
            CameraVendorPtpInitPolicy.variantForStrategy("current-baseline-client-ip").includeClientIpInGuid,
        )
        assertEquals(
            false,
            CameraVendorPtpInitPolicy.variantForStrategy("current-baseline-zero-ip").includeClientIpInGuid,
        )
    }

    @Test
    fun baselineSequenceKeepsClientIpThenZeroIpFallbackAuditable() {
        val sequence = CameraVendorPtpInitPolicy.sequenceForStrategy("current-baseline-sequence")

        assertEquals(
            listOf("current-baseline-client-ip", "current-baseline-zero-ip"),
            sequence.map { it.first },
        )
        assertEquals(true, sequence.first().second.includeClientIpInGuid)
        assertEquals(false, sequence.last().second.includeClientIpInGuid)
    }
}
