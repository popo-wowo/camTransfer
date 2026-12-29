import Foundation
import NetworkExtension

/// Owns the camera Wi-Fi handoff policy and its manual-recovery state.
/// Gallery/PTP engines consume its typed handoff result and do not own Wi-Fi
/// association decisions.
final class FujifilmWifiHandoverCoordinator: CameraVendorGalleryWifiHandoverEngine {
  private var wifiConfigurations: [CameraVendorWifiNetworkConfiguration] = []
  private var verifiedConnectionSteps: [IOSCameraConnectionStep] = []
  private var prefersManualWifiRecovery = false
  private var manualWifiPromptBaselineIP: String?
  var diagnosticHandler: ((String) -> Void)?
  var generationValidator: ((UInt64) throws -> Void)?

  private func emit(_ message: String) {
    diagnosticHandler?(message)
  }

  private func validateGeneration(_ generation: UInt64) throws {
    try generationValidator?(generation)
  }

  var configurationCount: Int { wifiConfigurations.count }
  var configurationSSIDs: [String] { wifiConfigurations.map(\.ssid) }
  var isManualRecoveryPreferred: Bool { prefersManualWifiRecovery }

  func configure(connectionSummary: CameraVendorConnectionSummary) {
    wifiConfigurations = connectionSummary.wifiConfigurations
    verifiedConnectionSteps = connectionSummary.verifiedConnectionSteps
    prefersManualWifiRecovery = false
    manualWifiPromptBaselineIP = nil
  }

  func currentOfficialWifiCredential() -> IOSCameraWifiCredential? {
    guard let preferredWifi = wifiConfigurations.first else { return nil }
    return IOSCameraWifiCredential.official(
      ssid: preferredWifi.ssid, passphrase: preferredWifi.passphrase,
      bssid: preferredWifi.bssid, source: .bleHandshake
    )
  }

  func hasVerifiedConnectionStep(_ step: IOSCameraConnectionStep) -> Bool {
    CameraVendorIOSOfficialConnectionEvidencePolicy.hasVerifiedStep(step, in: verifiedConnectionSteps)
  }

  func completeSuccessfulGalleryRouteSearch() { prefersManualWifiRecovery = false }

  func joinCameraWifi(
    context: IOSCameraConnectionContext,
    communicationGeneration: UInt64,
    allowUnverifiedAssociationAfterRecoverableError: Bool
  ) async throws -> CameraVendorGalleryWifiHandoffResult {
    var lastWifiJoinError: Error?
    var didJoinWifiAutomatically = false
    var skippedAutoJoinBecauseManual = false

    let currentSSID = await CameraVendorCameraWifiConnector.fetchCurrentSSID()
    let currentWifiIP = CameraVendorNetworkUtils.wifiIPv4Address()
    // Keep the address observed before NEHotspotConfiguration.apply. The
    // association callback may precede DHCP and briefly expose this stale
    // address under the new SSID.
    let associationBaselineIP = currentWifiIP
    let ssidMatchesCamera = wifiConfigurations.contains { $0.ssid == currentSSID }
    // Do not open a disposable TCP connection before the formal PTP socket.
    // XApp creates the target-network socket once and lets native Open own the
    // protocol handshake. Formal PTP readiness is established by INIT ACK.
    let currentPtpReachable = false
    let hasConfirmedCameraNetwork = CameraVendorGalleryAssociationPreflight.hasConfirmedCameraNetwork(
      currentSSID: currentSSID,
      wifiConfigurations: wifiConfigurations,
      isCameraPtpReachable: currentPtpReachable
    )
    emit("Wi-Fi 预检查: ssid=\(currentSSID ?? "<nil>"), ip=\(currentWifiIP ?? "<nil>"), matchesCamera=\(ssidMatchesCamera)")
    emit(
      "[OBS] WIFI_PRECHECK currentSSID=\(currentSSID ?? "nil") " +
      "ip=\(currentWifiIP ?? "nil") matchesCamera=\(ssidMatchesCamera) " +
      "ptpReachable=\(currentPtpReachable) confirmedCameraNetwork=\(hasConfirmedCameraNetwork)"
    )

    if hasConfirmedCameraNetwork {
      emit("检测到 iPhone 已连接相机网络，跳过自动切换 Wi‑Fi，继续等待相机 IP 确认")
      prefersManualWifiRecovery = false
    } else if CameraVendorGalleryPreparationPolicy.shouldAttemptAutomaticWifiJoin(
      hasWifiConfigurations: !wifiConfigurations.isEmpty,
      prefersManualWifiRecovery: prefersManualWifiRecovery
    ) {
      for (configurationIndex, configuration) in wifiConfigurations.enumerated() {
        do {
          try await CameraVendorCameraWifiConnector.join(
            configuration: configuration,
            allowUnverifiedAssociationAfterRecoverableError:
              allowUnverifiedAssociationAfterRecoverableError,
            diagnosticHandler: diagnosticHandler
          )
          didJoinWifiAutomatically = true
          prefersManualWifiRecovery = false
          break
        } catch {
          guard !CameraVendorWifiJoinDiagnostics.isCancellation(error) else {
            // Cancellation is a lifecycle/user-action outcome, not evidence that
            // the camera Wi-Fi credentials or association failed. Preserve it so
            // the connection worker can stop quietly without switching to manual
            // Wi-Fi recovery.
            throw error
          }
          lastWifiJoinError = error
          emit("Wi-Fi 连接失败 \(configuration.ssid): \(error.localizedDescription)")
          if CameraVendorGalleryPreparationPolicy.shouldStopAutomaticWifiAttemptsAfterFailure(
            attemptedConfigurationIndex: configurationIndex
          ) {
            emit("首选相机 Wi‑Fi 自动连接失败，立即转入手动连接以避免相机传图状态超时")
            break
          }
        }
      }

      if !didJoinWifiAutomatically, let preferredConfiguration = wifiConfigurations.first {
        prefersManualWifiRecovery = true
        manualWifiPromptBaselineIP = currentWifiIP
        if let nsError = lastWifiJoinError as NSError?,
           nsError.domain == NEHotspotConfigurationErrorDomain,
           nsError.code == NEHotspotConfigurationError.internal.rawValue {
          emit("当前构建可能无法自动切换到相机 Wi-Fi，请先手动加入。")
        }
        for instruction in CameraVendorGalleryDiagnostics.manualWifiJoinInstructions(for: preferredConfiguration) {
          emit(instruction)
        }
      }
    } else if prefersManualWifiRecovery {
      skippedAutoJoinBecauseManual = true
      emit("检测到你可能已手动加入相机 Wi-Fi，本次跳过自动切换，直接尝试连接相机。")
    } else if !wifiConfigurations.isEmpty {
      prefersManualWifiRecovery = true
      manualWifiPromptBaselineIP = currentWifiIP
      emit("自动 Wi-Fi 连接已停用，避免干扰已手动连接的相机 Wi-Fi。")
      if let preferredConfiguration = wifiConfigurations.first {
        for instruction in CameraVendorGalleryDiagnostics.manualWifiJoinInstructions(for: preferredConfiguration) {
          emit(instruction)
        }
      }
    } else {
      emit("没有可用的相机 Wi-Fi 名称候选，停止进入 PTP")
    }

    let postJoinSnapshot = try await waitForManualCameraWifiIfNeeded(
      skippedAutoJoinBecauseManual: skippedAutoJoinBecauseManual,
      wifiConfigurations: wifiConfigurations,
      manualPromptBaselineIP: manualWifiPromptBaselineIP
    )
    try validateGeneration(communicationGeneration)
    let postJoinManualRecoveryEvidence = CameraVendorGalleryAssociationPreflight.hasManualRecoveryCameraNetworkEvidence(
      currentSSID: postJoinSnapshot.ssid,
      currentIP: postJoinSnapshot.ip,
      manualPromptBaselineIP: manualWifiPromptBaselineIP,
      wifiConfigurations: wifiConfigurations
    )
    let readySnapshot = try await waitForCameraIPv4AfterAssociationEvidenceIfNeeded(
      hasAssociationEvidence: didJoinWifiAutomatically
        || hasConfirmedCameraNetwork
        || postJoinManualRecoveryEvidence,
      initialSSID: postJoinSnapshot.ssid,
      initialIP: postJoinSnapshot.ip,
      baselineIP: associationBaselineIP
    )
    try validateGeneration(communicationGeneration)
    let postJoinSSID = readySnapshot.ssid
    let postJoinWifiIP = readySnapshot.ip
    let postJoinSSIDMatchesCamera = postJoinSSID.map { ssid in
      wifiConfigurations.contains { $0.ssid == ssid }
    } ?? false
    let hasUsableWifiIPv4Address = CameraVendorNetworkUtils.isUsableWifiIPv4Address(postJoinWifiIP)
    let manualPtpReachable = false
    let postJoinConfirmedCameraNetwork = CameraVendorGalleryAssociationPreflight.hasConfirmedCameraNetwork(
      currentSSID: postJoinSSID,
      wifiConfigurations: wifiConfigurations,
      isCameraPtpReachable: manualPtpReachable
    )
    let manualRecoveryNetworkEvidence = CameraVendorGalleryAssociationPreflight.hasManualRecoveryCameraNetworkEvidence(
      currentSSID: postJoinSSID,
      currentIP: postJoinWifiIP,
      manualPromptBaselineIP: manualWifiPromptBaselineIP,
      wifiConfigurations: wifiConfigurations
    )

    if CameraVendorGalleryPreparationPolicy.shouldPauseBeforeStartingPTP(
      didJoinWifiAutomatically: didJoinWifiAutomatically,
      prefersManualWifiRecovery: prefersManualWifiRecovery,
      skippedAutoJoinBecauseManual: skippedAutoJoinBecauseManual,
      currentSSIDMatchesCamera: postJoinSSIDMatchesCamera,
      isCameraPtpReachable: manualPtpReachable,
      hasCurrentWifiConfigurations: !wifiConfigurations.isEmpty,
      hasUsableWifiIPv4Address: hasUsableWifiIPv4Address
    ) {
      CameraVendorFileLogger.log("shouldPause=true, 抛出手动WiFi提示")
      throw NSError(
        domain: "FujifilmGalleryEngine",
        code: 2,
        userInfo: [
          NSLocalizedDescriptionKey: "请先手动加入相机 Wi-Fi，然后回到 CamTransfer 点“重新加载”。"
        ]
      )
    }

    let didCompleteWifiHandoff = CameraVendorWifiHandoffCompletionPolicy.didCompleteWifiHandoff(
      hasConfirmedCameraNetwork: hasConfirmedCameraNetwork,
      postJoinConfirmedCameraNetwork: postJoinConfirmedCameraNetwork,
      didJoinWifiAutomatically: didJoinWifiAutomatically,
      skippedAutoJoinBecauseManual: skippedAutoJoinBecauseManual,
      manualRecoveryNetworkEvidence: manualRecoveryNetworkEvidence,
      postJoinCameraPtpReachable: manualPtpReachable,
      hasUsableWifiIPv4Address: hasUsableWifiIPv4Address
    )
    emit(
      "[OBS] WIFI_HANDOFF_RESULT didJoinAutomatically=\(didJoinWifiAutomatically) " +
      "skippedManual=\(skippedAutoJoinBecauseManual) didComplete=\(didCompleteWifiHandoff) " +
      "currentSSID=\(postJoinSSID ?? "nil") ip=\(postJoinWifiIP ?? "nil") " +
      "formalPtpProbe=disabled formalPtpEvidence=deferred-to-init-ack " +
      "manualEvidence=\(manualRecoveryNetworkEvidence)"
    )
    guard CameraVendorPtpRouteStartPolicy.shouldStartPtpRoute(
      didCompleteWifiHandoff: didCompleteWifiHandoff
    ) else {
      let message = CameraVendorGalleryDiagnostics.galleryReadFailureBaseMessage(
        errorDescription: "Wi-Fi handoff 未完成，未启动 PTP 相册路线",
        didCompleteWifiHandoff: false
      )
      throw NSError(
        domain: "FujifilmGalleryEngine",
        code: 10,
        userInfo: [NSLocalizedDescriptionKey: message]
      )
    }
    let joinedSSID = postJoinSSID ?? wifiConfigurations.first?.ssid ?? context.wifiCredential?.ssid
    guard let joinedSSID,
          !joinedSSID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
      throw IOSCameraConnectionIssue(
        step: .joinCameraWifi,
        reason: "未获得可确认的相机 Wi-Fi SSID，已停止进入 PTP"
      )
    }
    return CameraVendorGalleryWifiHandoffResult(
      joinedSSID: joinedSSID,
      didCompleteWifiHandoff: didCompleteWifiHandoff
    )
  }

  private func waitForManualCameraWifiIfNeeded(
    skippedAutoJoinBecauseManual: Bool,
    wifiConfigurations: [CameraVendorWifiNetworkConfiguration],
    manualPromptBaselineIP: String?
  ) async throws -> (ssid: String?, ip: String?) {
    let initialSSID = await CameraVendorCameraWifiConnector.fetchCurrentSSID()
    let initialIP = CameraVendorNetworkUtils.wifiIPv4Address()
    guard skippedAutoJoinBecauseManual else {
      return (initialSSID, initialIP)
    }

    if CameraVendorGalleryAssociationPreflight.hasManualRecoveryCameraNetworkEvidence(
      currentSSID: initialSSID,
      currentIP: initialIP,
      manualPromptBaselineIP: manualPromptBaselineIP,
      wifiConfigurations: wifiConfigurations
    ) {
      return (initialSSID, initialIP)
    }

    emit(
      "[OBS] WIFI_MANUAL_WAIT_START ssid=\(initialSSID ?? "nil") " +
      "ip=\(initialIP ?? "nil") maxSeconds=\(Int(CameraVendorManualWifiReadinessPolicy.maxWaitSeconds))"
    )

    let deadline = Date().addingTimeInterval(CameraVendorManualWifiReadinessPolicy.maxWaitSeconds)
    var latestSSID = initialSSID
    var latestIP = initialIP
    while Date() < deadline {
      let sleepNanoseconds = UInt64(CameraVendorManualWifiReadinessPolicy.pollIntervalSeconds * 1_000_000_000)
      try await Task.sleep(nanoseconds: sleepNanoseconds)
      try Task.checkCancellation()
      latestSSID = await CameraVendorCameraWifiConnector.fetchCurrentSSID()
      latestIP = CameraVendorNetworkUtils.wifiIPv4Address()
      emit("[OBS] WIFI_MANUAL_WAIT_SAMPLE ssid=\(latestSSID ?? "nil") ip=\(latestIP ?? "nil")")
      if CameraVendorGalleryAssociationPreflight.hasManualRecoveryCameraNetworkEvidence(
        currentSSID: latestSSID,
        currentIP: latestIP,
        manualPromptBaselineIP: manualPromptBaselineIP,
        wifiConfigurations: wifiConfigurations
      ) {
        emit("[OBS] WIFI_MANUAL_WAIT_READY ssid=\(latestSSID ?? "nil") ip=\(latestIP ?? "nil")")
        return (latestSSID, latestIP)
      }
    }

    emit("[OBS] WIFI_MANUAL_WAIT_TIMEOUT ssid=\(latestSSID ?? "nil") ip=\(latestIP ?? "nil")")
    return (latestSSID, latestIP)
  }

  private func waitForCameraIPv4AfterAssociationEvidenceIfNeeded(
    hasAssociationEvidence: Bool,
    initialSSID: String?,
    initialIP: String?,
    baselineIP: String?
  ) async throws -> (ssid: String?, ip: String?) {
    let initialSSIDMatchesCamera = wifiConfigurations.contains { $0.ssid == initialSSID }
    guard CameraVendorWifiAssociationReadinessPolicy.shouldWaitForCameraIPv4Address(
      didJoinWifiAutomatically: hasAssociationEvidence,
      hasConfirmedCameraNetwork: initialSSIDMatchesCamera,
      hasManualRecoveryNetworkEvidence: false,
      currentWifiIP: initialIP,
      baselineWifiIP: baselineIP,
      isCameraPtpReachable: false
    ) else {
      return (initialSSID, initialIP)
    }

    emit(
      "[OBS] WIFI_IPV4_WAIT_START ssid=\(initialSSID ?? "nil") " +
      "ip=\(initialIP ?? "nil") maxSeconds=\(Int(CameraVendorWifiAssociationReadinessPolicy.maxWaitSeconds))"
    )
    let deadline = Date().addingTimeInterval(CameraVendorWifiAssociationReadinessPolicy.maxWaitSeconds)
    var latestSSID = initialSSID
    var latestIP = initialIP
    while Date() < deadline {
      let sleepNanoseconds = UInt64(CameraVendorWifiAssociationReadinessPolicy.pollIntervalSeconds * 1_000_000_000)
      try await Task.sleep(nanoseconds: sleepNanoseconds)
      try Task.checkCancellation()
      latestSSID = await CameraVendorCameraWifiConnector.fetchCurrentSSID()
      latestIP = CameraVendorNetworkUtils.wifiIPv4Address()
      emit("[OBS] WIFI_IPV4_WAIT_SAMPLE ssid=\(latestSSID ?? "nil") ip=\(latestIP ?? "nil")")
      let sampleSSIDMatchesCamera = wifiConfigurations.contains { $0.ssid == latestSSID }
      if !CameraVendorWifiAssociationReadinessPolicy.shouldWaitForCameraIPv4Address(
        didJoinWifiAutomatically: true,
        hasConfirmedCameraNetwork: sampleSSIDMatchesCamera,
        hasManualRecoveryNetworkEvidence: false,
        currentWifiIP: latestIP,
        baselineWifiIP: baselineIP,
        isCameraPtpReachable: false
      ) {
        emit("[OBS] WIFI_IPV4_WAIT_READY ssid=\(latestSSID ?? "nil") ip=\(latestIP ?? "nil")")
        return (latestSSID, latestIP)
      }
    }

    emit("[OBS] WIFI_IPV4_WAIT_TIMEOUT ssid=\(latestSSID ?? "nil") ip=\(latestIP ?? "nil")")
    return (latestSSID, latestIP)
  }

}
