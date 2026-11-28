import Foundation
import XCTest
@testable import Runner

// Proposed reference/namespace tests are preserved in docs/app-store/
// pending-gallery-reference-admission-tests.swift.txt. That API is not implemented.
final class GalleryTerminalBoundaryTests: XCTestCase {
  func testRepositoryRejectsStaleGenerationSnapshotAndUnknownHandle() {
    let generation = CameraGalleryGenerationID(rawValue: 2)
    let snapshotID = CameraGallerySnapshotID()
    var repository = CameraGalleryRepository()
    repository.install(CameraGalleryCatalogSnapshot(
      snapshotID: snapshotID, dateGroups: [], orderedHandles: [42],
      items: [CameraGalleryCatalogItem(handle: 42, filename: "new.jpg",
        formatLabel: "JPG", captureDate: "", byteSizeText: "")]
    ), generation: generation)
    let thumbnail = CameraGalleryThumbnailResult(data: Data([1]), resolvedMetadata: nil)
    let details = CameraGalleryDetailsSourceResult(handle: 42,
      orientation: .confirmed(6), refinedFormat: .confirmed(.jpg), notes: [])
    let staleIdentities = [
      CameraGalleryChildIdentity(generation: CameraGalleryGenerationID(rawValue: 1), snapshotID: snapshotID, handle: 42),
      CameraGalleryChildIdentity(generation: generation, snapshotID: CameraGallerySnapshotID(), handle: 42),
      CameraGalleryChildIdentity(generation: generation, snapshotID: snapshotID, handle: 43)
    ]
    let originalItems = repository.items
    let originalEntries = repository.entries
    for identity in staleIdentities {
      XCTAssertFalse(repository.applyThumbnail(thumbnail, identity: identity))
      XCTAssertFalse(repository.applyDetails(details, identity: identity))
    }
    XCTAssertEqual(repository.items, originalItems)
    XCTAssertEqual(repository.entries, originalEntries)
    let current = CameraGalleryChildIdentity(generation: generation, snapshotID: snapshotID, handle: 42)
    XCTAssertTrue(repository.applyThumbnail(thumbnail, identity: current))
    XCTAssertTrue(repository.applyDetails(details, identity: current))
    XCTAssertEqual(repository.items.first?.thumbnailData, Data([1]))
    XCTAssertEqual(repository.entries.first?.details.orientation, .confirmed(6))
  }

  @MainActor
  func testInvalidatedSessionRejectsReadsBeforeTransport() async {
    let transport = TerminalBoundaryTransport()
    let fence = CameraSessionGenerationFence()
    let source = CameraSessionGalleryCatalogRuntimeSource(transport: transport, generationFence: fence)
    fence.invalidate()
    for operation in 0..<3 {
      do {
        switch operation {
        case 0: _ = try await source.loadThumbnail(handle: 42)
        case 1: _ = try await source.loadDetails(handle: 42)
        default: _ = try await source.loadExpandedCatalog()
        }
        XCTFail("Obsolete session returned a result")
      } catch { XCTAssertTrue(error is CancellationError) }
    }
    XCTAssertEqual(transport.readCount, 0)
  }

  @MainActor
  func testInvalidationDiscardsInflightThumbnailDetailsAndCatalog() async {
    for operation in 0..<3 {
      let transport = TerminalBoundaryTransport()
      let fence = CameraSessionGenerationFence()
      let source = CameraSessionGalleryCatalogRuntimeSource(transport: transport, generationFence: fence)
      let started = expectation(description: "Transport suspended")
      transport.onStart = { started.fulfill() }
      let task = Task {
        do {
          switch operation {
          case 0: _ = try await source.loadThumbnail(handle: 42)
          case 1: _ = try await source.loadDetails(handle: 42)
          default: _ = try await source.loadExpandedCatalog()
          }
          XCTFail("Result from an obsolete session escaped")
        } catch { XCTAssertTrue(error is CancellationError) }
      }
      await fulfillment(of: [started], timeout: 2)
      fence.invalidate()
      transport.resumeRead()
      await task.value
      XCTAssertEqual(transport.readCount, 1)
    }
  }
}

@MainActor
private final class TerminalBoundaryTransport: CameraSessionRuntimeTransport {
  var readCount = 0
  var onStart: (() -> Void)?
  private var pendingRead: CheckedContinuation<Void, Never>?

  private func read() async {
    readCount += 1
    guard let onStart else { return }
    await withCheckedContinuation { continuation in
      pendingRead = continuation
      onStart()
    }
  }
  func resumeRead() {
    let continuation = pendingRead
    pendingRead = nil
    continuation?.resume()
  }
  func fetchThumbnailWithInfo(for handle: Int) async throws -> CameraVendorGalleryThumbnail {
    await read()
    return CameraVendorGalleryThumbnail(data: Data([1]), item: nil)
  }
  func fetchObjectInfo(for handle: Int) async throws -> CameraVendorCameraObjectInfo {
    await read()
    return CameraVendorCameraObjectInfo(handle: handle, storageID: 1, formatCode: 0x3801,
      compressedSize: 1, thumbCompressedSize: 1, filename: "test.jpg", captureDate: "")
  }
  func fetchExpandedCameraCatalog() async throws -> CameraVendorCatalogSnapshot {
    await read()
    return CameraVendorCatalogSnapshot(dateGroups: [], orderedHandles: [], items: [])
  }
  func fetchPreviewImage(for handle: Int) async throws -> Data { Data() }
  func beginDownloadLease() {}
  func endDownloadLease() {}
  func beginVisibleThumbnailBatch(handles: [Int]) {}
  func finishVisibleThumbnailBatch(handles: [Int]) {}
  func startTransfer(handle: UInt32, mode: CameraVendorTransferDownloadMode) {}
  func cancelActiveTransfer(reason: String) {}
  func retireForSessionSupersession() {}
  func terminateCameraCommunication(reason: String) {}
}
