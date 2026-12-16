@file:Suppress("PackageDirectoryMismatch", "FunctionName")

package com.coderred.andclaw.ui.screen.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.coderred.andclaw.BuildConfig
import com.coderred.andclaw.R
import com.coderred.andclaw.data.BugReportEmailIntentBuilder
import com.coderred.andclaw.data.BugReportEmailMetadata
import com.coderred.andclaw.data.BugReportEmailSummary
import com.coderred.andclaw.data.OpenAiConnectionMode
import com.coderred.andclaw.data.PreferencesManager
import com.coderred.andclaw.data.transfer.TransferSizeLimits
import com.coderred.andclaw.proroot.ExecutionRuntime
import com.coderred.andclaw.proroot.OpenClawModelCatalogReader
import com.coderred.andclaw.service.OpenAiConnectionTransitionFailure
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

internal val SETTINGS_PROVIDER_IDS = listOf(
    "openrouter",
    "anthropic",
    "openai",
    "github-copilot",
    "google",
    "zai",
    "kimi-coding",
    "minimax",
    "ollama",
    "ollama-cloud",
    "openai-compatible",
)

internal enum class ProviderSelectionUiAction {
    OPEN_OPENAI_CONNECTION_MODE_CHOOSER,
    APPLY_PROVIDER,
}

internal enum class OpenAiCredentialUiStatus {
    CONFIGURED,
    NOT_CONFIGURED,
    IN_PROGRESS,
}

internal data class OpenAiConnectionModeUiItem(
    val mode: OpenAiConnectionMode,
    val credentialStatus: OpenAiCredentialUiStatus,
    val isCurrent: Boolean,
)

internal enum class OpenAiModeSelectionUiEffect {
    NONE,
    SHOW_RESTART_CONFIRMATION,
    START_CODEX_LOGIN,
    SHOW_API_KEY_DIALOG,
}

internal fun canonicalSettingsProviderId(provider: String): String =
    OpenClawModelCatalogReader.canonicalProvider(provider)

internal fun resolveProviderSelectionUiAction(provider: String): ProviderSelectionUiAction =
    if (canonicalSettingsProviderId(provider) == "openai") {
        ProviderSelectionUiAction.OPEN_OPENAI_CONNECTION_MODE_CHOOSER
    } else {
        ProviderSelectionUiAction.APPLY_PROVIDER
    }

internal fun buildOpenAiConnectionModeUiItems(
    activeMode: OpenAiConnectionMode,
    isCodexAuthenticated: Boolean,
    isCodexAuthInProgress: Boolean,
    isApiKeyConfigured: Boolean,
): List<OpenAiConnectionModeUiItem> = listOf(
    OpenAiConnectionModeUiItem(
        mode = OpenAiConnectionMode.CODEX_SUBSCRIPTION,
        credentialStatus = when {
            isCodexAuthInProgress -> OpenAiCredentialUiStatus.IN_PROGRESS
            isCodexAuthenticated -> OpenAiCredentialUiStatus.CONFIGURED
            else -> OpenAiCredentialUiStatus.NOT_CONFIGURED
        },
        isCurrent = activeMode == OpenAiConnectionMode.CODEX_SUBSCRIPTION,
    ),
    OpenAiConnectionModeUiItem(
        mode = OpenAiConnectionMode.PLATFORM_API_KEY,
        credentialStatus = if (isApiKeyConfigured) {
            OpenAiCredentialUiStatus.CONFIGURED
        } else {
            OpenAiCredentialUiStatus.NOT_CONFIGURED
        },
        isCurrent = activeMode == OpenAiConnectionMode.PLATFORM_API_KEY,
    ),
)

internal fun resolveOpenAiModeSelectionUiEffect(
    result: SettingsViewModel.OpenAiModeSelectionResult,
): OpenAiModeSelectionUiEffect = when (result) {
    SettingsViewModel.OpenAiModeSelectionResult.NoChange,
    SettingsViewModel.OpenAiModeSelectionResult.TransitionRequested,
    -> OpenAiModeSelectionUiEffect.NONE

    SettingsViewModel.OpenAiModeSelectionResult.AwaitingRestartConfirmation ->
        OpenAiModeSelectionUiEffect.SHOW_RESTART_CONFIRMATION
    SettingsViewModel.OpenAiModeSelectionResult.RequiresCodexLogin ->
        OpenAiModeSelectionUiEffect.START_CODEX_LOGIN
    SettingsViewModel.OpenAiModeSelectionResult.RequiresApiKey ->
        OpenAiModeSelectionUiEffect.SHOW_API_KEY_DIALOG
}

internal fun isProviderConfigurationEditingEnabled(
    isOpenAiTransitionPending: Boolean,
): Boolean = !isOpenAiTransitionPending

internal sealed interface SettingsErrorUiState {
    val message: String

    data class ChannelDisconnect(
        override val message: String,
    ) : SettingsErrorUiState

    data class OpenAiTransition(
        val failure: OpenAiConnectionTransitionFailure,
    ) : SettingsErrorUiState {
        override val message: String
            get() = failure.message
    }
}

internal fun resolveSettingsError(
    channelDisconnectError: String?,
    openAiConnectionTransitionFailure: OpenAiConnectionTransitionFailure?,
): SettingsErrorUiState? = when {
    channelDisconnectError != null ->
        SettingsErrorUiState.ChannelDisconnect(channelDisconnectError)
    openAiConnectionTransitionFailure != null ->
        SettingsErrorUiState.OpenAiTransition(openAiConnectionTransitionFailure)
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceToolsSheet(
    onDismiss: () -> Unit,
    onRestart: () -> Unit,
    viewModel: SettingsViewModel = viewModel(),
) {
    val autoStartOnBoot by viewModel.autoStartOnBoot.collectAsState()
    val chargeOnlyMode by viewModel.chargeOnlyMode.collectAsState()
    val executionRuntime by viewModel.executionRuntime.collectAsState()
    val isDoctorFixRunning by viewModel.isDoctorFixRunning.collectAsState()
    val doctorFixProgress by viewModel.doctorFixProgress.collectAsState()
    val doctorFixResult by viewModel.doctorFixResult.collectAsState()
    val isOpenClawExtensionPruneRunning by viewModel.isOpenClawExtensionPruneRunning.collectAsState()
    val openClawExtensionPruneResult by viewModel.openClawExtensionPruneResult.collectAsState()
    val isRecoveryInstallRunning by viewModel.isRecoveryInstallRunning.collectAsState()
    val recoveryInstallResult by viewModel.recoveryInstallResult.collectAsState()
    val isOpenClawUpdateRunning by viewModel.isOpenClawUpdateRunning.collectAsState()
    val openClawUpdateResult by viewModel.openClawUpdateResult.collectAsState()
    val isOpenClawUpdateAvailable by viewModel.isOpenClawUpdateAvailable.collectAsState()
    val installedOpenClawVersion by viewModel.installedOpenClawVersion.collectAsState()
    val bundledOpenClawVersion by viewModel.bundledOpenClawVersion.collectAsState()
    val runtimeRestartHintNonce by viewModel.runtimeRestartHintNonce.collectAsState()
    val setupState by viewModel.setupState.collectAsState()
    val bugReportUiState by viewModel.bugReportUiState.collectAsState()
    val transferUiState by viewModel.transferUiState.collectAsState()
    val context = LocalContext.current
    val executionRuntimeDisplay = formatExecutionRuntimeLabel(
        runtime = executionRuntime,
        prorootLabel = stringResource(R.string.settings_execution_runtime_proroot),
        prootLabel = stringResource(R.string.settings_execution_runtime_proot),
    )
    val canRunExtensionPrune = executionRuntime == ExecutionRuntime.PROOT.storageValue
    var showRestartHint by remember { mutableStateOf(false) }
    var showExecutionRuntimeDialog by remember { mutableStateOf(false) }
    var showExtensionPruneConfirmDialog by remember { mutableStateOf(false) }
    var showOssLicensesDialog by remember { mutableStateOf(false) }
    var showRecoveryInstallConfirmDialog by remember { mutableStateOf(false) }
    var showOpenClawUpdateConfirmDialog by remember { mutableStateOf(false) }
    var showScopedRecoveryConfirmDialog by remember { mutableStateOf(false) }
    var showTransferExportPasswordDialog by remember { mutableStateOf(false) }
    var showTransferImportPasswordDialog by remember { mutableStateOf(false) }
    var pendingTransferImportFile by remember { mutableStateOf<File?>(null) }
    val isMaintenanceBusy =
        isDoctorFixRunning ||
            isRecoveryInstallRunning ||
            isOpenClawUpdateRunning ||
            isOpenClawExtensionPruneRunning
    val openClawVersionInfoText = if (!installedOpenClawVersion.isNullOrBlank() && !bundledOpenClawVersion.isNullOrBlank()) {
        if (isOpenClawUpdateAvailable) {
            context.getString(
                R.string.settings_openclaw_update_available_version,
                installedOpenClawVersion!!,
                bundledOpenClawVersion!!,
            )
        } else {
            context.getString(
                R.string.settings_openclaw_update_current_version,
                installedOpenClawVersion!!,
            )
        }
    } else {
        null
    }

    LaunchedEffect(runtimeRestartHintNonce) {
        if (runtimeRestartHintNonce > 0L) {
            showRestartHint = viewModel.isGatewayActive
            viewModel.consumeRuntimeRestartHint()
        }
    }
    val ossLicensesText = remember {
        runCatching {
            context.resources.openRawResource(R.raw.third_party_licenses)
                .bufferedReader()
                .use { it.readText() }
        }.getOrElse { "Failed to load OSS license notices." }
    }
    val transferImportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val importedFile = copyTransferUriToCache(context, uri)
        if (importedFile == null) {
            Toast.makeText(
                context,
                context.getString(R.string.settings_transfer_import_copy_failed),
                Toast.LENGTH_SHORT,
            ).show()
            return@rememberLauncherForActivityResult
        }
        pendingTransferImportFile = importedFile
        showTransferImportPasswordDialog = true
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionHeader(
                title = stringResource(R.string.settings_section_gateway),
                icon = Icons.Default.PowerSettingsNew,
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ),
            ) {
                Column {
                    SettingToggle(
                        title = stringResource(R.string.settings_auto_start),
                        description = stringResource(R.string.settings_auto_start_desc),
                        checked = autoStartOnBoot,
                        onCheckedChange = viewModel::setAutoStartOnBoot,
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 20.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    SettingToggle(
                        title = stringResource(R.string.settings_charge_only),
                        description = stringResource(R.string.settings_charge_only_desc),
                        checked = chargeOnlyMode,
                        onCheckedChange = viewModel::setChargeOnlyMode,
                    )
                }
            }

            // ══════════════════════════════════════
            // Battery 섹션
            // ══════════════════════════════════════
            SectionHeader(
                title = stringResource(R.string.settings_section_battery),
                icon = Icons.Default.BatteryAlert,
            )

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        try {
                            context.startActivity(viewModel.requestBatteryOptimizationExemption())
                        } catch (e: Exception) {
                            Toast
                                .makeText(context, context.getString(R.string.settings_cannot_open), Toast.LENGTH_SHORT)
                                .show()
                        }
                    },
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ),
            ) {
                Row(
                    modifier = Modifier.padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Default.BatteryAlert,
                        contentDescription = null,
                        tint = if (viewModel.isBatteryOptimizationIgnored())
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_battery_optimization),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = if (viewModel.isBatteryOptimizationIgnored())
                                stringResource(R.string.settings_battery_exempted)
                            else
                                stringResource(R.string.settings_battery_not_exempted),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            SectionHeader(
                title = stringResource(R.string.settings_section_tools),
                icon = Icons.Default.Search,
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ),
            ) {
                Column {
                    SettingClickableRow(
                        title = stringResource(R.string.settings_openclaw_doctor_fix),
                        value = if (isDoctorFixRunning) {
                            stringResource(doctorFixProgress)
                        } else {
                            stringResource(R.string.settings_openclaw_doctor_fix_run)
                        },
                        enabled = !isMaintenanceBusy,
                        onClick = { viewModel.runOpenClawDoctorFix() },
                    )
                }
            }

            SectionHeader(
                title = stringResource(R.string.settings_section_advanced_users),
                icon = Icons.Default.Info,
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ),
            ) {
                Column {
                    SettingClickableRow(
                        title = stringResource(R.string.settings_execution_runtime_title),
                        value = executionRuntimeDisplay,
                        onClick = { showExecutionRuntimeDialog = true },
                        valueMaxLines = 2,
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 20.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )

                    SettingClickableRow(
                        title = stringResource(R.string.settings_openclaw_extension_prune),
                        value = if (isOpenClawExtensionPruneRunning) {
                            stringResource(R.string.settings_openclaw_extension_prune_running)
                        } else if (!canRunExtensionPrune) {
                            stringResource(R.string.settings_openclaw_extension_prune_requires_proot)
                        } else {
                            stringResource(R.string.settings_openclaw_extension_prune_desc)
                        },
                        enabled = !isMaintenanceBusy && canRunExtensionPrune,
                        onClick = { showExtensionPruneConfirmDialog = true },
                        valueMaxLines = 3,
                    )
                }
            }
            SectionHeader(
                title = stringResource(R.string.settings_section_about),
                icon = Icons.Default.Info,
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                ),
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.onVersionInfoTapped() },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Default.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Column {
                            Text(
                                stringResource(R.string.settings_about_version, BuildConfig.VERSION_NAME),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = stringResource(R.string.settings_about_powered_by),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.settings_disclaimer),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    SettingClickableRow(
                        title = "Open Source Licenses",
                        value = "View",
                        onClick = { showOssLicensesDialog = true },
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    SettingClickableRow(
                        title = stringResource(R.string.bug_report_title),
                        value = bugReportUiState.artifactInfo?.let {
                            stringResource(
                                R.string.bug_report_last_file,
                                it.fileName,
                                formatFileSize(it.sizeBytes),
                            )
                        } ?: stringResource(R.string.bug_report_consent_required),
                        onClick = { viewModel.openBugReportDialog() },
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    SettingClickableRow(
                        title = stringResource(R.string.settings_transfer_export_title),
                        value = stringResource(R.string.settings_transfer_export_desc),
                        enabled = !isMaintenanceBusy,
                        valueMaxLines = 3,
                        onClick = { showTransferExportPasswordDialog = true },
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )
                    SettingClickableRow(
                        title = stringResource(R.string.settings_transfer_import_title),
                        value = stringResource(R.string.settings_transfer_import_desc),
                        enabled = !isMaintenanceBusy,
                        onClick = { transferImportPicker.launch(arrayOf("*/*")) },
                    )
                }
            }

            if (isOpenClawUpdateAvailable || !bundledOpenClawVersion.isNullOrBlank()) {
                FilledTonalButton(
                    onClick = { showOpenClawUpdateConfirmDialog = true },
                    enabled = !isMaintenanceBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (isOpenClawUpdateRunning) {
                            stringResource(R.string.settings_openclaw_update_running)
                        } else if (isOpenClawUpdateAvailable) {
                            stringResource(R.string.settings_openclaw_update_action)
                        } else {
                            stringResource(R.string.settings_openclaw_reinstall_action)
                        },
                    )
                }
            }

            if (!openClawVersionInfoText.isNullOrBlank()) {
                Text(
                    text = openClawVersionInfoText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (isOpenClawUpdateAvailable) {
                TextButton(
                    onClick = { showRecoveryInstallConfirmDialog = true },
                    enabled = !isMaintenanceBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.dashboard_update_action_recover))
                }
            } else {
                FilledTonalButton(
                    onClick = { showRecoveryInstallConfirmDialog = true },
                    enabled = !isMaintenanceBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (isRecoveryInstallRunning) {
                            stringResource(R.string.settings_openclaw_doctor_fix_running)
                        } else {
                            stringResource(R.string.dashboard_update_action_recover)
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (showExecutionRuntimeDialog) {
        AlertDialog(
            onDismissRequest = { showExecutionRuntimeDialog = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text(stringResource(R.string.settings_execution_runtime_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.settings_execution_runtime_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    listOf(
                        ExecutionRuntime.PROROOT.storageValue to stringResource(R.string.settings_execution_runtime_proroot),
                        ExecutionRuntime.PROOT.storageValue to stringResource(R.string.settings_execution_runtime_proot),
                    ).forEach { (runtimeValue, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.setExecutionRuntime(runtimeValue)
                                    showExecutionRuntimeDialog = false
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = executionRuntime == runtimeValue,
                                onClick = {
                                    viewModel.setExecutionRuntime(runtimeValue)
                                    showExecutionRuntimeDialog = false
                                },
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showExecutionRuntimeDialog = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    if (showExtensionPruneConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showExtensionPruneConfirmDialog = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text(stringResource(R.string.settings_openclaw_extension_prune_confirm_title)) },
            text = {
                Text(
                    text = stringResource(R.string.settings_openclaw_extension_prune_confirm_message),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showExtensionPruneConfirmDialog = false
                        viewModel.runOpenClawExtensionPrune()
                    },
                ) {
                    Text(stringResource(R.string.settings_openclaw_extension_prune_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { showExtensionPruneConfirmDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (showScopedRecoveryConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showScopedRecoveryConfirmDialog = false },
            title = { Text(stringResource(R.string.openclaw_scoped_recovery_action)) },
            text = {
                Text(
                    stringResource(R.string.openclaw_scoped_recovery_confirmation),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showScopedRecoveryConfirmDialog = false
                    viewModel.runOpenClawUpdate(confirmedScopedRecovery = true)
                }) {
                    Text(stringResource(R.string.openclaw_scoped_recovery_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showScopedRecoveryConfirmDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (showOpenClawUpdateConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showOpenClawUpdateConfirmDialog = false },
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    stringResource(
                        if (isOpenClawUpdateAvailable) {
                            R.string.settings_openclaw_update_action
                        } else {
                            R.string.settings_openclaw_reinstall_action
                        },
                    ),
                )
            },
            text = {
                Text(
                    text = if (isOpenClawUpdateAvailable) {
                        openClawVersionInfoText
                            ?: stringResource(R.string.settings_openclaw_update_action)
                    } else {
                        stringResource(R.string.settings_openclaw_reinstall_confirmation)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showOpenClawUpdateConfirmDialog = false
                        viewModel.runOpenClawUpdate()
                    },
                ) {
                    Text(stringResource(R.string.settings_restart_confirm_yes))
                }
            },
            dismissButton = {
                TextButton(onClick = { showOpenClawUpdateConfirmDialog = false }) {
                    Text(stringResource(R.string.settings_restart_confirm_no))
                }
            },
        )
    }

    if (showRestartHint) {
        AlertDialog(
            onDismissRequest = {
                showRestartHint = false
            },
            shape = RoundedCornerShape(24.dp),
            text = { Text(stringResource(R.string.settings_restart_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestartHint = false
                        onRestart()
                    },
                ) {
                    Text(stringResource(R.string.settings_restart_confirm_yes))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showRestartHint = false
                    },
                ) {
                    Text(stringResource(R.string.settings_restart_confirm_no))
                }
            },
        )
    }

    if (showOssLicensesDialog) {
        AlertDialog(
            onDismissRequest = { showOssLicensesDialog = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("Open Source Licenses") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = ossLicensesText,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showOssLicensesDialog = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    if (bugReportUiState.isVisible) {
        BugReportDialog(
            state = bugReportUiState,
            onDismiss = { viewModel.dismissBugReportDialog() },
            onConsentChanged = { viewModel.setBugReportConsent(it) },
            onGenerate = { viewModel.generateBugReportZip() },
            onSend = {
                val artifact = bugReportUiState.artifact ?: return@BugReportDialog
                val intent = BugReportEmailIntentBuilder.build(
                    artifact = artifact,
                    summary = BugReportEmailSummary(
                        sessionErrorCount = bugReportUiState.preview.sessionErrorCount,
                        hasGatewayError = bugReportUiState.preview.hasGatewayError,
                        hasProcessError = bugReportUiState.preview.hasProcessError,
                        gatewayLogCount = bugReportUiState.preview.gatewayLogCount,
                    ),
                    metadata = BugReportEmailMetadata(
                        appVersionName = BuildConfig.VERSION_NAME,
                        packageName = context.packageName,
                        androidSdkInt = Build.VERSION.SDK_INT,
                        deviceManufacturer = Build.MANUFACTURER.orEmpty(),
                        deviceModel = Build.MODEL.orEmpty(),
                        locale = Locale.getDefault().toLanguageTag(),
                    ),
                )
                try {
                    context.startActivity(
                        Intent.createChooser(intent, context.getString(R.string.bug_report_send_chooser_title))
                    )
                    viewModel.setBugReportGenerationErrorMessage(null)
                } catch (_: ActivityNotFoundException) {
                    viewModel.setBugReportGenerationErrorMessage(
                        context.getString(R.string.bug_report_no_email_app)
                    )
                }
            },
        )
    }

    if (showTransferExportPasswordDialog) {
        TransferPasswordDialog(
            title = stringResource(R.string.settings_transfer_export_dialog_title),
            password = transferUiState.passwords.exportPassword,
            confirmLabel = stringResource(R.string.settings_transfer_export_confirm),
            onPasswordChange = viewModel::setTransferExportPassword,
            onConfirm = {
                showTransferExportPasswordDialog = false
                viewModel.startTransferExport()
            },
            onDismiss = {
                showTransferExportPasswordDialog = false
                viewModel.clearTransferExportPassword()
            },
        )
    }

    if (showTransferImportPasswordDialog) {
        TransferPasswordDialog(
            title = stringResource(R.string.settings_transfer_import_dialog_title),
            password = transferUiState.passwords.importPassword,
            supportingText = pendingTransferImportFile?.name,
            confirmLabel = stringResource(R.string.settings_transfer_import_confirm),
            onPasswordChange = viewModel::setTransferImportPassword,
            onConfirm = {
                val importFile = pendingTransferImportFile ?: return@TransferPasswordDialog
                showTransferImportPasswordDialog = false
                viewModel.requestTransferImport(importFile)
            },
            onDismiss = {
                showTransferImportPasswordDialog = false
                pendingTransferImportFile = null
                viewModel.clearTransferImportPassword()
            },
        )
    }

    if (transferUiState.overwriteConfirmation.isRequired) {
        AlertDialog(
            onDismissRequest = {
                pendingTransferImportFile = null
                viewModel.cancelTransferImportOverwriteConfirmation()
                viewModel.clearTransferImportPassword()
            },
            shape = RoundedCornerShape(24.dp),
            title = { Text(stringResource(R.string.settings_transfer_overwrite_title)) },
            text = {
                Text(
                    text = stringResource(R.string.settings_transfer_overwrite_message),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmTransferImportOverwrite() }) {
                    Text(stringResource(R.string.settings_transfer_import_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingTransferImportFile = null
                        viewModel.cancelTransferImportOverwriteConfirmation()
                        viewModel.clearTransferImportPassword()
                    },
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (transferUiState.versionMismatchConfirmation.isRequired) {
        AlertDialog(
            onDismissRequest = {
                pendingTransferImportFile = null
                viewModel.cancelTransferImportVersionMismatchConfirmation()
                viewModel.clearTransferImportPassword()
            },
            shape = RoundedCornerShape(24.dp),
            title = { Text(stringResource(R.string.settings_transfer_version_mismatch_title)) },
            text = {
                Text(
                    text = stringResource(R.string.settings_transfer_version_mismatch_message),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmTransferImportVersionMismatch() }) {
                    Text(stringResource(R.string.settings_transfer_version_mismatch_yes))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingTransferImportFile = null
                        viewModel.cancelTransferImportVersionMismatchConfirmation()
                        viewModel.clearTransferImportPassword()
                    },
                ) {
                    Text(stringResource(R.string.settings_transfer_version_mismatch_no))
                }
            },
        )
    }

    when (transferUiState.exportAction.phase) {
        SettingsViewModel.TransferActionPhase.IN_PROGRESS -> {
            TransferStatusDialog(
                title = stringResource(R.string.settings_transfer_export_title),
                message = stringResource(R.string.settings_transfer_progress_export),
            )
        }

        SettingsViewModel.TransferActionPhase.SUCCESS -> {
            AlertDialog(
                onDismissRequest = { viewModel.clearTransferExportActionState() },
                shape = RoundedCornerShape(24.dp),
                title = { Text(stringResource(R.string.settings_transfer_success_title)) },
                text = {
                    Text(
                        text = transferUiState.exportAction.artifactPath
                            ?: stringResource(R.string.settings_transfer_export_desc),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val path = transferUiState.exportAction.artifactPath
                            if (path != null) {
                                shareTransferArtifact(context, File(path))
                            }
                        },
                    ) {
                        Text(stringResource(R.string.settings_transfer_share))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.clearTransferExportActionState() }) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
            )
        }

        SettingsViewModel.TransferActionPhase.ERROR -> {
            AlertDialog(
                onDismissRequest = { viewModel.clearTransferExportActionState() },
                shape = RoundedCornerShape(24.dp),
                title = { Text(stringResource(R.string.dashboard_status_error)) },
                text = {
                    Text(
                        text = transferUiState.exportAction.message
                            ?: stringResource(R.string.settings_transfer_export_desc),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.clearTransferExportActionState() }) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
            )
        }

        else -> Unit
    }

    when (transferUiState.importAction.phase) {
        SettingsViewModel.TransferActionPhase.IN_PROGRESS -> {
            TransferStatusDialog(
                title = stringResource(R.string.settings_transfer_import_title),
                message = stringResource(R.string.settings_transfer_progress_import),
            )
        }

        SettingsViewModel.TransferActionPhase.SUCCESS -> {
            AlertDialog(
                onDismissRequest = {
                    pendingTransferImportFile = null
                    viewModel.clearTransferImportActionState()
                },
                shape = RoundedCornerShape(24.dp),
                title = { Text(stringResource(R.string.settings_transfer_success_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.settings_transfer_import_success),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingTransferImportFile = null
                            viewModel.clearTransferImportActionState()
                        },
                    ) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
            )
        }

        SettingsViewModel.TransferActionPhase.ERROR -> {
            val isTransientRuntimeFailure =
                transferUiState.importAction.failureReason == SettingsViewModel.TransferFailureUiReason.TRANSIENT_RUNTIME
            AlertDialog(
                onDismissRequest = {
                    pendingTransferImportFile = null
                    viewModel.clearTransferImportActionState()
                },
                shape = RoundedCornerShape(24.dp),
                title = {
                    Text(
                        if (isTransientRuntimeFailure) {
                            stringResource(R.string.settings_transfer_success_title)
                        } else {
                            stringResource(R.string.dashboard_status_error)
                        },
                    )
                },
                text = {
                    Text(
                        text = transferUiState.importAction.message
                            ?: stringResource(R.string.settings_transfer_import_desc),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingTransferImportFile = null
                            viewModel.clearTransferImportActionState()
                        },
                    ) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
            )
        }

        else -> Unit
    }

    if (doctorFixResult != null) {
        AlertDialog(
            onDismissRequest = { viewModel.consumeDoctorFixResult() },
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    if (doctorFixResult?.success == true) {
                        stringResource(R.string.settings_openclaw_doctor_fix_success)
                    } else {
                        stringResource(R.string.settings_openclaw_doctor_fix_failed)
                    },
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = doctorFixResult?.output.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.consumeDoctorFixResult() }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    if (openClawExtensionPruneResult != null) {
        AlertDialog(
            onDismissRequest = { viewModel.consumeOpenClawExtensionPruneResult() },
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    if (openClawExtensionPruneResult?.success == true) {
                        stringResource(R.string.settings_openclaw_extension_prune_done)
                    } else {
                        stringResource(R.string.settings_openclaw_extension_prune_failed)
                    },
                )
            },
            text = {
                Text(
                    text = openClawExtensionPruneResult?.output.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.consumeOpenClawExtensionPruneResult() }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    if (isOpenClawExtensionPruneRunning) {
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
            ),
        ) {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Text(
                        text = stringResource(R.string.settings_openclaw_extension_prune_running),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }

    if (recoveryInstallResult != null) {
        AlertDialog(
            onDismissRequest = { viewModel.consumeRecoveryInstallResult() },
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    if (recoveryInstallResult?.success == true) {
                        stringResource(R.string.dashboard_update_recovery_done)
                    } else {
                        stringResource(R.string.dashboard_update_recovery_failed)
                    },
                )
            },
            text = {
                Text(
                    text = recoveryInstallResult?.output.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.consumeRecoveryInstallResult() }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    if (openClawUpdateResult != null && !showScopedRecoveryConfirmDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.consumeOpenClawUpdateResult() },
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    if (openClawUpdateResult?.success == true) {
                        stringResource(R.string.dashboard_update_action_done)
                    } else {
                        stringResource(R.string.dashboard_update_action_failed)
                    },
                )
            },
            text = {
                Text(
                    text = openClawUpdateResult?.output.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (openClawUpdateResult?.canRequestScopedRecovery == true) {
                        showScopedRecoveryConfirmDialog = true
                    } else {
                        viewModel.consumeOpenClawUpdateResult()
                    }
                }) {
                    Text(stringResource(
                        if (openClawUpdateResult?.canRequestScopedRecovery == true) {
                            R.string.openclaw_scoped_recovery_action
                        } else {
                            android.R.string.ok
                        },
                    ))
                }
            },
            dismissButton = {
                if (openClawUpdateResult?.canRequestScopedRecovery == true) {
                    TextButton(onClick = { viewModel.consumeOpenClawUpdateResult() }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            },
        )
    }

    if (isRecoveryInstallRunning || isOpenClawUpdateRunning) {
        RecoveryInstallProgressDialog(
            isRecoveryInstallRunning = isRecoveryInstallRunning,
            isOpenClawUpdateRunning = isOpenClawUpdateRunning,
            progress = setupState.progress,
            stepLabel = stringResource(setupState.currentStep.displayNameRes),
            isProgressIndeterminate = setupState.currentStep.isProgressIndeterminate,
        )
    }

    if (showRecoveryInstallConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRecoveryInstallConfirmDialog = false },
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(stringResource(R.string.dashboard_update_action_recover))
            },
            text = {
                Text(
                    text = stringResource(R.string.settings_recovery_install_confirm_message),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRecoveryInstallConfirmDialog = false
                        viewModel.runRecoveryInstall()
                    },
                ) {
                    Text(stringResource(R.string.dashboard_update_action_recover))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRecoveryInstallConfirmDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

}

@Composable
private fun RecoveryInstallProgressDialog(
    isRecoveryInstallRunning: Boolean,
    isOpenClawUpdateRunning: Boolean,
    progress: Float,
    stepLabel: String,
    isProgressIndeterminate: Boolean,
) {
    val titleText = when {
        isOpenClawUpdateRunning -> stringResource(R.string.settings_openclaw_update_action)
        else -> stringResource(R.string.dashboard_update_action_recover)
    }
    val statusText = when {
        isOpenClawUpdateRunning -> null
        else -> stringResource(R.string.settings_openclaw_doctor_fix_running)
    }
    val descriptionText = when {
        isOpenClawUpdateRunning -> stringResource(R.string.settings_openclaw_update_running)
        else -> stringResource(R.string.settings_recovery_install_confirm_message)
    }

    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(28.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(54.dp))
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    if (statusText != null) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = descriptionText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val progressModifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                    if (isProgressIndeterminate) {
                        LinearProgressIndicator(modifier = progressModifier)
                    } else {
                        LinearProgressIndicator(
                            progress = { progress.coerceIn(0f, 1f) },
                            modifier = progressModifier,
                        )
                    }
                    Text(
                        text = if (isProgressIndeterminate) {
                            stepLabel
                        } else {
                            "${(progress.coerceIn(0f, 1f) * 100).toInt()}% · $stepLabel"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

// ── Reusable Components ──

internal fun resolveApiKeyDialogModelId(
    provider: String,
    openAiCompatibleModelId: String,
    ollamaModelId: String,
    selectedModel: String,
): String {
    return when (provider) {
        "openai-compatible" -> openAiCompatibleModelId.removePrefix("openai-compatible/")
        "ollama", "ollama-cloud" -> ollamaModelId.removePrefix("ollama/").removePrefix("ollama-cloud/")
        else -> selectedModel
    }
}

internal fun shouldActivateCustomProviderApiSave(
    dialogProvider: String,
    globalPrimaryProvider: String,
): Boolean {
    return dialogProvider == globalPrimaryProvider &&
        (dialogProvider == "openai-compatible" || dialogProvider == "ollama")
}

internal fun customProviderBaseUrl(
    provider: String,
    openAiCompatibleBaseUrl: String,
    ollamaBaseUrl: String,
): String {
    return when (provider) {
        "openai-compatible" -> openAiCompatibleBaseUrl
        "ollama" -> ollamaBaseUrl
        else -> ""
    }
}

internal fun canSaveApiKeyDialog(
    provider: String,
    apiKey: String,
    baseUrl: String,
    modelId: String = "",
): Boolean {
    return when (provider) {
        "openai-compatible" -> {
            baseUrl.isNotBlank() &&
                modelId.isNotBlank() &&
                (
                    apiKey.isNotBlank() ||
                        PreferencesManager.isKnownKeylessOpenAiCompatibleBaseUrl(baseUrl)
                )
        }
        "ollama" -> baseUrl.isNotBlank()
        else -> apiKey.isNotBlank()
    }
}

internal data class ApiKeyRowState(
    val value: String,
    val isError: Boolean,
)

internal fun resolveApiKeyRowState(
    provider: String,
    apiKey: String,
    baseUrl: String,
    configuredLabel: String,
    notConfiguredLabel: String,
    notRequiredLabel: String,
): ApiKeyRowState {
    val trimmedProvider = provider.trim().lowercase(Locale.US)
    val trimmedApiKey = apiKey.trim()
    val isKeylessCompat =
        trimmedProvider == "openai-compatible" &&
            trimmedApiKey.isBlank() &&
            PreferencesManager.isKnownKeylessOpenAiCompatibleBaseUrl(baseUrl)
    val isKeylessOllama = trimmedProvider == "ollama" && trimmedApiKey.isBlank()
    return when {
        trimmedApiKey.isNotBlank() ->
            ApiKeyRowState(
                value = "$configuredLabel (${trimmedApiKey.take(8)}...)",
                isError = false,
            )

        isKeylessCompat ->
            ApiKeyRowState(
                value = notRequiredLabel,
                isError = false,
            )

        isKeylessOllama ->
            ApiKeyRowState(
                value = notRequiredLabel,
                isError = false,
            )

        else ->
            ApiKeyRowState(
                value = notConfiguredLabel,
                isError = true,
            )
    }
}

internal fun formatCanonicalSelectedModelId(
    provider: String,
    modelId: String,
): String {
    val canonicalProvider = canonicalSettingsProviderId(provider)
    val trimmedModelId = modelId.trim()
    if (trimmedModelId.isBlank()) return ""
    return when (canonicalProvider) {
        "openai" -> PreferencesManager.canonicalizeModelId("openai", trimmedModelId)
        "openai-compatible" -> trimmedModelId.removePrefix("openai-compatible/").trim()
        "ollama", "ollama-cloud" ->
            trimmedModelId.removePrefix("ollama/").removePrefix("ollama-cloud/").trim()
        else -> trimmedModelId
    }
}

internal fun formatSelectedModelLabel(
    provider: String,
    modelId: String,
): String {
    val canonicalProvider = canonicalSettingsProviderId(provider)
    val canonicalModelId = formatCanonicalSelectedModelId(canonicalProvider, modelId)
    return when (canonicalProvider) {
        "openrouter" -> canonicalModelId.removePrefix("openrouter/")
        "anthropic" -> canonicalModelId.removePrefix("anthropic/")
        "openai" -> canonicalModelId
        "github-copilot" -> canonicalModelId.removePrefix("github-copilot/")
        "google" -> canonicalModelId.removePrefix("google/")
        "zai" -> canonicalModelId.removePrefix("zai/")
        "kimi-coding" -> canonicalModelId.removePrefix("kimi-coding/")
        "minimax" -> canonicalModelId.removePrefix("minimax/")
        "ollama", "ollama-cloud" ->
            canonicalModelId.removePrefix("ollama/").removePrefix("ollama-cloud/")
        else -> canonicalModelId
    }
}

private fun copyTransferUriToCache(context: android.content.Context, uri: Uri): File? {
    return runCatching {
        val metadata = readTransferImportMetadata(context, uri)
        if (!isValidTransferImportCandidate(metadata)) {
            return null
        }
        val targetDir = context.cacheDir.resolve("shared").apply { mkdirs() }
        val targetFile = targetDir.resolve("imported-transfer.atf")
        context.contentResolver.openInputStream(uri)?.use { input ->
            targetFile.outputStream().use { output ->
                copyTransferStreamWithLimit(input, output)
            }
        } ?: return null
        targetFile
    }.getOrNull()
}

internal data class TransferImportMetadata(
    val displayName: String?,
    val sizeBytes: Long?,
)

private const val MAX_TRANSFER_IMPORT_BYTES = TransferSizeLimits.MAX_TRANSFER_PAYLOAD_BYTES

private fun readTransferImportMetadata(context: android.content.Context, uri: Uri): TransferImportMetadata {
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return runCatching {
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                TransferImportMetadata(
                    displayName = if (nameIndex >= 0) cursor.getString(nameIndex) else null,
                    sizeBytes = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null,
                )
            } else {
                TransferImportMetadata(displayName = null, sizeBytes = null)
            }
        } ?: TransferImportMetadata(displayName = null, sizeBytes = null)
    }.getOrDefault(TransferImportMetadata(displayName = null, sizeBytes = null))
}

internal fun isValidTransferImportCandidate(metadata: TransferImportMetadata): Boolean {
    val sizeBytes = metadata.sizeBytes
    if (sizeBytes != null && (sizeBytes <= 0L || sizeBytes > MAX_TRANSFER_IMPORT_BYTES)) {
        return false
    }
    val displayName = metadata.displayName?.trim().orEmpty()
    if (displayName.isBlank()) {
        return true
    }
    return displayName.lowercase(Locale.US).endsWith(".transfer")
}

internal fun copyTransferStreamWithLimit(
    input: InputStream,
    output: OutputStream,
    maxBytes: Long = MAX_TRANSFER_IMPORT_BYTES,
) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var totalBytes = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        totalBytes += read
        if (totalBytes > maxBytes) {
            throw IllegalArgumentException("Transfer file is too large")
        }
        output.write(buffer, 0, read)
    }
}

private fun shareTransferArtifact(context: android.content.Context, artifactFile: File) {
    runCatching {
        val shareDir = context.cacheDir.resolve("shared").apply { mkdirs() }
        val sharedFile = shareDir.resolve(artifactFile.name)
        artifactFile.copyTo(sharedFile, overwrite = true)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", sharedFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.settings_transfer_share)))
    }.onFailure {
        Toast.makeText(context, context.getString(R.string.settings_transfer_share_failed), Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun TransferStatusDialog(
    title: String,
    message: String,
) {
    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(42.dp))
                Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TransferPasswordDialog(
    title: String,
    password: String,
    confirmLabel: String,
    supportingText: String? = null,
    onPasswordChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var passwordVisible by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                supportingText?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = onPasswordChange,
                    label = { Text(stringResource(R.string.settings_transfer_password_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = null,
                            )
                        }
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = password.isNotBlank()) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
private fun SectionHeader(
    title: String,
    icon: ImageVector,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 4.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun SettingToggle(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    indent: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(
                start = if (indent) 36.dp else 20.dp,
                end = 20.dp,
                top = 14.dp,
                bottom = 14.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SettingClickableRow(
    title: String,
    value: String,
    onClick: () -> Unit,
    valueColor: androidx.compose.ui.graphics.Color? = null,
    indent: Boolean = false,
    enabled: Boolean = true,
    valueMaxLines: Int = 1,
) {
    val titleColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
    }
    val resolvedValueColor = (valueColor ?: MaterialTheme.colorScheme.onSurfaceVariant).let { color ->
        if (enabled) color else color.copy(alpha = 0.5f)
    }
    val arrowColor = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(
                start = if (indent) 36.dp else 20.dp,
                end = 20.dp,
                top = 14.dp,
                bottom = 14.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = if (indent) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
                color = titleColor,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = resolvedValueColor,
                maxLines = valueMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = arrowColor,
            modifier = Modifier.size(20.dp),
        )
    }
}

@StringRes
internal fun openAiConnectionModeTitle(mode: OpenAiConnectionMode): Int = when (mode) {
    OpenAiConnectionMode.CODEX_SUBSCRIPTION -> R.string.settings_openai_codex_subscription
    OpenAiConnectionMode.PLATFORM_API_KEY -> R.string.settings_openai_platform_api_key
}

@StringRes
internal fun openAiConnectionModeDescription(mode: OpenAiConnectionMode): Int = when (mode) {
    OpenAiConnectionMode.CODEX_SUBSCRIPTION -> R.string.settings_openai_codex_subscription_desc
    OpenAiConnectionMode.PLATFORM_API_KEY -> R.string.settings_openai_platform_api_key_desc
}

internal fun shouldUseApiKeyDialog(provider: String): Boolean {
    return canonicalSettingsProviderId(provider) != "github-copilot"
}

@Composable
private fun BugReportDialog(
    state: SettingsViewModel.BugReportUiState,
    onDismiss: () -> Unit,
    onConsentChanged: (Boolean) -> Unit,
    onGenerate: () -> Unit,
    onSend: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(stringResource(R.string.bug_report_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.bug_report_included),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.bug_report_included_session_errors, state.preview.sessionErrorCount),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(
                        R.string.bug_report_included_gateway_process,
                        stringResource(
                            if (state.preview.hasGatewayError || state.preview.hasProcessError) {
                                R.string.bug_report_presence_present
                            } else {
                                R.string.bug_report_presence_none
                            }
                        ),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(R.string.bug_report_included_app_device_metadata),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(R.string.bug_report_included_gateway_logs, state.preview.gatewayLogCount),
                    style = MaterialTheme.typography.bodySmall,
                )

                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.bug_report_excluded),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.bug_report_excluded_conversation),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = stringResource(R.string.bug_report_excluded_content_preview),
                    style = MaterialTheme.typography.bodySmall,
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onConsentChanged(!state.hasConsent) }
                        .padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = state.hasConsent,
                        onCheckedChange = { onConsentChanged(it) },
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.bug_report_consent_checkbox),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                if (state.isGenerating) {
                    Text(
                        text = stringResource(R.string.bug_report_generating),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                state.artifactInfo?.let { artifact ->
                    Text(
                        text = stringResource(
                            R.string.bug_report_generated,
                            artifact.fileName,
                            formatFileSize(artifact.sizeBytes),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                state.generationErrorMessage?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.artifact != null) {
                    TextButton(
                        onClick = onSend,
                        enabled = !state.isGenerating,
                    ) {
                        Text(stringResource(R.string.bug_report_send_email))
                    }
                }
                TextButton(
                    onClick = onGenerate,
                    enabled = state.hasConsent && !state.isGenerating,
                ) {
                    Text(stringResource(R.string.bug_report_generate_action))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !state.isGenerating,
            ) {
                Text(stringResource(R.string.bug_report_close))
            }
        },
    )
}

internal fun formatExecutionRuntimeLabel(
    runtime: String,
    prorootLabel: String,
    prootLabel: String,
): String {
    return when (ExecutionRuntime.fromStorageValue(runtime)) {
        ExecutionRuntime.PROOT -> prootLabel
        ExecutionRuntime.PROROOT -> prorootLabel
    }
}

private fun formatFileSize(sizeBytes: Long): String {
    if (sizeBytes < 1024) return "$sizeBytes B"
    if (sizeBytes < 1024 * 1024) {
        val kb = sizeBytes / 1024.0
        return String.format("%.1f KB", kb)
    }
    val mb = sizeBytes / (1024.0 * 1024.0)
    return String.format("%.2f MB", mb)
}
