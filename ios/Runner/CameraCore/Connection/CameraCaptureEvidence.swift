import Foundation

struct CameraCaptureEvidence: Sendable, Equatable {
  enum Kind: String, Sendable {
    case commandAck
    case objectEvent
    case catalogObservation
    case objectInfo
  }

  let session: CameraRuntimeSessionIdentity
  let operationID: UUID
  let kind: Kind
  let transactionID: UInt32?
  let objectHandle: UInt32?
  let payloadSummary: Data
}

struct CameraCaptureObjectInfo: Sendable, Equatable {
  let handle: UInt32
  let storageID: UInt32
  let formatCode: UInt16
  let compressedSize: UInt32
  let filename: String
  let captureDate: String
  let orientation: Int?
}

struct CameraCaptureCompletion: Sendable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let operationID: UUID
  let commandTransactionID: UInt32
  let objectHandle: UInt32
  let objectInfo: CameraCaptureObjectInfo
  let evidence: [CameraCaptureEvidence]
}

struct CameraCaptureDownloadHandoff: Sendable, Equatable {
  let session: CameraRuntimeSessionIdentity
  let captureOperationID: UUID
  let object: CameraCaptureObjectInfo
  let sourceEvidence: [CameraCaptureEvidence]
  let expectedLength: UInt64?
}


enum CameraCaptureRuntimeError: Error, Equatable {
  case unavailable
  case downloadHandoffRejected
}
