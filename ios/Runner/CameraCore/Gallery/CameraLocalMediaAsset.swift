import CryptoKit
import Foundation

struct CameraValidatedMediaAsset: Sendable, Equatable {
  enum MediaKind: String, Codable, Sendable { case raw, jpeg, heif, video, unknown }
  let id: UUID
  let sourceURL: URL
  let filename: String
  let kind: MediaKind
  let byteCount: Int64
  let sha256: String
  let metadata: CameraVendorDownloadMetadata?
  static func validate(fileURL: URL, filename: String, kind: MediaKind, metadata: CameraVendorDownloadMetadata? = nil, expectedByteCount: Int64? = nil) throws -> CameraValidatedMediaAsset {
    let values = try fileURL.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
    guard values.isRegularFile == true, let size = values.fileSize, size > 0 else { throw CameraMediaAssetError.invalidFile }
    let byteCount = Int64(size)
    if let expectedByteCount, expectedByteCount != byteCount { throw CameraMediaAssetError.sizeMismatch(expected: expectedByteCount, actual: byteCount) }
    let handle = try FileHandle(forReadingFrom: fileURL); defer { try? handle.close() }
    var hash = SHA256()
    var total: Int64 = 0
    while let chunk = try handle.read(upToCount: 1 << 20), !chunk.isEmpty {
      try Task.checkCancellation()
      hash.update(data: chunk)
      total += Int64(chunk.count)
    }
    guard total == byteCount else {
      throw CameraMediaAssetError.sizeMismatch(expected: byteCount, actual: total)
    }
    let digest = hash.finalize()
    return CameraValidatedMediaAsset(id: UUID(), sourceURL: fileURL.standardizedFileURL, filename: filename, kind: kind, byteCount: byteCount, sha256: digest.map { String(format: "%02x", $0) }.joined(), metadata: metadata)
  }
}
enum CameraMediaAssetError: Error, Equatable { case invalidFile; case sizeMismatch(expected: Int64, actual: Int64) }
