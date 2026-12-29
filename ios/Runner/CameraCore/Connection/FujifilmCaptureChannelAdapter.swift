import Foundation

enum FujifilmCaptureChannelAdapterError: Error, Equatable {
  case physicalSessionUnavailable
  case channelUnavailable(String)
  case unavailable
  case objectUnresolved
  case objectInfoUnavailable
}

/// Adapts the already-open Fujifilm PTP command lane to the protocol-neutral
/// capture contract. It does not create sockets or a second session owner.
final class FujifilmCaptureCommandChannel: CameraCaptureCommandChannel, @unchecked Sendable {
  private let session: CameraRuntimeSessionIdentity
  private let wire: FujifilmPtpWireTransport
  private let lane: CameraCommandLane
  private let isCurrent: @Sendable () -> Bool

  init(
    session: CameraRuntimeSessionIdentity,
    wire: FujifilmPtpWireTransport,
    lane: CameraCommandLane,
    isCurrent: @escaping @Sendable () -> Bool
  ) {
    self.session = session
    self.wire = wire
    self.lane = lane
    self.isCurrent = isCurrent
  }

  func send(
    operationCode: UInt16,
    parameters: [UInt32],
    data: Data?
  ) async throws -> CameraCaptureCommandResponse {
    try Task.checkCancellation()
    guard isCurrent(), wire.isSessionConnected else {
      throw CameraCaptureEngineError.sessionMismatch
    }
    guard data == nil else {
      throw FujifilmCaptureChannelAdapterError.channelUnavailable(
        "capture data phase has no verified Fujifilm payload contract")
    }
    let response = try await lane.run(priority: .sessionMutation) { [wire] in
      guard wire.isSessionConnected else {
        throw CameraCaptureEngineError.sessionMismatch
      }
      let result = try wire.sendCommandCapturingResponse(
        operationCode: operationCode,
        parameters: parameters
      )
      return CameraCaptureCommandResponse(
        responseCode: result.responseCode,
        transactionID: result.transactionID,
        parameters: [],
        data: result.params.isEmpty ? nil : result.params
      )
    }
    guard isCurrent() else { throw CameraCaptureEngineError.sessionMismatch }
    return response
  }
}

/// The current checkout has no verified event or through-picture receiver
/// implementation for Fujifilm capture. Returning this error prevents an ACK
/// from being promoted to a completed capture and keeps unknown wire details
/// out of the command path.
struct FujifilmCaptureReceiverFactoryUnavailable: CameraCaptureReceiverFactory, Sendable {
  func openEventReceiver(
    session _: CameraRuntimeSessionIdentity
  ) async throws -> any CameraCaptureEventReceiver {
    throw FujifilmCaptureChannelAdapterError.channelUnavailable(
      "Fujifilm capture event receiver is not wire-verified")
  }

  func openThroughPictureReceiver(
    session _: CameraRuntimeSessionIdentity
  ) async throws -> any CameraThroughPictureReceiver {
    throw FujifilmCaptureChannelAdapterError.channelUnavailable(
      "Fujifilm through-picture receiver is not wire-verified")
  }
}

extension FujifilmGalleryEngine: CameraCaptureTransportProviding {
  func makeCaptureCommandChannel(
    session: CameraRuntimeSessionIdentity
  ) throws -> any CameraCaptureCommandChannel {
    guard let physical = activePhysicalSession,
          physical.runtimeIdentity == session,
          physical.terminationState == .active,
          let wire = lifecycle as? FujifilmPtpWireTransport else {
      throw FujifilmCaptureChannelAdapterError.physicalSessionUnavailable
    }
    return FujifilmCaptureCommandChannel(
      session: session,
      wire: wire,
      lane: commandLane,
      isCurrent: { [weak self, weak physical] in
        guard let self, let physical else { return false }
        return self.activePhysicalSession === physical &&
          physical.runtimeIdentity == session &&
          physical.terminationState == .active
      }
    )
  }

  func makeCaptureReceiverFactory(
    session: CameraRuntimeSessionIdentity
  ) throws -> any CameraCaptureReceiverFactory {
    guard let physical = activePhysicalSession,
          physical.runtimeIdentity == session,
          physical.terminationState == .active else {
      throw FujifilmCaptureChannelAdapterError.physicalSessionUnavailable
    }
    return FujifilmCaptureReceiverFactoryUnavailable()
  }
}
