import Foundation

struct IOSCameraDownloadHistoryRecord: Equatable, Codable {
  let cameraID: String
  let objectInfo: IOSCameraObjectInfo
  let thumbnailBytes: Data?
  let completedAt: Date
}

struct IOSCameraDownloadHistoryPayload: Equatable, Codable {
  let records: [IOSCameraDownloadHistoryRecord]
}



/// Owns the gallery-to-download handoff and the single PTP priority-download
/// window.  The composition engine delegates here instead of owning transfer
/// arbitration state alongside catalog and session state.
final class FujifilmGalleryDownloadCoordinator: CameraVendorExclusiveDownloadWindowControlling,
  CameraVendorActiveDownloadInterrupting,
  CameraVendorActiveDownloadCancellationRequesting {
  private final class WindowRelease: @unchecked Sendable {
    private enum State { case waiting, admitted, released }
    private let lock = NSLock()
    private var state: State = .waiting
    private var releaseHandler: (() -> Void)?

    init(releaseHandler: @escaping () -> Void) { self.releaseHandler = releaseHandler }

    func markAdmitted() -> Bool {
      lock.withLock {
        guard state == .waiting else { return false }
        state = .admitted
        return true
      }
    }

    func cancelWhileWaiting() {
      let handler: (() -> Void)? = lock.withLock {
        guard state == .waiting else { return nil }
        state = .released
        defer { releaseHandler = nil }
        return releaseHandler
      }
      handler?()
    }

    func release() {
      let handler: (() -> Void)? = lock.withLock {
        guard state != .released else { return nil }
        state = .released
        defer { releaseHandler = nil }
        return releaseHandler
      }
      handler?()
    }
  }

  private let objectTransfer: any FujifilmPtpObjectTransferTransport
  private let ptpRuntime: FujifilmPtpWireTransportRuntime
  private let diagnosticHandler: (String) -> Void
  private let communicationGeneration: () -> UInt64
  private let exclusiveDownloadWindowLock = NSLock()
  private var ownerIDs = Set<CameraVendorExclusiveDownloadWindowOwnerID>()
  private var generation: UInt64 = 0
  private var generationID: UUID?
  private var hasStartedPriorityBatch = false
  var endStateDidCommitHandler: (() -> Void)?

  init(
    objectTransfer: any FujifilmPtpObjectTransferTransport,
    ptpRuntime: FujifilmPtpWireTransportRuntime,
    diagnosticHandler: @escaping (String) -> Void,
    communicationGeneration: @escaping () -> UInt64
  ) {
    self.objectTransfer = objectTransfer
    self.ptpRuntime = ptpRuntime
    self.diagnosticHandler = diagnosticHandler
    self.communicationGeneration = communicationGeneration
  }

  func withExclusiveDownloadWindow<T>(_ operation: () async throws -> T) async throws -> T {
    let ownerID = beginExclusiveDownloadWindow()
    let release = WindowRelease { [weak self] in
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
    let ownerID: CameraVendorExclusiveDownloadWindowOwnerID
    let shouldReportBegin: Bool
    let currentGeneration: UInt64
    exclusiveDownloadWindowLock.lock()
    shouldReportBegin = ownerIDs.isEmpty
    if shouldReportBegin {
      generation &+= 1
      generationID = UUID()
      hasStartedPriorityBatch = false
    }
    ownerID = CameraVendorExclusiveDownloadWindowOwnerID(generationID: generationID!)
    ownerIDs.insert(ownerID)
    currentGeneration = generation
    exclusiveDownloadWindowLock.unlock()

    ptpRuntime.beginExclusiveDownloadWindow(ownerID: ownerID)
    let isCurrent = exclusiveDownloadWindowLock.withLock {
      generation == currentGeneration && ownerIDs.contains(ownerID)
    }
    if !isCurrent {
      ptpRuntime.endExclusiveDownloadWindow(ownerID: ownerID)
    } else if shouldReportBegin {
      diagnosticHandler("[OBS] PTP_EXCLUSIVE_DOWNLOAD_WINDOW_BEGIN")
    }
    return ownerID
  }

  func awaitExclusiveDownloadWindowReady(
    ownerID: CameraVendorExclusiveDownloadWindowOwnerID
  ) async throws {
    try await ptpRuntime.awaitExclusiveDownloadWindowReady(ownerID: ownerID)
    try Task.checkCancellation()
    let transition: UInt64? = try exclusiveDownloadWindowLock.withLock {
      guard ownerIDs.contains(ownerID) else { throw CancellationError() }
      guard !hasStartedPriorityBatch else { return nil }
      hasStartedPriorityBatch = true
      return generation
    }
    guard let transition else { return }
    try await ptpRuntime.runPriorityBatchTransition(ownerID: ownerID) {
      let shouldBegin = self.exclusiveDownloadWindowLock.withLock {
        self.generation == transition && self.ownerIDs.contains(ownerID) && self.hasStartedPriorityBatch
      }
      guard shouldBegin else { throw CancellationError() }
      self.diagnosticHandler("[OBS] PTP_PRIORITY_DOWNLOAD_BATCH_BEGIN_COMMAND_LANE")
      self.objectTransfer.beginPriorityDownloadBatch(generation: self.communicationGeneration())
    }
    let stillCurrent = exclusiveDownloadWindowLock.withLock {
      generation == transition && ownerIDs.contains(ownerID) && hasStartedPriorityBatch
    }
    guard stillCurrent else { throw CancellationError() }
    let counts = ptpRuntime.galleryRequestCounts()
    diagnosticHandler(
      "[OBS] PTP_EXCLUSIVE_DOWNLOAD_ADMISSION_READY active=\(counts.activeThumbnailCount + counts.activeBackgroundMetadataCount) pendingNonDownload=0 schedulerIdle=true"
    )
  }

  func endExclusiveDownloadWindow(ownerID: CameraVendorExclusiveDownloadWindowOwnerID) {
    let shouldFinishBatch: Bool
    exclusiveDownloadWindowLock.lock()
    guard ownerIDs.remove(ownerID) != nil else {
      exclusiveDownloadWindowLock.unlock()
      return
    }
    let isLastOwner = ownerIDs.isEmpty
    shouldFinishBatch = isLastOwner && hasStartedPriorityBatch
    if isLastOwner {
      generationID = nil
      hasStartedPriorityBatch = false
    }
    exclusiveDownloadWindowLock.unlock()
    let finalizer: (() -> Void)? = shouldFinishBatch ? { [weak self] in
      guard let self else { return }
      self.objectTransfer.finishPriorityDownloadBatchOnCommandLane()
      self.diagnosticHandler("[OBS] PRIORITY_DOWNLOAD_FINISH")
    } : nil
    ptpRuntime.endExclusiveDownloadWindow(ownerID: ownerID, afterSerialized: finalizer)
    if isLastOwner {
      endStateDidCommitHandler?()
    }
    if isLastOwner && !shouldFinishBatch {
      diagnosticHandler("[OBS] PRIORITY_DOWNLOAD_FINISH")
    }
  }

  func forceEndExclusiveDownloadWindows() {
    let hadOwners: Bool
    let shouldFinishBatch: Bool
    exclusiveDownloadWindowLock.lock()
    hadOwners = !ownerIDs.isEmpty
    shouldFinishBatch = hasStartedPriorityBatch
    ownerIDs.removeAll(keepingCapacity: false)
    generation &+= 1
    generationID = nil
    hasStartedPriorityBatch = false
    exclusiveDownloadWindowLock.unlock()
    guard hadOwners else { return }
    let finalizer: (() -> Void)? = shouldFinishBatch ? { [weak self] in
      guard let self else { return }
      self.objectTransfer.finishPriorityDownloadBatchOnCommandLane()
      self.diagnosticHandler("[OBS] PRIORITY_DOWNLOAD_FINISH")
    } : nil
    ptpRuntime.forceEndExclusiveDownloadWindow(afterSerialized: finalizer)
    if !shouldFinishBatch { diagnosticHandler("[OBS] PRIORITY_DOWNLOAD_FINISH") }
  }

  func interruptActiveDownload(reason: String) {
    diagnosticHandler("[OBS] PTP_ACTIVE_DOWNLOAD_INTERRUPT reason=\(reason)")
    objectTransfer.invalidateInFlightOperationForPriorityDownload(reason: reason)
  }

  func requestActiveDownloadCancellation(reason: String) {
    diagnosticHandler("[OBS] PTP_ACTIVE_DOWNLOAD_SOFT_CANCEL_REQUESTED reason=\(reason)")
    objectTransfer.requestActiveDownloadCancellation(reason: reason)
  }

  func downloadOriginal(for handle: Int, expectedSize: UInt32?) async throws -> Data {
    try await ptpRuntime.downloadOriginal(for: handle, expectedSize: expectedSize)
  }

  func downloadOriginalData(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode,
    cachedInfo: CameraVendorCameraObjectInfo?
  ) async throws -> (Data, CameraVendorCameraObjectInfo?) {
    try await ptpRuntime.downloadOriginalData(for: handle, mode: mode, cachedInfo: cachedInfo)
  }

  func downloadOriginalFile(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode,
    cachedInfo: CameraVendorCameraObjectInfo?
  ) async throws -> (URL, CameraVendorCameraObjectInfo?, CameraVendorOriginalFileTransferTiming) {
    try await ptpRuntime.downloadOriginalFile(for: handle, mode: mode, cachedInfo: cachedInfo)
  }
}
