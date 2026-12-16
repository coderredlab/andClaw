package com.coderred.andclaw.ui.screen.dashboard

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.coderred.andclaw.AndClawApp
import com.coderred.andclaw.R
import com.coderred.andclaw.data.GatewayState
import com.coderred.andclaw.data.GatewayStatus
import com.coderred.andclaw.data.PairingRequest
import com.coderred.andclaw.data.SetupState
import com.coderred.andclaw.data.SessionLogEntry
import com.coderred.andclaw.service.GatewayService
import com.coderred.andclaw.service.OpenAiConnectionTransitionState
import com.coderred.andclaw.service.OpenAiConnectionTransitionUiState
import com.coderred.andclaw.proroot.BundleUpdateFailureState
import com.coderred.andclaw.proroot.BundleUpdateOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class DashboardViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "DashboardViewModel"
        private const val DASHBOARD_TOKEN_READ_ATTEMPTS = 8
        private const val DASHBOARD_TOKEN_READ_DELAY_MS = 250L
    }

    private val app = application as AndClawApp

    val gatewayState: StateFlow<GatewayState> = app.processManager.gatewayState
        .stateIn(viewModelScope, SharingStarted.Eagerly, GatewayState())

    val gatewayUiState: StateFlow<DashboardGatewayUiState> = combine(
        gatewayState,
        OpenAiConnectionTransitionState.state,
    ) { state, transition ->
        resolveDashboardGatewayUiState(state, transition)
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, DashboardGatewayUiState())

    val logLines: StateFlow<List<String>> = app.processManager.logLines
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val isLogSectionUnlocked: StateFlow<Boolean> = app.preferencesManager.logSectionUnlocked
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _batteryLevel = MutableStateFlow(0)
    val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

    private val _isCharging = MutableStateFlow(false)
    val isCharging: StateFlow<Boolean> = _isCharging.asStateFlow()

    private val _memoryUsageMb = MutableStateFlow(0L)
    val memoryUsageMb: StateFlow<Long> = _memoryUsageMb.asStateFlow()

    private val _dashboardLoading = MutableStateFlow(false)
    val dashboardLoading: StateFlow<Boolean> = _dashboardLoading.asStateFlow()

    private val _bundleUpdateFailure = MutableStateFlow<BundleUpdateFailureState?>(null)
    val bundleUpdateFailure: StateFlow<BundleUpdateFailureState?> = _bundleUpdateFailure.asStateFlow()

    private val _bundleActionInProgress = MutableStateFlow(false)
    val bundleActionInProgress: StateFlow<Boolean> = _bundleActionInProgress.asStateFlow()

    private val _bundleActionMessage = MutableStateFlow<String?>(null)
    val bundleActionMessage: StateFlow<String?> = _bundleActionMessage.asStateFlow()

    private val _bundleActionType = MutableStateFlow<BundleActionType?>(null)
    val bundleActionType: StateFlow<BundleActionType?> = _bundleActionType.asStateFlow()

    private val _runtimeChangeGuidanceDialog = MutableStateFlow<RuntimeChangeGuidanceDialogState?>(null)
    val runtimeChangeGuidanceDialog: StateFlow<RuntimeChangeGuidanceDialogState?> =
        _runtimeChangeGuidanceDialog.asStateFlow()
    private var lastShownRuntimeChangeGuidanceError: String? = null

    private val _sessionLogs = MutableStateFlow<List<SessionLogEntry>>(emptyList())
    val sessionLogs: StateFlow<List<SessionLogEntry>> = _sessionLogs.asStateFlow()

    private val _isLoadingSessionLogs = MutableStateFlow(false)
    val isLoadingSessionLogs: StateFlow<Boolean> = _isLoadingSessionLogs.asStateFlow()

    val pairingRequests: StateFlow<List<PairingRequest>> = app.processManager.pairingRequests
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val setupState: StateFlow<SetupState> = app.setupManager.state
        .stateIn(viewModelScope, SharingStarted.Eagerly, SetupState())

    private val _pairingActionProgress = MutableStateFlow<PairingActionProgress?>(null)
    val pairingActionProgress: StateFlow<PairingActionProgress?> = _pairingActionProgress.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // 앱 시작 시 로그 섹션은 기본 잠금 상태로 초기화한다.
            app.preferencesManager.setLogSectionUnlocked(false)
        }

        viewModelScope.launch {
            while (isActive) {
                updateBatteryInfo()
                updateMemoryInfo()
                refreshBundleUpdateFailure()
                delay(5000)
            }
        }
    }

    fun startGateway() {
        resetRuntimeChangeGuidance()
        GatewayService.start(getApplication(), source = "dashboard:manual_start")
    }

    fun stopGateway() {
        GatewayService.stop(getApplication(), source = "dashboard:manual_stop")
    }

    fun restartGateway() {
        resetRuntimeChangeGuidance()
        GatewayService.restart(
            getApplication(),
            userInitiated = true,
            source = "dashboard:manual_restart",
        )
    }

    fun acknowledgeError(observedError: DashboardErrorUiState) {
        acknowledgeDashboardError(
            observedError = observedError,
            currentVisibleError = gatewayUiState.value.error,
        )
    }

    fun openDashboard(context: Context, page: DashboardPage = DashboardPage.HOME) {
        if (!gatewayUiState.value.canOpenDashboard || _dashboardLoading.value) return
        viewModelScope.launch {
            _dashboardLoading.value = true
            try {
                launchDashboard(context, page)
            } finally {
                _dashboardLoading.value = false
            }
        }
    }

    private suspend fun launchDashboard(context: Context, page: DashboardPage) {
        val configFile = java.io.File(app.prorootManager.rootfsDir, "root/.openclaw/openclaw.json")
        val url = withContext(Dispatchers.IO) {
            resolveDashboardUrl(
                readToken = { readGatewayAuthTokenFromConfig(configFile) },
                attempts = DASHBOARD_TOKEN_READ_ATTEMPTS,
                delayMs = DASHBOARD_TOKEN_READ_DELAY_MS,
                usesTls = app.processManager.gatewayUsesTls,
                page = page,
            )
        }
        if (url != null && gatewayUiState.value.canOpenDashboard) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                return
            } catch (_: android.content.ActivityNotFoundException) {
                Log.w(TAG, "No browser available for the local dashboard")
            } catch (_: SecurityException) {
                Log.w(TAG, "Local dashboard launch denied")
            }
        }
        android.widget.Toast.makeText(context, R.string.dashboard_open_failed, android.widget.Toast.LENGTH_LONG).show()
    }

    fun loadSessionLogs() {
        if (_isLoadingSessionLogs.value) return
        _isLoadingSessionLogs.value = true

        viewModelScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) {
                    app.processManager.getSessionLogEntries()
                }
                _sessionLogs.value = entries
            } catch (_: Exception) {
                _sessionLogs.value = emptyList()
            } finally {
                _isLoadingSessionLogs.value = false
            }
        }
    }

    fun approvePairing(request: PairingRequest) {
        if (_pairingActionProgress.value != null) return
        _pairingActionProgress.value = PairingActionProgress(
            action = PairingActionType.APPROVE,
            request = request,
        )
        viewModelScope.launch {
            try {
                app.processManager.approvePairing(request.channel, request.code)
                app.processManager.refreshPairingRequests()
            } finally {
                _pairingActionProgress.value = null
            }
        }
    }

    fun denyPairing(request: PairingRequest) {
        if (_pairingActionProgress.value != null) return
        _pairingActionProgress.value = PairingActionProgress(
            action = PairingActionType.DENY,
            request = request,
        )
        viewModelScope.launch {
            try {
                app.processManager.denyPairing(request.channel, request.code)
                app.processManager.refreshPairingRequests()
            } finally {
                _pairingActionProgress.value = null
            }
        }
    }

    fun retryBundleUpdate() {
        if (_bundleActionInProgress.value) return
        _bundleActionInProgress.value = true
        _bundleActionType.value = BundleActionType.RETRY
        _bundleActionMessage.value = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    app.setupManager.updateBundleIfNeededWithPolicy(
                        manualRetry = true,
                        includeOpenClawAssetUpdate = true,
                    )
                }
                _bundleActionMessage.value = when (result.outcome) {
                    BundleUpdateOutcome.UPDATED,
                    BundleUpdateOutcome.SKIPPED_NOT_REQUIRED,
                    -> getApplication<Application>().getString(R.string.dashboard_update_action_done)
                    BundleUpdateOutcome.SKIPPED_MANUAL_RETRY_EXHAUSTED -> getApplication<Application>().getString(R.string.dashboard_update_action_manual_exhausted)
                    BundleUpdateOutcome.SKIPPED_COOLDOWN -> getApplication<Application>().getString(R.string.dashboard_update_action_cooldown)
                    BundleUpdateOutcome.FAILED -> result.errorMessage ?: getApplication<Application>().getString(R.string.dashboard_update_action_failed)
                }
            } finally {
                refreshBundleUpdateFailure()
                _bundleActionInProgress.value = false
                _bundleActionType.value = null
            }
        }
    }

    fun recoverBundleInstall() {
        if (_bundleActionInProgress.value) return
        _bundleActionInProgress.value = true
        _bundleActionType.value = BundleActionType.RECOVERY
        _bundleActionMessage.value = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    app.setupManager.runRecoveryInstall()
                }
                _bundleActionMessage.value = when (result.outcome) {
                    BundleUpdateOutcome.UPDATED,
                    BundleUpdateOutcome.SKIPPED_NOT_REQUIRED,
                    -> getApplication<Application>().getString(R.string.dashboard_update_recovery_done)
                    BundleUpdateOutcome.SKIPPED_MANUAL_RETRY_EXHAUSTED -> getApplication<Application>().getString(R.string.dashboard_update_action_manual_exhausted)
                    BundleUpdateOutcome.SKIPPED_COOLDOWN -> getApplication<Application>().getString(R.string.dashboard_update_action_cooldown)
                    BundleUpdateOutcome.FAILED -> result.errorMessage ?: getApplication<Application>().getString(R.string.dashboard_update_recovery_failed)
                }
            } finally {
                refreshBundleUpdateFailure()
                _bundleActionInProgress.value = false
                _bundleActionType.value = null
            }
        }
    }

    private fun updateBatteryInfo() {
        val context: Context = getApplication()
        val intentFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val batteryStatus = context.registerReceiver(null, intentFilter)
        batteryStatus?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            _batteryLevel.value = if (scale > 0) (level * 100 / scale) else 0

            val status = it.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            _isCharging.value = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        }
    }

    private fun updateMemoryInfo() {
        val runtime = Runtime.getRuntime()
        val usedMem = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        _memoryUsageMb.value = usedMem
    }

    private suspend fun refreshBundleUpdateFailure() {
        val bundleFailure = withContext(Dispatchers.IO) {
            app.setupManager.getBundleUpdateFailureState()
        }?.takeIf { failure ->
            failure.failCountForCurrentVersion > 0 && failure.lastError?.isNotBlank() == true
        }

        if (bundleFailure != null) {
            _bundleUpdateFailure.value = bundleFailure
            return
        }

        val runtimeFailure = RuntimeRecoverableFailureDetector.detect(
            state = gatewayState.value,
            logs = logLines.value,
        )
        _bundleUpdateFailure.value = RuntimeRecoverableFailureDetector.stabilizeWithPrevious(
            previous = _bundleUpdateFailure.value,
            current = runtimeFailure,
        )
        val guidance = shouldShowRuntimeChangeGuidanceDialog(
            failure = _bundleUpdateFailure.value,
            lastShownError = lastShownRuntimeChangeGuidanceError,
            currentVisibleError = _runtimeChangeGuidanceDialog.value?.errorSignature,
        )
        if (guidance != null) {
            _runtimeChangeGuidanceDialog.value = guidance
            lastShownRuntimeChangeGuidanceError = guidance.errorSignature
        }
    }

    fun consumeRuntimeChangeGuidanceDialog() {
        _runtimeChangeGuidanceDialog.value = null
    }

    private fun resetRuntimeChangeGuidance() {
        lastShownRuntimeChangeGuidanceError = null
        _runtimeChangeGuidanceDialog.value = null
    }
}

sealed class WhatsAppQrState {
    data object Idle : WhatsAppQrState()
    data object Loading : WhatsAppQrState()
    data object Waiting : WhatsAppQrState()
    data class QrReady(
        val qrData: String,
        val isDataUrl: Boolean,
        val attempt: Int,
        val issuedAtMs: Long,
        val expiresAtMs: Long,
    ) : WhatsAppQrState()
    data object Connected : WhatsAppQrState()
    data object GatewayNotRunning : WhatsAppQrState()
    data class Error(val message: String) : WhatsAppQrState()
}

enum class PairingActionType {
    APPROVE,
    DENY,
}

data class PairingActionProgress(
    val action: PairingActionType,
    val request: PairingRequest,
)

enum class BundleActionType {
    RETRY,
    RECOVERY,
}

enum class DashboardErrorSource {
    GATEWAY,
    OPEN_AI_TRANSITION,
}

data class DashboardErrorUiState(
    val message: String,
    val source: DashboardErrorSource,
    val transitionFailureId: Long? = null,
)

data class DashboardGatewayUiState(
    val status: GatewayStatus = GatewayStatus.STOPPED,
    val error: DashboardErrorUiState? = null,
    val dashboardReady: Boolean = false,
    val actionsEnabled: Boolean = true,
)

internal fun resolveDashboardGatewayUiState(
    state: GatewayState,
    transition: OpenAiConnectionTransitionUiState,
): DashboardGatewayUiState {
    val error = when {
        state.errorMessage != null -> DashboardErrorUiState(
            message = state.errorMessage,
            source = DashboardErrorSource.GATEWAY,
        )
        transition.failure != null -> DashboardErrorUiState(
            message = transition.failure.message,
            source = DashboardErrorSource.OPEN_AI_TRANSITION,
            transitionFailureId = transition.failure.failureId,
        )
        else -> null
    }

    return DashboardGatewayUiState(
        status = state.status,
        error = error,
        dashboardReady = state.dashboardReady && !transition.isPending,
        actionsEnabled = !transition.isPending,
    )
}

internal fun acknowledgeDashboardError(
    observedError: DashboardErrorUiState,
    currentVisibleError: DashboardErrorUiState?,
) {
    val failureId = observedError.transitionFailureId ?: return
    if (
        observedError.source == DashboardErrorSource.OPEN_AI_TRANSITION &&
        currentVisibleError == observedError
    ) {
        OpenAiConnectionTransitionState.acknowledgeFailure(failureId)
    }
}

data class RuntimeChangeGuidanceDialogState(
    val errorSignature: String,
)

internal fun shouldShowRuntimeChangeGuidanceDialog(
    failure: BundleUpdateFailureState?,
    lastShownError: String?,
    currentVisibleError: String?,
): RuntimeChangeGuidanceDialogState? {
    val errorSignature = failure?.lastError?.takeIf { it.isNotBlank() } ?: return null
    if (failure.lastFailureType != RuntimeRecoverableFailureDetector.FAILURE_TYPE) return null
    if (errorSignature == lastShownError || errorSignature == currentVisibleError) return null
    return RuntimeChangeGuidanceDialogState(errorSignature = errorSignature)
}

internal fun readGatewayAuthTokenFromConfig(configFile: java.io.File): String? {
    return runCatching {
        if (!configFile.exists()) return null
        val json = org.json.JSONObject(configFile.readText())
        json.optJSONObject("gateway")
            ?.optJSONObject("auth")
            ?.optString("token", "")
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

enum class DashboardPage(val path: String) {
    HOME("/"),
    MODELS("/settings/model-providers"),
    CHANNELS("/settings/channels"),
}

internal val DashboardGatewayUiState.canOpenDashboard: Boolean
    get() = status == GatewayStatus.RUNNING && dashboardReady && actionsEnabled

internal suspend fun resolveDashboardUrl(
    readToken: suspend () -> String?,
    attempts: Int,
    delayMs: Long,
    usesTls: Boolean = false,
    page: DashboardPage = DashboardPage.HOME,
): String? {
    repeat(attempts.coerceAtLeast(1)) { index ->
        val token = readToken()
        if (!token.isNullOrBlank()) {
            val encodedToken = URLEncoder.encode(token, StandardCharsets.UTF_8.toString())
            val scheme = if (usesTls) "https" else "http"
            return "$scheme://127.0.0.1:18789${page.path}#token=$encodedToken"
        }
        if (index < attempts - 1) {
            delay(delayMs)
        }
    }
    return null
}
