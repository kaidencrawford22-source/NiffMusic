package com.music.bitchord.ui.screens

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.components.ContainedLoadingIndicator
import com.music.bitchord.ui.components.googleSurfaceHigh
import com.music.bitchord.ui.components.googleTheme

/*
 * The pieces the Cloud Sync windows are made of, from the app's own: the
 * update notice's full-width pill buttons (they give under the finger and
 * spring back), a field on the Google theme's lifted fill or a faint wash in
 * the other themes, and the theme's loading indicator (Material's contained
 * one under the Google theme, the plain ring elsewhere, as the Plex sign-in has).
 */

internal enum class SyncButtonKind { FILLED, TONAL, TEXT }

/** Whether the windows should keep their motion short: Reduce animation (and so Performance mode). */
@Composable
internal fun syncReduceMotion(): Boolean = AppSettings.reduceAnimation.collectAsStateWithLifecycle().value

@Composable
internal fun SyncPillButton(
    label: String,
    kind: SyncButtonKind,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    /**
     * Waiting for an answer: the button keeps its size and colour, takes no
     * taps, and shows a small spinner with [busyLabel] in place of its label.
     */
    busy: Boolean = false,
    busyLabel: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled && !busy) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.5f, stiffness = 600f),
        label = "syncButtonPress",
    )
    val accent = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    val onAccent = if (danger) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
    val content = LocalContentColor.current
    val fill = when (kind) {
        SyncButtonKind.FILLED -> accent
        SyncButtonKind.TONAL -> googleSurfaceHigh() ?: content.copy(alpha = 0.10f)
        SyncButtonKind.TEXT -> Color.Transparent
    }
    val ink = when (kind) {
        SyncButtonKind.FILLED -> onAccent
        SyncButtonKind.TONAL -> if (danger) accent else content
        SyncButtonKind.TEXT -> if (danger) accent else content.copy(alpha = 0.75f)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = SYNC_BUTTON_HEIGHT)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.45f
            }
            .clip(RoundedCornerShape(50))
            .background(fill)
            .clickable(enabled = enabled && !busy, interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        val style = MaterialTheme.typography.titleSmall.copy(
            fontWeight = if (kind == SyncButtonKind.FILLED) FontWeight.W700 else FontWeight.W500,
        )
        // Both stay laid out, so the button is the same size busy or not.
        val busyAlpha by animateFloatAsState(if (busy) 1f else 0f, tween(180), label = "syncButtonBusy")
        Text(text = label, style = style, color = ink, modifier = Modifier.graphicsLayer { alpha = 1f - busyAlpha })
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.graphicsLayer { alpha = busyAlpha },
        ) {
            if (busy || busyAlpha > 0f) {
                CircularProgressIndicator(color = ink, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                if (busyLabel != null) {
                    Spacer(Modifier.width(10.dp))
                    Text(text = busyLabel, style = style, color = ink, maxLines = 1)
                }
            }
        }
    }
}

/** A labelled field: the label above, the text on a rounded fill, an error under it that does not move the rest. */
@Composable
internal fun SyncTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    imeAction: ImeAction = ImeAction.Next,
    onIme: () -> Unit = {},
    /** Called when the field takes focus (the keyboard is about to open). */
    onFocused: () -> Unit = {},
    error: String? = null,
    enabled: Boolean = true,
) {
    var visible by remember { mutableStateOf(false) }
    val content = LocalContentColor.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    androidx.compose.runtime.LaunchedEffect(focused) { if (focused) onFocused() }
    val fill = googleSurfaceHigh() ?: content.copy(alpha = 0.07f)
    val edge = when {
        error != null -> MaterialTheme.colorScheme.error
        focused -> MaterialTheme.colorScheme.primary
        else -> Color.Transparent
    }
    Column(modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = content.copy(alpha = 0.7f),
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(FIELD_CORNER))
                .background(fill)
                .border(1.5.dp, edge, RoundedCornerShape(FIELD_CORNER))
                .heightIn(min = 48.dp)
                .padding(start = 14.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                interactionSource = interaction,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = content),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = if (password && !visible) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (password) KeyboardType.Password else keyboardType,
                    imeAction = imeAction,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(onAny = { onIme() }),
                modifier = Modifier.weight(1f).padding(vertical = 12.dp).semantics { contentDescription = label },
            )
            if (password) {
                val toggle = stringResource(if (visible) R.string.cloud_sync_webdav_hide else R.string.cloud_sync_webdav_show)
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable { visible = !visible }
                        .semantics { contentDescription = toggle },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = null,
                        tint = content.copy(alpha = 0.7f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                Spacer(Modifier.width(8.dp))
            }
        }
        // Always the room of one line, so an error coming or going moves nothing below it.
        Text(
            text = error.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            minLines = 1,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp).heightIn(min = 18.dp),
        )
    }
}

/** The theme's loading indicator. */
@Composable
internal fun SyncSpinner(modifier: Modifier = Modifier) {
    if (googleTheme()) {
        ContainedLoadingIndicator(
            container = MaterialTheme.colorScheme.primaryContainer,
            indicator = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    } else {
        CircularProgressIndicator(
            color = MaterialTheme.colorScheme.primary,
            strokeWidth = 3.dp,
            modifier = modifier.size(36.dp),
        )
    }
}

/** A round check on the accent that springs in, for a picked row and a finished step. */
@Composable
internal fun SyncCheck(shown: Boolean, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 22.dp) {
    val reduce = syncReduceMotion()
    val scale by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = if (reduce) spring(stiffness = Spring.StiffnessHigh) else spring(dampingRatio = 0.45f, stiffness = 500f),
        label = "syncCheck",
    )
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = scale.coerceIn(0f, 1f)
            }
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(size * 0.7f),
        )
    }
}

/** A row's lead: a glyph on a round tonal plate. */
@Composable
internal fun SyncGlyph(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean = true,
    size: androidx.compose.ui.unit.Dp = 40.dp,
    /** A mark of its own (Google's G) in place of [icon], tinted as [icon] would be. */
    logo: androidx.compose.ui.graphics.painter.Painter? = null,
) {
    val content = LocalContentColor.current
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(
                if (enabled) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else content.copy(alpha = 0.06f),
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (logo != null) {
            Icon(
                painter = logo,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary else content.copy(alpha = 0.4f),
                modifier = Modifier.size(size * 0.5f),
            )
        } else {
            Icon(
                icon,
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary else content.copy(alpha = 0.4f),
                modifier = Modifier.size(size * 0.55f),
            )
        }
    }
}

internal val SYNC_BUTTON_HEIGHT = 48.dp
private val FIELD_CORNER = 14.dp

/** A line of supporting text in the windows. */
@Composable
internal fun SyncNote(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current.copy(alpha = 0.72f),
    textAlign: androidx.compose.ui.text.style.TextAlign? = null,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        textAlign = textAlign,
        modifier = modifier,
    )
}

/** Room between blocks in the windows. */
@Composable
internal fun SyncGap(height: androidx.compose.ui.unit.Dp = 12.dp) = Spacer(Modifier.height(height))
