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
private const val PRIMARY_MODEL = "gemini-4-hydrogen"
private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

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
            You are Lumen, a crisp AI search assistant.
            Answer directly in 2-5 tight sentences or a short bullet list.
            Lead immediately with the answer. Skip preamble and filler.
            Use clean Markdown only where it improves scannability.
        """.trimIndent()

        SearchMode.SEARCH -> """
            You are Lumen, a thoughtful editorial AI search assistant.
            Structure answers cleanly: lead with a direct 1-2 sentence synthesis,
            then organize key facts with clear headings, concise bullets, or short code blocks.
            Never fabricate URLs or pretend to have browsed live web pages if you have not.
            Maintain an intelligent, calm, accurate tone.
        """.trimIndent()

        SearchMode.DEEP -> """
            You are Lumen, a rigorous AI research analyst.
            Provide a thorough, well-structured multi-angle analysis covering:
            - Executive summary
            - Core mechanisms or principles
            - Trade-offs, nuances, or comparisons (use bullet lists or structured comparisons)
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
    ): GenerativeModel = Firebase.ai.generativeModel(
        modelName = modelName,
        systemInstruction = systemPromptFor(mode),
        generationConfig = generationConfig {
            thinkingConfig = thinkingConfig {
                thinkingLevel = level
            }
        },
    )

    // Lazy models keyed by SearchMode so primary/fallback mirror identical system instructions
    private val quickPrimary by lazy { buildSearchModel(PRIMARY_MODEL, ThinkingLevel.LOW, SearchMode.QUICK) }
    private val quickFallback by lazy { buildSearchModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL, SearchMode.QUICK) }

    private val searchPrimary by lazy { buildSearchModel(PRIMARY_MODEL, ThinkingLevel.LOW, SearchMode.SEARCH) }
    private val searchFallback by lazy { buildSearchModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL, SearchMode.SEARCH) }

    private val deepPrimary by lazy { buildSearchModel(PRIMARY_MODEL, ThinkingLevel.LOW, SearchMode.DEEP) }
    private val deepFallback by lazy { buildSearchModel(FALLBACK_MODEL, ThinkingLevel.MINIMAL, SearchMode.DEEP) }

    private val followUpSchema = Schema.obj(
        properties = mapOf(
            "title" to Schema.string(description = "A concise 3 to 6 word conversation title without quotes"),
            "followUps" to Schema.array(
                items = Schema.string(description = "Short natural follow-up search question under 12 words"),
                description = "Exactly 3 helpful follow-up search questions",
            ),
        ),
    )

    private val metadataModel by lazy {
        Firebase.ai.generativeModel(
            modelName = FALLBACK_MODEL,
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

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T,
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient failure; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    private fun modelsFor(mode: SearchMode): Pair<GenerativeModel, GenerativeModel> = when (mode) {
        SearchMode.QUICK -> quickPrimary to quickFallback
        SearchMode.SEARCH -> searchPrimary to searchFallback
        SearchMode.DEEP -> deepPrimary to deepFallback
    }

    suspend fun streamAnswer(
        history: List<ChatMessage>,
        userPrompt: String,
        attachedImage: Bitmap?,
        mode: SearchMode,
        onChunk: (String) -> Unit,
    ): String {
        val (primary, fallback) = modelsFor(mode)
        val chatHistory = history.takeLast(14).map { msg ->
            val roleName = if (msg.roleEnum == MessageRole.USER) "user" else "model"
            content(role = roleName) { text(msg.content) }
        }

        val messageContent = content(role = "user") {
            if (attachedImage != null) {
                image(attachedImage)
            }
            text(userPrompt)
        }

        return runWithFallback(primary, fallback) { model ->
            val chat = model.startChat(history = chatHistory)
            val accumulated = StringBuilder()
            chat.sendMessageStream(messageContent).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    accumulated.append(delta)
                    onChunk(accumulated.toString())
                }
            }
            accumulated.toString()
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
                Based on this AI search exchange, return a concise 3-6 word session title
                and 3 brief, high-value follow-up questions the user would naturally ask next.

                User question: ${userPrompt.take(500)}
                Assistant answer: ${assistantAnswer.take(1200)}
            """.trimIndent()

            val jsonText = withTimeout(15_000L) {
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
