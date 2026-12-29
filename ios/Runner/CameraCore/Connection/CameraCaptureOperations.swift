import Foundation

enum CameraCaptureOperationCode {
  static let initiateCapture: UInt16 = 0x100E
  static let cancelInitiateCapture: UInt16 = 0x9030
  static let initiateMovieCapture: UInt16 = 0x9020
  static let terminateMovieCapture: UInt16 = 0x9021
  static let initiateOpenCapturePhase1: UInt16 = 0x101C
  static let terminateOpenCapture: UInt16 = 0x1018
}

enum CameraCaptureMode: String, Codable, Equatable { case still, movie, openCapture }

struct CameraCaptureCommandResponse: Sendable, Equatable {
  let responseCode: UInt16
  let transactionID: UInt32
  let parameters: [UInt32]
  let data: Data?
  var isSuccess: Bool { responseCode == 0x2001 }
}

protocol CameraCaptureCommandChannel: Sendable {
  func send(operationCode: UInt16, parameters: [UInt32], data: Data?) async throws -> CameraCaptureCommandResponse
}

protocol CameraCaptureReceiverFactory: Sendable {
  func openEventReceiver(session: CameraRuntimeSessionIdentity) async throws -> any CameraCaptureEventReceiver
  func openThroughPictureReceiver(session: CameraRuntimeSessionIdentity) async throws -> any CameraThroughPictureReceiver
}

/// Production composition boundary for capture. Implementations must reuse
/// the established physical session and command lane. A missing receiver
/// remains an explicit capability failure until its wire contract is proven.
protocol CameraCaptureTransportProviding: AnyObject {
  func makeCaptureCommandChannel(
    session: CameraRuntimeSessionIdentity
  ) throws -> any CameraCaptureCommandChannel
  func makeCaptureReceiverFactory(
    session: CameraRuntimeSessionIdentity
  ) throws -> any CameraCaptureReceiverFactory
}
protocol CameraCaptureEventReceiver: Sendable {
  func nextEvent() async throws -> CameraCaptureEvent
  func close() async
}
protocol CameraThroughPictureReceiver: Sendable {
  func nextFrame() async throws -> CameraThroughPictureFrame
  func close() async
}
struct CameraCaptureEvent: Sendable, Equatable {
  let eventCode: UInt16
  let transactionID: UInt32?
  let objectHandle: UInt32?
  let payload: Data
}
struct CameraThroughPictureFrame: Sendable, Equatable {
  let sequence: UInt64
  let payload: Data
  let isFinal: Bool
}
enum CameraCaptureEngineError: Error, Equatable {
  case commandFailed(UInt16, UInt16)
  case missingTransactionID
  case receiverUnavailable
  case invalidFrame
  case sessionMismatch
}
// A matching event yields a candidate for a fresh ObjectInfo lookup only.
enum CameraCaptureProgress: Sendable, Equatable {
  case awaitingCaptureEvidence
  case objectCandidate(UInt32)
}

struct CameraCaptureResult: Sendable, Equatable {
  let operationID: UUID
  let session: CameraRuntimeSessionIdentity
  let mode: CameraCaptureMode
  let transactionID: UInt32
  let progress: CameraCaptureProgress
  var objectHandle: UInt32? {
    guard case let .objectCandidate(handle) = progress else { return nil }
    return handle
  }
  let evidence: [CameraCaptureEvidence]
}

actor CameraRemoteCaptureEngine: CameraOperationEngine {
  typealias Output = CameraCaptureResult
  let kind: CameraOperationKind
  let resources: Set<CameraOperationResource> = [.ptpCommand, .ptpEvent, .cameraControl]
  private let session: CameraRuntimeSessionIdentity
  private let mode: CameraCaptureMode
  private let commandChannel: any CameraCaptureCommandChannel
  private let receiverFactory: (any CameraCaptureReceiverFactory)?
  init(session: CameraRuntimeSessionIdentity, mode: CameraCaptureMode, commandChannel: any CameraCaptureCommandChannel, receiverFactory: (any CameraCaptureReceiverFactory)? = nil) {
    self.session = session
    self.mode = mode
    switch mode {
    case .still: self.kind = .remoteStillCapture
    case .movie: self.kind = .remoteMovieCapture
    case .openCapture: self.kind = .openCapture
    }
    self.commandChannel = commandChannel
    self.receiverFactory = receiverFactory
  }
  func execute(lease: CameraOperationLease) async throws -> CameraCaptureResult {
    guard lease.session == session, lease.kind == kind else { throw CameraCaptureEngineError.sessionMismatch }
    let opcode: UInt16 = mode == .still ? CameraCaptureOperationCode.initiateCapture : mode == .movie ? CameraCaptureOperationCode.initiateMovieCapture : CameraCaptureOperationCode.initiateOpenCapturePhase1
    var eventReceiver: (any CameraCaptureEventReceiver)?
    var throughPictureReceiver: (any CameraThroughPictureReceiver)?
    do {
      try Task.checkCancellation()
      guard let receiverFactory else { throw CameraCaptureEngineError.receiverUnavailable }
      eventReceiver = try await receiverFactory.openEventReceiver(session: session)
      if mode == .openCapture {
        // Through-picture/JPEG remains optional. Event/object evidence is authoritative.
        do { throughPictureReceiver = try await receiverFactory.openThroughPictureReceiver(session: session) }
        catch { throughPictureReceiver = nil }
      }
      try Task.checkCancellation()
      let response = try await commandChannel.send(operationCode: opcode, parameters: [], data: nil)
      guard response.isSuccess else { throw CameraCaptureEngineError.commandFailed(opcode, response.responseCode) }
      guard response.transactionID != 0 else { throw CameraCaptureEngineError.missingTransactionID }
      try Task.checkCancellation()
      var evidence = [CameraCaptureEvidence(session: session, operationID: lease.operationID, kind: .commandAck,
        transactionID: response.transactionID, objectHandle: nil, payloadSummary: response.data ?? Data())]
      var progress = CameraCaptureProgress.awaitingCaptureEvidence
      if let eventReceiver {
        let event = try await eventReceiver.nextEvent()
        try Task.checkCancellation()
        if event.objectHandle != nil || event.transactionID != nil {
          guard event.transactionID == response.transactionID else {
            throw CameraCaptureEngineError.commandFailed(opcode, 0)
          }
          if let handle = event.objectHandle, handle != 0 {
            progress = .objectCandidate(handle)
            evidence.append(.init(session: session, operationID: lease.operationID, kind: .objectEvent,
              transactionID: event.transactionID, objectHandle: handle, payloadSummary: event.payload))
          }
        }
      }
      await throughPictureReceiver?.close()
      await eventReceiver?.close()
      return CameraCaptureResult(
        operationID: lease.operationID, session: session, mode: mode,
        transactionID: response.transactionID, progress: progress, evidence: evidence)
    } catch {
      await throughPictureReceiver?.close()
      await eventReceiver?.close()
      throw error
    }
  }
}

actor CameraLiveViewEngine: CameraOperationEngine {
  typealias Output = [CameraThroughPictureFrame]
  let kind: CameraOperationKind = .liveView
  let resources = CameraOperationPlanner.resources(for: .liveView)
  private let session: CameraRuntimeSessionIdentity
  private let receiver: any CameraThroughPictureReceiver
  private let maxFrames: Int?
  private let bufferLimit: Int
  private(set) var droppedFrames = 0

  init(
    session: CameraRuntimeSessionIdentity, receiver: any CameraThroughPictureReceiver,
    maxFrames: Int? = nil, maxBufferedFrames: Int = 3
  ) {
    self.session = session
    self.receiver = receiver
    self.maxFrames = maxFrames.map { max(1, $0) }
    bufferLimit = max(1, maxBufferedFrames)
  }

  func execute(lease: CameraOperationLease) async throws -> [CameraThroughPictureFrame] {
    guard lease.session == session, lease.kind == kind else { throw CameraCaptureEngineError.sessionMismatch }
    var frames: [CameraThroughPictureFrame] = []
    droppedFrames = 0
    var readCount = 0
    do {
      while true {
        try Task.checkCancellation()
        let frame = try await receiver.nextFrame()
        try Task.checkCancellation()
        guard !frame.payload.isEmpty else { throw CameraCaptureEngineError.invalidFrame }
        readCount += 1
        if let latest = frames.last, frame.sequence <= latest.sequence {
          droppedFrames += 1
        } else {
          if frames.count == bufferLimit {
            frames.removeFirst()
            droppedFrames += 1
          }
          frames.append(frame)
        }
        if frame.isFinal || readCount == maxFrames { break }
      }
    } catch {
      await receiver.close()
      throw error
    }
    await receiver.close()
    return frames
  }
}
