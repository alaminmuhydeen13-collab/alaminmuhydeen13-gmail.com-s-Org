package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class SearchMode(val label: String, val subtitle: String) {
    QUICK("Quick", "Crisp, direct answers"),
    SEARCH("Search", "Structured synthesis"),
    DEEP("Deep", "Thorough multi-angle analysis");

    companion object {
        fun fromRaw(raw: String?): SearchMode =
            entries.firstOrNull { it.name == raw } ?: SEARCH
    }
}

enum class MessageRole {
    USER,
    ASSISTANT;

    companion object {
        fun fromRaw(raw: String?): MessageRole =
            entries.firstOrNull { it.name == raw } ?: USER
    }
}

@Keep
@IgnoreExtraProperties
data class Conversation(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "New search",
    val lastMessagePreview: String = "",
    val searchMode: String = SearchMode.SEARCH.name,
    val messageCount: Long = 0L,
    val pinned: Boolean = false,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val modeEnum: SearchMode
        get() = SearchMode.fromRaw(searchMode)
}

@Keep
@IgnoreExtraProperties
data class ChatMessage(
    @DocumentId val id: String = "",
    val userId: String = "",
    val conversationId: String = "",
    val role: String = MessageRole.USER.name,
    val content: String = "",
    val mode: String = SearchMode.SEARCH.name,
    val followUps: List<String> = emptyList(),
    val attachmentLabel: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    val roleEnum: MessageRole
        get() = MessageRole.fromRaw(role)

    val modeEnum: SearchMode
        get() = SearchMode.fromRaw(mode)
}

data class StarterPrompt(
    val title: String,
    val query: String,
    val mode: SearchMode,
)

val DEFAULT_STARTER_PROMPTS = listOf(
    StarterPrompt(
        title = "Explain clearly",
        query = "How do solid-state batteries differ from lithium-ion batteries in plain terms?",
        mode = SearchMode.SEARCH,
    ),
    StarterPrompt(
        title = "Compare options",
        query = "Compare Kotlin Flow vs StateFlow vs SharedFlow with a quick table and code example.",
        mode = SearchMode.DEEP,
    ),
    StarterPrompt(
        title = "Plan a trip",
        query = "Design a calm 3-day itinerary for Kyoto focused on architecture, tea, and quiet gardens.",
        mode = SearchMode.SEARCH,
    ),
    StarterPrompt(
        title = "Quick fact",
        query = "Why does the sky turn amber and violet at sunset instead of staying blue?",
        mode = SearchMode.QUICK,
    ),
)
