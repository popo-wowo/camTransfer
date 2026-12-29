import XCTest
@testable import Runner

final class CameraLiveViewStreamTests: XCTestCase {
  private let session = CameraRuntimeSessionIdentity(id: "live", generation: 2)
  private let operationID = UUID()

  private func executor() async throws -> CameraSessionOperationExecutor {
    try await makeOperationFixture(session: session, capabilities: verifiedOperationSnapshot(session, kinds: [.liveView, .gallery]))
  }

  func testStreamKeepsReadingUntilStopInsteadOfDefaultOneFrame() async throws {
    let source = FrameReplay([1, 2, 3])
    let live = CameraLiveViewEngine(session: session, receiver: source)
    let frames = try await executor().start(live, session: session)
    XCTAssertEqual(frames.map(\.sequence), [1, 2, 3])
    let closes = await source.closes
    XCTAssertEqual(closes, 1)
  }

  func testSlowConsumerDoesNotGrowBufferBeyondConfiguredLimit() async throws {
    let source = FrameReplay(Array(1...100))
    let live = CameraLiveViewEngine(session: session, receiver: source, maxBufferedFrames: 2)
    let frames = try await executor().start(live, session: session)
    let dropped = await live.droppedFrames
    let reads = await source.reads
    XCTAssertEqual(reads, 100)
    XCTAssertEqual(frames.map(\.sequence), [99, 100])
    XCTAssertEqual(dropped, 98)
  }

  func testNewestFramePolicyDropsStaleFramesAndReportsDropCount() async throws {
    let source = FrameReplay([1, 3, 3, 2, 4])
    let live = CameraLiveViewEngine(session: session, receiver: source, maxBufferedFrames: 2)
    let frames = try await executor().start(live, session: session)
    let dropped = await live.droppedFrames
    XCTAssertEqual(frames.map(\.sequence), [3, 4])
    XCTAssertEqual(dropped, 3)
  }

  func testOldGenerationFrameIsDiscarded() async throws {
    let source = FrameReplay([1])
    let old = CameraRuntimeSessionIdentity(id: session.id, generation: 1)
    let live = CameraLiveViewEngine(session: old, receiver: source)
    do {
      _ = try await executor().start(live, session: session)
      XCTFail("Stale receiver was admitted")
    } catch let error as CameraCaptureEngineError {
      XCTAssertEqual(error, .sessionMismatch)
    }
    let reads = await source.reads
    XCTAssertEqual(reads, 0)
  }

  func testChannelFailureLeavesPtpSessionReusableAfterCleanup() async throws {
    let owner = try await executor()
    let source = FrameReplay([])
    let live = CameraLiveViewEngine(session: session, receiver: source)
    do {
      _ = try await owner.start(live, session: session, operationID: operationID)
      XCTFail("Missing frame")
    } catch let error as CameraCaptureEngineError {
      XCTAssertEqual(error, .receiverUnavailable)
    }
    let closes = await source.closes
    XCTAssertEqual(closes, 1)
    let observed = try await owner.start(GalleryRead(), session: session, operationID: operationID)
    XCTAssertEqual(observed, session)
  }

  func testCancelClosesReceiverBeforeLeaseRelease() async throws {
    let owner = try await executor()
    let source = FrameReplay([1])
    let current = session
    await source.onClose {
      do {
        _ = try await owner.start(GalleryRead(), session: current)
        XCTFail("Data lease released before close returned")
      } catch let error as CameraOperationLeaseError {
        XCTAssertEqual(error, .resourceConflict(.ptpData))
      } catch { XCTFail("Unexpected error: \(error)") }
    }
    let live = CameraLiveViewEngine(session: current, receiver: source)
    do {
      _ = try await owner.start(live, session: current)
      XCTFail("Read was cancelled")
    } catch is CancellationError {}
    let closes = await source.closes
    XCTAssertEqual(closes, 1)
    _ = try await owner.start(GalleryRead(), session: current)
  }

  func testLongLivedStreamKeepsLeaseUntilExplicitStop() async throws {
    let owner = try await executor()
    let source = BlockingFrameReplay()
    let handle = try await owner.startStream(
      session: session, operationID: operationID, receiver: source, maxBufferedFrames: 2)
    let first = try await handle.nextFrame()
    XCTAssertEqual(first.sequence, 1)
    do {
      _ = try await owner.start(GalleryRead(), session: session)
      XCTFail("Live View released the data lease before stop")
    } catch let error as CameraOperationLeaseError {
      XCTAssertEqual(error, .resourceConflict(.ptpData))
    }
    await handle.stop()
    await handle.stop()
    let closes = await source.closes
    XCTAssertEqual(closes, 1)
    _ = try await owner.start(GalleryRead(), session: session)
  }
}

private struct GalleryRead: CameraOperationEngine {
  let kind: CameraOperationKind = .gallery
  let resources: Set<CameraOperationResource> = [.ptpData]
  func execute(lease: CameraOperationLease) async throws -> CameraRuntimeSessionIdentity { lease.session }
}

private actor FrameReplay: CameraThroughPictureReceiver {
  let sequences: [UInt64]
  private(set) var reads = 0
  private(set) var closes = 0
  private var observeClose: (@Sendable () async -> Void)?

  init(_ sequences: [UInt64]) { self.sequences = sequences }
  func onClose(_ action: @escaping @Sendable () async -> Void) { observeClose = action }
  func nextFrame() async throws -> CameraThroughPictureFrame {
    if observeClose != nil { throw CancellationError() }
    guard reads < sequences.count else { throw CameraCaptureEngineError.receiverUnavailable }
    let value = sequences[reads]
    reads += 1
    return .init(sequence: value, payload: Data([1]), isFinal: reads == sequences.count)
  }
  func close() async {
    closes += 1
    await observeClose?()
  }
}

private actor BlockingFrameReplay: CameraThroughPictureReceiver {
  private(set) var reads = 0
  private(set) var closes = 0
  private var continuation: CheckedContinuation<CameraThroughPictureFrame, Error>?

  func nextFrame() async throws -> CameraThroughPictureFrame {
    reads += 1
    if reads == 1 {
      return .init(sequence: 1, payload: Data([1]), isFinal: false)
    }
    return try await withCheckedThrowingContinuation { continuation in
      self.continuation = continuation
    }
  }

  func close() async {
    closes += 1
    continuation?.resume(throwing: CancellationError())
    continuation = nil
  }
}
