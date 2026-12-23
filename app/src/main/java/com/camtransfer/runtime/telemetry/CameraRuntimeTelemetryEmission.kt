package com.camtransfer.runtime.telemetry

/** Telemetry is observational and must never become a production control-flow dependency. */
fun CameraRuntimeTelemetrySink.emitSafely(event: CameraRuntimeLogEvent) {
    runCatching { emit(event) }
}
