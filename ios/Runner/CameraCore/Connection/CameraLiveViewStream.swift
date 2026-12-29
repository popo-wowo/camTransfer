import Foundation

enum CameraLiveViewStreamError: Error, Equatable {
  case finished
}

/// A single-consumer, bounded live-view stream. The producer can continue
/// receiving frames while the consumer is suspended. When the buffer is full,
/// the oldest frame is dropped and the metric is retained on the handle.
actor CameraLiveViewFrameBuffer {
  private let limit: Int
  private var frames: [CameraThroughPictureFrame] = []
  private var waiter: CheckedContinuation<CameraThroughPictureFrame, Error>?
  private var terminal: Error?
  private var didFinish = false
  private(set) var droppedFrames = 0

  init(limit: Int) { self.limit = max(1, limit) }

  func push(_ frame: CameraThroughPictureFrame) {
    guard !didFinish else { return }
    if let waiter {
      self.waiter = nil
      waiter.resume(returning: frame)
      return
    }
    if frames.count == limit {
      frames.removeFirst()
      droppedFrames += 1
    }
    frames.append(frame)
  }

  func next() async throws -> CameraThroughPictureFrame {
    if !frames.isEmpty { return frames.removeFirst() }
    if didFinish { throw terminal ?? CameraLiveViewStreamError.finished }
    return try await withCheckedThrowingContinuation { continuation in
      waiter = continuation
    }
  }

  func finish(error: Error? = nil) {
    guard !didFinish else { return }
    didFinish = true
    terminal = error
    if let waiter {
      self.waiter = nil
      waiter.resume(throwing: error ?? CameraLiveViewStreamError.finished)
    }
  }
}

actor CameraLiveViewReceiverCloseGate {
  private var didClose = false

  func close(_ receiver: any CameraThroughPictureReceiver) async {
    guard !didClose else { return }
    didClose = true
    await receiver.close()
  }
}

actor CameraLiveViewStopGate {
  private var stopped = false

  func claim() -> Bool {
    guard !stopped else { return false }
    stopped = true
    return true
  }
}

final class CameraLiveViewStreamHandle: @unchecked Sendable {
  let session: CameraRuntimeSessionIdentity
  let operationID: UUID
  private let buffer: CameraLiveViewFrameBuffer
  private let stopClosure: @Sendable () async -> Void
  private let stopGate = CameraLiveViewStopGate()

  init(
    session: CameraRuntimeSessionIdentity,
    operationID: UUID,
    buffer: CameraLiveViewFrameBuffer,
    stopClosure: @escaping @Sendable () async -> Void
  ) {
    self.session = session
    self.operationID = operationID
    self.buffer = buffer
    self.stopClosure = stopClosure
  }

  func nextFrame() async throws -> CameraThroughPictureFrame {
    try await buffer.next()
  }

  var droppedFrames: Int {
    get async { await buffer.droppedFrames }
  }

  func stop() async {
    let shouldStop = await stopGate.claim()
    guard shouldStop else { return }
    await stopClosure()
  }
}
