package com.sidephone.aviary.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sidephone.aviary.RelayApp
import com.sidephone.aviary.data.ConversationEntity
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageSearchHit
import com.sidephone.aviary.data.Protocol
import com.sidephone.aviary.data.displayTitle
import com.sidephone.aviary.transport.TransportStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
fun InboxScreen(
    app: RelayApp,
    onOpenThread: (Long, Long) -> Unit,
    onNewMessage: () -> Unit,
    onOpenAccounts: () -> Unit,
    onOpenArchived: () -> Unit,
    onRequestDefaultSms: () -> Unit,
) {
    val activeConversations by app.repository.conversations().collectAsState(initial = emptyList())
    val archivedConversations by app.repository.archivedConversations().collectAsState(initial = emptyList())
    val allNonHidden by app.repository.allNonHiddenConversations().collectAsState(initial = emptyList())
    val smsStatus by app.smsTransport.status.collectAsState()
    var tab by remember { mutableStateOf(InboxCategory.PRIMARY) }
    var searchOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<ConversationEntity?>(null) }
    val compact = isCompactWidth()
    val scope = rememberCoroutineScope()

    val onMove = remember(scope, app) {
        { id: Long, cat: InboxCategory -> scope.launch { app.repository.setCategory(id, cat) }; Unit }
    }
    val onToggleRead = remember(scope, app) {
        { c: ConversationEntity ->
            scope.launch {
                if (c.unreadCount > 0) app.repository.markRead(c.id) else app.repository.markUnread(c.id)
            }; Unit
        }
    }
    val onToggleMute = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setMuted(c.id, !c.muted) }; Unit }
    }
    val onTogglePin = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setPinned(c.id, !c.pinned) }; Unit }
    }
    val onToggleArchive = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setArchived(c.id, !c.archived) }; Unit }
    }
    val onToggleBlock = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setBlocked(c.id, !c.blocked) }; Unit }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            if (searchOpen) {
                InboxSearchBar(
                    query = query,
                    onChange = { query = it },
                    onClose = { searchOpen = false; query = "" },
                )
            } else {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(if (compact) 38.dp else 50.dp)
                            .padding(start = if (compact) 12.dp else 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Messages",
                            fontWeight = FontWeight.Bold,
                            fontSize = if (compact) 21.sp else 25.sp,
                            letterSpacing = (-0.3).sp,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = onNewMessage,
                            modifier = Modifier.size(if (compact) 32.dp else 40.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Edit,
                                contentDescription = "New message",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(if (compact) 18.dp else 22.dp),
                            )
                        }
                        IconButton(
                            onClick = { searchOpen = true },
                            modifier = Modifier.size(if (compact) 32.dp else 40.dp),
                        ) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = "Search",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(if (compact) 19.dp else 23.dp),
                            )
                        }
                        IconButton(
                            onClick = onOpenAccounts,
                            modifier = Modifier.size(if (compact) 32.dp else 40.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Settings,
                                contentDescription = "Accounts",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(if (compact) 18.dp else 22.dp),
                            )
                        }
                    }
                    SegmentedControl(
                        options = listOf("Primary", "Secondary"),
                        selectedIndex = if (tab == InboxCategory.PRIMARY) 0 else 1,
                        onSelect = { tab = if (it == 0) InboxCategory.PRIMARY else InboxCategory.SECONDARY },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = if (compact) 9.dp else 12.dp)
                            .padding(bottom = if (compact) 4.dp else 6.dp),
                    )
                }
            }
        },
    ) { padding ->
        pendingDelete?.let { target ->
            ConfirmDeleteDialog(
                title = "Delete conversation?",
                onConfirm = {
                    val id = target.id
                    pendingDelete = null
                    scope.launch { app.repository.deleteConversation(id) }
                },
                onDismiss = { pendingDelete = null },
            )
        }

        Column(Modifier.padding(padding).fillMaxSize()) {
            if (smsStatus is TransportStatus.NeedsSetup && !searchOpen) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(12.dp)
                ) {
                    Text(
                        "Relay isn't your SMS app yet",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        (smsStatus as TransportStatus.NeedsSetup).reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.size(6.dp))
                    Button(onClick = onRequestDefaultSms) { Text("Make default") }
                }
            }

            val searching = searchOpen && query.isNotBlank()
            val messageHits by produceState(emptyMap<Long, MessageSearchHit>(), query, searchOpen) {
                if (!searchOpen || query.isBlank()) {
                    value = emptyMap()
                } else {
                    delay(200)
                    val hits = runCatching { app.repository.searchMessageHits(query.trim()) }
                        .getOrDefault(emptyList())
                    val byConvo = LinkedHashMap<Long, MessageSearchHit>()
                    for (hit in hits) {
                        if (hit.conversationId !in byConvo) byConvo[hit.conversationId] = hit
                    }
                    value = byConvo
                }
            }

            val shown = if (searching) {
                val q = query.trim()
                allNonHidden.filter {
                    it.id in messageHits ||
                        it.displayTitle.contains(q, true) ||
                        it.lastPreview.contains(q, true) ||
                        it.draft.contains(q, true) ||
                        it.address.contains(q, true)
                }
            } else {
                activeConversations.filter { it.category == tab }
            }

            LazyColumn(Modifier.fillMaxSize()) {
                if (shown.isEmpty()) {
                    item(key = "empty") {
                        Box(Modifier.fillMaxWidth().padding(top = 64.dp), contentAlignment = Alignment.Center) {
                            Text(
                                when {
                                    searching -> "No matches"
                                    activeConversations.isEmpty() -> "No messages yet"
                                    else -> "Nothing in ${if (tab == InboxCategory.PRIMARY) "Primary" else "Secondary"}"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        }
                    }
                } else {
                    items(shown, key = { it.id }) { convo ->
                        val avatarPath = remember(convo.externalId, convo.lastMessageAt) {
                            app.avatarStore.path(convo.externalId)
                        }
                        val hit = if (searching) messageHits[convo.id] else null
                        ConversationRow(
                            convo = convo,
                            protocol = protocolFor(app, convo),
                            avatarPath = avatarPath,
                            matchedSnippet = hit?.body,
                            onClick = { onOpenThread(convo.id, hit?.id ?: -1L) },
                            onMove = onMove,
                            onToggleRead = onToggleRead,
                            onToggleMute = onToggleMute,
                            onTogglePin = onTogglePin,
                            onToggleArchive = onToggleArchive,
                            onToggleBlock = onToggleBlock,
                            onRequestDelete = { pendingDelete = convo },
                            compact = compact,
                        )
                        HairlineDivider(Modifier.padding(start = if (compact) 55.dp else 73.dp))
                    }
                }
                if (!searching && archivedConversations.isNotEmpty()) {
                    item(key = "archived-footer") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onOpenArchived)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.Archive,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                "Archived",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "${archivedConversations.size}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ArchivedScreen(
    app: RelayApp,
    onOpenThread: (Long) -> Unit,
    onBack: () -> Unit,
) {
    val archived by app.repository.archivedConversations().collectAsState(initial = emptyList())
    var pendingDelete by remember { mutableStateOf<ConversationEntity?>(null) }
    val compact = isCompactWidth()
    val scope = rememberCoroutineScope()

    val onMove = remember(scope, app) {
        { id: Long, cat: InboxCategory -> scope.launch { app.repository.setCategory(id, cat) }; Unit }
    }
    val onToggleRead = remember(scope, app) {
        { c: ConversationEntity ->
            scope.launch {
                if (c.unreadCount > 0) app.repository.markRead(c.id) else app.repository.markUnread(c.id)
            }; Unit
        }
    }
    val onToggleMute = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setMuted(c.id, !c.muted) }; Unit }
    }
    val onTogglePin = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setPinned(c.id, !c.pinned) }; Unit }
    }
    val onToggleArchive = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setArchived(c.id, !c.archived) }; Unit }
    }
    val onToggleBlock = remember(scope, app) {
        { c: ConversationEntity -> scope.launch { app.repository.setBlocked(c.id, !c.blocked) }; Unit }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SimpleTopBar(title = "Archived", onBack = onBack) },
    ) { padding ->
        pendingDelete?.let { target ->
            ConfirmDeleteDialog(
                title = "Delete conversation?",
                onConfirm = {
                    val id = target.id
                    pendingDelete = null
                    scope.launch { app.repository.deleteConversation(id) }
                },
                onDismiss = { pendingDelete = null },
            )
        }
        if (archived.isEmpty()) {
            Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No archived conversations",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        } else {
            LazyColumn(Modifier.padding(padding).fillMaxSize()) {
                items(archived, key = { it.id }) { convo ->
                    val avatarPath = remember(convo.externalId, convo.lastMessageAt) {
                        app.avatarStore.path(convo.externalId)
                    }
                    ConversationRow(
                        convo = convo,
                        protocol = protocolFor(app, convo),
                        avatarPath = avatarPath,
                        matchedSnippet = null,
                        onClick = { onOpenThread(convo.id) },
                        onMove = onMove,
                        onToggleRead = onToggleRead,
                        onToggleMute = onToggleMute,
                        onTogglePin = onTogglePin,
                        onToggleArchive = onToggleArchive,
                        onToggleBlock = onToggleBlock,
                        onRequestDelete = { pendingDelete = convo },
                        compact = compact,
                    )
                    HairlineDivider(Modifier.padding(start = if (compact) 55.dp else 73.dp))
                }
            }
        }
    }
}

@Composable
private fun InboxSearchBar(
    query: String,
    onChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(50.dp)
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = query,
                onValueChange = onChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 15.sp,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.weight(1f).focusRequester(focusRequester),
                decorationBox = { inner ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.outline,
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.weight(1f)) {
                            if (query.isEmpty()) {
                                Text(
                                    "Search",
                                    fontSize = 15.sp,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                            inner()
                        }
                        if (query.isNotEmpty()) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Clear",
                                modifier = Modifier.size(17.dp).clickable { onChange("") },
                                tint = MaterialTheme.colorScheme.outline,
                            )
                        }
                    }
                },
            )
            TextButton(onClick = onClose) {
                Text("Cancel", color = MaterialTheme.colorScheme.primary)
            }
        }
        HairlineDivider()
    }
}

private fun protocolFor(app: RelayApp, convo: ConversationEntity): Protocol =
    app.transports.byId(convo.lastTransportId ?: convo.transportId)?.protocol
        ?: app.transports.byId(convo.transportId)?.protocol ?: Protocol.SMS

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    convo: ConversationEntity,
    protocol: Protocol,
    avatarPath: String?,
    matchedSnippet: String?,
    onClick: () -> Unit,
    onMove: (Long, InboxCategory) -> Unit,
    onToggleRead: (ConversationEntity) -> Unit,
    onToggleMute: (ConversationEntity) -> Unit,
    onTogglePin: (ConversationEntity) -> Unit,
    onToggleArchive: (ConversationEntity) -> Unit,
    onToggleBlock: (ConversationEntity) -> Unit,
    onRequestDelete: () -> Unit,
    compact: Boolean = false,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val previewColor = if (convo.unreadCount > 0) MaterialTheme.colorScheme.onSurfaceVariant
    else MaterialTheme.colorScheme.outline
    val statusIconSize = if (compact) 9.dp else 12.dp
    val statusIconSpacer = if (compact) 3.dp else 4.dp
    val previewFontSize = if (compact) 10.5.sp else 14.sp
    val previewLineHeight = if (compact) 13.5.sp else 18.sp
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = { menuOpen = true })
                .padding(
                    start = if (compact) 3.dp else 4.dp,
                    end = if (compact) 9.dp else 12.dp,
                    top = if (compact) 4.5.dp else 7.dp,
                    bottom = if (compact) 4.5.dp else 7.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val badgeText = formatUnreadBadge(convo.unreadCount)
            Box(Modifier.width(if (compact) 13.dp else 18.dp), contentAlignment = Alignment.Center) {
                if (convo.unreadCount == 1) {
                    Box(
                        Modifier.size(if (compact) 6.dp else 8.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    )
                }
            }
            ConversationAvatar(convo, if (compact) 32.dp else 42.dp, avatarPath)
            Spacer(Modifier.width(if (compact) 7.dp else 9.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            convo.displayTitle,
                            fontSize = if (compact) 12.sp else 16.sp,
                            lineHeight = if (compact) 15.sp else 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(if (compact) 4.dp else 5.dp))
                        Box(Modifier.size(if (compact) 5.5.dp else 7.dp).background(protocol.color, CircleShape))
                        if (convo.pinned && !convo.archived) {
                            Spacer(Modifier.width(statusIconSpacer))
                            Icon(
                                Icons.Filled.PushPin,
                                contentDescription = "Pinned",
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(statusIconSize),
                            )
                        }
                        if (convo.blocked) {
                            Spacer(Modifier.width(statusIconSpacer))
                            Icon(
                                Icons.Filled.Block,
                                contentDescription = "Blocked",
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(statusIconSize),
                            )
                        } else if (convo.muted) {
                            Spacer(Modifier.width(statusIconSpacer))
                            Icon(
                                Icons.Filled.NotificationsOff,
                                contentDescription = "Muted",
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(statusIconSize),
                            )
                        }
                    }
                    Spacer(Modifier.width(if (compact) 4.dp else 6.dp))
                    Text(
                        formatInboxTime(convo.lastMessageAt),
                        fontSize = if (compact) 9.sp else 12.sp,
                        color = MaterialTheme.colorScheme.outline,
                        maxLines = 1,
                    )
                }
                val hasDraft = matchedSnippet == null && convo.draft.isNotBlank()
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasDraft) {
                        val draftBody = convo.draft.trim().replace('\n', ' ')
                        Text(
                            buildAnnotatedString {
                                withStyle(
                                    SpanStyle(
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Medium,
                                    )
                                ) {
                                    append("Draft:")
                                }
                                append(" ")
                                append(draftBody)
                            },
                            fontSize = previewFontSize,
                            lineHeight = previewLineHeight,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Text(
                            (matchedSnippet ?: convo.lastPreview).replace('\n', ' '),
                            fontSize = previewFontSize,
                            lineHeight = previewLineHeight,
                            color = previewColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (badgeText != null) {
                        Spacer(Modifier.width(if (compact) 5.dp else 6.dp))
                        Box(
                            modifier = Modifier
                                .defaultMinSize(
                                    minWidth = if (compact) 15.dp else 19.dp,
                                    minHeight = if (compact) 15.dp else 19.dp,
                                )
                                .clip(RoundedCornerShape(50))
                                .background(MaterialTheme.colorScheme.primary)
                                .padding(horizontal = if (compact) 4.dp else 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                badgeText,
                                fontSize = if (compact) 9.sp else 11.sp,
                                lineHeight = if (compact) 11.sp else 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimary,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (!convo.archived) {
                DropdownMenuItem(
                    text = { Text(if (convo.pinned) "Unpin" else "Pin") },
                    onClick = { menuOpen = false; onTogglePin(convo) },
                )
                val target = if (convo.category == InboxCategory.PRIMARY)
                    InboxCategory.SECONDARY else InboxCategory.PRIMARY
                DropdownMenuItem(
                    text = {
                        Text("Move to ${if (target == InboxCategory.PRIMARY) "Primary" else "Secondary"}")
                    },
                    onClick = { menuOpen = false; onMove(convo.id, target) },
                )
            }
            DropdownMenuItem(
                text = { Text(if (convo.archived) "Unarchive" else "Archive") },
                onClick = { menuOpen = false; onToggleArchive(convo) },
            )
            DropdownMenuItem(
                text = { Text(if (convo.unreadCount > 0) "Mark as read" else "Mark as unread") },
                onClick = { menuOpen = false; onToggleRead(convo) },
            )
            DropdownMenuItem(
                text = { Text(if (convo.muted) "Unmute" else "Mute") },
                onClick = { menuOpen = false; onToggleMute(convo) },
            )
            DropdownMenuItem(
                text = { Text(if (convo.blocked) "Unblock" else "Block") },
                onClick = { menuOpen = false; onToggleBlock(convo) },
            )
            DropdownMenuItem(
                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                onClick = { menuOpen = false; onRequestDelete() },
            )
        }
    }
}

/** Unread badge text for an inbox row: null for 0 or 1 (dot handles 1), "2".."99", or "99+". */
internal fun formatUnreadBadge(count: Int): String? = when {
    count <= 1 -> null
    count > 99 -> "99+"
    else -> count.toString()
}

private val timeFormat by lazy(LazyThreadSafetyMode.NONE) { DateFormat.getTimeInstance(DateFormat.SHORT) }
private val weekdayFormat by lazy(LazyThreadSafetyMode.NONE) { SimpleDateFormat("EEE", Locale.getDefault()) }
private val dateFormat by lazy(LazyThreadSafetyMode.NONE) { DateFormat.getDateInstance(DateFormat.SHORT) }

/** Today -> 9:41 AM; yesterday -> Yesterday; within 6 days -> Mon; older -> short date. */
internal fun formatInboxTime(millis: Long, nowMillis: Long = System.currentTimeMillis()): String {
    if (millis <= 0) return ""
    val now = Calendar.getInstance().apply { timeInMillis = nowMillis }
    val then = Calendar.getInstance().apply { timeInMillis = millis }
    val sameYear = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
    val dayDiff = now.get(Calendar.DAY_OF_YEAR) - then.get(Calendar.DAY_OF_YEAR)
    return when {
        sameYear && dayDiff == 0 -> timeFormat.format(Date(millis))
        sameYear && dayDiff == 1 -> "Yesterday"
        nowMillis - millis in 0L until 6L * 86_400_000L && dayDiff in 2..6 ->
            weekdayFormat.format(Date(millis))
        else -> dateFormat.format(Date(millis))
    }
}
