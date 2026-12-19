package com.example.data

import android.graphics.Bitmap
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

private const val TAG = "AiSearchRepo"
private const val FAST_MODEL = "gemini-3.5-flash-lite"
private const val DEEP_MODEL = "gemini-4-hydrogen"
private const val FAST_TIMEOUT_MS = 30_000L
private const val DEEP_PRIMARY_TIMEOUT_MS = 16_000L
private const val DEEP_FALLBACK_TIMEOUT_MS = 30_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

private fun systemPromptFor(mode: SearchMode): Content = content {
    val instruction = when (mode) {
        SearchMode.QUICK -> """
            You are Lumen, an ultra-fast AI search assistant.
            Lead immediately with the direct answer in 2-4 crisp sentences or short bullets.
            No preamble, no filler.
        """.trimIndent()

        SearchMode.SEARCH -> """
            You are Lumen, a fast, clear AI search assistant.
            Start with a 1-2 sentence direct answer, then organize key points with clean headings, concise bullets, tables, or short syntax-highlighted code blocks when helpful.
            Never fabricate URLs. Keep responses tight, accurate, and easy to scan.
        """.trimIndent()

        SearchMode.DEEP -> """
            You are Lumen, a rigorous AI research analyst.
            Provide a thorough, well-structured multi-angle analysis covering:
            - Executive summary
            - Core mechanisms or principles
            - Trade-offs, nuances, or comparisons
            - Practical takeaways or next steps
            Never fabricate URLs. Keep prose crisp and authoritative.
        """.trimIndent()
    }
    text(instruction)
}

class AiSearchRepository {

    private fun buildSearchModel(
        modelName: String,
        level: ThinkingLevel,
        mode: SearchMode,
        maxTokens: Int? = null,
    ): GenerativeModel = Firebase.ai.generativeModel(
        modelName = modelName,
        systemInstruction = systemPromptFor(mode),
        generationConfig = generationConfig {
            if (maxTokens != null) {
                maxOutputTokens = maxTokens
            }
            thinkingConfig = thinkingConfig {
                thinkingLevel = level
            }
        },
    )

    // QUICK and SEARCH use gemini-3.5-flash-lite (MINIMAL thinking) for near-instant TTFT.
    private val quickFastModel by lazy {
        buildSearchModel(FAST_MODEL, ThinkingLevel.MINIMAL, SearchMode.QUICK)
    }
    private val searchFastModel by lazy {
        buildSearchModel(FAST_MODEL, ThinkingLevel.MINIMAL, SearchMode.SEARCH)
    }

    // DEEP uses gemini-4-hydrogen (LOW thinking) with fast failover to gemini-3.5-flash-lite.
    private val deepPrimaryModel by lazy {
        buildSearchModel(DEEP_MODEL, ThinkingLevel.LOW, SearchMode.DEEP)
    }
    private val deepFallbackModel by lazy {
        buildSearchModel(FAST_MODEL, ThinkingLevel.MINIMAL, SearchMode.DEEP)
    }

    private val followUpSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "A concise 3 to 6 word title without quotes"),
            "followUps" to Schema.array(
                items = Schema.string(description = "Short natural follow-up question under 10 words"),
                description = "Exactly 3 helpful follow-up questions",
            ),
        ),
    )

    private val metadataModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FAST_MODEL,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = followUpSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            },
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun <T> runDeepWithFallback(
        block: suspend (GenerativeModel) -> T,
    ): T {
        try {
            return withTimeout(DEEP_PRIMARY_TIMEOUT_MS) { block(deepPrimaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Deep primary model timed out after ${DEEP_PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Deep primary model hit transient failure; falling back", e)
        }
        return withTimeout(DEEP_FALLBACK_TIMEOUT_MS) { block(deepFallbackModel) }
    }

    suspend fun streamAnswer(
        history: List<ChatMessage>,
        userPrompt: String,
        attachedImage: Bitmap?,
        mode: SearchMode,
        onChunk: (String) -> Unit,
    ): String {
        val historyLimit = when (mode) {
            SearchMode.QUICK -> 4
            SearchMode.SEARCH -> 8
            SearchMode.DEEP -> 10
        }
        val chatHistory = history.takeLast(historyLimit).map { msg ->
            val roleName = if (msg.roleEnum == MessageRole.USER) "user" else "model"
            content(role = roleName) { text(msg.content) }
        }

        val messageContent = content(role = "user") {
            if (attachedImage != null) {
                image(attachedImage)
            }
            text(userPrompt)
        }

        val streamBlock: suspend (GenerativeModel) -> String = { model ->
            val accumulated = StringBuilder()
            val flow = if (chatHistory.isEmpty()) {
                model.generateContentStream(messageContent)
            } else {
                model.startChat(history = chatHistory).sendMessageStream(messageContent)
            }
            flow.collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    onChunk(accumulated.toString())
                }
            }
            accumulated.toString()
        }

        return when (mode) {
            SearchMode.QUICK -> withTimeout(FAST_TIMEOUT_MS) { streamBlock(quickFastModel) }
            SearchMode.SEARCH -> withTimeout(FAST_TIMEOUT_MS) { streamBlock(searchFastModel) }
            SearchMode.DEEP -> runDeepWithFallback(streamBlock)
        }
    }

    data class SearchMetadata(
        val title: String?,
        val followUps: List<String>,
    )

    suspend fun generateMetadata(
        userPrompt: String,
        assistantAnswer: String,
        needTitle: Boolean,
    ): SearchMetadata {
        return try {
            val prompt = """
                Return a concise 3-6 word title and 3 brief follow-up questions.
                Q: ${userPrompt.take(300)}
                A: ${assistantAnswer.take(700)}
            """.trimIndent()

            val jsonText = withTimeout(10_000L) {
                val buffer = StringBuilder()
                metadataModel.generateContentStream(prompt).collect { chunk ->
                    buffer.append(chunk.text.orEmpty())
                }
                buffer.toString()
            }
            if (jsonText.isBlank()) return SearchMetadata(null, emptyList())

            val json = JSONObject(jsonText)
            val title = if (needTitle) {
                json.optString("title").trim().take(80).ifEmpty { null }
            } else {
                null
            }
            val array = json.optJSONArray("followUps")
            val followUps = buildList {
                if (array != null) {
                    for (i in 0 until minOf(array.length(), 3)) {
                        val item = array.optString(i).trim()
                        if (item.isNotEmpty()) add(item)
                    }
                }
            }
            SearchMetadata(title = title, followUps = followUps)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Follow-up metadata generation skipped", e)
            SearchMetadata(null, emptyList())
        }
    }
}
