package dev.mishakov.pockethub.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em

private val blockMarker = Regex("""^(#{1,6}|[-+*]|\d{1,9}[.)])\s+""")
private val inlineMarker = Regex("""\*\*([^*]+)\*\*|__([^_]+)__|`([^`]+)`|(?<!\*)\*([^*]+)\*(?!\*)""")

internal data class NoteLine(val text: AnnotatedString, val level: Int = 0, val listItem: Boolean = false)

// Only style the subset used in our releases. No HTML, links, images or external requests.
internal fun releaseNoteLines(source: String): List<NoteLine> {
    // A remote catalog can contain up to 2 MiB. Never create an unbounded Compose tree.
    if (source.length > 65_536 || source.count { it == '\n' || it == '\r' } > 512) {
        return listOf(NoteLine(AnnotatedString(source)))
    }
    return source.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
        val block = blockMarker.find(line)
        val marker = block?.groupValues?.get(1).orEmpty()
        val level = if (marker.startsWith('#')) marker.length else 0
        val listItem = level == 0 && marker.isNotEmpty()
        val body = line.drop(block?.value?.length ?: 0)
        val text = buildAnnotatedString {
            if (listItem) append(if (marker.first().isDigit()) "$marker " else "• ")
            var offset = 0
            for (match in inlineMarker.findAll(body)) {
                append(body.substring(offset, match.range.first))
                val token = match.value
                val style = when {
                    token.startsWith('`') -> SpanStyle(fontFamily = FontFamily.Monospace)
                    token.startsWith("**") || token.startsWith("__") -> SpanStyle(fontWeight = FontWeight.Bold)
                    else -> SpanStyle(fontStyle = FontStyle.Italic)
                }
                withStyle(style) { append(match.groupValues.drop(1).first { it.isNotEmpty() }) }
                offset = match.range.last + 1
            }
            append(body.substring(offset))
        }
        NoteLine(text, level, listItem)
    }.toList()
}

@Composable
internal fun ReleaseNotes(notes: String) {
    val lines = remember(notes) { releaseNoteLines(notes) }
    val typography = MaterialTheme.typography
    // SettingsScreen owns scrolling, including the download button after the notes.
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (line in lines) {
            val style = when {
                line.level == 1 -> typography.titleMedium
                line.level > 1 -> typography.titleSmall
                line.listItem -> typography.bodyMedium.copy(textIndent = TextIndent(restLine = 1.em))
                else -> typography.bodyMedium
            }
            val modifier = if (line.level > 0) Modifier.padding(top = 4.dp).semantics { heading() } else Modifier
            Text(line.text, modifier = modifier, style = style)
        }
    }
}
