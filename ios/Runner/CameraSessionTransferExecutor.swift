import Foundation
import UIKit

struct GalleryCapabilities: Equatable, Sendable {
  var folderNames: [String]?
  var ratingMask: UInt16?
  var subjectMask: UInt32?
  var formatMask: UInt16?
  var propertyDataTypes: [UInt16: UInt16] = [:]
  var writableProperties: Set<UInt16> = []
  var slotStatus: UInt8?
  var hasExternalSearchMode = false

  static let empty = Self()

  var folders: [String] {
    guard writableProperties.contains(0xD602) else { return [] }
    return Set((folderNames ?? []).compactMap { name -> String? in
      let suffix = String(name.suffix(5))
      return CameraVendorFolderPattern(suffixes: [suffix]) == nil ? nil : suffix
    }).sorted()
  }

  var ratings: Set<Int> {
    guard writableProperties.contains(0xD603), let ratingMask else { return [] }
    return Set((0...5).filter { ratingMask & (1 << $0) != 0 })
  }

  var subjects: Set<Int> {
    guard writableProperties.contains(0xD605), let subjectMask else { return [] }
    return Set((0...6).map { 1 << $0 }.filter { subjectMask & UInt32($0) != 0 })
  }

  var hasAdvancedFilters: Bool { !folders.isEmpty || !ratings.isEmpty || !subjects.isEmpty }

  /// A descriptor without a format mask is treated as unknown, so it must not
  /// hide a format before the camera has finished capability negotiation.
  func supports(format: CameraMediaFormat) -> Bool {
    guard let formatMask else { return true }
    let mask: UInt16
    switch format {
    case .jpg: mask = CameraVendorSearchModeAllPayload.jpegObjectFormatMask
    case .heif: mask = CameraVendorSearchModeAllPayload.heifObjectFormatMask
    case .raw: mask = CameraVendorSearchModeAllPayload.rawObjectFormatMask
    case .mov: mask = CameraVendorSearchModeAllPayload.movObjectFormatMask
    case .mp4: mask = CameraVendorSearchModeAllPayload.mp4ObjectFormatMask
    case .video:
      return supports(format: .mov) || supports(format: .mp4)
    }
    return formatMask & mask != 0
  }

  func permits(_ selection: GalleryCameraConditions, formats: CameraMediaFormatSelection) -> Bool {
    (try? CameraVendorGalleryFilterEncoder.conditions(
      for: selection, formats: formats, capabilities: self
    )) != nil
  }

  var currentSlot: Int? {
    switch slotStatus {
    case 1, 3, 5: return 1
    case 2, 4, 6: return 2
    default: return nil
    }
  }

  /// Physical slot transitions are independent of whether the camera currently
  /// reports an externally-owned SearchMode. The latter only controls whether
  /// a slot is safe to switch without first explaining the preserved camera
  /// scope. UI and Runtime use this list to keep the second slot discoverable.
  var physicalTargetSlots: [Int] { [1, 2].filter { writeValue(for: $0) != nil } }

  /// Kept for callers that need the old "safe without external scope" signal.
  /// A non-empty value here means the camera-side scope is already known to be
  /// ours or default. It is not the list shown to the user.
  var targetSlots: [Int] { hasExternalSearchMode ? [] : physicalTargetSlots }

  func writeValue(for target: Int) -> UInt8? {
    CameraVendorSlotPolicy.targetStatus(current: slotStatus, slot: target)
  }
}

@MainActor
protocol CameraSessionRuntimeTransport: AnyObject {
  var galleryCapabilities: GalleryCapabilities { get }
  func loadGalleryCapabilities() async throws -> GalleryCapabilities
  func mutateGallery(_ mutation: GalleryCameraMutation) async throws -> CameraVendorCatalogSnapshot
  func beginDownloadLease()
  func endDownloadLease()
  func fetchThumbnailWithInfo(for handle: Int) async throws -> CameraVendorGalleryThumbnail
  func fetchPreviewImage(for handle: Int) async throws -> Data
  func fetchInitialCameraCatalog() async throws -> CameraVendorCatalogSnapshot
  func fetchInitialCameraCatalog(
    query: CameraVendorCatalogQuery?
  ) async throws -> CameraVendorCatalogSnapshot
  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot
  func fetchCameraCatalog(query: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot
  func fetchObjectInfo(for handle: Int) async throws -> CameraVendorCameraObjectInfo
  /// Publishes a PTP-backed catalog evidence record after a validated base
  /// catalog response or GalleryReady.
  func markGalleryEnumerationVerified(snapshotID: UUID, itemCount: Int) async
  func beginVisibleThumbnailBatch(handles: [Int])
  func finishVisibleThumbnailBatch(handles: [Int])
  func startTransfer(handle: UInt32, mode: CameraVendorTransferDownloadMode)
  func startTransfer(
    handle: UInt32,
    mode: CameraVendorTransferDownloadMode,
    captureHandoff: CameraCaptureDownloadHandoff?
  )
  func cancelActiveTransfer(reason: String)
  /// Stops callbacks and local commit work for an obsolete wrapper without
  /// sending any command to the shared physical PTP service.
  func retireForSessionSupersession()
  func terminateCameraCommunication(reason: String)
}

@MainActor
protocol CameraCaptureRuntimeControlling: AnyObject {
  func capture(mode: CameraCaptureMode) async throws -> CameraCaptureCompletion
}

/// Bridges an existing transport primitive into the single production
/// operation executor. The closure contains only the wire operation. Session
/// capability admission and resource serialization stay in
/// CameraSessionOperationExecutor.
final class CameraRuntimeClosureOperation<Output: Sendable>: CameraOperationEngine, @unchecked Sendable {
  let kind: CameraOperationKind
  let resources: Set<CameraOperationResource>
  private let handler: (CameraOperationLease) async throws -> Output

  init(
    kind: CameraOperationKind,
    resources: Set<CameraOperationResource>,
    handler: @escaping (CameraOperationLease) async throws -> Output
  ) {
    self.kind = kind
    self.resources = resources
    self.handler = handler
  }

  func execute(lease: CameraOperationLease) async throws -> Output {
    try await handler(lease)
  }
}

extension CameraSessionRuntimeTransport {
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

  func fetchPreviewImageWithInfo(for handle: Int) async throws -> CameraVendorGalleryPreview {
    CameraVendorGalleryPreview(data: try await fetchPreviewImage(for: handle), item: nil)
  }

  func fetchInitialCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    throw NSError(
      domain: "CameraSessionRuntimeTransport",
      code: NSURLErrorUnsupportedURL,
      userInfo: [NSLocalizedDescriptionKey: "当前传输层不支持读取相机初始目录"]
    )
  }

  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    throw NSError(
      domain: "CameraSessionRuntimeTransport",
      code: NSURLErrorUnsupportedURL,
      userInfo: [NSLocalizedDescriptionKey: "当前传输层不支持读取普通全量目录"]
    )
  }

  func fetchCameraCatalog(query _: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot {
    throw NSError(
      domain: "CameraSessionRuntimeTransport",
      code: NSURLErrorUnsupportedURL,
      userInfo: [NSLocalizedDescriptionKey: "当前传输层不支持相机端目录筛选"]
    )
  }

  func fetchObjectInfo(for handle: Int) async throws -> CameraVendorCameraObjectInfo {
    throw NSError(
      domain: "CameraSessionRuntimeTransport",
      code: NSURLErrorUnsupportedURL,
      userInfo: [NSLocalizedDescriptionKey: "当前传输层不支持读取对象信息 handle=\(handle)"]
    )
  }

  func markGalleryEnumerationVerified(snapshotID _: UUID, itemCount _: Int) async {}

  func startTransfer(
    handle: UInt32,
    mode: CameraVendorTransferDownloadMode,
    captureHandoff _: CameraCaptureDownloadHandoff?
  ) {
    startTransfer(handle: handle, mode: mode)
  }
}

@MainActor
final class CameraSessionRuntimeDeferredTransport: CameraSessionRuntimeTransport, CameraCaptureRuntimeControlling {
  private var transport: CameraSessionRuntimeTransport?
  private var unboundTerminationHandler: ((String) -> Void)?
  private var binding: CameraSessionRuntimeBinding?

  var galleryCapabilities: GalleryCapabilities { transport?.galleryCapabilities ?? .empty }

  func loadGalleryCapabilities() async throws -> GalleryCapabilities {
    guard let transport else { throw CancellationError() }
    return try await transport.loadGalleryCapabilities()
  }

  func mutateGallery(_ mutation: GalleryCameraMutation) async throws -> CameraVendorCatalogSnapshot {
    guard let transport else { throw CancellationError() }
    return try await transport.mutateGallery(mutation)
  }

  func attach(_ transport: CameraSessionRuntimeTransport) {
    attach(transport, binding: nil)
  }

  func attach(
    _ transport: CameraSessionRuntimeTransport,
    binding: CameraSessionRuntimeBinding?
  ) {
    if self.binding != binding, self.transport != nil {
      // The bridge intentionally reuses one physical gallery/PTP service while
      // a new runtime generation wraps it. Retiring the old wrapper must stop
      // only its local Task/callbacks; an interrupt command closes the shared
      // socket and would immediately break the newly activated session.
      self.transport?.retireForSessionSupersession()
    }
    self.transport = transport
    self.binding = binding
  }

  func attachUnboundTerminationHandler(_ handler: @escaping (String) -> Void) {
    unboundTerminationHandler = handler
  }

  func startTransfer(handle: UInt32, mode: CameraVendorTransferDownloadMode) {
    transport?.startTransfer(handle: handle, mode: mode)
  }

  func startTransfer(
    handle: UInt32,
    mode: CameraVendorTransferDownloadMode,
    captureHandoff: CameraCaptureDownloadHandoff?
  ) {
    transport?.startTransfer(handle: handle, mode: mode, captureHandoff: captureHandoff)
  }

  func beginDownloadLease() {
    transport?.beginDownloadLease()
  }

  func endDownloadLease() {
    transport?.endDownloadLease()
  }

  func fetchThumbnailWithInfo(for handle: Int) async throws -> CameraVendorGalleryThumbnail {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchThumbnailWithInfo(for: handle)
  }

  func fetchPreviewImage(for handle: Int) async throws -> Data {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchPreviewImage(for: handle)
  }

  func fetchInitialCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchInitialCameraCatalog()
  }

  func fetchInitialCameraCatalog(
    query: CameraVendorCatalogQuery?
  ) async throws -> CameraVendorCatalogSnapshot {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchInitialCameraCatalog(query: query)
  }

  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchExpandedCameraCatalog()
  }

  func fetchCameraCatalog(query: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchCameraCatalog(query: query)
  }

  func fetchObjectInfo(for handle: Int) async throws -> CameraVendorCameraObjectInfo {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchObjectInfo(for: handle)
  }

  func markGalleryEnumerationVerified(snapshotID: UUID, itemCount: Int) async {
    await transport?.markGalleryEnumerationVerified(
      snapshotID: snapshotID, itemCount: itemCount)
  }

  func fetchPreviewImageWithInfo(for handle: Int) async throws -> CameraVendorGalleryPreview {
    guard let transport else { throw CancellationError() }
    return try await transport.fetchPreviewImageWithInfo(for: handle)
  }

  func beginVisibleThumbnailBatch(handles: [Int]) {
    transport?.beginVisibleThumbnailBatch(handles: handles)
  }

  func finishVisibleThumbnailBatch(handles: [Int]) {
    transport?.finishVisibleThumbnailBatch(handles: handles)
  }

  func cancelActiveTransfer(reason: String) {
    transport?.cancelActiveTransfer(reason: reason)
  }

  func retireForSessionSupersession() {
    transport?.retireForSessionSupersession()
  }

  func terminateCameraCommunication(reason: String) {
    if let transport {
      transport.terminateCameraCommunication(reason: reason)
    } else {
      unboundTerminationHandler?(reason)
    }
  }

  func capture(mode: CameraCaptureMode) async throws -> CameraCaptureCompletion {
    guard let transport = transport as? CameraCaptureRuntimeControlling else {
      throw FujifilmCaptureChannelAdapterError.unavailable
    }
    return try await transport.capture(mode: mode)
  }

}

@MainActor
final class CameraSessionGenerationFence {
  private(set) var isActive = true

  func invalidate() {
    isActive = false
  }

  func checkActive() throws {
    try Task.checkCancellation()
    guard isActive else { throw CancellationError() }
  }
}

@MainActor
final class CameraSessionGalleryCatalogRuntimeSource: CameraGalleryCatalogRuntimeSource {
  private let transport: CameraSessionRuntimeTransport
  private let generationFence: CameraSessionGenerationFence

  init(transport: CameraSessionRuntimeTransport) {
    self.transport = transport
    generationFence = CameraSessionGenerationFence()
  }

  init(
    transport: CameraSessionRuntimeTransport,
    generationFence: CameraSessionGenerationFence
  ) {
    self.transport = transport
    self.generationFence = generationFence
  }

  func loadExpandedCatalog() async throws -> CameraGalleryCatalogSnapshot {
    try generationFence.checkActive()
    do {
      let snapshot = try await transport.fetchExpandedCameraCatalog()
      try generationFence.checkActive()
      return CameraGalleryCatalogSnapshot(
        snapshotID: CameraGallerySnapshotID(),
        dateGroups: snapshot.dateGroups,
        orderedHandles: snapshot.orderedHandles,
        items: snapshot.items
      )
    } catch is CancellationError {
      throw CancellationError()
    } catch let failure as CameraGalleryCatalogTransactionFailure {
      throw failure
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: false
      )
    }
  }

  func loadInitialExpandedCatalog() async throws -> CameraGalleryCatalogSnapshot {
    try generationFence.checkActive()
    do {
      let snapshot = try await transport.fetchInitialCameraCatalog()
      try generationFence.checkActive()
      let catalog = CameraGalleryCatalogSnapshot(
        snapshotID: CameraGallerySnapshotID(),
        dateGroups: snapshot.dateGroups,
        orderedHandles: snapshot.orderedHandles,
        items: snapshot.items,
        verifiedCountWithoutDateIndex: snapshot.verifiedCountWithoutDateIndex
      )
      await transport.markGalleryEnumerationVerified(
        snapshotID: catalog.snapshotID.rawValue,
        itemCount: catalog.items.count)
      return catalog
    } catch is CancellationError {
      throw CancellationError()
    } catch let failure as CameraGalleryCatalogTransactionFailure {
      throw failure
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: CameraVendorCatalogTransportEvidencePolicy.provesTransportLost(error),
        responseEvidence: CameraGalleryCatalogResponseEvidence(error: error)
      )
    }
  }

  func loadInitialExactCatalog(for format: CameraMediaFormat) async throws -> CameraGalleryCatalogSnapshot {
    try generationFence.checkActive()
    let query = cameraCatalogQuery(for: format)
    do {
      let snapshot = try await transport.fetchInitialCameraCatalog(query: query)
      try generationFence.checkActive()
      let catalog = CameraGalleryCatalogSnapshot(
        snapshotID: CameraGallerySnapshotID(),
        dateGroups: snapshot.dateGroups,
        orderedHandles: snapshot.orderedHandles,
        items: formatTaggedItems(snapshot.items, format: format)
      )
      await transport.markGalleryEnumerationVerified(
        snapshotID: catalog.snapshotID.rawValue,
        itemCount: catalog.items.count)
      return catalog
    } catch is CancellationError {
      throw CancellationError()
    } catch let failure as CameraGalleryCatalogTransactionFailure {
      throw failure
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: false
      )
    }
  }

  func loadExactCatalog(for format: CameraMediaFormat) async throws -> CameraGalleryCatalogSnapshot {
    try generationFence.checkActive()
    let query = cameraCatalogQuery(for: format)
    do {
      let snapshot = try await transport.fetchCameraCatalog(query: query)
      try generationFence.checkActive()
      return CameraGalleryCatalogSnapshot(
        snapshotID: CameraGallerySnapshotID(),
        dateGroups: snapshot.dateGroups,
        orderedHandles: snapshot.orderedHandles,
        items: formatTaggedItems(snapshot.items, format: format)
      )
    } catch is CancellationError {
      throw CancellationError()
    } catch let failure as CameraGalleryCatalogTransactionFailure {
      throw failure
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: false
      )
    }
  }

  func loadSubtractBaselineCatalog(for format: CameraMediaFormat) async throws -> CameraGalleryCatalogSnapshot {
    try generationFence.checkActive()
    let query = cameraCatalogQuery(for: format)
    do {
      let snapshot = try await transport.fetchCameraCatalog(query: query)
      try generationFence.checkActive()
      return CameraGalleryCatalogSnapshot(
        snapshotID: CameraGallerySnapshotID(),
        dateGroups: snapshot.dateGroups,
        orderedHandles: snapshot.orderedHandles,
        items: formatTaggedItems(snapshot.items, format: format)
      )
    } catch is CancellationError {
      throw CancellationError()
    } catch let failure as CameraGalleryCatalogTransactionFailure {
      throw failure
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: false
      )
    }
  }

  func loadSubtractBaselineCatalog(
    for format: CameraMediaFormat,
    baseline: CameraGalleryCatalogSnapshot
  ) async throws -> CameraGalleryCatalogSnapshot {
    try generationFence.checkActive()
    guard format == .heif else { throw CameraVendorGalleryError.unsupported }
    let query = cameraCatalogQuery(for: format)
    do {
      // The caller already owns a validated baseline in this catalog resolution.
      // Read only the broad format directory; the direct transaction still
      // backs up and restores SearchMode before returning.
      let snapshot = try await transport.fetchCameraCatalog(query: CameraVendorCatalogQuery(
        conditions: query.conditions,
        label: query.label,
        membershipPolicy: .direct
      ))
      try generationFence.checkActive()
      guard let isolatedHandles = CameraVendorSubtractBaselineValidationPolicy.isolatedHandles(
        baseline: CameraVendorSpecifiedObjectSnapshot(
          declaredCount: UInt32(baseline.orderedHandles.count),
          dateGroups: baseline.dateGroups,
          handles: baseline.orderedHandles
        ),
        format: CameraVendorSpecifiedObjectSnapshot(
          declaredCount: UInt32(snapshot.orderedHandles.count),
          dateGroups: snapshot.dateGroups,
          handles: snapshot.orderedHandles
        )
      ) else {
        throw NSError(
          domain: "FujifilmPtpWireTransport",
          code: NSURLErrorCannotParseResponse,
          userInfo: [NSLocalizedDescriptionKey: "相机返回的格式目录无法证明 subtract-baseline 成员关系"]
        )
      }
      let isolatedHandleSet = Set(isolatedHandles)
      var cursor = 0
      let dateGroups = snapshot.dateGroups.compactMap { group -> CameraGalleryDateGroup? in
        let end = cursor + Int(group.objectCount)
        let count = snapshot.orderedHandles[cursor..<end].filter { isolatedHandleSet.contains($0) }.count
        cursor = end
        return count > 0 ? CameraGalleryDateGroup(dateText: group.dateText, objectCount: UInt32(count)) : nil
      }
      return CameraGalleryCatalogSnapshot(
        snapshotID: CameraGallerySnapshotID(),
        dateGroups: dateGroups,
        orderedHandles: isolatedHandles,
        items: formatTaggedItems(
          snapshot.items.filter { isolatedHandleSet.contains(UInt32($0.handle)) },
          format: format
        )
      )
    } catch is CancellationError {
      throw CancellationError()
    } catch let failure as CameraGalleryCatalogTransactionFailure {
      throw failure
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: false
      )
    }
  }

  func loadInitialSubtractBaselineCatalog(
    for format: CameraMediaFormat
  ) async throws -> CameraGalleryCatalogSnapshot {
    try generationFence.checkActive()
    let query = cameraCatalogQuery(for: format)
    do {
      let snapshot = try await transport.fetchInitialCameraCatalog(query: query)
      try generationFence.checkActive()
      let catalog = CameraGalleryCatalogSnapshot(
        snapshotID: CameraGallerySnapshotID(),
        dateGroups: snapshot.dateGroups,
        orderedHandles: snapshot.orderedHandles,
        items: formatTaggedItems(snapshot.items, format: format)
      )
      await transport.markGalleryEnumerationVerified(
        snapshotID: catalog.snapshotID.rawValue,
        itemCount: catalog.items.count)
      return catalog
    } catch is CancellationError {
      throw CancellationError()
    } catch let failure as CameraGalleryCatalogTransactionFailure {
      throw failure
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: false
      )
    }
  }

  func loadThumbnail(handle: Int) async throws -> CameraGalleryThumbnailResult {
    try generationFence.checkActive()
    let thumbnail = try await transport.fetchThumbnailWithInfo(for: handle)
    try generationFence.checkActive()
    return CameraGalleryRepositoryAdapter.thumbnailResult(from: thumbnail)
  }

  private func formatTaggedItems(
    _ items: [CameraGalleryCatalogItem],
    format: CameraMediaFormat
  ) -> [CameraGalleryCatalogItem] {
    let hint: CameraGalleryFormatHint
    switch format {
    case .jpg:
      hint = .jpg
    case .raw:
      hint = .raw
    case .heif:
      hint = .heif
    case .mov, .mp4, .video:
      hint = .video
    }
    return items.map { item in
      guard item.formatLabel.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
        return item
      }
      return CameraGalleryCatalogItem(
        handle: item.handle,
        filename: item.filename,
        formatLabel: item.formatLabel,
        captureDate: item.captureDate,
        byteSizeText: item.byteSizeText,
        compressedSize: item.compressedSize,
        orientation: item.orientation,
        formatHints: [hint],
        thumbnailData: item.thumbnailData
      )
    }
  }

  func loadDetails(handle: Int) async throws -> CameraGalleryDetailsSourceResult {
    try generationFence.checkActive()
    let info = try await transport.fetchObjectInfo(for: handle)
    try generationFence.checkActive()
    return CameraGalleryRepositoryAdapter.detailsResult(from: info)
  }

  func beginVisibleThumbnailBatch(handles: [Int]) {
    guard generationFence.isActive else { return }
    transport.beginVisibleThumbnailBatch(handles: handles)
  }

  func finishVisibleThumbnailBatch(handles: [Int]) async {
    guard generationFence.isActive else { return }
    transport.finishVisibleThumbnailBatch(handles: handles)
  }

  private func cameraCatalogQuery(for format: CameraMediaFormat) -> CameraVendorCatalogQuery {
    switch format {
    case .jpg:
      return CameraVendorCatalogQuery(
        conditions: [
          .uint16(
            propertyCode: CameraVendorSearchModeAllPayload.objectFormatPropertyCode,
            value: CameraVendorSearchModeAllPayload.jpegObjectFormatMask
          ),
        ],
        label: "format-jpg"
      )
    case .raw:
      return CameraVendorCatalogQuery(
        conditions: [
          .uint16(
            propertyCode: CameraVendorSearchModeAllPayload.objectFormatPropertyCode,
            value: CameraVendorSearchModeAllPayload.rawObjectFormatMask
          ),
        ],
        label: "format-raw"
      )
    case .heif:
      return CameraVendorCatalogQuery(
        conditions: [
          .uint16(
            propertyCode: CameraVendorSearchModeAllPayload.objectFormatPropertyCode,
            value: CameraVendorSearchModeAllPayload.heifObjectFormatMask
          ),
        ],
        label: "format-heif",
        membershipPolicy: .subtractBaseline
      )
    case .mov:
      return CameraVendorCatalogQuery(
        conditions: [
          .uint16(
            propertyCode: CameraVendorSearchModeAllPayload.objectFormatPropertyCode,
            value: CameraVendorSearchModeAllPayload.movObjectFormatMask
          ),
        ],
        label: "format-mov",
        membershipPolicy: .direct
      )
    case .mp4:
      return CameraVendorCatalogQuery(
        conditions: [
          .uint16(
            propertyCode: CameraVendorSearchModeAllPayload.objectFormatPropertyCode,
            value: CameraVendorSearchModeAllPayload.mp4ObjectFormatMask
          ),
        ],
        label: "format-mp4",
        membershipPolicy: .direct
      )
    case .video:
      return CameraVendorCatalogQuery(
        conditions: [
          .uint16(
            propertyCode: CameraVendorSearchModeAllPayload.objectFormatPropertyCode,
            value: CameraVendorSearchModeAllPayload.movObjectFormatMask |
              CameraVendorSearchModeAllPayload.mp4ObjectFormatMask
          ),
        ],
        label: "format-video",
        membershipPolicy: .direct
      )
    }
  }
}

@MainActor
protocol CameraSessionRuntimeFileSaving: AnyObject {
  func save(
    _ file: CameraVendorDownloadedFile,
    commitGate: CameraSessionRuntimeTransferCommitGate,
    onPhotoLibraryCommit: @escaping @MainActor () -> Void
  ) async throws
}

final class CameraSessionRuntimeTransferCommitGate: @unchecked Sendable {
  private enum State {
    case pending
    case committed
    case cancelled
  }

  private let lock = NSLock()
  private var state: State = .pending

  var allowsPhotoLibraryCommit: Bool {
    lock.lock()
    defer { lock.unlock() }
    return state == .pending
  }

  var didBeginPhotoLibraryCommit: Bool {
    lock.lock()
    defer { lock.unlock() }
    return state == .committed
  }

  func beginPhotoLibraryCommit() -> Bool {
    lock.lock()
    defer { lock.unlock() }
    guard state == .pending else { return false }
    state = .committed
    return true
  }

  func invalidate() {
    lock.lock()
    defer { lock.unlock() }
    guard state == .pending else { return }
    state = .cancelled
  }
}

@MainActor
final class CameraSessionRuntimePhotoLibraryFileSaver: CameraSessionRuntimeFileSaving {
  func save(
    _ file: CameraVendorDownloadedFile,
    commitGate: CameraSessionRuntimeTransferCommitGate,
    onPhotoLibraryCommit: @escaping @MainActor () -> Void
  ) async throws {
    try await CameraVendorPhotoLibrarySaver.save(
      file: file,
      commitGate: commitGate,
      onPhotoLibraryCommit: onPhotoLibraryCommit
    )
  }
}

enum CameraVendorOriginalDownloadTimingLogPolicy {
  static func completedMessage(
    handle: UInt32,
    filename _: String,
    mode: CameraVendorTransferDownloadMode,
    timing: CameraVendorOriginalFileTransferTiming,
    photoSaveMs: Int,
    totalMs: Int
  ) -> String {
    "[OBS] ORIGINAL_DOWNLOAD_TIMING " +
      "handle=0x\(String(format: "%08X", handle)) mode=\(mode) " +
      "bytes=\(timing.byteCount) prepareMs=\(timing.prepareMs) " +
      "requestToFirstByteMs=\(timing.requestToFirstByteMs) socketReceiveMs=\(timing.socketReceiveMs) " +
      "fileWriteMs=\(timing.fileWriteMs) commandGapMs=\(timing.commandGapMs) " +
      "transferMs=\(timing.transferMs) photoSaveMs=\(photoSaveMs) totalMs=\(totalMs) " +
      "speedMBps=\(String(format: "%.2f", timing.speedMBps))"
  }
}

@MainActor
final class CameraVendorGallerySessionRuntimeTransport: CameraSessionRuntimeTransport, CameraCaptureRuntimeControlling {
  private let galleryService: CameraGalleryTransport
  private let fujifilmSession: FujifilmCameraSession?
  private let operationExecutor: CameraSessionOperationExecutor?
  private let fileSaver: CameraSessionRuntimeFileSaving
  private let localAssetStore: CameraLocalMediaAssetStore?
  private let diagnosticHandler: ((String) -> Void)?
  private var onTransferFinished: ((UInt32) -> Void)?
  private var onTransportFailed: ((Error) -> Void)?
  private var onFileSaveFailed: ((UInt32, Error) -> Void)?
  private let onFileSaved: ((UInt32) -> Void)?
  private let onRuntimeTermination: (() -> Void)?
  var onThumbnailGenerated: ((UInt32, UIImage) -> Void)?
  private weak var boundRuntime: CameraSessionRuntime?
  private var binding: CameraSessionRuntimeBinding?
  private var activeTransferTask: Task<Void, Never>?
  private var activeTransferID: UUID?
  private var activeTransferCommitGate: CameraSessionRuntimeTransferCommitGate?
  private var retired = false
  /// Batch scheduling only. The session executor grants each command lease.
  private var exclusiveDownloadWindowOwnerID: CameraVendorExclusiveDownloadWindowOwnerID?
  private var didNotifyRuntimeTermination = false

  init(
    galleryService: CameraGalleryTransport,
    fujifilmSession: FujifilmCameraSession? = nil,
    runtimeStateStore: CameraRuntimeStateStore? = nil,
    fileSaver: CameraSessionRuntimeFileSaving,
    localAssetStore: CameraLocalMediaAssetStore? = nil,
    diagnosticHandler: ((String) -> Void)? = nil,
    onTransferFinished: ((UInt32) -> Void)? = nil,
    onTransportFailed: ((Error) -> Void)? = nil,
    onFileSaveFailed: ((UInt32, Error) -> Void)? = nil,
    onFileSaved: ((UInt32) -> Void)? = nil,
    onRuntimeTermination: (() -> Void)? = nil
  ) {
    self.galleryService = galleryService
    self.fujifilmSession = fujifilmSession
    if let fujifilmSession, let runtimeStateStore {
      self.operationExecutor = CameraSessionOperationExecutor(
        session: fujifilmSession.runtimeIdentity,
        runtimeStateStore: runtimeStateStore
      )
    } else {
      self.operationExecutor = nil
    }
    self.fileSaver = fileSaver
    self.localAssetStore = localAssetStore
    self.diagnosticHandler = diagnosticHandler
    self.onTransferFinished = onTransferFinished
    self.onTransportFailed = onTransportFailed
    self.onFileSaveFailed = onFileSaveFailed
    self.onFileSaved = onFileSaved
    self.onRuntimeTermination = onRuntimeTermination

  }

  func bind(to runtime: CameraSessionRuntime, binding: CameraSessionRuntimeBinding) {
    boundRuntime = runtime
    self.binding = binding
  }

  func bind(to runtime: CameraSessionRuntime) {
    bind(
      to: runtime,
      binding: runtime.beginTransportBinding(identity: CameraSessionIdentity(cameraName: "bound-transport"))
    )
  }

  func capture(mode: CameraCaptureMode) async throws -> CameraCaptureCompletion {
    guard !retired, let fujifilmSession, let operationExecutor else {
      throw FujifilmCaptureChannelAdapterError.unavailable
    }
    guard let provider = galleryService as? CameraCaptureTransportProviding else {
      throw FujifilmCaptureChannelAdapterError.unavailable
    }
    let session = fujifilmSession.runtimeIdentity
    let commandChannel = try provider.makeCaptureCommandChannel(session: session)
    let receiverFactory = try provider.makeCaptureReceiverFactory(session: session)
    let engine = CameraRemoteCaptureEngine(
      session: session,
      mode: mode,
      commandChannel: commandChannel,
      receiverFactory: receiverFactory
    )
    let result = try await operationExecutor.start(engine, session: session)
    guard let handle = result.objectHandle else {
      throw FujifilmCaptureChannelAdapterError.objectUnresolved
    }
    let info = try await fetchObjectInfo(for: Int(handle))
    guard let reliable = info.reliableDownloadMetadata,
          UInt32(exactly: reliable.handle) == handle else {
      throw FujifilmCaptureChannelAdapterError.objectInfoUnavailable
    }
    let object = CameraCaptureObjectInfo(
      handle: handle,
      storageID: reliable.storageID,
      formatCode: reliable.formatCode,
      compressedSize: reliable.compressedSize,
      filename: reliable.filename,
      captureDate: reliable.captureDate,
      orientation: reliable.orientation
    )
    return try CameraCaptureCoordinator(session: session, operationID: result.operationID)
      .complete(result: result, objectInfo: object)
  }

  func startTransfer(handle: UInt32, mode: CameraVendorTransferDownloadMode) {
    startTransfer(handle: handle, mode: mode, captureHandoff: nil)
  }

  func startTransfer(
    handle: UInt32,
    mode: CameraVendorTransferDownloadMode,
    captureHandoff: CameraCaptureDownloadHandoff?
  ) {
    guard !retired, activeTransferTask == nil else { return }
    let transferID = UUID()
    let commitGate = CameraSessionRuntimeTransferCommitGate()
    activeTransferID = transferID
    activeTransferCommitGate = commitGate
    activeTransferTask = Task { @MainActor [weak self] in
      guard let self else { return }
      let totalStartedAt = Date()
      do {
        if let captureHandoff {
          guard captureHandoff.session == fujifilmSession?.runtimeIdentity,
                captureHandoff.object.handle == handle else {
            throw CameraOperationLeaseError.sessionMismatch
          }
          let fresh = try await fetchObjectInfo(for: Int(handle))
          guard let reliable = fresh.reliableDownloadMetadata,
                UInt32(exactly: reliable.handle) == handle,
                reliable.compressedSize > 0,
                reliable.filename == captureHandoff.object.filename else {
            throw CameraCaptureCoordinatorError.missingObjectCandidate
          }
        }
        let file = try await withOperationLease(kind: .download, resources: [.ptpCommand, .ptpData]) {
          try await self.galleryService.downloadOriginalFile(for: Int(handle), mode: mode)
        }
        defer {
          try? FileManager.default.removeItem(at: file.fileURL)
        }
        guard self.isCurrentTransfer(transferID), !Task.isCancelled else {
          self.finishCancelledTransfer(handle: handle, transferID: transferID)
          return
        }

        // Generate thumbnail from downloaded file before saving to Photo Library
        self.generateAndCacheThumbnail(handle: handle, fileURL: file.fileURL)
        if let metadata = CameraVendorPhotoMetadataReader.read(from: file.fileURL) {
          diagnosticHandler?("[OBS] PHOTO_METADATA handle=0x\(String(format: "%08X", handle)) " +
            "mode=\(file.downloadModeLabel) make=\(metadata.make ?? "none") " +
            "model=\(metadata.model ?? "none") lens=\(metadata.lensModel ?? "none") " +
            "focal=\(metadata.focalLength ?? "none") aperture=\(metadata.fNumber ?? "none") " +
            "exposure=\(metadata.exposureTime ?? "none") iso=\(metadata.iso ?? "none")")
        } else {
          diagnosticHandler?("[OBS] PHOTO_METADATA handle=0x\(String(format: "%08X", handle)) " +
            "mode=\(file.downloadModeLabel) status=unavailable")
        }

        let photoSaveStartedAt = Date()
        do {
          try await fileSaver.save(
            file,
            commitGate: commitGate,
            onPhotoLibraryCommit: { [weak self] in
              guard let self, self.isCurrentTransfer(transferID) else { return }
              if let boundRuntime = self.boundRuntime {
                boundRuntime.recordSavedHandle(handle)
              } else {
                self.onFileSaved?(handle)
              }
            }
          )
        } catch {
          guard self.isCurrentTransfer(transferID), !Task.isCancelled else {
            self.finishCancelledTransfer(handle: handle, transferID: transferID)
            return
          }
          self.clearActiveTransfer(transferID)
          if let onFileSaveFailed {
            onFileSaveFailed(handle, error)
          } else {
            boundRuntime?.send(.fileSaveFailed(handle: handle, error: error))
          }
          return
        }
        guard self.isCurrentTransfer(transferID), !Task.isCancelled else {
          self.finishCancelledTransfer(handle: handle, transferID: transferID)
          return
        }
        if let captureHandoff, let localAssetStore {
          do {
            _ = try await localAssetStore.commit(downloadedFile: file, handoff: captureHandoff)
            diagnosticHandler?("[OBS] CAPTURE_DARKROOM_ASSET_COMMITTED handle=0x\(String(format: "%08X", handle))")
          } catch {
            diagnosticHandler?("[OBS] CAPTURE_DARKROOM_ASSET_FAILED handle=0x\(String(format: "%08X", handle)) error=\(error.localizedDescription)")
          }
        }
        if let timing = file.transferTiming {
          diagnosticHandler?(
            CameraVendorOriginalDownloadTimingLogPolicy.completedMessage(
              handle: handle,
              filename: file.filename,
              mode: mode,
              timing: timing,
              photoSaveMs: Int(Date().timeIntervalSince(photoSaveStartedAt) * 1000),
              totalMs: Int(Date().timeIntervalSince(totalStartedAt) * 1000)
            )
          )
        }
        clearActiveTransfer(transferID)
        if let onTransferFinished {
          onTransferFinished(handle)
        } else {
          guard let runtime = boundRuntime, runtime.acceptsTransportCallback(binding) else { return }
          runtime.send(.transferFinished(handle: handle))
        }
      } catch {
        guard self.isCurrentTransfer(transferID), !Task.isCancelled else {
          self.finishCancelledTransfer(handle: handle, transferID: transferID)
          return
        }
        self.clearActiveTransfer(transferID)
        if let conflict = error as? CameraOperationLeaseError,
           case .resourceConflict(let resource) = conflict,
           let runtime = boundRuntime, runtime.acceptsTransportCallback(binding) {
          runtime.send(.downloadResourceBusy(handle: handle, resource: resource))
          return
        }
        if let onTransportFailed {
          onTransportFailed(error)
        } else {
          guard let runtime = boundRuntime, runtime.acceptsTransportCallback(binding) else { return }
          runtime.send(.transportFailed(error))
        }
      }
    }
  }

  func beginDownloadLease() {
    guard !retired, exclusiveDownloadWindowOwnerID == nil else { return }
    exclusiveDownloadWindowOwnerID =
      (galleryService as? CameraVendorExclusiveDownloadWindowControlling)?
        .beginExclusiveDownloadWindow()
  }

  func endDownloadLease() {
    guard let ownerID = exclusiveDownloadWindowOwnerID else { return }
    exclusiveDownloadWindowOwnerID = nil
    (galleryService as? CameraVendorExclusiveDownloadWindowControlling)?
      .endExclusiveDownloadWindow(ownerID: ownerID)
  }

  func fetchThumbnailWithInfo(for handle: Int) async throws -> CameraVendorGalleryThumbnail {
    try await withOperationLease(resources: [.ptpCommand]) { [self] in
      try await self.galleryService.fetchThumbnailWithInfo(for: handle)
    }
  }

  func fetchPreviewImage(for handle: Int) async throws -> Data {
    try await withOperationLease(resources: [.ptpCommand, .ptpData]) { [self] in
      try await self.galleryService.fetchPreviewImage(for: handle)
    }
  }

  func fetchInitialCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    try await withOperationLease(kind: .galleryBootstrap, resources: [.ptpCommand, .ptpEvent]) { [self] in
      try await self.galleryService.fetchInitialCameraCatalog()
    }
  }

  func fetchInitialCameraCatalog(
    query: CameraVendorCatalogQuery?
  ) async throws -> CameraVendorCatalogSnapshot {
    try await withOperationLease(kind: .galleryBootstrap, resources: [.ptpCommand, .ptpEvent]) { [self] in
      try await self.galleryService.fetchInitialCameraCatalog(query: query)
    }
  }

  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    try await withOperationLease(resources: [.ptpCommand, .ptpEvent]) { [self] in
      try await self.galleryService.fetchExpandedCameraCatalog()
    }
  }

  var galleryCapabilities: GalleryCapabilities { galleryService.galleryCapabilities }

  func loadGalleryCapabilities() async throws -> GalleryCapabilities {
    try await withOperationLease(resources: [.ptpCommand, .ptpEvent]) { [self] in
      try await galleryService.loadGalleryCapabilities()
    }
  }

  func mutateGallery(_ mutation: GalleryCameraMutation) async throws -> CameraVendorCatalogSnapshot {
    try await withOperationLease(resources: [.ptpCommand, .ptpEvent]) { [self] in
      try await galleryService.mutateGallery(mutation)
    }
  }

  func fetchCameraCatalog(query: CameraVendorCatalogQuery) async throws -> CameraVendorCatalogSnapshot {
    try await withOperationLease(resources: [.ptpCommand, .ptpEvent]) { [self] in
      try await self.galleryService.fetchCameraCatalog(query: query)
    }
  }

  func fetchObjectInfo(for handle: Int) async throws -> CameraVendorCameraObjectInfo {
    guard let source = galleryService as? CameraVendorGalleryObjectInfoSource else {
      throw NSError(
        domain: "CameraSessionRuntimeTransport",
        code: NSURLErrorUnsupportedURL,
        userInfo: [NSLocalizedDescriptionKey: "当前相机服务不支持读取对象信息"]
      )
    }
    return try await withOperationLease(resources: [.ptpCommand]) {
      try await source.fetchObjectInfo(for: handle)
    }
  }

  func markGalleryEnumerationVerified(snapshotID: UUID, itemCount: Int) async {
    guard let fujifilmSession, let operationExecutor,
          fujifilmSession.terminationState == .active else { return }
    let evidence = CameraStageEvidence(
      key: "gallery-catalog-snapshot-\(snapshotID.uuidString)-g\(fujifilmSession.runtimeIdentity.generation)",
      source: .ptpResponse,
      value: Data("items=\(itemCount)".utf8))
    try? await operationExecutor.markGalleryEnumerationVerified(evidence: evidence)
  }

  func fetchPreviewImageWithInfo(for handle: Int) async throws -> CameraVendorGalleryPreview {
    try await withOperationLease(resources: [.ptpCommand, .ptpData]) { [self] in
      try await self.galleryService.fetchPreviewImageWithInfo(for: handle)
    }
  }

  func beginVisibleThumbnailBatch(handles: [Int]) {
    (galleryService as? CameraVendorVisibleThumbnailLaneCoordinating)?
      .beginVisibleThumbnailBatch(handles: handles)
  }

  func finishVisibleThumbnailBatch(handles: [Int]) {
    (galleryService as? CameraVendorVisibleThumbnailLaneCoordinating)?
      .finishVisibleThumbnailBatch(handles: handles)
  }

  func cancelActiveTransfer(reason: String) {
    activeTransferTask?.cancel()
    activeTransferCommitGate?.invalidate()
    if reason == "user-cancelled-download" {
      (galleryService as? CameraVendorActiveDownloadCancellationRequesting)?
        .requestActiveDownloadCancellation(reason: reason)
      return
    }
    (galleryService as? CameraVendorActiveDownloadInterrupting)?
      .interruptActiveDownload(reason: reason)
  }

  func retireForSessionSupersession() {
    activeTransferTask?.cancel()
    activeTransferCommitGate?.invalidate()
    activeTransferTask = nil
    activeTransferID = nil
    activeTransferCommitGate = nil
    invalidateOperationExecutor()
  }

  func terminateCameraCommunication(reason: String) {
    // Interrupting a socket also prevents the lane finalizer from sending CloseSession.
    // A drained download (or an idle gallery) has nothing left to interrupt.
    if activeTransferTask != nil {
      cancelActiveTransfer(reason: reason)
    }
    invalidateOperationExecutor()
    if let fujifilmSession {
      if fujifilmSession.terminate(reason: reason) {
        notifyRuntimeTerminationIfNeeded()
      }
    } else {
      (galleryService as? CameraVendorGalleryConnectionTerminating)?
        .terminateCameraCommunication(reason: reason)
      notifyRuntimeTerminationIfNeeded()
    }
  }

  private func invalidateOperationExecutor() {
    retired = true
    guard let operationExecutor else { return }
    Task { await operationExecutor.invalidate() }
  }

  private func notifyRuntimeTerminationIfNeeded() {
    guard !didNotifyRuntimeTermination else { return }
    didNotifyRuntimeTermination = true
    onRuntimeTermination?()
  }

  private func isCurrentTransfer(_ transferID: UUID) -> Bool {
    activeTransferID == transferID
  }

  private func clearActiveTransfer(_ transferID: UUID) {
    guard isCurrentTransfer(transferID) else { return }
    activeTransferTask = nil
    activeTransferID = nil
    activeTransferCommitGate = nil
  }

  private func finishCancelledTransfer(handle: UInt32, transferID: UUID) {
    guard isCurrentTransfer(transferID) else { return }
    clearActiveTransfer(transferID)
    guard let runtime = boundRuntime, runtime.acceptsTransportCallback(binding) else { return }
    runtime.send(.transferCancelled(handle: handle))
  }

  private func withOperationLease<T: Sendable>(
    kind: CameraOperationKind = .gallery,
    resources: Set<CameraOperationResource>,
    operation: @escaping () async throws -> T
  ) async throws -> T {
    try Task.checkCancellation()
    guard !retired else { throw CameraOperationLeaseError.sessionInvalidated }
    if let operationExecutor, let session = fujifilmSession {
      guard session.terminationState == .active else { throw CameraOperationLeaseError.sessionInvalidated }
      let engine = CameraRuntimeClosureOperation(
        kind: kind,
        resources: resources,
        handler: { @MainActor [self] _ in
          guard !retired, session.terminationState == .active else {
            throw CameraOperationLeaseError.sessionInvalidated
          }
          return try await operation()
        }
      )
      let output = try await operationExecutor.start(engine, session: session.runtimeIdentity)
      guard !retired, session.terminationState == .active else {
        throw CameraOperationLeaseError.sessionInvalidated
      }
      return output
    }
    // A transport without a physical session is only used by isolated unit
    // tests and non-camera preview harnesses.  Production sessions must have
    // the unified operation executor above and never fall back to a second
    // lease implementation.
    guard fujifilmSession == nil else {
      throw CameraOperationLeaseError.operationExecutorMissing
    }
    return try await operation()
  }

  private func generateAndCacheThumbnail(handle: UInt32, fileURL: URL) {
    let targetSize = CGSize(width: 200, height: 200)
    guard let source = CGImageSourceCreateWithURL(fileURL as CFURL, nil),
          let options: [CFString: Any] = [
            kCGImageSourceThumbnailMaxPixelSize: max(targetSize.width, targetSize.height),
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
          ] as? [CFString: Any],
          let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
      return
    }
    let thumbnail = UIImage(cgImage: cgImage)
    onThumbnailGenerated?(handle, thumbnail)
  }
}
