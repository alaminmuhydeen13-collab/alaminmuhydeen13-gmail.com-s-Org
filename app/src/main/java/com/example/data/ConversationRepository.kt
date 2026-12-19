package com.example.data

import com.example.core.OperationType
import com.example.core.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

private const val MAX_TITLE_LEN = 120
private const val MAX_PREVIEW_LEN = 240
private const val MAX_CONTENT_LEN = 40000
private const val MAX_FOLLOW_UPS = 5
private const val MAX_ATTACHMENT_LABEL_LEN = 160

class ConversationRepository(private val db: FirebaseFirestore) {

    private val auth = Firebase.auth

    private fun requireAuthorizedUser(expectedUserId: String): String {
        val currentUid = auth.currentUser?.uid
            ?: throw IllegalStateException("Please sign in with Google to access your conversations.")
        check(currentUid == expectedUserId) { "Active account changed. Please retry." }
        return currentUid
    }

    private fun conversationsCol(userId: String) =
        db.collection("users").document(userId).collection("conversations")

    private fun messagesCol(userId: String, conversationId: String) =
        conversationsCol(userId).document(conversationId).collection("messages")

    fun observeConversations(userId: String): Flow<List<Conversation>> = flow {
        val path = "users/$userId/conversations"
        emitAll(
            conversationsCol(userId)
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        Conversation::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val toLog = firestoreError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }

    fun observeMessages(userId: String, conversationId: String): Flow<List<ChatMessage>> = flow {
        val path = "users/$userId/conversations/$conversationId/messages"
        emitAll(
            messagesCol(userId, conversationId)
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ChatMessage::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val toLog = firestoreError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    throw error
                },
        )
    }

    fun allocateConversationId(userId: String): String =
        conversationsCol(userId).document().id

    suspend fun createConversationWithFirstMessage(
        userId: String,
        conversationId: String,
        title: String,
        content: String,
        mode: SearchMode,
        attachmentLabel: String? = null,
    ): Result<String> {
        val convRef = conversationsCol(userId).document(conversationId)
        val msgRef = messagesCol(userId, conversationId).document()
        return try {
            val uid = requireAuthorizedUser(userId)
            val safeTitle = sanitizeTitle(title)
            val safeContent = content.trim().ifEmpty { "…" }.take(MAX_CONTENT_LEN)
            val safePreview = safeContent
                .replace(Regex("[#*`_>\\n]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MAX_PREVIEW_LEN)
            val safeAttachment = attachmentLabel?.trim()?.take(MAX_ATTACHMENT_LABEL_LEN)?.ifEmpty { null }

            val convPayload = mapOf(
                "userId" to uid,
                "title" to safeTitle,
                "lastMessagePreview" to safePreview,
                "searchMode" to mode.name,
                "messageCount" to 1L,
                "pinned" to false,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            val msgPayload = buildMap<String, Any> {
                put("userId", uid)
                put("conversationId", conversationId)
                put("role", MessageRole.USER.name)
                put("content", safeContent)
                put("mode", mode.name)
                put("followUps", emptyList<String>())
                if (safeAttachment != null) {
                    put("attachmentLabel", safeAttachment)
                }
                put("createdAt", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }

            val batch = db.batch()
            batch.set(convRef, convPayload)
            batch.set(msgRef, msgPayload)
            batch.commit().await()
            Result.success(msgRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, convRef.path)
            Result.failure(e)
        }
    }

    suspend fun createConversation(
        userId: String,
        title: String,
        preview: String,
        mode: SearchMode,
    ): Result<String> {
        val docRef = conversationsCol(userId).document()
        return try {
            val uid = requireAuthorizedUser(userId)
            val safeTitle = sanitizeTitle(title)
            val safePreview = preview.trim().take(MAX_PREVIEW_LEN)
            val payload = mapOf(
                "userId" to uid,
                "title" to safeTitle,
                "lastMessagePreview" to safePreview,
                "searchMode" to mode.name,
                "messageCount" to 0L,
                "pinned" to false,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docRef.path)
            Result.failure(e)
        }
    }

    suspend fun appendMessage(
        userId: String,
        conversationId: String,
        role: MessageRole,
        content: String,
        mode: SearchMode,
        followUps: List<String> = emptyList(),
        attachmentLabel: String? = null,
        updateMode: Boolean = false,
    ): Result<String> {
        val msgRef = messagesCol(userId, conversationId).document()
        val convRef = conversationsCol(userId).document(conversationId)
        return try {
            val uid = requireAuthorizedUser(userId)
            require(conversationId.isNotBlank()) { "Conversation ID cannot be blank." }
            val safeContent = content.trim().ifEmpty { "…" }.take(MAX_CONTENT_LEN)
            val safeFollowUps = followUps
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(MAX_FOLLOW_UPS)
            val safeAttachment = attachmentLabel?.trim()?.take(MAX_ATTACHMENT_LABEL_LEN)?.ifEmpty { null }

            val msgPayload = buildMap<String, Any> {
                put("userId", uid)
                put("conversationId", conversationId)
                put("role", role.name)
                put("content", safeContent)
                put("mode", mode.name)
                put("followUps", safeFollowUps)
                if (safeAttachment != null) {
                    put("attachmentLabel", safeAttachment)
                }
                put("createdAt", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }

            val preview = safeContent
                .replace(Regex("[#*`_>\\n]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MAX_PREVIEW_LEN)

            val convUpdates = buildMap<String, Any> {
                put("lastMessagePreview", preview)
                put("messageCount", FieldValue.increment(1L))
                if (updateMode) {
                    put("searchMode", mode.name)
                }
                put("updatedAt", FieldValue.serverTimestamp())
            }

            val batch = db.batch()
            batch.set(msgRef, msgPayload)
            batch.update(convRef, convUpdates)
            batch.commit().await()
            Result.success(msgRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, msgRef.path)
            Result.failure(e)
        }
    }

    suspend fun updateMessageFollowUps(
        userId: String,
        conversationId: String,
        messageId: String,
        followUps: List<String>,
    ): Result<Unit> {
        val msgRef = messagesCol(userId, conversationId).document(messageId)
        return try {
            requireAuthorizedUser(userId)
            val safeFollowUps = followUps
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(MAX_FOLLOW_UPS)
            msgRef.update(
                mapOf(
                    "followUps" to safeFollowUps,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, msgRef.path)
            Result.failure(e)
        }
    }

    suspend fun updateMessageContent(
        userId: String,
        conversationId: String,
        messageId: String,
        content: String,
        followUps: List<String>,
    ): Result<Unit> {
        val msgRef = messagesCol(userId, conversationId).document(messageId)
        val convRef = conversationsCol(userId).document(conversationId)
        return try {
            requireAuthorizedUser(userId)
            val safeContent = content.trim().ifEmpty { "…" }.take(MAX_CONTENT_LEN)
            val safeFollowUps = followUps.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_FOLLOW_UPS)
            val preview = safeContent
                .replace(Regex("[#*`_>\\n]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(MAX_PREVIEW_LEN)
            val batch = db.batch()
            batch.update(
                msgRef,
                mapOf(
                    "content" to safeContent,
                    "followUps" to safeFollowUps,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.update(
                convRef,
                mapOf(
                    "lastMessagePreview" to preview,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, msgRef.path)
            Result.failure(e)
        }
    }

    suspend fun renameConversation(
        userId: String,
        conversationId: String,
        newTitle: String,
    ): Result<Unit> {
        val convRef = conversationsCol(userId).document(conversationId)
        return try {
            requireAuthorizedUser(userId)
            val safeTitle = sanitizeTitle(newTitle)
            convRef.update(
                mapOf(
                    "title" to safeTitle,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, convRef.path)
            Result.failure(e)
        }
    }

    suspend fun setPinned(
        userId: String,
        conversationId: String,
        pinned: Boolean,
    ): Result<Unit> {
        val convRef = conversationsCol(userId).document(conversationId)
        return try {
            requireAuthorizedUser(userId)
            convRef.update(
                mapOf(
                    "pinned" to pinned,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, convRef.path)
            Result.failure(e)
        }
    }

    suspend fun deleteConversation(
        userId: String,
        conversationId: String,
    ): Result<Unit> {
        val convRef = conversationsCol(userId).document(conversationId)
        return try {
            requireAuthorizedUser(userId)
            val messagesSnapshot = messagesCol(userId, conversationId).get().await()
            // Batch delete messages in chunks under Firestore's 500-write batch limit
            val docs = messagesSnapshot.documents
            for (chunk in docs.chunked(400)) {
                val batch = db.batch()
                chunk.forEach { batch.delete(it.reference) }
                batch.commit().await()
            }
            convRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, convRef.path)
            Result.failure(e)
        }
    }

    private fun sanitizeTitle(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\"'\\n\\r]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.', '!', '?')
        return if (cleaned.isEmpty()) "New search" else cleaned.take(MAX_TITLE_LEN)
    }
}
