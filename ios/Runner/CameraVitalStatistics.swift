import Foundation

enum CameraVitalError: LocalizedError {
  case busy, unsupported, unavailable, timeout, rejected, corrupt, identity, disconnected

  var errorDescription: String? {
    switch self {
    case .busy: return "相机正在使用中，请先结束当前连接或下载。"
    case .unsupported: return "此次蓝牙连接未提供完整的机身统计服务。"
    case .unavailable: return "请打开已配对的相机，保持蓝牙开启后重试。"
    case .timeout: return "相机响应超时，请保持相机唤醒后重试。"
    case .rejected: return "相机当前无法提供统计，请确认相机处于空闲状态。"
    case .corrupt: return "统计数据不完整或校验失败，上次记录已保留。"
    case .identity: return "统计文件与配对相机的序列号不符，未更新记录。"
    case .disconnected: return "蓝牙连接已断开，请重新读取。"
    }
  }
}

struct CameraVitalStatistics: Codable, Equatable {
  struct Lens: Codable, Equatable {
    var model: String?
    var serialNumber: String?
    var firmwareVersion: String?
  }

  let updated: Date
  let values: [String: Int64]
  let dates: [String: String]
  var lens: Lens?

  // Keys from XApp VitalFileEntity. Missing counters are unknown, never zero.
  static let shooting = [
    ("total_shot_count", "总拍摄次数"), ("electronic_shutter_count", "电子快门次数"),
    ("front_curtain_shutter_count", "电子前帘快门次数")
  ]
  static let shutter = [
    ("rear_curtain_shutter_count", "机械快门动作次数"),
    ("shutter_upper_limit_count", "快门额定次数"), ("shutter_exchange_count", "快门组件更换次数")
  ]
  static let health = [
    ("dust_reduction_count", "除尘次数"),
    ("temp_warning_count", "高温警告次数"), ("temp_warning_power_off_count", "过热关机次数"),
    ("battery_end_detection", "电量耗尽次数")
  ]
  static let usage = [
    ("total_operation_second", "累计运行时长"), ("shooting_mode_operation_second", "拍摄模式时长"),
    ("evf_total_display_second", "取景器显示时长"), ("start_count", "开机次数"),
    ("flash_count", "闪光灯触发次数"), ("gps_positioning_second", "GPS 定位时长"),
    ("lens_attachment_count", "镜头安装次数"), ("usb_insertion_count", "USB 连接次数"),
    ("command_dial_rotation", "拨盘转动次数"), ("command_dial_push", "拨盘按压次数"),
    ("ok_switch_count", "确认键次数"), ("s1_switch_count", "快门半按次数"),
    ("variable_finder_switching", "取景器切换次数"), ("zoom_drive_steps", "变焦步数")
  ]
  static let battery = [("body", "机身"), ("body_L", "机身左侧"), ("body_R", "机身右侧"),
                        ("grip", "手柄"), ("grip_L", "手柄左侧"), ("grip_R", "手柄右侧")]
  static let maintenance = [("cmos_cleaning_datetime", "上次传感器清洁"), ("sensor_dust_check_datetime", "上次灰尘检测")]

  static func batteryAgeGrade(_ value: Int64?) -> Int64? {
    guard let value, (0...100).contains(value) else { return nil }
    return value / 25
  }

  func daysSinceDustCheck(now: Date = Date()) -> Int? {
    guard let text = dates["sensor_dust_check_datetime"],
          let date = ISO8601DateFormatter().date(from: text), date <= now else { return nil }
    return Calendar(identifier: .gregorian).dateComponents([.day], from: date, to: now).day
  }

  static func decode(_ data: Data, serial: String?, now: Date = Date()) throws -> Self {
    guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
      throw CameraVitalError.corrupt
    }
    let expected = serial?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    if let body = (json["body_serial_number"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
       !body.isEmpty, !expected.isEmpty, body.caseInsensitiveCompare(expected) != .orderedSame {
      throw CameraVitalError.identity
    }
    func count(_ value: Any?) -> Int64? {
      guard let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
            let result = Int64(n.stringValue), result >= 0 else { return nil }
      return result
    }
    var values = [String: Int64]()
    for (key, _) in shooting + shutter + usage + health { values[key] = count(json[key]) }
    if let age = json["battery_age"] as? [String: Any] {
      for (key, _) in battery { values[key] = count(age[key]) }
    }
    var dates = [String: String]()
    for (key, _) in maintenance {
      if let text = json[key] as? String, !text.isEmpty, text.count <= 32,
         text.contains(where: { $0.isNumber && $0 != "0" }) {
        dates[key] = text
      }
    }
    guard !values.isEmpty || !dates.isEmpty else { throw CameraVitalError.corrupt }
    return Self(updated: now, values: values, dates: dates)
  }
}

struct CameraVitalCache {
  let defaults: UserDefaults
  init(defaults: UserDefaults = .standard) { self.defaults = defaults }

  private struct Entry: Codable {
    let cameraID: String
    let statistics: CameraVitalStatistics
  }
  private func key(_ id: UUID) -> String { "camera.vital.v1." + id.uuidString }
  func read(_ record: IOSCameraRememberedCameraRecord) -> CameraVitalStatistics? {
    guard let data = defaults.data(forKey: key(record.peripheralID)),
          let entry = try? JSONDecoder().decode(Entry.self, from: data),
          entry.cameraID == record.identity.cameraID else { return nil }
    return entry.statistics
  }
  func save(_ stats: CameraVitalStatistics, for record: IOSCameraRememberedCameraRecord) {
    let entry = Entry(cameraID: record.identity.cameraID, statistics: stats)
    if let data = try? JSONEncoder().encode(entry) {
      defaults.set(data, forKey: key(record.peripheralID))
    }
  }
  func color(for record: IOSCameraRememberedCameraRecord) -> String? {
    profileValue("color", for: record)
  }
  func setColor(_ color: String?, for record: IOSCameraRememberedCameraRecord) {
    setProfileValue(color, field: "color", for: record)
  }
  func note(for record: IOSCameraRememberedCameraRecord) -> String? {
    profileValue("note", for: record)
  }
  func setNote(_ note: String?, for record: IOSCameraRememberedCameraRecord) {
    setProfileValue(note, field: "note", for: record)
  }
  private func profileValue(_ field: String, for record: IOSCameraRememberedCameraRecord) -> String? {
    let entry = defaults.dictionary(forKey: key(record.peripheralID) + "." + field)
    guard entry?["cameraID"] as? String == record.identity.cameraID else { return nil }
    return entry?["name"] as? String
  }
  private func setProfileValue(_ value: String?, field: String, for record: IOSCameraRememberedCameraRecord) {
    let entry = value.map { ["cameraID": record.identity.cameraID, "name": $0] }
    defaults.set(entry, forKey: key(record.peripheralID) + "." + field)
  }
  func remove(_ id: UUID) {
    defaults.removeObject(forKey: key(id))
    defaults.removeObject(forKey: key(id) + ".color")
    defaults.removeObject(forKey: key(id) + ".note")
  }
}

@MainActor
protocol CameraVitalReading: AnyObject {
  func readVitalStatistics(for record: IOSCameraRememberedCameraRecord) async throws -> CameraVitalStatistics
}
