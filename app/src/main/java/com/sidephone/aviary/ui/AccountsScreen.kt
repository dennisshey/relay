package com.sidephone.aviary.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sidephone.aviary.RelayApp
import com.sidephone.aviary.data.AccountBackup
import com.sidephone.aviary.data.BackupSnapshot
import com.sidephone.aviary.data.LocalBackup
import com.sidephone.aviary.transport.BatteryOptimization
import com.sidephone.aviary.transport.MessageTransport
import com.sidephone.aviary.transport.TransportStatus
import com.sidephone.aviary.transport.imessage.IMessageTransport
import com.sidephone.aviary.transport.instagram.InstagramTransport
import com.sidephone.aviary.transport.signal.SignalTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale

private sealed interface BackupDialogState {
    data object Idle : BackupDialogState
    data class Export(val uri: Uri) : BackupDialogState
    data class Import(val uri: Uri) : BackupDialogState
    data class ConfirmRestore(val snapshot: BackupSnapshot) : BackupDialogState
}

@Composable
fun AccountsScreen(
    app: RelayApp,
    onLinkSignal: () -> Unit,
    onSetupImessage: () -> Unit,
    onLoginInstagram: () -> Unit,
    onOpenArchived: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val archived by app.repository.archivedConversations().collectAsState(initial = emptyList())
    var backupDialog by remember { mutableStateOf<BackupDialogState>(BackupDialogState.Idle) }
    var backupBusy by remember { mutableStateOf(false) }

    val createBackupDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> if (uri != null) backupDialog = BackupDialogState.Export(uri) }
    val openBackupDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) backupDialog = BackupDialogState.Import(uri) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SimpleTopBar(title = "Accounts", onBack = onBack) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "Everything stays on this phone: credentials and messages are stored " +
                    "encrypted on-device and never pass through a relay server.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )

            // Battery-optimization exemption — the biggest lever for reliable background delivery.
            var batteryOk by remember { mutableStateOf(BatteryOptimization.isIgnoring(context)) }
            val batteryLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { batteryOk = BatteryOptimization.isIgnoring(context) }
            if (!batteryOk) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .padding(14.dp),
                ) {
                    Text(
                        "Allow unrestricted background",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.size(4.dp))
                    Text(
                        "Android may kill Relay in the background, which delays or drops " +
                            "notifications. Exempt it from battery optimization for reliable delivery.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = { batteryLauncher.launch(BatteryOptimization.requestIntent(context)) }) {
                        Text("Allow")
                    }
                }
                Spacer(Modifier.size(6.dp))
            }

            HairlineDivider()
            app.transports.all().forEach { transport ->
                val isSignal = transport is SignalTransport
                val isImessage = transport is IMessageTransport
                val isInstagram = transport is InstagramTransport
                TransportRow(
                    transport = transport,
                    action = when {
                        isSignal -> onLinkSignal
                        isImessage -> onSetupImessage
                        isInstagram -> onLoginInstagram
                        else -> null
                    },
                    actionLabel = when {
                        isSignal && app.signalTransport.isRegistered() -> "Re-link"
                        isSignal -> "Link"
                        isImessage -> "Set up"
                        isInstagram -> "Log in"
                        else -> "Link"
                    },
                    alwaysShowAction = isSignal || isImessage || isInstagram,
                )
                HairlineDivider(Modifier.padding(start = 16.dp))
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenArchived)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.Archive,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "Archived",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                if (archived.isNotEmpty()) {
                    Text(
                        "${archived.size}",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            HairlineDivider()

            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    "Encrypted backup",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.size(2.dp))
                Text(
                    "Saves messages, media, and linked accounts with a passphrase you type. Passphrases are never stored.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
                Spacer(Modifier.size(10.dp))
                if (backupBusy) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                                createBackupDoc.launch("relay-backup-$stamp.rlbk")
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("Back up") }
                        OutlinedButton(
                            onClick = { openBackupDoc.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Restore") }
                    }
                }
            }

            Spacer(Modifier.size(14.dp))
            Text(
                "i ♥ elliana",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                textAlign = TextAlign.Center,
            )
        }
    }

    when (val dialog = backupDialog) {
        is BackupDialogState.Idle -> Unit
        is BackupDialogState.Export -> PassphraseDialog(
            title = "Back up",
            confirmLabel = "Back up",
            requireConfirmation = true,
            onDismiss = { backupDialog = BackupDialogState.Idle },
            onSubmit = { pass ->
                backupDialog = BackupDialogState.Idle
                scope.launch {
                    backupBusy = true
                    val chars = pass.toCharArray()
                    val result = runCatching {
                        withContext(Dispatchers.IO) {
                            val snapshot = app.repository.exportBackupSnapshot()
                                .copy(accounts = AccountBackup.exportAccounts(context))
                            val encrypted = LocalBackup.encrypt(snapshot, chars)
                            context.contentResolver.openOutputStream(dialog.uri)?.use { out ->
                                out.write(encrypted)
                                out.flush()
                            } ?: error("Couldn't open backup file")
                            snapshot.conversations.size to snapshot.messages.size
                        }
                    }
                    Arrays.fill(chars, '\u0000')
                    backupBusy = false
                    result.onSuccess { (c, m) ->
                        snackbar.showSnackbar("Backed up $c conversations, $m messages")
                    }.onFailure { e ->
                        snackbar.showSnackbar(e.message ?: "Backup failed")
                    }
                }
            },
        )
        is BackupDialogState.Import -> PassphraseDialog(
            title = "Restore",
            confirmLabel = "Restore",
            requireConfirmation = false,
            onDismiss = { backupDialog = BackupDialogState.Idle },
            onSubmit = { pass ->
                backupDialog = BackupDialogState.Idle
                scope.launch {
                    backupBusy = true
                    val chars = pass.toCharArray()
                    val result = runCatching {
                        withContext(Dispatchers.IO) {
                            val bytes = context.contentResolver.openInputStream(dialog.uri)?.use {
                                it.readBytes()
                            } ?: error("Couldn't read backup file")
                            LocalBackup.decrypt(bytes, chars)
                        }
                    }
                    Arrays.fill(chars, '\u0000')
                    backupBusy = false
                    result.onSuccess { snapshot ->
                        backupDialog = BackupDialogState.ConfirmRestore(snapshot)
                    }.onFailure { e ->
                        snackbar.showSnackbar(e.message ?: "Restore failed")
                    }
                }
            },
        )
        is BackupDialogState.ConfirmRestore -> {
            val snapshot = dialog.snapshot
            val linkedNow = buildList {
                if (snapshot.accounts.hasSignal && app.signalTransport.isRegistered()) add("Signal")
                if (snapshot.accounts.hasImessage && app.imessageTransport.isRegistered()) add("iMessage")
                if (snapshot.accounts.hasInstagram && app.instagramTransport.isLoggedIn()) add("Instagram")
            }
            val titleText = if (snapshot.accounts.hasAny) "Replace messages and accounts?" else "Replace messages?"
            val bodyText = when {
                linkedNow.isNotEmpty() ->
                    "This replaces the messages on this phone and overwrites your linked ${linkedNow.joinToString(", ")} account(s) with the backup."
                snapshot.accounts.hasAny ->
                    "This replaces the messages on this phone and restores linked accounts from the backup."
                else ->
                    "This replaces the messages on this phone with the backup."
            }
            AlertDialog(
                onDismissRequest = { backupDialog = BackupDialogState.Idle },
                containerColor = MaterialTheme.colorScheme.surface,
                title = { Text(titleText, fontWeight = FontWeight.SemiBold) },
                text = { Text(bodyText) },
                confirmButton = {
                    TextButton(onClick = {
                        backupDialog = BackupDialogState.Idle
                        scope.launch {
                            backupBusy = true
                            val result = runCatching {
                                withContext(Dispatchers.IO) {
                                    performBackupRestore(
                                        hasSignal = snapshot.accounts.hasSignal,
                                        hasInstagram = snapshot.accounts.hasInstagram,
                                        hasImessage = snapshot.accounts.hasImessage,
                                        hasAnyAccounts = snapshot.accounts.hasAny,
                                        hasContactNames = snapshot.accounts.contactNames.isNotEmpty(),
                                        conversationsCount = snapshot.conversations.size,
                                        messagesCount = snapshot.messages.size,
                                        stopSignal = { app.signalTransport.resetStoresForRestore() },
                                        stopInstagram = { app.instagramTransport.stopForRestore() },
                                        restoreDb = { app.repository.restoreBackupSnapshot(snapshot, app.mediaStore) },
                                        restoreAccounts = { AccountBackup.restoreAccounts(context, snapshot.accounts) },
                                        reloadContactNames = { app.contactNames.reload() },
                                        startSignal = { app.signalTransport.start() },
                                        startInstagram = { app.instagramTransport.start() },
                                        isImessageInitialized = { app.imessageTransport.isNativeInitialized() },
                                        startImessage = { app.imessageTransport.start() },
                                    )
                                }
                            }
                            backupBusy = false
                            result.onSuccess { restored ->
                                val suffix = if (restored.needsRestartForImessage) {
                                    " Restart Relay to reload iMessage."
                                } else ""
                                snackbar.showSnackbar(
                                    "Restored ${restored.conversations} conversations, ${restored.messages} messages.$suffix"
                                )
                            }.onFailure { e ->
                                snackbar.showSnackbar(e.message ?: "Restore failed")
                            }
                        }
                    }) {
                        Text(
                            "Replace",
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { backupDialog = BackupDialogState.Idle }) {
                        Text("Cancel")
                    }
                },
            )
        }
    }
}

@Composable
private fun PassphraseDialog(
    title: String,
    confirmLabel: String,
    requireConfirmation: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var pass by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it; error = null },
                    label = { Text("Passphrase") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (requireConfirmation) {
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { confirm = it; error = null },
                        label = { Text("Confirm passphrase") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when {
                    pass.isEmpty() -> error = "Enter a passphrase"
                    requireConfirmation && pass.length < 6 -> error = "Use at least 6 characters"
                    requireConfirmation && pass != confirm -> error = "Passphrases don't match"
                    else -> onSubmit(pass)
                }
            }) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun TransportRow(
    transport: MessageTransport,
    action: (() -> Unit)?,
    actionLabel: String,
    alwaysShowAction: Boolean,
) {
    val status by transport.status.collectAsState()
    val (label, detail) = when (val s = status) {
        is TransportStatus.Ready -> "Connected" to "Working normally."
        is TransportStatus.NeedsSetup -> "Needs setup" to s.reason
        is TransportStatus.Linking -> "Linking" to s.step
        is TransportStatus.Planned -> "Planned" to s.note
        is TransportStatus.Error -> "Error" to s.message
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).background(transport.protocol.color, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                transport.protocol.displayName,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = if (status is TransportStatus.Ready) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outline,
            )
            Text(
                detail,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        if (action != null && (alwaysShowAction || status !is TransportStatus.Ready)) {
            TextButton(onClick = action) {
                Text(actionLabel, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
            }
        }
    }
}

internal data class RestoreResult(
    val conversations: Int,
    val messages: Int,
    val needsRestartForImessage: Boolean,
)

/**
 * Replace the local store and linked accounts from a backup snapshot. Any transport stopped
 * before the replace is restarted in a `NonCancellable` `finally` block if the restore fails.
 */
internal suspend fun performBackupRestore(
    hasSignal: Boolean,
    hasInstagram: Boolean,
    hasImessage: Boolean,
    hasAnyAccounts: Boolean,
    hasContactNames: Boolean,
    conversationsCount: Int,
    messagesCount: Int,
    stopSignal: () -> Unit,
    stopInstagram: () -> Unit,
    restoreDb: suspend () -> Unit,
    restoreAccounts: () -> Unit,
    reloadContactNames: () -> Unit,
    startSignal: suspend () -> Unit,
    startInstagram: suspend () -> Unit,
    isImessageInitialized: () -> Boolean,
    startImessage: suspend () -> Unit,
): RestoreResult {
    var signalStopped = false
    var instagramStopped = false
    var signalStartAttempted = false
    var instagramStartAttempted = false
    try {
        if (hasSignal) {
            stopSignal()
            signalStopped = true
        }
        if (hasInstagram) {
            stopInstagram()
            instagramStopped = true
        }
        restoreDb()
        var needsRestartForImessage = false
        if (hasAnyAccounts) {
            restoreAccounts()
            if (hasContactNames) reloadContactNames()
            if (hasSignal) {
                signalStartAttempted = true
                startSignal()
            }
            if (hasInstagram) {
                instagramStartAttempted = true
                startInstagram()
            }
            if (hasImessage) {
                if (isImessageInitialized()) {
                    needsRestartForImessage = true
                } else {
                    startImessage()
                }
            }
        }
        return RestoreResult(conversationsCount, messagesCount, needsRestartForImessage)
    } finally {
        withContext(NonCancellable) {
            if (signalStopped && !signalStartAttempted) runCatching { startSignal() }
            if (instagramStopped && !instagramStartAttempted) runCatching { startInstagram() }
        }
    }
}
