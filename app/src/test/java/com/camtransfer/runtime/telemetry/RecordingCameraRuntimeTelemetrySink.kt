package com.camtransfer.runtime.telemetry

class RecordingCameraRuntimeTelemetrySink : CameraRuntimeTelemetrySink {
    private val recorded = mutableListOf<CameraRuntimeLogEvent>()
    var onEmit: (CameraRuntimeLogEvent) -> Unit = { }

    val events: List<CameraRuntimeLogEvent>
        get() = recorded.toList()

    override fun emit(event: CameraRuntimeLogEvent) {
        recorded += event
        onEmit(event)
    }

    fun events(event: CameraRuntimeEvent): List<CameraRuntimeLogEvent> =
        recorded.filter { it.event == event }
}
