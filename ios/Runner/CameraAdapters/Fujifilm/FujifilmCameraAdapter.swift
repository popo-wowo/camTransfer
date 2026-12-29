import Foundation

struct FujifilmCameraAdapter: CameraAdapter {
  let profile: FujifilmXSeriesProfile

  let descriptor = CameraAdapterDescriptor(
    id: "fujifilm-x-series",
    displayName: "FUJIFILM X Series",
    legalDisclaimer: "FUJIFILM is a trademark of FUJIFILM Corporation. This app is not affiliated with or endorsed by FUJIFILM Corporation."
  )

  @MainActor func makeBleService() -> any CameraBleConnectionService {
    FujifilmBleTransport()
  }

  func makeEngines() -> CameraProductionEngines {
    let owner = FujifilmGalleryEngine()
    return CameraProductionEngines(gallery: owner, connection: owner, wifi: owner.wifiCoordinator)
  }
}
