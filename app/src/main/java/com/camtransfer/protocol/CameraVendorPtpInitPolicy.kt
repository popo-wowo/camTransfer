package com.camtransfer.protocol

data class CameraVendorPtpInitVariant(
    val label: String,
    val includeClientIpInGuid: Boolean,
)

object CameraVendorPtpInitPolicy {
    private const val LEGACY_WITH_CLIENT_IP = "CameraVendor legacy + client IP GUID"
    private const val LEGACY_WITHOUT_CLIENT_IP = "CameraVendor legacy"

    fun legacyInitVariants(): List<CameraVendorPtpInitVariant> =
        listOf(
            CameraVendorPtpInitVariant(
                label = LEGACY_WITH_CLIENT_IP,
                includeClientIpInGuid = true,
            ),
            CameraVendorPtpInitVariant(
                label = LEGACY_WITHOUT_CLIENT_IP,
                includeClientIpInGuid = false,
            ),
        )

    fun clientIpForVariant(variant: CameraVendorPtpInitVariant, socketLocalIp: String?): String? =
        socketLocalIp.takeIf { variant.includeClientIpInGuid }

    fun variantForStrategy(strategyID: String): CameraVendorPtpInitVariant =
        when (strategyID) {
            "current-baseline-client-ip", "current-baseline" -> legacyInitVariants().first()
            "current-baseline-zero-ip" -> legacyInitVariants().last()
            else -> throw IllegalArgumentException("unsupported PTP INIT strategy: $strategyID")
        }

    fun sequenceForStrategy(strategyID: String): List<Pair<String, CameraVendorPtpInitVariant>> =
        when (strategyID) {
            "current-baseline-sequence", "current-baseline" -> listOf(
                "current-baseline-client-ip" to legacyInitVariants().first(),
                "current-baseline-zero-ip" to legacyInitVariants().last(),
            )
            "current-baseline-client-ip" -> listOf(strategyID to legacyInitVariants().first())
            "current-baseline-zero-ip" -> listOf(strategyID to legacyInitVariants().last())
            else -> throw IllegalArgumentException("unsupported PTP INIT strategy: $strategyID")
        }
}
