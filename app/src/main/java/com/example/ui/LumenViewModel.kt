package com.example.ui

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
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
import kotlinx.coroutines.async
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
private const val STREAM_UI_THROTTLE_MS = 28L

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
        val isNewConversation = existingConvId == null
        val convId = existingConvId ?: conversationRepository.allocateConversationId(currentUserId)
        val historySnapshot = (messagesState.value as? DataState.Success)?.data.orEmpty()
        val isFirstTurn = isNewConversation || historySnapshot.isEmpty()

        // Immediately show the user's message and start streaming with ZERO Firestore wait
        _uiState.update {
            it.copy(
                activeConversationId = convId,
                selectedMode = mode,
                pendingImage = null,
                pendingUserPrompt = promptText,
                pendingUserAttachmentLabel = attached?.label,
                isWaitingFirstToken = true,
                isStreaming = false,
                streamingText = "",
                errorMessage = null,
                lastFailedPrompt = null,
            )
        }

        activeGenerationJob = viewModelScope.launch {
            try {
                // 1. Persist conversation + user message IN PARALLEL (single atomic batch for new chats)
                val persistUserJob = async {
                    val result = if (isNewConversation) {
                        val quickTitle = promptText.replace(Regex("\\s+"), " ").take(56)
                        conversationRepository.createConversationWithFirstMessage(
                            userId = currentUserId,
                            conversationId = convId,
                            title = quickTitle,
                            content = promptText,
                            mode = mode,
                            attachmentLabel = attached?.label,
                        )
                    } else {
                        conversationRepository.appendMessage(
                            userId = currentUserId,
                            conversationId = convId,
                            role = MessageRole.USER,
                            content = promptText,
                            mode = mode,
                            attachmentLabel = attached?.label,
                            updateMode = true,
                        )
                    }
                    result.onFailure { err ->
                        Log.w(TAG, "Failed to persist user prompt", err)
                    }
                    if (result.isSuccess) {
                        _activeConversationId.value = convId
                        _uiState.update {
                            it.copy(
                                pendingUserPrompt = null,
                                pendingUserAttachmentLabel = null,
                            )
                        }
                    }
                    result.isSuccess
                }

                // 2. Dispatch Gemini streaming IMMEDIATELY at t = 0 ms with first-token flush + smooth coalescing
                var lastEmitMs = 0L
                var emittedFirst = false
                val fullAnswer = aiRepository.streamAnswer(
                    history = historySnapshot,
                    userPrompt = promptText,
                    attachedImage = attached?.bitmap,
                    mode = mode,
                    onChunk = { accumulated ->
                        val now = SystemClock.elapsedRealtime()
                        if (!emittedFirst || now - lastEmitMs >= STREAM_UI_THROTTLE_MS) {
                            emittedFirst = true
                            lastEmitMs = now
                            _uiState.update {
                                it.copy(
                                    isWaitingFirstToken = false,
                                    isStreaming = true,
                                    streamingText = accumulated,
                                )
                            }
                        }
                    },
                )

                // Ensure final accumulated text is displayed immediately before Firestore commit finishes
                if (fullAnswer.isBlank()) {
                    persistUserJob.await()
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

                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = true,
                        streamingText = fullAnswer,
                    )
                }

                // 3. Ensure user doc exists before writing assistant reply
                val userSaved = persistUserJob.await()
                val savedMsgId = if (userSaved) {
                    conversationRepository.appendMessage(
                        userId = currentUserId,
                        conversationId = convId,
                        role = MessageRole.ASSISTANT,
                        content = fullAnswer,
                        mode = mode,
                    ).getOrNull()
                } else {
                    null
                }

                // Release composer immediately so the user can ask follow-ups right away
                _uiState.update {
                    it.copy(
                        isWaitingFirstToken = false,
                        isStreaming = false,
                        streamingText = "",
                    )
                }

                // 4. Generate refined title & follow-up chips asynchronously without blocking the user
                if (userSaved) {
                    viewModelScope.launch {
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
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI search timed out", e)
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
                var lastEmitMs = 0L
                var emittedFirst = false
                val updatedAnswer = aiRepository.streamAnswer(
                    history = priorHistory,
                    userPrompt = precedingUser.content,
                    attachedImage = null,
                    mode = mode,
                    onChunk = { accumulated ->
                        val now = SystemClock.elapsedRealtime()
                        if (!emittedFirst || now - lastEmitMs >= STREAM_UI_THROTTLE_MS) {
                            emittedFirst = true
                            lastEmitMs = now
                            _uiState.update {
                                it.copy(
                                    isWaitingFirstToken = false,
                                    isStreaming = true,
                                    streamingText = accumulated,
                                )
                            }
                        }
                    },
                )
                if (updatedAnswer.isNotBlank()) {
                    conversationRepository.updateMessageContent(
                        userId = currentUserId,
                        conversationId = convId,
                        messageId = lastAssistant.id,
                        content = updatedAnswer,
                        followUps = emptyList(),
                    )
                    _uiState.update {
                        it.copy(
                            isWaitingFirstToken = false,
                            isStreaming = false,
                            streamingText = "",
                        )
                    }
                    // Refresh follow-ups asynchronously in background
                    viewModelScope.launch {
                        val metadata = aiRepository.generateMetadata(
                            userPrompt = precedingUser.content,
                            assistantAnswer = updatedAnswer,
                            needTitle = false,
                        )
                        if (metadata.followUps.isNotEmpty()) {
                            conversationRepository.updateMessageFollowUps(
                                userId = currentUserId,
                                conversationId = convId,
                                messageId = lastAssistant.id,
                                followUps = metadata.followUps,
                            )
                        }
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isWaitingFirstToken = false,
                            isStreaming = false,
                            streamingText = "",
                        )
                    }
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
        val wasActive = conversationId == _activeConversationId.value || conversationId == _uiState.value.activeConversationId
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
