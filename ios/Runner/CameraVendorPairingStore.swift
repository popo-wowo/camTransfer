import Foundation

struct CameraVendorPairedCameraRecord: Codable, Equatable {
  let peripheralID: UUID
  let deviceName: String
  let serialNumber: String
  let connectedDeviceName: String?
  let firmwareVersion: String?
  let appVariant: CameraVendorAppVariant
  let preferredWifiNetwork: CameraVendorWifiNetworkConfiguration?
  let systemBluetoothPairingValidatedAt: Date?

  init(
    peripheralID: UUID,
    deviceName: String,
    serialNumber: String,
    connectedDeviceName: String? = nil,
    firmwareVersion: String? = nil,
    appVariant: CameraVendorAppVariant,
    preferredWifiNetwork: CameraVendorWifiNetworkConfiguration?,
    systemBluetoothPairingValidatedAt: Date? = nil
  ) {
    self.peripheralID = peripheralID
    self.deviceName = deviceName
    self.serialNumber = serialNumber
    self.connectedDeviceName = connectedDeviceName
    self.firmwareVersion = firmwareVersion
    self.appVariant = appVariant
    self.preferredWifiNetwork = preferredWifiNetwork
    self.systemBluetoothPairingValidatedAt = systemBluetoothPairingValidatedAt
  }

  var connectionSummary: CameraVendorConnectionSummary {
    CameraVendorConnectionSummary(
      deviceName: CameraVendorCameraNamePolicy.resolve(
        observedName: deviceName,
        serialNumber: serialNumber,
        peripheralID: peripheralID
      ),
      serialNumber: serialNumber,
      connectedDeviceName: connectedDeviceName ?? CameraVendorHandshakeIdentityPolicy.currentConnectedDeviceName(),
      preferredWifiNetwork: preferredWifiNetwork
    )
  }

  var resolvedDisplayName: String {
    CameraVendorCameraNamePolicy.resolve(
      observedName: deviceName,
      serialNumber: serialNumber,
      peripheralID: peripheralID
    )
  }
}

enum CameraVendorCameraNamePolicy {
  static func resolve(observedName: String?, serialNumber: String?, peripheralID: UUID?) -> String {
    if let observedName = normalized(observedName), !observedName.isEmpty {
      return observedName
    }
    if let serialNumber = normalized(serialNumber), !serialNumber.isEmpty, serialNumber != "-" {
      return "相机 \(serialNumber.suffix(6))"
    }
    if let peripheralID {
      return "相机 \(peripheralID.uuidString.prefix(8))"
    }
    return "相机"
  }

  private static func normalized(_ value: String?) -> String? {
    value?.trimmingCharacters(in: .whitespacesAndNewlines)
  }
}

enum CameraVendorStoredPairingPolicy {
  static func canEnterGallery(record: CameraVendorPairedCameraRecord) -> Bool {
    guard let wifi = record.preferredWifiNetwork else {
      return false
    }
    return IOSCameraWifiCredential.official(
      ssid: wifi.ssid,
      passphrase: wifi.passphrase,
      bssid: wifi.bssid,
      source: .bleHandshake
    ) != nil
  }

  static func hasVerifiedSystemBluetoothPairing(record: CameraVendorPairedCameraRecord) -> Bool {
    record.systemBluetoothPairingValidatedAt != nil
  }

  static func shouldRequireSystemBluetoothCleanupForUnverifiedRecord(
    _ record: CameraVendorPairedCameraRecord
  ) -> Bool {
    false
  }

  static func matchesRememberedIdentity(
    record: CameraVendorPairedCameraRecord,
    summary: CameraVendorConnectionSummary,
    peripheralID: UUID?
  ) -> Bool {
    let rememberedCameraID = cameraID(
      serialNumber: record.serialNumber,
      deviceName: record.deviceName,
      peripheralID: record.peripheralID,
      wifiSSID: record.preferredWifiNetwork?.ssid
    )
    let candidateCameraID = cameraID(
      serialNumber: summary.serialNumber,
      deviceName: summary.deviceName,
      peripheralID: peripheralID,
      wifiSSID: summary.wifiConfigurations.first?.ssid
    )
    if isOfficialCameraID(rememberedCameraID), isOfficialCameraID(candidateCameraID) {
      return rememberedCameraID == candidateCameraID
    }

    let rememberedSerial = normalizedIdentity(record.serialNumber)
    let connectedSerial = normalizedIdentity(summary.serialNumber)
    if !rememberedSerial.isEmpty, !connectedSerial.isEmpty {
      return rememberedSerial == connectedSerial
    }

    let rememberedEndpoint = normalizedEndpoint(record.peripheralID)
    let connectedEndpoint = normalizedEndpoint(peripheralID)
    if !rememberedEndpoint.isEmpty, !connectedEndpoint.isEmpty {
      return rememberedEndpoint == connectedEndpoint
    }

    let rememberedName = normalizedIdentity(record.deviceName)
    let connectedName = normalizedIdentity(summary.deviceName)
    return !rememberedName.isEmpty
      && !connectedName.isEmpty
      && rememberedName == connectedName
  }

  private static func cameraID(
    serialNumber: String?,
    deviceName: String?,
    peripheralID: UUID?,
    wifiSSID: String?
  ) -> String {
    let serial = normalizedIdentity(serialNumber)
    let name = normalizedIdentity(deviceName)
    if !serial.isEmpty, !name.isEmpty {
      return "\(serial)_\(name)"
    }

    return [
      serial,
      name,
      normalizedEndpoint(peripheralID),
      normalizedIdentity(wifiSSID),
    ].first(where: { !$0.isEmpty }) ?? ""
  }

  private static func normalizedIdentity(_ value: String?) -> String {
    value?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
  }

  private static func normalizedEndpoint(_ value: UUID?) -> String {
    value?.uuidString.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() ?? ""
  }

  private static func isOfficialCameraID(_ value: String) -> Bool {
    value.contains("_")
  }
}

final class CameraVendorPairedCameraStore {
  static let storageKey = "CamTransfer.LastPairedCamera"
  static let listStorageKey = "CamTransfer.PairedCameras"

  private let defaults: UserDefaults
  private let legacyStorageKey: String
  private let listStorageKey: String
  private let encoder = JSONEncoder()
  private let decoder = JSONDecoder()

  init(
    defaults: UserDefaults = .standard,
    storageKey: String = CameraVendorPairedCameraStore.storageKey,
    listStorageKey: String? = nil
  ) {
    self.defaults = defaults
    self.legacyStorageKey = storageKey
    if let listStorageKey {
      self.listStorageKey = listStorageKey
    } else if storageKey == CameraVendorPairedCameraStore.storageKey {
      self.listStorageKey = CameraVendorPairedCameraStore.listStorageKey
    } else {
      self.listStorageKey = "\(storageKey).List"
    }
  }

  func load() -> CameraVendorPairedCameraRecord? {
    loadAll().first
  }

  func loadAll() -> [CameraVendorPairedCameraRecord] {
    if let data = defaults.data(forKey: listStorageKey) {
      guard let records = try? decoder.decode([CameraVendorPairedCameraRecord].self, from: data) else {
        defaults.removeObject(forKey: listStorageKey)
        return loadLegacyRecord().map { [$0] } ?? []
      }
      return unique(records)
    }

    guard let legacyRecord = loadLegacyRecord() else {
      return []
    }
    saveAll([legacyRecord])
    defaults.removeObject(forKey: legacyStorageKey)
    return [legacyRecord]
  }

  @discardableResult
  func save(_ record: CameraVendorPairedCameraRecord) -> Bool {
    let savedRecords = loadAll()
    if let existing = savedRecords.first(where: { isSameCamera($0, record) }) {
      // A failed metadata read is not evidence that the stored credentials or
      // camera identity changed. Keep the last complete record across retries.
      if CameraVendorStoredPairingPolicy.canEnterGallery(record: existing),
         !CameraVendorStoredPairingPolicy.canEnterGallery(record: record) { return false }
      let savedSerial = existing.serialNumber.trimmingCharacters(in: .whitespacesAndNewlines)
      if !savedSerial.isEmpty, savedSerial != "-" {
        let newSerial = record.serialNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !newSerial.isEmpty, newSerial != "-",
              CameraVendorStoredPairingPolicy.matchesRememberedIdentity(
                record: existing,
                summary: record.connectionSummary,
                peripheralID: record.peripheralID
              ) else { return false }
      } else {
        // An interrupted earlier read may have saved Wi-Fi but no serial.
        // Enrich that record only on the same remembered BLE endpoint.
        guard existing.peripheralID == record.peripheralID else { return false }
      }
    }
    var records = savedRecords.filter { !isSameCamera($0, record) }
    records.insert(record, at: 0)
    saveAll(records)
    return true
  }

  func remove(peripheralID: UUID) {
    saveAll(loadAll().filter { $0.peripheralID != peripheralID })
  }

  func clear() {
    defaults.removeObject(forKey: listStorageKey)
    defaults.removeObject(forKey: legacyStorageKey)
  }

  private func loadLegacyRecord() -> CameraVendorPairedCameraRecord? {
    guard let data = defaults.data(forKey: legacyStorageKey) else {
      return nil
    }

    guard let record = try? decoder.decode(CameraVendorPairedCameraRecord.self, from: data) else {
      defaults.removeObject(forKey: legacyStorageKey)
      return nil
    }

    return record
  }

  private func saveAll(_ records: [CameraVendorPairedCameraRecord]) {
    let cleaned = unique(records)
    guard !cleaned.isEmpty else {
      clear()
      return
    }
    guard let data = try? encoder.encode(cleaned) else { return }
    defaults.set(data, forKey: listStorageKey)
    defaults.removeObject(forKey: legacyStorageKey)
  }

  private func unique(_ records: [CameraVendorPairedCameraRecord]) -> [CameraVendorPairedCameraRecord] {
    var result: [CameraVendorPairedCameraRecord] = []
    for record in records where !result.contains(where: { isSameCamera($0, record) }) {
      result.append(record)
    }
    return result
  }

  private func isSameCamera(
    _ lhs: CameraVendorPairedCameraRecord,
    _ rhs: CameraVendorPairedCameraRecord
  ) -> Bool {
    if lhs.peripheralID == rhs.peripheralID {
      return true
    }
    let leftSerial = lhs.serialNumber.trimmingCharacters(in: .whitespacesAndNewlines)
    let rightSerial = rhs.serialNumber.trimmingCharacters(in: .whitespacesAndNewlines)
    return !leftSerial.isEmpty && leftSerial != "-" && leftSerial == rightSerial
  }
}

enum CameraVendorRememberedPairingPolicy {
  static func shouldSkipManualPairingConfirmation(
    rememberedPeripheralID: UUID?,
    selectedPeripheralID: UUID?
  ) -> Bool {
    guard let rememberedPeripheralID, let selectedPeripheralID else {
      return false
    }
    return rememberedPeripheralID == selectedPeripheralID
  }

  /// A CoreBluetooth peripheral identifier can change after the camera's
  /// advertising endpoint is recreated. Once the active GATT session has read
  /// the same non-empty serial number as the remembered record, that serial is
  /// the identity evidence used for the reconnect decision.
  static func shouldSkipManualPairingConfirmation(
    rememberedPeripheralID: UUID?,
    selectedPeripheralID: UUID?,
    rememberedSerialNumber: String?,
    selectedSerialNumber: String?
  ) -> Bool {
    if shouldSkipManualPairingConfirmation(
      rememberedPeripheralID: rememberedPeripheralID,
      selectedPeripheralID: selectedPeripheralID
    ) {
      return true
    }

    guard let rememberedSerialNumber, let selectedSerialNumber else {
      return false
    }
    let remembered = normalizedIdentity(rememberedSerialNumber)
    let selected = normalizedIdentity(selectedSerialNumber)
    guard !remembered.isEmpty, remembered != "-", !selected.isEmpty, selected != "-" else {
      return false
    }
    return remembered == selected
  }

  static func shouldBypassManualConfirmation(
    isRememberedPeripheral: Bool,
    isAlreadyPairedIdentificationNumber: Bool
  ) -> Bool {
    isRememberedPeripheral
  }

  private static func normalizedIdentity(_ value: String) -> String {
    value.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
  }
}

enum CameraVendorRememberedPairingConsistencyPolicy {
  static func isStalePairingCandidate(
    record: CameraVendorPairedCameraRecord,
    camera: CameraVendorDiscoveredCamera
  ) -> Bool {
    guard record.peripheralID != camera.id else {
      return false
    }

    let rememberedName = normalized(record.deviceName)
    let discoveredName = normalized(camera.name)
    return !rememberedName.isEmpty && rememberedName == discoveredName
  }

  static func stalePairingCandidate(
    records: [CameraVendorPairedCameraRecord],
    cameras: [CameraVendorDiscoveredCamera]
  ) -> (record: CameraVendorPairedCameraRecord, camera: CameraVendorDiscoveredCamera)? {
    for camera in cameras {
      if let record = records.first(where: { isStalePairingCandidate(record: $0, camera: camera) }) {
        return (record, camera)
      }
    }
    return nil
  }

  private static func normalized(_ value: String) -> String {
    value.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
  }
}

enum CameraVendorFreshPairingRegistrationPolicy {
  static func shouldRequireSystemBluetoothCleanup(
    hasRememberedRecord: Bool,
    isAlreadyPairedIdentificationNumber: Bool
  ) -> Bool {
    isAlreadyPairedIdentificationNumber && !hasRememberedRecord
  }
}

enum CameraVendorRememberedRedReconnectAdmissionPolicy {
  static func shouldAdmit(
    observedPeripheralID: UUID,
    rememberedPeripheralID: UUID?,
    serviceUUIDs: [String]
  ) -> Bool {
    guard observedPeripheralID == rememberedPeripheralID else {
      return false
    }

    let connectedDeviceInformationRed =
      CameraVendorDeviceMatcher.securePairServiceUUIDString.uppercased()
    return serviceUUIDs.contains {
      $0.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        == connectedDeviceInformationRed
    }
  }
}

enum CameraVendorRememberedRedReconnectIdentityRejectionReason: String, Equatable {
  case endpointMismatch = "endpoint-mismatch"
  case missingRememberedSerial = "missing-remembered-serial"
  case missingConnectedSerial = "missing-connected-serial"
  case serialMismatch = "serial-mismatch"

  var terminalFailure: CameraVendorRememberedGalleryTerminalFailure {
    switch self {
    case .missingRememberedSerial, .missingConnectedSerial:
      return .incompleteHandshake
    case .endpointMismatch, .serialMismatch:
      return .identityMismatch
    }
  }

  var userFacingStatus: String {
    if terminalFailure == .incompleteHandshake { return terminalFailure.issue.reason }
    return "相机身份校验失败，请重新配对"
  }
}

enum CameraVendorRememberedRedReconnectIdentityDecision: Equatable {
  case notRequired
  case accepted
  case rejected(reason: CameraVendorRememberedRedReconnectIdentityRejectionReason)
}

enum CameraVendorRememberedRedReconnectIdentityPolicy {
  static func decision(
    admission: CameraVendorAdvertisementAdmission,
    rememberedPeripheralID: UUID?,
    connectedPeripheralID: UUID?,
    rememberedSerialNumber: String?,
    connectedSerialNumber: String?
  ) -> CameraVendorRememberedRedReconnectIdentityDecision {
    guard admission == .rememberedRedReconnect else {
      return .notRequired
    }

    let rememberedSerial = normalizedSerial(rememberedSerialNumber)
    guard !rememberedSerial.isEmpty, rememberedSerial != "-" else {
      return .rejected(reason: .missingRememberedSerial)
    }

    let connectedSerial = normalizedSerial(connectedSerialNumber)
    guard !connectedSerial.isEmpty, connectedSerial != "-" else {
      return .rejected(reason: .missingConnectedSerial)
    }

    guard rememberedSerial == connectedSerial else {
      return .rejected(reason: .serialMismatch)
    }
    // CoreBluetooth endpoint identifiers can rotate while the camera identity
    // remains the same. Serial-number equality is the identity proof here.
    return .accepted
  }

  private static func normalizedSerial(_ value: String?) -> String {
    value?
      .trimmingCharacters(in: CharacterSet(charactersIn: "\0"))
      .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
  }
}

enum CameraVendorRememberedReconnectPolicy {
  static let shouldStartNormalDiscoveryAfterTargetTimeout = false
  static let shouldTrySystemRetrievedPeripheralBeforeScanning = false
}

enum CameraVendorConnectionResetPolicy {
  static func shouldSkipPassiveResetDuringTransferHandoff(
    force: Bool,
    didCompleteHandshakeCallback: Bool,
    hasCompletedPairing: Bool,
    hasUserInitiatedTransfer: Bool,
    hasPendingHandshakeSummary: Bool,
    isRunningTransferActivation: Bool,
    awaitingBluetoothDisconnectForWifiHandoff: Bool,
    awaitingTransferActivationStateChange: Bool
  ) -> Bool {
    guard !force else { return false }
    if isRunningTransferActivation || awaitingBluetoothDisconnectForWifiHandoff || awaitingTransferActivationStateChange {
      return true
    }
    return !didCompleteHandshakeCallback
      && hasCompletedPairing
      && hasUserInitiatedTransfer
      && hasPendingHandshakeSummary
  }
}
