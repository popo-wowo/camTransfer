import Foundation

/// Adapts the CoreBluetooth pairing wire implementation to the production
/// pairing lifecycle owned by CameraConnectionCoordinator. This type owns no
/// Wi-Fi, PTP, Gallery, or download policy.
@MainActor
final class FujifilmPairingEngine: CameraFreshPairingEngine, @unchecked Sendable {
  private let transport: any CameraBleTransport
  private var registration: CameraRegistrationAttempt?

  init(transport: any CameraBleTransport) {
    self.transport = transport
  }

  var peripheralID: UUID? {
    registration?.peripheralID
  }

  func beginPairing(cameraID: UUID) async throws {
    guard registration == nil else {
      throw IOSCameraConnectionIssue(step: .pairingConfirmation, reason: "正在确认配对")
    }
    registration = CameraRegistrationAttempt(peripheralID: cameraID)
    transport.beginPairingWire(cameraID: cameraID)
  }

  func confirmPairing() async throws -> CameraPairingResult {
    guard let registration else { throw CancellationError() }
    let iosResult = try await registration.confirm {
      self.transport.confirmPairingWire()
    }
    let peripheralID = registration.peripheralID
    guard let facts = transport.runtimeFacts(for: peripheralID) else {
      throw CameraStageFailure(
        stage: .pairing,
        code: "pairing-runtime-facts-missing",
        retryOwner: .pairing,
        session: CameraRuntimeSessionIdentity(
          id: peripheralID.uuidString,
          generation: 0
        )
      )
    }
    self.registration = nil
    return CameraPairingResult(
      session: facts.session,
      facts: facts,
      evidence: [
        CameraStageEvidence(key: "pairing-confirmed", source: .bleNotification),
        CameraStageEvidence(key: "pairing-gatt-facts", source: .bleRead)
      ],
      pairingRecord: iosResult.record
    )
  }

  func finish(_ result: Result<IOSCameraPairingResult, Error>) {
    registration?.finish(result)
  }

  func cancelPairing() async {
    registration?.finish(.failure(CancellationError()))
    registration = nil
  }
}

/// Typed owner for a remembered-camera reconnect. The protocol-specific
/// reconnect primitive is injected by the composition root, but callers can
/// no longer invoke it as an unowned Loader closure.
final class FujifilmRememberedPairingEngine: CameraPairingStrategyExecutor, @unchecked Sendable {
  typealias Handler = @Sendable (
    CameraConnectionPlanDecision,
    CameraRuntimeSessionIdentity
  ) async throws -> CameraPairingResult

  private let handler: Handler
  private let transport: (any CameraBleTransport)?

  init(handler: @escaping Handler) {
    self.handler = handler
    self.transport = nil
  }

  init(transport: any CameraBleTransport) {
    self.handler = { _, _ in
      throw CameraStageFailure(
        stage: .pairing,
        code: "remembered-pairing-handler-missing",
        retryOwner: .pairing,
        session: CameraRuntimeSessionIdentity(id: "unknown", generation: 0)
      )
    }
    self.transport = transport
  }

  /// Typed production entry point for remembered reconnect. The Bridge only
  /// composes this owner and never reaches into the concrete BLE transport.
  @discardableResult
  @MainActor
  func beginRememberedConnection(
    peripheralID: UUID,
    activationResolver: @escaping (CameraCompatibilityFacts) throws -> ActivationStrategyDefinition,
    onBleReady: @escaping (CameraVendorConnectionSummary) -> Void,
    onFailure: @escaping (IOSCameraConnectionIssue) -> Void
  ) -> Bool {
    guard let transport else { return false }
    return transport.beginRememberedConnection(
      peripheralID: peripheralID,
      activationResolver: activationResolver,
      onBleReady: onBleReady,
      onFailure: onFailure
    )
  }

  func pair(
    plan: CameraConnectionPlanDecision,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraPairingResult {
    let result = try await handler(plan, session)
    guard result.session == session, result.facts.session == session else {
      throw CameraStageFailure(
        stage: .pairing,
        code: "remembered-pairing-session-mismatch",
        retryOwner: .pairing,
        session: session
      )
    }
    return result
  }
}
