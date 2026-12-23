package com.camtransfer.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Test

class TransportRawLogSecurityTest {
    @Test
    fun bleHandshakeRawLogsDoNotRenderPayloadIdentityOrWifiValues() {
        val source = File("src/main/java/com/camtransfer/ble/CameraVendorBleHandshake.kt").readText()

        listOf(
            "${'$'}{value.hex()}",
            "${'$'}{status.hex()}",
            "${'$'}{ack.hex()}",
            "${'$'}{token.hex()}",
            "ssid=${'$'}wifiSSID",
            "ssid=${'$'}ssid",
            "SSID: ${'$'}name",
            "SSID: ${'$'}wifiSSID",
            "${'$'}scannedAddr",
            "${'$'}bondedAddr",
            "${'$'}useAddr",
            "${'$'}resolved for name=${'$'}name",
            "${'$'}{device.name ?: device.address}",
            "${'$'}{value.trimmedUtf8()}",
            "name=${'$'}{decision.name}",
            ": ${'$'}e",
            ": ${'$'}error",
            ": ${'$'}it",
            "FunctionLaunchRequest=${'$'}{CameraVendorBleTransferActivationPolicy.importImageLaunchRequestHex()}",
            "value=${'$'}value",
            "fallbackFromLaunchingState=${'$'}{CameraVendorBleTransferActivationPolicy.apStateHex(lastState)}",
            "lastState=${'$'}{CameraVendorBleTransferActivationPolicy.apStateHex(lastState)}",
            "Fresh secure pairing failed; stop without automatic retry\",\n                        e,",
            "原始错误: ${'$'}lastError",
            "ssid=${'$'}{!ssid.isNullOrBlank()}",
            "passphrase=${'$'}{!passphrase.isNullOrBlank()}",
        ).forEach { forbidden ->
            assertFalse("raw BLE log still contains $forbidden", source.contains(forbidden))
        }
    }

    @Test
    fun wifiConnectorRawLogsDoNotRenderSsidOrNetworkIdentity() {
        val source = File("src/main/java/com/camtransfer/wifi/WifiConnector.kt").readText()

        assertFalse(source.contains("WiFi available: ${'$'}net"))
        assertFalse(source.contains("WiFi lost: ${'$'}net"))
        assertFalse(source.contains("ssid=${'$'}{configuration.ssid}"))
        assertFalse(source.contains("passphrase=${'$'}{configuration.passphrase}"))
    }

    @Test
    fun bleScannerRawLogsDoNotRenderDeviceNameOrAddress() {
        val source = File("src/main/java/com/camtransfer/ble/CameraVendorBleScanner.kt").readText()

        assertFalse(source.contains("${'$'}{result.device.name}"))
        assertFalse(source.contains("${'$'}{result.device.address}"))
    }
}
