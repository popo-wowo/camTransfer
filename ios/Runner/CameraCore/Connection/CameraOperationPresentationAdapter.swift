import Foundation

enum CameraOperationPresentationState: Equatable, Sendable {
  case available
  case unavailable(CameraCapabilityState)
}

struct CameraOperationPresentation: Equatable, Sendable {
  let stillCapture: CameraOperationPresentationState
  let movieCapture: CameraOperationPresentationState
  let openCapture: CameraOperationPresentationState
  let liveView: CameraOperationPresentationState
  let darkroom: CameraOperationPresentationState
}

/// Converts the verified runtime capability snapshot into UI-safe presentation
/// data. It has no socket, opcode, retry or connection ownership.
struct CameraOperationPresentationAdapter: Sendable {
  func presentation(for snapshot: CameraCapabilitySnapshot) -> CameraOperationPresentation {
    CameraOperationPresentation(
      stillCapture: state(snapshot, .remoteStillCapture),
      movieCapture: state(snapshot, .remoteMovieCapture),
      openCapture: state(snapshot, .openCapture),
      liveView: state(snapshot, .liveView),
      // Darkroom is local and does not need a camera capability.
      darkroom: .available
    )
  }

  private func state(
    _ snapshot: CameraCapabilitySnapshot,
    _ capability: CameraCapability
  ) -> CameraOperationPresentationState {
    let assessment = snapshot.assessment(for: capability)
    return assessment.permitsSideEffects ? .available : .unavailable(assessment.state)
  }
}
