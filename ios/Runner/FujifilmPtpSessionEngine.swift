import Foundation

/// Owns the single physical PTP lineage used by the production gallery route.
/// Gallery and download policy may use the command lane, but they do not own
/// the active session, generation counter, or lane replacement decision.
final class FujifilmPtpSessionAuthority {
  private let lock = NSLock()
  private var storedCommandLane = CameraCommandLane()
  private var storedActiveSession: FujifilmCameraSession?
  private var storedGeneration: UInt64 = 0

  var commandLane: CameraCommandLane {
    lock.withLock { storedCommandLane }
  }

  var activeSession: FujifilmCameraSession? {
    get { lock.withLock { storedActiveSession } }
    set { lock.withLock { storedActiveSession = newValue } }
  }

  var generation: UInt64 {
    get { lock.withLock { storedGeneration } }
    set { lock.withLock { storedGeneration = newValue } }
  }

  @discardableResult
  func replaceCommandLane() -> CameraCommandLane {
    lock.withLock {
      storedCommandLane = CameraCommandLane()
      return storedCommandLane
    }
  }
}

private final class CameraVendorExclusiveDownloadWindowRelease: @unchecked Sendable {
  private enum State {
    case waiting
    case admitted
    case released
  }

  private let lock = NSLock()
  private var state = State.waiting
  private var releaseHandler: (() -> Void)?

  init(releaseHandler: @escaping () -> Void) {
    self.releaseHandler = releaseHandler
  }

  func markAdmitted() -> Bool {
    lock.withLock {
      guard case .waiting = state else { return false }
      state = .admitted
      return true
    }
  }

  func cancelWhileWaiting() {
    let handler: (() -> Void)? = lock.withLock {
      guard case .waiting = state else { return nil }
      state = .released
      let handler = releaseHandler
      releaseHandler = nil
      return handler
    }
    handler?()
  }

  func release() {
    let handler: (() -> Void)? = lock.withLock {
      guard case .released = state else {
        state = .released
        let handler = releaseHandler
        releaseHandler = nil
        return handler
      }
      return nil
    }
    handler?()
  }
}

struct FujifilmPtpRecoveryContext {
  let host: String
  let client: String
  let purpose: FujifilmPtpWireTransportPurpose
  let diagnostics: ((String) -> Void)?
  let planID: CameraConnectionPlanID?
  let startup: PtpInitStrategyDefinition
  let negotiation: SessionNegotiationStrategyDefinition
  let bootstrap: GalleryBootstrapStrategyDefinition
  let boundInterfaceName: String?
  let expectedLocalIPv4: String?
}

final class FujifilmPtpWireTransportRuntime {
  private final class ExclusiveDownloadWindowGeneration {
    var ownerIDs: Set<CameraVendorExclusiveDownloadWindowOwnerID>
    let acquisition: ExclusiveDownloadLeaseAcquisition

    init(
      ownerID: CameraVendorExclusiveDownloadWindowOwnerID,
      acquisition: ExclusiveDownloadLeaseAcquisition
    ) {
      ownerIDs = [ownerID]
      self.acquisition = acquisition
    }
  }

  private final class ExclusiveDownloadLeaseAcquisition {
    private final class State {
      private let lock = NSLock()
      private var isCancelled = false
      private var lease: CameraCommandLease?

      func cancel(afterSerialized finalizer: (() -> Void)? = nil) {
        let leaseToRelease: CameraCommandLease?
        lock.lock()
        isCancelled = true
        leaseToRelease = lease
        lease = nil
        lock.unlock()
        leaseToRelease?.release(afterSerialized: finalizer)
      }

      func install(_ lease: CameraCommandLease) throws {
        let wasCancelled: Bool
        lock.lock()
        wasCancelled = isCancelled
        if !wasCancelled {
          self.lease = lease
        }
        lock.unlock()
        if wasCancelled {
          lease.release()
          throw CancellationError()
        }
      }

      func checkReady() throws {
        let isReady = lock.withLock {
          !isCancelled && lease != nil
        }
        guard isReady else { throw CancellationError() }
      }
    }

    private let state: State
    private let task: Task<Void, Error>

    init(commandLane: CameraCommandLane) {
      let state = State()
      self.state = state
      task = Task {
        let lease = try await commandLane.acquireExclusiveDownloadLease()
        try state.install(lease)
      }
    }

    func waitUntilReady() async throws {
      try await task.value
      try state.checkReady()
      try Task.checkCancellation()
    }

    func cancel(afterSerialized finalizer: (() -> Void)? = nil) {
      task.cancel()
      state.cancel(afterSerialized: finalizer)
    }
  }

  private let lifecycle: any FujifilmPtpSessionLifecycleTransport
  private let galleryProtocol: any FujifilmPtpGalleryProtocolTransport
  private let objectTransfer: any FujifilmPtpObjectTransferTransport
  private let commandLane: CameraCommandLane
  private let stateLock = NSLock()
  private let exclusiveDownloadLeaseLock = NSLock()
  private let diagnosticHandler: (String) -> Void
  private let communicationGeneration: () -> UInt64
  private let runtimeGeneration: UInt64
  private var transportEpoch: UInt64 = 0
  private let invalidateObjectCache: () -> Void
  private var exclusiveDownloadWindowGenerations: [
    UUID: ExclusiveDownloadWindowGeneration
  ] = [:]
  private var isExclusiveDownloadWindowActive = false
  private var activeThumbnailRequestCount = 0
  private var activeBackgroundMetadataRequestCount = 0
  private var visibleThumbnailBatchHandles = Set<Int>()
  private var lastThumbnailActivityAt: Date = .distantPast
  private var hasReportedExclusiveDownloadWindowReady = false

  init(
    lifecycle: any FujifilmPtpSessionLifecycleTransport,
    galleryProtocol: any FujifilmPtpGalleryProtocolTransport,
    objectTransfer: any FujifilmPtpObjectTransferTransport,
    commandLane: CameraCommandLane,
    diagnosticHandler: @escaping (String) -> Void,
    invalidateObjectCache: @escaping () -> Void = {},
    communicationGeneration: @escaping () -> UInt64
  ) {
    self.lifecycle = lifecycle
    self.galleryProtocol = galleryProtocol
    self.objectTransfer = objectTransfer
    self.commandLane = commandLane
    self.diagnosticHandler = diagnosticHandler
    self.communicationGeneration = communicationGeneration
    self.runtimeGeneration = communicationGeneration()
    self.invalidateObjectCache = invalidateObjectCache
  }

  // The outer communication generation protects ownership of the lane.
  // A local PTP reopen supersedes queued wire operations, without cancelling
  // BLE or Wi-Fi or releasing the currently admitted download lease.
  private func operationEpoch() -> UInt64 {
    stateLock.withLock { transportEpoch }
  }

  private func ensureCurrent(_ epoch: UInt64) throws {
    try Task.checkCancellation()
    guard runtimeGeneration == communicationGeneration(), !commandLane.isTerminated,
          epoch == operationEpoch() else { throw CancellationError() }
  }

  // Called on the already admitted command lane. Snapshot the bound plan
  // before opening a socket, since the wire drops its bindings during open.
  private func restoreSession(epoch: inout UInt64) throws {
    try ensureCurrent(epoch)
    guard let context = lifecycle.recoveryContext else {
      throw CameraVendorGalleryError.contextUnknown
    }
    let ptpInitDefinition = context.startup
    let attempts = ptpInitDefinition.retryTiming.connectionMaxAttempts
    guard attempts > 0 else { throw CameraVendorGalleryError.contextUnknown }
    let log = context.diagnostics ?? diagnosticHandler
    guard let boundInterfaceName = context.boundInterfaceName,
          let expectedLocalIPv4 = context.expectedLocalIPv4,
          let currentNetwork = CameraVendorNetworkUtils.wifiInterfaceSnapshot(),
          CameraVendorPtpRecoveryNetworkPolicy.canReuseObservedBinding(
            expectedInterface: boundInterfaceName,
            expectedIPv4: expectedLocalIPv4,
            currentInterface: currentNetwork.name,
            currentIPv4: currentNetwork.ipv4
          ) else {
      log("[OBS] PTP_PRIORITY_DOWNLOAD_RECONNECT_STOP reason=wifi-binding-evidence-mismatch")
      throw CameraVendorGalleryError.contextUnknown
    }
    for attempt in 1...attempts {
      try ensureCurrent(epoch)
      epoch = stateLock.withLock {
        transportEpoch &+= 1
        return transportEpoch
      }
      invalidateObjectCache()
      log("[OBS] PTP_PRIORITY_DOWNLOAD_RECONNECT_BEGIN attempt=\(attempt)")
      do {
        if ptpInitDefinition.startupDelaySeconds > 0 {
          Thread.sleep(forTimeInterval: ptpInitDefinition.startupDelaySeconds)
        }
        try ensureCurrent(epoch)
        try lifecycle.connectTransportAndOpenSession(host: context.host, clientName: context.client,
          commandConnectTimeout: CameraVendorPtpConnectionStartupPolicy.commandConnectTimeoutSeconds,
          diagnosticHandler: log, purpose: context.purpose, ptpInitDefinition: ptpInitDefinition,
          boundInterfaceName: boundInterfaceName, expectedLocalIPv4: expectedLocalIPv4,
          progressHandler: nil)
        try ensureCurrent(epoch)
        try lifecycle.negotiateGalleryFunction(definition: context.negotiation,
          connectionPlanID: context.planID, progressHandler: nil)
        try ensureCurrent(epoch)
        try lifecycle.prepareGallerySession(definition: context.bootstrap,
          connectionPlanID: context.planID, progressHandler: nil)
        try ensureCurrent(epoch)
        guard lifecycle.isSessionConnected else { throw URLError(.notConnectedToInternet) }
        log("[OBS] PTP_PRIORITY_DOWNLOAD_RECONNECT_COMPLETE attempt=\(attempt)")
        return
      } catch {
        lifecycle.disconnect()
        try ensureCurrent(epoch)
        guard attempt < attempts, !(error is CancellationError),
              CameraVendorPtpReconnectErrorPolicy.shouldRetry(error) else { throw error }
        let delay = retryDelaySeconds(afterFailedAttempt: attempt,
          backoff: ptpInitDefinition.retryTiming.connectionRetryBackoff)
        log("[OBS] PTP_PRIORITY_DOWNLOAD_RECONNECT_RETRY attempt=\(attempt) delay=\(delay)")
        Thread.sleep(forTimeInterval: delay)
      }
    }
  }

  private func retryDelaySeconds(
    afterFailedAttempt attempt: Int,
    backoff: CameraConnectionRetryBackoffID
  ) -> TimeInterval {
    switch backoff {
    case .currentLinearHalfSecond:
      return CameraVendorPtpConnectionStartupPolicy.retryDelaySeconds(
        afterFailedAttempt: attempt
      )
    }
  }

  private func prepareDownload(epoch: inout UInt64) throws -> Bool {
    try ensureCurrent(epoch)
    reportExclusiveDownloadWindowReadyIfNeeded()
    guard !lifecycle.galleryContextInvalidated else { throw CameraVendorGalleryError.contextUnknown }
    if lifecycle.isSessionConnected { return false }
    guard !lifecycle.hasChangedGalleryScope else { throw CameraVendorGalleryError.contextUnknown }
    try restoreSession(epoch: &epoch)
    return true
  }

  static func verifyReopenedObject(_ previous: CameraVendorCameraObjectInfo?,
                                   fresh: CameraVendorCameraObjectInfo?) throws {
    guard let previous else { return }
    guard let fresh, fresh.handle == previous.handle,
          !previous.hasResolvedDownloadFilename || previous.filename == fresh.filename,
          previous.storageID == 0 || fresh.storageID == 0 || previous.storageID == fresh.storageID,
          previous.captureDate.isEmpty || fresh.captureDate.isEmpty || previous.captureDate == fresh.captureDate
    else { throw CameraVendorGalleryError.contextUnknown }
  }

  func withExclusiveDownloadWindow<T>(_ operation: () async throws -> T) async throws -> T {
    let ownerID = beginExclusiveDownloadWindow()
    let release = CameraVendorExclusiveDownloadWindowRelease { [weak self] in
      self?.endExclusiveDownloadWindow(ownerID: ownerID)
    }
    return try await withTaskCancellationHandler {
      defer { release.release() }
      try await awaitExclusiveDownloadWindowReady(ownerID: ownerID)
      try Task.checkCancellation()
      guard release.markAdmitted() else { throw CancellationError() }
      return try await operation()
    } onCancel: {
      release.cancelWhileWaiting()
    }
  }

  @discardableResult
  func beginExclusiveDownloadWindow() -> CameraVendorExclusiveDownloadWindowOwnerID {
    let ownerID = CameraVendorExclusiveDownloadWindowOwnerID()
    beginExclusiveDownloadWindow(ownerID: ownerID)
    return ownerID
  }

  func beginExclusiveDownloadWindow(ownerID: CameraVendorExclusiveDownloadWindowOwnerID) {
    exclusiveDownloadLeaseLock.lock()
    if let generation = exclusiveDownloadWindowGenerations[ownerID.generationID] {
      generation.ownerIDs.insert(ownerID)
    } else {
      let shouldActivate = exclusiveDownloadWindowGenerations.isEmpty
      let acquisition = ExclusiveDownloadLeaseAcquisition(commandLane: commandLane)
      exclusiveDownloadWindowGenerations[ownerID.generationID] =
        ExclusiveDownloadWindowGeneration(
          ownerID: ownerID,
          acquisition: acquisition
        )
      if shouldActivate {
        activateExclusiveDownloadWindow()
      }
    }
    exclusiveDownloadLeaseLock.unlock()
  }

  func awaitExclusiveDownloadWindowReady(
    ownerID: CameraVendorExclusiveDownloadWindowOwnerID
  ) async throws {
    let acquisition: ExclusiveDownloadLeaseAcquisition? = exclusiveDownloadLeaseLock.withLock {
      guard let generation = exclusiveDownloadWindowGenerations[ownerID.generationID],
        generation.ownerIDs.contains(ownerID) else {
        return nil
      }
      return generation.acquisition
    }
    guard let acquisition else { throw CancellationError() }
    try await acquisition.waitUntilReady()
    try Task.checkCancellation()
  }

  func runPriorityBatchTransition<T>(
    ownerID: CameraVendorExclusiveDownloadWindowOwnerID,
    _ operation: () throws -> T
  ) async throws -> T {
    try await commandLane.run(priority: .download) {
      guard self.exclusiveDownloadLeaseLock.withLock({
        self.exclusiveDownloadWindowGenerations[ownerID.generationID]?
          .ownerIDs.contains(ownerID) == true
      }) else {
        throw CancellationError()
      }
      return try operation()
    }
  }

  func endExclusiveDownloadWindow(
    ownerID: CameraVendorExclusiveDownloadWindowOwnerID,
    afterSerialized finalizer: (() -> Void)? = nil
  ) {
    let acquisition: ExclusiveDownloadLeaseAcquisition?
    let shouldDeactivate: Bool
    exclusiveDownloadLeaseLock.lock()
    guard let generation = exclusiveDownloadWindowGenerations[ownerID.generationID],
      generation.ownerIDs.remove(ownerID) != nil else {
      exclusiveDownloadLeaseLock.unlock()
      return
    }
    if generation.ownerIDs.isEmpty {
      exclusiveDownloadWindowGenerations.removeValue(forKey: ownerID.generationID)
      acquisition = generation.acquisition
    } else {
      acquisition = nil
    }
    shouldDeactivate = acquisition != nil && exclusiveDownloadWindowGenerations.isEmpty
    if shouldDeactivate {
      deactivateExclusiveDownloadWindow()
    }
    exclusiveDownloadLeaseLock.unlock()
    acquisition?.cancel(afterSerialized: finalizer)
  }

  func forceEndExclusiveDownloadWindow(afterSerialized finalizer: (() -> Void)? = nil) {
    let acquisitions: [ExclusiveDownloadLeaseAcquisition]
    exclusiveDownloadLeaseLock.lock()
    acquisitions = exclusiveDownloadWindowGenerations.values.map(\.acquisition)
    exclusiveDownloadWindowGenerations.removeAll(keepingCapacity: false)
    if !acquisitions.isEmpty {
      deactivateExclusiveDownloadWindow()
    }
    exclusiveDownloadLeaseLock.unlock()
    for (index, acquisition) in acquisitions.enumerated() {
      acquisition.cancel(afterSerialized: index == 0 ? finalizer : nil)
    }
  }

  func beginVisibleThumbnailBatch(handles: [Int]) {
    stateLock.lock()
    visibleThumbnailBatchHandles.formUnion(handles)
    lastThumbnailActivityAt = Date()
    let pendingCount = visibleThumbnailBatchHandles.count
    stateLock.unlock()
    diagnosticHandler("[OBS] THUMBNAIL_VISIBLE_BATCH_BEGIN count=\(handles.count) pending=\(pendingCount)")
  }

  func finishVisibleThumbnailBatch(handles: [Int]) {
    stateLock.lock()
    visibleThumbnailBatchHandles.subtract(handles)
    lastThumbnailActivityAt = Date()
    let pendingCount = visibleThumbnailBatchHandles.count
    stateLock.unlock()
    diagnosticHandler("[OBS] THUMBNAIL_VISIBLE_BATCH_END count=\(handles.count) pending=\(pendingCount)")
  }

  func fetchThumbnailWithInfo(
    for handle: Int,
    expectedSize: UInt32?
  ) async throws -> (thumbnail: CameraVendorGalleryThumbnail, objectInfo: CameraVendorCameraObjectInfo?) {
    let operationGeneration = operationEpoch()
    try ensureCurrent(operationGeneration)
    return try await commandLane.run(priority: .visibleThumbnail) {
      try self.ensureCurrent(operationGeneration)
      try self.beginThumbnailRequest(handle: handle)
      defer { self.endThumbnailRequest(handle: handle) }
      let result = try self.objectTransfer.thumbWithInfo(
        handle: UInt32(handle),
        expectedSize: expectedSize
      )
      let item = result.objectInfo.map { info in
        CameraVendorGalleryItem(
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
      }
      try self.ensureCurrent(operationGeneration)
      return (
        CameraVendorGalleryThumbnail(data: result.data, item: item, objectInfo: result.objectInfo),
        result.objectInfo
      )
    }
  }

  func fetchPreviewImage(for handle: Int) async throws -> Data {
    let operationGeneration = operationEpoch()
    return try await commandLane.run(priority: .hdPreview) {
      try self.ensureCurrent(operationGeneration)
      let data = try self.objectTransfer.previewImage(handle: UInt32(handle))
      try self.ensureCurrent(operationGeneration)
      return data
    }
  }

  func fetchPreviewImageWithInfo(
    for handle: Int
  ) async throws -> CameraVendorPreviewImageFetchResult {
    let operationGeneration = operationEpoch()
    return try await commandLane.run(priority: .hdPreview) {
      try self.ensureCurrent(operationGeneration)
      let result = try self.objectTransfer.previewImageWithInfo(handle: UInt32(handle))
      try self.ensureCurrent(operationGeneration)
      return result
    }
  }

  func performBackgroundKeepAlive() async throws {
    let operationGeneration = operationEpoch()
    try await commandLane.run(priority: .keepAlive) {
      try self.ensureCurrent(operationGeneration)
      let handle = Int(CameraVendorBackgroundMetadataRefreshPolicy.readImageInfoKeepAliveHandle)
      try self.beginBackgroundMetadataRequest(handle: handle)
      defer { self.endBackgroundMetadataRequest(handle: handle) }
      _ = try self.galleryProtocol.cameraVendorLatestObjectInfo(
        preferredHandle: CameraVendorBackgroundMetadataRefreshPolicy.readImageInfoKeepAliveHandle,
        readTimeout: CameraVendorBackgroundMetadataRefreshPolicy.readImageInfoTimeoutSeconds
      )
      try self.ensureCurrent(operationGeneration)
    }
    diagnosticHandler(
      "[OBS] GALLERY_BACKGROUND_READ_IMAGE_INFO_KEEP_ALIVE_OK " +
      "op=0x9054 handle=0x\(String(format: "%08X", CameraVendorBackgroundMetadataRefreshPolicy.readImageInfoKeepAliveHandle))"
    )
  }

  func downloadOriginal(for handle: Int, expectedSize: UInt32?) async throws -> Data {
    let operationGeneration = operationEpoch()
    return try await commandLane.run(priority: .download) {
      var epoch = operationGeneration
      let reopened = try self.prepareDownload(epoch: &epoch)
      let data = try self.objectTransfer.object(handle: UInt32(handle), expectedSize: reopened ? nil : expectedSize)
      try self.ensureCurrent(epoch)
      return data
    }
  }

  func downloadOriginalData(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode,
    cachedInfo: CameraVendorCameraObjectInfo?
  ) async throws -> (Data, CameraVendorCameraObjectInfo?) {
    let operationGeneration = operationEpoch()
    return try await commandLane.run(priority: .download) {
      var epoch = operationGeneration
      let reopened = try self.prepareDownload(epoch: &epoch)
      let info = try ((reopened ? nil : cachedInfo) ?? self.objectTransfer.objectInfo(handle: UInt32(handle), readTimeout: 15).reliableDownloadMetadata)
      if reopened { try Self.verifyReopenedObject(cachedInfo, fresh: info) }
      let formatLabel = info?.galleryFormatLabel ?? ""
      let expectedSize = info?.compressedSize.nonzero
      try self.ensureCurrent(epoch)
      let objectData = try self.objectTransfer.objectData(
        handle: UInt32(handle),
        expectedSize: expectedSize,
        formatLabel: formatLabel,
        downloadMode: mode
      )
      try self.ensureCurrent(epoch)
      return (objectData.data, objectData.info ?? info)
    }
  }

  func downloadOriginalFile(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode,
    cachedInfo: CameraVendorCameraObjectInfo?
  ) async throws -> (URL, CameraVendorCameraObjectInfo?, CameraVendorOriginalFileTransferTiming) {
    let operationGeneration = operationEpoch()
    return try await commandLane.run(priority: .download) {
      var epoch = operationGeneration
      let reopened = try self.prepareDownload(epoch: &epoch)
      let usableCache = reopened ? nil : cachedInfo
      let fileResult = try self.objectTransfer.objectFile(
        handle: UInt32(handle),
        cachedInfo: usableCache,
        downloadMode: mode
      )
      let info = fileResult.info.reliableDownloadMetadata ?? usableCache
      do {
        try self.ensureCurrent(epoch)
        if reopened { try Self.verifyReopenedObject(cachedInfo, fresh: fileResult.info) }
      } catch {
        try? FileManager.default.removeItem(at: fileResult.fileURL)
        throw error
      }
      return (fileResult.fileURL, info, fileResult.timing)
    }
  }

  func fetchInitialCameraCatalog(
    definition: InitialCatalogStrategyDefinition,
    query: CameraVendorCatalogQuery? = nil,
    revise: (CameraCatalogResponseFacts) throws -> Void
  ) async throws -> CameraVendorCatalogSnapshot {
    let epoch = operationEpoch()
    return try await commandLane.runExclusiveSessionMutation {
      try self.ensureCurrent(epoch)
      try self.galleryProtocol.prepareCameraVendorLegacyGalleryLoadIfNeeded()
      try self.ensureCurrent(epoch)
      let snapshot: CameraVendorCatalogSnapshot
      if let query {
        // A restored filter no longer describes the failed query's membership.
        snapshot = try self.galleryProtocol.cameraVendorCatalogSnapshot(query: query)
      } else {
        let validateInitialRead = { try self.ensureCurrent(epoch) }
        let readHandles = {
          try self.ensureCurrent(epoch)
          return try self.galleryProtocol.cameraVendorInitialCatalogWithoutDateGroups(validateInitialRead: validateInitialRead)
        }
        snapshot = try FujifilmInitialCatalogStrategyExecutor.execute(
          definition: definition,
          fetch: {
            try FujifilmResponseDrivenInitialCatalogExecutor.execute(
              directFetch: { try self.galleryProtocol.cameraVendorInitialCatalogSnapshot(validateInitialRead: validateInitialRead) },
              revise: { facts in
                try self.ensureCurrent(epoch)
                try revise(facts)
              },
              readHandles: readHandles
            )
          },
          recover: readHandles
        )
      }
      try self.ensureCurrent(epoch)
      return snapshot
    }
  }

  func fetchCameraCatalog(query: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot {
    let epoch = operationEpoch()
    return try await commandLane.runExclusiveSessionMutation {
      try self.ensureCurrent(epoch)
      let result = try self.galleryProtocol.cameraVendorCatalogSnapshot(query: query)
      try self.ensureCurrent(epoch)
      return result
    }
  }

  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    let epoch = operationEpoch()
    return try await commandLane.runExclusiveSessionMutation {
      try self.ensureCurrent(epoch)
      let result = try self.galleryProtocol.cameraVendorInitialCatalogSnapshot(validateInitialRead: nil)
      try self.ensureCurrent(epoch)
      return result
    }
  }

  func objectInfo(
    handle: UInt32,
    readTimeout: TimeInterval
  ) async throws -> CameraVendorCameraObjectInfo {
    let epoch = operationEpoch()
    return try await commandLane.run(priority: .details) {
      try self.ensureCurrent(epoch)
      try self.beginBackgroundMetadataRequest(handle: Int(handle))
      defer { self.endBackgroundMetadataRequest(handle: Int(handle)) }
      let result = try self.objectTransfer.objectInfo(handle: handle, readTimeout: readTimeout)
      try self.ensureCurrent(epoch)
      return result
    }
  }

  private func beginThumbnailRequest(handle: Int) throws {
    stateLock.lock()
    if isExclusiveDownloadWindowActive {
      stateLock.unlock()
      diagnosticHandler("[OBS] THUMBNAIL_REQUEST_REJECTED_PRIORITY_DOWNLOAD handle=0x\(String(format: "%08X", handle))")
      throw NSError(
        domain: "FujifilmGalleryEngine",
        code: CameraVendorPriorityDownloadThumbnailGatePolicy.suspendedThumbnailErrorCode,
        userInfo: [NSLocalizedDescriptionKey: "下载期间暂停缩略图加载"]
      )
    }
    activeThumbnailRequestCount += 1
    lastThumbnailActivityAt = Date()
    let activeCount = activeThumbnailRequestCount
    stateLock.unlock()
    diagnosticHandler("[OBS] THUMBNAIL_REQUEST_BEGIN handle=0x\(String(format: "%08X", handle)) active=\(activeCount)")
  }

  private func endThumbnailRequest(handle: Int) {
    stateLock.lock()
    activeThumbnailRequestCount = max(0, activeThumbnailRequestCount - 1)
    visibleThumbnailBatchHandles.remove(handle)
    lastThumbnailActivityAt = Date()
    let activeCount = activeThumbnailRequestCount
    let pendingCount = visibleThumbnailBatchHandles.count
    stateLock.unlock()
    diagnosticHandler(
      "[OBS] THUMBNAIL_REQUEST_END handle=0x\(String(format: "%08X", handle)) " +
      "active=\(activeCount) pending=\(pendingCount)"
    )
  }

  private func currentThumbnailLaneState() -> (activeCount: Int, pendingCount: Int, lastActivityAt: Date) {
    stateLock.lock()
    let state = (activeThumbnailRequestCount, visibleThumbnailBatchHandles.count, lastThumbnailActivityAt)
    stateLock.unlock()
    return state
  }

  func galleryRequestCounts() -> (
    activeThumbnailCount: Int,
    activeBackgroundMetadataCount: Int,
    pendingThumbnailCount: Int
  ) {
    stateLock.lock()
    let counts = (
      activeThumbnailRequestCount,
      activeBackgroundMetadataRequestCount,
      visibleThumbnailBatchHandles.count
    )
    stateLock.unlock()
    return counts
  }

  private func activateExclusiveDownloadWindow() {
    stateLock.lock()
    isExclusiveDownloadWindowActive = true
    hasReportedExclusiveDownloadWindowReady = false
    stateLock.unlock()
  }

  private func deactivateExclusiveDownloadWindow() {
    stateLock.lock()
    isExclusiveDownloadWindowActive = false
    stateLock.unlock()
  }

  private func reportExclusiveDownloadWindowReadyIfNeeded() {
    stateLock.lock()
    let shouldReport = isExclusiveDownloadWindowActive && !hasReportedExclusiveDownloadWindowReady
    if shouldReport {
      hasReportedExclusiveDownloadWindowReady = true
    }
    stateLock.unlock()
    if shouldReport {
      diagnosticHandler("[OBS] PTP_EXCLUSIVE_DOWNLOAD_WINDOW_READY")
    }
  }

  private func beginBackgroundMetadataRequest(handle: Int) throws {
    stateLock.lock()
    if isExclusiveDownloadWindowActive {
      stateLock.unlock()
      diagnosticHandler("[OBS] GALLERY_BACKGROUND_METADATA_REJECTED_PRIORITY_DOWNLOAD handle=0x\(String(format: "%08X", handle))")
      throw NSError(
        domain: "FujifilmGalleryEngine",
        code: NSURLErrorCancelled,
        userInfo: [NSLocalizedDescriptionKey: "下载期间暂停后台元数据加载"]
      )
    }
    activeBackgroundMetadataRequestCount += 1
    let activeCount = activeBackgroundMetadataRequestCount
    stateLock.unlock()
    diagnosticHandler("[OBS] GALLERY_BACKGROUND_METADATA_REQUEST_BEGIN handle=0x\(String(format: "%08X", handle)) active=\(activeCount)")
  }

  private func endBackgroundMetadataRequest(handle: Int) {
    stateLock.lock()
    activeBackgroundMetadataRequestCount = max(0, activeBackgroundMetadataRequestCount - 1)
    let activeCount = activeBackgroundMetadataRequestCount
    stateLock.unlock()
    diagnosticHandler("[OBS] GALLERY_BACKGROUND_METADATA_REQUEST_END handle=0x\(String(format: "%08X", handle)) active=\(activeCount)")
  }
}
