import Foundation

/// The single production entry point for the phase-oriented connection stack.
///
/// This type deliberately exposes only the typed coordinator result. It does
/// not construct or delegate to the legacy cross-phase owner. Callers that
/// still need a gallery-specific session must adapt this result at their
/// boundary. A missing phase adapter is surfaced by the coordinator as a
/// typed failure, so the facade cannot report a false connection success.
actor CameraProductionConnectionFacade {
  private let coordinator: any CameraConnectionEngine

  init(coordinator: any CameraConnectionEngine) {
    self.coordinator = coordinator
  }

  func connect(
    intent: CameraConnectionIntent,
    initialFacts: CameraRuntimeFacts
  ) async throws -> CameraConnectionResult {
    try await coordinator.connect(intent: intent, initialFacts: initialFacts)
  }

  func beginPairing(cameraID: UUID) async throws {
    try await coordinator.beginPairing(cameraID: cameraID)
  }

  func confirmPairing() async throws -> CameraPairingResult {
    try await coordinator.confirmPairing()
  }

  func cancelPairing() async {
    await coordinator.cancelPairing()
  }
}

/// Dependency bundle used by the application composition root. Keeping the
/// phase engines explicit prevents a caller from accidentally wiring the old
/// cross-phase orchestrator back into the production path.
struct CameraProductionConnectionDependencies {
  let registry: CameraCompatibilityRegistry
  let probeEngine: any CameraProtocolProbeEngine
  let pairingExecutor: any CameraPairingStrategyExecutor
  let wifiEngine: any CameraWifiHandoverEngine
  let ptpEngine: any CameraPtpSessionEngine
  let activationEngine: (any CameraTransferActivationEngine)?
  let freshPairingEngine: (any CameraFreshPairingEngine)?
  let runtimeStateStore: CameraRuntimeStateStore

  init(
    registry: CameraCompatibilityRegistry,
    probeEngine: any CameraProtocolProbeEngine,
    pairingExecutor: any CameraPairingStrategyExecutor,
    wifiEngine: any CameraWifiHandoverEngine,
    ptpEngine: any CameraPtpSessionEngine,
    activationEngine: (any CameraTransferActivationEngine)? = nil,
    freshPairingEngine: (any CameraFreshPairingEngine)? = nil,
    runtimeStateStore: CameraRuntimeStateStore = CameraRuntimeStateStore()
  ) {
    self.registry = registry
    self.probeEngine = probeEngine
    self.pairingExecutor = pairingExecutor
    self.wifiEngine = wifiEngine
    self.ptpEngine = ptpEngine
    self.activationEngine = activationEngine
    self.freshPairingEngine = freshPairingEngine
    self.runtimeStateStore = runtimeStateStore
  }

  func makeFacade() -> CameraProductionConnectionFacade {
    let coordinator = CameraConnectionCoordinator(
      registry: registry,
      probeEngine: probeEngine,
      pairingExecutor: pairingExecutor,
      activationEngine: activationEngine,
      wifiEngine: wifiEngine,
      ptpEngine: ptpEngine,
      freshPairingEngine: freshPairingEngine,
      runtimeStateStore: runtimeStateStore
    )
    return CameraProductionConnectionFacade(coordinator: coordinator)
  }

  func makePairingFacade() -> CameraProductionConnectionFacade {
    guard let freshPairingEngine else {
      preconditionFailure("A fresh pairing engine is required")
    }
    return CameraProductionConnectionFacade(
      coordinator: CameraConnectionCoordinator(freshPairingEngine: freshPairingEngine)
    )
  }
}
