package com.sidephone.aviary.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lightweight in-memory Room DAO harness for unit-testing [UnifiedRepository] without Android
 * instrumentation or extra dependencies. Mirrors the Room SQL queries and unique indices.
 */
internal class InMemoryStore {
    val conversations = linkedMapOf<Long, ConversationEntity>()
    val messages = linkedMapOf<Long, MessageEntity>()
    val linkPreviews = linkedMapOf<String, LinkPreviewEntity>()
    private var nextConvoId = 1L
    private var nextMsgId = 1L
    private val txLock = Mutex()
    var onTransactionStart: (suspend () -> Unit)? = null

    val conversationDao: ConversationDao = object : ConversationDao {
        override fun all(): Flow<List<ConversationEntity>> = flowOf(
            conversations.values.filter { !it.hidden && !it.archived }
                .sortedWith(compareByDescending<ConversationEntity> { it.pinned }.thenByDescending { it.lastMessageAt })
        )

        override fun archived(): Flow<List<ConversationEntity>> = flowOf(
            conversations.values.filter { !it.hidden && it.archived }
                .sortedByDescending { it.lastMessageAt }
        )

        override fun allNonHidden(): Flow<List<ConversationEntity>> = flowOf(
            conversations.values.filter { !it.hidden }
                .sortedWith(compareByDescending<ConversationEntity> { it.pinned }.thenByDescending { it.lastMessageAt })
        )

        override suspend fun allSnapshot(): List<ConversationEntity> = conversations.values.toList()

        override suspend fun allList(): List<ConversationEntity> = conversations.values.filter { !it.hidden }

        override fun byId(id: Long): Flow<ConversationEntity?> = flowOf(conversations[id])

        override suspend fun get(id: Long): ConversationEntity? = conversations[id]

        override suspend fun byExternal(transportId: String, externalId: String): ConversationEntity? =
            conversations.values.firstOrNull { it.transportId == transportId && it.externalId == externalId }

        override suspend fun forTransport(transportId: String): List<ConversationEntity> =
            conversations.values.filter { it.transportId == transportId }

        override suspend fun insert(c: ConversationEntity): Long {
            if (conversations.values.any { it.transportId == c.transportId && it.externalId == c.externalId }) {
                return -1L
            }
            val id = if (c.id > 0) c.id else nextConvoId++
            if (id >= nextConvoId) nextConvoId = id + 1
            if (conversations.containsKey(id)) return -1L
            conversations[id] = c.copy(id = id)
            return id
        }

        override suspend fun update(c: ConversationEntity) {
            if (conversations.containsKey(c.id)) conversations[c.id] = c
        }

        override suspend fun setCategory(id: Long, category: InboxCategory) {
            conversations[id]?.let { conversations[id] = it.copy(category = category) }
        }

        override suspend fun setTitle(id: Long, title: String) {
            conversations[id]?.let { conversations[id] = it.copy(title = title) }
        }

        override suspend fun setAddress(id: Long, address: String) {
            conversations[id]?.let { conversations[id] = it.copy(address = address) }
        }

        override suspend fun markRead(id: Long) {
            conversations[id]?.let { conversations[id] = it.copy(unreadCount = 0) }
        }

        override suspend fun markUnread(id: Long) {
            conversations[id]?.let { conversations[id] = it.copy(unreadCount = 1) }
        }

        override suspend fun touch(id: Long, at: Long, preview: String, unreadDelta: Int) {
            conversations[id]?.let {
                conversations[id] = it.copy(
                    lastMessageAt = at,
                    lastPreview = preview,
                    unreadCount = it.unreadCount + unreadDelta,
                )
            }
        }

        override suspend fun setExternalId(id: Long, externalId: String) {
            conversations[id]?.let { conversations[id] = it.copy(externalId = externalId) }
        }

        override suspend fun setMuted(id: Long, muted: Boolean) {
            conversations[id]?.let { conversations[id] = it.copy(muted = muted) }
        }

        override suspend fun setArchived(id: Long, archived: Boolean) {
            conversations[id]?.let { conversations[id] = it.copy(archived = archived) }
        }

        override suspend fun setPinned(id: Long, pinned: Boolean) {
            conversations[id]?.let { conversations[id] = it.copy(pinned = pinned) }
        }

        override suspend fun setBlocked(id: Long, blocked: Boolean) {
            conversations[id]?.let { conversations[id] = it.copy(blocked = blocked) }
        }

        override suspend fun setDraft(id: Long, draft: String) {
            conversations[id]?.let { conversations[id] = it.copy(draft = draft) }
        }

        override suspend fun insertAll(items: List<ConversationEntity>) {
            for (c in items) {
                val id = if (c.id > 0) c.id else nextConvoId++
                if (id >= nextConvoId) nextConvoId = id + 1
                conversations.entries.removeAll {
                    it.value.transportId == c.transportId && it.value.externalId == c.externalId
                }
                conversations[id] = c.copy(id = id)
            }
        }

        override suspend fun deleteAll() {
            conversations.clear()
        }

        override suspend fun setLastTransport(id: Long, transportId: String) {
            conversations[id]?.let { conversations[id] = it.copy(lastTransportId = transportId) }
        }

        override suspend fun setGroupName(id: Long, groupName: String?) {
            conversations[id]?.let { conversations[id] = it.copy(groupName = groupName) }
        }

        override suspend fun setGroupId(id: Long, groupId: String?) {
            conversations[id]?.let { conversations[id] = it.copy(groupId = groupId) }
        }

        override suspend fun byGroupId(transportId: String, groupId: String): ConversationEntity? =
            conversations.values.firstOrNull { it.transportId == transportId && it.groupId == groupId }

        override suspend fun hide(id: Long, at: Long) {
            conversations[id]?.let { conversations[id] = it.copy(hidden = true, hiddenAt = at) }
        }

        override suspend fun unhide(id: Long) {
            conversations[id]?.let { conversations[id] = it.copy(hidden = false) }
        }

        override suspend fun deleteById(id: Long) {
            conversations.remove(id)
        }

        override suspend fun deleteTransport(transportId: String) {
            conversations.entries.removeAll { it.value.transportId == transportId }
        }
    }

    val messageDao: MessageDao = object : MessageDao {
        override fun forConversation(conversationId: Long): Flow<List<MessageEntity>> = flowOf(
            messages.values.filter { it.conversationId == conversationId }
                .sortedWith(compareBy<MessageEntity> { it.timestamp }.thenBy { it.id })
        )

        override suspend fun recentForConversation(conversationId: Long, limit: Int): List<MessageEntity> =
            messages.values.filter { it.conversationId == conversationId }
                .sortedWith(compareByDescending<MessageEntity> { it.timestamp }.thenByDescending { it.id })
                .take(limit)

        override fun forConversationPaged(conversationId: Long, limit: Int): Flow<List<MessageEntity>> = flowOf(
            messages.values.filter { it.conversationId == conversationId }
                .sortedWith(compareByDescending<MessageEntity> { it.timestamp }.thenByDescending { it.id })
                .take(limit)
                .sortedWith(compareBy<MessageEntity> { it.timestamp }.thenBy { it.id })
        )

        override suspend fun knownExternalIds(transportId: String): List<String> =
            messages.values.filter { it.transportId == transportId }.mapNotNull { it.externalId }

        override suspend fun insert(m: MessageEntity): Long {
            if (m.externalId != null &&
                messages.values.any { it.transportId == m.transportId && it.externalId == m.externalId }
            ) {
                return -1L
            }
            val id = if (m.id > 0) m.id else nextMsgId++
            if (id >= nextMsgId) nextMsgId = id + 1
            if (messages.containsKey(id)) return -1L
            messages[id] = m.copy(id = id)
            return id
        }

        override suspend fun setStatus(id: Long, status: MessageStatus) {
            messages[id]?.let { messages[id] = it.copy(status = status) }
        }

        override suspend fun setSentResult(id: Long, externalId: String?, status: MessageStatus) {
            messages[id]?.let { messages[id] = it.copy(externalId = externalId, status = status) }
        }

        override suspend fun deleteOrphanOptimisticDuplicates(transportId: String) = Unit

        override suspend fun getByExternal(transportId: String, externalId: String): MessageEntity? =
            messages.values.firstOrNull { it.transportId == transportId && it.externalId == externalId }

        override suspend fun setReactions(id: Long, reactions: String?) {
            messages[id]?.let { messages[id] = it.copy(reactions = reactions) }
        }

        override suspend fun setSender(id: Long, sender: String) {
            messages[id]?.let { messages[id] = it.copy(sender = sender) }
        }

        override suspend fun setStatusByExternal(transportId: String, externalId: String, status: MessageStatus) {
            messages.values.filter { it.transportId == transportId && it.externalId == externalId }
                .forEach { messages[it.id] = it.copy(status = status) }
        }

        override suspend fun statusOf(id: Long): MessageStatus? = messages[id]?.status

        override suspend fun statusOfExternal(transportId: String, externalId: String): MessageStatus? =
            getByExternal(transportId, externalId)?.status

        override suspend fun markOutgoingReadUpTo(
            conversationId: Long,
            timestamp: Long,
            read: MessageStatus,
            sent: MessageStatus,
            delivered: MessageStatus,
        ) {
            messages.values.filter {
                it.conversationId == conversationId && it.outgoing && it.timestamp <= timestamp &&
                    (it.status == sent || it.status == delivered)
            }.forEach { messages[it.id] = it.copy(status = read) }
        }

        override suspend fun reassignConversation(fromId: Long, toId: Long) {
            messages.values.filter { it.conversationId == fromId }
                .forEach { messages[it.id] = it.copy(conversationId = toId) }
        }

        override suspend fun reassignMessage(id: Long, toId: Long) {
            messages[id]?.let { messages[id] = it.copy(conversationId = toId) }
        }

        override suspend fun deleteForConversation(conversationId: Long) {
            messages.entries.removeAll { it.value.conversationId == conversationId }
        }

        override suspend fun deleteById(id: Long) {
            messages.remove(id)
        }

        override suspend fun latestIncomingExternalId(conversationId: Long): String? =
            messages.values.filter { it.conversationId == conversationId && !it.outgoing && it.externalId != null }
                .sortedWith(compareByDescending<MessageEntity> { it.timestamp }.thenByDescending { it.id })
                .firstOrNull()?.externalId

        override suspend fun outgoingWithStatus(status: MessageStatus): List<MessageEntity> =
            messages.values.filter { it.outgoing && it.status == status }
                .sortedWith(compareBy<MessageEntity> { it.timestamp }.thenBy { it.id })

        override fun observeOutgoingIdsWithStatus(status: MessageStatus): Flow<List<Long>> = flowOf(
            messages.values.filter { it.outgoing && it.status == status }
                .map { it.id }
                .sorted()
        )

        override suspend fun byId(id: Long): MessageEntity? = messages[id]

        override suspend fun conversationIdsMatching(q: String): List<Long> = emptyList()

        override suspend fun searchHits(q: String): List<MessageSearchHit> = emptyList()

        override suspend fun searchIdsInConversation(conversationId: Long, q: String): List<Long> = emptyList()

        override suspend fun countFromMessage(conversationId: Long, timestamp: Long, messageId: Long): Int =
            messages.values.count {
                it.conversationId == conversationId &&
                    (it.timestamp > timestamp || (it.timestamp == timestamp && it.id >= messageId))
            }

        override fun mediaForConversation(conversationId: Long): Flow<List<MessageEntity>> = flowOf(
            messages.values.filter {
                it.conversationId == conversationId && (it.mediaPath != null || it.mediaUrl != null)
            }.sortedWith(compareByDescending<MessageEntity> { it.timestamp }.thenByDescending { it.id })
        )

        override suspend fun allSnapshot(): List<MessageEntity> = messages.values.toList()

        override suspend fun insertAll(items: List<MessageEntity>) {
            for (m in items) {
                val id = if (m.id > 0) m.id else nextMsgId++
                if (id >= nextMsgId) nextMsgId = id + 1
                if (m.externalId != null) {
                    messages.entries.removeAll {
                        it.value.transportId == m.transportId && it.value.externalId == m.externalId
                    }
                }
                messages[id] = m.copy(id = id)
            }
        }

        override suspend fun deleteAll() {
            messages.clear()
        }

        override suspend fun signalGroupMemberAcis(): List<String> = emptyList()

        override suspend fun repairLiteralNulls(transportId: String) = Unit

        override suspend fun stripPlaceholderChars() = Unit

        override suspend fun updateBodyByExternal(transportId: String, externalId: String, body: String) {
            messages.values.filter { it.transportId == transportId && it.externalId == externalId }
                .forEach { messages[it.id] = it.copy(body = body) }
        }

        override suspend fun deleteByExternal(transportId: String, externalId: String) {
            messages.entries.removeAll { it.value.transportId == transportId && it.value.externalId == externalId }
        }

        override suspend fun deleteByExternalWithAttachments(
            transportId: String,
            baseExternalId: String,
            escapedBase: String,
        ) {
            messages.entries.removeAll {
                it.value.transportId == transportId && (
                    it.value.externalId == baseExternalId ||
                        it.value.externalId?.startsWith("$baseExternalId#") == true
                    )
            }
        }

        override suspend fun deleteTransport(transportId: String) {
            messages.entries.removeAll { it.value.transportId == transportId }
        }
    }

    val linkPreviewDao: LinkPreviewDao = object : LinkPreviewDao {
        override suspend fun get(url: String): LinkPreviewEntity? = linkPreviews[url]

        override suspend fun allSnapshot(): List<LinkPreviewEntity> = linkPreviews.values.toList()

        override suspend fun put(preview: LinkPreviewEntity) {
            linkPreviews[preview.url] = preview
        }

        override suspend fun insertAll(previews: List<LinkPreviewEntity>) {
            for (p in previews) linkPreviews[p.url] = p
        }

        override suspend fun deleteAll() {
            linkPreviews.clear()
        }
    }

    fun repository(): UnifiedRepository = UnifiedRepository(
        conversationsDao = conversationDao,
        messagesDao = messageDao,
        linkPreviewsDao = linkPreviewDao,
        transactionRunner = { block ->
            txLock.withLock {
                onTransactionStart?.invoke()
                block()
            }
        },
    )
}
