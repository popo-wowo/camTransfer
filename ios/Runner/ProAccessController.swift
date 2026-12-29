import StoreKit
import UIKit

enum CamTransferProPurchaseOption: String, CaseIterable {
  case wired, wireless, complete, upgradeFromWired, upgradeFromWireless

  var productID: String { "com.camtransfer.app.pro." + rawValue }
  var fallbackPriceText: String {
    switch self {
    case .wired: return "¥29"
    case .wireless: return "¥69"
    case .complete: return "¥88"
    case .upgradeFromWired: return "¥59"
    case .upgradeFromWireless: return "¥19"
    }
  }
  var title: String {
    switch self {
    case .wired: return "有线版"
    case .wireless: return "无线版"
    case .complete: return "完整版"
    case .upgradeFromWired, .upgradeFromWireless: return "升级完整版"
    }
  }
}

enum CamTransferProRestrictionReason {
  case trialEnded(CamTransferProConnection)
  var title: String { "30 天试用已结束" }
  var message: String {
    "仍可连接相机并浏览照片。购买对应版本后，即可继续下载、导出和删除相机照片。"
  }
}

enum CamTransferProConnection: String, CaseIterable {
  case wired
  case wireless

  var title: String { self == .wired ? "有线" : "无线" }

  var trialStartDateKey: String {
    switch self {
    case .wired:
      return "camtransfer.pro.wiredTrialStartDate.v1"
    case .wireless:
      return "camtransfer.pro.wirelessTrialStartDate.v1"
    }
  }
}

final class CamTransferProAccessController {
  static let shared = CamTransferProAccessController()

  private let proUnlockedKey = "camtransfer.pro.unlocked.v1"
  private let purchasedProductsKey = "camtransfer.pro.purchasedProducts.v2"
  private let calendar = Calendar(identifier: .gregorian)
  let freeTrialLengthDays = 30
  private(set) var purchasedProductIDs: Set<String> {
    get { Set(UserDefaults.standard.stringArray(forKey: purchasedProductsKey) ?? []) }
    set { UserDefaults.standard.set(Array(newValue), forKey: purchasedProductsKey) }
  }

  var isProUnlocked: Bool {
    get { isPurchased(.wired) && isPurchased(.wireless) }
    set {
      replacePurchasedProducts(newValue ? [CamTransferProPurchaseOption.complete.productID] : [])
    }
  }

  private init() {}

  func replacePurchasedProducts(_ ids: Set<String>) {
    purchasedProductIDs = ids
    UserDefaults.standard.removeObject(forKey: proUnlockedKey)
  }

  func isPurchased(_ connection: CamTransferProConnection) -> Bool {
    let ids = purchasedProductIDs
    if ids.contains("com.camtransfer.app.pro.lifetime") || ids.contains("com.camtransfer.app.pro.monthly") || ids.contains(CamTransferProPurchaseOption.complete.productID) {
      return true
    }
    let wired = ids.contains(CamTransferProPurchaseOption.wired.productID)
    let wireless = ids.contains(CamTransferProPurchaseOption.wireless.productID)
    if wired && ids.contains(CamTransferProPurchaseOption.upgradeFromWired.productID) { return true }
    if wireless && ids.contains(CamTransferProPurchaseOption.upgradeFromWireless.productID) { return true }
    return connection == .wired ? wired : wireless
  }

  func canModify(_ connection: CamTransferProConnection, now: Date = Date()) -> Bool {
    isPurchased(connection) || isTrialActive(for: connection, now: now)
  }

  func restriction(for items: [CameraVendorGalleryItem], now: Date = Date()) -> CamTransferProRestrictionReason? {
    !items.isEmpty && !canModify(.wireless, now: now) ? .trialEnded(.wireless) : nil
  }

  func purchaseOptions(for connection: CamTransferProConnection) -> [CamTransferProPurchaseOption] {
    if isProUnlocked { return [] }
    if isPurchased(.wired) { return [.upgradeFromWired] }
    if isPurchased(.wireless) { return [.upgradeFromWireless] }
    return connection == .wired ? [.wired, .complete, .wireless] : [.wireless, .complete, .wired]
  }

  func canPurchase(_ option: CamTransferProPurchaseOption) -> Bool {
    purchaseOptions(for: .wired).contains(option)
  }

  func hasTrialStarted(for connection: CamTransferProConnection) -> Bool {
    trialStartDate(for: connection) != nil
  }

  func startTrialIfNeeded(for connection: CamTransferProConnection, now: Date = Date()) {
    guard !hasTrialStarted(for: connection) else { return }
    UserDefaults.standard.set(now, forKey: connection.trialStartDateKey)
  }

  func isTrialActive(for connection: CamTransferProConnection = .wireless, now: Date = Date()) -> Bool {
    guard let startDate = trialStartDate(for: connection) else { return false }
    guard let endDate = calendar.date(byAdding: .day, value: freeTrialLengthDays, to: startDate) else {
      return false
    }
    return now < endDate
  }

  func trialDaysRemaining(for connection: CamTransferProConnection = .wireless, now: Date = Date()) -> Int {
    guard let startDate = trialStartDate(for: connection) else { return 0 }
    guard let endDate = calendar.date(byAdding: .day, value: freeTrialLengthDays, to: startDate) else {
      return 0
    }
    let remaining = Int(ceil(endDate.timeIntervalSince(now) / 86_400))
    return max(0, min(freeTrialLengthDays, remaining))
  }

  #if DEBUG
  func resetForTesting() {
    UserDefaults.standard.removeObject(forKey: proUnlockedKey)
    UserDefaults.standard.removeObject(forKey: purchasedProductsKey)
    for connection in CamTransferProConnection.allCases {
      UserDefaults.standard.removeObject(forKey: connection.trialStartDateKey)
    }
  }

  func setTrialStartDateForTesting(_ date: Date, for connection: CamTransferProConnection = .wireless) {
    UserDefaults.standard.set(date, forKey: connection.trialStartDateKey)
  }
  #endif

  private func trialStartDate(for connection: CamTransferProConnection) -> Date? {
    UserDefaults.standard.object(forKey: connection.trialStartDateKey) as? Date
  }

}

enum CamTransferProStoreError: LocalizedError {
  case trialEnded
  case ineligiblePurchase
  case productUnavailable
  case pendingApproval
  case unverifiedTransaction

  var errorDescription: String? {
    switch self {
    case .trialEnded:
      return "试用已结束，请购买对应版本后继续下载或删除相机照片。"
    case .ineligiblePurchase:
      return "购买状态已变化，请恢复购买后重新选择套餐。"
    case .productUnavailable:
      return "暂时无法连接 App Store 商品。请确认内购商品已在 App Store Connect 配置，或稍后再试。"
    case .pendingApproval:
      return "购买正在等待确认。完成确认后，Pro 会自动解锁。"
    case .unverifiedTransaction:
      return "App Store 没有返回可验证的购买凭证。请稍后重试或使用恢复购买。"
    }
  }
}

enum CamTransferProStoreDiagnostics {
  static func errorCodes(_ error: Error) -> String {
    var current: NSError? = error as NSError
    var codes: [String] = []
    var visited = Set<ObjectIdentifier>()
    while let error = current, codes.count < 8, visited.insert(ObjectIdentifier(error)).inserted {
      codes.append("\(error.domain):\(error.code)")
      current = error.userInfo[NSUnderlyingErrorKey] as? NSError
    }
    return codes.joined(separator: " > ")
  }

  static func log(_ event: String) {
    CameraVendorFileLogger.log("[STOREKIT] \(event)")
  }
}

@MainActor
final class CamTransferProStore {
  static let shared = CamTransferProStore(access: .shared)

  private let access: CamTransferProAccessController
  private var refreshRevision: UInt64 = 0
  private var transactionUpdatesTask: Task<Void, Never>?
  private(set) var productsByID: [String: Product] = [:]

  init(access: CamTransferProAccessController) {
    self.access = access
    transactionUpdatesTask = Task { [weak self] in
      await self?.listenForTransactionUpdates()
    }
  }

  deinit {
    transactionUpdatesTask?.cancel()
  }

  var productIDs: [String] {
    CamTransferProPurchaseOption.allCases.map(\.productID) + ["com.camtransfer.app.pro.lifetime", "com.camtransfer.app.pro.monthly"]
  }

  func loadProducts() async throws -> [Product] {
    do {
      let products = try await Product.products(for: productIDs)
      productsByID = Dictionary(uniqueKeysWithValues: products.map { ($0.id, $0) })
      let country = await Storefront.current?.countryCode ?? "unknown"
      let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "unknown"
      let receipt = Bundle.main.appStoreReceiptURL?.lastPathComponent ?? "none"
      let currencies = Set(products.map { $0.priceFormatStyle.currencyCode }).sorted().joined(separator: ",")
      CamTransferProStoreDiagnostics.log("products.loaded build=\(build) receipt=\(receipt) storefront=\(country) currencies=\(currencies) count=\(products.count)")
      return productIDs.compactMap { productsByID[$0] }
    } catch {
      CamTransferProStoreDiagnostics.log("products.failed errors=\(CamTransferProStoreDiagnostics.errorCodes(error))")
      throw error
    }
  }

  func product(for option: CamTransferProPurchaseOption) async throws -> Product {
    if let product = productsByID[option.productID] {
      return product
    }
    _ = try await loadProducts()
    guard let product = productsByID[option.productID] else {
      throw CamTransferProStoreError.productUnavailable
    }
    return product
  }

  @discardableResult
  func purchase(_ option: CamTransferProPurchaseOption) async throws -> Bool {
    _ = await refreshPurchasedEntitlements()
    guard access.canPurchase(option) else { throw CamTransferProStoreError.ineligiblePurchase }
    let product = try await product(for: option)
    guard product.type == .nonConsumable else { throw CamTransferProStoreError.productUnavailable }
    CamTransferProStoreDiagnostics.log("purchase.begin product=\(product.id) currency=\(product.priceFormatStyle.currencyCode)")
    let result: Product.PurchaseResult
    do {
      result = try await product.purchase()
    } catch {
      CamTransferProStoreDiagnostics.log("purchase.failed errors=\(CamTransferProStoreDiagnostics.errorCodes(error))")
      throw error
    }
    switch result {
    case .success(let verificationResult):
      let transaction = try verifiedTransaction(from: verificationResult)
      if #available(iOS 16.0, *) {
        CamTransferProStoreDiagnostics.log("purchase.verified product=\(transaction.productID) environment=\(transaction.environment.rawValue)")
      }
      _ = await refreshPurchasedEntitlements()
      await transaction.finish()
      return true
    case .userCancelled:
      CamTransferProStoreDiagnostics.log("purchase.cancelled")
      return false
    case .pending:
      CamTransferProStoreDiagnostics.log("purchase.pending")
      throw CamTransferProStoreError.pendingApproval
    @unknown default:
      return false
    }
  }

  @discardableResult
  func restorePurchases() async throws -> Bool {
    CamTransferProStoreDiagnostics.log("sync.begin")
    _ = await refreshPurchasedEntitlements()
    do {
      try await AppStore.sync()
      CamTransferProStoreDiagnostics.log("sync.succeeded")
    } catch {
      CamTransferProStoreDiagnostics.log("sync.failed errors=\(CamTransferProStoreDiagnostics.errorCodes(error))")
      throw error
    }
    let restored = await refreshPurchasedEntitlements()
    CamTransferProStoreDiagnostics.log("sync.finished restored=\(restored)")
    return restored
  }

  @discardableResult
  func refreshPurchasedEntitlements() async -> Bool {
    refreshRevision &+= 1
    let revision = refreshRevision
    var activeIDs = Set<String>()
    for await verificationResult in Transaction.currentEntitlements {
      guard let transaction = try? verifiedTransaction(from: verificationResult) else {
        continue
      }
      var environment = "unavailable"
      if #available(iOS 16.0, *) { environment = transaction.environment.rawValue }
      CamTransferProStoreDiagnostics.log(
        "entitlements.transaction revision=\(revision) product=\(transaction.productID) " +
        "id=\(transaction.id) originalID=\(transaction.originalID) environment=\(environment) " +
        "purchased=\(transaction.purchaseDate) revoked=\(String(describing: transaction.revocationDate))"
      )
      if isActiveProTransaction(transaction) {
        activeIDs.insert(transaction.productID)
      }
    }
    guard revision == refreshRevision else { return access.isPurchased(.wired) || access.isPurchased(.wireless) }
    CamTransferProStoreDiagnostics.log("entitlements.applied revision=\(revision) products=\(activeIDs.sorted())")
    access.replacePurchasedProducts(activeIDs)
    return !activeIDs.isEmpty
  }

  private func listenForTransactionUpdates() async {
    for await verificationResult in Transaction.updates {
      guard let transaction = try? verifiedTransaction(from: verificationResult) else {
        continue
      }
      _ = await refreshPurchasedEntitlements()
      await transaction.finish()
    }
  }

  private func verifiedTransaction(from result: VerificationResult<Transaction>) throws -> Transaction {
    switch result {
    case .verified(let transaction):
      return transaction
    case .unverified:
      throw CamTransferProStoreError.unverifiedTransaction
    }
  }

  private func isActiveProTransaction(_ transaction: Transaction, now: Date = Date()) -> Bool {
    guard productIDs.contains(transaction.productID) else { return false }
    guard transaction.revocationDate == nil else { return false }
    if let expirationDate = transaction.expirationDate {
      return expirationDate > now
    }
    return true
  }
}

extension UIViewController {
  func presentCamTransferPaywall(connection: CamTransferProConnection = .wireless, reason: CamTransferProRestrictionReason? = nil) {
    let controller = CamTransferPaywallViewController(connection: connection, reason: reason)
    controller.modalPresentationStyle = .pageSheet
    if let sheet = controller.sheetPresentationController {
      sheet.detents = [.large()]
      sheet.prefersGrabberVisible = true
      sheet.preferredCornerRadius = 28
    }
    present(controller, animated: true)
  }
}
