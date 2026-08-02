package com.camtransfer.runtime.telemetry

import com.camtransfer.service.DiagnosticLogRedactor
import java.security.MessageDigest

data class CameraRuntimeLogEvent(
    val event: String,
    val stage: String,
    val cameraID: String? = null,
    val sessionID: String? = null,
    val generation: Long? = null,
    val commandID: String? = null,
    val batchID: String? = null,
    val outcome: String? = null,
    val detail: String? = null,
) {
    fun render(): String = DiagnosticLogRedactor.redacted(
        buildList {
            add("event=$event")
            add("stage=$stage")
            cameraID?.let { add("cameraIDHash=${CameraRuntimeLogPrivacy.stableHash(it)}") }
            sessionID?.let { add("sessionID=$it") }
            generation?.let { add("generation=$it") }
            commandID?.let { add("commandID=$it") }
            batchID?.let { add("batchID=$it") }
            outcome?.let { add("outcome=$it") }
            detail?.let { add("detail=$it") }
        }.joinToString(" ")
    )
}

internal object CameraRuntimeLogPrivacy {
    fun stableHash(value: String): String = MessageDigest
        .getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .take(8)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
