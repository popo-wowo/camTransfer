import Darwin
import Foundation
import NetworkExtension

struct CameraVendorWifiNetworkConfiguration: Codable, Equatable {
  let ssid: String
  let passphrase: String
  let isHidden: Bool
  let bssid: String?

  init(
    ssid: String,
    passphrase: String,
    isHidden: Bool,
    bssid: String? = nil
  ) {
    self.ssid = ssid
    self.passphrase = passphrase
    self.isHidden = isHidden
    self.bssid = CameraVendorReferenceAppNetworkConfigDecoder.normalizedBSSID(from: bssid)
  }

  enum CodingKeys: String, CodingKey {
    case ssid
    case passphrase
    case isHidden
    case bssid
  }

  init(from decoder: Decoder) throws {
    let container = try decoder.container(keyedBy: CodingKeys.self)
    self.ssid = try container.decode(String.self, forKey: .ssid)
    self.passphrase = try container.decode(String.self, forKey: .passphrase)
    self.isHidden = try container.decode(Bool.self, forKey: .isHidden)
    self.bssid = CameraVendorReferenceAppNetworkConfigDecoder.normalizedBSSID(
      from: try container.decodeIfPresent(String.self, forKey: .bssid)
    )
  }
}

enum CameraVendorWifiHandoffCompletionPolicy {
  static func didCompleteWifiHandoff(
    hasConfirmedCameraNetwork: Bool,
    postJoinConfirmedCameraNetwork: Bool,
    didJoinWifiAutomatically: Bool,
    skippedAutoJoinBecauseManual: Bool,
    manualRecoveryNetworkEvidence: Bool,
    postJoinCameraPtpReachable: Bool,
    hasUsableWifiIPv4Address: Bool = false
  ) -> Bool {
    if skippedAutoJoinBecauseManual {
      return manualRecoveryNetworkEvidence && hasUsableWifiIPv4Address
    }
    if didJoinWifiAutomatically {
      return postJoinConfirmedCameraNetwork && hasUsableWifiIPv4Address
    }
    return (hasConfirmedCameraNetwork || postJoinConfirmedCameraNetwork) && hasUsableWifiIPv4Address
  }
}

enum CameraVendorWifiAssociationReadinessPolicy {
  static let maxWaitSeconds: TimeInterval = 8
  static let pollIntervalSeconds: TimeInterval = 0.25

  static func shouldWaitForCameraIPv4Address(
    didJoinWifiAutomatically: Bool,
    currentWifiIP: String?
  ) -> Bool {
    shouldWaitForCameraIPv4Address(
      didJoinWifiAutomatically: didJoinWifiAutomatically,
      hasConfirmedCameraNetwork: false,
      hasManualRecoveryNetworkEvidence: false,
      currentWifiIP: currentWifiIP,
      baselineWifiIP: nil,
      isCameraPtpReachable: false
    )
  }

  static func shouldWaitForCameraIPv4Address(
    didJoinWifiAutomatically: Bool,
    currentWifiIP: String?,
    baselineWifiIP: String?,
    isCameraPtpReachable: Bool
  ) -> Bool {
    shouldWaitForCameraIPv4Address(
      didJoinWifiAutomatically: didJoinWifiAutomatically,
      hasConfirmedCameraNetwork: false,
      hasManualRecoveryNetworkEvidence: false,
      currentWifiIP: currentWifiIP,
      baselineWifiIP: baselineWifiIP,
      isCameraPtpReachable: isCameraPtpReachable
    )
  }

  static func shouldWaitForCameraIPv4Address(
    didJoinWifiAutomatically: Bool,
    hasConfirmedCameraNetwork: Bool,
    hasManualRecoveryNetworkEvidence: Bool,
    currentWifiIP: String?,
    baselineWifiIP: String? = nil,
    isCameraPtpReachable: Bool = false
  ) -> Bool {
    let hasAssociationEvidence = didJoinWifiAutomatically
      || hasConfirmedCameraNetwork
      || hasManualRecoveryNetworkEvidence
    // The phone address is assigned by the camera AP and can vary between
    // cameras and firmware versions. A subnet prefix is not protocol
    // evidence. Also reject a usable address left over from the previous
    // network until the PTP endpoint proves the new association is live.
    guard hasAssociationEvidence else { return false }
    guard CameraVendorNetworkUtils.isUsableWifiIPv4Address(currentWifiIP) else {
      return true
    }
    if let baselineWifiIP, let currentWifiIP, baselineWifiIP == currentWifiIP {
      return !isCameraPtpReachable
    }
    return false
  }
}

enum CameraVendorWifiJoinDiagnostics {
  static let shouldRemoveExistingConfigurationBeforeJoin = false
  static let applyCallbackTimeoutSeconds: TimeInterval = 8
  static let applyCallbackTimeoutErrorDomain = "CameraVendorWifiApply"

  static func describeHotspotError(_ error: NSError) -> String {
    var message = "\(error.domain) code=\(error.code) \(error.localizedDescription)"
    guard error.domain == NEHotspotConfigurationErrorDomain,
          let hotspotError = NEHotspotConfigurationError(rawValue: error.code) else {
      return message
    }

    message += " | hotspot=\(label(for: hotspotError))"
    return message
  }

  static func isCancellation(_ error: Error) -> Bool {
    error is CancellationError
  }

  static func label(for error: NEHotspotConfigurationError) -> String {
    switch error {
    case .invalid:
      return "invalid"
    case .invalidSSID:
      return "invalidSSID"
    case .invalidWPAPassphrase:
      return "invalidWPAPassphrase"
    case .invalidWEPPassphrase:
      return "invalidWEPPassphrase"
    case .invalidEAPSettings:
      return "invalidEAPSettings"
    case .invalidHS20Settings:
      return "invalidHS20Settings"
    case .invalidHS20DomainName:
      return "invalidHS20DomainName"
    case .userDenied:
      return "userDenied"
    case .internal:
      return "internal"
    case .pending:
      return "pending"
    case .systemConfiguration:
      return "systemConfiguration"
    case .unknown:
      return "unknown"
    case .joinOnceNotSupported:
      return "joinOnceNotSupported"
    case .alreadyAssociated:
      return "alreadyAssociated"
    case .applicationIsNotInForeground:
      return "applicationIsNotInForeground"
    case .invalidSSIDPrefix:
      return "invalidSSIDPrefix"
    case .userUnauthorized:
      return "userUnauthorized"
    case .systemDenied:
      return "systemDenied"
    @unknown default:
      return "unrecognized"
    }
  }

  static func shouldContinueAssociationCheck(after error: NSError) -> Bool {
    if isApplyCallbackTimeout(error) {
      return true
    }

    guard error.domain == NEHotspotConfigurationErrorDomain else {
      return false
    }

    return error.code == NEHotspotConfigurationError.internal.rawValue
      || error.code == NEHotspotConfigurationError.pending.rawValue
      || error.code == NEHotspotConfigurationError.alreadyAssociated.rawValue
  }

  static func applyCallbackTimeoutError(ssid: String) -> NSError {
    NSError(
      domain: applyCallbackTimeoutErrorDomain,
      code: 1,
      userInfo: [
        NSLocalizedDescriptionKey:
          "等待系统 Wi-Fi 连接回调超时，继续确认当前是否已切换到 \(ssid)"
      ]
    )
  }

  static func isApplyCallbackTimeout(_ error: NSError) -> Bool {
    error.domain == applyCallbackTimeoutErrorDomain && error.code == 1
  }

  static func associationTimeout(after error: NSError?) -> TimeInterval {
    guard let error else { return 15 }
    return shouldContinueAssociationCheck(after: error) ? 15 : 15
  }

  static func shouldAllowUnverifiedAssociation(
    requested: Bool,
    targetSSID: String,
    currentSSID: String?
  ) -> Bool {
    guard requested else {
      return false
    }

    return CameraVendorWifiAssociationReadiness.isReadyToProceed(
      targetSSID: targetSSID,
      currentSSID: currentSSID,
      isCameraPtpReachable: false
    )
  }

}

enum CameraVendorWifiHandoffStabilizationPolicy {
  static let delayAfterSSIDAssociationSeconds: TimeInterval = 0
}

enum CameraVendorWifiAssociationReadiness {
  static func isReadyToProceed(
    targetSSID: String,
    currentSSID: String?,
    isCameraPtpReachable: Bool
  ) -> Bool {
    let normalizedTargetSSID = targetSSID.trimmingCharacters(in: .whitespacesAndNewlines)
    let normalizedCurrentSSID = currentSSID?
      .trimmingCharacters(in: .whitespacesAndNewlines)

    if normalizedCurrentSSID == normalizedTargetSSID {
      return true
    }

    // An IPv4 address alone cannot identify the target camera network. The
    // handover owner waits for the target SSID and then separately waits for
    // a usable IPv4 before opening the formal PTP socket.
    return false
  }
}

enum CameraVendorNetworkUtils {
  /// Returns the active Wi-Fi interface name together with its IPv4 address.
  ///
  /// iOS does not expose Android's `Network` object to a raw Darwin socket.
  /// The handover owner therefore records the interface that owns the proved
  /// Wi-Fi IPv4, and the PTP socket binds to that exact interface before
  /// connecting.  Cellular `pdp_ip*` and loopback interfaces are excluded.
  static func wifiInterfaceSnapshot() -> (name: String, ipv4: String)? {
    var ifaddr: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else { return nil }
    defer { freeifaddrs(ifaddr) }
    var fallback: (name: String, ipv4: String)?
    for ptr in sequence(first: firstAddr, next: { $0.pointee.ifa_next }) {
      guard let addr = ptr.pointee.ifa_addr,
            addr.pointee.sa_family == UInt8(AF_INET) else { continue }
      let name = String(cString: ptr.pointee.ifa_name)
      guard name.hasPrefix("en") else { continue }
      var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
      guard getnameinfo(
        addr,
        socklen_t(MemoryLayout<sockaddr_in>.size),
        &hostname,
        socklen_t(hostname.count),
        nil,
        0,
        NI_NUMERICHOST
      ) == 0 else { continue }
      let ip = String(cString: hostname)
      guard isUsableWifiIPv4Address(ip) else { continue }
      let result = (name: name, ipv4: ip)
      if name == "en0" { return result }
      fallback = fallback ?? result
    }
    return fallback
  }

  /// Returns the IPv4 address of the WiFi (en0) interface, or nil.
  static func wifiIPv4Address() -> String? {
    wifiInterfaceSnapshot()?.ipv4
  }

  /// A camera AP can assign an address from a different private subnet on
  /// another model or firmware. Readiness must not encode one subnet prefix.
  static func isUsableWifiIPv4Address(_ ip: String?) -> Bool {
    guard let ip, !ip.isEmpty else { return false }
    var address = in_addr()
    guard inet_pton(AF_INET, ip, &address) == 1 else { return false }
    let hostOrder = UInt32(bigEndian: address.s_addr)
    let first = (hostOrder >> 24) & 0xFF
    let second = (hostOrder >> 16) & 0xFF
    let third = (hostOrder >> 8) & 0xFF
    let fourth = hostOrder & 0xFF
    if first == 0 || first == 127 || first >= 224 { return false }
    if first == 169 && second == 254 { return false }
    if first == 192 && second == 0 && (third == 0 || third == 2) { return false }
    if first == 198 && second == 51 && third == 100 { return false }
    if first == 203 && second == 0 && third == 113 { return false }
    if first == 255 && second == 255 && third == 255 && fourth == 255 { return false }
    return true
  }
}

enum CameraVendorManualWifiReadinessPolicy {
  static let maxWaitSeconds: TimeInterval = 14
  static let pollIntervalSeconds: TimeInterval = 1
}

final class CameraVendorWifiApplyContinuationGate: @unchecked Sendable {
  private let lock = NSLock()
  private var didResume = false

  func resumeIfNeeded(
    _ continuation: CheckedContinuation<NSError?, Never>,
    returning value: NSError?
  ) -> Bool {
    lock.lock()
    if didResume {
      lock.unlock()
      return false
    }
    didResume = true
    lock.unlock()
    continuation.resume(returning: value)
    return true
  }
}
