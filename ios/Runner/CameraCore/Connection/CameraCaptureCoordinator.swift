import Foundation

enum CameraCaptureCoordinatorError: Error, Equatable {
  case sessionMismatch
  case operationMismatch
  case missingObjectCandidate
  case objectHandleMismatch
  case invalidObjectHandle
  case missingTransaction
}

struct CameraCaptureCoordinator {
  let session: CameraRuntimeSessionIdentity

  let operationID: UUID

  init(session: CameraRuntimeSessionIdentity, operationID: UUID) {
    self.session = session
    self.operationID = operationID
  }

  func complete(
    result: CameraCaptureResult,
    objectInfo: CameraCaptureObjectInfo
  ) throws -> CameraCaptureCompletion {
    guard result.session == session else {
      throw CameraCaptureCoordinatorError.sessionMismatch
    }
    guard result.operationID == operationID else {
      throw CameraCaptureCoordinatorError.operationMismatch
    }
    guard result.transactionID != 0 else {
      throw CameraCaptureCoordinatorError.missingTransaction
    }
    guard let candidate = result.objectHandle else {
      throw CameraCaptureCoordinatorError.missingObjectCandidate
    }
    guard candidate != 0, objectInfo.handle != 0 else {
      throw CameraCaptureCoordinatorError.invalidObjectHandle
    }
    guard candidate == objectInfo.handle else {
      throw CameraCaptureCoordinatorError.objectHandleMismatch
    }

    var evidence = result.evidence
    guard evidence.map(\.kind) == [.commandAck, .objectEvent],
          evidence.allSatisfy({ $0.session == session && $0.operationID == operationID && $0.transactionID == result.transactionID }),
          evidence.first?.objectHandle == nil, evidence.last?.objectHandle == candidate,
          objectInfo.compressedSize > 0, !objectInfo.filename.isEmpty else {
      throw CameraCaptureCoordinatorError.missingObjectCandidate
    }
    evidence.append(.init(session: session, operationID: operationID, kind: .objectInfo,
      transactionID: result.transactionID, objectHandle: candidate, payloadSummary: Data(objectInfo.filename.utf8)))
    return CameraCaptureCompletion(
      session: result.session,
      operationID: result.operationID,
      commandTransactionID: result.transactionID,
      objectHandle: candidate,
      objectInfo: objectInfo,
      evidence: evidence
    )
  }
}
