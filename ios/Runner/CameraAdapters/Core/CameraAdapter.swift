import Foundation

struct CameraAdapterDescriptor: Equatable {
  let id: String
  let displayName: String
  let legalDisclaimer: String?
}

protocol CameraGalleryTransportSession: CameraGalleryTransport,
  CameraVendorGalleryConnectionTerminating,
  CameraVendorGalleryDiagnosticReporting,
  CameraVendorGalleryConfigurable,
  CameraVendorGallerySessionPreparedSummaryProviding {}

/// Wi-Fi handoff is a connection-stage engine. It is kept separate from the
/// catalog and object-transfer surface so connection orchestration cannot
/// accidentally depend on gallery state.
protocol CameraVendorGalleryWifiHandoverEngine: AnyObject {
  func hasVerifiedConnectionStep(_ step: IOSCameraConnectionStep) -> Bool
  func currentOfficialWifiCredential() -> IOSCameraWifiCredential?
  func joinCameraWifi(
    context: IOSCameraConnectionContext,
    communicationGeneration: UInt64,
    allowUnverifiedAssociationAfterRecoverableError: Bool
  ) async throws -> CameraVendorGalleryWifiHandoffResult
  func completeSuccessfulGalleryRouteSearch()
}

/// The connection-session boundary. It owns plan binding, PTP session
/// establishment and physical-session teardown. Gallery/catalog code must not
/// depend on these methods. A vendor may use the same wire object underneath,
/// but the production composition root injects this capability separately so
/// the two responsibilities cannot silently become one policy owner again.
protocol CameraVendorConnectionSessionEngine: AnyObject {
  func configure(connectionSummary: CameraVendorConnectionSummary)
  func beginConnectionPlanAttempt() throws
  func bindConnectionPlan(
    _ plan: CameraConnectionPlan,
    strategySnapshot: FujifilmProtocolStrategySnapshot
  ) throws
  func beginMainlineGalleryFetch() throws -> UInt64
  /// Starts a new mainline fetch on the physical-session generation created by
  /// the just-completed BLE configuration. BLE reconnect deliberately tears
  /// down the previous PTP/session generation before Wi-Fi handoff.
  func restartMainlineGalleryFetchAfterConnectionReset() throws -> UInt64
  func finishMainlineGalleryFetch(generation: UInt64)
  func appendGalleryRuntimeMessage(_ message: String)
  func connectGalleryPtp(
    communicationGeneration: UInt64,
    recorder: @escaping (String) -> Void,
    plan: CameraConnectionPlan,
    networkInterface: String,
    expectedLocalIPv4: String,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)?
  ) throws -> IOSCameraPtpSessionEvidence
  var currentCommandLane: CameraCommandLane { get }
  func inspectGalleryFunction(plan: CameraConnectionPlan) throws -> CameraGalleryFunctionFacts
  func negotiateGalleryFunction(
    plan: CameraConnectionPlan,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)?
  ) throws
  func prepareGallerySession(
    plan: CameraConnectionPlan,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)?
  ) throws
  func installPhysicalSession(_ physicalSession: FujifilmCameraSession)
  func resetFailedGalleryPtpAttempt()
  func terminateCameraCommunication(reason: String)
  func buildGalleryRouteFailure(
    didCompleteWifiHandoff: Bool,
    diagnostics: [String],
    error: Error
  ) -> NSError
  func performPhysicalSessionTermination(reason: String)
  func terminateCameraCommunicationAndWait(
    reason: String,
    timeoutSeconds: TimeInterval
  ) async -> CameraCompatibilityLabResetResult
}

/// The application-facing gallery engine boundary. Wire implementations are
/// hidden behind this contract so composition roots and UI code do not depend
/// on a vendor transport class name. Connection-session methods intentionally
/// live in `CameraVendorConnectionSessionEngine` above.
protocol CameraGalleryEngine: CameraGalleryTransportSession {}

/// The adapter assembles one set of related engines per runtime. Callers
/// receive typed capabilities and cannot discover them by downcasting Gallery.
struct CameraProductionEngines {
  let gallery: CameraGalleryEngine
  let connection: CameraVendorConnectionSessionEngine
  let wifi: CameraVendorGalleryWifiHandoverEngine
}

protocol CameraAdapter {
  var descriptor: CameraAdapterDescriptor { get }
  func makeEngines() -> CameraProductionEngines
  @MainActor func makeBleService() -> any CameraBleConnectionService
}

/// Narrow PTP contracts. The concrete wire transport may implement all three
/// contracts, but policy code should depend on the smallest contract it uses.
/// This keeps session lifecycle, Gallery protocol policy, and object transfer
/// policy from becoming one implicit owner again.
protocol FujifilmPtpSessionLifecycleTransport: AnyObject {
  var isSessionConnected: Bool { get }
  func configureTransferProfile(cameraSerialNumber: String?)
  func connectTransportAndOpenSession(host: String, clientName: String, commandConnectTimeout: TimeInterval, diagnosticHandler: ((String) -> Void)?, purpose: FujifilmPtpWireTransportPurpose, ptpInitDefinition: PtpInitStrategyDefinition, boundInterfaceName: String?, expectedLocalIPv4: String?, progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)?) throws
  func negotiateGalleryFunction(definition: SessionNegotiationStrategyDefinition, connectionPlanID: CameraConnectionPlanID?, progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)?) throws
  func prepareGallerySession(definition: GalleryBootstrapStrategyDefinition, connectionPlanID: CameraConnectionPlanID?, progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)?) throws
  var recoveryContext: FujifilmPtpRecoveryContext? { get }
  var galleryContextInvalidated: Bool { get }
  var hasChangedGalleryScope: Bool { get }
  func disconnect()
}

protocol FujifilmPtpGalleryProtocolTransport: AnyObject {
  func prepareCameraVendorLegacyGalleryLoadIfNeeded() throws
  func cameraVendorGalleryCapabilities() throws -> GalleryCapabilities
  func cameraVendorInitialCatalogSnapshot(validateInitialRead: (() throws -> Void)?) throws -> CameraVendorCatalogSnapshot
  func cameraVendorInitialCatalogWithoutDateGroups(validateInitialRead: () throws -> Void) throws -> CameraVendorCatalogSnapshot
  func cameraVendorCatalogSnapshot(query: CameraVendorCatalogQuery) throws -> CameraVendorCatalogSnapshot
  func cameraVendorMutateGallery(_ mutation: GalleryCameraMutation, isCancelled: () -> Bool) throws -> CameraVendorCatalogSnapshot
  func cameraVendorLatestObjectInfo(preferredHandle: UInt32?, readTimeout: TimeInterval) throws -> CameraVendorCameraObjectInfo
}

protocol FujifilmPtpObjectTransferTransport: AnyObject {
  func interruptInFlightOperationForPriorityDownload()
  func invalidateInFlightOperationForPriorityDownload(reason: String)
  func requestActiveDownloadCancellation(reason: String)
  func beginPriorityDownloadBatch(generation: UInt64)
  func finishPriorityDownloadBatchOnCommandLane()
  func objectInfo(handle: UInt32, readTimeout: TimeInterval) throws -> CameraVendorCameraObjectInfo
  func thumbWithInfo(handle: UInt32, expectedSize: UInt32?) throws -> CameraVendorThumbnailFetchResult
  func previewImage(handle: UInt32) throws -> Data
  func previewImageWithInfo(handle: UInt32) throws -> CameraVendorPreviewImageFetchResult
  func object(handle: UInt32, expectedSize: UInt32?) throws -> Data
  func objectData(handle: UInt32, expectedSize: UInt32?, formatLabel: String, downloadMode: CameraVendorTransferDownloadMode) throws -> (data: Data, info: CameraVendorCameraObjectInfo?)
  func objectFile(handle: UInt32, cachedInfo: CameraVendorCameraObjectInfo?, downloadMode: CameraVendorTransferDownloadMode) throws -> (fileURL: URL, info: CameraVendorCameraObjectInfo, timing: CameraVendorOriginalFileTransferTiming)
}

/// Compatibility composition used only at the Fujifilm adapter boundary. New
/// policy code should use one of the three narrow contracts above.
protocol FujifilmGalleryPtpTransport: FujifilmPtpSessionLifecycleTransport,
  FujifilmPtpGalleryProtocolTransport, FujifilmPtpObjectTransferTransport {}
