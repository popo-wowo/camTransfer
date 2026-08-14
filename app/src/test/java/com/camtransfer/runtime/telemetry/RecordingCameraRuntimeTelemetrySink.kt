package com.camtransfer.runtime.telemetry

class RecordingCameraRuntimeTelemetrySink : CameraRuntimeTelemetrySink {
    private val recorded = mutableListOf<CameraRuntimeLogEvent>()

    val events: List<CameraRuntimeLogEvent>
        get() = recorded.toList()

    override fun emit(event: CameraRuntimeLogEvent) {
        recorded += event
    }

    fun events(event: CameraRuntimeEvent): List<CameraRuntimeLogEvent> =
        recorded.filter { it.event == event }
}
