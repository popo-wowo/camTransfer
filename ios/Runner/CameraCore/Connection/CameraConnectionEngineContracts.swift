import Foundation

struct CameraConnectionIntent: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let rememberedEndpoint: Bool

  init(session: CameraRuntimeSessionIdentity, rememberedEndpoint: Bool = false) {
    self.session = session
    self.rememberedEndpoint = rememberedEndpoint
  }
}

struct CameraProtocolProbeResult: Codable, Equatable {
  let facts: CameraRuntimeFacts
  let capabilities: CameraCapabilitySnapshot
  let plan: CameraConnectionPlanDecision
}

struct CameraPairingResult: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let facts: CameraRuntimeFacts
  let evidence: [CameraStageEvidence]
  let pairingRecord: IOSCameraPairingRecord?

  init(
    session: CameraRuntimeSessionIdentity,
    facts: CameraRuntimeFacts,
    evidence: [CameraStageEvidence],
    pairingRecord: IOSCameraPairingRecord? = nil
  ) {
    self.session = session
    self.facts = facts
    self.evidence = evidence
    self.pairingRecord = pairingRecord
  }
}

struct CameraTransferActivationResult: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let wifiCredential: CameraVendorWifiCredentialSnapshot?
  let evidence: [CameraStageEvidence]
}

/// The only BLE primitives exposed to the connection engines. Concrete
/// CoreBluetooth ownership stays in the platform transport implementation.
/// Pairing and activation policy must remain in their respective engines.
@MainActor
protocol CameraBleTransport: AnyObject {
  func beginPairingWire(cameraID: UUID)
  func confirmPairingWire()
  func runtimeFacts(for peripheralID: UUID) -> CameraRuntimeFacts?
  /// Starts the remembered-camera BLE reconnect lifecycle. The transport owns
  /// CoreBluetooth callbacks and wire ordering, while the pairing engine owns
  /// the production pairing stage and its typed callbacks.
  @discardableResult
  func beginRememberedConnection(
    peripheralID: UUID,
    activationResolver: @escaping (CameraCompatibilityFacts) throws -> ActivationStrategyDefinition,
    onBleReady: @escaping (CameraVendorConnectionSummary) -> Void,
    onFailure: @escaping (IOSCameraConnectionIssue) -> Void
  ) -> Bool
  /// Runs only the activation write/acknowledgement exchange after a current
  /// BLE session has been verified. Wi-Fi association and PTP remain outside
  /// this transport boundary.
  func waitForTransferActivation(
    peripheralID: UUID,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraTransferActivationResult
}

struct CameraVendorWifiCredentialSnapshot: Codable, Equatable {
  let ssid: String
}

protocol CameraTransferActivationEngine {
  func activate(
    pairing: CameraPairingResult,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraTransferActivationResult
}

struct CameraWifiHandoverResult: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let networkInterface: String
  let cameraIPv4: String
  let bssid: String?
  let evidence: [CameraStageEvidence]

  init(
    session: CameraRuntimeSessionIdentity,
    networkInterface: String,
    cameraIPv4: String,
    bssid: String? = nil,
    evidence: [CameraStageEvidence]
  ) {
    self.session = session
    self.networkInterface = networkInterface
    self.cameraIPv4 = cameraIPv4
    self.bssid = bssid
    self.evidence = evidence
  }
}

struct CameraPtpSessionResult: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let connectionNumber: UInt32
  let evidence: [CameraStageEvidence]
}

struct CameraConnectionResult: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let facts: CameraRuntimeFacts
  let capabilities: CameraCapabilitySnapshot
  let plan: CameraConnectionPlanDecision
  let pairing: CameraPairingResult
  let handover: CameraWifiHandoverResult
  let ptp: CameraPtpSessionResult
}

enum CameraGalleryOperation: String, Codable, Equatable {
  case enumerate
  case requestThumbnail
  case requestOriginal
}

struct CameraPtpOperationPlan: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let operation: CameraGalleryOperation
  let transport: CameraPtpTransport?
  let strategyID: String
  let capability: CameraCapabilityAssessment
}

protocol CameraProtocolProbeEngine {
  func probe(
    facts: CameraRuntimeFacts,
    registry: CameraCompatibilityRegistry
  ) async throws -> CameraProtocolProbeResult
}

protocol CameraPairingStrategyExecutor {
  func pair(
    plan: CameraConnectionPlanDecision,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraPairingResult
}

protocol CameraWifiHandoverEngine {
  func handover(
    pairing: CameraPairingResult,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraWifiHandoverResult
}

protocol CameraPtpSessionEngine {
  func open(
    handover: CameraWifiHandoverResult,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraPtpSessionResult
}

protocol CameraPtpOperationPlanner {
  func plan(
    operation: CameraGalleryOperation,
    session: CameraRuntimeSessionIdentity,
    capabilities: CameraCapabilitySnapshot,
    protocolFacts: CameraProtocolFacts
  ) throws -> CameraPtpOperationPlan
}

protocol CameraConnectionEngine {
  func connect(
    intent: CameraConnectionIntent,
    initialFacts: CameraRuntimeFacts
  ) async throws -> CameraConnectionResult
  func beginPairing(cameraID: UUID) async throws
  func confirmPairing() async throws -> CameraPairingResult
  func cancelPairing() async
}

protocol CameraFreshPairingEngine: AnyObject, Sendable {
  func beginPairing(cameraID: UUID) async throws
  func confirmPairing() async throws -> CameraPairingResult
  func cancelPairing() async
}

/// Runs the connection stages using injected protocol engines. Each engine owns
/// its protocol acknowledgement, retry, and resource cleanup rules.
actor CameraConnectionCoordinator: CameraConnectionEngine {
  private let registry: CameraCompatibilityRegistry?
  private let probeEngine: (any CameraProtocolProbeEngine)?
  private let pairingExecutor: (any CameraPairingStrategyExecutor)?
  private let activationEngine: (any CameraTransferActivationEngine)?
  private let wifiEngine: (any CameraWifiHandoverEngine)?
  private let ptpEngine: (any CameraPtpSessionEngine)?
  private let freshPairingEngine: (any CameraFreshPairingEngine)?
  private let runtimeStateStore: CameraRuntimeStateStore
  private let factsStore: CameraRuntimeFactsStore
  private let evidenceStore: CameraStageEvidenceStore
  private var activeAttempt: CameraRuntimeSessionIdentity?
  private var pairingInProgress = false

  init(
    registry: CameraCompatibilityRegistry,
    probeEngine: any CameraProtocolProbeEngine,
    pairingExecutor: any CameraPairingStrategyExecutor,
    activationEngine: (any CameraTransferActivationEngine)? = nil,
    wifiEngine: any CameraWifiHandoverEngine,
    ptpEngine: any CameraPtpSessionEngine,
    freshPairingEngine: (any CameraFreshPairingEngine)? = nil,
    runtimeStateStore: CameraRuntimeStateStore = CameraRuntimeStateStore()
  ) {
    self.registry = registry
    self.probeEngine = probeEngine
    self.pairingExecutor = pairingExecutor
    self.activationEngine = activationEngine
    self.wifiEngine = wifiEngine
    self.ptpEngine = ptpEngine
    self.freshPairingEngine = freshPairingEngine
    self.runtimeStateStore = runtimeStateStore
    self.factsStore = runtimeStateStore.facts
    self.evidenceStore = runtimeStateStore.evidence
  }

  init(freshPairingEngine: any CameraFreshPairingEngine) {
    registry = nil
    probeEngine = nil
    pairingExecutor = nil
    activationEngine = nil
    wifiEngine = nil
    ptpEngine = nil
    self.freshPairingEngine = freshPairingEngine
    runtimeStateStore = CameraRuntimeStateStore()
    factsStore = runtimeStateStore.facts
    evidenceStore = runtimeStateStore.evidence
  }

  func beginPairing(cameraID: UUID) async throws {
    guard let freshPairingEngine else {
      throw failure(.pairing, "fresh-pairing-engine-missing", CameraRuntimeSessionIdentity(id: cameraID.uuidString, generation: 0))
    }
    guard !pairingInProgress else {
      throw failure(.pairing, "pairing-in-progress", CameraRuntimeSessionIdentity(id: cameraID.uuidString, generation: 0))
    }
    pairingInProgress = true
    do {
      try await freshPairingEngine.beginPairing(cameraID: cameraID)
    } catch {
      pairingInProgress = false
      throw error
    }
  }

  func confirmPairing() async throws -> CameraPairingResult {
    guard let freshPairingEngine else {
      throw failure(.pairing, "fresh-pairing-engine-missing", CameraRuntimeSessionIdentity(id: "unknown", generation: 0))
    }
    guard pairingInProgress else {
      throw failure(.pairing, "pairing-not-started", CameraRuntimeSessionIdentity(id: "unknown", generation: 0))
    }
    defer { pairingInProgress = false }
    let result = try await freshPairingEngine.confirmPairing()
    try requireEvidence(result.evidence, at: .pairing, session: result.session)
    return result
  }

  func cancelPairing() async {
    pairingInProgress = false
    await freshPairingEngine?.cancelPairing()
  }

  func connect(
    intent: CameraConnectionIntent,
    initialFacts: CameraRuntimeFacts
  ) async throws -> CameraConnectionResult {
    guard let registry, let probeEngine, let pairingExecutor, let wifiEngine, let ptpEngine else {
      throw failure(.protocolProbe, "connection-phase-engines-missing", intent.session)
    }
    let session = intent.session
    try requireCurrentSession(initialFacts.session, session, stage: .protocolProbe)
    guard activeAttempt == nil else {
      throw failure(.protocolProbe, "connection-in-progress", session)
    }

    activeAttempt = session
    defer { activeAttempt = nil }

    let probe = try await execute(.protocolProbe, session: session) {
      try await probeEngine.probe(facts: initialFacts, registry: registry)
    }
    try requireCurrentSession(probe.facts.session, session, stage: .protocolProbe)
    try requireCurrentSession(probe.capabilities.session, session, stage: .protocolProbe)
    guard probe.plan.plan.protocolFacts == probe.facts.protocolFacts else {
      throw failure(.protocolProbe, "plan-facts-mismatch", session)
    }
    let pairing = probe.capabilities.assessment(for: .blePairing)
    let preGattRememberedPlan = intent.rememberedEndpoint && probe.plan.plan.supportStatus != .unsupported
    guard (probe.plan.confidence == .verified || preGattRememberedPlan),
          (probe.plan.plan.supportStatus == .verified || preGattRememberedPlan),
          probe.plan.plan.pairingStrategy != .unsupported,
          (probe.plan.plan.activationStrategy != .unsupported || preGattRememberedPlan),
          (probe.plan.plan.ptpInitStrategy != .unsupported || preGattRememberedPlan),
          pairing.capability == .blePairing,
          (pairing.permitsSideEffects || (preGattRememberedPlan && pairing.state == .supported)) else {
      throw failure(.protocolProbe, "connection-strategy-unavailable", session)
    }

    try await factsStore.install(probe.facts)
    try await runtimeStateStore.capabilities.install(probe.capabilities)
    let paired = try await execute(.pairing, session: session) {
      try await pairingExecutor.pair(plan: probe.plan, session: session)
    }
    try requireCurrentSession(paired.session, session, stage: .pairing)
    try requireCurrentSession(paired.facts.session, session, stage: .pairing)
    try requireEvidence(paired.evidence, at: .pairing, session: session)
    try await factsStore.install(paired.facts)
    for evidence in paired.evidence {
      await evidenceStore.append(evidence, session: session, stage: CameraConnectionStage.pairing.rawValue)
    }

    if let activationEngine {
      let activation = try await execute(.wifiActivation, session: session) {
        try await activationEngine.activate(pairing: paired, session: session)
      }
      try requireCurrentSession(activation.session, session, stage: .wifiActivation)
      try requireEvidence(activation.evidence, at: .wifiActivation, session: session)
      for evidence in activation.evidence {
        await evidenceStore.append(evidence, session: session, stage: CameraConnectionStage.wifiActivation.rawValue)
      }
    }

    let handover = try await execute(.networkJoin, session: session) {
      try await wifiEngine.handover(pairing: paired, session: session)
    }
    try requireCurrentSession(handover.session, session, stage: .networkJoin)
    try requireEvidence(handover.evidence, at: .networkJoin, session: session)
    for evidence in handover.evidence {
      await evidenceStore.append(evidence, session: session, stage: CameraConnectionStage.networkJoin.rawValue)
    }

    let ptp = try await execute(.ptpOpen, session: session) {
      try await ptpEngine.open(handover: handover, session: session)
    }
    try requireCurrentSession(ptp.session, session, stage: .ptpOpen)
    try requireEvidence(ptp.evidence, at: .ptpOpen, session: session)
    for evidence in ptp.evidence {
      await evidenceStore.append(evidence, session: session, stage: CameraConnectionStage.ptpOpen.rawValue)
    }

    var assessments = probe.capabilities.assessments
    for (capability, evidence) in [(CameraCapability.blePairing, paired.evidence),
                                    (.wifiHandover, handover.evidence), (.ptpSession, ptp.evidence)] {
      assessments[capability] = CameraCapabilityAssessment(capability: capability, state: .supported,
        evidenceStatus: .verified, evidenceKeys: evidence.map(\.key))
    }
    let resolved = CameraCapabilityResolver.resolve(facts: paired.facts, assessments: assessments)
    try await runtimeStateStore.capabilities.install(resolved)
    return CameraConnectionResult(
      session: session,
      facts: paired.facts,
      capabilities: resolved,
      plan: probe.plan,
      pairing: paired,
      handover: handover,
      ptp: ptp
    )
  }

  private func execute<Result>(
    _ stage: CameraConnectionStage,
    session: CameraRuntimeSessionIdentity,
    operation: () async throws -> Result
  ) async throws -> Result {
    do {
      try Task.checkCancellation()
      let result = try await operation()
      try Task.checkCancellation()
      return result
    } catch {
      if Task.isCancelled || error is CancellationError {
        throw failure(stage, "cancelled", session, isCancellation: true)
      }
      if let stageFailure = error as? CameraStageFailure {
        try requireCurrentSession(stageFailure.session, session, stage: stage)
        throw stageFailure
      }
      throw failure(stage, "stage-execution-failed", session)
    }
  }

  private func requireCurrentSession(
    _ actual: CameraRuntimeSessionIdentity,
    _ expected: CameraRuntimeSessionIdentity,
    stage: CameraConnectionStage
  ) throws {
    guard actual == expected else {
      throw failure(stage, "session-mismatch", expected)
    }
  }

  private func requireEvidence(
    _ evidence: [CameraStageEvidence],
    at stage: CameraConnectionStage,
    session: CameraRuntimeSessionIdentity
  ) throws {
    let allowedSources: Set<CameraEvidenceSource>
    switch stage {
    case .pairing:
      allowedSources = [.bleRead, .bleNotification]
    case .networkJoin:
      allowedSources = [.wifiAssociation, .networkProbe]
    case .wifiActivation:
      allowedSources = [.bleRead, .bleNotification]
    case .ptpOpen:
      guard evidence.contains(where: { $0.provesPtpOpen(for: session) }) else {
        throw failure(stage, "missing-stage-evidence", session)
      }
      return
    default:
      allowedSources = []
    }
    guard evidence.contains(where: {
      allowedSources.contains($0.source) && !$0.key.isEmpty
    }) else {
      throw failure(stage, "missing-stage-evidence", session)
    }
  }

  private func failure(
    _ stage: CameraConnectionStage,
    _ code: String,
    _ session: CameraRuntimeSessionIdentity,
    isCancellation: Bool = false
  ) -> CameraStageFailure {
    CameraStageFailure(
      stage: stage,
      code: code,
      retryOwner: .none,
      session: session,
      isCancellation: isCancellation
    )
  }
}

enum CameraOperationKind: String, Codable, Equatable, Hashable {
  case gallery
  /// The first catalog read is the evidence-producing probe. It may run after
  /// a verified PTP Open, but does not promote galleryEnumeration by itself.
  case galleryBootstrap
  case download
  case remoteStillCapture
  case remoteMovieCapture
  case openCapture
  case liveView

  var capability: CameraCapability {
    switch self {
    case .gallery, .galleryBootstrap: return .galleryEnumeration
    case .download: return .imageDownload
    case .remoteStillCapture: return .remoteStillCapture
    case .remoteMovieCapture: return .remoteMovieCapture
    case .openCapture: return .openCapture
    case .liveView: return .liveView
    }
  }
}

enum CameraOperationResource: String, Codable, Equatable, Hashable {
  case ptpCommand
  case ptpEvent
  case ptpData
  case cameraControl
}

struct CameraOperationLease: Codable, Equatable, Hashable {
  let leaseID: UUID
  let operationID: UUID
  let session: CameraRuntimeSessionIdentity
  let kind: CameraOperationKind
  let resources: Set<CameraOperationResource>
}

enum CameraOperationLeaseError: Error, Equatable {
  case sessionMismatch
  case generationMismatch
  case sessionInvalidated
  case missingResources
  case operationAlreadyActive
  case resourceConflict(CameraOperationResource)
  case leaseNotFound
  case operationExecutorMissing
}

/// Owns protocol resource admission without knowing any BLE, Wi-Fi or PTP
/// implementation details. A single coordinator should own one instance.
actor CameraOperationLeaseStore {
  let session: CameraRuntimeSessionIdentity
  private var leases: [UUID: CameraOperationLease] = [:]
  private var invalidated = false

  init(session: CameraRuntimeSessionIdentity) {
    self.session = session
  }

  func acquire(
    operationID: UUID = UUID(),
    session: CameraRuntimeSessionIdentity,
    kind: CameraOperationKind,
    resources: Set<CameraOperationResource>
  ) throws -> CameraOperationLease {
    try Task.checkCancellation()
    guard session.id == self.session.id else {
      throw CameraOperationLeaseError.sessionMismatch
    }
    guard session.generation == self.session.generation else {
      throw CameraOperationLeaseError.generationMismatch
    }
    guard !invalidated else { throw CameraOperationLeaseError.sessionInvalidated }
    guard !resources.isEmpty else { throw CameraOperationLeaseError.missingResources }
    guard leases[operationID] == nil else {
      throw CameraOperationLeaseError.operationAlreadyActive
    }
    let activeResources = leases.values.reduce(into: Set<CameraOperationResource>()) {
      $0.formUnion($1.resources)
    }
    if let conflict = resources.intersection(activeResources).min(by: { $0.rawValue < $1.rawValue }) {
      throw CameraOperationLeaseError.resourceConflict(conflict)
    }

    let lease = CameraOperationLease(
      leaseID: UUID(),
      operationID: operationID,
      session: session,
      kind: kind,
      resources: resources
    )
    leases[operationID] = lease
    return lease
  }

  func release(_ lease: CameraOperationLease) throws {
    guard let current = leases[lease.operationID] else {
      throw CameraOperationLeaseError.leaseNotFound
    }
    guard current == lease else {
      throw CameraOperationLeaseError.sessionMismatch
    }
    leases.removeValue(forKey: lease.operationID)
  }

  func invalidate(session: CameraRuntimeSessionIdentity) {
    guard session == self.session else { return }
    invalidated = true
    leases.removeAll()
  }

  func complete(_ lease: CameraOperationLease) throws {
    try Task.checkCancellation()
    guard !invalidated else { throw CameraOperationLeaseError.sessionInvalidated }
    try release(lease)
  }

  func activeLeases() -> [CameraOperationLease] {
    Array(leases.values)
  }
}

struct CameraDownloadHandoff: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let captureOperationID: UUID
  let objectHandle: UInt32
  let expectedLength: UInt64?
}

enum CameraOperationEvent: Codable, Equatable {
  case captureCompleted(CameraDownloadHandoff)
  case liveViewFrame(session: CameraRuntimeSessionIdentity, operationID: UUID, bytes: Int)
  case operationCancelled(session: CameraRuntimeSessionIdentity, operationID: UUID)
}

protocol CameraOperationEngine {
  associatedtype Output: Sendable

  var kind: CameraOperationKind { get }
  var resources: Set<CameraOperationResource> { get }

  /// Owns protocol validation and cleanup for the operation. The executor
  /// discards any result returned after the session is invalidated.
  func execute(lease: CameraOperationLease) async throws -> Output
}

enum CameraOperationExecutionError: Error, Equatable {
  case capabilityUnavailable(CameraCapability, CameraCapabilityState)
}

/// Coordinates operations for one established connection generation.
actor CameraSessionOperationExecutor {
  private let sessionIdentity: CameraRuntimeSessionIdentity
  private let state: CameraRuntimeStateStore
  private let leases: CameraOperationLeaseStore
  private var invalidated = false
  private struct ActiveStream {
    let lease: CameraOperationLease
    let receiver: any CameraThroughPictureReceiver
    let buffer: CameraLiveViewFrameBuffer
    let closeGate: CameraLiveViewReceiverCloseGate
    var task: Task<Void, Never>?
  }
  private var activeStreams: [UUID: ActiveStream] = [:]
  private var finishedStreamIDs: Set<UUID> = []

  init(session: CameraRuntimeSessionIdentity, runtimeStateStore: CameraRuntimeStateStore) {
    sessionIdentity = session
    state = runtimeStateStore
    leases = CameraOperationLeaseStore(session: session)
  }

  func markGalleryEnumerationVerified(evidence: CameraStageEvidence) async throws {
    guard !invalidated else { throw CameraOperationLeaseError.sessionInvalidated }
    try await state.markGalleryEnumerationVerified(session: sessionIdentity, evidence: evidence)
  }

  func start<Engine: CameraOperationEngine>(
    _ engine: Engine,
    session: CameraRuntimeSessionIdentity,
    operationID: UUID = UUID()
  ) async throws -> Engine.Output {
    try Task.checkCancellation()
    guard !invalidated else { throw CameraOperationLeaseError.sessionInvalidated }
    guard session.id == sessionIdentity.id else {
      throw CameraOperationLeaseError.sessionMismatch
    }
    guard session.generation == sessionIdentity.generation else {
      throw CameraOperationLeaseError.generationMismatch
    }
    let kind = engine.kind
    let capability = kind.capability
    guard await state.facts.read(session: session) != nil,
          let activeCapabilities = await state.capabilities.read(session: session) else {
      throw CameraOperationExecutionError.capabilityUnavailable(capability, .unknown)
    }
    let assessment = activeCapabilities.assessment(for: capability)
    let admission = await state.evidence.evidence(session: session, stage: CameraConnectionStage.ptpOpen.rawValue)
    guard admission.contains(where: { $0.provesPtpOpen(for: session) }) else {
      throw CameraOperationExecutionError.capabilityUnavailable(capability, .unknown)
    }
    let plan: CameraOperationPlan
    do {
      plan = try CameraOperationPlanner.make(
        operationID: operationID,
        session: session,
        kind: kind,
        capabilities: activeCapabilities,
        requestedResources: engine.resources
      )
    } catch CameraOperationPlannerError.capabilityUnavailable(let missing) {
      throw CameraOperationExecutionError.capabilityUnavailable(missing, activeCapabilities.assessment(for: missing).state)
    } catch {
      throw CameraOperationExecutionError.capabilityUnavailable(capability, assessment.state)
    }
    let lease = try await leases.acquire(
      operationID: operationID,
      session: session,
      kind: kind,
      resources: plan.resources
    )
    do {
      try Task.checkCancellation()
      guard !invalidated else { throw CameraOperationLeaseError.sessionInvalidated }

      let output = try await engine.execute(lease: lease)
      try await leases.complete(lease)
      guard !invalidated else { throw CameraOperationLeaseError.sessionInvalidated }
      return output
    } catch {
      try? await leases.release(lease)
      throw error
    }
  }

  /// Starts a long-lived through-picture operation. The lease remains owned by
  /// the stream until the producer reaches a terminal state or `stop()` is
  /// called on the returned handle.
  func startStream(
    session: CameraRuntimeSessionIdentity,
    operationID: UUID = UUID(),
    receiver: any CameraThroughPictureReceiver,
    maxBufferedFrames: Int = 3
  ) async throws -> CameraLiveViewStreamHandle {
    try Task.checkCancellation()
    guard !invalidated else { throw CameraOperationLeaseError.sessionInvalidated }
    guard session.id == sessionIdentity.id else {
      throw CameraOperationLeaseError.sessionMismatch
    }
    guard session.generation == sessionIdentity.generation else {
      throw CameraOperationLeaseError.generationMismatch
    }
    let kind: CameraOperationKind = .liveView
    let capability = kind.capability
    guard await state.facts.read(session: session) != nil,
          let activeCapabilities = await state.capabilities.read(session: session) else {
      throw CameraOperationExecutionError.capabilityUnavailable(capability, .unknown)
    }
    let assessment = activeCapabilities.assessment(for: capability)
    let admission = await state.evidence.evidence(session: session, stage: CameraConnectionStage.ptpOpen.rawValue)
    guard admission.contains(where: { $0.provesPtpOpen(for: session) }) else {
      throw CameraOperationExecutionError.capabilityUnavailable(capability, .unknown)
    }
    let plan: CameraOperationPlan
    do {
      plan = try CameraOperationPlanner.make(
        operationID: operationID,
        session: session,
        kind: kind,
        capabilities: activeCapabilities,
        requestedResources: CameraOperationPlanner.resources(for: kind)
      )
    } catch CameraOperationPlannerError.capabilityUnavailable(let missing) {
      throw CameraOperationExecutionError.capabilityUnavailable(missing, activeCapabilities.assessment(for: missing).state)
    } catch {
      throw CameraOperationExecutionError.capabilityUnavailable(capability, assessment.state)
    }
    let lease = try await leases.acquire(
      operationID: operationID,
      session: session,
      kind: kind,
      resources: plan.resources
    )
    let buffer = CameraLiveViewFrameBuffer(limit: maxBufferedFrames)
    let closeGate = CameraLiveViewReceiverCloseGate()
    activeStreams[operationID] = ActiveStream(
      lease: lease, receiver: receiver, buffer: buffer, closeGate: closeGate, task: nil)
    let task = Task { [weak self, receiver, buffer, closeGate] in
      do {
        while !Task.isCancelled {
          let frame = try await receiver.nextFrame()
          try Task.checkCancellation()
          guard !frame.payload.isEmpty else { throw CameraCaptureEngineError.invalidFrame }
          await buffer.push(frame)
          if frame.isFinal { break }
        }
        await closeGate.close(receiver)
        await buffer.finish()
      } catch {
        await closeGate.close(receiver)
        await buffer.finish(error: error)
      }
      await self?.finishStream(operationID: operationID)
    }
    activeStreams[operationID]?.task = task
    if finishedStreamIDs.remove(operationID) != nil {
      activeStreams.removeValue(forKey: operationID)
      try? await leases.release(lease)
    }
    return CameraLiveViewStreamHandle(
      session: session,
      operationID: operationID,
      buffer: buffer,
      stopClosure: { [weak self] in await self?.stopStream(operationID: operationID) }
    )
  }

  func stopStream(operationID: UUID) async {
    guard let active = activeStreams.removeValue(forKey: operationID) else { return }
    active.task?.cancel()
    await active.closeGate.close(active.receiver)
    _ = await active.task?.value
    await active.buffer.finish(error: CancellationError())
    try? await leases.release(active.lease)
  }

  private func finishStream(operationID: UUID) async {
    guard let active = activeStreams.removeValue(forKey: operationID) else {
      finishedStreamIDs.insert(operationID)
      return
    }
    await active.buffer.finish()
    try? await leases.release(active.lease)
  }

  func invalidate() async {
    invalidated = true
    let streams = activeStreams.keys
    for operationID in streams { await stopStream(operationID: operationID) }
    await leases.invalidate(session: sessionIdentity)
  }
}

enum CameraReplayStage: String, Codable, Equatable {
  case ble
  case wifi
  case ptp
  case gallery
  case download
  case remoteCapture
  case liveView
}

struct CameraReplayEvent: Codable, Equatable {
  let stage: CameraReplayStage
  let key: String
  let payload: Data?
  let source: CameraEvidenceSource?

  init(
    stage: CameraReplayStage,
    key: String,
    payload: Data? = nil,
    source: CameraEvidenceSource? = nil
  ) {
    self.stage = stage
    self.key = key
    self.payload = payload
    self.source = source
  }
}

enum CameraReplayTransportError: Error, Equatable {
  case exhausted
  case unexpectedStage(expected: CameraReplayStage, actual: CameraReplayStage)
  case invalidEvent
}

/// Deterministic protocol-neutral transport for stage and operation replay.
/// It validates ordering without pretending to implement a camera protocol.
actor CameraReplayTransport {
  private let events: [CameraReplayEvent]
  private var cursor = 0

  init(events: [CameraReplayEvent]) {
    self.events = events
  }

  func next(expected stage: CameraReplayStage) throws -> CameraReplayEvent {
    guard cursor < events.count else { throw CameraReplayTransportError.exhausted }
    let event = events[cursor]
    guard event.stage == stage else {
      throw CameraReplayTransportError.unexpectedStage(expected: stage, actual: event.stage)
    }
    guard !event.key.isEmpty else { throw CameraReplayTransportError.invalidEvent }
    cursor += 1
    return event
  }

  func isExhausted() -> Bool {
    cursor == events.count
  }
}

struct CameraBleAdvertisementFacts: Codable, Equatable {
  let peripheralID: UUID
  let name: String?
  let advertisedServices: Set<String>
  let manufacturerData: Data?
}

struct CameraBleGattFacts: Codable, Equatable {
  let services: Set<String>
  let characteristics: Set<String>
  let readable: Set<String>
  let writable: Set<String>
  let notifiable: Set<String>
}

protocol CameraBlePlatformAdapter {
  func connect(peripheralID: UUID) async throws
  func discoverGatt(peripheralID: UUID) async throws -> CameraBleGattFacts
  func read(peripheralID: UUID, characteristic: String) async throws -> Data
  func write(peripheralID: UUID, characteristic: String, value: Data) async throws
  func subscribe(peripheralID: UUID, characteristic: String) async throws
  func disconnect(peripheralID: UUID) async
}

/// A CoreBluetooth-facing boundary. The concrete CBCentralManager delegate
/// implementation can feed these callbacks into this adapter without leaking
/// CoreBluetooth objects into protocol strategies.
protocol CameraBleCallbackSink: AnyObject {
  func didConnect(peripheralID: UUID)
  func didDiscoverGatt(peripheralID: UUID, facts: CameraBleGattFacts)
  func didRead(peripheralID: UUID, characteristic: String, value: Data?, error: Error?)
  func didWrite(peripheralID: UUID, characteristic: String, error: Error?)
  func didSubscribe(peripheralID: UUID, characteristic: String, error: Error?)
  func didNotify(peripheralID: UUID, characteristic: String, value: Data)
  func didDisconnect(peripheralID: UUID, error: Error?)
}

enum CameraBleAdapterError: Error, Equatable {
  case noPendingOperation
  case callbackForWrongPeripheral
  case callbackForWrongCharacteristic
  case callbackFailed(String)
  case cancelled
  case operationInProgress
}

/// Serializes platform BLE operations. A CoreBluetooth delegate should call
/// the corresponding completion methods on the adapter's sink bridge.
actor CameraBleSerializedAdapter: CameraBlePlatformAdapter {
  private let startConnect: (UUID) async throws -> Void
  private let startDiscover: (UUID) async throws -> Void
  private let startRead: (UUID, String) async throws -> Void
  private let startWrite: (UUID, String, Data) async throws -> Void
  private let startSubscribe: (UUID, String) async throws -> Void
  private let stop: (UUID) async -> Void

  private var pending: Pending?

  private enum Pending {
    case discover(UUID, CheckedContinuation<CameraBleGattFacts, Error>)
    case read(UUID, String, CheckedContinuation<Data, Error>)
    case write(UUID, String, CheckedContinuation<Void, Error>)
    case subscribe(UUID, String, CheckedContinuation<Void, Error>)
  }

  init(
    startConnect: @escaping (UUID) async throws -> Void,
    startDiscover: @escaping (UUID) async throws -> Void,
    startRead: @escaping (UUID, String) async throws -> Void,
    startWrite: @escaping (UUID, String, Data) async throws -> Void,
    startSubscribe: @escaping (UUID, String) async throws -> Void,
    stop: @escaping (UUID) async -> Void
  ) {
    self.startConnect = startConnect
    self.startDiscover = startDiscover
    self.startRead = startRead
    self.startWrite = startWrite
    self.startSubscribe = startSubscribe
    self.stop = stop
  }

  func connect(peripheralID: UUID) async throws {
    try await startConnect(peripheralID)
  }

  func discoverGatt(peripheralID: UUID) async throws -> CameraBleGattFacts {
    try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<CameraBleGattFacts, Error>) -> Void in
        guard pending == nil else {
          continuation.resume(throwing: CameraBleAdapterError.operationInProgress)
          return
        }
        pending = .discover(peripheralID, continuation)
        Task { [startDiscover] in
          do { try await startDiscover(peripheralID) }
          catch { self.failPending(error) }
        }
      }
    } onCancel: {
      Task { await self.failPending(CameraBleAdapterError.cancelled) }
    }
  }

  func read(peripheralID: UUID, characteristic: String) async throws -> Data {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Data, Error>) -> Void in
      guard pending == nil else {
        continuation.resume(throwing: CameraBleAdapterError.operationInProgress)
        return
      }
      pending = .read(peripheralID, characteristic, continuation)
      Task { [startRead] in
        do { try await startRead(peripheralID, characteristic) }
        catch { self.failPending(error) }
      }
    }
  }

  func write(peripheralID: UUID, characteristic: String, value: Data) async throws {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) -> Void in
      guard pending == nil else {
        continuation.resume(throwing: CameraBleAdapterError.operationInProgress)
        return
      }
      pending = .write(peripheralID, characteristic, continuation)
      Task { [startWrite] in
        do { try await startWrite(peripheralID, characteristic, value) }
        catch { self.failPending(error) }
      }
    }
  }

  func subscribe(peripheralID: UUID, characteristic: String) async throws {
    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) -> Void in
      guard pending == nil else {
        continuation.resume(throwing: CameraBleAdapterError.operationInProgress)
        return
      }
      pending = .subscribe(peripheralID, characteristic, continuation)
      Task { [startSubscribe] in
        do { try await startSubscribe(peripheralID, characteristic) }
        catch { self.failPending(error) }
      }
    }
  }

  func disconnect(peripheralID: UUID) async {
    await stop(peripheralID)
    failPending(CameraBleAdapterError.cancelled)
  }

  func didDiscoverGatt(peripheralID: UUID, facts: CameraBleGattFacts) {
    guard case let .discover(expected, continuation) = pending else {
      return
    }
    guard expected == peripheralID else {
      continuation.resume(throwing: CameraBleAdapterError.callbackForWrongPeripheral)
      pending = nil
      return
    }
    pending = nil
    continuation.resume(returning: facts)
  }

  func didRead(peripheralID: UUID, characteristic: String, value: Data?, error: Error?) {
    guard case let .read(expectedPeripheral, expectedCharacteristic, continuation) = pending else { return }
    guard expectedPeripheral == peripheralID else {
      continuation.resume(throwing: CameraBleAdapterError.callbackForWrongPeripheral)
      pending = nil
      return
    }
    guard expectedCharacteristic == characteristic else {
      continuation.resume(throwing: CameraBleAdapterError.callbackForWrongCharacteristic)
      pending = nil
      return
    }
    pending = nil
    if let error { continuation.resume(throwing: error) }
    else if let value { continuation.resume(returning: value) }
    else { continuation.resume(throwing: CameraBleAdapterError.callbackFailed("missing-read-value")) }
  }

  func didWrite(peripheralID: UUID, characteristic: String, error: Error?) {
    finishVoid(kind: .write, peripheralID: peripheralID, characteristic: characteristic, error: error)
  }

  func didSubscribe(peripheralID: UUID, characteristic: String, error: Error?) {
    finishVoid(kind: .subscribe, peripheralID: peripheralID, characteristic: characteristic, error: error)
  }

  func didNotify(peripheralID: UUID, characteristic: String, value: Data) {
    // Notifications are delivered to the strategy/event stream. They never
    // complete a pending read, write, discovery, or subscription operation.
  }

  func didDisconnect(peripheralID: UUID, error: Error?) {
    guard let pending else { return }
    let matches: Bool
    switch pending {
    case let .discover(expected, _), let .read(expected, _, _), let .write(expected, _, _), let .subscribe(expected, _, _):
      matches = expected == peripheralID
    }
    guard matches else { return }
    failPending(error ?? CameraBleAdapterError.callbackFailed("disconnected"))
  }

  private enum VoidKind { case write, subscribe }

  private func finishVoid(
    kind: VoidKind,
    peripheralID: UUID,
    characteristic: String,
    error: Error?
  ) {
    guard let pending else { return }
    switch (pending, kind) {
    case let (.write(p, c, continuation), .write) where p == peripheralID && c == characteristic:
      self.pending = nil
      if let error { continuation.resume(throwing: error) } else { continuation.resume() }
    case let (.subscribe(p, c, continuation), .subscribe) where p == peripheralID && c == characteristic:
      self.pending = nil
      if let error { continuation.resume(throwing: error) } else { continuation.resume() }
    default: break
    }
  }

  private func failPending(_ error: Error) {
    guard let pending else { return }
    self.pending = nil
    switch pending {
    case let .discover(_, continuation): continuation.resume(throwing: error)
    case let .read(_, _, continuation): continuation.resume(throwing: error)
    case let .write(_, _, continuation): continuation.resume(throwing: error)
    case let .subscribe(_, _, continuation): continuation.resume(throwing: error)
    }
  }
}

enum CameraBleOperation: Equatable {
  case read(String)
  case write(String, Data)
  case subscribe(String)
}

protocol CameraBlePairingStrategy {
  var id: PairingStrategyID { get }
  func makeOperations(gatt: CameraBleGattFacts) throws -> [CameraBleOperation]
  func accepts(notification characteristic: String, value: Data) -> Bool
}

struct CameraBlePairingResult: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let strategy: PairingStrategyID
  let facts: CameraRuntimeFacts
  let evidence: [CameraStageEvidence]
}

private extension CameraRuntimeFacts {
  func appending(_ fact: CameraRuntimeFact) -> CameraRuntimeFacts {
    CameraRuntimeFacts(
      session: session,
      observedIdentity: observedIdentity,
      protocolFacts: protocolFacts,
      rawFacts: rawFacts + [fact]
    )
  }
}

enum CameraBleStrategyError: Error, Equatable {
  case unsupported
  case missingCharacteristic(String)
  case invalidOperation
}

/// Executes a previously selected pairing strategy. The platform engine owns
/// ordering and cancellation. The strategy owns Fujifilm-specific payloads.
actor CameraBlePairingExecutor {
  private let adapter: any CameraBlePlatformAdapter

  init(adapter: any CameraBlePlatformAdapter) {
    self.adapter = adapter
  }

  func execute(
    strategy: any CameraBlePairingStrategy,
    gatt: CameraBleGattFacts,
    peripheralID: UUID,
    session: CameraRuntimeSessionIdentity,
    baseFacts: CameraRuntimeFacts
  ) async throws -> CameraBlePairingResult {
    let operations = try strategy.makeOperations(gatt: gatt)
    var evidence: [CameraStageEvidence] = []
    var facts = baseFacts
    do {
      for operation in operations {
        try Task.checkCancellation()
        switch operation {
        case let .read(characteristic):
          guard gatt.readable.contains(characteristic) else {
            throw CameraBleStrategyError.missingCharacteristic(characteristic)
          }
          let value = try await adapter.read(peripheralID: peripheralID, characteristic: characteristic)
          facts = facts.appending(
            CameraRuntimeFact(
              key: "ble.read.\(characteristic)",
              value: value,
              source: .bleRead
            )
          )
          evidence.append(CameraStageEvidence(key: "read-\(characteristic)", source: .bleRead, value: value))
        case let .write(characteristic, value):
          guard gatt.writable.contains(characteristic) else {
            throw CameraBleStrategyError.missingCharacteristic(characteristic)
          }
          try await adapter.write(peripheralID: peripheralID, characteristic: characteristic, value: value)
          evidence.append(CameraStageEvidence(key: "write-\(characteristic)", source: .bleRead, value: value))
        case let .subscribe(characteristic):
          guard gatt.notifiable.contains(characteristic) else {
            throw CameraBleStrategyError.missingCharacteristic(characteristic)
          }
          try await adapter.subscribe(peripheralID: peripheralID, characteristic: characteristic)
          evidence.append(CameraStageEvidence(key: "subscribed-\(characteristic)", source: .gattDiscovery))
        }
      }
      return CameraBlePairingResult(
        session: session,
        strategy: strategy.id,
        facts: facts,
        evidence: evidence
      )
    } catch {
      if Task.isCancelled || error is CancellationError {
        throw CameraStageFailure(
          stage: .pairing,
          code: "cancelled",
          retryOwner: .pairing,
          session: session,
          evidence: evidence,
          isCancellation: true
        )
      }
      throw error
    }
  }
}

struct CameraBleDiscoveryResult: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let advertisement: CameraBleAdvertisementFacts
  let gatt: CameraBleGattFacts
  let facts: CameraRuntimeFacts
  let evidence: [CameraStageEvidence]
}

/// Platform BLE lifecycle. Fujifilm-specific reads and writes are supplied by
/// a pairing strategy after this engine has produced GATT facts.
actor CameraBleEngine {
  private let adapter: any CameraBlePlatformAdapter
  private var activeSession: CameraRuntimeSessionIdentity?

  init(adapter: any CameraBlePlatformAdapter) {
    self.adapter = adapter
  }

  func discover(
    advertisement: CameraBleAdvertisementFacts,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraBleDiscoveryResult {
    try Task.checkCancellation()
    guard activeSession == nil || activeSession == session else {
      throw CameraStageFailure(
        stage: .bleDiscovery,
        code: "ble-session-already-active",
        retryOwner: .protocolProbe,
        session: session
      )
    }
    activeSession = session
    defer { activeSession = nil }
    do {
      try await adapter.connect(peripheralID: advertisement.peripheralID)
      try Task.checkCancellation()
      let gatt = try await adapter.discoverGatt(peripheralID: advertisement.peripheralID)
      guard !gatt.services.isEmpty, !gatt.characteristics.isEmpty else {
        throw CameraStageFailure(
          stage: .protocolProbe,
          code: "gatt-discovery-empty",
          retryOwner: .protocolProbe,
          session: session
        )
      }
      let protocolFacts = CameraProtocolFacts(
        compatibilityFamily: nil,
        advertisedServices: advertisement.advertisedServices,
        discoveredCharacteristics: gatt.characteristics,
        bleEndpointEvidence: .none
      )
      let facts = CameraRuntimeFacts(
        session: session,
        observedIdentity: CameraObservedIdentity(modelName: advertisement.name, firmwareVersion: nil),
        protocolFacts: protocolFacts,
        rawFacts: [
          CameraRuntimeFact(
            key: "ble.peripheral.id",
            value: Data(advertisement.peripheralID.uuidString.utf8),
            source: .bleAdvertisement
          )
        ]
      )
      return CameraBleDiscoveryResult(
        session: session,
        advertisement: advertisement,
        gatt: gatt,
        facts: facts,
        evidence: [
          CameraStageEvidence(key: "ble-connected", source: .bleAdvertisement),
          CameraStageEvidence(key: "gatt-discovered", source: .gattDiscovery),
        ]
      )
    } catch {
      await adapter.disconnect(peripheralID: advertisement.peripheralID)
      if let failure = error as? CameraStageFailure { throw failure }
      if Task.isCancelled || error is CancellationError {
        throw CameraStageFailure(
          stage: .bleDiscovery,
          code: "cancelled",
          retryOwner: .protocolProbe,
          session: session,
          isCancellation: true
        )
      }
      throw CameraStageFailure(
        stage: .bleDiscovery,
        code: "ble-platform-failed",
        retryOwner: .protocolProbe,
        session: session
      )
    }
  }

  func cancel(peripheralID: UUID) async {
    await adapter.disconnect(peripheralID: peripheralID)
    activeSession = nil
  }
}

protocol CameraBleConnectionService: CameraBleTransport, CameraVendorBleBackgroundKeepAlive {
  var delegate: FujifilmBleTransportDelegate? { get set }
  var currentLogText: String { get }
  var logFileURL: URL { get }
  var rememberedCameraRecords: [CameraVendorPairedCameraRecord] { get }
  var systemBluetoothCleanupPeripheralID: UUID? { get }
  var preconnectedProbePeripheralID: UUID? { get }
  var hasPreconnectedProbe: Bool { get }
  func clearLogs()
  func forgetLastPairedCamera()
  func forgetPairedCamera(peripheralID: UUID)
  func requiresSystemBluetoothPairingCleanup(for peripheralID: UUID?) -> Bool
  func restoreLastPairedCameraIfAvailable() -> Bool
  func publishSystemBluetoothCleanupBlockIfNeeded(peripheralID: UUID?) -> Bool
  func acknowledgeSystemBluetoothPairingCleanupForFreshPairing()
  func startScan()
  func probePairing(peripheralID: UUID) async -> CameraVendorPairingProbeResult
  func cancelPairingProbe(reason: String)
  func cancelPairingProbeAndWait(reason: String, timeoutSeconds: TimeInterval) async -> Bool
  func rememberedCompatibilityFacts(peripheralID: UUID) -> CameraCompatibilityFacts?
  func resetWirelessCameraFlow(force: Bool)
  func resetWirelessCameraFlowAndWait(timeoutSeconds: TimeInterval) async -> CameraCompatibilityLabResetResult
  func readVitalStatistics(for record: IOSCameraRememberedCameraRecord) async throws -> CameraVitalStatistics
}
