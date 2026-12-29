import Foundation

/// The single mutable boundary for facts observed during one camera session.
/// A later generation may replace an earlier one, while stale callbacks are
/// rejected before they can overwrite the active facts.
actor CameraRuntimeFactsStore {
  private var factsBySession: [String: CameraRuntimeFacts] = [:]

  func install(_ facts: CameraRuntimeFacts) throws {
    if let current = factsBySession[facts.session.id], current.session.generation > facts.session.generation {
      throw CameraRuntimeFactsStoreError.staleGeneration
    }
    factsBySession[facts.session.id] = facts
  }

  func update(
    session: CameraRuntimeSessionIdentity,
    _ transform: (CameraRuntimeFacts) throws -> CameraRuntimeFacts
  ) throws -> CameraRuntimeFacts {
    guard let current = factsBySession[session.id] else {
      throw CameraRuntimeFactsStoreError.missingSession
    }
    guard current.session.generation == session.generation else {
      throw CameraRuntimeFactsStoreError.staleGeneration
    }
    let updated = try transform(current)
    guard updated.session == session else {
      throw CameraRuntimeFactsStoreError.sessionMismatch
    }
    factsBySession[session.id] = updated
    return updated
  }

  func read(session: CameraRuntimeSessionIdentity) -> CameraRuntimeFacts? {
    factsBySession[session.id]?.session.generation == session.generation
      ? factsBySession[session.id]
      : nil
  }

  func remove(sessionID: String) {
    factsBySession.removeValue(forKey: sessionID)
  }
}

enum CameraRuntimeFactsStoreError: Error, Equatable {
  case missingSession
  case staleGeneration
  case sessionMismatch
}

/// Capability resolution is deliberately evidence based. It never promotes an
/// unknown capability merely because a camera model or display name matches.
struct CameraCapabilityResolver {
  static func resolve(
    facts: CameraRuntimeFacts,
    assessments: [CameraCapability: CameraCapabilityAssessment]
  ) -> CameraCapabilitySnapshot {
    CameraCapabilitySnapshot(
      session: facts.session,
      assessments: CameraCapability.allCases.reduce(into: assessments) { result, capability in
        if result[capability] == nil {
          result[capability] = CameraCapabilityAssessment(
            capability: capability,
            state: .unknown,
            reason: "No runtime evidence"
          )
        }
      }
    )
  }
}

/// Typed plan output for operations that share the connection session. The
/// planner checks capability evidence before a side effect is admitted.
struct CameraOperationPlan: Codable, Equatable {
  let operationID: UUID
  let session: CameraRuntimeSessionIdentity
  let kind: CameraOperationKind
  let capability: CameraCapabilityAssessment
  let resources: Set<CameraOperationResource>
}

struct CameraOperationPlanner {
  static func requiredCapabilities(for kind: CameraOperationKind, mode: CameraCaptureMode? = nil) -> Set<CameraCapability> {
    switch kind {
    case .remoteStillCapture, .remoteMovieCapture, .openCapture:
      return [kind.capability, .captureEventPolling, .captureObjectDownload]
    case .liveView:
      return [.liveView, .throughPicture, .openCapture, .captureEventPolling]
    case .gallery, .download:
      return [kind.capability]
    case .galleryBootstrap:
      return [.ptpSession]
    }
  }

  static func resources(for kind: CameraOperationKind) -> Set<CameraOperationResource> {
    switch kind {
    case .remoteStillCapture, .remoteMovieCapture, .openCapture:
      return [.ptpCommand, .ptpEvent, .cameraControl]
    case .liveView: return [.ptpCommand, .ptpEvent, .ptpData, .cameraControl]
    case .gallery, .galleryBootstrap, .download: return [.ptpCommand, .ptpEvent, .ptpData]
    }
  }


  static func make(
    operationID: UUID = UUID(),
    session: CameraRuntimeSessionIdentity,
    kind: CameraOperationKind,
    capabilities: CameraCapabilitySnapshot,
    requestedResources: Set<CameraOperationResource>? = nil
  ) throws -> CameraOperationPlan {
    guard capabilities.session == session else {
      throw CameraOperationPlannerError.sessionMismatch
    }
    if kind == .galleryBootstrap {
      let ptp = capabilities.assessment(for: .ptpSession)
      guard ptp.permitsSideEffects else {
        throw CameraOperationPlannerError.capabilityUnavailable(.ptpSession)
      }
      return CameraOperationPlan(
        operationID: operationID,
        session: session,
        kind: kind,
        capability: capabilities.assessment(for: .galleryEnumeration),
        resources: requestedResources ?? Self.resources(for: kind)
      )
    }
    // A user-requested first read may discover download support. Never
    // manufacture download evidence before the object has been received.
    let requested = capabilities.assessment(for: kind.capability)
    let firstRead = kind == .download && requested.state == .unknown
    let required: CameraCapability = firstRead ? .galleryEnumeration : kind.capability
    let assessment = capabilities.assessment(for: required)
    guard assessment.capability == required, assessment.permitsSideEffects else {
      throw CameraOperationPlannerError.capabilityUnavailable(kind.capability)
    }
    for dependency in requiredCapabilities(for: kind).subtracting([kind.capability]).sorted(by: { $0.rawValue < $1.rawValue }) {
      let proof = capabilities.assessment(for: dependency)
      guard proof.capability == dependency, proof.permitsSideEffects else {
        throw CameraOperationPlannerError.capabilityUnavailable(dependency)
      }
    }
    let defaults = Self.resources(for: kind)
    let resources = kind == .gallery || kind == .galleryBootstrap || kind == .download
      ? (requestedResources ?? defaults) : defaults.union(requestedResources ?? [])
    return CameraOperationPlan(
      operationID: operationID,
      session: session,
      kind: kind,
      capability: assessment,
      resources: resources
    )
  }
}

enum CameraOperationPlannerError: Error, Equatable {
  case capabilityUnavailable(CameraCapability)
  case sessionMismatch
}

/// Evidence is kept separate from UI status strings so a page transition can
/// never be mistaken for a confirmed protocol stage.
actor CameraStageEvidenceStore {
  private struct Record {
    let generation: UInt64
    var stages: [String: [CameraStageEvidence]] = [:]
  }
  private var current: [String: Record] = [:]

  func append(
    _ evidence: CameraStageEvidence,
    session: CameraRuntimeSessionIdentity,
    stage: String
  ) {
    if let opened = evidence.openedSession {
      guard opened == session, stage == CameraConnectionStage.ptpOpen.rawValue else { return }
    }
    if let record = current[session.id], record.generation > session.generation { return }
    if current[session.id]?.generation != session.generation {
      current[session.id] = Record(generation: session.generation)
    }
    current[session.id]?.stages[stage, default: []].append(evidence)
  }

  func evidence(session: CameraRuntimeSessionIdentity, stage: String) -> [CameraStageEvidence] {
    guard let record = current[session.id], record.generation == session.generation else { return [] }
    return record.stages[stage] ?? []
  }
}

actor CameraRuntimeCapabilityStore {
  private var snapshotsBySession: [String: CameraCapabilitySnapshot] = [:]

  func install(_ snapshot: CameraCapabilitySnapshot) throws {
    if let current = snapshotsBySession[snapshot.session.id],
       current.session.generation > snapshot.session.generation {
      throw CameraRuntimeFactsStoreError.staleGeneration
    }
    snapshotsBySession[snapshot.session.id] = snapshot
  }

  func read(session: CameraRuntimeSessionIdentity) -> CameraCapabilitySnapshot? {
    snapshotsBySession[session.id]?.session.generation == session.generation
      ? snapshotsBySession[session.id]
      : nil
  }

  func remove(sessionID: String) {
    snapshotsBySession.removeValue(forKey: sessionID)
  }
}

/// Shared per-connection state boundary.  Production composition roots pass
/// one instance through the connection coordinator and the gallery runtime so
/// facts and stage evidence are written and read from the same lineage store.
/// The individual stores remain actors to keep their mutation serialized.
final class CameraRuntimeStateStore: Sendable {
  let facts: CameraRuntimeFactsStore
  let capabilities: CameraRuntimeCapabilityStore
  let evidence: CameraStageEvidenceStore

  init(
    facts: CameraRuntimeFactsStore = CameraRuntimeFactsStore(),
    capabilities: CameraRuntimeCapabilityStore = CameraRuntimeCapabilityStore(),
    evidence: CameraStageEvidenceStore = CameraStageEvidenceStore()
  ) {
    self.facts = facts
    self.capabilities = capabilities
    self.evidence = evidence
  }
}

extension CameraRuntimeStateStore {
  /// Admission authorizes the PTP-backed bootstrap request. No catalog or file
  /// has arrived yet, so galleryEnumeration remains unknown.
  func galleryAdmission(for facts: CameraRuntimeFacts) async throws -> CameraCapabilitySnapshot {
    let session = facts.session
    let ptp = await evidence.evidence(session: session, stage: CameraConnectionStage.ptpOpen.rawValue)
    guard let opened = ptp.first(where: { $0.provesPtpOpen(for: session) }),
          await self.facts.read(session: session) == facts else {
      throw CameraRuntimeFactsStoreError.missingSession
    }
    var assessments = await capabilities.read(session: session)?.assessments ?? [:]
    assessments[.ptpSession] = CameraCapabilityAssessment(
      capability: .ptpSession, state: .supported, evidenceStatus: .verified, evidenceKeys: [opened.key])
    if assessments[.galleryEnumeration]?.evidenceStatus != .verified {
      assessments[.galleryEnumeration] = CameraCapabilityAssessment(
        capability: .galleryEnumeration,
        state: .unknown,
        evidenceStatus: .candidate,
        reason: "等待基础目录快照安装")
    }
    return CameraCapabilityResolver.resolve(facts: facts, assessments: assessments)
  }

  /// Promotes gallery enumeration after a validated PTP catalog snapshot has
  /// been returned for this session lineage. GalleryReady remains the UI-level
  /// confirmation that all requested enrichment and presentation work finished.
  func markGalleryEnumerationVerified(
    session: CameraRuntimeSessionIdentity,
    evidence: CameraStageEvidence
  ) async throws {
    guard evidence.source == .ptpResponse,
          evidence.value?.isEmpty == false,
          await facts.read(session: session) != nil,
          let current = await capabilities.read(session: session),
          let currentFacts = await facts.read(session: session) else {
      throw CameraRuntimeFactsStoreError.missingSession
    }
    await self.evidence.append(
      evidence,
      session: session,
      stage: CameraConnectionStage.galleryEnumeration.rawValue
    )
    var assessments = current.assessments
    assessments[.galleryEnumeration] = CameraCapabilityAssessment(
      capability: .galleryEnumeration,
      state: .supported,
      evidenceStatus: .verified,
      evidenceKeys: [evidence.key])
    try await capabilities.install(CameraCapabilityResolver.resolve(
      facts: currentFacts,
      assessments: assessments
    ))
  }
}
