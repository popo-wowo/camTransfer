import XCTest
@testable import Runner

final class CameraRemoteCaptureProductionTests: XCTestCase {
  private let session = CameraRuntimeSessionIdentity(id: "capture", generation: 2)
  private let operationID = UUID()

  private func executor() async throws -> CameraSessionOperationExecutor {
    try await makeOperationFixture(session: session, capabilities: verifiedOperationSnapshot(session, kinds: [.remoteStillCapture, .remoteMovieCapture, .openCapture]))
  }

  private func run(_ channel: CaptureReplay, mode: CameraCaptureMode = .openCapture) async throws -> CameraCaptureResult {
    let engine = CameraRemoteCaptureEngine(
      session: session, mode: mode, commandChannel: channel, receiverFactory: channel)
    return try await executor().start(engine, session: session, operationID: operationID)
  }

  func testCommandAckDoesNotCompleteCaptureWithoutObjectEvidence() async throws {
    let channel = CaptureReplay()
    let result = try await run(channel, mode: .still)
    XCTAssertEqual(result.progress, .awaitingCaptureEvidence)
    XCTAssertNil(result.objectHandle)
    XCTAssertEqual(result.transactionID, 7)
    let sends = await channel.sends
    XCTAssertEqual(sends, 1)
  }

  func testObjectEventMustMatchCurrentSessionAndCommandTransaction() async throws {
    for transaction: UInt32? in [nil, 8] {
      let channel = CaptureReplay(transaction: transaction, handle: 19)
      do {
        _ = try await run(channel)
        XCTFail("An unattributed object must not resolve the shutter command")
      } catch let error as CameraCaptureEngineError {
        XCTAssertEqual(error, .commandFailed(CameraCaptureOperationCode.initiateOpenCapturePhase1, 0))
      }
      let bound = await channel.boundSession
      let closed = await channel.closes
      XCTAssertEqual(bound, session)
      XCTAssertEqual(closed, 1)
    }
  }

  func testObjectCandidateRetainsHandleAndLeaseLineage() async throws {
    let result = try await run(CaptureReplay(transaction: 7, handle: 19))
    XCTAssertEqual(result.progress, .objectCandidate(19))
    XCTAssertEqual(result.operationID, operationID)
    XCTAssertEqual(result.session, session)
    XCTAssertEqual(result.transactionID, 7)
  }

  func testCaptureHandoffContainsObjectHandleAndLineage() async throws {
    let result = try await run(CaptureReplay(transaction: 7, handle: 19))
    let handle = try XCTUnwrap(result.objectHandle)
    let handoff = CameraDownloadHandoff(
      session: result.session,
      captureOperationID: result.operationID,
      objectHandle: handle,
      expectedLength: nil
    )
    XCTAssertEqual(handoff.session, session)
    XCTAssertEqual(handoff.captureOperationID, operationID)
    XCTAssertEqual(handoff.objectHandle, 19)
  }

  func testZeroHandleIsNotObjectEvidence() async throws {
    let result = try await run(CaptureReplay(transaction: 7, handle: 0))
    XCTAssertEqual(result.progress, .awaitingCaptureEvidence)
    XCTAssertNil(result.objectHandle)
  }

  func testCaptureDoesNotRetryShutterAfterAmbiguousOutcome() async throws {
    let channel = CaptureReplay(failure: .timeout)
    do {
      _ = try await run(channel)
      XCTFail("Missing object event")
    } catch CaptureReplay.Failure.timeout {}
    let sends = await channel.sends
    let closes = await channel.closes
    XCTAssertEqual(sends, 1)
    XCTAssertEqual(closes, 1)
  }

  func testCaptureLeaseIsReleasedAfterSuccessFailureAndCancellation() async throws {
    let owner = try await executor()
    for failure in [CaptureReplay.Failure.none, .timeout, .cancel, .none] {
      let channel = CaptureReplay(transaction: 7, handle: 19, failure: failure)
      let engine = CameraRemoteCaptureEngine(
        session: session, mode: .openCapture, commandChannel: channel, receiverFactory: channel)
      do {
        _ = try await owner.start(engine, session: session, operationID: operationID)
        XCTAssertEqual(failure, .none)
      } catch CaptureReplay.Failure.timeout {
        XCTAssertEqual(failure, .timeout)
      } catch is CancellationError {
        XCTAssertEqual(failure, .cancel)
      }
      let closes = await channel.closes
      XCTAssertEqual(closes, 1)
    }
  }

  func testStaleCaptureEventIsDiscardedAfterGenerationChanges() async throws {
    let channel = CaptureReplay(transaction: 7, handle: 19)
    let owner = try await executor()
    let engine = CameraRemoteCaptureEngine(
      session: session, mode: .openCapture, commandChannel: channel, receiverFactory: channel)
    await channel.beforeEvent { await owner.invalidate() }
    do {
      _ = try await owner.start(engine, session: session, operationID: operationID)
      XCTFail("An invalidated executor published a stale result")
    } catch let error as CameraOperationLeaseError {
      XCTAssertEqual(error, .sessionInvalidated)
    }
    let closes = await channel.closes
    XCTAssertEqual(closes, 1)
  }
}

// Replay already-decoded values. The opaque code has no wire interpretation here.
private actor CaptureReplay: CameraCaptureCommandChannel, CameraCaptureReceiverFactory, CameraCaptureEventReceiver {
  enum Failure: Error { case none, timeout, cancel }
  private let transaction: UInt32?
  private let handle: UInt32?
  private let failure: Failure
  private var onRead: (@Sendable () async -> Void)?
  private(set) var sends = 0
  private(set) var closes = 0
  private(set) var boundSession: CameraRuntimeSessionIdentity?

  init(transaction: UInt32? = nil, handle: UInt32? = nil, failure: Failure = .none) {
    self.transaction = transaction
    self.handle = handle
    self.failure = failure
  }

  func beforeEvent(_ action: @escaping @Sendable () async -> Void) { onRead = action }

  func send(operationCode: UInt16, parameters: [UInt32], data: Data?) async throws -> CameraCaptureCommandResponse {
    sends += 1
    return .init(responseCode: 0x2001, transactionID: 7, parameters: [], data: nil)
  }

  func openEventReceiver(session: CameraRuntimeSessionIdentity) async throws -> any CameraCaptureEventReceiver {
    boundSession = session
    return self
  }

  func openThroughPictureReceiver(session: CameraRuntimeSessionIdentity) async throws -> any CameraThroughPictureReceiver {
    throw CameraCaptureEngineError.receiverUnavailable
  }

  func nextEvent() async throws -> CameraCaptureEvent {
    await onRead?()
    switch failure {
    case .none: return .init(eventCode: 0, transactionID: transaction, objectHandle: handle, payload: Data())
    case .timeout: throw Failure.timeout
    case .cancel: throw CancellationError()
    }
  }

  func close() async { closes += 1 }
}

extension CameraRemoteCaptureProductionTests {
  func testCaptureEvidenceValuesCarryLineageAndObjectInfo() {
    let evidence = CameraCaptureEvidence(
      session: session, operationID: operationID, kind: .objectEvent,
      transactionID: 7, objectHandle: 19, payloadSummary: Data([1, 2]))
    let info = CameraCaptureObjectInfo(
      handle: 19, storageID: 1, formatCode: 0x3801, compressedSize: 42,
      filename: "capture.jpg", captureDate: "unknown", orientation: nil)
    let completion = CameraCaptureCompletion(
      session: session, operationID: operationID, commandTransactionID: 7,
      objectHandle: 19, objectInfo: info, evidence: [evidence])
    let handoff = CameraCaptureDownloadHandoff(
      session: completion.session, captureOperationID: completion.operationID,
      object: completion.objectInfo, sourceEvidence: completion.evidence,
      expectedLength: UInt64(info.compressedSize))
    XCTAssertEqual(handoff.session, session)
    XCTAssertEqual(handoff.captureOperationID, operationID)
    XCTAssertEqual(handoff.object.handle, 19)
    XCTAssertEqual(handoff.expectedLength, 42)
  }
}

extension CameraRemoteCaptureProductionTests {
  func testCaptureCoordinatorRequiresMatchingFreshObjectInfo() async throws {
    let result = try await run(CaptureReplay(transaction: 7, handle: 19))
    let coordinator = CameraCaptureCoordinator(session: session, operationID: operationID)
    let info = CameraCaptureObjectInfo(
      handle: 19, storageID: 1, formatCode: 0x3801, compressedSize: 128,
      filename: "capture.jpg", captureDate: "unknown", orientation: nil)
    let completion = try coordinator.complete(result: result, objectInfo: info)
    XCTAssertEqual(completion.session, session)
    XCTAssertEqual(completion.operationID, operationID)
    XCTAssertEqual(completion.objectHandle, 19)
    XCTAssertEqual(completion.objectInfo, info)
    XCTAssertTrue(completion.evidence.contains { $0.kind == .commandAck })

    let wrong = CameraCaptureObjectInfo(
      handle: 20, storageID: 1, formatCode: 0x3801, compressedSize: 128,
      filename: "capture.jpg", captureDate: "unknown", orientation: nil)
    XCTAssertThrowsError(try coordinator.complete(result: result, objectInfo: wrong)) {
      XCTAssertEqual($0 as? CameraCaptureCoordinatorError, .objectHandleMismatch)
    }
  }
}

extension CameraRemoteCaptureProductionTests {
  func testStillCannotAuthorizeMovieOrOpenCapture() async throws {
    let owner = try await makeOperationFixture(session: session, capabilities: .init(session: session, assessments: [
      .remoteStillCapture: .init(capability: .remoteStillCapture, state: .supported, evidenceStatus: .verified),
      .captureEventPolling: .init(capability: .captureEventPolling, state: .supported, evidenceStatus: .verified),
      .captureObjectDownload: .init(capability: .captureObjectDownload, state: .supported, evidenceStatus: .verified)
    ]))
    let source = CaptureReplay(transaction: 7, handle: 19)
    for (mode, required) in [(CameraCaptureMode.movie, CameraCapability.remoteMovieCapture), (.openCapture, .openCapture)] {
      let engine = CameraRemoteCaptureEngine(session: session, mode: mode, commandChannel: source, receiverFactory: source)
      do {
        _ = try await owner.start(engine, session: session)
        XCTFail("Unverified capture mode")
      } catch let error as CameraOperationExecutionError {
        XCTAssertEqual(error, .capabilityUnavailable(required, .unknown))
      }
    }
    let sends = await source.sends
    XCTAssertEqual(sends, 0)
  }

  func testStillReadsObjectEventAndClosesReceiver() async throws {
    let source = CaptureReplay(transaction: 7, handle: 19)
    let result = try await run(source, mode: .still)
    XCTAssertEqual(result.objectHandle, 19)
    let closes = await source.closes
    XCTAssertEqual(closes, 1)
  }

  func testCaptureSubmissionRetainsTypedHandoffThroughQueueValue() {
    let info = CameraCaptureObjectInfo(
      handle: 19, storageID: 1, formatCode: 0x3801, compressedSize: 128,
      filename: "capture.jpg", captureDate: "unknown", orientation: nil)
    let handoff = CameraCaptureDownloadHandoff(
      session: session, captureOperationID: operationID, object: info,
      sourceEvidence: [], expectedLength: 128)
    let submission = CameraDownloadSubmission(
      id: operationID,
      requests: [CameraSessionQueuedDownload(handle: 19, mode: .original)],
      origin: .capture,
      completionPolicy: .returnToGallery,
      captureHandoff: handoff)
    XCTAssertEqual(submission.origin, .capture)
    XCTAssertEqual(submission.captureHandoff, handoff)
    XCTAssertEqual(submission.requests.count, 1)
    XCTAssertEqual(submission.requests.first?.handle, info.handle)
  }

  func testProductionFujifilmReceiverFactoryKeepsUnknownChannelUnavailable() async throws {
    let factory = FujifilmCaptureReceiverFactoryUnavailable()
    do {
      _ = try await factory.openEventReceiver(session: session)
      XCTFail("Unverified event channel was exposed")
    } catch let error as FujifilmCaptureChannelAdapterError {
      XCTAssertEqual(
        error,
        .channelUnavailable("Fujifilm capture event receiver is not wire-verified"))
    }
    do {
      _ = try await factory.openThroughPictureReceiver(session: session)
      XCTFail("Unverified through-picture channel was exposed")
    } catch let error as FujifilmCaptureChannelAdapterError {
      XCTAssertEqual(
        error,
        .channelUnavailable("Fujifilm through-picture receiver is not wire-verified"))
    }
  }
}
