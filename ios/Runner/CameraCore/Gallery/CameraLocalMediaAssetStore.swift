import Foundation
import ImageIO

enum CameraOriginalStoreError: Error, Equatable {
  case notCommitted, changedOriginal, invalidImage, staleVersion
}

actor CameraLocalMediaAssetStore {
  private struct Record: Codable {
    let filename: String
    let kind: CameraValidatedMediaAsset.MediaKind
    let byteCount: Int64
    let sha256: String
    var recipe: CameraEditRecipe
    var editVersion: Int
  }

  private let root: URL
  private let files = FileManager.default

  init(root: URL) { self.root = root.standardizedFileURL }

  func commit(
    downloadedFile: CameraVendorDownloadedFile,
    handoff: CameraCaptureDownloadHandoff
  ) throws -> CameraValidatedMediaAsset {
    guard handoff.object.handle != 0,
          UInt32(exactly: downloadedFile.metadata?.handle ?? Int(handoff.object.handle)) == handoff.object.handle,
          downloadedFile.mediaType == .photo else {
      throw CameraOriginalStoreError.invalidImage
    }
    let kind: CameraValidatedMediaAsset.MediaKind
    let lower = downloadedFile.filename.lowercased()
    if lower.hasSuffix(".heic") || lower.hasSuffix(".heif") {
      kind = .heif
    } else {
      kind = .jpeg
    }
    return try commitOriginal(
      from: downloadedFile.fileURL,
      filename: downloadedFile.filename,
      kind: kind,
      expectedByteCount: Int64(handoff.object.compressedSize))
  }

  private func directory(_ id: UUID) -> URL {
    root.appendingPathComponent(id.uuidString, isDirectory: true)
  }

  private func record(_ id: UUID) throws -> Record {
    let url = directory(id).appendingPathComponent("record.json")
    guard files.fileExists(atPath: url.path) else { throw CameraOriginalStoreError.notCommitted }
    return try JSONDecoder().decode(Record.self, from: Data(contentsOf: url))
  }

  private func save(_ record: Record, in folder: URL) throws {
    try Task.checkCancellation()
    try JSONEncoder().encode(record).write(to: folder.appendingPathComponent("record.json"), options: .atomic)
  }

  private func validateImage(_ url: URL, kind: CameraValidatedMediaAsset.MediaKind) throws {
    guard kind == .jpeg || kind == .heif,
          let source = CGImageSourceCreateWithURL(url as CFURL, nil),
          let type = CGImageSourceGetType(source) as String?,
          (kind == .jpeg ? type == "public.jpeg" : ["public.heic", "public.heif"].contains(type)),
          CGImageSourceGetStatus(source) == .statusComplete,
          CGImageSourceCreateThumbnailAtIndex(source, 0, [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 64
          ] as CFDictionary) != nil else { throw CameraOriginalStoreError.invalidImage }
  }

  func commitOriginal(
    from source: URL, filename: String, kind: CameraValidatedMediaAsset.MediaKind, expectedByteCount: Int64?
  ) throws -> CameraValidatedMediaAsset {
    try Task.checkCancellation()
    guard try source.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true
    else { throw CameraMediaAssetError.invalidFile }
    try files.createDirectory(at: root, withIntermediateDirectories: true)
    let stage = root.appendingPathComponent(".import-" + UUID().uuidString, isDirectory: true)
    try files.createDirectory(at: stage, withIntermediateDirectories: false)
    defer { try? files.removeItem(at: stage) }
    let file = stage.appendingPathComponent("original")
    try files.copyItem(at: source, to: file)
    let original = try CameraValidatedMediaAsset.validate(
      fileURL: file, filename: (filename as NSString).lastPathComponent,
      kind: kind, expectedByteCount: expectedByteCount)
    try validateImage(file, kind: kind)
    let info = Record(filename: original.filename, kind: kind, byteCount: original.byteCount,
                      sha256: original.sha256, recipe: .init(), editVersion: 0)
    try save(info, in: stage)
    try Task.checkCancellation()
    try files.moveItem(at: stage, to: directory(original.id))
    return try openOriginal(id: original.id)
  }

  func openOriginal(id: UUID) throws -> CameraValidatedMediaAsset {
    let info = try record(id)
    let url = directory(id).appendingPathComponent("original")
    let checked = try CameraValidatedMediaAsset.validate(
      fileURL: url, filename: info.filename, kind: info.kind, expectedByteCount: info.byteCount)
    guard checked.sha256 == info.sha256 else { throw CameraOriginalStoreError.changedOriginal }
    return CameraValidatedMediaAsset(
      id: id, sourceURL: checked.sourceURL, filename: info.filename, kind: info.kind,
      byteCount: info.byteCount, sha256: info.sha256, metadata: nil)
  }

  func verifyOriginal(_ asset: CameraValidatedMediaAsset) throws -> CameraValidatedMediaAsset {
    guard try openOriginal(id: asset.id) == asset else { throw CameraOriginalStoreError.notCommitted }
    return asset
  }

  func document(for asset: CameraValidatedMediaAsset) throws -> CameraDarkroomDocument {
    _ = try verifyOriginal(asset)
    let info = try record(asset.id)
    return CameraDarkroomDocument(asset: asset, recipe: info.recipe, editVersion: info.editVersion)
  }

  func update(_ recipe: CameraEditRecipe, for current: CameraDarkroomDocument) throws -> CameraDarkroomDocument {
    guard try document(for: current.asset) == current else { throw CameraOriginalStoreError.staleVersion }
    var info = try record(current.asset.id)
    info.editVersion += 1
    info.recipe = recipe
    try save(info, in: directory(current.asset.id))
    return .init(asset: current.asset, recipe: recipe, editVersion: info.editVersion)
  }

  func commitJPEG(
    _ bytes: Data, for document: CameraDarkroomDocument,
    beforeCommit: @Sendable () throws -> Void = {}
  ) throws -> CameraValidatedMediaAsset {
    try Task.checkCancellation()
    let folder = directory(document.asset.id)
    let stage = folder.appendingPathComponent(".export-" + UUID().uuidString)
    defer { try? files.removeItem(at: stage) }
    try bytes.write(to: stage, options: .withoutOverwriting)
    let filename = UUID().uuidString + ".jpg"
    let checked = try CameraValidatedMediaAsset.validate(
      fileURL: stage, filename: filename, kind: .jpeg, expectedByteCount: Int64(bytes.count))
    try validateImage(stage, kind: .jpeg)
    try beforeCommit()
    guard try self.document(for: document.asset) == document else { throw CameraOriginalStoreError.staleVersion }
    let destination = folder.appendingPathComponent(filename)
    try Task.checkCancellation()
    try files.moveItem(at: stage, to: destination)
    return .init(id: checked.id, sourceURL: destination, filename: filename, kind: .jpeg,
                 byteCount: checked.byteCount, sha256: checked.sha256, metadata: nil)
  }

  func remove(asset: CameraValidatedMediaAsset) throws {
    _ = try verifyOriginal(asset)
    try files.removeItem(at: directory(asset.id))
  }
}
