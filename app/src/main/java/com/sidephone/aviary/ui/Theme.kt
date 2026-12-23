package com.sidephone.aviary.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sidephone.aviary.data.Protocol

val Protocol.color: Color get() = Color(colorArgb)

/** True for narrow viewports like 480x640 at xhdpi (240dp); false for hdpi (320dp) and wider. */
internal fun isCompactWidthDp(screenWidthDp: Int): Boolean = screenWidthDp < 280

@Composable
fun isCompactWidth(): Boolean = isCompactWidthDp(LocalConfiguration.current.screenWidthDp)

/** iMessage/Signal palette: white/black grounds, iOS blue accent, light grey incoming bubbles. */
object IOSColors {
    val Blue = Color(0xFF007AFF)
    val BlueDark = Color(0xFF0A84FF)
    val IncomingLight = Color(0xFFE9E9EB)
    val IncomingDark = Color(0xFF26262A)
    val SubtleTextLight = Color(0xFF8E8E93)
    val SubtleTextDark = Color(0xFF98989E)
    val SeparatorLight = Color(0xFFE5E5EA)
    val SeparatorDark = Color(0xFF38383A)
    val ComposerBorderLight = Color(0xFFD1D1D6)
    val ComposerBorderDark = Color(0xFF3A3A3C)
    val SegmentSelectedDark = Color(0xFF3A3A3C)
    val AvatarGray = Color(0xFFA8AEB8)
}

private val LightColors = lightColorScheme(
    primary = IOSColors.Blue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E9FB),
    onPrimaryContainer = Color(0xFF0B3B63),
    secondaryContainer = IOSColors.IncomingLight,
    onSecondaryContainer = Color.Black,
    surfaceVariant = IOSColors.IncomingLight,
    onSurfaceVariant = Color(0xFF3C3C43),
    outline = IOSColors.SubtleTextLight,
    surface = Color.White,
    background = Color.White,
    onSurface = Color.Black,
    onBackground = Color.Black,
)

private val DarkColors = darkColorScheme(
    primary = IOSColors.BlueDark,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF1B4C74),
    onPrimaryContainer = Color(0xFFD6E9FB),
    secondaryContainer = IOSColors.IncomingDark,
    onSecondaryContainer = Color.White,
    surfaceVariant = IOSColors.IncomingDark,
    onSurfaceVariant = Color(0xFFEBEBF5),
    outline = IOSColors.SubtleTextDark,
    surface = Color.Black,
    background = Color.Black,
    onSurface = Color.White,
    onBackground = Color.White,
)

@Composable
fun separatorColor(): Color =
    if (isSystemInDarkTheme()) IOSColors.SeparatorDark else IOSColors.SeparatorLight

@Composable
fun composerBorderColor(): Color =
    if (isSystemInDarkTheme()) IOSColors.ComposerBorderDark else IOSColors.ComposerBorderLight

@Composable
fun HairlineDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier = modifier, thickness = 0.5.dp, color = separatorColor())
}

/** Shared compact white/blue top bar with a blue back chevron and hairline bottom divider. */
@Composable
fun SimpleTopBar(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().height(48.dp).padding(start = 2.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                Icon(
                    Icons.Filled.ChevronLeft,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(30.dp),
                )
            }
            Text(
                title,
                fontWeight = FontWeight.SemiBold,
                fontSize = 19.sp,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 2.dp),
            )
            actions()
        }
        HairlineDivider()
    }
}

/** iOS-style segmented control: grey track (#E9E9EB light), selected white pill. */
@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val compact = isCompactWidth()
    val dark = isSystemInDarkTheme()
    val trackColor = if (dark) IOSColors.IncomingDark else IOSColors.IncomingLight
    val selectedColor = if (dark) IOSColors.SegmentSelectedDark else Color.White
    Row(
        modifier = modifier
            .height(if (compact) 26.dp else 34.dp)
            .clip(RoundedCornerShape(if (compact) 8.dp else 10.dp))
            .background(trackColor)
            .padding(if (compact) 2.dp else 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val itemShape = RoundedCornerShape(if (compact) 6.dp else 8.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .then(
                        if (selected && !dark) Modifier.shadow(1.dp, itemShape) else Modifier
                    )
                    .clip(itemShape)
                    .background(if (selected) selectedColor else Color.Transparent)
                    .clickable { onSelect(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    fontSize = if (compact) 11.sp else 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Standard destructive confirmation dialog for conversations and messages. */
@Composable
fun ConfirmDeleteDialog(
    title: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    body: String = "This removes it from this phone.",
    confirmLabel: String = "Delete",
    dismissLabel: String = "Cancel",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmLabel, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dismissLabel)
            }
        },
    )
}

@Composable
fun AviaryTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content
    )
}
