package com.sidephone.aviary.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.sidephone.aviary.RelayApp
import com.sidephone.aviary.data.CafAudio
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.mediaLabel
import java.io.File

private sealed interface MediaItem {
    val message: MessageEntity
    data class Visual(
        override val message: MessageEntity,
        val posterPath: String?,
        val videoSource: String?,
    ) : MediaItem
    data class Audio(override val message: MessageEntity, val path: String) : MediaItem
    data class Doc(override val message: MessageEntity, val path: String) : MediaItem
}

@Composable
fun ThreadMediaScreen(app: RelayApp, conversationId: Long, onBack: () -> Unit) {
    val raw by app.repository.mediaForConversation(conversationId).collectAsState(initial = emptyList())
    val context = LocalContext.current

    val items = remember(raw) {
        raw.mapNotNull { classifyMedia(it) }
    }
    val visuals = remember(items) { items.filterIsInstance<MediaItem.Visual>() }
    val others = remember(items) { items.filter { it !is MediaItem.Visual } }
    val visualRows = remember(visuals) { visuals.chunked(3) }

    var viewingImage by remember { mutableStateOf<String?>(null) }
    var playingVideo by remember { mutableStateOf<String?>(null) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SimpleTopBar(title = "Media", onBack = onBack) },
    ) { padding ->
        if (items.isEmpty()) {
            Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No media yet",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        } else {
            LazyColumn(
                Modifier.padding(padding).fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(visualRows, key = { row -> "v:${row.first().message.id}" }) { row ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        row.forEach { item ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .aspectRatio(1f)
                                    .background(Color.Black)
                                    .clickable {
                                        when {
                                            item.videoSource != null -> playingVideo = item.videoSource
                                            item.posterPath != null -> viewingImage = item.posterPath
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (item.posterPath != null) {
                                    AsyncImage(
                                        model = File(item.posterPath),
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                                if (item.videoSource != null) {
                                    Box(
                                        Modifier
                                            .size(32.dp)
                                            .clip(CircleShape)
                                            .background(Color.Black.copy(alpha = 0.55f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            Icons.Filled.PlayArrow,
                                            contentDescription = "Play",
                                            tint = Color.White,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                if (others.isNotEmpty()) {
                    item(key = "files-hdr") {
                        Text(
                            "Files",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.padding(start = 14.dp, top = 12.dp, bottom = 4.dp),
                        )
                    }
                    items(others, key = { "f:${it.message.id}" }) { item ->
                        when (item) {
                            is MediaItem.Audio -> {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(Modifier.weight(1f)) {
                                        VoiceMessage(
                                            path = item.path,
                                            mime = item.message.mediaType,
                                            tint = MaterialTheme.colorScheme.onBackground,
                                        )
                                    }
                                    Text(
                                        formatInboxTime(item.message.timestamp),
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                }
                            }
                            is MediaItem.Doc -> {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { openAttachment(context, item.path, item.message.mediaType) }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        Modifier
                                            .size(34.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.secondaryContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            Icons.Filled.AttachFile,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            item.message.body.ifBlank { File(item.path).name },
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onBackground,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            item.message.mediaType ?: mediaLabel(item.message.mediaType),
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.outline,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        formatInboxTime(item.message.timestamp),
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                }
                            }
                            is MediaItem.Visual -> Unit
                        }
                        HairlineDivider(Modifier.padding(start = 14.dp))
                    }
                }
            }
        }
    }

    viewingImage?.let { path -> FullScreenImage(path) { viewingImage = null } }
    playingVideo?.let { src -> VideoPlayerDialog(src) { playingVideo = null } }
}

private fun classifyMedia(msg: MessageEntity): MediaItem? {
    val path = msg.mediaPath?.takeIf { File(it).isFile }
    val remoteUrl = msg.mediaUrl?.takeIf { it.isNotBlank() }
    if (path == null && remoteUrl == null) return null

    val mime = msg.mediaType
    val isVideo = mime?.startsWith("video/") == true || remoteUrl != null
    if (isVideo) {
        val videoSource = remoteUrl ?: path
        val posterPath = if (remoteUrl != null) path else null
        return MediaItem.Visual(msg, posterPath = posterPath, videoSource = videoSource)
    }
    if (path == null) return null
    val isImage = mime?.startsWith("image/") == true ||
        ((mime.isNullOrBlank() || mime == "application/octet-stream") && isImageFile(path))
    if (isImage) {
        return MediaItem.Visual(msg, posterPath = path, videoSource = null)
    }
    val isAudio = mime?.startsWith("audio/") == true || CafAudio.isCaf(File(path))
    return if (isAudio) MediaItem.Audio(msg, path) else MediaItem.Doc(msg, path)
}
