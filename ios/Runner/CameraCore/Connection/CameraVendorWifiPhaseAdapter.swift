import Foundation

/// Real Wi-Fi handoff seam. The configuration is supplied by the completed
/// pairing phase, while association readiness is proved by the connector and
/// current camera IPv4. No PTP probe is performed here.
final class CameraVendorWifiPhaseAdapter: CameraWifiHandoverEngine {
  typealias JoinHandler = @Sendable (CameraVendorWifiNetworkConfiguration) async throws -> Void
  typealias SSIDProvider = @Sendable () async -> String?
  typealias IPv4Provider = @Sendable () -> String?
  typealias InterfaceProvider = @Sendable () -> String?

  private let configurationProvider: @Sendable (CameraPairingResult) -> CameraVendorWifiNetworkConfiguration?
  private let joinHandler: JoinHandler
  private let currentSSIDProvider: SSIDProvider
  private let ipv4Provider: IPv4Provider
  private let interfaceProvider: InterfaceProvider

  /// The default handlers are the production camera Wi-Fi connector and the
  /// system interface probe. Injectable handlers keep the phase deterministic
  /// in tests without weakening the production evidence contract.
  init(
    configurationProvider: @escaping @Sendable (CameraPairingResult) -> CameraVendorWifiNetworkConfiguration?,
    join: @escaping JoinHandler = { configuration in
      try await CameraVendorCameraWifiConnector.join(configuration: configuration)
    },
    currentSSID: @escaping SSIDProvider = {
      await CameraVendorCameraWifiConnector.fetchCurrentSSID()
    },
    ipv4Address: @escaping IPv4Provider = {
      CameraVendorNetworkUtils.wifiIPv4Address()
    },
    interfaceName: @escaping InterfaceProvider = {
      CameraVendorNetworkUtils.wifiInterfaceSnapshot()?.name
    }
  ) {
    self.configurationProvider = configurationProvider
    self.joinHandler = join
    self.currentSSIDProvider = currentSSID
    self.ipv4Provider = ipv4Address
    self.interfaceProvider = interfaceName
  }

  func handover(pairing: CameraPairingResult, session: CameraRuntimeSessionIdentity) async throws -> CameraWifiHandoverResult {
    guard pairing.session == session else {
      throw CameraStageFailure(stage: .networkJoin, code: "pairing-session-mismatch", retryOwner: .wifiHandover, session: session)
    }
    guard let configuration = configurationProvider(pairing), !configuration.ssid.isEmpty else {
      throw CameraStageFailure(stage: .networkJoin, code: "wifi-credential-missing", retryOwner: .wifiHandover, session: session)
    }
    do {
      try await joinHandler(configuration)
      guard let currentSSID = await currentSSIDProvider(), currentSSID == configuration.ssid else {
        throw CameraStageFailure(stage: .networkJoin, code: "wifi-ssid-not-confirmed", retryOwner: .wifiHandover, session: session)
      }
      let ip = ipv4Provider()
      guard let ip, CameraVendorNetworkUtils.isUsableWifiIPv4Address(ip) else {
        throw CameraStageFailure(stage: .networkJoin, code: "camera-ip-not-confirmed", retryOwner: .wifiHandover, session: session)
      }
      guard let interfaceName = interfaceProvider(), !interfaceName.isEmpty else {
        throw CameraStageFailure(stage: .networkJoin, code: "wifi-interface-not-confirmed", retryOwner: .wifiHandover, session: session)
      }
      var evidence = [
        CameraStageEvidence(key: "wifi-associated-\(configuration.ssid)", source: .wifiAssociation),
        CameraStageEvidence(key: "camera-ip-\(ip)", source: .networkProbe),
        CameraStageEvidence(key: "wifi-interface-\(interfaceName)", source: .networkProbe),
      ]
      if let bssid = configuration.bssid, !bssid.isEmpty {
        evidence.insert(
          CameraStageEvidence(
            key: "wifi-target-bssid-\(bssid)",
            source: .wifiAssociation,
            value: Data(bssid.utf8)
          ),
          at: 1
        )
      }
      return CameraWifiHandoverResult(
        session: session,
        networkInterface: interfaceName,
        cameraIPv4: ip,
        bssid: configuration.bssid,
        evidence: evidence
      )
    } catch is CancellationError { throw CancellationError() }
    catch let failure as CameraStageFailure {
      throw failure
    } catch {
      throw CameraStageFailure(stage: .networkJoin, code: "wifi-handover-failed", retryOwner: .wifiHandover, session: session)
    }
  }
}
