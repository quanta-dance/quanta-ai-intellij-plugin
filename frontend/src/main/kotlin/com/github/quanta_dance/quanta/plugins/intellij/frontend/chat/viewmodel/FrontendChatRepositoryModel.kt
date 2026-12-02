// SPDX-License-Identifier: GPL-3.0-only
// Copyright (c) 2025 Aleksandr Nekrasov (Quanta-Dance)

package com.github.quanta_dance.quanta.plugins.intellij.frontend.chat.viewmodel

import com.github.quanta_dance.quanta.plugins.intellij.frontend.rpc.FrontendSettingsRpcService
import com.github.quanta_dance.quanta.plugins.intellij.frontend.rpc.rpcProjectPath
import com.github.quanta_dance.quanta.plugins.intellij.frontend.settings.FrontendMcpConfigService
import com.github.quanta_dance.quanta.plugins.intellij.frontend.settings.FrontendQuantaSettingsState
import com.github.quanta_dance.quanta.plugins.intellij.frontend.settings.toDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.contracts.ChatMessage
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.ChatRepositoryRpcApi
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.QuantaBackendApi
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.AcpAgentDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.AgentInfoDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.ChatPlanStatusDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.ChatSessionDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.CollaborationParticipantDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.DelegatedTaskDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.DelegatedTaskStatusDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.LocalQuantaAcpSessionDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.McpServerStatusDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.toChatMessage
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.Service.Level
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Frontend-side view model adapter over the split-mode RPC layer.
 *
 * It keeps frontend state flows refreshed from backend snapshot RPC calls so the UI can stay
 * reactive without depending on Fleet RPC stream descriptors that fail plugin verification.
 */
@Service(Level.PROJECT)
class FrontendChatRepositoryModel(
    private val project: Project,
    private val coroutineScope: CoroutineScope,
) : ChatRepositoryApi {
    private val logger = thisLogger()

    companion object {
        private const val ACTIVE_POLL_INTERVAL_MS = 1_500L
        private const val IDLE_POLL_INTERVAL_MS = 15_000L

        fun getInstance(project: Project): FrontendChatRepositoryModel = project.getService(FrontendChatRepositoryModel::class.java)
    }

    private val _messagesFlow = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messagesFlow: StateFlow<List<ChatMessage>> = _messagesFlow.asStateFlow()

    private val _sessionsFlow = MutableStateFlow<List<ChatSessionDto>>(emptyList())
    override val sessionsFlow: StateFlow<List<ChatSessionDto>> = _sessionsFlow.asStateFlow()

    private val _planStatusFlow = MutableStateFlow(ChatPlanStatusDto())
    override val planStatusFlow: StateFlow<ChatPlanStatusDto> = _planStatusFlow.asStateFlow()

    private val _agentsFlow = MutableStateFlow<List<AgentInfoDto>>(emptyList())
    override val agentsFlow: StateFlow<List<AgentInfoDto>> = _agentsFlow.asStateFlow()

    private val _collaborationParticipantsFlow = MutableStateFlow<List<CollaborationParticipantDto>>(emptyList())
    override val collaborationParticipantsFlow: StateFlow<List<CollaborationParticipantDto>> =
        _collaborationParticipantsFlow.asStateFlow()

    private val _acpAgentsFlow = MutableStateFlow<List<AcpAgentDto>>(emptyList())
    override val acpAgentsFlow: StateFlow<List<AcpAgentDto>> = _acpAgentsFlow.asStateFlow()

    private val _acpDiscoveryLoadingFlow = MutableStateFlow(false)
    override val acpDiscoveryLoadingFlow: StateFlow<Boolean> = _acpDiscoveryLoadingFlow.asStateFlow()

    private val _allowedAcpAgentIdsFlow = MutableStateFlow<Set<String>>(emptySet())
    override val allowedAcpAgentIdsFlow: StateFlow<Set<String>> = _allowedAcpAgentIdsFlow.asStateFlow()

    private val _mcpServersFlow = MutableStateFlow<List<McpServerStatusDto>>(emptyList())
    override val mcpServersFlow: StateFlow<List<McpServerStatusDto>> = _mcpServersFlow.asStateFlow()

    private val _mcpConfigurationLoadingFlow = MutableStateFlow(true)
    override val mcpConfigurationLoadingFlow: StateFlow<Boolean> = _mcpConfigurationLoadingFlow.asStateFlow()

    private val _mcpConfigurationErrorFlow = MutableStateFlow<String?>(null)
    override val mcpConfigurationErrorFlow: StateFlow<String?> = _mcpConfigurationErrorFlow.asStateFlow()

    /** True when an IDE notification requests that the MCP tools dialog be opened. */
    val openMcpToolsDialogFlow = MutableStateFlow(false)

    private val _delegatedTasksFlow = MutableStateFlow<List<DelegatedTaskDto>>(emptyList())
    override val delegatedTasksFlow: StateFlow<List<DelegatedTaskDto>> = _delegatedTasksFlow.asStateFlow()

    private val _quantaAcpInviteFlow = MutableStateFlow<String?>(null)
    override val quantaAcpInviteFlow: StateFlow<String?> = _quantaAcpInviteFlow.asStateFlow()

    private val _availableLocalQuantaAcpSessionsFlow = MutableStateFlow<List<LocalQuantaAcpSessionDto>>(emptyList())
    override val availableLocalQuantaAcpSessionsFlow: StateFlow<List<LocalQuantaAcpSessionDto>> =
        _availableLocalQuantaAcpSessionsFlow.asStateFlow()

    private val acpDiscoveryMutex = Mutex()
    private val stateRefreshMutex = Mutex()
    private var lastMessageRevision: Long? = null
    private var lastSessionRevision: Long? = null
    private var lastPlanRevision: Long? = null
    private val toolWindowVisibleFlow = MutableStateFlow(true)
    private val agenticTeamDialogVisibleFlow = MutableStateFlow(false)
    private val mcpToolsDialogVisibleFlow = MutableStateFlow(false)

    init {
        coroutineScope.launch {
            initializeCurrentChat()
            launch { refreshAllowedAcpAgentsIfNeeded() }
            pollCurrentState()
        }
    }

    /** Synchronizes the backend and restores the active chat's persisted state after IDE startup. */
    private suspend fun initializeCurrentChat() {
        runCatching { syncSettingsToBackend() }
            .onFailure { error ->
                logger.warn(
                    "Failed to synchronize settings before restoring ACP availability",
                    error,
                )
            }
        refreshCurrentState()
    }

    private suspend fun refreshCurrentState() = stateRefreshMutex.withLock { refreshCurrentStateLocked() }

    private suspend fun refreshCurrentStateLocked() {
        val chatApi =
            runCatching { ChatRepositoryRpcApi.getInstance() }
                .getOrElse { error ->
                    logger.warn("Failed to resolve chat RPC API", error)
                    return
                }
        val backendApi =
            runCatching { QuantaBackendApi.getInstance() }
                .getOrElse { error ->
                    logger.warn("Failed to resolve backend RPC API", error)
                    return
                }
        val projectPath = project.rpcProjectPath()
        val refreshTargets =
            ChatStateRefreshTargets.forUi(
                agenticEnabled = FrontendQuantaSettingsState.instance.state.agenticEnabled ?: true,
                agenticTeamDialogVisible = agenticTeamDialogVisibleFlow.value,
                mcpToolsDialogVisible = mcpToolsDialogVisibleFlow.value,
            )

        refreshMessages(chatApi, projectPath)
        refreshSessionState(chatApi, projectPath)
        runCatching {
            openMcpToolsDialogFlow.value = backendApi.consumeMcpToolsDialogRequest(projectPath)
        }.onFailure { error ->
            logger.warn("Failed to consume MCP tools dialog request from backend", error)
        }
        if (refreshTargets.mcpStatus) {
            refreshMcpServerStatuses(backendApi, projectPath)
        }
        refreshPlanStatus(backendApi, projectPath)
        if (refreshTargets.agenticState) {
            runCatching {
                _agentsFlow.value = backendApi.getCurrentAgents(projectPath)
                _collaborationParticipantsFlow.value = backendApi.getCollaborationParticipants(projectPath)
            }.onFailure { error ->
                logger.warn("Failed to refresh current collaboration roster from backend", error)
            }
            runCatching {
                _delegatedTasksFlow.value = backendApi.getCurrentDelegatedTasks(projectPath)
            }.onFailure { error ->
                logger.warn("Failed to refresh current delegated tasks from backend", error)
            }
        }
    }

    /** Prevents periodic snapshot polling while the Compose tool window is hidden. */
    fun setToolWindowVisible(visible: Boolean) {
        toolWindowVisibleFlow.value = visible
    }

    /** Fetches agent/team state only while agentic UI consumes it. */
    override suspend fun setAgenticTeamDialogVisible(visible: Boolean) {
        agenticTeamDialogVisibleFlow.value = visible
        if (visible) refreshCurrentState()
    }

    /** Fetches detailed MCP status only while the MCP tools dialog consumes it. */
    override suspend fun setMcpToolsDialogVisible(visible: Boolean) {
        mcpToolsDialogVisibleFlow.value = visible
        if (visible) refreshCurrentState()
    }

    private suspend fun refreshMessages(
        chatApi: ChatRepositoryRpcApi,
        projectPath: String,
    ) {
        val messageRevision =
            runCatching { chatApi.getCurrentMessageRevision(projectPath) }
                .onFailure { error -> logger.warn("Failed to refresh current message revision from backend", error) }
                .getOrNull()
        if (ChatMessageRefreshPolicy.shouldRefresh(lastMessageRevision, messageRevision)) {
            runCatching {
                _messagesFlow.value = chatApi.getCurrentMessages(projectPath).map { it.toChatMessage() }
                lastMessageRevision = messageRevision
            }.onFailure { error ->
                logger.warn("Failed to refresh current messages from backend", error)
            }
        }
    }

    private suspend fun refreshSessionState(
        chatApi: ChatRepositoryRpcApi,
        projectPath: String,
    ) {
        val sessionRevision =
            runCatching { chatApi.getCurrentSessionRevision(projectPath) }
                .onFailure { error -> logger.warn("Failed to refresh current session revision from backend", error) }
                .getOrNull()
        if (ChatMessageRefreshPolicy.shouldRefresh(lastSessionRevision, sessionRevision)) {
            runCatching {
                _sessionsFlow.value = chatApi.getCurrentSessions(projectPath)
                _allowedAcpAgentIdsFlow.value = chatApi.getAllowedAcpAgentIds(projectPath).toSet()
                lastSessionRevision = sessionRevision
            }.onFailure { error ->
                logger.warn("Failed to refresh current sessions from backend", error)
            }
        }
    }

    private suspend fun refreshPlanStatus(
        backendApi: QuantaBackendApi,
        projectPath: String,
    ) {
        val planRevision =
            runCatching { backendApi.getCurrentPlanRevision(projectPath) }
                .onFailure { error -> logger.warn("Failed to refresh current plan revision from backend", error) }
                .getOrNull()
        if (ChatMessageRefreshPolicy.shouldRefresh(lastPlanRevision, planRevision)) {
            runCatching {
                _planStatusFlow.value = backendApi.getCurrentPlanStatus(projectPath)
                lastPlanRevision = planRevision
            }.onFailure { error ->
                logger.warn("Failed to refresh current plan status from backend", error)
            }
        }
    }

    private suspend fun refreshMcpServerStatuses(
        backendApi: QuantaBackendApi,
        projectPath: String,
    ) {
        runCatching {
            val mcpStatuses = backendApi.getMcpServerStatuses(projectPath)
            _mcpServersFlow.value = mcpStatuses.servers
            _mcpConfigurationLoadingFlow.value = mcpStatuses.configurationLoading
            _mcpConfigurationErrorFlow.value = mcpStatuses.configurationError
        }.onFailure { error ->
            _mcpConfigurationLoadingFlow.value = false
            _mcpConfigurationErrorFlow.value =
                "Unable to retrieve MCP status: ${error.message ?: error::class.simpleName}"
            logger.warn("Failed to refresh MCP server statuses from backend", error)
        }
    }

    private suspend fun pollCurrentState() {
        while (true) {
            delay(if (hasActiveWork()) ACTIVE_POLL_INTERVAL_MS else IDLE_POLL_INTERVAL_MS)
            toolWindowVisibleFlow.first { it }
            refreshCurrentState()
        }
    }

    private fun hasActiveWork(): Boolean =
        _messagesFlow.value.any(ChatMessage::isAIThinkingMessage) ||
            (
                currentRefreshTargets().agenticState &&
                    _delegatedTasksFlow.value.any { it.status == DelegatedTaskStatusDto.RUNNING }
            )

    private fun currentRefreshTargets(): ChatStateRefreshTargets =
        ChatStateRefreshTargets.forUi(
            agenticEnabled = FrontendQuantaSettingsState.instance.state.agenticEnabled ?: true,
            agenticTeamDialogVisible = agenticTeamDialogVisibleFlow.value,
            mcpToolsDialogVisible = mcpToolsDialogVisibleFlow.value,
        )

    override suspend fun sendMessage(messageContent: String) {
        syncSettingsToBackend()
        ChatRepositoryRpcApi
            .getInstance()
            .sendMessage(project.rpcProjectPath(), messageContent)
        refreshCurrentState()
    }

    override suspend fun createNewSession() {
        val previousMessages = _messagesFlow.value
        val previousSessions = _sessionsFlow.value
        val newSession =
            ChatSessionDto(
                id = "pending-${UUID.randomUUID()}",
                title = "Chat ${previousSessions.size + 1}",
                updatedAtEpochMs = System.currentTimeMillis(),
                isActive = true,
            )
        _messagesFlow.value = emptyList()
        _sessionsFlow.value = listOf(newSession) + previousSessions.map { it.copy(isActive = false) }
        try {
            ChatRepositoryRpcApi.getInstance().createNewSession(project.rpcProjectPath())
            refreshCurrentState()
        } catch (error: Throwable) {
            _messagesFlow.value = previousMessages
            _sessionsFlow.value = previousSessions
            throw error
        }
    }

    override suspend fun activateSession(sessionId: String) {
        ChatRepositoryRpcApi.getInstance().activateSession(project.rpcProjectPath(), sessionId)
        refreshCurrentState()
        refreshAllowedAcpAgentsIfNeeded()
    }

    override suspend fun deleteSession(sessionId: String) {
        ChatRepositoryRpcApi.getInstance().deleteSession(project.rpcProjectPath(), sessionId)
        refreshCurrentState()
    }

    override suspend fun setAgenticMode(enabled: Boolean) {
        val settingsState = FrontendQuantaSettingsState.instance
        settingsState.state.agenticEnabled = enabled
        settingsState.notifySettingsChanged()
        syncSettingsToBackend()
        refreshCurrentState()
        if (enabled) refreshAllowedAcpAgentsIfNeeded()
    }

    override suspend fun refreshAcpAgents() {
        discoverAcpAgents()
    }

    private suspend fun refreshAllowedAcpAgentsIfNeeded() {
        if (FrontendQuantaSettingsState.instance.state.agenticEnabled == false) return

        val allowedAgentIds = _allowedAcpAgentIdsFlow.value
        val discoveredAgentIds = _acpAgentsFlow.value.mapTo(mutableSetOf(), AcpAgentDto::id)
        if (allowedAgentIds.isEmpty() || allowedAgentIds.all(discoveredAgentIds::contains)) return

        discoverAcpAgents()
    }

    private suspend fun discoverAcpAgents() =
        acpDiscoveryMutex.withLock {
            _acpDiscoveryLoadingFlow.value = true
            try {
                syncSettingsToBackend()
                _acpAgentsFlow.value = QuantaBackendApi.getInstance().discoverAcpAgents(project.rpcProjectPath())
                _allowedAcpAgentIdsFlow.value =
                    ChatRepositoryRpcApi.getInstance().getAllowedAcpAgentIds(project.rpcProjectPath()).toSet()
            } catch (error: Exception) {
                logger.warn("Failed to discover ACP agents", error)
            } finally {
                _acpDiscoveryLoadingFlow.value = false
            }
        }

    override suspend fun setAcpAgentAllowed(
        agentId: String,
        allowed: Boolean,
    ) {
        ChatRepositoryRpcApi.getInstance().setAcpAgentAllowed(project.rpcProjectPath(), agentId, allowed)
        _allowedAcpAgentIdsFlow.value =
            ChatRepositoryRpcApi.getInstance().getAllowedAcpAgentIds(project.rpcProjectPath()).toSet()
        refreshCurrentState()
    }

    override suspend fun setMcpServerEnabled(
        serverName: String,
        enabled: Boolean,
    ) {
        ChatRepositoryRpcApi.getInstance().setMcpServerEnabled(project.rpcProjectPath(), serverName, enabled)
        refreshCurrentState()
    }

    override suspend fun retryMcpServerConnection(serverName: String) {
        QuantaBackendApi.getInstance().retryMcpServerConnection(project.rpcProjectPath(), serverName)
        refreshCurrentState()
    }

    private suspend fun syncSettingsToBackend() {
        val settings = FrontendQuantaSettingsState.instance.state
        val mcpServersJson =
            checkNotNull(project.service<FrontendMcpConfigService>().readForSync()) {
                "MCP config is empty or unreadable"
            }
        FrontendSettingsRpcService.getInstance(project).updateSettings(settings.toDto(project, mcpServersJson))
    }

    override suspend fun createDefaultAgentTeam() {
        QuantaBackendApi.getInstance().createDefaultAgentTeam(project.rpcProjectPath())
        refreshCurrentState()
    }

    override suspend fun createQuantaAcpShare() {
        val share = QuantaBackendApi.getInstance().createQuantaAcpShare(project.rpcProjectPath())
        _quantaAcpInviteFlow.value = share.invite ?: "Error: ${share.error ?: "Could not start local ACP sharing."}"
    }

    override suspend fun joinQuantaAcpShare(invite: String) {
        val share = QuantaBackendApi.getInstance().joinQuantaAcpShare(project.rpcProjectPath(), invite)
        _quantaAcpInviteFlow.value = share.error?.let { "Error: $it" }
        _acpAgentsFlow.value = QuantaBackendApi.getInstance().getKnownAcpAgents(project.rpcProjectPath())
        refreshCurrentState()
    }

    override suspend fun refreshAvailableLocalQuantaAcpSessions() {
        _availableLocalQuantaAcpSessionsFlow.value =
            QuantaBackendApi.getInstance().getAvailableLocalQuantaAcpSessions(project.rpcProjectPath())
    }

    override suspend fun forgetLocalQuantaAcpSession(peerIdentity: String) {
        QuantaBackendApi.getInstance().forgetLocalQuantaAcpSession(project.rpcProjectPath(), peerIdentity)
        refreshAvailableLocalQuantaAcpSessions()
    }

    override suspend fun stopQuantaAcpShare() {
        QuantaBackendApi.getInstance().stopQuantaAcpShare(project.rpcProjectPath())
        _quantaAcpInviteFlow.value = null
    }

    override suspend fun removeJoinedQuantaAcpAgent(agentId: String) {
        QuantaBackendApi.getInstance().removeJoinedQuantaAcpAgent(project.rpcProjectPath(), agentId)
        _acpAgentsFlow.value = QuantaBackendApi.getInstance().getKnownAcpAgents(project.rpcProjectPath())
        refreshCurrentState()
    }

    override suspend fun stopAllAgents(): Int {
        val stopped = ChatRepositoryRpcApi.getInstance().stopAllAgents(project.rpcProjectPath())
        refreshCurrentState()
        return stopped
    }
}
