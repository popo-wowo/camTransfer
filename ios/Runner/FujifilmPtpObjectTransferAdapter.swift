import Foundation

extension FujifilmPtpWireTransport {
  func storageIDs() throws -> [UInt32] {
    report("请求 storage IDs")
    let ids = CameraVendorPtpDataParser.uint32Array(
      from: try sendCommandForData(operationCode: UInt16(CameraVendorPtpOperationCode.getStorageIDs))
    )
    report("收到 storage IDs: \(ids.map(String.init).joined(separator: ", "))")
    return ids
  }

  func objectHandles(storageID: UInt32) throws -> [UInt32] {
    report("请求对象句柄，storageID \(storageID)")
    let handles = CameraVendorPtpDataParser.uint32Array(
      from: try sendCommandForData(
        operationCode: UInt16(CameraVendorPtpOperationCode.getObjectHandles),
        parameters: [storageID, UInt32(CameraVendorPtpConstants.allFormats), UInt32(bitPattern: Int32(-1))]
      )
    )
    report("收到对象句柄 \(handles.count) 个，storageID \(storageID)")
    return handles
  }

  func objectInfo(
    handle: UInt32,
    readTimeout: TimeInterval = 15
  ) throws -> CameraVendorCameraObjectInfo {
    report("请求对象信息 handle \(handle)")
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.getObjectInfo),
      parameters: [handle],
      readTimeout: readTimeout
    )
    let info = CameraVendorPtpDataParser.objectInfo(handle: Int(handle), data: data)
    report(
      "对象 \(handle): \(info.filename) \(info.formatLabel) " +
      "size=\(info.compressedSize) thumbSize=\(info.thumbCompressedSize) captureDate=\(info.captureDate)"
    )
    return info
  }

  func reservedReceiveObjectInfo() throws -> CameraVendorCameraObjectInfo {
    let handle = CameraVendorReferenceAppReservedReceiveProbePolicy.reservedObjectHandle
    report("[OBS] PTP_RESERVED_RECEIVE_READ_IMAGE_INFO_BEGIN handle=0x\(String(format: "%08X", handle))")
    let info = try objectInfo(handle: handle)
    report(
      "[OBS] PTP_RESERVED_RECEIVE_READ_IMAGE_INFO_OK " +
      "handle=\(info.handle) format=\(info.formatLabel) filename=\(info.filename) size=\(info.compressedSize)"
    )
    return info
  }

  func reservedReceiveDiagnosticObject() throws -> CameraVendorReservedReceiveDiagnosticResult {
    let handle = CameraVendorReferenceAppReservedReceiveProbePolicy.reservedObjectHandle
    let info = try reservedReceiveObjectInfo()

    let sample = try readObjectSample(
      handle: handle,
      byteCount: CameraVendorReferenceAppReservedReceiveProbePolicy.sampleReadBytes
    )
    report(
      "[OBS] PTP_RESERVED_RECEIVE_READ_IMAGE_SAMPLE_OK " +
      "handle=0x\(String(format: "%08X", handle)) bytes=\(sample.count)"
    )
    return CameraVendorReservedReceiveDiagnosticResult(
      objectInfo: info,
      sampleByteCount: sample.count
    )
  }

  func cameraVendorLatestObjectInfo(
    preferredHandle: UInt32? = nil,
    readTimeout: TimeInterval = 15
  ) throws -> CameraVendorCameraObjectInfo {
    try prepareCameraVendorVendorGalleryCommands()
    let handle = preferredHandle ?? cameraVendorCurrentObjectHandleForLatestProbe()
      ?? CameraVendorReferenceAppCurrentImageContextPolicy.currentImageHandle
    report("请求 CameraVendor 专有图库首图信息 (0x9054, handle 0x\(String(format: "%08X", handle)))")
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.cameraVendorGetLatestObjectInfo),
      parameters: [handle],
      readTimeout: readTimeout
    )
    let info = CameraVendorPtpDataParser.cameraVendorVendorObjectInfo(handle: Int(handle), data: data)
    report("CameraVendor 专有图库首图: \(info.filename) \(info.formatLabel)")
    return info
  }

  func cameraVendorCurrentObjectHandleForLatestProbe() -> UInt32? {
    guard CameraVendorCatalogWireRequestPolicy.shouldReadCurrentObjectHandleBeforeLatestProbe else {
      return nil
    }
    if CameraVendorCatalogWireRequestPolicy.shouldReadCurrentObjectHandleViaObjectPropList,
       let currentHandle = try? readCameraVendorCurrentObjectHandleViaObjectPropList(),
       currentHandle != 0 {
      return currentHandle
    }
    do {
      if let currentHandle = try readCameraVendorCurrentObjectHandle(), currentHandle != 0 {
        return currentHandle
      }
    } catch {
      report("[OBS] PTP_CURRENT_OBJECT_HANDLE_FAILED error=\(error.localizedDescription)")
    }
    return nil
  }

  func readCameraVendorCurrentObjectHandleViaObjectPropList() throws -> UInt32? {
    report("尝试 MTP GetObjectPropList 读取当前对象 handle (0x9805 / 0xD22B)")
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.mtpGetObjectPropList),
      parameters: CameraVendorPtpPacketBuilder.mtpObjectPropListParameters(
        objectHandle: UInt32(bitPattern: -1),
        propertyCode: CameraVendorDevicePropCode.currentObjectHandle
      )
    )
    let hex = data.map { String(format: "%02x", $0) }.joined(separator: "")
    report("[OBS] PTP_OBJECT_PROP_LIST_D22B bytes=\(data.count) hex=\(hex)")
    guard data.count >= 16 else {
      return nil
    }
    let tail = data.count - 4
    let candidate =
      UInt32(data[tail]) |
      (UInt32(data[tail + 1]) << 8) |
      (UInt32(data[tail + 2]) << 16) |
      (UInt32(data[tail + 3]) << 24)
    report("[OBS] PTP_OBJECT_PROP_LIST_D22B_CANDIDATE_HANDLE value=0x\(String(format: "%08X", candidate))")
    return candidate
  }

  func readCameraVendorCurrentObjectHandle() throws -> UInt32? {
    report("读取 CameraVendor/ReferenceApp 当前对象 handle (0xD22B)")
    let data = try readCameraVendorDeviceProperty(
      code: CameraVendorDevicePropCode.currentObjectHandle,
      name: "CameraVendor/ReferenceApp 当前对象 handle (0xD22B)",
      timingHandler: { [weak self] timing, byteCount in
        self?.report(
          CameraVendorDataCommandTimingLogPolicy.completedMessage(
            operationCode: 0xD22B,
            handle: nil,
            byteCount: byteCount,
            timing: timing
          )
        )
      }
    )
    guard data.count >= 4 else {
      report("[OBS] PTP_CURRENT_OBJECT_HANDLE_SHORT bytes=\(data.count)")
      return nil
    }
    let handle = data.subdata(in: 0..<4).withUnsafeBytes { $0.load(as: UInt32.self).littleEndian }
    report("[OBS] PTP_CURRENT_OBJECT_HANDLE value=0x\(String(format: "%08X", handle))")
    return handle
  }

  func prepareCameraVendorVendorGalleryCommands() throws {
    report("CameraVendor/ReferenceApp 图库前置命令已按 ReferenceApp 顺序完成，直接请求 0x9054")
  }

  func reportCameraVendorGalleryContextMarker(_ context: Data) {
    let marker = CameraVendorPtpDataParser.cameraVendorGalleryContextValue(
      for: CameraVendorDevicePropCode.referenceAppGalleryReadyMarker,
      in: context
    )
    report(
      "CameraVendor/ReferenceApp 图库上下文 0xD222=" +
      (marker.map { String(format: "0x%04X", $0) } ?? "nil") +
      " (ReferenceApp ready=0x\(String(format: "%04X", CameraVendorReferenceAppGalleryReadyPolicy.readyMarker)))"
    )
  }

  func thumb(handle: UInt32) throws -> Data {
    try thumb(handle: handle, expectedSize: nil)
  }

  func thumb(handle: UInt32, expectedSize: UInt32?) throws -> Data {
    try thumbWithInfo(handle: handle, expectedSize: expectedSize).data
  }

  func thumbWithInfo(handle: UInt32, expectedSize: UInt32?) throws -> CameraVendorThumbnailFetchResult {
    let operationInterruptionGeneration = priorityDownloadInterruptionGeneration
    var standardGetThumbError: Error?
    if CameraVendorThumbnailFetchPolicy.shouldTryStandardGetThumbFirst {
      do {
        let result = try readStandardThumbnailObjectWithInfo(handle: handle)
        return CameraVendorThumbnailFetchResult(
          data: normalizedThumbnailData(result.data, handle: handle, source: "standardGetThumb"),
          objectInfo: result.objectInfo
        )
      } catch {
        standardGetThumbError = error
        report("[OBS] PTP_GET_THUMB_FALLBACK_TO_PARTIAL handle=0x\(String(format: "%08X", handle)) error=\(error.localizedDescription)")
      }
    }

    let wasInterruptedForPriorityDownload =
      priorityDownloadInterruptionGeneration != operationInterruptionGeneration
    guard CameraVendorThumbnailPriorityDownloadPolicy.shouldContinueToPartialPreviewFallback(
      afterPriorityDownloadInterruption: wasInterruptedForPriorityDownload,
      isConnected: isConnected
    ) else {
      report("[OBS] PTP_GET_THUMB_PARTIAL_FALLBACK_SKIPPED_FOR_PRIORITY_DOWNLOAD handle=0x\(String(format: "%08X", handle))")
      throw standardGetThumbError ?? CancellationError()
    }

    guard CameraVendorThumbnailFetchPolicy.shouldUsePartialPreviewFallback else {
    if let standardGetThumbError {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: Int(CameraVendorPtpOperationCode.getThumb),
        userInfo: [
          NSLocalizedDescriptionKey: standardGetThumbError.localizedDescription,
          "operationCode": NSNumber(value: UInt16(CameraVendorPtpOperationCode.getThumb)),
          NSUnderlyingErrorKey: standardGetThumbError
        ]
      )
    }
    throw NSError(
      domain: "FujifilmPtpWireTransport",
        code: Int(CameraVendorPtpOperationCode.getThumb),
        userInfo: [
          NSLocalizedDescriptionKey: "Thumbnail fallback is disabled"
        ]
      )
    }

    let data = try readPreviewObject(handle: handle, size: CameraVendorThumbnailFetchPolicy.partialPreviewReadSize)
    report("[OBS] PTP_STANDARD_PARTIAL_OBJECT_PREVIEW_EXPECTED handle=0x\(String(format: "%08X", handle)) expectedSize=\(expectedSize ?? 0) bytes=\(data.count)")
    return CameraVendorThumbnailFetchResult(
      data: normalizedThumbnailData(data, handle: handle, source: "standardPartialPreview"),
      objectInfo: nil
    )
  }

  func readStandardThumbnailObject(handle: UInt32) throws -> Data {
    try readStandardThumbnailObjectWithInfo(handle: handle).data
  }

  func readStandardThumbnailObjectWithInfo(handle: UInt32) throws -> CameraVendorThumbnailFetchResult {
    let primedObjectInfo = CameraVendorThumbnailFetchPolicy.shouldReadObjectInfoBeforeGetThumb
      ? primeThumbnailObjectContext(handle: handle)
      : nil

    report("[OBS] PTP_GET_THUMB_REQUEST handle=0x\(String(format: "%08X", handle))")
    let startedAt = Date()
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.getThumb),
      parameters: [handle],
      readTimeout: CameraVendorThumbnailFetchPolicy.standardGetThumbReadTimeoutSeconds
    )
    report(
      "[OBS] PTP_GET_THUMB_DATA bytes=\(data.count) handle=0x\(String(format: "%08X", handle)) " +
      "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000))"
    )
    guard data.count >= CameraVendorThumbnailFetchPolicy.minimumUsefulThumbnailBytes else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: Int(CameraVendorPtpOperationCode.getThumb),
        userInfo: [
          NSLocalizedDescriptionKey: "GetThumb returned too few bytes: \(data.count)"
        ]
      )
    }
    let resolvedObjectInfo = primedObjectInfo ?? recoverThumbnailObjectInfoAfterGetThumb(handle: handle)
    // The catalog merge keeps its confirmed identity fields. Carry ObjectInfo
    // with this thumbnail so format and orientation reach the renderer together.
    return try CameraVendorThumbnailResultPolicy.result(
      data: data,
      primedObjectInfo: resolvedObjectInfo
    )
  }

  func recoverThumbnailObjectInfoAfterGetThumb(
    handle: UInt32
  ) -> CameraVendorCameraObjectInfo? {
    let startedAt = Date()
    do {
      let info = try objectInfo(
        handle: handle,
        readTimeout: CameraVendorThumbnailFetchPolicy.postGetThumbObjectInfoReadTimeoutSeconds
      )
      report(
        "[OBS] PTP_GET_THUMB_CONTEXT_RECOVERED handle=0x\(String(format: "%08X", handle)) " +
        "format=0x\(String(format: "%04X", info.formatCode)) " +
        "orientation=\(info.orientation.map(String.init) ?? "unknown") " +
        "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000))"
      )
      return info
    } catch {
      report(
        "[OBS] PTP_GET_THUMB_CONTEXT_RECOVERY_FAILED handle=0x\(String(format: "%08X", handle)) " +
        "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000)) error=\(error.localizedDescription)"
      )
      return nil
    }
  }

  func primeThumbnailObjectContext(handle: UInt32) -> CameraVendorCameraObjectInfo? {
    let startedAt = Date()
    do {
      let info = try cameraVendorLatestObjectInfo(
        preferredHandle: handle,
        readTimeout: CameraVendorThumbnailFetchPolicy.objectInfoReadTimeoutSeconds
      )
      report(
        "[OBS] PTP_GET_THUMB_CONTEXT_PRIMED handle=0x\(String(format: "%08X", handle)) " +
        "format=0x\(String(format: "%04X", info.formatCode)) thumbBytes=\(info.thumbCompressedSize) " +
        "orientation=\(info.orientation.map(String.init) ?? "unknown") " +
        "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000))"
      )
      return info
    } catch {
      report(
        "[OBS] PTP_GET_THUMB_VENDOR_CONTEXT_PRIME_FAILED handle=0x\(String(format: "%08X", handle)) " +
        "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000)) error=\(error.localizedDescription)"
      )
      do {
        let fallbackStartedAt = Date()
        let info = try objectInfo(
          handle: handle,
          readTimeout: CameraVendorThumbnailFetchPolicy.objectInfoReadTimeoutSeconds
        )
        report(
          "[OBS] PTP_GET_THUMB_CONTEXT_PRIMED_STANDARD handle=0x\(String(format: "%08X", handle)) " +
          "format=0x\(String(format: "%04X", info.formatCode)) thumbBytes=\(info.thumbCompressedSize) " +
          "orientation=\(info.orientation.map(String.init) ?? "unknown") " +
          "elapsedMs=\(Int(Date().timeIntervalSince(fallbackStartedAt) * 1000))"
        )
        return info
      } catch {
        report(
          "[OBS] PTP_GET_THUMB_CONTEXT_PRIME_FAILED handle=0x\(String(format: "%08X", handle)) " +
          "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000)) error=\(error.localizedDescription)"
        )
        return nil
      }
    }
  }

  func readPreviewObject(handle: UInt32, size previewReadSize: UInt32) throws -> Data {
    let maximumBytes = UInt64(min(
      previewReadSize,
      CameraVendorPreviewImageReadPolicy.maximumScreenPreviewBytes
    ))
    var result = Data()
    var offset: UInt64 = 0
    var selectedReadSize = CameraVendorPreviewImageReadPolicy.initialReadSize
    var previousLastByte: UInt8?

    while offset < maximumBytes {
      let requestSize = CameraVendorPreviewImageReadPolicy.requestSize(
        remaining: maximumBytes - offset,
        selectedReadSize: selectedReadSize
      )
      report(
        "[OBS] PTP_STANDARD_PARTIAL_OBJECT_REQUEST purpose=preview " +
        "handle=0x\(String(format: "%08X", handle)) offset=\(offset) size=\(requestSize)"
      )
      let chunk: Data
      do {
        chunk = try sendCommandForData(
          operationCode: UInt16(CameraVendorPtpOperationCode.getPartialObject),
          parameters: CameraVendorPartialObjectRequestPolicy.standardPartialObjectParameters(
            handle: handle,
            offset: offset,
            size: requestSize
          )
        )
      } catch {
        if let fallback = CameraVendorPreviewImageReadPolicy.fallbackReadSize(after: selectedReadSize) {
          report(
            "[OBS] PTP_PREVIEW_PARTIAL_FALLBACK handle=0x\(String(format: "%08X", handle)) " +
            "offset=\(offset) from=\(selectedReadSize) to=\(fallback) error=\(error.localizedDescription)"
          )
          selectedReadSize = fallback
          continue
        }
        throw error
      }

      if chunk.isEmpty { break }
      result.append(chunk)
      offset += UInt64(chunk.count)
      let isComplete = CameraVendorPreviewImageReadPolicy.shouldStopAfterChunk(
        previousLastByte: previousLastByte,
        chunk: chunk,
        totalBytes: offset,
        maximumBytes: maximumBytes
      )
      report(
        "[OBS] PTP_STANDARD_PARTIAL_OBJECT_PREVIEW_CHUNK " +
        "handle=0x\(String(format: "%08X", handle)) offset=\(offset)/\(maximumBytes) " +
        "bytes=\(chunk.count) readSize=\(selectedReadSize) complete=\(isComplete)"
      )
      if isComplete || chunk.count < Int(requestSize) { break }
      previousLastByte = chunk.last
    }
    report("[OBS] PTP_STANDARD_PARTIAL_OBJECT_PREVIEW bytes=\(result.count) handle=0x\(String(format: "%08X", handle))")
    return result
  }

  func previewImage(handle: UInt32) throws -> Data {
    try previewImageWithInfo(handle: handle).data
  }

  func previewImageWithInfo(handle: UInt32) throws -> CameraVendorPreviewImageFetchResult {
    report("[OBS] PTP_PREVIEW_IMAGE_REQUEST handle=0x\(String(format: "%08X", handle))")
    try prepareTransferMode(
      .screenPreview,
      handle: handle,
      reason: "previewImage"
    )
    defer {
      do {
        try resetTransferMode(reason: "previewImageReset", handle: handle)
      } catch {
        report("[OBS] PTP_PREVIEW_IMAGE_RESET_FAILED handle=0x\(String(format: "%08X", handle)) error=\(error.localizedDescription)")
      }
    }
    let originalInfo = try objectInfo(handle: handle)
    var companionInfo: CameraVendorCameraObjectInfo?
    if let companionHandle = CameraVendorPreviewImageSourcePolicy.companionCandidateHandle(
      for: originalInfo
    ) {
      do {
        companionInfo = try objectInfo(handle: companionHandle)
      } catch {
        report(
          "[OBS] PTP_RAW_PREVIEW_COMPANION_REJECTED " +
          "rawHandle=0x\(String(format: "%08X", handle)) " +
          "candidateHandle=0x\(String(format: "%08X", companionHandle)) " +
          "reason=object-info-read-failed error=\(error.localizedDescription)"
        )
      }
    }
    guard let source = CameraVendorPreviewImageSourcePolicy.source(
      originalInfo: originalInfo,
      companionInfo: companionInfo
    ) else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: 22,
        userInfo: [NSLocalizedDescriptionKey: "Compressed preview size unavailable handle=\(handle) size=\(originalInfo.compressedSize)"]
      )
    }

    let image: Data
    let sourceDescription: String
    switch source {
    case .compressedObject(let previewHandle, let previewSize):
      if previewHandle != handle, let companionInfo {
        report(
          "[OBS] PTP_RAW_PREVIEW_COMPANION_SELECTED " +
          "rawHandle=0x\(String(format: "%08X", handle)) " +
          "companionHandle=0x\(String(format: "%08X", previewHandle)) " +
          "rawFilename=\(originalInfo.filename) companionFilename=\(companionInfo.filename) " +
          "companionFormat=\(companionInfo.formatLabel) companionSize=\(previewSize)"
        )
      }
      let data = try readPreviewObject(handle: previewHandle, size: previewSize)
      image = CameraVendorImageDataNormalizer.imageData(from: data)
      sourceDescription =
        "compressedObject sourceHandle=0x\(String(format: "%08X", previewHandle)) " +
        "rawBytes=\(data.count) readSize=\(previewSize)"
    case .standardThumbnail(let thumbnailHandle):
      if let companionInfo {
        report(
          "[OBS] PTP_RAW_PREVIEW_COMPANION_REJECTED " +
          "rawHandle=0x\(String(format: "%08X", handle)) " +
          "candidateHandle=0x\(String(format: "%08X", UInt32(clamping: companionInfo.handle))) " +
          "reason=metadata-mismatch rawFilename=\(originalInfo.filename) " +
          "candidateFilename=\(companionInfo.filename) candidateFormat=\(companionInfo.formatLabel) " +
          "candidateSize=\(companionInfo.compressedSize)"
        )
      }
      report(
        "[OBS] PTP_RAW_PREVIEW_THUMB_FALLBACK " +
        "handle=0x\(String(format: "%08X", thumbnailHandle)) " +
        "filename=\(originalInfo.filename) rawSize=\(originalInfo.compressedSize)"
      )
      let thumbnail = try readStandardThumbnailObjectWithInfo(handle: thumbnailHandle)
      image = normalizedThumbnailData(
        thumbnail.data,
        handle: thumbnailHandle,
        source: "rawPreviewStandardGetThumb"
      )
      sourceDescription = "standardThumbnail sourceHandle=0x\(String(format: "%08X", thumbnailHandle))"
    }

    guard CameraVendorPreviewImageValidationPolicy.isValidPreviewImageData(image) else {
      throw NSError(
        domain: "FujifilmPtpWireTransport",
        code: 23,
        userInfo: [
          NSLocalizedDescriptionKey: "Preview image invalid handle=\(handle) bytes=\(image.count) head=\(CameraVendorDownloadDataDiagnosticPolicy.headHex(from: image))"
        ]
      )
    }
    report(
      "[OBS] PTP_PREVIEW_IMAGE_COMPRESSED handle=0x\(String(format: "%08X", handle)) " +
      "imageBytes=\(image.count) \(sourceDescription) object=\(originalInfo.formatLabel)"
    )
    return CameraVendorPreviewImageFetchResult(data: image, objectInfo: originalInfo)
  }

  func readObjectSample(handle: UInt32, byteCount: UInt32) throws -> Data {
    report(
      "[OBS] PTP_STANDARD_PARTIAL_OBJECT_REQUEST purpose=reserved-receive-sample " +
      "handle=0x\(String(format: "%08X", handle)) offset=0 size=\(byteCount)"
    )
    let data = try sendCommandForData(
      operationCode: UInt16(CameraVendorPtpOperationCode.getPartialObject),
      parameters: CameraVendorPartialObjectRequestPolicy.standardPartialObjectParameters(
        handle: handle,
        offset: 0,
        size: byteCount
      )
    )
    report("[OBS] PTP_STANDARD_PARTIAL_OBJECT_SAMPLE bytes=\(data.count) handle=0x\(String(format: "%08X", handle))")
    return data
  }

  func readObjectByPartialObjects(
    handle: UInt32,
    expectedSize: UInt32?,
    purpose: String,
    usesFileDownloadChunks: Bool = true
  ) throws -> Data {
    var received = Data()
    if let expected = expectedSize, expected > 0 {
      // Pre-allocate so chunk appends don't trigger O(n) reallocations.
      received.reserveCapacity(Int(expected))
    }
    var offset: UInt64 = 0
    let expectedByteCount = expectedSize.map(UInt64.init)
    let maxByteCount = CameraVendorPartialObjectRequestPolicy.maximumReadableByteCount(
      expectedSize: expectedSize
    )
    var isJpegObject = false
    let startedAt = Date()
    let cachedReadSize = usesFileDownloadChunks
      ? originalTransferCapabilityStore.readSize(serialNumber: transferCapabilitySerialNumber)
      : nil
    let initialReadSize = CameraVendorTransferChunkProfile.preferredReadSize(
      cachedReadSize: cachedReadSize
    )
    var selectedReadSize = initialReadSize

    while offset < maxByteCount {
      let remaining = maxByteCount - offset
      let requestSize = usesFileDownloadChunks
        ? CameraVendorTransferChunkProfile.requestSize(
          remaining: remaining,
          selectedReadSize: selectedReadSize
        )
        : UInt32(min(UInt64(CameraVendorPartialObjectRequestPolicy.referenceAppInitialReadSize), remaining))
      let chunkStartedAt = Date()
      report(
        "[OBS] PTP_STANDARD_PARTIAL_OBJECT_REQUEST purpose=\(purpose) " +
        "handle=0x\(String(format: "%08X", handle)) offset=\(offset) size=\(requestSize) expected=\(expectedSize ?? 0)"
      )
      let parameters = CameraVendorPartialObjectRequestPolicy.standardPartialObjectParameters(
        handle: handle,
        offset: offset,
        size: requestSize
      )
      let chunk: Data
      do {
        chunk = usesFileDownloadChunks
          ? try sendCommandForData(
            operationCode: UInt16(CameraVendorPtpOperationCode.getPartialObject),
            parameters: parameters,
            readTimeout: CameraVendorPartialObjectRequestPolicy.fileDownloadReadTimeoutSeconds
          )
          : try sendCommandForData(
            operationCode: UInt16(CameraVendorPtpOperationCode.getPartialObject),
            parameters: parameters
          )
      } catch {
        if usesFileDownloadChunks,
           CameraVendorTransferChunkProfile.shouldFallback(
             after: error,
             sessionIsConnected: isConnected
           ), let fallbackReadSize = CameraVendorTransferChunkProfile.fallbackReadSize(
             after: selectedReadSize
           ) {
          selectedReadSize = fallbackReadSize
          continue
        }
        throw error
      }
      guard !chunk.isEmpty else {
        report("[OBS] PTP_STANDARD_PARTIAL_OBJECT_EMPTY handle=0x\(String(format: "%08X", handle)) offset=\(offset)")
        break
      }

      received.append(chunk)
      if offset == 0 {
        isJpegObject = CameraVendorJpegDataPolicy.hasStartMarker(CameraVendorImageDataNormalizer.imageData(from: received))
      }
      offset += UInt64(chunk.count)
      let chunkElapsedMs = Int(Date().timeIntervalSince(chunkStartedAt) * 1000)
      report(
        "[OBS] PTP_STANDARD_PARTIAL_OBJECT_CHUNK purpose=\(purpose) " +
        "handle=0x\(String(format: "%08X", handle)) chunkBytes=\(chunk.count) " +
        "totalBytes=\(received.count) chunkMs=\(chunkElapsedMs) " +
        "isJpeg=\(isJpegObject)"
      )

      let hasJpegEndMarker = CameraVendorJpegDataPolicy.hasEndMarker(received)
      if CameraVendorPartialObjectDownloadPolicy.shouldStopAfterChunk(
        totalBytes: received.count,
        expectedBytes: expectedByteCount,
        isJpegObject: isJpegObject,
        hasJpegEndMarker: hasJpegEndMarker
      ) {
        if usesFileDownloadChunks,
           CameraVendorOriginalTransferCompletionPolicy.shouldPersistCapability(
             totalBytes: received.count,
             expectedBytes: expectedByteCount,
             hasJpegEndMarker: hasJpegEndMarker
           ) {
          _ = persistOriginalTransferCapability(readSize: selectedReadSize)
        }
        let reason = hasJpegEndMarker ? "jpeg-eoi" : "expected-size"
        report(
          "[OBS] PTP_STANDARD_PARTIAL_OBJECT_COMPLETE reason=\(reason) " +
          "handle=0x\(String(format: "%08X", handle)) totalBytes=\(received.count) " +
          "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000))"
        )
        return received
      }
    }

    report(
      "[OBS] PTP_STANDARD_PARTIAL_OBJECT_COMPLETE reason=max-or-empty " +
      "handle=0x\(String(format: "%08X", handle)) totalBytes=\(received.count) " +
      "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000))"
    )
    return received
  }

  struct CameraVendorPartialObjectFileTransferResult {
    let byteCount: Int
    let requestToFirstByteMs: Int
    let socketReceiveMs: Int
    let fileWriteMs: Int
    let elapsedMs: Int
    let executor: String
    let initialReadSize: UInt32
    let finalReadSize: UInt32
    let fallbackCount: Int
  }

  func readObjectByPartialObjectsToFile(
    handle: UInt32,
    expectedSize: UInt32?,
    fileURL: URL,
    purpose: String,
    formatLabel: String,
    downloadMode: CameraVendorTransferDownloadMode,
    cancellationGeneration: UInt64,
    negotiatedReadSize: UInt32?
  ) throws -> CameraVendorPartialObjectFileTransferResult {
    FileManager.default.createFile(atPath: fileURL.path, contents: nil)
    let handleForWriting = try FileHandle(forWritingTo: fileURL)
    defer {
      try? handleForWriting.close()
    }

    var offset: UInt64 = 0
    var totalBytes = 0
    let expectedByteCount = expectedSize.map(UInt64.init)
    let maxByteCount = CameraVendorPartialObjectRequestPolicy.maximumReadableByteCount(
      expectedSize: expectedSize
    )
    let startedAt = Date()
    let cachedReadSize = originalTransferCapabilityStore.readSize(
      serialNumber: transferCapabilitySerialNumber
    )
    let initialReadSize = CameraVendorTransferChunkProfile.preferredReadSize(
      cachedReadSize: cachedReadSize
    )
    let capabilitySource = cachedReadSize == nil ? "maximum" : "cached"
    var chunkState = CameraVendorAdaptiveDownloadChunkState(readSize: initialReadSize)
    var fallbackCount = 0
    var requestToFirstByteMs = 0
    var socketReceiveMs = 0
    var fileWriteMs = 0

    if CameraVendorOriginalReadImageExecutorPolicy.shouldUse(
      downloadMode: downloadMode,
      purpose: purpose
    ) {
      let dedicatedInitialReadSize = CameraVendorOriginalReadImageExecutorPolicy.initialReadSize(
        cachedReadSize: cachedReadSize,
        negotiatedReadSize: negotiatedReadSize
      )
      let dedicatedProfileSource = CameraVendorOriginalReadImageExecutorPolicy.profileSource(
        negotiatedReadSize: negotiatedReadSize
      )
      report(
        "[OBS] PTP_DOWNLOAD_REQUEST_PROFILE " +
        "handle=0x\(String(format: "%08X", handle)) d235=\(negotiatedReadSize ?? 0) " +
        "selectedReadSize=\(dedicatedInitialReadSize) source=\(dedicatedProfileSource)"
      )
      let executor = CameraVendorOriginalReadImageExecutor(
        nextTransactionID: {
          self.transactionID += 1
          return self.transactionID
        },
        sendRequest: { transactionID, requestedHandle, requestedOffset, requestedSize in
          self.report(
            "[OBS] PTP_ORIGINAL_READ_IMAGE_REQUEST purpose=\(purpose) " +
            "handle=0x\(String(format: "%08X", requestedHandle)) transaction=\(transactionID) " +
            "offset=\(requestedOffset) size=\(requestedSize) expected=\(expectedSize ?? 0)"
          )
          try self.sendOriginalReadImageRequest(
            transactionID: transactionID,
            handle: requestedHandle,
            offset: requestedOffset,
            size: requestedSize
          )
        },
        receivePayloadAndResponse: { transactionID, expectedMaximum, sink in
          let chunk = try self.receiveOriginalReadImagePayloadAndResponse(
            transactionID: transactionID,
            expectedMaximum: expectedMaximum,
            fileHandle: sink,
            readTimeout: CameraVendorPartialObjectRequestPolicy.fileDownloadReadTimeoutSeconds
          )
          return chunk
        },
        cancellationCheck: {
          try self.throwIfActiveDownloadCancelled(since: cancellationGeneration)
        },
        fallbackReadSize: { error, currentReadSize, _ in
          guard CameraVendorTransferChunkProfile.shouldFallback(
            after: error,
            sessionIsConnected: self.isConnected
          ) else {
            return nil
          }
          return CameraVendorTransferChunkProfile.fallbackReadSize(after: currentReadSize)
        },
        report: { self.report($0) }
      )
      let callerThreadID = pthread_mach_thread_np(pthread_self())
      let result = try originalTransferWorker.execute {
        let workerThreadID = pthread_mach_thread_np(pthread_self())
        self.report(
          "[OBS] PTP_ORIGINAL_TRANSFER_WORKER_BEGIN " +
          "handle=0x\(String(format: "%08X", handle)) " +
          "callerThread=\(callerThreadID) workerThread=\(workerThreadID)"
        )
        defer {
          self.report(
            "[OBS] PTP_ORIGINAL_TRANSFER_WORKER_END " +
            "handle=0x\(String(format: "%08X", handle)) " +
            "workerThread=\(workerThreadID)"
          )
        }
        return try executor.execute(
          handle: handle,
          expectedByteCount: expectedByteCount,
          maximumByteCount: maxByteCount,
          initialReadSize: dedicatedInitialReadSize,
          maximumRequestSize: negotiatedReadSize,
          transferWindow: negotiatedReadSize,
          fileHandle: handleForWriting,
          withSerializedLease: { body in
            try self.withSerializedCommand {
              try body()
            }
          }
        )
      }
      let capabilityPersisted = CameraVendorOriginalTransferCompletionPolicy.shouldPersistCapability(
        totalBytes: result.byteCount,
        expectedBytes: expectedByteCount,
        hasJpegEndMarker: false
      ) ? persistOriginalTransferCapability(readSize: result.finalReadSize) : false
      let speedMBps = result.elapsedMs > 0
        ? (Double(result.byteCount) / 1_048_576.0) / (Double(result.elapsedMs) / 1000.0)
        : 0
      let headHex = CameraVendorDownloadDataDiagnosticPolicy.headHex(from: result.prefix)
      let ftypOffset = CameraVendorDownloadDataDiagnosticPolicy.firstFtypOffset(in: result.prefix)
      report(
        "[OBS] PTP_ORIGINAL_RECEIVE_CADENCE " +
        "handle=0x\(String(format: "%08X", handle)) " +
        "pollWaitMs=\(result.receiveCadence.pollWaitMs) " +
        "maxPollWaitMs=\(result.receiveCadence.maxPollWaitMs) " +
        "pollWaitCount=\(result.receiveCadence.pollWaitCount) " +
        "immediatePollCount=\(result.receiveCadence.immediatePollCount) " +
        "recvCallCount=\(result.receiveCadence.recvCallCount)"
      )
      report(
        "[OBS] PTP_ORIGINAL_READ_IMAGE_HEAD purpose=\(purpose) " +
        "handle=0x\(String(format: "%08X", handle)) bytes=\(result.byteCount) " +
        "head=\(headHex) ftypOffset=\(ftypOffset.map(String.init) ?? "nil")"
      )
      report(
        "[OBS] PTP_DOWNLOAD_FILE_TIMING executor=original-read-image " +
        "handle=0x\(String(format: "%08X", handle)) format=\(formatLabel) mode=\(downloadMode) " +
        "bytes=\(result.byteCount) initialReadSize=\(dedicatedInitialReadSize) finalReadSize=\(result.finalReadSize) " +
        "fallbackCount=\(result.fallbackCount) capabilitySource=\(dedicatedProfileSource) " +
        "capabilityPersisted=\(capabilityPersisted) requestToFirstByteMs=\(result.requestToFirstByteMs) " +
        "socketReceiveMs=\(result.socketReceiveMs) fileWriteMs=\(result.fileWriteMs) " +
        "elapsedMs=\(result.elapsedMs) speedMBps=\(String(format: "%.2f", speedMBps))"
      )
      return CameraVendorPartialObjectFileTransferResult(
        byteCount: result.byteCount,
        requestToFirstByteMs: result.requestToFirstByteMs,
        socketReceiveMs: result.socketReceiveMs,
        fileWriteMs: result.fileWriteMs,
        elapsedMs: result.elapsedMs,
        executor: "original-read-image",
        initialReadSize: dedicatedInitialReadSize,
        finalReadSize: result.finalReadSize,
        fallbackCount: result.fallbackCount
      )
    }

    while offset < maxByteCount {
      try throwIfActiveDownloadCancelled(since: cancellationGeneration)
      let remaining = maxByteCount - offset
      let requestSize = CameraVendorDownloadWindowPolicy.requestSize(
        offset: offset,
        remaining: remaining,
        selectedReadSize: chunkState.readSize,
        transferWindow: negotiatedReadSize
      )
      let chunkStartedAt = Date()
      report(
        "[OBS] PTP_STANDARD_PARTIAL_OBJECT_FILE_REQUEST purpose=\(purpose) " +
        "handle=0x\(String(format: "%08X", handle)) offset=\(offset) size=\(requestSize) " +
        "adaptiveReadSize=\(chunkState.readSize) strategy=\(CameraVendorAdaptiveDownloadChunkPolicy.strategyName) " +
        "slowLargeChunks=\(chunkState.consecutiveSlowLargeChunks) expected=\(expectedSize ?? 0)"
      )
      let streamedChunk: CameraVendorFileCommandResult
      do {
        streamedChunk = try sendCommandForFileData(
          operationCode: UInt16(CameraVendorPtpOperationCode.getPartialObject),
          parameters: CameraVendorPartialObjectRequestPolicy.standardPartialObjectParameters(
            handle: handle,
            offset: offset,
            size: requestSize
          ),
          fileHandle: handleForWriting,
          readTimeout: CameraVendorPartialObjectRequestPolicy.fileDownloadReadTimeoutSeconds
        )
      } catch {
        if CameraVendorTransferChunkProfile.shouldFallback(
          after: error,
          sessionIsConnected: isConnected
        ), let fallbackReadSize = CameraVendorTransferChunkProfile.fallbackReadSize(after: chunkState.readSize) {
          let previousReadSize = chunkState.readSize
          chunkState.readSize = fallbackReadSize
          chunkState.consecutiveFastChunks = 0
          fallbackCount += 1
          report(
            "[OBS] PTP_STANDARD_PARTIAL_OBJECT_FILE_FALLBACK_READ_SIZE " +
            "handle=0x\(String(format: "%08X", handle)) offset=\(offset) " +
            "from=\(previousReadSize) to=\(chunkState.readSize) " +
            "error=\(error.localizedDescription)"
          )
          continue
        }
        throw error
      }
      requestToFirstByteMs += streamedChunk.requestToFirstByteMs
      socketReceiveMs += streamedChunk.socketReceiveMs
      fileWriteMs += streamedChunk.fileWriteMs
      try throwIfActiveDownloadCancelled(since: cancellationGeneration)
      guard streamedChunk.byteCount > 0 else {
        report("[OBS] PTP_STANDARD_PARTIAL_OBJECT_FILE_EMPTY handle=0x\(String(format: "%08X", handle)) offset=\(offset)")
        break
      }
      if offset == 0 {
        let headHex = CameraVendorDownloadDataDiagnosticPolicy.headHex(from: streamedChunk.prefix)
        let ftypOffset = CameraVendorDownloadDataDiagnosticPolicy.firstFtypOffset(in: streamedChunk.prefix)
        report(
          "[OBS] PTP_STANDARD_PARTIAL_OBJECT_FILE_HEAD purpose=\(purpose) " +
          "handle=0x\(String(format: "%08X", handle)) bytes=\(streamedChunk.byteCount) " +
          "head=\(headHex) ftypOffset=\(ftypOffset.map(String.init) ?? "nil")"
        )
      }
      totalBytes += streamedChunk.byteCount
      offset += UInt64(streamedChunk.byteCount)
      let chunkElapsedMs = Int(Date().timeIntervalSince(chunkStartedAt) * 1000)
      let previousReadSize = chunkState.readSize
      CameraVendorAdaptiveDownloadChunkPolicy.recordChunk(
        byteCount: streamedChunk.byteCount,
        elapsedMs: chunkElapsedMs,
        state: &chunkState
      )
      if previousReadSize != chunkState.readSize {
        report(
          "[OBS] PTP_ADAPTIVE_CHUNK_SIZE_CHANGED purpose=\(purpose) " +
          "handle=0x\(String(format: "%08X", handle)) from=\(previousReadSize) " +
          "to=\(chunkState.readSize) strategy=\(CameraVendorAdaptiveDownloadChunkPolicy.strategyName) " +
          "chunkBytes=\(streamedChunk.byteCount) chunkMs=\(chunkElapsedMs)"
        )
      }
      report(
          "[OBS] PTP_STANDARD_PARTIAL_OBJECT_FILE_CHUNK purpose=\(purpose) " +
          "handle=0x\(String(format: "%08X", handle)) chunkBytes=\(streamedChunk.byteCount) totalBytes=\(totalBytes) " +
        "chunkMs=\(chunkElapsedMs) nextReadSize=\(chunkState.readSize) " +
        "slowLargeChunks=\(chunkState.consecutiveSlowLargeChunks)"
      )
      if let expectedByteCount, UInt64(totalBytes) >= expectedByteCount {
        let capabilityPersisted = CameraVendorOriginalTransferCompletionPolicy.shouldPersistCapability(
          totalBytes: totalBytes,
          expectedBytes: expectedByteCount,
          hasJpegEndMarker: false
        ) ? persistOriginalTransferCapability(readSize: chunkState.readSize) : false
        let elapsedMs = Int(Date().timeIntervalSince(startedAt) * 1000)
        let speedMBps = elapsedMs > 0
          ? (Double(totalBytes) / 1_048_576.0) / (Double(elapsedMs) / 1000.0)
          : 0
        report(
          "[OBS] PTP_DOWNLOAD_FILE_TIMING handle=0x\(String(format: "%08X", handle)) " +
            "format=\(formatLabel) mode=\(downloadMode) bytes=\(totalBytes) " +
            "initialReadSize=\(initialReadSize) finalReadSize=\(chunkState.readSize) " +
            "fallbackCount=\(fallbackCount) capabilitySource=\(capabilitySource) " +
            "capabilityPersisted=\(capabilityPersisted) requestToFirstByteMs=\(requestToFirstByteMs) " +
            "socketReceiveMs=\(socketReceiveMs) fileWriteMs=\(fileWriteMs) " +
            "elapsedMs=\(elapsedMs) speedMBps=\(String(format: "%.2f", speedMBps))"
        )
        report(
          "[OBS] PTP_STANDARD_PARTIAL_OBJECT_FILE_COMPLETE reason=expected-size " +
          "handle=0x\(String(format: "%08X", handle)) totalBytes=\(totalBytes) " +
          "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000)) finalReadSize=\(chunkState.readSize)"
        )
        return CameraVendorPartialObjectFileTransferResult(
          byteCount: totalBytes,
          requestToFirstByteMs: requestToFirstByteMs,
          socketReceiveMs: socketReceiveMs,
          fileWriteMs: fileWriteMs,
          elapsedMs: elapsedMs,
          executor: "standard-partial-object",
          initialReadSize: initialReadSize,
          finalReadSize: chunkState.readSize,
          fallbackCount: fallbackCount
        )
      }
    }

    let elapsedMs = Int(Date().timeIntervalSince(startedAt) * 1000)
    let speedMBps = elapsedMs > 0
      ? (Double(totalBytes) / 1_048_576.0) / (Double(elapsedMs) / 1000.0)
      : 0
    report(
      "[OBS] PTP_DOWNLOAD_FILE_TIMING handle=0x\(String(format: "%08X", handle)) " +
        "format=\(formatLabel) mode=\(downloadMode) bytes=\(totalBytes) " +
        "initialReadSize=\(initialReadSize) finalReadSize=\(chunkState.readSize) " +
        "fallbackCount=\(fallbackCount) capabilitySource=\(capabilitySource) " +
        "capabilityPersisted=false requestToFirstByteMs=\(requestToFirstByteMs) " +
        "socketReceiveMs=\(socketReceiveMs) fileWriteMs=\(fileWriteMs) " +
        "elapsedMs=\(elapsedMs) speedMBps=\(String(format: "%.2f", speedMBps))"
    )
    report(
      "[OBS] PTP_STANDARD_PARTIAL_OBJECT_FILE_COMPLETE reason=max-or-empty " +
      "handle=0x\(String(format: "%08X", handle)) totalBytes=\(totalBytes) " +
      "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000)) finalReadSize=\(chunkState.readSize)"
    )
    return CameraVendorPartialObjectFileTransferResult(
      byteCount: totalBytes,
      requestToFirstByteMs: requestToFirstByteMs,
      socketReceiveMs: socketReceiveMs,
      fileWriteMs: fileWriteMs,
      elapsedMs: elapsedMs,
      executor: "standard-partial-object",
      initialReadSize: initialReadSize,
      finalReadSize: chunkState.readSize,
      fallbackCount: fallbackCount
    )
  }

  func persistOriginalTransferCapability(readSize: UInt32) -> Bool {
    let serial = transferCapabilitySerialNumber?
      .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    guard !serial.isEmpty, serial != "-" else {
      return false
    }
    originalTransferCapabilityStore.persist(
      readSize: readSize,
      serialNumber: serial
    )
    return true
  }

  func normalizedThumbnailData(_ data: Data, handle: UInt32, source: String) -> Data {
    let normalized = CameraVendorImageDataNormalizer.imageData(from: data)
    let rawHead = data.prefix(16).map { String(format: "%02x", $0) }.joined()
    let normalizedHead = normalized.prefix(16).map { String(format: "%02x", $0) }.joined()
    report(
      "[OBS] PTP_THUMB_DATA source=\(source) handle=0x\(String(format: "%08X", handle)) " +
      "rawBytes=\(data.count) normalizedBytes=\(normalized.count) rawHead=\(rawHead) normalizedHead=\(normalizedHead)"
    )
    return normalized
  }

  func object(handle: UInt32) throws -> Data {
    try sendCommandForData(operationCode: UInt16(CameraVendorPtpOperationCode.getObject), parameters: [handle])
  }

  func object(handle: UInt32, expectedSize: UInt32?) throws -> Data {
    do {
      if CameraVendorOriginalDownloadPolicy.shouldDownloadUsingPartialObjectFallback {
        return try downloadObjectByPartialObjectFallback(handle: handle, cachedExpectedSize: expectedSize)
      }

      guard CameraVendorOriginalDownloadPolicy.shouldAttemptStandardGetObjectDownload else {
        report(
          "[OBS] PTP_DOWNLOAD_STANDARD_GET_OBJECT_DISABLED " +
          "handle=0x\(String(format: "%08X", handle)) expectedSize=\(expectedSize ?? 0)"
        )
        throw NSError(
          domain: "FujifilmPtpWireTransport",
          code: Int(CameraVendorPtpOperationCode.getObject),
          userInfo: [
            NSLocalizedDescriptionKey: "原图下载需要 ReferenceApp ReadImage 传输链，已暂时阻止标准 GetObject 以避免卡死"
          ]
        )
      }

      var shouldResetForceCompression = false
      defer {
        if shouldResetForceCompression {
          do {
            try resetTransferMode(reason: "download-reset", handle: handle)
          } catch {
            report("[OBS] PTP_DOWNLOAD_RESET_FORCE_COMPRESSION_FAILED error=\(error.localizedDescription)")
          }
        }
      }
      if CameraVendorOriginalDownloadPolicy.shouldSetForceCompressionBeforeStandardGetObject {
        shouldResetForceCompression = try prepareTransferMode(
          .originalDownload,
          handle: handle,
          reason: "download"
        )
      } else {
        report("[OBS] PTP_DOWNLOAD_SKIP_FORCE_COMPRESSION_BEFORE_GET_OBJECT")
      }
      return try sendCommandForData(operationCode: UInt16(CameraVendorPtpOperationCode.getObject), parameters: [handle])
    } catch {
      report("[OBS] PTP_GET_OBJECT_FAILED handle=0x\(String(format: "%08X", handle)) expectedSize=\(expectedSize ?? 0) error=\(error.localizedDescription)")
      throw error
    }
  }

  func downloadObjectByPartialObjectFallback(
    handle: UInt32,
    cachedExpectedSize: UInt32?
  ) throws -> Data {
    report(
      "[OBS] PTP_DOWNLOAD_PARTIAL_FALLBACK_BEGIN " +
      "handle=0x\(String(format: "%08X", handle)) cachedExpectedSize=\(cachedExpectedSize ?? 0)"
    )
    var shouldResetRealInfo = false
    var shouldResetForceCompression = false
    defer {
      if shouldResetRealInfo {
        do {
          let resetResponse = try sendCommandWithData(
            operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
            parameters: [CameraVendorDevicePropCode.imageCompressionRealInfo],
            data: CameraVendorOriginalDownloadPolicy.correctFileSizePayload(enabled: false)
          )
          report("[OBS] PTP_DOWNLOAD_RESET_REAL_INFO_ZERO response=0x\(String(format: "%04X", resetResponse.responseCode))")
        } catch {
          report("[OBS] PTP_DOWNLOAD_RESET_REAL_INFO_ZERO_FAILED error=\(error.localizedDescription)")
        }
      }
      if shouldResetForceCompression {
        do {
          try resetTransferMode(
            reason: "download-partial-fallback-reset",
            handle: handle
          )
        } catch {
          report("[OBS] PTP_DOWNLOAD_RESET_FORCE_COMPRESSION_ZERO_FAILED error=\(error.localizedDescription)")
        }
      }
    }
    do {
      _ = try readCameraVendorDeviceProperty(
        code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
        name: "CameraVendor/ReferenceApp EventsList before file download (0xD212)"
      )
      if CameraVendorOriginalDownloadPolicy.shouldSetForceCompressionBeforeFileDownload(
        formatLabel: "UNKNOWN",
        cachedExpectedSize: cachedExpectedSize
      ) {
        shouldResetForceCompression = try prepareTransferMode(
          .originalDownload,
          handle: handle,
          reason: "download-partial-fallback-prepare"
        )
      }
      if CameraVendorOriginalDownloadPolicy.shouldReadCompressionCutOffBeforeFreshFileInfo(
        formatLabel: "UNKNOWN",
        cachedExpectedSize: cachedExpectedSize
      ) {
        _ = try readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.compressionCutOff,
          name: "CameraVendor CompressionCutOff/PartialSize (0xD235)"
        )
      }
      if CameraVendorOriginalDownloadPolicy.shouldSetCorrectFileSizeBeforeFileDownload(
        formatLabel: "UNKNOWN",
        cachedExpectedSize: cachedExpectedSize
      ) {
        let realInfoResponse = try sendCommandWithData(
          operationCode: UInt16(CameraVendorPtpOperationCode.setDevicePropValue),
          parameters: [CameraVendorDevicePropCode.imageCompressionRealInfo],
          data: CameraVendorOriginalDownloadPolicy.correctFileSizePayload(enabled: true)
        )
        shouldResetRealInfo = true
        report("[OBS] PTP_DOWNLOAD_SET_REAL_INFO_ONE response=0x\(String(format: "%04X", realInfoResponse.responseCode))")
      } else {
        report("[OBS] PTP_DOWNLOAD_SKIP_REAL_INFO_ONE reason=reference-app-fast-start")
      }

      let freshInfo = try objectInfo(
        handle: handle,
        readTimeout: CameraVendorPartialObjectRequestPolicy.fileDownloadReadTimeoutSeconds
      )
      if CameraVendorOriginalDownloadPolicy.shouldReadCompressionCutOffAfterFreshFileInfo(
        formatLabel: freshInfo.formatLabel,
        cachedExpectedSize: cachedExpectedSize
      ) {
        _ = try readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.compressionCutOff,
          name: "CameraVendor CompressionCutOff/PartialSize (0xD235)"
        )
      }
      let expectedSize = freshInfo.compressedSize.nonzero ?? cachedExpectedSize
      report(
        "[OBS] PTP_DOWNLOAD_PARTIAL_FALLBACK_INFO " +
        "handle=0x\(String(format: "%08X", handle)) format=\(freshInfo.formatLabel) " +
        "filename=\(freshInfo.filename) expectedSize=\(expectedSize ?? 0)"
      )
      let data = try readObjectByPartialObjects(
        handle: handle,
        expectedSize: expectedSize,
        purpose: "download"
      )
      report(
        "[OBS] PTP_DOWNLOAD_PARTIAL_FALLBACK_COMPLETE " +
        "handle=0x\(String(format: "%08X", handle)) bytes=\(data.count)"
      )
      return CameraVendorImageDataNormalizer.imageData(from: data)
    } catch {
      report("[OBS] PTP_DOWNLOAD_PARTIAL_FALLBACK_FAILED handle=0x\(String(format: "%08X", handle)) error=\(error.localizedDescription)")
      throw error
    }
  }

  func objectData(
    handle: UInt32,
    expectedSize: UInt32?,
    formatLabel: String = "JPG",
    downloadMode: CameraVendorTransferDownloadMode = .original
  ) throws -> (data: Data, info: CameraVendorCameraObjectInfo?) {
    let cachedExpectedSize = expectedSize
    let startedAt = Date()
    var prepMs = 0
    var freshInfoMs = 0
    var readMs = 0
    var normalizeMs = 0
    var shouldResetTransferMode = false
    defer {
      if shouldResetTransferMode {
        do {
          try resetTransferMode(reason: "download-data-reset", handle: handle)
        } catch {
          report(
            "[OBS] PTP_DOWNLOAD_DATA_RESET_MODE_FAILED " +
            "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) " +
            "error=\(error.localizedDescription)"
          )
        }
      }
    }
    do {
      report(
        "[OBS] PTP_DOWNLOAD_DATA_PREPARE_BEGIN " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) " +
        "cachedFormat=\(formatLabel) cachedExpectedSize=\(expectedSize ?? 0)"
      )
      let prepStartedAt = Date()
      if CameraVendorOriginalDownloadPolicy.shouldReadReferenceAppContextBeforeDataDownload() {
        _ = try? readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.referenceAppGalleryObjectContext,
          name: "CameraVendor/ReferenceApp EventsList before data download (0xD212)"
        )
      } else {
        report("[OBS] PTP_DOWNLOAD_DATA_SKIP_D212_CONTEXT reason=data-download-uses-photo-path")
      }
      if CameraVendorOriginalDownloadPolicy.shouldReadCompressionCutOffBeforeDataDownload() {
        _ = try readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.compressionCutOff,
          name: "CameraVendor CompressionCutOff/PartialSize before data download (0xD235)"
        )
      } else {
        report("[OBS] PTP_DOWNLOAD_DATA_SKIP_D235_CONTEXT reason=data-download-uses-object-info-size")
      }
      shouldResetTransferMode = try prepareTransferMode(
        physicalPurpose(for: downloadMode),
        handle: handle,
        reason: "download-data-prepare"
      )
      prepMs = Int(Date().timeIntervalSince(prepStartedAt) * 1000)
      let shouldUseCachedInfo = CameraVendorOriginalDownloadPolicy.shouldUseCachedObjectInfoForDataDownload(
        formatLabel: formatLabel,
        cachedExpectedSize: cachedExpectedSize,
        mode: downloadMode
      )
      let info: CameraVendorCameraObjectInfo?
      let expectedSize: UInt32?
      let sizeSource: String
      if shouldUseCachedInfo {
        info = nil
        expectedSize = cachedExpectedSize
        sizeSource = "cached-object-info"
      } else {
        let freshInfoStartedAt = Date()
        let freshInfo = try objectInfo(
          handle: handle,
          readTimeout: CameraVendorPartialObjectRequestPolicy.fileDownloadReadTimeoutSeconds
        )
        freshInfoMs = Int(Date().timeIntervalSince(freshInfoStartedAt) * 1000)
        info = freshInfo
        let sizeResolution = CameraVendorDownloadSizeSourcePolicy.resolution(
          freshSize: freshInfo.compressedSize,
          cachedSize: cachedExpectedSize
        )
        expectedSize = sizeResolution.size
        sizeSource = sizeResolution.label
      }
      report(
        "[OBS] PTP_DOWNLOAD_DATA_INFO " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) format=\(info?.formatLabel ?? formatLabel) " +
        "filename=\(info?.filename ?? "cached") expectedSize=\(expectedSize ?? 0) cachedExpectedSize=\(cachedExpectedSize ?? 0) " +
        "freshSize=\(info?.compressedSize ?? 0) sizeSource=\(sizeSource) freshProbe=\(!shouldUseCachedInfo)"
      )
      let readStartedAt = Date()
      let data = try readObjectByPartialObjects(
        handle: handle,
        expectedSize: expectedSize,
        purpose: "download-data",
        usesFileDownloadChunks: true
      )
      readMs = Int(Date().timeIntervalSince(readStartedAt) * 1000)
      let normalizeStartedAt = Date()
      let normalizedData = CameraVendorImageDataNormalizer.imageData(from: data)
      normalizeMs = Int(Date().timeIntervalSince(normalizeStartedAt) * 1000)
      let totalMs = Int(Date().timeIntervalSince(startedAt) * 1000)
      report(
        "[OBS] PTP_DOWNLOAD_DATA_TIMING " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) " +
        "bytes=\(normalizedData.count) prepMs=\(prepMs) freshInfoMs=\(freshInfoMs) " +
        "readMs=\(readMs) normalizeMs=\(normalizeMs) totalMs=\(totalMs) " +
        "sizeSource=\(sizeSource)"
      )
      report(
        "[OBS] PTP_DOWNLOAD_DATA_COMPLETE " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) bytes=\(normalizedData.count) " +
        "elapsedMs=\(totalMs)"
      )
      return (normalizedData, info)
    } catch {
      throw error
    }
  }

  func objectFile(
    handle: UInt32,
    cachedInfo: CameraVendorCameraObjectInfo?,
    downloadMode: CameraVendorTransferDownloadMode = .original
  ) throws -> (
    fileURL: URL,
    info: CameraVendorCameraObjectInfo,
    timing: CameraVendorOriginalFileTransferTiming
  ) {
    let cancellationGeneration = activeDownloadCancellation.snapshot()
    let matchingCachedInfo = cachedInfo?.handle == Int(handle) ? cachedInfo : nil
    let cachedExpectedSize = matchingCachedInfo?.compressedSize.nonzero
    let cachedFilename = matchingCachedInfo?.filename ?? "CamTransfer-\(handle).bin"
    var temporaryFileURL: URL?
    let startedAt = Date()
    var prepareMs = 0
    do {
      report(
        "[OBS] PTP_DOWNLOAD_FILE_PREPARE_BEGIN " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) " +
        "cachedExpectedSize=\(cachedExpectedSize ?? 0)"
      )
      let prepareStartedAt = Date()
      try throwIfActiveDownloadCancelled(since: cancellationGeneration)
      let didPrepareBatchMode = try prepareDownloadModeForPriorityBatch(
        downloadMode,
        handle: handle,
        reason: "download-batch-prepare"
      )
      report(
        "[OBS] PTP_DOWNLOAD_FILE_BATCH_MODE " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) " +
        "prepared=\(didPrepareBatchMode)"
      )
      let freshInfo = try objectInfo(
        handle: handle,
        readTimeout: CameraVendorPartialObjectRequestPolicy.fileDownloadReadTimeoutSeconds
      )
      let info = freshInfo.mergingMissingDownloadMetadata(from: matchingCachedInfo)
      let downloadFormatLabel = info.formatLabel
      let downloadFilename = info.filename
      let resolvedFilename = downloadFilename.isEmpty ? cachedFilename : downloadFilename
      let fileExtension = ((resolvedFilename as NSString).pathExtension.isEmpty
        ? "bin"
        : (resolvedFilename as NSString).pathExtension)
      let fileURL = FileManager.default.temporaryDirectory
        .appendingPathComponent(UUID().uuidString)
        .appendingPathExtension(fileExtension)
      temporaryFileURL = fileURL
      let sizeResolution = CameraVendorDownloadSizeSourcePolicy.resolution(
        freshSize: freshInfo.compressedSize,
        cachedSize: cachedExpectedSize
      )
      let expectedSize = sizeResolution.size
      let sizeSource = sizeResolution.label
      let compressionCutOffData: Data?
      do {
        compressionCutOffData = try readCameraVendorDeviceProperty(
          code: CameraVendorDevicePropCode.compressionCutOff,
          name: "CameraVendor CompressionCutOff/PartialSize (0xD235)"
        )
      } catch {
        // D235 is an observed transfer capability. An unsupported property
        // falls back to the safe profile. Transport and session errors still
        // escape to the normal recoverable-failure path.
        guard CameraVendorOriginalReadImageExecutorPolicy.isUnsupportedCompressionCutOffError(error) else {
          throw error
        }
        compressionCutOffData = nil
        report(
          "[OBS] PTP_DOWNLOAD_D235_UNAVAILABLE " +
          "reason=unsupported-property fallback=safe-4mb"
        )
      }
      let d235RawReadSize = compressionCutOffData.flatMap(CameraVendorOriginalReadImageExecutorPolicy.rawReadSize(from:))
      let d235NegotiatedReadSize = compressionCutOffData.flatMap(CameraVendorOriginalReadImageExecutorPolicy.negotiatedReadSize(from:))
      report(
        "[OBS] PTP_DOWNLOAD_D235_PROFILE " +
        "handle=0x\(String(format: "%08X", handle)) raw=\(d235RawReadSize ?? 0) " +
        "selected=\(d235NegotiatedReadSize ?? 0) " +
        "source=\(CameraVendorOriginalReadImageExecutorPolicy.profileSource(negotiatedReadSize: d235NegotiatedReadSize))"
      )
      report(
        "[OBS] PTP_DOWNLOAD_FILE_INFO " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) format=\(downloadFormatLabel) " +
        "filename=\(downloadFilename) expectedSize=\(expectedSize ?? 0) cachedExpectedSize=\(cachedExpectedSize ?? 0) " +
        "freshSize=\(freshInfo.compressedSize) resolvedSize=\(info.compressedSize) " +
        "sizeSource=\(sizeSource) freshProbe=true"
      )
      prepareMs = Int(Date().timeIntervalSince(prepareStartedAt) * 1000)
      let readResult = try readObjectByPartialObjectsToFile(
        handle: handle,
        expectedSize: expectedSize,
        fileURL: fileURL,
        purpose: "download-file",
        formatLabel: downloadFormatLabel,
        downloadMode: downloadMode,
        cancellationGeneration: cancellationGeneration,
        negotiatedReadSize: d235NegotiatedReadSize
      )
      let transferMs = Int(Date().timeIntervalSince(startedAt) * 1000)
      let commandGapMs = max(
        0,
        readResult.elapsedMs - readResult.requestToFirstByteMs - readResult.socketReceiveMs - readResult.fileWriteMs
      )
      let timing = CameraVendorOriginalFileTransferTiming(
        byteCount: readResult.byteCount,
        prepareMs: prepareMs,
        requestToFirstByteMs: readResult.requestToFirstByteMs,
        socketReceiveMs: readResult.socketReceiveMs,
        fileWriteMs: readResult.fileWriteMs,
        commandGapMs: commandGapMs,
        transferMs: transferMs,
        executor: readResult.executor,
        d235ReadSize: d235NegotiatedReadSize,
        initialReadSize: readResult.initialReadSize,
        finalReadSize: readResult.finalReadSize,
        fallbackCount: readResult.fallbackCount
      )
      report(
        "[OBS] PTP_DOWNLOAD_FILE_COMPLETE " +
        "handle=0x\(String(format: "%08X", handle)) mode=\(downloadMode) bytes=\(readResult.byteCount) " +
        "prepareMs=\(prepareMs) elapsedMs=\(transferMs)"
      )
      return (fileURL, info, timing)
    } catch {
      if let temporaryFileURL {
        try? FileManager.default.removeItem(at: temporaryFileURL)
      }
      throw error
    }
  }
}
