import CoreBluetooth
import Foundation

// XApp BTConstansKt, BTCameraModel.receiveFFFilePartialData and
// processTransactionState. Vital is one JSON file at index 0.
enum CameraVitalPort: String, CaseIterable {
  case request = "2674F0B0-F909-4E73-8656-338E9C74457F"
  case ready = "2F6CB772-1D69-448E-8819-FE6B5C20B094"
  case progress = "2E27ED9F-5506-41CD-BA48-DAC06669AD95"
  case size = "7F3400FE-17E7-4B80-8A0E-81B0343C1B49"
  case index = "051DD980-DF9D-4472-A2E1-35811DD24EE1"
  case chunk = "AC0C799A-FA6C-4DF5-BBC5-BB95CCE7E6EA"
  case info = "C922AC69-9480-4348-8F4B-9EE29BC30D1D"
  case result = "68052E8A-FB91-404F-8847-0EB4BE24308C"

  var requiredProperty: CBCharacteristicProperties {
    switch self {
    case .chunk, .info: return .read
    case .progress, .ready: return [.notify, .indicate]
    default: return .write
    }
  }
}

struct CameraVitalTransfer {
  typealias Port = CameraVitalPort
  enum Action: Equatable {
    case write(Port, Data), read(Port), wait, complete(CameraVitalStatistics)
  }
  let serial: String?
  private(set) var action = Action.write(.request, Data([2, 0]))
  private var ready = false
  private var started = false
  private var pendingChunks = 0
  private var fileFinished = false
  private var acknowledged = false
  private var bytes = Data()
  private var lastSequence: UInt16?
  private var result: CameraVitalStatistics?
  private var endReceived = false
  init(serial: String?) { self.serial = serial }

  private func word(_ data: Data, _ index: Int) -> UInt16 {
    UInt16(data[index]) | (UInt16(data[index + 1]) << 8)
  }

  mutating func receive(_ port: Port, data: Data) throws -> Action {
    // A notification may arrive before CoreBluetooth delivers its write ACK.
    switch port {
    case .ready:
      guard !started, !ready else { return .wait }
      guard data.count >= 2, word(data, 0) == 1 else { throw CameraVitalError.rejected }
      ready = true
    case .progress:
      guard started, data.count >= 4 else { return .wait }
      switch word(data, 0) {
      case 1, 2:
        if !endReceived { pendingChunks += 1 }
      case 3, 4: fileFinished = true
      case 5 where acknowledged: break
      default: throw CameraVitalError.rejected
      }
    case .chunk:
      guard action == .read(.chunk), data.count >= 8 else { throw CameraVitalError.corrupt }
      let sequence = word(data, 0)
      let length = Int(word(data, 2)) | (Int(word(data, 4)) << 16)
      guard (2...122).contains(length), data.count >= 6 + length,
            bytes.count + length <= 1024 * 1024 else { throw CameraVitalError.corrupt }
      endReceived = sequence == UInt16.max
      if !endReceived, let previous = lastSequence, sequence != previous &+ 1 {
        throw CameraVitalError.corrupt
      }
      lastSequence = sequence
      let end = 6 + length - (endReceived ? 2 : 0)
      bytes.append(contentsOf: data[6..<end])
      if endReceived {
        let checksum = bytes.reduce(UInt16(0)) { $0 &+ UInt16($1) }
        guard checksum == word(data, end) else { throw CameraVitalError.corrupt }
      }
      action = .wait
    case .info:
      guard action == .read(.info), data.count >= 44 else { throw CameraVitalError.corrupt }
      let size = Int(word(data, 40)) | (Int(word(data, 42)) << 16)
      guard size > 0, size <= bytes.count else { throw CameraVitalError.corrupt }
      result = try CameraVitalStatistics.decode(Data(bytes.prefix(size)), serial: serial)
      action = .write(.result, Data([1, 0]))
      return action
    default: return .wait
    }
    return advance()
  }

  mutating func written(_ port: Port) throws -> Action {
    guard case .write(let expected, _) = action, expected == port else { return .wait }
    switch port {
    case .request: action = .wait
    case .size:
      started = true
      action = .write(.index, Data([0, 0, 0, 0]))
      return action
    case .index: action = .wait
    case .result:
      if acknowledged, let result {
        action = .complete(result)
        return action
      }
      acknowledged = true
      action = .wait
    default: throw CameraVitalError.corrupt
    }
    return advance()
  }

  private mutating func advance() -> Action {
    guard action == .wait else { return .wait }
    if ready && !started {
      action = .write(.size, Data([120, 0, 0, 0]))
    } else if endReceived && result == nil {
      action = .read(.info)
    } else if acknowledged && fileFinished {
      action = .write(.result, Data([3, 0]))
    } else if pendingChunks > 0 && !endReceived {
      pendingChunks -= 1
      action = .read(.chunk)
    }
    return action
  }
}

// The existing remembered-device handshake owns discovery and subscriptions.
// A request never invokes transfer activation, Wi-Fi, or the gallery runtime.
final class CameraVitalOperation {
  private static let lensService = CBUUID(string: "15CA59FE-620C-464D-A987-223FAB660CDE")
  private static let lensFields: [(CBUUID, WritableKeyPath<CameraVitalStatistics.Lens, String?>)] = [
    (CBUUID(string: "68887A7A-10A7-4A4A-AADD-6F9DB1ABAA0E"), \.model),
    (CBUUID(string: "DF287E0C-C23F-4F80-AFDD-C2B570288CDB"), \.serialNumber),
    (CBUUID(string: "621A98D8-6314-4C3E-A683-EEA1D6166606"), \.firmwareVersion)
  ]

  let id: UUID
  let peripheralID: UUID
  private let completion: (Result<CameraVitalStatistics, Error>) -> Void
  private var transfer: CameraVitalTransfer
  private var ports = [CameraVitalPort: CBCharacteristic]()
  private var lensReads: [(CBCharacteristic, WritableKeyPath<CameraVitalStatistics.Lens, String?>)] = []
  private var statistics: CameraVitalStatistics?
  private weak var device: CBPeripheral?
  private var deadline: DispatchWorkItem?
  private var finished = false

  init(id: UUID, peripheralID: UUID, serial: String?,
       completion: @escaping (Result<CameraVitalStatistics, Error>) -> Void) {
    self.id = id
    self.peripheralID = peripheralID
    self.completion = completion
    transfer = CameraVitalTransfer(serial: serial)
    armTimeout(30)
  }

  func start(_ peripheral: CBPeripheral, characteristics: [CBUUID: CBCharacteristic]) {
    guard !finished, device == nil, peripheral.identifier == peripheralID else { return }
    for port in CameraVitalPort.allCases {
      guard let characteristic = characteristics[CBUUID(string: port.rawValue)],
            characteristic.service?.peripheral === peripheral,
            !characteristic.properties.intersection(port.requiredProperty).isEmpty,
            (port != .ready && port != .progress) || characteristic.isNotifying else {
        finish(.failure(CameraVitalError.unsupported))
        return
      }
      ports[port] = characteristic
    }
    device = peripheral
    lensReads = Self.lensFields.compactMap { uuid, field in
      guard let characteristic = characteristics[uuid],
            characteristic.service?.uuid == Self.lensService,
            characteristic.service?.peripheral === peripheral,
            characteristic.properties.contains(.read) else { return nil }
      return (characteristic, field)
    }
    perform(transfer.action)
  }

  func handle(_ peripheral: CBPeripheral, _ characteristic: CBCharacteristic,
              write: Bool, error: Error?) -> Bool {
    guard !finished, device === peripheral else { return false }
    if !write, let (next, field) = lensReads.first, statistics != nil, next === characteristic {
      if error == nil, let data = characteristic.value,
         let text = String(bytes: data.prefix { $0 != 0 }, encoding: .utf8)?
           .trimmingCharacters(in: .whitespacesAndNewlines),
         !text.isEmpty {
        if statistics?.lens == nil { statistics?.lens = .init() }
        statistics?.lens?[keyPath: field] = text
      }
      lensReads.removeFirst()
      readNextLensField()
      return true
    }
    guard statistics == nil,
          let port = CameraVitalPort(rawValue: characteristic.uuid.uuidString.uppercased()),
          ports[port] === characteristic else { return false }
    do {
      if let error { throw error }
      let action = try write ? transfer.written(port)
        : transfer.receive(port, data: characteristic.value ?? Data())
      perform(action)
    } catch { finish(.failure(error)) }
    return true
  }

  private func perform(_ action: CameraVitalTransfer.Action) {
    guard let device, !finished else { return }
    switch action {
    case .wait: return
    case .complete(let stats):
      statistics = stats
      readNextLensField()
    case .read(let port):
      guard let characteristic = ports[port] else { return finish(.failure(CameraVitalError.unsupported)) }
      armTimeout(10)
      device.readValue(for: characteristic)
    case .write(let port, let data):
      guard let characteristic = ports[port] else { return finish(.failure(CameraVitalError.unsupported)) }
      armTimeout(10)
      device.writeValue(data, for: characteristic, type: .withResponse)
    }
  }

  private func readNextLensField() {
    guard let statistics else { return }
    guard let (characteristic, _) = lensReads.first, let device else {
      finish(.success(statistics))
      return
    }
    deadline?.cancel()
    let item = DispatchWorkItem { [weak self] in
      guard let self, let statistics = self.statistics else { return }
      self.finish(.success(statistics))
    }
    deadline = item
    DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(2), execute: item)
    device.readValue(for: characteristic)
  }

  private func armTimeout(_ seconds: Int) {
    deadline?.cancel()
    let item = DispatchWorkItem { [weak self] in self?.finish(.failure(CameraVitalError.timeout)) }
    deadline = item
    DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(seconds), execute: item)
  }

  func finish(_ outcome: Result<CameraVitalStatistics, Error>) {
    guard !finished else { return }
    finished = true
    deadline?.cancel()
    if case .failure(CameraVitalError.disconnected) = outcome, let statistics {
      completion(.success(statistics))
    } else {
      completion(outcome)
    }
  }
}
