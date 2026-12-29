import Foundation

/// Owns the BLE-side transfer activation exchange. It deliberately does not
/// start Wi-Fi or PTP. The transport supplies only the acknowledged activation
/// result, and this engine enforces session lineage and stage evidence before
/// handing control back to the connection coordinator.
final class FujifilmActivationEngine: CameraTransferActivationEngine {
  typealias Handler = @Sendable (CameraPairingResult, CameraRuntimeSessionIdentity) async throws -> CameraTransferActivationResult
  private let transport: (any CameraBleTransport)?
  private let handler: Handler?

  init(transport: any CameraBleTransport) {
    self.transport = transport
    self.handler = nil
  }

  /// Composition-root hook used while the gallery loader also performs the
  /// transfer-authorisation command. The activation policy and evidence
  /// validation remain in this engine, while the loader supplies only the
  /// protocol-specific command closure.
  init(handler: @escaping Handler) {
    self.transport = nil
    self.handler = handler
  }

  func activate(
    pairing: CameraPairingResult,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraTransferActivationResult {
    guard pairing.session == session else {
      throw CameraStageFailure(
        stage: .wifiActivation,
        code: "pairing-session-mismatch",
        retryOwner: .wifiHandover,
        session: session
      )
    }
    if let handler {
      let result = try await handler(pairing, session)
      return try validate(result, for: session)
    }
    return try await activate(session: session)
  }

  /// Production remembered-camera path. The pairing phase has already
  /// published the same session lineage, so no stale peripheral identity can
  /// be selected here.
  func activate(session: CameraRuntimeSessionIdentity) async throws -> CameraTransferActivationResult {
    guard let peripheralID = UUID(uuidString: session.id) else {
      throw CameraStageFailure(
        stage: .wifiActivation,
        code: "activation-peripheral-id-invalid",
        retryOwner: .wifiHandover,
        session: session
      )
    }
    guard let transport else {
      throw CameraStageFailure(
        stage: .wifiActivation,
        code: "activation-transport-missing",
        retryOwner: .wifiHandover,
        session: session
      )
    }
    let result = try await transport.waitForTransferActivation(
      peripheralID: peripheralID,
      session: session
    )
    return try validate(result, for: session)
  }

  private func validate(
    _ result: CameraTransferActivationResult,
    for session: CameraRuntimeSessionIdentity
  ) throws -> CameraTransferActivationResult {
    guard result.session == session else {
      throw CameraStageFailure(
        stage: .wifiActivation,
        code: "activation-session-mismatch",
        retryOwner: .wifiHandover,
        session: session
      )
    }
    let evidenceKeys = Set(result.evidence.map(\.key))
    guard evidenceKeys.contains("activation-acknowledged"),
          evidenceKeys.contains("camera-wifi-ready") else {
      throw CameraStageFailure(
        stage: .wifiActivation,
        code: "activation-evidence-invalid",
        retryOwner: .wifiHandover,
        session: session
      )
    }
    return result
  }
}
