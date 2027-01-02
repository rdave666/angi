package com.example.angi.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.AngiApp
import com.example.angi.data.db.ConversationRepository
import com.example.angi.domain.agent.ContextStats
import com.example.angi.domain.agent.ObjectivePlan
import com.example.angi.domain.agent.PendingToolConfirmation
import com.example.angi.domain.agent.TaskOutcome
import com.example.angi.domain.conversation.Conversation
import com.example.angi.domain.conversation.GenerationState
import com.example.angi.domain.conversation.Message
import com.example.angi.domain.inference.RuntimeInfo
import com.example.angi.domain.models.ModelDescriptor
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ChatUiState(
    val conversation: Conversation? = null,
    val messages: List<Message> = emptyList(),
    val draftInput: String = "",
    val generationState: GenerationState = GenerationState.Idle,
    val activeModel: ModelDescriptor? = null,
    val runtimeInfo: RuntimeInfo? = null,
    val errorMessage: String? = null,
    val activePlan: ObjectivePlan? = null,
    val lastOutcome: TaskOutcome? = null,
    val contextStats: ContextStats? = null,
    val pendingConfirmation: PendingToolConfirmation? = null,
    val inferenceReady: Boolean = false
)

/**
 * True only while a generation is actually in flight. [GenerationState.Failed]
 * is terminal (ConversationService leaves it latched), so it must not count as
 * busy — otherwise it would disable Unload forever after a single failure.
 */
internal fun isGenerationBusy(state: GenerationState): Boolean =
    state !is GenerationState.Idle && state !is GenerationState.Failed

class ChatViewModel : ViewModel() {

    private val conversationRepo = AngiApp.instance.conversationRepository
    private val modelRepo = AngiApp.instance.modelRepository
    private val convService = AngiApp.instance.conversationService
    private val inferenceEngine = AngiApp.instance.inferenceEngine
    private val externalInferenceEngine = AngiApp.instance.externalInferenceEngine
    private val settingsRepository = AngiApp.instance.settingsRepository
    private val shareTool = AngiApp.instance.toolRegistry.getTool("share_text")

    private fun isInferenceReady(): Boolean {
        val settings = settingsRepository.settings.value
        return if (settings.inferenceSource == com.example.angi.data.settings.InferenceSource.EXTERNAL) {
            externalInferenceEngine.runtimeInfo().isModelLoaded
        } else {
            inferenceEngine.runtimeInfo().isModelLoaded
        }
    }

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    // Parent job of the collectors launched by initializeChat(); cancelled
    // before any re-init (clearHistory) so collectors never duplicate.
    // Declared before init{}: property initializers run in textual order,
    // so declaring it after init would null the first handle.
    private var initJob: Job? = null

    init {
        initializeChat()
    }

    private fun initializeChat() {
        initJob?.cancel()
        initJob = viewModelScope.launch {
            val conv = conversationRepo.getOrCreateCurrentConversation()
            val activeM = modelRepo.getActiveModel()
            _uiState.value = _uiState.value.copy(
                conversation = conv,
                activeModel = activeM,
                runtimeInfo = inferenceEngine.runtimeInfo(),
                inferenceReady = isInferenceReady()
            )

            // Listen to messages
            launch {
                conversationRepo.getMessages(conv.id).collect { msgs ->
                    _uiState.value = _uiState.value.copy(messages = msgs)
                }
            }

            // Listen to generation and autonomous agent state
            launch {
                convService.generationState.collect { genState ->
                    _uiState.value = _uiState.value.copy(generationState = genState)
                }
            }
            launch {
                convService.activePlan.collect { plan ->
                    _uiState.value = _uiState.value.copy(activePlan = plan)
                }
            }
            launch {
                convService.lastOutcome.collect { outcome ->
                    _uiState.value = _uiState.value.copy(lastOutcome = outcome)
                }
            }
            launch {
                convService.contextStats.collect { stats ->
                    _uiState.value = _uiState.value.copy(contextStats = stats)
                }
            }
            launch {
                convService.pendingConfirmation.collect { pending ->
                    _uiState.value = _uiState.value.copy(pendingConfirmation = pending)
                }
            }
        }
    }

    fun onDraftChanged(newDraft: String) {
        _uiState.value = _uiState.value.copy(draftInput = newDraft)
    }

    fun sendMessage() {
        val draft = _uiState.value.draftInput.trim()
        val conv = _uiState.value.conversation ?: return
        if (draft.isEmpty()) return

        val accepted = convService.sendUserMessage(
            conversationId = conv.id,
            userText = draft,
            currentMessages = _uiState.value.messages
        )
        if (accepted) {
            _uiState.value = _uiState.value.copy(draftInput = "", errorMessage = null)
        } else {
            // Busy-rejected: keep the draft, surface why it was not sent.
            _uiState.value = _uiState.value.copy(
                errorMessage = "A generation is already in progress; your message was not sent."
            )
        }
    }

    fun clearErrorMessage() {
        if (_uiState.value.errorMessage != null) {
            _uiState.value = _uiState.value.copy(errorMessage = null)
        }
    }

    fun stopGeneration() {
        convService.stopGeneration()
    }

    fun confirmPendingTool() {
        convService.confirmPendingTool()
    }

    fun denyPendingTool() {
        convService.denyPendingTool()
    }

    fun shareMessage(text: String) {
        viewModelScope.launch {
            shareTool?.execute(mapOf("text" to text, "title" to "Share from ANGI"))
        }
    }

    fun clearHistory() {
        val conv = _uiState.value.conversation ?: return
        viewModelScope.launch {
            conversationRepo.deleteConversation(conv.id)
            initializeChat()
        }
    }

    fun refreshActiveModel() {
        viewModelScope.launch {
            val active = modelRepo.getActiveModel()
            _uiState.value = _uiState.value.copy(
                activeModel = active,
                runtimeInfo = inferenceEngine.runtimeInfo(),
                inferenceReady = isInferenceReady()
            )
        }
    }

    fun unloadActiveModel() {
        if (isGenerationBusy(_uiState.value.generationState)) return
        viewModelScope.launch {
            val active = _uiState.value.activeModel
            val result = inferenceEngine.unloadModel()
            if (result.isSuccess) {
                if (active != null) {
                    modelRepo.updateModelLifecycleState(active.id, com.example.angi.domain.models.ModelLifecycleState.AVAILABLE)
                }
                modelRepo.clearActiveModel()
                _uiState.value = _uiState.value.copy(
                    activeModel = null,
                    runtimeInfo = inferenceEngine.runtimeInfo(),
                    errorMessage = null
                )
            } else {
                _uiState.value = _uiState.value.copy(
                    errorMessage = "Failed to unload model: ${result.exceptionOrNull()?.message}"
                )
            }
            _uiState.value = _uiState.value.copy(inferenceReady = isInferenceReady())
        }
    }
}
