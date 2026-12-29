import Foundation

enum CameraMediaFormat: String, Codable, Hashable, CaseIterable, Sendable {
  case jpg
  case raw
  case heif
  // XApp exposes MOV and MP4 as separate file-type filters. Keep `video` as
  // a compatibility value for older intents that request their union.
  case mov
  case mp4
  case video

  static let galleryCases: [CameraMediaFormat] = [.jpg, .raw, .heif, .mov, .mp4]

  /// `video` was used by an earlier build as a union filter. Keep decoding it
  /// for old preferences, but make the canonical selection explicit MOV+MP4 so
  /// the UI and the camera query never have a third, ambiguous video branch.
  static func canonicalized(_ formats: Set<CameraMediaFormat>) -> Set<CameraMediaFormat> {
    guard formats.contains(.video) else { return formats }
    var result = formats
    result.remove(.video)
    result.insert(.mov)
    result.insert(.mp4)
    return result
  }

  var displayTitle: String {
    switch self {
    case .jpg: return "JPG"
    case .raw: return "RAW"
    case .heif: return "HEIF"
    case .mov: return "MOV"
    case .mp4: return "MP4"
    case .video: return "MOV/MP4"
    }
  }
}

enum CameraMediaFormatSelection: Equatable, Codable, Sendable {
  case all
  case selected(Set<CameraMediaFormat>)

  static func normalized(_ formats: Set<CameraMediaFormat>) -> CameraMediaFormatSelection {
    let canonical = CameraMediaFormat.canonicalized(formats)
    return canonical.isEmpty ? .all : .selected(canonical)
  }

  func selectingAll() -> CameraMediaFormatSelection {
    .all
  }

  var specificFormats: Set<CameraMediaFormat> {
    switch self {
    case .all:
      return []
    case .selected(let formats):
      return CameraMediaFormat.canonicalized(formats)
    }
  }

  init(from decoder: Decoder) throws {
    switch try CodableValue(from: decoder) {
    case .all:
      self = .all
    case .selected(let formats):
      self = Self.normalized(formats)
    }
  }

  func encode(to encoder: Encoder) throws {
    switch self {
    case .all:
      try CodableValue.all.encode(to: encoder)
    case .selected(let formats):
      try CodableValue.normalized(formats).encode(to: encoder)
    }
  }

  private enum CodableValue: Codable {
    case all
    case selected(Set<CameraMediaFormat>)

    static func normalized(_ formats: Set<CameraMediaFormat>) -> CodableValue {
      formats.isEmpty ? .all : .selected(formats)
    }
  }
}

enum CameraMediaDateSelection: Equatable, Codable, Sendable {
  case all
  case today
  case specificDay(Date)

  var isSpecificDay: Bool {
    if case .specificDay = self { return true }
    return false
  }
}

enum CameraMediaDownloadScope: String, Codable, Equatable, Sendable {
  case all
  case notDownloaded
  case downloaded
}

struct CameraMediaFilterRule: Equatable, Codable, Sendable {
  let formats: CameraMediaFormatSelection
  let date: CameraMediaDateSelection
  let downloadScope: CameraMediaDownloadScope

  static let galleryDefault = CameraMediaFilterRule(
    formats: .all,
    date: .all,
    downloadScope: .all
  )

  static let quickDownloadDefault = CameraMediaFilterRule(
    formats: .selected([.jpg]),
    date: .all,
    downloadScope: .notDownloaded
  )
}
