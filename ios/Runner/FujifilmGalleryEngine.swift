import Darwin
import Foundation

private extension CameraVendorCameraObjectInfo {
  init(metadata: CameraGalleryDownloadObjectMetadata) {
    self.init(
      handle: metadata.handle,
      storageID: metadata.storageID,
      formatCode: metadata.formatCode,
      compressedSize: metadata.compressedSize,
      thumbCompressedSize: metadata.thumbCompressedSize,
      filename: metadata.filename,
      captureDate: metadata.captureDate,
      orientation: metadata.orientation
    )
  }
}
import NetworkExtension

protocol CameraVendorGalleryConnectionTerminating: AnyObject {
  func terminateCameraCommunication(reason: String)
}

protocol CameraVendorGalleryBackgroundKeepAlive: AnyObject {
  func performBackgroundKeepAlive() async throws
}

protocol CameraVendorBleBackgroundKeepAlive: AnyObject {
  func performBackgroundBleKeepAlive(reason: String)
}

struct CameraVendorExclusiveDownloadWindowOwnerID: Hashable, Sendable {
  fileprivate let rawValue: UUID
  let generationID: UUID

  init(generationID: UUID = UUID()) {
    rawValue = UUID()
    self.generationID = generationID
  }
}

protocol CameraVendorExclusiveDownloadWindowControlling: AnyObject {
  @discardableResult
  func beginExclusiveDownloadWindow() -> CameraVendorExclusiveDownloadWindowOwnerID
  func awaitExclusiveDownloadWindowReady(
    ownerID: CameraVendorExclusiveDownloadWindowOwnerID
  ) async throws
  func endExclusiveDownloadWindow(ownerID: CameraVendorExclusiveDownloadWindowOwnerID)
  func withExclusiveDownloadWindow<T>(_ operation: () async throws -> T) async throws -> T
}

protocol CameraVendorActiveDownloadInterrupting: AnyObject {
  func interruptActiveDownload(reason: String)
}

/// Cancels the current file at the next verified PTP chunk boundary.  Unlike
/// `CameraVendorActiveDownloadInterrupting`, this does not close either PTP
/// socket, so a user can stop a file without turning a healthy camera session
/// into a reconnect.
protocol CameraVendorActiveDownloadCancellationRequesting: AnyObject {
  func requestActiveDownloadCancellation(reason: String)
}

protocol CameraVendorVisibleThumbnailLaneCoordinating: AnyObject {
  func beginVisibleThumbnailBatch(handles: [Int])
  func finishVisibleThumbnailBatch(handles: [Int])
}

enum CameraVendorGalleryFetchConcurrencyPolicy {
  static let shouldRejectConcurrentFetch = true
  static let concurrentFetchErrorCode = 7
}

struct CameraVendorReservedReceiveDiagnosticResult: Equatable {
  let objectInfo: CameraVendorCameraObjectInfo
  let sampleByteCount: Int

  var summary: String {
    let sizeText = ByteCountFormatter.string(
      fromByteCount: Int64(objectInfo.compressedSize),
      countStyle: .file
    )
    let sampleText = NumberFormatter.localizedString(
      from: NSNumber(value: sampleByteCount),
      number: .decimal
    )
    return "\(objectInfo.filename) \(objectInfo.formatLabel) \(sizeText) sample=\(sampleText) bytes"
  }
}

protocol CameraVendorGalleryDiagnosticReporting: AnyObject {
  var diagnosticHandler: ((String) -> Void)? { get set }
}

protocol CameraVendorGalleryConfigurable: AnyObject {
  func configure(connectionSummary: CameraVendorConnectionSummary)
}

protocol CameraVendorGallerySessionPreparedSummaryProviding {
  func gallerySessionPreparedConnectionSummary(
    from summary: CameraVendorConnectionSummary
  ) -> CameraVendorConnectionSummary

  func gallerySessionPreparedConnectionSummary(
    from summary: CameraVendorConnectionSummary,
    confirmedSteps: [IOSCameraConnectionStep]
  ) -> CameraVendorConnectionSummary
}

extension CameraVendorGallerySessionPreparedSummaryProviding {
  func gallerySessionPreparedConnectionSummary(
    from summary: CameraVendorConnectionSummary
  ) -> CameraVendorConnectionSummary {
    summary
  }

  func gallerySessionPreparedConnectionSummary(
    from summary: CameraVendorConnectionSummary,
    confirmedSteps: [IOSCameraConnectionStep]
  ) -> CameraVendorConnectionSummary {
    guard !confirmedSteps.isEmpty else {
      return gallerySessionPreparedConnectionSummary(from: summary)
    }
    return summary.updatingVerifiedConnectionSteps(confirmedSteps)
  }
}

enum FujifilmInitialCatalogStrategyExecutor {
  static func execute(
    definition: InitialCatalogStrategyDefinition,
    fetch: () throws -> CameraVendorCatalogSnapshot,
    recover: () throws -> CameraVendorCatalogSnapshot
  ) throws -> CameraVendorCatalogSnapshot {
    switch definition.action {
    case .directSpecifiedCatalog:
      return try fetch()
    case .listWithoutDateIndex:
      return try recover()
    }
  }
}

enum FujifilmInitialCatalogResponseClassifier {
  static func facts(after error: Error) -> CameraCatalogResponseFacts? {
    let evidence: CameraGalleryCatalogResponseEvidence?
    if let failure = error as? CameraGalleryCatalogTransactionFailure {
      guard !failure.provesTransportLost, failure.restorationMessage == nil else { return nil }
      evidence = failure.responseEvidence
    } else {
      evidence = CameraGalleryCatalogResponseEvidence(error: error)
    }
    guard let evidence,
          evidence.domain == "FujifilmPtpWireTransport",
          evidence.responseCode == 0x2013 else {
      return nil
    }
    return CameraCatalogResponseFacts.classify(
      operationCode: evidence.operationCode,
      responseCode: evidence.responseCode
    )
  }
}

enum FujifilmResponseDrivenInitialCatalogExecutor {
  static func execute(
    directFetch: () throws -> CameraVendorCatalogSnapshot,
    revise: (CameraCatalogResponseFacts) throws -> Void,
    readHandles: () throws -> CameraVendorCatalogSnapshot
  ) throws -> CameraVendorCatalogSnapshot {
    do {
      return try directFetch()
    } catch {
      guard let facts = FujifilmInitialCatalogResponseClassifier.facts(after: error) else {
        throw error
      }
      try revise(facts)
      return try readHandles()
    }
  }
}

final class CameraVendorPhysicalSessionTerminationWaitGate {
  typealias TimeoutCancellation = () -> Void
  typealias TimeoutScheduler = (
    TimeInterval,
    @escaping () -> Void
  ) -> TimeoutCancellation

  private final class PendingWait {
    let id = UUID()
    let continuation: CheckedContinuation<CameraCompatibilityLabResetResult, Never>
    var cancelTimeout: TimeoutCancellation?

    init(
      continuation: CheckedContinuation<CameraCompatibilityLabResetResult, Never>
    ) {
      self.continuation = continuation
    }
  }

  private let lock = NSLock()
  private let timeoutScheduler: TimeoutScheduler
  private var isTerminationInFlight = false
  private var pendingWaits: [UUID: PendingWait] = [:]

  init(
    timeoutScheduler: @escaping TimeoutScheduler = { timeoutSeconds, handler in
      let workItem = DispatchWorkItem(block: handler)
      DispatchQueue.main.asyncAfter(
        deadline: .now() + timeoutSeconds,
        execute: workItem
      )
      return { workItem.cancel() }
    }
  ) {
    self.timeoutScheduler = timeoutScheduler
  }

  func beginTermination() {
    lock.lock()
    isTerminationInFlight = true
    lock.unlock()
  }

  func completeTermination() {
    let waits: [PendingWait]
    lock.lock()
    isTerminationInFlight = false
    waits = Array(pendingWaits.values)
    pendingWaits.removeAll(keepingCapacity: false)
    lock.unlock()
    waits.forEach { wait in
      wait.cancelTimeout?()
      wait.continuation.resume(returning: .succeeded)
    }
  }

  func wait(
    timeoutSeconds: TimeInterval
  ) async -> CameraCompatibilityLabResetResult {
    await withCheckedContinuation { continuation in
      let pending = PendingWait(continuation: continuation)
      let shouldWait: Bool
      lock.lock()
      if isTerminationInFlight {
        pendingWaits[pending.id] = pending
        shouldWait = true
      } else {
        shouldWait = false
      }
      lock.unlock()
      guard shouldWait else {
        continuation.resume(returning: .succeeded)
        return
      }

      let cancelTimeout = timeoutScheduler(timeoutSeconds) { [weak self] in
        self?.timeout(waitID: pending.id)
      }
      var shouldCancelTimeout = false
      lock.lock()
      if pendingWaits[pending.id] === pending {
        pending.cancelTimeout = cancelTimeout
      } else {
        shouldCancelTimeout = true
      }
      lock.unlock()
      if shouldCancelTimeout {
        cancelTimeout()
      }
    }
  }

  private func timeout(waitID: UUID) {
    let wait: PendingWait?
    lock.lock()
    wait = pendingWaits.removeValue(forKey: waitID)
    lock.unlock()
    wait?.continuation.resume(returning: .failed)
  }
}

final class FujifilmGalleryEngine: CameraGalleryEngine, CameraVendorConnectionSessionEngine, CameraVendorGalleryBackgroundKeepAlive, CameraVendorGalleryObjectInfoSource, CameraVendorExclusiveDownloadWindowControlling, CameraVendorActiveDownloadInterrupting, CameraVendorActiveDownloadCancellationRequesting, CameraVendorVisibleThumbnailLaneCoordinating {
  /// The PTP session authority is the only owner of the physical session
  /// lineage, command lane and communication generation. Gallery policy uses
  /// these values through the typed accessors below and cannot create a
  /// second physical owner.
  private let sessionAuthority = FujifilmPtpSessionAuthority()
  let lifecycle: any FujifilmPtpSessionLifecycleTransport
  private let galleryProtocol: any FujifilmPtpGalleryProtocolTransport
  private let objectTransfer: any FujifilmPtpObjectTransferTransport
  var commandLane: CameraCommandLane { sessionAuthority.commandLane }
  private var ptpRuntime: FujifilmPtpWireTransportRuntime! = nil
  private var downloadCoordinator: FujifilmGalleryDownloadCoordinator! = nil
  private let catalogAuthority = FujifilmGalleryCatalogAuthority()

  var galleryCapabilities: GalleryCapabilities { catalogAuthority.capabilities }

  private func resetCatalogCache() {
    catalogAuthority.resetForPhysicalSession()
  }

  func loadGalleryCapabilities() async throws -> GalleryCapabilities {
    try await commandLane.runExclusiveSessionMutation {
      let caps = try self.galleryProtocol.cameraVendorGalleryCapabilities()
      self.catalogAuthority.setCapabilities(caps)
      return caps
    }
  }

  func mutateGallery(_ mutation: GalleryCameraMutation) async throws -> CameraVendorCatalogSnapshot {
    try await commandLane.runExclusiveSessionMutation {
      let previous = self.galleryCapabilities
      self.resetCatalogCache()
      var next = previous
      defer {
        self.resetCatalogCache()
        self.catalogAuthority.setCapabilities(next)
      }
      do {
        let snapshot = try self.galleryProtocol.cameraVendorMutateGallery(mutation, isCancelled: { Task.isCancelled })
        next = snapshot.capabilities
        return snapshot
      } catch let failure as GalleryCameraMutationError {
        next = failure.restoredCatalog?.capabilities ?? (failure.contextInvalidated ? .empty : previous)
        throw failure
      }
    }
  }
  var diagnosticHandler: ((String) -> Void)?
  private var activeConnectionPlan: CameraConnectionPlan?
  private var activeStrategySnapshot: FujifilmProtocolStrategySnapshot?
  var activePhysicalSession: FujifilmCameraSession? {
    get { sessionAuthority.activeSession }
    set { sessionAuthority.activeSession = newValue }
  }
  private let physicalSessionTerminationCondition = NSCondition()
  private let physicalSessionTerminationWaitGate =
    CameraVendorPhysicalSessionTerminationWaitGate()
  private var didCommitPhysicalSessionTermination = false
  private var isPhysicalSessionTerminationInFlight = false
  private var ptpClientName = CameraVendorHandshakeIdentityPolicy.fallbackConnectedDeviceName
  /// Re-entrancy guard: prevents parallel PTP connections that conflict with each other.
  private let fetchLock = NSLock()
  private var isFetching = false
  private var communicationTerminationGeneration: UInt64 {
    get { sessionAuthority.generation }
    set { sessionAuthority.generation = newValue }
  }
  let wifiCoordinator = FujifilmWifiHandoverCoordinator()
#if DEBUG
  var exclusiveDownloadWindowEndStateDidCommitForTesting: (() -> Void)? {
    get { downloadCoordinator?.endStateDidCommitHandler }
    set { downloadCoordinator?.endStateDidCommitHandler = newValue }
  }
  var physicalSessionTerminationDidCommitForTesting: (() -> Void)?
  var physicalSessionTransportDidCloseForTesting: (() -> Void)?
  var connectionPlanBindDidStartForTesting: (() -> Void)?
#endif

  init(wire: any FujifilmGalleryPtpTransport = FujifilmPtpWireTransport()) {
    self.lifecycle = wire
    self.galleryProtocol = wire
    self.objectTransfer = wire
    wifiCoordinator.diagnosticHandler = { [weak self] message in self?.report(message) }
    wifiCoordinator.generationValidator = { [weak self] generation in
      try self?.ensureCommunicationGenerationIsCurrent(generation)
    }
    installCommandRuntime(commandLane: commandLane)
  }

  var currentCommandLane: CameraCommandLane {
    commandLane
  }

  func beginConnectionPlanAttempt() throws {
    waitForPhysicalSessionTerminationToFinish()
    guard activePhysicalSession == nil else {
      throw NSError(
        domain: "FujifilmGalleryEngine",
        code: 31,
        userInfo: [
          NSLocalizedDescriptionKey: "An active physical camera session must terminate before a new connection plan attempt"
        ]
      )
    }
    if let activeConnectionPlan {
      report(
        "[OBS] CAMERA_PLAN_ATTEMPT_RESET previousPlanID=\(activeConnectionPlan.id.rawValue) " +
        "previousRevision=\(activeConnectionPlan.revision)"
      )
    }
    activeConnectionPlan = nil
    activeStrategySnapshot = nil
  }

  func configure(connectionSummary: CameraVendorConnectionSummary) {
    // A remembered BLE reconnect commonly configures the gallery engine before
    // any PTP socket has been opened for this runtime. Advancing the physical
    // generation in that case creates a lineage different from the one already
    // reserved by CameraVendorGalleryMainlineSessionLoader. Only invalidate a
    // generation when there is an actual PTP session/transport to retire.
    if activePhysicalSession != nil || lifecycle.isSessionConnected {
      terminateCameraCommunication(reason: "configure-gallery-connection")
    } else {
      // Drain any pre-PTP command work and rotate the lane, while preserving
      // the generation reserved by the mainline loader.
      performPhysicalSessionTermination(
        reason: "configure-gallery-connection-no-ptp",
        advanceGeneration: false
      )
    }
    waitForPhysicalSessionTerminationToFinish()
    resetPhysicalSessionTerminationLatch()
    let replacementLane = sessionAuthority.replaceCommandLane()
    installCommandRuntime(commandLane: replacementLane)
    lifecycle.configureTransferProfile(cameraSerialNumber: connectionSummary.serialNumber)
    wifiCoordinator.configure(connectionSummary: connectionSummary)
    ptpClientName = connectionSummary.connectedDeviceName
  }

  func gallerySessionPreparedConnectionSummary(
    from summary: CameraVendorConnectionSummary
  ) -> CameraVendorConnectionSummary {
    summary
  }

  func gallerySessionPreparedConnectionSummary(
    from summary: CameraVendorConnectionSummary,
    confirmedSteps: [IOSCameraConnectionStep]
  ) -> CameraVendorConnectionSummary {
    guard !confirmedSteps.isEmpty else {
      return summary
    }
    return summary.updatingVerifiedConnectionSteps(confirmedSteps)
  }

  func terminateCameraCommunication(reason: String) {
    if let activePhysicalSession {
      _ = activePhysicalSession.terminate(reason: reason)
      return
    }
    performPhysicalSessionTermination(reason: reason)
  }

  func terminateCameraCommunicationAndWait(
    reason: String,
    timeoutSeconds: TimeInterval = 3
  ) async -> CameraCompatibilityLabResetResult {
    terminateCameraCommunication(reason: reason)
    return await waitForPhysicalSessionTerminationToFinishAsync(
      timeoutSeconds: timeoutSeconds
    )
  }

  func installPhysicalSession(_ physicalSession: FujifilmCameraSession) {
    precondition(
      physicalSession.commandLane === commandLane,
      "The physical Fujifilm session must own the service command lane"
    )
    if let activePhysicalSession, activePhysicalSession !== physicalSession {
      _ = activePhysicalSession.terminate(reason: "physical-session-superseded")
    }
    resetPhysicalSessionTerminationLatch()
    activePhysicalSession = physicalSession
  }

  func performPhysicalSessionTermination(reason: String) {
    performPhysicalSessionTermination(reason: reason, advanceGeneration: true)
  }

  private func performPhysicalSessionTermination(reason: String, advanceGeneration: Bool) {
    guard claimPhysicalSessionTermination() else { return }
#if DEBUG
    physicalSessionTerminationDidCommitForTesting?()
#endif
    report("[OBS] GALLERY_COMMUNICATION_TERMINATE_REQUESTED reason=\(reason)")
    forceEndExclusiveDownloadWindows()
    resetCatalogCache()
    fetchLock.lock()
    if advanceGeneration {
      communicationTerminationGeneration += 1
    }
    isFetching = false
    fetchLock.unlock()
    // Keep the session alive through the last thumbnail and CloseSession,
    // even if the gallery controller has already been dismissed.
    commandLane.terminateAfterDrainingActiveOperation { [self] in
      if Thread.isMainThread && lifecycle.isSessionConnected {
        DispatchQueue.global(qos: .userInitiated).async { [self] in
          completePhysicalSessionTransportClose()
        }
      } else {
        completePhysicalSessionTransportClose()
      }
    }
  }

  private func claimPhysicalSessionTermination() -> Bool {
    physicalSessionTerminationCondition.lock()
    guard !didCommitPhysicalSessionTermination else {
      physicalSessionTerminationCondition.unlock()
      return false
    }
    didCommitPhysicalSessionTermination = true
    isPhysicalSessionTerminationInFlight = true
    physicalSessionTerminationWaitGate.beginTermination()
    physicalSessionTerminationCondition.unlock()
    return true
  }

  private func completePhysicalSessionTransportClose() {
    lifecycle.disconnect()
    // A command that was already running at termination may have finished
    // publishing its capability snapshot while the command lane drained.
    resetCatalogCache()
#if DEBUG
    physicalSessionTransportDidCloseForTesting?()
#endif
    activeConnectionPlan = nil
    activeStrategySnapshot = nil
    activePhysicalSession = nil
    physicalSessionTerminationCondition.lock()
    isPhysicalSessionTerminationInFlight = false
    physicalSessionTerminationCondition.broadcast()
    physicalSessionTerminationCondition.unlock()
    physicalSessionTerminationWaitGate.completeTermination()
  }

  private func waitForPhysicalSessionTerminationToFinish() {
    physicalSessionTerminationCondition.lock()
    while isPhysicalSessionTerminationInFlight {
      physicalSessionTerminationCondition.wait()
    }
    physicalSessionTerminationCondition.unlock()
  }

  private func waitForPhysicalSessionTerminationToFinishAsync(
    timeoutSeconds: TimeInterval
  ) async -> CameraCompatibilityLabResetResult {
    await physicalSessionTerminationWaitGate.wait(
      timeoutSeconds: timeoutSeconds
    )
  }

  private func resetPhysicalSessionTerminationLatch() {
    physicalSessionTerminationCondition.lock()
    didCommitPhysicalSessionTermination = false
    physicalSessionTerminationCondition.unlock()
  }

  private func installCommandRuntime(commandLane: CameraCommandLane) {
    ptpRuntime = FujifilmPtpWireTransportRuntime(
      lifecycle: lifecycle,
      galleryProtocol: galleryProtocol,
      objectTransfer: objectTransfer,
      commandLane: commandLane,
      diagnosticHandler: { [weak self] message in
        self?.report(message)
      },
      invalidateObjectCache: { [weak self] in
        self?.resetCatalogCache()
      },
      communicationGeneration: { [weak self] in
        self?.currentCommunicationGeneration() ?? 0
      }
    )
    downloadCoordinator = FujifilmGalleryDownloadCoordinator(
      objectTransfer: objectTransfer,
      ptpRuntime: ptpRuntime,
      diagnosticHandler: { [weak self] message in
        self?.report(message)
      },
      communicationGeneration: { [weak self] in
        self?.currentCommunicationGeneration() ?? 0
      }
    )
  }

  func bindConnectionPlan(
    _ plan: CameraConnectionPlan,
    strategySnapshot: FujifilmProtocolStrategySnapshot
  ) throws {
#if DEBUG
    connectionPlanBindDidStartForTesting?()
#endif
    guard plan.supportStatus != .unsupported else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 1,
        userInfo: [NSLocalizedDescriptionKey: "Unsupported camera plan cannot bind to a Fujifilm session"]
      )
    }
    if let activeConnectionPlan {
      if activeConnectionPlan == plan {
        guard activeStrategySnapshot == strategySnapshot else {
          throw NSError(
            domain: "FujifilmProtocolEngine",
            code: 10,
            userInfo: [NSLocalizedDescriptionKey: "Bound plan cannot change its Strategy definitions"]
          )
        }
        return
      }
      guard activeConnectionPlan.id == plan.id,
            plan.revision == activeConnectionPlan.revision + 1 else {
        throw NSError(
          domain: "FujifilmProtocolEngine",
          code: 2,
          userInfo: [NSLocalizedDescriptionKey: "Only an adjacent revision of the bound session plan is allowed"]
        )
      }
    }
    activeConnectionPlan = plan
    activeStrategySnapshot = strategySnapshot
    reportStrategySnapshotBindings(plan: plan, snapshot: strategySnapshot)
  }

  private func reportStrategySnapshotBindings(
    plan: CameraConnectionPlan,
    snapshot: FujifilmProtocolStrategySnapshot
  ) {
    var bindings: [(stage: String, strategyID: String, fingerprint: String)] = [
      (
        stage: "activation",
        strategyID: plan.activationStrategy.rawValue,
        fingerprint: FujifilmStrategyDefinitionFingerprint.hex(snapshot.activation)
      )
    ]
    if let definition = snapshot.ptpInit {
      bindings.append((
        stage: "ptpInit",
        strategyID: plan.ptpInitStrategy.rawValue,
        fingerprint: FujifilmStrategyDefinitionFingerprint.hex(definition)
      ))
    }
    if let definition = snapshot.negotiation {
      bindings.append((
        stage: "negotiation",
        strategyID: plan.negotiationStrategy.rawValue,
        fingerprint: FujifilmStrategyDefinitionFingerprint.hex(definition)
      ))
    }
    if let definition = snapshot.galleryBootstrap {
      bindings.append((
        stage: "galleryBootstrap",
        strategyID: plan.galleryBootstrapStrategy.rawValue,
        fingerprint: FujifilmStrategyDefinitionFingerprint.hex(definition)
      ))
    }
    if let definition = snapshot.initialCatalog {
      bindings.append((
        stage: "initialCatalog",
        strategyID: plan.initialCatalogStrategy.rawValue,
        fingerprint: FujifilmStrategyDefinitionFingerprint.hex(definition)
      ))
    }

    for binding in bindings {
      report(
        "[OBS] CAMERA_STRATEGY_BIND planID=\(plan.id.rawValue) " +
          "revision=\(plan.revision) stage=\(binding.stage) " +
          "strategyID=\(binding.strategyID) fingerprint=\(binding.fingerprint)"
      )
    }
  }

  private func currentCommunicationGeneration() -> UInt64 {
    fetchLock.lock()
    let generation = communicationTerminationGeneration
    fetchLock.unlock()
    return generation
  }

  private func ensureCommunicationGenerationIsCurrent(_ generation: UInt64) throws {
    guard currentCommunicationGeneration() == generation else {
      throw NSError(
        domain: NSURLErrorDomain,
        code: NSURLErrorCancelled,
        userInfo: [NSLocalizedDescriptionKey: "图库加载已取消"]
      )
    }
  }

  func withExclusiveDownloadWindow<T>(_ operation: () async throws -> T) async throws -> T {
    try await downloadCoordinator.withExclusiveDownloadWindow(operation)
  }

  @discardableResult
  func beginExclusiveDownloadWindow() -> CameraVendorExclusiveDownloadWindowOwnerID {
    downloadCoordinator.beginExclusiveDownloadWindow()
  }

  func awaitExclusiveDownloadWindowReady(
    ownerID: CameraVendorExclusiveDownloadWindowOwnerID
  ) async throws {
    try await downloadCoordinator.awaitExclusiveDownloadWindowReady(ownerID: ownerID)
  }

  func endExclusiveDownloadWindow(ownerID: CameraVendorExclusiveDownloadWindowOwnerID) {
    downloadCoordinator.endExclusiveDownloadWindow(ownerID: ownerID)
  }

  private func forceEndExclusiveDownloadWindows() {
    downloadCoordinator.forceEndExclusiveDownloadWindows()
  }

  func interruptActiveDownload(reason: String) {
    downloadCoordinator.interruptActiveDownload(reason: reason)
  }

  func requestActiveDownloadCancellation(reason: String) {
    downloadCoordinator.requestActiveDownloadCancellation(reason: reason)
  }

  func beginVisibleThumbnailBatch(handles: [Int]) {
    ptpRuntime.beginVisibleThumbnailBatch(handles: handles)
  }

  func finishVisibleThumbnailBatch(handles: [Int]) {
    ptpRuntime.finishVisibleThumbnailBatch(handles: handles)
  }

  func beginMainlineGalleryFetch() throws -> UInt64 {
    CameraVendorFileLogger.log(
      "beginMainlineGalleryFetch: wifiConfigs=\(wifiCoordinator.configurationCount) prefersManual=\(wifiCoordinator.isManualRecoveryPreferred)"
    )
    report(
      "[OBS] GALLERY_FETCH_START wifiConfigs=\(wifiCoordinator.configurationSSIDs.joined(separator: ",")) " +
      "clientName=\(ptpClientName)"
    )
    fetchLock.lock()
    if isFetching {
      fetchLock.unlock()
      report("[OBS] GALLERY_FETCH_REJECTED_CONCURRENT")
      throw NSError(
        domain: "FujifilmGalleryEngine",
        code: CameraVendorGalleryFetchConcurrencyPolicy.concurrentFetchErrorCode,
        userInfo: [NSLocalizedDescriptionKey: "已有图库加载任务在进行，请等待当前连接完成"]
      )
    }
    isFetching = true
    let fetchGeneration = communicationTerminationGeneration
    fetchLock.unlock()
    return fetchGeneration
  }

  func restartMainlineGalleryFetchAfterConnectionReset() throws -> UInt64 {
    fetchLock.lock()
    defer { fetchLock.unlock() }
    // A BLE reconnect before the first PTP socket has been opened drains and
    // rotates the command lane without advancing the physical generation.
    // Keep the already reserved fetch lease in that case. A real PTP reset
    // clears isFetching and starts a fresh generation below.
    if !isFetching { isFetching = true }
    return communicationTerminationGeneration
  }

  func finishMainlineGalleryFetch(generation: UInt64) {
    fetchLock.lock()
    if communicationTerminationGeneration == generation {
      isFetching = false
    }
    fetchLock.unlock()
  }

  func appendGalleryRuntimeMessage(_ message: String) {
    report(message)
  }

  func buildGalleryRouteFailure(
    didCompleteWifiHandoff: Bool,
    diagnostics: [String],
    error: Error
  ) -> NSError {
    lifecycle.disconnect()
    let message = CameraVendorGalleryDiagnostics.composeFailureMessage(
      baseMessage: CameraVendorGalleryDiagnostics.galleryReadFailureBaseMessage(
        errorDescription: error.localizedDescription,
        didCompleteWifiHandoff: didCompleteWifiHandoff
      ),
      diagnostics: diagnostics
    )
    return NSError(
      domain: "FujifilmGalleryEngine",
      code: 1,
      userInfo: [NSLocalizedDescriptionKey: message]
    )
  }

  func connectGalleryPtp(
    communicationGeneration: UInt64,
    recorder: @escaping (String) -> Void,
    plan: CameraConnectionPlan,
    networkInterface: String,
    expectedLocalIPv4: String,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)? = nil
  ) throws -> IOSCameraPtpSessionEvidence {
    try ensureCommunicationGenerationIsCurrent(communicationGeneration)
    guard activeConnectionPlan == plan else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 5,
        userInfo: [NSLocalizedDescriptionKey: "PTP connect plan does not match the bound session plan"]
      )
    }
    let strategySnapshot = try requireActiveStrategySnapshot(for: plan)
    guard let ptpInitDefinition = strategySnapshot.ptpInit else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 12,
        userInfo: [NSLocalizedDescriptionKey: "PTP INIT Strategy is not available in the active plan"]
      )
    }
    guard !networkInterface.isEmpty,
          CameraVendorNetworkUtils.isUsableWifiIPv4Address(expectedLocalIPv4) else {
      throw NSError(
        domain: "FujifilmGalleryEngine",
        code: 11,
        userInfo: [NSLocalizedDescriptionKey: "缺少已确认的 Wi-Fi 接口或本地 IPv4，停止进入 PTP"]
      )
    }
    let connectStartedAt = Date()
    try lifecycle.connectTransportAndOpenSession(
      host: CameraVendorPtpConstants.defaultHost,
      clientName: ptpClientName,
      commandConnectTimeout: CameraVendorPtpConnectionStartupPolicy.commandConnectTimeoutSeconds,
      diagnosticHandler: recorder,
      purpose: .gallery,
      ptpInitDefinition: ptpInitDefinition,
      boundInterfaceName: networkInterface,
      expectedLocalIPv4: expectedLocalIPv4,
      progressHandler: progressHandler
    )
    try ensureCommunicationGenerationIsCurrent(communicationGeneration)
    recorder(
      "[OBS] GALLERY_TIMING_CONNECT seconds=" +
      String(format: "%.3f", Date().timeIntervalSince(connectStartedAt))
    )
    return IOSCameraPtpSessionEvidence(sessionID: "\(ptpClientName)-ptp")
  }

  func negotiateGalleryFunction(
    plan: CameraConnectionPlan,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)? = nil
  ) throws {
    guard activeConnectionPlan == plan else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 6,
        userInfo: [NSLocalizedDescriptionKey: "Function negotiation plan does not match the active session plan"]
      )
    }
    guard let definition = try requireActiveStrategySnapshot(for: plan).negotiation else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 13,
        userInfo: [NSLocalizedDescriptionKey: "Function negotiation Strategy is not available"]
      )
    }
    try lifecycle.negotiateGalleryFunction(
      definition: definition,
      connectionPlanID: plan.id,
      progressHandler: progressHandler
    )
  }

  func inspectGalleryFunction(
    plan: CameraConnectionPlan
  ) throws -> CameraGalleryFunctionFacts {
    guard activeConnectionPlan == plan else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 8,
        userInfo: [NSLocalizedDescriptionKey: "Function inspection plan does not match the active session plan"]
      )
    }
    guard let definition = try requireActiveStrategySnapshot(for: plan).negotiation else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 13,
        userInfo: [NSLocalizedDescriptionKey: "Function inspection Strategy is not available"]
      )
    }
    switch definition.inspectionAction {
    case .noFacts:
      report("[OBS] PTP_FUNCTION_INSPECTION strategy=\(definition.id.rawValue) facts=none")
      return .currentBaseline
    }
  }

  func prepareGallerySession(
    plan: CameraConnectionPlan,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)? = nil
  ) throws {
    guard activeConnectionPlan == plan else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 7,
        userInfo: [NSLocalizedDescriptionKey: "Gallery bootstrap plan does not match the active session plan"]
      )
    }
    guard let definition = try requireActiveStrategySnapshot(for: plan).galleryBootstrap else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 14,
        userInfo: [NSLocalizedDescriptionKey: "Gallery bootstrap Strategy is not available"]
      )
    }
    try lifecycle.prepareGallerySession(
      definition: definition,
      connectionPlanID: plan.id,
      progressHandler: progressHandler
    )
  }

  func resetFailedGalleryPtpAttempt() {
    lifecycle.disconnect()
  }

  func fetchCameraCatalog(query: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot {
    let epoch = catalogAuthority.epoch
    let result = try await ptpRuntime.fetchCameraCatalog(query: query)
    catalogAuthority.setCapabilities(result.capabilities, ifCurrentEpoch: epoch)
    return result
  }

  func fetchInitialCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    try await fetchInitialCameraCatalog(query: nil)
  }

  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    try await ptpRuntime.fetchExpandedCameraCatalog()
  }

  func fetchInitialCameraCatalog(
    query: CameraVendorCatalogQuery?
  ) async throws -> CameraVendorCatalogSnapshot {
    guard let currentPlan = activeConnectionPlan else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 3,
        userInfo: [NSLocalizedDescriptionKey: "Initial Catalog requires a bound connection plan"]
      )
    }
    guard let strategySnapshot = activeStrategySnapshot else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 4,
        userInfo: [NSLocalizedDescriptionKey: "Initial Catalog requires bound Strategy definitions"]
      )
    }
    guard let initialCatalogDefinition = strategySnapshot.initialCatalog else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 4,
        userInfo: [NSLocalizedDescriptionKey: "Initial Catalog Strategy is not available"]
      )
    }
    guard initialCatalogDefinition.id == currentPlan.initialCatalogStrategy else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 4,
        userInfo: [NSLocalizedDescriptionKey: "Initial Catalog Strategy does not match the bound plan"]
      )
    }
    guard let physicalSession = activePhysicalSession else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 5,
        userInfo: [NSLocalizedDescriptionKey: "Initial Catalog requires an active physical session"]
      )
    }
    let queryLabel = query?.label ?? "expanded-all"
    report(
      "[OBS] INITIAL_CATALOG_STRATEGY_BEGIN planID=\(currentPlan.id.rawValue) " +
        "revision=\(currentPlan.revision) strategyID=\(initialCatalogDefinition.id.rawValue) " +
        "queryLabel=\(queryLabel)"
    )
    let snapshot = try await ptpRuntime.fetchInitialCameraCatalog(
      definition: initialCatalogDefinition,
      query: query,
      revise: { responseFacts in
        let revisedFacts = physicalSession.facts.updating(
          catalogResponseFacts: responseFacts
        )
        guard let revision = try physicalSession.applyInitialCatalogResponseRevision(
          facts: revisedFacts
        ) else {
          throw NSError(
            domain: "FujifilmProtocolEngine",
            code: 6,
            userInfo: [NSLocalizedDescriptionKey: "Catalog response did not produce a plan revision"]
          )
        }
        activeConnectionPlan = revision.plan
        activeStrategySnapshot = revision.strategySnapshot
        report(
          "[OBS] CAMERA_PLAN_REVISION planID=\(revision.plan.id.rawValue) " +
            "revision=\(revision.plan.revision) reason=\(revision.summary.reason.rawValue) " +
            "changedStages=\(revision.summary.changedStages.map(\.rawValue).joined(separator: ",")) " +
            "preservedLockedStages=" +
            revision.summary.preservedLockedStages.map(\.rawValue).joined(separator: ",")
        )
      }
    )
    report(
      "[OBS] INITIAL_CATALOG_STRATEGY_END planID=\(activeConnectionPlan?.id.rawValue ?? currentPlan.id.rawValue) " +
        "revision=\(activeConnectionPlan?.revision ?? currentPlan.revision) " +
        "strategyID=\(activeConnectionPlan?.initialCatalogStrategy.rawValue ?? initialCatalogDefinition.id.rawValue) " +
        "queryLabel=\(queryLabel) handles=\(snapshot.orderedHandles.count)"
    )
    catalogAuthority.setCapabilities(snapshot.capabilities)
    return snapshot
  }

  private func requireActiveStrategySnapshot(
    for plan: CameraConnectionPlan
  ) throws -> FujifilmProtocolStrategySnapshot {
    guard activeConnectionPlan == plan, let activeStrategySnapshot else {
      throw NSError(
        domain: "FujifilmProtocolEngine",
        code: 11,
        userInfo: [NSLocalizedDescriptionKey: "Protocol Strategy definitions are not bound to this plan"]
      )
    }
    return activeStrategySnapshot
  }

  func fetchThumbnail(for handle: Int) async throws -> Data {
    try await fetchThumbnailWithInfo(for: handle).data
  }

  func fetchObjectInfo(for handle: Int) async throws -> CameraVendorCameraObjectInfo {
    let epoch = catalogAuthority.epoch
    let info = try await ptpRuntime.objectInfo(
      handle: UInt32(handle),
      readTimeout: CameraVendorBackgroundMetadataRefreshPolicy.objectInfoReadTimeoutSeconds
    )
    cacheObjectInfo(info, epoch: epoch)
    return info
  }

  func fetchThumbnailWithInfo(for handle: Int) async throws -> CameraVendorGalleryThumbnail {
    let (epoch, expectedSize) = catalogAuthority.epochAndCompressedSize(for: handle)
    let result = try await ptpRuntime.fetchThumbnailWithInfo(for: handle, expectedSize: expectedSize)
    if let info = result.objectInfo {
      cacheObjectInfo(info, epoch: epoch)
    }
    return result.thumbnail
  }

  func fetchPreviewImage(for handle: Int) async throws -> Data {
    try await ptpRuntime.fetchPreviewImage(for: handle)
  }

  func fetchPreviewImageWithInfo(for handle: Int) async throws -> CameraVendorGalleryPreview {
    let epoch = catalogAuthority.epoch
    let result = try await ptpRuntime.fetchPreviewImageWithInfo(for: handle)
    let info = result.objectInfo
    cacheObjectInfo(info, epoch: epoch)
    return CameraVendorGalleryPreview(
      data: result.data,
      item: CameraVendorGalleryItem(
        handle: info.handle,
        filename: info.filename,
        formatLabel: info.galleryFormatLabel,
        captureDate: info.captureDate,
        byteSizeText: info.compressedSize > 0
          ? ByteCountFormatter.string(fromByteCount: Int64(info.compressedSize), countStyle: .file)
          : "",
        compressedSize: info.compressedSize.nonzero,
        orientation: info.orientation
      )
    )
  }

  func performBackgroundKeepAlive() async throws {
    try await ptpRuntime.performBackgroundKeepAlive()
  }

  func downloadOriginal(for handle: Int) async throws -> Data {
    let expectedSize = catalogAuthority.compressedSize(for: handle)
    return try await downloadCoordinator.downloadOriginal(for: handle, expectedSize: expectedSize)
  }

  func downloadOriginalData(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode
  ) async throws -> CameraVendorDownloadedPhotoData {
    let (epoch, cachedMetadata) = catalogAuthority.epochAndDownloadMetadata(for: handle)
    let cachedInfo = cachedMetadata.map(CameraVendorCameraObjectInfo.init(metadata:))
    let result = try await downloadCoordinator.downloadOriginalData(
      for: handle,
      mode: mode,
      cachedInfo: cachedInfo
    )
    if let info = result.1 { cacheObjectInfo(info, epoch: epoch) }
    return CameraVendorDownloadedPhotoData(
      data: result.0,
      filename: result.1?.filename ?? "CamTransfer-\(handle).jpg"
    )
  }

  func downloadOriginalFile(for handle: Int) async throws -> CameraVendorDownloadedFile {
    try await downloadOriginalFile(for: handle, mode: .original)
  }

  func downloadOriginalFile(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode
  ) async throws -> CameraVendorDownloadedFile {
    let (epoch, cachedMetadata) = catalogAuthority.epochAndDownloadMetadata(for: handle)
    let cachedInfo = cachedMetadata.map(CameraVendorCameraObjectInfo.init(metadata:))
    let result = try await downloadCoordinator.downloadOriginalFile(
      for: handle,
      mode: mode,
      cachedInfo: cachedInfo
    )
    if let info = result.1 { cacheObjectInfo(info, epoch: epoch) }
    let filename = result.1?.filename ?? "CamTransfer-\(handle).bin"
    let item = CameraVendorGalleryItem(
      handle: handle,
      filename: filename,
      formatLabel: result.1?.galleryFormatLabel ?? "",
      captureDate: result.1?.captureDate ?? "",
      byteSizeText: result.1.map { info in
        info.compressedSize > 0 ? ByteCountFormatter.string(fromByteCount: Int64(info.compressedSize), countStyle: .file) : ""
      } ?? "",
      compressedSize: result.1?.compressedSize.nonzero,
      orientation: result.1?.orientation,
      downloadModeLabel: mode == .compressed ? "compressed" : "original"
    )
    return CameraVendorDownloadedFile(
      fileURL: result.0,
      filename: filename,
      mediaType: CameraVendorGalleryDownloadPolicy.mediaType(for: item),
      metadata: result.1.map(CameraVendorDownloadMetadata.init),
      downloadModeLabel: mode == .compressed ? "compressed" : "original",
      transferTiming: result.2
    )
  }

  private func cacheObjectInfo(_ info: CameraVendorCameraObjectInfo, epoch: UUID) {
    catalogAuthority.store(
      CameraGalleryDownloadObjectMetadata(
        handle: info.handle,
        storageID: info.storageID,
        formatCode: info.formatCode,
        compressedSize: info.compressedSize,
        thumbCompressedSize: info.thumbCompressedSize,
        filename: info.filename,
        captureDate: info.captureDate,
        orientation: info.orientation
      ),
      ifCurrentEpoch: epoch
    )
  }

  private func galleryItem(
    from info: CameraVendorCameraObjectInfo,
    formatHints: Set<CameraVendorGalleryFormatHint> = []
  ) -> CameraVendorGalleryItem {
    CameraVendorGalleryItem(
      handle: info.handle,
      filename: info.filename,
      formatLabel: info.galleryFormatLabel,
      captureDate: info.captureDate,
      byteSizeText: info.compressedSize > 0
        ? ByteCountFormatter.string(fromByteCount: Int64(info.compressedSize), countStyle: .file)
        : "",
      compressedSize: info.compressedSize.nonzero,
      orientation: info.orientation,
      formatHints: formatHints
    )
  }

  private func galleryItems(
    from infos: [CameraVendorCameraObjectInfo],
    formatHintsByHandle: [Int: Set<CameraVendorGalleryFormatHint>] = [:],
    preserveInputOrder: Bool = false
  ) -> [CameraVendorGalleryItem] {
    CameraVendorGalleryItemOrderingPolicy.galleryItems(
      from: infos,
      formatHintsByHandle: formatHintsByHandle,
      preserveInputOrder: preserveInputOrder
    )
  }

  private func report(_ message: String) {
    guard CameraVendorPtpDiagnosticLogPolicy.shouldEmit(message) else { return }
    if let diagnosticHandler {
      diagnosticHandler(message)
    } else {
      CameraVendorGalleryDiagnostics.log(message)
    }
  }
}


import Foundation
