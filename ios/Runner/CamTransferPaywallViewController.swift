import StoreKit
import UIKit

final class CamTransferPaywallViewController: UIViewController {
  private let access = CamTransferProAccessController.shared
  private let store = CamTransferProStore.shared
  private let connection: CamTransferProConnection
  private let reason: CamTransferProRestrictionReason?
  private var selectedOption: CamTransferProPurchaseOption?
  private var products: [String: Product] = [:]
  private var cards: [CamTransferProPurchaseOption: CamTransferPlanCard] = [:]
  private let titleLabel = NativeLuxuryTheme.makeTitleLabel("解锁传图", size: 30)
  private let content = UIStackView()
  private let plans = UIStackView()
  private let primaryButton = UIButton(type: .system)
  private let statusLabel = UILabel()
  private let trialLabel = UILabel()
  private let restoreButton = UIButton(type: .system)
  private let retryButton = UIButton(type: .system)
  private let benefits = UIStackView()
  private let benefitsTitle = UILabel()
  private let savingLabel = UILabel()
  private var isBusy = false

  init(connection: CamTransferProConnection = .wireless, reason: CamTransferProRestrictionReason? = nil) {
    self.connection = connection
    self.reason = reason
    super.init(nibName: nil, bundle: nil)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  override func viewDidLoad() {
    super.viewDidLoad()
    overrideUserInterfaceStyle = .light
    view.backgroundColor = PaywallStyle.background
    let scroll = UIScrollView()
    let purchaseArea = UIView()
    let purchaseStack = UIStackView()
    for item in [scroll, purchaseArea, purchaseStack, content] { item.translatesAutoresizingMaskIntoConstraints = false }
    purchaseArea.backgroundColor = PaywallStyle.footer
    purchaseStack.axis = .vertical
    purchaseStack.spacing = 10
    content.axis = .vertical
    content.spacing = 14
    scroll.alwaysBounceVertical = true
    view.addSubview(scroll)
    view.addSubview(purchaseArea)
    scroll.addSubview(content)
    purchaseArea.addSubview(purchaseStack)
    NSLayoutConstraint.activate([
      scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
      scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
      scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
      scroll.bottomAnchor.constraint(equalTo: purchaseArea.topAnchor),
      content.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 24),
      content.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -20),
      content.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 24),
      content.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -24),
      purchaseArea.leadingAnchor.constraint(equalTo: view.leadingAnchor),
      purchaseArea.trailingAnchor.constraint(equalTo: view.trailingAnchor),
      purchaseArea.bottomAnchor.constraint(equalTo: view.bottomAnchor),
      purchaseStack.topAnchor.constraint(equalTo: purchaseArea.topAnchor, constant: 16),
      purchaseStack.leadingAnchor.constraint(equalTo: purchaseArea.leadingAnchor, constant: 24),
      purchaseStack.trailingAnchor.constraint(equalTo: purchaseArea.trailingAnchor, constant: -24),
      purchaseStack.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -12)
    ])
    let header = UIStackView()
    header.alignment = .center
    header.spacing = 9
    let icon = UIImageView(image: UIImage(named: "PaywallBrand"))
    icon.layer.cornerRadius = 9
    icon.clipsToBounds = true
    NSLayoutConstraint.activate([icon.widthAnchor.constraint(equalToConstant: 32), icon.heightAnchor.constraint(equalToConstant: 32)])
    header.addArrangedSubview(icon)
    header.addArrangedSubview(label("CamTransfer", size: 14, weight: .semibold, color: PaywallStyle.ink))
    let pro = PaddingLabel(horizontal: 5, vertical: 3)
    pro.text = "PRO"
    pro.font = .systemFont(ofSize: 8, weight: .bold)
    pro.textColor = PaywallStyle.orange
    pro.backgroundColor = PaywallStyle.selected
    pro.layer.cornerRadius = 4
    pro.clipsToBounds = true
    pro.setContentHuggingPriority(.required, for: .horizontal)
    header.addArrangedSubview(pro)
    header.addArrangedSubview(UIView())
    let close = UIButton(type: .system)
    close.setImage(UIImage(systemName: "xmark"), for: .normal)
    close.backgroundColor = PaywallStyle.footer
    close.layer.cornerRadius = 22
    close.contentEdgeInsets = UIEdgeInsets(top: 13, left: 13, bottom: 13, right: 13)
    close.tintColor = PaywallStyle.muted
    close.accessibilityLabel = "关闭购买页"
    close.widthAnchor.constraint(equalToConstant: 44).isActive = true
    close.heightAnchor.constraint(equalToConstant: 44).isActive = true
    close.addTarget(self, action: #selector(closeTapped), for: .touchUpInside)
    header.addArrangedSubview(close)
    content.addArrangedSubview(header)
    content.setCustomSpacing(28, after: header)
    content.addArrangedSubview(label("为热爱拍摄的你", size: 11, color: PaywallStyle.orange))
    titleLabel.font = .systemFont(ofSize: 34, weight: .semibold)
    titleLabel.textColor = PaywallStyle.ink
    titleLabel.numberOfLines = 0
    content.addArrangedSubview(titleLabel)
    content.addArrangedSubview(label(reason?.message ?? "有线或无线，\n选择适合你的传图方式。", size: 13))
    plans.axis = .horizontal
    plans.distribution = .fillEqually
    plans.spacing = 8
    content.addArrangedSubview(plans)
    content.setCustomSpacing(28, after: content.arrangedSubviews[content.arrangedSubviews.count - 2])
    content.setCustomSpacing(24, after: plans)
    let benefitHeader = UIStackView()
    benefitsTitle.font = .systemFont(ofSize: 12, weight: .semibold)
    benefitsTitle.textColor = PaywallStyle.ink
    benefitHeader.addArrangedSubview(benefitsTitle)
    benefitHeader.addArrangedSubview(UIView())
    benefitHeader.addArrangedSubview(label("永久使用", size: 10))
    content.addArrangedSubview(benefitHeader)
    content.addArrangedSubview(divider())
    benefits.axis = .vertical
    benefits.spacing = 12
    content.addArrangedSubview(benefits)
    savingLabel.font = .systemFont(ofSize: 11)
    savingLabel.numberOfLines = 0
    savingLabel.textColor = PaywallStyle.muted
    content.addArrangedSubview(savingLabel)
    statusLabel.font = .systemFont(ofSize: 11)
    statusLabel.numberOfLines = 0
    statusLabel.textColor = PaywallStyle.muted
    content.addArrangedSubview(statusLabel)
    retryButton.setTitle("重新获取价格", for: .normal)
    retryButton.titleLabel?.font = .systemFont(ofSize: 12)
    retryButton.tintColor = PaywallStyle.orange
    retryButton.addTarget(self, action: #selector(retryTapped), for: .touchUpInside)
    content.addArrangedSubview(retryButton)
    _ = divider(at: purchaseArea)
    trialLabel.numberOfLines = 0
    trialLabel.textAlignment = .center
    trialLabel.font = .systemFont(ofSize: 11)
    trialLabel.textColor = PaywallStyle.muted
    purchaseStack.addArrangedSubview(trialLabel)
    var config = UIButton.Configuration.filled()
    config.baseBackgroundColor = PaywallStyle.orange
    config.baseForegroundColor = .white
    config.background.cornerRadius = 12
    config.background.image = UIGraphicsImageRenderer(size: CGSize(width: 1, height: 50)).image { context in
      let colors = [UIColor(red: 0.86, green: 0.46, blue: 0.24, alpha: 1).cgColor, PaywallStyle.orange.cgColor] as CFArray
      if let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1]) {
        context.cgContext.drawLinearGradient(gradient, start: .zero, end: CGPoint(x: 0, y: 50), options: [])
      }
    }
    primaryButton.configuration = config
    primaryButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 50).isActive = true
    primaryButton.accessibilityIdentifier = "paywall.purchase"
    primaryButton.addTarget(self, action: #selector(purchaseTapped), for: .touchUpInside)
    purchaseStack.addArrangedSubview(primaryButton)
    let terms = label("一次性付款，不自动续费", size: 11)
    terms.textAlignment = .center
    purchaseStack.addArrangedSubview(terms)
    let footer = UIStackView()
    footer.distribution = .fillEqually
    restoreButton.setTitle("恢复购买", for: .normal)
    restoreButton.addTarget(self, action: #selector(restoreTapped), for: .touchUpInside)
    footer.addArrangedSubview(restoreButton)
    for (text, document) in [
      ("使用条款", CamTransferLegalDocument.terms),
      ("隐私政策", CamTransferLegalDocument.privacy)
    ] {
      let legal = UIButton(type: .system)
      legal.setTitle(text, for: .normal)
      legal.accessibilityIdentifier = "paywall.legal.\(document.rawValue)"
      legal.addAction(UIAction { [weak self] _ in
        self?.presentLegalDocument(document)
      }, for: .touchUpInside)
      footer.addArrangedSubview(legal)
    }
    for case let button as UIButton in footer.arrangedSubviews {
      button.titleLabel?.font = .systemFont(ofSize: 10)
      button.tintColor = PaywallStyle.muted
      button.heightAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true
    }
    purchaseStack.addArrangedSubview(footer)
    rebuildPlans()
    loadProducts()
  }

  private func label(_ text: String, size: CGFloat, weight: UIFont.Weight = .regular, color: UIColor = PaywallStyle.muted) -> UILabel {
    let label = UILabel()
    label.text = text
    label.font = .systemFont(ofSize: size, weight: weight)
    label.textColor = color
    label.numberOfLines = 0
    return label
  }

  private func divider(at parent: UIView? = nil) -> UIView {
    let line = UIView()
    line.backgroundColor = PaywallStyle.border
    line.translatesAutoresizingMaskIntoConstraints = false
    line.heightAnchor.constraint(equalToConstant: 1 / UIScreen.main.scale).isActive = true
    if let parent {
      parent.addSubview(line)
      NSLayoutConstraint.activate([line.topAnchor.constraint(equalTo: parent.topAnchor), line.leadingAnchor.constraint(equalTo: parent.leadingAnchor), line.trailingAnchor.constraint(equalTo: parent.trailingAnchor)])
    }
    return line
  }

  private func rebuildPlans() {
    plans.arrangedSubviews.forEach { plans.removeArrangedSubview($0); $0.removeFromSuperview() }
    cards.removeAll()
    let options = access.purchaseOptions(for: connection)
    titleLabel.text = access.isProUnlocked ? "全部传图能力，已解锁。" : "原图到手机，\n自由传。"
    if let selectedOption, options.contains(selectedOption) {} else { selectedOption = options.first }
    let visible: [CamTransferProPurchaseOption] = [.wired, .wireless, options.first == .upgradeFromWired ? .upgradeFromWired : options.first == .upgradeFromWireless ? .upgradeFromWireless : .complete]
    for option in visible {
      let owned = option == .wired ? access.isPurchased(.wired) : option == .wireless ? access.isPurchased(.wireless) : access.isProUnlocked
      let isUpgrade = option == .upgradeFromWired || option == .upgradeFromWireless
      let card = CamTransferPlanCard(tag: option == .complete ? "组合更划算" : isUpgrade ? "补差价" : "", title: isUpgrade ? "完整版" : option.title,
        price: owned ? "已解锁" : products[option.productID]?.displayPrice ?? option.fallbackPriceText,
        detail: owned ? "已购买" : isUpgrade ? "补差价升级" : "一次买断")
      card.accessibilityIdentifier = option.productID
      card.addTarget(self, action: #selector(planTapped(_:)), for: .touchUpInside)
      cards[option] = card
      plans.addArrangedSubview(card)
    }
    updateSelection()
  }

  private func updateSelection() {
    for (option, card) in cards { card.setSelected(option == selectedOption, emphasized: option == .complete) }
    let title: String
    if let option = selectedOption {
      if let price = products[option.productID]?.displayPrice {
        title = "\(price) · \(option.title.hasPrefix("升级") ? option.title : "解锁" + option.title)"
      } else { title = isBusy ? "正在获取 App Store 商品…" : "暂不可购买 · 请重试" }
    } else { title = "完整版已解锁" }
    updateBenefitsAndTrial()
    var buttonTitle = AttributedString(title)
    buttonTitle.font = .systemFont(ofSize: 14, weight: .semibold)
    primaryButton.configuration?.attributedTitle = buttonTitle
    primaryButton.isEnabled = !isBusy && selectedOption.flatMap { products[$0.productID] } != nil
    primaryButton.alpha = primaryButton.isEnabled ? 1 : 0.55
    restoreButton.isEnabled = !isBusy
    retryButton.isHidden = selectedOption.flatMap { products[$0.productID] } != nil || access.isProUnlocked
    retryButton.isEnabled = !isBusy
    for (option, card) in cards { card.isEnabled = !isBusy && access.canPurchase(option) }
  }

  private func updateBenefitsAndTrial() {
    let option = selectedOption ?? .complete
    let isWired = option == .wired
    let isWireless = option == .wireless
    benefitsTitle.text = (isWired ? "有线版" : isWireless ? "无线版" : "完整版") + "包含"
    let rows = isWired ? ["USB 连接相机，保存原图", "多张照片，批量下载与导出", "支持相机照片删除，操作前需确认"]
      : isWireless ? ["无线连接相机，保存原图", "多张照片，批量下载与导出", "一次买断，无自动续费"]
      : ["有线与无线传图，全部解锁", "原图保存、批量下载与导出", "有线模式支持相机照片删除"]
    benefits.arrangedSubviews.forEach { benefits.removeArrangedSubview($0); $0.removeFromSuperview() }
    for text in rows {
      let row = UIStackView()
      row.alignment = .top
      row.spacing = 10
      let check = UIImageView(image: UIImage(systemName: "checkmark"))
      check.tintColor = UIColor(red: 0.54, green: 0.58, blue: 0.48, alpha: 1)
      NSLayoutConstraint.activate([check.widthAnchor.constraint(equalToConstant: 15), check.heightAnchor.constraint(equalToConstant: 15)])
      row.addArrangedSubview(check)
      row.addArrangedSubview(label(text, size: 12, color: UIColor(red: 0.40, green: 0.43, blue: 0.36, alpha: 1)))
      benefits.addArrangedSubview(row)
    }
    savingLabel.text = access.isProUnlocked ? "有线与无线功能均已解锁。" : option == .upgradeFromWired ? "已有有线版，补差价即可解锁无线。" : option == .upgradeFromWireless ? "已有无线版，补差价即可解锁有线。" : "完整版同时解锁两种传图方式。"
    if let wired = products[CamTransferProPurchaseOption.wired.productID], let wireless = products[CamTransferProPurchaseOption.wireless.productID], let complete = products[CamTransferProPurchaseOption.complete.productID], wired.priceFormatStyle.currencyCode == wireless.priceFormatStyle.currencyCode, wired.priceFormatStyle.currencyCode == complete.priceFormatStyle.currencyCode {
      let saving = wired.price + wireless.price - complete.price
      if saving > 0 {
        let format = Decimal.FormatStyle.Currency(code: complete.priceFormatStyle.currencyCode).locale(complete.priceFormatStyle.locale)
        let text = saving.formatted(format)
        if option == .complete { savingLabel.text = "比有线、无线单独购买省 " + text }
        cards[.complete]?.setTag("组合省 " + text)
      }
    }
    func trial(_ mode: CamTransferProConnection) -> String {
      if access.isPurchased(mode) { return "\(mode.title)版已解锁" }
      if !access.hasTrialStarted(for: mode) { return "\(mode.title)：进入相册开始 30 天试用" }
      let days = access.trialDaysRemaining(for: mode)
      return days > 0 ? "\(mode.title)试用剩余 \(days) 天" : "\(mode.title)试用结束，仍可浏览照片"
    }
    trialLabel.text = isWired || option == .upgradeFromWireless ? trial(.wired)
      : isWireless || option == .upgradeFromWired ? trial(.wireless)
      : trial(.wired) + "\n" + trial(.wireless)
  }

  private func loadProducts() {
    isBusy = true
    statusLabel.text = "正在获取 App Store 价格…"
    updateSelection()
    Task { [weak self] in
      guard let self else { return }
      _ = await store.refreshPurchasedEntitlements()
      do {
        let loaded = try await store.loadProducts()
        await MainActor.run {
          self.products = Dictionary(uniqueKeysWithValues: loaded.filter { $0.type == .nonConsumable }.map { ($0.id, $0) })
          self.isBusy = false
          self.rebuildPlans()
          self.statusLabel.text = self.selectedOption.flatMap { self.products[$0.productID] } == nil && !self.access.isProUnlocked
            ? "暂时无法连接购买服务。上方为参考价格，以 App Store 实际价格为准；你仍可试用或浏览照片。" : "购买由 App Store 处理，可随时恢复购买。"
        }
      } catch {
        await MainActor.run { self.isBusy = false; self.rebuildPlans(); self.statusLabel.text = error.localizedDescription }
      }
    }
  }

  @objc private func planTapped(_ sender: CamTransferPlanCard) {
    selectedOption = cards.first { $0.value === sender }?.key
    updateSelection()
  }
  @objc private func retryTapped() { loadProducts() }
  @objc private func closeTapped() { dismiss(animated: true) }

  @objc private func purchaseTapped() {
    guard !isBusy, let option = selectedOption, products[option.productID] != nil else { return }
    isBusy = true
    statusLabel.text = "正在连接 App Store…"
    updateSelection()
    Task { [weak self] in
      guard let self else { return }
      do {
        let purchased = try await store.purchase(option)
        await MainActor.run {
          self.isBusy = false
          self.rebuildPlans()
          self.statusLabel.text = purchased ? "已解锁购买的功能。" : "已取消购买。"
          if purchased { self.dismiss(animated: true) }
        }
      } catch {
        await MainActor.run { self.isBusy = false; self.rebuildPlans(); self.statusLabel.text = error.localizedDescription }
      }
    }
  }

  @objc private func restoreTapped() {
    guard !isBusy else { return }
    isBusy = true
    statusLabel.text = "正在恢复购买…"
    updateSelection()
    Task { [weak self] in
      guard let self else { return }
      do {
        let restored = try await store.restorePurchases()
        await MainActor.run {
          self.isBusy = false; self.rebuildPlans()
          self.statusLabel.text = restored ? "已恢复购买，请查看上方权益。" : "未找到可恢复的购买。"
        }
      } catch {
        await MainActor.run { self.isBusy = false; self.updateSelection(); self.statusLabel.text = error.localizedDescription }
      }
    }
  }

  private func presentLegalDocument(_ document: CamTransferLegalDocument) {
    navigationController?.pushViewController(
      CamTransferLegalDocumentViewController(document: document),
      animated: true
    )
  }
}

private enum CamTransferLegalDocument: String {
  case privacy
  case terms

  var title: String {
    switch self {
    case .privacy: return "隐私政策"
    case .terms: return "使用条款"
    }
  }

  var updatedAt: String {
    "2026 年 10 月 27 日"
  }

  var url: URL {
    switch self {
    case .privacy: return URL(string: "https://popo-wowo.github.io/camTransfer/privacy.html")!
    case .terms: return URL(string: "https://popo-wowo.github.io/camTransfer/terms.html")!
    }
  }

  var offlineText: String {
    switch self {
    case .privacy:
      return """
      CamTransfer 由个人开发者黄颀洪提供。本政策说明本 App 如何处理信息，以及你如何管理权限和行使权利。

      一、信息处理

      1. 相机连接与配对信息：为发现、识别、配对和重新连接相机，App 在本机处理相机名称、型号、序列号、蓝牙设备标识、配对状态、连接时间，以及相机 Wi-Fi 的 SSID、连接凭据和局域网地址。需要记住的信息保存在 App 本地存储中，不用于连接开发者服务器或广告追踪。

      2. 照片、视频及文件信息：当你浏览、预览、下载、导出或删除文件时，App 处理相机或已授权系统相册中的媒体、缩略图、文件名、格式、大小、拍摄日期和方向。原始文件可能自带拍摄地点等 EXIF 信息。缩略图、缓存、下载队列、下载历史、选片标记和操作偏好在本机保存。保存到系统相册的文件由 iOS 照片服务管理。

      3. 试用与购买信息：App 在本机保存有线和无线功能的试用开始日期及已验证的购买权益。购买、恢复购买和退款通过 Apple StoreKit 处理。App 接收商品标识、交易验证结果和有效权益，以判断可用功能。开发者不会通过 App 获取你的银行卡号、支付密码或 Apple 账户密码。

      4. 本地诊断日志：为排查连接和下载故障，App 在本机记录操作时间、连接状态、错误、相机标识、网络连接和相关文件信息。日志按容量轮换。主动导出时还会包含 App 版本、设备类型和系统版本。App 不会自动发送日志。导出会对部分密码字段遮盖，但不代表所有可识别信息均已移除；发送前请检查内容。

      5. 客服沟通：你主动联系开发者时，我们会收到邮箱地址、邮件内容及你选择附带的图片或日志，仅用于处理咨询、故障和隐私请求。

      二、系统权限

      蓝牙用于发现、配对和连接相机；本地网络用于连接相机 Wi-Fi、传输文件及你主动开启的局域网选片；添加照片用于保存下载或导出的媒体；读取照片用于显示系统相册和确认已下载内容。你可以随时在 iOS“设置”中更改授权，拒绝授权会影响相关功能。App 当前不申请通讯录、麦克风或手机实时定位权限。

      三、共享、局域网选片及第三方

      App 不出售个人信息，不使用照片进行广告定向，也未集成广告追踪或第三方用户行为统计服务。你主动开启现场选片后，App 会在本机启动局域网网页服务，向可访问该服务的设备提供当前相册列表、缩略预览和选片标记。该服务使用局域网 HTTP，请只在可信网络使用，并注意他人可能保存或截图。

      App Store、内购、系统照片和系统备份由 Apple 提供。若你开启 iCloud 照片或设备备份，相关数据可能由系统按你的设置同步。客服邮件由邮件服务商传递和保存，腾讯相关规则见腾讯隐私保护平台。

      四、保存、删除与权利

      配对记录、试用记录、购买权益缓存、媒体缓存、任务和日志主要保存在设备中。配对信息和偏好在功能需要期间保留；缓存可能被系统清理；日志随容量轮换；购买记录由 Apple 按其规则保留。开发者没有自动接收 App 照片或连接日志的自营云端账户系统。

      删除已配对相机可移除对应的 App 记录；系统蓝牙及 Wi-Fi 记录需在 iOS 设置中管理。在“设置 → 通用 → iPhone 储存空间 → CamTransfer → 删除 App”可删除本机 App 数据；“卸载 App”会保留文稿与数据。已保存到系统相册或导出到其他位置的文件不会因删除 App 自动删除。

      App 无需注册开发者账户。对于你主动发送给开发者的邮件，可通过 350372909@qq.com 申请查询、复制、更正、删除或解释处理规则。开发者会依法处理，并只在必要范围内核实身份。

      五、安全、儿童、网站和更新

      App 采用本地处理、系统权限控制和日志容量限制减少信息流转，但任何存储和通信都不能保证绝对安全。CamTransfer 并非专为不满十四周岁的儿童设计，未成年人应在监护人指导下使用。

      支持网站使用 GitHub Pages 托管，不包含开发者添加的统计、广告、外部字体、注册表单或追踪 Cookie；GitHub 可能为安全及提供服务记录访问者 IP 等必要信息。网站不包含 App 内照片或连接日志。

      功能或信息处理方式变化时，开发者会更新政策并注明日期；对权利有重大影响的变更会通过 App 内说明等适当方式提醒。

      六、联系我们

      个人开发者／个人信息处理者：黄颀洪
      隐私与客服邮箱：350372909@qq.com
      """
    case .terms:
      return """
      CamTransfer 由个人开发者黄颀洪提供，用于相机连接、媒体浏览、传输和保存。购买还适用 Apple 的交易条款及 Apple 标准最终用户许可协议。本条款不限制你依法享有的消费者权利。

      一、功能与设备兼容

      有线和无线能力取决于相机型号、固件、线缆、转接器、iOS 版本及系统权限。请在购买前使用试用确认自己的设备可用。未明确列为兼容的设备或文件格式不视为已承诺支持；App 中可用功能以当前版本实际提供为准。

      二、试用和购买

      有线和无线功能各有 30 天本地试用，从首次启用对应连接方式时开始记录。试用结束后，未购买的连接方式仍可连接和浏览，但下载、导出、从原文件生成新的高清预览及相关相机删除操作会受限制。

      有线版、无线版、完整版及升级商品均为 Apple 非消耗型一次性购买，不自动续费。试用不会自动转为付费。价格、币种及可购买项目以 App Store 购买确认页面为准。

      有线版解锁有线权益，无线版解锁无线权益，完整版解锁两者。升级至完整版需要对应基础商品与升级商品同时有效；基础商品退款或撤销可能影响组合权益。已购权益可通过购买时的 Apple 账户恢复，适用 Apple 的账户与商店规则。退款由 Apple 按其政策处理。

      三、照片与删除操作

      请仅处理你拥有或获准处理的文件，并在重要操作前保留备份。相机原文件的删除可能无法撤销，请在确认文件及备份后操作。下载中断、存储不足、连接断开或系统后台限制可能影响任务完成；请以任务结果及目标相册中的实际文件为准。

      四、局域网选片与主动分享

      你主动开启局域网选片或系统分享后，应确认分享对象、可见内容和网络环境，并取得照片相关人员所需的授权。现场选片使用局域网 HTTP，请只在可信网络运行，结束后关闭会话。他人已保存的内容无法通过关闭会话撤回。

      五、隐私、变更与联系

      信息处理方式详见 App 内的隐私政策。功能或条款变化会通过更新说明、App 内提示或支持页面等适当方式告知，涉及已购权益时依法处理。开发者不以本条款排除依法应承担的责任。

      个人开发者：黄颀洪
      客服与隐私邮箱：350372909@qq.com
      支持页面：https://popo-wowo.github.io/camTransfer/support.html
      """
    }
  }
}

private final class CamTransferLegalDocumentViewController: UIViewController {
  private let document: CamTransferLegalDocument
  private let textView = UITextView()
  private let openButton = UIButton(type: .system)
  private let copyButton = UIButton(type: .system)

  init(document: CamTransferLegalDocument) {
    self.document = document
    super.init(nibName: nil, bundle: nil)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  override func viewDidLoad() {
    super.viewDidLoad()
    overrideUserInterfaceStyle = .light
    title = document.title
    view.backgroundColor = PaywallStyle.background

    let meta = UILabel()
    meta.text = "更新及生效日期：\(document.updatedAt)"
    meta.font = .systemFont(ofSize: 12)
    meta.textColor = PaywallStyle.muted
    meta.translatesAutoresizingMaskIntoConstraints = false

    textView.text = document.offlineText.trimmingCharacters(in: .whitespacesAndNewlines)
    textView.font = .systemFont(ofSize: 15)
    textView.textColor = PaywallStyle.ink
    textView.backgroundColor = PaywallStyle.background
    textView.adjustsFontForContentSizeCategory = true
    textView.alwaysBounceVertical = true
    textView.textContainerInset = UIEdgeInsets(top: 10, left: 4, bottom: 24, right: 4)
    textView.isEditable = false
    textView.translatesAutoresizingMaskIntoConstraints = false

    openButton.setTitle("查看最新在线版本", for: .normal)
    openButton.titleLabel?.font = .systemFont(ofSize: 13, weight: .semibold)
    openButton.addAction(UIAction { [weak self] _ in
      guard let self else { return }
      UIApplication.shared.open(self.document.url)
    }, for: .touchUpInside)
    openButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true

    copyButton.setTitle("复制正式网址", for: .normal)
    copyButton.titleLabel?.font = .systemFont(ofSize: 13)
    copyButton.addAction(UIAction { [weak self] _ in
      guard let self else { return }
      UIPasteboard.general.string = self.document.url.absoluteString
      self.showCopyConfirmation()
    }, for: .touchUpInside)
    copyButton.heightAnchor.constraint(greaterThanOrEqualToConstant: 44).isActive = true

    let actions = UIStackView(arrangedSubviews: [openButton, copyButton])
    actions.axis = .horizontal
    actions.distribution = .fillEqually
    actions.translatesAutoresizingMaskIntoConstraints = false

    view.addSubview(meta)
    view.addSubview(textView)
    view.addSubview(actions)
    NSLayoutConstraint.activate([
      meta.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 14),
      meta.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 20),
      meta.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -20),
      textView.topAnchor.constraint(equalTo: meta.bottomAnchor, constant: 10),
      textView.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
      textView.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
      textView.bottomAnchor.constraint(equalTo: actions.topAnchor, constant: -8),
      actions.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 20),
      actions.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -20),
      actions.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -6)
    ])
  }

  private func showCopyConfirmation() {
    let generator = UINotificationFeedbackGenerator()
    generator.notificationOccurred(.success)
    copyButton.setTitle("已复制", for: .normal)
    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { [weak self] in
      self?.copyButton.setTitle("复制正式网址", for: .normal)
    }
  }
}

private enum PaywallStyle {
  static let background = UIColor(red: 0.99, green: 0.99, blue: 0.98, alpha: 1)
  static let footer = UIColor(red: 0.97, green: 0.97, blue: 0.95, alpha: 1)
  static let ink = UIColor(red: 0.16, green: 0.17, blue: 0.15, alpha: 1)
  static let muted = UIColor(red: 0.48, green: 0.51, blue: 0.44, alpha: 1)
  static let border = UIColor(red: 0.90, green: 0.90, blue: 0.87, alpha: 1)
  static let orange = UIColor(red: 0.77, green: 0.36, blue: 0.16, alpha: 1)
  static let selected = UIColor(red: 1, green: 0.95, blue: 0.90, alpha: 1)
}

private final class CamTransferPlanCard: UIControl {
  let priceLabel = UILabel()
  private let tagLabel = PaddingLabel(horizontal: 5, vertical: 3)
  private let selectionImage = UIImageView(image: UIImage(systemName: "checkmark.circle.fill"))

  init(tag: String, title: String, price: String, detail: String) {
    super.init(frame: .zero)
    translatesAutoresizingMaskIntoConstraints = false
    layer.cornerRadius = 12
    layer.borderWidth = 1
    isAccessibilityElement = true
    accessibilityLabel = "\(title)，\(price)，\(detail)"
    let titleLabel = UILabel()
    titleLabel.text = title
    titleLabel.font = .systemFont(ofSize: 12, weight: .medium)
    titleLabel.textColor = PaywallStyle.ink
    priceLabel.text = price
    priceLabel.font = .systemFont(ofSize: 27, weight: .semibold)
    priceLabel.textColor = PaywallStyle.ink
    priceLabel.adjustsFontSizeToFitWidth = true
    priceLabel.minimumScaleFactor = 0.5
    let detailLabel = UILabel()
    detailLabel.text = detail
    detailLabel.font = .systemFont(ofSize: 10)
    detailLabel.textColor = PaywallStyle.muted
    for label in [titleLabel, priceLabel, detailLabel] { label.textAlignment = .center }
    let stack = UIStackView(arrangedSubviews: [titleLabel, priceLabel, detailLabel])
    stack.axis = .vertical
    stack.spacing = 10
    stack.translatesAutoresizingMaskIntoConstraints = false
    stack.isUserInteractionEnabled = false
    addSubview(stack)
    tagLabel.font = .systemFont(ofSize: 8, weight: .semibold)
    tagLabel.textColor = .white
    tagLabel.backgroundColor = UIColor(red: 0.22, green: 0.26, blue: 0.20, alpha: 1)
    tagLabel.layer.cornerRadius = 4
    tagLabel.clipsToBounds = true
    tagLabel.textAlignment = .center
    tagLabel.translatesAutoresizingMaskIntoConstraints = false
    addSubview(tagLabel)
    selectionImage.translatesAutoresizingMaskIntoConstraints = false
    selectionImage.tintColor = PaywallStyle.orange
    addSubview(selectionImage)
    NSLayoutConstraint.activate([
      heightAnchor.constraint(greaterThanOrEqualToConstant: 112),
      stack.topAnchor.constraint(equalTo: topAnchor, constant: 21),
      stack.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 6),
      stack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -6),
      stack.bottomAnchor.constraint(lessThanOrEqualTo: bottomAnchor, constant: -14),
      tagLabel.centerXAnchor.constraint(equalTo: centerXAnchor),
      tagLabel.topAnchor.constraint(equalTo: topAnchor, constant: -9),
      tagLabel.widthAnchor.constraint(lessThanOrEqualTo: widthAnchor, constant: -4),
      selectionImage.topAnchor.constraint(equalTo: topAnchor, constant: 5),
      selectionImage.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -5),
      selectionImage.widthAnchor.constraint(equalToConstant: 14),
      selectionImage.heightAnchor.constraint(equalToConstant: 14)
    ])
    setTag(tag)
    setSelected(false, emphasized: false)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

  func setTag(_ text: String) {
    tagLabel.text = text
    tagLabel.isHidden = text.isEmpty
  }

  func setSelected(_ isSelected: Bool, emphasized: Bool) {
    self.isSelected = isSelected
    accessibilityTraits = isSelected ? [.button, .selected] : .button
    backgroundColor = isSelected ? PaywallStyle.selected : PaywallStyle.footer
    layer.borderWidth = isSelected ? 1.5 : 1
    layer.borderColor = (isSelected ? PaywallStyle.orange : PaywallStyle.border).cgColor
    selectionImage.isHidden = !isSelected
    priceLabel.textColor = isSelected ? PaywallStyle.orange : PaywallStyle.ink
    layer.shadowColor = PaywallStyle.orange.cgColor
    layer.shadowOpacity = isSelected ? 0.06 : 0
    layer.shadowRadius = 5
    layer.shadowOffset = CGSize(width: 0, height: 3)
  }
}

private final class PaddingLabel: UILabel {
  private let horizontal: CGFloat
  private let vertical: CGFloat

  init(horizontal: CGFloat, vertical: CGFloat) {
    self.horizontal = horizontal
    self.vertical = vertical
    super.init(frame: .zero)
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) {
    fatalError("init(coder:) has not been implemented")
  }

  override var intrinsicContentSize: CGSize {
    let size = super.intrinsicContentSize
    return CGSize(width: size.width + horizontal * 2, height: size.height + vertical * 2)
  }

  override func drawText(in rect: CGRect) {
    super.drawText(in: rect.insetBy(dx: horizontal, dy: vertical))
  }
}
