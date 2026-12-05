// SPDX-License-Identifier: GPL-3.0-only
// Copyright (c) 2025 Aleksandr Nekrasov (Quanta-Dance)

package com.github.quanta_dance.quanta.plugins.intellij.frontend.chat.viewmodel

import com.github.quanta_dance.quanta.plugins.intellij.shared.contracts.ChatMessage
import com.github.quanta_dance.quanta.plugins.intellij.shared.contracts.ChatMessage.ChatMessageType.AI_THINKING
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.AcpAgentDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.AgentInfoDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.ChatPlanStatusDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.ChatSessionDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.CollaborationParticipantDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.DelegatedTaskDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.LocalQuantaAcpSessionDto
import com.github.quanta_dance.quanta.plugins.intellij.shared.rpc.models.McpServerStatusDto
import com.intellij.openapi.Disposable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

interface ChatViewModelApi : Disposable {
    val chatMessagesFlow: StateFlow<List<ChatMessage>>
    val sessionsFlow: StateFlow<List<ChatSessionDto>>
    val planStatusFlow: StateFlow<ChatPlanStatusDto>
    val agentsFlow: StateFlow<List<AgentInfoDto>>
    val collaborationParticipantsFlow: StateFlow<List<CollaborationParticipantDto>>
    val acpAgentsFlow: StateFlow<List<AcpAgentDto>>
    val acpDiscoveryLoadingFlow: StateFlow<Boolean>
    val allowedAcpAgentIdsFlow: StateFlow<Set<String>>
    val mcpServersFlow: StateFlow<List<McpServerStatusDto>>
    val mcpConfigurationLoadingFlow: StateFlow<Boolean>
    val mcpConfigurationErrorFlow: StateFlow<String?>
    val delegatedTasksFlow: StateFlow<List<DelegatedTaskDto>>

    val quantaAcpInviteFlow: StateFlow<String?>
    val availableLocalQuantaAcpSessionsFlow: StateFlow<List<LocalQuantaAcpSessionDto>>

    fun onPromptInputChanged(input: String)

    fun onSendMessage()

    fun onAbortSendingMessage()

    fun onStopAllAgents()

    fun onCreateNewSession()

    fun onActivateSession(sessionId: String)

    fun onDeleteSession(sessionId: String)

    fun onSetAgenticMode(enabled: Boolean)

    fun onRefreshAcpAgents()

    fun onSetAcpAgentAllowed(
        agentId: String,
        allowed: Boolean,
        enableAgenticMode: Boolean,
    )

    fun onSetMcpServerEnabled(
        serverName: String,
        enabled: Boolean,
    )

    fun onRetryMcpServerConnection(serverName: String)

    fun onAgenticTeamDialogVisibilityChanged(visible: Boolean)

    fun onMcpToolsDialogVisibilityChanged(visible: Boolean)

    fun onCreateDefaultAgentTeam()

    fun onCreateQuantaAcpShare()

    fun onJoinQuantaAcpShare(invite: String)

    fun onRefreshAvailableLocalQuantaAcpSessions()

    fun onForgetLocalQuantaAcpSession(peerIdentity: String)

    fun onStopQuantaAcpShare()

    fun onRemoveJoinedQuantaAcpAgent(agentId: String)

    fun searchChatMessagesHandler(): SearchChatMessagesHandler

    val promptInputState: StateFlow<MessageInputState>
}

class ChatViewModel(
    private val coroutineScope: CoroutineScope,
    private val repository: ChatRepositoryApi,
) : ChatViewModelApi {
    private val _chatMessagesFlow = MutableStateFlow(emptyList<ChatMessage>())
    override val chatMessagesFlow: StateFlow<List<ChatMessage>> = _chatMessagesFlow.asStateFlow()

    private val _sessionsFlow = MutableStateFlow(emptyList<ChatSessionDto>())
    override val sessionsFlow: StateFlow<List<ChatSessionDto>> = _sessionsFlow.asStateFlow()

    override val planStatusFlow: StateFlow<ChatPlanStatusDto> = repository.planStatusFlow
    override val agentsFlow: StateFlow<List<AgentInfoDto>> = repository.agentsFlow
    override val collaborationParticipantsFlow: StateFlow<List<CollaborationParticipantDto>> =
        repository.collaborationParticipantsFlow
    override val acpAgentsFlow: StateFlow<List<AcpAgentDto>> = repository.acpAgentsFlow
    override val acpDiscoveryLoadingFlow: StateFlow<Boolean> = repository.acpDiscoveryLoadingFlow
    override val allowedAcpAgentIdsFlow: StateFlow<Set<String>> = repository.allowedAcpAgentIdsFlow
    override val mcpServersFlow: StateFlow<List<McpServerStatusDto>> = repository.mcpServersFlow
    override val mcpConfigurationLoadingFlow: StateFlow<Boolean> = repository.mcpConfigurationLoadingFlow
    override val mcpConfigurationErrorFlow: StateFlow<String?> = repository.mcpConfigurationErrorFlow
    override val delegatedTasksFlow: StateFlow<List<DelegatedTaskDto>> = repository.delegatedTasksFlow

    override val quantaAcpInviteFlow: StateFlow<String?> = repository.quantaAcpInviteFlow
    override val availableLocalQuantaAcpSessionsFlow: StateFlow<List<LocalQuantaAcpSessionDto>> =
        repository.availableLocalQuantaAcpSessionsFlow

    private val _promptInputState = MutableStateFlow<MessageInputState>(MessageInputState.Disabled)
    override val promptInputState: StateFlow<MessageInputState> = _promptInputState.asStateFlow()

    private val searchChatMessagesHandler: SearchChatMessagesHandler =
        SearchChatMessagesHandlerImpl(
            coroutineScope = coroutineScope,
            messagesFlow = repository.messagesFlow,
        )

    private data class QueuedMessage(
        val token: String,
        val content: String,
    )

    private val queuedMessages = ArrayDeque<QueuedMessage>()
    private val pendingMessages = LinkedHashMap<String, List<ChatMessage>>()
    private var backendMessages: List<ChatMessage> = emptyList()
    private var currentSendMessageJob: Job? = null

    init {
        repository.messagesFlow
            .onEach { messages ->
                backendMessages = messages
                publishChatMessages()
            }.launchIn(coroutineScope)

        repository.sessionsFlow
            .onEach { sessions -> _sessionsFlow.value = sessions }
            .launchIn(coroutineScope)
    }

    override fun onPromptInputChanged(input: String) {
        _promptInputState.value =
            when {
                input.isEmpty() -> {
                    if (_promptInputState.value is MessageInputState.Sending) {
                        MessageInputState.Sending("")
                    } else {
                        MessageInputState.Disabled
                    }
                }

                _promptInputState.value is MessageInputState.Sending -> {
                    MessageInputState.Sending(input)
                }

                else -> {
                    MessageInputState.Enabled(input)
                }
            }
    }

    override fun onSendMessage() {
        val currentUserMessage = getCurrentInputTextIfNotEmpty() ?: return
        val queuedMessage =
            QueuedMessage(
                token =
                    java.util.UUID
                        .randomUUID()
                        .toString(),
                content = currentUserMessage,
            )
        val sendMessageJob =
            synchronized(queuedMessages) {
                queuedMessages.addLast(queuedMessage)
                pendingMessages[queuedMessage.token] = optimisticMessagesFor(currentUserMessage)
                publishChatMessages()
                currentSendMessageJob ?: startSendingQueuedMessages().also { currentSendMessageJob = it }
            }
        emitPromptInputState(MessageInputState.Sending(""))
        sendMessageJob.start()
    }

    override fun onAbortSendingMessage() {
        val sendMessageJob =
            synchronized(queuedMessages) {
                queuedMessages.clear()
                pendingMessages.clear()
                publishChatMessages()
                currentSendMessageJob.also { currentSendMessageJob = null }
            }
        sendMessageJob?.cancel()
        emitPromptInputState(
            getCurrentInputTextIfNotEmpty()?.let(MessageInputState::Enabled) ?: MessageInputState.Disabled,
        )
    }

    override fun onStopAllAgents() {
        coroutineScope.launch {
            repository.stopAllAgents()
        }
    }

    override fun onCreateNewSession() {
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.createNewSession()
        }
    }

    override fun onActivateSession(sessionId: String) {
        coroutineScope.launch {
            repository.activateSession(sessionId)
        }
    }

    override fun onDeleteSession(sessionId: String) {
        coroutineScope.launch {
            repository.deleteSession(sessionId)
        }
    }

    override fun onSetAgenticMode(enabled: Boolean) {
        coroutineScope.launch {
            repository.setAgenticMode(enabled)
        }
    }

    override fun onRefreshAcpAgents() {
        coroutineScope.launch { repository.refreshAcpAgents() }
    }

    override fun onSetAcpAgentAllowed(
        agentId: String,
        allowed: Boolean,
        enableAgenticMode: Boolean,
    ) {
        coroutineScope.launch {
            if (allowed && enableAgenticMode) {
                repository.setAgenticMode(true)
            }
            repository.setAcpAgentAllowed(agentId, allowed)
        }
    }

    override fun onSetMcpServerEnabled(
        serverName: String,
        enabled: Boolean,
    ) {
        coroutineScope.launch { repository.setMcpServerEnabled(serverName, enabled) }
    }

    override fun onRetryMcpServerConnection(serverName: String) {
        coroutineScope.launch { repository.retryMcpServerConnection(serverName) }
    }

    override fun onAgenticTeamDialogVisibilityChanged(visible: Boolean) {
        coroutineScope.launch { repository.setAgenticTeamDialogVisible(visible) }
    }

    override fun onMcpToolsDialogVisibilityChanged(visible: Boolean) {
        coroutineScope.launch { repository.setMcpToolsDialogVisible(visible) }
    }

    override fun onCreateDefaultAgentTeam() {
        coroutineScope.launch {
            repository.createDefaultAgentTeam()
        }
    }

    override fun onCreateQuantaAcpShare() {
        coroutineScope.launch { repository.createQuantaAcpShare() }
    }

    override fun onJoinQuantaAcpShare(invite: String) {
        coroutineScope.launch { repository.joinQuantaAcpShare(invite) }
    }

    override fun onRefreshAvailableLocalQuantaAcpSessions() {
        coroutineScope.launch { repository.refreshAvailableLocalQuantaAcpSessions() }
    }

    override fun onForgetLocalQuantaAcpSession(peerIdentity: String) {
        coroutineScope.launch { repository.forgetLocalQuantaAcpSession(peerIdentity) }
    }

    override fun onStopQuantaAcpShare() {
        coroutineScope.launch { repository.stopQuantaAcpShare() }
    }

    override fun onRemoveJoinedQuantaAcpAgent(agentId: String) {
        coroutineScope.launch { repository.removeJoinedQuantaAcpAgent(agentId) }
    }

    override fun searchChatMessagesHandler(): SearchChatMessagesHandler = searchChatMessagesHandler

    private fun getCurrentInputTextIfNotEmpty(): String? =
        _promptInputState.value
            .takeIf { it is MessageInputState.Enabled || it is MessageInputState.Sending }
            ?.inputText
            ?.takeIf { input -> input.isNotEmpty() }

    private fun emitPromptInputState(newState: MessageInputState) {
        _promptInputState.value = newState
    }

    private fun startSendingQueuedMessages(): Job =
        coroutineScope.launch(start = CoroutineStart.LAZY) {
            try {
                while (true) {
                    val messages =
                        synchronized(queuedMessages) {
                            if (queuedMessages.isEmpty()) {
                                currentSendMessageJob = null
                                return@launch
                            }
                            buildList {
                                while (queuedMessages.isNotEmpty()) {
                                    add(queuedMessages.removeFirst())
                                }
                            }
                        }
                    repository.sendMessage(
                        messages.joinToString(
                            separator = "\n\n",
                            transform = QueuedMessage::content,
                        ),
                    )
                    synchronized(queuedMessages) {
                        messages.forEach { pendingMessages.remove(it.token) }
                        publishChatMessages()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                synchronized(queuedMessages) {
                    currentSendMessageJob = null
                    pendingMessages.clear()
                    publishChatMessages()
                }
                emitPromptInputState(MessageInputState.SendFailed(e.message ?: "Unknown error", e))
            } finally {
                if (_promptInputState.value !is MessageInputState.SendFailed && currentSendMessageJob?.isActive != true) {
                    emitPromptInputState(
                        getCurrentInputTextIfNotEmpty()?.let(MessageInputState::Enabled) ?: MessageInputState.Disabled,
                    )
                }
            }
        }

    private fun optimisticMessagesFor(messageContent: String): List<ChatMessage> =
        listOf(
            ChatMessage(content = messageContent, author = "Me", isMyMessage = true),
            ChatMessage(content = "AI is thinking…", author = "Quanta AI", type = AI_THINKING),
        )

    private fun publishChatMessages() {
        val pending = synchronized(queuedMessages) { pendingMessages.values.flatten() }
        _chatMessagesFlow.value = backendMessages + pending
    }

    override fun dispose() {
        val sendMessageJob =
            synchronized(queuedMessages) {
                queuedMessages.clear()
                pendingMessages.clear()
                currentSendMessageJob.also { currentSendMessageJob = null }
            }
        sendMessageJob?.cancel()
    }
}
