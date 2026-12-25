package com.sidephone.aviary.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sidephone.aviary.RelayApp
import com.sidephone.aviary.data.ConversationEntity
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import com.sidephone.aviary.data.Protocol
import com.sidephone.aviary.data.isGroup
import com.sidephone.aviary.data.displayTitle
import com.sidephone.aviary.data.mediaLabel
import kotlinx.coroutines.launch
import kotlinx.coroutines.async

/** How many messages a thread loads at a time (initial page + each scroll-up expansion). */
private const val PAGE_SIZE = 50

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ThreadScreen(
    app: RelayApp,
    conversationId: Long,
    focusMessageId: Long = -1L,
    onBack: () -> Unit,
    onOpenThread: (Long) -> Unit = {},
    onOpenMedia: () -> Unit = {},
) {
    val convo by app.repository.conversation(conversationId).collectAsState(initial = null)
    // Growing window: open with a small page, load older history as the user scrolls to the top.
    var pageLimit by remember(conversationId) { mutableStateOf(PAGE_SIZE) }
    val messages by remember(conversationId, pageLimit) {
        app.repository.messagesPaged(conversationId, pageLimit)
    }.collectAsState(initial = emptyList())
    val typingSet by app.typing.typing.collectAsState()
    val otherTyping = conversationId in typingSet
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val snackbar = remember { SnackbarHostState() }
    var draft by remember(conversationId) { mutableStateOf("") }
    // @-mentions inserted via the group picker for the current draft (Signal groups only).
    val draftMentions = remember(conversationId) {
        androidx.compose.runtime.mutableStateListOf<com.sidephone.aviary.transport.signal.SignalTransport.Mention>()
    }
    var draftSeeded by remember(conversationId) { mutableStateOf(false) }
    val latestDraft by androidx.compose.runtime.rememberUpdatedState(draft)
    val latestDraftSeeded by androidx.compose.runtime.rememberUpdatedState(draftSeeded)
    // Seed the composer from the persisted draft once, then keep it saved (debounced) so it
    // survives leaving the thread or the process being killed.
    LaunchedEffect(convo?.id) {
        if (convo != null && !draftSeeded) {
            if (draft.isEmpty()) draft = convo!!.draft
            draftSeeded = true
        }
    }
    LaunchedEffect(conversationId, draft, draftSeeded) {
        if (!draftSeeded) return@LaunchedEffect
        kotlinx.coroutines.delay(500)
        app.repository.setDraft(conversationId, draft)
    }
    androidx.compose.runtime.DisposableEffect(conversationId) {
        onDispose {
            if (latestDraftSeeded) {
                app.appScope.launch { app.repository.setDraft(conversationId, latestDraft) }
            }
        }
    }
    var replyingTo by remember { mutableStateOf<MessageEntity?>(null) }
    var editingMessage by remember { mutableStateOf<MessageEntity?>(null) }
    var forwarding by remember { mutableStateOf<MessageEntity?>(null) }
    var pendingDeleteMessage by remember { mutableStateOf<MessageEntity?>(null) }
    var pendingUnsendMessage by remember { mutableStateOf<MessageEntity?>(null) }

    // Search jump + brief highlight (from inbox search) and in-thread search state.
    var pendingJumpMessageId by remember(conversationId, focusMessageId) {
        mutableStateOf(focusMessageId.takeIf { it > 0L })
    }
    var briefHighlightId by remember(conversationId) { mutableStateOf<Long?>(null) }
    var threadSearchOpen by remember(conversationId) { mutableStateOf(false) }
    var threadSearchQuery by remember(conversationId) { mutableStateOf("") }
    var searchMatches by remember(conversationId) { mutableStateOf<List<Long>>(emptyList()) }
    var searchMatchIndex by remember(conversationId) { mutableStateOf(-1) }
    var initialScrollDone by remember(conversationId) { mutableStateOf(false) }

    // Expand pageLimit when jumping to a message older than the currently loaded page.
    LaunchedEffect(conversationId, pendingJumpMessageId) {
        val targetId = pendingJumpMessageId ?: return@LaunchedEffect
        val target = app.repository.message(targetId) ?: return@LaunchedEffect
        val needed = app.repository.countMessagesFrom(conversationId, target) + 10
        if (needed > pageLimit) pageLimit = needed
    }
    LaunchedEffect(messages, pendingJumpMessageId) {
        val targetId = pendingJumpMessageId ?: return@LaunchedEffect
        val idx = messages.indexOfFirst { it.id == targetId }
        if (idx >= 0) {
            listState.scrollToItem(idx)
            pendingJumpMessageId = null
            initialScrollDone = true
            briefHighlightId = targetId
            kotlinx.coroutines.delay(1800)
            if (briefHighlightId == targetId) briefHighlightId = null
        }
    }
    // In-thread search query execution.
    LaunchedEffect(conversationId, threadSearchOpen, threadSearchQuery) {
        if (!threadSearchOpen || threadSearchQuery.isBlank()) {
            searchMatches = emptyList()
            searchMatchIndex = -1
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(150)
        val ids = runCatching {
            app.repository.searchMessageIdsInConversation(conversationId, threadSearchQuery.trim())
        }.getOrDefault(emptyList())
        searchMatches = ids
        searchMatchIndex = if (ids.isNotEmpty()) ids.lastIndex else -1
        ids.lastOrNull()?.let { pendingJumpMessageId = it }
    }

    // iMessage-style routing: which transport would a send use right now?
    val sendProtocol by produceState(initialValue = Protocol.SMS, convo) {
        val c = convo ?: return@produceState
        // Show the thread's last-used transport immediately (no green→blue flip while the async
        // iMessage-reachability lookup runs), then confirm/refine it via the router.
        app.transports.byId(c.lastTransportId ?: c.transportId)?.protocol?.let { value = it }
        value = app.router.resolve(c).protocol
    }

    // "On screen" has to mean composed AND actually visible. Composition survives the screen going
    // off, so without the lifecycle check a message arriving while the phone sleeps in this thread
    // would be silently marked read, have a read receipt sent, and have its notification suppressed.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    var threadVisible by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, conversationId) {
        fun claim() {
            threadVisible = true
            app.foregroundConversationId = conversationId
            com.sidephone.aviary.data.Notifier.cancel(app, conversationId)
        }
        fun release() {
            threadVisible = false
            if (app.foregroundConversationId == conversationId) app.foregroundConversationId = null
        }
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> claim()
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> release()
                else -> Unit
            }
        }
        if (lifecycleOwner.lifecycle.currentState
                .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        ) claim()
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            release()
        }
    }

    // Clear unread on open AND whenever a new message arrives while the thread is on screen,
    // so the inbox's blue dot never lingers after you've actually seen the message.
    LaunchedEffect(conversationId, messages.lastOrNull()?.id, threadVisible) {
        if (threadVisible) app.repository.markRead(conversationId)
    }
    // Read receipts + typing follow the conversation's OWN transport — never the send-time route.
    // Routing an SMS thread through iMessage (because the number is iMessage-reachable) would send
    // an iMessage read receipt for a non-iMessage chat, which isn't valid.
    LaunchedEffect(convo?.id, messages.lastOrNull()?.id, threadVisible) {
        if (!threadVisible) return@LaunchedEffect
        convo?.let { c -> runCatching { app.transports.byId(c.transportId)?.markConversationRead(c) } }
    }
    // Tell the other side we're typing while there's a non-empty draft (never while asleep).
    LaunchedEffect(draft.isNotBlank(), convo?.id, threadVisible) {
        val typing = draft.isNotBlank() && threadVisible
        convo?.let { c -> runCatching { app.transports.byId(c.transportId)?.sendTyping(c, typing) } }
    }
    // Jump to the newest message when the thread first opens (unless jumping to a search hit).
    LaunchedEffect(conversationId, messages.isNotEmpty()) {
        if (!initialScrollDone && messages.isNotEmpty() && pendingJumpMessageId == null) {
            listState.scrollToItem(messages.size - 1)
            initialScrollDone = true
        }
    }
    // Grow the window when scrolled near the top and the current page is full (more may exist).
    val shouldLoadOlder by remember {
        androidx.compose.runtime.derivedStateOf {
            listState.firstVisibleItemIndex <= 3 && messages.size >= pageLimit
        }
    }
    LaunchedEffect(shouldLoadOlder) { if (shouldLoadOlder) pageLimit += PAGE_SIZE }
    // Follow new messages AND status changes (so the "Delivered"/"Read" label is never cut off),
    // but only when already at the bottom — don't yank the user who scrolled up to read history.
    val lastMsgKey = messages.lastOrNull()?.let { "${it.id}:${it.status}" }
    LaunchedEffect(lastMsgKey, otherTyping) {
        if (messages.isEmpty()) return@LaunchedEffect
        val lastIndex = messages.size - 1 + (if (otherTyping) 1 else 0)
        val atBottom = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
            ?.let { it >= messages.size - 2 } ?: true
        if (atBottom) listState.scrollToItem(lastIndex)
    }
    // Keep the newest message visible when the keyboard opens: adjustResize shrinks the list
    // viewport, but the list keeps its scroll offset, so the last message slides behind the
    // composer. When the viewport shrinks while we were at the bottom, stick to the last message.
    LaunchedEffect(listState) {
        var prev = 0
        androidx.compose.runtime.snapshotFlow { listState.layoutInfo.viewportSize.height }
            .collect { h ->
                val shrank = prev != 0 && h in 1 until prev
                prev = h
                val total = listState.layoutInfo.totalItemsCount
                if (shrank && total > 0) {
                    val atBottom = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                        ?.let { it >= total - 2 } ?: true
                    if (atBottom) listState.scrollToItem(total - 1)
                }
            }
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    fun sendPickedAttachments(uris: List<android.net.Uri>) {
        val c = convo ?: return
        if (uris.isEmpty()) return
        val caption = draft.trim()
        scope.launch {
            val result = app.appScope.async(kotlinx.coroutines.Dispatchers.IO) {
                val transport = app.router.resolve(c)
                val store = com.sidephone.aviary.data.MediaStore(context)
                sendAttachmentBatch(
                    items = uris,
                    labelFor = { uri -> displayName(context, uri) ?: "Attachment" },
                    sendOne = { uri, isFirst ->
                        val type = context.contentResolver.getType(uri)
                        val name = displayName(context, uri)
                        val file = context.contentResolver.openInputStream(uri)?.use {
                            store.importStream(it, type)
                        } ?: return@sendAttachmentBatch Result.failure(IllegalStateException("Couldn't open attachment"))
                        android.util.Log.i(
                            "SignalAttachments",
                            "stage=picked bytes=${file.length()} mime=${type ?: "unknown"}",
                        )
                        transport.sendMediaFile(c, file, type, name, if (isFirst) caption else "")
                    },
                )
            }.await()
            if (result.any { it is BatchAttachmentOutcome.Sent } && draft.trim() == caption) {
                draft = ""
            }
            formatBatchAttachmentFailures(result)?.let { message ->
                snackbar.showSnackbar(
                    message = message,
                    duration = if (result.size > 1) {
                        androidx.compose.material3.SnackbarDuration.Long
                    } else {
                        androidx.compose.material3.SnackbarDuration.Short
                    },
                )
            }
        }
    }
    val pickMedia = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris -> if (uris.isNotEmpty()) sendPickedAttachments(uris) }
    val pickFile = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents()
    ) { uris -> if (uris.isNotEmpty()) sendPickedAttachments(uris) }
    var attachMenuOpen by remember { mutableStateOf(false) }
    var topMenuOpen by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<String?>(null) }
    val addable = convo?.takeIf {
        !it.isGroup && (it.transportId == "sms" || it.transportId == "imessage")
    }
    val contactKnown by produceState(true, addable?.address) {
        val addr = addable?.address ?: run { value = true; return@produceState }
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            isKnownContact(context, addr)
        }
    }
    // On this screen the on-screen keyboard leaves room for the composer and almost nothing else,
    // so the top bar gives its space to the conversation while it's up. Typing on the T9 keypad
    // keeps the bar: that keyboard costs no screen. Back still works either way — the first back
    // gesture closes the on-screen keyboard and the bar comes straight back.
    val keyboardUp = rememberOnScreenKeyboardVisible()
    val compact = isCompactWidth()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            if (!keyboardUp) Column(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).statusBarsPadding()
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(if (compact) 42.dp else 54.dp)
                        .padding(
                            start = if (compact) 1.dp else 2.dp,
                            end = if (compact) 3.dp else 4.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(if (compact) 32.dp else 40.dp),
                    ) {
                        Icon(
                            Icons.Filled.ChevronLeft,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(if (compact) 24.dp else 30.dp),
                        )
                    }
                    convo?.let {
                        val avatarPath = remember(it.externalId, it.lastMessageAt) {
                            app.avatarStore.path(it.externalId)
                        }
                        ConversationAvatar(it, if (compact) 26.dp else 34.dp, avatarPath)
                    }
                    Column(Modifier.weight(1f).padding(start = if (compact) 6.dp else 8.dp)) {
                        Text(
                            convo?.displayTitle ?: "",
                            fontSize = if (compact) 14.sp else 18.sp,
                            lineHeight = if (compact) 16.sp else 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(if (compact) 5.dp else 6.dp)
                                    .background(sendProtocol.color, CircleShape)
                            )
                            Spacer(Modifier.width(if (compact) 3.dp else 4.dp))
                            Text(
                                sendProtocol.displayName,
                                fontSize = if (compact) 9.5.sp else 12.sp,
                                lineHeight = if (compact) 11.sp else 14.sp,
                                color = MaterialTheme.colorScheme.outline,
                                maxLines = 1,
                            )
                        }
                    }
                    Box {
                        IconButton(
                            onClick = { topMenuOpen = true },
                            modifier = Modifier.size(if (compact) 32.dp else 38.dp),
                        ) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription = "More",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(if (compact) 18.dp else 22.dp),
                            )
                        }
                        DropdownMenu(expanded = topMenuOpen, onDismissRequest = { topMenuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Search") },
                                onClick = { topMenuOpen = false; threadSearchOpen = true },
                            )
                            DropdownMenuItem(
                                text = { Text("Media") },
                                onClick = { topMenuOpen = false; onOpenMedia() },
                            )
                            convo?.takeIf { it.isGroup }?.let { g ->
                                DropdownMenuItem(
                                    text = { Text("Group name") },
                                    onClick = { topMenuOpen = false; renaming = g.groupName.orEmpty() },
                                )
                            }
                            if (addable != null && !contactKnown) {
                                DropdownMenuItem(
                                    text = { Text("Add to contacts") },
                                    onClick = { topMenuOpen = false; addToContacts(context, addable.address) },
                                )
                            }
                            convo?.let { c ->
                                if (!c.archived) {
                                    DropdownMenuItem(
                                        text = { Text(if (c.pinned) "Unpin" else "Pin") },
                                        onClick = {
                                            topMenuOpen = false
                                            scope.launch { app.repository.setPinned(c.id, !c.pinned) }
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(if (c.archived) "Unarchive" else "Archive") },
                                    onClick = {
                                        topMenuOpen = false
                                        scope.launch { app.repository.setArchived(c.id, !c.archived) }
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(if (c.blocked) "Unblock" else "Block") },
                                    onClick = {
                                        topMenuOpen = false
                                        scope.launch { app.repository.setBlocked(c.id, !c.blocked) }
                                    },
                                )
                            }
                        }
                    }
                }
                HairlineDivider()
                if (threadSearchOpen) {
                    ThreadSearchBar(
                        query = threadSearchQuery,
                        onQueryChange = { threadSearchQuery = it },
                        matchCount = searchMatches.size,
                        matchIndex = searchMatchIndex,
                        onPrev = {
                            if (searchMatches.isNotEmpty()) {
                                val next = (searchMatchIndex - 1 + searchMatches.size) % searchMatches.size
                                searchMatchIndex = next
                                pendingJumpMessageId = searchMatches[next]
                            }
                        },
                        onNext = {
                            if (searchMatches.isNotEmpty()) {
                                val next = (searchMatchIndex + 1) % searchMatches.size
                                searchMatchIndex = next
                                pendingJumpMessageId = searchMatches[next]
                            }
                        },
                        onClose = {
                            threadSearchOpen = false
                            threadSearchQuery = ""
                            searchMatches = emptyList()
                            searchMatchIndex = -1
                        },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { padding ->
        pendingDeleteMessage?.let { msgToDelete ->
            ConfirmDeleteDialog(
                title = "Delete message?",
                onConfirm = {
                    val id = msgToDelete.id
                    pendingDeleteMessage = null
                    scope.launch { app.repository.deleteMessage(id) }
                },
                onDismiss = { pendingDeleteMessage = null },
            )
        }
        pendingUnsendMessage?.let { msgToUnsend ->
            ConfirmDeleteDialog(
                title = "Unsend message?",
                body = "This removes it for everyone in the chat.",
                confirmLabel = "Unsend",
                dismissLabel = "Cancel",
                onConfirm = {
                    pendingUnsendMessage = null
                    scope.launch {
                        app.transports.byId(msgToUnsend.transportId)
                            ?.unsendMessage(convo ?: return@launch, msgToUnsend)
                            ?.onFailure { e -> snackbar.showSnackbar(e.message ?: "Unsend failed") }
                    }
                },
                onDismiss = { pendingUnsendMessage = null },
            )
        }
        renaming?.let { current ->
            var text by remember(current) { mutableStateOf(current) }
            AlertDialog(
                onDismissRequest = { renaming = null },
                title = { Text("Group name") },
                text = {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        placeholder = { Text(convo?.title ?: "") },
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val c = convo
                        renaming = null
                        if (c != null) scope.launch { app.repository.setGroupName(c.id, text.trim()) }
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { renaming = null }) { Text("Cancel") }
                },
            )
        }
        Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
            // The Delivered/Read label sits under the most recent DELIVERED/READ outgoing message,
            // so sending a new (not-yet-delivered) message leaves the old label in place until the
            // new one truly delivers — then it moves down. Failed messages label themselves.
            // Instagram and Signal show "Sent" under your latest message even before it's delivered;
            // iMessage/SMS only surface a label once Delivered/Read, so include SENT only for those.
            val lastReceiptId = messages.lastOrNull {
                it.outgoing && (it.status == MessageStatus.DELIVERED || it.status == MessageStatus.READ ||
                    ((it.transportId == "instagram" || it.transportId == "signal") &&
                        it.status == MessageStatus.SENT))
            }?.id
            val safetyWarning = convo?.takeIf { it.transportId == "signal" }?.externalId
                ?.let { app.signalTransport.safetyNumberWarning(it) }
            if (safetyWarning != null) {
                Text(
                    safetyWarning,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = if (compact) {
                    PaddingValues(horizontal = 9.dp, vertical = 6.dp)
                } else {
                    PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                },
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val isGroup = convo?.isGroup == true
                itemsIndexed(messages, key = { _, m -> m.id }) { index, msg ->
                    val prev = messages.getOrNull(index - 1)
                    val next = messages.getOrNull(index + 1)
                    // A "block" is a run of same-direction, same-sender messages close in time.
                    val newBlock = prev == null || prev.outgoing != msg.outgoing ||
                        prev.sender != msg.sender || (msg.timestamp - prev.timestamp) > BLOCK_GAP_MS
                    val lastInBlock = next == null || next.outgoing != msg.outgoing ||
                        next.sender != msg.sender || (next.timestamp - msg.timestamp) > BLOCK_GAP_MS
                    val separator = timeSeparatorParts(prev, msg)
                    val activeSearchId = searchMatches.getOrNull(searchMatchIndex)
                    val highlighted = msg.id == briefHighlightId || (threadSearchOpen && msg.id == activeSearchId)
                    Column(Modifier.fillMaxWidth().animateItemPlacement()) {
                        if (separator != null) {
                            Text(
                                buildAnnotatedString {
                                    withStyle(
                                        SpanStyle(
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                        )
                                    ) {
                                        append(separator.first)
                                    }
                                    append(" ")
                                    append(separator.second)
                                },
                                fontSize = if (compact) 9.5.sp else 12.sp,
                                lineHeight = if (compact) 12.sp else 16.sp,
                                color = MaterialTheme.colorScheme.outline,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(
                                    top = if (compact) 6.dp else 12.dp,
                                    bottom = if (compact) 4.dp else 6.dp,
                                ),
                            )
                        }
                        // The quoted (replied-to) message, if it's loaded in this thread.
                        // Exact id match first; then, for Signal, fall back to the sent-ts
                        // after the last ':' so we still find it if the author half differs
                        // (e.g. mine stored "out:<ts>" vs a quote that named it "<aci>:<ts>").
                        val quoted = msg.replyToExternalId?.let { ext ->
                            messages.firstOrNull { it.externalId == ext }
                                ?: ext.substringAfterLast(':', "").takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                                    ?.let { ts -> messages.firstOrNull { it.externalId?.substringAfterLast(':', "") == ts } }
                        }
                        // Ghost bubble sits on the quoted author's side: right if it's mine,
                        // left if it's theirs. Fall back to the Signal "out:" id when the
                        // quoted message isn't loaded (iMessage guids aren't self-describing).
                        val quotedIsMine = quoted?.outgoing
                            ?: (msg.replyToExternalId?.startsWith("out:") == true)
                        // In group threads, name the author of the quoted message.
                        val replyToSender = if (isGroup && !msg.replyToExternalId.isNullOrBlank()) {
                            when {
                                quoted == null -> null
                                quoted.outgoing -> "You"
                                else -> app.contactNames.get(quoted.sender)
                                    ?: quoted.sender.substringAfterLast(":").ifBlank { quoted.sender }
                            }
                        } else null
                        MessageBubble(
                            msg = msg,
                            protocol = protocolOf(app, msg),
                            showReceipt = msg.id == lastReceiptId,
                            lastInBlock = lastInBlock,
                            highlighted = highlighted,
                            senderLabel = if (isGroup && !msg.outgoing && newBlock)
                                (app.contactNames.get(msg.sender)
                                    ?: if (msg.transportId == "signal") "Signal member"
                                    else msg.sender.removePrefix("tel:").removePrefix("mailto:"))
                                else null,
                            // Tap a group member's name to start a 1:1 with them.
                            onSenderClick = if (isGroup && !msg.outgoing && msg.transportId == "signal") {
                                {
                                    scope.launch {
                                        app.signalTransport.startWithAci(
                                            msg.sender, app.contactNames.get(msg.sender),
                                        ).onSuccess { onOpenThread(it) }
                                    }
                                }
                            } else null,
                            replyToSender = replyToSender,
                            quotedIsMine = quotedIsMine,
                            // Ask the transport rather than naming one: iMessage does both,
                            // Signal edits but has no retract here yet.
                            canEdit = msg.outgoing && msg.externalId != null &&
                                app.transports.byId(msg.transportId)?.supportsEditing == true,
                            canUnsend = msg.outgoing && msg.externalId != null &&
                                app.transports.byId(msg.transportId)?.supportsUnsend == true,
                            onEdit = { editingMessage = msg; replyingTo = null; draft = msg.body },
                            onUnsend = { pendingUnsendMessage = msg },
                            onReply = { replyingTo = msg },
                            onForward = { forwarding = msg },
                            onReact = { emoji, add ->
                                scope.launch {
                                    app.transports.byId(msg.transportId)
                                        ?.sendReaction(convo ?: return@launch, msg, emoji, add = add)
                                        ?.onFailure { e -> snackbar.showSnackbar(e.message ?: "Reaction failed") }
                                }
                            },
                            onDelete = { pendingDeleteMessage = msg },
                            onRetry = {
                                scope.launch {
                                    convo?.let { c ->
                                        // One manual send. Does not re-arm automatic retry for a stale row.
                                        app.outbox.retryManually(c, msg).onFailure { e ->
                                            snackbar.showSnackbar(e.message ?: "Send failed")
                                        }
                                    }
                                }
                            },
                            topSpacing = if (separator == null && newBlock && index > 0) {
                                if (compact) 6.dp else 8.dp
                            } else 0.dp,
                            compact = compact,
                        )
                    }
                }
                if (otherTyping) {
                    item("typing") { TypingBubble() }
                }
            }
            replyingTo?.let { target ->
                ReplyPreviewBar(
                    target = target,
                    senderName = if (target.outgoing) "You"
                    else app.contactNames.get(target.sender)
                        ?: target.sender.substringAfterLast(":").ifBlank { target.sender },
                    onCancel = { replyingTo = null },
                )
            }
            editingMessage?.let {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Editing message",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { editingMessage = null; draft = "" }) {
                        Icon(Icons.Filled.Close, contentDescription = "Cancel edit")
                    }
                }
            }
            // @-mention candidates: only for Signal group threads — distinct members who've spoken,
            // paired with the name we know for them.
            val mentionCandidates = if (convo?.isGroup == true && sendProtocol == Protocol.SIGNAL) {
                messages.asSequence()
                    .filter { !it.outgoing && it.transportId == "signal" && !it.sender.isNullOrBlank() }
                    .map { it.sender!! }.distinct()
                    .mapNotNull { aci -> app.contactNames.get(aci)?.let { aci to it } }
                    .toList()
            } else emptyList()
            Composer(
                draft = draft,
                onDraftChange = { draft = it },
                sendProtocol = sendProtocol,
                compact = compact,
                mentionCandidates = mentionCandidates,
                onMentionInserted = { aci, token ->
                    draftMentions.add(com.sidephone.aviary.transport.signal.SignalTransport.Mention(aci, token))
                },
                onAttach = { attachMenuOpen = true },
                onSendVoice = { bytes ->
                    scope.launch {
                        val c = convo ?: return@launch
                        app.router.resolve(c)
                            .sendMedia(c, bytes, "audio/mp4", "voice.m4a", "")
                            .onFailure { snackbar.showSnackbar(it.message ?: "Couldn't send voice message") }
                    }
                },
                onSend = {
                    val text = draft.trim()
                    val mentions = draftMentions.toList()
                    draft = ""
                    draftMentions.clear()
                    val reply = replyingTo
                    val editing = editingMessage
                    replyingTo = null
                    editingMessage = null
                    scope.launch {
                        app.repository.setDraft(conversationId, "")
                        val c = convo ?: return@launch
                        if (editing != null) {
                            app.transports.byId(editing.transportId)?.editMessage(c, editing, text)
                                ?.onFailure { e -> snackbar.showSnackbar(e.message ?: "Edit failed") }
                        } else {
                            val t = app.router.resolve(c)
                            val result = if (t is com.sidephone.aviary.transport.signal.SignalTransport
                                && mentions.isNotEmpty()
                            ) t.sendTextWithMentions(c, text, reply, mentions)
                            else t.sendText(c, text, reply)
                            result.onFailure { e -> snackbar.showSnackbar(e.message ?: "Send failed") }
                        }
                    }
                }
            )
            if (attachMenuOpen) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { attachMenuOpen = false },
                    confirmButton = {},
                    title = { Text("Attach") },
                    text = {
                        Column {
                            androidx.compose.material3.TextButton(onClick = {
                                attachMenuOpen = false
                                pickMedia.launch(
                                    androidx.activity.result.PickVisualMediaRequest(
                                        androidx.activity.result.contract.ActivityResultContracts
                                            .PickVisualMedia.ImageAndVideo
                                    )
                                )
                            }) { Text("Photo or Video") }
                            androidx.compose.material3.TextButton(onClick = {
                                attachMenuOpen = false
                                pickFile.launch("*/*")
                            }) { Text("File") }
                        }
                    },
                )
            }
            forwarding?.let { fwdMsg ->
                val allConvos by app.repository.conversations().collectAsState(initial = emptyList())
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { forwarding = null },
                    confirmButton = {},
                    title = { Text("Forward to…") },
                    text = {
                        androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 380.dp)) {
                            items(allConvos, key = { it.id }) { target ->
                                androidx.compose.material3.TextButton(
                                    onClick = {
                                        forwarding = null
                                        scope.launch {
                                            if (fwdMsg.mediaPath != null) {
                                                app.router.resolve(target)
                                                    .sendMediaFile(target, java.io.File(fwdMsg.mediaPath), fwdMsg.mediaType, null, fwdMsg.body)
                                                    .onFailure { snackbar.showSnackbar(it.message ?: "Forward failed") }
                                            } else {
                                                app.router.resolve(target).sendText(target, fwdMsg.body)
                                                    .onFailure { snackbar.showSnackbar(it.message ?: "Forward failed") }
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        target.displayTitle,
                                        modifier = Modifier.fillMaxWidth(),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Start,
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }
    }
}

/** A voice-note bubble: play/pause an audio attachment from its local file. */
@Composable
internal fun VoiceMessage(path: String, mime: String?, tint: Color) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var playing by remember(path) { mutableStateOf(false) }
    var preparing by remember(path) { mutableStateOf(false) }
    var failed by remember(path) { mutableStateOf(false) }
    var player by remember(path) { mutableStateOf<android.media.MediaPlayer?>(null) }
    val disposed = remember(path) { java.util.concurrent.atomic.AtomicBoolean(false) }

    androidx.compose.runtime.DisposableEffect(path) {
        disposed.set(false)
        onDispose {
            disposed.set(true)
            runCatching { player?.release() }
            player = null
        }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 2.dp),
    ) {
        Icon(
            if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
            contentDescription = if (playing) "Pause" else "Play",
            tint = tint,
            modifier = Modifier.size(28.dp).clickable {
                val p = player
                when {
                    // Couldn't play in-app: hand the file to another app rather than doing nothing.
                    p == null && failed -> openAttachment(context, path, mime ?: "audio/*")
                    p == null && preparing -> Unit
                    p == null -> {
                        preparing = true
                        // iMessage voice notes are Apple CAF, which MediaPlayer can't open: rewrap
                        // them (off the main thread, cached) into Ogg/ADTS/WAV lazily on first tap.
                        scope.launch {
                            val ready = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val playable = com.sidephone.aviary.data.CafAudio.playablePath(path, context.cacheDir)
                                    ?: return@withContext null
                                runCatching {
                                    android.media.MediaPlayer().apply {
                                        try { setDataSource(playable); prepare() } catch (e: Exception) { release(); throw e }
                                    }
                                }.onFailure { android.util.Log.w("VoiceMessage", "can't play $playable", it) }.getOrNull()
                            }
                            if (disposed.get()) {
                                runCatching { ready?.release() }
                                return@launch
                            }
                            preparing = false
                            if (ready == null) {
                                failed = true
                                openAttachment(context, path, mime ?: "audio/*")
                            } else {
                                ready.setOnCompletionListener { playing = false; runCatching { it.seekTo(0) } }
                                player = ready
                                runCatching { ready.start(); playing = true }
                            }
                        }
                    }
                    playing -> { runCatching { p.pause() }; playing = false }
                    else -> runCatching { p.start(); playing = true }
                }
            },
        )
        Spacer(Modifier.size(6.dp))
        Text("Voice message", color = tint, style = MaterialTheme.typography.bodyMedium)
    }
}

/** True if the file at [path] starts with a known image magic number (JPEG/PNG/GIF/WEBP/HEIC). */
internal fun isImageFile(path: String): Boolean = runCatching {
    java.io.File(path).inputStream().use { s ->
        val b = ByteArray(12)
        val n = s.read(b)
        if (n < 4) return false
        val u = { i: Int -> b[i].toInt() and 0xFF }
        (u(0) == 0xFF && u(1) == 0xD8) || // JPEG
            (u(0) == 0x89 && u(1) == 0x50 && u(2) == 0x4E && u(3) == 0x47) || // PNG
            (u(0) == 0x47 && u(1) == 0x49 && u(2) == 0x46) || // GIF
            (n >= 12 && u(8) == 0x57 && u(9) == 0x45 && u(10) == 0x42 && u(11) == 0x50) || // WEBP (RIFF....WEBP)
            (n >= 12 && u(4) == 0x66 && u(5) == 0x74 && u(6) == 0x79 && u(7) == 0x70) // HEIC/ISO-BMFF (ftyp)
    }
}.getOrDefault(false)

/** Share an image via the system share sheet (FileProvider uri). */
private fun shareImage(context: android.content.Context, path: String) {
    runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context, "${context.packageName}.attachments", java.io.File(path),
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "image/*"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            android.content.Intent.createChooser(intent, "Share")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/** Image MIME type from a local file's magic bytes, so a PNG/GIF/WEBP isn't saved as a .jpg. */
private fun imageMimeOf(path: String): String = runCatching {
    java.io.File(path).inputStream().use { s ->
        val b = ByteArray(12)
        val n = s.read(b)
        val u = { i: Int -> b[i].toInt() and 0xFF }
        when {
            n >= 4 && u(0) == 0x89 && u(1) == 0x50 && u(2) == 0x4E && u(3) == 0x47 -> "image/png"
            n >= 3 && u(0) == 0x47 && u(1) == 0x49 && u(2) == 0x46 -> "image/gif"
            n >= 12 && u(8) == 0x57 && u(9) == 0x45 && u(10) == 0x42 && u(11) == 0x50 -> "image/webp"
            n >= 12 && u(4) == 0x66 && u(5) == 0x74 && u(6) == 0x79 && u(7) == 0x70 -> "image/heic"
            else -> "image/jpeg"
        }
    }
}.getOrDefault("image/jpeg")

private val galleryHttp by lazy { okhttp3.OkHttpClient() }

/**
 * Save a photo or video into the device gallery (Pictures/Relay or Movies/Relay) via
 * MediaStore — no permission on API 30+. [source] is a local file path or, for an Instagram
 * reel that we only stream, its remote URL (downloaded straight into the gallery entry).
 */
internal suspend fun saveToGallery(context: android.content.Context, source: String, video: Boolean) {
    val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val remote = source.startsWith("http")
            val mime = if (video) "video/mp4" else imageMimeOf(source)
            val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "jpg"
            val collection = if (video) android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "Relay_${source.hashCode().toUInt()}.$ext")
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    if (video) "Movies/Relay" else "Pictures/Relay",
                )
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: error("MediaStore insert failed")
            try {
                resolver.openOutputStream(uri)!!.use { out ->
                    if (remote) {
                        galleryHttp.newCall(okhttp3.Request.Builder().url(source).build()).execute().use { resp ->
                            check(resp.isSuccessful) { "HTTP ${resp.code}" }
                            resp.body!!.byteStream().copyTo(out)
                        }
                    } else {
                        java.io.File(source).inputStream().use { it.copyTo(out) }
                    }
                }
                resolver.update(
                    uri,
                    android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) },
                    null, null,
                )
            } catch (e: Exception) {
                resolver.delete(uri, null, null) // don't leave a broken, half-written gallery entry
                throw e
            }
        }.isSuccess
    }
    android.widget.Toast.makeText(
        context,
        if (ok) "Saved to Photos" else "Couldn't save",
        android.widget.Toast.LENGTH_SHORT,
    ).show()
}

/** Open a downloaded attachment (PDF, doc, etc.) in an external viewer via a FileProvider uri. */
internal fun openAttachment(context: android.content.Context, path: String, mime: String?) {
    runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context, "${context.packageName}.attachments", java.io.File(path),
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime ?: "*/*")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(android.content.Intent.createChooser(intent, "Open with"))
    }
}

/** Best-effort human display name for a content Uri, for attachment file names. */
private fun displayName(context: android.content.Context, uri: android.net.Uri): String? =
    runCatching {
        context.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

private fun protocolOf(app: RelayApp, msg: MessageEntity): Protocol =
    app.transports.byId(msg.transportId)?.protocol ?: Protocol.SMS

/** Strip a "tel:"/"mailto:" scheme so we hand a plain number/email to contacts. */
private fun bareHandle(address: String): String =
    address.removePrefix("tel:").removePrefix("mailto:").trim()

/** Whether a phone number or email already resolves to a saved Android contact. */
private fun isKnownContact(context: android.content.Context, address: String): Boolean {
    if (context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS)
        != android.content.pm.PackageManager.PERMISSION_GRANTED
    ) return true // no permission: don't nag with an add button we can't verify
    val handle = bareHandle(address)
    val uri = if (handle.contains("@"))
        android.net.Uri.withAppendedPath(
            android.provider.ContactsContract.CommonDataKinds.Email.CONTENT_FILTER_URI,
            android.net.Uri.encode(handle),
        )
    else
        android.net.Uri.withAppendedPath(
            android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            android.net.Uri.encode(handle),
        )
    return runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.BaseColumns._ID), null, null, null)
            ?.use { it.count > 0 } ?: false
    }.getOrDefault(false)
}

/** Open the system "add contact" screen with the number/email prefilled. */
private fun addToContacts(context: android.content.Context, address: String) {
    val handle = bareHandle(address)
    val intent = android.content.Intent(android.content.Intent.ACTION_INSERT_OR_EDIT).apply {
        type = android.provider.ContactsContract.Contacts.CONTENT_ITEM_TYPE
        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (handle.contains("@")) putExtra(android.provider.ContactsContract.Intents.Insert.EMAIL, handle)
        else putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, handle)
    }
    runCatching { context.startActivity(intent) }
}

/**
 * Shows what the first link in [body] says about itself. The lookup is cached by URL and only
 * happens when the bubble is actually composed, so a link is fetched once and only for messages
 * the user has scrolled to — never in the background as messages arrive.
 */
@Composable
private fun LinkPreviewCard(body: String, outgoing: Boolean) {
    val url = remember(body) { com.sidephone.aviary.data.LinkPreviews.firstUrl(body) } ?: return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val app = ctx.applicationContext as? RelayApp ?: return
    val preview by produceState<com.sidephone.aviary.data.LinkPreviewEntity?>(null, url) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { app.repository.linkPreview(url) }.getOrNull()
        }
    }
    val p = preview ?: return
    val onTint = if (outgoing) Color.White else MaterialTheme.colorScheme.onSecondaryContainer

    Column(
        Modifier
            .padding(top = 6.dp)
            .widthIn(max = 260.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (outgoing) Color.White.copy(alpha = 0.16f)
                else MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
            )
            .clickable { openUrl(ctx, url) }
    ) {
        p.imageUrl?.let { image ->
            coil.compose.AsyncImage(
                model = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxWidth().height(130.dp),
            )
        }
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            p.siteName?.let {
                Text(
                    it,
                    color = onTint.copy(alpha = 0.65f),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            p.title?.let {
                Text(
                    it,
                    color = onTint,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            p.description?.let {
                Text(
                    it,
                    color = onTint.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

private fun openUrl(ctx: android.content.Context, url: String) {
    runCatching {
        ctx.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/** iMessage/Signal look: blue outgoing bubbles for every protocol, light grey for incoming. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    msg: MessageEntity,
    protocol: Protocol,
    showReceipt: Boolean,
    lastInBlock: Boolean = true,
    highlighted: Boolean = false,
    senderLabel: String? = null,
    onSenderClick: (() -> Unit)? = null,
    replyToSender: String? = null,
    quotedIsMine: Boolean = false,
    onReply: () -> Unit = {},
    onForward: () -> Unit = {},
    onDelete: () -> Unit = {},
    onRetry: () -> Unit = {},
    onReact: (String, Boolean) -> Unit = { _, _ -> },
    onEdit: () -> Unit = {},
    onUnsend: () -> Unit = {},
    canEdit: Boolean = false,
    canUnsend: Boolean = false,
    topSpacing: androidx.compose.ui.unit.Dp = 0.dp,
    compact: Boolean = false,
) {
    val clipboard = LocalClipboardManager.current
    var menuOpen by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val highlightBg by animateColorAsState(
        targetValue = if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
        else Color.Transparent,
        label = "messageHighlight",
    )
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = topSpacing)
            .clip(RoundedCornerShape(14.dp))
            .background(highlightBg)
            .padding(horizontal = 2.dp, vertical = 1.dp),
        horizontalAlignment = if (msg.outgoing) Alignment.End else Alignment.Start
    ) {
        if (senderLabel != null) {
            Text(
                senderLabel,
                style = MaterialTheme.typography.labelSmall,
                color = protocol.color,
                modifier = Modifier
                    .padding(start = 14.dp, bottom = 1.dp)
                    .then(if (onSenderClick != null) Modifier.clickable(onClick = onSenderClick) else Modifier),
            )
        }
        // iMessage inline reply: the quoted message is an outlined "ghost" bubble on the
        // QUOTED author's side (left for their message, right for yours), with a curved
        // connector line sweeping down to this reply bubble.
        if (!msg.replyToPreview.isNullOrBlank()) {
            val ghostOnRight = quotedIsMine
            val quoteShape = RoundedCornerShape(
                topStart = 15.dp, topEnd = 15.dp,
                bottomStart = if (ghostOnRight) 15.dp else 5.dp,
                bottomEnd = if (ghostOnRight) 5.dp else 15.dp,
            )
            val ghostColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
            Box(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.align(if (ghostOnRight) Alignment.TopEnd else Alignment.TopStart),
                    horizontalAlignment = if (ghostOnRight) Alignment.End else Alignment.Start,
                ) {
                    // Group threads: the quoted author's name sits above the ghost bubble.
                    if (replyToSender != null) {
                        Text(
                            replyToSender,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.padding(
                                start = if (ghostOnRight) 0.dp else 16.dp,
                                end = if (ghostOnRight) 16.dp else 0.dp,
                                bottom = 1.dp,
                            ),
                        )
                    }
                    Box(
                        Modifier
                            .widthIn(max = if (compact) 165.dp else 215.dp)
                            .clip(quoteShape)
                            .border(1.5.dp, ghostColor, quoteShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            msg.replyToPreview,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            // Curved connector from the ghost bubble's tail down toward the reply bubble.
            Canvas(Modifier.fillMaxWidth().height(14.dp)) {
                val edge = 10.dp.toPx()
                val startX = if (ghostOnRight) size.width - edge else edge
                val dir = if (ghostOnRight) -1f else 1f
                val path = Path().apply {
                    moveTo(startX, 0f)
                    quadraticBezierTo(startX, size.height, startX + dir * 12.dp.toPx(), size.height)
                }
                drawPath(path, ghostColor, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
            }
        }
        val isVideo = msg.mediaType?.startsWith("video/") == true
        // Older iMessage voice notes were stored with a generic type; recognize the CAF file itself.
        val isAudio = remember(msg.mediaPath, msg.mediaType) {
            msg.mediaType?.startsWith("audio/") == true ||
                (msg.mediaPath != null && !isVideo && msg.mediaType?.startsWith("image/") != true &&
                    com.sidephone.aviary.data.CafAudio.isCaf(java.io.File(msg.mediaPath!!)))
        }
        // A video plays from a remote URL (IG reel) OR a downloaded local file (Signal/iMessage).
        val videoSource = when {
            !msg.mediaUrl.isNullOrBlank() -> msg.mediaUrl
            isVideo -> msg.mediaPath
            else -> null
        }
        // Poster/still: images and IG-reel thumbnails live in mediaPath; a downloaded video has
        // no separate poster frame (mediaUrl is null), so it shows a play button on a dark tile.
        val posterPath = when {
            !isVideo -> msg.mediaPath
            !msg.mediaUrl.isNullOrBlank() -> msg.mediaPath
            else -> null
        }
        // Treat the attachment as an image when the mediaType says so OR — when the transport gave us
        // no/opaque type (e.g. a Signal pointer with no contentType) — when the file's magic bytes are
        // an image. Without this, such photos fall through to a plain "Attachment" label with no viewer.
        val isImage = remember(msg.mediaPath, msg.mediaType) {
            msg.mediaType?.startsWith("image/") == true ||
                ((msg.mediaType.isNullOrBlank() || msg.mediaType == "application/octet-stream") &&
                    msg.mediaPath != null && !isVideo && isImageFile(msg.mediaPath!!))
        }
        val hasThumb = msg.mediaPath != null && (isImage || isVideo)
        // Fully rounded within a block; only the last bubble gets the tail corner.
        val bubbleRadius = if (compact) 14.dp else 18.dp
        val tailRadius = if (compact) 4.dp else 5.dp
        val bubbleShape = RoundedCornerShape(
            topStart = bubbleRadius, topEnd = bubbleRadius,
            bottomStart = if (!msg.outgoing && lastInBlock) tailRadius else bubbleRadius,
            bottomEnd = if (msg.outgoing && lastInBlock) tailRadius else bubbleRadius,
        )
        val bubbleTextStyle = if (compact) {
            MaterialTheme.typography.bodyLarge.copy(fontSize = 12.5.sp, lineHeight = 16.5.sp)
        } else {
            MaterialTheme.typography.bodyLarge
        }
        val mediaMaxW = if (compact) 180.dp else 240.dp
        val mediaMaxH = if (compact) 240.dp else 320.dp
        val reactions = remember(msg.reactions) { reactionEmojis(msg.reactions) }
        Box {
            if (hasThumb && msg.body.isBlank()) {
                // Bare image/reel: no bubble background.
                MediaThumb(
                    imagePath = posterPath,
                    videoSource = videoSource,
                    shape = bubbleShape,
                    modifier = Modifier.widthIn(max = mediaMaxW).heightIn(max = mediaMaxH),
                    onLongClick = { menuOpen = true },
                )
            } else {
                Box(
                    Modifier
                        .widthIn(max = if (compact) 194.dp else 280.dp)
                        .clip(bubbleShape)
                        .background(
                            color = if (msg.outgoing) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.secondaryContainer,
                        )
                        .combinedClickable(
                            onClick = {},
                            onLongClick = { menuOpen = true },
                        )
                        .padding(
                            horizontal = if (compact) 10.dp else 13.dp,
                            vertical = if (compact) 6.dp else 8.dp,
                        )
                ) {
                    Column {
                        when {
                            hasThumb -> MediaThumb(
                                imagePath = posterPath,
                                videoSource = videoSource,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.widthIn(max = mediaMaxW).heightIn(max = mediaMaxH),
                                onLongClick = { menuOpen = true },
                            )
                            isAudio && msg.mediaPath != null -> VoiceMessage(
                                path = msg.mediaPath!!,
                                mime = msg.mediaType,
                                tint = if (msg.outgoing) Color.White
                                else MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            msg.mediaPath != null -> {
                                val ctx = androidx.compose.ui.platform.LocalContext.current
                                Text(
                                    mediaLabel(msg.mediaType),
                                    color = if (msg.outgoing) Color.White
                                    else MaterialTheme.colorScheme.onSecondaryContainer,
                                    style = bubbleTextStyle,
                                    textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                                    modifier = Modifier.clickable { openAttachment(ctx, msg.mediaPath!!, msg.mediaType) },
                                )
                            }
                        }
                        if (msg.body.isNotBlank()) {
                            Text(
                                msg.body,
                                color = if (msg.outgoing) Color.White
                                else MaterialTheme.colorScheme.onSecondaryContainer,
                                style = bubbleTextStyle,
                                modifier = if (msg.mediaPath != null) Modifier.padding(top = 6.dp) else Modifier,
                            )
                        }
                        // A card for the first link in the message, if the page says anything
                        // about itself. Only for messages with no attachment of their own — a
                        // photo already fills the bubble.
                        if (msg.mediaPath == null && msg.mediaUrl == null) {
                            LinkPreviewCard(msg.body, msg.outgoing)
                        }
                    }
                }
            }
            // Tapback reactions perch on the bubble's outer top corner, iMessage-style.
            if (reactions.isNotEmpty()) {
                Row(
                    Modifier
                        .align(if (msg.outgoing) Alignment.TopStart else Alignment.TopEnd)
                        .offset(x = if (msg.outgoing) (-8).dp else 8.dp, y = (-12).dp)
                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), CircleShape)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    reactions.take(4).forEach { Text(it, style = MaterialTheme.typography.labelMedium) }
                }
            }
            // Long-press menu: a tapback row, then reply/copy/etc.
            val myReaction = remember(msg.reactions) { ownReaction(msg.reactions) }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) {
                    for (e in listOf("❤️", "👍", "👎", "😂", "‼️", "❓")) {
                        val active = e == myReaction
                        Text(
                            e,
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (active) MaterialTheme.colorScheme.primaryContainer
                                    else Color.Transparent
                                )
                                .clickable {
                                    menuOpen = false
                                    onReact(e, shouldAddReaction(msg.reactions, e))
                                }
                                .padding(6.dp),
                        )
                    }
                }
                DropdownMenuItem(
                    text = { Text("Reply") },
                    onClick = { menuOpen = false; onReply() },
                )
                DropdownMenuItem(
                    text = { Text("Forward") },
                    onClick = { menuOpen = false; onForward() },
                )
                if (msg.body.isNotBlank()) {
                    DropdownMenuItem(
                        text = { Text("Copy") },
                        onClick = { menuOpen = false; clipboard.setText(AnnotatedString(msg.body)) },
                    )
                }
                // Save the photo, or the video itself (an IG reel downloads from its stream URL).
                val saveSource = if (isVideo) videoSource else if (isImage) msg.mediaPath else null
                if (saveSource != null) {
                    DropdownMenuItem(
                        text = { Text("Save") },
                        onClick = { menuOpen = false; scope.launch { saveToGallery(context, saveSource, isVideo) } },
                    )
                }
                if (msg.outgoing && msg.status == MessageStatus.FAILED) {
                    DropdownMenuItem(
                        text = { Text("Try again") },
                        onClick = { menuOpen = false; onRetry() },
                    )
                }
                if (canEdit && msg.body.isNotBlank()) {
                    DropdownMenuItem(
                        text = { Text("Edit") },
                        onClick = { menuOpen = false; onEdit() },
                    )
                }
                if (canUnsend) {
                    DropdownMenuItem(
                        text = { Text("Unsend") },
                        onClick = { menuOpen = false; onUnsend() },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                    onClick = { menuOpen = false; onDelete() },
                )
            }
        }
        // Classic iMessage: nothing under a sent/pending bubble — a small "Delivered" (or
        // "Read"/"Not Delivered") appears only under the most recent message once it happens.
        // Per-transport wording: Instagram says "Sent"/"Seen"; Signal shows the full
        // "Sent"→"Delivered"→"Read" progression; iMessage/SMS only "Delivered"/"Read".
        val ig = protocol == Protocol.INSTAGRAM
        val signal = protocol == Protocol.SIGNAL
        val receiptText = when (msg.status) {
            MessageStatus.FAILED -> "Not Delivered"
            MessageStatus.READ -> if (ig) "Seen" else "Read"
            MessageStatus.DELIVERED -> if (ig) "Sent" else "Delivered"
            MessageStatus.SENT -> if (ig || signal) "Sent" else null
            else -> null // PENDING -> show nothing
        }
        if (msg.outgoing && receiptText != null && (showReceipt || msg.status == MessageStatus.FAILED)) {
            Text(
                receiptText,
                style = if (compact) {
                    MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, lineHeight = 12.sp)
                } else {
                    MaterialTheme.typography.labelSmall
                },
                fontWeight = if (msg.status == MessageStatus.READ) FontWeight.SemiBold else FontWeight.Normal,
                color = if (msg.status == MessageStatus.FAILED)
                    MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(
                    top = if (compact) 1.5.dp else 2.dp,
                    end = if (compact) 3.dp else 4.dp,
                )
            )
        }
    }
}

/** Per-item outcome for sending a batch of picked attachments. */
internal sealed interface BatchAttachmentOutcome {
    val label: String
    data class Sent(override val label: String) : BatchAttachmentOutcome
    data class Failed(override val label: String, val reason: String) : BatchAttachmentOutcome
}

/**
 * Send picked attachments sequentially in selection order. A failure on one item is recorded
 * without aborting the remaining items, so every valid attachment still goes out.
 */
internal suspend fun <T> sendAttachmentBatch(
    items: List<T>,
    labelFor: (T) -> String,
    sendOne: suspend (item: T, isFirst: Boolean) -> Result<Unit>,
): List<BatchAttachmentOutcome> {
    val outcomes = ArrayList<BatchAttachmentOutcome>(items.size)
    items.forEachIndexed { idx, item ->
        val label = labelFor(item).ifBlank { "Item ${idx + 1}" }
        val res = try {
            sendOne(item, idx == 0)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        outcomes += res.fold(
            onSuccess = { BatchAttachmentOutcome.Sent(label) },
            onFailure = { BatchAttachmentOutcome.Failed(label, it.message?.ifBlank { null } ?: "Send failed") },
        )
    }
    return outcomes
}

/** Plain, per-item failure message for a batch send, or null when every item succeeded. */
internal fun formatBatchAttachmentFailures(outcomes: List<BatchAttachmentOutcome>): String? {
    val failed = outcomes.filterIsInstance<BatchAttachmentOutcome.Failed>()
    if (failed.isEmpty()) return null
    if (outcomes.size == 1) {
        val f = failed.first()
        return if (f.label == "Attachment") f.reason else "${f.label}: ${f.reason}"
    }
    val sentCount = outcomes.size - failed.size
    val detail = failed.joinToString("; ") { "${it.label}: ${it.reason}" }
    return if (sentCount > 0) "Sent $sentCount of ${outcomes.size}. Failed: $detail"
    else "Couldn't send ${failed.size} items: $detail"
}

/** Our own reaction emoji on a message (stored under key "me"), or null if none. */
internal fun ownReaction(reactionsJson: String?): String? {
    if (reactionsJson.isNullOrBlank()) return null
    return runCatching {
        org.json.JSONObject(reactionsJson).optString("me").takeIf { it.isNotBlank() }
    }.getOrNull()
}

/** Tapping the reaction we already sent removes it (add = false); a different one replaces it. */
internal fun shouldAddReaction(reactionsJson: String?, tappedEmoji: String): Boolean =
    ownReaction(reactionsJson) != tappedEmoji

/** Distinct emoji from the reactions JSON ({"sender":"emoji",...}), most-recent-ish order. */
private fun reactionEmojis(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        val o = org.json.JSONObject(json)
        o.keys().asSequence().map { o.getString(it) }.distinct().toList()
    }.getOrDefault(emptyList())
}

private const val BLOCK_GAP_MS = 3 * 60 * 1000L   // >3 min starts a new bubble group
private const val SEP_GAP_MS = 60 * 60 * 1000L    // >1 hr (or a new day) shows a time separator

/** Centered ("Today", "9:38 AM")-style separator parts, or null if continuing the last cluster. */
private fun timeSeparatorParts(prev: MessageEntity?, msg: MessageEntity): Pair<String, String>? {
    val show = prev == null ||
        (msg.timestamp - prev.timestamp) >= SEP_GAP_MS ||
        !sameDay(prev.timestamp, msg.timestamp)
    return if (show) formatSeparatorParts(msg.timestamp) else null
}

private fun sameDay(a: Long, b: Long): Boolean {
    val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
    val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
    return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
        ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
}

private fun formatSeparatorParts(ts: Long): Pair<String, String> {
    val time = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
        .format(java.util.Date(ts))
    val now = java.util.Calendar.getInstance()
    val then = java.util.Calendar.getInstance().apply { timeInMillis = ts }
    val sameYear = now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR)
    val dayDiff = now.get(java.util.Calendar.DAY_OF_YEAR) - then.get(java.util.Calendar.DAY_OF_YEAR)
    val prefix = when {
        sameYear && dayDiff == 0 -> "Today"
        sameYear && dayDiff == 1 -> "Yesterday"
        sameYear -> java.text.SimpleDateFormat("EEE, MMM d", java.util.Locale.getDefault()).format(java.util.Date(ts))
        else -> java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date(ts))
    }
    return prefix to time
}

@Composable
private fun ThreadSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    matchCount: Int,
    matchIndex: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.foundation.text.BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                ),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.weight(1f).focusRequester(focusRequester),
                decorationBox = { inner ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.weight(1f)) {
                            if (query.isEmpty()) {
                                Text("Search", fontSize = 14.sp, color = MaterialTheme.colorScheme.outline)
                            }
                            inner()
                        }
                        if (query.isNotBlank()) {
                            Text(
                                if (matchCount > 0) "${matchIndex + 1}/$matchCount" else "0/0",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }
                },
            )
            IconButton(
                onClick = onPrev,
                enabled = matchCount > 0,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    Icons.Filled.KeyboardArrowUp,
                    contentDescription = "Previous match",
                    tint = if (matchCount > 0) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                )
            }
            IconButton(
                onClick = onNext,
                enabled = matchCount > 0,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    Icons.Filled.KeyboardArrowDown,
                    contentDescription = "Next match",
                    tint = if (matchCount > 0) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Close",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        HairlineDivider()
    }
}

/** Bar above the composer while composing an inline reply; shows the quoted message. */
@Composable
private fun ReplyPreviewBar(
    target: MessageEntity,
    senderName: String,
    onCancel: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // A colored accent rule, iMessage/Mail reply style.
        Box(
            Modifier
                .padding(end = 10.dp)
                .width(3.dp)
                .height(32.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary)
        )
        Column(Modifier.weight(1f)) {
            Text(
                "Replying to $senderName",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                target.body.ifBlank { mediaLabel(target.mediaType) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
            Icon(
                Icons.Default.Close,
                contentDescription = "Cancel reply",
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Whether a full on-screen keyboard is covering the screen.
 *
 * "An input method is showing" isn't the question: the SP-01 types on its physical keypad through
 * an input method too (Traditional T9), and that one reports as visible while drawing at most a
 * small suggestion strip. What matters is how much screen is lost, so this only counts a keyboard
 * taller than a third of the display — the on-screen keyboard here takes about two thirds; T9's
 * strip is a fraction of that. Judging by height rather than by which input method is active also
 * stays right if T9 is switched to its on-screen keypad.
 *
 * Compose's own `WindowInsets.isImeVisible` only works once a window opts out of fitting system
 * windows, which this app doesn't, so this reads the window's raw root insets, which report the
 * keyboard on API 30+ regardless. Re-checked on every layout pass, which `adjustResize` triggers
 * whenever the keyboard opens, closes, or changes size.
 */
@Composable
private fun rememberOnScreenKeyboardVisible(): Boolean {
    val view = androidx.compose.ui.platform.LocalView.current
    var visible by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(view) {
        var lastHeight = -1
        fun check() {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(view)
            val ime = androidx.core.view.WindowInsetsCompat.Type.ime()
            val height = if (insets?.isVisible(ime) == true) insets.getInsets(ime).bottom else 0
            val screen = view.resources.displayMetrics.heightPixels
            if (height != lastHeight) {
                lastHeight = height
                android.util.Log.d("Keyboard", "input method height $height of $screen px")
            }
            visible = height > screen / 3
        }
        val listener = android.view.ViewTreeObserver.OnGlobalLayoutListener { check() }
        view.viewTreeObserver.addOnGlobalLayoutListener(listener)
        check()
        onDispose { view.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
    }
    return visible
}

/** iMessage-style pill composer with the circular ↑ send button. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Composer(
    draft: String,
    onDraftChange: (String) -> Unit,
    sendProtocol: Protocol,
    onAttach: () -> Unit,
    onSend: () -> Unit,
    onSendVoice: (ByteArray) -> Unit,
    compact: Boolean = false,
    mentionCandidates: List<Pair<String, String>> = emptyList(), // (aci, display name)
    onMentionInserted: (aci: String, token: String) -> Unit = { _, _ -> },
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val recorder = remember { com.sidephone.aviary.data.VoiceRecorder(context) }
    var recording by remember { mutableStateOf(false) }
    var elapsed by remember { mutableStateOf(0) }
    val micPermission = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted && recorder.start()) recording = true }
    LaunchedEffect(recording) {
        elapsed = 0
        while (recording) { kotlinx.coroutines.delay(1000); elapsed++ }
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { if (recorder.isRecording) recorder.cancel() }
    }

    // While recording, the composer becomes a record bar: cancel · timer · send.
    if (recording) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { recorder.cancel(); recording = false }) {
                Icon(Icons.Default.Delete, contentDescription = "Cancel", tint = MaterialTheme.colorScheme.error)
            }
            Box(Modifier.size(9.dp).background(MaterialTheme.colorScheme.error, CircleShape))
            Spacer(Modifier.size(10.dp))
            Text(
                "%d:%02d".format(elapsed / 60, elapsed % 60),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier.size(40.dp).background(MaterialTheme.colorScheme.primary, CircleShape).clickable {
                    val bytes = recorder.stop()
                    recording = false
                    if (bytes != null && bytes.isNotEmpty()) onSendVoice(bytes)
                },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.ArrowUpward, contentDescription = "Send", tint = Color.White, modifier = Modifier.size(22.dp))
            }
        }
        return
    }

    // Active @-mention query: a trailing "@word" (start- or space-anchored) with no space after it.
    // Only in group chats that supply candidates (Signal). Suggests matching members to insert.
    val atMatch = if (mentionCandidates.isNotEmpty())
        Regex("(?:^|\\s)@([\\p{L}0-9._-]*)$").find(draft) else null
    val mentionQuery = atMatch?.groupValues?.get(1)
    val suggestions = if (mentionQuery != null)
        mentionCandidates.filter { it.second.contains(mentionQuery, ignoreCase = true) }.take(6)
    else emptyList()

    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) {
        if (suggestions.isNotEmpty()) {
            androidx.compose.material3.Surface(
                tonalElevation = 3.dp, shadowElevation = 4.dp,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.padding(horizontal = 12.dp).fillMaxWidth(),
            ) {
                Column {
                    suggestions.forEach { (aci, name) ->
                        Text(
                            "@$name",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.fillMaxWidth().clickable {
                                val at = atMatch ?: return@clickable
                                val atIndex = at.range.first + at.value.indexOf('@')
                                onDraftChange(draft.substring(0, atIndex) + "@" + name + " ")
                                onMentionInserted(aci, "@$name")
                            }.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
        HairlineDivider()
    // Height matters here more than anywhere else in the app. On a 480x640 screen the keyboard
    // takes two thirds of the display, leaving about 55dp under the top bar for the message list
    // AND this row. The stock OutlinedTextField wants 56dp on its own with fixed 16dp inner
    // padding, so when the row got squeezed the padding held and the text line absorbed the loss
    // — typing showed up as a one-pixel sliver. This row now needs ~48dp, and the field below
    // controls its own padding so it can't happen again.
    val buttonSize = if (compact) 32.dp else 40.dp
    val composerTextStyle = if (compact) {
        MaterialTheme.typography.bodyLarge.copy(fontSize = 13.sp, lineHeight = 17.sp)
    } else {
        MaterialTheme.typography.bodyLarge
    }
    Row(
        Modifier.fillMaxWidth().padding(
            horizontal = if (compact) 6.dp else 8.dp,
            vertical = if (compact) 5.dp else 6.dp,
        ),
        verticalAlignment = Alignment.Bottom
    ) {
        Box(
            Modifier.size(buttonSize).clickable(onClick = onAttach),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = "Attach",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(if (compact) 20.dp else 26.dp),
            )
        }
        Spacer(Modifier.size(if (compact) 3.dp else 4.dp))
        // Same pill as OutlinedTextField, built from its own parts so the inner padding is ours.
        val borderColor = composerBorderColor()
        val fieldColors = OutlinedTextFieldDefaults.colors(
            unfocusedBorderColor = borderColor,
            focusedBorderColor = borderColor,
        )
        val fieldInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        val fieldShape = RoundedCornerShape(if (compact) 16.dp else 22.dp)
        androidx.compose.foundation.text.BasicTextField(
            value = draft,
            onValueChange = onDraftChange,
            modifier = Modifier.weight(1f).heightIn(min = buttonSize),
            textStyle = composerTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
            // Past four lines the field scrolls inside itself; if the keyboard leaves less room
            // than that, it scrolls sooner, keeping the line you're typing on in view.
            maxLines = 4,
            interactionSource = fieldInteraction,
            decorationBox = { inner ->
                OutlinedTextFieldDefaults.DecorationBox(
                    value = draft,
                    innerTextField = inner,
                    enabled = true,
                    singleLine = false,
                    visualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
                    interactionSource = fieldInteraction,
                    placeholder = {
                        Text(
                            when (sendProtocol) {
                                Protocol.IMESSAGE -> "iMessage"
                                Protocol.SMS -> "Text Message · SMS"
                                else -> sendProtocol.displayName
                            },
                            style = composerTextStyle,
                            color = MaterialTheme.colorScheme.outline
                        )
                    },
                    colors = fieldColors,
                    contentPadding = if (compact) {
                        PaddingValues(horizontal = 11.dp, vertical = 6.dp)
                    } else {
                        PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    },
                    container = {
                        OutlinedTextFieldDefaults.ContainerBox(
                            enabled = true,
                            isError = false,
                            interactionSource = fieldInteraction,
                            colors = fieldColors,
                            shape = fieldShape,
                        )
                    },
                )
            },
        )
        Spacer(Modifier.size(if (compact) 6.dp else 8.dp))
        // Send button when there's text; otherwise a grey mic button to record a voice note.
        if (draft.isNotBlank()) {
            Box(
                Modifier.size(buttonSize)
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                    .clickable(onClick = onSend),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.ArrowUpward,
                    contentDescription = "Send",
                    tint = Color.White,
                    modifier = Modifier.size(if (compact) 18.dp else 22.dp),
                )
            }
        } else {
            Box(
                Modifier.size(buttonSize)
                    .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape)
                    .clickable {
                        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED
                        ) {
                            if (recorder.start()) recording = true
                        } else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.Mic,
                    contentDescription = "Record voice",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(if (compact) 18.dp else 22.dp),
                )
            }
        }
    }
    } // Column (mention dropdown + input row)
}

/**
 * A media thumbnail. For an Instagram reel/video it overlays a ▶ badge and, on tap, streams the
 * clip straight from its source URL in a fullscreen player — no video download.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaThumb(
    imagePath: String?,
    videoSource: String?,
    shape: androidx.compose.ui.graphics.Shape,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
) {
    var playing by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Box(
        modifier = modifier
            .clip(shape)
            .then(
                when {
                    videoSource != null -> Modifier.combinedClickable(onLongClick = onLongClick) { playing = true }
                    // tap image → viewer
                    imagePath != null -> Modifier.combinedClickable(onLongClick = onLongClick) { viewing = true }
                    else -> Modifier
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (imagePath != null) {
            coil.compose.AsyncImage(
                model = coil.request.ImageRequest.Builder(androidx.compose.ui.platform.LocalContext.current)
                    .data(java.io.File(imagePath)).build(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
            )
        } else {
            // Downloaded video with no poster frame — a dark tile sized for the play button.
            Box(Modifier.size(width = 220.dp, height = 150.dp).background(Color.Black))
        }
        if (videoSource != null) {
            Box(
                Modifier.size(48.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "Play", tint = Color.White, modifier = Modifier.size(30.dp))
            }
        }
    }
    if (playing && videoSource != null) {
        VideoPlayerDialog(videoSource) { playing = false }
    }
    if (viewing && imagePath != null) {
        FullScreenImage(imagePath) { viewing = false }
    }
}

@Composable
internal fun VideoPlayerDialog(videoSource: String, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val uri = remember(videoSource) {
        if (videoSource.startsWith("http")) android.net.Uri.parse(videoSource)
        else android.net.Uri.fromFile(java.io.File(videoSource))
    }
    val player = remember(videoSource) {
        androidx.media3.exoplayer.ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(androidx.media3.common.MediaItem.fromUri(uri))
            repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE
            playWhenReady = true
            prepare()
        }
    }
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(player, lifecycleOwner) {
        var resumeOnStart = false
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    resumeOnStart = player.playWhenReady
                    player.pause()
                }
                androidx.lifecycle.Lifecycle.Event.ON_START -> {
                    if (resumeOnStart) {
                        resumeOnStart = false
                        player.play()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            player.release()
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { c ->
                    androidx.media3.ui.PlayerView(c).apply {
                        this.player = player
                        // Letterbox to the video's real aspect ratio instead of stretching.
                        resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                        useController = true
                        setShowNextButton(false)
                        setShowPreviousButton(false)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            Row(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
                IconButton(onClick = { scope.launch { saveToGallery(ctx, videoSource, video = true) } }) {
                    Icon(Icons.Filled.Download, contentDescription = "Save", tint = Color.White)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                }
            }
        }
    }
}

/** Full-screen image viewer: pinch/double-tap to zoom, drag to pan, share or save. */
@Composable
internal fun FullScreenImage(path: String, onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var scale by remember { mutableStateOf(1f) }
        var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            coil.compose.AsyncImage(
                model = java.io.File(path),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 5f)
                            offset = if (scale > 1f) offset + pan else androidx.compose.ui.geometry.Offset.Zero
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1f) { scale = 1f; offset = androidx.compose.ui.geometry.Offset.Zero }
                                else scale = 2.5f
                            },
                        )
                    }
                    .graphicsLayer(
                        scaleX = scale, scaleY = scale,
                        translationX = offset.x, translationY = offset.y,
                    ),
            )
            Row(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
                IconButton(onClick = { shareImage(context, path) }) {
                    Icon(Icons.Filled.Share, contentDescription = "Share", tint = Color.White)
                }
                IconButton(onClick = { scope.launch { saveToGallery(context, path, video = false) } }) {
                    Icon(Icons.Filled.Download, contentDescription = "Save", tint = Color.White)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                }
            }
        }
    }
}

/** The "other person is typing" bubble shown at the bottom of a thread. */
@Composable
private fun TypingBubble() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Box(
            Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                "•  •  •",
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}
