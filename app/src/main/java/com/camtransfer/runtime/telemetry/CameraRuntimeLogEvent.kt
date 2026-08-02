package com.camtransfer.runtime.telemetry

import com.camtransfer.service.DiagnosticLogRedactor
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

@JvmInline
value class CameraRuntimeEventName private constructor(val value: String) {
    companion object {
        fun of(value: String): CameraRuntimeEventName {
            CameraRuntimeLogFieldValidation.requireName("event", value)
            return CameraRuntimeEventName(value)
        }
    }
}

@JvmInline
value class CameraRuntimeStageName private constructor(val value: String) {
    companion object {
        fun of(value: String): CameraRuntimeStageName {
            CameraRuntimeLogFieldValidation.requireName("stage", value)
            return CameraRuntimeStageName(value)
        }
    }
}

@JvmInline
value class CameraRuntimeOutcome private constructor(val value: String) {
    companion object {
        fun of(value: String): CameraRuntimeOutcome {
            CameraRuntimeLogFieldValidation.requireDiagnosticCode("outcome", value)
            return CameraRuntimeOutcome(value)
        }
    }
}

@JvmInline
value class CameraRuntimeCorrelationID private constructor(val value: String) {
    companion object {
        fun of(value: String): CameraRuntimeCorrelationID {
            require(CameraRuntimeLogFieldValidation.CORRELATION_ID.matches(value)) {
                "correlation ID contains unsupported characters"
            }
            return CameraRuntimeCorrelationID(value)
        }
    }
}

data class CameraRuntimeLogEvent(
    val event: CameraRuntimeEventName,
    val stage: CameraRuntimeStageName,
    val cameraDiagnosticID: CameraDiagnosticID? = null,
    val sessionID: CameraRuntimeCorrelationID? = null,
    val generation: Long? = null,
    val commandID: CameraRuntimeCorrelationID? = null,
    val batchID: CameraRuntimeCorrelationID? = null,
    val outcome: CameraRuntimeOutcome? = null,
    val evidence: CameraRuntimeLogEvidence = CameraRuntimeLogEvidence(),
) {
    fun render(): String = DiagnosticLogRedactor.redacted(
        buildList {
            add("event=${event.value}")
            add("stage=${stage.value}")
            cameraDiagnosticID?.let { add("cameraDiagnosticID=${it.value}") }
            sessionID?.let { add("sessionID=${it.value}") }
            generation?.let { add("generation=$it") }
            commandID?.let { add("commandID=${it.value}") }
            batchID?.let { add("batchID=${it.value}") }
            outcome?.let { add("outcome=${it.value}") }
            evidence.appendTo(this)
        }.joinToString(" ")
    )
}

data class CameraRuntimeLogEvidence(
    val transport: String? = null,
    val commandType: String? = null,
    val errorType: String? = null,
    val retryDisposition: String? = null,
    val cleanupOutcome: String? = null,
    val elapsedMs: Long? = null,
    val bytes: Long? = null,
) {
    init {
        validateCode("transport", transport)
        validateCode("commandType", commandType)
        validateCode("errorType", errorType)
        validateCode("retryDisposition", retryDisposition)
        validateCode("cleanupOutcome", cleanupOutcome)
        require(elapsedMs == null || elapsedMs >= 0) { "elapsedMs must be non-negative" }
        require(bytes == null || bytes >= 0) { "bytes must be non-negative" }
    }

    internal fun appendTo(fields: MutableList<String>) {
        transport?.let { fields += "transport=$it" }
        commandType?.let { fields += "commandType=$it" }
        errorType?.let { fields += "errorType=$it" }
        retryDisposition?.let { fields += "retryDisposition=$it" }
        cleanupOutcome?.let { fields += "cleanupOutcome=$it" }
        elapsedMs?.let { fields += "elapsedMs=$it" }
        bytes?.let { fields += "bytes=$it" }
    }

    private fun validateCode(name: String, value: String?) {
        if (value != null) {
            CameraRuntimeLogFieldValidation.requireDiagnosticCode(name, value)
        }
    }
}

private object CameraRuntimeLogFieldValidation {
    private val NAME = Regex("[A-Za-z][A-Za-z0-9_.]{0,95}")
    private val DIAGNOSTIC_CODE = Regex("[A-Z][A-Z0-9_]{0,63}")
    val CORRELATION_ID = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")

    fun requireName(field: String, value: String) {
        require(NAME.matches(value)) { "$field contains unsupported characters" }
    }

    fun requireDiagnosticCode(field: String, value: String) {
        require(DIAGNOSTIC_CODE.matches(value)) {
            "$field must be an uppercase diagnostic code"
        }
    }
}
