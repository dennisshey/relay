package com.sidephone.aviary.data

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Result of recording a message, including the authoritative [ConversationEntity] the row was
 * stored under (which may have a different id than the caller's pre-restore snapshot).
 */
sealed interface RecordMessageOutcome {
    data class Inserted(val rowId: Long, val conversation: ConversationEntity) : RecordMessageOutcome
    data class Skipped(val conversation: ConversationEntity?) : RecordMessageOutcome
}

/**
 * Result of replacing a message's reaction map by external id: [previous] is the row before
 * writing (for diffing newly added reactions) and [conversation] is the authoritative post-restore
 * conversation the row belongs to.
 */
data class ReactionUpdateResult(
    val previous: MessageEntity,
    val conversation: ConversationEntity?,
)

/**
 * The single store behind the unified inbox. Transports feed it; the UI reads it.
 */
class UnifiedRepository internal constructor(
    private val conversationsDao: ConversationDao,
    private val messagesDao: MessageDao,
    private val linkPreviewsDao: LinkPreviewDao,
    private val transactionRunner: suspend (suspend () -> Any?) -> Any?,
) {
    constructor(db: AviaryDatabase) : this(
        db.conversations(),
        db.messages(),
        db.linkPreviews(),
        { block -> db.withTransaction { block() } },
    )

    private val restoreLock = Mutex()

    fun conversations(): Flow<List<ConversationEntity>> = conversationsDao.all()
    fun archivedConversations(): Flow<List<ConversationEntity>> = conversationsDao.archived()
    fun allNonHiddenConversations(): Flow<List<ConversationEntity>> = conversationsDao.allNonHidden()
    fun conversation(id: Long): Flow<ConversationEntity?> = conversationsDao.byId(id)
    fun messages(conversationId: Long): Flow<List<MessageEntity>> =
        messagesDao.forConversation(conversationId)

    /** The latest [limit] messages (oldest-first) — a growing window for thread pagination. */
    fun messagesPaged(conversationId: Long, limit: Int): Flow<List<MessageEntity>> =
        messagesDao.forConversationPaged(conversationId, limit)

    fun mediaForConversation(conversationId: Long): Flow<List<MessageEntity>> =
        messagesDao.mediaForConversation(conversationId)

    suspend fun getConversation(id: Long): ConversationEntity? = conversationsDao.get(id)

    /**
     * An existing (non-group, non-hidden) conversation whose address is the same phone number,
     * matched on the last 10 digits. Used to fold an incoming iMessage into the person's existing
     * SMS thread instead of spawning a duplicate — so the thread converts to iMessage in place.
     */
    suspend fun conversationForPhone(number: String): ConversationEntity? {
        val key = number.filter { it.isDigit() }.takeLast(10)
        if (key.length < 7) return null
        return conversationsDao.allList().firstOrNull {
            !it.isGroup && it.address.filter { c -> c.isDigit() }.takeLast(10) == key
        }
    }

    suspend fun markRead(conversationId: Long) = conversationsDao.markRead(conversationId)

    suspend fun markUnread(conversationId: Long) = conversationsDao.markUnread(conversationId)

    /**
     * Delete a conversation (local only): drop its messages and TOMBSTONE it (hidden) rather than
     * removing the row, so a re-delivered/re-synced OLD message can't resurrect it. A genuinely new
     * message (timestamp after the deletion) un-hides it, matching how Messages/Signal behave.
     */
    suspend fun deleteConversation(conversationId: Long) {
        messagesDao.deleteForConversation(conversationId)
        conversationsDao.hide(conversationId, System.currentTimeMillis())
    }

    /** Delete a single message (local only). */
    suspend fun deleteMessage(messageId: Long) = messagesDao.deleteById(messageId)

    suspend fun setCategory(conversationId: Long, category: InboxCategory) =
        conversationsDao.setCategory(conversationId, category)

    /** Find or create the conversation row for a transport-scoped external id. */
    /** Remove all conversations + messages for a transport (used to reset a source). */
    suspend fun clearTransport(transportId: String) {
        messagesDao.deleteTransport(transportId)
        conversationsDao.deleteTransport(transportId)
    }

    suspend fun setConversationTitle(id: Long, title: String) =
        conversationsDao.setTitle(id, title)

    /** Set (or clear, with null) a group's real name — shown instead of the member-list title. */
    suspend fun setGroupName(id: Long, groupName: String?) =
        conversationsDao.setGroupName(id, groupName?.takeIf { it.isNotBlank() })

    /** Set a group's protocol id (iMessage's `gid`). */
    suspend fun setGroupId(id: Long, groupId: String?) =
        conversationsDao.setGroupId(id, groupId?.takeIf { it.isNotBlank() })

    /** The thread for a protocol group id, regardless of who is currently in the group. */
    suspend fun conversationByGroupId(transportId: String, groupId: String): ConversationEntity? =
        conversationsDao.byGroupId(transportId, groupId)

    /**
     * Move a single already-stored message into [conversationId]. Repairs rows filed under the
     * wrong thread — a group message that an earlier build's phone-number merge swallowed into a
     * member's 1:1 thread lands back in the group when Apple re-delivers it. Returns true if the
     * message moved.
     */
    suspend fun relocateMessage(transportId: String, externalId: String, conversationId: Long): Boolean {
        val m = messagesDao.getByExternal(transportId, externalId) ?: return false
        if (m.conversationId == conversationId) return false
        messagesDao.reassignMessage(m.id, conversationId)
        // recordMessage will no-op on the duplicate insert, so carry the preview/timestamp over
        // here — otherwise a repaired thread sits on a stale preview until its next new message.
        val target = conversationsDao.get(conversationId)
        if (target != null && m.timestamp >= target.lastMessageAt) {
            val preview = m.body.ifBlank { mediaLabel(m.mediaType) }
            conversationsDao.touch(conversationId, m.timestamp, preview.take(120), 0)
        }
        return true
    }

    suspend fun setConversationAddress(id: Long, address: String) =
        conversationsDao.setAddress(id, address)

    suspend fun conversationByExternal(transportId: String, externalId: String): ConversationEntity? =
        conversationsDao.byExternal(transportId, externalId)

    suspend fun conversationsForTransport(transportId: String): List<ConversationEntity> =
        conversationsDao.forTransport(transportId)

    suspend fun setConversationExternalId(id: Long, externalId: String) =
        conversationsDao.setExternalId(id, externalId)

    suspend fun messageByExternal(transportId: String, externalId: String): MessageEntity? =
        messagesDao.getByExternal(transportId, externalId)

    suspend fun latestIncomingExternalId(conversationId: Long): String? =
        messagesDao.latestIncomingExternalId(conversationId)

    /** Upgrade a still-PENDING message to [status] (usually SENT), without clobbering a
     *  DELIVERED/READ that raced in before the send call returned. */
    suspend fun upgradeFromPending(messageId: Long, status: MessageStatus) {
        if (messagesDao.statusOf(messageId) == MessageStatus.PENDING)
            messagesDao.setStatus(messageId, status)
    }

    suspend fun editMessageByExternal(transportId: String, externalId: String, body: String) =
        messagesDao.updateBodyByExternal(transportId, externalId, body)

    suspend fun deleteMessageByExternal(transportId: String, externalId: String) =
        messagesDao.deleteByExternal(transportId, externalId)

    /** Delete a message and any multi-attachment sibling rows (`<base>#1`, `<base>#2`, …). */
    suspend fun deleteMessageWithAttachmentsByExternal(transportId: String, externalId: String) {
        val base = externalId.substringBefore("#")
        messagesDao.deleteByExternalWithAttachments(transportId, base, escapeLikeQuery(base))
    }

    /**
     * Fold [sourceId] into [targetId]: move its messages over, carry across the later
     * activity/preview/unread and any blocked/pinned flags, and delete the source row.
     * A live target thread is never archived just because a duplicate source was archived.
     */
    suspend fun mergeConversations(targetId: Long, sourceId: Long) {
        if (targetId == sourceId) return
        inTransaction {
            val target = conversationsDao.get(targetId) ?: return@inTransaction
            val source = conversationsDao.get(sourceId) ?: return@inTransaction
            messagesDao.reassignConversation(sourceId, targetId)
            if (source.lastMessageAt > target.lastMessageAt) {
                conversationsDao.touch(targetId, source.lastMessageAt, source.lastPreview, source.unreadCount)
            } else if (source.unreadCount > 0) {
                conversationsDao.touch(targetId, target.lastMessageAt, target.lastPreview, source.unreadCount)
            }
            if (source.blocked && !target.blocked) conversationsDao.setBlocked(targetId, true)
            if (source.pinned && !target.pinned) conversationsDao.setPinned(targetId, true)
            conversationsDao.deleteById(sourceId)
        }
    }

    /**
     * Collapse duplicate 1:1 threads for the same phone number across transports (e.g. an SMS
     * thread and an iMessage thread for one person) into a single thread — no message is lost.
     * The SMS thread is preferred as the survivor because both SMS and folded-in iMessages route
     * back to it, keeping the conversation unified going forward.
     */
    suspend fun mergePhoneDuplicates() {
        // Groups are excluded via [isGroup], not a "group:" prefix test: an iMessage group is keyed
        // by its ";"-joined participant list, so its address ENDS in a member's phone number. A
        // prefix-only test let every such group match that member's 1:1 thread and get merged into
        // it — the group's messages moved into the 1:1 and the group row was deleted, on every
        // launch. Two groups sharing a trailing member collapsed together the same way.
        val convos = conversationsDao.allList().filter { !it.isGroup }
        val byNumber = LinkedHashMap<String, MutableList<ConversationEntity>>()
        for (c in convos) {
            val key = c.address.filter { it.isDigit() }.takeLast(10)
            if (key.length < 10) continue // only merge real phone numbers
            byNumber.getOrPut(key) { mutableListOf() }.add(c)
        }
        for ((_, group) in byNumber) {
            if (group.size < 2) continue
            val target = group.filter { it.transportId == "sms" }.maxByOrNull { it.lastMessageAt }
                ?: group.maxByOrNull { it.lastMessageAt } ?: continue
            for (c in group) if (c.id != target.id) mergeConversations(target.id, c.id)
        }
    }

    suspend fun upsertConversation(
        transportId: String,
        externalId: String,
        address: String,
        title: String,
        category: InboxCategory,
    ): ConversationEntity {
        // Title is set on creation only; later renames go through setConversationTitle
        // so a resolved contact/group name isn't clobbered by the next message's placeholder.
        conversationsDao.byExternal(transportId, externalId)?.let { return it }
        val id = conversationsDao.insert(
            ConversationEntity(
                transportId = transportId,
                externalId = externalId,
                address = address,
                title = title,
                category = category,
            )
        )
        // Insert may IGNORE on a concurrent race; re-read either way.
        return if (id > 0) conversationsDao.get(id)!!
        else conversationsDao.byExternal(transportId, externalId)!!
    }

    /**
     * Record a message. Deduplicates on (transportId, externalId) so transport
     * re-syncs are safe. Bumps the conversation preview/unread counters.
     *
     * Serialized with [restoreBackupSnapshot] and executed inside one transaction. When
     * [expectedConversation] is provided, verifies that [MessageEntity.conversationId] still
     * belongs to the same (transportId, externalId) and re-resolves it if a restore replaced rows
     * after the caller loaded the conversation.
     */
    suspend fun recordMessage(
        m: MessageEntity,
        countUnread: Boolean = !m.outgoing,
        expectedConversation: ConversationEntity? = null,
    ): Long = when (val outcome = recordMessageWithConversation(m, countUnread, expectedConversation)) {
        is RecordMessageOutcome.Inserted -> outcome.rowId
        is RecordMessageOutcome.Skipped -> -1L
    }

    /**
     * Record a message and return the authoritative [ConversationEntity] it was stored under.
     * Callers that post notifications must use the returned conversation rather than a snapshot
     * loaded before a concurrent backup restore reassigned conversation ids.
     */
    suspend fun recordMessageWithConversation(
        m: MessageEntity,
        countUnread: Boolean = !m.outgoing,
        expectedConversation: ConversationEntity? = null,
    ): RecordMessageOutcome = restoreLock.withLock {
        inTransaction {
            val convo = resolveConversationForMessage(m.conversationId, expectedConversation)
                ?: return@inTransaction RecordMessageOutcome.Skipped(null)
            val target = if (m.conversationId == convo.id) m else m.copy(conversationId = convo.id)
            val stored = withFirstAttemptAt(target)
            val rowId = messagesDao.insert(stored)
            if (rowId <= 0) return@inTransaction RecordMessageOutcome.Skipped(convo)
            // A deleted (hidden) thread stays hidden for old re-deliveries, but a genuinely new
            // message (after the deletion) brings it back.
            if (convo.hidden && stored.timestamp > convo.hiddenAt) conversationsDao.unhide(convo.id)
            val preview = stored.body.ifBlank { mediaLabel(stored.mediaType) }
            if (stored.timestamp >= convo.lastMessageAt) {
                conversationsDao.touch(
                    id = convo.id,
                    at = stored.timestamp,
                    preview = preview.take(120),
                    unreadDelta = if (countUnread) 1 else 0,
                )
                // The inbox dot follows the newest message's transport (e.g. an SMS thread whose last
                // message went out over iMessage shows blue).
                if (stored.transportId != convo.lastTransportId) {
                    conversationsDao.setLastTransport(convo.id, stored.transportId)
                }
            } else if (countUnread) {
                conversationsDao.touch(convo.id, convo.lastMessageAt, convo.lastPreview, 1)
            }
            val updated = conversationsDao.get(convo.id) ?: convo
            RecordMessageOutcome.Inserted(rowId, updated)
        }
    }

    private suspend fun resolveConversationForMessage(
        conversationId: Long,
        expected: ConversationEntity?,
    ): ConversationEntity? {
        val current = conversationsDao.get(conversationId)
        if (expected == null) return current
        if (current != null &&
            current.transportId == expected.transportId &&
            current.externalId == expected.externalId
        ) {
            return current
        }
        conversationsDao.byExternal(expected.transportId, expected.externalId)?.let { return it }
        val newId = conversationsDao.insert(
            expected.copy(
                id = 0,
                lastMessageAt = 0,
                lastPreview = "",
                unreadCount = 0,
            )
        )
        return if (newId > 0) conversationsDao.get(newId)
        else conversationsDao.byExternal(expected.transportId, expected.externalId)
    }

    suspend fun setSentResult(id: Long, externalId: String?, status: MessageStatus) =
        messagesDao.setSentResult(id, externalId, status)

    suspend fun deleteOrphanOptimisticDuplicates(transportId: String) =
        messagesDao.deleteOrphanOptimisticDuplicates(transportId)

    suspend fun repairLiteralNulls(transportId: String) =
        messagesDao.repairLiteralNulls(transportId)

    suspend fun stripPlaceholderChars() = messagesDao.stripPlaceholderChars()

    /** Replace a message's whole reaction map (JSON {"sender":"emoji"}); no-op if unchanged.
     *  Serialized with [restoreLock] and returns the pre-update message + authoritative conversation. */
    suspend fun setReactionsByExternal(
        transportId: String,
        externalId: String,
        reactions: String?,
    ): ReactionUpdateResult? = restoreLock.withLock {
        inTransaction {
            val msg = messagesDao.getByExternal(transportId, externalId) ?: return@inTransaction null
            if (msg.reactions != reactions) {
                messagesDao.setReactions(msg.id, reactions)
            }
            ReactionUpdateResult(msg, conversationsDao.get(msg.conversationId))
        }
    }

    /** Repair sender attribution when a transport learns participant identities after insertion. */
    suspend fun setSenderByExternal(transportId: String, externalId: String, sender: String) {
        val msg = messagesDao.getByExternal(transportId, externalId) ?: return
        if (msg.sender != sender) messagesDao.setSender(msg.id, sender)
    }

    suspend fun pendingAttachmentPaths(): Set<String> =
        (messagesDao.outgoingWithStatus(MessageStatus.PENDING) +
            messagesDao.outgoingWithStatus(MessageStatus.FAILED))
            .mapNotNull { it.mediaPath }.toSet()

    /** Outgoing messages that failed to send — the offline outbox, oldest first. */
    suspend fun failedOutgoing(): List<MessageEntity> =
        messagesDao.outgoingWithStatus(MessageStatus.FAILED)

    /** Reactive list of failed outgoing message ids, backed by index_messages_outgoing_status. */
    fun failedOutgoingIds(): Flow<List<Long>> =
        messagesDao.observeOutgoingIdsWithStatus(MessageStatus.FAILED)

    /** Outgoing rows still marked in-flight. There is no SENDING status; PENDING is that state. */
    suspend fun pendingOutgoing(): List<MessageEntity> =
        messagesDao.outgoingWithStatus(MessageStatus.PENDING)

    suspend fun message(id: Long): MessageEntity? = messagesDao.byId(id)

    /** ACIs of people seen in your Signal group chats (for starting a 1:1 with a member). */
    suspend fun signalGroupMemberAcis(): List<String> = messagesDao.signalGroupMemberAcis()

    suspend fun setMuted(conversationId: Long, muted: Boolean) =
        conversationsDao.setMuted(conversationId, muted)

    suspend fun setArchived(conversationId: Long, archived: Boolean) =
        conversationsDao.setArchived(conversationId, archived)

    suspend fun setPinned(conversationId: Long, pinned: Boolean) =
        conversationsDao.setPinned(conversationId, pinned)

    suspend fun setBlocked(conversationId: Long, blocked: Boolean) =
        conversationsDao.setBlocked(conversationId, blocked)

    suspend fun setDraft(conversationId: Long, draft: String) =
        conversationsDao.setDraft(conversationId, draft)

    /** Conversation ids whose messages contain [query] — content search for the inbox. */
    suspend fun searchMessageConversations(query: String): List<Long> =
        messagesDao.conversationIdsMatching(escapeLikeQuery(query))

    /** Matching messages across all conversations, newest first. */
    suspend fun searchMessageHits(query: String): List<MessageSearchHit> =
        messagesDao.searchHits(escapeLikeQuery(query))

    /** Matching message ids in a single conversation, oldest first. */
    suspend fun searchMessageIdsInConversation(conversationId: Long, query: String): List<Long> =
        messagesDao.searchIdsInConversation(conversationId, escapeLikeQuery(query))

    /** Number of messages at or after [message] in its conversation, for loading enough pages. */
    suspend fun countMessagesFrom(conversationId: Long, message: MessageEntity): Int =
        messagesDao.countFromMessage(conversationId, message.timestamp, message.id)

    /** Snapshot the entire local database (plus on-disk attachment bytes) for encrypted backup. */
    suspend fun exportBackupSnapshot(): BackupSnapshot {
        val raw = inTransaction {
            BackupSnapshot(
                conversations = conversationsDao.allSnapshot(),
                messages = messagesDao.allSnapshot(),
                linkPreviews = linkPreviewsDao.allSnapshot(),
            )
        }
        return LocalBackup.packAttachments(raw)
    }

    /** Replace the local database atomically with a decrypted backup snapshot, restoring any
     *  bundled attachment files into [mediaStore] when provided. Holds [restoreLock] across
     *  attachment extraction as well as the DB transaction so an inbound message cannot land
     *  while attachments are being written and then be wiped by `deleteAll()`. */
    suspend fun restoreBackupSnapshot(
        snapshot: BackupSnapshot,
        mediaStore: MediaStore? = null,
        onAttachmentSaved: ((String) -> Unit)? = null,
    ) {
        restoreLock.withLock {
            val prepared = if (mediaStore != null) {
                LocalBackup.restoreAttachments(snapshot, mediaStore, onAttachmentSaved)
            } else {
                snapshot
            }
            inTransaction {
                messagesDao.deleteAll()
                conversationsDao.deleteAll()
                linkPreviewsDao.deleteAll()
                if (prepared.conversations.isNotEmpty()) conversationsDao.insertAll(prepared.conversations)
                if (prepared.messages.isNotEmpty()) messagesDao.insertAll(prepared.messages)
                if (prepared.linkPreviews.isNotEmpty()) linkPreviewsDao.insertAll(prepared.linkPreviews)
            }
        }
    }

    /** Body of a message identified by its transport-local id, for reply previews. */
    suspend fun bodyForExternal(transportId: String, externalId: String): String? =
        messagesDao.getByExternal(transportId, externalId)?.let { it.body.ifBlank { mediaLabel(it.mediaType) } }

    /** Add or remove a tapback/reaction on a target message (one per person). */
    suspend fun applyReaction(
        transportId: String, targetExternalId: String, from: String, emoji: String?, remove: Boolean,
    ) = restoreLock.withLock {
        inTransaction {
            val msg = messagesDao.getByExternal(transportId, targetExternalId) ?: return@inTransaction
            val map = org.json.JSONObject(msg.reactions ?: "{}")
            if (remove || emoji.isNullOrEmpty()) map.remove(from) else map.put(from, emoji)
            messagesDao.setReactions(msg.id, if (map.length() == 0) null else map.toString())
        }
    }

    /**
     * Find an earlier message in [expectedConversation] matched by [matcher] (given messages newest
     * first) and apply or remove a reaction from [from]. Returns the authoritative conversation and
     * updated message when matched, or null when nothing matched.
     */
    suspend fun applyReactionMatching(
        expectedConversation: ConversationEntity,
        from: String,
        emoji: String?,
        remove: Boolean,
        matcher: (List<MessageEntity>) -> MessageEntity?,
    ): Pair<ConversationEntity, MessageEntity>? = restoreLock.withLock {
        inTransaction {
            val current = conversationsDao.get(expectedConversation.id)
            val convo = if (current != null &&
                current.transportId == expectedConversation.transportId &&
                current.externalId == expectedConversation.externalId
            ) {
                current
            } else {
                conversationsDao.byExternal(expectedConversation.transportId, expectedConversation.externalId)
            } ?: return@inTransaction null
            val recent = messagesDao.recentForConversation(convo.id, limit = 200)
            val target = matcher(recent) ?: return@inTransaction null
            val map = org.json.JSONObject(target.reactions ?: "{}")
            if (remove || emoji.isNullOrEmpty()) map.remove(from) else map.put(from, emoji)
            val updated = if (map.length() == 0) null else map.toString()
            messagesDao.setReactions(target.id, updated)
            convo to target.copy(reactions = updated)
        }
    }

    suspend fun setMessageStatus(id: Long, status: MessageStatus) =
        messagesDao.setStatus(id, status)

    /** Recipient read-receipt sweep: mark outgoing messages up to [timestamp] as Seen/Read. */
    suspend fun markOutgoingReadUpTo(conversationId: Long, timestamp: Long) =
        messagesDao.markOutgoingReadUpTo(conversationId, timestamp)

    /** Marks an outgoing message delivered (forward-only; never downgrades a Read). */
    suspend fun markDelivered(transportId: String, externalId: String) =
        advanceStatusByExternal(transportId, externalId, MessageStatus.DELIVERED)

    suspend fun setStatusByExternal(transportId: String, externalId: String, status: MessageStatus) =
        messagesDao.setStatusByExternal(transportId, externalId, status)

    suspend fun statusByExternal(transportId: String, externalId: String): MessageStatus? =
        messagesDao.statusOfExternal(transportId, externalId)

    /** Re-read the row and write inside one transaction so a receipt cannot be overwritten. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> inTransaction(block: suspend () -> T): T = transactionRunner { block() } as T

    /** Advance a sent message's delivery status FORWARD only (SENT→DELIVERED→READ by ordinal),
     *  so a late/out-of-order receipt never downgrades it. Compared in Kotlin because Room
     *  persists the enum by name, not ordinal. */
    suspend fun advanceStatusByExternal(transportId: String, externalId: String, status: MessageStatus) {
        val current = messagesDao.statusOfExternal(transportId, externalId) ?: return
        if (current.ordinal < status.ordinal)
            messagesDao.setStatusByExternal(transportId, externalId, status)
    }

    /**
     * The preview for [url], fetching it once if we haven't already. Returns null when the link
     * has nothing to show. The fetch reaches the linked site, so callers should only ask for
     * links the user is actually looking at.
     */
    suspend fun linkPreview(url: String): LinkPreviewEntity? {
        linkPreviewsDao.get(url)?.let { return if (it.failed) null else it }
        val fetched = LinkPreviews.fetch(url)
        val row = if (fetched == null || fetched.isEmpty) {
            LinkPreviewEntity(url = url, fetchedAt = System.currentTimeMillis(), failed = true)
        } else {
            LinkPreviewEntity(
                url = url,
                title = fetched.title,
                description = fetched.description,
                imageUrl = fetched.imageUrl,
                siteName = fetched.siteName,
                fetchedAt = System.currentTimeMillis(),
            )
        }
        linkPreviewsDao.put(row)
        return row.takeIf { !it.failed }
    }

    suspend fun knownExternalIds(transportId: String): Set<String> =
        messagesDao.knownExternalIds(transportId).toSet()
}

/**
 * Stamp [MessageEntity.firstAttemptAt] the first time an outgoing row is stored. A timestamp of 0
 * is not a real attempt time. Rows that already have one, and incoming rows, are left alone.
 */
internal fun withFirstAttemptAt(message: MessageEntity, now: Long = System.currentTimeMillis()): MessageEntity {
    if (!message.outgoing || message.firstAttemptAt != null) return message
    val started = message.timestamp.takeIf { it > 0L } ?: now
    return message.copy(firstAttemptAt = started)
}

/** Escape SQLite LIKE wildcards (`\`, `%`, `_`) for use with `ESCAPE '\'`. */
internal fun escapeLikeQuery(query: String): String =
    query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

/** Inbox preview label for an attachment-only message. */
fun mediaLabel(mediaType: String?): String = when {
    mediaType == null -> ""
    mediaType.startsWith("image/") -> "📷 Photo"
    mediaType.startsWith("video/") -> "🎥 Video"
    mediaType.startsWith("audio/") -> "🎤 Voice message"
    else -> "📎 Attachment"
}
