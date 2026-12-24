package com.sidephone.aviary.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.sidephone.aviary.RelayApp
import com.sidephone.aviary.transport.signal.SignalTransport
import java.net.URLEncoder

@Composable
fun SignalLinkScreen(app: RelayApp, onBack: () -> Unit) {
    val state by app.signalTransport.linkState.collectAsState()
    val context = LocalContext.current
    val compact = isCompactWidth()
    var openError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val current = app.signalTransport.linkState.value
        if (current is SignalTransport.LinkState.Idle || current is SignalTransport.LinkState.Failed) {
            app.signalTransport.beginLinking()
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            val changingConfigurations = context.findActivity()?.isChangingConfigurations == true
            if (shouldCancelLinking(changingConfigurations, app.signalTransport.linkState.value)) {
                app.signalTransport.cancelLinking()
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SimpleTopBar(title = "Link Signal", onBack = onBack) },
    ) { padding ->
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize()) {
            val qrSize = signalQrSizeDp(maxWidth.value, compact).dp
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 10.dp else 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when (val s = state) {
                    is SignalTransport.LinkState.Idle,
                    is SignalTransport.LinkState.Connecting -> {
                        Spacer(Modifier.size(36.dp))
                        CircularProgressIndicator()
                        Spacer(Modifier.size(14.dp))
                        Text("Contacting Signal's provisioning service…", textAlign = TextAlign.Center)
                    }

                    is SignalTransport.LinkState.AwaitingScan -> {
                        Text(
                            "Signal on this phone opens, but it still asks you to scan this QR code. Scan it with Signal on another phone.",
                            textAlign = TextAlign.Center,
                            style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.size(if (compact) 8.dp else 12.dp))
                        Button(
                            onClick = {
                                openError = null
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(s.uri))
                                    context.startActivity(intent)
                                } catch (_: ActivityNotFoundException) {
                                    openError = "Signal isn't installed on this phone."
                                } catch (_: SecurityException) {
                                    openError = "Couldn't open Signal."
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Open in Signal")
                        }
                        openError?.let { msg ->
                            Spacer(Modifier.size(6.dp))
                            Text(
                                msg,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Spacer(Modifier.size(if (compact) 10.dp else 14.dp))
                        val qr = remember(s.uri) { qrBitmap(s.uri, 512) }
                        Image(
                            bitmap = qr.asImageBitmap(),
                            contentDescription = "Signal linking QR code",
                            modifier = Modifier
                                .size(qrSize)
                                .background(Color.White, RoundedCornerShape(10.dp))
                                .padding(8.dp),
                        )
                        val shareUrl = remember(s.uri) { signalQrLink(s.uri) }
                        if (shareUrl != null) {
                            Spacer(Modifier.size(if (compact) 10.dp else 12.dp))
                            OutlinedButton(
                                onClick = { shareLink(context, shareUrl) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Share link")
                            }
                        }
                        Spacer(Modifier.size(10.dp))
                        Text(
                            "On another phone: Signal → Settings → Linked devices → Link new device.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    is SignalTransport.LinkState.Registering -> {
                        Spacer(Modifier.size(36.dp))
                        CircularProgressIndicator()
                        Spacer(Modifier.size(14.dp))
                        Text(
                            "Link confirmed — registering this device with Signal…",
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    is SignalTransport.LinkState.Linked -> {
                        Spacer(Modifier.size(36.dp))
                        Text("✅", style = MaterialTheme.typography.displayMedium)
                        Spacer(Modifier.size(8.dp))
                        Text(
                            "Linked as device ${s.deviceId}",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            "Relay now appears in Signal → Linked devices on ${s.number}. " +
                                "Identity keys and credentials are stored encrypted on this device.",
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    is SignalTransport.LinkState.Failed -> {
                        Spacer(Modifier.size(36.dp))
                        Text(
                            "Linking failed",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(s.message, textAlign = TextAlign.Center)
                        Spacer(Modifier.size(14.dp))
                        Button(onClick = { app.signalTransport.beginLinking() }) { Text("Retry") }
                    }
                }
            }
        }
    }
}

private const val SIGNAL_QR_LINK_PREFIX = "https://dennisshey.github.io/relay/link/#"

/** True when leaving the screen should tear down an active linking session. */
internal fun shouldCancelLinking(
    changingConfigurations: Boolean,
    state: SignalTransport.LinkState,
): Boolean = !changingConfigurations &&
    state !is SignalTransport.LinkState.Linked &&
    state !is SignalTransport.LinkState.Registering

/** Unwrap [ContextWrapper] layers to locate the hosting [Activity], or null if none. */
internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext?.takeIf { it !== this }?.findActivity()
    else -> null
}

/** QR box size in dp: fills column content width on compact/small phones, capped on larger screens. */
internal fun signalQrSizeDp(maxWidthDp: Float, compact: Boolean): Float =
    minOf(maxWidthDp - if (compact) 24f else 32f, 280f).coerceAtLeast(84f)

/** True if [uri] is a valid Signal linked-device deep link (`sgnl://linkdevice?uuid=...&pub_key=...`). */
internal fun isValidSignalLinkUri(uri: String): Boolean =
    uri.startsWith("sgnl://linkdevice?") && uri.contains("uuid=") && uri.contains("pub_key=")

/** Build a self-contained link showing the QR for [uri] in its fragment, or null if [uri] is invalid. */
internal fun signalQrLink(uri: String): String? {
    if (!isValidSignalLinkUri(uri)) return null
    val fragment = URLEncoder.encode(uri, "UTF-8").replace("+", "%20")
    return SIGNAL_QR_LINK_PREFIX + fragment
}

/** Share a plain-text link via the system share sheet. */
private fun shareLink(context: Context, link: String) {
    runCatching {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, link)
        }
        context.startActivity(
            Intent.createChooser(intent, "Share link")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun qrBitmap(content: String, sizePx: Int): Bitmap {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
    for (x in 0 until sizePx) {
        for (y in 0 until sizePx) {
            bitmap.setPixel(
                x, y,
                if (matrix.get(x, y)) android.graphics.Color.BLACK
                else android.graphics.Color.WHITE,
            )
        }
    }
    return bitmap
}
