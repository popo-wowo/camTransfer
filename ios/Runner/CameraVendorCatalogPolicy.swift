import Foundation

enum CameraVendorSpecifiedObjectSnapshotPolicy {
  static let shouldCompareBeforeAndAfterEmptySearchMode = false
}

typealias CameraVendorSpecifiedObjectDateGroup = CameraGalleryDateGroup

/// A malformed table has no usable capabilities. A malformed *bounded* value
/// only removes that property. Never turn unknown or duplicate fields into writes.
enum CameraVendorSearchDescriptorParser {
  static func parse(_ data: Data) -> GalleryCapabilities? {
    var reader = CameraVendorRecordReader(data)
    guard let count = reader.dword(), Int(count) <= reader.remaining / 9 else { return nil }
    var records: [UInt16: CameraVendorRecordReader] = [:]
    var seen = Set<UInt16>()
    for _ in 0..<count {
      guard var record = reader.record(), let code = record.word(), record.remaining >= 3 else { return nil }
      records[code] = seen.insert(code).inserted ? record : nil
    }

    var result = GalleryCapabilities()
    for (code, var record) in records {
      guard let type = record.word(), let access = record.byte(), access <= 1 else { continue }
      if code == 0xD602, type == 0xFFFF {
        guard record.string() != nil, record.string() != nil, record.byte() == 2,
              let size = record.word(), Int(size) <= record.remaining else { continue }
        var folders: [String] = []
        for _ in 0..<size {
          guard let folder = record.string() else { break }
          folders.append(folder)
        }
        guard folders.count == Int(size) else { continue }
        result.folderNames = folders
      } else {
        guard (0xD603...0xD605).contains(code), type == 4 || type == 6 else { continue }
        let width = type == 4 ? 2 : 4
        guard record.take(2 * width) != nil, record.byte() == 1,
              record.take(width) != nil,
              let maximum = type == 4 ? record.word().map(UInt32.init) : record.dword(),
              record.take(width) != nil else { continue }
        switch code {
        case 0xD603: result.ratingMask = UInt16(maximum & 0x3F)
        case 0xD604: result.formatMask = UInt16(maximum & 0x1F)
        case 0xD605: result.subjectMask = maximum & 0x7F
        default: continue
        }
      }
      result.propertyDataTypes[code] = type
      if access == 1 { result.writableProperties.insert(code) }
    }
    return result
  }
}

enum CameraVendorSlotPolicy {
  static func status(from data: Data) -> UInt8? {
    guard data.count == 1, let value = data.first, (0...7).contains(value) else { return nil }
    return value
  }

  static func targetStatus(current: UInt8?, slot: Int) -> UInt8? {
    guard let current else { return nil }
    switch (current, slot) {
    case (1, 2), (3, 2), (5, 2): return current + 1
    case (2, 1), (4, 1), (6, 1): return current - 1
    default: return nil
    }
  }

  // Fujirama's gallery branch treats 1...7 as a multi-slot status and
  // enters the single-slot branch only for the explicit zero status. Unknown
  // or malformed values remain unclassified and must not select either path.
  static func isMultiSlotStatus(_ status: UInt8?) -> Bool {
    guard let status else { return false }
    return (1...7).contains(status)
  }

  static func isSingleSlotStatus(_ status: UInt8?) -> Bool {
    status == 0
  }
}

enum CameraVendorSingleSlotGalleryPolicy {
  // Values recovered from Fujirama 2.1.0 AOT constant pool and branch audit.
  static let currentObjectPollBudgetSeconds: TimeInterval = 6
  static let currentObjectPollIntervalSeconds: TimeInterval = 0.25
  static let currentImageHandle: UInt32 = 0x10000001
}

struct CameraVendorFolderPattern: Equatable {
  let value: String

  init?(suffixes: Set<String>) {
    guard !suffixes.isEmpty, suffixes.count <= 36,
          suffixes.allSatisfy({ suffix in
            suffix.utf8.count == 5 && suffix.utf8.allSatisfy {
              (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 95
            }
          }) else { return nil }
    value = suffixes.sorted().map { "*" + $0 }.joined(separator: ",")
  }
}

enum CameraVendorSearchModeAllCondition: Equatable {
  case uint16(propertyCode: UInt16, value: UInt16)
  case uint32(propertyCode: UInt16, value: UInt32)
  case folders(CameraVendorFolderPattern)
}

struct GalleryCameraMutationError: LocalizedError {
  let message: String
  let contextInvalidated: Bool
  var confirmedSlot: Int? = nil
  var restoredCatalog: CameraVendorCatalogSnapshot? = nil

  var errorDescription: String? { message }
}

struct CameraVendorGallerySearchMode {
  let original: Data
  let applied: Data
}

enum CameraVendorGalleryError: LocalizedError {
  case unsupported
  case malformedDirectory
  case invalidBackup
  case contextUnknown
  case mediaUnavailable
  case slotUnknown

  var errorDescription: String? {
    switch self {
    case .unsupported: return "当前相机无法执行所选条件或卡槽操作"
    case .malformedDirectory: return "相机返回的目录不完整"
    case .invalidBackup: return "无法确认相机原有筛选条件"
    case .contextUnknown: return "无法确认当前相机目录，请重新连接"
    case .mediaUnavailable: return "相机存储介质不可用"
    case .slotUnknown: return "无法确认当前卡槽，请重新连接"
    }
  }
}

enum CameraVendorGalleryFilterEncoder {
  static func conditions(
    for selection: GalleryCameraConditions,
    formats: CameraMediaFormatSelection,
    capabilities: GalleryCapabilities
  ) throws -> [CameraVendorSearchModeAllCondition] {
    var result: [CameraVendorSearchModeAllCondition] = []
    func appendMask(_ code: UInt16, _ value: UInt32, supported: UInt32) throws {
      guard capabilities.writableProperties.contains(code),
            value != 0, value & supported == value else { throw CameraVendorGalleryError.unsupported }
      switch capabilities.propertyDataTypes[code] {
      case 4 where value <= UInt16.max:
        result.append(.uint16(propertyCode: code, value: UInt16(value)))
      case 6:
        result.append(.uint32(propertyCode: code, value: value))
      default: throw CameraVendorGalleryError.unsupported
      }
    }

    guard !selection.isEmpty else { throw CameraVendorGalleryError.unsupported }
    if !selection.folders.isEmpty {
      let known = Set((capabilities.folderNames ?? []).filter { $0.count >= 5 }.map { String($0.suffix(5)) })
      guard selection.folders.isSubset(of: known), capabilities.writableProperties.contains(0xD602),
            capabilities.propertyDataTypes[0xD602] == 0xFFFF,
            let folders = CameraVendorFolderPattern(suffixes: selection.folders) else {
        throw CameraVendorGalleryError.unsupported
      }
      result.append(.folders(folders))
    }
    if !selection.ratings.isEmpty {
      guard selection.ratings.allSatisfy({ (0...5).contains($0) }) else { throw CameraVendorGalleryError.unsupported }
      let mask = selection.ratings.reduce(UInt32(0)) { $0 | (1 << $1) }
      try appendMask(0xD603, mask, supported: UInt32(capabilities.ratingMask ?? 0))
    }
    if !formats.specificFormats.isEmpty {
      let supported = capabilities.formatMask ?? 0
      var mask: UInt16 = 0
      var requestedFormats = formats.specificFormats
      let videoFormats: Set<CameraMediaFormat> = [.mov, .mp4]
      // `.video` from older persisted intents is canonicalized to MOV+MP4.
      // If a body declares only one of those two masks, keep the legacy union
      // usable by applying the supported video subset. Explicit MOV or MP4
      // selections still go through the strict per-format branch below.
      if videoFormats.isSubset(of: requestedFormats) {
        let supportedVideo = supported & (
          CameraVendorSearchModeAllPayload.movObjectFormatMask |
            CameraVendorSearchModeAllPayload.mp4ObjectFormatMask
        )
        guard supportedVideo != 0 else { throw CameraVendorGalleryError.unsupported }
        mask |= supportedVideo
        requestedFormats.subtract(videoFormats)
      }
      for format in requestedFormats {
        switch format {
        case .jpg: mask |= CameraVendorSearchModeAllPayload.jpegObjectFormatMask
        case .heif: mask |= CameraVendorSearchModeAllPayload.heifObjectFormatMask
        case .raw: mask |= CameraVendorSearchModeAllPayload.rawObjectFormatMask
        case .mov: mask |= CameraVendorSearchModeAllPayload.movObjectFormatMask
        case .mp4: mask |= CameraVendorSearchModeAllPayload.mp4ObjectFormatMask
        case .video:
          let video = supported & (CameraVendorSearchModeAllPayload.movObjectFormatMask |
            CameraVendorSearchModeAllPayload.mp4ObjectFormatMask)
          guard video != 0 else { throw CameraVendorGalleryError.unsupported }
          mask |= video
        }
      }
      try appendMask(0xD604, UInt32(mask), supported: UInt32(supported))
    }
    if !selection.subjects.isEmpty {
      guard selection.subjects.allSatisfy({ (1...64).contains($0) && $0.nonzeroBitCount == 1 }) else { throw CameraVendorGalleryError.unsupported }
      let mask = selection.subjects.reduce(UInt32(0)) { $0 | UInt32($1) }
      try appendMask(0xD605, mask, supported: capabilities.subjectMask ?? 0)
    }
    return result
  }
}

enum CameraVendorWirelessRealFileFormat {
  static let heif: UInt16 = 0x3812
}

enum CameraVendorCatalogMembershipPolicy: Equatable {
  case direct
  /// D604=X returns a broad directory; subtract the baseline (ALL) handles
  /// to isolate the format-specific handles that are NOT in the initial catalog.
  case subtractBaseline
}

struct CameraVendorCatalogQuery: Equatable {
  let conditions: [CameraVendorSearchModeAllCondition]
  let label: String
  let membershipPolicy: CameraVendorCatalogMembershipPolicy

  init(
    conditions: [CameraVendorSearchModeAllCondition],
    label: String,
    membershipPolicy: CameraVendorCatalogMembershipPolicy = .direct
  ) {
    self.conditions = conditions
    self.label = label
    self.membershipPolicy = membershipPolicy
  }
}

struct CameraVendorCatalogSnapshot: Equatable {
  let dateGroups: [CameraVendorSpecifiedObjectDateGroup]
  let orderedHandles: [UInt32]
  let items: [CameraVendorGalleryItem]
  var capabilities = GalleryCapabilities()
  // Only the validated list after a rejected date index carries this count.
  var verifiedCountWithoutDateIndex: UInt32? = nil
}

enum CameraVendorCatalogTransportEvidencePolicy {
  static func provesTransportLost(_ error: Error) -> Bool {
    CameraTransportFailureDispositionPolicy.disposition(for: error, context: .catalog) == .sessionTerminal
  }
}

enum CameraVendorCatalogTransactionExecutor {
  static func execute<Output>(
    backup: () throws -> Data,
    perform: () throws -> Output,
    restore: (Data) throws -> Void
  ) throws -> Output {
    let savedSearchMode: Data
    do {
      savedSearchMode = try backup()
    } catch {
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: error.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: CameraVendorCatalogTransportEvidencePolicy.provesTransportLost(error),
        responseEvidence: CameraGalleryCatalogResponseEvidence(error: error)
      )
    }

    let primaryResult: Result<Output, Error>
    do {
      primaryResult = .success(try perform())
    } catch {
      primaryResult = .failure(error)
    }

    let restorationError: Error?
    do {
      try restore(savedSearchMode)
      restorationError = nil
    } catch {
      restorationError = error
    }

    switch (primaryResult, restorationError) {
    case let (.success(result), nil):
      return result
    case let (.success, restorationError?):
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: "目录读取已完成，但 SearchMode 恢复失败",
        restorationMessage: restorationError.localizedDescription,
        provesTransportLost: true
      )
    case let (.failure(primaryError), nil):
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: primaryError.localizedDescription,
        restorationMessage: nil,
        provesTransportLost: CameraVendorCatalogTransportEvidencePolicy.provesTransportLost(primaryError),
        responseEvidence: CameraGalleryCatalogResponseEvidence(error: primaryError)
      )
    case let (.failure(primaryError), restorationError?):
      throw CameraGalleryCatalogTransactionFailure(
        primaryMessage: primaryError.localizedDescription,
        restorationMessage: restorationError.localizedDescription,
        provesTransportLost: true,
        responseEvidence: CameraGalleryCatalogResponseEvidence(error: primaryError)
      )
    }
  }
}

enum CameraVendorSearchModeAllPayload {
  static let objectFormatPropertyCode: UInt16 = 0xD604
  static let jpegObjectFormatMask: UInt16 = 0x0001
  static let heifObjectFormatMask: UInt16 = 0x0002
  static let movObjectFormatMask: UInt16 = 0x0004
  static let mp4ObjectFormatMask: UInt16 = 0x0008
  static let rawObjectFormatMask: UInt16 = 0x0010

  static var stillImageObjectFormatMask: UInt16 {
    jpegObjectFormatMask | heifObjectFormatMask | rawObjectFormatMask
  }

  static var allObjectFormatMask: UInt16 {
    jpegObjectFormatMask | heifObjectFormatMask | movObjectFormatMask | mp4ObjectFormatMask | rawObjectFormatMask
  }

  static func objectFormatMaskPayload(_ mask: UInt16) -> Data {
    payload(for: [.uint16(propertyCode: objectFormatPropertyCode, value: mask)])
  }

  static func payload(for conditions: [CameraVendorSearchModeAllCondition]) -> Data {
    var data = Data()
    data.append(littleEndian(UInt32(conditions.count)))
    for condition in conditions {
      switch condition {
      case let .uint16(propertyCode, value):
        data.append(littleEndian(UInt32(8)))
        data.append(littleEndian(propertyCode))
        data.append(littleEndian(value))
      case let .uint32(propertyCode, value):
        data.append(littleEndian(UInt32(10)))
        data.append(littleEndian(propertyCode))
        data.append(littleEndian(value))
      case let .folders(pattern):
        let units = pattern.value.utf16
        data.append(littleEndian(UInt32(7 + (units.count + 1) * 2)))
        data.append(littleEndian(UInt16(0xD602)))
        data.append(UInt8(units.count + 1))
        for unit in units { data.append(littleEndian(unit)) }
        data.append(littleEndian(UInt16(0)))
      }
    }
    return data
  }

  private static func littleEndian(_ value: UInt16) -> Data {
    var little = value.littleEndian
    return withUnsafeBytes(of: &little) { Data($0) }
  }

  private static func littleEndian(_ value: UInt32) -> Data {
    var little = value.littleEndian
    return withUnsafeBytes(of: &little) { Data($0) }
  }
}

enum CameraVendorSearchModeAllReadback {
  /// Camera readback expands omitted fields to their zero/default values.
  /// Preserve unknown records byte-for-byte when comparing restored conditions.
  static func activeValues(_ data: Data) -> [UInt16: Data]? {
    var reader = CameraVendorRecordReader(data)
    guard let count = reader.dword(), Int(count) <= reader.remaining / 6 else { return nil }
    var seen = Set<UInt16>()
    var values: [UInt16: Data] = [:]
    for _ in 0..<count {
      guard var record = reader.record(), let code = record.word(), seen.insert(code).inserted,
            let raw = record.take(record.remaining) else { return nil }
      var value = CameraVendorRecordReader(raw)
      switch code {
      case 0xD601, 0xD602:
        guard let string = value.string(), value.remaining == 0 else { return nil }
        if string.isEmpty { continue }
      case 0xD603...0xD605:
        guard raw.count == 2 || raw.count == 4 else { return nil }
        if raw.allSatisfy({ $0 == 0 }) { continue }
      default: break
      }
      values[code] = raw
    }
    guard reader.remaining == 0 else { return nil }
    return values
  }

  static func isDefault(_ data: Data) -> Bool {
    activeValues(data)?.isEmpty == true
  }

  static func uint16Value(propertyCode: UInt16, from data: Data) -> UInt16? {
    guard data.count >= 4 else { return nil }
    let count = Int(readUInt32LE(data, at: 0))
    guard count >= 0, count <= 32 else { return nil }
    var offset = 4
    for _ in 0..<count {
      guard offset + 8 <= data.count else { return nil }
      let recordLength = Int(readUInt32LE(data, at: offset))
      guard recordLength >= 8,
            offset + recordLength <= data.count else { return nil }
      let recordProperty = readUInt16LE(data, at: offset + 4)
      if recordProperty == propertyCode {
        return readUInt16LE(data, at: offset + 6)
      }
      offset += recordLength
    }
    return nil
  }

  private static func readUInt16LE(_ data: Data, at offset: Int) -> UInt16 {
    UInt16(data[offset]) | (UInt16(data[offset + 1]) << 8)
  }

  private static func readUInt32LE(_ data: Data, at offset: Int) -> UInt32 {
    UInt32(data[offset]) |
      (UInt32(data[offset + 1]) << 8) |
      (UInt32(data[offset + 2]) << 16) |
      (UInt32(data[offset + 3]) << 24)
  }
}

enum CameraVendorCatalogSnapshotValidationPolicy {
  static func isPublishable(
    declaredCount: UInt32?,
    dateGroups: [CameraVendorSpecifiedObjectDateGroup],
    orderedHandles: [UInt32]
  ) -> Bool {
    guard let declaredCount, Int(declaredCount) == orderedHandles.count,
          dateGroups.reduce(UInt64(0), { $0 + UInt64($1.objectCount) }) == UInt64(declaredCount),
          Set(orderedHandles).count == orderedHandles.count else {
      return false
    }
    return true
  }
}

enum CameraVendorSubtractBaselineValidationPolicy {
  static func isolatedHandles(
    baseline: CameraVendorSpecifiedObjectSnapshot,
    format: CameraVendorSpecifiedObjectSnapshot
  ) -> [UInt32]? {
    guard CameraVendorCatalogSnapshotValidationPolicy.isPublishable(
      declaredCount: baseline.declaredCount,
      dateGroups: baseline.dateGroups,
      orderedHandles: baseline.handles
    ), CameraVendorCatalogSnapshotValidationPolicy.isPublishable(
      declaredCount: format.declaredCount,
      dateGroups: format.dateGroups,
      orderedHandles: format.handles
    ) else {
      return nil
    }
    let baselineHandles = Set(baseline.handles)
    let formatHandles = Set(format.handles)
    guard baselineHandles.isSubset(of: formatHandles) else { return nil }
    return format.handles.filter { !baselineHandles.contains($0) }
  }
}

enum CameraVendorSearchModeDescRetryPolicy {
  static let maxAttempts = 3
  static let retryableResponseCode = 0x2019

  static func retryDelaySeconds(afterFailedAttempt attempt: Int) -> TimeInterval {
    0.5 * TimeInterval(attempt)
  }

  static func shouldRetry(error: Error) -> Bool {
    let nsError = error as NSError
    return nsError.domain == "FujifilmPtpWireTransport" && nsError.code == retryableResponseCode
  }
}

enum CameraVendorCatalogWireRequestPolicy {
  static let shouldReadCurrentObjectHandleViaObjectPropList = false
  static let shouldReadCurrentObjectHandleBeforeSpecifiedList = false
  // Fujirama's initial unfiltered catalog and both XApp captures read the
  // gallery event context after 9053 and before D620/D621. Keep this limited
  // to the initial catalog route. Filtered catalog transactions have a
  // separate backup/write/read/restore protocol and do not inherit it.
  static let shouldRefreshGalleryContextBeforeSpecifiedList = true
  static let shouldReadCurrentObjectHandleBeforeLatestProbe = true
}

enum CameraVendorSpecifiedObjectEmptySnapshotRecoveryPolicy {
  static let maxRetryCount = 1
  static let retryDelaySeconds: TimeInterval = 1.5

  static func shouldRetry(
    count: UInt32?,
    handles: [UInt32],
    retryCount: Int,
    isRequiredPrimaryList: Bool = true
  ) -> Bool {
    isRequiredPrimaryList && (count ?? 0) == 0 && handles.isEmpty && retryCount < maxRetryCount
  }
}

enum CameraVendorInitialListPolicy {
  // Fujirama 0x10a0658 and 0xedbea8. Only a completed error response
  // qualifies for the recovery pause. Empty results use a separate budget.
  static let responseRecoveryDelay: TimeInterval = 0.2
  static let conflictBudget: TimeInterval = 6
  static let conflictInterval: TimeInterval = 0.5

  static func referenceCount(dateTotal: UInt64, slot: UInt8?, d222: UInt32?, scopeChanged: Bool) -> UInt64 {
    guard CameraVendorSlotPolicy.isSingleSlotStatus(slot), !scopeChanged else { return dateTotal }
    return max(dateTotal, UInt64(d222 ?? 0))
  }
}

enum CameraVendorSpecifiedObjectCountRetryPolicy {
  // Fujirama's property helper retries a busy D620/D621 read up to five
  // total attempts with a 100ms delay. This is scoped to a typed 0x2019
  // response and does not retry transport, framing, or transaction errors.
  static let maxAttempts = 5
  static let retryDelaySeconds: TimeInterval = 0.1

  static func shouldRetry(after error: Error, attempt: Int) -> Bool {
    CameraVendorSearchModeDescRetryPolicy.shouldRetry(error: error) && attempt < maxAttempts
  }
}

enum CameraVendorSpecifiedObjectHandleRecoveryPolicy {
  static let maxRetryCount = 1
  static let retryDelaySeconds: TimeInterval = 0.5

  static func shouldRetry(
    declaredCount: UInt32?,
    handles: [UInt32],
    retryCount: Int
  ) -> Bool {
    guard retryCount < maxRetryCount,
          let declaredCount,
          declaredCount > UInt32(handles.count) else {
      return false
    }
    return true
  }
}

enum CameraVendorReferenceAppCurrentImageContextPolicy {
  static let currentImageHandle: UInt32 = 0x10000001
  // These are optional XApp context probes, not GalleryReady prerequisites.
  // Keeping them off the blocking bootstrap avoids poisoning the serialized
  // command socket when a camera does not answer the synthetic latest handle.
  static let shouldPrimeBeforeImageHandleList = false
  static let shouldPrimeThumbnailBeforeSearchDescription = false

  static func shouldAttemptCurrentImagePrime(galleryReadyMarker: UInt32?) -> Bool {
    return shouldPrimeBeforeImageHandleList
      && CameraVendorReferenceAppGalleryReadyPolicy.shouldContinueToLatestObjectProbe(
        marker: galleryReadyMarker
      )
  }

  static func shouldPrimeThumbnailAfterImageContextPrime(imagePrimeSucceeded: Bool) -> Bool {
    shouldPrimeThumbnailBeforeSearchDescription && imagePrimeSucceeded
  }
}
