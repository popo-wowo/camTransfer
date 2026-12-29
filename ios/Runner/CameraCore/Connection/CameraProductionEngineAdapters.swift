import Foundation

/// Boundary for migrating the physical connection without pretending that an
/// old orchestrator is a new engine. Each phase must be supplied by a real
/// adapter. Missing phases fail explicitly and preserve their owner/stage.
enum CameraProductionEngineAdapterError: Error, Equatable {
  case unavailable(CameraConnectionStage)
}

final class CameraProductionEngineAdapters: CameraProtocolProbeEngine,
  CameraPairingStrategyExecutor, CameraWifiHandoverEngine, CameraPtpSessionEngine {
  typealias Probe = @Sendable (CameraRuntimeFacts, CameraCompatibilityRegistry) async throws -> CameraProtocolProbeResult
  typealias Pair = @Sendable (CameraConnectionPlanDecision, CameraRuntimeSessionIdentity) async throws -> CameraPairingResult
  typealias Handover = @Sendable (CameraPairingResult, CameraRuntimeSessionIdentity) async throws -> CameraWifiHandoverResult
  typealias PtpOpen = @Sendable (CameraWifiHandoverResult, CameraRuntimeSessionIdentity) async throws -> CameraPtpSessionResult

  private let probeHandler: Probe
  private let pairHandler: Pair?
  private let handoverHandler: Handover?
  private let ptpHandler: PtpOpen?

  init(
    probe: @escaping Probe,
    pair: Pair? = nil,
    handover: Handover? = nil,
    ptpOpen: PtpOpen? = nil
  ) {
    self.probeHandler = probe
    self.pairHandler = pair
    self.handoverHandler = handover
    self.ptpHandler = ptpOpen
  }

  static let productionProbeOnly = CameraProductionEngineAdapters(
    probe: { facts, registry in
      let decision = CameraConnectionPlanResolver.resolve(
        protocolFacts: facts.protocolFacts,
        registry: registry,
        revising: CameraConnectionPlanVersion(
          id: CameraConnectionPlanID(rawValue: "runtime-\(facts.session.id)"),
          revision: 0
        )
      )
      let pairingState: CameraCapabilityState = decision.plan.pairingStrategy == .unsupported ? .unsupported : .supported
      let assessment = CameraCapabilityAssessment(
        capability: .blePairing,
        state: pairingState,
        evidenceStatus: facts.rawFacts.contains(where: { $0.source == .gattDiscovery }) ? .verified : .candidate,
        evidenceKeys: facts.rawFacts.filter { $0.source == .gattDiscovery }.map(\.key)
      )
      return CameraProtocolProbeResult(
        facts: facts,
        capabilities: CameraCapabilitySnapshot(session: facts.session, assessments: [.blePairing: assessment]),
        plan: decision
      )
    }
  )

  func probe(facts: CameraRuntimeFacts, registry: CameraCompatibilityRegistry) async throws -> CameraProtocolProbeResult {
    try await probeHandler(facts, registry)
  }

  func pair(plan: CameraConnectionPlanDecision, session: CameraRuntimeSessionIdentity) async throws -> CameraPairingResult {
    guard let pairHandler else { throw unavailable(.pairing, session: session) }
    return try await pairHandler(plan, session)
  }

  func handover(pairing: CameraPairingResult, session: CameraRuntimeSessionIdentity) async throws -> CameraWifiHandoverResult {
    guard let handoverHandler else { throw unavailable(.networkJoin, session: session) }
    return try await handoverHandler(pairing, session)
  }

  func open(handover: CameraWifiHandoverResult, session: CameraRuntimeSessionIdentity) async throws -> CameraPtpSessionResult {
    guard let ptpHandler else { throw unavailable(.ptpOpen, session: session) }
    return try await ptpHandler(handover, session)
  }

  private func unavailable(_ stage: CameraConnectionStage, session: CameraRuntimeSessionIdentity) -> CameraStageFailure {
    CameraStageFailure(stage: stage, code: "production-engine-not-adapted", retryOwner: .none, session: session)
  }
}
