import Foundation
import CoreBluetooth

/// Result of a silent BLE pairing validity probe performed on app launch.
enum CameraVendorPairingProbeResult: Equatable {
  /// Reachable over BLE. Registration is checked during the main connection.
  case online
  /// iOS explicitly reported that the peer removed its pairing information.
  case pairingInvalid(reason: String)
  /// Camera not discovered within timeout. May be powered off or out of range.
  case offline
  /// The probe could not obtain the validation service/characteristic or an
  /// otherwise conclusive encrypted-link result. This is not evidence of an
  /// invalid saved pairing record.
  case inconclusive(reason: String)
  /// iOS Bluetooth is not powered on.
  case bluetoothOff
}

/// Policy for the silent pairing probe on app launch.
enum CameraVendorPairingProbePolicy {
  /// Maximum seconds to wait for BLE connect + service discovery + characteristic read.
  static let timeoutSeconds: TimeInterval = 12

  /// Whether to use `retrievePeripherals` before scanning.
  /// This is faster (no scan needed) but only works if iOS still has the peripheral cached.
  static let shouldTrySystemRetrieveFirst = true

  /// Generic Access / Device Name is an optional reachability probe.
  /// CoreBluetooth may omit it. A read does not prove a valid camera registration.
  static let validationServiceUUID = CBUUID(string: "1800")
  static let validationCharacteristicUUID = CBUUID(string: "2A00")

  static func isPairingInvalidError(_ error: Error) -> Bool {
    let nsError = error as NSError
    // ATT authentication/encryption failures also occur while iOS is establishing
    // the encrypted link. They do not prove that a saved bond was removed.
    return nsError.domain == CBErrorDomain
      && nsError.code == CBError.peerRemovedPairingInformation.rawValue
  }

  static func isConnectionFailurePairingInvalid(_ error: Error?) -> Bool {
    guard let error else { return false }
    return isPairingInvalidError(error)
  }
}

/// Tracks the state of a silent pairing probe.
/// This is separate from the main connection flow to avoid interference.
enum CameraVendorPairingProbeState: Equatable {
  case idle
  case scanning(peripheralID: UUID)
  case connecting(peripheralID: UUID)
  case discoveringServices(peripheralID: UUID)
  case readingCharacteristic(peripheralID: UUID)
  case preconnected(peripheralID: UUID)
  case tearingDown(peripheralID: UUID, result: CameraVendorPairingProbeResult)
  case completed(CameraVendorPairingProbeResult)

  var isActive: Bool {
    switch self {
    case .idle, .preconnected, .completed: return false
    case .scanning, .connecting, .discoveringServices, .readingCharacteristic, .tearingDown:
      return true
    }
  }

  var preconnectedPeripheralID: UUID? {
    if case .preconnected(let id) = self { return id }
    return nil
  }

  var targetPeripheralID: UUID? {
    switch self {
    case .scanning(let id), .connecting(let id),
         .discoveringServices(let id), .readingCharacteristic(let id),
         .preconnected(let id), .tearingDown(let id, _):
      return id
    case .idle, .completed:
      return nil
    }
  }
}
