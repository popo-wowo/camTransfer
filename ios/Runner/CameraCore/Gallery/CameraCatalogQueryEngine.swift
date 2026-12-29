import Foundation

struct CameraCatalogResolution: Equatable, @unchecked Sendable {
  let membershipSnapshot: CameraGalleryCatalogSnapshot
  let snapshot: CameraGalleryCatalogSnapshot
  let authoritativeObjectInfos: [Int: CameraGalleryObjectInfoResult]
}

enum CameraCatalogQueryProgress: Equatable, Sendable {
  case queryingCatalog
}

actor CameraCatalogQueryEngine {
  // One engine belongs to one immutable directory epoch. The same handle can
  // describe a different object after a slot or persistent search change.
  private var activeSearch: GalleryCameraMembership?
  private var isMutatingCamera = false
  private var mutationGeneration: UInt64 = 0

  nonisolated let sessionEpoch: UUID

  private let source: CameraCatalogQuerySource
  private let accessGate: CameraCatalogAccessGate
  private var isInvalidated = false
  private var membershipItemsByCacheKey: [GalleryCameraMembership: [CameraGalleryCatalogItem]] = [:]

  init(
    source: CameraCatalogQuerySource,
    sessionEpoch: UUID = UUID(),
    accessGate: CameraCatalogAccessGate = CameraCatalogAccessGate()
  ) {
    self.source = source
    self.sessionEpoch = sessionEpoch
    self.accessGate = accessGate
  }

  func invalidate() {
    isInvalidated = true
    membershipItemsByCacheKey.removeAll(keepingCapacity: false)
  }

  func clearMembershipCache() {
    membershipItemsByCacheKey.removeAll(keepingCapacity: false)
  }

  func setCameraMutationInProgress(_ busy: Bool) {
    guard busy != isMutatingCamera else { return }
    mutationGeneration &+= 1
    isMutatingCamera = busy
  }

  /// Only called on a new directory epoch with the result of the exclusive
  /// mutation. A cache miss must never trigger an unfiltered query in this mode.
  @discardableResult
  func installPostSwitchSnapshot(
    _ snapshot: CameraGalleryCatalogSnapshot,
    intent: CameraGalleryFilterIntent
  ) -> Bool {
    guard !isInvalidated, !isMutatingCamera else { return false }
    let key = intent.cameraMembership
    activeSearch = key.conditions.isEmpty ? nil : key
    membershipItemsByCacheKey = [key: snapshot.items]
    return true
  }

  func resolve(
    rule: CameraMediaFilterRule,
    owner: CameraCatalogAccessOwner,
    downloadedHandles: Set<Int>,
    cameraConditions: GalleryCameraConditions = .empty,
    usesInitialCatalogStrategy: Bool = false,
    onProgress: (@MainActor @Sendable (CameraCatalogQueryProgress) -> Void)? = nil
  ) async throws -> CameraCatalogResolution {
    try checkActive()
    let generation = mutationGeneration
    let cacheKey = GalleryCameraMembership(rule.formats, conditions: cameraConditions)
    if let activeSearch {
      guard owner == .gallery(sessionEpoch), activeSearch == cacheKey else {
        throw CancellationError()
      }
    }
    if let membershipItems = membershipItemsByCacheKey[cacheKey] {
      return makeResolution(
        membershipItems: membershipItems,
        rule: rule,
        downloadedHandles: downloadedHandles
      )
    }
    // Advanced changes are admitted as exclusive session mutations by Runtime.
    // Only the already installed membership may be projected here.
    guard cameraConditions.isEmpty else { throw CancellationError() }
    let lease = try await accessGate.acquire(owner: owner)
    do {
      try checkActive(generation)
      if let membershipItems = membershipItemsByCacheKey[cacheKey] {
        await lease.release()
        try checkActive(generation)
        return makeResolution(
          membershipItems: membershipItems,
          rule: rule,
          downloadedHandles: downloadedHandles
        )
      }
      await onProgress?(.queryingCatalog)
      try checkActive(generation)
      let resolution: CameraCatalogResolution
      switch CameraFilterEngine.plan(for: rule.formats) {
      case .allCatalog:
        resolution = try await resolveAllCatalog(
          rule: rule,
          downloadedHandles: downloadedHandles,
          usesInitialCatalogStrategy: usesInitialCatalogStrategy
        )
      case .exactFormats(let formats), .subtractBaseline(let formats):
        resolution = try await resolveSelectedFormats(
          formats,
          rule: rule,
          downloadedHandles: downloadedHandles,
          usesInitialCatalogStrategy: usesInitialCatalogStrategy
        )
      }
      try checkActive(generation)
      membershipItemsByCacheKey[cacheKey] = resolution.membershipSnapshot.items
      await lease.release()
      try checkActive(generation)
      return resolution
    } catch {
      await lease.release()
      throw error
    }
  }

  private func resolveAllCatalog(
    rule: CameraMediaFilterRule,
    downloadedHandles: Set<Int>,
    usesInitialCatalogStrategy: Bool
  ) async throws -> CameraCatalogResolution {
    let snapshot = try await usesInitialCatalogStrategy
      ? source.loadInitialExpandedCatalog()
      : source.loadExpandedCatalog()
    let mergedItems: [CameraGalleryCatalogItem]
    if usesInitialCatalogStrategy, let count = snapshot.verifiedCountWithoutDateIndex {
      // This base was verified without a date index. HEIF subtraction requires
      // an indexed baseline and would repeat the rejected query after a write.
      // Keep exactly the camera's list, without inferring any extra formats.
      guard snapshot.dateGroups.isEmpty,
            Int(count) == snapshot.orderedHandles.count,
            snapshot.items.map(\.handle) == snapshot.orderedHandles.map(Int.init) else {
        throw CameraVendorGalleryError.malformedDirectory
      }
      mergedItems = snapshot.items
    } else {
      mergedItems = try await expandedItems(from: snapshot)
    }
    return makeResolution(
      membershipItems: mergedItems,
      rule: rule,
      downloadedHandles: downloadedHandles
    )
  }

  /// A slot change already supplied the validated base. Use the same three
  /// enrichment requests as an ordinary gallery without re-reading that base.
  func expandPostSwitchBaseline(
    _ snapshot: CameraGalleryCatalogSnapshot
  ) async throws -> CameraGalleryCatalogSnapshot {
    try checkActive()
    guard activeSearch == nil else { throw CancellationError() }
    let generation = mutationGeneration
    let lease = try await accessGate.acquire(owner: .gallery(sessionEpoch))
    do {
      try checkActive(generation)
      let items = try await expandedItems(from: snapshot)
      await lease.release()
      try checkActive(generation)
      return makeSnapshot(items: items)
    } catch {
      await lease.release()
      throw error
    }
  }

  private func expandedItems(
    from snapshot: CameraGalleryCatalogSnapshot
  ) async throws -> [CameraGalleryCatalogItem] {
    // The first 9053/D620/D621 response is the camera's base directory. Some
    // Fujifilm bodies expose only one object-format family through that
    // default view, even though SearchMode advertises all formats. Resolve
    // the remaining format memberships after the base read and merge by
    // handle so "全部" represents the complete camera directory.
    try checkActive()
    var optionalItems = snapshot.items
    if let heifSnapshot = try await loadOptionalFormatCatalog({
      try await source.loadSubtractBaselineCatalog(for: .heif, baseline: snapshot)
    }) {
      optionalItems.append(contentsOf: heifSnapshot.items)
    }
    try checkActive()
    if let jpgSnapshot = try await loadOptionalFormatCatalog({
      try await source.loadExactCatalog(for: .jpg)
    }) {
      optionalItems.append(contentsOf: jpgSnapshot.items)
    }
    try checkActive()
    if let rawSnapshot = try await loadOptionalFormatCatalog({
      try await source.loadExactCatalog(for: .raw)
    }) {
      optionalItems.append(contentsOf: rawSnapshot.items)
    }
    try checkActive()
    return globallyNewestFirst(
      // The base directory is authoritative for the first GalleryReady. Video
      // uses an explicit response-driven query when the user selects it, so a
      // body without MOV/MP4 support never gets an extra transaction here.
      mergeCatalogItems(optionalItems)
    )
  }

  /// A format query is an optional enrichment of an already verified base
  /// directory. Only a complete, typed PTP rejection may be isolated. A
  /// transport, framing, transaction, timeout, or restoration failure remains
  /// terminal because there is no evidence that the shared session is usable.
  private func loadOptionalFormatCatalog(
    _ operation: () async throws -> CameraGalleryCatalogSnapshot
  ) async throws -> CameraGalleryCatalogSnapshot? {
    do {
      return try await operation()
    } catch {
      guard CameraCatalogOptionalFormatPolicy.canIsolate(error) else {
        throw error
      }
      return nil
    }
  }

  private func mergeCatalogItems(
    _ items: [CameraGalleryCatalogItem]
  ) -> [CameraGalleryCatalogItem] {
    var seen: Set<Int> = []
    return items.filter { seen.insert($0.handle).inserted }
  }

  private func resolveSelectedFormats(
    _ formats: Set<CameraMediaFormat>,
    rule: CameraMediaFilterRule,
    downloadedHandles: Set<Int>,
    usesInitialCatalogStrategy: Bool
  ) async throws -> CameraCatalogResolution {
    var orderedItems: [CameraGalleryCatalogItem] = []
    var seenHandles: Set<Int> = []
    var isFirstCatalogRequest = usesInitialCatalogStrategy
    // A mixed selection consumes the initial strategy exactly once. Only HEIF
    // has a verified broad directory. Movies may overlap the base directory.
    for format in CameraMediaFormat.galleryCases where formats.contains(format) {
      let snapshot: CameraGalleryCatalogSnapshot
      switch (format, isFirstCatalogRequest) {
      case (.heif, true):
        snapshot = try await source.loadInitialSubtractBaselineCatalog(for: format)
      case (.heif, false):
        snapshot = try await source.loadSubtractBaselineCatalog(for: format)
      case (_, true):
        snapshot = try await source.loadInitialExactCatalog(for: format)
      case (_, false):
        snapshot = try await source.loadExactCatalog(for: format)
      }
      isFirstCatalogRequest = false
      try checkActive()
      for item in snapshot.items where seenHandles.insert(item.handle).inserted {
        orderedItems.append(item)
      }
    }
    return makeResolution(
      membershipItems: globallyNewestFirst(orderedItems),
      rule: rule,
      downloadedHandles: downloadedHandles
    )
  }

  private func globallyNewestFirst(
    _ items: [CameraGalleryCatalogItem]
  ) -> [CameraGalleryCatalogItem] {
    let datedItems = items.compactMap { item -> (item: CameraGalleryCatalogItem, date: Date)? in
      guard let date = CameraFilterEngine.parseCaptureDate(item.captureDate) else { return nil }
      return (item, date)
    }
    guard datedItems.count == items.count else {
      return items.sorted { $0.handle > $1.handle }
    }
    return datedItems.sorted { lhs, rhs in
      if lhs.date != rhs.date {
        return lhs.date > rhs.date
      }
      return lhs.item.handle > rhs.item.handle
    }.map(\.item)
  }

  private func makeResolution(
    membershipItems: [CameraGalleryCatalogItem],
    rule: CameraMediaFilterRule,
    downloadedHandles: Set<Int>
  ) -> CameraCatalogResolution {
    let membershipSnapshot = makeSnapshot(items: membershipItems)
    let projectedItems = project(
      membershipItems,
      rule: rule,
      downloadedHandles: downloadedHandles
    )
    let snapshot = projectedItems.map(\.handle) == membershipItems.map(\.handle)
      ? membershipSnapshot
      : makeSnapshot(items: projectedItems)
    return CameraCatalogResolution(
      membershipSnapshot: membershipSnapshot,
      snapshot: snapshot,
      authoritativeObjectInfos: [:]
    )
  }

  private func project(
    _ items: [CameraGalleryCatalogItem],
    rule: CameraMediaFilterRule,
    downloadedHandles: Set<Int>
  ) -> [CameraGalleryCatalogItem] {
    let candidates = items.map {
      CameraMediaFilterCandidate(
        handle: $0.handle,
        captureDate: CameraFilterEngine.parseCaptureDate($0.captureDate)
      )
    }
    let handles = Set(CameraFilterEngine.project(
      candidates,
      rule: rule,
      downloadedHandles: downloadedHandles
    ).map(\.handle))
    return items.filter { handles.contains($0.handle) }
  }

  private func makeSnapshot(items: [CameraGalleryCatalogItem]) -> CameraGalleryCatalogSnapshot {
    let groupedDates = Dictionary(grouping: items) { item in
      String(item.captureDate.prefix(8))
    }
    let orderedDates = items.map { String($0.captureDate.prefix(8)) }
      .filter { !$0.isEmpty }
      .reduce(into: [String]()) { result, date in
        if !result.contains(date) { result.append(date) }
      }
    return CameraGalleryCatalogSnapshot(
      snapshotID: CameraGallerySnapshotID(),
      dateGroups: orderedDates.map {
        CameraGalleryDateGroup(
          dateText: $0,
          objectCount: UInt32(groupedDates[$0]?.count ?? 0)
        )
      },
      orderedHandles: items.map { UInt32($0.handle) },
      items: items
    )
  }

  private func checkActive(_ generation: UInt64? = nil) throws {
    try Task.checkCancellation()
    guard !isInvalidated, !isMutatingCamera,
          generation == nil || generation == mutationGeneration else { throw CancellationError() }
  }
}

private enum CameraCatalogOptionalFormatPolicy {
  // This is the existing, response-backed rejection set used by
  // FujifilmPtpGalleryProtocolAdapter.optionalGalleryRead. It is deliberately
  // narrower than every nonzero PTP response code.
  private static let explicitRejectionResponses: Set<UInt16> = [
    0x2002, // Store_Not_Available / camera-side media rejection
    0x2005,
    0x2009,
    0x2010,
    0x2019,
  ]

  static func canIsolate(_ error: Error) -> Bool {
    guard let failure = error as? CameraGalleryCatalogTransactionFailure,
          !failure.provesTransportLost,
          let response = failure.responseEvidence,
          response.domain == "FujifilmPtpWireTransport" else {
      return false
    }
    return explicitRejectionResponses.contains(response.responseCode)
  }
}
