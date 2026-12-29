import Foundation
import UIKit
import XCTest
@testable import Runner

final class CameraDarkroomTests: XCTestCase {
  private func makeDirectory() throws -> URL {
    let directory = FileManager.default.temporaryDirectory
      .appendingPathComponent(UUID().uuidString, isDirectory: true)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    addTeardownBlock { try FileManager.default.removeItem(at: directory) }
    return directory
  }

  private func makeJPEG(at url: URL) throws -> CameraValidatedMediaAsset {
    let renderer = UIGraphicsImageRenderer(size: CGSize(width: 8, height: 8))
    let bytes = renderer.jpegData(withCompressionQuality: 0.9) { context in
      UIColor(white: 0.45, alpha: 1).setFill()
      context.fill(CGRect(x: 0, y: 0, width: 8, height: 8))
    }
    try bytes.write(to: url, options: .atomic)
    return try CameraValidatedMediaAsset.validate(
      fileURL: url, filename: url.lastPathComponent, kind: .jpeg,
      expectedByteCount: Int64(bytes.count))
  }

  private struct Fixture {
    let root: URL
    let transfer: CameraValidatedMediaAsset
    let original: CameraValidatedMediaAsset
    let editor: CameraDarkroomEngine
  }

  private func makeFixture() async throws -> Fixture {
    let root = try makeDirectory()
    let transfer = try makeJPEG(at: root.appendingPathComponent("transfer.jpg"))
    let store = CameraLocalMediaAssetStore(root: root.appendingPathComponent("assets"))
    let original = try await store.commitOriginal(
      from: transfer.sourceURL, filename: transfer.filename, kind: .jpeg,
      expectedByteCount: transfer.byteCount)
    XCTAssertNotEqual(original.sourceURL, transfer.sourceURL)
    XCTAssertEqual(original.sha256, transfer.sha256)
    return Fixture(root: root, transfer: transfer, original: original,
                   editor: CameraDarkroomEngine(store: store))
  }

  private func assertUnchanged(_ asset: CameraValidatedMediaAsset) throws {
    let checked = try CameraValidatedMediaAsset.validate(
      fileURL: asset.sourceURL, filename: asset.filename, kind: asset.kind,
      expectedByteCount: asset.byteCount)
    XCTAssertEqual(checked.sha256, asset.sha256)
  }

  func testDarkroomRevalidatesMissingOrEmptyOriginal() async throws {
    let fixture = try await makeFixture()
    let original = fixture.original
    _ = try await fixture.editor.open(original)
    try FileManager.default.removeItem(at: original.sourceURL)
    do {
      _ = try await fixture.editor.open(original)
      XCTFail("Missing original was accepted")
    } catch {}
    try Data().write(to: original.sourceURL)
    do {
      _ = try await fixture.editor.open(original)
      XCTFail("Empty original was accepted")
    } catch {}
  }

  func testDarkroomRejectsUnvalidatedTemporaryFile() async throws {
    let fixture = try await makeFixture()
    _ = try await fixture.editor.open(fixture.original)
    // Even a byte-identical, hashed transfer lacks the store's commit.
    do {
      _ = try await fixture.editor.open(fixture.transfer)
      XCTFail("Transport-owned file was accepted")
    } catch {}
    try assertUnchanged(fixture.transfer)
  }

  func testRecipeSaveDoesNotModifyOriginalAsset() async throws {
    let fixture = try await makeFixture()
    try FileManager.default.removeItem(at: fixture.transfer.sourceURL)
    let document = try await fixture.editor.open(fixture.original)
    let recipe = CameraEditRecipe(exposure: -1)
    let edited = try await fixture.editor.save(recipe, for: document)
    XCTAssertEqual(edited.editVersion, document.editVersion + 1)
    let reopened = try await fixture.editor.open(fixture.original)
    XCTAssertEqual(reopened, edited)
    XCTAssertEqual(reopened.recipe.exposure, -1)
    try assertUnchanged(fixture.original)
  }

  private func grayLevel(_ data: Data) throws -> Int {
    let cgImage = try XCTUnwrap(UIImage(data: data)?.cgImage)
    var gray: UInt8 = 0
    try withUnsafeMutableBytes(of: &gray) { buffer in
      let context = try XCTUnwrap(CGContext(
        data: buffer.baseAddress, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 1,
        space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue))
      context.draw(cgImage, in: CGRect(x: 0, y: 0, width: 1, height: 1))
    }
    return Int(gray)
  }

  func testPreviewAndExportUseSameRecipeVersion() async throws {
    let fixture = try await makeFixture()
    let document = try await fixture.editor.open(fixture.original)
    let recipe = CameraEditRecipe(exposure: 1)
    let edited = try await fixture.editor.save(recipe, for: document)
    let preview = try await fixture.editor.preview(edited, maximumPixelSize: 4)
    let exported = try await fixture.editor.exportJPEG(edited)
    let originalLevel = try grayLevel(Data(contentsOf: fixture.original.sourceURL))
    let previewLevel = try grayLevel(preview)
    let exportedLevel = try grayLevel(Data(contentsOf: exported.sourceURL))
    // A uniform gray fixture makes JPEG size/quality differences negligible.
    XCTAssertGreaterThan(previewLevel, originalLevel + 10)
    XCTAssertEqual(previewLevel, exportedLevel, accuracy: 4)
    let reopened = try await fixture.editor.open(fixture.original)
    XCTAssertEqual(reopened.editVersion, edited.editVersion)
    XCTAssertEqual(reopened.recipe, edited.recipe)
  }

  private func fileSnapshot(_ root: URL) throws -> [URL: Data] {
    let enumerator = try XCTUnwrap(FileManager.default.enumerator(
      at: root, includingPropertiesForKeys: [.isRegularFileKey]))
    var snapshot: [URL: Data] = [:]
    for case let file as URL in enumerator {
      if try file.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true {
        snapshot[file] = try Data(contentsOf: file)
      }
    }
    return snapshot
  }

  func testExportIsValidatedBeforeAtomicCommit() async throws {
    let fixture = try await makeFixture()
    let document = try await fixture.editor.open(fixture.original)
    let result = try await fixture.editor.exportJPEG(document)
    XCTAssertNotEqual(result.sourceURL, fixture.original.sourceURL)
    try assertUnchanged(result)
    XCTAssertNotNil(UIImage(contentsOfFile: result.sourceURL.path)?.cgImage)

    // Fail revalidation on the same document. No new output or partial
    // replacement of a previously committed export may become visible.
    try Data().write(to: fixture.original.sourceURL)
    let before = try fileSnapshot(fixture.root)
    do {
      _ = try await fixture.editor.exportJPEG(document)
      XCTFail("Export ignored a truncated original")
    } catch {}
    XCTAssertEqual(try fileSnapshot(fixture.root), before)
  }

  func testCancellationRemovesOnlyTemporaryDerivative() async throws {
    let fixture = try await makeFixture()
    let original = try await fixture.editor.open(fixture.original)
    let recipe = CameraEditRecipe(exposure: -1)
    let document = try await fixture.editor.save(recipe, for: original)
    let previous = try await fixture.editor.exportJPEG(document)
    let before = try fileSnapshot(fixture.root)
    let task = Task {
      withUnsafeCurrentTask { $0?.cancel() }
      return try await fixture.editor.exportJPEG(document)
    }
    do {
      _ = try await task.value
      XCTFail("Cancelled export committed a derivative")
    } catch is CancellationError {}
    XCTAssertEqual(try fileSnapshot(fixture.root), before)
    try assertUnchanged(fixture.original)
    try assertUnchanged(previous)
    let reopened = try await fixture.editor.open(fixture.original)
    XCTAssertEqual(reopened.recipe, document.recipe)
    XCTAssertEqual(reopened.editVersion, document.editVersion)
  }
}

extension CameraDarkroomTests {
  private func temporaryFile() -> URL {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    addTeardownBlock { try? FileManager.default.removeItem(at: url) }
    return url
  }

  func testDarkroomRejectsMissingOrEmptyAsset() throws {
    let url = temporaryFile()
    XCTAssertThrowsError(try CameraValidatedMediaAsset.validate(
      fileURL: url, filename: "missing.jpg", kind: .jpeg))
    try Data().write(to: url)
    XCTAssertThrowsError(try CameraValidatedMediaAsset.validate(
      fileURL: url, filename: "empty.jpg", kind: .jpeg)) {
      XCTAssertEqual($0 as? CameraMediaAssetError, .invalidFile)
    }
  }

  func testIncompleteTransferFailsValidationBeforeEditing() throws {
    let url = temporaryFile()
    try Data([1, 2]).write(to: url)
    XCTAssertThrowsError(try CameraValidatedMediaAsset.validate(
      fileURL: url, filename: "partial.jpg", kind: .jpeg, expectedByteCount: 3)) {
      XCTAssertEqual($0 as? CameraMediaAssetError, .sizeMismatch(expected: 3, actual: 2))
    }
  }

  func testDocumentVersionKeepsValidatedOriginalImmutable() throws {
    let url = temporaryFile()
    let bytes = Data([1, 2, 3])
    try bytes.write(to: url)
    let asset = try CameraValidatedMediaAsset.validate(
      fileURL: url, filename: "original.jpg", kind: .jpeg)
    let original = CameraDarkroomDocument(asset: asset)
    let edited = CameraDarkroomDocument(asset: asset, editVersion: 1)
    XCTAssertEqual(original.editVersion, 0)
    XCTAssertEqual(edited.editVersion, 1)
    XCTAssertEqual(edited.asset, original.asset)
    XCTAssertEqual(try Data(contentsOf: url), bytes)
    let checked = try CameraValidatedMediaAsset.validate(
      fileURL: url, filename: asset.filename, kind: asset.kind, expectedByteCount: asset.byteCount)
    XCTAssertEqual(checked.sha256, asset.sha256)
  }
}

extension CameraDarkroomTests {
  func testStoreReopensOriginalAndEditsAndDetectsSameSizeReplacement() async throws {
    let fixture = try await makeFixture()
    let doc = try await fixture.editor.open(fixture.original)
    let edited = try await fixture.editor.save(.init(exposure: 1), for: doc)
    let store = CameraLocalMediaAssetStore(root: fixture.root.appendingPathComponent("assets"))
    let reopened = try await store.openOriginal(id: fixture.original.id)
    let persisted = try await CameraDarkroomEngine(store: store).open(reopened)
    XCTAssertEqual(edited, persisted)
    do {
      _ = try await fixture.editor.save(.init(), for: doc)
      XCTFail("Stale revision accepted")
    } catch CameraOriginalStoreError.staleVersion {}
    var data = try Data(contentsOf: reopened.sourceURL)
    data[data.count / 2] ^= 1
    try data.write(to: reopened.sourceURL)
    do {
      _ = try await store.openOriginal(id: reopened.id)
      XCTFail("Replacement was accepted")
    } catch CameraOriginalStoreError.changedOriginal {}
  }

  func testCorruptAndCancelledStagedDerivativesLeaveNoFiles() async throws {
    let fixture = try await makeFixture()
    let doc = try await fixture.editor.open(fixture.original)
    let store = CameraLocalMediaAssetStore(root: fixture.root.appendingPathComponent("assets"))
    let before = try fileSnapshot(fixture.root)
    do {
      _ = try await store.commitJPEG(Data([1, 2, 3]), for: doc)
      XCTFail("Invalid JPEG accepted")
    } catch CameraOriginalStoreError.invalidImage {}
    let bytes = try Data(contentsOf: fixture.original.sourceURL)
    do {
      _ = try await store.commitJPEG(bytes, for: doc) { throw CancellationError() }
      XCTFail("Cancelled export committed")
    } catch is CancellationError {}
    XCTAssertEqual(try fileSnapshot(fixture.root), before)
  }
}
