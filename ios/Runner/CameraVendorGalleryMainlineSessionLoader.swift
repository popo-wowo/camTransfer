import Foundation

struct CameraVendorGalleryMainlineLoadResult {
  let confirmedSteps: [IOSCameraConnectionStep]
  let connectionSummary: CameraVendorConnectionSummary
  let fujifilmSession: FujifilmCameraSession
  let capabilities: CameraCapabilitySnapshot?
  let runtimeFacts: CameraRuntimeFacts?
  /// Shared with the runtime transport so connection-stage evidence and
  /// operation evidence use one session-scoped store.
  let runtimeStateStore: CameraRuntimeStateStore?

  init(
    confirmedSteps: [IOSCameraConnectionStep],
    connectionSummary: CameraVendorConnectionSummary,
    fujifilmSession: FujifilmCameraSession,
    capabilities: CameraCapabilitySnapshot? = nil,
    runtimeFacts: CameraRuntimeFacts? = nil,
    runtimeStateStore: CameraRuntimeStateStore? = nil
  ) {
    self.confirmedSteps = confirmedSteps
    self.connectionSummary = connectionSummary
    self.fujifilmSession = fujifilmSession
    self.capabilities = capabilities
    self.runtimeFacts = runtimeFacts
    self.runtimeStateStore = runtimeStateStore
  }

  var ptpSessionID: String { fujifilmSession.sessionID }
}

final class CameraVendorCompatibilityLabAttemptFailure: Error {
  let issue: IOSCameraConnectionIssue
  let formalRouteFailure: CameraCompatibilityLabFormalRouteFailure
  let diagnosticHandler: CameraCompatibilityLab.DiagnosticHandler

  init(
    issue: IOSCameraConnectionIssue,
    formalRouteFailure: CameraCompatibilityLabFormalRouteFailure,
    diagnosticHandler: @escaping CameraCompatibilityLab.DiagnosticHandler
  ) {
    self.issue = issue
    self.formalRouteFailure = formalRouteFailure
    self.diagnosticHandler = diagnosticHandler
  }
}

final class CameraVendorGalleryMainlineSessionLoader {
  typealias CompatibilityLabAttemptExecutor = (
    CameraCompatibilityLabCandidate,
    CameraConnectionPlan
  ) async throws -> CameraVendorGalleryMainlineLoadResult

  private let connectionEngine: CameraVendorConnectionSessionEngine
  private let wifiEngine: CameraVendorGalleryWifiHandoverEngine
  private let compatibilityEnvironment: FujifilmCompatibilityEnvironment
  private let compatibilityLabCandidateProvider: CameraCompatibilityLabCandidateProvider

  init(
    connectionEngine: CameraVendorConnectionSessionEngine,
    wifiEngine: CameraVendorGalleryWifiHandoverEngine,
    compatibilityEnvironment: FujifilmCompatibilityEnvironment = .production,
    compatibilityLabCandidateProvider: CameraCompatibilityLabCandidateProvider = .production
  ) {
    self.connectionEngine = connectionEngine
    self.wifiEngine = wifiEngine
    self.compatibilityEnvironment = compatibilityEnvironment
    self.compatibilityLabCandidateProvider = compatibilityLabCandidateProvider
  }

  func loadGallerySession(
    context: IOSCameraConnectionContext,
    publishStep: @escaping (IOSCameraConnectionStep) -> Void,
    performBleConnection: @escaping (
      @escaping (CameraCompatibilityFacts) throws -> ActivationStrategyDefinition
    ) async throws -> CameraVendorConnectionSummary,
    performTransferActivation: (@Sendable (CameraRuntimeSessionIdentity) async throws -> CameraTransferActivationResult)? = nil,
    compatibilityLabReset: @escaping CameraCompatibilityLab.ResetHandler
  ) async throws -> CameraVendorGalleryMainlineLoadResult {
    do {
      return try await loadGallerySessionAttempt(
        context: context,
        publishStep: publishStep,
        performBleConnection: performBleConnection,
        performTransferActivation: performTransferActivation,
        forcedLabCandidate: nil,
        allowCompatibilityLab: true
      )
    } catch let failure as CameraVendorCompatibilityLabAttemptFailure {
      return try await recoverWithCompatibilityLab(
        failure: failure,
        context: context,
        publishStep: publishStep,
        performBleConnection: performBleConnection,
        performTransferActivation: performTransferActivation,
        compatibilityLabReset: compatibilityLabReset
      )
    }
  }

  private func loadGallerySessionAttempt(
    context: IOSCameraConnectionContext,
    publishStep: @escaping (IOSCameraConnectionStep) -> Void,
    performBleConnection: @escaping (
      @escaping (CameraCompatibilityFacts) throws -> ActivationStrategyDefinition
    ) async throws -> CameraVendorConnectionSummary,
    performTransferActivation: (@Sendable (CameraRuntimeSessionIdentity) async throws -> CameraTransferActivationResult)?,
    forcedLabCandidate: CameraCompatibilityLabCandidate?,
    allowCompatibilityLab: Bool
  ) async throws -> CameraVendorGalleryMainlineLoadResult {
    let connectionSessionID = UUID()
    let runtimeStateStore = CameraRuntimeStateStore()
    try connectionEngine.beginConnectionPlanAttempt()
    let attemptEnvironment: FujifilmCompatibilityEnvironment
    if let forcedLabCandidate {
      attemptEnvironment = try compatibilityEnvironment.addingCompatibilityLabCandidate(
        forcedLabCandidate
      )
    } else {
      attemptEnvironment = compatibilityEnvironment
    }
    let protocolEngine = FujifilmProtocolEngine(
      connectionEngine: connectionEngine,
      wifiEngine: wifiEngine,
      environment: attemptEnvironment
    )
    let compatibilityFacts = context.compatibilityFacts ?? .unknown
    let observedIdentity = compatibilityFacts.observedIdentity
    let initialDecision = try Self.makeInitialDecision(
      connectionSessionID: connectionSessionID,
      compatibilityFacts: compatibilityFacts,
      attemptEnvironment: attemptEnvironment
    )
    let executionState = CameraConnectionExecutionState(
      connectionSessionID: connectionSessionID,
      plan: initialDecision.plan,
      onBarrierEvent: { event in
        protocolEngine.appendRuntimeMessage(self.barrierDiagnostic(event: event))
      }
    )
    protocolEngine.appendRuntimeMessage(planResolutionDiagnostic(
      decision: initialDecision,
      connectionSessionID: connectionSessionID.uuidString,
      observedIdentity: observedIdentity
    ))
    guard initialDecision.plan.supportStatus != .unsupported else {
      let issue = IOSCameraConnectionIssue(
        step: .reconnectPairedBle,
        reason: "当前 remembered Session 缺少可验证的兼容家族/Service 事实，不能启动 Fujifilm BLE 主链"
      )
      executionState.recordFailure(issue)
      protocolEngine.appendRuntimeMessage(terminalDiagnostic(
        connectionSessionID: connectionSessionID,
        plan: initialDecision.plan,
        firstMissingBarrier: .reconnectPairedBle,
        error: issue
      ))
      throw issue
    }
    try protocolEngine.bind(plan: executionState.plan)
    var sessionContext = context
    sessionContext.connectionPlan = executionState.plan

    // Reserve the communication generation before the coordinator starts.
    // The same lineage must be used by RuntimeFacts, the PTP physical session,
    // and every Gallery/Download operation. Reconnects may advance this value.
    let reservedCommunicationGeneration = try protocolEngine.beginMainlineGalleryFetch()
    var fetchGeneration: UInt64 = reservedCommunicationGeneration
    defer {
      protocolEngine.finishMainlineGalleryFetch(generation: fetchGeneration)
    }
    var connectionSummary: CameraVendorConnectionSummary?
    var wifiHandoff: FujifilmWifiHandoff?
    var preparedFujifilmSession: FujifilmCameraSession?
    var observedRuntimeIdentity = observedIdentity
    var activationContext = sessionContext
    let probeEngine = CameraProductionEngineAdapters(
      probe: { facts, registry in
        let decision = attemptEnvironment.resolve(
          protocolFacts: facts.protocolFacts,
          revising: executionState.plan.version
        )
        let evidenceKeys = facts.rawFacts.filter { $0.source == .gattDiscovery }.map(\.key)
        let assessment = CameraCapabilityAssessment(
          capability: .blePairing,
          state: decision.plan.pairingStrategy == .unsupported ? .unsupported : .supported,
          evidenceStatus: evidenceKeys.isEmpty ? .candidate : .verified,
          evidenceKeys: evidenceKeys
        )
        return CameraProtocolProbeResult(
          facts: facts,
          capabilities: CameraCapabilitySnapshot(session: facts.session, assessments: [.blePairing: assessment]),
          plan: decision
        )
      }
    )
    let pairingEngine = FujifilmRememberedPairingEngine(handler: { _, session in
        try executionState.begin(step: .reconnectPairedBle)
        let result = try await protocolEngine.executeReconnectPairedBleStep(
          context: sessionContext,
          onGattFacts: { facts in
            let decision = attemptEnvironment.resolve(protocolFacts: facts.protocolFacts, revising: executionState.plan.version)
            let revision = try executionState.applyRevision(decision.plan, reason: .gattDiscoveryCompleted)
            protocolEngine.appendRuntimeMessage(self.planResolutionDiagnostic(
              decision: decision, connectionSessionID: connectionSessionID.uuidString,
              observedIdentity: facts.observedIdentity, revisionReason: .gattDiscoveryCompleted, revisionSummary: revision))
            return executionState.plan
          },
          performConnection: performBleConnection
        )
        let summary = result.summary
        // The BLE reconnect configures a fresh physical session and therefore
        // advances the gallery engine generation. Rebind the active fetch
        // before Wi-Fi/PTP stages validate lineage. Keeping the pre-BLE value
        // here makes a valid Wi-Fi association look like a handoff failure.
        fetchGeneration = try protocolEngine.restartMainlineGalleryFetchAfterConnectionReset()
        guard let compatibilityFacts = summary.compatibilityFacts else {
          throw CameraStageFailure(stage: .pairing, code: "ble-facts-missing", retryOwner: .pairing, session: session)
        }
        connectionSummary = summary
        observedRuntimeIdentity = compatibilityFacts.observedIdentity
        activationContext.connectionPlan = executionState.plan
        _ = try executionState.record(step: .reconnectPairedBle, evidence: result.execution.evidence)
        return CameraPairingResult(
          session: session,
          facts: CameraRuntimeFacts(
            session: session,
            observedIdentity: compatibilityFacts.observedIdentity,
            protocolFacts: compatibilityFacts.protocolFacts,
            rawFacts: [CameraRuntimeFact(
              key: "ble.gatt.facts",
              value: Data(compatibilityFacts.protocolFacts.discoveredCharacteristics.joined(separator: ",").utf8),
              source: .gattDiscovery
            )]
          ),
          evidence: [CameraStageEvidence(key: "ble-gatt-facts", source: .bleRead)]
        )
      })
    let wifiAdapter = CameraVendorWifiPhaseAdapter(
      configurationProvider: { _ in connectionSummary?.preferredWifiNetwork },
      join: { _ in
        guard let pairing = connectionSummary?.compatibilityFacts else {
          throw IOSCameraConnectionIssue(step: .joinCameraWifi, reason: "缺少本次连接信息")
        }
        activationContext.compatibilityFacts = pairing
        try executionState.begin(step: .joinCameraWifi)
        let handoff = try await protocolEngine.executeJoinCameraWifiStep(
          context: activationContext,
          connectionSessionID: connectionSessionID,
          communicationGeneration: fetchGeneration
        )
        wifiHandoff = handoff

      },
      currentSSID: {
        guard let handoff = wifiHandoff,
              case let .joinedCameraWifi(ssid) = handoff.execution.evidence else { return nil }
        return ssid
      }
    )
    let ptpAdapter = CameraVendorPtpPhaseAdapter(
      openHandler: { handover, session in
        guard let wifiHandoff else {
          throw CameraStageFailure(stage: .ptpOpen, code: "wifi-handoff-missing", retryOwner: .ptpSession, session: session)
        }
        _ = try executionState.record(step: .joinCameraWifi, evidence: wifiHandoff.execution.evidence)
        var diagnostics: [String] = []
        let sessionResult = try await protocolEngine.connectGallerySession(
          executionState: executionState,
          cameraID: context.cameraID,
          observedIdentity: observedRuntimeIdentity,
          wifiHandoff: wifiHandoff,
          networkInterface: handover.networkInterface,
          expectedLocalIPv4: handover.cameraIPv4,
          recorder: { message in
            diagnostics.append(message)
            protocolEngine.appendRuntimeMessage(message)
          },
          onBarrierProgress: { event in
            _ = try executionState.record(event)
            if case let .ptpInitAcknowledged(strategy, _, transport) = event.evidence {
              let current = executionState.plan
              let facts = current.protocolFacts.updating(successfulInitStrategy: strategy, operationTransport: transport)
              if facts != current.protocolFacts {
                let revised = attemptEnvironment.resolve(protocolFacts: facts, revising: current.version)
                let summary = try executionState.applyRevision(revised.plan, reason: .ptpInitAcknowledged)
                try protocolEngine.applyRevision(executionState.plan, reason: .ptpInitAcknowledged)
                protocolEngine.appendRuntimeMessage(self.planResolutionDiagnostic(decision: revised, connectionSessionID: connectionSessionID.uuidString, observedIdentity: observedRuntimeIdentity, revisionReason: .ptpInitAcknowledged, revisionSummary: summary))
              }
            }
          },
          onFunctionFactsInspected: { functionFacts in
            let current = executionState.plan
            let facts = current.protocolFacts.updating(functionFacts: functionFacts)
            guard facts != current.protocolFacts else { return current }
            let revised = attemptEnvironment.resolve(protocolFacts: facts, revising: current.version)
            let summary = try executionState.applyRevision(revised.plan, reason: .functionFactsInspected)
            try protocolEngine.applyRevision(executionState.plan, reason: .functionFactsInspected)
            protocolEngine.appendRuntimeMessage(self.planResolutionDiagnostic(decision: revised, connectionSessionID: connectionSessionID.uuidString, observedIdentity: observedRuntimeIdentity, revisionReason: .functionFactsInspected, revisionSummary: summary))
            return executionState.plan
          }
        )
        preparedFujifilmSession = sessionResult
        return sessionResult
      }
    )
    let activationAdapter = FujifilmActivationEngine(
      handler: { _, session in
        try executionState.begin(step: .transferAuthorization)
        let authorization = try await protocolEngine.executeTransferAuthorizationStep(context: activationContext)
        activationContext = authorization.context
        _ = try executionState.record(step: .transferAuthorization, evidence: authorization.evidence)
        try executionState.begin(step: .activateCameraWifi)
        if let performTransferActivation {
          // The remembered record may contain the previous CoreBluetooth
          // endpoint. The BLE phase has already verified the camera identity
          // and may have migrated that record to a new endpoint. Activation
          // must bind to the runtime session returned by the current GATT
          // handshake, not to the stale endpoint from the entry context.
          guard let summary = connectionSummary, let physical = summary.runtimeFacts?.session else {
            throw CameraStageFailure(stage: .wifiActivation, code: "ble-binding-missing", retryOwner: .wifiHandover, session: session)
          }
          let result: CameraTransferActivationResult
          do {
            result = try await performTransferActivation(physical)
          } catch let failure as CameraStageFailure {
            throw CameraStageFailure(stage: .wifiActivation,
              code: failure.session == physical ? failure.code : "activation-session-mismatch",
              retryOwner: .wifiHandover, session: session, isCancellation: failure.isCancellation)
          } catch let issue as IOSCameraConnectionIssue {
            throw CameraStageFailure(stage: .wifiActivation, code: issue.reason, retryOwner: .wifiHandover, session: session)
          }
          try Task.checkCancellation()
          let keys = Set(result.evidence.filter { $0.source == .bleNotification || $0.source == .bleRead }.map(\.key))
          guard result.session == physical, let ssid = result.wifiCredential?.ssid,
                ssid == summary.preferredWifiNetwork?.ssid,
                keys.contains("activation-acknowledged"), keys.contains("camera-wifi-ready") else {
            throw CameraStageFailure(stage: .wifiActivation, code: "activation-evidence-invalid", retryOwner: .wifiHandover, session: session)
          }
          _ = try executionState.record(step: .activateCameraWifi, evidence: .cameraWifiActivationAcknowledged)
          try executionState.begin(step: .waitCameraWifiReady)
          _ = try executionState.record(step: .waitCameraWifiReady, evidence: .cameraWifiReady)
          return CameraTransferActivationResult(session: session, wifiCredential: result.wifiCredential, evidence: result.evidence)
        }
        throw CameraStageFailure(stage: .wifiActivation, code: "activation-engine-missing", retryOwner: .wifiHandover, session: session)
      }
    )
    let dependencies = CameraProductionConnectionDependencies(
      registry: attemptEnvironment.compatibilityRegistry,
      probeEngine: probeEngine,
      pairingExecutor: pairingEngine,
      wifiEngine: wifiAdapter,
      ptpEngine: ptpAdapter,
      activationEngine: activationAdapter,
      runtimeStateStore: runtimeStateStore
    )
    let facade = dependencies.makeFacade()
    let runtimeFacts = CameraRuntimeFacts(
      session: CameraRuntimeSessionIdentity(id: connectionSessionID.uuidString, generation: reservedCommunicationGeneration),
      observedIdentity: observedIdentity,
      protocolFacts: initialDecision.plan.protocolFacts,
      rawFacts: [CameraRuntimeFact(key: "gatt.initial", value: Data(initialDecision.plan.protocolFacts.discoveredCharacteristics.joined(separator: ",").utf8), source: .gattDiscovery)]
    )
    let connectionResult: CameraConnectionResult
    do {
      connectionResult = try await facade.connect(
        intent: CameraConnectionIntent(session: runtimeFacts.session, rememberedEndpoint: true),
        initialFacts: runtimeFacts
      )
    } catch is CancellationError {
      preparedFujifilmSession?.terminate(reason: "gallery-admission-cancelled")
      protocolEngine.appendRuntimeMessage(
        cancellationDiagnostic(
          connectionSessionID: connectionSessionID,
          plan: executionState.plan,
          firstMissingBarrier: executionState.firstMissingBarrier
        )
      )
      throw CancellationError()
    } catch {
      preparedFujifilmSession?.terminate(reason: "gallery-admission-failed")
      let failure = error as? CameraStageFailure
      if failure?.isCancellation == true { throw CancellationError() }
      let issue = error as? IOSCameraConnectionIssue ?? IOSCameraConnectionIssue(
        step: executionState.firstMissingBarrier ?? .reconnectPairedBle,
        reason: failure?.code ?? error.localizedDescription
      )
      executionState.recordFailure(issue)
      protocolEngine.appendRuntimeMessage(
        terminalDiagnostic(
          connectionSessionID: connectionSessionID,
          plan: executionState.plan,
          firstMissingBarrier: executionState.firstMissingBarrier,
          error: issue
        )
      )
      if allowCompatibilityLab {
        throw CameraVendorCompatibilityLabAttemptFailure(
          issue: issue,
          formalRouteFailure: CameraCompatibilityLabFormalRouteFailure(
            firstMissingBarrier: executionState.firstMissingBarrier ?? issue.step,
            failedPlan: executionState.plan
          ),
          diagnosticHandler: { message in
            protocolEngine.appendRuntimeMessage(message)
          }
        )
      }
      throw issue
    }
    var handedOff = false
    defer {
      if !handedOff { preparedFujifilmSession?.terminate(reason: "gallery-admission-rejected") }
    }
    try Task.checkCancellation()
    guard let connectionSummary, let preparedFujifilmSession else {
      throw IOSCameraConnectionIssue(
        step: executionState.firstMissingBarrier ?? .joinCameraWifi,
        reason: "Fujifilm connection owner did not retain BLE summary or communication generation"
      )
    }
    let preparedConfirmedSteps = executionState.completedSteps
    guard connectionResult.session == preparedFujifilmSession.runtimeIdentity,
          case let .ptpInitAcknowledged(_, number, _)? = preparedFujifilmSession.terminalBarrierEvidence[.ptpInitAcknowledged],
          number == connectionResult.ptp.connectionNumber,
          preparedConfirmedSteps == IOSCameraConnectionStep.officialGalleryOrder else {
      throw IOSCameraConnectionIssue(
        step: executionState.firstMissingBarrier ?? .gallerySessionPrepared,
        reason: "图库会话与本次连接的确认记录不一致"
      )
    }

    let ptpSessionID = preparedFujifilmSession.sessionID
    guard !ptpSessionID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
      throw IOSCameraConnectionIssue(
        step: .gallerySessionPrepared,
        reason: "Gallery Session 准备完成后缺少有效的 PTP session"
      )
    }
    protocolEngine.appendRuntimeMessage(
      "[OBS] IOS_GALLERY_SESSION_PREPARED steps=" +
      preparedConfirmedSteps.map(\.androidDisplayName).joined(separator: "->")
    )
    protocolEngine.appendRuntimeMessage("[OBS] FUJIFILM_GALLERY_SESSION_PREPARED firstCatalogOwner=CatalogRuntime")
    protocolEngine.completeSuccessfulGalleryRouteSearch()

    let finalFacts = try await runtimeStateStore.facts.update(session: connectionResult.session) { previous in
      CameraRuntimeFacts(session: previous.session, observedIdentity: observedRuntimeIdentity,
        protocolFacts: preparedFujifilmSession.plan.protocolFacts, rawFacts: previous.rawFacts)
    }
    let operationalCapabilities = try await runtimeStateStore.galleryAdmission(for: finalFacts)
    try await runtimeStateStore.capabilities.install(operationalCapabilities)
    try Task.checkCancellation()
    handedOff = true
    return CameraVendorGalleryMainlineLoadResult(
      confirmedSteps: preparedConfirmedSteps,
      connectionSummary: connectionSummary,
      fujifilmSession: preparedFujifilmSession,
      capabilities: operationalCapabilities,
      runtimeFacts: finalFacts,
      runtimeStateStore: runtimeStateStore
    )
  }

  static func makeInitialDecision(
    connectionSessionID: UUID,
    compatibilityFacts: CameraCompatibilityFacts,
    compatibilityEnvironment: FujifilmCompatibilityEnvironment,
    forcedLabCandidate: CameraCompatibilityLabCandidate?
  ) throws -> CameraConnectionPlanDecision {
    let attemptEnvironment: FujifilmCompatibilityEnvironment
    if let forcedLabCandidate {
      attemptEnvironment = try compatibilityEnvironment.addingCompatibilityLabCandidate(
        forcedLabCandidate
      )
    } else {
      attemptEnvironment = compatibilityEnvironment
    }
    return try makeInitialDecision(
      connectionSessionID: connectionSessionID,
      compatibilityFacts: compatibilityFacts,
      attemptEnvironment: attemptEnvironment
    )
  }

  private static func makeInitialDecision(
    connectionSessionID: UUID,
    compatibilityFacts: CameraCompatibilityFacts,
    attemptEnvironment: FujifilmCompatibilityEnvironment
  ) throws -> CameraConnectionPlanDecision {
    return attemptEnvironment.resolve(
      protocolFacts: compatibilityFacts.protocolFacts,
      revising: CameraConnectionPlanVersion(
        id: CameraConnectionPlanID(
          rawValue: "connection-session-\(connectionSessionID.uuidString)"
        ),
        revision: 0
      )
    )
  }

  private func planResolutionDiagnostic(
    decision: CameraConnectionPlanDecision,
    connectionSessionID: String,
    observedIdentity: CameraObservedIdentity,
    revisionReason: CameraPlanRevisionReason? = nil,
    revisionSummary: CameraPlanRevisionSummary? = nil
  ) -> String {
    let plan = decision.plan
    return "[OBS] CAMERA_PLAN_RESOLUTION " +
      "connectionSessionID=\(connectionSessionID) planID=\(plan.id.rawValue) " +
      "revision=\(plan.revision) revisionReason=\(revisionReason?.rawValue ?? "initial") " +
      "fromRevision=\(revisionSummary.map { String($0.fromVersion.revision) } ?? "none") " +
      "changedStages=\(revisionSummary?.changedStages.map(\.rawValue).joined(separator: ",") ?? "none") " +
      "preservedLockedStages=\(revisionSummary?.preservedLockedStages.map(\.rawValue).joined(separator: ",") ?? "none") " +
      "factsComplete=\(decision.unresolvedFacts.isEmpty) " +
      "supportStatus=\(plan.supportStatus.rawValue) " +
      "compatibilityFamily=\(plan.protocolFacts.compatibilityFamily?.rawValue ?? "unknown") " +
      "model=\(observedIdentity.modelName ?? "unknown") " +
      "firmware=\(observedIdentity.firmwareVersion ?? "unknown") " +
      "matchedRules=\(decision.matchedRuleIDs.map(\.rawValue).joined(separator: ",")) " +
      "unresolvedFacts=\(decision.unresolvedFacts.map(\.rawValue).joined(separator: ","))"
  }

  private func barrierDiagnostic(event: CameraConnectionBarrierLifecycleEvent) -> String {
    let outcome: String
    switch event.outcome {
    case .began: outcome = "BEGIN"
    case .succeeded: outcome = "SUCCEEDED"
    case .notRequired: outcome = "NOT_REQUIRED"
    case .failed: outcome = "FAILED"
    case .cancelled: outcome = "CANCELLED"
    }
    return "[OBS] CONNECTION_BARRIER_\(outcome) " +
      "connectionSessionID=\(event.connectionSessionID.uuidString) " +
      "planID=\(event.planVersion.id.rawValue) revision=\(event.planVersion.revision) " +
      "step=\(event.step.rawValue)"
  }

  private func terminalDiagnostic(
    connectionSessionID: UUID,
    plan: CameraConnectionPlan,
    firstMissingBarrier: IOSCameraConnectionStep?,
    error: Error
  ) -> String {
    let firstMissingBarrier = firstMissingBarrier ?? .gallerySessionPrepared
    return "[OBS] CONNECTION_TERMINAL " +
      "connectionSessionID=\(connectionSessionID.uuidString) " +
      "firstMissingBarrier=\(firstMissingBarrier.rawValue) " +
      "planID=\(plan.id.rawValue) revision=\(plan.revision) " +
      "strategyID=\(strategyID(for: firstMissingBarrier, plan: plan)) " +
      "lastWireOutcome=\(diagnosticValue(error.localizedDescription)) " +
      "retryOwner=\(retryOwner(for: firstMissingBarrier).rawValue)"
  }

  private func cancellationDiagnostic(
    connectionSessionID: UUID,
    plan: CameraConnectionPlan,
    firstMissingBarrier: IOSCameraConnectionStep?
  ) -> String {
    let firstMissingBarrier = firstMissingBarrier ?? .gallerySessionPrepared
    return "[OBS] CONNECTION_CANCELLED " +
      "connectionSessionID=\(connectionSessionID.uuidString) " +
      "firstMissingBarrier=\(firstMissingBarrier.rawValue) " +
      "planID=\(plan.id.rawValue) revision=\(plan.revision) " +
      "reason=user-or-owner-cancel"
  }

  private func diagnosticValue(_ value: String) -> String {
    var allowed = CharacterSet.alphanumerics
    allowed.insert(charactersIn: "-._")
    return value.addingPercentEncoding(withAllowedCharacters: allowed) ?? "encoding-failed"
  }

  func recoverWithCompatibilityLab(
    failure: CameraVendorCompatibilityLabAttemptFailure,
    context: IOSCameraConnectionContext,
    publishStep: @escaping (IOSCameraConnectionStep) -> Void,
    performBleConnection: @escaping (
      @escaping (CameraCompatibilityFacts) throws -> ActivationStrategyDefinition
    ) async throws -> CameraVendorConnectionSummary,
    performTransferActivation: (@Sendable (CameraRuntimeSessionIdentity) async throws -> CameraTransferActivationResult)? = nil,
    compatibilityLabReset: @escaping CameraCompatibilityLab.ResetHandler,
    compatibilityLabAttempt: CompatibilityLabAttemptExecutor? = nil
  ) async throws -> CameraVendorGalleryMainlineLoadResult {
    let lab = try CameraCompatibilityLab(
      buildChannel: .current,
      candidateProvider: compatibilityLabCandidateProvider,
      diagnosticHandler: failure.diagnosticHandler
    )
    var recoveredResult: CameraVendorGalleryMainlineLoadResult?
    _ = await lab.run(
      formalRouteFailure: failure.formalRouteFailure,
      reset: compatibilityLabReset,
      executeProductionRoute: { candidate, revisedPlan in
        do {
          if let compatibilityLabAttempt {
            recoveredResult = try await compatibilityLabAttempt(candidate, revisedPlan)
          } else {
            recoveredResult = try await self.loadGallerySessionAttempt(
              context: context,
              publishStep: publishStep,
              performBleConnection: performBleConnection,
              performTransferActivation: performTransferActivation,
              forcedLabCandidate: candidate,
              allowCompatibilityLab: false
            )
          }
          return .succeeded
        } catch {
          return .failed
        }
      }
    )
    guard let recoveredResult else { throw failure.issue }
    return recoveredResult
  }

  private func strategyID(
    for step: IOSCameraConnectionStep,
    plan: CameraConnectionPlan
  ) -> String {
    switch CameraConnectionPlanStage.stage(for: step) {
    case .pairing: return plan.pairingStrategy.rawValue
    case .activation: return plan.activationStrategy.rawValue
    case .ptpInit: return plan.ptpInitStrategy.rawValue
    case .openSession: return "fujifilm-open-session"
    case .negotiation: return plan.negotiationStrategy.rawValue
    case .bootstrap: return plan.galleryBootstrapStrategy.rawValue
    case .initialCatalog: return plan.initialCatalogStrategy.rawValue
    case nil: return "unknown"
    }
  }

  private func retryOwner(
    for step: IOSCameraConnectionStep
  ) -> CameraConnectionRetryOwner {
    switch CameraConnectionPlanStage.stage(for: step) {
    case .pairing, .activation, .openSession, nil: return .protocolEngine
    case .ptpInit: return .ptpInitStrategy
    case .negotiation: return .negotiationStrategy
    case .bootstrap: return .galleryBootstrapStrategy
    case .initialCatalog: return .catalogRuntime
    }
  }

}
