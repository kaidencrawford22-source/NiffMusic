package com.music.bitchord.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em
import com.music.bitchord.sharedui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Marks a row's second line as a play count: put before the number (see the
 * app's `playCountShown`), it is drawn as the filled play icon, not as text.
 * A text "▶" was a coloured emoji on some phones, or sat at another size and
 * height than the number. The mark is the same characters it used to be, so a
 * line that is shown as plain text somewhere still reads.
 */
const val PLAY_COUNT_MARK = "▶︎ "

/**
 * A row's second line while its count is still looked for: drawn as the
 * loading wave in the count's place, never as text.
 */
const val PLAY_COUNT_LOADING = "\u0002count"

/** The count after [PLAY_COUNT_MARK], or null for a line that is not a play count. */
fun playCountNumber(text: String): String? = text.takeIf { it.startsWith(PLAY_COUNT_MARK) }?.removePrefix(PLAY_COUNT_MARK)

/**
 * A line with a play count after other words ("Porter Robinson · ▶︎ 4.1M"):
 * the words before it, separator and all, and the count. Null for a line with
 * no count, or one that is only a count (see [playCountNumber]).
 */
fun playCountAfterWords(text: String): Pair<String, String>? {
    val at = text.indexOf(PLAY_COUNT_MARK)
    if (at <= 0) return null
    return text.substring(0, at) to text.substring(at + PLAY_COUNT_MARK.length)
}

/**
 * A row's second line: the text as it is, or, for a play count, the filled
 * play icon in the line's own colour, a thin gap, and the number. Read out as
 * "4.1M plays". In the text's own flow, so it ellipsizes and runs right to
 * left as the line does.
 */
@Composable
fun PlayCountAwareText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    // A count on its way shows nothing yet; the number (or the artist, where
    // none comes) simply takes its place when it does.
    if (text == PLAY_COUNT_LOADING) return
    val after = playCountAfterWords(text)
    if (after != null) {
        // The words give way first: they take an ellipsis while the count
        // after them always shows whole.
        val (words, count) = after
        val spoken = words + stringResource(Res.string.card_plays_format, count)
        // The separator stays with the count, so a cut artist still reads
        // "Porter Robinson, Ma… · ▶ 4.1M".
        val cut = words.trimEnd().removeSuffix("·").trimEnd()
        val separator = words.removePrefix(cut)
        Row(modifier.clearAndSetSemantics { contentDescription = spoken }) {
            Text(
                text = cut,
                style = style,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
            )
            CountText(count, style, color, Modifier.alignByBaseline(), maxLines = 1, overflow = TextOverflow.Clip, lead = separator)
        }
        return
    }
    val number = playCountNumber(text)
    if (number == null) {
        Text(text = text, style = style, color = color, maxLines = maxLines, overflow = overflow, modifier = modifier)
        return
    }
    CountText(number, style, color, modifier, maxLines, overflow)
}

/** The filled play icon and [number], read out as "4.1M plays". */
@Composable
private fun CountText(
    number: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier,
    maxLines: Int,
    overflow: TextOverflow,
    /** Words before the icon, such as the separator after an artist. */
    lead: String = "",
) {
    val spoken = stringResource(Res.string.card_plays_format, number)
    val annotated = remember(number, lead) {
        buildAnnotatedString {
            append(lead)
            appendInlineContent(PLAY_ICON_ID, "▶")
            append(number)
        }
    }
    val inline = remember(color) {
        mapOf(
            PLAY_ICON_ID to InlineTextContent(
                // The icon about the number's cap height, and a thin gap after it.
                Placeholder(width = 1.1.em, height = 1.em, placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                    // The arrow fills well under half of its icon's square:
                    // drawn larger, it stands about as tall as the number.
                    Icon(
                        Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = color,
                        modifier = Modifier
                            .fillMaxHeight()
                            .aspectRatio(1f)
                            .graphicsLayer {
                                scaleX = PLAY_ICON_SCALE
                                scaleY = PLAY_ICON_SCALE
                            },
                    )
                }
            },
        )
    }
    Text(
        text = annotated,
        inlineContent = inline,
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier.semantics { contentDescription = spoken },
    )
}

private const val PLAY_ICON_ID = "playCountIcon"

/** How much larger than the line's height the icon is drawn, for its arrow to be the number's height. */
private const val PLAY_ICON_SCALE = 1.45f
