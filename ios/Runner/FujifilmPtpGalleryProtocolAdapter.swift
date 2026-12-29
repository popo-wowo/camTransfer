import Foundation

extension FujifilmPtpWireTransport {
  func performStandardGalleryHandshake() throws {
    // Wait for camera to be ready (poll CameraState 0xDF00).
    // On first connection, user may need to press OK on camera screen.
    report("等待相机就绪 (轮询 CameraState 0xDF00)")
    try waitForCameraAccess()

    // Set InitSequence (0xDF01 = 0x00000005) — matches Go reference implementation.
    // This is the handshake value that tells the camera we're a valid client.
    report("设置 InitSequence (0xDF01 = 0x00000005)")
    var initSeqData = Data()
    let initSeqValue = UInt32(5).littleEndian
    withUnsafeBytes(of: initSeqValue) { initSeqData.append(contentsOf: $0) }
    _ = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [CameraVendorDevicePropCode.initSequence],
      data: initSeqData
    )
    report("InitSequence 已设置")

    // Read and echo back app version (required handshake step)
    report("读取 CameraVendor AppVersion (0xDF24)")
    let appVersionData = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.getDevicePropValue),
      parameters: [CameraVendorDevicePropCode.appVersion]
    )
    report("收到 AppVersion 数据 (\(appVersionData.count) bytes): \(appVersionData.map { String(format: "%02x", $0) }.joined(separator: " "))")

    report("回写 CameraVendor AppVersion")
    _ = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [CameraVendorDevicePropCode.appVersion],
      data: appVersionData
    )
    report("CameraVendor AppVersion 已确认")

    // Set InitSequence to gallery/transfer mode (0xDF01 = 0x00000002 = VIEW_ALL_IMGS)
    // This tells the camera we want to browse and transfer photos.
    // (InitiateOpenCapture 0x101C is for remote shooting mode, not gallery.)
    report("设置图库浏览模式 (0xDF01 = 0x00000002)")
    var modeData = Data()
    let modeValue = UInt32(2).littleEndian
    withUnsafeBytes(of: modeValue) { modeData.append(contentsOf: $0) }
    _ = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [CameraVendorDevicePropCode.initSequence],
      data: modeData
    )
    report("图库浏览模式已设置")

    // Reset D226/D227 from any previous abnormal exit (crash, user kill, etc.)
    // so the camera doesn't remain in forced-compression transfer mode.
    try resetCameraVendorCompressionMode()
  }

  func confirmCameraVendorLegacyReferenceAppGalleryMode() throws {
    report("确认 CameraVendor/ReferenceApp legacy 相册模式")

    let factoryContext = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
      name: "CameraVendor/ReferenceApp factory D212 #1 (38 bytes)"
    )
    initialGalleryD222Count = CameraVendorPtpDataParser.galleryObjectCountEvent(in: factoryContext)
    report(
      "[OBS] PTP_FACTORY_D212_1 bytes=\(factoryContext.count) " +
      "hex=\(factoryContext.map { String(format: "%02x", $0) }.joined())"
    )

    try setCameraVendorReferenceAppClientState(
      CameraVendorReferenceAppRemoteImageViewerPolicy.referenceAppRemoteImageViewerClientState,
      reason: "referenceApp-remote-image-viewer"
    )

    let imageHostVersion = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.referenceAppImageHost,
      name: "CameraVendor/ReferenceApp ImageHost 版本 (0xDF28)"
    )

    let versionToWrite = CameraVendorReferenceAppFunctionVersionPolicy.versionToWrite(from: imageHostVersion)
    report("按 ReferenceApp 图库模式回写 CameraVendor/ReferenceApp ImageHost 版本 (0xDF28 = \(versionToWrite))")
    _ = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [CameraVendorDevicePropCode.referenceAppImageHost],
      data: littleEndianData(versionToWrite)
    )

    try requestCameraVendorCardSlotStatus()
    report("CameraVendor/ReferenceApp legacy 相册模式确认完成")
  }

  func prepareCameraVendorLegacyGalleryLoad() throws {
    guard !didPrepareLegacyGalleryLoad else {
      report("[OBS] PTP_GALLERY_BOOTSTRAP_SKIPPED reason=already-prepared")
      return
    }

    report("执行 CameraVendor/ReferenceApp legacy Gallery bootstrap")

    let initialContext = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
      name: "CameraVendor/ReferenceApp factory D212 #2 (14 bytes)"
    )
    initialGalleryD222Count = CameraVendorPtpDataParser.galleryObjectCountEvent(in: initialContext) ?? initialGalleryD222Count
    reportCameraVendorGalleryContextMarker(initialContext)
    report("[OBS] PTP_FACTORY_D212_2 bytes=\(initialContext.count) hex=\(initialContext.map { String(format: "%02x", $0) }.joined())")

    try requestCameraVendorCardSlotStatus()

    if CameraVendorSlotPolicy.isSingleSlotStatus(galleryCapabilities.slotStatus) {
      try prepareSingleSlotGalleryContext()
    } else if CameraVendorSlotPolicy.isMultiSlotStatus(galleryCapabilities.slotStatus) {
      report("[OBS] PTP_GALLERY_BOOTSTRAP_9054_SKIPPED reason=single-slot-only branch")
      report("[OBS] PTP_GALLERY_BOOTSTRAP_9055_SKIPPED reason=single-slot-only branch")
      report("[OBS] PTP_GALLERY_BOOTSTRAP_9050")
      try optionalGalleryRead("9050") { try requestCameraVendorSearchModeDescAll() }
      report("[OBS] PTP_GALLERY_BOOTSTRAP_D22B")
      try optionalGalleryRead("D22B") {
        try requestCameraVendorCurrentObjectHandleSnapshot(stage: "gallery-bootstrap")
      }
    } else {
      report("[OBS] PTP_GALLERY_BOOTSTRAP_STOP reason=unknown-D244")
      throw CameraVendorGalleryError.slotUnknown
    }

    let context3 = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
      name: "CameraVendor/ReferenceApp factory D212 #3 (7 bytes)"
    )
    initialGalleryD222Count = CameraVendorPtpDataParser.galleryObjectCountEvent(in: context3) ?? initialGalleryD222Count
    report("[OBS] PTP_FACTORY_D212_3 bytes=\(context3.count) hex=\(context3.map { String(format: "%02x", $0) }.joined())")

    didPrepareLegacyGalleryLoad = true
    report("[OBS] PTP_GALLERY_BOOTSTRAP_COMPLETE")
  }

  private func prepareSingleSlotGalleryContext() throws {
    report("[OBS] PTP_GALLERY_SINGLE_SLOT_BRANCH status=0")

    // Fujirama polls the current object before the optional latest-object
    // context requests. A successful positive handle ends the poll early.
    let deadline = ProcessInfo.processInfo.systemUptime
      + CameraVendorSingleSlotGalleryPolicy.currentObjectPollBudgetSeconds
    var currentHandle: UInt32?
    while ProcessInfo.processInfo.systemUptime < deadline {
      try Task.checkCancellation()
      do {
        currentHandle = try readCameraVendorCurrentObjectHandle()
        if let currentHandle, currentHandle > 0 {
          report(
            "[OBS] PTP_SINGLE_SLOT_D22B_READY value=0x" +
            String(format: "%08X", currentHandle)
          )
          break
        }
        report("[OBS] PTP_SINGLE_SLOT_D22B_WAIT value=0")
      } catch {
        guard let response = CameraGalleryCatalogResponseEvidence(error: error),
              response.domain == "FujifilmPtpWireTransport",
              response.operationCode == CameraVendorPtpOperationCode.getDevicePropValue else {
          throw error
        }
        // Fujirama records a D22B read failure as a non-positive poll sample.
        // Only a fully consumed, typed PTP response is eligible for that
        // continuation. Transaction mismatch and socket errors still stop.
        report(
          "[OBS] PTP_SINGLE_SLOT_D22B_WAIT response=0x" +
          String(format: "%04X", response.responseCode) +
          " transaction=\(response.transactionID)"
        )
      }
      Thread.sleep(forTimeInterval: CameraVendorSingleSlotGalleryPolicy.currentObjectPollIntervalSeconds)
    }

    report(
      "[OBS] PTP_SINGLE_SLOT_D22B_POLL_END value=" +
      (currentHandle.map { String(format: "0x%08X", $0) } ?? "nil")
    )

    // The latest-object and thumbnail calls are optional context primes in
    // Fujirama's single-slot branch. Their typed PTP response failures are
    // recorded and the list path continues. Transport/framing failures do not
    // get swallowed.
    let imageInfoSucceeded = try attemptSingleSlotCurrentImageInfo()
    _ = try attemptSingleSlotCurrentImageThumbnail(imageInfoSucceeded: imageInfoSucceeded)

    report("[OBS] PTP_GALLERY_BOOTSTRAP_9050")
    try optionalGalleryRead("9050") { try requestCameraVendorSearchModeDescAll() }
    report("[OBS] PTP_GALLERY_BOOTSTRAP_D22B_SKIPPED reason=single-slot-pre-polled")
  }

  private func attemptSingleSlotCurrentImageInfo() throws -> Bool {
    do {
      let result = try sendCommandForDataWithTiming(
        operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetLatestObjectInfo),
        parameters: [CameraVendorSingleSlotGalleryPolicy.currentImageHandle]
      )
      report(
        CameraVendorDataCommandTimingLogPolicy.completedMessage(
          operationCode: 0x9054,
          handle: CameraVendorSingleSlotGalleryPolicy.currentImageHandle,
          byteCount: result.data.count,
          timing: result.timing
        )
      )
      return true
    } catch {
      guard let response = CameraGalleryCatalogResponseEvidence(error: error),
            response.domain == "FujifilmPtpWireTransport",
            response.operationCode == CameraVendorPtpOperationCode.cameraVendorGetLatestObjectInfo else {
        throw error
      }
      report(
        "[OBS] PTP_SINGLE_SLOT_9054_OPTIONAL_FAILURE response=0x" +
        String(format: "%04X", response.responseCode) +
        " transaction=\(response.transactionID)"
      )
      return false
    }
  }

  private func attemptSingleSlotCurrentImageThumbnail(imageInfoSucceeded: Bool) throws -> Bool {
    // A single-slot branch attempts 9055 even when 9054 did not produce an
    // object, matching Fujirama's merged continuation path.
    _ = imageInfoSucceeded
    do {
      let result = try sendCommandForDataWithTiming(
        operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetExtensionThumb),
        parameters: [CameraVendorSingleSlotGalleryPolicy.currentImageHandle]
      )
      report(
        CameraVendorDataCommandTimingLogPolicy.completedMessage(
          operationCode: 0x9055,
          handle: CameraVendorSingleSlotGalleryPolicy.currentImageHandle,
          byteCount: result.data.count,
          timing: result.timing
        )
      )
      return true
    } catch {
      guard let response = CameraGalleryCatalogResponseEvidence(error: error),
            response.domain == "FujifilmPtpWireTransport",
            response.operationCode == CameraVendorPtpOperationCode.cameraVendorGetExtensionThumb else {
        throw error
      }
      report(
        "[OBS] PTP_SINGLE_SLOT_9055_OPTIONAL_FAILURE response=0x" +
        String(format: "%04X", response.responseCode) +
        " transaction=\(response.transactionID)"
      )
      return false
    }
  }

  func prepareCameraVendorLegacyGalleryLoadIfNeeded() throws {
    guard operationTransport == .cameraVendorLegacy else { return }
    try prepareCameraVendorLegacyGalleryLoad()
  }

  func performCameraVendorReservedReceiveDiagnosticHandshake() throws {
    report("[OBS] PTP_RESERVED_RECEIVE_DIAGNOSTIC_HANDSHAKE_BEGIN")

    let initialContext = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
      name: "CameraVendor/ReferenceApp Reserved Receive 初始上下文 (0xD212)"
    )
    report("[OBS] PTP_RESERVED_RECEIVE_INITIAL_D212 bytes=\(initialContext.map { String(format: "%02x", $0) }.joined())")

    try setCameraVendorReferenceAppClientState(
      CameraVendorReferenceAppReservedReceiveProbePolicy.reservedReceiveClientState,
      reason: "reserved-receive-diagnostic"
    )

    let versionData = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.referenceAppReservedReceive,
      name: "CameraVendor/ReferenceApp ReservedPhotoReceiveEx (0xDF29)"
    )
    report("[OBS] PTP_RESERVED_RECEIVE_DIAGNOSTIC_VERSION_READ value=\(cameraVendorPropValueDescription(versionData))")

    _ = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [CameraVendorDevicePropCode.referenceAppReservedReceive],
      data: littleEndianData(CameraVendorReferenceAppReservedReceiveProbePolicy.reservedReceiveVersionToWrite)
    )
    report("[OBS] PTP_RESERVED_RECEIVE_DIAGNOSTIC_VERSION_WRITE value=\(CameraVendorReferenceAppReservedReceiveProbePolicy.reservedReceiveVersionToWrite)")

    let readyContext = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
      name: "CameraVendor/ReferenceApp Reserved Receive 上下文 (0xD212)"
    )
    report("[OBS] PTP_RESERVED_RECEIVE_READY_D212 bytes=\(readyContext.map { String(format: "%02x", $0) }.joined())")
    report("[OBS] PTP_RESERVED_RECEIVE_DIAGNOSTIC_HANDSHAKE_OK")
  }

  func reportCameraVendorVersionSnapshot(stage: String) {
    let props: [(UInt32, String)] = [
      (CameraVendorDevicePropCode.cameraState, "CameraState"),
      (CameraVendorDevicePropCode.imageGetVersion, "ImageGetVersion"),
      (CameraVendorDevicePropCode.getObjectVersion, "GetObjectVersion"),
      (CameraVendorDevicePropCode.appVersion, "RemoteVersion/AppVersion"),
      (CameraVendorDevicePropCode.remoteGetObjectVersion, "RemoteGetObjectVersion"),
      (CameraVendorDevicePropCode.referenceAppImageHost, "ReferenceAppImageHost"),
    ]
    for (code, name) in props {
      do {
        let data = try readCameraVendorDeviceProperty(
          code: code,
          name: "CameraVendor \(name) (0x\(String(format: "%04X", code)))"
        )
        report("[OBS] PTP_CAMERA_VENDOR_VERSION_PROP stage=\(stage) name=\(name) value=\(cameraVendorPropValueDescription(data))")
      } catch {
        report("[OBS] PTP_CAMERA_VENDOR_VERSION_PROP_FAILED stage=\(stage) name=\(name) error=\(error.localizedDescription)")
      }
    }
  }

  func primeCameraVendorReferenceAppRemoteImageViewerContext() {
    do {
      try setCameraVendorDevicePropUInt16(
        CameraVendorDevicePropCode.cameraState,
        value: UInt16(CameraVendorReferenceAppRemoteImageViewerPolicy.cameraStateRemoteAccess),
        name: "CameraState remote access"
      )
      report("[OBS] PTP_SET_CAMERA_STATE_REMOTE_ACCESS")
      _ = try readCameraVendorDeviceProperty(
        code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
        name: "CameraVendor/ReferenceApp EventsList after CameraState remote access (0xD212)"
      )
    } catch {
      report("[OBS] PTP_SET_CAMERA_STATE_REMOTE_ACCESS_FAILED error=\(error.localizedDescription)")
    }
  }

  func primeCameraVendorRemoteGetObjectVersionIfAvailable() {
    do {
      _ = try readCameraVendorDeviceProperty(
        code: CameraVendorDevicePropCode.remoteGetObjectVersion,
        name: "CameraVendor RemoteGetObjectVersion (0xDF25)"
      )
      _ = try sendCommandWithData(
        operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
        parameters: [CameraVendorDevicePropCode.remoteGetObjectVersion],
        data: littleEndianData(CameraVendorReferenceAppRemoteImageViewerPolicy.remoteGetObjectVersionToWrite)
      )
      report("[OBS] PTP_SET_REMOTE_GET_OBJECT_VERSION value=\(CameraVendorReferenceAppRemoteImageViewerPolicy.remoteGetObjectVersionToWrite)")
      _ = try readCameraVendorDeviceProperty(
        code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
        name: "CameraVendor/ReferenceApp EventsList after RemoteGetObjectVersion (0xD212)"
      )
    } catch {
      report("[OBS] PTP_REMOTE_GET_OBJECT_VERSION_SKIPPED error=\(error.localizedDescription)")
    }
  }

  func probeCameraVendorReservedReceiveModeIfNeeded() {
    guard CameraVendorReferenceAppReservedReceiveProbePolicy.shouldProbeDuringGalleryHandshake else {
      return
    }

    report("[OBS] PTP_RESERVED_RECEIVE_PROBE_BEGIN")
    do {
      try setCameraVendorReferenceAppClientState(
        CameraVendorReferenceAppReservedReceiveProbePolicy.reservedReceiveClientState,
        reason: "reserved-receive-probe"
      )

      let versionData = try readCameraVendorDeviceProperty(
        code: CameraVendorDevicePropCode.referenceAppReservedReceive,
        name: "CameraVendor/ReferenceApp ReservedPhotoReceiveEx (0xDF29)"
      )
      report("[OBS] PTP_RESERVED_RECEIVE_VERSION_READ value=\(cameraVendorPropValueDescription(versionData))")

      _ = try sendCommandWithData(
        operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
        parameters: [CameraVendorDevicePropCode.referenceAppReservedReceive],
        data: littleEndianData(CameraVendorReferenceAppReservedReceiveProbePolicy.reservedReceiveVersionToWrite)
      )
      report("[OBS] PTP_SET_RESERVED_RECEIVE_VERSION value=\(CameraVendorReferenceAppReservedReceiveProbePolicy.reservedReceiveVersionToWrite)")

      let context = try readCameraVendorDeviceProperty(
        code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
        name: "CameraVendor/ReferenceApp EventsList after ReservedReceive (0xD212)"
      )
      report("[OBS] PTP_RESERVED_RECEIVE_D212 bytes=\(context.map { String(format: "%02x", $0) }.joined())")

      do {
        let info = try objectInfo(handle: CameraVendorReferenceAppReservedReceiveProbePolicy.reservedObjectHandle)
        report(
          "[OBS] PTP_RESERVED_RECEIVE_OBJECT_INFO " +
          "handle=\(info.handle) format=\(info.formatLabel) filename=\(info.filename) size=\(info.compressedSize)"
        )
      } catch {
        report("[OBS] PTP_RESERVED_RECEIVE_OBJECT_INFO_FAILED error=\(error.localizedDescription)")
      }

      let reservedCount = try? requestCameraVendorSpecifiedObjectCount(stage: "reserved-receive-probe")
      let reservedHandles = (try? requestCameraVendorSpecifiedObjectHandles(stage: "reserved-receive-probe")) ?? []
      report(
        "[OBS] PTP_RESERVED_RECEIVE_SPECIFIED_SNAPSHOT " +
        "count=\(reservedCount.flatMap { $0 }.map(String.init) ?? "nil") handles=\(reservedHandles.count)"
      )
    } catch {
      report("[OBS] PTP_RESERVED_RECEIVE_PROBE_FAILED error=\(error.localizedDescription)")
    }

    do {
      try setCameraVendorReferenceAppClientState(
        CameraVendorReferenceAppRemoteImageViewerPolicy.referenceAppRemoteImageViewerClientState,
        reason: "reserved-receive-probe-restore"
      )
      _ = try sendCommandWithData(
        operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
        parameters: [CameraVendorDevicePropCode.referenceAppImageHost],
        data: littleEndianData(CameraVendorReferenceAppFunctionVersionPolicy.fallbackRemotePhotoViewExVersion)
      )
      report("[OBS] PTP_RESERVED_RECEIVE_PROBE_RESTORE_OK")
    } catch {
      report("[OBS] PTP_RESERVED_RECEIVE_PROBE_RESTORE_FAILED error=\(error.localizedDescription)")
    }
    report("[OBS] PTP_RESERVED_RECEIVE_PROBE_END")
  }

  func setCameraVendorReferenceAppClientState(_ state: UInt32, reason: String) throws {
    report("设置 ReferenceApp ClientState (0xDF01 = \(state)) reason=\(reason)")
    try setCameraVendorDevicePropUInt16(
      CameraVendorDevicePropCode.initSequence,
      value: UInt16(state),
      name: "CameraVendor/ReferenceApp ClientState"
    )
    report("[OBS] PTP_SET_CLIENT_STATE_UINT16 state=\(state) reason=\(reason)")
  }

  func setCameraVendorDevicePropUInt16(_ code: UInt32, value: UInt16, name: String) throws {
    _ = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [code],
      data: littleEndianData(value)
    )
    report("\(name) 已设置为 \(value)")
  }

  func cameraVendorGalleryCapabilities() throws -> GalleryCapabilities {
    guard isConnected, !galleryContextInvalidated else { throw CameraVendorGalleryError.contextUnknown }
    if !attemptedGalleryDescriptor {
      try requestCameraVendorSearchModeDescAll()
    }
    return galleryCapabilities
  }

  func requestCameraVendorSearchModeDescAll() throws {
    let slot = galleryCapabilities.slotStatus
    let external = galleryCapabilities.hasExternalSearchMode
    galleryCapabilities = GalleryCapabilities(slotStatus: slot, hasExternalSearchMode: external)
    var lastError: Error?
    for attempt in 1...CameraVendorSearchModeDescRetryPolicy.maxAttempts {
      do {
        report("按 ReferenceApp 初始化链请求 SearchModeDescAll (0x9050) attempt=\(attempt)")
        let data = try sendCommandForData(
          operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetSearchModeDescAll)
        )
        let preview = data.prefix(64).map { String(format: "%02x", $0) }.joined(separator: "")
        attemptedGalleryDescriptor = true
        if var parsed = CameraVendorSearchDescriptorParser.parse(data) {
          parsed.slotStatus = slot
          parsed.hasExternalSearchMode = external
          galleryCapabilities = parsed
        } else {
          report("[OBS] PTP_SEARCH_MODE_DESC_INVALID bytes=\(data.count)")
        }
        report("[OBS] PTP_SEARCH_MODE_DESC_ALL bytes=\(data.count) head=\(preview) attempts=\(attempt)")
        return
      } catch {
        lastError = error
        guard attempt < CameraVendorSearchModeDescRetryPolicy.maxAttempts,
              CameraVendorSearchModeDescRetryPolicy.shouldRetry(error: error) else {
          throw error
        }
        let delay = CameraVendorSearchModeDescRetryPolicy.retryDelaySeconds(afterFailedAttempt: attempt)
        report("[OBS] PTP_SEARCH_MODE_DESC_ALL_RETRY attempt=\(attempt) delay=\(String(format: "%.1f", delay)) error=\(error.localizedDescription)")
        Thread.sleep(forTimeInterval: delay)
      }
    }
    throw lastError ?? NSError(
      domain: "FujifilmPtpWireTransport",
      code: CameraVendorSearchModeDescRetryPolicy.retryableResponseCode,
      userInfo: [NSLocalizedDescriptionKey: "SearchModeDescAll retry exhausted"]
    )
  }

  func requestCameraVendorSearchModeAll(stage: String = "initial") throws -> Data {
    report("按 ReferenceApp 初始化链请求 SearchModeAll (0x9052) stage=\(stage)")
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetSearchModeAll)
    )
    let preview = data.prefix(256).map { String(format: "%02x", $0) }.joined(separator: "")
    if gallerySearchMode == nil {
      galleryCapabilities.hasExternalSearchMode = !CameraVendorSearchModeAllReadback.isDefault(data)
    }
    report("[OBS] PTP_SEARCH_MODE_ALL stage=\(stage) bytes=\(data.count) head=\(preview)")
    return data
  }

  func restoreCameraVendorSearchModeAll(_ data: Data, stage: String) throws {
    report("[OBS] PTP_RESTORE_SEARCH_MODE_ALL_BEGIN stage=\(stage) bytes=\(data.count)")
    let response = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorSetSearchModeAll),
      data: data
    )
    report("[OBS] PTP_RESTORE_SEARCH_MODE_ALL_END stage=\(stage) response=0x\(String(format: "%04X", response.responseCode))")
  }

  func cameraVendorInitialCatalogSnapshot(validateInitialRead: (() throws -> Void)? = {}) throws -> CameraVendorCatalogSnapshot {
    guard !galleryContextInvalidated, gallerySearchMode == nil else { throw CameraVendorGalleryError.contextUnknown }
    try validateInitialRead?()
    let previousHandles = cameraVendorSpecifiedObjectHandles
    let previousDateGroups = cameraVendorSpecifiedObjectDateGroups
    let previousHandlesByFormatMask = cameraVendorSpecifiedObjectHandlesByFormatMask

    defer {
      cameraVendorSpecifiedObjectHandles = previousHandles
      cameraVendorSpecifiedObjectDateGroups = previousDateGroups
      cameraVendorSpecifiedObjectHandlesByFormatMask = previousHandlesByFormatMask
    }

    report("[OBS] PTP_INITIAL_CAMERA_CATALOG_BEGIN")
    let snapshot = try requestCameraVendorSpecifiedObjectSnapshot(
      stage: "initial-camera-catalog",
      allowsEmptyRetry: false,
      validateInitialRead: validateInitialRead
    )

    guard CameraVendorCatalogSnapshotValidationPolicy.isPublishable(
      declaredCount: snapshot.declaredCount,
      dateGroups: snapshot.dateGroups,
      orderedHandles: snapshot.handles
    ) else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: NSURLErrorCannotParseResponse,
        userInfo: [NSLocalizedDescriptionKey: "相机返回的初始目录计数、日期组或句柄不一致"]
      )
    }
    let catalog = CameraVendorCatalogSnapshot(
      dateGroups: snapshot.dateGroups,
      orderedHandles: snapshot.handles,
      items: CameraVendorCatalogPlaceholderPolicy.placeholderItems(
        from: snapshot.handles,
        dateGroups: snapshot.dateGroups,
        formatHintsByHandle: [:]
      ),
      capabilities: galleryCapabilities
    )
    lastKnownGoodGallerySlot = galleryCapabilities.currentSlot
    report(
      "[OBS] PTP_INITIAL_CAMERA_CATALOG_END groups=\(catalog.dateGroups.count) " +
      "handles=\(catalog.orderedHandles.count) extendedStill=0"
    )
    return catalog
  }

  private func optionalGalleryRead(_ step: String, _ read: () throws -> Void) throws {
    do {
      try read()
    } catch {
      guard let response = CameraGalleryCatalogResponseEvidence(error: error),
            response.domain == "FujifilmPtpWireTransport",
            [0x2002, 0x2005, 0x2009, 0x2010, 0x2019].contains(response.responseCode) else {
        throw error
      }
      report("[OBS] PTP_GALLERY_OPTIONAL_READ_REJECTED step=\(step) transaction=\(response.transactionID) response=\(response.responseCode)")
    }
  }

  // A rejected date summary does not establish whether objects can be listed.
  // Read only the current session's events and list, without reusing old dates.
  func cameraVendorInitialCatalogWithoutDateGroups(validateInitialRead: () throws -> Void = {}) throws -> CameraVendorCatalogSnapshot {
    guard !galleryContextInvalidated, gallerySearchMode == nil else {
      throw CameraVendorGalleryError.contextUnknown
    }
    try validateInitialRead()
    let previousHandles = cameraVendorSpecifiedObjectHandles
    defer { cameraVendorSpecifiedObjectHandles = previousHandles }
    let stage = "initial-camera-catalog-without-dates"
    report("[OBS] PTP_INITIAL_CATALOG_DATE_INDEX_UNAVAILABLE_CONTINUE_D620_D621")
    try optionalGalleryRead("D212") {
      _ = try readCameraVendorDeviceProperty(
        code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
        name: "Gallery events after date query rejection"
      )
    }
    let snapshot = try readInitialObjectList(stage: stage, dates: nil, validate: validateInitialRead)
    let handles = snapshot.handles
    let catalog = CameraVendorCatalogSnapshot(
      dateGroups: [], orderedHandles: handles,
      items: CameraVendorCatalogPlaceholderPolicy.placeholderItems(from: handles, dateGroups: []),
      capabilities: galleryCapabilities,
      verifiedCountWithoutDateIndex: snapshot.declaredCount
    )
    lastKnownGoodGallerySlot = galleryCapabilities.currentSlot
    report("[OBS] PTP_INITIAL_CAMERA_CATALOG_END groups=unavailable handles=\(handles.count) source=D620-D621 formatExpansion=skipped")
    return catalog
  }

  func cameraVendorCatalogSnapshot(
    query: CameraVendorCatalogQuery
  ) throws -> CameraVendorCatalogSnapshot {
    guard !galleryContextInvalidated, gallerySearchMode == nil else {
      throw CameraVendorGalleryError.contextUnknown
    }
    // Persistent conditions belong exclusively to cameraVendorMutateGallery.
    guard query.conditions.allSatisfy({
      if case .uint16(propertyCode: CameraVendorSearchModeAllPayload.objectFormatPropertyCode, value: _) = $0 {
        return true
      }
      return false
    }) else { throw CameraVendorGalleryError.unsupported }
    switch query.membershipPolicy {
    case .subtractBaseline:
      return try cameraVendorSubtractBaselineCatalogSnapshot(query: query)
    case .direct:
      return try cameraVendorDirectCatalogSnapshot(query: query)
    }
  }

  /// Only the HEIF path has evidence for a broad D604 result containing
  /// the entire baseline. MOV and MP4 use the validated filtered list directly.
  func cameraVendorSubtractBaselineCatalogSnapshot(
    query: CameraVendorCatalogQuery
  ) throws -> CameraVendorCatalogSnapshot {
    let previousHandles = cameraVendorSpecifiedObjectHandles
    let previousDateGroups = cameraVendorSpecifiedObjectDateGroups
    let previousHandlesByFormatMask = cameraVendorSpecifiedObjectHandlesByFormatMask
    defer {
      cameraVendorSpecifiedObjectHandles = previousHandles
      cameraVendorSpecifiedObjectDateGroups = previousDateGroups
      cameraVendorSpecifiedObjectHandlesByFormatMask = previousHandlesByFormatMask
    }

    report("[OBS] PTP_SUBTRACT_BASELINE_BEGIN label=\(query.label)")

    // Step 1: Read ALL directory (baseline)
    let baselineSnapshot = try CameraVendorCatalogTransactionExecutor.execute(
      backup: {
        try requestCameraVendorSearchModeAll(stage: "subtract-all-backup-\(query.label)")
      },
      perform: {
        let allPayload = CameraVendorSearchModeAllPayload.payload(for: [])
        _ = try sendCommandWithData(
          operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorSetSearchModeAll),
          data: allPayload
        )
        return try requestCameraVendorSpecifiedObjectSnapshot(
          stage: "subtract-all-\(query.label)",
          allowsEmptyRetry: false
        )
      },
      restore: { saved in
        try restoreCameraVendorSearchModeAll(saved, stage: "subtract-all-restore-\(query.label)")
      }
    )
    report("[OBS] PTP_SUBTRACT_BASELINE_ALL handles=\(baselineSnapshot.handles.count)")

    // Step 2: Read format-filtered directory (D604=X, returns broad result)
    let formatSnapshot = try CameraVendorCatalogTransactionExecutor.execute(
      backup: {
        try requestCameraVendorSearchModeAll(stage: "subtract-fmt-backup-\(query.label)")
      },
      perform: {
        let payload = CameraVendorSearchModeAllPayload.payload(for: query.conditions)
        report("[OBS] PTP_SUBTRACT_FORMAT_WRITE label=\(query.label) payload=\(payload.map { String(format: "%02x", $0) }.joined())")
        _ = try sendCommandWithData(
          operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorSetSearchModeAll),
          data: payload
        )
        return try requestCameraVendorSpecifiedObjectSnapshot(
          stage: "subtract-fmt-\(query.label)",
          allowsEmptyRetry: false
        )
      },
      restore: { saved in
        try restoreCameraVendorSearchModeAll(saved, stage: "subtract-fmt-restore-\(query.label)")
      }
    )
    report("[OBS] PTP_SUBTRACT_FORMAT_RAW handles=\(formatSnapshot.handles.count)")

    // Step 3: Validate both snapshots and require the format response to be a
    // complete superset before treating the difference as format membership.
    guard let isolatedHandles = CameraVendorSubtractBaselineValidationPolicy.isolatedHandles(
      baseline: baselineSnapshot,
      format: formatSnapshot
    ) else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: NSURLErrorCannotParseResponse,
        userInfo: [NSLocalizedDescriptionKey: "相机返回的格式目录无法证明 subtract-baseline 成员关系"]
      )
    }
    report(
      "[OBS] PTP_SUBTRACT_BASELINE_END label=\(query.label) " +
      "all=\(baselineSnapshot.handles.count) " +
      "format_raw=\(formatSnapshot.handles.count) " +
      "isolated=\(isolatedHandles.count)"
    )

    // Build date groups for isolated handles by mapping from the format snapshot's date groups
    let isolatedHandleSet = Set(isolatedHandles)
    var isolatedDateGroups: [CameraVendorSpecifiedObjectDateGroup] = []
    var handleCursor = 0
    for group in formatSnapshot.dateGroups {
      let groupEnd = handleCursor + Int(group.objectCount)
      let groupHandles = formatSnapshot.handles[handleCursor..<min(groupEnd, formatSnapshot.handles.count)]
      let matchCount = groupHandles.filter { isolatedHandleSet.contains($0) }.count
      if matchCount > 0 {
        isolatedDateGroups.append(CameraVendorSpecifiedObjectDateGroup(
          dateText: group.dateText,
          objectCount: UInt32(matchCount)
        ))
      }
      handleCursor = groupEnd
    }

    let items = CameraVendorCatalogPlaceholderPolicy.placeholderItems(
      from: isolatedHandles,
      dateGroups: isolatedDateGroups
    )
    return CameraVendorCatalogSnapshot(
      dateGroups: isolatedDateGroups,
      orderedHandles: isolatedHandles,
      items: items,
      capabilities: galleryCapabilities
    )
  }

  /// Standard direct catalog transaction: backup -> write -> read -> restore.
  func cameraVendorDirectCatalogSnapshot(
    query: CameraVendorCatalogQuery
  ) throws -> CameraVendorCatalogSnapshot {
    let previousHandles = cameraVendorSpecifiedObjectHandles
    let previousDateGroups = cameraVendorSpecifiedObjectDateGroups
    let previousHandlesByFormatMask = cameraVendorSpecifiedObjectHandlesByFormatMask
    defer {
      cameraVendorSpecifiedObjectHandles = previousHandles
      cameraVendorSpecifiedObjectDateGroups = previousDateGroups
      cameraVendorSpecifiedObjectHandlesByFormatMask = previousHandlesByFormatMask
    }

    do {
      let catalog = try CameraVendorCatalogTransactionExecutor.execute(
        backup: {
          try requestCameraVendorSearchModeAll(
            stage: "catalog-query-backup-\(query.label)"
          )
        },
        perform: {
          let payload = CameraVendorSearchModeAllPayload.payload(for: query.conditions)
          report(
            "[OBS] PTP_CAMERA_CATALOG_BEGIN label=\(query.label) " +
            "conditions=\(query.conditions.count) bytes=\(payload.count) " +
            "payload=\(payload.map { String(format: "%02x", $0) }.joined())"
          )
          _ = try sendCommandWithData(
            operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorSetSearchModeAll),
            data: payload
          )
          let snapshot = try requestCameraVendorSpecifiedObjectSnapshot(
            stage: "camera-catalog-\(query.label)",
            allowsEmptyRetry: false
          )
          guard CameraVendorCatalogSnapshotValidationPolicy.isPublishable(
            declaredCount: snapshot.declaredCount,
            dateGroups: snapshot.dateGroups,
            orderedHandles: snapshot.handles
          ) else {
            throw NSError(
              domain: "FujifilmPtpWireTransport",
              code: NSURLErrorCannotParseResponse,
              userInfo: [NSLocalizedDescriptionKey: "相机返回的筛选目录计数、日期组或句柄不一致"]
            )
          }
          let items = CameraVendorCatalogPlaceholderPolicy.placeholderItems(
            from: snapshot.handles,
            dateGroups: snapshot.dateGroups
          )
          return CameraVendorCatalogSnapshot(
            dateGroups: snapshot.dateGroups,
            orderedHandles: snapshot.handles,
            items: items,
            capabilities: galleryCapabilities
          )
        },
        restore: { savedSearchMode in
          try restoreCameraVendorSearchModeAll(
            savedSearchMode,
            stage: "catalog-query-restore-\(query.label)"
          )
        }
      )
      report(
        "[OBS] PTP_CAMERA_CATALOG_END label=\(query.label) groups=\(catalog.dateGroups.count) handles=\(catalog.orderedHandles.count)"
      )
      return catalog
    } catch {
      if let failure = error as? CameraGalleryCatalogTransactionFailure {
        report(
          "[OBS] PTP_CAMERA_CATALOG_FAILED label=\(query.label) " +
          "primary=\(failure.primaryMessage) restore=\(failure.restorationMessage ?? "ok")"
        )
      } else {
        report("[OBS] PTP_CAMERA_CATALOG_FAILED label=\(query.label) error=\(error.localizedDescription)")
      }
      throw error
    }
  }

  /// Called on the existing exclusive command lane. The lock only joins a
  /// concurrent disconnect. Browsing holds neither a lock nor a command lease.
  func cameraVendorMutateGallery(
    _ mutation: GalleryCameraMutation,
    isCancelled: () -> Bool = { false }
  ) throws -> CameraVendorCatalogSnapshot {
    return try withLifecycleLock {
      guard isConnected, !galleryContextInvalidated else { throw CameraVendorGalleryError.contextUnknown }
      guard !isCancelled() else { throw CancellationError() }
      validatesGalleryWrites = true
      defer { validatesGalleryWrites = false }
      switch mutation {
      case let .apply(selection, formats):
        let conditions = try CameraVendorGalleryFilterEncoder.conditions(
          for: selection, formats: formats, capabilities: galleryCapabilities
        )
        let payload = CameraVendorSearchModeAllPayload.payload(for: conditions)
        let original = try gallerySearchMode?.original ?? requestCameraVendorSearchModeAll(stage: "gallery-backup")
        guard CameraVendorSearchModeAllReadback.activeValues(original) != nil else {
          throw CameraVendorGalleryError.invalidBackup
        }
        return try replaceGallerySearchMode(
          CameraVendorGallerySearchMode(original: original, applied: payload),
          original: original, isCancelled: isCancelled
        )
      case .clear:
        guard let previous = gallerySearchMode else { throw CameraVendorGalleryError.unsupported }
        return try replaceGallerySearchMode(nil, original: previous.original, isCancelled: isCancelled)
      case .switchSlot(let target):
        return try switchGallerySlot(to: target, isCancelled: isCancelled)
      }
    }
  }

  func replaceGallerySearchMode(
    _ next: CameraVendorGallerySearchMode?,
    original: Data,
    isCancelled: () -> Bool
  ) throws -> CameraVendorCatalogSnapshot {
    let previous = gallerySearchMode
    guard !isCancelled() else { throw CancellationError() }
    hasChangedGalleryScope = true
    do {
      if let next {
        _ = try sendCommandWithData(
          operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorSetSearchModeAll),
          data: next.applied
        )
      } else {
        try restoreAndVerifyGallerySearchMode(original)
      }
      guard !isCancelled() else { throw CancellationError() }
      let snapshot = try currentGalleryDirectory(stage: next == nil ? "gallery-clear" : "gallery-apply")
      guard !isCancelled() else { throw CancellationError() }
      gallerySearchMode = next
      return snapshot
    } catch let primary {
      let recovered: CameraVendorCatalogSnapshot
      do {
        guard isConnected, !CameraVendorCatalogTransportEvidencePolicy.provesTransportLost(primary) else {
          throw CameraVendorGalleryError.contextUnknown
        }
        try restoreAndVerifyGallerySearchMode(previous?.applied ?? original)
        recovered = try currentGalleryDirectory(stage: "gallery-rollback")
      } catch {
        galleryContextInvalidated = true
        throw GalleryCameraMutationError(
          message: "\(primary.localizedDescription)，恢复失败，\(error.localizedDescription)",
          contextInvalidated: true
        )
      }
      throw GalleryCameraMutationError(
        message: primary.localizedDescription,
        contextInvalidated: false,
        restoredCatalog: recovered
      )
    }
  }

  func restoreAndVerifyGallerySearchMode(_ payload: Data) throws {
    guard let expected = CameraVendorSearchModeAllReadback.activeValues(payload) else {
      throw CameraVendorGalleryError.invalidBackup
    }
    try restoreCameraVendorSearchModeAll(payload, stage: "gallery-restore")
    let actual = try requestCameraVendorSearchModeAll(stage: "gallery-restore-confirm")
    guard CameraVendorSearchModeAllReadback.activeValues(actual) == expected else {
      throw CameraVendorGalleryError.contextUnknown
    }
  }

  func cameraVendorRestoreGalleryFilter() throws {
    guard let searchMode = gallerySearchMode, isConnected, !galleryContextInvalidated else { return }
    validatesGalleryWrites = true
    defer { validatesGalleryWrites = false }
    do {
      try restoreAndVerifyGallerySearchMode(searchMode.original)
      gallerySearchMode = nil
    } catch {
      galleryContextInvalidated = true
      throw error
    }
  }

  func currentGalleryDirectory(stage: String) throws -> CameraVendorCatalogSnapshot {
    let snapshot = try requestCameraVendorSpecifiedObjectSnapshot(stage: stage, allowsEmptyRetry: false)
    guard CameraVendorCatalogSnapshotValidationPolicy.isPublishable(
      declaredCount: snapshot.declaredCount,
      dateGroups: snapshot.dateGroups,
      orderedHandles: snapshot.handles
    ) else { throw CameraVendorGalleryError.malformedDirectory }
    return CameraVendorCatalogSnapshot(
      dateGroups: snapshot.dateGroups,
      orderedHandles: snapshot.handles,
      items: CameraVendorCatalogPlaceholderPolicy.placeholderItems(
        from: snapshot.handles, dateGroups: snapshot.dateGroups
      ),
      capabilities: galleryCapabilities
    )
  }

  func switchGallerySlot(
    to target: Int,
    isCancelled: () -> Bool
  ) throws -> CameraVendorCatalogSnapshot {
    guard gallerySearchMode == nil,
          galleryCapabilities.physicalTargetSlots.contains(target),
          let status = CameraVendorSlotPolicy.targetStatus(
            current: galleryCapabilities.slotStatus, slot: target
          ) else { throw CameraVendorGalleryError.unsupported }
    guard !isCancelled() else { throw CancellationError() }
    let previousSlot = galleryCapabilities.currentSlot
    var actual: Int?
    do {
      do {
        try setCameraVendorCardSlotStatus(status)
      } catch {
        let response = error as NSError
        // A framed explicit rejection did not change the selected medium.
        if response.domain == "FujifilmPtpWireTransport",
           [0x2005, 0x200A, 0x200F, 0x2019, 0x201C, 0x201D].contains(response.code) {
          throw GalleryCameraMutationError(message: "相机拒绝切换存储卡", contextInvalidated: false)
        }
        throw error
      }
      hasChangedGalleryScope = true
      let current = try resetAndReadSelectedSlot()
      actual = current
      report("[OBS] PTP_GALLERY_SLOT_READBACK requested=\(target) actual=\(actual ?? 0)")
      try rebuildGallerySlotContext()
      let snapshot = try currentGalleryDirectory(stage: "gallery-slot")
      lastKnownGoodGallerySlot = actual
      guard !isCancelled() else { throw CancellationError() }
      return snapshot
    } catch let failure as GalleryCameraMutationError {
      throw failure
    } catch {
      galleryContextInvalidated = true
      let response = error as NSError
      let unavailable = response.domain == "FujifilmPtpWireTransport" && response.code == 0x2013
      if unavailable,
         let previousSlot,
         lastKnownGoodGallerySlot == previousSlot,
         actual == target,
         !isCancelled(), isConnected,
         let restored = tryRestoreGallerySlotAfterUnavailableTarget(
           previousSlot: previousSlot, confirmedSlot: &actual, isCancelled: isCancelled
         ) {
        galleryContextInvalidated = false
        throw GalleryCameraMutationError(
          message: "卡槽 \(target) 的存储介质不可用，已恢复卡槽 \(previousSlot)",
          contextInvalidated: false,
          confirmedSlot: previousSlot,
          restoredCatalog: restored
        )
      }
      throw GalleryCameraMutationError(
        message: unavailable ? CameraVendorGalleryError.mediaUnavailable.localizedDescription : error.localizedDescription,
        contextInvalidated: true,
        confirmedSlot: actual
      )
    }
  }

  // Every accepted slot write invalidates the previous directory and its
  // capabilities. Only the camera's fresh D244 value identifies the new slot.
  private func resetAndReadSelectedSlot() throws -> Int {
    galleryCapabilities = GalleryCapabilities()
    attemptedGalleryDescriptor = false
    cameraVendorSpecifiedObjectHandles = []
    cameraVendorSpecifiedObjectDateGroups = []
    cameraVendorSpecifiedObjectHandlesByFormatMask = [:]
    transferModeCoordinator.invalidate()
    try resetCameraVendorCompressionMode()
    try requestCameraVendorCardSlotStatus()
    guard let current = galleryCapabilities.currentSlot else {
      throw CameraVendorGalleryError.slotUnknown
    }
    return current
  }

  /// A successful D244 write only changes the selected state.  The camera can
  /// still report StoreNotAvailable when the target slot has no usable card.
  /// Restore the previously verified slot in the same serialized PTP session,
  /// then prove it by reading a fresh directory.  If restoration cannot be
  /// proved, leave the session invalidated and let the caller require a fresh
  /// connection.
  private func tryRestoreGallerySlotAfterUnavailableTarget(
    previousSlot: Int,
    confirmedSlot: inout Int?,
    isCancelled: () -> Bool
  ) -> CameraVendorCatalogSnapshot? {
    guard let currentStatus = galleryCapabilities.slotStatus,
          let restoreStatus = CameraVendorSlotPolicy.targetStatus(
            current: currentStatus, slot: previousSlot
          ) else {
      report("[OBS] PTP_GALLERY_SLOT_ROLLBACK_SKIPPED reason=unknown-transition")
      return nil
    }
    do {
      report(
        "[OBS] PTP_GALLERY_SLOT_ROLLBACK_BEGIN " +
          "from=\(currentStatus) to=\(restoreStatus) slot=\(previousSlot)"
      )
      // A second write supersedes the first readback, even if its reply is lost.
      confirmedSlot = nil
      try setCameraVendorCardSlotStatus(restoreStatus)
      let actual = try resetAndReadSelectedSlot()
      confirmedSlot = actual
      report("[OBS] PTP_GALLERY_SLOT_ROLLBACK_READBACK slot=\(actual)")
      guard actual == previousSlot else {
        report("[OBS] PTP_GALLERY_SLOT_ROLLBACK_FAILED reason=readback-mismatch expected=\(previousSlot) actual=\(actual)")
        return nil
      }
      guard !isCancelled() else { throw CancellationError() }
      try rebuildGallerySlotContext()
      guard !isCancelled() else { throw CancellationError() }
      let restored = try currentGalleryDirectory(stage: "gallery-slot-rollback")
      guard !isCancelled() else { throw CancellationError() }
      report(
        "[OBS] PTP_GALLERY_SLOT_ROLLBACK_SUCCEEDED slot=\(previousSlot) " +
          "handles=\(restored.orderedHandles.count)"
      )
      return restored
    } catch {
      report("[OBS] PTP_GALLERY_SLOT_ROLLBACK_FAILED error=\(error.localizedDescription)")
      return nil
    }
  }

  /// XApp Wi-Fi initialization after a slot change. Only explicit non-fatal
  /// operation responses can skip an optional current-image/descriptor probe.
  func rebuildGallerySlotContext() throws {
    func optionalProbe(_ operation: () throws -> Void) throws {
      do {
        try operation()
      } catch {
        let response = error as NSError
        guard response.domain == "FujifilmPtpWireTransport",
              [0x2002, 0x2005, 0x2009, 0x2010, 0x2019].contains(response.code) else { throw error }
        report("[OBS] PTP_GALLERY_SLOT_OPTIONAL_SKIPPED code=\(response.code)")
      }
    }
    try optionalProbe {
      let handle = CameraVendorReferenceAppCurrentImageContextPolicy.currentImageHandle
      let data = try sendCommandForData(
        operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetLatestObjectInfo),
        parameters: [handle]
      )
      guard data.count >= 55 else { return }
      let info = CameraVendorPtpDataParser.cameraVendorVendorObjectInfo(handle: Int(handle), data: data)
      guard info.thumbCompressedSize > 0 else { return }
      _ = try sendCommandForData(
        operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetExtensionThumb),
        parameters: [handle]
      )
    }
    try optionalProbe { try requestCameraVendorSearchModeDescAll() }
    try optionalProbe { try requestCameraVendorCurrentObjectHandleSnapshot(stage: "gallery-slot") }
  }

  func primeCameraVendorCurrentImageContextIfNeeded(
    stage: String,
    galleryReadyMarker: UInt32?
  ) -> Bool {
    guard CameraVendorReferenceAppCurrentImageContextPolicy.shouldAttemptCurrentImagePrime(
      galleryReadyMarker: galleryReadyMarker
    ) else {
      let marker = galleryReadyMarker.map { String(format: "0x%04X", $0) } ?? "nil"
      let reason = CameraVendorReferenceAppCurrentImageContextPolicy.shouldPrimeBeforeImageHandleList
        ? "gallery-marker-not-ready"
        : "production-route-disabled"
      report("[OBS] PTP_CURRENT_IMAGE_CONTEXT_PRIME_SKIPPED stage=\(stage) reason=\(reason) d222=\(marker)")
      return false
    }

    let handle = CameraVendorReferenceAppCurrentImageContextPolicy.currentImageHandle
    report(
      "按 ReferenceApp 初始化链预热当前图上下文 (0x9054, handle=0x\(String(format: "%08X", handle))) stage=\(stage)"
    )
    do {
      let result = try sendCommandForDataWithTiming(
        operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetLatestObjectInfo),
        parameters: [handle]
      )
      let data = result.data
      report(
        CameraVendorDataCommandTimingLogPolicy.completedMessage(
          operationCode: 0x9054,
          handle: handle,
          byteCount: data.count,
          timing: result.timing
        )
      )
      let preview = data.prefix(96).map { String(format: "%02x", $0) }.joined(separator: "")
      report(
        "[OBS] PTP_CURRENT_IMAGE_CONTEXT_PRIME stage=\(stage) bytes=\(data.count) head=\(preview)"
      )
      return true
    } catch {
      report("[OBS] PTP_CURRENT_IMAGE_CONTEXT_PRIME_FAILED stage=\(stage) error=\(error.localizedDescription)")
      return false
    }
  }

  func primeCameraVendorCurrentThumbnailContextIfNeeded(stage: String, imagePrimeSucceeded: Bool) {
    guard CameraVendorReferenceAppCurrentImageContextPolicy.shouldPrimeThumbnailBeforeSearchDescription else {
      report("[OBS] PTP_CURRENT_THUMB_CONTEXT_PRIME_SKIPPED stage=\(stage) reason=production-route-disabled")
      return
    }

    guard imagePrimeSucceeded else {
      report("[OBS] PTP_CURRENT_THUMB_CONTEXT_PRIME_SKIPPED stage=\(stage) reason=image-prime-failed")
      return
    }

    let handle = CameraVendorReferenceAppCurrentImageContextPolicy.currentImageHandle
    report(
      "按 ReferenceApp 初始化链预热当前缩略图上下文 (0x9055, handle=0x\(String(format: "%08X", handle))) stage=\(stage)"
    )
    do {
      let result = try sendCommandForDataWithTiming(
        operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetExtensionThumb),
        parameters: [handle]
      )
      let data = result.data
      report(
        CameraVendorDataCommandTimingLogPolicy.completedMessage(
          operationCode: 0x9055,
          handle: handle,
          byteCount: data.count,
          timing: result.timing
        )
      )
      report("[OBS] PTP_CURRENT_THUMB_CONTEXT_PRIME stage=\(stage) bytes=\(data.count)")
    } catch {
      report("[OBS] PTP_CURRENT_THUMB_CONTEXT_PRIME_FAILED stage=\(stage) error=\(error.localizedDescription)")
    }
  }

  func requestCameraVendorCurrentObjectHandleSnapshot(stage: String) throws {
    if CameraVendorCatalogWireRequestPolicy.shouldReadCurrentObjectHandleViaObjectPropList {
      let objectPropListHandle = try readCameraVendorCurrentObjectHandleViaObjectPropList()
      if let objectPropListHandle, objectPropListHandle != 0 {
        report("[OBS] PTP_CURRENT_OBJECT_HANDLE_SNAPSHOT stage=\(stage) source=objectPropList value=0x\(String(format: "%08X", objectPropListHandle))")
      }
    }
    do {
      if let propHandle = try readCameraVendorCurrentObjectHandle(), propHandle != 0 {
        report("[OBS] PTP_CURRENT_OBJECT_HANDLE_SNAPSHOT stage=\(stage) source=deviceProp value=0x\(String(format: "%08X", propHandle))")
      }
    } catch {
      report("[OBS] PTP_CURRENT_OBJECT_HANDLE_SNAPSHOT_FAILED stage=\(stage) error=\(error.localizedDescription)")
      throw error
    }
  }

  func resetCameraVendorSearchModeAll(stage: String = "default") throws {
    report("按 ReferenceApp resetSearchModeAll 写入空 SearchModeAll (0x9051) stage=\(stage)")
    let response = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorSetSearchModeAll),
      data: Data([0x00, 0x00, 0x00, 0x00])
    )
    report("[OBS] PTP_SET_SEARCH_MODE_ALL_EMPTY stage=\(stage) response=0x\(String(format: "%04X", response.responseCode))")
  }

  func setCameraVendorStillImageObjectFormatSearchMode() throws {
    let mask = CameraVendorSearchModeAllPayload.stillImageObjectFormatMask
    try setCameraVendorObjectFormatSearchMode(mask: mask, label: "STILL")
  }

  func setCameraVendorObjectFormatSearchMode(mask: UInt16, label: String) throws {
    let payload = CameraVendorSearchModeAllPayload.objectFormatMaskPayload(mask)
    report(
      "[OBS] PTP_SET_SEARCH_MODE_OBJECT_FORMAT_BEGIN " +
      "label=\(label) " +
      "property=0x\(String(format: "%04X", CameraVendorSearchModeAllPayload.objectFormatPropertyCode)) " +
      "mask=0x\(String(format: "%04X", mask)) payload=\(payload.map { String(format: "%02x", $0) }.joined())"
    )
    let response = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorSetSearchModeAll),
      data: payload
    )
    report("[OBS] PTP_SET_SEARCH_MODE_OBJECT_FORMAT label=\(label) response=0x\(String(format: "%04X", response.responseCode))")
  }

  func physicalPurpose(
    for mode: CameraVendorTransferDownloadMode
  ) -> CameraVendorPhysicalTransferPurpose {
    switch mode {
    case .compressed: return .compressedDownload
    case .original: return .originalDownload
    }
  }

  @discardableResult
  func prepareTransferMode(
    _ purpose: CameraVendorPhysicalTransferPurpose,
    handle: UInt32? = nil,
    reason: String
  ) throws -> Bool {
    let before = transferModeCoordinator.currentPurpose
    let actions = transferModeCoordinator.actionsForPreparing(purpose)
    report(
      "[OBS] PTP_TRANSFER_MODE_PREPARE before=\(before.label) requested=\(purpose.label) " +
      "actions=\(actions.count) reason=\(reason)"
    )
    do {
      for action in actions {
        switch action {
        case .setProperty(let property):
          _ = try setCameraVendorTransferModeProperty(
            property,
            handle: handle,
            purpose: purpose,
            reason: reason
          )
        }
      }
      transferModeCoordinator.recordPreparationSucceeded(purpose)
      report(
        "[OBS] PTP_TRANSFER_MODE_READY requested=\(purpose.label) " +
        "actual=\(transferModeCoordinator.currentPurpose.label) reason=\(reason)"
      )
      return !actions.isEmpty
    } catch {
      transferModeCoordinator.recordPreparationFailed()
      report(
        "[OBS] PTP_TRANSFER_MODE_PREPARE_FAILED requested=\(purpose.label) " +
        "actual=\(transferModeCoordinator.currentPurpose.label) reason=\(reason) " +
        "error=\(error.localizedDescription)"
      )
      throw error
    }
  }

  @discardableResult
  func resetTransferMode(
    reason: String,
    handle: UInt32? = nil
  ) throws -> Bool {
    let before = transferModeCoordinator.currentPurpose
    let actions = transferModeCoordinator.actionsForReset()
    report(
      "[OBS] PTP_TRANSFER_MODE_PREPARE before=\(before.label) requested=reset " +
      "actions=\(actions.count) reason=\(reason)"
    )
    do {
      for action in actions {
        switch action {
        case .setProperty(let property):
          _ = try setCameraVendorTransferModeProperty(
            property,
            handle: handle,
            purpose: .reset,
            reason: reason
          )
        }
      }
      transferModeCoordinator.recordResetSucceeded()
      report(
        "[OBS] PTP_TRANSFER_MODE_READY requested=reset actual=reset reason=\(reason)"
      )
      return !actions.isEmpty
    } catch {
      transferModeCoordinator.recordResetFailed()
      report(
        "[OBS] PTP_TRANSFER_MODE_RESET_FAILED before=\(before.label) reason=\(reason) " +
        "error=\(error.localizedDescription)"
      )
      throw error
    }
  }

  func resetCameraVendorCompressionMode() throws {
    do {
      report("按 ReferenceApp resetCompressionMode 写入 ImageForceCompression (0xD226 = 0)")
      _ = try resetTransferMode(reason: "resetCompressionMode")

      report("按 ReferenceApp resetCompressionMode 写入 ImageCompressionRealInfo (0xD227 = 0)")
      let realInfoResponse = try sendCommandWithData(
        operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
        parameters: [CameraVendorDevicePropCode.imageCompressionRealInfo],
        data: littleEndianData(UInt32(0))
      )
      report("[OBS] PTP_SET_IMAGE_COMPRESSION_REAL_INFO_ZERO response=0x\(String(format: "%04X", realInfoResponse.responseCode))")
    } catch {
      transferModeCoordinator.recordResetFailed()
      throw error
    }
  }

  @discardableResult
  func setCameraVendorTransferModeProperty(
    _ property: CameraVendorDownloadModeProperty,
    handle: UInt32?,
    purpose: CameraVendorPhysicalTransferPurpose,
    reason: String
  ) throws -> CameraVendorOperationResponse {
    let response = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [property.code],
      data: CameraVendorDownloadModePolicy.payload(for: property)
    )
    report(
      "[OBS] PTP_TRANSFER_MODE_PROPERTY " +
      "handle=\(handle.map { String(format: "0x%08X", $0) } ?? "none") " +
      "purpose=\(purpose.label) reason=\(reason) " +
      "prop=0x\(String(format: "%04X", property.code)) value=\(property.value) " +
      "width=\(property.width) response=0x\(String(format: "%04X", response.responseCode))"
    )
    if purpose == .compressedDownload || purpose == .originalDownload {
      report(
        "[OBS] PTP_DOWNLOAD_MODE_PROPERTY " +
        "handle=\(handle.map { String(format: "0x%08X", $0) } ?? "none") " +
        "mode=\(purpose.label) reason=\(reason) " +
        "prop=0x\(String(format: "%04X", property.code)) value=\(property.value) " +
        "width=\(property.width) response=0x\(String(format: "%04X", response.responseCode))"
      )
    }
    return response
  }

  @discardableResult
  func setCameraVendorDownloadModeProperty(
    _ property: CameraVendorDownloadModeProperty,
    handle: UInt32,
    mode: CameraVendorTransferDownloadMode,
    reason: String
  ) throws -> CameraVendorOperationResponse {
    try setCameraVendorTransferModeProperty(
      property,
      handle: handle,
      purpose: physicalPurpose(for: mode),
      reason: reason
    )
  }

  func requestCameraVendorCardSlotStatus() throws {
    let data = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.dualSlotStatus,
      name: "CameraVendor/ReferenceApp CardSlotStatus/DualSlotStatus (0xD244)"
    )
    let hex = data.map { String(format: "%02x", $0) }.joined(separator: "")
    galleryCapabilities.slotStatus = CameraVendorSlotPolicy.status(from: data)
    report("[OBS] PTP_CARD_SLOT_STATUS bytes=\(data.count) hex=\(hex)")
  }

  func setCameraVendorCardSlotStatus(_ slotStatus: UInt8) throws {
    report("按 ReferenceApp ChangeCardSlot 写入 DualSlotStatus (0xD244 = \(slotStatus))")
    let response = try sendCommandWithData(
      operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
      parameters: [CameraVendorDevicePropCode.dualSlotStatus],
      data: Data([slotStatus])
    )
    report("[OBS] PTP_SET_CARD_SLOT_STATUS status=\(slotStatus) response=0x\(String(format: "%04X", response.responseCode))")
  }

  @discardableResult
  func requestCameraVendorSpecifiedObjectSnapshot(
    stage: String,
    allowsEmptyRetry: Bool = true,
    validateInitialRead: (() throws -> Void)? = nil
  ) throws -> CameraVendorSpecifiedObjectSnapshot {
    var retryCount = 0
    while true {
      let attemptStage = retryCount == 0 ? stage : "\(stage)-empty-retry-\(retryCount)"
      report("[OBS] PTP_SPECIFIED_OBJECT_SNAPSHOT_BEGIN stage=\(attemptStage)")
      if attemptStage == "initial-camera-catalog" {
        report("[OBS] PTP_INITIAL_CAMERA_CATALOG_9053")
      }
      try requestCameraVendorSpecifiedObjectCountGroupByDate(stage: attemptStage)
      if CameraVendorCatalogWireRequestPolicy.shouldRefreshGalleryContextBeforeSpecifiedList,
         attemptStage.hasPrefix("initial-camera-catalog") {
        let context = try readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
          name: "CameraVendor/ReferenceApp 图库上下文 before specified list (0xD212)"
        )
        reportCameraVendorGalleryContextMarker(context)
        report("[OBS] PTP_D212_BEFORE_SPECIFIED_LIST stage=\(attemptStage) bytes=\(context.map { String(format: "%02x", $0) }.joined(separator: ""))")
        if attemptStage == "initial-camera-catalog" {
          report("[OBS] PTP_FACTORY_D212_4 bytes=\(context.count)")
        }
      }
      if let validateInitialRead {
        return try readInitialObjectList(
          stage: attemptStage, dates: cameraVendorSpecifiedObjectDateGroups, validate: validateInitialRead
        )
      }
      if attemptStage == "initial-camera-catalog" { report("[OBS] PTP_INITIAL_CAMERA_CATALOG_D620") }
      let count = try requestCameraVendorSpecifiedObjectCount(stage: attemptStage)
      // Fujirama's catalog path does not request D621 when the camera has
      // declared an empty list. Keep the result response-driven and preserve
      // the empty catalog as a valid snapshot. A non-empty date-group payload
      // with a zero object count is inconsistent and must not be published.
      if count == 0 {
        guard cameraVendorSpecifiedObjectDateGroups.allSatisfy({ $0.objectCount == 0 }) else {
          throw CameraVendorGalleryError.malformedDirectory
        }
        let emptySnapshot = CameraVendorSpecifiedObjectSnapshot(
          declaredCount: count,
          dateGroups: cameraVendorSpecifiedObjectDateGroups,
          handles: []
        )
        report(
          "[OBS] PTP_SPECIFIED_OBJECT_SNAPSHOT_EMPTY stage=\(attemptStage) " +
          "count=0 handles=0 d621=skipped"
        )
        return emptySnapshot
      }
      if attemptStage == "initial-camera-catalog" { report("[OBS] PTP_INITIAL_CAMERA_CATALOG_D621") }
      var handles = try requestCameraVendorSpecifiedObjectHandles(stage: attemptStage)
      var handleRetryCount = 0
      while CameraVendorSpecifiedObjectHandleRecoveryPolicy.shouldRetry(
        declaredCount: count,
        handles: handles,
        retryCount: handleRetryCount
      ) {
        handleRetryCount += 1
        report(
          "[OBS] PTP_SPECIFIED_OBJECT_HANDLES_RECOVERY " +
          "stage=\(stage) retry=\(handleRetryCount) " +
          "declared=\(count ?? 0) received=\(handles.count)"
        )
        Thread.sleep(forTimeInterval: CameraVendorSpecifiedObjectHandleRecoveryPolicy.retryDelaySeconds)
        handles = try requestCameraVendorSpecifiedObjectHandles(
          stage: "\(stage)-handles-retry-\(handleRetryCount)"
        )
      }
      let snapshot = CameraVendorSpecifiedObjectSnapshot(
        declaredCount: count,
        dateGroups: cameraVendorSpecifiedObjectDateGroups,
        handles: handles
      )
      report(
        "[OBS] PTP_SPECIFIED_OBJECT_SNAPSHOT_END stage=\(attemptStage) " +
        "count=\(count.map(String.init) ?? "nil") handles=\(handles.count)"
      )

      guard CameraVendorSpecifiedObjectEmptySnapshotRecoveryPolicy.shouldRetry(
        count: count,
        handles: handles,
        retryCount: retryCount,
        isRequiredPrimaryList: allowsEmptyRetry
      ) else {
        return snapshot
      }

      retryCount += 1
      report(
        "[OBS] PTP_SPECIFIED_OBJECT_EMPTY_RECOVERY " +
        "stage=\(stage) retry=\(retryCount) delay=\(String(format: "%.1f", CameraVendorSpecifiedObjectEmptySnapshotRecoveryPolicy.retryDelaySeconds))"
      )
      Thread.sleep(forTimeInterval: CameraVendorSpecifiedObjectEmptySnapshotRecoveryPolicy.retryDelaySeconds)
      try requestCameraVendorSearchModeDescAll()
      if CameraVendorCatalogWireRequestPolicy.shouldReadCurrentObjectHandleBeforeSpecifiedList {
        try requestCameraVendorCurrentObjectHandleSnapshot(stage: "\(stage)-empty-recovery")
      }
    }
  }

  // Only for the first unfiltered directory on the admitted session. A nil
  // date index means 9053 was rejected, distinct from a valid empty index.
  private func readInitialObjectList(
    stage: String, dates: [CameraVendorSpecifiedObjectDateGroup]?, validate: () throws -> Void
  ) throws -> CameraVendorSpecifiedObjectSnapshot {
    let slot = galleryCapabilities.slotStatus
    // D222 is the last event captured before 9053, scoped to this session.
    // It can contradict a zero count but cannot supply handles or override
    // a positive D620. The post-query D212 does not replace this input.
    let dateTotal = dates?.reduce(UInt64(0)) { $0 + UInt64($1.objectCount) } ?? 0
    let referenceCount = CameraVendorInitialListPolicy.referenceCount(
      dateTotal: dateTotal, slot: slot, d222: initialGalleryD222Count, scopeChanged: hasChangedGalleryScope
    )
    report("[OBS] PTP_INITIAL_LIST_REFERENCE slot=\(slot.map(String.init) ?? "unknown") " +
      "dateTotal=\(dateTotal) d222=\(initialGalleryD222Count.map(String.init) ?? "unknown") reference=\(referenceCount)")
    func checkCurrent() throws {
      try Task.checkCancellation()
      try validate()
      guard isSessionConnected, !galleryContextInvalidated, gallerySearchMode == nil,
            slot == galleryCapabilities.slotStatus else { throw CameraVendorGalleryError.contextUnknown }
    }

    // The conflict budget and the single exception retry are independent.
    // Neither restarts 9053, D212 or the session (Fujirama 0x10a0658).
    let deadline = ProcessInfo.processInfo.systemUptime + CameraVendorInitialListPolicy.conflictBudget
    var retriedResponse = false
    var retriedBusyHandles = false
    var retriedBusyCount = false
    var checkingConflict = false
    while true {
      try checkCurrent()
      if checkingConflict && ProcessInfo.processInfo.systemUptime >= deadline {
        throw CameraVendorGalleryError.malformedDirectory
      }
      checkingConflict = false
      var property = "D620"
      do {
        report("[OBS] PTP_INITIAL_CAMERA_CATALOG_D620")
        guard let count = try requestCameraVendorSpecifiedObjectCount(
          stage: stage, allowBusyRetry: !retriedBusyCount, beforeBusyRetry: {
            try checkCurrent()
            retriedBusyCount = true
          }
        ) else { throw CameraVendorGalleryError.malformedDirectory }

        var handles: [UInt32] = []
        if count > 0 {
          property = "D621"
          report("[OBS] PTP_INITIAL_CAMERA_CATALOG_D621")
          try checkCurrent()
          handles = try requestCameraVendorSpecifiedObjectHandles(
            stage: stage, exactLength: true, allowBusyRetry: !retriedBusyHandles, beforeBusyRetry: {
              try checkCurrent()
              retriedBusyHandles = true
            }
          )
        }

        if handles.isEmpty && (count > 0 || referenceCount > 0) {
          let delay = CameraVendorInitialListPolicy.conflictInterval
          guard ProcessInfo.processInfo.systemUptime + delay <= deadline else {
            report("[OBS] PTP_INITIAL_LIST_CONFLICT_EXHAUSTED count=\(count) reference=\(referenceCount)")
            throw CameraVendorGalleryError.malformedDirectory
          }
          report("[OBS] PTP_INITIAL_LIST_CONFLICT_RECHECK count=\(count) reference=\(referenceCount)")
          checkingConflict = true
          Thread.sleep(forTimeInterval: delay)
          continue
        }
        try checkCurrent()
        guard Int(count) == handles.count, Set(handles).count == handles.count,
              !handles.contains(0), !handles.contains(UInt32.max) else {
          throw CameraVendorGalleryError.malformedDirectory
        }
        report("[OBS] PTP_SPECIFIED_OBJECT_SNAPSHOT_END stage=\(stage) count=\(count) handles=\(handles.count)")
        return CameraVendorSpecifiedObjectSnapshot(declaredCount: count, dateGroups: dates ?? [], handles: handles)
      } catch {
        let nsError = error as NSError
        let response = CameraGalleryCatalogResponseEvidence(error: error)
        let responseSummary = response.map {
          "evidenceDomain=\($0.domain) operation=0x\(String(format: "%04X", $0.operationCode)) " +
          "response=0x\(String(format: "%04X", $0.responseCode)) responseTransaction=\($0.transactionID)"
        } ?? "evidence=missing"
        report(
          "[OBS] PTP_INITIAL_LIST_ERROR_EVIDENCE property=\(property) " +
          "errorDomain=\(nsError.domain) errorCode=0x\(String(format: "%04X", nsError.code)) " +
          "currentTransaction=\(transactionID) \(responseSummary)"
        )
        guard let response,
              response.domain == "FujifilmPtpWireTransport",
              response.operationCode == CameraVendorPtpOperationCode.getDevicePropValue,
              response.transactionID == transactionID else {
          report(
            "[OBS] PTP_INITIAL_LIST_ERROR_NOT_RETRYABLE property=\(property) " +
            "reason=evidence-mismatch"
          )
          throw error
        }
        if response.responseCode == 0x2013 {
          report("[OBS] PTP_INITIAL_CATALOG_MEDIA_UNAVAILABLE property=\(property) response=0x2013 transaction=\(response.transactionID)")
          var info = (error as NSError).userInfo
          info[NSLocalizedDescriptionKey] = "相机当前存储介质不可用（\(property)，0x2013）"
          throw NSError(domain: response.domain, code: Int(response.responseCode), userInfo: info)
        }
        // sendCommandForData has consumed and verified the matching response.
        // Never drain the socket or replay on a framing or transport failure.
        guard response.responseCode == 0x2002 else { throw error }
        report("[OBS] PTP_INITIAL_LIST_ERROR property=\(property) response=0x2002 transaction=\(response.transactionID) retried=\(retriedResponse)")
        guard !retriedResponse else {
          report("[OBS] PTP_INITIAL_LIST_RETRY_EXHAUSTED property=\(property) response=0x2002 transaction=\(response.transactionID)")
          throw error
        }
        retriedResponse = true
        try checkCurrent()
        // The receive buffer is local to sendCommandForData and has already
        // been discarded. Leave any bytes for the next transaction intact.
        report("[OBS] PTP_INITIAL_LIST_RETRY property=\(property) next=D620 reason=response-0x2002 delayMs=200")
        Thread.sleep(forTimeInterval: CameraVendorInitialListPolicy.responseRecoveryDelay)
      }
    }
  }

  func requestCameraVendorSpecifiedObjectCountGroupByDate(stage: String = "default") throws {
    report("按 ReferenceApp 图片列表链请求 SpecifiedObjectCountGroupByDate (0x9053, offset=0, count=30000) stage=\(stage)")
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetSpecifiedObjectCountGroupByDate),
      parameters: [0, 30000]
    )
    guard let groups = CameraVendorPtpDataParser.completeSpecifiedObjectDateGroups(from: data) else {
      throw CameraVendorGalleryError.malformedDirectory
    }
    cameraVendorSpecifiedObjectDateGroups = groups
    let preview = data.prefix(96).map { String(format: "%02x", $0) }.joined(separator: "")
    let groupSummary = groups.map { "\($0.dateText):\($0.objectCount)" }.joined(separator: ",")
    report("[OBS] PTP_SPECIFIED_OBJECT_COUNT_GROUP_BY_DATE stage=\(stage) bytes=\(data.count) groups=\(groupSummary) head=\(preview)")
  }

  func requestCameraVendorSpecifiedObjectCount(
    stage: String = "default", allowBusyRetry: Bool = true, beforeBusyRetry: () throws -> Void = {}
  ) throws -> UInt32? {
    var attempt = 1
    let data: Data
    while true {
      do {
        data = try readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.specifiedObjectCount,
          name: "CameraVendor/ReferenceApp SpecifiedObjectCount (0xD620)"
        )
        break
      } catch {
        guard allowBusyRetry, CameraVendorSpecifiedObjectCountRetryPolicy.shouldRetry(after: error, attempt: attempt) else {
          throw error
        }
        report(
          "[OBS] PTP_SPECIFIED_OBJECT_COUNT_RETRY " +
          "stage=\(stage) attempt=\(attempt + 1) reason=busy"
        )
        Thread.sleep(forTimeInterval: CameraVendorSpecifiedObjectCountRetryPolicy.retryDelaySeconds)
        try beforeBusyRetry()
        attempt += 1
      }
    }
    let hex = data.map { String(format: "%02x", $0) }.joined(separator: "")
    let value = data.count >= 4
      ? UInt32(data[0]) | (UInt32(data[1]) << 8) | (UInt32(data[2]) << 16) | (UInt32(data[3]) << 24)
      : nil
    report("[OBS] PTP_SPECIFIED_OBJECT_COUNT stage=\(stage) bytes=\(data.count) value=\(value.map(String.init) ?? "nil") hex=\(hex)")
    return value
  }

  func requestCameraVendorSpecifiedObjectHandles(
    stage: String = "default", exactLength: Bool = false,
    allowBusyRetry: Bool = true, beforeBusyRetry: () throws -> Void = {}
  ) throws -> [UInt32] {
    var attempt = 1
    let data: Data
    while true {
      do {
        data = try readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.specifiedObjectHandles,
          name: "CameraVendor/ReferenceApp SpecifiedObjectHandles (0xD621)"
        )
        break
      } catch {
        guard allowBusyRetry, CameraVendorSpecifiedObjectCountRetryPolicy.shouldRetry(
          after: error, attempt: attempt
        ) else { throw error }
        report(
          "[OBS] PTP_SPECIFIED_OBJECT_HANDLES_BUSY_RETRY " +
          "stage=\(stage) attempt=\(attempt + 1) reason=busy"
        )
        Thread.sleep(forTimeInterval: CameraVendorSpecifiedObjectCountRetryPolicy.retryDelaySeconds)
        try beforeBusyRetry()
        attempt += 1
      }
    }
    guard let handles = CameraVendorPtpDataParser.completeUInt32Array(from: data),
          !exactLength || data.count == 4 + 4 * handles.count else {
      throw CameraVendorGalleryError.malformedDirectory
    }
    cameraVendorSpecifiedObjectHandles = handles
    report(
      CameraDiagnosticPayloadSummary.specifiedHandles(
        stage: stage,
        rawData: data,
        handles: handles
      )
    )
    return handles
  }

  func readCameraVendorDeviceProperty(
    code: UInt32,
    name: String,
    timingHandler: ((CameraVendorDataCommandTiming, Int) -> Void)? = nil
  ) throws -> Data {
    report("读取 \(name)")
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.getDevicePropValue),
      parameters: [code],
      timingHandler: timingHandler
    )
    if code != CameraVendorDevicePropCode.specifiedObjectHandles {
      report(
        "[OBS] PTP_DEVICE_PROPERTY_DATA direction=cameraToApp " +
        "code=\(String(format: "0x%08X", code)) name=\(name) " +
        CameraDiagnosticPayloadSummary.controlSignal(
          name: "payload",
          direction: .cameraToApp,
          data: data
        )
      )
    }
    return data
  }

  func validateCameraVendorGalleryReadyMarker(_ context: Data) throws {
    let marker = CameraVendorPtpDataParser.cameraVendorGalleryContextValue(
      for: CameraVendorDevicePropCode.referenceAppGalleryReadyMarker,
      in: context
    )
    if CameraVendorReferenceAppGalleryReadyPolicy.isReady(marker: marker) {
      report("[OBS] PTP_D222_READY value=\(marker.map { String(format: "0x%04X", $0) } ?? "nil")")
      return
    }
    let actual = marker.map { String(format: "0x%04X", $0) } ?? "nil"
    if CameraVendorGalleryHandshakeDiagnosticPolicy.isD222ObservationOnly(
      hasSuccessfulPtpHandshake: true,
      marker: marker
    ) {
      report("[OBS] PTP_D222_NOT_READY_DIAGNOSTIC value=\(actual) expected=0x0992")
      return
    }
    report("[OBS] PTP_D222_NOT_READY_DIAGNOSTIC value=\(actual) expected=0x0992")
  }

  func littleEndianData(_ value: UInt16) -> Data {
    var littleEndian = value.littleEndian
    return withUnsafeBytes(of: &littleEndian) { Data($0) }
  }

  func littleEndianData(_ value: UInt32) -> Data {
    var littleEndian = value.littleEndian
    return withUnsafeBytes(of: &littleEndian) { Data($0) }
  }

  func cameraVendorPropValueDescription(_ data: Data) -> String {
    let hex = data.map { String(format: "%02x", $0) }.joined()
    if data.count >= 4 {
      let value = UInt32(data[0]) |
        (UInt32(data[1]) << 8) |
        (UInt32(data[2]) << 16) |
        (UInt32(data[3]) << 24)
      return "\(value) hex=\(hex)"
    }
    if data.count >= 2 {
      let value = UInt16(data[0]) | (UInt16(data[1]) << 8)
      return "\(value) hex=\(hex)"
    }
    return "bytes=\(data.count) hex=\(hex)"
  }
}
