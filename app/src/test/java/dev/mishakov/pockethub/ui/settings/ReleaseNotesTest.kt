package dev.mishakov.pockethub.ui.settings

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseNotesTest {
    @Test
    fun formatsMixedLinesAndPreservesOrderedListNumbers() {
        val lines = releaseNoteLines("## Новое\r\n\r\n- **Архив** и *таймеры*\r\n12. Файл `notes.txt`")
        assertEquals(listOf("Новое", "• Архив и таймеры", "12. Файл notes.txt"), lines.map { it.text.text })
        assertEquals(2, lines.first().level)
        assertFalse(lines.first().listItem)
        assertTrue(lines.drop(1).all { it.listItem })
        val spans = lines[1].text.spanStyles
        assertEquals(FontWeight.Bold, spans[0].item.fontWeight)
        assertEquals(FontStyle.Italic, spans[1].item.fontStyle)
        assertEquals(FontFamily.Monospace, lines[2].text.spanStyles.single().item.fontFamily)
    }

    @Test
    fun punctuationMalformedMarkersAndRemoteMarkupRemainText() {
        for (raw in listOf("0.50.0-beta.8", "#123", "C# и **незакрыто", "<img src='https://example.org'>",
                "![иконка](https://example.org/image)", "[сайт](https://example.org)")) {
            val line = releaseNoteLines(raw).single()
            assertEquals(raw, line.text.text)
            assertFalse(line.listItem)
            assertEquals(0, line.level)
            assertTrue(line.text.spanStyles.isEmpty())
        }
    }

    @Test
    fun oversizedFeedBodyStaysIntactWithoutCreatingThousandsOfRows() {
        val source = "- Строка\n".repeat(1_000)
        assertEquals(source, releaseNoteLines(source).single().text.text)
    }
}
