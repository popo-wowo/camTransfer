import Darwin
import Foundation


enum CameraVendorPtpOperationTransport {
  case standardPtpIp
  case cameraVendorLegacy
}

enum FujifilmPtpWireTransportPurpose {
  case gallery
  case reservedReceiveDiagnostic
}

enum CameraVendorPtpStrategyDispatcher {
  static func validatePtpInitStrategy(_ strategy: PtpInitStrategyID) throws {
    _ = try ptpInitDefinition(for: strategy)
  }

  static func ptpInitDefinition(
    for strategy: PtpInitStrategyID,
    environment: FujifilmCompatibilityEnvironment = .production
  ) throws -> PtpInitStrategyDefinition {
    try environment.strategyRegistry.ptpInitDefinition(for: strategy)
  }

  static func validateSessionNegotiationStrategy(
    _ strategy: SessionNegotiationStrategyID
  ) throws {
    _ = try sessionNegotiationDefinition(for: strategy)
  }

  static func sessionNegotiationDefinition(
    for strategy: SessionNegotiationStrategyID,
    environment: FujifilmCompatibilityEnvironment = .production
  ) throws -> SessionNegotiationStrategyDefinition {
    try environment.strategyRegistry.sessionNegotiationDefinition(
      for: strategy
    )
  }

  static func validateGalleryBootstrapStrategy(
    _ strategy: GalleryBootstrapStrategyID
  ) throws {
    _ = try galleryBootstrapDefinition(for: strategy)
  }

  static func galleryBootstrapDefinition(
    for strategy: GalleryBootstrapStrategyID,
    environment: FujifilmCompatibilityEnvironment = .production
  ) throws -> GalleryBootstrapStrategyDefinition {
    try environment.strategyRegistry.galleryBootstrapDefinition(
      for: strategy
    )
  }
}

enum FujifilmSessionNegotiationStrategyExecutor {
  static func execute(
    definition: SessionNegotiationStrategyDefinition,
    performNotRequired: () throws -> Void
  ) rethrows {
    switch definition.action {
    case .notRequired:
      try performNotRequired()
    }
  }
}

enum FujifilmGalleryBootstrapStrategyExecutorError: Swift.Error, Equatable {
  case completionPredicateNotSatisfied(
    strategyID: GalleryBootstrapStrategyID,
    predicate: GalleryBootstrapCompletionPredicate
  )
}

enum FujifilmGalleryBootstrapStrategyExecutor {
  enum CompletionEvidence: Equatable {
    case legacyReferenceAppGalleryModeConfirmed

    func satisfies(_ predicate: GalleryBootstrapCompletionPredicate) -> Bool {
      switch (self, predicate) {
      case (.legacyReferenceAppGalleryModeConfirmed, .legacyReferenceAppGalleryModeConfirmed):
        return true
      case (.legacyReferenceAppGalleryModeConfirmed, .standardGalleryHandshakeCompleted):
        return false
      }
    }
  }

  static func execute(
    definition: GalleryBootstrapStrategyDefinition,
    performCurrentLegacyReferenceAppGalleryMode: () throws -> Void
  ) throws -> CompletionEvidence {
    let evidence: CompletionEvidence
    switch definition.action {
    case .currentLegacyReferenceAppGalleryMode:
      try performCurrentLegacyReferenceAppGalleryMode()
      evidence = .legacyReferenceAppGalleryModeConfirmed
    }
    guard evidence.satisfies(definition.completionPredicate) else {
      throw FujifilmGalleryBootstrapStrategyExecutorError.completionPredicateNotSatisfied(
        strategyID: definition.id,
        predicate: definition.completionPredicate
      )
    }
    return evidence
  }
}

struct CameraVendorSpecifiedObjectSnapshot {
  let declaredCount: UInt32?
  let dateGroups: [CameraVendorSpecifiedObjectDateGroup]
  let handles: [UInt32]
}

enum CameraVendorReferenceAppFunctionVersionPolicy {
  static let fallbackRemotePhotoViewExVersion: UInt32 = 3

  static func versionToWrite(from data: Data) -> UInt32 {
    fallbackRemotePhotoViewExVersion
  }
}

enum CameraVendorReferenceAppRemoteImageViewerPolicy {
  static let cameraStateRemoteAccess: UInt32 = 6
  static let remoteModeClientState: UInt32 = 5
  static let referenceAppRemoteImageViewerClientState: UInt32 = 20
  static let remoteGetObjectVersionToWrite: UInt32 = 5
}

enum CameraVendorReferenceAppReservedReceiveProbePolicy {
  static let shouldProbeDuringGalleryHandshake = false
  static let shouldUseSeparatePtpSession = true
  static let shouldExposeManualDiagnosticEntry = false
  static let reservedReceiveClientState: UInt32 = 21
  static let reservedReceiveVersionToWrite: UInt32 = 3
  static let reservedObjectHandle: UInt32 = 1
  static let sampleReadBytes = CameraVendorPartialObjectRequestPolicy.referenceAppInitialReadSize
}


struct CameraVendorThumbnailFetchResult {
  let data: Data
  let objectInfo: CameraVendorCameraObjectInfo?
}

struct CameraVendorPreviewImageFetchResult {
  let data: Data
  let objectInfo: CameraVendorCameraObjectInfo
}

enum CameraVendorThumbnailResultPolicy {
  static func result(
    data: Data,
    primedObjectInfo: CameraVendorCameraObjectInfo?
  ) throws -> CameraVendorThumbnailFetchResult {
    guard let primedObjectInfo else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: NSURLErrorCannotParseResponse,
        userInfo: [
          NSLocalizedDescriptionKey: "GetThumb completed without matching ObjectInfo context"
        ]
      )
    }
    return CameraVendorThumbnailFetchResult(data: data, objectInfo: primedObjectInfo)
  }
}

struct CameraVendorCameraObjectInfo: Equatable {
  static let undefinedFormatCode: UInt16 = 0x3000

  let handle: Int
  let storageID: UInt32
  let formatCode: UInt16
  let compressedSize: UInt32
  let thumbCompressedSize: UInt32
  let filename: String
  let captureDate: String
  let orientation: Int?

  init(
    handle: Int,
    storageID: UInt32,
    formatCode: UInt16,
    compressedSize: UInt32,
    thumbCompressedSize: UInt32,
    filename: String,
    captureDate: String,
    orientation: Int? = nil
  ) {
    self.handle = handle
    self.storageID = storageID
    self.formatCode = formatCode
    self.compressedSize = compressedSize
    self.thumbCompressedSize = thumbCompressedSize
    self.filename = filename
    self.captureDate = captureDate
    self.orientation = orientation
  }

  var hasResolvedFormat: Bool {
    formatCode != 0 && formatCode != Self.undefinedFormatCode
  }

  var galleryFormatLabel: String {
    hasResolvedFormat ? formatLabel : ""
  }

  var reliableDownloadMetadata: CameraVendorCameraObjectInfo? {
    guard hasResolvedFormat,
          hasResolvedDownloadFilename else {
      return nil
    }
    return self
  }

  func mergingMissingDownloadMetadata(
    from cached: CameraVendorCameraObjectInfo?
  ) -> CameraVendorCameraObjectInfo {
    guard let cached, cached.handle == handle else { return self }
    return CameraVendorCameraObjectInfo(
      handle: handle,
      storageID: storageID == 0 ? cached.storageID : storageID,
      formatCode: hasResolvedFormat ? formatCode : cached.formatCode,
      compressedSize: compressedSize == 0 ? cached.compressedSize : compressedSize,
      thumbCompressedSize: thumbCompressedSize == 0 ? cached.thumbCompressedSize : thumbCompressedSize,
      filename: hasResolvedDownloadFilename ? filename : cached.filename,
      captureDate: captureDate.isEmpty ? cached.captureDate : captureDate,
      orientation: orientation ?? cached.orientation
    )
  }

  var hasResolvedDownloadFilename: Bool {
    !filename.isEmpty && !filename.hasPrefix("0x")
  }

  var formatLabel: String {
    switch formatCode {
    case 0x3801:
      return "JPG"
    case CameraVendorWirelessRealFileFormat.heif:
      return "HEIF"
    case 0xB101, 0xB103:
      return "RAW"
    case 0x300B, 0x300D:
      return "Video"
    default:
      return String(format: "0x%04X", formatCode)
    }
  }

  static func placeholder(handle: UInt32, captureDate: String = "") -> CameraVendorCameraObjectInfo {
    CameraVendorCameraObjectInfo(
      handle: Int(handle),
      storageID: 0,
      formatCode: undefinedFormatCode,
      compressedSize: 0,
      thumbCompressedSize: 0,
      filename: String(format: "0x%08X", handle),
      captureDate: captureDate,
      orientation: nil
    )
  }
}

struct CameraVendorObjectInfoCache {
  var storage: [Int: CameraVendorCameraObjectInfo] = [:]

  subscript(handle: Int) -> CameraVendorCameraObjectInfo? {
    storage[handle]
  }

  mutating func store(_ info: CameraVendorCameraObjectInfo) {
    storage[info.handle] = info
  }

  mutating func resetForPhysicalSession() {
    storage.removeAll(keepingCapacity: true)
  }
}

/// Returns the IPv4 address of the WiFi (en0) interface, or nil.
func getWifiIPv4Address() -> String? {
  var ifaddr: UnsafeMutablePointer<ifaddrs>?
  guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else { return nil }
  defer { freeifaddrs(ifaddr) }
  for ptr in sequence(first: firstAddr, next: { $0.pointee.ifa_next }) {
    let name = String(cString: ptr.pointee.ifa_name)
    guard name == "en0",
          ptr.pointee.ifa_addr.pointee.sa_family == UInt8(AF_INET) else { continue }
    var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
    if getnameinfo(ptr.pointee.ifa_addr, socklen_t(ptr.pointee.ifa_addr.pointee.sa_len),
                   &hostname, socklen_t(hostname.count), nil, 0, NI_NUMERICHOST) == 0 {
      return String(cString: hostname)
    }
  }
  return nil
}


final class CameraVendorPtpDownloadCancellation {
  let lock = NSLock()
  var generation: UInt64 = 0

  func snapshot() -> UInt64 {
    lock.lock()
    defer { lock.unlock() }
    return generation
  }

  func request() {
    lock.lock()
    generation += 1
    lock.unlock()
  }

  func wasRequested(since snapshot: UInt64) -> Bool {
    lock.lock()
    defer { lock.unlock() }
    return generation != snapshot
  }
}

final class FujifilmPtpWireTransport: FujifilmGalleryPtpTransport {
  let commandSocket: CameraVendorPtpSocket

  init() {
    commandSocket = CameraVendorPtpSocket()
  }

  #if DEBUG
  init(testingOpenSocket: CameraVendorPtpSocket, transport: CameraVendorPtpOperationTransport,
       slotStatus: UInt8? = nil, diagnostics: @escaping (String) -> Void) {
    galleryCapabilities.slotStatus = slotStatus
    commandSocket = testingOpenSocket
    operationTransport = transport
    diagnosticHandler = diagnostics
    isConnected = true
  }
  #endif
  let eventSocket = CameraVendorPtpSocket()
  let originalTransferWorker = FujifilmDownloadTransport()
  let commandLock = NSLock()
  private let lifecycleLock = NSLock()
  var connectionNumber: UInt32 = 0
  var transactionID: UInt32 = 0
  var isConnected = false
  var transferCapabilitySerialNumber: String?
  let originalTransferCapabilityStore = CameraVendorOriginalTransferCapabilityStore()
  let activeDownloadCancellation = CameraVendorPtpDownloadCancellation()
  var isSessionConnected: Bool {
    isConnected
  }

  #if DEBUG
  var physicalSessionSequence: UInt64 = 0

  var physicalSessionID: String? {
    guard isConnected else { return nil }
    return "\(connectedHost)-\(connectionNumber)-\(physicalSessionSequence)"
  }

  var debugPhysicalSessionLabel: String {
    return physicalSessionID ?? "none"
  }
  #endif

  #if !DEBUG
  var debugPhysicalSessionLabel: String { "none" }
  #endif

  func configureTransferProfile(cameraSerialNumber: String?) {
    transferCapabilitySerialNumber = cameraSerialNumber
  }
  var operationTransport: CameraVendorPtpOperationTransport = .standardPtpIp
  var diagnosticHandler: ((String) -> Void)?
  var connectedHost = CameraVendorPtpConstants.defaultHost
  var connectedClientName = CameraVendorHandshakeIdentityPolicy.fallbackConnectedDeviceName
  var connectedPurpose: FujifilmPtpWireTransportPurpose = .gallery
  var boundNetworkInterface: String?
  var boundLocalIPv4: String?
  var priorityDownloadInterruptionGeneration: UInt64 = 0
  var transferModeCoordinator = CameraVendorTransferModeCoordinator()
  let networkServiceProfile: CameraVendorPtpNetworkServiceProfile = {
    #if DEBUG
    return CameraVendorDebugPtpNetworkServicePolicy.resolve(
      arguments: ProcessInfo.processInfo.arguments,
      debugBuild: true
    )
    #else
    return .current
    #endif
  }()
  let socketBufferProfile: CameraVendorPtpSocketBufferProfile = {
    #if DEBUG
    return CameraVendorDebugPtpSocketBufferPolicy.resolve(
      arguments: ProcessInfo.processInfo.arguments,
      debugBuild: true
    )
    #else
    return .kernelAutotuning
    #endif
  }()
  let tcpNoDelayPolicy: CameraVendorPtpTcpNoDelayPolicy = {
    #if DEBUG
    return CameraVendorDebugPtpTcpNoDelayPolicy.resolve(
      arguments: ProcessInfo.processInfo.arguments,
      debugBuild: true
    )
    #else
    return .enabled
    #endif
  }()
  var cameraVendorSpecifiedObjectHandles: [UInt32] = []
  var cameraVendorSpecifiedObjectDateGroups: [CameraVendorSpecifiedObjectDateGroup] = []
  var cameraVendorSpecifiedObjectHandlesByFormatMask: [UInt16: [UInt32]] = [:]
  var galleryCapabilities = GalleryCapabilities()
  // Set only after a complete catalog has been published. D244 readback is
  // not enough to call a medium usable.
  var lastKnownGoodGallerySlot: Int?
  var attemptedGalleryDescriptor = false
  var gallerySearchMode: CameraVendorGallerySearchMode?
  var galleryContextInvalidated = false
  var hasChangedGalleryScope = false
  var validatesGalleryWrites = false
  var didConfirmGalleryMode = false
  var didPrepareLegacyGalleryLoad = false
  var initialGalleryD222Count: UInt32?
  var boundPtpInitDefinition: PtpInitStrategyDefinition?
  var boundNegotiationDefinition: SessionNegotiationStrategyDefinition?
  var boundGalleryBootstrapDefinition: GalleryBootstrapStrategyDefinition?
  var boundConnectionPlanID: CameraConnectionPlanID?

  var hasExplicitGalleryModeEvidence: Bool {
    didConfirmGalleryMode
  }

  func connectTransportAndOpenSession(
    host: String = CameraVendorPtpConstants.defaultHost,
    clientName: String = CameraVendorHandshakeIdentityPolicy.fallbackConnectedDeviceName,
    commandConnectTimeout: TimeInterval = CameraVendorPtpConnectionStartupPolicy.commandConnectTimeoutSeconds,
    diagnosticHandler: ((String) -> Void)? = nil,
    purpose: FujifilmPtpWireTransportPurpose = .gallery,
    ptpInitDefinition: PtpInitStrategyDefinition,
    boundInterfaceName: String? = nil,
    expectedLocalIPv4: String? = nil,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)? = nil
  ) throws {
    let ptpInitStrategy = ptpInitDefinition.id
    _ = try FujifilmProtocolStrategyRegistry(ptpInitDefinitions: [ptpInitDefinition])
    boundPtpInitDefinition = ptpInitDefinition
    boundNegotiationDefinition = nil
    boundGalleryBootstrapDefinition = nil
    boundConnectionPlanID = nil

    disconnect()
    transactionID = 0
    didConfirmGalleryMode = false
    didPrepareLegacyGalleryLoad = false
    cameraVendorSpecifiedObjectHandles = []
    cameraVendorSpecifiedObjectDateGroups = []
    cameraVendorSpecifiedObjectHandlesByFormatMask = [:]
    self.diagnosticHandler = diagnosticHandler
    self.boundNetworkInterface = boundInterfaceName
    self.boundLocalIPv4 = expectedLocalIPv4

    report("准备连接 PTP 命令端口 \(host):\(CameraVendorPtpConstants.commandPort)")
    report("[OBS] PTP_CONNECT_START host=\(host) port=\(CameraVendorPtpConstants.commandPort) clientName=\(clientName)")
    connectedHost = host
    connectedClientName = clientName
    connectedPurpose = purpose
    try commandSocket.connect(
      host: host,
      port: CameraVendorPtpConstants.commandPort,
      timeout: commandConnectTimeout,
      diagnosticHandler: diagnosticHandler,
      networkServiceProfile: networkServiceProfile,
      socketBufferProfile: socketBufferProfile,
      tcpNoDelayPolicy: tcpNoDelayPolicy,
      boundInterfaceName: boundInterfaceName,
      expectedLocalIPv4: expectedLocalIPv4
    )
    try progressHandler?(
      .ptpTransportConnected,
      .ptpTransportConnected(host: host, port: CameraVendorPtpConstants.commandPort)
    )
    let initResult = try performInitHandshake(
      host: host,
      clientName: clientName,
      strategy: ptpInitDefinition,
      boundInterfaceName: boundInterfaceName,
      expectedLocalIPv4: expectedLocalIPv4,
      progressHandler: progressHandler
    )
    connectionNumber = initResult.connectionNumber
    operationTransport = initResult.operationTransport
    report("收到 PTP INIT_COMMAND_ACK，连接号 \(connectionNumber)")
    report("[OBS] PTP_INIT_ACK direction=cameraToApp connectionNumber=\(connectionNumber) transport=\(operationTransport == .cameraVendorLegacy ? "cameraVendorLegacy" : "standard")")
    report("PTP 命令格式: \(operationTransport == .cameraVendorLegacy ? "CameraVendor legacy" : "standard PTP/IP")")
    try progressHandler?(
      .ptpInitAcknowledged,
      .ptpInitAcknowledged(
        strategy: ptpInitStrategy,
        connectionNumber: connectionNumber,
        transport: operationTransport == .cameraVendorLegacy ? .cameraVendorLegacy : .standardPtpIp
      )
    )

    // CameraVendor does NOT use standard InitEventRequest before OpenSession.
    // NewCameraVendorInitEventRequestPacket returns nil in the Go implementation.
    // The event port (55741) only becomes available after InitiateOpenCapture.

    report("打开 PTP Session")
    _ = try sendCommand(
      operationCode: UInt16(CameraVendorPtpOperationCode.openSession),
      parameters: [1]
    )
    report("PTP Session 已打开")
    report("[OBS] PTP_OPEN_SESSION_OK")
    try progressHandler?(
      .ptpSessionOpened,
      .ptpSessionOpened(sessionID: "\(connectedClientName)-ptp")
    )

    isConnected = true
    #if DEBUG
    physicalSessionSequence &+= 1
    #endif
    report("PTP transport and OpenSession complete, purpose=\(purpose)")
  }

  func negotiateGalleryFunction(
    definition: SessionNegotiationStrategyDefinition,
    connectionPlanID: CameraConnectionPlanID?,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)? = nil
  ) throws {
    guard isConnected else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: NSURLErrorNotConnectedToInternet,
        userInfo: [NSLocalizedDescriptionKey: "Function negotiation requires an open PTP session"]
      )
    }
    try FujifilmSessionNegotiationStrategyExecutor.execute(
      definition: definition,
      performNotRequired: {
      report("[OBS] PTP_FUNCTION_NEGOTIATION strategy=\(definition.id.rawValue)")
      if let connectionPlanID {
        try progressHandler?(
          .functionNegotiated,
          .functionNegotiated(planID: connectionPlanID, strategy: definition.id)
        )
      }
      }
    )
    boundNegotiationDefinition = definition
    boundConnectionPlanID = connectionPlanID
  }

  func prepareGallerySession(
    definition: GalleryBootstrapStrategyDefinition,
    connectionPlanID: CameraConnectionPlanID?,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)? = nil
  ) throws {
    guard isConnected else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: NSURLErrorNotConnectedToInternet,
        userInfo: [NSLocalizedDescriptionKey: "Gallery bootstrap requires an open PTP session"]
      )
    }
    switch (operationTransport, connectedPurpose) {
    case (.cameraVendorLegacy, .gallery):
      let completionEvidence = try FujifilmGalleryBootstrapStrategyExecutor.execute(
        definition: definition,
        performCurrentLegacyReferenceAppGalleryMode: {
          try confirmCameraVendorLegacyReferenceAppGalleryMode()
        }
      )
      if let connectionPlanID {
        try progressHandler?(
          .gallerySessionPrepared,
          .gallerySessionPrepared(
            planID: connectionPlanID,
            strategy: definition.id
          )
        )
      }
      didConfirmGalleryMode = completionEvidence.satisfies(definition.completionPredicate)
      boundGalleryBootstrapDefinition = definition
      boundConnectionPlanID = connectionPlanID
    case (.cameraVendorLegacy, .reservedReceiveDiagnostic):
      try performCameraVendorReservedReceiveDiagnosticHandshake()
    case (.standardPtpIp, .gallery):
      try performStandardGalleryHandshake()
      didConfirmGalleryMode = true
      // Keep the selected bootstrap definition with the active physical
      // session. Download/catalog recovery must replay the same plan instead
      // of silently falling back to a different strategy.
      boundGalleryBootstrapDefinition = definition
      boundConnectionPlanID = connectionPlanID
    case (.standardPtpIp, .reservedReceiveDiagnostic):
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: Int(CameraVendorReferenceAppReservedReceiveProbePolicy.reservedReceiveClientState),
        userInfo: [NSLocalizedDescriptionKey: "Reserved Receive 诊断需要 CameraVendor legacy PTP 连接"]
      )
    }
    report("PTP 连接完成，purpose=\(connectedPurpose)")
    report("[OBS] PTP_HANDSHAKE_OK purpose=\(connectedPurpose)")
  }

  func interruptInFlightOperationForPriorityDownload() {
    guard CameraVendorThumbnailLoadPolicy.shouldInterruptInFlightRequestBeforeDownload else { return }
    guard isConnected else { return }
    priorityDownloadInterruptionGeneration += 1
    report("[OBS] PTP_PRIORITY_DOWNLOAD_INTERRUPT_IN_FLIGHT_REQUEST")
    guard CameraVendorThumbnailLoadPolicy.shouldClosePtpSocketForPriorityDownloadInterruption else {
      report("[OBS] PTP_PRIORITY_DOWNLOAD_SOCKET_CLOSE_SKIPPED")
      return
    }
    commandSocket.close()
    eventSocket.close()
    isConnected = false
    transferModeCoordinator.invalidate()
  }

  func invalidateInFlightOperationForPriorityDownload(reason: String) {
    guard isConnected else { return }
    priorityDownloadInterruptionGeneration += 1
    report("[OBS] PTP_PRIORITY_DOWNLOAD_INVALIDATE_IN_FLIGHT_REQUEST reason=\(reason)")
    commandSocket.close()
    eventSocket.close()
    isConnected = false
    transferModeCoordinator.invalidate()
  }

  func requestActiveDownloadCancellation(reason: String) {
    activeDownloadCancellation.request()
    report(
      "[OBS] PTP_ACTIVE_DOWNLOAD_SOFT_CANCELLATION_REQUESTED reason=\(reason)"
    )
  }

  func throwIfActiveDownloadCancelled(since generation: UInt64) throws {
    guard activeDownloadCancellation.wasRequested(since: generation) else { return }
    report("[OBS] PTP_ACTIVE_DOWNLOAD_SOFT_CANCELLED_AT_CHUNK_BOUNDARY")
    throw NSError(
      domain: NSURLErrorDomain,
      code: NSURLErrorCancelled,
      userInfo: [NSLocalizedDescriptionKey: "用户已终止当前下载"]
    )
  }

  func beginPriorityDownloadBatch(generation: UInt64) {
    report(
      "[OBS] PTP_PRIORITY_DOWNLOAD_BATCH_BEGIN " +
      "transferPurpose=\(transferModeCoordinator.currentPurpose.label) " +
      "session=\(debugPhysicalSessionLabel) generation=\(generation)"
    )
  }

  func finishPriorityDownloadBatchOnCommandLane() {
    guard isConnected else {
      transferModeCoordinator.invalidate()
      report("[OBS] PTP_PRIORITY_DOWNLOAD_BATCH_RESET_SKIPPED_DISCONNECTED")
      report("[OBS] PTP_PRIORITY_DOWNLOAD_BATCH_FINISH")
      return
    }
    do {
      _ = try resetTransferMode(reason: "priority-download-batch-finish")
    } catch {
      report(
        "[OBS] PTP_PRIORITY_DOWNLOAD_BATCH_MODE_RESET_FAILED " +
        "error=\(error.localizedDescription)"
      )
    }
    report("[OBS] PTP_PRIORITY_DOWNLOAD_BATCH_FINISH")
  }

  @discardableResult
  func prepareDownloadModeForPriorityBatch(
    _ mode: CameraVendorTransferDownloadMode,
    handle: UInt32,
    reason: String
  ) throws -> Bool {
    try prepareTransferMode(
      physicalPurpose(for: mode),
      handle: handle,
      reason: reason
    )
  }

  var recoveryContext: FujifilmPtpRecoveryContext? {
    guard let boundPtpInitDefinition, let boundNegotiationDefinition,
          let boundGalleryBootstrapDefinition else { return nil }
    return FujifilmPtpRecoveryContext(host: connectedHost, client: connectedClientName,
      purpose: connectedPurpose, diagnostics: diagnosticHandler, planID: boundConnectionPlanID,
      startup: boundPtpInitDefinition, negotiation: boundNegotiationDefinition,
      bootstrap: boundGalleryBootstrapDefinition,
      boundInterfaceName: boundNetworkInterface, expectedLocalIPv4: boundLocalIPv4)
  }

  func waitForCameraAccess() throws {
    let maxPolls = 40
    for i in 1...maxPolls {
      do {
        let stateData = try sendCommandForData(
          operationCode: UInt16(CameraVendorPtpOperationCode.getDevicePropValue),
          parameters: [CameraVendorDevicePropCode.cameraState]
        )
        if stateData.count >= 2 {
          let state = stateData.withUnsafeBytes { $0.load(as: UInt16.self).littleEndian }
          report("CameraState 轮询 #\(i): 0x\(String(state, radix: 16))")
          if state != 0 {
            report("相机已授权访问")
            return
          }
        }
      } catch {
        report("CameraState 轮询 #\(i) 失败: \(error.localizedDescription)")
      }
      Thread.sleep(forTimeInterval: 0.5)
    }
    throw NSError(
      domain: "FujifilmPtpWireTransport",
      code: 17,
      userInfo: [NSLocalizedDescriptionKey: "相机访问授权等待超时，已停止 PTP Gallery 主链"]
    )
  }

  func performInitHandshake(
    host: String,
    clientName: String,
    strategy: PtpInitStrategyDefinition,
    boundInterfaceName: String? = nil,
    expectedLocalIPv4: String? = nil,
    progressHandler: ((IOSCameraConnectionStep, IOSCameraConnectionStepEvidence) throws -> Void)? = nil
  ) throws -> (connectionNumber: UInt32, operationTransport: CameraVendorPtpOperationTransport) {
    let clientIP = getWifiIPv4Address()
    report("客户端 IP: \(clientIP ?? "nil")")
    report("PTP 客户端名称: \(clientName)")
    report("[OBS] PTP_INIT_CONTEXT clientIP=\(clientIP ?? "nil") clientName=\(clientName)")

    let attempts = CameraVendorOfficialGalleryPtpInitPolicy.initAttempts(
      packetVariants: strategy.packetVariants,
      clientName: clientName,
      clientIP: clientIP,
      timeout: strategy.retryTiming.perPacketAckTimeoutSeconds
    )

    var lastError: Error?
    for (index, attempt) in attempts.enumerated() {
      if index > 0, strategy.retryTiming.reconnectSocketBetweenPacketVariants {
        report("重新建立 PTP socket，尝试 \(attempt.name) INIT")
        commandSocket.close()
        try commandSocket.connect(
          host: host,
          port: CameraVendorPtpConstants.commandPort,
          timeout: CameraVendorPtpConnectionStartupPolicy.commandConnectTimeoutSeconds,
          diagnosticHandler: diagnosticHandler,
          networkServiceProfile: networkServiceProfile,
          socketBufferProfile: socketBufferProfile,
          tcpNoDelayPolicy: tcpNoDelayPolicy,
          boundInterfaceName: boundInterfaceName,
          expectedLocalIPv4: expectedLocalIPv4
        )
        report(
          "[OBS] PTP_TRANSPORT_RECONNECTED_FOR_INIT_VARIANT " +
          "variant=\(attempt.name) host=\(host) port=\(CameraVendorPtpConstants.commandPort)"
        )
      }

      do {
        let connectionNumber = try sendInitCommandRequest(
          packet: attempt.packet,
          variantName: attempt.name,
          timeout: attempt.timeout,
          ackParser: strategy.ackParser
        )
        return (connectionNumber, .cameraVendorLegacy)
      } catch {
        lastError = error
        report("\(attempt.name) INIT 未收到 ACK: \(error.localizedDescription)")
      }
    }

    throw lastError ?? NSError(
      domain: "FujifilmPtpWireTransport",
      code: 2,
      userInfo: [NSLocalizedDescriptionKey: "PTP 初始化失败"]
    )
  }

  func sendInitCommandRequest(
    packet: Data,
    variantName: String,
    timeout: TimeInterval,
    ackParser: PtpInitAckParserID = .currentLegacyTypeAndConnectionNumber
  ) throws -> UInt32 {
    report("发送 \(variantName) PTP INIT_COMMAND_REQUEST (\(packet.count) bytes)")
    report(
      "[OBS] PTP_INIT_REQUEST direction=appToCamera variant=\(variantName) " +
      CameraDiagnosticPayloadSummary.controlSignal(
        name: "packet",
        direction: .appToCamera,
        data: packet
      )
    )
    try commandSocket.write(packet)
    Thread.sleep(forTimeInterval: 0.05)
    report("等待 \(variantName) PTP INIT_COMMAND_ACK (超时 \(Int(timeout))s)")
    let initAck = try readPacket(from: commandSocket, timeout: timeout)
    report(
      "[OBS] PTP_INIT_ACK_PACKET direction=cameraToApp variant=\(variantName) type=\(initAck.type) " +
      CameraDiagnosticPayloadSummary.controlSignal(
        name: "payload",
        direction: .cameraToApp,
        data: initAck.payload
      )
    )
    switch ackParser {
    case .currentLegacyTypeAndConnectionNumber:
      break
    }
    if initAck.type == CameraVendorPtpPacketType.initFail {
      let reason = initAck.payload.count >= 4
        ? "0x\(String(initAck.payload.withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }, radix: 16))"
        : "unknown"
      throw NSError(domain: "FujifilmPtpWireTransport", code: 1, userInfo: [
        NSLocalizedDescriptionKey: "相机拒绝连接 (InitFail reason=\(reason))。可能需要在相机上选择「更改」以接受新客户端。"
      ])
    }
    guard initAck.type == CameraVendorPtpPacketType.initCommandAck else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 1, userInfo: [
        NSLocalizedDescriptionKey: "相机返回未知包类型 \(initAck.type)，期望 InitCommandAck"
      ])
    }
    guard initAck.payload.count >= 4 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 2, userInfo: [NSLocalizedDescriptionKey: "PTP 初始化 ACK 长度异常"])
    }
    return initAck.payload.withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }
  }


  func withSerializedCommand<T>(_ body: () throws -> T) rethrows -> T {
    guard CameraVendorPtpCommandSerializationPolicy.shouldSerializeCommandSocketAccess else {
      return try body()
    }
    commandLock.lock()
    defer { commandLock.unlock() }
    return try body()
  }

  /// Serializes lifecycle-sensitive gallery mutations with disconnect. The
  /// lock remains owned by the wire transport even though gallery protocol
  /// operations live in a separate adapter.
  func withLifecycleLock<T>(_ body: () throws -> T) rethrows -> T {
    lifecycleLock.lock()
    defer { lifecycleLock.unlock() }
    return try body()
  }

  func disconnect() {
    lifecycleLock.lock()
    if isConnected {
      do {
        try cameraVendorRestoreGalleryFilter()
      } catch {
        report("[OBS] PTP_GALLERY_RESTORE_ON_CLOSE_FAILED error=\(error.localizedDescription)")
      }
      do {
        let response = try sendCommand(operationCode: UInt16(CameraVendorPtpOperationCode.closeSession))
        report("[OBS] PTP_CLOSE_SESSION result=ok transaction=\(response.transactionID)")
      } catch {
        report("[OBS] PTP_CLOSE_SESSION result=failed error=\(error.localizedDescription)")
      }
    } else {
      report("[OBS] PTP_CLOSE_SESSION result=skipped reason=disconnected")
    }
    commandSocket.close()
    eventSocket.close()
    isConnected = false
    didConfirmGalleryMode = false
    transferModeCoordinator.invalidate()
    gallerySearchMode = nil
    galleryCapabilities = GalleryCapabilities()
    initialGalleryD222Count = nil
    attemptedGalleryDescriptor = false
    lastKnownGoodGallerySlot = nil
    galleryContextInvalidated = false
    hasChangedGalleryScope = false
    diagnosticHandler = nil
    lifecycleLock.unlock()
  }

  func keepAlive(readTimeout: TimeInterval = 3) throws {
    guard isConnected else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: NSURLErrorNotConnectedToInternet,
        userInfo: [NSLocalizedDescriptionKey: "PTP session is not connected"]
      )
    }
    _ = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.getDevicePropValue),
      parameters: [CameraVendorDevicePropCode.referenceAppGalleryObjectContext],
      readTimeout: readTimeout
    )
  }

  func sendCommand(operationCode: UInt16, parameters: [UInt32] = []) throws -> CameraVendorOperationResponse {
    let response = try sendCommandCapturingResponse(
      operationCode: operationCode,
      parameters: parameters
    )
    try CameraVendorPtpResponsePolicy.validateOK(
      responseCode: response.responseCode,
      operationName: "PTP command"
    )
    return response
  }

  func sendCommandCapturingResponse(
    operationCode: UInt16,
    parameters: [UInt32] = []
  ) throws -> CameraVendorOperationResponse {
    try withSerializedCommand {
      transactionID += 1
      let packet: Data
      switch operationTransport {
      case .standardPtpIp:
        packet = CameraVendorPtpPacketBuilder.buildOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters
        )
      case .cameraVendorLegacy:
        packet = CameraVendorPtpPacketBuilder.buildCameraVendorLegacyOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters
        )
      }
      reportPtpCommandSend(
        operationCode: operationCode,
        parameters: parameters,
        transactionID: transactionID,
        packet: packet
      )
      try commandSocket.write(packet)
      let isClosing = operationCode == UInt16(CameraVendorPtpOperationCode.closeSession)
      let response = try readCameraVendorOperationResponse(
        validatesOK: false, timeout: isClosing ? 2 : 15,
        expectedTransactionID: transactionID
      )
      try CameraVendorPtpResponsePolicy.validateTransactionID(
        response: response.transactionID,
        expected: transactionID
      )
      reportPtpCommandResponse(operationCode: operationCode, response: response)
      return response
    }
  }

  func sendCommandWithData(
    operationCode: UInt16,
    parameters: [UInt32] = [],
    data: Data
  ) throws -> CameraVendorOperationResponse {
    try withSerializedCommand {
      transactionID += 1
      let commandPacket: Data
      let dataPacket: Data
      switch operationTransport {
      case .standardPtpIp:
        commandPacket = CameraVendorPtpPacketBuilder.buildOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters,
          dataPhase: 2
        )
        dataPacket = CameraVendorPtpPacketBuilder.buildCameraVendorDataOutRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          data: data
        )
      case .cameraVendorLegacy:
        commandPacket = CameraVendorPtpPacketBuilder.buildCameraVendorLegacyOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters
        )
        dataPacket = CameraVendorPtpPacketBuilder.buildCameraVendorLegacyDataOutRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          data: data
        )
      }
      reportPtpCommandSend(
        operationCode: operationCode,
        parameters: parameters,
        transactionID: transactionID,
        packet: commandPacket
      )
      report(
        "[OBS] PTP_DATA_OUT_SEND direction=appToCamera operation=0x\(String(format: "%04X", operationCode)) " +
        "transaction=\(transactionID) " +
        CameraDiagnosticPayloadSummary.controlSignal(
          name: "packet",
          direction: .appToCamera,
          data: dataPacket
        )
      )
      try commandSocket.write(commandPacket)
      try commandSocket.write(dataPacket)
      let response = try readCameraVendorOperationResponse(
        validatesOK: !validatesGalleryWrites,
        expectedTransactionID: transactionID
      )
      if validatesGalleryWrites {
        try CameraVendorPtpResponsePolicy.validateTransactionID(
          response: response.transactionID, expected: transactionID
        )
        try CameraVendorPtpResponsePolicy.validateOK(
          responseCode: response.responseCode, operationName: "PTP command",
          operationCode: operationCode, transactionID: response.transactionID
        )
      }
      reportPtpCommandResponse(operationCode: operationCode, response: response)
      return response
    }
  }

  struct CameraVendorFileCommandResult {
    let byteCount: Int
    let prefix: Data
    let requestToFirstByteMs: Int
    let socketReceiveMs: Int
    let fileWriteMs: Int
  }

  func sendOriginalReadImageRequest(
    transactionID: UInt32,
    handle: UInt32,
    offset: UInt64,
    size: UInt32
  ) throws {
    let parameters = CameraVendorPartialObjectRequestPolicy.standardPartialObjectParameters(
      handle: handle,
      offset: offset,
      size: size
    )
    let request: Data
    switch operationTransport {
    case .standardPtpIp:
      request = CameraVendorPtpPacketBuilder.buildOperationRequest(
        operationCode: UInt16(CameraVendorPtpOperationCode.getPartialObject),
        transactionID: transactionID,
        parameters: parameters
      )
    case .cameraVendorLegacy:
      request = CameraVendorPtpPacketBuilder.buildCameraVendorLegacyOperationRequest(
        operationCode: UInt16(CameraVendorPtpOperationCode.getPartialObject),
        transactionID: transactionID,
        parameters: parameters
      )
    }
    try commandSocket.write(request)
  }

  func receiveOriginalReadImagePayloadAndResponse(
    transactionID: UInt32,
    expectedMaximum: Int,
    fileHandle: FileHandle,
    readTimeout: TimeInterval
  ) throws -> CameraVendorOriginalReadImageTransactionResult {
    switch operationTransport {
    case .standardPtpIp:
      var totalBytes = 0
      var prefix = Data()
      while true {
        let packet = try readPacket(from: commandSocket, timeout: readTimeout)
        switch packet.type {
        case CameraVendorPtpPacketType.startDataPacket:
          continue
        case CameraVendorPtpPacketType.dataPacket:
          try fileHandle.write(contentsOf: packet.payload)
          totalBytes += packet.payload.count
          if prefix.count < 64 {
            prefix.append(packet.payload.prefix(64 - prefix.count))
          }
        case CameraVendorPtpPacketType.endDataPacket:
          let data = packet.payload.count > 4 ? Data(packet.payload.dropFirst(4)) : Data()
          try fileHandle.write(contentsOf: data)
          totalBytes += data.count
          if prefix.count < 64 {
            prefix.append(data.prefix(64 - prefix.count))
          }
        case CameraVendorPtpPacketType.operationResponse:
          guard totalBytes <= expectedMaximum else {
            throw NSError(
              domain: "FujifilmPtpWireTransport",
              code: 13,
              userInfo: [NSLocalizedDescriptionKey: "原图 ReadImage 返回超过请求上限的数据"]
            )
          }
          let response = try parseOperationResponsePayload(packet.payload)
          return CameraVendorOriginalReadImageTransactionResult(
            byteCount: totalBytes,
            prefix: prefix,
            requestToFirstByteMs: 0,
            socketReceiveMs: 0,
            fileWriteMs: 0,
            receiveCadence: CameraVendorPtpReceiveCadenceSummary(),
            responseCode: response.responseCode,
            responseTransactionID: response.transactionID
          )
        default:
          throw NSError(domain: "FujifilmPtpWireTransport", code: 11, userInfo: [
            NSLocalizedDescriptionKey: "原图 ReadImage 收到未知 PTP 包类型 \(packet.type)",
          ])
        }
      }

    case .cameraVendorLegacy:
      var totalBytes = 0
      var prefix = Data()
      var requestToFirstByteMs = 0
      var socketReceiveMs = 0
      var fileWriteMs = 0
      var receiveCadence = CameraVendorPtpReceiveCadenceSummary()
      while true {
        let packet = try readCameraVendorLegacyFilePacket(
          from: commandSocket,
          fileHandle: fileHandle,
          timeout: readTimeout,
          prefixByteCount: max(0, 64 - prefix.count),
          transactionID: transactionID
        )
        totalBytes += packet.byteCount
        if packet.byteCount > 0 {
          requestToFirstByteMs += packet.requestToFirstByteMs
          socketReceiveMs += packet.socketReceiveMs
          fileWriteMs += packet.fileWriteMs
          receiveCadence.merge(packet.receiveCadence)
        }
        if prefix.count < 64 {
          prefix.append(packet.prefix.prefix(64 - prefix.count))
        }
        guard let controlPacket = packet.controlPacket else { continue }
        guard controlPacket.type == CameraVendorPtpPacketType.operationResponse else {
          throw NSError(domain: "FujifilmPtpWireTransport", code: 11, userInfo: [
            NSLocalizedDescriptionKey: "原图 ReadImage 收到未知 CameraVendor PTP 包类型 \(controlPacket.type)",
          ])
        }
        guard totalBytes <= expectedMaximum else {
          throw NSError(
            domain: "FujifilmPtpWireTransport",
            code: 13,
            userInfo: [NSLocalizedDescriptionKey: "原图 ReadImage 返回超过请求上限的数据"]
          )
        }
        let response = try parseOperationResponsePayload(controlPacket.payload)
        return CameraVendorOriginalReadImageTransactionResult(
          byteCount: totalBytes,
          prefix: prefix,
          requestToFirstByteMs: requestToFirstByteMs,
          socketReceiveMs: socketReceiveMs,
          fileWriteMs: fileWriteMs,
          receiveCadence: receiveCadence,
          responseCode: response.responseCode,
          responseTransactionID: response.transactionID
        )
      }
    }
  }

  func sendCommandForFileData(
    operationCode: UInt16,
    parameters: [UInt32],
    fileHandle: FileHandle,
    readTimeout: TimeInterval
  ) throws -> CameraVendorFileCommandResult {
    try withSerializedCommand {
      transactionID += 1
      let request: Data
      switch operationTransport {
      case .standardPtpIp:
        request = CameraVendorPtpPacketBuilder.buildOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters
        )
      case .cameraVendorLegacy:
        request = CameraVendorPtpPacketBuilder.buildCameraVendorLegacyOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters
        )
      }
      reportPtpCommandSend(
        operationCode: operationCode,
        parameters: parameters,
        transactionID: transactionID,
        packet: request
      )
      try commandSocket.write(request)

      switch operationTransport {
      case .standardPtpIp:
        // Current Fujifilm transfer sessions use the legacy reader below. Keep
        // standard PTP/IP behavior intact until it has matching wire fixtures.
        var totalBytes = 0
        var prefix = Data()
        while true {
          let packet = try readPacket(from: commandSocket, timeout: readTimeout)
          switch packet.type {
          case CameraVendorPtpPacketType.startDataPacket:
            continue
          case CameraVendorPtpPacketType.dataPacket:
            try fileHandle.write(contentsOf: packet.payload)
            totalBytes += packet.payload.count
            if prefix.count < 64 {
              prefix.append(packet.payload.prefix(64 - prefix.count))
            }
          case CameraVendorPtpPacketType.endDataPacket:
            let data = packet.payload.count > 4 ? Data(packet.payload.dropFirst(4)) : Data()
            try fileHandle.write(contentsOf: data)
            totalBytes += data.count
            if prefix.count < 64 {
              prefix.append(data.prefix(64 - prefix.count))
            }
          case CameraVendorPtpPacketType.operationResponse:
            let response = try parseOperationResponsePayload(packet.payload)
            reportPtpCommandResponse(operationCode: operationCode, response: response)
            try CameraVendorPtpResponsePolicy.validateTransactionID(
              response: response.transactionID,
              expected: transactionID
            )
            try CameraVendorPtpResponsePolicy.validateOK(
              responseCode: response.responseCode,
              operationName: String(format: "PTP operation 0x%04X", operationCode)
            )
            return CameraVendorFileCommandResult(
              byteCount: totalBytes,
              prefix: prefix,
              requestToFirstByteMs: 0,
              socketReceiveMs: 0,
              fileWriteMs: 0
            )
          default:
            throw NSError(domain: "FujifilmPtpWireTransport", code: 11, userInfo: [
              NSLocalizedDescriptionKey: "读取文件数据时收到未知 PTP 包类型 \(packet.type)",
            ])
          }
        }

      case .cameraVendorLegacy:
        var totalBytes = 0
        var prefix = Data()
        var requestToFirstByteMs = 0
        var socketReceiveMs = 0
        var fileWriteMs = 0
        while true {
          let packet = try readCameraVendorLegacyFilePacket(
            from: commandSocket,
            fileHandle: fileHandle,
            timeout: readTimeout,
            prefixByteCount: max(0, 64 - prefix.count)
          )
          totalBytes += packet.byteCount
          if packet.byteCount > 0 {
            requestToFirstByteMs += packet.requestToFirstByteMs
            socketReceiveMs += packet.socketReceiveMs
            fileWriteMs += packet.fileWriteMs
          }
          if prefix.count < 64 {
            prefix.append(packet.prefix.prefix(64 - prefix.count))
          }
          guard let controlPacket = packet.controlPacket else { continue }
          switch controlPacket.type {
          case CameraVendorPtpPacketType.startDataPacket:
            continue
          case CameraVendorPtpPacketType.operationResponse:
            let response = try parseOperationResponsePayload(controlPacket.payload)
            reportPtpCommandResponse(operationCode: operationCode, response: response)
            try CameraVendorPtpResponsePolicy.validateTransactionID(
              response: response.transactionID,
              expected: transactionID
            )
            try CameraVendorPtpResponsePolicy.validateOK(
              responseCode: response.responseCode,
              operationName: String(format: "PTP operation 0x%04X", operationCode)
            )
            return CameraVendorFileCommandResult(
              byteCount: totalBytes,
              prefix: prefix,
              requestToFirstByteMs: requestToFirstByteMs,
              socketReceiveMs: socketReceiveMs,
              fileWriteMs: fileWriteMs
            )
          default:
            throw NSError(domain: "FujifilmPtpWireTransport", code: 11, userInfo: [
              NSLocalizedDescriptionKey: "读取文件数据时收到未知 PTP 包类型 \(controlPacket.type)",
            ])
          }
        }
      }
    }
  }

  func sendCommandForData(
    operationCode: UInt16,
    parameters: [UInt32] = [],
    readTimeout: TimeInterval = 15,
    timingHandler: ((CameraVendorDataCommandTiming, Int) -> Void)? = nil
  ) throws -> Data {
    try withSerializedCommand {
      let commandStartedAt = Date()
      var firstByteAt: Date?
      var dataCompleteAt: Date?
      let firstByteHandler = {
        if firstByteAt == nil {
          firstByteAt = Date()
        }
      }
      transactionID += 1
      let request: Data
      switch operationTransport {
      case .standardPtpIp:
        request = CameraVendorPtpPacketBuilder.buildOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters
        )
      case .cameraVendorLegacy:
        request = CameraVendorPtpPacketBuilder.buildCameraVendorLegacyOperationRequest(
          operationCode: operationCode,
          transactionID: transactionID,
          parameters: parameters
        )
      }
      reportPtpCommandSend(
        operationCode: operationCode,
        parameters: parameters,
        transactionID: transactionID,
        packet: request
      )
      try commandSocket.write(request)

      var received = Data()
      while true {
        let packet = try readOperationPacket(
          timeout: readTimeout,
          firstByteHandler: firstByteHandler
        )
        switch packet.type {
        case CameraVendorPtpPacketType.startDataPacket:
          report("收到 StartDataPacket (\(packet.payload.count) bytes)")
        case CameraVendorPtpPacketType.dataPacket:
          received.append(packet.payload)
          dataCompleteAt = Date()
          report("收到数据包 type=\(packet.type), 当前数据大小=\(received.count)")
        case CameraVendorPtpPacketType.endDataPacket:
          if packet.payload.count > 4 {
            received.append(packet.payload.dropFirst(4))
          }
          dataCompleteAt = Date()
          report("收到数据包 type=\(packet.type), 当前数据大小=\(received.count)")
        case CameraVendorPtpPacketType.operationResponse:
          let response = try parseOperationResponsePayload(packet.payload)
          reportPtpCommandResponse(operationCode: operationCode, response: response)
          report("操作响应: responseCode=0x\(String(response.responseCode, radix: 16)), 总数据大小=\(received.count)")
          try CameraVendorPtpResponsePolicy.validateTransactionID(
            response: response.transactionID,
            expected: transactionID
          )
          try CameraVendorPtpResponsePolicy.validateOK(
            responseCode: response.responseCode,
            operationName: String(format: "PTP operation 0x%04X", operationCode),
            operationCode: operationCode,
            transactionID: response.transactionID
          )
          let responseCompleteAt = Date()
          if let timingHandler {
            let firstByte = firstByteAt ?? responseCompleteAt
            let dataComplete = dataCompleteAt ?? responseCompleteAt
            timingHandler(
              CameraVendorDataCommandTiming(
                requestToFirstByteMs: Int(firstByte.timeIntervalSince(commandStartedAt) * 1000),
                dataCompleteMs: Int(dataComplete.timeIntervalSince(commandStartedAt) * 1000),
                responseCompleteMs: Int(responseCompleteAt.timeIntervalSince(commandStartedAt) * 1000),
                totalMs: Int(responseCompleteAt.timeIntervalSince(commandStartedAt) * 1000)
              ),
              received.count
            )
          }
          return received
        default:
          throw NSError(domain: "FujifilmPtpWireTransport", code: 11, userInfo: [
            NSLocalizedDescriptionKey: "读取数据时收到未知 PTP 包类型 \(packet.type)"
          ])
        }
      }
    }
  }

  func sendCommandForDataWithTiming(
    operationCode: UInt16,
    parameters: [UInt32] = [],
    readTimeout: TimeInterval = 15
  ) throws -> (data: Data, timing: CameraVendorDataCommandTiming) {
    var capturedTiming: CameraVendorDataCommandTiming?
    let data = try sendCommandForData(
      operationCode: operationCode,
      parameters: parameters,
      readTimeout: readTimeout,
      timingHandler: { timing, _ in
        capturedTiming = timing
      }
    )
    guard let capturedTiming else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: NSURLErrorCannotParseResponse,
        userInfo: [NSLocalizedDescriptionKey: "未取得 CameraVendor 命令阶段计时"]
      )
    }
    return (data, capturedTiming)
  }

  func readCameraVendorOperationResponse(
    validatesOK: Bool = true,
    timeout: TimeInterval = 15,
    expectedTransactionID: UInt32? = nil
  ) throws -> CameraVendorOperationResponse {
    let packet = try readOperationPacket(timeout: timeout)
    guard packet.type == CameraVendorPtpPacketType.operationResponse else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 10, userInfo: [
        NSLocalizedDescriptionKey: "收到未知 PTP 包类型 \(packet.type)，期望 OperationResponse"
      ])
    }
    let response = try parseOperationResponsePayload(packet.payload)
    report("CameraVendor 操作响应: responseCode=0x\(String(response.responseCode, radix: 16)) txnID=\(response.transactionID)")
    if let expectedTransactionID {
      try CameraVendorPtpResponsePolicy.validateTransactionID(
        response: response.transactionID,
        expected: expectedTransactionID
      )
    }
    if validatesOK {
      try CameraVendorPtpResponsePolicy.validateOK(
        responseCode: response.responseCode,
        operationName: "PTP command"
      )
    }
    return response
  }

  func reportPtpCommandSend(
    operationCode: UInt16,
    parameters: [UInt32],
    transactionID: UInt32,
    packet: Data
  ) {
    let parameterText = parameters.isEmpty
      ? "none"
      : parameters.map { String(format: "0x%08X", $0) }.joined(separator: ",")
    report(
      "[OBS] PTP_COMMAND_SEND direction=appToCamera " +
      "operation=0x\(String(format: "%04X", operationCode)) " +
      "transaction=\(transactionID) parameters=\(parameterText) " +
      CameraDiagnosticPayloadSummary.controlSignal(
        name: "packet",
        direction: .appToCamera,
        data: packet
      )
    )
  }

  func reportPtpCommandResponse(
    operationCode: UInt16,
    response: CameraVendorOperationResponse
  ) {
    let parameterText = response.params.isEmpty
      ? "none"
      : response.params.map { String(format: "0x%08X", $0) }.joined(separator: ",")
    report(
      "[OBS] PTP_COMMAND_RESPONSE direction=cameraToApp " +
      "operation=0x\(String(format: "%04X", operationCode)) " +
      "transaction=\(response.transactionID) response=0x\(String(format: "%04X", response.responseCode)) " +
      "parameters=\(parameterText)"
    )
  }

  func readOperationPacket(
    timeout: TimeInterval = 10,
    firstByteHandler: (() -> Void)? = nil
  ) throws -> CameraVendorPtpPacket {
    switch operationTransport {
    case .standardPtpIp:
      return try readPacket(
        from: commandSocket,
        timeout: timeout,
        firstByteHandler: firstByteHandler
      )
    case .cameraVendorLegacy:
      return try readCameraVendorLegacyPacket(
        from: commandSocket,
        timeout: timeout,
        firstByteHandler: firstByteHandler
      )
    }
  }

  func parseOperationResponsePayload(_ payload: Data) throws -> CameraVendorOperationResponse {
    guard payload.count >= 6 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 10, userInfo: [
        NSLocalizedDescriptionKey: "CameraVendor 操作响应太短: \(payload.count) bytes"
      ])
    }
    let responseCode = payload.subdata(in: 0..<2).withUnsafeBytes { $0.load(as: UInt16.self).littleEndian }
    let txnID = payload.subdata(in: 2..<6).withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }
    let params = payload.count > 6 ? payload.subdata(in: 6..<payload.count) : Data()
    return CameraVendorOperationResponse(dataPhase: 0, responseCode: responseCode, transactionID: txnID, params: params)
  }

  /// Read a CameraVendor legacy packet with [4 length] followed by a 2-byte packet kind.
  func readCameraVendorLegacyPacket(
    from socket: CameraVendorPtpSocket,
    timeout: TimeInterval = 10,
    firstByteHandler: (() -> Void)? = nil
  ) throws -> CameraVendorPtpPacket {
    report("等待 CameraVendor legacy PTP 包头")
    let headerStartedAt = Date()
    let header = try socket.readExactly(
      4,
      timeout: timeout,
      firstByteHandler: firstByteHandler
    )
    let headerMs = Int(Date().timeIntervalSince(headerStartedAt) * 1000)
    guard header.count == 4 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "CameraVendor legacy PTP 包头读取失败"])
    }
    let length = header.withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }
    guard length >= 6 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "CameraVendor legacy PTP 包长度异常 \(length)"])
    }
    let payloadLength = Int(length) - 4
    let payloadStartedAt = Date()
    let progressEveryBytes = CameraVendorPtpSocketReadDiagnosticPolicy.shouldReportProgress(totalBytes: payloadLength)
      ? CameraVendorPtpSocketReadDiagnosticPolicy.progressIntervalBytes
      : nil
    let payload = try socket.readExactly(
      payloadLength,
      timeout: timeout,
      progressEveryBytes: progressEveryBytes,
      firstByteHandler: firstByteHandler
    ) { [weak self] bytesRead, totalBytes, elapsedMs in
      self?.report(
        "[OBS] PTP_SOCKET_PAYLOAD_PROGRESS transport=legacy " +
        "bytesRead=\(bytesRead) totalBytes=\(totalBytes) payloadMs=\(elapsedMs)"
      )
    }
    let payloadMs = Int(Date().timeIntervalSince(payloadStartedAt) * 1000)
    guard payload.count >= 2 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "CameraVendor legacy PTP 包内容为空"])
    }
    let kind = payload.subdata(in: 0..<2).withUnsafeBytes { $0.load(as: UInt16.self).littleEndian }
    let body = payload.subdata(in: 2..<payload.count)
    report("收到 CameraVendor legacy PTP 包 kind=\(kind) length=\(length)")
    if CameraVendorPtpSocketReadDiagnosticPolicy.shouldReportProgress(totalBytes: payloadLength) {
      report(
        "[OBS] PTP_SOCKET_PACKET_READ transport=legacy kind=\(kind) " +
        "length=\(length) headerMs=\(headerMs) payloadMs=\(payloadMs)"
      )
    }
    switch CameraVendorLegacyPacketMapper.packetType(forKind: kind) {
    case CameraVendorPtpPacketType.dataPacket:
      guard body.count >= 6 else {
        throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "CameraVendor legacy Data 包太短: \(body.count) bytes"])
      }
      return CameraVendorPtpPacket(type: CameraVendorPtpPacketType.dataPacket, payload: body.dropFirst(6))
    case CameraVendorPtpPacketType.operationResponse:
      return CameraVendorPtpPacket(
        type: CameraVendorPtpPacketType.operationResponse,
        payload: CameraVendorLegacyPacketMapper.operationResponsePayload(forKind: kind, body: body)
      )
    default:
      return CameraVendorPtpPacket(type: Int(kind), payload: body)
    }
  }

  func readCameraVendorLegacyFilePacket(
    from socket: CameraVendorPtpSocket,
    fileHandle: FileHandle,
    timeout: TimeInterval,
    prefixByteCount: Int,
    transactionID: UInt32? = nil
  ) throws -> (
    controlPacket: CameraVendorPtpPacket?,
    byteCount: Int,
    prefix: Data,
    requestToFirstByteMs: Int,
    socketReceiveMs: Int,
    fileWriteMs: Int,
    receiveCadence: CameraVendorPtpReceiveCadenceSummary
  ) {
    let transactionLabel = transactionID.map(String.init) ?? "none"
    let requestWaitStartedAt = Date()
    report("[OBS] PTP_ORIGINAL_LEGACY_HEADER_WAIT transaction=\(transactionLabel)")
    let header = try socket.readExactly(4, timeout: timeout)
    guard header.count == 4 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "CameraVendor legacy PTP 包头读取失败"])
    }
    let length = header.withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }
    report(
      "[OBS] PTP_ORIGINAL_LEGACY_HEADER_RECEIVED " +
      "transaction=\(transactionLabel) length=\(length)"
    )
    guard length >= 6 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "CameraVendor legacy PTP 包长度异常 \(length)"])
    }
    let payloadLength = Int(length) - 4
    let kindData = try socket.readExactly(2, timeout: timeout)
    let kind = kindData.withUnsafeBytes { $0.load(as: UInt16.self).littleEndian }

    if CameraVendorLegacyPacketMapper.packetType(forKind: kind) == CameraVendorPtpPacketType.dataPacket {
      guard payloadLength >= 8 else {
        throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "CameraVendor legacy Data 包太短: \(payloadLength)"])
      }
      _ = try socket.readExactly(6, timeout: timeout)
      let requestToFirstByteMs = Int(Date().timeIntervalSince(requestWaitStartedAt) * 1000)
      report(
        "[OBS] PTP_ORIGINAL_LEGACY_PAYLOAD_BEGIN " +
        "transaction=\(transactionLabel) bytes=\(payloadLength - 8)"
      )
      let result = try socket.readExactlyToFile(
        payloadLength - 8,
        fileHandle: fileHandle,
        timeout: timeout,
        prefixByteCount: prefixByteCount
      )
      report(
        "[OBS] PTP_ORIGINAL_LEGACY_PAYLOAD_END " +
        "transaction=\(transactionLabel) bytes=\(result.byteCount)"
      )
      return (
        nil,
        result.byteCount,
        result.prefix,
        requestToFirstByteMs,
        result.socketReceiveMs,
        result.fileWriteMs,
        result.receiveCadence
      )
    }

    let body = try socket.readExactly(
      payloadLength - 2,
      timeout: timeout
    )
    switch CameraVendorLegacyPacketMapper.packetType(forKind: kind) {
    case CameraVendorPtpPacketType.operationResponse:
      return (
        CameraVendorPtpPacket(
          type: CameraVendorPtpPacketType.operationResponse,
          payload: CameraVendorLegacyPacketMapper.operationResponsePayload(forKind: kind, body: body)
        ),
        0,
        Data(),
        0,
        0,
        0,
        CameraVendorPtpReceiveCadenceSummary()
      )
    default:
      return (
        CameraVendorPtpPacket(type: Int(kind), payload: body),
        0,
        Data(),
        0,
        0,
        0,
        CameraVendorPtpReceiveCadenceSummary()
      )
    }
  }

  /// Read a standard PTP/IP packet with [4 length][4 type] header.
  func readPacket(
    from socket: CameraVendorPtpSocket,
    timeout: TimeInterval = 10,
    firstByteHandler: (() -> Void)? = nil
  ) throws -> CameraVendorPtpPacket {
    report("等待 PTP 包头")
    let headerStartedAt = Date()
    let header = try socket.readExactly(
      8,
      timeout: timeout,
      firstByteHandler: firstByteHandler
    )
    let headerMs = Int(Date().timeIntervalSince(headerStartedAt) * 1000)
    guard header.count == 8 else {
      throw NSError(domain: "FujifilmPtpWireTransport", code: 5, userInfo: [NSLocalizedDescriptionKey: "PTP 包头读取失败"])
    }
    let length = header.subdata(in: 0..<4).withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }
    let type = header.subdata(in: 4..<8).withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }
    let payloadLength = Int(length) - 8
    let payloadStartedAt = Date()
    let progressEveryBytes = CameraVendorPtpSocketReadDiagnosticPolicy.shouldReportProgress(totalBytes: payloadLength)
      ? CameraVendorPtpSocketReadDiagnosticPolicy.progressIntervalBytes
      : nil
    let payload = payloadLength > 0
      ? try socket.readExactly(
        payloadLength,
        timeout: timeout,
        progressEveryBytes: progressEveryBytes,
        firstByteHandler: firstByteHandler
      ) { [weak self] bytesRead, totalBytes, elapsedMs in
        self?.report(
          "[OBS] PTP_SOCKET_PAYLOAD_PROGRESS transport=standard " +
          "bytesRead=\(bytesRead) totalBytes=\(totalBytes) payloadMs=\(elapsedMs)"
        )
      }
      : Data()
    let payloadMs = Int(Date().timeIntervalSince(payloadStartedAt) * 1000)
    report("收到 PTP 包 type=\(type) length=\(length)")
    if CameraVendorPtpSocketReadDiagnosticPolicy.shouldReportProgress(totalBytes: payloadLength) {
      report(
        "[OBS] PTP_SOCKET_PACKET_READ transport=standard type=\(type) " +
        "length=\(length) headerMs=\(headerMs) payloadMs=\(payloadMs)"
      )
    }
    return CameraVendorPtpPacket(type: Int(type), payload: payload)
  }

  func report(_ message: String) {
    guard CameraVendorPtpDiagnosticLogPolicy.shouldEmit(message) else { return }
    if let diagnosticHandler {
      diagnosticHandler(message)
    } else {
      CameraVendorGalleryDiagnostics.log(message)
    }
  }
}
