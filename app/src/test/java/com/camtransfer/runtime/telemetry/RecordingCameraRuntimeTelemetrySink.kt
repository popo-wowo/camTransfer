package com.camtransfer.runtime.telemetry

class RecordingCameraRuntimeTelemetrySink : CameraRuntimeTelemetrySink {
    private val recorded = mutableListOf<CameraRuntimeLogEvent>()
    var onEmit: (CameraRuntimeLogEvent) -> Unit = { }

    val events: List<CameraRuntimeLogEvent>
        get() = synchronized(recorded) { recorded.toList() }

    override fun emit(event: CameraRuntimeLogEvent) {
        synchronized(recorded) { recorded += event }
        onEmit(event)
    }

    fun events(event: CameraRuntimeEvent): List<CameraRuntimeLogEvent> =
        events.filter { it.event == event }
}
