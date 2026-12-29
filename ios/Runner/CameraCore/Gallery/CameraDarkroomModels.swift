import Foundation

struct CameraEditRecipe: Codable, Equatable, Sendable {
  let version: Int
  let exposure: Double
  let whiteBalanceTemperature: Double?
  let tint: Double?
  let contrast: Double
  let highlights: Double
  let shadows: Double
  let saturation: Double
  let sharpness: Double
  let filterIdentifier: String?
  init(version: Int = 1, exposure: Double = 0, whiteBalanceTemperature: Double? = nil,
       tint: Double? = nil, contrast: Double = 0, highlights: Double = 0, shadows: Double = 0,
       saturation: Double = 0, sharpness: Double = 0, filterIdentifier: String? = nil) {
    self.version = version
    self.exposure = exposure
    self.whiteBalanceTemperature = whiteBalanceTemperature
    self.tint = tint
    self.contrast = contrast
    self.highlights = highlights
    self.shadows = shadows
    self.saturation = saturation
    self.sharpness = sharpness
    self.filterIdentifier = filterIdentifier
  }
}

struct CameraRenderRequest: Sendable, Equatable {
  let asset: CameraValidatedMediaAsset
  let recipe: CameraEditRecipe
  let maximumPixelSize: Int?
}

struct CameraDarkroomDocument: Sendable, Equatable {
  let asset: CameraValidatedMediaAsset
  let recipe: CameraEditRecipe
  let editVersion: Int
  init(asset: CameraValidatedMediaAsset, recipe: CameraEditRecipe = CameraEditRecipe(), editVersion: Int = 0) {
    self.asset = asset
    self.recipe = recipe
    self.editVersion = max(0, editVersion)
  }
}
