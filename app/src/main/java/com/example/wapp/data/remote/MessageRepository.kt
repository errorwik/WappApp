package com.example.wapp.data.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.example.wapp.InputValidator
import com.example.wapp.TransactionRecord
import com.example.wapp.TransactionStatus
import com.example.wapp.WappNotificationHelper
import com.example.wapp.data.local.dao.MessageDao
import com.example.wapp.data.local.entity.AgentConnectionEntity
import com.example.wapp.data.local.entity.ConnectionStatuses
import com.example.wapp.data.local.entity.ConversationEntity
import com.example.wapp.data.local.entity.ConversationStatuses
import com.example.wapp.data.local.entity.MessageEntity
import com.example.wapp.data.local.entity.MessageKinds
import com.example.wapp.data.local.entity.MessageSyncStates
import com.example.wapp.data.local.entity.MessageTypes
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

data class AgentDirectoryLookup(
    val uid: String,
    val agentCode: String,
    val displayName: String
)

class MessageRepository(
    private val appContext: Context,
    private val messageDao: MessageDao,
    private val db: FirebaseFirestore?,
    private val auth: FirebaseAuth?,
    private val displayNameProvider: () -> String,
    private val emailProvider: () -> String
) {
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listenerLock = Any()
    private var requestsListener: ListenerRegistration? = null
    private var conversationsListener: ListenerRegistration? = null
    private var activeThreadListener: ListenerRegistration? = null
    private var listeningUid: String? = null
    private var listeningConvId: String? = null
    private var lastRequestSentAtMs: Long = 0L
    private var hasSeenInitialRequestsSnapshot = false
    private val notifiedMessageIds = LinkedHashSet<String>()
    private val flushMutex = Mutex()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var wasNetworkConnected: Boolean = true

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    companion object {
        const val SELF_LOCAL_ID = "self_local"
        const val MAX_MESSAGE_LENGTH = 1500
        const val MAX_PREVIEW_LENGTH = 120
        const val DEFAULT_PAGE_SIZE = 50
        private const val REQUEST_COOLDOWN_MS = 3_000L
        private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private const val TAG = "MessageRepository"

        private val AGENT_CODE_REGEX = Regex("^WAPP-[A-Z0-9]{4}-[A-Z0-9]{2}$")
        private val GHANA_PHONE_REGEX = Regex("(?<!\\d)(?:\\+233|0)[235]\\d{8}(?!\\d)")

        private val ALLOWED_RECEIPT_STATUSES = setOf(
            "PENDING", "PROCESSING", "SUCCESS", "FAILED", "CANCELLED", "UNKNOWN"
        )

        fun agentCodeForUid(uid: String): String {
            val clean = uid.trim().ifEmpty { "local-agent" }
            val digest = sha256Bytes(clean)
            val sb = StringBuilder("WAPP-")
            for (i in 0 until 4) {
                val idx = (digest[i].toInt() and 0xFF) % CODE_ALPHABET.length
                sb.append(CODE_ALPHABET[idx])
            }
            sb.append('-')
            for (i in 4 until 6) {
                val idx = (digest[i].toInt() and 0xFF) % CODE_ALPHABET.length
                sb.append(CODE_ALPHABET[idx])
            }
            return sb.toString()
        }

        fun emailHash(rawEmail: String): String {
            val normalized = rawEmail.trim().lowercase(Locale.US)
            return sha256Hex(normalized)
        }

        fun isValidAgentCode(raw: String): Boolean {
            return AGENT_CODE_REGEX.matches(normalizeAgentCode(raw))
        }

        fun normalizeAgentCode(raw: String): String {
            return raw.trim().uppercase(Locale.US).replace(" ", "")
        }

        fun sortedPairId(uidA: String, uidB: String): String {
            return if (uidA < uidB) "${uidA}_${uidB}" else "${uidB}_${uidA}"
        }

        fun selfConversationId(uid: String?): String {
            val clean = uid?.trim().orEmpty()
            return if (clean.isEmpty()) SELF_LOCAL_ID else "self_$clean"
        }

        fun directConversationId(requestId: String): String {
            return "dm_$requestId"
        }

        fun isSelfConversation(conversationId: String): Boolean {
            return conversationId == SELF_LOCAL_ID || conversationId.startsWith("self_")
        }

        fun extractFirstGhanaPhone(text: String): String? {
            val match = GHANA_PHONE_REGEX.find(text)?.value ?: return null
            val check = InputValidator.validateGhanaPhone(match)
            return if (check.isValid) check.normalizedForUssd else match
        }

        fun extractAllGhanaPhoneRanges(text: String): List<Pair<IntRange, String>> {
            return GHANA_PHONE_REGEX.findAll(text).mapNotNull { result ->
                val check = InputValidator.validateGhanaPhone(result.value)
                if (check.isValid) {
                    result.range to check.normalizedForUssd
                } else {
                    null
                }
            }.toList()
        }

        fun buildPreviewText(body: String, messageType: String): String {
            val singleLine = body.replace('\n', ' ').replace('\r', ' ').trim()
            val prefixed = if (messageType == MessageTypes.RECEIPT) "Receipt: $singleLine" else singleLine
            return if (prefixed.length <= MAX_PREVIEW_LENGTH) {
                prefixed
            } else {
                prefixed.take(MAX_PREVIEW_LENGTH - 1).trimEnd() + "…"
            }
        }

        fun buildReceiptBody(tx: TransactionRecord): String {
            val formattedAmount = InputValidator.formatPesewas(tx.amountPesewas)
            val phonePart = tx.phone.trim().ifBlank { "-" }
            val refPart = tx.reference.trim().takeIf { it.isNotBlank() }?.let { " · Ref: $it" }.orEmpty()
            return "${tx.type} · GHS $formattedAmount · $phonePart · ${tx.status.name}$refPart"
                .take(MAX_MESSAGE_LENGTH)
        }

        private fun sha256Bytes(input: String): ByteArray {
            return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        }

        private fun sha256Hex(input: String): String {
            val bytes = sha256Bytes(input)
            val hexChars = CharArray(bytes.size * 2)
            val digits = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                hexChars[i * 2] = digits[v ushr 4]
                hexChars[i * 2 + 1] = digits[v and 0x0F]
            }
            return String(hexChars)
        }
    }

    fun currentUid(): String? = auth?.currentUser?.uid?.takeIf { it.isNotBlank() }

    fun activeSelfConversationId(): String = selfConversationId(currentUid())

    fun myAgentCode(): String = agentCodeForUid(currentUid() ?: SELF_LOCAL_ID)

    fun observeConversations(): Flow<List<ConversationEntity>> = messageDao.observeConversations()

    fun observeConversation(conversationId: String): Flow<ConversationEntity?> =
        messageDao.observeConversationById(conversationId)

    fun observeMessages(conversationId: String, limit: Int = DEFAULT_PAGE_SIZE): Flow<List<MessageEntity>> =
        messageDao.observeMessages(conversationId, limit.coerceIn(10, 500))

    fun observeConnections(): Flow<List<AgentConnectionEntity>> = messageDao.observeConnections()

    fun observeTotalUnreadCount(): Flow<Int> = messageDao.observeTotalUnreadCount()

    fun observePendingIncomingRequestCount(): Flow<Int> = messageDao.observePendingIncomingRequestCount()

    suspend fun getConversation(conversationId: String): ConversationEntity? =
        messageDao.getConversationById(conversationId)

    suspend fun ensureSelfConversationExists(): ConversationEntity {
        val uid = currentUid()
        val convId = selfConversationId(uid)
        val existing = messageDao.getConversationById(convId)
        if (existing != null) {
            return existing
        }
        val now = System.currentTimeMillis()
        val entity = ConversationEntity(
            id = convId,
            kind = MessageKinds.SELF,
            requestId = "",
            peerUid = uid ?: "local",
            title = "Me (Saved Notes)",
            subtitle = if (uid != null) "Private notes · Synced" else "Private notes · Offline",
            peerCode = agentCodeForUid(uid ?: SELF_LOCAL_ID),
            lastSenderUid = uid ?: "local",
            lastMessagePreview = "Save float notes, numbers & receipts here",
            lastMessageAtMillis = 0L,
            unreadCount = 0,
            pinned = true,
            status = ConversationStatuses.ACTIVE,
            blockedByUid = "",
            updatedAtMillis = now
        )
        messageDao.upsertConversation(entity)
        return entity
    }

    /**
     * Publishes the signed-in agent's exact-lookup directory entries (no plaintext email, no list).
     */
    suspend fun publishAgentDirectoryProfile(
        overrideDisplayName: String? = null
    ): Result<String> {
        val user = auth?.currentUser
            ?: return Result.failure(IllegalStateException("Sign in with Google to use your Agent Code"))
        val firestore = db
            ?: return Result.failure(IllegalStateException("Cloud messaging is unavailable offline"))
        val uid = user.uid
        val code = agentCodeForUid(uid)
        val rawName = (overrideDisplayName ?: displayNameProvider()).trim()
            .ifBlank { user.displayName?.trim().orEmpty() }
            .ifBlank { user.email?.substringBefore("@")?.trim().orEmpty() }
            .ifBlank { "Wapp Agent" }
            .take(100)
        val email = emailProvider().trim().ifBlank { user.email?.trim().orEmpty() }.lowercase(Locale.US)

        return try {
            val dirRef = firestore.collection("agentDirectory").document(code)
            val existingDir = dirRef.get().await()
            if (existingDir.exists()) {
                dirRef.update(
                    mapOf(
                        "displayName" to rawName,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                dirRef.set(
                    mapOf(
                        "uid" to uid,
                        "agentCode" to code,
                        "displayName" to rawName,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            if (email.contains("@")) {
                val hash = emailHash(email)
                val emailRef = firestore.collection("agentEmailIndex").document(hash)
                val existingIdx = emailRef.get().await()
                if (existingIdx.exists()) {
                    emailRef.update(
                        mapOf(
                            "displayName" to rawName,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                } else {
                    emailRef.set(
                        mapOf(
                            "uid" to uid,
                            "agentCode" to code,
                            "displayName" to rawName,
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
            }
            Result.success(code)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "agentDirectory/$code")
            Result.failure(e)
        }
    }

    /**
     * Looks up a target agent strictly by exact Agent Code or SHA-256 email hash,
     * then writes a deterministic PENDING request (`uidA_uidB`).
     */
    suspend fun sendConnectionRequest(rawCodeOrEmail: String): Result<AgentConnectionEntity> {
        val user = auth?.currentUser
            ?: return Result.failure(IllegalStateException("Sign in with Google to add another agent"))
        val firestore = db
            ?: return Result.failure(IllegalStateException("Cloud messaging requires an internet connection"))
        val input = rawCodeOrEmail.trim()
        if (input.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter an Agent Code (WAPP-XXXX-XX) or email address"))
        }

        val nowMs = System.currentTimeMillis()
        if (nowMs - lastRequestSentAtMs < REQUEST_COOLDOWN_MS) {
            return Result.failure(IllegalStateException("Please wait a moment before sending another request"))
        }

        val lookupPath: String
        val isEmail = input.contains("@")
        val targetDocId = if (isEmail) {
            val normalizedEmail = input.lowercase(Locale.US)
            if (!normalizedEmail.contains(".") || normalizedEmail.length < 5) {
                return Result.failure(IllegalArgumentException("Enter a valid email address"))
            }
            val hash = emailHash(normalizedEmail)
            lookupPath = "agentEmailIndex/$hash"
            hash
        } else {
            val code = normalizeAgentCode(input)
            if (!isValidAgentCode(code)) {
                return Result.failure(IllegalArgumentException("Use format WAPP-XXXX-XX or a registered email"))
            }
            lookupPath = "agentDirectory/$code"
            code
        }

        return try {
            val snap = firestore.document(lookupPath).get().await()
            if (!snap.exists()) {
                return Result.failure(IllegalStateException("No agent found for that exact code or email"))
            }
            val peerUid = snap.getString("uid")?.trim().orEmpty()
            val peerCode = snap.getString("agentCode")?.trim().orEmpty()
            val peerName = snap.getString("displayName")?.trim().orEmpty().ifBlank { "Wapp Agent" }.take(100)
            if (peerUid.isBlank() || !isValidAgentCode(peerCode)) {
                return Result.failure(IllegalStateException("Agent profile is incomplete"))
            }
            if (peerUid == user.uid) {
                return Result.failure(IllegalArgumentException("That is your own Agent Code — use Me (Saved Notes) instead"))
            }

            val reqId = sortedPairId(user.uid, peerUid)
            val reqRef = firestore.collection("agentRequests").document(reqId)
            val myName = displayNameProvider().trim()
                .ifBlank { user.displayName?.trim().orEmpty() }
                .ifBlank { user.email?.substringBefore("@")?.trim().orEmpty() }
                .ifBlank { "Wapp Agent" }
                .take(100)
            val myCode = agentCodeForUid(user.uid)

            val existing = runCatching { reqRef.get().await() }.getOrNull()
            if (existing != null && existing.exists()) {
                val status = existing.getString("status").orEmpty()
                when (status) {
                    ConnectionStatuses.ACCEPTED ->
                        return Result.failure(IllegalStateException("You are already connected with $peerName"))
                    ConnectionStatuses.PENDING ->
                        return Result.failure(IllegalStateException("A connection request with $peerName is already pending"))
                    ConnectionStatuses.BLOCKED ->
                        return Result.failure(IllegalStateException("Unable to send request to this agent"))
                    ConnectionStatuses.DECLINED -> {
                        reqRef.update(
                            mapOf(
                                "fromUid" to user.uid,
                                "toUid" to peerUid,
                                "fromName" to myName,
                                "toName" to peerName,
                                "fromCode" to myCode,
                                "toCode" to peerCode,
                                "status" to ConnectionStatuses.PENDING,
                                "blockedByUid" to FieldValue.delete(),
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    }
                }
            } else {
                val participants = listOf(user.uid, peerUid).sorted()
                reqRef.set(
                    mapOf(
                        "fromUid" to user.uid,
                        "toUid" to peerUid,
                        "fromName" to myName,
                        "toName" to peerName,
                        "fromCode" to myCode,
                        "toCode" to peerCode,
                        "participants" to participants,
                        "status" to ConnectionStatuses.PENDING,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            lastRequestSentAtMs = nowMs
            val entity = AgentConnectionEntity(
                requestId = reqId,
                fromUid = user.uid,
                toUid = peerUid,
                peerUid = peerUid,
                peerName = peerName,
                peerCode = peerCode,
                status = ConnectionStatuses.PENDING,
                blockedByUid = "",
                incoming = false,
                updatedAtMillis = nowMs,
                syncState = MessageSyncStates.SYNCED
            )
            messageDao.upsertConnection(entity)
            Result.success(entity)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, lookupPath)
            Result.failure(e)
        }
    }

    suspend fun acceptRequest(requestId: String): Result<Unit> {
        val user = auth?.currentUser
            ?: return Result.failure(IllegalStateException("Sign in required"))
        val firestore = db
            ?: return Result.failure(IllegalStateException("Offline"))
        val reqRef = firestore.collection("agentRequests").document(requestId)
        return try {
            val snap = reqRef.get().await()
            if (!snap.exists()) return Result.failure(IllegalStateException("Request no longer exists"))
            val fromUid = snap.getString("fromUid").orEmpty()
            val toUid = snap.getString("toUid").orEmpty()
            if (toUid != user.uid) {
                return Result.failure(IllegalStateException("Only the receiving agent can accept this request"))
            }
            val fromName = snap.getString("fromName").orEmpty().ifBlank { "Wapp Agent" }
            val fromCode = snap.getString("fromCode").orEmpty()
            val participants = listOf(fromUid, toUid).sorted()
            val convId = directConversationId(requestId)
            val nowMs = System.currentTimeMillis()

            reqRef.update(
                mapOf(
                    "status" to ConnectionStatuses.ACCEPTED,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            val convRef = firestore.collection("conversations").document(convId)
            val convSnap = runCatching { convRef.get().await() }.getOrNull()
            if (convSnap == null || !convSnap.exists()) {
                convRef.set(
                    mapOf(
                        "kind" to MessageKinds.DIRECT,
                        "participants" to participants,
                        "requestId" to requestId,
                        "lastSenderUid" to user.uid,
                        "lastMessagePreview" to "Connected · Say hello",
                        "lastMessageAtMillis" to nowMs,
                        "messageCount" to 0,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            messageDao.upsertConnection(
                AgentConnectionEntity(
                    requestId = requestId,
                    fromUid = fromUid,
                    toUid = toUid,
                    peerUid = fromUid,
                    peerName = fromName,
                    peerCode = fromCode,
                    status = ConnectionStatuses.ACCEPTED,
                    blockedByUid = "",
                    incoming = true,
                    updatedAtMillis = nowMs,
                    syncState = MessageSyncStates.SYNCED
                )
            )
            messageDao.upsertConversation(
                ConversationEntity(
                    id = convId,
                    kind = MessageKinds.DIRECT,
                    requestId = requestId,
                    peerUid = fromUid,
                    title = fromName,
                    subtitle = "Connected · Private",
                    peerCode = fromCode,
                    lastSenderUid = user.uid,
                    lastMessagePreview = "Connected · Say hello",
                    lastMessageAtMillis = nowMs,
                    unreadCount = 0,
                    pinned = false,
                    status = ConversationStatuses.ACTIVE,
                    blockedByUid = "",
                    updatedAtMillis = nowMs
                )
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "agentRequests/$requestId")
            Result.failure(e)
        }
    }

    suspend fun declineOrCancelRequest(requestId: String): Result<Unit> {
        val firestore = db ?: return Result.failure(IllegalStateException("Offline"))
        val reqRef = firestore.collection("agentRequests").document(requestId)
        return try {
            reqRef.update(
                mapOf(
                    "status" to ConnectionStatuses.DECLINED,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            val local = messageDao.getConnectionById(requestId)
            if (local != null) {
                messageDao.upsertConnection(
                    local.copy(
                        status = ConnectionStatuses.DECLINED,
                        blockedByUid = "",
                        updatedAtMillis = System.currentTimeMillis()
                    )
                )
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "agentRequests/$requestId")
            Result.failure(e)
        }
    }

    suspend fun blockPeer(requestId: String): Result<Unit> {
        val uid = currentUid() ?: return Result.failure(IllegalStateException("Sign in required"))
        val firestore = db ?: return Result.failure(IllegalStateException("Offline"))
        val nowMs = System.currentTimeMillis()
        return try {
            firestore.collection("agentRequests").document(requestId).update(
                mapOf(
                    "status" to ConnectionStatuses.BLOCKED,
                    "blockedByUid" to uid,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            messageDao.getConnectionById(requestId)?.let { conn ->
                messageDao.upsertConnection(
                    conn.copy(
                        status = ConnectionStatuses.BLOCKED,
                        blockedByUid = uid,
                        updatedAtMillis = nowMs
                    )
                )
            }
            messageDao.updateDirectConversationStatus(
                requestId = requestId,
                status = ConversationStatuses.BLOCKED,
                blockedByUid = uid,
                updatedAt = nowMs
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "agentRequests/$requestId")
            Result.failure(e)
        }
    }

    suspend fun unblockPeer(requestId: String): Result<Unit> {
        val uid = currentUid() ?: return Result.failure(IllegalStateException("Sign in required"))
        val firestore = db ?: return Result.failure(IllegalStateException("Offline"))
        val nowMs = System.currentTimeMillis()
        return try {
            val local = messageDao.getConnectionById(requestId)
            if (local != null && local.blockedByUid.isNotBlank() && local.blockedByUid != uid) {
                return Result.failure(IllegalStateException("Only the agent who blocked this chat can unblock it"))
            }
            firestore.collection("agentRequests").document(requestId).update(
                mapOf(
                    "status" to ConnectionStatuses.DECLINED,
                    "blockedByUid" to FieldValue.delete(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            local?.let { conn ->
                messageDao.upsertConnection(
                    conn.copy(
                        status = ConnectionStatuses.DECLINED,
                        blockedByUid = "",
                        updatedAtMillis = nowMs
                    )
                )
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "agentRequests/$requestId")
            Result.failure(e)
        }
    }

    suspend fun sendTextMessage(conversationId: String, rawText: String): Result<MessageEntity> {
        val cleanText = rawText.trim().take(MAX_MESSAGE_LENGTH)
        if (cleanText.isEmpty()) {
            return Result.failure(IllegalArgumentException("Message cannot be empty"))
        }
        return sendMessageInternal(
            conversationId = conversationId,
            messageType = MessageTypes.TEXT,
            body = cleanText,
            receipt = null
        )
    }

    suspend fun sendReceiptMessage(
        conversationId: String,
        tx: TransactionRecord
    ): Result<MessageEntity> {
        return sendMessageInternal(
            conversationId = conversationId,
            messageType = MessageTypes.RECEIPT,
            body = buildReceiptBody(tx),
            receipt = tx
        )
    }

    private suspend fun sendMessageInternal(
        conversationId: String,
        messageType: String,
        body: String,
        receipt: TransactionRecord?
    ): Result<MessageEntity> {
        val uid = currentUid() ?: "local"
        val nowMs = System.currentTimeMillis()
        val isSelf = isSelfConversation(conversationId)

        val conv = if (isSelf) {
            ensureSelfConversationExists()
        } else {
            messageDao.getConversationById(conversationId)
                ?: return Result.failure(IllegalStateException("Conversation not found"))
        }

        if (!isSelf && conv.status == ConversationStatuses.BLOCKED) {
            return Result.failure(IllegalStateException("Messaging is locked because this contact is blocked"))
        }

        val resolvedConvId = conv.id
        val safeStatus = receipt?.status?.name?.takeIf { it in ALLOWED_RECEIPT_STATUSES } ?: ""
        val message = MessageEntity(
            id = UUID.randomUUID().toString(),
            conversationId = resolvedConvId,
            senderUid = uid,
            messageType = messageType,
            body = body,
            receiptTxId = receipt?.id.orEmpty().take(128),
            receiptType = receipt?.type.orEmpty().take(60),
            receiptNumber = receipt?.phone.orEmpty().take(40),
            receiptAmountPesewas = (receipt?.amountPesewas ?: 0L).coerceAtLeast(0L),
            receiptStatus = safeStatus,
            receiptReference = receipt?.reference.orEmpty().take(80),
            clientSentAtMillis = nowMs,
            isRead = true,
            readByPeer = false,
            syncState = if (db != null && currentUid() != null) MessageSyncStates.WAITING else MessageSyncStates.SYNCED,
            createdAtMillis = nowMs,
            updatedAtMillis = nowMs
        )

        // Write locally first so offline Self Chat and queued sends feel instant
        messageDao.upsertMessage(message)
        messageDao.updateConversationPreview(
            conversationId = resolvedConvId,
            senderUid = uid,
            preview = buildPreviewText(body, messageType),
            sentAtMillis = nowMs,
            updatedAt = nowMs
        )

        // Push to Firestore immediately only when signed in and online; otherwise keep WAITING
        // and flush automatically when connectivity returns.
        val signedInUid = currentUid()
        if (db != null && signedInUid != null && resolvedConvId != SELF_LOCAL_ID) {
            if (isNetworkConnected()) {
                val pushRes = pushMessageToFirestore(conv, message, signedInUid)
                if (pushRes.isSuccess) {
                    val synced = message.copy(
                        syncState = MessageSyncStates.SYNCED,
                        updatedAtMillis = System.currentTimeMillis()
                    )
                    messageDao.updateMessageSyncState(synced.id, synced.syncState, synced.updatedAtMillis)
                    return Result.success(synced)
                }
            } else {
                ensureNetworkCallbackRegistered()
            }
        }
        return Result.success(message)
    }

    private suspend fun pushMessageToFirestore(
        conv: ConversationEntity,
        message: MessageEntity,
        signedInUid: String
    ): Result<Unit> {
        val firestore = db ?: return Result.failure(IllegalStateException("Offline"))
        val isSelf = conv.kind == MessageKinds.SELF
        val convRef = firestore.collection("conversations").document(conv.id)
        val msgRef = convRef.collection("messages").document(message.id)
        val participants = if (isSelf) {
            listOf(signedInUid)
        } else {
            listOf(signedInUid, conv.peerUid).sorted()
        }

        return try {
            val msgPayload = mutableMapOf<String, Any>(
                "conversationId" to conv.id,
                "senderUid" to signedInUid,
                "participants" to participants,
                "messageType" to message.messageType,
                "body" to message.body,
                "clientSentAtMillis" to message.clientSentAtMillis,
                "readByUids" to listOf(signedInUid),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (!isSelf) {
                msgPayload["requestId"] = conv.requestId
            }
            if (message.messageType == MessageTypes.RECEIPT) {
                if (message.receiptTxId.isNotBlank()) msgPayload["receiptTxId"] = message.receiptTxId
                if (message.receiptType.isNotBlank()) msgPayload["receiptType"] = message.receiptType
                if (message.receiptNumber.isNotBlank()) msgPayload["receiptNumber"] = message.receiptNumber
                msgPayload["receiptAmountPesewas"] = message.receiptAmountPesewas
                if (message.receiptStatus in ALLOWED_RECEIPT_STATUSES) {
                    msgPayload["receiptStatus"] = message.receiptStatus
                }
                if (message.receiptReference.isNotBlank()) {
                    msgPayload["receiptReference"] = message.receiptReference
                }
            }

            val preview = buildPreviewText(message.body, message.messageType).take(200)
            // Fail cleanly if reading the conversation doc throws (e.g. offline), so we never
            // mistakenly call batch.set() with a new createdAt on an already-existing conversation.
            val convSnap = convRef.get().await()
            val batch = firestore.batch()
            batch.set(msgRef, msgPayload)
            if (convSnap.exists()) {
                val existingCount = convSnap.getLong("messageCount") ?: 0L
                batch.update(
                    convRef,
                    mapOf(
                        "lastSenderUid" to signedInUid,
                        "lastMessagePreview" to preview,
                        "lastMessageAtMillis" to message.clientSentAtMillis,
                        "messageCount" to (existingCount + 1L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            } else {
                val convPayload = mutableMapOf<String, Any>(
                    "kind" to conv.kind,
                    "participants" to participants,
                    "lastSenderUid" to signedInUid,
                    "lastMessagePreview" to preview,
                    "lastMessageAtMillis" to message.clientSentAtMillis,
                    "messageCount" to 1L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (!isSelf) {
                    convPayload["requestId"] = conv.requestId
                }
                batch.set(convRef, convPayload)
            }
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "conversations/${conv.id}/messages/${message.id}")
            Result.failure(e)
        }
    }

    private fun isNetworkConnected(): Boolean {
        return runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching true
            val network = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    private fun ensureNetworkCallbackRegistered() {
        if (db == null) return
        synchronized(listenerLock) {
            if (networkCallback != null) return
            val cm = runCatching {
                appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            }.getOrNull() ?: return
            wasNetworkConnected = isNetworkConnected()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    wasNetworkConnected = true
                    repoScope.launch {
                        flushPendingMessages()
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    if (hasInternet && !wasNetworkConnected) {
                        wasNetworkConnected = true
                        repoScope.launch {
                            flushPendingMessages()
                        }
                    } else if (!hasInternet) {
                        wasNetworkConnected = false
                    }
                }

                override fun onLost(network: Network) {
                    wasNetworkConnected = isNetworkConnected()
                }
            }
            val registered = runCatching {
                cm.registerDefaultNetworkCallback(callback)
                true
            }.getOrDefault(false)
            if (registered) {
                networkCallback = callback
            }
        }
    }

    private fun unregisterNetworkCallbackLocked() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
    }

    suspend fun flushPendingMessages() {
        val uid = currentUid() ?: return
        if (db == null) return
        ensureNetworkCallbackRegistered()
        if (!isNetworkConnected()) return
        flushMutex.withLock {
            if (!isNetworkConnected()) return
            val pending = messageDao.getPendingMessages(limit = 50)
            for (msg in pending) {
                if (!isNetworkConnected()) break
                if (msg.conversationId == SELF_LOCAL_ID) continue
                val conv = messageDao.getConversationById(msg.conversationId) ?: continue
                if (conv.kind == MessageKinds.DIRECT && conv.status == ConversationStatuses.BLOCKED) {
                    continue
                }
                val pushRes = pushMessageToFirestore(conv, msg, uid)
                if (pushRes.isSuccess) {
                    messageDao.updateMessageSyncState(
                        msg.id,
                        MessageSyncStates.SYNCED,
                        System.currentTimeMillis()
                    )
                } else if (!isNetworkConnected()) {
                    break
                }
            }
        }
    }

    suspend fun markConversationRead(conversationId: String) {
        val nowMs = System.currentTimeMillis()
        val uid = currentUid() ?: "local"
        val unreadIncoming = messageDao.getUnreadIncomingMessages(conversationId, uid)
        messageDao.markConversationMessagesRead(conversationId, nowMs)
        messageDao.updateConversationUnreadCount(conversationId, 0, nowMs)

        val firestore = db ?: return
        val signedInUid = currentUid() ?: return
        if (conversationId == SELF_LOCAL_ID || unreadIncoming.isEmpty()) return

        try {
            val batch = firestore.batch()
            for (msg in unreadIncoming.take(50)) {
                val msgRef = firestore.collection("conversations")
                    .document(conversationId)
                    .collection("messages")
                    .document(msg.id)
                batch.update(
                    msgRef,
                    mapOf(
                        "readByUids" to FieldValue.arrayUnion(signedInUid),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            }
            batch.commit().await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "conversations/$conversationId/messages")
        }
    }

    suspend fun deleteMessage(conversationId: String, messageId: String): Result<Unit> {
        messageDao.deleteMessageById(messageId)
        val firestore = db ?: return Result.success(Unit)
        val uid = currentUid() ?: return Result.success(Unit)
        if (conversationId == SELF_LOCAL_ID) return Result.success(Unit)
        return try {
            firestore.collection("conversations")
                .document(conversationId)
                .collection("messages")
                .document(messageId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, "conversations/$conversationId/messages/$messageId")
            Result.failure(e)
        }
    }

    suspend fun loadOlderMessages(
        conversationId: String,
        beforeMillis: Long,
        limit: Int = DEFAULT_PAGE_SIZE
    ): Result<Int> {
        val firestore = db ?: return Result.success(0)
        val uid = currentUid() ?: return Result.success(0)
        if (conversationId == SELF_LOCAL_ID) return Result.success(0)
        return try {
            val snap = firestore.collection("conversations")
                .document(conversationId)
                .collection("messages")
                .whereArrayContains("participants", uid)
                .whereLessThan("clientSentAtMillis", beforeMillis)
                .orderBy("clientSentAtMillis", Query.Direction.DESCENDING)
                .limit(limit.toLong())
                .get()
                .await()
            val mapped = snap.documents.mapNotNull { mapMessageDoc(it, uid) }
            if (mapped.isNotEmpty()) {
                messageDao.upsertMessages(mapped)
            }
            Result.success(mapped.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "conversations/$conversationId/messages")
            Result.failure(e)
        }
    }

    /**
     * Attaches bounded real-time listeners for requests and conversations for the signed-in user.
     */
    fun startInboxListeners() {
        val uid = currentUid() ?: return
        val firestore = db ?: return
        ensureNetworkCallbackRegistered()
        synchronized(listenerLock) {
            if (listeningUid == uid && requestsListener != null && conversationsListener != null) {
                return
            }
            stopInboxListenersLocked()
            listeningUid = uid
            hasSeenInitialRequestsSnapshot = false

            requestsListener = firestore.collection("agentRequests")
                .whereArrayContains("participants", uid)
                .limit(50)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        val msg = handleFirestoreError(error, OperationType.LIST, "agentRequests")
                        _syncError.value = msg
                        return@addSnapshotListener
                    }
                    if (snapshot == null) return@addSnapshotListener
                    val notifyNew = hasSeenInitialRequestsSnapshot
                    hasSeenInitialRequestsSnapshot = true

                    repoScope.launch {
                        val nowMs = System.currentTimeMillis()
                        val entities = snapshot.documents.mapNotNull { doc ->
                            mapConnectionDoc(doc, uid, nowMs)
                        }
                        if (entities.isNotEmpty()) {
                            messageDao.upsertConnections(entities)
                            for (conn in entities) {
                                val convStatus = if (conn.status == ConnectionStatuses.BLOCKED) {
                                    ConversationStatuses.BLOCKED
                                } else {
                                    ConversationStatuses.ACTIVE
                                }
                                if (conn.status == ConnectionStatuses.ACCEPTED || conn.status == ConnectionStatuses.BLOCKED) {
                                    val convId = directConversationId(conn.requestId)
                                    val existingConv = messageDao.getConversationById(convId)
                                    if (existingConv == null) {
                                        messageDao.upsertConversation(
                                            ConversationEntity(
                                                id = convId,
                                                kind = MessageKinds.DIRECT,
                                                requestId = conn.requestId,
                                                peerUid = conn.peerUid,
                                                title = conn.peerName,
                                                subtitle = if (convStatus == ConversationStatuses.BLOCKED) {
                                                    "Blocked"
                                                } else {
                                                    "Connected · Private"
                                                },
                                                peerCode = conn.peerCode,
                                                lastSenderUid = conn.peerUid,
                                                lastMessagePreview = if (convStatus == ConversationStatuses.BLOCKED) {
                                                    "Conversation blocked"
                                                } else {
                                                    "Connected · Say hello"
                                                },
                                                lastMessageAtMillis = conn.updatedAtMillis,
                                                unreadCount = 0,
                                                pinned = false,
                                                status = convStatus,
                                                blockedByUid = conn.blockedByUid,
                                                updatedAtMillis = nowMs
                                            )
                                        )
                                    } else {
                                        messageDao.updateDirectConversationStatus(
                                            requestId = conn.requestId,
                                            status = convStatus,
                                            blockedByUid = conn.blockedByUid,
                                            updatedAt = nowMs
                                        )
                                    }
                                }
                            }
                        }

                        if (notifyNew) {
                            for (change in snapshot.documentChanges) {
                                if (change.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                                    val status = change.document.getString("status").orEmpty()
                                    val toUid = change.document.getString("toUid").orEmpty()
                                    if (status == ConnectionStatuses.PENDING && toUid == uid) {
                                        val senderName = change.document.getString("fromName") ?: "Another agent"
                                        WappNotificationHelper.notifyAgentRequest(
                                            context = appContext,
                                            requestId = change.document.id,
                                            senderName = senderName
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

            conversationsListener = firestore.collection("conversations")
                .whereArrayContains("participants", uid)
                .orderBy("lastMessageAtMillis", Query.Direction.DESCENDING)
                .limit(50)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        val msg = handleFirestoreError(error, OperationType.LIST, "conversations")
                        _syncError.value = msg
                        return@addSnapshotListener
                    }
                    if (snapshot == null) return@addSnapshotListener
                    repoScope.launch {
                        ensureSelfConversationExists()
                        val nowMs = System.currentTimeMillis()
                        for (doc in snapshot.documents) {
                            val kind = doc.getString("kind") ?: MessageKinds.DIRECT
                            val isSelf = kind == MessageKinds.SELF
                            val requestId = doc.getString("requestId").orEmpty()
                            val existing = messageDao.getConversationById(doc.id)
                            val lastSenderUid = doc.getString("lastSenderUid").orEmpty()
                            val preview = doc.getString("lastMessagePreview").orEmpty()
                            val lastAtMs = doc.getLong("lastMessageAtMillis") ?: 0L
                            val participants = (doc.get("participants") as? List<*>)
                                ?.mapNotNull { it as? String }
                                .orEmpty()
                            val peerUid = if (isSelf) uid else participants.firstOrNull { it != uid }.orEmpty()
                            val conn = if (requestId.isNotBlank()) messageDao.getConnectionById(requestId) else null

                            val isIncomingNew = existing != null &&
                                lastAtMs > existing.lastMessageAtMillis &&
                                lastSenderUid.isNotBlank() &&
                                lastSenderUid != uid &&
                                listeningConvId != doc.id
                            val unreadCount = if (isIncomingNew) {
                                existing.unreadCount + 1
                            } else {
                                existing?.unreadCount ?: 0
                            }

                            val entity = ConversationEntity(
                                id = doc.id,
                                kind = kind,
                                requestId = requestId,
                                peerUid = peerUid,
                                title = when {
                                    isSelf -> "Me (Saved Notes)"
                                    conn != null && conn.peerName.isNotBlank() -> conn.peerName
                                    existing != null && existing.title.isNotBlank() -> existing.title
                                    else -> "Connected Agent"
                                },
                                subtitle = when {
                                    isSelf -> "Private notes · Synced"
                                    conn?.status == ConnectionStatuses.BLOCKED -> "Blocked"
                                    else -> "Connected · Private"
                                },
                                peerCode = if (isSelf) agentCodeForUid(uid) else (conn?.peerCode ?: existing?.peerCode.orEmpty()),
                                lastSenderUid = lastSenderUid,
                                lastMessagePreview = preview,
                                lastMessageAtMillis = maxOf(lastAtMs, existing?.lastMessageAtMillis ?: 0L),
                                unreadCount = unreadCount,
                                pinned = isSelf,
                                status = if (conn?.status == ConnectionStatuses.BLOCKED) {
                                    ConversationStatuses.BLOCKED
                                } else {
                                    existing?.status ?: ConversationStatuses.ACTIVE
                                },
                                blockedByUid = conn?.blockedByUid ?: existing?.blockedByUid.orEmpty(),
                                updatedAtMillis = nowMs
                            )
                            messageDao.upsertConversation(entity)

                            if (isIncomingNew && !isSelf) {
                                val dedupeKey = "${doc.id}_$lastAtMs"
                                if (notifiedMessageIds.add(dedupeKey)) {
                                    if (notifiedMessageIds.size > 100) {
                                        notifiedMessageIds.iterator().let { it.next(); it.remove() }
                                    }
                                    WappNotificationHelper.notifyIncomingMessage(
                                        context = appContext,
                                        conversationId = doc.id,
                                        senderName = entity.title,
                                        preview = preview
                                    )
                                }
                            }
                        }
                    }
                }
        }
    }

    fun startMessageListener(conversationId: String, limit: Int = DEFAULT_PAGE_SIZE) {
        val uid = currentUid() ?: return
        val firestore = db ?: return
        if (conversationId == SELF_LOCAL_ID) return
        synchronized(listenerLock) {
            if (listeningConvId == conversationId && activeThreadListener != null) return
            activeThreadListener?.remove()
            listeningConvId = conversationId
            activeThreadListener = firestore.collection("conversations")
                .document(conversationId)
                .collection("messages")
                .whereArrayContains("participants", uid)
                .orderBy("clientSentAtMillis", Query.Direction.DESCENDING)
                .limit(limit.toLong())
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        handleFirestoreError(error, OperationType.LIST, "conversations/$conversationId/messages")
                        return@addSnapshotListener
                    }
                    if (snapshot == null) return@addSnapshotListener
                    repoScope.launch {
                        val mapped = snapshot.documents.mapNotNull { mapMessageDoc(it, uid) }
                        if (mapped.isNotEmpty()) {
                            messageDao.upsertMessages(mapped)
                            val unread = messageDao.countUnreadInConversation(conversationId, uid)
                            messageDao.updateConversationUnreadCount(
                                conversationId = conversationId,
                                unreadCount = unread,
                                updatedAt = System.currentTimeMillis()
                            )
                        }
                    }
                }
        }
    }

    fun stopMessageListener() {
        synchronized(listenerLock) {
            activeThreadListener?.remove()
            activeThreadListener = null
            listeningConvId = null
        }
    }

    fun stopListeners() {
        synchronized(listenerLock) {
            stopInboxListenersLocked()
            unregisterNetworkCallbackLocked()
            activeThreadListener?.remove()
            activeThreadListener = null
            listeningConvId = null
        }
    }

    private fun stopInboxListenersLocked() {
        requestsListener?.remove()
        requestsListener = null
        conversationsListener?.remove()
        conversationsListener = null
        listeningUid = null
        hasSeenInitialRequestsSnapshot = false
    }

    private fun mapConnectionDoc(
        doc: DocumentSnapshot,
        currentUid: String,
        fallbackNowMs: Long
    ): AgentConnectionEntity? {
        val fromUid = doc.getString("fromUid") ?: return null
        val toUid = doc.getString("toUid") ?: return null
        val incoming = toUid == currentUid
        val peerUid = if (incoming) fromUid else toUid
        val peerName = (if (incoming) doc.getString("fromName") else doc.getString("toName"))
            ?.trim().orEmpty().ifBlank { "Wapp Agent" }
        val peerCode = (if (incoming) doc.getString("fromCode") else doc.getString("toCode"))
            ?.trim().orEmpty()
        val status = doc.getString("status").orEmpty().ifBlank { ConnectionStatuses.PENDING }
        val blockedByUid = doc.getString("blockedByUid").orEmpty()
        val updatedAtMs = (doc.get("updatedAt") as? Timestamp)?.toDate()?.time ?: fallbackNowMs
        return AgentConnectionEntity(
            requestId = doc.id,
            fromUid = fromUid,
            toUid = toUid,
            peerUid = peerUid,
            peerName = peerName,
            peerCode = peerCode,
            status = status,
            blockedByUid = blockedByUid,
            incoming = incoming,
            updatedAtMillis = updatedAtMs,
            syncState = MessageSyncStates.SYNCED
        )
    }

    private fun mapMessageDoc(doc: DocumentSnapshot, currentUid: String): MessageEntity? {
        val conversationId = doc.getString("conversationId") ?: return null
        val senderUid = doc.getString("senderUid") ?: return null
        val body = doc.getString("body") ?: return null
        val sentAtMs = doc.getLong("clientSentAtMillis") ?: return null
        val readBy = (doc.get("readByUids") as? List<*>)
            ?.mapNotNull { it as? String }
            .orEmpty()
        val isMine = senderUid == currentUid
        val readByPeer = isMine && readBy.any { it != currentUid }
        val isRead = isMine || readBy.contains(currentUid)
        val createdAtMs = (doc.get("createdAt") as? Timestamp)?.toDate()?.time ?: sentAtMs
        val updatedAtMs = (doc.get("updatedAt") as? Timestamp)?.toDate()?.time ?: sentAtMs

        return MessageEntity(
            id = doc.id,
            conversationId = conversationId,
            senderUid = senderUid,
            messageType = doc.getString("messageType") ?: MessageTypes.TEXT,
            body = body,
            receiptTxId = doc.getString("receiptTxId").orEmpty(),
            receiptType = doc.getString("receiptType").orEmpty(),
            receiptNumber = doc.getString("receiptNumber").orEmpty(),
            receiptAmountPesewas = doc.getLong("receiptAmountPesewas") ?: 0L,
            receiptStatus = doc.getString("receiptStatus").orEmpty(),
            receiptReference = doc.getString("receiptReference").orEmpty(),
            clientSentAtMillis = sentAtMs,
            isRead = isRead,
            readByPeer = readByPeer,
            syncState = MessageSyncStates.SYNCED,
            createdAtMillis = createdAtMs,
            updatedAtMillis = updatedAtMs
        )
    }
}
