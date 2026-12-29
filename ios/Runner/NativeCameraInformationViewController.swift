import UIKit

final class NativeCameraInformationViewController: UITableViewController {
  private enum ProfileAction { case color, note }
  private struct Row {
    let title: String
    let value: String
    var action: ProfileAction? = nil
    var highlighted = false
  }
  private let record: IOSCameraRememberedCameraRecord
  private let runtime: CameraSessionRuntime
  private var statistics: CameraVitalStatistics?
  private var sections: [(title: String, rows: [Row])] = []
  private var refreshTask: Task<Void, Never>?
  private var message: String?
  private let spinner = UIActivityIndicatorView(style: .medium)

  init(record: IOSCameraRememberedCameraRecord, runtime: CameraSessionRuntime) {
    self.record = record
    self.runtime = runtime
    statistics = CameraVitalCache().read(record)
    super.init(style: .insetGrouped)
  }
  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError() }

  override func viewDidLoad() {
    super.viewDidLoad()
    title = "相机信息"
    navigationItem.leftBarButtonItem = UIBarButtonItem(
      barButtonSystemItem: .done, target: self, action: #selector(done)
    )
    navigationController?.navigationBar.tintColor = NativeLuxuryTheme.accent
    tableView.backgroundColor = NativeLuxuryTheme.background
    tableView.rowHeight = UITableView.automaticDimension
    tableView.estimatedRowHeight = 50
    render()
  }

  override func viewDidDisappear(_ animated: Bool) {
    super.viewDidDisappear(animated)
    refreshTask?.cancel()
  }

  @objc private func done() {
    refreshTask?.cancel()
    dismiss(animated: true)
  }

  @objc private func refresh() {
    guard refreshTask == nil else { return }
    message = "正在通过蓝牙读取机身统计，请保持相机唤醒。"
    refreshTask = Task { [weak self, runtime, record] in
      do {
        let statistics = try await runtime.refreshStatistics(for: record)
        self?.statistics = statistics
        self?.message = nil
      } catch {
        self?.message = error is CancellationError ? nil : error.localizedDescription
      }
      self?.refreshTask = nil
      self?.render()
    }
    render()
  }

  private func render() {
    if refreshTask != nil {
      spinner.startAnimating()
      navigationItem.rightBarButtonItem = UIBarButtonItem(customView: spinner)
    } else {
      spinner.stopAnimating()
      navigationItem.rightBarButtonItem = UIBarButtonItem(
        title: statistics == nil ? "读取统计" : "刷新统计", style: .plain,
        target: self, action: #selector(refresh)
      )
    }
    func value(_ text: String?) -> String {
      guard let text = text?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else { return "未读取" }
      return text
    }
    let cache = CameraVitalCache()
    sections = [("机身信息", [
      Row(title: "相机名称", value: record.identity.displayName),
      Row(title: "序列号", value: value(record.identity.serialNumber)),
      Row(title: "固件版本", value: value(record.firmwareVersion)),
      Row(title: "机身颜色", value: cache.color(for: record) ?? "未设置", action: .color),
      Row(title: "备注", value: cache.note(for: record) ?? "添加备注", action: .note)
    ])]
    appendStatisticsSections()
    sections.append(("连接信息", [
      Row(title: "配对手机", value: value(record.connectedDeviceName)),
      Row(title: "相机 Wi-Fi", value: value(record.wifiCredential?.ssid))
    ]))
    tableView.reloadData()
  }

  private func appendStatisticsSections() {
    let unknown = statistics == nil ? "待同步" : "未返回"
    sections.append(("拍摄统计", CameraVitalStatistics.shooting.map { key, title in
      let value = statistics?.values[key].map { "\(formattedCount($0)) 次" } ?? unknown
      return Row(title: title, value: value, highlighted: key == "total_shot_count")
    }))
    sections.append(("机械快门", CameraVitalStatistics.shutter.map { key, title in
      let value = statistics?.values[key].map { "\(formattedCount($0)) 次" } ?? unknown
      return Row(title: title, value: value)
    }))

    let battery = CameraVitalStatistics.battery.compactMap { key, title -> Row? in
      guard let grade = CameraVitalStatistics.batteryAgeGrade(statistics?.values[key]) else { return nil }
      return Row(title: title, value: "\(grade) 级（0–4）")
    }
    sections.append(("电池老化等级", battery.isEmpty ? [Row(title: "电池老化", value: unknown)] : battery))

    let dustDays = statistics?.daysSinceDustCheck().map { "\(formattedCount(Int64($0))) 天" }
    var maintenance = [Row(title: "距上次灰尘检测", value: dustDays ?? unknown)]
    maintenance += CameraVitalStatistics.maintenance.map { key, title in
      Row(title: title, value: statistics?.dates[key] ?? unknown)
    }
    maintenance += reportedCounterRows(CameraVitalStatistics.health)
    sections.append(("传感器与保养", maintenance))

    if let lens = statistics?.lens {
      let lensRows = [("型号", lens.model), ("序列号", lens.serialNumber), ("固件版本", lens.firmwareVersion)]
      sections.append(("同步时安装的镜头", lensRows.compactMap { title, field in
        field.map { Row(title: title, value: $0) }
      }))
    }
    let usage = reportedCounterRows(CameraVitalStatistics.usage)
    if !usage.isEmpty { sections.append(("使用统计", usage)) }
  }

  private func reportedCounterRows(_ fields: [(String, String)]) -> [Row] {
    let durationFormatter = DateComponentsFormatter()
    durationFormatter.allowedUnits = [.hour, .minute, .second]
    durationFormatter.unitsStyle = .abbreviated
    return fields.compactMap { key, title in
      guard let number = statistics?.values[key] else { return nil }
      let value: String
      if key.hasSuffix("_second") {
        value = durationFormatter.string(from: TimeInterval(number)) ?? "\(formattedCount(number)) 秒"
      } else {
        value = formattedCount(number)
      }
      return Row(title: title, value: value)
    }
  }

  private func formattedCount(_ number: Int64) -> String {
    NumberFormatter.localizedString(from: NSNumber(value: number), number: .decimal)
  }

  override func numberOfSections(in tableView: UITableView) -> Int { sections.count }
  override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int {
    sections[section].rows.count
  }
  override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? {
    sections[section].title
  }
  override func tableView(_ tableView: UITableView, willSelectRowAt indexPath: IndexPath) -> IndexPath? {
    sections[indexPath.section].rows[indexPath.row].action == nil ? nil : indexPath
  }
  override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
    tableView.deselectRow(at: indexPath, animated: true)
    switch sections[indexPath.section].rows[indexPath.row].action {
    case .color: editColor(at: indexPath)
    case .note: editNote()
    case nil: break
    }
  }

  private func editColor(at indexPath: IndexPath) {
    let menu = UIAlertController(title: "机身颜色", message: "仅用于本机显示，不修改相机设置。", preferredStyle: .actionSheet)
    for color in ["黑色", "银色", "炭黑", "炭银", "白色", "其他", "清除设置"] {
      menu.addAction(UIAlertAction(title: color, style: .default) { [weak self] _ in
        guard let self else { return }
        CameraVitalCache().setColor(color == "清除设置" ? nil : color, for: self.record)
        self.render()
      })
    }
    menu.addAction(UIAlertAction(title: "取消", style: .cancel))
    menu.popoverPresentationController?.sourceView = tableView
    menu.popoverPresentationController?.sourceRect = tableView.rectForRow(at: indexPath)
    present(menu, animated: true)
  }

  private func editNote() {
    let alert = UIAlertController(title: "相机备注", message: nil, preferredStyle: .alert)
    alert.addTextField { field in
      field.text = CameraVitalCache().note(for: self.record)
      field.placeholder = "添加备注"
    }
    alert.addAction(UIAlertAction(title: "取消", style: .cancel))
    alert.addAction(UIAlertAction(title: "保存", style: .default) { [weak self, weak alert] _ in
      guard let self else { return }
      let note = alert?.textFields?.first?.text?.trimmingCharacters(in: .whitespacesAndNewlines)
      CameraVitalCache().setNote(note?.isEmpty == false ? note : nil, for: self.record)
      self.render()
    })
    present(alert, animated: true)
  }
  override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? {
    guard section == 0 else { return nil }
    var text = message.map { [$0] } ?? []
    if let statistics {
      let time = DateFormatter.localizedString(from: statistics.updated, dateStyle: .medium, timeStyle: .short)
      text.append("上次同步于 \(time)，仅显示相机提供的统计。")
    } else if message == nil {
      text.append("开启相机，点右上角「读取统计」获取快门次数、使用时长等信息。支持的项目因相机和固件而异。")
    }
    return text.joined(separator: "\n")
  }
  override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
    let cell = tableView.dequeueReusableCell(withIdentifier: "info")
      ?? UITableViewCell(style: .value1, reuseIdentifier: "info")
    let row = sections[indexPath.section].rows[indexPath.row]
    cell.accessoryType = row.action == nil ? .none : .disclosureIndicator
    cell.selectionStyle = row.action == nil ? .none : .default
    cell.backgroundColor = NativeLuxuryTheme.cardBackground
    var content = cell.defaultContentConfiguration()
    content.text = row.title
    content.textProperties.color = NativeLuxuryTheme.ink
    if row.highlighted {
      let font = UIFont.preferredFont(forTextStyle: .headline)
      content.textProperties.font = font
      content.secondaryTextProperties.font = .monospacedDigitSystemFont(ofSize: font.pointSize, weight: .semibold)
    }
    content.secondaryText = row.value
    content.secondaryTextProperties.color = NativeLuxuryTheme.secondaryInk
    content.secondaryTextProperties.numberOfLines = 0
    cell.contentConfiguration = content
    return cell
  }
}
