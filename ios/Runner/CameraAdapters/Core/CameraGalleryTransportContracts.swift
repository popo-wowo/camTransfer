import Foundation

protocol CameraGalleryTransport {
  var galleryCapabilities: GalleryCapabilities { get }
  func loadGalleryCapabilities() async throws -> GalleryCapabilities
  func mutateGallery(_ mutation: GalleryCameraMutation) async throws -> CameraVendorCatalogSnapshot
  func fetchInitialCameraCatalog() async throws -> CameraVendorCatalogSnapshot
  func fetchInitialCameraCatalog(
    query: CameraVendorCatalogQuery?
  ) async throws -> CameraVendorCatalogSnapshot
  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot
  func fetchCameraCatalog(query: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot
  func fetchThumbnail(for handle: Int) async throws -> Data
  func fetchThumbnailWithInfo(for handle: Int) async throws -> CameraVendorGalleryThumbnail
  func fetchPreviewImage(for handle: Int) async throws -> Data
  func fetchPreviewImageWithInfo(for handle: Int) async throws -> CameraVendorGalleryPreview
  func downloadOriginal(for handle: Int) async throws -> Data
  func downloadOriginalData(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode
  ) async throws -> CameraVendorDownloadedPhotoData
  func downloadOriginalFile(for handle: Int) async throws -> CameraVendorDownloadedFile
  func downloadOriginalFile(
    for handle: Int,
    mode: CameraVendorTransferDownloadMode
  ) async throws -> CameraVendorDownloadedFile
}

protocol CameraVendorGalleryObjectInfoSource {
  func fetchObjectInfo(for handle: Int) async throws -> CameraVendorCameraObjectInfo
}

struct CameraVendorGalleryThumbnail {
  let data: Data
  let item: CameraVendorGalleryItem?
  let objectInfo: CameraVendorCameraObjectInfo?

  init(
    data: Data,
    item: CameraVendorGalleryItem?,
    objectInfo: CameraVendorCameraObjectInfo? = nil
  ) {
    self.data = data
    self.item = item
    self.objectInfo = objectInfo
  }
}

struct CameraVendorGalleryPreview {
  let data: Data
  let item: CameraVendorGalleryItem?
}

struct CameraVendorGalleryWifiHandoffResult {
  let joinedSSID: String
  let didCompleteWifiHandoff: Bool
}

extension CameraGalleryTransport {
  var galleryCapabilities: GalleryCapabilities { .empty }
  func loadGalleryCapabilities() async throws -> GalleryCapabilities { .empty }
  func mutateGallery(_ mutation: GalleryCameraMutation) async throws -> CameraVendorCatalogSnapshot {
    throw CameraVendorGalleryError.unsupported
  }
  func fetchInitialCameraCatalog(
    query: CameraVendorCatalogQuery?
  ) async throws -> CameraVendorCatalogSnapshot {
    if let query {
      return try await fetchCameraCatalog(query: query)
    }
    return try await fetchInitialCameraCatalog()
  }

  func fetchInitialCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    throw NSError(
      domain: "CameraGalleryTransport",
      code: NSURLErrorUnsupportedURL,
      userInfo: [NSLocalizedDescriptionKey: "当前相机服务不支持读取初始目录"]
    )
  }

  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    throw NSError(
      domain: "CameraGalleryTransport",
      code: NSURLErrorUnsupportedURL,
      userInfo: [NSLocalizedDescriptionKey: "当前相机服务不支持读取普通全量目录"]
    )
  }

  func fetchCameraCatalog(query _: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot {
    throw NSError(
      domain: "CameraGalleryTransport",
      code: NSURLErrorUnsupportedURL,
      userInfo: [NSLocalizedDescriptionKey: "当前相机服务不支持相机端目录筛选"]
    )
  }

  func fetchThumbnailWithInfo(for handle: Int) async throws -> CameraVendorGalleryThumbnail {
    CameraVendorGalleryThumbnail(data: try await fetchThumbnail(for: handle), item: nil, objectInfo: nil)
  }

  func fetchPreviewImage(for handle: Int) async throws -> Data {
    try await fetchThumbnail(for: handle)
  }

  func fetchPreviewImageWithInfo(for handle: Int) async throws -> CameraVendorGalleryPreview {
    CameraVendorGalleryPreview(data: try await fetchPreviewImage(for: handle), item: nil)
  }

  func downloadOriginalData(
    for handle: Int,
    mode _: CameraVendorTransferDownloadMode
  ) async throws -> CameraVendorDownloadedPhotoData {
    CameraVendorDownloadedPhotoData(
      data: try await downloadOriginal(for: handle),
      filename: "CamTransfer-\(handle).jpg"
    )
  }

  func downloadOriginalFile(
    for handle: Int,
    mode _: CameraVendorTransferDownloadMode
  ) async throws -> CameraVendorDownloadedFile {
    try await downloadOriginalFile(for: handle)
  }
}



typealias CameraVendorGalleryFormatHint = CameraGalleryFormatHint

enum CameraVendorGalleryFormatResolutionPolicy {
  static func isResolvedStillOrVideoFormat(_ formatLabel: String) -> Bool {
    switch formatLabel.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
    case "JPG", "JPEG", "HEIF", "HEIC", "HIF", "RAW", "RAF", "VIDEO", "MOV", "MP4":
      return true
    default:
      return false
    }
  }
}

typealias CameraVendorGalleryItem = CameraGalleryCatalogItem

enum CameraVendorCatalogPlaceholderPolicy {
  static func placeholderItems(
    from handles: [UInt32],
    dateGroups: [CameraVendorSpecifiedObjectDateGroup] = [],
    formatHintsByHandle: [Int: Set<CameraVendorGalleryFormatHint>] = [:]
  ) -> [CameraVendorGalleryItem] {
    let orderedHandles = orderedUniqueHandles(from: handles)
    let datesByHandle = captureDatesByHandle(
      orderedHandles: orderedHandles,
      dateGroups: dateGroups
    )
    return orderedHandles.map { handle in
      CameraVendorGalleryItem(
        handle: Int(handle),
        filename: String(format: "0x%08X", handle),
        formatLabel: "",
        captureDate: datesByHandle[handle] ?? "",
        byteSizeText: "",
        formatHints: formatHintsByHandle[Int(handle), default: []]
      )
    }
  }

  static func expandedStillFormatHints(
    baselineHandles: [UInt32],
    expandedStillHandles: [UInt32]
  ) -> [Int: Set<CameraVendorGalleryFormatHint>] {
    let baseline = Set(baselineHandles)
    return Dictionary(uniqueKeysWithValues: expandedStillHandles.compactMap { handle in
      guard !baseline.contains(handle) else { return nil }
      return (Int(handle), Set([CameraVendorGalleryFormatHint.extendedStillCandidate]))
    })
  }

  private static func orderedUniqueHandles(from handles: [UInt32]) -> [UInt32] {
    var seen = Set<UInt32>()
    return handles.filter { seen.insert($0).inserted }
  }

  private static func captureDatesByHandle(
    orderedHandles: [UInt32],
    dateGroups: [CameraVendorSpecifiedObjectDateGroup]
  ) -> [UInt32: String] {
    guard !orderedHandles.isEmpty, !dateGroups.isEmpty else { return [:] }
    var result: [UInt32: String] = [:]
    var handleIndex = 0
    for group in dateGroups {
      for _ in 0..<Int(group.objectCount) {
        guard handleIndex < orderedHandles.count else { return result }
        result[orderedHandles[handleIndex]] = group.dateText
        handleIndex += 1
      }
    }
    return result
  }
}

enum CameraVendorBackgroundMetadataRefreshPolicy {
  static let objectInfoReadTimeoutSeconds: TimeInterval = 3.0
  static let readImageInfoTimeoutSeconds: TimeInterval = 3.0
  static let readImageInfoKeepAliveIntervalSeconds: TimeInterval = 6.0
  static let readImageInfoKeepAliveHandle = CameraVendorReferenceAppCurrentImageContextPolicy.currentImageHandle

  static func shouldContinue(
    taskIsCancelled: Bool,
    sessionIsConnected: Bool,
    capturedGeneration: UInt64,
    currentGeneration: UInt64,
    isPriorityDownloadActive: Bool = false
  ) -> Bool {
    !taskIsCancelled && sessionIsConnected && capturedGeneration == currentGeneration && !isPriorityDownloadActive
  }

  static func shouldDisconnectSessionAfterFailure(
    _ error: Error,
    isPriorityDownloadActive: Bool = false
  ) -> Bool {
    guard !isPriorityDownloadActive else { return false }
    return CameraTransportFailureDispositionPolicy.disposition(
      for: error,
      context: .backgroundMetadata
    ) == .sessionTerminal
  }

  static func shouldCacheReadImageInfoKeepAliveResult() -> Bool { false }
}

struct CameraVendorBackgroundMetadataRefreshState: Equatable {
  let communicationGeneration: UInt64
  let pendingHandles: [Int]
}

enum CameraVendorBackgroundMetadataRefreshResumePolicy {
  static func initialState(
    handles: [Int],
    communicationGeneration: UInt64
  ) -> CameraVendorBackgroundMetadataRefreshState? {
    let uniqueHandles = deduplicatedHandles(handles)
    guard !uniqueHandles.isEmpty else { return nil }
    return CameraVendorBackgroundMetadataRefreshState(
      communicationGeneration: communicationGeneration,
      pendingHandles: uniqueHandles
    )
  }

  static func appendingHandles(
    _ handles: [Int],
    to state: CameraVendorBackgroundMetadataRefreshState?
  ) -> CameraVendorBackgroundMetadataRefreshState? {
    guard let state else { return nil }
    let pendingHandles = deduplicatedHandles(state.pendingHandles + handles)
    guard !pendingHandles.isEmpty else { return nil }
    return CameraVendorBackgroundMetadataRefreshState(
      communicationGeneration: state.communicationGeneration,
      pendingHandles: pendingHandles
    )
  }

  static func removingResolvedHandles(
    _ handles: [Int],
    from state: CameraVendorBackgroundMetadataRefreshState?
  ) -> CameraVendorBackgroundMetadataRefreshState? {
    guard let state else { return nil }
    let resolvedHandles = Set(handles)
    let pendingHandles = state.pendingHandles.filter { !resolvedHandles.contains($0) }
    guard !pendingHandles.isEmpty else { return nil }
    return CameraVendorBackgroundMetadataRefreshState(
      communicationGeneration: state.communicationGeneration,
      pendingHandles: pendingHandles
    )
  }

  static func resumableState(
    _ state: CameraVendorBackgroundMetadataRefreshState?,
    currentGeneration: UInt64,
    sessionIsConnected: Bool,
    isPriorityDownloadActive: Bool
  ) -> CameraVendorBackgroundMetadataRefreshState? {
    guard let state,
          state.communicationGeneration == currentGeneration,
          sessionIsConnected,
          !isPriorityDownloadActive,
          !state.pendingHandles.isEmpty else {
      return nil
    }
    return state
  }

  private static func deduplicatedHandles(_ handles: [Int]) -> [Int] {
    var seen = Set<Int>()
    return handles.filter { seen.insert($0).inserted }
  }
}

enum CameraVendorPriorityDownloadExclusivePtpPolicy {
  static func shouldInvalidateInFlightPtpOperation(
    activeThumbnailRequests: Int,
    activeBackgroundMetadataRequests: Int
  ) -> Bool {
    false
  }
}

enum CameraVendorGalleryItemOrderingPolicy {
  static func galleryItems(
    from infos: [CameraVendorCameraObjectInfo],
    formatHintsByHandle: [Int: Set<CameraVendorGalleryFormatHint>] = [:],
    preserveInputOrder: Bool = false
  ) -> [CameraVendorGalleryItem] {
    let orderedInfos = preserveInputOrder ? infos : infos.sorted {
      if $0.captureDate != $1.captureDate {
        return $0.captureDate > $1.captureDate
      }
      return $0.handle > $1.handle
    }
    return orderedInfos.map { info in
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
        formatHints: formatHintsByHandle[info.handle, default: []]
      )
    }
  }
}


enum CameraVendorDownloadedMediaType: Equatable {
  case photo
  case raw
  case video
}

struct CameraVendorOriginalFileTransferTiming: Equatable, Sendable {
  let byteCount: Int
  let prepareMs: Int
  let requestToFirstByteMs: Int
  let socketReceiveMs: Int
  let fileWriteMs: Int
  let commandGapMs: Int
  let transferMs: Int
  let executor: String
  let d235ReadSize: UInt32?
  let initialReadSize: UInt32
  let finalReadSize: UInt32
  let fallbackCount: Int

  init(
    byteCount: Int,
    prepareMs: Int,
    requestToFirstByteMs: Int,
    socketReceiveMs: Int,
    fileWriteMs: Int,
    commandGapMs: Int,
    transferMs: Int,
    executor: String = "unknown",
    d235ReadSize: UInt32? = nil,
    initialReadSize: UInt32 = 0,
    finalReadSize: UInt32 = 0,
    fallbackCount: Int = 0
  ) {
    self.byteCount = byteCount
    self.prepareMs = prepareMs
    self.requestToFirstByteMs = requestToFirstByteMs
    self.socketReceiveMs = socketReceiveMs
    self.fileWriteMs = fileWriteMs
    self.commandGapMs = commandGapMs
    self.transferMs = transferMs
    self.executor = executor
    self.d235ReadSize = d235ReadSize
    self.initialReadSize = initialReadSize
    self.finalReadSize = finalReadSize
    self.fallbackCount = fallbackCount
  }

  var speedMBps: Double {
    guard transferMs > 0 else { return 0 }
    return (Double(byteCount) / 1_048_576.0) / (Double(transferMs) / 1_000.0)
  }
}

struct CameraVendorDownloadedFile {
  let fileURL: URL
  let filename: String
  let mediaType: CameraVendorDownloadedMediaType
  let metadata: CameraVendorDownloadMetadata?
  let downloadModeLabel: String
  let transferTiming: CameraVendorOriginalFileTransferTiming?

  init(
    fileURL: URL,
    filename: String,
    mediaType: CameraVendorDownloadedMediaType,
    metadata: CameraVendorDownloadMetadata? = nil,
    downloadModeLabel: String = "original",
    transferTiming: CameraVendorOriginalFileTransferTiming? = nil
  ) {
    self.fileURL = fileURL
    self.filename = filename
    self.mediaType = mediaType
    self.metadata = metadata
    self.downloadModeLabel = downloadModeLabel
    self.transferTiming = transferTiming
  }
}

/// ObjectInfo fields that must survive the transport boundary and remain
/// available to saving, history, recovery, and the download center.
struct CameraVendorDownloadMetadata: Equatable, Sendable {
  let handle: Int
  let storageID: UInt32
  let formatCode: UInt16
  let compressedSize: UInt32
  let thumbCompressedSize: UInt32
  let filename: String
  let captureDate: String
  let orientation: Int?

  init(info: CameraVendorCameraObjectInfo) {
    handle = info.handle
    storageID = info.storageID
    formatCode = info.formatCode
    compressedSize = info.compressedSize
    thumbCompressedSize = info.thumbCompressedSize
    filename = info.filename
    captureDate = info.captureDate
    orientation = info.orientation
  }
}

struct CameraVendorDownloadedPhotoData {
  let data: Data
  let filename: String
}

enum CameraVendorGalleryDownloadPolicy {
  static func canDownloadOriginal(_ item: CameraVendorGalleryItem) -> Bool {
    let label = item.formatLabel.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
    // Offscreen entries have only a camera handle. The download path reads
    // fresh ObjectInfo before transferring the file.
    if label.isEmpty, let handle = UInt32(exactly: item.handle),
       item.filename == String(format: "0x%08X", handle) {
      return true
    }
    if ["JPG", "JPEG", "HEIF", "HEIC", "HIF", "RAW", "RAF", "VIDEO", "MOV", "MP4"].contains(label) {
      return true
    }
    let filename = item.filename.uppercased()
    return [".JPG", ".JPEG", ".HEIF", ".HEIC", ".HIF", ".RAW", ".RAF", ".MOV", ".MP4"]
      .contains(where: filename.hasSuffix)
  }

  static func mediaType(for item: CameraVendorGalleryItem) -> CameraVendorDownloadedMediaType {
    switch item.formatLabel.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
    case "VIDEO", "MOV", "MP4":
      return .video
    case "RAW", "RAF":
      return .raw
    case "JPG", "JPEG", "HEIF", "HEIC", "HIF":
      return .photo
    default:
      let ext = (item.filename as NSString).pathExtension.uppercased()
      if ["MOV", "MP4"].contains(ext) || item.formatHints.contains(.video) { return .video }
      if ["RAF", "RAW"].contains(ext) || item.formatHints.contains(.raw) { return .raw }
      return .photo
    }
  }
}

enum CameraVendorPhotoLibrarySaveInputPolicy {
  static let shouldSavePhotoDownloadsFromTemporaryFile = false

  static func shouldSavePhotoDownloadFromData(
    filename: String,
    mediaType: CameraVendorDownloadedMediaType
  ) -> Bool {
    guard mediaType == .photo else { return false }
    let ext = (filename as NSString).pathExtension.lowercased()
    return ext == "heic" || ext == "heif"
  }
}

enum CameraVendorDownloadPipelinePolicy {
  static let streamDownloadThresholdBytes: UInt32 = 64 * 1_024 * 1_024

  static func shouldUseDataFastPath(
    mediaType: CameraVendorDownloadedMediaType,
    compressedSize: UInt32?
  ) -> Bool {
    false
  }
}

enum CameraVendorDownloadExecutionRoute: Equatable {
  case dataFastPath
  case file
}

enum CameraVendorDownloadExecutionRoutePolicy {
  static func route(
    mediaType: CameraVendorDownloadedMediaType,
    compressedSize: UInt32?
  ) -> CameraVendorDownloadExecutionRoute {
    CameraVendorDownloadPipelinePolicy.shouldUseDataFastPath(
      mediaType: mediaType,
      compressedSize: compressedSize
    ) ? .dataFastPath : .file
  }
}

enum CameraVendorDownloadState: Equatable {
  case idle
  case queued
  case downloading
  case saved
  case failed(String)
}

struct CameraVendorQueuedDownloadRequest: Equatable {
  let handle: Int
  let mode: CameraVendorTransferDownloadMode
}

struct CameraVendorDownloadProgress: Equatable {
  let position: Int
  let total: Int

  var displayText: String {
    "\(position)/\(total)"
  }
}

struct CameraVendorGalleryState: Equatable {
  var items: [CameraVendorGalleryItem] = []
  var selectedHandles: Set<Int> = []
  var isLoading = false
  var errorMessage: String?
  private var downloadStates: [Int: CameraVendorDownloadState] = [:]
  private var downloadProgress: [Int: CameraVendorDownloadProgress] = [:]
  private var downloadModes: [Int: CameraVendorTransferDownloadMode] = [:]
  private var downloadQueue: [Int] = []

  init(items: [CameraVendorGalleryItem] = []) {
    self.items = items
  }

  mutating func replaceItems(_ items: [CameraVendorGalleryItem]) {
    self.items = items
    let validHandles = Set(items.map(\.handle))
    selectedHandles = selectedHandles.intersection(validHandles)
  }

  mutating func toggleSelection(handle: Int) {
    if selectedHandles.contains(handle) {
      selectedHandles.remove(handle)
    } else {
      selectedHandles.insert(handle)
    }
  }

  mutating func setSelection(handles: Set<Int>) {
    selectedHandles = handles
  }

  mutating func selectAll() {
    selectedHandles = Set(downloadableHandles(from: items.map(\.handle)))
  }

  mutating func clearSelection() {
    selectedHandles.removeAll()
  }

  mutating func enqueueDownloads(
    for handles: [Int],
    mode: CameraVendorTransferDownloadMode = .original
  ) {
    enqueueDownloads(
      handles.map { CameraVendorQueuedDownloadRequest(handle: $0, mode: mode) }
    )
  }

  mutating func enqueueDownloads(_ requests: [CameraVendorQueuedDownloadRequest]) {
    for request in requests {
      let handle = request.handle
      guard downloadStates[handle] != .saved else { continue }
      if downloadStates[handle] != .queued, !downloadQueue.contains(handle) {
        downloadQueue.append(handle)
      }
      downloadStates[handle] = .queued
      downloadProgress[handle] = nil
      downloadModes[handle] = request.mode
    }
    selectedHandles.subtract(requests.map(\.handle))
  }

  mutating func markDownloadStarted(handle: Int) {
    downloadQueue.removeAll { $0 == handle }
    downloadStates[handle] = .downloading
  }

  mutating func markDownloadStarted(handle: Int, position: Int, total: Int) {
    downloadQueue.removeAll { $0 == handle }
    downloadStates[handle] = .downloading
    downloadProgress[handle] = CameraVendorDownloadProgress(position: position, total: total)
  }

  mutating func markDownloadFinished(handle: Int) {
    downloadQueue.removeAll { $0 == handle }
    downloadStates[handle] = .saved
    downloadProgress[handle] = nil
    downloadModes.removeValue(forKey: handle)
  }

  mutating func markDownloadFailed(handle: Int, message: String) {
    downloadQueue.removeAll { $0 == handle }
    downloadStates[handle] = .failed(message)
    downloadProgress[handle] = nil
  }

  @discardableResult
  mutating func markPendingDownloadsFailedAfterFatalFailure(message: String) -> Set<Int> {
    var changedHandles = Set<Int>()
    for handle in downloadQueue where downloadStates[handle] == .queued {
      downloadStates[handle] = .failed(message)
      downloadProgress[handle] = nil
      changedHandles.insert(handle)
    }
    downloadQueue.removeAll { changedHandles.contains($0) }
    return changedHandles
  }

  @discardableResult
  mutating func pauseQueuedDownloads() -> [Int] {
    let pausedHandles = queuedDownloadHandles()
    for handle in pausedHandles {
      downloadStates[handle] = .idle
      downloadProgress.removeValue(forKey: handle)
      downloadModes.removeValue(forKey: handle)
    }
    downloadQueue.removeAll { pausedHandles.contains($0) }
    return pausedHandles
  }

  @discardableResult
  mutating func terminateActiveDownloadSession(activeHandle: Int?) -> Set<Int> {
    var changedHandles = Set(pauseQueuedDownloads())
    if let activeHandle, downloadStates[activeHandle] == .downloading {
      downloadStates[activeHandle] = .idle
      downloadProgress.removeValue(forKey: activeHandle)
      downloadModes.removeValue(forKey: activeHandle)
      changedHandles.insert(activeHandle)
    }
    return changedHandles
  }

  mutating func requeueInterruptedDownload(
    handle: Int,
    mode: CameraVendorTransferDownloadMode
  ) {
    downloadQueue.removeAll { $0 == handle }
    downloadQueue.insert(handle, at: 0)
    downloadStates[handle] = .queued
    downloadProgress[handle] = nil
    downloadModes[handle] = mode
  }

  mutating func clearSavedDownloadCache(handle: Int) {
    guard downloadStates[handle] == .saved else { return }
    downloadStates.removeValue(forKey: handle)
    downloadProgress.removeValue(forKey: handle)
    downloadModes.removeValue(forKey: handle)
    downloadQueue.removeAll { $0 == handle }
    selectedHandles.remove(handle)
  }

  @discardableResult
  mutating func clearAllSavedDownloadCache() -> Int {
    let savedHandles = downloadStates.compactMap { entry in
      entry.value == .saved ? entry.key : nil
    }
    for handle in savedHandles {
      downloadStates.removeValue(forKey: handle)
      downloadProgress.removeValue(forKey: handle)
      downloadModes.removeValue(forKey: handle)
    }
    downloadQueue.removeAll { savedHandles.contains($0) }
    selectedHandles.subtract(savedHandles)
    return savedHandles.count
  }

  mutating func updateThumbnail(handle: Int, data: Data, resolvedItem: CameraVendorGalleryItem? = nil) {
    guard let index = items.firstIndex(where: { $0.handle == handle }) else {
      return
    }
    if let resolvedItem {
      var merged = NativeGalleryMetadataMergePolicy.mergedItem(
        existingItem: items[index],
        resolvedItem: resolvedItem
      )
      merged.thumbnailData = data
      items[index] = merged
    } else {
      items[index].thumbnailData = data
    }
  }

  func downloadState(for handle: Int) -> CameraVendorDownloadState {
    downloadStates[handle] ?? .idle
  }

  func downloadMode(for handle: Int) -> CameraVendorTransferDownloadMode {
    downloadModes[handle] ?? .original
  }

  func savedDownloadHandles() -> Set<Int> {
    Set(downloadStates.compactMap { entry in
      entry.value == .saved ? entry.key : nil
    })
  }

  func downloadableHandles(from handles: [Int]) -> [Int] {
    handles.filter { handle in
      switch downloadState(for: handle) {
      case .idle, .failed:
        return true
      case .queued, .downloading, .saved:
        return false
      }
    }
  }

  func queuedDownloadHandles() -> [Int] {
    downloadQueue.filter { downloadStates[$0] == .queued }
  }

  func pendingDownloadRequests() -> [CameraVendorQueuedDownloadRequest] {
    var activeHandles = downloadStates.compactMap { entry -> Int? in
      guard entry.value == .downloading else { return nil }
      return entry.key
    }
    activeHandles.sort { lhs, rhs in
      let leftPosition = downloadProgress[lhs]?.position ?? Int.max
      let rightPosition = downloadProgress[rhs]?.position ?? Int.max
      if leftPosition != rightPosition {
        return leftPosition < rightPosition
      }
      return lhs < rhs
    }
    let orderedHandles = activeHandles + queuedDownloadHandles()
    return orderedHandles.map {
      CameraVendorQueuedDownloadRequest(handle: $0, mode: downloadMode(for: $0))
    }
  }

  func nextQueuedDownloadHandle() -> Int? {
    queuedDownloadHandles().first
  }

  func downloadProgressText(for handle: Int) -> String? {
    downloadProgress[handle]?.displayText
  }
}
