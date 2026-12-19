package com.example.ui

import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AiSearchRepository
import com.example.data.ChatMessage
import com.example.data.Conversation
import com.example.data.ConversationRepository
import com.example.data.MessageRole
import com.example.data.SearchMode
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "LumenVM"
private const val STOP_TIMEOUT_MS = 5000L

sealed interface DataState<out T> {
    data object Loading : DataState<Nothing>
    data class Success<T>(val data: T) : DataState<T>
    data class Error(val message: String) : DataState<Nothing>
}

data class PendingImage(
    val uri: Uri,
    val bitmap: Bitmap,
    val label: String,
)

data class LumenUiState(
    val activeConversationId: String? = null,
    val selectedMode: SearchMode = SearchMode.SEARCH,
    val sidebarQuery: String = "",
    val isWaitingFirstToken: Boolean = false,
    val isStreaming: Boolean = false,
    val streamingText: String = "",
    val pendingUserPrompt: String? = null,
    val pendingUserAttachmentLabel: String? = null,
    val pendingImage: PendingImage? = null,
    val errorMessage: String? = null,
    val infoMessage: String? = null,
    val lastFailedPrompt: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class LumenViewModel(
    private val conversationRepository: ConversationRepository,
    private val aiRepository: AiSearchRepository,
    private val currentUserId: String,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LumenUiState())
    val uiState: StateFlow<LumenUiState> = _uiState.asStateFlow()

    private val _activeConversationId = MutableStateFlow<String?>(null)
    private var activeGenerationJob: Job? = null

    // Real-time list of all user conversations with two-tier CancellationException unwrapping
    val conversationsState: StateFlow<DataState<List<Conversation>>> =
        conversationRepository.observeConversations(currentUserId)
            .map<List<Conversation>, DataState<List<Conversation>>> { DataState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val root = firestoreError ?: error
                Log.w(TAG, "Error observing conversations", root)
                emit(DataState.Error(root.message ?: "Unable to load conversation history."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                initialValue = DataState.Loading,
            )

    // Real-time messages for the selected conversation
    val messagesState: StateFlow<DataState<List<ChatMessage>>> =
        _activeConversationId
            .flatMapLatest { convId ->
                if (convId.isNullOrBlank()) {
                    flowOf<DataState<List<ChatMessage>>>(DataState.Success(emptyList()))
                } else {
                    conversationRepository.observeMessages(currentUserId, convId)
                        .map<List<ChatMessage>, DataState<List<ChatMessage>>> { DataState.Success(it) }
                        .catch { error ->
                            val firestoreError = generateSequence(error) { it.cause }
                                .filterIsInstance<FirebaseFirestoreException>()
                                .firstOrNull()
                            if (firestoreError == null && error is CancellationException) throw error
                            val root = firestoreError ?: error
                            Log.w(TAG, "Error observing messages for $convId", root)
                            emit(DataState.Error(root.message ?: "Unable to load messages."))
                        }
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
                initialValue = DataState.Success(emptyList()),
            )

    fun setSidebarQuery(query: String) {
        _uiState.update { it.copy(sidebarQuery = query) }
    }

    fun selectMode(mode: SearchMode) {
        _uiState.update { it.copy(selectedMode = mode) }
    }

    fun setPendingImage(image: PendingImage?) {
        _uiState.update { it.copy(pendingImage = image) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null, lastFailedPrompt = null) }
    }

    fun dismissInfo() {
        _uiState.update { it.copy(infoMessage = null) }
    }

    fun newChat() {
        stopStreaming()
        _activeConversationId.value = null
        _uiState.update {
            it.copy(
                activeConversationId = null,
                isWaitingFirstToken = false,
                isStreaming = false,
                streamingText = "",
                pendingUserPrompt = null,
                pendingUserAttachmentLabel = null,
                pendingImage = null,
                errorMessage = null,
                lastFailedPrompt = null,
            )
        }
    }

    fun selectConversation(conversation: Conversation) {
        if (conversation.id == _activeConversationId.value) return
        stopStreaming()
        _activeConversationId.value = conversation.id
        _uiState.update {
            it.copy(
                activeConversationId = conversation.id,
                selectedMode = conversation.modeEnum,
                isWaitingFirstToken = false,
                isStreaming = false,
                streamingText = "",
                pendingUserPrompt = null,
                pendingUserAttachmentLabel = null,
                pendingImage = null,
                errorMessage = null,
                lastFailedPrompt = null,
            )
        }
    }

    fun stopStreaming() {
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        _uiState.update {
            it.copy(
                isWaitingFirstToken = false,
                isStreaming = false,
                streamingText = "",
                pendingUserPrompt = null,
                pendingUserAttachmentLabel = null,
            )
        }
    }

    fun submitQuery(rawQuery: String, overrideMode: SearchMode? = null) {
        val trimmed = rawQuery.trim()
        val currentState = _uiState.value
        val attached = currentState.pendingImage
        if (trimmed.isEmpty() && attached == null) return
        if (currentState.isStreaming || currentState.isWaitingFirstToken) return

        val promptText = if (trimmed.isNotEmpty()) trimmed else "Describe and analyze this image."
        val mode = overrideMode ?: currentState.selectedMode
        val existingConvId = _activeConversationId.value
        val historySnapshot = (messagesState.value as? DataState.Success)?.data.orEmpty()
        val isFirstTurn = existingConvId == null || historySnapshot.isEmpty()

        // Optimistically display pending prompt & clear composer attachment
        _uiState.update {
            it.copy(
                selectedMode = mode,
                pendingImage = null,
                pendingUserPrompt = if (existingConvId == null) promptText else null,
                pendingUserAttachmentLabel = if (existingConvId == null) attached?.label else null,
                isWaitingFirstToken = true,
                isStreaming = false,
                streamingText = "",
                errorMessage = null,
                lastFailedPrompt = null,
            )
        }

        activeGenerationJob = viewModelScope.launch {
            try {
                // 1. Ensure a persisted conversation exists
                val convId = existingConvId ?: run {
                    val tempTitle = promptText.replace(Regex("\\s+"), " ").take(56)
                    val created = conversationRepository.createConversation(
                        userId = currentUserId,
                        title = tempTitle,
                        preview = promptText,
                        mode = mode,
                    )
                    created.getOrElse { err ->
                        throw err
                    }
                }
                _activeConversationId.value = convId
                _uiState.update {
                    it.copy(
                        activeConversationId = convId,
                        pendingUserPrompt = null,
                        pendingUserAttachmentLabel = null,
                    )
                }

                // 2. Persist user message
                val userMsgResult = conversationRepository.appendMessage(
                    userId = currentUserId,
                    conversationId = convId,
                    role = MessageRole.USER,
                    content = promptText,
                    mode = mode,
                    attachmentLabel = attached?.label,
                    updateMode = true,
                )
                userMsgResult.onFailure { err ->
                    Log.w(TAG, "Failed to persist user message", err)
                }

                // 3. Stream answer from Gemini via Firebase AI Logic (with automatic failover)
                val fullAnswer = aiRepository.streamAnswer(
                    history = historySnapshot,
                    userPrompt = promptText,
                    attachedImage = attached?.bitmap,
                    mode = mode,
                    onChunk = { accumulated ->
                        _uiState.update {
                            it.copy(
                                isWaitingFirstToken = false,
                                isStreaming = true,
                                streamingText = accumulated,
                            )
                        }
                    },
                )

                if (fullAnswer.isBlank()) {
                    _uiState.update {
                        it.copy(
                            isWaitingFirstToken = false,
                            isStreaming = false,
                            streamingText = "",
                            errorMessage = "The model returned an empty response. Please try again.",
                            lastFailedPrompt = promptText,
                        )
                    }
                    return@launch
                }

                // 4. Persist assistant reply immediately so UI switches smoothly from stream to stored doc
                val savedMsgId = conversationRepository.appendMessage(
                    userId = currentUserId,
                    conversationId = convId,
                    role = MessageRole.ASSISTANT,
                    content = fullAnswer,
                    mode = mode,
                ).getOrNull()

                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = false,
                        streamingText = "",
                    )
                }

                // 5. Generate smart session title + follow-up suggestion chips in the background
                val metadata = aiRepository.generateMetadata(
                    userPrompt = promptText,
                    assistantAnswer = fullAnswer,
                    needTitle = isFirstTurn,
                )
                if (metadata.title != null && isFirstTurn) {
                    conversationRepository.renameConversation(currentUserId, convId, metadata.title)
                }
                if (savedMsgId != null && metadata.followUps.isNotEmpty()) {
                    conversationRepository.updateMessageFollowUps(
                        userId = currentUserId,
                        conversationId = convId,
                        messageId = savedMsgId,
                        followUps = metadata.followUps,
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI search timed out after failover", e)
                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = false,
                        streamingText = "",
                        pendingUserPrompt = null,
                        pendingUserAttachmentLabel = null,
                        errorMessage = "Search timed out. Please check your connection and retry.",
                        lastFailedPrompt = promptText,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI search failed", e)
                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = false,
                        streamingText = "",
                        pendingUserPrompt = null,
                        pendingUserAttachmentLabel = null,
                        errorMessage = e.localizedMessage ?: "Something went wrong while searching.",
                        lastFailedPrompt = promptText,
                    )
                }
            } finally {
                activeGenerationJob = null
            }
        }
    }

    fun regenerateLastAnswer() {
        val convId = _activeConversationId.value ?: return
        val messages = (messagesState.value as? DataState.Success)?.data.orEmpty()
        val lastAssistant = messages.lastOrNull { it.roleEnum == MessageRole.ASSISTANT } ?: return
        val lastAssistantIdx = messages.indexOfLast { it.id == lastAssistant.id }
        val precedingUser = messages.take(lastAssistantIdx).lastOrNull { it.roleEnum == MessageRole.USER } ?: return
        val priorHistory = messages.take(lastAssistantIdx - 1)
        val mode = _uiState.value.selectedMode

        _uiState.update {
            it.copy(
                isWaitingFirstToken = true,
                isStreaming = false,
                streamingText = "",
                errorMessage = null,
            )
        }

        activeGenerationJob = viewModelScope.launch {
            try {
                val updatedAnswer = aiRepository.streamAnswer(
                    history = priorHistory,
                    userPrompt = precedingUser.content,
                    attachedImage = null,
                    mode = mode,
                    onChunk = { accumulated ->
                        _uiState.update {
                            it.copy(
                                isWaitingFirstToken = false,
                                isStreaming = true,
                                streamingText = accumulated,
                            )
                        }
                    },
                )
                if (updatedAnswer.isNotBlank()) {
                    val metadata = aiRepository.generateMetadata(
                        userPrompt = precedingUser.content,
                        assistantAnswer = updatedAnswer,
                        needTitle = false,
                    )
                    conversationRepository.updateMessageContent(
                        userId = currentUserId,
                        conversationId = convId,
                        messageId = lastAssistant.id,
                        content = updatedAnswer,
                        followUps = metadata.followUps,
                    )
                }
                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = false,
                        streamingText = "",
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Regenerate timed out", e)
                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = false,
                        streamingText = "",
                        errorMessage = "Regeneration timed out. Please try again.",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Regenerate failed", e)
                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = false,
                        streamingText = "",
                        errorMessage = e.localizedMessage ?: "Could not regenerate response.",
                    )
                }
            } finally {
                activeGenerationJob = null
            }
        }
    }

    fun renameConversation(conversationId: String, newTitle: String) {
        if (newTitle.trim().isEmpty()) return
        viewModelScope.launch {
            conversationRepository.renameConversation(currentUserId, conversationId, newTitle)
                .onFailure { err ->
                    _uiState.update {
                        it.copy(errorMessage = err.localizedMessage ?: "Could not rename conversation.")
                    }
                }
        }
    }

    fun togglePin(conversation: Conversation) {
        viewModelScope.launch {
            conversationRepository.setPinned(currentUserId, conversation.id, !conversation.pinned)
                .onFailure { err ->
                    _uiState.update {
                        it.copy(errorMessage = err.localizedMessage ?: "Could not update pin state.")
                    }
                }
        }
    }

    fun deleteConversation(conversationId: String) {
        val wasActive = conversationId == _activeConversationId.value
        if (wasActive) {
            stopStreaming()
            _activeConversationId.value = null
            _uiState.update { it.copy(activeConversationId = null) }
        }
        viewModelScope.launch {
            conversationRepository.deleteConversation(currentUserId, conversationId)
                .onSuccess {
                    _uiState.update { it.copy(infoMessage = "Conversation deleted") }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(errorMessage = err.localizedMessage ?: "Could not delete conversation.")
                    }
                }
        }
    }
}
