package com.camtransfer.runtime.telemetry

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@JvmInline
value class CameraDiagnosticID private constructor(val value: String) {
    companion object {
        private const val MINIMUM_SALT_BYTES = 16
        private const val OUTPUT_BYTES = 16

        fun from(cameraID: String, installationSalt: ByteArray): CameraDiagnosticID {
            require(cameraID.isNotBlank()) { "cameraID must not be blank" }
            require(installationSalt.size >= MINIMUM_SALT_BYTES) {
                "installationSalt must contain at least $MINIMUM_SALT_BYTES bytes"
            }
            val digest = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(installationSalt, "HmacSHA256"))
                doFinal(cameraID.toByteArray(Charsets.UTF_8))
            }
            return CameraDiagnosticID(
                digest.take(OUTPUT_BYTES).joinToString("") { byte ->
                    "%02x".format(byte.toInt() and 0xff)
                }
            )
        }
    }
}

enum class CameraRuntimeEvent {
    RUNTIME_EXECUTION_TRANSITION,
    CONNECTION_BARRIER_STARTED,
    CONNECTION_BARRIER_COMPLETED,
    CONNECTION_BARRIER_FAILED,
    MEDIA_ADMISSION_REQUESTED,
    MEDIA_ADMISSION_GRANTED,
    MEDIA_ADMISSION_REJECTED,
    MEDIA_ADMISSION_RELEASED,
    CATALOG_QUERY_STARTED,
    CATALOG_RESOLVED,
    CATALOG_INSTALLED,
    CATALOG_METADATA_REVISED,
    THUMBNAIL_ENCODED,
    THUMBNAIL_DECODED,
    THUMBNAIL_FAILED,
    HD_PREVIEW_ENCODED,
    HD_PREVIEW_DECODED,
    HD_PREVIEW_FAILED,
    QUICK_RULE_EVALUATED,
    QUICK_MATCHED,
    QUICK_NO_MATCH,
    QUICK_ROUTED,
    DOWNLOAD_SUBMISSION_ACCEPTED,
    DOWNLOAD_SUBMISSION_REJECTED,
    DOWNLOAD_TRANSFER_VERIFIED,
    DOWNLOAD_ITEM_COMPLETED,
    DOWNLOAD_GALLERY_REQUEST_SUMMARY,
    MEDIA_STORE_STARTED,
    MEDIA_STORE_PUBLISHED,
    MEDIA_STORE_READBACK_VERIFIED,
    MEDIA_STORE_FAILED,
    USER_CANCELLED,
    SYSTEM_STOPPED,
    TRANSPORT_LOST,
    SERVICE_CREATED,
    SERVICE_DESTROYED,
    RECOVERY_STARTED,
    RECOVERY_COMPLETED,
    RECOVERY_FAILED,
}

enum class CameraRuntimeOwner {
    RUNTIME,
    MEDIA_SCHEDULER,
    CATALOG_RUNTIME,
    THUMBNAIL_PIPELINE,
    HD_PREVIEW_PIPELINE,
    QUICK_DOWNLOAD,
    DOWNLOAD_RUNTIME,
    MEDIA_STORE,
    SERVICE,
    CONNECTION_ORCHESTRATOR,
    PROTOCOL_ENGINE,
}

enum class CameraRuntimeExecutionState {
    IDLE,
    CONNECTING,
    SESSION_PREPARED,
    CATALOG_LOADING,
    GALLERY_READY,
    QUICK_QUERYING,
    DOWNLOAD_ADMITTING,
    DOWNLOADING,
    RECOVERING,
    TERMINATING,
    FAILED,
}

enum class CameraRuntimeOutcome {
    SUCCESS,
    FAILED,
    ACCEPTED,
    REJECTED,
    CANCELLED,
    SKIPPED,
}

@JvmInline
value class CameraRuntimeCorrelationID private constructor(val value: String) {
    companion object {
        private val VALID_VALUE = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")

        fun of(value: String): CameraRuntimeCorrelationID {
            require(VALID_VALUE.matches(value)) {
                "correlation ID contains unsupported characters"
            }
            return CameraRuntimeCorrelationID(value)
        }
    }
}

@JvmInline
value class CameraRuntimeDiagnosticCode private constructor(val value: String) {
    companion object {
        private val VALID_VALUE = Regex("[A-Z][A-Z0-9_]{0,63}")

        fun of(value: String): CameraRuntimeDiagnosticCode {
            require(VALID_VALUE.matches(value)) {
                "diagnostic code must be uppercase and contain no free text"
            }
            return CameraRuntimeDiagnosticCode(value)
        }
    }
}

data class CameraRuntimeTelemetryContext(
    val sessionID: CameraRuntimeCorrelationID,
    val generation: Long,
    val executionState: CameraRuntimeExecutionState,
    val cameraDiagnosticID: CameraDiagnosticID? = null,
) {
    init {
        require(generation >= 0) { "generation must be non-negative" }
    }

    companion object {
        private val NO_SESSION_ID = CameraRuntimeCorrelationID.of("none")

        fun noSession(executionState: CameraRuntimeExecutionState): CameraRuntimeTelemetryContext =
            CameraRuntimeTelemetryContext(
                sessionID = NO_SESSION_ID,
                generation = 0,
                executionState = executionState,
            )
    }
}

data class CameraRuntimeCorrelationIDs(
    val commandID: CameraRuntimeCorrelationID? = null,
    val batchID: CameraRuntimeCorrelationID? = null,
    val submissionID: CameraRuntimeCorrelationID? = null,
    val queryID: CameraRuntimeCorrelationID? = null,
    val catalogID: CameraRuntimeCorrelationID? = null,
    val transferID: CameraRuntimeCorrelationID? = null,
)

data class CameraRuntimeLogEvidence(
    val handle: Long? = null,
    val outcome: CameraRuntimeOutcome? = null,
    val elapsedMs: Long? = null,
    val bytes: Long? = null,
    val requestedCount: Int? = null,
    val acceptedCount: Int? = null,
    val rejectedCount: Int? = null,
    val transport: CameraRuntimeDiagnosticCode? = null,
    val commandType: CameraRuntimeDiagnosticCode? = null,
    val errorType: CameraRuntimeDiagnosticCode? = null,
    val retryDisposition: CameraRuntimeDiagnosticCode? = null,
    val cleanupOutcome: CameraRuntimeDiagnosticCode? = null,
) {
    init {
        require(handle == null || handle >= 0) { "handle must be non-negative" }
        require(elapsedMs == null || elapsedMs >= 0) { "elapsedMs must be non-negative" }
        require(bytes == null || bytes >= 0) { "bytes must be non-negative" }
        require(requestedCount == null || requestedCount >= 0) { "requestedCount must be non-negative" }
        require(acceptedCount == null || acceptedCount >= 0) { "acceptedCount must be non-negative" }
        require(rejectedCount == null || rejectedCount >= 0) { "rejectedCount must be non-negative" }
    }
}

data class CameraRuntimeLogEvent(
    val event: CameraRuntimeEvent,
    val context: CameraRuntimeTelemetryContext,
    val owner: CameraRuntimeOwner,
    val evidence: CameraRuntimeLogEvidence = CameraRuntimeLogEvidence(),
    val correlations: CameraRuntimeCorrelationIDs = CameraRuntimeCorrelationIDs(),
) {
    fun render(): String = buildList {
        add("event=${event.name}")
        add("sessionID=${context.sessionID.value}")
        add("generation=${context.generation}")
        add("executionState=${context.executionState.name}")
        add("owner=${owner.name}")
        context.cameraDiagnosticID?.let { add("cameraDiagnosticID=${it.value}") }
        evidence.handle?.let { add("handle=$it") }
        evidence.outcome?.let { add("outcome=${it.name}") }
        evidence.elapsedMs?.let { add("elapsedMs=$it") }
        evidence.bytes?.let { add("bytes=$it") }
        evidence.requestedCount?.let { add("requestedCount=$it") }
        evidence.acceptedCount?.let { add("acceptedCount=$it") }
        evidence.rejectedCount?.let { add("rejectedCount=$it") }
        evidence.transport?.let { add("transport=${it.value}") }
        evidence.commandType?.let { add("commandType=${it.value}") }
        evidence.errorType?.let { add("errorType=${it.value}") }
        evidence.retryDisposition?.let { add("retryDisposition=${it.value}") }
        evidence.cleanupOutcome?.let { add("cleanupOutcome=${it.value}") }
        correlations.commandID?.let { add("commandID=${it.value}") }
        correlations.batchID?.let { add("batchID=${it.value}") }
        correlations.submissionID?.let { add("submissionID=${it.value}") }
        correlations.queryID?.let { add("queryID=${it.value}") }
        correlations.catalogID?.let { add("catalogID=${it.value}") }
        correlations.transferID?.let { add("transferID=${it.value}") }
    }.joinToString(" ")

    companion object {
        fun create(
            event: CameraRuntimeEvent,
            context: CameraRuntimeTelemetryContext,
            owner: CameraRuntimeOwner,
            evidence: CameraRuntimeLogEvidence = CameraRuntimeLogEvidence(),
            correlations: CameraRuntimeCorrelationIDs = CameraRuntimeCorrelationIDs(),
        ): CameraRuntimeLogEvent = CameraRuntimeLogEvent(event, context, owner, evidence, correlations)

        fun runtime(
            event: CameraRuntimeEvent,
            context: CameraRuntimeTelemetryContext,
            outcome: CameraRuntimeOutcome? = null,
        ): CameraRuntimeLogEvent = create(
            event = event,
            context = context,
            owner = CameraRuntimeOwner.RUNTIME,
            evidence = CameraRuntimeLogEvidence(outcome = outcome),
        )

        fun service(
            event: CameraRuntimeEvent,
            context: CameraRuntimeTelemetryContext,
            outcome: CameraRuntimeOutcome? = null,
        ): CameraRuntimeLogEvent = create(
            event = event,
            context = context,
            owner = CameraRuntimeOwner.SERVICE,
            evidence = CameraRuntimeLogEvidence(outcome = outcome),
        )

        fun catalog(
            event: CameraRuntimeEvent,
            context: CameraRuntimeTelemetryContext,
            outcome: CameraRuntimeOutcome? = null,
            catalogID: CameraRuntimeCorrelationID? = null,
        ): CameraRuntimeLogEvent = create(
            event = event,
            context = context,
            owner = CameraRuntimeOwner.CATALOG_RUNTIME,
            evidence = CameraRuntimeLogEvidence(outcome = outcome),
            correlations = CameraRuntimeCorrelationIDs(catalogID = catalogID),
        )

        fun mediaCommand(
            event: CameraRuntimeEvent,
            context: CameraRuntimeTelemetryContext,
            owner: CameraRuntimeOwner,
            handle: Long? = null,
            outcome: CameraRuntimeOutcome? = null,
            elapsedMs: Long? = null,
            correlations: CameraRuntimeCorrelationIDs = CameraRuntimeCorrelationIDs(),
        ): CameraRuntimeLogEvent = create(
            event = event,
            context = context,
            owner = owner,
            evidence = CameraRuntimeLogEvidence(
                handle = handle,
                outcome = outcome,
                elapsedMs = elapsedMs,
            ),
            correlations = correlations,
        )
    }
}

fun interface CameraRuntimeTelemetrySink {
    fun emit(event: CameraRuntimeLogEvent)

    companion object {
        val NONE = CameraRuntimeTelemetrySink { }
    }
}
