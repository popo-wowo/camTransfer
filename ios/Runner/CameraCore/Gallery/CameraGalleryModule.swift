import Foundation

/// Owns the mutable catalog snapshot and object metadata cache for one
/// physical camera session. Gallery presentation delegates to this authority
/// instead of keeping catalog truth beside PTP lifecycle or download state.
final class FujifilmGalleryCatalogAuthority {
  private let state = FujifilmGalleryCatalogState()

  var epoch: UUID { state.epoch }
  var capabilities: GalleryCapabilities { state.capabilities }

  func resetForPhysicalSession() { state.resetForPhysicalSession() }
  func setCapabilities(_ value: GalleryCapabilities) { state.setCapabilities(value) }
  func setCapabilities(_ value: GalleryCapabilities, ifCurrentEpoch epoch: UUID) {
    state.setCapabilities(value, ifCurrentEpoch: epoch)
  }
  func compressedSize(for handle: Int) -> UInt32? { state.compressedSize(for: handle) }
  func epochAndCompressedSize(for handle: Int) -> (UUID, UInt32?) {
    state.epochAndCompressedSize(for: handle)
  }
  func epochAndDownloadMetadata(for handle: Int) -> (UUID, CameraGalleryDownloadObjectMetadata?) {
    state.epochAndDownloadMetadata(for: handle)
  }
  func store(_ info: CameraGalleryDownloadObjectMetadata, ifCurrentEpoch epoch: UUID) {
    state.store(info, ifCurrentEpoch: epoch)
  }
}

struct IOSCameraGallerySession: Equatable {
  let cameraID: String
  let rememberedPeripheralID: UUID?
  let ptpSessionID: String
  let presentation: IOSCameraGalleryPresentation?
  let fujifilmSession: FujifilmCameraSession?
  let capabilities: CameraCapabilitySnapshot?

  init(
    cameraID: String,
    rememberedPeripheralID: UUID? = nil,
    ptpSessionID: String,
    presentation: IOSCameraGalleryPresentation? = nil,
    fujifilmSession: FujifilmCameraSession? = nil,
    capabilities: CameraCapabilitySnapshot? = nil
  ) {
    self.cameraID = cameraID
    self.rememberedPeripheralID = rememberedPeripheralID
    self.ptpSessionID = ptpSessionID
    self.presentation = presentation
    self.fujifilmSession = fujifilmSession
    self.capabilities = capabilities
  }

  static func == (lhs: IOSCameraGallerySession, rhs: IOSCameraGallerySession) -> Bool {
    lhs.cameraID == rhs.cameraID
      && lhs.rememberedPeripheralID == rhs.rememberedPeripheralID
      && lhs.ptpSessionID == rhs.ptpSessionID
      && lhs.presentation == rhs.presentation
      && lhs.capabilities == rhs.capabilities
      && lhs.fujifilmSession === rhs.fujifilmSession
  }
}

struct IOSCameraGalleryItem: Equatable {
  let handle: Int
  let filename: String
  let formatLabel: String
  let captureDate: Date?
  let byteSize: Int64?
  let orientation: Int?
  let thumbnailBytes: Data?
}
