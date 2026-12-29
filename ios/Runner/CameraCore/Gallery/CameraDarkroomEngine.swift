import CoreImage
import Foundation
import UIKit

enum CameraDarkroomError: Error, Equatable { case unsupportedMedia, unsupportedRecipe }

actor CameraDarkroomEngine {
  private let store: CameraLocalMediaAssetStore
  private let context = CIContext()

  init(store: CameraLocalMediaAssetStore) { self.store = store }

  func open(_ asset: CameraValidatedMediaAsset) async throws -> CameraDarkroomDocument {
    try await store.document(for: asset)
  }

  func save(_ recipe: CameraEditRecipe, for document: CameraDarkroomDocument) async throws -> CameraDarkroomDocument {
    try validate(recipe)
    return try await store.update(recipe, for: document)
  }

  func preview(_ document: CameraDarkroomDocument, maximumPixelSize: Int?) async throws -> Data {
    try await render(document, maximumPixelSize: maximumPixelSize)
  }

  func exportJPEG(_ document: CameraDarkroomDocument) async throws -> CameraValidatedMediaAsset {
    let data = try await render(document, maximumPixelSize: nil)
    return try await store.commitJPEG(data, for: document)
  }

  private func validate(_ recipe: CameraEditRecipe) throws {
    guard recipe.exposure.isFinite, recipe == CameraEditRecipe(exposure: recipe.exposure)
    else { throw CameraDarkroomError.unsupportedRecipe }
  }

  private func render(_ document: CameraDarkroomDocument, maximumPixelSize: Int?) async throws -> Data {
    try Task.checkCancellation()
    guard try await store.document(for: document.asset) == document else {
      throw CameraOriginalStoreError.staleVersion
    }
    try validate(document.recipe)
    guard var image = CIImage(contentsOf: document.asset.sourceURL, options: [.applyOrientationProperty: true])
    else { throw CameraDarkroomError.unsupportedMedia }
    if let limit = maximumPixelSize, limit > 0 {
      let scale = min(1, CGFloat(limit) / max(image.extent.width, image.extent.height))
      image = image.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
    }
    if document.recipe.exposure != 0 {
      image = image.applyingFilter("CIExposureAdjust", parameters: [kCIInputEVKey: document.recipe.exposure])
    }
    try Task.checkCancellation()
    guard let cg = context.createCGImage(image, from: image.extent),
          let data = UIImage(cgImage: cg).jpegData(compressionQuality: 0.92)
    else { throw CameraDarkroomError.unsupportedMedia }
    try Task.checkCancellation()
    return data
  }
}
