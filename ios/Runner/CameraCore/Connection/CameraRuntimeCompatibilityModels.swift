import Foundation

/// Runtime capability state is intentionally separate from rule evidence.
/// A rule can be experimental while a capability remains unknown until the
/// required protocol probe has completed.
enum CameraCapabilityState: String, Codable, Equatable {
  case supported
  case unsupported
  case unknown
}

enum CameraRuleEvidenceStatus: String, Codable, Equatable {
  case verified
  case experimental
  case candidate
}

enum CameraEvidenceSource: String, Codable, Equatable {
  case bleAdvertisement
  case gattDiscovery
  case bleRead
  case bleNotification
  case ptpResponse
  case wifiAssociation
  case networkProbe
  case fileValidation
  case deviceLog
  case staticAnalysis
}

struct CameraRuntimeSessionIdentity: Codable, Equatable, Hashable {
  let id: String
  let generation: UInt64

  init(id: String, generation: UInt64) {
    self.id = id
    self.generation = generation
  }
}

struct CameraRuntimeFact: Codable, Equatable {
  let key: String
  let value: Data
  let source: CameraEvidenceSource
  let observedAt: Date

  init(
    key: String,
    value: Data,
    source: CameraEvidenceSource,
    observedAt: Date = Date()
  ) {
    self.key = key
    self.value = value
    self.source = source
    self.observedAt = observedAt
  }
}

struct CameraRuntimeFacts: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let observedIdentity: CameraObservedIdentity
  let protocolFacts: CameraProtocolFacts
  let rawFacts: [CameraRuntimeFact]

  init(
    session: CameraRuntimeSessionIdentity,
    observedIdentity: CameraObservedIdentity,
    protocolFacts: CameraProtocolFacts,
    rawFacts: [CameraRuntimeFact] = []
  ) {
    self.session = session
    self.observedIdentity = observedIdentity
    self.protocolFacts = protocolFacts
    self.rawFacts = rawFacts
  }
}

enum CameraCapability: String, Codable, CaseIterable, Equatable, Hashable {
  case blePairing
  case wifiHandover
  case ptpSession
  case galleryEnumeration
  case imageDownload
  case remoteStillCapture
  case remoteMovieCapture
  case openCapture
  case captureEventPolling
  case throughPicture
  case captureObjectDownload
  case liveView
}

struct CameraCapabilityAssessment: Codable, Equatable {
  let capability: CameraCapability
  let state: CameraCapabilityState
  let evidenceStatus: CameraRuleEvidenceStatus?
  let evidenceKeys: [String]
  let reason: String?

  init(
    capability: CameraCapability,
    state: CameraCapabilityState,
    evidenceStatus: CameraRuleEvidenceStatus? = nil,
    evidenceKeys: [String] = [],
    reason: String? = nil
  ) {
    self.capability = capability
    self.state = state
    self.evidenceStatus = evidenceStatus
    self.evidenceKeys = evidenceKeys
    self.reason = reason
  }

  /// Side-effecting protocol writes require both a supported capability and
  /// verified rule evidence. Candidate and experimental observations remain
  /// useful for diagnostics and later probing, but cannot authorize writes.
  var permitsSideEffects: Bool {
    state == .supported && evidenceStatus == .verified
  }
}

struct CameraCapabilitySnapshot: Codable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let assessments: [CameraCapability: CameraCapabilityAssessment]

  init(
    session: CameraRuntimeSessionIdentity,
    assessments: [CameraCapability: CameraCapabilityAssessment] = [:]
  ) {
    self.session = session
    self.assessments = assessments
  }

  func assessment(for capability: CameraCapability) -> CameraCapabilityAssessment {
    assessments[capability] ?? CameraCapabilityAssessment(
      capability: capability,
      state: .unknown,
      reason: "No runtime evidence"
    )
  }
}

enum CameraConnectionStage: String, Codable, Equatable {
  case bleDiscovery
  case protocolProbe
  case pairing
  case reconnectVerification
  case wifiActivation
  case networkJoin
  case ptpOpen
  case galleryEnumeration
  case downloadReceive
  case fileValidation
  case imageDisplay
  case remoteCapture
}

enum CameraRetryOwner: String, Codable, Equatable {
  case protocolProbe
  case pairing
  case wifiHandover
  case ptpSession
  case gallery
  case download
  case remoteCapture
  case none
}

struct CameraStageEvidence: Codable, Equatable {
  let key: String
  let source: CameraEvidenceSource
  let value: Data?
  // Only an acknowledged OpenSession binds this proof to the runtime lineage.
  // Diagnostic keys and INIT responses are not sufficient for admission.
  private(set) var openedSession: CameraRuntimeSessionIdentity?

  init(key: String, source: CameraEvidenceSource, value: Data? = nil) {
    self.key = key
    self.source = source
    self.value = value
  }

  static func ptpSessionOpened(_ id: String, session: CameraRuntimeSessionIdentity) -> Self {
    var proof = Self(key: "ptp-session-opened-\(id)", source: .ptpResponse, value: Data(id.utf8))
    if !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      proof.openedSession = session
    }
    return proof
  }

  func provesPtpOpen(for session: CameraRuntimeSessionIdentity) -> Bool {
    source == .ptpResponse && openedSession == session && value?.isEmpty == false
  }
}

struct CameraStageFailure: Error, Codable, Equatable {
  let stage: CameraConnectionStage
  let code: String
  let retryOwner: CameraRetryOwner
  let session: CameraRuntimeSessionIdentity
  let evidence: [CameraStageEvidence]
  let isCancellation: Bool

  init(
    stage: CameraConnectionStage,
    code: String,
    retryOwner: CameraRetryOwner,
    session: CameraRuntimeSessionIdentity,
    evidence: [CameraStageEvidence] = [],
    isCancellation: Bool = false
  ) {
    self.stage = stage
    self.code = code
    self.retryOwner = retryOwner
    self.session = session
    self.evidence = evidence
    self.isCancellation = isCancellation
  }
}
