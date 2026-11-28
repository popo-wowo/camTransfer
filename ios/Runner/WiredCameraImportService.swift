import Foundation
import ImageCaptureCore
import ImageIO
import UIKit

protocol WiredCameraImportServiceDelegate: AnyObject {
  func wiredCameraImportServiceDidUpdateAuthorization(_ service: WiredCameraImportService, isAuthorized: Bool)
  func wiredCameraImportServiceDidUpdateDevices(_ service: WiredCameraImportService, devices: [WiredCameraImportDevice])
  func wiredCameraImportServiceDidStartLoadingItems(_ service: WiredCameraImportService)
  func wiredCameraImportService(
    _ service: WiredCameraImportService,
    didUpdateItems items: [WiredCameraImportItem],
    isCompleteCatalog: Bool
  )
  func wiredCameraImportService(_ service: WiredCameraImportService, didUpdateThumbnailFor itemID: String, thumbnail: UIImage)
  func wiredCameraImportService(_ service: WiredCameraImportService, didFailWith message: String)
}

final class WiredCameraImportService: NSObject {
  weak var delegate: WiredCameraImportServiceDelegate?
  var downloadProgressHandler: ((String, Int64, Int64) -> Void)?

  private let browser = ICDeviceBrowser()
  private var camerasByID: [String: ICCameraDevice] = [:]
  private var filesByID: [String: ICCameraFile] = [:]
  private weak var activeCamera: ICCameraDevice?
  private var isDeleteRequestInFlight = false
  private var isForegroundOperationInFlight = false
  private var activeThumbnailRequestItemID: String?
  private var queuedThumbnailItemIDs: [String] = []
  private var queuedThumbnailItemIDSet: Set<String> = []
  private var resolvedThumbnailItemIDs: Set<String> = []
  private var failedThumbnailItemIDs: Set<String> = []
  private var thumbnailIdleWaiters: [CheckedContinuation<Void, Never>] = []
  private var activeDownloadProgressObservation: NSKeyValueObservation?
  private var pendingCatalogPublication: DispatchWorkItem?
  private var pendingCatalogFinalization: DispatchWorkItem?
  private var lastCatalogPublishedAt: Date?
  private var catalogStartedAt: Date?
  private var isCompleteCatalog = false
  private var receivedCompleteCatalogSignal = false

  override init() {
    super.init()
    browser.delegate = self
    if #available(iOS 15.2, *) {
      if let mask = ICDeviceTypeMask(rawValue: ICDeviceTypeMask.camera.rawValue | ICDeviceLocationTypeMask.local.rawValue) {
        browser.browsedDeviceTypeMask = mask
      }
    }
  }

  deinit {
    stop()
  }

  func start() {
    requestContentsAuthorizationIfNeeded { [weak self] authorized in
      guard let self else { return }
      self.delegate?.wiredCameraImportServiceDidUpdateAuthorization(self, isAuthorized: authorized)
      guard authorized else {
        self.delegate?.wiredCameraImportService(self, didFailWith: "没有外部相机访问权限，请在系统弹窗中允许后重试")
        return
      }
      if !self.browser.isBrowsing {
        self.browser.start()
      }
      self.publishDevices()
    }
  }

  func stop() {
    if browser.isBrowsing {
      browser.stop()
    }
    activeCamera?.requestCloseSession(options: nil, completion: { _ in })
    activeCamera = nil
    filesByID.removeAll()
    isDeleteRequestInFlight = false
    isForegroundOperationInFlight = false
    activeDownloadProgressObservation = nil
    activeThumbnailRequestItemID = nil
    queuedThumbnailItemIDs.removeAll()
    queuedThumbnailItemIDSet.removeAll()
    resolvedThumbnailItemIDs.removeAll()
    failedThumbnailItemIDs.removeAll()
    pendingCatalogPublication?.cancel()
    pendingCatalogPublication = nil
    pendingCatalogFinalization?.cancel()
    pendingCatalogFinalization = nil
    lastCatalogPublishedAt = nil
    catalogStartedAt = nil
    isCompleteCatalog = false
    receivedCompleteCatalogSignal = false
    resumeThumbnailIdleWaiters()
  }

  func openDevice(id: String) {
    guard let camera = camerasByID[id] else {
      delegate?.wiredCameraImportService(self, didFailWith: "没有找到这台有线相机")
      return
    }

    activeCamera = camera
    camera.delegate = self
    pendingCatalogPublication?.cancel()
    pendingCatalogPublication = nil
    pendingCatalogFinalization?.cancel()
    pendingCatalogFinalization = nil
    lastCatalogPublishedAt = nil
    catalogStartedAt = Date()
    isCompleteCatalog = false
    receivedCompleteCatalogSignal = false
    filesByID.removeAll()
    delegate?.wiredCameraImportServiceDidStartLoadingItems(self)

    if camera.hasOpenSession {
      mergeFilesAndPublish(from: camera, source: "already-open")
      scheduleCatalogFinalizationIfSystemCatalogIsComplete(camera)
      return
    }

    camera.requestOpenSession(options: nil) { [weak self, weak camera] error in
      DispatchQueue.main.async {
        guard let self, let camera else { return }
        if let error {
          self.delegate?.wiredCameraImportService(self, didFailWith: "打开相机会话失败：\(error.localizedDescription)")
          return
        }
        self.mergeFilesAndPublish(from: camera, source: "session-open")
        self.scheduleCatalogFinalizationIfSystemCatalogIsComplete(camera)
      }
    }
  }

  func requestThumbnail(for itemID: String) {
    guard let file = filesByID[itemID] else { return }
    if let thumbnail = file.thumbnail {
      resolvedThumbnailItemIDs.insert(itemID)
      delegate?.wiredCameraImportService(self, didUpdateThumbnailFor: itemID, thumbnail: UIImage(cgImage: thumbnail))
      return
    }
    guard !isDeleteRequestInFlight,
          !isForegroundOperationInFlight,
          WiredCameraThumbnailQueuePolicy.shouldEnqueue(
            itemID: itemID,
            resolvedItemIDs: resolvedThumbnailItemIDs,
            failedItemIDs: failedThumbnailItemIDs,
            activeItemID: activeThumbnailRequestItemID,
            queuedItemIDs: queuedThumbnailItemIDSet
          ) else { return }
    queuedThumbnailItemIDs.append(itemID)
    queuedThumbnailItemIDSet.insert(itemID)
    startNextThumbnailRequestIfNeeded()
  }

  func requestThumbnails(in priorityOrder: [String]) {
    guard !isDeleteRequestInFlight, !isForegroundOperationInFlight else { return }
    let requestedIDs = priorityOrder.reduce(into: [String]()) { result, itemID in
      guard !result.contains(itemID),
            WiredCameraThumbnailQueuePolicy.shouldEnqueue(
              itemID: itemID,
              resolvedItemIDs: resolvedThumbnailItemIDs,
              failedItemIDs: failedThumbnailItemIDs,
              activeItemID: activeThumbnailRequestItemID,
              queuedItemIDs: []
            ),
            let file = filesByID[itemID],
            file.thumbnail == nil else {
        return
      }
      result.append(itemID)
    }
    guard !requestedIDs.isEmpty else { return }

    let requestedSet = Set(requestedIDs)
    let remainingIDs = queuedThumbnailItemIDs.filter { !requestedSet.contains($0) }
    queuedThumbnailItemIDs = requestedIDs + remainingIDs
    queuedThumbnailItemIDSet = Set(queuedThumbnailItemIDs)
    startNextThumbnailRequestIfNeeded()
  }

  func retryFailedThumbnails() {
    failedThumbnailItemIDs.removeAll()
  }

  func downloadFile(for itemID: String) async throws -> WiredCameraDownloadedFile {
    guard CamTransferProAccessController.shared.canModify(.wired) else {
      throw CamTransferProStoreError.trialEnded
    }
    guard let file = filesByID[itemID] else {
      throw NSError(
        domain: "WiredCameraImportService",
        code: 1,
        userInfo: [NSLocalizedDescriptionKey: "相机文件已不可用，请刷新后重试"]
      )
    }
    try await beginForegroundOperation(named: "download")
    defer { finishForegroundOperation(named: "download") }

    let filename = sanitizedFilename(file.originalFilename ?? file.name ?? "camera-file")
    let directory = FileManager.default.temporaryDirectory
      .appendingPathComponent("CamTransferWiredImport", isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)

    let destination = directory.appendingPathComponent(filename)
    try? FileManager.default.removeItem(at: destination)

    let startedAt = Date()
    return try await withCheckedThrowingContinuation { continuation in
      let options: [ICDownloadOption: Any] = [
        .downloadsDirectoryURL: directory,
        .saveAsFilename: filename,
        .overwrite: true,
      ]

      let progress = file.requestDownload(options: options) { [weak self] savedFilename, error in
        self?.activeDownloadProgressObservation = nil
        if let error {
          continuation.resume(throwing: error)
          return
        }

        let savedURL = WiredCameraDownloadResolutionPolicy.resolvedURL(
          savedFilename: savedFilename,
          requestedFilename: filename,
          directory: directory
        )

        guard FileManager.default.fileExists(atPath: savedURL.path) else {
          let directoryContents = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
          let contentsText = directoryContents.joined(separator: ", ")
          continuation.resume(
            throwing: NSError(
              domain: "WiredCameraImportService",
              code: 2,
              userInfo: [
                NSLocalizedDescriptionKey: "相机下载完成但本地文件不存在：\(savedURL.lastPathComponent)。目录内容：\(contentsText)"
              ]
            )
          )
          return
        }

        let elapsed = max(Date().timeIntervalSince(startedAt), 0.001)
        let size = Int64(file.fileSize)
        let megabytesPerSecond = Double(size) / elapsed / 1_000_000
        let message = "CamTransferWired download succeeded item=\(itemID) saved=\(savedURL.path) bytes=\(size) duration=\(String(format: "%.3f", elapsed))s rate=\(String(format: "%.2f", megabytesPerSecond))MBps"
        print(message)
        CameraVendorFileLogger.log(message)

        continuation.resume(
          returning: WiredCameraDownloadedFile(
            fileURL: savedURL,
            filename: savedURL.lastPathComponent,
            mediaType: WiredCameraImportPolicy.mediaType(filename: savedURL.lastPathComponent, uti: file.uti)
          )
        )
      }
      let reportProgress = downloadProgressHandler
      activeDownloadProgressObservation = progress?.observe(
        \.completedUnitCount,
        options: [.initial, .new]
      ) { [weak progress] _, _ in
        guard let progress else { return }
        let completedBytes = Int64(progress.completedUnitCount)
        let totalBytes = Int64(progress.totalUnitCount)
        DispatchQueue.main.async {
          reportProgress?(itemID, completedBytes, totalBytes)
        }
      }
    }
  }

  func requestPreview(for itemID: String) async throws -> UIImage {
    guard CamTransferProAccessController.shared.canModify(.wired) else {
      throw CamTransferProStoreError.trialEnded
    }
    guard let file = filesByID[itemID] else {
      throw NSError(
        domain: "WiredCameraImportService.Preview",
        code: 1,
        userInfo: [NSLocalizedDescriptionKey: "相机文件已不可用，请返回图库后重试"]
      )
    }

    try await beginForegroundOperation(named: "preview")
    defer { finishForegroundOperation(named: "preview") }

    let message = "CamTransferWired preview begin item=\(itemID) source=original maxPixel=\(WiredCameraPreviewPolicy.maximumPixelSize)"
    print(message)
    CameraVendorFileLogger.log(message)
    return try await withCheckedThrowingContinuation { continuation in
      requestImageByReadingFile(
        file,
        purpose: .highDefinitionPreview,
        maximumPixelSize: WiredCameraPreviewPolicy.maximumPixelSize
      ) { image, byteCount, error in
        DispatchQueue.main.async {
          if let error {
            let message = "CamTransferWired preview failed item=\(itemID) error=\(error)"
            print(message)
            CameraVendorFileLogger.log(message)
            continuation.resume(throwing: error)
          } else if let image {
            let message = "CamTransferWired preview succeeded item=\(itemID) bytes=\(byteCount) size=\(Int(image.size.width))x\(Int(image.size.height))"
            print(message)
            CameraVendorFileLogger.log(message)
            continuation.resume(returning: image)
          } else {
            let error = NSError(
              domain: "WiredCameraImportService.Preview",
              code: 2,
              userInfo: [NSLocalizedDescriptionKey: "相机没有返回可解码的高清预览"]
            )
            let message = "CamTransferWired preview empty item=\(itemID)"
            print(message)
            CameraVendorFileLogger.log(message)
            continuation.resume(throwing: error)
          }
        }
      }
    }
  }

  func deleteFiles(
    for itemIDs: [String],
    completion: @escaping (Result<WiredCameraDeleteResult, Error>) -> Void
  ) {
    guard CamTransferProAccessController.shared.canModify(.wired) else {
      completion(.failure(CamTransferProStoreError.trialEnded))
      return
    }
    guard let camera = activeCamera, camera.hasOpenSession else {
      completion(.failure(deleteError(code: 10, message: "相机会话未打开，请重新连接后再试")))
      return
    }
    var seenItemIDs = Set<String>()
    let requestedItemIDs = itemIDs.filter { seenItemIDs.insert($0).inserted }
    guard !requestedItemIDs.isEmpty else {
      completion(.failure(deleteError(code: 11, message: "请先选择要从相机删除的文件")))
      return
    }
    guard !isDeleteRequestInFlight else {
      completion(.failure(deleteError(code: 12, message: "相机正在执行删除，请稍后再试")))
      return
    }
    var files: [ICCameraFile] = []
    for itemID in requestedItemIDs {
      guard let file = filesByID[itemID] else {
        completion(.failure(deleteError(code: 13, message: "相机文件已不可用，请刷新后重试：\(itemID)")))
        return
      }
      files.append(file)
    }

    let capability = ICDeviceCapability.cameraDeviceCanDeleteOneFile.rawValue
    let advertisesSingleDelete = camera.capabilities.contains(capability)
    let requestedIDsByObject = Dictionary(
      uniqueKeysWithValues: zip(files, requestedItemIDs).map { (ObjectIdentifier($0.0), $0.1) }
    )
    var requestedIDsByHandle: [UInt32: String] = [:]
    for (file, itemID) in zip(files, requestedItemIDs) where file.ptpObjectHandle != 0 {
      requestedIDsByHandle[file.ptpObjectHandle] = itemID
    }
    func requestedID(for item: ICCameraItem) -> String? {
      requestedIDsByObject[ObjectIdentifier(item)] ?? requestedIDsByHandle[item.ptpObjectHandle]
    }
    isDeleteRequestInFlight = true
    Task { [weak self, weak camera] in
      guard let self else { return }
      guard let camera else {
        self.isDeleteRequestInFlight = false
        completion(.failure(self.deleteError(code: 14, message: "相机已断开，删除结果无法确认")))
        return
      }
      do {
        try await self.beginForegroundOperation(named: "delete")
      } catch {
        self.isDeleteRequestInFlight = false
        completion(.failure(error))
        return
      }

      let discardedThumbnailCount = self.queuedThumbnailItemIDs.count
      self.logDelete(
        "begin device=\(camera.name ?? camera.productKind ?? "unknown") " +
          "transport=\(camera.transportType ?? "unknown") " +
          "advertisesSingleDelete=\(advertisesSingleDelete) " +
          "capabilities=\(camera.capabilities.sorted()) " +
          "items=\(requestedItemIDs.count) ids=\(requestedItemIDs.joined(separator: ",")) " +
          "thumbnailActive=\(self.activeThumbnailRequestItemID ?? "none") thumbnailDiscarded=\(discardedThumbnailCount)"
      )

      _ = camera.requestDeleteFiles(
        files,
        deleteFailed: { [weak self] failures in
          let details = failures.map { key, item in
            "error=\(key.rawValue) filename=\(item.name ?? "unknown") handle=0x\(String(format: "%08X", item.ptpObjectHandle))"
          }.sorted().joined(separator: ";")
          self?.logDelete("deleteFailed requested=\(requestedItemIDs.count) details=\(details)")
        },
        completion: { [weak self, weak camera] result, error in
          DispatchQueue.main.async {
            guard let self else { return }
            let successfulItemIDs = Set((result[.successful] ?? []).compactMap(requestedID(for:)))
            let failedItemIDs = Set((result[.failed] ?? []).compactMap(requestedID(for:)))
            let deleteResult = WiredCameraDeleteResult.classify(
              requestedItemIDs: requestedItemIDs,
              successfulItemIDs: successfulItemIDs,
              failedItemIDs: failedItemIDs,
              error: error
            )
            self.isDeleteRequestInFlight = false
            self.finishForegroundOperation(named: "delete")
            if let error {
              let nsError = error as NSError
              self.logDelete(
                "completion error requested=\(requestedItemIDs.count) successCount=\(deleteResult.successfulItemIDs.count) " +
                  "failedCount=\(deleteResult.failedItemIDs.count) unknownCount=\(deleteResult.unknownItemIDs.count) " +
                  "domain=\(nsError.domain) code=\(nsError.code) description=\(nsError.localizedDescription)"
              )
            } else {
              self.logDelete(
                "completion requested=\(requestedItemIDs.count) successCount=\(deleteResult.successfulItemIDs.count) " +
                  "failedCount=\(deleteResult.failedItemIDs.count) unknownCount=\(deleteResult.unknownItemIDs.count)"
              )
            }
            if let camera {
              self.replaceFilesAndPublish(from: camera, source: "delete-completion", force: true)
            }
            completion(.success(deleteResult))
          }
        }
      )
    }
  }

  private func requestContentsAuthorizationIfNeeded(completion: @escaping (Bool) -> Void) {
    guard #available(iOS 14.0, *) else {
      completion(true)
      return
    }

    switch browser.contentsAuthorizationStatus {
    case .authorized:
      completion(true)
    case .notDetermined:
      browser.requestContentsAuthorization { status in
        DispatchQueue.main.async {
          completion(status == .authorized)
        }
      }
    default:
      completion(false)
    }
  }

  private func publishDevices() {
    let cameras = browser.devices?.compactMap { $0 as? ICCameraDevice } ?? []
    camerasByID = Dictionary(uniqueKeysWithValues: cameras.map { (deviceID(for: $0), $0) })
    delegate?.wiredCameraImportServiceDidUpdateDevices(self, devices: cameras.map(summary(for:)))
  }

  private func replaceFilesAndPublish(from camera: ICCameraDevice, source: String, force: Bool = false) {
    let files = camera.mediaFiles?.compactMap { $0 as? ICCameraFile } ?? []
    filesByID = Dictionary(uniqueKeysWithValues: files.map { (itemID(for: $0), $0) })
    scheduleCatalogPublication(source: source, force: force)
  }

  private func mergeFilesAndPublish(from camera: ICCameraDevice, source: String, force: Bool = false) {
    let files = camera.mediaFiles?.compactMap { $0 as? ICCameraFile } ?? []
    let snapshot = Dictionary(uniqueKeysWithValues: files.map { (itemID(for: $0), $0) })
    filesByID = WiredCameraCatalogMergePolicy.merged(existing: filesByID, snapshot: snapshot)
    scheduleCatalogPublication(source: source, force: force)
  }

  private func addFilesAndPublish(_ items: [ICCameraItem], source: String) {
    for file in items.compactMap({ $0 as? ICCameraFile }) {
      filesByID[itemID(for: file)] = file
    }
    if receivedCompleteCatalogSignal || (activeCamera?.contentCatalogPercentCompleted ?? 0) >= 100 {
      receivedCompleteCatalogSignal = true
      isCompleteCatalog = false
      scheduleCatalogFinalization()
    }
    scheduleCatalogPublication(source: source)
  }

  private func scheduleCatalogFinalization() {
    pendingCatalogFinalization?.cancel()
    let workItem = DispatchWorkItem { [weak self] in
      guard let self, let camera = self.activeCamera else { return }
      self.pendingCatalogFinalization = nil
      self.isCompleteCatalog = true
      self.mergeFilesAndPublish(from: camera, source: "settled-complete", force: true)
      self.startNextThumbnailRequestIfNeeded()
    }
    pendingCatalogFinalization = workItem
    DispatchQueue.main.asyncAfter(
      deadline: .now() + WiredCameraCatalogCompletionPolicy.quietInterval,
      execute: workItem
    )
  }

  private func scheduleCatalogFinalizationIfSystemCatalogIsComplete(_ camera: ICCameraDevice) {
    guard camera.contentCatalogPercentCompleted >= 100 else { return }
    receivedCompleteCatalogSignal = true
    isCompleteCatalog = false
    scheduleCatalogFinalization()
  }

  private func scheduleCatalogPublication(source: String, force: Bool = false) {
    let now = Date()
    let delay = force ? 0 : WiredCameraCatalogPublicationPolicy.delay(
      now: now,
      lastPublishedAt: lastCatalogPublishedAt
    )
    if delay <= 0 {
      pendingCatalogPublication?.cancel()
      pendingCatalogPublication = nil
      publishCatalogSnapshot(source: source)
      return
    }
    guard pendingCatalogPublication == nil else { return }
    let workItem = DispatchWorkItem { [weak self] in
      guard let self else { return }
      self.pendingCatalogPublication = nil
      self.publishCatalogSnapshot(source: "coalesced-\(source)")
    }
    pendingCatalogPublication = workItem
    DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: workItem)
  }

  private func publishCatalogSnapshot(source: String) {
    if filesByID.isEmpty && !isCompleteCatalog {
      return
    }
    resolvedThumbnailItemIDs.formIntersection(Set(filesByID.keys))
    failedThumbnailItemIDs.formIntersection(Set(filesByID.keys))
    let items = WiredCameraImportSortPolicy.newestFirst(filesByID.values.map(item(for:)))
    lastCatalogPublishedAt = Date()
    let elapsed = catalogStartedAt.map { Date().timeIntervalSince($0) } ?? 0
    let newest = items.first?.createdAt.map { String(format: "%.0f", $0.timeIntervalSince1970) } ?? "none"
    let oldest = items.last?.createdAt.map { String(format: "%.0f", $0.timeIntervalSince1970) } ?? "none"
    let message = "CamTransferWired catalog publish source=\(source) count=\(items.count) complete=\(isCompleteCatalog) progress=\(activeCamera?.contentCatalogPercentCompleted ?? 0) newest=\(newest) oldest=\(oldest) elapsed=\(String(format: "%.3f", elapsed))s"
    print(message)
    CameraVendorFileLogger.log(message)
    delegate?.wiredCameraImportService(
      self,
      didUpdateItems: items,
      isCompleteCatalog: isCompleteCatalog
    )
  }

  private func summary(for camera: ICCameraDevice) -> WiredCameraImportDevice {
    WiredCameraImportDevice(
      id: deviceID(for: camera),
      name: camera.name ?? camera.productKind ?? "有线相机",
      transportName: camera.transportType ?? "USB"
    )
  }

  private func item(for file: ICCameraFile) -> WiredCameraImportItem {
    let filename = file.originalFilename ?? file.name ?? "camera-file"
    let thumbnail = file.thumbnail.map { UIImage(cgImage: $0) }
    return WiredCameraImportItem(
      id: itemID(for: file),
      ptpObjectHandle: file.ptpObjectHandle,
      name: filename,
      uti: file.uti,
      fileSize: Int64(file.fileSize),
      createdAt: file.creationDate ?? file.exifCreationDate ?? file.fileCreationDate,
      thumbnail: thumbnail,
      isImportable: WiredCameraImportPolicy.isSupportedMedia(filename: filename, uti: file.uti)
    )
  }

  private func deviceID(for camera: ICCameraDevice) -> String {
    camera.uuidString ?? "\(camera.usbVendorID)-\(camera.usbProductID)-\(camera.usbLocationID)"
  }

  private func itemID(for file: ICCameraFile) -> String {
    let filename = file.originalFilename ?? file.name ?? "camera-file"
    return WiredCameraImportItemIdentity.make(
      ptpObjectHandle: file.ptpObjectHandle,
      filename: filename,
      fileSize: file.fileSize,
      createdAt: file.creationDate ?? file.exifCreationDate ?? file.fileCreationDate
    )
  }

  private func sanitizedFilename(_ filename: String) -> String {
    let fallback = filename.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !fallback.isEmpty else { return "camera-file" }
    let invalid = CharacterSet(charactersIn: "/:")
    return fallback.components(separatedBy: invalid).joined(separator: "-")
  }

  private func startNextThumbnailRequestIfNeeded() {
    guard WiredCameraThumbnailQueuePolicy.shouldStartRequest(
      isDeleteInFlight: isDeleteRequestInFlight,
      isForegroundOperationInFlight: isForegroundOperationInFlight,
      isCatalogComplete: isCompleteCatalog,
      hasActiveThumbnailRequest: activeThumbnailRequestItemID != nil
    ) else { return }

    while !queuedThumbnailItemIDs.isEmpty {
      let itemID = queuedThumbnailItemIDs.removeFirst()
      queuedThumbnailItemIDSet.remove(itemID)
      guard let file = filesByID[itemID],
            file.thumbnail == nil,
            WiredCameraThumbnailQueuePolicy.shouldEnqueue(
              itemID: itemID,
              resolvedItemIDs: resolvedThumbnailItemIDs,
              failedItemIDs: failedThumbnailItemIDs,
              activeItemID: nil,
              queuedItemIDs: []
            ) else { continue }
      activeThumbnailRequestItemID = itemID
      file.requestThumbnailData(options: [
        .imageSourceThumbnailMaxPixelSize: WiredCameraPreviewPolicy.gridMaximumPixelSize,
      ]) { [weak self] data, error in
        DispatchQueue.main.async {
          guard let self else { return }
          if let data, let image = self.decodeImage(data, maximumPixelSize: WiredCameraPreviewPolicy.gridMaximumPixelSize) {
            self.finishThumbnailRequest(itemID: itemID, image: image, source: "camera-thumbnail", byteCount: data.count)
            return
          }
          let nsError = error as NSError?
          guard nsError?.code == WiredCameraImageReadPolicy.thumbnailNotAvailableErrorCode || error == nil else {
            self.finishThumbnailRequest(itemID: itemID, error: error)
            return
          }
          guard CamTransferProAccessController.shared.canModify(.wired) else {
            self.finishThumbnailRequest(itemID: itemID, error: CamTransferProStoreError.trialEnded)
            return
          }
          let message = "CamTransferWired thumbnail unavailable item=\(itemID) fallback=original-read"
          print(message)
          CameraVendorFileLogger.log(message)
          self.requestImageByReadingFile(
            file,
            purpose: .gridThumbnail,
            maximumPixelSize: WiredCameraPreviewPolicy.gridMaximumPixelSize
          ) { [weak self] image, byteCount, fallbackError in
            DispatchQueue.main.async {
              self?.finishThumbnailRequest(
                itemID: itemID,
                image: image,
                source: "original-read",
                byteCount: byteCount,
                error: fallbackError
              )
            }
          }
        }
      }
      return
    }
  }

  private func finishThumbnailRequest(
    itemID: String,
    image: UIImage? = nil,
    source: String = "camera-thumbnail",
    byteCount: Int = 0,
    error: Error? = nil
  ) {
    completeActiveThumbnailRequest()
    if let image {
      resolvedThumbnailItemIDs.insert(itemID)
      let message = "CamTransferWired thumbnail succeeded item=\(itemID) source=\(source) bytes=\(byteCount)"
      print(message)
      CameraVendorFileLogger.log(message)
      delegate?.wiredCameraImportService(self, didUpdateThumbnailFor: itemID, thumbnail: image)
    } else {
      failedThumbnailItemIDs.insert(itemID)
      let message = "CamTransferWired thumbnail failed item=\(itemID) source=\(source) error=\(String(describing: error))"
      print(message)
      CameraVendorFileLogger.log(message)
    }
    startNextThumbnailRequestIfNeeded()
  }

  private func requestImageByReadingFile(
    _ file: ICCameraFile,
    purpose: WiredCameraImageReadPurpose,
    maximumPixelSize: Int,
    completion: @escaping (UIImage?, Int, Error?) -> Void
  ) {
    let filename = file.originalFilename ?? file.name ?? "camera-file"
    let mediaType = WiredCameraImportPolicy.mediaType(filename: filename, uti: file.uti)
    let lengths = WiredCameraImageReadPolicy.cumulativeReadLengths(
      fileSize: Int64(file.fileSize),
      mediaType: mediaType,
      purpose: purpose
    )
    guard !lengths.isEmpty else {
      completion(nil, 0, NSError(
        domain: "WiredCameraImportService.ImageRead",
        code: 1,
        userInfo: [NSLocalizedDescriptionKey: "该媒体不支持原文件预览回退"]
      ))
      return
    }

    func readNext(index: Int, accumulated: Data) {
      guard lengths.indices.contains(index) else {
        completion(nil, accumulated.count, NSError(
          domain: "WiredCameraImportService.ImageRead",
          code: 2,
          userInfo: [NSLocalizedDescriptionKey: "相机文件数据无法解码为图片"]
        ))
        return
      }
      let targetLength = lengths[index]
      let offset = Int64(accumulated.count)
      let requestedLength = targetLength - offset
      guard requestedLength > 0 else {
        readNext(index: index + 1, accumulated: accumulated)
        return
      }
      file.requestReadData(atOffset: off_t(offset), length: off_t(requestedLength)) { [weak self] data, error in
        guard let self else { return }
        if let error {
          completion(nil, accumulated.count, error)
          return
        }
        guard let data, !data.isEmpty else {
          completion(nil, accumulated.count, NSError(
            domain: "WiredCameraImportService.ImageRead",
            code: 3,
            userInfo: [NSLocalizedDescriptionKey: "相机没有返回文件数据"]
          ))
          return
        }
        var combined = accumulated
        combined.append(data)
        let isComplete = Int64(combined.count) >= Int64(file.fileSize)
        if let image = self.decodeImage(
          combined,
          maximumPixelSize: maximumPixelSize,
          isFinal: isComplete || index == lengths.count - 1
        ) {
          completion(image, combined.count, nil)
        } else {
          readNext(index: index + 1, accumulated: combined)
        }
      }
    }

    readNext(index: 0, accumulated: Data())
  }

  private func decodeImage(
    _ data: Data,
    maximumPixelSize: Int,
    isFinal: Bool = true
  ) -> UIImage? {
    let source = CGImageSourceCreateIncremental(nil)
    CGImageSourceUpdateData(source, data as CFData, isFinal)
    let options: [CFString: Any] = [
      kCGImageSourceCreateThumbnailFromImageAlways: true,
      kCGImageSourceCreateThumbnailWithTransform: true,
      kCGImageSourceThumbnailMaxPixelSize: maximumPixelSize,
      kCGImageSourceShouldCacheImmediately: true,
    ]
    guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
      return nil
    }
    return UIImage(cgImage: image)
  }

  private func beginForegroundOperation(named name: String) async throws {
    guard !isForegroundOperationInFlight else {
      throw NSError(
        domain: "WiredCameraImportService.Transfer",
        code: 1,
        userInfo: [NSLocalizedDescriptionKey: "相机正在处理另一项操作，请稍后再试"]
      )
    }
    isForegroundOperationInFlight = true
    let discardedThumbnailCount = queuedThumbnailItemIDs.count
    queuedThumbnailItemIDs.removeAll()
    queuedThumbnailItemIDSet.removeAll()
    let message = "CamTransferWired transfer begin operation=\(name) thumbnailActive=\(activeThumbnailRequestItemID ?? "none") thumbnailDiscarded=\(discardedThumbnailCount)"
    print(message)
    CameraVendorFileLogger.log(message)

    while activeThumbnailRequestItemID != nil {
      await withCheckedContinuation { continuation in
        thumbnailIdleWaiters.append(continuation)
      }
    }
  }

  private func finishForegroundOperation(named name: String) {
    guard isForegroundOperationInFlight else { return }
    isForegroundOperationInFlight = false
    let message = "CamTransferWired transfer finish operation=\(name)"
    print(message)
    CameraVendorFileLogger.log(message)
    startNextThumbnailRequestIfNeeded()
  }

  private func completeActiveThumbnailRequest() {
    activeThumbnailRequestItemID = nil
    resumeThumbnailIdleWaiters()
  }

  private func resumeThumbnailIdleWaiters() {
    let waiters = thumbnailIdleWaiters
    thumbnailIdleWaiters.removeAll()
    waiters.forEach { $0.resume() }
  }

  private func deleteError(code: Int, message: String) -> NSError {
    NSError(
      domain: "WiredCameraImportService.Delete",
      code: code,
      userInfo: [NSLocalizedDescriptionKey: message]
    )
  }

  private func logDelete(_ detail: String) {
    let message = "CamTransferWired delete \(detail)"
    print(message)
    CameraVendorFileLogger.log(message)
  }
}

extension WiredCameraImportService: ICDeviceBrowserDelegate {
  func deviceBrowser(_ browser: ICDeviceBrowser, didAdd device: ICDevice, moreComing: Bool) {
    guard device is ICCameraDevice else { return }
    publishDevices()
  }

  func deviceBrowser(_ browser: ICDeviceBrowser, didRemove device: ICDevice, moreGoing: Bool) {
    if let camera = device as? ICCameraDevice, deviceID(for: camera) == activeCamera.map(deviceID(for:)) {
      pendingCatalogFinalization?.cancel()
      pendingCatalogFinalization = nil
      activeCamera = nil
      filesByID.removeAll()
      delegate?.wiredCameraImportService(self, didUpdateItems: [], isCompleteCatalog: false)
    }
    publishDevices()
  }
}

extension WiredCameraImportService: ICCameraDeviceDelegate {
  func device(_ device: ICDevice, didCloseSessionWithError error: Error?) {}

  func device(_ device: ICDevice, didOpenSessionWithError error: Error?) {
    guard let camera = device as? ICCameraDevice, error == nil else { return }
    mergeFilesAndPublish(from: camera, source: "delegate-session-open")
    scheduleCatalogFinalizationIfSystemCatalogIsComplete(camera)
  }

  func didRemove(_ device: ICDevice) {
    if let camera = device as? ICCameraDevice, deviceID(for: camera) == activeCamera.map(deviceID(for:)) {
      pendingCatalogFinalization?.cancel()
      pendingCatalogFinalization = nil
      activeCamera = nil
      filesByID.removeAll()
      delegate?.wiredCameraImportService(self, didUpdateItems: [], isCompleteCatalog: false)
    }
  }

  func deviceDidBecomeReady(withCompleteContentCatalog device: ICCameraDevice) {
    receivedCompleteCatalogSignal = true
    isCompleteCatalog = false
    mergeFilesAndPublish(from: device, source: "complete-signal", force: true)
    scheduleCatalogFinalization()
  }

  func cameraDevice(_ camera: ICCameraDevice, didAdd items: [ICCameraItem]) {
    addFilesAndPublish(items, source: "did-add")
  }

  func cameraDevice(_ camera: ICCameraDevice, didRemove items: [ICCameraItem]) {
    let details = items.map {
      "\($0.name ?? "unknown")@0x\(String(format: "%08X", $0.ptpObjectHandle))"
    }.joined(separator: ",")
    logDelete("didRemove count=\(items.count) items=\(details)")
    for file in items.compactMap({ $0 as? ICCameraFile }) {
      filesByID.removeValue(forKey: itemID(for: file))
    }
    scheduleCatalogPublication(source: "did-remove", force: true)
  }

  func cameraDevice(_ camera: ICCameraDevice, didRenameItems items: [ICCameraItem]) {
    replaceFilesAndPublish(from: camera, source: "did-rename", force: true)
  }

  func cameraDevice(_ camera: ICCameraDevice, didCompleteDeleteFilesWithError error: Error?) {
    if let error {
      let nsError = error as NSError
      logDelete(
        "delegate completion failed domain=\(nsError.domain) code=\(nsError.code) description=\(nsError.localizedDescription)"
      )
    } else {
      logDelete("delegate completion succeeded")
    }
  }

  func cameraDevice(
    _ camera: ICCameraDevice,
    didReceiveMetadata metadata: [AnyHashable: Any]?,
    for item: ICCameraItem,
    error: Error?
  ) {}

  func cameraDeviceDidChangeCapability(_ camera: ICCameraDevice) {
    let capability = ICDeviceCapability.cameraDeviceCanDeleteOneFile.rawValue
    logDelete(
      "capabilityChanged advertisesSingleDelete=\(camera.capabilities.contains(capability)) capabilities=\(camera.capabilities.sorted())"
    )
  }

  func cameraDevice(_ camera: ICCameraDevice, didReceivePTPEvent eventData: Data) {}

  func cameraDeviceDidRemoveAccessRestriction(_ device: ICDevice) {}

  func cameraDeviceDidEnableAccessRestriction(_ device: ICDevice) {}

  func cameraDevice(_ cameraDevice: ICCameraDevice, shouldGetThumbnailOf item: ICCameraItem) -> Bool {
    !isForegroundOperationInFlight
  }

  func cameraDevice(
    _ camera: ICCameraDevice,
    didReceiveThumbnail thumbnail: CGImage?,
    for item: ICCameraItem,
    error: Error?
  ) {
    if let error {
      let message = "CamTransferWired delegate thumbnail failed item=\(item.name ?? "unknown") error=\(error)"
      print(message)
      CameraVendorFileLogger.log(message)
      return
    }
    guard let file = item as? ICCameraFile, let thumbnail else { return }
    delegate?.wiredCameraImportService(
      self,
      didUpdateThumbnailFor: itemID(for: file),
      thumbnail: UIImage(cgImage: thumbnail)
    )
  }
}
