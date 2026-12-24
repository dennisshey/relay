package com.sidephone.aviary.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sidephone.aviary.RelayApp
import com.sidephone.aviary.data.Contacts
import com.sidephone.aviary.data.DeviceContact
import com.sidephone.aviary.data.displayTitle
import com.sidephone.aviary.transport.instagram.InstagramApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class NewChatNetwork(val label: String) {
    MESSAGES("Messages"),
    SIGNAL("Signal"),
    INSTAGRAM("Instagram"),
}

@Composable
fun NewMessageScreen(app: RelayApp, onOpenThread: (Long) -> Unit, onBack: () -> Unit) {
    var network by remember { mutableStateOf(NewChatNetwork.MESSAGES) }
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun run(block: suspend () -> Result<Long>) {
        if (busy) return
        scope.launch {
            busy = true; error = null
            block().onSuccess { onOpenThread(it) }
                .onFailure { error = it.message ?: "Couldn't start conversation" }
            busy = false
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SimpleTopBar(title = "New message", onBack = onBack) },
    ) { padding ->
        val header: @Composable () -> Unit = {
            Spacer(Modifier.size(8.dp))
            SegmentedControl(
                options = NewChatNetwork.entries.map { it.label },
                selectedIndex = network.ordinal,
                onSelect = { idx ->
                    network = NewChatNetwork.entries[idx]
                    error = null
                    query = ""
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.size(10.dp))
            val placeholder = when (network) {
                NewChatNetwork.MESSAGES -> "Name or phone number"
                NewChatNetwork.SIGNAL -> "Name, number, or @username"
                NewChatNetwork.INSTAGRAM -> "Search Instagram"
            }
            BasicTextField(
                value = query,
                onValueChange = { query = it; error = null },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 15.sp,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.weight(1f)) {
                            if (query.isEmpty()) {
                                Text(
                                    placeholder,
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.outline,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                        if (query.isNotEmpty()) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Clear",
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(17.dp).clickable { query = ""; error = null },
                            )
                        }
                    }
                },
            )
            error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Spacer(Modifier.size(8.dp))
        }

        Column(Modifier.padding(padding).padding(horizontal = 12.dp).fillMaxSize()) {
            if (network != NewChatNetwork.MESSAGES) header()

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (network) {
                    NewChatNetwork.MESSAGES -> MessagesPicker(
                        context = context,
                        query = query,
                        busy = busy,
                        header = header,
                        onStart = { addr ->
                            run {
                                if (addr.contains("@")) app.imessageTransport.startConversation(addr)
                                else app.smsTransport.startConversation(addr)
                            }
                        },
                        onStartGroup = { numbers ->
                            run {
                                val imsg = app.imessageTransport.startGroup(numbers)
                                val why = imsg.exceptionOrNull()
                                if (why is com.sidephone.aviary.transport.imessage.IMessageTransport.NotImessageGroup) {
                                    app.smsTransport.startGroup(numbers)
                                } else imsg
                            }
                        },
                    )
                    NewChatNetwork.SIGNAL -> SignalPicker(
                        app = app,
                        query = query,
                        busy = busy,
                        onOpenThread = onOpenThread,
                        onStartNew = { run { app.signalTransport.startConversation(it) } },
                        onStartAci = { aci, name -> run { app.signalTransport.startWithAci(aci, name) } },
                        onStartGroup = { members, name ->
                            run { app.signalTransport.startGroup(members, name) }
                        },
                    )
                    NewChatNetwork.INSTAGRAM -> InstagramPicker(
                        app = app,
                        query = query,
                        busy = busy,
                        onPick = { u -> run { app.instagramTransport.startConversationWithUser(u.pk, u.username) } },
                        onStartGroup = { users, name ->
                            run { app.instagramTransport.startGroup(users, name) }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MessagesPicker(
    context: android.content.Context,
    query: String,
    busy: Boolean,
    header: @Composable () -> Unit,
    onStart: (String) -> Unit,
    onStartGroup: (List<String>) -> Unit,
) {
    var hasContacts by remember { mutableStateOf(Contacts.hasPermission(context)) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasContacts = it
    }
    val contacts by produceState(emptyList<DeviceContact>(), hasContacts) {
        value = if (hasContacts) withContext(Dispatchers.IO) { Contacts.all(context) } else emptyList()
    }
    val emails by produceState(emptyList<DeviceContact>(), hasContacts) {
        value = if (hasContacts) withContext(Dispatchers.IO) { Contacts.emails(context) } else emptyList()
    }
    val filtered = remember(contacts, query) {
        val q = query.trim()
        if (q.isBlank()) contacts else {
            val d = q.filter { it.isDigit() }
            contacts.filter {
                it.name.contains(q, true) ||
                    (d.length >= 3 && it.number.filter { c -> c.isDigit() }.contains(d))
            }
        }
    }
    val filteredEmails = remember(emails, query) {
        val q = query.trim()
        if (q.isBlank()) emails else emails.filter {
            it.name.contains(q, true) || it.number.contains(q, true)
        }
    }
    val looksLikeNumber = query.isNotBlank() && query.any { it.isDigit() } &&
        query.all { it.isDigit() || it in "+-() ." }
    val looksLikeEmail = query.trim().let { it.contains("@") && it.substringAfter("@").contains(".") }

    var groupMode by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<DeviceContact>() }
    fun toggle(c: DeviceContact) {
        val i = selected.indexOfFirst {
            it.number.filter(Char::isDigit).takeLast(10) == c.number.filter(Char::isDigit).takeLast(10)
        }
        if (i >= 0) selected.removeAt(i) else selected.add(c)
    }

    LazyColumn(Modifier.fillMaxSize()) {
        item("header") { header() }
        item("groupControls") {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { groupMode = !groupMode; if (!groupMode) selected.clear() },
                ) {
                    Text(
                        if (groupMode) "Cancel" else "New group",
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
                if (groupMode && selected.size >= 2) {
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = { onStartGroup(selected.map { it.number }) },
                        enabled = !busy,
                    ) {
                        Text("Start (${selected.size})")
                    }
                }
            }
            if (groupMode && selected.isNotEmpty()) {
                Text(
                    selected.joinToString(", ") { it.name },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
            if (!hasContacts) {
                TextButton(onClick = { permLauncher.launch(android.Manifest.permission.READ_CONTACTS) }) {
                    Text("Allow contacts to search people")
                }
            }
            HairlineDivider()
        }
        if (!groupMode && looksLikeNumber) item("raw") {
            ContactRow("Message ${query.trim()}", null, !busy) { onStart(query) }
            HairlineDivider()
        }
        if (!groupMode && looksLikeEmail) item("rawEmail") {
            ContactRow("iMessage ${query.trim()}", null, !busy) { onStart(query.trim()) }
            HairlineDivider()
        }
        items(filtered, key = { "n|" + it.name + "|" + it.number }) { c ->
            val picked = groupMode && selected.any {
                it.number.filter(Char::isDigit).takeLast(10) == c.number.filter(Char::isDigit).takeLast(10)
            }
            ContactRow(c.name, c.number, !busy, checked = if (groupMode) picked else null) {
                if (groupMode) toggle(c) else onStart(c.number)
            }
            HairlineDivider()
        }
        if (!groupMode) items(filteredEmails, key = { "e|" + it.name + "|" + it.number }) { c ->
            ContactRow(c.name, "${c.number} · iMessage", !busy) { onStart(c.number) }
            HairlineDivider()
        }
    }
}

private data class SignalGroupCandidate(val id: String, val label: String)

@Composable
private fun SignalPicker(
    app: RelayApp,
    query: String,
    busy: Boolean,
    onOpenThread: (Long) -> Unit,
    onStartNew: (String) -> Unit,
    onStartAci: (String, String) -> Unit,
    onStartGroup: (List<String>, String?) -> Unit,
) {
    val allConvos by app.repository.allNonHiddenConversations().collectAsState(initial = emptyList())
    val convos = remember(allConvos, query) {
        allConvos.filter { it.transportId == "signal" && !it.externalId.startsWith("group:") }
            .filter { query.isBlank() || it.title.contains(query.trim(), true) }
    }
    val existingAcis = remember(allConvos) {
        allConvos.filter { it.transportId == "signal" }.map { it.externalId }.toSet()
    }
    val groupMemberAcis by produceState(emptyList<String>()) {
        value = withContext(Dispatchers.IO) {
            runCatching { app.repository.signalGroupMemberAcis() }.getOrDefault(emptyList())
        }
    }
    val members = remember(groupMemberAcis, existingAcis, query) {
        groupMemberAcis.filter { it !in existingAcis }
            .map { aci -> aci to (app.contactNames.get(aci) ?: "Signal user") }
            .filter { query.isBlank() || it.second.contains(query.trim(), true) }
            .sortedBy { it.second }
    }
    var groupMode by remember { mutableStateOf(false) }
    var groupName by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<SignalGroupCandidate>() }
    fun toggle(candidate: SignalGroupCandidate) {
        val idx = selected.indexOfFirst { it.id.equals(candidate.id, ignoreCase = true) }
        if (idx >= 0) selected.removeAt(idx) else selected.add(candidate)
    }

    PinnedGroupPicker(
        controls = {
            GroupPickerControls(
                groupMode = groupMode,
                selectedLabels = selected.map { it.label },
                minMembers = SIGNAL_GROUP_MIN_MEMBERS,
                groupName = groupName,
                busy = busy,
                onToggleGroupMode = {
                    groupMode = !groupMode
                    if (!groupMode) {
                        selected.clear()
                        groupName = ""
                    }
                },
                onGroupNameChange = { groupName = it },
                onStart = { onStartGroup(selected.map { it.id }, groupName.trim().ifBlank { null }) },
            )
        },
    ) {
        items(convos, key = { "c${it.id}" }) { c ->
            val picked = groupMode && selected.any { it.id.equals(c.externalId, ignoreCase = true) }
            ContactRow(c.displayTitle, null, !busy, checked = if (groupMode) picked else null) {
                if (groupMode) toggle(SignalGroupCandidate(c.externalId, c.displayTitle))
                else onOpenThread(c.id)
            }
            HairlineDivider()
        }
        if (members.isNotEmpty()) item("hdr") {
            Text(
                "From your groups",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
            )
        }
        items(members, key = { "m${it.first}" }) { (aci, name) ->
            val picked = groupMode && selected.any { it.id.equals(aci, ignoreCase = true) }
            ContactRow(name, "In your groups", !busy, checked = if (groupMode) picked else null) {
                if (groupMode) toggle(SignalGroupCandidate(aci, name))
                else onStartAci(aci, name)
            }
            HairlineDivider()
        }
        if (query.isNotBlank()) item("new") {
            val trimmed = query.trim()
            if (groupMode) {
                val picked = selected.any { it.id.equals(trimmed, ignoreCase = true) }
                ContactRow("Add $trimmed", null, !busy, checked = picked) {
                    toggle(SignalGroupCandidate(trimmed, trimmed))
                }
            } else {
                ContactRow("New Signal chat: $trimmed", null, !busy) { onStartNew(query) }
            }
        }
    }
}

@Composable
private fun InstagramPicker(
    app: RelayApp,
    query: String,
    busy: Boolean,
    onPick: (InstagramApi.IgUser) -> Unit,
    onStartGroup: (List<InstagramApi.IgUser>, String?) -> Unit,
) {
    val results by produceState(emptyList<InstagramApi.IgUser>(), query) {
        if (query.isBlank()) {
            value = emptyList(); return@produceState
        }
        delay(350)
        value = app.instagramTransport.searchUsers(query.trim())
    }
    var groupMode by remember { mutableStateOf(false) }
    var groupName by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<InstagramApi.IgUser>() }
    fun toggle(user: InstagramApi.IgUser) {
        val idx = selected.indexOfFirst { it.pk == user.pk }
        if (idx >= 0) selected.removeAt(idx) else selected.add(user)
    }

    PinnedGroupPicker(
        controls = {
            GroupPickerControls(
                groupMode = groupMode,
                selectedLabels = selected.map { it.fullName.ifBlank { "@${it.username}" } },
                minMembers = INSTAGRAM_GROUP_MIN_MEMBERS,
                groupName = groupName,
                busy = busy,
                onToggleGroupMode = {
                    groupMode = !groupMode
                    if (!groupMode) {
                        selected.clear()
                        groupName = ""
                    }
                },
                onGroupNameChange = { groupName = it },
                onStart = { onStartGroup(selected.toList(), groupName.trim().ifBlank { null }) },
            )
        },
    ) {
        items(results, key = { it.pk }) { u ->
            val picked = groupMode && selected.any { it.pk == u.pk }
            ContactRow(
                title = u.fullName.ifBlank { u.username },
                subtitle = "@${u.username}",
                enabled = !busy,
                checked = if (groupMode) picked else null,
            ) {
                if (groupMode) toggle(u) else onPick(u)
            }
            HairlineDivider()
        }
    }
}

internal const val SIGNAL_GROUP_MIN_MEMBERS = 1
internal const val INSTAGRAM_GROUP_MIN_MEMBERS = 2

internal fun canStartGroup(selectedCount: Int, minMembers: Int): Boolean =
    selectedCount >= minMembers

internal data class GroupPickerControlsState(
    val toggleLabel: String,
    val startLabel: String?,
    val showGroupNameField: Boolean,
)

internal fun groupPickerControlsState(
    groupMode: Boolean,
    selectedCount: Int,
    minMembers: Int,
): GroupPickerControlsState = GroupPickerControlsState(
    toggleLabel = if (groupMode) "Cancel" else "New group",
    startLabel = if (groupMode && canStartGroup(selectedCount, minMembers)) "Start ($selectedCount)" else null,
    showGroupNameField = groupMode,
)

@Composable
private fun PinnedGroupPicker(
    controls: @Composable () -> Unit,
    listContent: LazyListScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        controls()
        HairlineDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), content = listContent)
    }
}

@Composable
private fun GroupPickerControls(
    groupMode: Boolean,
    selectedLabels: List<String>,
    minMembers: Int,
    groupName: String,
    busy: Boolean,
    onToggleGroupMode: () -> Unit,
    onGroupNameChange: (String) -> Unit,
    onStart: () -> Unit,
) {
    val state = groupPickerControlsState(groupMode, selectedLabels.size, minMembers)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onToggleGroupMode) {
                Text(
                    state.toggleLabel,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
            state.startLabel?.let { label ->
                Spacer(Modifier.weight(1f))
                Button(onClick = onStart, enabled = !busy) {
                    Text(label)
                }
            }
        }
        if (state.showGroupNameField) {
            BasicTextField(
                value = groupName,
                onValueChange = onGroupNameChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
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
                        Box(Modifier.weight(1f)) {
                            if (groupName.isEmpty()) {
                                Text(
                                    "Group name (optional)",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.outline,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    }
                },
            )
            if (selectedLabels.isNotEmpty()) {
                Text(
                    selectedLabels.joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ContactRow(
    title: String,
    subtitle: String?,
    enabled: Boolean,
    checked: Boolean? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (checked != null) {
            Checkbox(checked = checked, onCheckedChange = { onClick() }, enabled = enabled)
            Spacer(Modifier.size(6.dp))
        }
        Column {
            Text(
                title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
