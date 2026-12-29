import Foundation

/// Adapter for the physical PTP open phase.  The adapter deliberately accepts
/// a real Fujifilm protocol operation as a closure.  This keeps the generic
/// coordinator independent from the legacy loader while ensuring that a
/// missing physical implementation fails explicitly.
final class CameraVendorPtpPhaseAdapter: CameraPtpSessionEngine {
  typealias OpenHandler = @Sendable (
    CameraWifiHandoverResult,
    CameraRuntimeSessionIdentity
  ) async throws -> FujifilmCameraSession

  private let openHandler: OpenHandler

  init(openHandler: @escaping OpenHandler) {
    self.openHandler = openHandler
  }

  func open(
    handover: CameraWifiHandoverResult,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraPtpSessionResult {
    guard handover.session == session else {
      throw CameraStageFailure(
        stage: .ptpOpen,
        code: "wifi-handover-session-mismatch",
        retryOwner: .ptpSession,
        session: session
      )
    }

    do {
      let physicalSession = try await openHandler(handover, session)
      var admitted = false
      defer {
        if !admitted { physicalSession.terminate(reason: "ptp-admission-rejected") }
      }
      try Task.checkCancellation()
      guard physicalSession.runtimeIdentity == session, physicalSession.terminationState == .active else {
        throw CameraStageFailure(
          stage: .ptpOpen,
          code: "ptp-runtime-identity-mismatch",
          retryOwner: .ptpSession,
          session: session
        )
      }

      let evidence = physicalSession.terminalBarrierEvidence
        .filter { step, _ in
          step == .ptpTransportConnected ||
            step == .ptpInitAcknowledged ||
            step == .ptpSessionOpened
        }
        .flatMap { step, value -> [CameraStageEvidence] in
          switch value {
          case let .ptpTransportConnected(host, port):
            return [CameraStageEvidence(
              key: "ptp-transport-connected-\(host):\(port)",
              source: .ptpResponse,
              value: Data("\(host):\(port)".utf8)
            )]
          case let .ptpInitAcknowledged(strategy, connectionNumber, transport):
            var payload = "strategy=\(strategy.rawValue);transport=\(transport)"
            if let connectionNumber { payload += ";connection=\(connectionNumber)" }
            return [CameraStageEvidence(
              key: "ptp-init-ack-\(strategy.rawValue)",
              source: .ptpResponse,
              value: Data(payload.utf8)
            )]
          case let .ptpSessionOpened(sessionID):
            return [.ptpSessionOpened(sessionID, session: physicalSession.runtimeIdentity)]
          default:
            return []
          }
        }

      guard case .ptpTransportConnected? = physicalSession.terminalBarrierEvidence[.ptpTransportConnected],
            case .ptpInitAcknowledged? = physicalSession.terminalBarrierEvidence[.ptpInitAcknowledged],
            case let .ptpSessionOpened(id)? = physicalSession.terminalBarrierEvidence[.ptpSessionOpened],
            !id.isEmpty, id == physicalSession.sessionID else {
        throw CameraStageFailure(
          stage: .ptpOpen,
          code: "ptp-positive-evidence-missing",
          retryOwner: .ptpSession,
          session: session
        )
      }
      guard let connectionNumber = physicalSession.terminalBarrierEvidence.values
        .compactMap({ evidence -> UInt32? in
          guard case let .ptpInitAcknowledged(_, number, _) = evidence else { return nil }
          return number
        }).first else {
        throw CameraStageFailure(
          stage: .ptpOpen,
          code: "ptp-connection-number-missing",
          retryOwner: .ptpSession,
          session: session,
          evidence: evidence
        )
      }

      admitted = true
      return CameraPtpSessionResult(
        session: session,
        connectionNumber: connectionNumber,
        evidence: evidence
      )
    } catch is CancellationError { throw CancellationError() }
    catch let failure as CameraStageFailure {
      throw failure
    } catch {
      throw CameraStageFailure(
        stage: .ptpOpen,
        code: "ptp-open-failed",
        retryOwner: .ptpSession,
        session: session,
        evidence: []
      )
    }
  }
}
