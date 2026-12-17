// Ported/adapted from NousResearch/hermes-agent hermes_cli/main.py & ui-tui/
// Upstream commit: e84079c39520fd83a678a41cbeaab2c01dc4c114
package com.example.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.bridge.TermuxBridgeClient
import com.example.data.room.AppDatabase
import com.example.data.room.entity.SettingEntity
import com.example.data.tools.RoleScopedToolExecutor
import com.example.domain.engine.CommandTerminalEngine
import com.example.domain.engine.RemoteBridgeBackend
import com.example.domain.engine.RemoteBridgeDriver
import com.example.domain.engine.SafetyMode
import com.example.domain.engine.SafetyPolicy
import com.example.domain.engine.TerminalMode
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class TerminalHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val command: String,
    val mode: TerminalMode,
    val output: String,
    val success: Boolean,
    val durationMs: Long,
    val timestampMs: Long = System.currentTimeMillis()
)

data class TerminalUiState(
    val selectedMode: TerminalMode = TerminalMode.LOCAL,
    val commandInput: String = "",
    val workdirInput: String = "",
    val isRunning: Boolean = false,
    val termuxEnabled: Boolean = false,
    val termuxInstalled: Boolean = false,
    val bridgeUrl: String = TermuxBridgeClient.DEFAULT_BRIDGE_URL,
    val safetyMode: SafetyMode = SafetyMode.AUTO,
    val remoteDriver: RemoteBridgeDriver = RemoteBridgeDriver.HERMES_HTTP,
    val remoteEndpoint: String = "",
    val sshTarget: String = "",
    val sidecarSetupOutput: String? = null,
    val mountedFolderNames: List<String> = emptyList(),
    val entries: List<TerminalHistoryEntry> = emptyList()
)

class TerminalViewModel(
    private val database: AppDatabase,
    private val terminalEngine: CommandTerminalEngine,
    private val termuxBridgeClient: TermuxBridgeClient,
    private val safetyPolicy: SafetyPolicy? = null
) : ViewModel() {

    private val modeFlow = MutableStateFlow(TerminalMode.LOCAL)
    private val commandInputFlow = MutableStateFlow("")
    private val workdirInputFlow = MutableStateFlow("")
    private val isRunningFlow = MutableStateFlow(false)
    private val entriesFlow = MutableStateFlow<List<TerminalHistoryEntry>>(emptyList())
    private val sidecarOutputFlow = MutableStateFlow<String?>(null)

    private val _events = MutableSharedFlow<String>()
    val events = _events.asSharedFlow()

    val uiState: StateFlow<TerminalUiState> = combine(
        modeFlow,
        commandInputFlow,
        workdirInputFlow,
        isRunningFlow,
        entriesFlow,
        database.storageDao().observeSetting(RoleScopedToolExecutor.KEY_TERMUX_ENABLED),
        database.storageDao().observeSetting(TermuxBridgeClient.KEY_BRIDGE_URL),
        database.hermesDao().observeMountedFolders(),
        database.storageDao().observeSetting(SafetyPolicy.KEY_GLOBAL_SAFETY_MODE),
        database.storageDao().observeSetting(RemoteBridgeBackend.KEY_REMOTE_DRIVER),
        database.storageDao().observeSetting(RemoteBridgeBackend.KEY_REMOTE_ENDPOINT),
        database.storageDao().observeSetting(RemoteBridgeBackend.KEY_SSH_TARGET),
        sidecarOutputFlow
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val entries = values[4] as List<TerminalHistoryEntry>
        val termuxEnabledRaw = values[5] as String?
        val bridgeUrlRaw = values[6] as String?
        @Suppress("UNCHECKED_CAST")
        val mountedFolders = values[7] as List<com.example.data.room.entity.MountedFolderEntity>
        val safetyModeRaw = values[8] as String?
        val remoteDriverRaw = values[9] as String?
        val remoteEndpointRaw = values[10] as String?
        val sshTargetRaw = values[11] as String?
        val sidecarOutput = values[12] as String?

        TerminalUiState(
            selectedMode = values[0] as TerminalMode,
            commandInput = values[1] as String,
            workdirInput = values[2] as String,
            isRunning = values[3] as Boolean,
            termuxEnabled = termuxEnabledRaw == "true",
            termuxInstalled = termuxBridgeClient.isTermuxInstalled(),
            bridgeUrl = bridgeUrlRaw?.ifBlank { null } ?: TermuxBridgeClient.DEFAULT_BRIDGE_URL,
            safetyMode = SafetyMode.fromString(safetyModeRaw),
            remoteDriver = runCatching { RemoteBridgeDriver.valueOf(remoteDriverRaw.orEmpty()) }
                .getOrDefault(RemoteBridgeDriver.HERMES_HTTP),
            remoteEndpoint = remoteEndpointRaw.orEmpty(),
            sshTarget = sshTargetRaw.orEmpty(),
            sidecarSetupOutput = sidecarOutput,
            mountedFolderNames = mountedFolders.map { it.label },
            entries = entries
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TerminalUiState(
            termuxInstalled = termuxBridgeClient.isTermuxInstalled()
        )
    )

    fun selectMode(mode: TerminalMode) {
        modeFlow.value = mode
    }

    fun setCommandInput(text: String) {
        commandInputFlow.value = text
    }

    fun setWorkdirInput(text: String) {
        workdirInputFlow.value = text
    }

    fun insertQuickCommand(cmd: String) {
        commandInputFlow.value = cmd
    }

    fun enableTermuxExecution() {
        viewModelScope.launch {
            database.storageDao().putSetting(
                SettingEntity(RoleScopedToolExecutor.KEY_TERMUX_ENABLED, "true")
            )
            _events.emit("Termux & Bridge command execution enabled.")
        }
    }

    fun setSafetyMode(mode: SafetyMode) {
        viewModelScope.launch {
            if (safetyPolicy != null) {
                safetyPolicy.setGlobalMode(mode)
            } else {
                database.storageDao().putSetting(SettingEntity(SafetyPolicy.KEY_GLOBAL_SAFETY_MODE, mode.name))
            }
            _events.emit("Safety mode updated to ${mode.name}.")
        }
    }

    fun setupTermuxSidecar() {
        viewModelScope.launch {
            isRunningFlow.value = true
            val res = termuxBridgeClient.oneTapSetupTermuxSidecar()
            val text = res.getOrElse { it.message ?: "Sidecar setup failed" }
            sidecarOutputFlow.value = text
            isRunningFlow.value = false
            _events.emit(if (res.isSuccess) "Termux Sidecar setup prepared." else text.take(120))
        }
    }

    fun saveRemoteBridgeSettings(
        driver: RemoteBridgeDriver,
        endpoint: String,
        sshTarget: String
    ) {
        viewModelScope.launch {
            database.storageDao().putSetting(SettingEntity(RemoteBridgeBackend.KEY_REMOTE_DRIVER, driver.name))
            database.storageDao().putSetting(SettingEntity(RemoteBridgeBackend.KEY_REMOTE_ENDPOINT, endpoint.trim()))
            database.storageDao().putSetting(SettingEntity(RemoteBridgeBackend.KEY_SSH_TARGET, sshTarget.trim()))
            _events.emit("Saved Remote Bridge configuration (${driver.name}).")
        }
    }

    fun clearHistory() {
        entriesFlow.value = emptyList()
    }

    fun runCommand(overrideCommand: String? = null) {
        val raw = (overrideCommand ?: commandInputFlow.value).trim()
        if (raw.isBlank() || isRunningFlow.value) return
        if (raw.equals("clear", ignoreCase = true) && modeFlow.value == TerminalMode.LOCAL) {
            entriesFlow.value = emptyList()
            commandInputFlow.value = ""
            return
        }
        val activeMode = modeFlow.value
        val activeWorkdir = workdirInputFlow.value.trim().takeIf { it.isNotBlank() }

        viewModelScope.launch {
            isRunningFlow.value = true
            if (overrideCommand == null) {
                commandInputFlow.value = ""
            }
            val res = terminalEngine.execute(
                rawCommand = raw,
                mode = activeMode,
                workdir = activeWorkdir
            )
            val entry = TerminalHistoryEntry(
                command = res.command,
                mode = res.mode,
                output = res.output,
                success = res.success,
                durationMs = res.durationMs
            )
            entriesFlow.value = entriesFlow.value + entry
            isRunningFlow.value = false
        }
    }
}
