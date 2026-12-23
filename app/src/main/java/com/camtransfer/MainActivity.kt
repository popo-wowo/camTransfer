package com.camtransfer

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.camtransfer.runtime.service.CameraRuntimeAccessIssue
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.camtransfer.ui.BrowseScreen
import com.camtransfer.ui.CamTransferTheme
import com.camtransfer.ui.ConnectScreen
import com.camtransfer.ui.GalleryTransferModeUiPolicy
import com.camtransfer.ui.TransferScreen
import com.camtransfer.ui.QuickDownloadSettingsMode
import com.camtransfer.ui.QuickDownloadSettingsSaveAction
import com.camtransfer.ui.QuickDownloadSettingsScreen
import com.camtransfer.ui.MainActivityDestination
import com.camtransfer.ui.MainActivityNavigationPolicy
import com.camtransfer.quickdownload.QuickDownloadEntryIntent
import com.camtransfer.runtime.CameraRuntimeNavigationEffect
import com.camtransfer.runtime.CameraRecoveryState
import com.camtransfer.runtime.pendingRecoveryBatch
import com.camtransfer.model.TransferDownloadMode
import com.camtransfer.service.DiagnosticLog
import com.camtransfer.viewmodel.BrowseViewModel
import com.camtransfer.viewmodel.CameraRuntimeViewModel
import com.camtransfer.viewmodel.ConnectionState
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.lifecycleScope

class MainActivity : ComponentActivity() {

    private val runtimeViewModel by viewModels<CameraRuntimeViewModel>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogging()

        setContent {
            CamTransferTheme {
                Surface(Modifier.fillMaxSize()) {
                    val context = LocalContext.current
                    var hasAcceptedDisclaimer by remember {
                        mutableStateOf(context.hasAcceptedDisclaimer())
                    }
                    var trialAccess by remember { mutableStateOf(currentTrialAccess()) }
                    LaunchedEffect(Unit) {
                        while (true) {
                            trialAccess = currentTrialAccess()
                            delay(1_000)
                        }
                    }
                    var permissionsRequested by rememberSaveable { mutableStateOf(false) }
                    LaunchedEffect(hasAcceptedDisclaimer, trialAccess.canUse) {
                        if (hasAcceptedDisclaimer && trialAccess.canUse && !permissionsRequested) {
                            permissionsRequested = true
                            requestMissingPermissions()
                        }
                    }

                    if (!hasAcceptedDisclaimer) {
                        DisclaimerDialog(
                            trialDays = trialDays(),
                            confirmText = "我已知晓并同意",
                            dismissText = null,
                            onConfirm = {
                                context.markDisclaimerAccepted()
                                hasAcceptedDisclaimer = true
                            },
                            onDismiss = {},
                        )
                    } else if (trialAccess.canUse) {
                        CamTransferApp(runtimeVM = runtimeViewModel, trialDays = trialDays())
                    } else {
                        TrialExpiredScreen(trialAccess, trialDays = trialDays())
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        runtimeViewModel.setAppForeground(true)
    }

    override fun onStop() {
        if (!isChangingConfigurations) runtimeViewModel.setAppForeground(false)
        super.onStop()
    }

    private fun requestMissingPermissions() {
        val missing = AppPermissionPolicy.requestedPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun currentTrialAccess(): TrialAccess {
        return TrialAccessPolicy.evaluateBuildStart(
            startEpochMillis = BuildConfig.TRIAL_START_EPOCH_MILLIS,
            durationMinutes = BuildConfig.TRIAL_DURATION_MINUTES,
        )
    }

    fun shareDiagnosticLog() {
        lifecycleScope.launch {
            val shareIntent = withContext(Dispatchers.IO) {
                DiagnosticLog.shareIntent(this@MainActivity)
            }
            startActivity(Intent.createChooser(shareIntent, "导出诊断日志"))
        }
    }

    private fun installCrashLogging() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                DiagnosticLog.appendCrash(applicationContext, thread, throwable)
            }
            previousHandler?.uncaughtException(thread, throwable)
                ?: kotlin.system.exitProcess(2)
        }
    }
}

enum class Screen { CONNECT, BROWSE, TRANSFER, QUICK_SETTINGS }

@Composable
fun CamTransferApp(
    runtimeVM: CameraRuntimeViewModel,
    trialDays: Long,
) {
    val context = LocalContext.current
    val accessIssue by runtimeVM.accessIssue.collectAsState()
    accessIssue?.let { issue ->
        AlertDialog(
            onDismissRequest = runtimeVM::dismissAccessIssue,
            title = { Text("相机操作未启动") },
            text = {
                Text(when (issue) {
                    CameraRuntimeAccessIssue.CAMERA_PERMISSION ->
                        if (android.os.Build.VERSION.SDK_INT >= 31) "请在应用设置中允许访问附近设备，然后重新操作。"
                        else "扫描相机需要位置权限。请在应用设置中允许访问位置，然后重新操作。"
                    CameraRuntimeAccessIssue.FOREGROUND_DENIED -> "系统未允许启动相机前台服务，请返回应用后重试。"
                    CameraRuntimeAccessIssue.SERVICE_UNAVAILABLE -> "相机服务连接已中断，请重新操作。"
                })
            },
            confirmButton = {
                if (issue == CameraRuntimeAccessIssue.CAMERA_PERMISSION) {
                    TextButton(onClick = {
                        runtimeVM.dismissAccessIssue()
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)))
                    }) { Text("打开设置") }
                }
            },
            dismissButton = { TextButton(onClick = runtimeVM::dismissAccessIssue) { Text("关闭") } },
        )
    }
    val browseVM: BrowseViewModel = viewModel()
    val runtimeGallery by runtimeVM.galleryPresentation.collectAsState()
    val runtimeSnapshot by runtimeVM.snapshot.collectAsState()
    val mediaSession = (runtimeSnapshot.session as? com.camtransfer.runtime.CameraSessionState.TransportReady)?.identity
    val runtimeGalleryIntents by runtimeVM.galleryIntents.collectAsState()
    val navigationEffect by runtimeVM.navigationEffect.collectAsState()
    val quickDownloadRuleState by runtimeVM.quickDownloadRuleState.collectAsState()
    val pairedCameras by runtimeVM.pairedCameras.collectAsState()
    val selectedCameraID by runtimeVM.selectedCameraId.collectAsState()
    val transferItems by runtimeVM.items.collectAsState()
    val downloadedItems by runtimeVM.downloadedItems.collectAsState()
    val isTransferring by runtimeVM.isTransferring.collectAsState()
    val preferCompressedDownloads by runtimeVM.preferCompressedDownloads.collectAsState()

    var currentScreen by rememberSaveable { mutableStateOf(Screen.CONNECT) }
    var quickSettingsCameraID by rememberSaveable { mutableStateOf<String?>(null) }
    var quickSettingsSaveOnly by rememberSaveable { mutableStateOf(false) }
    var showsDisclaimer by remember { mutableStateOf(false) }
    var wiredError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(runtimeGallery, runtimeGalleryIntents) {
        browseVM.attach(runtimeGallery, runtimeGalleryIntents)
    }
    LaunchedEffect(navigationEffect?.effectID) {
        val effect: CameraRuntimeNavigationEffect = navigationEffect ?: return@LaunchedEffect
        currentScreen = when (MainActivityNavigationPolicy.destinationFor(effect.destination)) {
            MainActivityDestination.CONNECT -> Screen.CONNECT
            MainActivityDestination.GALLERY -> Screen.BROWSE
        }
        runtimeVM.acknowledgeNavigationEffect(effect.effectID)
    }

    val cameraDisplayName = pairedCameras
        .firstOrNull { it.cameraId == selectedCameraID }
        ?.let { it.localDisplayName ?: it.deviceName }
        ?: "Camera"

    when (currentScreen) {
        Screen.CONNECT -> ConnectScreen(
            viewModel = runtimeVM,
            onQuickDownload = { cameraID ->
                when (val intent = runtimeVM.quickDownloadEntry(cameraID)) {
                    is QuickDownloadEntryIntent.ConfigureAndStart -> {
                        quickSettingsCameraID = intent.cameraID
                        quickSettingsSaveOnly = false
                        currentScreen = Screen.QUICK_SETTINGS
                    }
                    is QuickDownloadEntryIntent.StartSaved -> runtimeVM.startSavedQuickDownload(intent)
                    is QuickDownloadEntryIntent.SaveOnly -> Unit
                }
            },
            onOpenQuickDownloadSettings = {
                quickSettingsCameraID = null
                quickSettingsSaveOnly = true
                currentScreen = Screen.QUICK_SETTINGS
            },
            onOpenWiredImport = {
                wiredError = "有线导入正在迁移到统一 Runtime，当前构建不会启动旧的独立 USB Owner。"
            },
            onShareDiagnosticLog = { (context as? MainActivity)?.shareDiagnosticLog() },
            onShowDisclaimer = { showsDisclaimer = true },
        )
        Screen.BROWSE -> BrowseScreen(
            viewModel = browseVM,
            cameraDisplayName = cameraDisplayName,
            transferItems = transferItems.filter { it.sourceSession == mediaSession },
            downloadedItems = downloadedItems.filter { it.sourceSession == mediaSession },
            isTransferring = isTransferring,
            preferCompressedDownloads = preferCompressedDownloads,
            canChangeTransferMode = GalleryTransferModeUiPolicy.canChangeTransferMode(isTransferring),
            onFilesLoaded = runtimeVM::syncDownloadedFiles,
            onPreferenceChanged = runtimeVM::setPreferCompressedDownloads,
            onQueueDownloadSelected = { files ->
                runtimeVM.enqueue(
                    files,
                    if (preferCompressedDownloads) TransferDownloadMode.COMPRESSED else TransferDownloadMode.ORIGINAL,
                )
            },
            onCancelQueuedDownloads = runtimeVM::removePending,
            onDownloadSelected = { files ->
                runtimeVM.startTransfer(
                    files,
                    if (preferCompressedDownloads) TransferDownloadMode.COMPRESSED else TransferDownloadMode.ORIGINAL,
                )
                currentScreen = Screen.TRANSFER
            },
            onStartQueuedDownloads = {
                runtimeVM.startQueuedTransfer(
                    if (preferCompressedDownloads) TransferDownloadMode.COMPRESSED else TransferDownloadMode.ORIGINAL,
                )
                currentScreen = Screen.TRANSFER
            },
            onOpenDownloads = { currentScreen = Screen.TRANSFER },
            onDisconnect = {
                browseVM.reset()
                runtimeVM.disconnect()
                currentScreen = Screen.CONNECT
            },
        )
        Screen.TRANSFER -> TransferScreen(
            viewModel = runtimeVM,
            onBack = { currentScreen = Screen.BROWSE },
            onClearDownloadCache = runtimeVM::clearDownloadedCache,
            onPauseDownloads = { onPaused, onFailure ->
                runtimeVM.pauseTransfers(onPaused = onPaused, onFailure = onFailure)
            },
        )
        Screen.QUICK_SETTINGS -> QuickDownloadSettingsScreen(
            initialRule = quickDownloadRuleState.rule,
            mode = if (quickSettingsSaveOnly) {
                QuickDownloadSettingsMode.SaveOnly
            } else {
                QuickDownloadSettingsMode.ConfigureAndStart(requireNotNull(quickSettingsCameraID))
            },
            onSave = { action ->
                val saved = when (action) {
                    is QuickDownloadSettingsSaveAction.ConfigureAndStart -> runtimeVM.saveQuickDownload(
                        QuickDownloadEntryIntent.ConfigureAndStart(action.cameraID),
                        action.rule,
                    )
                    is QuickDownloadSettingsSaveAction.SaveOnly -> runtimeVM.saveQuickDownload(
                        QuickDownloadEntryIntent.SaveOnly(action.rule),
                        action.rule,
                    )
                }
                if (saved) currentScreen = Screen.CONNECT
            },
            onCancel = { currentScreen = Screen.CONNECT },
        )
    }

    val pendingBatch = runtimeSnapshot.pendingRecoveryBatch()
    if (pendingBatch != null && runtimeSnapshot.recovery !is CameraRecoveryState.LocalCommitRecovering &&
        accessIssue == null && !showsDisclaimer
    ) {
        val required = runtimeSnapshot.recovery as? CameraRecoveryState.CameraTransferRequired
        val failed by runtimeVM.recoveryError.collectAsState()
        var confirming by remember(pendingBatch, required) { mutableStateOf(false) }
        var later by rememberSaveable(pendingBatch.toString()) { mutableStateOf(false) }
        if (later) {
            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Button(onClick = { later = false }, modifier = Modifier.padding(24.dp)) { Text("处理未完成的下载") }
            }
        } else {
            AlertDialog(
                onDismissRequest = { if (confirming) confirming = false else later = true },
                title = { Text(if (confirming) "放弃未完成的下载？" else "下载尚未完成") },
                text = {
                    Text(when {
                        confirming -> "将移除这批任务及可确认归属的临时文件。已保存的照片会保留。"
                        failed == pendingBatch -> "操作未完成，请确认相机连接与存储权限后再试。"
                        required?.canIdentifyMedia == false -> "无法跨连接确认原文件。请放弃未完成的任务后，回到相册重新选择。已保存的照片会保留。"
                        required != null -> "需要重新连接原相机并核对剩余文件，已完成的照片会跳过。"
                        else -> "可以先核对手机上的文件。需要重新连接相机时会再请你确认。"
                    })
                },
                confirmButton = {
                    if (confirming) {
                        TextButton(onClick = {
                            confirming = false
                            runtimeVM.resolveInterruptedDownload(pendingBatch, true)
                        }) { Text("确认放弃") }
                    } else if (required?.canIdentifyMedia != false) {
                        TextButton(onClick = { runtimeVM.resolveInterruptedDownload(pendingBatch, false) }) {
                            Text(if (required == null) "核对本地文件" else "重新连接并继续")
                        }
                    }
                },
                dismissButton = {
                    if (confirming) TextButton(onClick = { confirming = false }) { Text("取消") }
                    else {
                        TextButton(onClick = { later = true }) { Text("稍后") }
                        TextButton(onClick = { confirming = true }) { Text("放弃任务") }
                    }
                },
            )
        }
    }

    if (showsDisclaimer) {
        DisclaimerDialog(
            trialDays = trialDays,
            confirmText = "知道了",
            dismissText = "关闭",
            onConfirm = { showsDisclaimer = false },
            onDismiss = { showsDisclaimer = false },
        )
    }
    wiredError?.let { message ->
        AlertDialog(
            onDismissRequest = { wiredError = null },
            confirmButton = {
                Button(onClick = { wiredError = null }) {
                    Text("知道了")
                }
            },
            title = { Text("有线导入不可用") },
            text = { Text(message) },
        )
    }
}

internal object CameraScreenRoutePolicy {
    fun shouldReturnToConnect(
        isWiredImport: Boolean,
        hasActiveCameraSource: Boolean,
        connectionState: ConnectionState,
        currentScreen: Screen,
    ): Boolean {
        if (currentScreen == Screen.CONNECT) return false
        if (isWiredImport) return false
        if (hasActiveCameraSource && connectionState == ConnectionState.CONNECTED) return false
        return connectionState != ConnectionState.CONNECTED
    }

    fun screenAfterDownloadStarted(currentScreen: Screen): Screen =
        if (currentScreen == Screen.BROWSE) Screen.TRANSFER else currentScreen
}

@Composable
private fun TrialExpiredScreen(trialAccess: TrialAccess, trialDays: Long) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("内测版本已过期")
        Text("本内测包已于 ${trialAccess.expiresAt.asLocalTimeText()} 过期，请联系开发者获取新版本。")
        Text("本 App 为个人开发者独立内测版本，有效期 $trialDays 天，并非 FUJIFILM / 富士胶片官方应用。")
        Text("App 不需要联网服务器，不会上传、收集、分析或出售用户照片、视频等个人信息。")
        Image(
            painter = painterResource(id = R.drawable.contact_xiaohongshu),
            contentDescription = "开发者小红书联系方式",
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp),
            contentScale = ContentScale.FillWidth,
        )
    }
}

@Composable
private fun DisclaimerDialog(
    trialDays: Long,
    confirmText: String,
    dismissText: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(confirmText)
            }
        },
        dismissButton = dismissText?.let { text ->
            {
                TextButton(onClick = onDismiss) {
                    Text(text)
                }
            }
        },
        title = { Text("使用须知与免责声明") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                AppDisclaimerText.sections(trialDays).forEach { section ->
                    DisclaimerSectionView(section)
                }
            }
        },
    )
}

@Composable
private fun DisclaimerSectionView(section: AppDisclaimerSection) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            section.title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Black,
        )
        Text(
            highlightedDisclaimerBody(section),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun highlightedDisclaimerBody(section: AppDisclaimerSection) = buildAnnotatedString {
    val body = section.body
    var cursor = 0
    val matches = section.highlights
        .mapNotNull { phrase ->
            val index = body.indexOf(phrase)
            if (index >= 0) index to phrase else null
        }
        .sortedBy { it.first }

    for ((index, phrase) in matches) {
        if (index < cursor) continue
        append(body.substring(cursor, index))
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
            append(phrase)
        }
        cursor = index + phrase.length
    }
    if (cursor < body.length) append(body.substring(cursor))
}

private fun android.content.Context.hasAcceptedDisclaimer(): Boolean =
    getSharedPreferences(AppDisclaimerText.ACCEPTANCE_PREFS, android.content.Context.MODE_PRIVATE)
        .getBoolean(AppDisclaimerText.ACCEPTED_KEY, false)

private fun android.content.Context.markDisclaimerAccepted() {
    getSharedPreferences(AppDisclaimerText.ACCEPTANCE_PREFS, android.content.Context.MODE_PRIVATE)
        .edit()
        .putBoolean(AppDisclaimerText.ACCEPTED_KEY, true)
        .apply()
}

private fun trialDays(): Long = (BuildConfig.TRIAL_DURATION_MINUTES / 1_440L).coerceAtLeast(1L)

private fun java.time.Instant.asLocalTimeText(): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        .format(atZone(ZoneId.systemDefault()))

private const val EXTRA_DEBUG_ENTER_GALLERY = "camtransfer.debug.enter_gallery"
private const val DEBUG_ENTER_GALLERY_STARTUP_DELAY_MS = 9_000L

private fun MainActivity.shouldDebugEnterGallery(): Boolean =
    BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_DEBUG_ENTER_GALLERY, false)
