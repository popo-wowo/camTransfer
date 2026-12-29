import XCTest
@testable import Runner

final class CameraOperationPresentationAdapterTests: XCTestCase {
  func testUnknownCaptureCapabilitiesRemainUnavailable() {
    let session = CameraRuntimeSessionIdentity(id: "presentation", generation: 1)
    let presentation = CameraOperationPresentationAdapter().presentation(
      for: CameraCapabilitySnapshot(session: session))
    XCTAssertEqual(presentation.stillCapture, .unavailable(.unknown))
    XCTAssertEqual(presentation.movieCapture, .unavailable(.unknown))
    XCTAssertEqual(presentation.openCapture, .unavailable(.unknown))
    XCTAssertEqual(presentation.liveView, .unavailable(.unknown))
    XCTAssertEqual(presentation.darkroom, .available)
  }

  func testOnlyVerifiedSupportedCapabilityIsPresentedAsAvailable() {
    let session = CameraRuntimeSessionIdentity(id: "presentation", generation: 1)
    let snapshot = CameraCapabilitySnapshot(session: session, assessments: [
      .remoteStillCapture: .init(capability: .remoteStillCapture, state: .supported, evidenceStatus: .verified),
      .liveView: .init(capability: .liveView, state: .supported, evidenceStatus: .candidate)
    ])
    let presentation = CameraOperationPresentationAdapter().presentation(for: snapshot)
    XCTAssertEqual(presentation.stillCapture, .available)
    XCTAssertEqual(presentation.liveView, .unavailable(.supported))
  }
}
