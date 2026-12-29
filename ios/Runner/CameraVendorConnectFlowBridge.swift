import Foundation

struct IOSCameraGalleryDestination {
  let rememberedPeripheralID: UUID
  let summary: CameraVendorConnectionSummary
  let galleryEngine: CameraGalleryEngine
  let bluetoothKeepAliveService: CameraVendorBleBackgroundKeepAlive
  let fujifilmSession: FujifilmCameraSession
  let capabilities: CameraCapabilitySnapshot?
  let runtimeFacts: CameraRuntimeFacts?
  let runtimeStateStore: CameraRuntimeStateStore?

  init(
    rememberedPeripheralID: UUID,
    summary: CameraVendorConnectionSummary,
    galleryEngine: CameraGalleryEngine,
    bluetoothKeepAliveService: CameraVendorBleBackgroundKeepAlive,
    fujifilmSession: FujifilmCameraSession,
    capabilities: CameraCapabilitySnapshot? = nil,
    runtimeFacts: CameraRuntimeFacts? = nil,
    runtimeStateStore: CameraRuntimeStateStore? = nil
  ) {
    self.rememberedPeripheralID = rememberedPeripheralID
    self.summary = summary
    self.galleryEngine = galleryEngine
    self.bluetoothKeepAliveService = bluetoothKeepAliveService
    self.fujifilmSession = fujifilmSession
    self.capabilities = capabilities
    self.runtimeFacts = runtimeFacts
    self.runtimeStateStore = runtimeStateStore
  }
}

final class CameraVendorRememberedGalleryAttempt {
  private let lock = NSLock()
  private var continuation: CheckedContinuation<CameraVendorConnectionSummary, Error>?
  private var terminalResult: Result<CameraVendorConnectionSummary, Error>?
  private var didBeginWait = false

  func wait(
    start: (@escaping (IOSCameraConnectionIssue) -> Void) -> Bool
  ) async throws -> CameraVendorConnectionSummary {
    try await withCheckedThrowingContinuation { continuation in
      lock.lock()
      precondition(!didBeginWait, "Remembered gallery attempt may wait only once")
      didBeginWait = true
      if let terminalResult {
        lock.unlock()
        continuation.resume(with: terminalResult)
        return
      }
      self.continuation = continuation
      lock.unlock()

      let started = start { [weak self] issue in
        self?.fail(issue)
      }
      if !started {
        fail(
          IOSCameraConnectionIssue(
            step: .reconnectPairedBle,
            reason: "Remembered gallery flow could not start"
          )
        )
      }
    }
  }

  func succeed(_ summary: CameraVendorConnectionSummary) {
    finish(.success(summary))
  }

  func fail(_ error: Error) {
    finish(.failure(error))
  }

  private func finish(_ result: Result<CameraVendorConnectionSummary, Error>) {
    let continuation: CheckedContinuation<CameraVendorConnectionSummary, Error>? = lock.withLock {
      guard terminalResult == nil else { return nil }
      terminalResult = result
      let continuation = self.continuation
      self.continuation = nil
      return continuation
    }
    continuation?.resume(with: result)
  }
}

/// Runtime-owned adapter from a completed connect flow to the one active PTP
/// transport. Home constructs this dependency but never invokes it.
@MainActor
final class CameraVendorRuntimeGallerySessionActivator: CameraSessionRuntimeGallerySessionActivating {
  private let bridge: CameraVendorConnectFlowBridge
  private let deferredTransport: CameraSessionRuntimeDeferredTransport
  private let deferredBackgroundMaintainer: CameraSessionRuntimeDeferredBackgroundMaintainer

  init(
    bridge: CameraVendorConnectFlowBridge,
    deferredTransport: CameraSessionRuntimeDeferredTransport,
    deferredBackgroundMaintainer: CameraSessionRuntimeDeferredBackgroundMaintainer
  ) {
    self.bridge = bridge
    self.deferredTransport = deferredTransport
    self.deferredBackgroundMaintainer = deferredBackgroundMaintainer
    deferredTransport.attachUnboundTerminationHandler { [weak bridge] reason in
      bridge?.disconnectActiveCameraSession(reason: reason)
    }
  }

  func activateGallerySession(
    _ session: IOSCameraGallerySession,
    runtime: CameraSessionRuntime
  ) throws -> CameraSessionRuntimeGalleryPresentationPayload {
    guard let rememberedPeripheralID = session.rememberedPeripheralID,
          let destination = bridge.consumeGalleryDestination(for: rememberedPeripheralID),
          destination.rememberedPeripheralID == rememberedPeripheralID,
          destination.fujifilmSession === session.fujifilmSession,
          destination.fujifilmSession.terminationState == .active,
          destination.runtimeStateStore != nil else {
      throw CameraSessionRuntimeGalleryActivationError.mismatchedRememberedCamera
    }
    let transport = CameraVendorGallerySessionRuntimeTransport(
      galleryService: destination.galleryEngine,
      fujifilmSession: destination.fujifilmSession,
      runtimeStateStore: destination.runtimeStateStore,
      fileSaver: CameraSessionRuntimePhotoLibraryFileSaver(),
      localAssetStore: CameraLocalMediaAssetStore(
        root: Self.darkroomAssetRoot()),
      diagnosticHandler: { CameraVendorGalleryDiagnostics.log($0) },
      onRuntimeTermination: { [weak bridge] in
        bridge?.finishRuntimeCameraTermination()
      }
    )
    runtime.installFujifilmCameraSession(destination.fujifilmSession)
    let binding = runtime.beginTransportBinding(
      identity: CameraSessionIdentity(
        cameraName: destination.summary.navigationTitle,
        peripheralID: rememberedPeripheralID,
        historyKey: destination.summary.serialNumber.isEmpty
          ? destination.summary.deviceName
          : destination.summary.serialNumber
      )
    )
    transport.bind(to: runtime, binding: binding)
    transport.onThumbnailGenerated = { [weak runtime] handle, image in
      guard let runtime, runtime.acceptsTransportCallback(binding),
            runtime.presentation.inFlightHandle == handle else { return }
      runtime.onDownloadThumbnailGenerated?(handle, image)
    }
    deferredTransport.attach(transport, binding: binding)
    deferredBackgroundMaintainer.attach(
      CameraVendorSessionRuntimeBackgroundMaintainer(
        galleryService: destination.galleryEngine,
        bluetoothKeepAlive: destination.bluetoothKeepAliveService,
        backgroundActivitySource: destination.bluetoothKeepAliveService as? CameraVendorBackgroundActivityObserving
      ),
      binding: binding
    )
    return CameraSessionRuntimeGalleryPresentationPayload(
      rememberedPeripheralID: rememberedPeripheralID,
      summary: destination.summary
    )
  }

  private static func darkroomAssetRoot() -> URL {
    let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    return base.appendingPathComponent("CamTransfer/DarkroomAssets", isDirectory: true)
  }
}

@MainActor
final class CameraRegistrationAttempt {
  let peripheralID: UUID
  private var pending: CheckedContinuation<IOSCameraPairingResult, Error>?
  private var terminal: Result<IOSCameraPairingResult, Error>?

  init(peripheralID: UUID) { self.peripheralID = peripheralID }

  func confirm(start: () -> Void) async throws -> IOSCameraPairingResult {
    try Task.checkCancellation()
    if let terminal { return try terminal.get() }
    guard pending == nil else {
      throw IOSCameraConnectionIssue(step: .pairingConfirmation, reason: "正在确认配对")
    }
    return try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { continuation in
        pending = continuation
        start()
      }
    } onCancel: {
      Task { @MainActor in self.finish(.failure(CancellationError())) }
    }
  }

  func finish(_ result: Result<IOSCameraPairingResult, Error>) {
    guard terminal == nil else { return }
    terminal = result
    let waiter = pending
    pending = nil
    waiter?.resume(with: result)
  }
}

@MainActor
final class CameraVendorConnectFlowBridge: NSObject, IOSCameraConnectFlowRuntimeEnvironment {
  private let service: any CameraBleConnectionService
  private let galleryEngine: CameraGalleryEngine
  private let connectionEngine: CameraVendorConnectionSessionEngine
  private let gallerySessionLoader: CameraVendorGalleryMainlineSessionLoader
  private lazy var pairingPhaseAdapter = FujifilmPairingEngine(transport: service)
  private lazy var rememberedPairingEngine = FujifilmRememberedPairingEngine(transport: service)
  private lazy var activationEngine = FujifilmActivationEngine(transport: service)
  private lazy var pairingFacade = CameraProductionConnectionFacade(
    coordinator: CameraConnectionCoordinator(freshPairingEngine: pairingPhaseAdapter)
  )
  private var pendingGalleryConnection: CameraVendorRememberedGalleryAttempt?
  private var pendingGalleryPeripheralID: UUID?
  private var activeGalleryDestinationByPeripheralID: [UUID: IOSCameraGalleryDestination] = [:]

  var onSnapshotChanged: ((IOSCameraHomeSnapshot) -> Void)?
  var onLogAppended: ((String) -> Void)?

  init(
    service: (any CameraBleConnectionService)? = nil,
    engines: CameraProductionEngines = NativeCameraAdapterRegistry.defaultAdapter.makeEngines()
  ) {
    self.service = service ?? NativeCameraAdapterRegistry.defaultAdapter.makeBleService()
    self.galleryEngine = engines.gallery
    self.connectionEngine = engines.connection
    self.gallerySessionLoader = CameraVendorGalleryMainlineSessionLoader(
      connectionEngine: engines.connection,
      wifiEngine: engines.wifi
    )
    super.init()
    self.service.delegate = self
  }

  var currentLogText: String {
    service.currentLogText
  }

  var logFileURL: URL {
    service.logFileURL
  }

  var rememberedCameraRecords: [IOSCameraRememberedCameraRecord] {
    serviceRememberedCameras()
  }

  func clearLogs() {
    service.clearLogs()
  }

  func forgetLastPairedCamera() {
    service.forgetLastPairedCamera()
    publishSnapshot()
  }

  func snapshot() -> IOSCameraHomeSnapshot {
    IOSCameraHomeSnapshot(
      discoveredCameras: serviceDiscoveredCameras(),
      rememberedCameras: serviceRememberedCameras(),
      status: latestStatus,
      isBusy: latestIsBusy,
      requiresSystemBluetoothPairingCleanup: service.requiresSystemBluetoothPairingCleanup(for: nil)
    )
  }

  func restoreLastPairedCameraIfAvailable() -> Bool {
    let restored = service.restoreLastPairedCameraIfAvailable()
    publishSnapshot()
    return restored
  }

  func publishSystemBluetoothCleanupBlockIfNeeded() -> Bool {
    let blocked = service.publishSystemBluetoothCleanupBlockIfNeeded(peripheralID: nil)
    publishSnapshot()
    return blocked
  }

  func acknowledgeSystemBluetoothPairingCleanupForFreshPairing() {
    service.acknowledgeSystemBluetoothPairingCleanupForFreshPairing()
    publishSnapshot()
  }

  func forgetRememberedCamera(peripheralID: UUID) {
    service.forgetPairedCamera(peripheralID: peripheralID)
    publishSnapshot()
  }

  func startScan() {
    service.startScan()
  }

  func isRememberedCamera(_ camera: IOSCameraDiscoveredCamera) -> Bool {
    service.rememberedCameraRecords.contains { $0.peripheralID == camera.id }
  }

  // MARK: - Pairing Probe

  func probePairing(peripheralID: UUID) async -> CameraVendorPairingProbeResult {
    await service.probePairing(peripheralID: peripheralID)
  }

  var hasPreconnectedProbe: Bool {
    service.hasPreconnectedProbe
  }

  var preconnectedProbePeripheralID: UUID? {
    service.preconnectedProbePeripheralID
  }

  func cancelPairingProbe(reason: String) {
    service.cancelPairingProbe(reason: reason)
  }

  func cancelPairingProbeAndWait(reason: String) async -> Bool {
    await service.cancelPairingProbeAndWait(reason: reason, timeoutSeconds: 2)
  }

  func consumeGalleryDestination(for peripheralID: UUID) -> IOSCameraGalleryDestination? {
    activeGalleryDestinationByPeripheralID.removeValue(forKey: peripheralID)
  }

  func evaluateRegistrationIssue(
    intent: IOSCameraConnectFlowIntent,
    discoveredCamera: IOSCameraDiscoveredCamera?,
    rememberedRecord: IOSCameraRememberedCameraRecord?
  ) async -> IOSCameraRegistrationIssue {
    if service.requiresSystemBluetoothPairingCleanup(for: rememberedRecord?.peripheralID ?? discoveredCamera?.id) {
      let blockedAddress = service.systemBluetoothCleanupPeripheralID?.uuidString.uppercased() ?? "UNKNOWN"
      return .needsSystemBondCleanup(address: blockedAddress)
    }

    switch intent {
    case .freshPairing, .pairingConfirmation:
      return .pass
    case .rememberedGallery:
      // The BLE mainline refreshes official credentials. A partial local record
      // does not establish that the Bluetooth bond has been removed.
      return .pass
    }
  }

  func startPairing(camera: IOSCameraDiscoveredCamera) async throws {
    try Task.checkCancellation()
    await pairingFacade.cancelPairing()
    try await pairingFacade.beginPairing(cameraID: camera.id)
  }

  func confirmPairing() async throws -> IOSCameraPairingResult {
    let result = try await pairingFacade.confirmPairing()
    guard let record = result.pairingRecord else {
      throw IOSCameraConnectFlowRuntimeError.invalidRememberedPairing
    }
    return IOSCameraPairingResult(record: record)
  }

  func enterRememberedGallery(record: IOSCameraRememberedCameraRecord) async throws -> IOSCameraConnectionContext {
    let pairingRecord = record.wifiCredential.map {
      IOSCameraPairingRecord(identity: record.identity, wifiCredential: $0)
    }
    return IOSCameraConnectionContext(
      cameraID: record.identity.cameraID,
      pairingRecord: pairingRecord,
      wifiCredential: record.wifiCredential,
      ptpSessionID: nil,
      rememberedPeripheralID: record.peripheralID,
      compatibilityFacts: service.rememberedCompatibilityFacts(
        peripheralID: record.peripheralID
      )
    )
  }

  func loadGallerySession(
    from context: IOSCameraConnectionContext,
    publishStep: @escaping (IOSCameraConnectionStep) -> Void
  ) async throws -> IOSCameraGallerySession {
    guard let rememberedPeripheralID = context.rememberedPeripheralID else {
      throw IOSCameraConnectFlowRuntimeError.missingRememberedCamera
    }
    let galleryLoadResult = try await gallerySessionLoader.loadGallerySession(
      context: context,
      publishStep: publishStep,
      performBleConnection: { [weak self] activationResolver in
        guard let self else { throw CancellationError() }
        return try await self.performRememberedBluetoothConnection(
          peripheralID: rememberedPeripheralID,
          activationResolver: activationResolver
        )
      },
      performTransferActivation: { [weak self] session in
        guard let self else { throw CancellationError() }
        guard UUID(uuidString: session.id) != nil else {
          throw CameraStageFailure(
            stage: .wifiActivation,
            code: "ble-binding-missing",
            retryOwner: .wifiHandover,
            session: session
          )
        }
        // BLE activation is owned by FujifilmActivationEngine. The bridge
        // only forwards the already verified runtime session and never calls
        // CoreBluetooth activation primitives directly.
        return try await self.activationEngine.activate(session: session)
      },
      compatibilityLabReset: { [weak self] _ in
        guard let self else { return .failed }
        guard await self.connectionEngine.terminateCameraCommunicationAndWait(
          reason: "compatibility-lab-full-connection-reset",
          timeoutSeconds: 3
        ) == .succeeded else { return .failed }
        return await self.service.resetWirelessCameraFlowAndWait(timeoutSeconds: 3)
      }
    )
    let summary = galleryLoadResult.connectionSummary
    let activePeripheralID = summary.runtimeFacts
      .flatMap { UUID(uuidString: $0.session.id) } ?? rememberedPeripheralID
    let gallerySessionPreparedSummary = galleryEngine.gallerySessionPreparedConnectionSummary(
      from: summary,
      confirmedSteps: galleryLoadResult.confirmedSteps
    )
    let session = IOSCameraGallerySession(
      cameraID: context.cameraID,
      rememberedPeripheralID: activePeripheralID,
      ptpSessionID: galleryLoadResult.ptpSessionID,
      presentation: IOSCameraGalleryPresentation(
        deviceName: gallerySessionPreparedSummary.deviceName,
        serialNumber: gallerySessionPreparedSummary.serialNumber,
        connectedDeviceName: gallerySessionPreparedSummary.connectedDeviceName,
        preferCompressedDownloads: gallerySessionPreparedSummary.preferCompressedDownloads
      ),
      fujifilmSession: galleryLoadResult.fujifilmSession,
      capabilities: galleryLoadResult.capabilities
    )
    activeGalleryDestinationByPeripheralID[activePeripheralID] = IOSCameraGalleryDestination(
      rememberedPeripheralID: activePeripheralID,
      summary: gallerySessionPreparedSummary,
      galleryEngine: galleryEngine,
      bluetoothKeepAliveService: service,
      fujifilmSession: galleryLoadResult.fujifilmSession,
      capabilities: galleryLoadResult.capabilities,
      runtimeFacts: galleryLoadResult.runtimeFacts,
      runtimeStateStore: galleryLoadResult.runtimeStateStore
    )
    return session
  }

  private func performRememberedBluetoothConnection(
    peripheralID: UUID,
    activationResolver: @escaping (
      CameraCompatibilityFacts
    ) throws -> ActivationStrategyDefinition
  ) async throws -> CameraVendorConnectionSummary {
    let attempt = CameraVendorRememberedGalleryAttempt()
    pendingGalleryPeripheralID = peripheralID
    pendingGalleryConnection = attempt
    defer {
      if pendingGalleryConnection === attempt {
        pendingGalleryConnection = nil
        pendingGalleryPeripheralID = nil
      }
    }
    return try await withTaskCancellationHandler {
      try Task.checkCancellation()
      return try await attempt.wait { [weak self] fail in
        guard let self else { return false }
        return self.rememberedPairingEngine.beginRememberedConnection(
          peripheralID: peripheralID,
          activationResolver: activationResolver,
          onBleReady: { [weak attempt] summary in attempt?.succeed(summary) },
          onFailure: fail
        )
      }
    } onCancel: {
      attempt.fail(CancellationError())
    }
  }

  func cancelActiveFlow() {
    if let pendingGalleryConnection {
      self.pendingGalleryConnection = nil
      pendingGalleryConnection.fail(CancellationError())
    }
    Task { await pairingFacade.cancelPairing() }
    pendingGalleryPeripheralID = nil
    service.resetWirelessCameraFlow(force: true)
    publishSnapshot()
  }

  func disconnectActiveCameraSession(reason: String) {
    if let pendingGalleryConnection {
      self.pendingGalleryConnection = nil
      pendingGalleryConnection.fail(CancellationError())
    }
    Task { await pairingFacade.cancelPairing() }
    pendingGalleryPeripheralID = nil
    activeGalleryDestinationByPeripheralID.removeAll()
    connectionEngine.performPhysicalSessionTermination(reason: reason)
    service.resetWirelessCameraFlow(force: true)
    publishSnapshot()
  }

  /// Runtime has already terminated the PTP session.  This performs only the
  /// paired BLE/connect-flow cleanup so Home never bypasses runtime ownership.
  func finishRuntimeCameraTermination() {
    Task { await pairingFacade.cancelPairing() }
    pendingGalleryPeripheralID = nil
    activeGalleryDestinationByPeripheralID.removeAll()
    service.resetWirelessCameraFlow(force: true)
    publishSnapshot()
  }

  private var latestStatus = ""
  private var latestIsBusy = false
  private var currentDiscoveredVendorCameras: [CameraVendorDiscoveredCamera] = []

  private func serviceDiscoveredCameras() -> [IOSCameraDiscoveredCamera] {
    serviceDiscoveredVendorCameras().map {
      IOSCameraDiscoveredCamera(id: $0.id, displayName: $0.name, rssi: $0.rssi)
    }
  }

  private func serviceRememberedCameras() -> [IOSCameraRememberedCameraRecord] {
    service.rememberedCameraRecords.map(makeCoreRememberedCameraRecord(from:))
  }

  private func serviceDiscoveredVendorCameras() -> [CameraVendorDiscoveredCamera] {
    currentDiscoveredVendorCameras
  }

  private func publishSnapshot() {
    onSnapshotChanged?(snapshot())
  }

  private func makeCoreRememberedCameraRecord(
    from record: CameraVendorPairedCameraRecord
  ) -> IOSCameraRememberedCameraRecord {
    let wifiCredential = IOSCameraWifiCredential.official(
      ssid: record.preferredWifiNetwork?.ssid,
      passphrase: record.preferredWifiNetwork?.passphrase,
      bssid: record.preferredWifiNetwork?.bssid,
      source: .bleHandshake
    )
    let cameraID = [
      record.serialNumber.trimmingCharacters(in: .whitespacesAndNewlines),
      record.deviceName.trimmingCharacters(in: .whitespacesAndNewlines),
    ].filter { !$0.isEmpty }.joined(separator: "_")
    return IOSCameraRememberedCameraRecord(
      peripheralID: record.peripheralID,
      identity: IOSCameraIdentity(
        cameraID: cameraID.isEmpty ? record.peripheralID.uuidString.uppercased() : cameraID,
        displayName: record.deviceName,
        serialNumber: record.serialNumber,
        bleEndpoint: IOSCameraBleEndpoint(
          identifier: record.peripheralID.uuidString.uppercased(),
          address: nil
        )
      ),
      wifiCredential: wifiCredential,
      connectedDeviceName: record.connectedDeviceName,
      firmwareVersion: record.firmwareVersion,
      systemBluetoothPairingValidatedAt: record.systemBluetoothPairingValidatedAt
    )
  }

}

extension CameraVendorConnectFlowBridge: CameraSessionRuntimeConnectionControlling, CameraVitalReading {
  func readVitalStatistics(for record: IOSCameraRememberedCameraRecord) async throws -> CameraVitalStatistics {
    guard pendingGalleryConnection == nil, activeGalleryDestinationByPeripheralID.isEmpty else {
      throw CameraVitalError.busy
    }
    return try await service.readVitalStatistics(for: record)
  }
}

extension CameraVendorConnectFlowBridge: FujifilmBleTransportDelegate {
  nonisolated func fujifilmBleTransport(
    _ service: any CameraBleConnectionService,
    didUpdateStatus status: String,
    isBusy: Bool
  ) {
    DispatchQueue.main.async { [weak self] in
      guard let self else { return }
      MainActor.assumeIsolated {
        self.latestStatus = status.trimmingCharacters(in: .whitespacesAndNewlines)
        self.latestIsBusy = isBusy
        self.publishSnapshot()
      }
    }
  }

  nonisolated func fujifilmBleTransport(
    _ service: any CameraBleConnectionService,
    didUpdateDiscoveredCameras cameras: [CameraVendorDiscoveredCamera]
  ) {
    DispatchQueue.main.async { [weak self] in
      guard let self else { return }
      MainActor.assumeIsolated {
        self.currentDiscoveredVendorCameras = cameras
        self.publishSnapshot()
      }
    }
  }

  nonisolated func fujifilmBleTransport(
    _ service: any CameraBleConnectionService,
    didAppendLog message: String
  ) {
    DispatchQueue.main.async { [weak self] in
      guard let self else { return }
      MainActor.assumeIsolated {
        self.onLogAppended?(message)
      }
    }
  }

  nonisolated func fujifilmBleTransport(
    _ service: any CameraBleConnectionService,
    didFailPairing issue: IOSCameraConnectionIssue
  ) {
    // CoreBluetooth delivers on the main queue. Bind the event before yielding.
    MainActor.assumeIsolated {
      guard self.service === service else { return }
      pairingPhaseAdapter.finish(.failure(issue))
      publishSnapshot()
    }
  }

  nonisolated func fujifilmBleTransport(
    _ service: any CameraBleConnectionService,
    didCompletePairing summary: CameraVendorConnectionSummary
  ) {
    MainActor.assumeIsolated {
      guard self.service === service, let pendingPairingPeripheralID = pairingPhaseAdapter.peripheralID else { return }
      if let physical = summary.runtimeFacts?.session,
         UUID(uuidString: physical.id) != pendingPairingPeripheralID { return }
      let rememberedRecords = service.rememberedCameraRecords
      guard let record = rememberedRecords.first(where: { $0.peripheralID == pendingPairingPeripheralID }),
            CameraVendorStoredPairingPolicy.matchesRememberedIdentity(
              record: record, summary: summary, peripheralID: pendingPairingPeripheralID
            ) else {
        pairingPhaseAdapter.finish(.failure(IOSCameraConnectFlowRuntimeError.invalidRememberedPairing))
        return
      }
      let coreRecord = makeCoreRememberedCameraRecord(from: record)
      guard let wifiCredential = coreRecord.wifiCredential else {
        pairingPhaseAdapter.finish(.failure(IOSCameraConnectFlowRuntimeError.invalidRememberedPairing))
        return
      }
      pairingPhaseAdapter.finish(.success(IOSCameraPairingResult(record: IOSCameraPairingRecord(
        identity: coreRecord.identity, wifiCredential: wifiCredential
      ))))
      publishSnapshot()
    }
  }


}
