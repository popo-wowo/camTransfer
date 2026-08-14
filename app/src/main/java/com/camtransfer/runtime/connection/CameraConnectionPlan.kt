package com.camtransfer.runtime.connection

@JvmInline
value class CameraConnectionPlanID(val value: String) {
    init {
        require(value.isNotBlank()) { "plan id must not be blank" }
    }
}

@JvmInline
value class PairingStrategyID(val value: String) {
    init { require(value.isNotBlank()) { "pairing strategy ID must not be blank" } }
    companion object {
        val VERIFIED_IMAGE_TRANSFER = PairingStrategyID("verified-image-transfer")
        val UNSUPPORTED = PairingStrategyID("unsupported")
    }
}

enum class BleEndpointStrategyID {
    REMEMBERED_DIRECT_ADDRESS,
    OFFICIAL_RECONNECT_SCAN,
}

@JvmInline
value class ActivationStrategyID(val value: String) {
    init { require(value.isNotBlank()) { "activation strategy ID must not be blank" } }
    companion object {
        val LEGACY_IMAGE_TRANSFER = ActivationStrategyID("legacy-image-transfer")
        val MODERN_IMAGE_TRANSFER = ActivationStrategyID("modern-image-transfer")
        val UNSUPPORTED = ActivationStrategyID("unsupported")
    }
}

@JvmInline
value class PtpInitStrategyID(val value: String) {
    init { require(value.isNotBlank()) { "PTP INIT strategy ID must not be blank" } }
    companion object {
        val VERIFIED_LEGACY_SEQUENCE = PtpInitStrategyID("current-baseline-sequence")
        val VERIFIED_LEGACY_CLIENT_IP = PtpInitStrategyID("current-baseline-client-ip")
        val VERIFIED_LEGACY_ZERO_IP = PtpInitStrategyID("current-baseline-zero-ip")
        val UNSUPPORTED = PtpInitStrategyID("unsupported")
    }
}

@JvmInline
value class SessionNegotiationStrategyID(val value: String) {
    init { require(value.isNotBlank()) { "negotiation strategy ID must not be blank" } }
    companion object {
        val NOT_REQUIRED_CURRENT_BASELINE = SessionNegotiationStrategyID("not-required-current-baseline")
        val CAMERA_VENDOR_OFFICIAL_GALLERY = SessionNegotiationStrategyID("camera-vendor-official-gallery")
        val UNSUPPORTED = SessionNegotiationStrategyID("unsupported")
    }
}

@JvmInline
value class GalleryBootstrapStrategyID(val value: String) {
    init { require(value.isNotBlank()) { "gallery bootstrap strategy ID must not be blank" } }
    companion object {
        val CURRENT_BASELINE = GalleryBootstrapStrategyID("current-baseline")
        val NOT_REQUIRED_CURRENT_BASELINE = GalleryBootstrapStrategyID("not-required-current-baseline")
        val UNSUPPORTED = GalleryBootstrapStrategyID("unsupported")
    }
}

@JvmInline
value class InitialCatalogStrategyID(val value: String) {
    init { require(value.isNotBlank()) { "initial catalog strategy ID must not be blank" } }
    companion object {
        val VENDOR_SPECIFIED_HANDLES = InitialCatalogStrategyID("vendor-specified-handles")
        val VENDOR_SPECIFIED_HANDLES_CLIENT_IP_INIT =
            InitialCatalogStrategyID("vendor-specified-handles-client-ip-init")
        val VENDOR_SPECIFIED_HANDLES_ZERO_IP_INIT =
            InitialCatalogStrategyID("vendor-specified-handles-zero-ip-init")
        val UNSUPPORTED = InitialCatalogStrategyID("unsupported")
    }
}

data class CameraConnectionRetryPolicy(
    val maxAttempts: Int,
    val backoffMillis: Long,
    val wifiMaxAttempts: Int = maxAttempts,
    val cameraOpenMode: CameraOpenRetryMode = CameraOpenRetryMode.SINGLE_ROUND,
    val cameraOpenMaxAttempts: Int = maxAttempts,
    val cameraOpenBackoffBaseMillis: Long = backoffMillis,
    val attemptTimeoutMillisByBarrier: Map<CameraConnectionBarrier, Long> = emptyMap(),
) {
    init {
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        require(backoffMillis >= 0) { "backoffMillis must not be negative" }
        require(wifiMaxAttempts > 0) { "wifiMaxAttempts must be positive" }
        require(cameraOpenMaxAttempts > 0) { "cameraOpenMaxAttempts must be positive" }
        require(cameraOpenBackoffBaseMillis >= 0) { "cameraOpenBackoffBaseMillis must not be negative" }
        require(attemptTimeoutMillisByBarrier.values.all { it > 0 }) { "barrier timeouts must be positive" }
    }

    fun maxAttemptsFor(barrier: CameraConnectionBarrier): Int = when (barrier) {
        CameraConnectionBarrier.WIFI_BOUND -> wifiMaxAttempts
        else -> maxAttempts
    }

    fun retryDelayMillis(barrier: CameraConnectionBarrier, afterFailedAttempt: Int): Long =
        if (barrier == CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED) {
            cameraOpenBackoffBaseMillis * afterFailedAttempt.coerceAtLeast(1)
        } else {
            backoffMillis
        }

    fun attemptTimeoutMillis(barrier: CameraConnectionBarrier, fallback: Long): Long =
        attemptTimeoutMillisByBarrier[barrier] ?: fallback

    companion object {
        val DEFAULT = CameraConnectionRetryPolicy(
            maxAttempts = 3,
            backoffMillis = 500,
            wifiMaxAttempts = 1,
            cameraOpenMode = CameraOpenRetryMode.COMPLETE_ROUNDS,
            cameraOpenMaxAttempts = 5,
            cameraOpenBackoffBaseMillis = 500,
            attemptTimeoutMillisByBarrier = mapOf(
                CameraConnectionBarrier.PTP_TRANSPORT_CONNECTED to 1_500L,
                CameraConnectionBarrier.PTP_INIT_ACKNOWLEDGED to 15_000L,
                CameraConnectionBarrier.PTP_SESSION_OPENED to 15_000L,
                CameraConnectionBarrier.FUNCTION_NEGOTIATED to 15_000L,
                CameraConnectionBarrier.GALLERY_SESSION_PREPARED to 15_000L,
            ),
        )
        val UNSUPPORTED = CameraConnectionRetryPolicy(maxAttempts = 1, backoffMillis = 0)
    }
}

enum class CameraOpenRetryMode {
    SINGLE_ROUND,
    COMPLETE_ROUNDS,
}

data class CameraConnectionStrategies(
    val pairing: PairingStrategyID,
    val activation: ActivationStrategyID,
    val ptpInit: PtpInitStrategyID,
    val negotiation: SessionNegotiationStrategyID,
    val galleryBootstrap: GalleryBootstrapStrategyID,
    val initialCatalog: InitialCatalogStrategyID,
    val retryPolicy: CameraConnectionRetryPolicy,
    val requiredFacts: Set<CameraRequiredCompatibilityFact>,
    val bleEndpointStrategies: List<BleEndpointStrategyID> = listOf(
        BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
        BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
    ),
) {
    val isExecutable: Boolean
        get() = pairing != PairingStrategyID.UNSUPPORTED &&
            activation != ActivationStrategyID.UNSUPPORTED &&
            ptpInit != PtpInitStrategyID.UNSUPPORTED &&
            negotiation != SessionNegotiationStrategyID.UNSUPPORTED &&
            galleryBootstrap != GalleryBootstrapStrategyID.UNSUPPORTED &&
            initialCatalog != InitialCatalogStrategyID.UNSUPPORTED &&
            bleEndpointStrategies.isNotEmpty() &&
            retryPolicy != CameraConnectionRetryPolicy.UNSUPPORTED

    companion object {
        fun baseline(requiredFacts: Set<CameraRequiredCompatibilityFact>) = CameraConnectionStrategies(
            pairing = PairingStrategyID.VERIFIED_IMAGE_TRANSFER,
            activation = ActivationStrategyID.LEGACY_IMAGE_TRANSFER,
            ptpInit = PtpInitStrategyID.VERIFIED_LEGACY_SEQUENCE,
            negotiation = SessionNegotiationStrategyID.NOT_REQUIRED_CURRENT_BASELINE,
            galleryBootstrap = GalleryBootstrapStrategyID.CURRENT_BASELINE,
            initialCatalog = InitialCatalogStrategyID.VENDOR_SPECIFIED_HANDLES,
            retryPolicy = CameraConnectionRetryPolicy.DEFAULT,
            requiredFacts = requiredFacts,
        )

        fun unsupported() = CameraConnectionStrategies(
            pairing = PairingStrategyID.UNSUPPORTED,
            activation = ActivationStrategyID.UNSUPPORTED,
            ptpInit = PtpInitStrategyID.UNSUPPORTED,
            negotiation = SessionNegotiationStrategyID.UNSUPPORTED,
            galleryBootstrap = GalleryBootstrapStrategyID.UNSUPPORTED,
            initialCatalog = InitialCatalogStrategyID.UNSUPPORTED,
            retryPolicy = CameraConnectionRetryPolicy.UNSUPPORTED,
            requiredFacts = emptySet(),
            bleEndpointStrategies = emptyList(),
        )
    }
}

enum class CameraPlanRevisionCheckpoint {
    GATT_DISCOVERY,
    PTP_INIT,
    FUNCTION_NEGOTIATION,
}

data class CameraConnectionPlan(
    val id: CameraConnectionPlanID,
    val revision: Int,
    val registryVersion: Int,
    val supportStatus: CameraSupportStatus,
    val pairingStrategy: PairingStrategyID,
    val activationStrategy: ActivationStrategyID,
    val ptpInitStrategy: PtpInitStrategyID,
    val negotiationStrategy: SessionNegotiationStrategyID,
    val galleryBootstrapStrategy: GalleryBootstrapStrategyID,
    val initialCatalogStrategy: InitialCatalogStrategyID,
    val retryPolicy: CameraConnectionRetryPolicy,
    val requiredFacts: Set<CameraRequiredCompatibilityFact>,
    val matchedRuleId: String? = null,
    val revisionCheckpoint: CameraPlanRevisionCheckpoint? = null,
    val revisionReason: String? = null,
    val bleEndpointStrategies: List<BleEndpointStrategyID> = listOf(
        BleEndpointStrategyID.REMEMBERED_DIRECT_ADDRESS,
        BleEndpointStrategyID.OFFICIAL_RECONNECT_SCAN,
    ),
) {
    init {
        require(revision > 0) { "plan revision must be positive" }
        require(registryVersion > 0) { "registryVersion must be positive" }
        if (supportStatus == CameraSupportStatus.VERIFIED || supportStatus == CameraSupportStatus.EXPERIMENTAL) {
            require(!matchedRuleId.isNullOrBlank()) { "supported plans must record a matched rule" }
            require(strategies().isExecutable) { "supported plans require executable strategies" }
        }
        if (supportStatus == CameraSupportStatus.UNSUPPORTED) {
            require(pairingStrategy == PairingStrategyID.UNSUPPORTED &&
                activationStrategy == ActivationStrategyID.UNSUPPORTED &&
                ptpInitStrategy == PtpInitStrategyID.UNSUPPORTED &&
                negotiationStrategy == SessionNegotiationStrategyID.UNSUPPORTED &&
                galleryBootstrapStrategy == GalleryBootstrapStrategyID.UNSUPPORTED &&
                initialCatalogStrategy == InitialCatalogStrategyID.UNSUPPORTED &&
                bleEndpointStrategies.isEmpty() &&
                retryPolicy == CameraConnectionRetryPolicy.UNSUPPORTED
            ) { "unsupported plans must use only unsupported strategies" }
        }
        if (revision == 1) {
            require(revisionCheckpoint == null) { "initial plan must not have a revision checkpoint" }
        } else {
            require(!matchedRuleId.isNullOrBlank()) { "revised plans must record a matched rule" }
            requireNotNull(revisionCheckpoint) { "revised plans must record a checkpoint" }
            require(!revisionReason.isNullOrBlank()) { "revised plans must record a reason" }
        }
    }

    companion object {
        fun unsupported(registryVersion: Int) = CameraConnectionPlan(
            id = CameraConnectionPlanID("registry-$registryVersion:unsupported"),
            revision = 1,
            registryVersion = registryVersion,
            supportStatus = CameraSupportStatus.UNSUPPORTED,
            pairingStrategy = PairingStrategyID.UNSUPPORTED,
            activationStrategy = ActivationStrategyID.UNSUPPORTED,
            ptpInitStrategy = PtpInitStrategyID.UNSUPPORTED,
            negotiationStrategy = SessionNegotiationStrategyID.UNSUPPORTED,
            galleryBootstrapStrategy = GalleryBootstrapStrategyID.UNSUPPORTED,
            initialCatalogStrategy = InitialCatalogStrategyID.UNSUPPORTED,
            retryPolicy = CameraConnectionRetryPolicy.UNSUPPORTED,
            requiredFacts = emptySet(),
            bleEndpointStrategies = emptyList(),
        )
    }
}

private fun CameraConnectionPlan.strategies() = CameraConnectionStrategies(
    pairingStrategy,
    activationStrategy,
    ptpInitStrategy,
    negotiationStrategy,
    galleryBootstrapStrategy,
    initialCatalogStrategy,
    retryPolicy,
    requiredFacts,
    bleEndpointStrategies,
)
