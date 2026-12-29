import Foundation

enum IOSCameraRememberedGalleryEntryDecision: Equatable {
  case blockedByCleanup
  case ignoreUntilUserApproval
  case ignoreBecauseInFlight
  case proceed
}

enum IOSCameraRememberedGalleryEntryGate {
  static func evaluate(
    hasSystemCleanupBlock: Bool,
    hasUserApproval: Bool,
    hasInFlightAttempt: Bool
  ) -> IOSCameraRememberedGalleryEntryDecision {
    if hasSystemCleanupBlock {
      return .blockedByCleanup
    }
    if !hasUserApproval {
      return .ignoreUntilUserApproval
    }
    if hasInFlightAttempt {
      return .ignoreBecauseInFlight
    }
    // Reconnect BLE to refresh official credentials even if an earlier attempt
    // left an incomplete record. Wi-Fi authorization is checked after the read.
    return .proceed
  }
}
