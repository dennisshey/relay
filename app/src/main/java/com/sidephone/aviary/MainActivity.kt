package com.sidephone.aviary

import android.app.role.RoleManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.sidephone.aviary.ui.AccountsScreen
import com.sidephone.aviary.ui.ArchivedScreen
import com.sidephone.aviary.ui.AviaryTheme
import com.sidephone.aviary.ui.InboxScreen
import com.sidephone.aviary.ui.NewMessageScreen
import com.sidephone.aviary.ui.IMessageSetupScreen
import com.sidephone.aviary.ui.SignalLinkScreen
import com.sidephone.aviary.ui.ThreadMediaScreen
import com.sidephone.aviary.ui.ThreadScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal sealed interface LaunchDestination {
    data class OpenThread(val conversationId: Long) : LaunchDestination
    data class SendTo(val address: String) : LaunchDestination
}

private val SMS_SCHEMES = setOf("sms", "smsto", "mms", "mmsto")
private const val ACTION_SEND = "android.intent.action.SEND"
private const val ACTION_SENDTO = "android.intent.action.SENDTO"
private const val ACTION_VIEW = "android.intent.action.VIEW"

/** Pure intent -> destination mapping for cold start and [MainActivity.onNewIntent]. */
internal fun resolveLaunchDestination(
    action: String?,
    conversationId: Long,
    dataScheme: String?,
    schemeSpecificPart: String?,
): LaunchDestination? {
    if (conversationId > 0L) return LaunchDestination.OpenThread(conversationId)
    val isSendAction = action == ACTION_SENDTO || action == ACTION_SEND || action == ACTION_VIEW
    val isSmsScheme = dataScheme == null || dataScheme.lowercase() in SMS_SCHEMES
    if (isSendAction && isSmsScheme) {
        val address = schemeSpecificPart?.substringBefore('?')?.trimStart('/')?.trim()
            ?.takeIf { it.isNotBlank() }
        if (address != null) return LaunchDestination.SendTo(address)
    }
    return null
}

class MainActivity : ComponentActivity() {

    private val app get() = application as RelayApp
    private val pendingDestination = MutableStateFlow<LaunchDestination?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Ensure the background receive service is up (foreground context — always allowed),
        // so notifications keep arriving after the app is backgrounded.
        com.sidephone.aviary.transport.ReceiveService.start(this)
        app.signalTransport.startReceiving()
        if (savedInstanceState == null) {
            pendingDestination.value = destinationFrom(intent)
        }

        setContent {
            AviaryTheme {
                AviaryNav(app, pendingDestination) { consumed ->
                    pendingDestination.compareAndSet(consumed, null)
                }
                com.sidephone.aviary.ui.SignalVerification(app)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        destinationFrom(intent)?.let { pendingDestination.value = it }
    }

    private fun destinationFrom(intent: Intent?): LaunchDestination? = resolveLaunchDestination(
        action = intent?.action,
        conversationId = intent?.getLongExtra(EXTRA_CONVERSATION_ID, -1L) ?: -1L,
        dataScheme = intent?.data?.scheme,
        schemeSpecificPart = intent?.data?.schemeSpecificPart,
    )

    companion object {
        const val EXTRA_CONVERSATION_ID = "conversation_id"
    }
}

@Composable
private fun AviaryNav(
    app: RelayApp,
    pendingDestination: StateFlow<LaunchDestination?>,
    onDestinationConsumed: (LaunchDestination) -> Unit,
) {
    val nav = rememberNavController()
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    // Ask for runtime permissions up front, then (re)start transports.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        scope.launch { app.transports.startAll() }
    }
    val roleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        scope.launch { app.transports.startAll() }
    }
    var permissionsAsked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!permissionsAsked) {
            permissionsAsked = true
            permissionLauncher.launch(
                arrayOf(
                    android.Manifest.permission.RECEIVE_SMS,
                    android.Manifest.permission.READ_SMS,
                    android.Manifest.permission.SEND_SMS,
                    android.Manifest.permission.READ_CONTACTS,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                )
            )
        }
    }

    // Deep links: notification tap, conversation shortcut, or an external sms:/smsto: intent.
    val destination by pendingDestination.collectAsState()
    LaunchedEffect(destination) {
        val target = destination ?: return@LaunchedEffect
        onDestinationConsumed(target)
        val convoId = when (target) {
            is LaunchDestination.OpenThread -> target.conversationId
            is LaunchDestination.SendTo -> app.smsTransport.startConversation(target.address).getOrNull()
        } ?: return@LaunchedEffect
        val currentId = nav.currentBackStackEntry
            ?.takeIf { it.destination.route?.startsWith("thread/{id}") == true }
            ?.arguments?.getLong("id")
        if (currentId != convoId) {
            nav.navigate("thread/$convoId") {
                popUpTo("inbox") { inclusive = false }
                launchSingleTop = true
            }
        }
    }

    NavHost(navController = nav, startDestination = "inbox") {
        composable("inbox") {
            InboxScreen(
                app = app,
                onOpenThread = { id, focusId ->
                    val route = if (focusId > 0L) "thread/$id?focusMessageId=$focusId" else "thread/$id"
                    nav.navigate(route)
                },
                onNewMessage = { nav.navigate("new") },
                onOpenAccounts = { nav.navigate("accounts") },
                onOpenArchived = { nav.navigate("archived") },
                onRequestDefaultSms = {
                    val rm = app.getSystemService(RoleManager::class.java)
                    if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
                        roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
                    }
                },
            )
        }
        composable("archived") {
            ArchivedScreen(
                app = app,
                onOpenThread = { nav.navigate("thread/$it") },
                onBack = { nav.popBackStack() },
            )
        }
        composable(
            "thread/{id}?focusMessageId={focusMessageId}",
            arguments = listOf(
                navArgument("id") { type = NavType.LongType },
                navArgument("focusMessageId") {
                    type = NavType.LongType
                    defaultValue = -1L
                },
            )
        ) { entry ->
            val convoId = entry.arguments!!.getLong("id")
            ThreadScreen(
                app = app,
                conversationId = convoId,
                focusMessageId = entry.arguments!!.getLong("focusMessageId"),
                onBack = { nav.popBackStack() },
                onOpenThread = { nav.navigate("thread/$it") },
                onOpenMedia = { nav.navigate("media/$convoId") },
            )
        }
        composable(
            "media/{id}",
            arguments = listOf(navArgument("id") { type = NavType.LongType })
        ) { entry ->
            ThreadMediaScreen(
                app = app,
                conversationId = entry.arguments!!.getLong("id"),
                onBack = { nav.popBackStack() },
            )
        }
        composable("new") {
            NewMessageScreen(
                app = app,
                onOpenThread = {
                    nav.navigate("thread/$it") { popUpTo("inbox") }
                },
                onBack = { nav.popBackStack() },
            )
        }
        composable("accounts") {
            AccountsScreen(
                app = app,
                onLinkSignal = { nav.navigate("signal-link") },
                onSetupImessage = { nav.navigate("imessage-setup") },
                onLoginInstagram = { nav.navigate("instagram-login") },
                onOpenArchived = { nav.navigate("archived") },
                onBack = { nav.popBackStack() },
            )
        }
        composable("signal-link") {
            SignalLinkScreen(app = app, onBack = { nav.popBackStack() })
        }
        composable("imessage-setup") {
            IMessageSetupScreen(app = app, onBack = { nav.popBackStack() })
        }
        composable("instagram-login") {
            com.sidephone.aviary.ui.InstagramLoginScreen(app = app, onBack = { nav.popBackStack() })
        }
    }
}
