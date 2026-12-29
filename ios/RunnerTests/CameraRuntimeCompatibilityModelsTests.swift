import XCTest
@testable import Runner

final class CameraRuntimeCompatibilityModelsTests: XCTestCase {
  func testProductionBluetoothServiceExposesGenerationBoundRuntimeFacts() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent()
      .deletingLastPathComponent()
    let source = try String(contentsOf: root
      .appendingPathComponent("Runner")
      .appendingPathComponent("FujifilmBleTransport.swift"))
    XCTAssertTrue(source.contains("func runtimeFacts(for peripheralID: UUID) -> CameraRuntimeFacts?"))
    XCTAssertTrue(source.contains("func runtimeGattFacts(for peripheralID: UUID) -> CameraBleGattFacts?"))
    XCTAssertTrue(source.contains("activeBluetoothConnectionToken?.generation == wirelessConnectionGeneration"))
    XCTAssertFalse(source.contains("runtimeFacts(for modelName:"))
  }

  func testMissingCapabilityIsUnknownUntilEvidenceExists() {
    let session = CameraRuntimeSessionIdentity(id: "test-session", generation: 1)
    let snapshot = CameraCapabilitySnapshot(session: session)

    XCTAssertEqual(snapshot.assessment(for: .wifiHandover).state, .unknown)
    XCTAssertNil(snapshot.assessment(for: .wifiHandover).evidenceStatus)
  }

  func testFactsStoreRejectsStaleGenerationAndKeepsCurrentFacts() async throws {
    let current = CameraRuntimeSessionIdentity(id: "facts-session", generation: 2)
    let store = CameraRuntimeFactsStore()
    let facts = CameraRuntimeFacts(
      session: current,
      observedIdentity: .unknown,
      protocolFacts: CameraProtocolFacts(
        compatibilityFamily: nil,
        advertisedServices: [],
        discoveredCharacteristics: ["current"]
      )
    )
    try await store.install(facts)
    let stale = CameraRuntimeFacts(
      session: CameraRuntimeSessionIdentity(id: current.id, generation: 1),
      observedIdentity: .unknown,
      protocolFacts: facts.protocolFacts
    )
    do {
      try await store.install(stale)
      XCTFail("Expected stale generation rejection")
    } catch let error as CameraRuntimeFactsStoreError {
      XCTAssertEqual(error, .staleGeneration)
    }
    let stored = await store.read(session: current)
    XCTAssertEqual(stored, facts)
  }

  func testProductionGalleryPathSharesRuntimeFactsAndEvidenceStore() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let loader = try String(contentsOf: root.appendingPathComponent(
      "Runner/CameraVendorGalleryMainlineSessionLoader.swift"
    ), encoding: .utf8)
    let bridge = try String(contentsOf: root.appendingPathComponent(
      "Runner/CameraVendorConnectFlowBridge.swift"
    ), encoding: .utf8)
    let transfer = try String(contentsOf: root.appendingPathComponent(
      "Runner/CameraSessionTransferExecutor.swift"
    ), encoding: .utf8)

    XCTAssertTrue(loader.contains("let runtimeStateStore = CameraRuntimeStateStore()"))
    XCTAssertTrue(loader.contains("runtimeStateStore: runtimeStateStore"))
    XCTAssertTrue(loader.contains("runtimeStateStore.capabilities.install"))
    XCTAssertTrue(bridge.contains("runtimeStateStore: destination.runtimeStateStore"))
    XCTAssertTrue(transfer.contains("runtimeStateStore: CameraRuntimeStateStore?"))
    XCTAssertTrue(transfer.contains("runtimeStateStore: runtimeStateStore"))
  }

  func testGalleryContractsDoNotLiveInBluetoothTransport() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let ble = try String(contentsOf: root.appendingPathComponent(
      "Runner/FujifilmBleTransport.swift"
    ), encoding: .utf8)
    let contracts = try String(contentsOf: root.appendingPathComponent(
      "Runner/CameraAdapters/Core/CameraGalleryTransportContracts.swift"
    ), encoding: .utf8)
    XCTAssertFalse(ble.contains("protocol CameraGalleryTransport"))
    XCTAssertTrue(contracts.contains("protocol CameraGalleryTransport"))
  }

  func testCapabilityResolverPreservesUnknownCapabilities() {
    let session = CameraRuntimeSessionIdentity(id: "capability-session", generation: 1)
    let facts = CameraRuntimeFacts(
      session: session,
      observedIdentity: .unknown,
      protocolFacts: CameraProtocolFacts(compatibilityFamily: nil, advertisedServices: [], discoveredCharacteristics: [])
    )
    let snapshot = CameraCapabilityResolver.resolve(
      facts: facts,
      assessments: [.blePairing: CameraCapabilityAssessment(
        capability: .blePairing,
        state: .supported,
        evidenceStatus: .verified,
        evidenceKeys: ["ack"]
      )]
    )
    XCTAssertEqual(snapshot.assessment(for: .blePairing).state, .supported)
    XCTAssertEqual(snapshot.assessment(for: .galleryEnumeration).state, .unknown)
  }

  func testOperationPlannerRequiresSupportedCapability() throws {
    let session = CameraRuntimeSessionIdentity(id: "operation-session", generation: 1)
    let unknown = CameraCapabilitySnapshot(session: session)
    XCTAssertThrowsError(try CameraOperationPlanner.make(
      session: session,
      kind: .gallery,
      capabilities: unknown
    ))
    let supported = CameraCapabilitySnapshot(session: session, assessments: [
      .galleryEnumeration: CameraCapabilityAssessment(
        capability: .galleryEnumeration,
        state: .supported,
        evidenceStatus: .verified,
        evidenceKeys: ["catalog"]
      )
    ])
    let plan = try CameraOperationPlanner.make(session: session, kind: .gallery, capabilities: supported)
    XCTAssertEqual(plan.session, session)
    XCTAssertTrue(plan.resources.contains(.ptpCommand))
  }

  func testGalleryBootstrapRequiresOnlyVerifiedPtpAndLeavesEnumerationUnknown() throws {
    let session = CameraRuntimeSessionIdentity(id: "bootstrap-session", generation: 1)
    let capabilities = CameraCapabilitySnapshot(session: session, assessments: [
      .ptpSession: CameraCapabilityAssessment(
        capability: .ptpSession,
        state: .supported,
        evidenceStatus: .verified,
        evidenceKeys: ["ptp-open"])
    ])

    let plan = try CameraOperationPlanner.make(
      session: session,
      kind: .galleryBootstrap,
      capabilities: capabilities)

    XCTAssertEqual(plan.capability.state, .unknown)
    XCTAssertEqual(plan.capability.evidenceStatus, nil)
    XCTAssertTrue(plan.resources.contains(.ptpCommand))
  }

  func testGalleryEnumerationPromotesOnlyAfterCatalogEvidence() async throws {
    let session = CameraRuntimeSessionIdentity(id: "catalog-session", generation: 2)
    let facts = CameraRuntimeFacts(
      session: session,
      observedIdentity: .unknown,
      protocolFacts: CameraProtocolFacts(
        compatibilityFamily: nil,
        advertisedServices: [],
        discoveredCharacteristics: []))
    let store = CameraRuntimeStateStore()
    try await store.facts.install(facts)
    await store.evidence.append(
      .ptpSessionOpened("9", session: session),
      session: session,
      stage: CameraConnectionStage.ptpOpen.rawValue)

    let admitted = try await store.galleryAdmission(for: facts)
    XCTAssertEqual(admitted.assessment(for: .ptpSession).state, .supported)
    XCTAssertEqual(admitted.assessment(for: .galleryEnumeration).state, .unknown)
    try await store.capabilities.install(admitted)

    let evidence = CameraStageEvidence(
      key: "gallery-catalog-ready-test",
      source: .ptpResponse,
      value: Data("items=2".utf8))
    try await store.markGalleryEnumerationVerified(session: session, evidence: evidence)

    let snapshot = await store.capabilities.read(session: session)
    XCTAssertEqual(snapshot?.assessment(for: .galleryEnumeration).state, .supported)
    XCTAssertEqual(snapshot?.assessment(for: .galleryEnumeration).evidenceKeys, [evidence.key])
  }

  func testOperationPlannerRejectsCapabilitySnapshotFromAnotherGeneration() throws {
    let session = CameraRuntimeSessionIdentity(id: "operation-session", generation: 4)
    let stale = CameraCapabilitySnapshot(
      session: CameraRuntimeSessionIdentity(id: session.id, generation: 3),
      assessments: [
        .galleryEnumeration: CameraCapabilityAssessment(
          capability: .galleryEnumeration,
          state: .supported,
          evidenceStatus: .verified,
          evidenceKeys: ["stale-catalog"]
        )
      ]
    )
    XCTAssertThrowsError(try CameraOperationPlanner.make(
      session: session,
      kind: .gallery,
      capabilities: stale
    )) { error in
      XCTAssertEqual(error as? CameraOperationPlannerError, .sessionMismatch)
    }
  }

  func testProductionLoaderUsesReservedCommunicationGeneration() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let loader = try String(contentsOf: root.appendingPathComponent(
      "Runner/CameraVendorGalleryMainlineSessionLoader.swift"
    ), encoding: .utf8)
    XCTAssertTrue(loader.contains("let reservedCommunicationGeneration = try protocolEngine.beginMainlineGalleryFetch()"))
    XCTAssertTrue(loader.contains("generation: reservedCommunicationGeneration"))
    XCTAssertFalse(loader.contains("generation: 0),\n      observedIdentity:"))
  }

  func testExperimentalRuleEvidenceDoesNotBecomeSupportedCapability() {
    let session = CameraRuntimeSessionIdentity(id: "test-session", generation: 1)
    let assessment = CameraCapabilityAssessment(
      capability: .blePairing,
      state: .unknown,
      evidenceStatus: .candidate,
      evidenceKeys: ["gatt.service.known"],
      reason: "Probe is incomplete"
    )
    let snapshot = CameraCapabilitySnapshot(
      session: session,
      assessments: [.blePairing: assessment]
    )

    XCTAssertEqual(snapshot.assessment(for: .blePairing).state, .unknown)
    XCTAssertEqual(snapshot.assessment(for: .blePairing).evidenceStatus, .candidate)
    XCTAssertFalse(snapshot.assessment(for: .blePairing).permitsSideEffects)
  }

  func testOnlyVerifiedSupportedCapabilityCanAuthorizeSideEffects() {
    let verified = CameraCapabilityAssessment(
      capability: .blePairing,
      state: .supported,
      evidenceStatus: .verified,
      evidenceKeys: ["pairing-ack"]
    )
    let experimental = CameraCapabilityAssessment(
      capability: .blePairing,
      state: .supported,
      evidenceStatus: .experimental,
      evidenceKeys: ["probe-only"]
    )

    XCTAssertTrue(verified.permitsSideEffects)
    XCTAssertFalse(experimental.permitsSideEffects)
  }

  func testProductionAdapterDoesNotPretendUnadaptedStagesSucceeded() async throws {
    let adapter = CameraProductionEngineAdapters.productionProbeOnly
    let session = CameraRuntimeSessionIdentity(id: "adapter-test", generation: 4)
    let facts = CameraRuntimeFacts(
      session: session,
      observedIdentity: .unknown,
      protocolFacts: CameraProtocolFacts(
        compatibilityFamily: nil,
        advertisedServices: [],
        discoveredCharacteristics: ["REPLAY-CHARACTERISTIC"]
      ),
      rawFacts: [CameraRuntimeFact(
        key: "gatt.characteristics",
        value: Data("REPLAY-CHARACTERISTIC".utf8),
        source: .gattDiscovery
      )]
    )
    let registry = CameraCompatibilityRegistry(
      schemaVersion: 1,
      version: "adapter-test",
      rules: [CameraCompatibilityRule(
        id: CameraCompatibilityRuleID(rawValue: "adapter-test"),
        priority: 0,
        supportStatus: .verified,
        compatibilityFamily: nil,
        requiredServices: [],
        requiredCharacteristics: ["REPLAY-CHARACTERISTIC"],
        responsePredicate: nil,
        selection: CameraStrategySelection(
          pairingStrategy: PairingStrategyID(rawValue: "pair"),
          activationStrategy: ActivationStrategyID(rawValue: "activation"),
          ptpInitStrategy: PtpInitStrategyID(rawValue: "ptp"),
          negotiationStrategy: .notRequiredCurrentBaseline,
          galleryBootstrapStrategy: .unsupported,
          initialCatalogStrategy: .unsupported
        )
      )]
    )
    let probe = try await adapter.probe(facts: facts, registry: registry)
    XCTAssertTrue(probe.capabilities.assessment(for: .blePairing).permitsSideEffects)
    do {
      _ = try await adapter.pair(plan: probe.plan, session: session)
      XCTFail("Unadapted pairing must not report success")
    } catch let failure as CameraStageFailure {
      XCTAssertEqual(failure.stage, .pairing)
      XCTAssertEqual(failure.code, "production-engine-not-adapted")
      XCTAssertEqual(failure.session, session)
    }
  }

  func testProductionEngineAdapterDoesNotRouteThroughLegacyOrchestrator() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let source = try String(contentsOf: root
      .appendingPathComponent("Runner/CameraCore/Connection/CameraProductionEngineAdapters.swift"), encoding: .utf8)
    XCTAssertFalse(source.contains("CameraConnectionOrchestrator"))
    XCTAssertTrue(source.contains("production-engine-not-adapted"))
    XCTAssertTrue(source.contains("CameraStageFailure"))
  }

  func testProductionConnectionFacadeDoesNotRouteThroughLegacyOrchestrator() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let source = try String(contentsOf: root
      .appendingPathComponent("Runner/CameraCore/Connection/CameraProductionConnectionFacade.swift"), encoding: .utf8)
    XCTAssertFalse(source.contains("CameraConnectionOrchestrator"))
    XCTAssertTrue(source.contains("CameraConnectionEngine"))
    XCTAssertTrue(source.contains("CameraConnectionResult"))
  }

  func testProductionBridgeDoesNotConstructLegacyOrchestrator() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let source = try String(contentsOf: root
      .appendingPathComponent("Runner/CameraVendorConnectFlowBridge.swift"), encoding: .utf8)
    XCTAssertFalse(source.contains("CameraConnectionOrchestrator("))
  }

  func testProductionGalleryTransportRequiresUnifiedOperationExecutor() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let bridge = try String(contentsOf: root.appendingPathComponent("Runner/CameraVendorConnectFlowBridge.swift"), encoding: .utf8)
    let transport = try String(contentsOf: root.appendingPathComponent("Runner/CameraSessionTransferExecutor.swift"), encoding: .utf8)
    XCTAssertFalse(bridge.contains("legacyLeaseFallbackAllowed"))
    XCTAssertTrue(transport.contains("operationExecutorMissing"))
    XCTAssertTrue(transport.contains("CameraSessionOperationExecutor("))
    XCTAssertTrue(transport.contains("guard fujifilmSession == nil"))
  }

  func testGalleryAndDownloadLayersDoNotReferenceConcreteBleTransport() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Runner")
    let files = FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil)?
      .compactMap { $0 as? URL }
      .filter { url in
        guard url.pathExtension == "swift" else { return false }
        let path = url.path
        return path.contains("/CameraCore/Gallery/") ||
          path.contains("/CameraCore/Download/") ||
          path.contains("/Native") ||
          path.hasSuffix("/CameraSessionRuntime.swift") ||
          path.hasSuffix("/CameraSessionTransferExecutor.swift")
      } ?? []
    for file in files {
      let source = try String(contentsOf: file, encoding: .utf8)
      XCTAssertFalse(
        source.contains("FujifilmBleTransport"),
        "Gallery/Download layer references concrete BLE transport at \(file.lastPathComponent)"
      )
    }
  }

  func testPtpStrategyMethodsStayBehindTypedFujifilmAdapters() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Runner")
    let allowedSuffixes = [
      "/CameraAdapters/Core/CameraAdapter.swift",
      "/FujifilmGalleryEngine.swift",
      "/FujifilmPtpGalleryProtocolAdapter.swift",
      "/FujifilmPtpObjectTransferAdapter.swift",
      "/FujifilmPtpWireTransport.swift",
      "/FujifilmPtpSessionEngine.swift",
    ]
    let forbiddenTokens = [
      "cameraVendorInitialCatalogSnapshot(",
      "cameraVendorCatalogSnapshot(",
      "cameraVendorMutateGallery(",
      "cameraVendorGalleryCapabilities(",
      "prepareCameraVendorLegacyGalleryLoad(",
      "objectFile(",
    ]
    let files = FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil)?
      .compactMap { $0 as? URL }
      .filter { $0.pathExtension == "swift" && !allowedSuffixes.contains(where: $0.path.hasSuffix) } ?? []
    for file in files {
      let source = try String(contentsOf: file, encoding: .utf8)
      for token in forbiddenTokens {
        XCTAssertFalse(
          source.contains(token),
          "PTP strategy method \(token) leaked into \(file.lastPathComponent)"
        )
      }
    }
  }

  func testBluetoothServiceExposesAsyncPairingPhaseWithoutActivationRoute() throws {
    let root = URL(fileURLWithPath: #filePath)
      .deletingLastPathComponent().deletingLastPathComponent()
    let source = try String(contentsOf: root.appendingPathComponent("Runner/FujifilmBleTransport.swift"), encoding: .utf8)
    XCTAssertTrue(source.contains("func beginRememberedConnection("))
    XCTAssertTrue(source.contains("ready(summary.withVerifiedSteps("))
    XCTAssertFalse(source.contains("func beginBlePairingPhase("))
    XCTAssertFalse(source.contains("coordinatorOwnsTransferActivation"))
  }

  func testStageFailurePreservesStageRetryOwnerSessionAndCancellation() throws {
    let session = CameraRuntimeSessionIdentity(id: "test-session", generation: 7)
    let failure = CameraStageFailure(
      stage: .networkJoin,
      code: "ssid-not-observed",
      retryOwner: .wifiHandover,
      session: session,
      evidence: [CameraStageEvidence(key: "ssid", source: .wifiAssociation)],
      isCancellation: false
    )

    let data = try JSONEncoder().encode(failure)
    let decoded = try JSONDecoder().decode(CameraStageFailure.self, from: data)
    XCTAssertEqual(decoded, failure)
    XCTAssertEqual(decoded.session.generation, 7)
  }
}

final class CameraConnectionCoordinatorTests: XCTestCase {
  func testVerifiedPlanRunsInjectedStagesAndReturnsTheirEvidence() async throws {
    let replay = ConnectionReplay()
    let coordinator = makeCoordinator(replay)
    let facts = replay.facts()

    let result = try await coordinator.connect(
      intent: CameraConnectionIntent(session: facts.session),
      initialFacts: facts
    )

    XCTAssertEqual(replay.calls, [.protocolProbe, .pairing, .networkJoin, .ptpOpen])
    XCTAssertEqual(result.session, facts.session)
    XCTAssertEqual(result.pairing.evidence.map(\.key), ["pairing"])
    XCTAssertEqual(result.handover.evidence.map(\.key), ["association"])
    XCTAssertEqual(result.ptp.evidence.map(\.key), ["ptp-session-opened-7"])
    XCTAssertEqual(result.ptp.connectionNumber, 7)
  }

  func testUnknownCapabilityStopsBeforePairingWrite() async {
    let replay = ConnectionReplay()
    replay.pairingState = .unknown

    await assertFailure(replay, stage: .protocolProbe, code: "connection-strategy-unavailable")
    XCTAssertEqual(replay.calls, [.protocolProbe])
  }

  func testOldGenerationCannotAdvanceToPtp() async {
    let replay = ConnectionReplay()
    replay.handoverSession = CameraRuntimeSessionIdentity(id: "camera", generation: 1)

    await assertFailure(replay, stage: .networkJoin, code: "session-mismatch")
    XCTAssertEqual(replay.calls, [.protocolProbe, .pairing, .networkJoin])
  }

  func testStaticPtpEvidenceCannotReportConnectionReady() async {
    let replay = ConnectionReplay()
    replay.ptpEvidence = [CameraStageEvidence(key: "open-session", source: .staticAnalysis)]

    await assertFailure(replay, stage: .ptpOpen, code: "missing-stage-evidence")
  }

  func testReportedStageFailureRetainsRetryOwnerAndEvidence() async {
    let replay = ConnectionReplay()
    let failure = CameraStageFailure(
      stage: .wifiActivation,
      code: "activation-timeout",
      retryOwner: .wifiHandover,
      session: replay.facts().session,
      evidence: [CameraStageEvidence(key: "activation-progress", source: .bleNotification)]
    )
    replay.handoverError = failure

    let actual = await assertFailure(replay, stage: .wifiActivation, code: "activation-timeout")
    XCTAssertEqual(actual, failure)
    XCTAssertEqual(replay.calls, [.protocolProbe, .pairing, .networkJoin])
  }

  func testCancellationStopsBeforeTheNextStage() async {
    let replay = ConnectionReplay()
    replay.cancelDuringPairing = true

    let failure = await assertFailure(replay, stage: .pairing, code: "cancelled")
    XCTAssertEqual(failure?.isCancellation, true)
    XCTAssertEqual(replay.calls, [.protocolProbe, .pairing])
  }

  private func makeCoordinator(_ replay: ConnectionReplay) -> CameraConnectionCoordinator {
    CameraConnectionCoordinator(
      registry: replay.registry,
      probeEngine: replay,
      pairingExecutor: replay,
      wifiEngine: replay,
      ptpEngine: replay
    )
  }

  @discardableResult
  private func assertFailure(
    _ replay: ConnectionReplay,
    stage: CameraConnectionStage,
    code: String
  ) async -> CameraStageFailure? {
    let facts = replay.facts()
    do {
      _ = try await makeCoordinator(replay).connect(
        intent: CameraConnectionIntent(session: facts.session),
        initialFacts: facts
      )
      XCTFail("Expected failure at \(stage)")
    } catch let failure as CameraStageFailure {
      XCTAssertEqual(failure.stage, stage)
      XCTAssertEqual(failure.code, code)
      XCTAssertEqual(failure.session, facts.session)
      return failure
    } catch {
      XCTFail("Unexpected error: \(error)")
    }
    return nil
  }
}

final class CameraOperationLeaseStoreTests: XCTestCase {
  func testCommandResourceIsExclusiveWithinSameGeneration() async throws {
    let session = CameraRuntimeSessionIdentity(id: "camera", generation: 1)
    let store = CameraOperationLeaseStore(session: session)
    let first = try await store.acquire(
      session: session,
      kind: .gallery,
      resources: [.ptpCommand]
    )

    do {
      _ = try await store.acquire(
        session: session,
        kind: .download,
        resources: [.ptpCommand]
      )
      XCTFail("A command resource must not be shared")
    } catch let error as CameraOperationLeaseError {
      XCTAssertEqual(error, .resourceConflict(.ptpCommand))
    }

    try await store.release(first)
    let second = try await store.acquire(
      session: session,
      kind: .download,
      resources: [.ptpCommand]
    )
    XCTAssertEqual(second.kind, .download)
  }

  func testDifferentResourcesCanBeHeldTogether() async throws {
    let session = CameraRuntimeSessionIdentity(id: "camera", generation: 2)
    let store = CameraOperationLeaseStore(session: session)
    _ = try await store.acquire(
      session: session,
      kind: .liveView,
      resources: [.ptpEvent, .ptpData]
    )
    let gallery = try await store.acquire(
      session: session,
      kind: .gallery,
      resources: [.ptpCommand]
    )
    XCTAssertEqual(gallery.resources, [.ptpCommand])
  }

  func testGenerationMismatchCannotShareResources() async throws {
    let session = CameraRuntimeSessionIdentity(id: "camera", generation: 1)
    let store = CameraOperationLeaseStore(session: session)
    _ = try await store.acquire(
      session: session,
      kind: .gallery,
      resources: [.ptpCommand]
    )

    do {
      _ = try await store.acquire(
        session: CameraRuntimeSessionIdentity(id: "camera", generation: 2),
        kind: .download,
        resources: [.ptpCommand]
      )
      XCTFail("A stale generation must not reuse an active resource")
    } catch let error as CameraOperationLeaseError {
      XCTAssertEqual(error, .generationMismatch)
    }
  }

  func testCaptureCompletionCarriesDownloadHandoff() throws {
    let session = CameraRuntimeSessionIdentity(id: "camera", generation: 3)
    let handoff = CameraDownloadHandoff(
      session: session,
      captureOperationID: UUID(),
      objectHandle: 0x10000001,
      expectedLength: 1024
    )
    let event = CameraOperationEvent.captureCompleted(handoff)
    let data = try JSONEncoder().encode(event)
    XCTAssertEqual(try JSONDecoder().decode(CameraOperationEvent.self, from: data), event)
  }
}

final class CameraReplayTransportTests: XCTestCase {
  func testReplayPreservesMainlineStageOrder() async throws {
    let transport = CameraReplayTransport(events: [
      CameraReplayEvent(stage: .ble, key: "pairing-complete", source: .bleNotification),
      CameraReplayEvent(stage: .wifi, key: "ap-ready", source: .wifiAssociation),
      CameraReplayEvent(stage: .ptp, key: "open-session", source: .ptpResponse),
      CameraReplayEvent(stage: .gallery, key: "object-list", source: .ptpResponse),
      CameraReplayEvent(stage: .download, key: "file-validated", source: .fileValidation),
    ])

    let ble = try await transport.next(expected: .ble)
    let wifi = try await transport.next(expected: .wifi)
    let ptp = try await transport.next(expected: .ptp)
    let gallery = try await transport.next(expected: .gallery)
    let download = try await transport.next(expected: .download)
    XCTAssertEqual(ble.key, "pairing-complete")
    XCTAssertEqual(wifi.key, "ap-ready")
    XCTAssertEqual(ptp.key, "open-session")
    XCTAssertEqual(gallery.key, "object-list")
    XCTAssertEqual(download.key, "file-validated")
    let exhausted = await transport.isExhausted()
    XCTAssertTrue(exhausted)
  }

  func testReplayRejectsOutOfOrderStage() async throws {
    let transport = CameraReplayTransport(events: [
      CameraReplayEvent(stage: .wifi, key: "ap-ready")
    ])

    do {
      _ = try await transport.next(expected: .ptp)
      XCTFail("The replay must enforce stage ordering")
    } catch let error as CameraReplayTransportError {
      XCTAssertEqual(error, .unexpectedStage(expected: .ptp, actual: .wifi))
    }
  }

  func testReplayRejectsMissingEventAndInvalidKey() async throws {
    let exhausted = CameraReplayTransport(events: [])
    do {
      _ = try await exhausted.next(expected: .ble)
      XCTFail("An empty replay must be exhausted")
    } catch let error as CameraReplayTransportError {
      XCTAssertEqual(error, .exhausted)
    }

    let invalid = CameraReplayTransport(events: [CameraReplayEvent(stage: .ble, key: "")])
    do {
      _ = try await invalid.next(expected: .ble)
      XCTFail("An event without a key must be rejected")
    } catch let error as CameraReplayTransportError {
      XCTAssertEqual(error, .invalidEvent)
    }
  }
}

final class CameraBleEngineTests: XCTestCase {
  func testBleEnginePublishesRuntimeGattFactsWithoutChoosingPairingPayload() async throws {
    let adapter = BleReplayAdapter()
    let engine = CameraBleEngine(adapter: adapter)
    let peripheralID = UUID()
    let session = CameraRuntimeSessionIdentity(id: "camera", generation: 9)
    let advertisement = CameraBleAdvertisementFacts(
      peripheralID: peripheralID,
      name: "FUJIFILM-CAMERA",
      advertisedServices: ["SERVICE-FILE-TRANSFER"],
      manufacturerData: Data([1, 2, 3])
    )

    let result = try await engine.discover(advertisement: advertisement, session: session)
    XCTAssertEqual(result.session, session)
    XCTAssertEqual(result.facts.protocolFacts.discoveredCharacteristics, ["AP_STATE", "PAIRING"])
    XCTAssertEqual(result.evidence.map(\.key), ["ble-connected", "gatt-discovered"])
    XCTAssertEqual(adapter.calls, [.connect(peripheralID), .discover(peripheralID)])
  }

  func testBleEngineRejectsEmptyGattAndDisconnects() async throws {
    let adapter = BleReplayAdapter(gatt: CameraBleGattFacts(
      services: [], characteristics: [], readable: [], writable: [], notifiable: []
    ))
    let engine = CameraBleEngine(adapter: adapter)
    let peripheralID = UUID()
    let session = CameraRuntimeSessionIdentity(id: "camera", generation: 10)
    let advertisement = CameraBleAdvertisementFacts(
      peripheralID: peripheralID,
      name: nil,
      advertisedServices: ["SERVICE-FILE-TRANSFER"],
      manufacturerData: nil
    )

    do {
      _ = try await engine.discover(advertisement: advertisement, session: session)
      XCTFail("Empty GATT facts must fail before pairing writes")
    } catch let failure as CameraStageFailure {
      XCTAssertEqual(failure.code, "gatt-discovery-empty")
    }
    XCTAssertEqual(adapter.calls, [.connect(peripheralID), .discover(peripheralID), .disconnect(peripheralID)])
  }
}

final class CameraBlePairingExecutorTests: XCTestCase {
  func testStrategyOwnsPayloadWhileExecutorOwnsGattOrdering() async throws {
    let adapter = PairingReplayAdapter()
    let executor = CameraBlePairingExecutor(adapter: adapter)
    let peripheralID = UUID()
    let session = CameraRuntimeSessionIdentity(id: "camera", generation: 11)
    let gatt = CameraBleGattFacts(
      services: ["FUJI"],
      characteristics: ["READ", "WRITE", "NOTIFY"],
      readable: ["READ"], writable: ["WRITE"], notifiable: ["NOTIFY"]
    )
    let base = CameraRuntimeFacts(
      session: session,
      observedIdentity: .unknown,
      protocolFacts: CameraProtocolFacts(
        compatibilityFamily: nil, advertisedServices: ["FUJI"], discoveredCharacteristics: gatt.characteristics
      )
    )
    let result = try await executor.execute(
      strategy: PairingReplayStrategy(), gatt: gatt, peripheralID: peripheralID,
      session: session, baseFacts: base
    )
    XCTAssertEqual(result.strategy, PairingStrategyID(rawValue: "replay"))
    XCTAssertEqual(adapter.calls, [
      .read("READ"), .write("WRITE", Data([1, 2])), .subscribe("NOTIFY")
    ])
    XCTAssertEqual(result.facts.rawFacts.count, 1)
  }
}

private struct PairingReplayStrategy: CameraBlePairingStrategy {
  let id = PairingStrategyID(rawValue: "replay")

  func makeOperations(gatt: CameraBleGattFacts) throws -> [CameraBleOperation] {
    [.read("READ"), .write("WRITE", Data([1, 2])), .subscribe("NOTIFY")]
  }

  func accepts(notification characteristic: String, value: Data) -> Bool { characteristic == "NOTIFY" }
}

private final class PairingReplayAdapter: CameraBlePlatformAdapter {
  enum Call: Equatable {
    case read(String)
    case write(String, Data)
    case subscribe(String)
  }
  private(set) var calls: [Call] = []
  func connect(peripheralID: UUID) async throws {}
  func discoverGatt(peripheralID: UUID) async throws -> CameraBleGattFacts {
    CameraBleGattFacts(services: [], characteristics: [], readable: [], writable: [], notifiable: [])
  }
  func read(peripheralID: UUID, characteristic: String) async throws -> Data {
    calls.append(.read(characteristic)); return Data([9])
  }
  func write(peripheralID: UUID, characteristic: String, value: Data) async throws {
    calls.append(.write(characteristic, value))
  }
  func subscribe(peripheralID: UUID, characteristic: String) async throws {
    calls.append(.subscribe(characteristic))
  }
  func disconnect(peripheralID: UUID) async {}
}

private final class BleReplayAdapter: CameraBlePlatformAdapter {
  enum Call: Equatable {
    case connect(UUID)
    case discover(UUID)
    case disconnect(UUID)
  }

  private(set) var calls: [Call] = []
  let gatt: CameraBleGattFacts

  init(
    gatt: CameraBleGattFacts = CameraBleGattFacts(
      services: ["FUJI-SERVICE"],
      characteristics: ["AP_STATE", "PAIRING"],
      readable: ["AP_STATE"],
      writable: ["PAIRING"],
      notifiable: ["AP_STATE"]
    )
  ) {
    self.gatt = gatt
  }

  func connect(peripheralID: UUID) async throws { calls.append(.connect(peripheralID)) }

  func discoverGatt(peripheralID: UUID) async throws -> CameraBleGattFacts {
    calls.append(.discover(peripheralID))
    return gatt
  }

  func read(peripheralID: UUID, characteristic: String) async throws -> Data { Data() }
  func write(peripheralID: UUID, characteristic: String, value: Data) async throws {}
  func subscribe(peripheralID: UUID, characteristic: String) async throws {}
  func disconnect(peripheralID: UUID) async { calls.append(.disconnect(peripheralID)) }
}

final class CameraSessionOperationExecutorTests: XCTestCase {
  func testOperationAndGalleryRejectMissingUnrelatedAndStaleOpenProof() async throws {
    let connection = try await connect()
    let session = connection.session
    let stale = CameraRuntimeSessionIdentity(id: session.id, generation: session.generation - 1)
    let invalid: [[CameraStageEvidence]] = [
      [],
      [.init(key: "ptp-init-ack", source: .ptpResponse)],
      [.init(key: "ptp-session-opened-7", source: .ptpResponse)],
      [.ptpSessionOpened("7", session: stale)],
      [.ptpSessionOpened("  ", session: session)]
    ]
    for events in invalid {
      let state = CameraRuntimeStateStore()
      try await state.facts.install(connection.facts)
      try await state.capabilities.install(connection.capabilities)
      for event in events {
        await state.evidence.append(event, session: session, stage: CameraConnectionStage.ptpOpen.rawValue)
      }
      do {
        _ = try await state.galleryAdmission(for: connection.facts)
        XCTFail("Gallery must require a current opened session")
      } catch let error as CameraRuntimeFactsStoreError {
        XCTAssertEqual(error, .missingSession)
      }
      let executor = CameraSessionOperationExecutor(session: session, runtimeStateStore: state)
      for kind in [CameraOperationKind.gallery, .download] {
        let operation = ReplayOperation(kind: kind) { _ in
          XCTFail("Must reject before the engine sends a command")
          throw CameraReplayTransportError.invalidEvent
        }
        do {
          _ = try await executor.start(operation, session: session)
          XCTFail("Expected admission failure")
        } catch let error as CameraOperationExecutionError {
          XCTAssertEqual(error, .capabilityUnavailable(kind.capability, .unknown))
        }
      }
    }
  }

  func testNewGenerationRetiresOldProofAndRejectsLateAppend() async throws {
    let store = CameraStageEvidenceStore()
    let old = CameraRuntimeSessionIdentity(id: "camera", generation: 1)
    let new = CameraRuntimeSessionIdentity(id: old.id, generation: 2)
    let stage = CameraConnectionStage.ptpOpen.rawValue
    for session in [old, new, old] {
      await store.append(.ptpSessionOpened("7", session: session), session: session, stage: stage)
    }
    let oldEvents = await store.evidence(session: old, stage: stage)
    let newEvents = await store.evidence(session: new, stage: stage)
    XCTAssertTrue(oldEvents.isEmpty)
    XCTAssertEqual(newEvents, [.ptpSessionOpened("7", session: new)])
  }

  func testFourOperationsUseConnectionAndReleaseExclusiveResources() async throws {
    let connection = try await connect()
    let executor = try await makeOperationFixture(session: connection.session, capabilities: connection.capabilities, facts: connection.facts, evidence: connection.ptp.evidence)
    let fixtures: [(CameraOperationKind, CameraReplayEvent)] = [
      (.gallery, .init(stage: .gallery, key: "catalog", source: .ptpResponse)),
      (.download, .init(stage: .download, key: "file-validated", source: .fileValidation)),
      (.remoteStillCapture, .init(stage: .remoteCapture, key: "object-created", source: .ptpResponse)),
      (.liveView, .init(stage: .liveView, key: "frame", payload: Data([1]), source: .ptpResponse)),
    ]
    let transport = CameraReplayTransport(events: fixtures.map { $0.1 })

    for (kind, expectedEvent) in fixtures {
      let operationID = UUID()
      let engine = ReplayOperation(kind: kind) { lease in
        XCTAssertEqual(lease.session, connection.session)
        XCTAssertEqual(lease.kind, kind)
        XCTAssertEqual(lease.operationID, operationID)
        XCTAssertEqual(lease.resources, kind == .gallery || kind == .download ? [.ptpCommand] : CameraOperationPlanner.resources(for: kind))
        return try await transport.next(expected: expectedEvent.stage)
      }
      let event = try await executor.start(engine, session: connection.session, operationID: operationID)
      XCTAssertEqual(event, expectedEvent)
    }
    let exhausted = await transport.isExhausted()
    XCTAssertTrue(exhausted)
  }

  func testMissingCapabilityAndWrongGenerationLeaveReplayUntouched() async throws {
    let connection = try await connect(excluding: [.liveView])
    let executor = try await makeOperationFixture(session: connection.session, capabilities: connection.capabilities, facts: connection.facts, evidence: connection.ptp.evidence)
    let transport = CameraReplayTransport(events: [.init(stage: .liveView, key: "frame")])
    let liveView = ReplayOperation(kind: .liveView) { _ in
      try await transport.next(expected: .liveView)
    }
    do {
      _ = try await executor.start(liveView, session: connection.session)
      XCTFail("Unknown Live View capability must prevent execution")
    } catch let error as CameraOperationExecutionError {
      XCTAssertEqual(error, .capabilityUnavailable(.liveView, .unknown))
    }

    let stale = CameraRuntimeSessionIdentity(id: connection.session.id, generation: 1)
    let gallery = ReplayOperation(kind: .gallery) { _ in
      try await transport.next(expected: .liveView)
    }
    do {
      _ = try await executor.start(gallery, session: stale)
      XCTFail("Old generations must not reach the engine")
    } catch let error as CameraOperationLeaseError {
      XCTAssertEqual(error, .generationMismatch)
    }
    let event = try await transport.next(expected: .liveView)
    XCTAssertEqual(event.key, "frame")
  }

  func testInvalidationDiscardsResultAndPreventsFurtherOperations() async throws {
    let connection = try await connect()
    let executor = try await makeOperationFixture(session: connection.session, capabilities: connection.capabilities, facts: connection.facts, evidence: connection.ptp.evidence)
    let engine = ReplayOperation(kind: .gallery) { _ in
      await executor.invalidate()
      return CameraReplayEvent(stage: .gallery, key: "stale-catalog", source: .ptpResponse)
    }
    do {
      _ = try await executor.start(engine, session: connection.session)
      XCTFail("An invalidated session must discard pending results")
    } catch let error as CameraOperationLeaseError {
      XCTAssertEqual(error, .sessionInvalidated)
    }
    do {
      _ = try await executor.start(engine, session: connection.session)
      XCTFail("The invalidated session must stay closed")
    } catch let error as CameraOperationLeaseError {
      XCTAssertEqual(error, .sessionInvalidated)
    }
  }

  func testReplayFailureAndCancellationReleaseTheLease() async throws {
    let connection = try await connect()
    let executor = try await makeOperationFixture(session: connection.session, capabilities: connection.capabilities, facts: connection.facts, evidence: connection.ptp.evidence)
    let transport = CameraReplayTransport(events: [.init(stage: .gallery, key: "catalog")])
    let failingEngine = ReplayOperation(kind: .download) { _ in
      try await transport.next(expected: .download)
    }
    do {
      _ = try await executor.start(failingEngine, session: connection.session)
      XCTFail("Expected replay order failure")
    } catch let error as CameraReplayTransportError {
      XCTAssertEqual(error, .unexpectedStage(expected: .download, actual: .gallery))
    }

    let cancelledEngine = ReplayOperation(kind: .gallery) { _ in
      withUnsafeCurrentTask { $0?.cancel() }
      return CameraReplayEvent(stage: .gallery, key: "cancelled-catalog")
    }
    let task = Task { try await executor.start(cancelledEngine, session: connection.session) }
    do {
      _ = try await task.value
      XCTFail("Cancelled operations must discard their results")
    } catch is CancellationError {}

    let engine = ReplayOperation(kind: .gallery) { _ in
      try await transport.next(expected: .gallery)
    }
    let event = try await executor.start(engine, session: connection.session)
    XCTAssertEqual(event.key, "catalog")
  }

  private func connect(excluding: Set<CameraCapability> = []) async throws -> CameraConnectionResult {
    let replay = ConnectionReplay()
    replay.operationCapabilities = Set([
      CameraCapability.galleryEnumeration, .imageDownload, .remoteStillCapture, .liveView, .openCapture, .throughPicture, .captureEventPolling, .captureObjectDownload,
    ]).subtracting(excluding)
    let facts = replay.facts()
    return try await CameraConnectionCoordinator(
      registry: replay.registry,
      probeEngine: replay,
      pairingExecutor: replay,
      wifiEngine: replay,
      ptpEngine: replay
    ).connect(intent: CameraConnectionIntent(session: facts.session), initialFacts: facts)
  }
}

private struct ReplayOperation: CameraOperationEngine {
  let kind: CameraOperationKind
  let resources: Set<CameraOperationResource> = [.ptpCommand]
  let run: (CameraOperationLease) async throws -> CameraReplayEvent

  func execute(lease: CameraOperationLease) async throws -> CameraReplayEvent {
    try await run(lease)
  }
}

private final class ConnectionReplay:
  CameraProtocolProbeEngine, CameraPairingStrategyExecutor, CameraWifiHandoverEngine,
  CameraPtpSessionEngine
{
  private(set) var calls: [CameraConnectionStage] = []
  var pairingState = CameraCapabilityState.supported
  var operationCapabilities: Set<CameraCapability> = []
  var handoverSession: CameraRuntimeSessionIdentity?
  var handoverError: CameraStageFailure?
  var cancelDuringPairing = false
  var ptpEvidence: [CameraStageEvidence]?

  let registry = CameraCompatibilityRegistry(
    schemaVersion: 1,
    version: "replay",
    rules: [
      CameraCompatibilityRule(
        id: CameraCompatibilityRuleID(rawValue: "replay"),
        priority: 0,
        supportStatus: .verified,
        compatibilityFamily: nil,
        requiredServices: [],
        requiredCharacteristics: ["REPLAY-CHARACTERISTIC"],
        responsePredicate: nil,
        selection: CameraStrategySelection(
          pairingStrategy: PairingStrategyID(rawValue: "replay-pairing"),
          activationStrategy: ActivationStrategyID(rawValue: "replay-activation"),
          ptpInitStrategy: PtpInitStrategyID(rawValue: "replay-ptp"),
          negotiationStrategy: .notRequiredCurrentBaseline,
          galleryBootstrapStrategy: .unsupported,
          initialCatalogStrategy: .unsupported
        )
      ),
    ]
  )

  func facts(
    session: CameraRuntimeSessionIdentity = CameraRuntimeSessionIdentity(id: "camera", generation: 2)
  ) -> CameraRuntimeFacts {
    CameraRuntimeFacts(
      session: session,
      observedIdentity: .unknown,
      protocolFacts: CameraProtocolFacts(
        compatibilityFamily: nil,
        advertisedServices: [],
        discoveredCharacteristics: ["REPLAY-CHARACTERISTIC"]
      )
    )
  }

  func probe(
    facts: CameraRuntimeFacts,
    registry: CameraCompatibilityRegistry
  ) async throws -> CameraProtocolProbeResult {
    calls.append(.protocolProbe)
    var assessments = [
      CameraCapability.blePairing: CameraCapabilityAssessment(
        capability: .blePairing,
        state: pairingState,
        evidenceStatus: .verified
      ),
    ]
    for capability in operationCapabilities {
      assessments[capability] = CameraCapabilityAssessment(
        capability: capability,
        state: .supported,
        evidenceStatus: .verified
      )
    }
    return CameraProtocolProbeResult(
      facts: facts,
      capabilities: CameraCapabilitySnapshot(
        session: facts.session,
        assessments: assessments
      ),
      plan: CameraConnectionPlanResolver.resolve(protocolFacts: facts.protocolFacts, registry: registry)
    )
  }

  func pair(
    plan: CameraConnectionPlanDecision,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraPairingResult {
    calls.append(.pairing)
    if cancelDuringPairing {
      withUnsafeCurrentTask { $0?.cancel() }
    }
    return CameraPairingResult(
      session: session,
      facts: facts(session: session),
      evidence: [CameraStageEvidence(key: "pairing", source: .bleNotification)]
    )
  }

  func handover(
    pairing: CameraPairingResult,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraWifiHandoverResult {
    calls.append(.networkJoin)
    if let handoverError {
      throw handoverError
    }
    return CameraWifiHandoverResult(
      session: handoverSession ?? session,
      networkInterface: "replay-network",
      cameraIPv4: "192.0.2.1",
      evidence: [CameraStageEvidence(key: "association", source: .wifiAssociation)]
    )
  }

  func open(
    handover: CameraWifiHandoverResult,
    session: CameraRuntimeSessionIdentity
  ) async throws -> CameraPtpSessionResult {
    calls.append(.ptpOpen)
    return CameraPtpSessionResult(session: session, connectionNumber: 7, evidence: ptpEvidence ?? [.ptpSessionOpened("7", session: session)])
  }
}

final class CameraCaptureAndMediaTests: XCTestCase {
  func testCaptureOperationCodesMatchNativeEvidence() {
    XCTAssertEqual(CameraCaptureOperationCode.initiateCapture, 0x100E)
    XCTAssertEqual(CameraCaptureOperationCode.initiateOpenCapturePhase1, 0x101C)
    XCTAssertEqual(CameraCaptureOperationCode.terminateOpenCapture, 0x1018)
  }

  func testMediaAssetRequiresRegularNonEmptyFileAndHashesIt() throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try Data([1, 2, 3]).write(to: url)
    defer { try? FileManager.default.removeItem(at: url) }
    let asset = try CameraValidatedMediaAsset.validate(fileURL: url, filename: "a.jpg", kind: .jpeg, expectedByteCount: 3)
    XCTAssertEqual(asset.byteCount, 3)
    XCTAssertEqual(asset.sha256.count, 64)
    XCTAssertThrowsError(try CameraValidatedMediaAsset.validate(fileURL: url, filename: "a.jpg", kind: .jpeg, expectedByteCount: 4))
  }

  func testRemoteCaptureRejectsWrongSessionBeforeCommand() async throws {
    let expected = CameraRuntimeSessionIdentity(id: "s", generation: 1)
    let wrong = CameraRuntimeSessionIdentity(id: "other", generation: 1)
    let command = CaptureCommandSpy()
    let engine = CameraRemoteCaptureEngine(session: expected, mode: .still, commandChannel: command)
    let lease = CameraOperationLease(leaseID: UUID(), operationID: UUID(), session: wrong, kind: .remoteStillCapture, resources: [.ptpCommand, .ptpEvent, .cameraControl])
    do { _ = try await engine.execute(lease: lease); XCTFail("expected mismatch") } catch let error as CameraCaptureEngineError { XCTAssertEqual(error, .sessionMismatch) }
    XCTAssertEqual(command.calls, 0)
  }

  func testCaptureContinuesEventPollingWhenOptionalJpegPipeFails() async throws {
    let session = CameraRuntimeSessionIdentity(id: "capture", generation: 1)
    let command = CaptureCommandSpy()
    let eventReceiver = CaptureEventReceiverSpy(event: CameraCaptureEvent(
      eventCode: 0x4002,
      transactionID: 1,
      objectHandle: 0x10000001,
      payload: Data([1])
    ))
    let factory = CaptureReceiverFactorySpy(
      eventReceiver: eventReceiver,
      throughPictureError: CameraCaptureEngineError.receiverUnavailable
    )
    let engine = CameraRemoteCaptureEngine(
      session: session,
      mode: .openCapture,
      commandChannel: command,
      receiverFactory: factory
    )
    let lease = CameraOperationLease(
      leaseID: UUID(),
      operationID: UUID(),
      session: session,
      kind: .openCapture,
      resources: [.ptpCommand, .ptpEvent, .cameraControl]
    )

    let result = try await engine.execute(lease: lease)

    XCTAssertEqual(result.objectHandle, 0x10000001)
    XCTAssertEqual(command.calls, 1)
    XCTAssertEqual(eventReceiver.nextEventCalls, 1)
    XCTAssertTrue(eventReceiver.closed)
  }

  func testCaptureRejectsMismatchedObjectEventTransaction() async throws {
    let session = CameraRuntimeSessionIdentity(id: "capture", generation: 1)
    let command = CaptureCommandSpy()
    let eventReceiver = CaptureEventReceiverSpy(event: CameraCaptureEvent(
      eventCode: 0x4002,
      transactionID: 99,
      objectHandle: 0x10000001,
      payload: Data([1])
    ))
    let factory = CaptureReceiverFactorySpy(eventReceiver: eventReceiver)
    let engine = CameraRemoteCaptureEngine(
      session: session,
      mode: .openCapture,
      commandChannel: command,
      receiverFactory: factory
    )
    let lease = CameraOperationLease(
      leaseID: UUID(), operationID: UUID(), session: session,
      kind: .openCapture, resources: [.ptpCommand, .ptpEvent, .cameraControl]
    )

    do {
      _ = try await engine.execute(lease: lease)
      XCTFail("expected transaction mismatch")
    } catch let error as CameraCaptureEngineError {
      XCTAssertEqual(error, .commandFailed(CameraCaptureOperationCode.initiateOpenCapturePhase1, 0))
    }
    XCTAssertTrue(eventReceiver.closed)
  }
}

private final class CaptureCommandSpy: CameraCaptureCommandChannel, @unchecked Sendable {
  private(set) var calls = 0
  func send(operationCode: UInt16, parameters: [UInt32], data: Data?) async throws -> CameraCaptureCommandResponse { calls += 1; return CameraCaptureCommandResponse(responseCode: 0x2001, transactionID: 1, parameters: [], data: nil) }
}

private final class CaptureEventReceiverSpy: CameraCaptureEventReceiver, @unchecked Sendable {
  let event: CameraCaptureEvent
  private(set) var nextEventCalls = 0
  private(set) var closed = false

  init(event: CameraCaptureEvent) { self.event = event }

  func nextEvent() async throws -> CameraCaptureEvent {
    nextEventCalls += 1
    return event
  }

  func close() async { closed = true }
}

private final class CaptureThroughPictureReceiverSpy: CameraThroughPictureReceiver, @unchecked Sendable {
  private(set) var closed = false
  func nextFrame() async throws -> CameraThroughPictureFrame {
    CameraThroughPictureFrame(sequence: 1, payload: Data([1]), isFinal: true)
  }
  func close() async { closed = true }
}

private final class CaptureReceiverFactorySpy: CameraCaptureReceiverFactory, @unchecked Sendable {
  let eventReceiver: CaptureEventReceiverSpy
  let throughPictureError: Error?

  init(eventReceiver: CaptureEventReceiverSpy, throughPictureError: Error? = nil) {
    self.eventReceiver = eventReceiver
    self.throughPictureError = throughPictureError
  }

  func openEventReceiver(session _: CameraRuntimeSessionIdentity) async throws -> any CameraCaptureEventReceiver {
    eventReceiver
  }

  func openThroughPictureReceiver(session _: CameraRuntimeSessionIdentity) async throws -> any CameraThroughPictureReceiver {
    if let throughPictureError { throw throughPictureError }
    return CaptureThroughPictureReceiverSpy()
  }
}

final class CameraVendorWifiPhaseAdapterTests: XCTestCase {
  private func session(_ generation: UInt64 = 1) -> CameraRuntimeSessionIdentity {
    CameraRuntimeSessionIdentity(id: "wifi-test", generation: generation)
  }

  private func pairing(_ session: CameraRuntimeSessionIdentity) -> CameraPairingResult {
    CameraPairingResult(
      session: session,
      facts: CameraRuntimeFacts(
        session: session,
        observedIdentity: .unknown,
        protocolFacts: CameraProtocolFacts(
          compatibilityFamily: nil,
          advertisedServices: [],
          discoveredCharacteristics: []
        )
      ),
      evidence: [CameraStageEvidence(key: "ble", source: .gattDiscovery)]
    )
  }

  func testHandoverUsesJoinAndReturnsOnlyObservedWifiEvidence() async throws {
    let expectedSession = session()
    let config = CameraVendorWifiNetworkConfiguration(
      ssid: "FUJIFILM-X",
      passphrase: "password",
      isHidden: false
    )
    var joined = false
    let adapter = CameraVendorWifiPhaseAdapter(
      configurationProvider: { _ in config },
      join: { received in
        XCTAssertEqual(received, config)
        joined = true
      },
      currentSSID: { config.ssid },
      ipv4Address: { "192.168.0.2" },
      interfaceName: { "en0" }
    )

    let result = try await adapter.handover(pairing: pairing(expectedSession), session: expectedSession)
    XCTAssertTrue(joined)
    XCTAssertEqual(result.session, expectedSession)
    XCTAssertEqual(result.cameraIPv4, "192.168.0.2")
    XCTAssertEqual(result.evidence.map(\.source), [.wifiAssociation, .networkProbe, .networkProbe])
    XCTAssertFalse(result.evidence.contains { $0.source == .ptpResponse })
  }

  func testHandoverRejectsPairingFromAnotherGenerationBeforeJoin() async {
    let expectedSession = session(2)
    var joined = false
    let adapter = CameraVendorWifiPhaseAdapter(
      configurationProvider: { _ in
        CameraVendorWifiNetworkConfiguration(ssid: "camera", passphrase: "password", isHidden: false)
      },
      join: { _ in joined = true },
      currentSSID: { "camera" },
      ipv4Address: { "192.168.0.2" }
    )

    do {
      _ = try await adapter.handover(pairing: pairing(session(1)), session: expectedSession)
      XCTFail("Expected session mismatch")
    } catch let failure as CameraStageFailure {
      XCTAssertEqual(failure.stage, .networkJoin)
      XCTAssertEqual(failure.code, "pairing-session-mismatch")
      XCTAssertEqual(failure.retryOwner, .wifiHandover)
      XCTAssertFalse(joined)
    } catch {
      XCTFail("Unexpected error: \(error)")
    }
  }

  func testHandoverRequiresCameraSubnetAddress() async {
    let expectedSession = session()
    let adapter = CameraVendorWifiPhaseAdapter(
      configurationProvider: { _ in
        CameraVendorWifiNetworkConfiguration(ssid: "camera", passphrase: "password", isHidden: false)
      },
      join: { _ in },
      currentSSID: { "camera" },
      ipv4Address: { "169.254.10.2" }
    )

    do {
      _ = try await adapter.handover(pairing: pairing(expectedSession), session: expectedSession)
      XCTFail("Expected camera IP rejection")
    } catch let failure as CameraStageFailure {
      XCTAssertEqual(failure.code, "camera-ip-not-confirmed")
      XCTAssertEqual(failure.stage, .networkJoin)
    } catch {
      XCTFail("Unexpected error: \(error)")
    }
  }

  func testPtpAdapterRejectsStaleHandoverBeforeInvokingPhysicalEngine() async {
    let expected = session()
    let stale = CameraRuntimeSessionIdentity(id: expected.id, generation: expected.generation + 1)
    let invoked = LockedFlag()
    let adapter = CameraVendorPtpPhaseAdapter { _, _ in
      invoked.set()
      throw NSError(domain: "test", code: 1)
    }
    let handover = CameraWifiHandoverResult(
      session: stale,
      networkInterface: "en0",
      cameraIPv4: "192.168.0.2",
      evidence: [CameraStageEvidence(key: "wifi", source: .wifiAssociation)]
    )

    do {
      _ = try await adapter.open(handover: handover, session: expected)
      XCTFail("Expected stale handover rejection")
    } catch let failure as CameraStageFailure {
      XCTAssertEqual(failure.stage, .ptpOpen)
      XCTAssertEqual(failure.code, "wifi-handover-session-mismatch")
      XCTAssertFalse(invoked.value)
    } catch {
      XCTFail("Unexpected error: \(error)")
    }
  }
}

final class CameraVendorPtpSocketNetworkBindingTests: XCTestCase {
  func testMissingInterfaceDoesNotClaimBinding() throws {
    XCTAssertNil(try CameraVendorPtpSocketNetworkBinding.interfaceIndex(named: nil))
    XCTAssertTrue(CameraVendorPtpSocketNetworkBinding.matchesExpectedLocalIPv4(
      actual: "192.168.0.2",
      expected: nil
    ))
  }

  func testUnknownInterfaceFailsBeforeSocketConnect() {
    XCTAssertThrowsError(
      try CameraVendorPtpSocketNetworkBinding.interfaceIndex(
        named: "camtransfer-interface-that-does-not-exist"
      )
    ) { error in
      let nsError = error as NSError
      XCTAssertEqual(nsError.domain, "CameraVendorPtpSocket")
      XCTAssertEqual(nsError.code, 11)
    }
  }

  func testExpectedLocalIPv4MustMatchTheHandoverEvidence() {
    XCTAssertTrue(CameraVendorPtpSocketNetworkBinding.matchesExpectedLocalIPv4(
      actual: "192.168.0.2",
      expected: "192.168.0.2"
    ))
    XCTAssertFalse(CameraVendorPtpSocketNetworkBinding.matchesExpectedLocalIPv4(
      actual: "192.168.0.3",
      expected: "192.168.0.2"
    ))
  }
}

private final class LockedFlag: @unchecked Sendable {
  private let lock = NSLock()
  private var storage = false
  var value: Bool { lock.lock(); defer { lock.unlock() }; return storage }
  func set() { lock.lock(); storage = true; lock.unlock() }
}

func makeOperationFixture(
  session: CameraRuntimeSessionIdentity, capabilities: CameraCapabilitySnapshot,
  facts: CameraRuntimeFacts? = nil,
  evidence: [CameraStageEvidence]? = nil
) async throws -> CameraSessionOperationExecutor {
  let store = CameraRuntimeStateStore()
  try await store.facts.install(facts ?? CameraRuntimeFacts(session: session, observedIdentity: .unknown,
    protocolFacts: CameraProtocolFacts(compatibilityFamily: nil, advertisedServices: [], discoveredCharacteristics: [])))
  try await store.capabilities.install(capabilities)
  for event in evidence ?? [.ptpSessionOpened("fixture", session: session)] {
    await store.evidence.append(event, session: session, stage: CameraConnectionStage.ptpOpen.rawValue)
  }
  return CameraSessionOperationExecutor(session: session, runtimeStateStore: store)
}

extension CameraRuntimeCompatibilityModelsTests {
  func testCaptureAndLiveViewRejectUnknownCandidateAndExperimentalBeforeCommand() async throws {
    let session = CameraRuntimeSessionIdentity(id: "admission", generation: 3)
    let cases: [(CameraCapabilityState, CameraRuleEvidenceStatus)] = [
      (.unknown, .verified), (.supported, .candidate), (.supported, .experimental)
    ]
    for kind in [CameraOperationKind.remoteStillCapture, .remoteMovieCapture, .openCapture, .liveView] {
      for (state, status) in cases {
        let assessment = CameraCapabilityAssessment(
          capability: kind.capability, state: state, evidenceStatus: status)
        let executor = try await makeOperationFixture(
          session: session, capabilities: .init(session: session, assessments: [kind.capability: assessment]))
        let operation = ReplayOperation(kind: kind) { _ in
          XCTFail("Unverified capability reached the command lane")
          throw CameraReplayTransportError.invalidEvent
        }
        do {
          _ = try await executor.start(operation, session: session)
          XCTFail("Admitted \(kind) for \(state), \(status)")
        } catch let error as CameraOperationExecutionError {
          XCTAssertEqual(error, .capabilityUnavailable(kind.capability, state))
        }
      }
    }
  }

  func testCaptureAndLiveViewRejectStaleGenerationBeforeCommand() async throws {
    let session = CameraRuntimeSessionIdentity(id: "current", generation: 4)
    for kind in [CameraOperationKind.remoteStillCapture, .remoteMovieCapture, .openCapture, .liveView] {
      let executor = try await makeOperationFixture(
        session: session, capabilities: .init(session: session, assessments: [
          kind.capability: .init(capability: kind.capability, state: .supported, evidenceStatus: .verified)
        ]))
      let operation = ReplayOperation(kind: kind) { _ in
        XCTFail("Stale operation reached the command lane")
        throw CameraReplayTransportError.invalidEvent
      }
      do {
        _ = try await executor.start(operation, session: .init(id: session.id, generation: 3))
        XCTFail("Admitted a stale generation")
      } catch let error as CameraOperationLeaseError {
        XCTAssertEqual(error, .generationMismatch)
      }
    }
  }

  func testLiveViewBlocksDownloadDataAndCaptureBlocksGalleryCommandAndEvent() async throws {
    let session = CameraRuntimeSessionIdentity(id: "lanes", generation: 2)
    let store = CameraOperationLeaseStore(session: session)
    let conflicts: [(CameraOperationKind, CameraOperationKind, CameraOperationResource)] = [
      (.liveView, .download, .ptpData),
      (.remoteStillCapture, .gallery, .ptpCommand),
      (.remoteStillCapture, .gallery, .ptpEvent)
    ]
    for (owner, requester, lane) in conflicts {
      let plan = try CameraOperationPlanner.make(
        session: session, kind: owner, capabilities: verifiedOperationSnapshot(session, kinds: [owner]))
      let lease = try await store.acquire(session: session, kind: owner, resources: plan.resources)
      do {
        _ = try await store.acquire(session: session, kind: requester, resources: [lane])
        XCTFail("Concurrent access to \(lane)")
      } catch let error as CameraOperationLeaseError {
        XCTAssertEqual(error, .resourceConflict(lane))
      }
      try await store.release(lease)
      let next = try await store.acquire(session: session, kind: requester, resources: [lane])
      try await store.release(next)
    }
  }
}

func verifiedOperationSnapshot(_ session: CameraRuntimeSessionIdentity, kinds: [CameraOperationKind]) -> CameraCapabilitySnapshot {
  let capabilities = Set(kinds.flatMap { CameraOperationPlanner.requiredCapabilities(for: $0) })
  return .init(session: session, assessments: Dictionary(uniqueKeysWithValues: capabilities.map {
    ($0, CameraCapabilityAssessment(capability: $0, state: .supported, evidenceStatus: .verified))
  }))
}
